package dev.agentwechat.litetalk.piliplus

import java.util.Locale

/**
 * 播放器与弹幕设置快照（纯数据）以及「设置 ↔ 字符串映射」的编解码。
 *
 * 持久化层（旧子系统 `PiliPlusApi` 的 SharedPreferences、新子系统 `PiliPrefs`）
 * 都委托同一个 [PiliSettingsCodec]，因此 round-trip 行为可在纯 JVM 单测里断言。
 * 与 iOS `PiliSettingsSnapshot` 对齐的缺省值见各字段默认。
 */

internal data class PiliPlayerSettings(
    val gestureEnabled: Boolean = true,
    val defaultQn: Int = 80,
    val dataSaver: Boolean = false,
    val danmakuEnabled: Boolean = true,
    val danmakuOpacity: Float = 0.9f,
    val danmakuFontScale: Float = 1.0f,
    val danmakuSpeed: Float = 6.5f,
    val filterKeywords: List<String> = emptyList(),
    val blockScroll: Boolean = false,
    val blockTop: Boolean = false,
    val blockBottom: Boolean = false,
    val blockAdvanced: Boolean = false,
    val blockGuest: Boolean = false,
) {
    val filterRules: PiliDanmakuFilterRules
        get() = PiliDanmakuFilterRules(
            blockedKeywords = filterKeywords,
            blockScroll = blockScroll,
            blockTop = blockTop,
            blockBottom = blockBottom,
            blockAdvanced = blockAdvanced,
            blockGuest = blockGuest,
        )

    fun withFilterRules(rules: PiliDanmakuFilterRules): PiliPlayerSettings = copy(
        filterKeywords = rules.blockedKeywords,
        blockScroll = rules.blockScroll,
        blockTop = rules.blockTop,
        blockBottom = rules.blockBottom,
        blockAdvanced = rules.blockAdvanced,
        blockGuest = rules.blockGuest,
    )
}

/** 范围约束常量，编解码时对越界值做收敛（与 iOS clamp 一致）。 */
internal object PiliSettingsRanges {
    const val OPACITY_MIN = 0.25f
    const val OPACITY_MAX = 1.0f
    const val FONT_SCALE_MIN = 0.75f
    const val FONT_SCALE_MAX = 1.4f
    const val SPEED_MIN = 3.0f
    const val SPEED_MAX = 10.0f

    /** 允许的 durl 清晰度档位；非法值回落 80。 */
    val VALID_QN = setOf(16, 32, 64, 80, 112, 116, 120)

    fun clampOpacity(v: Float): Float = v.coerceIn(OPACITY_MIN, OPACITY_MAX)
    fun clampFontScale(v: Float): Float = v.coerceIn(FONT_SCALE_MIN, FONT_SCALE_MAX)
    fun clampSpeed(v: Float): Float = v.coerceIn(SPEED_MIN, SPEED_MAX)
    fun normalizeQn(qn: Int): Int = if (qn in VALID_QN) qn else 80
}

internal object PiliSettingsCodec {

    private const val KEY_GESTURE = "pili_player_gesture"
    internal const val KEY_DEFAULT_QN = "pili_player_default_qn"
    private const val KEY_DATA_SAVER = "pili_player_data_saver"
    private const val KEY_DANMAKU_ENABLED = "pili_player_danmaku_enabled"
    private const val KEY_DANMAKU_OPACITY = "pili_player_danmaku_opacity"
    private const val KEY_DANMAKU_FONT = "pili_player_danmaku_font_scale"
    private const val KEY_DANMAKU_SPEED = "pili_player_danmaku_speed"
    private const val KEY_FILTER_KEYWORDS = "pili_player_filter_keywords"
    private const val KEY_BLOCK_SCROLL = "pili_player_block_scroll"
    private const val KEY_BLOCK_TOP = "pili_player_block_top"
    private const val KEY_BLOCK_BOTTOM = "pili_player_block_bottom"
    private const val KEY_BLOCK_ADVANCED = "pili_player_block_advanced"
    private const val KEY_BLOCK_GUEST = "pili_player_block_guest"

