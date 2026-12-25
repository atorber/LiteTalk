package dev.agentwechat.litetalk.favorites

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.coroutineContext

internal interface FavoriteCreateJournal {
    fun read(): JSONObject?
    fun write(value: JSONObject)
}

internal class PreferencesFavoriteCreateJournal(context: Context, account: String) : FavoriteCreateJournal {
    private val key = MessageDigest.getInstance("SHA-256").digest(account.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val prefs = context.applicationContext.getSharedPreferences("favorite-create-$key", Context.MODE_PRIVATE)
    override fun read(): JSONObject? = prefs.getString("journal", null)?.let {
        require(it.toByteArray().size <= 64 * 1024)
        JSONObject(it)
    }
    override fun write(value: JSONObject) {
        require(value.toString().toByteArray().size <= 64 * 1024)
        check(prefs.edit().putString("journal", value.toString()).commit()) { "无法持久保存提交日志，已禁止提交。" }
    }
}

internal fun validFavoriteText(text: String): Boolean = text.isNotBlank() && text.toByteArray().size <= 8192 &&
    text.none { it.isISOControl() && it !in "\t\n\r" }

/** A durable single-flight journal. Recovery and uncertainty never trigger a write request. */
internal class FavoriteTextCreator(private val account: String, private val journal: FavoriteCreateJournal) {
    var entry by mutableStateOf<JSONObject?>(null); private set
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var foreground = false
    private var epoch = 0L
    private var failedJournal = false
    val phase: String? get() = entry?.optString("phase")
    val canCreate: Boolean get() = !failedJournal && !busy && phase !in listOf("submitting", "needs_review")

    init {
        try {
            entry = journal.read()?.also {
                require(it.getString("account") == account)
                require(it.getString("operation").matches(Regex("[0-9a-f]{32}")))
                require(it.getJSONObject("payload").getString("operation") == it.getString("operation"))
                require(it.getJSONObject("payload").getString("kind") == "save_text")
                require(validFavoriteText(it.getJSONObject("payload").getString("text")))
                require(it.getString("phase") in listOf("prepared", "submitting", "needs_review", "accepted", "rejected", "not_submitted"))
            }
            if (phase == "submitting") persist("needs_review")
        } catch (_: Exception) {
            failedJournal = true
            error = "提交日志无法读取，已禁止再次保存以避免重复。"
        }
    }

    private fun persist(phase: String, receipt: JSONObject? = null) {
        val next = JSONObject(requireNotNull(entry).toString()).put("phase", phase)
        receipt?.let {
            val source = it.getJSONObject("cloudFavoriteWrite")
            val retained = JSONObject().put("outcome", source.getString("outcome"))
            if (!source.isNull("id")) retained.put("id", source.getLong("id"))
            next.put("receipt", retained)
        }
        journal.write(next)
        entry = next
    }

    fun setForeground(active: Boolean) {
        foreground = active
        if (!active) cancel()
    }

    fun cancel() {
        epoch++
        job?.cancel(); job = null
        if (busy) {
            try { persist("needs_review") }
            catch (_: Exception) { failedJournal = true; error = "提交状态无法保存；请核对云端，禁止重复保存。" }
        }
        busy = false
    }

    fun submit(scope: CoroutineScope, text: String, online: Boolean, sessionReady: Boolean,
               call: suspend (JSONObject) -> JSONObject, onAccepted: () -> Unit) {
        if (!foreground || !online || !sessionReady || !canCreate) {
            error = "当前无法保存：请保持前台、联网并先成功读取云端收藏；待核对操作不能重发。"
            return
        }
        if (!validFavoriteText(text)) { error = "请输入 1–8192 字节的有效文字。"; return }
        if (phase in listOf("accepted", "rejected") && entry?.optJSONObject("payload")?.optString("text") == text) {
            error = "此文字已有明确结果，不能重试原操作；请修改文字后再创建新收藏。"
            return
        }
        val requestEpoch = ++epoch
        try {
            // Each explicit new attempt gets a new token; old uncertain attempts cannot reach here.
            val operation = UUID.randomUUID().toString().replace("-", "")
            entry = JSONObject().put("account", account).put("operation", operation)
                .put("payload", JSONObject().put("kind", "save_text").put("operation", operation).put("text", text))
                .put("phase", "prepared")
            journal.write(requireNotNull(entry))
            persist("submitting") // Must reach durable storage before the host may send anything.
        } catch (_: Exception) {
            failedJournal = true; error = "提交日志写入失败，未调用云端；请保留现场检查。"; return
        }
        busy = true; error = null
        val command = JSONObject(requireNotNull(entry).getJSONObject("payload").toString())
        job = scope.launch {
            try {
                val reply = call(JSONObject().put("action", "cloud_favorite_write").put("account", account).put("command", command))
                coroutineContext.ensureActive()
                if (epoch != requestEpoch) return@launch
                require(reply.optString("kind") == "cloud_favorite_write" && reply.optString("account") == account)
                val result = reply.getJSONObject("cloudFavoriteWrite")
                require(result.isNull("deleteResults") && result.isNull("tagResults") && result.isNull("noteSaveIssue"))
                val phase = result.getString("outcome")
                require(phase in listOf("accepted", "rejected", "not_submitted", "needs_review"))
                if (phase in listOf("accepted", "not_submitted")) {
                    require(result.isNull("inlineSaveIssue") && result.isNull("saveRejectionCode"))
                }
                if (phase == "accepted") require(result.get("id").let { it is Number && it !is Double && it !is Float && it.toLong() in 1L..0xffff_ffffL })
                if (phase in listOf("rejected", "not_submitted")) require(result.isNull("id"))
                persist(phase, reply)
                if (phase == "accepted") {
                    // Read refresh failure must never downgrade a confirmed write to uncertainty.
                    try { onAccepted() } catch (_: Exception) { error = "保存已确认；列表刷新失败，请手动刷新。" }
                }
            } catch (cancelled: CancellationException) {
                if (epoch == requestEpoch) review()
                throw cancelled
            } catch (_: Exception) {
                if (epoch == requestEpoch) review()
            } finally {
                if (epoch == requestEpoch) { busy = false; job = null }
            }
        }
    }

    private fun review() {
        try { persist("needs_review") }
        catch (_: Exception) { failedJournal = true }
        error = "未取得可确认回执，请在云端核对；此操作禁止再次提交。"
    }
}
