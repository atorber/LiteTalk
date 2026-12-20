import Foundation

private final class PreferenceDisk: InboxPersistence {
    var data: Data?
    var fail = false
    func load() throws -> Data? { data }
    func save(_ data: Data) throws {
        if fail { throw CocoaError(.fileWriteNoPermission) }
        self.data = data
    }
}

@MainActor
private final class PreferenceDriver: ThreadPreferenceDriver {
    let account: String
    let store: DemoStore
    let disk: PreferenceDisk
    var calls = 0
    var response: (ThreadPreferenceAttempt) -> ThreadPreferenceResult = { .init(.notSubmitted, operation: $0.operation) }

    init(_ store: DemoStore, _ disk: PreferenceDisk, account: String = "self_user") {
        self.account = account
        self.store = store
        self.disk = disk
    }

    func submitThreadPreference(_ attempt: ThreadPreferenceAttempt) async -> ThreadPreferenceResult {
        calls += 1
        let persisted = try! JSONDecoder().decode(InboxSnapshot.self, from: disk.data!)
        precondition(persisted.account == account && persisted.threadPreferenceAttempts == [attempt])
        precondition(store.ownsThreadPreference(attempt))
        return response(attempt)
    }
}

@MainActor @main
private enum ThreadPreferencesChecks {
    static func main() async {
        let account = "self_user"
        let direct = "peer"
        let group = "room@chatroom"
        let disk = PreferenceDisk()
        let store = DemoStore(liveAccount: account, disk: disk)
        let driver = PreferenceDriver(store, disk)
        func state(_ id: String = direct, stamp: Character = "a", pinned: Bool? = false,
                   muted: Bool? = false, folded: Bool? = nil) -> ThreadPreferences {
            .init(thread: id, version: String(repeating: stamp, count: 64), pinned: pinned, muted: muted,
                  groupFolded: folded, canPin: pinned != nil, canMute: muted != nil)
        }
        let inboxMessages: [ChatMessage] = [
            .init(id:"1", threadID:direct, body:"oldest", outgoing:false, timestamp:1),
            .init(id:"2", threadID:group, body:"newest", outgoing:false, timestamp:2)
        ]
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: inboxMessages, deferred: [])
        }
        let base = state()
        do {
            let otherDisk = PreferenceDisk()
            let guarded = DemoStore(liveAccount: account, disk: otherDisk)
            let probe = PreferenceDriver(guarded, otherDisk)
            await guarded.refreshDirectory(authorized: { true }) { _ in
                .init(contacts: 1, rooms: 0, more: false, identities: [direct])
            }
            precondition(guarded.rememberThreadPreferences(base, requested: direct))
            let proof = DirectoryToolSnapshot(peer: direct, version: base.version, labels: [],
                profile: .init(id: direct, displayName: "同事", starred: false, blocked: false), assigned: [])
            let held = guarded.reserveDirectoryEdit(.init(kind: .star, enabled: true), from: proof)!
            let blocked = await guarded.changeThreadPreference(.pin, to: true, from: base, using: probe)
            precondition(blocked.status == .notSubmitted && probe.calls == 0)
            precondition(guarded.releaseDirectoryReview(held))
        }
        let folded = state(group, muted: true, folded: true)
        precondition(store.matchingChats("").first?.id == group)
        precondition(!store.rememberThreadPreferences(state(group), requested: direct))
        precondition(store.rememberThreadPreferences(base, requested: direct))
        precondition(store.rememberThreadPreferences(folded, requested: group))
        precondition(store.isMuted(group) && !store.isPinned(group))
        let foreign = PreferenceDriver(store,disk,account:"foreign")
        let wrong = await store.changeThreadPreference(.mute, to: true, from: base, using: foreign)
        disk.fail = true
        let unwritten = await store.changeThreadPreference(.pin, to: true, from: base, using: driver)
        disk.fail = false
        precondition(wrong.status == .notSubmitted && unwritten.status == .notSubmitted && driver.calls == 0)

        let pinned = state(stamp: "b", pinned: true)
        driver.response = { .init(.confirmed, operation: $0.operation, observed: pinned) }
        let pinnedResult = await store.changeThreadPreference(.pin, to: true, from: base, using: driver)
        precondition(pinnedResult.status == .confirmed && store.matchingChats("").first?.id == direct)
        precondition(store.isPinned(direct) && store.snapshot.pinned.isEmpty && store.pendingThreadPreference(direct) == nil)
        let stale = await store.changeThreadPreference(.mute, to: true, from: base, using: driver)
        precondition(stale.status == .notSubmitted && driver.calls == 1)

        let requested = state(group, stamp:"b", pinned: true, muted: true, folded: true)
        driver.response = { attempt in
            precondition(attempt.thread == group && attempt.requireUnfold)
            return .init(.confirmed, operation: attempt.operation, observed: requested)
        }
        let partial = await store.changeThreadPreference(.pin, to: true, from: folded, using: driver)
        precondition(partial.status == .needsReview && !store.isPinned(group) && store.pendingThreadPreference(group) != nil)
        let reopened = DemoStore(liveAccount: account, disk: disk)
        let next = PreferenceDriver(reopened,disk)
        let noReplay = await reopened.changeThreadPreference(.pin, to: true, from: folded, using: next)
        precondition(noReplay.status == .notSubmitted && next.calls == 0)
        precondition(reopened.rememberThreadPreferences(requested, requested: group))
        precondition(reopened.pendingThreadPreference(group) != nil) // fold flag has not settled
        let done = state(group, stamp:"c", pinned:true, muted:true, folded:false)
        precondition(reopened.rememberThreadPreferences(done, requested: group))
        precondition(reopened.isPinned(group) && reopened.pendingThreadPreference(group) == nil)
        precondition(reopened.history(direct) == [inboxMessages[0]] && reopened.history(group) == [inboxMessages[1]])
        let noticeMuted = state(stamp: "c", pinned: true, muted: true)
        next.response = { .init(.confirmed, operation: $0.operation, observed: noticeMuted) }
        let setMute = await reopened.changeThreadPreference(.mute, to: true, from: pinned, using: next)
        precondition(setMute.status == .confirmed && reopened.isMuted(direct) && reopened.isPinned(direct))
        var beforeFold = done
        beforeFold.canFold = true
        precondition(reopened.rememberThreadPreferences(beforeFold, requested: group))
        var afterFold = state(group, stamp:"d", pinned:false, muted:true, folded:true)
        afterFold.canFold = true
        next.response = { .init(.confirmed, operation: $0.operation, observed: afterFold) }
        let fold = await reopened.changeThreadPreference(.fold, to: true, from: beforeFold, using: next)
        precondition(fold.status == .confirmed && reopened.isFolded(group) && !reopened.isPinned(group))
        precondition(!reopened.isFolded(direct))
        let listing = reopened.conversationListing("", categories: [])
        precondition(listing.totalUnread == reopened.unread(in: direct))
        precondition(ThreadPreferences.validThread("p@openim") && !ThreadPreferences.validThread("a@b@openim"))
        var directFold = state(stamp:"e", pinned:false, muted:false)
        directFold.directFolded = false
        directFold.canFold = true
        precondition(!directFold.valid(for: direct, own: account) && !directFold.supports(.fold))
        print("Thread preference checks passed: account scope, verified list sorting, fold consent, ambiguous receipts, and no replay.")
    }
}
