package dev.agentwechat.litetalk.chat

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.provider.Settings
import android.widget.VideoView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.pyui.PyColors
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPlayBadge
import dev.agentwechat.litetalk.pyui.PyPlayBadgeSize
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySpinnerTone
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/**
 * 全屏媒体查看器：缩放/平移、左右滑动翻页、底部胶片条、语音内联播放、视频内联播放。
 *
 * 只读 `MediaReader` 已经交付的字节，不新增网络或存储入口；宿主仍然负责
 * 账号/代际校验与有界读取（[read] / [readVideo] 就是宿主侧的实现）。
 *
 * 与网页端 `media-lightbox.tsx` 对齐的取舍：
 * - 缩放范围 1..4，回到 1 时清掉平移；
 * - 翻页只认**单指、未缩放、<800ms、横向 ≥48px 且 ≥1.5×纵向**的滑动
 *   （规则在 [MediaViewerSwipe]，纯 Kotlin 可测）；
 * - 系统关闭动画时[MediaViewerMotion]把过渡时长压到 0；
 * - 同一时刻只持有一张图：`MediaReader` 的图片租约是 40MiB、全局预算 64MiB，
 *   两张图就会超预算，所以翻页不预取邻居；胶片条的缩略图走**独立**的小容量
 *   通道（`MediaReader.readThumbnail`：≤128px、最多 12 张），不占全图预算。
 *
 * @param readVideo 视频页的宿主读取；缺省时视频行只显示不可用提示（旧调用点仍可编译）。
 * @param readThumbnail 胶片条缩略图的宿主读取；缺省或返回 null 时回退「图标 + 序号」。
 */
@Composable
internal fun MediaViewer(
    items: List<MediaViewerItem>,
    initialIndex: Int,
    read: suspend (ChatRow) -> MediaReader.Result,
    onClose: () -> Unit,
    readVideo: (suspend (ChatRow) -> MediaReader.Result)? = null,
    readThumbnail: (suspend (ChatRow) -> Bitmap?)? = null,
) {
    // 只在「换了一条要看的媒体」时重建状态：调用方每帧都会重算出新的 items，
    // 按列表实例做 key 会让查看器反复回到第一页，所以用稳定的 id 指纹。
    val anchor = items.getOrNull(initialIndex)?.id
    val state = remember(anchor, initialIndex, items.size) { ViewerState(items, initialIndex) }
    val latestRead by rememberUpdatedState(read)
    val latestReadVideo by rememberUpdatedState(readVideo)
    val latestThumbnail by rememberUpdatedState(readThumbnail)
    val latestClose by rememberUpdatedState(onClose)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val cache = context.cacheDir
    val thumbnails = remember { FilmstripThumbnails(MediaReader.THUMBNAIL_CACHE_CAPACITY) }
    val reducedMotion = remember {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        }.getOrDefault(1f)
    }
    val transition = MediaViewerMotion.pageTransitionMillis(reducedMotion)

    fun dismiss() {
        if (state.closed) return
        state.close()
        latestClose()
    }

    DisposableEffect(state, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) dismiss()
        }
        lifecycle.addObserver(observer)
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) dismiss()
        onDispose {
            lifecycle.removeObserver(observer)
            state.close()
            thumbnails.clear()
        }
    }

    // 每次换页：先释放上一页（租约 / 临时文件 / 播放器），再读当前页。语音页额外写临时 wav。
    // reloadToken 供「重试」重新进入本 effect。
    val active = state.active
    LaunchedEffect(state, active.id, state.reloadToken) {
        state.releasePage()
        if (state.closed) return@LaunchedEffect
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@LaunchedEffect
        state.loading = true
        state.error = null
        try {
            load(state, active.row, active.kind, latestRead, latestReadVideo, cache)
        } finally {
            state.loading = false
        }
    }

    LaunchedEffect(state, state.playing) {
        if (!state.playing) return@LaunchedEffect
        while (isActive) {
            state.poseProgress()
            delay(120)
        }
    }

    LaunchedEffect(state, state.videoPlaying) {
        if (!state.videoPlaying) return@LaunchedEffect
        while (isActive) {
            state.poseVideoProgress()
            delay(120)
        }
    }

    Dialog(
        onDismissRequest = ::dismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val colors = PyTheme.colors
        val type = PyTheme.type
        val backdrop = colors.viewerBackdrop()
        val foreground = colors.viewerOnBackdrop()
        val muted = foreground.copy(alpha = 0.72f)
        val enter = remember { Animatable(1f) }
        LaunchedEffect(active.id, transition) {
            if (transition <= 0) {
                enter.snapTo(1f)
                return@LaunchedEffect
            }
            enter.snapTo(0.4f)
            enter.animateTo(1f, tween(transition))
        }

        Box(modifier = Modifier.fillMaxSize().background(backdrop)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { state.canvas = it }
                    .pointerInput(active.id) {
                        viewerGestures(
                            state = state,
                            onPage = { direction -> state.select(MediaViewerItems.neighbour(items, state.index, direction) ?: state.index) },
                            // 视频页不让点按改缩放：点按归播放器控件。
                            onToggleZoom = { if (active.kind != MediaViewerKind.VIDEO) state.toggleZoom() },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = state.scale
                            scaleY = state.scale
                            translationX = state.offsetX
                            translationY = state.offsetY
                            alpha = enter.value
                        },
                ) {
                    StagePages(
                        state = state,
                        foreground = foreground,
                        muted = muted,
                        colors = colors,
                        onRetry = { state.reload() },
                        onDismiss = ::dismiss,
                    )
                }
            }

            ViewerTopBar(
                state = state,
                foreground = foreground,
                muted = muted,
                accent = colors.accent,
                modifier = Modifier.align(Alignment.TopCenter),
                onClose = ::dismiss,
            )

            if (items.size > 1) {
                ViewerFilmstrip(
                    items = items,
                    index = state.index,
                    foreground = foreground,
                    accent = colors.accent,
                    thumbnails = thumbnails,
                    readThumbnail = latestThumbnail,
                    onSelect = { state.select(it) },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }
        }
    }
}

