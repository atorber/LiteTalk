package dev.agentwechat.litetalk.search

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * 搜一搜纯逻辑层的宿主单测（纯 JVM JUnit4，可用 org.json，不碰 Android 框架）：
 *   - 请求形状必须与 Rust MobileFeatureCommand::GlobalWebSearch 的字段逐一对应；
 *   - 回执解析要覆盖文章/公众号/朋友圈/视频号/小程序/微信指数/音乐与未知种类；
 *   - 分页合并、历史裁剪、朋友圈时间过滤、点击路由与文案映射。
 */

private const val NOW = 1_800_000_000L

class GlobalSearchRequestTest {
    @Test
    fun searchRequestMatchesTheRustVariant() {
        val request = searchCall("天气", SearchVertical.ALL, 0).toRequest()

        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("global_web_search", request.getString("feature"))
        assertEquals(3, request.length())

        val params = request.getJSONObject("params")
        assertEquals(setOf("query", "category", "offset"), params.keys().asSequence().toSet())
        assertEquals("天气", params.getString("query"))
        assertEquals("all", params.getString("category"))
        assertEquals(0, params.getInt("offset"))
    }

    @Test
    fun cursorIsSentOnlyForMomentsPaging() {
        fun params(call: GlobalSearchCall): JSONObject = call.toRequest().getJSONObject("params")

        val paged = params(searchCall("动态", SearchVertical.MOMENTS, 10, "abc="))
        assertEquals("abc=", paged.getString("cursor"))
        assertEquals(10, paged.getInt("offset"))
        assertEquals("moments", paged.getString("category"))

        assertFalse(params(searchCall("动态", SearchVertical.MOMENTS, 0, "abc=")).has("cursor"))
        assertFalse(params(searchCall("文章", SearchVertical.ARTICLES, 10, "abc=")).has("cursor"))
        assertFalse(params(searchCall("动态", SearchVertical.MOMENTS, 10, "")).has("cursor"))
        assertFalse(params(searchCall("动态", SearchVertical.MOMENTS, 10, null)).has("cursor"))
    }

