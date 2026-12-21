package dev.agentwechat.litetalk.official

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** 资料页要打开的账号（打开时已知的标题用于资料未加载前的占位）。 */
private data class OfficialProfileRef(val username: String, val title: String)

/**
 * 公众号 / 服务号中心（iOS OfficialAccountsHub 的 Android 版）。
 *
 * 四个页签：服务号、订阅号（由通讯录 gh_ 账号分组）、订阅号更新（聚合各订阅号最近文章）、
 * 搜索关注（biz_search，可关注）。点账号或搜索结果进入 [OfficialAccountDetail]（本组件内部切换，
 * 返回即回原页签）；点文章走 [onOpenArticle]，网页查看器由宿主实现。
 *
 * @param account 当前登录账号（作状态键用，不注入请求）
 * @param call 宿主注入的 Rust 数据入口；generation / account 由宿主自行补齐
 * @param onBack 返回上一级
 * @param onOpenArticle 打开文章：传入可打开的 http(s) URL 与标题
 */
@Composable
internal fun OfficialAccountsPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onOpenArticle: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val state = remember(account) { OfficialAccountsState(call = { request -> latestCall(request) }) }
    var opened by remember(account) { mutableStateOf<OfficialProfileRef?>(null) }
    val colors = PyTheme.colors
    val type = PyTheme.type

    val target = opened
    if (target != null) {
        OfficialAccountDetail(
            account = account,
            call = call,
            username = target.username,
            title = target.title,
            onBack = { opened = null },
            onOpenArticle = onOpenArticle,
            modifier = modifier,
        )
        return
    }

    LaunchedEffect(state) {
        state.refreshDirectory()
        state.loadFeed()
    }
    LaunchedEffect(state.mode) {
        if (state.mode == OfficialHubMode.FEED) state.loadFeed()
    }

    fun refresh() {
        if (state.directoryBusy || state.feedBusy || state.searching || state.loadingMore) return
        scope.launch {
            when (state.mode) {
                OfficialHubMode.SERVICE, OfficialHubMode.SUBSCRIPTION -> {
                    state.refreshDirectory()
                    state.loadFeed(force = true)
                }
                OfficialHubMode.FEED -> state.loadFeed(force = true)
                OfficialHubMode.SEARCH -> if (state.submitted) state.search(0)
            }
        }
    }

    fun submitSearch() {
        state.selectMode(OfficialHubMode.SEARCH)
        if (state.query.isNotBlank() && !state.searching) {
            scope.launch { state.search(0) }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = hubNavigationTitle(state.mode),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = ::refresh,
                    icon = PyIcons.refresh,
                    enabled = !state.directoryBusy && !state.feedBusy && !state.searching && !state.loadingMore,
                )
            },
        )
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PySearchField(
                value = state.query,
                onValueChange = state::onQueryChange,
                placeholder = tr("搜索服务号、公众号或微信号"),
                onSubmit = ::submitSearch,
            )
            PySegmentedControl(
                options = OfficialHubMode.values().map { it.title() },
                selectedIndex = state.mode.ordinal,
                onSelect = { index -> OfficialHubMode.values().getOrNull(index)?.let(state::selectMode) },
            )
        }
        state.followNotice?.let { notice ->
            PyNotice(
                content = notice,
                tone = PyNoticeTone.Success,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        state.followError?.let { error ->
            PyNotice(
                content = error,
                tone = PyNoticeTone.Error,
                action = PyNoticeAction(text = tr("知道了"), onClick = { state.dismissFollowNotice() }),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        val contentModifier = Modifier.weight(1f).fillMaxWidth()
        when (state.mode) {
            OfficialHubMode.SERVICE, OfficialHubMode.SUBSCRIPTION -> OfficialAccountsListSection(
                state = state,
                mode = state.mode,
                onOpen = { account2 -> opened = OfficialProfileRef(account2.id, account2.title) },
                onRetry = { scope.launch { state.refreshDirectory() } },
                modifier = contentModifier,
            )
            OfficialHubMode.FEED -> OfficialFeedSection(
                state = state,
                onOpenArticle = onOpenArticle,
                onRetry = { scope.launch { state.loadFeed(force = true) } },
                modifier = contentModifier,
            )
            OfficialHubMode.SEARCH -> OfficialSearchSection(
                state = state,
                onOpen = { item ->
                    val biz = item.bizUsername
                    if (!biz.isNullOrBlank()) {
                        opened = OfficialProfileRef(biz, item.title)
                    } else {
                        OfficialLinks.openableUrl(item.url)?.let { url -> onOpenArticle(url, item.title) }
                    }
                },
                onFollow = { biz -> scope.launch { state.follow(biz, true) } },
                onLoadMore = { scope.launch { state.loadMoreSearchResults() } },
                modifier = contentModifier,
            )
        }
    }
}

/** 顶部加载行：转圈 + 一句说明。 */
@Composable
private fun OfficialLoadingRow(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(strokeWidth = 2.dp)
        Text(text = text, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
    }
}

/** 服务号 / 订阅号列表。 */
@Composable
private fun OfficialAccountsListSection(
    state: OfficialAccountsState,
    mode: OfficialHubMode,
    onOpen: (OfficialAccount) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accounts = state.accountsFor(mode)
    val latest = state.latestByAccount
    when {
        state.directoryBusy && state.accounts.isEmpty() -> OfficialLoadingRow(tr("正在读取公众号列表…"), modifier)
        state.directoryError != null && state.accounts.isEmpty() -> Column(
            modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PyErrorNotice(
                text = state.directoryError.orEmpty(),
                action = PyNoticeAction(text = tr("重试"), onClick = onRetry, enabled = !state.directoryBusy),
            )
        }
        accounts.isEmpty() -> PyEmptyState(
            icon = PyIcons.favorites,
            title = if (mode == OfficialHubMode.SERVICE) tr("暂无服务号") else tr("暂无订阅号"),
            description = if (state.query.isNotBlank()) {
                tr("未找到相关账号")
            } else {
                tr("可在「搜索关注」中查找并关注。")
            },
            modifier = modifier,
        )
        else -> LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item(key = "list") {
                PyGroupedCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                    accounts.forEachIndexed { index, account ->
                        if (index > 0) PyRowDivider()
                        OfficialAccountRow(
                            account = account,
                            latest = latest[account.id],
                            onClick = { onOpen(account) },
                        )
                    }
                }
            }
            if (state.directoryBusy) {
                item(key = "busy") { OfficialLoadingRow(tr("正在读取公众号列表…")) }
            }
        }
    }
}

