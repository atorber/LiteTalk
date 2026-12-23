package dev.agentwechat.litetalk.moments

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朋友圈交互请求构造的宿主单测：信封与 intent 的键必须与
 * rust/crates/protocol-bridge/src/moments.rs 的 `Intent`（deny_unknown_fields）逐字一致，
 * 且信封本身不带 account / generation（由 InboxController 绑定）。
 */
class MomentsWriteRequestsTest {
    @Test
    fun submitIntentCarriesEveryRequiredFieldAndNoUnknownKeys() {
        val request = MomentsWriteRequests.submitIntent(
            account = "wxid_me",
            postId = "post-1",
            version = "v1",
            kind = "like",
        )
        assertEquals("moments_submit", request.getString("action"))
        assertEquals(setOf("action", "intent"), request.keys().asSequence().toSet())

        val intent = request.getJSONObject("intent")
        assertEquals(
            setOf("account", "operation", "post", "version", "kind", "content"),
            intent.keys().asSequence().toSet(),
        )
        assertEquals("wxid_me", intent.getString("account"))
        assertEquals("post-1", intent.getString("post"))
        assertEquals("v1", intent.getString("version"))
        assertEquals("like", intent.getString("kind"))
        assertEquals("", intent.getString("content"))
        UUID.fromString(intent.getString("operation"))
    }

    @Test
    fun commentIntentAddsOnlyTheOptionalKeysItWasGiven() {
        val intent = MomentsWriteRequests.submitIntent(
            account = "wxid_me",
            postId = "post-1",
            version = "v1",
            kind = "comment",
            content = "hello",
            commentId = 7,
            replyCommentId = 9,
            replyUsername = "wxid_peer",
        ).getJSONObject("intent")
        assertEquals(
            setOf(
                "account", "operation", "post", "version", "kind", "content",
                "comment", "reply_comment_id", "reply_username",
            ),
            intent.keys().asSequence().toSet(),
        )
        assertEquals("hello", intent.getString("content"))
        assertEquals(7, intent.getInt("comment"))
        assertEquals(9, intent.getInt("reply_comment_id"))
        assertEquals("wxid_peer", intent.getString("reply_username"))

        val partial = MomentsWriteRequests.submitIntent(
            account = "wxid_me",
            postId = "post-1",
            version = "v1",
            kind = "comment",
            content = "hello",
            commentId = 7,
        ).getJSONObject("intent")
        assertTrue(partial.has("comment"))
        assertFalse(partial.has("reply_comment_id"))
        assertFalse(partial.has("reply_username"))
    }

    @Test
    fun blankReplyUsernameIsOmitted() {
        for (blank in listOf(null, "", "   ")) {
            val intent = MomentsWriteRequests.submitIntent(
                account = "wxid_me",
                postId = "post-1",
                version = "v1",
                kind = "comment",
                content = "hi",
                commentId = 1,
                replyCommentId = 2,
                replyUsername = blank,
            ).getJSONObject("intent")
            assertFalse(intent.has("reply_username"))
            assertTrue(intent.has("reply_comment_id"))
        }
    }

    @Test
    fun everySubmitGetsItsOwnOperation() {
        val first = MomentsWriteRequests.submitIntent("wxid_me", "post-1", "v1", "like").getJSONObject("intent")
        val second = MomentsWriteRequests.submitIntent("wxid_me", "post-1", "v1", "like").getJSONObject("intent")
        assertNotEquals(first.getString("operation"), second.getString("operation"))
        assertEquals(first.getString("post"), second.getString("post"))
    }

    @Test
    fun simpleActionsUseTheRustActionNames() {
        val forget = MomentsWriteRequests.forgetPost("post-1")
        assertEquals("moments_forget", forget.getString("action"))
        assertEquals("post-1", forget.getString("id"))
        assertEquals(setOf("action", "id"), forget.keys().asSequence().toSet())

        val detail = MomentsWriteRequests.detail("post-1")
        assertEquals("moments_detail", detail.getString("action"))
        assertEquals("post-1", detail.getString("post"))
        assertEquals(setOf("action", "post"), detail.keys().asSequence().toSet())

        val read = MomentsWriteRequests.markNoticesRead(1_700_000_000L)
        assertEquals("moment_notices_read", read.getString("action"))
        assertEquals(1_700_000_000L, read.getLong("through"))
        assertEquals(setOf("action", "through"), read.keys().asSequence().toSet())

        val sync = MomentsWriteRequests.syncNotifications()
        assertEquals("moments_sync", sync.getString("action"))
        assertEquals(setOf("action"), sync.keys().asSequence().toSet())
    }

    @Test
    fun envelopesNeverCarryAccountOrGeneration() {
        val envelopes = listOf(
            MomentsWriteRequests.submitIntent("wxid_me", "post-1", "v1", "like"),
            MomentsWriteRequests.forgetPost("post-1"),
            MomentsWriteRequests.detail("post-1"),
            MomentsWriteRequests.markNoticesRead(1L),
            MomentsWriteRequests.syncNotifications(),
        )
        for (envelope in envelopes) {
            assertFalse(envelope.getString("action"), envelope.has("generation"))
            assertFalse(envelope.getString("action"), envelope.has("account"))
        }
        assertEquals("wxid_me", envelopes.first().getJSONObject("intent").getString("account"))
    }

    @Test
    fun submitIntentSerializesAsPlainJson() {
        val text = MomentsWriteRequests.submitIntent("wxid_me", "post-1", "v1", "like").toString()
        val parsed = JSONObject(text)
        assertEquals("moments_submit", parsed.getString("action"))
        assertEquals("like", parsed.getJSONObject("intent").getString("kind"))
    }
}
