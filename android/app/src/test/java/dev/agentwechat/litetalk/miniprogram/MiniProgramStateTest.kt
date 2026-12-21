package dev.agentwechat.litetalk.miniprogram

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态机与请求编排宿主单测：列表 / 搜索 / 历史 / 建议 / 本地过滤 / 启动轮询，
 * 用记录请求的假 call 驱动，断言发出的请求形状与回执落到状态上的结果。
 */
class MiniProgramStateTest {
    private class FakeCall(private val handler: suspend (JSONObject) -> JSONObject) {
        val recorded = mutableListOf<JSONObject>()

        suspend operator fun invoke(request: JSONObject): JSONObject {
            recorded.add(request)
            return handler(request)
        }

        fun of(action: String): List<JSONObject> = recorded.filter { it.optString("action") == action }
    }

    private fun usageItem(
        username: String = "gh_demo@app",
        appId: String = "wx1",
        nickname: String = "示例",
        iconUrl: String = "https://cdn.example.com/i.png",
        versionType: Int = 0,
    ): JSONObject = JSONObject()
        .put("username", username)
        .put("appId", appId)
        .put("updateTime", 1700000000L)
        .put("versionType", versionType)
        .put("appVersion", 3)
        .put("isStar", false)
        .put("nickname", nickname)
        .put("iconUrl", iconUrl)

    private fun searchItem(appId: String, nickname: String = "示例"): JSONObject = JSONObject()
        .put("appId", appId)
        .put("username", "gh_$appId@app")
        .put("nickname", nickname)
        .put("description", "简介")
        .put("category", "工具")
        .put("sourceTag", "wechat")

    private fun usageReply(
        starred: JSONArray = JSONArray(),
        recent: JSONArray = JSONArray(),
        account: String = "wxid_self",
    ): JSONObject = JSONObject()
        .put("kind", MiniProgramReplyKind.USAGE_LIST)
        .put("account", account)
        .put("starred", starred)
        .put("recent", recent)

    private fun searchReply(
        items: JSONArray,
        searchId: String = "sid-1",
        nextOffset: Int = 2,
        hasMore: Boolean = true,
    ): JSONObject = JSONObject()
        .put("kind", MiniProgramReplyKind.SEARCH)
        .put("search_results", items)
        .put("search_id", searchId)
        .put("next_offset", nextOffset)
        .put("has_more", hasMore)

    private fun launchReply(): JSONObject = JSONObject()
        .put("kind", MiniProgramReplyKind.LAUNCH)
        .put("account", "wxid_self")
        .put("sessionId", "sess-1")
        .put("bootUrl", "wxapp://wx1/__boot__.html")
        .put("launchInfo", JSONObject().put("appId", "wx1").put("webUrl", "https://example.com/web"))
        .put("metadata", JSONObject().put("appId", "wx1").put("nickname", "示例"))
        .put("appConfig", JSONObject())

    private fun progressReply(stage: String = "download"): JSONObject = JSONObject()
        .put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
        .put("progress", JSONObject().put("stage", stage).put("message", "正在下载"))

    // ------------------------------------------------------------------ 列表状态机

    @Test
    fun usageStateTransitions() {
        val state = MiniProgramUsageState()
        assertEquals(MiniProgramLoadPhase.INITIAL, state.phase)
        assertTrue(state.isEmpty)
        state.beginLoad()
        assertEquals(MiniProgramLoadPhase.LOADING, state.phase)
        state.apply(
            MiniProgramUsageListOutcome.Loaded(
                starred = listOf(
                    MiniProgramUsageItem(
                        username = "gh_star@app",
                        appId = "wx_star",
                        nickname = "星标",
                        iconUrl = "https://i/star.png",
                    ),
                ),
                recent = listOf(
                    MiniProgramUsageItem(
                        username = "gh_recent@app",
                        appId = "wx_recent",
                        nickname = "最近",
                        iconUrl = "https://i/recent.png",
                    ),
                ),
            ),
        )
        assertEquals(MiniProgramLoadPhase.READY, state.phase)
        assertEquals(1, state.starred.size)
        assertEquals(1, state.recent.size)
        assertEquals(2, state.all.size)
        assertNull(state.failure)
        assertTrue(state.pendingMetadata.isEmpty())
        state.beginLoad()
        assertEquals(MiniProgramLoadPhase.LOADING, state.phase)
        assertEquals(1, state.starred.size)
        state.apply(MiniProgramUsageListOutcome.Rejected(MiniProgramFailure(code = "busy")))
        assertEquals(MiniProgramLoadPhase.FAILED, state.phase)
        assertEquals("busy", state.failure?.code)
        // 失败不清空旧数据，界面可以继续展示。
        assertEquals(1, state.starred.size)
    }

