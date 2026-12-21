package dev.agentwechat.litetalk.miniprogram

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回执解析宿主单测：每个解析器都覆盖成功、空结果、`{"kind":"error"}`、kind 不符、
 * 字段缺失与账号不符六类分支，保证坏回执只会变成 Rejected 而不是抛异常。
 */
class MiniProgramRepliesTest {
    private fun usageItem(
        username: String = "gh_demo@app",
        appId: String = "wx1",
        nickname: String = "示例",
        iconUrl: String = "https://cdn.example.com/i.png",
        versionType: Int = 0,
        appVersion: Int = 3,
        isStar: Boolean = false,
        updateTime: Long = 1700000000L,
    ): JSONObject = JSONObject()
        .put("username", username)
        .put("appId", appId)
        .put("updateTime", updateTime)
        .put("versionType", versionType)
        .put("appVersion", appVersion)
        .put("isStar", isStar)
        .put("nickname", nickname)
        .put("iconUrl", iconUrl)

    private fun searchItem(
        appId: String = "wx1",
        nickname: String = "示例",
        description: String = "简介",
        category: String = "工具",
        sourceTag: String = "wechat",
    ): JSONObject = JSONObject()
        .put("appId", appId)
        .put("username", "gh_demo@app")
        .put("nickname", nickname)
        .put("iconUrl", "https://cdn.example.com/i.png")
        .put("description", description)
        .put("pagePath", "pages/index/index")
        .put("category", category)
        .put("score", "0.98")
        .put("appVersion", 3)
        .put("sourceTag", sourceTag)

    private fun metadata(
        appId: String = "wx1",
        username: String = "gh_demo@app",
        nickname: String = "示例",
    ): JSONObject = JSONObject()
        .put("appId", appId)
        .put("username", username)
        .put("nickname", nickname)
        .put("iconUrl", "https://cdn.example.com/i.png")
        .put("signature", "sig")
        .put("appVersion", 3)
        .put("versionMd5", "md5")
        .put("withoutLibMd5", "libmd5")
        .put("hasSeparatedPlugins", true)
        .put("modules", JSONArray().put(JSONObject()).put(JSONObject()))
        .put("widgets", JSONArray().put(JSONObject()))
        .put("plugins", JSONArray())
        .put("requestDomains", JSONArray().put("https://api.example.com"))

    private fun launchReply(account: String = "wxid_self"): JSONObject = JSONObject()
        .put("kind", MiniProgramReplyKind.LAUNCH)
        .put("account", account)
        .put("sessionId", "sess-1")
        .put("bootUrl", "wxapp://wx1/__boot__.html")
        .put(
            "launchInfo",
            JSONObject()
                .put("appId", "wx1")
                .put("username", "gh_demo@app")
                .put("scene", MiniProgramScene.DISCOVERY_RECENT)
                .put("versionType", 0)
                .put("webUrl", "https://example.com/web"),
        )
        .put("metadata", metadata())
        .put("appConfig", JSONObject().put("pages", JSONArray().put("pages/index/index")))
        .put("logs", JSONArray().put("boot ok"))

    // ------------------------------------------------------------------ 失败归一

    @Test
    fun failureDisplayCodeFallsBackToKindThenInvalidReply() {
        assertEquals("busy", MiniProgramFailure(code = "busy").displayCode)
        // 空 code / 空 kind 都视为坏回执，统一落到 invalid_reply。
        assertEquals("invalid_reply", MiniProgramFailure(code = "").displayCode)
        assertEquals("invalid_reply", MiniProgramFailure(kind = "").displayCode)
        assertEquals(
            "unexpected_kind:miniprogram_search",
            MiniProgramFailure(kind = "miniprogram_search").displayCode,
        )
        assertEquals("invalid_reply", MiniProgramFailure().displayCode)
        assertTrue(MiniProgramFailure(code = MiniProgramErrorCodes.INVALID_PAGE).endsSession)
        assertTrue(MiniProgramFailure(code = MiniProgramErrorCodes.INVALID_STATE).endsSession)
        assertFalse(MiniProgramFailure(code = MiniProgramErrorCodes.NOT_FOUND).endsSession)
        assertTrue(MiniProgramFailure(code = MiniProgramErrorCodes.CANCELLED).isInterruption)
        assertTrue(MiniProgramFailure(code = MiniProgramErrorCodes.TIMEOUT).isInterruption)
        assertFalse(MiniProgramFailure(code = MiniProgramErrorCodes.BUSY).isInterruption)
    }

