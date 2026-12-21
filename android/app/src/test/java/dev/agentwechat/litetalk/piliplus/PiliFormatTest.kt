package dev.agentwechat.litetalk.piliplus

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.TimeZone

/** 数值与文本格式化纯逻辑测试（日期断言固定在东八区，避免受宿主时区影响）。 */
class PiliFormatTest {

    private lateinit var previousZone: TimeZone

    @Before
    fun fixZone() {
        previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }

    @After
    fun restoreZone() {
        TimeZone.setDefault(previousZone)
    }

    @Test
    fun countPartsTiers() {
        assertEquals(PiliCountParts(0.0, PiliCountUnit.Plain), PiliFormat.countParts(0L))
        assertEquals(PiliCountParts(9999.0, PiliCountUnit.Plain), PiliFormat.countParts(9999L))
        assertEquals(PiliCountParts(1.5, PiliCountUnit.Wan), PiliFormat.countParts(15_000L))
        assertEquals(PiliCountParts(9999.9, PiliCountUnit.Wan), PiliFormat.countParts(99_999_000L))
        assertEquals(PiliCountParts(2.345, PiliCountUnit.Yi), PiliFormat.countParts(234_500_000L))
        assertEquals(PiliCountParts(12.0, PiliCountUnit.Plain), PiliFormat.countParts(12))
        assertEquals(PiliCountParts(0.0, PiliCountUnit.Plain), PiliFormat.countParts(-5L))
    }

    @Test
    fun durationFormats() {
        assertEquals("00:00", PiliFormat.duration(0))
        assertEquals("00:59", PiliFormat.duration(59))
        assertEquals("12:34", PiliFormat.duration(754))
        assertEquals("1:00:00", PiliFormat.duration(3600))
        assertEquals("100:01:01", PiliFormat.duration(360_061))
        assertEquals("00:00", PiliFormat.duration(-3))
    }

    @Test
    fun relativeDatePartsTiers() {
        val now = 1_700_000_000L
        assertEquals(PiliFormat.RelativeDateParts.JustNow(now - 59), PiliFormat.relativeDateParts(now - 59, now))
        assertEquals(PiliFormat.RelativeDateParts.MinutesAgo(now - 60, 1), PiliFormat.relativeDateParts(now - 60, now))
        assertEquals(PiliFormat.RelativeDateParts.MinutesAgo(now - 3_599, 59), PiliFormat.relativeDateParts(now - 3_599, now))
        assertEquals(PiliFormat.RelativeDateParts.HoursAgo(now - 7_200, 2), PiliFormat.relativeDateParts(now - 7_200, now))
        assertEquals(PiliFormat.RelativeDateParts.DaysAgo(now - 86_400 * 6, 6), PiliFormat.relativeDateParts(now - 86_400 * 6, now))
        assertNull(PiliFormat.relativeDateParts(0L, now))
    }

    @Test
    fun relativeDatePartsAbsoluteUseLocalCalendar() {
        val now = 1_700_000_000L // 2023-11-15 06:13:20 (UTC+8)
        val older = PiliFormat.relativeDateParts(1_500_000_000L, now) as PiliFormat.RelativeDateParts.Absolute
        assertEquals("2017-7-14", older.text)
        val sameYear = PiliFormat.relativeDateParts(1_690_000_000L, now) as PiliFormat.RelativeDateParts.Absolute
        assertEquals("7-22", sameYear.text)
        val future = PiliFormat.relativeDateParts(now + 100, now) as PiliFormat.RelativeDateParts.Absolute
        assertEquals("11-15", future.text)
    }

    @Test
    fun httpsURLNormalizes() {
        assertEquals("https://i0.hdslb.com/a.jpg", PiliFormat.httpsURL("//i0.hdslb.com/a.jpg"))
        assertEquals("https://a.b/c", PiliFormat.httpsURL("http://a.b/c"))
        assertEquals("https://a.b/c", PiliFormat.httpsURL("  https://a.b/c "))
        assertEquals("", PiliFormat.httpsURL(""))
    }

    @Test
    fun stripHTMLTagsRemovesTagsAndDecodesEntities() {
        assertEquals("a & b", PiliFormat.stripHTMLTags("<em class=\"x\">a</em> &amp; <font>b</font>"))
        assertEquals("<>'\"", PiliFormat.stripHTMLTags("&lt;&gt;&#39;&quot;"))
        assertEquals("plain", PiliFormat.stripHTMLTags("plain"))
    }

    @Test
    fun parseDurationString() {
        assertEquals(754, PiliFormat.parseDurationString("12:34"))
        assertEquals(3661, PiliFormat.parseDurationString("1:01:01"))
        assertEquals(0, PiliFormat.parseDurationString(""))
        assertEquals(0, PiliFormat.parseDurationString("abc"))
        assertEquals(0, PiliFormat.parseDurationString("1:2:3:4"))
    }
}
