package dev.agentwechat.litetalk.piliplus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.flow.filter

/**
 * PiliPlus 页签入口：推荐 / 热门 / 排行 / 直播信息流 + 搜索 + 设置 + 账号。
 *
 * 与 iOS `PiliPlusTabView` 对齐：顶部大标题 + 分段分类 + 水平分区筛选（排行）+ 列表；
 * 右上角是搜索 / 设置 / 账号按钮。
 * 页面内导航（搜索、设置）在 [PiliPlusTab] 内部用状态切换，不依赖外部路由。
 *
 * - [modifier]：外层修饰；
 * - [onOpenVideo]：点击视频时的回调；为 null 时在页签内用 [PiliPlusVideoScreen] 打开（本批默认）。
 */
@Composable
internal fun PiliPlusTab(
    modifier: Modifier = Modifier,
    onOpenVideo: ((PiliVideoItem) -> Unit)? = null,
) {
    val context = LocalContext.current
    val client = rememberPiliClient(context)
    var category by rememberSaveable { mutableStateOf(PiliFeedCategory.Recommend) }
    var partition by rememberSaveable { mutableStateOf(PiliRankingPartition.All) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var selectedVideo by rememberSaveable { mutableStateOf<PiliVideoItem?>(null) }
    var cookieOpen by rememberSaveable { mutableStateOf(false) }
    var accountOpen by rememberSaveable { mutableStateOf(false) }
    var qrOpen by rememberSaveable { mutableStateOf(false) }
    val openVideo: (PiliVideoItem) -> Unit = { video ->
        if (onOpenVideo != null) onOpenVideo(video) else selectedVideo = video
    }
    val openSettings: () -> Unit = { settingsOpen = true }

    BackHandler(enabled = searchOpen) { searchOpen = false }
    BackHandler(enabled = settingsOpen) { settingsOpen = false }

    Column(modifier.fillMaxSize()) {
        if (searchOpen) {
            PiliPlusSearchScreen(
                client = client,
                onBack = { searchOpen = false },
                modifier = Modifier.fillMaxSize(),
                onOpenVideo = { video -> searchOpen = false; openVideo(video) },
                onOpenUser = { /* 本批不做个人空间 */ },
            )
        } else if (settingsOpen) {
            PiliPlusSettings(
                modifier = Modifier.fillMaxSize(),
                onBack = { settingsOpen = false },
            )
        } else {
            PiliFeedBody(
                client = client,
                category = category,
                onCategory = { category = it },
                partition = partition,
                onPartition = { partition = it },
                onSearch = { searchOpen = true },
                onSettings = openSettings,
                onAccount = { accountOpen = true },
                onOpenVideo = openVideo,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }

    selectedVideo?.let { video ->
        PiliPlusVideoScreen(
            bvid = video.bvid,
            aid = video.aid,
            onBack = { selectedVideo = null },
        )
    }
    if (accountOpen) {
        PiliAccountDialog(
            client = client,
            onClose = { accountOpen = false },
            onImportCookie = { cookieOpen = true },
            onQrLogin = { qrOpen = true },
        )
    }
    if (cookieOpen) {
        PiliCookieImportDialog(
            onImport = client::importCookieString,
            onDismiss = { cookieOpen = false },
        )
    }
    if (qrOpen) {
        PiliQrLoginDialog(
            client = client,
            onSuccess = { qrOpen = false },
            onDismiss = { qrOpen = false },
        )
    }
}

/** 首页信息流主体：大标题 + 分类分段 + 分区筛选 + 列表。 */
@Composable
private fun PiliFeedBody(
    client: PiliPlusClient,
    category: PiliFeedCategory,
    onCategory: (PiliFeedCategory) -> Unit,
    partition: PiliRankingPartition,
    onPartition: (PiliRankingPartition) -> Unit,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onAccount: () -> Unit,
    onOpenVideo: (PiliVideoItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var page by rememberSaveable(category) { mutableStateOf(1) }
    var items by remember(category) { mutableStateOf<List<PiliVideoItem>>(emptyList()) }
    var liveRooms by remember(category) { mutableStateOf<List<PiliLiveRoomItem>>(emptyList()) }
    var loading by remember(category) { mutableStateOf(true) }
    var loadingMore by remember(category) { mutableStateOf(false) }
    var error by remember(category) { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(category, partition, page) {
        if (page == 1) { loading = true } else { loadingMore = true }
        runCatching {
            when (category) {
                PiliFeedCategory.Recommend -> client.fetchRecommendFeed(page)
                PiliFeedCategory.Popular -> client.fetchPopular(page)
                PiliFeedCategory.Ranking -> client.fetchRanking(partition)
                PiliFeedCategory.Live -> client.fetchLiveFeed(page)
            }
        }.onSuccess { result ->
            error = null
            when (category) {
                PiliFeedCategory.Live -> {
                    val rooms = result.filterIsInstance<PiliLiveRoomItem>()
                    liveRooms = if (page == 1) rooms else liveRooms + rooms
                }
                else -> {
                    val videos = result.filterIsInstance<PiliVideoItem>()
                    items = if (page == 1) videos else items + videos
                }
            }
        }.onFailure { if (page == 1) error = piliErrorMessage(it) }
        loading = false
        loadingMore = false
    }

    val feedTitles = PiliFeedCategory.entries.map { piliFeedCategoryName(it) }
    Column(modifier) {
        PyLargeTitle(
            title = "PiliPlus",
            actions = {
                PyIconButton(label = tr("搜索"), onClick = onSearch, icon = PyIcons.search)
                PyIconButton(label = tr("设置"), onClick = onSettings, icon = PyIcons.settings)
                PyIconButton(label = tr("账号"), onClick = onAccount, icon = PyIcons.contacts)
            },
        )
        Column(Modifier.padding(horizontal = PyDim.pagePadding)) {
            PySegmentedControl(
                options = feedTitles,
                selectedIndex = PiliFeedCategory.entries.indexOf(category),
                onSelect = { onCategory(PiliFeedCategory.entries[it]) },
            )
        }
        if (category == PiliFeedCategory.Ranking) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(PiliRankingPartition.entries) { p ->
                    PyFilterPill(
                        label = piliRankingName(p),
                        selected = partition == p,
                        onClick = { onPartition(p) },
                    )
                }
            }
        }
        LaunchedEffect(listState, category) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index }
                .filter { it != null }
                .collect { last ->
                    val size = if (category == PiliFeedCategory.Live) liveRooms.size else items.size
                    if (last != null && size > 0 && last >= size - 2) {
                        if (!loading && !loadingMore && error == null) page++
                    }
                }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
        ) {
            item {
                PiliListState(
                    loading = loading,
                    error = error,
                    onRetry = { page = 1 },
                    empty = !loading && error == null && (if (category == PiliFeedCategory.Live) liveRooms.isEmpty() else items.isEmpty()),
                    emptyTitle = if (category == PiliFeedCategory.Live) tr("暂无直播") else tr("暂无视频"),
                )
            }
            if (category == PiliFeedCategory.Live) {
                items(liveRooms) { room ->
                    PiliLiveCard(room = room, onClick = { /* 本批不做直播间 */ })
                }
            } else {
                items(items) { video -> PiliVideoCard(video = video, onClick = { onOpenVideo(video) }) }
            }
            if (loadingMore) {
                item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) { PySpinner() }
                }
            }
        }
    }
}

