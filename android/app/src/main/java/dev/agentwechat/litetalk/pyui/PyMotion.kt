package dev.agentwechat.litetalk.pyui

import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/**
 * client-ui 的过渡时长（`--transition: .2s`）。
 *
 * 新增过渡一律用这个常量，不要在组件里各自写死时长。
 */
internal const val PyTransitionMillis: Int = 200

/** client-ui `.ui-switch-track` / `.ui-switch-thumb` 的 150ms 过渡。 */
internal const val PySwitchTransitionMillis: Int = 150

/**
 * 系统是否允许动画。
 *
 * client-ui 用 `@media (prefers-reduced-motion: reduce)` 关闭循环动画；安卓对应
 * `Settings.Global.ANIMATOR_DURATION_SCALE`（系统「移除动画」/ 开发者选项里把动画缩放关掉）。
 * 读不到时按「允许动画」处理。
 */
@Composable
internal fun rememberPyAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) > 0f
        }.getOrDefault(true)
    }
}

/**
 * 全应用唯一允许的无限动画：spinner 与不定态进度环共用的 360° 旋转角度。
 *
 * - [animationsEnabled] 为 false 时不创建 InfiniteTransition，角度恒为 0（退化为静态图标）。
 * - 弧线本身由调用方绘制；不要在别处再写第二处无限动画。
 */
@Composable
internal fun rememberPySpinAngle(durationMillis: Int, animationsEnabled: Boolean): State<Float> {
    val angle: State<Float> = if (animationsEnabled) {
        val transition = rememberInfiniteTransition(label = "PySpin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = durationMillis, easing = LinearEasing),
            ),
            label = "PySpinAngle",
        )
    } else {
        remember { mutableStateOf(0f) }
    }
    return angle
}