    @Test
    fun usageStateDeduplicatesAllAndTracksPendingMetadata() {
        val state = MiniProgramUsageState()
        val shared = MiniProgramUsageItem(username = "gh_same@app", versionType = 0, nickname = "同一条")
        state.apply(MiniProgramUsageListOutcome.Loaded(listOf(shared), listOf(shared)))
        assertEquals(1, state.all.size)
        val bare = MiniProgramUsageItem(username = "gh_bare@app")
        state.apply(MiniProgramUsageListOutcome.Loaded(listOf(bare), emptyList()))
        assertEquals(1, state.pendingMetadata.size)
        assertTrue(state.pendingMetadata.first().needsMetadata)
    }

    @Test
    fun usageStateApplyMetadataFillsMissingFieldsOnly() {
        val state = MiniProgramUsageState()
        val bare = MiniProgramUsageItem(username = "gh_bare@app")
        val named = MiniProgramUsageItem(username = "gh_named@app", appId = "wx2", nickname = "已有昵称")
        state.apply(MiniProgramUsageListOutcome.Loaded(listOf(bare, named), emptyList()))
        assertEquals(2, state.pendingMetadata.size)
        val filled = state.applyMetadata(
            listOf(
                MiniProgramMetadata(appId = "wx1", username = "gh_bare@app", nickname = "补上的昵称", iconUrl = "https://i"),
                MiniProgramMetadata(appId = "wx2", username = "gh_named@app", nickname = "不该覆盖", iconUrl = "https://j"),
            ),
        )
        assertEquals(2, filled)
        assertEquals("wx1", state.starred[0].appId)
        assertEquals("补上的昵称", state.starred[0].nickname)
        assertEquals("https://i", state.starred[0].iconUrl)
        assertEquals("已有昵称", state.starred[1].nickname)
        assertEquals("https://j", state.starred[1].iconUrl)
        assertTrue(state.pendingMetadata.isEmpty())
        assertEquals(0, state.applyMetadata(emptyList()))
    }

    // ------------------------------------------------------------------ 搜索状态机

    @Test
    fun searchStateFirstPageThenLoadMore() {
        val state = MiniProgramSearchState()
        assertEquals(MiniProgramSearchPhase.IDLE, state.phase)
        assertNull(state.requestOrNull())
        state.beginSearch("  demo  ", "sess-1")
        assertEquals(MiniProgramSearchPhase.SEARCHING, state.phase)
        assertEquals("demo", state.query)
        assertEquals("sess-1", state.sessionId)
        val first = state.requestOrNull()!!
        assertEquals(MiniProgramAction.SEARCH, first.getString("action"))
        assertEquals("demo", first.getString("query"))
        assertEquals(0, first.getInt("offset"))
        assertEquals("", first.getString("search_id"))
        assertEquals("sess-1", first.getString("session_id"))

        assertTrue(
            state.apply(
                MiniProgramSearchOutcome.Page(
                    items = listOf(MiniProgramSearchItem(appId = "wx1"), MiniProgramSearchItem(appId = "wx2")),
                    searchId = "sid-1",
                    nextOffset = 2,
                    hasMore = true,
                ),
            ),
        )
        assertEquals(MiniProgramSearchPhase.READY, state.phase)
        assertEquals(2, state.items.size)
        assertEquals("sid-1", state.searchId)
        assertEquals(2, state.nextOffset)
        assertTrue(state.hasMore)

        assertTrue(state.beginLoadMore())
        assertEquals(MiniProgramSearchPhase.LOADING_MORE, state.phase)
        val more = state.requestOrNull()!!
        assertEquals(2, more.getInt("offset"))
        assertEquals("sid-1", more.getString("search_id"))
        assertEquals("sess-1", more.getString("session_id"))

        assertTrue(
            state.apply(
                MiniProgramSearchOutcome.Page(
                    items = listOf(MiniProgramSearchItem(appId = "wx2"), MiniProgramSearchItem(appId = "wx3")),
                    searchId = "sid-2",
                    nextOffset = 4,
                    hasMore = false,
                ),
            ),
        )
        assertEquals(MiniProgramSearchPhase.READY, state.phase)
        assertEquals(listOf("wx1", "wx2", "wx3"), state.items.map { it.appId })
        assertFalse(state.hasMore)
        assertFalse(state.beginLoadMore())
        assertNull(state.requestOrNull())
    }

