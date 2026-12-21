package dev.agentwechat.litetalk.settings

import dev.agentwechat.litetalk.workspace.AccountLogoutJournal
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 账号级请求与回执读取（AccountOperations）的宿主单测，字段与 Rust `Request` 变体一一对应。 */
class AccountOperationsTest {
    @Test
    fun logoutRequestMatchesTheRustVariant() {
        val body = AccountOperations.logoutRequest("wxid_abc", "0A-BC")
        assertEquals("logout", body.getString("action"))
        assertEquals("wxid_abc", body.getString("account"))
        assertEquals("0a-bc", body.getString("operation"))
        assertEquals(3, body.length())
    }

    @Test
    fun vaultRequestsCarryOnlyTheAction() {
        assertEquals("saved_status", AccountOperations.savedStatusRequest().getString("action"))
        assertEquals(1, AccountOperations.savedStatusRequest().length())
        assertEquals("remember", AccountOperations.rememberRequest().getString("action"))
        assertEquals("forget", AccountOperations.forgetRequest().getString("action"))
    }

    @Test
    fun savedKindIsTriState() {
        assertEquals(AccountOperations.SavedKind.SAVED, AccountOperations.savedKind(JSONObject().put("kind", "saved")))
        assertEquals(AccountOperations.SavedKind.NOT_SAVED, AccountOperations.savedKind(JSONObject().put("kind", "not_saved")))
        assertEquals(AccountOperations.SavedKind.VAULT_PROBLEM, AccountOperations.savedKind(JSONObject().put("kind", "vault_problem")))
        assertNull(AccountOperations.savedKind(JSONObject().put("kind", "error")))
    }

    @Test
    fun logoutReceiptReadsOnlyLogoutReplies() {
        val reply = JSONObject().put("kind", "logout").put(
            "logout",
            JSONObject().put("account", "wxid_abc").put("operation", "op")
                .put("outcome", "not_submitted").put("credentialsCleared", false),
        )
        val receipt = AccountOperations.logoutReceipt(reply)
        assertNotNull(receipt)
        assertEquals("wxid_abc", receipt!!.account)
        assertFalse(receipt.credentialsCleared)
        assertNull(AccountOperations.logoutReceipt(null))
        assertNull(AccountOperations.logoutReceipt(JSONObject().put("kind", "error")))
    }

    @Test
    fun restoreIsBlockedByAnyRecord() {
        assertFalse(AccountOperations.blocksRestore(null))
        assertEquals("已断开本机。", AccountOperations.logoutTitle(null))
        val record = AccountLogoutJournal.memory("wxid_abc").signOutLocally(retained = true)
        assertTrue(AccountOperations.blocksRestore(record))
        assertEquals(record.title, AccountOperations.logoutTitle(record))
    }

    @Test
    fun routeProbeReadsOnlyProbeReplies() {
        val probe = AccountOperations.routeProbe(
            JSONObject().put("kind", "direct_route_probe").put("short", true).put("long", false),
        )
        assertNotNull(probe)
        assertTrue(probe!!.shortReachable)
        assertFalse(probe.longReachable)
        assertNull(AccountOperations.routeProbe(null))
        assertNull(AccountOperations.routeProbe(JSONObject().put("kind", "error")))
    }

    @Test
    fun coverageNamesListEverySetBit() {
        assertEquals(emptyList<String>(), AccountOperations.coverageNames(0))
        assertEquals(listOf("主登录路由"), AccountOperations.coverageNames(0x01))
        assertEquals(listOf("短 IPv6", "长 IPv6"), AccountOperations.coverageNames(0x60))
        assertEquals(7, AccountOperations.coverageNames(0x7F).size)
    }

    @Test
    fun diagnosticsCombineCoverageAndProbe() {
        assertEquals("路由未包含已知接入点", AccountOperations.diagnostics(0, null))
        assertEquals("路由覆盖：主登录路由", AccountOperations.diagnostics(0x01, null))
        assertEquals(
            "路由覆盖：主登录路由；短连接可达，长连接不可达",
            AccountOperations.diagnostics(0x01, AccountOperations.RouteProbe(true, false)),
        )
    }
}