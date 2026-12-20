package dev.agentwechat.litetalk.favorites

/**
 * 云收藏列表的分页触发判定与刷新合并，纯 Kotlin、不依赖 Compose，便于在 androidTest 里直接断言。
 *
 * 语义对齐网页端 client-ui 的 `infinite-scroll-state.ts` 与 `pull-to-refresh-state.ts`：
 * 哨兵可见 + 还有下一页 + 没有在途请求 + 没有等待人工重试的错误 + 这个游标没有被自动请求过。
 */

/** 距离列表末尾还剩多少项时就开始预取（client-ui 用 320px 的 rootMargin，这里按项数近似）。 */
internal const val AUTO_LOAD_PREFETCH_ITEMS = 3

/**
 * 自动加载的判定输入。全部是「此刻」的快照，由调用方（状态类或 Compose 侧）填好再交给 [shouldTriggerAutoLoad]。
 *
 * @param cursor 下一页游标的身份；空串表示没有可用游标（例如还没有读到任何页面）。
 * @param lastAutoCursor 上一次**自动**请求发出时的游标，用来保证同一个游标不会被自动请求两次。
 */
internal data class AutoLoadGate(
    val hasMore: Boolean,
    val cursor: String,
    val loading: Boolean,
    val error: String?,
    val nearEnd: Boolean,
    val inFlight: Boolean,
    val lastAutoCursor: String?,
)

/** 三重保护：无 error、无 in-flight、`lastAutoCursor != cursor`；另外要求还有下一页且已滚到接近末尾。 */
internal fun shouldTriggerAutoLoad(gate: AutoLoadGate): Boolean {
    if (!gate.hasMore || gate.cursor.isEmpty()) return false
    if (gate.loading || gate.inFlight) return false
    if (!gate.error.isNullOrEmpty()) return false
    if (!gate.nearEnd) return false
    if (gate.lastAutoCursor == gate.cursor) return false
    return true
}

/** 列表尾部是否进入预取范围：最后可见项的下标已经进入最后 [prefetchItems] 项。 */
internal fun isNearListEnd(
    lastVisibleIndex: Int,
    totalItems: Int,
    prefetchItems: Int = AUTO_LOAD_PREFETCH_ITEMS,
): Boolean = totalItems > 0 && lastVisibleIndex >= totalItems - 1 - prefetchItems

/**
 * 把新读到的一页并入已有收藏：同编号只保留 sequence 更新的那一条；
 * sequence 相同则用新读到的记录覆盖（除非旧记录是墓碑而新记录不是）。
 * 这与 [CloudFavoritesInventory.accept] 的合并规则完全一致，续页与刷新共用。
 */
internal fun mergeFavoriteRows(
    existing: Map<Long, CloudFavorite>,
    incoming: List<CloudFavorite>,
): Map<Long, CloudFavorite> {
    val merged = existing.toMutableMap()
    incoming.forEach { row ->
        val old = merged[row.id]
        if (old == null || row.sequence > old.sequence ||
            (row.sequence == old.sequence && (!old.deleted || row.deleted))) {
            merged[row.id] = row
        }
    }
    return merged
}

/**
 * 刷新得到的第一页是否应该**整体替换**已加载的旧页。
 *
 * - 服务端表示没有下一页（`incomingMore == false`）：整份列表都在这一页里，过期的尾部必须丢掉；
 * - 刷新页与已加载的旧页没有任何重叠，且刷新页非空：说明一次来了超过一页的新内容，旧页已被挤出窗口；
 * - 其它情况（刷新页非空且与旧页有重叠）：只替换头部，保留旧页与旧游标，已加载的尾部继续可滚动到达；
 * - 刷新页为空时一律保留旧行（不因为一次空页就清空列表）。
 */
internal fun refreshedWindowReplaces(
    existingIds: Set<Long>,
    incomingIds: List<Long>,
    incomingMore: Boolean,
): Boolean {
    if (existingIds.isEmpty()) return true // 还没有任何旧行：直接以刷新页为准
    if (incomingIds.isEmpty()) return false // 空刷新页不清空已读内容
    if (!incomingMore) return true
    return incomingIds.none { it in existingIds }
}
