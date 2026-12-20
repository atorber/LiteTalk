package dev.agentwechat.litetalk.moments

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.storage.MessageStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** Host bridge for the moments interaction inbox. Implemented by the workspace controller. */
internal interface MomentsInteractionsHost {
    val account: String
    val connected: Boolean
    suspend fun momentsSync(key: ByteArray?): JSONObject?
    suspend fun markNoticesRead(through: Long): JSONObject?
    /** Runs [block] against the account store; null means the store call failed. */
    suspend fun <T> store(block: suspend (MessageStore) -> T): T?
}

/**
 * Accumulates moments interactions from moments_sync replies, persists the ledger via
 * MessageStore (one blob per account, optimistic concurrency), and applies the local-first
 * read protocol for moment notices. Nothing is ever applied to memory before it is persisted.
 */
internal class MomentsInteractionsController(
    private val host: MomentsInteractionsHost,
    private val scope: CoroutineScope,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** 本次同步新到、且计入未读的互动（不含自己产生的），提交台账成功后才回调。 */
    private val onFresh: (List<MomentsInteractionsModel.Interaction>) -> Unit = {},
) {
    internal var state by mutableStateOf(MomentsInteractionsModel.State(null, emptyList(), emptySet(), 0, emptySet()))
        private set
    internal var message by mutableStateOf<String?>(null)
        private set
    internal var markingRead by mutableStateOf(false)
        private set
    internal var syncing by mutableStateOf(false)
        private set
    private var syncJob: Job? = null
    private var started = false
    /** 最近一次成功读出或写入的台账原文；提交时用它做乐观并发校验。 */
    private var blob: ByteArray? = null

    internal val unreadCount: Int get() = state.unreadIds.size

    internal fun start() {
        if (started) return
        started = true
        scope.launch {
            val loaded = host.store { it.loadMomentsLedger() } ?: return@launch
            val decoded = runCatching { MomentsInteractionsModel.decode(loaded) }.getOrNull() ?: return@launch
            blob = loaded
            state = decoded
        }
    }

    internal fun cancel() {
        syncJob?.cancel(); syncJob = null; syncing = false
    }

    /** 持久化 [next]；成功后才更新内存状态。 */
    private suspend fun commit(next: MomentsInteractionsModel.State): Boolean {
        val encoded = MomentsInteractionsModel.encode(next)
        val stored = host.store { it.commitMomentsLedger(blob, encoded); true } == true
        if (stored) blob = encoded
        return stored
    }

    /** One moments_sync per trigger; has_more is not chased. Returns false when the sync did not start. */
    internal fun sync(): Boolean {
        if (syncJob?.isActive == true) return false
        if (!host.connected || host.account.isBlank()) { message = tr("未连接，稍后再试。"); return false }
        syncJob = scope.launch {
            syncing = true
            try {
                val prior = state
                val reply = runCatching { host.momentsSync(prior.syncKey) }.getOrNull()
                if (reply == null) { message = tr("朋友圈互动同步失败，稍后再试。"); return@launch }
                val parsed = try {
                    MomentsInteractionsModel.parseSync(reply, host.account)
                } catch (error: IllegalArgumentException) {
                    message = tr("朋友圈互动同步回执无效。")
                    return@launch
                }
                // 游标只能前进；回包把已有游标丢掉说明这份回执不可信。
                if (parsed.nextKey == null && prior.syncKey != null) {
                    message = tr("朋友圈互动同步回执无效。")
                    return@launch
                }
                val merged = MomentsInteractionsModel.merge(prior, parsed, host.account)
                if (!commit(merged)) { message = tr("朋友圈互动及同步进度未保存，稍后重试。"); return@launch }
                state = merged
                message = null
                val priorIds = prior.interactions.mapTo(HashSet()) { it.id }
                val fresh = parsed.interactions.filter {
                    it.id !in priorIds && it.fromUsername != host.account && it.id in merged.unreadIds
                }
                if (fresh.isNotEmpty()) onFresh(fresh)
            } finally {
                syncing = false
            }
        }
        return true
    }

    /** Local-first mark all read; the protocol is only sent when the watermark actually advanced. */
    internal fun markAllRead() {
        if (markingRead) return
        val current = state
        val candidate = MomentsInteractionsModel.markAllRead(current) ?: run { message = null; return }
        val advanced = candidate.readThrough > current.readThrough
        markingRead = true
        scope.launch {
            try {
                if (!commit(candidate)) { message = tr("未能保存已读状态，请稍后重试。"); return@launch }
                state = candidate
                val through = candidate.readThrough
                if (!advanced || through <= 0) { message = null; return@launch }
                // through 超过服务端允许的时钟上界时整包会被拒；本机已读即可，不再发协议。
                if (through > nowSeconds() + 300) {
                    message = tr("已在本机标为已读，其他设备尚未确认。")
                    return@launch
                }
                message = tr("正在同步已读状态…")
                val reply = runCatching { host.markNoticesRead(through) }.getOrNull()
                val accepted = reply != null &&
                    reply.optString("kind") == "moment_notices_read" && reply.optBoolean("accepted")
                message = if (accepted) tr("已读状态已同步。") else tr("已在本机标为已读，其他设备尚未确认。")
            } finally {
                markingRead = false
            }
        }
    }

    /** Local clear of the interaction list; no protocol is sent. */
    internal fun clearLocal() {
        val cleared = MomentsInteractionsModel.clearLocal(state)
        scope.launch {
            if (!commit(cleared)) { message = tr("未能保存互动记录，请稍后重试。"); return@launch }
            state = cleared
            message = null
        }
    }

    /** 单条已读：先写台账，成功后调用方才可以跳转。 */
    internal suspend fun markRead(interactionId: String): Boolean {
        val updated = MomentsInteractionsModel.markRead(state, interactionId)
        if (updated === state) return true
        if (!commit(updated)) { message = tr("未能保存互动记录，请稍后重试。"); return false }
        state = updated
        return true
    }
}
