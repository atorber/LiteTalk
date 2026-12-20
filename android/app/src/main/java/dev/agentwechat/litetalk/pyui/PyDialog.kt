package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.agentwechat.litetalk.i18n.tr

/**
 * 对话框宽度档（client-ui `DialogSize`）。
 *
 * [maxWidth] 对应 client-ui 的 `width: min(400px, 100vw - 32px)` 里的 400；
 * [viewportMargin] 对应 `100vw - Npx` 里的 N（sm/md 32、lg 28、xl 24）。
 */
internal enum class PyDialogSize(val maxWidth: Dp, val viewportMargin: Dp) {
    Sm(maxWidth = 400.dp, viewportMargin = 32.dp),
    Md(maxWidth = 460.dp, viewportMargin = 32.dp),
    Lg(maxWidth = 600.dp, viewportMargin = 28.dp),
    Xl(maxWidth = 760.dp, viewportMargin = 24.dp),
}

/**
 * 模态标题栏（client-ui `ModalHeader`）。
 *
 * - 标题用 [PyTheme.type.navTitle]（client-ui 是 18px/650），副标题用 [PyTheme.type.footnote]（13px）；
 * - 自带关闭按钮（client-ui 32px 视觉、18px 图标、muted 色），[closeDisabled] 时按钮禁用；
 * - [title] 为空串时不渲染标题文字（给「只有关闭按钮」的标题栏用）。
 */
@Composable
internal fun PyModalHeader(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: (@Composable () -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    closeLabel: String = tr("关闭"),
    closeDisabled: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = if (subtitle == null) Alignment.CenterVertically else Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.modalHeaderGap),
    ) {
        if (leading != null) leading()
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(PyPrimitiveDim.modalHeaderSubtitleGap),
        ) {
            if (title.isNotEmpty()) {
                Text(text = title, style = PyTheme.type.navTitle, color = colors.primaryText)
            }
            if (subtitle != null) {
                Text(text = subtitle, style = PyTheme.type.footnote, color = colors.secondaryText)
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.modalHeaderActionsGap),
        ) {
            if (actions != null) actions()
            if (onClose != null) {
                CompositionLocalProvider(LocalContentColor provides colors.secondaryText) {
                    PyIconButton(
                        label = closeLabel,
                        onClick = onClose,
                        icon = PyIcons.close,
                        size = PyIconButtonSize.Md,
                        shape = PyIconButtonShape.Rounded,
                        variant = PyIconButtonVariant.Ghost,
                        enabled = !closeDisabled,
                    )
                }
            }
        }
    }
}

/**
 * 对话框（client-ui `Dialog`）。
 *
 * - 窗口用 Compose 的 [Dialog]（Material3 的 `AlertDialog` 内部也是它），不自造 window；
 * - 遮罩点击关闭：只有「按下」和「松手」都落在遮罩上才关闭，拖拽后松手不会误关
 *   （client-ui 的 `onDragOver` / `onDrop` 是 HTML5 拖放钩子，安卓没有对应概念，这里用
 *   按下/松手双判定实现同样的「拖拽松手不误关」语义）；
 * - 返回键走 [onBack]，缺省等于 [onDismiss]；[closeDisabled] 时返回键、遮罩、标题栏关闭按钮全部失效；
 * - [busy] 对应 client-ui 的 `aria-busy`：Compose 没有 busy 语义属性，这里用
 *   `stateDescription = "处理中"` 近似；
 * - [padded] 为 true 时给整张卡片加 [PyPrimitiveDim.dialogPadding] 并允许整体竖向滚动
 *   （client-ui `overflow: auto`）；为 false 时是 flush 模式，内容自己管内边距与滚动。
 */
