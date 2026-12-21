package dev.agentwechat.litetalk.search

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme

/*
 * 搜一搜的落地引导页（未输入关键词）与输入建议页（已输入但未提交）。
 * 对齐 iOS landingGuideScrollView / suggestionListView：
 * 微信搜一搜标题 + 搜索指定内容宫格、最近在搜（可管理/清空/不再展示）、大家在搜（换一换）、
 * 以及输入时的「搜一搜 关键词」行、搜索建议、直达结果。
 * 页面设置（SearchPageSettingsSheet）本批不做。
 */

/** 历史默认展示条数（iOS：first 6）。 */
private const val HISTORY_PREVIEW_COUNT = 6

/**
 * 落地引导页。[scoped] 非空时表示已在宫格里选定某个频道，只展示「正在搜索 XX」提示。
 */
@Composable
internal fun SearchLandingGuide(
    scoped: SearchVertical?,
    history: List<String>,
    showRecent: Boolean,
    hotWords: List<String>,
    loadingGuide: Boolean,
    onPickVertical: (SearchVertical) -> Unit,
    onSubmitTerm: (String) -> Unit,
    onRefreshGuide: () -> Unit,
    onRemoveHistory: (String) -> Unit,
    onClearHistory: () -> Unit,
    onHideRecent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var editing by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val visibleHistory = if (expanded) history else history.take(HISTORY_PREVIEW_COUNT)
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            if (scoped != null) ScopedVerticalHeader(scoped) else LandingHero()
        }
        if (scoped == null) {
            item { SpecifyGrid(onPickVertical) }
        }
        if (showRecent && history.isNotEmpty()) {
            item {
                HistoryHeader(
                    editing = editing,
                    onToggle = { editing = !editing },
                    onClear = onClearHistory,
                    onHide = onHideRecent,
                )
            }
            item {
                HistoryCard(
                    terms = visibleHistory,
                    editing = editing,
                    onSubmitTerm = onSubmitTerm,
                    onRemove = onRemoveHistory,
                )
            }
            if (history.size > HISTORY_PREVIEW_COUNT) {
                item {
                    SearchLinkText(
                        text = if (expanded) tr("收起部分历史") else tr("查看全部历史"),
                        onClick = { expanded = !expanded },
                    )
                }
            }
        }
        item { HotWordsHeader(loading = loadingGuide, onRefresh = onRefreshGuide) }
        item {
            if (hotWords.isEmpty()) {
                Text(
                    text = tr("输入关键词即可全网搜一搜公众号、文章、视频号、小程序、朋友圈、微信指数与音乐"),
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                )
            } else {
                HotWordGrid(words = hotWords, onSubmitTerm = onSubmitTerm)
            }
        }
    }
}

