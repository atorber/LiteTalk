package dev.agentwechat.litetalk.official

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回执解析测试：成功、空、error 码、字段缺失四类分支。 */
class OfficialResponsesTest {
    @Test
    fun envelopeSuccess() {
        val payload = JSONObject().put("ok", true)
        val outcome = OfficialResponses.envelope(featureReply(payload))
        assertTrue(outcome is OfficialOutcome.Success)
        assertEquals(payload, (outcome as OfficialOutcome.Success).value)
    }

    @Test
    fun envelopeErrorCode() {
        val outcome = OfficialResponses.envelope(JSONObject().put("kind", "error").put("error", "busy"))
        assertEquals("busy", outcome.failureOrNull?.code)
    }

    @Test
    fun envelopeErrorWithoutCodeIsUnknown() {
        val outcome = OfficialResponses.envelope(JSONObject().put("kind", "error"))
        assertEquals(OfficialOutcome.CODE_UNKNOWN, outcome.failureOrNull?.code)
    }

    @Test
    fun envelopeMissingMobileFeatureIsMalformed() {
        val outcome = OfficialResponses.envelope(JSONObject().put("kind", "mobileFeature"))
        assertEquals(OfficialOutcome.CODE_MALFORMED, outcome.failureOrNull?.code)
    }

    @Test
    fun envelopeMissingKindIsMalformed() {
        assertEquals(OfficialOutcome.CODE_MALFORMED, OfficialResponses.envelope(JSONObject()).failureOrNull?.code)
    }

    @Test
    fun envelopeUnexpectedKind() {
        val outcome = OfficialResponses.envelope(JSONObject().put("kind", "directory").put("directory", JSONObject()))
        assertEquals(OfficialOutcome.CODE_UNEXPECTED_KIND, outcome.failureOrNull?.code)
    }

    @Test
    fun profileParsesAllFields() {
        val profile = OfficialResponses.profile(profilePayload()).requireValue()
        assertEquals("gh_abc", profile.username)
        assertEquals("测试号", profile.nickname)
        assertEquals("https://cdn/icon.png", profile.brandIconUrl)
        assertEquals(1, profile.serviceType)
        assertTrue(profile.isServiceAccount)
        assertEquals(12L, profile.originalArticleCount)
        assertEquals(34L, profile.friendSubscribeCount)
        assertEquals("原创 12 篇", profile.originalContentStr)
        assertEquals("34个朋友关注", profile.friendSubscribeStr)
        assertEquals("签名", profile.signature)
        assertEquals("某某公司", profile.verifyInfo)
        assertTrue(profile.isVerified)
        assertEquals("广东 深圳", profile.region)
        assertTrue(profile.isSubscribed)
        assertEquals("b2Zmc2V0", profile.nextOffsetBase64)
        assertTrue(profile.hasMore)
        assertEquals(1, profile.articles.size)
        val article = profile.articles.first()
        assertEquals("标题", article.title)
        assertEquals("摘要", article.digest)
        assertEquals("https://mp.weixin.qq.com/s/1", article.contentUrl)
        assertEquals("https://cdn/cover.png", article.coverUrl)
        assertEquals("https://cdn/square.png", article.coverUrlSquare)
        assertEquals("作者", article.author)
        assertEquals(1_700_000_000L, article.createTime)
        assertEquals(99L, article.groupId)
        assertEquals(2, article.itemIndex)
        assertEquals(8, article.itemShowType)
        assertTrue(article.isSticker)
        assertEquals(120L, article.readNum)
        assertEquals(7L, article.likeNum)
        assertEquals("https://cdn/square.png", article.thumbnailUrl)
        assertEquals(1, profile.menuButtons.size)
        assertEquals("菜单", profile.menuButtons.first().name)
        assertEquals(1, profile.menuButtons.first().subButtons.size)
        assertEquals("子菜单", profile.menuButtons.first().subButtons.first().name)
    }

