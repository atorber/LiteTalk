package dev.agentwechat.litetalk.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 翻页、聚合与过滤的纯逻辑测试。 */
class OfficialPagingTest {
    @Test
    fun profileFirstPageUsesProfileArticlesAndCursor() {
        val profile = profile(nickname = "测试号", articles = listOf(article("一", 100)), next = "cursor-1", hasMore = true)
        val page = OfficialProfilePager.first(profile)
        assertEquals(listOf("一"), page.articles.map { it.title })
        assertEquals("cursor-1", page.nextOffsetBase64)
        assertTrue(page.hasMore)
        assertTrue(page.canLoadMore)
    }

    @Test
    fun profileAppendKeepsExistingFieldsAndAppendsArticles() {
        val first = OfficialProfilePager.first(
            profile(nickname = "旧昵称", signature = null, articles = listOf(article("一", 100)), next = "cursor-1", hasMore = true),
        )
        val second = OfficialProfilePager.append(
            first,
            profile(
                nickname = "新昵称",
                signature = "签名",
                articles = listOf(article("二", 90)),
                next = "cursor-2",
                hasMore = false,
                menuButtons = listOf(OfficialMenuButton(1, "菜单", "k", "v")),
            ),
        )
        assertEquals("旧昵称", second.profile.nickname)
        assertEquals("签名", second.profile.signature)
        assertEquals(listOf("一", "二"), second.articles.map { it.title })
        assertEquals(1, second.profile.menuButtons.size)
        assertEquals("cursor-2", second.nextOffsetBase64)
        assertFalse(second.hasMore)
        assertFalse(second.canLoadMore)
    }

    @Test
    fun profileAppendTakesNewCursorAndHasMore() {
        val first = OfficialProfilePager.first(profile(articles = emptyList(), next = "cursor-1", hasMore = true))
        val second = OfficialProfilePager.append(first, profile(articles = emptyList(), next = null, hasMore = true))
        assertNull(second.nextOffsetBase64)
        assertTrue(second.hasMore)
        assertFalse(second.canLoadMore)
        val third = OfficialProfilePager.append(
            second,
            profile(articles = emptyList(), next = "   ", hasMore = false),
        )
        assertFalse(third.canLoadMore)
    }

    @Test
    fun groupKeyPrefersGroupIdThenMinute() {
        assertEquals(77L, OfficialProfilePager.groupKey(article("一", createTime = 1_700_000_123, groupId = 77)))
        assertEquals(1_700_000_123L / 60L, OfficialProfilePager.groupKey(article("一", createTime = 1_700_000_123)))
        assertEquals(0L, OfficialProfilePager.groupKey(article("一")))
    }

    @Test
    fun groupKeepsFirstSeenOrder() {
        val groups = OfficialProfilePager.group(
            listOf(
                article("A1", 300, groupId = 2),
                article("B1", 200, groupId = 1),
                article("A2", 290, groupId = 2),
                article("C1", 100, groupId = 3),
            ),
        )
        assertEquals(listOf(2L, 1L, 3L), groups.map { it.key })
        assertEquals(listOf("A1", "A2"), groups.first().articles.map { it.title })
        assertEquals(listOf("B1"), groups[1].articles.map { it.title })
        assertTrue(OfficialProfilePager.group(emptyList()).isEmpty())
    }

    @Test
    fun visibleFiltersStickerArticles() {
        val articles = listOf(
            article("贴图", 100, itemShowType = 8),
            article("文章", 90),
            article("图文", 80, itemShowType = 0),
        )
        assertEquals(3, OfficialProfilePager.visible(articles, OfficialArticleTab.ALL).size)
        assertEquals(listOf("贴图"), OfficialProfilePager.visible(articles, OfficialArticleTab.STICKER).map { it.title })
        assertEquals(listOf("文章", "图文"), OfficialProfilePager.visible(articles, OfficialArticleTab.ARTICLE).map { it.title })
    }

    @Test
    fun searchFirstPageUsesNextOffsetOrDefault() {
        val withOffset = OfficialSearchPager.first(webSearch(listOf(item("a")), nextOffset = 30, hasMore = true))
        assertEquals(listOf("a"), withOffset.items.map { it.id })
        assertEquals(30, withOffset.nextOffset)
        assertTrue(withOffset.hasMore)
        val withoutOffset = OfficialSearchPager.first(webSearch(listOf(item("a"))))
        assertEquals(OfficialSearchPager.DEFAULT_PAGE_SIZE, withoutOffset.nextOffset)
        assertFalse(withoutOffset.hasMore)
        assertTrue(OfficialSearchPager.first(webSearch(emptyList())).items.isEmpty())
    }

    @Test
    fun searchAppendDedupesByIdAndKeepsOrder() {
        val current = listOf(item("a"), item("b"))
        val appended = OfficialSearchPager.append(
            current,
            webSearch(listOf(item("b"), item("c"), item("c")), nextOffset = 20, hasMore = true),
            requestedOffset = 10,
        )
        assertEquals(listOf("a", "b", "c"), appended.items.map { it.id })
        assertEquals(20, appended.nextOffset)
        assertTrue(appended.hasMore)
    }

    @Test
    fun searchAppendFallsBackToRequestedOffsetPlusTen() {
        val appended = OfficialSearchPager.append(
            listOf(item("a")),
            webSearch(listOf(item("b"))),
            requestedOffset = 10,
        )
        assertEquals(listOf("a", "b"), appended.items.map { it.id })
        assertEquals(20, appended.nextOffset)
        assertFalse(appended.hasMore)
    }

