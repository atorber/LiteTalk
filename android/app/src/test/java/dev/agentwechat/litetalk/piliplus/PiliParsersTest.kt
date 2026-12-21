package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 接口 JSON 解析测试：夹具按 iOS 解析代码的字段名构造。 */
class PiliParsersTest {

    @Test
    fun rootCodeAcceptsNumberAndString() {
        assertEquals(0, PiliParsers.rootCode(JSONObject("{\"code\":0}")))
        assertEquals(-352, PiliParsers.rootCode(JSONObject("{\"code\":-352}")))
        assertEquals(-101, PiliParsers.rootCode(JSONObject("{\"code\":\"-101\"}")))
        assertEquals(-1, PiliParsers.rootCode(JSONObject("{}")))
    }

    @Test
    fun payloadPrefersDataThenResult() {
        assertEquals("1", PiliParsers.payload(JSONObject("{\"data\":{\"a\":\"1\"}}")).optString("a"))
        assertEquals("2", PiliParsers.payload(JSONObject("{\"result\":{\"a\":\"2\"}}")).optString("a"))
        assertEquals(0, PiliParsers.payload(JSONObject("{}")).length())
    }

    private val recommendJson = JSONObject(
        """{"item":[{"bvid":"BV1xx","id":123,"cid":456,"title":"推荐标题","pic":"//i0.hdslb.com/cover.jpg","duration":300,"pubdate":1700000000,"owner":{"mid":7,"name":"UP甲","face":"http://i0.hdslb.com/face.jpg"},"stat":{"view":12345,"danmaku":67,"like":89},"rcmd_reason":{"content":"因为你关注了甲"}},{"title":"缺 bvid 与 aid"}]}""",
    )

    @Test
    fun parseRecommendListKeepsCompleteEntriesOnly() {
        val list = PiliParsers.parseRecommendList(recommendJson)
        assertEquals(1, list.size)
        val item = list[0]
        assertEquals(123L, item.aid)
        assertEquals("BV1xx", item.bvid)
        assertEquals(456L, item.cid)
        assertEquals("推荐标题", item.title)
        assertEquals("https://i0.hdslb.com/cover.jpg", item.coverURL)
        assertEquals(300, item.durationSeconds)
        assertEquals("UP甲", item.authorName)
        assertEquals(7L, item.authorMid)
        assertEquals("https://i0.hdslb.com/face.jpg", item.authorFace)
        assertEquals(12345L, item.viewCount)
        assertEquals(67L, item.danmakuCount)
        assertEquals(89L, item.likeCount)
        assertEquals("因为你关注了甲", item.rcmdReason)
        assertEquals(1700000000L, item.pubDate)
        assertEquals("BV1xx", item.id)
    }

    private val archiveJson = JSONObject(
        """{"bvid":"BV1yy","aid":321,"title":"标题","desc":"简介","pic":"https://i0.hdslb.com/c.jpg","duration":3601,"pubdate":1700000001,"tname":"科技","owner":{"mid":8,"name":"UP乙","face":"https://i0.hdslb.com/f.jpg"},"stat":{"view":100000000,"danmaku":5,"like":6,"coin":7,"favorite":8,"share":9},"pages":[{"cid":11,"page":1,"part":"P1","duration":1800},{"cid":22,"page":2,"part":"P2","duration":1801}]}""",
    )

    @Test
    fun parseArchiveVideoReadsPagesAndFallsBackToFirstCid() {
        val item = PiliParsers.parseArchiveVideo(archiveJson)!!
        assertEquals(2, item.pages.size)
        assertEquals(11L, item.pages[0].cid)
        assertEquals(2, item.pages[1].page)
        assertEquals("P2", item.pages[1].part)
        assertEquals(11L, item.cid)
        assertEquals(7L, item.coinCount)
        assertEquals(8L, item.favCount)
        assertEquals(9L, item.shareCount)
        assertEquals("科技", item.tname)
        assertEquals("简介", item.desc)
    }

    @Test
    fun parseArchiveVideoSkipsEntriesWithoutIdentifiers() {
        assertNull(PiliParsers.parseArchiveVideo(JSONObject("{\"title\":\"x\"}")))
    }

