package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.workspace.bindFeatureRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the wire binding of feature calls.
 *
 * `enum Request` in rust/crates/protocol-bridge/src/session_ffi.rs is
 * `#[serde(tag = "action", deny_unknown_fields)]`: one key the target variant does not declare turns
 * the whole call into `invalid_request`. Binding `account`/`generation` unconditionally once made
 * every directory, contact and moments read fail on the device, so each action is checked here.
 */
@RunWith(AndroidJUnit4::class)
class FeatureRequestBindingTest {
    private fun keys(json: JSONObject) = json.keys().asSequence().toSet()

    private fun bound(action: String, vararg pairs: Pair<String, Any>) = bindFeatureRequest(
        JSONObject().put("action", action).apply { pairs.forEach { put(it.first, it.second) } },
        "session-account",
        77L,
    )

    @Test
    fun directoryBindsGenerationWithoutAccount() {
        val out = bound("directory", "contacts" to true, "rooms" to true)
        assertEquals(setOf("action", "contacts", "rooms", "generation"), keys(out))
        assertEquals(77L, out.getLong("generation"))
        assertFalse(out.has("account"))
    }

    @Test
    fun contactTakesNeitherBinding() {
        val out = bound("contact", "peer" to "wxid_1")
        assertEquals(setOf("action", "peer"), keys(out))
    }

    @Test
    fun generationOnlyReadsKeepTheirOwnKeys() {
        val actions = listOf(
            "directory_names", "contact_labels", "roster", "avatar_preview", "sync_openim_contacts",
            "moments_feed", "moments_detail", "moments_user_page",
        )
        for (action in actions) {
            val out = bound(action)
            assertEquals("$action must bind only the generation", setOf("action", "generation"), keys(out))
            assertEquals(77L, out.getLong("generation"))
        }
    }

    @Test
    fun cloudFavoriteReadsForceTheSessionAccount() {
        val out = bindFeatureRequest(
            JSONObject().put("action", "cloud_favorites_page").put("account", "caller-account").put("cursor", "c1"),
            "session-account",
            77L,
        )
        assertEquals(setOf("action", "account", "cursor", "generation"), keys(out))
        assertEquals("session-account", out.getString("account"))
        assertEquals("c1", out.getString("cursor"))
    }

    @Test
    fun cloudFavoriteWriteForcesTheSessionAccount() {
        val out = bindFeatureRequest(
            JSONObject().put("action", "cloud_favorite_write").put("account", "caller-account")
                .put("command", JSONObject().put("kind", "save_text")),
            "session-account",
            77L,
        )
        assertEquals("session-account", out.getString("account"))
        assertEquals(77L, out.getLong("generation"))
        assertEquals("save_text", out.getJSONObject("command").getString("kind"))
    }

    @Test
    fun callerInputIsNotMutated() {
        val input = JSONObject().put("action", "moments_feed").put("mode", "timeline")
        bindFeatureRequest(input, "session-account", 77L)
        assertEquals(setOf("action", "mode"), keys(input))
    }

    @Test
    fun unknownActionBindsGenerationOnly() {
        // A variant added on the Rust side without a Kotlin entry still reads as a generation-bound
        // call; only an explicitly listed action may drop or add a binding key.
        val out = bound("some_future_action")
        assertEquals(setOf("action", "generation"), keys(out))
    }

    @Test
    fun directoryNamesKeepsPeersAndBindsGenerationOnly() {
        // Rust `DirectoryNames { generation, peers }`：批量目录名读取只注入 generation，
        // 绝不带 account（deny_unknown_fields 会把多余的键整个请求拒掉）。
        val out = bound("directory_names", "peers" to listOf("peer_a", "peer_b"))
        assertEquals(setOf("action", "peers", "generation"), keys(out))
        assertEquals(77L, out.getLong("generation"))
        assertFalse(out.has("account"))
    }

    @Test
    fun notifyConversationReadBindsNeitherGenerationNorAccount() {
        // Rust `NotifyConversationRead { intent }`：已读回执只带 intent 本体，
        // account 在 intent 里（read_sync::Intent 自己声明），外层多余键会被拒。
        val intent = JSONObject()
            .put("account", "session-account")
            .put("confirmed_thread", "peer")
            .put("operation", "11111111-2222-3333-4444-555555555555")
            .put("boundary", JSONObject().put("thread", "peer").put("serverId", "1").put("throughTime", 100))
        val out = bound("notify_conversation_read", "intent" to intent)
        assertEquals(setOf("action", "intent"), keys(out))
        assertEquals("peer", out.getJSONObject("intent").getJSONObject("boundary").getString("thread"))
    }

    @Test
    fun newlyBoundAccountActionsTakeAccountAndGeneration() {
        // These variants gained an account field after the allowlists were first generated from 97
        // variants; leaving them out both dropped the session account and injected an invalid key.
        val actions = listOf(
            "cloud_favorite_catalog", "directory_tools", "moment_notices_read", "red_packet",
            "send_mini_program_card",
        )
        for (action in actions) {
            val out = bound(action)
            assertEquals("$action must bind account and generation", setOf("action", "account", "generation"), keys(out))
            assertEquals("session-account", out.getString("account"))
            assertEquals(77L, out.getLong("generation"))
        }
    }

    @Test
    fun renewRejectedTakesAccountWithoutGeneration() {
        val out = bound("renew_rejected")
        assertEquals(setOf("action", "account"), keys(out))
        assertEquals("session-account", out.getString("account"))
        assertFalse(out.has("generation"))
    }

    @Test
    fun newFriendReplyActionsTakeNeitherBinding() {
        for (action in listOf("reject_incoming_friend", "reply_incoming_friend")) {
            val out = bound(action)
            assertEquals("$action takes neither account nor generation", setOf("action"), keys(out))
        }
    }

    @Test
    fun groupEditingTakesNeitherBinding() {
        for (action in listOf("open_group_management", "edit_group")) {
            val out = bound(action)
            assertEquals("$action takes neither account nor generation", setOf("action"), keys(out))
        }
    }

    @Test
    fun groupCodeAndScopedWritesBindOnlyGeneration() {
        for (action in listOf("group_qrcode", "set_group_remark", "set_group_saved_to_contacts")) {
            val out = bound(action)
            assertEquals("$action binds only the generation", setOf("action", "generation"), keys(out))
            assertEquals(77L, out.getLong("generation"))
            assertFalse(out.has("account"))
        }
    }

    @Test
    fun contactWriteActionsTakeNeitherBinding() {
        for (action in listOf(
            "open_remark", "submit_remark", "open_contact_privacy", "submit_contact_privacy",
            "open_contact_removal", "submit_contact_removal",
        )) {
            val out = bound(action)
            assertEquals("$action takes neither account nor generation", setOf("action"), keys(out))
        }
    }
}
