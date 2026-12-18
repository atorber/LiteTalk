import ChatStorage
import CryptoKit
import Darwin
import Foundation
import SQLite3
import OSLog

/// Per-account app-owned database. The v1 checkpoint remains untouched:
/// never consult it once the SQLite schema and initial state have committed.
struct SQLiteInbox: Sendable {
    struct Commit: Sendable {
        let generation: Int64
        var previousGalleryEpoch: Int64?
        // Only populated for writes with an exact timeline delta. nil requires a full refresh.
        var changedTimelineKeys: Set<MessageKey>?
        let journal: ProjectionJournal?
        let readCount: Int?
        var contactCheckpoint: ContactChangeCheckpoint?
        var directoryTables: DirectoryTables?
        var inventory: DirectoryInventory?
        var rosterVersions: [String: UInt32]?

        func published(_ state: InboxSnapshot) -> InboxSnapshot {
            var result = state
            result.deferred = []
            result.deferredOverflow = nil
            result.projectionJournal = journal
            result.sqliteReadCount = readCount
            result.changedReadThreads = nil
            result.confirmedMemberships = nil
            result.remoteReadResults = nil
            result.contactChanges = contactCheckpoint
            result.sqliteDirectory = directoryTables
            result.sqliteInventory = inventory
            if let directoryTables {
                result.contactChanges?.pending = directoryTables.savedPending
                result.directory?.rosters = [:]
                result.directory?.storedRosterVersions = rosterVersions
            }
            return result
        }
    }

    struct Loaded {
        let snapshot: InboxSnapshot?
        let generation: Int64?
        var pendingRecalls = Set<MessageKey>()

        init(snapshot: InboxSnapshot?, generation: Int64? = nil) {
            self.snapshot = snapshot
            self.generation = generation
        }
    }

    let legacy: DiskInbox
    #if XIAOMEI_INBOX_TESTS
    private let testPageLimit: (@Sendable () -> Int?)?

    init(legacy: DiskInbox, testPageLimit: (@Sendable () -> Int?)? = nil) {
        self.legacy = legacy
        self.testPageLimit = testPageLimit
    }
    #else
    init(legacy: DiskInbox) { self.legacy = legacy }
    #endif

    private func connect(create: Bool = false) throws -> Database {
        // Darwin's sandbox path can run through /var -> /private/var.
        // Resolve the app-owned directory, but never resolve the database leaf.
        var info = stat()
        guard directory.path.withCString({ lstat($0, &info) }) == 0,
              (info.st_mode & S_IFMT) == S_IFDIR,
              let resolved = directory.path.withCString({ realpath($0, nil) }) else {
            throw InboxError.invalidSnapshot
        }
        defer { free(resolved) }
        let path = String(cString: resolved) + "/" + url.lastPathComponent
        let db = try Database(path, create: create)
        #if XIAOMEI_INBOX_TESTS
        if let limit = testPageLimit?() { try db.exec("PRAGMA max_page_count=\(limit)") }
        #endif
        return db
    }

    var directory: URL { legacy.url.deletingPathExtension().appendingPathExtension("sqlite") }
    var url: URL { directory.appendingPathComponent("inbox.sqlite3") }
    // Keep the marker outside the SQLite directory so the entire database
    // directory can go missing without making a stale JSON look authoritative.
    private var migrationMarker: URL { legacy.url.deletingPathExtension().appendingPathExtension("sqlite-migrated") }

    func wasMigrated() throws -> Bool {
        var info = stat()
        if migrationMarker.path.withCString({ lstat($0, &info) }) == 0 {
            guard (info.st_mode & S_IFMT) == S_IFREG else { throw InboxError.invalidSnapshot }
            return true
        }
        guard errno == ENOENT else { throw InboxError.invalidSnapshot }
        return false
    }

    /// Must succeed before permitting any new cursor/message writes. If the
    /// app stops between copying v1 and writing this marker, nothing newer
    /// than the migration source has been committed by this release.
    func finishMigration() throws {
        guard try !wasMigrated() else { return }
        do {
            #if os(iOS)
            try Data([1]).write(to: migrationMarker, options: [.atomic, .completeFileProtection])
            #else
            try Data([1]).write(to: migrationMarker, options: .atomic)
            #endif
        } catch {
            if Self.isOutOfSpace(error) { throw InboxError.noSpace }
            throw error
        }
    }

    static func appSupport(for account: String) throws -> Self {
        Self(legacy: try DiskInbox.appSupport(for: account))
    }

    /// Explicit checkpoint inspection retains the strict integrity contract.
    func load(account: String, light: Bool = false) throws -> Loaded {
        try loadCheckpoint(account: account, light: light, strictWindow: true)
    }

    private func loadCheckpoint(account: String, light: Bool, strictWindow: Bool) throws -> Loaded {
        let migrated = try wasMigrated()
        var info = stat()
        let found = url.path.withCString { lstat($0, &info) }
        if found == 0 {
            guard (info.st_mode & S_IFMT) == S_IFREG else { throw InboxError.invalidSnapshot }
            // A writer may have been killed mid-transaction; opening read-write
            // (without CREATE) permits SQLite to recover a hot journal.
            let db = try connect()
            if let loaded = try db.transaction(writing: false, { () throws -> Loaded? in
                switch try db.schemaVersion() {
                case 0:
                    guard !migrated else { throw InboxError.missingDatabase }
                    guard try db.isUninitialized() else { throw InboxError.invalidSnapshot }
                    return nil
                case 1...4: return try db.load(account: account, readHistory: !light, strictWindow: strictWindow)
                default: throw InboxError.invalidSnapshot
                }
            }) {
                guard light, var snapshot = loaded.snapshot, let generation = loaded.generation,
                      try db.schemaVersion() >= 2 else { return loaded }
                snapshot.deferMessages { try readAll(account: account, generation: generation) }
                return .init(snapshot: snapshot, generation: generation)
            }
        } else if errno != ENOENT {
            throw InboxError.invalidSnapshot
        }
        guard !migrated else { throw InboxError.missingDatabase }
        guard let data = try legacy.load() else { return .init(snapshot: nil) }
        let snapshot = try JSONDecoder().decode(InboxSnapshot.self, from: data)
        try snapshot.validate(for: account)
        return .init(snapshot: snapshot)
    }

    /// Reconstruct only the display mask before publishing an inbox. Do not
    /// advance the retry window, remove receipts, or apply other command effects.
    func loadForDisplay(account: String) throws -> Loaded {
        var loaded = try loadCheckpoint(account: account, light: true, strictWindow: false)
        guard let state = loaded.snapshot, let generation = loaded.generation,
              let journal = state.projectionJournal, journal.count > 0 else { return loaded }
        loaded.pendingRecalls = try read(account, generation) { db in
            // Narrow candidates across all windows. Only the account-bound
            // protocol decoder (not a string match) can authorize a recall.
            let query = try db.prepare("""
                SELECT seq,digest,kind,size,payload FROM inbox_projection
                WHERE kind=5 AND size<=\(DeferredProjectionBudget.bytes)
                AND instr(payload,CAST('revokemsg' AS BLOB))>0
                """)
            var targets = Set<MessageKey>()
            var rejected = 0
            defer { db.reportInvalidProjections(rejected) }
            while try query.step() {
                try Task.checkCancellation()
                guard let record = try db.projectionRecord(query) else { rejected += 1; continue }
                let command = record.unpacked
                guard let page = try? RustSync.reproject([command], account: account),
                      page.cursor.isEmpty, !page.hasMore, page.deferred.isEmpty, page.messages.isEmpty,
                      page.contactRemovals?.isEmpty ?? true, page.groupDepartures?.isEmpty ?? true,
                      page.callEvents?.isEmpty ?? true, page.migrationEvents?.isEmpty ?? true,
                      let keys = page.recalls else { continue }
                targets.formUnion(keys)
            }
            // Apply the same sender and time checks as normal sync for a
            // completed upload referenced by its former notice ID.
            var known: [MessageKey: ChatMessage] = [:]
            for key in targets {
                guard let alias = state.replacedUploadNotices?[key.threadID + "\0" + key.serverOrLocalID],
                      alias.redirect == true else { continue }
                let file = MessageKey(threadID: key.threadID, serverOrLocalID: alias.fileMessageID)
                for id in [key, file] {
                    if let row = try db.timelineRow(id, visible: false), row.key == id { known[id] = row }
                }
            }
            let page = SyncPage(cursor: [], hasMore: false, messages: [], deferred: [], recalls: Array(targets))
            let plan = try page.uploadPlan(in: state, known: known, handled: [], now: Date().timeIntervalSince1970)
            return plan.recalled.subtracting(state.recalled ?? [])
        }
        return loaded
    }

