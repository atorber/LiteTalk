package dev.agentwechat.litetalk.moments

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 朋友圈互动收件箱模型的真机单测：模型只用 android.util.Base64 做同步键编解码，
 * 语义必须与 iOS 的互动合并/已读水位一致（最新在前、去重、封顶 300、只对他人且晚于水位的项产生未读）。
 */
@RunWith(AndroidJUnit4::class)
class MomentsInteractionsModelTest {
    private fun interaction(
        id: String,
        from: String = "wxid_friend",
        createdAt: Long = 100L,
        commentID: Int? = null,
        replyCommentID: Int? = null,
        commentID2: String? = null,
        replyCommentID2: String? = null,
        refContent: String? = null,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("post_id", "post-" + id)
        .put("from_username", from)
        .put("from_nickname", from + "_nick")
        .put("to_username", "wxid_me")
        .put("to_nickname", "Me")
        .put("kind", 1)
        .put("category", "comment")
        .put("content", "content-" + id)
        .put("created_at", createdAt)
        .apply {
            if (commentID != null) put("comment_id", commentID)
            if (replyCommentID != null) put("reply_comment_id", replyCommentID)
            if (commentID2 != null) put("comment_id2", commentID2)
            if (replyCommentID2 != null) put("reply_comment_id2", replyCommentID2)
            if (refContent != null) put("ref_content", refContent)
        }

    private fun syncReply(
        interactions: List<JSONObject>,
        nextKey: String = "",
        hasMore: Boolean = false,
        account: String = "wxid_me",
    ): JSONObject = JSONObject()
        .put("kind", "moments_sync")
        .put("account", account)
        .put(
            "momentsSync",
            JSONObject()
                .put("next_key", nextKey)
                .put("has_more", hasMore)
                .put("interactions", JSONArray(interactions))
                .put("moments", JSONObject().put("post-a", JSONObject().put("id", "post-a"))),
        )

    private fun key(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }
    private fun encodeKey(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.DEFAULT)

    @Test
    fun parseSyncReadsEveryOptionalKeyAndDecodesTheSyncKey() {
        val next = key(32)
        val reply = MomentsInteractionsModel.parseSync(
            syncReply(
                listOf(
                    interaction(
                        "a",
                        commentID = 7,
                        replyCommentID = 9,
                        commentID2 = "c2",
                        replyCommentID2 = "r2",
                        refContent = "ref",
                    ),
                ),
                nextKey = encodeKey(next),
                hasMore = true,
            ),
            "wxid_me",
        )
        assertTrue(reply.hasMore)
        assertArrayEquals(next, reply.nextKey)
        assertEquals("post-a", reply.moments?.getJSONObject("post-a")?.getString("id"))
        val item = reply.interactions.single()
        assertEquals("a", item.id)
        assertEquals("post-a", item.postID)
        assertEquals("wxid_friend", item.fromUsername)
        assertEquals("wxid_me", item.toUsername)
        assertEquals(1, item.kind)
        assertEquals("comment", item.category)
        assertEquals("content-a", item.content)
        assertEquals(100L, item.createdAt)
        assertEquals(7, item.commentID)
        assertEquals(9, item.replyCommentID)
        assertEquals("c2", item.commentID2)
        assertEquals("r2", item.replyCommentID2)
        assertEquals("ref", item.refContent)

        val sparse = MomentsInteractionsModel.parseSync(syncReply(listOf(interaction("b"))), "wxid_me")
        assertNull(sparse.nextKey)
        assertFalse(sparse.hasMore)
        val bare = sparse.interactions.single()
        assertNull(bare.commentID)
        assertNull(bare.replyCommentID)
        assertNull(bare.commentID2)
        assertNull(bare.replyCommentID2)
        assertNull(bare.refContent)

        val empty = MomentsInteractionsModel.parseSync(syncReply(emptyList()), "wxid_me")
        assertTrue(empty.interactions.isEmpty())
    }

    @Test
    fun parseSyncRejectsForeignOrMalformedReplies() {
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.parseSync(JSONObject().put("kind", "moments_feed").put("account", "wxid_me"), "wxid_me")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.parseSync(syncReply(emptyList(), account = "wxid_other"), "wxid_me")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.parseSync(JSONObject().put("kind", "moments_sync").put("account", "wxid_me"), "wxid_me")
        }
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.parseSync(
                syncReply(listOf(JSONObject().put("post_id", "post-x").put("created_at", 1L))),
                "wxid_me",
            )
        }

