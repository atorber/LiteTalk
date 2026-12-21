package dev.agentwechat.litetalk.translate

import dev.agentwechat.litetalk.i18n.AppLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** TranslateClient 三个 op 的状态判定、错误文案、MessageTranslationStore 缓存与离线语义。 */
class TranslateStateTest {
    private class FakeCall {
        val requests = mutableListOf<JSONObject>()
        private val replies = ArrayDeque<JSONObject>()
        fun enqueue(reply: JSONObject) { replies.addLast(reply) }
        val call: suspend (JSONObject) -> JSONObject = { request ->
            requests.add(request)
            replies.removeFirst()
        }
    }

    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    @After
    fun afterLocale() {
        AppLocale.reset()
    }

    private fun featureReply(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun translatedReply(
        text: String,
        brand: String? = "WeChat Translate",
        targetLang: String = "en",
    ): JSONObject = featureReply(
        JSONObject().put(
            "translatedText",
            JSONObject()
                .put("translatedText", text)
                .put("targetLang", targetLang)
                .apply { if (brand != null) put("brandWording", brand) },
        ),
    )

    private fun voiceReply(text: String, completed: Boolean = true): JSONObject = featureReply(
        JSONObject().put(
            "voiceTranscript",
            JSONObject().put("voiceId", "v1").put("text", text).put("completed", completed),
        ),
    )

    private fun webReply(
        targets: List<String>,
        toLang: String? = null,
        brand: String? = null,
    ): JSONObject = featureReply(
        JSONObject()
            .put("webTranslateH5", JSONObject().put("targets", JSONArray(targets)))
            .apply {
                if (toLang != null) getJSONObject("webTranslateH5").put("toLang", toLang)
                if (brand != null) getJSONObject("webTranslateH5").put("brandWording", brand)
            },
    )

    // ---- 文案辅助 ----

    @Test
    fun translatedNoteUsesBrandOrDefaultAndTargetLanguageLabel() {
        assertEquals("WeChat Translate · English", translatedNote("WeChat Translate", "en", "ja"))
        assertEquals("微信翻译 · 日本語", translatedNote(null, "", "ja"))
        assertEquals("微信翻译 · 日本語", translatedNote("   ", "   ", "ja"))
        assertEquals("微信翻译 · Français", translatedNote(null, "fr", "en"))
    }

    @Test
    fun voiceTranscriptNoteDependsOnCompleted() {
        assertEquals("由微信提供转文字支持", voiceTranscriptNote(true))
        assertEquals("部分识别结果", voiceTranscriptNote(false))
    }

    @Test
    fun translateFailureMessagePrefersServerDetail() {
        assertEquals("稍后再试", translateFailureMessage(TranslateFailure("busy", "稍后再试")))
        assertEquals("翻译失败（busy）。", translateFailureMessage(TranslateFailure("busy")))
        assertEquals("翻译失败（busy）。", translateFailureMessage(TranslateFailure("busy", "   ")))
    }

    @Test
    fun translateFailureMessageMapsMalformedCodesToFriendlyCopy() {
        val friendly = "翻译服务返回了无法识别的结果，请稍后重试。"
        assertEquals(friendly, translateFailureMessage(TranslateFailure(TranslateOutcome.CODE_MALFORMED)))
        assertEquals(friendly, translateFailureMessage(TranslateFailure(TranslateOutcome.CODE_UNEXPECTED_KIND)))
        assertEquals(friendly, translateFailureMessage(TranslateFailure(TranslateOutcome.CODE_UNKNOWN)))
    }

    // ---- TranslateClient.translateText ----

    @Test
    fun translateTextSuccessReturnsTextAndSourceNote() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hello"))
        val request = TranslateRequests.translateText("你好", "en")
        val state = TranslateClient.translateText(fake.call, request, "en")
        assertEquals(TranslateEntryState.Ready("Hello", "WeChat Translate · English"), state)
        assertEquals("translate_text", fake.requests.single().getString("feature"))
    }

