package dev.agentwechat.litetalk.migration

import org.json.JSONArray
import org.json.JSONObject

/**
 * mobile_feature envelopes for the chat-migration commands.
 *
 * Feature names and params come from MobileFeatureCommand in
 * rust/crates/protocol-bridge/src/mobile_features.rs:773-805. The host `bindFeatureRequest`
 * adds `generation` (and account) itself, so those keys are deliberately absent here.
 */
internal object MigrationRequests {
    private const val ACTION = "mobile_feature"

    private fun envelope(feature: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION)
            .put("feature", feature)
            .put("params", params)

    fun inspectQr(rawUri: String): JSONObject =
        envelope("migration_inspect_qr", JSONObject().put("raw_uri", rawUri))

    fun resolveQr(rawUri: String): JSONObject =
        envelope("migration_resolve_qr", JSONObject().put("raw_uri", rawUri))

    fun start(ticketId: String, stagingDir: String): JSONObject =
        envelope(
            "migration_start",
            JSONObject()
                .put("ticket_id", ticketId)
                .put("staging_dir", stagingDir),
        )

    fun poll(): JSONObject = envelope("migration_poll", JSONObject())

    fun cancel(): JSONObject = envelope("migration_cancel", JSONObject())

    fun acceptMobile(
        phoneIp: String = "",
        contactName: String = "",
        scene: Int = 0,
        pcName: String = "LiteTalk",
        wifiName: String = "",
        localIps: List<String> = emptyList(),
        stagingDir: String,
    ): JSONObject {
        val ips = JSONArray()
        localIps.forEach { ips.put(it) }
        return envelope(
            "migration_accept_mobile",
            JSONObject()
                .put("phone_ip", phoneIp)
                .put("contact_name", contactName)
                .put("scene", scene)
                .put("pc_name", pcName)
                .put("wifi_name", wifiName)
                .put("local_ips", ips)
                .put("staging_dir", stagingDir),
        )
    }

    fun notifyStop(code: Long = 19, serverId: String = ""): JSONObject =
        envelope(
            "migration_notify_stop",
            JSONObject()
                .put("code", code)
                .put("server_id", serverId),
        )
}
