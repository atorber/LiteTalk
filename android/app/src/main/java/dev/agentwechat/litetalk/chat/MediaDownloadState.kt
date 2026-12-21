package dev.agentwechat.litetalk.chat

import dev.agentwechat.litetalk.native.MessageFileReader
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 统一媒体下载按钮的状态机（纯 Kotlin，无 Compose / Android 依赖）。
 *
 * 状态与网页端 `media-download-button.tsx` 一致：
 * `ready / pending / downloading / saving / unavailable / failed`。
 *
 * 设计要点：
 * - 任何事件都不会让状态机抛异常；不合法的事件被**忽略**（幂等），
 *   因为下载回调、生命周期与用户点击会并发到达，UI 线程来不及逐一对账。
 * - `pending` 表示已经发起、但还拿不到字节进度（当前宿主没有进度回调，
 *   见报告）；`downloading` 表示有进度或明确处于传输阶段。
 * - 取消回到 `ready` 且清空进度/错误；失败回到 `failed` 并保留可读错误，
 *   重试直接用 [MediaDownloadEvent.BeginDownload] 即可。
 * - 下载完成后回到 `ready`：临时文件由对话框自己持有并展示「另存为」，
 *   状态机只负责按钮本身。
 */
internal enum class MediaDownloadPhase {
    READY,
    PENDING,
    DOWNLOADING,
    SAVING,
    UNAVAILABLE,
    FAILED,
}

internal data class MediaDownloadState(
    val phase: MediaDownloadPhase = MediaDownloadPhase.READY,
    /** 0f..1f；null 表示进度未知（不确定进度条）。 */
    val progress: Float? = null,
    /** 附加说明，例如「已保存到所选位置」「已取消」。 */
    val detail: String? = null,
    /** 失败原因（可读中文），仅 `failed` 使用。 */
    val error: String? = null,
    /** 不可用原因（可读中文），仅 `unavailable` 使用。 */
    val unavailableReason: String? = null,
) {
    val busy: Boolean
        get() = phase == MediaDownloadPhase.PENDING ||
            phase == MediaDownloadPhase.DOWNLOADING ||
            phase == MediaDownloadPhase.SAVING

    /** 现在能不能点主按钮开始下载 / 重试。 */
    val canStart: Boolean
        get() = phase == MediaDownloadPhase.READY || phase == MediaDownloadPhase.FAILED

    /** 现在能不能取消（只有进行中的阶段可取消）。 */
    val canCancel: Boolean get() = busy

    /** 主按钮文案。 */
    val label: String get() = MediaDownloadMachine.label(this)
}

internal sealed interface MediaDownloadEvent {
    /**
     * 开始下载。[progress] 为 null 表示暂时没有字节进度；
     * 部分下载链路（例如有界下载只给最终结果）可以后续再补
     * [Progress]。
     */
    data class BeginDownload(val progress: Float? = null) : MediaDownloadEvent

    /** 已知字节进度（0f..1f，越界会被收拢）。 */
    data class Progress(val fraction: Float) : MediaDownloadEvent

    /** 下载与校验完成，临时文件就绪（对话框此时展示另存为）。 */
    data object DownloadVerified : MediaDownloadEvent

    /** 开始把临时文件写入用户选定的位置（SAF）。 */
    data object BeginSaving : MediaDownloadEvent

    /** 写入完成。 */
    data object Saved : MediaDownloadEvent

    /** 用户取消，或生命周期把它取消了。 */
    data object Cancel : MediaDownloadEvent

    /** 失败，带可读原因；可重试。 */
    data class Fail(val message: String) : MediaDownloadEvent

    /** 这条消息根本不能下载（大小未知 / 超出上限 / 仍在上传…）。 */
    data class Unavailable(val reason: String) : MediaDownloadEvent

    /** 重置回初始状态（例如切换到另一条消息）。 */
    data object Reset : MediaDownloadEvent
}