/** 分页内容；保持单函数 <400 行，状态全部在 [ViewerState]。 */
@Composable
private fun StagePages(
    state: ViewerState,
    foreground: Color,
    muted: Color,
    colors: PyColors,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val result = state.result
    when {
        result is MediaReader.Image -> Image(
            bitmap = result.bitmap.asImageBitmap(),
            contentDescription = tr("消息图片预览"),
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )

        result is MediaReader.Voice -> VoiceStage(state = state, foreground = foreground, muted = muted, colors = colors)

        result is MediaReader.Video -> VideoStage(state = state, foreground = foreground, muted = muted, colors = colors)

        state.error != null -> StageNotice(
            message = state.error.orEmpty(),
            tone = colors.destructive,
            foreground = foreground,
            action = tr("重试"),
            secondary = tr("关闭"),
            onAction = onRetry,
            onSecondary = onDismiss,
        )

        state.loading -> StageNotice(
            message = tr("正在读取，关闭可取消。"),
            tone = muted,
            foreground = foreground,
            progress = true,
            action = null,
            secondary = null,
            onAction = {},
            onSecondary = {},
        )

        else -> StageNotice(
            message = tr("此媒体暂不可用。"),
            tone = muted,
            foreground = foreground,
            action = null,
            secondary = tr("关闭"),
            onAction = {},
            onSecondary = onDismiss,
        )
    }
}

@Composable
private fun StageNotice(
    message: String,
    tone: Color,
    foreground: Color,
    progress: Boolean = false,
    action: String?,
    secondary: String?,
    onAction: () -> Unit,
    onSecondary: () -> Unit,
) {
    val type = PyTheme.type
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (progress) PySpinner(size = PySpinnerSize.Md, tone = PySpinnerTone.Light, label = message)
        Text(message, style = type.body, color = tone)
        if (action != null) {
            Button(
                onClick = onAction,
                modifier = Modifier.heightIn(min = PyDim.minTouch),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = foreground.copy(alpha = 0.16f),
                    contentColor = foreground,
                ),
            ) { Text(action, style = type.headline) }
        }
        if (secondary != null) {
            Button(
                onClick = onSecondary,
                modifier = Modifier.heightIn(min = PyDim.minTouch),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Transparent,
                    contentColor = foreground,
                ),
            ) { Text(secondary, style = type.headline) }
        }
    }
}

