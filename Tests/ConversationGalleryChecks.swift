import CryptoKit
import Foundation
import SQLite3

private final class GalleryDisk: InboxPersistence {
    var bytes: Data?
    func load() throws -> Data? { bytes }
    func save(_ data: Data) throws { bytes = data }
}

@MainActor @main
private enum ConversationGalleryChecks {
    static func main() async throws {
        let disk = GalleryDisk()
        let store = DemoStore(liveAccount: "fixture_owner", disk: disk)
        let thread = "fixture_peer", other = "fixture_other"
        let evidence = Data([0x30])
        var image = row("1101", thread, at: 10)
        image.attachedImage = .init(variants: [.standard], protectedPacket: evidence)
        var video = row("1102", thread, at: 20, body: "视频")
        video.attachedVideo = .init(seconds: 12, copies: [.init(kind: .standard, byteCount: 3048)],
                                    protectedPacket: evidence)
        var channel = row("1103", thread, at: 30, body: "链接卡片")
        channel.attachedLink = .init(kind: .channels, title: nil, summary: "fixture post", url: nil,
                                    source: nil, durationSeconds: 19, channelsPacket: evidence)
        var cover = row("1104", thread, at: 40, body: "链接卡片")
        cover.attachedLink = .init(kind: .channels, title: nil, summary: "cover only", url: nil, source: nil,
                                  durationSeconds: 19, hasChannelsCover: true, channelsCoverPacket: evidence)
        var foreign = row(image.id, other, at: 15)
        foreign.attachedImage = image.attachedImage
        var unsupported = row("1105", thread, at: 50)
        unsupported.attachedImage = .init(variants: [], protectedPacket: nil)
        let plain = row("1106", thread, at: 12)

        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [1], hasMore: false,
                  messages: [video, foreign, channel, cover, image, unsupported, plain], deferred: [])
        }
        precondition(store.snapshot.cursor == [1], "fixture page was not validated")
        let entries = try await store.conversationGallery(in: thread, allowChannels: true)
        precondition(entries.map(\.key) == [image.key, video.key, channel.key])
        precondition(entries.map(\.kind) == [.image, .video, .channels])
        let noChannels = try await store.conversationGallery(in: thread, allowChannels: false)
        let others = try await store.conversationGallery(in: other, allowChannels: true)
        precondition(noChannels.map(\.key) == [image.key, video.key])
        precondition(others.map(\.key) == [foreign.key])
        precondition(store.conversationGalleryEntry(for: foreign.key, in: thread, allowChannels: true) == nil)
        precondition(store.conversationGalleryEntry(for: channel.key, in: thread, allowChannels: false) == nil)
        precondition(store.conversationGalleryEntry(for: channel.key, in: thread, allowChannels: true) == entries.last)
        let unread = store.unread(in: thread)
        precondition(unread > 0)
        _ = try await store.conversationGallery(in: thread, allowChannels: true)
        precondition(store.unread(in: thread) == unread)
        let local = ChatMessage(id: "local-pending", threadID: thread, body: "视频",
                                outgoing: true, timestamp: 17, attachedVideo: video.attachedVideo)
        precondition(ConversationMediaEntry(row: local, thread: thread, recalled: [], allowChannels: true) == nil)
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [], deferred: [], recalls: [video.serviceKey])
        }
        precondition(store.conversationGalleryEntry(for: video.key, in: thread, allowChannels: true) == nil)
        let remaining = try await store.conversationGallery(in: thread, allowChannels: true)
        precondition(remaining.map(\.key) == [image.key, channel.key])
        precondition(store.searchAnchor(channel.key, in: thread, history: store.history(thread)) == channel.key)
        let anotherAccount = DemoStore(liveAccount: "different_owner", disk: disk)
        let isolated = try await anotherAccount.conversationGallery(in: thread, allowChannels: true)
        precondition(isolated.isEmpty)

        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let liveDisk = DiskInbox(url: root.appendingPathComponent("gallery.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: liveDisk)
        var snapshot = InboxSnapshot(account: "fixture_owner")
        snapshot.cursor = [1]
        snapshot.messages = (1...4000).map { row(String($0 + 5000), other, at: Double($0)) }
        snapshot.messages += [video, foreign, channel, cover, image, unsupported, plain]
        try liveDisk.save(JSONEncoder().encode(snapshot))
        let live = await DemoStore.openLiveInbox(account: snapshot.account, disk: liveDisk, sqlite: db) { true }!
        let timeline = try await live.loadTimeline(thread, request: .latest)
        precondition(timeline.rows.count == 6 && live.snapshot.hasDeferredMessages)
        let all = try await live.conversationGallery(in: thread, allowChannels: true)
        let pair = try await live.conversationGallery(in: thread, allowChannels: false)
        precondition(all == entries && pair == noChannels && !live.snapshot.didReadDeferredMessages)
        let revision = live.galleryRevision(in: thread)
        await live.refreshLive(authorized: { true }) { _ in
            .init(cursor: [2], hasMore: false, messages: [], deferred: [], recalls: [video.serviceKey])
        }
        let single = try await live.conversationGallery(in: thread, allowChannels: false)
        precondition(revision != live.galleryRevision(in: thread) && single == [entries[0]])
        precondition(live.conversationGalleryEntry(for: video.key, in: thread, allowChannels: true) == nil)
        precondition(!live.snapshot.didReadDeferredMessages && live.unread(in: thread) == 0)
        try await indexChecks(root: root, image: image, video: video, pending: unsupported)
        for viewport in [CGSize(width: 390, height: 660), CGSize(width: 780, height: 250)] {
            func canvas(_ height: CGFloat, zoom: CGFloat = 1, pinch: CGFloat = 1, animated: Bool = false) -> ConversationPictureCanvas {
                .init(viewport: viewport, pixels: CGSize(width: 300, height: height),
                      animated: animated, zoom: zoom, pinch: pinch)
            }
            let normal = canvas(400), tall = canvas(1200)
            precondition(normal.canPage && normal.size == viewport && !normal.tallStill)
            precondition(tall.tallStill && tall.size.width == viewport.width && tall.size.height == viewport.width * 4)
            precondition(canvas(1200, animated: true).size == viewport)
            precondition(!canvas(400, zoom: 2).canPage && !canvas(400, pinch: 1.5).canPage)
            precondition(canvas(400, zoom: 3, pinch: 2).size.width == 4 * viewport.width)
            precondition(canvas(400, zoom: 1).canPage && canvas(400, zoom: 1).size == normal.size)
        }
        print("SQLite gallery checks passed: 4000 unrelated rows, 3/2/1 entries, recall, deferred history, rotation sizes and zoom.")
        precondition(anotherAccount.conversationGalleryEntry(for: image.key, in: thread, allowChannels: true) == nil)

        precondition(ConversationMediaEntry.swipe(horizontal: -48, vertical: 32) == .next)
        precondition(ConversationMediaEntry.swipe(horizontal: 72, vertical: -15) == .previous)
        precondition(ConversationMediaEntry.swipe(horizontal: 47, vertical: 0) == nil)
        precondition(ConversationMediaEntry.swipe(horizontal: 80, vertical: 70) == nil)
        print("Conversation gallery checks passed: chronological scope, eligible media, recalls, unread isolation, and swipe direction.")
    }

    private static func indexChecks(root: URL, image: ChatMessage, video: ChatMessage, pending: ChatMessage) async throws {
        let thread = image.threadID, account = "fixture_index"
        let disk = DiskInbox(url: root.appendingPathComponent("index.json"), liveCheckpoint: true)
        let db = SQLiteInbox(legacy: disk)
        var state = InboxSnapshot(account: account)
        state.cursor = [1]
        state.messages = (1...12_000).map { row(String(10_000 + $0), thread, at: Double($0)) }
        state.messages += [video, image, pending]
        try disk.save(JSONEncoder().encode(state))
        func open() async -> DemoStore {
            await DemoStore.openLiveInbox(account: account, disk: disk, sqlite: db) { true }!
        }
        let store = await open()
        var handle: OpaquePointer?
        precondition(sqlite3_open_v2(db.url.path, &handle, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(handle) }
        func sql(_ text: String) {
            precondition(sqlite3_exec(handle, text, nil, nil, nil) == SQLITE_OK)
        }
        func count(_ statement: String) -> Int32 {
            var query: OpaquePointer?
            defer { sqlite3_finalize(query) }
            precondition(sqlite3_prepare_v2(handle, statement, -1, &query, nil) == SQLITE_OK)
            precondition(sqlite3_step(query) == SQLITE_ROW)
            return sqlite3_column_int(query, 0)
        }
        // Simulate an unrelated undecodable row before the first backfill.
        sql("""
            CREATE TEMP TABLE intact_row AS SELECT value FROM messages WHERE message='10002';
            UPDATE messages SET value=X'7B' WHERE message='10002';
            """)
        let generation = try db.load(account: account, light: true).generation!
        // Simulate Build 144's count-only cache, including a missing key.
        sql("""
            CREATE TABLE gallery_version(singleton INTEGER PRIMARY KEY, generation INTEGER NOT NULL);
            INSERT INTO gallery_version SELECT singleton,generation FROM inbox_state;
            CREATE TABLE gallery_threads(thread TEXT PRIMARY KEY, expected INTEGER NOT NULL) WITHOUT ROWID;
            CREATE TABLE gallery_items(thread TEXT NOT NULL,message TEXT NOT NULL,PRIMARY KEY(thread,message)) WITHOUT ROWID;
            INSERT INTO gallery_threads VALUES('fixture_peer',1);
            INSERT INTO gallery_items VALUES('fixture_peer','1102');
            """)
        let cold = Task.detached {
            try db.gallery(thread: thread, allowChannels: false, recalled: [], account: account, generation: generation)
        }
        let first = try await store.conversationGallery(in: thread, allowChannels: true)
        let concurrent = try await cold.value
        precondition(first == concurrent && first.map(\.key) == [image.key, video.key])
        precondition(count("SELECT count(*) FROM gallery_items") == 2)
        precondition(count("SELECT count(*) FROM gallery_threads") == 1)
        precondition(count("SELECT count(*) FROM messages WHERE message='10002' AND value=X'7B'") == 1)
        let revision = store.galleryRevision(in: thread)
        sql("""
            CREATE TABLE gallery_writes(n INTEGER);
            INSERT INTO gallery_writes VALUES(0);
            CREATE TRIGGER observe_epoch AFTER UPDATE ON gallery_version
                BEGIN UPDATE gallery_writes SET n=n+1; END;
            CREATE TRIGGER observe_members AFTER INSERT ON gallery_items
                BEGIN UPDATE gallery_writes SET n=n+1; END;
            CREATE TRIGGER observe_remove AFTER DELETE ON gallery_items
                BEGIN UPDATE gallery_writes SET n=n+1; END;
            CREATE TRIGGER observe_seal AFTER INSERT ON gallery_threads
                BEGIN UPDATE gallery_writes SET n=n+1; END;
            """)
        let texts = (24001...24008).map { row(String($0), thread, at: Double($0)) }
        for (offset, message) in texts.enumerated() {
            await store.refreshLive(authorized: { true }) { _ in
                .init(cursor: [UInt8(10 + offset)], hasMore: false, messages: [message], deferred: [])
            }
        }
        precondition(store.snapshot.cursor == [17] && store.galleryRevision(in: thread) == revision)
        precondition(store.markRead(thread))
        await store.refreshLive(authorized: { true }) { _ in
            .init(cursor: [18], hasMore: false, messages: [], deferred: [], recalls: [texts[0].key])
        }
        precondition(store.isRecalled(texts[0].key))
        let afterTextRecall = store.galleryRevision(in: thread)
        let unchanged = try await store.conversationGallery(in: thread, allowChannels: true)
        precondition(unchanged == first && count("SELECT n FROM gallery_writes") == 0)
        precondition(count("SELECT gallery_epoch FROM inbox_state") == 0)
        precondition(!store.snapshot.didReadDeferredMessages)
        var enriched = pending
        enriched.attachedImage = image.attachedImage
        let page = SyncPage(cursor: [3], hasMore: false, messages: [enriched], deferred: [])
        sql("CREATE TRIGGER deny_gallery BEFORE UPDATE ON inbox_state BEGIN SELECT RAISE(ABORT,'stop'); END")
        await store.refreshLive(authorized: { true }) { _ in page }
        precondition(store.snapshot.cursor == [18] && store.galleryRevision(in: thread) == afterTextRecall)
        precondition(count("SELECT count(*) FROM gallery_items") == 2)
        sql("DROP TRIGGER deny_gallery")
        await store.refreshLive(authorized: { true }) { _ in page }
        precondition(store.snapshot.cursor == [3] && store.galleryRevision(in: thread) != afterTextRecall)
        precondition(count("SELECT count(*) FROM gallery_items") == 3 && count("SELECT n FROM gallery_writes") > 0)
        precondition(count("SELECT gallery_epoch FROM inbox_state") == count("SELECT generation FROM gallery_version"))
        do {
            _ = try db.gallery(thread: thread, allowChannels: true, recalled: [], account: account, generation: generation)
            preconditionFailure("stale gallery generation")
        } catch InboxError.conflictingReplay {}
        let reopened = await open()
        let next = try await reopened.conversationGallery(in: thread, allowChannels: true)
        precondition(next.map(\.key) == [image.key, video.key, pending.key])
        precondition(!reopened.snapshot.didReadDeferredMessages)
        // Same count, different IDs. An ordinary text row must not silently
        // displace an image; the repair should be reusable after restart.
        sql("UPDATE gallery_items SET message='24001' WHERE message='1101'")
        precondition(count("SELECT count(*) FROM gallery_items") == 3)
        let repaired = try await reopened.conversationGallery(in: thread, allowChannels: true)
        precondition(repaired == next && count("SELECT count(*) FROM gallery_items WHERE message='1101'") == 1)
        let writes = count("SELECT n FROM gallery_writes")
        let restoredStore = await open()
        let warm = try await restoredStore.conversationGallery(in: thread, allowChannels: true)
        precondition(warm == next && count("SELECT n FROM gallery_writes") == writes)
        print("Gallery fingerprint: legacy migration, equal-count repair and restart passed. Eight text commits, read and text recall wrote zero cache rows.")
        // Losing a member must not turn an incomplete hit into a permanent one.
        sql("DELETE FROM gallery_items WHERE message='1101'")
        let restored = try await reopened.conversationGallery(in: thread, allowChannels: true)
        precondition(restored == next && count("SELECT count(*) FROM gallery_items") == 3)

        // Roll back the entire auxiliary transaction, not just one statement.
        sql("CREATE TRIGGER fail_index BEFORE INSERT ON gallery_items BEGIN SELECT RAISE(ROLLBACK,'cache only'); END")
        var added = row("24009", thread, at: 24009)
        added.attachedImage = image.attachedImage
        let incoming = SyncPage(cursor: [4], hasMore: false, messages: [added], deferred: [])
        await reopened.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in incoming }
        let durable = try db.load(account: account, light: true)
        let receipts = try db.mediaArrivals(account: account)
        precondition(durable.snapshot?.cursor == [4] && receipts.map(\.key) == [added.key])
        precondition(reopened.picture(for: added.key) == added.attachedImage)
        precondition(count("SELECT count(*) FROM gallery_items") == 3)
        let afterFailure = await open()
        let fixed = try await afterFailure.conversationGallery(in: thread, allowChannels: true)
        precondition(fixed.map(\.key) == next.map(\.key) + [added.key])
        precondition(count("SELECT count(*) FROM gallery_items") == 4)
        let unread = afterFailure.unread(in: thread)
        await afterFailure.refreshLive(authorized: { true }, queueReceivedMedia: true) { _ in incoming }
        let replay = try db.mediaArrivals(account: account)
        precondition(replay == receipts && afterFailure.unread(in: thread) == unread)

        // A dangling Build 143 trigger used to block even a normal text upsert.
        sql("""
            CREATE TRIGGER gallery_replace AFTER UPDATE OF value ON messages BEGIN
                DELETE FROM gallery_items WHERE thread=OLD.thread AND message=OLD.message;
            END;
            DROP TABLE gallery_items;
            """)
        let text = row("24010", thread, at: 24010)
        await afterFailure.refreshLive(authorized: { true }) { _ in
            .init(cursor: [5], hasMore: false, messages: [text], deferred: [])
        }
        precondition(afterFailure.snapshot.cursor == [5] && count("SELECT count(*) FROM messages WHERE message='24010'") == 1)
        let rebuilt = try await afterFailure.conversationGallery(in: thread, allowChannels: true)
        precondition(rebuilt == fixed && count("SELECT count(*) FROM gallery_items") == 4)
        precondition(count("SELECT count(*) FROM messages WHERE message='10002' AND value=X'7B'") == 1)
        print("Gallery isolation: missing member, cache transaction rollback, durable cursor + media receipt, restart, replay and missing table passed.")
        // A same-segment substitution passes both the member count and segment
        // check. A subsequent write must not bless it by re-sealing the bad set.
        let segment = count("SELECT segment FROM gallery_items WHERE message='1101'")
        let ids = (24100...26000).lazy.map { String($0) }.filter { id in
            SHA256.hash(data: Data(id.utf8)).withUnsafeBytes { Int32($0[0]) % 64 == segment }
        }
        let pair = Array(ids.prefix(2))
        precondition(pair.count == 2)
        sql("UPDATE gallery_items SET message='\(pair[0])' WHERE message='1101'")
        var delta = row(pair[1], thread, at: 26001)
        delta.attachedImage = image.attachedImage
        let deltaPage = SyncPage(cursor: [6], hasMore: false, messages: [delta], deferred: [])
        await afterFailure.refreshLive(authorized: { true }) { _ in deltaPage }
        precondition(afterFailure.snapshot.cursor == [6])
        precondition(count("SELECT gallery_epoch FROM inbox_state") != count("SELECT generation FROM gallery_version"))
        let recovered = try await afterFailure.conversationGallery(in: thread, allowChannels: true)
        precondition(recovered.map(\.key) == fixed.map(\.key) + [delta.key])
        precondition(count("SELECT gallery_epoch FROM inbox_state") == count("SELECT generation FROM gallery_version"))
        let removed = Set(state.messages.map(\.key)).union(texts.map(\.key)).union([added.key, text.key, delta.key])
        // Gallery reads tolerate a bad row; deletion must not silently skip it.
        do {
            _ = try afterFailure.commitConversationDeletion(thread: thread)
            preconditionFailure("deleted a conversation with an undecodable record")
        } catch InboxError.invalidSnapshot {}
        precondition(count("SELECT count(*) FROM gallery_items") == 5)
        sql("UPDATE messages SET value=(SELECT value FROM intact_row) WHERE message='10002'")
        let deleted = try afterFailure.commitConversationDeletion(thread: thread)
        precondition(deleted == removed)
        precondition(count("SELECT count(*) FROM gallery_items") == 0)
        precondition(count("SELECT count(*) FROM gallery_threads") == 0)
        print("Gallery index: 12000 text rows, invalid row isolation, concurrent backfill, selective refresh, rollback, stale generation, reopen and deletion passed.")
    }

    private static func row(_ id: String, _ thread: String, at timestamp: TimeInterval, body: String = "fixture") -> ChatMessage {
        .init(id: id, threadID: thread, body: body, outgoing: false, timestamp: timestamp)
    }
}
