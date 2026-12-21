package dev.agentwechat.litetalk.migration

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Chat-migration state machine ported from iOS ChatMigrationPanel
 * (ios/App/FinderAndUtilitiesPanels.swift:2123-2702).
 *
 * Pure Kotlin + org.json: no android.* types. All state is Compose snapshot state;
 * persistence is delegated to [onImportBatch] / [onCacheMedia].
 */
@Stable
internal class MigrationController(
    private val scope: CoroutineScope,
    private val call: suspend (JSONObject) -> JSONObject,
    connected: Boolean = true,
    private val pcName: String = "LiteTalk",
    private val localIps: () -> List<String> = { emptyList() },
    private val stagingRoot: String,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val pollDelayMillis: (MigrationProgress) -> Long = { p ->
        if (p.drainedAll) DRAINED_POLL_DELAY_MS else ACTIVE_POLL_DELAY_MS
    },
    private val onImportBatch: suspend (List<JSONObject>, Map<String, String>) -> Int = { _, _ -> 0 },
    private val onCacheMedia: suspend (List<MigrationMediaImport>) -> Int = { _ -> 0 },
) {
    var connected by mutableStateOf(connected)
    var qrInput by mutableStateOf("")
    var inspectedQr by mutableStateOf<MigrationQrSummary?>(null)

    var resolving by mutableStateOf(false)
        private set
    var connectInfo by mutableStateOf<MigrationConnectInfo?>(null)
        private set
    var progress by mutableStateOf<MigrationProgress?>(null)
        private set
    var isImporting by mutableStateOf(false)
        private set
    var initiatedFromMobile by mutableStateOf(false)
        private set
    var activeMobileServerId by mutableStateOf<String?>(null)
        private set
    var totalCommittedMessages by mutableStateOf(0)
        private set
    var totalCachedMedia by mutableStateOf(0)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    private var pollJob: Job? = null

    /**
     * iOS `.task` port: resume an in-flight migration from the poll snapshot, otherwise accept a
     * pending mobile request, otherwise resolve [initialQrPayload].
     */
    suspend fun bootstrap(
        initialQrPayload: String? = "",
        incoming: IncomingMobileMigrationEvent? = null,
    ) {
        if (!connected) return

        val polled = pollOnce()
        if (polled is MigrationResult.Ok) {
            val p = polled.value
            if (p.active || p.messages.isNotEmpty() || p.mediaImports.isNotEmpty()) {
                val shouldContinue = applyPoll(p)
                if (shouldContinue) {
                    isImporting = true
                    startPolling()
                }
                return
            }
        }

        if (incoming != null && connectInfo == null && !isImporting) {
            acceptMobileExport(incoming)
            return
        }

        val initial = initialQrPayload.orEmpty().trim()
        if (initial.isNotEmpty() && qrInput.isEmpty() && connectInfo == null) {
            qrInput = initial
            submitQr(initial)
        }
    }

    /** Inspect (best effort) then resolve a migration QR payload from the scanner or manual entry. */
    suspend fun submitQr(raw: String = qrInput) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        qrInput = trimmed
        if (!connected) {
            errorMessage = migrationErrorMessage("not_connected")
            return
        }
        resolving = true
        errorMessage = null
        connectInfo = null
        try {
            inspectedQr = MigrationQrInspector.inspect(trimmed)
            try {
                val preview = MigrationResponses.inspectQr(call(MigrationRequests.inspectQr(trimmed)))
                if (preview is MigrationResult.Ok) inspectedQr = preview.value
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Preview only; migration_resolve_qr below is authoritative.
            }
            val result = try {
                MigrationResponses.resolveQr(call(MigrationRequests.resolveQr(trimmed)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MigrationResult.Error("transport_unavailable")
            }
            when (result) {
                is MigrationResult.Ok -> connectInfo = result.value
                is MigrationResult.Error -> errorMessage = actionErrorMessage(result.message, tr("解析迁移连接信息失败"))
            }
        } finally {
            resolving = false
        }
    }

    /** Start receiving from the source phone (migration_start), then poll until done. */
    suspend fun startImport(info: MigrationConnectInfo? = connectInfo) {
        val target = info ?: return
        if (!connected) {
            errorMessage = migrationErrorMessage("not_connected")
            return
        }
        errorMessage = null
        progress = null
        totalCommittedMessages = 0
        totalCachedMedia = 0
        val staging = MigrationStaging.phoneImportDir(stagingRoot, target.ticketId)
        val result = try {
            MigrationResponses.start(call(MigrationRequests.start(target.ticketId, staging)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            MigrationResult.Error("transport_unavailable")
        }
        when (result) {
            is MigrationResult.Ok -> {
                isImporting = true
                startPolling()
            }
            is MigrationResult.Error -> errorMessage = actionErrorMessage(result.message, tr("无法启动局域网迁移"))
        }
    }

    /** Accept an incoming mobile-side export request (migration_accept_mobile) and start polling. */
    suspend fun acceptMobileExport(event: IncomingMobileMigrationEvent) {
        if (!connected) {
            errorMessage = migrationErrorMessage("not_connected")
            return
        }
        initiatedFromMobile = true
        resolving = true
        errorMessage = null
        progress = null
        totalCommittedMessages = 0
        totalCachedMedia = 0
        try {
            val staging = MigrationStaging.mobileReceiveDir(stagingRoot, nowSeconds())
            val request = MigrationRequests.acceptMobile(
                phoneIp = event.phoneIp.orEmpty(),
                contactName = event.contactName.orEmpty(),
                scene = event.scene,
                pcName = pcName,
                wifiName = "",
                localIps = localIps(),
                stagingDir = staging,
            )
            val result = try {
                MigrationResponses.acceptMobile(call(request))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                MigrationResult.Error("transport_unavailable")
            }
            when (result) {
                is MigrationResult.Ok -> {
                    connectInfo = result.value
                    activeMobileServerId = result.value.sessionId
                    isImporting = true
                    startPolling()
                }
                is MigrationResult.Error ->
                    errorMessage = actionErrorMessage(result.message, tr("无法建立移动端聊天记录接收服务"))
            }
        } finally {
            resolving = false
        }
    }

    /** Stop an active import (iOS cancelImport): cancel locally or notify the phone, then refresh. */
    suspend fun cancelImport() {
        cancelPolling()
        if (initiatedFromMobile) {
            notifyMobileStop(code = 19)
        } else {
            cancelPhoneMigrationQuietly()
        }
        isImporting = false
        val refreshed = pollOnce()
        if (refreshed is MigrationResult.Ok) progress = refreshed.value
    }

    /** Send migration_notify_stop (code 19/20). Errors are intentionally swallowed. */
    suspend fun notifyMobileStop(code: Long = 19, serverId: String? = null) {
        val sid = serverId?.takeIf { it.isNotBlank() } ?: activeMobileServerId.orEmpty()
        try {
            call(MigrationRequests.notifyStop(code = code, serverId = sid))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Apply one poll snapshot (iOS applyMigrationPoll). Returns true when polling should continue.
     * Exposed as internal so host unit tests can drive the state machine directly.
     */
    internal suspend fun applyPoll(p: MigrationProgress): Boolean {
        progress = p
        val batch = p.messages
        val titles = p.sessionTitles
        val media = p.mediaImports

        if (batch.isNotEmpty() || titles.isNotEmpty()) {
            try {
                val inserted = onImportBatch(batch, titles)
                totalCommittedMessages += inserted
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorMessage = tr("写入本地聊天记录失败，请重试。")
                isImporting = false
                cancelPhoneMigrationQuietly()
                return false
            }
        }
        if (media.isNotEmpty()) {
            totalCachedMedia += onCacheMedia(media)
        }
        if (!p.errorMessage.isNullOrBlank()) {
            errorMessage = p.errorMessage
            isImporting = false
            return false
        }
        if (p.finished || p.cancelled || (!p.active && p.drainedAll)) {
            isImporting = false
            return false
        }
        return true
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch { pollLoop() }
    }

    private suspend fun pollLoop() {
        while (true) {
            when (val result = pollOnce()) {
                is MigrationResult.Ok -> {
                    if (!applyPoll(result.value)) return
                    delay(pollDelayMillis(result.value))
                }
                is MigrationResult.Error -> {
                    errorMessage = actionErrorMessage(result.message, tr("读取迁移进度失败"))
                    isImporting = false
                    if (progress?.active == true) progress = null
                    return
                }
            }
        }
    }

    private suspend fun pollOnce(): MigrationResult<MigrationProgress> = try {
        MigrationResponses.poll(call(MigrationRequests.poll()))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        MigrationResult.Error("transport_unavailable")
    }

    private suspend fun cancelPolling() {
        val job = pollJob
        pollJob = null
        job?.cancelAndJoin()
    }

    private suspend fun cancelPhoneMigrationQuietly() {
        try {
            call(MigrationRequests.cancel())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Wait for the polling loop to finish (host tests / lifecycle helpers). */
    suspend fun awaitPolling() {
        pollJob?.join()
    }

    /** Cancel polling when the panel leaves composition (iOS .onDisappear: pollTask?.cancel()). */
    fun dispose() {
        pollJob?.cancel()
        pollJob = null
    }

    private fun actionErrorMessage(raw: String, fallback: String): String =
        if (raw == "malformed_reply") fallback else migrationErrorMessage(raw)

    companion object {
        const val ACTIVE_POLL_DELAY_MS = 50L
        const val DRAINED_POLL_DELAY_MS = 300L
    }
}

/** Short Rust error codes mapped to the same Chinese copy the rest of the app uses. */
internal fun migrationErrorMessage(raw: String): String = when (raw) {
    "not_connected" -> tr("当前未连接微信账号")
    "busy" -> tr("微信正忙，请稍后重试。")
    "invalid_state" -> tr("微信连接当前不可用，请重新连接账号。")
    "transport_unavailable" -> tr("无法连接微信，请检查网络后重试。")
    "expired" -> tr("操作已过期，请返回后重新进入。")
    "cancelled" -> tr("操作已取消。")
    "approval_required", "session_rejected" -> tr("登录状态已失效，请重新连接微信账号。")
    "invalid_page" -> tr("功能暂不可用，请更新后重试。")
    "invalid_request", "malformed_reply", "unexpected_kind" -> tr("微信返回的数据无法识别，请稍后重试。")
    "" -> tr("请求失败，请稍后重试。")
    else -> raw
}
