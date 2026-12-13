import Foundation

private final class CallHistoryDisk: InboxPersistence {
    var bytes: Data?
    func load() throws -> Data? { bytes }
    func save(_ data: Data) throws { bytes = data }
}

@MainActor @main
private enum CallHistoryChecks {
    private static func checkReplayCheckpoint() async {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "sqlite_call_fixture", peer = "user", room = "test@chatroom"
        let disk = DiskInbox(url: root.appendingPathComponent("fixture.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let invite = String(repeating: "1", count: 64), roomKey = String(repeating: "2", count: 64)
        func incoming(_ id: Int, _ hashes: [String]) -> ChatMessage {
            .init(id: String(id), threadID: peer, body: CallHistorySummary.title, outgoing: false,
                  timestamp: 1_750_000_000 + Double(id), countsAsUnread: true,
                  callHistory: .init(detail: nil, video: false, missed: true, fingerprints: hashes))
        }
        let old = ChatMessage(id: "310", threadID: room, body: "old", outgoing: true, timestamp: 1_750_000_000)
        let first = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        await first.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [old, incoming(311, [invite])], deferred: [],
                  momentNoticesRead: 90)
        }
        let second = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(second.unread(in: peer) == 1 && second.snapshot.momentReadThrough == 90)
        await second.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [incoming(312, [invite, roomKey])], deferred: [],
                  groupDepartures: [room, "unknown@chatroom"], momentNoticesRead: 42)
        }
        let third = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(third.isGroupDeparted(room) && !third.isGroupDeparted("unknown@chatroom"))
        precondition(!third.canMessageIdentity(room) && third.history(room) == [old])
        precondition(third.snapshot.momentReadThrough == 90 && third.snapshot.recentCallBubbles == [invite, roomKey])
        await third.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [incoming(313, [roomKey])], deferred: [],
                  momentNoticesRead: 0)
        }
        let final = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(final.snapshot.cursor == [3] && final.snapshot.momentReadReset != nil)
        precondition(final.unread(in: peer) == 1 && final.history(peer).map(\.id) == ["311"])
        precondition(final.history(peer)[0].callHistory?.fingerprints == nil)
    }

    static func main() async {
        await checkReplayCheckpoint()
        let account = "call_fixture", peer = "fixture_peer"
        let disk = CallHistoryDisk(), clock = Date(timeIntervalSince1970: 1_750_000_000)
        let store = DemoStore(liveAccount: account, disk: disk)
        let call = ChatMessage(id: "1701", threadID: peer, body: CallHistorySummary.title, outgoing: false,
                               timestamp: clock.timeIntervalSince1970, callHistory: .init(detail: "通话时长 00:12"))
        var counterfeit = call
        counterfeit.callHistory = .init(detail: "<relay/>")
        precondition(call.validCallHistory && !counterfeit.validCallHistory)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [call], deferred: [])
        }
        precondition(store.history(peer) == [call] && store.unread(in: peer) == 0)
        let hits = store.conversationListing("00:12", categories: [], messageLimit: 10).messageHits
        precondition(hits.map(\.id) == [call.key])
        precondition(store.conversationReadBoundary(peer)?.serverID == call.id)
        precondition(store.quoteOriginal(call.key) == nil && !LocalConversationReader.replyable(call))
        precondition(store.recallTarget(call.key) == nil && store.copyableChatText(call) == nil)
        let rule = KeywordForwardRule(revision: UUID(), enabledAt: clock, forwardAll: true,
                                      words: [], sources: [], targets: ["fixture_receiver"])
        precondition(!rule.matches(call, text: call.body, liveSince: clock, now: clock))
        let record = LocalConversationReader.project(call, id: "call-preview", in: store)
        precondition(record.kind == "call" && record.direction == "incoming" && record.body.hasSuffix("00:12"))
        let reopened = DemoStore(liveAccount: account, disk: disk)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [call], deferred: [])
        }
        precondition(reopened.history(peer) == [call] && reopened.unread(in: peer) == 0)
        let hash = String(repeating: "a", count: 64)
        let missed = ChatMessage(id: "1702", threadID: peer, body: CallHistorySummary.title, outgoing: false,
            timestamp: clock.timeIntervalSince1970 + 1, countsAsUnread: true,
            callHistory: .init(detail: nil, video: true, missed: true, fingerprints: [hash]))
        let repeatCall = ChatMessage(id: "1703", threadID: peer, body: CallHistorySummary.title, outgoing: false,
            timestamp: clock.timeIntervalSince1970 + 2, countsAsUnread: true, callHistory: missed.callHistory)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [missed], deferred: [])
        }
        let next = DemoStore(liveAccount: account, disk: disk)
        await next.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4], hasMore: false, messages: [repeatCall], deferred: [])
        }
        precondition(next.history(peer).count == 2 && next.unread(in: peer) == 1)
        precondition(next.history(peer).last?.callHistory?.label == "视频通话")
        precondition(next.history(peer).last?.callHistory?.fingerprints == nil)
        print("Call history checks passed: searchable read-only records, unread/replay, no quoting, replying or forwarding.")
    }
}
