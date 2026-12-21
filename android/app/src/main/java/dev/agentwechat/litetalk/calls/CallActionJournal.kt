package dev.agentwechat.litetalk.calls

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal interface CallActionJournal {
    fun read(): JSONObject?
    fun write(value: JSONObject)
}

/** SharedPreferences 持久化（对照 iOS CallDeclineJournal 的 localRecords 版）。 */
internal class PreferencesCallActionJournal(context: Context, account: String) : CallActionJournal {
    private val preferences: SharedPreferences =
        context.getSharedPreferences("call-actions-" + sha256Hex(account), Context.MODE_PRIVATE)

    override fun read(): JSONObject? {
        val raw = preferences.getString("journal", null) ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    override fun write(value: JSONObject) {
        preferences.edit().putString("journal", value.toString()).commit()
    }
}

/**
 * 通话动作台账：consuming（防重放 fence）+ outcomes（pending/unconfirmed/settled）+ terminal。
 * 同一 call id 只允许提交一次（consumed fence 到 4200 秒防中断重放）；恢复时未定结果→unconfirmed。
 */
internal class CallActionLedger(private val journal: CallActionJournal, private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 }) {
    var failedJournal: Boolean = false
        private set

    private var consumed: MutableMap<String, Long> = mutableMapOf()
    private var outcomes: MutableMap<String, String> = mutableMapOf()
    private var terminal: MutableMap<String, JSONObject> = mutableMapOf()
    private var loaded = false

    private fun load() {
        if (loaded) return
        loaded = true
        val raw = try {
            journal.read()
        } catch (_: Exception) {
            null
        } ?: run {
            failedJournal = true
            return
        }
        try {
            val now = nowSeconds()
            consumed = mutableMapOf<String, Long>().also { map ->
                raw.optJSONObject("consumed")?.let { body ->
                    for (key in body.keys()) {
                        val until = body.getLong(key)
                        if (until > now) map[key] = until
                    }
                }
            }
            outcomes = mutableMapOf<String, String>().also { map ->
                raw.optJSONObject("outcomes")?.let { body ->
                    for (key in body.keys()) map[key] = body.getString(key)
                }
            }
            terminal = mutableMapOf<String, JSONObject>().also { map ->
                raw.optJSONObject("terminal")?.let { body ->
                    for (key in body.keys()) map[key] = body.getJSONObject(key)
                }
            }
            // 恢复时把所有 pending 标为 unconfirmed（中断后结果未知，禁止重试）。
            for ((key, value) in outcomes.toList()) {
                if (value == "pending") outcomes[key] = "unconfirmed"
            }
            persist()
        } catch (_: Exception) {
            failedJournal = true
        }
    }

    private fun persist() {
        val value = JSONObject()
            .put("consumed", JSONObject(consumed.toMap()))
            .put("outcomes", JSONObject(outcomes.toMap()))
            .put("terminal", JSONObject(terminal.toMap()))
        try {
            journal.write(value)
        } catch (_: Exception) {
            failedJournal = true
        }
    }

    /** 提交前预约；false = 已提交过（或台账满），不再发送。 */
    fun reserve(id: String, trackOutcome: Boolean = false): Boolean {
        load()
        if (failedJournal) return false
        val now = nowSeconds()
        if (consumed.containsKey(id) || consumed.size >= 256) return false
        consumed[id] = now + (if (trackOutcome) 4200 else 300)
        if (trackOutcome) outcomes[id] = "pending"
        persist()
        return !failedJournal
    }

    /** 记录结果（不重写已 settled 的记录）。 */
    fun record(id: String, result: String) {
        load()
        if (failedJournal || result == "pending") return
        val prior = outcomes[id] ?: return
        if (prior != "pending" && prior != "unconfirmed") return
        outcomes[id] = result
        if (result == "settled" || result == "not_submitted") consumed[id] = nowSeconds() + 300
        persist()
    }

    /** 记录结束回执。 */
    fun recordTerminal(id: String, receipt: CallTerminalReceipt) {
        load()
        if (failedJournal || !receipt.valid) return
        if (!outcomes.containsKey(id)) return
        val prior = terminal[id]
        if (prior != null) {
            val priorAction = prior.optString("action")
            val priorEvidence = prior.optString("evidence")
            if (priorEvidence == "confirmed" || priorEvidence == "not_submitted") return
            if (receipt.evidence == "requested") return
            if (priorEvidence != "unconfirmed" && receipt.evidence != "confirmed") return
            if (priorEvidence != "requested" && priorAction != receipt.action) return
        }
        terminal[id] = receipt.json()
        persist()
    }

    fun hasUnconfirmed(): Boolean {
        load()
        return outcomes.values.any { it == "pending" || it == "unconfirmed" }
    }

    /**
     * 启动时把中断通话的未定结果标记为已知晓（只提示一次），保持 fence 不变。
     * 返回最需要提示的 terminal 回执（无则 null）。
     */
    fun acknowledgeInterrupted(): CallTerminalReceipt? {
        load()
        if (failedJournal) return null
        val unconfirmedKeys = outcomes.filterValues { it == "pending" || it == "unconfirmed" }.keys.toList()
        if (unconfirmedKeys.isEmpty()) return null
        val latestId = unconfirmedKeys.maxByOrNull { consumed[it] ?: 0L } ?: return null
        val stored = terminal[latestId]
        val receipt = if (stored != null) {
            val action = stored.optString("action")
            val evidence = stored.optString("evidence")
            if (action.isNotEmpty() && evidence.isNotEmpty()) CallTerminalReceipt(action, evidence) else null
        } else {
            null
        } ?: CallTerminalReceipt("exit", "unconfirmed")
        for (key in unconfirmedKeys) {
            outcomes[key] = "acknowledged"
            consumed[key] = consumed[key] ?: (nowSeconds() + 300)
        }
        persist()
        return receipt
    }
}

/** 64 位十六进制 call id 或 operation id。 */
internal fun newCallOperationId(): String =
    UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")

private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
