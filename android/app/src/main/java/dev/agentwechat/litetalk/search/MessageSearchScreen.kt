package dev.agentwechat.litetalk.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.storage.MessageStore
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private const val SEARCH_PAGE_SIZE = 50
private const val SEARCH_WINDOW_SIZE = 1000

private data class SearchCriteria(val query: String, val thread: String?)
private data class SearchRequest(val criteria: SearchCriteria, val page: Int, val retry: Int)
private data class SearchHit(val thread: String, val id: String, val body: String, val timestamp: Long) {
    val position: MessageStore.MessagePosition
        get() = MessageStore.MessagePosition(timestamp, id, thread)
}

/**
 * Account-scoped local search. The host navigates using the exact stored thread/message identity;
 * opening a hit must load that message's history window before scrolling/highlighting it.
 * No connection is required. The only store calls here are search and close.
 *
 * This page is always pushed on top of the message list, so [onBack] is normally non-null; it is
 * nullable only so a caller can host it without a back affordance. [initialQuery] pre-fills the
 * keyword box and focuses it on entry.
 */
@Composable
internal fun MessageSearchScreen(
    account: String,
    onBack: (() -> Unit)? = null,
    onOpenMessage: (thread: String, id: String) -> Unit,
    modifier: Modifier = Modifier,
    initialQuery: String = "",
) {
    // Replacing the account discards every cached body, input and pagination boundary immediately.
    key(account) { AccountMessageSearch(account, onBack, onOpenMessage, initialQuery, modifier) }
}

