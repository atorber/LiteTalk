package dev.agentwechat.litetalk.emojistore

import dev.agentwechat.litetalk.i18n.tr

/** 表情商店列表页状态（对应 iOS EmojiStoreAndRecommendPanel 的商店状态）。 */
internal data class EmojiStoreListState(
    val packs: List<EmojiStorePack> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val cursor: String? = null,
    val error: String? = null,
) {
    val canLoadMore: Boolean
        get() = hasMore && !cursor.isNullOrEmpty() && !loading && !loadingMore

    /** iOS loadStore(reset) 开头：reset 清掉游标并进入加载；加载更多需要有效游标。 */
    fun beginStoreLoad(reset: Boolean): EmojiStoreListState = when {
        reset -> copy(cursor = null, hasMore = false, loading = true)
        canLoadMore -> copy(loadingMore = true)
        else -> this
    }

    /** iOS 成功分支：reset 替换，否则按 productId 去重追加；hasMore 必须有游标才算数。 */
    fun applyStoreReply(reset: Boolean, reply: EmojiStoreReply): EmojiStoreListState {
        val next = if (reset) reply.packs else appendDistinctPacks(packs, reply.packs)
        val nextCursor = reply.nextCursorBase64
        return copy(
            packs = next,
            cursor = nextCursor,
            hasMore = reply.hasMore && !nextCursor.isNullOrEmpty(),
            loading = false,
            loadingMore = false,
            error = null,
        )
    }

    fun failStoreLoad(message: String?): EmojiStoreListState =
        copy(loading = false, loadingMore = false, error = message)
}

/** 联想搜表情的状态（对应 iOS 搜索状态机）。 */
internal data class EmojiRecommendState(
    val items: List<EmojiStoreItem> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val cursor: String? = null,
    val sessionId: String? = null,
    val error: String? = null,
) {
    val canLoadMore: Boolean
        get() = hasMore && !cursor.isNullOrEmpty() && !loading && !loadingMore

    /** reset 重新搜：游标 / 会话 / hasMore / 错误清空并置 loading，旧结果保留到新回执到达。 */
    fun beginSearch(reset: Boolean): EmojiRecommendState = when {
        reset -> copy(
            cursor = null,
            sessionId = null,
            hasMore = false,
            loading = true,
            loadingMore = false,
            error = null,
        )
        canLoadMore -> copy(loadingMore = true)
        else -> this
    }

    /** iOS 成功分支：reset 替换，否则按 item.id 去重追加；sessionId 回执缺省时沿用旧值。 */
    fun applyRecommendReply(reset: Boolean, reply: EmojiStoreReply): EmojiRecommendState {
        val nextItems = if (reset) reply.items else appendDistinctItems(items, reply.items)
        val nextCursor = reply.nextCursorBase64
        return copy(
            items = nextItems,
            cursor = nextCursor,
            sessionId = reply.sessionId ?: sessionId,
            hasMore = reply.hasMore && !nextCursor.isNullOrEmpty(),
            loading = false,
            loadingMore = false,
            error = if (reset && reply.items.isEmpty()) tr("没有找到相关表情，换个关键词试试。") else null,
        )
    }

    fun failRecommendSearch(reset: Boolean, message: String?): EmojiRecommendState = copy(
        items = if (reset) emptyList() else items,
        loading = false,
        loadingMore = false,
        error = message,
    )
}

/** 专辑详情页的安装下载状态。 */
internal data class EmojiStoreInstallState(
    val installing: Boolean = false,
    val downloadedCount: Int = 0,
    val totalCount: Int = 0,
    val notice: String? = null,
    val error: String? = null,
)

/** 表情专辑详情（对应 iOS EmojiPackDetailSheet）。 */
internal data class EmojiStoreDetailState(
    val loading: Boolean = true,
    val detail: EmojiStorePack? = null,
    val items: List<EmojiStoreItem> = emptyList(),
    val install: EmojiStoreInstallState = EmojiStoreInstallState(),
    val installed: Boolean = false,
) {
    val canInstall: Boolean
        get() = !loading && !install.installing && items.isNotEmpty()

    /** iOS: detail?.packDesc ?? pack.packDesc */
    fun description(pack: EmojiStorePack): String = detail?.packDesc ?: pack.packDesc

    fun applyDetailReply(reply: EmojiStoreReply): EmojiStoreDetailState =
        copy(loading = false, detail = reply.detailPack, items = reply.items)

    /** 详情失败不展示错误文案（iOS 同款），只结束 loading。 */
    fun failDetail(): EmojiStoreDetailState = copy(loading = false)

    fun beginInstall(): EmojiStoreDetailState =
        if (canInstall) copy(install = EmojiStoreInstallState(installing = true, totalCount = items.size))
        else this

    fun applyInstallProgress(downloaded: Int, total: Int): EmojiStoreDetailState =
        copy(install = install.copy(downloadedCount = downloaded, totalCount = total))

    fun finishInstall(result: EmojiStoreInstallResult): EmojiStoreDetailState = copy(
        install = install.copy(
            installing = false,
            downloadedCount = result.downloadedCount,
            totalCount = if (result.totalCount > 0) result.totalCount else install.totalCount,
            notice = result.notice,
            error = result.error,
        ),
        installed = if (result.saved) true else installed,
    )

    fun withInstalled(value: Boolean): EmojiStoreDetailState = copy(installed = value)

    fun afterRemove(): EmojiStoreDetailState = copy(
        installed = false,
        install = install.copy(notice = tr("已从本地表情库移除")),
    )
}

internal fun appendDistinctPacks(
    existing: List<EmojiStorePack>,
    incoming: List<EmojiStorePack>,
): List<EmojiStorePack> {
    if (incoming.isEmpty()) return existing
    val seen = existing.mapTo(HashSet()) { it.productId }
    val result = ArrayList(existing)
    for (pack in incoming) if (seen.add(pack.productId)) result.add(pack)
    return result
}

internal fun appendDistinctItems(
    existing: List<EmojiStoreItem>,
    incoming: List<EmojiStoreItem>,
): List<EmojiStoreItem> {
    if (incoming.isEmpty()) return existing
    val seen = existing.mapTo(HashSet()) { it.id }
    val result = ArrayList(existing)
    for (item in incoming) if (seen.add(item.id)) result.add(item)
    return result
}