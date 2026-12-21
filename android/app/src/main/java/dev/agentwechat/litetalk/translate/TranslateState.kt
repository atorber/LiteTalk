package dev.agentwechat.litetalk.translate

import androidx.compose.runtime.mutableStateMapOf
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** 单条翻译 / 语音转文字的内联状态（iOS `MessageTranslationStore.EntryState`）。 */
internal sealed interface TranslateEntryState {
    /** 正在翻译或正在转文字（文案由 UI 按场景选择）。 */
    data object Loading : TranslateEntryState

    /** @param note 来源注记：如「微信翻译 · English」「由微信提供转文字支持」 */
    data class Ready(val text: String, val note: String? = null) : TranslateEntryState

    data class Failed(val message: String) : TranslateEntryState
}

/** 网页翻译 H5 的状态机（对应 iOS QRScanner 的 web translate 回调）。 */
internal sealed interface WebTranslateState {
    data object Idle : WebTranslateState
    data object Loading : WebTranslateState
    data class Ready(
        val sources: List<String>,
        val targets: List<String>,
        val toLang: String,
        val brandWording: String? = null,
    ) : WebTranslateState {
        /** 位置对齐的 (原文, 译文) 对，空白译文保留以便逐条展示。 */
        val pairs: List<Pair<String, String>>
            get() = sources.mapIndexed { index, source -> source to targets.getOrElse(index) { "" } }
    }

    data class Failed(val message: String) : WebTranslateState
}

/**
 * iOS `translateText` 成功后的 note："<brand> · <目标语言显示名>"。
 * brandWording 为空时回落「微信翻译」；reply.targetLang 为空时回落请求的语言。
 */
internal fun translatedNote(brandWording: String?, replyTargetLang: String, requestedLang: String): String {
    val brand = brandWording?.takeIf { it.isNotBlank() } ?: tr("微信翻译")
    val lang = replyTargetLang.takeIf { it.isNotBlank() } ?: requestedLang
    return "$brand · ${TranslateLanguages.label(lang)}"
}

/** iOS: completed 时「由微信提供转文字支持」，否则「部分识别结果」。 */
internal fun voiceTranscriptNote(completed: Boolean): String =
    if (completed) tr("由微信提供转文字支持") else tr("部分识别结果")

/** 翻译失败的展示文案：优先 Rust/宿主给的 message，否则按 code 给友好文案。 */
internal fun translateFailureMessage(failure: TranslateFailure): String =
    failure.message?.takeIf { it.isNotBlank() } ?: when (failure.code) {
        TranslateOutcome.CODE_MALFORMED,
        TranslateOutcome.CODE_UNEXPECTED_KIND,
        TranslateOutcome.CODE_UNKNOWN -> tr("翻译服务返回了无法识别的结果，请稍后重试。")
        else -> tr("翻译失败（{0}）。", failure.code)
    }

/** call 抛出异常（InboxFailure / 超时 / 网络）时的兜底文案。 */
private fun callFailureMessage(error: Exception): String =
    error.message?.takeIf { it.isNotBlank() } ?: tr("翻译服务暂时不可用，请稍后重试。")

