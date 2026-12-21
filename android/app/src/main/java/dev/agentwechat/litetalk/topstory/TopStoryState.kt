package dev.agentwechat.litetalk.topstory

import dev.agentwechat.litetalk.i18n.tr

/**
 * 「看一看」的纯状态机（不依赖 android.*，可被 JVM 单测直接驱动）。
 *
 * 每个频道独立维护 items/offset/buffer/hasMore/loading/error（对应 iOS 的
 * itemsByTab / offsetByTab / lastBufferByTab / hasMoreByTab / loadingByTab / errorByTab）。
 */
internal data class TopStoryFeedState(
    val items: List<TopStoryItem> = emptyList(),
    val nextOffset: Int = 0,
    val lastBufferBase64: String? = null,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val error: String? = null,
    val loaded: Boolean = false,
)

internal data class TopStoryBlockListState(
    val usernames: List<String> = emptyList(),
    val version: Long = 0L,
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
)

internal data class TopStoryUiState(
    val selectedTab: TopStoryFeedTab = TopStoryFeedTab.Friends,
    val feeds: Map<TopStoryFeedTab, TopStoryFeedState> = TopStoryTransitions.initialFeeds(),
    val watchLater: List<TopStoryItem> = emptyList(),
    val myWow: List<TopStoryItem> = emptyList(),
    val hide: TopStoryBlockListState = TopStoryBlockListState(),
    val blocked: TopStoryBlockListState = TopStoryBlockListState(),
)

internal object TopStoryTransitions {
    /** iOS myWowItems 上限：新条目插到头部，超过 100 条截断。 */
    const val MY_WOW_LIMIT = 100

    fun initialFeeds(): Map<TopStoryFeedTab, TopStoryFeedState> =
        TopStoryFeedTab.entries.associateWith { TopStoryFeedState() }

    fun feed(state: TopStoryUiState, tab: TopStoryFeedTab): TopStoryFeedState =
        state.feeds[tab] ?: TopStoryFeedState()

    private fun withFeed(state: TopStoryUiState, tab: TopStoryFeedTab, feed: TopStoryFeedState): TopStoryUiState =
        state.copy(feeds = state.feeds + (tab to feed))

    fun selectTab(state: TopStoryUiState, tab: TopStoryFeedTab): TopStoryUiState =
        if (state.selectedTab == tab) state else state.copy(selectedTab = tab)

    /** 开始刷新（reset）或加载更多；已经在加载 / 没有更多时原样返回。 */
    fun beginLoad(state: TopStoryUiState, tab: TopStoryFeedTab, reset: Boolean): TopStoryUiState {
        val current = feed(state, tab)
        if (current.loading) return state
        return if (reset) {
            withFeed(state, tab, current.copy(loading = true, loadingMore = false, error = null))
        } else {
            if (current.loadingMore || !current.hasMore) return state
            withFeed(state, tab, current.copy(loadingMore = true, error = null))
        }
    }

    /** 按 id 合并新一页，保留既有顺序。 */
    fun mergeItems(existing: List<TopStoryItem>, incoming: List<TopStoryItem>): List<TopStoryItem> {
        val seen = existing.mapTo(HashSet()) { it.id }
        val out = ArrayList<TopStoryItem>(existing.size + incoming.size)
        out.addAll(existing)
        for (item in incoming) {
            if (seen.add(item.id)) out.add(item)
        }
        return out
    }

    /** 列表回执：reset 时替换，否则拼接去重；buffer 非空则更新，reset 且为空则清掉。 */
    fun finishLoad(
        state: TopStoryUiState,
        tab: TopStoryFeedTab,
        reset: Boolean,
        reply: TopStoryReply,
    ): TopStoryUiState {
        val current = feed(state, tab)
        val items = if (reset) reply.items else mergeItems(current.items, reply.items)
        val buffer = reply.lastBufferBase64?.takeIf { it.isNotBlank() }
            ?: if (reset) null else current.lastBufferBase64
        return withFeed(
            state,
            tab,
            current.copy(
                items = items,
                nextOffset = reply.nextOffset,
                lastBufferBase64 = buffer,
                hasMore = reply.hasMore,
                loading = false,
                loadingMore = false,
                error = null,
                loaded = true,
            ),
        )
    }

