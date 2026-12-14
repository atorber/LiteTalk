import Foundation
import SQLite3

@main
private enum SQLiteInboxChecks {
    @MainActor
    static func main() async throws {
        if CommandLine.arguments.dropFirst().first == "--archive-recovery" {
            try await archiveRecovery()
            try await journalCapacity()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--receive-recovery" {
            try await receiveRecovery()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--deletion-scope" {
            try await deletionScope()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--cleanup-retry" {
            try await cleanupRetry()
            try await cleanupOwnership()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--private-cleanup" {
            try await privateCleanup()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--send-after-deletion" {
            try await sendAfterDeletion()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--payment-status" {
            try await paymentStatus()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--local-records" {
            try await localRecords()
            return
        }
        if CommandLine.arguments.dropFirst().first == "--call-journal" {
            try await callJournal()
            return
        }
        if CommandLine.arguments.count == 3 {
            try await benchmark(CommandLine.arguments[1], at: URL(fileURLWithPath: CommandLine.arguments[2]))
            return
        }
        let account = "sqlite_inbox_fixture"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        if CommandLine.arguments.dropFirst().first == "--reliable-directory" {
            try await reliableDirectory(at: root)
            try await largeDirectory(at: root)
            try mediaFairness(at: root)
            return
        }
        if CommandLine.arguments.dropFirst().first == "--directory-tables" {
            try await directoryTables(at: root)
            return
        }
        if CommandLine.arguments.dropFirst().first == "--arrival-upgrade" {
            try await arrivalUpgrade(at: root)
            try await uploadOrdering(at: root)
            try variantRetries(at: root)
            return
        }
        if CommandLine.arguments.dropFirst().first == "--durable-sync" {
            try await durableSync(at: root)
            return
        }
        if CommandLine.arguments.dropFirst().first == "--visible-media" {
            try await visibleMediaDuringSend(at: root)
            return
        }
        if CommandLine.arguments.dropFirst().first == "--conversation-read" {
            try await scrollReads(at: root)
            try await firstReadDuringSync(at: root)
            try await readJournal(at: root)
            return
        }
        try await durableSync(at: root.appendingPathComponent("durable-sync"))
        try await directoryTables(at: root.appendingPathComponent("directory-tables"))
        try await reliableDirectory(at: root)
        try await largeDirectory(at: root)
        try mediaFairness(at: root)
        let legacy = DiskInbox(url: root.appendingPathComponent("account-inbox-v1.json"), liveCheckpoint: true)
        let pageLimit = TestPageLimit()
        let db = SQLiteInbox(legacy: legacy, testPageLimit: { pageLimit.value })
        let last = InboxSnapshot.maxMessages
        var snapshot = InboxSnapshot(account: account)
        snapshot.cursor = [7, 11, 255]
        snapshot.messages = (1...last).map { row($0) }
        snapshot.pinned = ["fixture_peer"]
        snapshot.unread = ["fixture_peer": 1]
        snapshot.unreadMessageKeys = [row(last).key]
        try legacy.save(JSONEncoder().encode(snapshot))
        let originalFile = try Data(contentsOf: legacy.url)

        var permittedCalls = 0
        let cancelled = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) {
            permittedCalls += 1
            return permittedCalls == 1
        }
        precondition(cancelled == nil && !FileManager.default.fileExists(atPath: db.url.path))
        pageLimit.set(1)
        let migrationNoSpace = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        pageLimit.set(nil)
        precondition(!migrationNoSpace.hasOpenLiveInbox && migrationNoSpace.storageSpaceShortage)
        let afterFailedMigration = try db.load(account: account)
        precondition(afterFailedMigration.generation == nil && afterFailedMigration.snapshot == snapshot)
        let rolledBackSource = try Data(contentsOf: legacy.url)
        precondition(rolledBackSource == originalFile)

        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let migrated = try db.load(account: account)
        precondition(store.hasOpenLiveInbox && migrated.snapshot == snapshot && migrated.generation == 1)
        let recent = try store.timelinePage("fixture_peer")
        precondition(recent.hasOlder && recent.rows == Array(snapshot.messages.suffix(60)))
        let earlier = try store.timelinePage("fixture_peer", before: recent.rows.first)
        precondition(earlier.rows == Array(snapshot.messages[(last - 120)..<(last - 60)]))
        precondition(store.conversationListing("", categories: []).latest["fixture_peer"]?.id == String(last))
        precondition(!store.snapshot.didReadDeferredMessages)
        let allocated = db.footprint()
        precondition(!allocated.partial && allocated.fileCount >= 2 && allocated.allocatedBytes > 0)
        precondition(db.retainedLegacyFootprint()?.logicalBytes == Int64(originalFile.count))

        // This trigger catches an accidental rewrite of an untouched row. No
        // trigger interferes with inserting the next message or the cursor.
        try sql(db.url, """
            CREATE TRIGGER reject_old_row_update BEFORE UPDATE ON messages WHEN OLD.message='1'
            BEGIN SELECT RAISE(ABORT, 'untouched message was rewritten'); END;
            """)
        var didCommit = false
        await store.refreshLive(authorized: { true }, didCommit: { didCommit = true }) { cursor in
            precondition(cursor == snapshot.cursor)
            return .init(cursor: [8], hasMore: false, messages: [row(last + 1)], deferred: [])
        }
        precondition(!store.snapshot.didReadDeferredMessages)
        let advanced = try db.load(account: account)
        precondition(didCommit && advanced.generation == 2)
        precondition(advanced.snapshot == store.snapshot && store.snapshot.cursor == [8])
        precondition(store.snapshot.messages.count == last + 1 && store.snapshot.messages.first == row(1))

        // Force a failure only after row statements have run: no visible
        // partial row/cursor changes, including across a new connection.
        try sql(db.url, """
            CREATE TRIGGER reject_state_update BEFORE UPDATE ON inbox_state
            BEGIN SELECT RAISE(ABORT, 'failed cursor write'); END;
            """)
        didCommit = false
        await store.refreshLive(authorized: { true }, didCommit: { didCommit = true }) { cursor in
            precondition(cursor == [8])
            return .init(cursor: [9], hasMore: false, messages: [row(last + 2)], deferred: [])
        }
        let afterFailure = try db.load(account: account)
        precondition(!didCommit && store.snapshot == advanced.snapshot && afterFailure.snapshot == advanced.snapshot)
        precondition(afterFailure.generation == advanced.generation)
        try sql(db.url, "DROP TRIGGER reject_state_update")

        // A per-connection SQLite page budget intentionally induces SQLITE_FULL
        // without filling the developer machine's filesystem.
        pageLimit.set(1)
        await store.refreshLive(authorized: { true }, didCommit: { didCommit = true }) { cursor in
            precondition(cursor == [8])
            return .init(cursor: [9], hasMore: false,
                         messages: [row(last + 2, body: String(repeating: "x", count: 256 * 1024))], deferred: [])
        }
        pageLimit.set(nil)
        let afterFull = try db.load(account: account)
        precondition(!didCommit && store.storageSpaceShortage && store.status == .storageLimit)
        precondition(afterFull.snapshot == advanced.snapshot && afterFull.generation == advanced.generation)

        await store.refreshLive(authorized: { true }, didCommit: { didCommit = true }) { cursor in
            precondition(cursor == [8])
            return .init(cursor: [9], hasMore: false, messages: [row(last + 2)], deferred: [])
        }
        let reopened = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(didCommit && !store.storageSpaceShortage && reopened.snapshot == store.snapshot)
        precondition(reopened.snapshot.cursor == [9] && reopened.snapshot.messages.count == last + 2)
        do {
            _ = try db.save(advanced.snapshot!, replacing: advanced.snapshot!, generation: advanced.generation!)
            preconditionFailure("stale writer advanced SQLite")
        } catch InboxError.conflictingReplay {}
        let retained = try Data(contentsOf: legacy.url)
        precondition(retained == originalFile)

