package dev.agentwechat.litetalk.translate

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回执解析：mobileFeature 信封、error 信封、畸形/意外 kind、各 payload 字段默认值。 */
class TranslateResponsesTest {
    private fun featureReply(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun translatedPayload(item: JSONObject): JSONObject =
        featureReply(JSONObject().put("translatedText", item))

    private fun voicePayload(item: JSONObject): JSONObject =
        featureReply(JSONObject().put("voiceTranscript", item))

    private fun webPayload(item: JSONObject): JSONObject =
        featureReply(JSONObject().put("webTranslateH5", item).put("ok", true))

    private fun expectFailure(outcome: TranslateOutcome<*>): TranslateFailure {
        assertTrue("expected failure but got $outcome", outcome is TranslateOutcome.Failure)
        return (outcome as TranslateOutcome.Failure).failure
    }

    private fun expectTranslated(outcome: TranslateOutcome<TranslatedText>): TranslatedText {
        assertTrue("expected success but got $outcome", outcome is TranslateOutcome.Success<*>)
        @Suppress("UNCHECKED_CAST")
        val success = outcome as TranslateOutcome.Success<TranslatedText>
        return success.value
    }

    @Test
    fun envelopeExtractsMobileFeatureObject() {
        val payload = JSONObject().put("ok", true)
        val outcome = TranslateResponses.envelope(featureReply(payload))
        assertTrue(outcome is TranslateOutcome.Success<*>)
        assertEquals(payload, (outcome as TranslateOutcome.Success<*>).value)
    }

    @Test
    fun envelopeErrorUsesErrorCodeAndOptionalDetail() {
        val bare = expectFailure(TranslateResponses.envelope(JSONObject().put("kind", "error").put("error", "busy")))
        assertEquals("busy", bare.code)
        assertNull(bare.message)
        val detailed = expectFailure(
            TranslateResponses.envelope(
                JSONObject().put("kind", "error").put("error", "busy").put("detail", "请稍后再试"),
            ),
        )
        assertEquals("busy", detailed.code)
        assertEquals("请稍后再试", detailed.message)
    }

    @Test
    fun envelopeErrorWithoutCodeIsUnknown() {
        val failure = expectFailure(TranslateResponses.envelope(JSONObject().put("kind", "error")))
        assertEquals(TranslateOutcome.CODE_UNKNOWN, failure.code)
    }

    @Test
    fun envelopeMissingOrMalformedValues() {
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.envelope(JSONObject())).code,
        )
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.envelope(JSONObject().put("kind", "mobileFeature"))).code,
        )
        assertEquals(
            TranslateOutcome.CODE_UNEXPECTED_KIND,
            expectFailure(TranslateResponses.envelope(JSONObject().put("kind", "session"))).code,
        )
    }

    @Test
    fun parseTranslatedTextReadsAllCamelCaseFields() {
        val outcome = TranslateResponses.parseTranslatedText(
            translatedPayload(
                JSONObject()
                    .put("clientMsgId", 42)
                    .put("translatedText", "Hello")
                    .put("ret", 0)
                    .put("brandWording", "WeChat Translate")
                    .put("targetLang", "en")
                    .put("canReTrans", true),
            ),
        )
        val value = expectTranslated(outcome)
        assertEquals(42L, value.clientMsgId)
        assertEquals("Hello", value.translatedText)
        assertEquals(0, value.ret)
        assertEquals("WeChat Translate", value.brandWording)
        assertEquals("en", value.targetLang)
        assertTrue(value.canReTrans)
    }

    @Test
    fun parseTranslatedTextDefaultsOptionalFields() {
        val value = expectTranslated(
            TranslateResponses.parseTranslatedText(
                translatedPayload(JSONObject().put("translatedText", "Hi")),
            ),
        )
        assertEquals("Hi", value.translatedText)
        assertEquals(0L, value.clientMsgId)
        assertEquals(0, value.ret)
        assertNull(value.brandWording)
        assertEquals("", value.targetLang)
        assertFalse(value.canReTrans)
    }

    @Test
    fun parseTranslatedTextTreatsBlankBrandAsNull() {
        val value = expectTranslated(
            TranslateResponses.parseTranslatedText(
                translatedPayload(JSONObject().put("translatedText", "Hi").put("brandWording", "  ")),
            ),
        )
        assertNull(value.brandWording)
    }

    @Test
    fun parseTranslatedTextMissingOrTypedFieldsAreMalformed() {
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.parseTranslatedText(featureReply(JSONObject()))).code,
        )
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(
                TranslateResponses.parseTranslatedText(translatedPayload(JSONObject().put("ret", 0))),
            ).code,
        )
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(
                TranslateResponses.parseTranslatedText(
                    translatedPayload(JSONObject().put("translatedText", 12)),
                ),
            ).code,
        )
    }

    @Test
    fun parseTranslatedTextPropagatesErrorEnvelope() {
        val failure = expectFailure(
            TranslateResponses.parseTranslatedText(
                JSONObject().put("kind", "error").put("error", "invalid_translate_text"),
            ),
        )
        assertEquals("invalid_translate_text", failure.code)
    }

    @Test
    fun parseVoiceTranscriptReadsAllFields() {
        val outcome = TranslateResponses.parseVoiceTranscript(
            voicePayload(
                JSONObject()
                    .put("voiceId", "42_7_1700")
                    .put("text", "你好")
                    .put("completed", true)
                    .put("status", 0),
            ),
        )
        val value = (outcome as TranslateOutcome.Success<*>).value as VoiceTranscript
        assertEquals("42_7_1700", value.voiceId)
        assertEquals("你好", value.text)
        assertTrue(value.completed)
        assertEquals(0, value.status)
    }

    @Test
    fun parseVoiceTranscriptDefaultsAndMalformed() {
        val outcome = TranslateResponses.parseVoiceTranscript(
            voicePayload(JSONObject().put("text", "部分文字")),
        )
        val value = (outcome as TranslateOutcome.Success<*>).value as VoiceTranscript
        assertEquals("", value.voiceId)
        assertFalse(value.completed)
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.parseVoiceTranscript(featureReply(JSONObject()))).code,
        )
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.parseVoiceTranscript(voicePayload(JSONObject()))).code,
        )
    }

    @Test
    fun parseWebTranslateH5ReadsTargetsAndMetadata() {
        val outcome = TranslateResponses.parseWebTranslateH5(
            webPayload(
                JSONObject()
                    .put("targets", JSONArray().put("你好").put("世界"))
                    .put("status", 0)
                    .put("brandWording", "WeChat Translate")
                    .put("toLang", "zh_CN"),
            ),
        )
        val value = (outcome as TranslateOutcome.Success<*>).value as WebTranslateH5Reply
        assertEquals(listOf("你好", "世界"), value.targets)
        assertEquals(0, value.status)
        assertEquals("WeChat Translate", value.brandWording)
        assertEquals("zh_CN", value.toLang)
        assertTrue(value.hasTranslation)
    }

    @Test
    fun parseWebTranslateH5DefaultsAndBlankDetection() {
        val outcome = TranslateResponses.parseWebTranslateH5(
            webPayload(JSONObject().put("targets", JSONArray().put(""))),
        )
        val value = (outcome as TranslateOutcome.Success<*>).value as WebTranslateH5Reply
        assertFalse(value.hasTranslation)
        assertEquals(0, value.status)
        assertNull(value.brandWording)
        assertNull(value.toLang)
    }

    @Test
    fun parseWebTranslateH5AlignsNonStringTargetsAsBlank() {
        val array = JSONArray().put("a").put(7).put(JSONObject.NULL).put("b")
        val outcome = TranslateResponses.parseWebTranslateH5(
            webPayload(JSONObject().put("targets", array)),
        )
        val value = (outcome as TranslateOutcome.Success<*>).value as WebTranslateH5Reply
        assertEquals(listOf("a", "", "", "b"), value.targets)
        assertTrue(value.hasTranslation)
    }

    @Test
    fun parseWebTranslateH5MissingTargetsIsMalformed() {
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.parseWebTranslateH5(featureReply(JSONObject()))).code,
        )
        assertEquals(
            TranslateOutcome.CODE_MALFORMED,
            expectFailure(TranslateResponses.parseWebTranslateH5(webPayload(JSONObject()))).code,
        )
    }
}