package dev.agentwechat.litetalk.translate

import dev.agentwechat.litetalk.i18n.AppLocale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语言表、系统语言推导、目标语言偏好与持久化还原（纯 Kotlin，不依赖 android.*）。 */
class TranslatePreferencesTest {
    @After
    fun resetLocale() {
        AppLocale.reset()
    }

    @Test
    fun supportedCodesMatchIosOrderAndCount() {
        assertEquals(18, TranslateLanguages.codes.size)
        assertEquals(listOf("zh_CN", "zh_TW", "zh_HK", "en"), TranslateLanguages.codes.take(4))
        assertEquals("fr", TranslateLanguages.codes.last())
        assertEquals(18, TranslateLanguages.codes.toSet().size)
        assertTrue(TranslateLanguages.isSupported("ja"))
        assertFalse(TranslateLanguages.isSupported("xx"))
    }

    @Test
    fun defaultPreferencesFollowSystemAndUseZhCnFallback() {
        val preferences = TranslatePreferences()
        assertTrue(preferences.followSystemLanguage)
        assertEquals("zh_CN", preferences.selectedLanguageCode)
        assertEquals("zh_CN", preferences.selectedOrDefault)
        assertEquals("zh_CN", preferences.effectiveLanguageCode(null))
        assertEquals("zh_CN", preferences.effectiveLanguageCode("sv-SE"))
        assertEquals("en", preferences.effectiveLanguageCode("en-US"))
    }

    @Test
    fun fromSystemLanguageHandlesTraditionalChineseRegions() {
        assertEquals("zh_TW", TranslateLanguages.fromSystemLanguage("zh-Hant-TW"))
        assertEquals("zh_TW", TranslateLanguages.fromSystemLanguage("zh-Hant"))
        assertEquals("zh_TW", TranslateLanguages.fromSystemLanguage("zh-TW"))
        assertEquals("zh_TW", TranslateLanguages.fromSystemLanguage("zh-Hant-MO"))
        assertEquals("zh_HK", TranslateLanguages.fromSystemLanguage("zh-Hant-HK"))
        assertEquals("zh_HK", TranslateLanguages.fromSystemLanguage("zh-HK"))
        assertEquals("zh_HK", TranslateLanguages.fromSystemLanguage("zh-Hant-HK-Traditional"))
    }

