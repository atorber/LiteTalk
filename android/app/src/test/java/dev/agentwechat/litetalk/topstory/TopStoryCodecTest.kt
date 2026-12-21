package dev.agentwechat.litetalk.topstory

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 稍后看 / 我的在看 本地持久化的编码解码。 */
class TopStoryCodecTest {
    private fun comment() = TopStoryComment(
        commentId = "c1",
        nickname = "小红",
        content = "写得好",
        avatarUrl = "https://img/a",
        replyTo = "小明",
        likeCount = 2,
        isLiked = true,
        isMine = true,
        createTime = 123L,
    )

    private fun finderFeed() = TopStoryFinderFeed(
        objectId = "obj",
        nonceId = "nonce",
        username = "user",
        nickname = "作者",
        description = "视频描述",
        coverUrl = "https://img/cover",
        mediaUrl = "https://video/media.mp4",
        likeCount = 5,
        commentCount = 2,
        decodeKey = "key",
        durationSecs = 65,
        favCount = 3,
        favByMe = true,
        likedByMe = false,
        avatarUrl = "https://img/avatar",
    )

    private fun fullItem() = TopStoryItem(
        docId = "d1",
        title = "标题",
        summary = "摘要",
        url = "https://mp.weixin.qq.com/s/abc",
        source = "公众号",
        sourceAvatar = "https://img/src",
        thumbUrls = listOf("https://img/1", "https://img/2"),
        publishTime = "2026-12-21",
        wowCount = 3,
        commentCount = 4,
        isWow = true,
        friendNames = listOf("小红", "小明"),
        friendAvatars = listOf("https://img/f1"),
        friendComment = "朋友说",
        tagLabel = "热",
        itemType = "video",
        objectBuffer = "buffer==",
        finderFeed = finderFeed(),
        comments = listOf(comment()),
    )

    @Test
    fun fullItemRoundTripsThroughItemsJson() {
        val item = fullItem()
        val decoded = TopStoryCodec.decodeItems(TopStoryCodec.encodeItems(listOf(item)))
        assertEquals(listOf(item), decoded)
    }

    @Test
    fun encodedItemUsesCamelCaseServerFieldNames() {
        val o = TopStoryCodec.encodeItem(fullItem())
        assertEquals("d1", o.getString("docId"))
        assertEquals("标题", o.getString("title"))
        assertEquals(3, o.getInt("wowCount"))
        assertEquals(true, o.getBoolean("isWow"))
        assertEquals(2, o.getJSONArray("thumbUrls").length())
        assertEquals("c1", o.getJSONArray("comments").getJSONObject(0).getString("commentId"))
        assertEquals("obj", o.getJSONObject("finderFeed").getString("objectId"))
        assertEquals(65, o.getJSONObject("finderFeed").getInt("durationSecs"))
        assertEquals(true, o.getJSONObject("finderFeed").getBoolean("favByMe"))
        assertEquals("小明", o.getJSONArray("comments").getJSONObject(0).getString("replyTo"))
    }

    @Test
    fun minimalItemOmitsNullAndEmptyOptionals() {
        val o = TopStoryCodec.encodeItem(TopStoryItem(docId = "d", title = "t"))
        assertFalse(o.has("sourceAvatar"))
        assertFalse(o.has("thumbUrls"))
        assertFalse(o.has("publishTime"))
        assertFalse(o.has("friendNames"))
        assertFalse(o.has("friendAvatars"))
        assertFalse(o.has("friendComment"))
        assertFalse(o.has("tagLabel"))
        assertFalse(o.has("objectBuffer"))
        assertFalse(o.has("finderFeed"))
        assertFalse(o.has("comments"))
        assertEquals("d", o.getString("docId"))
        assertEquals(0, o.getInt("wowCount"))
        assertEquals(false, o.getBoolean("isWow"))
        assertEquals("", o.getString("itemType"))
    }

    @Test
    fun optionalFieldsSurviveRoundTripWhenPresent() {
        val item = TopStoryItem(docId = "d", title = "t", sourceAvatar = "s", friendComment = "f", tagLabel = "tag", objectBuffer = "b")
        val decoded = TopStoryCodec.decodeItems(TopStoryCodec.encodeItems(listOf(item))).single()
        assertEquals("s", decoded.sourceAvatar)
        assertEquals("f", decoded.friendComment)
        assertEquals("tag", decoded.tagLabel)
        assertEquals("b", decoded.objectBuffer)
        assertEquals(item, decoded)
    }

    @Test
    fun commentAndFinderFeedCodecRoundTrip() {
        val c = TopStoryCodec.encodeComment(comment())
        assertEquals(false, TopStoryCodec.encodeComment(TopStoryComment("x", "n", "c")).has("avatarUrl"))
        assertEquals(TopStoryResponses.commentFrom(c), comment())
        val f = TopStoryCodec.encodeFinderFeed(finderFeed())
        assertEquals(TopStoryResponses.finderFeedFrom(f), finderFeed())
        val minimal = TopStoryCodec.encodeFinderFeed(
            TopStoryFinderFeed("o", "n", "u", "nick", "desc"),
        )
        assertFalse(minimal.has("coverUrl"))
        assertFalse(minimal.has("favCount"))
        assertFalse(minimal.has("favByMe"))
        assertFalse(minimal.has("likedByMe"))
        assertEquals(0, minimal.getInt("durationSecs"))
    }

    @Test
    fun decodeToleratesBlankInvalidAndNonObjectEntries() {
        assertTrue(TopStoryCodec.decodeItems(null).isEmpty())
        assertTrue(TopStoryCodec.decodeItems("").isEmpty())
        assertTrue(TopStoryCodec.decodeItems("   ").isEmpty())
        assertTrue(TopStoryCodec.decodeItems("not json").isEmpty())
        assertTrue(TopStoryCodec.decodeItems("{}").isEmpty())
        assertTrue(TopStoryCodec.decodeItems("[1,2,\"x\"]").isEmpty())
        assertEquals("[]", TopStoryCodec.encodeItems(emptyList()))
        val one = TopStoryCodec.decodeItems("[{\"docId\":\"a\",\"title\":\"t\"}]")
        assertEquals(1, one.size)
        assertEquals("a", one[0].docId)
        assertEquals("t", one[0].title)
        assertTrue(one[0].comments.isEmpty())
    }

    @Test
    fun encodeWritesWholeList() {
        val json = TopStoryCodec.encodeItems(listOf(fullItem(), TopStoryItem(docId = "d2", title = "二")))
        val array = org.json.JSONArray(json)
        assertEquals(2, array.length())
        assertEquals("d2", array.getJSONObject(1).getString("docId"))
        assertEquals(1, TopStoryCodec.decodeItems(json).size - 1)
        // 缺少字段的 item 也能解析（JSONObject 直接来自服务端时同一套 itemFrom）
        assertEquals(TopStoryResponses.itemFrom(JSONObject()).docId, "")
    }
}
