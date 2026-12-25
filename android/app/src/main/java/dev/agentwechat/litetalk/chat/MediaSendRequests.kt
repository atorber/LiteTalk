package dev.agentwechat.litetalk.chat

import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 媒体 control 的构造结果：[Invalid] 携带可直接展示给用户的原因。 */
internal sealed interface MediaSendControl {
    data class Ok(val json: JSONObject) : MediaSendControl
    data class Invalid(val reason: String) : MediaSendControl
}

/**
 * 出站媒体消息 control JSON 的构造、本地预校验与回执→phase 映射（全纯函数）。
 *
 * Rust `session_ffi.rs` 的输入结构体都是 `#[serde(deny_unknown_fields)]`：
 * 多余键整包被拒，可选键只能省略、不能写 null，所以构造器必须精确复刻字段形状；
 * 可选的 image_group_* / quote_* 只在两键成对且取值合法时才写入。
 *
 * 预校验把 Rust 侧上限镜像到 Kotlin（pictures / attachments / videos / voices /
 * stickers 模块常量），让明显不合格的媒体在进入 outbox 前就被拦下；最终裁决
 * 仍在 Rust——本地通过不保证被接受，本地拒绝的一定不被接受。
 */
internal object MediaSendRequests {

    // —— Rust 契约镜像（改动前先核对 rust/crates/protocol-bridge/src/*.rs）——

    /** pictures.rs MAX_UPLOAD_JPEG。 */
    const val MAX_PICTURE_BYTES = 4 * 1024 * 1024
    /** attachments.rs MAX_BYTES。 */
    const val MAX_FILE_BYTES = 16 * 1024 * 1024
    /** videos.rs MAX_BYTES。 */
    const val MAX_VIDEO_BYTES = 16 * 1024 * 1024
    /** videos.rs MAX_THUMB（视频封面）。 */
    const val MAX_POSTER_BYTES = 192 * 1024
    /** 封面下限：与 iOS 对齐，太小的封面几乎不可辨识。 */
    const val MIN_POSTER_BYTES = 4 * 1024
    /** videos.rs prepare_send 的封面最长边。 */
    const val POSTER_MAX_EDGE = 320
    /** videos.rs MAX_SECONDS。 */
    const val MAX_VIDEO_SECONDS = 120
    /** voices.rs MIN_MS。 */
    const val MIN_VOICE_MS = 200
    /** silk MAX_NOTE_MS（60 s）。 */
    const val MAX_VOICE_MS = 60_000
    /** voices.rs MAX_PCM = silk MAX_SAMPLES × 2（16 kHz mono s16le × 60 s）。 */
    const val MAX_VOICE_BYTES = 1_920_000
    /** stickers.rs MAX_SEND_BYTES（= wechat_media MAX_IMAGE_BYTES）。 */
    const val MAX_STICKER_BYTES = 16 * 1024 * 1024
    /** session_ffi.rs 对 control JSON 的 checked_bytes 上限。 */
    const val MAX_CONTROL_BYTES = 4096

    /** attachments.rs valid_name 的镜像：非空、已 trim、≤255 字节、非 `.`/`..`，无 `/ \ :`、控制字符与双向控制符。 */
    fun validName(name: String): Boolean {
        if (name.isEmpty() || name != name.trim()) return false
        if (name == "." || name == "..") return false
        if (name.toByteArray(Charsets.UTF_8).size > 255) return false
        for (character in name) {
            if (character.isISOControl()) return false
            when (character) {
                '/', '\\', ':' -> return false
            }
            when (character.code) {
                // 双向控制符会让文件名在界面里显示成另一串文本（方向覆写攻击）。
                0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E -> return false
                in 0x2066..0x2069 -> return false
            }
        }
        return true
    }

