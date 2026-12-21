package dev.agentwechat.litetalk.official

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tealContentColor

/**
 * 公众号中心的行组件：更新流文章卡、账号行、搜索结果行。
 *
 * 这些组件只接纯数据，不持有状态，也不发请求；点击回调由面板注入。
 */

/** 更新流的一张文章卡（对齐 iOS feedArticleRow）。 */
@Composable
internal fun OfficialFeedArticleCard(
    entry: OfficialFeedArticle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val article = entry.article
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OfficialAccountAvatar(
                    id = entry.account,
                    url = entry.brandIconUrl,
                    size = 18.dp,
                    label = entry.accountTitle,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = entry.accountTitle,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                articleDateText(article.createTime)?.let { date ->
                    Spacer(Modifier.width(6.dp))
                    Text(date, style = type.caption2, color = colors.tertiaryText, maxLines = 1)
                }
            }
            Text(
                text = article.title,
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (article.digest.isNotBlank()) {
                Text(
                    text = article.digest,
                    style = type.caption,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            articleStatsText(article.readNum, article.likeNum)?.let { stats ->
                Text(stats, style = type.caption2, color = colors.tertiaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        OfficialRemoteImage(
            url = article.thumbnailUrl,
            size = 72.dp,
            corner = 8.dp,
        )
    }
}

/**
 * 账号行（服务号 / 订阅号列表）。
 *
 * @param account 账号
 * @param latest 该账号最近一篇（来自更新流聚合，可为空）
 * @param onClick 打开资料页
 */
@Composable
internal fun OfficialAccountRow(
    account: OfficialAccount,
    latest: OfficialFeedArticle?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OfficialAccountAvatar(id = account.id, url = latest?.brandIconUrl, size = 44.dp, label = account.title)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = account.title,
                    style = type.body,
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (account.unreadCount > 0) {
                    Spacer(Modifier.width(6.dp))
                    dev.agentwechat.litetalk.pyui.PyUnreadBadge(count = account.unreadCount)
                }
                latest?.let {
                    articleDateText(it.article.createTime)?.let { date ->
                        Spacer(Modifier.width(6.dp))
                        Text(date, style = type.caption, color = colors.secondaryText, maxLines = 1)
                    }
                }
            }
            val preview = latest?.article?.title?.takeIf { it.isNotBlank() }
            Text(
                text = preview ?: tr("点击查看公众号资料与历史文章"),
                style = type.subheadline,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 搜索结果行。
 *
 * @param item 搜索结果
 * @param followed 是否已关注（决定尾部显示「已关注」还是「关注」）
 * @param busy 是否正在发起关注请求
 * @param onOpen 打开结果（biz 结果进资料页，其余由面板决定是否开网页）
 * @param onFollow 点「关注」
 */
@Composable
internal fun OfficialSearchResultRow(
    item: OfficialSearchItem,
    followed: Boolean,
    busy: Boolean,
    onOpen: () -> Unit,
    onFollow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen)) {
            if (OfficialImageBitmaps.resolvable(item.iconUrl) != null) {
                OfficialRemoteImage(url = item.iconUrl, size = 44.dp, corner = 8.dp)
            } else {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.groupedBackground),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = item.title.take(1),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onOpen),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = item.title,
                style = type.body,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.summary.isNotBlank()) {
                Text(
                    text = item.summary,
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (item.source.isNotBlank()) {
                Text(
                    text = item.source,
                    style = type.caption,
                    color = colors.tealContentColor(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            busy -> {
                dev.agentwechat.litetalk.pyui.PySpinner()
            }
            followed -> {
                Text(tr("已关注"), style = type.footnote, color = colors.secondaryText, maxLines = 1)
            }
            else -> {
                dev.agentwechat.litetalk.pyui.PySecondaryButton(
                    text = tr("关注"),
                    onClick = onFollow,
                    modifier = Modifier.heightIn(min = 32.dp),
                )
            }
        }
    }
}

/**
 * 资料页文章行：标题、摘要、统计、时间；贴图文章也在这里（用缩略图占位）。
 */
@Composable
internal fun OfficialProfileArticleRow(
    article: OfficialArticle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onListen: (() -> Unit)? = null,
    listenBusy: Boolean = false,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = article.title,
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (article.digest.isNotBlank()) {
                Text(
                    text = article.digest,
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                articleDateText(article.createTime)?.let {
                    Text(it, style = type.caption2, color = colors.tertiaryText, maxLines = 1)
                }
                articleStatsText(article.readNum, article.likeNum)?.let {
                    Text(it, style = type.caption2, color = colors.tertiaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (onListen != null) {
                    Text(
                        text = if (listenBusy) tr("正在准备…") else tr("朗读"),
                        style = type.caption2,
                        color = colors.accent,
                        modifier = Modifier.clickable(enabled = !listenBusy, onClick = onListen),
                    )
                }
            }
        }
        if (article.isSticker || article.thumbnailUrl != null) {
            OfficialRemoteImage(url = article.thumbnailUrl, size = 64.dp, corner = 6.dp)
        }
    }
}
