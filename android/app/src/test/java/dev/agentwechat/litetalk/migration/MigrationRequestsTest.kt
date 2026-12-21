package dev.agentwechat.litetalk.migration

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MigrationRequestsTest {
    private fun keys(obj: JSONObject): Set<String> = obj.keys().asSequence().toSet()

    private fun assertEnvelope(request: JSONObject, feature: String): JSONObject {
        assertEquals(setOf("action", "feature", "params"), keys(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals(feature, request.getString("feature"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        return request.getJSONObject("params")
    }

    @Test
    fun inspectQrUsesMigrationInspectQrFeatureWithRawUri() {
        val params = assertEnvelope(
            MigrationRequests.inspectQr("weixin://dl/chatmigrate?ip=1.2.3.4&port=9"),
            "migration_inspect_qr",
        )
        assertEquals(setOf("raw_uri"), keys(params))
        assertEquals("weixin://dl/chatmigrate?ip=1.2.3.4&port=9", params.getString("raw_uri"))
    }

    @Test
    fun resolveQrUsesMigrationResolveQrFeatureWithRawUri() {
        val params = assertEnvelope(
            MigrationRequests.resolveQr("weixin://dl/chatmigrate?id=abc"),
            "migration_resolve_qr",
        )
        assertEquals(setOf("raw_uri"), keys(params))
        assertEquals("weixin://dl/chatmigrate?id=abc", params.getString("raw_uri"))
    }

    @Test
    fun startUsesTicketIdAndStagingDir() {
        val params = assertEnvelope(
            MigrationRequests.start("mig-1-abcd", "/data/cache/litetalk-migration-mig-1-abcd"),
            "migration_start",
        )
        assertEquals(setOf("ticket_id", "staging_dir"), keys(params))
        assertEquals("mig-1-abcd", params.getString("ticket_id"))
        assertEquals("/data/cache/litetalk-migration-mig-1-abcd", params.getString("staging_dir"))
    }

    @Test
    fun pollAndCancelHaveEmptyParams() {
        val poll = assertEnvelope(MigrationRequests.poll(), "migration_poll")
        assertTrue(poll.length() == 0)
        val cancel = assertEnvelope(MigrationRequests.cancel(), "migration_cancel")
        assertTrue(cancel.length() == 0)
    }

    @Test
    fun acceptMobileCarriesEveryFieldInSnakeCase() {
        val params = assertEnvelope(
            MigrationRequests.acceptMobile(
                phoneIp = "192.168.1.9",
                contactName = "张三",
                scene = 100,
                pcName = "MyPC",
                wifiName = "HomeWiFi",
                localIps = listOf("192.168.1.5", "10.0.0.2"),
                stagingDir = "/tmp/staging/litetalk-migration-pc-7",
            ),
            "migration_accept_mobile",
        )
        assertEquals(
            setOf("phone_ip", "contact_name", "scene", "pc_name", "wifi_name", "local_ips", "staging_dir"),
            keys(params),
        )
        assertEquals("192.168.1.9", params.getString("phone_ip"))
        assertEquals("张三", params.getString("contact_name"))
        assertEquals(100, params.getInt("scene"))
        assertEquals("MyPC", params.getString("pc_name"))
        assertEquals("HomeWiFi", params.getString("wifi_name"))
        assertEquals(JSONArray(listOf("192.168.1.5", "10.0.0.2")).toString(), params.getJSONArray("local_ips").toString())
        assertEquals("/tmp/staging/litetalk-migration-pc-7", params.getString("staging_dir"))
    }

    @Test
    fun acceptMobileHasSensibleDefaults() {
        val params = assertEnvelope(
            MigrationRequests.acceptMobile(stagingDir = "/tmp/s"),
            "migration_accept_mobile",
        )
        assertEquals("", params.getString("phone_ip"))
        assertEquals("", params.getString("contact_name"))
        assertEquals(0, params.getInt("scene"))
        assertEquals("LiteTalk", params.getString("pc_name"))
        assertEquals("", params.getString("wifi_name"))
        assertEquals(0, params.getJSONArray("local_ips").length())
    }

    @Test
    fun notifyStopDefaultsToCode19AndEmptyServerId() {
        val params = assertEnvelope(MigrationRequests.notifyStop(), "migration_notify_stop")
        assertEquals(setOf("code", "server_id"), keys(params))
        assertEquals(19L, params.getLong("code"))
        assertEquals("", params.getString("server_id"))
    }

    @Test
    fun notifyStopCarriesExplicitCodeAndServerId() {
        val params = assertEnvelope(
            MigrationRequests.notifyStop(code = 20, serverId = "server-9"),
            "migration_notify_stop",
        )
        assertEquals(20L, params.getLong("code"))
        assertEquals("server-9", params.getString("server_id"))
    }

    @Test
    fun allFeatureNamesMatchRustSnakeCaseVariants() {
        val names = listOf(
            MigrationRequests.inspectQr("u"),
            MigrationRequests.resolveQr("u"),
            MigrationRequests.start("t", "d"),
            MigrationRequests.poll(),
            MigrationRequests.cancel(),
            MigrationRequests.acceptMobile(stagingDir = "d"),
            MigrationRequests.notifyStop(),
        ).map { it.getString("feature") }
        assertEquals(
            listOf(
                "migration_inspect_qr",
                "migration_resolve_qr",
                "migration_start",
                "migration_poll",
                "migration_cancel",
                "migration_accept_mobile",
                "migration_notify_stop",
            ),
            names,
        )
    }
}
