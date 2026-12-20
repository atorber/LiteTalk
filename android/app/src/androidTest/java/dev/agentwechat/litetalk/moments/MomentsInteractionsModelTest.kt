package dev.agentwechat.litetalk.moments

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 互动收件箱模型的纯测试（无会话、无网络）：moments_sync 回执解析、台账编解码、
 * 合并去重与未读判定、已读水位推进。字段与 Rust apply_moments_sync 的回包逐键对齐。
 */
class MomentsInteractionsModelTest {
    private val account = "wxid_me"

    private fun key(text: String): String = Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP)

    private fun row(
        id: String,
        from: String = "wxid_friend",
        kind: Int = 1,
        category: String = "like",
        createdAt: Long = 100,
        content: String = "",
        post: String = "30",
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("post_id", post)
        .put("from_username", from)
        .put("from_nickname", "朋友")
        .put("to_username", account)
        .put("to_nickname", "我")
        .put("kind", kind)
        .put("category", category)
        .put("content", content)
        .put("created_at", createdAt)
        .put("comment_id", JSONObject.NULL)
        .put("reply_comment_id", JSONObject.NULL)
        .put("comment_id2", JSONObject.NULL)
        .put("reply_comment_id2", JSONObject.NULL)
        .put("ref_content", JSONObject.NULL)

    private fun reply(nextKey: String?, vararg rows: JSONObject): JSONObject = JSONObject()
        .put("kind", "moments_sync")
        .put("account", account)
        .put("momentsSync", JSONObject()
            .put("next_key", nextKey ?: "")
            .put("has_more", false)
            .put("interactions", JSONArray(rows.toList()))
            .put("moments", JSONObject.NULL))

    private val empty = MomentsInteractionsModel.State(null, emptyList(), emptySet(), 0, emptySet())

    @Test
    fun parseSyncReadsEveryInteractionKeyAndKeepsNulls() {
        val parsed = MomentsInteractionsModel.parseSync(
            reply(key("cursor-1"), row("a").put("comment_id", 7).put("comment_id2", "9").put("ref_content", "原文")),
            account,
        )
        assertEquals("cursor-1", String(parsed.nextKey!!))
        assertEquals(false, parsed.hasMore)
        assertNull(parsed.moments)
        val item = parsed.interactions.single()
        assertEquals("a", item.id)
        assertEquals("30", item.postID)
        assertEquals("wxid_friend", item.fromUsername)
        assertEquals(1, item.kind)
        assertEquals("like", item.category)
        assertEquals(100L, item.createdAt)
        assertEquals(7, item.commentID)
        assertEquals("9", item.commentID2)
        assertNull(item.replyCommentID)
        assertNull(item.replyCommentID2)
        assertEquals("原文", item.refContent)
    }

    @Test
    fun parseSyncRejectsForeignKindAccountAndMissingBody() {
        val foreignKind = reply(key("k")).put("kind", "moments_error")
        val foreignAccount = reply(key("k")).put("account", "wxid_other")
        val missingBody = reply(key("k")).also { it.remove("momentsSync") }
        val badCursor = reply("!!not-base64!!")
        for (bad in listOf(foreignKind, foreignAccount, missingBody, badCursor)) {
            try {
                MomentsInteractionsModel.parseSync(bad, account)
                fail("必须拒绝：$bad")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun decodeSyncKeyBoundsTheCursor() {
        assertNull(MomentsInteractionsModel.decodeSyncKey(""))
        assertEquals(4096, MomentsInteractionsModel.decodeSyncKey(key("x".repeat(4096)))!!.size)
        try {
            MomentsInteractionsModel.decodeSyncKey(key("x".repeat(4097)))
            fail("超过 4096 字节的游标必须拒绝")
        } catch (_: IllegalArgumentException) { }
    }

    @Test
    fun mergeDeduplicatesKeepsNewestFirstAndCapsAt300() {
        val first = MomentsInteractionsModel.merge(
            empty,
            MomentsInteractionsModel.parseSync(reply(key("k1"), row("a", createdAt = 10), row("b", createdAt = 20)), account),
            account,
        )
        assertEquals(listOf("b", "a"), first.interactions.map { it.id })
        assertEquals(setOf("a", "b"), first.unreadIds)
        assertEquals("k1", String(first.syncKey!!))
        val second = MomentsInteractionsModel.merge(
            first,
            MomentsInteractionsModel.parseSync(reply(key("k2"), row("a", createdAt = 10), row("c", createdAt = 5)), account),
            account,
        )
        assertEquals(listOf("b", "a", "c"), second.interactions.map { it.id })
        assertEquals("k2", String(second.syncKey!!))
        val many = (1..400).map { row("n$it", createdAt = it.toLong()) }
        val capped = MomentsInteractionsModel.merge(
            empty,
            MomentsInteractionsModel.parseSync(reply(key("k3"), *many.toTypedArray()), account),
            account,
        )
        assertEquals(MomentsInteractionsModel.MAX_INTERACTIONS, capped.interactions.size)
        assertEquals("n400", capped.interactions.first().id)
        assertEquals("n101", capped.interactions.last().id)
    }

    @Test
    fun ownInteractionsAndWatermarkedItemsAreNotUnread() {
        val merged = MomentsInteractionsModel.merge(
            MomentsInteractionsModel.State(null, emptyList(), emptySet(), 150, emptySet()),
            MomentsInteractionsModel.parseSync(
                reply(key("k"), row("mine", from = account, createdAt = 900), row("old", createdAt = 150), row("new", createdAt = 151)),
                account,
            ),
            account,
        )
        assertEquals(setOf("new"), merged.unreadIds)
        assertEquals(150L, merged.readThrough)
    }

    @Test
    fun markAllReadAdvancesWatermarkOnlyWhenItMoves() {
        assertNull(MomentsInteractionsModel.markAllRead(empty))
        val unread = MomentsInteractionsModel.merge(
            empty,
            MomentsInteractionsModel.parseSync(reply(key("k"), row("a", createdAt = 100), row("b", createdAt = 300)), account),
            account,
        )
        val read = MomentsInteractionsModel.markAllRead(unread)!!
        assertEquals(300L, read.readThrough)
        assertTrue(read.unreadIds.isEmpty())
        assertTrue(!read.hasUnread)
        assertNull(MomentsInteractionsModel.markAllRead(read))
        // 水位已在新条目之前时只清未读，不回退也不重复推进。
        val stale = unread.copy(readThrough = 500)
        val cleared = MomentsInteractionsModel.markAllRead(stale)!!
        assertEquals(500L, cleared.readThrough)
        assertTrue(cleared.unreadIds.isEmpty())
    }

    @Test
    fun markReadAndClearLocalKeepCursorAndWatermark() {
        val state = MomentsInteractionsModel.merge(
            empty,
            MomentsInteractionsModel.parseSync(reply(key("k"), row("a", createdAt = 100), row("b", createdAt = 300)), account),
            account,
        )
        val one = MomentsInteractionsModel.markRead(state, "a")
        assertEquals(setOf("b"), one.unreadIds)
        assertTrue(MomentsInteractionsModel.markRead(one, "a") === one)
        val cleared = MomentsInteractionsModel.clearLocal(state)
        assertTrue(cleared.interactions.isEmpty())
        assertTrue(cleared.unreadIds.isEmpty())
        assertEquals("k", String(cleared.syncKey!!))
        assertEquals(state.readThrough, cleared.readThrough)
    }

    @Test
    fun ledgerRoundTripKeepsEveryField() {
        val state = MomentsInteractionsModel.merge(
            MomentsInteractionsModel.State(null, emptyList(), setOf("ghost"), 42, setOf("reset-1")),
            MomentsInteractionsModel.parseSync(
                reply(key("cursor"), row("a", kind = 2, category = "comment", content = "好", createdAt = 700)
                    .put("comment_id", -3).put("reply_comment_id", 5).put("reply_comment_id2", "77")),
                account,
            ),
            account,
        )
        val decoded = MomentsInteractionsModel.decode(MomentsInteractionsModel.encode(state))
        // syncKey 是 ByteArray，data class 的 equals 不比较内容，这里逐字段断言。
        assertEquals(state.interactions, decoded.interactions)
        assertEquals(state.unreadIds, decoded.unreadIds)
        assertEquals(state.readThrough, decoded.readThrough)
        assertEquals(state.appliedReadReset, decoded.appliedReadReset)
        assertEquals("cursor", String(decoded.syncKey!!))
        assertEquals(-3, decoded.interactions.single().commentID)
        assertEquals(5, decoded.interactions.single().replyCommentID)
        assertEquals("77", decoded.interactions.single().replyCommentID2)
    }

    @Test
    fun summariesFollowCategoryThenKind() {
        fun item(category: String, kind: Int) = MomentsInteractionsModel.Interaction(
            "i", "30", "u", "n", account, "我", kind, category, "", 0, null, null, null, null, null)
        assertEquals("赞了你的朋友圈", interactionSummary(item("like", 1)))
        assertEquals("评论了你的朋友圈", interactionSummary(item("comment", 2)))
        assertEquals("在朋友圈提到了你", interactionSummary(item("mention", 4)))
        assertEquals("赞了你的朋友圈", interactionSummary(item("", 1)))
        assertEquals("评论了你的朋友圈", interactionSummary(item("", 2)))
        assertEquals("与你互动", interactionSummary(item("", 9)))
    }
}
