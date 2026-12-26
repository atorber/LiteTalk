package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置编解码（round-trip）与范围约束测试。 */
class PiliSettingsStoreTest {

    @Test
    fun roundTripPreservesEveryField() {
        val settings = PiliPlayerSettings(
            gestureEnabled = false,
            defaultQn = 32,
            dataSaver = true,
            danmakuEnabled = false,
            danmakuOpacity = 0.6f,
            danmakuFontScale = 1.3f,
            danmakuSpeed = 8.0f,
            filterKeywords = listOf("广告", "剧透"),
            blockScroll = true,
            blockTop = false,
            blockBottom = true,
            blockAdvanced = false,
            blockGuest = true,
        )
        val decoded = PiliSettingsCodec.fromMap(PiliSettingsCodec.toMap(settings))
        assertEquals(settings, decoded)
        assertFalse(decoded.gestureEnabled)
        assertTrue(decoded.dataSaver)
        assertEquals(listOf("广告", "剧透"), decoded.filterKeywords)
        assertTrue(decoded.blockScroll)
        assertTrue(decoded.blockGuest)
    }

    @Test
    fun floatValuesRoundTripThroughStableStrings() {
        val settings = PiliPlayerSettings(danmakuOpacity = 1.0f, danmakuFontScale = 0.75f, danmakuSpeed = 3.0f)
        val decoded = PiliSettingsCodec.fromMap(PiliSettingsCodec.toMap(settings))
        assertEquals(1.0f, decoded.danmakuOpacity, 0.0001f)
        assertEquals(0.75f, decoded.danmakuFontScale, 0.0001f)
        assertEquals(3.0f, decoded.danmakuSpeed, 0.0001f)
    }

    @Test
    fun fromMapFallsBackToDefaultsOnMissingOrGarbage() {
        val decoded = PiliSettingsCodec.fromMap(emptyMap())
        assertEquals(PiliPlayerSettings(), decoded)
        assertEquals(80, decoded.defaultQn)
        assertTrue(decoded.gestureEnabled)

        val garbage = PiliSettingsCodec.fromMap(
            mapOf(
                "pili_player_default_qn" to "not-a-number",
                "pili_player_danmaku_opacity" to "bogus",
                "pili_player_danmaku_speed" to "-1",
            ),
        )
        assertEquals(80, garbage.defaultQn)
        assertEquals(0.9f, garbage.danmakuOpacity, 0.0001f)
        assertEquals(PiliSettingsRanges.SPEED_MIN, garbage.danmakuSpeed, 0.0001f)
    }

    @Test
    fun rangesClampOutOfBoundsValues() {
        assertEquals(0.25f, PiliSettingsRanges.clampOpacity(0.01f), 0.0001f)
        assertEquals(1.0f, PiliSettingsRanges.clampOpacity(2.0f), 0.0001f)
        assertEquals(0.75f, PiliSettingsRanges.clampFontScale(0.1f), 0.0001f)
        assertEquals(1.4f, PiliSettingsRanges.clampFontScale(5.0f), 0.0001f)
        assertEquals(10.0f, PiliSettingsRanges.clampSpeed(99.0f), 0.0001f)
        assertEquals(80, PiliSettingsRanges.normalizeQn(999))
        assertEquals(64, PiliSettingsRanges.normalizeQn(64))
    }

    @Test
    fun filterRulesDeriveFromSettings() {
        val settings = PiliPlayerSettings(
            filterKeywords = listOf("x"),
            blockScroll = true,
            blockAdvanced = true,
        )
        val rules = settings.filterRules
        assertTrue(rules.blocksMode(PiliDanmakuMode.Scroll))
        assertTrue(rules.blocksMode(PiliDanmakuMode.Advanced))
        assertTrue(rules.matchesKeyword("包含 x 的弹幕"))
        val restored = settings.withFilterRules(rules)
        assertEquals(listOf("x"), restored.filterKeywords)
    }

    @Test
    fun gestureAndDataSaverSwitchesDrivePlayerBehavior() {
        // Gesture switch controls PlayerView tap-hide/auto-hide timeout.
        assertEquals(5_000, PiliMedia3.controllerShowTimeoutMs(gesturesEnabled = true))
        assertEquals(0, PiliMedia3.controllerShowTimeoutMs(gesturesEnabled = false))
        // Data saver switch drives qn selection down to 480P even when default is 1080P.
        assertEquals(32, PiliPlayUrl.effectiveQuality(defaultQn = 80, dataSaver = true))
        assertEquals(80, PiliPlayUrl.effectiveQuality(defaultQn = 80, dataSaver = false))
    }

    @Test
    fun defaultQualityUsesCanonicalCodecKeyAndMigratesLegacyKey() {
        // Canonical pili_player_default_qn wins and accepts the full codec range.
        assertEquals(120, PiliDefaultQnResolver.resolve(canonicalQn = 120, legacyQn = 32))
        assertEquals(80, PiliDefaultQnResolver.resolve(canonicalQn = 999, legacyQn = 32))
        // Legacy default_qn only supplies a fallback when canonical is absent.
        assertEquals(32, PiliDefaultQnResolver.resolve(canonicalQn = null, legacyQn = 32))
        assertEquals(64, PiliDefaultQnResolver.resolve(canonicalQn = null, legacyQn = 64))
        assertEquals(80, PiliDefaultQnResolver.resolve(canonicalQn = null, legacyQn = null))
        assertEquals(80, PiliDefaultQnResolver.resolve(canonicalQn = null, legacyQn = 999))
        assertEquals(listOf(80, 64, 32), piliQualityChoices)
    }

    @Test
    fun mediaDataSourceRefusesCrossProtocolRedirectsForCookieHeaders() {
        assertFalse(PiliMedia3.ALLOW_CROSS_PROTOCOL_REDIRECTS)
    }
}
