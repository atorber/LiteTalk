package dev.agentwechat.litetalk.official

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 显示规则（OfficialDisplay）的宿主单测：阅读 / 点赞缩写、推送日期粒度、资料页字段过滤。
 * 全部纯 JVM，固定时区与语言，不依赖系统当前时间。
 */
class OfficialDisplayTest {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    @Test
    fun countsBelowTenThousandStayPlain() {
        assertEquals(OfficialCountLabel.Plain(0L), OfficialCounts.label(0L))
        assertEquals(OfficialCountLabel.Plain(9_999L), OfficialCounts.label(9_999L))
        assertEquals(OfficialCountLabel.Plain(123L), OfficialCounts.label(123L))
    }

    @Test
    fun negativeCountsAreTreatedAsZero() {
        assertEquals(OfficialCountLabel.Plain(0L), OfficialCounts.label(-1L))
        assertEquals(OfficialCountLabel.Plain(0L), OfficialCounts.label(Long.MIN_VALUE))
    }

    @Test
    fun countsBetweenTenThousandAndHundredThousandBecomeWan() {
        assertEquals(OfficialCountLabel.Wan(10), OfficialCounts.label(10_000L))
        assertEquals(OfficialCountLabel.Wan(12), OfficialCounts.label(12_340L))
        assertEquals(OfficialCountLabel.Wan(16), OfficialCounts.label(15_500L))
        assertEquals(OfficialCountLabel.Wan(100), OfficialCounts.label(99_999L))
    }

    @Test
    fun countsAtOrAboveHundredThousandCollapseToTenWanPlus() {
        assertEquals(OfficialCountLabel.TenWanPlus, OfficialCounts.label(100_000L))
        assertEquals(OfficialCountLabel.TenWanPlus, OfficialCounts.label(5_000_000L))
    }

    @Test
    fun tenthsTextDropsTrailingZero() {
        assertEquals("1.2", OfficialCounts.tenthsText(12))
        assertEquals("2", OfficialCounts.tenthsText(20))
        assertEquals("10", OfficialCounts.tenthsText(100))
        assertEquals("0.5", OfficialCounts.tenthsText(5))
        assertEquals("0", OfficialCounts.tenthsText(0))
    }

    @Test
    fun statsAreHiddenWhenBothNumbersAreZero() {
        assertNull(OfficialStats.of(0L, 0L))
    }

    @Test
    fun statsKeepEitherNumber() {
        val onlyLikes = OfficialStats.of(0L, 7L)
        assertEquals(OfficialCountLabel.Plain(0L), onlyLikes?.reads)
        assertEquals(OfficialCountLabel.Plain(7L), onlyLikes?.likes)

        val mixed = OfficialStats.of(12_000L, 150_000L)
        assertEquals(OfficialCountLabel.Wan(12), mixed?.reads)
        assertEquals(OfficialCountLabel.TenWanPlus, mixed?.likes)
    }

    @Test
    fun missingTimeIsNone() {
        assertEquals(OfficialDateLabel.None, OfficialDates.label(0L, nowMillis(), utc, Locale.ENGLISH))
        assertEquals(OfficialDateLabel.None, OfficialDates.label(-5L, nowMillis(), utc, Locale.ENGLISH))
    }

    @Test
    fun todayAndYesterdayAreNamed() {
        val now = nowMillis()
        assertEquals(OfficialDateLabel.Today, OfficialDates.label(now / 1000L, now, utc, Locale.ENGLISH))
        assertEquals(
            OfficialDateLabel.Yesterday,
            OfficialDates.label((now - DAY_MILLIS) / 1000L, now, utc, Locale.ENGLISH),
        )
    }

    @Test
    fun recentDaysUseWeekdayName() {
        val now = nowMillis()
        val target = now - 3 * DAY_MILLIS
        val label = OfficialDates.label(target / 1000L, now, utc, Locale.ENGLISH)
        val expected = SimpleDateFormat("EEE", Locale.ENGLISH).format(Date(target))
        assertEquals(OfficialDateLabel.Weekday(expected), label)
    }