    /// Called after account/lease validation. Schema, all migrated rows and
    /// state become visible together or not at all.
    func initialize(_ snapshot: InboxSnapshot) throws -> Int64 {
        try snapshot.validate(for: snapshot.account, sqlite: true)
        do {
            #if os(iOS)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                attributes: [.protectionKey: FileProtectionType.complete, .posixPermissions: 0o700])
            #else
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                attributes: [.posixPermissions: 0o700])
            #endif
        } catch {
            if Self.isOutOfSpace(error) { throw InboxError.noSpace }
            throw error
        }
        guard try !wasMigrated() else { throw InboxError.missingDatabase }
        let db = try connect(create: true)
        return try db.transaction(writing: true) {
            guard try db.schemaVersion() == 0, try db.isUninitialized() else {
                throw InboxError.conflictingReplay
            }
            try db.exec("""
                CREATE TABLE inbox_state (
                    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
                    account TEXT NOT NULL, generation INTEGER NOT NULL CHECK (generation > 0),
                    cursor BLOB NOT NULL, value BLOB NOT NULL
                ) STRICT;
                CREATE TABLE messages (
                    thread TEXT NOT NULL, message TEXT NOT NULL, position INTEGER NOT NULL,
                    value BLOB NOT NULL, PRIMARY KEY(thread, message)
                ) STRICT, WITHOUT ROWID;
                CREATE INDEX messages_position ON messages(position);
                PRAGMA user_version = 1;
                """)
            try db.writeRows(snapshot.messages, replacing: [])
            _ = try db.writeState(snapshot, generation: 1)
            return 1
        }
    }

    func deferHistory(_ metadata: InboxSnapshot, generation: Int64) -> InboxSnapshot {
        var state = metadata.metadata()
        let account = state.account
        state.deferMessages { try readAll(account: account, generation: generation) }
        return state
    }

    struct PendingItem: Identifiable, Sendable {
        let id: Int64
        let digest: Data
        let kind: Int32
        let size: Int
    }

    func pendingPage(after: Int64, account: String, generation: Int64) throws -> [PendingItem] {
        try read(account, generation) { db in
            let read = try db.prepare("SELECT seq,digest,kind,size FROM inbox_projection WHERE seq>? ORDER BY seq LIMIT 40")
            try read.bind(after, 1)
            var page: [PendingItem] = []
            while try read.step() {
                guard let kind = Int32(exactly: read.int(2)) else { throw InboxError.invalidSnapshot }
                page.append(.init(id: read.int(0), digest: try read.blob(1), kind: kind, size: Int(read.int(3))))
            }
            return page
        }
    }

    func pendingPreview(_ item: PendingItem, account: String, generation: Int64) throws -> ArchivedDeferredCommand {
        try read(account, generation) { db in
            let read = try db.prepare("""
                SELECT seq,digest,kind,size,payload FROM inbox_projection
                WHERE seq=? AND digest=? AND kind=5 AND size<=65536
                """)
            try read.bind(item.id, 1)
            try read.bind(item.digest, 2)
            guard try read.step(), let verified = try db.projectionRecord(read) else { throw InboxError.invalidSnapshot }
            return verified
        }
    }

    func recent(since: Date, account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE stamp>=? AND t.local=0 ORDER BY m.position
                """)
            try query.bind(since.timeIntervalSince1970, 1)
            var rows: [ChatMessage] = []
            while try query.step() { rows.append(try db.row(query, 0)) }
            return rows
        }
    }

    func readBoundary(thread: String, account: String, generation: Int64) throws -> ConversationReadBoundary? {
        try read(account, generation) { try $0.conversationBoundary(thread: thread, account: account) }
    }

    func existingKeys(_ keys: Set<MessageKey>, account: String, generation: Int64) throws -> Set<MessageKey> {
        guard !keys.isEmpty else { return [] }
        return try read(account, generation) { db in
            let query = try db.prepare("SELECT 1 FROM messages WHERE thread=? AND message=? LIMIT 1")
            var found = Set<MessageKey>()
            for key in keys {
                try query.bind(key.threadID, 1)
                try query.bind(key.serverOrLocalID, 2)
                if try query.step() { found.insert(key) }
                try query.reset()
            }
            return found
        }
    }

    private func readAll(account: String, generation: Int64) throws -> [ChatMessage] {
        let db = try connect()
        return try db.transaction(writing: false) {
            try db.checkGeneration(account, generation)
            guard let snapshot = try db.load(account: account).snapshot else { throw InboxError.invalidSnapshot }
            return snapshot.messages
        }
    }

    func ensureTimeline(account: String, generation: Int64) throws {
        let db = try connect()
        if (3...4).contains(try db.schemaVersion()) { return }
        try db.transaction(writing: true) {
            try db.checkGeneration(account, generation)
            let version = try db.schemaVersion()
            if (3...4).contains(version) { return }
            guard version == 1 || version == 2 else { throw InboxError.invalidSnapshot }
            if version == 1 {
                guard let checkpoint = try db.load(account: account).snapshot else { throw InboxError.invalidSnapshot }
                try db.exec("""
                    CREATE TABLE message_timeline(
                        thread TEXT NOT NULL, message TEXT NOT NULL, service TEXT NOT NULL,
                        stamp REAL NOT NULL, tie TEXT NOT NULL, part INTEGER NOT NULL,
                        visible INTEGER NOT NULL, local INTEGER NOT NULL, pending INTEGER NOT NULL,
                        PRIMARY KEY(thread,message)
                    ) STRICT, WITHOUT ROWID;
                    CREATE INDEX timeline_order ON message_timeline(thread,stamp DESC,tie DESC,part DESC,message DESC)
                        WHERE visible=1;
                    CREATE INDEX timeline_recent ON message_timeline(stamp DESC);
                    CREATE INDEX timeline_service ON message_timeline(thread,service);
                    CREATE INDEX timeline_pending ON message_timeline(pending) WHERE pending<>0;
                    """)
                try db.indexRows(checkpoint.messages, recalled: checkpoint.recalled ?? [])
            }
            // The quote index stores ids only; backfill one row at a time.
            try db.exec("""
                CREATE TABLE message_quotes(
                    thread TEXT NOT NULL, message TEXT NOT NULL, target TEXT NOT NULL,
                    PRIMARY KEY(thread,message)
                ) STRICT, WITHOUT ROWID;
                CREATE INDEX quote_target ON message_quotes(thread,target);
                CREATE INDEX timeline_search_order ON message_timeline(stamp DESC,tie DESC,part DESC,message DESC,thread ASC)
                    WHERE visible=1;
                """)
            try db.backfillQuoteIndex()
            try db.exec("PRAGMA user_version=3")
        }
    }

    struct Page {
        let rows: [ChatMessage]
        let hasOlder: Bool
    }
    struct Summary {
        var threads: Set<String>
        var latest: [String: ChatMessage]
    }

    enum WindowRequest: @unchecked Sendable {
        case latest, older(ChatMessage), newer(ChatMessage), around(MessageKey), refresh([ChatMessage], includeLatest: Bool)
    }

    struct Window: @unchecked Sendable {
        var rows: [ChatMessage]
        var latest: [ChatMessage] = []
        var hasOlder = false
        var hasNewer = false
        var rowsByKey: [MessageKey: [ChatMessage]] = [:]
        var services: [MessageKey: [ChatMessage]] = [:]
        var readBoundary: ConversationReadBoundary?
        var didReadBoundary = false
    }

    func window(thread: String, request: WindowRequest, account: String, generation: Int64) throws -> Window {
        try read(account, generation) { db in
            var window: Window
            switch request {
            case .latest:
                let page = try db.page(thread: thread, boundaryRow: nil, newer: false, limit: 60)
                window = .init(rows: page.rows, hasOlder: page.hasOlder)
            case .older(let row):
                let page = try db.page(thread: thread, boundaryRow: row, newer: false, limit: 60)
                window = .init(rows: page.rows, hasOlder: page.hasOlder)
            case .newer(let row):
                let page = try db.page(thread: thread, boundaryRow: row, newer: true, limit: 60)
                window = .init(rows: page.rows, hasNewer: page.hasOlder)
            case .around(let key):
                guard key.threadID == thread,
                      let row = try db.timelineRow(key, visible: true) else { throw InboxError.invalidPayload }
                let older = try db.page(thread: thread, boundaryRow: row, newer: false, limit: 29)
                let newer = try db.page(thread: thread, boundaryRow: row, newer: true, limit: 30)
                window = .init(rows: older.rows + [row] + newer.rows, hasOlder: older.hasOlder, hasNewer: newer.hasOlder)
            case .refresh(let rows, let includeLatest):
                let found = try db.refreshedTimelineRows(rows, thread: thread)
                window = .init(rows: found)
                if includeLatest {
                    let page = try db.page(thread: thread, boundaryRow: nil, newer: false, limit: 60)
                    window.latest = page.rows
                    window.hasOlder = page.hasOlder
                }
            }
            // One read transaction serves the window, quote originals and
            // receipts. Remember misses as well as hits.
            for row in window.rows + window.latest {
                try Task.checkCancellation()
                window.rowsByKey[row.key] = [row]
                if let target = row.quoteKey {
                    if window.rowsByKey[target] == nil {
                        window.rowsByKey[target] = (try? db.timelineRow(target, visible: false)).map { [$0] } ?? []
                    }
                    if window.services[target] == nil {
                        window.services[target] = (try? db.timelineService(target)) ?? []
                    }
                }
                if row.outgoing, window.services[row.serviceKey] == nil {
                    window.services[row.serviceKey] = (try? db.timelineService(row.serviceKey)) ?? []
                }
            }
            switch request {
            case .latest, .around, .refresh:
                window.readBoundary = try? db.conversationBoundary(thread: thread, account: account)
                window.didReadBoundary = true
            default: break
            }
            return window
        }
    }

    func page(thread: String, before: ChatMessage? = nil, after: ChatMessage? = nil, limit: Int = 60,
              account: String, generation: Int64) throws -> Page {
        try read(account, generation) { db in
            try db.page(thread: thread, boundaryRow: before ?? after, newer: after != nil, limit: limit)
        }
    }

    /// Cold opens stream one thread, outside the write lock. The sparse index
    /// stores only candidate keys. Revalidate each candidate against the inbox.
    func gallery(thread: String, allowChannels: Bool, recalled: Set<MessageKey>,
                 account: String, generation: Int64) throws -> [ConversationMediaEntry] {
        let db = try connect()
        var entries: [ConversationMediaEntry] = []
        var masked = Set<MessageKey>()
        var skipped = 0
        func scan(useIndex: Bool) throws -> Bool {
            try db.transaction(writing: false) {
                try db.checkGeneration(account, generation)
                let indexed = useIndex && ((try? db.galleryComplete(thread)) == true)
                // CROSS JOIN keeps the narrow set on the outside, not timeline_order.
                let source = indexed ? """
                    gallery_items g CROSS JOIN message_timeline t USING(thread,message)
                    CROSS JOIN messages m USING(thread,message) WHERE g.thread=?
                    """ : """
                    message_timeline t JOIN messages m USING(thread,message) WHERE t.thread=?
                    """
                let query = try db.prepare("""
                    SELECT t.message,m.value,t.service FROM \(source) AND t.visible=1 AND t.local=0
                    ORDER BY t.stamp,t.tie,t.part,t.message
                    """)
                try query.bind(thread, 1)
                let decoder = JSONDecoder()
                while try query.step() {
                    try Task.checkCancellation()
                    let id = try query.text(0), bytes = try query.blob(1)
                    do {
                        let row = try decoder.decode(ChatMessage.self, from: bytes)
                        guard row.id == id, row.threadID == thread, row.serviceKey.serverOrLocalID == (try query.text(2))
                        else { skipped += 1; continue }
                        if let entry = ConversationMediaEntry(row: row, thread: thread, recalled: [], allowChannels: true) {
                            // A pending recall affects display, never the persistent projection.
                            if recalled.contains(row.serviceKey) || recalled.contains(row.key) { masked.insert(row.key) }
                            entries.append(entry)
                        }
                    } catch is DecodingError {
                        skipped += 1
                    }
                }
                return !indexed
            }
        }
        let cold: Bool
        do { cold = try scan(useIndex: true) }
        catch is CancellationError { throw CancellationError() }
        catch InboxError.conflictingReplay { throw InboxError.conflictingReplay }
        catch {
            entries.removeAll(); masked.removeAll(); skipped = 0
            cold = try scan(useIndex: false)
        }
        if skipped > 0 {
            Logger(subsystem: "LiteTalk", category: "Gallery").warning("Skipped invalid rows: \(skipped, privacy: .public)")
        }
        if cold {
            do {
                try db.transaction(writing: true) {
                    try db.checkGeneration(account, generation)
                    guard (try? db.galleryComplete(thread)) != true else { return }
                    try db.installGallery(thread, entries: entries)
                }
            } catch is CancellationError { throw CancellationError() }
            catch InboxError.conflictingReplay { throw InboxError.conflictingReplay }
            catch {
                // A derived index is optional, not a prerequisite for reading.
                Logger(subsystem: "LiteTalk", category: "Gallery").warning("Index deferred")
            }
        }
        return entries.filter { !masked.contains($0.key) && (allowChannels || $0.kind != .channels) }
    }

    func serviceRows(_ key: MessageKey, account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { try $0.timelineService(key) }
    }

    func visibleRows(_ keys: [MessageKey], account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.thread=? AND t.message=? AND t.visible=1
                """)
            var rows: [ChatMessage] = []
            for key in keys {
                try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
                if try query.step() { rows.append(try db.indexedRow(query)) }
                try query.reset()
            }
            return rows
        }
    }

    func syncedCount(account: String, generation: Int64) throws -> Int {
        try read(account, generation) { db in
            let query = try db.prepare("SELECT count(*) FROM message_timeline WHERE local=0")
            guard try query.step() else { throw InboxError.invalidSnapshot }
            return Int(query.int(0))
        }
    }

    func visibleRow(_ key: MessageKey, account: String, generation: Int64) throws -> ChatMessage? {
        try read(account, generation) { try $0.timelineRow(key, visible: true) }
    }

    func summaries(account: String, generation: Int64) throws -> Summary {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT threads.thread,m.value,m.message FROM (SELECT DISTINCT thread FROM messages) AS threads
                LEFT JOIN messages m ON m.thread=threads.thread AND m.message=(
                    SELECT message FROM message_timeline WHERE thread=threads.thread AND visible=1
                    ORDER BY stamp DESC,tie DESC,part DESC,message DESC LIMIT 1
                )
                """)
            var summary = Summary(threads: [], latest: [:])
            while try query.step() {
                let thread = try query.text(0)
                summary.threads.insert(thread)
                if !query.isNull(1) {
                    let key = MessageKey(threadID: thread, serverOrLocalID: try query.text(2))
                    summary.latest[thread] = try db.row(query, 1, matching: key)
                }
            }
            return summary
        }
    }

    struct SyncSelection: @unchecked Sendable {
        var rows: [ChatMessage]
        var knownThreads: Set<String>
    }

    func syncSelection(keys: Set<MessageKey>, recalls: Set<MessageKey>, threads: Set<String>,
                       account: String, generation: Int64, payments: [PaymentUpdate] = []) throws -> SyncSelection {
        try read(account, generation) { db in
            let raw = try db.prepare("SELECT value,position FROM messages WHERE thread=? AND message=?")
            let linked = try db.prepare("""
                SELECT m.value,m.position,m.message FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.thread=? AND t.service=?
                UNION ALL
                SELECT m.value,m.position,m.message FROM message_quotes q JOIN messages m USING(thread,message)
                WHERE q.thread=? AND q.target=?
                """)
            var rows: [MessageKey: (ChatMessage, Int64)] = [:]
            for key in keys {
                try Task.checkCancellation()
                try raw.bind(key.threadID, 1); try raw.bind(key.serverOrLocalID, 2)
                if try raw.step() {
                    rows[key] = (try db.row(raw, 0, matching: key), raw.int(1))
                }
                try raw.reset()
            }
            for key in recalls {
                try Task.checkCancellation()
                try linked.bind(key.threadID, 1); try linked.bind(key.serverOrLocalID, 2)
                try linked.bind(key.threadID, 3); try linked.bind(key.serverOrLocalID, 4)
                while try linked.step() {
                    try Task.checkCancellation()
                    let row = try db.row(linked, 0)
                    guard row.threadID == key.threadID, row.id == (try linked.text(2)),
                          row.serviceKey == key || row.quoteKey == key else { throw InboxError.invalidSnapshot }
                    rows[row.key] = (row, linked.int(1))
                }
                try linked.reset()
            }
            if !payments.isEmpty {
                let payment = try db.prepare("""
                    SELECT m.value,m.thread,m.message,t.service,m.position
                    FROM messages m JOIN message_timeline t USING(thread,message)
                    WHERE m.thread=? AND instr(m.value, CAST('"paymentKey"' AS BLOB)) > 0
                    """)
                for (thread, updates) in Dictionary(grouping: payments, by: \.thread) {
                    let keys = Set(updates.map(\.key))
                    try Task.checkCancellation()
                    try payment.bind(thread, 1)
                    while try payment.step() {
                        try Task.checkCancellation()
                        // The observation is persisted independently, even if its
                        // historical card is missing or cannot be decoded yet.
                        guard let row = try db.candidateRow(payment),
                              let key = row.applicationMessage?.paymentKey, keys.contains(key) else { continue }
                        rows[row.key] = (row, payment.int(4))
                    }
                    try payment.reset()
                }
            }
            let existing = try db.prepare("SELECT 1 FROM messages WHERE thread=? LIMIT 1")
            var known = Set<String>()
            for thread in threads {
                try existing.bind(thread, 1)
                if try existing.step() { known.insert(thread) }
                try existing.reset()
            }
            return .init(rows: rows.values.sorted { $0.1 < $1.1 }.map(\.0), knownThreads: known)
        }
    }

    func coveredUnread(_ keys: Set<MessageKey>, thread: String, through stamp: UInt32,
                       account: String, generation: Int64) throws -> Set<MessageKey> {
        try read(account, generation) { db in
            let query = try db.prepare("SELECT 1 FROM message_timeline WHERE thread=? AND message=? AND stamp<=?")
            var covered = Set<MessageKey>()
            for key in keys where key.threadID == thread {
                try query.bind(thread, 1); try query.bind(key.serverOrLocalID, 2); try query.bind(Double(stamp), 3)
                if try query.step() { covered.insert(key) }
                try query.reset()
            }
            return covered
        }
    }

    func changedSummaries(threads: Set<String>, account: String, generation: Int64) throws -> Summary {
        try read(account, generation) { db in
            let existing = try db.prepare("SELECT 1 FROM messages WHERE thread=? LIMIT 1")
            var result = Summary(threads: [], latest: [:])
            for thread in threads {
                try existing.bind(thread, 1)
                let present = try existing.step()
                try existing.reset()
                if !present { continue }
                result.threads.insert(thread)
                if let row = try db.page(thread: thread, boundaryRow: nil, newer: false, limit: 1).rows.first {
                    result.latest[thread] = row
                }
            }
            return result
        }
    }

    /// A derived index can be built in small transactions while chats keep
    /// running. v4 writes maintain the index even before backfill finishes.
    func buildSearchBatch(account: String, limit: Int = 256) throws -> Bool {
        guard (1...512).contains(limit) else { throw InboxError.invalidPayload }
        try Task.checkCancellation()
        let db = try connect()
        if try db.schemaVersion() == 4, try db.searchProgress().ready {
            try db.checkAccount(account)
            return true
        }
        return try db.transaction(writing: true) {
            try db.checkAccount(account)
            switch try db.schemaVersion() {
            case 3:
                try db.exec("""
                    CREATE TABLE message_search_ids(
                        rowid INTEGER PRIMARY KEY, thread TEXT NOT NULL, message TEXT NOT NULL,
                        UNIQUE(thread,message)
                    ) STRICT;
                    CREATE VIRTUAL TABLE message_search_fts USING fts5(tokens, tokenize='ascii', columnsize=0);
                    CREATE TABLE message_search_state(
                        singleton INTEGER PRIMARY KEY CHECK(singleton=1), thread TEXT NOT NULL,
                        message TEXT NOT NULL, ready INTEGER NOT NULL CHECK(ready IN(0,1))
                    ) STRICT;
                    INSERT INTO message_search_state VALUES(1,'','',0);
                    PRAGMA user_version=4;
                    """)
            case 4: break
            default: throw InboxError.invalidSnapshot
            }
            let progress = try db.searchProgress()
            if progress.ready { return true }
            guard let checkpoint = try db.load(account: account, readHistory: false).snapshot else {
                throw InboxError.invalidSnapshot
            }
            let query = try db.prepare("""
                SELECT t.thread,t.message,m.value FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE (t.thread,t.message)>(?,?) AND t.visible=1
                ORDER BY t.thread,t.message LIMIT ?
                """)
            try query.bind(progress.thread, 1); try query.bind(progress.message, 2)
            try query.bind(Int64(limit), 3)
            let writer = try MessageSearchWriter(db: db)
            var thread = progress.thread, message = progress.message
            var count = 0
            while try query.step() {
                try Task.checkCancellation()
                thread = try query.text(0); message = try query.text(1)
                let row = try db.row(query, 2)
                guard row.threadID == thread, row.id == message else { throw InboxError.invalidSnapshot }
                try writer.set(row, include: checkpoint.recalled?.contains(row.serviceKey) != true)
                count += 1
            }
            let ready = count < limit
            let checkpointUpdate = try db.prepare("UPDATE message_search_state SET thread=?,message=?,ready=? WHERE singleton=1")
            try checkpointUpdate.bind(thread, 1); try checkpointUpdate.bind(message, 2)
            try checkpointUpdate.bind(Int64(ready ? 1 : 0), 3)
            try checkpointUpdate.finish()
            try Task.checkCancellation()
            return ready
        }
    }

    func scanSearchMatches(_ term: String, account: String, generation: Int64,
                           includes: (String) throws -> Bool, visit: (ChatMessage) throws -> Void) throws {
        guard let phrase = MessageSearchTokens.phrase(term) else { return }
        try read(account, generation) { db in
            guard try db.schemaVersion() == 4, try db.searchProgress().ready else { throw InboxError.invalidSnapshot }
            let query = try db.prepare("""
                SELECT ids.thread,m.value FROM message_search_fts f
                CROSS JOIN message_search_ids ids ON ids.rowid=f.rowid
                CROSS JOIN message_timeline t ON t.thread=ids.thread AND t.message=ids.message
                CROSS JOIN messages m ON m.thread=ids.thread AND m.message=ids.message
                WHERE message_search_fts MATCH ? AND t.visible=1
                """)
            try query.bind(phrase, 1)
            while try query.step() {
                try Task.checkCancellation()
                let thread = try query.text(0)
                if try includes(thread) { try visit(db.row(query, 1)) }
            }
        }
    }

    /// Stream visible rows in presentation order; do not materialize a
    /// second copy of the account or decode rows outside the requested scope.
    func scanVisible(account: String, generation: Int64,
                     includes: (String) throws -> Bool, visit: (ChatMessage) throws -> Void) throws {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT t.thread,m.value FROM message_timeline t
                JOIN messages m USING(thread,message) WHERE visible=1
                ORDER BY t.stamp DESC,t.tie DESC,t.part DESC,t.message DESC,t.thread ASC
                """)
            while try query.step() {
                try Task.checkCancellation()
                let thread = try query.text(0)
                if try includes(thread) { try visit(db.row(query, 1)) }
            }
        }
    }

    func privateFilesForDestruction(thread: String, account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value,m.thread,m.message,t.service
                FROM messages m LEFT JOIN message_timeline t USING(thread,message)
                WHERE m.thread=? AND json_extract(CAST(m.value AS TEXT),'$.attachedFile.name') GLOB '*.xmepriv'
                """)
            try query.bind(thread, 1)
            var rows: [ChatMessage] = []
            while try query.step() {
                // Never trust a copied payload to select a different message for deletion.
                // LEFT JOIN keeps an unindexed file visible to this strict check.
                let row = try db.indexedRow(query)
                if let name = row.attachedFile?.name, PrivateMessageCodec.id(for: name) != nil { rows.append(row) }
            }
            return rows
        }
    }

    // The outbox contains only cache-name hashes, never messages, raw IDs or paths.
    // A generation identifies one committed delete; an old receipt cannot clear a later one.
    struct MediaCleanup: Sendable {
        let generation: Int64
        let names: Set<String>
        fileprivate let scope: Data
        fileprivate let seal: Data

        fileprivate static func seal(_ account: String, _ generation: Int64, _ scope: Data, _ payload: Data) -> Data {
            var digest = SHA256()
            digest.update(data: Data(account.utf8))
            withUnsafeBytes(of: generation.bigEndian) { digest.update(bufferPointer: $0) }
            digest.update(data: scope)
            digest.update(data: payload)
            return Data(digest.finalize())
        }

        // A separate commitment to the original receipt, not a second list of files.
        fileprivate static func ownerProof(_ account: String, _ generation: Int64, _ scope: Data, _ seal: Data) -> Data {
            Self.seal(account, generation, scope, Data("media-cleanup-owner-v1\0".utf8) + seal)
        }

        fileprivate static func ownerMatches(_ account: String, _ generation: Int64, _ scope: Data,
                                             _ seal: Data, _ proof: Data) -> Bool {
            generation > 0 && scope.count == 32 && seal.count == 32 &&
                ownerProof(account, generation, scope, seal) == proof
        }

        fileprivate static func names(in payload: Data) -> Set<String>? {
            guard let names = try? JSONDecoder().decode(Set<String>.self, from: payload),
                  !names.isEmpty, names.allSatisfy(AttachedFile.validDigest) else { return nil }
            return names
        }
    }

    private func enqueueCleanup(_ db: Database, account: String, thread: String,
                                generation: Int64, keys: Set<MessageKey>) throws {
        guard !keys.isEmpty else { return }
        guard keys.allSatisfy({ $0.threadID.utf8.elementsEqual(thread.utf8) && !$0.serverOrLocalID.isEmpty })
        else { throw InboxError.invalidSnapshot }
        try db.exec("""
            CREATE TABLE IF NOT EXISTS media_cleanup(
                generation INTEGER PRIMARY KEY, scope BLOB NOT NULL, payload BLOB NOT NULL, seal BLOB NOT NULL
            ) STRICT
            """)
        let scope = Data(SHA256.hash(data: Data(thread.utf8)))
        let payload = try JSONEncoder().encode(keys.map(AccountMediaCache.Slot.messageHash))
        let seal = MediaCleanup.seal(account, generation, scope, payload)
        let insert = try db.prepare("INSERT INTO media_cleanup(generation,scope,payload,seal) VALUES(?,?,?,?)")
        try insert.bind(generation, 1); try insert.bind(scope, 2); try insert.bind(payload, 3)
        try insert.bind(seal, 4); try insert.finish()
        try recordCleanupOwner(db, account: account, generation: generation, scope: scope, seal: seal)
    }

    private func ensureCleanupOwners(_ db: Database) throws {
        try db.exec("""
            CREATE TABLE IF NOT EXISTS media_cleanup_owners(
                generation INTEGER PRIMARY KEY, scope BLOB NOT NULL, seal BLOB NOT NULL, proof BLOB NOT NULL
            ) STRICT
            """)
    }

    private func recordCleanupOwner(_ db: Database, account: String, generation: Int64, scope: Data, seal: Data) throws {
        try ensureCleanupOwners(db)
        let owner = try db.prepare("INSERT INTO media_cleanup_owners(generation,scope,seal,proof) VALUES(?,?,?,?)")
        try owner.bind(generation, 1); try owner.bind(scope, 2); try owner.bind(seal, 3)
        try owner.bind(MediaCleanup.ownerProof(account, generation, scope, seal), 4)
        try owner.finish()
    }

    private func hasCleanupOwners(_ db: Database) throws -> Bool {
        try db.prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='media_cleanup_owners'").step()
    }

    // Only a fully restored original receipt may re-enter the queue. The
    // independent owner can identify a damaged job, never supply a missing
    // field for deletion. The caller's transaction covers both moves.
    private func retryRestoredCleanup(_ db: Database, account: String, thread: String?) throws {
        guard try db.prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='media_cleanup_quarantine'").step()
        else { return }
        let candidates = try db.prepare("""
            SELECT q.rowid,q.generation,q.scope,q.payload,q.seal,o.proof
            FROM media_cleanup_quarantine q LEFT JOIN media_cleanup_owners o ON o.generation=q.generation
            WHERE q.generation BETWEEN 1 AND (SELECT generation FROM inbox_state WHERE singleton=1)
              AND ((o.scope=q.scope AND o.seal=q.seal) OR (o.generation IS NULL AND q.reason<>'owner'))
              AND NOT EXISTS(SELECT 1 FROM media_cleanup m WHERE m.generation=q.generation)
              AND NOT EXISTS(SELECT 1 FROM media_cleanup_quarantine other
                             WHERE other.generation=q.generation AND other.rowid<>q.rowid)
              \(thread == nil ? "" : "AND q.scope=?")
            """)
        if let thread { try candidates.bind(Data(SHA256.hash(data: Data(thread.utf8))), 1) }
        var restored: [(row: Int64, generation: Int64, scope: Data, seal: Data, legacy: Bool)] = []
        while try candidates.step() {
            try Task.checkCancellation()
            let generation = candidates.int(1), scope = try candidates.blob(2), seal = try candidates.blob(4)
            let legacy = candidates.isNull(5)
            if !legacy {
                guard try MediaCleanup.ownerMatches(account, generation, scope, seal, candidates.blob(5)) else { continue }
            }
            let payload = try candidates.blob(3)
            guard scope.count == 32, MediaCleanup.seal(account, generation, scope, payload) == seal,
                  MediaCleanup.names(in: payload) != nil else { continue }
            restored.append((candidates.int(0), generation, scope, seal, legacy))
        }
        guard !restored.isEmpty else { return }
        let retry = try db.prepare("""
            INSERT INTO media_cleanup(generation,scope,payload,seal)
            SELECT generation,scope,payload,seal FROM media_cleanup_quarantine WHERE rowid=?
            """)
        let remove = try db.prepare("DELETE FROM media_cleanup_quarantine WHERE rowid=?")
        for item in restored {
            try Task.checkCancellation()
            // A pre-owner receipt may be restored in a single step. Backfill
            // only after full validation, atomically with requeue and removal.
            if item.legacy {
                try recordCleanupOwner(db, account: account, generation: item.generation, scope: item.scope, seal: item.seal)
            }
            try retry.bind(item.row, 1); try retry.finish()
            try remove.bind(item.row, 1); try remove.finish()
        }
    }

    func nextCleanup(account: String, thread: String? = nil, after: Int64 = 0) throws -> MediaCleanup? {
        let db = try connect()
        return try db.transaction(writing: false) {
            try db.checkAccount(account)
            guard try db.prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='media_cleanup'").step()
            else { return nil }
            let filter = thread == nil ? "" : " AND scope=?"
            let boundary = after == 0 ? "1" : "generation>?1"
            if try !hasCleanupOwners(db) { try ensureCleanupOwners(db) }
            if after == 0 { try retryRestoredCleanup(db, account: account, thread: thread) }
            let owners = try db.prepare("SELECT scope,seal,proof FROM media_cleanup_owners WHERE generation=?")
            let read = try db.prepare("""
                SELECT generation,scope,payload,seal,(SELECT generation FROM inbox_state WHERE singleton=1)
                FROM media_cleanup WHERE \(boundary)\(filter) ORDER BY generation LIMIT 1
                """)
            while true {
                try Task.checkCancellation()
                if after != 0 { try read.bind(after, 1) }
                if let thread { try read.bind(Data(SHA256.hash(data: Data(thread.utf8))), after == 0 ? 1 : 2) }
                guard try read.step() else { return nil }
                let generation = read.int(0), scope = try read.blob(1), payload = try read.blob(2), seal = try read.blob(3)
                try owners.bind(generation, 1)
                let hasOwner = try owners.step()
                let ownerConflict = try hasOwner && (owners.blob(0) != scope || owners.blob(1) != seal ||
                    !MediaCleanup.ownerMatches(account, generation, scope, seal, owners.blob(2)))
                try owners.reset()
                let reason: String
                if generation <= 0 || generation > read.int(4) {
                    reason = "generation"
                } else if scope.count != 32 || MediaCleanup.seal(account, generation, scope, payload) != seal {
                    reason = "seal"
                } else if ownerConflict {
                    reason = "owner"
                } else if let names = MediaCleanup.names(in: payload) {
                    if !hasOwner {
                        try recordCleanupOwner(db, account: account, generation: generation, scope: scope, seal: seal)
                    }
                    return MediaCleanup(generation: generation, names: names, scope: scope, seal: seal)
                } else {
                    reason = "payload"
                }
                // Never derive a deletion from damaged bytes. Move the exact record
                // atomically and continue. SQLite and cancellation errors still propagate.
                try read.reset()
                try db.exec("""
                    CREATE TABLE IF NOT EXISTS media_cleanup_quarantine(
                        generation INTEGER NOT NULL, scope BLOB NOT NULL, payload BLOB NOT NULL,
                        seal BLOB NOT NULL, reason TEXT NOT NULL
                    ) STRICT
                    """)
                let isolate = try db.prepare("""
                    INSERT INTO media_cleanup_quarantine(generation,scope,payload,seal,reason)
                    SELECT generation,scope,payload,seal,? FROM media_cleanup WHERE generation=? RETURNING generation
                    """)
                try isolate.bind(reason, 1); try isolate.bind(generation, 2)
                guard try isolate.step() else { throw InboxError.invalidSnapshot }
                try isolate.finish()
                let remove = try db.prepare("DELETE FROM media_cleanup WHERE generation=? RETURNING generation")
                try remove.bind(generation, 1)
                guard try remove.step() else { throw InboxError.invalidSnapshot }
                try remove.finish()
                Logger(subsystem: "LiteTalk", category: "Media").warning("Isolated invalid cleanup receipt: \(reason, privacy: .public)")
            }
        }
    }

    // Old releases committed these markers separately from the cache receipt.
    // They can limit an incomplete-cleanup warning to a known thread, but are
    // never sufficient to reconstruct a seal, publish an owner or remove files.
    private func legacyDeletionScopes(_ db: Database, account: String) throws -> Set<Data> {
        struct Markers: Decodable {
            struct Fence: Decodable { let through: TimeInterval }
            let account: String
            let deletedConversations: Set<String>?
            let privateEraseFences: [String: Fence]?
        }
        let row = try db.prepare("SELECT value FROM inbox_state WHERE singleton=1 AND account=?")
        try row.bind(account, 1)
        guard try row.step() else { throw InboxError.invalidSnapshot }
        let markers = try JSONDecoder().decode(Markers.self, from: row.blob(0))
        guard markers.account == account else { throw InboxError.invalidSnapshot }
        var threads = markers.deletedConversations ?? []
        if let fences = markers.privateEraseFences { threads.formUnion(fences.keys) }
        var scopes = Set<Data>()
        for id in threads where !id.isEmpty {
            try Task.checkCancellation()
            scopes.insert(Data(SHA256.hash(data: Data(id.utf8))))
        }
        return scopes
    }

    // The independent owner survives quarantine. A damaged A receipt that now
    // says B must keep A incomplete without blocking B. Older databases may
    // have only the original receipt, so retain their conservative checks.
    func cleanupNeedsReview(account: String, thread: String) throws -> Bool {
        let db = try connect()
        return try db.transaction(writing: false) {
            try db.checkAccount(account)
            let expected = Data(SHA256.hash(data: Data(thread.utf8)))
            var attributed = Set<Int64>()
            var oldScopes: Set<Data>?
            var unresolved = false
            if try hasCleanupOwners(db) {
                let owners = try db.prepare("SELECT generation,scope,seal,proof FROM media_cleanup_owners")
                while try owners.step() {
                    try Task.checkCancellation()
                    let generation = owners.int(0), scope = try owners.blob(1)
                    guard try MediaCleanup.ownerMatches(account, generation, scope, owners.blob(2), owners.blob(3))
                    else { continue }
                    if scope == expected { return true }
                    attributed.insert(generation)
                }
            }
            for table in ["media_cleanup", "media_cleanup_quarantine"] {
                let exists = try db.prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name=?")
                try exists.bind(table, 1)
                guard try exists.step() else { continue }
                let query = try db.prepare("""
                    SELECT generation,scope,payload,seal,(SELECT generation FROM inbox_state WHERE singleton=1)
                    FROM \(table)
                    """)
                while try query.step() {
                    try Task.checkCancellation()
                    let generation = query.int(0)
                    if attributed.contains(generation) { continue }
                    let scope = try query.blob(1)
                    if scope == expected { return true }
                    guard generation > 0, generation <= query.int(4) else { unresolved = true; continue }
                    let payload = try query.blob(2), seal = try query.blob(3)
                    if scope.count == 32, MediaCleanup.seal(account, generation, scope, payload) == seal { continue }
                    // An old receipt can still prove its original owner if only
                    // its scope was lost. Never infer ownership from damaged fields.
                    if MediaCleanup.seal(account, generation, expected, payload) == seal,
                       MediaCleanup.names(in: payload) != nil {
                        try recordCleanupOwner(db, account: account, generation: generation, scope: expected, seal: seal)
                        return true
                    }
                    if scope.count == 32 {
                        if oldScopes == nil { oldScopes = try legacyDeletionScopes(db, account: account) }
                        if oldScopes?.contains(scope) == true { continue }
                    }
                    // An unidentifiable record cannot certify completion.
                    unresolved = true
                }
            }
            return unresolved
        }
    }

    // Deletion and legacy replay must agree on the raw message and both of its keys.
    private func forEachVerifiedMediaKey(_ db: Database, thread: String, _ visit: (MessageKey) -> Void) throws {
        // An inner join would silently skip an unindexed message. Also reject
        // orphan timeline entries rather than returning an incomplete key set.
        let query = try db.prepare("""
            SELECT m.value,m.thread,m.message,t.service FROM messages m
            LEFT JOIN message_timeline t USING(thread,message) WHERE m.thread=?
            """)
        try query.bind(thread, 1)
        let decoder = JSONDecoder()
        var count: Int64 = 0
        while try query.step() {
            try Task.checkCancellation()
            guard !query.isNull(3) else { throw InboxError.invalidSnapshot }
            let row = try db.indexedRow(query, decoder: decoder)
            guard row.threadID.utf8.elementsEqual(thread.utf8), !row.id.isEmpty,
                  !row.serviceKey.serverOrLocalID.isEmpty,
                  try row.id.utf8.elementsEqual(query.text(2).utf8),
                  try row.serviceKey.serverOrLocalID.utf8.elementsEqual(query.text(3).utf8)
            else { throw InboxError.invalidSnapshot }
            visit(row.key)
            if row.key != row.serviceKey { visit(row.serviceKey) }
            count += 1
        }
        let indexed = try db.prepare("SELECT count(*) FROM message_timeline WHERE thread=?")
        try indexed.bind(thread, 1)
        guard try indexed.step(), indexed.int(0) == count else { throw InboxError.invalidSnapshot }
        try indexed.reset()
        try Task.checkCancellation()
    }

    // A pre-versioning copy has no reliable publication date. Serialize this
    // rare fallback with redelivery and protect both local and service aliases.
    func withLegacyCleanup(_ job: MediaCleanup, account: String, thread: String?,
                           remove: (Set<String>) throws -> Void) throws {
        if let thread, Data(SHA256.hash(data: Data(thread.utf8))) != job.scope {
            throw InboxError.invalidSnapshot
        }
        let db = try connect()
        try db.transaction(writing: true) {
            try db.checkAccount(account)
            let receipt = try db.prepare("""
                SELECT generation FROM inbox_state WHERE singleton=1 AND EXISTS
                    (SELECT 1 FROM media_cleanup WHERE generation=? AND seal=?)
                """)
            try receipt.bind(job.generation, 1); try receipt.bind(job.seal, 2)
            guard try receipt.step(), receipt.int(0) >= job.generation else { throw InboxError.conflictingReplay }
            var removable = job.names
            var target = thread
            if target == nil {
                let threads = try db.prepare("""
                    SELECT DISTINCT thread FROM messages UNION ALL SELECT DISTINCT thread FROM message_timeline
                    """)
                while try threads.step() {
                    try Task.checkCancellation()
                    let id = try threads.text(0)
                    if Data(SHA256.hash(data: Data(id.utf8))) == job.scope {
                        target = id
                        break
                    }
                }
            }
            if let target {
                try forEachVerifiedMediaKey(db, thread: target) { key in
                    removable.remove(AccountMediaCache.Slot.messageHash(key))
                }
            }
            try remove(removable)
        }
    }

    func completeCleanup(_ job: MediaCleanup, account: String) throws {
        let db = try connect()
        try db.exec("PRAGMA secure_delete=ON")
        try db.transaction(writing: true) {
            try db.checkAccount(account)
            let done = try db.prepare("DELETE FROM media_cleanup WHERE generation=? AND seal=? AND scope=? RETURNING generation")
            try done.bind(job.generation, 1); try done.bind(job.seal, 2); try done.bind(job.scope, 3)
            guard try done.step() else { throw InboxError.conflictingReplay }
            try done.finish()
            if try hasCleanupOwners(db) {
                let owner = try db.prepare("DELETE FROM media_cleanup_owners WHERE generation=? AND proof=?")
                try owner.bind(job.generation, 1)
                try owner.bind(MediaCleanup.ownerProof(account, job.generation, job.scope, job.seal), 2)
                try owner.finish()
            }
        }
    }

    func destroyPrivateFiles(_ state: InboxSnapshot, thread: String, keys: Set<MessageKey>,
                             ids: Set<UUID>, generation: Int64) throws -> Commit {
        guard generation > 0, generation < Int64.max, try wasMigrated(),
              keys.allSatisfy({ $0.threadID == thread }) else { throw InboxError.invalidSnapshot }
        let db = try connect()
        try db.exec("PRAGMA secure_delete=ON")
        let gallery = GalleryDelta()
        let committed = try db.transaction(writing: true) {
            try db.checkGeneration(state.account, generation)
            try db.detachLegacyGallery()
            let version = try db.schemaVersion()
            guard (3...4).contains(version) else { throw InboxError.invalidSnapshot }
            let messages = try db.prepare("DELETE FROM messages WHERE thread=? AND message=?")
            let timeline = try db.prepare("DELETE FROM message_timeline WHERE thread=? AND message=?")
            let quote = try db.prepare("DELETE FROM message_quotes WHERE thread=? AND message=?")
            let work = try db.hasMediaArrivals() ?
                db.prepare("DELETE FROM received_media_work WHERE thread=? AND message=?") : nil
            let search = version == 4 ? try MessageSearchWriter(db: db) : nil
            // A local attachment may name a service counterpart. Never let a
            // stale or corrupt alias select an ordinary message for deletion.
            let check = try db.prepare("""
                SELECT m.value,m.thread,m.message,t.service FROM messages m
                LEFT JOIN message_timeline t USING(thread,message) WHERE m.thread=? AND m.message=?
                """)
            var verified = Set<MessageKey>(), foundIDs = Set<UUID>()
            for key in keys {
                try Task.checkCancellation()
                try check.bind(thread, 1); try check.bind(key.serverOrLocalID, 2)
                if try check.step() {
                    let row = try db.indexedRow(check)
                    if let name = row.attachedFile?.name, let id = PrivateMessageCodec.id(for: name) {
                        verified.insert(row.key)
                        verified.insert(row.serviceKey)
                        foundIDs.insert(id)
                    } else if row != row.redacted() {
                        throw InboxError.invalidSnapshot
                    }
                }
                try check.reset()
            }
            guard verified == keys, foundIDs == ids else { throw InboxError.conflictingReplay }
            try enqueueCleanup(db, account: state.account, thread: thread, generation: generation + 1, keys: keys)
            for key in keys {
                for delete in [messages, timeline, quote, work].compactMap({ $0 }) {
                    try delete.bind(thread, 1)
                    try delete.bind(key.serverOrLocalID, 2)
                    try delete.finish()
                }
                try search?.remove(key)
            }
            let commit = try db.writeState(state, generation: generation + 1, gallery: gallery)
            return commit
        }
        MediaPublication.shared.observe(account: state.account, generation: committed.generation)
        db.advanceGallery(account: state.account, commit: committed, changes: gallery)
        return committed
    }

    /// Return cache keys only after the same transaction has validated and deleted the rows.
    func deleteConversation(_ state: InboxSnapshot, thread: String, generation: Int64) throws
        -> (commit: Commit, keys: Set<MessageKey>) {
        guard generation > 0, generation < Int64.max, try wasMigrated(),
              !thread.isEmpty, !thread.utf8.contains(0) else { throw InboxError.invalidSnapshot }
        let db = try connect()
        try db.exec("PRAGMA secure_delete=ON")
        let gallery = GalleryDelta(deletedThread: thread)
        let committed = try db.transaction(writing: true) {
            try db.checkGeneration(state.account, generation)
            let version = try db.schemaVersion()
            guard (3...4).contains(version) else { throw InboxError.invalidSnapshot }
            var keys: Set<MessageKey> = []
            try forEachVerifiedMediaKey(db, thread: thread) { keys.insert($0) }
            try enqueueCleanup(db, account: state.account, thread: thread, generation: generation + 1, keys: keys)
            try db.detachLegacyGallery()
            if version == 4 {
                let search = try MessageSearchWriter(db: db)
                try search.removeThread(thread, in: db)
            }
            for sql in [
                "DELETE FROM messages WHERE thread=?",
                "DELETE FROM message_timeline WHERE thread=?",
                "DELETE FROM message_quotes WHERE thread=?",
            ] {
                let stmt = try db.prepare(sql)
                try stmt.bind(thread, 1)
                try stmt.finish()
            }
            if try db.hasMediaArrivals() {
                let work = try db.prepare("DELETE FROM received_media_work WHERE thread=?")
                try work.bind(thread, 1)
                try work.finish()
            }
            let checkLocal = try db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_records'")
            if try checkLocal.step() {
                let reading = try db.prepare("DELETE FROM local_records WHERE collection='reading' AND id=?")
                try reading.bind(thread, 1)
                try reading.finish()
            }
            let commit = try db.writeState(state, generation: generation + 1, gallery: gallery)
            return (commit: commit, keys: keys)
        }
        MediaPublication.shared.observe(account: state.account, generation: committed.commit.generation)
        db.advanceGallery(account: state.account, commit: committed.commit, changes: gallery)
        return committed
    }

    func privateFileRows(thread: String, account: String, generation: Int64, offset: Int,
                         recalled: Set<String>) throws -> [ChatMessage] {
        guard (0...100_000).contains(offset) else { throw InboxError.overLimit }
        let recallIDs = String(decoding: try JSONEncoder().encode(recalled.sorted()), as: UTF8.self)
        return try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.thread=? AND t.visible=1 AND t.local=0
                    AND t.service NOT IN (SELECT value FROM json_each(?))
                    AND instr(m.value, CAST('.xmepriv' AS BLOB)) > 0
                ORDER BY t.stamp DESC,t.tie DESC,t.part DESC,t.message DESC
                """)
            try query.bind(thread, 1); try query.bind(recallIDs, 2)
            // Offsets count usable rows, not corrupt candidates or false positives.
            var skip = offset
            var result: [ChatMessage] = []
            while try result.count < 60 && query.step() {
                try Task.checkCancellation()
                guard let row = try db.candidateRow(query), !row.isLocal,
                      let name = row.attachedFile?.name, PrivateMessageCodec.id(for: name) != nil else { continue }
                if skip > 0 { skip -= 1; continue }
                result.append(row)
            }
            return result
        }
    }

    /// Resolve only local metadata for already recalled service IDs. Include
    /// sent rows whose synchronized counterpart was redacted on first arrival.
    func privateFileRecalls(thread: String, account: String, generation: Int64,
                            recalled: Set<String>) throws -> [PrivateMessageCodec.AttachmentIdentity: Date] {
        guard !recalled.isEmpty else { return [:] }
        let recallIDs = String(decoding: try JSONEncoder().encode(recalled.sorted()), as: UTF8.self)
        return try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value,t.thread,t.message,t.service,t.stamp
                FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.thread=? AND t.service IN (SELECT value FROM json_each(?))
                    AND instr(m.value, CAST('.xmepriv' AS BLOB)) > 0
                """)
            try query.bind(thread, 1); try query.bind(recallIDs, 2)
            var result: [PrivateMessageCodec.AttachmentIdentity: Date] = [:]
            while try query.step() {
                try Task.checkCancellation()
                guard let row = try db.candidateRow(query), let attachment = row.attachedFile,
                      let file = PrivateMessageCodec.AttachmentIdentity(filename: attachment.name,
                        outgoing: row.outgoing, bytes: attachment.byteCount.flatMap { Int(exactly: $0) })
                else { continue }
                let date = Date(timeIntervalSince1970: query.double(4))
                result[file] = min(result[file] ?? date, date)
            }
            return result
        }
    }

    func selectedRows(_ keys: Set<MessageKey>, account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { db in
            let query = try db.prepare("SELECT value FROM messages WHERE thread=? AND message=?")
            var rows: [ChatMessage] = []
            for key in keys {
                try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
                if try query.step() { rows.append(try db.row(query, 0, matching: key)) }
                try query.reset()
            }
            return rows
        }
    }

    func hasPending(_ flag: Int64, account: String, generation: Int64) throws -> Bool {
        try read(account, generation) { db in
            let query = try db.prepare("SELECT 1 FROM message_timeline WHERE pending<>0 AND (pending & ?)<>0 LIMIT 1")
            try query.bind(flag, 1)
            return try query.step()
        }
    }

    /// Read-only, on demand. Project only payment candidates on the database
    /// worker instead of materializing the account's entire deferred history.
    func pendingTransfers(account: String, generation: Int64, now: Date,
                          observations: [String: PaymentUpdate], recalled: Set<MessageKey>,
                          deleted: Set<String>) throws -> [PendingTransfer] {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.local=0 AND t.visible=1
                  AND instr(m.value, CAST('"paymentKey"' AS BLOB)) > 0
                """)
            return try PendingTransfer.collect(account: account, now: now, observations: observations,
                                               recalled: recalled, deleted: deleted) { accept in
                while try query.step() {
                    try Task.checkCancellation()
                    if let row = try db.candidateRow(query) { accept(row) }
                }
            }
        }
    }

    func pending(_ flag: Int64, account: String, generation: Int64) throws -> [ChatMessage] {
        try read(account, generation) { db in
            let query = try db.prepare("""
                SELECT m.value FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE pending<>0 AND (pending & ?)<>0 ORDER BY m.position
                """)
            try query.bind(flag, 1)
            var rows: [ChatMessage] = []
            while try query.step() { rows.append(try db.row(query, 0)) }
            return rows
        }
    }

    private func read<T>(_ account: String, _ generation: Int64, _ body: (Database) throws -> T) throws -> T {
        let db = try connect()
        return try db.transaction(writing: false) {
            try db.checkGeneration(account, generation)
            return try body(db)
        }
    }

    func roster(_ room: String, version: UInt32, account: String, generation: Int64) throws -> GroupRoster {
        try read(account, generation) { db in
            let statement = try db.prepare("SELECT value FROM directory_rosters WHERE room=? AND version=?")
            try statement.bind(room, 1)
            try statement.bind(Int64(version), 2)
            guard try statement.step() else { throw InboxError.invalidSnapshot }
            let roster = try JSONDecoder().decode(GroupRoster.self, from: statement.blob(0))
            guard roster.room == room, roster.version == version, roster.validForStorage
            else { throw InboxError.invalidSnapshot }
            return roster
        }
    }

    func rooms(containing peer: String, account: String, generation: Int64) throws -> Set<String> {
        try read(account, generation) { db in
            let query = try db.prepare("SELECT room FROM directory_members WHERE peer=?")
            try query.bind(peer, 1)
            var rooms = Set<String>()
            while try query.step() { rooms.insert(try query.text(0)) }
            return rooms
        }
    }

    /// Look up only this batch, never hydrate the entire receipt journal.
    func recordedReadControls(_ ids: Set<String>, account: String, generation: Int64) throws -> Set<String> {
        try recordedReceipts(ids, contacts: false, account: account, generation: generation)
    }

    func recordedContactReceipts(_ ids: [String], account: String, generation: Int64) throws -> Set<String> {
        try recordedReceipts(Set(ids), contacts: true, account: account, generation: generation)
    }

    private func recordedReceipts(_ ids: Set<String>, contacts: Bool, account: String,
                                  generation: Int64) throws -> Set<String> {
        try read(account, generation) { db in
            let table = contacts ? "contact_receipts" : "inbox_read_receipts"
            let exists = try db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")
            try exists.bind(table, 1)
            guard try exists.step() else { return [] }
            let lookup = try db.prepare("SELECT 1 FROM \(table) WHERE digest=?")
            var found = Set<String>()
            for id in ids {
                try Task.checkCancellation()
                guard AttachedFile.validDigest(id) else { throw InboxError.invalidPayload }
                try lookup.bind(id, 1)
                if try lookup.step() { found.insert(id) }
                try lookup.reset()
            }
            return found
        }
    }

    // One durable, account-local handoff. The first transaction records the
    // whole projected response, including opaque commands, without publishing
    // a cursor. The generation-fenced commit below consumes it exactly once.
    @discardableResult
    func stageContacts(_ page: ContactChangePage, batch: String, prior: Data,
                       account: String, generation: Int64) throws -> Set<String> {
        guard page.valid(own: account), page.receipts(prior: prior)?.batch == batch
        else { throw InboxError.invalidPayload }
        let encoder = JSONEncoder()
        encoder.outputFormatting = .sortedKeys
        let bytes = try encoder.encode(page)
        guard bytes.count <= ContactChangePage.maximumBytes * 2 else { throw InboxError.overLimit }
        let digest = DirectoryReceipt.hash(bytes)
        let db = try connect()
        return try db.transaction(writing: true) {
            try db.checkGeneration(account, generation)
            try db.exec("""
                CREATE TABLE IF NOT EXISTS contact_inflight(
                    part INTEGER PRIMARY KEY, total INTEGER NOT NULL, batch TEXT NOT NULL,
                    prior TEXT NOT NULL, digest TEXT NOT NULL, body BLOB NOT NULL
                ) STRICT;
                """)
            try db.ensureContactFences()
            if let held = try db.stagedContactBytes(prior: prior) {
                guard held.batch == batch, held.bytes == bytes else { throw InboxError.conflictingReplay }
                let query = try db.prepare("SELECT peer FROM contact_inflight_fences WHERE batch=?")
                try query.bind(batch, 1)
                var superseded = Set<String>()
                while try query.step() {
                    try Task.checkCancellation()
                    superseded.insert(try query.text(0))
                }
                return superseded
            }
            try db.exec("DELETE FROM contact_inflight_fences")
            let size = ContactChangePage.archiveChunkBytes
            let parts = (bytes.count + size - 1) / size
            let put = try db.prepare("INSERT INTO contact_inflight VALUES(?,?,?,?,?,?)")
            let priorID = DirectoryReceipt.cursor(prior)
            for index in 0..<parts {
                try Task.checkCancellation()
                let start = index * size
                try put.bind(Int64(index), 1); try put.bind(Int64(parts), 2)
                try put.bind(batch, 3); try put.bind(priorID, 4); try put.bind(digest, 5)
                try put.bind(bytes.subdata(in: start..<min(start + size, bytes.count)), 6)
                try put.finish()
            }
            return []
        }
    }

    func stagedContacts(prior: Data, account: String, generation: Int64) throws -> ContactChangePage? {
        try read(account, generation) { db in
            let exists = try db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='contact_inflight'")
            guard try exists.step(), let held = try db.stagedContactBytes(prior: prior) else { return nil }
            let page = try JSONDecoder().decode(ContactChangePage.self, from: held.bytes)
            guard page.valid(own: account), page.receipts(prior: prior)?.batch == held.batch
            else { throw InboxError.invalidSnapshot }
            return page
        }
    }

    /// A narrow sync only owns the message keys it validated. No omitted
    /// history row can be treated as a deletion.
    func saveChanges(_ state: InboxSnapshot, rows: [ChatMessage], generation: Int64,
                     replacements: [MessageKey: MessageKey] = [:],
                     newlyRecalled: Set<MessageKey> = [], mediaArrivals: [MessageKey] = [],
                     cancellable: Bool = false) throws -> Commit {
        guard generation > 0, generation < Int64.max, try wasMigrated() else { throw InboxError.invalidSnapshot }
        let db = try connect()
        if cancellable { try Task.checkCancellation() }
        var gallery = GalleryDelta()
        let committed = try db.transaction(writing: true) {
            try db.checkGeneration(state.account, generation)
            try db.detachLegacyGallery()
            let version = try db.schemaVersion()
            guard (3...4).contains(version) else { throw InboxError.invalidSnapshot }
            let positions = try db.retireNotices(replacements, search: version == 4)
            let changed = try db.upsertChanges(rows, positions: positions)
            try db.updateTimeline(changed.union(newlyRecalled), recalled: state.recalled ?? [], updateSearch: version == 4, gallery: &gallery)
            var commit = try db.writeState(state, generation: generation + 1, gallery: gallery)
            commit.changedTimelineKeys = changed.union(newlyRecalled).union(replacements.keys).union(rows.map(\.key))
            try db.recordMediaArrivals(mediaArrivals, retiring: newlyRecalled)
            if cancellable { try Task.checkCancellation() }
            return commit
        }
        db.advanceGallery(account: state.account, commit: committed, changes: gallery)
        return committed
    }

    func save(_ snapshot: InboxSnapshot, replacing previous: InboxSnapshot, generation: Int64,
              momentLedger: Data? = nil, mediaArrivals: [MessageKey] = [], cancellable: Bool = false) throws -> Commit {
        guard snapshot.account == previous.account, generation > 0, generation < Int64.max else {
            throw InboxError.invalidSnapshot
        }
        guard try wasMigrated() else { throw InboxError.invalidSnapshot }
        let db = try connect()
        if cancellable { try Task.checkCancellation() }
        var gallery = GalleryDelta()
        let committed = try db.transaction(writing: true) {
            let version = try db.schemaVersion()
            guard (1...4).contains(version) else { throw InboxError.invalidSnapshot }
            try db.checkGeneration(snapshot.account, generation)
            try db.detachLegacyGallery()
            let newlyRecalled = (snapshot.recalled ?? []).subtracting(previous.recalled ?? [])
            var affected = newlyRecalled
            if !snapshot.sharesMessages(with: previous) {
                let oldRows = try previous.checkedMessages()
                for row in oldRows where row.isGalleryCandidate {
                    gallery.keys[row.key] = false
                }
                let nextRows = try snapshot.checkedMessages()
                for row in nextRows where row.isGalleryCandidate { gallery.keys.removeValue(forKey: row.key) }
                affected.formUnion(try db.writeRows(nextRows, replacing: oldRows,
                                                    indexed: version >= 2, quotes: version >= 3, search: version == 4))
            } else {
                try db.validateNewUnread((snapshot.unreadMessageKeys ?? []).subtracting(previous.unreadMessageKeys ?? []))
            }
            if version >= 2 {
                try db.updateTimeline(affected, recalled: snapshot.recalled ?? [], updateSearch: version == 4, gallery: &gallery)
            }
            if let momentLedger { try db.putInteractions(momentLedger) }
            var commit = try db.writeState(snapshot, generation: generation + 1, gallery: gallery)
            // writeRows includes both service IDs when a queued row receives its receipt.
            if version >= 2 { commit.changedTimelineKeys = affected }
            try db.recordMediaArrivals(mediaArrivals, retiring: newlyRecalled)
            if cancellable { try Task.checkCancellation() }
            return commit
        }
        db.advanceGallery(account: snapshot.account, commit: committed, changes: gallery)
        return committed
    }

    /// One receipt owns a message; each independent transfer has its own
    /// attempt budget. The indexed columns summarize the earliest retry.
    struct MediaArrival: Equatable, Sendable {
        struct Retry: Codable, Equatable, Sendable {
            let bit: Int64
            let attempts: Int64
            let due: Date
        }
        let account: String
        let id: Int64
        let key: MessageKey
        let revision: Int64
        private(set) var completed: Int64
        private(set) var readyAt: Date
        private(set) var retries: [Retry]
        private var offered: Int64 = 0
        var retryBit: Int64 { retries.first?.bit ?? 0 }
        var attempts: Int64 { retries.first?.attempts ?? 0 }
        var retryAt: Date { retries.first?.due ?? readyAt }
        static let maxAttempts: Int64 = 3

        fileprivate init(_ row: SQLiteStatement, account: String) throws {
            self.account = account
            id = row.int(0)
            key = .init(threadID: try row.text(1), serverOrLocalID: try row.text(2))
            completed = row.int(3)
            readyAt = Date(timeIntervalSince1970: row.double(6))
            revision = row.int(7)
            let bytes = try row.blob(8)
            guard bytes.count <= 16_384, revision >= 0, completed >= 0, readyAt.timeIntervalSince1970.isFinite
            else { throw InboxError.invalidSnapshot }
            if bytes.isEmpty {
                // Old queues had one retry. Decode it lazily without changing
                // the message cursor, deadline or attempt count.
                retries = row.int(4) == 0 ? [] : [.init(bit: row.int(4), attempts: row.int(5), due: readyAt)]
            } else {
                retries = try JSONDecoder().decode([Retry].self, from: bytes)
            }
            guard retries.count <= 63, Set(retries.map(\.bit)).count == retries.count,
                  retries.allSatisfy({ $0.bit > 0 && $0.bit.nonzeroBitCount == 1 && $0.bit & completed == 0 &&
                      (1..<Self.maxAttempts).contains($0.attempts) && $0.due.timeIntervalSince1970.isFinite }),
                  retryBit == row.int(4), attempts == row.int(5)
            else { throw InboxError.invalidSnapshot }
        }

        func pending(_ items: [AutomaticMediaItem]) -> Self {
            var copy = self
            copy.offered = items.reduce(0) { $0 | $1.slot.kind.arrivalBit }
            return copy
        }

        func retry(for bit: Int64) -> Retry? { retries.first { $0.bit == bit } }
        func canStart(_ bit: Int64, at time: Date) -> Bool {
            completed & bit == 0 && (retry(for: bit).map { $0.due <= time } ?? true)
        }

        fileprivate func updated(mask: Int64, retry: Bool, now: Date, clearing: Bool = false) -> Self {
            var next = self
            next.retries.removeAll { $0.bit & mask != 0 }
            let count = (self.retry(for: mask)?.attempts ?? 0) + 1
            if retry && count < Self.maxAttempts {
                next.retries.append(.init(bit: mask, attempts: count,
                    due: now.addingTimeInterval(count == 1 ? 5 : 15)))
                next.retries.sort { ($0.due, $0.bit) < ($1.due, $1.bit) }
            } else {
                next.completed |= mask
            }
            let sleeping = next.retries.reduce(Int64(0)) { $0 | $1.bit }
            let immediate = offered & ~(next.completed | sleeping) != 0
            next.readyAt = immediate ? now : next.retries.first?.due ?? now
            if clearing { next.readyAt = min(readyAt, next.readyAt) }
            return next
        }
    }

    func nextMediaArrival(account: String) throws -> MediaArrival? {
        try mediaArrivals(account: account, limit: 1).first
    }

    func mediaArrivals(account: String, after: MediaArrival? = nil, limit: Int = 16,
                       retriesDueBy: Date? = nil) throws -> [MediaArrival] {
        let db = try connect()
        guard after == nil || after?.account == account else { throw InboxError.conflictingReplay }
        return try db.transaction(writing: false) {
            try db.checkMediaAccount(account)
            guard try db.hasMediaArrivals() else { return [] }
            let upgraded = try db.hasMediaRetryState()
            let extra = upgraded ? "revision,retry_state" : "0,X''"
            let order = retriesDueBy != nil && upgraded ? "coalesce(retry_due,ready_at)" : "ready_at"
            let clause = retriesDueBy == nil ? "" : "AND retry_bit<>0 AND \(order)<=?"
            let query = try db.prepare("""
                SELECT id,thread,message,completed,retry_bit,attempts,ready_at,\(extra)
                FROM received_media_work WHERE (\(order),id) > (?,?) \(clause)
                ORDER BY \(order),id LIMIT ?
                """)
            let boundary = retriesDueBy == nil ? after?.readyAt : after?.retryAt
            try query.bind(boundary?.timeIntervalSince1970 ?? -Double.greatestFiniteMagnitude, 1)
            try query.bind(after?.id ?? 0, 2)
            if let retriesDueBy { try query.bind(retriesDueBy.timeIntervalSince1970, 3) }
            try query.bind(Int64(max(1, min(32, limit))), retriesDueBy == nil ? 3 : 4)
            var arrivals: [MediaArrival] = []
            while try query.step() { arrivals.append(try MediaArrival(query, account: account)) }
            return arrivals
        }
    }

    private static func writeMediaArrival(_ arrival: MediaArrival, next: MediaArrival?, in db: Database) throws {
        // An old cleanup cannot delete a rescheduled row even if the same
        // bit/count appears again. Never reuse a retired AUTOINCREMENT id.
        guard arrival.revision < Int64.max else { throw InboxError.overLimit }
        let predicate = """
            WHERE id=? AND thread=? AND message=? AND revision=? AND completed=?
            AND retry_bit=? AND attempts=? AND ready_at=?
            """
        let sql = next == nil ? "DELETE FROM received_media_work" :
            "UPDATE received_media_work SET completed=?,retry_bit=?,attempts=?,ready_at=?,retry_state=?,retry_due=?,revision=revision+1"
        let statement = try db.prepare(sql + " " + predicate)
        if let next {
            let bytes = next.retries.isEmpty ? Data() : try JSONEncoder().encode(next.retries)
            try statement.bind(next.completed, 1); try statement.bind(next.retryBit, 2)
            try statement.bind(next.attempts, 3); try statement.bind(next.readyAt.timeIntervalSince1970, 4)
            try statement.bind(bytes, 5); try statement.bind(next.retryAt.timeIntervalSince1970, 6)
        }
        let start: Int32 = next == nil ? 1 : 7
        try statement.bind(arrival.id, start); try statement.bind(arrival.key.threadID, start + 1)
        try statement.bind(arrival.key.serverOrLocalID, start + 2)
        try statement.bind(arrival.revision, start + 3); try statement.bind(arrival.completed, start + 4)
        try statement.bind(arrival.retryBit, start + 5); try statement.bind(arrival.attempts, start + 6)
        try statement.bind(arrival.readyAt.timeIntervalSince1970, start + 7)
        try statement.finish()
    }

    func updateMediaArrival(_ arrival: MediaArrival, account: String, bit: Int64?, retry: Bool = false,
                            now: Date = .now) throws {
        guard arrival.account == account else { throw InboxError.conflictingReplay }
        let db = try connect()
        try db.transaction(writing: true) {
            try db.checkMediaAccount(account)
            guard try db.hasMediaArrivals() else { return }
            try db.ensureMediaRetryState()
            if let bit {
                guard bit > 0, bit.nonzeroBitCount == 1, arrival.completed & bit == 0 else { return }
            }
            let updated = bit.map { arrival.updated(mask: $0, retry: retry, now: now) }
            try Self.writeMediaArrival(arrival, next: updated, in: db)
        }
    }

    func clearMediaArrivals(account: String, mask: Int64? = nil) throws {
        let db = try connect()
        try db.transaction(writing: true) {
            try db.checkMediaAccount(account)
            guard try db.hasMediaArrivals() else { return }
            guard let mask else { try db.exec("DELETE FROM received_media_work"); return }
            guard mask > 0 else { return }
            try db.ensureMediaRetryState()
            let clear = try db.prepare("""
                UPDATE received_media_work SET completed=completed|?,revision=revision+1
                WHERE retry_bit=0 AND (completed & ?)<>?
                """)
            for index: Int32 in 1...3 { try clear.bind(mask, index) }
            try clear.finish()
            // Only retrying rows have per-variant metadata. Page by immutable ID
            // so clearing one category neither loses nor advances another retry.
            let pending = try db.prepare("""
                SELECT id,thread,message,completed,retry_bit,attempts,ready_at,revision,retry_state
                FROM received_media_work WHERE retry_bit<>0 AND id>? AND (completed & ?)<>? ORDER BY id LIMIT 32
                """)
            var cursor: Int64 = 0
            while true {
                try Task.checkCancellation()
                try pending.bind(cursor, 1); try pending.bind(mask, 2); try pending.bind(mask, 3)
                var page: [MediaArrival] = []
                while try pending.step() { page.append(try MediaArrival(pending, account: account)) }
                try pending.reset()
                guard let last = page.last else { break }
                for row in page {
                    let updated = row.updated(mask: mask, retry: false, now: .now, clearing: true)
                    try Self.writeMediaArrival(row, next: updated, in: db)
                }
                cursor = last.id
            }
        }
    }

    // Additive, independently migrated data. These writes never update the
    // inbox generation, and do not read the message history or its indexes.
    func interactions(_ account: String) throws -> Data? {
        var value: Data?
        try localDatabase(account, writing: false) { db in
            let table = try db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='moments_interactions'")
            guard try table.step() else { return }
            let row = try db.prepare("SELECT value FROM moments_interactions WHERE singleton=1")
            guard try row.step() else { throw InboxError.invalidSnapshot }
            value = try row.blob(0)
        }
        return value
    }

    func saveInteractions(_ account: String, data: Data) throws {
        try localDatabase(account, writing: true) { db in try db.putInteractions(data) }
    }

    enum LocalCollection: String { case reading, friendRequests, stickerActions, callActions, moments }

    struct LocalRecord: Equatable, Sendable {
        let key: String
        let value: Data

        init(key: String, value: Data) {
            self.key = key
            self.value = value
        }

        init<T: Encodable>(key: String, record: T) throws {
            let encoder = JSONEncoder()
            encoder.outputFormatting = .sortedKeys
            self.init(key: key, value: try encoder.encode(record))
        }
    }

    private func localDatabase(_ account: String, writing: Bool, _ body: (Database) throws -> Void) throws {
        guard try wasMigrated() else { throw InboxError.missingDatabase }
        let db = try connect()
        try db.transaction(writing: writing) {
            try db.checkAccount(account)
            try body(db)
        }
    }

    /// nil means not migrated, not "migrated but empty".
    func localRecords(_ account: String, _ collection: LocalCollection, key: String? = nil) throws -> [LocalRecord]? {
        var result: [LocalRecord]?
        try localDatabase(account, writing: false) { db in
            guard try db.hasLocalRecords(collection) else { return }
            let query = try db.prepare(key == nil
                ? "SELECT id,value FROM local_records WHERE collection=? ORDER BY position"
                : "SELECT id,value FROM local_records WHERE collection=? AND id=?")
            try query.bind(collection.rawValue, 1)
            if let key { try query.bind(key, 2) }
            var rows: [LocalRecord] = []
            while try query.step() { rows.append(.init(key: try query.text(0), value: try query.blob(1))) }
            // Older versions could have imported a retired key before this fix.
            result = collection == .reading && key != nil ? try db.resolveReadingRecords(rows) : rows
        }
        return result
    }

    /// Persist a validated import and its marker in the same transaction.
    /// Once committed, never fall back to the original independently writable file.
    @discardableResult
    func importLocalRecords(_ account: String, _ collection: LocalCollection, rows: [LocalRecord]) throws -> Bool {
        var imported = false
        try localDatabase(account, writing: true) { db in
            guard try !db.hasLocalRecords(collection) else { return }
            try db.exec("""
                CREATE TABLE IF NOT EXISTS local_record_imports(collection TEXT PRIMARY KEY) WITHOUT ROWID;
                CREATE TABLE IF NOT EXISTS local_records(
                    collection TEXT NOT NULL, id TEXT NOT NULL, position INTEGER NOT NULL, value BLOB NOT NULL,
                    PRIMARY KEY(collection,id)
                ) WITHOUT ROWID;
                CREATE INDEX IF NOT EXISTS local_records_order ON local_records(collection,position);
                """)
            let statement = try db.prepare("INSERT INTO local_record_imports(collection) VALUES(?)")
            try statement.bind(collection.rawValue, 1); try statement.finish()
            // Resolve upload notices under the same write lock as the import
            // marker. Later replacements move the imported key in retireNotices.
            let records = collection == .reading ? try db.resolveReadingRecords(rows) : rows
            try db.changeLocalRecords(collection, from: [], to: records)
            imported = true
        }
        return imported
    }

    /// Update only changed rows. Compare the small operational journal to
    /// its previously read state so a second writer can't undo an admission.
    func changeLocalRecords(_ account: String, _ collection: LocalCollection, from old: [LocalRecord],
                            to next: [LocalRecord]) throws {
        try localDatabase(account, writing: true) { db in
            guard try db.hasLocalRecords(collection) else { throw InboxError.invalidSnapshot }
            let query = try db.prepare("SELECT id,value FROM local_records WHERE collection=? ORDER BY position")
            try query.bind(collection.rawValue, 1)
            var index = 0
            while try query.step() {
                guard index < old.count, try old[index].key == query.text(0), try old[index].value == query.blob(1)
                else { throw InboxError.conflictingReplay }
                index += 1
            }
            guard old.count == index else { throw InboxError.conflictingReplay }
            try db.changeLocalRecords(collection, from: old, to: next)
        }
    }

    /// Retained Moments history is separate from the server's settled state.
    /// Indexed, bounded reads and row upserts share the existing account database.
    func momentsRecords(_ account: String, before: Int64? = nil, limit: Int = 500) throws -> [LocalRecord] {
        var rows: [LocalRecord] = []
        try localDatabase(account, writing: false) { db in
            guard try db.hasLocalRecords(.moments) else { return }
            let q = try db.prepare("SELECT id,value,length(value) FROM local_records WHERE collection='moments' AND position<=? ORDER BY position DESC,id DESC LIMIT ?")
            try q.bind(before ?? Int64.max, 1); try q.bind(Int64(min(500, max(1, limit)) + 1), 2)
            var bytes: Int64 = 0
            while try q.step() {
                let size = q.int(2)
                guard size >= 0, size <= 2 * 1024 * 1024, bytes + size <= 24 * 1024 * 1024 else { throw InboxError.invalidSnapshot }
                bytes += size
                rows.append(.init(key: try q.text(0), value: try q.blob(1)))
            }
        }
        return rows
    }

    func upsertMoments(_ account: String, rows: [(LocalRecord, Int64)]) throws {
        guard rows.count <= 501, Set(rows.map { $0.0.key }).count == rows.count,
              rows.allSatisfy({ !$0.0.key.isEmpty && $0.0.key.utf8.count <= 32 && $0.0.value.count <= 2 * 1024 * 1024 })
        else { throw InboxError.invalidSnapshot }
        _ = try importLocalRecords(account, .moments, rows: [])
        try localDatabase(account, writing: true) { db in
            let q = try db.prepare("""
                INSERT INTO local_records(collection,id,position,value) VALUES('moments',?,?,?)
                ON CONFLICT(collection,id) DO UPDATE SET position=excluded.position,value=excluded.value
                WHERE local_records.value<>excluded.value
                """)
            for (row, position) in rows {
                try q.bind(row.key, 1); try q.bind(position, 2); try q.bind(row.value, 3); try q.finish()
            }
        }
    }

    func deleteMoments(_ account: String, ids: [String]) throws {
        guard !ids.isEmpty, ids.count <= 501,
              ids.allSatisfy({ !$0.isEmpty && $0 != "cursor" && $0.utf8.count <= 32 })
        else { return }
        try localDatabase(account, writing: true) { db in
            guard try db.hasLocalRecords(.moments) else { return }
            let remove = try db.prepare("DELETE FROM local_records WHERE collection='moments' AND id=?")
            for id in ids {
                try remove.bind(id, 1)
                try remove.finish()
            }
        }
    }

    func saveReadingPosition(_ account: String, thread: String, key: MessageKey?, limit: Int) throws {
        try localDatabase(account, writing: true) { db in
            guard try db.hasLocalRecords(.reading) else { throw InboxError.invalidSnapshot }
            let scope = LocalCollection.reading.rawValue
            if let key {
                let upsert = try db.prepare("""
                    INSERT INTO local_records(collection,id,position,value)
                    VALUES(?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM local_records WHERE collection=?),?)
                    ON CONFLICT(collection,id) DO UPDATE SET position=excluded.position, value=excluded.value
                    WHERE value<>excluded.value
                    """)
                try upsert.bind(scope, 1); try upsert.bind(thread, 2); try upsert.bind(scope, 3)
                try upsert.bind(JSONEncoder().encode(key), 4); try upsert.finish()
                let prune = try db.prepare("""
                    DELETE FROM local_records WHERE collection=? AND id IN(
                        SELECT id FROM local_records WHERE collection=? ORDER BY position DESC LIMIT -1 OFFSET ?)
                    """)
                try prune.bind(scope, 1); try prune.bind(scope, 2); try prune.bind(Int64(limit), 3); try prune.finish()
            } else {
                let remove = try db.prepare("DELETE FROM local_records WHERE collection=? AND id=?")
                try remove.bind(scope, 1); try remove.bind(thread, 2); try remove.finish()
            }
        }
    }

    func footprint() -> LocalStorageFootprint {
        var size = LocalStorageFootprint()
        size.merge(.read(at: directory)) // includes any active rollback journal
        size.merge(.read(at: migrationMarker, directory: false))
        return size
    }

    func retainedLegacyFootprint() -> LocalStorageFootprint? { .read(at: legacy.url, directory: false) }

    struct ThreadMediaUsageSummary: Identifiable, Hashable, Sendable {
        let threadID: String
        var imageBytes: UInt64 = 0
        var videoBytes: UInt64 = 0
        var fileBytes: UInt64 = 0
        var otherBytes: UInt64 = 0
        var imagePaths: [URL] = []
        var videoPaths: [URL] = []
        var filePaths: [URL] = []
        var otherPaths: [URL] = []

        var id: String { threadID }
        var totalBytes: UInt64 { imageBytes + videoBytes + fileBytes + otherBytes }
    }

    private struct ScannedCacheSlot {
        let url: URL
        let prefixHash: String?
        let explicitThreadID: String?
        let category: DownloadCacheCategory
        let bytes: UInt64
    }

    func threadMediaUsageSummaries(account: String, mediaDirectories: [URL]) throws -> [ThreadMediaUsageSummary] {
        let slots = Self.collectMediaCacheSlots(in: mediaDirectories)
        guard !slots.isEmpty else { return [] }
        let neededPrefixes = Set(slots.compactMap(\.prefixHash))
        var hashToThread: [String: String] = [:]
        if !neededPrefixes.isEmpty {
            let db = try connect()
            hashToThread = try db.transaction(writing: false) {
                try db.checkAccount(account)
                var mapping: [String: String] = [:]
                let msgQuery = try db.prepare("SELECT thread, message FROM messages")
                while try msgQuery.step() {
                    try Task.checkCancellation()
                    let thread = try msgQuery.text(0)
                    let message = try msgQuery.text(1)
                    let digest = AccountMediaCache.Slot.messageHash(MessageKey(threadID: thread, serverOrLocalID: message))
                    if neededPrefixes.contains(digest) {
                        mapping[digest] = thread
                    }
                }
                if let timelineQuery = try? db.prepare("SELECT thread, service FROM message_timeline") {
                    while try timelineQuery.step() {
                        try Task.checkCancellation()
                        let thread = try timelineQuery.text(0)
                        let service = try timelineQuery.text(1)
                        let digest = AccountMediaCache.Slot.messageHash(MessageKey(threadID: thread, serverOrLocalID: service))
                        if neededPrefixes.contains(digest) && mapping[digest] == nil {
                            mapping[digest] = thread
                        }
                    }
                }
                return mapping
            }
        }
        return Self.aggregateMediaSlots(slots, hashToThread: hashToThread)
    }

    static func scanThreadMediaUsage(account: String, mediaDirectories: [URL]) -> [ThreadMediaUsageSummary] {
        if let db = try? SQLiteInbox.appSupport(for: account),
           let summaries = try? db.threadMediaUsageSummaries(account: account, mediaDirectories: mediaDirectories) {
            return summaries
        }
        let slots = collectMediaCacheSlots(in: mediaDirectories)
        guard !slots.isEmpty else { return [] }
        return aggregateMediaSlots(slots, hashToThread: [:])
    }

    private static func collectMediaCacheSlots(in mediaDirectories: [URL]) -> [ScannedCacheSlot] {
        let fm = FileManager.default
        let keys: [URLResourceKey] = [.isDirectoryKey, .isSymbolicLinkKey, .fileSizeKey]
        var slots: [ScannedCacheSlot] = []
        for root in mediaDirectories {
            guard let rootValues = try? root.resourceValues(forKeys: Set(keys)),
                  rootValues.isDirectory == true, rootValues.isSymbolicLink != true,
                  let entries = try? fm.contentsOfDirectory(at: root, includingPropertiesForKeys: keys, options: [.skipsHiddenFiles])
            else { continue }
            for item in entries {
                let name = item.lastPathComponent
                if name == MediaCacheIndex.directoryName || name == "by-content" || name.hasPrefix(".pending-") {
                    continue
                }
                guard let info = try? item.resourceValues(forKeys: Set(keys)),
                      info.isSymbolicLink != true else { continue }
                if MediaCacheIndex.validSlot(name), info.isDirectory == true {
                    let prefix = String(name.prefix(64))
                    let (category, bytes) = readSlotReceiptOrSize(at: item)
                    if bytes > 0 {
                        slots.append(.init(url: item, prefixHash: prefix, explicitThreadID: nil, category: category, bytes: bytes))
                    }
                } else if info.isDirectory == true {
                    let childEntries = (try? fm.contentsOfDirectory(at: item, includingPropertiesForKeys: keys, options: [.skipsHiddenFiles])) ?? []
                    if childEntries.isEmpty { continue }
                    for child in childEntries {
                        let childName = child.lastPathComponent
                        if MediaCacheIndex.validSlot(childName) {
                            let (category, bytes) = readSlotReceiptOrSize(at: child)
                            if bytes > 0 {
                                slots.append(.init(url: child, prefixHash: String(childName.prefix(64)), explicitThreadID: name, category: category, bytes: bytes))
                            }
                        } else {
                            let bytes = directoryByteSize(at: child)
                            if bytes > 0 {
                                slots.append(.init(url: child, prefixHash: nil, explicitThreadID: name, category: inferCategoryFromFilename(childName), bytes: bytes))
                            }
                        }
                    }
                } else if let size = info.fileSize, size > 0 {
                    slots.append(.init(url: item, prefixHash: nil, explicitThreadID: nil, category: inferCategoryFromFilename(name), bytes: UInt64(size)))
                }
            }
        }
        return slots
    }

    private static func aggregateMediaSlots(_ slots: [ScannedCacheSlot], hashToThread: [String: String]) -> [ThreadMediaUsageSummary] {
        var byThread: [String: ThreadMediaUsageSummary] = [:]
        for slot in slots {
            let threadID = slot.prefixHash.flatMap { hashToThread[$0] } ?? slot.explicitThreadID ?? "__other__"
            var summary = byThread[threadID] ?? ThreadMediaUsageSummary(threadID: threadID)
            switch slot.category {
            case .pictures:
                summary.imageBytes += slot.bytes
                summary.imagePaths.append(slot.url)
            case .videos, .channels:
                summary.videoBytes += slot.bytes
                summary.videoPaths.append(slot.url)
            case .files:
                summary.fileBytes += slot.bytes
                summary.filePaths.append(slot.url)
            default:
                summary.otherBytes += slot.bytes
                summary.otherPaths.append(slot.url)
            }
            byThread[threadID] = summary
        }
        return byThread.values.sorted {
            if $0.totalBytes != $1.totalBytes { return $0.totalBytes > $1.totalBytes }
            return $0.threadID < $1.threadID
        }
    }

    private static func readSlotReceiptOrSize(at slotDir: URL) -> (DownloadCacheCategory, UInt64) {
        let receiptURL = slotDir.appendingPathComponent("receipt")
        if let data = try? Data(contentsOf: receiptURL),
           let receipt = try? PropertyListDecoder().decode(AccountMediaCache.Receipt.self, from: data) {
            let category = receipt.category ?? .legacyFormat(receipt.format)
            return (category, receipt.bytes)
        }
        return (.uncategorized, directoryByteSize(at: slotDir))
    }

    private static func directoryByteSize(at url: URL) -> UInt64 {
        let fm = FileManager.default
        var isDir: ObjCBool = false
        guard fm.fileExists(atPath: url.path, isDirectory: &isDir) else { return 0 }
        if !isDir.boolValue {
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            return UInt64(max(0, size))
        }
        guard let enumerator = fm.enumerator(at: url, includingPropertiesForKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey], options: [.skipsHiddenFiles]) else {
            return 0
        }
        var total: UInt64 = 0
        while let item = enumerator.nextObject() as? URL {
            guard let values = try? item.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]),
                  values.isSymbolicLink != true, values.isRegularFile == true,
                  let size = values.fileSize, size > 0 else { continue }
            total += UInt64(size)
        }
        return total
    }

    private static func inferCategoryFromFilename(_ name: String) -> DownloadCacheCategory {
        let ext = (name as NSString).pathExtension.lowercased()
        if ["jpg", "jpeg", "png", "gif", "webp", "heic"].contains(ext) { return .pictures }
        if ["mp4", "mov", "m4v", "avi"].contains(ext) { return .videos }
        if ["silk", "amr", "mp3", "m4a", "wav"].contains(ext) { return .voice }
        return .files
    }

    private static func isOutOfSpace(_ error: Error) -> Bool {
        let error = error as NSError
        if error.domain == NSCocoaErrorDomain && error.code == NSFileWriteOutOfSpaceError { return true }
        if error.domain == NSPOSIXErrorDomain && (error.code == Int(ENOSPC) || error.code == Int(EDQUOT)) { return true }
        return (error.userInfo[NSUnderlyingErrorKey] as? NSError).map { isOutOfSpace($0) } ?? false
    }
}

