package dev.agentwechat.litetalk.official

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 通讯录名称补全上限：gh_ 账号最多补这么多个（每 2 个一批）。 */
private const val NAME_ACCOUNT_LIMIT = 60

/**
 * 公众号中心（hub）的状态与请求编排。
 *
 * 数据入口只有宿主注入的 [call]，不碰 InboxController / RustSession；所有回执先过
 * [OfficialResponses.envelope]，再按功能交给对应解析器。失败一律落成一句可展示的文案，
 * 由 UI 层决定放哪里。
 */
internal class OfficialAccountsState(private val call: suspend (JSONObject) -> JSONObject) {
    /** 当前页签（顺序与 [OfficialHubMode] 一致）。 */
    var mode by mutableStateOf(OfficialHubMode.SUBSCRIPTION)

    /** 搜索框内容：非空时同时用于本地过滤账号与更新流。 */
    var query by mutableStateOf("")
        private set

    /** 用户是否已提交过搜索（决定空态显示「未找到相关账号」还是提示输入）。 */
    var submitted by mutableStateOf(false)
        private set

    var directoryBusy by mutableStateOf(false)
        private set

    var directoryError by mutableStateOf<String?>(null)
        private set

    /** 通讯录里读到的 gh_ 账号（服务号 + 订阅号，未过滤 query）。 */
    var accounts by mutableStateOf<List<OfficialAccount>>(emptyList())
        private set

    var feedEntries by mutableStateOf<List<OfficialFeedArticle>>(emptyList())
        private set

    var feedBusy by mutableStateOf(false)
        private set

    var feedError by mutableStateOf<String?>(null)
        private set

    var feedLoaded by mutableStateOf(false)
        private set

    var searchItems by mutableStateOf<List<OfficialSearchItem>>(emptyList())
        private set

    var searching by mutableStateOf(false)
        private set

    var loadingMore by mutableStateOf(false)
        private set

    var searchHasMore by mutableStateOf(false)
        private set

    var searchError by mutableStateOf<String?>(null)
        private set

    /** 本次会话内成功关注过的账号（用于搜索行的「已关注」）。 */
    var followed by mutableStateOf<Set<String>>(emptySet())
        private set

    var followPending by mutableStateOf<Set<String>>(emptySet())
        private set

    var followNotice by mutableStateOf<String?>(null)
        private set

    var followError by mutableStateOf<String?>(null)
        private set

    private var searchNextOffset = 0

    /** 服务号 / 订阅号分组（服务号独占）。 */
    val lists: OfficialAccountLists get() = OfficialAccounts.partition(accounts)

    /** 每个账号最新的一篇（更新流输入已按时间倒序）。 */
    val latestByAccount: Map<String, OfficialFeedArticle> get() = OfficialFeed.latestByAccount(feedEntries)

    /** 当前页签要显示的账号（按 query 本地过滤）。 */
    fun accountsFor(tab: OfficialHubMode): List<OfficialAccount> = when (tab) {
        OfficialHubMode.SERVICE -> OfficialAccounts.filter(lists.service, query)
        OfficialHubMode.SUBSCRIPTION -> OfficialAccounts.filter(lists.subscription, query)
        else -> emptyList()
    }

    /** 当前页签要显示的更新流条目（按 query 本地过滤）。 */
    val filteredFeed: List<OfficialFeedArticle> get() = OfficialFeed.filter(feedEntries, query)

    /** 搜索行 / 资料页用的关注判定：本地关注过或通讯录里已有该账号。 */
    fun isFollowed(username: String): Boolean =
        username in followed || accounts.any { it.id == username }

    fun isFollowBusy(username: String): Boolean = username in followPending

    /** 搜索框输入：改词只重置「已提交」标记，不自动发请求。 */
    fun onQueryChange(text: String) {
        query = text.take(MAX_QUERY_LENGTH)
        if (submitted) submitted = false
    }

    fun selectMode(next: OfficialHubMode) {
        mode = next
    }

    fun dismissFollowNotice() {
        followNotice = null
        followError = null
    }

    /** 搜索的下一页游标（首次为 0，成功后由回执更新）。 */
    val nextSearchOffset: Int get() = searchNextOffset

    /** 是否还有下一页搜索结果。 */
    val canLoadMoreSearch: Boolean get() = searchHasMore && !searching && !loadingMore

