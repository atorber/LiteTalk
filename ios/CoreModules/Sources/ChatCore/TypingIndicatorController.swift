import Foundation

public enum TypingIndicatorMode: String, Sendable, Equatable {
    case typing
    case recording
}

private let maxTypingThreadIDBytes = 256

private let typingSystemPeers: Set<String> = [
    "filehelper",
    "weixin",
    "weibo",
    "fmessage",
    "floatbottle",
    "medianote",
    "qmessage",
    "tmessage",
    "masssendapp",
    "newsapp",
    "blogapp",
    "qqmail",
    "qqsync",
    "lbsapp",
    "shakeapp",
    "brandsessionholder",
    "brandservicesessionholder",
    "appbrandcustomerservicemsg",
    "service_officialaccounts",
    "notifymessage",
    "notification_messages",
    "wa_app_kefu_message",
    "wxzhifu",
]

/// True when `threadID` has the shape of a 1:1 personal WeChat contact that can
/// receive typing or voice-recording indicators (excludes groups, WeCom,
/// official accounts, built-in system threads, and self).
public func isTypingSupportedThread(_ threadID: String?, ownUsername: String? = nil) -> Bool {
    guard let threadID, !threadID.isEmpty, threadID.utf8.count <= maxTypingThreadIDBytes else {
        return false
    }
    if let ownUsername, threadID == ownUsername {
        return false
    }
    for scalar in threadID.unicodeScalars {
        if scalar.value < 0x20 || scalar.value == 0x7F {
            return false
        }
    }
    if threadID.contains("@") || threadID.hasPrefix("gh_") {
        return false
    }
    return !typingSystemPeers.contains(threadID)
}

@MainActor
public final class TypingIndicatorController {
    private struct ActiveTarget: Equatable {
        let threadID: String
        let mode: TypingIndicatorMode
    }

    nonisolated public static let defaultRefreshInterval: Duration = .seconds(5)
    nonisolated public static let defaultIdleStopDelay: Duration = .seconds(6)

    private let refreshInterval: Duration
    private let idleStopDelay: Duration
    private let now: () -> ContinuousClock.Instant
    private let sleep: @Sendable (Duration) async throws -> Void
    private let send: @MainActor (_ threadID: String, _ active: Bool, _ mode: TypingIndicatorMode) -> Void

    private var threadID: String?
    private var ownUsername: String?
    private var enabled = false

    private var activeTarget: ActiveTarget?
    private var lastSentAt: ContinuousClock.Instant?
    private var idleTask: Task<Void, Never>?
    private var keepaliveTask: Task<Void, Never>?

    public init(
        refreshInterval: Duration = defaultRefreshInterval,
        idleStopDelay: Duration = defaultIdleStopDelay,
        now: @escaping () -> ContinuousClock.Instant = { ContinuousClock.now },
        sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
        send: @escaping @MainActor (_ threadID: String, _ active: Bool, _ mode: TypingIndicatorMode) -> Void
    ) {
        self.refreshInterval = refreshInterval
        self.idleStopDelay = idleStopDelay
        self.now = now
        self.sleep = sleep
        self.send = send
    }

    public func updateContext(threadID: String?, ownUsername: String?, enabled: Bool) {
        self.threadID = threadID
        self.ownUsername = ownUsername
        self.enabled = enabled
        guard let activeTarget else { return }
        let stillValid = enabled
            && threadID == activeTarget.threadID
            && isTypingSupportedThread(threadID, ownUsername: ownUsername)
        if !stillValid {
            stop()
        }
    }

