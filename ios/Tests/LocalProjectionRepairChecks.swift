import Foundation
import SQLite3

private final class ProjectionDisk: InboxPersistence {
    var bytes: Data?
    var blocked = false
    func load() throws -> Data? { bytes }
    func save(_ data: Data) throws {
        if blocked { throw CocoaError(.fileWriteNoPermission) }
        bytes = data
    }
}

@main @MainActor
private enum LocalProjectionRepairChecks {
    static func main() async {
        let account = "fixture_self"
        let peer = "fixture_peer"
        let disk = ProjectionDisk()
        let store = DemoStore(liveAccount: account, disk: disk)
        let original = ChatMessage(id: "17", threadID: peer, body: "Only before recall", outgoing: false, timestamp: 100)
        let new = fixture(from: peer, to: account, id: 18, type: 1, text: "Recovered fixture")
        let revoke = fixture(from: account, to: peer, id: 19, type: 10002,
            text: "<sysmsg type='revokemsg'><revokemsg><session>\(peer)</session><newmsgid>17</newmsgid></revokemsg></sysmsg>")
        let unsupported = fixture(from: peer, to: account, id: 20, type: 12345, text: "Unsupported")
        let unknown = DeferredCommand(kind: 4096, payload: [1, 2, 3])
        let historicContact = DeferredCommand(kind: 4, payload: [4, 5, 6])
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [11], hasMore: false, messages: [original],
                  deferred: [new, unknown, revoke, historicContact, unsupported])
        }
        let review = store.reviewLocalProjection()!
        precondition(review.count == 3 && store.pendingProjectionCount == 5 && store.unread(in: peer) == 1)
        let initial = disk.bytes
        let declined = await store.repairLocalProjection(review, permitted: { false })
        precondition(declined == .changed && disk.bytes == initial)
        let forgedAccount = LocalProjectionReview(account: "other", cursor: review.cursor, commands: review.commands)
        let wrong = await store.repairLocalProjection(forgedAccount, permitted: { true })
        precondition(wrong == .changed && disk.bytes == initial)

        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [12], hasMore: false, messages: [], deferred: [])
        }
        let stale = await store.repairLocalProjection(review, permitted: { true })
        precondition(stale == .changed)
        let current = store.reviewLocalProjection()!
        let beforeWrite = disk.bytes
        disk.blocked = true
        let couldNotSave = await store.repairLocalProjection(current, permitted: { true })
        precondition(couldNotSave == .storageUnavailable && disk.bytes == beforeWrite && store.snapshot.cursor == [12])
        precondition(store.history(peer).allSatisfy { $0.body != original.body } && store.isRecalled(original.key))
        precondition(store.pendingProjectionCount == 5)
        disk.blocked = false
        let repaired = await store.repairLocalProjection(current, permitted: { true })
        precondition(repaired == .applied(processed: 2, addedMessages: 1, remaining: 3))
        precondition(store.snapshot.cursor == [12] && store.unread(in: peer) == 1)
        precondition(store.snapshot.unreadMessageKeys == [original.key]) // No new unread from repair; recall isn't a read receipt.
        precondition(store.snapshot.deferred == [unknown, historicContact, unsupported])
        precondition(store.history(peer).contains { $0.id == "18" && $0.body == "Recovered fixture" })
        precondition(store.snapshot.syncJournal?.events.contains {
            $0.kind == .messageCommitted && $0.message?.serverOrLocalID == "18"
        } == true)
        let after = disk.bytes
        let remaining = store.reviewLocalProjection()!
        let unchanged = await store.repairLocalProjection(remaining, permitted: { true })
        precondition(unchanged == .unchanged(remaining: 3) && disk.bytes == after)
        let reopened = DemoStore(liveAccount: account, disk: disk)
        precondition(reopened.snapshot.deferred == [unknown, historicContact, unsupported] && reopened.snapshot.cursor == [12])
        precondition(reopened.isRecalled(original.key) && reopened.unread(in: peer) == 1)

        let invalid = DeferredCommand(kind: 5, payload: [0x0a, 0xff])
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [13], hasMore: false, messages: [], deferred: [invalid])
        }
        let invalidBefore = disk.bytes
        let failed = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        precondition(failed == .invalidProjection && disk.bytes == invalidBefore && reopened.snapshot.cursor == [13])
        try! await damagedProjectionChecks(account: account, peer: peer, original: original, recall: revoke)
        try! await retransmission(account: account, peer: peer, command: new)
        try! await pendingLists(account: account, peer: peer)
        try! await searchRecallRollback(account: account, peer: peer, original: original, recall: revoke)
        try! await mediaRecallRollback(account: account, peer: peer)
        try! await journalReplay(account: account, peer: peer, original: original, recovered: new, recall: revoke)
        try! await readControlReplay(account: account, peer: peer, original: original)
        await archivedCommandsCanBeRepaired(account: account, peer: peer)
        await applicationMessagesUpgradeWithoutDuplicating(account: account, peer: peer)
        await sharedStickerGetsSourceOnReopen(account: account, peer: peer)
        print("Local projection repair checks passed: no cursor advance, atomic writes, recall masking, and untouched unsupported commands.")
    }

    private static func readControlReplay(account: String, peer: String, original: ChatMessage) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("read-controls.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        func control(_ op: Int, _ thread: String, _ id: UInt64) -> DeferredCommand {
            let xml = #"<msg><op id="\#(op)"><username>\#(thread)</username><name>lastMessage</name><arg><![CDATA[{"messageSvrId":"17","MsgCreateTime":"99"}]]></arg></op></msg>"#
            return fixture(from: account, to: thread, id: id, type: 51, text: xml)
        }
        func moment(_ id: UInt64, _ time: UInt32) -> DeferredCommand {
            let xml = #"<msg><op id="7"><name>MomentsUnreadMsgStatus</name><arg>\#(time)</arg></op></msg>"#
            return fixture(from: account, to: account, id: id, type: 51, text: xml)
        }
        func digest(_ command: DeferredCommand) -> String {
            ArchivedDeferredCommand(command).digest.map { String(format: "%02x", $0) }.joined()
        }
        let entry = control(2, peer, 42), exit = control(5, peer, 43)
        let excluded = control(2, "qmessage", 44), unknown = control(99, peer, 45)
        let marker = moment(46, 91), reset = moment(47, 0)
        let service = control(2, "mphelper", 48), missing = control(2, "later_peer", 49)
        let serviceRow = ChatMessage(id: "28", threadID: "mphelper", body: "fixture", outgoing: false, timestamp: 98)
        let commands = [entry, exit, excluded, marker, reset, service, missing]
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [41], hasMore: false, messages: [original, serviceRow], deferred: commands + [unknown])
        }
        precondition(store.unread(in: peer) == 1)
        let result = await store.repairLocalProjection(store.reviewLocalProjection()!, permitted: { true })
        precondition(result == .applied(processed: 5, addedMessages: 0, remaining: 3), "\(result)")
        precondition(store.unread(in: peer) == 0 && store.snapshot.readCutoffs?[peer] == 100)
        precondition(store.snapshot.projectionJournal?.parkedCount == 2 && store.unread(in: "mphelper") == 0)
        precondition(store.snapshot.momentReadThrough == 91 && store.snapshot.momentReadReset != nil)
        let firstReset = store.snapshot.momentReadReset
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(reopened.snapshot.cursor == [41] && reopened.pendingProjectionCount == 3)
        precondition(reopened.reviewLocalProjection()?.commands == [unknown])
        precondition(reopened.snapshot.projectionJournal?.parkedCount == 2)
        precondition(reopened.snapshot.momentReadThrough == 91 && reopened.snapshot.momentReadReset == firstReset)
        let checkpoint = try db.load(account: account, light: true)
        let digests = Set(commands.map(digest))
        let recorded = try db.recordedReadControls(digests.union([digest(unknown)]), account: account,
                                                  generation: checkpoint.generation!)
        precondition(recorded == digests && checkpoint.snapshot?.remoteReadResults == nil)

        // A missing session must stay a no-op even after that thread appears.
        // A repeated Moments clear-all must not clear newer notices.
        let late = ChatMessage(id: "34", threadID: "later_peer", body: "fixture", outgoing: false, timestamp: 95)
        let repeated = try RustSync.reproject([reset, missing, reset], account: account)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [42], hasMore: false, messages: [late], deferred: [],
                  momentNoticesRead: repeated.momentNoticesRead, readCutoffs: repeated.readCutoffs,
                  readControls: repeated.readControls)
        }
        precondition(reopened.snapshot.cursor == [42] && reopened.unread(in: "later_peer") == 1)
        precondition(reopened.snapshot.momentReadReset == firstReset)
        let fresh = try RustSync.reproject([control(2, "later_peer", 51), moment(52, 0)], account: account)
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        precondition(sqlite3_exec(handle, """
            CREATE TRIGGER rollback_reads BEFORE UPDATE ON inbox_state
            BEGIN SELECT RAISE(ABORT,'reject cursor'); END
            """, nil, nil, nil) == SQLITE_OK)
        func receive() async {
            await reopened.refreshLive(authorized: { true }) { _ in
                .init(cursor: [43], hasMore: false, messages: [], deferred: [],
                      momentNoticesRead: fresh.momentNoticesRead, readCutoffs: fresh.readCutoffs,
                      readControls: fresh.readControls)
            }
        }
        await receive()
        let failed = try db.load(account: account, light: true)
        let ids = Set(fresh.readControls!.map(\.receipt))
        let failedResults = try db.recordedReadControls(ids, account: account, generation: failed.generation!)
        precondition(failedResults.isEmpty && failed.snapshot?.cursor == [42] && failed.snapshot?.unread["later_peer"] == 1)
        precondition(sqlite3_exec(handle, "DROP TRIGGER rollback_reads", nil, nil, nil) == SQLITE_OK)
        await receive()
        precondition(reopened.snapshot.cursor == [43] && reopened.unread(in: "later_peer") == 0)
        precondition(reopened.snapshot.momentReadReset != firstReset)

        // Legacy inline archive: removed/hidden sessions are not unhidden,
        // and the supported Moments effect must not be dropped on migration.
        let memory = ProjectionDisk()
        var legacy = InboxSnapshot(account: account)
        legacy.messages = [original]
        legacy.unread = [peer:1]
        legacy.unreadMessageKeys = [original.key]
        legacy.directory = DirectoryCache(removedContacts: [peer])
        legacy.deferred = [entry, exit, marker, reset]
        memory.bytes = try JSONEncoder().encode(legacy)
        let inline = DemoStore(liveAccount: account, disk: memory)
        precondition(inline.unread(in: peer) == 1 && inline.snapshot.readCutoffs?[peer] == nil)
        precondition(inline.snapshot.remoteReadResults?[digest(entry)]?.outcome == .hidden)
        precondition(inline.snapshot.remoteReadResults?[digest(exit)]?.outcome == .hidden)
        precondition(inline.snapshot.momentReadThrough == 91 && inline.snapshot.momentReadReset != nil)
        let saved = try JSONDecoder().decode(InboxSnapshot.self, from: memory.bytes!)
        precondition(saved.momentReadReset == inline.snapshot.momentReadReset && saved.deferred == [exit])
        legacy.directory = nil
        legacy.deferred = [exit]
        memory.bytes = try JSONEncoder().encode(legacy)
        let historical = DemoStore(liveAccount: account, disk: memory)
        precondition(historical.snapshot.remoteReadResults?[digest(exit)]?.outcome == .needsReview)
        precondition(historical.unread(in: peer) == 1)
        let liveExit = try RustSync.reproject([control(5, peer, 53)], account: account)
        await historical.refreshLive(authorized: { true }) { _ in
            .init(cursor: [61], hasMore: false, messages: [], deferred: liveExit.deferred,
                  readCutoffs: liveExit.readCutoffs, readControls: liveExit.readControls)
        }
        precondition(historical.unread(in: peer) == 0 && historical.pendingProjectionCount == 2)
        print("Read controls: partial entry/exit, hidden and missing sessions, exclusion, Moments archive, durable replay, rollback and retry passed.")
    }

    private static func damagedProjectionChecks(account: String, peer: String, original: ChatMessage,
                                                recall: DeferredCommand) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("damaged.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let other = ChatMessage(id: "18", threadID: peer, body: "untouched", outgoing: false, timestamp: 101)
        let damaged = (1...33).map { i in
            fixture(from: account, to: peer, id: UInt64(200 + i), type: 10002,
                text: "<sysmsg type='revokemsg'><revokemsg><session>\(peer)</session><newmsgid>18</newmsgid></revokemsg></sysmsg>")
        }
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [original, other], deferred: damaged + [recall])
        }
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        precondition(sqlite3_exec(handle, "UPDATE inbox_projection SET digest=randomblob(32) WHERE seq<=33",
                                  nil, nil, nil) == SQLITE_OK && sqlite3_changes(handle) == 33)
        let recovered = await open()
        precondition(recovered.canReadLocalThread(peer) && recovered.pendingProjectionCount == 34)
        precondition(recovered.isRecalled(original.key) && !recovered.isRecalled(other.key))
        let review = recovered.reviewLocalProjection()!
        precondition(review.commands == [recall])
        let badRows = try recovered.pendingProjectionPage(after: 0).prefix(33)
        precondition(recovered.pendingPreview(badRows.first!, generation: recovered.projectionGeneration!) == nil)
        let result = await recovered.repairLocalProjection(review, permitted: { true })
        guard case .applied = result else { preconditionFailure("valid recall behind corrupt prefix") }
        let restart = await open()
        let retained = try restart.pendingProjectionPage(after: 0)
        precondition(restart.snapshot.cursor == [1] && restart.isRecalled(original.key) && !restart.isRecalled(other.key))
        precondition(restart.pendingProjectionCount == 33 && restart.reviewLocalProjection() == nil)
        precondition(retained.map(\.digest) == badRows.map(\.digest))
        await restart.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [
                .init(id: "21", threadID: peer, body: "new", outgoing: false, timestamp: 102)
            ], deferred: [])
        }
        precondition(restart.snapshot.cursor == [2] && restart.pendingProjectionCount == 33)
        print("Projection damage: 33 unverified records retained, valid recall behind prefix, restart and subsequent sync passed.")
    }

    private static func retransmission(account: String, peer: String, command: DeferredCommand) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("replay.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        func deliver(_ store: DemoStore, _ cursor: UInt8) async {
            await store.refreshLive(authorized: { true }) { _ in
                .init(cursor: [cursor], hasMore: false, messages: [], deferred: [command])
            }
        }
        let store = await open()
        await deliver(store, 1)
        await deliver(store, 2)
        precondition(store.pendingProjectionCount == 1 && store.snapshot.cursor == [2])
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        func sql(_ query: String) { precondition(sqlite3_exec(handle, query, nil, nil, nil) == SQLITE_OK) }
        sql("""
            UPDATE inbox_projection SET payload=zeroblob(size);
            CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END;
            """)
        let broken = await open()
        precondition(broken.reviewLocalProjection() == nil)
        await deliver(broken, 3)
        let rolledBack = await open()
        precondition(rolledBack.snapshot.cursor == [2] && rolledBack.reviewLocalProjection() == nil)
        sql("DROP TRIGGER deny")
        await deliver(rolledBack, 3)
        let recovered = await open()
        precondition(recovered.snapshot.cursor == [3] && recovered.pendingProjectionCount == 1)
        precondition(recovered.reviewLocalProjection()?.commands == [command])
        let strict = try db.load(account: account, light: true)
        precondition(strict.snapshot?.projectionJournal?.bytes == Int64(command.payload.count))
        sql("""
            CREATE TEMP TABLE verify(n INTEGER CHECK(n=1));
            INSERT INTO verify SELECT count(*) FROM inbox_projection_quarantine WHERE payload=zeroblob(size);
            """)
        await recovered.maintainProjection { true }
        precondition(recovered.pendingProjectionCount == 0 && recovered.history(peer).filter { $0.id == "18" }.count == 1)
        print("Deferred replay: healthy duplicate, rollback, quarantine, retry after restart and exact projection passed.")
    }

    private static func pendingLists(account: String, peer: String) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("pending.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        var state = InboxSnapshot(account: account)
        var directory = DirectoryCache()
        directory.identities.insert(peer)
        state.directory = directory
        state.cursor = [1]
        let transfer = ChatMessage(id: "41", threadID: peer, body: "转账消息\n原消息状态：等待收款", outgoing: false,
            timestamp: 100, applicationMessage: .init(subtype: 2000, placeholder: false, paymentKey: String(repeating: "a", count: 64),
                paymentCard: .init(kind: "transfer", amountText: "5.00", title: nil, subtitle: nil, initialStatus: 1,
                                   beginTime: 100, invalidTime: 120, groupAARole: nil, payerCount: nil, protectedPacket: nil)))
        state.messages = [transfer, .init(id: "60", threadID: peer, body: "old", outgoing: false, timestamp: 1055)]
        for id in 1001...1062 {
            state.messages.append(.init(id: String(id), threadID: peer, body: "文件", outgoing: false, timestamp: Double(id),
                attachedFile: .init(name: PrivateMessageCodec.filename(UUID()), byteCount: 4096, protectedPacket: Data([0x55]))))
        }
        try disk.save(JSONEncoder().encode(state))
        let store = await open()
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        let generation = store.projectionGeneration!
        func sql(_ text: String) { precondition(sqlite3_exec(handle, text, nil, nil, nil) == SQLITE_OK) }
        func expectInvalid(_ operation: () throws -> Void) throws {
            do {
                try operation()
                preconditionFailure("mismatched file identity accepted")
            } catch InboxError.invalidSnapshot {}
        }
        func selection() throws -> [ChatMessage] {
            try db.privateFilesForDestruction(thread: peer, account: account, generation: generation)
        }
        func recalledFiles() throws -> Int {
            try db.privateFileRecalls(thread: peer, account: account, generation: generation, recalled: ["1062"]).count
        }
        // Valid JSON copied to another physical key must never redirect a recall or erase.
        sql("""
            CREATE TEMP TABLE saved_file AS SELECT value FROM messages WHERE message='1062';
            UPDATE messages SET value=(SELECT value FROM messages WHERE message='1061') WHERE message='1062';
            """)
        let key = MessageKey(threadID: peer, serverOrLocalID: "1062")
        try expectInvalid { _ = try db.selectedRows([key], account: account, generation: generation) }
        try expectInvalid { _ = try db.visibleRow(key, account: account, generation: generation) }
        try expectInvalid { _ = try db.visibleRows([key], account: account, generation: generation) }
        try expectInvalid { _ = try db.serviceRows(key, account: account, generation: generation) }
        try expectInvalid { _ = try db.readBoundary(thread: peer, account: account, generation: generation) }
        try expectInvalid { _ = try db.summaries(account: account, generation: generation) }
        try expectInvalid { _ = try db.page(thread: peer, account: account, generation: generation) }
        for direct in [true, false] {
            try expectInvalid {
                _ = try db.syncSelection(keys: direct ? [key] : [], recalls: direct ? [] : [key], threads: [peer],
                                         account: account, generation: generation)
            }
        }
        try expectInvalid { _ = try selection() }
        let aliased = try recalledFiles()
        let page = try await store.privateFileRows(thread: peer, offset: 0)
        precondition(aliased == 0 && page.map(\.id) == (1002...1061).reversed().map { String($0) })
        sql("UPDATE messages SET value=(SELECT value FROM saved_file) WHERE message='1062'")
        sql("UPDATE message_timeline SET service='9999' WHERE message='1062'")
        try expectInvalid { _ = try db.visibleRow(key, account: account, generation: generation) }
        try expectInvalid { _ = try selection() }
        sql("UPDATE message_timeline SET service='1062' WHERE message='1062'")
        let healthy = try selection(), matched = try recalledFiles()
        precondition(healthy.count == 62 && matched == 1)
        let boundary = try db.readBoundary(thread: peer, account: account, generation: generation)
        precondition(boundary?.serverID == key.serverOrLocalID)
        print("Identity checks: copied payload and mismatched service rejected, intact selection restored.")
        sql("UPDATE messages SET value=X'7b' WHERE message='60'")
        let update = PaymentUpdate(thread: peer, key: String(repeating: "a", count: 64), sourceID: "42",
                                   sequence: nil, stamp: 110, kind: .transfer, status: 2, receive: nil)
        let message = ChatMessage(id: "61", threadID: peer, body: "new", outgoing: false, timestamp: 115)
        let commands = [41, 1062].map { id in
            fixture(from: account, to: peer, id: UInt64(id + 3000), type: 10002,
                text: "<sysmsg type='revokemsg'><revokemsg><session>\(peer)</session><newmsgid>\(id)</newmsgid></revokemsg></sysmsg>")
        }
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [], deferred: commands)
        }
        let now = Date(timeIntervalSince1970: 109)
        let before = try await store.pendingTransfers(at: now)
        precondition(before.map(\.id) == [transfer.key])
        let deny = "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END"
        precondition(sqlite3_exec(handle, deny, nil, nil, nil) == SQLITE_OK)
        let failed = await store.repairLocalProjection(store.reviewLocalProjection()!, permitted: { true })
        precondition(failed == .storageUnavailable)
        func check(_ source: DemoStore) async throws {
            let transfers = try await source.pendingTransfers(at: now)
            let first = try await source.privateFileRows(thread: peer, offset: 0)
            let second = try await source.privateFileRows(thread: peer, offset: 60)
            precondition(transfers.isEmpty && source.privateRecallIDs(in: peer) == ["41","1062"])
            precondition(first.count == 60 && second.count == 1)
            precondition((first + second).map(\.id) == (1001...1061).reversed().map { String($0) })
        }
        try await check(store)
        let reopened = await open()
        try await check(reopened)
        precondition(sqlite3_exec(handle, "DROP TRIGGER deny", nil, nil, nil) == SQLITE_OK)
        let retried = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        guard case .applied = retried else { preconditionFailure("pending lists retry") }
        try await check(reopened)
        // A truncated unrelated message must not authorize partial destruction.
        do {
            _ = try db.privateFilesForDestruction(thread: peer, account: account, generation: reopened.projectionGeneration!)
            preconditionFailure("unsafe destruction")
        } catch InboxError.invalidSnapshot {}
        // New, non-recalled payment card in the damaged conversation.
        let card = ChatMessage(id: "43", threadID: peer, body: transfer.body, outgoing: false,
                            timestamp: transfer.timestamp, applicationMessage: transfer.applicationMessage)
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [3], hasMore: false, messages: [card], deferred: [])
        }
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [4], hasMore: false, messages: [message], deferred: [], paymentUpdates: [update])
        }
        let checkpoint = try db.load(account: account, light: true)
        precondition(checkpoint.snapshot?.cursor == [4])
        let saved = try db.selectedRows([message.key, card.key], account: account, generation: checkpoint.generation!)
        precondition(saved.contains(message) && saved.first { $0.key == card.key }?.applicationMessage?.paymentState == update)
        precondition(checkpoint.snapshot?.paymentObservations?[update.indexKey] == update)
        print("Pending transfer and private file pages: rollback, restart, retry, 60+1 ordered rows without gaps passed.")
    }

    private static func searchRecallRollback(account: String, peer: String, original: ChatMessage,
                                             recall: DeferredCommand) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("search.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        let wrongThread = fixture(from: account, to: peer, id: 202, type: 10002,
            text: "<sysmsg type='revokemsg'><revokemsg><session>other</session><newmsgid>18</newmsgid></revokemsg></sysmsg>")
        let visible = ChatMessage(id: "18", threadID: peer, body: "visible", outgoing: false, timestamp: 101)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false, messages: [original, visible], deferred: [recall, wrongThread])
        }
        let request = InboxSearchRequest(original.body, scope: .messages, categories: [], messageLimit: 5)!
        let revision = store.inboxSearchRevision
        let before = await store.searchInboxInBackground(request, revision: revision) { true }
        precondition(before?.messageCount == 1)
        let reader = LocalConversationReader(store: store, thread: peer, permitsRead: { true })
        let archive = LocalArchiveReader(store: store, threads: [peer], permitsRead: { true })!
        let mask = reader.recallRevision
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        let deny = "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'rollback'); END"
        precondition(sqlite3_exec(handle, deny, nil, nil, nil) == SQLITE_OK)
        let failed = await store.repairLocalProjection(store.reviewLocalProjection()!, permitted: { true })
        precondition(failed == .storageUnavailable && revision != store.inboxSearchRevision)
        let stale = await store.searchInboxInBackground(request, revision: revision) { true }
        precondition(stale == nil && mask != reader.recallRevision && archive.recalls == [original.key])
        let direct = try reader.search(original.body)
        let background = try await reader.readPage(query: original.body)
        let local = try await archive.readMessages(query: original.body)
        precondition(direct.messages.isEmpty && background.messages.isEmpty && local.items.isEmpty)
        let reopened = await open()
        for source in [store, reopened] {
            let hits = await source.searchInboxInBackground(request, revision: source.inboxSearchRevision) { true }
            precondition(hits?.messageCount == 0 && source.isRecalled(original.key) && !source.isRecalled(visible.key))
            precondition(source.snapshot.cursor == [1] && source.pendingProjectionCount == 2)
        }
        print("Recall search: stale revision rejected, FTS, background reader, scoped archive, wrong-thread rejection and offline reopen passed.")
    }

    private static func mediaRecallRollback(account: String, peer: String) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("media.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        let packet = Data([0x55])
        let rows: [ChatMessage] = [
            .init(id: "101", threadID: peer, body: "文件", outgoing: false, timestamp: 100,
                  attachedFile: .init(name: "fixture.pdf", byteCount: 1024, protectedPacket: packet)),
            .init(id: "102", threadID: peer, body: "语音", outgoing: false, timestamp: 101,
                  attachedVoice: .init(durationMS: 600, protectedPacket: packet)),
            .init(id: "103", threadID: peer, body: "视频", outgoing: false, timestamp: 102,
                  attachedVideo: .init(seconds: 12, copies: [.init(kind: .standard, byteCount: 4096)], protectedPacket: packet)),
            .init(id: "104", threadID: peer, body: "表情", outgoing: false, timestamp: 103,
                  attachedSticker: .init(digest: String(repeating: "a", count: 32), protectedPacket: packet)),
            .init(id: "105", threadID: peer, body: "图片", outgoing: false, timestamp: 104,
                  attachedImage: .init(variants: [.standard], protectedPacket: packet))
        ]
        let commands = (101...105).map { id in
            fixture(from: account, to: peer, id: UInt64(id + 200), type: 10002,
                text: "<sysmsg type='revokemsg'><revokemsg><session>\(peer)</session><newmsgid>\(id)</newmsgid></revokemsg></sysmsg>")
        }
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [11], hasMore: false, messages: rows, deferred: commands)
        }
        func offered(_ store: DemoStore) -> [Bool] {
            [store.file(for: rows[0].key) != nil, store.voice(for: rows[1].key) != nil,
             store.video(for: rows[2].key) != nil, store.sticker(for: rows[3].key) != nil,
             store.picture(for: rows[4].key, cachedOnly: true) != nil]
        }
        let before = try await store.conversationGallery(in: peer, allowChannels: true)
        _ = try await store.loadTimeline(peer, request: .latest)
        let revision = store.galleryRevision(in: peer)
        precondition(before.count == 2 && offered(store).allSatisfy { $0 })
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        let deny = "CREATE TRIGGER deny BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'rollback'); END"
        precondition(sqlite3_exec(handle, deny, nil, nil, nil) == SQLITE_OK)
        let review = store.reviewLocalProjection()!
        let failed = await store.repairLocalProjection(review, permitted: { true })
        precondition(failed == .storageUnavailable && revision != store.galleryRevision(in: peer))
        let timeline = try await store.loadTimeline(peer, request: .latest)
        let masked = try await store.conversationGallery(in: peer, allowChannels: true)
        precondition(timeline.rows == rows.map { $0.redacted() } && masked.isEmpty && !offered(store).contains(true))
        precondition(rows.allSatisfy {
            store.isRecalled($0.key) && store.retainedRecalledMessage($0.key) == nil &&
                store.conversationGalleryEntry(for: $0.key, in: peer, allowChannels: true) == nil
        })
        precondition(sqlite3_exec(handle, "DROP TRIGGER deny", nil, nil, nil) == SQLITE_OK)
        let recovery = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        let pending = try await recovery.loadTimeline(peer, request: .latest)
        let gallery = try await recovery.conversationGallery(in: peer, allowChannels: true)
        precondition(gallery.isEmpty && pending.rows == rows.map { $0.redacted() } && !offered(recovery).contains(true))
        precondition(recovery.pendingProjectionCount == 5 && recovery.snapshot.cursor == [11])
        let retried = await recovery.repairLocalProjection(review, permitted: { true })
        guard case .applied = retried else { preconditionFailure("retry failed") }
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        _ = try await reopened.loadTimeline(peer, request: .latest)
        let after = try await reopened.conversationGallery(in: peer, allowChannels: true)
        precondition(after.isEmpty && !offered(reopened).contains(true))
        precondition(rows.allSatisfy { reopened.retainedRecalledMessage($0.key)?.key == $0.key })
        print("Media recall: five ordinary lookups masked on rollback; dedicated retained viewer available after commit and restart.")
    }

    private static func journalReplay(account: String, peer: String, original: ChatMessage,
                                      recovered: DeferredCommand, recall: DeferredCommand) async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let disk = DiskInbox(url: root.appendingPathComponent("fixture.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        let store = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        let unsupported = (1...32).map { fixture(from: peer, to: account, id: UInt64(100 + $0), type: 12345, text: "Unknown") }
        let invalid = DeferredCommand(kind: 5, payload: [0x0a, 0xff])
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [23], hasMore: false, messages: [original],
                  deferred: unsupported + [invalid, recovered, recall, recovered])
        }
        precondition(store.reviewLocalProjection()?.count == 32 && store.pendingProjectionCount == 35)
        let beyondWindow = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(beyondWindow.isRecalled(original.key) && beyondWindow.pendingProjectionCount == 35)
        precondition(beyondWindow.snapshot.projectionJournal?.after == 0 && !beyondWindow.snapshot.didReadDeferredMessages)
        await store.maintainProjection { false }
        precondition(store.snapshot.projectionJournal?.after == 0)
        await store.maintainProjection { true }
        precondition(store.reviewLocalProjection()?.commands == [invalid, recovered, recall])
        let reopened = await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        precondition(reopened.reviewLocalProjection()?.commands == [invalid, recovered, recall])
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        precondition(sqlite3_exec(handle, """
            CREATE TRIGGER fail_receipt BEFORE UPDATE ON inbox_state
            BEGIN SELECT RAISE(ABORT, 'rollback projection'); END;
            """, nil, nil, nil) == SQLITE_OK)
        let failed = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        precondition(failed == .storageUnavailable && reopened.isRecalled(original.key))
        let rollback = try db.load(account: account)
        precondition(rollback.snapshot?.projectionJournal?.count == 35 && rollback.snapshot?.messages.count == 1)
        precondition(rollback.snapshot?.cursor == [23])
        precondition(sqlite3_exec(handle, "DROP TRIGGER fail_receipt", nil, nil, nil) == SQLITE_OK)
        await reopened.maintainProjection { true }
        precondition(reopened.snapshot.cursor == [23] && reopened.pendingProjectionCount == 33)
        precondition(reopened.isRecalled(original.key) && reopened.unread(in: peer) == 1)
        precondition(reopened.history(peer).filter { $0.id == "18" }.count == 1)
        let saved = try db.load(account: account)
        precondition(saved.snapshot?.recalled?.contains(original.key) == true)
        precondition(saved.snapshot?.projectionJournal?.count == 33 && saved.snapshot?.cursor == [23])
        let blocked = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        precondition(blocked == .unchanged(remaining: 33))
        let next = fixture(from: peer, to: account, id: 26, type: 1, text: "More")
        await reopened.refreshLive(authorized: { true }) { _ in
            .init(cursor: [24], hasMore: false, messages: [], deferred: [next])
        }
        let result = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        precondition(result == .applied(processed: 1, addedMessages: 1, remaining: 33))
        precondition(reopened.snapshot.cursor == [24])
        print("SQLite projection: permission gate, retry rotation, restart, rollback, malformed isolation, dedup, recall and unread passed.")
    }

    private static func archivedCommandsCanBeRepaired(account: String, peer: String) async {
        let disk = ProjectionDisk()
        let store = DemoStore(liveAccount: account, disk: disk)
        let unsupported = (1...256).map { fixture(from: peer, to: account, id: UInt64($0), type: 12345, text: "Unknown") }
        let archived = fixture(from: peer, to: account, id: 257, type: 1, text: "Archived fixture")
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [9], hasMore: false, messages: [], deferred: unsupported + [archived])
        }
        let reopened = DemoStore(liveAccount: account, disk: disk)
        precondition(reopened.reviewLocalProjection()?.count == 257)
        let outcome = await reopened.repairLocalProjection(reopened.reviewLocalProjection()!, permitted: { true })
        precondition(outcome == .applied(processed: 1, addedMessages: 1, remaining: 256))
        precondition(reopened.snapshot.cursor == [9] && reopened.snapshot.deferred == unsupported &&
                     reopened.snapshot.deferredOverflow == nil && reopened.history(peer).first?.id == "257")

        // A byte limit, not simply the number of entries, may require spill.
        let full = DeferredCommand(kind: 4_001, payload: Array(repeating: 3, count: 512 * 1024))
        let extra = DeferredCommand(kind: 4_002, payload: [7])
        var checkpoint = InboxSnapshot(account: account)
        try! checkpoint.retainDeferred([full, extra])
        precondition(checkpoint.deferred == [full] && checkpoint.deferredOverflow?.map(\.unpacked) == [extra])
    }

    private static func applicationMessagesUpgradeWithoutDuplicating(account: String, peer: String) async {
        let store = DemoStore(liveAccount: account, disk: ProjectionDisk())
        let summary = fixture(from: peer, to: account, id: 700, type: 49,
            text: "<msg><appmsg><type>87</type><textannouncement>Hello &amp; welcome</textannouncement></appmsg></msg>")
        let unknown = fixture(from: peer, to: account, id: 701, type: 49,
            text: "<msg><appmsg><type>999</type><title>private-nested-title</title></appmsg></msg>")
        let stub = ChatMessage(id: "700", threadID: peer, body: ApplicationMessageProjection.unsupportedBody,
                               outgoing: false, timestamp: 100,
                               applicationMessage: .init(subtype: 87, placeholder: true))
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [42], hasMore: false, messages: [stub], deferred: [summary, unknown])
        }
        precondition(store.quoteOriginal(stub.key) == nil && store.copyableChatText(stub) == nil)
        precondition(!LocalConversationReader.replyable(stub))
        let repaired = await store.repairLocalProjection(store.reviewLocalProjection()!, permitted: { true })
        precondition(repaired == .applied(processed: 1, addedMessages: 1, remaining: 1))
        let rows = store.history(peer)
        precondition(rows.count == 2 && store.unread(in: peer) == 1 && store.snapshot.cursor == [42])
        let notice = rows.first { $0.id == "700" }!
        precondition(notice.applicationMessage?.subtype == 87 && store.quoteOriginal(notice.key) == nil)
        precondition(notice.body == "群公告\nHello & welcome")
        let fallback = rows.first { $0.id == "701" }!
        precondition(fallback.isUnsupportedApplicationMessage && fallback.body == ApplicationMessageProjection.unsupportedBody)
        precondition(store.snapshot.deferred == [unknown])
        let repeated = await store.repairLocalProjection(store.reviewLocalProjection()!, permitted: { true })
        precondition(repeated == .unchanged(remaining: 1) && store.history(peer).count == 2)
    }

    private static func sharedStickerGetsSourceOnReopen(account: String, peer: String) async {
        let disk = ProjectionDisk()
        let store = DemoStore(liveAccount: account, disk: disk)
        let digest = "0123456789abcdef0123456789abcdef"
        let packet = fixture(from: peer, to: account, id: 734, type: 49,
            text: "<msg><appmsg><type>8</type></appmsg><emoji len='64' md5='\(digest)' externurl='https://wxapp.tc.qq.com/fixture'/></msg>")
        let old = ChatMessage(id: "734", threadID: peer, body: "表情", outgoing: false, timestamp: 100,
                              attachedSticker: .init(digest: nil, protectedPacket: nil))
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [77], hasMore: false, messages: [old], deferred: [packet])
        }
        let restored = DemoStore(liveAccount: account, disk: disk)
        let available = restored.sticker(for: old.key)
        precondition(available?.digest == digest && available?.protectedPacket == Data(packet.payload))
        precondition(restored.snapshot.cursor == [77] && restored.snapshot.deferred.isEmpty &&
                     restored.history(peer).count == 1 && restored.unread(in: peer) == 1)
    }

    private static func fixture(from: String, to: String, id: UInt64, type: UInt64, text: String) -> DeferredCommand {
        func varint(_ value: UInt64) -> [UInt8] {
            var value = value, result: [UInt8] = []
            while value >= 128 { result.append(UInt8(value & 127) | 128); value >>= 7 }
            return result + [UInt8(value)]
        }
        func number(_ field: UInt64, _ value: UInt64) -> [UInt8] { varint(field << 3) + varint(value) }
        func bytes(_ field: UInt64, _ value: [UInt8]) -> [UInt8] {
            varint((field << 3) | 2) + varint(UInt64(value.count)) + value
        }
        let fields = [
            number(1, 1), bytes(2, bytes(1, Array(from.utf8))), bytes(3, bytes(1, Array(to.utf8))),
            number(4, type), bytes(5, bytes(1, Array(text.utf8))), number(6, 0), number(7, 0),
            bytes(8, number(1, 0) + bytes(2, [])), number(9, 100), number(12, id)
        ]
        return .init(kind: 5, payload: fields.flatMap { $0 })
    }
}