    @Test
    fun suggestCategoryFollowsTheScopedVertical() {
        assertEquals("suggest", suggestCall("天气", null).category)
        assertEquals("suggest", suggestCall("天气", SearchVertical.ALL).category)
        assertEquals("suggest:officialAccounts", suggestCall("天气", SearchVertical.OFFICIAL_ACCOUNTS).category)
        assertEquals("suggest:wxIndex", suggestCall("天气", SearchVertical.WX_INDEX).category)

        val request = suggestCall("天气", SearchVertical.MUSIC).toRequest()
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("global_web_search", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals("天气", params.getString("query"))
        assertEquals("suggest:music", params.getString("category"))
        assertEquals(0, params.getInt("offset"))
        assertFalse(params.has("cursor"))
    }

    @Test
    fun guideRequestIsEmptyQueryWithGuideCategory() {
        val request = guideCall().toRequest()
        val params = request.getJSONObject("params")
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("global_web_search", request.getString("feature"))
        assertEquals("", params.getString("query"))
        assertEquals("guide", params.getString("category"))
        assertEquals(0, params.getInt("offset"))
        assertEquals(setOf("query", "category", "offset"), params.keys().asSequence().toSet())
    }

    @Test
    fun verticalWiresMatchIosRawValues() {
        assertEquals(18, SearchVertical.entries.size)
        assertEquals(
            listOf(
                "all", "moments", "articles", "officialAccounts", "serviceAccounts", "weapp",
                "channels", "music", "audio", "sticker", "wxIndex", "service", "wiki", "qa",
                "news", "shop", "novel", "web",
            ),
            SearchVertical.entries.map { it.wire },
        )
        assertEquals(SearchVertical.ALL, SearchVertical.ofWire(null))
        assertEquals(SearchVertical.ALL, SearchVertical.ofWire("nope"))
        assertEquals(SearchVertical.WX_INDEX, SearchVertical.ofWire("wxIndex"))
        assertEquals(SearchVertical.tabs, SearchVertical.entries.toList())
        assertEquals(16, SearchVertical.landingGrid.size)
        assertFalse(SearchVertical.landingGrid.contains(SearchVertical.ALL))
        assertFalse(SearchVertical.landingGrid.contains(SearchVertical.WEB))
    }
}

class GlobalSearchReplyTest {
    @Test
    fun parsesEveryResultKind() {
        val article = parseGlobalSearchResult(
            JSONObject()
                .put("title", "标题")
                .put("summary", "摘要")
                .put("url", "https://mp.weixin.qq.com/s/1")
                .put("source", "来源")
                .put("category", "article")
                .put("itemType", "article")
                .put("publishTime", "3天前")
                .put("iconUrl", "https://img/icon.png"),
        )
        assertEquals("标题", article.title)
        assertEquals("摘要", article.summary)
        assertEquals("https://mp.weixin.qq.com/s/1", article.url)
        assertEquals("来源", article.source)
        assertEquals("article", article.category)
        assertEquals("article", article.itemType)
        assertEquals("3天前", article.publishTime)
        assertEquals("https://img/icon.png", article.iconUrl)
        assertEquals(SearchBadge.ARTICLE, searchResultBadge(article))
        assertEquals(SearchOpenKind.ARTICLE, searchOpenKind(article))

        val account = parseGlobalSearchResult(
            JSONObject()
                .put("title", "腾讯科技")
                .put("summary", "简介")
                .put("category", "officialAccounts")
                .put("bizUsername", "gh_tencent")
                .put("isServiceAccount", true)
                .put("verifiedInfo", "已认证")
                .put("avatarUrl", "https://img/a.png"),
        )
        assertEquals("gh_tencent", account.bizUsername)
        assertEquals(true, account.isServiceAccount)
        assertEquals("已认证", account.verifiedInfo)
        assertTrue(isAccountRow(account))
        assertEquals(SearchBadge.SERVICE_ACCOUNT, searchResultBadge(account))
        assertEquals(SearchOpenKind.READ_ONLY, searchOpenKind(account))

        val moment = parseGlobalSearchResult(
            JSONObject()
                .put("title", "张三")
                .put("summary", "今天天气不错")
                .put("category", "moments")
                .put("itemType", "moments")
                .put("snsFeedId", "feed_1")
                .put("snsPublisher", "张三")
                .put("snsCreateTime", 1_700_000_000L),
        )
        assertEquals("feed_1", moment.snsFeedId)
        assertEquals("张三", moment.snsPublisher)
        assertEquals(1_700_000_000L, moment.snsCreateTime)
        assertEquals(SearchBadge.MOMENTS, searchResultBadge(moment))

        val channel = parseGlobalSearchResult(
            JSONObject()
                .put("title", "视频标题")
                .put("category", "channels")
                .put("itemType", "channel")
                .put("finderObjectId", "obj_1")
                .put("finderNonceId", "nonce_1")
                .put("finderUsername", "wxid_1")
                .put("finderDecodeKey", "key_1")
                .put("durationSecs", 125)
                .put("likeCount", 10)
                .put("commentCount", 3),
        )
        assertEquals("obj_1", channel.finderObjectId)
        assertEquals("nonce_1", channel.finderNonceId)
        assertEquals("wxid_1", channel.finderUsername)
        assertEquals("key_1", channel.finderDecodeKey)
        assertEquals(125, channel.durationSecs)
        assertEquals(10, channel.likeCount)
        assertEquals(3, channel.commentCount)
        assertEquals(SearchBadge.CHANNEL, searchResultBadge(channel))

        val weapp = parseGlobalSearchResult(
            JSONObject()
                .put("title", "小程序")
                .put("category", "weapp")
                .put("weappAppId", "wxapp_1")
                .put("weappUsername", "gh_app")
                .put("weappPath", "pages/index"),
        )
        assertEquals("wxapp_1", weapp.weappAppId)
        assertEquals("gh_app", weapp.weappUsername)
        assertEquals("pages/index", weapp.weappPath)
        assertEquals(SearchBadge.MINI_PROGRAM, searchResultBadge(weapp))

        val wxIndex = parseGlobalSearchResult(
            JSONObject()
                .put("title", "微信指数")
                .put("category", "wxIndex")
                .put("itemType", "wxindex")
                .put("indexValue", 123456L)
                .put("indexDayRate", "+12%")
                .put("indexSeries", JSONArray(listOf(1, 2, 3))),
        )
        assertEquals(123456L, wxIndex.indexValue)
        assertEquals("+12%", wxIndex.indexDayRate)
        assertEquals(listOf(1L, 2L, 3L), wxIndex.indexSeries)
        assertEquals(SearchBadge.WX_INDEX, searchResultBadge(wxIndex))

        val audio = parseGlobalSearchResult(
            JSONObject()
                .put("title", "听一听")
                .put("category", "audio")
                .put("listenId", "listen_1")
                .put("audioUrl", "https://a.mp3")
                .put("durationMs", 180000),
        )
        assertEquals("listen_1", audio.listenId)
        assertEquals("https://a.mp3", audio.audioUrl)
        assertEquals(180000, audio.durationMs)
        assertEquals(SearchBadge.MUSIC, searchResultBadge(audio))

        val unknown = parseGlobalSearchResult(
            JSONObject().put("title", "播客").put("category", "podcast").put("url", "https://p"),
        )
        assertEquals("播客", unknown.title)
        assertNull(searchResultBadge(unknown))
        assertEquals(SearchOpenKind.LINK, searchOpenKind(unknown))
        assertTrue(unknown.raw != null)
    }

