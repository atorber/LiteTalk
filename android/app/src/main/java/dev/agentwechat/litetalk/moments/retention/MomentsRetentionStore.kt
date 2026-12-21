package dev.agentwechat.litetalk.moments.retention

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.agentwechat.litetalk.moments.MomentPost
import dev.agentwechat.litetalk.moments.MomentsSnapshot
import java.io.Closeable

/**
 * P02 本机朋友圈留存（账号隔离，独立 SQLite 数据库）。
 *
 * 特意使用自己的数据库文件而不是 inbox.sqlite3 / moments_interactions：
 * 现有 MessageStore 的 helper 是私有的，复用同一个文件会争用它的 onCreate/onUpgrade 与版本。
 * 本类不读写 moments_interactions，不调用任何网络/写入接口，也从不发送云端删除。
 *
 * 所有方法都同步并做事务；调用方（MomentsScreen）请放在 Dispatchers.IO 上。
 * 同一时刻只让一个实例持有该数据库（在 Composable 里 remember(account)）。
 */
internal class MomentsRetentionStore(context: Context) : Closeable {
    private val helper = Helper(context.applicationContext)

    @Synchronized
    fun cachedSnapshot(account: String): MomentsSnapshot? {
        requireAccount(account)
        val rows = load(helper.readableDatabase, account)
        if (rows.isEmpty()) return null
        return MomentsRetentionPolicy.snapshot(account, rows)
    }

    /** 只读：该账号目前被本机隐藏的动态编号。 */
    @Synchronized
    fun hiddenIds(account: String): Set<String> {
        requireAccount(account)
        return helper.readableDatabase.rawQuery(
            "SELECT post_id FROM $TABLE WHERE account=? AND hidden=1", arrayOf(account),
        ).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
    }

