package dev.agentwechat.litetalk.chat

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/** 媒体准备结果：Picture/Video/File 携带可直接提交的二进制，Failed 携带用户可读原因。 */
internal sealed interface MediaReady {
    data class Picture(val jpeg: ByteArray) : MediaReady
    data class Video(val movie: ByteArray, val poster: ByteArray, val seconds: Int) : MediaReady
    data class File(val name: String, val bytes: ByteArray) : MediaReady
    data class Failed(val reason: String) : MediaReady
}

/**
 * 发送前的媒体整备：ContentResolver 读 Uri → 可发送的字节（图片 JPEG 压缩、视频封面、
 * 文件字节 + 展示名）。失败返回用户可读原因，不触碰出站队列——入队与否由 InboxController 决定。
 */
internal object ChatOutgoingMedia {

    /** 语音规格：16 kHz mono s16le，与 Rust voices::encode 的输入一致。 */
    const val VOICE_SAMPLE_RATE = 16_000

    /**
     * 图片压缩阶梯（长边上限 × JPEG 质量）：iOS 同款。任一档产出 ≤4 MiB 即返回，
     * 阶梯本身保证长边 ≤4096（第一档 2400 就已低于该上限）。
     */
    private val pictureLadder = listOf(2400 to 89, 1800 to 80, 1200 to 73)

    suspend fun preparePicture(resolver: ContentResolver, uri: Uri): MediaReady = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return@withContext MediaReady.Failed(tr("无法读取图片。"))
        }
        // 先按 2 的幂降采样，避免为超大原图一次性分配整块位图。
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= pictureLadder.first().first) sample *= 2
        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decode) }
        }.getOrNull() ?: return@withContext MediaReady.Failed(tr("无法解码图片。"))
        var candidate = bitmap
        for ((maxEdge, quality) in pictureLadder) {
            candidate = scaleToLongEdge(candidate, maxEdge)
            val jpeg = encodeJpeg(candidate, quality)
            if (MediaSendRequests.pictureBytesReason(jpeg) == null) {
                return@withContext MediaReady.Picture(jpeg)
            }
        }
        return@withContext MediaReady.Failed(tr("图片过大，无法压缩到可发送大小。"))
    }

    /** 视频：只读不转码——超限/非 MP4 直接给出原因；封面取 0 秒帧。 */
    suspend fun prepareVideo(context: Context, uri: Uri): MediaReady = withContext(Dispatchers.IO) {
        val movie = runCatching {
            context.contentResolver.openInputStream(uri)?.use { readBytesCapped(it, MediaSendRequests.MAX_VIDEO_BYTES) }
        }.getOrNull() ?: return@withContext MediaReady.Failed(tr("无法读取视频。"))
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durationMs <= 0) return@withContext MediaReady.Failed(tr("无法读取视频时长。"))
            val seconds = ((durationMs + 999) / 1000).toInt()
            if (seconds > MediaSendRequests.MAX_VIDEO_SECONDS) {
                return@withContext MediaReady.Failed(tr("视频最长 {0} 秒，请剪辑后再发送。", MediaSendRequests.MAX_VIDEO_SECONDS))
            }
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return@withContext MediaReady.Failed(tr("无法读取视频画面。"))
            val poster = encodePoster(frame)
            val clamped = seconds.coerceIn(1, MediaSendRequests.MAX_VIDEO_SECONDS)
            when (val reason = MediaSendRequests.videoBytesReason(movie, poster, clamped)) {
                null -> MediaReady.Video(movie, poster, clamped)
                else -> MediaReady.Failed(reason)
            }
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun prepareFile(resolver: ContentResolver, uri: Uri): MediaReady = withContext(Dispatchers.IO) {
        val name = displayName(resolver, uri) ?: return@withContext MediaReady.Failed(tr("无法读取文件信息。"))
        val bytes = runCatching {
            resolver.openInputStream(uri)?.use { readBytesCapped(it, MediaSendRequests.MAX_FILE_BYTES) }
        }.getOrNull() ?: return@withContext MediaReady.Failed(tr("无法读取文件。"))
        when (val reason = MediaSendRequests.fileBytesReason(bytes, name)) {
            null -> MediaReady.File(name, bytes)
            else -> MediaReady.Failed(reason)
        }
    }

    /** 读取最多 cap+1 字节后即停：超大文件不必读完整份就能判超限。 */
    private fun readBytesCapped(stream: InputStream, cap: Int): ByteArray {
        val output = ByteArrayOutputStream(64 * 1024)
        val chunk = ByteArray(64 * 1024)
        while (true) {
            val read = stream.read(chunk)
            if (read < 0) break
            output.write(chunk, 0, read)
            if (output.size() > cap) break
        }
        return output.toByteArray()
    }

    private fun encodeJpeg(bitmap: Bitmap, qualityPercent: Int): ByteArray {
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, qualityPercent, output)
        return output.toByteArray()
    }

    /** 封面：q83 起步，超 192 KiB 降档、不足 4 KiB 提档；最终裁决交给 Rust 侧上限。 */
    private fun encodePoster(frame: Bitmap): ByteArray {
        val scaled = scaleToLongEdge(frame, MediaSendRequests.POSTER_MAX_EDGE)
        var jpeg = encodeJpeg(scaled, 83)
        if (jpeg.size > MediaSendRequests.MAX_POSTER_BYTES) {
            jpeg = encodeJpeg(scaled, 70)
        } else if (jpeg.size < MediaSendRequests.MIN_POSTER_BYTES) {
            jpeg = encodeJpeg(scaled, 95)
        }
        return jpeg
    }

    private fun scaleToLongEdge(source: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(source.width, source.height)
        if (longEdge <= maxEdge) return source
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            source,
            (source.width * ratio).roundToInt().coerceAtLeast(1),
            (source.height * ratio).roundToInt().coerceAtLeast(1),
            true,
        )
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? {
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index)?.let { return it }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }
}