    @Test
    fun errorEnvelopeBecomesFailureWithCode() {
        val busy = parseGlobalSearchReply(JSONObject().put("kind", "error").put("error", "busy"))
        assertTrue(busy is GlobalSearchReply.Failure)
        assertEquals("busy", (busy as GlobalSearchReply.Failure).code)
        assertNull(busy.detail)

        val detailed = parseGlobalSearchReply(
            JSONObject().put("kind", "error").put("message", "连接已断开"),
        ) as GlobalSearchReply.Failure
        assertEquals("unknown_error", detailed.code)
        assertEquals("连接已断开", detailed.detail)

        assertEquals("empty_reply", (parseGlobalSearchReply(null) as GlobalSearchReply.Failure).code)
        val unexpected = parseGlobalSearchReply(JSONObject().put("kind", "ok")) as GlobalSearchReply.Failure
        assertEquals("unexpected_reply", unexpected.code)
        assertEquals("ok", unexpected.detail)
        val emptyKind = parseGlobalSearchReply(JSONObject()) as GlobalSearchReply.Failure
        assertEquals("unexpected_reply", emptyKind.code)
        assertNull(emptyKind.detail)
    }

    @Test
    fun replyNeedsWebSearchBody() {
        val missing = parseGlobalSearchReply(JSONObject().put("kind", "mobileFeature"))
        assertEquals("missing_web_search", (missing as GlobalSearchReply.Failure).code)

        val nested = parseGlobalSearchReply(
            JSONObject().put("kind", "mobileFeature").put(
                "mobileFeature",
                JSONObject().put("webSearch", pageOf(item(type = "article", title = "标题", url = "https://a"))),
            ),
        )
        assertEquals(1, (nested as GlobalSearchReply.Success).page.items.size)

        val flat = parseGlobalSearchReply(
            JSONObject().put("kind", "mobileFeature").put("webSearch", pageOf()),
        )
        assertTrue((flat as GlobalSearchReply.Success).page.items.isEmpty())
    }

