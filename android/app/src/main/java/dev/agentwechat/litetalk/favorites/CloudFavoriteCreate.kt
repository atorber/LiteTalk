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
import dev.agentwechat.litetalk.i18n.tr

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
        check(prefs.edit().putString("journal", value.toString()).commit()) { tr("无法持久保存提交日志，已禁止提交。") }
    }
}

internal fun validFavoriteText(text: String): Boolean = text.isNotBlank() && text.toByteArray().size <= 8192 &&
    text.none { it.isISOControl() && it !in "\t\n\r" }

/**
 * One explicit user save. [payload] is what goes on the wire: a cloud_favorite_write command
 * for text and links, and the whole favorite_notes::Request for notes.
 */
internal sealed interface FavoriteDraft {
    val kind: String
    val fingerprint: String
    fun problem(): String?
    fun payload(account: String, operation: String): JSONObject
}

internal data class FavoriteTextDraft(val text: String) : FavoriteDraft {
    override val kind = "save_text"
    override val fingerprint: String get() = text
    override fun problem(): String? = if (validFavoriteText(text)) null else tr("请输入 1–8192 字节的有效文字。")
    override fun payload(account: String, operation: String): JSONObject =
        JSONObject().put("kind", "save_text").put("operation", operation).put("text", text)
}

internal data class FavoriteLinkDraft(val title: String, val address: String) : FavoriteDraft {
    override val kind = "save_link"
    override val fingerprint: String get() = title.trim() + "\n" + address.trim()
    override fun problem(): String? = FavoriteWrites.linkProblem(title, address)
    override fun payload(account: String, operation: String): JSONObject =
        JSONObject().put("kind", "save_link").put("operation", operation)
            .put("title", title.trim()).put("address", address.trim())
}

/** A note keeps the media anchors it already had; new media is not attachable in this revision. */
internal data class FavoriteNoteDraft(
    val text: String,
    val version: FavoriteNoteVersion?,
    val keptAnchors: List<String> = emptyList(),
) : FavoriteDraft {
    override val kind = "note"
    override val fingerprint: String get() =
        (version?.revision ?: "new") + "\n" + text + "\n" + keptAnchors.joinToString(",")
    override fun problem(): String? = FavoriteNoteRules.blocksProblem(FavoriteNoteRules.blocks(text, keptAnchors))
    override fun payload(account: String, operation: String): JSONObject =
        if (version == null) FavoriteNoteRequests.create(account, operation, FavoriteNoteRules.blocks(text, keptAnchors))
        else FavoriteNoteRequests.edit(account, operation, version, FavoriteNoteRules.blocks(text, keptAnchors))
}

/**
 * A durable single-flight journal for every cloud favorite create (text, link, note).
 * Recovery and uncertainty never trigger a write request: a needs_review entry stays locked
 * until the user confirms the cloud state.
 */
