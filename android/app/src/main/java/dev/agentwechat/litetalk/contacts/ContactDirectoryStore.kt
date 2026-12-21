package dev.agentwechat.litetalk.contacts

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.security.MessageDigest
import dev.agentwechat.litetalk.i18n.tr

/** Account-isolated presentation cache; never evidence for canMessage or current membership.
 * Sources: directory_complete is authoritative only for the ordinary directory inventory;
 * openim_partial is merge-only; contact_detail/directory_names are authenticated projections.
 * No packets, credentials, avatar bytes or arbitrary response keys are persisted.
 */
internal class ContactDirectoryStore(context: Context, account: String) : AutoCloseable {
    init { require(account.isNotBlank()) }
    private val helper = object : SQLiteOpenHelper(context.applicationContext,
        "contacts-${MessageDigest.getInstance("SHA-256").digest(account.toByteArray()).joinToString("") { "%02x".format(it) }}.db", null, 2) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE peers(id TEXT PRIMARY KEY, profile TEXT, source TEXT NOT NULL, updated INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE metadata(key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            createV2(db)
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { if (oldVersion < 2) createV2(db) }
    }
    private fun createV2(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE labels(id INTEGER PRIMARY KEY, name TEXT NOT NULL)")
        db.execSQL("CREATE TABLE rosters(room TEXT PRIMARY KEY, version INTEGER NOT NULL, complete INTEGER NOT NULL, updated INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE members(room TEXT NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, nickname TEXT, role TEXT, PRIMARY KEY(room,id))")
    }
    data class CachedRoster(val roster: ContactRoster, val updatedAt: Long)
    @Synchronized fun labels(): List<ContactLabel> = helper.readableDatabase.rawQuery("SELECT id,name FROM labels ORDER BY id", null).use { cursor ->
        buildList { while (cursor.moveToNext()) {
            require(size < 4096 && cursor.getLong(0) in 1..4_294_967_295L)
            validLabel(cursor.getString(1)); add(ContactLabel(cursor.getLong(0), cursor.getString(1)))
        } }
    }
    @Synchronized fun labelsUpdatedAt(): Long? = helper.readableDatabase.rawQuery("SELECT value FROM metadata WHERE key='labels'", null).use { if (it.moveToFirst()) it.getLong(0) else null }
    @Synchronized fun groups(): List<String> = helper.readableDatabase.rawQuery("SELECT room FROM rosters ORDER BY room", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    @Synchronized fun members(room: String): CachedRoster? {
        val db = helper.readableDatabase
        val header = db.rawQuery("SELECT version,complete,updated FROM rosters WHERE room=?", arrayOf(room)).use {
            if (!it.moveToFirst()) return null
            Triple(it.getLong(0), it.getInt(1) == 1, it.getLong(2))
        }
        val members = db.rawQuery("SELECT id,name,nickname,role FROM members WHERE room=? ORDER BY id", arrayOf(room)).use { c ->
            buildList { while (c.moveToNext()) add(ContactMember(c.getString(0), c.getString(1), if (c.isNull(2)) null else c.getString(2), if (c.isNull(3)) null else c.getString(3))) }
        }
        require(header.first in 0..4_294_967_295L && members.size <= 10_000)
        members.forEach { validID(it.id); validLabel(it.displayName); it.nickname?.let(::validLabel); require(it.role in listOf(null, "owner", "admin")) }
        return CachedRoster(ContactRoster(room, header.first, header.second, members), header.third)
    }
    /** contact_labels is a complete inventory; validate everything before replacing atomically. */
    @Synchronized fun replaceLabels(labels: List<ContactLabel>, now: Long = System.currentTimeMillis()) {
        require(labels.size <= 4096 && labels.map { it.id }.toSet().size == labels.size)
        labels.forEach { require(it.id in 1..4_294_967_295L); validLabel(it.name) }
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("labels", null, null)
            labels.forEach { db.insertOrThrow("labels", null, ContentValues().apply { put("id", it.id); put("name", it.name) }) }
            stamp(db, "labels", now); db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    /** Complete rosters replace; partial rosters merge and drop unobserved elevated roles.
     * A partial result is always marked incomplete, even if a previous complete cache existed. */
    @Synchronized fun mergeRoster(roster: ContactRoster, now: Long = System.currentTimeMillis()) {
        validID(roster.room); require(roster.room.endsWith("@chatroom") && roster.version in 0..4_294_967_295L)
        require(roster.members.size <= 10_000 && roster.members.map { it.id }.toSet().size == roster.members.size)
        roster.members.forEach { validID(it.id); validLabel(it.displayName); it.nickname?.let(::validLabel); require(it.role in listOf(null, "owner", "admin")) }
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val old = members(roster.room)
            require(old == null || roster.version >= old.roster.version) { tr("群成员版本回退") }
            db.rawQuery("SELECT COUNT(*) FROM rosters", null).use { require(it.moveToFirst() && (old != null || it.getInt(0) < 64)) { tr("群缓存超过64个上限") } }
            if (roster.complete) db.delete("members", "room=?", arrayOf(roster.room))
            else db.execSQL("UPDATE members SET role=NULL WHERE room=?", arrayOf(roster.room))
            roster.members.forEach { member -> db.insertWithOnConflict("members", null, ContentValues().apply {
                put("room", roster.room); put("id", member.id); put("name", member.displayName); put("nickname", member.nickname); put("role", member.role)
            }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) } }
            db.rawQuery("SELECT COUNT(*) FROM members WHERE room=?", arrayOf(roster.room)).use { require(it.moveToFirst() && it.getLong(0) <= 10_000) }
            db.insertWithOnConflict("rosters", null, ContentValues().apply { put("room", roster.room); put("version", roster.version); put("complete", if (roster.complete) 1 else 0); put("updated", now) }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun validLabel(value: String) { require(value.toByteArray().size in 1..512 && value.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) }
    data class Snapshot(val rows: List<ContactRow>, val updatedAt: Long?, val completeAt: Long?)
    @Synchronized fun snapshot(): Snapshot {
        val db = helper.readableDatabase
        val rows = db.rawQuery("SELECT id,profile FROM peers ORDER BY id", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(ContactRow(cursor.getString(0),
                if (cursor.isNull(1)) null else JSONObject(cursor.getString(1)))) }
        }
        fun time(key: String): Long? = db.rawQuery("SELECT value FROM metadata WHERE key=?", arrayOf(key)).use { if (it.moveToFirst()) it.getLong(0) else null }
        return Snapshot(rows, time("updated"), time("complete"))
    }
    @Synchronized fun name(id: String): String? = helper.readableDatabase.rawQuery(
        "SELECT profile FROM peers WHERE id=?", arrayOf(id)).use { cursor ->
        if (!cursor.moveToFirst() || cursor.isNull(0)) null else ContactRow(id, JSONObject(cursor.getString(0))).title
    }
    /** Only called after all directory pages validated and more=false. Transactional replacement;
     * absent ordinary IDs are removed, while independently observed OpenIM rows survive. */
    @Synchronized fun replaceComplete(rows: List<ContactRow>, now: Long = System.currentTimeMillis()) {
        require(rows.size <= 10_000 && rows.map { it.id }.toSet().size == rows.size)
        val safe = rows.map { row ->
            validID(row.id)
            require(row.profile == null || row.profile.getString("id") == row.id) { "Cached profile identity mismatch" }
            row.id to row.profile?.let(::projection)
        }
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val old = mutableMapOf<String, String?>()
            db.rawQuery("SELECT id,profile FROM peers", null).use { while (it.moveToNext()) old[it.getString(0)] = if (it.isNull(1)) null else it.getString(1) }
            db.delete("peers", "source != ?", arrayOf("openim_partial"))
            safe.forEach { (id, profile) -> put(db, id, profile?.toString() ?: old[id], if (id.endsWith("@openim")) "openim_partial" else "directory_complete", now) }
            enforceLimit(db)
            stamp(db, "complete", now); stamp(db, "updated", now)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    @Synchronized fun mergeProfiles(profiles: List<JSONObject>, source: String, now: Long = System.currentTimeMillis()) {
        require(source in setOf("contact_detail", "directory_names", "openim_partial"))
        require(profiles.size <= 10_000)
        val safe = profiles.map(::projection)
        if (source == "openim_partial") require(safe.all { it.getString("id").endsWith("@openim") })
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            safe.forEach { profile ->
                val id = profile.getString("id")
                val existing = db.rawQuery("SELECT source FROM peers WHERE id=?", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
                put(db, id, profile.toString(), if (id.endsWith("@openim")) "openim_partial" else existing ?: source, now)
            }
            enforceLimit(db)
            stamp(db, "updated", now); db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun put(db: SQLiteDatabase, id: String, profile: String?, source: String, now: Long) {
        db.insertWithOnConflict("peers", null, ContentValues().apply { put("id", id); put("profile", profile); put("source", source); put("updated", now) }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
    }
    private fun stamp(db: SQLiteDatabase, key: String, time: Long) {
        db.insertWithOnConflict("metadata", null, ContentValues().apply { put("key", key); put("value", time) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    private fun enforceLimit(db: SQLiteDatabase) {
        db.rawQuery("SELECT COUNT(*) FROM peers", null).use { require(it.moveToFirst() && it.getLong(0) <= 10_000) { tr("通讯录缓存超过 10000 条上限") } }
    }
    private fun validID(id: String) { require(id.toByteArray().size in 1..512 && id.none { it.isISOControl() || it.isWhitespace() }) }
    private fun projection(input: JSONObject): JSONObject {
        validID(input.getString("id"))
        require(input.getString("displayName").toByteArray().size in 1..512)
        val output = JSONObject()
        listOf("id", "displayName", "remark", "nickname", "alias", "businessKind", "nicknamePinyin", "remarkPinyin", "corpName", "province", "city", "country", "signature").forEach { key ->
            input.text(key)?.takeIf { it.toByteArray().size <= 512 && it.none { c -> c.isISOControl() } }?.let { output.put(key, it) }
        }
        listOf("sex", "source", "contactCreateTime").forEach { if (input.opt(it) is Number) output.put(it, input.get(it)) }
        if (input.opt("isOpenIM") is Boolean) output.put("isOpenIM", input.getBoolean("isOpenIM"))
        input.optJSONArray("labelIds")?.let { ids ->
            require(ids.length() <= 256)
            val clean = org.json.JSONArray()
            for (i in 0 until ids.length()) { val id = ids.getLong(i); require(id in 1..4_294_967_295L); clean.put(id) }
            output.put("labelIds", clean)
        }
        input.optJSONArray("customInfo")?.let { fields ->
            val clean = org.json.JSONArray()
            for (i in 0 until minOf(fields.length(), 64)) {
                val field = fields.optJSONObject(i) ?: continue
                val title = field.text("title") ?: continue
                val value = field.text("value") ?: continue
                if (listOf(title, value).all { it.toByteArray().size <= 512 && it.none { c -> c.isISOControl() } })
                    clean.put(JSONObject().put("title", title).put("value", value))
            }
            output.put("customInfo", clean)
        }
        return output
    }
    @Synchronized override fun close() = helper.close()
}
