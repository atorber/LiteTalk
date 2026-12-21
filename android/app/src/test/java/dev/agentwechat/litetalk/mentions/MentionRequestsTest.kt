package dev.agentwechat.litetalk.mentions

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MentionRequestsTest {
    private fun sendText(): JSONObject = JSONObject()
        .put("action", "send_text")
        .put("account", "wxid_me")
        .put("recipient", "1001@chatroom")
        .put("body", "hello")
        .put("operation", "op-1")
        .put("client_id", 123L)
        .put("created_at", 1700000000L)

    @Test
    fun withMentionsWritesExactRustFieldsAndKeepsTheInputRequestImmutable() {
        val request = sendText()
        request.put("mentions", JSONArray().put("old"))
        request.put("mention_everyone", true)
        val original = request.toString()

        val out = MentionRequests.withMentions(request, listOf("wxid_bob", "wxid_alice"), false)

        assertEquals("send_text", out.getString("action"))
        assertEquals("wxid_me", out.getString("account"))
        assertEquals("1001@chatroom", out.getString("recipient"))
        assertEquals("hello", out.getString("body"))
        assertEquals("op-1", out.getString("operation"))
        assertEquals(123L, out.getLong("client_id"))
        assertEquals(1700000000L, out.getLong("created_at"))
        val array = out.getJSONArray("mentions")
        assertEquals(2, array.length())
        assertEquals("wxid_bob", array.getString(0))
        assertEquals("wxid_alice", array.getString(1))
        assertFalse(out.getBoolean("mention_everyone"))
        assertTrue(out.has("mentions"))
        assertTrue(out.has("mention_everyone"))
        assertFalse(out.has("mentionEveryone"))
        assertFalse(out.has("mentionEeveryone"))
        assertTrue(out.keys().asSequence().toSet().containsAll(
            setOf("mentions", "mention_everyone", "action", "account", "recipient", "body", "operation", "client_id", "created_at"),
        ))

        assertEquals(original, request.toString())
        assertEquals("old", request.getJSONArray("mentions").getString(0))
        assertTrue(request.getBoolean("mention_everyone"))
    }

    @Test
    fun withMentionsSupportsEveryoneWithAnEmptyMentionsArray() {
        val out = MentionRequests.withMentions(sendText(), emptyList(), true)
        assertEquals(0, out.getJSONArray("mentions").length())
        assertTrue(out.getBoolean("mention_everyone"))
        val reparsed = JSONObject(out.toString())
        assertEquals(0, reparsed.getJSONArray("mentions").length())
        assertTrue(reparsed.getBoolean("mention_everyone"))
    }

    @Test
    fun withPlanCopiesTheValidatedPlanFields() {
        val plan = MentionSendPlan(
            ok = true,
            text = "hello",
            body = "@Alice\u2005hello",
            mentions = listOf("wxid_alice"),
            everyone = false,
            reason = null,
        )
        val out = MentionRequests.withPlan(sendText().put("body", plan.body), plan)
        assertEquals("@Alice\u2005hello", out.getString("body"))
        assertEquals(1, out.getJSONArray("mentions").length())
        assertEquals("wxid_alice", out.getJSONArray("mentions").getString(0))
        assertFalse(out.getBoolean("mention_everyone"))

        val everyone = plan.copy(
            body = "@all\u2005hello",
            mentions = emptyList(),
            everyone = true,
        )
        val everyoneOut = MentionRequests.withPlan(sendText(), everyone)
        assertEquals(0, everyoneOut.getJSONArray("mentions").length())
        assertTrue(everyoneOut.getBoolean("mention_everyone"))
    }

    @Test
    fun withPlanRejectsAFailedPlan() {
        val failed = MentionSendPlan.failed("hello", "no")
        assertThrows(IllegalArgumentException::class.java) {
            MentionRequests.withPlan(sendText(), failed)
        }
    }
}