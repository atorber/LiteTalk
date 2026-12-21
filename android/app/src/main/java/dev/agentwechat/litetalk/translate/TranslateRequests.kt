package dev.agentwechat.litetalk.translate

import org.json.JSONArray
import org.json.JSONObject

/**
 * 消息翻译 / 语音转文字 / 网页翻译 H5 的 Rust `mobile_feature` 请求构造。
 *
 * 约定与宿主一致：`action=mobile_feature`，`feature=<MobileFeatureCommand 变体 snake_case>`，
 * `params` 的键必须与变体字段完全一致（serde `deny_unknown_fields`）。
 * 这里绝不写 `generation` / `account`：宿主 `bindFeatureRequest` 会自动注入。
 *
 * 三个 feature 均为 mobile_feature 信封；Rust 中没有单独的 translate / OCR session_ffi Request。
 */
internal object TranslateRequests {
    const val ACTION_MOBILE_FEATURE = "mobile_feature"

    const val FEATURE_TRANSLATE_TEXT = "translate_text"
    const val FEATURE_VOICE_TRANSCRIBE = "voice_transcribe"
    const val FEATURE_WEB_TRANSLATE_H5 = "web_translate_h5"

    /** iOS 私聊消息翻译 scene=0，群聊 scene=1，图片/扫码识别文本 scene=2。 */
    const val SCENE_TRANSLATE_PRIVATE = 0
    const val SCENE_TRANSLATE_GROUP = 1
    const val SCENE_TRANSLATE_OCR = 2

    /** iOS 语音转文字：私聊 1，群聊 2，公众号 3。 */
    const val SCENE_VOICE_PRIVATE = 1
    const val SCENE_VOICE_GROUP = 2
    const val SCENE_VOICE_BRAND = 3

    const val VOICE_SAMPLE_RATE = 16000

    /** Rust `translate_text` 校验：文本非空且 UTF-8 字节数不超过 16 KiB。 */
    const val MAX_TEXT_BYTES = 16 * 1024

    /** Rust `WebTranslateH5` 校验：sources 非空且最多 200 段。 */
    const val MAX_WEB_SOURCES = 200

    /** iOS 语音转文字 voice_id 上限 256 字节（Rust `invalid_voice_id`）。 */
    const val MAX_VOICE_ID_LENGTH = 256

    private fun feature(feature: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION_MOBILE_FEATURE)
            .put("feature", feature)
            .put("params", params)

    /** Swift `UInt32(truncatingIfNeeded:)` 的等价截断（保留低 32 位）。 */
    private fun u32(value: Long): Long = value and 0xffffffffL

