package dev.agentwechat.litetalk.search

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/*
 * GlobalSearchController 的宿主单测：用假的 call 队列驱动状态机，
 * 覆盖首页/翻页请求参数、历史落盘、朋友圈游标与过滤、失败只在首页外露、
 * 建议与热搜、空结果标记。全程纯 JVM，不碰 Android 框架。
 */

private const val NOW_SECONDS = 1_800_000_000L

class GlobalSearchControllerTest {
    @Test
    fun firstPageCarriesCategoryOffsetAndRemembersHistory() = runBlocking {
        val controller = GlobalSearchController()
        val queue = CallQueue(webSearch(items = listOf(article("甲")), nextOffset = 10, hasMore = true))
        controller.query = " 天气 "
        var persisted: List<String> = emptyList()
        var searchingWhilePersisting = false

        controller.search(
            call = queue::invoke,
            offset = 0,
            nowSeconds = NOW_SECONDS,
            persistHistory = {
                persisted = it
                searchingWhilePersisting = controller.searching
            },
        )

        assertEquals(1, queue.recorded.size)
        val params = queue.params(0)
        assertEquals("天气", params.getString("query"))
        assertEquals("all", params.getString("category"))
        assertEquals(0, params.getInt("offset"))
        assertFalse(params.has("cursor"))
        assertEquals("mobile_feature", queue.recorded[0].getString("action"))
        assertEquals("global_web_search", queue.recorded[0].getString("feature"))

        assertEquals(listOf("天气"), persisted)
        assertTrue(searchingWhilePersisting)
        assertEquals(listOf("天气"), controller.history)
        assertTrue(controller.hasSubmitted)
        assertFalse(controller.searching)
        assertFalse(controller.loadingMore)
        assertEquals(1, controller.results.size)
        assertEquals("甲", controller.results[0].title)
        assertEquals(10, controller.nextOffset)
        assertTrue(controller.hasMore)
        assertNull(controller.failureCode)
        assertFalse(controller.emptyOutcome)
    }