    fun failLoad(state: TopStoryUiState, tab: TopStoryFeedTab, message: String): TopStoryUiState {
        val current = feed(state, tab)
        return withFeed(
            state,
            tab,
            current.copy(loading = false, loadingMore = false, error = message, loaded = true),
        )
    }

    /** 在全部频道（及收藏列表）里找一条，用于乐观更新。 */
    fun findItem(state: TopStoryUiState, id: String): TopStoryItem? {
        for (tab in TopStoryFeedTab.entries) {
            feed(state, tab).items.firstOrNull { it.id == id }?.let { return it }
        }
        state.myWow.firstOrNull { it.id == id }?.let { return it }
        state.watchLater.firstOrNull { it.id == id }?.let { return it }
        return null
    }

    private fun mapItem(
        state: TopStoryUiState,
        id: String,
        transform: (TopStoryItem) -> TopStoryItem,
    ): TopStoryUiState {
        val feeds = state.feeds.mapValues { (_, feed) ->
            feed.copy(items = feed.items.map { if (it.id == id) transform(it) else it })
        }
        return state.copy(
            feeds = feeds,
            myWow = state.myWow.map { if (it.id == id) transform(it) else it },
            watchLater = state.watchLater.map { if (it.id == id) transform(it) else it },
        )
    }

    /** iOS 的 mutateItem：只改已加载的条目，找不到时原样返回。 */
    fun updateItem(state: TopStoryUiState, id: String, transform: (TopStoryItem) -> TopStoryItem): TopStoryUiState {
        if (findItem(state, id) == null) return state
        return mapItem(state, id, transform)
    }

    /** 在看成功：isWow 取反、wowCount ±1；点亮时插入 myWow 头部并截到 100，取消时移除。 */
    fun toggleWow(state: TopStoryUiState, id: String): TopStoryUiState {
        val source = findItem(state, id) ?: return state
        val nextWow = !source.isWow
        val updated = source.copy(
            isWow = nextWow,
            wowCount = (source.wowCount + if (nextWow) 1 else -1).coerceAtLeast(0),
        )
        val withItem = mapItem(state, id) { updated }
        val wow = if (nextWow) {
            (listOf(updated) + state.myWow.filter { it.id != id }).take(MY_WOW_LIMIT)
        } else {
            state.myWow.filter { it.id != id }
        }
        return withItem.copy(myWow = wow)
    }

    fun addWatchLater(state: TopStoryUiState, item: TopStoryItem): TopStoryUiState =
        state.copy(watchLater = listOf(item) + state.watchLater.filter { it.id != item.id })

    fun removeWatchLater(state: TopStoryUiState, id: String): TopStoryUiState =
        state.copy(watchLater = state.watchLater.filter { it.id != id })

    fun removeMyWow(state: TopStoryUiState, id: String): TopStoryUiState =
        state.copy(myWow = state.myWow.filter { it.id != id })

    /** 不感兴趣：立刻从所有频道列表移除（iOS 行为；本地收藏列表不动）。 */
    fun removeFromFeeds(state: TopStoryUiState, id: String): TopStoryUiState =
        state.copy(
            feeds = state.feeds.mapValues { (_, feed) ->
                feed.copy(items = feed.items.filter { it.id != id })
            },
        )

    fun updateCommentCount(state: TopStoryUiState, id: String, delta: Int): TopStoryUiState =
        updateItem(state, id) { it.copy(commentCount = (it.commentCount + delta).coerceAtLeast(0)) }
}

internal object TopStoryBlockTransitions {
    fun bucket(state: TopStoryUiState, kind: TopStoryBlockKind): TopStoryBlockListState =
        if (kind == TopStoryBlockKind.Hide) state.hide else state.blocked

    private fun withBucket(
        state: TopStoryUiState,
        kind: TopStoryBlockKind,
        bucket: TopStoryBlockListState,
    ): TopStoryUiState =
        if (kind == TopStoryBlockKind.Hide) state.copy(hide = bucket) else state.copy(blocked = bucket)

