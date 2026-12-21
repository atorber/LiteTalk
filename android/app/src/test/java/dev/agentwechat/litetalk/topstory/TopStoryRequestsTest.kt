package dev.agentwechat.litetalk.topstory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** topstory_action 的 mobile_feature 信封与 params 字段（serde deny_unknown_fields）。 */
class TopStoryRequestsTest {
    private val item = TopStoryItem(
        docId = "doc-1",
        title = "标题",
        url = "https://example.com/a",
        objectBuffer = "buf-object",
    )

    @Test
    fun listEnvelopeHasFeatureAndNoHostKeys() {
        val request = TopStoryRequests.list(TopStoryFeedTab.Friends, 0)
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("topstory_action", request.getString("feature"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        val params = request.getJSONObject("params")
        assertEquals("friends", params.getString("op"))
        assertEquals(0, params.getInt("offset"))
        assertFalse(params.has("last_buffer_base64"))
    }

    @Test
    fun listUsesEachTabOpAndCarriesCursor() {
        for (tab in TopStoryFeedTab.entries) {
            val params = TopStoryRequests.list(tab, 20, "cursor-1").getJSONObject("params")
            assertEquals(tab.op, params.getString("op"))
            assertEquals(20, params.getInt("offset"))
            assertEquals("cursor-1", params.getString("last_buffer_base64"))
        }
        assertEquals("friends", TopStoryFeedTab.Friends.op)
        assertEquals("recommend", TopStoryFeedTab.Recommend.op)
        assertEquals("biz_recommend", TopStoryFeedTab.BizRecommend.op)
        assertEquals("video", TopStoryFeedTab.Video.op)
    }

    @Test
    fun listClampsNegativeOffsetAndDropsBlankCursor() {
        val params = TopStoryRequests.list("friends", -7, "   ").getJSONObject("params")
        assertEquals(0, params.getInt("offset"))
        assertFalse(params.has("last_buffer_base64"))
    }

    @Test
    fun wowCarriesFourIosFieldsAndOptionalObjectBuffer() {
        val params = TopStoryRequests.wow(item).getJSONObject("params")
        assertEquals("wow", params.getString("op"))
        assertEquals("doc-1", params.getString("doc_id"))
        assertEquals("https://example.com/a", params.getString("doc_url"))
        assertEquals("标题", params.getString("title"))
        assertEquals("buf-object", params.getString("object_buffer"))

        val bare = TopStoryRequests.wow(TopStoryItem(docId = "d", url = "u", title = "t"))
            .getJSONObject("params")
        assertFalse(bare.has("object_buffer"))
    }

    @Test
    fun wowFallsBackToUrlWhenDocIdIsEmpty() {
        val params = TopStoryRequests.wow(item.copy(docId = "")).getJSONObject("params")
        assertEquals("https://example.com/a", params.getString("doc_id"))
    }

    @Test
    fun dislikeSendsOnlyDocId() {
        val params = TopStoryRequests.dislike(item).getJSONObject("params")
        assertEquals(setOf("op", "doc_id"), params.keys().asSequence().toSet())
        assertEquals("dislike", params.getString("op"))
        assertEquals("doc-1", params.getString("doc_id"))
    }

    @Test
    fun commentCarriesSceneAndOptionalReplyTargets() {
        val params = TopStoryRequests.comment(
            docId = "doc-1",
            docUrl = "https://example.com/a",
            title = "标题",
            content = "说得好",
        ).getJSONObject("params")
        assertEquals("comment", params.getString("op"))
        assertEquals("doc-1", params.getString("doc_id"))
        assertEquals("https://example.com/a", params.getString("doc_url"))
        assertEquals("标题", params.getString("title"))
        assertEquals("说得好", params.getString("content"))
        assertEquals(21, params.getInt("scene"))
        assertFalse(params.has("reply_id"))
        assertFalse(params.has("sub_reply_id"))

        val replyParams = TopStoryRequests.comment(
            docId = "doc-1",
            docUrl = "https://example.com/a",
            title = "标题",
            content = "回复",
            replyId = "c-9",
            subReplyId = "s-1",
        ).getJSONObject("params")
        assertEquals("c-9", replyParams.getString("reply_id"))
        assertEquals("s-1", replyParams.getString("sub_reply_id"))
    }

    @Test
    fun commentListAndSetCommentShapes() {
        val list = TopStoryRequests.commentList("doc-1", "https://example.com/a").getJSONObject("params")
        assertEquals(setOf("op", "doc_id", "doc_url"), list.keys().asSequence().toSet())
        assertEquals("comment_list", list.getString("op"))

        val like = TopStoryRequests.setComment("doc-1", "c-1", TopStoryRequests.COMMENT_OP_LIKE)
            .getJSONObject("params")
        assertEquals(setOf("op", "doc_id", "comment_id", "op_type"), like.keys().asSequence().toSet())
        assertEquals("set_comment", like.getString("op"))
        assertEquals(1, like.getInt("op_type"))
        assertEquals(2, TopStoryRequests.COMMENT_OP_UNLIKE)
        assertEquals(3, TopStoryRequests.COMMENT_OP_DELETE)
    }

    @Test
    fun blockListUsesWireTypeAndPagingCursor() {
        val hide = TopStoryRequests.getColikeBlockList(TopStoryBlockKind.Hide).getJSONObject("params")
        assertEquals("get_colike_block_list", hide.getString("op"))
        assertEquals(1, hide.getInt("block_type"))
        assertEquals(0, hide.getInt("offset"))
        assertEquals(0L, hide.getLong("version"))

        val block = TopStoryRequests.getColikeBlockList(TopStoryBlockKind.Block, 7L).getJSONObject("params")
        assertEquals(3, block.getInt("block_type"))
        assertEquals(7L, block.getLong("version"))
    }

    @Test
    fun setBlockMapsAddRemoveActionsForBothKinds() {
        assertEquals(1, TopStoryRequests.setColikeBlock(TopStoryBlockKind.Hide, true, "u1").getJSONObject("params").getInt("action"))
        assertEquals(2, TopStoryRequests.setColikeBlock(TopStoryBlockKind.Hide, false, "u1").getJSONObject("params").getInt("action"))
        assertEquals(3, TopStoryRequests.setColikeBlock(TopStoryBlockKind.Block, true, "u1").getJSONObject("params").getInt("action"))
        assertEquals(4, TopStoryRequests.setColikeBlock(TopStoryBlockKind.Block, false, "u1").getJSONObject("params").getInt("action"))

        val params = TopStoryRequests.setColikeBlock(TopStoryBlockKind.Hide, true, "u1").getJSONObject("params")
        assertEquals("set_colike_block", params.getString("op"))
        val names = params.getJSONArray("usernames")
        assertEquals(1, names.length())
        assertEquals("u1", names.getString(0))
    }

    @Test
    fun nextOffsetFollowsRustCursorOnlyWhileHasMore() {
        assertEquals(20, TopStoryRequests.nextOffsetFor(TopStoryReply(nextOffset = 20, hasMore = true), 0))
        assertEquals(10, TopStoryRequests.nextOffsetFor(TopStoryReply(nextOffset = 20, hasMore = false), 10))
        assertEquals(0, TopStoryRequests.nextOffsetFor(TopStoryReply(nextOffset = -4, hasMore = true), 0))
    }

    @Test
    fun allProducedParamsStayInsideRustAllowedKeys() {
        val requests = listOf(
            TopStoryRequests.list(TopStoryFeedTab.Video, 0, "b"),
            TopStoryRequests.wow(item),
            TopStoryRequests.dislike(item),
            TopStoryRequests.comment("d", "u", "t", "c", "r", "s"),
            TopStoryRequests.commentList("d", "u"),
            TopStoryRequests.setComment("d", "c", 1),
            TopStoryRequests.getColikeBlockList(TopStoryBlockKind.Block, 3),
            TopStoryRequests.setColikeBlock(TopStoryBlockKind.Block, true, "u"),
        )
        for (request in requests) {
            val params = request.getJSONObject("params")
            for (key in params.keys()) assertTrue("unexpected param key: " + key, key in TopStoryRequests.ALLOWED_PARAMS)
            assertEquals(setOf("action", "feature", "params"), request.keys().asSequence().toSet())
        }
        assertTrue(TopStoryRequests.ALLOWED_PARAMS.containsAll(listOf("op", "doc_id", "usernames", "block_type", "version", "op_type", "scene")))
    }

    @Test
    fun setColikeBlockArrayIsJsonArrayNotString() {
        val value = TopStoryRequests.setColikeBlock(1, "u1").getJSONObject("params").get("usernames")
        assertTrue(value is JSONArray)
        assertEquals("u1", (value as JSONArray).getString(0))
    }
}
