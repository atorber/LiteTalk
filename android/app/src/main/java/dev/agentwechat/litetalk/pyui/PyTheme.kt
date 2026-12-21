package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.settings.AppAppearance
import dev.agentwechat.litetalk.settings.AppPreferences
import dev.agentwechat.litetalk.settings.observeAsState
import dev.agentwechat.litetalk.settings.rememberAppPreferences
import dev.agentwechat.litetalk.i18n.tr

/**
 * LiteTalk 安卓端的 iOS 视觉令牌（light / dark 两套）。
 *
 * 数值全部来自 iOS 端源码与 Assets.xcassets：
 * - XiaoeAccent / ChatCanvas / ChatIncoming / ChatOutgoing 直接取自 iOS 颜色资产；
 * - 其余用 iOS 系统语义色（label / secondaryLabel / separator / systemGrouped-
 *   Background 等）的 sRGB 分量为准，不做 Material 近似。
 *
 * 读取入口只有 [PyTheme.colors]，必须在 [PyTheme] 组合内使用。
 */
internal data class PyColors(
    val isDark: Boolean,
    val accent: Color,
    val chatCanvas: Color,
    val incomingBubble: Color,
    val outgoingBubble: Color,
    val onIncomingBubble: Color,
    val onOutgoingBubble: Color,
    val groupedBackground: Color,
    val cardBackground: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val tertiaryText: Color,
    val separator: Color,
    val unreadBadge: Color,
    val onUnreadBadge: Color,
    val destructive: Color,
    val warning: Color,
    val tintIndigo: Color,
    val tintBlue: Color,
    val tintOrange: Color,
    val tintTeal: Color,
)

/**
 * 设计系统入口。
 *
 * - [colors] / [dim] / [type] 只在 composable 里读取；[colors] 未包 [PyTheme] 时抛异常，
 *   避免静默取到错误的默认配色。
 * - [dim] / [type] 是纯常量，可在任何位置读取（包含非 composable 上下文）。
 */
internal object PyTheme {
    val colors: PyColors
        @Composable
        @ReadOnlyComposable
        get() = LocalPyColors.current

    val dim: PyDim
        get() = PyDim

    val type: PyType
        get() = PyType
}

/** 尺寸令牌，单位与 iOS 的 point 一一对应（Android dp）。 */
internal object PyDim {
    /** 页面左右基础留白；[PyLargeTitle] / [PyEmptyState] 自带，页面正文区自行再加。 */
    val pagePadding: Dp = 16.dp

    /** 列表行的上下内边距（iOS `.padding(.vertical, 7)`）。 */
    val rowVertical: Dp = 7.dp

    /** 会话行 HStack 间距（头像与文字之间）。 */
    val rowSpacing: Dp = 12.dp

    /** 头像默认边长（iOS 会话行 46）。 */
    val avatar: Dp = 46.dp

    /** 头像圆角与边长的比例（iOS `size * 0.29`）。 */
    val avatarCornerRatio: Float = 0.29f

    /** 聊天气泡圆角（iOS 17）。 */
    val bubbleCorner: Dp = 17.dp

    /** 聊天气泡左右内边距。 */
    val bubblePaddingHorizontal: Dp = 14.dp

    /** 聊天气泡上下内边距。 */
    val bubblePaddingVertical: Dp = 10.dp

    /** 气泡最大宽度，相对于行宽的比例。 */
    val bubbleMaxWidth: Float = 0.82f

    /** 相邻消息之间的间距。 */
    val messageSpacing: Dp = 12.dp

    /** 分组卡片圆角（iOS 预览卡片 15）。 */
    val cardCorner: Dp = 15.dp

    /** 小圆角（iOS 样例气泡 11）。 */
    val smallCorner: Dp = 11.dp

    /** 搜索框 / 输入条的胶囊圆角。 */
    val composerCorner: Dp = 20.dp