    @Test
    fun profileRequiresCoreFields() {
        for (key in listOf("username", "isSubscribed", "hasMore", "articles")) {
            val source = profilePayload().getJSONObject("bizProfile")
            source.remove(key)
            val payload = profilePayload(source)
            assertEquals(
                "missing $key should be malformed",
                OfficialOutcome.CODE_MALFORMED,
                OfficialResponses.profile(payload).failureOrNull?.code,
            )
        }
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.profile(JSONObject().put("ok", true)).failureOrNull?.code,
        )
    }

    @Test
    fun profileToleratesMissingOptionalFields() {
        val source = JSONObject()
            .put("username", "gh_abc")
            .put("isSubscribed", false)
            .put("hasMore", false)
            .put("articles", JSONArray())
        val profile = OfficialResponses.profile(profilePayload(source)).requireValue()
        assertNull(profile.nickname)
        assertNull(profile.brandIconUrl)
        assertNull(profile.signature)
        assertNull(profile.nextOffsetBase64)
        assertEquals(0, profile.serviceType)
        assertFalse(profile.isServiceAccount)
        assertFalse(profile.isVerified)
        assertEquals(0L, profile.originalArticleCount)
        assertEquals("gh_abc", profile.displayTitle)
        assertTrue(profile.articles.isEmpty())
        assertTrue(profile.menuButtons.isEmpty())
    }

    @Test
    fun profileSkipsMalformedArticlesAndAcceptsNumericStrings() {
        val source = profilePayload().getJSONObject("bizProfile")
        val articles = JSONArray()
            .put(JSONObject().put("title", "缺链接"))
            .put(JSONObject().put("contentUrl", "https://mp.weixin.qq.com/s/2"))
            .put(
                JSONObject()
                    .put("title", "正常")
                    .put("contentUrl", "https://mp.weixin.qq.com/s/3")
                    .put("createTime", "1700000001")
                    .put("coverUrl", JSONObject.NULL),
            )
            .put("不是对象")
        source.put("articles", articles)
        val profile = OfficialResponses.profile(profilePayload(source)).requireValue()
        assertEquals(listOf("正常"), profile.articles.map { it.title })
        assertEquals(1_700_000_001L, profile.articles.first().createTime)
        assertNull(profile.articles.first().coverUrl)
        assertNull(profile.articles.first().thumbnailUrl)
    }

    @Test
    fun webSearchParsesItemsAndSuggestions() {
        val payload = JSONObject().put(
            "webSearch",
            JSONObject()
                .put("items", JSONArray().put(searchItemJson()))
                .put("suggestions", JSONArray().put("建议一").put("建议二"))
                .put("relatedQueries", JSONArray().put("相关"))
                .put("nextOffset", 20)
                .put("hasMore", true)
                .put("sessionBufferBase64", "c2Vzc2lvbg=="),
        )
        val search = OfficialResponses.webSearch(payload).requireValue()
        assertEquals(1, search.items.size)
        assertEquals(listOf("建议一", "建议二"), search.suggestions)
        assertEquals(listOf("相关"), search.relatedQueries)
        assertEquals(20, search.nextOffset)
        assertTrue(search.hasMore)
        assertEquals("c2Vzc2lvbg==", search.sessionBufferBase64)
        val item = search.items.first()
        assertEquals("结果标题", item.title)
        assertEquals("结果摘要", item.summary)
        assertEquals("https://example.com/a", item.url)
        assertEquals("来源", item.source)
        assertEquals("officialAccounts", item.category)
        assertEquals("gh_abc", item.bizUsername)
        assertEquals("https://cdn/icon.png", item.iconUrl)
        assertEquals("公众号", item.itemType)
        assertEquals("wxid_app", item.weappUsername)
        assertEquals("pages/index", item.weappPath)
        assertEquals("2026-01-01", item.publishTime)
        assertEquals("认证信息", item.verifiedInfo)
    }

    @Test
    fun webSearchRequiresItemsArray() {
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.webSearch(JSONObject()).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.webSearch(JSONObject().put("webSearch", JSONObject())).failureOrNull?.code,
        )
    }

    @Test
    fun webSearchDefaultsAndEmptyItems() {
        val search = OfficialResponses.webSearch(
            JSONObject().put("webSearch", JSONObject().put("items", JSONArray())),
        ).requireValue()
        assertTrue(search.items.isEmpty())
        assertTrue(search.suggestions.isEmpty())
        assertTrue(search.relatedQueries.isEmpty())
        assertNull(search.nextOffset)
        assertFalse(search.hasMore)
        assertNull(search.sessionBufferBase64)
    }

    @Test
    fun searchItemIdMatchesIosComposition() {
        val source = searchItemJson()
            .put("snsFeedId", "feed")
            .put("finderObjectId", "finder")
            .put("listenId", "listen")
            .put("weappAppId", "app")
        val item = OfficialResponses.webSearch(
            JSONObject().put("webSearch", JSONObject().put("items", JSONArray().put(source))),
        ).requireValue().items.first()
        assertEquals("feed-finder-listen-app-https://example.com/a-gh_abc-wxid_app-结果标题", item.id)
    }

    @Test
    fun searchItemSkipsMissingTitleOrUrl() {
        val items = JSONArray()
            .put(JSONObject().put("url", "https://example.com/a"))
            .put(JSONObject().put("title", "缺链接"))
            .put(searchItemJson())
        val search = OfficialResponses.webSearch(
            JSONObject().put("webSearch", JSONObject().put("items", items)),
        ).requireValue()
        assertEquals(listOf("结果标题"), search.items.map { it.title })
        assertEquals("结果摘要", search.items.first().summary)
        val withoutSummary = JSONObject().put("title", "无摘要").put("url", "https://example.com/b")
        val bare = OfficialResponses.webSearch(
            JSONObject().put("webSearch", JSONObject().put("items", JSONArray().put(withoutSummary))),
        ).requireValue().items.first()
        assertEquals("", bare.summary)
        assertEquals("", bare.source)
        assertEquals("", bare.category)
    }

    @Test
    fun followParsesResult() {
        val result = OfficialResponses.follow(
            JSONObject().put("bizFollow", JSONObject().put("username", "gh_abc").put("isSubscribed", true)),
        ).requireValue()
        assertEquals("gh_abc", result.username)
        assertEquals(true, result.isSubscribed)
        val unfollowed = OfficialResponses.follow(
            JSONObject().put("bizFollow", JSONObject().put("username", "gh_abc").put("isSubscribed", false)),
        ).requireValue()
        assertEquals(false, unfollowed.isSubscribed)
    }

    @Test
    fun followMissingPayloadFallsBackToNull() {
        assertNull(OfficialResponses.follow(JSONObject().put("ok", true)).requireValue().isSubscribed)
        val partial = OfficialResponses.follow(
            JSONObject().put("bizFollow", JSONObject().put("username", "gh_abc")),
        ).requireValue()
        assertEquals("gh_abc", partial.username)
        assertNull(partial.isSubscribed)
    }

    @Test
    fun listenParsesPayload() {
        val payload = JSONObject().put(
            "bizListenArticle",
            JSONObject()
                .put("ok", true)
                .put("fallbackTts", false)
                .put("listenId", "listen-1")
                .put("audioUrl", "https://cdn/audio.mp3")
                .put("title", "标题")
                .put("summary", "摘要"),
        )
        val result = OfficialResponses.listenArticle(payload).requireValue()
        assertTrue(result.ok)
        assertFalse(result.fallbackTts)
        assertEquals("listen-1", result.listenId)
        assertEquals("https://cdn/audio.mp3", result.audioUrl)
        assertEquals("标题", result.title)
        assertEquals("摘要", result.summary)
        assertTrue(result.playable)
    }

    @Test
    fun listenFallsBackToOuterOk() {
        val result = OfficialResponses.listenArticle(
            JSONObject()
                .put("bizListenArticle", JSONObject().put("fallbackTts", true))
                .put("ok", true),
        ).requireValue()
        assertTrue(result.ok)
        assertTrue(result.fallbackTts)
        assertFalse(result.playable)
    }

    @Test
    fun listenRequiresPayloadAndOk() {
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.listenArticle(JSONObject()).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.listenArticle(
                JSONObject().put("bizListenArticle", JSONObject().put("fallbackTts", false)),
            ).failureOrNull?.code,
        )
    }

    @Test
    fun listenPlayableRule() {
        assertFalse(OfficialListenArticle(ok = false, fallbackTts = false, audioUrl = "https://a/b.mp3").playable)
        assertFalse(OfficialListenArticle(ok = true, fallbackTts = true, audioUrl = "https://a/b.mp3").playable)
        assertFalse(OfficialListenArticle(ok = true, fallbackTts = false, audioUrl = "weixin://audio").playable)
        assertFalse(OfficialListenArticle(ok = true, fallbackTts = false, audioUrl = null).playable)
    }

    @Test
    fun directoryParsesPage() {
        val page = OfficialResponses.directory(
            JSONObject().put(
                "kind",
                "directory",
            ).put(
                "directory",
                JSONObject()
                    .put("contacts", 120)
                    .put("rooms", 4)
                    .put("more", true)
                    .put("identities", JSONArray().put("gh_a").put("wxid_b").put(7).put(JSONObject.NULL)),
            ),
        ).requireValue()
        assertEquals(120, page.contacts)
        assertEquals(4, page.rooms)
        assertTrue(page.more)
        assertEquals(listOf("gh_a", "wxid_b"), page.identities)
    }

    @Test
    fun directoryErrorAndMalformedBranches() {
        assertEquals(
            "busy",
            OfficialResponses.directory(JSONObject().put("kind", "error").put("error", "busy")).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_UNKNOWN,
            OfficialResponses.directory(JSONObject().put("kind", "error")).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_UNEXPECTED_KIND,
            OfficialResponses.directory(JSONObject().put("kind", "directory_names")).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.directory(JSONObject()).failureOrNull?.code,
        )
        for (key in listOf("contacts", "rooms", "more", "identities")) {
            val source = JSONObject()
                .put("contacts", 1)
                .put("rooms", 0)
                .put("more", false)
                .put("identities", JSONArray())
                .remove(key)
            val reply = JSONObject().put("kind", "directory").put("directory", source)
            assertEquals(
                "missing $key should be malformed",
                OfficialOutcome.CODE_MALFORMED,
                OfficialResponses.directory(reply).failureOrNull?.code,
            )
        }
    }

    @Test
    fun directoryNamesParsesProfiles() {
        val rows = OfficialResponses.directoryNames(
            JSONObject().put("kind", "directory_names").put(
                "directoryNames",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "gh_a")
                            .put("displayName", "显示名")
                            .put("remark", "备注")
                            .put("nickname", "昵称")
                            .put("businessKind", "service")
                            .put("avatarDigest", "digest"),
                    )
                    .put(JSONObject().put("id", "gh_b"))
                    .put(JSONObject().put("displayName", "没有 id")),
            ),
        ).requireValue()
        assertEquals(listOf("gh_a", "gh_b"), rows.map { it.id })
        assertEquals("备注", rows.first().remark)
        assertEquals("昵称", rows.first().nickname)
        assertEquals("显示名", rows.first().displayName)
        assertEquals("service", rows.first().businessKind)
        assertEquals("digest", rows.first().avatarDigest)
        assertNull(rows[1].businessKind)
        assertEquals("gh_b", rows[1].title)
    }

    @Test
    fun directoryNamesErrorAndMalformedBranches() {
        assertEquals(
            "cancelled",
            OfficialResponses.directoryNames(JSONObject().put("kind", "error").put("error", "cancelled"))
                .failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_UNEXPECTED_KIND,
            OfficialResponses.directoryNames(JSONObject().put("kind", "directory")).failureOrNull?.code,
        )
        assertEquals(
            OfficialOutcome.CODE_MALFORMED,
            OfficialResponses.directoryNames(JSONObject().put("kind", "directory_names")).failureOrNull?.code,
        )
        assertTrue(
            OfficialResponses.directoryNames(
                JSONObject().put("kind", "directory_names").put("directoryNames", JSONArray()),
            ).requireValue().isEmpty(),
        )
    }

    private fun featureReply(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun profilePayload(source: JSONObject? = null): JSONObject =
        JSONObject().put("bizProfile", source ?: fullProfileJson())

    private fun fullProfileJson(): JSONObject = JSONObject()
        .put("username", "gh_abc")
        .put("nickname", "测试号")
        .put("brandIconUrl", "https://cdn/icon.png")
        .put("serviceType", 1)
        .put("originalArticleCount", 12)
        .put("friendSubscribeCount", 34)
        .put("originalContentStr", "原创 12 篇")
        .put("friendSubscribeStr", "34个朋友关注")
        .put("signature", "签名")
        .put("verifyInfo", "某某公司")
        .put("isVerified", true)
        .put("region", "广东 深圳")
        .put("isSubscribed", true)
        .put(
            "articles",
            JSONArray().put(
                JSONObject()
                    .put("title", "标题")
                    .put("digest", "摘要")
                    .put("contentUrl", "https://mp.weixin.qq.com/s/1")
                    .put("coverUrl", "https://cdn/cover.png")
                    .put("coverUrlSquare", "https://cdn/square.png")
                    .put("author", "作者")
                    .put("createTime", 1_700_000_000L)
                    .put("groupId", 99L)
                    .put("itemIndex", 2)
                    .put("itemShowType", 8)
                    .put("readNum", 120)
                    .put("likeNum", 7),
            ),
        )
        .put(
            "menuButtons",
            JSONArray().put(
                JSONObject()
                    .put("id", 1)
                    .put("name", "菜单")
                    .put("key", "menu_key")
                    .put("value", "menu_value")
                    .put("buttonType", 1)
                    .put("actType", 2)
                    .put("showIconType", 3)
                    .put("nativeUrl", "weixin://dl/business")
                    .put(
                        "subButtons",
                        JSONArray().put(JSONObject().put("id", 2).put("name", "子菜单").put("key", "sub").put("value", "v")),
                    ),
            ),
        )
        .put("nextOffsetBase64", "b2Zmc2V0")
        .put("hasMore", true)

    private fun searchItemJson(): JSONObject = JSONObject()
        .put("title", "结果标题")
        .put("summary", "结果摘要")
        .put("url", "https://example.com/a")
        .put("source", "来源")
        .put("category", "officialAccounts")
        .put("bizUsername", "gh_abc")
        .put("iconUrl", "https://cdn/icon.png")
        .put("itemType", "公众号")
        .put("weappUsername", "wxid_app")
        .put("weappPath", "pages/index")
        .put("publishTime", "2026-01-01")
        .put("verifiedInfo", "认证信息")

    private fun <T> OfficialOutcome<T>.requireValue(): T {
        assertTrue("expected success but got ${failureOrNull}", this is OfficialOutcome.Success)
        return (this as OfficialOutcome.Success).value
    }
}
