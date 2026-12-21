package dev.agentwechat.litetalk.contacts

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.pyui.PyTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** UI state-machine checks: ambiguous/unknown outcomes lock the dialog without auto-retrying. */
@RunWith(AndroidJUnit4::class)
class ContactWriteDialogsTest {
    @get:Rule
    val composeTestRule = createComposeRule()

    private val account = "wxid_me"
    private val peer = "wxid_peer"
    private val version = "a".repeat(64)

    private fun removalOpened() = JSONObject().put("kind", "contactRemoval").put(
        "contactRemoval", JSONObject().put("version", version).put("member", true),
    )

    @Test
    fun removalNeedsReviewBlocksDeleteAndDoesNotRetry() {
        val calls = mutableListOf<String>()
        var removed = false
        composeTestRule.setContent {
            PyTheme {
                ContactRemovalDialog(
                    account = account,
                    peer = peer,
                    displayName = "测试联系人",
                    call = { request ->
                        val action = request.getString("action")
                        calls += action
                        when (action) {
                            "open_contact_removal" -> removalOpened()
                            "submit_contact_removal" -> JSONObject()
                                .put("kind", "removal_outcome")
                                .put("removalOutcome", JSONObject()
                                    .put("status", "needs_review")
                                    .put("approvalRequired", false)
                                    .put("observed", JSONObject.NULL))
                            else -> error("unexpected request: $request")
                        }
                    },
                    onDismiss = {},
                    onRemoved = { removed = true },
                )
            }
        }
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodesWithText("正在核对好友关系…").fetchSemanticsNodes().isEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("删除").assertIsEnabled()
        composeTestRule.onNodeWithText("删除").performClick()
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodesWithText("请关闭对话框后重新打开核对", substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("删除").assertIsNotEnabled()
        assertEquals(listOf("open_contact_removal", "submit_contact_removal"), calls)
        assertFalse(removed)
    }

    @Test
    fun remarkUnknownOutcomeLocksSaveAndDoesNotRetry() {
        val calls = mutableListOf<String>()
        composeTestRule.setContent {
            PyTheme {
                ContactRemarkDialog(
                    account = account,
                    peer = peer,
                    displayName = "测试联系人",
                    call = { request ->
                        val action = request.getString("action")
                        calls += action
                        when (action) {
                            "open_remark" -> JSONObject().put("kind", "remark").put(
                                "remark", JSONObject().put("remark", "旧备注").put("version", version),
                            )
                            "submit_remark" -> JSONObject().put("kind", "error").put("error", "protocol_error")
                            else -> error("unexpected request: $request")
                        }
                    },
                    onDismiss = {},
                )
            }
        }
        composeTestRule.waitUntil(5_000) {
            composeTestRule.onAllNodesWithText("正在读取当前备注…").fetchSemanticsNodes().isEmpty()
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNode(hasSetTextAction()).performTextReplacement("新备注")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("保存").assertIsEnabled()
        composeTestRule.onNodeWithText("保存").performClick()
        composeTestRule.waitUntil(5_000) { calls.size == 2 }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("保存").assertIsNotEnabled()
        assertEquals(listOf("open_remark", "submit_remark"), calls)
    }
}
