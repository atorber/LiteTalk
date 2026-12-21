package dev.agentwechat.litetalk.miniprogram

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 请求构造器宿主单测：逐个断言 action 与键集合（Rust `deny_unknown_fields` 不允许多写键），
 * 并确认没有任何构造器自带 `generation` / `account`（由宿主注入）。
 */
class MiniProgramRequestsTest {
    private fun keysOf(json: JSONObject): Set<String> {
        val out = LinkedHashSet<String>()
        for (key in json.keys()) out.add(key)
        return out
    }

    private fun sampleContext(): MiniProgramLaunchContext = MiniProgramLaunchContext(
        appId = "wx1234567890abcdef",
        username = "gh_demo@app",
        pagePath = "pages/index/index",
        query = mapOf("id" to "1"),
        scene = MiniProgramScene.DISCOVERY_SEARCH,
        version = 7,
        versionType = 1,
        title = "示例",
        sourceDisplayName = "示例",
        description = "简介",
        iconUrl = "https://cdn.example.com/icon.png",
        webUrl = "https://example.com/web",
        accountUsername = "wxid_self",
    )

    private fun allRequests(): List<JSONObject> = listOf(
        MiniProgramRequests.usageList(),
        MiniProgramRequests.usageList(historyCount = 5, cacheDir = "/data/cache"),
        MiniProgramRequests.search("demo"),
        MiniProgramRequests.search("demo", offset = 20, searchId = "sid", sessionId = "sess"),
        MiniProgramRequests.launch(sampleContext(), "launch-1"),
        MiniProgramRequests.launchProgress("launch-1"),
        MiniProgramRequests.asset("sess", "/__boot__.html"),
        MiniProgramRequests.bridge("sess", "getSystemInfo"),
        MiniProgramRequests.bridge("sess", "getSystemInfo", JSONObject().put("a", 1)),
        MiniProgramRequests.updateUsageRecord("gh_demo@app", 0, MiniProgramUsageRecordType.STAR, false),
        MiniProgramRequests.clearCache(appId = "wx1"),
        MiniProgramRequests.attrLookup(appId = "wx1"),
        MiniProgramRequests.attrBatch(listOf(MiniProgramAttrBatchItem(appId = "wx1"))),
        MiniProgramRequests.sendCard(
            operation = "op-1",
            recipient = "wxid_peer",
            confirmedRecipient = "wxid_peer",
            clientId = 42,
            createdAt = 1700000000,
            card = MiniProgramCard(
                sessionId = "sess",
                appId = "wx1",
                username = "gh_demo@app",
                version = 3,
                title = "示例",
                description = "简介",
                path = "pages/index/index",
                thumbUrl = "https://cdn.example.com/thumb.png",
            ),
        ),
    )

    @Test
    fun noRequestCarriesGenerationOrAccount() {
        for (request in allRequests()) {
            val action = request.optString("action")
            assertFalse("$action 不应自带 generation", request.has("generation"))
            assertFalse("$action 不应自带 account", request.has("account"))
        }
    }

    @Test
    fun usageListShape() {
        val request = MiniProgramRequests.usageList()
        assertEquals(MiniProgramAction.USAGE_LIST, request.getString("action"))
        assertEquals(setOf("action", "history_count"), keysOf(request))
        assertEquals(MiniProgramRequests.DEFAULT_HISTORY_COUNT, request.getInt("history_count"))
    }

    @Test
    fun usageListClampsHistoryCountAndWritesCacheDir() {
        assertEquals(1, MiniProgramRequests.usageList(historyCount = 0).getInt("history_count"))
        assertEquals(1, MiniProgramRequests.usageList(historyCount = -5).getInt("history_count"))
        assertEquals(50, MiniProgramRequests.usageList(historyCount = 999).getInt("history_count"))
        val withCache = MiniProgramRequests.usageList(cacheDir = "/data/cache")
        assertEquals("/data/cache", withCache.getString("cache_dir"))
        assertFalse(MiniProgramRequests.usageList(cacheDir = "").has("cache_dir"))
        assertFalse(MiniProgramRequests.usageList(cacheDir = null).has("cache_dir"))
    }

    @Test
    fun searchShape() {
        val request = MiniProgramRequests.search("  demo  ")
        assertEquals(MiniProgramAction.SEARCH, request.getString("action"))
        assertEquals("demo", request.getString("query"))
        assertEquals(0, request.getInt("offset"))
        assertEquals("", request.getString("search_id"))
        assertEquals("", request.getString("session_id"))
        assertEquals(setOf("action", "query", "offset", "search_id", "session_id"), keysOf(request))
    }

