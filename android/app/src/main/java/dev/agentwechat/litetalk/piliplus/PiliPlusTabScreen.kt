package dev.agentwechat.litetalk.piliplus

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class WeChatShareTarget(
    val threadId: String,
    val title: String,
)

private enum class PiliFeedSection(val label: String) {
    Recommend("推荐"),
    Popular("热门"),
    Bangumi("番剧"),
    Live("直播"),
    Search("搜索"),
    Mine("我的"),
}

/**
 * Native Kotlin/Compose PiliPlus Bilibili client tab with Recommend / Popular /
 * Bangumi / Live / Search / Mine, QR login, Video Detail + Danmaku overlay, and
 * one-tap sharing of Bilibili video cards into any WeChat conversation.
 */
@Composable
internal fun PiliPlusTabScreen(
    accountId: String,
    shareTargets: List<WeChatShareTarget>,
    onShareToWeChat: suspend (threadId: String, title: String, description: String, url: String) -> Boolean,
    onOpenInWebView: (url: String, title: String) -> Unit,
) {
    val context = LocalContext.current
    val api = remember(context, accountId) { PiliPlusApi(context, accountId) }
    var selectedVideo by remember { mutableStateOf<BiliVideoItem?>(null) }

    if (selectedVideo != null) {
        PiliVideoDetailScreen(
            api = api,
            initialItem = selectedVideo!!,
            shareTargets = shareTargets,
            onShareToWeChat = onShareToWeChat,
            onOpenInWebView = onOpenInWebView,
            onBack = { selectedVideo = null },
        )
        return
    }

    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var section by remember { mutableStateOf(PiliFeedSection.Recommend) }
    var items by remember { mutableStateOf<List<BiliVideoItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var profile by remember { mutableStateOf<BiliUserProfile?>(null) }
    var qrSession by remember { mutableStateOf<BiliQrSession?>(null) }
    var qrStatus by remember { mutableStateOf<String?>(null) }

    fun loadCurrentSection() {
        scope.launch {
            loading = true
            error = null
            runCatching {
                when (section) {
                    PiliFeedSection.Recommend -> api.fetchRecommend()
                    PiliFeedSection.Popular -> api.fetchPopular(1)
                    PiliFeedSection.Bangumi -> api.fetchBangumiTimeline()
                    PiliFeedSection.Live -> api.fetchLiveRecommend()
                    PiliFeedSection.Search -> {
                        if (searchQuery.trim().isEmpty()) emptyList() else api.searchVideos(searchQuery.trim())
                    }
                    PiliFeedSection.Mine -> {
                        profile = api.fetchUserProfile()
                        emptyList()
                    }
                }
            }.onSuccess { fetched ->
                if (section != PiliFeedSection.Mine) {
                    items = fetched
                }
            }.onFailure {
                error = it.message ?: "加载失败，请检查网络"
            }
            loading = false
        }
    }

    LaunchedEffect(section) {
        if (section != PiliFeedSection.Search || searchQuery.isNotBlank()) {
            loadCurrentSection()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyLargeTitle(
            title = "PiliPlus",
            actions = {
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { loadCurrentSection() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.refresh,
                        contentDescription = "刷新",
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )

        LazyRow(
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(PiliFeedSection.entries) { tab ->
                PyFilterPill(
                    label = tab.label,
                    selected = section == tab,
                    onClick = { section = tab },
                )
            }
        }

        if (section == PiliFeedSection.Search) {
            Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
                PySearchField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = "搜索 B 站视频 / UP 主 / BV 号",
                    onSubmit = { loadCurrentSection() },
                )
            }
        }

        if (loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
        }
        error?.let {
            Text(
                text = it,
                style = type.footnote,
                color = colors.destructive,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }

        if (section == PiliFeedSection.Mine) {
            PiliMineSection(
                api = api,
                profile = profile,
                qrSession = qrSession,
                qrStatus = qrStatus,
                onStartQrLogin = {
                    scope.launch {
                        qrStatus = "正在生成登录二维码…"
                        val qr = runCatching { api.generateQrLogin() }.getOrNull()
                        qrSession = qr
                        if (qr == null) {
                            qrStatus = "获取二维码失败"
                            return@launch
                        }
                        qrStatus = "请用哔哩哔哩 App 打开或扫描链接登录"
                        repeat(45) {
                            delay(2000)
                            val poll = runCatching { api.pollQrLogin(qr.qrKey) }.getOrNull() ?: return@repeat
                            when (poll.code) {
                                0 -> {
                                    qrStatus = "登录成功"
                                    qrSession = null
                                    profile = runCatching { api.fetchUserProfile() }.getOrNull()
                                    return@launch
                                }
                                86038 -> {
                                    qrStatus = "二维码已过期，请重新生成"
                                    return@launch
                                }
                                86090 -> qrStatus = "已扫码，请在手机上确认登录"
                            }
                        }
                    }
                },
                onOpenQrInBrowser = { url -> onOpenInWebView(url, "哔哩哔哩扫码登录") },
                onLogout = {
                    api.clearSession()
                    profile = BiliUserProfile(false, 0, "", 0, 0.0)
                    qrStatus = "已退出当前 B 站账号"
                },
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (items.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.piliPlus,
                                title = if (section == PiliFeedSection.Search) "输入关键词搜索视频" else "暂无视频内容",
                                description = "点击右上角刷新或切换分区浏览。",
                            )
                        }
                    }
                } else {
                    items(items.size) { index ->
                        val video = items[index]
                        PyGroupedCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (video.bvid.startsWith("live_")) {
                                            val roomId = video.bvid.removePrefix("live_")
                                            onOpenInWebView("https://live.bilibili.com/$roomId", video.title)
                                        } else if (video.bvid.isNotBlank()) {
                                            selectedVideo = video
                                        }
                                    }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = video.title,
                                    style = type.headline,
                                    color = colors.primaryText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = video.author.ifBlank { "UP 主" },
                                        style = type.footnote,
                                        color = colors.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = buildString {
                                            append(formatCount(video.viewCount))
                                            append(" 播放")
                                            if (video.durationSec > 0) {
                                                append(" · ")
                                                append(formatVideoDuration(video.durationSec))
                                            }
                                        },
                                        style = type.caption,
                                        color = colors.secondaryText,
                                    )
                                }
                                if (video.description.isNotBlank()) {
                                    Text(
                                        text = video.description,
                                        style = type.caption,
                                        color = colors.tertiaryText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PiliMineSection(
    api: PiliPlusApi,
    profile: BiliUserProfile?,
    qrSession: BiliQrSession?,
    qrStatus: String?,
    onStartQrLogin: () -> Unit,
    onOpenQrInBrowser: (String) -> Unit,
    onLogout: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            PySectionHeader("B 站账号（按微信账号独立隔离）")
            PyGroupedCard {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (profile?.isLoggedIn == true) {
                        Text(profile.username, style = type.headline, color = colors.primaryText)
                        Text(
                            text = "UID ${profile.mid} · LV${profile.level} · 硬币 ${profile.coins}",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        PySecondaryButton(text = "退出 B 站账号", onClick = onLogout, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text("未登录 B 站账号", style = type.headline, color = colors.primaryText)
                        Text(
                            text = "登录后可同步个人推荐、高清画质与弹幕互动，Cookie 仅保存在当前微信账号空间内。",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        PyPrimaryButton(
                            text = "生成扫码登录链接",
                            onClick = onStartQrLogin,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    qrSession?.let { qr ->
                        PySecondaryButton(
                            text = "在内置浏览器打开登录页",
                            onClick = { onOpenQrInBrowser(qr.url) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    qrStatus?.let {
                        Text(it, style = type.footnote, color = colors.accent)
                    }
                }
            }
        }
    }
}

@Composable
private fun PiliVideoDetailScreen(
    api: PiliPlusApi,
    initialItem: BiliVideoItem,
    shareTargets: List<WeChatShareTarget>,
    onShareToWeChat: suspend (threadId: String, title: String, description: String, url: String) -> Boolean,
    onOpenInWebView: (url: String, title: String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var detail by remember(initialItem.bvid) { mutableStateOf(initialItem) }
    var streamUrl by remember(initialItem.bvid) { mutableStateOf<String?>(null) }
    var danmaku by remember(initialItem.bvid) { mutableStateOf<List<BiliDanmakuItem>>(emptyList()) }
    var comments by remember(initialItem.bvid) { mutableStateOf<List<BiliCommentItem>>(emptyList()) }
    var showDanmaku by remember { mutableStateOf(true) }
    var isExpandedPlayer by remember { mutableStateOf(false) }
    var danmakuCursor by remember { mutableIntStateOf(0) }
    var loading by remember(initialItem.bvid) { mutableStateOf(true) }
    var showShareDialog by remember { mutableStateOf(false) }
    var shareFeedback by remember { mutableStateOf<String?>(null) }

    val videoWebUrl = "https://www.bilibili.com/video/${detail.bvid}"

    LaunchedEffect(initialItem.bvid) {
        loading = true
        val full = runCatching { api.fetchVideoDetail(initialItem.bvid) }.getOrNull() ?: initialItem
        detail = full
        val cid = full.cid
        if (cid > 0L) {
            streamUrl = runCatching { api.fetchPlayableMp4Url(full.bvid, cid) }.getOrNull()
            danmaku = runCatching { api.fetchDanmaku(cid) }.getOrDefault(emptyList())
        }
        if (full.aid > 0L) {
            comments = runCatching { api.fetchComments(full.aid) }.getOrDefault(emptyList())
        }
        loading = false
    }

    LaunchedEffect(danmaku, showDanmaku) {
        if (!showDanmaku || danmaku.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(2500)
            danmakuCursor = (danmakuCursor + 1) % danmaku.size
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(
            title = detail.bvid,
            onBack = onBack,
            actions = {
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { showShareDialog = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.share, contentDescription = "分享到微信", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { onOpenInWebView(videoWebUrl, detail.title) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.openInBrowser, contentDescription = "网页打开", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
            },
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isExpandedPlayer) 340.dp else 220.dp)
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when {
                loading -> CircularProgressIndicator(color = Color.White)
                !streamUrl.isNullOrBlank() -> {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val headers = mapOf(
                                    "Referer" to "https://www.bilibili.com/",
                                    "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36",
                                )
                                setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                                setVideoURI(Uri.parse(streamUrl), headers)
                                setOnPreparedListener { start() }
                            }
                        },
                    )
                }
                else -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("当前视频需网页端播放", style = type.footnote, color = Color.White)
                        PyPrimaryButton(
                            text = "在内置浏览器观看",
                            onClick = { onOpenInWebView(videoWebUrl, detail.title) },
                        )
                    }
                }
            }

            if (showDanmaku && danmaku.isNotEmpty()) {
                val sample = danmaku[(danmakuCursor % danmaku.size).toInt()]
                Text(
                    text = sample.text,
                    style = type.footnote,
                    color = Color(0xFF000000.toInt() or (sample.colorInt and 0xFFFFFF)).let {
                        if (sample.colorInt == 0) Color.White else it
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PyFilterPill(
                label = if (showDanmaku) "弹幕开 (${danmaku.size})" else "弹幕关",
                selected = showDanmaku,
                onClick = { showDanmaku = !showDanmaku },
            )
            PyFilterPill(
                label = if (isExpandedPlayer) "收起大屏" else "大屏播放",
                selected = isExpandedPlayer,
                onClick = { isExpandedPlayer = !isExpandedPlayer },
            )
            PyFilterPill(
                label = "分享到微信",
                selected = false,
                onClick = { showShareDialog = true },
            )
        }

        shareFeedback?.let {
            Text(
                text = it,
                style = type.footnote,
                color = colors.accent,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PyGroupedCard {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(detail.title, style = type.headline, color = colors.primaryText)
                        Text(
                            text = "${detail.author.ifBlank { "UP 主" }} · ${formatCount(detail.viewCount)} 播放 · ${formatCount(detail.danmakuCount)} 弹幕",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        if (detail.description.isNotBlank()) {
                            Text(detail.description, style = type.footnote, color = colors.secondaryText, maxLines = 6)
                        }
                    }
                }
            }

            item {
                PySectionHeader("热门评论 (${comments.size})")
                PyGroupedCard {
                    if (comments.isEmpty()) {
                        PyEmptyState(icon = PyIcons.messages, title = "暂无评论")
                    } else {
                        comments.forEachIndexed { idx, c ->
                            if (idx > 0) PyRowDivider()
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(c.author, style = type.footnote, color = colors.accent)
                                    Text("赞 ${c.likes}", style = type.caption, color = colors.tertiaryText)
                                }
                                Text(c.message, style = type.body, color = colors.primaryText)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showShareDialog) {
        PyDialog(
            onDismiss = { showShareDialog = false },
            title = "分享视频卡片到微信",
            closeLabel = "取消",
        ) {
            if (shareTargets.isEmpty()) {
                Text("暂无可分享的最近聊天会话。", style = type.footnote, color = colors.secondaryText)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    shareTargets.take(8).forEachIndexed { idx, target ->
                        if (idx > 0) PyRowDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showShareDialog = false
                                    scope.launch {
                                        val ok = onShareToWeChat(
                                            target.threadId,
                                            detail.title,
                                            "${detail.author.ifBlank { "哔哩哔哩" }} · ${detail.bvid}",
                                            videoWebUrl,
                                        )
                                        shareFeedback = if (ok) {
                                            "已将视频卡片发送给 ${target.title}"
                                        } else {
                                            "发送分享卡片失败"
                                        }
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = target.title,
                                style = type.body,
                                color = colors.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Icon(PyIcons.forward, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun formatCount(count: Long): String = when {
    count >= 100_000_000L -> String.format("%.1f亿", count / 100_000_000.0)
    count >= 10_000L -> String.format("%.1f万", count / 10_000.0)
    else -> count.toString()
}

private fun formatVideoDuration(sec: Int): String {
    val m = sec / 60
    val s = sec % 60
    return String.format("%d:%02d", m, s)
}