/** 三个 mobile_feature 的发送 + 状态判定（纯 Kotlin，可注入假的 call 测试）。 */
internal object TranslateClient {
    /** translate_text：成功条件 translatedText 非空；否则「未返回译文」。 */
    suspend fun translateText(
        call: suspend (JSONObject) -> JSONObject,
        request: JSONObject,
        requestedLang: String,
    ): TranslateEntryState {
        return try {
            when (val outcome = TranslateResponses.parseTranslatedText(call(request))) {
                is TranslateOutcome.Failure -> TranslateEntryState.Failed(translateFailureMessage(outcome.failure))
                is TranslateOutcome.Success -> {
                    val value = outcome.value
                    if (value.translatedText.isBlank()) {
                        TranslateEntryState.Failed(tr("未返回译文"))
                    } else {
                        TranslateEntryState.Ready(
                            text = value.translatedText,
                            note = translatedNote(value.brandWording, value.targetLang, requestedLang),
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TranslateEntryState.Failed(callFailureMessage(e))
        }
    }

    /** voice_transcribe：成功条件 text 非空；note 取决于 completed。 */
    suspend fun transcribeVoice(
        call: suspend (JSONObject) -> JSONObject,
        request: JSONObject,
    ): TranslateEntryState {
        return try {
            when (val outcome = TranslateResponses.parseVoiceTranscript(call(request))) {
                is TranslateOutcome.Failure -> TranslateEntryState.Failed(translateFailureMessage(outcome.failure))
                is TranslateOutcome.Success -> {
                    val value = outcome.value
                    if (value.text.isBlank()) {
                        TranslateEntryState.Failed(tr("暂无可用转文字结果，请先下载语音或检查连接。"))
                    } else {
                        TranslateEntryState.Ready(value.text, voiceTranscriptNote(value.completed))
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TranslateEntryState.Failed(callFailureMessage(e))
        }
    }

    /** web_translate_h5：成功条件 targets 中存在非空译文。 */
    suspend fun translateWeb(
        call: suspend (JSONObject) -> JSONObject,
        request: JSONObject,
        requestedLang: String,
        sources: List<String>,
    ): WebTranslateState {
        return try {
            when (val outcome = TranslateResponses.parseWebTranslateH5(call(request))) {
                is TranslateOutcome.Failure -> WebTranslateState.Failed(translateFailureMessage(outcome.failure))
                is TranslateOutcome.Success -> {
                    val value = outcome.value
                    if (!value.hasTranslation) {
                        WebTranslateState.Failed(tr("未返回译文"))
                    } else {
                        WebTranslateState.Ready(
                            sources = sources,
                            targets = value.targets,
                            toLang = value.toLang?.takeIf { it.isNotBlank() } ?: requestedLang,
                            brandWording = value.brandWording,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WebTranslateState.Failed(callFailureMessage(e))
        }
    }
}

/**
 * iOS `MessageTranslationStore` 的 Android 版：按消息 key 维护内联状态并做成功缓存。
 *
 * 状态存放在 Compose 的 SnapshotStateMap 里，UI 可直接读取并自动重组。
 * 缓存键：文本翻译 `threadId|messageKey|targetLang`，语音转文字 `messageKey`。
 */
internal class MessageTranslationStore(
    private val call: suspend (JSONObject) -> JSONObject,
) {
    private val textStates = mutableStateMapOf<String, TranslateEntryState>()
    private val voiceStates = mutableStateMapOf<String, TranslateEntryState>()
    private val textCache = mutableMapOf<String, TranslateEntryState.Ready>()
    private val voiceCache = mutableMapOf<String, TranslateEntryState.Ready>()

    fun textState(messageKey: String): TranslateEntryState? = textStates[messageKey]

    fun voiceState(messageKey: String): TranslateEntryState? = voiceStates[messageKey]

    fun clearTranslation(messageKey: String) {
        textStates.remove(messageKey)
    }

    fun clearVoice(messageKey: String) {
        voiceStates.remove(messageKey)
    }

    fun clearAll() {
        textStates.clear()
        voiceStates.clear()
    }

    fun clearCaches() {
        textCache.clear()
        voiceCache.clear()
    }

    /** iOS: 离线下显示原文 + 「离线演示：连接微信后将调用云端翻译」。 */
    suspend fun translateText(
        messageKey: String,
        text: String,
        threadId: String,
        targetLang: String,
        clientMsgId: Long = 0L,
        forceRefresh: Boolean = false,
        connected: Boolean = true,
    ): TranslateEntryState {
        val cacheKey = "$threadId|$messageKey|$targetLang"
        if (!forceRefresh) {
            textCache[cacheKey]?.let { cached ->
                textStates[messageKey] = cached
                return cached
            }
        }
        if (text.isBlank()) {
            val failed = TranslateEntryState.Failed(tr("消息内容为空，无法翻译。"))
            textStates[messageKey] = failed
            return failed
        }
        textStates[messageKey] = TranslateEntryState.Loading
        if (!connected) {
            val offline = TranslateEntryState.Ready(
                text,
                tr("离线演示：连接微信后将调用云端翻译"),
            )
            textStates[messageKey] = offline
            return offline
        }
        val request = try {
            TranslateRequests.translateChatMessage(
                text = text,
                threadId = threadId,
                targetLang = targetLang,
                clientMsgId = clientMsgId,
            )
        } catch (e: Exception) {
            val failed = TranslateEntryState.Failed(callFailureMessage(e))
            textStates[messageKey] = failed
            return failed
        }
        val state = TranslateClient.translateText(call, request, targetLang)
        textStates[messageKey] = state
        if (state is TranslateEntryState.Ready) textCache[cacheKey] = state
        return state
    }

    /** 用已构造的 voice_transcribe 请求调用转文字；成功结果按 messageKey 缓存。 */
    suspend fun transcribeVoice(
        messageKey: String,
        request: JSONObject,
        forceRefresh: Boolean = false,
        connected: Boolean = true,
    ): TranslateEntryState {
        if (!forceRefresh) {
            voiceCache[messageKey]?.let { cached ->
                voiceStates[messageKey] = cached
                return cached
            }
        }
        voiceStates[messageKey] = TranslateEntryState.Loading
        if (!connected) {
            val failed = TranslateEntryState.Failed(tr("暂无可用转文字结果，请先下载语音或检查连接。"))
            voiceStates[messageKey] = failed
            return failed
        }
        val state = TranslateClient.transcribeVoice(call, request)
        voiceStates[messageKey] = state
        if (state is TranslateEntryState.Ready) voiceCache[messageKey] = state
        return state
    }

    /**
     * 对齐 iOS：发出的语音没有 protectedPacket 时只能走本地语音识别；Android 没有本地识别，
     * 直接进入 Failed(「本地暂无该语音缓存，无法转文字。」)。
     */
    fun markVoiceUnavailableLocally(messageKey: String): TranslateEntryState {
        val failed = TranslateEntryState.Failed(tr("本地暂无该语音缓存，无法转文字。"))
        voiceStates[messageKey] = failed
        return failed
    }

    /**
     * 聊天语音的便捷入口：构造 voice_transcribe 请求并调用。
     *
     * @param hasProtectedPacket 语音的 attachedVoice.protectedPacket 是否存在（null/空即 false）
     * @param encodedBase64 已下载的 SILK 语音 base64（没有可传 null；newMsgId>0 时仍可试云端转写）
     */
    suspend fun transcribeVoiceForChat(
        messageKey: String,
        threadId: String,
        account: String,
        outgoing: Boolean,
        rowId: String,
        timestamp: Long,
        hasProtectedPacket: Boolean = true,
        overwriteNewMsgId: Long? = null,
        encodedBase64: String? = null,
        forceRefresh: Boolean = false,
        connected: Boolean = true,
    ): TranslateEntryState {
        if (outgoing && !hasProtectedPacket && encodedBase64.isNullOrEmpty()) {
            return markVoiceUnavailableLocally(messageKey)
        }
        val request = TranslateRequests.voiceTranscribeForChat(
            threadId = threadId,
            account = account,
            outgoing = outgoing,
            rowId = rowId,
            timestamp = timestamp,
            overwriteNewMsgId = overwriteNewMsgId,
            encodedBase64 = encodedBase64,
        )
        return transcribeVoice(messageKey, request, forceRefresh, connected)
    }
}