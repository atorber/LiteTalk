package dev.agentwechat.litetalk.topstory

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIconButtonSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.search.GlobalSearchPanel
import dev.agentwechat.litetalk.web.WeChatWebScreen
import dev.agentwechat.litetalk.web.WebScene
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private data class TopStoryWebTarget(val url: String, val title: String?)

private data class TopStoryToast(val seq: Int, val text: String)

/**
 * 「看一看」主面板（对应 iOS TopStoryPanel.swift）。
 *
 * 四个频道（朋友 / 推荐 / 精选公众号 / 视频）各自维护 offset / last_buffer_base64 / hasMore；
 * 列表 ops：friends、recommend、biz_recommend、video；互动：wow、dislike、comment、comment_list、
 * set_comment；隐私名单：get_colike_block_list、set_colike_block。
 * 纯状态机在 [TopStoryTransitions]，请求 / 回执在 [TopStoryRequests] / [TopStoryResponses]。
 */
@Composable
internal fun TopStoryPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)

    val store = remember(account) {
        runCatching { TopStoryLocalStore(context.applicationContext, account) }.getOrNull()
    }
    var state by remember(account) {
        mutableStateOf(
            TopStoryUiState(
                watchLater = runCatching { store?.loadWatchLater() }.getOrNull().orEmpty(),
                myWow = runCatching { store?.loadMyWow() }.getOrNull().orEmpty(),
            ),
        )
    }

    var toast by remember { mutableStateOf<TopStoryToast?>(null) }
    var toastSeq by remember { mutableIntStateOf(0) }
    var showProfile by remember { mutableStateOf(false) }
    var showWatchLater by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var commentItemId by remember { mutableStateOf<String?>(null) }
    var webTarget by remember { mutableStateOf<TopStoryWebTarget?>(null) }

    fun notify(message: String) {
        toastSeq += 1
        toast = TopStoryToast(toastSeq, message)
    }

    LaunchedEffect(toast?.seq) {
        val currentToast = toast ?: return@LaunchedEffect
        delay(2000)
        if (toast?.seq == currentToast.seq) toast = null
    }

    fun loadTab(tab: TopStoryFeedTab, reset: Boolean) {
        val snapshot = TopStoryTransitions.feed(state, tab)
        val afterBegin = TopStoryTransitions.beginLoad(state, tab, reset)
        if (afterBegin == state) return
        state = afterBegin
        scope.launch {
            val request = if (reset) {
                TopStoryRequests.list(tab, 0)
            } else {
                TopStoryRequests.list(tab, snapshot.nextOffset, snapshot.lastBufferBase64)
            }
            val outcome = topStoryCall(latestCall, request) { TopStoryResponses.topStoryReply(it) }
            state = when (outcome) {
                is TopStoryOutcome.Success -> TopStoryTransitions.finishLoad(state, tab, reset, outcome.value)
                is TopStoryOutcome.Failure -> TopStoryTransitions.failLoad(state, tab, outcome.failure.display)
            }
        }
    }

    LaunchedEffect(account) {
        loadTab(state.selectedTab, true)
    }

    fun selectTab(tab: TopStoryFeedTab) {
        state = TopStoryTransitions.selectTab(state, tab)
        val feed = TopStoryTransitions.feed(state, tab)
        if (!feed.loaded && !feed.loading) loadTab(tab, true)
    }

    fun openItem(item: TopStoryItem) {
        val href = item.url.trim()
        if (href.startsWith("http://") || href.startsWith("https://")) {
            webTarget = TopStoryWebTarget(href, item.title.ifBlank { item.source })
        } else {
            notify(tr("暂无可打开的链接"))
        }
    }

    fun toggleWow(item: TopStoryItem) {
        scope.launch {
            val outcome = topStoryCall(latestCall, TopStoryRequests.wow(item)) { TopStoryResponses.topStoryReply(it) }
            when (outcome) {
                is TopStoryOutcome.Success -> {
                    state = TopStoryTransitions.toggleWow(state, item.id)
                    store?.saveMyWow(state.myWow)
                    notify(outcome.value.message?.takeIf { it.isNotBlank() } ?: tr("已更新「在看」"))
                }
                is TopStoryOutcome.Failure -> notify(outcome.failure.display)
            }
        }
    }

    fun dislike(item: TopStoryItem) {
        state = TopStoryTransitions.removeFromFeeds(state, item.id)
        notify(tr("已减少此类推荐"))
        scope.launch {
            topStoryCall(latestCall, TopStoryRequests.dislike(item)) { TopStoryResponses.topStoryReply(it) }
        }
    }

    fun toggleWatchLater(item: TopStoryItem) {
        if (state.watchLater.any { it.id == item.id }) {
            state = TopStoryTransitions.removeWatchLater(state, item.id)
            store?.saveWatchLater(state.watchLater)
            notify(tr("已移出稍后看"))
        } else {
            state = TopStoryTransitions.addWatchLater(state, item)
            store?.saveWatchLater(state.watchLater)
            notify(tr("已加入稍后看"))
        }
    }

    fun removeWatchLater(id: String) {
        state = TopStoryTransitions.removeWatchLater(state, id)
        store?.saveWatchLater(state.watchLater)
    }

    fun removeMyWow(id: String) {
        state = TopStoryTransitions.removeMyWow(state, id)
        store?.saveMyWow(state.myWow)
    }

    fun loadBlockList(kind: TopStoryBlockKind) {
        state = TopStoryBlockTransitions.beginLoad(state, kind)
        scope.launch {
            val outcome = topStoryCall(latestCall, TopStoryRequests.getColikeBlockList(kind)) {
                TopStoryResponses.topStoryReply(it)
            }
            state = when (outcome) {
                is TopStoryOutcome.Success -> TopStoryBlockTransitions.applyList(
                    state,
                    kind,
                    outcome.value.blockUsernames,
                    outcome.value.blockVersion,
                )
                is TopStoryOutcome.Failure -> TopStoryBlockTransitions.fail(state, kind, outcome.failure.display)
            }
        }
    }

    fun setBlock(kind: TopStoryBlockKind, add: Boolean, username: String) {
        scope.launch {
            val outcome = topStoryCall(latestCall, TopStoryRequests.setColikeBlock(kind, add, username)) {
                TopStoryResponses.topStoryReply(it)
            }
            when (outcome) {
                is TopStoryOutcome.Success -> state = TopStoryBlockTransitions.applySet(state, kind, add, username)
                is TopStoryOutcome.Failure -> notify(outcome.failure.display)
            }
        }
    }

    val web = webTarget
    if (web != null) {
        WeChatWebScreen(
            initialURL = web.url,
            account = account,
            call = call,
            onDismiss = { webTarget = null },
            initialTitle = web.title,
            scene = WebScene.Unknown,
        )
        return
    }

    if (showSearch) {
        GlobalSearchPanel(
            account = account,
            call = call,
            onBack = { showSearch = false },
            onOpenArticle = { url, title ->
                showSearch = false
                webTarget = TopStoryWebTarget(url, title)
            },
            onOpenLink = { url ->
                showSearch = false
                webTarget = TopStoryWebTarget(url, null)
            },
        )
        return
    }

    Box(modifier = modifier.fillMaxSize().background(colors.chatCanvas)) {
        Column(modifier = Modifier.fillMaxSize()) {
            PyInlineTopBar(
                title = tr("看一看"),
                onBack = onBack,
                actions = {
                    PyIconButton(
                        label = tr("搜索"),
                        onClick = { showSearch = true },
                        icon = PyIcons.search,
                        size = PyIconButtonSize.Sm,
                    )
                    PyIconButton(
                        label = tr("稍后看"),
                        onClick = { showWatchLater = true },
                        icon = PyIcons.favorites,
                        size = PyIconButtonSize.Sm,
                    )
                    PyIconButton(
                        label = tr("看一看个人中心"),
                        onClick = { showProfile = true },
                        icon = PyIcons.personCircle,
                        size = PyIconButtonSize.Sm,
                    )
                },
            )
            TopStoryTabRow(selected = state.selectedTab, onSelect = ::selectTab)

            val tab = state.selectedTab
            val feed = TopStoryTransitions.feed(state, tab)
            when {
                feed.items.isEmpty() && feed.loading -> Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    PySpinner(size = PySpinnerSize.Md, label = tr("正在加载看一看…"))
                }
                feed.items.isEmpty() && feed.error != null -> TopStoryFeedMessageState(
                    title = TopStoryText.emptyTitle(tab),
                    description = feed.error,
                    actionText = tr("重新加载"),
                    onAction = { loadTab(tab, true) },
                    modifier = Modifier.weight(1f),
                )
                feed.items.isEmpty() -> TopStoryFeedMessageState(
                    title = TopStoryText.emptyTitle(tab),
                    description = tr("下拉刷新或切换频道查看朋友在看与热点推荐。"),
                    actionText = tr("刷新内容"),
                    onAction = { loadTab(tab, true) },
                    modifier = Modifier.weight(1f),
                )
                else -> LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    feed.error?.let { message ->
                        item {
                            PyErrorNotice(
                                text = message,
                                action = PyNoticeAction(text = tr("重试"), onClick = { loadTab(tab, true) }),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                    itemsIndexed(feed.items) { _, item ->
                        TopStoryCard(
                            item = item,
                            isWatchLater = state.watchLater.any { it.id == item.id },
                            onOpen = { openItem(item) },
                            onWow = { toggleWow(item) },
                            onComments = { commentItemId = item.id },
                            onWatchLater = { toggleWatchLater(item) },
                            onDislike = { dislike(item) },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        )
                        PyRowDivider(Modifier.padding(horizontal = 16.dp))
                    }
                    item {
                        TopStoryFeedFooter(
                            loadingMore = feed.loadingMore,
                            hasMore = feed.hasMore,
                            refreshing = feed.loading,
                            onLoadMore = { loadTab(tab, false) },
                            onRefresh = { loadTab(tab, true) },
                        )
                    }
                }
            }
        }
        toast?.let { current ->
            PyNotice(
                content = current.text,
                modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
            )
        }
    }

    val commentItem = commentItemId?.let { TopStoryTransitions.findItem(state, it) }
    if (commentItem != null) {
        TopStoryCommentSheet(
            item = commentItem,
            call = call,
            onDismiss = { commentItemId = null },
            onCommentCountChanged = { delta ->
                state = TopStoryTransitions.updateCommentCount(state, commentItem.id, delta)
            },
        )
    }

    if (showWatchLater) {
        TopStoryWatchLaterSheet(
            watchLater = state.watchLater,
            onOpen = { item ->
                showWatchLater = false
                openItem(item)
            },
            onRemove = ::removeWatchLater,
            onDismiss = { showWatchLater = false },
        )
    }

    if (showProfile) {
        TopStoryProfileCenterSheet(
            state = state,
            account = account,
            onOpenItem = { item ->
                showProfile = false
                openItem(item)
            },
            onRemoveMyWow = ::removeMyWow,
            onRemoveWatchLater = ::removeWatchLater,
            onLoadBlockList = ::loadBlockList,
            onSetBlock = ::setBlock,
            onDismiss = { showProfile = false },
        )
    }
}

