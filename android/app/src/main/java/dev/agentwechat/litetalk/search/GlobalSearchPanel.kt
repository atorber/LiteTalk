package dev.agentwechat.litetalk.search

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/*
 * 搜一搜入口（对应 iOS GlobalWebSearchPanel）。
 * 数据入口只有一个 [call]：suspend (JSONObject) -> JSONObject，
 * 请求/回执解析全部在 GlobalSearchModel.kt（纯逻辑，宿主单测覆盖），
 * 状态在 GlobalSearchController.kt，落地页/建议页在 GlobalSearchLanding.kt，行样式在 GlobalSearchRows.kt。
 */

/**
 * 搜一搜面板。
 *
 * @param account 当前账号（宿主注入请求，历史记录按账号隔离）。
 * @param call 唯一的 Rust 数据入口，接收 mobile_feature 请求、返回回执。
 * @param onBack 返回。
 * @param onOpenArticle 文章/网页结果点击：参数为 (url, title?)。
 * @param onOpenLink 其它可打开结果点击：参数为 url。
 * @param initialQuery 初始关键词；非空时自动提交一次搜索。
 */
@Composable
internal fun GlobalSearchPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onOpenArticle: (String, String?) -> Unit,
    onOpenLink: (String) -> Unit,
    initialQuery: String = "",
    modifier: Modifier = Modifier,
) {
    key(account) {
        GlobalSearchPanelContent(
            account = account,
            call = call,
            onBack = onBack,
            onOpenArticle = onOpenArticle,
            onOpenLink = onOpenLink,
            initialQuery = initialQuery,
            modifier = modifier,
        )
    }
}

@Composable
private fun GlobalSearchPanelContent(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onOpenArticle: (String, String?) -> Unit,
    onOpenLink: (String) -> Unit,
    initialQuery: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val controller = remember { GlobalSearchController().apply { query = initialQuery } }
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val latestOpenArticle by rememberUpdatedState(onOpenArticle)
    val latestOpenLink by rememberUpdatedState(onOpenLink)
    var suggestJob by remember { mutableStateOf<Job?>(null) }

    fun runSearch(offset: Int) {
        scope.launch {
            controller.search(
                call = latestCall,
                offset = offset,
                nowSeconds = System.currentTimeMillis() / 1000L,
                persistHistory = { terms -> saveSearchHistory(context, account, terms) },
            )
        }
    }

    // 首次进入：读历史 + 拉热搜引导。
    LaunchedEffect(account) {
        controller.history = loadSearchHistory(context, account)
        controller.showRecent = loadShowRecent(context, account)
        controller.loadGuide(latestCall)
    }
    // 带初始关键词进入：自动提交一次。
    LaunchedEffect(account, initialQuery) {
        if (initialQuery.trim().isNotEmpty()) {
            suggestJob?.cancel()
            controller.submitTerm(initialQuery)
            controller.search(
                call = latestCall,
                offset = 0,
                nowSeconds = System.currentTimeMillis() / 1000L,
                persistHistory = { terms -> saveSearchHistory(context, account, terms) },
            )
        }
    }

    val onQueryChange: (String) -> Unit = { value ->
        controller.onQueryChange(value)
        suggestJob?.cancel()
        if (value.trim().isNotEmpty()) {
            suggestJob = scope.launch {
                delay(GLOBAL_SEARCH_SUGGEST_DELAY_MS)
                controller.suggest(latestCall)
            }
        }
    }
    val onSubmit: (String) -> Unit = { term ->
        suggestJob?.cancel()
        controller.submitTerm(term)
        if (term.trim().isNotEmpty()) runSearch(0)
    }
    val onSelectVertical: (SearchVertical) -> Unit = { target ->
        controller.selectVertical(target)
        if (controller.hasSubmitted && controller.trimmedQuery.isNotEmpty()) runSearch(0)
    }
    val onOpenResult: (GlobalSearchResult) -> Unit = { item ->
        when (searchOpenKind(item)) {
            SearchOpenKind.ARTICLE -> latestOpenArticle(item.url, item.title.takeIf { it.isNotEmpty() })
            SearchOpenKind.LINK -> latestOpenLink(item.url)
            SearchOpenKind.READ_ONLY -> Unit
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PyTheme.colors.groupedBackground),
    ) {
        PyInlineTopBar(title = tr("搜一搜"), onBack = onBack)
        PySearchField(
            value = controller.query,
            onValueChange = onQueryChange,
            placeholder = controller.vertical.placeholder(),
            modifier = Modifier.padding(horizontal = 16.dp),
            onSubmit = { onSubmit(controller.trimmedQuery) },
        )
        SearchVerticalTabs(selected = controller.vertical, onSelect = onSelectVertical)
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when {
                controller.trimmedQuery.isEmpty() && !controller.hasSubmitted -> {
                    SearchLandingGuide(
                        scoped = controller.scoped,
                        history = controller.history,
                        showRecent = controller.showRecent,
                        hotWords = controller.hotWords,
                        loadingGuide = controller.loadingGuide,
                        onPickVertical = onSelectVertical,
                        onSubmitTerm = onSubmit,
                        onRefreshGuide = { scope.launch { controller.loadGuide(latestCall) } },
                        onRemoveHistory = { term ->
                            controller.removeHistory(term) { terms -> saveSearchHistory(context, account, terms) }
                        },
                        onClearHistory = {
                            controller.clearHistory { terms -> saveSearchHistory(context, account, terms) }
                        },
                        onHideRecent = {
                            controller.showRecent = false
                            saveShowRecent(context, account, false)
                        },
                    )
                }
                !controller.hasSubmitted -> {
                    SearchSuggestionList(
                        query = controller.trimmedQuery,
                        suggestions = controller.suggestions,
                        instantResults = controller.results,
                        onSubmitTerm = onSubmit,
                        onOpenResult = onOpenResult,
                    )
                }
                else -> {
                    SearchResultsList(
                        controller = controller,
                        onOpenResult = onOpenResult,
                        onSubmitTerm = onSubmit,
                        onRetry = { runSearch(0) },
                        onLoadMore = { if (!controller.loadingMore) runSearch(controller.nextOffset) },
                        onScopeChange = { timeScope ->
                            controller.momentScope = timeScope
                            if (controller.hasSubmitted && controller.trimmedQuery.isNotEmpty()) runSearch(0)
                        },
                    )
                }
            }
        }
    }
}

