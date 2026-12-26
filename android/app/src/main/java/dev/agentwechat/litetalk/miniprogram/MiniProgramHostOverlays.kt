package dev.agentwechat.litetalk.miniprogram

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import org.json.JSONObject

/** 单槽 HUD 状态：`showToast` 与 `showLoading` 互斥，避免叠层或卡死。 */
internal sealed interface MiniProgramHudState {
    data class Toast(
        val title: String,
        val icon: String = "success",
        val mask: Boolean = false,
    ) : MiniProgramHudState

    data class Loading(
        val title: String,
        val mask: Boolean = true,
    ) : MiniProgramHudState
}

internal data class PendingActionSheetPrompt(
    val callback: MiniProgramOneShotCallback,
    val alertText: String?,
    val items: List<String>,
    val itemColorArgb: Long?,
)

internal data class PendingModalPrompt(
    val callback: MiniProgramOneShotCallback,
    val title: String,
    val content: String,
    val confirmText: String,
    val cancelText: String,
    val showCancel: Boolean,
    val confirmColorArgb: Long?,
    val cancelColorArgb: Long?,
    val editable: Boolean,
    val placeholderText: String,
)

internal data class PendingPickerPrompt(
    val callback: MiniProgramOneShotCallback,
    val title: String,
    val items: List<String>,
    val initialIndex: Int,
)

internal data class PendingPhoneAuthPrompt(
    val callback: MiniProgramOneShotCallback,
    val sessionId: String,
    val token: String,
    val appName: String,
    val maskedMobile: String,
    val subLabel: String,
    val isRealtime: Boolean,
)

/**
 * 小程序原生顶部导航栏：
 * - 支持桥接动态标题、加载指示器、背景色与前景色对比度自动适配；
 * - 左侧返回按钮根据 WebView / 页面栈决定返回或退出；
 * - 右侧胶囊按钮（更多 / 关闭），风格贴近微信小程序原生胶囊。
 */
@Composable
internal fun MiniProgramHostTopBar(
    title: String,
    subtitle: String?,
    showBack: Boolean,
    navLoading: Boolean,
    style: MiniProgramNavigationBarStyle,
    onBack: () -> Unit,
    onMore: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    val bgColor = style.backgroundArgb?.let { Color(it.toInt()) } ?: colors.cardBackground
    val fgColor = if (style.backgroundArgb != null) {
        if (style.lightForeground) Color.White else Color(0xFF181818)
    } else {
        colors.primaryText
    }
    val subFgColor = fgColor.copy(alpha = 0.68f)
    val capsuleBg = if (style.lightForeground) {
        Color.White.copy(alpha = 0.16f)
    } else {
        Color.Black.copy(alpha = 0.06f)
    }
    val capsuleBorder = fgColor.copy(alpha = 0.22f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .statusBarsPadding(),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            if (showBack) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.back,
                        contentDescription = "返回",
                        tint = fgColor,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .fillMaxWidth()
                    .padding(start = 52.dp, end = 98.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (navLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.8.dp,
                            color = fgColor,
                        )
                    }
                    Text(
                        text = title,
                        style = type.navTitle,
                        color = fgColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = type.caption2,
                        color = subFgColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 微信风格右上角胶囊控件（更多 | 关闭）
            Row(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .clip(RoundedCornerShape(18.dp))
                    .background(capsuleBg)
                    .border(0.6.dp, capsuleBorder, RoundedCornerShape(18.dp))
                    .height(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(32.dp)
                        .clickable(onClick = onMore),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.more,
                        contentDescription = "更多",
                        tint = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .width(0.8.dp)
                        .height(16.dp)
                        .background(capsuleBorder),
                )
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(32.dp)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.close,
                        contentDescription = "关闭小程序",
                        tint = fgColor,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(fgColor.copy(alpha = 0.12f)),
        )
    }
}

/** 不支持能力的清晰中文提示条（非侵入、可手动关闭）。 */
@Composable
internal fun MiniProgramCapabilityDegradationBanner(
    capability: MiniProgramUnsupportedCapability,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        PyNotice(
            title = capability.title,
            content = capability.userMessage,
            tone = PyNoticeTone.Warning,
            action = PyNoticeAction(text = "知道了", onClick = onDismiss),
        )
    }
}

