package dev.agentwechat.litetalk.wallet

import dev.agentwechat.litetalk.i18n.tr
import java.util.Calendar
import java.util.TimeZone

/**
 * 微信运动面板的纯逻辑：排行摘要选择、乐观点赞与回滚、历史回退、日期文案、状态转移。
 * 不依赖 android.*，可在 JVM 单测里直接执行。
 */
internal object WalletLogic {
    const val HOT_STEP_THRESHOLD = 10_000
    private const val TREND_DAYS = 14

    /** 宿主 call 抛异常时没有 message 的兜底错误码。 */
    const val ERROR_NETWORK = "network_error"

    /** 摘要卡取"我"（username == account），没有则取第一名。 */
    fun summaryEntry(account: String?, entries: List<WeRunRankEntry>): WeRunRankEntry? {
        if (entries.isEmpty()) return null
        if (!account.isNullOrEmpty()) {
            entries.firstOrNull { it.username == account }?.let { return it }
        }
        return entries.first()
    }

    /** 排行榜某行/摘要卡/冠军封面点击后的主页初始数据。 */
    fun homeTargetFor(
        entry: WeRunRankEntry,
        account: String?,
        meta: WeRunRankMeta?,
    ): WeRunHomeTarget {
        val isMe = !account.isNullOrEmpty() && entry.username == account
        val cover = when {
            entry.rank == 1 -> meta?.championCoverUrl
            isMe -> meta?.myCoverUrl
            else -> null
        }
        return WeRunHomeTarget(
            username = entry.username,
            displayName = entry.displayName,
            initialSteps = entry.steps,
            initialRank = entry.rank,
            initialLikeCount = entry.likeCount,
            initialIsLiked = entry.likedByMe,
            initialCoverUrl = cover,
            rankId = meta?.rankId,
            initialDonationUrl = meta?.donationUrl,
        )
    }

    /** 步数是否达到"橙色"档（iOS: >= 10000 用 orange，否则绿色）。 */
    fun isHotSteps(steps: Int): Boolean = steps >= HOT_STEP_THRESHOLD

    /**
     * 乐观切换排行榜条目的点赞状态（likedByMe 取反，likeCount ±1，下限 0）。
     * 找不到用户名时原样返回。
     */
    fun withToggledLike(entries: List<WeRunRankEntry>, username: String): List<WeRunRankEntry> =
        entries.map { entry ->
            if (entry.username != username) entry
            else {
                val nextLiked = !entry.likedByMe
                entry.copy(
                    likedByMe = nextLiked,
                    likeCount = (entry.likeCount + if (nextLiked) 1 else -1).coerceAtLeast(0),
                )
            }
        }

    /** 乐观切换历史某天点赞状态（按 timestamp 命中）。 */
    fun withToggledHistoryLike(days: List<WeRunHistoryDay>, timestamp: Long): List<WeRunHistoryDay> =
        days.map { day ->
            if (day.timestamp != timestamp) day
            else {
                val nextLiked = !day.isLike
                day.copy(
                    isLike = nextLiked,
                    likeCount = (day.likeCount + if (nextLiked) 1 else -1).coerceAtLeast(0),
                )
            }
        }

    /** 历史记录按时间倒序。 */
    fun sortedHistory(history: List<WeRunHistoryDay>): List<WeRunHistoryDay> =
        history.sortedByDescending { it.timestamp }

    /** history 接口返回空时，用 profile.recentSteps 拼出无点赞信息的历史。 */
    fun fallbackHistory(recentSteps: List<WeRunStepDay>): List<WeRunHistoryDay> =
        recentSteps
            .sortedByDescending { it.timestamp }
            .map { WeRunHistoryDay(timestamp = it.timestamp, steps = it.steps, likeCount = 0, isLike = false) }

    /** 点赞名单按时间倒序（iOS: likeUsers.sorted { $0.timestamp > $1.timestamp }）。 */
    fun sortedLikeUsers(users: List<WeRunLikeUser>): List<WeRunLikeUser> =
        users.sortedByDescending { it.timestamp }

    /** 步数趋势按时间倒序，取最近 14 条（iOS: Array(stepItems.sorted(...).prefix(14))）。 */
    fun recentStepItems(items: List<WeRunStepItem>, limit: Int = TREND_DAYS): List<WeRunStepItem> =
        items.sortedByDescending { it.timestamp }.take(limit)

    /** 趋势条最大步数，用于把条形按比例伸缩（至少 1 防止除零）。 */
    fun trendCeiling(items: List<WeRunStepItem>): Int =
        items.maxOfOrNull { it.step }?.coerceAtLeast(1) ?: 1

    // ---- 日期（时间戳均为秒，UTC 秒 epoch） ----

    private fun calendarAt(timestampSeconds: Long, tz: TimeZone): Calendar =
        Calendar.getInstance(tz).apply { timeInMillis = timestampSeconds * 1000L }

    fun isToday(
        timestampSeconds: Long,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
        tz: TimeZone = TimeZone.getDefault(),
    ): Boolean {
        if (timestampSeconds <= 0) return false
        val a = calendarAt(timestampSeconds, tz)
        val b = calendarAt(nowSeconds, tz)
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    }

