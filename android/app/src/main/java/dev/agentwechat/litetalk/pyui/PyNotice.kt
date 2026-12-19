package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight

/**
 * 提示语气（client-ui `Notice` 的 tone）。
 *
 * client-ui 只有 neutral / error 两种底色；这里按 iOS 语义补齐四种，前景色一律取
 * [PyTheme.colors]，用图标 tint 与底色区分语气，不写死色值。
 */
internal enum class PyNoticeTone { Info, Success, Warning, Error }

/**
 * 提示条里的操作按钮。
 *
 * 注意：这是一个**数据类**（client-ui 的 `NoticeAction` 是组件），因为 [PyNotice] 的签名是
 * `action: PyNoticeAction?`；需要自定义外观时用 [PyNoticeActionButton]。
 */
internal data class PyNoticeAction(
    val text: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
)

/** 提示标题（client-ui `NoticeTitle`）：12sp SemiBold，继承容器前景色。 */
@Composable
internal fun PyNoticeTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.caption.copy(fontWeight = FontWeight.SemiBold),
        color = LocalContentColor.current,
        modifier = modifier,
    )
}

/** 提示正文（client-ui `NoticeDescription`）：12sp，次要文字色。 */
@Composable
internal fun PyNoticeDescription(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.caption,
        color = PyTheme.colors.secondaryText,
        modifier = modifier,
    )
}

/** 提示条操作按钮（client-ui `.notice-action > button`）。 */
@Composable
internal fun PyNoticeActionButton(
    action: PyNoticeAction,
    tone: PyNoticeTone = PyNoticeTone.Info,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(PyPrimitiveDim.noticeActionCorner)
    val borderColor = if (tone == PyNoticeTone.Error) {
        colors.destructive.copy(alpha = 0.4f)
    } else {
        colors.separator
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.cardBackground)
            .border(PyPrimitiveDim.hairline, borderColor, shape)
            .clickable(enabled = action.enabled, role = Role.Button, onClick = action.onClick)
            .alpha(if (action.enabled) 1f else 0.6f)
            .padding(
                horizontal = PyPrimitiveDim.noticeActionPaddingHorizontal,
                vertical = PyPrimitiveDim.noticeActionPaddingVertical,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = action.text,
            style = PyTheme.type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = colors.primaryText,
        )
    }
}

@Composable
private fun ColumnScope.PyNoticeBody(
    title: String?,
    content: String?,
    children: (@Composable ColumnScope.() -> Unit)?,
) {
    if (children != null) {
        children()
    } else {
        if (!title.isNullOrEmpty()) PyNoticeTitle(title)
        if (!content.isNullOrEmpty()) PyNoticeDescription(content)
    }
}

/**
 * 提示条（client-ui `Notice`）。
 *
 * - 普通提示 `liveRegion = Polite`（client-ui `role="status"`），错误提示
 *   `liveRegion = Assertive`（client-ui `role="alert"`）；
 * - 布局对齐 client-ui 的三栏网格：图标 / 正文 / 操作；容器宽度小于
 *   [PyPrimitiveDim.noticeNarrowWidth] 时操作按钮换行到正文下方；
 * - [title] / [content] 是常用文本入口；需要自定义内容时用 [children]。
 */
