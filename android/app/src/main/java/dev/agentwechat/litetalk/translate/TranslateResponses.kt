package dev.agentwechat.litetalk.translate

import org.json.JSONArray
import org.json.JSONObject

/**
 * 回执解析：宿主包好的信封形如
 * `{"kind":"mobileFeature","mobileFeature":{...}}`；失败信封 `{"kind":"error","error":"<code>"}`。
 *
 * Rust handler 的 payload（camelCase，与 Swift struct 一致）：
 *  - translate_text → mobileFeature.translatedText = TranslatedTextItem
 *  - voice_transcribe → mobileFeature.voiceTranscript = VoiceTranscriptResult
 *  - web_translate_h5 → mobileFeature.webTranslateH5 = WebTranslateH5Reply (+ mobileFeature.ok=true)
 *
 * 纯 Kotlin + org.json，不依赖 android.*。
 */
internal object TranslateResponses {
    private const val KIND_MOBILE_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"

    private fun JSONObject.stringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else get(key) as? String

    private fun JSONObject.longOrNull(key: String): Long? =
        if (!has(key) || isNull(key)) null else when (val v = get(key)) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }

    private fun JSONObject.intOrNull(key: String): Int? = longOrNull(key)?.toInt()

    private fun JSONObject.boolOrNull(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else get(key) as? Boolean

    private fun JSONObject.objectOrNull(key: String): JSONObject? =
        if (!has(key) || isNull(key)) null else get(key) as? JSONObject

    private fun JSONObject.arrayOrNull(key: String): JSONArray? =
        if (!has(key) || isNull(key)) null else get(key) as? JSONArray

    /** 保留位置：非字符串项映射成空串（不丢索引，与 sources 一一对应）。 */
    private fun JSONArray.alignedStrings(): List<String> =
        (0 until length()).map { index -> opt(index) as? String ?: "" }

    /** 拆开信封：只需 mobileFeature 里的 payload 对象，或得到 TranslateFailure。 */
    fun envelope(reply: JSONObject): TranslateOutcome<JSONObject> {
        val kind = reply.stringOrNull("kind")
            ?: return TranslateOutcome.Failure(
                TranslateFailure(TranslateOutcome.CODE_MALFORMED, "reply has no kind"),
            )
        return when (kind) {
            KIND_MOBILE_FEATURE -> {
                val payload = reply.objectOrNull("mobileFeature")
                if (payload != null) TranslateOutcome.Success(payload)
                else TranslateOutcome.Failure(
                    TranslateFailure(TranslateOutcome.CODE_MALFORMED, "reply has no mobileFeature object"),
                )
            }
            KIND_ERROR -> {
                val code = reply.stringOrNull("error")?.takeIf { it.isNotBlank() }
                    ?: TranslateOutcome.CODE_UNKNOWN
                val detail = reply.stringOrNull("detail")?.takeIf { it.isNotBlank() }
                    ?: reply.stringOrNull("message")?.takeIf { it.isNotBlank() }
                TranslateOutcome.Failure(TranslateFailure(code, detail))
            }
            else -> TranslateOutcome.Failure(
                TranslateFailure(TranslateOutcome.CODE_UNEXPECTED_KIND, "unexpected kind: $kind"),
            )
        }
    }

    /** translate_text 回执 → mobileFeature.translatedText。 */
    fun parseTranslatedText(reply: JSONObject): TranslateOutcome<TranslatedText> =
        when (val env = envelope(reply)) {
            is TranslateOutcome.Failure -> env
            is TranslateOutcome.Success -> {
                val item = env.value.objectOrNull("translatedText")
                val text = item?.stringOrNull("translatedText")
                if (item == null || text == null) {
                    TranslateOutcome.Failure(
                        TranslateFailure(TranslateOutcome.CODE_MALFORMED, "reply has no translatedText"),
                    )
                } else {
                    TranslateOutcome.Success(
                        TranslatedText(
                            clientMsgId = item.longOrNull("clientMsgId") ?: 0L,
                            translatedText = text,
                            ret = item.intOrNull("ret") ?: 0,
                            brandWording = item.stringOrNull("brandWording")?.takeIf { it.isNotBlank() },
                            targetLang = item.stringOrNull("targetLang") ?: "",
                            canReTrans = item.boolOrNull("canReTrans") ?: false,
                        ),
                    )
                }
            }
        }

    /** voice_transcribe 回执 → mobileFeature.voiceTranscript。 */
    fun parseVoiceTranscript(reply: JSONObject): TranslateOutcome<VoiceTranscript> =
        when (val env = envelope(reply)) {
            is TranslateOutcome.Failure -> env
            is TranslateOutcome.Success -> {
                val item = env.value.objectOrNull("voiceTranscript")
                val text = item?.stringOrNull("text")
                if (item == null || text == null) {
                    TranslateOutcome.Failure(
                        TranslateFailure(TranslateOutcome.CODE_MALFORMED, "reply has no voiceTranscript"),
                    )
                } else {
                    TranslateOutcome.Success(
                        VoiceTranscript(
                            voiceId = item.stringOrNull("voiceId") ?: "",
                            text = text,
                            completed = item.boolOrNull("completed") ?: false,
                            status = item.intOrNull("status") ?: 0,
                        ),
                    )
                }
            }
        }

    /** web_translate_h5 回执 → mobileFeature.webTranslateH5（targets 与 sources 位置对齐）。 */
    fun parseWebTranslateH5(reply: JSONObject): TranslateOutcome<WebTranslateH5Reply> =
        when (val env = envelope(reply)) {
            is TranslateOutcome.Failure -> env
            is TranslateOutcome.Success -> {
                val payload = env.value.objectOrNull("webTranslateH5")
                val array = payload?.arrayOrNull("targets")
                if (payload == null || array == null) {
                    TranslateOutcome.Failure(
                        TranslateFailure(TranslateOutcome.CODE_MALFORMED, "reply has no webTranslateH5"),
                    )
                } else {
                    TranslateOutcome.Success(
                        WebTranslateH5Reply(
                            targets = array.alignedStrings(),
                            status = payload.intOrNull("status") ?: 0,
                            brandWording = payload.stringOrNull("brandWording")?.takeIf { it.isNotBlank() },
                            toLang = payload.stringOrNull("toLang")?.takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }

}