@Composable
private fun TopStoryTabRow(selected: TopStoryFeedTab, onSelect: (TopStoryFeedTab) -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        TopStoryFeedTab.entries.forEach { tab ->
            val active = tab == selected
            Column(
                modifier = Modifier.weight(1f).clickable { onSelect(tab) }.padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = TopStoryText.tabTitle(tab),
                    style = type.footnote.copy(
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (active) colors.primaryText else colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .height(2.dp)
                        .fillMaxWidth(0.5f)
                        .background(
                            color = if (active) colors.accent else Color.Transparent,
                            shape = RoundedCornerShape(1.dp),
                        ),
                )
            }
        }
    }
}

@Composable
private fun TopStoryFeedMessageState(
    title: String,
    description: String?,
    actionText: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        PyEmptyState(icon = PyIcons.momentsAperture, title = title, description = description)
        Spacer(Modifier.height(12.dp))
        PyPrimaryButton(text = actionText, onClick = onAction)
    }
}

@Composable
private fun TopStoryFeedFooter(
    loadingMore: Boolean,
    hasMore: Boolean,
    refreshing: Boolean,
    onLoadMore: () -> Unit,
    onRefresh: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (hasMore) {
            PySecondaryButton(
                text = if (loadingMore) tr("加载中…") else tr("加载更多"),
                onClick = onLoadMore,
                modifier = Modifier.fillMaxWidth(),
                enabled = !loadingMore,
            )
        } else if (refreshing) {
            PySpinner(label = tr("正在加载看一看…"))
        } else {
            Text(
                text = tr("刷新内容"),
                style = type.footnote,
                color = colors.accent,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onRefresh)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}