    @Test
    fun parseHotSearchAndSuggest() {
        val hot = PiliParsers.parseHotSearch(
            JSONObject("{\"list\":[{\"keyword\":\"甲\",\"show_name\":\"显示甲\",\"icon\":\"//i0.hdslb.com/i.png\"},{\"keyword\":\"乙\"},{\"show_name\":\"无关键词\"}]}"),
        )
        assertEquals(2, hot.size)
        assertEquals("甲", hot[0].keyword)
        assertEquals("显示甲", hot[0].showName)
        assertEquals("https://i0.hdslb.com/i.png", hot[0].iconURL)
        assertEquals("乙", hot[1].showName)
        assertEquals("", hot[1].iconURL)
        assertTrue(PiliParsers.parseHotSearch(JSONObject("{}")).isEmpty())

        val suggest = PiliParsers.parseSuggest(JSONObject("{\"result\":{\"tag\":[{\"value\":\"a\"},{\"value\":\"b\"},{\"name\":\"c\"}]}}"))
        assertEquals(listOf("a", "b"), suggest)
        assertTrue(PiliParsers.parseSuggest(JSONObject("{}")).isEmpty())
    }

    @Test
    fun parseSearchVideoReadsStringDurationsAndSanitisesTitles() {
        val list = PiliParsers.parseSearchVideoList(
            JSONObject(
                """{"result":[{"aid":1,"bvid":"BV1","title":"<em>高亮</em> 标题","description":"描述","pic":"//p","author":"UP","mid":5,"upic":"//u","duration":"1:02","play":12000,"video_review":34,"like":56,"favorites":78,"pubdate":1700000002,"typename":"生活"},{"bvid":"","aid":0}]}""",
            ),
        )
        assertEquals(1, list.size)
        val item = list[0]
        assertEquals("高亮 标题", item.title)
        assertEquals(62, item.durationSeconds)
        assertEquals(12000L, item.viewCount)
        assertEquals(34L, item.danmakuCount)
        assertEquals(78L, item.favCount)
        assertEquals("生活", item.tname)
        assertEquals("UP", item.authorName)
        assertEquals("https://p", item.coverURL)
    }

    @Test
    fun parseSearchUserMapsLiveFlagToFollowed() {
        val list = PiliParsers.parseSearchUserList(
            JSONObject("{\"result\":[{\"mid\":9,\"uname\":\"UP\",\"usign\":\"签名\",\"upic\":\"//a\",\"fans\":100,\"videos\":20,\"is_live\":999},{\"mid\":0}]}"),
        )
        assertEquals(1, list.size)
        assertEquals(9L, list[0].mid)
        assertEquals("签名", list[0].sign)
        assertEquals(100L, list[0].fans)
        assertEquals(20L, list[0].videos)
        assertTrue(list[0].isFollowed)
        assertEquals("https://a", list[0].avatar)
    }

    @Test
    fun parseLiveListUsesCoverFallbacks() {
        val list = PiliParsers.parseLiveList(
            JSONObject(
                """{"list":[{"roomid":123,"uid":4,"title":"<b>直播</b>间","uname":"主播","face":"//f","cover":"//c","area_name":"分区","parent_area_name":"父分区","online":9876},{"roomid":5,"title":"","user_cover":"//uc"}]}""",
            ),
        )
        assertEquals(2, list.size)
        assertEquals("直播间", list[0].title)
        assertEquals("https://c", list[0].coverURL)
        assertEquals("分区", list[0].areaName)
        assertEquals("父分区", list[0].parentAreaName)
        assertEquals(9876L, list[0].online)
        assertEquals("https://uc", list[1].coverURL)
    }

    @Test
    fun parseVideoDetailReadsCardTagsAndRelated() {
        val root = JSONObject(
            """{"View":{"bvid":"BV1","aid":1,"title":"t","argue_info":{"argue_msg":"争议提示"}},"Card":{"follower":4321,"following":true},"Tags":[{"tag_name":"甲"},{"tag_name":""}],"Related":[{"bvid":"BV2","aid":2}]}""",
        )
        val detail = PiliParsers.parseVideoDetail(root)!!
        assertEquals("BV1", detail.video.bvid)
        assertEquals(4321L, detail.followerCount)
        assertTrue(detail.following)
        assertEquals(listOf("甲"), detail.tags)
        assertEquals(1, detail.related.size)
        assertEquals("争议提示", detail.argueMsg)
        assertNull(PiliParsers.parseVideoDetail(JSONObject("{}")))
    }