        do {
            _ = try db.load(account: "wrong_account")
            preconditionFailure("opened another account's SQLite rows")
        } catch InboxError.invalidSnapshot {}
        try sql(db.url, "PRAGMA user_version=99")
        do {
            _ = try db.load(account: account)
            preconditionFailure("unsupported database fell back to the older legacy cursor")
        } catch InboxError.invalidSnapshot {}
        // Simulate losing the whole SQLite directory while the old JSON
        // and independent migration marker survive.
        try FileManager.default.removeItem(at: db.directory)
        do {
            _ = try db.load(account: account)
            preconditionFailure("missing migrated database reopened stale legacy history")
        } catch InboxError.missingDatabase {}
        let missing = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(!missing.hasOpenLiveInbox && missing.storageDatabaseMissing)
        precondition(!FileManager.default.fileExists(atPath: db.directory.path))
        let preservedSource = try Data(contentsOf: legacy.url)
        precondition(preservedSource == originalFile)
        try await sendAfterDeletion()
        try await echoDedupe(at: root)
        try await scrollReads(at: root)
        try await firstReadDuringSync(at: root)
        try await readJournal(at: root)
        try await scopedSyncAndSearch(at: root)
        try await fullTextSearch(at: root)
        print("SQLite inbox: indexed paging and echo dedupe, migration, per-row writes, >24,000 rows, transaction rollback, SQLITE_FULL, retry, missing database and account/generation isolation passed.")
    }

    @MainActor
    private static func interleavedDirectory(at root: URL) async throws {
        let owner = "directory_owner", friend = "friend_peer", other = "other_peer", room = "group@chatroom"
        let a = "known_a", b = "known_b", c = "known_c", d = "known_d"
        let disk = DiskInbox(url: root.appendingPathComponent("interleaved.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: owner, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        await store.refreshDirectory(authorized: { true }) { _ in
            .init(contacts: 6, rooms: 1, more: false, identities: [friend, other, room, a, b, c, d])
        }
        let incoming = SyncPage(cursor: [1], hasMore: false, messages: [], deferred: [],
            contactRemovals: [a, b], contactHints: [a, b], directoryDigest: String(repeating: "e", count: 64),
            directoryEvents: [.init(position: 0, kind: .remove, peer: a), .init(position: 1, kind: .lookup, peer: a),
                              .init(position: 2, kind: .lookup, peer: b), .init(position: 3, kind: .remove, peer: b)])
        await store.refreshLive(authorized: { true }) { _ in incoming }
        let contacts = ContactChangePage(cursor: Data([1]), more: false, events: [
            .init(kind: .remove, peer: c), .init(kind: .lookup, peer: c),
            .init(kind: .lookup, peer: d), .init(kind: .remove, peer: d)], deferred: [])
        precondition(store.applyContactChanges(contacts, since: store.snapshot))
        precondition([a,b,c,d].allSatisfy { store.isContactRemoved($0) })
        precondition(store.snapshot.contactChanges?.pending == [a,c])
        let proof = ContactChangeObservation(profile: .init(id: a, displayName: "A"), member: true, preferences: nil)
        precondition(store.applyContactChangeObservation(proof, peer: a, since: store.snapshot))
        await store.refreshLive(authorized: { true }) { _ in incoming }
        precondition(!store.isContactRemoved(a) && store.snapshot.contactChanges?.pending == [c])
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [], deferred: [], contactHints: [b, "unknown_peer"])
        }
        precondition(store.isContactRemoved(b) && !store.canMessageIdentity(b))
        precondition(store.snapshot.contactChanges?.pending == [b,c])

        let handoff = ContactChangePage(cursor: Data([2]), more: false, events: [
            .init(kind: .remove, peer: friend), .init(kind: .depart, peer: room),
            .init(kind: .remove, peer: other)], deferred: [.init(kind: 23, payload: Data([1]))],
            rosterVersions: [room: 12], announcementVersions: [room: 12])
        var checks = 0
        let finished = await store.receiveContactPage(handoff, since: store.snapshot) {
            checks += 1
            return checks == 1
        }
        precondition(!finished)
        let hash = String(repeating: "d", count: 64)
        // Even a successful verification that changes no profile fields is newer.
        precondition(store.observeContactRemoval(.init(peer: friend, version: hash, member: true), requested: friend))
        let group = GroupManagementSnapshot(room: room, version: hash, title: "Group",
            roster: .init(room: room, version: 9, complete: true, members: [
                .init(id: owner, displayName: "Owner", role: .owner)]), canRemove: true)
        precondition(store.rememberGroupManagement(group, requested: room))
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        precondition(!store.observeContactRemoval(.init(peer: other, version: hash, member: true), requested: other))
        try sql(db.url, "DROP TRIGGER deny")
        let reopened = await open()
        let recovered = await reopened.receiveContactPage(nil, since: reopened.snapshot) { true }
        precondition(recovered && reopened.snapshot.contactChanges?.cursor == Data([2]))
        precondition(reopened.snapshot.contactChanges?.ignoredCount == 1 && reopened.isContactRemoved(other))
        precondition(!reopened.isContactRemoved(friend) && !reopened.isGroupDeparted(room))
        precondition(reopened.roster(for: room)?.version == 9 && reopened.roster(for: room)?.complete == true)
        precondition(reopened.snapshot.directory?.announcementRefreshVersions?[room] == nil)
        precondition(reopened.snapshot.contactChanges?.pending == [b,c])
        let later = ContactChangePage(cursor: Data([3]), more: false, events: [
            .init(kind: .remove, peer: friend), .init(kind: .depart, peer: room)], deferred: [])
        precondition(reopened.applyContactChanges(later, since: reopened.snapshot))
        precondition(reopened.isContactRemoved(friend) && reopened.isGroupDeparted(room))
        print("Directory interleaving: wire order, scoped proofs, rollback, unrelated removal, later departure passed.")
    }

    private static func file(_ thread: String, _ sender: String?, notice: Bool) -> ChatMessage {
        .init(id: notice ? "801" : "804", threadID: thread, body: "文件", outgoing: false,
              timestamp: notice ? 1700000100 : 1700000105, groupSenderID: sender,
              attachedFile: .init(name: "report.pdf", byteCount: 4096,
                                  protectedPacket: notice ? nil : Data([1,2,3]), uploading: notice ? true : nil),
              overwriteNewMsgId: notice ? nil : "801")
    }

    @MainActor
    private static func arrivalUpgrade(at root: URL) async throws {
        let account = "arrival_owner", peer = "arrival_peer", packet = Data([0x55])
        let disk = DiskInbox(url: root.appendingPathComponent("arrival.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        func photo(_ id: String, _ variants: [PictureVariant], at time: Double = 100) -> ChatMessage {
            .init(id: id, threadID: peer, body: "图片", outgoing: false, timestamp: time,
                  attachedImage: .init(variants: variants, protectedPacket: variants.isEmpty ? nil : packet))
        }
        func offers(_ ready: Bool) -> [ChatMessage] {
            [
                .init(id: "5001", threadID: peer, body: "文件", outgoing: false, timestamp: 100,
                      attachedFile: .init(name: "fixture.pdf", byteCount: 1024, protectedPacket: ready ? packet : nil)),
                photo("5002", ready ? [.standard] : []),
                .init(id: "5003", threadID: peer, body: "视频", outgoing: false, timestamp: 101,
                      attachedVideo: .init(seconds: 15, copies: ready ? [.init(kind: .standard, byteCount: 4096)] : [],
                                           protectedPacket: ready ? packet : nil)),
                photo("5004", ready ? [.standard] : [], at: 1),
                photo("5005", ready ? [.thumbnail, .standard] : [.thumbnail])
            ]
        }
        let store = await open()
        let scope: ClosedRange<TimeInterval> = 90...110
        await store.refreshLive(authorized: { true }, queueReceivedMedia: true, mediaArrivalWindow: scope) { _ in
            .init(cursor: [1], hasMore: false, messages: offers(false), deferred: [])
        }
        let initial = try db.mediaArrivals(account: account)
        precondition(initial.count == 1 && initial[0].key == offers(false).last!.key && store.unread(in: peer) == 5)
        let thumb = AutomaticMediaItem.Slot.Kind.preview(.thumbnail).arrivalBit
        try db.updateMediaArrival(initial[0], account: account, bit: thumb, retry: true, now: Date(timeIntervalSinceNow: 60))
        let prior = try db.nextMediaArrival(account: account)!
        func enrich(_ seq: UInt8) async {
            await store.refreshLive(authorized: { true }, queueReceivedMedia: true, mediaArrivalWindow: scope) { _ in
                .init(cursor: [seq], hasMore: false, messages: offers(true), deferred: [])
            }
        }
        try sql(db.url, "CREATE TRIGGER deny_arrival BEFORE INSERT ON received_media_work BEGIN SELECT RAISE(ABORT,'stop'); END")
        await enrich(2)
        try sql(db.url, "DROP TRIGGER deny_arrival")
        precondition(store.snapshot.cursor == [1] && store.lastMediaArrivals.isEmpty)
        await enrich(2)
        precondition(store.snapshot.cursor == [2] && store.unread(in: peer) == 5 && store.lastReceiveCode == .replay)
        try db.updateMediaArrival(prior, account: account, bit: nil) // stale cleanup
        let queue = try db.mediaArrivals(account: account)
        precondition(Set(queue.map(\.key.serverOrLocalID)) == ["5001","5002","5003","5005"])
        let upgraded = queue.first { $0.key == prior.key }!
        precondition(upgraded.id == prior.id && upgraded.revision > prior.revision && upgraded.retries == prior.retries)
        precondition(upgraded.readyAt < prior.readyAt && !upgraded.canStart(thumb, at: Date()))
        await enrich(3)
        let replay = try db.mediaArrivals(account: account)
        precondition(replay == queue && store.lastMediaArrivals.isEmpty)
        let reopened = await open()
        let rows = try await reopened.mediaArrivalRows(Set(queue.map(\.key)))
        precondition(rows.count == 4 && rows.values.allSatisfy(AutomaticMediaItem.supportsDurableArrival))
        await reopened.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in
            .init(cursor: [4], hasMore: false, messages: [], deferred: [], recalls: [prior.key])
        }
        let remaining = try db.mediaArrivals(account: account)
        precondition(remaining.count == 3 && !remaining.contains { $0.key == prior.key })
        print("Media enrichment: file, photo, movie, new quality, window, rollback, stale worker, replay, restart and recall passed.")

        // Complete before the old position file is first imported. The final
        // row is deliberately outside the newest timeline window.
        let old = file(peer, nil, notice: true), final = file(peer, nil, notice: false)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [5], hasMore: false, messages: [old], deferred: [])
        }
        let legacy = DiskInbox(url: root.appendingPathComponent("arrival.reading-positions-v1.json"))
        var positions = try ConversationReadingPositions.load(account: account, from: legacy)
        positions.remember(old.key, for: peer)
        try positions.save(to: legacy)
        let newer = (805...874).map { id in
            ChatMessage(id: String(id), threadID: peer, body: "text", outgoing: false, timestamp: final.timestamp + Double(id))
        }
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [6], hasMore: false, messages: [final] + newer, deferred: [])
        }
        let beforeImport = try db.localRecords(account, .reading)
        precondition(beforeImport == nil)
        let live = await open()
        let latest = try await live.loadTimeline(peer, request: .latest)
        precondition(latest.rows.count == 60 && !latest.rows.contains { $0.key == final.key })
        let target = live.savedReadingTarget(in: peer)
        precondition(target == final.key)
        let saved = try db.localRecords(account, .reading)!
        let persisted = try JSONDecoder().decode(MessageKey.self, from: saved[0].value)
        precondition(persisted == final.key)
        let context = try await live.loadTimeline(peer, request: .around(persisted))
        precondition(context.rows.contains { $0.key == final.key } && context.hasNewer)
        let afterRestart = await open()
        precondition(afterRestart.savedReadingTarget(in: peer) == final.key)
        print("Legacy reading position: post-replacement import beyond 60 rows, stored key, navigation and restart passed.")
    }

    @MainActor
    private static func uploadOrdering(at root: URL) async throws {
        let account = "upload_owner", before = "before_peer", after = "after_peer", peer = "timeline_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("uploads.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let old = file(peer, nil, notice: true), final = file(peer, nil, notice: false)
        let middle = ChatMessage(id: "802", threadID: peer, body: "text", outgoing: false, timestamp: old.timestamp)
        let early = file(before, nil, notice: true), late = file(after, nil, notice: true)
        let earlyFile = file(before, nil, notice: false), lateFile = file(after, nil, notice: false)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [old, middle, early, late], deferred: [])
        }
        store.rememberConversationReadingAnchor(old.key, in: peer)
        let page = SyncPage(cursor: [2], hasMore: false, messages: [earlyFile, lateFile, final], deferred: [],
                            recalls: [early.key, late.key], recallOffsets: [0,2])
        var invalid = page
        invalid.recallOffsets = [2,1]
        await store.refreshLive(authorized: { true }) { _ in invalid }
        precondition(store.snapshot.cursor == [1] && !store.isRecalled(early.key))
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        await store.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in page }
        try sql(db.url, "DROP TRIGGER deny")
        precondition(store.conversationReadingAnchor(in: peer, history: store.history(peer)) == old.key)
        await store.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in page }
        let reopened = await open()
        let history = reopened.history(peer)
        precondition(history.map(\.id) == [final.id, middle.id] && reopened.unread(in: peer) == 2)
        precondition(history.first?.date == old.date && history.first?.timestamp == final.timestamp)
        precondition(reopened.conversationReadingAnchor(in: peer, history: history) == final.key)
        let generation = try db.load(account: account, light: true).generation!
        let window = try db.page(thread: peer, account: account, generation: generation)
        let next = try db.page(thread: peer, after: history[0], account: account, generation: generation)
        precondition(window.rows == history && next.rows == [middle])
        let refreshed = try db.window(thread: peer, request: .refresh([old, middle], includeLatest: false),
                                      account: account, generation: generation)
        precondition(refreshed.rows == history && refreshed.latest.isEmpty)
        precondition(reopened.savedReadingTarget(in: peer) == final.key)
        let boundary = try db.readBoundary(thread: peer, account: account, generation: generation)
        precondition(boundary?.serverID == final.id && boundary?.throughTime == UInt32(final.timestamp))
        precondition(!reopened.isRecalled(earlyFile.key) && reopened.isRecalled(lateFile.key))
        let arrivals = try db.mediaArrivals(account: account)
        precondition(Set(arrivals.map(\.key)) == [earlyFile.key, final.key])
        await reopened.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in page }
        precondition(reopened.history(peer) == history && !reopened.isRecalled(earlyFile.key))
        precondition(reopened.unread(in: after) == 0 && reopened.file(for: lateFile.key) == nil)
        let newer = (900...965).map { id in
            ChatMessage(id: String(id), threadID: peer, body: "fixture", outgoing: false,
                        timestamp: final.timestamp + Double(id))
        }
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: newer, deferred: [])
        }
        let anchored = await open()
        let target = anchored.savedReadingTarget(in: peer)!
        let context = try await anchored.loadTimeline(peer, request: .around(target))
        precondition(target == final.key && context.rows.first?.key == target && context.hasNewer)
        precondition(anchored.conversationReadBoundary(peer)?.serverID == "965")
        let reverse = file("file_first", nil, notice: false), stale = file("file_first", nil, notice: true)
        await anchored.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in
            .init(cursor: [4], hasMore: false, messages: [reverse, stale], deferred: [])
        }
        let existing = try db.mediaArrivals(account: account).first { $0.key == final.key }!
        try db.updateMediaArrival(existing, account: account, bit: 1, retry: true)
        await anchored.refreshLive(authorized: { true }) { _ in
            .init(cursor: [5], hasMore: false, messages: [], deferred: [], recalls: [old.key, stale.key])
        }
        let remaining = try db.mediaArrivals(account: account)
        precondition(anchored.isRecalled(final.key) && !anchored.isRecalled(reverse.key))
        precondition(!remaining.contains { $0.key == final.key } && remaining.contains { $0.key == reverse.key })
        print("Uploads: ordered recalls, invalid ordinal, anchor rollback, equal-second paging, raw read stamp and replay passed.")
    }

    private static func variantRetries(at root: URL) throws {
        let account = "retry_owner"
        let disk = DiskInbox(url: root.appendingPathComponent("variant.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let state = InboxSnapshot(account: account)
        let generation = try db.initialize(state)
        try db.ensureTimeline(account: account, generation: generation)
        try db.finishMigration()
        let image = AttachedPicture(variants: [.thumbnail, .standard, .original], protectedPacket: Data([0x55]))
        let message = ChatMessage(id: "91", threadID: "fixture_peer", body: "图片", outgoing: false,
                                  timestamp: 1, attachedImage: image)
        let plans = AutomaticMediaItem.plans(message, policy: .init(mode: .wifi, limitBytes: 1_048_576),
                                             originalBytes: { 1024 }) { kind, _ in kind == "standard" ? 512 : 128 }
        precondition(plans.count == 2)
        let preview = plans[0].slot.kind.arrivalBit, original = plans[1].slot.kind.arrivalBit
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        func read() throws -> SQLiteInbox.MediaArrival {
            try SQLiteInbox(legacy: disk).nextMediaArrival(account: account)!
        }
        // Seed an actual pre-upgrade retry and verify the first write carries it forward.
        try sql(db.url, """
            CREATE TABLE received_media_work(
                id INTEGER PRIMARY KEY AUTOINCREMENT, thread TEXT NOT NULL, message TEXT NOT NULL,
                completed INTEGER NOT NULL DEFAULT 0, retry_bit INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0, ready_at REAL NOT NULL DEFAULT 0, UNIQUE(thread,message));
            CREATE INDEX received_media_ready ON received_media_work(ready_at,id);
            CREATE INDEX received_media_retries ON received_media_work(ready_at,id) WHERE retry_bit<>0;
            INSERT INTO received_media_work(thread,message,retry_bit,attempts,ready_at)
                VALUES('fixture_peer','91',\(preview),1,1800000000);
            CREATE TRIGGER stop_retry BEFORE UPDATE ON received_media_work BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        let first = try read()
        precondition(first.attempts == 1 && first.readyAt == now)
        do {
            try db.updateMediaArrival(first, account: account, bit: preview, retry: true, now: now)
            preconditionFailure("committed a denied retry")
        } catch InboxError.invalidSnapshot {}
        let unchanged = try read()
        precondition(unchanged == first)
        try sql(db.url, "DROP TRIGGER stop_retry")
        do {
            try db.updateMediaArrival(first, account: "different_owner", bit: nil)
            preconditionFailure("cross-account cleanup")
        } catch InboxError.conflictingReplay {}
        try db.updateMediaArrival(first.pending(plans), account: account, bit: preview, retry: true, now: now)
        let second = try read()
        precondition(second.readyAt == now && second.retryAt == now.addingTimeInterval(15))
        precondition(!second.canStart(preview, at: now) && second.canStart(original, at: now))
        let notDue = try db.mediaArrivals(account: account, retriesDueBy: now)
        precondition(notDue.isEmpty)
        try db.updateMediaArrival(second.pending(plans), account: account, bit: original, retry: true, now: now)
        let both = try read()
        precondition(both.retry(for: preview)?.attempts == 2 && both.retry(for: original)?.attempts == 1)
        precondition(both.readyAt == now.addingTimeInterval(5))
        try db.updateMediaArrival(both.pending(plans), account: account, bit: original, now: both.readyAt)
        let last = try read()
        precondition(last.completed == original && last.retryBit == preview && last.attempts == 2)
        precondition(last.readyAt == second.retryAt)
        try db.updateMediaArrival(second, account: account, bit: nil)
        let stillThere = try read()
        precondition(stillThere == last)
        try db.updateMediaArrival(last, account: account, bit: preview, retry: true, now: last.readyAt)
        let settled = try read()
        precondition(settled.completed == preview | original && settled.retries.isEmpty)
        try sql(db.url, "UPDATE received_media_work SET revision=revision+1")
        try db.updateMediaArrival(settled, account: account, bit: nil)
        let protected = try read()
        precondition(protected.revision == settled.revision + 1)
        try db.updateMediaArrival(protected, account: account, bit: nil)
        let cleared = try db.mediaArrivals(account: account)
        precondition(cleared.isEmpty)
        _ = try db.save(state, replacing: state, generation: generation, mediaArrivals: [message.key])
        let replacement = try read()
        precondition(replacement.id != protected.id)
        try db.updateMediaArrival(replacement.pending(plans), account: account, bit: original, retry: true, now: now)
        let waiting = try read()
        try db.updateMediaArrival(waiting.pending(plans), account: account, bit: preview, retry: true, now: now)
        try db.clearMediaArrivals(account: account, mask: original)
        let partial = try read()
        precondition(partial.retry(for: original) == nil && partial.retry(for: preview)?.attempts == 1)
        precondition(!partial.canStart(preview, at: now) && partial.completed & original != 0)
        try db.clearMediaArrivals(account: account, mask: DownloadCacheCategory.pictures.arrivalMask)
        let removed = try read()
        precondition(removed.retries.isEmpty && removed.completed & preview != 0)
        print("Media variants: legacy deadline, parallel offers, per-quality retries, stale cleanup and restart passed.")
    }

    @MainActor
    private static func reliableDirectory(at root: URL) async throws {
        try await interleavedDirectory(at: root)
        let owner = "owner", peer = "peer", room = "group@chatroom"
        let disk = DiskInbox(url: root.appendingPathComponent("reliable.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: owner, disk: disk, sqlite: db) { true }!
        }
        func changes(_ cursor: UInt8, _ tag: String, _ held: [DeferredContactChange] = []) -> ContactChangePage {
            .init(cursor: Data([cursor]), more: false, events: [], deferred: held,
                  batchDigest: String(repeating: tag, count: 64), eventPositions: [])
        }
        func lookup(_ cursor: UInt8) -> ContactChangePage {
            .init(cursor: Data([cursor]), more: false, events: [.init(kind: .lookup, peer: peer)],
                  deferred: [], batchDigest: String(repeating: String(cursor), count: 64), eventPositions: [0])
        }
        let store = await open()
        await store.refreshDirectory(authorized: { true }) { _ in
            .init(contacts: 1, rooms: 1, more: false, identities: [peer, room])
        }
        precondition(store.applyContactChanges(lookup(1), since: store.snapshot))
        let digest = String(repeating: "b", count: 64)
        let page = SyncPage(cursor: [2], hasMore: false, messages: [], deferred: [],
            contactRemovals: [peer], groupDepartures: [room], directoryDigest: digest,
            directoryEvents: [.init(position: 2, kind: .remove, peer: peer), .init(position: 4, kind: .depart, peer: room)])
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        await store.refreshLive(authorized: { true }) { _ in page }
        precondition(!store.isContactRemoved(peer) && !store.isGroupDeparted(room))
        try sql(db.url, "DROP TRIGGER deny")
        await store.refreshLive(authorized: { true }) { _ in page }
        precondition(store.isContactRemoved(peer) && store.isGroupDeparted(room))
        precondition(store.snapshot.contactChanges?.pending.contains(peer) == false)
        precondition(store.applyContactChanges(lookup(2), since: store.snapshot))
        let observation = ContactChangeObservation(profile: .init(id: peer, displayName: "Known"), member: true, preferences: nil)
        precondition(store.applyContactChangeObservation(observation, peer: peer, since: store.snapshot))
        let group = GroupManagementSnapshot(room: room, version: digest, title: "Group",
            roster: .init(room: room, version: 2, complete: true, members: [
                .init(id: owner, displayName: "Owner", role: .owner), .init(id: peer, displayName: "Known")
            ]), canRemove: true)
        precondition(store.rememberGroupManagement(group, requested: room))
        let fresh = await open()
        await fresh.refreshLive(authorized: { true }) { _ in page }
        precondition(!fresh.isContactRemoved(peer) && !fresh.isGroupDeparted(room))
        precondition(fresh.roster(for: room)?.members.count == 2 && fresh.snapshot.cursor == [2])
        var malformed = page
        malformed.directoryDigest = String(repeating: "c", count: 64)
        malformed.directoryEvents = [.init(position: 2, kind: .remove, peer: "other")]
        await fresh.refreshLive(authorized: { true }) { _ in malformed }
        precondition(!fresh.isContactRemoved(peer) && !fresh.isGroupDeparted(room))
        let held = (0..<513).map { DeferredContactChange(kind: Int32(1000 + $0), payload: Data(repeating: 7, count: 1100)) }
        let big = changes(3,"c",held)
        let before = fresh.snapshot
        try sql(db.url, """
            CREATE TRIGGER fail_last_chunk BEFORE INSERT ON contact_archive
            WHEN NEW.kind=1512 BEGIN SELECT RAISE(ABORT,'stop'); END
            """)
        let partial = await fresh.receiveContactPage(big, since: before) { true }
        precondition(!partial)
        let pending = try db.load(account: owner)
        precondition(pending.snapshot?.contactChanges == before.contactChanges)
        let staged = try db.stagedContacts(prior: Data([2]), account: owner, generation: pending.generation!)
        precondition(staged?.deferred == held && staged?.cursor == Data([3]))
        for (who, expected, cursor) in [(owner + "_other", pending.generation!, UInt8(2)),
                                        (owner, pending.generation! + 1, 2), (owner, pending.generation!, 9)] {
            do {
                _ = try db.stagedContacts(prior: Data([cursor]), account: who, generation: expected)
                preconditionFailure("staged contact page escaped its scope")
            } catch InboxError.conflictingReplay {} catch InboxError.invalidSnapshot {}
        }
        precondition(!fresh.applyContactChanges(changes(4,"d"), since: fresh.snapshot))
        try sql(db.url, "DROP TRIGGER fail_last_chunk")
        let recovered = await open()
        let denied = await recovered.receiveContactPage(nil, since: recovered.snapshot) { false }
        precondition(!denied && recovered.snapshot.contactChanges?.cursor == Data([2]))
        let finished = await recovered.receiveContactPage(nil, since: recovered.snapshot) { true }
        precondition(finished)
        precondition(recovered.snapshot.contactChanges?.archivedCount == held.count)
        precondition(recovered.applyContactChanges(big, since: recovered.snapshot))
        precondition(recovered.applyContactChanges(changes(4,"d",[held[0]]), since: recovered.snapshot))
        precondition(!recovered.applyContactChanges(big, since: recovered.snapshot))
        precondition(!recovered.applyContactChanges(changes(3,"e"), since: recovered.snapshot))
        precondition(!recovered.applyContactChanges(changes(5,"f",[.init(kind: 8, payload: Data(count: 262145))]),
                                                    since: recovered.snapshot))
        let final = try db.load(account: owner)
        let cleared = try db.stagedContacts(prior: Data([4]), account: owner, generation: final.generation!)
        precondition(cleared == nil && final.snapshot?.contactChanges?.cursor == Data([4]))
        precondition(final.snapshot?.contactChanges?.archivedCount == held.count)
        let legacyRemoval = ContactChangePage(cursor: Data([5]), more: false,
            events: [.init(kind: .remove, peer: peer)], deferred: [])
        precondition(recovered.applyContactChanges(legacyRemoval, since: recovered.snapshot))
        precondition(recovered.applyContactChanges(lookup(5), since: recovered.snapshot))
        precondition(recovered.applyContactChangeObservation(observation, peer: peer, since: recovered.snapshot))
        precondition(recovered.applyContactChanges(legacyRemoval, since: recovered.snapshot))
        precondition(!recovered.isContactRemoved(peer))
        let stale = await fresh.receiveContactPage(lookup(6), since: fresh.snapshot) { true }
        precondition(!stale)
        print("Reliable directory: NewSync replay after restoration, peer/room scope, 513 opaque packets, tail rollback, restart recovery and cursor fencing passed.")
    }

    @MainActor
    private static func largeDirectory(at root: URL) async throws {
        let account = "fixture_owner", extra = "extra_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("inventory.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let peers = (0..<10_000).map { "fixture_\($0)" }
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        // Create a v6 database with the earlier inline contacts, then fail
        // the first migration after the new rows have been written.
        var initial = InboxSnapshot(account: account)
        initial.contactChanges = .init(cursor: Data([1]), pending: [extra])
        initial.directory = DirectoryCache()
        let generation = try db.initialize(initial)
        try db.ensureTimeline(account: account, generation: generation)
        try db.finishMigration()
        var legacy = DirectoryCache()
        legacy.identities = Set(peers)
        for peer in peers { legacy.contacts[peer] = .init(id: peer, displayName: "Fixture") }
        let encoded = String(decoding: try JSONEncoder().encode(legacy), as: UTF8.self)
        try sql(db.url, """
            UPDATE inbox_state SET value=CAST(json_set(CAST(value AS TEXT),'$.directory',json('\(encoded)')) AS BLOB);
            CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        let store = await open()
        precondition(store.snapshot.sqliteInventory == nil && store.snapshot.directory?.contacts.count == 10_000)
        let preference = ThreadPreferences(thread: extra, version: String(repeating: "b", count: 64),
                                           pinned: false, muted: false, groupFolded: nil, canPin: true, canMute: true)
        let observed = ContactChangeObservation(profile: .init(id: extra, displayName: "Extra"), member: true,
                                                preferences: preference)
        let failed = await store.receiveContactObservation(observed, peer: extra, since: store.snapshot) { true }
        precondition(!failed)
        let previous = try db.load(account: account)
        precondition(previous.snapshot?.sqliteInventory == nil && previous.snapshot?.contactChanges?.pending == [extra])
        try sql(db.url, "DROP TRIGGER deny")
        let denied = await store.receiveContactObservation(observed, peer: extra, since: store.snapshot) { false }
        let written = await store.receiveContactObservation(observed, peer: extra, since: store.snapshot) { true }
        precondition(!denied && written)
        let reopened = await open()
        precondition(reopened.snapshot.directory?.identities.count == 10_001)
        precondition(reopened.snapshot.directory?.contacts.count == 10_001)
        precondition(reopened.snapshot.threadPreferences?[extra] == preference)
        precondition(reopened.snapshot.unmutedObservedAt?[extra] != nil)
        precondition(reopened.snapshot.contactChanges?.pending.isEmpty == true)
        precondition(!reopened.snapshot.didReadDeferredMessages)
        let unopened = reopened.snapshot
        try sql(db.url, "CREATE TRIGGER no_rewrite BEFORE UPDATE ON directory_profiles WHEN OLD.peer!='extra_peer' BEGIN SELECT RAISE(ABORT,'unrelated'); END")
        precondition(reopened.rememberContact(.init(id: extra, displayName: "Changed"), requested: extra))
        precondition(!unopened.didReadDeferredMessages && !reopened.snapshot.didReadDeferredMessages)
        let final = await open()
        precondition(final.snapshot.directory?.contacts[extra]?.displayName == "Changed")
        precondition(final.snapshot.directory?.contacts[peers[0]]?.displayName == "Fixture")
        let removed = Set(peers.prefix(257))
        let removalEvents = removed.sorted().enumerated().map {
            SyncDirectoryEvent(position: $0.offset, kind: .remove, peer: $0.element)
        }
        let removals = SyncPage(cursor: [7], hasMore: false, messages: [], deferred: [], contactRemovals: removed,
                                directoryDigest: String(repeating: "a", count: 64), directoryEvents: removalEvents)
        await final.refreshLive(authorized: { true }) { _ in removals }
        precondition(final.snapshot.directory?.removedContacts == removed && final.snapshot.cursor == [7])
        let last = await open()
        precondition(last.snapshot.directory?.removedContacts == removed && last.snapshot.directory?.contacts.count == 10_001)
        precondition(last.snapshot.directory?.identities.count == 10_001 - removed.count)
        precondition(last.snapshot.threadPreferences?[extra] == preference)
        print("Directory v7: v6 rollback, 10001 identities/profiles, preferences, incremental writes, 257 removals and restart passed.")
    }

    private static func mediaFairness(at root: URL) throws {
        try variantRetries(at: root)
        let account = "media_owner"
        let db = SQLiteInbox(legacy: DiskInbox(url: root.appendingPathComponent("fair.json"), liveCheckpoint: true))
        let snapshot = InboxSnapshot(account: account)
        let generation = try db.initialize(snapshot)
        try db.ensureTimeline(account: account, generation: generation)
        try db.finishMigration()
        let first = row(1).key, future = row(2).key
        let saved = try db.save(snapshot, replacing: snapshot, generation: generation, mediaArrivals: [first, future])
        let initial = try db.mediaArrivals(account: account)
        try db.updateMediaArrival(initial[0], account: account, bit: 1, retry: true, now: Date(timeIntervalSinceNow: -300))
        try db.updateMediaArrival(initial[1], account: account, bit: 2, retry: true, now: Date(timeIntervalSinceNow: 300))
        _ = try db.save(snapshot, replacing: snapshot, generation: saved.generation,
                        mediaArrivals: (3...162).map { row($0).key })
        let head = try db.nextMediaArrival(account: account)
        precondition(head?.key == first)
        try sql(db.url, "UPDATE received_media_work SET ready_at=0 WHERE retry_bit=0")
        let due = try db.mediaArrivals(account: account, retriesDueBy: .now)
        precondition(due.count == 1 && due[0].key == first && due[0].attempts == 1)
        try db.updateMediaArrival(due[0], account: account, bit: 1)
        let after = try db.mediaArrivals(account: account, retriesDueBy: .now)
        precondition(after.isEmpty)
        print("Media fairness: expired retry ahead of 160 arrivals, legacy zero timestamps and future retry exclusion passed.")
    }

    @MainActor
    private static func directoryTables(at root: URL) async throws {
        let account = "fixture_owner", peer = "fixture_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("directory.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let rooms = (0...40).map { "r\($0)@chatroom" }
        let members = (0..<500).map { GroupMember(id: "m\($0)", displayName: "Member") }
        let hints = ["knownA", "knownB"]
        var initial = InboxSnapshot(account: account)
        var directory = DirectoryCache()
        directory.identities.formUnion(rooms + hints)
        for room in rooms.prefix(40) {
            directory.storeRoster(.init(room: room, version: 1, complete: true, members: members))
        }
        initial.directory = directory
        initial.contactChanges = .init(cursor: Data([1]), pending: Set((0..<9999).map { "pending_\($0)" }))
        try disk.save(JSONEncoder().encode(initial))
        let s = await open()
        precondition(s.hasOpenLiveInbox && s.snapshot.directory?.rosters.isEmpty == true)
        precondition(s.snapshot.directory?.storedRosterVersions?.count == 40)
        let room = rooms.last!
        let roster = GroupRoster(room: room, version: 1, complete: true, members: members)
        precondition(s.rememberRoster(roster, requested: room))
        await s.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [], deferred: [], contactHints: Set(hints))
        }
        let fresh = await open()
        precondition(fresh.snapshot.contactChanges?.pending.count == 10001)
        precondition(fresh.snapshot.contactChanges?.pending.isSuperset(of: hints) == true)
        precondition(fresh.roster(for: room) == roster && fresh.snapshot.directory?.rosters.isEmpty == true)
        precondition(fresh.mutualGroups(with: "m0").count == 41)
        func page(_ kind: ContactChangeEvent.Kind, _ digest: String) -> ContactChangePage {
            .init(cursor: Data([2]), more: false, events: [.init(kind: kind, peer: peer)],
                  deferred: [.init(kind: 23, payload: Data([1]))],
                  batchDigest: String(repeating: digest, count: 64), eventPositions: [1])
        }
        let remove = page(.remove, "b")
        let observed = ContactChangeObservation(profile: .init(id: peer, displayName: "Fixture"), member: true, preferences: nil)
        precondition(fresh.applyContactChanges(page(.lookup, "a"), since: fresh.snapshot))
        precondition(fresh.applyContactChangeObservation(observed, peer: peer, since: fresh.snapshot))
        let before = fresh.snapshot
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        precondition(!fresh.applyContactChanges(remove, since: before))
        let replacement = GroupRoster(room: room, version: 2, complete: true, members: [members[1]])
        precondition(!fresh.rememberRoster(replacement, requested: room))
        try sql(db.url, "DROP TRIGGER deny")
        let next = await open()
        precondition(next.roster(for: room) == roster && !next.isContactRemoved(peer))
        precondition(next.applyContactChanges(remove, since: next.snapshot) && next.isContactRemoved(peer))
        precondition(next.applyContactChanges(page(.lookup, "c"), since: next.snapshot))
        precondition(next.applyContactChangeObservation(observed, peer: peer, since: next.snapshot))
        let restored = await open()
        let prior = restored.snapshot
        precondition(restored.applyContactChanges(remove, since: prior))
        precondition(!restored.isContactRemoved(peer) && restored.snapshot == prior)
        precondition(restored.applyContactChanges(page(.remove, "d"), since: restored.snapshot))
        precondition(restored.isContactRemoved(peer))
        precondition(restored.rememberRoster(replacement, requested: room))
        let updated = await open()
        precondition(updated.roster(for: room) == replacement && updated.mutualGroups(with: "m0").count == 40)
        precondition(updated.applyContactChanges(.init(cursor: Data([3]), more: false,
            events: [.init(kind: .depart, peer: room)], deferred: []), since: updated.snapshot))
        let after = await open()
        precondition(after.roster(for: room) == nil && after.snapshot.directory?.storedRosterVersions?.count == 40)
        precondition(after.mutualGroups(with: "m1").count == 40)
        precondition(after.snapshot.contactChanges?.pending.count == 10001)
        print("Directory v6: migration, 10001 pending, 41x500 members, per-room replacement/removal, receipt replay and rollback passed.")
    }

    @MainActor
    private static func durableSync(at root: URL) async throws {
        try await arrivalUpgrade(at: root)
        try await uploadOrdering(at: root)
        let account = "fixture_owner", peer = "fixture_peer", room = "group@chatroom"
        let disk = DiskInbox(url: root.appendingPathComponent("durable.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let notice = file(peer, nil, notice: true), done = file(peer, nil, notice: false)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [notice], deferred: [])
        }
        precondition(store.markRead(peer))
        func complete() async {
            await store.refreshLive(authorized: { true }) { _ in
                .init(cursor: [2], hasMore: false, messages: [done], deferred: [])
            }
        }
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        await complete()
        let rolled = try db.load(account: account).snapshot!
        precondition(rolled.messages == [notice] && rolled.cursor == [1])
        try sql(db.url, "DROP TRIGGER deny")
        await complete()
        let resumed = await open()
        precondition(resumed.unread(in: peer) == 0 && resumed.history(peer).map(\.id) == ["804"])
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [notice, file(room,"alice",notice:true),
                  file(room,"bob",notice:false)], deferred: [], recalls: [notice.key])
        }
        precondition(resumed.isRecalled(done.key) && resumed.history(room).count == 2)
        let reverse = "reverse@chatroom"
        let otherFile = file(reverse, "bob", notice: false)
        let otherNotice = file(reverse, "alice", notice: true)
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,1], hasMore: false, messages: [otherFile], deferred: [])
        }
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,2], hasMore: false, messages: [otherNotice], deferred: [])
        }
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,3], hasMore: false, messages: [], deferred: [], recalls: [otherNotice.key])
        }
        precondition(resumed.isRecalled(otherNotice.key) && !resumed.isRecalled(otherFile.key))
        // Exercise deferred-history selection after the redirect window has expired.
        let late = file("late_peer", nil, notice: true)
        let completeLate = file("late_peer", nil, notice: false)
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,4], hasMore: false, messages: [late], deferred: [])
        }
        await resumed.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,5], hasMore: false, messages: [completeLate], deferred: [])
        }
        let savedLate = try db.load(account: account)
        var aged = savedLate.snapshot!
        aged.replacedUploadNotices?["late_peer\0" + late.id] = .init(fileMessageID: completeLate.id,
            replacedAt: Date().timeIntervalSince1970 - 301, sender: late.uploadSender, redirect: true)
        _ = try db.save(aged, replacing: savedLate.snapshot!, generation: savedLate.generation!)
        let reloaded = await open()
        await reloaded.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,6], hasMore: false, messages: [file("other", nil, notice: false)], deferred: [])
        }
        await reloaded.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,7], hasMore: false, messages: [late], deferred: [])
        }
        precondition(reloaded.history("late_peer").map(\.id) == ["804"] && reloaded.unread(in: "late_peer") == 1)
        await reloaded.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4,8], hasMore: false, messages: [], deferred: [], recalls: [late.key])
        }
        precondition(!reloaded.isRecalled(completeLate.key) && reloaded.snapshot.cursor == [4,8])
        func contacts(_ cursor: UInt8, first: Int, count: Int) -> Bool {
            let items = (first..<(first+count)).map { DeferredContactChange(kind: 23, payload: Data(String($0).utf8)) }
            return reloaded.applyContactChanges(.init(cursor: Data([cursor]), more: false,
                events: [.init(kind: .lookup, peer: peer)], deferred: items), since: reloaded.snapshot)
        }
        precondition(contacts(1, first: 0, count: 128) && contacts(2, first: 128, count: 128))
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        precondition(!contacts(3, first: 256, count: 1))
        try sql(db.url, "DROP TRIGGER deny")
        precondition(contacts(3, first: 256, count: 1) && contacts(4, first: 0, count: 1))
        let fresh = await open()
        let checkpoint = fresh.snapshot.contactChanges!
        precondition(checkpoint.cursor == Data([4]) && checkpoint.archivedCount == 257 &&
                     checkpoint.ignoredCount == 257 && checkpoint.deferred.isEmpty && checkpoint.receipts == nil)
        let rooms = (0..<257).map { String(format:"r%03d@chatroom",$0) }
        await fresh.refreshDirectory(authorized: { true }) { _ in
            .init(contacts: 0, rooms: 257, more: false, identities: rooms)
        }
        let last = rooms.last!
        for id in rooms.suffix(65) {
            precondition(fresh.rememberRoster(.init(room: id, version: 1, complete: true, members: [
                .init(id: account, displayName: "Owner", role: .owner)]), requested: id))
        }
        let versions = Dictionary(uniqueKeysWithValues: rooms.map { ($0,UInt32(2)) })
        await fresh.refreshLive(authorized: { true }) { _ in
            .init(cursor: [5], hasMore: false, messages: [], deferred: [],
                  rosterVersions: versions, announcementVersions: versions)
        }
        precondition(fresh.snapshot.directory?.rosterRefreshVersions?.count == 257 &&
                     fresh.snapshot.directory?.announcementRefreshVersions?.count == 257 &&
                     fresh.roster(for:last)?.complete == false && !fresh.canOfferMentionEveryone(in:last))
        for _ in 0..<3 { fresh.recordGroupRefreshFailure(last, version: 2, detail: false) }
        let reopened = await open()
        let held = reopened.snapshot.directory?.rosterFailures ?? [:]
        var plan = ForegroundRosterSchedule()
        precondition(held[last]?.held == true && plan.take([last:2], at: .now, failures: held) == nil)
        precondition(plan.take([last:3], at: .now, failures: held) == last)
        var ledger = MomentsInteractionsState()
        ledger.syncKey = Data([6]).base64EncodedString()
        ledger.readThrough = 99
        try sql(db.url, "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        precondition(!reopened.commitMomentsCursor(from:[5], to:[6], interactions:ledger))
        let before = try db.interactions(account)
        precondition(before == nil && reopened.snapshot.cursor == [5])
        try sql(db.url, "DROP TRIGGER deny")
        precondition(reopened.commitMomentsCursor(from:[5], to:[6], interactions:ledger))
        let saved = try JSONDecoder().decode(MomentsInteractionsState.self, from: db.interactions(account)!)
        let stored = try db.load(account: account, light: true)
        precondition(saved == ledger && stored.snapshot?.cursor == [6])
        let keys = (1...1100).map { row($0).key }
        _ = try db.save(stored.snapshot!, replacing: stored.snapshot!, generation: stored.generation!, mediaArrivals: keys)
        var seen: [MessageKey] = []
        var after: SQLiteInbox.MediaArrival?
        while true {
            let page = try db.mediaArrivals(account: account, after: after)
            if page.isEmpty { break }
            seen.append(contentsOf: page.map(\.key)); after = page.last
        }
        precondition(seen == keys)
        print("Durable sync: file replacement/rollback/recall, sender isolation, 257 contacts and groups, 65 rosters, restart hold, Moments atomicity, 1100 media jobs passed.")
    }

    @MainActor
    private static func deletionScope() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "fixture_owner", a = "peer_a", b = "peer_b"
        let disk = DiskInbox(url: root.appendingPathComponent("scope.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        // Same message ID in two conversations. Only the thread distinguishes them.
        let first = ChatMessage(id: "41", threadID: a, body: "A", outgoing: false, timestamp: 100)
        let other = ChatMessage(id: "41", threadID: b, body: "B", outgoing: false, timestamp: 101)
        var seed = InboxSnapshot(account: account)
        seed.cursor = [1]
        seed.messages = [first, other]
        seed.recalled = [first.key, other.key]
        var history = LocalRecallSnapshotLog()
        history.record(seed.messages, keys: [first.key, other.key])
        seed.localRecallHistory = history
        try disk.save(JSONEncoder().encode(seed))
        let store = await open()
        let generation = store.projectionGeneration
        let cache = AccountMediaCache(root: root.appendingPathComponent("cache"))
        func slot(_ key: MessageKey) -> AccountMediaCache.Slot {
            .init(account: account, key: key, variant: "wave", packet: Data([0x55]))
        }
        let bytes = Data([1, 2, 3, 4])
        for key in [first.key, other.key] { await cache.save(slot(key), data: bytes, format: "voice") }
        let variants = ["forwarded-thumb-0", "forwarded-full-0", "forwarded-file-0"]
        func forwarded(_ owner: String, _ key: MessageKey, _ variant: String) -> AccountMediaCache.Slot {
            .init(account: owner, key: key, variant: variant, packet: Data([0x55]))
        }
        let memory = ForwardedMediaMemory<Int>()
        let foreign = "other_owner"
        let scopes = [(account, first.key), (account, other.key), (foreign, first.key)]
        for (owner, key) in scopes {
            for variant in variants {
                await cache.savePersistent(forwarded(owner, key, variant), data: bytes, format: "img")
                memory.store(1, for: .init(account: owner, message: key, variant: variant))
            }
        }
        func verifyForwarded(_ reader: AccountMediaCache, deleted: Bool) async {
            for (owner, key) in scopes {
                let gone = deleted && owner == account && key == first.key
                for variant in variants {
                    let value = await reader.loadPersistent(forwarded(owner, key, variant), format: "img", maximum: 16)
                    precondition(value == (gone ? nil : bytes))
                    let hit = memory.image(for: .init(account: owner, message: key, variant: variant))
                    precondition(hit == (gone ? nil : 1))
                }
            }
        }
        await verifyForwarded(cache, deleted: false)
        func checkCache(deleted: Bool) async {
            let left = await cache.load(slot(first.key), format: "voice", maximum: 16)
            let right = await cache.load(slot(other.key), format: "voice", maximum: 16)
            precondition(left == (deleted ? nil : bytes) && right == bytes)
        }
        func reject(_ change: String, restore: String) async throws {
            try sql(db.url, change)
            do {
                _ = try store.commitConversationDeletion(thread: a)
                preconditionFailure("unsafe or incomplete deletion")
            } catch InboxError.invalidSnapshot {}
            let saved = try db.load(account: account, light: true)
            let pending = try db.nextCleanup(account: account)
            precondition(pending == nil)
            precondition(saved.generation == generation && store.projectionGeneration == generation)
            precondition(saved.snapshot?.localRecallHistory == history && store.snapshot.localRecallHistory == history)
            try sql(db.url, restore)
            let restored = try db.load(account: account)
            precondition(restored.snapshot?.messages == seed.messages)
            await checkCache(deleted: false)
        }
        try await reject("""
            CREATE TABLE saved AS SELECT value FROM messages WHERE thread='peer_a';
            UPDATE messages SET value=(SELECT value FROM messages WHERE thread='peer_b') WHERE thread='peer_a';
            """, restore: "UPDATE messages SET value=(SELECT value FROM saved) WHERE thread='peer_a'; DROP TABLE saved")
        try await reject("UPDATE message_timeline SET service='42' WHERE thread='peer_a'",
                         restore: "UPDATE message_timeline SET service='41' WHERE thread='peer_a'")
        try await reject("""
            CREATE TABLE saved AS SELECT * FROM message_timeline WHERE thread='peer_a';
            DELETE FROM message_timeline WHERE thread='peer_a';
            """, restore: "INSERT INTO message_timeline SELECT * FROM saved; DROP TABLE saved")
        try await reject("""
            CREATE TRIGGER deny_delete BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'rollback'); END;
            """, restore: "DROP TRIGGER deny_delete")
        let retry = await open()
        let keys = try retry.commitConversationDeletion(thread: a)
        precondition(keys == [first.key])
        let receipt = try db.nextCleanup(account: account, thread: a)
        precondition(receipt?.names == [AccountMediaCache.Slot.messageHash(first.key)])
        // No in-memory key set is handed to the reopened cleanup worker.
        let reopened = await open()
        let cold = AccountMediaCache(root: root.appendingPathComponent("cache"))
        try await reopened.drainMediaCleanup(thread: b, cache: cold)
        do {
            try await cold.drainCleanup(db, account: foreign)
            preconditionFailure("foreign cleanup")
        } catch InboxError.invalidSnapshot {}
        await verifyForwarded(cold, deleted: false)
        let oldRevision = memory.revision
        memory.clear(account: account, thread: a)
        precondition(memory.revision != oldRevision)
        // Disk deletion completes, but SQLite cannot acknowledge it. Repeating
        // the cleanup on cold start must succeed without deleting more rows.
        try sql(db.url, "CREATE TRIGGER deny_ack BEFORE DELETE ON media_cleanup BEGIN SELECT RAISE(ABORT,'stop'); END")
        do {
            try await reopened.drainMediaCleanup(cache: cold)
            preconditionFailure("lost unacknowledged cleanup")
        } catch InboxError.invalidSnapshot {}
        let retained = try db.nextCleanup(account: account)
        precondition(retained?.generation == receipt?.generation)
        try sql(db.url, "DROP TRIGGER deny_ack")
        try await reopened.drainMediaCleanup(cache: cold)
        try await reopened.drainMediaCleanup(cache: cold)
        let done = try db.nextCleanup(account: account)
        precondition(done == nil)
        await verifyForwarded(cold, deleted: true)
        await checkCache(deleted: true)
        print("Forwarded cache: three variants, account/thread scope, restart before cleanup, failed acknowledgement and replay passed.")
        let final = try db.load(account: account)
        precondition(final.snapshot?.messages == [other] && reopened.snapshot.recalled == [other.key])
        precondition(reopened.snapshot.localRecallHistory?.entries.map(\.id) == [other.key])
        do {
            _ = try store.commitConversationDeletion(thread: b)
            preconditionFailure("stale generation accepted")
        } catch InboxError.conflictingReplay {}
        print("Deletion: cross-thread copy, wrong service, missing index, rollback, scoped cache cleanup, restart and stale generation passed.")
    }

    @MainActor
    private static func cleanupRetry() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "cleanup_owner", peers = ["peer_a", "peer_b", "peer_c", "peer_d"]
        let disk = DiskInbox(url: root.appendingPathComponent("cleanup.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let mediaRoot = root.appendingPathComponent("media")
        let packet = Data([0x55]), bytes = Data([1, 2, 3, 4])
        let file = AttachedFile(name: "fixture.txt", byteCount: 4, protectedPacket: packet)
        let rows = peers.map { ChatMessage(id: "41", threadID: $0, body: "文件", outgoing: false,
                                           timestamp: 101, attachedFile: file) }
        var seed = InboxSnapshot(account: account)
        seed.cursor = [1]
        seed.messages = rows
        try disk.save(JSONEncoder().encode(seed))
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let cache = AccountMediaCache(root: mediaRoot)
        func slot(_ i: Int) -> AccountMediaCache.Slot {
            .init(account: account, key: rows[i].key, variant: "file", packet: packet)
        }
        let input = try AttachmentStaging(name: file.name, boundary: .exact(4), readable: false)
        try input.writeDemo(bytes)
        let receipt = AttachmentReceipt(byteCount: 4, sha256: MCPFileIdentity.digest(bytes))
        func kept(_ i: Int) -> AccountMediaCache.VerifiedOriginal {
            .init(slot: slot(i), receipt: receipt, format: "file")
        }
        let stickers = VerifiedStickerCache(root: mediaRoot.appendingPathComponent("stickers")
            .appendingPathComponent(MCPFileIdentity.digest(Data(account.utf8))))
        let digest = AttachedSticker.identity(bytes)
        func writeCopies() async throws {
            try await cache.setKept(true, original: kept(0), staging: input, url: input.url)
            await cache.save(slot(0), data: bytes, format: "file")
            await cache.savePersistent(slot(0), data: bytes, format: "img")
            try stickers.save(bytes, key: rows[0].key, digest: digest, length: 4)
        }
        func verify(_ present: Bool) async {
            let cold = AccountMediaCache(root: mediaRoot)
            let original = await cold.isKept(kept(0))
            let normal = await cold.load(slot(0), format: "file", maximum: 16)
            let forwarded = await cold.loadPersistent(slot(0), format: "img", maximum: 16)
            let sticker = stickers.load(rows[0].key, digest: digest, length: 4)
            precondition(original == present && [normal, forwarded, sticker].allSatisfy { $0 == (present ? bytes : nil) })
        }
        try await writeCopies()
        await verify(true)
        _ = try store.commitConversationDeletion(thread: peers[0])
        try sql(db.url, "CREATE TRIGGER deny_ack BEFORE DELETE ON media_cleanup BEGIN SELECT RAISE(ABORT,'stop'); END")
        do {
            try await store.drainMediaCleanup(cache: cache)
            preconditionFailure("expected failed acknowledgement")
        } catch InboxError.invalidSnapshot {}
        try sql(db.url, "DROP TRIGGER deny_ack")
        await verify(false)
        // New publication, identical message, packet, path and bytes. No sleeps or clock assumptions.
        let page = SyncPage(cursor: [2], hasMore: false, messages: [rows[0]], deferred: [])
        await store.refreshLive(authorized: { true }) { _ in page }
        precondition(store.file(for: rows[0].key) == file)
        try await writeCopies()
        let retry = await open()
        try await retry.drainMediaCleanup(cache: cache)
        await verify(true)
        let completed = try db.nextCleanup(account: account)
        precondition(completed == nil)
        _ = try retry.commitConversationDeletion(thread: peers[0])
        try await retry.drainMediaCleanup(cache: cache)
        await verify(false)
        print("Cleanup fence: identical re-save survived old retry in all four caches; fresh delete removed it.")

        // Old installations may have no xattr at all, or a zero generation.
        let redelivery = SyncPage(cursor: [3], hasMore: false, messages: [rows[0]], deferred: [])
        await retry.refreshLive(authorized: { true }) { _ in redelivery }
        _ = try retry.commitConversationDeletion(thread: peers[0])
        let replay = SyncPage(cursor: [4], hasMore: false, messages: [rows[0]], deferred: [])
        await retry.refreshLive(authorized: { true }) { _ in replay }
        precondition(retry.file(for: rows[0].key) == file)
        try await writeCopies()
        let roots = [await cache.storageDirectory(account: account)!, await cache.keptStorageDirectory(account: account)!,
                     await cache.persistentStorageDirectory(account: account)!, stickers.root]
        for folder in roots {
            let entries = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
                .filter { $0.lastPathComponent.hasPrefix(AccountMediaCache.Slot.messageHash(rows[0].key)) }
            precondition(entries.count == 1)
            let attribute = "com.litetalk.inbox-generation"
            if folder == stickers.root {
                var zero: Int64 = 0
                precondition(setxattr(entries[0].path, attribute, &zero, 8, 0, XATTR_NOFOLLOW) == 0)
            } else {
                precondition(removexattr(entries[0].appendingPathComponent("receipt").path, attribute, XATTR_NOFOLLOW) == 0)
            }
        }
        let restarted = await open()
        try sql(db.url, """
            CREATE TABLE saved_timeline AS SELECT * FROM message_timeline WHERE thread='peer_a';
            DELETE FROM message_timeline WHERE thread='peer_a';
            """)
        do {
            try await restarted.drainMediaCleanup(thread: peers[0], cache: cache)
            preconditionFailure("legacy cleanup must not guess a missing service ID")
        } catch InboxError.invalidSnapshot {}
        let retained = try db.nextCleanup(account: account)
        precondition(retained != nil)
        await verify(true)
        try sql(db.url, "INSERT INTO message_timeline SELECT * FROM saved_timeline; DROP TABLE saved_timeline")
        try await restarted.drainMediaCleanup(cache: AccountMediaCache(root: mediaRoot))
        await verify(true)
        let oldReceipt = try db.nextCleanup(account: account)
        precondition(oldReceipt == nil)
        _ = try retry.commitConversationDeletion(thread: peers[0])
        try await retry.drainMediaCleanup(thread: peers[0], cache: cache)
        await verify(false)
        print("Legacy cleanup: redelivered copies survived replay; explicit deletion removed all four.")

        for i in 1...3 { try await cache.setKept(true, original: kept(i), staging: input, url: input.url) }
        _ = try retry.commitConversationDeletion(thread: peers[1])
        _ = try retry.commitConversationDeletion(thread: peers[2])
        try sql(db.url, """
            UPDATE media_cleanup SET seal=zeroblob(32) WHERE generation=(SELECT min(generation) FROM media_cleanup);
            CREATE TRIGGER deny_move BEFORE DELETE ON media_cleanup BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        do {
            try await retry.drainMediaCleanup(cache: cache)
            preconditionFailure("expected quarantine rollback")
        } catch InboxError.invalidSnapshot {}
        try sql(db.url, """
            DROP TRIGGER deny_move;
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=2));
            INSERT INTO verify SELECT count(*) FROM media_cleanup;
            """)
        let reopened = await open()
        for _ in 0..<2 { try await reopened.drainMediaCleanup(cache: cache) }
        let pending = try db.nextCleanup(account: account)
        let damaged = await cache.isKept(kept(1)), healthy = await cache.isKept(kept(2))
        let unrelated = await cache.isKept(kept(3))
        precondition(pending == nil && damaged && !healthy && unrelated)
        try sql(db.url, """
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=1));
            INSERT INTO verify SELECT count(*) FROM media_cleanup_quarantine WHERE seal=zeroblob(32) AND reason='seal';
            """)
        do {
            try await reopened.drainMediaCleanup(thread: peers[1], cache: cache)
            preconditionFailure("quarantine must not signal completed private destruction")
        } catch InboxError.invalidSnapshot {}
        try await reopened.drainMediaCleanup(thread: peers[2], cache: cache)
        print("Cleanup quarantine: atomic rollback, isolation, restart, valid successor and scoped failure passed.")

        // A new local receipt can reference the original server key only through its delivery.
        // A stale timeline alias must not turn that live key into a cleanup candidate.
        _ = try reopened.commitConversationDeletion(thread: peers[3])
        let previous = try db.load(account: account)
        var restored = previous.snapshot!
        let op = "e10193ee-f38d-4e40-b4aa-80f89562cf30"
        let delivery = TextDelivery(operation: op, clientID: TextDelivery.protocolID(for: op), createdAt: 1_700_000_000,
                                    account: account, recipient: peers[3], phase: .accepted, serverID: "41")
        restored.messages.append(ChatMessage(id: "local-" + op, threadID: peers[3], body: "echo", outgoing: true,
                                             timestamp: 1_700_000_000, delivery: delivery))
        restored.deletedConversations?.remove(peers[3])
        _ = try db.save(restored, replacing: previous.snapshot!, generation: previous.generation!)
        try await cache.setKept(true, original: kept(3), staging: input, url: input.url)
        let keptRoot = await cache.keptStorageDirectory(account: account)!
        let copies = try FileManager.default.contentsOfDirectory(at: keptRoot, includingPropertiesForKeys: nil)
            .filter { $0.lastPathComponent.hasPrefix(AccountMediaCache.Slot.messageHash(rows[3].key)) }
        precondition(copies.count == 1)
        precondition(removexattr(copies[0].appendingPathComponent("receipt").path,
                                 "com.litetalk.inbox-generation", XATTR_NOFOLLOW) == 0)
        try sql(db.url, "UPDATE message_timeline SET service='42' WHERE thread='peer_d'")
        do {
            try await cache.drainCleanup(db, account: account)
            preconditionFailure("stale service alias accepted")
        } catch InboxError.invalidSnapshot {}
        let awaitingRepair = try db.nextCleanup(account: account, thread: peers[3])
        let preserved = await cache.isKept(kept(3))
        precondition(awaitingRepair != nil && preserved)
        try sql(db.url, "UPDATE message_timeline SET service='41' WHERE thread='peer_d'")
        try await cache.drainCleanup(db, account: account, thread: peers[3])
        let finished = try db.nextCleanup(account: account, thread: peers[3])
        let stillKept = await cache.isKept(kept(3))
        precondition(finished == nil && stillKept)
        print("Legacy cleanup: stale service alias retained the file and receipt; repaired retry kept the live copy.")

        // A wrong but correctly sized scope is invisible to the scoped dequeue.
        // Preserve all copies and reject success both before and after quarantine.
        let again = await open()
        let page5 = SyncPage(cursor: [5], hasMore: false, messages: [rows[0]], deferred: [])
        await again.refreshLive(authorized: { true }) { _ in page5 }
        precondition(again.file(for: rows[0].key) == file)
        try await writeCopies()
        _ = try again.commitConversationDeletion(thread: peers[0])
        try sql(db.url, "UPDATE media_cleanup SET scope=zeroblob(32)")
        func expectIncomplete(_ owner: DemoStore) async throws {
            do {
                try await owner.drainMediaCleanup(thread: peers[0], cache: cache)
                preconditionFailure("damaged scope reported successful cleanup")
            } catch InboxError.invalidSnapshot {}
            await verify(true)
            try await owner.drainMediaCleanup(thread: peers[2], cache: cache)
        }
        try await expectIncomplete(again)
        try await again.drainMediaCleanup(cache: cache)
        let cold = await open()
        try await expectIncomplete(cold)
        try sql(db.url, """
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=1));
            INSERT INTO verify SELECT count(*) FROM media_cleanup_quarantine WHERE scope=zeroblob(32) AND reason='seal';
            """)
        print("Damaged scope: four caches retained, completion refused before and after quarantine and restart.")
    }

    @MainActor
    private static func cleanupOwnership() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "cleanup_proof", peers = ["owner_a", "owner_b", "owner_c", "owner_d"]
        let disk = DiskInbox(url: root.appendingPathComponent("inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        var seed = InboxSnapshot(account: account)
        seed.cursor = [1]
        seed.messages = peers.map { ChatMessage(id: "41", threadID: $0, body: "fixture", outgoing: false, timestamp: 101) }
        try disk.save(JSONEncoder().encode(seed))
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let cache = AccountMediaCache(root: root.appendingPathComponent("media"))
        let slots = seed.messages.map { AccountMediaCache.Slot(account: account, key: $0.key, variant: "file", packet: Data([1])) }
        for i in peers.indices {
            await cache.save(slots[i], data: Data([UInt8(i)]), format: "file")
            _ = try store.commitConversationDeletion(thread: peers[i])
        }
        // The first task now falsely names B. C has lost both scope and seal.
        // D models an older queued task without a separate ownership record.
        try sql(db.url, """
            CREATE TABLE fixture_original AS SELECT * FROM media_cleanup;
            UPDATE media_cleanup SET scope=(SELECT scope FROM fixture_original ORDER BY generation LIMIT 1 OFFSET 1)
                WHERE generation=(SELECT min(generation) FROM fixture_original);
            UPDATE media_cleanup SET scope=zeroblob(32),seal=zeroblob(32)
                WHERE generation=(SELECT generation FROM fixture_original ORDER BY generation LIMIT 1 OFFSET 2);
            DELETE FROM media_cleanup_owners WHERE generation=(SELECT max(generation) FROM fixture_original);
            """)
        func check(_ owner: DemoStore, _ i: Int, incomplete: Bool) async throws {
            do {
                try await owner.drainMediaCleanup(thread: peers[i], cache: cache)
                precondition(!incomplete, "damaged cleanup reported success")
            } catch InboxError.invalidSnapshot {
                precondition(incomplete, "unrelated conversation blocked")
            }
            let data = await cache.load(slots[i], format: "file", maximum: 16)
            precondition(data == (incomplete ? Data([UInt8(i)]) : nil))
        }
        try await check(store, 1, incomplete: false)
        try await check(store, 0, incomplete: true)
        try await check(store, 2, incomplete: true)
        try await check(store, 3, incomplete: false)
        try await store.drainMediaCleanup(cache: cache)
        let reopened = await open()
        for i in peers.indices { try await check(reopened, i, incomplete: i == 0 || i == 2) }

        // A restored scope and seal alone do not authorize a different payload.
        try sql(db.url, """
            UPDATE media_cleanup_quarantine AS q SET (scope,seal)=
                (SELECT scope,seal FROM fixture_original f WHERE f.generation=q.generation), payload=x'5b5d';
            """)
        try await check(reopened, 0, incomplete: true)
        try sql(db.url, """
            UPDATE media_cleanup_quarantine AS q SET payload=(SELECT payload FROM fixture_original f WHERE f.generation=q.generation);
            CREATE TRIGGER deny_requeue BEFORE DELETE ON media_cleanup_quarantine BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        try await check(reopened, 0, incomplete: true)
        try sql(db.url, """
            DROP TRIGGER deny_requeue;
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=2));
            INSERT INTO verify SELECT count(*) FROM media_cleanup_quarantine;
            INSERT INTO verify SELECT count(*) FROM media_cleanup_owners;
            """)
        try await check(reopened, 0, incomplete: false)
        try await check(reopened, 2, incomplete: false)
        try sql(db.url, """
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=0));
            INSERT INTO verify SELECT count(*) FROM media_cleanup;
            INSERT INTO verify SELECT count(*) FROM media_cleanup_quarantine;
            INSERT INTO verify SELECT count(*) FROM media_cleanup_owners;
            """)
        print("Cleanup ownership: swapped scope, double damage, legacy, restart, payload check and atomic retry passed.")

        // Simulate an upgrade from a database without any ownership table.
        let legacy = await open()
        let page = SyncPage(cursor: [2], hasMore: false, messages: [seed.messages[0]], deferred: [])
        await legacy.refreshLive(authorized: { true }) { _ in page }
        await cache.save(slots[0], data: Data([0]), format: "file")
        _ = try legacy.commitConversationDeletion(thread: peers[0])
        try sql(db.url, """
            DROP TABLE media_cleanup_owners;
            CREATE TABLE legacy_original AS SELECT * FROM media_cleanup;
            UPDATE media_cleanup SET scope=zeroblob(32),seal=zeroblob(32);
            """)
        try await check(legacy, 0, incomplete: true)
        try await legacy.drainMediaCleanup(cache: cache)
        try await check(legacy, 0, incomplete: true)
        try sql(db.url, "UPDATE media_cleanup_quarantine SET seal=(SELECT seal FROM legacy_original)")
        try await check(legacy, 0, incomplete: true)
        try await check(legacy, 1, incomplete: false)
        try sql(db.url, "UPDATE media_cleanup_quarantine SET scope=(SELECT scope FROM legacy_original)")
        try await check(legacy, 0, incomplete: false)
        print("Pre-upgrade cleanup: missing evidence refused, original seal recovered ownership, verified retry passed.")

        // A pre-upgrade A receipt has an intact scope but damaged seal.
        // A later, independently verified B cleanup must still finish.
        let replay = SyncPage(cursor: [3], hasMore: false, messages: Array(seed.messages.prefix(2)), deferred: [])
        await legacy.refreshLive(authorized: { true }) { _ in replay }
        for i in 0...1 { await cache.save(slots[i], data: Data([UInt8(i)]), format: "file") }
        _ = try legacy.commitConversationDeletion(thread: peers[0])
        try sql(db.url, """
            DROP TABLE media_cleanup_owners;
            CREATE TABLE intact_legacy AS SELECT * FROM media_cleanup;
            UPDATE media_cleanup SET seal=zeroblob(32);
            """)
        try await legacy.drainMediaCleanup(cache: cache)
        let upgraded = await open()
        _ = try upgraded.commitConversationDeletion(thread: peers[1])
        try await check(upgraded, 1, incomplete: false)
        try await check(upgraded, 0, incomplete: true)
        try sql(db.url, """
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=0));
            INSERT INTO verify SELECT count(*) FROM media_cleanup_owners;
            UPDATE media_cleanup_quarantine SET seal=(SELECT seal FROM intact_legacy),payload=x'5b5d';
            """)
        try await check(upgraded, 0, incomplete: true)
        // Restore the entire receipt at once. Owner migration and requeue
        // must roll back together if removing the quarantined row fails.
        try sql(db.url, """
            UPDATE media_cleanup_quarantine SET payload=(SELECT payload FROM intact_legacy);
            DROP TABLE media_cleanup_owners;
            CREATE TRIGGER deny_legacy_retry BEFORE DELETE ON media_cleanup_quarantine BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        try await check(upgraded, 0, incomplete: true)
        try sql(db.url, """
            DROP TRIGGER deny_legacy_retry;
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=0));
            INSERT INTO verify SELECT count(*) FROM media_cleanup;
            INSERT INTO verify SELECT count(*) FROM sqlite_schema WHERE name='media_cleanup_owners';
            """)
        let restart = await open()
        try await check(restart, 0, incomplete: false)
        try await check(restart, 1, incomplete: false)
        try sql(db.url, """
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=0));
            INSERT INTO verify SELECT count(*) FROM media_cleanup;
            INSERT INTO verify SELECT count(*) FROM media_cleanup_owners;
            INSERT INTO verify SELECT count(*) FROM media_cleanup_quarantine;
            """)
        print("Legacy seal: independent thread, partial rejection, atomic owner migration and full restoration passed.")
    }

    @MainActor
    private static func privateCleanup() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "private_owner", peer = "private_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("private.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        var seed = InboxSnapshot(account: account)
        var directory = DirectoryCache()
        directory.identities.insert(peer)
        seed.directory = directory
        seed.cursor = [1]
        let id = UUID()
        let file = ChatMessage(id: "51", threadID: peer, body: "文件", outgoing: false, timestamp: 100,
            attachedFile: .init(name: PrivateMessageCodec.filename(id), byteCount: 4096, protectedPacket: Data([1])))
        let text = ChatMessage(id: "52", threadID: peer, body: "keep", outgoing: false, timestamp: 101)
        seed.messages = [file, text]
        try disk.save(JSONEncoder().encode(seed))
        let cache = AccountMediaCache(root: root.appendingPathComponent("cache"))
        let slot = AccountMediaCache.Slot(account: account, key: file.key, variant: "file", packet: Data([1]))
        await cache.save(slot, data: Data([1]), format: "file")
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(store.hasOpenLiveInbox && store.isCachedOrdinaryContact(peer))
        let selection = try store.selectPrivateDestruction(thread: peer)
        precondition(selection.keys == [file.key])
        try sql(db.url, "UPDATE message_timeline SET service='52' WHERE message='51'")
        do {
            try store.commitPrivateDestruction(selection, thread: peer, through: 120, archivedIDs: [])
            preconditionFailure("changed private service identity accepted")
        } catch InboxError.invalidSnapshot {}
        try sql(db.url, "UPDATE message_timeline SET service='51' WHERE message='51'")
        try sql(db.url, "CREATE TRIGGER deny_private BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        do {
            try store.commitPrivateDestruction(selection, thread: peer, through: 120, archivedIDs: [])
            preconditionFailure("private deletion committed despite rollback")
        } catch InboxError.invalidSnapshot {}
        let original = try db.load(account: account)
        let pending = try db.nextCleanup(account: account)
        let before = await cache.load(slot, format: "file", maximum: 16)
        precondition(original.snapshot?.messages == seed.messages && pending == nil && before == Data([1]))
        try sql(db.url, "DROP TRIGGER deny_private")
        try store.commitPrivateDestruction(selection, thread: peer, through: 120, archivedIDs: [])
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        let noRows = try reopened.selectPrivateDestruction(thread: peer)
        precondition(noRows.keys.isEmpty)
        // A retry with no remaining message rows must not unlock the final
        // destruction step merely because the stored scope was truncated.
        try sql(db.url, """
            CREATE TABLE saved_private_scope AS SELECT generation,scope FROM media_cleanup;
            UPDATE media_cleanup SET scope=substr(scope,1,8);
            """)
        do {
            try await reopened.drainMediaCleanup(thread: peer, cache: cache)
            preconditionFailure("private cleanup accepted a truncated scope")
        } catch InboxError.invalidSnapshot {}
        let preserved = await cache.load(slot, format: "file", maximum: 16)
        precondition(preserved == Data([1]))
        try sql(db.url, """
            UPDATE media_cleanup SET scope=(SELECT scope FROM saved_private_scope s WHERE s.generation=media_cleanup.generation);
            DROP TABLE saved_private_scope;
            """)
        try await reopened.drainMediaCleanup(thread: peer, cache: cache)
        let result = try db.load(account: account)
        let after = await cache.load(slot, format: "file", maximum: 16)
        precondition(result.snapshot?.messages == [text] && result.snapshot?.privateEraseFences?[peer]?.ids == [id])
        precondition(after == nil)
        print("Private cleanup: rollback retained media, committed fence and receipt survived restart, plain row retained.")
    }

    @MainActor
    private static func sendAfterDeletion() async throws {
        let account = "send_fixture", peer = "fixture_peer", removed = "removed_peer"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let legacy = DiskInbox(url: root.appendingPathComponent("inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        let first = row(1), last = row(3)
        let other = ChatMessage(id: "4", threadID: "other_peer", body: "fixture", outgoing: false, timestamp: 4)
        let middle = ChatMessage(id: "2", threadID: removed, body: "fixture", outgoing: false, timestamp: 2)
        var seed = InboxSnapshot(account: account)
        seed.messages = [first, middle, last, other]
        try legacy.save(JSONEncoder().encode(seed))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let removedKeys = try store.commitConversationDeletion(thread: removed)
        precondition(removedKeys == [middle.key])
        let input = ConversationComposerDraft(text: "你好", quote: nil, mentions: [], mentionEveryone: false)
        guard case .saved(let draft?) = store.writeComposerDraft(input, in: peer, expectedRevision: nil),
              let queued = store.enqueueText(input.text, to: peer, consuming: .editor(expectedRevision: draft.revision))
        else { preconditionFailure("a valid draft must queue after a scoped deletion") }
        precondition(store.enqueueText(input.text, to: peer, consuming: .editor(expectedRevision: draft.revision)) == nil)
        guard let otherQueued = store.enqueueText("你好", to: other.threadID) else {
            preconditionFailure("deletion in another thread must not block sending")
        }
        let saved = try db.load(account: account).snapshot!
        precondition(saved.messages.map(\.key) == [first.key, last.key, other.key, queued, otherQueued] &&
                     saved.messages.suffix(2).allSatisfy { $0.delivery?.phase == .queued } &&
                     saved.composerDrafts?[peer] == nil)
        // Another writer commits while the mock driver is returning.
        // Recovery must rebase only the receipt, never replay the request.
        var submitted = 0
        let driver = KeywordForwardDriver(account: account) { intent in
            submitted += 1
            precondition(intent.confirmedRecipient == peer && intent.delivery.phase == .submitting)
            let checkpoint = try! db.load(account: account, light: true)
            var changed = checkpoint.snapshot!
            changed.cursor = [91]
            _ = try! db.save(changed, replacing: checkpoint.snapshot!, generation: checkpoint.generation!,
                             mediaArrivals: [first.key, other.key])
            return .accepted("42001")
        }
        let handled = await store.submitText(queued, confirmedRecipient: peer, using: driver)
        let duplicate = await store.submitText(queued, confirmedRecipient: peer, using: driver)
        let updated = try db.load(account: account).snapshot!
        precondition(handled && !duplicate && submitted == 1 && updated.cursor == [91])
        precondition(updated.messages.first { $0.key == queued }?.delivery?.serverID == "42001")
        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let original = try db.nextMediaArrival(account: account)!
        try db.updateMediaArrival(original, account: account, bit: 1, retry: true, now: now)
        try db.updateMediaArrival(original, account: account, bit: nil)
        let retried = try db.mediaArrivals(account: account)
        precondition(retried.map(\.key) == [other.key, first.key] && retried.last?.attempts == 1)
        precondition(retried.last?.readyAt == now.addingTimeInterval(5))
        try db.updateMediaArrival(retried[1], account: account, bit: 1, now: now.addingTimeInterval(5))
        try db.updateMediaArrival(retried[1], account: account, bit: nil)
        let completed = try db.mediaArrivals(account: account)
        precondition(completed.last?.completed == 1 && completed.last?.attempts == 0)
        try db.updateMediaArrival(completed[1], account: account, bit: nil)
        let remaining = try db.mediaArrivals(account: account)
        precondition(remaining.map(\.key) == [other.key])
        print("Concurrent receipt recovery: one submission, current cursor retained, stale media cleanup fenced.")
        // Reject ambiguous ordering even though legitimate gaps are accepted.
        try sql(db.url, "UPDATE messages SET position=0 WHERE message='3'")
        do {
            _ = try db.load(account: account)
            preconditionFailure("duplicate position accepted")
        } catch InboxError.invalidSnapshot {}
        print("SQLite send after deletion: two threads queued once each, draft consumed, survivors ordered, duplicate positions rejected.")
    }

    @MainActor
    private static func archiveRecovery() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("fixture.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let account = "fixture_self"
        var old = InboxSnapshot(account: account)
        old.cursor = [1]
        _ = try db.initialize(old)
        old.cursor = []
        old.deferred = (1...256).map { DeferredCommand(kind: Int32(1000 + $0), payload: [1]) }
        let original = (1...16).map {
            ArchivedDeferredCommand(kind: 5, payload: Data(repeating: UInt8($0), count: 512 * 1024))
        }
        old.deferredOverflow = original
        // Recreate the inline v1 checkpoint, not an already migrated test store.
        let legacyData = try JSONEncoder().encode(old)
        do {
            var handle: OpaquePointer?
            precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
            defer { sqlite3_close(handle) }
            var statement: OpaquePointer?
            precondition(sqlite3_prepare_v2(handle, "UPDATE inbox_state SET value=?", -1, &statement, nil) == SQLITE_OK)
            defer { sqlite3_finalize(statement) }
            legacyData.withUnsafeBytes { bytes in
                precondition(sqlite3_bind_blob(statement, 1, bytes.baseAddress, Int32(bytes.count),
                                               unsafeBitCast(-1, to: sqlite3_destructor_type.self)) == SQLITE_OK)
            }
            precondition(sqlite3_step(statement) == SQLITE_DONE)
        }
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(store.snapshot.deferredOverflow == original && store.snapshot.cursor == [1])
        let extra = DeferredCommand(kind: 5, payload: [UInt8](repeating: 77, count: 32768))
        let message = ChatMessage(id: "22", threadID: "fixture_peer", body: "fixture", outgoing: false, timestamp: 123)
        func sync() async {
            await store.refreshLive(authorized: { true }) { cursor in
                precondition(cursor == [1])
                return .init(cursor: [2], hasMore: false, messages: [message], deferred: [extra, extra])
            }
        }
        try sql(db.url, """
            CREATE TRIGGER stop_archive BEFORE UPDATE ON inbox_state
            BEGIN SELECT RAISE(ABORT, 'test rollback'); END;
            """)
        await sync()
        let rolled = try db.load(account: account)
        precondition(rolled.snapshot?.cursor == [1] && rolled.snapshot?.deferredOverflow == original)
        precondition(rolled.snapshot?.messages.isEmpty == true)
        try sql(db.url, "DROP TRIGGER stop_archive")
        await sync()
        precondition(store.lastReceiveCode == .saved && store.snapshot.cursor == [2])
        let expected = original + [ArchivedDeferredCommand(extra)]
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(reopened.snapshot.deferredOverflow == nil && reopened.pendingProjectionCount == 273)
        let lastPage = try reopened.pendingProjectionPage(after: 256)
        precondition(lastPage.map(\.digest) == expected.map(\.digest))
        precondition(reopened.reviewLocalProjection()?.commands == [original[0].unpacked])
        precondition(reopened.snapshot.cursor == [2] && reopened.snapshot.unread["fixture_peer"] == 1)
        try sql(db.url, """
            CREATE TRIGGER no_rewrite AFTER INSERT ON inbox_projection
            BEGIN SELECT RAISE(ABORT, 'unexpected reinsertion'); END;
            """)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [message], deferred: [extra])
        }
        let saved = try db.load(account: account)
        precondition(saved.snapshot?.cursor == [3] && saved.snapshot?.messages.count == 1)
        precondition(saved.snapshot?.projectionJournal?.count == 273)
        var repaired = saved.snapshot!
        repaired.removeProjectedDeferred([original[0].unpacked])
        _ = try db.save(repaired, replacing: saved.snapshot!, generation: saved.generation!)
        let reduced = try db.load(account: account)
        let retained = try db.pendingPage(after: 256, account: account, generation: reduced.generation!)
        precondition(retained.map(\.digest) == expected.dropFirst().map(\.digest))
        precondition(reduced.snapshot?.projectionJournal?.count == 272)
        try sql(db.url, "DELETE FROM inbox_projection")
        do {
            _ = try db.load(account: account)
            preconditionFailure("accepted missing archive")
        } catch InboxError.invalidSnapshot {}
        print("Archive recovery passed: v1 migration, 8 MiB boundary, rollback, replay, deduplication, repair and missing rows.")
    }

    @MainActor
    private static func journalCapacity() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("capacity.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk), account = "fixture_self"
        var old = InboxSnapshot(account: account)
        old.cursor = [1]
        _ = try db.initialize(old)
        let raw = ArchivedDeferredCommand(kind: 5, payload: Data([255, 0]))
        old.cursor = []
        old.version = 2
        old.sqliteDeferredKeys = [raw.digest]
        func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
        try sql(db.url, """
            CREATE TABLE inbox_deferred(digest BLOB PRIMARY KEY,kind INTEGER,payload BLOB);
            INSERT INTO inbox_deferred VALUES(X'\(hex(raw.digest))',5,X'ff00');
            UPDATE inbox_state SET value=X'\(hex(try JSONEncoder().encode(old)))';
            """)
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(store.snapshot.deferredOverflow == [raw])
        for index in 0..<9 {
            await store.refreshLive(authorized: { true }) { cursor in
                precondition(cursor == [UInt8(index + 1)])
                let large = (0..<16).map { n in
                    DeferredCommand(kind: 5, payload: Array(repeating: UInt8(16 * index + n), count: 524288))
                }
                return .init(cursor: [UInt8(index + 2)], hasMore: false, messages: [], deferred: large)
            }
        }
        precondition(store.snapshot.projectionJournal!.bytes > 64 * 1024 * 1024)
        for index in 0..<16 {
            let commands = (0..<4096).map { DeferredCommand(kind: Int32(5000 + index * 4096 + $0), payload: [1]) }
            await store.refreshLive(authorized: { true }) { _ in
                .init(cursor: [UInt8(index + 11)], hasMore: false, messages: [], deferred: commands)
            }
        }
        let count = 65536 + 144 + 1
        precondition(store.pendingProjectionCount == count)
        let message = ChatMessage(id: "88", threadID: "fixture_peer", body: "after", outgoing: false, timestamp: 150)
        let controls = (0..<60).map { DeferredCommand(kind: 35, payload: [UInt8($0)]) }
        let protected = DeferredCommand(kind: 4, payload: [4])
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [27], hasMore: false, messages: [message], deferred: controls + [raw.unpacked, protected])
        }
        let opened = try db.load(account: account, light: true)
        let snapshot = opened.snapshot!
        precondition(snapshot.cursor == [27] && snapshot.deferredCount == count + 33)
        precondition(snapshot.projectionJournal?.cleaned == 28 && snapshot.projectionJournal?.window == [raw.unpacked])
        precondition(snapshot.deferredOverflow == nil && snapshot.deferred.isEmpty)
        let metadata = try JSONEncoder().encode(snapshot)
        precondition(metadata.count < 65536)
        let rows = try db.load(account: account)
        precondition(rows.snapshot?.messages == [message])
        try sql(db.url, """
            UPDATE inbox_projection SET stamp=0 WHERE kind IN (4,5,35);
            UPDATE inbox_state SET value=CAST(json_set(CAST(value AS TEXT),'$.projectionJournal.nextCleanup',1) AS BLOB);
            """)
        let idle = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        await idle.refreshLive(authorized: { true }) { cursor in
            .init(cursor: cursor, hasMore: false, messages: [], deferred: [])
        }
        precondition(idle.pendingProjectionCount == count + 1 && idle.snapshot.projectionJournal?.cleaned == 60)
        precondition(idle.snapshot.cursor == [27] && idle.snapshot.projectionJournal?.nextCleanup == nil)
        let tail = try db.pendingPage(after: Int64(count), account: account, generation: idle.projectionGeneration!)
        precondition(tail.map(\.kind) == [4])
        try sql(db.url, "UPDATE inbox_projection SET payload=X'ff01' WHERE seq=1")
        do {
            _ = try db.load(account: account, light: true)
            preconditionFailure("accepted corrupt retry payload")
        } catch InboxError.invalidSnapshot {}
        print("Journal capacity passed: v2 migration, >64 MiB and >65536, new message, bounded metadata, retention, digest.")
    }

    @MainActor
    private static func receiveRecovery() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("rx.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let account = "fixture_self", thread = "fixture_peer"
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        let message = ChatMessage(id: "22", threadID: thread, body: "fixture", outgoing: false, timestamp: 100)
        let raw = DeferredCommand(kind: 5, payload: [1, 2, 3])
        let first = SyncPage(cursor: [1], hasMore: true, messages: [message], deferred: [raw])
        var published = 0
        for error in [InboxReceiveCode.recipient, .busy] {
            await store.refreshLive(authorized: { true }, didCommit: { published += 1 }) { cursor in
                if cursor.isEmpty { return first }
                throw error
            }
            precondition(store.snapshot.cursor.isEmpty && published == 0)
        }
        var permitted = true
        await store.refreshLive(authorized: { permitted }, didCommit: { published += 1 }) { cursor in
            if cursor.isEmpty { return first }
            permitted = false
            throw InboxReceiveCode.page
        }
        precondition(store.snapshot.cursor.isEmpty && published == 0)
        await store.refreshLive(authorized: { true }, didCommit: { published += 1 }) { cursor in
            if cursor.isEmpty { return first }
            throw InboxReceiveCode.addMessage
        }
        precondition(published == 1 && store.snapshot.cursor == [1] && store.moreMessagesPending)
        precondition(store.lastReceiveCode == .addMessage && store.snapshot.projectionJournal?.window == [raw])
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(reopened.snapshot.cursor == [1] && reopened.moreMessagesPending)
        precondition(reopened.snapshot.projectionJournal?.window == [raw] && reopened.snapshot.unread[thread] == 1)
        await reopened.refreshLive(authorized: { true }) { cursor in
            precondition(cursor == [1])
            throw InboxReceiveCode.addMessage
        }
        precondition(reopened.snapshot.cursor == [1] && reopened.moreMessagesPending)
        await reopened.refreshLive(authorized: { true }) { cursor in
            precondition(cursor == [1])
            return .init(cursor: [2], hasMore: false, messages: [message], deferred: [raw])
        }
        precondition(!reopened.moreMessagesPending && reopened.snapshot.cursor == [2])
        precondition(reopened.snapshot.unread[thread] == 1 && reopened.snapshot.projectionJournal?.window == [raw])
        let rows = try reopened.timelinePage(thread).rows
        precondition(rows.count == 1 && rows[0].id == "22")
        let bulk = (1...257).map { ChatMessage(id: String($0 + 100), threadID: thread, body: "fixture",
                                             outgoing: false, timestamp: TimeInterval(100 + $0)) }
        await reopened.refreshLive(authorized: { true }) { cursor in
            precondition(cursor == [2])
            return .init(cursor: [3], hasMore: true, messages: bulk, deferred: [])
        }
        precondition(reopened.snapshot.cursor == [3] && reopened.snapshot.unread[thread] == 258)
        var recovery = InboxPageRecovery()
        for _ in 0..<3 { recovery.observe(.recipient, at: [3], transport: "LONG") }
        precondition(!recovery.take(at: [3], foreground: true))
        recovery.observe(.commandLimit, at: [3], transport: "LONG")
        precondition(!recovery.take(at: [3], foreground: true))
        recovery.observe(.commandLimit, at: [3], transport: "LONG")
        precondition(!recovery.take(at: [3], foreground: false))
        precondition(!recovery.take(at: [4], foreground: true))
        precondition(recovery.take(at: [3], foreground: true))
        recovery.observe(.commandLimit, at: [3], transport: "LONG")
        precondition(!recovery.take(at: [3], foreground: true))
        print("Receive recovery passed: prefix, reopen, replay, authority, identity, large page, single recovery.")
    }

    @MainActor
    private static func paymentStatus() async throws {
        func receipt(_ json: String) throws -> RedPacketReply {
            try JSONDecoder().decode(RedPacketReply.self, from: Data(json.utf8))
        }
        let first = try receipt(#"{"outcome":"opened","amount":500,"received":4,"receivedAmount":800,"total":6,"totalAmount":1200,"headTitle":"progress","changeWording":"credited","page":{"offset":1,"beforeTimestamp":"123"},"records":[{"id":"a","name":"A","time":"123","amount":500}]}"#)
        let next = try receipt(#"{"outcome":"detail","amount":0,"received":0,"headTitle":"","records":[{"id":"a","name":"A","time":"123","amount":500},{"id":"b","name":"","time":"120","amount":100,"gameTips":"best"}]}"#)
        let merged = first.mergingDetail(next, append: true)
        precondition(merged.amount == 500 && merged.received == 4 && merged.total == 6)
        precondition(merged.receivedAmount == 800 && merged.totalAmount == 1200)
        precondition(merged.headTitle == "progress" && merged.changeWording == "credited")
        precondition(merged.records?.count == 2 && merged.records?.last?.gameTips == "best")
        precondition(merged.page == .init(offset: 3, beforeTimestamp: "120"))
        precondition(merged.mergingDetail(next, append: true).page == nil)
        let done = try receipt(#"{"outcome":"settled","hbStatus":4,"receiveStatus":0}"#)
        precondition(done.statusLabel(group: true, outgoing: false) == "已领完")
        precondition(done.statusLabel(group: false, outgoing: false) == "已领取")
        let availableCover = try receipt(#"{"outcome":"available","hbStatus":3,"status":"open","canViewDetail":true}"#)
        let expiredPage = try receipt(#"{"outcome":"detail","hbStatus":6,"sender":"Mei"}"#)
        let expiredCover = availableCover.applyingReceipt(expiredPage)
        precondition(expiredCover.outcome == .settled && expiredCover.status == nil && expiredCover.sender == "Mei")
        precondition(expiredCover.statusLabel(group: true, outgoing: false) == "已过期")
        let emptyPage = try receipt(#"{"outcome":"detail","hbStatus":4,"receiveStatus":0}"#)
        precondition(availableCover.applyingReceipt(emptyPage).outcome == .settled)
        let claimedPage = try receipt(#"{"outcome":"detail","hbStatus":3,"receiveStatus":2}"#)
        precondition(availableCover.applyingReceipt(claimedPage).outcome == .opened)
        let incomplete = try receipt(#"{"outcome":"detail","hbStatus":0}"#)
        precondition(expiredCover.applyingReceipt(incomplete).outcome == .settled)
        let unknown = try receipt(#"{"outcome":"unknown"}"#)
        precondition(unknown.applyingReceipt(claimedPage).outcome == .unknown)
        precondition(!RedPacketProblem(serviceError: "invalid_configuration").allowsRefresh)
        precondition(!RedPacketProblem(serviceError: "approval_required").allowsRefresh)
        precondition(RedPacketProblem(serviceError: "invalid_state") == .offline)
        precondition(RedPacketProblem(serviceError: "transport_unavailable").allowsRefresh)
        let account = "payment_fixture"
        let peer = "fixture_peer"
        let other = "other_peer"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let legacy = DiskInbox(url: root.appendingPathComponent("payment.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let transfer = String(repeating: "a", count: 64)
        let packet = String(repeating: "b", count: 64)
        let body = "转账消息\n原消息状态：等待收款"
        let original = ChatMessage(id: "41", threadID: peer, body: body, outgoing: false, timestamp: 100,
                                   applicationMessage: .init(subtype: 2000, placeholder: false, paymentKey: transfer,
                                       paymentCard: .init(kind: "transfer", amountText: "5.00", title: nil, subtitle: nil,
                                                          initialStatus: 1, beginTime: 100, invalidTime: 120,
                                                          groupAARole: nil, payerCount: nil, protectedPacket: nil)))
        let unrelated = ChatMessage(id: "41", threadID: other, body: body, outgoing: false, timestamp: 100,
                                    applicationMessage: .init(subtype: 2000, placeholder: false, paymentKey: transfer))
        func update(_ thread: String, _ key: String, _ id: String, _ stamp: UInt32, _ status: UInt8,
                    receive: UInt8? = nil) -> PaymentUpdate {
            .init(thread: thread, key: key, sourceID: id, sequence: nil, stamp: stamp,
                  kind: receive == nil ? .transfer : .redPacket, status: status, receive: receive)
        }
        func receive(_ target: DemoStore, _ cursor: UInt8, _ rows: [ChatMessage] = [],
                     _ updates: [PaymentUpdate] = []) async {
            await target.refreshLive(authorized: { true }) { _ in
                .init(cursor: [cursor], hasMore: false, messages: rows, deferred: [], paymentUpdates: updates)
            }
        }
        func stored(_ target: DemoStore, _ thread: String, _ id: String) throws -> ChatMessage {
            try target.timelinePage(thread).rows.first { $0.id == id }!
        }
        let folder = root.appendingPathComponent("claims")
        let journal = RedPacketOpenJournal(directory: folder)
        try journal.reserve(packet)
        let restored = RedPacketOpenJournal(directory: folder)
        precondition(restored.pending(packet) && !restored.pending(transfer))
        do {
            try restored.reserve(packet)
            preconditionFailure("duplicate open")
        } catch { precondition(restored.pending(packet)) }
        restored.resolve(packet)
        precondition(!journal.pending(packet))
        let available = update(peer, packet, "51", 130, 3, receive: 0)
        let claimed = update(peer, packet, "51", 130, 3, receive: 2)
        precondition(available.merging(claimed) == claimed)
        precondition(claimed.merging(update(peer, packet, "52", 131, 5, receive: 1)).receive == 2)
        await receive(store, 1, [original, unrelated])
        precondition(store.snapshot.cursor == [1])
        let pending = try await store.pendingTransfers(at: Date(timeIntervalSince1970: 109))
        precondition(pending.count == 1 && pending.first?.id == original.key && pending.first?.sent == false)
        let deadline = try await store.pendingTransfers(at: Date(timeIntervalSince1970: 120))
        precondition(deadline.isEmpty)
        // Update an already-persisted payment with no incoming message row.
        await receive(store, 2, [], [update(peer, transfer, "42", 110, 2)])
        let afterSettlement = try await store.pendingTransfers(at: Date(timeIntervalSince1970: 111))
        precondition(afterSettlement.isEmpty)
        let expired = try stored(store, peer, "41")
        let foreign = try stored(store, other, "41")
        precondition(expired.body == body && store.displayBody(expired) == "转账消息\n同步状态：已过期")
        precondition(foreign.applicationMessage?.paymentState == nil)
        precondition(store.snapshot.unread[peer] == 1 && !store.snapshot.didReadDeferredMessages)
        // A status arriving before its record is retained across reopening.
        await receive(store, 3, [], [update(peer, packet, "52", 130, 5, receive: 2)])
        let reopened = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let red = ChatMessage(id: "51", threadID: peer, body: "红包消息", outgoing: false, timestamp: 120,
                              applicationMessage: .init(subtype: 2001, placeholder: false, paymentKey: packet))
        await receive(reopened, 4, [original, red], [update(peer, transfer, "40", 90, 4)])
        let replayed = try stored(reopened, peer, "41")
        let received = try stored(reopened, peer, "51")
        precondition(reopened.snapshot.cursor == [4] && replayed == expired)
        precondition(reopened.displayBody(received) == "红包消息\n同步状态：已领取")
        precondition(reopened.snapshot.unread[peer] == 2)
        // Failure writing the sync cursor leaves both summary and old cursor unchanged.
        try sql(db.url, """
            CREATE TRIGGER reject_payment_state_before_publish BEFORE UPDATE ON inbox_state
            BEGIN SELECT RAISE(ABORT, 'payment fixture fails state publish'); END;
            """)
        await receive(reopened, 5, [], [update(peer, transfer, "53", 140, 3)])
        let afterFailure = try stored(reopened, peer, "41")
        precondition(reopened.snapshot.cursor == [4] && afterFailure == expired)
        try sql(db.url, "DROP TRIGGER reject_payment_state_before_publish")
        await receive(reopened, 5, [], [update(peer, transfer, "53", 140, 3)])
        let settled = try stored(reopened, peer, "41")
        precondition(reopened.displayBody(settled) == "转账消息\n同步状态：已收款")
        // Local checks and claims share a source ID and may arrive in the same second.
        let another = String(repeating: "c", count: 64)
        let fresh = ChatMessage(id: "54", threadID: peer, body: "红包消息", outgoing: false, timestamp: 145,
                                applicationMessage: .init(subtype: 2001, placeholder: false, paymentKey: another))
        await receive(reopened, 6, [fresh])
        reopened.recordLocalPaymentObservation(update(peer, another, "54", 150, 3, receive: 0))
        reopened.recordLocalPaymentObservation(update(peer, another, "54", 150, 3, receive: 2))
        let verified = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let savedClaim = try stored(verified, peer, "54")
        precondition(savedClaim.applicationMessage?.paymentState?.receive == 2)
        print("Payment status checks passed: account/thread scope, out-of-order replay, unread preservation, SQLite atomicity and reopening.")
    }

    @MainActor
    private static func callJournal() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let account = "isolated-call-owner"
        let file = DiskInbox(url: root.appendingPathComponent("inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: file)
        let legacy = DiskInbox(url: root.appendingPathComponent("call-actions-v1.json"))
        let old = CallDeclineJournal(account: account, disk: legacy)
        let id = String(repeating: "a", count: 64)
        let next = String(repeating: "b", count: 64)
        let reserved = try old.reserve(id, now: 100, trackOutcome: true)
        precondition(reserved)
        try old.recordTerminal(.endRequested, for: id, now: 101)
        let saved = try legacy.load()
        let store = await DemoStore.openLiveInbox(account: account, disk: file, sqlite: db) { true }!
        precondition(store.hasOpenLiveInbox)
        let current = CallDeclineJournal(account: account, disk: legacy, database: db)
        let duplicate = try current.reserve(id, now: 102)
        let terminal = try current.interruptedTerminal(now: 102)
        precondition(!duplicate && terminal == .endRequested)
        try sql(db.url, """
            CREATE TRIGGER reject_call_reservation BEFORE INSERT ON local_records WHEN NEW.collection='callActions'
            BEGIN SELECT RAISE(ABORT,'fixture write failure'); END;
            """)
        do {
            _ = try current.reserve(next, now: 103)
            preconditionFailure("failed reservation must not grant admission")
        } catch InboxError.invalidSnapshot {}
        try sql(db.url, "DROP TRIGGER reject_call_reservation")
        let fresh = try current.reserve(next, now: 104)
        let reopened = CallDeclineJournal(account: account, disk: legacy, database: db)
        let rejected = try reopened.reserve(next, now: 105)
        precondition(fresh && !rejected)
        try reopened.recordTerminal(.init(action: .cancel, evidence: .confirmed), for: id, now: 106)
        try reopened.recordTerminal(.init(action: .cancel, evidence: .unconfirmed), for: id, now: 107)
        let confirmed = try reopened.terminalReceipt(for: id, now: 107)
        precondition(confirmed?.evidence == .confirmed)
        try reopened.record(.settled, for: id, now: 108)
        let cleared = try reopened.hasUnconfirmed(now: 109)
        let stillReserved = try reopened.reserve(id, now: 109)
        precondition(!cleared && !stillReserved)
        let expired = try reopened.reserve(id, now: 409)
        let unchanged = try legacy.load()
        precondition(expired && unchanged == saved)
        do {
            _ = try CallDeclineJournal(account: "other-account", disk: legacy, database: db).reserve(next, now: 500)
            preconditionFailure("foreign account must not get admission")
        } catch InboxError.invalidSnapshot {}
        print("SQLite call journal migration and deduplication checks passed")
    }

    @MainActor
    private static func localRecords() async throws {
        let account = "fixture_owner"
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let legacy = DiskInbox(url: root.appendingPathComponent("account-inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        var snapshot = InboxSnapshot(account: account)
        snapshot.cursor = [7]
        snapshot.messages = (1...70).map { row($0) }
        try legacy.save(JSONEncoder().encode(snapshot))
        let friendFile = DiskInbox(url: root.appendingPathComponent("friends.json"))
        let stickerFile = DiskInbox(url: root.appendingPathComponent("stickers.json"))
        let positionsFile = DiskInbox(url: root.appendingPathComponent("account-inbox.reading-positions-v1.json"))
        var positions = try ConversationReadingPositions.load(account: account, from: positionsFile)
        let saved = row(62).key
        positions.remember(saved, for: saved.threadID)
        try positions.save(to: positionsFile)
        let friends = try FriendRequestJournal(account: account, disk: friendFile)
        let firstRequest = try friends.begin(peer: "fixture_friend")
        try friends.finish(firstRequest, outcome: .needsReview)
        let oldFriends = try friendFile.load()
        let oldStickers = try StickerLibraryJournal(account: account, disk: stickerFile)
        let edit = StickerLibraryEdit.save(String(repeating: "a", count: 32))
        let original = try oldStickers.begin(edit, reviewedOperation: UUID().uuidString.lowercased())
        let oldStickerBytes = try stickerFile.load()

        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let recent = try store.timelinePage(saved.threadID)
        precondition(recent.rows.count == 60 && recent.hasOlder)
        precondition(store.conversationReadingAnchor(in: saved.threadID, history: recent.rows) == saved)
        let newer = row(64).key
        store.rememberConversationReadingAnchor(newer, in: newer.threadID)
        precondition(store.conversationReadingAnchor(in: newer.threadID, history: recent.rows) == newer)
        store.rememberConversationReadingAnchor(nil, in: newer.threadID)
        precondition(store.conversationReadingAnchor(in: newer.threadID, history: recent.rows) == nil)
        precondition(!store.snapshot.didReadDeferredMessages)

        // Failure must leave neither rows nor marker: retry imports the original fence.
        try sql(db.url, "CREATE TRIGGER reject_local_import BEFORE INSERT ON local_records WHEN NEW.collection='friendRequests' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        do { _ = try FriendRequestJournal(account: account, disk: friendFile, database: db); preconditionFailure("bad import committed") }
        catch InboxError.invalidSnapshot {}
        let absent = try db.localRecords(account, .friendRequests)
        let stillOld = try friendFile.load()
        precondition(absent == nil && stillOld == oldFriends)
        try sql(db.url, "DROP TRIGGER reject_local_import")
        let friendDB = try FriendRequestJournal(account: account, disk: friendFile, database: db)
        precondition(friendDB.record(for: firstRequest.peer)?.outcome == .needsReview)
        do { _ = try friendDB.begin(peer: firstRequest.peer); preconditionFailure("repeat submitted") }
        catch FriendIssue.unavailable {}
        let stale = try FriendRequestJournal(account: account, disk: friendFile, database: db)
        let next = try friendDB.begin(peer: "fixture_another")
        do { _ = try stale.begin(peer: "fixture_stale"); preconditionFailure("stale writer accepted") }
        catch InboxError.conflictingReplay {}
        try friendDB.finish(next, outcome: .notSubmitted)

        let stickers = try StickerLibraryJournal(account: account, disk: stickerFile, database: db)
        precondition(stickers.hasPending(edit) && stickers.reviewedReceipt(original.operation)?.outcome == .needsReview)
        try stickers.finish(original, with: .notSubmitted)
        let reopened = try StickerLibraryJournal(account: account, disk: stickerFile, database: db)
        precondition(!reopened.hasPending(edit) && reopened.reviewedReceipt(original.operation)?.outcome == .notSubmitted)
        let unchangedStickers = try stickerFile.load()
        let unchangedFriends = try friendFile.load()
        precondition(unchangedStickers == oldStickerBytes && unchangedFriends == oldFriends)
        do { _ = try db.localRecords("different_owner", .stickerActions); preconditionFailure("foreign account loaded") }
        catch InboxError.invalidSnapshot {}
        let result = try db.load(account: account, light: true)
        precondition(result.snapshot?.cursor == snapshot.cursor && result.generation == 1)
        // The old JSON cannot resurrect an already cleared position.
        let reloaded = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(reloaded.conversationReadingAnchor(in: saved.threadID, history: recent.rows) == nil)
        // Moments upserts preserve absent rows and update only the selected ID.
        try db.upsertMoments(account, rows: [(.init(key: "100", value: Data("old".utf8)), 10),
                                             (.init(key: "200", value: Data("new".utf8)), 20)])
        try db.upsertMoments(account, rows: [(.init(key: "200", value: Data("changed".utf8)), 20)])
        let retained = try db.momentsRecords(account)
        precondition(retained.map(\.key) == ["200", "100"] && retained[0].value == Data("changed".utf8))
        let older = try db.momentsRecords(account, before: 10)
        precondition(older.map(\.key) == ["100"])
        do { _ = try db.momentsRecords("other_account"); preconditionFailure("foreign archive") }
        catch InboxError.invalidSnapshot {}
        try sql(db.url, "CREATE TRIGGER reject_moments BEFORE INSERT ON local_records WHEN NEW.collection='moments' AND NEW.id='300' BEGIN SELECT RAISE(ABORT, 'fixture'); END")
        do {
            try db.upsertMoments(account, rows: [(.init(key: "200", value: Data("must rollback".utf8)), 20), (.init(key: "300", value: Data([1])), 30)])
            preconditionFailure("partial archive commit")
        } catch InboxError.invalidSnapshot {}
        let unchangedArchive = try db.momentsRecords(account)
        precondition(unchangedArchive == retained)
        let stillGeneration = try db.load(account: account).generation
        precondition(stillGeneration == result.generation)
        print("SQLite reading positions and operational journal checks passed")
    }

    @MainActor
    private static func echoDedupe(at root: URL) async throws {
        let account = "echo_fixture"
        let legacy = DiskInbox(url: root.appendingPathComponent("echo-inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        var snapshot = InboxSnapshot(account: account)
        let operation = "e10193ee-f38d-4e40-b4aa-80f89562cf30"
        let clientID = TextDelivery.protocolID(for: operation)
        let timestamp: UInt32 = 1_700_000_000
        let delivery = TextDelivery(operation: operation, clientID: clientID, createdAt: timestamp,
                                    account: account, recipient: "fixture_peer", phase: .accepted, serverID: "101")
        let sent = ChatMessage(id: "local-" + operation, threadID: "fixture_peer", body: "echo", outgoing: true,
                               timestamp: Double(timestamp), delivery: delivery)
        snapshot.cursor = [20]
        snapshot.messages = [sent]
        try legacy.save(JSONEncoder().encode(snapshot))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let before = try store.timelinePage("fixture_peer")
        precondition(before.rows == [sent])
        var echo = sent
        echo = .init(id: "101", threadID: echo.threadID, body: echo.body, outgoing: true, timestamp: echo.timestamp)
        await store.refreshLive(authorized: { true }) { cursor in
            precondition(cursor == [20])
            return .init(cursor: [21], hasMore: false, messages: [echo], deferred: [])
        }
        let after = try store.timelinePage("fixture_peer")
        precondition(after.rows == [echo] && !store.snapshot.didReadDeferredMessages)
        let records = try db.load(account: account)
        precondition(records.snapshot?.messages == [sent, echo] && records.snapshot?.cursor == [21])
    }

    @MainActor
    private static func readJournal(at root: URL) async throws {
        let account = "read_journal_fixture", thread = "fixture_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("read-journal.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        var old = InboxSnapshot(account: account)
        old.messages = [row(5)]
        old.cursor = [51]
        old.unread = [thread: 1]
        old.unreadMessageKeys = [row(5).key]
        old.readCutoffs = [:]
        old.readAttempts = [:]
        for i in 0...8000 {
            let peer = "fixture_\(i)"
            old.readCutoffs?[peer] = 47
            old.readAttempts?[peer] = .init(operation: UUID().uuidString.lowercased(),
                boundary: .init(thread: peer, serverID: "11", throughTime: 80), status: .accepted)
        }
        try disk.save(JSONEncoder().encode(old))
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let first = await open()
        precondition(first.snapshot.sqliteReadCount == 8001)
        try sql(db.url, """
            CREATE TRIGGER block_pending BEFORE INSERT ON inbox_reads
            BEGIN SELECT RAISE(ABORT,'pending'); END
            """)
        precondition(!first.markRead(thread, queueSync: true))
        let rollback = try db.load(account: account, light: true)
        precondition(rollback.snapshot?.unread[thread] == 1 && rollback.snapshot?.queuedReads == nil)
        try sql(db.url, "DROP TRIGGER block_pending")
        precondition(first.markRead(thread, queueSync: true))
        let pending = first.snapshot.queuedReads![thread]!
        let resumed = await open()
        precondition(resumed.snapshot.queuedReads?[thread] == pending && resumed.unread(in: thread) == 0)
        let driver = JournalReadDriver(account: account)
        let denied = await resumed.syncConversationRead(pending.boundary, confirmedThread: thread,
            queuedOperation: pending.operation, permitted: { false }, using: driver)
        precondition(denied == .notSubmitted && driver.sent.isEmpty)
        // Another local writer wins both before admission and during submission.
        func bumpGeneration() throws {
            let saved = try db.load(account: account, light: true)
            let state = saved.snapshot!
            _ = try db.save(state, replacing: state, generation: saved.generation!)
        }
        try bumpGeneration()
        driver.onSubmit = { try! bumpGeneration() }
        let result = await resumed.syncConversationRead(pending.boundary, confirmedThread: thread,
            queuedOperation: pending.operation, using: driver)
        precondition(result == .accepted && driver.sent.map(\.operation) == [pending.operation])
        let next = await open()
        precondition(next.lastConversationRead(thread)?.status == .accepted && next.snapshot.queuedReads == nil)
        precondition(next.snapshot.readAttempts?.count == 8002 && next.snapshot.readCutoffs?.count == 8001)
        let same = ChatMessage(id: "2", threadID: thread, body: "same second", outgoing: false, timestamp: row(5).timestamp)
        await next.refreshLive(authorized: { true }) { _ in
            .init(cursor: [52], hasMore: false, messages: [same], deferred: [])
        }
        precondition(next.unread(in: thread) == 1 && next.markRead(thread, queueSync: true))
        let second = next.snapshot.queuedReads![thread]!
        precondition(second.boundary.serverID == "2" && second.operation != pending.operation)
        let accepted = await next.syncConversationRead(second.boundary, confirmedThread: thread,
            queuedOperation: second.operation, using: driver)
        precondition(accepted == .accepted && driver.sent.count == 2)
        let again = await open()
        let prior = again.lastConversationRead(thread)!
        precondition(prior.covers(pending.boundary) && prior.sameSecond?["5"] == .accepted)
        let duplicate = await again.syncConversationRead(second.boundary, confirmedThread: thread, using: driver)
        precondition(duplicate == .accepted && driver.sent.count == 2)

        // Lose only the receipt write. A restart cannot prove non-submission.
        await again.refreshLive(authorized: { true }) { _ in
            .init(cursor: [53], hasMore: false, messages: [row(6)], deferred: [])
        }
        let last = again.conversationReadBoundary(thread)!
        driver.onSubmit = {
            try! sql(db.url, """
                CREATE TRIGGER block_receipt BEFORE UPDATE ON inbox_reads
                BEGIN SELECT RAISE(ABORT,'receipt'); END
                """)
        }
        let failed = await again.syncConversationRead(last, confirmedThread: thread, using: driver)
        precondition(failed == .needsReview && driver.sent.count == 3)
        try sql(db.url, "DROP TRIGGER block_receipt")
        let recovered = await open()
        precondition(recovered.lastConversationRead(thread)?.status == .needsReview)
        let repeatResult = await recovered.syncConversationRead(last, confirmedThread: thread, using: driver)
        precondition(repeatResult == .needsReview && driver.sent.count == 3)
        let final = try db.load(account: account, light: true)
        precondition(final.snapshot?.readAttempts?[thread]?.status == .needsReview)

        // Keep a newly arrived message unread when a stale writer tries
        // to submit a boundary reviewed before a concurrent receive.
        await recovered.refreshLive(authorized: { true }) { _ in
            .init(cursor: [54], hasMore: false, messages: [row(7)], deferred: [])
        }
        let stale = await open()
        let frozen = stale.conversationReadBoundary(thread)!
        await recovered.refreshLive(authorized: { true }) { _ in
            .init(cursor: [55], hasMore: false, messages: [row(8)], deferred: [])
        }
        let outdated = await stale.syncConversationRead(frozen, confirmedThread: thread, using: driver)
        precondition(outdated == .notSubmitted && driver.sent.count == 3)
        precondition(stale.unread(in: thread) == 2 && stale.snapshot.cursor == [55])
        print("Read journal: 8002 threads, migration, queue rollback, scoped restart, conflict recovery, same-second IDs and interrupted receipt passed.")
    }

    @MainActor
    private static func visibleMediaDuringSend(at root: URL) async throws {
        let account = "media_fixture", peer = "fixture_peer"
        let disk = DiskInbox(url: root.appendingPathComponent("visible.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let image = AttachedPicture(variants: [.thumbnail], protectedPacket: Data([0x55]))
        let sticker = AttachedSticker(digest: String(repeating: "a", count: 32), protectedPacket: Data([1, 2]))
        let photo = ChatMessage(id: "1", threadID: peer, body: "图片", outgoing: false, timestamp: 1, attachedImage: image)
        let emoji = ChatMessage(id: "2", threadID: peer, body: "表情", outgoing: false, timestamp: 2, attachedSticker: sticker)
        var seed = InboxSnapshot(account: account)
        seed.messages = [photo, emoji]
        seed.cursor = [1]
        try disk.save(JSONEncoder().encode(seed))
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        _ = try await store.loadTimeline(peer, request: .latest)
        func check(_ stage: String) {
            precondition(store.picture(for: photo.key, cachedOnly: true) == image, "Picture disappeared: " + stage)
            precondition(store.sticker(for: emoji.key, cachedOnly: true) == sticker, "Sticker disappeared: " + stage)
        }
        check("before")
        let key = store.enqueueText("fixture", to: peer)!
        check("queued")
        let driver = KeywordForwardDriver(account: account) { _ in
            check("submitting")
            return .accepted("300")
        }
        let handled = await store.submitText(key, confirmedRecipient: peer, using: driver)
        precondition(handled && store.snapshot.messages.first { $0.key == key }?.delivery?.serverID == "300")
        check("accepted")
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [row(3)], deferred: [], recalls: [])
        }
        precondition(store.snapshot.cursor == [2])
        check("new message")
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [], deferred: [], recalls: [photo.key])
        }
        precondition(store.picture(for: photo.key, cachedOnly: true) == nil)
        precondition(store.sticker(for: emoji.key, cachedOnly: true) == sticker)
        struct StickerReceipt: StickerSubmissionDriver {
            let account: String
            let serverID: String
            func submitSticker(_ intent: StickerSubmission) async -> TextSubmissionOutcome {
                .accepted(serverID)
            }
        }
        let sample = try OutgoingSticker.builtin(1)
        let first = await store.sendSticker(sample, to: peer, confirmedRecipient: peer,
                                            using: StickerReceipt(account: account, serverID: "401"))
        precondition(first)
        let latest = try await store.loadTimeline(peer, request: .latest)
        let sent = latest.rows.first { $0.delivery?.serverID == "401" }!
        let ref = store.sentMediaReference(for: sent, cachedOnly: true)!
        let revision = store.sentMediaRevision
        let second = await store.sendSticker(sample, to: peer, confirmedRecipient: peer,
                                             using: StickerReceipt(account: account, serverID: "402"))
        precondition(second && store.sentMediaRevision == revision)
        precondition(store.permitsSentMedia(ref, cachedOnly: true))
        for id in ["401", "402"] {
            await AccountMediaCache.shared.remove(account: account, message: .init(threadID: peer, serverOrLocalID: id))
        }
        _ = try store.commitConversationDeletion(thread: peer)
        precondition(store.sticker(for: emoji.key, cachedOnly: true) == nil)
        print("Visible media checks passed: queue, submission, receipt, sync, recall, consecutive stickers and deletion.")
    }

    @MainActor
    private static func scrollReads(at root: URL) async throws {
        let account = "scroll_fixture", thread = "fixture_peer"
        let legacy = DiskInbox(url: root.appendingPathComponent("scroll-inbox.json"), liveCheckpoint: true)
        let connection = TestPageLimit()
        let db = SQLiteInbox(legacy: legacy, testPageLimit: { connection.didConnect(); return nil })
        var snapshot = InboxSnapshot(account: account)
        snapshot.cursor = [42]
        snapshot.messages = (1...121).map { row($0) }
        snapshot.messages[120].quoteServerID = "1"
        snapshot.messages[119].quoteServerID = "5000"
        snapshot.unread = [thread: 121]
        snapshot.unreadMessageKeys = Set(snapshot.messages.map(\.key))
        try legacy.save(JSONEncoder().encode(snapshot))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(store.isKnownIdentity(thread))
        let opened = connection.opens
        let latest = try await store.loadTimeline(thread, request: .latest)
        precondition(connection.opens == opened + 1)
        precondition(latest.rows.count == 60 && latest.hasOlder && latest.rows.first?.id == "62")
        let epoch = store.timelineContentRevision
        let afterLoad = connection.opens
        for _ in 0..<10 {
            for item in latest.rows {
                _ = store.preview(for: item, cachedOnly: true)
                _ = store.quotedMedia(for: item.key, cachedOnly: true)
                _ = store.quoteOriginal(item.key, cachedOnly: true)
                _ = store.sentMediaReference(for: item, cachedOnly: true)
                _ = store.recallTarget(item.key, cachedOnly: true)
                _ = store.picture(for: item.key, cachedOnly: true)
            }
        }
        precondition(connection.opens == afterLoad)
        precondition(store.preview(for: latest.rows.last!, cachedOnly: true) == .available("1", "fixture"))
        precondition(store.preview(for: latest.rows[58], cachedOnly: true) == .missing)
        precondition(store.openConversationUnread(thread, active: true) == 121)
        precondition(store.markRead(thread) && store.unread(in: thread) == 0)
        precondition(store.timelineContentRevision == epoch && !store.snapshot.didReadDeferredMessages)
        let committed = try db.load(account: account, light: true)
        precondition(committed.snapshot?.unread.isEmpty == true && committed.snapshot?.unreadMessageKeys?.isEmpty == true)
        let beforeOlder = connection.opens
        let older = try await store.loadTimeline(thread, request: .older(latest.rows.first!))
        precondition(connection.opens == beforeOlder + 1 && older.rows.count == 60 && older.rows.last?.id == "61")
        let remaining = try await store.loadTimeline(thread, request: .older(older.rows.first!))
        precondition(remaining.rows == [row(1)] && !remaining.hasOlder)
        let beforeTrim = connection.opens
        precondition(store.localReadMessage(row(61).key, thread: thread, cachedOnly: true) != nil)
        store.retainTimelineCache(latest.rows, in: thread)
        precondition(store.localReadMessage(row(61).key, thread: thread, cachedOnly: true) == nil)
        precondition(store.preview(for: latest.rows.last!, cachedOnly: true) == .available("1", "fixture"))
        precondition(connection.opens == beforeTrim)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [43], hasMore: false, messages: [], deferred: [], recalls: [row(1).key])
        }
        precondition(store.timelineContentRevision != epoch)
        precondition(store.preview(for: latest.rows.last!, cachedOnly: true) == .recalled)
        print("Timeline scroll: 60 rows and dependencies in one connection; 600 row builds with zero SQLite opens; stable paging and recall privacy.")
    }

    @MainActor
    private static func firstReadDuringSync(at root: URL) async throws {
        let account = "first_page_fixture", thread = "fixture_peer"
        let legacy = DiskInbox(url: root.appendingPathComponent("first-page-inbox.json"), liveCheckpoint: true)
        let connection = TestPageLimit()
        let db = SQLiteInbox(legacy: legacy, testPageLimit: { connection.didConnect(); return nil })
        var snapshot = InboxSnapshot(account: account)
        snapshot.cursor = [51]
        snapshot.messages = [row(1)]
        snapshot.unread = [thread: 1]
        snapshot.unreadMessageKeys = [row(1).key]
        try legacy.save(JSONEncoder().encode(snapshot))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(store.isKnownIdentity(thread))

        // Reproduce the background read racing a metadata-only "mark read".
        let readGate = connection.blockNextOpen()
        let first = Task { @MainActor in try await store.loadTimeline(thread, request: .latest) }
        try await waitForOpen(readGate)
        store.markRead(thread)
        readGate.release()
        let firstRows = try await first.value.rows
        precondition(firstRows == [row(1)] && store.unread(in: thread) == 0)

        // A real message commit changes both generation and content revision.
        let syncGate = connection.blockNextOpen()
        let second = Task { @MainActor in try await store.loadTimeline(thread, request: .latest) }
        try await waitForOpen(syncGate)
        await store.refreshLive(authorized: { true }) { cursor in
            precondition(cursor == [51])
            return .init(cursor: [52], hasMore: false, messages: [row(2)], deferred: [])
        }
        syncGate.release()
        let current = try await second.value.rows
        precondition(current == [row(1), row(2)] && store.snapshot.cursor == [52])
        print("Timeline first page: normal rows survive concurrent mark-read and message commits.")
    }

    @MainActor
    private static func scopedSyncAndSearch(at root: URL) async throws {
        let account = "scoped_fixture", first = "fixture_peer", other = "another_peer"
        let legacy = DiskInbox(url: root.appendingPathComponent("scoped-inbox.json"), liveCheckpoint: true)
        let connection = TestPageLimit()
        let db = SQLiteInbox(legacy: legacy, testPageLimit: { connection.didConnect(); return nil })
        let original = row(1, body: "周末测试")
        var quote = row(2, body: "收到")
        quote.quoteServerID = "1"
        quote.embeddedQuote = .init(kind: .text, text: "周末测试", truncated: false)
        let unrelated = ChatMessage(id: "1", threadID: other, body: "周末出门", outgoing: false,
                                    timestamp: original.timestamp)
        let newest = row(4, body: "索引更新")
        var snapshot = InboxSnapshot(account: account)
        snapshot.cursor = [61]
        snapshot.messages = [original, quote, unrelated]
        snapshot.unread = [first: 1, other: 1]
        snapshot.unreadMessageKeys = [original.key, unrelated.key]
        try legacy.save(JSONEncoder().encode(snapshot))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        precondition(store.isKnownIdentity(first))
        let pinnedRevision = store.timelineRevision(for: other)
        let old = store.snapshot
        let request = InboxSearchRequest("周末", scope: .messages, categories: [], messageLimit: 1)!
        let found = await store.searchInboxInBackground(request, revision: store.inboxSearchRevision) { true }
        precondition(found?.messageCount == 2 && found?.messages.count == 1)
        precondition(!old.didReadDeferredMessages)

        // Leave the background write suspended before it opens its
        // transaction; the main actor must still be usable and no cursor has
        // been published. The first connection belongs to scoped selection.
        let gate = connection.blockNextOpen(skipping: 1)
        let receive = Task { @MainActor in
            await store.refreshLive(authorized: { true }) { cursor in
                precondition(cursor == [61])
                return .init(cursor: [62], hasMore: false, messages: [newest], deferred: [],
                             recalls: [original.key], readCutoffs: [first: UInt32(original.timestamp)])
            }
        }
        try await waitForOpen(gate)
        precondition(!gate.onMainThread && store.snapshot.cursor == [61])
        gate.release()
        await receive.value
        precondition(!old.didReadDeferredMessages && !store.snapshot.didReadDeferredMessages)
        precondition(store.snapshot.cursor == [62] && store.unread(in: first) == 1 && store.unread(in: other) == 1)
        precondition(store.timelineRevision(for: other) == pinnedRevision)
        let page = try await store.loadTimeline(first, request: .latest)
        precondition(page.rows.first?.body == original.body && page.rows[1].embeddedQuote == nil)
        let otherPage = try await store.loadTimeline(other, request: .latest)
        precondition(otherPage.rows == [unrelated])
        let searched = await store.searchInboxInBackground(request, revision: store.inboxSearchRevision) { true }
        precondition(searched?.messageCount == 1 && searched?.messages.first?.id == unrelated.key)
        let oneChar = InboxSearchRequest("周", scope: .messages, categories: [], messageLimit: 5)!
        let single = await store.searchInboxInBackground(oneChar, revision: store.inboxSearchRevision) { true }
        precondition(single?.messages.map(\.id) == [unrelated.key])
        let beforeRead = store.snapshot
        let boundary = store.conversationReadBoundary(first)!
        let driver = ScopedReadFixture(account: account)
        let result = await store.syncConversationRead(boundary, confirmedThread: first, using: driver)
        precondition(result == .accepted && store.unread(in: first) == 0 && store.unread(in: other) == 1)
        precondition(!beforeRead.didReadDeferredMessages)
        // Cancellation while an uncommitted background write is queued
        // must not advance the cursor or notify the connection.
        let cancelGate = connection.blockNextOpen(skipping: 1)
        var announced = false
        let cancel = Task { @MainActor in
            await store.refreshLive(authorized: { true }, didCommit: { announced = true }) { cursor in
                precondition(cursor == [62])
                return .init(cursor: [63], hasMore: false, messages: [row(5)], deferred: [])
            }
        }
        try await waitForOpen(cancelGate)
        cancel.cancel()
        cancelGate.release()
        await cancel.value
        let checkpoint = try db.load(account: account, light: true)
        precondition(!announced && checkpoint.snapshot?.cursor == [62] && store.snapshot.cursor == [62])
        print("Scoped SQLite: non-main receive write, recall and read isolation, unchanged thread revision, and exact short Chinese search passed.")
    }

    @MainActor
    private static func fullTextSearch(at root: URL) async throws {
        let account = "search_fixture", thread = "fixture_peer", other = "aaa_peer"
        let legacy = DiskInbox(url: root.appendingPathComponent("full-text-inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        let original = row(1, body: "蓝鲸游过")
        // A one-character hit, but not a contiguous two-character hit.
        let different = row(2, body: "蓝色的鲸")
        var quote = row(3, body: "引用回复")
        quote.quoteServerID = original.id
        quote.embeddedQuote = .init(kind: .text, text: original.body, truncated: false)
        let punctuation = row(4, body: #"他说 "AND" 到了"#)
        let folded = row(5, body: "ＡＢＣ café")
        var seed = InboxSnapshot(account: account)
        seed.cursor = [71]
        seed.messages = [original, different, quote, punctuation, folded] + (6...25).map { row($0) }
        try legacy.save(JSONEncoder().encode(seed))
        let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
        let unopenedHistory = store.snapshot
        // Stop after a partial batch. An arrival that sorts before the
        // checkpoint must still get indexed on the normal receive write.
        let firstBatch = try db.buildSearchBatch(account: account, limit: 2)
        precondition(!firstBatch)
        let later = ChatMessage(id: "1", threadID: other, body: "也有蓝鲸", outgoing: false,
                                timestamp: original.timestamp + 10)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [72], hasMore: false, messages: [later], deferred: [])
        }
        let generation = store.historyStorageRevision!
        func search(_ term: String, limit: Int = 10) async -> InboxSearchResults? {
            let input = InboxSearchRequest(term, scope: .messages, categories: [], messageLimit: limit)!
            return await store.searchInboxInBackground(input, revision: store.inboxSearchRevision) { true }
        }
        let two = await search("蓝鲸", limit: 1)
        precondition(two?.messageCount == 2 && two?.messages.map(\.id) == [later.key])
        let one = await search("鲸")
        precondition(one?.messageCount == 3 && one?.messages.map(\.id) == [later.key, different.key, original.key])
        let literal = await search(#""AND""#)
        precondition(literal?.messages.map(\.id) == [punctuation.key])
        let normalized = await search("cafe")
        precondition(normalized?.messages.map(\.id) == [folded.key])
        var candidates: [MessageKey] = []
        try db.scanSearchMatches("蓝鲸", account: account, generation: generation, includes: { _ in true },
                                 visit: { candidates.append($0.key) })
        precondition(Set(candidates) == [original.key, later.key] && candidates.count == 2)
        precondition(!unopenedHistory.didReadDeferredMessages && !store.snapshot.didReadDeferredMessages)

        let queryQuote = await search("引用回复")
        precondition(queryQuote?.messages.map(\.id) == [quote.key])
        let window = try await store.loadTimeline(thread, request: .around(queryQuote!.messages[0].id))
        precondition(window.rows.contains { $0.key == quote.key })
        precondition(window.rowsByKey[original.key]?.first?.body == original.body)

        // If removing the recalled message's FTS entry fails, neither
        // redaction nor cursor advancement may be partially published.
        try sql(db.url, """
            CREATE TRIGGER reject_search_redaction BEFORE DELETE ON message_search_ids
            WHEN OLD.thread='fixture_peer' AND OLD.message='1'
            BEGIN SELECT RAISE(ABORT,'fixture cannot delete index entry'); END;
            """)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [73], hasMore: false, messages: [], deferred: [], recalls: [original.key])
        }
        precondition(store.snapshot.cursor == [72] && !store.isRecalled(original.key))
        try sql(db.url, "DROP TRIGGER reject_search_redaction")
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [73], hasMore: false, messages: [], deferred: [], recalls: [original.key])
        }
        candidates.removeAll()
        try db.scanSearchMatches("蓝鲸", account: account, generation: store.historyStorageRevision!,
                                 includes: { _ in true }, visit: { candidates.append($0.key) })
        precondition(candidates == [later.key] && store.snapshot.cursor == [73] && store.isRecalled(original.key))
        let retained = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }
        precondition(retained?.retainedRecalledMessage(original.key) == original)
        let quotedAgain = await search("引用回复")
        let context = try await store.loadTimeline(thread, request: .around(quotedAgain!.messages[0].id))
        precondition(context.rows.first(where: { $0.key == quote.key })?.embeddedQuote == nil)
        precondition(context.rowsByKey[original.key]?.first?.body == original.body)
        precondition(!store.snapshot.didReadDeferredMessages)
        print("FTS5: one/two Han characters, quoted punctuation, accent folding, bounded newest results, partial backfill, exact quote jump, recall removal and rollback passed.")
    }

    private static func waitForOpen(_ gate: TestReadGate) async throws {
        for _ in 0..<200 {
            if gate.entered { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        throw InboxError.invalidSnapshot
    }

    @MainActor
    private static func benchmark(_ mode: String, at root: URL) async throws {
        let account = "benchmark_fixture"
        let legacy = DiskInbox(url: root.appendingPathComponent("benchmark-inbox.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: legacy)
        let count = 120_000
        if mode == "--prepare" {
            var snapshot = InboxSnapshot(account: account)
            snapshot.cursor = [200]
            snapshot.messages = (1...count).map { i in
                .init(id: String(i), threadID: "fixture-" + String(i % 60),
                      body: String(repeating: "historical text ", count: 20),
                      outgoing: false, timestamp: Double(1_700_000_000 + i))
            }
            let generation = try db.initialize(snapshot)
            try db.ensureTimeline(account: account, generation: generation)
            try db.finishMigration()
            print("fixture rows=\(count) threads=60")
            return
        }
        let start = ContinuousClock.now
        if mode == "--full" {
            let loaded = try db.load(account: account)
            precondition(loaded.snapshot?.messages.count == count)
        } else if mode == "--indexed" {
            let store = await DemoStore.openLiveInbox(account: account, disk: legacy, sqlite: db) { true }!
            let list = store.conversationListing("", categories: [])
            precondition(store.hasOpenLiveInbox && list.latest.count == 60 && !store.snapshot.didReadDeferredMessages)
        } else { throw InboxError.invalidPayload }
        print("\(mode) elapsed=\(start.duration(to: .now))")
    }

    private static func row(_ id: Int, body: String = "fixture") -> ChatMessage {
        .init(id: String(id), threadID: "fixture_peer", body: body, outgoing: false,
              timestamp: 1_700_000_000 + Double(id))
    }

    private static func sql(_ url: URL, _ sql: String) throws {
        var handle: OpaquePointer?
        let opened = sqlite3_open_v2(url.path, &handle, SQLITE_OPEN_READWRITE, nil)
        defer { sqlite3_close(handle) }
        guard opened == SQLITE_OK, sqlite3_exec(handle, sql, nil, nil, nil) == SQLITE_OK else {
            throw InboxError.invalidSnapshot
        }
    }

}

private final class TestPageLimit: @unchecked Sendable {
    private let lock = NSLock()
    private var limit: Int?
    private var connections = 0
    private var nextGate: TestReadGate?
    private var opensBeforeGate = 0
    var opens: Int { lock.withLock { connections } }
    func didConnect() {
        let gate: TestReadGate? = lock.withLock {
            connections += 1
            if opensBeforeGate > 0 { opensBeforeGate -= 1; return nil }
            let gate = nextGate
            nextGate = nil
            return gate
        }
        gate?.wait()
    }
    func blockNextOpen(skipping count: Int = 0) -> TestReadGate {
        lock.withLock {
            let gate = TestReadGate()
            nextGate = gate
            opensBeforeGate = count
            return gate
        }
    }
    var value: Int? { lock.withLock { limit } }
    func set(_ limit: Int?) { lock.withLock { self.limit = limit } }
}


private final class TestReadGate: @unchecked Sendable {
    private let ready = NSLock()
    private var isEntered = false
    private var main = false
    var onMainThread: Bool { ready.withLock { main } }
    private let resume = DispatchSemaphore(value: 0)
    var entered: Bool { ready.withLock { isEntered } }
    func wait() {
        ready.withLock { main = Thread.isMainThread; isEntered = true }
        _ = resume.wait(timeout: .now() + .seconds(5))
    }
    func release() { resume.signal() }
}


@MainActor
private final class JournalReadDriver: ConversationReadDriver {
    let account: String
    var sent: [ConversationReadAttempt] = []
    var onSubmit: (() -> Void)?
    init(account: String) { self.account = account }
    func submitConversationRead(_ attempt: ConversationReadAttempt) async -> ConversationReadResult {
        sent.append(attempt)
        onSubmit?()
        return .init(.accepted, operation: attempt.operation, boundary: attempt.boundary)
    }
}

private struct ScopedReadFixture: ConversationReadDriver {
    let account: String
    func submitConversationRead(_ attempt: ConversationReadAttempt) async -> ConversationReadResult {
        .init(.accepted, operation: attempt.operation, boundary: attempt.boundary)
    }
}
