package dev.agentwechat.litetalk.settings

import dev.agentwechat.litetalk.workspace.AccountLogoutJournal
import dev.agentwechat.litetalk.workspace.LogoutOutcome
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * Request builders and reply readers for the account-level actions on the
 * native host. Everything here is pure so the exact JSON can be host-tested.
 */
internal object AccountOperations {
    /**
     * Rust `Logout{account, operation}`. `operation` is echoed by the receipt and
     * is what lets the journal reject a late or foreign reply.
     */
    fun logoutRequest(account: String, operation: String): JSONObject = JSONObject()
        .put("action", "logout").put("account", account).put("operation", operation.lowercase())

    /** Rust `SavedStatus{}`; the reply is `{kind: saved|not_saved|vault_problem}`. */
    fun savedStatusRequest(): JSONObject = JSONObject().put("action", "saved_status")

    /** Rust `Remember{}`: keep the login on this device. Needs an active session. */
    fun rememberRequest(): JSONObject = JSONObject().put("action", "remember")

    /** Rust `Forget{}`: drop the remembered login; the enrollment itself stays. */
    fun forgetRequest(): JSONObject = JSONObject().put("action", "forget")

    enum class SavedKind(val wire: String) {
        SAVED("saved"), NOT_SAVED("not_saved"), VAULT_PROBLEM("vault_problem");

        companion object {
            fun fromWire(value: String): SavedKind? = entries.firstOrNull { it.wire == value }
        }
    }

    /** Tri-state: null when the reply was not a vault reply at all. */
    fun savedKind(reply: JSONObject): SavedKind? = SavedKind.fromWire(reply.optString("kind"))

    /**
     * Outcome of a logout reply for the journal: a `logout` receipt, or null when
     * the host answered anything else (the journal then records `unknown`).
     */
    fun logoutReceipt(reply: JSONObject?): AccountLogoutJournal.Receipt? = when {
        reply == null -> null
        reply.optString("kind") == "logout" -> AccountLogoutJournal.receiptOf(reply)
        else -> null
    }

    /** The user-facing line for a settled or unresolved logout record. */
    fun logoutTitle(record: AccountLogoutJournal.Record?): String = record?.title ?: tr("已断开本机。")

    /** Any stored record, settled or not, keeps the account from restoring automatically. */
    fun blocksRestore(record: AccountLogoutJournal.Record?): Boolean = record != null

    /** Parses the `direct_route_probe` reply: null when it is not a probe reply. */
    class RouteProbe(val shortReachable: Boolean, val longReachable: Boolean)

    fun routeProbe(reply: JSONObject?): RouteProbe? {
        if (reply == null || reply.optString("kind") != "direct_route_probe") return null
        return RouteProbe(reply.optBoolean("short", false), reply.optBoolean("long", false))
    }

    /** Human-readable list of the XM_DIRECT_ROUTE_* bits that are set in [coverage]. */
    fun coverageNames(coverage: Int): List<String> {
        val names = ArrayList<String>()
        if (coverage and 0x01 != 0) names += tr("主登录路由")
        if (coverage and 0x02 != 0) names += tr("头像")
        if (coverage and 0x04 != 0) names += tr("表情")
        if (coverage and 0x08 != 0) names += tr("企业微信媒体")
        if (coverage and 0x10 != 0) names += tr("视频号封面")
        if (coverage and 0x20 != 0) names += tr("短 IPv6")
        if (coverage and 0x40 != 0) names += tr("长 IPv6")
        return names
    }

    /** Diagnostic summary for one account; [probe] null means the probe was not run. */
    fun diagnostics(coverage: Int, probe: RouteProbe?): String {
        val names = coverageNames(coverage)
        val routes = if (names.isEmpty()) tr("路由未包含已知接入点") else tr("路由覆盖：{0}", names.joinToString("、"))
        if (probe == null) return routes
        val short = if (probe.shortReachable) tr("短连接可达") else tr("短连接不可达")
        val long = if (probe.longReachable) tr("长连接可达") else tr("长连接不可达")
        return "$routes；$short，$long"
    }
}