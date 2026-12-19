package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 通用 iOS 风格组件。
 *
 * 约定（波 2 各页面必须遵守，详见 docs/android/COMPONENT_CONVENTIONS.md）：
 * - 横向留白：[PyLargeTitle] / [PyEmptyState] 自带 `PyDim.pagePadding`，页面顶层 Column
 *   不要再加横向 padding；[PyInlineTopBar] 自带左右 4dp；[PySectionHeader] 只带下留白 6dp。
 * - 颜色一律通过 `PyTheme.colors` 取，不要在页面里写死色值。
 * - 这些组件都是纯展示，不含业务状态；点击回调由调用方给。
 */

/**
 * iOS 大标题（34sp SemiBold），可选副标题（footnote / secondary）。
 *
 * 自带左右 [PyDim.pagePadding] 与上下留白，[actions] 右对齐（图标按钮传 [Icon]）。
 */
@Composable
internal fun PyLargeTitle(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PyDim.pagePadding)
            .padding(top = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = type.largeTitle,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}

/**
 * iOS 内联导航栏：高约 44dp，返回图标贴左（tint = accent，点击区 44dp），
 * 标题居中单行省略，[actions] 贴右。
 */
@Composable
internal fun PyInlineTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(horizontal = 4.dp),
    ) {
        if (onBack != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(PyDim.minTouch)
                    .clip(RoundedCornerShape(percent = 50))
                    .clickable { onBack() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.back,
                    contentDescription = "返回",
                    tint = colors.accent,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Text(
            text = title,
            style = type.navTitle,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 52.dp),
        )
        Row(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .heightIn(min = PyDim.minTouch),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = actions,
        )
    }
}

/**
 * 占位头像（无网络头像时使用）。
 *
 * 底色 = tint × 0.14，圆角 = 边长 × 0.29；tint 由 [id] 稳定散列到
 * indigo / blue / orange / teal 四色之一。传 [symbol] 显示图标，
 * 否则显示 [id] 首个字符（大写）。装饰性元素，不设 contentDescription。
 */
@Composable
internal fun PyAvatar(
    id: String,
    modifier: Modifier = Modifier,
    size: Dp = PyDim.avatar,
    symbol: ImageVector? = null,
) {
    val colors = PyTheme.colors
    val tint = colors.avatarTint(id)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * PyDim.avatarCornerRatio))
            .background(tint.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        if (symbol != null) {
            Icon(
                imageVector = symbol,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.38f),
            )
        } else {
            Text(
                text = avatarInitial(id),
                style = PyTheme.type.headline,
                color = tint,
                fontSize = (size.value * 0.42f).sp,
                maxLines = 1,
            )
        }
    }
}

/**
 * 未读胶囊：iOS 的 `.teal.opacity(0.23)` 底 + primary 字，caption2 bold，
 * 横 7 纵 3，超过 99 显示 "99+"。count <= 0 时不渲染。
 */
@Composable
internal fun PyUnreadBadge(count: Int, modifier: Modifier = Modifier) {
    if (count <= 0) return
    val colors = PyTheme.colors
    Text(
        text = if (count > 99) "99+" else count.toString(),
        style = PyTheme.type.unread,
        color = colors.onUnreadBadge,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(colors.unreadBadge)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

/**
 * 搜索框：胶囊、cardBackground 底、左侧搜索图标、单行，最小高度 36dp；
 * 键盘的“搜索”键触发 [onSubmit]。有内容时右侧出现清除按钮。
 */
@Composable
internal fun PySearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onSubmit: () -> Unit = {},
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(PyDim.composerCorner))
            .background(colors.cardBackground)
            .padding(start = 10.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = PyIcons.search,
            contentDescription = null,
            tint = colors.secondaryText,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.size(6.dp))
        Box(Modifier.weight(1f)) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth(),
                textStyle = type.body.copy(color = colors.primaryText),
                singleLine = true,
                cursorBrush = SolidColor(colors.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                decorationBox = { innerTextField ->
                    Box(Modifier.fillMaxWidth()) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                style = type.body,
                                color = colors.secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
        }
        if (value.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .clickable { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.close,
                    contentDescription = "清除",
                    tint = colors.secondaryText,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/**
 * iOS ContentUnavailableView 的空状态：居中大图标（44dp，secondary）、
 * headline 标题、footnote 说明，内容最大宽度 320dp，整体上下留白 32dp。
 */
@Composable
internal fun PyEmptyState(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    description: String? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = PyDim.pagePadding, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.secondaryText,
            modifier = Modifier.size(44.dp),
        )
        Text(
            text = title,
            style = type.headline,
            color = colors.primaryText,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(top = 12.dp)
                .widthIn(max = 320.dp),
        )
        if (description != null) {
            Text(
                text = description,
                style = type.footnote,
                color = colors.secondaryText,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .widthIn(max = 320.dp),
            )
        }
    }
}

/**
 * 分组小标题：footnote / secondary，左对齐，下留白 6dp（不带横向 padding，
 * 由外层容器决定缩进）。
 */
@Composable
internal fun PySectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = PyTheme.colors.secondaryText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
    )
}

/**
 * 分组卡片容器：cardBackground 底 + 15dp 圆角，内边距为 0（每行自己加
 * 横向 16dp / 纵向 7dp 的 padding），行与行之间用 [PyRowDivider]。
 */
@Composable
internal fun PyGroupedCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PyDim.cardCorner))
            .background(PyTheme.colors.cardBackground),
        content = content,
    )
}

/** 行分隔线：0.5dp 高（iOS 1px hairline），separator 语义色。 */
@Composable
internal fun PyRowDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.5.dp,
        color = PyTheme.colors.separator,
    )
}

/**
 * 主按钮：accent 底、胶囊 12dp 圆角、最小高度 44dp。
 * 前景色按 accent luminance 自动选白字 / 深墨字（深色模式 mint 绿上白字对比不足）。
 */
@Composable
internal fun PyPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = PyTheme.colors
    val content = colors.accentContentColor()
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = PyDim.minTouch),
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.accent,
            contentColor = content,
            disabledContainerColor = colors.accent.copy(alpha = 0.35f),
            disabledContentColor = content.copy(alpha = 0.70f),
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = text, style = PyTheme.type.headline)
    }
}

/**
 * 次按钮：透明底、accent 文字、1dp accent 描边，最小高度 44dp。
 */
@Composable
internal fun PySecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = PyTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = PyDim.minTouch),
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.accent),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = colors.accent,
            disabledContentColor = colors.accent.copy(alpha = 0.40f),
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text(text = text, style = PyTheme.type.headline)
    }
}

/** 头像/一般身份的四色 tint：同一 id 永远同一色（iOS Avatar 的 tint 1/2/3/其它）。 */
internal fun PyColors.avatarTint(id: String): Color {
    var hash = 1125899906842597L
    for (char in id) {
        hash = 31L * hash + char.code
    }
    val slot = (((hash % 4L) + 4L) % 4L).toInt()
    return when (slot) {
        0 -> tintIndigo
        1 -> tintBlue
        2 -> tintOrange
        else -> tintTeal
    }
}

/** 头像文字：取 id 首个字符并大写；空串返回 "?"。 */
internal fun avatarInitial(id: String): String {
    val trimmed = id.trim()
    if (trimmed.isEmpty()) {
        return "?"
    }
    return String(Character.toChars(trimmed.codePointAt(0))).uppercase()
}