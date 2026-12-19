package dev.agentwechat.litetalk.favorites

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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 下拉刷新与尾部自动加载的本地确定性测试：纯函数判定 + 状态类与真实请求入口的联动。
 * 不发网络、不开原生会话、不需要真实账号；请求入口只有合成的 JSON 回执。
 */
@RunWith(AndroidJUnit4::class)
class FavoritesAutoLoadTest {
    private val account = "wxid_favorites_autoload"

    // ---------------------------------------------------------------- 纯函数判定

    @Test fun autoLoadGuardNeedsMorePagesNoErrorNoInFlightAndAFreshCursor() {
        val ready = AutoLoadGate(
            hasMore = true, cursor = "YQ==", loading = false, error = null,
            nearEnd = true, inFlight = false, lastAutoCursor = null,
        )
        assertTrue(shouldTriggerAutoLoad(ready))
        // 三重保护：无 error、无 in-flight、lastAutoCursor != cursor。
        assertFalse(shouldTriggerAutoLoad(ready.copy(error = "读取失败")))
        assertFalse(shouldTriggerAutoLoad(ready.copy(inFlight = true)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(loading = true)))
        assertFalse(shouldTriggerAutoLoad(ready.copy(lastAutoCursor = "YQ==")))
        assertTrue(shouldTriggerAutoLoad(ready.copy(lastAutoCursor = "Yg==")))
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

    @Test fun mergeFavoriteRowsKeepsTheNewestSequenceAndRejectsStaleResurrection() {
        val older = CloudFavorite(row(1, sequence = 5))
        val newer = CloudFavorite(row(1, sequence = 6))
        val tombstone = CloudFavorite(row(1, sequence = 6, deleted = true))
        assertEquals(6L, mergeFavoriteRows(mapOf(1L to older), listOf(newer)).getValue(1L).sequence)
        assertEquals(5L, mergeFavoriteRows(mapOf(1L to older), listOf(CloudFavorite(row(1, sequence = 4)))).getValue(1L).sequence)
        // 同 sequence：新记录覆盖，除非旧记录是墓碑而新记录不是（拒绝陈旧复活）。
        assertTrue(mergeFavoriteRows(mapOf(1L to tombstone), listOf(newer)).getValue(1L).deleted)
        assertFalse(mergeFavoriteRows(mapOf(1L to older), listOf(newer)).getValue(1L).deleted)
        assertTrue(mergeFavoriteRows(mapOf(1L to older), listOf(tombstone)).getValue(1L).deleted)
        assertEquals(setOf(1L, 2L), mergeFavoriteRows(mapOf(1L to older), listOf(CloudFavorite(row(2)))).keys)
    }

    @Test fun refreshedWindowReplacesOnlyWhenTheWholeListFitsOrNothingOverlaps() {
        assertTrue(refreshedWindowReplaces(emptySet(), listOf(1L), true))
        assertFalse(refreshedWindowReplaces(setOf(1L, 2L), emptyList(), true)) // 空刷新页不清空
        assertTrue(refreshedWindowReplaces(setOf(1L, 2L), listOf(1L), false)) // 服务端说没有下一页
        assertFalse(refreshedWindowReplaces(setOf(1L, 2L), listOf(0L, 1L), true)) // 有重叠：只替换头部
        assertTrue(refreshedWindowReplaces(setOf(1L, 2L), listOf(9L, 8L), true)) // 完全没有重叠：整体替换
    }

    // ---------------------------------------------------------------- 尾部自动加载

    @Test fun autoLoadFollowsTheCursorAndNeverRepeatsAnOldOne() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        val cursors = mutableListOf<String>()
        val keys = listOf("YQ==", "Yg==", "Yw==", "ZA==")
        val call: suspend (JSONObject) -> JSONObject = { request ->
            cursors += request.getString("cursor")
            val index = cursors.size - 1
            page(keys[index], more = index < keys.lastIndex, row(index + 1L))
        }
        assertTrue(state.loadPage(scope, call))
        assertEquals("YQ==", state.nextCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals("YQ==", state.lastAutoCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals("Yg==", state.lastAutoCursor)
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        // 服务端表示没有下一页：不再自动请求。
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals(listOf("", "YQ==", "Yg==", "Yw=="), cursors)
        assertEquals(cursors.size, cursors.distinct().size)
        assertEquals(setOf(1L, 2L, 3L, 4L), state.rows.keys)
        assertFalse(state.more)
    }

    @Test fun repeatedCursorIsBlockedAndNeverRequestedAgain() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        val cursors = mutableListOf<String>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            cursors += request.getString("cursor")
            page("YQ==", true, row(1)) // 服务端把同一个游标发回来
        }
        assertTrue(state.loadPage(scope, call))
        assertTrue(state.autoLoadMore(nearEnd = true, scope, call))
        assertTrue(state.blocked)
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertEquals(listOf("", "YQ=="), cursors)
        assertEquals(setOf(1L), state.rows.keys)
    }