    /** 图片 / 语音 / 表情共用 PictureInput 形状（可选对缺省时不写入）。 */
    fun pictureControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
        imageGroupId: String? = null,
        imageGroupCount: Int? = null,
        quoteServerId: String? = null,
        quoteCreatedAt: Long? = null,
        quoteBody: String? = null,
        quotePartialText: String? = null,
    ): MediaSendControl = baseControl(
        operation, account, recipient, clientId, createdAt,
        imageGroupId, imageGroupCount, quoteServerId, quoteCreatedAt, quoteBody, quotePartialText,
    )

    fun voiceControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
    ): MediaSendControl = baseControl(operation, account, recipient, clientId, createdAt, null, null, null, null)

    /** 表情：本期只做请求构造与校验，UI 入口后续批次再接。 */
    fun stickerControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
    ): MediaSendControl = baseControl(operation, account, recipient, clientId, createdAt, null, null, null, null)

    /** FileSubmissionInput = PictureInput + name。 */
    fun fileControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
        name: String,
    ): MediaSendControl {
        if (!validName(name)) return MediaSendControl.Invalid(tr("文件名不受支持。"))
        val base = baseControl(operation, account, recipient, clientId, createdAt, null, null, null, null)
        if (base !is MediaSendControl.Ok) return base
        return MediaSendControl.Ok(base.json.put("name", name))
    }

    /** VideoSubmissionInput = PictureInput + seconds。 */
    fun videoControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
        seconds: Int,
        imageGroupId: String? = null,
        imageGroupCount: Int? = null,
        quoteServerId: String? = null,
        quoteCreatedAt: Long? = null,
        quoteBody: String? = null,
        quotePartialText: String? = null,
    ): MediaSendControl {
        if (seconds !in 1..MAX_VIDEO_SECONDS) {
            return MediaSendControl.Invalid(tr("视频时长需在 1..120 秒。"))
        }
        val base = baseControl(
            operation, account, recipient, clientId, createdAt,
            imageGroupId, imageGroupCount, quoteServerId, quoteCreatedAt, quoteBody, quotePartialText,
        )
        if (base !is MediaSendControl.Ok) return base
        return MediaSendControl.Ok(base.json.put("seconds", seconds))
    }

    /** 七个公共字段 + 两对可选字段的共用构造与成对校验。 */
    private fun baseControl(
        operation: String,
        account: String,
        recipient: String,
        clientId: Long,
        createdAt: Long,
        imageGroupId: String?,
        imageGroupCount: Int?,
        quoteServerId: String?,
        quoteCreatedAt: Long?,
        quoteBody: String? = null,
        quotePartialText: String? = null,
    ): MediaSendControl {
        if (operation.isBlank()) return MediaSendControl.Invalid(tr("缺少操作标识。"))
        if (account.isBlank() || recipient.isBlank()) return MediaSendControl.Invalid(tr("缺少会话参数。"))
        if (clientId !in 1..0xFFFF_FFFFL) return MediaSendControl.Invalid(tr("消息编号无效。"))
        if (createdAt !in 1..0xFFFF_FFFFL) return MediaSendControl.Invalid(tr("时间戳无效。"))
        val json = JSONObject()
            .put("operation", operation)
            .put("account", account)
            .put("recipient", recipient)
            .put("confirmed_recipient", recipient)
            .put("client_id", clientId)
            .put("created_at", createdAt)
        if (imageGroupId != null || imageGroupCount != null) {
            if (imageGroupId == null || imageGroupCount == null) {
                return MediaSendControl.Invalid(tr("图片分组字段必须成对出现。"))
            }
            if (imageGroupId.isBlank() || imageGroupCount < 2) {
                return MediaSendControl.Invalid(tr("图片分组参数无效。"))
            }
            json.put("image_group_id", imageGroupId)
            json.put("image_group_count", imageGroupCount)
        }
        if (quoteServerId != null || quoteCreatedAt != null) {
            if (quoteServerId == null || quoteCreatedAt == null) {
                return MediaSendControl.Invalid(tr("引用字段必须成对出现。"))
            }
            if (quoteServerId.isBlank() || quoteServerId.toULongOrNull() == null) {
                return MediaSendControl.Invalid(tr("引用消息编号无效。"))
            }
            if (quoteCreatedAt !in 1..0xFFFF_FFFFL) {
                return MediaSendControl.Invalid(tr("引用时间戳无效。"))
            }
            json.put("quote_server_id", quoteServerId)
            json.put("quote_created_at", quoteCreatedAt)
            if (!quoteBody.isNullOrEmpty() && !quotePartialText.isNullOrEmpty() &&
                quotePartialText != quoteBody && quoteBody.contains(quotePartialText)
            ) {
                json.put("quote_body", quoteBody)
                json.put("quote_partial_text", quotePartialText)
            }
        }
        return MediaSendControl.Ok(json)
    }

    // —— 媒体字节预校验：返回 null 表示通过，否则为用户可读原因 ——

    fun pictureBytesReason(jpeg: ByteArray): String? {
        if (jpeg.size < 3 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte() || jpeg[2] != 0xFF.toByte()) {
            return tr("图片需为 JPEG 格式。")
        }
        if (jpeg.size > MAX_PICTURE_BYTES) return tr("图片超过 4 MiB 上限。")
        return null
    }

    fun fileBytesReason(bytes: ByteArray, name: String): String? {
        if (!validName(name)) return tr("文件名不受支持。")
        if (bytes.isEmpty()) return tr("文件为空。")
        if (bytes.size > MAX_FILE_BYTES) return tr("文件超过 16 MiB 上限。")
        return null
    }

    fun videoBytesReason(movie: ByteArray, poster: ByteArray, seconds: Int): String? {
        if (movie.size < 12 || String(movie, 4, 4, Charsets.UTF_8) != "ftyp") return tr("视频需为 MP4 格式。")
        if (movie.size > MAX_VIDEO_BYTES) return tr("视频超过 16 MiB 上限。")
        if (seconds !in 1..MAX_VIDEO_SECONDS) return tr("视频时长需在 1..120 秒。")
        if (poster.isEmpty() || poster[0] != 0xFF.toByte() || poster[1] != 0xD8.toByte()) return tr("视频封面需为 JPEG。")
        if (poster.size > MAX_POSTER_BYTES) return tr("视频封面过大。")
        return null
    }

    fun voiceBytesReason(pcm: ByteArray): String? {
        if (pcm.isEmpty()) return tr("录音为空。")
        if (pcm.size % 2 != 0) return tr("录音数据损坏。")
        // 16 kHz mono s16le：1 ms = 32 字节。
        if (pcm.size < MIN_VOICE_MS * 32) return tr("语音太短，至少 0.2 秒。")
        if (pcm.size > MAX_VOICE_BYTES) return tr("语音超过 60 秒上限。")
        return null
    }

    fun stickerBytesReason(gif: ByteArray): String? {
        if (gif.size < 6 || String(gif, 0, 4, Charsets.UTF_8) != "GIF8") return tr("表情需为 GIF 格式。")
        if (gif.size > MAX_STICKER_BYTES) return tr("表情超过 16 MiB 上限。")
        return null
    }

    // —— 回执映射 ——

    /**
     * 回执 → outbox phase。原生返回 null（直接拒绝或会话关闭）与未知 kind 都按
     * needs_review 处理：消息可能已投递，绝不能按失败引导重试；error 只来自
     * invalid_handle（会话失效是本地已知状态），标记未提交。
     */
    fun receiptPhase(reply: ByteArray?): String {
        if (reply == null) return "needs_review"
        val kind = runCatching { JSONObject(String(reply, Charsets.UTF_8)).optString("kind") }
            .getOrNull() ?: return "needs_review"
        return when (kind) {
            "accepted", "rejected", "not_submitted" -> kind
            "error" -> "not_submitted"
            else -> "needs_review"
        }
    }

    /** 把回执字节解析成可入库的 receipt（accepted 带 serverID，供与历史行合并）。 */
    fun receiptJson(reply: ByteArray?): JSONObject? = reply?.let {
        runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull()
    }
}