    @Test
    fun momentsPagingCarriesTheSessionCursorFromThePreviousReply() = runBlocking {
        val controller = GlobalSearchController()
        controller.selectVertical(SearchVertical.MOMENTS)
        controller.query = "动态"
        val queue = CallQueue(
            webSearch(items = listOf(momentItem("f1")), cursor = "abc="),
            webSearch(items = listOf(momentItem("f2")), cursor = "def="),
        )

        controller.search(queue::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        assertEquals("abc=", controller.momentsCursor)
        assertEquals(10, controller.nextOffset)

        controller.search(queue::invoke, offset = controller.nextOffset, nowSeconds = NOW_SECONDS)
        assertEquals("abc=", queue.params(1).getString("cursor"))
        assertEquals(10, queue.params(1).getInt("offset"))
        assertEquals("moments", queue.params(1).getString("category"))
        assertEquals(listOf("f1", "f2"), controller.results.map { it.snsFeedId })
        assertEquals("def=", controller.momentsCursor)
    }

    @Test
    fun nonMomentsVerticalNeverSendsCursor() = runBlocking {
        val controller = GlobalSearchController()
        controller.selectVertical(SearchVertical.ARTICLES)
        controller.query = "文章"
        val queue = CallQueue(webSearch(cursor = "abc="), webSearch())

        controller.search(queue::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        controller.search(queue::invoke, offset = 10, nowSeconds = NOW_SECONDS)

        assertFalse(queue.params(1).has("cursor"))
        assertNull(controller.momentsCursor)
        assertEquals(10, queue.params(1).getInt("offset"))
    }

    @Test
    fun momentsResultsAreFilteredAndSorted() = runBlocking {
        val controller = GlobalSearchController()
        controller.selectVertical(SearchVertical.MOMENTS)
        controller.query = "动态"
        val queue = CallQueue(
            webSearch(
                items = listOf(
                    momentItem("f2", NOW_SECONDS - 100),
                    article("混入的文章"),
                    momentItem("f1", NOW_SECONDS - 60),
                ),
            ),
        )

        controller.search(queue::invoke, offset = 0, nowSeconds = NOW_SECONDS)

        assertEquals(listOf("f1", "f2"), controller.results.map { it.snsFeedId })
    }

    @Test
    fun onlyFirstPageFailuresSurface() = runBlocking {
        val controller = GlobalSearchController()
        controller.query = "天气"
        val queue = CallQueue(webSearch(items = listOf(article("甲")), nextOffset = 10), errorReply("busy"))

        controller.search(queue::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        controller.search(queue::invoke, offset = 10, nowSeconds = NOW_SECONDS)

        assertNull(controller.failureCode)
        assertEquals(1, controller.results.size)

        val failing = GlobalSearchController()
        failing.query = "天气"
        failing.search(CallQueue(errorReply("busy"))::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        assertEquals("busy", failing.failureCode)
        assertNull(failing.failureDetail)
        assertTrue(failing.failed)
        assertTrue(failing.results.isEmpty())
    }

    @Test
    fun transportErrorsBecomeUnreachable() = runBlocking {
        val controller = GlobalSearchController()
        controller.query = "天气"

        controller.search({ throw IllegalStateException("boom") }, offset = 0, nowSeconds = NOW_SECONDS)

        assertEquals("unreachable", controller.failureCode)
        assertEquals("boom", controller.failureDetail)
        assertFalse(controller.searching)
        assertFalse(controller.loadingMore)
    }

    @Test
    fun emptyOutcomeIsFlaggedOnlyWhenNothingComesBack() = runBlocking {
        val empty = GlobalSearchController()
        empty.query = "没有结果"
        empty.search(CallQueue(webSearch())::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        assertTrue(empty.emptyOutcome)
        assertTrue(empty.results.isEmpty())
        assertNull(empty.failureCode)

        val withRelated = GlobalSearchController()
        withRelated.query = "天气"
        withRelated.search(
            CallQueue(webSearch(relatedQueries = listOf("天气预报")))::invoke,
            offset = 0,
            nowSeconds = NOW_SECONDS,
        )
        assertFalse(withRelated.emptyOutcome)
        assertEquals(listOf("天气预报"), withRelated.relatedQueries)

        // 换一个词重新搜到结果后，空结果标记要被清掉。
        empty.search(CallQueue(webSearch(items = listOf(article("有结果"))))::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        assertFalse(empty.emptyOutcome)
    }

    @Test
    fun suggestFillsSuggestionsAndInstantResultsOnlyWhileEmpty() = runBlocking {
        val controller = GlobalSearchController()
        controller.query = "天气"

        val first = CallQueue(webSearch(items = listOf(article("直达")), suggestions = listOf("天气之子")))
        controller.suggest(first::invoke)
        assertEquals(listOf("天气之子"), controller.suggestions)
        assertEquals(listOf("直达"), controller.results.map { it.title })
        assertEquals("suggest", first.params(0).getString("category"))
        assertFalse(first.params(0).has("cursor"))

        val second = CallQueue(webSearch(items = listOf(article("另一条")), suggestions = listOf("天气预报")))
        controller.suggest(second::invoke)
        assertEquals(listOf("天气预报"), controller.suggestions)
        assertEquals(listOf("直达"), controller.results.map { it.title })

        controller.selectVertical(SearchVertical.OFFICIAL_ACCOUNTS)
        val scoped = CallQueue(webSearch())
        controller.suggest(scoped::invoke)
        assertEquals("suggest:officialAccounts", scoped.params(0).getString("category"))

        controller.hasSubmitted = true
        val skipped = CallQueue(webSearch())
        controller.suggest(skipped::invoke)
        assertEquals(0, skipped.recorded.size)
    }

    @Test
    fun guideOnlyOverwritesHotWordsWithNonEmptyLists() = runBlocking {
        val controller = GlobalSearchController()
        val first = CallQueue(webSearch(suggestions = listOf("热搜1", "热搜2")))

        controller.loadGuide(first::invoke)
        assertEquals(listOf("热搜1", "热搜2"), controller.hotWords)
        assertFalse(controller.loadingGuide)
        assertEquals("guide", first.params(0).getString("category"))
        assertEquals("", first.params(0).getString("query"))

        val second = CallQueue(webSearch())
        controller.loadGuide(second::invoke)
        assertEquals(listOf("热搜1", "热搜2"), controller.hotWords)
    }

    @Test
    fun historyEditsArePersisted() {
        val controller = GlobalSearchController()
        controller.history = listOf("a", "b")
        var saved: List<String> = emptyList()

        controller.removeHistory("a") { saved = it }
        assertEquals(listOf("b"), saved)
        assertEquals(listOf("b"), controller.history)

        controller.clearHistory { saved = it }
        assertEquals(emptyList<String>(), saved)
        assertTrue(controller.history.isEmpty())
    }

    @Test
    fun queryChangesResetSubmittedState() = runBlocking {
        val controller = GlobalSearchController()
        controller.query = "天气"
        controller.search(CallQueue(webSearch(items = listOf(article("甲"))))::invoke, offset = 0, nowSeconds = NOW_SECONDS)
        assertTrue(controller.hasSubmitted)

        controller.onQueryChange("天气预")
        assertFalse(controller.hasSubmitted)
        assertEquals(1, controller.results.size)

        controller.onQueryChange("   ")
        assertFalse(controller.hasSubmitted)
        assertTrue(controller.results.isEmpty())
        assertTrue(controller.suggestions.isEmpty())

        controller.submitTerm("  新闻  ")
        assertEquals("新闻", controller.query)
        assertEquals("新闻", controller.trimmedQuery)
    }

    @Test
    fun blankQueryDoesNotSearch() = runBlocking {
        val controller = GlobalSearchController()
        controller.query = "   "
        val queue = CallQueue(webSearch())

        controller.search(queue::invoke, offset = 0, nowSeconds = NOW_SECONDS)

        assertEquals(0, queue.recorded.size)
        assertFalse(controller.hasSubmitted)
    }

    private fun webSearch(
        items: List<JSONObject> = emptyList(),
        suggestions: List<String> = emptyList(),
        relatedQueries: List<String> = emptyList(),
        nextOffset: Int? = null,
        hasMore: Boolean? = null,
        cursor: String? = null,
    ): JSONObject {
        val page = JSONObject().put("items", JSONArray(items))
        if (suggestions.isNotEmpty()) page.put("suggestions", JSONArray(suggestions))
        if (relatedQueries.isNotEmpty()) page.put("relatedQueries", JSONArray(relatedQueries))
        if (nextOffset != null) page.put("nextOffset", nextOffset)
        if (hasMore != null) page.put("hasMore", hasMore)
        if (cursor != null) page.put("sessionBufferBase64", cursor)
        return JSONObject()
            .put("kind", "mobileFeature")
            .put("mobileFeature", JSONObject().put("webSearch", page))
    }

    private fun errorReply(code: String): JSONObject = JSONObject().put("kind", "error").put("error", code)

    private fun article(title: String): JSONObject = JSONObject()
        .put("title", title)
        .put("summary", "摘要")
        .put("url", "https://mp.weixin.qq.com/s/$title")
        .put("source", "来源")
        .put("category", "articles")
        .put("itemType", "article")

    private fun momentItem(feed: String, createTime: Long = NOW_SECONDS - 60): JSONObject = JSONObject()
        .put("title", "动态$feed")
        .put("summary", "内容$feed")
        .put("category", "moments")
        .put("itemType", "moments")
        .put("snsFeedId", feed)
        .put("snsCreateTime", createTime)
}

/** 按顺序发放回执并记录每次请求的假 call。 */
private class CallQueue(vararg replies: JSONObject) {
    private val pending = ArrayDeque(replies.toList())
    val recorded = ArrayList<JSONObject>()

    suspend fun invoke(payload: JSONObject): JSONObject {
        recorded.add(JSONObject(payload.toString()))
        return pending.removeFirstOrNull() ?: JSONObject().put("kind", "error").put("error", "no_reply")
    }

    fun params(index: Int): JSONObject = recorded[index].getJSONObject("params")
}