    /** 最小可点击尺寸。 */
    val minTouch: Dp = 44.dp
}

/**
 * 字号令牌，对应 iOS Dynamic Type 的固定字号（34 / 17 / 15 / 13 / 12 / 11）。
 *
 * 这里不写死颜色（`Color.Unspecified`），颜色由调用方按语义给；字号本身会随
 * [LocalDensity] 的 fontScale 缩放，从而响应 AppPreferences 的“紧凑 / 大字”。
 */
internal object PyType {
    /** 34sp SemiBold：iOS largeTitle。 */
    val largeTitle: TextStyle = pyTextStyle(34f, FontWeight.SemiBold, 41f)

    /** 17sp SemiBold：导航栏内联标题。 */
    val navTitle: TextStyle = pyTextStyle(17f, FontWeight.SemiBold, 22f)

    /** 17sp SemiBold：列表主标题 / 分组标题。 */
    val headline: TextStyle = pyTextStyle(17f, FontWeight.SemiBold, 22f)

    /** 17sp Normal：正文。 */
    val body: TextStyle = pyTextStyle(17f, FontWeight.Normal, 22f)

    /** 15sp Normal：次要正文 / 副标题。 */
    val subheadline: TextStyle = pyTextStyle(15f, FontWeight.Normal, 20f)

    /** 13sp Normal：脚注 / 说明文字。 */
    val footnote: TextStyle = pyTextStyle(13f, FontWeight.Normal, 18f)

    /** 12sp Normal：辅助说明。 */
    val caption: TextStyle = pyTextStyle(12f, FontWeight.Normal, 16f)

    /** 11sp Normal：最小字号（未读胶囊等）。 */
    val caption2: TextStyle = pyTextStyle(11f, FontWeight.Normal, 13f)

    /** 11sp Bold：未读数。 */
    val unread: TextStyle = pyTextStyle(11f, FontWeight.Bold, 13f)
}

/**
 * 把 iOS 语义色映射到 Material3 的 [ColorScheme]，让未改造的 Material3 组件
 * （AlertDialog / TextField / CircularProgressIndicator / NavigationBar / Switch …）
 * 也自动拿到 iOS 风格配色。
 *
 * 槽位映射（iOS 取值）：
 * - primary = XiaoeAccent（图标、强调、选中态）
 * - background = systemGroupedBackground，surface = secondarySystemGroupedBackground
 * - surfaceContainerHigh = 对话框底色（浅色纯白 / 深色卡片灰）
 * - surfaceContainerHighest = 填充式输入框底色（iOS systemGray6）
 * - outline = separator 不透明化（outlined 输入框描边）
 * - error = systemRed，tertiary = systemTeal
 */
@Composable
internal fun PyTheme(
    preferences: AppPreferences = rememberAppPreferences(),
    content: @Composable () -> Unit,
) {
    val snapshot = preferences.observeAsState()
    val dark = when (snapshot.appearance) {
        AppAppearance.SYSTEM -> isSystemInDarkTheme()
        AppAppearance.LIGHT -> false
        AppAppearance.DARK -> true
    }
    val colors = pyColors(dark)
    // PyColors 是 data class，深浅色切换时才会重算 ColorScheme。
    val colorScheme = remember(colors) { colors.toMaterialColorScheme() }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalPyColors provides colors,
        // 字号倍率继续走 LocalDensity.fontScale，与改造前的 AppPreferencesTheme 行为一致。
        LocalDensity provides Density(density.density, density.fontScale * snapshot.textSize.multiplier),
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = PyTypography,
            shapes = PyShapes,
            content = content,
        )
    }
}

/**
 * accent 背景上的前景色。
 *
 * XiaoeAccent 在深色模式是高亮薄荷绿（#79CFB6），白字对比度只有约 1.8:1，
 * 所以按 luminance 自动挑白字 / 深墨字（深墨字对比度约 9.7:1），浅色模式仍是白字。
 */