    // ------------------------------------------------------------------ 列表

    @Test
    fun usageListLoaded() {
        val reply = JSONObject()
            .put("kind", MiniProgramReplyKind.USAGE_LIST)
            .put("account", "wxid_self")
            .put("starred", JSONArray().put(usageItem(username = "gh_star@app", isStar = true)))
            .put("recent", JSONArray().put(usageItem(username = "gh_recent@app")))
        val outcome = MiniProgramReplies.parseUsageList(reply, "wxid_self")
        assertTrue(outcome is MiniProgramUsageListOutcome.Loaded)
        val loaded = outcome as MiniProgramUsageListOutcome.Loaded
        assertEquals(1, loaded.starred.size)
        assertEquals(1, loaded.recent.size)
        assertFalse(loaded.isEmpty)
        assertEquals("gh_star@app", loaded.starred.first().username)
        assertTrue(loaded.starred.first().isStar)
        assertEquals(1700000000L, loaded.recent.first().updateTime)
        assertEquals("示例", loaded.recent.first().displayName)
        assertEquals(2, loaded.all.size)
        assertFalse(loaded.recent.first().needsMetadata)
    }

    @Test
    fun usageListEmptyAndMissingArrays() {
        val empty = MiniProgramReplies.parseUsageList(
            JSONObject().put("kind", MiniProgramReplyKind.USAGE_LIST),
        ) as MiniProgramUsageListOutcome.Loaded
        assertTrue(empty.isEmpty)
        assertTrue(empty.all.isEmpty())
        val nullArrays = MiniProgramReplies.parseUsageList(
            JSONObject()
                .put("kind", MiniProgramReplyKind.USAGE_LIST)
                .put("starred", JSONObject.NULL)
                .put("recent", "not-an-array"),
        ) as MiniProgramUsageListOutcome.Loaded
        assertTrue(nullArrays.isEmpty)
    }

    @Test
    fun usageListRejections() {
        val error = MiniProgramReplies.parseUsageList(
            JSONObject().put("kind", "error").put("error", "busy"),
        ) as MiniProgramUsageListOutcome.Rejected
        assertEquals("busy", error.failure.code)
        val wrongKind = MiniProgramReplies.parseUsageList(
            JSONObject().put("kind", MiniProgramReplyKind.SEARCH),
        ) as MiniProgramUsageListOutcome.Rejected
        assertEquals(MiniProgramReplyKind.SEARCH, wrongKind.failure.kind)
        assertEquals("unexpected_kind:miniprogram_search", wrongKind.failure.displayCode)
        val nullReply = MiniProgramReplies.parseUsageList(null) as MiniProgramUsageListOutcome.Rejected
        assertEquals("null_reply", nullReply.failure.kind)
        val mismatch = MiniProgramReplies.parseUsageList(
            JSONObject().put("kind", MiniProgramReplyKind.USAGE_LIST).put("account", "other"),
            "wxid_self",
        ) as MiniProgramUsageListOutcome.Rejected
        assertEquals("account_mismatch", mismatch.failure.code)
    }

    // ------------------------------------------------------------------ 搜索

    @Test
    fun searchPageKeepsReplyFields() {
        val reply = JSONObject()
            .put("kind", MiniProgramReplyKind.SEARCH)
            .put("account", "wxid_self")
            .put("search_results", JSONArray().put(searchItem()).put(searchItem(appId = "wx2")))
            .put("search_id", "sid-1")
            .put("next_offset", 20)
            .put("has_more", true)
        val page = MiniProgramReplies.parseSearch(reply, 0, "") as MiniProgramSearchOutcome.Page
        assertEquals(2, page.items.size)
        assertEquals("sid-1", page.searchId)
        assertEquals(20, page.nextOffset)
        assertTrue(page.hasMore)
        assertEquals("示例", page.items.first().displayName)
        assertEquals("工具", page.items.first().badge)
        assertEquals("简介", page.items.first().subtitle)
        assertEquals("0.98", page.items.first().score)
        assertEquals("wx1", page.items.first().id)
    }

    @Test
    fun searchFallsBackWhenPagingFieldsMissing() {
        val reply = JSONObject()
            .put("kind", MiniProgramReplyKind.SEARCH)
            .put("search_results", JSONArray().put(searchItem()).put(searchItem(appId = "wx2")))
        val page = MiniProgramReplies.parseSearch(reply, 20, "sid-req") as MiniProgramSearchOutcome.Page
        assertEquals("sid-req", page.searchId)
        assertEquals(22, page.nextOffset)
        assertFalse(page.hasMore)
    }

