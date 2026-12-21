package dev.agentwechat.litetalk.miniprogram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.util.UUID

/*
 * 小程序目录的纯逻辑状态机与请求编排（不 import android.* / androidx.*）。
 *
 * 可测试性：状态机只依赖 kotlinx.coroutines（已在单测 classpath）与 org.json，
 * 不碰 Compose / Context；宿主把状态放进 mutableStateOf 即可驱动界面。
 */

/** 「我的 / 最近使用」加载状态。 */
internal enum class MiniProgramLoadPhase { INITIAL, LOADING, READY, FAILED }

/** 「我的 / 最近使用」状态机。 */
internal class MiniProgramUsageState {
    var phase: MiniProgramLoadPhase = MiniProgramLoadPhase.INITIAL
        private set

    var starred: List<MiniProgramUsageItem> = emptyList()
        private set

    var recent: List<MiniProgramUsageItem> = emptyList()
        private set

    /** 最近一次失败的错误码。 */
    var failure: MiniProgramFailure? = null
        private set

    /** 等待 attr_batch 回填的条目。 */
    var pendingMetadata: List<MiniProgramUsageItem> = emptyList()
        private set

    /** 星标 + 最近，按 id 去重。 */
    val all: List<MiniProgramUsageItem> get() = (starred + recent).distinctBy { it.id }

    val isEmpty: Boolean get() = starred.isEmpty() && recent.isEmpty()

    /** 开始一次加载：保留旧数据（避免闪烁），只翻 LOADING。 */
    fun beginLoad() {
        phase = MiniProgramLoadPhase.LOADING
        failure = null
    }

    /** 应用回执：成功进 READY，失败进 FAILED。 */
    fun apply(outcome: MiniProgramUsageListOutcome) {
        when (outcome) {
            is MiniProgramUsageListOutcome.Loaded -> {
                starred = outcome.starred
                recent = outcome.recent
                pendingMetadata = all.filter { it.needsMetadata }
                phase = MiniProgramLoadPhase.READY
                failure = null
            }
            is MiniProgramUsageListOutcome.Rejected -> {
                phase = MiniProgramLoadPhase.FAILED
                failure = outcome.failure
            }
        }
    }

    /**
     * 回填 attr_batch 结果：按 (appId, username) 匹配，缺的字段补上，不覆盖已有值。
     *
     * @return 实际补上的条目数。
     */
    fun applyMetadata(items: List<MiniProgramMetadata>): Int {
        val byAppId = HashMap<String, MiniProgramMetadata>()
        val byUsername = HashMap<String, MiniProgramMetadata>()
        for (item in items) {
            if (item.appId.isNotEmpty()) byAppId[item.appId] = item
            if (item.username.isNotEmpty()) byUsername[item.username] = item
        }
        var filled = 0
        fun patch(item: MiniProgramUsageItem): MiniProgramUsageItem {
            val meta = byAppId[item.appId] ?: byUsername[item.username]
            if (meta == null) return item
            val patched = item.copy(
                appId = item.appId.ifEmpty { meta.appId },
                nickname = item.nickname.ifEmpty { meta.nickname },
                iconUrl = item.iconUrl.ifEmpty { meta.iconUrl },
            )
            if (patched != item) filled++
            return patched
        }
        starred = starred.map(::patch)
        recent = recent.map(::patch)
        pendingMetadata = all.filter { it.needsMetadata }
        return filled
    }
}

/** 搜索状态。 */
internal enum class MiniProgramSearchPhase { IDLE, SEARCHING, READY, LOADING_MORE, FAILED }

/** 搜索状态机（分页 + 防过期回执）。 */
internal class MiniProgramSearchState {
    var phase: MiniProgramSearchPhase = MiniProgramSearchPhase.IDLE
        private set

    var query: String = ""
        private set

    var items: List<MiniProgramSearchItem> = emptyList()
        private set

    /** 回执给的 search_id，翻页时原样带回。 */
    var searchId: String = ""
        private set

    /** 回执给的 next_offset。 */
    var nextOffset: Int = 0
        private set

    var hasMore: Boolean = false
        private set

    var failure: MiniProgramFailure? = null
        private set

    /** 每次新搜索换新 sessionId（iOS 行为），用于 Rust 侧去重/追踪。 */
    var sessionId: String = ""
        private set

    /** 请求序号：只接受最新一次请求的回执。 */
    private var requestSeq: Int = 0

    /** 当前请求是否是翻页。 */
    private var loadMore: Boolean = false

    /** 开始一次新搜索：清空结果、换 sessionId、重置分页。 */
    fun beginSearch(newQuery: String, newSessionId: String = UUID.randomUUID().toString()) {
        query = newQuery.trim()
        sessionId = newSessionId
        items = emptyList()
        searchId = ""
        nextOffset = 0
        hasMore = false
        failure = null
        loadMore = false
        requestSeq += 1
        phase = MiniProgramSearchPhase.SEARCHING
    }

