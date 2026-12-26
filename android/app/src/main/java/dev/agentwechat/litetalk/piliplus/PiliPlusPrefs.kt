package dev.agentwechat.litetalk.piliplus

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * PiliPlus 的本地偏好（SharedPreferences「piliplus」）。
 *
 * - 清晰度偏好（durl `qn`）走既有字段；
 * - 播放器 / 弹幕过滤设置走 [PiliSettingsCodec]，round-trip 可在纯 JVM 单测覆盖。
 */
internal class PiliPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("piliplus", Context.MODE_PRIVATE)

    /**
     * 默认清晰度（qn）。与 [PiliSettingsCodec] 共用 `pili_player_default_qn` 单一键；
     * 旧 `default_qn` 仅作读取迁移，下次写入时移除旧键。
     */
    var defaultQn: Int
        get() {
            val map = prefs.all.mapValues { it.value.toString() }
            val canonical = map[PiliSettingsCodec.KEY_DEFAULT_QN]?.toIntOrNull()
            val legacy = if (prefs.contains(KEY_DEFAULT_QN)) prefs.getInt(KEY_DEFAULT_QN, 64) else null
            return PiliDefaultQnResolver.resolve(canonical, legacy)
        }
        set(value) {
            val next = playerSettings.copy(defaultQn = PiliSettingsRanges.normalizeQn(value))
            val editor = prefs.edit()
            for ((key, encoded) in PiliSettingsCodec.toMap(next)) editor.putString(key, encoded)
            editor.remove(KEY_DEFAULT_QN)
            editor.apply()
        }

    /** 播放器与弹幕过滤设置。 */
    var playerSettings: PiliPlayerSettings
        get() = PiliSettingsCodec.fromMap(prefs.all.mapValues { it.value.toString() })
        set(value) {
            val editor = prefs.edit()
            for ((key, v) in PiliSettingsCodec.toMap(value)) editor.putString(key, v)
            editor.apply()
        }

    private companion object {
        const val KEY_DEFAULT_QN = "default_qn"
    }
}

/** Compose 侧的可观察清晰度偏好，读写都会触发重组。 */
@Composable
internal fun rememberPiliDefaultQn(context: Context): Pair<Int, (Int) -> Unit> {
    val prefs = remember(context) { PiliPrefs(context) }
    var qn by remember(context) { mutableStateOf(prefs.defaultQn) }
    return qn to { next: Int ->
        prefs.defaultQn = next
        qn = prefs.defaultQn
    }
}

/** Compose 侧的可观察播放器设置。 */
@Composable
internal fun rememberPiliPlayerSettings(context: Context): Pair<PiliPlayerSettings, (PiliPlayerSettings) -> Unit> {
    val prefs = remember(context) { PiliPrefs(context) }
    var settings by remember(context) { mutableStateOf(prefs.playerSettings) }
    return settings to { next: PiliPlayerSettings ->
        prefs.playerSettings = next
        settings = prefs.playerSettings
    }
}

/** 清晰度档位：与设置 codec 允许的常用 durl 档位一致（1080P / 720P / 480P）。 */
internal val piliQualityChoices: List<Int> = listOf(80, 64, 32)
