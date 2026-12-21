package dev.agentwechat.litetalk.official

import dev.agentwechat.litetalk.i18n.AppLocale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 面板状态编排（OfficialAccountsState / OfficialDetailState）的宿主单测。
 *
 * 用一个记录请求的假 call 驱动，断言三件事：发出的请求形状（action / feature / params 键）、
 * 回执分支（成功 / 空 / error 码 / 字段缺失）落到状态上的结果、以及翻页与关注的状态收敛。
 */
class OfficialPanelStateTest {
    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    // ------------------------------------------------------------------ 假 call

    private class FakeCall(private val handler: (JSONObject) -> JSONObject) {
        val recorded = mutableListOf<JSONObject>()

        suspend operator fun invoke(request: JSONObject): JSONObject {
            recorded.add(request)
            return handler(request)
        }

        fun actionCount(action: String): Int = recorded.count { it.optString("action") == action }

        fun featureCount(feature: String): Int = recorded.count {
            it.optString("action") == OfficialRequests.ACTION_MOBILE_FEATURE &&
                it.optString("feature") == feature
        }

        fun paramsAt(index: Int): JSONObject = recorded[index].getJSONObject("params")

        fun peersAt(index: Int): List<String> = peersOf(recorded[index])
    }

    private fun hubState(fake: FakeCall) = OfficialAccountsState(call = { request -> fake(request) })

    private fun detailState(
        fake: FakeCall,
        username: String = "gh_a",
        fallbackTitle: String = "列表标题",
    ) = OfficialDetailState(
        call = { request -> fake(request) },
        username = username,
        fallbackTitle = fallbackTitle,
    )

    // ------------------------------------------------------------------ 回执夹具

