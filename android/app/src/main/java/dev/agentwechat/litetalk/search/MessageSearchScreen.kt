package dev.agentwechat.litetalk.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.privatechat.PreferencesPrivatePrefs
import dev.agentwechat.litetalk.privatechat.PrivateVault
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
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
import dev.agentwechat.litetalk.i18n.tr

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
    conversations: List<Pair<String, String>> = emptyList(),
    onOpenThread: ((String) -> Unit)? = null,
) {
    // Replacing the account discards every cached body, input and pagination boundary immediately.
    key(account) {
        AccountMessageSearch(account, onBack, onOpenMessage, initialQuery, conversations, onOpenThread, modifier)
    }
}

@Composable
private fun AccountMessageSearch(
    account: String,
    onBack: (() -> Unit)?,
    onOpenMessage: (String, String) -> Unit,
    initialQuery: String,
    conversations: List<Pair<String, String>>,
    onOpenThread: ((String) -> Unit)?,
    modifier: Modifier,
) {
    val titleById = remember(conversations) { conversations.toMap() }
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
        val privatePrefs = PreferencesPrivatePrefs(context)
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
                            // 私密模式会话的消息不进公共搜索；翻页边界仍取原始最后一行。
                            val rows = result.rows
                                .filter { row -> !PrivateVault.isEnabled(privatePrefs, account, row.getString("threadID")) }
                                .map { row ->
                                    SearchHit(row.getString("threadID"), row.getString("id"),
                                        row.optString("body"), row.getLong("timestamp"))
                                }
                            currentCoroutineContext().ensureActive()
                            val last = result.rows.lastOrNull()
                            val nextBoundary = last?.let { MessageStore.MessagePosition(it.getLong("timestamp"), it.getString("id"), it.getString("threadID")) }
                            Triple(rows, result.hasOlder, nextBoundary)
                        }
                        currentCoroutineContext().ensureActive()
                        if (request.criteria != SearchCriteria(query, thread.trim().ifEmpty { null })) {
                            return@collectLatest
                        }
                        hits = hits + next.first
                        boundary = next.third ?: boundary
                        hasOlder = next.second
                        loadedCriteria = request.criteria
                        publishedCriteria = request.criteria
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Database exceptions may embed SQL, paths or body text; keep them out of UI.
                        failure = tr("无法读取本机消息，请重试。")
                    } finally {
                        loading = false
                    }
                }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { store.close() }
        }
    }

    val matchingConversations = remember(conversations, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) emptyList()
        else conversations.filter { (id, name) ->
            name.lowercase().contains(needle) || id.lowercase().contains(needle)
        }.take(10)
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("搜索"), onBack = onBack)
        FocusableSearchField(
            value = query,
            onValueChange = { query = it; page = 0 },
            placeholder = tr("搜索联系人、群聊或消息正文"),
            modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            focusRequester = queryFocus,
        )
        if (criteria.thread != null) {
            Row(
                modifier = Modifier
                    .padding(horizontal = PyDim.pagePadding, vertical = 8.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(colors.accent.copy(alpha = 0.14f))
                    .clickable { thread = ""; page = 0 }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = tr("仅搜索：{0}", titleById[criteria.thread] ?: criteria.thread),
                    style = type.footnote,
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    imageVector = PyIcons.close,
                    contentDescription = tr("清除会话筛选"),
                    tint = colors.accent,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (matchingConversations.isNotEmpty() && criteria.thread == null && onOpenThread != null) {
                item(key = "conversations") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
                        PySectionHeader(tr("会话"))
                        PyGroupedCard {
                            matchingConversations.forEachIndexed { index, (id, name) ->
                                if (index > 0) PyRowDivider(Modifier.padding(start = PyDim.pagePadding + 36.dp + PyDim.rowSpacing))
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onOpenThread(id) }
                                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical + 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
                                ) {
                                    PyAvatar(id = id, label = name, size = 36.dp)
                                    Text(
                                        text = name,
                                        style = type.body,
                                        color = colors.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item(key = "scope") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        tr("本机已保存消息 · 不区分英文大小写 · 最多 {0} 条", SEARCH_WINDOW_SIZE),
                        style = type.caption,
                        color = colors.tertiaryText,
                    )
                    if (currentResults && query.isNotBlank()) {
                        PySectionHeader(tr("聊天记录（已加载 {0} 条）", visibleHits.size))
                    }
                }
            }
            items(visibleHits, key = { "${it.thread.length}:${it.thread}${it.id}" }) { hit ->
                SearchHitCard(
                    hit = hit,
                    query = criteria.query,
                    displayTitle = titleById[hit.thread] ?: hit.thread,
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
                        PySecondaryButton(text = tr("重试"), onClick = { retry++ }, modifier = Modifier.fillMaxWidth())
                    }
                } else if (query.isBlank()) {
                    PyEmptyState(icon = PyIcons.search, title = tr("输入正文关键词开始搜索。"))
                } else if (visibleHits.isEmpty()) {
                    PyEmptyState(icon = PyIcons.search, title = tr("没有匹配的本机消息，可修改关键词或会话范围。"))
                } else if (hasOlder && visibleHits.size < SEARCH_WINDOW_SIZE) {
                    PySecondaryButton(
                        text = tr("加载更早的匹配"),
                        onClick = { page++ },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                    )
                } else if (hasOlder) {
                    Text(
                        tr("已达到 {0} 条窗口上限，仍有更早的匹配。请细化关键词或限定会话后继续搜索。", SEARCH_WINDOW_SIZE),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                } else {
                    Text(
                        tr("当前范围的本机匹配已全部加载。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
            }
        }
    }
}

/** 一条命中：高密度 IM 搜索行，关键词高亮并保留紧凑的「仅看此会话」胶囊。 */
@Composable
private fun SearchHitCard(
    hit: SearchHit,
    query: String,
    displayTitle: String,
    time: String,
    scoped: Boolean,
    onOpen: () -> Unit,
    onScope: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val highlightedBody = remember(hit.body, query, colors.accent) {
        highlightQuery(hit.body, query, colors.accent)
    }
    PyGroupedCard(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
        ) {
            PyAvatar(id = hit.thread, label = displayTitle, size = 40.dp)
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = displayTitle,
                        style = type.subheadline.copy(fontWeight = FontWeight.Medium),
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!scoped) {
                        Text(
                            text = tr("仅看此会话"),
                            style = type.caption2,
                            color = colors.accent,
                            maxLines = 1,
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(colors.accent.copy(alpha = 0.12f))
                                .clickable(onClick = onScope)
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = time,
                        style = type.caption2.copy(fontFeatureSettings = "tnum"),
                        color = colors.tertiaryText,
                        maxLines = 1,
                    )
                }
                Text(
                    text = highlightedBody,
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 大小写不敏感关键词高亮：匹配靠后时自动截取上下文窗口避免看不到命中词。 */
private fun highlightQuery(text: String, query: String, accentColor: Color): AnnotatedString {
    val cleanText = text.replace('\n', ' ')
    val needle = query.trim()
    if (needle.isEmpty()) return AnnotatedString(cleanText)
    val firstIndex = cleanText.indexOf(needle, ignoreCase = true)
    if (firstIndex < 0) return AnnotatedString(cleanText)
    val snippet = if (firstIndex > 36) {
        "…" + cleanText.substring(firstIndex - 20)
    } else {
        cleanText
    }
    return buildAnnotatedString {
        var cursor = 0
        while (cursor < snippet.length) {
            val match = snippet.indexOf(needle, startIndex = cursor, ignoreCase = true)
            if (match < 0) {
                append(snippet.substring(cursor))
                break
            }
            if (match > cursor) append(snippet.substring(cursor, match))
            val end = (match + needle.length).coerceAtMost(snippet.length)
            append(
                AnnotatedString(
                    text = snippet.substring(match, end),
                    spanStyle = SpanStyle(color = accentColor, fontWeight = FontWeight.SemiBold),
                ),
            )
            cursor = end
        }
    }
}
