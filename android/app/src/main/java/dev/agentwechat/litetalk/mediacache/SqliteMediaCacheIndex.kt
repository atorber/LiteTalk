package dev.agentwechat.litetalk.mediacache

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File

/**
 * Android 生产索引：直接用系统 SQLite（sqlite3）打开 `<indexDir>/media.sqlite3`，
 * 表结构与 iOS MediaCacheIndex 对齐（slot 主键、size、lastAccess、createdAt）。
 *
 * 相对 iOS 的差异：iOS 存 verified / accessed 两列，安卓存 createdAt / lastAccess
 * 并额外有 kind / relativePath / retained（保留原件标记）。
 * 只依赖 android.database；宿主 JVM 单测走 [FileMediaCacheIndex]（同一接口）。
 */
internal class SqliteMediaCacheIndex(private val file: File) : MediaCacheIndex {

    private val db: SQLiteDatabase = open()

    private fun open(): SQLiteDatabase {
        file.parentFile?.mkdirs()
        val database = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            if (database.version != SCHEMA_VERSION) {
                database.beginTransaction()
                try {
                    database.execSQL("DROP TABLE IF EXISTS $TABLE")
                    createSchema(database)
                    database.version = SCHEMA_VERSION
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            } else {
                createSchema(database)
            }
        } catch (e: Exception) {
            try { database.close() } catch (_: Exception) {}
            throw e
        }
        return database
    }

    private fun createSchema(database: SQLiteDatabase) {
        database.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE (" +
                "$COL_SLOT TEXT PRIMARY KEY NOT NULL, " +
                "$COL_RELATIVE_PATH TEXT NOT NULL, " +
                "$COL_KIND TEXT NOT NULL, " +
                "$COL_SIZE INTEGER NOT NULL CHECK ($COL_SIZE > 0), " +
                "$COL_LAST_ACCESS INTEGER NOT NULL, " +
                "$COL_CREATED_AT INTEGER NOT NULL, " +
                "$COL_RETAINED INTEGER NOT NULL CHECK ($COL_RETAINED IN (0, 1))" +
                ")",
        )
        database.execSQL("CREATE INDEX IF NOT EXISTS media_lru ON $TABLE ($COL_LAST_ACCESS, $COL_SLOT)")
    }

    override fun entries(): List<MediaCacheEntry> {
        val out = ArrayList<MediaCacheEntry>()
        db.query(
            TABLE,
            COLUMNS,
            null,
            null,
            null,
            null,
            "$COL_LAST_ACCESS ASC, $COL_SLOT ASC",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val entry = read(cursor) ?: throw MediaCacheIndexCorruptException("media cache index row failed validation")
                out.add(entry)
            }
        }
        return out
    }

    private fun read(cursor: Cursor): MediaCacheEntry? {
        val retained = cursor.getInt(6)
        if (retained != 0 && retained != 1) return null
        val entry = MediaCacheEntry(
            slot = cursor.getString(0),
            relativePath = cursor.getString(1),
            kind = MediaCacheKind.fromWire(cursor.getString(2)) ?: return null,
            size = cursor.getLong(3),
            lastAccess = cursor.getLong(4),
            createdAt = cursor.getLong(5),
            retained = retained == 1,
        )
        return entry.takeIf { it.isValid }
    }

    override fun put(entry: MediaCacheEntry) {
        require(entry.isValid) { "invalid media cache entry: ${entry.validationError()}" }
        db.insertWithOnConflict(TABLE, null, valuesOf(entry), SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun replace(entries: Collection<MediaCacheEntry>) {
        db.beginTransaction()
        try {
            db.delete(TABLE, null, null)
            for (entry in entries) {
                require(entry.isValid) { "invalid media cache entry: ${entry.validationError()}" }
                db.insertOrThrow(TABLE, null, valuesOf(entry))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun remove(slots: Collection<String>) {
        if (slots.isEmpty()) return
        db.beginTransaction()
        try {
            for (chunk in slots.toList().chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.delete(TABLE, "$COL_SLOT IN ($placeholders)", chunk.toTypedArray())
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        db.close()
    }

    private fun valuesOf(entry: MediaCacheEntry): ContentValues = ContentValues().apply {
        put(COL_SLOT, entry.slot)
        put(COL_RELATIVE_PATH, entry.relativePath)
        put(COL_KIND, entry.kind.wire)
        put(COL_SIZE, entry.size)
        put(COL_LAST_ACCESS, entry.lastAccess)
        put(COL_CREATED_AT, entry.createdAt)
        put(COL_RETAINED, if (entry.retained) 1 else 0)
    }

    companion object {
        const val FILE_NAME = "media.sqlite3"
        private const val SCHEMA_VERSION = 1
        private const val TABLE = "media_entries"
        private const val COL_SLOT = "slot"
        private const val COL_RELATIVE_PATH = "relative_path"
        private const val COL_KIND = "kind"
        private const val COL_SIZE = "size"
        private const val COL_LAST_ACCESS = "last_access"
        private const val COL_CREATED_AT = "created_at"
        private const val COL_RETAINED = "retained"
        private val COLUMNS = arrayOf(
            COL_SLOT, COL_RELATIVE_PATH, COL_KIND, COL_SIZE, COL_LAST_ACCESS, COL_CREATED_AT, COL_RETAINED,
        )

        /** 只读打开做一次 quick_check；打不开或结果不是 ok 都算损坏。缺失文件不算损坏。 */
        fun isCorrupt(file: File): Boolean {
            if (!file.exists()) return false
            return try {
                val database = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
                try {
                    database.rawQuery("PRAGMA quick_check", null).use { cursor ->
                        val ok = cursor.moveToFirst() && cursor.getString(0) == "ok"
                        !ok
                    }
                } finally {
                    database.close()
                }
            } catch (e: Exception) {
                true
            }
        }
    }
}