    @Test
    fun searchStateIgnoresStaleReplies() {
        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        val staleSeq = state.currentRequestSeq()
        state.beginSearch("other", "sess-2")
        assertFalse(
            state.apply(
                MiniProgramSearchOutcome.Page(listOf(MiniProgramSearchItem(appId = "wx-old")), "sid", 1, false),
                staleSeq,
            ),
        )
        assertEquals(MiniProgramSearchPhase.SEARCHING, state.phase)
        assertTrue(state.items.isEmpty())
        assertEquals("other", state.query)
        assertEquals("sess-2", state.sessionId)
        assertTrue(state.apply(MiniProgramSearchOutcome.Page(emptyList(), "", 0, false), state.currentRequestSeq()))
        assertEquals(MiniProgramSearchPhase.READY, state.phase)
    }

    @Test
    fun searchStateFailuresKeepOrDropPage() {
        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        state.apply(MiniProgramSearchOutcome.Page(listOf(MiniProgramSearchItem(appId = "wx1")), "sid", 1, true))
        state.beginLoadMore()
        assertTrue(state.apply(MiniProgramSearchOutcome.Rejected(MiniProgramFailure(code = "network"))))
        // 翻页失败回到 READY，已有条目保留，界面可以重试。
        assertEquals(MiniProgramSearchPhase.READY, state.phase)
        assertEquals(1, state.items.size)
        assertEquals("network", state.failure?.code)

        state.beginSearch("demo2", "sess-2")
        state.apply(MiniProgramSearchOutcome.Rejected(MiniProgramFailure(code = "busy")))
        assertEquals(MiniProgramSearchPhase.FAILED, state.phase)
        assertTrue(state.items.isEmpty())
        assertEquals("busy", state.failure?.code)
    }

    @Test
    fun searchStateClearResetsEverything() {
        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        state.apply(MiniProgramSearchOutcome.Page(listOf(MiniProgramSearchItem(appId = "wx1")), "sid", 1, true))
        val beforeClear = state.currentRequestSeq()
        state.clear()
        assertEquals(MiniProgramSearchPhase.IDLE, state.phase)
        assertEquals("", state.query)
        assertTrue(state.items.isEmpty())
        assertEquals("", state.searchId)
        assertEquals(0, state.nextOffset)
        assertFalse(state.hasMore)
        assertNull(state.failure)
        assertNull(state.requestOrNull())
        assertTrue(state.currentRequestSeq() > beforeClear)
        assertFalse(state.beginLoadMore())
    }

    @Test
    fun searchStateBeginSearchGeneratesSessionId() {
        val state = MiniProgramSearchState()
        state.beginSearch("demo")
        val first = state.sessionId
        assertTrue(first.isNotEmpty())
        state.beginSearch("demo")
        assertFalse(first == state.sessionId)
    }

    // ------------------------------------------------------------------ 历史 / 建议 / 过滤

    @Test
    fun searchHistoryRecordLoadAndClear() {
        val history = MiniProgramSearchHistory()
        assertTrue(history.terms.isEmpty())
        history.record("  demo  ")
        history.record("other")
        history.record("demo")
        assertEquals(listOf("demo", "other"), history.terms)
        history.record("   ")
        assertEquals(2, history.terms.size)
        for (index in 1..12) history.record("term$index")
        assertEquals(10, history.terms.size)
        assertEquals("term12", history.terms.first())
        history.load(listOf("", "  ", "a", "a", "b", "c"))
        assertEquals(listOf("a", "b", "c"), history.terms)
        history.clear()
        assertTrue(history.terms.isEmpty())
        val small = MiniProgramSearchHistory(maxEntries = 2)
        small.record("x")
        small.record("y")
        small.record("z")
        assertEquals(listOf("z", "y"), small.terms)
    }