@Composable
private fun VoiceStage(state: ViewerState, foreground: Color, muted: Color, colors: PyColors) {
    val type = PyTheme.type
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(PyIcons.voice, contentDescription = null, tint = foreground, modifier = Modifier.size(48.dp))
        Text(tr("语音消息"), style = type.headline, color = foreground)
        val duration = state.durationMillis
        val position = state.positionMillis.coerceAtMost(if (duration > 0) duration else state.positionMillis)
        val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().widthIn(max = 260.dp),
            color = colors.accent,
            trackColor = foreground.copy(alpha = 0.24f),
        )
        Text(
            text = "${formatMillis(position)} / ${if (duration > 0) formatMillis(duration) else "--:--"}",
            style = type.footnote,
            color = muted,
        )
        Button(
            onClick = { state.togglePlayback() },
            enabled = state.voiceReady && !state.preparing,
            modifier = Modifier.heightIn(min = PyDim.minTouch),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accent,
                contentColor = colors.accentContentColor(),
            ),
        ) {
            Icon(
                if (state.playing) PyIcons.pause else PyIcons.play,
                contentDescription = null,
                tint = colors.accentContentColor(),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = when {
                    !state.voiceReady -> tr("正在准备语音…")
                    state.preparing -> tr("正在准备播放…")
                    state.playing -> tr("暂停")
                    else -> tr("播放")
                },
                style = type.headline,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun VideoStage(state: ViewerState, foreground: Color, muted: Color, colors: PyColors) {
    val type = PyTheme.type
    val videoFile = state.videoFile
    val duration = state.videoDurationMillis
    val position = state.videoPositionMillis.coerceAtMost(if (duration > 0) duration else state.videoPositionMillis)
    val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (videoFile != null) {
            key(videoFile) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .semantics { contentDescription = tr("消息视频") },
                    factory = { context ->
                        VideoView(context).apply {
                            setVideoPath(videoFile.absolutePath)
                            state.attachVideoView(this)
                        }
                    },
                    onRelease = { view -> state.detachVideoView(view) },
                )
            }
        }
        if (videoFile != null && !state.videoPrepared) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Light, label = tr("正在准备视频"))
                Text(tr("正在准备视频…"), style = type.footnote, color = muted)
            }
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth(),
            color = colors.accent,
            trackColor = foreground.copy(alpha = 0.24f),
        )
        Text(
            text = "${formatMillis(position)} / ${if (duration > 0) formatMillis(duration) else "--:--"}",
            style = type.footnote,
            color = muted,
        )
        Button(
            onClick = { state.toggleVideoPlayback() },
            enabled = state.videoPrepared && videoFile != null,
            modifier = Modifier.heightIn(min = PyDim.minTouch),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accent,
                contentColor = colors.accentContentColor(),
            ),
        ) {
            Icon(
                if (state.videoPlaying) PyIcons.pause else PyIcons.play,
                contentDescription = null,
                tint = colors.accentContentColor(),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (state.videoPlaying) tr("暂停") else tr("播放"),
                style = type.headline,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun ViewerTopBar(
    state: ViewerState,
    foreground: Color,
    muted: Color,
    accent: Color,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
) {
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            modifier = Modifier
                .size(PyDim.minTouch)
                .clickable(onClick = onClose)
                .semantics { contentDescription = tr("关闭") },
            contentAlignment = Alignment.Center,
        ) { Icon(PyIcons.close, contentDescription = null, tint = foreground, modifier = Modifier.size(24.dp)) }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.items.size > 1) {
                Text("${state.index + 1} / ${state.items.size}", style = type.footnote, color = muted)
            }
            // 有界读取可能按设备上限缩小过图片；如实说明，不让用户以为看到了原图。
            if ((state.result as? MediaReader.Image)?.limited == true) {
                Text(tr("已缩小显示"), style = type.caption, color = muted)
            }
            if (state.scale > MediaViewerSwipe.MAX_SCALE) {
                Box(
                    modifier = Modifier
                        .heightIn(min = 32.dp)
                        .clickable { state.resetTransform() }
                        .border(1.dp, accent, CircleShape)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .semantics { contentDescription = tr("重置缩放") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${"%.1f".format(state.scale)}×", style = type.caption, color = accent)
                }
            }
        }
    }
}

/**
 * 胶片条缩略图缓存：最多 [capacity] 张、按最近使用淘汰。与 `MediaReader` 的
 * 全图 40MiB/64MiB 租约完全无关；bitmap 来自 `readThumbnail`（≤128px）。
 */