    public func onDraftInput(_ text: String) {
        guard enabled, let threadID, isTypingSupportedThread(threadID, ownUsername: ownUsername) else {
            if activeTarget != nil { stop() }
            return
        }
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            if activeTarget?.mode == .typing {
                stop()
            }
            return
        }
        if activeTarget?.mode == .recording {
            return
        }
        armIdleTimer()
        let current = now()
        let target = ActiveTarget(threadID: threadID, mode: .typing)
        let shouldSend: Bool
        if activeTarget != target {
            if activeTarget != nil { stop() }
            shouldSend = true
        } else if let lastSentAt {
            shouldSend = (current - lastSentAt) >= refreshInterval
        } else {
            shouldSend = true
        }
        if shouldSend {
            activeTarget = target
            lastSentAt = current
            send(threadID, true, .typing)
        }
    }

    public func onRecordingChanged(_ recording: Bool) {
        if recording {
            guard enabled, let threadID, isTypingSupportedThread(threadID, ownUsername: ownUsername) else {
                return
            }
            let target = ActiveTarget(threadID: threadID, mode: .recording)
            if activeTarget == target {
                return
            }
            if activeTarget != nil {
                stop()
            }
            idleTask?.cancel()
            idleTask = nil
            activeTarget = target
            lastSentAt = now()
            send(threadID, true, .recording)
            let interval = refreshInterval
            let sleeper = sleep
            keepaliveTask = Task { @MainActor [weak self] in
                while !Task.isCancelled {
                    do {
                        try await sleeper(interval)
                    } catch {
                        return
                    }
                    guard !Task.isCancelled, let self, self.activeTarget == target, self.enabled else {
                        return
                    }
                    self.lastSentAt = self.now()
                    self.send(target.threadID, true, .recording)
                }
            }
        } else if activeTarget?.mode == .recording {
            stop()
        }
    }

    public func onMessageSent(sentText: Bool) {
        idleTask?.cancel()
        idleTask = nil
        keepaliveTask?.cancel()
        keepaliveTask = nil
        guard let target = activeTarget else {
            lastSentAt = nil
            return
        }
        activeTarget = nil
        lastSentAt = nil
        if !(sentText && target.mode == .typing) {
            send(target.threadID, false, target.mode)
        }
    }

    public func stop() {
        idleTask?.cancel()
        idleTask = nil
        keepaliveTask?.cancel()
        keepaliveTask = nil
        guard let target = activeTarget else {
            lastSentAt = nil
            return
        }
        activeTarget = nil
        lastSentAt = nil
        send(target.threadID, false, target.mode)
    }

    private func armIdleTimer() {
        idleTask?.cancel()
        let delay = idleStopDelay
        let sleeper = sleep
        idleTask = Task { @MainActor [weak self] in
            do {
                try await sleeper(delay)
            } catch {
                return
            }
            guard !Task.isCancelled, let self, self.activeTarget?.mode == .typing else {
                return
            }
            self.stop()
        }
    }
}

public struct InboundTypingEvent: Decodable, Equatable, Sendable {
    public let sender: String
    public let status: String
    public let seq: UInt32

    public init(sender: String, status: String, seq: UInt32 = 0) {
        self.sender = sender
        self.status = status
        self.seq = seq
    }
}

public struct RemoteTypingTracker: Sendable {
    private struct Entry {
        let mode: TypingIndicatorMode
        let expiresAt: ContinuousClock.Instant
    }

    public static let defaultTTL: Duration = .seconds(10)
    private var entries: [String: Entry] = [:]

    public init() {}

    public mutating func apply(
        _ events: [InboundTypingEvent],
        at now: ContinuousClock.Instant = .now,
        ttl: Duration = defaultTTL
    ) {
        prune(at: now)
        for event in events {
            guard isTypingSupportedThread(event.sender) else { continue }
            switch event.status {
            case "typing":
                entries[event.sender] = Entry(mode: .typing, expiresAt: now.advanced(by: ttl))
            case "recording":
                entries[event.sender] = Entry(mode: .recording, expiresAt: now.advanced(by: ttl))
            case "stop_typing", "stop_recording":
                entries.removeValue(forKey: event.sender)
            default:
                break
            }
        }
    }

    public mutating func clear(threadID: String) {
        entries.removeValue(forKey: threadID)
    }

    public mutating func clearAll() {
        entries.removeAll()
    }

    public mutating func prune(at now: ContinuousClock.Instant = .now) {
        entries = entries.filter { $0.value.expiresAt > now }
    }

    public func activeMode(
        for threadID: String,
        at now: ContinuousClock.Instant = .now
    ) -> TypingIndicatorMode? {
        guard let entry = entries[threadID], entry.expiresAt > now else { return nil }
        return entry.mode
    }

    public func nextExpiry(at now: ContinuousClock.Instant = .now) -> ContinuousClock.Instant? {
        entries.values.filter { $0.expiresAt > now }.map(\.expiresAt).min()
    }
}