    @Test
    fun parsePlayStreamReadsDurlAndQualities() {
        val data = JSONObject(
            """{"quality":64,"accept_quality":[64,32],"accept_description":["高清 720P","清晰 480P"],"durl":[{"url":"http://upos/a.m4s"}]}""",
        )
        val stream = PiliParsers.parsePlayStream(data, 80)!!
        assertEquals("https://upos/a.m4s", stream.url)
        assertEquals(64, stream.quality)
        assertEquals("高清 720P", stream.qualityLabel)
        assertEquals(2, stream.availableQualities.size)
        assertEquals(32, stream.availableQualities[1].qn)
        assertEquals("https://www.bilibili.com/", stream.headers["Referer"])
        assertEquals(PiliHttpConstants.browserUserAgent, stream.headers["User-Agent"])
    }

    @Test
    fun parsePlayStreamFallsBackToBackupUrlAndFallbackLabels() {
        val data = JSONObject("{\"durl\":[{\"backup_url\":[\"//upos/b.m4s\"]}]}")
        val stream = PiliParsers.parsePlayStream(data, 32)!!
        assertEquals("https://upos/b.m4s", stream.url)
        assertEquals(32, stream.quality)
        assertEquals("480P", stream.qualityLabel)
        assertEquals(1, stream.availableQualities.size)
        assertNull(PiliParsers.parsePlayStream(JSONObject("{\"durl\":[]}"), 64))
        assertNull(PiliParsers.parsePlayStream(JSONObject("{}"), 64))
    }

    @Test
    fun qualityFallbackLabelsMatchIos() {
        assertEquals("4K", PiliParsers.qualityFallbackLabel(120))
        assertEquals("1080P60", PiliParsers.qualityFallbackLabel(116))
        assertEquals("1080P+", PiliParsers.qualityFallbackLabel(112))
        assertEquals("1080P", PiliParsers.qualityFallbackLabel(80))
        assertEquals("720P", PiliParsers.qualityFallbackLabel(64))
        assertEquals("480P", PiliParsers.qualityFallbackLabel(32))
        assertEquals("360P", PiliParsers.qualityFallbackLabel(16))
        assertEquals("8P", PiliParsers.qualityFallbackLabel(8))
    }

    private val replyJson = JSONObject(
        """{"rpid":1001,"oid":42,"like":12,"action":1,"ctime":1700000000,"rcount":3,"member":{"mid":"77","uname":"甲","avatar":"//av","level_info":{"current_level":5},"fans_detail":{"medal_name":"牌","level":9}},"content":{"message":"评论内容","pictures":[{"img_src":"//pic","img_width":640,"img_height":480}],"jump_url":{"https://mall.bilibili.com/x":{"title":"商品"}},"emote":{"k":{"url":"//e"}}},"reply_control":{"location":"IP属地：上海"},"up_action":{"like":true},"replies":[{"rpid":1002,"oid":42,"member":{"mid":1,"uname":"乙"},"content":{"message":"回复"}}]}""",
    )

    @Test
    fun parseReplyReadsNestedFields() {
        val reply = PiliParsers.parseReply(replyJson)!!
        assertEquals(1001L, reply.rpid)
        assertEquals(42L, reply.oid)
        assertEquals("甲", reply.uname)
        assertEquals(77L, reply.mid)
        assertEquals("https://av", reply.avatar)
        assertEquals("评论内容", reply.message)
        assertEquals(12L, reply.likeCount)
        assertTrue(reply.liked)
        assertEquals("IP属地：上海", reply.location)
        assertEquals(3, reply.subReplyCount)
        assertEquals(1, reply.subReplies.size)
        assertEquals("回复", reply.subReplies[0].message)
        assertEquals(1, reply.pictures.size)
        assertEquals("https://pic", reply.pictures[0].imgSrc)
        assertEquals(640, reply.pictures[0].imgWidth)
        assertTrue(reply.isGoods)
        assertTrue(reply.upLiked)
        assertEquals(5, reply.memberLevel)
        assertEquals("牌", reply.medalName)
        assertEquals(9, reply.medalLevel)
        assertEquals("https://e", reply.emoteMap["k"])
    }