internal fun PyColors.accentContentColor(): Color =
    if (accent.luminance() > 0.45f) InkOnAccentLight else Color(1f, 1f, 1f)

/** Teal 系（tertiary / 未读胶囊）上的前景色，规则同 [accentContentColor]。 */
internal fun PyColors.tealContentColor(): Color =
    if (tintTeal.luminance() > 0.45f) InkOnAccentLight else Color(1f, 1f, 1f)

/**
 * 永远为白的表面色：开关滑块、播放角标这类压在强调色 / 图片上的前景，不随深浅模式变化。
 *
 * 只加不改：现有 22 个 [PyColors] 字段与数值都不动。
 */
internal val PyColors.tokenWhite: Color
    get() = Color(1f, 1f, 1f)

/**
 * 对话框遮罩（client-ui `dialog::backdrop`：浅色 ink@44%，深色黑@62%）。
 *
 * 浅色模式直接用 [PyColors.primaryText] 压透明度，深色模式用纯黑，避免在深色里用反色文字当遮罩。
 */
internal val PyColors.scrim: Color
    get() = if (isDark) Color.Black.copy(alpha = 0.62f) else primaryText.copy(alpha = 0.44f)

private val LocalPyColors = staticCompositionLocalOf<PyColors> {
    error(
        tr("PyTheme.colors 只能在 PyTheme { ... } 内部读取：") +
            tr("当前没有 PyColors 提供者，请把界面内容包进 dev.agentwechat.litetalk.pyui.PyTheme。"),
    )
}

private fun pyColors(dark: Boolean): PyColors = if (dark) PyColorsDark else PyColorsLight

/** 8 位 sRGB，等价于 iOS 色板里的 #RRGGBB（不做任何 Material 近似）。 */
private fun rgb(red: Int, green: Int, blue: Int, alpha: Float = 1f): Color =
    Color(red / 255f, green / 255f, blue / 255f, alpha)

// ---- XiaoeAccent / 聊天区：直接取自 iOS Assets.xcassets ----

private val AccentLight = Color(0.090196f, 0.454902f, 0.372549f)
private val AccentDark = Color(0.474510f, 0.811765f, 0.713725f)
private val ChatCanvasLight = Color(0.960784f, 0.972549f, 0.968627f)
private val ChatCanvasDark = Color(0.062745f, 0.094118f, 0.086275f)
private val ChatIncomingLight = Color(1f, 1f, 1f)
private val ChatIncomingDark = Color(0.149020f, 0.200000f, 0.184314f)
private val ChatOutgoingLight = Color(0.850980f, 0.937255f, 0.905882f)
private val ChatOutgoingDark = Color(0.090196f, 0.247059f, 0.200000f)

// ---- iOS 系统语义色（UIColor）----

private val LabelLight = rgb(0, 0, 0)
private val LabelDark = rgb(255, 255, 255)

/** secondaryLabel = #3C3C43 60%（浅） / #EBEBF5 60%（深）。 */
private val SecondaryLabelLight = rgb(60, 60, 67, 0.60f)
private val SecondaryLabelDark = rgb(235, 235, 245, 0.60f)

/** tertiaryLabel = 同基色 30%。 */
private val TertiaryLabelLight = rgb(60, 60, 67, 0.30f)
private val TertiaryLabelDark = rgb(235, 235, 245, 0.30f)

/** separator = #3C3C43 29%（浅） / #545458 65%（深）。 */
private val SeparatorLight = rgb(60, 60, 67, 0.29f)
private val SeparatorDark = rgb(84, 84, 88, 0.65f)

/** systemGroupedBackground / secondarySystemGroupedBackground。 */
private val GroupedBackgroundLight = rgb(242, 242, 247)
private val GroupedBackgroundDark = rgb(0, 0, 0)
private val CardBackgroundLight = rgb(255, 255, 255)
private val CardBackgroundDark = rgb(28, 28, 30)

