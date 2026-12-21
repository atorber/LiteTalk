package dev.agentwechat.litetalk.moments

import android.content.Context
import org.json.JSONObject
import java.security.MessageDigest
import dev.agentwechat.litetalk.i18n.tr

/** 发表台账的持久化后端；测试用内存实现，正式用 SharedPreferences。 */
internal interface MomentsPublishJournal {
    fun read(): JSONObject?
    fun write(value: JSONObject)
}

internal class PreferencesMomentsPublishJournal(context: Context, account: String) : MomentsPublishJournal {
    private val key = MessageDigest.getInstance("SHA-256").digest(account.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val prefs = context.applicationContext
        .getSharedPreferences("moments-publish-" + key, Context.MODE_PRIVATE)

    override fun read(): JSONObject? = prefs.getString("journal", null)?.let {
        require(it.toByteArray().size <= MomentsPublishLedger.MAX_JOURNAL_BYTES)
        JSONObject(it)
    }

    override fun write(value: JSONObject) {
        require(value.toString().toByteArray().size <= MomentsPublishLedger.MAX_JOURNAL_BYTES)
        check(prefs.edit().putString("journal", value.toString()).commit()) { tr("无法持久保存发表记录。") }
    }
}

/**
 * 单账号发表台账：同一账号同时只允许一条未决发表，`createdAt` 单调递增并落盘。
 *
 * 为什么必须持久化：发表是「一次性」写（Rust 侧 network 前就写入 attempts 与 last_publish_time），
 * 进程被杀/连接中断后无法从回执判断结果。台账把「已投递但结果未知」记成 needs_review，
 * 在用户核对前锁住入口，绝不自动重发；同时保证 createdAt 跨重启仍严格递增。
 */
internal class MomentsPublishLedger(
    private val account: String,
    private val journal: MomentsPublishJournal,
) {
    /** 当前未决记录；null 表示没有待核对/待追认的发表。 */
    var pending: JSONObject? = null
        private set

    /** 最近一次预约的发表时间（u32 秒）；无记录时为 0。 */
    var clockSeconds: Long = 0L
        private set

    /** 台账不可读/不可写时为 false：整个发表入口必须停用。 */
    var usable: Boolean = true
        private set

    var error: String? = null
        private set

    val hasPending: Boolean get() = pending != null

    init {
        try {
            val stored = journal.read()
            if (stored != null) {
                val savedClock = stored.optLong("clock", 0L)
                require(savedClock in 0L..0xffff_ffffL)
                val record = stored.optJSONObject("pending")
                if (record != null) {
                    require(record.getString("account") == account)
                    require(MomentsPublish.OPERATION.matches(record.getString("operation")))
                    val phase = record.getString("phase")
                    require(phase in PHASES)
                    val intent = record.getJSONObject("intent")
                    require(intent.getString("operation") == record.getString("operation"))
                    // 上次停在 submitting 的发表结果未知：降级为 needs_review，保持锁定。
                    if (phase == "submitting") {
                        val next = JSONObject(record.toString()).put("phase", "needs_review")
                        journal.write(JSONObject().put("clock", savedClock).put("pending", next))
                        pending = next
                    } else {
                        pending = record
                    }
                }
                clockSeconds = savedClock
            }
        } catch (_: Exception) {
            usable = false
            error = tr("发表操作记录无法读取，已停用发表，避免重复发布。")
        }
    }

    /**
     * 预约一个严格大于上次、且不超前当前时间 60 秒的 createdAt。
     * 失败（设备时间倒退/超前、落盘失败）返回 null，调用方必须放弃本次提交。
     */
    fun reserveTime(nowSeconds: Long): Long? {
        if (!usable) return null
        val next = maxOf(clockSeconds + 1, nowSeconds)
        if (next > nowSeconds + 60) {
            error = tr("设备时间比上次发表时间早 60 秒以上，已暂停发表；请校准系统时间。")
            return null
        }
        if (!persist(next, pending)) return null
        clockSeconds = next
        return next
    }

    /** 记录一条即将提交的发表（phase=prepared）；已有未决记录时拒绝。 */
    fun reserve(operation: String, intent: JSONObject, mediaCount: Int): Boolean {
        if (!usable) return false
        if (pending != null) {
            error = tr("当前账号有一条发表结果尚待核对，已暂停新的发表。")
            return false
        }
        if (mediaCount !in 0..MomentsPublish.MAX_IMAGES) {
            error = tr("媒体数量不在 0..9 之间，未提交。")
            return false
        }
        val record = JSONObject()
            .put("account", account)
            .put("operation", operation)
            .put("phase", "prepared")
            .put("mediaCount", mediaCount)
            .put("intent", JSONObject(intent.toString()))
        if (!persist(clockSeconds, record)) return false
        pending = record
        return true
    }

    /** 必须在真正发起 FFI 调用前落盘：进程此后被杀也只会得到「结果未知」。 */
    fun markSubmitting(): Boolean {
        val current = pending ?: return false
        return transition(current, "submitting", current.optString("postId").takeIf { it.isNotEmpty() })
    }

    /** 用回执终态覆盖记录；accepted 时调用方随后 [clear]。 */
    fun finish(status: String, postID: String?): Boolean {
        val current = pending ?: return false
        return transition(current, status, postID)
    }

    /** 清空未决记录（仅 accepted 或用户已核对后显式解锁时调用）。 */
    fun clear(): Boolean {
        if (!usable) return false
        if (pending == null) return true
        if (!persist(clockSeconds, null)) return false
        pending = null
        return true
    }

    /** 用户核对后手动解除锁定：记录清除，但不再关联任何未决发表。 */
    fun unlockConfirmed(): Boolean = clear()

    private fun transition(current: JSONObject, phase: String, postID: String?): Boolean {
        if (!usable) return false
        require(phase in PHASES) { tr("未知的台账状态：") + phase }
        val next = JSONObject(current.toString()).put("phase", phase)
        if (postID != null) next.put("postId", postID) else next.remove("postId")
        if (!persist(clockSeconds, next)) return false
        pending = next
        return true
    }

    private fun persist(clock: Long, record: JSONObject?): Boolean {
        try {
            val stored = JSONObject().put("clock", clock)
            if (record != null) stored.put("pending", record)
            journal.write(stored)
            return true
        } catch (_: Exception) {
            usable = false
            error = tr("无法保存发表操作记录，未提交；请检查存储空间后重试。")
            return false
        }
    }

    companion object {
        const val MAX_JOURNAL_BYTES = 128 * 1024
        private val PHASES = setOf(
            "prepared", "submitting", "accepted", "accepted_sync_pending",
            "rejected", "not_submitted", "needs_review",
        )
    }
}
