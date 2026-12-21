package dev.agentwechat.litetalk.migration

import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationControllerTest {
    private fun envelope(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun errorEnvelope(code: String): JSONObject =
        JSONObject().put("kind", "error").put("error", code)

    private fun progressReply(progress: JSONObject): JSONObject =
        envelope(JSONObject().put("migrationProgress", progress))

    private fun idlePoll(): JSONObject = progressReply(JSONObject().put("active", false))

    private fun connectInfoJson(ticketId: String = "ticket-1", sessionId: String = "sess-1"): JSONObject =
        JSONObject()
            .put("ticketId", ticketId)
            .put("sessionId", sessionId)
            .put("sourceDeviceName", "原手机")
            .put("sourceAccount", "wxid_src")
            .put("ownAccount", "wxid_src")
            .put("accountMatches", true)
            .put("wifiName", "HomeWiFi")
            .put("estimatedBytes", 1024L)
            .put("endpoints", JSONArray().put("192.168.1.4:9000"))
            .put("scene", 100)
            .put("protocolKind", "WeChat LAN Migration")

    private fun connectEnvelope(info: JSONObject): JSONObject =
        envelope(JSONObject().put("migrationConnectInfo", info))

    @Test
    fun bootstrapWithoutConnectionMakesNoRequests() = runBlocking {
        var calls = 0
        val controller = MigrationController(
            scope = this,
            call = { calls += 1; throw AssertionError("must not be called") },
            connected = false,
            stagingRoot = "/tmp/staging",
        )
        controller.bootstrap("weixin://dl/chatmigrate?ip=1.2.3.4", null)
        assertEquals(0, calls)
        assertNull(controller.connectInfo)

        controller.submitQr("weixin://dl/chatmigrate?ip=1.2.3.4")
        assertEquals(0, calls)
        assertEquals(tr("当前未连接微信账号"), controller.errorMessage)

        controller.startImport(MigrationConnectInfo(ticketId = "t", sessionId = "s"))
        assertEquals(0, calls)
    }

    @Test
    fun bootstrapResolvesInitialQrPayloadInspectThenResolve() = runBlocking {
        val features = mutableListOf<String>()
        val raw = "weixin://dl/chatmigrate?ip=192.168.1.7&port=9100&id=abc123"
        val controller = MigrationController(
            scope = this,
            call = { req ->
                val feature = req.getString("feature")
                features += feature
                when (feature) {
                    "migration_poll" -> idlePoll()
                    "migration_inspect_qr" -> envelope(
                        JSONObject().put(
                            "migrationQr",
                            JSONObject().put("rawUri", raw)
                                .put("protocolKind", "WeChat LAN Migration")
                                .put("hostHint", "192.168.1.7")
                                .put("portHint", 9100)
                                .put("sessionId", "server-hint")
                                .put("isValidMigrationQr", true),
                        ),
                    )
                    "migration_resolve_qr" -> connectEnvelope(connectInfoJson())
                    else -> throw AssertionError("unexpected feature $feature")
                }
            },
            stagingRoot = "/tmp/staging",
        )
        controller.bootstrap("  $raw  ", null)
        assertEquals(listOf("migration_poll", "migration_inspect_qr", "migration_resolve_qr"), features)
        assertEquals(raw, controller.qrInput)
        assertEquals("ticket-1", controller.connectInfo?.ticketId)
        assertEquals("server-hint", controller.inspectedQr?.sessionId)
        assertTrue(controller.inspectedQr?.isValidMigrationQr == true)
        assertFalse(controller.resolving)
        assertFalse(controller.isImporting)
        assertNull(controller.errorMessage)
    }

    @Test
    fun bootstrapResumesActiveMigrationAndCommitsDrainedMessages() = runBlocking {
        var polls = 0
        val committed = mutableListOf<Pair<Int, Map<String, String>>>()
        val controller = MigrationController(
            scope = this,
            call = { req ->
                assertEquals("migration_poll", req.getString("feature"))
                polls += 1
                if (polls == 1) {
                    progressReply(
                        JSONObject()
                            .put("active", true)
                            .put("phaseLabel", "正在接收聊天记录…")
                            .put("messages", JSONArray().put(JSONObject().put("localId", 7).put("text", "hi")))
                            .put("sessionTitles", JSONObject().put("t1", "Alice")),
                    )
                } else {
                    progressReply(JSONObject().put("active", false).put("finished", true))
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 0L },
            onImportBatch = { messages, titles ->
                committed += messages.size to titles
                messages.size
            },
        )
        controller.bootstrap()
        assertTrue(controller.isImporting)
        controller.awaitPolling()
        assertEquals(2, polls)
        assertEquals(1, committed.size)
        assertEquals("Alice", committed[0].second["t1"])
        assertEquals(1, controller.totalCommittedMessages)
        assertEquals(true, controller.progress?.finished)
        assertFalse(controller.isImporting)
    }

    @Test
    fun bootstrapAcceptsIncomingMobileWhenIdle() = runBlocking {
        val features = mutableListOf<String>()
        var pollCount = 0
        val controller = MigrationController(
            scope = this,
            call = { req ->
                val feature = req.getString("feature")
                features += feature
                when (feature) {
                    "migration_poll" -> {
                        pollCount += 1
                        if (pollCount == 1) idlePoll() else progressReply(JSONObject().put("active", false).put("finished", true))
                    }
                    "migration_accept_mobile" -> connectEnvelope(connectInfoJson("pc-ticket", "srv-7"))
                    else -> throw AssertionError("unexpected $feature")
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 0L },
            nowSeconds = { 77L },
            localIps = { listOf("192.168.1.5") },
        )
        controller.bootstrap(
            "",
            IncomingMobileMigrationEvent(op = 5, phoneIp = "192.168.1.9", contactName = "张三", scene = 3, serverId = "server-abc"),
        )
        controller.awaitPolling()
        assertEquals(listOf("migration_poll", "migration_accept_mobile", "migration_poll"), features)
        assertTrue(controller.initiatedFromMobile)
        assertEquals("srv-7", controller.activeMobileServerId)
        assertEquals("pc-ticket", controller.connectInfo?.ticketId)
        assertFalse(controller.isImporting)
    }

    @Test
    fun submitQrResolveErrorMapsCodeAndKeepsLocalInspection() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { req ->
                when (req.getString("feature")) {
                    "migration_inspect_qr" -> errorEnvelope("busy")
                    "migration_resolve_qr" -> errorEnvelope("expired")
                    else -> throw AssertionError("unexpected")
                }
            },
            stagingRoot = "/tmp/staging",
        )
        controller.submitQr("  weixin://dl/chatmigrate?host=10.0.0.2&port=1234&ticket=tk1  ")
        assertEquals("weixin://dl/chatmigrate?host=10.0.0.2&port=1234&ticket=tk1", controller.qrInput)
        assertNull(controller.connectInfo)
        assertEquals(tr("操作已过期，请返回后重新进入。"), controller.errorMessage)
        assertEquals("10.0.0.2", controller.inspectedQr?.hostHint)
        assertEquals(1234, controller.inspectedQr?.portHint)
        assertEquals("tk1", controller.inspectedQr?.sessionId)
        assertFalse(controller.resolving)
    }

    @Test
    fun submitQrTransportFailureShowsNetworkMessage() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { throw RuntimeException("boom") },
            stagingRoot = "/tmp/staging",
        )
        controller.submitQr("weixin://dl/chatmigrate?id=1")
        assertEquals(tr("无法连接微信，请检查网络后重试。"), controller.errorMessage)
        assertNull(controller.connectInfo)
        assertFalse(controller.resolving)
        assertNotNull(controller.inspectedQr)
    }

    @Test
    fun submitQrBlankDoesNothing() = runBlocking {
        var calls = 0
        val controller = MigrationController(
            scope = this,
            call = { calls += 1; idlePoll() },
            stagingRoot = "/tmp/staging",
        )
        controller.submitQr("   ")
        assertEquals(0, calls)
        assertNull(controller.errorMessage)
    }

    @Test
    fun startImportSendsStartThenPollsToCompletion() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        var polls = 0
        val controller = MigrationController(
            scope = this,
            call = { req ->
                requests += req
                when (req.getString("feature")) {
                    "migration_start" -> envelope(JSONObject().put("ok", true))
                    "migration_poll" -> {
                        polls += 1
                        if (polls == 1) {
                            progressReply(
                                JSONObject()
                                    .put("active", true)
                                    .put("phaseLabel", "正在接收聊天记录…")
                                    .put("receivedBytes", 500L)
                                    .put("totalBytes", 1000L)
                                    .put("totalSessions", 2)
                                    .put("completedSessions", 1)
                                    .put("currentSessionName", "Alice")
                                    .put("speedBytesPerSec", 200L)
                                    .put("messages", JSONArray().put(JSONObject().put("localId", 1)))
                                    .put("sessionTitles", JSONObject().put("t1", "Alice")),
                            )
                        } else {
                            progressReply(
                                JSONObject()
                                    .put("active", false)
                                    .put("finished", true)
                                    .put("receivedBytes", 1000L)
                                    .put("totalBytes", 1000L)
                                    .put("completedSessions", 2)
                                    .put("totalSessions", 2),
                            )
                        }
                    }
                    else -> throw AssertionError("unexpected ${req.getString("feature")}")
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 0L },
            onImportBatch = { messages, _ -> messages.size },
        )
        controller.startImport(MigrationConnectInfo(ticketId = "ticket-1", sessionId = "sess-1"))
        controller.awaitPolling()

        assertEquals(
            listOf("migration_start", "migration_poll", "migration_poll"),
            requests.map { it.getString("feature") },
        )
        val startParams = requests[0].getJSONObject("params")
        assertEquals(setOf("ticket_id", "staging_dir"), startParams.keys().asSequence().toSet())
        assertEquals("ticket-1", startParams.getString("ticket_id"))
        assertEquals("/tmp/staging/litetalk-migration-ticket-1", startParams.getString("staging_dir"))
        assertEquals(setOf("action", "feature", "params"), requests[0].keys().asSequence().toSet())
        assertEquals(1, controller.totalCommittedMessages)
        assertEquals(1000L, controller.progress?.receivedBytes)
        assertEquals(true, controller.progress?.finished)
        assertFalse(controller.isImporting)
        assertNull(controller.errorMessage)
    }

    @Test
    fun startImportFailureMapsBusyAndDoesNotPoll() = runBlocking {
        var polls = 0
        val controller = MigrationController(
            scope = this,
            call = { req ->
                when (req.getString("feature")) {
                    "migration_start" -> errorEnvelope("busy")
                    "migration_poll" -> { polls += 1; idlePoll() }
                    else -> throw AssertionError("unexpected")
                }
            },
            stagingRoot = "/tmp/staging",
        )
        controller.startImport(MigrationConnectInfo(ticketId = "ticket-1", sessionId = "sess-1"))
        assertEquals(tr("微信正忙，请稍后重试。"), controller.errorMessage)
        assertEquals(0, polls)
        assertFalse(controller.isImporting)
    }

    @Test
    fun startImportMalformedReplyUsesFallback() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { envelope(JSONObject()) },
            stagingRoot = "/tmp/staging",
        )
        controller.startImport(MigrationConnectInfo(ticketId = "ticket-1", sessionId = "sess-1"))
        assertEquals(tr("无法启动局域网迁移"), controller.errorMessage)
        assertFalse(controller.isImporting)
    }

    @Test
    fun pollErrorStopsLoop() = runBlocking {
        val features = mutableListOf<String>()
        val controller = MigrationController(
            scope = this,
            call = { req ->
                val feature = req.getString("feature")
                features += feature
                when (feature) {
                    "migration_start" -> envelope(JSONObject().put("ok", true))
                    "migration_poll" -> errorEnvelope("busy")
                    else -> throw AssertionError("unexpected $feature")
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 0L },
        )
        controller.startImport(MigrationConnectInfo(ticketId = "ticket-1", sessionId = "sess-1"))
        controller.awaitPolling()
        assertEquals(tr("微信正忙，请稍后重试。"), controller.errorMessage)
        assertFalse(controller.isImporting)
        assertNull(controller.progress)
        assertEquals(listOf("migration_start", "migration_poll"), features)
    }

    @Test
    fun applyPollCachesMediaAndContinuesWhileActive() = runBlocking {
        val cached = mutableListOf<List<MigrationMediaImport>>()
        val controller = MigrationController(
            scope = this,
            call = { envelope(JSONObject().put("ok", true)) },
            stagingRoot = "/tmp/staging",
            onCacheMedia = { media -> cached += media; media.size },
        )
        val active = MigrationProgress(
            active = true,
            mediaImports = listOf(MigrationMediaImport("t1", "m1", 3, "/tmp/a.jpg")),
        )
        assertTrue(controller.applyPoll(active))
        assertEquals(1, controller.totalCachedMedia)
        assertEquals(1, cached.size)
        assertFalse(controller.applyPoll(MigrationProgress(active = false, finished = true)))
        assertEquals(1, cached.size)
    }

    @Test
    fun applyPollBatchFailureShowsErrorAndCancelsPhoneMigration() = runBlocking {
        val features = mutableListOf<String>()
        val controller = MigrationController(
            scope = this,
            call = { req -> features += req.getString("feature"); envelope(JSONObject().put("ok", true)) },
            stagingRoot = "/tmp/staging",
            onImportBatch = { _, _ -> throw IllegalStateException("db locked") },
        )
        val keep = controller.applyPoll(
            MigrationProgress(active = true, messages = listOf(JSONObject().put("localId", 1))),
        )
        assertFalse(keep)
        assertEquals(tr("写入本地聊天记录失败，请重试。"), controller.errorMessage)
        assertFalse(controller.isImporting)
        assertTrue(features.contains("migration_cancel"))
    }

    @Test
    fun applyPollErrorMessageStops() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { envelope(JSONObject().put("ok", true)) },
            stagingRoot = "/tmp/staging",
        )
        val keep = controller.applyPoll(
            MigrationProgress(active = true, errorMessage = "原手机已取消迁移", phaseLabel = "迁移中断"),
        )
        assertFalse(keep)
        assertEquals("原手机已取消迁移", controller.errorMessage)
        assertFalse(controller.isImporting)
    }

    @Test
    fun applyPollIdleInactiveStopsAndActiveEmptyContinues() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { envelope(JSONObject().put("ok", true)) },
            stagingRoot = "/tmp/staging",
        )
        assertTrue(controller.applyPoll(MigrationProgress(active = true)))
        assertFalse(controller.applyPoll(MigrationProgress(active = false)))
    }

    @Test
    fun cancelImportSendsMigrationCancelAndRefreshesProgress() = runBlocking {
        var pollCount = 0
        val features = mutableListOf<String>()
        val controller = MigrationController(
            scope = this,
            call = { req ->
                val feature = req.getString("feature")
                features += feature
                when (feature) {
                    "migration_start" -> envelope(JSONObject().put("ok", true))
                    "migration_poll" -> {
                        pollCount += 1
                        if (pollCount == 1) {
                            progressReply(JSONObject().put("active", true).put("phaseLabel", "正在接收聊天记录…"))
                        } else {
                            progressReply(JSONObject().put("active", false).put("cancelled", true).put("phaseLabel", "已停止导入"))
                        }
                    }
                    "migration_cancel" -> envelope(JSONObject().put("ok", true))
                    else -> throw AssertionError("unexpected $feature")
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 60_000L },
        )
        controller.startImport(MigrationConnectInfo(ticketId = "ticket-1", sessionId = "sess-1"))
        yield()
        assertTrue(controller.isImporting)
        controller.cancelImport()
        assertTrue(features.contains("migration_cancel"))
        assertFalse(controller.isImporting)
        assertEquals(true, controller.progress?.cancelled)
    }

    @Test
    fun cancelImportWhenMobileInitiatedNotifiesStopInsteadOfCancel() = runBlocking {
        var pollCount = 0
        val features = mutableListOf<String>()
        val notifyParams = mutableListOf<JSONObject>()
        val controller = MigrationController(
            scope = this,
            call = { req ->
                val feature = req.getString("feature")
                features += feature
                when (feature) {
                    "migration_accept_mobile" -> connectEnvelope(connectInfoJson("pc-ticket", "srv-9"))
                    "migration_poll" -> {
                        pollCount += 1
                        if (pollCount == 1) {
                            progressReply(JSONObject().put("active", true).put("phaseLabel", "正在接收手机导出的聊天记录…"))
                        } else {
                            progressReply(JSONObject().put("active", false).put("cancelled", true))
                        }
                    }
                    "migration_notify_stop" -> {
                        notifyParams += req.getJSONObject("params")
                        envelope(JSONObject().put("ok", true))
                    }
                    else -> throw AssertionError("unexpected $feature")
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 60_000L },
            nowSeconds = { 42L },
        )
        controller.acceptMobileExport(
            IncomingMobileMigrationEvent(op = 1, phoneIp = "192.168.1.9", contactName = "张三", scene = 100),
        )
        yield()
        controller.cancelImport()
        assertFalse(features.contains("migration_cancel"))
        assertEquals(1, notifyParams.size)
        assertEquals(19L, notifyParams[0].getLong("code"))
        assertEquals("srv-9", notifyParams[0].getString("server_id"))
        assertFalse(controller.isImporting)
    }

    @Test
    fun acceptMobileExportSendsExpectedAcceptEnvelope() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        var polls = 0
        val controller = MigrationController(
            scope = this,
            call = { req ->
                requests += req
                when (req.getString("feature")) {
                    "migration_accept_mobile" -> connectEnvelope(connectInfoJson("pc-1", "srv-1"))
                    "migration_poll" -> {
                        polls += 1
                        if (polls == 1) progressReply(JSONObject().put("active", true))
                        else progressReply(JSONObject().put("active", false).put("finished", true))
                    }
                    else -> throw AssertionError("unexpected ${req.getString("feature")}")
                }
            },
            stagingRoot = "/tmp/staging/",
            pollDelayMillis = { 0L },
            pcName = "MyPC",
            localIps = { listOf("192.168.1.5", "10.0.0.2") },
            nowSeconds = { 777L },
        )
        controller.acceptMobileExport(
            IncomingMobileMigrationEvent(op = 2, phoneIp = "192.168.1.9", contactName = "张三", scene = 5, serverId = "srv-phone"),
        )
        controller.awaitPolling()
        val accept = requests[0]
        assertEquals("migration_accept_mobile", accept.getString("feature"))
        val params = accept.getJSONObject("params")
        assertEquals(
            setOf("phone_ip", "contact_name", "scene", "pc_name", "wifi_name", "local_ips", "staging_dir"),
            params.keys().asSequence().toSet(),
        )
        assertEquals("192.168.1.9", params.getString("phone_ip"))
        assertEquals("张三", params.getString("contact_name"))
        assertEquals(5, params.getInt("scene"))
        assertEquals("MyPC", params.getString("pc_name"))
        assertEquals("", params.getString("wifi_name"))
        val ips = params.getJSONArray("local_ips")
        assertEquals(2, ips.length())
        assertEquals("192.168.1.5", ips.getString(0))
        assertEquals("10.0.0.2", ips.getString(1))
        assertEquals("/tmp/staging/litetalk-migration-pc-777", params.getString("staging_dir"))
        assertTrue(controller.initiatedFromMobile)
        assertEquals("srv-1", controller.activeMobileServerId)
        assertEquals("pc-1", controller.connectInfo?.ticketId)
        assertFalse(controller.isImporting)
    }

    @Test
    fun acceptMobileExportErrorMapsFallback() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { envelope(JSONObject()) },
            stagingRoot = "/tmp/staging",
        )
        controller.acceptMobileExport(IncomingMobileMigrationEvent(op = 1, phoneIp = "192.168.1.9"))
        assertEquals(tr("无法建立移动端聊天记录接收服务"), controller.errorMessage)
        assertFalse(controller.isImporting)
        assertTrue(controller.initiatedFromMobile)
        assertNull(controller.connectInfo)
    }

    @Test
    fun notifyMobileStopUsesExplicitServerIdAndCode() = runBlocking {
        var captured: JSONObject? = null
        val controller = MigrationController(
            scope = this,
            call = { req -> captured = req; envelope(JSONObject().put("ok", true)) },
            stagingRoot = "/tmp/staging",
        )
        controller.notifyMobileStop(code = 20, serverId = "srv-explicit")
        val request = captured!!
        assertEquals("migration_notify_stop", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(20L, params.getLong("code"))
        assertEquals("srv-explicit", params.getString("server_id"))
    }

    @Test
    fun notifyMobileStopSwallowsErrors() = runBlocking {
        val controller = MigrationController(
            scope = this,
            call = { throw RuntimeException("offline") },
            stagingRoot = "/tmp/staging",
        )
        controller.notifyMobileStop()
        assertNull(controller.errorMessage)
    }

    @Test
    fun disposeCancelsPollingLoop() = runBlocking {
        var polls = 0
        val controller = MigrationController(
            scope = this,
            call = { req ->
                if (req.getString("feature") == "migration_start") {
                    envelope(JSONObject().put("ok", true))
                } else {
                    polls += 1
                    progressReply(JSONObject().put("active", true))
                }
            },
            stagingRoot = "/tmp/staging",
            pollDelayMillis = { 60_000L },
        )
        controller.startImport(MigrationConnectInfo(ticketId = "t", sessionId = "s"))
        yield()
        assertEquals(1, polls)
        controller.dispose()
        yield()
        assertEquals(1, polls)
        controller.awaitPolling()
    }

    @Test
    fun migrationErrorMessageMapsRustCodes() {
        assertEquals(tr("当前未连接微信账号"), migrationErrorMessage("not_connected"))
        assertEquals(tr("微信正忙，请稍后重试。"), migrationErrorMessage("busy"))
        assertEquals(tr("微信连接当前不可用，请重新连接账号。"), migrationErrorMessage("invalid_state"))
        assertEquals(tr("无法连接微信，请检查网络后重试。"), migrationErrorMessage("transport_unavailable"))
        assertEquals(tr("操作已过期，请返回后重新进入。"), migrationErrorMessage("expired"))
        assertEquals(tr("操作已取消。"), migrationErrorMessage("cancelled"))
        assertEquals(tr("登录状态已失效，请重新连接微信账号。"), migrationErrorMessage("approval_required"))
        assertEquals(tr("登录状态已失效，请重新连接微信账号。"), migrationErrorMessage("session_rejected"))
        assertEquals(tr("功能暂不可用，请更新后重试。"), migrationErrorMessage("invalid_page"))
        assertEquals(tr("微信返回的数据无法识别，请稍后重试。"), migrationErrorMessage("malformed_reply"))
        assertEquals(tr("请求失败，请稍后重试。"), migrationErrorMessage(""))
        assertEquals("weird_code", migrationErrorMessage("weird_code"))
    }
}