/** systemRed / systemOrange。 */
private val DestructiveLight = rgb(255, 59, 48)
private val DestructiveDark = rgb(255, 69, 58)
private val WarningLight = rgb(255, 149, 0)
private val WarningDark = rgb(255, 159, 10)

/** 头像 tint：indigo / blue / orange / teal（system 色）。 */
private val TintIndigoLight = rgb(88, 86, 214)
private val TintIndigoDark = rgb(94, 92, 230)
private val TintBlueLight = rgb(0, 122, 255)
private val TintBlueDark = rgb(10, 132, 255)
private val TintOrangeLight = rgb(255, 149, 0)
private val TintOrangeDark = rgb(255, 159, 10)
private val TintTealLight = rgb(48, 176, 199)
private val TintTealDark = rgb(64, 200, 224)

/** accent / teal 高亮底色上使用的深墨前景色。 */
private val InkOnAccentLight = Color(0.062745f, 0.094118f, 0.086275f)

/** 浅色模式（iOS light）。 */
internal val PyColorsLight: PyColors = PyColors(
    isDark = false,
    accent = AccentLight,
    chatCanvas = ChatCanvasLight,
    incomingBubble = ChatIncomingLight,
    outgoingBubble = ChatOutgoingLight,
    onIncomingBubble = LabelLight,
    onOutgoingBubble = LabelLight,
    groupedBackground = GroupedBackgroundLight,
    cardBackground = CardBackgroundLight,
    primaryText = LabelLight,
    secondaryText = SecondaryLabelLight,
    tertiaryText = TertiaryLabelLight,
    separator = SeparatorLight,
    unreadBadge = TintTealLight.copy(alpha = 0.23f),
    onUnreadBadge = LabelLight,
    destructive = DestructiveLight,
    warning = WarningLight,
    tintIndigo = TintIndigoLight,
    tintBlue = TintBlueLight,
    tintOrange = TintOrangeLight,
    tintTeal = TintTealLight,
)

/** 深色模式（iOS dark）。 */
internal val PyColorsDark: PyColors = PyColors(
    isDark = true,
    accent = AccentDark,
    chatCanvas = ChatCanvasDark,
    incomingBubble = ChatIncomingDark,
    outgoingBubble = ChatOutgoingDark,
    onIncomingBubble = LabelDark,
    onOutgoingBubble = LabelDark,
    groupedBackground = GroupedBackgroundDark,
    cardBackground = CardBackgroundDark,
    primaryText = LabelDark,
    secondaryText = SecondaryLabelDark,
    tertiaryText = TertiaryLabelDark,
    separator = SeparatorDark,
    unreadBadge = TintTealDark.copy(alpha = 0.23f),
    onUnreadBadge = LabelDark,
    destructive = DestructiveDark,
    warning = WarningDark,
    tintIndigo = TintIndigoDark,
    tintBlue = TintBlueDark,
    tintOrange = TintOrangeDark,
    tintTeal = TintTealDark,
)

/**
 * 深色 / 浅色两套系统灰阶，只服务 Material3 内部槽位（对话框、输入框、抽屉等），
 * 不进入 [PyColors] 契约。有意让 `surfaceContainerHigh`（对话框）比
 * `surfaceContainerHighest`（填充输入框）更亮：iOS 对话框是白/卡片灰，输入框是 systemGray6。
 */
private fun PyColors.surfaceTier(level: Int): Color = when (level) {
    0 -> if (isDark) rgb(0, 0, 0) else rgb(255, 255, 255) // lowest
    1 -> if (isDark) rgb(28, 28, 30) else rgb(247, 247, 250) // low
    2 -> if (isDark) rgb(44, 44, 46) else rgb(242, 242, 247) // container
    3 -> if (isDark) rgb(44, 44, 46) else rgb(255, 255, 255) // high（对话框）
    else -> if (isDark) rgb(28, 28, 30) else rgb(242, 242, 247) // highest（输入框）
}

