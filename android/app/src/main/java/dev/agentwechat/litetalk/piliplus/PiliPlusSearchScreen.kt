package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 搜索页：热搜、建议词、综合 / 视频 / UP 主 / 直播 / 番剧 / 专栏结果，均支持分页。
 * 对应 iOS `PiliPlusSearchView` 与 `PiliSearchTab` 的六类页签。
 */

/** 搜索页签顺序（与 iOS `PiliSearchTab.allCases` 一致）。 */
private val searchTabs = PiliSearchTab.entries

/**
 * 搜索页。
 *
 * - [client]：共享客户端；
 * - [onBack]：返回上一页；
 * - [initialKeyword]：进入页面时直接搜索的关键词；
 * - [onOpenVideo] / [onOpenUser] / [onOpenLive] / [onOpenBangumi] / [onOpenArticle]：点击结果路由。
 */
@Composable
internal fun PiliPlusSearchScreen(
    client: PiliPlusClient,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialKeyword: String = "",
    onOpenVideo: (PiliVideoItem) -> Unit = {},
    onOpenUser: (PiliSearchUserItem) -> Unit = {},
    onOpenLive: (PiliLiveRoomItem) -> Unit = {},
    onOpenBangumi: (PiliBangumiItem) -> Unit = {},
    onOpenArticle: (PiliArticleItem) -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf(initialKeyword) }
    var committed by rememberSaveable { mutableStateOf(initialKeyword) }
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var page by rememberSaveable { mutableIntStateOf(1) }

    var videos by remember { mutableStateOf<List<PiliVideoItem>>(emptyList()) }
    var users by remember { mutableStateOf<List<PiliSearchUserItem>>(emptyList()) }
    var liveRooms by remember { mutableStateOf<List<PiliLiveRoomItem>>(emptyList()) }
    var bangumi by remember { mutableStateOf<List<PiliBangumiItem>>(emptyList()) }
    var articles by remember { mutableStateOf<List<PiliArticleItem>>(emptyList()) }
    var allResult by remember { mutableStateOf<PiliSearchAllResult?>(null) }
    var hot by remember { mutableStateOf<List<PiliSearchHotItem>>(emptyList()) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val activeTab = searchTabs[tabIndex]

    LaunchedEffect(Unit) {
        hot = runCatching { client.fetchHotSearch() }.getOrDefault(emptyList())
    }

    LaunchedEffect(query) {
        suggestions = if (query.isBlank()) {
            emptyList()
        } else {
            runCatching { client.fetchSearchSuggest(query) }.getOrDefault(emptyList())
        }
    }

    fun submit(keyword: String) {
        val k = keyword.trim()
        if (k.isEmpty()) return
        query = k
        committed = k
        page = 1
        videos = emptyList()
        users = emptyList()
        liveRooms = emptyList()
        bangumi = emptyList()
        articles = emptyList()
        allResult = null
        error = null
    }

    LaunchedEffect(committed, tabIndex, page) {
        if (committed.isBlank()) return@LaunchedEffect
        if (page == 1) loading = true else loadingMore = true
        runCatching {
            when (activeTab) {
                PiliSearchTab.All -> {
                    val fetched = client.searchAllMixed(committed, page)
                    val prev = allResult
                    allResult = if (page == 1 || prev == null) fetched else prev.copy(
                        videos = prev.videos + fetched.videos,
                        users = prev.users + fetched.users,
                        bangumi = prev.bangumi + fetched.bangumi,
                        liveRooms = prev.liveRooms + fetched.liveRooms,
                    )
                }
                PiliSearchTab.Video -> {
                    val fetched = client.searchVideos(committed, page)
                    videos = if (page == 1) fetched else videos + fetched
                }
                PiliSearchTab.BiliUser -> {
                    val fetched = client.searchUsers(committed, page)
                    users = if (page == 1) fetched else users + fetched
                }
                PiliSearchTab.Live -> {
                    val fetched = client.searchLiveRooms(committed, page)
                    liveRooms = if (page == 1) fetched else liveRooms + fetched
                }
                PiliSearchTab.Bangumi -> {
                    val fetched = client.searchBangumi(committed, page)
                    bangumi = if (page == 1) fetched else bangumi + fetched
                }
                PiliSearchTab.Article -> {
                    val fetched = client.searchArticles(committed, page)
                    articles = if (page == 1) fetched else articles + fetched
                }
            }
        }.onFailure { if (page == 1) error = piliErrorMessage(it) }
        loading = false
        loadingMore = false
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("搜索"), onBack = onBack) {
            PyIconButton(label = tr("搜索"), onClick = { submit(query) }, icon = PyIcons.search)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索视频 / UP 主 / 直播 / 番剧 / 专栏",
                modifier = Modifier.weight(1f),
                onSubmit = { submit(query) },
            )
        }
        if (committed.isBlank()) {
            PiliSearchLanding(hot = hot, suggestions = suggestions, onPick = { submit(it) }, modifier = Modifier.fillMaxWidth())
        } else {
            PySegmentedControl(
                options = searchTabs.map { piliSearchTabName(it) },
                selectedIndex = tabIndex,
                onSelect = { tabIndex = it; page = 1 },
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            )
            PiliSearchResultsSplit(
                tab = activeTab,
                videos = videos,
                users = users,
                liveRooms = liveRooms,
                bangumi = bangumi,
                articles = articles,
                allResult = allResult,
                loading = loading,
                loadingMore = loadingMore,
                error = error,
                onRetry = { page = 1 },
                onLoadMore = { if (!loadingMore) page++ },
                onOpenVideo = onOpenVideo,
                onOpenUser = onOpenUser,
                onOpenLive = onOpenLive,
                onOpenBangumi = onOpenBangumi,
                onOpenArticle = onOpenArticle,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 页签名。 */
internal fun piliSearchTabName(tab: PiliSearchTab): String = when (tab) {
    PiliSearchTab.All -> "综合"
    PiliSearchTab.Video -> "视频"
    PiliSearchTab.BiliUser -> "UP主"
    PiliSearchTab.Live -> "直播"
    PiliSearchTab.Bangumi -> "番剧"
    PiliSearchTab.Article -> "专栏"
}

/** 搜索首页：热搜词条；输入时显示建议词。 */
@Composable
private fun PiliSearchLanding(
    hot: List<PiliSearchHotItem>,
    suggestions: List<String>,
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (suggestions.isNotEmpty()) {
        LazyColumn(modifier) {
            items(suggestions) { s ->
                Text(
                    text = s,
                    style = PyTheme.type.body,
                    color = PyTheme.colors.primaryText,
                    modifier = Modifier.fillMaxWidth().clickable { onPick(s) }.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
            }
        }
        return
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (hot.isNotEmpty()) {
            item { PiliHint(tr("热搜")) }
            items(hot) { item ->
                Text(
                    text = item.showName.ifBlank { item.keyword },
                    style = PyTheme.type.subheadline,
                    color = PyTheme.colors.primaryText,
                    modifier = Modifier.fillMaxWidth().clickable { onPick(item.keyword) }.padding(vertical = 8.dp),
                )
            }
        } else {
            item { PiliHint(tr("暂无热搜")) }
        }
    }
}

/** 结果列表分发：按页签渲染对应集合，带分页加载。 */
@Composable
private fun PiliSearchResultsSplit(
    tab: PiliSearchTab,
    videos: List<PiliVideoItem>,
    users: List<PiliSearchUserItem>,
    liveRooms: List<PiliLiveRoomItem>,
    bangumi: List<PiliBangumiItem>,
    articles: List<PiliArticleItem>,
    allResult: PiliSearchAllResult?,
    loading: Boolean,
    loadingMore: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenVideo: (PiliVideoItem) -> Unit,
    onOpenUser: (PiliSearchUserItem) -> Unit,
    onOpenLive: (PiliLiveRoomItem) -> Unit,
    onOpenBangumi: (PiliBangumiItem) -> Unit,
    onOpenArticle: (PiliArticleItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEmpty = when (tab) {
        PiliSearchTab.All -> allResult == null || (allResult.videos.isEmpty() && allResult.users.isEmpty() && allResult.bangumi.isEmpty() && allResult.liveRooms.isEmpty())
        PiliSearchTab.Video -> videos.isEmpty()
        PiliSearchTab.BiliUser -> users.isEmpty()
        PiliSearchTab.Live -> liveRooms.isEmpty()
        PiliSearchTab.Bangumi -> bangumi.isEmpty()
        PiliSearchTab.Article -> articles.isEmpty()
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
    ) {
        item {
            PiliListState(
                loading = loading,
                error = error,
                onRetry = onRetry,
                empty = !loading && error == null && isEmpty,
                emptyTitle = "没有找到相关结果",
            )
        }
        when (tab) {
            PiliSearchTab.All -> {
                val combined = allResult
                if (combined != null) {
                    items(combined.videos) { PiliVideoCard(video = it, onClick = { onOpenVideo(it) }) }
                    items(combined.liveRooms) { PiliLiveCard(room = it, onClick = { onOpenLive(it) }) }
                    items(combined.users) { PiliUserRow(user = it, onClick = { onOpenUser(it) }) }
                    items(combined.bangumi) { PiliBangumiRow(item = it, onClick = { onOpenBangumi(it) }) }
                }
            }
            PiliSearchTab.Video -> items(videos) { PiliVideoCard(video = it, onClick = { onOpenVideo(it) }) }
            PiliSearchTab.BiliUser -> items(users) { PiliUserRow(user = it, onClick = { onOpenUser(it) }) }
            PiliSearchTab.Live -> items(liveRooms) { PiliLiveCard(room = it, onClick = { onOpenLive(it) }) }
            PiliSearchTab.Bangumi -> items(bangumi) { PiliBangumiRow(item = it, onClick = { onOpenBangumi(it) }) }
            PiliSearchTab.Article -> items(articles) { PiliArticleRow(item = it, onClick = { onOpenArticle(it) }) }
        }
        if (loadingMore) {
            item {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) { PySpinner() }
            }
        } else if (!loading && error == null && !isEmpty) {
            item { TextButton(onClick = onLoadMore) { Text(tr("加载更多"), Modifier.padding(vertical = 8.dp)) } }
        }
    }
}

/** 番剧搜索结果行。 */
@Composable
private fun PiliBangumiRow(
    item: PiliBangumiItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
    ) {
        Text(item.title, style = PyTheme.type.subheadline, color = PyTheme.colors.primaryText, maxLines = 2)
        Text(
            text = listOf(item.badge, item.newEpDesc, item.score).filter { it.isNotBlank() }.joinToString(" · "),
            style = PyTheme.type.caption,
            color = PyTheme.colors.secondaryText,
        )
    }
}

/** 专栏搜索结果行。 */
@Composable
private fun PiliArticleRow(
    item: PiliArticleItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = item.cvId.toString(), label = item.title)
        Column(Modifier.padding(start = PyDim.rowSpacing)) {
            Text(item.title, style = PyTheme.type.subheadline, color = PyTheme.colors.primaryText, maxLines = 2)
            Text(
                text = listOf(
                    item.authorName.ifBlank { "专栏作者" },
                    piliCountText(item.viewCount) + "阅读",
                    piliCountText(item.likeCount) + "赞",
                ).filter { it.isNotBlank() }.joinToString(" · "),
                style = PyTheme.type.caption,
                color = PyTheme.colors.secondaryText,
            )
        }
    }
}