@Composable
internal fun PyNotice(
    title: String? = null,
    content: String? = null,
    tone: PyNoticeTone = PyNoticeTone.Info,
    action: PyNoticeAction? = null,
    modifier: Modifier = Modifier,
    children: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val isError = tone == PyNoticeTone.Error
    val mode = if (isError) LiveRegionMode.Assertive else LiveRegionMode.Polite
    val containerColor: Color = if (isError) {
        colors.destructive.copy(alpha = 0.10f)
    } else {
        colors.cardBackground
    }
    val borderColor: Color = if (isError) {
        colors.destructive.copy(alpha = 0.32f)
    } else {
        colors.separator
    }
    val iconName = when (tone) {
        PyNoticeTone.Info -> "info"
        PyNoticeTone.Success -> "success"
        PyNoticeTone.Warning -> "warning"
        PyNoticeTone.Error -> "error"
    }
    val iconColor: Color = when (tone) {
        PyNoticeTone.Info -> colors.secondaryText
        PyNoticeTone.Success -> colors.accent
        PyNoticeTone.Warning -> colors.warning
        PyNoticeTone.Error -> colors.destructive
    }
    val shape = RoundedCornerShape(PyPrimitiveDim.noticeCorner)
    CompositionLocalProvider(LocalContentColor provides colors.primaryText) {
        BoxWithConstraints(
            modifier = modifier
                .semantics(mergeDescendants = true) { liveRegion = mode }
                .clip(shape)
                .background(containerColor)
                .border(PyPrimitiveDim.hairline, borderColor, shape)
                .padding(
                    horizontal = PyPrimitiveDim.noticePaddingHorizontal,
                    vertical = PyPrimitiveDim.noticePaddingVertical,
                ),
        ) {
            val narrow = maxWidth < PyPrimitiveDim.noticeNarrowWidth
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(PyPrimitiveDim.noticeRowGap)) {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.noticeGap),
                ) {
                    Icon(
                        imageVector = PyIconRegistry.get(iconName) ?: PyIconRegistry.fallback,
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(PyPrimitiveDim.noticeIcon),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(PyPrimitiveDim.noticeRowGap),
                    ) {
                        PyNoticeBody(title = title, content = content, children = children)
                    }
                }
                if (action != null) {
                    Box(
                        modifier = Modifier.padding(
                            start = PyPrimitiveDim.noticeIcon + PyPrimitiveDim.noticeGap,
                            top = PyPrimitiveDim.noticeActionNarrowGap,
                        ),
                    ) {
                        PyNoticeActionButton(action = action, tone = tone)
                    }
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.noticeGap),
            ) {
                Icon(
                    imageVector = PyIconRegistry.get(iconName) ?: PyIconRegistry.fallback,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(PyPrimitiveDim.noticeIcon),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(PyPrimitiveDim.noticeRowGap),
                ) {
                    PyNoticeBody(title = title, content = content, children = children)
                }
                if (action != null) {
                    Box(modifier = Modifier.align(Alignment.CenterVertically)) {
                        PyNoticeActionButton(action = action, tone = tone)
                    }
                }
            }
        }
        }
    }
}

/**
 * 错误提示（client-ui `ErrorNotice` / `.connection-error`）。
 *
 * `liveRegion = Assertive`（client-ui `role="alert"`），比 [PyNotice] 更紧凑的一行布局。
 */
@Composable
internal fun PyErrorNotice(
    text: String,
    modifier: Modifier = Modifier,
    action: PyNoticeAction? = null,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(PyPrimitiveDim.errorNoticeCorner)
    Row(
        modifier = modifier
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive }
            .clip(shape)
            .background(colors.destructive.copy(alpha = 0.10f))
            .border(PyPrimitiveDim.hairline, colors.destructive.copy(alpha = 0.32f), shape)
            .padding(
                horizontal = PyPrimitiveDim.errorNoticePaddingHorizontal,
                vertical = PyPrimitiveDim.errorNoticePaddingVertical,
            ),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(PyPrimitiveDim.errorNoticeGap),
    ) {
        Icon(
            imageVector = PyIconRegistry.get("help") ?: PyIconRegistry.fallback,
            contentDescription = null,
            tint = colors.destructive,
            modifier = Modifier.size(PyPrimitiveDim.errorNoticeIcon),
        )
        Text(
            text = text,
            style = PyTheme.type.caption,
            color = colors.primaryText,
            modifier = Modifier.weight(1f),
        )
        if (action != null) {
            PyNoticeActionButton(action = action, tone = PyNoticeTone.Error)
        }
    }
}