typealias MediaCacheIndex = ChatStorage.MediaCacheIndex

extension ChatStorage.MediaCacheIndex {
    init(directory: URL) throws {
        try self.init(directory: directory, maximumBytes: AttachedFile.maxDownloadBytes)
    }
}

private extension ChatMessage {
    var isGalleryCandidate: Bool {
        !isLocal && (attachedImage != nil || attachedVideo != nil || attachedLink?.kind == .channels)
    }
}

private struct GalleryDelta {
    var keys: [MessageKey: Bool] = [:]
    var deletedThread: String?
    var isEmpty: Bool { keys.isEmpty && deletedThread == nil }
}

private typealias Database = SQLiteConnection
private typealias Statement = SQLiteStatement

private extension SQLiteConnection {
    func checkMediaAccount(_ account: String) throws {
        let query = try prepare("SELECT account FROM inbox_state WHERE singleton=1")
        guard try query.step(), try query.text(0) == account else { throw InboxError.invalidSnapshot }
    }

    func hasMediaArrivals() throws -> Bool {
        let query = try prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='received_media_work'")
        return try query.step()
    }

    func hasMediaRetryState() throws -> Bool {
        let query = try prepare("SELECT 1 FROM pragma_table_info('received_media_work') WHERE name='retry_state'")
        return try query.step()
    }