/** 顶部频道条：横向滚动，选中项自动滚到中间。 */
@Composable
private fun SearchVerticalTabs(
    selected: SearchVertical,
    onSelect: (SearchVertical) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabs = SearchVertical.tabs
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    val tabWidth = 88.dp
    val selectedIndex = tabs.indexOf(selected).coerceAtLeast(0)
    LaunchedEffect(selectedIndex) {
        val tabPx = with(density) { tabWidth.toPx() }
        val target = (selectedIndex * tabPx + tabPx / 2f - scrollState.viewportSize / 2f).toInt()
        scrollState.animateScrollTo(target.coerceAtLeast(0))
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .horizontalScroll(scrollState),
    ) {
        PySegmentedControl(
            options = tabs.map { it.title() },
            selectedIndex = selectedIndex,
            onSelect = { index -> tabs.getOrNull(index)?.let(onSelect) },
            modifier = Modifier.width(tabWidth * tabs.size),
        )
    }
}

/** 结果列表：朋友圈时间筛选 / 搜索中 / 失败 / 空态 / 结果 / 相关搜索 / 加载更多。 */
@Composable
private fun SearchResultsList(
    controller: GlobalSearchController,
    onOpenResult: (GlobalSearchResult) -> Unit,
    onSubmitTerm: (String) -> Unit,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onScopeChange: (MomentTimeScope) -> Unit,
    modifier: Modifier = Modifier,
) {
    val results = controller.results
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (controller.vertical == SearchVertical.MOMENTS) {
            item { MomentsFilterBar(selected = controller.momentScope, onSelect = onScopeChange) }
        }
        when {
            controller.searching -> item { SearchingRow() }
            controller.failed -> {
                item {
                    FailureBlock(
                        text = searchFailureText(controller.failureCode.orEmpty(), controller.failureDetail),
                        onRetry = onRetry,
                    )
                }
            }
            results.isEmpty() -> item { EmptyBlock(onRetry = onRetry) }
        }
        if (results.isNotEmpty()) {
            item { PySectionHeader(tr("搜索结果")) }
            item {
                PyGroupedCard {
                    results.forEachIndexed { index, item ->
                        if (index > 0) PyRowDivider()
                        SearchResultRowFor(
                            item = item,
                            keyword = controller.trimmedQuery,
                            onOpen = { onOpenResult(item) },
                        )
                    }
                }
            }
        }
        if (controller.relatedQueries.isNotEmpty()) {
            item { PySectionHeader(tr("相关搜索")) }
            item { RelatedQueryGrid(queries = controller.relatedQueries, onSubmitTerm = onSubmitTerm) }
        }
        if (controller.hasMore && !controller.searching) {
            item { LoadMoreRow(loading = controller.loadingMore, onClick = onLoadMore) }
        }
    }
}