/** 输入建议页：顶部「搜一搜 关键词」行 + 搜索建议 + 直达结果。 */
@Composable
internal fun SearchSuggestionList(
    query: String,
    suggestions: List<String>,
    instantResults: List<GlobalSearchResult>,
    onSubmitTerm: (String) -> Unit,
    onOpenResult: (GlobalSearchResult) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            PyGroupedCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSubmitTerm(query) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SearchGlyph(PyIcons.search, colors.accent)
                    Text(text = tr("搜一搜"), style = type.subheadline, color = colors.primaryText)
                    Text(
                        text = query,
                        style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (suggestions.isNotEmpty()) {
            item { PySectionHeader(tr("搜索建议")) }
            item {
                PyGroupedCard {
                    suggestions.forEachIndexed { index, term ->
                        if (index > 0) PyRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSubmitTerm(term) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SearchGlyph(PyIcons.search, colors.tertiaryText)
                            Text(
                                text = term,
                                style = type.subheadline,
                                color = colors.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        if (instantResults.isNotEmpty()) {
            item { PySectionHeader(tr("直达结果")) }
            item {
                PyGroupedCard {
                    instantResults.forEachIndexed { index, item ->
                        if (index > 0) PyRowDivider()
                        SearchResultRowFor(
                            item = item,
                            keyword = query,
                            onOpen = { onOpenResult(item) },
                        )
                    }
                }
            }
        }
    }
}

/** 小号文字按钮（管理 / 清空 / 换一换 等）。 */
@Composable
internal fun SearchLinkText(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = PyTheme.colors.accent,
) {
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = color,
        maxLines = 1,
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/** 频道宫格入口的图标（PyIcons 没有与 iOS 一一对应的图标，这里取语义最接近的）。 */
private fun SearchVertical.landingIcon(): ImageVector = when (this) {
    SearchVertical.ALL -> PyIcons.search
    SearchVertical.MOMENTS -> PyIcons.moments
    SearchVertical.ARTICLES -> PyIcons.file
    SearchVertical.OFFICIAL_ACCOUNTS -> PyIcons.contacts
    SearchVertical.SERVICE_ACCOUNTS -> PyIcons.contacts
    SearchVertical.WEAPP -> PyIcons.link
    SearchVertical.CHANNELS -> PyIcons.video
    SearchVertical.MUSIC -> PyIcons.music
    SearchVertical.AUDIO -> PyIcons.voice
    SearchVertical.STICKER -> PyIcons.sticker
    SearchVertical.WX_INDEX -> PyIcons.select
    SearchVertical.SERVICE -> PyIcons.payment
    SearchVertical.WIKI -> PyIcons.file
    SearchVertical.QA -> PyIcons.messages
    SearchVertical.NEWS -> PyIcons.pin
    SearchVertical.SHOP -> PyIcons.tag
    SearchVertical.NOVEL -> PyIcons.favorites
    SearchVertical.WEB -> PyIcons.link
}

@Composable
private fun LandingHero() {
    val colors = PyTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SearchGlyph(PyIcons.search, colors.accent)
            Text(text = tr("微信搜一搜"), style = PyTheme.type.headline, color = colors.primaryText)
        }
        Text(text = tr("搜索指定内容"), style = PyTheme.type.footnote, color = colors.secondaryText)
    }
}

/** 已选定频道后的提示卡：「正在搜索 XX」+ 该频道的输入提示。 */
@Composable
private fun ScopedVerticalHeader(scoped: SearchVertical) {
    val colors = PyTheme.colors
    PyGroupedCard {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SearchGlyph(PyIcons.search, colors.accent)
                Text(
                    text = tr("正在搜索{0}", scoped.title()),
                    style = PyTheme.type.headline,
                    color = colors.primaryText,
                )
            }
            Text(
                text = scoped.placeholder(),
                style = PyTheme.type.footnote,
                color = colors.secondaryText,
            )
        }
    }
}

/** 「搜索指定内容」三列宫格。 */
@Composable
private fun SpecifyGrid(onPick: (SearchVertical) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SearchVertical.landingGrid.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { vertical ->
                    SpecifyCell(vertical = vertical, onPick = onPick, modifier = Modifier.weight(1f))
                }
                repeat(3 - row.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SpecifyCell(
    vertical: SearchVertical,
    onPick: (SearchVertical) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .clickable { onPick(vertical) }
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = vertical.landingIcon(),
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = vertical.title(),
            style = PyTheme.type.subheadline,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 历史标题行：正常态只有「管理」，管理态是「不再展示 / 清空 / 完成」。 */
@Composable
private fun HistoryHeader(
    editing: Boolean,
    onToggle: () -> Unit,
    onClear: () -> Unit,
    onHide: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = tr("最近在搜"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
        Spacer(modifier = Modifier.weight(1f))
        if (editing) {
            SearchLinkText(text = tr("不再展示"), onClick = onHide, color = PyTheme.colors.secondaryText)
            SearchLinkText(text = tr("清空"), onClick = onClear, color = PyTheme.colors.destructive)
            SearchLinkText(text = tr("完成"), onClick = onToggle)
        } else {
            SearchLinkText(text = tr("管理"), onClick = onToggle)
        }
    }
}

@Composable
private fun HistoryCard(
    terms: List<String>,
    editing: Boolean,
    onSubmitTerm: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    val colors = PyTheme.colors
    PyGroupedCard {
        terms.forEachIndexed { index, term ->
            if (index > 0) PyRowDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !editing) { onSubmitTerm(term) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SearchGlyph(PyIcons.refresh, colors.tertiaryText)
                Text(
                    text = term,
                    style = PyTheme.type.subheadline,
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (editing) {
                    Icon(
                        imageVector = PyIcons.close,
                        contentDescription = null,
                        tint = colors.tertiaryText,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { onRemove(term) },
                    )
                }
            }
        }
    }
}

/** 热搜标题行：右侧是「换一换」，加载中换成转圈。 */
@Composable
private fun HotWordsHeader(loading: Boolean, onRefresh: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = tr("大家在搜"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
        Spacer(modifier = Modifier.weight(1f))
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = PyTheme.colors.accent,
            )
        } else {
            SearchLinkText(text = tr("换一换"), onClick = onRefresh)
        }
    }
}

/** 热搜两列宫格：前三名带红/橙/黄序号，其余是圆点。 */
@Composable
private fun HotWordGrid(words: List<String>, onSubmitTerm: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        words.chunked(2).forEachIndexed { rowIndex, row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEachIndexed { columnIndex, word ->
                    HotWordCell(
                        word = word,
                        rank = rowIndex * 2 + columnIndex,
                        onSubmitTerm = onSubmitTerm,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (row.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun HotWordCell(
    word: String,
    rank: Int,
    onSubmitTerm: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .clickable { onSubmitTerm(word) }
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RankBadge(rank)
        Text(
            text = word,
            style = PyTheme.type.footnote,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun RankBadge(rank: Int) {
    val colors = PyTheme.colors
    val tint = when (rank) {
        0 -> colors.destructive
        1 -> colors.tintOrange
        2 -> colors.warning
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier.size(18.dp).clip(CircleShape).background(tint),
        contentAlignment = Alignment.Center,
    ) {
        if (rank < 3) {
            Text(
                text = (rank + 1).toString(),
                style = PyTheme.type.caption2.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                maxLines = 1,
            )
        } else {
            Box(modifier = Modifier.size(4.dp).clip(CircleShape).background(colors.tertiaryText))
        }
    }
}
