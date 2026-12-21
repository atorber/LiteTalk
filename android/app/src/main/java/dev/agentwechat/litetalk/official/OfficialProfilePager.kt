package dev.agentwechat.litetalk.official

/** 资料页文章页签（对齐 iOS：全部 / 贴图 / 文章）。 */
enum class OfficialArticleTab { ALL, STICKER, ARTICLE }

/** 一次群发里的文章组（iOS 用 groupId 或按分钟取整的发布时间分组）。 */
data class OfficialArticleGroup(
    val key: Long,
    val articles: List<OfficialArticle>,
)

/** 资料页当前已加载的内容。 */
data class OfficialProfilePage(
    val profile: OfficialProfile,
    val articles: List<OfficialArticle>,
    val nextOffsetBase64: String?,
    val hasMore: Boolean,
) {
    /** 还有下一页且游标可用时才允许继续翻页。 */
    val canLoadMore: Boolean get() = hasMore && !nextOffsetBase64.isNullOrBlank()
}

/** 公众号资料与文章列表的翻页合并规则。 */
object OfficialProfilePager {
    /** 首页：整页替换。 */
    fun first(page: OfficialProfile): OfficialProfilePage =
        OfficialProfilePage(profile = page, articles = page.articles, nextOffsetBase64 = page.nextOffsetBase64, hasMore = page.hasMore)

    /**
     * 后续页：资料字段保留首页已有的非空值，文章追加，翻页游标与 hasMore 取新页。
     *
     * 对齐 iOS 的合并方式（keep existing non-null fields, append articles, take new offset）。
     */
    fun append(current: OfficialProfilePage, page: OfficialProfile): OfficialProfilePage {
        val base = current.profile
        val merged = base.copy(
            nickname = base.nickname ?: page.nickname,
            brandIconUrl = base.brandIconUrl ?: page.brandIconUrl,
            originalContentStr = base.originalContentStr ?: page.originalContentStr,
            friendSubscribeStr = base.friendSubscribeStr ?: page.friendSubscribeStr,
            signature = base.signature ?: page.signature,
            verifyInfo = base.verifyInfo ?: page.verifyInfo,
            region = base.region ?: page.region,
            menuButtons = base.menuButtons.ifEmpty { page.menuButtons },
            nextOffsetBase64 = page.nextOffsetBase64,
            hasMore = page.hasMore,
        )
        return OfficialProfilePage(
            profile = merged,
            articles = current.articles + page.articles,
            nextOffsetBase64 = page.nextOffsetBase64,
            hasMore = page.hasMore,
        )
    }

    /** 分组键：groupId 非零用 groupId，否则用「发布时间 / 60」。 */
    fun groupKey(article: OfficialArticle): Long =
        if (article.groupId != 0L) article.groupId else article.createTime / 60L

    /** 按首次出现的顺序把文章分成组。 */
    fun group(articles: List<OfficialArticle>): List<OfficialArticleGroup> {
        val buckets = LinkedHashMap<Long, MutableList<OfficialArticle>>()
        for (article in articles) {
            buckets.getOrPut(groupKey(article)) { mutableListOf() }.add(article)
        }
        return buckets.map { (key, list) -> OfficialArticleGroup(key, list) }
    }

    /** 页签过滤：贴图是 itemShowType == 8，文章是其余。 */
    fun visible(articles: List<OfficialArticle>, tab: OfficialArticleTab): List<OfficialArticle> = when (tab) {
        OfficialArticleTab.ALL -> articles
        OfficialArticleTab.STICKER -> articles.filter { it.isSticker }
        OfficialArticleTab.ARTICLE -> articles.filter { !it.isSticker }
    }
}
