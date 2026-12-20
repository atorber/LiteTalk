import XCTest
@testable import ChatCore

@MainActor
final class TypingIndicatorTests: XCTestCase {
    private struct SentEvent: Equatable {
        let threadID: String
        let active: Bool
        let mode: TypingIndicatorMode
    }

    func testSupportedThreadFilter() {
        XCTAssertTrue(isTypingSupportedThread("wxid_peer123", ownUsername: "wxid_self"))
        XCTAssertTrue(isTypingSupportedThread("alice", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread(nil, ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("wxid_self", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("room@chatroom", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("corp@openim", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("support@kefu.openim", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("gh_official", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("filehelper", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("weixin", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread("bad\npeer", ownUsername: "wxid_self"))
        XCTAssertFalse(isTypingSupportedThread(String(repeating: "a", count: 257), ownUsername: "wxid_self"))
    }

    func testTypingThrottleRefreshEmptyAndMessageSent() {
        var now = ContinuousClock.Instant.now
        var events: [SentEvent] = []
        let controller = TypingIndicatorController(
            refreshInterval: .seconds(5),
            idleStopDelay: .seconds(6),
            now: { now },
            sleep: { _ in try await Task.sleep(for: .seconds(60)) },
            send: { threadID, active, mode in
                events.append(.init(threadID: threadID, active: active, mode: mode))
            }
        )

        controller.updateContext(threadID: "wxid_peer", ownUsername: "wxid_self", enabled: true)
        controller.onDraftInput("h")
        controller.onDraftInput("he")
        XCTAssertEqual(events, [.init(threadID: "wxid_peer", active: true, mode: .typing)])

        // Within 5s: throttled.
        now = now.advanced(by: .seconds(4))
        controller.onDraftInput("hel")
        XCTAssertEqual(events.count, 1)

        // At 5s: refreshes.
        now = now.advanced(by: .seconds(1))
        controller.onDraftInput("hello")
        XCTAssertEqual(events, [
            .init(threadID: "wxid_peer", active: true, mode: .typing),
            .init(threadID: "wxid_peer", active: true, mode: .typing),
        ])

        // Clearing draft sends stop.
        controller.onDraftInput("   ")
        XCTAssertEqual(events.last, .init(threadID: "wxid_peer", active: false, mode: .typing))

        // Sending text suppresses redundant stop; sending attachment without text sends stop.
        controller.onDraftInput("draft")
        controller.onMessageSent(sentText: true)
        XCTAssertEqual(events.count, 4)

        controller.onDraftInput("draft")
        controller.onMessageSent(sentText: false)
        XCTAssertEqual(events.last, .init(threadID: "wxid_peer", active: false, mode: .typing))
    }

    func testIdleTimeoutAndContextSwitchStop() async throws {
        var events: [SentEvent] = []
        let controller = TypingIndicatorController(
            refreshInterval: .seconds(5),
            idleStopDelay: .milliseconds(30),
            send: { threadID, active, mode in
                events.append(.init(threadID: threadID, active: active, mode: mode))
            }
        )

        controller.updateContext(threadID: "wxid_peer1", ownUsername: "wxid_self", enabled: true)
        controller.onDraftInput("hi")
        try await Task.sleep(for: .milliseconds(90))
        XCTAssertEqual(events, [
            .init(threadID: "wxid_peer1", active: true, mode: .typing),
            .init(threadID: "wxid_peer1", active: false, mode: .typing),
        ])

        // Context switch stops active target immediately.
        events.removeAll()
        controller.onDraftInput("abc")
        controller.updateContext(threadID: "wxid_peer2", ownUsername: "wxid_self", enabled: true)
        XCTAssertEqual(events, [
            .init(threadID: "wxid_peer1", active: true, mode: .typing),
            .init(threadID: "wxid_peer1", active: false, mode: .typing),
        ])
    }

    func testRecordingIndicatorLifecycle() async throws {
        var events: [SentEvent] = []
        let controller = TypingIndicatorController(
            refreshInterval: .milliseconds(40),
            idleStopDelay: .seconds(6),
            send: { threadID, active, mode in
                events.append(.init(threadID: threadID, active: active, mode: mode))
            }
        )

        controller.updateContext(threadID: "wxid_peer", ownUsername: "wxid_self", enabled: true)
        controller.onRecordingChanged(true)
        try await Task.sleep(for: .milliseconds(65))
        controller.onRecordingChanged(false)

        XCTAssertGreaterThanOrEqual(events.count, 3)
        XCTAssertEqual(events.first, .init(threadID: "wxid_peer", active: true, mode: .recording))
        XCTAssertEqual(events.last, .init(threadID: "wxid_peer", active: false, mode: .recording))
    }

    func testRemoteTypingTrackerLifecycle() {
        var tracker = RemoteTypingTracker()
        let t0 = ContinuousClock.Instant.now
        tracker.apply([
            .init(sender: "wxid_a", status: "typing", seq: 1),
            .init(sender: "wxid_b", status: "recording", seq: 2),
            .init(sender: "group@chatroom", status: "typing", seq: 3),
        ], at: t0, ttl: .seconds(10))

        XCTAssertEqual(tracker.activeMode(for: "wxid_a", at: t0), .typing)
        XCTAssertEqual(tracker.activeMode(for: "wxid_b", at: t0), .recording)
        XCTAssertNil(tracker.activeMode(for: "group@chatroom", at: t0))

        tracker.apply([.init(sender: "wxid_a", status: "stop_typing", seq: 4)], at: t0.advanced(by: .seconds(2)))
        XCTAssertNil(tracker.activeMode(for: "wxid_a", at: t0.advanced(by: .seconds(2))))
        XCTAssertEqual(tracker.activeMode(for: "wxid_b", at: t0.advanced(by: .seconds(9))), .recording)
        XCTAssertNil(tracker.activeMode(for: "wxid_b", at: t0.advanced(by: .seconds(10))))

        tracker.prune(at: t0.advanced(by: .seconds(10)))
        XCTAssertNil(tracker.nextExpiry(at: t0.advanced(by: .seconds(10))))
    }
}
