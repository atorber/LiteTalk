package dev.agentwechat.litetalk.pyui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import dev.agentwechat.litetalk.i18n.tr

/** 开关配色：Default = accent；Destructive = 破坏性操作（client-ui `.ui-switch-destructive`）。 */
internal enum class PySwitchTone { Default, Destructive }

/** client-ui `.ui-switch.is-unknown` 的 0.65 透明度。 */
private const val PySwitchUnknownAlpha = 0.65f

/** client-ui 关闭态 / 禁用态的 0.45 透明度。 */
private const val PySwitchDisabledAlpha = 0.45f

private fun pySwitchStateText(unknown: Boolean, checked: Boolean, loading: Boolean): String = when {
    unknown -> tr("未知")
    checked && loading -> tr("已开启，加载中")
    checked -> tr("已开启")
    loading -> tr("已关闭，加载中")
    else -> tr("已关闭")
}

/**
 * 开关（client-ui `.ui-switch`）。
 *
 * - 轨道 34×20dp，滑块 14dp，命中区至少 [PyDim.minTouch]；
 * - [unknown] 时不暴露 switch 语义（无 role、无 toggleable 状态），只显示「−」；
 * - [loading] 时不可点，并在轨道左侧显示 xs 档 [PySpinner]；
 * - [label] 作为 contentDescription。
 *
 * [animationsEnabled] 与 [PySpinner] / [PyProgressRing] 一致：系统关闭动画时轨道与滑块直接跳变、
 * loading 的 spinner 退化为静态圆环；测试里传 false 可以拿到一个完全静止的开关。
 */
@Composable
internal fun PySwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tone: PySwitchTone = PySwitchTone.Default,
    unknown: Boolean = false,
    loading: Boolean = false,
    label: String? = null,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    animationsEnabled: Boolean = rememberPyAnimationsEnabled(),
) {
    val colors = PyTheme.colors
    val interactive = enabled && !loading && !unknown
    val onColor = when (tone) {
        PySwitchTone.Default -> colors.accent
        PySwitchTone.Destructive -> colors.destructive
    }
    val trackTarget = when {
        unknown -> colors.separator
        checked -> onColor
        else -> colors.separator
    }
    val thumbTarget = when {
        checked && tone == PySwitchTone.Default -> colors.accentContentColor()
        else -> colors.tokenWhite
    }
    val stateText = pySwitchStateText(unknown = unknown, checked = checked, loading = loading)
    val controlAlpha = when {
        !enabled -> PySwitchDisabledAlpha
        unknown -> PySwitchUnknownAlpha
        else -> 1f
    }
    val trackColor by animateColorAsState(
        targetValue = trackTarget,
        animationSpec = if (animationsEnabled) tween(PySwitchTransitionMillis) else snap(),
        label = "PySwitchTrack",
    )
    val thumbColor by animateColorAsState(
        targetValue = thumbTarget,
        animationSpec = if (animationsEnabled) tween(PySwitchTransitionMillis) else snap(),
        label = "PySwitchThumbColor",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) {
            PyPrimitiveDim.switchTrackWidth - PyPrimitiveDim.switchThumb - PyPrimitiveDim.switchTrackPadding
        } else {
            PyPrimitiveDim.switchTrackPadding
        },
        animationSpec = if (animationsEnabled) tween(PySwitchTransitionMillis) else snap(),
        label = "PySwitchThumbOffset",
    )
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = PyDim.minTouch, minHeight = PyDim.minTouch)
            .then(
                if (unknown) {
                    Modifier.semantics(mergeDescendants = true) {
                        if (label != null) contentDescription = label
                        stateDescription = stateText
                    }
                } else {
                    Modifier
                        .toggleable(
                            value = checked,
                            enabled = interactive,
                            role = Role.Switch,
                            onValueChange = onCheckedChange,
                        )
                        .semantics(mergeDescendants = true) {
                            if (label != null) contentDescription = label
                            stateDescription = stateText
                            if (!enabled || loading) disabled()
                        }
                },
            )
            .alpha(controlAlpha),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.switchGap),
        ) {
            if (loading) {
                PySpinner(
                    size = PySpinnerSize.Xs,
                    tone = PySpinnerTone.Current,
                    animationsEnabled = animationsEnabled,
                )
            }
            Box(
                modifier = Modifier
                    .size(
                        width = PyPrimitiveDim.switchTrackWidth,
                        height = PyPrimitiveDim.switchTrackHeight,
                    )
                    .clip(CircleShape)
                    .background(trackColor),
                contentAlignment = if (unknown) Alignment.Center else Alignment.CenterStart,
            ) {
                if (unknown) {
                    Text(
                        text = "−",
                        style = PyTheme.type.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.secondaryText,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .offset(x = thumbOffset)
                            .size(PyPrimitiveDim.switchThumb)
                            .clip(CircleShape)
                            .background(thumbColor),
                    )
                }
            }
        }
    }
}
