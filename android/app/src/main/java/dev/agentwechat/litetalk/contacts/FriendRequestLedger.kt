package dev.agentwechat.litetalk.contacts

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 好友申请台账：提交/接受/拒绝/回复后，结果落在本机，避免同一目标重复发起。
 * 对齐 iOS FriendRequestJournal：同 key 已有 blocksAnotherRequest 记录时拒绝新申请；
 * operation 全局唯一；最多 512 条记录。
 */
internal interface FriendRequestJournal {
    fun read(): JSONObject?
    fun write(value: JSONObject)
}

/** [FriendRequestLedger] 的 SharedPreferences 实现。 */
internal class PreferencesFriendRequestJournal(context: Context, account: String) : FriendRequestJournal {
    private val preferences: SharedPreferences =
        context.getSharedPreferences("friend-requests-" + sha256(account), Context.MODE_PRIVATE)

    override fun read(): JSONObject? =
        preferences.getString("journal", null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    override fun write(value: JSONObject) {
        check(preferences.edit().putString("journal", value.toString()).commit()) { "Friend journal write failed" }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** 一条已记录的申请：outcome 取 [FriendRequestOutcome.wire]。 */
internal data class FriendRequestRecord(
    val operation: String,
    val peer: String,
    val submittedAt: Long,
    val outcome: String,
    val nickname: String? = null,
    val greeting: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("operation", operation)
        .put("peer", peer)
        .put("submittedAt", submittedAt)
        .put("outcome", outcome)
        .also {
            if (nickname != null) it.put("nickname", nickname)
            if (greeting != null) it.put("greeting", greeting)
        }

    companion object {
        fun parse(value: JSONObject): FriendRequestRecord? {
            val operation = FriendRequests.text(value, "operation") ?: return null
            val peer = FriendRequests.text(value, "peer") ?: return null
            val outcome = FriendRequests.text(value, "outcome") ?: return null
            return FriendRequestRecord(
                operation = operation,
                peer = peer,
                submittedAt = value.optLong("submittedAt"),
                outcome = outcome,
                nickname = FriendRequests.text(value, "nickname"),
                greeting = FriendRequests.text(value, "greeting"),
            )
        }
    }
}

/**
 * 目标 key：与 iOS targetKey 一致 —— @openim 保留后缀，否则剥 @stranger 并小写。
 */
internal fun friendTargetKey(peer: String): String? {
    if (!validIdentity(peer)) return null
    if (peer.endsWith("@openim")) {
        val stem = peer.removeSuffix("@openim")
        return if (stem.isNotEmpty() && !stem.contains('@') && peer.toByteArray().size <= 256) peer.lowercase() else null
    }
    val inner = peer.removeSuffix("@stranger")
    return if (inner.isEmpty() || inner.contains('@')) null else inner.lowercase()
}

private fun validIdentity(value: String): Boolean =
    value.toByteArray().size in 1..512 &&
        !value.any { it.isWhitespace() || FriendRequests.forbiddenChar(it) }

internal class FriendRequestLedger(private val journal: FriendRequestJournal) {
    private var recordsField: MutableList<FriendRequestRecord> = mutableListOf()

    val records: List<FriendRequestRecord> get() = recordsField

    /** 请求列表为空但 journal 为空（而非读取失败）时 true。 */
    val ready: Boolean
        get() = readyField

    private var readyField: Boolean = false

    fun load() {
        val stored = journal.read()
        if (stored == null) {
            readyField = true
            recordsField = mutableListOf()
            return
        }
        val array = stored.optJSONArray("records") ?: JSONArray()
        val loaded = mutableListOf<FriendRequestRecord>()
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            FriendRequestRecord.parse(row)?.let(loaded::add)
        }
        recordsField = loaded
        readyField = true
    }

    /** outcome 为 blocksAnotherRequest 的目标（含 submitting/accepted/added/needs_review）禁止再次申请。 */
    fun blocked(peer: String): Boolean {
        val key = friendTargetKey(peer) ?: return true
        return recordsField.any { friendTargetKey(it.peer) == key && blocksAnotherRequest(it.outcome) }
    }

    fun recordCount(): Int = recordsField.size

    /** 开启一次新申请：目标未被锁定、operation 全局唯一且未超上限。 */
    fun begin(record: FriendRequestRecord): Boolean {
        val key = friendTargetKey(record.peer) ?: return false
        if (blocked(record.peer)) return false
        if (recordsField.any { it.operation == record.operation }) return false
        if (recordsField.size >= 512) return false
        recordsField.add(record)
        persist()
        return true
    }

    /** 结束一次申请；仅 submitting 记录可迁移。 */
    fun finish(operation: String, outcome: FriendRequestOutcome): Boolean {
        val index = recordsField.indexOfFirst { it.operation == operation }
        if (index < 0) return false
        val record = recordsField[index]
        if (record.outcome != FriendRequestOutcome.SUBMITTING.wire) return false
        recordsField[index] = record.copy(outcome = outcome.wire)
        persist()
        return true
    }

    private fun persist() {
        val array = JSONArray()
        recordsField.forEach { array.put(it.toJson()) }
        journal.write(JSONObject().put("records", array))
    }

    private fun blocksAnotherRequest(outcome: String): Boolean =
        FriendRequestOutcome.fromWire(outcome)?.blocks == true || outcome == FriendRequestOutcome.SUBMITTING.wire
}
