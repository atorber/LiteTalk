package dev.agentwechat.litetalk.piliplus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 视频详情页，对应 iOS `PiliPlusVideoDetailView` 首批范围：
 * 播放器（durl 直链）+ 清晰度切换 + 分 P 选择 + 简介 / 统计 / 标签 + 弹幕列表 + 评论（根评论与楼中楼）+ 相关推荐。
 * 不做点赞 / 投币 / 收藏 / 关注 / 发评论 / 发弹幕等写操作。
 */

/**
 * 视频详情页入口。
 *
 * - [bvid]：BV 号（可空串，此时用 [aid]）；
 * - [aid]：稿件 av 号；
 * - [onBack]：返回上一页；
 * - [modifier]：外层修饰。
 * 点击相关推荐会在内部再推入一层 [PiliPlusVideoScreen]（由各自独立状态管理返回）。
 */
@Composable
internal fun PiliPlusVideoScreen(
    bvid: String,
    aid: Long,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val client = rememberPiliClient(context)
    val (defaultQn, _) = rememberPiliDefaultQn(context)
    val (playerSettings, _) = rememberPiliPlayerSettings(context)
    var nestedBvid by rememberSaveable { mutableStateOf<String?>(null) }
    var nestedAid by rememberSaveable { mutableStateOf(0L) }

    if (nestedBvid != null) {
        PiliPlusVideoScreen(
            bvid = nestedBvid!!,
            aid = nestedAid,
            onBack = { nestedBvid = null },
            modifier = modifier,
        )
        return
    }

    var detail by remember(bvid, aid) { mutableStateOf<PiliVideoDetail?>(null) }
    var loading by remember(bvid, aid) { mutableStateOf(true) }
    var error by remember(bvid, aid) { mutableStateOf<String?>(null) }
    var detailRetry by remember(bvid, aid) { mutableIntStateOf(0) }
    var pageIndex by rememberSaveable(bvid, aid) { mutableIntStateOf(0) }
    var qn by rememberSaveable(bvid, aid) {
        mutableIntStateOf(PiliPlayUrl.effectiveQuality(defaultQn, playerSettings.dataSaver))
    }
    var stream by remember(bvid, aid) { mutableStateOf<PiliPlayStream?>(null) }
    var streamLoading by remember(bvid, aid) { mutableStateOf(false) }
    var streamError by remember(bvid, aid) { mutableStateOf<String?>(null) }
    var streamRetry by remember(bvid, aid) { mutableIntStateOf(0) }

    LaunchedEffect(bvid, aid, detailRetry) {
        loading = true
        error = null
        runCatching { client.fetchVideoDetail(bvid, aid) }
            .onSuccess { detail = it; pageIndex = 0 }
            .onFailure { error = piliErrorMessage(it) }
        loading = false
    }

    val video = detail?.video
    val page = video?.pages?.getOrNull(pageIndex)
    val cid = page?.cid ?: video?.cid ?: 0L

    LaunchedEffect(cid, qn, streamRetry) {
        if (cid <= 0L) return@LaunchedEffect
        streamLoading = true
        streamError = null
        runCatching { client.fetchVideoPlayStream(video?.bvid ?: bvid, video?.aid ?: aid, cid, qn) }
            .onSuccess { stream = it }
            .onFailure {
                stream = null
                streamError = piliErrorMessage(it)
            }
        streamLoading = false
    }

    val qualities = stream?.availableQualities.orEmpty()
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = tr("视频详情"),
            subtitle = video?.title,
            onBack = onBack,
        )
        PiliPlayerView(stream = stream, modifier = Modifier.fillMaxWidth())
        if (!streamLoading && stream == null && cid > 0L) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PiliHint(streamError ?: tr("暂无可播放的视频流"), Modifier.weight(1f))
                TextButton(onClick = { streamRetry++ }) { Text(tr("重试播放")) }
            }
        }
        if (qualities.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tr("清晰度"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                Spacer(Modifier.weight(1f))
                Text(stream?.qualityLabel.orEmpty(), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
            }
            LazyRow(
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(qualities, key = { it.qn }) { option ->
                    PyFilterPill(
                        label = piliQualityLabel(option.label, option.qn),
                        selected = option.qn == qn,
                        onClick = { qn = option.qn },
                    )
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PiliListState(
                    loading = loading,
                    error = error,
                    onRetry = { detailRetry++ },
                    empty = !loading && error == null && detail == null,
                    emptyTitle = tr("暂无视频信息"),
                )
            }
            val current = detail
            if (current != null && video != null) {
                item { PiliVideoHeader(detail = current) }
                if (video.pages.size > 1) {
                    item { PiliPartSelector(pages = video.pages, selectedIndex = pageIndex, onSelect = { pageIndex = it }) }
                }
                if (cid > 0L) {
                    item { PiliDanmakuSection(client = client, cid = cid) }
                    item { PiliCommentsSection(client = client, oid = video.aid) }
                }
                if (current.related.isNotEmpty()) {
                    item { PySectionHeader(tr("相关推荐")) }
                    items(current.related, key = { it.id }) { related ->
                        PiliVideoCard(
                            video = related,
                            onClick = { nestedBvid = related.bvid; nestedAid = related.aid },
                        )
                    }
                }
            }
        }
    }
}

