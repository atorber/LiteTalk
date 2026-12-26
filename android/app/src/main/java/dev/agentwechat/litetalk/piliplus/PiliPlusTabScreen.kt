package dev.agentwechat.litetalk.piliplus

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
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
    Dynamic("动态"),
    Bangumi("番剧"),
    Live("直播"),
    Articles("专栏"),
    Offline("离线"),
    Messages("私信"),
    Search("搜索"),
    Mine("我的"),
}

private enum class PiliSleepTimerMode(val label: String, val minutes: Int) {
    Off("关闭", 0),
    Min15("15 分钟", 15),
    Min30("30 分钟", 30),
    Min60("60 分钟", 60),
    EndOfVideo("播完本集", -1),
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
    val cacheStore = remember(context, accountId) { PiliOfflineCacheStore(context, accountId) }
    var selectedVideo by remember { mutableStateOf<BiliVideoItem?>(null) }
    var selectedLive by remember { mutableStateOf<Triple<Long, String, String>?>(null) }
    var selectedArticle by remember { mutableStateOf<BiliArticleSummary?>(null) }

    if (selectedVideo != null) {
        PiliVideoDetailScreen(
            api = api,
            cacheStore = cacheStore,
            initialItem = selectedVideo!!,
            shareTargets = shareTargets,
            onShareToWeChat = onShareToWeChat,
            onOpenInWebView = onOpenInWebView,
            onBack = { selectedVideo = null },
        )
        return
    }
    if (selectedLive != null) {
        val (roomId, roomTitle, roomAuthor) = selectedLive!!
        PiliLiveRoomScreen(
            api = api,
            roomId = roomId,
            title = roomTitle,
            author = roomAuthor,
            onOpenInWebView = onOpenInWebView,
            onBack = { selectedLive = null },
        )
        return
    }
    if (selectedArticle != null) {
        PiliArticleReaderScreen(
            api = api,
            summary = selectedArticle!!,
            onOpenInWebView = onOpenInWebView,
            onBack = { selectedArticle = null },
        )
        return
    }

    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var section by remember { mutableStateOf(PiliFeedSection.Recommend) }
    var items by remember { mutableStateOf<List<BiliVideoItem>>(emptyList()) }
    var dynamicItems by remember { mutableStateOf<List<BiliDynamicItem>>(emptyList()) }
    var articleItems by remember { mutableStateOf<List<BiliArticleSummary>>(emptyList()) }
    var offlineEntries by remember { mutableStateOf<List<PiliOfflineEntry>>(emptyList()) }
    var pmSessions by remember { mutableStateOf<List<BiliPmSessionItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var searchCategory by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var profile by remember { mutableStateOf<BiliUserProfile?>(null) }
    var qrSession by remember { mutableStateOf<BiliQrSession?>(null) }
    var qrStatus by remember { mutableStateOf<String?>(null) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    fun loadCurrentSection() {
        scope.launch {
            loading = true
            error = null
            runCatching {
                when (section) {
                    PiliFeedSection.Recommend -> api.fetchRecommend()
                    PiliFeedSection.Popular -> api.fetchPopular(1)
                    PiliFeedSection.Dynamic -> {
                        dynamicItems = api.fetchDynamicFeed()
                        emptyList()
                    }
                    PiliFeedSection.Bangumi -> api.fetchBangumiTimeline()
                    PiliFeedSection.Live -> api.fetchLiveRecommend()
                    PiliFeedSection.Articles -> {
                        articleItems = api.fetchArticleList()
                        emptyList()
                    }
                    PiliFeedSection.Offline -> {
                        offlineEntries = cacheStore.listEntries()
                        emptyList()
                    }
                    PiliFeedSection.Messages -> {
                        pmSessions = api.fetchPrivateMessages()
                        emptyList()
                    }
                    PiliFeedSection.Search -> {
                        val q = searchQuery.trim()
                        if (q.isEmpty()) {
                            emptyList()
                        } else {
                            when (searchCategory) {
                                1 -> api.searchLiveRooms(q)
                                2 -> api.searchBangumi(q)
                                3 -> {
                                    articleItems = api.searchArticles(q)
                                    emptyList()
                                }
                                else -> api.searchVideos(q)
                            }
                        }
                    }
                    PiliFeedSection.Mine -> {
                        profile = api.fetchUserProfile()
                        emptyList()
                    }
                }
            }.onSuccess { fetched ->
                if (section != PiliFeedSection.Mine &&
                    section != PiliFeedSection.Dynamic &&
                    section != PiliFeedSection.Messages &&
                    section != PiliFeedSection.Articles &&
                    section != PiliFeedSection.Offline
                ) {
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
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Box(
                        modifier = Modifier
                            .size(PyDim.minTouch)
                            .clip(RoundedCornerShape(50))
                            .clickable { showSettingsDialog = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PyIcons.settings,
                            contentDescription = "PiliPlus 设置",
                            tint = colors.accent,
                            modifier = Modifier.size(20.dp),
                        )
                    }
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
                    placeholder = "搜索 B 站视频 / 直播 / 番剧 / 专栏",
                    onSubmit = { loadCurrentSection() },
                )
                LazyRow(
                    contentPadding = PaddingValues(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(piliSearchCategories) { category ->
                        PyFilterPill(
                            label = category,
                            selected = searchCategory == piliSearchCategories.indexOf(category),
                            onClick = {
                                searchCategory = piliSearchCategories.indexOf(category)
                                loadCurrentSection()
                            },
                        )
                    }
                }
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

        if (section == PiliFeedSection.Dynamic) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (dynamicItems.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.moments,
                                title = "暂无关注动态",
                                description = "登录 B 站账号后可同步关注 UP 主的最新图文与视频动态。",
                            )
                        }
                    }
                } else {
                    items(dynamicItems.size) { index ->
                        val dyn = dynamicItems[index]
                        PyGroupedCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = dyn.bvid.isNotBlank()) {
                                        selectedVideo = BiliVideoItem(
                                            bvid = dyn.bvid,
                                            aid = 0L,
                                            cid = 0L,
                                            title = dyn.videoTitle.ifBlank { dyn.text },
                                            author = dyn.author,
                                            coverUrl = "",
                                            durationSec = 0,
                                            viewCount = 0L,
                                            danmakuCount = 0L,
                                            description = dyn.text,
                                        )
                                    }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(dyn.author, style = type.footnote, color = colors.accent)
                                    Text(dyn.timeLabel, style = type.caption, color = colors.tertiaryText)
                                }
                                if (dyn.text.isNotBlank()) {
                                    Text(dyn.text, style = type.body, color = colors.primaryText, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                }
                                if (dyn.videoTitle.isNotBlank()) {
                                    Text(
                                        text = "视频：${dyn.videoTitle} (${dyn.bvid})",
                                        style = type.footnote,
                                        color = colors.tintBlue,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else if (section == PiliFeedSection.Messages) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (pmSessions.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.messages,
                                title = "暂无 B 站私信会话",
                                description = "登录 B 站账号后可查看私信列表，点击条目可在内置浏览器回复。",
                            )
                        }
                    }
                } else {
                    item {
                        PyGroupedCard {
                            pmSessions.forEachIndexed { idx, pm ->
                                if (idx > 0) PyRowDivider()
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            onOpenInWebView(
                                                "https://message.bilibili.com/#/whisper/mid${pm.talkerId}",
                                                "私信 · ${pm.title}",
                                            )
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(pm.title, style = type.headline, color = colors.primaryText, maxLines = 1)
                                        Text(
                                            text = pm.lastPreview,
                                            style = type.footnote,
                                            color = colors.secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (pm.unreadCount > 0) {
                                        Text(
                                            text = "${pm.unreadCount} 未读",
                                            style = type.caption,
                                            color = colors.destructive,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else if (section == PiliFeedSection.Articles) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (articleItems.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.article,
                                title = "暂无推荐专栏",
                                description = "点击右上角刷新加载 B 站专栏推荐。",
                            )
                        }
                    }
                } else {
                    items(articleItems.size) { idx ->
                        val art = articleItems[idx]
                        PyGroupedCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedArticle = art }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = art.title,
                                    style = type.headline,
                                    color = colors.primaryText,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (art.summary.isNotBlank()) {
                                    Text(
                                        text = art.summary,
                                        style = type.footnote,
                                        color = colors.secondaryText,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(art.author, style = type.caption, color = colors.accent)
                                    Text(
                                        text = "${formatCount(art.views)} 阅读 · ${formatCount(art.likes)} 赞",
                                        style = type.caption,
                                        color = colors.tertiaryText,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else if (section == PiliFeedSection.Offline) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (offlineEntries.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.download,
                                title = "暂无离线缓存视频",
                                description = "在视频详情页点击“离线缓存”即可支持断点续传下载到本地离线观看。",
                            )
                        }
                    }
                } else {
                    items(offlineEntries.size) { idx ->
                        val entry = offlineEntries[idx]
                        PyGroupedCard {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = entry.isCompleted) {
                                        selectedVideo = BiliVideoItem(
                                            bvid = entry.bvid,
                                            aid = 0L,
                                            cid = entry.cid,
                                            title = entry.title,
                                            author = entry.author,
                                            coverUrl = "",
                                            durationSec = 0,
                                            viewCount = 0L,
                                            danmakuCount = 0L,
                                            description = "已从本地离线缓存打开",
                                        )
                                    }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = entry.title,
                                            style = type.headline,
                                            color = colors.primaryText,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${entry.author.ifBlank { entry.bvid }} · ${formatBytes(entry.downloadedBytes)}" +
                                                if (entry.totalBytes > 0L) " / ${formatBytes(entry.totalBytes)}" else "",
                                            style = type.caption,
                                            color = colors.secondaryText,
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        if (!entry.isCompleted && entry.sourceUrl.isNotBlank()) {
                                            PyFilterPill(
                                                label = if (entry.status == "downloading") "暂停" else "续传",
                                                selected = entry.status == "downloading",
                                                onClick = {
                                                    if (entry.status == "downloading") {
                                                        cacheStore.cancelDownload(entry.bvid)
                                                    } else {
                                                        scope.launch {
                                                            cacheStore.downloadWithRangeResume(
                                                                item = BiliVideoItem(
                                                                    bvid = entry.bvid,
                                                                    aid = 0L,
                                                                    cid = entry.cid,
                                                                    title = entry.title,
                                                                    author = entry.author,
                                                                    coverUrl = "",
                                                                    durationSec = 0,
                                                                    viewCount = 0L,
                                                                    danmakuCount = 0L,
                                                                ),
                                                                playUrl = entry.sourceUrl,
                                                                cookieHeader = api.cookieHeader,
                                                                onProgress = {
                                                                    offlineEntries = cacheStore.listEntries()
                                                                },
                                                            )
                                                            offlineEntries = cacheStore.listEntries()
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                        Icon(
                                            imageVector = PyIcons.delete,
                                            contentDescription = "删除缓存",
                                            tint = colors.destructive,
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clickable {
                                                    cacheStore.deleteEntry(entry.bvid)
                                                    offlineEntries = cacheStore.listEntries()
                                                },
                                        )
                                    }
                                }
                                if (entry.status == "downloading" || entry.status == "paused") {
                                    LinearProgressIndicator(
                                        progress = { entry.progress },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = colors.accent,
                                    )
                                }
                                Text(
                                    text = when {
                                        entry.isCompleted -> "已完成 · 点击直接离线播放"
                                        entry.status == "downloading" -> "下载中 ${(entry.progress * 100).toInt()}%"
                                        entry.status == "paused" -> "已暂停（支持 Range 断点续传）"
                                        else -> "下载中断，点击续传重试"
                                    },
                                    style = type.caption,
                                    color = if (entry.isCompleted) colors.accent else colors.tertiaryText,
                                )
                            }
                        }
                    }
                }
            }
        } else if (section == PiliFeedSection.Search && searchCategory == 3) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (articleItems.isEmpty() && !loading) {
                    item {
                        PyGroupedCard {
                            PyEmptyState(
                                icon = PyIcons.article,
                                title = "暂无相关专栏",
                                description = "换个关键词重试。",
                            )
                        }
                    }
                } else {
                    items(articleItems.size) { idx ->
                        val art = articleItems[idx]
                        PyGroupedCard {
                            Column(
                                modifier = Modifier.fillMaxWidth().clickable { selectedArticle = art }.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(art.title, style = type.headline, color = colors.primaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (art.summary.isNotBlank()) {
                                    Text(art.summary, style = type.footnote, color = colors.secondaryText, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(art.author, style = type.caption, color = colors.accent)
                                    Text("${formatCount(art.views)} 阅读 · ${formatCount(art.likes)} 赞", style = type.caption, color = colors.tertiaryText)
                                }
                            }
                        }
                    }
                }
            }
        } else if (section == PiliFeedSection.Mine) {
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
                onImportCookie = { raw ->
                    api.importCookieOrSessData(raw)
                    qrStatus = "已保存 Cookie / SESSDATA，正在校验登录态…"
                    scope.launch {
                        profile = runCatching { api.fetchUserProfile() }.getOrNull()
                        qrStatus = if (profile?.isLoggedIn == true) {
                            "已登录：${profile?.username}"
                        } else {
                            "Cookie 无效或已过期"
                        }
                    }
                },
                onOpenSettings = { showSettingsDialog = true },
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
                                            val roomId = video.bvid.removePrefix("live_").toLongOrNull()
                                            if (roomId != null && roomId > 0L) {
                                                selectedLive = Triple(roomId, video.title, video.author)
                                            } else {
                                                onOpenInWebView("https://live.bilibili.com/${video.bvid.removePrefix("live_")}", video.title)
                                            }
                                        } else if (video.bvid.startsWith("pgc_")) {
                                            onOpenInWebView("https://www.bilibili.com/bangumi/play/ss${video.bvid.removePrefix("pgc_")}", video.title)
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
        if (showSettingsDialog) {
            PiliSettingsDialog(
                api = api,
                onDismiss = { showSettingsDialog = false },
                onClearedLogin = {
                    profile = BiliUserProfile(false, 0, "", 0, 0.0)
                    qrStatus = "已清除 B 站登录态"
                },
            )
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
    onImportCookie: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onLogout: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var cookieInput by remember { mutableStateOf("") }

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
                            text = "登录后可同步个人推荐、动态、私信、高清画质与弹幕互动，Cookie 仅保存在当前微信账号空间内。",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        PyPrimaryButton(
                            text = "生成扫码登录链接",
                            onClick = onStartQrLogin,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = cookieInput,
                            onValueChange = { cookieInput = it },
                            label = { Text("或粘贴 SESSDATA / Cookie 登录") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PySecondaryButton(
                            text = "保存 Cookie 登录",
                            onClick = {
                                onImportCookie(cookieInput)
                                cookieInput = ""
                            },
                            enabled = cookieInput.trim().isNotEmpty(),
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
        item {
            PySectionHeader("播放与弹幕设置")
            PyGroupedCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    PySecondaryButton(
                        text = "打开 PiliPlus 播放器与弹幕设置",
                        onClick = onOpenSettings,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun PiliSettingsDialog(
    api: PiliPlusApi,
    onDismiss: () -> Unit,
    onClearedLogin: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var snapshot by remember { mutableStateOf(api.readSettings()) }
    var playerSnapshot by remember { mutableStateOf(api.readPlayerSettings()) }
    var keywordText by remember { mutableStateOf(api.readPlayerSettings().filterKeywords.joinToString("\n")) }
    val qualities = listOf(32 to "480P", 64 to "720P", 80 to "1080P")

    fun update(next: PiliSettingsSnapshot) {
        snapshot = next
        api.saveSettings(next)
    }

    fun updatePlayer(next: PiliPlayerSettings) {
        playerSnapshot = next
        api.savePlayerSettings(next)
    }

    PyDialog(onDismiss = onDismiss, title = "PiliPlus 播放与弹幕设置", closeLabel = "完成") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("默认清晰度", style = type.footnote, color = colors.secondaryText)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                qualities.forEach { (qn, label) ->
                    PyFilterPill(
                        label = label,
                        selected = snapshot.defaultQuality == qn,
                        onClick = { update(snapshot.copy(defaultQuality = qn)) },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("默认开启弹幕", style = type.body, color = colors.primaryText)
                Switch(
                    checked = snapshot.danmakuEnabled,
                    onCheckedChange = { update(snapshot.copy(danmakuEnabled = it)) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("打开视频自动播放", style = type.body, color = colors.primaryText)
                Switch(
                    checked = snapshot.autoPlay,
                    onCheckedChange = { update(snapshot.copy(autoPlay = it)) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("SponsorBlock 自动空降跳过广告", style = type.body, color = colors.primaryText)
                Switch(
                    checked = snapshot.sponsorBlockEnabled,
                    onCheckedChange = { update(snapshot.copy(sponsorBlockEnabled = it)) },
                )
            }
            Column {
                Text(
                    text = "弹幕透明度：${(snapshot.danmakuOpacity * 100).toInt()}%",
                    style = type.caption,
                    color = colors.secondaryText,
                )
                Slider(
                    value = snapshot.danmakuOpacity,
                    onValueChange = { update(snapshot.copy(danmakuOpacity = it)) },
                    valueRange = 0.25f..1.0f,
                )
            }
            Column {
                Text(
                    text = "弹幕字号倍率：${String.format("%.1fx", snapshot.danmakuFontScale)}",
                    style = type.caption,
                    color = colors.secondaryText,
                )
                Slider(
                    value = snapshot.danmakuFontScale,
                    onValueChange = { update(snapshot.copy(danmakuFontScale = it)) },
                    valueRange = 0.75f..1.4f,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("播放器手势开关", style = type.body, color = colors.primaryText)
                Switch(
                    checked = playerSnapshot.gestureEnabled,
                    onCheckedChange = { updatePlayer(playerSnapshot.copy(gestureEnabled = it)) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("省流偏好（优先低码率）", style = type.body, color = colors.primaryText)
                Switch(
                    checked = playerSnapshot.dataSaver,
                    onCheckedChange = { updatePlayer(playerSnapshot.copy(dataSaver = it)) },
                )
            }
            Column {
                Text(
                    text = "弹幕速度：${String.format("%.1fs", playerSnapshot.danmakuSpeed)}",
                    style = type.caption,
                    color = colors.secondaryText,
                )
                Slider(
                    value = playerSnapshot.danmakuSpeed,
                    onValueChange = { updatePlayer(playerSnapshot.copy(danmakuSpeed = it)) },
                    valueRange = 3.0f..10.0f,
                )
            }
            Text("弹幕类型屏蔽", style = type.caption, color = colors.secondaryText)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "滚动" to playerSnapshot.blockScroll,
                    "顶部" to playerSnapshot.blockTop,
                    "底部" to playerSnapshot.blockBottom,
                    "高级" to playerSnapshot.blockAdvanced,
                ).forEach { (label, blocked) ->
                    PyFilterPill(
                        label = label,
                        selected = blocked,
                        onClick = {
                            updatePlayer(
                                when (label) {
                                    "滚动" -> playerSnapshot.copy(blockScroll = !blocked)
                                    "顶部" -> playerSnapshot.copy(blockTop = !blocked)
                                    "底部" -> playerSnapshot.copy(blockBottom = !blocked)
                                    else -> playerSnapshot.copy(blockAdvanced = !blocked)
                                },
                            )
                        },
                    )
                }
            }
            Column {
                OutlinedTextField(
                    value = keywordText,
                    onValueChange = { keywordText = it },
                    label = { Text("弹幕关键词屏蔽（每行一个）") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                PySecondaryButton(
                    text = "保存关键词屏蔽",
                    onClick = {
                        updatePlayer(
                            playerSnapshot.copy(
                                filterKeywords = keywordText.split('\n').map { it.trim() }.filter { it.isNotEmpty() },
                            ),
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            PySecondaryButton(
                text = "清除本地 B 站 Cookie 登录态",
                onClick = {
                    api.clearSession()
                    onClearedLogin()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PiliVideoDetailScreen(
    api: PiliPlusApi,
    cacheStore: PiliOfflineCacheStore,
    initialItem: BiliVideoItem,
    shareTargets: List<WeChatShareTarget>,
    onShareToWeChat: suspend (threadId: String, title: String, description: String, url: String) -> Boolean,
    onOpenInWebView: (url: String, title: String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    val settingsSnapshot = remember(api) { api.readSettings() }
    val playerSettings = remember(api) { api.readPlayerSettings() }
    var detail by remember(initialItem.bvid) { mutableStateOf(initialItem) }
    var streamUrl by remember(initialItem.bvid) { mutableStateOf<String?>(null) }
    var playUrlInfo by remember(initialItem.bvid) { mutableStateOf<PiliPlayUrlInfo?>(null) }
    var localCachedPath by remember(initialItem.bvid) { mutableStateOf(cacheStore.findCompletedPath(initialItem.bvid)) }
    var danmaku by remember(initialItem.bvid) { mutableStateOf<List<BiliDanmakuItem>>(emptyList()) }
    var comments by remember(initialItem.bvid) { mutableStateOf<List<BiliCommentItem>>(emptyList()) }
    var sponsorSegments by remember(initialItem.bvid) { mutableStateOf<List<BiliSponsorSegment>>(emptyList()) }
    val skippedSegmentIds = remember(initialItem.bvid) { mutableSetOf<String>() }
    var sponsorNotice by remember(initialItem.bvid) { mutableStateOf<String?>(null) }

    var showDanmaku by remember { mutableStateOf(settingsSnapshot.danmakuEnabled) }
    var isExpandedPlayer by remember { mutableStateOf(false) }
    var playbackSec by remember(initialItem.bvid) { mutableFloatStateOf(0f) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var playerRef by remember { mutableStateOf<ExoPlayer?>(null) }
    var loading by remember(initialItem.bvid) { mutableStateOf(true) }
    var showShareDialog by remember { mutableStateOf(false) }
    var shareFeedback by remember { mutableStateOf<String?>(null) }
    var usingFallback by remember(initialItem.bvid) { mutableStateOf(false) }
    var playbackError by remember(initialItem.bvid) { mutableStateOf<String?>(null) }
    var playbackNotice by remember(initialItem.bvid) { mutableStateOf<String?>(null) }
    var retryNonce by remember(initialItem.bvid) { mutableIntStateOf(0) }

    // Sleep timer state
    var sleepTimerMode by remember { mutableStateOf(PiliSleepTimerMode.Off) }
    var sleepRemainingSec by remember { mutableIntStateOf(0) }
    var showSleepDialog by remember { mutableStateOf(false) }

    // Offline cache download progress
    var cacheEntry by remember(initialItem.bvid) {
        mutableStateOf(cacheStore.listEntries().firstOrNull { it.bvid == initialItem.bvid })
    }

    // DLNA casting state
    var showDlnaDialog by remember { mutableStateOf(false) }
    var dlnaScanning by remember { mutableStateOf(false) }
    var dlnaDevices by remember { mutableStateOf<List<DlnaRendererDevice>>(emptyList()) }
    var activeDlnaDevice by remember { mutableStateOf<DlnaRendererDevice?>(null) }
    var dlnaStatus by remember { mutableStateOf<String?>(null) }

    val videoWebUrl = "https://www.bilibili.com/video/${detail.bvid}"
    // 省流偏好：优先 480P（qn=32）；未开启时使用用户默认清晰度。
    val effectiveQn = PiliPlayUrl.effectiveQuality(settingsSnapshot.defaultQuality, playerSettings.dataSaver)

    LaunchedEffect(initialItem.bvid) {
        loading = true
        usingFallback = false
        playbackError = null
        playbackNotice = null
        localCachedPath = cacheStore.findCompletedPath(initialItem.bvid)
        val full = runCatching { api.fetchVideoDetail(initialItem.bvid) }.getOrNull() ?: initialItem
        detail = full
        val cid = full.cid
        if (cid > 0L) {
            streamUrl = runCatching { api.fetchPlayableMp4Url(full.bvid, cid, effectiveQn) }.getOrNull()
            playUrlInfo = runCatching { api.fetchPlayUrlInfo(full.bvid, cid, effectiveQn) }.getOrNull()
            danmaku = runCatching { api.fetchDanmaku(cid, full.aid, full.durationSec) }.getOrDefault(emptyList())
        }
        if (full.aid > 0L) {
            comments = runCatching { api.fetchComments(full.aid) }.getOrDefault(emptyList())
        }
        if (settingsSnapshot.sponsorBlockEnabled && full.bvid.isNotBlank()) {
            sponsorSegments = runCatching { api.fetchSponsorSegments(full.bvid) }.getOrDefault(emptyList())
        }
        loading = false
    }

    // Danmaku playback clock + SponsorBlock auto-skip monitor
    LaunchedEffect(danmaku, showDanmaku, streamUrl, playUrlInfo, localCachedPath, sponsorSegments) {
        while (true) {
            delay(100)
            val player = playerRef
            if (player != null && player.isPlaying) {
                val sec = player.currentPosition / 1000f
                playbackSec = sec
                if (settingsSnapshot.sponsorBlockEnabled && sponsorSegments.isNotEmpty()) {
                    val hit = sponsorSegments.firstOrNull { seg ->
                        sec >= seg.startSec && sec < seg.endSec - 0.5f && seg.uuid !in skippedSegmentIds
                    }
                    if (hit != null) {
                        skippedSegmentIds.add(hit.uuid)
                        runCatching { player.seekTo((hit.endSec * 1000f).toLong()) }
                        sponsorNotice = "SponsorBlock 已空降跳过${hit.label} (${hit.startSec.toInt()}s → ${hit.endSec.toInt()}s)"
                    }
                }
            } else if (showDanmaku && danmaku.isNotEmpty()) {
                playbackSec += 0.1f
            }
        }
    }

    // Sleep timer countdown ticker
    LaunchedEffect(sleepTimerMode) {
        if (sleepTimerMode == PiliSleepTimerMode.Off || sleepTimerMode == PiliSleepTimerMode.EndOfVideo) {
            sleepRemainingSec = 0
            return@LaunchedEffect
        }
        sleepRemainingSec = sleepTimerMode.minutes * 60
        while (sleepRemainingSec > 0) {
            delay(1000)
            sleepRemainingSec -= 1
        }
        runCatching { playerRef?.pause() }
        shareFeedback = "睡眠定时已到期，已自动暂停播放"
        sleepTimerMode = PiliSleepTimerMode.Off
    }

    val playHeaders = remember(api) { api.playHeaders() }
    val playbackSelection = remember(localCachedPath, playUrlInfo, streamUrl, playHeaders, playerSettings.dataSaver) {
        val cached = localCachedPath
        if (cached != null) {
            PiliPlaybackSelection(PiliMediaSourceSpec.LocalFile(cached))
        } else {
            PiliPlaybackPlanner.select(
                info = playUrlInfo,
                streamUrl = streamUrl,
                headers = playHeaders,
                dataSaver = playerSettings.dataSaver,
            )
        }
    }
    val effectiveSourceSpec = remember(playbackSelection, usingFallback, playHeaders) {
        val selection = playbackSelection ?: return@remember null
        val fallback = selection.fallbackUrl?.takeIf { it.isNotBlank() }
        if (usingFallback && fallback != null) {
            PiliMedia3Planner.classifyHttpStream(fallback, playHeaders)
        } else {
            selection.spec
        }
    }
    val fallbackUrl = playbackSelection?.fallbackUrl?.takeIf { it.isNotBlank() }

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
                effectiveSourceSpec != null -> {
                    key(effectiveSourceSpec, retryNonce) {
                        PiliExoPlayerHost(
                            spec = effectiveSourceSpec,
                            modifier = Modifier.fillMaxSize(),
                            autoPlay = settingsSnapshot.autoPlay,
                            speed = playbackSpeed,
                            useController = true,
                            gesturesEnabled = playerSettings.gestureEnabled,
                            onPlayerChanged = { playerRef = it },
                            onEnded = {
                                if (sleepTimerMode == PiliSleepTimerMode.EndOfVideo) {
                                    sleepTimerMode = PiliSleepTimerMode.Off
                                    shareFeedback = "本集已播完，睡眠定时已生效"
                                }
                            },
                            onError = { message ->
                                val fallback = fallbackUrl
                                if (!usingFallback && fallback != null) {
                                    usingFallback = true
                                    playbackError = null
                                    playbackNotice = "主播放源失败（$message），已自动回退到备用直链。"
                                } else {
                                    playbackError = message
                                }
                            },
                        )
                    }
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

            if (playbackError != null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(12.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "播放失败：${playbackError}",
                        style = type.footnote,
                        color = Color.White,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(
                            text = "重试",
                            onClick = {
                                playbackError = null
                                retryNonce++
                            },
                        )
                        PySecondaryButton(
                            text = "网页播放",
                            onClick = { onOpenInWebView(videoWebUrl, detail.title) },
                        )
                    }
                }
            } else if (playbackNotice != null) {
                Text(
                    text = playbackNotice!!,
                    style = type.caption,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }

            if (showDanmaku && danmaku.isNotEmpty()) {
                val opacityAlpha = (settingsSnapshot.danmakuOpacity * 255f).toInt().coerceIn(60, 255)
                val fontScale = settingsSnapshot.danmakuFontScale
                val fillPaint = remember {
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        typeface = Typeface.DEFAULT_BOLD
                    }
                }
                val strokePaint = remember {
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        typeface = Typeface.DEFAULT_BOLD
                        style = Paint.Style.STROKE
                        strokeWidth = 3f
                    }
                }
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val windowSec = playerSettings.danmakuSpeed
                    val laneCount = if (isExpandedPlayer) 7 else 5
                    val textPx = 34f * fontScale
                    fillPaint.textSize = textPx
                    strokePaint.textSize = textPx
                    val laneHeight = (size.height * 0.78f) / laneCount
                    val activeList = danmaku.filter { item ->
                        val age = playbackSec - item.timeSec
                        age in 0f..windowSec && !PiliDanmakuFilter.keywordBlocked(item.text, playerSettings.filterRules)
                    }.take(36)

                    activeList.forEachIndexed { idx, item ->
                        val progress = ((playbackSec - item.timeSec) / windowSec).coerceIn(0f, 1f)
                        val textWidth = fillPaint.measureText(item.text)
                        val x = size.width - progress * (size.width + textWidth + 40f)
                        val lane = (idx + item.text.hashCode().and(0x7FFFFFFF)) % laneCount
                        val y = (lane + 1) * laneHeight
                        val rgb = if (item.colorInt == 0) 0xFFFFFF else (item.colorInt and 0xFFFFFF)
                        fillPaint.color = (opacityAlpha shl 24) or rgb
                        strokePaint.color = (opacityAlpha shl 24) or 0x000000
                        drawContext.canvas.nativeCanvas.drawText(item.text, x, y, strokePaint)
                        drawContext.canvas.nativeCanvas.drawText(item.text, x, y, fillPaint)
                    }
                }
            }

            if (localCachedPath != null) {
                Text(
                    text = "离线缓存播放",
                    style = type.caption,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                PyFilterPill(
                    label = if (showDanmaku) "弹幕开 (${danmaku.size})" else "弹幕关",
                    selected = showDanmaku,
                    onClick = { showDanmaku = !showDanmaku },
                )
            }
            item {
                PyFilterPill(
                    label = if (isExpandedPlayer) "收起大屏" else "大屏播放",
                    selected = isExpandedPlayer,
                    onClick = { isExpandedPlayer = !isExpandedPlayer },
                )
            }
            item {
                PyFilterPill(
                    label = if (playbackSpeed == 1f) "倍速" else "${playbackSpeed}x",
                    selected = playbackSpeed != 1f,
                    onClick = { playbackSpeed = nextPiliPlaybackSpeed(playbackSpeed) },
                )
            }
            item {
                val timerLabel = when {
                    sleepTimerMode == PiliSleepTimerMode.EndOfVideo -> "定时：播完本集"
                    sleepRemainingSec > 0 -> "定时 ${sleepRemainingSec / 60}:${"%02d".format(sleepRemainingSec % 60)}"
                    else -> "睡眠定时"
                }
                PyFilterPill(
                    label = timerLabel,
                    selected = sleepTimerMode != PiliSleepTimerMode.Off,
                    onClick = { showSleepDialog = true },
                )
            }
            item {
                val cacheLabel = when {
                    localCachedPath != null || cacheEntry?.isCompleted == true -> "已离线缓存"
                    cacheEntry?.status == "downloading" -> "缓存 ${(cacheEntry!!.progress * 100).toInt()}%"
                    else -> "离线缓存"
                }
                PyFilterPill(
                    label = cacheLabel,
                    selected = localCachedPath != null || cacheEntry?.status == "downloading",
                    onClick = {
                        val url = streamUrl
                        if (localCachedPath != null) {
                            shareFeedback = "该视频已在本地离线缓存中"
                        } else if (cacheEntry?.status == "downloading") {
                            cacheStore.cancelDownload(detail.bvid)
                            shareFeedback = "已暂停缓存（支持断点续传）"
                        } else if (url.isNullOrBlank()) {
                            shareFeedback = "当前视频暂无直链可缓存"
                        } else {
                            shareFeedback = "开始离线缓存（支持 Range 断点续传）…"
                            scope.launch {
                                cacheStore.downloadWithRangeResume(
                                    item = detail,
                                    playUrl = url,
                                    cookieHeader = api.cookieHeader,
                                    onProgress = { progressEntry ->
                                        cacheEntry = progressEntry
                                        if (progressEntry.isCompleted) {
                                            localCachedPath = progressEntry.localPath
                                            shareFeedback = "离线缓存完成，下次将自动本地播放"
                                        }
                                    },
                                )
                            }
                        }
                    },
                )
            }
            item {
                PyFilterPill(
                    label = if (activeDlnaDevice != null) "已投屏" else "DLNA 投屏",
                    selected = activeDlnaDevice != null,
                    onClick = {
                        showDlnaDialog = true
                        if (dlnaDevices.isEmpty() && !dlnaScanning) {
                            scope.launch {
                                dlnaScanning = true
                                dlnaStatus = "正在局域网搜索 DLNA / UPnP 电视设备…"
                                dlnaDevices = PiliDlnaCaster.discoverDevices()
                                dlnaScanning = false
                                dlnaStatus = if (dlnaDevices.isEmpty()) "未发现局域网 DLNA 设备，请确认在同一 Wi-Fi 下" else "发现 ${dlnaDevices.size} 台投屏设备"
                            }
                        }
                    },
                )
            }
            item {
                PyFilterPill(
                    label = "分享到微信",
                    selected = false,
                    onClick = { showShareDialog = true },
                )
            }
        }

        sponsorNotice?.let { notice ->
            Text(
                text = notice,
                style = type.footnote,
                color = colors.tintBlue,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 3.dp),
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

    if (showSleepDialog) {
        PyDialog(
            onDismiss = { showSleepDialog = false },
            title = "睡眠定时自动暂停",
            closeLabel = "关闭",
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PiliSleepTimerMode.entries.forEach { mode ->
                    PyFilterPill(
                        label = mode.label,
                        selected = sleepTimerMode == mode,
                        onClick = {
                            sleepTimerMode = mode
                            showSleepDialog = false
                            shareFeedback = if (mode == PiliSleepTimerMode.Off) "已关闭睡眠定时" else "已设置睡眠定时：${mode.label}"
                        },
                    )
                }
            }
        }
    }

    if (showDlnaDialog) {
        PyDialog(
            onDismiss = { showDlnaDialog = false },
            title = "局域网 DLNA 投屏",
            closeLabel = "关闭",
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                dlnaStatus?.let {
                    Text(it, style = type.footnote, color = colors.secondaryText)
                }
                if (dlnaScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = colors.accent)
                }
                dlnaDevices.forEachIndexed { idx, device ->
                    if (idx > 0) PyRowDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val castUrl = streamUrl
                                if (castUrl.isNullOrBlank()) {
                                    dlnaStatus = "当前视频暂无可投屏直链"
                                    return@clickable
                                }
                                scope.launch {
                                    dlnaStatus = "正在投屏到 ${device.friendlyName}…"
                                    PiliDlnaCaster.castMedia(device, castUrl, detail.title)
                                        .onSuccess {
                                            activeDlnaDevice = device
                                            dlnaStatus = "已投屏至 ${device.friendlyName}"
                                            shareFeedback = "正在通过 DLNA 投屏至 ${device.friendlyName}"
                                        }
                                        .onFailure { err ->
                                            dlnaStatus = "投屏失败：${err.message ?: "设备无响应"}"
                                        }
                                }
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.friendlyName, style = type.body, color = colors.primaryText)
                            Text(device.location, style = type.caption, color = colors.tertiaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(PyIcons.devices, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PySecondaryButton(
                        text = "重新扫描",
                        onClick = {
                            scope.launch {
                                dlnaScanning = true
                                dlnaStatus = "正在搜索局域网 DLNA 设备…"
                                dlnaDevices = PiliDlnaCaster.discoverDevices()
                                dlnaScanning = false
                                dlnaStatus = if (dlnaDevices.isEmpty()) "未发现局域网 DLNA 设备" else "发现 ${dlnaDevices.size} 台设备"
                            }
                        },
                        enabled = !dlnaScanning,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeDlnaDevice != null) {
                        PySecondaryButton(
                            text = "停止投屏",
                            onClick = {
                                val dev = activeDlnaDevice ?: return@PySecondaryButton
                                scope.launch {
                                    PiliDlnaCaster.stopPlayback(dev)
                                    activeDlnaDevice = null
                                    dlnaStatus = "已停止投屏"
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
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

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/** 倍速档位：离散点击切换，规避滑动手势误触。 */
private val piliVideoSpeeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

private fun nextPiliPlaybackSpeed(current: Float): Float {
    val index = piliVideoSpeeds.indexOfFirst { it == current }
    return piliVideoSpeeds[(index + 1) % piliVideoSpeeds.size]
}

/** 搜索分类（旧子系统内嵌搜索的页签，按下标对应 [searchCategory]）。 */
private val piliSearchCategories = listOf("视频", "直播", "番剧", "专栏")