    @Test
    fun suggestionsFilterLocal() {
        val usage = listOf(
            MiniProgramUsageItem(username = "gh_demo@app", appId = "wx_demo", nickname = "示例小程序"),
            MiniProgramUsageItem(username = "gh_other@app", appId = "wx_other", nickname = "别的"),
            MiniProgramUsageItem(username = "gh_dup@app", appId = "wx_demo", nickname = "示例小程序"),
        )
        val suggestions = MiniProgramSuggestions.filterLocal(
            query = "DEMO",
            usage = usage,
            builtIns = listOf("wx_builtin_silent_earth" to "静默地球", "wx_other" to "别的"),
        )
        // 只有本地目录命中；同名条目按展示名去重。
        assertEquals(listOf("示例小程序"), suggestions)
        // 内置条目按标题命中，排在本地目录之后。
        assertEquals(
            listOf("静默地球"),
            MiniProgramSuggestions.filterLocal("earth", usage, listOf("wx_builtin_silent_earth" to "静默地球")),
        )
        assertEquals(
            listOf("示例小程序", "别的"),
            MiniProgramSuggestions.filterLocal("o", usage, listOf("wx_builtin_silent_earth" to "静默地球")),
        )
        assertTrue(MiniProgramSuggestions.filterLocal("   ", usage, emptyList()).isEmpty())
        assertTrue(MiniProgramSuggestions.filterLocal("没有匹配", usage, emptyList()).isEmpty())
        val limited = MiniProgramSuggestions.filterLocal("o", usage, listOf("wx_o" to "O"), limit = 1)
        assertEquals(1, limited.size)
        assertEquals(listOf("示例小程序"), limited)
    }

    @Test
    fun localFilters() {
        val items = listOf(
            MiniProgramUsageItem(username = "gh_demo@app", appId = "wx1", nickname = "示例"),
            MiniProgramUsageItem(username = "gh_other@app", appId = "wx2", nickname = "别的"),
        )
        assertEquals(2, filterMiniProgramUsage("   ", items).size)
        assertEquals(1, filterMiniProgramUsage("WX2", items).size)
        assertEquals(1, filterMiniProgramUsage("示例", items).size)
        assertTrue(filterMiniProgramUsage("没有", items).isEmpty())

        val labelOf = { app: MiniProgramBuiltInApp ->
            when (app.appId) {
                MiniProgramBuiltIns.silentEarth.appId -> "静默地球 · Silent Earth" to "人类消失后的实验"
                MiniProgramBuiltIns.howToLiveBetter.appId -> "高性价比人生指南" to "循证决策"
                else -> "内置跨平台演示小程序" to "WXML / WXSS / JSBridge 本地运行时测试"
            }
        }
        val apps = MiniProgramBuiltIns.allApps
        assertEquals(apps, filterMiniProgramBuiltIns("  ", apps, labelOf))
        assertEquals(1, filterMiniProgramBuiltIns("silent earth", apps, labelOf).size)
        assertEquals(1, filterMiniProgramBuiltIns("循证", apps, labelOf).size)
        assertEquals(1, filterMiniProgramBuiltIns("gh_builtin_howtolivebetter@app", apps, labelOf).size)
        assertEquals(
            1,
            filterMiniProgramBuiltIns(MiniProgramBuiltIns.HOW_TO_LIVE_BETTER_WEB_URL, apps, labelOf).size,
        )
        assertTrue(filterMiniProgramBuiltIns("不存在的关键词", apps, labelOf).isEmpty())
    }

    // ------------------------------------------------------------------ 列表编排

    @Test
    fun fetchUsageSendsRequestAndParsesReply() = runBlocking {
        val call = FakeCall { usageReply(recent = JSONArray().put(usageItem())) }
        val outcome = fetchMiniProgramUsage(call::invoke, "wxid_self", "/data/cache")
        assertTrue(outcome is MiniProgramUsageListOutcome.Loaded)
        val request = call.recorded.single()
        assertEquals(MiniProgramAction.USAGE_LIST, request.getString("action"))
        assertEquals("/data/cache", request.getString("cache_dir"))
        assertEquals(MiniProgramRequests.DEFAULT_HISTORY_COUNT, request.getInt("history_count"))
        assertEquals(1, (outcome as MiniProgramUsageListOutcome.Loaded).recent.size)
    }