    /**
     * 读通讯录 → 找 gh_ 候选 → 补名称 → 分组成服务号 / 订阅号。
     *
     * 分页游标来自回执的 directory.contacts / directory.rooms，出现重复游标立即停（防死循环）。
     */
    suspend fun refreshDirectory() {
        if (directoryBusy) return
        directoryBusy = true
        directoryError = null
        try {
            val identities = LinkedHashSet<String>()
            val cursors = HashSet<String>()
            var contacts = 0
            var rooms = 0
            var more = true
            var pages = 0
            while (more && pages < OfficialRequests.MAX_DIRECTORY_PAGES && identities.size < OfficialRequests.MAX_DIRECTORY_IDENTITIES) {
                val outcome = OfficialResponses.directory(call(OfficialRequests.directory(contacts, rooms)))
                if (outcome is OfficialOutcome.Failure) {
                    directoryError = officialFailureText(outcome.failure)
                    return
                }
                val page = (outcome as OfficialOutcome.Success).value
                identities.addAll(page.identities)
                pages++
                contacts = page.contacts
                rooms = page.rooms
                more = page.more && cursors.add("$contacts:$rooms")
            }
            val candidates = identities.filter { OfficialAccounts.isBusinessCandidate(it) }.take(NAME_ACCOUNT_LIMIT)
            val profiles = mutableListOf<OfficialContactProfile>()
            for (batch in OfficialRequests.nameBatches(candidates)) {
                val outcome = OfficialResponses.directoryNames(call(OfficialRequests.directoryNames(batch)))
                if (outcome is OfficialOutcome.Failure) {
                    directoryError = officialFailureText(outcome.failure)
                    break
                }
                profiles.addAll((outcome as OfficialOutcome.Success).value)
            }
            accounts = profiles.map { OfficialAccounts.accountOf(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            directoryError = tr("读取公众号列表失败，请稍后重试。")
        } finally {
            directoryBusy = false
        }
    }

    /**
     * 聚合订阅号最新文章（对齐 iOS loadSubscriptionFeed）。
     *
     * 逐个账号串行请求 biz_profile_v2（Rust 侧并发会返回 busy），结果按 createTime 倒序去重。
     */
    suspend fun loadFeed(force: Boolean = false) {
        if (feedBusy) return
        if (feedLoaded && !force) return
        feedBusy = true
        feedError = null
        try {
            val subscriptions = lists.subscription
            if (subscriptions.isEmpty()) {
                feedEntries = emptyList()
                feedLoaded = true
                feedError = tr("暂无已关注的订阅号。")
                return
            }
            var lastFailure: OfficialFailure? = null
            val collected = mutableListOf<OfficialFeedArticle>()
            for (account in OfficialFeed.feedAccounts(subscriptions)) {
                val outcome = profileOf(call(OfficialRequests.profile(account.id, pageSize = OfficialFeed.PAGE_SIZE)))
                when (outcome) {
                    is OfficialOutcome.Failure -> lastFailure = outcome.failure
                    is OfficialOutcome.Success -> collected.addAll(OfficialFeed.entriesOf(account, outcome.value))
                }
            }
            feedEntries = OfficialFeed.merge(emptyList(), collected)
            feedLoaded = true
            if (feedEntries.isEmpty()) {
                feedError = lastFailure?.let { officialFailureText(it) } ?: tr("暂未获取到订阅号近期推送文章。")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            feedError = tr("聚合订阅号更新失败，请稍后重试。")
        } finally {
            feedBusy = false
        }
    }

    /**
     * 搜索公众号 / 服务号（biz_search）。
     *
     * 首页替换结果，翻页按回执 id 去重追加；失败且是首页时清空结果（对齐 iOS）。
     */
    suspend fun search(offset: Int = 0) {
        val needle = query.trim()
        if (needle.isEmpty()) return
        if (searching || loadingMore) return
        submitted = true
        searchError = null
        if (offset == 0) searching = true else loadingMore = true
        try {
            val outcome = webSearchOf(call(OfficialRequests.search(needle, offset)))
            when (outcome) {
                is OfficialOutcome.Failure -> {
                    if (offset == 0) searchItems = emptyList()
                    searchError = officialFailureText(outcome.failure)
                }
                is OfficialOutcome.Success -> {
                    val page = if (offset == 0) {
                        OfficialSearchPager.first(outcome.value)
                    } else {
                        OfficialSearchPager.append(searchItems, outcome.value, offset)
                    }
                    searchItems = page.items
                    searchHasMore = page.hasMore
                    searchNextOffset = page.nextOffset
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (offset == 0) searchItems = emptyList()
            searchError = tr("搜索失败，请稍后重试。")
        } finally {
            searching = false
            loadingMore = false
        }
    }

    /** 搜索下一页。 */
    suspend fun loadMoreSearchResults() {
        if (!canLoadMoreSearch) return
        search(searchNextOffset)
    }

    /**
     * 关注 / 取消关注（biz_follow），成功后补一次 directory_names 让列表反映最新状态。
     */
    suspend fun follow(username: String, follow: Boolean) {
        if (username.isBlank() || username in followPending) return
        followPending = followPending + username
        followNotice = null
        followError = null
        try {
            when (val outcome = followOf(call(OfficialRequests.follow(username, follow)))) {
                is OfficialOutcome.Failure -> followError = officialFailureText(outcome.failure)
                is OfficialOutcome.Success -> {
                    val now = outcome.value.isSubscribed ?: follow
                    followed = if (now) followed + username else followed - username
                    followNotice = if (now) tr("已关注") else tr("已取消关注")
                    refreshAccount(username)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            followError = tr("关注操作失败，请稍后重试。")
        } finally {
            followPending = followPending - username
        }
    }

    /** 单账号补名称：关注后把该账号并进列表（一次请求，避免整目录重读）。 */
    private suspend fun refreshAccount(username: String) {
        val outcome = OfficialResponses.directoryNames(call(OfficialRequests.directoryNames(listOf(username))))
        if (outcome is OfficialOutcome.Success) {
            val known = outcome.value.map { OfficialAccounts.accountOf(it) }
            val ids = known.mapTo(HashSet()) { it.id }
            accounts = accounts.filter { it.id !in ids } + known
        }
    }

    private fun profileOf(reply: JSONObject): OfficialOutcome<OfficialProfile> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.profile(envelope.value)
        }

    private fun webSearchOf(reply: JSONObject): OfficialOutcome<OfficialWebSearch> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.webSearch(envelope.value)
        }

    private fun followOf(reply: JSONObject): OfficialOutcome<OfficialFollowResult> =
        when (val envelope = OfficialResponses.envelope(reply)) {
            is OfficialOutcome.Failure -> envelope
            is OfficialOutcome.Success -> OfficialResponses.follow(envelope.value)
        }

    companion object {
        /** 搜索框输入的字符上限（防止异常粘贴）。 */
        const val MAX_QUERY_LENGTH = 512
    }
}