    @Test
    fun fromSystemLanguageHandlesSimplifiedChinese() {
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("zh-Hans"))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("zh-Hans-CN"))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("zh-CN"))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("zh"))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("zh-SG"))
    }

    @Test
    fun fromSystemLanguageMapsEveryLatinCodeByPrefix() {
        val prefixMapped = listOf("en", "id", "ms", "es", "ko", "it", "ja", "pt", "ru", "th", "vi", "ar", "tr", "de", "fr")
        for (code in prefixMapped) {
            assertEquals(code, TranslateLanguages.fromSystemLanguage("$code-US"))
            assertEquals(code, TranslateLanguages.fromSystemLanguage(code))
        }
    }

    @Test
    fun fromSystemLanguageIsCaseAndWhitespaceInsensitive() {
        assertEquals("en", TranslateLanguages.fromSystemLanguage("EN-us"))
        assertEquals("zh_HK", TranslateLanguages.fromSystemLanguage("  ZH-HANT-HK  "))
        assertEquals("zh_TW", TranslateLanguages.fromSystemLanguage("ZH-TW"))
        assertEquals("ja", TranslateLanguages.fromSystemLanguage(" JA-jp "))
    }

    @Test
    fun fromSystemLanguageFallsBackToZhCn() {
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage(null))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage(""))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("   "))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("sv-SE"))
        assertEquals("zh_CN", TranslateLanguages.fromSystemLanguage("nl"))
    }

    @Test
    fun labelsMatchIosDisplayNamesAndUnknownFallBackToCode() {
        assertEquals("简体中文", TranslateLanguages.label("zh_CN"))
        assertEquals("繁體中文（臺灣）", TranslateLanguages.label("zh_TW"))
        assertEquals("繁體中文（香港）", TranslateLanguages.label("zh_HK"))
        assertEquals("English", TranslateLanguages.label("en"))
        assertEquals("日本語", TranslateLanguages.label("ja"))
        assertEquals("Português", TranslateLanguages.label("pt"))
        assertEquals("Türkçe", TranslateLanguages.label("tr"))
        assertEquals("xx", TranslateLanguages.label("xx"))
    }

    @Test
    fun allLanguagesAreOrderedWithLabels() {
        val all = TranslateLanguages.all()
        assertEquals(TranslateLanguages.codes, all.map { it.code })
        assertTrue(all.all { it.label.isNotBlank() })
        assertEquals(TranslateLanguages.label("de"), all.first { it.code == "de" }.label)
    }

    @Test
    fun selectLanguageTurnsOffFollowSystem() {
        val selected = TranslatePreferences().selectLanguage("en")
        assertFalse(selected.followSystemLanguage)
        assertEquals("en", selected.selectedLanguageCode)
        assertEquals("en", selected.effectiveLanguageCode("zh-CN"))
        assertEquals("en", selected.effectiveLanguageCode(null))
    }

    @Test
    fun selectLanguageFallsBackForUnsupportedCode() {
        val selected = TranslatePreferences().selectLanguage("xx")
        assertFalse(selected.followSystemLanguage)
        assertEquals("zh_CN", selected.selectedLanguageCode)
        assertEquals("zh_CN", selected.selectedOrDefault)
    }

    @Test
    fun followSystemRestoresSystemLanguage() {
        val following = TranslatePreferences().selectLanguage("ja").followSystem()
        assertTrue(following.followSystemLanguage)
        assertEquals("ja", following.selectedLanguageCode)
        assertEquals("en", following.effectiveLanguageCode("en-GB"))
    }

    @Test
    fun selectedOrDefaultValidatesUnknownAndKeepsFollowFlag() {
        val invalid = TranslatePreferences(followSystemLanguage = false, selectedLanguageCode = "xx")
        assertEquals("xx", invalid.selectedLanguageCode)
        assertEquals("zh_CN", invalid.selectedOrDefault)
        assertEquals("zh_CN", invalid.effectiveLanguageCode("ja-JP"))
    }

    @Test
    fun fromStorageDefaultsAndRestores() {
        val defaults = TranslatePreferences.fromStorage(null, null)
        assertTrue(defaults.followSystemLanguage)
        assertEquals("zh_CN", defaults.selectedLanguageCode)
        val restored = TranslatePreferences.fromStorage(false, "ko")
        assertFalse(restored.followSystemLanguage)
        assertEquals("ko", restored.selectedLanguageCode)
        val following = TranslatePreferences.fromStorage(true, "ko")
        assertTrue(following.followSystemLanguage)
        assertEquals("ko", following.selectedLanguageCode)
    }

    @Test
    fun fromStorageRejectsUnknownCode() {
        val preferences = TranslatePreferences.fromStorage(false, "sv")
        assertFalse(preferences.followSystemLanguage)
        assertEquals("zh_CN", preferences.selectedLanguageCode)
        assertEquals("zh_CN", preferences.selectedOrDefault)
    }

    @Test
    fun summaryLabelFollowsSystemOrShowsSelectedLanguage() {
        assertEquals("跟随系统语言", TranslatePreferences().summaryLabel())
        assertEquals("日本語", TranslatePreferences().selectLanguage("ja").summaryLabel())
        assertEquals("简体中文", TranslatePreferences(followSystemLanguage = false, selectedLanguageCode = "xx").summaryLabel())
    }

    @Test
    fun englishLocaleStillResolvesLabelAndSummary() {
        AppLocale.select(dev.agentwechat.litetalk.i18n.AppLanguage.ENGLISH)
        // 若 lead 尚未合并 translate.json 的英文译文则回退中文原文，两种情况都不崩溃。
        val label = TranslateLanguages.label("ja")
        assertTrue(label.isNotBlank())
        val summary = TranslatePreferences().summaryLabel()
        assertTrue(summary.isNotBlank())
    }
}