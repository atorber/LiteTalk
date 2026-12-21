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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 搜索页：热搜、搜索建议、视频 / UP 主结果（对应 iOS `PiliPlusSearchView`）。
 *
 * 不包含的综合 / 直播 / 番剧 / 专栏结果列入未实现清单。
 * 建议词只在输入过程中短暂展示，不作为独立面板。
 */

/**
 * 搜索页。
 *
 * - [client]：共享客户端；
 * - [onBack]：返回上一页；
 * - [initialKeyword]：进入页面时直接搜索的关键词；
 * - [onOpenVideo]：点击视频结果，打开视频页；
 * - [onOpenUser]：点击 UP 主结果（本批只做列表，不做个人空间）。
 */
@Composable
internal fun PiliPlusSearchScreen(
    client: PiliPlusClient,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialKeyword: String = "",
    onOpenVideo: (PiliVideoItem) -> Unit = {},
    onOpenUser: (PiliSearchUserItem) -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf(initialKeyword) }
    var committed by rememberSaveable { mutableStateOf(initialKeyword) }
    var tab by rememberSaveable { mutableStateOf(0) }
    var page by rememberSaveable { mutableStateOf(1) }
    var videos by remember { mutableStateOf<List<PiliVideoItem>>(emptyList()) }
    var users by remember { mutableStateOf<List<PiliSearchUserItem>>(emptyList()) }
    var hot by remember { mutableStateOf<List<PiliSearchHotItem>>(emptyList()) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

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
        error = null
    }

    LaunchedEffect(committed, tab, page) {
        if (committed.isBlank()) return@LaunchedEffect
        if (page == 1) loading = true else loadingMore = true
        runCatching {
            if (tab == 0) client.searchVideos(committed, page) else client.searchUsers(committed, page)
        }.onSuccess { result ->
            if (tab == 0) {
                val list = result.filterIsInstance<PiliVideoItem>()
                videos = if (page == 1) list else videos + list
            } else {
                val list = result.filterIsInstance<PiliSearchUserItem>()
                users = if (page == 1) list else users + list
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
                placeholder = tr("搜索视频或 UP 主"),
                modifier = Modifier.weight(1f),
                onSubmit = { submit(query) },
            )
        }
        if (committed.isBlank()) {
            PiliSearchLanding(hot = hot, suggestions = suggestions, onPick = { submit(it) }, modifier = Modifier.fillMaxWidth())
        } else {
            PySegmentedControl(
                options = listOf(tr("视频"), tr("UP主")),
                selectedIndex = tab,
                onSelect = { tab = it; page = 1 },
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            )
            PiliSearchResults(
                tab = tab,
                videos = videos,
                users = users,
                loading = loading,
                loadingMore = loadingMore,
                error = error,
                onRetry = { page = 1 },
                onLoadMore = { if (!loadingMore) page++ },
                onOpenVideo = onOpenVideo,
                onOpenUser = onOpenUser,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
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

/** 结果列表（视频 / UP 主），带分页加载。 */
@Composable
private fun PiliSearchResults(
    tab: Int,
    videos: List<PiliVideoItem>,
    users: List<PiliSearchUserItem>,
    loading: Boolean,
    loadingMore: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onOpenVideo: (PiliVideoItem) -> Unit,
    onOpenUser: (PiliSearchUserItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val empty = if (tab == 0) videos.isEmpty() else users.isEmpty()
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
    ) {
        item {
            PiliListState(
                loading = loading,
                error = error,
                onRetry = onRetry,
                empty = !loading && error == null && empty,
                emptyTitle = if (tab == 0) tr("没有找到相关视频") else tr("没有找到相关 UP 主"),
            )
        }
        if (tab == 0) {
            items(videos) { video -> PiliVideoCard(video = video, onClick = { onOpenVideo(video) }) }
        } else {
            items(users) { user -> PiliUserRow(user = user, onClick = { onOpenUser(user) }) }
        }
        if (loadingMore) {
            item {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.Center) { PySpinner() }
            }
        } else if (!loading && error == null && !empty) {
            item { TextButton(onClick = onLoadMore) { Text(tr("加载更多"), Modifier.padding(vertical = 8.dp)) } }
        }
    }
}

