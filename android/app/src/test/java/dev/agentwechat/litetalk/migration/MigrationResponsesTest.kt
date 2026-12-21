package dev.agentwechat.litetalk.migration

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationResponsesTest {
    private fun envelope(field: String, value: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put(field, value))

    private fun <T> MigrationResult<T>.valueOrThrow(): T = when (this) {
        is MigrationResult.Ok -> value
        is MigrationResult.Error -> throw AssertionError("expected Ok, got Error($message)")
    }

    private fun <T> MigrationResult<T>.errorOrThrow(): String = when (this) {
        is MigrationResult.Ok -> throw AssertionError("expected Error, got Ok($value)")
        is MigrationResult.Error -> message
    }

    @Test
    fun inspectQrParsesCamelCaseSummary() {
        val reply = envelope(
            "migrationQr",
            JSONObject()
                .put("rawUri", "weixin://dl/chatmigrate?ip=192.168.1.7&port=9100&id=abc")
                .put("protocolKind", "WeChat LAN Migration")
                .put("hostHint", "192.168.1.7")
                .put("portHint", 9100)
                .put("sessionId", "abc")
                .put("isValidMigrationQr", true),
        )
        val qr = MigrationResponses.inspectQr(reply).valueOrThrow()
        assertEquals("weixin://dl/chatmigrate?ip=192.168.1.7&port=9100&id=abc", qr.rawUri)
        assertEquals("WeChat LAN Migration", qr.protocolKind)
        assertEquals("192.168.1.7", qr.hostHint)
        assertEquals(9100, qr.portHint)
        assertEquals("abc", qr.sessionId)
        assertTrue(qr.isValidMigrationQr)
    }

    @Test
    fun inspectQrTreatsNullHintsAsAbsent() {
        val reply = envelope(
            "migrationQr",
            JSONObject()
                .put("rawUri", "https://example.com")
                .put("protocolKind", "Unknown")
                .put("hostHint", JSONObject.NULL)
                .put("portHint", JSONObject.NULL)
                .put("isValidMigrationQr", false),
        )
        val qr = MigrationResponses.inspectQr(reply).valueOrThrow()
        assertNull(qr.hostHint)
        assertNull(qr.portHint)
        assertNull(qr.sessionId)
        assertFalse(qr.isValidMigrationQr)
    }

    @Test
    fun inspectQrWithoutBodyIsMalformedReply() {
        val reply = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject())
        assertEquals("malformed_reply", MigrationResponses.inspectQr(reply).errorOrThrow())
    }

    @Test
    fun errorKindReturnsRustErrorCode() {
        val reply = JSONObject().put("kind", "error").put("error", "busy")
        assertEquals("busy", MigrationResponses.inspectQr(reply).errorOrThrow())
        assertEquals("busy", MigrationResponses.start(reply).errorOrThrow())
        assertEquals("busy", MigrationResponses.poll(reply).errorOrThrow())
        assertEquals("busy", MigrationResponses.cancel(reply).errorOrThrow())
    }

    @Test
    fun errorKindWithBlankMessageIsMalformedReply() {
        val reply = JSONObject().put("kind", "error").put("error", "  ")
        assertEquals("malformed_reply", MigrationResponses.poll(reply).errorOrThrow())
    }

    @Test
    fun unknownKindAndMissingPayloadAreRejected() {
        assertEquals(
            "unexpected_kind",
            MigrationResponses.poll(JSONObject().put("kind", "somethingElse")).errorOrThrow(),
        )
        assertEquals(
            "malformed_reply",
            MigrationResponses.poll(JSONObject().put("kind", "mobileFeature")).errorOrThrow(),
        )
    }

    @Test
    fun resolveQrParsesConnectInfo() {
        val reply = envelope(
            "migrationConnectInfo",
            JSONObject()
                .put("ticketId", "ticket-1")
                .put("sessionId", "sess-1")
                .put("sourceDeviceName", "iPhone 16")
                .put("sourceAccount", "wxid_src")
                .put("ownAccount", "wxid_me")
                .put("accountMatches", true)
                .put("wifiName", "HomeWiFi")
                .put("estimatedBytes", 1048576L)
                .put("endpoints", JSONArray().put("192.168.1.7:9100").put("192.168.1.7:9101"))
                .put("scene", 100)
                .put("protocolKind", "WeChat LAN Migration"),
        )
        val info = MigrationResponses.resolveQr(reply).valueOrThrow()
        assertEquals("ticket-1", info.ticketId)
        assertEquals("sess-1", info.sessionId)
        assertEquals("iPhone 16", info.sourceDeviceName)
        assertEquals("wxid_src", info.sourceAccount)
        assertEquals("wxid_me", info.ownAccount)
        assertTrue(info.accountMatches)
        assertEquals("HomeWiFi", info.wifiName)
        assertEquals(1048576L, info.estimatedBytes)
        assertEquals(listOf("192.168.1.7:9100", "192.168.1.7:9101"), info.endpoints)
        assertEquals(100, info.scene)
        assertEquals("WeChat LAN Migration", info.protocolKind)
    }

    @Test
    fun connectInfoDefaultsWhenOptionalFieldsMissing() {
        val reply = envelope(
            "migrationConnectInfo",
            JSONObject().put("ticketId", "t").put("sessionId", "s"),
        )
        val info = MigrationResponses.acceptMobile(reply).valueOrThrow()
        assertFalse(info.accountMatches)
        assertEquals(0L, info.estimatedBytes)
        assertTrue(info.endpoints.isEmpty())
        assertEquals(0, info.scene)
        assertEquals("", info.sourceDeviceName)
    }

    @Test
    fun resolveQrAndAcceptMobileNeedConnectInfoBody() {
        val empty = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", true))
        assertEquals("malformed_reply", MigrationResponses.resolveQr(empty).errorOrThrow())
        assertEquals("malformed_reply", MigrationResponses.acceptMobile(empty).errorOrThrow())
    }

    @Test
    fun startRequiresOkTrue() {
        val good = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", true))
        val bad = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", false))
        val missing = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject())
        assertEquals(Unit, MigrationResponses.start(good).valueOrThrow())
        assertEquals("malformed_reply", MigrationResponses.start(bad).errorOrThrow())
        assertEquals("malformed_reply", MigrationResponses.start(missing).errorOrThrow())
    }

    @Test
    fun pollParsesFullProgressAndDerivedValues() {
        val reply = envelope(
            "migrationProgress",
            JSONObject()
                .put("active", true)
                .put("phase", "receiving")
                .put("phaseLabel", "正在接收聊天记录")
                .put("receivedBytes", 512L)
                .put("totalBytes", 1024L)
                .put("totalSessions", 4)
                .put("completedSessions", 2)
                .put("currentSessionName", "Alice")
                .put("importedMessages", 33)
                .put("importedMediaFiles", 4)
                .put("speedBytesPerSec", 2048L)
                .put("errorMessage", JSONObject.NULL)
                .put("finished", false)
                .put("cancelled", false)
                .put("messages", JSONArray().put(JSONObject().put("localId", 2)).put(JSONObject().put("localId", 1)))
                .put("sessionTitles", JSONObject().put("t1", "Alice").put("t2", "Bob"))
                .put(
                    "mediaImports",
                    JSONArray().put(
                        JSONObject()
                            .put("threadId", "t1")
                            .put("serverOrLocalId", "m1")
                            .put("mediaType", 3)
                            .put("filePath", "/tmp/a.jpg"),
                    ),
                ),
        )
        val p = MigrationResponses.poll(reply).valueOrThrow()
        assertTrue(p.active)
        assertEquals("receiving", p.phase)
        assertEquals("正在接收聊天记录", p.phaseLabel)
        assertEquals(512L, p.receivedBytes)
        assertEquals(1024L, p.totalBytes)
        assertEquals(4, p.totalSessions)
        assertEquals(2, p.completedSessions)
        assertEquals("Alice", p.currentSessionName)
        assertEquals(33, p.importedMessages)
        assertEquals(4, p.importedMediaFiles)
        assertEquals(2048L, p.speedBytesPerSec)
        assertNull(p.errorMessage)
        assertFalse(p.finished)
        assertFalse(p.cancelled)
        assertEquals(listOf(2, 1), p.messages.map { it.getInt("localId") })
        assertEquals(mapOf("t1" to "Alice", "t2" to "Bob"), p.sessionTitles)
        assertEquals(1, p.mediaImports.size)
        assertEquals("t1", p.mediaImports[0].threadId)
        assertEquals("m1", p.mediaImports[0].serverOrLocalId)
        assertEquals(3, p.mediaImports[0].mediaType)
        assertEquals("/tmp/a.jpg", p.mediaImports[0].filePath)
        assertFalse(p.drainedAll)
        assertEquals(0.5f, p.progressFraction, 0.0001f)
    }

    @Test
    fun minimalProgressUsesDefaultsAndIsDrained() {
        val p = MigrationResponses.poll(envelope("migrationProgress", JSONObject())).valueOrThrow()
        assertFalse(p.active)
        assertEquals("", p.phase)
        assertEquals(0L, p.receivedBytes)
        assertNull(p.errorMessage)
        assertTrue(p.messages.isEmpty())
        assertTrue(p.sessionTitles.isEmpty())
        assertTrue(p.mediaImports.isEmpty())
        assertTrue(p.drainedAll)
        assertEquals(0f, p.progressFraction, 0.0001f)
    }

    @Test
    fun progressFractionClampsAndToleratesZeroTotal() {
        val over = MigrationProgress(totalBytes = 100L, receivedBytes = 400L)
        assertEquals(1f, over.progressFraction, 0.0001f)
        val negative = MigrationProgress(totalBytes = 100L, receivedBytes = -5L)
        assertEquals(0f, negative.progressFraction, 0.0001f)
        val zero = MigrationProgress(totalBytes = 0L, receivedBytes = 400L)
        assertEquals(0f, zero.progressFraction, 0.0001f)
    }

    @Test
    fun progressErrorMessageAndCancelledFlagsAreParsed() {
        val reply = envelope(
            "migrationProgress",
            JSONObject()
                .put("active", false)
                .put("cancelled", true)
                .put("finished", true)
                .put("errorMessage", "原手机已取消迁移"),
        )
        val p = MigrationResponses.poll(reply).valueOrThrow()
        assertEquals("原手机已取消迁移", p.errorMessage)
        assertTrue(p.cancelled)
        assertTrue(p.finished)
    }

    @Test
    fun cancelAndNotifyStopAcceptAnyMobileFeatureBody() {
        val ok = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", true))
        val empty = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject())
        assertEquals(Unit, MigrationResponses.cancel(ok).valueOrThrow())
        assertEquals(Unit, MigrationResponses.notifyStop(ok).valueOrThrow())
        assertEquals(Unit, MigrationResponses.cancel(empty).valueOrThrow())
        assertEquals(Unit, MigrationResponses.notifyStop(empty).valueOrThrow())
        val err = JSONObject().put("kind", "error").put("error", "not_connected")
        assertEquals("not_connected", MigrationResponses.cancel(err).errorOrThrow())
    }

    @Test
    fun parseMediaImportUsesDefaults() {
        val media = MigrationResponses.parseMediaImport(JSONObject().put("threadId", "t"))
        assertEquals("t", media.threadId)
        assertEquals("", media.serverOrLocalId)
        assertEquals(0, media.mediaType)
        assertEquals("", media.filePath)
    }
}
