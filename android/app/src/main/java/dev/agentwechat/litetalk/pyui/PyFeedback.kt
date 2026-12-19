package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** client-ui `.ui-spinner` 的四档尺寸（直径 / 描边）。 */
internal enum class PySpinnerSize(val diameter: Dp, val stroke: Dp) {
    Xs(diameter = 14.dp, stroke = 1.75.dp),
    Sm(diameter = 18.dp, stroke = 2.dp),
    Md(diameter = 24.dp, stroke = 2.dp),
    Lg(diameter = 32.dp, stroke = 2.5.dp),
}

/** client-ui `tone`：current 继承前景色，accent 用强调色，light 用于深色/图片底上的白环。 */
internal enum class PySpinnerTone { Current, Accent, Light }

/** client-ui `ui-spinner-rotate 0.85s linear infinite`。 */
private const val PySpinnerDurationMillis = 850

/** client-ui 只给上边框上色：等价于 90° 的亮弧。 */
private const val PySpinnerArcSweep = 90f

/** client-ui `ui-spinner-rotate 1s linear infinite`（进度环不定态）。 */
private const val PyProgressRingDurationMillis = 1000

/** client-ui 不定态把进度钳到 25（0..100）。 */
private const val PyProgressRingIndeterminateFraction = 0.25f

/**
 * 加载指示器（client-ui `Spinner`）。
 *
 * - 这是**全应用唯一允许的无限动画**；系统关闭动画时退化为静态圆环；
 * - 带 [label] 时才设置 contentDescription + `liveRegion = Polite`（client-ui `role="status"`），
 *   不带 label 时整棵子树对读屏不可见（client-ui `aria-hidden="true"`）。
 */
@Composable
internal fun PySpinner(
    size: PySpinnerSize = PySpinnerSize.Sm,
    tone: PySpinnerTone = PySpinnerTone.Current,
    label: String? = null,
    modifier: Modifier = Modifier,
    animationsEnabled: Boolean = rememberPyAnimationsEnabled(),
) {
    val colors = PyTheme.colors
    val angle by rememberPySpinAngle(
        durationMillis = PySpinnerDurationMillis,
        animationsEnabled = animationsEnabled,
    )
    val base = when (tone) {
        PySpinnerTone.Current -> LocalContentColor.current
        PySpinnerTone.Accent -> colors.accent
        PySpinnerTone.Light -> colors.tokenWhite
    }
    val trackColor = when (tone) {
        PySpinnerTone.Current -> base.copy(alpha = 0.24f)
        PySpinnerTone.Accent -> colors.separator
        PySpinnerTone.Light -> base.copy(alpha = 0.26f)
    }
    val arcColor = when (tone) {
        PySpinnerTone.Current -> base
        PySpinnerTone.Accent -> colors.accent
        PySpinnerTone.Light -> base.copy(alpha = 0.92f)
    }
    val statusLabel = label?.trim()
    val semanticsModifier = if (statusLabel.isNullOrEmpty()) {
        Modifier.clearAndSetSemantics {}
    } else {
        Modifier.semantics {
            contentDescription = statusLabel
            liveRegion = LiveRegionMode.Polite
        }
    }
    val diameter = size.diameter
    val stroke = size.stroke
    Canvas(
        modifier = modifier
            .size(diameter)
            .then(semanticsModifier),
    ) {
        val strokePx = stroke.toPx()
        val radius = (this.size.minDimension - strokePx) / 2f
        val topLeft = Offset(this.size.width / 2f - radius, this.size.height / 2f - radius)
        val arcSize = Size(radius * 2f, radius * 2f)
        drawArc(
            color = trackColor,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx),
        )
        drawArc(
            color = arcColor,
            startAngle = -90f + angle,
            sweepAngle = PySpinnerArcSweep,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokePx),
        )
    }
}

/**
 * 进度环（client-ui `ProgressRing`）。
 *
 * - [progress] 为 null 表示不定态（25% 弧旋转）；否则按 0f..1f 解释（client-ui 是 0..100，
 *   这里用 Compose 习惯，属于有意偏差）；
 * - 24dp、描边 2.5dp；[content] 放在不随环旋转的中心槽里。
 */
@Composable
internal fun PyProgressRing(
    progress: Float? = null,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = PyPrimitiveDim.ringStroke,
    content: (@Composable () -> Unit)? = null,
    animationsEnabled: Boolean = rememberPyAnimationsEnabled(),
) {
    val colors = PyTheme.colors
    val value = progress
    val indeterminate = value == null || value.isNaN()
    val fraction = when {
        value == null || value.isNaN() -> PyProgressRingIndeterminateFraction
        else -> value.coerceIn(0f, 1f)
    }
    val angle by rememberPySpinAngle(
        durationMillis = PyProgressRingDurationMillis,
        animationsEnabled = animationsEnabled && indeterminate,
    )
    val stroke = strokeWidth
    Box(
        modifier = modifier.size(PyPrimitiveDim.ringSize),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = stroke.toPx()
            val radius = (this.size.minDimension - strokePx) / 2f
            val topLeft = Offset(this.size.width / 2f - radius, this.size.height / 2f - radius)
            val arcSize = Size(radius * 2f, radius * 2f)
            drawArc(
                color = colors.secondaryText.copy(alpha = 0.35f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Butt),
            )
            drawArc(
                color = colors.accent,
                startAngle = -90f + if (indeterminate) angle else 0f,
                sweepAngle = 360f * fraction,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Butt),
            )
        }
        if (content != null) {
            Box(
                modifier = Modifier.size(PyPrimitiveDim.ringCenterSize),
                contentAlignment = Alignment.Center,
            ) {
                content()
            }
        }
    }
}

/** client-ui `.play-badge` 的四档尺寸（角标直径 / 播放图标 / 视觉居中偏移）。 */
internal enum class PyPlayBadgeSize(val badge: Dp, val icon: Dp, val opticalOffset: Dp) {
    Xs(badge = 18.dp, icon = 10.dp, opticalOffset = 0.75.dp),
    Sm(badge = 28.dp, icon = 14.dp, opticalOffset = 1.dp),
    Md(badge = 40.dp, icon = 18.dp, opticalOffset = 1.5.dp),
    Lg(badge = 56.dp, icon = 22.dp, opticalOffset = 2.dp),
}

/**
 * 视频封面的播放角标（client-ui `PlayBadge`）。
 *
 * 纯装饰：整棵子树 `clearAndSetSemantics {}`（client-ui `aria-hidden`）；点击由外层封面负责。
 */
@Composable
internal fun PyPlayBadge(size: PyPlayBadgeSize = PyPlayBadgeSize.Md, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val background = if (colors.isDark) {
        colors.groupedBackground.copy(alpha = 0.72f)
    } else {
        colors.primaryText.copy(alpha = 0.62f)
    }
    val content = colors.tokenWhite
    Box(
        modifier = modifier
            .size(size.badge)
            .clip(CircleShape)
            .background(background)
            .border(PyPrimitiveDim.hairline, content.copy(alpha = 0.24f), CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = PyIcons.play,
            contentDescription = null,
            tint = content,
            modifier = Modifier
                .size(size.icon)
                .offset(x = size.opticalOffset),
        )
    }
}
