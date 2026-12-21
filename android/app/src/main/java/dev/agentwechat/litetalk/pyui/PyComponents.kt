package dev.agentwechat.litetalk.pyui

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr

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
    subtitle: String? = null,
    onTitleClick: (() -> Unit)? = null,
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
                    contentDescription = tr("返回"),
                    tint = colors.accent,
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 52.dp)
                .then(
                    if (onTitleClick != null) {
                        Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onTitleClick)
                            .padding(vertical = 2.dp)
                    } else {
                        Modifier
                    },
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = type.navTitle,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = type.caption2,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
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
 * 头像组件：已注入 [LocalPyAvatarLoader] 且未指定 [symbol] 时，自动从内存/磁盘缓存与
 * 低优先级网络通道加载真实微信头像；未加载完成或无头像时平滑回退为彩色首字占位。
 *
 * 底色 = tint × 0.15，圆角 = 边长 × 0.29；tint 由 [id] 稳定散列到
 * indigo / blue / orange / teal 四色之一。装饰性元素，不设 contentDescription。
 */
@Composable
internal fun PyAvatar(
    id: String,
    modifier: Modifier = Modifier,
    size: Dp = PyDim.avatar,
    symbol: ImageVector? = null,
    label: String = id,
    room: String? = null,
) {
    val colors = PyTheme.colors
    val tint = colors.avatarTint(id)
    val shape = RoundedCornerShape(size * PyDim.avatarCornerRatio)
    val loader = if (symbol == null) LocalPyAvatarLoader.current else null
    val memBitmap = remember(loader, id, room, loader?.revision) { loader?.peek(id, room) }
    var asyncBitmap by remember(loader, id, room) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(loader, id, room, loader?.epoch) {
        if (loader != null) {
            val loaded = loader.load(id, room)
            if (loaded != null) asyncBitmap = loaded
        }
    }
    val displayBitmap = memBitmap ?: asyncBitmap
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(if (displayBitmap != null) colors.groupedBackground else tint.copy(alpha = 0.15f))
            .border(
                width = 0.5.dp,
                color = if (displayBitmap != null) colors.separator else tint.copy(alpha = 0.24f),
                shape = shape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (symbol != null) {
            Icon(
                imageVector = symbol,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(size * 0.38f),
            )
        } else if (displayBitmap != null) {
            Image(
                bitmap = displayBitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                text = avatarInitial(label.ifBlank { id }),
                style = PyTheme.type.headline,
                color = tint,
                fontSize = (size.value * 0.42f).sp,
                maxLines = 1,
            )
        }
    }
}

/**
 * 未读标记：未静音时用语义未读色胶囊（> 99 显示 "99+"）；免打扰时降级为小圆点。
 * count <= 0 时不渲染。两种形态均提供读屏描述。
 */
@Composable
internal fun PyUnreadBadge(
    count: Int,
    modifier: Modifier = Modifier,
    muted: Boolean = false,
) {
    if (count <= 0) return
    val colors = PyTheme.colors
    if (muted) {
        Box(
            modifier = modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(colors.tertiaryText)
                .semantics { contentDescription = tr("{0} 条未读（免打扰）", count) },
        )
        return
    }
    Text(
        text = if (count > 99) "99+" else count.toString(),
        style = PyTheme.type.unread,
        color = colors.tokenWhite,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(colors.destructive)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .semantics { contentDescription = tr("{0} 条未读", count) },
    )
}

/**
 * 统一筛选胶囊（多选/单选通用，对齐 PyTheme 语义色与 44dp 最小触控高度）。
 */
@Composable
internal fun PyFilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    role: Role = Role.Checkbox,
    badgeCount: Int = 0,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier = modifier
            .heightIn(min = 34.dp)
            .clip(shape)
            .background(if (selected) colors.accent.copy(alpha = 0.14f) else colors.cardBackground)
            .border(if (selected) 1.dp else 0.5.dp, if (selected) colors.accent else colors.separator, shape)
            .toggleable(
                value = selected,
                role = role,
                onValueChange = { onClick() },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = if (selected) PyTheme.type.footnote.copy(fontWeight = FontWeight.Medium) else PyTheme.type.footnote,
            color = if (selected) colors.accent else colors.secondaryText,
            maxLines = 1,
        )
        if (badgeCount > 0) {
            Text(
                text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                style = PyTheme.type.caption2.copy(fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
                color = if (selected) colors.accentContentColor() else colors.tokenWhite,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(if (selected) colors.accent else colors.destructive)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
    }
}

/**
 * 分段控件（iOS UISegmentedControl 风格）：用于外观、字号等互斥选项，压缩垂直空间。
 */
@Composable
internal fun PySegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val trackShape = RoundedCornerShape(10.dp)
    val thumbShape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .selectableGroup()
            .clip(trackShape)
            .background(colors.groupedBackground)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEachIndexed { index, option ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp)
                    .clip(thumbShape)
                    .then(
                        if (selected) {
                            Modifier
                                .background(colors.cardBackground)
                                .border(0.5.dp, colors.separator, thumbShape)
                        } else {
                            Modifier
                        },
                    )
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = option,
                    style = if (selected) {
                        PyTheme.type.footnote.copy(fontWeight = FontWeight.SemiBold)
                    } else {
                        PyTheme.type.footnote
                    },
                    color = if (selected) colors.primaryText else colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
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
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(PyDim.composerCorner))
            .background(colors.cardBackground)
            .padding(start = 10.dp, end = 2.dp),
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
                    .size(PyDim.minTouch)
                    .clip(RoundedCornerShape(percent = 50))
                    .clickable { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.close,
                    contentDescription = tr("清除"),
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

/**
 * 头像文字：剥离内部 ID 常见前后缀后，2～4 个纯中文姓名取末字（避免满屏同姓），
 * 其余取首个字符大写；空串返回 "?"。
 */
internal fun avatarInitial(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "?"
    val stripped = trimmed
        .removePrefix("wxid_")
        .removePrefix("gh_")
        .removeSuffix("@chatroom")
        .removeSuffix("@im.chatroom")
        .removeSuffix("@openim")
        .removeSuffix("@qy_g")
        .trim()
    val display = stripped.ifEmpty { trimmed }
    val groupSuffixes = setOf('群', '组', '部', '号', '室')
    if (display.length in 2..4 &&
        display.all { it in '\u4E00'..'\u9FFF' } &&
        display.last() !in groupSuffixes
    ) {
        return display.last().toString()
    }
    return String(Character.toChars(display.codePointAt(0))).uppercase()
}