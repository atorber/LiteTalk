package dev.agentwechat.litetalk.i18n

import androidx.compose.runtime.mutableStateOf
import java.util.Locale

/*
 * 界面语言：跟随系统 / 简体中文 / English，与 iOS 的 Localizable.xcstrings 同一语义，
 * 中文源文即键名。[tr] 在组合内读取 [AppLocale] 的快照状态，切换语言时整棵树重组；
 * 宿主单测从不调用 [AppLocale.select]，因此始终得到中文原文。
 */
internal enum class AppLanguage(val value: String, private val rawTitle: String) {
    SYSTEM("system", "跟随系统"),
    CHINESE("zh", "简体中文"),
    ENGLISH("en", "English");

    /** 语言名本身也随所选语言变化（枚举常量只初始化一次，不能缓存译文）。 */
    val title: String get() = tr(rawTitle)

    companion object {
        fun of(value: String?): AppLanguage = entries.firstOrNull { it.value == value } ?: SYSTEM
    }
}

internal object AppLocale {
    private val selected = mutableStateOf<AppLanguage?>(null)

    /** 当前选择；null 表示尚未从偏好读取，此时一律按中文显示。 */
    fun current(): AppLanguage? = selected.value

    fun select(language: AppLanguage) {
        selected.value = language
    }

    /** 回到「尚未选择」状态（仅宿主单测使用：还原成一律中文）。 */
    fun reset() {
        selected.value = null
    }

    fun chinese(): Boolean = when (val language = selected.value ?: return true) {
        AppLanguage.CHINESE -> true
        AppLanguage.ENGLISH -> false
        AppLanguage.SYSTEM -> Locale.getDefault().language.startsWith("zh")
    }
}

internal object Translations {
    /** 中文键 → 英文；缺键时回退到中文原文。由脚本生成，不要手改键名。 */
    val english: Map<String, String> = buildMap {
        putAll(EnglishStrings.entries)
    }
}

/** 以中文源文为键取当前语言文案；模板用 {0} {1} 占位，按参数顺序替换。 */
internal fun tr(template: String, vararg args: Any?): String {
    val resolved = if (AppLocale.chinese()) template else Translations.english[template] ?: template
    if (args.isEmpty() || resolved.indexOf('{') < 0) return resolved
    return formatTemplate(resolved, args)
}

private fun formatTemplate(template: String, args: Array<out Any?>): String {
    val out = StringBuilder(template.length + 16)
    var i = 0
    while (i < template.length) {
        val c = template[i]
        if (c == '{' && i + 2 < template.length && template[i + 1].isDigit()) {
            var j = i + 1
            while (j < template.length && template[j].isDigit()) j++
            if (j < template.length && template[j] == '}') {
                val index = template.substring(i + 1, j).toIntOrNull()
                if (index != null && index < args.size) {
                    out.append(args[index])
                    i = j + 1
                    continue
                }
            }
        }
        out.append(c)
        i++
    }
    return out.toString()
}
