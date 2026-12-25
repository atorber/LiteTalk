package dev.agentwechat.litetalk.stickers

import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 表情面板与宿主（InboxController）之间的唯一通道：面板只发意图，宿主负责
 * 会话、前台租约、outbox 与回执映射。
 */
internal interface StickerHost {
    val account: String
    val connected: Boolean

    /** 表情库控制面；reconcile 为 true 时宿主注入当前前台租约，其余命令不得带 generation。 */
    suspend fun library(query: JSONObject, reconcile: Boolean): StickerLibraryReply

    /** 读取收藏表情 / 表情包条目的原图；失败返回 null。 */
    suspend fun asset(id: String, pack: String?): ByteArray?

    /** 与发送同一套本地校验（xm_sticker_can_send）；阻塞，宿主负责放到 IO 线程。 */
    suspend fun canSend(bytes: ByteArray): Boolean

    /** 发送一条表情消息；true 表示已入队提交（面板据此关闭）。 */
    suspend fun send(bytes: ByteArray): Boolean

    /** 本地制作；失败返回 null。 */
    suspend fun make(source: ByteArray, edge: Int): ByteArray?

    /** 把制作好的 GIF 存进微信收藏；id 必须等于内容摘要。 */
    suspend fun savePrepared(operation: String, id: String, gif: ByteArray): StickerLibraryReply
}

/** 会话无关的表情本地能力：发送校验、静帧预览、制作与内容摘要。 */
internal object StickerMedia {
    /** stickers.rs MAX_SEND_BYTES（= wechat_media MAX_IMAGE_BYTES）。 */
    const val MAX_SEND_BYTES = 16 * 1024 * 1024
    /** sticker_maker.rs MAX_SOURCE。 */
    const val MAX_SOURCE_BYTES = 12 * 1024 * 1024
    /** stickers.rs MAX_GIF（= wechat_media MAX_STICKER_BYTES）。 */
    const val MAX_GIF_BYTES = 1024 * 1024
    val EDGES = listOf(160, 240, 320, 512)

    fun sizeReason(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return tr("表情为空。")
        if (bytes.size > MAX_SEND_BYTES) return tr("表情超过 16 MiB 上限。")
        return null
    }

    fun canSend(bytes: ByteArray): Boolean =
        sizeReason(bytes) == null && runCatching { XmNativeBridge.canSend(bytes) }.getOrDefault(false)

    /** 有界静帧，只用于显示；绝不能把静帧当成原图发出去。 */
    fun stillPreview(bytes: ByteArray): ByteArray? =
        if (sizeReason(bytes) != null) null
        else runCatching { XmNativeBridge.stillPreview(bytes) }.getOrNull()

    fun make(source: ByteArray, edge: Int): ByteArray? {
        if (source.isEmpty() || source.size > MAX_SOURCE_BYTES) return null
        val options = StickerLibrary.makerOptions(edge) ?: return null
        val control = options.toString().toByteArray(Charsets.UTF_8)
        if (control.size > StickerLibrary.MAX_CONTROL_BYTES) return null
        return runCatching { XmNativeBridge.make(control, source) }.getOrNull()
    }

    /** stickers::digest 的镜像：内容 MD5 的小写十六进制；收藏 id 必须与之一致。 */
    fun digest(bytes: ByteArray): String {
        val hash = java.security.MessageDigest.getInstance("MD5").digest(bytes)
        val out = StringBuilder(hash.size * 2)
        for (byte in hash) {
            val value = byte.toInt() and 0xFF
            out.append(Character.forDigit(value shr 4, 16))
            out.append(Character.forDigit(value and 0x0F, 16))
        }
        return out.toString()
    }

    /** 把表情字节解成可显示的位图；解不出时返回 null（面板显示占位）。 */
    fun stillBitmap(bytes: ByteArray): android.graphics.Bitmap? {
        val still = stillPreview(bytes) ?: return null
        return runCatching {
            android.graphics.BitmapFactory.decodeByteArray(still, 0, still.size)
        }.getOrNull()
    }
}

/** 薄封装，便于在纯 Kotlin 测试里替换（真机路径直接落到 UploadPushNative）。 */
internal object XmNativeBridge {
    fun canSend(bytes: ByteArray): Boolean =
        dev.agentwechat.litetalk.native.UploadPushNative.stickerCanSend(bytes)

    fun stillPreview(bytes: ByteArray): ByteArray? =
        dev.agentwechat.litetalk.native.UploadPushNative.stickerStillPreview(bytes)

    fun make(control: ByteArray, source: ByteArray): ByteArray? =
        dev.agentwechat.litetalk.native.UploadPushNative.makeSticker(control, source)
}
