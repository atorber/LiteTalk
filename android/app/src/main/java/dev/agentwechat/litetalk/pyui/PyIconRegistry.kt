package dev.agentwechat.litetalk.pyui

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.AccountBalanceWallet
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * client-ui 的 moments 光圈（`ui.tsx` 的 `MOMENTS_ICON_PATH`，viewBox 24，描边 1.7，圆头圆角）。
 *
 * [PyIcons.moments] 保持 PhotoLibrary 不动；注册表层用这个自绘图标覆盖同名键。
 */
private const val PyMomentsAperturePath =
    "M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0ZM14.08 8.4l5.17 8.95M9.92 8.4h10.33M7.84 12l5.17-8.95M9.92 15.6l-5.17-8.95M14.08 15.6H3.75M16.16 12l-5.17 8.95"

internal val PyMomentsAperture: ImageVector by lazy {
    ImageVector.Builder(
        name = "PyMomentsAperture",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(
        pathData = PathParser().parsePathString(PyMomentsAperturePath).toNodes(),
        fill = null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.7f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

/**
 * 按名字取图标的注册表（client-ui `ui.tsx` 的 `LUCIDE_ICONS` 收敛版）。
 *
 * - [PyIcons] 的 23 个映射键与值都不动，这里只是把它们按名字收进同一张表；
 * - `moments` 在注册表层换成 client-ui 的自绘光圈；
 * - 未命中时由调用方回退到 [fallback]（client-ui 回退到 `chat`，安卓回退到 [PyIcons.messages]）。
 */
internal object PyIconRegistry {
    val all: Map<String, ImageVector> = mapOf(
        // —— PyIcons 现有映射（键与值都不动）——
        "messages" to PyIcons.messages,
        "contacts" to PyIcons.contacts,
        "favorites" to PyIcons.favorites,
        "settings" to PyIcons.settings,
        "back" to PyIcons.back,
        "search" to PyIcons.search,
        "compose" to PyIcons.compose,
        "pin" to PyIcons.pin,
        "muted" to PyIcons.muted,
        "refresh" to PyIcons.refresh,
        "image" to PyIcons.image,
        "voice" to PyIcons.voice,
        "file" to PyIcons.file,
        "download" to PyIcons.download,
        "play" to PyIcons.play,
        "pause" to PyIcons.pause,
        "close" to PyIcons.close,
        "more" to PyIcons.more,
        "chevronRight" to PyIcons.chevronRight,
        "add" to PyIcons.add,
        "check" to PyIcons.check,
        "warning" to PyIcons.warning,
        // —— moments：自绘光圈（PyIcons.moments 不动）——
        "moments" to PyMomentsAperture,
        // —— client-ui 有而安卓缺的 ——
        "forward" to Icons.AutoMirrored.Filled.Forward,
        "recall" to Icons.AutoMirrored.Filled.Undo,
        "undo" to Icons.AutoMirrored.Filled.Undo,
        "copy" to Icons.Filled.ContentCopy,
        "quote" to Icons.Filled.FormatQuote,
        "select" to Icons.Filled.SelectAll,
        "trash" to Icons.Filled.Delete,
        "wifi" to Icons.Filled.Wifi,
        // —— 提示体系语义图标 ——
        "info" to Icons.Filled.Info,
        "success" to Icons.Filled.CheckCircle,
        "error" to Icons.Filled.ErrorOutline,
        "help" to Icons.AutoMirrored.Filled.Help,
        // —— client-ui 常用别名 ——
        "chat" to PyIcons.messages,
        "people" to PyIcons.contacts,
        "plus" to PyIcons.add,
        "chevron" to PyIcons.chevronRight,
        "chevronLeft" to Icons.AutoMirrored.Filled.KeyboardArrowLeft,
        "reply" to Icons.AutoMirrored.Filled.Reply,
        "send" to Icons.AutoMirrored.Filled.Send,
        // —— 富内容与快捷操作语义图标 ——
        "location" to Icons.Filled.Place,
        "link" to Icons.Filled.Link,
        "music" to Icons.Filled.MusicNote,
        "video" to Icons.Filled.Videocam,
        "call" to Icons.Filled.Call,
        "payment" to Icons.Filled.AccountBalanceWallet,
        "arrowDown" to Icons.Filled.KeyboardArrowDown,
        "doneAll" to Icons.Filled.DoneAll,
    )

    /** 未命中时的默认图标（client-ui 回退到 `chat`）。 */
    val fallback: ImageVector = PyIcons.messages

    /** 按名字取图标；键区分大小写，未命中返回 null。 */
    fun get(name: String): ImageVector? = all[name]
}

/**
 * 按名字渲染图标，未命中时回退到 [PyIconRegistry.fallback]。
 *
 * [contentDescription] 为 null 时图标对读屏不可见（client-ui 的图标一律 aria-hidden）。
 */
@Composable
internal fun PyIcon(
    name: String,
    contentDescription: String? = null,
    size: Dp = 21.dp,
    tint: Color = PyTheme.colors.primaryText,
    modifier: Modifier = Modifier,
) {
    Icon(
        imageVector = PyIconRegistry.get(name) ?: PyIconRegistry.fallback,
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size),
    )
}
