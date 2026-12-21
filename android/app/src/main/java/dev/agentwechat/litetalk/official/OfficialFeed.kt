package dev.agentwechat.litetalk.official

/** 订阅号更新流的聚合规则（对齐 iOS hub 的 loadSubscriptionFeed）。 */
object OfficialFeed {
    /** 最多聚合多少个订阅号的最新文章。 */
    const val ACCOUNT_LIMIT = 15

    /** 每个账号取多少篇。 */
    const val PAGE_SIZE = 5

    /** 同时发起的资料请求数。 */
    const val CONCURRENCY = 4

    /** 参与聚合的订阅号：按列表顺序取前 [ACCOUNT_LIMIT] 个。 */
    fun feedAccounts(subscriptions: List<OfficialAccount>): List<OfficialAccount> = subscriptions.take(ACCOUNT_LIMIT)

    /** 按并发数切批。 */
    fun batches(accounts: List<OfficialAccount>): List<List<OfficialAccount>> = accounts.chunked(CONCURRENCY)

    /** 一个账号的首页资料 → 更新流条目（标题用资料昵称）。 */
    fun entriesOf(account: OfficialAccount, profile: OfficialProfile): List<OfficialFeedArticle> =
        profile.articles.map { article ->
            OfficialFeedArticle(
                account = account.id,
                accountTitle = profile.displayTitle,
                brandIconUrl = profile.brandIconUrl,
                article = article,
            )
        }

    /** 合并并去重（保留先出现者），再按发布时间倒序。 */
    fun merge(
        existing: List<OfficialFeedArticle>,
        incoming: List<OfficialFeedArticle>,
    ): List<OfficialFeedArticle> {
        val seen = HashSet<String>()
        val unique = (existing + incoming).filter { seen.add(it.key) }
        return unique.sortedByDescending { it.article.createTime }
    }

    /** 按标题 / 账号名 / 摘要做大小写不敏感的包含过滤。 */
    fun filter(entries: List<OfficialFeedArticle>, query: String): List<OfficialFeedArticle> {
        val needle = query.trim()
        if (needle.isEmpty()) return entries
        return entries.filter {
            it.article.title.contains(needle, ignoreCase = true) ||
                it.accountTitle.contains(needle, ignoreCase = true) ||
                it.article.digest.contains(needle, ignoreCase = true)
        }
    }

    /** 每个账号最新的一篇（输入需已按时间倒序）。 */
    fun latestByAccount(entries: List<OfficialFeedArticle>): Map<String, OfficialFeedArticle> {
        val latest = LinkedHashMap<String, OfficialFeedArticle>()
        for (entry in entries) latest.putIfAbsent(entry.account, entry)
        return latest
    }
}
