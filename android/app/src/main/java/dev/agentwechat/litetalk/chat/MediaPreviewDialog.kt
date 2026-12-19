package dev.agentwechat.litetalk.chat

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.agentwechat.litetalk.native.MediaReader

/**
 * 全屏媒体查看器入口。旧调用点（只传 row / read / onDismiss）行为不变：
 * 兄弟列表为空时退化为单张。
 *
 * @param siblings 同一会话里可预览的兄弟媒体行（按消息时间正序）；只用于左右翻页
 *   与胶片条。调用方按需传入，传空列表等价于单张查看。
 * @param initialIndex 打开时的页下标；缺省时按 [row] 定位，找不到就用最后一页
 *   （即刚打开的那条）。越界值收拢到合法范围。
 * @param read 宿主侧的有界读取（账号/代际校验仍在宿主里完成）。图片与语音走这里。
 * @param readVideo 视频页的宿主读取；缺省时视频行仍能进入查看器，但只显示
 *   「当前版本暂不支持此媒体格式。」，不会发起任何下载。
 * @param readThumbnail 胶片条缩略图的宿主读取；缺省或返回 null 时回退「图标 + 序号」。
 *   走 `MediaReader.readThumbnail`（≤128px、独立小容量 LRU），不占全图预算。
 */
@Composable
internal fun MediaPreviewDialog(
    row: ChatRow,
    read: suspend (ChatRow) -> MediaReader.Result,
    onDismiss: () -> Unit,
    siblings: List<ChatRow> = emptyList(),
    initialIndex: Int? = null,
    readVideo: (suspend (ChatRow) -> MediaReader.Result)? = null,
    readThumbnail: (suspend (ChatRow) -> Bitmap?)? = null,
) {
    val items = remember(row.id, row.payload, siblings) { MediaViewerItems.collect(siblings, row) }
    // 不可预览的行（无 attachedImage/attachedVoice/可播放 attachedVideo 或已撤回）不打开空查看器。
    if (items.isEmpty()) return
    val located = MediaViewerItems.indexOf(items, row.id).takeIf { it >= 0 } ?: items.lastIndex
    MediaViewer(
        items = items,
        initialIndex = initialIndex?.let { MediaViewerItems.clampIndex(items, it) } ?: located,
        read = read,
        onClose = onDismiss,
        readVideo = readVideo,
        readThumbnail = readThumbnail,
    )
}
