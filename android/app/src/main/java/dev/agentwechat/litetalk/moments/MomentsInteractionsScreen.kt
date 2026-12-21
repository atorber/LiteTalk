package dev.agentwechat.litetalk.moments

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import java.text.DateFormat
import java.util.Date
import dev.agentwechat.litetalk.i18n.tr

/**
 * 朋友圈互动收件箱：由本地台账驱动，不在打开时发任何网络请求（除已有的 moments_sync 之外）。
 * 点单条先把已读写回台账，成功后才跳转；「全部已读」本地优先，再同步远端水位。
 */
@Composable
internal fun MomentsInteractionsScreen(
    state: MomentsInteractionsModel.State,
    markingRead: Boolean,
    message: String?,
    onBack: () -> Unit,
    onMarkAllRead: () -> Unit,
    onClear: () -> Unit,
    onOpen: (MomentsInteractionsModel.Interaction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = tr("互动消息"),
            onBack = onBack,
            actions = {
                TextButton(onClick = onMarkAllRead, enabled = !markingRead && state.hasUnread) {
                    Text(if (markingRead) tr("同步中…") else tr("全部已读"), style = type.body, color = colors.accent)
                }
            },
        )
        if (message != null) {
            Text(message, style = type.footnote, color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        if (state.interactions.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                PyEmptyState(
                    icon = PyIcons.moments,
                    title = tr("还没有互动消息"),
                    description = tr("赞、评论和提到你的内容会在同步朋友圈后汇总到这里。"),
                )
            }
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                    MomentActionRow(
                        title = tr("清空本机互动记录"),
                        onClick = onClear,
                        icon = PyIcons.delete,
                        chevron = false,
                    )
                }
                Spacer(Modifier.size(12.dp))
            }
            items(state.interactions, key = { it.id }) { interaction ->
                InteractionRow(
                    interaction = interaction,
                    unread = interaction.id in state.unreadIds,
                    onClick = { onOpen(interaction) },
                )
                PyRowDivider(Modifier.padding(start = 64.dp))
            }
        }
    }
}

@Composable
private fun InteractionRow(
    interaction: MomentsInteractionsModel.Interaction,
    unread: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.groupedBackground)
            .clickable(onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.Top,
    ) {
        PyAvatar(
            id = interaction.fromUsername.ifBlank { interaction.id },
            label = interaction.fromNickname.ifBlank { interaction.fromUsername },
            size = 40.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = interaction.fromNickname.ifBlank { interaction.fromUsername },
                    style = type.subheadline,
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = interactionDate(interaction.createdAt),
                    style = type.caption,
                    color = colors.tertiaryText,
                )
            }
            Text(interactionSummary(interaction), style = type.footnote, color = colors.secondaryText)
            if (interaction.content.isNotBlank()) {
                Text(interaction.content, style = type.body, color = colors.primaryText, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
            }
            if (!interaction.refContent.isNullOrBlank()) {
                Text(tr("原内容：{0}", interaction.refContent), style = type.footnote, color = colors.tertiaryText,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (unread) {
            Spacer(Modifier.width(8.dp))
            Box(
                Modifier
                    .padding(top = 6.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(colors.destructive),
            )
        }
    }
}

/** 互动类型文案；[MomentsInteractionsModel.Interaction.category] 是服务端给的标准分类。 */
internal fun interactionSummary(interaction: MomentsInteractionsModel.Interaction): String =
    when (interaction.category) {
        "like" -> tr("赞了你的朋友圈")
        "comment" -> tr("评论了你的朋友圈")
        "mention" -> tr("在朋友圈提到了你")
        else -> when (interaction.kind) {
            1 -> tr("赞了你的朋友圈")
            2 -> tr("评论了你的朋友圈")
            else -> tr("与你互动")
        }
    }

private fun interactionDate(seconds: Long): String = if (seconds <= 0) tr("时间未知") else
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(seconds * 1000))