@Composable
private fun AccountMessageSearch(
    account: String,
    onBack: (() -> Unit)?,
    onOpenMessage: (String, String) -> Unit,
    initialQuery: String,
    modifier: Modifier,
) {
    val context = LocalContext.current.applicationContext
    var query by remember { mutableStateOf(initialQuery) }
    var thread by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(0) }
    var retry by remember { mutableStateOf(0) }
    var publishedCriteria by remember { mutableStateOf<SearchCriteria?>(null) }
    var hits by remember { mutableStateOf(emptyList<SearchHit>()) }
    var hasOlder by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val criteria = SearchCriteria(query, thread.trim().ifEmpty { null })
    val currentResults = publishedCriteria == criteria
    val visibleHits = if (currentResults) hits else emptyList()
    val listState = rememberLazyListState()
    val timeFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val queryFocus = remember { FocusRequester() }
    val colors = PyTheme.colors
    val type = PyTheme.type

    if (onBack != null) BackHandler(onBack = onBack)
    LaunchedEffect(Unit) { queryFocus.requestFocus() }
    LaunchedEffect(criteria) { listState.scrollToItem(0) }
    LaunchedEffect(account, context) {
        // This effect owns both the immutable-account helper and all its IO. collectLatest waits
        // for cancelled blocking reads to finish; close runs only after that work has joined.
        val store = MessageStore(context, account)
        var loadedCriteria: SearchCriteria? = null
        var boundary: MessageStore.MessagePosition? = null
        try {
            snapshotFlow { SearchRequest(SearchCriteria(query, thread.trim().ifEmpty { null }), page, retry) }
                .collectLatest { request ->
                    val changed = loadedCriteria != request.criteria
                    loading = true
                    failure = null
                    if (changed) {
                        hits = emptyList()
                        hasOlder = false
                        boundary = null
                        publishedCriteria = null
                    }
                    try {
                        if (request.criteria.query.isBlank()) {
                            loadedCriteria = request.criteria
                            publishedCriteria = request.criteria
                            hits = emptyList()
                            hasOlder = false
                            boundary = null
                            return@collectLatest
                        }
                        if (changed) delay(300)
                        val remaining = SEARCH_WINDOW_SIZE - hits.size
                        if (remaining <= 0) return@collectLatest
                        val before = boundary
                        val next = withContext(Dispatchers.IO) {
                            currentCoroutineContext().ensureActive()
                            val result = store.search(
                                query = request.criteria.query,
                                threadID = request.criteria.thread,
                                before = before,
                                limit = minOf(SEARCH_PAGE_SIZE, remaining),
                            )
                            val rows = result.rows.map { row ->
                                SearchHit(row.getString("threadID"), row.getString("id"),
                                    row.optString("body"), row.getLong("timestamp"))
                            }
                            currentCoroutineContext().ensureActive()
                            rows to result.hasOlder
                        }
                        currentCoroutineContext().ensureActive()
                        if (request.criteria != SearchCriteria(query, thread.trim().ifEmpty { null })) {
                            return@collectLatest
                        }
                        hits = hits + next.first
                        boundary = next.first.lastOrNull()?.position ?: boundary
                        hasOlder = next.second
                        loadedCriteria = request.criteria
                        publishedCriteria = request.criteria
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Database exceptions may embed SQL, paths or body text; keep them out of UI.
                        failure = "无法读取本机消息，请重试。"
                    } finally {
                        loading = false
                    }
                }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { store.close() }
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "搜索消息", onBack = onBack)
        FocusableSearchField(
            value = query,
            onValueChange = { query = it; page = 0 },
            placeholder = "搜索消息正文",
            modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            focusRequester = queryFocus,
        )
        PySearchField(
            value = thread,
            onValueChange = { thread = it; page = 0 },
            placeholder = "限定会话 ID（留空搜索全部会话）",
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "scope") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("仅搜索当前账号本机已保存的消息正文，不含已撤回内容。", style = type.footnote, color = colors.secondaryText)
                    Text("支持中英文子串；英文 ASCII 不区分大小写；%、_、\\ 按普通字符匹配。", style = type.footnote, color = colors.secondaryText)
                    Text("按时间从新到旧，每页 $SEARCH_PAGE_SIZE 条；当前搜索窗口最多 $SEARCH_WINDOW_SIZE 条。", style = type.footnote, color = colors.secondaryText)
                    if (criteria.thread != null) Text("范围：${criteria.thread}", style = type.footnote, color = colors.secondaryText)
                    if (currentResults && query.isNotBlank()) Text("已加载 ${visibleHits.size} 条匹配", style = type.subheadline, color = colors.primaryText)
                }
            }
            items(visibleHits, key = { "${it.thread.length}:${it.thread}${it.id}" }) { hit ->
                SearchHitCard(
                    hit = hit,
                    time = timeFormat.format(Date(hit.timestamp * 1000L)),
                    scoped = criteria.thread == hit.thread,
                    onOpen = { onOpenMessage(hit.thread, hit.id) },
                    onScope = { if (criteria.thread != hit.thread) { thread = hit.thread; page = 0 } },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                )
            }
            item(key = "status") {
                if (loading || (!currentResults && failure == null && query.isNotBlank())) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                } else if (failure != null) {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(failure!!, style = type.footnote, color = colors.destructive)
                        PySecondaryButton(text = "重试", onClick = { retry++ }, modifier = Modifier.fillMaxWidth())
                    }
                } else if (query.isBlank()) {
                    PyEmptyState(icon = PyIcons.search, title = "输入正文关键词开始搜索。")
                } else if (visibleHits.isEmpty()) {
                    PyEmptyState(icon = PyIcons.search, title = "没有匹配的本机消息，可修改关键词或会话范围。")
                } else if (hasOlder && visibleHits.size < SEARCH_WINDOW_SIZE) {
                    PySecondaryButton(
                        text = "加载更早的匹配",
                        onClick = { page++ },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    )
                } else if (hasOlder) {
                    Text(
                        "已达到 $SEARCH_WINDOW_SIZE 条窗口上限，仍有更早的匹配。请细化关键词或限定会话后继续搜索。",
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                } else {
                    Text(
                        "当前范围的本机匹配已全部加载。",
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
            }
        }
    }
}

/** 一条命中：点正文定位到消息，点底部一行把搜索范围限定到该会话。 */
@Composable
private fun SearchHitCard(
    hit: SearchHit,
    time: String,
    scoped: Boolean,
    onOpen: () -> Unit,
    onScope: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyGroupedCard(modifier) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(hit.thread, style = type.subheadline, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(hit.body, style = type.body, color = colors.primaryText, maxLines = 4, overflow = TextOverflow.Ellipsis)
            Text(time, style = type.caption, color = colors.tertiaryText)
        }
        PyRowDivider()
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onScope)
                .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "仅搜索此会话",
                style = type.body,
                color = if (scoped) colors.tertiaryText else colors.accent,
                modifier = Modifier.weight(1f),
            )
            if (!scoped) Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
        }
    }
}