    fun beginLoad(state: TopStoryUiState, kind: TopStoryBlockKind): TopStoryUiState {
        val bucket = bucket(state, kind)
        if (bucket.loading) return state
        return withBucket(state, kind, bucket.copy(loading = true, error = null))
    }

    fun applyList(
        state: TopStoryUiState,
        kind: TopStoryBlockKind,
        usernames: List<String>,
        version: Long,
    ): TopStoryUiState {
        val bucket = bucket(state, kind)
        return withBucket(
            state,
            kind,
            bucket.copy(
                usernames = usernames.filter { it.isNotBlank() }.distinct(),
                version = version,
                loading = false,
                loaded = true,
                error = null,
            ),
        )
    }

    fun fail(state: TopStoryUiState, kind: TopStoryBlockKind, message: String): TopStoryUiState {
        val bucket = bucket(state, kind)
        return withBucket(state, kind, bucket.copy(loading = false, error = message, loaded = true))
    }

    /** set_colike_block 成功后本地增删名单（addAction / removeAction 之外的调用方传 add 布尔）。 */
    fun applySet(
        state: TopStoryUiState,
        kind: TopStoryBlockKind,
        add: Boolean,
        username: String,
    ): TopStoryUiState {
        val bucket = bucket(state, kind)
        val names = if (add) {
            (bucket.usernames + username).filter { it.isNotBlank() }.distinct()
        } else {
            bucket.usernames.filter { it != username }
        }
        return withBucket(state, kind, bucket.copy(usernames = names))
    }
}

internal object TopStoryCommentLogic {
    private const val FRIEND_QUOTE_PREFIX = "friend_quote_"

    fun friendQuoteId(itemId: String): String = FRIEND_QUOTE_PREFIX + itemId

    /**
     * 打开评论面板时的初始列表：item.comments 前面补一条朋友引用的伪评论
     * （昵称取 friendNames[0]，没有就显示「朋友」）。
     */
    fun seed(item: TopStoryItem): List<TopStoryComment> {
        val out = item.comments.toMutableList()
        val quote = item.friendComment?.trim().orEmpty()
        if (quote.isNotEmpty() && out.none { it.content == quote }) {
            out.add(
                0,
                TopStoryComment(
                    commentId = friendQuoteId(item.id),
                    nickname = item.friendNames.firstOrNull { it.isNotBlank() } ?: tr("朋友"),
                    avatarUrl = item.friendAvatars.firstOrNull { it.isNotBlank() },
                    content = quote,
                ),
            )
        }
        return out
    }

    /** comment_list 回执合并：commentId 与 content 同时相同才视为已有。 */
    fun merge(existing: List<TopStoryComment>, fetched: List<TopStoryComment>): List<TopStoryComment> {
        val out = existing.toMutableList()
        for (comment in fetched) {
            if (out.none { it.commentId == comment.commentId && it.content == comment.content }) out.add(comment)
        }
        return out
    }

    fun toggleLike(comments: List<TopStoryComment>, id: String): List<TopStoryComment> =
        comments.map { comment ->
            if (comment.id != id) {
                comment
            } else {
                val liked = !comment.isLiked
                comment.copy(
                    isLiked = liked,
                    likeCount = (comment.likeCount + if (liked) 1 else -1).coerceAtLeast(0),
                )
            }
        }

    fun remove(comments: List<TopStoryComment>, id: String): List<TopStoryComment> =
        comments.filter { it.id != id }

    /** 发表成功后的本地评论（iOS 用 nickname「我」、isMine=true）。 */
    fun localComment(commentId: String, content: String, replyTo: String?, nowSeconds: Long): TopStoryComment =
        TopStoryComment(
            commentId = commentId,
            nickname = tr("我"),
            content = content,
            replyTo = replyTo,
            likeCount = 0,
            isLiked = false,
            isMine = true,
            createTime = nowSeconds,
        )

    /** 发表成功回执的 message 作为评论 id；空的时候用 local_<秒> 兜底（iOS 行为）。 */
    fun newCommentId(message: String?, nowSeconds: Long): String =
        message?.trim()?.takeIf { it.isNotEmpty() } ?: "local_$nowSeconds"
}