    func ensureMediaRetryState() throws {
        guard try !hasMediaRetryState() else { return }
        try exec("""
            ALTER TABLE received_media_work ADD COLUMN revision INTEGER NOT NULL DEFAULT 0;
            ALTER TABLE received_media_work ADD COLUMN retry_state BLOB NOT NULL DEFAULT X'';
            ALTER TABLE received_media_work ADD COLUMN retry_due REAL;
            DROP INDEX IF EXISTS received_media_retries;
            """)
        try createRetryIndex()
    }

    private func createRetryIndex() throws {
        try exec("CREATE INDEX IF NOT EXISTS received_media_due ON received_media_work(coalesce(retry_due,ready_at),id) WHERE retry_bit<>0")
    }

    func recordMediaArrivals(_ keys: [MessageKey], retiring recalled: Set<MessageKey>) throws {
        // Drop pending and delayed variants in the same transaction as the
        // recall. A disabled worker must not leave recalled jobs behind.
        if !recalled.isEmpty, try hasMediaArrivals() {
            let remove = try prepare("DELETE FROM received_media_work WHERE thread=? AND message=?")
            for key in recalled {
                try Task.checkCancellation()
                try remove.bind(key.threadID, 1); try remove.bind(key.serverOrLocalID, 2)
                try remove.finish()
            }
        }
        guard !keys.isEmpty else { return }
        if try hasMediaArrivals() {
            try ensureMediaRetryState()
        } else {
            try exec("""
                CREATE TABLE received_media_work(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    thread TEXT NOT NULL, message TEXT NOT NULL,
                    completed INTEGER NOT NULL DEFAULT 0,
                    retry_bit INTEGER NOT NULL DEFAULT 0,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    ready_at REAL NOT NULL DEFAULT 0,
                    revision INTEGER NOT NULL DEFAULT 0,
                    retry_state BLOB NOT NULL DEFAULT X'',
                    retry_due REAL,
                    UNIQUE(thread,message)
                );
                CREATE INDEX received_media_ready ON received_media_work(ready_at,id);
                """)
            try createRetryIndex()
        }
        // Zero timestamps permanently put new arrivals ahead of overdue retries.
        // Use one timestamp per commit and the autoincrement ID as tie breaker.
        let ready = Date().timeIntervalSince1970
        // A new quality can arrive while another is sleeping. Preserve its
        // deadline/completion bits, but invalidate any pre-enrichment cleanup.
        let insert = try prepare("""
            INSERT INTO received_media_work(thread,message,ready_at) VALUES(?,?,?)
            ON CONFLICT(thread,message) DO UPDATE SET
                ready_at=CASE WHEN retry_bit<>0 AND length(retry_state)=0 THEN ready_at
                              ELSE min(ready_at,excluded.ready_at) END, revision=revision+1
            """)
        for key in keys where !recalled.contains(key) {
            try insert.bind(key.threadID, 1); try insert.bind(key.serverOrLocalID, 2)
            try insert.bind(ready, 3)
            try insert.finish()
        }
        // Keep every pending row. Consumers page the ready_at/id index;
        // only acknowledged, recalled or explicitly cancelled work is retired.
    }