    /**
     * 把一次成功读取的窗口存进本机（视为这些动态在 [now] 被看过）。
     * 隐藏标记保留；超出 500 活跃窗口或 24 MiB 时从最久未看的一端淘汰。
     * 返回的 snapshot 已去掉本机隐藏条目，可直接赋给 MomentsReadState.snapshot。
     */
    @Synchronized
    fun rememberFeed(
        account: String,
        snapshot: MomentsSnapshot,
        now: Long = System.currentTimeMillis(),
    ): MomentsRetentionSaveResult {
        requireAccount(account)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val loaded = load(db, account)
            val merged = MomentsRetentionPolicy.merge(account, loaded, snapshot.posts, now)
            writeAccount(db, account, merged.records.filter { it.account == account })
            db.setTransactionSuccessful()
            val visible = MomentsRetentionPolicy.snapshot(
                account, merged.records.filter { it.account == account },
                more = snapshot.more, limited = snapshot.limited,
            )
            return MomentsRetentionSaveResult(visible, merged.saved, merged.skipped, merged.evicted)
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 用详情回包里的新版本/新内容更新一条已保留的动态（例如点赞数或 deleted 标记变化）。
     * 只更新这条路；不会创建超过 500 窗口的新条目。返回 true 表示该条原本就在本机留存中。
     */
    @Synchronized
    fun rememberPost(account: String, post: MomentPost, now: Long = System.currentTimeMillis()): Boolean {
        requireAccount(account)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val loaded = load(db, account)
            if (loaded.none { it.postId == post.id }) return false
            val merged = MomentsRetentionPolicy.merge(account, loaded, listOf(post), now)
            writeAccount(db, account, merged.records.filter { it.account == account })
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    /**
     * 本机删除/隐藏：仅在本地记录上打 hidden 标记，不发任何云端请求。
     * 隐藏条目以后不再出现在 cachedSnapshot 里，且跨刷新/重启保留；找不到该条返回 false。
     */
    @Synchronized
    fun hide(account: String, postId: String, now: Long = System.currentTimeMillis()): Boolean =
        setHidden(account, postId, hidden = true, now = now)

    /** 取消本机隐藏（不涉及云端）。 */
    @Synchronized
    fun unhide(account: String, postId: String): Boolean = setHidden(account, postId, hidden = false, now = 0L)

    private fun setHidden(account: String, postId: String, hidden: Boolean, now: Long): Boolean {
        requireAccount(account)
        if (!MomentsRetentionCodec.canonicalId(postId)) return false
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val loaded = load(db, account)
            if (loaded.none { it.postId == postId }) return false
            val changed = MomentsRetentionPolicy.setHidden(loaded, account, postId, hidden, now)
            writeAccount(db, account, changed)
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    /** 纯本地核验（逐行解码 + postId/version 交叉校验 + 统计），不访问网络。 */
    @Synchronized
    fun verify(account: String): MomentsRetentionVerification {
        requireAccount(account)
        return MomentsRetentionPolicy.verification(account, load(helper.readableDatabase, account))
    }

    /** 可交给现有 moments_detail 读取核验的前 [limit] 条候选（未隐藏、尚未标记 deleted）。 */
    @Synchronized
    fun verificationTargets(account: String, limit: Int = MomentsRetentionPolicy.VERIFY_TARGET_LIMIT): List<MomentPost> {
        requireAccount(account)
        return MomentsRetentionPolicy.verificationTargets(account, load(helper.readableDatabase, account), limit)
    }

    /** 仅清空该账号的本机留存（其他账号不受影响，不发网络请求）。 */
    @Synchronized
    fun clear(account: String): Int {
        requireAccount(account)
        return helper.writableDatabase.delete(TABLE, "account=?", arrayOf(account))
    }

    @Synchronized
    override fun close() {
        helper.close()
    }

    private fun requireAccount(account: String) {
        require(account.isNotBlank()) { "retention account must not be blank" }
    }

    private fun load(db: SQLiteDatabase, account: String): List<MomentsRetentionRecord> =
        db.query(
            TABLE,
            arrayOf("account", "post_id", "post_json", "version", "last_viewed_at", "hidden", "hidden_at"),
            "account=?", arrayOf(account), null, null, null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        MomentsRetentionRecord(
                            account = cursor.getString(0),
                            postId = cursor.getString(1),
                            postJson = cursor.getString(2),
                            version = cursor.getString(3),
                            lastViewedAt = cursor.getLong(4),
                            hidden = cursor.getInt(5) != 0,
                            hiddenAt = cursor.getLong(6),
                        ),
                    )
                }
            }
        }

    private fun writeAccount(db: SQLiteDatabase, account: String, records: List<MomentsRetentionRecord>) {
        db.delete(TABLE, "account=?", arrayOf(account))
        for (record in records) {
            val values = ContentValues().apply {
                put("account", record.account)
                put("post_id", record.postId)
                put("post_json", record.postJson)
                put("version", record.version)
                put("last_viewed_at", record.lastViewedAt)
                put("hidden", if (record.hidden) 1 else 0)
                put("hidden_at", record.hiddenAt)
            }
            check(db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L) {
                "could not write retained moment"
            }
        }
    }

    private class Helper(context: Context) :
        SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE (" +
                    "account TEXT NOT NULL," +
                    "post_id TEXT NOT NULL," +
                    "post_json TEXT NOT NULL," +
                    "version TEXT NOT NULL," +
                    "last_viewed_at INTEGER NOT NULL," +
                    "hidden INTEGER NOT NULL DEFAULT 0," +
                    "hidden_at INTEGER NOT NULL DEFAULT 0," +
                    "PRIMARY KEY(account, post_id))",
            )
            db.execSQL(
                "CREATE INDEX moments_retention_window ON moments_retention(account, hidden, last_viewed_at)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        const val DATABASE_NAME = "moments_retention.sqlite3"
        const val DATABASE_VERSION = 1
        const val TABLE = "moments_retention"
    }
}
