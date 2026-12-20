package dev.agentwechat.litetalk.moments

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 下拉刷新与尾部自动加载的本地确定性测试：纯函数判定 + 状态类与真实请求入口的联动。
 * 不发网络、不开原生会话、不需要真实账号；请求入口只有合成的 JSON 回执。
 */
@RunWith(AndroidJUnit4::class)
class MomentsAutoLoadTest {
    private val account = "wxid_autoload"

    // ---------------------------------------------------------------- 纯函数判定

    @Test fun autoLoadGuardNeedsMorePagesNoErrorNoInFlightAndAFreshCursor() {
        val ready = AutoLoadGate(
            hasMore = true, cursor = "20", loading = false, error = null,
            nearEnd = true, inFlight = false, lastAutoCursor = null,
        )
        assertTrue(shouldTriggerAutoLoad(ready))
        // 三重保护：无 error、无 in-flight、lastAutoCursor != cursor。
        assertFalse(shouldTriggerAutoLoad(ready.copy(error = "读取失败")))
        assertFalse(shouldTriggerAutoLoad(ready.copy(inFlight = true)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(loading = true)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(lastAutoCursor = "20")))
        assertTrue(shouldTriggerAutoLoad(ready.copy(lastAutoCursor = "30")))
        // 另外还要真的滚到了接近末尾、确实还有下一页、并且有可用游标。
        assertFalse(shouldTriggerAutoLoad(ready.copy(nearEnd = false)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(hasMore = false)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(cursor = "")))
    }

    @Test fun nearListEndUsesAnItemCountPrefetchWindow() {
        assertFalse(isNearListEnd(-1, 0))
        assertFalse(isNearListEnd(5, 20))
        assertFalse(isNearListEnd(15, 20))
        assertTrue(isNearListEnd(16, 20))
        assertTrue(isNearListEnd(19, 20))
        assertTrue(isNearListEnd(0, 1))
        assertFalse(isNearListEnd(0, 20, prefetchItems = 0))
        assertTrue(isNearListEnd(19, 20, prefetchItems = 0))
    }

    @Test fun refreshMergeKeepsLoadedPagesAndNeverDuplicatesAnId() {
        val merged = mergeRefreshedPage(
            existing = listOf("40", "30", "20"),
            incoming = listOf("50", "40"),
            id = { it },
            existingNext = "20",
            incomingNext = "30",
        )
        assertEquals(listOf("50", "40", "30", "20"), merged.items)
        assertEquals("20", merged.next) // 保留了旧页，所以继续沿用旧游标
        assertTrue(merged.keptTail)

        // 旧尾部里已经出现在刷新页的条目不会重复出现。
        val deduped = mergeRefreshedPage(
            existing = listOf("40", "30", "20"),
            incoming = listOf("50", "40", "30"),
            id = { it },
            existingNext = "20",
            incomingNext = "30",
        )
        assertEquals(listOf("50", "40", "30", "20"), deduped.items)
        assertTrue(deduped.keptTail)
    }

    @Test fun refreshMergeReplacesWhenWindowsDoNotOverlapOrServerHasNoNextPage() {
        val replaced = mergeRefreshedPage(listOf("40", "30"), listOf("90", "80"), { it }, "30", "70")
        assertEquals(listOf("90", "80"), replaced.items)
        assertEquals("70", replaced.next)
        assertFalse(replaced.keptTail)

        val complete = mergeRefreshedPage(listOf("40", "30", "20"), listOf("40", "30"), { it }, "20", null)
        assertEquals(listOf("40", "30"), complete.items)
        assertNull(complete.next)
        assertFalse(complete.keptTail)

        val empty = mergeRefreshedPage(listOf("40"), emptyList<String>(), { it }, "40", "30")
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.keptTail)

