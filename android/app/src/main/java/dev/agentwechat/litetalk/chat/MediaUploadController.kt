package dev.agentwechat.litetalk.chat

import java.security.MessageDigest

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.native.RustSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 聊天富媒体与扩展能力宿主接口（Batch 1）。
 * 所有参数均有默认值或可空，保证不破坏已有单测与预览入口。
 */
internal class ChatRichSendHost(
    val account: String,
    val sendPicture: suspend (recipient: String, jpeg: ByteArray, quote: QuoteTarget?) -> JSONObject,
    val sendOriginalPicture: suspend (
        recipient: String,
        jpeg: ByteArray,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget?,
    ) -> JSONObject,
    val sendVideo: suspend (recipient: String, movie: ByteArray, poster: ByteArray, durationSeconds: Int, quote: QuoteTarget?) -> JSONObject,
    val sendOriginalVideo: (suspend (
        recipient: String,
        movie: ByteArray,
        poster: ByteArray,
        durationSeconds: Int,
        displayName: String,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget?,
    ) -> JSONObject)? = null,
    val sendVoice: suspend (recipient: String, pcm16kMono: ByteArray, quote: QuoteTarget?) -> JSONObject,
    val sendFile: suspend (recipient: String, name: String, sourceFile: File, byteCount: Long, sha256: String) -> JSONObject,
    val sendSticker: suspend (recipient: String, gifBytes: ByteArray, quote: QuoteTarget?) -> JSONObject,
    val savePreparedSticker: (suspend (gifBytes: ByteArray) -> JSONObject)? = null,
    val downloadStickerPack: (suspend (packId: String) -> ByteArray?)? = null,
    val sendTextWithMentions: (suspend (recipient: String, body: String, mentions: List<String>, mentionAll: Boolean, quote: QuoteTarget?) -> JSONObject)? = null,
    val callFeature: suspend (JSONObject) -> JSONObject,
    val loadLibrarySticker: suspend (JSONObject) -> Pair<Int, ByteArray?>,
    val knownContacts: () -> List<Pair<String, String>> = { emptyList() },
    val groupMembers: (String) -> List<Pair<String, String>> = { emptyList() },
    val onOpenGroupManagement: ((String) -> Unit)? = null,
    val onOpenContactProfile: ((String) -> Unit)? = null,
    val onOpenWebUrl: ((String, String) -> Unit)? = null,
)

/**
 * 媒体读取、压缩、封面提取、文件摘要与 16 kHz PCM 语音录制工具。
 */
internal object ChatMediaPreparer {
    private const val MAX_IMAGE_EDGE = 1920
    private const val MAX_INLINE_VIDEO_BYTES = 24 * 1024 * 1024
    private const val MAX_FILE_BYTES = 100L * 1024L * 1024L

    data class PreparedImage(
        val jpeg: ByteArray,
        val originalTempFile: File?,
        val originalByteCount: Long,
        val originalSha256: String?,
    )

    data class PreparedVideo(
        val movieBytes: ByteArray,
        val posterJpeg: ByteArray,
        val durationSeconds: Int = 1,
        val displayName: String = "video.mp4",
        val originalTempFile: File? = null,
        val originalByteCount: Long = 0L,
        val originalSha256: String? = null,
    )

    data class PreparedFile(
        val displayName: String,
        val tempFile: File,
        val byteCount: Long,
        val sha256: String,
    )