    @Test
    fun pageParsingToleratesMissingAndDirtyFields() {
        val dirty = JSONObject()
            .put("items", JSONArray(listOf(7, item(type = "article", title = "标题"))))
            .put("suggestions", JSONArray(listOf("a", "")))
            .put("nextOffset", 0)
        val page = parseGlobalSearchPage(dirty, fallbackOffset = 10)
        assertEquals(1, page.items.size)
        assertEquals("标题", page.items[0].title)
        assertEquals(listOf("a"), page.suggestions)
        assertEquals(listOf<String>(), page.relatedQueries)
        // nextOffset 为 0 时回落到 fallbackOffset + 步长（10 + 10）。
        assertEquals(20, page.nextOffset)
        assertFalse(page.hasMore)
        assertNull(page.sessionBufferBase64)

        val explicit = parseGlobalSearchPage(
            JSONObject()
                .put("items", JSONArray())
                .put("nextOffset", 25)
                .put("hasMore", true)
                .put("relatedQueries", JSONArray(listOf("相关1")))
                .put("sessionBufferBase64", "abc="),
        )
        assertEquals(25, explicit.nextOffset)
        assertTrue(explicit.hasMore)
        assertEquals(listOf("相关1"), explicit.relatedQueries)
        assertEquals("abc=", explicit.sessionBufferBase64)

        val empty = parseGlobalSearchPage(JSONObject(), fallbackOffset = 20)
        assertEquals(30, empty.nextOffset)
    }

    @Test
    fun resultParsingFallsBackOnMissingFieldsAndCoercesBooleans() {
        val blank = parseGlobalSearchResult(JSONObject())
        assertEquals("", blank.title)
        assertEquals("", blank.summary)
        assertEquals("", blank.url)
        assertEquals("", blank.source)
        assertEquals("", blank.category)
        assertNull(blank.itemType)
        assertNull(blank.isServiceAccount)
        assertNull(blank.durationSecs)
        assertEquals(1, blank.identity.length)

        val stringNumber = parseGlobalSearchResult(
            JSONObject().put("durationSecs", "125").put("likeCount", 125.7),
        )
        assertNull(stringNumber.durationSecs)
        assertEquals(125, stringNumber.likeCount)

        fun flag(value: Any?): Boolean? = parseGlobalSearchResult(
            if (value == null) JSONObject() else JSONObject().put("isServiceAccount", value),
        ).isServiceAccount
        assertEquals(true, flag(true))
        assertEquals(true, flag("TRUE"))
        assertEquals(true, flag(1))
        assertEquals(false, flag(0))
        assertEquals(false, flag("no"))
        assertNull(flag(null))
        assertNull(parseGlobalSearchResult(JSONObject().put("isServiceAccount", JSONObject.NULL)).isServiceAccount)
    }

    @Test
    fun mergeDedupesByIdentity() {
        val first = result("甲", "https://a", null)
        val second = result("乙", "https://b", null)
        val momentA = result("丙", "", "feed_1")
        val momentB = result("丁", "", "feed_2")

        assertEquals(emptyList<GlobalSearchResult>(), mergeSearchResults(emptyList(), emptyList()))
        assertEquals(listOf(first), mergeSearchResults(emptyList(), listOf(first)))
        assertEquals(listOf(first), mergeSearchResults(listOf(first), emptyList()))

        val merged = mergeSearchResults(listOf(first, momentA), listOf(first, second, momentA, momentB))
        assertEquals(listOf("甲", "丙", "乙", "丁"), merged.map { it.title })

        // 同一 URL 不同标题视为不同结果。
        val sameUrl = mergeSearchResults(listOf(first), listOf(result("甲2", "https://a", null)))
        assertEquals(2, sameUrl.size)
    }

    @Test
    fun historyIsNewestFirstDedupedAndCapped() {
        var history = rememberSearchTerm(emptyList(), " 天气 ")
        assertEquals(listOf("天气"), history)
        history = rememberSearchTerm(history, "天气")
        assertEquals(listOf("天气"), history)
        history = rememberSearchTerm(history, "新闻")
        assertEquals(listOf("新闻", "天气"), history)
        assertEquals(emptyList<String>(), rememberSearchTerm(emptyList(), "   "))

        var long = emptyList<String>()
        for (index in 0 until 20) long = rememberSearchTerm(long, "term$index")
        assertEquals(GLOBAL_SEARCH_HISTORY_LIMIT, long.size)
        assertEquals("term19", long.first())
        assertEquals("term4", long.last())

        assertEquals(listOf("a"), forgetSearchTerm(listOf("a", "b"), "b"))
        assertEquals(listOf("a", "b"), forgetSearchTerm(listOf("a", "b"), "c"))
    }