    @Test
    fun searchEmptyResults() {
        val page = MiniProgramReplies.parseSearch(
            JSONObject().put("kind", MiniProgramReplyKind.SEARCH).put("search_results", JSONArray()),
        ) as MiniProgramSearchOutcome.Page
        assertTrue(page.items.isEmpty())
        assertEquals(0, page.nextOffset)
        assertFalse(page.hasMore)
    }

    @Test
    fun searchBlankQueryShortCircuits() {
        val page = MiniProgramReplies.parseSearch(null, 5, "sid", query = "   ") as MiniProgramSearchOutcome.Page
        assertTrue(page.items.isEmpty())
        assertEquals("sid", page.searchId)
        assertEquals(5, page.nextOffset)
        assertFalse(page.hasMore)
    }

    @Test
    fun searchRejections() {
        val error = MiniProgramReplies.parseSearch(
            JSONObject().put("kind", "error").put("error", "invalid_request"),
        ) as MiniProgramSearchOutcome.Rejected
        assertEquals("invalid_request", error.failure.code)
        val wrongKind = MiniProgramReplies.parseSearch(
            JSONObject().put("kind", MiniProgramReplyKind.USAGE_LIST),
        ) as MiniProgramSearchOutcome.Rejected
        assertEquals(MiniProgramReplyKind.USAGE_LIST, wrongKind.failure.kind)
        val nullReply = MiniProgramReplies.parseSearch(null) as MiniProgramSearchOutcome.Rejected
        assertEquals("null_reply", nullReply.failure.kind)
    }

    // ------------------------------------------------------------------ 启动

    @Test
    fun launchSuccess() {
        val outcome = MiniProgramReplies.parseLaunch(launchReply(), "wxid_self")
        assertTrue(outcome is MiniProgramLaunchOutcome.Launched)
        val session = (outcome as MiniProgramLaunchOutcome.Launched).session
        assertEquals("sess-1", session.sessionId)
        assertEquals("wxapp://wx1/__boot__.html", session.bootUrl)
        assertEquals("/__boot__.html", session.bootAssetPath)
        assertEquals("wx1", session.launchInfo.appId)
        assertEquals("https://example.com/web", session.openableUrl)
        assertEquals("示例", session.metadata.nickname)
        assertEquals(2, session.metadata.moduleCount)
        assertEquals(1, session.metadata.widgetCount)
        assertEquals(0, session.metadata.pluginCount)
        assertEquals(listOf("https://api.example.com"), session.metadata.requestDomains)
        assertTrue(session.metadata.hasSeparatedPlugins)
        assertEquals(1, session.appConfig.getJSONArray("pages").length())
        assertEquals(listOf("boot ok"), session.logs)
    }

