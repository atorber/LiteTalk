package dev.agentwechat.litetalk.official

import dev.agentwechat.litetalk.i18n.AppLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 文案映射（OfficialText）的宿主单测：页签、统计、日期、关注按钮、朗读提示与失败码。
 *
 * 每个用例前把语言复位成中文，断言的是 tr 的中文原文（译文由 lead 合入 EnglishStrings）。
 */
class OfficialTextTest {
    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    @Test
    fun hubModesHaveDistinctTitles() {
        assertEquals("服务号", OfficialHubMode.SERVICE.title())
        assertEquals("订阅号", OfficialHubMode.SUBSCRIPTION.title())
        assertEquals("订阅号更新", OfficialHubMode.FEED.title())
        assertEquals("搜索关注", OfficialHubMode.SEARCH.title())
    }

    @Test
    fun navigationTitleMergesEveryModeExceptService() {
        assertEquals("服务号", hubNavigationTitle(OfficialHubMode.SERVICE))
        assertEquals("服务号与公众号", hubNavigationTitle(OfficialHubMode.SUBSCRIPTION))
        assertEquals("服务号与公众号", hubNavigationTitle(OfficialHubMode.FEED))
        assertEquals("服务号与公众号", hubNavigationTitle(OfficialHubMode.SEARCH))
    }

    @Test
    fun articleTabsHaveTitles() {
        assertEquals("全部", OfficialArticleTab.ALL.title())
        assertEquals("贴图", OfficialArticleTab.STICKER.title())
        assertEquals("文章", OfficialArticleTab.ARTICLE.title())
    }

    @Test
    fun followNoticesHaveTitles() {
        assertEquals("已关注", OfficialFollowNotice.FOLLOWED.title())
        assertEquals("已取消关注", OfficialFollowNotice.UNFOLLOWED.title())
    }

    @Test
    fun countLabelsRenderPlainWanAndCap() {
        assertEquals("0", OfficialCountLabel.Plain(0L).text())
        assertEquals("123", OfficialCountLabel.Plain(123L).text())
        assertEquals("1.2万", OfficialCountLabel.Wan(12).text())
        assertEquals("2万", OfficialCountLabel.Wan(20).text())
        assertEquals("10万+", OfficialCountLabel.TenWanPlus.text())
    }

    @Test
    fun statsTextKeepsBothNumbers() {
        assertEquals("阅读 1.2万  赞 30", articleStatsText(12_000L, 30L))
        assertEquals("阅读 0  赞 10万+", articleStatsText(0L, 150_000L))
        assertEquals("阅读 9000  赞 2万", OfficialStats.of(9_000L, 20_000L)?.text())
    }

    @Test
    fun statsTextIsNullWhenBothNumbersAreZero() {
        assertNull(articleStatsText(0L, 0L))
    }

    @Test
    fun dateLabelsRender() {
        assertNull(OfficialDateLabel.None.text())
        assertEquals("今天", OfficialDateLabel.Today.text())
        assertEquals("昨天", OfficialDateLabel.Yesterday.text())
        assertEquals("周三", OfficialDateLabel.Weekday("周三").text())
        assertEquals("6月15日", OfficialDateLabel.MonthDay(month = 6, day = 15).text())
        assertEquals("2023年12月31日", OfficialDateLabel.FullDate(year = 2023, month = 12, day = 31).text())
    }

    @Test
    fun articleDateTextIsNullForMissingTime() {
        assertNull(articleDateText(0L))
        assertNull(articleDateText(-1L))
    }

    @Test
    fun followButtonReflectsPendingAndSubscribed() {
        assertEquals("关注", followButtonText(OfficialFollowState(subscribed = false)))
        assertEquals("已关注", followButtonText(OfficialFollowState(subscribed = true)))
        assertEquals("正在处理…", followButtonText(OfficialFollowState(subscribed = true, pending = true)))
        assertEquals("正在处理…", followButtonText(OfficialFollowState(subscribed = false, pending = true)))
    }

    @Test
    fun listenNoticePerPhase() {
        assertNull(OfficialListenState().noticeText())
        assertEquals(
            "正在准备朗读音频…",
            OfficialListenState(phase = OfficialListenPhase.REQUESTING).noticeText(),
        )
        assertEquals(
            "朗读音频已就绪，播放功能尚未接入。",
            OfficialListenState(phase = OfficialListenPhase.READY, audioUrl = "https://audio/x.mp3").noticeText(),
        )
        assertEquals(
            "该文章需要回退到系统朗读，播放功能尚未接入。",
            OfficialListenState(phase = OfficialListenPhase.FALLBACK_TTS).noticeText(),
        )
        assertEquals(
            "无法准备朗读音频：busy",
            OfficialListenState(phase = OfficialListenPhase.FAILED, failure = OfficialFailure("busy")).noticeText(),
        )
        assertEquals(
            "无法准备朗读音频：",
            OfficialListenState(phase = OfficialListenPhase.FAILED).noticeText(),
        )
    }

    @Test
    fun failureCodesMapToSentences() {
        assertEquals("微信账号正忙，请稍后重试。", officialFailureText(OfficialFailure("busy")))
        assertEquals("微信账号尚未就绪，请稍后重试。", officialFailureText(OfficialFailure("invalid_state")))
        assertEquals("请求已取消。", officialFailureText(OfficialFailure("cancelled")))
        assertEquals("请求参数不被支持。", officialFailureText(OfficialFailure("invalid_page")))
        assertEquals("操作失败：weird_code", officialFailureText(OfficialFailure("weird_code")))
    }
}
