package dev.agentwechat.litetalk.search

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyColors
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/*
 * 搜索结果的几种行样式：通用行（文章/网页/公众号/小程序/音乐/未知种类）、朋友圈行、
 * 视频号行、微信指数卡片。图片一律不联网加载（不引入第三方依赖），
 * 头像用 PyAvatar 的本地首字兜底，角标/配色对齐 iOS GlobalSearchResultRowView。
 */

/** 通用结果行：账号/小程序行左侧带头像，其余只展示文字。 */
@Composable
internal fun GlobalSearchResultRow(
    item: GlobalSearchResult,
    keyword: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val kind = searchResultKind(item)
    val accountRow = isAccountRow(item)
    val withAvatar = accountRow || kind == "weapp" || kind == "miniProgram" || kind == "music" || kind == "audio" || kind == "ting"
    val cleanSummary = sanitizeSearchText(item.summary)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = isSearchResultOpenable(item), onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (withAvatar) {
            val symbol = if (kind == "music" || kind == "audio" || kind == "ting") PyIcons.music else null
            PyAvatar(
                id = item.bizUsername ?: item.weappUsername ?: item.url.ifEmpty { item.title },
                size = 40.dp,
                symbol = symbol,
                label = item.title,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = highlightKeyword(item.title, keyword, colors.accent),
                    style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val price = item.priceText
                if (!price.isNullOrEmpty()) {
                    Text(
                        text = price,
                        style = type.subheadline.copy(fontWeight = FontWeight.Bold),
                        color = colors.tintOrange,
                        maxLines = 1,
                    )
                }
            }
            if (cleanSummary.isNotEmpty()) {
                Text(
                    text = highlightKeyword(cleanSummary, keyword, colors.accent),
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = if (accountRow) 2 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            ResultMetaLine(item = item)
        }
    }
}

/** 朋友圈结果行：发布者头像 + 昵称 + 正文摘要 + 发布时间。 */
@Composable
internal fun MomentResultRow(
    item: GlobalSearchResult,
    keyword: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val publisher = item.snsPublisher?.takeIf { it.isNotEmpty() } ?: item.source
    val cleanSummary = sanitizeSearchText(item.summary).ifEmpty { sanitizeSearchText(item.title) }
    val time = formatMomentTime(item.snsCreateTime ?: 0L)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = isSearchResultOpenable(item), onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        PyAvatar(id = publisher.ifEmpty { item.title }, size = 40.dp, label = publisher.ifEmpty { item.title })
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = sanitizeSearchText(item.source).ifEmpty { publisher },
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (cleanSummary.isNotEmpty()) {
                Text(
                    text = highlightKeyword(cleanSummary, keyword, colors.accent),
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (time.isNotEmpty()) {
                Text(text = time, style = type.caption, color = colors.tertiaryText, maxLines = 1)
            }
        }
    }
}

/** 视频号结果行：创作者头像 + 标题/摘要 + 点赞/评论/时长。 */
@Composable
internal fun ChannelResultRow(
    item: GlobalSearchResult,
    keyword: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val cleanSummary = sanitizeSearchText(item.summary)
    val meta = buildList {
        item.likeCount?.let { add(tr("点赞 {0}", it)) }
        item.commentCount?.let { add(tr("评论 {0}", it)) }
        durationLabel(item)?.let { add(it) }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = isSearchResultOpenable(item), onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        PyAvatar(
            id = item.finderUsername ?: item.url.ifEmpty { item.title },
            size = 40.dp,
            symbol = PyIcons.video,
            label = item.title,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = highlightKeyword(item.title, keyword, colors.accent),
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (cleanSummary.isNotEmpty()) {
                Text(
                    text = highlightKeyword(cleanSummary, keyword, colors.accent),
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (meta.isNotEmpty()) {
                Text(
                    text = meta.joinToString(" · "),
                    style = type.caption,
                    color = colors.tertiaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 微信指数卡片：只展示关键词、指数值与日环比；折线图本批不做（见报告的未实现清单）。
 */
@Composable
internal fun WxIndexResultCard(
    item: GlobalSearchResult,
    keyword: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val value = item.indexValue
    val rate = item.indexDayRate?.takeIf { it.isNotEmpty() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = isSearchResultOpenable(item), onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = highlightKeyword(item.title, keyword, colors.accent),
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = tr("微信指数"), style = type.caption, color = colors.accent, maxLines = 1)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = if (value != null) String.format(Locale.ROOT, "%,d", value) else "—",
                style = type.headline,
                color = colors.primaryText,
                maxLines = 1,
            )
            if (rate != null) {
                Text(text = rate, style = type.caption, color = colors.secondaryText, maxLines = 1)
            }
        }
    }
}

/** 结果行底部的元信息：种类角标 + 认证信息/来源 + 发布时间。 */
@Composable
private fun ResultMetaLine(item: GlobalSearchResult) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val badge = searchResultBadge(item)
    val verified = item.verifiedInfo?.takeIf { it.isNotEmpty() && it != item.source }
    val source = sanitizeSearchText(item.source)
    val publish = item.publishTime?.takeIf { it.isNotEmpty() }
    val duration = durationLabel(item)
    if (badge == null && verified == null && source.isEmpty() && publish == null && duration == null) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (badge != null) {
            val tint = badge.tint(colors)
            Text(
                text = badge.label(),
                style = type.caption2.copy(fontWeight = FontWeight.Medium),
                color = tint,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(tint.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        Text(
            text = verified ?: source,
            style = type.caption,
            color = if (verified != null) colors.secondaryText else colors.tintTeal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (duration != null) {
            Text(text = duration, style = type.caption2, color = colors.tertiaryText, maxLines = 1)
        }
        if (publish != null) {
            Text(text = "· $publish", style = type.caption2, color = colors.tertiaryText, maxLines = 1)
        }
    }
}

/** 角标配色（对齐 iOS typeBadge 的色相，落到 PyTheme 语义色）。 */
private fun SearchBadge.tint(colors: PyColors): Color = when (this) {
    SearchBadge.SERVICE_ACCOUNT -> colors.tintBlue
    SearchBadge.OFFICIAL_ACCOUNT -> colors.accent
    SearchBadge.MINI_PROGRAM -> colors.tintIndigo
    SearchBadge.CHANNEL -> colors.tintOrange
    SearchBadge.WIKI -> colors.tintTeal
    SearchBadge.QA -> colors.tintIndigo
    SearchBadge.NEWS -> colors.tintOrange
    SearchBadge.SHOP -> colors.tintOrange
    SearchBadge.NOVEL -> colors.warning
    SearchBadge.SERVICE -> colors.tintTeal
    SearchBadge.MOMENTS -> colors.tintIndigo
    SearchBadge.WX_INDEX -> colors.accent
    SearchBadge.MUSIC -> colors.tintOrange
    SearchBadge.ARTICLE -> colors.accent
    SearchBadge.WEB -> colors.tintBlue
}

/**
 * 关键词高亮：先清洗标签与实体，再把关键词（忽略大小写）染成 [color]。
 * 小写化可能改变个别字符长度，因此逐段用原文下标并做越界保护。
 */
internal fun highlightKeyword(raw: String, keyword: String, color: Color): AnnotatedString {
    val clean = sanitizeSearchText(raw)
    val needle = keyword.trim()
    if (clean.isEmpty() || needle.isEmpty()) return AnnotatedString(clean)
    val lower = clean.lowercase(Locale.ROOT)
    val lowerNeedle = needle.lowercase(Locale.ROOT)
    return buildAnnotatedString {
        var start = 0
        while (start < clean.length) {
            val index = lower.indexOf(lowerNeedle, start)
            val end = index + needle.length
            if (index < 0 || end > clean.length) {
                append(clean.substring(start))
                break
            }
            append(clean.substring(start, index))
            withStyle(SpanStyle(color = color)) { append(clean.substring(index, end)) }
            start = end
        }
    }
}

/** 时长文案（mm:ss），没有时长时返回 null。 */
private fun durationLabel(item: GlobalSearchResult): String? {
    val seconds = item.durationSecs
        ?: item.durationMs?.let { if (it > 0) (it + 999) / 1000 else null }
        ?: return null
    if (seconds <= 0) return null
    return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

/** 朋友圈发布时间（秒级时间戳）；0 或缺失时返回空串。 */
private fun formatMomentTime(seconds: Long): String {
    if (seconds <= 0L) return ""
    return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        .format(Date(seconds * 1000L))
}

/** 行内的小图标（搜索建议/热搜/历史等复用）。 */
@Composable
internal fun SearchGlyph(
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = icon,
        contentDescription = null,
        tint = tint,
        modifier = modifier.size(16.dp),
    )
}

/**
 * 按种类分派结果行（对齐 iOS resultRow）：朋友圈 → 朋友圈行，微信指数 → 指数卡片，
 * 视频号 → 视频号行，其余（含未知种类）→ 通用行。
 */
@Composable
internal fun SearchResultRowFor(
    item: GlobalSearchResult,
    keyword: String,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val kind = searchResultKind(item)
    when {
        kind == "moments" || kind == "moment" || !item.snsFeedId.isNullOrEmpty() ->
            MomentResultRow(item = item, keyword = keyword, onOpen = onOpen, modifier = modifier)
        kind == "wxindex" || item.indexValue != null || item.indexSeries.isNotEmpty() ->
            WxIndexResultCard(item = item, keyword = keyword, onOpen = onOpen, modifier = modifier)
        kind == "channel" || kind == "channels" || kind == "finder" ->
            ChannelResultRow(item = item, keyword = keyword, onOpen = onOpen, modifier = modifier)
        else -> GlobalSearchResultRow(item = item, keyword = keyword, onOpen = onOpen, modifier = modifier)
    }
}
