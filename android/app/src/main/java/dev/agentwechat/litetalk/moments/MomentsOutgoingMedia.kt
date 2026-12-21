package dev.agentwechat.litetalk.moments

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/** P06 发表专用的本机媒体整备结果（与 send_* 通道无关）。 */
internal sealed interface MomentsMediaReady {
    class Picture(val jpeg: ByteArray) : MomentsMediaReady
    class Video(val draft: MomentsVideoDraft) : MomentsMediaReady
    class Rejected(val reason: String) : MomentsMediaReady
}

/**
 * 朋友圈出站媒体整备：图片一律重编码为 JPEG（远端硬校验 FFD8FF/FFD9 且不超过 4 MiB，
 * 因此 PNG/GIF/WebP 都必须转码，不能照搬 iOS 的「原样上传」分支）；视频不转码，
 * 只接受 MP4 并用 MediaMetadataRetriever 抽 0 秒帧压成 JPEG 封面。
 */
internal object MomentsOutgoingMedia {
    private const val SOURCE_BITMAP_EDGE = 4096
    private const val POSTER_EDGE = 320
    private const val POSTER_QUALITY = 83

    suspend fun picture(context: Context, uri: Uri): MomentsMediaReady = withContext(Dispatchers.IO) {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return@withContext MomentsMediaReady.Rejected(tr("无法读取这张图片。"))
            }
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / sample > SOURCE_BITMAP_EDGE) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val source = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return@withContext MomentsMediaReady.Rejected(tr("无法读取这张图片。"))
            var jpeg: ByteArray? = null
            try {
                for (step in listOf(2400 to 89, 1800 to 80, 1200 to 73)) {
                    val scaled = scaleTo(source, step.first)
                    val encoded = encodeJpeg(scaled, step.second)
                    if (scaled !== source) scaled.recycle()
                    if (encoded.size <= MomentsPublish.MAX_IMAGE_BYTES) {
                        jpeg = encoded
                        break
                    }
                }
            } finally {
                source.recycle()
            }
            val bytes = jpeg
            if (bytes == null) {
                MomentsMediaReady.Rejected(tr("图片压缩后仍超过 4 MiB。"))
            } else {
                MomentsMediaReady.Picture(bytes)
            }
        } catch (failure: Exception) {
            MomentsMediaReady.Rejected(failure.message ?: tr("无法整备这张图片。"))
        }
    }

    suspend fun video(context: Context, uri: Uri): MomentsMediaReady = withContext(Dispatchers.IO) {
        try {
            val movie = readCapped(context, uri, MomentsPublish.MAX_VIDEO_BYTES)
                ?: return@withContext MomentsMediaReady.Rejected(tr("视频需小于 16 MiB。"))
            if (!MomentsPublish.isMp4(movie)) {
                return@withContext MomentsMediaReady.Rejected(tr("只支持 MP4 视频（本机不做转码）。"))
            }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val millis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val seconds = ((millis + 999) / 1000).toInt()
                if (seconds < 1 || seconds > MomentsPublish.MAX_VIDEO_SECONDS) {
                    return@withContext MomentsMediaReady.Rejected(tr("视频时长需在 1–120 秒之间。"))
                }
                val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: return@withContext MomentsMediaReady.Rejected(tr("无法生成视频封面。"))
                val poster = posterJpeg(frame)
                   ?: return@withContext MomentsMediaReady.Rejected(tr("视频封面过大，无法使用。"))
                MomentsMediaReady.Video(MomentsVideoDraft(movie, poster, seconds))
            } finally {
                retriever.release()
            }
        } catch (failure: Exception) {
            MomentsMediaReady.Rejected(failure.message ?: tr("无法整备这个视频。"))
        }
    }

    private fun scaleTo(source: Bitmap, edge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= edge) return source
        val ratio = edge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            source,
            max(1, (source.width * ratio).roundToInt()),
            max(1, (source.height * ratio).roundToInt()),
            true,
        )
    }

    private fun encodeJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private fun posterJpeg(frame: Bitmap): ByteArray? {
        var candidate: ByteArray? = null
        var bitmap = frame
        try {
            for (step in listOf(POSTER_EDGE to POSTER_QUALITY, 260 to 75, 200 to 70)) {
                val scaled = scaleTo(bitmap, step.first)
                val encoded = encodeJpeg(scaled, step.second)
                if (scaled !== bitmap) scaled.recycle()
                if (encoded.size <= MomentsPublish.MAX_POSTER_BYTES && encoded.size >= MomentsPublish.MIN_POSTER_BYTES) {
                    candidate = encoded
                    break
                }
            }
        } finally {
            frame.recycle()
        }
        return candidate
    }

    private fun readCapped(context: Context, uri: Uri, limit: Int): ByteArray? {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > limit) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }
        return null
    }
}
