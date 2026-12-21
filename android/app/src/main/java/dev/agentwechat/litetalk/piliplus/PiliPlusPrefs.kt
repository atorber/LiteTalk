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
 * 目前只持久化视频清晰度偏好（durl `qn`，本批只提供 64 / 32 两档，与 iOS 默认值一致）。
 */
internal class PiliPrefs(context: Context) {

    private val prefs = context.getSharedPreferences("piliplus", Context.MODE_PRIVATE)

    /** 默认清晰度（qn）。仅 64 / 32 两档，非法值回落 64。 */
    var defaultQn: Int
        get() = prefs.getInt(KEY_DEFAULT_QN, 64).let { if (it == 32) 32 else 64 }
        set(value) {
            prefs.edit().putInt(KEY_DEFAULT_QN, if (value == 32) 32 else 64).apply()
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

/** 清晰度档位：本批只做 720P 与 480P（与 iOS 首批 durl 两档一致）。 */
internal val piliQualityChoices: List<Int> = listOf(64, 32)