    @Test
    fun translateTextFallsBackToRequestedLanguageForNote() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hola", brand = null, targetLang = ""))
        val state = TranslateClient.translateText(
            fake.call,
            TranslateRequests.translateText("hello", "es"),
            "es",
        )
        assertEquals(TranslateEntryState.Ready("Hola", "微信翻译 · Español"), state)
    }

    @Test
    fun translateTextBlankTranslationIsFailure() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("   "))
        val state = TranslateClient.translateText(
            fake.call,
            TranslateRequests.translateText("你好", "en"),
            "en",
        )
        assertEquals(TranslateEntryState.Failed("未返回译文"), state)
    }

    @Test
    fun translateTextErrorEnvelopeUsesDetailOrCodeCopy() = runBlocking {
        val detailed = FakeCall()
        detailed.enqueue(
            JSONObject().put("kind", "error").put("error", "busy").put("detail", "服务繁忙"),
        )
        assertEquals(
            TranslateEntryState.Failed("服务繁忙"),
            TranslateClient.translateText(
                detailed.call,
                TranslateRequests.translateText("你好", "en"),
                "en",
            ),
        )
        val bare = FakeCall()
        bare.enqueue(JSONObject().put("kind", "error").put("error", "busy"))
        assertEquals(
            TranslateEntryState.Failed("翻译失败（busy）。"),
            TranslateClient.translateText(
                bare.call,
                TranslateRequests.translateText("你好", "en"),
                "en",
            ),
        )
    }

    @Test
    fun translateTextExceptionMessageIsSurfaced() = runBlocking {
        val state = TranslateClient.translateText(
            { throw IllegalStateException("网络断开") },
            TranslateRequests.translateText("你好", "en"),
            "en",
        )
        assertEquals(TranslateEntryState.Failed("网络断开"), state)
    }

    @Test
    fun translateTextExceptionWithoutMessageUsesFallback() = runBlocking {
        val state = TranslateClient.translateText(
            { throw RuntimeException() },
            TranslateRequests.translateText("你好", "en"),
            "en",
        )
        assertEquals(TranslateEntryState.Failed("翻译服务暂时不可用，请稍后重试。"), state)
    }

    @Test
    fun translateTextCancellationIsRethrown() = runBlocking {
        try {
            TranslateClient.translateText(
                { throw CancellationException("cancelled") },
                TranslateRequests.translateText("你好", "en"),
                "en",
            )
            fail("cancellation must be rethrown")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    // ---- TranslateClient.transcribeVoice ----

    @Test
    fun transcribeVoiceCompletedAndPartialNotes() = runBlocking {
        val completed = FakeCall()
        completed.enqueue(voiceReply("完整文字", completed = true))
        assertEquals(
            TranslateEntryState.Ready("完整文字", "由微信提供转文字支持"),
            TranslateClient.transcribeVoice(
                completed.call,
                TranslateRequests.voiceTranscribe("42_7_1700"),
            ),
        )
        val partial = FakeCall()
        partial.enqueue(voiceReply("部分文字", completed = false))
        assertEquals(
            TranslateEntryState.Ready("部分文字", "部分识别结果"),
            TranslateClient.transcribeVoice(
                partial.call,
                TranslateRequests.voiceTranscribe("42_7_1700"),
            ),
        )
        assertEquals("voice_transcribe", completed.requests.single().getString("feature"))
    }

    @Test
    fun transcribeVoiceBlankTextFails() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("   "))
        assertEquals(
            TranslateEntryState.Failed("暂无可用转文字结果，请先下载语音或检查连接。"),
            TranslateClient.transcribeVoice(fake.call, TranslateRequests.voiceTranscribe("v1")),
        )
    }

    @Test
    fun transcribeVoiceErrorEnvelopeAndException() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(JSONObject().put("kind", "error").put("error", "not_cached"))
        assertEquals(
            TranslateEntryState.Failed("翻译失败（not_cached）。"),
            TranslateClient.transcribeVoice(fake.call, TranslateRequests.voiceTranscribe("v1")),
        )
        assertEquals(
            TranslateEntryState.Failed("超时"),
            TranslateClient.transcribeVoice(
                { throw IllegalStateException("超时") },
                TranslateRequests.voiceTranscribe("v1"),
            ),
        )
    }

    // ---- TranslateClient.translateWeb ----

    @Test
    fun translateWebSuccessKeepsSourcesAndPairsPositions() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(webReply(listOf("甲", ""), toLang = "ja", brand = "WeChat Translate"))
        val state = TranslateClient.translateWeb(
            fake.call,
            TranslateRequests.webTranslateH5("https://e.com", listOf("a", "b"), toLang = "ja"),
            "ja",
            listOf("a", "b"),
        )
        assertTrue(state is WebTranslateState.Ready)
        val ready = state as WebTranslateState.Ready
        assertEquals(listOf("a", "b"), ready.sources)
        assertEquals(listOf("甲", ""), ready.targets)
        assertEquals("ja", ready.toLang)
        assertEquals("WeChat Translate", ready.brandWording)
        assertEquals(listOf("a" to "甲", "b" to ""), ready.pairs)
        assertEquals("web_translate_h5", fake.requests.single().getString("feature"))
    }

    @Test
    fun translateWebToLangFallsBackToRequested() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(webReply(listOf("译文")))
        val state = TranslateClient.translateWeb(
            fake.call,
            TranslateRequests.webTranslateH5("", listOf("source"), toLang = "en"),
            "en",
            listOf("source"),
        ) as WebTranslateState.Ready
        assertEquals("en", state.toLang)
        assertNull(state.brandWording)
        assertEquals(listOf("source" to "译文"), state.pairs)
    }

    @Test
    fun translateWebBlankTargetsIsFailure() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(webReply(listOf("", "   ")))
        assertEquals(
            WebTranslateState.Failed("未返回译文"),
            TranslateClient.translateWeb(
                fake.call,
                TranslateRequests.webTranslateH5("", listOf("a", "b")),
                "en",
                listOf("a", "b"),
            ),
        )
    }

    @Test
    fun translateWebErrorAndException() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(JSONObject().put("kind", "error").put("error", "too_many"))
        assertEquals(
            WebTranslateState.Failed("翻译失败（too_many）。"),
            TranslateClient.translateWeb(
                fake.call,
                TranslateRequests.webTranslateH5("", listOf("a")),
                "en",
                listOf("a"),
            ),
        )
        assertEquals(
            WebTranslateState.Failed("连接失败"),
            TranslateClient.translateWeb(
                { throw IllegalStateException("连接失败") },
                TranslateRequests.webTranslateH5("", listOf("a")),
                "en",
                listOf("a"),
            ),
        )
    }

    @Test
    fun translateWebCancellationIsRethrown() = runBlocking {
        try {
            TranslateClient.translateWeb(
                { throw CancellationException("stop") },
                TranslateRequests.webTranslateH5("", listOf("a")),
                "en",
                listOf("a"),
            )
            fail("cancellation must be rethrown")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }

    // ---- MessageTranslationStore：文本翻译缓存 ----

    @Test
    fun storeTranslateTextSuccessCachesAndReuses() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hello"))
        val store = MessageTranslationStore(fake.call)
        val result = store.translateText("m1", "你好", "wxid_a", "en", clientMsgId = 5L)
        assertEquals(TranslateEntryState.Ready("Hello", "WeChat Translate · English"), result)
        assertEquals(result, store.textState("m1"))
        assertEquals("translate_text", fake.requests.single().getString("feature"))
        val params = fake.requests.single().getJSONObject("params")
        assertEquals("", params.getString("chat_room_id"))
        assertEquals(5L, params.getLong("client_msg_id"))
        assertEquals(0, params.getInt("scene"))
        val cached = store.translateText("m1", "你好", "wxid_a", "en", clientMsgId = 5L)
        assertEquals(result, cached)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun storeTextCacheIsKeyedByThreadAndLanguage() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hello"))
        fake.enqueue(translatedReply("Hola", targetLang = "es"))
        fake.enqueue(translatedReply("Hi group"))
        val store = MessageTranslationStore(fake.call)
        store.translateText("m1", "你好", "wxid_a", "en")
        val spanish = store.translateText("m1", "你好", "wxid_a", "es")
        assertEquals("Hola", (spanish as TranslateEntryState.Ready).text)
        store.translateText("m1", "你好", "123@chatroom", "en")
        assertEquals(3, fake.requests.size)
        val groupParams = fake.requests[2].getJSONObject("params")
        assertEquals("123@chatroom", groupParams.getString("chat_room_id"))
        assertEquals(1, groupParams.getInt("scene"))
    }

    @Test
    fun storeForceRefreshBypassesCache() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("First"))
        fake.enqueue(translatedReply("Second"))
        val store = MessageTranslationStore(fake.call)
        store.translateText("m1", "你好", "wxid_a", "en")
        val refreshed = store.translateText("m1", "你好", "wxid_a", "en", forceRefresh = true)
        assertEquals("Second", (refreshed as TranslateEntryState.Ready).text)
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun storeOfflineShowsOriginalWithoutCalling() = runBlocking {
        val fake = FakeCall()
        val store = MessageTranslationStore(fake.call)
        val offline = store.translateText("m1", "你好", "wxid_a", "en", connected = false)
        assertEquals(
            TranslateEntryState.Ready("你好", "离线演示：连接微信后将调用云端翻译"),
            offline,
        )
        assertTrue(fake.requests.isEmpty())
        fake.enqueue(translatedReply("Hello"))
        val online = store.translateText("m1", "你好", "wxid_a", "en")
        assertEquals("Hello", (online as TranslateEntryState.Ready).text)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun storeBlankTextFailsWithoutCalling() = runBlocking {
        val fake = FakeCall()
        val store = MessageTranslationStore(fake.call)
        val result = store.translateText("m1", "   ", "wxid_a", "en")
        assertEquals(TranslateEntryState.Failed("消息内容为空，无法翻译。"), result)
        assertEquals(result, store.textState("m1"))
        assertTrue(fake.requests.isEmpty())
    }

    @Test
    fun storeShowsLoadingWhileRequestIsInFlight() = runBlocking {
        var storeRef: MessageTranslationStore? = null
        var observed: TranslateEntryState? = null
        val call: suspend (JSONObject) -> JSONObject = {
            observed = storeRef?.textState("m1")
            translatedReply("Done")
        }
        val store = MessageTranslationStore(call)
        storeRef = store
        val result = store.translateText("m1", "你好", "wxid_a", "en")
        assertEquals(TranslateEntryState.Loading, observed)
        assertTrue(result is TranslateEntryState.Ready)
        assertEquals(result, store.textState("m1"))
    }

    @Test
    fun storeFailuresAreNotCached() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(JSONObject().put("kind", "error").put("error", "busy"))
        fake.enqueue(translatedReply("OK"))
        val store = MessageTranslationStore(fake.call)
        val failed = store.translateText("m1", "你好", "wxid_a", "en")
        assertTrue(failed is TranslateEntryState.Failed)
        val retried = store.translateText("m1", "你好", "wxid_a", "en")
        assertEquals("OK", (retried as TranslateEntryState.Ready).text)
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun storeClearTranslationKeepsCacheButClearCachesForcesNetwork() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hello"))
        fake.enqueue(translatedReply("Hello again"))
        val store = MessageTranslationStore(fake.call)
        val first = store.translateText("m1", "你好", "wxid_a", "en")
        store.clearTranslation("m1")
        assertNull(store.textState("m1"))
        val cachedAgain = store.translateText("m1", "你好", "wxid_a", "en")
        assertEquals(first, cachedAgain)
        assertEquals(1, fake.requests.size)
        store.clearCaches()
        val fresh = store.translateText("m1", "你好", "wxid_a", "en")
        assertEquals("Hello again", (fresh as TranslateEntryState.Ready).text)
        assertEquals(2, fake.requests.size)
    }

    // ---- MessageTranslationStore：语音转文字 ----

    @Test
    fun storeTranscribeVoiceCachesSuccess() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("转写结果", completed = true))
        val store = MessageTranslationStore(fake.call)
        val request = TranslateRequests.voiceTranscribe("42_7_1700")
        val result = store.transcribeVoice("m1", request)
        assertEquals(TranslateEntryState.Ready("转写结果", "由微信提供转文字支持"), result)
        assertEquals(result, store.voiceState("m1"))
        assertEquals("voice_transcribe", fake.requests.single().getString("feature"))
        val cached = store.transcribeVoice("m1", request)
        assertEquals(result, cached)
        assertEquals(1, fake.requests.size)
        fake.enqueue(voiceReply("刷新结果", completed = false))
        val refreshed = store.transcribeVoice("m1", request, forceRefresh = true)
        assertEquals(TranslateEntryState.Ready("刷新结果", "部分识别结果"), refreshed)
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun storeTranscribeVoiceForceRefreshAndOffline() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("第一次", completed = true))
        fake.enqueue(voiceReply("第二次", completed = false))
        val store = MessageTranslationStore(fake.call)
        val request = TranslateRequests.voiceTranscribe("v1")
        store.transcribeVoice("m1", request)
        val refreshed = store.transcribeVoice("m1", request, forceRefresh = true)
        assertEquals(TranslateEntryState.Ready("第二次", "部分识别结果"), refreshed)
        assertEquals(2, fake.requests.size)
        val offline = store.transcribeVoice("m2", request, connected = false)
        assertEquals(
            TranslateEntryState.Failed("暂无可用转文字结果，请先下载语音或检查连接。"),
            offline,
        )
        assertEquals(2, fake.requests.size)
    }

    @Test
    fun markVoiceUnavailableLocallyStoresFailure() {
        val store = MessageTranslationStore({ JSONObject() })
        val result = store.markVoiceUnavailableLocally("m1")
        assertEquals(TranslateEntryState.Failed("本地暂无该语音缓存，无法转文字。"), result)
        assertEquals(result, store.voiceState("m1"))
    }

    @Test
    fun outgoingVoiceWithoutProtectedPacketFailsWithoutCall() = runBlocking {
        val fake = FakeCall()
        val store = MessageTranslationStore(fake.call)
        val result = store.transcribeVoiceForChat(
            messageKey = "m1",
            threadId = "wxid_peer",
            account = "me",
            outgoing = true,
            rowId = "42",
            timestamp = 1_700_000_000_000L,
            hasProtectedPacket = false,
        )
        assertEquals(TranslateEntryState.Failed("本地暂无该语音缓存，无法转文字。"), result)
        assertTrue(fake.requests.isEmpty())
        assertEquals(result, store.voiceState("m1"))
    }

    @Test
    fun protectedPacketVoiceBuildsVoiceTranscribeRequestFromChatFields() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("语音文字", completed = true))
        val store = MessageTranslationStore(fake.call)
        val result = store.transcribeVoiceForChat(
            messageKey = "m1",
            threadId = "wxid_peer",
            account = "me",
            outgoing = true,
            rowId = "42",
            timestamp = 1_700_000_000_000L,
            hasProtectedPacket = true,
            encodedBase64 = "QUJD",
        )
        assertTrue(result is TranslateEntryState.Ready)
        val request = fake.requests.single()
        assertEquals("voice_transcribe", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(TranslateRequests.voiceId("42", 42L, 1_700_000_000_000L), params.getString("voice_id"))
        assertEquals(42L, params.getLong("new_msg_id"))
        assertEquals("me", params.getString("from_user"))
        assertEquals("wxid_peer", params.getString("to_user"))
        assertEquals(1, params.getInt("scene"))
        assertEquals(16000, params.getInt("sample_rate"))
        assertEquals("QUJD", params.getString("encoded_base64"))
    }

    @Test
    fun outgoingVoiceWithBase64StillCallsCloud() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("本地缓存语音转写"))
        val store = MessageTranslationStore(fake.call)
        val result = store.transcribeVoiceForChat(
            messageKey = "m1",
            threadId = "wxid_peer",
            account = "me",
            outgoing = true,
            rowId = "42",
            timestamp = 1_700_000_000_000L,
            hasProtectedPacket = false,
            encodedBase64 = "QUJD",
        )
        assertTrue(result is TranslateEntryState.Ready)
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun incomingVoiceWithoutProtectedPacketStillCallsCloud() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(voiceReply("收到的语音"))
        val store = MessageTranslationStore(fake.call)
        val result = store.transcribeVoiceForChat(
            messageKey = "m1",
            threadId = "123@chatroom",
            account = "me",
            outgoing = false,
            rowId = "7",
            timestamp = 1_700_000_000L,
            hasProtectedPacket = false,
        )
        assertTrue(result is TranslateEntryState.Ready)
        val params = fake.requests.single().getJSONObject("params")
        assertEquals("123@chatroom", params.getString("from_user"))
        assertEquals("me", params.getString("to_user"))
        assertEquals(2, params.getInt("scene"))
        assertEquals(7L, params.getLong("new_msg_id"))
    }

    @Test
    fun storeClearAllClearsTextAndVoiceStates() = runBlocking {
        val fake = FakeCall()
        fake.enqueue(translatedReply("Hello"))
        fake.enqueue(voiceReply("语音"))
        val store = MessageTranslationStore(fake.call)
        store.translateText("m1", "你好", "wxid_a", "en")
        store.transcribeVoice("m2", TranslateRequests.voiceTranscribe("v1"))
        store.clearVoice("m2")
        assertNull(store.voiceState("m2"))
        assertTrue(store.textState("m1") is TranslateEntryState.Ready)
        store.clearAll()
        assertNull(store.textState("m1"))
    }
}