/** 见 [toMaterialColorScheme]，[PyTheme] 内部使用。 */
internal fun PyColors.toMaterialColorScheme(): ColorScheme {
    val base = if (isDark) darkColorScheme() else lightColorScheme()
    val onAccent = accentContentColor()
    return base.copy(
        primary = accent,
        onPrimary = onAccent,
        primaryContainer = accent.copy(alpha = if (isDark) 0.24f else 0.14f).compositeOver(cardBackground),
        onPrimaryContainer = accent,
        inversePrimary = accent,
        secondary = secondaryText.compositeOver(cardBackground),
        onSecondary = cardBackground,
        secondaryContainer = accent.copy(alpha = 0.12f).compositeOver(cardBackground),
        onSecondaryContainer = accent,
        tertiary = tintTeal,
        onTertiary = tealContentColor(),
        tertiaryContainer = tintTeal.copy(alpha = 0.16f).compositeOver(cardBackground),
        onTertiaryContainer = tintTeal,
        background = groupedBackground,
        onBackground = primaryText,
        surface = cardBackground,
        onSurface = primaryText,
        surfaceVariant = surfaceTier(2),
        onSurfaceVariant = secondaryText.compositeOver(cardBackground),
        surfaceTint = accent,
        inverseSurface = if (isDark) rgb(242, 242, 247) else rgb(28, 28, 30),
        inverseOnSurface = if (isDark) rgb(0, 0, 0) else rgb(242, 242, 247),
        error = destructive,
        onError = Color(1f, 1f, 1f),
        errorContainer = destructive.copy(alpha = 0.16f).compositeOver(cardBackground),
        onErrorContainer = destructive,
        outline = separator.compositeOver(cardBackground),
        outlineVariant = separator,
        scrim = Color(0f, 0f, 0f),
        surfaceBright = if (isDark) rgb(58, 58, 60) else rgb(255, 255, 255),
        surfaceDim = if (isDark) rgb(0, 0, 0) else rgb(226, 226, 233),
        surfaceContainer = surfaceTier(2),
        surfaceContainerHigh = surfaceTier(3),
        surfaceContainerHighest = surfaceTier(4),
        surfaceContainerLow = surfaceTier(1),
        surfaceContainerLowest = surfaceTier(0),
    )
}

/** iOS 字号顺序映射到 Material3 的 [Typography]。 */
internal val PyTypography: Typography = Typography(
    displayLarge = PyType.largeTitle,
    displayMedium = PyType.largeTitle,
    displaySmall = PyType.headline,
    headlineLarge = PyType.headline,
    headlineMedium = PyType.headline,
    headlineSmall = PyType.subheadline,
    titleLarge = PyType.navTitle,
    titleMedium = PyType.body,
    titleSmall = PyType.subheadline,
    bodyLarge = PyType.body,
    bodyMedium = PyType.subheadline,
    bodySmall = PyType.footnote,
    labelLarge = PyType.headline,
    labelMedium = PyType.caption,
    labelSmall = PyType.caption2,
)

/** iOS 圆角映射到 Material3 的 [Shapes]（对话框 / 卡片 = 15dp）。 */
internal val PyShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(PyDim.cardCorner),
    large = RoundedCornerShape(PyDim.cardCorner),
    extraLarge = RoundedCornerShape(PyDim.cardCorner),
)

/**
 * 统一的 TextStyle 构造：不写死颜色，字号/行高/字距固定为 iOS 值，
 * 并关闭 Android 的 includeFontPadding，避免中文/英文在胶囊与行内多出上下留白。
 */
private fun pyTextStyle(sizeSp: Float, weight: FontWeight, lineHeightSp: Float): TextStyle =
    TextStyle(
        color = Color.Unspecified,
        fontSize = sizeSp.sp,
        fontWeight = weight,
        lineHeight = lineHeightSp.sp,
        letterSpacing = 0.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
    )
