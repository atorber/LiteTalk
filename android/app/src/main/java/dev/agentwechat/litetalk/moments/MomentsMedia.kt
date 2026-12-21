package dev.agentwechat.litetalk.moments

import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.native.MomentsMediaReader
import org.json.JSONObject
import kotlin.math.min

/**
 * 朋友圈/评论媒体下载的请求与回执层（对应 iOS NativeWorkspace.fetchMomentMedia、
 * MomentMediaFailure 与 MomentMediaDiagnostic）。control 不含 URL：Rust 从已认证的朋友圈快照
 * 解析来源地址，并校验 account/generation/post/version。
 */
internal object MomentsMedia {
    const val MAX_CONTROL_BYTES = 4096
    /** 与 iOS 一致：单次落盘上限 32 MiB（channels_playback::MAX_BYTES）。 */
    const val MAX_FILE_BYTES = 32L * 1024L * 1024L
    val KINDS = setOf("image", "video", "sticker")
    private val COMMENT_KINDS = setOf("image", "emoji")
    private val STAGES = setOf(
        "url", "dns", "route", "connect", "tls", "headers", "http", "body", "limit",
        "resolve", "decode", "format", "storage", "cancelled", "local",
    )
    private val TRANSIENT_STAGES = setOf("route", "dns", "connect")

    /** 待下载目标：动态 id + 版本 + 条目索引；评论媒体另带评论索引与种类（image/emoji）。 */
    data class Target(
        val post: String,
        val version: String,
        val index: Int,
        val preview: Boolean,
        val commentIndex: Int? = null,
        val commentKind: String? = null,
    ) {
        val isComment: Boolean get() = commentIndex != null
        /** 同一账号内唯一：动态|版本|评论位置|种类|索引|是否预览。 */
        val key: String
            get() = post + "|" + version + "|" + (commentIndex?.toString() ?: "post") + "|" +
                (commentKind ?: "") + "|" + index + "|" + preview
    }

    class Rejected(message: String) : Exception(message)

    fun target(post: MomentPost, media: MomentMedia, preview: Boolean): Target? =
        if (media.loadable(preview)) Target(post.id, post.version, media.index, preview) else null

    fun commentImageTarget(post: MomentPost, commentIndex: Int, image: MomentCommentImage, preview: Boolean): Target? =
        if (image.loadable(preview)) Target(post.id, post.version, image.index, preview, commentIndex, "image") else null

    fun commentEmojiTarget(post: MomentPost, commentIndex: Int, emoji: MomentCommentEmoji, preview: Boolean): Target? =
        if (emoji.valid && emoji.available) Target(post.id, post.version, emoji.index, preview, commentIndex, "emoji") else null