@Composable
internal fun PyDialog(
    onDismiss: () -> Unit,
    title: String? = null,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    headerActions: (@Composable () -> Unit)? = null,
    showClose: Boolean = true,
    closeLabel: String = tr("关闭"),
    busy: Boolean = false,
    closeDisabled: Boolean = false,
    closeOnBackdrop: Boolean = true,
    onBack: (() -> Unit)? = null,
    size: PyDialogSize = PyDialogSize.Md,
    padded: Boolean = true,
    modifier: Modifier = Modifier,
    actions: (@Composable RowScope.() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val colors = PyTheme.colors
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnBack by rememberUpdatedState(onBack)
    val showHeader = title != null || subtitle != null || leading != null || headerActions != null || showClose
    val headerClose: (() -> Unit)? = if (showClose) {
        { if (!closeDisabled) currentOnDismiss() }
    } else {
        null
    }
    val shape = RoundedCornerShape(PyPrimitiveDim.dialogCorner)
    Dialog(
        onDismissRequest = { if (!closeDisabled) (currentOnBack ?: currentOnDismiss)() },
        properties = DialogProperties(
            dismissOnBackPress = !closeDisabled,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        var cardBounds by remember { mutableStateOf(Rect.Zero) }
        var scrimOrigin by remember { mutableStateOf(Offset.Zero) }
        BoxWithConstraints(modifier = modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { scrimOrigin = it.boundsInWindow().topLeft }
                    .background(colors.scrim)
                    .pointerInput(closeOnBackdrop, closeDisabled) {
                        if (!closeOnBackdrop || closeDisabled) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downOnBackdrop = !cardBounds.contains(scrimOrigin + down.position)
                            var upPosition: Offset? = null
                            var cancelled = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null) {
                                    cancelled = true
                                    break
                                }
                                if (!change.pressed) {
                                    upPosition = change.position
                                    break
                                }
                            }
                            val up = upPosition
                            val upOnBackdrop = up != null && !cardBounds.contains(scrimOrigin + up)
                            if (!cancelled && downOnBackdrop && upOnBackdrop) {
                                currentOnDismiss()
                            }
                        }
                    },
            )
            val cardWidth = minOf(size.maxWidth, maxWidth - size.viewportMargin).coerceAtLeast(0.dp)
            val cardMaxHeight = minOf(
                maxHeight * PyPrimitiveDim.dialogMaxHeightFraction,
                maxHeight - PyPrimitiveDim.dialogVerticalMargin,
            ).coerceAtLeast(0.dp)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .width(cardWidth)
                    .heightIn(max = cardMaxHeight)
                    .onGloballyPositioned { cardBounds = it.boundsInWindow() }
                    .semantics {
                        if (title != null) paneTitle = title
                        if (busy) stateDescription = tr("处理中")
                    }
                    .shadow(elevation = PyPrimitiveDim.dialogElevation, shape = shape)
                    .clip(shape)
                    .background(colors.cardBackground)
                    .border(PyPrimitiveDim.hairline, colors.separator, shape)
                    .then(
                        if (padded) Modifier.padding(PyPrimitiveDim.dialogPadding) else Modifier,
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (padded) Modifier.verticalScroll(rememberScrollState()) else Modifier,
                        ),
                ) {
                    if (showHeader) {
                        PyModalHeader(
                            title = title.orEmpty(),
                            subtitle = subtitle,
                            leading = leading,
                            actions = headerActions,
                            onClose = headerClose,
                            closeLabel = closeLabel,
                            closeDisabled = closeDisabled,
                            modifier = if (padded) {
                                Modifier.padding(bottom = PyPrimitiveDim.dialogHeaderGap)
                            } else {
                                Modifier
                            },
                        )
                    }
                    Column(modifier = Modifier.fillMaxWidth(), content = body)
                    if (actions != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (padded) {
                                        Modifier.padding(top = PyPrimitiveDim.dialogActionsGap)
                                    } else {
                                        Modifier
                                    },
                                ),
                            horizontalArrangement = Arrangement.spacedBy(
                                space = PyPrimitiveDim.dialogActionsGap,
                                alignment = Alignment.End,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            actions.invoke(this)
                        }
                    }
                }
            }
        }
    }
}
