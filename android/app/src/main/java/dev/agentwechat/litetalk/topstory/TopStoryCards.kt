package dev.agentwechat.litetalk.topstory

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIconButtonSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 看一看单张内容卡片（对应 iOS TopStoryCardView）。
 *
 * 上半区（点击打开）包含朋友在看社交提示、正文（视频 / 三图 / 单图 / 纯文字）、来源行；
 * 下半区是互动条：在看、评论、稍后看、不感兴趣。
 */
@Composable
internal fun TopStoryCard(
    item: TopStoryItem,
    isWatchLater: Boolean,
    onOpen: () -> Unit,
    onWow: () -> Unit,
    onComments: () -> Unit,
    onWatchLater: () -> Unit,
    onDislike: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PyDim.cardCorner))
            .background(colors.cardBackground),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 10.dp),
        ) {
            TopStoryFriendHeader(item)
            TopStoryBody(item)
            TopStorySourceRow(item)
        }
        PyRowDivider(Modifier.padding(horizontal = 14.dp))
        TopStoryActionRow(item, isWatchLater, onWow, onComments, onWatchLater, onDislike)
    }
}

@Composable
private fun TopStoryFriendHeader(item: TopStoryItem) {
    val colors = PyTheme.colors
    val quote = item.friendComment?.takeIf { it.isNotBlank() }
    val names = item.friendNames.filter { it.isNotBlank() }
    val avatars = item.friendAvatars.filter { it.isNotBlank() }
    if (names.isEmpty() && avatars.isEmpty() && quote == null) return
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        if (names.isNotEmpty() || avatars.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                avatars.take(3).forEachIndexed { index, url ->
                    TopStoryAvatar(
                        id = names.getOrNull(index) ?: "friend-$index-${item.id}",
                        url = url,
                        size = 22.dp,
                        label = names.getOrNull(index) ?: tr("朋友"),
                        modifier = Modifier.padding(end = 2.dp),
                    )
                }
                if (avatars.isNotEmpty()) Spacer(Modifier.width(6.dp))
                Text(
                    text = TopStoryText.friendHeader(item),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                )
            }
        }
        if (quote != null) {
            Text(
                text = TopStoryText.quote(quote),
                style = PyTheme.type.footnote,
                color = colors.secondaryText,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.groupedBackground)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun TopStoryTitle(text: String) {
    if (text.isBlank()) return
    Text(
        text = text,
        style = PyTheme.type.headline,
        color = PyTheme.colors.primaryText,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun TopStorySummary(text: String, title: String) {
    if (text.isBlank() || text == title) return
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = PyTheme.colors.secondaryText,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun TopStoryBody(item: TopStoryItem) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val title = item.title.ifBlank { item.finderFeed?.description?.takeIf { it.isNotBlank() }.orEmpty() }
    if (item.isVideo) {
        TopStoryTitle(title)
        if (title.isNotBlank()) Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.groupedBackground),
        ) {
            TopStoryRemoteImage(
                url = item.coverUrl,
                modifier = Modifier.fillMaxSize(),
                corner = 10.dp,
                contentDescription = title.ifBlank { null },
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.play,
                    contentDescription = tr("播放视频"),
                    tint = Color.White,
                    modifier = Modifier.size(26.dp),
                )
            }
            val seconds = item.finderFeed?.durationSecs ?: 0
            if (seconds > 0) {
                Text(
                    text = TopStoryText.durationLabel(seconds),
                    style = type.caption2,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }
        TopStorySummary(item.summary, title)
        return
    }
    val thumbs = item.thumbUrls.filter { it.isNotBlank() }
    when {
        thumbs.size >= 3 -> {
            TopStoryTitle(title)
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                thumbs.take(3).forEach { url ->
                    TopStoryRemoteImage(
                        url = url,
                        modifier = Modifier.weight(1f).height(82.dp),
                        corner = 8.dp,
                        contentDescription = title.ifBlank { null },
                    )
                }
            }
        }
        thumbs.isNotEmpty() -> {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    TopStoryTitle(title)
                    TopStorySummary(item.summary, title)
                }
                Spacer(Modifier.width(8.dp))
                TopStoryRemoteImage(
                    url = thumbs.first(),
                    modifier = Modifier.width(108.dp).height(76.dp),
                    corner = 8.dp,
                    contentDescription = title.ifBlank { null },
                )
            }
        }
        else -> {
            TopStoryTitle(title)
            TopStorySummary(item.summary, title)
        }
    }
}

@Composable
private fun TopStorySourceRow(item: TopStoryItem) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val hasAvatar = !item.sourceAvatar.isNullOrBlank()
    val hasTime = !item.publishTime.isNullOrBlank()
    if (!hasAvatar && item.source.isBlank() && item.tagLabel.isNullOrBlank() && !hasTime) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasAvatar) {
            TopStoryAvatar(
                id = "source-${item.source}",
                url = item.sourceAvatar,
                size = 16.dp,
                label = item.source,
                modifier = Modifier.padding(end = 4.dp),
            )
        }
        if (item.source.isNotBlank()) {
            Text(
                text = if (item.isVideo) "@${item.source}" else item.source,
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        val tag = item.tagLabel
        if (!tag.isNullOrBlank()) {
            Text(
                text = tag,
                style = type.caption2,
                color = colors.tintOrange,
                maxLines = 1,
                modifier = Modifier
                    .padding(start = 6.dp)
                    .clip(RoundedCornerShape(50))
                    .background(colors.tintOrange.copy(alpha = 0.12f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        if (!item.publishTime.isNullOrBlank()) {
            Text(
                text = item.publishTime,
                style = type.caption2,
                color = colors.tertiaryText,
                maxLines = 1,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
private fun TopStoryActionRow(
    item: TopStoryItem,
    isWatchLater: Boolean,
    onWow: () -> Unit,
    onComments: () -> Unit,
    onWatchLater: () -> Unit,
    onDislike: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        TopStoryActionText(
            text = TopStoryText.wowLabel(item),
            active = item.isWow,
            activeColor = colors.tintOrange,
            onClick = onWow,
        )
        TopStoryActionText(
            text = TopStoryText.commentLabel(item),
            active = false,
            activeColor = colors.secondaryText,
            onClick = onComments,
        )
        TopStoryActionText(
            text = TopStoryText.watchLaterLabel(isWatchLater),
            active = isWatchLater,
            activeColor = colors.tintTeal,
            onClick = onWatchLater,
        )
        Spacer(Modifier.weight(1f))
        PyIconButton(
            label = tr("不感兴趣 / 减少推荐"),
            onClick = onDislike,
            icon = PyIcons.more,
            size = PyIconButtonSize.Sm,
        )
    }
}

@Composable
private fun TopStoryActionText(text: String, active: Boolean, activeColor: Color, onClick: () -> Unit) {
    Text(
        text = text,
        style = PyTheme.type.caption,
        color = if (active) activeColor else PyTheme.colors.secondaryText,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 8.dp),
    )
}
