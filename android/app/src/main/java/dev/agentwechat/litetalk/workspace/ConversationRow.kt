package dev.agentwechat.litetalk.workspace

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话行，视觉层次对齐 iOS `ChatRow`（ios/App/XiaoeMeiApp.swift:1740）。
 *
 * - HStack 间距 [PyDim.rowSpacing]（12）：左侧 46dp 头像（[PyAvatar]，圆角 = size × 0.29，
 *   id 用会话 id）+ 右侧两行文字。
 * - 第一行：标题（headline 17sp SemiBold，单行省略）+ 右侧时间（caption2、等宽数字、
 *   secondaryText、右对齐），两者按首行基线对齐（iOS `.firstTextBaseline`）；时间之后跟
 *   置顶 / 免打扰状态图标（[ThreadPreferences] 的有效值，在途时显示预览值）。
 * - 第二行：摘要（subheadline 15sp，secondaryText，单行省略；自己发的保留「我：」前缀）。
 * - 整行上下留白 [PyDim.rowVertical]（7）、左右 [PyDim.pagePadding]（16）。
 *
 * 长按（或菜单里的开关）可以置顶 / 免打扰；点击菜单项后调用方先做乐观预览，回执后落定或
 * 回滚。`Conversation` 没有草稿字段，所以「草稿」标签依然缺席（不伪造数据）；未读数由
 * [Conversation.unreadCount] 给出，渲染成状态区的 [UnreadBadge]（免打扰时降级为小圆点）。
 *
 * @param pinned 行上显示置顶图钉（乐观预览值：服务端回执前就置位）。
 * @param muted 行上显示免打扰静音图标。
 * @param canPin / canMute 会话是否支持对应操作（ThreadPreferenceSnapshot 的 canPin/canMute）。
 * @param onTogglePin / onToggleMute 菜单项回调；null 表示该行没有接线，菜单仍打开但对应项禁用。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ConversationRow(
    thread: Conversation,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    pinned: Boolean = false,
    muted: Boolean = false,
    canPin: Boolean = true,
    canMute: Boolean = true,
    onTogglePin: (() -> Unit)? = null,
    onToggleMute: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var menuOpen by remember(thread.id) { mutableStateOf(false) }

    Box(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuOpen = true },
                )
                .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
            horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PyAvatar(id = thread.id, size = PyDim.avatar)
            Column(
                modifier = Modifier.weight(1f),
                // iOS VStack(alignment: .leading, spacing: 5)
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                // 第一行：标题 + 时间（iOS HStack(alignment: .firstTextBaseline, spacing: 5)）。
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = thread.title,
                        style = type.headline,
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).alignByBaseline(),
                    )
                    Text(
                        text = formatTime(thread.timestamp),
                        style = type.caption2.copy(fontFeatureSettings = "tnum"),
                        color = colors.secondaryText,
                        maxLines = 1,
                        textAlign = TextAlign.End,
                        modifier = Modifier.alignByBaseline(),
                    )
                }
                // 第二行：摘要。
                Text(
                    text = if (thread.outgoing) "我：${thread.preview}" else thread.preview,
                    style = type.subheadline,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 状态区（对齐 client-ui thread-row-status）：未读标记 + 置顶 / 免打扰小图标。
            // 图标用 tertiaryText，不抢标题的视觉层级；预览值即可，回执失败会回滚。
            if (thread.unreadCount > 0 || pinned || muted) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (thread.unreadCount > 0) {
                        UnreadBadge(count = thread.unreadCount, muted = muted)
                    }
                    if (pinned) {
                        Icon(
                            imageVector = PyIcons.pin,
                            contentDescription = "已置顶",
                            tint = colors.tertiaryText,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    if (muted) {
                        Icon(
                            imageVector = PyIcons.muted,
                            contentDescription = "消息免打扰",
                            tint = colors.tertiaryText,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }

        // 长按菜单（对齐 client-ui ThreadRowMenu 的 role=menuitem 语义）。
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text(if (pinned) "取消置顶该会话" else "置顶该会话") },
                leadingIcon = { Icon(PyIcons.pin, contentDescription = null) },
                enabled = canPin && onTogglePin != null,
                onClick = {
                    menuOpen = false
                    onTogglePin?.invoke()
                },
            )
            DropdownMenuItem(
                text = { Text(if (muted) "开启消息提醒" else "消息免打扰") },
                leadingIcon = { Icon(PyIcons.muted, contentDescription = null) },
                enabled = canMute && onToggleMute != null,
                onClick = {
                    menuOpen = false
                    onToggleMute?.invoke()
                },
            )
        }
    }
}

/**
 * 未读标记。
 *
 * - 未静音：[PyColors.destructive] 底 + [tokenWhite] 文字的胶囊，超过 99 显示 `99+`；
 * - 静音（免打扰）：只留一个 [PyColors.tertiaryText] 小圆点，不抢视觉。
 *
 * 两种形态都带 contentDescription（读屏可读），文字与底色都走 [PyTheme]，不新增硬编码色值或字号。
 */
@Composable
private fun UnreadBadge(count: Int, muted: Boolean) {
    val colors = PyTheme.colors
    if (muted) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(colors.tertiaryText)
                .semantics { contentDescription = "$count 条未读（免打扰）" },
        )
        return
    }
    Text(
        text = if (count > 99) "99+" else count.toString(),
        style = PyTheme.type.caption2,
        color = colors.tokenWhite,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(colors.destructive)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .semantics { contentDescription = "$count 条未读" },
    )
}

/** 会话时间：今天显示 HH:mm，否则 MM-dd（语义与改造前一致）。 */
private fun formatTime(seconds: Long): String {
    if (seconds <= 0L) return ""
    val millis = if (seconds < 10_000_000_000L) seconds * 1_000L else seconds
    val format = if (System.currentTimeMillis() - millis < 86_400_000L) "HH:mm" else "MM-dd"
    return SimpleDateFormat(format, Locale.getDefault()).format(Date(millis))
}