/** 账号对话框：未登录时提供 Cookie / 扫码两种登录方式；已登录时显示账号信息与退出。 */
@Composable
private fun PiliAccountDialog(
    client: PiliPlusClient,
    onClose: () -> Unit,
    onImportCookie: () -> Unit,
    onQrLogin: () -> Unit,
) {
    val context = LocalContext.current
    var session by remember { mutableStateOf<PiliAccountSession?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var loggedIn by remember { mutableStateOf(client.credentials.isLoggedIn) }
    LaunchedEffect(loggedIn) {
        if (!loggedIn) return@LaunchedEffect
        loading = true
        runCatching { client.fetchAccountInfo() }
            .onSuccess { session = it }
            .onFailure { error = piliErrorMessage(it) }
        loading = false
    }

    PyDialog(
        onDismiss = onClose,
        title = tr("Bilibili 账号"),
        actions = { TextButton(onClick = onClose) { Text(tr("关闭")) } },
    ) {
        if (!loggedIn) {
            PiliHint(tr("尚未登录，请选择一种方式登录 Bilibili 账号。"))
            Spacer(Modifier.height(12.dp))
            PyPrimaryButton(text = tr("导入 Cookie 登录"), onClick = onImportCookie, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            PySecondaryButton(text = tr("扫码登录"), onClick = onQrLogin, modifier = Modifier.fillMaxWidth())
        } else {
            when {
                loading -> PiliHint(tr("正在加载…"))
                session != null -> {
                    val s = session!!
                    Text(s.uname, style = PyTheme.type.headline, color = PyTheme.colors.primaryText)
                    Text(tr("UID {0} · LV{1}", s.mid, s.level), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                    if (s.vipStatus > 0) {
                        Text(tr("大会员"), style = PyTheme.type.caption, color = PyTheme.colors.accent)
                    }
                    Spacer(Modifier.height(12.dp))
                    PiliStatRow(
                        items = listOf(
                            tr("硬币") to s.coinCount.toString(),
                            tr("等级") to s.level.toString(),
                        ),
                    )
                    Spacer(Modifier.height(12.dp))
                    PySecondaryButton(
                        text = tr("退出登录"),
                        onClick = {
                            PiliSession.reset(context)
                            client.reloadCredentials()
                            loggedIn = false
                            session = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> PiliHint(tr("暂无账号信息"))
            }
        }
    }
}