    /**
     * translate_text（iOS `MessageTranslationStore.translateText`）。
     *
     * @param scene 私聊 0 / 群聊 1 / OCR 文本 2（见 SCENE_*）
     * @param chatRoomId 只有群聊时传会话 id；null 表示不下发该键，"" 表示私聊（iOS 也传空串）
     * @param clientMsgId 为 null 时不下发（Rust 用文本的确定性 FNV hash）；否则按 u32 截断
     */
    fun translateText(
        text: String,
        targetLang: String = TranslateLanguages.DEFAULT_CODE,
        scene: Int = SCENE_TRANSLATE_PRIVATE,
        chatRoomId: String? = null,
        clientMsgId: Long? = null,
    ): JSONObject {
        require(text.isNotBlank()) { "text must not be blank" }
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES) { "text exceeds 16 KiB" }
        val params = JSONObject()
            .put("text", text)
            .put("target_lang", targetLang)
            .put("scene", scene)
        if (chatRoomId != null) params.put("chat_room_id", chatRoomId)
        if (clientMsgId != null) params.put("client_msg_id", u32(clientMsgId))
        return feature(FEATURE_TRANSLATE_TEXT, params)
    }

    /**
     * 聊天消息翻译：私聊 scene=0 + chat_room_id=""；群聊 scene=1 + chat_room_id=threadId。
     * `client_msg_id` 始终下发（对齐 iOS cid，可为 0）。
     */
    fun translateChatMessage(
        text: String,
        threadId: String,
        targetLang: String,
        clientMsgId: Long = 0L,
    ): JSONObject {
        val group = isGroupThread(threadId)
        return translateText(
            text = text,
            targetLang = targetLang,
            scene = if (group) SCENE_TRANSLATE_GROUP else SCENE_TRANSLATE_PRIVATE,
            chatRoomId = if (group) threadId else "",
            clientMsgId = clientMsgId,
        )
    }

    /**
     * OCR 识别文本的翻译（iOS 图片文字识别与翻译的 translate_text 请求）：
     * 只有 text / target_lang / scene=2，没有 chat_room_id 与 client_msg_id。
     */
    fun translateOcrText(text: String, targetLang: String): JSONObject =
        translateText(text = text, targetLang = targetLang, scene = SCENE_TRANSLATE_OCR)

    /**
     * voice_transcribe（iOS `MessageTranslationStore.transcribeVoice`）。
     *
     * iOS 不传 msg_id；这里仅在非 0 时下发。encoded_base64 为空时不下发该键。
     */
    fun voiceTranscribe(
        voiceId: String,
        newMsgId: Long = 0L,
        fromUser: String = "",
        toUser: String = "",
        scene: Int = SCENE_VOICE_PRIVATE,
        sampleRate: Int = VOICE_SAMPLE_RATE,
        encodedBase64: String? = null,
        msgId: Int = 0,
    ): JSONObject {
        require(voiceId.isNotEmpty() && voiceId.length <= MAX_VOICE_ID_LENGTH) {
            "voice_id must be 1..256 characters"
        }
        val params = JSONObject()
            .put("voice_id", voiceId)
            .put("new_msg_id", newMsgId)
            .put("from_user", fromUser)
            .put("to_user", toUser)
            .put("scene", scene)
            .put("sample_rate", sampleRate)
        if (msgId != 0) params.put("msg_id", msgId)
        if (!encodedBase64.isNullOrEmpty()) params.put("encoded_base64", encodedBase64)
        return feature(FEATURE_VOICE_TRANSCRIBE, params)
    }

    /**
     * web_translate_h5（iOS QRScanner 的 onWebTranslateH5）：
     * url 可为空串；sources 每段一条；from_lang/to_lang 传空串时 Rust 取 auto / zh_CN。
     */
    fun webTranslateH5(
        url: String,
        sources: List<String>,
        fromLang: String = "",
        toLang: String = "",
    ): JSONObject {
        require(sources.isNotEmpty() && sources.size <= MAX_WEB_SOURCES) {
            "sources must contain 1..200 paragraphs"
        }
        require(sources.any { it.isNotBlank() }) { "sources must contain a non-blank paragraph" }
        val array = JSONArray()
        sources.forEach { array.put(it) }
        val params = JSONObject()
            .put("url", url)
            .put("sources", array)
            .put("from_lang", fromLang)
            .put("to_lang", toLang)
        return feature(FEATURE_WEB_TRANSLATE_H5, params)
    }

    // ---- 聊天消息 → 请求参数的纯函数（对齐 iOS MessageTranslationStore） ----

    /**
     * 群会话判定：对齐 chat 包的 `isGroupThread`（@chatroom / @im.chatroom / @qy_g），
     * 覆盖 iOS 的 `threadID.hasSuffix("@chatroom")`。
     */
    fun isGroupThread(threadId: String): Boolean =
        threadId.contains("@chatroom") ||
            (threadId.contains("@im.chatroom") &&
                !threadId.contains("@openim") &&
                !threadId.contains("@kefu.openim")) ||
            threadId.endsWith("@qy_g")

    fun translateScene(threadId: String): Int =
        if (isGroupThread(threadId)) SCENE_TRANSLATE_GROUP else SCENE_TRANSLATE_PRIVATE

    /** 语音转文字 scene：群聊 2；公众号（gh_ 前缀）3；其余私聊 1。 */
    fun voiceScene(threadId: String): Int = when {
        isGroupThread(threadId) -> SCENE_VOICE_GROUP
        threadId.startsWith("gh_") -> SCENE_VOICE_BRAND
        else -> SCENE_VOICE_PRIVATE
    }

    /** iOS: from_user = outgoing ? own : threadID；to_user = outgoing ? threadID : own。 */
    fun voiceParticipants(threadId: String, account: String, outgoing: Boolean): Pair<String, String> =
        if (outgoing) account to threadId else threadId to account

    /**
     * 语音 create_time 是秒：Android 行时间戳可能是秒或毫秒（< 1e10 视为秒），
     * 再按 iOS `UInt32(max(0, timestamp))` 截到 u32。
     */
    fun voiceCreateTime(timestamp: Long): Long {
        val seconds = if (timestamp < 10_000_000_000L) timestamp else timestamp / 1000L
        return seconds.coerceAtLeast(0L).coerceAtMost(0xffffffffL)
    }

    /**
     * voice_id 前缀：iOS 用 `abs(serverOrLocalID.hashValue)` 截 32 位（Swift hash 跨进程不稳定）；
     * Android 用 Kotlin String.hashCode 的无符号 32 位，同一 id 同一次安装内稳定。
     */
    fun voiceLocalTag(serverOrLocalId: String): Long =
        serverOrLocalId.hashCode().toLong() and 0xffffffffL

    /** iOS: "\(localTag)_\(newMsgId)_\(createTime)"。 */
    fun voiceId(serverOrLocalId: String, newMsgId: Long, timestamp: Long): String =
        "${voiceLocalTag(serverOrLocalId)}_${newMsgId.coerceAtLeast(0L)}_${voiceCreateTime(timestamp)}"

    /** iOS: UInt32(truncatingIfNeeded: UInt64(message.id) ?? 0)。非数字 / 溢出 → 0。 */
    fun chatClientMsgId(rowId: String): Long =
        rowId.toULongOrNull()?.let { (it and 0xffffffffuL).toLong() } ?: 0L

    /** iOS: overwriteNewMsgId ?? message.id → UInt64，失败取 0。 */
    fun newMsgId(rowId: String, overwriteNewMsgId: Long? = null): Long =
        overwriteNewMsgId?.takeIf { it >= 0L }
            ?: rowId.toLongOrNull()?.takeIf { it >= 0L }
            ?: 0L

    /**
     * 一条聊天语音消息的完整 voice_transcribe 请求。
     *
     * @param rowId ChatRow.id（Rust server_message_id 字符串）
     * @param timestamp ChatRow.timestamp（秒或毫秒均可）
     * @param overwriteNewMsgId payload 里的 overwriteNewMsgId（文件行才有，可为 null）
     * @param encodedBase64 已下载的 SILK 语音 base64；没有则传 null
     */
    fun voiceTranscribeForChat(
        threadId: String,
        account: String,
        outgoing: Boolean,
        rowId: String,
        timestamp: Long,
        overwriteNewMsgId: Long? = null,
        encodedBase64: String? = null,
    ): JSONObject {
        val newMsgId = newMsgId(rowId, overwriteNewMsgId)
        val (fromUser, toUser) = voiceParticipants(threadId, account, outgoing)
        return voiceTranscribe(
            voiceId = voiceId(rowId, newMsgId, timestamp),
            newMsgId = newMsgId,
            fromUser = fromUser,
            toUser = toUser,
            scene = voiceScene(threadId),
            sampleRate = VOICE_SAMPLE_RATE,
            encodedBase64 = encodedBase64,
        )
    }
}