    private fun featureReply(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun errorReply(code: String): JSONObject =
        JSONObject().put("kind", "error").put("error", code)

    private fun directoryReply(
        contacts: Int,
        rooms: Int,
        more: Boolean,
        identities: List<String>,
    ): JSONObject = JSONObject()
        .put("kind", "directory")
        .put(
            "directory",
            JSONObject()
                .put("contacts", contacts)
                .put("rooms", rooms)
                .put("more", more)
                .put("identities", JSONArray(identities)),
        )

    private fun namesReply(rows: List<JSONObject>): JSONObject =
        JSONObject().put("kind", "directory_names").put("directoryNames", JSONArray(rows))

    private fun contact(id: String, businessKind: String, displayName: String = id): JSONObject =
        JSONObject().put("id", id).put("displayName", displayName).put("businessKind", businessKind)

    private fun article(
        title: String,
        url: String,
        createTime: Long,
        showType: Int = 0,
    ): JSONObject = JSONObject()
        .put("title", title)
        .put("contentUrl", url)
        .put("createTime", createTime)
        .put("itemShowType", showType)

    private fun profileReply(
        username: String,
        nickname: String? = null,
        serviceType: Int = 0,
        isSubscribed: Boolean = false,
        articles: List<JSONObject> = emptyList(),
        nextOffsetBase64: String? = null,
        hasMore: Boolean = false,
        signature: String? = null,
        region: String? = null,
    ): JSONObject {
        val profile = JSONObject()
            .put("username", username)
            .put("isSubscribed", isSubscribed)
            .put("hasMore", hasMore)
            .put("articles", JSONArray(articles))
            .put("serviceType", serviceType)
        if (nickname != null) profile.put("nickname", nickname)
        if (nextOffsetBase64 != null) profile.put("nextOffsetBase64", nextOffsetBase64)
        if (signature != null) profile.put("signature", signature)
        if (region != null) profile.put("region", region)
        return featureReply(JSONObject().put("bizProfile", profile))
    }

    private fun searchItem(title: String, url: String, bizUsername: String): JSONObject =
        JSONObject().put("title", title).put("url", url).put("bizUsername", bizUsername)

    private fun searchReply(
        items: List<JSONObject>,
        hasMore: Boolean = false,
        nextOffset: Int? = null,
    ): JSONObject {
        val web = JSONObject().put("items", JSONArray(items)).put("hasMore", hasMore)
        if (nextOffset != null) web.put("nextOffset", nextOffset)
        return featureReply(JSONObject().put("webSearch", web))
    }

    private fun followReply(isSubscribed: Boolean?): JSONObject {
        val follow = JSONObject().put("username", "gh_x")
        if (isSubscribed != null) follow.put("isSubscribed", isSubscribed)
        return featureReply(JSONObject().put("bizFollow", follow))
    }

    private fun listenReply(
        ok: Boolean,
        fallbackTts: Boolean = false,
        audioUrl: String? = null,
        title: String? = null,
    ): JSONObject {
        val listen = JSONObject().put("ok", ok).put("fallbackTts", fallbackTts)
        if (audioUrl != null) listen.put("audioUrl", audioUrl)
        if (title != null) listen.put("title", title)
        return featureReply(JSONObject().put("bizListenArticle", listen).put("ok", ok))
    }

    // ------------------------------------------------------------------ 通讯录（directory / directory_names）

    @Test
    fun refreshDirectoryGroupsBusinessAccounts() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> if (request.getInt("contacts") == 0) {
                        directoryReply(2, 0, true, listOf("gh_a", "gh_b", "wxid_person", "gh_c"))
                    } else {
                        directoryReply(2, 0, false, listOf("gh_d"))
                    }
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(
                        peersOf(request).map { id ->
                            contact(id, if (id == "gh_a") "service" else "official")
                        },
                    )
                    else -> errorReply("unexpected")
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()

            assertFalse(state.directoryBusy)
            assertNull(state.directoryError)
            assertEquals(2, fake.actionCount(OfficialRequests.ACTION_DIRECTORY))
            assertEquals(2, fake.actionCount(OfficialRequests.ACTION_DIRECTORY_NAMES))
            assertEquals(listOf("gh_a", "gh_b"), fake.peersAt(2))
            assertEquals(listOf("gh_c", "gh_d"), fake.peersAt(3))
            assertEquals(listOf("gh_a"), state.lists.service.map { it.id })
            assertEquals(listOf("gh_b", "gh_c", "gh_d"), state.lists.subscription.map { it.id })
            assertEquals(1, state.accountsFor(OfficialHubMode.SERVICE).size)
            assertEquals(3, state.accountsFor(OfficialHubMode.SUBSCRIPTION).size)
            assertTrue(state.accountsFor(OfficialHubMode.FEED).isEmpty())
            assertTrue(state.isFollowed("gh_b"))
            assertFalse(state.isFollowed("gh_zzz"))
            assertFalse(state.isFollowBusy("gh_b"))
        }
    }

    @Test
    fun refreshDirectoryStopsOnFailure() {
        runBlocking {
            val fake = FakeCall { errorReply("busy") }
            val state = hubState(fake)
            state.refreshDirectory()

            assertEquals("微信账号正忙，请稍后重试。", state.directoryError)
            assertFalse(state.directoryBusy)
            assertTrue(state.accounts.isEmpty())
            assertEquals(1, fake.recorded.size)
        }
    }

    @Test
    fun refreshDirectoryStopsOnRepeatedCursor() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(0, 0, true, listOf("gh_a"))
                    else -> namesReply(listOf(contact("gh_a", "official")))
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()

            assertEquals(2, fake.actionCount(OfficialRequests.ACTION_DIRECTORY))
            assertEquals(1, fake.actionCount(OfficialRequests.ACTION_DIRECTORY_NAMES))
            assertNull(state.directoryError)
            assertEquals(listOf("gh_a"), state.accounts.map { it.id })
        }
    }

    @Test
    fun refreshDirectoryReportsNameBatchFailure() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a", "gh_b"))
                    else -> errorReply("invalid_state")
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()

            assertEquals("微信账号尚未就绪，请稍后重试。", state.directoryError)
            assertTrue(state.accounts.isEmpty())
            assertFalse(state.directoryBusy)
        }
    }

    // ------------------------------------------------------------------ 订阅号更新流

    @Test
    fun loadFeedAggregatesSubscriptionArticles() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a", "gh_b", "gh_s"))
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(
                        peersOf(request).map { id ->
                            contact(id, if (id == "gh_s") "service" else "official")
                        },
                    )
                    else -> when (request.getString("feature")) {
                        OfficialRequests.FEATURE_PROFILE -> when (request.getJSONObject("params").getString("biz_username")) {
                            "gh_a" -> profileReply(
                                "gh_a",
                                nickname = "甲号",
                                articles = listOf(
                                    article("A1", "https://x/a1", 100L),
                                    article("A2", "https://x/a2", 300L),
                                ),
                            )
                            "gh_b" -> profileReply(
                                "gh_b",
                                nickname = "乙号",
                                articles = listOf(
                                    article("B1", "https://x/b1", 200L),
                                    article("重复", "https://x/a1", 400L),
                                ),
                            )
                            else -> errorReply("unexpected")
                        }
                        else -> errorReply("unexpected")
                    }
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()
            state.loadFeed()

            val profileRequests = fake.recorded.filter {
                it.optString("feature") == OfficialRequests.FEATURE_PROFILE
            }
            assertEquals(2, profileRequests.size)
            profileRequests.forEach {
                assertEquals(OfficialFeed.PAGE_SIZE, it.getJSONObject("params").getInt("page_size"))
            }
            assertTrue(state.feedLoaded)
            assertFalse(state.feedBusy)
            assertNull(state.feedError)
            assertEquals(listOf("A2", "B1", "A1"), state.feedEntries.map { it.article.title })
            assertEquals("A2", state.latestByAccount["gh_a"]?.article?.title)
            assertEquals("B1", state.latestByAccount["gh_b"]?.article?.title)
            assertEquals(2, state.latestByAccount.size)

            state.onQueryChange("A2")
            assertEquals(listOf("A2"), state.filteredFeed.map { it.article.title })
            state.onQueryChange("")

            val before = fake.recorded.size
            state.loadFeed()
            assertEquals(before, fake.recorded.size)
            state.loadFeed(force = true)
            assertEquals(before + 2, fake.recorded.size)
        }
    }

    @Test
    fun loadFeedWithoutSubscriptionsReportsEmpty() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_s"))
                    else -> namesReply(listOf(contact("gh_s", "service")))
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()
            state.loadFeed()

            assertTrue(state.feedLoaded)
            assertTrue(state.feedEntries.isEmpty())
            assertEquals("暂无已关注的订阅号。", state.feedError)
            assertEquals(0, fake.featureCount(OfficialRequests.FEATURE_PROFILE))
            assertFalse(state.feedBusy)
        }
    }

    @Test
    fun loadFeedUsesLastFailureTextWhenEveryProfileFails() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a"))
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(listOf(contact("gh_a", "official")))
                    else -> errorReply("busy")
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()
            state.loadFeed()

            assertTrue(state.feedEntries.isEmpty())
            assertTrue(state.feedLoaded)
            assertEquals("微信账号正忙，请稍后重试。", state.feedError)
        }
    }

    @Test
    fun loadFeedKeepsEntriesWhenOnlyOneProfileFails() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a", "gh_b"))
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(
                        peersOf(request).map { id -> contact(id, "official") },
                    )
                    else -> if (request.getJSONObject("params").getString("biz_username") == "gh_a") {
                        profileReply("gh_a", articles = listOf(article("A1", "https://x/a1", 100L)))
                    } else {
                        errorReply("busy")
                    }
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()
            state.loadFeed()

            assertEquals(listOf("A1"), state.feedEntries.map { it.article.title })
            assertNull(state.feedError)
        }
    }

    @Test
    fun loadFeedReportsEmptyWhenAccountsHaveNoArticles() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a"))
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(listOf(contact("gh_a", "official")))
                    else -> profileReply("gh_a")
                }
            }
            val state = hubState(fake)
            state.refreshDirectory()
            state.loadFeed()

            assertTrue(state.feedEntries.isEmpty())
            assertEquals("暂未获取到订阅号近期推送文章。", state.feedError)
        }
    }

    // ------------------------------------------------------------------ 搜索

    @Test
    fun searchLoadsFirstPageThenAppendsWithoutDuplicates() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.getJSONObject("params").getInt("offset")) {
                    0 -> searchReply(
                        listOf(
                            searchItem("甲", "https://x/1", "gh_a"),
                            searchItem("乙", "https://x/2", "gh_b"),
                        ),
                        hasMore = true,
                        nextOffset = 20,
                    )
                    20 -> searchReply(
                        listOf(
                            searchItem("乙", "https://x/2", "gh_b"),
                            searchItem("丙", "https://x/3", "gh_c"),
                        ),
                    )
                    else -> errorReply("unexpected")
                }
            }
            val state = hubState(fake)
            state.onQueryChange("  公众号  ")
            state.search(0)

            assertEquals(OfficialRequests.FEATURE_SEARCH, fake.recorded[0].getString("feature"))
            assertEquals("公众号", fake.paramsAt(0).getString("query"))
            assertEquals(0, fake.paramsAt(0).getInt("offset"))
            assertTrue(state.submitted)
            assertFalse(state.searching)
            assertNull(state.searchError)
            assertEquals(listOf("甲", "乙"), state.searchItems.map { it.title })
            assertTrue(state.canLoadMoreSearch)
            assertEquals(20, state.nextSearchOffset)

            state.loadMoreSearchResults()
            assertEquals(20, fake.paramsAt(1).getInt("offset"))
            assertEquals(listOf("甲", "乙", "丙"), state.searchItems.map { it.title })
            assertFalse(state.canLoadMoreSearch)
            assertFalse(state.loadingMore)
            assertEquals(2, fake.recorded.size)
        }
    }

    @Test
    fun searchFailureOnFirstPageClearsResults() {
        runBlocking {
            var first = true
            val fake = FakeCall {
                if (first) {
                    first = false
                    searchReply(listOf(searchItem("甲", "https://x/1", "gh_a")))
                } else {
                    errorReply("busy")
                }
            }
            val state = hubState(fake)
            state.onQueryChange("公众号")
            state.search(0)
            assertEquals(1, state.searchItems.size)

            state.onQueryChange("服务号")
            assertFalse(state.submitted)
            state.search(0)
            assertTrue(state.searchItems.isEmpty())
            assertEquals("微信账号正忙，请稍后重试。", state.searchError)
            assertTrue(state.submitted)
            assertFalse(state.searching)
        }
    }

    @Test
    fun searchIgnoresBlankQueryAndCapsInput() {
        runBlocking {
            val fake = FakeCall { errorReply("unexpected") }
            val state = hubState(fake)
            state.onQueryChange("   ")
            state.search(0)
            state.loadMoreSearchResults()
            assertTrue(fake.recorded.isEmpty())
            assertFalse(state.submitted)

            state.onQueryChange("x".repeat(600))
            assertEquals(OfficialAccountsState.MAX_QUERY_LENGTH, state.query.length)
            state.selectMode(OfficialHubMode.SEARCH)
            assertEquals(OfficialHubMode.SEARCH, state.mode)
        }
    }

    // ------------------------------------------------------------------ 关注

    @Test
    fun followAddsAccountAndRefreshesNames() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY_NAMES ->
                        namesReply(listOf(contact("gh_x", "official", "新号")))
                    else -> followReply(true)
                }
            }
            val state = hubState(fake)
            state.follow("gh_x", true)

            assertEquals(OfficialRequests.FEATURE_FOLLOW, fake.recorded[0].getString("feature"))
            assertEquals("gh_x", fake.paramsAt(0).getString("biz_username"))
            assertTrue(fake.paramsAt(0).getBoolean("follow"))
            assertTrue("gh_x" in state.followed)
            assertEquals("已关注", state.followNotice)
            assertNull(state.followError)
            assertTrue(state.followPending.isEmpty())
            assertEquals(1, fake.actionCount(OfficialRequests.ACTION_DIRECTORY_NAMES))
            assertEquals(listOf("gh_x"), state.accounts.map { it.id })
            assertEquals("新号", state.accounts.first().title)
            assertTrue(state.isFollowed("gh_x"))

            state.dismissFollowNotice()
            assertNull(state.followNotice)
            assertNull(state.followError)
        }
    }

    @Test
    fun followFailureKeepsStateAndSendsNoNameRequest() {
        runBlocking {
            val fake = FakeCall { errorReply("busy") }
            val state = hubState(fake)
            state.follow("gh_x", true)

            assertEquals("微信账号正忙，请稍后重试。", state.followError)
            assertNull(state.followNotice)
            assertTrue(state.followed.isEmpty())
            assertTrue(state.accounts.isEmpty())
            assertTrue(state.followPending.isEmpty())
            assertEquals(1, fake.recorded.size)
        }
    }

    @Test
    fun followFallsBackToRequestedWhenReplyOmitsFlag() {
        runBlocking {
            var replyFlag: Boolean? = null
            val fake = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY_NAMES ->
                        namesReply(listOf(contact("gh_x", "official", "新号")))
                    else -> followReply(replyFlag)
                }
            }
            val state = hubState(fake)
            state.follow("gh_x", true)
            assertTrue("gh_x" in state.followed)
            assertEquals("已关注", state.followNotice)

            replyFlag = false
            state.follow("gh_x", false)
            assertFalse(fake.paramsAt(2).getBoolean("follow"))
            assertFalse("gh_x" in state.followed)
            assertEquals("已取消关注", state.followNotice)
            assertTrue(state.followPending.isEmpty())
        }
    }

    @Test
    fun followIgnoresBlankUsername() {
        runBlocking {
            val fake = FakeCall { errorReply("unexpected") }
            val state = hubState(fake)
            state.follow("   ", true)
            assertTrue(fake.recorded.isEmpty())
            assertTrue(state.followPending.isEmpty())
        }
    }

    // ------------------------------------------------------------------ 资料页

    @Test
    fun detailLoadSendsFirstPageAndDerivesDisplay() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.getString("feature")) {
                    OfficialRequests.FEATURE_PROFILE -> profileReply(
                        username = "gh_a",
                        nickname = "测试号",
                        serviceType = 1,
                        isSubscribed = true,
                        articles = listOf(
                            article("A1", "https://x/a1", 100L),
                            article("贴图", "https://x/s1", 200L, showType = 8),
                        ),
                        nextOffsetBase64 = "cursor-1",
                        hasMore = true,
                        signature = "签名",
                        region = "广东 深圳",
                    )
                    else -> errorReply("unexpected")
                }
            }
            val detail = detailState(fake)
            assertEquals("列表标题", detail.title)
            detail.load()

            assertEquals(OfficialRequests.FEATURE_PROFILE, fake.recorded[0].getString("feature"))
            assertEquals("gh_a", fake.paramsAt(0).getString("biz_username"))
            assertEquals(OfficialRequests.DEFAULT_PROFILE_PAGE_SIZE, fake.paramsAt(0).getInt("page_size"))
            assertFalse(fake.paramsAt(0).has("offset_base64"))
            assertFalse(detail.busy)
            assertNull(detail.error)
            assertEquals("测试号", detail.title)
            assertTrue(detail.isServiceAccount)
            assertEquals("签名", detail.signature)
            assertEquals("广东 深圳", detail.region)
            assertTrue(detail.follow.subscribed)
            assertEquals(2, detail.articles.size)
            assertTrue(detail.canLoadMore)
        }
    }

    @Test
    fun detailLoadMoreAppendsWithCursor() {
        runBlocking {
            val fake = FakeCall { request ->
                val params = request.getJSONObject("params")
                if (params.has("offset_base64")) {
                    profileReply(
                        "gh_a",
                        articles = listOf(article("A2", "https://x/a2", 200L)),
                        hasMore = false,
                    )
                } else {
                    profileReply(
                        "gh_a",
                        nickname = "测试号",
                        articles = listOf(article("A1", "https://x/a1", 100L)),
                        nextOffsetBase64 = "cursor-1",
                        hasMore = true,
                    )
                }
            }
            val detail = detailState(fake)
            detail.load()
            detail.loadMore()

            assertEquals(2, fake.recorded.size)
            assertEquals("cursor-1", fake.paramsAt(1).getString("offset_base64"))
            assertEquals(listOf("A1", "A2"), detail.page?.articles?.map { it.title })
            assertEquals("测试号", detail.title)
            assertFalse(detail.canLoadMore)
            assertFalse(detail.loadingMore)

            detail.loadMore()
            assertEquals(2, fake.recorded.size)
        }
    }

    @Test
    fun detailLoadMoreSkipsWhenCursorIsMissing() {
        runBlocking {
            val fake = FakeCall {
                profileReply("gh_a", articles = listOf(article("A1", "https://x/a1", 100L)), hasMore = true)
            }
            val detail = detailState(fake)
            detail.load()
            assertFalse(detail.canLoadMore)
            detail.loadMore()
            assertEquals(1, fake.recorded.size)
        }
    }

    @Test
    fun detailLoadMoreFailureKeepsLoadedPage() {
        runBlocking {
            val fake = FakeCall { request ->
                if (request.getJSONObject("params").has("offset_base64")) {
                    errorReply("busy")
                } else {
                    profileReply(
                        "gh_a",
                        nickname = "测试号",
                        articles = listOf(article("A1", "https://x/a1", 100L)),
                        nextOffsetBase64 = "cursor-1",
                        hasMore = true,
                    )
                }
            }
            val detail = detailState(fake)
            detail.load()
            detail.loadMore()

            assertEquals("微信账号正忙，请稍后重试。", detail.error)
            assertEquals(1, detail.page?.articles?.size)
            assertFalse(detail.loadingMore)
            assertTrue(detail.canLoadMore)
        }
    }

    @Test
    fun detailTabsFilterArticlesAndGroup() {
        runBlocking {
            val fake = FakeCall {
                profileReply(
                    "gh_a",
                    nickname = "测试号",
                    articles = listOf(
                        article("A1", "https://x/a1", 100L),
                        article("贴图", "https://x/s1", 200L, showType = 8),
                    ),
                )
            }
            val detail = detailState(fake)
            detail.load()
            assertEquals(2, detail.articles.size)
            assertEquals(2, detail.groups.size)
            assertEquals("A1", detail.groups.first().articles.first().title)

            detail.selectTab(OfficialArticleTab.STICKER)
            assertEquals(listOf("贴图"), detail.articles.map { it.title })
            detail.selectTab(OfficialArticleTab.ARTICLE)
            assertEquals(listOf("A1"), detail.articles.map { it.title })
            detail.selectTab(OfficialArticleTab.ALL)
            assertEquals(2, detail.articles.size)
        }
    }

    @Test
    fun detailLoadFailureShowsTextAndKeepsFallbackTitle() {
        runBlocking {
            val fake = FakeCall { errorReply("invalid_state") }
            val detail = detailState(fake)
            detail.load()

            assertEquals("微信账号尚未就绪，请稍后重试。", detail.error)
            assertNull(detail.page)
            assertFalse(detail.busy)
            assertEquals("列表标题", detail.title)
            assertTrue(detail.articles.isEmpty())
            assertFalse(detail.canLoadMore)
        }
    }

    @Test
    fun detailToggleFollowUsesReplyThenReloadsProfile() {
        runBlocking {
            val fake = FakeCall { request ->
                when (request.getString("feature")) {
                    OfficialRequests.FEATURE_FOLLOW -> followReply(true)
                    else -> profileReply(
                        "gh_a",
                        nickname = "测试号",
                        isSubscribed = true,
                        articles = listOf(article("A1", "https://x/a1", 100L)),
                    )
                }
            }
            val detail = detailState(fake)
            detail.toggleFollow(true)

            assertEquals(OfficialRequests.FEATURE_FOLLOW, fake.recorded[0].getString("feature"))
            assertEquals("gh_a", fake.paramsAt(0).getString("biz_username"))
            assertTrue(fake.paramsAt(0).getBoolean("follow"))
            assertTrue(detail.follow.subscribed)
            assertEquals(OfficialFollowNotice.FOLLOWED, detail.follow.notice)
            assertFalse(detail.follow.pending)
            assertNull(detail.follow.failure)
            assertEquals(OfficialRequests.FEATURE_PROFILE, fake.recorded[1].getString("feature"))
            assertEquals(1, fake.paramsAt(1).getInt("page_size"))
            assertEquals(1, detail.page?.articles?.size)

            detail.dismissFollowMessages()
            assertNull(detail.follow.notice)
        }
    }

    @Test
    fun detailToggleFollowFailureKeepsSubscription() {
        runBlocking {
            var followFails = false
            val fake = FakeCall { request ->
                when (request.getString("feature")) {
                    OfficialRequests.FEATURE_FOLLOW -> if (followFails) {
                        errorReply("busy")
                    } else {
                        followReply(true)
                    }
                    else -> profileReply(
                        "gh_a",
                        nickname = "测试号",
                        isSubscribed = true,
                        articles = listOf(article("A1", "https://x/a1", 100L)),
                    )
                }
            }
            val detail = detailState(fake)
            detail.load()
            assertTrue(detail.follow.subscribed)

            followFails = true
            detail.toggleFollow(false)
            assertEquals(1, fake.featureCount(OfficialRequests.FEATURE_FOLLOW))
            assertTrue(detail.follow.subscribed)
            assertFalse(detail.follow.pending)
            assertEquals("busy", detail.follow.failure?.code)
            assertNull(detail.follow.notice)
            assertEquals(1, fake.featureCount(OfficialRequests.FEATURE_PROFILE))
        }
    }

    @Test
    fun detailListenRecordsPhaseWithoutPlayback() {
        runBlocking {
            var reply: JSONObject = listenReply(
                ok = true,
                audioUrl = "https://audio/x.mp3",
                title = "标题",
            )
            val fake = FakeCall { reply }
            val detail = detailState(fake)
            detail.requestListen("https://x/a1")

            assertEquals(OfficialRequests.FEATURE_LISTEN_ARTICLE, fake.recorded[0].getString("feature"))
            assertEquals("https://x/a1", fake.paramsAt(0).getString("url"))
            assertEquals(OfficialListenPhase.READY, detail.listen.phase)
            assertEquals("https://audio/x.mp3", detail.listen.audioUrl)
            assertEquals("标题", detail.listen.title)

            reply = listenReply(ok = true, fallbackTts = true)
            detail.requestListen("https://x/a2")
            assertEquals(OfficialListenPhase.FALLBACK_TTS, detail.listen.phase)

            reply = listenReply(ok = false)
            detail.requestListen("https://x/a3")
            assertEquals(OfficialListenPhase.FAILED, detail.listen.phase)
            assertEquals(OfficialOutcome.CODE_LISTEN_UNAVAILABLE, detail.listen.failure?.code)

            reply = errorReply("busy")
            detail.requestListen("https://x/a4")
            assertEquals(OfficialListenPhase.FAILED, detail.listen.phase)
            assertEquals("busy", detail.listen.failure?.code)
            assertEquals(4, fake.recorded.size)
        }
    }

    @Test
    fun unexpectedExceptionsBecomeFriendlyTexts() {
        runBlocking {
            val directoryOk = FakeCall { request ->
                when (request.optString("action")) {
                    OfficialRequests.ACTION_DIRECTORY -> directoryReply(1, 0, false, listOf("gh_a"))
                    OfficialRequests.ACTION_DIRECTORY_NAMES -> namesReply(listOf(contact("gh_a", "official")))
                    else -> throw IllegalStateException("boom")
                }
            }
            val hub = hubState(directoryOk)
            hub.refreshDirectory()
            hub.loadFeed()
            assertEquals("聚合订阅号更新失败，请稍后重试。", hub.feedError)
            assertFalse(hub.feedBusy)

            val broken = FakeCall { throw IllegalStateException("boom") }
            val hubBroken = hubState(broken)
            hubBroken.refreshDirectory()
            assertEquals("读取公众号列表失败，请稍后重试。", hubBroken.directoryError)

            val searchBroken = hubState(FakeCall { throw IllegalStateException("boom") })
            searchBroken.onQueryChange("公众号")
            searchBroken.search(0)
            assertEquals("搜索失败，请稍后重试。", searchBroken.searchError)
            assertTrue(searchBroken.searchItems.isEmpty())

            val followBroken = hubState(FakeCall { throw IllegalStateException("boom") })
            followBroken.follow("gh_x", true)
            assertEquals("关注操作失败，请稍后重试。", followBroken.followError)
            assertTrue(followBroken.followPending.isEmpty())

            val detailBroken = detailState(FakeCall { throw IllegalStateException("boom") })
            detailBroken.load()
            assertEquals("加载公众号资料失败，请稍后重试。", detailBroken.error)
            detailBroken.requestListen("https://x/a1")
            assertEquals(OfficialListenPhase.FAILED, detailBroken.listen.phase)
            assertEquals(OfficialOutcome.CODE_CALL_FAILED, detailBroken.listen.failure?.code)
        }
    }
}

/** 取出 directory_names 请求里的 peers 列表。 */
private fun peersOf(request: JSONObject): List<String> {
    val peers = request.getJSONArray("peers")
    return (0 until peers.length()).map { peers.getString(it) }
}