    func schemaVersion() throws -> Int64 {
        let query = try prepare("PRAGMA user_version")
        guard try query.step() else { throw InboxError.invalidSnapshot }
        return query.int(0)
    }

    func isUninitialized() throws -> Bool {
        let query = try prepare("SELECT 1 FROM sqlite_master LIMIT 1")
        return try !query.step()
    }

    func checkGeneration(_ account: String, _ generation: Int64) throws {
        let state = try prepare("SELECT 1 FROM inbox_state WHERE singleton=1 AND account=? AND generation=?")
        try state.bind(account, 1); try state.bind(generation, 2)
        guard try state.step() else { throw InboxError.conflictingReplay }
    }

    func checkAccount(_ account: String) throws {
        let state = try prepare("SELECT 1 FROM inbox_state WHERE singleton=1 AND account=?")
        try state.bind(account, 1)
        guard try state.step() else { throw InboxError.invalidSnapshot }
    }

    func putInteractions(_ data: Data) throws {
        guard !data.isEmpty, data.count <= 2 * 1024 * 1024 else { throw InboxError.overLimit }
        try exec("CREATE TABLE IF NOT EXISTS moments_interactions(singleton INTEGER PRIMARY KEY CHECK(singleton=1),value BLOB NOT NULL) STRICT")
        let update = try prepare("INSERT INTO moments_interactions VALUES(1,?) ON CONFLICT(singleton) DO UPDATE SET value=excluded.value")
        try update.bind(data, 1)
        try update.finish()
    }

    func hasLocalRecords(_ collection: SQLiteInbox.LocalCollection) throws -> Bool {
        let table = try prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='local_record_imports'")
        guard try table.step() else { return false }
        let query = try prepare("SELECT 1 FROM local_record_imports WHERE collection=?")
        try query.bind(collection.rawValue, 1)
        return try query.step()
    }

    func changeLocalRecords(_ collection: SQLiteInbox.LocalCollection, from old: [SQLiteInbox.LocalRecord],
                            to next: [SQLiteInbox.LocalRecord]) throws {
        let nextKeys = Set(next.map(\.key))
        guard nextKeys.count == next.count else { throw InboxError.invalidSnapshot }
        let remove = try prepare("DELETE FROM local_records WHERE collection=? AND id=?")
        for record in old where !nextKeys.contains(record.key) {
            try remove.bind(collection.rawValue, 1); try remove.bind(record.key, 2); try remove.finish()
        }
        let positions = Dictionary(uniqueKeysWithValues: old.enumerated().map { ($0.element.key, $0.offset) })
        let replace = try prepare("""
            INSERT INTO local_records(collection,id,position,value) VALUES(?,?,?,?)
            ON CONFLICT(collection,id) DO UPDATE SET position=excluded.position,value=excluded.value
            """)
        for (index, record) in next.enumerated() where positions[record.key] != index || old[index] != record {
            try replace.bind(collection.rawValue, 1); try replace.bind(record.key, 2)
            try replace.bind(Int64(index), 3); try replace.bind(record.value, 4); try replace.finish()
        }
    }

    func searchProgress() throws -> (thread: String, message: String, ready: Bool) {
        let query = try prepare("SELECT thread,message,ready FROM message_search_state WHERE singleton=1")
        guard try query.step() else { throw InboxError.invalidSnapshot }
        return (try query.text(0), try query.text(1), query.int(2) == 1)
    }

    func row(_ statement: Statement, _ column: Int32, matching key: MessageKey? = nil) throws -> ChatMessage {
        let message = try JSONDecoder().decode(ChatMessage.self, from: statement.blob(column))
        if let key, message.key != key { throw InboxError.invalidSnapshot }
        return message
    }

    func indexedRow(_ statement: Statement, decoder: JSONDecoder = JSONDecoder()) throws -> ChatMessage {
        guard let message = try candidateRow(statement, decoder: decoder) else { throw InboxError.invalidSnapshot }
        return message
    }

    /// Columns: value, thread, message, service. Only secondary scans may skip a
    /// mismatch; destructive callers must reject the selection. SQL errors propagate.
    func candidateRow(_ statement: Statement, decoder: JSONDecoder = JSONDecoder()) throws -> ChatMessage? {
        do {
            let message = try decoder.decode(ChatMessage.self, from: statement.blob(0))
            if try message.threadID == statement.text(1), try message.id == statement.text(2),
               try message.serviceKey.serverOrLocalID == statement.text(3) {
                return message
            }
        } catch is DecodingError {}
        Logger(subsystem: "LiteTalk", category: "Inbox").warning("Skipped invalid secondary query candidate")
        return nil
    }

    func load(account: String, readHistory: Bool = true, strictWindow: Bool = false) throws -> SQLiteInbox.Loaded {
        let state = try prepare("SELECT account, generation, cursor, value FROM inbox_state WHERE singleton=1")
        guard try state.step(), try state.text(0) == account, state.int(1) > 0 else {
            throw InboxError.invalidSnapshot
        }
        let generation = state.int(1)
        var snapshot = try JSONDecoder().decode(InboxSnapshot.self, from: state.blob(3))
        guard snapshot.messages.isEmpty, snapshot.cursor.isEmpty else { throw InboxError.invalidSnapshot }
        guard snapshot.changedReadThreads == nil, snapshot.remoteReadResults == nil,
              snapshot.contactChanges?.completingBatch == nil, snapshot.contactChanges?.receipts == nil
        else { throw InboxError.invalidSnapshot }
        guard snapshot.directory?.storedRosterVersions == nil else { throw InboxError.invalidSnapshot }
        if snapshot.version == 7 {
            try loadInventory(into: &snapshot)
        } else if snapshot.sqliteInventory != nil { throw InboxError.invalidSnapshot }
        if snapshot.version == 6 {
            try loadDirectoryTables(into: &snapshot)
        } else if snapshot.sqliteDirectory != nil { throw InboxError.invalidSnapshot }
        if snapshot.version == 5 {
            guard let checkpoint = snapshot.contactChanges, checkpoint.receipts == nil,
                  checkpoint.deferred.isEmpty, let count = checkpoint.archivedCount else { throw InboxError.invalidSnapshot }
            let totals = try prepare("SELECT count(*),coalesce(sum(outcome='ignored'),0) FROM contact_archive")
            guard try totals.step(), totals.int(0) == count, Int(totals.int(1)) == checkpoint.ignoredCount
            else { throw InboxError.invalidSnapshot }
            snapshot.version = snapshot.sqliteReadCount != nil ? 4 : (snapshot.projectionJournal == nil ? 1 : 3)
        }
        if snapshot.version == 4 {
            guard let count = snapshot.sqliteReadCount, count >= 0, snapshot.readAttempts == nil,
                  snapshot.queuedReads == nil, snapshot.readCutoffs == nil, snapshot.sqliteDeferredKeys == nil
            else { throw InboxError.invalidSnapshot }
            try loadReadState(into: &snapshot, expected: count)
            snapshot.version = snapshot.projectionJournal == nil ? 1 : 3
        } else if snapshot.sqliteReadCount != nil { throw InboxError.invalidSnapshot }
        if var journal = snapshot.projectionJournal {
            guard snapshot.version == 3, snapshot.sqliteDeferredKeys == nil,
                  snapshot.deferred.isEmpty, snapshot.deferredOverflow == nil,
                  journal.after >= 0, journal.cleaned >= 0 else { throw InboxError.invalidSnapshot }
            // Covering index only: no unbounded BLOB hydration on open.
            let totals = try prepare("SELECT count(*),coalesce(sum(size),0) FROM inbox_projection")
            guard try totals.step(), totals.int(0) == journal.count, totals.int(1) == journal.bytes
            else { throw InboxError.invalidSnapshot }
            if let parked = journal.parkedCount {
                let check = try prepare("SELECT count(*) FROM inbox_projection WHERE parked_exit=1")
                guard try check.step(), check.int(0) == parked else { throw InboxError.invalidSnapshot }
            }
            try fillWindow(&journal, strict: strictWindow)
            snapshot.projectionJournal = journal
            snapshot.version = 1
        }
        if let keys = snapshot.sqliteDeferredKeys {
            guard snapshot.version == 2, snapshot.deferredOverflow == nil,
                  !keys.isEmpty, keys.count <= DeferredProjectionBudget.legacySQLiteItems,
                  Set(keys).count == keys.count else { throw InboxError.invalidSnapshot }
            let read = try prepare("SELECT kind,length(payload),payload FROM inbox_deferred WHERE digest=?")
            var remaining = DeferredProjectionBudget.legacySQLiteBytes
            var restored: [ArchivedDeferredCommand] = []
            for key in keys {
                try Task.checkCancellation()
                try read.bind(key, 1)
                guard key.count == 32, try read.step(), let kind = Int32(exactly: read.int(0)),
                      (0...Int64(remaining)).contains(read.int(1)) else { throw InboxError.invalidSnapshot }
                let command = ArchivedDeferredCommand(kind: kind, payload: try read.blob(2))
                guard command.digest == key else { throw InboxError.invalidSnapshot }
                restored.append(command)
                remaining -= command.payload.count
                try read.reset()
            }
            snapshot.deferredOverflow = restored
            snapshot.sqliteDeferredKeys = nil
            snapshot.version = 1
        }
        snapshot.cursor = Array(try state.blob(2))
        if !readHistory {
            try snapshot.validate(for: account, sqlite: true, partialRows: true)
            return .init(snapshot: snapshot, generation: generation)
        }
        let rows = try prepare("SELECT thread, message, position, value FROM messages ORDER BY position")
        // Scoped deletion leaves holes. Positions define order, not a row count.
        var lastPosition: Int64 = -1
        while try rows.step() {
            try Task.checkCancellation()
            let row = try JSONDecoder().decode(ChatMessage.self, from: rows.blob(3))
            guard try row.threadID == rows.text(0), try row.id == rows.text(1),
                  rows.int(2) > lastPosition
            else { throw InboxError.invalidSnapshot }
            lastPosition = rows.int(2)
            snapshot.messages.append(row)
        }
        try snapshot.validate(for: account, sqlite: true)
        return .init(snapshot: snapshot, generation: generation)
    }

