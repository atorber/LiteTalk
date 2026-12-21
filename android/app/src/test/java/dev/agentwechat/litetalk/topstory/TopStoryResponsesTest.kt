package dev.agentwechat.litetalk.topstory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** topstory_action 回执解析（mobileFeature.topStory 的 camelCase 字段）。 */
class TopStoryResponsesTest {
    private fun envelope(topStory: JSONObject): JSONObject =
        JSONObject()
            .put("kind", "mobileFeature")
            .put("mobileFeature", JSONObject().put("topStory", topStory))

    private fun commentJson(): JSONObject = JSONObject()
        .put("commentId", "c-1")
        .put("nickname", "小明")
        .put("content", "写得不错")
        .put("avatarUrl", "https://img/avatar")
        .put("replyTo", "小红")
        .put("likeCount", 4)
        .put("isLiked", true)
        .put("isMine", false)
        .put("createTime", 1_700_000_000_000L)

    private fun itemJson(): JSONObject = JSONObject()
        .put("docId", "doc-1")
        .put("title", "标题")
        .put("summary", "摘要")
        .put("url", "https://example.com/a")
        .put("source", "公众号")
        .put("sourceAvatar", "https://img/source")
        .put("thumbUrls", JSONArray().put("https://img/t1").put("https://img/t2"))
        .put("publishTime", "12:00")
        .put("wowCount", 3)
        .put("commentCount", 1)
        .put("isWow", true)
        .put("friendNames", JSONArray().put("小红").put("小刚"))
        .put("friendAvatars", JSONArray().put("https://img/f1"))
        .put("friendComment", "朋友说")
        .put("tagLabel", "热点")
        .put("itemType", "article")
        .put("objectBuffer", "ob-1")
        .put("comments", JSONArray().put(commentJson()))
        .put(
            "finderFeed",
            JSONObject()
                .put("objectId", "obj-1")
                .put("nonceId", "nonce-1")
                .put("username", "user-1")
                .put("nickname", "视频号作者")
                .put("description", "视频说明")
                .put("coverUrl", "https://img/cover")
                .put("mediaUrl", "https://video/1.mp4")
                .put("likeCount", 9)
                .put("commentCount", 2)
                .put("decodeKey", "key")
                .put("durationSecs", 65)
                .put("favCount", 7)
                .put("favByMe", true)
                .put("likedByMe", false)
                .put("avatarUrl", "https://img/author")
        )

    @Test
    fun parsesFullTopStoryReply() {
        val topStory = JSONObject()
            .put("items", JSONArray().put(itemJson()))
            .put("nextOffset", 20)
            .put("lastBufferBase64", "buf")
            .put("hasMore", true)
            .put("message", "ok")
            .put("comments", JSONArray().put(commentJson()))
            .put("blockUsernames", JSONArray().put("u1").put("u2"))
            .put("blockVersion", 5L)
        val outcome = TopStoryResponses.topStoryReply(envelope(topStory))
        assertTrue(outcome is TopStoryOutcome.Success)
        val reply = (outcome as TopStoryOutcome.Success).value
        assertEquals(20, reply.nextOffset)
        assertEquals("buf", reply.lastBufferBase64)
        assertTrue(reply.hasMore)
        assertEquals("ok", reply.message)
        assertEquals(listOf("u1", "u2"), reply.blockUsernames)
        assertEquals(5L, reply.blockVersion)
        assertEquals(1, reply.comments.size)
        assertEquals(1, reply.items.size)

        val item = reply.items[0]
        assertEquals("doc-1", item.docId)
        assertEquals("标题", item.title)
        assertEquals("摘要", item.summary)
        assertEquals("https://example.com/a", item.url)
        assertEquals("公众号", item.source)
        assertEquals("https://img/source", item.sourceAvatar)
        assertEquals(listOf("https://img/t1", "https://img/t2"), item.thumbUrls)
        assertEquals("12:00", item.publishTime)
        assertEquals(3, item.wowCount)
        assertEquals(1, item.commentCount)
        assertTrue(item.isWow)
        assertEquals(listOf("小红", "小刚"), item.friendNames)
        assertEquals(listOf("https://img/f1"), item.friendAvatars)
        assertEquals("朋友说", item.friendComment)
        assertEquals("热点", item.tagLabel)
        assertEquals("article", item.itemType)
        assertEquals("ob-1", item.objectBuffer)
        assertEquals("c-1", item.comments[0].commentId)
        // finderFeed 非空 → isVideo（与 iOS isVideoCard 一致）
        assertTrue(item.isVideo)

        val feed = item.finderFeed!!
        assertEquals("obj-1", feed.objectId)
        assertEquals("nonce-1", feed.nonceId)
        assertEquals("user-1", feed.username)
        assertEquals("视频号作者", feed.nickname)
        assertEquals("视频说明", feed.description)
        assertEquals("https://img/cover", feed.coverUrl)
        assertEquals("https://video/1.mp4", feed.mediaUrl)
        assertEquals(9, feed.likeCount)
        assertEquals(2, feed.commentCount)
        assertEquals("key", feed.decodeKey)
        assertEquals(65, feed.durationSecs)
        assertEquals(7, feed.favCount)
        assertEquals(true, feed.favByMe)
        assertEquals(false, feed.likedByMe)
        assertEquals("https://img/author", feed.avatarUrl)
        assertEquals("obj-1nonce-1", feed.id)
        assertTrue(item.isVideo)
        assertEquals("https://img/cover", item.coverUrl)

        val comment = reply.comments[0]
        assertEquals("c-1", comment.commentId)
        assertEquals("小明", comment.nickname)
        assertEquals("写得不错", comment.content)
        assertEquals("https://img/avatar", comment.avatarUrl)
        assertEquals("小红", comment.replyTo)
        assertEquals(4, comment.likeCount)
        assertTrue(comment.isLiked)
        assertFalse(comment.isMine)
        assertEquals(1_700_000_000_000L, comment.createTime)
    }

