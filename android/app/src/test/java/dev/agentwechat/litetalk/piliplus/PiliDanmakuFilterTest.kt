package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 弹幕过滤（关键词 / 类型 / 游客）纯逻辑测试。 */
class PiliDanmakuFilterTest {

    private fun item(
        text: String,
        mode: PiliDanmakuMode = PiliDanmakuMode.Scroll,
        userHash: String = "abc",
    ) = PiliDanmakuItem(
        id = "1",
        timeSeconds = 1.0,
        mode = mode,
        fontSize = 25.0,
        colorRGB = 0xFFFFFF,
        text = text,
        rawDmid = 1L,
        userHash = userHash,
        pool = 0,
    )

    @Test
    fun keywordBlockIsCaseInsensitiveAndTrims() {
        val rules = PiliDanmakuFilterRules(blockedKeywords = listOf(" 广告 ", "引战"))
        assertTrue(rules.matchesKeyword("这是一条广告弹幕"))
        assertTrue(rules.matchesKeyword("AD广告"))
        assertTrue(rules.matchesKeyword("避免引战！"))
        assertFalse(rules.matchesKeyword("正常弹幕"))
        assertFalse(PiliDanmakuFilterRules().matchesKeyword("任何内容都不会被屏蔽"))
    }

    @Test
    fun typeBlockShieldsMatchingModes() {
        val rules = PiliDanmakuFilterRules(blockScroll = true, blockBottom = true)
        assertTrue(rules.blocksMode(PiliDanmakuMode.Scroll))
        assertTrue(rules.blocksMode(PiliDanmakuMode.Bottom))
        assertFalse(rules.blocksMode(PiliDanmakuMode.Top))
        assertFalse(rules.blocksMode(PiliDanmakuMode.Advanced))
    }

    @Test
    fun shouldShowAppliesKeywordTypeAndGuestRules() {
        val rules = PiliDanmakuFilterRules(
            blockedKeywords = listOf("广告"),
            blockTop = true,
            blockGuest = true,
        )
        assertFalse(PiliDanmakuFilter.shouldShow(item("广告时间到"), rules))
        assertFalse(PiliDanmakuFilter.shouldShow(item("普通顶部", PiliDanmakuMode.Top), rules))
        assertFalse(PiliDanmakuFilter.shouldShow(item("游客弹幕", userHash = ""), rules))
        assertTrue(PiliDanmakuFilter.shouldShow(item("正常滚动", PiliDanmakuMode.Scroll, userHash = "u"), rules))
    }

    @Test
    fun keywordBlockedHelperWorksOnRawText() {
        val rules = PiliDanmakuFilterRules(blockedKeywords = listOf("剧透"))
        assertTrue(PiliDanmakuFilter.keywordBlocked("前方剧透预警", rules))
        assertFalse(PiliDanmakuFilter.keywordBlocked("普通内容", rules))
    }

    @Test
    fun liveDanmakuWindowFollowsConfiguredAnimationSpeedInsteadOfFixed6500ms() {
        // Default 6.5s window; faster speed extends lifetime beyond the old fixed 6500ms.
        assertEquals(6500L, PiliDanmakuFilter.animationWindowMs(6.5f))
        assertEquals(10000L, PiliDanmakuFilter.animationWindowMs(10.0f))
        assertEquals(3000L, PiliDanmakuFilter.animationWindowMs(3.0f))
        val fastWindow = PiliDanmakuFilter.animationWindowMs(8.0f)
        assertTrue(7000L <= fastWindow)
        val slowWindow = PiliDanmakuFilter.animationWindowMs(3.0f)
        assertFalse(6500L <= slowWindow)
    }
}
