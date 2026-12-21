package dev.agentwechat.litetalk.mentions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本机「@我 / @所有人」提及列表。数据完全来自本机已同步的消息和会话（LocalMentionIndex +
 * conversations），不向服务端请求，也不根据消息正文里手打的 @ 猜测提及。
 *
 * - conversations 由调用方按本地消息存储和会话摘要构造（标题、未读消息 key 集合、可选搜索词）。
 * - 点按命中项时先在此做 permitsLocalMention 复核；原消息已撤回/被删除时提示「原消息已不可查看」。
 * - reloadMessage(threadID, messageID) 可选，用于在点按或查询时重新从 MessageStore 取值。
 * - senderName/senderSearchTerms 可选：用于显示发送人和按发送人搜索。
 */
@Composable
internal fun MentionHistoryScreen(
    index: LocalMentionIndex,
    conversations: List<LocalMentionConversation>,
    onBack: () -> Unit,
    onOpen: (LocalMentionHit) -> Unit,
    senderName: (LocalMentionMessage) -> String? = { null },
    senderSearchTerms: (LocalMentionMessage) -> List<String> = { emptyList() },
    reloadMessage: ((String, String) -> LocalMentionMessage?)? = null,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)

    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    var limit by remember { mutableStateOf(30) }
    var unavailable by remember { mutableStateOf<LocalMentionHit?>(null) }

    val history = LocalMentionHistory(
        index = index,
        conversations = conversations,
        senderName = senderName,
        senderSearchTerms = senderSearchTerms,
        reloadMessage = reloadMessage,
    )
    val kind = when (tab) {
        1 -> LocalMentionKind.Direct
        2 -> LocalMentionKind.Everyone
        else -> null
    }
    val page = history.query(
        query = query,
        kind = kind,
        limit = limit,
        includeLocalNames = true,
    )
    val emptyTerm = query.trim().isEmpty()

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("群聊提及"), onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "mentions-segments") {
                PySegmentedControl(
                    options = listOf(tr("全部"), tr("@我"), tr("@所有人")),
                    selectedIndex = tab,
                    onSelect = {
                        tab = it
                        limit = 30
                    },
                )
            }
            item(key = "mentions-note") {
                Text(
                    text = tr("只显示本机同步到的真实提及；不根据消息里手打的 @ 推断。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
            item(key = "mentions-search") {
                PySearchField(
                    value = query,
                    onValueChange = {
                        query = it
                        limit = 30
                    },
                    placeholder = tr("搜索群名、发件人或内容"),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (page.queryTooLong) {
                item(key = "mentions-too-long") {
                    Text(
                        text = tr("搜索词太长，请缩短后再试。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                }
            } else if (page.items.isEmpty()) {
                item(key = "mentions-empty") {
                    if (emptyTerm) {
                        PyEmptyState(icon = PyIcons.messages, title = tr("暂无群聊提及"))
                    } else {
                        PyEmptyState(icon = PyIcons.search, title = tr("没有匹配的提及"))
                    }
                }
            } else {
                item(key = "mentions-count") {
                    PySectionHeader(tr("本机提及 · {0}", page.count))
                }
                item(key = "mentions-list") {
                    PyGroupedCard {
                        page.items.forEachIndexed { position, hit ->
                            MentionHitRow(
                                hit = hit,
                                onClick = {
                                    if (history.permitsLocalMention(hit)) {
                                        onOpen(hit)
                                    } else {
                                        unavailable = hit
                                    }
                                },
                            )
                            if (position != page.items.lastIndex) {
                                PyRowDivider(Modifier.padding(start = 12.dp))
                            }
                        }
                    }
                }
                if (page.count > limit) {
                    item(key = "mentions-more") {
                        PySecondaryButton(
                            text = tr("显示更早的提及"),
                            onClick = { limit += 30 },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }

    val blocked = unavailable
    if (blocked != null) {
        PyDialog(
            onDismiss = { unavailable = null },
            title = tr("原消息已不可查看"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { unavailable = null }) { Text(tr("关闭")) }
            },
        ) {
            Text(
                text = tr("这条提及的原消息已撤回或不在本机同步记录中。"),
                style = type.footnote,
                color = colors.secondaryText,
            )
        }
    }
}

@Composable
private fun MentionHitRow(hit: LocalMentionHit, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = tr("定位原消息"), onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (hit.unread) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(colors.tintTeal)
                        .semantics { contentDescription = tr("未读") },
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                text = hit.chatTitle,
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            MentionKindBadge(hit.kind)
        }
        val sender = hit.sender?.takeIf { it.isNotBlank() }
        if (sender != null) {
            Text(
                text = sender,
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = hit.preview,
            style = type.subheadline,
            color = colors.primaryText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = formatMentionDate(hit.timestampMillis),
            style = type.caption2,
            color = colors.secondaryText,
        )
    }
}

@Composable
private fun MentionKindBadge(kind: LocalMentionKind) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val foreground = if (kind == LocalMentionKind.Direct) colors.tintTeal else colors.secondaryText
    Text(
        text = kind.title,
        style = type.caption2.copy(fontWeight = FontWeight.SemiBold),
        color = foreground,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(foreground.copy(alpha = 0.10f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

private fun formatMentionDate(timestampMillis: Long): String {
    val locale = Locale.getDefault()
    val pattern = DateFormat.getBestDateTimePattern(locale, "MMMdjmm")
    return SimpleDateFormat(pattern, locale).format(Date(timestampMillis))
}