    @Test
    fun searchPagingKeepsSearchIdAndSessionId() {
        val request = MiniProgramRequests.search("demo", offset = 20, searchId = "sid", sessionId = "sess")
        assertEquals(20, request.getInt("offset"))
        assertEquals("sid", request.getString("search_id"))
        assertEquals("sess", request.getString("session_id"))
        assertEquals(0, MiniProgramRequests.search("demo", offset = -3).getInt("offset"))
    }

    @Test
    fun searchRejectsBlankQuery() {
        for (blank in listOf("", "   ")) {
            try {
                MiniProgramRequests.search(blank)
                fail("空白 query 应被拒绝：$blank")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("query"))
            }
        }
    }

    @Test
    fun launchShape() {
        val request = MiniProgramRequests.launch(sampleContext(), "launch-1")
        assertEquals(MiniProgramAction.LAUNCH, request.getString("action"))
        assertEquals("launch-1", request.getString("launch_id"))
        assertEquals(setOf("action", "launch", "launch_id"), keysOf(request))
        val launch = request.getJSONObject("launch")
        assertEquals("wx1234567890abcdef", launch.getString("appId"))
        assertEquals("gh_demo@app", launch.getString("username"))
        assertEquals("pages/index/index", launch.getString("pagePath"))
        assertEquals("1", launch.getJSONObject("query").getString("id"))
        assertEquals(MiniProgramScene.DISCOVERY_SEARCH, launch.getInt("scene"))
        assertEquals(7, launch.getInt("version"))
        assertEquals(1, launch.getInt("versionType"))
        assertEquals("示例", launch.getString("title"))
        assertEquals("wxid_self", launch.getString("accountUsername"))
        assertEquals("https://example.com/web", launch.getString("webUrl"))
        assertFalse(launch.getBoolean("isBuiltInDemo"))
        // 未设置的 Option 字段不写键。
        assertFalse(launch.has("shareTicket"))
        assertFalse(launch.has("coverUrl"))
        assertFalse(launch.has("referrerInfo"))
        assertFalse(launch.has("chatPeerId"))
        assertFalse(launch.has("accountDisplayName"))
        assertFalse(launch.has("localWxapkgBase64"))
        assertFalse(launch.has("shortLink"))
    }

    @Test
    fun launchOmitsEmptyOptionalFields() {
        val minimal = MiniProgramLaunchContext(appId = "wx1")
        val launch = MiniProgramRequests.launch(minimal, "id").getJSONObject("launch")
        assertEquals(
            setOf("appId", "query", "scene", "versionType", "isBuiltInDemo"),
            keysOf(launch),
        )
        assertEquals(0, launch.getJSONObject("query").length())
        assertEquals(MiniProgramScene.DISCOVERY_RECENT, launch.getInt("scene"))
        assertFalse(launch.has("version"))
    }

    @Test
    fun launchRejectsBadLaunchId() {
        for (bad in listOf("", "x".repeat(MiniProgramRequests.MAX_LAUNCH_ID_LENGTH + 1))) {
            try {
                MiniProgramRequests.launch(sampleContext(), bad)
                fail("launch_id 应被拒绝：${bad.length}")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("launch_id"))
            }
        }
        val ok = MiniProgramRequests.launch(sampleContext(), "x".repeat(MiniProgramRequests.MAX_LAUNCH_ID_LENGTH))
        assertEquals(MiniProgramRequests.MAX_LAUNCH_ID_LENGTH, ok.getString("launch_id").length)
    }

    @Test
    fun launchProgressShape() {
        val request = MiniProgramRequests.launchProgress("launch-1")
        assertEquals(MiniProgramAction.LAUNCH_PROGRESS, request.getString("action"))
        assertEquals("launch-1", request.getString("launch_id"))
        assertEquals(setOf("action", "launch_id"), keysOf(request))
    }

    @Test
    fun assetShape() {
        val request = MiniProgramRequests.asset("sess", MiniProgramAssetPaths.BOOT_PAGE)
        assertEquals(MiniProgramAction.ASSET, request.getString("action"))
        assertEquals("sess", request.getString("session_id"))
        assertEquals("/__boot__.html", request.getString("path"))
        assertEquals(setOf("action", "session_id", "path"), keysOf(request))
    }

    @Test
    fun bridgeShape() {
        val withoutParams = MiniProgramRequests.bridge("sess", "getSystemInfo")
        assertEquals(MiniProgramAction.BRIDGE, withoutParams.getString("action"))
        assertEquals("sess", withoutParams.getString("session_id"))
        assertEquals("getSystemInfo", withoutParams.getString("method"))
        assertEquals(setOf("action", "session_id", "method"), keysOf(withoutParams))
        val params = JSONObject().put("a", 1)
        val withParams = MiniProgramRequests.bridge("sess", "getSystemInfo", params)
        assertEquals(1, withParams.getJSONObject("params").getInt("a"))
        assertEquals(setOf("action", "session_id", "method", "params"), keysOf(withParams))
    }

    @Test
    fun updateUsageRecordShape() {
        val request = MiniProgramRequests.updateUsageRecord(
            username = "gh_demo@app",
            versionType = 2,
            recordType = MiniProgramUsageRecordType.STAR,
            isDelete = true,
        )
        assertEquals(MiniProgramAction.BRIDGE, request.getString("action"))
        assertEquals("", request.getString("session_id"))
        assertEquals("updateUsageRecord", request.getString("method"))
        val params = request.getJSONObject("params")
        assertEquals("gh_demo@app", params.getString("username"))
        assertEquals(2, params.getInt("versionType"))
        assertEquals(MiniProgramUsageRecordType.STAR, params.getInt("recordType"))
        assertTrue(params.getBoolean("isDelete"))
        assertEquals(setOf("username", "versionType", "recordType", "isDelete"), keysOf(params))
    }

    @Test
    fun clearCacheShape() {
        val byApp = MiniProgramRequests.clearCache(appId = "wx1")
        assertEquals("clearCache", byApp.getString("method"))
        assertFalse(byApp.getJSONObject("params").getBoolean("all"))
        assertEquals("wx1", byApp.getJSONObject("params").getString("appId"))
        val all = MiniProgramRequests.clearCache(all = true)
        assertTrue(all.getJSONObject("params").getBoolean("all"))
        assertFalse(all.getJSONObject("params").has("appId"))
    }

    @Test
    fun attrLookupShape() {
        val request = MiniProgramRequests.attrLookup(appId = " wx1 ", cacheDir = "/cache")
        assertEquals(MiniProgramAction.ATTR_LOOKUP, request.getString("action"))
        assertEquals("wx1", request.getString("app_id"))
        assertEquals("/cache", request.getString("cache_dir"))
        assertFalse(request.has("username"))
        val byUsername = MiniProgramRequests.attrLookup(username = "gh_demo@app")
        assertEquals("gh_demo@app", byUsername.getString("username"))
        assertFalse(byUsername.has("app_id"))
        assertFalse(byUsername.has("cache_dir"))
    }

    @Test
    fun attrLookupRequiresAtLeastOneIdentifier() {
        try {
            MiniProgramRequests.attrLookup()
            fail("app_id 与 username 都为空应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("app_id"))
        }
        try {
            MiniProgramRequests.attrLookup(appId = "  ", username = "")
            fail("空白标识应被拒绝")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("username"))
        }
    }

    @Test
    fun attrBatchDropsEmptyAndDeduplicates() {
        val request = MiniProgramRequests.attrBatch(
            listOf(
                MiniProgramAttrBatchItem(appId = "wx1"),
                MiniProgramAttrBatchItem(appId = "wx1"),
                MiniProgramAttrBatchItem(),
                MiniProgramAttrBatchItem(username = "gh_demo@app"),
                MiniProgramAttrBatchItem(appId = " wx2 ", username = " gh_two@app "),
            ),
        )
        assertEquals(MiniProgramAction.ATTR_BATCH, request.getString("action"))
        assertEquals(setOf("action", "items"), keysOf(request))
        val items = request.getJSONArray("items")
        assertEquals(3, items.length())
        assertEquals("wx1", items.getJSONObject(0).getString("app_id"))
        assertFalse(items.getJSONObject(0).has("username"))
        assertEquals("gh_demo@app", items.getJSONObject(1).getString("username"))
        assertFalse(items.getJSONObject(1).has("app_id"))
        assertEquals("wx2", items.getJSONObject(2).getString("app_id"))
        assertEquals("gh_two@app", items.getJSONObject(2).getString("username"))
    }

    @Test
    fun attrBatchTruncatesToLimit() {
        val many = (1..40).map { MiniProgramAttrBatchItem(appId = "wx$it") }
        val items = MiniProgramRequests.attrBatch(many).getJSONArray("items")
        assertEquals(MiniProgramRequests.ATTR_BATCH_LIMIT, items.length())
        assertEquals("wx1", items.getJSONObject(0).getString("app_id"))
        assertEquals(
            "wx${MiniProgramRequests.ATTR_BATCH_LIMIT}",
            items.getJSONObject(MiniProgramRequests.ATTR_BATCH_LIMIT - 1).getString("app_id"),
        )
        assertEquals(0, MiniProgramRequests.attrBatch(emptyList()).getJSONArray("items").length())
        val withCache = MiniProgramRequests.attrBatch(emptyList(), cacheDir = "/cache")
        assertEquals("/cache", withCache.getString("cache_dir"))
    }

    @Test
    fun sendCardShape() {
        val card = MiniProgramCard(
            sessionId = "sess",
            appId = "wx1",
            username = "gh_demo@app",
            version = 3,
            title = "示例",
            description = "简介",
            path = "pages/index/index",
            thumbUrl = "https://cdn.example.com/thumb.png",
        )
        val request = MiniProgramRequests.sendCard(
            operation = "op-1",
            recipient = "wxid_peer",
            confirmedRecipient = "wxid_confirmed",
            clientId = 42,
            createdAt = 1700000000,
            card = card,
        )
        assertEquals(MiniProgramAction.SEND_CARD, request.getString("action"))
        assertEquals(
            setOf(
                "action",
                "operation",
                "recipient",
                "confirmed_recipient",
                "client_id",
                "created_at",
                "card",
            ),
            keysOf(request),
        )
        assertEquals("wxid_peer", request.getString("recipient"))
        assertEquals("wxid_confirmed", request.getString("confirmed_recipient"))
        assertEquals(42, request.getInt("client_id"))
        assertEquals(1700000000, request.getInt("created_at"))
        val cardJson = request.getJSONObject("card")
        assertEquals(
            setOf(
                "session_id",
                "app_id",
                "username",
                "version",
                "title",
                "description",
                "path",
                "thumb_url",
            ),
            keysOf(cardJson),
        )
        assertEquals("sess", cardJson.getString("session_id"))
        assertEquals(3, cardJson.getInt("version"))
        assertEquals("https://cdn.example.com/thumb.png", cardJson.getString("thumb_url"))
    }

    @Test
    fun newLaunchIdIsUniqueUuid() {
        val first = MiniProgramRequests.newLaunchId()
        val second = MiniProgramRequests.newLaunchId()
        assertNotEquals(first, second)
        assertEquals(36, first.length)
        assertTrue(first.length <= MiniProgramRequests.MAX_LAUNCH_ID_LENGTH)
    }

    @Test
    fun assetPaths() {
        assertEquals("/__boot__.html", MiniProgramAssetPaths.BOOT_PAGE)
        assertEquals("/__boot__.html", MiniProgramAssetPaths.bootPath("wxapp://wx1/__boot__.html"))
        assertEquals("/__boot__.html", MiniProgramAssetPaths.bootPath("wxapp://wx1/__boot__.html?from=1"))
        assertEquals("/pages/index/index", MiniProgramAssetPaths.bootPath("wxapp://wx1/pages/index/index"))
        assertEquals("/__boot__.html", MiniProgramAssetPaths.bootPath("wxapp://wx1"))
        assertEquals("/__boot__.html", MiniProgramAssetPaths.bootPath(""))
        assertEquals("/already/absolute", MiniProgramAssetPaths.bootPath("/already/absolute"))
        assertEquals("/__publiclib__/wa", MiniProgramAssetPaths.publicLib("wa"))
        assertEquals("/__publiclib__/wa", MiniProgramAssetPaths.publicLib("/wa"))
        assertEquals("/a/b", MiniProgramAssetPaths.normalize("a/b"))
        assertEquals("/a/b", MiniProgramAssetPaths.normalize(" /a/b "))
    }

    @Test
    fun launchContextRoundTrip() {
        val original = sampleContext().copy(
            referrerInfo = MiniProgramReferrerInfo(appId = "wx_ref", extraData = JSONObject().put("k", "v")),
            shortLink = "https://example.com/s",
        )
        val restored = MiniProgramLaunchContext.fromJson(original.toJson())
        assertEquals(original, restored)
        assertNull(MiniProgramLaunchContext.fromJson(null))
        assertEquals("https://example.com/web", restored!!.openableWebUrl())
    }

    @Test
    fun openableWebUrlOnlyAcceptsHttpSchemes() {
        assertNull(MiniProgramLaunchContext(appId = "wx1").openableWebUrl())
        assertNull(MiniProgramLaunchContext(webUrl = "wxapp://wx1/__boot__.html").openableWebUrl())
        assertEquals(
            "https://example.com/s",
            MiniProgramLaunchContext(webUrl = "", shortLink = "https://example.com/s").openableWebUrl(),
        )
        assertEquals(
            "http://example.com/w",
            MiniProgramLaunchContext(webUrl = "http://example.com/w", shortLink = "https://example.com/s")
                .openableWebUrl(),
        )
    }

    @Test
    fun attrBatchItemJsonUsesSnakeCase() {
        val both = MiniProgramAttrBatchItem(appId = "wx1", username = "gh_demo@app").toJson()
        assertEquals(setOf("app_id", "username"), keysOf(both))
        assertTrue(MiniProgramAttrBatchItem().isEmpty)
        assertFalse(MiniProgramAttrBatchItem(username = "gh_demo@app").isEmpty)
        assertEquals(JSONArray().length(), 0)
    }
}