    @Test fun autoLoadSkipsWhileARequestIsInFlight() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = {
            calls++
            withContext(NonCancellable) { started.complete(Unit); release.await() }
            page("YQ==", true, row(1))
        }
        assertTrue(state.loadPage(scope, call))
        started.await()
        assertTrue(state.busy)
        assertFalse(state.autoLoadMore(nearEnd = true, scope, call))
        assertFalse(state.refresh(scope, call))
        assertEquals(1, calls)
        release.complete(Unit)
        yield()
        assertFalse(state.busy)
        assertEquals(1, calls)
        assertEquals("YQ==", state.nextCursor)
    }

    @Test fun failedAutoLoadKeepsRowsAndWaitsForManualRetry() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        state.loadPage(scope, { page("YQ==", true, row(1)) })
        var calls = 0
        val failing: suspend (JSONObject) -> JSONObject = {
            calls++
            JSONObject().put("kind", "error").put("error", "cancelled")
        }
        assertTrue(state.autoLoadMore(nearEnd = true, scope, failing))
        assertEquals(1, calls)
        assertNotNull(state.error)
        assertEquals("more", state.failedMode)
        assertEquals("YQ==", state.lastAutoCursor)
        assertEquals(setOf(1L), state.rows.keys) // 旧内容保留
        assertEquals(1, state.pages.size)
        // 有 error 时不再自动重试同一个游标。
        assertFalse(state.autoLoadMore(nearEnd = true, scope, failing))
        assertEquals(1, calls)

        // 人工重试仍然用同一个游标续页。
        val cursors = mutableListOf<String>()
        assertTrue(state.retry(scope, { request ->
            cursors += request.getString("cursor")
            page("Yg==", false, row(2))
        }))
        assertEquals(listOf("YQ=="), cursors)
        assertNull(state.error)
        assertNull(state.failedMode)
        assertEquals(setOf(1L, 2L), state.rows.keys)
        assertFalse(state.more)
    }

    // ---------------------------------------------------------------- 下拉刷新

    @Test fun refreshKeepsLoadedPagesAndTheOldCursor() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        val cursors = mutableListOf<String>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            cursors += request.getString("cursor")
            when (cursors.size) {
                1 -> page("YQ==", true, row(1), row(2))
                2 -> page("Yg==", true, row(3))
                3 -> page("Yw==", true, row(4), row(1)) // 下拉刷新：头部新增 4，仍与 1 重叠
                else -> page("ZA==", false, row(5))
            }
        }
        assertTrue(state.loadPage(scope, call))
        assertTrue(state.loadPage(scope, call))
        assertEquals(setOf(1L, 2L, 3L), state.rows.keys)
        assertEquals(2, state.pages.size)

        assertTrue(state.refresh(scope, call))
        assertEquals(setOf(1L, 2L, 3L, 4L), state.rows.keys) // 旧页保留、没有重复
        assertEquals(2, state.pages.size) // 续页状态不动
        assertEquals("Yg==", state.nextCursor) // 旧游标继续可用
        assertTrue(state.more)
        assertFalse(state.blocked)

        assertTrue(state.loadPage(scope, call))
        assertEquals(listOf("", "YQ==", "", "Yg=="), cursors)
        assertEquals(setOf(1L, 2L, 3L, 4L, 5L), state.rows.keys)
        assertFalse(state.more)
    }

    @Test fun refreshReplacesOnlyWhenTheServerReturnsTheWholeListAndNeverClearsOnAnEmptyPage() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        state.loadPage(scope, { page("YQ==", true, row(1), row(2)) })
        state.loadPage(scope, { page("Yg==", true, row(3)) })
        assertEquals(setOf(1L, 2L, 3L), state.rows.keys)

        // 服务端表示整份列表都在这一页：过期的尾部必须丢掉。
        assertTrue(state.refresh(scope, { page("", false, row(1)) }))
        assertEquals(setOf(1L), state.rows.keys)
        assertEquals(1, state.pages.size)
        assertFalse(state.more)
        assertEquals("", state.nextCursor)

        // 空刷新页不清空已读内容。
        val kept = FavoritesReadState(account)
        kept.loadPage(scope, { page("YQ==", true, row(1)) })
        assertTrue(kept.refresh(scope, { page("YQ==", true) }))
        assertEquals(setOf(1L), kept.rows.keys)
        assertEquals(1, kept.pages.size)
        assertEquals("YQ==", kept.nextCursor)
    }

    @Test fun refreshFailureKeepsRowsAndRetryRecovers() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        state.loadPage(scope, { page("YQ==", true, row(1)) })
        assertTrue(state.autoLoadMore(nearEnd = true, scope, { page("Yg==", true, row(2)) }))
        assertEquals(setOf(1L, 2L), state.rows.keys)
        assertEquals(2, state.pages.size)

        val cursors = mutableListOf<String>()
        assertTrue(state.refresh(scope, { request ->
            cursors += request.getString("cursor")
            throw IllegalStateException("网络中断")
        }))
        assertEquals(listOf(""), cursors)
        assertEquals(setOf(1L, 2L), state.rows.keys) // 失败不清空列表
        assertEquals(2, state.pages.size)
        assertEquals("网络中断", state.error)
        assertEquals("refresh", state.failedMode)
        assertNull(state.lastAutoCursor) // 刷新会重置自动游标

        assertTrue(state.retry(scope, { page("Yw==", true, row(4), row(1)) }))
        assertNull(state.error)
        assertNull(state.failedMode)
        assertEquals(setOf(1L, 2L, 4L), state.rows.keys)
        assertEquals(2, state.pages.size)
        assertEquals("Yg==", state.nextCursor)
    }

    @Test fun pullToRefreshKeepsOldRowsWhileInFlight() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Dispatchers.Unconfined)
        val state = FavoritesReadState(account)
        state.loadPage(scope, { page("YQ==", true, row(1)) })
        val release = CompletableDeferred<Unit>()
        assertTrue(state.refresh(scope, {
            withContext(NonCancellable) { release.await() }
            page("Yw==", true, row(4), row(1))
        }))
        assertTrue(state.refreshing)
        assertEquals(setOf(1L), state.rows.keys) // 刷新中旧内容原样保留
        release.complete(Unit)
        yield()
        assertFalse(state.refreshing)
        assertEquals(setOf(1L, 4L), state.rows.keys)
    }

    // ---------------------------------------------------------------- 合成回执

    // ---------------------------------------------------------------- 管理动作（修改文字 / 标签 / 删除）

    @Test fun tagListAcceptsCommaSeparatedUniqueLabels() {
        assertEquals(listOf("工作", "重要"), validFavoriteTagList("工作，重要"))
        assertEquals(listOf("work", "home"), validFavoriteTagList("work, home"))
        assertEquals(emptyList<String>(), validFavoriteTagList("   "))
        assertTrue(validFavoriteTags(""))
    }

    @Test fun tagListRejectsTooManyEmptyTooLongDuplicateAndControlCharacters() {
        val thirteen = (1..13).joinToString("，") { "t$it" }
        assertFalse(validFavoriteTags(thirteen))
        assertTrue(validFavoriteTags((1..12).joinToString("，") { "t$it" }))
        // 80 字节以内合法，81 字节越界；每个标签都必须非空。
        assertTrue(validFavoriteTags("啊".repeat(26)))          // 78 字节
        assertFalse(validFavoriteTags("啊".repeat(27)))         // 81 字节
        assertTrue(validFavoriteTags("a，b"))
        assertFalse(validFavoriteTags("a，a"))
        assertFalse(validFavoriteTags("a\u0001b"))
    }

    @Test fun mutationSendsAFreshHexOperationAndReportsTheOutcome() = runBlocking {
        val state = FavoritesReadState(account)
        val sent = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            sent += request
            if (request.optString("action") == "cloud_favorite_detail") {
                detailReply()
            } else {
                JSONObject().put("kind", "cloud_favorite_write").put("account", account)
                    .put("cloudFavoriteWrite", JSONObject().put("outcome", "accepted").put("id", JSONObject.NULL))
            }
        }
        state.loadDetail(CoroutineScope(Dispatchers.Unconfined), call, 7)
        assertNotNull(state.detail)
        val command = JSONObject().put("kind", "delete").put("id", 7).put("sequence", 1)
        state.mutate(CoroutineScope(Dispatchers.Unconfined), command, call)
        val write = sent.last { it.optString("action") == "cloud_favorite_write" }
        val operation = write.getJSONObject("command").getString("operation")
        assertEquals(32, operation.length)
        assertTrue(operation.all { it in "0123456789abcdef" })
        assertTrue(state.notice?.contains("云端已确认保存") == true)
        assertNull(state.error)
        // 写入后必须重读详情，用户才能看到服务端版本号。
        assertTrue(sent.count { it.optString("action") == "cloud_favorite_detail" } >= 2)
    }

    @Test fun mutationRejectsAMismatchedReplyAndReloadsAnyway() = runBlocking {
        val state = FavoritesReadState(account)
        var details = 0
        val call: suspend (JSONObject) -> JSONObject = { request ->
            if (request.optString("action") == "cloud_favorite_detail") {
                details++
                detailReply()
            } else {
                JSONObject().put("kind", "cloud_favorite_write").put("account", "someone_else")
                    .put("cloudFavoriteWrite", JSONObject().put("outcome", "accepted"))
            }
        }
        state.loadDetail(CoroutineScope(Dispatchers.Unconfined), call, 7)
        state.mutate(CoroutineScope(Dispatchers.Unconfined), JSONObject().put("kind", "delete"), call)
        assertNotNull(state.error)
        assertNull(state.notice)
        assertEquals(2, details)
    }

    private fun detailReply() = JSONObject()
        .put("kind", "cloud_favorite_detail").put("account", account)
        .put(
            "cloudFavoriteDetail",
            JSONObject().put("id", 7).put("sequence", 1).put("deleted", false)
                .put("title", "标题").put("body", "正文").put("editableText", true)
                .put("editableLink", false).put("tags", JSONArray(listOf("工作")))
                .put("rich", JSONObject().put("link", JSONObject.NULL)),
        )

    private fun row(id: Long = 1, sequence: Long = 1, deleted: Boolean = false) = JSONObject()
        .put("id", id).put("sequence", sequence).put("type", 1).put("updated", 1)
        .put("deleted", deleted).put("title", if (deleted) "" else "标题")
        .put("preview", if (deleted) "" else "正文")

    private fun page(key: String, more: Boolean = true, vararg rows: JSONObject) = JSONObject()
        .put("kind", "cloud_favorites_page").put("account", account)
        .put("cloudFavoritesPage", JSONObject().put("key", key).put("more", more)
            .put("changes", JSONArray(rows.toList())))
}
