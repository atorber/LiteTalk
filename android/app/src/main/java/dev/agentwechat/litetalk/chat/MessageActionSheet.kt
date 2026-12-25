package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 长按消息后的动作菜单（iOS ActionSheet 的等价物）。
 *
 * 只用 PyTheme 令牌与现有 pyui 组件，不引入 Material 的强调色：
 * 容器 = cardBackground，条目文字 = primaryText，禁用条目 = tertiaryText + 原因说明，
 * 图标（若有）= accent。条目顺序与可用性由 [ChatScreen] 组装，本文件不做业务判定。
 */
internal class MessageActionMenuItem(
    val label: String,
    val availability: ActionAvailability = ActionAvailability.available,
    val icon: ImageVector? = null,
    val onClick: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessageActionSheet(
    summary: String,
    items: List<MessageActionMenuItem>,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.cardBackground,
        contentColor = colors.primaryText,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 8.dp),
        ) {
            SelectionContainer {
                Text(
                    text = summary,
                    style = PyTheme.type.footnote,
                    color = colors.secondaryText,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
            }
            val gridItems = items.filter {
                it.availability.enabled &&
                    it.icon != null &&
                    it.label != "查看图片 / 语音" &&
                    it.label != "下载文件"
            }
            val listItems = items.filter { it !in gridItems }
            if (gridItems.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = 6.dp)
                        .clip(RoundedCornerShape(PyDim.cardCorner))
                        .background(colors.groupedBackground)
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    gridItems.chunked(4).forEach { rowItems ->
                        Row(modifier = Modifier.fillMaxWidth()) {
                            rowItems.forEach { item ->
                                ActionSheetGridCell(
                                    item = item,
                                    onDismiss = onDismiss,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat(4 - rowItems.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
            if (listItems.isNotEmpty()) {
                if (gridItems.isNotEmpty()) {
                    PyRowDivider(Modifier.padding(vertical = 4.dp))
                }
                listItems.forEach { item -> ActionSheetRow(item, onDismiss) }
            }
        }
    }
}

@Composable
private fun ActionSheetGridCell(
    item: MessageActionMenuItem,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Column(
        modifier = modifier
            .heightIn(min = PyDim.minTouch + 16.dp)
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .clickable {
                onDismiss()
                item.onClick()
            }
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = item.icon!!,
            contentDescription = null,
            tint = colors.primaryText,
            modifier = Modifier.size(22.dp),
        )
        Text(
            text = item.label,
            style = PyTheme.type.caption,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ActionSheetRow(item: MessageActionMenuItem, onDismiss: () -> Unit) {
    val colors = PyTheme.colors
    val enabled = item.availability.enabled
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = PyDim.minTouch + 4.dp)
            .clickable(enabled = enabled) {
                onDismiss()
                item.onClick()
            }
            .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (item.icon != null) {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                tint = if (enabled) colors.accent else colors.tertiaryText,
                modifier = Modifier.size(17.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = item.label,
                style = PyTheme.type.body,
                color = if (enabled) colors.primaryText else colors.tertiaryText,
            )
            val reason = item.availability.reason
            if (!enabled && reason != null) {
                Text(
                    text = reason,
                    style = PyTheme.type.caption2,
                    color = colors.tertiaryText,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/**
 * 多选态底部操作栏：替代输入框区域（转发 / 收藏 / 复制），单手拇指更易触及，
 * 同时彻底避免顶栏按钮与标题重叠。
 */
@Composable
internal fun SelectionBottomBar(
    canForward: Boolean,
    canFavorite: Boolean,
    canCopy: Boolean,
    copyCount: Int,
    onForward: () -> Unit,
    onFavorite: () -> Unit,
    onCopy: () -> Unit,
    onSaveLocal: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.cardBackground)
            .navigationBarsPadding()
            .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SelectionBarAction(
            text = "转发",
            icon = PyIcons.forward,
            enabled = canForward,
            onClick = onForward,
            modifier = Modifier.weight(1f),
        )
        SelectionBarAction(
            text = "收藏",
            icon = PyIcons.favorites,
            enabled = canFavorite,
            onClick = onFavorite,
            modifier = Modifier.weight(1f),
        )
        SelectionBarAction(
            text = if (copyCount > 0) "复制 ($copyCount)" else "复制",
            icon = PyIcons.copy,
            enabled = canCopy,
            onClick = onCopy,
            modifier = Modifier.weight(1f),
        )
        if (onSaveLocal != null) {
            SelectionBarAction(
                text = "存本机",
                icon = PyIcons.note,
                enabled = true,
                onClick = onSaveLocal,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SelectionBarAction(
    text: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val tint = if (enabled) colors.accent else colors.tertiaryText
    Column(
        modifier = modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Text(text = text, style = PyTheme.type.caption, color = tint, maxLines = 1)
    }
}

/**
 * 悬浮轻提示（不占布局高度，不顶动聊天消息列表），用于「已复制 / 已受理」等瞬时反馈。
 */
@Composable
internal fun FloatingToast(text: String, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(colors.primaryText.copy(alpha = 0.88f))
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = text,
            style = PyTheme.type.footnote,
            color = colors.cardBackground,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 输入框上方的待发引用条：发送者 + 摘要 + 取消；整条可点，点按跳回原消息
 * （复用 `targetMessageId` 的定位能力）。视觉沿用气泡的 17dp 圆角与次强调信息层级。
 */
@Composable
internal fun PendingQuoteBar(
    target: QuoteTarget,
    threadTitle: String,
    onJump: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(PyDim.smallCorner))
                .background(colors.groupedBackground)
                .clickable(onClick = onJump)
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.width(2.dp).height(28.dp).background(colors.accent.copy(alpha = 0.6f)))
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (target.partialText != null) {
                        "回复 ${target.senderLabel(threadTitle)}（部分文字）"
                    } else {
                        "回复 ${target.senderLabel(threadTitle)}"
                    },
                    style = PyTheme.type.caption.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = target.summary,
                    style = PyTheme.type.caption2,
                    color = colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            modifier = Modifier
                .size(PyDim.minTouch)
                .clip(RoundedCornerShape(percent = 50))
                .clickable(onClick = onCancel),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = dev.agentwechat.litetalk.pyui.PyIcons.close,
                contentDescription = "取消引用",
                tint = colors.secondaryText,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** 动作结果提示条：次要文字一行，用于「已复制 / 已受理 / 结果待确认」这类即时反馈。 */
@Composable
internal fun ActionNotice(text: String) {
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = PyTheme.colors.secondaryText,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
    )
}