    @Test
    fun feedAccountsLimitedToFifteen() {
        val accounts = (1..20).map { OfficialAccount("gh_$it", "账号$it", OfficialAccountKind.SUBSCRIPTION) }
        assertEquals(15, OfficialFeed.feedAccounts(accounts).size)
        assertEquals("gh_1", OfficialFeed.feedAccounts(accounts).first().id)
        assertEquals(15, OfficialFeed.ACCOUNT_LIMIT)
        assertTrue(OfficialFeed.feedAccounts(emptyList()).isEmpty())
    }

    @Test
    fun feedBatchesChunkByConcurrency() {
        val accounts = (1..9).map { OfficialAccount("gh_$it", "账号$it", OfficialAccountKind.SUBSCRIPTION) }
        val batches = OfficialFeed.batches(accounts)
        assertEquals(listOf(4, 4, 1), batches.map { it.size })
        assertEquals(4, OfficialFeed.CONCURRENCY)
        assertTrue(OfficialFeed.batches(emptyList()).isEmpty())
    }

    @Test
    fun entriesOfUsesProfileNicknameAndBrandIcon() {
        val account = OfficialAccount("gh_a", "通讯录名", OfficialAccountKind.SUBSCRIPTION)
        val entries = OfficialFeed.entriesOf(
            account,
            profile(
                nickname = "资料昵称",
                brandIconUrl = "https://cdn/icon.png",
                articles = listOf(article("一", 100), article("二", 90)),
            ),
        )
        assertEquals(2, entries.size)
        assertEquals("gh_a", entries.first().account)
        assertEquals("资料昵称", entries.first().accountTitle)
        assertEquals("https://cdn/icon.png", entries.first().brandIconUrl)
        assertEquals("一", entries.first().article.title)
        assertEquals("https://mp.weixin.qq.com/s/一", entries.first().key)
        val withoutNickname = OfficialFeed.entriesOf(account, profile(articles = listOf(article("一", 100))))
        assertEquals("gh_a", withoutNickname.first().accountTitle)
        assertTrue(OfficialFeed.entriesOf(account, profile(articles = emptyList())).isEmpty())
    }

    @Test
    fun mergeDedupesAndSortsByTimeDescending() {
        val existing = listOf(entry("gh_a", "一", 100))
        val incoming = listOf(
            entry("gh_a", "一", 100),
            entry("gh_b", "二", 200),
            entry("gh_c", "三", 50),
        )
        val merged = OfficialFeed.merge(existing, incoming)
        assertEquals(listOf("二", "一", "三"), merged.map { it.article.title })
        assertEquals("gh_a", merged[1].account)
        assertTrue(OfficialFeed.merge(emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun filterMatchesTitleAccountAndDigest() {
        val entries = listOf(
            entry("gh_a", "标题甲", 100, digest = "摘要乙"),
            entry("gh_b", "标题乙", 90, digest = "别的"),
        )
        assertEquals(listOf("标题甲"), OfficialFeed.filter(entries, " 标题甲 ").map { it.article.title })
        assertEquals(listOf("标题甲"), OfficialFeed.filter(entries, "摘要乙").map { it.article.title })
        assertEquals(listOf("标题乙"), OfficialFeed.filter(entries, "GH_B").map { it.article.title })
        assertEquals(entries, OfficialFeed.filter(entries, ""))
        assertTrue(OfficialFeed.filter(entries, "没有").isEmpty())
    }

    @Test
    fun latestByAccountKeepsFirstPerAccount() {
        val entries = listOf(
            entry("gh_a", "最新", 300),
            entry("gh_b", "B 最新", 200),
            entry("gh_a", "旧", 100),
        )
        val latest = OfficialFeed.latestByAccount(entries)
        assertEquals(listOf("gh_a", "gh_b"), latest.keys.toList())
        assertEquals("最新", latest.getValue("gh_a").article.title)
        assertEquals("B 最新", latest.getValue("gh_b").article.title)
        assertTrue(OfficialFeed.latestByAccount(emptyList()).isEmpty())
    }

    private fun article(
        title: String,
        createTime: Long = 0L,
        groupId: Long = 0L,
        itemShowType: Int = 0,
    ) = OfficialArticle(
        title = title,
        digest = "",
        contentUrl = "https://mp.weixin.qq.com/s/$title",
        createTime = createTime,
        groupId = groupId,
        itemShowType = itemShowType,
    )

    private fun profile(
        nickname: String? = null,
        brandIconUrl: String? = null,
        signature: String? = null,
        articles: List<OfficialArticle> = emptyList(),
        next: String? = null,
        hasMore: Boolean = false,
        menuButtons: List<OfficialMenuButton> = emptyList(),
    ) = OfficialProfile(
        username = "gh_a",
        nickname = nickname,
        brandIconUrl = brandIconUrl,
        signature = signature,
        articles = articles,
        menuButtons = menuButtons,
        nextOffsetBase64 = next,
        hasMore = hasMore,
    )

    private fun item(id: String) = OfficialSearchItem(
        id = id,
        title = "标题$id",
        summary = "",
        url = "https://example.com/$id",
        source = "来源",
        category = "officialAccounts",
    )

    private fun webSearch(
        items: List<OfficialSearchItem>,
        nextOffset: Int? = null,
        hasMore: Boolean = false,
    ) = OfficialWebSearch(items = items, nextOffset = nextOffset, hasMore = hasMore)

    private fun entry(
        account: String,
        title: String,
        createTime: Long,
        digest: String = "",
    ) = OfficialFeedArticle(
        account = account,
        accountTitle = "账号 $account",
        brandIconUrl = null,
        article = article(title, createTime).copy(digest = digest),
    )
}
