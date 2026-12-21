package dev.agentwechat.litetalk.translate

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 请求构造：mobile_feature 信封、字段可空性、Rust 校验边界、聊天语音参数推导。 */
class TranslateRequestsTest {
    private fun params(request: JSONObject): JSONObject = request.getJSONObject("params")

    private fun keys(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    @Test
    fun translateTextUsesMobileFeatureEnvelope() {
        val request = TranslateRequests.translateText("你好", "en")
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("translate_text", request.getString("feature"))
        assertEquals("你好", params(request).getString("text"))
        assertEquals("en", params(request).getString("target_lang"))
        assertEquals(0, params(request).getInt("scene"))
        assertFalse(request.has("account"))
        assertFalse(request.has("generation"))
        assertFalse(params(request).has("account"))
        assertFalse(params(request).has("generation"))
    }

    @Test
    fun translateTextMinimalParamsOmitOptionalFields() {
        val request = TranslateRequests.translateText("hello")
        val p = params(request)
        assertEquals(setOf("text", "target_lang", "scene"), keys(p))
        assertEquals("zh_CN", p.getString("target_lang"))
        assertFalse(p.has("chat_room_id"))
        assertFalse(p.has("client_msg_id"))
    }

    @Test
    fun translateTextIncludesChatRoomAndClientMessageIdWhenProvided() {
        val request = TranslateRequests.translateText(
            text = "hello",
            targetLang = "ja",
            scene = 1,
            chatRoomId = "123@chatroom",
            clientMsgId = 42L,
        )
        val p = params(request)
        assertEquals("123@chatroom", p.getString("chat_room_id"))
        assertEquals(42L, p.getLong("client_msg_id"))
        assertEquals(1, p.getInt("scene"))
        assertEquals("ja", p.getString("target_lang"))
    }

    @Test
    fun translateTextTruncatesClientMessageIdToU32() {
        val request = TranslateRequests.translateText("hello", clientMsgId = 0x1_0000_0001L)
        assertEquals(1L, params(request).getLong("client_msg_id"))
        val max = TranslateRequests.translateText("hello", clientMsgId = 0xffff_ffffL)
        assertEquals(0xffff_ffffL, params(max).getLong("client_msg_id"))
    }

    @Test
    fun translateTextRejectsBlankAndOversizeText() {
        try {
            TranslateRequests.translateText("   ")
            fail("blank text must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            TranslateRequests.translateText("a".repeat(TranslateRequests.MAX_TEXT_BYTES + 1))
            fail("oversize text must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        // 恰好 16 KiB 可以通过
        val ok = TranslateRequests.translateText("a".repeat(TranslateRequests.MAX_TEXT_BYTES))
        assertEquals(TranslateRequests.MAX_TEXT_BYTES, params(ok).getString("text").length)
    }

    @Test
    fun translateChatMessagePrivateHasEmptyChatRoomAndSceneZero() {
        val request = TranslateRequests.translateChatMessage("hi", "wxid_me", "en", clientMsgId = 7L)
        val p = params(request)
        assertEquals("translate_text", request.getString("feature"))
        assertEquals("", p.getString("chat_room_id"))
        assertEquals(0, p.getInt("scene"))
        assertEquals(7L, p.getLong("client_msg_id"))
        assertEquals("en", p.getString("target_lang"))
    }

    @Test
    fun translateChatMessageGroupPassesRoomAndSceneOne() {
        val request = TranslateRequests.translateChatMessage("hi", "123@chatroom", "zh_CN", clientMsgId = 8L)
        val p = params(request)
        assertEquals("123@chatroom", p.getString("chat_room_id"))
        assertEquals(1, p.getInt("scene"))
        assertEquals(8L, p.getLong("client_msg_id"))
    }

    @Test
    fun translateOcrTextUsesSceneTwoWithoutChatRoomOrClientId() {
        val request = TranslateRequests.translateOcrText("识别到的文字", "en")
        val p = params(request)
        assertEquals(setOf("text", "target_lang", "scene"), keys(p))
        assertEquals(2, p.getInt("scene"))
        assertEquals("en", p.getString("target_lang"))
    }

    @Test
    fun voiceTranscribeMinimalHasExactVariantFields() {
        val request = TranslateRequests.voiceTranscribe(voiceId = "42_7_1700")
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("voice_transcribe", request.getString("feature"))
        val p = params(request)
        assertEquals(
            setOf("voice_id", "new_msg_id", "from_user", "to_user", "scene", "sample_rate"),
            keys(p),
        )
        assertEquals("42_7_1700", p.getString("voice_id"))
        assertEquals(0L, p.getLong("new_msg_id"))
        assertEquals("", p.getString("from_user"))
        assertEquals("", p.getString("to_user"))
        assertEquals(1, p.getInt("scene"))
        assertEquals(16000, p.getInt("sample_rate"))
        assertFalse(p.has("msg_id"))
        assertFalse(p.has("encoded_base64"))
    }

    @Test
    fun voiceTranscribeIncludesOptionalFieldsOnlyWhenNonEmpty() {
        val request = TranslateRequests.voiceTranscribe(
            voiceId = "v1",
            newMsgId = 99L,
            fromUser = "from",
            toUser = "to",
            scene = 2,
            encodedBase64 = "U0lMSw==",
            msgId = 12,
        )
        val p = params(request)
        assertEquals(99L, p.getLong("new_msg_id"))
        assertEquals("from", p.getString("from_user"))
        assertEquals("to", p.getString("to_user"))
        assertEquals(2, p.getInt("scene"))
        assertEquals("U0lMSw==", p.getString("encoded_base64"))
        assertEquals(12, p.getInt("msg_id"))
        val blank = TranslateRequests.voiceTranscribe("v1", encodedBase64 = "")
        assertFalse(params(blank).has("encoded_base64"))
    }

    @Test
    fun voiceTranscribeRejectsEmptyAndOversizeVoiceId() {
        try {
            TranslateRequests.voiceTranscribe("")
            fail("empty voice_id must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            TranslateRequests.voiceTranscribe("v".repeat(TranslateRequests.MAX_VOICE_ID_LENGTH + 1))
            fail("voice_id over 256 chars must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        val ok = TranslateRequests.voiceTranscribe("v".repeat(TranslateRequests.MAX_VOICE_ID_LENGTH))
        assertEquals(TranslateRequests.MAX_VOICE_ID_LENGTH, params(ok).getString("voice_id").length)
    }

    @Test
    fun webTranslateH5PreservesSourcesOrderAndDefaults() {
        val request = TranslateRequests.webTranslateH5("https://e.com", listOf("one", "two"))
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("web_translate_h5", request.getString("feature"))
        val p = params(request)
        assertEquals("https://e.com", p.getString("url"))
        assertEquals("", p.getString("from_lang"))
        assertEquals("", p.getString("to_lang"))
        val sources = p.getJSONArray("sources")
        assertEquals(2, sources.length())
        assertEquals("one", sources.getString(0))
        assertEquals("two", sources.getString(1))
        assertEquals(setOf("url", "sources", "from_lang", "to_lang"), keys(p))
    }

    @Test
    fun webTranslateH5RejectsInvalidSources() {
        try {
            TranslateRequests.webTranslateH5("", emptyList())
            fail("empty sources must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            TranslateRequests.webTranslateH5("", listOf("  ", ""))
            fail("all-blank sources must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            TranslateRequests.webTranslateH5("", List(TranslateRequests.MAX_WEB_SOURCES + 1) { "x" })
            fail("more than 200 sources must be rejected")
        } catch (_: IllegalArgumentException) {
        }
        val max = TranslateRequests.webTranslateH5("", List(TranslateRequests.MAX_WEB_SOURCES) { "x" })
        assertEquals(TranslateRequests.MAX_WEB_SOURCES, params(max).getJSONArray("sources").length())
    }

    @Test
    fun webTranslateH5KeepsCustomDirectionsAndBlankUrl() {
        val request = TranslateRequests.webTranslateH5("", listOf("hi"), fromLang = "auto", toLang = "ja")
        val p = params(request)
        assertEquals("", p.getString("url"))
        assertEquals("auto", p.getString("from_lang"))
        assertEquals("ja", p.getString("to_lang"))
        assertEquals("hi", p.getJSONArray("sources").getString(0))
    }

    @Test
    fun isGroupThreadMatchesAndroidConventions() {
        assertTrue(TranslateRequests.isGroupThread("12345@chatroom"))
        assertTrue(TranslateRequests.isGroupThread("123@im.chatroom"))
        assertTrue(TranslateRequests.isGroupThread("123@qy_g"))
        assertFalse(TranslateRequests.isGroupThread("wxid_123"))
        assertFalse(TranslateRequests.isGroupThread("gh_123"))
        assertFalse(TranslateRequests.isGroupThread("123@openim"))
        assertFalse(TranslateRequests.isGroupThread(""))
    }

    @Test
    fun scenesFollowIosMapping() {
        assertEquals(1, TranslateRequests.translateScene("123@chatroom"))
        assertEquals(0, TranslateRequests.translateScene("wxid_1"))
        assertEquals(2, TranslateRequests.voiceScene("123@chatroom"))
        assertEquals(3, TranslateRequests.voiceScene("gh_abc"))
        assertEquals(1, TranslateRequests.voiceScene("wxid_1"))
    }

    @Test
    fun voiceParticipantsDependOnOutgoing() {
        assertEquals("me" to "wxid_peer", TranslateRequests.voiceParticipants("wxid_peer", "me", true))
        assertEquals("wxid_peer" to "me", TranslateRequests.voiceParticipants("wxid_peer", "me", false))
    }

    @Test
    fun voiceCreateTimeNormalizesSecondsAndMillis() {
        assertEquals(1_700_000_000L, TranslateRequests.voiceCreateTime(1_700_000_000L))
        assertEquals(1_700_000_000L, TranslateRequests.voiceCreateTime(1_700_000_000_000L))
        assertEquals(0L, TranslateRequests.voiceCreateTime(-5L))
    }

    @Test
    fun voiceLocalTagIsUnsignedKotlinHash() {
        val expected = "abc".hashCode().toLong() and 0xffff_ffffL
        assertEquals(expected, TranslateRequests.voiceLocalTag("abc"))
        assertTrue(TranslateRequests.voiceLocalTag("abc") in 0..0xffff_ffffL)
    }

    @Test
    fun voiceIdUsesTagNewMsgIdAndCreateTime() {
        val expected = "${"123".hashCode().toLong() and 0xffff_ffffL}_456_1700000000"
        assertEquals(expected, TranslateRequests.voiceId("123", 456L, 1_700_000_000_000L))
    }

    @Test
    fun chatClientMsgIdTruncatesToU32AndFallsBackToZero() {
        assertEquals(1L, TranslateRequests.chatClientMsgId("4294967297"))
        assertEquals(42L, TranslateRequests.chatClientMsgId("42"))
        assertEquals(0L, TranslateRequests.chatClientMsgId("abc"))
        assertEquals(0L, TranslateRequests.chatClientMsgId("18446744073709551616"))
    }

    @Test
    fun newMsgIdPrefersOverwriteAndFallsBackToRowId() {
        assertEquals(456L, TranslateRequests.newMsgId("123", 456L))
        assertEquals(123L, TranslateRequests.newMsgId("123", null))
        assertEquals(0L, TranslateRequests.newMsgId("abc", null))
        assertEquals(123L, TranslateRequests.newMsgId("123", -1L))
    }

    @Test
    fun voiceTranscribeForChatBuildsExpectedRequest() {
        val request = TranslateRequests.voiceTranscribeForChat(
            threadId = "123@chatroom",
            account = "me",
            outgoing = false,
            rowId = "42",
            timestamp = 1_700_000_000_000L,
            overwriteNewMsgId = null,
            encodedBase64 = "U0lMSw==",
        )
        val p = params(request)
        assertEquals("voice_transcribe", request.getString("feature"))
        assertEquals(TranslateRequests.voiceId("42", 42L, 1_700_000_000_000L), p.getString("voice_id"))
        assertEquals(42L, p.getLong("new_msg_id"))
        assertEquals("123@chatroom", p.getString("from_user"))
        assertEquals("me", p.getString("to_user"))
        assertEquals(2, p.getInt("scene"))
        assertEquals(16000, p.getInt("sample_rate"))
        assertEquals("U0lMSw==", p.getString("encoded_base64"))
        assertFalse(p.has("msg_id"))
    }

    @Test
    fun voiceTranscribeForChatUsesOverwriteNewMsgIdAndOmitsAbsentBase64() {
        val request = TranslateRequests.voiceTranscribeForChat(
            threadId = "wxid_peer",
            account = "me",
            outgoing = true,
            rowId = "42",
            timestamp = 1_700_000_000L,
            overwriteNewMsgId = 777L,
        )
        val p = params(request)
        assertEquals(777L, p.getLong("new_msg_id"))
        assertEquals("me", p.getString("from_user"))
        assertEquals("wxid_peer", p.getString("to_user"))
        assertEquals(1, p.getInt("scene"))
        assertFalse(p.has("encoded_base64"))
        assertEquals(TranslateRequests.voiceId("42", 777L, 1_700_000_000L), p.getString("voice_id"))
    }

    @Test
    fun voiceTranscribeForChatBrandThreadUsesSceneThree() {
        val request = TranslateRequests.voiceTranscribeForChat(
            threadId = "gh_123",
            account = "me",
            outgoing = false,
            rowId = "7",
            timestamp = 100L,
        )
        assertEquals(3, params(request).getInt("scene"))
    }

    @Test
    fun webSourcesArrayIsAJsonArray() {
        val request = TranslateRequests.webTranslateH5("u", listOf("a"))
        assertTrue(params(request).get("sources") is JSONArray)
    }
}