/** 分 P 选择：与 iOS 一致用横向胶囊列出每个分 P。 */
@Composable
private fun PiliPartSelector(
    pages: List<PiliVideoPage>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = PyDim.pagePadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(pages.size) { index ->
            val page = pages[index]
            PyFilterPill(
                label = tr("P{0} {1}", page.page, page.part.ifBlank { PiliFormat.duration(page.duration) }),
                selected = index == selectedIndex,
                onClick = { onSelect(index) },
            )
        }
    }
}

/** 标题 / 作者 / 统计 / 简介与标签。 */
@Composable
private fun PiliVideoHeader(detail: PiliVideoDetail, modifier: Modifier = Modifier) {
    val video = detail.video
    var descExpanded by rememberSaveable { mutableStateOf(false) }
    PyGroupedCard(modifier.fillMaxWidth()) {
        Text(video.title, style = PyTheme.type.headline, color = PyTheme.colors.primaryText)
        Spacer(Modifier.height(4.dp))
        Text(
            text = video.authorName + tr(" · ") + piliRelativeDateText(video.pubDate),
            style = PyTheme.type.footnote,
            color = PyTheme.colors.secondaryText,
        )
        Spacer(Modifier.height(8.dp))
        PiliStatRow(
            items = listOf(
                tr("播放") to piliCountText(video.viewCount),
                tr("弹幕") to piliCountText(video.danmakuCount),
                tr("点赞") to piliCountText(video.likeCount),
            ),
        )
        if (detail.followerCount > 0L) {
            Spacer(Modifier.height(4.dp))
            Text(tr("{0}粉丝", piliCountText(detail.followerCount)), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
        }
        if (video.desc.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = video.desc,
                style = PyTheme.type.subheadline,
                color = PyTheme.colors.primaryText,
                maxLines = if (descExpanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (video.desc.length > 60) {
                TextButton(onClick = { descExpanded = !descExpanded }) {
                    Text(if (descExpanded) tr("收起简介") else tr("展开简介"))
                }
            }
        }
        if (detail.tags.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(detail.tags.joinToString(tr(" · ")), style = PyTheme.type.caption, color = PyTheme.colors.accent)
        }
        if (detail.argueMsg.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(detail.argueMsg, style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
        }
    }
}

/** 弹幕列表：磁盘缓存优先，未命中时请求并写入缓存；默认折叠只显示前若干条。 */
@Composable
private fun PiliDanmakuSection(client: PiliPlusClient, cid: Long, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var items by remember(cid) { mutableStateOf<List<PiliDanmakuItem>?>(null) }
    var error by remember(cid) { mutableStateOf<String?>(null) }
    var expanded by rememberSaveable(cid) { mutableStateOf(false) }

    LaunchedEffect(cid) {
        items = null
        error = null
        val cached = PiliDanmakuDiskCache.read(context, cid)
        if (cached != null) {
            items = PiliDanmaku.parseResponseBytes(cached)
            return@LaunchedEffect
        }
        runCatching {
            val response = PiliSession.transport().execute(
                PiliHttpRequest(
                    url = PiliEndpoints.danmakuURL(cid),
                    method = "GET",
                    headers = mapOf(
                        "User-Agent" to PiliHttpConstants.browserUserAgent,
                        "Referer" to PiliHttpConstants.referer,
                    ),
                ),
            )
            if (response.statusCode == 200 && response.bodyBytes.isNotEmpty()) {
                PiliDanmakuDiskCache.write(context, cid, response.bodyBytes)
            }
            PiliDanmaku.parseResponseBytes(response.bodyBytes)
        }
            .onSuccess { items = it }
            .onFailure {
                error = piliErrorMessage(it)
                items = emptyList()
            }
    }

    Column(modifier.fillMaxWidth()) {
        PySectionHeader(tr("弹幕列表"))
        val list = items
        when {
            list == null -> Row(verticalAlignment = Alignment.CenterVertically) { PySpinner(); Spacer(Modifier.width(8.dp)); PiliHint(tr("正在加载弹幕…")) }
            list.isEmpty() -> PiliHint(error ?: tr("暂无弹幕"))
            else -> {
                val shown = if (expanded) list else list.take(DANMAKU_PREVIEW_COUNT)
                shown.forEach { item -> PiliDanmakuRow(item) }
                if (list.size > DANMAKU_PREVIEW_COUNT) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) tr("收起弹幕") else tr("展开全部 {0} 条弹幕", list.size))
                    }
                }
            }
        }
    }
}

/** 弹幕列表折叠时显示的条数。 */
private const val DANMAKU_PREVIEW_COUNT = 20

/** 单条弹幕：文本 + 时间 / 模式。 */
@Composable
private fun PiliDanmakuRow(item: PiliDanmakuItem) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(item.text, style = PyTheme.type.subheadline, color = PyTheme.colors.primaryText)
        Text(
            text = PiliFormat.duration(item.timeSeconds.toInt()) + tr(" · ") + piliDanmakuModeName(item.mode),
            style = PyTheme.type.caption,
            color = PyTheme.colors.secondaryText,
        )
    }
}