    @Test
    fun momentScopeCutoffsAndFiltering() {
        assertNull(MomentTimeScope.ALL.cutoffSeconds(NOW))
        assertEquals(NOW - 7L * 86400L, MomentTimeScope.WEEK.cutoffSeconds(NOW))
        assertEquals(NOW - 30L * 86400L, MomentTimeScope.MONTH.cutoffSeconds(NOW))
        assertEquals(NOW - 180L * 86400L, MomentTimeScope.HALF_YEAR.cutoffSeconds(NOW))
        assertEquals(0L, MomentTimeScope.WEEK.cutoffSeconds(60L))
        assertEquals(MomentTimeScope.bar, MomentTimeScope.entries.toList())

        val items = listOf(
            moment("feed_old", NOW - 8L * 86400L),
            result("公众号", "https://mp", null).copy(bizUsername = "gh_1"),
            moment("feed_new", NOW - 60L),
            moment("feed_month", NOW - 20L * 86400L),
            result("小程序", "", null).copy(weappUsername = "gh_app"),
            parseGlobalSearchResult(
                JSONObject().put("title", "feed_zero").put("snsFeedId", "feed_zero").put("itemType", "moments"),
            ),
        )

        assertEquals(
            listOf("feed_new", "feed_old", "feed_month", "feed_zero"),
            filterMomentResults(items, null).map { it.title },
        )
        // 近一周只留 7 天内的；近一月会保留 8 天与 20 天前的两条。
        assertEquals(
            listOf("feed_new", "feed_zero"),
            filterMomentResults(items, MomentTimeScope.WEEK.cutoffSeconds(NOW)).map { it.title },
        )
        assertEquals(
            listOf("feed_new", "feed_old", "feed_month", "feed_zero"),
            filterMomentResults(items, MomentTimeScope.MONTH.cutoffSeconds(NOW)).map { it.title },
        )
    }

    @Test
    fun openKindRoutesArticlesLinksAndReadOnly() {
        assertEquals(SearchOpenKind.ARTICLE, searchOpenKind(result("文章", "https://mp", null).copy(category = "articles")))
        assertEquals(SearchOpenKind.ARTICLE, searchOpenKind(result("网页", "http://x", null).copy(category = "web")))
        assertEquals(SearchOpenKind.LINK, searchOpenKind(result("公众号", "https://mp", null).copy(category = "officialAccounts")))
        assertEquals(SearchOpenKind.READ_ONLY, searchOpenKind(result("文章", "", null).copy(category = "article")))
        assertEquals(SearchOpenKind.READ_ONLY, searchOpenKind(result("小程序", "weixin://x", null)))
        assertFalse(isSearchResultOpenable(result("小程序", "weixin://x", null)))
        assertTrue(isSearchResultOpenable(result("网页", "https://x", null).copy(category = "web")))
    }