    func validateNewUnread(_ keys: Set<MessageKey>) throws {
        guard !keys.isEmpty else { return }
        let query = try prepare("SELECT value FROM messages WHERE thread=? AND message=?")
        for key in keys {
            try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
            guard try query.step() else { throw InboxError.invalidSnapshot }
            let message = try row(query, 0, matching: key)
            guard !message.isLocal, !message.outgoing else { throw InboxError.invalidSnapshot }
            try query.reset()
        }
    }

    /// Rotate through eligible work; an unsupported prefix must not pin the queue.
    private func fillWindow(_ journal: inout ProjectionJournal, strict: Bool = false) throws {
        journal.window = []
        journal.windowEnd = 0
        let read = try prepare("""
            SELECT seq,digest,kind,size,payload FROM inbox_projection
            WHERE kind=5 AND size<=\(DeferredProjectionBudget.bytes) AND seq>?
                \(journal.parkedCount == nil ? "" : "AND parked_exit=0")
            ORDER BY seq
            """)
        var remaining = DeferredProjectionBudget.bytes
        var rejected = 0
        defer { reportInvalidProjections(rejected) }
        // Limit verified commands, not raw rows: a corrupt prefix must not
        // starve the following valid window. Never remove it or mark it done.
        for start in journal.after == 0 ? [0] : [journal.after, 0] {
            try read.bind(start, 1)
            while try journal.window.count < 32 && read.step() {
                try Task.checkCancellation()
                guard read.int(3) <= remaining else { break }
                guard let record = try projectionRecord(read) else {
                    if strict { throw InboxError.invalidSnapshot }
                    rejected += 1
                    continue
                }
                journal.window.append(record.unpacked)
                journal.windowEnd = read.int(0)
                remaining -= record.payload.count
            }
            if !journal.window.isEmpty || start == 0 { return }
            try read.reset()
        }
    }

    func reportInvalidProjections(_ count: Int) {
        guard count > 0 else { return }
        Logger(subsystem: "LiteTalk", category: "Projection").warning("Skipped unverified records: \(count, privacy: .public)")
    }

    /// Only a damaged record is skippable. SQLite errors and checkpoint
    /// inconsistencies must still fail the operation.
    func projectionRecord(_ row: Statement) throws -> ArchivedDeferredCommand? {
        guard let kind = Int32(exactly: row.int(2)) else { return nil }
        let record = ArchivedDeferredCommand(kind: kind, payload: try row.blob(4))
        guard record.digest == (try row.blob(1)), record.payload.count == row.int(3) else { return nil }
        return record
    }

    /// The digest is a lookup key, not evidence that the old bytes are intact.
    /// Keep the original sequence and any already-applied read-control marker.
    private func repairProjection(_ record: ArchivedDeferredCommand, generation: Int64,
                                  stamp: Int64, lookup: Statement) throws -> Bool {
        try lookup.bind(record.digest, 1)
        guard try lookup.step() else { throw InboxError.invalidSnapshot }
        let sequence = lookup.int(0)
        let matches = try lookup.int(1) == record.kind && lookup.int(2) == record.payload.count
            && lookup.blob(3) == record.payload
        try lookup.reset()
        guard !matches else { return false }

        try exec("""
            CREATE TABLE IF NOT EXISTS inbox_projection_quarantine(
                seq INTEGER NOT NULL, batch INTEGER NOT NULL, digest BLOB NOT NULL,
                kind INTEGER NOT NULL, stamp INTEGER NOT NULL, size INTEGER NOT NULL,
                payload BLOB NOT NULL, repaired INTEGER NOT NULL
            ) STRICT
            """)
        let keep = try prepare("""
            INSERT INTO inbox_projection_quarantine(seq,batch,digest,kind,stamp,size,payload,repaired)
            SELECT seq,batch,digest,kind,stamp,size,payload,? FROM inbox_projection WHERE seq=? RETURNING seq
            """)
        try keep.bind(generation, 1); try keep.bind(sequence, 2)
        guard try keep.step() else { throw InboxError.invalidSnapshot }
        try keep.finish()
        let replace = try prepare("""
            UPDATE inbox_projection SET batch=?,kind=?,stamp=?,size=?,payload=?
            WHERE seq=? AND digest=? RETURNING seq
            """)
        try replace.bind(generation, 1); try replace.bind(Int64(record.kind), 2)
        try replace.bind(stamp, 3); try replace.bind(Int64(record.payload.count), 4)
        try replace.bind(record.payload, 5); try replace.bind(sequence, 6); try replace.bind(record.digest, 7)
        guard try replace.step() else { throw InboxError.invalidSnapshot }
        try replace.finish()
        return true
    }

    /// Receive batch, message rows, journal mutations and cursor commit together.
    /// A receipt is consumed only by the transaction saving its projected effects.
    private func storeDeferred(in state: inout InboxSnapshot, generation: Int64) throws {
        let migrating = state.projectionJournal == nil
        let adding = !state.deferred.isEmpty || state.deferredOverflow?.isEmpty == false
        if migrating {
            if !adding { return }
            try exec("""
                CREATE TABLE inbox_projection(
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, batch INTEGER NOT NULL,
                    digest BLOB UNIQUE NOT NULL CHECK(length(digest)=32), kind INTEGER NOT NULL,
                    stamp INTEGER NOT NULL, size INTEGER NOT NULL CHECK(size=length(payload)), payload BLOB NOT NULL
                ) STRICT;
                CREATE INDEX projection_sizes ON inbox_projection(size);
                CREATE INDEX projection_retry ON inbox_projection(seq) WHERE kind=5 AND size<=\(DeferredProjectionBudget.bytes);
                CREATE INDEX projection_controls ON inbox_projection(kind,seq) WHERE kind IN (1,35,44);
                """)
        }
        var journal = state.projectionJournal ?? ProjectionJournal()
        let oldBytes = journal.bytes
        var newCandidate = false
        state.version = 3
        let now = Int64(Date().timeIntervalSince1970)
        if adding {
            let insert = try prepare("""
                INSERT INTO inbox_projection(batch,digest,kind,stamp,size,payload) VALUES(?,?,?,?,?,?)
                ON CONFLICT(digest) DO NOTHING RETURNING seq
                """)
            let lookup = try prepare("SELECT seq,kind,size,payload FROM inbox_projection WHERE digest=?")
            var repaired = false
            func append(_ record: ArchivedDeferredCommand) throws {
                try Task.checkCancellation()
                try insert.bind(generation, 1)
                try insert.bind(record.digest, 2)
                try insert.bind(Int64(record.kind), 3)
                try insert.bind(now, 4)
                try insert.bind(Int64(record.payload.count), 5)
                try insert.bind(record.payload, 6)
                if try insert.step() {
                    journal.count += 1
                    journal.bytes += Int64(record.payload.count)
                    try insert.finish()
                } else {
                    try insert.reset()
                    guard try repairProjection(record, generation: generation, stamp: now, lookup: lookup)
                    else { return }
                    repaired = true
                }
                if record.kind == 5 && record.payload.count <= DeferredProjectionBudget.bytes {
                    newCandidate = true
                }
            }
            for command in state.deferred { try append(.init(command)) }
            for record in state.deferredOverflow ?? [] { try append(record) }
            if repaired {
                // Reconcile sizes once per repaired batch, not on ordinary duplicates.
                let totals = try prepare("SELECT count(*),coalesce(sum(size),0) FROM inbox_projection")
                guard try totals.step(), totals.int(0) == journal.count else { throw InboxError.invalidSnapshot }
                journal.bytes = totals.int(1)
            }
            state.deferred = []
            state.deferredOverflow = nil
            if migrating { try exec("DROP TABLE IF EXISTS inbox_deferred") }
        }
        let rotating = journal.rotate || !journal.completed.isEmpty || !journal.parkedControls.isEmpty
        if rotating {
            guard journal.windowEnd > 0,
                  journal.completed.isDisjoint(with: journal.parkedControls),
                  journal.completed.union(journal.parkedControls).isSubset(of: journal.window.map { ArchivedDeferredCommand($0).digest })
            else { throw InboxError.invalidSnapshot }
            if !journal.parkedControls.isEmpty {
                if journal.parkedCount == nil {
                    try exec("ALTER TABLE inbox_projection ADD COLUMN parked_exit INTEGER NOT NULL DEFAULT 0 CHECK(parked_exit IN (0,1))")
                    try exec("CREATE INDEX projection_active ON inbox_projection(seq) WHERE kind=5 AND parked_exit=0 AND size<=\(DeferredProjectionBudget.bytes)")
                }
                let park = try prepare("UPDATE inbox_projection SET parked_exit=1 WHERE digest=? AND kind=5 AND parked_exit=0 RETURNING seq")
                for key in journal.parkedControls {
                    try park.bind(key, 1)
                    guard try park.step() else { throw InboxError.invalidSnapshot }
                    try park.finish()
                }
                journal.parkedCount = (journal.parkedCount ?? 0) + journal.parkedControls.count
                journal.parkedControls = []
            }
            let remove = try prepare("DELETE FROM inbox_projection WHERE digest=? AND kind=5 RETURNING size")
            for key in journal.completed {
                try remove.bind(key, 1)
                guard try remove.step() else { throw InboxError.invalidSnapshot }
                journal.count -= 1
                journal.bytes -= remove.int(0)
                try remove.finish()
            }
            journal.after = journal.windowEnd
            journal.completed = []
            journal.rotate = false
        }
        if adding || rotating || journal.cleanupDue {
            // Upstream's own-account controls only. Unknown commands, contact
            // changes, deletions and every AddMsg (including recalls) are protected.
            let trim = try prepare("""
                DELETE FROM inbox_projection WHERE seq IN (
                    SELECT seq FROM (
                        SELECT seq,stamp,row_number() OVER (PARTITION BY kind ORDER BY seq DESC) AS n
                        FROM inbox_projection WHERE kind IN (1,35,44)
                    ) WHERE n>32 OR stamp<=?
                ) RETURNING size
                """)
            try trim.bind(now - 30 * 86400, 1)
            while try trim.step() {
                journal.count -= 1
                journal.bytes -= trim.int(0)
                journal.cleaned += 1
            }
            let oldest = try prepare("SELECT min(stamp) FROM inbox_projection WHERE kind IN (1,35,44)")
            guard try oldest.step() else { throw InboxError.invalidSnapshot }
            journal.nextCleanup = oldest.isNull(0) ? nil : min(now, oldest.int(0)) + 30 * 86400
            journal.lastDelta = journal.bytes - oldBytes
            // A wrapped window can be identical to the previous one. Do not
            // let a repeated unsupported prefix hide a newly appended message.
            if rotating || newCandidate {
                try fillWindow(&journal)
            }
        }
        state.projectionJournal = journal
    }

    private struct ThreadReads: Codable {
        let remote: UInt32?
        let last: ConversationReadAttempt?
        let queued: ConversationReadAttempt?
        var empty: Bool { remote == nil && last == nil && queued == nil }
    }

    private func loadReadState(into state: inout InboxSnapshot, expected: Int) throws {
        let query = try prepare("SELECT thread,value FROM inbox_reads")
        var last: [String: ConversationReadAttempt] = [:]
        var queued: [String: ConversationReadAttempt] = [:]
        var remote: [String: UInt32] = [:]
        var count = 0
        while try query.step() {
            try Task.checkCancellation()
            let thread = try query.text(0)
            let row = try JSONDecoder().decode(ThreadReads.self, from: query.blob(1))
            guard !row.empty else { throw InboxError.invalidSnapshot }
            last[thread] = row.last
            queued[thread] = row.queued
            remote[thread] = row.remote
            count += 1
        }
        guard count == expected else { throw InboxError.invalidSnapshot }
        state.readAttempts = last.isEmpty ? nil : last
        state.queuedReads = queued.isEmpty ? nil : queued
        state.readCutoffs = remote.isEmpty ? nil : remote
    }

    /// Checkpoint v4: the per-thread outbox, remote watermark and durable
    /// submission result commit with the unread ledger, never in a side file.
    private func storeReadState(in state: inout InboxSnapshot) throws {
        var changed = state.changedReadThreads ?? []
        if state.sqliteReadCount == nil {
            changed.formUnion((state.readAttempts ?? [:]).keys)
            changed.formUnion((state.queuedReads ?? [:]).keys)
            changed.formUnion((state.readCutoffs ?? [:]).keys)
            guard !changed.isEmpty || state.projectionJournal?.parkedCount != nil else { return }
            try exec("CREATE TABLE inbox_reads(thread TEXT PRIMARY KEY, value BLOB NOT NULL) STRICT, WITHOUT ROWID")
            state.sqliteReadCount = 0
        }
        if !changed.isEmpty {
            let save = try prepare("""
                INSERT INTO inbox_reads(thread,value) VALUES(?,?)
                ON CONFLICT(thread) DO UPDATE SET value=excluded.value
                """)
            let remove = try prepare("DELETE FROM inbox_reads WHERE thread=?")
            for thread in changed {
                try Task.checkCancellation()
                let row = ThreadReads(remote: state.readCutoffs?[thread], last: state.readAttempts?[thread],
                                      queued: state.queuedReads?[thread])
                let stmt = row.empty ? remove : save
                try stmt.bind(thread, 1)
                if !row.empty { try stmt.bind(JSONEncoder().encode(row), 2) }
                try stmt.finish()
            }
            let check = try prepare("SELECT count(*) FROM inbox_reads")
            guard try check.step() else { throw InboxError.invalidSnapshot }
            state.sqliteReadCount = Int(check.int(0))
        }
        state.changedReadThreads = nil
        state.readCutoffs = nil
        state.readAttempts = nil
        state.queuedReads = nil
        state.version = 4
    }

    /// Same write transaction as the unread ledger, deferred packet and
    /// cursor. A failed write rolls back all four, including no-op results.
    private func storeReadReceipts(in state: inout InboxSnapshot) throws {
        guard let pending = state.remoteReadResults else { return }
        state.remoteReadResults = nil
        guard !pending.isEmpty else { return }
        try exec("""
            CREATE TABLE IF NOT EXISTS inbox_read_receipts(
                digest TEXT PRIMARY KEY CHECK(length(digest)=64),
                opcode INTEGER NOT NULL CHECK(opcode IN (1,2,5,7)), category TEXT NOT NULL,
                cutoff INTEGER NOT NULL CHECK(cutoff BETWEEN 0 AND 4294967295),
                outcome TEXT NOT NULL CHECK(outcome IN ('applied','excluded','hidden','missing','alreadyCovered','needsReview'))
            ) STRICT, WITHOUT ROWID
            """)
        let insert = try prepare("""
            INSERT INTO inbox_read_receipts(digest,opcode,category,cutoff,outcome) VALUES(?,?,?,?,?)
            """)
        for (key, result) in pending {
            try Task.checkCancellation()
            try insert.bind(key, 1)
            try insert.bind(Int64(result.op.rawValue), 2)
            try insert.bind(result.peer?.rawValue ?? "moments", 3)
            try insert.bind(Int64(result.time), 4)
            try insert.bind(result.outcome.rawValue, 5)
            try insert.finish()
        }
    }

    func ensureContactFences() throws {
        try exec("""
            CREATE TABLE IF NOT EXISTS contact_inflight_fences(
                peer TEXT PRIMARY KEY, batch TEXT NOT NULL
            ) STRICT, WITHOUT ROWID;
            """)
    }

    // A newer authoritative observation can commit after staging but before
    // recovery. Fence only that peer, not unrelated changes to the inbox.
    private func fenceStagedMemberships(_ peers: Set<String>) throws {
        guard !peers.isEmpty else { return }
        let exists = try prepare("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='contact_inflight'")
        guard try exists.step() else { return }
        let held = try prepare("SELECT batch FROM contact_inflight WHERE part=0")
        guard try held.step() else { return }
        let batch = try held.text(0)
        try ensureContactFences()
        let fence = try prepare("INSERT OR REPLACE INTO contact_inflight_fences(peer,batch) VALUES(?,?)")
        for peer in peers {
            try Task.checkCancellation()
            try fence.bind(peer, 1); try fence.bind(batch, 2); try fence.finish()
        }
    }

    func stagedContactBytes(prior: Data) throws -> (batch: String, bytes: Data)? {
        let rows = try prepare("SELECT part,total,batch,prior,digest,body FROM contact_inflight ORDER BY part")
        let expected = DirectoryReceipt.cursor(prior)
        var index = 0, total = 0, batch = "", digest = ""
        var bytes = Data()
        while try rows.step() {
            try Task.checkCancellation()
            if index == 0 {
                total = Int(rows.int(1)); batch = try rows.text(2); digest = try rows.text(4)
            }
            let part = try rows.blob(5)
            guard Int(rows.int(0)) == index, index < total, Int(rows.int(1)) == total,
                  try rows.text(2) == batch, try rows.text(3) == expected, try rows.text(4) == digest,
                  !part.isEmpty, part.count <= ContactChangePage.archiveChunkBytes,
                  bytes.count + part.count <= ContactChangePage.maximumBytes * 2
            else { throw InboxError.invalidSnapshot }
            bytes.append(part)
            index += 1
        }
        guard index > 0 else { return nil }
        guard index == total, digest == DirectoryReceipt.hash(bytes) else { throw InboxError.invalidSnapshot }
        return (batch, bytes)
    }

    /// ContactSync has its own cursor and cannot feed message projection.
    /// Keep individual unsupported packets outside the bounded page buffer.
    private func storeContacts(in state: inout InboxSnapshot) throws {
        guard var checkpoint = state.contactChanges else { return }
        guard !checkpoint.deferred.isEmpty || checkpoint.receipts != nil else {
            if checkpoint.archivedCount != nil { state.version = 5 }
            return
        }
        if checkpoint.archivedCount == nil {
            try exec("""
                CREATE TABLE IF NOT EXISTS contact_archive(
                    digest BLOB PRIMARY KEY CHECK(length(digest)=32),kind INTEGER NOT NULL,
                    outcome TEXT NOT NULL, payload BLOB NOT NULL
                ) STRICT, WITHOUT ROWID;
                CREATE INDEX IF NOT EXISTS contact_outcome ON contact_archive(outcome);
                CREATE TABLE IF NOT EXISTS contact_receipts(
                    digest TEXT PRIMARY KEY CHECK(length(digest)=64),outcome TEXT NOT NULL
                ) STRICT, WITHOUT ROWID;
                """)
        }
        let record = try prepare("INSERT INTO contact_receipts VALUES(?,?)")
        for (digest, outcome) in checkpoint.receipts ?? [:] {
            try Task.checkCancellation()
            try record.bind(digest, 1); try record.bind(outcome, 2); try record.finish()
        }
        let save = try prepare("INSERT INTO contact_archive VALUES(?,?,?,?) ON CONFLICT(digest) DO NOTHING RETURNING kind")
        var count = checkpoint.archivedCount ?? 0, ignored = checkpoint.ignoredCount ?? 0
        // Bound each chunk, not the total page. All chunks share one cursor
        // transaction, so a failure in the last one cannot publish a prefix.
        var start = 0
        while start < checkpoint.deferred.count {
            try Task.checkCancellation()
            var end = start, size = 0
            while end < checkpoint.deferred.count, end - start < ContactChangePage.archiveChunkCount {
                let bytes = checkpoint.deferred[end].payload.count
                guard size + bytes <= ContactChangePage.archiveChunkBytes else { break }
                end += 1
                size += bytes
            }
            guard end > start else { throw InboxError.invalidPayload }
            for command in checkpoint.deferred[start..<end] {
                let row = ArchivedDeferredCommand(kind: command.kind, payload: command.payload)
                let outcome = command.kind == 23 ? "ignored" : (command.kind == 5 ? "isolated" : "unsupported")
                try save.bind(row.digest, 1); try save.bind(Int64(command.kind), 2)
                try save.bind(outcome, 3); try save.bind(row.payload, 4)
                if try save.step() {
                    count += 1
                    if outcome == "ignored" { ignored += 1 }
                    try save.finish()
                } else { try save.reset() }
            }
            start = end
        }
        if let batch = checkpoint.completingBatch {
            let held = try prepare("SELECT batch,total,count(*) FROM contact_inflight GROUP BY batch,total")
            guard checkpoint.receipts?[batch] == "applied", try held.step(),
                  try held.text(0) == batch, held.int(1) == held.int(2), try !held.step()
            else { throw InboxError.invalidSnapshot }
            try exec("DELETE FROM contact_inflight; DELETE FROM contact_inflight_fences;")
            checkpoint.completingBatch = nil
        }
        checkpoint.archivedCount = count
        checkpoint.ignoredCount = ignored
        checkpoint.deferred = []
        checkpoint.receipts = nil
        state.contactChanges = checkpoint
        state.version = 5
    }

    // The contact queue and roster index are independent of message history.
    // Never decode all membership lists merely to open a conversation.
    private func loadDirectoryTables(into state: inout InboxSnapshot) throws {
        guard var tables = state.sqliteDirectory, (1...5).contains(tables.baseVersion),
              state.contactChanges?.pending.isEmpty != false, state.directory?.rosters.isEmpty != false,
              tables.pendingCount == 0 || state.contactChanges != nil,
              tables.roomCount == 0 || state.directory != nil else { throw InboxError.invalidSnapshot }
        let peers = try prepare("SELECT peer FROM contact_pending")
        while try peers.step() {
            try Task.checkCancellation()
            tables.savedPending.insert(try peers.text(0))
        }
        let index = try prepare("SELECT room,version FROM directory_rosters")
        var versions: [String: UInt32] = [:]
        while try index.step() {
            try Task.checkCancellation()
            guard let version = UInt32(exactly: index.int(1)) else { throw InboxError.invalidSnapshot }
            versions[try index.text(0)] = version
        }
        guard tables.savedPending.count == tables.pendingCount, versions.count == tables.roomCount
        else { throw InboxError.invalidSnapshot }
        tables.savedRooms = Set(versions.keys)
        state.directory?.storedRosterVersions = versions.isEmpty ? nil : versions
        state.contactChanges?.pending = tables.savedPending
        state.version = tables.baseVersion
        state.sqliteDirectory = tables
    }