    /** iOS 历史日期头：今日 / 昨日 / M月d日（同年）/ yyyy年M月d日（跨年）。 */
    fun dateHeader(
        timestampSeconds: Long,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
        tz: TimeZone = TimeZone.getDefault(),
    ): String {
        if (timestampSeconds <= 0) return ""
        val date = calendarAt(timestampSeconds, tz)
        val now = calendarAt(nowSeconds, tz)
        if (sameDay(date, now)) return tr("今日")
        val yesterday = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (sameDay(date, yesterday)) return tr("昨日")
        val month = date.get(Calendar.MONTH) + 1
        val day = date.get(Calendar.DAY_OF_MONTH)
        return if (date.get(Calendar.YEAR) == now.get(Calendar.YEAR)) {
            tr("{0}月{1}日", month, day)
        } else {
            tr("{0}年{1}月{2}日", date.get(Calendar.YEAR), month, day)
        }
    }

    /** 短日期 M月d日（用于"今日运动"行、趋势图行）。 */
    fun shortMonthDay(timestampSeconds: Long, tz: TimeZone = TimeZone.getDefault()): String {
        if (timestampSeconds <= 0) return ""
        val c = calendarAt(timestampSeconds, tz)
        return tr("{0}月{1}日", c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
    }

    /** 点赞名单里的时间：M月d日 HH:mm（timestamp<=0 时返回空串）。 */
    fun likeTimeLabel(timestampSeconds: Long, tz: TimeZone = TimeZone.getDefault()): String {
        if (timestampSeconds <= 0) return ""
        val c = calendarAt(timestampSeconds, tz)
        val minute = c.get(Calendar.MINUTE).toString().padStart(2, '0')
        return tr("{0}月{1}日 {2}:{3}", c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.HOUR_OF_DAY), minute)
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
}

/**
 * 微信运动排行屏的状态机（不可变）。UI 用 remember { mutableStateOf(WeRunBoardState()) } 持有。
 * 乐观点赞：optimisticLike -> (成功) finishLike / (失败) rollbackLike(旧 entries)。
 */
internal data class WeRunBoardState(
    val entries: List<WeRunRankEntry> = emptyList(),
    val meta: WeRunRankMeta? = null,
    val loading: Boolean = true,
    val loadedOnce: Boolean = false,
    val errorMessage: String? = null,
    val likingUsers: Set<String> = emptySet(),
) {
    fun summary(account: String): WeRunRankEntry? = WalletLogic.summaryEntry(account, entries)

    fun startLoading(): WeRunBoardState = copy(loading = true, errorMessage = null)

    fun onLoaded(board: WeRunRankBoard): WeRunBoardState = copy(
        entries = board.entries,
        meta = board.meta,
        loading = false,
        loadedOnce = true,
        errorMessage = null,
    )

    fun onLoadFailed(message: String): WeRunBoardState =
        copy(loading = false, loadedOnce = true, errorMessage = message)

    /** 点赞前：先改 UI（+1/-1），并把用户名加入 likingUsers。 */
    fun optimisticLike(username: String): WeRunBoardState =
        if (likingUsers.contains(username)) this
        else copy(
            entries = WalletLogic.withToggledLike(entries, username),
            likingUsers = likingUsers + username,
        )

    fun finishLike(username: String): WeRunBoardState = copy(likingUsers = likingUsers - username)

    fun rollbackLike(previousEntries: List<WeRunRankEntry>, username: String, message: String): WeRunBoardState =
        copy(
            entries = previousEntries,
            likingUsers = likingUsers - username,
            errorMessage = message,
        )
}

/** 运动历史屏的状态机（不可变）。 */
internal data class WeRunHistoryState(
    val days: List<WeRunHistoryDay> = emptyList(),
    val loading: Boolean = true,
    val loadedOnce: Boolean = false,
    val errorMessage: String? = null,
    val likingDays: Set<Long> = emptySet(),
) {
    fun startLoading(): WeRunHistoryState = copy(loading = true, errorMessage = null)

    fun onLoaded(days: List<WeRunHistoryDay>): WeRunHistoryState = copy(
        days = WalletLogic.sortedHistory(days),
        loading = false,
        loadedOnce = true,
        errorMessage = null,
    )

    fun onLoadFailed(message: String): WeRunHistoryState =
        copy(loading = false, loadedOnce = true, errorMessage = message)

    fun optimisticLike(timestamp: Long): WeRunHistoryState =
        if (likingDays.contains(timestamp)) this
        else copy(
            days = WalletLogic.withToggledHistoryLike(days, timestamp),
            likingDays = likingDays + timestamp,
        )

    fun finishLike(timestamp: Long): WeRunHistoryState = copy(likingDays = likingDays - timestamp)

    fun rollbackLike(previousDays: List<WeRunHistoryDay>, timestamp: Long, message: String): WeRunHistoryState =
        copy(days = previousDays, likingDays = likingDays - timestamp, errorMessage = message)
}