    @Test
    fun launchServerError() {
        val outcome = MiniProgramReplies.parseLaunch(
            JSONObject()
                .put("kind", MiniProgramReplyKind.LAUNCH_ERROR)
                .put("account", "wxid_self")
                .put("error", "打开的小程序过多，请先关闭已打开的小程序。")
                .put("logs", JSONArray().put("rpc failed")),
            "wxid_self",
        ) as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.SERVER_ERROR, outcome.kind)
        assertEquals("打开的小程序过多，请先关闭已打开的小程序。", outcome.message)
        assertEquals(listOf("rpc failed"), outcome.logs)
        val noMessage = MiniProgramReplies.parseLaunch(
            JSONObject().put("kind", MiniProgramReplyKind.LAUNCH_ERROR),
        ) as MiniProgramLaunchOutcome.Failed
        assertEquals("launch_failed", noMessage.message)
        assertTrue(noMessage.logs.isEmpty())
    }

    @Test
    fun launchErrorKind() {
        val outcome = MiniProgramReplies.parseLaunch(
            JSONObject().put("kind", "error").put("error", "busy"),
        ) as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.ERROR_KIND, outcome.kind)
        assertEquals("busy", outcome.message)
        val unknown = MiniProgramReplies.parseLaunch(JSONObject().put("kind", "error"))
            as MiniProgramLaunchOutcome.Failed
        assertEquals("unknown", unknown.message)
    }

    @Test
    fun launchUnexpectedKindAndNullReply() {
        val unexpected = MiniProgramReplies.parseLaunch(
            JSONObject().put("kind", MiniProgramReplyKind.SEARCH),
        ) as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.UNEXPECTED_KIND, unexpected.kind)
        assertEquals(MiniProgramReplyKind.SEARCH, unexpected.message)
        val nullReply = MiniProgramReplies.parseLaunch(null) as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.UNEXPECTED_KIND, nullReply.kind)
        assertEquals("null_reply", nullReply.message)
    }

    @Test
    fun launchReportsMissingFields() {
        val reply = launchReply()
        reply.remove("sessionId")
        reply.remove("appConfig")
        reply.getJSONObject("launchInfo").remove("appId")
        val outcome = MiniProgramReplies.parseLaunch(reply, "wxid_self") as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.MISSING_FIELDS, outcome.kind)
        assertEquals("sessionId,appConfig", outcome.message)
    }

    @Test
    fun launchAccountMismatch() {
        val outcome = MiniProgramReplies.parseLaunch(launchReply(account = "other"), "wxid_self")
            as MiniProgramLaunchOutcome.Failed
        assertEquals(MiniProgramLaunchFailureKind.ACCOUNT_MISMATCH, outcome.kind)
        assertEquals("other", outcome.message)
        // 回执没有 account 字段时不判为不符（Rust 早期版本可能省略）。
        val noAccount = launchReply().also { it.remove("account") }
        assertTrue(MiniProgramReplies.parseLaunch(noAccount, "wxid_self") is MiniProgramLaunchOutcome.Launched)
    }

    // ------------------------------------------------------------------ 进度

    @Test
    fun launchProgressBranches() {
        val updated = MiniProgramReplies.parseLaunchProgress(
            JSONObject()
                .put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
                .put(
                    "progress",
                    JSONObject()
                        .put("stage", "download")
                        .put("message", "正在下载")
                        .put("fraction", 0.5)
                        .put("downloadedBytes", 512)
                        .put("totalBytes", 1024)
                        .put("packageLabel", "__APP__.wxapkg")
                        .put("logs", JSONArray().put("chunk 1")),
                ),
        ) as MiniProgramProgressOutcome.Updated
        assertEquals("download", updated.progress.stage)
        assertEquals("正在下载", updated.progress.message)
        assertEquals(0.5, updated.progress.fraction!!, 0.0001)
        assertEquals(512L, updated.progress.downloadedBytes)
        assertEquals(1024L, updated.progress.totalBytes)
        assertEquals("__APP__.wxapkg", updated.progress.packageLabel)
        assertEquals(listOf("chunk 1"), updated.progress.logs)

        val absent = MiniProgramReplies.parseLaunchProgress(
            JSONObject().put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS),
        )
        assertSame(MiniProgramProgressOutcome.Absent, absent)

        val partial = MiniProgramReplies.parseLaunchProgress(
            JSONObject()
                .put("kind", MiniProgramReplyKind.LAUNCH_PROGRESS)
                .put("progress", JSONObject().put("stage", "init")),
        ) as MiniProgramProgressOutcome.Updated
        assertNull(partial.progress.fraction)
        assertNull(partial.progress.totalBytes)
        assertEquals(0L, partial.progress.downloadedBytes)

        val rejected = MiniProgramReplies.parseLaunchProgress(
            JSONObject().put("kind", "error").put("error", "cancelled"),
        ) as MiniProgramProgressOutcome.Rejected
        assertEquals("cancelled", rejected.failure.code)
        assertTrue(rejected.failure.isInterruption)
        val nullReply = MiniProgramReplies.parseLaunchProgress(null) as MiniProgramProgressOutcome.Rejected
        assertEquals("null_reply", nullReply.failure.kind)
    }

    // ------------------------------------------------------------------ 资源

    @Test
    fun assetLoaded() {
        val loaded = MiniProgramReplies.parseAsset(
            JSONObject()
                .put("kind", MiniProgramReplyKind.ASSET)
                .put("mime", "image/png")
                .put("bodyBase64", "aGVsbG8="),
        ) as MiniProgramAssetOutcome.Loaded
        assertEquals("image/png", loaded.mime)
        assertEquals("aGVsbG8=", loaded.bodyBase64)
    }

    @Test
    fun assetErrorCodeMapping() {
        fun assetError(code: String): MiniProgramAssetOutcome = MiniProgramReplies.parseAsset(
            JSONObject().put("kind", "error").put("error", code),
        )
        assertSame(MiniProgramAssetOutcome.NotFound, assetError(MiniProgramErrorCodes.NOT_FOUND))
        assertSame(MiniProgramAssetOutcome.Interrupted, assetError(MiniProgramErrorCodes.CANCELLED))
        assertSame(MiniProgramAssetOutcome.Interrupted, assetError(MiniProgramErrorCodes.TIMEOUT))
        assertSame(MiniProgramAssetOutcome.SessionEnded, assetError(MiniProgramErrorCodes.INVALID_PAGE))
        assertSame(MiniProgramAssetOutcome.SessionEnded, assetError(MiniProgramErrorCodes.INVALID_STATE))
        val other = assetError("busy") as MiniProgramAssetOutcome.Invalid
        assertEquals("busy", other.failure.code)
    }

    @Test
    fun assetInvalidReplies() {
        val nullReply = MiniProgramReplies.parseAsset(null) as MiniProgramAssetOutcome.Invalid
        assertEquals("null_reply", nullReply.failure.kind)
        val wrongKind = MiniProgramReplies.parseAsset(
            JSONObject().put("kind", MiniProgramReplyKind.BRIDGE),
        ) as MiniProgramAssetOutcome.Invalid
        assertEquals(MiniProgramReplyKind.BRIDGE, wrongKind.failure.kind)
        val missingBody = MiniProgramReplies.parseAsset(
            JSONObject().put("kind", MiniProgramReplyKind.ASSET).put("mime", "image/png"),
        ) as MiniProgramAssetOutcome.Invalid
        assertEquals("invalid_reply", missingBody.failure.code)
        val missingMime = MiniProgramReplies.parseAsset(
            JSONObject().put("kind", MiniProgramReplyKind.ASSET).put("bodyBase64", "aGk="),
        ) as MiniProgramAssetOutcome.Invalid
        assertEquals("invalid_reply", missingMime.failure.code)
    }

    // ------------------------------------------------------------------ 桥

    @Test
    fun bridgeAnswered() {
        val ok = MiniProgramReplies.parseBridge(
            JSONObject()
                .put("kind", MiniProgramReplyKind.BRIDGE)
                .put("ok", true)
                .put("result", JSONObject().put("errMsg", "closeSession:ok")),
        ) as MiniProgramBridgeOutcome.Answered
        assertTrue(ok.ok)
        assertEquals("closeSession:ok", ok.resultJson.getString("errMsg"))
        assertNull(ok.error)

        val failed = MiniProgramReplies.parseBridge(
            JSONObject()
                .put("kind", MiniProgramReplyKind.BRIDGE)
                .put("ok", false)
                .put("error", "离线内置小程序不支持微信账号操作"),
        ) as MiniProgramBridgeOutcome.Answered
        assertFalse(failed.ok)
        assertEquals(0, failed.resultJson.length())
        assertEquals("离线内置小程序不支持微信账号操作", failed.error)

        val missingOk = MiniProgramReplies.parseBridge(
            JSONObject().put("kind", MiniProgramReplyKind.BRIDGE),
        ) as MiniProgramBridgeOutcome.Answered
        assertFalse(missingOk.ok)

        val rejected = MiniProgramReplies.parseBridge(
            JSONObject().put("kind", "error").put("error", "invalid_state"),
        ) as MiniProgramBridgeOutcome.Rejected
        assertTrue(rejected.failure.endsSession)
    }

    // ------------------------------------------------------------------ 元数据

    @Test
    fun attrLookupBranches() {
        val loaded = MiniProgramReplies.parseAttrLookup(
            JSONObject()
                .put("kind", MiniProgramReplyKind.ATTR)
                .put("account", "wxid_self")
                .put("metadata", metadata()),
            "wxid_self",
        ) as MiniProgramAttrOutcome.Loaded
        assertEquals("wx1", loaded.metadata.appId)
        assertEquals("sig", loaded.metadata.signature)
        assertEquals("md5", loaded.metadata.versionMd5)
        assertEquals("libmd5", loaded.metadata.withoutLibMd5)

        val missing = MiniProgramReplies.parseAttrLookup(
            JSONObject().put("kind", MiniProgramReplyKind.ATTR),
        ) as MiniProgramAttrOutcome.Rejected
        assertEquals("missing_metadata", missing.failure.code)

        val error = MiniProgramReplies.parseAttrLookup(
            JSONObject().put("kind", "error").put("error", "not_found"),
        ) as MiniProgramAttrOutcome.Rejected
        assertEquals("not_found", error.failure.code)

        val mismatch = MiniProgramReplies.parseAttrLookup(
            JSONObject().put("kind", MiniProgramReplyKind.ATTR).put("account", "other"),
            "wxid_self",
        ) as MiniProgramAttrOutcome.Rejected
        assertEquals("account_mismatch", mismatch.failure.code)
    }

    @Test
    fun attrBatchBranches() {
        val loaded = MiniProgramReplies.parseAttrBatch(
            JSONObject()
                .put("kind", MiniProgramReplyKind.ATTR_BATCH)
                .put("account", "wxid_self")
                .put("items", JSONArray().put(metadata()).put(metadata(appId = "wx2"))),
            "wxid_self",
        ) as MiniProgramAttrBatchOutcome.Loaded
        assertEquals(2, loaded.items.size)
        assertEquals("wx2", loaded.items[1].appId)

        val empty = MiniProgramReplies.parseAttrBatch(
            JSONObject().put("kind", MiniProgramReplyKind.ATTR_BATCH),
        ) as MiniProgramAttrBatchOutcome.Loaded
        assertTrue(empty.items.isEmpty())

        val error = MiniProgramReplies.parseAttrBatch(
            JSONObject().put("kind", "error").put("error", "invalid_page"),
        ) as MiniProgramAttrBatchOutcome.Rejected
        assertEquals("invalid_page", error.failure.code)

        val mismatch = MiniProgramReplies.parseAttrBatch(
            JSONObject().put("kind", MiniProgramReplyKind.ATTR_BATCH).put("account", "other"),
            "wxid_self",
        ) as MiniProgramAttrBatchOutcome.Rejected
        assertEquals("account_mismatch", mismatch.failure.code)

        val nullReply = MiniProgramReplies.parseAttrBatch(null) as MiniProgramAttrBatchOutcome.Rejected
        assertEquals("null_reply", nullReply.failure.kind)
    }

    @Test
    fun modelsTolerateMissingAndNullFields() {
        val item = MiniProgramUsageItem.fromJson(JSONObject().put("username", "gh_demo@app"))!!
        assertEquals("", item.appId)
        assertEquals(0L, item.updateTime)
        assertEquals(0, item.versionType)
        assertFalse(item.isStar)
        assertEquals("gh_demo@app", item.displayName)
        assertTrue(item.needsMetadata)
        // id 必须带上原始 ID / AppID 本身，否则不同小程序在同一 versionType 下会撞车。
        assertEquals("username:gh_demo@app:0", item.id)
        assertEquals("appId:wx1:0", MiniProgramUsageItem(appId = "wx1").id)
        assertEquals(
            "username:gh_demo@app:1",
            MiniProgramUsageItem(username = "gh_demo@app", versionType = 1).id,
        )
        assertNull(MiniProgramUsageItem.fromJson(null))
        val withNulls = MiniProgramUsageItem.fromJson(
            JSONObject().put("username", JSONObject.NULL).put("appId", 123),
        )!!
        assertEquals("", withNulls.username)
        assertEquals("123", withNulls.appId)
        val list = MiniProgramUsageItem.listFromJson(
            JSONArray().put(usageItem()).put("junk").put(JSONObject.NULL),
        )
        assertEquals(1, list.size)
        assertTrue(MiniProgramUsageItem.listFromJson(null).isEmpty())

        val search = MiniProgramSearchItem.fromJson(JSONObject().put("username", "gh_demo@app"))!!
        assertEquals("gh_demo@app", search.id)
        assertEquals("", search.subtitle)
        assertEquals("gh_demo@app", search.displayName)
        assertEquals("wx1", MiniProgramSearchItem(appId = "wx1").subtitle)
        assertEquals("", search.badge)
        assertEquals("nickname:pages/index/index", MiniProgramSearchItem(nickname = "n", pagePath = "pages/index/index").id)

        assertNull(MiniProgramMetadata.fromJson(null))
        val bare = MiniProgramMetadata.fromJson(JSONObject())!!
        assertEquals(0, bare.moduleCount)
        assertTrue(bare.requestDomains.isEmpty())
        assertNotNull(MiniProgramLaunchProgress.fromJson(JSONObject()))
        assertNull(MiniProgramLaunchProgress.fromJson(null))
    }
}