    /// All deltas are applied after the generation check in the cursor transaction.
    private func storeDirectoryTables(in state: inout InboxSnapshot) throws -> [String: UInt32]? {
        let pending = state.contactChanges?.pending ?? []
        let dirty = state.directory?.rosters ?? [:]
        var versions = state.directory?.storedRosterVersions ?? [:]
        let previous = state.sqliteDirectory
        if previous == nil {
            guard versions.isEmpty else { throw InboxError.invalidSnapshot }
            guard !pending.isEmpty || !dirty.isEmpty else { return nil }
            try exec("""
                CREATE TABLE contact_pending(peer TEXT PRIMARY KEY) STRICT, WITHOUT ROWID;
                CREATE TABLE directory_rosters(room TEXT PRIMARY KEY, version INTEGER NOT NULL,
                    value BLOB NOT NULL) STRICT, WITHOUT ROWID;
                CREATE TABLE directory_members(room TEXT NOT NULL, peer TEXT NOT NULL,
                    PRIMARY KEY(room,peer)) STRICT, WITHOUT ROWID;
                CREATE INDEX directory_members_peer ON directory_members(peer,room);
                """)
        }
        let old = previous?.savedPending ?? []
        if old != pending {
            let remove = try prepare("DELETE FROM contact_pending WHERE peer=?")
            let insert = try prepare("INSERT INTO contact_pending VALUES(?)")
            for peer in old.subtracting(pending) {
                try Task.checkCancellation()
                try remove.bind(peer, 1); try remove.finish()
            }
            for peer in pending.subtracting(old) {
                try Task.checkCancellation()
                try insert.bind(peer, 1); try insert.finish()
            }
        }
        let deleted = (previous?.savedRooms ?? []).subtracting(versions.keys)
        if !deleted.isEmpty || !dirty.isEmpty {
            let clear = try prepare("DELETE FROM directory_members WHERE room=?")
            let remove = try prepare("DELETE FROM directory_rosters WHERE room=?")
            for room in deleted {
                try clear.bind(room, 1); try clear.finish()
                try remove.bind(room, 1); try remove.finish()
            }
            let save = try prepare("""
                INSERT INTO directory_rosters VALUES(?,?,?)
                ON CONFLICT(room) DO UPDATE SET version=excluded.version,value=excluded.value
                """)
            let member = try prepare("INSERT INTO directory_members VALUES(?,?)")
            for (room, roster) in dirty {
                guard roster.room == room, roster.validForStorage else { throw InboxError.invalidSnapshot }
                try clear.bind(room, 1); try clear.finish()
                try save.bind(room, 1); try save.bind(Int64(roster.version), 2)
                try save.bind(JSONEncoder().encode(roster), 3); try save.finish()
                for row in roster.members {
                    try Task.checkCancellation()
                    try member.bind(room, 1); try member.bind(row.id, 2); try member.finish()
                }
                versions[room] = roster.version
            }
        }
        state.sqliteDirectory = DirectoryTables(baseVersion: state.version, pendingCount: pending.count,
            roomCount: versions.count, savedPending: pending, savedRooms: Set(versions.keys))
        state.contactChanges?.pending = []
        state.directory?.rosters = [:]
        state.directory?.storedRosterVersions = nil
        state.version = 6
        return versions.isEmpty ? nil : versions
    }

    private struct PreferenceRow: Codable {
        let preference: ThreadPreferences
        let unmutedAt: Date?
    }

    private func loadInventory(into state: inout InboxSnapshot) throws {
        guard var inventory = state.sqliteInventory, (1...6).contains(inventory.baseVersion),
              DirectoryInventory.Rows(state).isEmpty else { throw InboxError.invalidSnapshot }
        var rows = DirectoryInventory.Rows()
        let ids = try prepare("SELECT category,peer FROM directory_identities")
        while try ids.step() {
            try Task.checkCancellation()
            guard let category = DirectoryInventory.Membership(rawValue: Int(ids.int(0))) else {
                throw InboxError.invalidSnapshot
            }
            rows.sets[category.rawValue].insert(try ids.text(1))
        }
        let decoder = JSONDecoder()
        let profiles = try prepare("SELECT peer,value FROM directory_profiles")
        while try profiles.step() {
            try Task.checkCancellation()
            let peer = try profiles.text(0)
            let profile = try decoder.decode(ContactProfile.self, from: profiles.blob(1))
            guard profile.id == peer else { throw InboxError.invalidSnapshot }
            rows.profiles[peer] = profile
        }
        let prefs = try prepare("SELECT peer,value FROM directory_preferences")
        while try prefs.step() {
            try Task.checkCancellation()
            let peer = try prefs.text(0)
            let record = try decoder.decode(PreferenceRow.self, from: prefs.blob(1))
            rows.preferences[peer] = record.preference
            rows.unmuted[peer] = record.unmutedAt
        }
        guard rows.counts == inventory.counts else { throw InboxError.invalidSnapshot }
        for category in DirectoryInventory.Membership.allCases {
            let values = rows.sets[category.rawValue]
            guard !values.isEmpty else { continue }
            switch category {
            case .identity: state.directory?.identities = values
            case .removed: state.directory?.removedContacts = values
            case .created: state.directory?.createdRooms = values
            case .departed: state.directory?.departedRooms = values
            }
        }
        state.directory?.contacts = rows.profiles
        if !rows.preferences.isEmpty { state.threadPreferences = rows.preferences }
        if !rows.unmuted.isEmpty { state.unmutedObservedAt = rows.unmuted }
        guard DirectoryInventory.Rows(state).counts == inventory.counts else { throw InboxError.invalidSnapshot }
        inventory.saved = rows
        state.sqliteInventory = inventory
        state.version = inventory.baseVersion
    }

    /// Separate current membership, historical profiles and scoped thread
    /// settings. Updating a profile must never restore a removed contact.
    private func storeInventory(in state: inout InboxSnapshot) throws {
        let rows = DirectoryInventory.Rows(state)
        if state.sqliteInventory == nil {
            guard !rows.isEmpty else { return }
            try exec("""
                CREATE TABLE directory_identities(
                    category INTEGER NOT NULL CHECK(category BETWEEN 0 AND 3),
                    peer TEXT NOT NULL, PRIMARY KEY(category,peer)
                ) STRICT, WITHOUT ROWID;
                CREATE TABLE directory_profiles(peer TEXT PRIMARY KEY,value BLOB NOT NULL) STRICT, WITHOUT ROWID;
                CREATE TABLE directory_preferences(peer TEXT PRIMARY KEY,value BLOB NOT NULL) STRICT, WITHOUT ROWID;
                """)
        }
        let old = state.sqliteInventory?.saved ?? .init()
        for category in DirectoryInventory.Membership.allCases {
            let key = category.rawValue
            let previous = old.sets[key], current = rows.sets[key]
            guard previous != current else { continue }
            let remove = try prepare("DELETE FROM directory_identities WHERE category=? AND peer=?")
            let insert = try prepare("INSERT INTO directory_identities VALUES(?,?)")
            for (statement, peers) in [(remove, previous.subtracting(current)), (insert, current.subtracting(previous))] {
                for peer in peers {
                    try Task.checkCancellation()
                    try statement.bind(Int64(key), 1); try statement.bind(peer, 2); try statement.finish()
                }
            }
        }
        let encoder = JSONEncoder()
        if old.profiles != rows.profiles {
            let remove = try prepare("DELETE FROM directory_profiles WHERE peer=?")
            let save = try prepare("""
                INSERT INTO directory_profiles VALUES(?,?) ON CONFLICT(peer) DO UPDATE SET value=excluded.value
                """)
            for peer in old.profiles.keys where rows.profiles[peer] == nil {
                try Task.checkCancellation()
                try remove.bind(peer, 1); try remove.finish()
            }
            for (peer, profile) in rows.profiles where old.profiles[peer] != profile {
                try Task.checkCancellation()
                guard peer == profile.id, DirectoryCache.validID(peer), profile.hasValidNames else {
                    throw InboxError.invalidSnapshot
                }
                try save.bind(peer, 1); try save.bind(encoder.encode(profile), 2); try save.finish()
            }
        }
        if old.preferences != rows.preferences || old.unmuted != rows.unmuted {
            let remove = try prepare("DELETE FROM directory_preferences WHERE peer=?")
            let save = try prepare("""
                INSERT INTO directory_preferences VALUES(?,?) ON CONFLICT(peer) DO UPDATE SET value=excluded.value
                """)
            for peer in old.preferences.keys where rows.preferences[peer] == nil {
                try Task.checkCancellation()
                try remove.bind(peer, 1); try remove.finish()
            }
            for (peer, preference) in rows.preferences where old.preferences[peer] != preference ||
                old.unmuted[peer] != rows.unmuted[peer] {
                try Task.checkCancellation()
                let record = PreferenceRow(preference: preference, unmutedAt: rows.unmuted[peer])
                try save.bind(peer, 1); try save.bind(encoder.encode(record), 2); try save.finish()
            }
        }
        state.sqliteInventory = DirectoryInventory(baseVersion: state.version, counts: rows.counts, saved: rows)
        // Preserve nil vs an explicitly empty collection across a restart.
        state.directory?.identities = []
        state.directory?.contacts = [:]
        if state.directory?.removedContacts != nil { state.directory?.removedContacts = [] }
        if state.directory?.createdRooms != nil { state.directory?.createdRooms = [] }
        if state.directory?.departedRooms != nil { state.directory?.departedRooms = [] }
        if state.threadPreferences != nil { state.threadPreferences = [:] }
        if state.unmutedObservedAt != nil { state.unmutedObservedAt = [:] }
        state.version = 7
    }

    func writeState(_ snapshot: InboxSnapshot, generation: Int64,
                    gallery: GalleryDelta = .init()) throws -> SQLiteInbox.Commit {
        var metadata = snapshot.metadata()
        metadata.cursor = []
        try storeDeferred(in: &metadata, generation: generation)
        try storeReadState(in: &metadata)
        try storeReadReceipts(in: &metadata)
        try storeContacts(in: &metadata)
        if let confirmed = metadata.confirmedMemberships {
            try fenceStagedMemberships(confirmed)
            metadata.confirmedMemberships = nil
        }
        let versions = try storeDirectoryTables(in: &metadata)
        try storeInventory(in: &metadata)
        // Fence media changes in the existing checkpoint write. A failed
        // post-commit cache update remains detectable across text/read commits.
        let prior = gallery.isEmpty ? nil : try galleryEpoch()
        let mediaUpdate = prior == nil ? "" : ",gallery_epoch=excluded.generation"
        let query = try prepare("""
            INSERT INTO inbox_state(singleton, account, generation, cursor, value) VALUES(1, ?, ?, ?, ?)
            ON CONFLICT(singleton) DO UPDATE SET generation=excluded.generation, cursor=excluded.cursor,
            value=excluded.value\(mediaUpdate)
            """)
        try query.bind(snapshot.account, 1)
        try query.bind(generation, 2)
        try query.bind(Data(snapshot.cursor), 3)
        try query.bind(JSONEncoder().encode(metadata), 4)
        try query.finish()
        return .init(generation: generation, previousGalleryEpoch: prior,
                     journal: metadata.projectionJournal, readCount: metadata.sqliteReadCount,
                     contactCheckpoint: metadata.contactChanges, directoryTables: metadata.sqliteDirectory,
                     inventory: metadata.sqliteInventory, rosterVersions: versions)
    }

    static func sortFields(_ row: ChatMessage) -> (String, Int64) {
        let voice = row.attachedVoice?.localPart
        return (row.timelineTie, Int64(voice?.index ?? 0))
    }

    private func timelineRowQuery() throws -> Statement {
        try prepare("""
            SELECT m.value,t.thread,t.message,t.service FROM messages m JOIN message_timeline t USING(thread,message)
            WHERE m.thread=? AND m.message=? AND (?=0 OR t.visible=1)
            """)
    }

    func timelineRow(_ key: MessageKey, visible: Bool) throws -> ChatMessage? {
        let query = try timelineRowQuery()
        try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
        try query.bind(Int64(visible ? 1 : 0), 3)
        return try query.step() ? indexedRow(query) : nil
    }

    func refreshedTimelineRows(_ previous: [ChatMessage], thread: String) throws -> [ChatMessage] {
        guard !previous.isEmpty else { return [] }
        let statement = try timelineRowQuery()
        let decoder = JSONDecoder()
        var result: [ChatMessage] = []
        result.reserveCapacity(previous.count)
        for row in previous {
            try Task.checkCancellation()
            guard row.threadID == thread else { throw InboxError.invalidPayload }
            try statement.bind(thread, 1); try statement.bind(row.id, 2)
            try statement.bind(Int64(1), 3)
            if try statement.step() {
                result.append(try indexedRow(statement, decoder: decoder))
            } else if row.attachedFile?.uploading == true {
                // An older visible window may not overlap the newest page.
                // Match the committed local position, not an arbitrary alias.
                let replacement = try prepare("""
                    SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
                    WHERE t.thread=? AND t.visible=1 AND t.stamp=? AND t.tie=? AND t.local=0
                    LIMIT 2
                    """)
                try replacement.bind(thread, 1); try replacement.bind(row.timestamp, 2)
                try replacement.bind(row.id, 3)
                if try replacement.step() {
                    let candidate = try indexedRow(replacement, decoder: decoder)
                    if candidate.uploadPosition == UploadPosition(id: row.id, timestamp: row.timestamp),
                       candidate.uploadSender == row.uploadSender, try !replacement.step() {
                        result.append(candidate)
                    }
                }
            }
            try statement.reset()
        }
        result.sort(by: DemoStore.messageBefore)
        return result
    }

    func timelineService(_ key: MessageKey) throws -> [ChatMessage] {
        let query = try prepare("""
            SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
            WHERE t.thread=? AND t.service=? ORDER BY m.position
            """)
        try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
        var rows: [ChatMessage] = []
        while try query.step() { rows.append(try indexedRow(query)) }
        return rows
    }

    func conversationBoundary(thread: String, account: String) throws -> ConversationReadBoundary? {
        // Read receipts use the authenticated packet time, not the retained
        // display time of an upload. Only replaced rows can differ.
        var newest: (boundary: ConversationReadBoundary, position: Int64)?
        func consider(_ statement: Statement) throws -> Bool {
            let message = try indexedRow(statement)
            guard !message.isSystemNotice, let time = UInt32(exactly: message.timestamp) else { return false }
            let boundary = ConversationReadBoundary(thread: thread, serverID: message.id, throughTime: time)
            guard boundary.valid(own: account) else { return false }
            let position = statement.int(4)
            if let prior = newest, (prior.boundary.throughTime, prior.position) >= (time, position) { return true }
            newest = (boundary, position)
            return true
        }
        let index = try prepare("SELECT 1 FROM sqlite_schema WHERE type='index' AND name='timeline_uploads'")
        if try index.step() {
            let uploads = try prepare("""
                SELECT m.value,t.thread,t.message,t.service,m.position FROM message_timeline t JOIN messages m USING(thread,message)
                WHERE t.thread=? AND t.local=0 AND t.tie<>t.message AND t.upload_stamp IS NOT NULL
                ORDER BY t.upload_stamp DESC,m.position DESC
                """)
            try uploads.bind(thread, 1)
            while try uploads.step() { if try consider(uploads) { break } }
        }
        let query = try prepare("""
            SELECT m.value,t.thread,t.message,t.service,m.position FROM message_timeline t JOIN messages m USING(thread,message)
            WHERE t.thread=? AND t.local=0 AND t.tie=t.message ORDER BY stamp DESC,m.position DESC
            """)
        try query.bind(thread, 1)
        while try query.step() {
            if try consider(query) { break }
        }
        return newest?.boundary
    }

    func page(thread: String, boundaryRow: ChatMessage?, newer: Bool, limit: Int) throws -> SQLiteInbox.Page {
        guard (1...120).contains(limit), boundaryRow?.threadID == thread || boundaryRow == nil else {
            throw InboxError.invalidPayload
        }
        let comparison = newer ? ">" : "<"
        let direction = newer ? "ASC" : "DESC"
        let boundary = boundaryRow == nil ? "" : " AND (stamp,tie,part,t.message)\(comparison)(?,?,?,?)"
        let query = try prepare("""
            SELECT m.value,t.thread,t.message,t.service FROM message_timeline t JOIN messages m USING(thread,message)
            WHERE t.thread=? AND t.visible=1\(boundary)
            ORDER BY stamp \(direction),tie \(direction),part \(direction),t.message \(direction) LIMIT ?
            """)
        try query.bind(thread, 1)
        if let row = boundaryRow {
            let fields = Self.sortFields(row)
            try query.bind(row.timelineTime, 2); try query.bind(fields.0, 3)
            try query.bind(fields.1, 4); try query.bind(row.id, 5)
        }
        try query.bind(Int64(limit + 1), boundaryRow == nil ? 2 : 6)
        var rows: [ChatMessage] = []
        var more = false
        while try query.step() {
            if rows.count == limit { more = true; break }
            rows.append(try indexedRow(query))
        }
        return .init(rows: newer ? rows : Array(rows.reversed()), hasOlder: more)
    }

    func indexRows(_ rows: [ChatMessage], recalled: Set<MessageKey>) throws {
        let query = try timelineInsert()
        for group in Dictionary(grouping: rows, by: \.threadID).values {
            let visible = Set(DemoStore.projectVisible(group, recalled: recalled).map(\.key))
            for row in group { try putIndex(row, visible: visible.contains(row.key), recalled: recalled.contains(row.serviceKey), into: query) }
        }
    }

    private func timelineInsert() throws -> Statement {
        try prepare("""
            INSERT INTO message_timeline(thread,message,service,stamp,tie,part,visible,local,pending)
            VALUES(?,?,?,?,?,?,?,?,?)
            ON CONFLICT(thread,message) DO UPDATE SET service=excluded.service, stamp=excluded.stamp,
            tie=excluded.tie, part=excluded.part, visible=excluded.visible, local=excluded.local,pending=excluded.pending
            """)
    }

    private func putIndex(_ row: ChatMessage, visible: Bool, recalled: Bool = false, into query: Statement) throws {
        let sort = Self.sortFields(row)
        var pending: Int64 = row.attachedVoice?.streamState == .pending ? 1 : 0
        if row.pendingCardPacket != nil { pending |= 2 }
        if row.delivery?.phase == .submitting { pending |= 4 }
        try query.bind(row.threadID, 1); try query.bind(row.id, 2)
        try query.bind(row.serviceKey.serverOrLocalID, 3); try query.bind(row.timelineTime, 4)
        try query.bind(sort.0, 5); try query.bind(sort.1, 6)
        try query.bind(Int64(visible ? 1 : 0), 7); try query.bind(Int64(row.isLocal ? 1 : 0), 8)
        try query.bind(recalled ? 0 : pending, 9); try query.finish()
        if row.uploadPosition != nil {
            // Sparse, additive index. Opening a chat must not decode every
            // completed file to recover its authenticated read boundary.
            let column = try prepare("SELECT 1 FROM pragma_table_info('message_timeline') WHERE name='upload_stamp'")
            if try !column.step() {
                try exec("ALTER TABLE message_timeline ADD COLUMN upload_stamp REAL")
            }
            try exec("CREATE INDEX IF NOT EXISTS timeline_uploads ON message_timeline(thread,upload_stamp DESC) WHERE upload_stamp IS NOT NULL")
            let stamp = try prepare("UPDATE message_timeline SET upload_stamp=? WHERE thread=? AND message=? AND upload_stamp IS NULL")
            try stamp.bind(row.timestamp, 1); try stamp.bind(row.threadID, 2); try stamp.bind(row.id, 3)
            try stamp.finish()
        }
    }

    func detachLegacyGallery() throws {
        // Build 143 triggers could break even a text upsert after loss of the cache.
        try exec("DROP TRIGGER IF EXISTS gallery_delete; DROP TRIGGER IF EXISTS gallery_replace;")
    }

    /// Installed lazily with the optional cache. Existing inboxes need no cold
    /// migration and plain messages do not write to any gallery table.
    func galleryEpoch() throws -> Int64? {
        guard try prepare("SELECT 1 FROM pragma_table_info('inbox_state') WHERE name='gallery_epoch'").step()
        else { return nil }
        let query = try prepare("SELECT gallery_epoch FROM inbox_state WHERE singleton=1")
        guard try query.step() else { throw InboxError.invalidSnapshot }
        return query.int(0)
    }

    func galleryCurrent(_ epoch: Int64) throws -> Bool {
        let tables = try prepare("""
            SELECT count(*) FROM sqlite_schema WHERE type='table'
            AND name IN ('gallery_threads','gallery_items','gallery_version')
            """)
        guard try tables.step(), tables.int(0) == 3,
              try prepare("SELECT 1 FROM pragma_table_info('gallery_threads') WHERE name='fingerprint'").step(),
              try prepare("SELECT 1 FROM pragma_table_info('gallery_items') WHERE name='segment'").step()
        else { return false }
        let version = try prepare("SELECT generation FROM gallery_version WHERE singleton=1")
        return try version.step() && version.int(0) == epoch
    }

    // Length-delimited keys, not message contents. Never bless a partial
    // or substituted membership set by recomputing its fingerprint on write.
    private func galleryFingerprint(_ members: Set<String>) -> Data {
        guard !members.isEmpty else { return Data(count: SHA256.Digest.byteCount) }
        var hash = SHA256()
        for id in members.sorted() {
            let bytes = Data(id.utf8)
            withUnsafeBytes(of: UInt64(bytes.count).bigEndian) { hash.update(bufferPointer: $0) }
            hash.update(data: bytes)
        }
        return Data(hash.finalize())
    }

    // A fixed-size vector of independent SHA-256 seals. Empty segments are
    // zeroes. A delta checks only touched segments; every read checks them all.
    private static var segmentCount: Int { 64 }

