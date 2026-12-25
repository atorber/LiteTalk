package dev.agentwechat.litetalk.i18n

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 界面语言与英文表的宿主单测。宿主单测从不选择语言，因此默认恒为中文原文；
 * 另有一条约束测试：src/main/java 下每个 `tr("…")` 字面量都必须在英文表里有译文
 * （与 android/scripts/i18n_translations.py 的 --check 同一规则，避免新文案漏译）。
 */
class AppLanguageTest {
    @After
    fun restoreChinese() {
        AppLocale.reset()
    }

    @Test
    fun unselectedLocaleIsAlwaysChinese() {
        AppLocale.reset()
        assertEquals(null, AppLocale.current())
        assertTrue(AppLocale.chinese())
        // 中文直接用源文，但占位替换与语言无关，仍然生效。
        assertEquals("已收藏 3 条消息", tr("已收藏 {0} 条消息", 3))
        assertEquals("没有可收藏的消息", tr("没有可收藏的消息"))
    }

    @Test
    fun languageOfParsesStoredValuesAndFallsBackToSystem() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.of(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.of("klingon"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.of(""))
        assertEquals(AppLanguage.CHINESE, AppLanguage.of("zh"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.of("en"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.of("system"))
        assertEquals("跟随系统", AppLanguage.SYSTEM.title)
        assertEquals("简体中文", AppLanguage.CHINESE.title)
        assertEquals("English", AppLanguage.ENGLISH.title)
    }

    @Test
    fun chineseSelectionKeepsTheChineseSourceText() {
        AppLocale.select(AppLanguage.CHINESE)
        assertTrue(AppLocale.chinese())
        assertEquals("收藏：2 条已受理", tr("收藏：{0} 条已受理", 2))
    }

    @Test
    fun englishSelectionUsesTheTableAndFallsBackToChinese() {
        AppLocale.select(AppLanguage.ENGLISH)
        assertFalse(AppLocale.chinese())
        // 未收录的键回退到中文原文，不会变成空白。
        assertEquals("这段文字没有任何译文", tr("这段文字没有任何译文"))
        val translated = Translations.english.entries.firstOrNull { it.value != it.key }
        assertNotNull("英文表必须至少有一条译文", translated)
        if (translated != null) assertEquals(translated.value, tr(translated.key))
    }

    @Test
    fun placeholdersAreReplacedByArgumentOrder() {
        AppLocale.select(AppLanguage.ENGLISH)
        // 占位替换与语言无关：英文表缺这条键时回退中文模板，仍按参数顺序替换。
        assertEquals("a=1 b=22", tr("a={0} b={1}", 1, 22))
        assertEquals("22 then 1", tr("{1} then {0}", 1, 22))
        // 多位数字下标按参数位置取值（{10} 即第 11 个参数）。
        assertEquals("第 10 项", tr("第 {10} 项", 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
    }

    @Test
    fun unknownOrMalformedPlaceholdersStayAsWritten() {
        AppLocale.reset()
        assertEquals("{2}", tr("{2}", 1))
        assertEquals("{x}", tr("{x}", 1))
        assertEquals("{} 与 { 0 }", tr("{} 与 { 0 }", 1))
        assertEquals("没有占位", tr("没有占位", 1))
        assertEquals("值 {0}", tr("值 {0}"))
    }

    @Test
    fun everyEnglishEntryKeepsItsPlaceholdersAndIsNotBlank() {
        val placeholders = Regex("""\{\d+\}""")
        val problems = Translations.english.entries.mapNotNull { (key, value) ->
            when {
                value.isBlank() -> "空白译文：$key"
                placeholders.findAll(key).map { it.value }.toList().sorted() !=
                    placeholders.findAll(value).map { it.value }.toList().sorted() -> "占位不一致：$key"
                else -> null
            }
        }
        assertTrue("英文表问题：" + problems.take(10).joinToString("；"), problems.isEmpty())
    }

    @Test
    fun everySourceLiteralHasAnEnglishTranslation() {
        val root = sourceRoot()
        assertNotNull("找不到 src/main/java/dev/agentwechat/litetalk", root)
        val keys = sourceKeys(root!!)
        assertTrue("源码里应当有 tr(\"…\") 字面量", keys.isNotEmpty())
        val missing = keys.filter { it !in Translations.english }
        assertTrue(
            "缺少英文译文（共 " + missing.size + " 条）：" + missing.take(10).joinToString("；"),
            missing.isEmpty(),
        )
    }

    private fun sourceKeys(root: File): Set<String> {
        val call = Regex("""(?<![A-Za-z0-9_])tr\(\s*"((?:[^"\\]|\\.)*)"""")
        val keys = LinkedHashSet<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            call.findAll(text).forEach { keys.add(decode(it.groupValues[1])) }
        }
        return keys
    }

    /** 从单测工作目录向上找到 `src/main/java/dev/agentwechat/litetalk`。 */
    private fun sourceRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "src/main/java/dev/agentwechat/litetalk")
            if (candidate.isDirectory) return candidate
            dir = dir.parentFile
        }
        return null
    }

    /** 与 Kotlin 编译器一致的字面量解码（\n \t \r \" \\ \$ \uXXXX）。 */
    private fun decode(literal: String): String {
        if (!literal.contains('\\')) return literal
        val out = StringBuilder(literal.length)
        var i = 0
        while (i < literal.length) {
            val c = literal[i]
            if (c != '\\' || i + 1 >= literal.length) {
                out.append(c)
                i++
                continue
            }
            when (val next = literal[i + 1]) {
                'n' -> { out.append('\n'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                '"', '\\', '$' -> { out.append(next); i += 2 }
                'u' -> {
                    val hex = literal.substring(i + 2, minOf(i + 6, literal.length))
                    val code = hex.toIntOrNull(16)
                    if (code != null) {
                        out.append(code.toChar())
                        i += 2 + hex.length
                    } else {
                        out.append(c)
                        i++
                    }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
