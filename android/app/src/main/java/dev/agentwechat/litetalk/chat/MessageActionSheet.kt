package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
            Text(
                text = summary,
                style = PyTheme.type.caption2,
                color = colors.secondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
            )
            items.forEach { item -> ActionSheetRow(item, onDismiss) }
        }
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
 * 多选态顶栏右侧操作：转发所选 / 收藏所选 / 复制所选 / 取消。
 *
 * 放进 [dev.agentwechat.litetalk.pyui.PyInlineTopBar] 的 `actions` 槽位，
 * 因此保持 44dp 触控高度与 4dp 间距；文案用 footnote，形状沿用胶囊。
 */
@Composable
internal fun RowScope.SelectionTopBarActions(
    canForward: Boolean,
    canFavorite: Boolean,
    canCopy: Boolean,
    onForward: () -> Unit,
    onFavorite: () -> Unit,
    onCopy: () -> Unit,
    onCancel: () -> Unit,
) {
    TopBarTextAction(text = "转发", enabled = canForward, onClick = onForward)
    TopBarTextAction(text = "收藏", enabled = canFavorite, onClick = onFavorite)
    TopBarTextAction(text = "复制", enabled = canCopy, onClick = onCopy)
    val colors = PyTheme.colors
    Box(
        modifier = Modifier
            .size(PyDim.minTouch)
            .clip(RoundedCornerShape(percent = 50))
            .clickable(onClick = onCancel),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = dev.agentwechat.litetalk.pyui.PyIcons.close,
            contentDescription = "退出多选",
            tint = colors.accent,
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun TopBarTextAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    Box(
        modifier = Modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (enabled) colors.groupedBackground else colors.groupedBackground.copy(alpha = 0.5f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = PyTheme.type.footnote,
            color = if (enabled) colors.accent else colors.tertiaryText,
            textAlign = TextAlign.Center,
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
                    text = "回复 ${target.senderLabel(threadTitle)}",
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