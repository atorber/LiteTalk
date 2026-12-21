package dev.agentwechat.litetalk.search

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/*
 * 「搜一搜」的状态与请求编排（UI 状态层，依赖 Compose 运行时但不含任何平台 API）。
 * 纯逻辑（请求构造 / 回执解析 / 去重 / 过滤）都在 GlobalSearchModel.kt，
 * 这里只负责按 iOS GlobalWebSearchPanel 的时序把状态串起来：
 *   - 输入变化：清空已提交态并重新防抖取建议；
 *   - 提交：首页请求（offset=0）同时写入历史；朋友圈翻页时带上一页的 sessionBufferBase64；
 *   - 引导：query 空、category=guide，suggestions 即热搜。
 * [call] 由宿主注入（唯一 Rust 数据入口），本类不持有会话。
 */

@Stable
internal class GlobalSearchController {
    var query by mutableStateOf("")
    var vertical by mutableStateOf(SearchVertical.ALL)
    var scoped by mutableStateOf<SearchVertical?>(null)
    var results by mutableStateOf(emptyList<GlobalSearchResult>())
    var suggestions by mutableStateOf(emptyList<String>())
    var relatedQueries by mutableStateOf(emptyList<String>())
    var hotWords by mutableStateOf(emptyList<String>())
    var history by mutableStateOf(emptyList<String>())
    var showRecent by mutableStateOf(true)
    var nextOffset by mutableStateOf(0)
    var hasMore by mutableStateOf(false)
    var momentsCursor by mutableStateOf<String?>(null)
    var momentScope by mutableStateOf(MomentTimeScope.ALL)
    var searching by mutableStateOf(false)
    var loadingMore by mutableStateOf(false)
    var loadingGuide by mutableStateOf(false)
    var hasSubmitted by mutableStateOf(false)
    var failureCode by mutableStateOf<String?>(null)
    var failureDetail by mutableStateOf<String?>(null)
    var emptyOutcome by mutableStateOf(false)

    /** 去首尾空白后的关键词；空串表示回到引导页。 */
    val trimmedQuery: String get() = query.trim()

    /** 当前失败文案对应的错误码（供展示层翻译）。 */
    val failed: Boolean get() = failureCode != null

    /** 输入变化：空串回到引导页；非空则退出已提交态，等待防抖建议。 */
    fun onQueryChange(value: String) {
        query = value
        if (value.trim().isEmpty()) {
            hasSubmitted = false
            results = emptyList()
            suggestions = emptyList()
            relatedQueries = emptyList()
            clearFailure()
        } else if (hasSubmitted) {
            hasSubmitted = false
        }
    }

    /** 频道切换：点宫格与点顶部频道都会同步 scoped；已提交时重新从首页搜索。 */
    fun selectVertical(target: SearchVertical) {
        vertical = target
        scoped = if (target == SearchVertical.ALL) null else target
    }

    /** 提交一个词（搜索建议 / 热搜 / 历史 / 相关搜索都走这里）。 */
    fun submitTerm(term: String) {
        query = term.trim()
    }

    /** 输入建议：scope 为当前 scoped ?? vertical；已提交时直接放弃。 */
    suspend fun suggest(call: suspend (JSONObject) -> JSONObject) {
        val trimmed = trimmedQuery
        if (trimmed.isEmpty() || hasSubmitted) return
        val reply = request(call, suggestCall(trimmed, scoped ?: vertical).toRequest())
        if (hasSubmitted) return
        if (reply is GlobalSearchReply.Success) {
            suggestions = reply.page.suggestions
            if (results.isEmpty() && reply.page.items.isNotEmpty()) {
                results = reply.page.items
            }
        }
    }

    /** 热搜引导：query 空、category=guide；只在拿到非空 suggestions 时覆盖旧热搜。 */
    suspend fun loadGuide(call: suspend (JSONObject) -> JSONObject) {
        loadingGuide = true
        try {
            val reply = request(call, guideCall().toRequest())
            if (reply is GlobalSearchReply.Success && reply.page.suggestions.isNotEmpty()) {
                hotWords = reply.page.suggestions
            }
        } finally {
            loadingGuide = false
        }
    }

    /**
    * 正式搜索。[offset] 为 0 时是首页（写入历史、清空朋友圈游标），否则是加载更多。
    * [nowSeconds] 只用于朋友圈时间范围裁剪；[persistHistory] 在首页写入历史后回调宿主落盘。
     */
    suspend fun search(
        call: suspend (JSONObject) -> JSONObject,
        offset: Int,
        nowSeconds: Long,
        persistHistory: (List<String>) -> Unit = {},
    ) {
        val trimmed = trimmedQuery
        if (trimmed.isEmpty()) return
        hasSubmitted = true
        if (offset == 0) {
            searching = true
            momentsCursor = null
            history = rememberSearchTerm(history, trimmed)
            persistHistory(history)
        } else {
            loadingMore = true
        }
        clearFailure()
        val reply = request(call, searchCall(trimmed, vertical, offset, momentsCursor).toRequest(), offset)
        searching = false
        loadingMore = false
        when (reply) {
            is GlobalSearchReply.Success -> {
                val page = reply.page
                val incoming = if (vertical == SearchVertical.MOMENTS) {
                    filterMomentResults(page.items, momentScope.cutoffSeconds(nowSeconds))
                } else {
                    page.items
                }
                results = if (offset == 0) incoming else mergeSearchResults(results, incoming)
                suggestions = page.suggestions
                relatedQueries = page.relatedQueries
                nextOffset = page.nextOffset
                hasMore = page.hasMore
                if (vertical == SearchVertical.MOMENTS) {
                    momentsCursor = page.sessionBufferBase64
                }
                if (results.isEmpty() && suggestions.isEmpty() && relatedQueries.isEmpty()) {
                    emptyOutcome = true
                }
            }
            is GlobalSearchReply.Failure -> {
                // 加载更多失败不打断已有结果（对齐 iOS：只有首页失败才显示错误）。
                if (offset == 0) {
                    failureCode = reply.code
                    failureDetail = reply.detail
                }
            }
        }
    }

    /** 删除一条历史并回调宿主落盘。 */
    fun removeHistory(term: String, persistHistory: (List<String>) -> Unit) {
        history = forgetSearchTerm(history, term)
        persistHistory(history)
    }

    /** 清空历史并回调宿主落盘。 */
    fun clearHistory(persistHistory: (List<String>) -> Unit) {
        history = emptyList()
        persistHistory(history)
    }

    private fun clearFailure() {
        failureCode = null
        failureDetail = null
        emptyOutcome = false
    }

    private suspend fun request(
        call: suspend (JSONObject) -> JSONObject,
        payload: JSONObject,
        fallbackOffset: Int = 0,
    ): GlobalSearchReply = try {
        parseGlobalSearchReply(call(payload), fallbackOffset)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (error: Throwable) {
        GlobalSearchReply.Failure("unreachable", error.message)
    }
}