    @Test
    fun parseReplyUsesChildCountWhenRcountMissing() {
        val json = JSONObject("{\"rpid\":1,\"oid\":2,\"replies\":[{\"rpid\":3,\"oid\":2}]}")
        assertEquals(1, PiliParsers.parseReply(json)!!.subReplyCount)
        assertNull(PiliParsers.parseReply(JSONObject("{\"rpid\":0,\"oid\":2}")))
        assertNull(PiliParsers.parseReply(JSONObject("{\"oid\":2}")))
    }

    @Test
    fun parseRepliesOrderedPrependsPinnedOnFirstPageOnly() {
        val payload = JSONObject(
            "{\"replies\":[{\"rpid\":2,\"oid\":1}],\"upper\":{\"top\":{\"rpid\":1,\"oid\":1}}}",
        )
        val first = PiliParsers.parseRepliesOrdered(payload, 1)
        assertEquals(listOf(1L, 2L), first.map { it.rpid })
        val second = PiliParsers.parseRepliesOrdered(payload, 2)
        assertEquals(listOf(2L), second.map { it.rpid })
        val duplicate = JSONObject(
            "{\"replies\":[{\"rpid\":1,\"oid\":1}],\"upper\":{\"top\":{\"rpid\":1,\"oid\":1}}}",
        )
        assertEquals(listOf(1L), PiliParsers.parseRepliesOrdered(duplicate, 1).map { it.rpid })
        assertTrue(PiliParsers.parseReplies(JSONObject("{}")).isEmpty())
    }

    @Test
    fun parseAccountInfoRequiresLoginFlag() {
        val data = JSONObject(
            "{\"isLogin\":true,\"mid\":11,\"uname\":\"号\",\"face\":\"//f\",\"level_info\":{\"current_level\":6},\"vipStatus\":1,\"money\":12.5}",
        )
        val account = PiliParsers.parseAccountInfo(data)!!
        assertEquals(11L, account.mid)
        assertEquals("号", account.uname)
        assertEquals(6, account.level)
        assertEquals(1, account.vipStatus)
        assertEquals(12.5, account.coinCount, 0.0001)
        assertEquals("https://f", account.face)
        assertTrue(account.isLogin)
        assertNull(PiliParsers.parseAccountInfo(JSONObject("{\"isLogin\":false,\"mid\":11}")))
    }

    @Test
    fun parseQrSessionNeedsUrlAndKey() {
        val session = PiliParsers.parseQrSession(JSONObject("{\"url\":\"https://qr\",\"qrcode_key\":\"k\"}"))!!
        assertEquals("https://qr", session.url)
        assertEquals("k", session.qrcodeKey)
        assertNull(PiliParsers.parseQrSession(JSONObject("{\"url\":\"\",\"qrcode_key\":\"k\"}")))
    }

    @Test
    fun parseVideoListReadsNamedArray() {
        val data = JSONObject("{\"list\":[{\"bvid\":\"BV1\",\"aid\":1}]}")
        assertEquals(1, PiliParsers.parseVideoList(data, "list").size)
        assertTrue(PiliParsers.parseVideoList(data, "other").isEmpty())
    }

    @Test
    fun danmakuModeFallsBackToScroll() {
        assertEquals(PiliDanmakuMode.Scroll, PiliDanmakuMode.fromRaw(1))
        assertEquals(PiliDanmakuMode.Bottom, PiliDanmakuMode.fromRaw(4))
        assertEquals(PiliDanmakuMode.Top, PiliDanmakuMode.fromRaw(5))
        assertEquals(PiliDanmakuMode.Advanced, PiliDanmakuMode.fromRaw(7))
        assertEquals(PiliDanmakuMode.Scroll, PiliDanmakuMode.fromRaw(9))
        assertFalse(PiliDanmakuMode.Scroll.rawValue != 1)
    }
}