        val first = mergeRefreshedPage(emptyList<String>(), listOf("40"), { it }, null, "30")
        assertEquals(listOf("40"), first.items)
        assertFalse(first.keptTail)
    }

    // ---------------------------------------------------------------- 首页列表

    @Test fun feedAutoLoadNeverRepeatsTheSameCursor() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsReadState(account)
        val modes = mutableListOf<String>()
        // 窗口没有变化：最旧的一条仍然是 20，所以游标没有推进。
        val call: suspend (JSONObject) -> JSONObject = { request ->
            modes += request.getString("mode")
            feed(post("30"), post("20"), more = true)
        }
        assertTrue(state.loadFeed(scope, call, "refresh"))
        assertEquals("20", state.autoCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals("20", state.lastAutoCursor)
        // 同一个游标不会被自动请求第二次。
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals(listOf("refresh", "more"), modes)
    }

    @Test fun feedAutoLoadContinuesWhenTheWindowGrows() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsReadState(account)
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = {
            calls++
            val window = if (calls == 1) listOf("30", "20") else listOf("30", "20", "10")
            feed(*window.map(::post).toTypedArray(), more = true)
        }
        state.loadFeed(scope, call, "refresh")
        assertEquals("20", state.autoCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        // 服务端窗口变长后游标变成 10，可以继续自动加载；旧游标 20 不会被重发。
        assertEquals("10", state.autoCursor)
        assertEquals("20", state.lastAutoCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals("10", state.lastAutoCursor)
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals(3, calls)
    }

    @Test fun autoLoadSkipsWhileARequestIsInFlight() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsReadState(account)
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = {
            calls++
            withContext(NonCancellable) { release.await() }
            feed(post("30"), post("20"), more = true)
        }
        assertTrue(state.loadFeed(scope, call, "refresh"))
        assertTrue(state.busy)
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertFalse(state.refresh(scope, call))
        assertEquals(1, calls)
        release.complete(Unit)
        yield()
        assertFalse(state.busy)
        assertEquals(1, calls)
    }

    @Test fun failedAutoLoadKeepsOldPostsAndWaitsForManualRetry() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsReadState(account)
        state.loadFeed(scope, { feed(post("30"), post("20"), more = true) }, "refresh")
        var calls = 0
        val failing: suspend (JSONObject) -> JSONObject = {
            calls++
            JSONObject().put("kind", "error").put("error", "cancelled")
        }
        assertTrue(state.autoLoadMore(nearEnd = true, scope, failing))
        assertEquals(1, calls)
        assertNotNull(state.error)
        assertEquals("more", state.failedMode)
        assertTrue(state.needsRefresh)
        assertEquals(listOf("30", "20"), state.snapshot?.posts?.map { it.id })
        // 有 error 时不再自动重试同一个游标。
        assertFalse(state.autoLoadMore(nearEnd = true, scope, failing))
        assertEquals(1, calls)

        val modes = mutableListOf<String>()
        assertTrue(state.retry(scope, { request ->
            modes += request.getString("mode")
            feed(post("30"), post("20"), post("10"), more = false)
        }))
        assertEquals(listOf("force_refresh"), modes)
        assertNull(state.error)
        assertFalse(state.needsRefresh)
        assertEquals(listOf("30", "20", "10"), state.snapshot?.posts?.map { it.id })
    }

    @Test fun pullToRefreshKeepsOldContentWhileInFlightAndOnFailure() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = MomentsReadState(account)
        state.loadFeed(scope, { feed(post("30"), post("20"), more = true) }, "refresh")
        val before = state.snapshot

        val release = CompletableDeferred<Unit>()
        assertTrue(state.refresh(scope, {
            withContext(NonCancellable) { release.await() }
            feed(post("30"), post("20"), post("10"), more = true)
        }))
        assertTrue(state.refreshing)
        assertSame(before, state.snapshot) // 刷新中旧内容原样保留
        release.complete(Unit)
        yield()
        assertFalse(state.refreshing)
        assertEquals(listOf("30", "20", "10"), state.snapshot?.posts?.map { it.id })

        val kept = state.snapshot
        assertTrue(state.refresh(scope, { throw IllegalStateException("网络中断") }))
        assertSame(kept, state.snapshot) // 失败不清空列表
        assertEquals("网络中断", state.error)
        assertEquals("force_refresh", state.failedMode) // 朋友圈沿用协议 mode 记录失败来源
        assertTrue(state.needsRefresh)

        assertTrue(state.retry(scope, { feed(post("40"), post("30"), more = false) }))
        assertNull(state.error)
        assertFalse(state.needsRefresh)
        assertEquals(listOf("40", "30"), state.snapshot?.posts?.map { it.id })
    }

    // ---------------------------------------------------------------- 作者页

    @Test fun authorRefreshKeepsOlderPagesAndTheOldCursor() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val author = MomentsAuthorState(account, "wxid_author", "作者")
        val cursors = mutableListOf<String>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            cursors += request.get("maxId").toString()
            when (cursors.size) {
                1 -> authorPage("30", post("40"))
                2 -> authorPage("20", post("30"))
                3 -> authorPage("30", post("50"), post("40")) // 刷新：头部新增 50，仍与 40 重叠
                else -> authorPage("10", post("20"))
            }
        }
        assertTrue(author.load(scope, call))
        assertTrue(author.load(scope, call, append = true))
        assertEquals(listOf("40", "30"), author.posts.map { it.id })

        assertTrue(author.load(scope, call)) // 下拉刷新
        assertEquals(listOf("50", "40", "30"), author.posts.map { it.id }) // 旧页保留且不重复
        assertEquals("20", author.autoCursor) // 旧游标继续可用
        assertTrue(author.more)
        assertFalse(author.blocked)

        assertTrue(author.load(scope, call, append = true))
        assertEquals(listOf("50", "40", "30", "20"), author.posts.map { it.id })
        assertEquals(listOf("0", "30", "0", "20"), cursors)
    }

    @Test fun authorAutoLoadUsesItsOwnCursorAndFeedRefreshCannotTouchIt() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val feedState = MomentsReadState(account)
        val author = MomentsAuthorState(account, "wxid_author", "作者")
        feedState.loadFeed(scope, { feed(post("30"), post("20"), more = true) }, "refresh")

        val requests = mutableListOf<JSONObject>()
        val authorCall: suspend (JSONObject) -> JSONObject = { request ->
            requests += request
            when (requests.size) {
                1 -> authorPage("30", post("40"))
                else -> authorPage("20", post("30"))
            }
        }
        assertTrue(author.load(scope, authorCall))

        // 首页刷新不会改动作者页的 next/md5 游标。
        feedState.refresh(scope, { feed(post("30"), post("20"), post("10"), more = true) })
        assertEquals("30", author.autoCursor)
        assertTrue(author.autoLoadMore(nearEnd = true, scope, authorCall))
        assertEquals(listOf("40", "30"), author.posts.map { it.id })
        assertEquals("20", author.autoCursor)
        // 首页自己的游标也没有被作者页的读取影响。
        assertEquals("10", feedState.autoCursor)
        assertEquals(listOf("0", "30"), requests.map { it.get("maxId").toString() })
        assertEquals(listOf("", ""), requests.map { it.getString("md5") })
    }

    @Test fun authorAutoLoadStopsAfterARepeatedCursorAndRefreshRecovers() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val author = MomentsAuthorState(account, "wxid_author", "作者")
        assertTrue(author.load(scope, { authorPage("30", post("40")) }))
        // 服务端把同一个游标又发回来：续页被阻断，错误行等待人工重试。
        assertTrue(author.autoLoadMore(nearEnd = true, scope, { authorPage("30", post("30")) }))
        assertTrue(author.blocked)
        assertNotNull(author.error)
        assertEquals("more", author.failedMode)
        assertEquals(listOf("40"), author.posts.map { it.id })
        var calls = 0
        assertFalse(author.autoLoadMore(nearEnd = true, scope, { calls++; authorPage("20", post("20")) }))
        assertEquals(0, calls)

        assertTrue(author.load(scope, { authorPage("20", post("50")) }))
        assertFalse(author.blocked)
        assertNull(author.error)
        assertEquals(listOf("50"), author.posts.map { it.id })
        assertEquals("20", author.autoCursor)
    }

    // ---------------------------------------------------------------- 合成回执

    private fun post(id: String): JSONObject = JSONObject()
        .put("id", id).put("publisher", "wxid_author").put("nickname", "")
        .put("created_at", 1700000000L).put("content", "真实正文").put("media_count", 0)
        .put("media", JSONArray()).put("media_issue", JSONObject.NULL).put("share", JSONObject.NULL)
        .put("liked", JSONObject.NULL).put("like_count", JSONObject.NULL).put("comment_count", JSONObject.NULL)
        .put("likes", JSONArray()).put("comments", JSONArray()).put("version", "a".repeat(64))

    private fun feed(vararg posts: JSONObject, more: Boolean = true): JSONObject = JSONObject()
        .put("kind", "moments_snapshot")
        .put("moments", JSONObject().put("account", account).put("posts", JSONArray(posts.toList()))
            .put("canLoadMore", more).put("limited", false))

    private fun authorPage(next: String, vararg posts: JSONObject, more: Boolean = true): JSONObject =
        JSONObject().put("kind", "moments_user_page").put("account", account).put("username", "wxid_author")
            .put("momentsUserPage", JSONObject().put("username", "wxid_author").put("posts", JSONArray(posts.toList()))
                .put("canLoadMore", more).put("nextMaxId", next).put("md5", "fixture-md5")
                .put("retTips", JSONObject.NULL).put("unchanged", false))
}
