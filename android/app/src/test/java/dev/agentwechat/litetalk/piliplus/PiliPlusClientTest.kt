package dev.agentwechat.litetalk.piliplus

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/** 客户端编排层测试：假传输 + 假凭据存储，覆盖登录、首页、搜索、详情、播放与评论流程。 */
class PiliPlusClientTest {

    private class FakeStore(var creds: PiliCredentials = PiliCredentials()) : PiliCredentialStore {
        var saveCount = 0
        override fun load(): PiliCredentials = creds
        override fun save(credentials: PiliCredentials) {
            creds = credentials
            saveCount++
        }
        override fun clear() {
            creds = PiliCredentials()
        }
    }

    private class FakeTransport(private val handler: (PiliHttpRequest) -> PiliHttpResponse) : PiliTransport {
        val requests = mutableListOf<PiliHttpRequest>()
        override suspend fun execute(request: PiliHttpRequest): PiliHttpResponse {
            requests.add(request)
            return handler(request)
        }

        fun urlsContaining(part: String): List<String> = requests.map { it.url }.filter { it.contains(part) }
    }

    private fun ok(body: String, headers: Map<String, List<String>> = emptyMap()) =
        PiliHttpResponse(200, body.toByteArray(Charsets.UTF_8), headers)

    private val navBody =
        """{"code":0,"data":{"isLogin":true,"mid":11,"uname":"号","face":"//f","level_info":{"current_level":6},"vipStatus":1,"money":3.5,"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""

    /** 常用路由：finger/spi、nav，其余交给 [extra]。 */
    private fun router(extra: (PiliHttpRequest) -> PiliHttpResponse? = { null }): (PiliHttpRequest) -> PiliHttpResponse = { request ->
        when {
            request.url.contains("finger/spi") -> ok("{\"code\":0,\"data\":{\"b_3\":\"B3\",\"b_4\":\"B4\"}}")
            request.url.contains("web-interface/nav") -> ok(navBody)
            else -> extra(request) ?: ok("{\"code\":0,\"data\":{}}")
        }
    }

    private fun client(
        store: PiliCredentialStore = FakeStore(),
        handler: (PiliHttpRequest) -> PiliHttpResponse = router(),
    ): Pair<PiliPlusClient, FakeTransport> {
        val transport = FakeTransport(handler)
        return PiliPlusClient(transport, store, timeMillis = { 1_700_000_000_000L }, dayOfMonth = { 15 }) to transport
    }

    private val loggedIn = PiliCredentials(sessdata = "s", biliJct = "j", dedeUserID = "1", buvid3 = "B3", buvid4 = "B4")

    // ---------- buvid ----------

    @Test
    fun ensureBuvidFetchesFingerOnceAndPersists() = runBlocking {
        val store = FakeStore()
        val (api, transport) = client(store)
        api.ensureBuvidIfNeeded()
        api.ensureBuvidIfNeeded()
        assertEquals(1, transport.urlsContaining("finger/spi").size)
        assertEquals("B3", api.credentials.buvid3)
        assertEquals("B4", api.credentials.buvid4)
        assertEquals(1, store.saveCount)
    }

    @Test
    fun ensureBuvidSkipsWhenAlreadyPresent() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn))
        api.ensureBuvidIfNeeded()
        assertTrue(transport.requests.isEmpty())
    }

    // ---------- Cookie 导入与账号 ----------

    @Test
    fun importCookieStringValidatesAndLoadsAccount() = runBlocking {
        val store = FakeStore()
        val (api, transport) = client(store)
        val session = api.importCookieString("SESSDATA=s; bili_jct=j; DedeUserID=1; other=x")
        assertEquals(11L, session.mid)
        assertEquals("号", session.uname)
        assertEquals(6, session.level)
        assertEquals(3.5, session.coinCount, 0.0001)
        assertEquals("https://f", session.face)
        assertTrue(api.credentials.isLoggedIn)
        // 两次落盘：导入 Cookie 一次，nav 请求前 ensureBuvid 拉到 buvid 一次
        assertEquals(2, store.saveCount)
        assertEquals("B3", api.credentials.buvid3)
        val navRequest = transport.requests.last { it.url.contains("web-interface/nav") }
        assertTrue(navRequest.headers.getValue("Cookie").contains("SESSDATA=s"))
        assertEquals(PiliHttpConstants.referer, navRequest.headers["Referer"])
    }

    @Test
    fun importCookieStringRejectsIncompleteCookie() = runBlocking {
        val (api, transport) = client()
        try {
            api.importCookieString("SESSDATA=s; DedeUserID=1")
            fail("expected Server(-1)")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.Server, e.kind)
            assertEquals(-1, e.code)
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun fetchAccountInfoRequiresLogin() = runBlocking {
        val (api, _) = client(FakeStore(PiliCredentials(buvid3 = "B3")))
        try {
            api.fetchAccountInfo()
            fail("expected LoginRequired")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.LoginRequired, e.kind)
        }
    }

    @Test
    fun fetchAccountInfoMapsExpiredAndServerErrors() = runBlocking {
        val expired = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("web-interface/nav") -> ok("{\"code\":0,\"data\":{\"isLogin\":false}}")
                else -> ok("{\"code\":0}")
            }
        }.first
        try {
            expired.fetchAccountInfo()
            fail("expected LoginExpired")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.LoginExpired, e.kind)
        }

        val rejected = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("web-interface/nav") -> ok("{\"code\":-101,\"message\":\"账号未登录\"}")
                else -> ok("{\"code\":0}")
            }
        }.first
        try {
            rejected.fetchAccountInfo()
            fail("expected Server(-101)")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.Server, e.kind)
            assertEquals(-101, e.code)
            assertEquals("账号未登录", e.serverMessage)
        }
    }

    // ---------- 扫码登录 ----------

    @Test
    fun generateWebQRCodeReadsSession() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            if (request.url.contains("qrcode/generate")) {
                ok("{\"code\":0,\"data\":{\"url\":\"https://qr\",\"qrcode_key\":\"key\"}}")
            } else {
                ok("{\"code\":0,\"data\":{}}")
            }
        }
        val session = api.generateWebQRCode()
        assertEquals("https://qr", session.url)
        assertEquals("key", session.qrcodeKey)
        assertFalse(transport.requests.first().headers.getValue("Cookie").contains("SESSDATA"))
    }

    @Test
    fun pollWebQRCodeMapsWaitingStates() = runBlocking {
        fun pollState(code: Int) = client(FakeStore(loggedIn)) { request ->
            if (request.url.contains("qrcode/poll")) {
                ok("{\"code\":0,\"data\":{\"code\":$code}}")
            } else {
                ok("{\"code\":0}")
            }
        }.first
        assertEquals(PiliQrPollState.WaitingScan, pollState(86101).pollWebQRCode("k"))
        assertEquals(PiliQrPollState.ScannedNeedConfirm, pollState(86090).pollWebQRCode("k"))
        assertEquals(PiliQrPollState.Expired, pollState(86038).pollWebQRCode("k"))
        try {
            pollState(-3).pollWebQRCode("k")
            fail("expected Server")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.Server, e.kind)
            assertEquals(-3, e.code)
        }
    }

    @Test
    fun pollWebQRCodeSuccessMergesHeaderCookiesAndRedirect() = runBlocking {
        val store = FakeStore(PiliCredentials(buvid3 = "B3"))
        val (api, transport) = client(store) { request ->
            when {
                request.url.contains("qrcode/poll") -> ok(
                    "{\"code\":0,\"data\":{\"code\":0,\"url\":\"https://passport.bilibili.com/x/passport-login/web/crossDomain?SESSDATA=fromUrl&bili_jct=fromUrl&DedeUserID=42&gourl=x\"}}",
                    mapOf(
                        "Set-Cookie" to listOf(
                            "SESSDATA=fromHeader; Path=/; Domain=.bilibili.com; HttpOnly",
                            "bili_jct=fromHeader; Path=/",
                        ),
                    ),
                )
                request.url.contains("web-interface/nav") -> ok(navBody)
                else -> ok("{\"code\":0}")
            }
        }
        val state = api.pollWebQRCode("k")
        assertTrue(state is PiliQrPollState.Succeeded)
        assertEquals(11L, (state as PiliQrPollState.Succeeded).session.mid)
        // 响应头优先，回跳参数只补空字段
        assertEquals("fromHeader", api.credentials.sessdata)
        assertEquals("fromHeader", api.credentials.biliJct)
        assertEquals("42", api.credentials.dedeUserID)
        assertEquals("B3", api.credentials.buvid3)
        assertTrue(store.saveCount >= 1)
        assertTrue(transport.urlsContaining("qrcode_key=k").isNotEmpty())
    }

    @Test
    fun pollWebQRCodeSuccessWithoutCookiesFails() = runBlocking {
        val (api, _) = client(FakeStore(PiliCredentials(buvid3 = "B3"))) { request ->
            if (request.url.contains("qrcode/poll")) ok("{\"code\":0,\"data\":{\"code\":0}}") else ok("{\"code\":0}")
        }
        try {
            api.pollWebQRCode("k")
            fail("expected DecodeFailed")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.DecodeFailed, e.kind)
        }
    }

    // ---------- 首页 ----------

    @Test
    fun fetchRecommendFeedSignsRequestAndReturnsItems() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            if (request.url.contains("top/feed/rcmd")) {
                ok("{\"code\":0,\"data\":{\"item\":[{\"bvid\":\"BV1\",\"id\":1,\"title\":\"推荐\"}]}}")
            } else {
                ok("{\"code\":0,\"data\":{}}")
            }
        }
        val items = api.fetchRecommendFeed(1)
        assertEquals(1, items.size)
        assertEquals("推荐", items[0].title)
        val rcmd = transport.urlsContaining("top/feed/rcmd").single()
        assertTrue(rcmd.contains("w_rid="))
        assertTrue(rcmd.contains("wts=1700000000"))
        assertTrue(rcmd.contains("fresh_type=3"))
        assertTrue(transport.urlsContaining("popular").isEmpty())
    }

    @Test
    fun fetchRecommendFeedFallsBackToPopular() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("top/feed/rcmd") -> ok("{\"code\":0,\"data\":{\"item\":[]}}")
                request.url.contains("popular") -> ok("{\"code\":0,\"data\":{\"list\":[{\"bvid\":\"BV2\",\"aid\":2}]}}")
                else -> ok("{\"code\":0,\"data\":{}}")
            }
        }
        val items = api.fetchRecommendFeed(3)
        assertEquals(1, items.size)
        assertEquals("BV2", items[0].bvid)
        assertTrue(transport.urlsContaining("popular").single().contains("pn=3"))
    }

    @Test
    fun fetchRankingAndLiveUseTheirQueries() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("ranking/v2") -> ok("{\"code\":0,\"data\":{\"list\":[{\"bvid\":\"BV3\",\"aid\":3}]}}")
                request.url.contains("getListByArea") -> ok(
                    "{\"code\":0,\"data\":{\"list\":[{\"roomid\":9,\"title\":\"房间\",\"online\":5}]}}",
                )
                else -> ok("{\"code\":0,\"data\":{}}")
            }
        }
        assertEquals(1, api.fetchRanking(PiliRankingPartition.Game).size)
        assertTrue(transport.urlsContaining("ranking/v2").single().contains("rid=4"))
        val rooms = api.fetchLiveFeed(2)
        assertEquals(1, rooms.size)
        assertEquals(9L, rooms[0].roomid)
        assertTrue(transport.urlsContaining("getListByArea").single().contains("page=2"))
    }

    // ---------- 搜索 ----------

    @Test
    fun hotSearchOmitsAuthCookieAndSuggestTrimsTerm() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("hotword") -> ok("{\"code\":0,\"list\":[{\"keyword\":\"甲\"}]}")
                request.url.contains("suggest") -> ok("{\"code\":0,\"result\":{\"tag\":[{\"value\":\"建议\"}]}}")
                else -> ok("{\"code\":0}")
            }
        }
        assertEquals("甲", api.fetchHotSearch().single().keyword)
        assertFalse(transport.urlsContaining("hotword").isEmpty())
        assertFalse(transport.requests.first { it.url.contains("hotword") }.headers.getValue("Cookie").contains("SESSDATA"))
        assertEquals(listOf("建议"), api.fetchSearchSuggest("  建议  "))
        assertTrue(api.fetchSearchSuggest("   ").isEmpty())
    }

    @Test
    fun searchVideosAndUsersSendSignedSearchType() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("search_type=video") -> ok(
                    "{\"code\":0,\"data\":{\"result\":[{\"aid\":1,\"bvid\":\"BV1\",\"title\":\"<em>标</em>题\",\"duration\":\"1:00\"}]}}",
                )
                request.url.contains("search_type=bili_user") -> ok(
                    "{\"code\":0,\"data\":{\"result\":[{\"mid\":7,\"uname\":\"UP\"}]}}",
                )
                else -> ok("{\"code\":0,\"data\":{}}")
            }
        }
        val videos = api.searchVideos("关键词", 1)
        assertEquals("标题", videos.single().title)
        assertEquals(60, videos.single().durationSeconds)
        val videoUrl = transport.urlsContaining("search_type=video").single()
        assertTrue(videoUrl.contains("w_rid="))
        assertTrue(videoUrl.contains("keyword=%E5%85%B3%E9%94%AE%E8%AF%8D"))
        assertEquals("UP", api.searchUsers("x", 1).single().uname)
        assertTrue(transport.urlsContaining("search_type=bili_user").single().contains("w_rid="))
    }

    // ---------- 详情、播放、弹幕、评论 ----------

    @Test
    fun fetchVideoDetailReadsViewCardAndRelated() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            if (request.url.contains("view/detail")) {
                ok(
                    "{\"code\":0,\"data\":{\"View\":{\"bvid\":\"BV1\",\"aid\":1,\"title\":\"详情\"},\"Card\":{\"follower\":9},\"Tags\":[{\"tag_name\":\"标签\"}],\"Related\":[{\"bvid\":\"BV2\",\"aid\":2}]}}",
                )
            } else {
                ok("{\"code\":0,\"data\":{}}")
            }
        }
        val detail = api.fetchVideoDetail("BV1", 0L)
        assertEquals("详情", detail.video.title)
        assertEquals(9L, detail.followerCount)
        assertEquals(listOf("标签"), detail.tags)
        assertEquals(1, detail.related.size)
        assertTrue(transport.urlsContaining("view/detail").single().contains("bvid=BV1"))
    }

    @Test
    fun fetchVideoPlayStreamFallsBackToHtml5Endpoint() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("wbi/playurl") -> ok("{\"code\":-404,\"message\":\"no\"}")
                request.url.contains("x/player/playurl") -> ok(
                    "{\"code\":0,\"data\":{\"quality\":64,\"durl\":[{\"url\":\"http://upos/a.m4s\"}]}}",
                )
                else -> ok("{\"code\":0,\"data\":{}}")
            }
        }
        val stream = api.fetchVideoPlayStream("BV1", 1L, 55L, 64)
        assertEquals("https://upos/a.m4s", stream.url)
        assertEquals(64, stream.quality)
        val fallbackUrl = transport.urlsContaining("x/player/playurl").single()
        assertTrue(fallbackUrl.contains("platform=html5"))
        assertTrue(fallbackUrl.contains("high_quality=1"))
        assertFalse(fallbackUrl.contains("w_rid="))
        assertTrue(fallbackUrl.contains("cid=55"))
    }

    @Test
    fun fetchVideoPlayStreamThrowsWhenNoDurl() = runBlocking {
        val (api, _) = client(FakeStore(loggedIn)) { ok("{\"code\":0,\"data\":{\"durl\":[]}}") }
        try {
            api.fetchVideoPlayStream("BV1", 1L, 55L, 64)
            fail("expected NoPlayableStream")
        } catch (e: PiliApiException) {
            assertEquals(PiliErrorKind.NoPlayableStream, e.kind)
        }
    }

    @Test
    fun fetchDanmakuDecompressesAndDegradesSilently() = runBlocking {
        val xml = "<i><d p=\"1,1,25,16777215,1,0,h,1\">弹幕</d></i>"
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        deflater.setInput(xml.toByteArray(Charsets.UTF_8))
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buffer)
            out.write(buffer, 0, n)
        }
        deflater.end()
        val compressed = out.toByteArray()

        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            if (request.url.contains("dm/list.so")) {
                PiliHttpResponse(200, compressed, emptyMap())
            } else {
                ok("{\"code\":0}")
            }
        }
        assertEquals("弹幕", api.fetchDanmaku(55L).single().text)
        assertTrue(transport.urlsContaining("dm/list.so").single().contains("oid=55"))
        assertTrue(api.fetchDanmaku(0L).isEmpty())

        val failing = client(FakeStore(loggedIn)) { throw PiliApiException(PiliErrorKind.Network) }.first
        assertTrue(failing.fetchDanmaku(55L).isEmpty())
    }

    @Test
    fun fetchRepliesOrderedAndSubReplies() = runBlocking {
        val (api, transport) = client(FakeStore(loggedIn)) { request ->
            when {
                request.url.contains("x/v2/reply/reply") -> ok(
                    "{\"code\":0,\"data\":{\"replies\":[{\"rpid\":5,\"oid\":1,\"content\":{\"message\":\"楼中楼\"}}]}}",
                )
                request.url.contains("x/v2/reply") -> ok(
                    "{\"code\":0,\"data\":{\"replies\":[{\"rpid\":2,\"oid\":1}],\"upper\":{\"top\":{\"rpid\":1,\"oid\":1}}}}",
                )
                else -> ok("{\"code\":0,\"data\":{}}")
            }
        }
        val roots = api.fetchRepliesOrdered(1L)
        assertEquals(listOf(1L, 2L), roots.map { it.rpid })
        assertEquals("楼中楼", api.fetchSubReplies(1L, 1L).single().message)
        val subUrl = transport.urlsContaining("x/v2/reply/reply").single()
        assertTrue(subUrl.contains("root=1"))
        assertTrue(subUrl.contains("type=1"))
    }

    @Test
    fun reloadCredentialsPicksUpStoreChanges() {
        val store = FakeStore()
        val (api, _) = client(store)
        assertFalse(api.credentials.isLoggedIn)
        store.creds = loggedIn
        api.reloadCredentials()
        assertTrue(api.credentials.isLoggedIn)
        assertEquals("s", api.credentials.sessdata)
        assertNull(null)
    }
}
