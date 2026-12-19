package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * client-ui `.icon-btn` 的五档尺寸（视觉尺寸 / 图标 / 圆角）。
 *
 * 触屏命中区由 [PyDim.minTouch] 兜底，视觉尺寸可以更小。
 */
internal enum class PyIconButtonSize(val visual: Dp, val icon: Dp, val corner: Dp) {
    TwoXs(visual = 18.dp, icon = 12.dp, corner = 5.dp),
    Xs(visual = 20.dp, icon = 12.dp, corner = 5.dp),
    Sm(visual = 24.dp, icon = 14.dp, corner = 6.dp),
    Md(visual = 34.dp, icon = 18.dp, corner = 8.dp),
    Lg(visual = 40.dp, icon = 21.dp, corner = 7.dp),
}

/** 圆角形状：Rounded = client-ui 默认圆角；Circle = `.icon-btn-circle`。 */
internal enum class PyIconButtonShape { Rounded, Circle }

/**
 * 外观：
 * - [Ghost]：无底色，前景继承 [LocalContentColor]（PyTheme 里默认 `primaryText`）；
 * - [Overlay]：叠在图片/视频上的半透明底；
 * - [Surface]：卡片底 + 1dp 分隔线描边。
 */
internal enum class PyIconButtonVariant { Ghost, Overlay, Surface }

/** client-ui `.icon-btn:disabled` / `.ui-switch[aria-disabled]` 的 0.45 透明度。 */
private const val PyDisabledAlpha = 0.45f

/**
 * 图标按钮。
 *
 * - [label] 必填，作为无障碍 contentDescription（client-ui 的 `aria-label`）；
 * - 命中区至少 [PyDim.minTouch]（44dp），视觉尺寸由 [size] 决定；
 * - [icon] 与 [content] 二选一，都不给时渲染一个空占位（仍可点击、仍有标签）。
 */
@Composable
internal fun PyIconButton(
    label: String,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    size: PyIconButtonSize = PyIconButtonSize.Md,
    shape: PyIconButtonShape = PyIconButtonShape.Rounded,
    variant: PyIconButtonVariant = PyIconButtonVariant.Ghost,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    content: (@Composable () -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val outline = when (shape) {
        PyIconButtonShape.Circle -> CircleShape
        PyIconButtonShape.Rounded -> RoundedCornerShape(size.corner)
    }
    val background = when (variant) {
        PyIconButtonVariant.Ghost -> Color.Transparent
        PyIconButtonVariant.Overlay ->
            if (colors.isDark) colors.groupedBackground.copy(alpha = 0.72f) else colors.primaryText.copy(alpha = 0.66f)
        PyIconButtonVariant.Surface -> colors.cardBackground
    }
    val contentColor = when (variant) {
        PyIconButtonVariant.Ghost -> LocalContentColor.current
        PyIconButtonVariant.Overlay ->
            if (colors.isDark) colors.primaryText else colors.cardBackground
        PyIconButtonVariant.Surface -> colors.primaryText
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = PyDim.minTouch, minHeight = PyDim.minTouch)
            .clip(outline)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                if (!enabled) disabled()
            }
            .alpha(if (enabled) 1f else PyDisabledAlpha),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(size.visual)
                .clip(outline)
                .background(background)
                .then(
                    if (variant == PyIconButtonVariant.Surface) {
                        Modifier.border(PyPrimitiveDim.hairline, colors.separator, outline)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            CompositionLocalProvider(LocalContentColor provides contentColor) {
                when {
                    content != null -> content()
                    icon != null -> Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(size.icon),
                    )
                    else -> Unit
                }
            }
        }
    }
}
