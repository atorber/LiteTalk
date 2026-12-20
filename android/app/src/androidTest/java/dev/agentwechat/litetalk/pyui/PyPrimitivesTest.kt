package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * client-ui 原语在安卓端的语义回归测试。
 *
 * 只断言无障碍语义与命中区，不依赖网络、账号或真实数据；所有会跑动画的组件一律传
 * `animationsEnabled = false`，让测试在系统「移除动画」开或关的机器上都确定性通过。
 *
 * 依赖：`androidTestImplementation("androidx.compose.ui:ui-test-junit4")`
 * （版本由 compose-bom 2024.10.01 管理），需要在 app/build.gradle.kts 里补上。
 */
@RunWith(AndroidJUnit4::class)
class PyPrimitivesTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // —— PyIconButton ——

    @Test
    fun iconButton_labelBecomesContentDescription() {
        composeTestRule.setContent {
            PyTheme {
                PyIconButton(label = "关闭", onClick = {}, icon = PyIcons.close)
            }
        }

        composeTestRule.onNodeWithContentDescription("关闭").assertExists()
    }

    @Test
    fun iconButton_hitTargetIsAtLeastMinTouchEvenWhenVisualIsSmaller() {
        composeTestRule.setContent {
            PyTheme {
                PyIconButton(
                    label = "更多",
                    onClick = {},
                    icon = PyIcons.more,
                    size = PyIconButtonSize.TwoXs,
                )
            }
        }

        composeTestRule.onNodeWithContentDescription("更多")
            .assertWidthIsAtLeast(PyDim.minTouch)
            .assertHeightIsAtLeast(PyDim.minTouch)
    }

    @Test
    fun iconButton_disabledIsNotEnabledAndSwallowsClicks() {
        var clicks = 0
        composeTestRule.setContent {
            PyTheme {
                PyIconButton(
                    label = "删除",
                    onClick = { clicks += 1 },
                    icon = PyIcons.close,
                    enabled = false,
                )
            }
        }

        composeTestRule.onNodeWithContentDescription("删除").assertIsNotEnabled()
        composeTestRule.onNodeWithContentDescription("删除").performClick()
        assertEquals(0, clicks)
    }

    // —— PySwitch ——

    @Test
    fun switch_exposesSwitchRoleAndCheckedState() {
        var toggled: Boolean? = null
        composeTestRule.setContent {
            PyTheme {
                PySwitch(
                    checked = true,
                    onCheckedChange = { toggled = it },
                    label = "消息免打扰",
                    animationsEnabled = false,
                )
            }
        }

        val node = composeTestRule.onNodeWithContentDescription("消息免打扰")
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已开启"))

        node.performClick()
        assertEquals(false, toggled)
    }

    @Test
    fun switch_unknownHidesSwitchSemanticsAndShowsDash() {
        composeTestRule.setContent {
            PyTheme {
                PySwitch(
                    checked = false,
                    onCheckedChange = {},
                    unknown = true,
                    label = "同步状态",
                    animationsEnabled = false,
                )
            }
        }

        composeTestRule
            .onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertCountEquals(0)
        composeTestRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
            .assertCountEquals(0)
        composeTestRule.onNodeWithText("−").assertExists()
        composeTestRule
            .onNodeWithContentDescription("同步状态")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未知"))
    }

    @Test
    fun switch_loadingIsNotEnabledAndKeepsState() {
        var changes = 0
        composeTestRule.setContent {
            PyTheme {
                PySwitch(
                    checked = true,
                    onCheckedChange = { changes += 1 },
                    loading = true,
                    label = "自动下载",
                    animationsEnabled = false,
                )
            }
        }

        val node = composeTestRule.onNodeWithContentDescription("自动下载")
        node.assertIsNotEnabled()
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已开启，加载中"))

        node.performClick()
        assertEquals(0, changes)
    }

    // —— PyNotice / PyErrorNotice ——

    @Test
    fun notice_plainToneUsesPoliteLiveRegion() {
        composeTestRule.setContent {
            PyTheme {
                PyNotice(title = "已连接", content = "正在同步消息")
            }
        }

        composeTestRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assertExists()
        composeTestRule.onNodeWithText("已连接").assertExists()
        composeTestRule
            .onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
            .assertCountEquals(0)
    }

    @Test
    fun notice_errorToneUsesAssertiveLiveRegion() {
        composeTestRule.setContent {
            PyTheme {
                PyNotice(title = "发送失败", content = "网络不可用", tone = PyNoticeTone.Error)
            }
        }

        composeTestRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
            .assertExists()
    }

    @Test
    fun errorNotice_usesAssertiveLiveRegion() {
        composeTestRule.setContent {
            PyTheme {
                PyErrorNotice(text = "连接已断开")
            }
        }

        composeTestRule
            .onNode(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
            .assertExists()
        composeTestRule.onNodeWithText("连接已断开").assertExists()
    }

    // —— PySpinner / PyPlayBadge ——

    @Test
    fun spinner_withLabelIsPoliteLiveRegion() {
        composeTestRule.setContent {
            PyTheme {
                PySpinner(label = "加载中", animationsEnabled = false)
            }
        }

        composeTestRule
            .onNodeWithContentDescription("加载中")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test
    fun spinner_withoutLabelIsHiddenFromAccessibility() {
        composeTestRule.setContent {
            PyTheme {
                Row {
                    PySpinner(animationsEnabled = false)
                    Text(text = "正文")
                }
            }
        }

        composeTestRule.onNodeWithText("正文").assertExists()
        composeTestRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
            .assertCountEquals(0)
    }

    @Test
    fun playBadge_isHiddenFromAccessibility() {
        composeTestRule.setContent {
            PyTheme {
                PyPlayBadge()
            }
        }

        composeTestRule
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription))
            .assertCountEquals(0)
    }

    @Test
    fun progressRing_keepsCenterContentReadable() {
        composeTestRule.setContent {
            PyTheme {
                PyProgressRing(
                    progress = 0.5f,
                    animationsEnabled = false,
                    content = { Text(text = "50%") },
                )
            }
        }

        composeTestRule.onNodeWithText("50%").assertExists()
    }

    // —— PyIconRegistry ——

    @Test
    fun iconRegistry_unknownNameReturnsNullAndFallbackIsChat() {
        assertNull(PyIconRegistry.get("definitely-not-an-icon"))
        assertSame(PyIcons.messages, PyIconRegistry.fallback)
        assertTrue(PyIconRegistry.all.isNotEmpty())
    }

    @Test
    fun iconRegistry_coversEveryClientUiName() {
        val required = listOf(
            "moments", "pin", "muted", "forward", "recall", "undo", "copy", "quote", "select",
            "trash", "download", "wifi", "image", "voice", "file", "play", "pause", "close",
            "more", "chevronRight", "add", "check", "warning", "search", "refresh", "settings",
            "contacts", "messages", "favorites", "back",
        )

        required.forEach { name ->
            assertTrue("注册表缺少图标：$name", PyIconRegistry.all.containsKey(name))
        }
    }

    @Test
    fun pyIcon_unknownNameStillRendersWithDescription() {
        composeTestRule.setContent {
            PyTheme {
                PyIcon(name = "definitely-not-an-icon", contentDescription = "未知图标")
            }
        }

        composeTestRule.onNodeWithContentDescription("未知图标").assertExists()
    }

    // —— PyHorizontalScroller ——

    @Test
    fun horizontalScroller_hidesArrowsWhenContentFits() {
        composeTestRule.setContent {
            PyTheme {
                PyHorizontalScroller(
                    scrollLeftLabel = "向左滚动",
                    scrollRightLabel = "向右滚动",
                    modifier = Modifier.width(300.dp),
                    showArrows = true,
                ) {
                    items(3) { index ->
                        Box(modifier = Modifier.size(40.dp)) { Text(text = "项$index") }
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("项0").assertExists()
        composeTestRule.onAllNodesWithContentDescription("向左滚动").assertCountEquals(0)
        composeTestRule.onAllNodesWithContentDescription("向右滚动").assertCountEquals(0)
    }

    @Test
    fun horizontalScroller_showsOnlyTheOverflowingDirection() {
        composeTestRule.setContent {
            PyTheme {
                PyHorizontalScroller(
                    scrollLeftLabel = "向左滚动",
                    scrollRightLabel = "向右滚动",
                    modifier = Modifier.width(300.dp),
                    showArrows = true,
                ) {
                    items(20) { index ->
                        Box(modifier = Modifier.size(100.dp)) { Text(text = "项$index") }
                    }
                }
            }
        }

        composeTestRule.onAllNodesWithContentDescription("向左滚动").assertCountEquals(0)
        composeTestRule.onNodeWithContentDescription("向右滚动").assertExists()
    }

    @Test
    fun horizontalScroller_touchDefaultNeverShowsArrows() {
        composeTestRule.setContent {
            PyTheme {
                PyHorizontalScroller(
                    scrollLeftLabel = "向左滚动",
                    scrollRightLabel = "向右滚动",
                    modifier = Modifier.width(300.dp),
                ) {
                    items(20) { index ->
                        Box(modifier = Modifier.size(100.dp)) { Text(text = "项$index") }
                    }
                }
            }
        }

        composeTestRule.onNodeWithText("项0").assertExists()
        composeTestRule.onAllNodesWithContentDescription("向左滚动").assertCountEquals(0)
        composeTestRule.onAllNodesWithContentDescription("向右滚动").assertCountEquals(0)
    }
}