/** 朋友圈频道顶部的时间范围筛选。 */
@Composable
private fun MomentsFilterBar(selected: MomentTimeScope, onSelect: (MomentTimeScope) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MomentTimeScope.bar.forEach { timeScope ->
            PyFilterPill(
                label = timeScope.title(),
                selected = timeScope == selected,
                onClick = { onSelect(timeScope) },
                role = Role.RadioButton,
            )
        }
    }
}

@Composable
private fun SearchingRow() {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = PyTheme.colors.accent,
        )
        Text(text = tr("正在搜索…"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
    }
}

@Composable
private fun FailureBlock(text: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = text,
            style = PyTheme.type.footnote,
            color = PyTheme.colors.secondaryText,
            textAlign = TextAlign.Center,
        )
        PySecondaryButton(text = tr("重试"), onClick = onRetry)
    }
}

@Composable
private fun EmptyBlock(onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PyEmptyState(
            icon = PyIcons.search,
            title = tr("未找到相关结果"),
            description = tr("可尝试更换关键词或切换顶部标签分类。"),
        )
        PySecondaryButton(text = tr("重试"), onClick = onRetry)
    }
}

/** 相关搜索两列宫格。 */
@Composable
private fun RelatedQueryGrid(queries: List<String>, onSubmitTerm: (String) -> Unit) {
    val colors = PyTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        queries.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { term ->
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(PyDim.smallCorner))
                            .clickable { onSubmitTerm(term) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SearchGlyph(PyIcons.search, colors.tertiaryText)
                        Text(
                            text = term,
                            style = PyTheme.type.footnote,
                            color = colors.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (row.size == 1) {
                    Box(modifier = Modifier.weight(1f)) {}
                }
            }
        }
    }
}

@Composable
private fun LoadMoreRow(loading: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = PyTheme.colors.accent,
            )
        } else {
            Text(
                text = tr("加载更多"),
                style = PyTheme.type.footnote,
                color = PyTheme.colors.accent,
                modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

// ---- 历史记录落盘（SharedPreferences，按账号隔离；纯逻辑 rememberSearchTerm 已在单测覆盖） ----

private const val SEARCH_PREFS_NAME = "litetalk_global_search"

private fun searchPrefs(context: Context) =
    context.getSharedPreferences(SEARCH_PREFS_NAME, Context.MODE_PRIVATE)

private fun historyKey(account: String): String = "history:$account"

private fun showRecentKey(account: String): String = "show_recent:$account"

private fun loadSearchHistory(context: Context, account: String): List<String> {
    val raw = searchPrefs(context).getString(historyKey(account), null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                (array.opt(index) as? String)?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
    }.getOrDefault(emptyList())
}

private fun saveSearchHistory(context: Context, account: String, terms: List<String>) {
    val array = JSONArray()
    terms.forEach { array.put(it) }
    searchPrefs(context).edit().putString(historyKey(account), array.toString()).apply()
}

private fun loadShowRecent(context: Context, account: String): Boolean =
    searchPrefs(context).getBoolean(showRecentKey(account), true)

private fun saveShowRecent(context: Context, account: String, show: Boolean) {
    searchPrefs(context).edit().putBoolean(showRecentKey(account), show).apply()
}