    suspend fun prepareImage(
        context: Context,
        uri: Uri,
        keepOriginal: Boolean,
    ): PreparedImage? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val raw = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
        if (raw.isEmpty()) return@withContext null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val maxEdge = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxEdge / sample > MAX_IMAGE_EDGE * 2) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOpts) ?: return@withContext null
        val scaled = scaleBitmapIfNeeded(decoded, MAX_IMAGE_EDGE)
        val jpeg = ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)
            out.toByteArray()
        }
        if (scaled !== decoded) scaled.recycle()
        decoded.recycle()

        if (!keepOriginal) {
            return@withContext PreparedImage(jpeg, null, raw.size.toLong(), null)
        }
        val cacheDir = File(context.cacheDir, "upload_staging").apply { mkdirs() }
        val staged = File.createTempFile("orig_", ".bin", cacheDir)
        staged.writeBytes(raw)
        val digest = sha256Hex(raw)
        PreparedImage(jpeg, staged, raw.size.toLong(), digest)
    }

    suspend fun prepareVideo(
        context: Context,
        uri: Uri,
        keepOriginal: Boolean = false,
    ): PreparedVideo? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val displayName = queryDisplayName(context, uri).ifBlank { "video.mp4" }
        val durationSeconds = extractVideoDurationSeconds(context, uri)
        val poster = extractVideoPoster(context, uri) ?: fallbackPosterJpeg()
        if (keepOriginal) {
            val cacheDir = File(context.cacheDir, "upload_staging").apply { mkdirs() }
            val staged = File.createTempFile("orig_vid_", ".mp4", cacheDir)
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val ok = resolver.openInputStream(uri)?.use { input ->
                staged.outputStream().use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_FILE_BYTES) {
                            staged.delete()
                            return@withContext null
                        }
                        md.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                }
                true
            } ?: false
            if (!ok || total <= 0L) {
                staged.delete()
                return@withContext null
            }
            val previewBytes = if (total <= MAX_INLINE_VIDEO_BYTES) staged.readBytes() else ByteArray(0)
            val digest = md.digest().joinToString("") { "%02x".format(it) }
            return@withContext PreparedVideo(
                movieBytes = previewBytes,
                posterJpeg = poster,
                durationSeconds = durationSeconds,
                displayName = displayName,
                originalTempFile = staged,
                originalByteCount = total,
                originalSha256 = digest,
            )
        }
        val bytes = resolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_INLINE_VIDEO_BYTES) return@withContext null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return@withContext null
        if (bytes.isEmpty()) return@withContext null

        PreparedVideo(
            movieBytes = bytes,
            posterJpeg = poster,
            durationSeconds = durationSeconds,
            displayName = displayName,
        )
    }

    private fun extractVideoDurationSeconds(context: Context, uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ((ms + 500L) / 1000L).toInt().coerceIn(1, 3600)
        } catch (_: Throwable) {
            1
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun prepareFile(context: Context, uri: Uri): PreparedFile? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val displayName = queryDisplayName(context, uri).ifBlank { "attachment.bin" }
        val cacheDir = File(context.cacheDir, "upload_staging").apply { mkdirs() }
        val staged = File.createTempFile("file_", ".bin", cacheDir)
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val ok = resolver.openInputStream(uri)?.use { input ->
            staged.outputStream().use { output ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_FILE_BYTES) {
                        staged.delete()
                        return@withContext null
                    }
                    md.update(buf, 0, n)
                    output.write(buf, 0, n)
                }
            }
            true
        } ?: false
        if (!ok || total <= 0L) {
            staged.delete()
            return@withContext null
        }
        PreparedFile(displayName, staged, total, md.digest().joinToString("") { "%02x".format(it) })
    }

    private fun extractVideoPoster(context: Context, uri: Uri): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val scaled = scaleBitmapIfNeeded(frame, 640)
            val jpeg = ByteArrayOutputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
                out.toByteArray()
            }
            if (scaled !== frame) scaled.recycle()
            frame.recycle()
            jpeg
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun fallbackPosterJpeg(): ByteArray {
        val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    private fun scaleBitmapIfNeeded(source: Bitmap, maxEdge: Int): Bitmap {
        val w = source.width
        val h = source.height
        val longest = max(w, h)
        if (longest <= maxEdge) return source
        val scale = maxEdge.toFloat() / longest.toFloat()
        return Bitmap.createScaledBitmap(
            source,
            max(1, (w * scale).toInt()),
            max(1, (h * scale).toInt()),
            true,
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name.trim().take(200)
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/')?.take(200).orEmpty()
    }

    fun sha256Hex(bytes: ByteArray): String =
        dev.agentwechat.litetalk.security.sha256Hex(bytes)

    /** Helper to build PictureInput / FileSubmissionInput JSON expected by Rust bridge. */
    fun pictureControl(
        account: String,
        recipient: String,
        quote: QuoteTarget? = null,
    ): JSONObject = JSONObject()
        .put("operation", ChatRequests.newOperation())
        .put("account", account)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", ChatRequests.newClientID())
        .put("created_at", System.currentTimeMillis() / 1000L)
        .also { obj ->
            if (quote != null) {
                obj.put("quote_server_id", quote.serverID)
                obj.put("quote_created_at", (quote.sentAt.let { if (it > 10_000_000_000L) it / 1000L else it }).coerceAtLeast(1L))
                val partial = quote.partialText
                if (!partial.isNullOrEmpty() && partial != quote.body && quote.body.contains(partial)) {
                    obj.put("quote_body", quote.body)
                    obj.put("quote_partial_text", partial)
                }
            }
        }

    fun originalPictureControl(
        account: String,
        recipient: String,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget? = null,
    ): JSONObject = JSONObject()
        .put("picture", pictureControl(account, recipient, quote))
        .put("byte_count", byteCount)
        .put("sha256", sha256)

    fun videoControl(
        account: String,
        recipient: String,
        durationSeconds: Int,
        quote: QuoteTarget? = null,
    ): JSONObject = pictureControl(account, recipient, quote)
        .put("seconds", durationSeconds.coerceIn(1, 3600))

    fun originalVideoControl(
        account: String,
        recipient: String,
        durationSeconds: Int,
        name: String,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget? = null,
    ): JSONObject = JSONObject()
        .put("video", videoControl(account, recipient, durationSeconds, quote))
        .put("name", name.ifBlank { "video.mp4" })
        .put("byte_count", byteCount)
        .put("sha256", sha256)

    fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    fun fileControl(account: String, recipient: String, name: String): JSONObject = JSONObject()
        .put("operation", ChatRequests.newOperation())
        .put("account", account)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", ChatRequests.newClientID())
        .put("created_at", System.currentTimeMillis() / 1000L)
        .put("name", name)

    fun diskFileControl(
        account: String,
        recipient: String,
        name: String,
        byteCount: Long,
        sha256: String,
    ): JSONObject = fileControl(account, recipient, name)
        .put("byte_count", byteCount)
        .put("sha256", sha256)

    fun sendShareRequest(
        account: String,
        recipient: String,
        title: String,
        url: String,
        summary: String?,
        thumbnailUrl: String?,
    ): JSONObject = JSONObject()
        .put("action", "send_share")
        .put("operation", ChatRequests.newOperation())
        .put("account", account)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", ChatRequests.newClientID())
        .put("created_at", System.currentTimeMillis() / 1000L)
        .put(
            "card",
            JSONObject()
                .put("title", title.trim())
                .put("url", url.trim())
                .also { card ->
                    summary?.trim()?.takeIf { it.isNotEmpty() }?.let { card.put("summary", it) }
                    thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { card.put("thumbnail_url", it) }
                },
        )

    fun sendMusicCardRequest(
        account: String,
        recipient: String,
        title: String,
        singer: String?,
        url: String,
        dataUrl: String?,
        coverUrl: String?,
    ): JSONObject = JSONObject()
        .put("action", "send_music_card")
        .put("operation", ChatRequests.newOperation())
        .put("account", account)
        .put("recipient", recipient)
        .put("confirmed_recipient", recipient)
        .put("client_id", ChatRequests.newClientID())
        .put("created_at", System.currentTimeMillis() / 1000L)
        .put(
            "card",
            JSONObject()
                .put("subtype", 3)
                .put("title", title.trim())
                .put("url", url.trim())
                .also { card ->
                    singer?.trim()?.takeIf { it.isNotEmpty() }?.let { card.put("singer", it) }
                    dataUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { card.put("data_url", it) }
                    coverUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { card.put("cover_url", it) }
                },
        )

    fun sendContactCardRequest(
        recipient: String,
        contactUsername: String,
        nicknameHint: String?,
    ): JSONObject = JSONObject()
        .put("action", "send_contact_card")
        .put("recipient", recipient)
        .put("contact_username", contactUsername)
        .put("client_id", ChatRequests.newClientID())
        .put("created_at", System.currentTimeMillis() / 1000L)
        .also { obj ->
            val hint = nicknameHint?.trim()?.takeIf { it.isNotEmpty() }
            if (hint != null) {
                obj.put("nickname_hint", JSONObject().put("nickname", hint))
            }
        }

    fun sendGroupNoteRequest(
        chatUsername: String,
        title: String,
        entries: List<Triple<String, String, String>>,
    ): JSONObject {
        val arr = JSONArray()
        entries.forEach { (content, username, ts) ->
            arr.put(JSONArray().put(content).put(username).put(ts))
        }
        return JSONObject()
            .put("action", "send_group_note")
            .put("chat_username", chatUsername)
            .put("title", title.trim())
            .put("entries", arr)
    }

    fun sendPatRequest(chatUsername: String, pattedUsername: String): JSONObject = JSONObject()
        .put("action", "send_pat")
        .put("chat_username", chatUsername)
        .put("patted_username", pattedUsername)

    /** Open source + journal FDs and invoke [RustSession.sendFileFromFd] safely. */
    suspend fun uploadFileUsingSession(
        context: Context,
        session: RustSession,
        account: String,
        recipient: String,
        name: String,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
    ): JSONObject {
        if (byteCount <= 8 * 1024 * 1024L) {
            val bytes = withContext(Dispatchers.IO) { sourceFile.readBytes() }
            return session.sendFile(fileControl(account, recipient, name), bytes)
        }
        val journalFile = File.createTempFile("upload_journal_", ".bin", context.cacheDir)
        return MediaNative.Transfer().use { token ->
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { srcPfd ->
                ParcelFileDescriptor.open(
                    journalFile,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE,
                ).use { journalPfd ->
                    try {
                        session.sendFileFromFd(
                            diskFileControl(account, recipient, name, byteCount, sha256),
                            srcPfd.fd,
                            journalPfd.fd,
                            token,
                        )
                    } finally {
                        journalFile.delete()
                    }
                }
            }
        }
    }

    suspend fun uploadOriginalPictureUsingSession(
        context: Context,
        session: RustSession,
        account: String,
        recipient: String,
        jpeg: ByteArray,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget?,
    ): JSONObject {
        val journalFile = File.createTempFile("orig_pic_journal_", ".bin", context.cacheDir)
        return MediaNative.Transfer().use { token ->
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { srcPfd ->
                ParcelFileDescriptor.open(
                    journalFile,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE,
                ).use { journalPfd ->
                    try {
                        session.sendOriginalPicture(
                            originalPictureControl(account, recipient, byteCount, sha256, quote),
                            jpeg,
                            srcPfd.fd,
                            journalPfd.fd,
                            token,
                        )
                    } finally {
                        journalFile.delete()
                    }
                }
            }
        }
    }

    suspend fun uploadOriginalVideoUsingSession(
        context: Context,
        session: RustSession,
        account: String,
        recipient: String,
        movie: ByteArray,
        poster: ByteArray,
        durationSeconds: Int,
        displayName: String,
        sourceFile: File,
        byteCount: Long,
        sha256: String,
        quote: QuoteTarget? = null,
    ): JSONObject {
        val journalFile = File.createTempFile("orig_vid_journal_", ".bin", context.cacheDir)
        return MediaNative.Transfer().use { token ->
            ParcelFileDescriptor.open(sourceFile, ParcelFileDescriptor.MODE_READ_ONLY).use { srcPfd ->
                ParcelFileDescriptor.open(
                    journalFile,
                    ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE,
                ).use { journalPfd ->
                    try {
                        session.sendOriginalVideo(
                            originalVideoControl(account, recipient, durationSeconds, displayName, byteCount, sha256, quote),
                            movie,
                            poster,
                            srcPfd.fd,
                            journalPfd.fd,
                            token,
                        )
                    } finally {
                        journalFile.delete()
                    }
                }
            }
        }
    }
}

/**
 * 16 kHz / 16-bit / 单声道 PCM 语音采集器（最长 60 秒），直接对接 `xm_session_send_voice`。
 */
internal class VoicePcmRecorder(private val context: Context) {
    private var recorder: AudioRecord? = null
    private var recordJob: Job? = null
    private val buffer = ByteArrayOutputStream()
    private var startedAtMs: Long = 0L

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start(
        scope: CoroutineScope,
        onElapsedSeconds: (Int) -> Unit,
        onLimitReached: () -> Unit,
        onAmplitude: ((Float) -> Unit)? = null,
    ): Boolean {
        if (!hasPermission()) return false
        stopAndDiscard()
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val audio = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
        } catch (_: Throwable) {
            return false
        }
        if (audio.state != AudioRecord.STATE_INITIALIZED) {
            audio.release()
            return false
        }
        recorder = audio
        buffer.reset()
        startedAtMs = System.currentTimeMillis()
        audio.startRecording()

        recordJob = scope.launch(Dispatchers.IO) {
            val chunk = ByteArray(1600) // 50ms @ 16kHz 16-bit mono
            val maxBytes = sampleRate * 2 * 60 // 60 seconds
            var lastSec = -1
            while (isActive && recorder === audio) {
                val read = audio.read(chunk, 0, chunk.size)
                if (read > 0) {
                    synchronized(buffer) {
                        val remain = maxBytes - buffer.size()
                        if (remain > 0) {
                            buffer.write(chunk, 0, min(read, remain))
                        }
                    }
                    if (onAmplitude != null && read >= 2) {
                        var sumSq = 0.0
                        val samples = read / 2
                        var i = 0
                        while (i + 1 < read) {
                            val sample = ((chunk[i + 1].toInt() shl 8) or (chunk[i].toInt() and 0xff)).toShort().toDouble()
                            sumSq += sample * sample
                            i += 2
                        }
                        val rms = kotlin.math.sqrt(sumSq / samples.coerceAtLeast(1))
                        val normalized = (rms / 9000.0).toFloat().coerceIn(0.08f, 1f)
                        withContext(Dispatchers.Main) { onAmplitude(normalized) }
                    }
                }
                val sec = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt().coerceIn(0, 60)
                if (sec != lastSec) {
                    lastSec = sec
                    withContext(Dispatchers.Main) { onElapsedSeconds(sec) }
                }
                if (synchronized(buffer) { buffer.size() >= maxBytes }) {
                    withContext(Dispatchers.Main) { onLimitReached() }
                    break
                }
            }
        }
        return true
    }

    fun stopAndTakePcm(): ByteArray? {
        recordJob?.cancel()
        recordJob = null
        val audio = recorder
        recorder = null
        if (audio != null) {
            runCatching { audio.stop() }
            runCatching { audio.release() }
        }
        val bytes = synchronized(buffer) { buffer.toByteArray() }
        buffer.reset()
        // At least 0.4s of 16kHz 16-bit PCM (~12.8 KB)
        return if (bytes.size >= 12_800) bytes else null
    }

    fun stopAndDiscard() {
        recordJob?.cancel()
        recordJob = null
        val audio = recorder
        recorder = null
        if (audio != null) {
            runCatching { audio.stop() }
            runCatching { audio.release() }
        }
        synchronized(buffer) { buffer.reset() }
    }
}
