package dev.agentwechat.litetalk.wallet

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯逻辑：排行摘要、乐观点赞/回滚、日期文案、历史上限与状态机。 */
class WalletLogicTest {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun ts(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long {
        val c = Calendar.getInstance(utc)
        c.clear()
        c.set(year, month - 1, day, hour, minute, 0)
        return c.timeInMillis / 1000L
    }

    private fun entry(
        username: String,
        steps: Int = 100,
        rank: Int = 1,
        likeCount: Int = 0,
        likedByMe: Boolean = false,
        nickname: String = "",
    ) = WeRunRankEntry(username, nickname, steps, rank, likeCount, likedByMe)

    @Test
    fun summaryPrefersMeThenFirst() {
        val entries = listOf(entry("alice", rank = 1), entry("bob", rank = 2))
        assertEquals("bob", WalletLogic.summaryEntry("bob", entries)?.username)
        assertEquals("alice", WalletLogic.summaryEntry("carol", entries)?.username)
        assertEquals("alice", WalletLogic.summaryEntry(null, entries)?.username)
        assertNull(WalletLogic.summaryEntry("bob", emptyList()))
    }

    @Test
    fun displayNameFallsBackToUsername() {
        assertEquals("alice", entry("alice", nickname = "").displayName)
        assertEquals("Alice", entry("alice", nickname = "Alice").displayName)
        assertEquals("bob", WeRunHomeTarget("bob", displayName = "").resolvedName)
    }

    @Test
    fun homeTargetPicksChampionOrMyCover() {
        val meta = WeRunRankMeta(
            rankId = "r1",
            championCoverUrl = "https://champion",
            donationUrl = "https://donate",
            myCoverUrl = "https://mine",
        )
        val champion = WalletLogic.homeTargetFor(entry("alice", rank = 1, steps = 9000, likeCount = 2, likedByMe = true), "bob", meta)
        assertEquals("https://champion", champion.initialCoverUrl)
        assertEquals("r1", champion.rankId)
        assertEquals("https://donate", champion.initialDonationUrl)
        assertEquals(9000, champion.initialSteps)
        assertTrue(champion.initialIsLiked)
        val me = WalletLogic.homeTargetFor(entry("bob", rank = 2), "bob", meta)
        assertEquals("https://mine", me.initialCoverUrl)
        val other = WalletLogic.homeTargetFor(entry("carol", rank = 3), "bob", meta)
        assertNull(other.initialCoverUrl)
        assertNull(WalletLogic.homeTargetFor(entry("carol", rank = 3), "bob", null).initialCoverUrl)
    }

    @Test
    fun hotStepsUsesTenThousandThreshold() {
        assertFalse(WalletLogic.isHotSteps(9999))
        assertTrue(WalletLogic.isHotSteps(10_000))
        assertTrue(WalletLogic.isHotSteps(20_000))
    }

    @Test
    fun toggledLikeFlipsAndCountsUpThenDown() {
        val entries = listOf(entry("alice", likeCount = 2, likedByMe = false), entry("bob", likeCount = 0, likedByMe = true))
        val liked = WalletLogic.withToggledLike(entries, "alice")
        assertTrue(liked[0].likedByMe)
        assertEquals(3, liked[0].likeCount)
        assertTrue(liked[1].likedByMe)
        assertEquals(0, liked[1].likeCount)
        val unliked = WalletLogic.withToggledLike(liked, "bob")
        assertFalse(unliked[1].likedByMe)
        assertEquals(0, unliked[1].likeCount)
        assertEquals(entries, WalletLogic.withToggledLike(entries, "nobody"))
    }

    @Test
    fun toggledHistoryLikeMatchesTimestamp() {
        val days = listOf(
            WeRunHistoryDay(timestamp = 100L, steps = 10, likeCount = 1, isLike = false),
            WeRunHistoryDay(timestamp = 200L, steps = 20, likeCount = 5, isLike = true),
        )
        val toggled = WalletLogic.withToggledHistoryLike(days, 100L)
        assertTrue(toggled[0].isLike)
        assertEquals(2, toggled[0].likeCount)
        assertEquals(5, toggled[1].likeCount)
        assertTrue(toggled[1].isLike)
        assertEquals(days, WalletLogic.withToggledHistoryLike(days, 999L))
    }

    @Test
    fun historyFallbacksAndSorting() {
        val days = listOf(
            WeRunHistoryDay(timestamp = 100L, steps = 10),
            WeRunHistoryDay(timestamp = 300L, steps = 30),
            WeRunHistoryDay(timestamp = 200L, steps = 20),
        )
        assertEquals(listOf(300L, 200L, 100L), WalletLogic.sortedHistory(days).map { it.timestamp })
        val fallback = WalletLogic.fallbackHistory(listOf(WeRunStepDay(100L, 1), WeRunStepDay(300L, 3)))
        assertEquals(listOf(300L, 100L), fallback.map { it.timestamp })
        assertEquals(3, fallback[0].steps)
        assertEquals(0, fallback[0].likeCount)
        assertFalse(fallback[0].isLike)
        assertTrue(WalletLogic.fallbackHistory(emptyList()).isEmpty())
    }

    @Test
    fun likeUsersAndStepItemsSortDescending() {
        val users = listOf(WeRunLikeUser("a", 1L), WeRunLikeUser("b", 3L), WeRunLikeUser("c", 2L))
        assertEquals(listOf("b", "c", "a"), WalletLogic.sortedLikeUsers(users).map { it.username })
        val items = (1..20).map { WeRunStepItem(it.toLong(), it) }
        val recent = WalletLogic.recentStepItems(items)
        assertEquals(14, recent.size)
        assertEquals(20L, recent.first().timestamp)
        assertEquals(7L, recent.last().timestamp)
        assertEquals(3, WalletLogic.recentStepItems(items, 3).size)
        assertEquals(20, WalletLogic.trendCeiling(items))
        assertEquals(1, WalletLogic.trendCeiling(emptyList()))
        assertEquals(1, WalletLogic.trendCeiling(listOf(WeRunStepItem(1L, 0))))
    }

    @Test
    fun dateHeaderMatchesIosStyle() {
        val now = ts(2026, 12, 21)
        assertEquals("今日", WalletLogic.dateHeader(ts(2026, 12, 21, 1), now, utc))
        assertEquals("昨日", WalletLogic.dateHeader(ts(2026, 12, 20, 23, 59), now, utc))
        assertEquals("1月5日", WalletLogic.dateHeader(ts(2026, 1, 5), now, utc))
        assertEquals("2025年12月30日", WalletLogic.dateHeader(ts(2025, 12, 30), now, utc))
        assertEquals("", WalletLogic.dateHeader(0, now, utc))
        assertTrue(WalletLogic.isToday(ts(2026, 12, 21, 0, 1), now, utc))
        assertFalse(WalletLogic.isToday(ts(2026, 12, 20, 23, 59), now, utc))
        assertFalse(WalletLogic.isToday(0, now, utc))
    }

    @Test
    fun shortDateAndLikeTimeLabel() {
        assertEquals("1月5日", WalletLogic.shortMonthDay(ts(2026, 1, 5), utc))
        assertEquals("", WalletLogic.shortMonthDay(0, utc))
        assertEquals("1月5日 9:05", WalletLogic.likeTimeLabel(ts(2026, 1, 5, 9, 5), utc))
        assertEquals("", WalletLogic.likeTimeLabel(0, utc))
    }

    @Test
    fun boardStateLoadsAndFails() {
        val board = WeRunRankBoard(listOf(entry("alice", rank = 1)), WeRunRankMeta(rankId = "r1"))
        val loaded = WeRunBoardState().startLoading().onLoaded(board)
        assertFalse(loaded.loading)
        assertTrue(loaded.loadedOnce)
        assertNull(loaded.errorMessage)
        assertEquals(board.entries, loaded.entries)
        assertEquals("r1", loaded.meta?.rankId)
        assertEquals("alice", loaded.summary("alice")?.username)
        val failed = loaded.startLoading().onLoadFailed("net down")
        assertEquals("net down", failed.errorMessage)
        assertEquals(board.entries, failed.entries)
        assertFalse(failed.loading)
        assertTrue(failed.startLoading().errorMessage == null)
    }

    @Test
    fun boardStateOptimisticLikeAndRollback() {
        val initial = WeRunBoardState(entries = listOf(entry("bob", likeCount = 1, likedByMe = false)), loading = false)
        val optimistic = initial.optimisticLike("bob")
        assertTrue(optimistic.entries[0].likedByMe)
        assertEquals(2, optimistic.entries[0].likeCount)
        assertTrue(optimistic.likingUsers.contains("bob"))
        assertEquals("repeat click is ignored", optimistic, optimistic.optimisticLike("bob"))
        assertEquals(optimistic.copy(likingUsers = emptySet()), optimistic.finishLike("bob"))
        val rolled = optimistic.rollbackLike(initial.entries, "bob", "failed")
        assertEquals(initial.entries, rolled.entries)
        assertFalse(rolled.likingUsers.contains("bob"))
        assertEquals("failed", rolled.errorMessage)
        assertEquals(initial.entries, initial.optimisticLike("unknown").rollbackLike(initial.entries, "unknown", "x").entries)
    }

    @Test
    fun historyStateSortsOnLoadAndTogglesLike() {
        val days = listOf(
            WeRunHistoryDay(timestamp = 100L, steps = 10, likeCount = 0, isLike = false),
            WeRunHistoryDay(timestamp = 200L, steps = 20, likeCount = 2, isLike = true),
        )
        val loaded = WeRunHistoryState().startLoading().onLoaded(days)
        assertEquals(listOf(200L, 100L), loaded.days.map { it.timestamp })
        assertFalse(loaded.loading)
        assertNull(loaded.errorMessage)
        val optimistic = loaded.optimisticLike(100L)
        assertTrue(optimistic.days.first { it.timestamp == 100L }.isLike)
        assertEquals(1, optimistic.days.first { it.timestamp == 100L }.likeCount)
        assertTrue(optimistic.likingDays.contains(100L))
        assertEquals(optimistic, optimistic.optimisticLike(100L))
        assertFalse(optimistic.finishLike(100L).likingDays.contains(100L))
        val rolled = optimistic.rollbackLike(loaded.days, 100L, "failed")
        assertEquals(loaded.days, rolled.days)
        assertFalse(rolled.likingDays.contains(100L))
        assertEquals("failed", rolled.errorMessage)
        val failed = loaded.startLoading().onLoadFailed("x")
        assertEquals("x", failed.errorMessage)
        assertEquals(loaded.days, failed.days)
    }
}