    /** 生成 control：{account, generation, post, version, index, preview[, comment_index, comment_kind]}。 */
    fun control(account: String, generation: Long, target: Target): ByteArray {
        if (account.isBlank() || generation <= 0L) throw Rejected(tr("朋友圈媒体下载缺少会话"))
        val kind = target.commentKind
        if (kind != null && kind !in COMMENT_KINDS) throw Rejected(tr("朋友圈评论媒体种类无效"))
        if ((target.commentIndex == null) != (kind == null)) throw Rejected(tr("朋友圈评论媒体目标不完整"))
        val json = JSONObject()
            .put("account", account)
            .put("generation", generation)
            .put("post", target.post)
            .put("version", target.version)
            .put("index", target.index)
            .put("preview", target.preview)
        target.commentIndex?.let { json.put("comment_index", it).put("comment_kind", kind) }
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_CONTROL_BYTES) throw Rejected(tr("朋友圈媒体请求过大"))
        return bytes
    }

    data class Receipt(val bytes: Long, val sha256: String, val kind: String)

    /** 解析 xm_session_fetch_moments_into 的回执：verifiedFile 校验通过才返回 Receipt，否则抛 Rejected。 */
    fun receipt(payload: ByteArray): Receipt {
        val json = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()
            ?: throw Rejected(tr("朋友圈媒体下载未取得有效回执"))
        when (json.optString("kind")) {
            "verifiedFile" -> {
                val verified = json.optJSONObject("verifiedFile") ?: throw Rejected(tr("朋友圈媒体下载回执缺少校验信息"))
                val byteCount = verified.optLong("byteCount", -1L)
                val sha256 = verified.optString("sha256")
                val kind = json.optString("momentsMediaKind")
                if (byteCount !in 1..MAX_FILE_BYTES) throw Rejected(tr("朋友圈媒体回执长度无效"))
                if (sha256.length != 64 || !sha256.all { it in '0'..'9' || it in 'a'..'f' }) throw Rejected(tr("朋友圈媒体回执校验值无效"))
                if (kind !in KINDS) throw Rejected(tr("朋友圈媒体回执种类无效"))
                return Receipt(byteCount, sha256, kind)
            }
            "error" -> {
                val error = json.optJSONObject("momentsMediaError")
                throw Rejected(
                    Failure(
                        code = json.optString("error"),
                        stage = error?.optString("stage").orEmpty(),
                        httpStatus = error?.optInt("http_status")?.takeIf { it != 0 },
                        cdnErrno = error?.optInt("cdn_errno")?.takeIf { it != 0 },
                        host = error?.optString("host").orEmpty(),
                    ).message,
                )
            }
            else -> throw Rejected(tr("朋友圈媒体下载未取得有效回执"))
        }
    }

    /**
     * 与 iOS MomentMediaFailure 一致：有诊断信息时显示 [M-<STAGE>] HTTP n · CDN n · host 标签
     * （证书错误附「证书校验失败」），并按 stage 判断是否为暂时性错误；否则按错误码给出固定文案。
     */
    data class Failure(val code: String, val stage: String, val httpStatus: Int?, val cdnErrno: Int?, val host: String) {
        val hasDiagnostic: Boolean get() = stage.isNotBlank() || httpStatus != null || cdnErrno != null || host.isNotBlank()
        /** route/dns/connect 阶段失败与 busy 可原地重试。 */
        val transient: Boolean get() = if (hasDiagnostic) stage in TRANSIENT_STAGES else code == "busy"
        val label: String
            get() {
                val upper = if (stage in STAGES) stage.uppercase() else "UNKNOWN"
                var result = "[M-" + upper + "]"
                if (httpStatus != null) result += " HTTP " + httpStatus
                if (cdnErrno != null) result += " · CDN " + cdnErrno
                if (host.isNotBlank() && MomentMedia.validHost(host)) result += " · " + host
                return result
            }
        val message: String
            get() {
                if (hasDiagnostic) {
                    val certificate = if (code == "media_tls_certificate") " · " + tr("证书校验失败") else ""
                    return label + certificate
                }
                return when (code) {
                    "media_format" -> tr("媒体格式暂不支持")
                    "media_no_source", "invalid_page" -> tr("媒体信息已变化，请刷新")
                    "media_limit" -> tr("媒体超过显示上限")
                    "not_approved", "not_approved_address", "media_channels" -> tr("媒体地址未获准")
                    "busy" -> tr("[M-BUSY] 正在同步，请稍后重试")
                    "cancelled", "invalid_state", "invalid_handle" -> tr("[M-CANCELLED] 媒体读取已取消")
                    else -> tr("媒体下载失败，点此重试")
                }
            }
    }
}

/** iOS MomentDisplayPolicy.visibleCount 与 MomentsMediaGridView 的列数/宽度规则。 */
internal object MomentDisplayPolicy {
    const val COLLAPSED_VISIBLE = 9
    const val EXPANDED_VISIBLE = 128
    const val SINGLE_MAX_WIDTH_DP = 228
    const val FOUR_COLUMNS_WIDTH_DP = 182
    const val GRID_MAX_WIDTH_DP = 272

    fun visibleCount(total: Int, expanded: Boolean): Int = min(total, if (expanded) EXPANDED_VISIBLE else COLLAPSED_VISIBLE)
    fun columns(count: Int): Int = if (count == 1) 1 else if (count == 4) 2 else 3
    fun maxGridWidth(count: Int): Int = when (count) {
        1 -> SINGLE_MAX_WIDTH_DP
        4 -> FOUR_COLUMNS_WIDTH_DP
        else -> GRID_MAX_WIDTH_DP
    }
}

/** 宿主注入的下载通道：须在当前会话租约内读取；返回的 Result 用完必须 close（删除暂存文件）。 */
internal fun interface MomentsMediaTransport {
    suspend fun read(target: MomentsMedia.Target): MomentsMediaReader.Result
}