    /** 继续翻页；没有更多或正在请求时返回 false。 */
    fun beginLoadMore(): Boolean {
        if (!hasMore || phase != MiniProgramSearchPhase.READY || query.isEmpty()) return false
        loadMore = true
        requestSeq += 1
        phase = MiniProgramSearchPhase.LOADING_MORE
        return true
    }

    /**
     * 应用搜索回执。
     *
     * 只接受与当前请求序号一致的回执；首页覆盖，翻页按 id 去重追加。
     * 过期回执返回 false 且不改变状态。
     */
    fun apply(outcome: MiniProgramSearchOutcome, requestSeq: Int = this.requestSeq): Boolean {
        if (requestSeq != this.requestSeq) return false
        when (outcome) {
            is MiniProgramSearchOutcome.Page -> {
                items = if (loadMore) (items + outcome.items).distinctBy { it.id } else outcome.items
                searchId = outcome.searchId
                nextOffset = outcome.nextOffset
                hasMore = outcome.hasMore
                phase = MiniProgramSearchPhase.READY
                failure = null
            }
            is MiniProgramSearchOutcome.Rejected -> {
                phase = if (loadMore) MiniProgramSearchPhase.READY else MiniProgramSearchPhase.FAILED
                failure = outcome.failure
            }
        }
        return true
    }

    /** 清空搜索（输入清空时）。 */
    fun clear() {
        query = ""
        items = emptyList()
        searchId = ""
        nextOffset = 0
        hasMore = false
        failure = null
        loadMore = false
        requestSeq += 1
        phase = MiniProgramSearchPhase.IDLE
    }

    /** 构造下一次请求；没有更多 / 正在请求时返回 null。 */
    fun requestOrNull(): JSONObject? {
        if (query.isEmpty()) return null
        if (loadMore && !hasMore) return null
        return MiniProgramRequests.search(
            query = query,
            offset = if (loadMore) nextOffset else 0,
            searchId = if (loadMore) searchId else "",
            sessionId = sessionId,
        )
    }

    /** 当前请求的序号，宿主发起请求前记下，回执回来时用 [apply] 核对。 */
    fun currentRequestSeq(): Int = requestSeq
}

/**
 * 搜索历史（去重插前，最多 10 条，与 iOS `recordSearchHistory` 一致）。
 *
 * 不直接依赖 Context；宿主把 [terms] 存进 SharedPreferences。
 */
internal class MiniProgramSearchHistory(private val maxEntries: Int = 10) {
    var terms: List<String> = emptyList()
        private set

    fun load(saved: List<String>) {
        terms = saved.filter { it.isNotBlank() }.distinct().take(maxEntries)
    }

    fun record(raw: String) {
        val term = raw.trim()
        if (term.isEmpty()) return
        terms = (listOf(term) + terms.filter { it != term }).take(maxEntries)
    }

    fun clear() {
        terms = emptyList()
    }
}

/** 搜索建议：历史优先，其次是本地过滤的目录 / 内置条目。 */
internal object MiniProgramSuggestions {
    /** 本地过滤：AppID / 原始 ID / 昵称包含关键词（不区分大小写）。 */
    fun filterLocal(
        query: String,
        usage: List<MiniProgramUsageItem>,
        builtIns: List<Pair<String, String>>,
        limit: Int = 6,
    ): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val lower = trimmed.lowercase()
        val seen = LinkedHashSet<String>()
        for (item in usage) {
            if (seen.size >= limit) break
            val match = listOf(item.appId, item.username, item.nickname).any { it.lowercase().contains(lower) }
            if (match) seen.add(item.displayName.ifEmpty { item.username })
        }
        for ((appId, title) in builtIns) {
            if (seen.size >= limit) break
            if (appId.lowercase().contains(lower) || title.lowercase().contains(lower)) seen.add(title)
        }
        return seen.toList()
    }
}

/**
 * 启动编排（suspend，不依赖 Compose）。
 *
 * 与 iOS `MiniProgramDirectoryPanel` 一致：发起 launch 后以 200ms 轮询 launch_progress，
 * 直到 launch 返回或超时；launch 回执返回后状态机进入 READY / FAILED。
 */
internal object MiniProgramLaunchFlow {
    /** 轮询间隔（iOS 用 200ms）。 */
    const val POLL_INTERVAL_MS = 200L

    /** 整次启动（含下载）最多等 60s，避免界面永远转圈。 */
    const val LAUNCH_TIMEOUT_MS = 60_000L