internal class FavoriteCreator(private val account: String, private val journal: FavoriteCreateJournal) {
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
            entry = journal.read()?.also { validate(it) }
            if (phase == "submitting") persist("needs_review")
        } catch (_: Exception) {
            failedJournal = true
            error = tr("提交日志无法读取，已禁止再次保存以避免重复。")
        }
    }

    private fun validate(entry: JSONObject) {
        require(entry.getString("account") == account)
        val operation = entry.getString("operation")
        require(validFavoriteOperation(operation))
        val payload = entry.getJSONObject("payload")
        require(payload.getString("operation") == operation)
        when (entry.getString("kind")) {
            "save_text" -> {
                require(payload.getString("kind") == "save_text")
                require(validFavoriteText(payload.getString("text")))
            }
            "save_link" -> {
                require(payload.getString("kind") == "save_link")
                require(FavoriteWrites.linkProblem(payload.getString("title"), payload.getString("address")) == null)
            }
            "note" -> {
                require(payload.getString("account") == account)
                val plan = payload.getJSONObject("plan")
                require(FavoriteNoteRules.blocksProblem(FavoriteNoteRequests.parseBlocks(plan.getJSONArray("blocks"))) == null)
                when (plan.getString("kind")) {
                    "create" -> require(!plan.has("version"))
                    "edit" -> require(FavoriteNoteVersion.parse(plan.getJSONObject("version"))?.valid == true)
                    else -> throw IllegalArgumentException(tr("未知笔记计划"))
                }
            }
            else -> throw IllegalArgumentException(tr("未知收藏草稿类型"))
        }
        require(entry.getString("phase") in PHASES)
    }

    private fun persist(phase: String, receipt: FavoriteWriteReceipt? = null) {
        val next = JSONObject(requireNotNull(entry).toString()).put("phase", phase)
        if (receipt != null) {
            val retained = JSONObject().put("outcome", receipt.outcome)
            receipt.id?.let { retained.put("id", it) }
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
            catch (_: Exception) { failedJournal = true; error = tr("提交状态无法保存；请核对云端，禁止重复保存。") }
        }
        busy = false
    }

    fun submit(
        scope: CoroutineScope,
        draft: FavoriteDraft,
        online: Boolean,
        sessionReady: Boolean,
        send: suspend (JSONObject) -> JSONObject?,
        onAccepted: () -> Unit,
    ) {
        if (!foreground || !online || !sessionReady || !canCreate) {
            error = tr("当前无法保存：请保持前台、联网并先成功读取云端收藏；待核对操作不能重发。")
            return
        }
        val problem = draft.problem()
        if (problem != null) { error = problem; return }
        if (phase in listOf("accepted", "rejected") && entry?.optString("fingerprint") == draft.fingerprint) {
            error = tr("这份内容已有明确结果，不能重试原操作；请修改内容后再创建新收藏。")
            return
        }
        val requestEpoch = ++epoch
        val body = try {
            // Each explicit new attempt gets a new token; old uncertain attempts cannot reach here.
            val operation = UUID.randomUUID().toString().replace("-", "")
            val payload = draft.payload(account, operation)
            entry = JSONObject().put("account", account).put("operation", operation).put("kind", draft.kind)
                .put("fingerprint", draft.fingerprint).put("payload", payload).put("phase", "prepared")
            journal.write(requireNotNull(entry))
            persist("submitting") // Must reach durable storage before the host may send anything.
            JSONObject(requireNotNull(entry).getJSONObject("payload").toString())
        } catch (_: Exception) {
            failedJournal = true; error = tr("提交日志写入失败，未调用云端；请保留现场检查。"); return
        }
        busy = true; error = null
        job = scope.launch {
            try {
                val reply = send(body)
                coroutineContext.ensureActive()
                if (epoch != requestEpoch) return@launch
                if (reply == null) { review(); return@launch }
                val receipt = FavoriteWriteReceipt.parse(reply, account)
                if (draft.kind != "note") {
                    require(receipt.deleteResults.isEmpty() && receipt.tagResults.isEmpty())
                    if (receipt.outcome == "accepted" || receipt.outcome == "not_submitted") {
                        require(receipt.inlineSaveIssue == null && receipt.saveRejectionCode == null)
                    }
                    if (receipt.outcome == "accepted") require(receipt.id != null)
                    if (receipt.outcome == "rejected" || receipt.outcome == "not_submitted") require(receipt.id == null)
                }
                persist(receipt.outcome, receipt)
                if (receipt.accepted) {
                    // Read refresh failure must never downgrade a confirmed write to uncertainty.
                    try { onAccepted() } catch (_: Exception) { error = tr("保存已确认；列表刷新失败，请手动刷新。") }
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
        error = tr("未取得可确认回执，请在云端核对；此操作禁止再次提交。")
    }

    private companion object {
        val PHASES = listOf("prepared", "submitting", "needs_review", "accepted", "rejected", "not_submitted")
    }
}