        val atLimit = MomentsInteractionsModel.parseSync(syncReply(emptyList(), nextKey = encodeKey(key(4096))), "wxid_me")
        assertEquals(4096, atLimit.nextKey?.size)
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.parseSync(syncReply(emptyList(), nextKey = encodeKey(key(4097))), "wxid_me")
        }
        assertNull(MomentsInteractionsModel.decodeSyncKey(""))
        assertThrows(IllegalArgumentException::class.java) {
            MomentsInteractionsModel.decodeSyncKey("!!!!")
        }
    }

    @Test
    fun encodeDecodeRoundTripsEveryFieldAndKeepsNullsExplicit() {
        val parsed = MomentsInteractionsModel.parseSync(
            syncReply(
                listOf(
                    interaction("a", createdAt = 100L, commentID = 1, refContent = "x"),
                    interaction("b", createdAt = 200L, replyCommentID2 = "r2"),
                ),
                nextKey = encodeKey(key(24)),
            ),
            "wxid_me",
        )
        val state = MomentsInteractionsModel.State(parsed.nextKey, parsed.interactions, setOf("b"), 150L, setOf("reset-1"))
        val blob = MomentsInteractionsModel.encode(state)
        val decoded = MomentsInteractionsModel.decode(blob)
        assertArrayEquals(state.syncKey, decoded.syncKey)
        assertEquals(state.interactions, decoded.interactions)
        assertEquals(state.unreadIds, decoded.unreadIds)
        assertEquals(state.readThrough, decoded.readThrough)
        assertEquals(state.appliedReadReset, decoded.appliedReadReset)
        assertTrue(decoded.hasUnread)

        val text = String(blob, Charsets.UTF_8)
        assertTrue(text, text.contains("\"reply_comment_id\":null"))
        assertTrue(text, text.contains("\"comment_id2\":null"))

        val bare = MomentsInteractionsModel.State(null, listOf(parsed.interactions.last()), emptySet(), 0L, emptySet())
        val bareDecoded = MomentsInteractionsModel.decode(MomentsInteractionsModel.encode(bare))
        assertNull(bareDecoded.syncKey)
        assertEquals(bare.interactions, bareDecoded.interactions)
        assertFalse(bareDecoded.hasUnread)

        val empty = MomentsInteractionsModel.decode(MomentsInteractionsModel.encode(MomentsInteractionsModel.State(null, emptyList(), emptySet(), 0L, emptySet())))
        assertTrue(empty.interactions.isEmpty())
        assertNull(empty.syncKey)
    }

    @Test
    fun mergeKeepsNewestFirstDeduplicatesAndCapsAtTheLimit() {
        val existing = MomentsInteractionsModel.parseSync(
            syncReply(listOf(interaction("old1", createdAt = 100L), interaction("old2", createdAt = 200L))),
            "wxid_me",
        ).interactions
        val state = MomentsInteractionsModel.State(null, existing, setOf("old1"), 150L, emptySet())
        val next = key(16)
        val reply = MomentsInteractionsModel.parseSync(
            syncReply(
                listOf(
                    interaction("old2", createdAt = 200L, commentID = 5),
                    interaction("new1", createdAt = 300L),
                    interaction("mine", from = "wxid_me", createdAt = 400L),
                    interaction("stale", createdAt = 100L),
                ),
                nextKey = encodeKey(next),
            ),
            "wxid_me",
        )
        val merged = MomentsInteractionsModel.merge(state, reply, "wxid_me")
        assertEquals(listOf("mine", "new1", "old2", "stale", "old1"), merged.interactions.map { it.id })
        // 已存在的 id 保留本地版本，不被回执里的重复项覆盖。
        assertNull(merged.interactions.first { it.id == "old2" }.commentID)
        assertArrayEquals(next, merged.syncKey)
        // 已有未读保持；他人且晚于水位的新项变未读；本人与不晚于水位的项不产生未读。
        assertEquals(setOf("old1", "old2", "new1"), merged.unreadIds)
        assertEquals(150L, merged.readThrough)

        val withoutKey = MomentsInteractionsModel.merge(state, MomentsInteractionsModel.SyncReply(null, false, emptyList(), null), "wxid_me")
        assertNull(withoutKey.syncKey)
        // merge 会按 createdAt 降序重排，所以这里只断言 id 顺序而不是原列表。
        assertEquals(listOf("old2", "old1"), withoutKey.interactions.map { it.id })
        // 单条已读（markRead）不会推进水位；old2 仍晚于 readThrough 且来自他人，所以下次合并会重新算作未读。
        assertEquals(setOf("old1", "old2"), withoutKey.unreadIds)

        val flood = MomentsInteractionsModel.parseSync(
            syncReply((1..305).map { interaction("f" + it, createdAt = it.toLong()) }),
            "wxid_me",
        )
        val capped = MomentsInteractionsModel.merge(state, flood, "wxid_me")
        assertEquals(MomentsInteractionsModel.MAX_INTERACTIONS, capped.interactions.size)
        assertEquals(305L, capped.interactions.first().createdAt)
        // 旧状态里的 old2/old1 与他人同日期的 f200/f100 并存，截断线因此从 6 提前到 8。
        assertEquals(8L, capped.interactions.last().createdAt)
    }

    @Test
    fun markAllReadAdvancesTheWatermarkOnlyWhenThereIsSomethingNewer() {
        val items = MomentsInteractionsModel.parseSync(
            syncReply(
                listOf(
                    interaction("a", createdAt = 300L),
                    interaction("b", createdAt = 200L),
                    interaction("mine", from = "wxid_me", createdAt = 500L),
                ),
            ),
            "wxid_me",
        ).interactions
        val syncKey = key(8)
        val state = MomentsInteractionsModel.State(syncKey, items, setOf("a", "b"), 250L, setOf("r"))
        val advanced = MomentsInteractionsModel.markAllRead(state)
        assertTrue(advanced != null)
        if (advanced == null) return
        assertEquals(300L, advanced.readThrough)
        assertTrue(advanced.unreadIds.isEmpty())
        assertEquals(items, advanced.interactions)
        assertSame(syncKey, advanced.syncKey)
        assertEquals(setOf("r"), advanced.appliedReadReset)
        assertFalse(advanced.hasUnread)

        assertNull(MomentsInteractionsModel.markAllRead(advanced))

        val stale = MomentsInteractionsModel.State(syncKey, items, setOf("b"), 400L, emptySet())
        val cleared = MomentsInteractionsModel.markAllRead(stale)
        assertTrue(cleared != null)
        if (cleared == null) return
        assertEquals(400L, cleared.readThrough)
        assertTrue(cleared.unreadIds.isEmpty())

        assertNull(MomentsInteractionsModel.markAllRead(MomentsInteractionsModel.State(syncKey, items, emptySet(), 0L, emptySet())))
    }

    @Test
    fun markReadAndClearLocalKeepEverythingElse() {
        val items = MomentsInteractionsModel.parseSync(
            syncReply(listOf(interaction("a", createdAt = 300L), interaction("b", createdAt = 200L))),
            "wxid_me",
        ).interactions
        val syncKey = key(8)
        val state = MomentsInteractionsModel.State(syncKey, items, setOf("a", "b"), 10L, setOf("r"))

        val one = MomentsInteractionsModel.markRead(state, "a")
        assertEquals(setOf("b"), one.unreadIds)
        assertSame(syncKey, one.syncKey)
        assertEquals(items, one.interactions)
        assertEquals(10L, one.readThrough)
        assertEquals(setOf("r"), one.appliedReadReset)

        assertSame(state, MomentsInteractionsModel.markRead(state, "missing"))

        val cleared = MomentsInteractionsModel.clearLocal(state)
        assertTrue(cleared.interactions.isEmpty())
        assertTrue(cleared.unreadIds.isEmpty())
        assertSame(syncKey, cleared.syncKey)
        assertEquals(10L, cleared.readThrough)
        assertEquals(setOf("r"), cleared.appliedReadReset)
    }
}
