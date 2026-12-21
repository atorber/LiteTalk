package dev.agentwechat.litetalk.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import dev.agentwechat.litetalk.i18n.tr

/**
 * Blocking, app-private SQLite inbox. Call on Dispatchers.IO; returned JSON is detached.
 * One immutable account scope per instance. Transactions serialize writers across instances;
 * expectedCursor prevents an obsolete sync owner from committing over a newer checkpoint.
 * Close only after the owner has joined its IO work. Nothing in this class sends network requests.
 */
internal class MessageStore(
    context: Context,
    val account: String,
    databaseName: String = "inbox.sqlite3",
) : Closeable {
    init { require(account.isNotBlank()) { "Account is required" } }

    data class MessagePosition(val timestamp: Long, val id: String, val threadID: String = "")
    /** Newest first; use the final row's timestamp/id for the next exclusive before boundary. */
    data class MessagePage(val rows: List<JSONObject>, val hasOlder: Boolean)
    data class ConversationSummary(val threadID: String, val latest: JSONObject, val unreadCount: Int)
    data class JournalPage(val sequence: Long, val page: JSONObject)
    data class OutboxEntry(
        val operationID: String, val threadID: String, val clientID: Long, val createdAt: Long,
        val payload: JSONObject, val phase: String, val receipt: JSONObject?,
    )

    private val helper = Helper(context.applicationContext, databaseName)

    @Synchronized fun cursor(): JSONArray = readCursor(helper.readableDatabase)

    /** Throws on invalid JSON, failed disk writes or a stale expected cursor; no partial page survives. */
    @Synchronized fun applyPage(page: JSONObject, expectedCursor: JSONArray? = null) {
        // Freeze mutable caller JSON before entering SQLite.
        val frozen = JSONObject(page.toString())
        val next = validCursor(frozen.getJSONArray("cursor"))
        val expected = expectedCursor?.let(::validCursor)
        transaction { db ->
            val prior = readCursor(db).toString()
            check(expected == null || prior == expected) { "Stale sync cursor" }
            require(!frozen.optBoolean("hasMore") || (next != prior && next != "[]")) { "Sync cursor made no progress" }
            val recalls = frozen.optJSONArray("recalls") ?: JSONArray()
            for (i in 0 until recalls.length()) {
                val key = recalls.getJSONObject(i)
                val thread = requiredID(key, "threadID")
                val id = requiredID(key, "serverOrLocalID")
                db.execSQL("INSERT OR IGNORE INTO recalls(account,thread,id) VALUES(?,?,?)", arrayOf(account, thread, id))
                db.rawQuery("SELECT id,payload FROM messages WHERE account=? AND thread=? AND (id=? OR service_id=?)",
                    arrayOf(account, thread, id, id)).use { rows ->
                    val redactions = mutableListOf<Pair<String, JSONObject>>()
                    while (rows.moveToNext()) redactions += rows.getString(0) to redact(JSONObject(rows.getString(1)))
                    for ((messageID, row) in redactions) db.update("messages", messageValues(row, true),
                        "account=? AND thread=? AND id=?", arrayOf(account, thread, messageID))
                }
                redactQuotes(db, thread, id)
            }
            val rows = frozen.optJSONArray("messages") ?: JSONArray()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val thread = requiredID(row, "threadID")
                val id = requiredID(row, "id")
                require(row.has("timestamp") && row.getLong("timestamp") >= 0) { "Invalid message timestamp" }
                require(row.get("outgoing") is Boolean) { "Invalid message direction" }
                val recalled = isRecalled(db, thread, id) || isRecalled(db, thread, serviceID(row))
                val stored = if (recalled) redact(row) else row
                val quote = stored.optString("quoteServerID")
                if (quote.isNotEmpty() && isRecalled(db, thread, quote)) {
                    stored.remove("embeddedQuote"); stored.remove("forwardQuote")
                }
                check(db.insertWithOnConflict("messages", null, messageValues(stored, recalled), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
                    "Message write failed"
                }
            }
            val cutoffs = frozen.optJSONObject("readCutoffs") ?: JSONObject()
            for (thread in cutoffs.keys()) {
                require(thread.isNotBlank())
                mergeRead(db, thread, cutoffs.getLong(thread))
            }
            val removed = frozen.optJSONArray("contactRemovals") ?: JSONArray()
            for (i in 0 until removed.length()) {
                val thread = removed.getString(i)
                require(thread.isNotBlank())
                db.execSQL("INSERT OR IGNORE INTO contact_removals(account,thread) VALUES(?,?)", arrayOf(account, thread))
            }
            // Retain opaque deferred commands across pages, not just the last page.
            val deferred = frozen.optJSONArray("deferred") ?: JSONArray()
            for (i in 0 until deferred.length()) {
                val value = deferred.getJSONObject(i).toString()
                db.execSQL("INSERT OR IGNORE INTO deferred(account,payload) VALUES(?,?)", arrayOf(account, value))
            }
            // New-friend verifications arrive only inside sync pages. The opaque protected
            // packet (<=32 KiB, enforced by Rust) stays in this app-private database so that
            // accept / reject / reply can authorize exactly the received request later.
            val friendRows = frozen.optJSONArray("friendRequests") ?: JSONArray()
            for (i in 0 until friendRows.length()) {
                val row = friendRows.getJSONObject(i)
                val serverID = requiredID(row, "serverID")
                val peer = requiredID(row, "peer")
                val stamp = row.optLong("timestamp")
                require(stamp >= 0) { "Invalid friend request timestamp" }
                check(db.insertWithOnConflict("friend_requests", null,
                    values("server_id" to serverID, "peer" to peer, "stamp" to stamp, "payload" to row.toString()),
                    SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "Friend request write failed" }
            }
            // Event consumers may lag behind sync. Preserve nonempty event pages before advancing;
            // routine empty polling pages only update the cursor and cannot grow the journal.
            // Raw evidence can contain private media; callers must never expose journal pages as history.
            if (hasEvents(frozen)) db.insertOrThrow("sync_journal", null, values("payload" to frozen.toString()))
            check(db.insertWithOnConflict("state", null, values("cursor" to next), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
                "Cursor write failed"
            }
        }
    }

    @Synchronized fun messages(threadID: String, before: MessagePosition? = null, limit: Int = 50): MessagePage {
        require(threadID.isNotBlank())
        return queryMessages(threadID, before, limit, null)
    }

    /** Primary-key lookup of current retained content, including committed recall redaction. */
    @Synchronized fun message(threadID: String, id: String): JSONObject? {
        require(threadID.isNotBlank() && id.isNotBlank())
        return helper.readableDatabase.rawQuery(
            "SELECT payload FROM messages WHERE account=? AND thread=? AND id=?",
            arrayOf(account, threadID, id),
        ).use { rows -> if (rows.moveToFirst()) JSONObject(rows.getString(0)) else null }
    }

    /**
     * Refresh one previously loaded window in a single SQLite statement, including its oldest row
     * when the bounded newest-first result reaches that row.
     * Rebuild the displayed window from this result so recalls cannot survive in an old UI cache.
     * Callers should pass the oldest displayed position, not the beginning of the entire archive.
     */
    @Synchronized fun messagesThrough(threadID: String, oldest: MessagePosition, limit: Int = 1000): List<JSONObject> {
        require(threadID.isNotBlank() && oldest.timestamp >= 0 && oldest.id.isNotBlank())
        require(limit in 1..1000)
        require(oldest.threadID.isEmpty() || oldest.threadID == threadID) { "Message boundary belongs to another thread" }
        return helper.readableDatabase.rawQuery("""
            SELECT payload FROM messages WHERE account=? AND thread=?
              AND (stamp>? OR (stamp=? AND id>=?)) ORDER BY stamp DESC,id DESC LIMIT ?
        """.trimIndent(), arrayOf(account, threadID, oldest.timestamp.toString(), oldest.timestamp.toString(), oldest.id, limit.toString())).use { rows ->
            buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) }
        }
    }

    /** Literal, case-insensitive SQLite LIKE search of retained bodies. Recalled content is excluded. */
    @Synchronized fun search(query: String, threadID: String? = null, before: MessagePosition? = null, limit: Int = 50): MessagePage {
        require(query.isNotBlank())
        return queryMessages(threadID, before, limit, query)
    }

    @Synchronized fun conversations(limit: Int = 200): List<ConversationSummary> {
        require(limit in 1..1000)
        val db = helper.readableDatabase
        val result = mutableListOf<ConversationSummary>()
        // Correlated indexed lookup is supported on API 26 (no window functions required).
        db.rawQuery("""
            SELECT m.thread,m.payload,(SELECT COUNT(*) FROM messages u
              LEFT JOIN read_cutoffs r ON r.account=u.account AND r.thread=u.thread
              WHERE u.account=m.account AND u.thread=m.thread AND u.unread=1 AND u.recalled=0
                AND u.stamp>COALESCE(r.cutoff,0))
            FROM messages m WHERE m.account=? AND m.id=(SELECT n.id FROM messages n
              WHERE n.account=m.account AND n.thread=m.thread ORDER BY n.stamp DESC,n.id DESC LIMIT 1)
            ORDER BY m.stamp DESC,m.id DESC,m.thread ASC LIMIT ?
        """.trimIndent(), arrayOf(account, limit.toString())).use { rows ->
            while (rows.moveToNext()) result += ConversationSummary(rows.getString(0), JSONObject(rows.getString(1)), rows.getInt(2))
        }
        return result
    }

    @Synchronized fun markRead(threadID: String, cutoff: Long) {
        require(threadID.isNotBlank())
        transaction { mergeRead(it, threadID, cutoff) }
    }

    /**
     * Admit only identities from a successful authenticated host directory response.
     * Never call for an arbitrary typed/tapped ID. Remembering a peer cannot clear a removal.
     */
    @Synchronized fun rememberPeers(peers: List<String>) {
        val frozen = peers.toList()
        require(frozen.all { it.isNotBlank() }) { "Invalid peer identity" }
        transaction { db ->
            for (peer in frozen.distinct()) {
                if (peer != account) db.execSQL("INSERT OR IGNORE INTO known_peers(account,thread) VALUES(?,?)", arrayOf(account, peer))
            }
        }
    }

    /** False for unknown threads or any retained contact removal; replay or directory refresh cannot clear it. */
    @Synchronized fun canMessage(threadID: String): Boolean = threadID.isNotBlank() && threadID != account &&
        helper.readableDatabase.rawQuery("""
            SELECT 1 WHERE (EXISTS(SELECT 1 FROM messages WHERE account=? AND thread=?)
              OR EXISTS(SELECT 1 FROM known_peers WHERE account=? AND thread=?))
              AND NOT EXISTS(SELECT 1 FROM contact_removals WHERE account=? AND thread=?) LIMIT 1
        """.trimIndent(), arrayOf(account, threadID, account, threadID, account, threadID)).use { it.moveToFirst() }

    /** Consumer checkpoint is caller-owned. Journal is intentionally retained until an event consumer exists. */
    @Synchronized fun journal(afterSequence: Long = 0, limit: Int = 100): List<JournalPage> {
        require(afterSequence >= 0 && limit in 1..500)
        return helper.readableDatabase.rawQuery(
            "SELECT sequence,payload FROM sync_journal WHERE account=? AND sequence>? ORDER BY sequence LIMIT ?",
            arrayOf(account, afterSequence.toString(), limit.toString()),
        ).use { rows -> buildList { while (rows.moveToNext()) add(JournalPage(rows.getLong(0), JSONObject(rows.getString(1)))) } }
    }

    @Synchronized fun readCutoff(threadID: String): Long = helper.readableDatabase.rawQuery(
        "SELECT cutoff FROM read_cutoffs WHERE account=? AND thread=?", arrayOf(account, threadID),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0 }

    @Synchronized fun deferredCommands(): List<JSONObject> = helper.readableDatabase.rawQuery(
        "SELECT payload FROM deferred WHERE account=? ORDER BY rowid", arrayOf(account),
    ).use { rows -> buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) } }

    /** New-friend verifications persisted from sync pages, newest first. Never exposed as history. */
    @Synchronized fun friendRequests(limit: Int = 200): List<JSONObject> {
        require(limit in 1..512)
        return helper.readableDatabase.rawQuery(
            "SELECT payload FROM friend_requests WHERE account=? ORDER BY stamp DESC, server_id DESC LIMIT ?",
            arrayOf(account, limit.toString()),
        ).use { rows -> buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) } }
    }

    /** Local only: drops one row once its verification reached a terminal outcome. */
    @Synchronized fun removeFriendRequest(serverID: String) {
        require(serverID.isNotBlank())
        helper.writableDatabase.delete("friend_requests", "account=? AND server_id=?", arrayOf(account, serverID))
    }

    /** Persist before requesting a send. A duplicate operation must describe exactly the same work. */
    @Synchronized fun enqueue(operationID: String, threadID: String, clientID: Long, createdAt: Long, payload: JSONObject) {
        require(operationID.isNotBlank() && threadID.isNotBlank() && clientID in 1..0xffff_ffffL && createdAt > 0)
        val encoded = payload.toString()
        transaction { db ->
            db.rawQuery("SELECT thread,client_id,created_at,payload FROM outbox WHERE account=? AND operation_id=?",
                arrayOf(account, operationID)).use { rows ->
                if (rows.moveToFirst()) {
                    check(rows.getString(0) == threadID && rows.getLong(1) == clientID && rows.getLong(2) == createdAt && rows.getString(3) == encoded) {
                        "Conflicting outbox operation"
                    }
                } else db.insertOrThrow("outbox", null, values("operation_id" to operationID, "thread" to threadID,
                    "client_id" to clientID, "created_at" to createdAt, "payload" to encoded, "phase" to "queued"))
            }
        }
    }

    /** Only explicit queued work can begin once. Startup must recover submitting work for review. */
    @Synchronized fun begin(operationID: String): Boolean = helper.writableDatabase.update("outbox",
        ContentValues().apply { put("phase", "submitting") },
        "account=? AND operation_id=? AND phase='queued'", arrayOf(account, operationID)) == 1

    @Synchronized fun settle(operationID: String, phase: String, receipt: JSONObject? = null) {
        require(phase in setOf("accepted", "rejected", "not_submitted", "needs_review"))
        val update = ContentValues().apply { put("phase", phase); put("receipt", receipt?.toString()) }
        val source = if (phase == "not_submitted") "phase IN ('queued','submitting')" else "phase='submitting'"
        check(helper.writableDatabase.update("outbox", update,
            "account=? AND operation_id=? AND $source", arrayOf(account, operationID)) == 1) { "Outbox operation cannot settle from its current phase" }
    }

    /** On startup, retire unsubmitted work and quarantine uncertain attempts; never resume sending. */
    @Synchronized fun recoverOutbox(): Int = transaction { db ->
        val queued = db.update("outbox", ContentValues().apply { put("phase", "not_submitted") },
            "account=? AND phase='queued'", arrayOf(account))
        val submitting = db.update("outbox", ContentValues().apply { put("phase", "needs_review") },
            "account=? AND phase='submitting'", arrayOf(account))
        queued + submitting
    }

    @Synchronized fun outbox(): List<OutboxEntry> = helper.readableDatabase.rawQuery(
        "SELECT operation_id,thread,client_id,created_at,payload,phase,receipt FROM outbox WHERE account=? ORDER BY created_at,operation_id", arrayOf(account),
    ).use { rows -> buildList {
        while (rows.moveToNext()) add(OutboxEntry(rows.getString(0), rows.getString(1), rows.getLong(2), rows.getLong(3),
            JSONObject(rows.getString(4)), rows.getString(5), if (rows.isNull(6)) null else JSONObject(rows.getString(6))))
    } }

    /** Newest first display window. All settled history remains retained in SQLite. */
    @Synchronized fun outbox(threadID: String, limit: Int = 100): List<OutboxEntry> {
        require(threadID.isNotBlank() && limit in 1..500)
        return helper.readableDatabase.rawQuery(
            "SELECT operation_id,thread,client_id,created_at,payload,phase,receipt FROM outbox WHERE account=? AND thread=? ORDER BY created_at DESC,operation_id DESC LIMIT ?",
            arrayOf(account, threadID, limit.toString()),
        ).use { rows -> buildList {
            while (rows.moveToNext()) add(OutboxEntry(rows.getString(0), rows.getString(1), rows.getLong(2), rows.getLong(3),
                JSONObject(rows.getString(4)), rows.getString(5), if (rows.isNull(6)) null else JSONObject(rows.getString(6))))
        } }
    }

    @Synchronized fun saveDraft(threadID: String, text: String) {
        require(threadID.isNotBlank())
        check(helper.writableDatabase.insertWithOnConflict("drafts", null, values("thread" to threadID, "body" to text), SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
            "Draft write failed"
        }
    }

    @Synchronized fun draft(threadID: String): String = helper.readableDatabase.rawQuery(
        "SELECT body FROM drafts WHERE account=? AND thread=?", arrayOf(account, threadID),
    ).use { if (it.moveToFirst()) it.getString(0) else "" }

    @Synchronized fun allDrafts(): Map<String, String> = helper.readableDatabase.rawQuery(
        "SELECT thread, body FROM drafts WHERE account=? AND TRIM(body)!=''",
        arrayOf(account),
    ).use { rows ->
        buildMap {
            while (rows.moveToNext()) put(rows.getString(0), rows.getString(1))
        }
    }

    /**
     * 销毁私密会话的本机副本：删除该会话 `stamp<=through` 的消息行、全部撤回标记，
     * 以及同一水位之前入队的出站条目（在途条目由 Rust 侧自行收尾）。返回删除的消息行数。
     */
    @Synchronized fun destroyThreadMessages(threadID: String, through: Long): Int {
        require(threadID.isNotBlank())
        require(through >= 0)
        return transaction { db ->
            val removed = db.delete(
                "messages", "account=? AND thread=? AND stamp<=?",
                arrayOf(account, threadID, through.toString()),
            )
            db.delete("recalls", "account=? AND thread=?", arrayOf(account, threadID))
            db.delete(
                "outbox", "account=? AND thread=? AND created_at<=?",
                arrayOf(account, threadID, through.toString()),
            )
            removed
        }
    }

    @Synchronized override fun close() = helper.close()

    /**
     * Moments interactions ledger: one opaque blob per account (interaction list, unread ids,
     * read watermark and the moments sync key). The ledger advances only together with the
     * inbox sync cursor, in one SQLite transaction, so a crashed merge cannot half-apply.
     * Blob size is capped at 2 MiB; callers keep the list trimmed to <=300 entries.
     */
    @Synchronized fun loadMomentsLedger(): ByteArray? = helper.readableDatabase.rawQuery(
        "SELECT value FROM moments_interactions WHERE account=?", arrayOf(account),
    ).use { if (it.moveToFirst()) it.getBlob(0) else null }

    /** Atomic ledger commit gated on the current moments sync key. */
    /**
     * Atomic ledger commit gated on the ledger blob the caller last read or wrote (optimistic
     * concurrency): a stale caller never overwrites a newer ledger, it fails with a check error.
     */
    @Synchronized fun commitMomentsLedger(expectedPrior: ByteArray?, value: ByteArray) {
        require(value.size <= 2 * 1024 * 1024) { "Moments ledger too large" }
        transaction { db ->
            val prior = db.rawQuery("SELECT value FROM moments_interactions WHERE account=?", arrayOf(account)).use { rows ->
                if (rows.moveToFirst()) rows.getBlob(0) else null
            }
            check(prior.contentEquals(expectedPrior)) { "Stale moments ledger" }
            db.insertWithOnConflict("moments_interactions", null,
                values("value" to value), SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun queryMessages(thread: String?, before: MessagePosition?, limit: Int, search: String?): MessagePage {
        require(limit in 1..500)
        val where = StringBuilder("account=?")
        val args = mutableListOf(account)
        if (thread != null) { where.append(" AND thread=?"); args += thread }
        if (search != null) {
            where.append(" AND recalled=0 AND body LIKE ? ESCAPE '\\'")
            args += "%" + search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        }
        if (before != null) {
            where.append(" AND (stamp<? OR (stamp=? AND (id<? OR (id=? AND thread>?))))")
            args += listOf(before.timestamp.toString(), before.timestamp.toString(), before.id, before.id, if (thread != null) thread else before.threadID)
        }
        args += (limit + 1).toString()
        val found = helper.readableDatabase.rawQuery("SELECT payload FROM messages WHERE $where ORDER BY stamp DESC,id DESC,thread ASC LIMIT ?", args.toTypedArray()).use { rows ->
            buildList { while (rows.moveToNext()) add(JSONObject(rows.getString(0))) }
        }
        return MessagePage(found.take(limit), found.size > limit)
    }

    private fun readCursor(db: SQLiteDatabase): JSONArray = db.rawQuery("SELECT cursor FROM state WHERE account=?", arrayOf(account)).use {
        if (it.moveToFirst()) JSONArray(it.getString(0)) else JSONArray()
    }

    private fun mergeRead(db: SQLiteDatabase, thread: String, cutoff: Long) {
        require(cutoff in 1..0xffff_ffffL) { "Invalid read cutoff" }
        db.execSQL("INSERT OR IGNORE INTO read_cutoffs(account,thread,cutoff) VALUES(?,?,?)", arrayOf<Any>(account, thread, cutoff))
        db.execSQL("UPDATE read_cutoffs SET cutoff=MAX(cutoff,?) WHERE account=? AND thread=?", arrayOf<Any>(cutoff, account, thread))
    }

    private fun isRecalled(db: SQLiteDatabase, thread: String, id: String): Boolean = db.rawQuery(
        "SELECT 1 FROM recalls WHERE account=? AND thread=? AND id=?", arrayOf(account, thread, id),
    ).use { it.moveToFirst() }

    private fun redactQuotes(db: SQLiteDatabase, thread: String, id: String) {
        db.rawQuery("SELECT id,payload FROM messages WHERE account=? AND thread=? AND quote_id=?", arrayOf(account, thread, id)).use { rows ->
            val changes = mutableListOf<Pair<String, String>>()
            while (rows.moveToNext()) {
                val row = JSONObject(rows.getString(1))
                row.remove("embeddedQuote"); row.remove("forwardQuote")
                changes += rows.getString(0) to row.toString()
            }
            for ((message, payload) in changes) db.update("messages", ContentValues().apply { put("payload", payload) },
                "account=? AND thread=? AND id=?", arrayOf(account, thread, message))
        }
    }

    private fun messageValues(row: JSONObject, recalled: Boolean): ContentValues = values(
        "thread" to row.getString("threadID"), "id" to row.getString("id"), "service_id" to serviceID(row),
        "stamp" to row.getLong("timestamp"), "body" to row.optString("body"), "payload" to row.toString(),
        "recalled" to if (recalled) 1 else 0, "quote_id" to row.optString("quoteServerID"),
        "unread" to if (!recalled && !row.getBoolean("outgoing") && row.optBoolean("countsAsUnread", true) &&
            !row.has("systemNoticeType") && !row.has("patNotice")) 1 else 0,
    )

    private fun values(vararg fields: Pair<String, Any>): ContentValues = ContentValues().apply {
        put("account", account)
        for ((key, value) in fields) when (value) {
            is Long -> put(key, value)
            is Int -> put(key, value)
            is String -> put(key, value)
            is ByteArray -> put(key, value)
            else -> error("Unsupported SQLite value")
        }
    }

    private fun <T> transaction(body: (SQLiteDatabase) -> T): T {
        val db = helper.writableDatabase
        db.beginTransaction()
        try { val result = body(db); db.setTransactionSuccessful(); return result }
        finally { db.endTransaction() }
    }

    private class Helper(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 4) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE state(account TEXT PRIMARY KEY,cursor TEXT NOT NULL)")
            db.execSQL("CREATE TABLE messages(account TEXT NOT NULL,thread TEXT NOT NULL,id TEXT NOT NULL,service_id TEXT NOT NULL,stamp INTEGER NOT NULL,body TEXT NOT NULL,payload TEXT NOT NULL,recalled INTEGER NOT NULL,unread INTEGER NOT NULL,quote_id TEXT NOT NULL,PRIMARY KEY(account,thread,id))")
            db.execSQL("CREATE INDEX message_timeline ON messages(account,thread,stamp DESC,id DESC)")
            db.execSQL("CREATE INDEX message_search_order ON messages(account,stamp DESC,id DESC,thread ASC)")
            db.execSQL("CREATE INDEX message_service ON messages(account,thread,service_id)")
            db.execSQL("CREATE INDEX message_quote ON messages(account,thread,quote_id)")
            db.execSQL("CREATE TABLE recalls(account TEXT NOT NULL,thread TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(account,thread,id))")
            db.execSQL("CREATE TABLE read_cutoffs(account TEXT NOT NULL,thread TEXT NOT NULL,cutoff INTEGER NOT NULL,PRIMARY KEY(account,thread))")
            db.execSQL("CREATE TABLE deferred(account TEXT NOT NULL,payload TEXT NOT NULL,UNIQUE(account,payload))")
            db.execSQL("CREATE TABLE contact_removals(account TEXT NOT NULL,thread TEXT NOT NULL,PRIMARY KEY(account,thread))")
            db.execSQL("CREATE TABLE sync_journal(sequence INTEGER PRIMARY KEY AUTOINCREMENT,account TEXT NOT NULL,payload TEXT NOT NULL)")
            db.execSQL("CREATE INDEX sync_journal_account ON sync_journal(account,sequence)")
            db.execSQL("CREATE TABLE drafts(account TEXT NOT NULL,thread TEXT NOT NULL,body TEXT NOT NULL,PRIMARY KEY(account,thread))")
            db.execSQL("CREATE TABLE outbox(account TEXT NOT NULL,operation_id TEXT NOT NULL,thread TEXT NOT NULL,client_id INTEGER NOT NULL,created_at INTEGER NOT NULL,payload TEXT NOT NULL,phase TEXT NOT NULL,receipt TEXT,PRIMARY KEY(account,operation_id),UNIQUE(account,client_id))")
            db.execSQL("CREATE TABLE moments_interactions(account TEXT PRIMARY KEY,value BLOB NOT NULL)")
            createKnownPeers(db)
            db.execSQL("CREATE TABLE friend_requests(account TEXT NOT NULL,server_id TEXT NOT NULL,peer TEXT NOT NULL,stamp INTEGER NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(account,server_id))")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion >= 1 && newVersion == 4) { "Unsupported inbox schema upgrade" }
            // SQLiteOpenHelper wraps schema migration in a transaction; no existing table is replaced.
            if (oldVersion < 2) createKnownPeers(db)
            if (oldVersion < 3) db.execSQL("CREATE TABLE IF NOT EXISTS moments_interactions(account TEXT PRIMARY KEY,value BLOB NOT NULL)")
            if (oldVersion < 4) db.execSQL("CREATE TABLE IF NOT EXISTS friend_requests(account TEXT NOT NULL,server_id TEXT NOT NULL,peer TEXT NOT NULL,stamp INTEGER NOT NULL,payload TEXT NOT NULL,PRIMARY KEY(account,server_id))")
        }
        private fun createKnownPeers(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE known_peers(account TEXT NOT NULL,thread TEXT NOT NULL,PRIMARY KEY(account,thread))")
        }
    }

    private companion object {
        fun hasEvents(page: JSONObject): Boolean = page.keys().asSequence().any { key ->
            when (key) {
                "cursor", "hasMore" -> false
                "stickerLibraryChanged" -> page.optBoolean(key)
                else -> when (val value = page.get(key)) {
                    is JSONArray -> value.length() > 0
                    is JSONObject -> value.length() > 0
                    JSONObject.NULL -> false
                    // Preserve unknown scalar fields even if false/zero: their semantics may matter.
                    else -> true
                }
            }
        }
        fun requiredID(row: JSONObject, key: String): String = row.getString(key).also { require(it.isNotBlank()) { "Missing $key" } }
        fun serviceID(row: JSONObject): String = row.optJSONObject("delivery")?.optString("serverID")?.takeIf { it.isNotBlank() } ?: row.getString("id")
        fun validCursor(cursor: JSONArray): String {
            require(cursor.length() <= 4096) { "Cursor too large" }
            val normalized = JSONArray()
            for (i in 0 until cursor.length()) {
                val value = cursor.get(i)
                require(value is Number && value.toDouble() == value.toInt().toDouble() && value.toInt() in 0..255) { "Invalid cursor byte" }
                normalized.put(value.toInt())
            }
            return normalized.toString()
        }
        fun redact(row: JSONObject): JSONObject = JSONObject().put("id", row.getString("id"))
            .put("threadID", row.getString("threadID")).put("timestamp", row.getLong("timestamp"))
            .put("outgoing", row.getBoolean("outgoing")).put("body", tr("消息已撤回"))
            .also { if (row.has("delivery")) it.put("delivery", row.getJSONObject("delivery")) }
    }
}
