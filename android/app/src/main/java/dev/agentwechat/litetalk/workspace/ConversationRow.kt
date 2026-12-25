package dev.agentwechat.litetalk.workspace

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.PyUnreadBadge
import dev.agentwechat.litetalk.pyui.accentContentColor
import dev.agentwechat.litetalk.pyui.tokenWhite
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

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
    draftPreview: String? = null,
    onMarkRead: (() -> Unit)? = null,
    onMarkUnread: (() -> Unit)? = null,
    onHideThread: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val density = LocalDensity.current
    var menuOpen by remember(thread.id) { mutableStateOf(false) }
    val showMarkRead = thread.unreadCount > 0 && onMarkRead != null
    val showMarkUnread = thread.unreadCount == 0 && onMarkUnread != null
    val showReadToggle = showMarkRead || showMarkUnread
    val showHide = onHideThread != null
    val swipeActionsEnabled = (canPin && onTogglePin != null) || (canMute && onToggleMute != null) || showReadToggle || showHide
    val actionWidthDp = 68.dp
    val actionCount = (if (showReadToggle) 1 else 0) + 2 + (if (showHide) 1 else 0)
    val maxRevealPx = with(density) { (actionWidthDp * actionCount).toPx() }
    var rawOffsetX by remember(thread.id) { mutableFloatStateOf(0f) }
    var dragging by remember(thread.id) { mutableStateOf(false) }
    val animatedOffsetX by animateFloatAsState(
        targetValue = rawOffsetX,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "conversationRowSwipe",
    )
    val displayOffsetX = if (dragging) rawOffsetX else animatedOffsetX
    val rowBackground = if (pinned) {
        colors.accent.copy(alpha = if (colors.isDark) 0.10f else 0.055f).compositeOver(colors.cardBackground)
    } else {
        colors.cardBackground
    }

    Box(modifier.fillMaxWidth()) {
        if (displayOffsetX < -1f && swipeActionsEnabled) {
            Row(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .matchParentSize(),
                horizontalArrangement = Arrangement.End,
            ) {
                if (showReadToggle) {
                    Box(
                        modifier = Modifier
                            .width(actionWidthDp)
                            .fillMaxHeight()
                            .background(colors.tintBlue)
                            .clickable {
                                rawOffsetX = 0f
                                if (showMarkRead) onMarkRead?.invoke() else onMarkUnread?.invoke()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (showMarkRead) "标为已读" else "标为未读",
                            style = type.footnote,
                            color = colors.tokenWhite,
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .width(actionWidthDp)
                        .fillMaxHeight()
                        .background(colors.accent)
                        .clickable(enabled = canPin && onTogglePin != null) {
                            rawOffsetX = 0f
                            onTogglePin?.invoke()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (pinned) "取消置顶" else "置顶",
                        style = type.footnote,
                        color = colors.accentContentColor(),
                        maxLines = 1,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(actionWidthDp)
                        .fillMaxHeight()
                        .background(colors.warning)
                        .clickable(enabled = canMute && onToggleMute != null) {
                            rawOffsetX = 0f
                            onToggleMute?.invoke()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (muted) "提醒" else "免打扰",
                        style = type.footnote,
                        color = colors.tokenWhite,
                        maxLines = 1,
                    )
                }
                if (showHide) {
                    Box(
                        modifier = Modifier
                            .width(actionWidthDp)
                            .fillMaxHeight()
                            .background(colors.destructive)
                            .clickable {
                                rawOffsetX = 0f
                                onHideThread?.invoke()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "隐藏",
                            style = type.footnote,
                            color = colors.tokenWhite,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier
                .offset { IntOffset(displayOffsetX.roundToInt(), 0) }
                .fillMaxWidth()
                .background(rowBackground)
                .draggable(
                    enabled = swipeActionsEnabled,
                    orientation = Orientation.Horizontal,
                    state = rememberDraggableState { delta ->
                        rawOffsetX = (rawOffsetX + delta).coerceIn(-maxRevealPx, 0f)
                    },
                    onDragStarted = { dragging = true },
                    onDragStopped = {
                        dragging = false
                        rawOffsetX = if (rawOffsetX < -maxRevealPx * 0.35f) -maxRevealPx else 0f
                    },
                )
                .combinedClickable(
                    onClick = {
                        if (rawOffsetX < -1f) {
                            rawOffsetX = 0f
                        } else {
                            onClick()
                        }
                    },
                    onLongClick = { menuOpen = true },
                )
                .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical + 3.dp),
            horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PyAvatar(id = thread.id, label = thread.title, size = PyDim.avatar)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                // 第一行：标题 + 日历感知时间（严格右对齐边缘）。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = thread.title,
                        style = type.headline,
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).alignByBaseline(),
                    )
                    Text(
                        text = formatConversationTime(thread.timestamp),
                        style = type.caption2.copy(fontFeatureSettings = "tnum"),
                        color = colors.secondaryText,
                        maxLines = 1,
                        textAlign = TextAlign.End,
                        modifier = Modifier.alignByBaseline(),
                    )
                }
                // 第二行：摘要（[有人@我] > [草稿] > 我： > 群发送者： > 正文） + 状态角标区。
                val draftText = draftPreview?.trim().orEmpty()
                val senderPrefix = thread.latestSenderName?.takeIf { !thread.outgoing && it.isNotBlank() }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = buildAnnotatedString {
                            when {
                                thread.hasMention -> {
                                    withStyle(
                                        SpanStyle(
                                            color = colors.destructive,
                                            fontWeight = FontWeight.Medium,
                                        ),
                                    ) { append("[有人@我] ") }
                                    if (senderPrefix != null) append("$senderPrefix：")
                                    append(thread.preview)
                                }
                                draftText.isNotEmpty() -> {
                                    withStyle(SpanStyle(color = colors.destructive)) { append("[草稿] ") }
                                    append(draftText)
                                }
                                thread.outgoing -> append("我：${thread.preview}")
                                senderPrefix != null -> append("$senderPrefix：${thread.preview}")
                                else -> append(thread.preview)
                            }
                        },
                        style = type.subheadline,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (muted || pinned || thread.unreadCount > 0) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (muted) {
                                Icon(
                                    imageVector = PyIcons.muted,
                                    contentDescription = "消息免打扰",
                                    tint = colors.tertiaryText,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                            if (pinned) {
                                Icon(
                                    imageVector = PyIcons.pin,
                                    contentDescription = "已置顶",
                                    tint = colors.tertiaryText,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                            if (thread.unreadCount > 0) {
                                PyUnreadBadge(count = thread.unreadCount, muted = muted)
                            }
                        }
                    }
                }
            }
        }

        // 长按菜单（对齐 client-ui ThreadRowMenu 的 role=menuitem 语义）。
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            if (showMarkRead) {
                DropdownMenuItem(
                    text = { Text("标为已读") },
                    leadingIcon = { Icon(PyIcons.doneAll, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onMarkRead?.invoke()
                    },
                )
            } else if (showMarkUnread) {
                DropdownMenuItem(
                    text = { Text("标为未读") },
                    leadingIcon = { Icon(PyIcons.notifications, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        onMarkUnread?.invoke()
                    },
                )
            }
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
            if (showHide) {
                DropdownMenuItem(
                    text = { Text("不显示该聊天", color = colors.destructive) },
                    leadingIcon = { Icon(PyIcons.visibilityOff, contentDescription = null, tint = colors.destructive) },
                    onClick = {
                        menuOpen = false
                        onHideThread?.invoke()
                    },
                )
            }
        }
    }
}

/** 日历感知会话时间：今天 HH:mm · 昨天 · 7 天内本地星期 · 同年 MM-dd · 跨年 yyyy/MM/dd。 */
private fun formatConversationTime(seconds: Long): String {
    if (seconds <= 0L) return ""
    val millis = if (seconds < 10_000_000_000L) seconds * 1_000L else seconds
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = millis }
    val sameYear = now.get(Calendar.YEAR) == target.get(Calendar.YEAR)
    val sameDay = sameYear && now.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
    if (sameDay) {
        return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(millis))
    }
    val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
    val isYesterday = yesterday.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
        yesterday.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
    if (isYesterday) return "昨天"
    val diffDays = (now.timeInMillis - millis) / 86_400_000L
    if (diffDays in 0L..6L) {
        return SimpleDateFormat("EEE", Locale.getDefault()).format(Date(millis))
    }
    val pattern = if (sameYear) "MM-dd" else "yyyy/MM/dd"
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
}
