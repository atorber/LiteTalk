package dev.agentwechat.litetalk.piliplus

import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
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
    Dynamic("动态"),
    Bangumi("番剧"),
    Live("直播"),
    Messages("私信"),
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
    var dynamicItems by remember { mutableStateOf<List<BiliDynamicItem>>(emptyList()) }
    var pmSessions by remember { mutableStateOf<List<BiliPmSessionItem>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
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
                    PiliFeedSection.Messages -> {
                        pmSessions = api.fetchPrivateMessages()
                        emptyList()
                    }
                    PiliFeedSection.Search -> {
                        if (searchQuery.trim().isEmpty()) emptyList() else api.searchVideos(searchQuery.trim())
                    }
                    PiliFeedSection.Mine -> {
                        profile = api.fetchUserProfile()
                        emptyList()
                    }
                }
            }.onSuccess { fetched ->
                if (section != PiliFeedSection.Mine && section != PiliFeedSection.Dynamic && section != PiliFeedSection.Messages) {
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
    val qualities = listOf(32 to "480P", 64 to "720P", 80 to "1080P")

    fun update(next: PiliSettingsSnapshot) {
        snapshot = next
        api.saveSettings(next)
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
    var detail by remember(initialItem.bvid) { mutableStateOf(initialItem) }
    var streamUrl by remember(initialItem.bvid) { mutableStateOf<String?>(null) }
    var danmaku by remember(initialItem.bvid) { mutableStateOf<List<BiliDanmakuItem>>(emptyList()) }
    var comments by remember(initialItem.bvid) { mutableStateOf<List<BiliCommentItem>>(emptyList()) }
    var showDanmaku by remember { mutableStateOf(settingsSnapshot.danmakuEnabled) }
    var isExpandedPlayer by remember { mutableStateOf(false) }
    var playbackSec by remember(initialItem.bvid) { mutableFloatStateOf(0f) }
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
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

    LaunchedEffect(danmaku, showDanmaku, streamUrl) {
        if (!showDanmaku || danmaku.isEmpty()) return@LaunchedEffect
        while (true) {
            delay(50)
            val vv = videoViewRef
            playbackSec = if (vv != null && vv.isPlaying) {
                vv.currentPosition / 1000f
            } else {
                playbackSec + 0.05f
            }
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
                                setOnPreparedListener {
                                    if (settingsSnapshot.autoPlay) start()
                                }
                                videoViewRef = this
                            }
                        },
                        update = { vv -> videoViewRef = vv },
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
                    val windowSec = 6.5f
                    val laneCount = if (isExpandedPlayer) 7 else 5
                    val textPx = 34f * fontScale
                    fillPaint.textSize = textPx
                    strokePaint.textSize = textPx
                    val laneHeight = (size.height * 0.78f) / laneCount
                    val activeList = danmaku.filter { item ->
                        val age = playbackSec - item.timeSec
                        age in 0f..windowSec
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