    /**
     * 执行一次启动。
     *
     * @param call 宿主注入的 Rust 数据入口（已带 generation / account）。
     * @param onProgress 每次进度回执回调（主线程由宿主保证）。
     * @return launch 回执解析结果与使用的 launchId。
     */
    suspend fun run(
        call: suspend (JSONObject) -> JSONObject,
        context: MiniProgramLaunchContext,
        onProgress: (MiniProgramLaunchProgress) -> Unit,
        launchId: String = MiniProgramRequests.newLaunchId(),
        timeoutMs: Long = LAUNCH_TIMEOUT_MS,
    ): Pair<MiniProgramLaunchOutcome, String> {
        val request = MiniProgramRequests.launch(context, launchId)
        val outcome = coroutineScope {
            val poller = launch {
                try {
                    while (isActive) {
                        val reply = call(MiniProgramRequests.launchProgress(launchId))
                        when (val parsed = MiniProgramReplies.parseLaunchProgress(reply)) {
                            is MiniProgramProgressOutcome.Updated -> onProgress(parsed.progress)
                            MiniProgramProgressOutcome.Absent -> Unit
                            is MiniProgramProgressOutcome.Rejected -> Unit
                        }
                        delay(POLL_INTERVAL_MS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // 轮询失败不打断启动；下一轮再试。
                    delay(POLL_INTERVAL_MS)
                }
            }
            try {
                val reply = withTimeout(timeoutMs) { call(request) }
                MiniProgramReplies.parseLaunch(reply)
            } catch (e: TimeoutCancellationException) {
                // 必须排在 CancellationException 之前：超时也是 CancellationException 的子类。
                MiniProgramLaunchOutcome.Failed(MiniProgramLaunchFailureKind.ERROR_KIND, "timeout")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MiniProgramLaunchOutcome.Failed(MiniProgramLaunchFailureKind.ERROR_KIND, e.message ?: "launch_failed")
            } finally {
                poller.cancel()
            }
        }
        return outcome to launchId
    }

    /**
     * 执行一次搜索（首页或翻页）。
     *
     * @param state 当前搜索状态机；调用前应已 [MiniProgramSearchState.beginSearch] /
     * [MiniProgramSearchState.beginLoadMore]。
     * @return 实际应用的回执数（0 = 过期回执被忽略或请求构造失败）。
     */
    suspend fun search(
        call: suspend (JSONObject) -> JSONObject,
        state: MiniProgramSearchState,
    ): Int {
        val request = state.requestOrNull() ?: return 0
        val seq = state.currentRequestSeq()
        val reply = try {
            call(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.apply(MiniProgramSearchOutcome.Rejected(MiniProgramFailure(code = "network")), seq)
            return 0
        }
        val outcome = MiniProgramReplies.parseSearch(
            reply,
            requestOffset = request.mpInt("offset"),
            requestSearchId = request.mpText("search_id"),
        )
        return if (state.apply(outcome, seq)) 1 else 0
    }
}

/**
 * usage_list 编排（suspend）。
 *
 * @return 回执解析结果；网络异常归一成 Rejected("network")。
 */
internal suspend fun fetchMiniProgramUsage(
    call: suspend (JSONObject) -> JSONObject,
    account: String,
    cacheDir: String? = null,
): MiniProgramUsageListOutcome {
    val request = MiniProgramRequests.usageList(cacheDir = cacheDir)
    val reply = try {
        call(request)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return MiniProgramUsageListOutcome.Rejected(MiniProgramFailure(code = "network"))
    }
    return MiniProgramReplies.parseUsageList(reply, account)
}

/**
 * 本地「已使用」过滤：AppID / 原始 ID / 昵称任一包含关键词即命中（不区分大小写）。
 *
 * @param query 搜索框原文；空白时原样返回。
 */
internal fun filterMiniProgramUsage(
    query: String,
    items: List<MiniProgramUsageItem>,
): List<MiniProgramUsageItem> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return items
    val lower = trimmed.lowercase()
    return items.filter { item ->
        listOf(item.appId, item.username, item.nickname)
            .any { it.lowercase().contains(lower) }
    }
}

/**
 * 内置条目过滤：标题 / 副标题 / AppID / 原始 ID / 网页版地址任一命中即可（不区分大小写）。
 *
 * @param labelOf 取 (标题, 副标题)；中文文案由 UI 层用 tr 字面量提供，纯逻辑层不引 i18n。
 */
internal fun filterMiniProgramBuiltIns(
    query: String,
    apps: List<MiniProgramBuiltInApp>,
    labelOf: (MiniProgramBuiltInApp) -> Pair<String, String>,
): List<MiniProgramBuiltInApp> {
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return apps
    val lower = trimmed.lowercase()
    return apps.filter { app ->
        val (title, subtitle) = labelOf(app)
        listOf(title, subtitle, app.appId, app.username, app.fallbackWebUrl.orEmpty())
            .any { it.lowercase().contains(lower) }
    }
}
