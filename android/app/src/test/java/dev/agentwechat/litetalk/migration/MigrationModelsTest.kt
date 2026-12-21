package dev.agentwechat.litetalk.migration

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationModelsTest {
    @Test
    fun inspectValidWeixinMigrationUri() {
        val qr = MigrationQrInspector.inspect("weixin://dl/chatmigrate?ip=192.168.1.7&port=9100&id=abc")
        assertEquals("weixin://dl/chatmigrate?ip=192.168.1.7&port=9100&id=abc", qr.rawUri)
        assertEquals("WeChat LAN Migration", qr.protocolKind)
        assertEquals("192.168.1.7", qr.hostHint)
        assertEquals(9100, qr.portHint)
        assertEquals("abc", qr.sessionId)
        assertTrue(qr.isValidMigrationQr)
    }

    @Test
    fun inspectWxchatmigrateSchemeWithHostAndSessionAliases() {
        val qr = MigrationQrInspector.inspect("wxchatmigrate://open?host=10.0.0.5&session=xyz")
        assertTrue(qr.isValidMigrationQr)
        assertEquals("10.0.0.5", qr.hostHint)
        assertEquals("xyz", qr.sessionId)
        assertNull(qr.portHint)
    }

    @Test
    fun inspectAcceptsUriContainingChatmigrationAndTicketAlias() {
        val qr = MigrationQrInspector.inspect("https://example.com/share?action=chatmigration&ticket=tk9")
        assertTrue(qr.isValidMigrationQr)
        assertEquals("WeChat LAN Migration", qr.protocolKind)
        assertEquals("tk9", qr.sessionId)
    }

    @Test
    fun inspectUnknownUriIsNotValid() {
        val qr = MigrationQrInspector.inspect(" https://example.com/hello ")
        assertEquals("https://example.com/hello", qr.rawUri)
        assertEquals("Unknown", qr.protocolKind)
        assertFalse(qr.isValidMigrationQr)
        assertNull(qr.hostHint)
        assertNull(qr.portHint)
        assertNull(qr.sessionId)
    }

    @Test
    fun inspectIgnoresInvalidPorts() {
        assertNull(MigrationQrInspector.inspect("weixin://dl/chatmigrate?port=70000").portHint)
        assertNull(MigrationQrInspector.inspect("weixin://dl/chatmigrate?port=abc").portHint)
        assertEquals(0, MigrationQrInspector.inspect("weixin://dl/chatmigrate?port=0").portHint)
    }

    @Test
    fun inspectDecodesUrlEncodedValues() {
        val qr = MigrationQrInspector.inspect("weixin://dl/chatmigrate?host=192.168.1.7&id=abc%20def")
        assertEquals("abc def", qr.sessionId)
    }

    @Test
    fun inspectTrimsWhitespaceOnlyUri() {
        val qr = MigrationQrInspector.inspect("   weixin://dl/chatmigrate   ")
        assertEquals("weixin://dl/chatmigrate", qr.rawUri)
        assertTrue(qr.isValidMigrationQr)
        assertTrue(qr.hostHint == null)
    }

    @Test
    fun stagingDirectoryNamesMatchIosConvention() {
        assertEquals(
            "/tmp/staging/litetalk-migration-ticket-1",
            MigrationStaging.phoneImportDir("/tmp/staging", "ticket-1"),
        )
        assertEquals(
            "/tmp/staging/litetalk-migration-ticket-1",
            MigrationStaging.phoneImportDir("/tmp/staging/", "ticket-1"),
        )
        assertEquals(
            "/tmp/staging/litetalk-migration-pc-777",
            MigrationStaging.mobileReceiveDir("/tmp/staging/", 777L),
        )
    }

    @Test
    fun incomingEventFromJsonParsesFieldsAndStableId() {
        val event = IncomingMobileMigrationEvent.fromJson(
            JSONObject()
                .put("op", 5L)
                .put("phoneIp", "192.168.1.9")
                .put("contactName", "张三")
                .put("scene", 3)
                .put("serverId", "server-abc")
                .put("createTime", 1234L),
        )
        assertEquals(5L, event.op)
        assertEquals("192.168.1.9", event.phoneIp)
        assertEquals("张三", event.contactName)
        assertEquals(3, event.scene)
        assertEquals("server-abc", event.serverId)
        assertEquals(1234L, event.createTime)
        assertEquals("5-server-abc-192.168.1.9-张三-1234", event.id)
    }

    @Test
    fun incomingEventAllowsMissingOptionalFields() {
        val event = IncomingMobileMigrationEvent.fromJson(JSONObject().put("op", 1))
        assertNull(event.phoneIp)
        assertNull(event.contactName)
        assertNull(event.serverId)
        assertEquals(0, event.scene)
        assertEquals("1----0", event.id)
    }

    @Test
    fun formatMigrationBytesUsesDecimalUnits() {
        assertEquals("0 B", formatMigrationBytes(0L))
        assertEquals("999 B", formatMigrationBytes(999L))
        assertEquals("1 KB", formatMigrationBytes(1000L))
        assertEquals("1.5 KB", formatMigrationBytes(1500L))
        assertEquals("100 KB", formatMigrationBytes(100_000L))
        assertEquals("1 MB", formatMigrationBytes(1_048_576L))
        assertEquals("2.5 GB", formatMigrationBytes(2_500_000_000L))
    }

    @Test
    fun progressDrainedAllIsFalseWhenOnlyMediaPresent() {
        val onlyMedia = MigrationProgress(
            active = true,
            mediaImports = listOf(MigrationMediaImport("t", "m", 1, "/tmp/x")),
        )
        assertFalse(onlyMedia.drainedAll)
        assertTrue(MigrationProgress(active = true).drainedAll)
    }

    @Test
    fun optNullableStringAndJsonArrayListHelpers() {
        val obj = JSONObject().put("a", "x").put("b", JSONObject.NULL)
        assertEquals("x", obj.optNullableString("a"))
        assertNull(obj.optNullableString("b"))
        assertNull(obj.optNullableString("missing"))
        val list = JSONArray().put(JSONObject().put("k", 1)).put(JSONObject.NULL).put(JSONObject().put("k", 2)).toJsonObjectList()
        assertEquals(listOf(1, 2), list.map { it.getInt("k") })
    }
}