    fun toMap(settings: PiliPlayerSettings): Map<String, String> = linkedMapOf(
        KEY_GESTURE to settings.gestureEnabled.toString(),
        KEY_DEFAULT_QN to settings.defaultQn.toString(),
        KEY_DATA_SAVER to settings.dataSaver.toString(),
        KEY_DANMAKU_ENABLED to settings.danmakuEnabled.toString(),
        KEY_DANMAKU_OPACITY to settings.danmakuOpacity.toStableString(),
        KEY_DANMAKU_FONT to settings.danmakuFontScale.toStableString(),
        KEY_DANMAKU_SPEED to settings.danmakuSpeed.toStableString(),
        KEY_FILTER_KEYWORDS to settings.filterKeywords.joinToString("\n"),
        KEY_BLOCK_SCROLL to settings.blockScroll.toString(),
        KEY_BLOCK_TOP to settings.blockTop.toString(),
        KEY_BLOCK_BOTTOM to settings.blockBottom.toString(),
        KEY_BLOCK_ADVANCED to settings.blockAdvanced.toString(),
        KEY_BLOCK_GUEST to settings.blockGuest.toString(),
    )

    fun fromMap(map: Map<String, String>): PiliPlayerSettings {
        val keywords = (map[KEY_FILTER_KEYWORDS] ?: "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return PiliPlayerSettings(
            gestureEnabled = booleanOr(map[KEY_GESTURE], true),
            defaultQn = PiliSettingsRanges.normalizeQn(intOr(map[KEY_DEFAULT_QN], 80)),
            dataSaver = booleanOr(map[KEY_DATA_SAVER], false),
            danmakuEnabled = booleanOr(map[KEY_DANMAKU_ENABLED], true),
            danmakuOpacity = PiliSettingsRanges.clampOpacity(floatOr(map[KEY_DANMAKU_OPACITY], 0.9f)),
            danmakuFontScale = PiliSettingsRanges.clampFontScale(floatOr(map[KEY_DANMAKU_FONT], 1.0f)),
            danmakuSpeed = PiliSettingsRanges.clampSpeed(floatOr(map[KEY_DANMAKU_SPEED], 6.5f)),
            filterKeywords = keywords,
            blockScroll = booleanOr(map[KEY_BLOCK_SCROLL], false),
            blockTop = booleanOr(map[KEY_BLOCK_TOP], false),
            blockBottom = booleanOr(map[KEY_BLOCK_BOTTOM], false),
            blockAdvanced = booleanOr(map[KEY_BLOCK_ADVANCED], false),
            blockGuest = booleanOr(map[KEY_BLOCK_GUEST], false),
        )
    }

    private fun booleanOr(raw: String?, default: Boolean): Boolean = when (raw) {
        "true" -> true
        "false" -> false
        else -> default
    }

    private fun intOr(raw: String?, default: Int): Int = raw?.toIntOrNull() ?: default

    private fun floatOr(raw: String?, default: Float): Float = raw?.toFloatOrNull() ?: default

    /** 稳定小数串（避免科学计数法），供编解码 round-trip 比对。 */
    private fun Float.toStableString(): String = String.format(Locale.US, "%.6f", this).trimEnd('0').trimEnd('.')
}

/**
 * Single source of truth for the new PiliPlus default quality: canonical
 * `pili_player_default_qn` (codec range 16..120) wins over the legacy
 * `default_qn` value, which is migrated on the next write. Missing values fall
 * back to the codec default 80.
 */
internal object PiliDefaultQnResolver {
    fun resolve(canonicalQn: Int?, legacyQn: Int?): Int =
        canonicalQn?.let { PiliSettingsRanges.normalizeQn(it) }
            ?: legacyQn?.let { PiliSettingsRanges.normalizeQn(it) }
            ?: PiliSettingsRanges.normalizeQn(80)
}