    @Test
    fun missingOptionalFieldsUseDefaults() {
        val item = TopStoryResponses.itemFrom(JSONObject().put("docId", "d").put("title", "t"))
        assertEquals("d", item.docId)
        assertEquals("t", item.title)
        assertEquals("", item.summary)
        assertEquals("", item.itemType)
        assertNull(item.sourceAvatar)
        assertNull(item.finderFeed)
        assertNull(item.objectBuffer)
        assertTrue(item.thumbUrls.isEmpty())
        assertTrue(item.comments.isEmpty())
        assertFalse(item.isWow)
        assertEquals(0, item.wowCount)
        assertNull(item.coverUrl)
    }

    @Test
    fun jsonNullOptionalFieldsBecomeNullNotTheStringNull() {
        val item = TopStoryResponses.itemFrom(
            JSONObject()
                .put("docId", "d")
                .put("title", "t")
                .put("sourceAvatar", JSONObject.NULL)
                .put("publishTime", JSONObject.NULL)
                .put("tagLabel", JSONObject.NULL)
                .put("objectBuffer", JSONObject.NULL)
                .put("thumbUrls", JSONArray().put(JSONObject.NULL).put("https://img/a")),
        )
        assertNull(item.sourceAvatar)
        assertNull(item.publishTime)
        assertNull(item.tagLabel)
        assertNull(item.objectBuffer)
        assertEquals(listOf("https://img/a"), item.thumbUrls)
    }

    @Test
    fun emptyReplyDefaults() {
        val outcome = TopStoryResponses.topStoryReply(envelope(JSONObject()))
        val reply = (outcome as TopStoryOutcome.Success).value
        assertTrue(reply.items.isEmpty())
        assertTrue(reply.comments.isEmpty())
        assertTrue(reply.blockUsernames.isEmpty())
        assertEquals(0, reply.nextOffset)
        assertFalse(reply.hasMore)
        assertNull(reply.lastBufferBase64)
        assertNull(reply.message)
        assertEquals(0L, reply.blockVersion)
    }

    @Test
    fun errorKindBecomesFailureWithItsText() {
        val outcome = TopStoryResponses.topStoryReply(JSONObject().put("kind", "error").put("error", "微信未连接"))
        assertTrue(outcome is TopStoryOutcome.Failure)
        val failure = (outcome as TopStoryOutcome.Failure).failure
        assertEquals("微信未连接", failure.code)
        assertEquals("微信未连接", failure.display)
    }

    @Test
    fun errorKindWithoutTextFallsBackToMalformedCode() {
        assertEquals(TopStoryErrorCodes.MALFORMED, TopStoryResponses.errorText(JSONObject().put("kind", "error")))
    }

    @Test
    fun unexpectedKindFails() {
        val outcome = TopStoryResponses.topStoryReply(JSONObject().put("kind", "somethingElse"))
        val failure = (outcome as TopStoryOutcome.Failure).failure
        assertEquals(TopStoryErrorCodes.UNEXPECTED_KIND, failure.code)
        assertNull(failure.message)
        assertEquals(TopStoryErrorCodes.UNEXPECTED_KIND, failure.display)
    }

    @Test
    fun missingEnvelopePayloadsFailAsMalformed() {
        val noPayload = TopStoryResponses.topStoryReply(JSONObject().put("kind", "mobileFeature"))
        assertEquals(TopStoryErrorCodes.MALFORMED, (noPayload as TopStoryOutcome.Failure).failure.code)

        val noTopStory = TopStoryResponses.topStoryReply(JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject()))
        assertEquals(TopStoryErrorCodes.MALFORMED, (noTopStory as TopStoryOutcome.Failure).failure.code)

        val nonObjectTopStory = TopStoryResponses.topStoryReply(
            JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("topStory", "x")),
        )
        assertEquals(TopStoryErrorCodes.MALFORMED, (nonObjectTopStory as TopStoryOutcome.Failure).failure.code)
    }

    @Test
    fun payloadReturnsTheMobileFeatureObject() {
        val payload = JSONObject().put("topStory", JSONObject())
        val reply = JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)
        val outcome = TopStoryResponses.payload(reply)
        val success = outcome as TopStoryOutcome.Success
        assertTrue(success.value.has("topStory"))
    }

    @Test
    fun itemIdAndDocKeyFallbacks() {
        val item = TopStoryItem(docId = "", title = "T", url = "https://e/x")
        assertEquals("https://e/x-T", item.id)
        assertEquals("https://e/x", item.docKey)
        assertEquals("doc", TopStoryItem(docId = "doc", url = "https://e/x").docKey)
    }

    @Test
    fun commentIdFallbackIsStable() {
        val c = TopStoryComment(commentId = "", nickname = "n", content = "c", createTime = 5L)
        assertEquals("5-n-c", c.id)
        assertEquals("cid", c.copy(commentId = "cid").id)
    }
}