internal object MediaDownloadMachine {
    fun reduce(state: MediaDownloadState, event: MediaDownloadEvent): MediaDownloadState = when (event) {
        is MediaDownloadEvent.BeginDownload -> when (state.phase) {
            // 已经在下 / 已经不可下载时，重复点击不能把状态打回 ready。
            MediaDownloadPhase.UNAVAILABLE, MediaDownloadPhase.DOWNLOADING, MediaDownloadPhase.SAVING,
            -> state
            // 还没有字节进度时又来了带进度的开始：按同一次下载的进度通知补齐。
            MediaDownloadPhase.PENDING -> if (event.progress == null) state else state.copy(
                phase = MediaDownloadPhase.DOWNLOADING,
                progress = event.progress.coerceIn(0f, 1f),
            )
            // 下载完成后的 ready 会带着「已就绪」的 detail，重新发起时清掉。
            MediaDownloadPhase.READY, MediaDownloadPhase.FAILED -> MediaDownloadState(
                phase = if (event.progress == null) MediaDownloadPhase.PENDING else MediaDownloadPhase.DOWNLOADING,
                progress = event.progress?.coerceIn(0f, 1f),
            )
        }

        is MediaDownloadEvent.Progress -> when (state.phase) {
            MediaDownloadPhase.PENDING, MediaDownloadPhase.DOWNLOADING -> state.copy(
                phase = MediaDownloadPhase.DOWNLOADING,
                progress = event.fraction.coerceIn(0f, 1f),
                error = null,
            )
            else -> state
        }

        MediaDownloadEvent.DownloadVerified -> when (state.phase) {
            MediaDownloadPhase.PENDING, MediaDownloadPhase.DOWNLOADING -> MediaDownloadState(
                phase = MediaDownloadPhase.READY,
                detail = tr("已下载并校验"),
            )
            else -> state
        }

        // 能否另存为由调用方判断（例如文件对话框要求临时文件已就绪）；状态机只管传输阶段。
        MediaDownloadEvent.BeginSaving -> when (state.phase) {
            MediaDownloadPhase.READY, MediaDownloadPhase.FAILED -> MediaDownloadState(
                phase = MediaDownloadPhase.SAVING,
            )
            else -> state
        }

        MediaDownloadEvent.Saved -> when (state.phase) {
            MediaDownloadPhase.SAVING -> MediaDownloadState(
                phase = MediaDownloadPhase.READY,
                detail = tr("已保存到所选位置"),
            )
            else -> state
        }

        MediaDownloadEvent.Cancel -> if (state.busy) {
            MediaDownloadState(phase = MediaDownloadPhase.READY, detail = tr("已取消"))
        } else {
            state
        }

        is MediaDownloadEvent.Fail -> if (state.busy) {
            MediaDownloadState(phase = MediaDownloadPhase.FAILED, error = event.message)
        } else {
            state
        }

        is MediaDownloadEvent.Unavailable -> if (state.busy) {
            state
        } else {
            MediaDownloadState(phase = MediaDownloadPhase.UNAVAILABLE, unavailableReason = event.reason)
        }

        MediaDownloadEvent.Reset -> MediaDownloadState()
    }

    /** 主按钮文案；状态机之外只读这里，避免各处自行拼中文。 */
    fun label(state: MediaDownloadState): String = when (state.phase) {
        MediaDownloadPhase.READY -> tr("下载")
        MediaDownloadPhase.PENDING -> tr("准备下载…")
        MediaDownloadPhase.DOWNLOADING -> state.progress?.let { tr("下载中 {0}%", (it * 100).toInt()) } ?: tr("下载中…")
        MediaDownloadPhase.SAVING -> tr("保存中…")
        MediaDownloadPhase.UNAVAILABLE -> tr("不可下载")
        MediaDownloadPhase.FAILED -> tr("重试")
    }
}

