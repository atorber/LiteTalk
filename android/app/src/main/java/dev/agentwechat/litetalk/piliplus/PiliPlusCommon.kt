package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPlayBadge
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite

/**
 * PiliPlus 页面的公共小部件：视频卡片、直播卡片、列表状态、加载/空态。
 *
 * 没有图片加载库，封面用「色块 + 播放标记 + 时长」占位，头像用 [PyAvatar] 首字母占位。
 */

/** 视频卡片：封面占位 + 标题（两行）+ UP 名 / 播放弹幕计数 + 可选推荐理由。 */
@Composable
internal fun PiliVideoCard(
    video: PiliVideoItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(PyDim.smallCorner))
                .background(colors.groupedBackground),
            contentAlignment = Alignment.Center,
        ) {
            PyPlayBadge()
            Text(
                text = PiliFormat.duration(video.durationSeconds),
                style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                color = PyTheme.colors.tokenWhite,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .background(colors.primaryText.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = video.title,
            style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = colors.primaryText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = piliAuthorLine(video),
            style = type.caption,
            color = colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (video.rcmdReason.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = video.rcmdReason,
                style = type.caption,
                color = colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** UP 名 · 播放 · 弹幕（与 iOS 列表副标题一致，文案走 `tr`）。 */
internal fun piliAuthorLine(video: PiliVideoItem): String =
    piliDisplayName(video.authorName) + tr(" · ") +
        tr("{0}播放", piliCountText(video.viewCount)) + tr(" · ") +
        tr("{0}弹幕", piliCountText(video.danmakuCount))

/** 直播卡片：封面占位 + 标题 + 主播 / 分区。 */
@Composable
internal fun PiliLiveCard(
    room: PiliLiveRoomItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(PyDim.smallCorner))
                .background(colors.groupedBackground),
            contentAlignment = Alignment.Center,
        ) {
            Text(tr("直播中"), style = type.subheadline, color = colors.secondaryText)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = room.title.ifBlank { tr("直播中") },
            style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = colors.primaryText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = listOf(piliDisplayName(room.uname), room.parentAreaName, room.areaName, tr("{0}人气", piliCountText(room.online)))
                .filter { it.isNotBlank() }
                .joinToString(" · "),
            style = type.caption,
            color = colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 用户搜索行。 */
@Composable
internal fun PiliUserRow(
    user: PiliSearchUserItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
    ) {
        PyAvatar(id = user.mid.toString(), label = user.uname)
        Column(Modifier.weight(1f)) {
            Text(
                text = piliDisplayName(user.uname),
                style = type.body,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (user.sign.isNotBlank()) {
                Text(
                    text = user.sign,
                    style = type.caption,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = tr("{0}粉丝 · {1}视频", piliCountText(user.fans), piliCountText(user.videos)),
                style = type.caption,
                color = colors.tertiaryText,
            )
        }
        if (user.isFollowed) {
            Text(tr("已关注"), style = type.caption, color = colors.accent)
        }
    }
}

/** 列表状态：加载中 / 出错（带重试）/ 空提示。 */
@Composable
internal fun PiliListState(
    loading: Boolean,
    error: String?,
    onRetry: () -> Unit,
    empty: Boolean,
    emptyTitle: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        if (error != null) {
            PyErrorNotice(
                text = error,
                action = PyNoticeAction(text = tr("重试"), onClick = onRetry),
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
        if (loading) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PySpinner()
                Spacer(Modifier.width(8.dp))
                Text(tr("正在加载…"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
            }
        }
        if (!loading && error == null && empty) {
            Text(
                text = emptyTitle,
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}

/** 首行提示（登录态、说明等），可被调用方放在 LazyColumn 的 item 里。 */
@Composable
internal fun PiliHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = PyTheme.colors.secondaryText,
        modifier = modifier.padding(vertical = 8.dp),
    )
}

/** 一行两列的统计数字（播放 / 弹幕 / 点赞等）。 */
@Composable
internal fun PiliStatRow(items: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items.forEach { (label, value) ->
            Column {
                Text(value, style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold), color = PyTheme.colors.primaryText)
                Text(label, style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
            }
        }
    }
}