    @Test
    fun fetchUsageMapsNetworkAndAccountFailures() = runBlocking {
        val boom = FakeCall { throw IllegalStateException("offline") }
        val network = fetchMiniProgramUsage(boom::invoke, "wxid_self") as MiniProgramUsageListOutcome.Rejected
        assertEquals("network", network.failure.code)

        val mismatch = FakeCall { usageReply(account = "other") }
        val rejected = fetchMiniProgramUsage(mismatch::invoke, "wxid_self") as MiniProgramUsageListOutcome.Rejected
        assertEquals("account_mismatch", rejected.failure.code)

        val error = FakeCall { JSONObject().put("kind", "error").put("error", "busy") }
        val busy = fetchMiniProgramUsage(error::invoke, "wxid_self") as MiniProgramUsageListOutcome.Rejected
        assertEquals("busy", busy.failure.code)
    }

    // ------------------------------------------------------------------ 搜索编排

    @Test
    fun searchFlowAppliesReply() = runBlocking {
        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        val call = FakeCall {
            searchReply(JSONArray().put(searchItem("wx1")).put(searchItem("wx2")))
        }
        assertEquals(1, MiniProgramLaunchFlow.search(call::invoke, state))
        assertEquals(MiniProgramSearchPhase.READY, state.phase)
        assertEquals(2, state.items.size)
        assertEquals("sid-1", state.searchId)
        assertEquals(2, state.nextOffset)
        assertTrue(state.hasMore)
        val request = call.recorded.single()
        assertEquals(MiniProgramAction.SEARCH, request.getString("action"))
        assertEquals("sess-1", request.getString("session_id"))
    }

    @Test
    fun searchFlowSkipsWhenNoRequestAndMapsNetworkFailure() = runBlocking {
        val idle = MiniProgramSearchState()
        val never = FakeCall { throw IllegalStateException("不应发起请求") }
        assertEquals(0, MiniProgramLaunchFlow.search(never::invoke, idle))
        assertTrue(never.recorded.isEmpty())

        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        val boom = FakeCall { throw IllegalStateException("offline") }
        assertEquals(0, MiniProgramLaunchFlow.search(boom::invoke, state))
        assertEquals(MiniProgramSearchPhase.FAILED, state.phase)
        assertEquals("network", state.failure?.code)

        val error = MiniProgramSearchState()
        error.beginSearch("demo", "sess-2")
        val failing = FakeCall { JSONObject().put("kind", "error").put("error", "invalid_request") }
        assertEquals(1, MiniProgramLaunchFlow.search(failing::invoke, error))
        assertEquals(MiniProgramSearchPhase.FAILED, error.phase)
        assertEquals("invalid_request", error.failure?.code)
    }

    @Test
    fun searchFlowDropsStaleReplyWhenQueryChanged() = runBlocking {
        val state = MiniProgramSearchState()
        state.beginSearch("demo", "sess-1")
        val call = FakeCall {
            // 回执回来之前用户又改了一次关键词：过期回执不应覆盖新状态。
            state.beginSearch("other", "sess-2")
            searchReply(JSONArray().put(searchItem("wx-old")))
        }
        assertEquals(0, MiniProgramLaunchFlow.search(call::invoke, state))
        assertEquals(MiniProgramSearchPhase.SEARCHING, state.phase)
        assertTrue(state.items.isEmpty())
        assertEquals("other", state.query)
    }

    // ------------------------------------------------------------------ 启动编排

