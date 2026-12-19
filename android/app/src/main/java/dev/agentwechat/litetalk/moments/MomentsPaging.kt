package dev.agentwechat.litetalk.moments

/**
 * 朋友圈列表的分页触发判定与刷新合并，纯 Kotlin、不依赖 Compose，便于在 androidTest 里直接断言。
 *
 * 语义对齐网页端 client-ui 的 `infinite-scroll-state.ts` 与 `pull-to-refresh-state.ts`：
 * 哨兵可见 + 还有下一页 + 没有在途请求 + 没有等待人工重试的错误 + 这个游标没有被自动请求过。
 */

/** 距离列表末尾还剩多少项时就开始预取（client-ui 用 320px 的 rootMargin，这里按项数近似）。 */
internal const val AUTO_LOAD_PREFETCH_ITEMS = 3

/**
 * 自动加载的判定输入。全部是「此刻」的快照，由调用方（状态类或 Compose 侧）填好再交给 [shouldTriggerAutoLoad]。
 *
 * @param cursor 下一页游标的身份；空串表示没有可用游标（例如还没有读到任何内容）。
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
 * 刷新合并的结果。
 *
 * @param next 下一次续页应当使用的游标；[keptTail] 为 true 时是**旧的**游标，否则是新页带来的游标。
 * @param keptTail 是否保留了刷新窗口以下已加载的旧页。
 */
internal data class MergedPage<T>(val items: List<T>, val next: String?, val keptTail: Boolean)

/**
 * 把刷新得到的第一页并入已经加载了多页的列表：
 * - 用刷新页替换头部，直到最后一个与旧列表重叠的条目（顺带拿到新条目、编辑与头部删除）；
 * - 重叠点以下已加载的旧页原样保留，并且继续沿用旧的 `next` 游标；
 * - 刷新页与旧列表完全没有重叠（一次来了超过一页的新内容）时整体替换，中间条目仍可滚动到达；
 * - 服务端表示 `incomingNext == null`（全部内容都在第一页）时丢弃过期的尾部。
 */
internal fun <T, K> mergeRefreshedPage(
    existing: List<T>,
    incoming: List<T>,
    id: (T) -> K,
    existingNext: String?,
    incomingNext: String?,
): MergedPage<T> {
    if (existing.isEmpty() || incoming.isEmpty() || incomingNext == null) {
        return MergedPage(incoming, incomingNext, keptTail = false)
    }
    val incomingIds = incoming.map(id).toSet()
    var lastOverlap = -1
    existing.forEachIndexed { index, item -> if (incomingIds.contains(id(item))) lastOverlap = index }
    if (lastOverlap < 0) return MergedPage(incoming, incomingNext, keptTail = false)
    val tail = existing.drop(lastOverlap + 1).filterNot { incomingIds.contains(id(it)) }
    if (tail.isEmpty()) return MergedPage(incoming, incomingNext, keptTail = false)
    return MergedPage(incoming + tail, existingNext, keptTail = true)
}