    private func gallerySegment(_ id: String) -> Int {
        SHA256.hash(data: Data(id.utf8)).withUnsafeBytes { Int($0[0]) % Self.segmentCount }
    }

    private func segmentRange(_ segment: Int) -> Range<Int> {
        let start = segment * SHA256.Digest.byteCount
        return start..<(start + SHA256.Digest.byteCount)
    }

    private func gallerySeal(_ groups: [Int: Set<String>]) throws -> Data {
        var seal = Data(count: Self.segmentCount * SHA256.Digest.byteCount)
        for (segment, members) in groups {
            try Task.checkCancellation()
            seal.replaceSubrange(segmentRange(segment), with: galleryFingerprint(members))
        }
        return seal
    }

    private func storedSeal(_ thread: String) throws -> (expected: Int64, bytes: Data)? {
        let check = try prepare("SELECT expected,fingerprint FROM gallery_threads WHERE thread=?")
        try check.bind(thread, 1)
        guard try check.step() else { return nil }
        let bytes = try check.blob(1)
        guard check.int(0) >= 0, bytes.count == Self.segmentCount * SHA256.Digest.byteCount
        else { throw InboxError.invalidSnapshot }
        return (check.int(0), bytes)
    }

    func galleryComplete(_ thread: String) throws -> Bool {
        guard let epoch = try galleryEpoch(), try galleryCurrent(epoch),
              let seal = try storedSeal(thread) else { return false }
        let rows = try prepare("SELECT segment,message FROM gallery_items WHERE thread=?")
        try rows.bind(thread, 1)
        var groups: [Int: Set<String>] = [:]
        var count: Int64 = 0
        while try rows.step() {
            try Task.checkCancellation()
            let id = try rows.text(1), segment = gallerySegment(id)
            guard rows.int(0) == segment else { return false }
            groups[segment, default: []].insert(id)
            count += 1
        }
        return try count == seal.expected && gallerySeal(groups) == seal.bytes
    }

    private func sealGallery(_ thread: String, expected: Int64, bytes: Data) throws {
        let mark = try prepare("INSERT OR REPLACE INTO gallery_threads(thread,expected,fingerprint) VALUES(?,?,?)")
        try mark.bind(thread, 1); try mark.bind(expected, 2)
        try mark.bind(bytes, 3); try mark.finish()
    }

    func installGallery(_ thread: String, entries: [ConversationMediaEntry]) throws {
        try Task.checkCancellation()
        try detachLegacyGallery()
        let epoch: Int64
        if let current = try galleryEpoch() {
            epoch = current
        } else {
            try exec("ALTER TABLE inbox_state ADD COLUMN gallery_epoch INTEGER NOT NULL DEFAULT 0")
            epoch = 0
        }
        if (try? galleryCurrent(epoch)) != true {
            // No checkpoint after a crash, old schema or interrupted cache write:
            // retire derived keys only. Unopened threads rebuild on demand.
            try exec("""
                DROP TABLE IF EXISTS gallery_version;
                DROP TABLE IF EXISTS gallery_items;
                DROP TABLE IF EXISTS gallery_threads;
                CREATE TABLE gallery_version(singleton INTEGER PRIMARY KEY, generation INTEGER NOT NULL);
                CREATE TABLE gallery_threads(
                    thread TEXT PRIMARY KEY, expected INTEGER NOT NULL, fingerprint BLOB NOT NULL
                ) WITHOUT ROWID;
                CREATE TABLE gallery_items(
                    thread TEXT NOT NULL, segment INTEGER NOT NULL, message TEXT NOT NULL,
                    PRIMARY KEY(thread,segment,message)
                ) WITHOUT ROWID;
                """)
            let version = try prepare("INSERT INTO gallery_version VALUES(1,?)")
            try version.bind(epoch, 1); try version.finish()
        }
        let clear = try prepare("DELETE FROM gallery_items WHERE thread=?")
        try clear.bind(thread, 1); try clear.finish()
        var groups: [Int: Set<String>] = [:]
        let insert = try prepare("INSERT INTO gallery_items(thread,segment,message) VALUES(?,?,?)")
        for entry in entries {
            try Task.checkCancellation()
            let id = entry.key.serverOrLocalID, segment = gallerySegment(id)
            groups[segment, default: []].insert(id)
            try insert.bind(thread, 1); try insert.bind(Int64(segment), 2); try insert.bind(id, 3)
            try insert.finish()
        }
        try sealGallery(thread, expected: Int64(entries.count), bytes: gallerySeal(groups))
    }

    /// Optional cache writes run *after* the inbox transaction commits. Never
    /// retry a successful receive, or publish an old delta over a newer index.
    func advanceGallery(account: String, commit: SQLiteInbox.Commit, changes: GalleryDelta) {
        guard let prior = commit.previousGalleryEpoch else { return }
        do {
            guard try galleryCurrent(prior) else { return }
            try transaction(writing: true) {
                try checkAccount(account)
                guard try galleryEpoch() == commit.generation, try galleryCurrent(prior) else { return }
                if let thread = changes.deletedThread {
                    for sql in ["DELETE FROM gallery_items WHERE thread=?", "DELETE FROM gallery_threads WHERE thread=?"] {
                        let remove = try prepare(sql)
                        try remove.bind(thread, 1); try remove.finish()
                    }
                }
                if !changes.keys.isEmpty {
                    let read = try prepare("SELECT message FROM gallery_items WHERE thread=? AND segment=?")
                    let remove = try prepare("DELETE FROM gallery_items WHERE thread=? AND segment=? AND message=?")
                    let add = try prepare("INSERT INTO gallery_items(thread,segment,message) VALUES(?,?,?)")
                    for (thread, keys) in Dictionary(grouping: changes.keys.keys, by: \.threadID) {
                        guard var seal = try storedSeal(thread) else { continue }
                        let segments = Dictionary(grouping: keys) { gallerySegment($0.serverOrLocalID) }
                        for (segment, updates) in segments {
                            let range = segmentRange(segment)
                            try read.bind(thread, 1); try read.bind(Int64(segment), 2)
                            var members = Set<String>()
                            while try read.step() {
                                try Task.checkCancellation()
                                members.insert(try read.text(0))
                            }
                            try read.reset()
                            guard galleryFingerprint(members) == seal.bytes[range] else { throw InboxError.invalidSnapshot }
                            let oldCount = members.count
                            for key in updates {
                                try Task.checkCancellation()
                                let id = key.serverOrLocalID, inserting = changes.keys[key] == true
                                if inserting {
                                    guard members.insert(id).inserted else { continue }
                                } else {
                                    guard members.remove(id) != nil else { continue }
                                }
                                let statement = inserting ? add : remove
                                try statement.bind(thread, 1); try statement.bind(Int64(segment), 2)
                                try statement.bind(id, 3); try statement.finish()
                            }
                            let (total, overflow) = seal.expected.addingReportingOverflow(Int64(members.count - oldCount))
                            guard !overflow, total >= 0 else { throw InboxError.invalidSnapshot }
                            seal.expected = total
                            seal.bytes.replaceSubrange(range, with: galleryFingerprint(members))
                        }
                        try sealGallery(thread, expected: seal.expected, bytes: seal.bytes)
                    }
                }
                let advance = try prepare("UPDATE gallery_version SET generation=? WHERE singleton=1")
                try advance.bind(commit.generation, 1); try advance.finish()
            }
        } catch {
            Logger(subsystem: "LiteTalk", category: "Gallery").warning("Index update deferred")
        }
    }

    func updateTimeline(_ keys: Set<MessageKey>, recalled: Set<MessageKey>, updateSearch: Bool = false, gallery: inout GalleryDelta) throws {
        guard !keys.isEmpty else { return }
        let query = try prepare("""
            SELECT m.value FROM message_timeline t JOIN messages m USING(thread,message)
            WHERE t.thread=? AND t.service=?
            """)
        let update = try timelineInsert()
        let writer = updateSearch ? try MessageSearchWriter(db: self) : nil
        for key in keys {
            try query.bind(key.threadID, 1); try query.bind(key.serverOrLocalID, 2)
            var group: [ChatMessage] = []
            while try query.step() { group.append(try row(query, 0)) }
            try query.reset()
            let visible = Set(DemoStore.projectVisible(group, recalled: recalled).map(\.key))
            for row in group {
                let isVisible = visible.contains(row.key)
                try putIndex(row, visible: isVisible, recalled: recalled.contains(row.serviceKey), into: update)
                if row.isGalleryCandidate {
                    gallery.keys[row.key] = isVisible && ConversationMediaEntry(
                        row: row, thread: row.threadID, recalled: recalled, allowChannels: true) != nil
                }
                try writer?.set(row, include: isVisible && !recalled.contains(row.serviceKey))
            }
        }
    }

    private func quoteInsert() throws -> Statement {
        try prepare("""
            INSERT INTO message_quotes(thread,message,target) VALUES(?,?,?)
            ON CONFLICT(thread,message) DO UPDATE SET target=excluded.target
            """)
    }

    private func putQuote(_ row: ChatMessage, into query: Statement, erase: Statement? = nil) throws {
        if let target = row.quoteServerID {
            try query.bind(row.threadID, 1); try query.bind(row.id, 2); try query.bind(target, 3)
            try query.finish()
        } else if let erase {
            try erase.bind(row.threadID, 1); try erase.bind(row.id, 2); try erase.finish()
        }
    }

    func backfillQuoteIndex() throws {
        let rows = try prepare("SELECT value FROM messages ORDER BY position")
        let quotes = try quoteInsert()
        while try rows.step() {
            try Task.checkCancellation()
            try putQuote(row(rows, 0), into: quotes)
        }
    }

    func resolveReadingRecords(_ records: [SQLiteInbox.LocalRecord]) throws -> [SQLiteInbox.LocalRecord] {
        guard !records.isEmpty, try prepare("SELECT 1 FROM sqlite_schema WHERE type='index' AND name='timeline_uploads'").step()
        else { return records }
        // The sparse upload index survives expiry of the transient recall aliases.
        let query = try prepare("""
            SELECT m.value,t.stamp FROM message_timeline t JOIN messages m USING(thread,message)
            WHERE t.thread=?1 AND t.tie=?2 AND t.upload_stamp IS NOT NULL AND t.visible=1 AND t.local=0
              AND NOT EXISTS(SELECT 1 FROM messages WHERE thread=?1 AND message=?2)
            LIMIT 2
            """)
        return try records.map { record in
            let old = try JSONDecoder().decode(MessageKey.self, from: record.value)
            guard old.threadID == record.key, ConversationReadingPositions.valid(old) else { throw InboxError.invalidSnapshot }
            try query.bind(old.threadID, 1); try query.bind(old.serverOrLocalID, 2)
            var resolved = record
            if try query.step() {
                let file = try row(query, 0)
                if file.replacedNoticeKey == old,
                   file.uploadPosition == UploadPosition(id: old.serverOrLocalID, timestamp: query.double(1)),
                   !file.isLocal, try !query.step() {
                    resolved = try .init(key: record.key, record: file.key)
                }
            }
            try query.reset()
            return resolved
        }
    }

    /// Retire only verified old upload keys in the same cursor transaction.
    func retireNotices(_ pairs: [MessageKey: MessageKey], search: Bool) throws -> [MessageKey: Int64] {
        guard !pairs.isEmpty else { return [:] }
        let hasReading = try hasLocalRecords(.reading)
        let anchor = hasReading ? try prepare("SELECT value FROM local_records WHERE collection='reading' AND id=?") : nil
        let move = hasReading ? try prepare("UPDATE local_records SET value=? WHERE collection='reading' AND id=?") : nil
        let remove = try prepare("DELETE FROM messages WHERE thread=? AND message=? RETURNING position")
        let index = try prepare("DELETE FROM message_timeline WHERE thread=? AND message=?")
        let quote = try prepare("DELETE FROM message_quotes WHERE thread=? AND message=?")
        let work = try hasMediaArrivals() ? prepare("DELETE FROM received_media_work WHERE thread=? AND message=?") : nil
        let writer = search ? try MessageSearchWriter(db: self) : nil
        var positions: [MessageKey: Int64] = [:]
        for (old, new) in pairs {
            guard old.threadID == new.threadID, old != new else { throw InboxError.invalidSnapshot }
            try remove.bind(old.threadID, 1); try remove.bind(old.serverOrLocalID, 2)
            guard try remove.step() else { throw InboxError.conflictingReplay }
            positions[new] = remove.int(0)
            try remove.finish()
            if let anchor, let move {
                try anchor.bind(old.threadID, 1)
                let saved = try anchor.step() ? try? JSONDecoder().decode(MessageKey.self, from: anchor.blob(0)) : nil
                try anchor.reset()
                if saved == old {
                    try move.bind(JSONEncoder().encode(new), 1)
                    try move.bind(old.threadID, 2)
                    try move.finish()
                }
            }
            for statement in [index, quote, work].compactMap({ $0 }) {
                try statement.bind(old.threadID, 1); try statement.bind(old.serverOrLocalID, 2)
                try statement.finish()
            }
            try writer?.remove(old)
        }
        return positions
    }

    func upsertChanges(_ rows: [ChatMessage], positions: [MessageKey: Int64] = [:]) throws -> Set<MessageKey> {
        let encoder = JSONEncoder()
        guard !rows.isEmpty else { return [] }
        let offset = try prepare("SELECT COALESCE(MAX(position),-1) FROM messages")
        guard try offset.step() else { throw InboxError.invalidSnapshot }
        var position = offset.int(0)
        try offset.reset()
        let query = try prepare("""
            INSERT INTO messages(thread,message,position,value) VALUES(?,?,?,?)
            ON CONFLICT(thread,message) DO UPDATE SET value=excluded.value
            """)
        let index = try timelineInsert()
        let quote = try quoteInsert()
        let erase = try prepare("DELETE FROM message_quotes WHERE thread=? AND message=?")
        var changed = Set<MessageKey>()
        for row in rows {
            guard position < Int64.max else { throw InboxError.overLimit }
            position += 1
            // Existing rows keep their positions. Use the true MAX again if
            // the operation updated an existing row rather than appended.
            try query.bind(row.threadID, 1); try query.bind(row.id, 2)
            try query.bind(positions[row.key] ?? position, 3); try query.bind(encoder.encode(row), 4)
            try query.finish()
            try putIndex(row, visible: false, into: index)
            try putQuote(row, into: quote, erase: erase)
            changed.insert(row.serviceKey)
            guard try offset.step() else { throw InboxError.invalidSnapshot }
            position = offset.int(0)
            try offset.reset()
        }
        return changed
    }

    @discardableResult
    func writeRows(_ rows: [ChatMessage], replacing previous: [ChatMessage], indexed: Bool = false, quotes: Bool = false, search: Bool = false) throws -> Set<MessageKey> {
        let encoder = JSONEncoder()
        guard !LocalMentionIndex.sharesRows(rows, previous) else { return [] }
        var affected = Set<MessageKey>()
        let timeline = indexed ? try timelineInsert() : nil
        let quote = quotes ? try quoteInsert() : nil
        let erase = quotes ? try prepare("DELETE FROM message_quotes WHERE thread=? AND message=?") : nil
        let writer = search ? try MessageSearchWriter(db: self) : nil
        // Keep existing position slots when updating/reordering a sparse history.
        // Appends must sort after the last physical slot, not after the row count.
        let maximum = try prepare("SELECT COALESCE(MAX(position),-1) FROM messages")
        guard try maximum.step() else { throw InboxError.invalidSnapshot }
        let last = maximum.int(0)
        try maximum.reset()
        var slots: [Int64] = []
        if last != Int64(previous.count) - 1 {
            let existing = try prepare("SELECT position FROM messages ORDER BY position")
            while try existing.step() { slots.append(existing.int(0)) }
            guard slots.count == previous.count else { throw InboxError.conflictingReplay }
        }
        func slot(_ offset: Int) throws -> Int64 {
            if slots.isEmpty { return Int64(offset) }
            if offset < slots.count { return slots[offset] }
            let (value, overflow) = last.addingReportingOverflow(Int64(offset - slots.count) + 1)
            guard !overflow else { throw InboxError.overLimit }
            return value
        }
        var old = [MessageKey: Int](minimumCapacity: previous.count)
        for (offset, row) in previous.enumerated() {
            old[row.key] = offset
        }
        let content = try prepare("""
            INSERT INTO messages(thread, message, position, value) VALUES(?, ?, ?, ?)
            ON CONFLICT(thread, message) DO UPDATE SET position=excluded.position, value=excluded.value
            """)
        let position = try prepare("UPDATE messages SET position=? WHERE thread=? AND message=?")
        for (offset, row) in rows.enumerated() {
            let prior = old.removeValue(forKey: row.key)
            if let before = prior, previous[before] == row {
                if before == offset { continue }
                try position.bind(slot(offset), 1)
                try position.bind(row.threadID, 2)
                try position.bind(row.id, 3)
                try position.finish()
            } else {
                try content.bind(row.threadID, 1)
                try content.bind(row.id, 2)
                try content.bind(slot(offset), 3)
                try content.bind(encoder.encode(row), 4)
                try content.finish()
                if let quote { try putQuote(row, into: quote, erase: erase) }
                if let timeline {
                    try putIndex(row, visible: false, into: timeline)
                    affected.insert(row.serviceKey)
                    if let prior { affected.insert(previous[prior].serviceKey) }
                }
            }
        }
        if !old.isEmpty {
            let remove = try prepare("DELETE FROM messages WHERE thread=? AND message=?")
            let removeIndex = indexed ? try prepare("DELETE FROM message_timeline WHERE thread=? AND message=?") : nil
            for (key, offset) in old {
                try writer?.remove(key)
                try remove.bind(key.threadID, 1)
                try remove.bind(key.serverOrLocalID, 2)
                try remove.finish()
                if let erase {
                    try erase.bind(key.threadID, 1); try erase.bind(key.serverOrLocalID, 2); try erase.finish()
                }
                if let removeIndex {
                    try removeIndex.bind(key.threadID, 1); try removeIndex.bind(key.serverOrLocalID, 2)
                    try removeIndex.finish()
                    affected.insert(previous[offset].serviceKey)
                }
            }
        }
        return affected
    }
}

/// Encode each scalar as an ASCII token and let FTS5 positions handle
/// substring phrases of any length, including one or two Han characters.
enum MessageSearchTokens {
    private static func normalized(_ input: String) -> String {
        input.precomposedStringWithCompatibilityMapping.folding(
            options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive],
            locale: Locale(identifier: "en_US_POSIX"))
    }

    private static func encode(_ input: String, limit: Int = .max) -> String {
        var result = ""
        var count = 0
        for scalar in normalized(input).unicodeScalars {
            if scalar.properties.isDefaultIgnorableCodePoint { continue }
            if count == limit { break }
            if count != 0 { result.append(" ") }
            result.append("u")
            result.append(String(scalar.value, radix: 36))
            count += 1
        }
        return result
    }

    static func fields(_ values: [String?]) -> String {
        var seen = Set<String>()
        return values.compactMap { $0 }.filter { seen.insert($0).inserted }
            .map { encode($0) }.filter { !$0.isEmpty }.joined(separator: " fieldboundary ")
    }

    static func phrase(_ input: String) -> String? {
        let tokens = encode(input, limit: 64)
        // Bind only a generated phrase: raw user punctuation never becomes
        // MATCH operators. The original query is rechecked on candidate rows.
        return tokens.isEmpty ? nil : "\"" + tokens + "\""
    }
}

private final class MessageSearchWriter {
    private let find: Statement
    private let insertID: Statement
    private let deleteID: Statement
    private let insertTokens: Statement
    private let deleteTokens: Statement

    init(db: Database) throws {
        find = try db.prepare("SELECT rowid FROM message_search_ids WHERE thread=? AND message=?")
        insertID = try db.prepare("INSERT INTO message_search_ids(thread,message) VALUES(?,?)")
        deleteID = try db.prepare("DELETE FROM message_search_ids WHERE rowid=?")
        insertTokens = try db.prepare("INSERT INTO message_search_fts(rowid,tokens) VALUES(?,?)")
        deleteTokens = try db.prepare("DELETE FROM message_search_fts WHERE rowid=?")
    }

    private func id(_ key: MessageKey) throws -> Int64? {
        try find.bind(key.threadID, 1); try find.bind(key.serverOrLocalID, 2)
        let result = try find.step() ? find.int(0) : nil
        try find.reset()
        return result
    }

    func remove(_ key: MessageKey) throws {
        guard let value = try id(key) else { return }
        try deleteTokens.bind(value, 1); try deleteTokens.finish()
        try deleteID.bind(value, 1); try deleteID.finish()
    }

    func removeThread(_ thread: String, in db: Database) throws {
        let query = try db.prepare("SELECT rowid FROM message_search_ids WHERE thread=?")
        try query.bind(thread, 1)
        var rowIDs: [Int64] = []
        while try query.step() {
            rowIDs.append(query.int(0))
        }
        for value in rowIDs {
            try deleteTokens.bind(value, 1); try deleteTokens.finish()
            try deleteID.bind(value, 1); try deleteID.finish()
        }
    }

    func set(_ row: ChatMessage, include: Bool) throws {
        guard include else { try remove(row.key); return }
        let tokens = MessageSearchTokens.fields(DemoStore.messageSearchFields(row, display: DemoStore.baseDisplayBody(row)))
        guard !tokens.isEmpty else { try remove(row.key); return }
        let value: Int64
        if let existing = try id(row.key) {
            value = existing
            try deleteTokens.bind(value, 1); try deleteTokens.finish()
        } else {
            try insertID.bind(row.threadID, 1); try insertID.bind(row.id, 2); try insertID.finish()
            guard let inserted = try id(row.key) else { throw InboxError.invalidSnapshot }
            value = inserted
        }
        try insertTokens.bind(value, 1); try insertTokens.bind(tokens, 2); try insertTokens.finish()
    }
}