private class FilmstripThumbnails(private val capacity: Int) {
    private val order = LinkedHashMap<String, Unit>(16, 0.75f, true)
    /** id → 缩略图；null 表示已尝试且不可用（继续用图标占位，不重复请求）。 */
    val entries = mutableStateMapOf<String, Bitmap?>()

    fun put(id: String, bitmap: Bitmap?) {
        entries[id] = bitmap
        order.remove(id)
        order[id] = Unit
        while (order.size > capacity) {
            val eldest = order.entries.iterator().next()
            order.remove(eldest.key)
            entries.remove(eldest.key)
        }
    }

    fun touch(id: String) {
        if (id in entries) order[id] = Unit
    }

    fun clear() {
        entries.clear()
        order.clear()
    }
}

@Composable
private fun ViewerFilmstrip(
    items: List<MediaViewerItem>,
    index: Int,
    foreground: Color,
    accent: Color,
    thumbnails: FilmstripThumbnails,
    readThumbnail: (suspend (ChatRow) -> Bitmap?)?,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val type = PyTheme.type
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
            .padding(bottom = 12.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        itemsIndexed(items, key = { _, item -> item.id }) { position, item ->
            val selected = position == index
            // 图片与视频封面可用 readThumbnail 取缩略图；语音没有缩略图，用图标。
            val thumbnailable = item.kind != MediaViewerKind.VOICE && readThumbnail != null
            val known = item.id in thumbnails.entries
            val thumbnail = thumbnails.entries[item.id]
            LaunchedEffect(item.id, thumbnailable, known) {
                if (thumbnailable && !known) {
                    val loader = readThumbnail ?: return@LaunchedEffect
                    val bitmap = try {
                        loader.invoke(item.row)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    thumbnails.put(item.id, bitmap)
                }
            }
            if (selected) thumbnails.touch(item.id)
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(foreground.copy(alpha = if (selected) 0.24f else 0.10f), RoundedCornerShape(8.dp))
                    .then(if (selected) Modifier.border(2.dp, accent, RoundedCornerShape(8.dp)) else Modifier)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onSelect(position) }
                    .semantics {
                        contentDescription = when (item.kind) {
                            MediaViewerKind.IMAGE -> tr("第 {0} 张图片", position + 1)
                            MediaViewerKind.VOICE -> tr("第 {0} 条语音", position + 1)
                            MediaViewerKind.VIDEO -> tr("第 {0} 个视频", position + 1)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (thumbnail != null) {
                    Image(
                        bitmap = thumbnail.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (item.kind == MediaViewerKind.VIDEO) {
                        PyPlayBadge(
                            size = PyPlayBadgeSize.Xs,
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }
                } else {
                    Icon(
                        when (item.kind) {
                            MediaViewerKind.IMAGE -> PyIcons.image
                            MediaViewerKind.VOICE -> PyIcons.voice
                            MediaViewerKind.VIDEO -> PyIcons.play
                        },
                        contentDescription = null,
                        tint = foreground.copy(alpha = if (selected) 1f else 0.72f),
                        modifier = Modifier.size(22.dp),
                    )
                }
                Text(
                    text = (position + 1).toString(),
                    style = type.caption2,
                    color = foreground.copy(alpha = 0.8f),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp),
                )
            }
        }
    }
}

/** 手势：双指缩放/平移，单指未缩放时判定翻页（阈值见 [MediaViewerSwipe]）。 */
private suspend fun PointerInputScope.viewerGestures(
    state: ViewerState,
    onPage: (Int) -> Unit,
    onToggleZoom: () -> Unit,
) {
    val slop = viewConfiguration.touchSlop
    // 阈值在 [MediaViewerSwipe] 里以 dp 表述（与网页端的 CSS 像素同义）；
    // 指针坐标是物理像素，所以换算成 dp 再判定，避免高密度屏上 48px ≈ 16dp 就翻页。
    val pixelsPerDp = density
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPosition = down.position
        val startAt = down.uptimeMillis
        val startScale = state.scale
        var position = startPosition
        var lastAt = startAt
        var multiTouch = false
        var transformed = false
        var cancelled = false

        while (true) {
            val event = awaitPointerEvent()
            val changes = event.changes
            if (changes.isEmpty()) { cancelled = true; break }
            if (changes.count { it.pressed } > 1) multiTouch = true
            val zoom = event.calculateZoom()
            val pan = event.calculatePan()
            if (multiTouch) {
                if (zoom != 1f || pan != Offset.Zero) {
                    state.applyTransform(
                        zoom = zoom,
                        pan = pan,
                        centroid = event.calculateCentroid(useCurrent = false),
                    )
                    transformed = true
                    changes.forEach { it.consume() }
                }
            } else if (state.scale > MediaViewerSwipe.MAX_SCALE) {
                val mover = event.changes.firstOrNull { it.pressed } ?: changes.first()
                val dx = mover.position.x - position.x
                val dy = mover.position.y - position.y
                if (abs(dx) + abs(dy) > slop) {
                    state.applyTransform(zoom = 1f, pan = Offset(dx, dy), centroid = null)
                    transformed = true
                    changes.forEach { it.consume() }
                }
            }
            val primary = event.changes.firstOrNull { it.pressed } ?: event.changes.first()
            position = primary.position
            lastAt = primary.uptimeMillis
            if (event.changes.none { it.pressed }) break
        }

        val direction = MediaViewerSwipe.direction(
            MediaViewerGesture(
                pointer = MediaViewerPointer.TOUCH,
                startX = startPosition.x / pixelsPerDp,
                startY = startPosition.y / pixelsPerDp,
                endX = position.x / pixelsPerDp,
                endY = position.y / pixelsPerDp,
                elapsedMillis = lastAt - startAt,
                startScale = startScale,
                endScale = state.scale,
                cancelled = cancelled || multiTouch || transformed,
            ),
        )
        if (direction != null) {
            onPage(direction)
            return@awaitEachGesture
        }
        val moved = hypot(position.x - startPosition.x, position.y - startPosition.y)
        if (!multiTouch && !transformed && !cancelled && moved < slop) onToggleZoom()
    }
}

/** 换页后重置缩放，避免下一页带着上一页的缩放状态。 */
private const val ZOOM_MIN = 1f
private val ZOOM_MAX = MediaViewerSwipe.MAX_ZOOM

private fun PyColors.viewerBackdrop(): Color = if (isDark) groupedBackground else primaryText
private fun PyColors.viewerOnBackdrop(): Color = if (isDark) primaryText else cardBackground

private fun formatMillis(millis: Long): String {
    val seconds = (millis / 1000).coerceAtLeast(0)
    return "%d:%02d".format(seconds / 60, seconds % 60)
}

/**
 * 一页的资源持有者。所有可变状态与 `MediaPlayer` 回调都在主线程；
 * 切页 / 关闭时先释放租约再读下一页（图片租约 40MiB、全局 64MiB）。
 */
private class ViewerState(
    val items: List<MediaViewerItem>,
    initialIndex: Int,
) : AutoCloseable {
    var index by mutableIntStateOf(MediaViewerItems.clampIndex(items, initialIndex))
    var result by mutableStateOf<MediaReader.Result?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var voiceReady by mutableStateOf(false)
    var preparing by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var positionMillis by mutableLongStateOf(0L)
    var durationMillis by mutableLongStateOf(0L)
    var closed by mutableStateOf(false)
    var scale by mutableFloatStateOf(ZOOM_MIN)
    var offsetX by mutableFloatStateOf(0f)
    var offsetY by mutableFloatStateOf(0f)
    var canvas by mutableStateOf(IntSize.Zero)
    /** 递增即重新读取当前页（「重试」按钮）。 */
    var reloadToken by mutableIntStateOf(0)
    var file: File? = null
    private var player: MediaPlayer? = null
    /** 视频页：宿主返回的私有缓存文件，随 [MediaReader.Video.close] 删除。 */
    var videoFile by mutableStateOf<File?>(null)
    var videoPrepared by mutableStateOf(false)
    var videoPlaying by mutableStateOf(false)
    var videoPositionMillis by mutableLongStateOf(0L)
    var videoDurationMillis by mutableLongStateOf(0L)
    private var videoView: VideoView? = null

    val active: MediaViewerItem get() = items[index]

    fun reload() {
        if (closed) return
        error = null
        reloadToken += 1
    }

    fun select(target: Int) {
        val next = MediaViewerItems.clampIndex(items, target)
        if (next == index) return
        index = next
        resetTransform()
    }

    fun resetTransform() {
        scale = ZOOM_MIN
        offsetX = 0f
        offsetY = 0f
    }

    /** 1× 与 2.5× 之间切换；点按位置不参与，避免超出边界。 */
    fun toggleZoom() {
        scale = if (scale > MediaViewerSwipe.MAX_SCALE) ZOOM_MIN else 2.5f
        if (scale == ZOOM_MIN) {
            offsetX = 0f
            offsetY = 0f
        }
    }

    fun applyTransform(zoom: Float, pan: Offset, centroid: Offset?) {
        val previous = scale
        val next = (previous * zoom).coerceIn(ZOOM_MIN, ZOOM_MAX)
        if (centroid != null && next != previous && canvas != IntSize.Zero) {
            val ratio = next / previous
            val center = Offset(canvas.width / 2f, canvas.height / 2f)
            val focus = centroid - center
            offsetX = (offsetX + focus.x) * ratio - focus.x
            offsetY = (offsetY + focus.y) * ratio - focus.y
        }
        scale = next
        if (scale <= MediaViewerSwipe.MAX_SCALE) {
            offsetX = 0f
            offsetY = 0f
            return
        }
        offsetX = (offsetX + pan.x).coerceIn(-maxOffsetX(), maxOffsetX())
        offsetY = (offsetY + pan.y).coerceIn(-maxOffsetY(), maxOffsetY())
    }

    private fun maxOffsetX(): Float = ((scale - 1f) * canvas.width / 2f).coerceAtLeast(0f)
    private fun maxOffsetY(): Float = ((scale - 1f) * canvas.height / 2f).coerceAtLeast(0f)

    fun togglePlayback() {
        if (closed || !voiceReady) return
        val existing = player
        try {
            if (existing != null) {
                if (playing) existing.pause() else existing.start()
                playing = !playing
                return
            }
            val source = file ?: return
            val created = MediaPlayer()
            player = created
            preparing = true
            created.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            created.setOnPreparedListener { ready ->
                if (!closed && player === ready) {
                    try {
                        durationMillis = ready.duration.toLong().coerceAtLeast(0L)
                        ready.start()
                        preparing = false
                        playing = true
                    } catch (_: Exception) {
                        playbackFailed()
                    }
                }
            }
            created.setOnCompletionListener { completed ->
                if (player === completed) {
                    playing = false
                    positionMillis = 0L
                }
            }
            created.setOnErrorListener { failed, _, _ ->
                if (player === failed) playbackFailed()
                true
            }
            FileInputStream(source).use { created.setDataSource(it.fd) }
            created.prepareAsync()
        } catch (_: Exception) {
            playbackFailed()
        }
    }

    fun poseProgress() {
        val current = player ?: return
        positionMillis = runCatching { current.currentPosition.toLong() }.getOrDefault(positionMillis)
        if (durationMillis <= 0L) {
            durationMillis = runCatching { current.duration.toLong() }.getOrDefault(0L).coerceAtLeast(0L)
        }
    }

    private fun playbackFailed() {
        releasePlayer()
        if (!closed) error = tr("语音暂时无法播放，请关闭后重试。")
    }

    private fun releasePlayer() {
        val previous = player
        player = null
        previous?.setOnPreparedListener(null)
        previous?.setOnCompletionListener(null)
        previous?.setOnErrorListener(null)
        previous?.release()
        preparing = false
        playing = false
    }

    /** AndroidView 创建 VideoView 后接入（主线程）。准备好之前不允许播放。 */
    fun attachVideoView(view: VideoView) {
        videoView = view
        view.setOnPreparedListener { ready ->
            if (videoView === ready && !closed) {
                videoPrepared = true
                runCatching { videoDurationMillis = ready.duration.toLong().coerceAtLeast(0L) }
            }
        }
        view.setOnCompletionListener { completed ->
            if (videoView === completed) {
                videoPlaying = false
                videoPositionMillis = videoDurationMillis
            }
        }
        view.setOnErrorListener { failed, _, _ ->
            if (videoView === failed) videoFailed()
            true
        }
    }

    /** AndroidView 移除/重建时调用：停掉播放并让出 VideoView 引用。 */
    fun detachVideoView(view: VideoView) {
        if (videoView === view) videoView = null
        view.setOnPreparedListener(null)
        view.setOnCompletionListener(null)
        view.setOnErrorListener(null)
        runCatching { view.stopPlayback() }
        videoPrepared = false
        videoPlaying = false
    }

    fun toggleVideoPlayback() {
        val view = videoView ?: return
        if (closed || !videoPrepared) return
        try {
            if (view.isPlaying) {
                view.pause()
                videoPlaying = false
            } else {
                // 播放结束后再按「播放」从头开始，避免停在结尾无法重启。
                if (videoDurationMillis > 0L && videoPositionMillis >= videoDurationMillis) {
                    view.seekTo(0)
                    videoPositionMillis = 0L
                }
                view.start()
                videoPlaying = true
            }
        } catch (_: Exception) {
            videoFailed()
        }
    }

    fun poseVideoProgress() {
        val view = videoView ?: return
        if (!videoPrepared) return
        runCatching { videoPositionMillis = view.currentPosition.toLong().coerceAtLeast(0L) }
        if (videoDurationMillis <= 0L) runCatching {
            videoDurationMillis = view.duration.toLong().coerceAtLeast(0L)
        }
        if (videoPlaying && !view.isPlaying && videoPositionMillis < videoDurationMillis) {
            videoPlaying = false
        }
    }

    private fun videoFailed() {
        releaseVideo()
        val previous = result
        result = null
        previous?.close()
        if (!closed) error = tr("视频暂时无法播放，请关闭后重试。")
    }

    /** 停掉播放并让出 VideoView；[releasePage] 随后关闭 Video（删临时文件）。 */
    private fun releaseVideo() {
        val view = videoView
        videoView = null
        view?.setOnPreparedListener(null)
        view?.setOnCompletionListener(null)
        view?.setOnErrorListener(null)
        runCatching { view?.stopPlayback() }
        videoPrepared = false
        videoPlaying = false
        videoPositionMillis = 0L
        videoDurationMillis = 0L
        videoFile = null
    }

    /** 释放当前页；不改变 [closed]，切页时也要调用。 */
    fun releasePage() {
        releasePlayer()
        releaseVideo()
        file?.delete()
        file = null
        voiceReady = false
        positionMillis = 0L
        durationMillis = 0L
        val previous = result
        result = null
        previous?.close()
    }

    override fun close() {
        if (closed) return
        closed = true
        releasePage()
        error = null
    }
}

/** 读取当前页；调用方负责先释放上一页。宿主侧 [read] / [readVideo] 自带账号/代际校验。 */
private suspend fun load(
    state: ViewerState,
    row: ChatRow,
    kind: MediaViewerKind,
    read: suspend (ChatRow) -> MediaReader.Result,
    readVideo: (suspend (ChatRow) -> MediaReader.Result)?,
    cache: File,
) {
    var received: MediaReader.Result? = null
    try {
        received = if (kind == MediaViewerKind.VIDEO) {
            readVideo?.invoke(row) ?: throw MediaReader.Unsupported("Video reader is not wired")
        } else {
            read(row)
        }
        currentCoroutineContext().ensureActive()
        if (state.closed) return
        val video = received as? MediaReader.Video
        if (video != null) {
            state.videoFile = video.file
            state.videoDurationMillis = video.seconds.toLong().coerceAtLeast(0L) * 1000L
            state.result = video
            received = null
            return
        }
        val voice = received as? MediaReader.Voice
        if (voice == null) {
            state.result = received
            received = null
            return
        }
        var temporary: File? = null
        var retained = false
        try {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val file = File.createTempFile("voice-preview-", ".wav", cache)
                temporary = file
                file.outputStream().use { it.write(voice.wave) }
                currentCoroutineContext().ensureActive()
            }
            currentCoroutineContext().ensureActive()
            if (!state.closed) {
                state.file = temporary
                state.voiceReady = true
                state.result = voice
                received = null
                retained = true
            }
        } finally {
            if (!retained) temporary?.delete()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: MediaReader.Unsupported) {
        if (!state.closed) state.error = tr("当前版本暂不支持此媒体格式。")
    } catch (_: MediaReader.Rejected) {
        if (!state.closed) state.error = tr("此媒体暂不可用：可能已过期或正在被占用。")
    } catch (_: Exception) {
        if (!state.closed) state.error = tr("无法读取此媒体，可能当前连接不可用。")
    } finally {
        received?.close()
    }
}
