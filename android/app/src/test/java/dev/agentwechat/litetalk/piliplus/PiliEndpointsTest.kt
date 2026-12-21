package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 端点与查询参数构造测试。 */
class PiliEndpointsTest {

    @Test
    fun buildURLSortsAndEncodesQuery() {
        assertEquals("https://a.b/c?a=%E4%B8%AD%20%E6%96%87&b=2", PiliEndpoints.buildURL("https://a.b/c", mapOf("b" to "2", "a" to "中 文")))
        assertEquals("https://a.b/c", PiliEndpoints.buildURL("https://a.b/c", emptyMap()))
        assertEquals("https://a.b/c?x=1&y=2", PiliEndpoints.buildURL("https://a.b/c?x=1", mapOf("y" to "2")))
    }

    @Test
    fun recommendQueryFollowsFreshIndex() {
        val first = PiliEndpoints.recommendQuery(0)
        assertEquals("3", first["fresh_type"])
        assertEquals("1", first["fresh_idx"])
        assertEquals("1", first["fresh_idx_1h"])
        assertEquals("V8", first["feed_version"])
        assertEquals("20", first["ps"])
        val later = PiliEndpoints.recommendQuery(3)
        assertEquals("4", later["fresh_type"])
        assertEquals("3", later["fresh_idx"])
    }

    @Test
    fun listQueriesClampPages() {
        assertEquals(mapOf("pn" to "1", "ps" to "20"), PiliEndpoints.popularQuery(0))
        assertEquals(mapOf("pn" to "7", "ps" to "20"), PiliEndpoints.popularQuery(7))
        assertEquals(mapOf("rid" to "1", "type" to "all"), PiliEndpoints.rankingQuery(PiliRankingPartition.Douga))
        val live = PiliEndpoints.liveQuery(-2)
        assertEquals("1", live["page"])
        assertEquals("24", live["page_size"])
        assertEquals("web", live["platform"])
        assertEquals("online", live["sort_type"])
        assertEquals(mapOf("term" to "x", "main_ver" to "v1"), PiliEndpoints.suggestQuery("x"))
    }

    @Test
    fun searchQueries() {
        val video = PiliEndpoints.searchVideoQuery("k", 2, "click", 0)
        assertEquals("video", video["search_type"])
        assertEquals("20", video["page_size"])
        assertEquals("click", video["order"])
        assertFalse(video.containsKey("duration"))
        assertEquals("60", PiliEndpoints.searchVideoQuery("k", 1, "totalrank", 60)["duration"])
        assertEquals("bili_user", PiliEndpoints.searchUserQuery("k", 1)["search_type"])
    }

    @Test
    fun playStreamQueriesChooseBvidOrAid() {
        val byBvid = PiliEndpoints.playStreamQuery("BV1", 99L, 7L, 64)
        assertEquals("BV1", byBvid["bvid"])
        assertFalse(byBvid.containsKey("aid"))
        assertEquals("64", byBvid["qn"])
        assertEquals("1", byBvid["fnval"])
        assertEquals("0", byBvid["fnver"])
        assertEquals("1", byBvid["fourk"])
        assertEquals("7", byBvid["cid"])
        val byAid = PiliEndpoints.playStreamQuery("", 99L, 7L, 32)
        assertEquals("99", byAid["aid"])
        assertFalse(byAid.containsKey("bvid"))
        val fallback = PiliEndpoints.playStreamFallbackQuery("BV1", 99L, 7L, 64)
        assertEquals("html5", fallback["platform"])
        assertEquals("1", fallback["high_quality"])
        assertEquals("BV1", fallback["bvid"])
    }

    @Test
    fun videoDetailQueryRequiresAnIdentifier() {
        assertEquals(mapOf("bvid" to "BV1"), PiliEndpoints.videoDetailQuery("BV1", 99L))
        assertEquals(mapOf("aid" to "99"), PiliEndpoints.videoDetailQuery("", 99L))
        try {
            PiliEndpoints.videoDetailQuery("", 0L)
            fail("expected InvalidUrl")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.InvalidUrl, e.kind)
        }
    }

    @Test
    fun fixedUrlBuilders() {
        assertEquals("https://api.bilibili.com/x/v1/dm/list.so?oid=123", PiliEndpoints.danmakuURL(123L))
        assertEquals(
            "https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=a%20b%2Fc",
            PiliEndpoints.qrPollURL("a b/c"),
        )
        assertEquals(mapOf("oid" to "1", "type" to "1", "pn" to "1", "ps" to "20", "sort" to "2"), PiliEndpoints.replyMainQuery(1L, 1, 0, 2))
        assertEquals(mapOf("oid" to "1", "type" to "1", "root" to "55", "pn" to "3", "ps" to "20"), PiliEndpoints.replySubQuery(1L, 1, 55L, 3))
        assertTrue(PiliEndpoints.QR_GENERATE.startsWith("https://passport.bilibili.com/x/passport-login/web/qrcode/generate"))
    }
}
