package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索分类（直播 / 番剧 / 专栏 / 综合）解析测试。 */
class PiliSearchParsersTest {

    @Test
    fun parseSearchLiveReadsRoomFields() {
        val list = PiliParsers.parseSearchLiveList(
            JSONObject(
                """{"result":[{"roomid":12,"uid":3,"title":"<em>直播</em>标题","uname":"主播","uface":"//face","cover":"//cover","cate_name":"游戏","online":987},{"roomid":0}]}""",
            ),
        )
        assertEquals(1, list.size)
        assertEquals(12L, list[0].roomid)
        assertEquals(3L, list[0].uid)
        assertEquals("直播标题", list[0].title)
        assertEquals("主播", list[0].uname)
        assertEquals("https://face", list[0].face)
        assertEquals("https://cover", list[0].coverURL)
        assertEquals("游戏", list[0].areaName)
        assertEquals(987L, list[0].online)
    }

    @Test
    fun parseSearchBangumiReadsSeasonFields() {
        val list = PiliParsers.parseSearchBangumiList(
            JSONObject(
                """{"result":[{"season_id":101,"title":"<em class=\"keyword\">番剧</em>标题","cover":"//c","season_type_name":"正片","index_show":"更新至第3话","media_score":{"score":9.5}},{"season_id":0}]}""",
            ),
        )
        assertEquals(1, list.size)
        assertEquals(101L, list[0].seasonId)
        assertEquals("番剧标题", list[0].title)
        assertEquals("https://c", list[0].coverURL)
        assertEquals("正片", list[0].badge)
        assertEquals("更新至第3话", list[0].newEpDesc)
        assertEquals("9.5", list[0].score)
    }

    @Test
    fun parseSearchArticleReadsMetaFields() {
        val list = PiliParsers.parseSearchArticleList(
            JSONObject(
                """{"result":[{"id":5001,"title":"<b>专栏</b>标题","desc":"摘要<em>文字</em>","image_urls":["//img/a.png"],"author":"作者","view":123,"like":45},{"id":"text"}]}""",
            ),
        )
        assertEquals(1, list.size)
        assertEquals(5001L, list[0].cvId)
        assertEquals("专栏标题", list[0].title)
        assertEquals("摘要文字", list[0].summary)
        assertEquals("https://img/a.png", list[0].coverURL)
        assertEquals("作者", list[0].authorName)
        assertEquals(123L, list[0].viewCount)
        assertEquals(45L, list[0].likeCount)
    }

    @Test
    fun parseSearchUserIsIncludedInAllBlocks() {
        val all = PiliParsers.parseSearchAll(
            JSONObject(
                """{"result":[
                  {"result_type":"bili_user","data":[{"mid":9,"uname":"UP"}]},
                  {"result_type":"media_bangumi","data":[{"season_id":2,"title":"番"}]}
                ]}""",
            ),
        )
        assertEquals(1, all.users.size)
        assertEquals(9L, all.users[0].mid)
        assertEquals(1, all.bangumi.size)
        assertEquals(2L, all.bangumi[0].seasonId)
    }

    @Test
    fun parseSearchAllDispatchesAllBlockTypes() {
        val all = PiliParsers.parseSearchAll(
            JSONObject(
                """{"result":[
                  {"result_type":"video","data":[{"aid":1,"bvid":"BV1","title":"视频"}]},
                  {"result_type":"bili_user","data":[{"mid":2,"uname":"用户"}]},
                  {"result_type":"media_bangumi","data":[{"season_id":3,"title":"番剧"}]},
                  {"result_type":"live_room","data":[{"roomid":4,"title":"直播间"}]},
                  {"result_type":"operation_card","data":[{"id":999}]}
                ]}""",
            ),
        )
        assertEquals(1, all.videos.size)
        assertEquals("BV1", all.videos[0].bvid)
        assertEquals(1, all.users.size)
        assertEquals(1, all.bangumi.size)
        assertEquals(1, all.liveRooms.size)
        assertEquals(4L, all.liveRooms[0].roomid)
    }

    @Test
    fun emptySearchAllAndListsDegradeToEmpty() {
        assertTrue(PiliParsers.parseSearchAll(JSONObject("{}")).videos.isEmpty())
        assertTrue(PiliParsers.parseSearchLiveList(JSONObject("{}")).isEmpty())
        assertTrue(PiliParsers.parseSearchBangumiList(JSONObject("{}")).isEmpty())
        assertTrue(PiliParsers.parseSearchArticleList(JSONObject("{}")).isEmpty())
    }
}