    @Test
    fun launchFlowSuccessPollsProgress() = runBlocking {
        val progresses = mutableListOf<MiniProgramLaunchProgress>()
        val call = FakeCall { request ->
            when (request.optString("action")) {
                MiniProgramAction.LAUNCH_PROGRESS -> progressReply()
                MiniProgramAction.LAUNCH -> {
                    delay(60)
                    launchReply()
                }
                else -> JSONObject().put("kind", "error").put("error", "unexpected")
            }
        }
        val (outcome, launchId) = MiniProgramLaunchFlow.run(
            call = call::invoke,
            context = MiniProgramLaunchContext(appId = "wx1", username = "gh_demo@app"),
            onProgress = { progresses.add(it) },
            launchId = "launch-test",
        )
        assertEquals("launch-test", launchId)
        assertTrue(outcome is MiniProgramLaunchOutcome.Launched)
        val session = (outcome as MiniProgramLaunchOutcome.Launched).session
        assertEquals("sess-1", session.sessionId)
        assertEquals("https://example.com/web", session.openableUrl)
        assertTrue(progresses.isNotEmpty())
        assertEquals("download", progresses.first().stage)

        val launchRequests = call.of(MiniProgramAction.LAUNCH)
        assertEquals(1, launchRequests.size)
        assertEquals("launch-test", launchRequests.single().getString("launch_id"))
        assertEquals("wx1", launchRequests.single().getJSONObject("launch").getString("appId"))
        val progressRequests = call.of(MiniProgramAction.LAUNCH_PROGRESS)
        assertTrue(progressRequests.isNotEmpty())
        assertTrue(progressRequests.all { it.getString("launch_id") == "launch-test" })
        assertFalse(launchRequests.single().has("generation"))
        assertFalse(launchRequests.single().has("account"))
    }

    @Test
    fun launchFlowReportsServerError() = runBlocking {
        val call = FakeCall { request ->
            if (request.optString("action") == MiniProgramAction.LAUNCH_PROGRESS) {
                JSONObject().put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
            } else {
                JSONObject()
                    .put("kind", MiniProgramReplyKind.LAUNCH_ERROR)
                    .put("error", "当前未连接微信")
                    .put("logs", JSONArray().put("no workspace"))
            }
        }
        val (outcome, _) = MiniProgramLaunchFlow.run(
            call = call::invoke,
            context = MiniProgramLaunchContext(appId = "wx1"),
            onProgress = { },
        )
        val failed = outcome as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.SERVER_ERROR, failed.kind)
        assertEquals("当前未连接微信", failed.message)
        assertEquals(listOf("no workspace"), failed.logs)
    }

    @Test
    fun launchFlowTimesOut() = runBlocking {
        val call = FakeCall { request ->
            when (request.optString("action")) {
                MiniProgramAction.LAUNCH_PROGRESS -> JSONObject().put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
                else -> {
                    delay(5_000)
                    launchReply()
                }
            }
        }
        val (outcome, _) = MiniProgramLaunchFlow.run(
            call = call::invoke,
            context = MiniProgramLaunchContext(appId = "wx1"),
            onProgress = { },
            timeoutMs = 60L,
        )
        val failed = outcome as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.ERROR_KIND, failed.kind)
        assertEquals("timeout", failed.message)
    }

    @Test
    fun launchFlowMapsExceptionAndGeneratesLaunchId() = runBlocking {
        val call = FakeCall { request ->
            if (request.optString("action") == MiniProgramAction.LAUNCH_PROGRESS) {
                JSONObject().put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
            } else {
                throw IllegalStateException("boom")
            }
        }
        val (outcome, launchId) = MiniProgramLaunchFlow.run(
            call = call::invoke,
            context = MiniProgramLaunchContext(appId = "wx1"),
            onProgress = { },
        )
        val failed = outcome as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.ERROR_KIND, failed.kind)
        assertEquals("boom", failed.message)
        assertTrue(launchId.isNotEmpty())
        assertNotNull(call.of(MiniProgramAction.LAUNCH).single().getString("launch_id"))
    }

    @Test
    fun launchFlowToleratesProgressPollingFailures() = runBlocking {
        val progresses = mutableListOf<MiniProgramLaunchProgress>()
        var progressCalls = 0
        val call = FakeCall { request ->
            when (request.optString("action")) {
                MiniProgramAction.LAUNCH_PROGRESS -> {
                    progressCalls += 1
                    if (progressCalls == 1) throw IllegalStateException("poll failed")
                    progressReply("ready")
                }
                else -> {
                    delay(80)
                    launchReply()
                }
            }
        }
        val (outcome, _) = MiniProgramLaunchFlow.run(
            call = call::invoke,
            context = MiniProgramLaunchContext(appId = "wx1"),
            onProgress = { progresses.add(it) },
        )
        assertTrue(outcome is MiniProgramLaunchOutcome.Launched)
        // 第一次轮询抛异常不能打断启动；后续轮询恢复后进度照常回调。
        assertTrue(progressCalls >= 1)
    }
}