/** 下载入口是否可用的原因；[Unavailable] 时对话框不发起网络请求。 */
internal sealed interface MediaDownloadAvailability {
    data object Ready : MediaDownloadAvailability
    data class Unavailable(val reason: String) : MediaDownloadAvailability
}

/**
 * 文件对话框当前的「主按钮」应该做什么。
 *
 * 下载状态机只描述传输本身；文件对话框在 `ready` 里还有两步本地动作
 * （选保存位置、开始写入），所以主按钮由这里单独推导，避免把文件专属
 * 流程塞进通用状态机。
 */
internal enum class MediaFileAction(private val rawLabel: String) {
    DOWNLOAD("下载"),
    CHOOSE_DESTINATION("另存为"),
    EXPORT("导出到所选位置"),
    RETRY("重试"),
    BLOCKED("不可下载");

    /** 展示文案按当前语言求值（枚举常量只初始化一次，不能在构造时缓存译文）。 */
    val label: String get() = tr(rawLabel)
    val enabled: Boolean get() = this != BLOCKED
}

/**
 * @param hasResult 已下载并校验过（临时文件就绪）
 * @param hasDestination 已选好 SAF 目标位置（等待写入）
 */
internal fun mediaFileAction(
    state: MediaDownloadState,
    hasResult: Boolean,
    hasDestination: Boolean,
): MediaFileAction = when {
    state.phase == MediaDownloadPhase.UNAVAILABLE -> MediaFileAction.BLOCKED
    state.busy -> MediaFileAction.BLOCKED
    !hasResult -> if (state.phase == MediaDownloadPhase.FAILED) MediaFileAction.RETRY else MediaFileAction.DOWNLOAD
    hasDestination -> if (state.phase == MediaDownloadPhase.FAILED) MediaFileAction.RETRY else MediaFileAction.EXPORT
    else -> if (state.phase == MediaDownloadPhase.FAILED) MediaFileAction.RETRY else MediaFileAction.CHOOSE_DESTINATION
}

/**
 * 下载前的本地判定（不发网络、不信任 UI 快照之外的信息）。
 *
 * 规则与 `native/MessageFileReader.kt` 的 `prepare()` 一致，只是一份**更早**的
 * 可读提示：缺 `attachedFile`、`byteCount` 不在 1..32MiB、`protectedPacket`
 * 缺失或仍在 `uploading`，都在点击前就标成不可下载，避免用户点了才看到
 * 内部错误码。
 */
internal object MediaDownloadPrecheck {
    fun evaluate(payload: String?): MediaDownloadAvailability {
        val root = runCatching { JSONObject(payload.orEmpty()) }.getOrNull()
            ?: return MediaDownloadAvailability.Unavailable(tr("消息内容无法解析，暂不能下载。"))
        if (root.optBoolean("recalled")) return MediaDownloadAvailability.Unavailable(tr("消息已撤回，不能下载。"))
        val attached = root.optJSONObject("attachedFile")
            ?: return MediaDownloadAvailability.Unavailable(tr("此消息没有可下载的文件。"))
        if (attached.optBoolean("uploading")) {
            return MediaDownloadAvailability.Unavailable(tr("文件仍在上传，完成后才能下载。"))
        }
        val bytes = when (val raw = attached.opt("byteCount")) {
            is Number -> raw.toLong()
            else -> null
        }
        if (bytes == null || bytes <= 0L) {
            return MediaDownloadAvailability.Unavailable(tr("文件大小未知，暂不能下载。"))
        }
        if (bytes > MessageFileReader.MAX_BYTES) {
            return MediaDownloadAvailability.Unavailable(tr("文件超过 32MB，当前版本不能下载。"))
        }
        val packet = attached.opt("protectedPacket") as? String
        if (packet.isNullOrEmpty()) {
            return MediaDownloadAvailability.Unavailable(tr("文件尚未就绪，暂不能下载。"))
        }
        return MediaDownloadAvailability.Ready
    }
}