/** 订阅号更新流：把各订阅号最近的文章按时间倒序聚合。 */
@Composable
private fun OfficialFeedSection(
    state: OfficialAccountsState,
    onOpenArticle: (String, String?) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = state.filteredFeed
    when {
        state.feedBusy && state.feedEntries.isEmpty() -> OfficialLoadingRow(tr("正在聚合订阅号最新文章…"), modifier)
        entries.isEmpty() -> PyEmptyState(
            icon = PyIcons.favorites,
            title = tr("暂无订阅号更新"),
            description = if (state.query.isNotBlank()) {
                tr("未找到相关账号")
            } else {
                state.feedError ?: tr("关注订阅号并连接账号后，可在此聚合浏览最新文章。")
            },
            modifier = modifier,
        )
        else -> Column(modifier = modifier) {
            state.feedError?.let {
                PyErrorNotice(
                    text = it,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    action = PyNoticeAction(text = tr("重试"), onClick = onRetry),
                )
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "feed") {
                    PyGroupedCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                        entries.forEachIndexed { index, entry ->
                            if (index > 0) PyRowDivider()
                            OfficialFeedArticleCard(
                                entry = entry,
                                onClick = {
                                    OfficialLinks.openableUrl(entry.article.contentUrl)?.let { url ->
                                        onOpenArticle(url, entry.article.title)
                                    }
                                },
                            )
                        }
                    }
                }
                if (state.feedBusy) {
                    item(key = "busy") { OfficialLoadingRow(tr("正在聚合订阅号最新文章…")) }
                }
            }
        }
    }
}

/** 搜索关注页签：biz_search 结果 + 关注。 */
@Composable
private fun OfficialSearchSection(
    state: OfficialAccountsState,
    onOpen: (OfficialSearchItem) -> Unit,
    onFollow: (String) -> Unit,
    onLoadMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = state.searchItems
    when {
        state.searching -> OfficialLoadingRow(tr("正在搜索…"), modifier)
        items.isEmpty() -> PyEmptyState(
            icon = PyIcons.search,
            title = if (state.submitted) tr("未找到相关账号") else tr("搜索服务号与公众号"),
            description = state.searchError ?: tr("输入名称或微信号，点击键盘上的搜索。"),
            modifier = modifier,
        )
        else -> LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.searchError?.let { error ->
                item(key = "search-error") {
                    PyErrorNotice(text = error, modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
            item(key = "results") {
                PyGroupedCard(modifier = Modifier.padding(horizontal = 16.dp)) {
                    items.forEachIndexed { index, item ->
                        if (index > 0) PyRowDivider()
                        val biz = item.bizUsername.orEmpty()
                        OfficialSearchResultRow(
                            item = item,
                            followed = biz.isNotBlank() && state.isFollowed(biz),
                            busy = biz.isNotBlank() && state.isFollowBusy(biz),
                            onOpen = { onOpen(item) },
                            onFollow = { if (biz.isNotBlank()) onFollow(biz) },
                        )
                    }
                }
            }
            if (state.canLoadMoreSearch) {
                item(key = "load-more") {
                    PySecondaryButton(
                        text = if (state.loadingMore) tr("正在加载更多…") else tr("加载更多"),
                        onClick = onLoadMore,
                        enabled = !state.loadingMore,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}