    @Test
    fun olderDatesInSameYearUseMonthDay() {
        val now = nowMillis()
        val target = now - 20 * DAY_MILLIS
        val calendar = Calendar.getInstance(utc, Locale.ROOT).apply { timeInMillis = target }
        val label = OfficialDates.label(target / 1000L, now, utc, Locale.ENGLISH)
        assertEquals(
            OfficialDateLabel.MonthDay(month = calendar.get(Calendar.MONTH) + 1, day = calendar.get(Calendar.DAY_OF_MONTH)),
            label,
        )
    }

    @Test
    fun datesFromAnotherYearUseFullDate() {
        val target = Calendar.getInstance(utc, Locale.ROOT).apply {
            clear()
            set(2025, Calendar.DECEMBER, 31, 8, 0, 0)
        }.timeInMillis
        val label = OfficialDates.label(target / 1000L, nowMillis(), utc, Locale.ENGLISH)
        assertEquals(OfficialDateLabel.FullDate(year = 2025, month = 12, day = 31), label)
    }

    @Test
    fun futureDatesFallBackToMonthDay() {
        val now = nowMillis()
        val target = now + DAY_MILLIS
        val calendar = Calendar.getInstance(utc, Locale.ROOT).apply { timeInMillis = target }
        val label = OfficialDates.label(target / 1000L, now, utc, Locale.ENGLISH)
        assertEquals(
            OfficialDateLabel.MonthDay(month = calendar.get(Calendar.MONTH) + 1, day = calendar.get(Calendar.DAY_OF_MONTH)),
            label,
        )
    }

    @Test
    fun titlePrefersTrimmedNickname() {
        assertEquals("昵称", OfficialProfileDisplay.title("  昵称 ", "兜底"))
        assertEquals("兜底", OfficialProfileDisplay.title(null, "兜底"))
        assertEquals("兜底", OfficialProfileDisplay.title("   ", "兜底"))
    }

    @Test
    fun regionPrefersProfileValueThenProvinceAndCity() {
        assertEquals("广东 深圳", OfficialProfileDisplay.region(" 广东 深圳 ", null, null))
        assertEquals("广东 深圳", OfficialProfileDisplay.region(null, "广东", "深圳"))
        assertEquals("广东", OfficialProfileDisplay.region("  ", "广东", " "))
        assertNull(OfficialProfileDisplay.region("", " ", " "))
        assertNull(OfficialProfileDisplay.region(null, null, null))
    }

    @Test
    fun base64BlobNeedsAtLeastTwentyFourChars() {
        assertTrue(OfficialProfileDisplay.isLikelyBase64Blob("A".repeat(24)))
        assertTrue(OfficialProfileDisplay.isLikelyBase64Blob("a-b_c+/=".repeat(3)))
        assertFalse(OfficialProfileDisplay.isLikelyBase64Blob("A".repeat(23)))
        assertFalse(OfficialProfileDisplay.isLikelyBase64Blob("A".repeat(20) + " 你好"))
        assertFalse(OfficialProfileDisplay.isLikelyBase64Blob("中文签名".repeat(8)))
    }

    @Test
    fun signatureSkipsBlankAndBlobValues() {
        assertEquals("好签名", OfficialProfileDisplay.signature("A".repeat(30), " 好签名 "))
        assertEquals("签名", OfficialProfileDisplay.signature(" 签名 ", null))
        assertNull(OfficialProfileDisplay.signature(" ", " "))
        assertNull(OfficialProfileDisplay.signature(null, null))
        assertNull(OfficialProfileDisplay.signature("A".repeat(40), "B".repeat(40)))
    }

    @Test
    fun serviceAccountFollowsServiceType() {
        assertTrue(OfficialProfileDisplay.isServiceAccount(OfficialProfile.SERVICE_TYPE))
        assertFalse(OfficialProfileDisplay.isServiceAccount(0))
        assertFalse(OfficialProfileDisplay.isServiceAccount(2))
    }

    private fun nowMillis(): Long = Calendar.getInstance(utc, Locale.ROOT).apply {
        clear()
        set(2026, Calendar.JUNE, 15, 12, 0, 0)
    }.timeInMillis

    private companion object {
        const val DAY_MILLIS = 24L * 60L * 60L * 1000L
    }
}
