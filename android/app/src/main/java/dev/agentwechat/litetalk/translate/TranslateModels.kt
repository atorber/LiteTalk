package dev.agentwechat.litetalk.translate

import dev.agentwechat.litetalk.i18n.tr

/**
 * 消息翻译与 OCR 的纯 Kotlin 模型层（iOS `MessageTranslateAndOCR.swift` 的 Android 移植）。
 *
 * 语言表 / 语言偏好 / 回执模型都不依赖 android.*，可直接在宿主 JUnit 测试中运行。
 */
internal data class TranslateLanguage(val code: String, val label: String)

internal object TranslateLanguages {
    /** iOS `TranslateLanguagePreferences` 的默认目标语言，也是兜底值。 */
    const val DEFAULT_CODE = "zh_CN"

    /** 与 iOS `supportedLanguages` 相同的 18 项与顺序。 */
    val codes: List<String> = listOf(
        "zh_CN", "zh_TW", "zh_HK", "en", "id", "ms", "es", "ko", "it",
        "ja", "pt", "ru", "th", "vi", "ar", "tr", "de", "fr",
    )

    fun isSupported(code: String): Boolean = code in codes

    /** 与 iOS `displayName(for:)` 相同的语言名；未知语言码原样返回。 */
    fun label(code: String): String = when (code) {
        "zh_CN" -> tr("简体中文")
        "zh_TW" -> tr("繁體中文（臺灣）")
        "zh_HK" -> tr("繁體中文（香港）")
        "en" -> tr("English")
        "id" -> tr("Bahasa Indonesia")
        "ms" -> tr("Bahasa Melayu")
        "es" -> tr("Español")
        "ko" -> tr("한국어")
        "it" -> tr("Italiano")
        "ja" -> tr("日本語")
        "pt" -> tr("Português")
        "ru" -> tr("Pусский")
        "th" -> tr("ภาษาไทย")
        "vi" -> tr("Tiếng Việt")
        "ar" -> tr("العربية")
        "tr" -> tr("Türkçe")
        "de" -> tr("Deutsch")
        "fr" -> tr("Français")
        else -> code
    }

    fun all(): List<TranslateLanguage> = codes.map { TranslateLanguage(it, label(it)) }

    /**
     * 系统语言 tag → 目标语言。逐字对齐 iOS `effectiveLanguageCode` 的前缀判断顺序；
     * null / 空白按 iOS 的 `zh-hans` 兜底。
     */
    fun fromSystemLanguage(tag: String?): String {
        val preferred = tag?.trim()?.lowercase().orEmpty().ifEmpty { "zh-hans" }
        if (preferred.startsWith("zh-hant-hk") || preferred.startsWith("zh-hk")) return "zh_HK"
        if (preferred.startsWith("zh-hant") || preferred.startsWith("zh-tw")) return "zh_TW"
        if (preferred.startsWith("zh")) return "zh_CN"
        for (code in codes) {
            if (preferred.startsWith(code.lowercase())) return code
        }
        return DEFAULT_CODE
    }
}

/**
 * 目标语言偏好（iOS `TranslateLanguagePreferences` 去掉 SwiftUI 绑定后的纯数据形态）。
 * 默认跟随系统语言；`selectedLanguageCode` 只在「不跟随系统」时生效。
 */
internal data class TranslatePreferences(
    val followSystemLanguage: Boolean = true,
    val selectedLanguageCode: String = TranslateLanguages.DEFAULT_CODE,
) {
    /** 保存的 code 不在 18 项内时回退 zh_CN（同 iOS 加载时的校验）。 */
    val selectedOrDefault: String
        get() = selectedLanguageCode.takeIf { TranslateLanguages.isSupported(it) }
            ?: TranslateLanguages.DEFAULT_CODE

    fun effectiveLanguageCode(systemLanguageTag: String?): String =
        if (followSystemLanguage) TranslateLanguages.fromSystemLanguage(systemLanguageTag) else selectedOrDefault

    /** 语言设置入口当前摘要：跟随系统时显示「跟随系统语言」，否则显示所选语言名。 */
    fun summaryLabel(): String =
        if (followSystemLanguage) tr("跟随系统语言") else TranslateLanguages.label(selectedOrDefault)

    fun followSystem(): TranslatePreferences = copy(followSystemLanguage = true)

    /** 选中某个语言即关闭「跟随系统」；非法 code 回退 zh_CN。 */
    fun selectLanguage(code: String): TranslatePreferences = copy(
        followSystemLanguage = false,
        selectedLanguageCode = code.takeIf { TranslateLanguages.isSupported(it) }
            ?: TranslateLanguages.DEFAULT_CODE,
    )

    companion object {
        /** 从持久化值还原；缺省 follow=true，无效语言码回退 zh_CN。 */
        fun fromStorage(followSystem: Boolean?, savedCode: String?): TranslatePreferences =
            TranslatePreferences(
                followSystemLanguage = followSystem ?: true,
                selectedLanguageCode = savedCode?.takeIf { TranslateLanguages.isSupported(it) }
                    ?: TranslateLanguages.DEFAULT_CODE,
            )
    }
}

// ---- 回执模型（camelCase 字段名与 Rust / Swift payload 完全一致） ----

/** `mobileFeature.translatedText` → Rust `TranslatedTextItem`。 */
internal data class TranslatedText(
    val clientMsgId: Long = 0L,
    val translatedText: String,
    val ret: Int = 0,
    val brandWording: String? = null,
    val targetLang: String = "",
    val canReTrans: Boolean = false,
)

/** `mobileFeature.voiceTranscript` → Rust `VoiceTranscriptResult`。 */
internal data class VoiceTranscript(
    val voiceId: String = "",
    val text: String,
    val completed: Boolean = false,
    val status: Int = 0,
)

/** `mobileFeature.webTranslateH5` → Rust `WebTranslateH5Reply`。 */
internal data class WebTranslateH5Reply(
    val targets: List<String>,
    val status: Int = 0,
    val brandWording: String? = null,
    val toLang: String? = null,
) {
    /** iOS 只在 targets 中存在非空译文时当作成功（`targets.contains { !$0.isEmpty }`）。 */
    val hasTranslation: Boolean get() = targets.any { it.isNotBlank() }
}

internal data class TranslateFailure(val code: String, val message: String? = null)

internal sealed interface TranslateOutcome<out T> {
    data class Success<T>(val value: T) : TranslateOutcome<T>
    data class Failure(val failure: TranslateFailure) : TranslateOutcome<Nothing>

    companion object {
        /** 信封或必需字段缺失 / 类型不对。 */
        const val CODE_MALFORMED = "malformed"
        /** 回执 kind 不是 mobileFeature / error。 */
        const val CODE_UNEXPECTED_KIND = "unexpected_kind"
        /** 宿主回执只有 error 没有具体 code。 */
        const val CODE_UNKNOWN = "unknown"
    }
}