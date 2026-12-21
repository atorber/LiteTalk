package dev.agentwechat.litetalk.moments

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.native.MomentsMediaReader
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** 缩略图缓存：按 Target.key 保存解码后的位图与暂存文件，淘汰时关闭文件并回收位图。 */
internal class MomentThumbnailCache(maxEntries: Int = 48) : LruCache<String, MomentThumbnailCache.Tile>(maxEntries) {
    class Tile(val bitmap: Bitmap, val result: MomentsMediaReader.Result)

    override fun entryRemoved(evicted: Boolean, key: String, oldValue: Tile, newValue: Tile?) {
        oldValue.result.close()
    }

    override fun sizeOf(key: String, value: Tile): Int = 1
}

/** 位图降采样解码：长边不超过 [maxEdge]，由 Rust 侧预览/完整图上限保证单帧尺寸。 */
internal object MomentBitmaps {
    suspend fun decode(file: File, maxEdge: Int): Bitmap? = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

/** 查看器条目：统一朋友圈媒体、评论图片与评论表情的下载目标与展示属性。 */
internal data class MomentViewerItem(
    val key: String,
    val target: MomentsMedia.Target?,
    val aspectRatio: Float,
    val video: Boolean,
    val issue: String?,
) {
    companion object {
        fun of(post: MomentPost, media: MomentMedia): MomentViewerItem = MomentViewerItem(
            key = "post|" + post.id + "|" + post.version + "|" + media.index,
            target = MomentsMedia.target(post, media, preview = false),
            aspectRatio = media.aspectRatio(),
            video = media.isVideo,
            issue = media.sourceIssue.takeIf { it.isNotBlank() && !media.loadable(false) },
        )

        fun commentImage(post: MomentPost, commentIndex: Int, image: MomentCommentImage): MomentViewerItem {
            val target = MomentsMedia.commentImageTarget(post, commentIndex, image, preview = false)
            return MomentViewerItem(
                key = "comment|" + post.id + "|" + post.version + "|" + commentIndex + "|image|" + image.index,
                target = target,
                aspectRatio = image.aspectRatio,
                video = false,
                issue = image.sourceIssue.takeIf { target == null },
            )
        }

        fun commentEmoji(post: MomentPost, commentIndex: Int, emoji: MomentCommentEmoji): MomentViewerItem {
            val target = MomentsMedia.commentEmojiTarget(post, commentIndex, emoji, preview = false)
            return MomentViewerItem(
                key = "comment|" + post.id + "|" + post.version + "|" + commentIndex + "|emoji|" + emoji.index,
                target = target,
                aspectRatio = emoji.aspectOf(),
                video = false,
                issue = tr("表情不可用").takeIf { target == null },
            )
        }
    }
}

/**
 * 朋友圈媒体九宫格（对应 iOS MomentsMediaGridView）：单图最大 228dp，4 图两列 182dp，其余三列 272dp；
 * 超过 9 项可展开到 128 项；元数据未匹配时显示 [MomentPost.mediaNotice]。
 */
@Composable
internal fun MomentMediaGrid(
    post: MomentPost,
    expanded: Boolean,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onOpen: ((MomentViewerItem) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (post.mediaCount == 0) return
    val type = PyTheme.type
    val colors = PyTheme.colors
    if (!post.mediaMatched) {
        Text(tr("{0} 项媒体的元数据未匹配", post.mediaCount) + post.mediaIssue.takeIf(String::isNotBlank)?.let { " · " + it }.orEmpty(), style = type.footnote, color = colors.secondaryText, modifier = modifier)
        return
    }
    var mediaExpanded by remember(post.id) { mutableStateOf(expanded) }
    val visible = post.media.take(MomentDisplayPolicy.visibleCount(post.media.size, mediaExpanded))
    val columns = MomentDisplayPolicy.columns(post.media.size)
    val width = MomentDisplayPolicy.maxGridWidth(post.media.size).dp
    Column(modifier.widthIn(max = width), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (columns == 1) {
            val media = visible.first()
            MomentMediaTile(
                aspectRatio = media.aspectRatio(),
                video = media.isVideo,
                sourceIssue = media.sourceIssue,
                target = MomentsMedia.target(post, media, preview = true),
                thumbnails = thumbnails,
                transport = transport,
                onClick = onOpen?.let { open -> { open(MomentViewerItem.of(post, media)) } },
                modifier = Modifier.width(width),
            )
        } else {
            visible.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { media ->
                        Box(Modifier.weight(1f)) {
                            MomentMediaTile(
                                aspectRatio = media.aspectRatio(),
                                video = media.isVideo,
                                sourceIssue = media.sourceIssue,
                                target = MomentsMedia.target(post, media, preview = true),
                                thumbnails = thumbnails,
                                transport = transport,
                                onClick = onOpen?.let { open -> { open(MomentViewerItem.of(post, media)) } },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (row.size < columns) repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (post.media.size > MomentDisplayPolicy.COLLAPSED_VISIBLE) {
            TextButton(onClick = { mediaExpanded = !mediaExpanded }) {
                Text(if (mediaExpanded) tr("收起媒体") else tr("显示全部 {0} 项媒体", post.media.size), style = type.footnote, color = colors.accent)
            }
        }
    }
}

/** 单个媒体缩略图：取预览（preview=true），视频叠播放标记；点击仅在缩略图就绪后生效。 */
@Composable
internal fun MomentMediaTile(
    aspectRatio: Float,
    video: Boolean,
    target: MomentsMedia.Target?,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    sourceIssue: String = "",
) {
    val aspect = aspectRatio
    val moving = video
    val issueText = sourceIssue
    val colors = PyTheme.colors
    val type = PyTheme.type
    val key = target?.key
    var bitmap by remember(key) { mutableStateOf(key?.let { thumbnails.get(it)?.bitmap }) }
    var loading by remember(key) { mutableStateOf(key != null && bitmap == null) }
    var issue by remember(key) { mutableStateOf<String?>(null) }
    LaunchedEffect(key) {
        if (key == null || target == null || bitmap != null) {
            loading = false
            return@LaunchedEffect
        }
        val tile = thumbnails.get(key)
        if (tile != null) {
            bitmap = tile.bitmap
            loading = false
            return@LaunchedEffect
        }
        loading = true
        try {
            val result = transport?.read(target) ?: throw MomentsMedia.Rejected(tr("媒体下载失败，点此重试"))
            val decoded = MomentBitmaps.decode(result.file, 320)
            if (decoded == null) {
                result.close()
                throw MomentsMedia.Rejected(tr("媒体格式暂不支持"))
            }
            val cached = MomentThumbnailCache.Tile(decoded, result)
            thumbnails.put(key, cached)
            bitmap = decoded
            issue = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = e.message ?: tr("媒体下载失败，点此重试")
        }
        loading = false
    }
    Box(
        modifier
            .aspectRatio(aspect)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.groupedBackground)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick, enabled = bitmap != null) else Modifier)
            .semantics { contentDescription = if (moving) tr("视频") else tr("图片") },
        contentAlignment = Alignment.Center,
    ) {
        val shown = bitmap
        if (shown != null) {
            Image(
                bitmap = shown.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
        if (moving) {
            Icon(
                PyIcons.play,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(36.dp)
                    .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    .padding(4.dp),
            )
        }
        if (loading) Text(tr("正在读取当前媒体…"), style = type.caption, color = colors.secondaryText, textAlign = TextAlign.Center)
        val problem = issue ?: issueText.takeIf { it.isNotBlank() && shown == null }
        if (problem != null) Text(tr("媒体暂不可用"), style = type.caption, color = colors.destructive, textAlign = TextAlign.Center)
    }
}

/** 评论内的图片/表情行（对应 iOS MomentCommentImageTile）：小缩略图，点按进入单条查看器。 */
@Composable
internal fun MomentCommentMedia(
    post: MomentPost,
    commentIndex: Int,
    comment: MomentComment,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onOpen: ((MomentViewerItem) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tiles: List<Pair<MomentViewerItem, Triple<Float, Boolean, String>>> =
        comment.images.map { image ->
            MomentViewerItem.commentImage(post, commentIndex, image) to Triple(image.aspectRatio, false, image.sourceIssue)
        } + comment.emojis.map { emoji ->
            MomentViewerItem.commentEmoji(post, commentIndex, emoji) to Triple(emoji.aspectOf(), false, emoji.label)
        }
    if (tiles.isEmpty()) return
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        tiles.forEach { (item, shape) ->
            MomentMediaTile(
                aspectRatio = shape.first,
                video = shape.second,
                sourceIssue = shape.third,
                target = item.target?.copy(preview = true),
                thumbnails = thumbnails,
                transport = transport,
                onClick = onOpen?.let { open -> { open(item) } },
                modifier = Modifier.size(72.dp),
            )
        }
    }
}

private fun MomentCommentEmoji.aspectOf(): Float {
    val w = width?.takeIf { it > 0 }?.toFloat()
    val h = height?.takeIf { it > 0 }?.toFloat()
    return if (w != null && h != null) w / h else 1f
}

/** 全屏查看器（对应 iOS MomentMediaViewer）：左右滑动，标题「N / M」，仅当前页下载，支持保存到相册。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MomentMediaViewer(
    items: List<MomentViewerItem>,
    initial: Int,
    transport: MomentsMediaTransport,
    onDismiss: () -> Unit,
) {
    if (items.isEmpty()) {
        onDismiss()
        return
    }
    val colors = PyTheme.colors
    val type = PyTheme.type
    val pagerState = rememberPagerState(initialPage = initial.coerceIn(0, items.size - 1)) { items.size }
    val position by remember { derivedStateOf { pagerState.currentPage } }
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text((position + 1).toString() + " / " + items.size, style = type.headline, color = Color.White, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(tr("完成"), color = Color.White) }
            }
            HorizontalPager(state = pagerState, modifier = Modifier.weight(1f).fillMaxWidth()) { page ->
                MomentGalleryPage(item = items[page], selected = page == position, transport = transport)
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(enabled = position > 0, onClick = { scope.launch { pagerState.scrollToPage(position - 1) } }) {
                    Text(tr("上一项媒体"), color = if (position > 0) Color.White else Color.Gray)
                }
                Text(tr("左右滑动查看"), style = type.caption, color = Color.LightGray)
                TextButton(enabled = position + 1 < items.size, onClick = { scope.launch { pagerState.scrollToPage(position + 1) } }) {
                    Text(tr("下一项媒体"), color = if (position + 1 < items.size) Color.White else Color.Gray)
                }
            }
        }
    }
}

@Composable
private fun MomentGalleryPage(item: MomentViewerItem, selected: Boolean, transport: MomentsMediaTransport) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var file by remember(item.key) { mutableStateOf<MomentsMediaReader.Result?>(null) }
    var failure by remember(item.key) { mutableStateOf<String?>(null) }
    var loading by remember(item.key) { mutableStateOf(true) }
    var retry by remember(item.key) { mutableIntStateOf(0) }
    var saveLabel by remember(item.key) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var exportDocument by remember(item.key) { mutableStateOf<MomentsMediaReader.Result?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(MomentAlbumSave.mimeTypeFor(item.video))) { uri ->
        val source = exportDocument
        exportDocument = null
        if (uri != null && source != null) saveLabel = MomentAlbumSave.exportToDocument(context, uri, source)
    }
    DisposableEffect(item.key) {
        onDispose { file?.close() }
    }
    LaunchedEffect(item.key, selected, retry) {
        file?.close()
        file = null
        failure = null
        if (!selected) {
            loading = false
            return@LaunchedEffect
        }
        if (item.target == null) {
            loading = false
            failure = item.issue ?: tr("媒体下载失败，点此重试")
            return@LaunchedEffect
        }
        loading = true
        try {
            file = transport.read(item.target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e.message ?: tr("读取失败，请重试当前项")
        }
        loading = false
    }
    val loaded = file
    val bitmap = remember(loaded) { loaded?.takeIf { it.kind != "video" }?.let { runCatching { MomentAlbumSave.decodeBlocking(it.file, 1600) }.getOrNull() } }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            loaded != null && loaded.kind == "video" -> AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(item.aspectRatio),
                factory = { context -> VideoView(context).apply { setVideoPath(loaded.file.absolutePath); setOnPreparedListener { it.isLooping = false; start() } } },
                onRelease = { it.stopPlayback() },
            )
            loaded != null && bitmap != null -> Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
            loaded != null -> Text(tr("媒体不可用"), color = Color.White)
            failure != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr("媒体暂不可用"), style = type.headline, color = Color.White)
                Text(failure ?: "", style = type.footnote, color = Color.LightGray, textAlign = TextAlign.Center)
                PySecondaryButton(text = tr("重试当前项"), onClick = { retry += 1 })
            }
            loading && selected -> Text(tr("正在读取当前媒体…"), color = Color.White)
            selected -> Text(tr("媒体不可用"), color = Color.White)
        }
        saveLabel?.let { Text(it, color = Color.White, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp)) }
        if (loaded != null) {
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TextButton(onClick = {
                    val outcome = MomentAlbumSave.save(context, loaded)
                    saveLabel = when (outcome) {
                        MomentAlbumSave.Outcome.Saved -> tr("已保存到「照片」")
                        is MomentAlbumSave.Outcome.Failed -> outcome.message
                    }
                }) { Text(tr("保存到「照片」"), color = Color.White) }
                if (saveLabel?.contains("「文件」") == true) {
                    TextButton(onClick = {
                        exportDocument = loaded
                        exportLauncher.launch("LiteTalk-" + loaded.sha256.take(16) + "." + MomentAlbumSave.extensionFor(loaded.kind, loaded.file))
                    }) { Text(tr("存到「文件」"), color = Color.White) }
                }
            }
        }
    }
}

/** 相册写入（对应 iOS PhotosMediaSaveButton）：Android 10+ 走 MediaStore 无需权限；更早系统提示改存到「文件」。 */
internal object MomentAlbumSave {
    sealed interface Outcome {
        object Saved : Outcome
        data class Failed(val message: String) : Outcome
    }

    fun save(context: Context, result: MomentsMediaReader.Result): Outcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return Outcome.Failed(tr("此系统版本无法直接写入相册，可改存到「文件」。"))
        }
        val video = result.kind == "video"
        val resolver = context.contentResolver
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val name = "LiteTalk-" + result.sha256.take(16) + "." + extensionFor(result.kind, result.file)
        val values = ContentValues()
        values.put(MediaStore.MediaColumns.DISPLAY_NAME as String, name)
        values.put(MediaStore.MediaColumns.MIME_TYPE as String, mimeTypeFor(video))
        values.put(MediaStore.MediaColumns.RELATIVE_PATH as String, if (video) "Movies/LiteTalk" else "Pictures/LiteTalk")
        values.put(MediaStore.MediaColumns.IS_PENDING as String, 1)
        val uri: Uri = try {
            resolver.insert(collection, values) ?: return Outcome.Failed(tr("保存到相册失败"))
        } catch (e: SecurityException) {
            return Outcome.Failed(tr("没有「照片」添加权限。可在系统设置中授权，或改存到「文件」。"))
        }
        try {
            resolver.openOutputStream(uri)?.use { out -> result.file.inputStream().use { it.copyTo(out) } } ?: throw IOException("openOutputStream")
            val ready = ContentValues()
            ready.put(MediaStore.MediaColumns.IS_PENDING as String, 0)
            resolver.update(uri, ready, null, null)
        } catch (e: IOException) {
            resolver.delete(uri, null, null)
            return Outcome.Failed(tr("保存到相册失败"))
        }
        MediaScannerConnection.scanFile(context, arrayOf(name), arrayOf(mimeTypeFor(video)), null)
        return Outcome.Saved
    }

    fun exportToDocument(context: Context, uri: Uri, result: MomentsMediaReader.Result): String = try {
        context.contentResolver.openOutputStream(uri)?.use { out -> result.file.inputStream().use { it.copyTo(out) } }
            ?: throw IOException("openOutputStream")
        tr("已存到「文件」")
    } catch (e: IOException) {
        tr("写入文件失败")
    }

    fun mimeTypeFor(video: Boolean): String = if (video) "video/mp4" else "image/jpeg"

    fun extensionFor(kind: String, file: File): String = when {
        kind == "video" -> "mp4"
        isPng(file) -> "png"
        isGif(file) -> "gif"
        isWebP(file) -> "webp"
        else -> "jpg"
    }

    private fun isPng(file: File) = file.inputStream().use { input ->
        val head = ByteArray(8)
        input.read(head) == 8 && head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() && head[2] == 'N'.code.toByte() && head[3] == 'G'.code.toByte()
    }

    private fun isGif(file: File) = file.inputStream().use { input ->
        val head = ByteArray(6)
        input.read(head) == 6 && head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte() && head[2] == 'F'.code.toByte()
    }

    private fun isWebP(file: File) = file.inputStream().use { input ->
        val head = ByteArray(12)
        input.read(head) == 12 && head[8] == 'W'.code.toByte() && head[9] == 'E'.code.toByte() && head[10] == 'B'.code.toByte() && head[11] == 'P'.code.toByte()
    }

    /** 仅在 Composable 之外同步解码（remember 内）；失败返回 null。 */
    fun decodeBlocking(file: File, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxEdge) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