    @Test
    fun badgesAndAccountRowsFollowIosMapping() {
        val cases = listOf(
            Triple("serviceAccount", null, SearchBadge.SERVICE_ACCOUNT),
            Triple("officialAccounts", false, SearchBadge.OFFICIAL_ACCOUNT),
            Triple("officialAccounts", true, SearchBadge.SERVICE_ACCOUNT),
            Triple("weapp", null, SearchBadge.MINI_PROGRAM),
            Triple("miniProgram", null, SearchBadge.MINI_PROGRAM),
            Triple("channels", null, SearchBadge.CHANNEL),
            Triple("baike", null, SearchBadge.WIKI),
            Triple("wenda", null, SearchBadge.QA),
            Triple("news", null, SearchBadge.NEWS),
            Triple("goods", null, SearchBadge.SHOP),
            Triple("book", null, SearchBadge.NOVEL),
            Triple("services", null, SearchBadge.SERVICE),
            Triple("ting", null, SearchBadge.MUSIC),
        )
        for ((kind, service, expected) in cases) {
            val json = JSONObject().put("title", "标题").put("category", kind)
            if (service != null) json.put("isServiceAccount", service)
            assertEquals(kind, expected, searchResultBadge(parseGlobalSearchResult(json)))
        }
        assertNull(searchResultBadge(parseGlobalSearchResult(JSONObject().put("category", "podcast"))))

        // itemType 优先于 category。
        val typed = parseGlobalSearchResult(
            JSONObject().put("category", "officialAccounts").put("itemType", "weapp"),
        )
        assertEquals("weapp", searchResultKind(typed))
        assertEquals(SearchBadge.MINI_PROGRAM, searchResultBadge(typed))
        assertFalse(isAccountRow(typed))
        assertTrue(isAccountRow(parseGlobalSearchResult(JSONObject().put("category", "biz"))))
        assertTrue(isAccountRow(parseGlobalSearchResult(JSONObject().put("isServiceAccount", true))))
    }

    @Test
    fun sanitizeStripsTagsAndDecodesEntities() {
        assertEquals("", sanitizeSearchText(""))
        assertEquals("标题&<>\"'", sanitizeSearchText("<b>标题</b>&amp;&lt;&gt;&quot;&#39;&nbsp;"))
        assertEquals("纯文本", sanitizeSearchText("  纯文本  "))
        assertEquals("akeep b", sanitizeSearchText("a<b>keep</b>&nbsp;b"))
    }

    @Test
    fun labelsAndFailureTextsAreStable() {
        assertEquals("综合", SearchVertical.ALL.title())
        assertEquals("微信指数", SearchVertical.WX_INDEX.title())
        assertEquals("听一听", SearchVertical.AUDIO.title())
        assertEquals("搜索文章、公众号、小程序、视频号…", SearchVertical.ALL.placeholder())
        assertEquals("搜索关键词热度趋势（微信指数）", SearchVertical.WX_INDEX.placeholder())
        assertEquals("小程序", SearchBadge.MINI_PROGRAM.label())
        assertEquals("近一周", MomentTimeScope.WEEK.title())

        assertEquals("微信连接正忙，请稍后重试。", searchFailureText("busy", null))
        assertEquals("当前状态无法搜索，请稍后重试。", searchFailureText("invalid_state", null))
        assertEquals("搜索请求无效。", searchFailureText("invalid_request", null))
        assertEquals("搜索已取消。", searchFailureText("cancelled", null))
        assertEquals("搜索响应无法识别。", searchFailureText("missing_web_search", null))
        assertEquals("搜索请求失败，请检查连接后重试。", searchFailureText("unreachable", null))
        assertEquals("宿主细节", searchFailureText("weird_code", "宿主细节"))
        assertEquals("搜索失败（weird_code）。", searchFailureText("weird_code", null))
    }

    private fun item(type: String?, title: String, url: String = ""): JSONObject =
        JSONObject().put("title", title).put("url", url).put("category", type ?: "").put("itemType", type ?: "")

    private fun pageOf(vararg items: JSONObject): JSONObject =
        JSONObject().put("items", JSONArray(items.toList()))

    private fun result(title: String, url: String, feed: String?): GlobalSearchResult {
        val json = JSONObject().put("title", title).put("url", url)
        if (feed != null) json.put("snsFeedId", feed).put("itemType", "moments")
        return parseGlobalSearchResult(json)
    }

    private fun moment(feed: String, createTime: Long): GlobalSearchResult = parseGlobalSearchResult(
        JSONObject()
            .put("title", feed)
            .put("itemType", "moments")
            .put("snsFeedId", feed)
            .put("snsCreateTime", createTime),
    )
}