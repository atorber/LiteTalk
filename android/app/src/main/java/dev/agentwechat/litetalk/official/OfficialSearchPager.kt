package dev.agentwechat.litetalk.official

/** 搜索结果当前页。 */
data class OfficialSearchPage(
    val items: List<OfficialSearchItem>,
    val nextOffset: Int,
    val hasMore: Boolean,
)

/** 搜索结果的翻页合并规则（对齐 iOS hub 的 search(offset:)）。 */
object OfficialSearchPager {
    /** 回执缺 nextOffset 时的步长，与 iOS 的 `offset + 10` 一致。 */
    const val DEFAULT_PAGE_SIZE = 10

    /** 首页：整页替换。 */
    fun first(page: OfficialWebSearch): OfficialSearchPage =
        OfficialSearchPage(items = page.items, nextOffset = page.nextOffset ?: DEFAULT_PAGE_SIZE, hasMore = page.hasMore)

    /** 后续页：按 id 去重后追加；nextOffset 缺失时用「请求偏移 + 10」。 */
    fun append(
        current: List<OfficialSearchItem>,
        page: OfficialWebSearch,
        requestedOffset: Int,
    ): OfficialSearchPage {
        val seen = current.mapTo(HashSet()) { it.id }
        val fresh = page.items.filter { seen.add(it.id) }
        return OfficialSearchPage(
            items = current + fresh,
            nextOffset = page.nextOffset ?: (requestedOffset + DEFAULT_PAGE_SIZE),
            hasMore = page.hasMore,
        )
    }
}