/** 互斥 Toast / Loading 浮层，支持 `mask` 阻断底层点击。 */
@Composable
internal fun MiniProgramHudOverlay(hud: MiniProgramHudState) {
    val isMask = when (hud) {
        is MiniProgramHudState.Toast -> hud.mask
        is MiniProgramHudState.Loading -> hud.mask
    }
    val boxModifier = if (isMask) {
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.14f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
    } else {
        Modifier.fillMaxSize()
    }

    Box(modifier = boxModifier, contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color(0xD91F1F1F),
            shadowElevation = 6.dp,
            modifier = Modifier.padding(horizontal = 36.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (hud) {
                    is MiniProgramHudState.Loading -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.6.dp,
                            color = Color.White,
                        )
                        if (hud.title.isNotBlank()) {
                            Text(
                                text = hud.title,
                                style = PyTheme.type.footnote,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    is MiniProgramHudState.Toast -> {
                        when (hud.icon.lowercase()) {
                            "loading" -> CircularProgressIndicator(
                                modifier = Modifier.size(26.dp),
                                strokeWidth = 2.4.dp,
                                color = Color.White,
                            )
                            "error" -> Icon(
                                imageVector = PyIcons.warning,
                                contentDescription = null,
                                tint = Color(0xFFFF8A80),
                                modifier = Modifier.size(26.dp),
                            )
                            "none" -> Unit
                            else -> Icon(
                                imageVector = PyIcons.check,
                                contentDescription = null,
                                tint = Color(0xFF4ADE80),
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = hud.title,
                            style = PyTheme.type.footnote,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 原生 ActionSheet（`wx.showActionSheet`），保证一次性回调与清晰取消。 */
@Composable
internal fun MiniProgramActionSheetDialog(
    prompt: PendingActionSheetPrompt,
    onResolved: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val itemTint = prompt.itemColorArgb?.let { Color(it.toInt()) } ?: colors.primaryText

    fun dismissCancel() {
        onResolved()
        prompt.callback.complete(JSONObject().put("error", "showActionSheet:fail cancel"))
    }

    PyDialog(
        title = prompt.alertText?.takeIf { it.isNotBlank() } ?: "请选择操作",
        onDismiss = ::dismissCancel,
        size = PyDialogSize.Sm,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            prompt.items.forEachIndexed { idx, label ->
                if (idx > 0) PyRowDivider()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onResolved()
                            prompt.callback.complete(
                                JSONObject()
                                    .put("tapIndex", idx)
                                    .put("errMsg", "showActionSheet:ok"),
                            )
                        }
                        .padding(vertical = 13.dp, horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = type.body,
                        color = itemTint,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            PySecondaryButton(
                text = "取消",
                onClick = ::dismissCancel,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 原生 Modal（`wx.showModal`），支持可编辑输入框、按钮配色与一次性安全回调。 */
@Composable
internal fun MiniProgramModalDialog(
    modal: PendingModalPrompt,
    onResolved: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var editValue by remember(modal.callback.callbackId) { mutableStateOf(modal.content) }

    fun finish(confirm: Boolean) {
        onResolved()
        val payload = JSONObject()
            .put("confirm", confirm)
            .put("cancel", !confirm)
            .put("errMsg", "showModal:ok")
        if (modal.editable) payload.put("content", editValue)
        modal.callback.complete(payload)
    }

    PyDialog(
        title = modal.title,
        onDismiss = { finish(confirm = false) },
        size = PyDialogSize.Sm,
        actions = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                PyPrimaryButton(
                    text = modal.confirmText,
                    onClick = { finish(confirm = true) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (modal.showCancel) {
                    PySecondaryButton(
                        text = modal.cancelText,
                        onClick = { finish(confirm = false) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (modal.editable) {
                OutlinedTextField(
                    value = editValue,
                    onValueChange = { editValue = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = if (modal.placeholderText.isNotBlank()) {
                        { Text(modal.placeholderText) }
                    } else {
                        null
                    },
                    maxLines = 4,
                )
            } else if (modal.content.isNotBlank()) {
                Text(modal.content, style = type.body, color = colors.primaryText)
            }
        }
    }
}

/** 原生 Picker（`wx.showPicker`），支持高亮当前选中项、确认/取消与一次性回调。 */
@Composable
internal fun MiniProgramPickerDialog(
    prompt: PendingPickerPrompt,
    onResolved: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var selectedIdx by remember(prompt.callback.callbackId) {
        mutableIntStateOf(prompt.initialIndex.coerceIn(0, (prompt.items.size - 1).coerceAtLeast(0)))
    }

    fun dismissCancel() {
        onResolved()
        prompt.callback.complete(JSONObject().put("error", "showPicker:fail cancel"))
    }

    PyDialog(
        title = prompt.title.ifBlank { "选择项目" },
        onDismiss = ::dismissCancel,
        size = PyDialogSize.Sm,
        actions = {
            PySecondaryButton(
                text = "取消",
                onClick = ::dismissCancel,
                modifier = Modifier.weight(1f),
            )
            PyPrimaryButton(
                text = "确定",
                enabled = prompt.items.isNotEmpty(),
                onClick = {
                    onResolved()
                    prompt.callback.complete(
                        JSONObject()
                            .put("value", selectedIdx)
                            .put("label", prompt.items.getOrElse(selectedIdx) { "" })
                            .put("errMsg", "showPicker:ok"),
                    )
                },
                modifier = Modifier.weight(1f),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            prompt.items.forEachIndexed { idx, label ->
                if (idx > 0) PyRowDivider()
                val isSelected = idx == selectedIdx
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedIdx = idx }
                        .padding(vertical = 12.dp, horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        style = if (isSelected) type.body.copy(fontWeight = FontWeight.SemiBold) else type.body,
                        color = if (isSelected) colors.accent else colors.primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = PyIcons.check,
                            contentDescription = "已选中",
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 胶囊「更多」操作菜单（重新进入、显式打开网页版、复制 AppID、清理本地存储、关于运行环境）。 */
@Composable
internal fun MiniProgramMoreMenuDialog(
    title: String,
    appId: String,
    isOfflineBundle: Boolean,
    explicitFallbackWebUrl: String?,
    onRelaunch: () -> Unit,
    onOpenFallbackWebUrl: ((String) -> Unit)?,
    onCopyAppId: () -> Unit,
    onClearStorage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    PyDialog(
        title = title,
        subtitle = buildString {
            append(if (isOfflineBundle) "本地离线包" else "小程序运行时")
            if (appId.isNotBlank()) append(" · $appId")
        },
        onDismiss = onDismiss,
        size = PyDialogSize.Sm,
    ) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MoreMenuActionRow(
                icon = PyIcons.refresh,
                label = "重新进入小程序",
                onClick = {
                    onDismiss()
                    onRelaunch()
                },
            )
            if (!explicitFallbackWebUrl.isNullOrBlank() && onOpenFallbackWebUrl != null) {
                PyRowDivider()
                MoreMenuActionRow(
                    icon = PyIcons.openInBrowser,
                    label = "在网页版中打开（在线）",
                    onClick = {
                        onDismiss()
                        onOpenFallbackWebUrl(explicitFallbackWebUrl)
                    },
                )
            }
            if (appId.isNotBlank()) {
                PyRowDivider()
                MoreMenuActionRow(
                    icon = PyIcons.copy,
                    label = "复制 AppID",
                    onClick = {
                        onDismiss()
                        onCopyAppId()
                    },
                )
            }
            PyRowDivider()
            MoreMenuActionRow(
                icon = PyIcons.delete,
                label = "清除本小程序本地缓存",
                tint = colors.destructive,
                onClick = {
                    onDismiss()
                    onClearStorage()
                },
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "当前为 Android 单 WebView 宿主：暂不支持小游戏 WebGL、RTMP 直播推流、原生地图覆盖层及云数据库实时 Watch。",
                style = type.caption,
                color = colors.tertiaryText,
            )
            Spacer(modifier = Modifier.height(4.dp))
            PySecondaryButton(
                text = "取消",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MoreMenuActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color = PyTheme.colors.primaryText,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = label,
            style = PyTheme.type.body,
            color = tint,
            modifier = Modifier.weight(1f),
        )
    }
}