/**
 * 语音采集：AudioRecord 16 kHz mono s16le，最长 60 秒（到顶后采集线程自行收尾）。
 * 权限（RECORD_AUDIO）由 UI 层在 start 前申请；未授权时 AudioRecord 无法初始化，
 * start() 把它翻译成用户可读的原因。
 */
internal class VoiceCapture {
    private val lock = Any()
    private val pcm = ByteArrayOutputStream()
    private var recorder: AudioRecord? = null
    private var worker: Thread? = null
    private var stopping = false

    fun active(): Boolean = synchronized(lock) { worker != null }

    /** 返回 null 表示开始成功；返回值为失败原因。 */
    fun start(): String? {
        synchronized(lock) {
            if (worker != null) return null
            pcm.reset()
            val minBuffer = AudioRecord.getMinBufferSize(
                ChatOutgoingMedia.VOICE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) return tr("无法初始化录音设备。")
            val record = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    ChatOutgoingMedia.VOICE_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuffer * 2,
                )
            }.getOrNull() ?: return tr("无法初始化录音设备，请检查麦克风权限。")
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return tr("无法初始化录音设备，请检查麦克风权限。")
            }
            recorder = record
            stopping = false
            record.startRecording()
            worker = Thread {
                val chunk = ByteArray(minBuffer)
                while (!stopping) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read <= 0) break
                    synchronized(pcm) {
                        if (pcm.size() < MediaSendRequests.MAX_VOICE_BYTES) {
                            pcm.write(chunk, 0, read)
                        }
                    }
                    if (pcm.size() >= MediaSendRequests.MAX_VOICE_BYTES) break
                }
            }.also { it.start() }
        }
        return null
    }

    /** 结束并返回已采集的 PCM（可能为空，校验交给 MediaSendRequests.voiceBytesReason）。 */
    fun stop(): ByteArray = finish()

    /** 放弃当前录音并释放设备；同样返回字节以让调用方统一处理。 */
    fun cancel(): ByteArray = finish()

    private fun finish(): ByteArray {
        val thread: Thread?
        val record: AudioRecord?
        synchronized(lock) {
            stopping = true
            thread = worker
            record = recorder
            worker = null
            recorder = null
        }
        // 先 stop() 让阻塞中的 read 立即返回，再等线程退出、释放设备。
        runCatching { record?.stop() }
        runCatching { thread?.join(2_000) }
        runCatching { record?.release() }
        return synchronized(pcm) { pcm.toByteArray() }
    }
}
