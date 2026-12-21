package dev.agentwechat.litetalk.native

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads only message-bound projections stored by this app. Host must verify its
 * current account/generation before AND after this call and serialize admission.
 * Returned Image/Voice owns a global budget lease: close it when no longer used.
 * Returned Video owns a private cache file (deleted on close) plus a tiny lease.
 * No automatic playback, URL input, account discovery or new session is involved.
 */
internal object MediaReader {
    enum class Kind { IMAGE, VOICE, VIDEO }
    sealed interface Result : AutoCloseable
    class Image internal constructor(val bitmap: Bitmap, val limited: Boolean,
        private val lease: Lease) : Result {
        // RenderThread may retain a previously displayed bitmap after UI
        // removal. Release accounting only; delivered bitmaps belong to GC.
        override fun close() { lease.close() }
    }
    class Voice internal constructor(val wave: ByteArray, private val lease: Lease) : Result {
        override fun close() { lease.close() }
    }
    /** [close] releases the lease and deletes the private cache file when [deleteOnClose] is true. */
    class Video internal constructor(
        val file: File,
        val seconds: Int,
        private val lease: Lease,
        private val deleteOnClose: Boolean = true,
    ) : Result {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                if (deleteOnClose) file.delete()
                lease.close()
            }
        }
    }
    class Unsupported(message: String) : Exception(message)
    class Rejected(message: String) : Exception(message)

    private const val PACKET_MAX = 24 * 1024
    private const val IMAGE_ENCODED_MAX = 1024 * 1024
    private const val PIXELS_MAX = 4_000_000L
    private const val EDGE_MAX = 4096
    private const val WAVE_MAX = 44 + 300 * 16000 * 2
    private const val IMAGE_LEASE = 40L * 1024 * 1024
    private const val VOICE_LEASE = 32L * 1024 * 1024
    /** Video bytes live on disk; the lease only accounts the concurrent page slot. */
    private const val VIDEO_LEASE = 1L
    private const val GLOBAL_MAX = 64L * 1024 * 1024
    private var reserved = 0L
    private var live = 0

    internal class Lease(private val bytes: Long) : AutoCloseable {
        private var closed = false
        override fun close() = synchronized(MediaReader) {
            if (!closed) { closed = true; reserved -= bytes; live-- }
        }
    }
    private fun reserve(bytes: Long): Lease = synchronized(this) {
        if (live >= 2 || bytes > GLOBAL_MAX - reserved) throw Rejected("Media budget busy")
        reserved += bytes
        live++
        Lease(bytes)
    }

    internal fun cachedImage(bitmap: Bitmap): Image = Image(bitmap, limited = false, lease = reserve(IMAGE_LEASE))
    internal fun cachedVoice(wave: ByteArray): Voice = Voice(wave, lease = reserve(VOICE_LEASE))
    internal fun cachedVideo(file: File, seconds: Int): Video =
        Video(file, seconds, lease = reserve(VIDEO_LEASE), deleteOnClose = false)

    /** Largest video the viewer will download; matches Rust MAX_VIDEO_DOWNLOAD_BYTES. */
    internal const val MAX_VIDEO_BYTES = 512L * 1024 * 1024
    /** Replies are small JSON envelopes, never larger than the file bridge cap. */
    private const val RECEIPT_MAX = 4096

    /** The caller supplies a snapshot read from its account-scoped message store. */
    suspend fun read(session: RustSession, message: JSONObject, account: String, kind: Kind,
        cacheDir: File? = null): Result {
        val prepared = prepare(message, account, kind)
        val lease = reserve(if (kind == Kind.IMAGE) IMAGE_LEASE else if (kind == Kind.VOICE) VOICE_LEASE else VIDEO_LEASE)
        var owned: Result? = null
        try {
            if (kind == Kind.VIDEO) {
                val video = readVideo(session, prepared, cacheDir, lease)
                owned = video
                currentCoroutineContext().ensureActive()
                return video
            }
            val output = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val reservation = MediaNative.offer(prepared.preflight, false).toULong()
                val cap = if (kind == Kind.IMAGE) 12uL * 1024uL * 1024uL else 4uL * 1024uL * 1024uL
                if (reservation == 0uL || reservation > cap) throw Rejected("Media offer unavailable or exceeds job budget")
                // cap <= 12 MiB, so this exact conversion cannot lose u64 bits.
                val control = JSONObject().put("media", prepared.lookup)
                    .put("reservation", reservation.toLong())
                if (kind == Kind.IMAGE) control.put("variant", prepared.variant)
                else control.put("encoded", false)
                val transfer = MediaNative.Transfer()
                try {
                    // Cancellation invokes transfer.cancel immediately on the
                    // cancelling thread even while JNI blocks this IO worker.
                    val bytes = suspendCancellableCoroutine<ByteArray> { continuation ->
                        continuation.invokeOnCancellation { transfer.cancel() }
                        try {
                            if (continuation.isActive) {
                                val reply = kotlinx.coroutines.runBlocking {
                                    session.fetchMediaPreview(control.toString().toByteArray(Charsets.UTF_8),
                                        transfer, if (kind == Kind.IMAGE) MediaNative.PICTURE_PREVIEW
                                        else MediaNative.VOICE,
                                        if (kind == Kind.IMAGE) MediaNative.MAX_PICTURE_REPLY_BYTES else WAVE_MAX)
                                } ?: throw Rejected("Media read rejected")
                                continuation.resume(reply)
                            }
                        } catch (failure: Throwable) { continuation.resumeWithException(failure) }
                    }
                    currentCoroutineContext().ensureActive()
                    val result = if (kind == Kind.IMAGE) decodeImage(bytes, lease)
                        else { validateWave(bytes); Voice(bytes, lease) }
                    owned = result
                    currentCoroutineContext().ensureActive()
                    result
                } finally { transfer.close() }
            }
            currentCoroutineContext().ensureActive()
            return output
        } catch (failure: Throwable) {
            owned?.close() ?: lease.close()
            throw failure
        }
    }

    private suspend fun readVideo(session: RustSession, prepared: Prepared, cacheDir: File?, lease: Lease): Video {
        val root = cacheDir?.canonicalFile ?: throw Rejected("Private cache directory required")
        val announced = prepared.copyBytes ?: throw Unsupported("Video has no downloadable copy")
        var staging: File? = null
        var published: Video? = null
        try {
            val video = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val rootStat = Os.lstat(root.path)
                if (!OsConstants.S_ISDIR(rootStat.st_mode) || rootStat.st_uid != Os.getuid() ||
                    rootStat.st_mode and 0x3f != 0) throw Rejected("Private cache directory required")
                if (root.usableSpace < announced + 1024 * 1024) throw Rejected("Insufficient cache space")
                val file = File.createTempFile("media-video-", ".part", root).also { staging = it }
                Os.chmod(file.path, 0x180) // 0600
                val stat = Os.lstat(file.path)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_uid != Os.getuid() ||
                    stat.st_size != 0L || stat.st_mode and 0x3f != 0) throw Rejected("Invalid staging file")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                    val transfer = MediaNative.Transfer()
                    try {
                        // Cancellation invokes transfer.cancel immediately on the
                        // cancelling thread even while JNI blocks this IO worker.
                        val receipt = suspendCancellableCoroutine<ByteArray> { continuation ->
                            continuation.invokeOnCancellation { transfer.cancel() }
                            try {
                                if (continuation.isActive) {
                                    // VideoLookupInput is {thread, server_id, copy, packet}; no
                                    // standard_cap is sent, so Rust keeps strict size checks.
                                    val control = JSONObject(prepared.lookup.toString())
                                        .put("copy", prepared.copy ?: "standard")
                                        .toString().toByteArray(Charsets.UTF_8)
                                    val reply = runBlocking {
                                        session.fetchMediaInto(control, descriptor.fd, transfer, MediaNative.VIDEO)
                                    } ?: throw Rejected("Video read rejected")
                                    continuation.resume(reply)
                                }
                            } catch (failure: Throwable) { continuation.resumeWithException(failure) }
                        }
                        currentCoroutineContext().ensureActive()
                        val verified = parseVideoReceipt(receipt)
                        if (file.length() != verified.byteCount) throw Rejected("Video length mismatch")
                        // Give the verified file its real container suffix so players
                        // sniff it correctly; the private 0600 mode is preserved.
                        val named = File(root, "${file.nameWithoutExtension}.${verified.format}")
                        val playable = if (file.renameTo(named)) named.also { staging = it } else file
                        Video(playable, prepared.seconds ?: 0, lease).also { published = it }
                    } finally { transfer.close() }
                }
            }
            currentCoroutineContext().ensureActive()
            return video
        } catch (failure: Throwable) {
            published?.close()
            staging?.delete()
            throw failure
        }
    }

    /** Byte length and lowercase hex SHA-256 reported by the bridge for a video. */
    internal data class VerifiedVideo(val byteCount: Long, val sha256: String, val format: String)

    /** Rejects any reply that is not a well-formed `verifiedVideo` envelope. */
    internal fun parseVideoReceipt(bytes: ByteArray): VerifiedVideo {
        if (bytes.size !in 1..RECEIPT_MAX) throw Rejected("Invalid video receipt")
        val reply = JSONObject(String(bytes, Charsets.UTF_8))
        if (reply.optString("kind") != "verifiedVideo") throw Rejected("Video not verified")
        val payload = reply.optJSONObject("verifiedVideo") ?: throw Rejected("Missing verified receipt")
        val file = payload.optJSONObject("file") ?: throw Rejected("Missing verified file")
        val number = file.opt("byteCount")
        val length = when (number) { is Long -> number; is Int -> number.toLong()
            else -> throw Rejected("Invalid verified length") }
        val hash = file.opt("sha256") as? String ?: throw Rejected("Missing digest")
        if (length !in 1..MAX_VIDEO_BYTES || hash.length != 64 ||
            hash.any { it !in '0'..'9' && it !in 'a'..'f' }) throw Rejected("Invalid verified receipt")
        val format = (payload.opt("format") as? String)?.lowercase()?.takeIf { it in VIDEO_FORMATS } ?: throw Rejected("Invalid video format")
        return VerifiedVideo(length, hash, format)
    }
    private val VIDEO_FORMATS = setOf("mp4", "mov")


    internal data class Prepared(val lookup: JSONObject, val variant: String?, val preflight: ByteArray,
        /** Duration from `attachedVideo.seconds`; only meaningful for [Kind.VIDEO]. */
        val seconds: Int? = null,
        /** `standard` when offered (preferred), else `original`. Only for [Kind.VIDEO]. */
        val copy: String? = null,
        /** Announced byte count of [copy]; only for [Kind.VIDEO]. */
        val copyBytes: Long? = null)
    internal fun prepare(message: JSONObject, account: String, kind: Kind): Prepared {
        if (account.isBlank() || account.length > 256) throw Rejected("Invalid account")
        fun string(row: JSONObject, key: String, max: Int): String {
            val value = row.opt(key) as? String ?: throw Rejected("Missing stored $key")
            if (value.isEmpty() || value.length > max) throw Rejected("Invalid stored $key")
            return value
        }
        val thread = string(message, "threadID", 256)
        val id = string(message, "id", 20)
        if (id.toULongOrNull() == null || id.first() !in '1'..'9' || id.any { it !in '0'..'9' })
            throw Rejected("Invalid server message ID")
        val attachment = when (kind) {
            Kind.IMAGE -> "attachedImage"; Kind.VOICE -> "attachedVoice"; Kind.VIDEO -> "attachedVideo"
        }
        val attached = message.optJSONObject(attachment)
            ?: throw Unsupported("No supported stored media projection")
        if (kind == Kind.VOICE && attached.has("streamState")) throw Unsupported("Voice is not finalized")
        if (kind == Kind.VIDEO) {
            // Only a playable projection may be fetched: copies must be non-empty
            // and a protected packet must exist (see videos::project in Rust).
            if (!hasVideoCopies(attached)) throw Unsupported("Video has no downloadable copy")
        }
        val packet = string(attached, "protectedPacket", PACKET_MAX / 3 * 4)
        decodeBase64(packet, PACKET_MAX)
        val variant = if (kind == Kind.IMAGE) {
            val variants = attached.optJSONArray("variants") ?: throw Unsupported("No image variants")
            if (variants.length() !in 1..4) throw Rejected("Invalid image variants")
            val offered = (0 until variants.length()).map { variants.optString(it) }
            when { "thumbnail" in offered -> "thumbnail"; "standard" in offered -> "standard"
                else -> throw Unsupported("No bounded static preview variant") }
        } else null
        val seconds = if (kind == Kind.VIDEO) attached.optInt("seconds").takeIf { it >= 0 } else null
        val copy = if (kind == Kind.VIDEO) videoCopy(attached) else null
        val lookup = JSONObject().put("thread", thread).put("server_id", id).put("packet", packet)
        val preflight = JSONObject().put("account", account).put("media", lookup)
            .put("kind", variant ?: if (kind == Kind.VIDEO) "video_poster" else "voice").toString().toByteArray(Charsets.UTF_8)
        return Prepared(lookup, variant, preflight, seconds, copy?.first, copy?.second)
    }

    /**
     * Mirrors the playable rule of the Rust projection (`videos::project`):
     * a packet plus at least one copy. Prefers `standard`, falls back to
     * `original`, and returns its announced byte count (1..[MAX_VIDEO_BYTES]).
     */
    internal fun videoCopy(attached: JSONObject): Pair<String, Long>? {
        if (attached.isNull("protectedPacket")) return null
        val copies = attached.optJSONArray("copies") ?: return null
        if (copies.length() !in 1..2) return null
        var standard: Long? = null
        var original: Long? = null
        for (index in 0 until copies.length()) {
            val copy = copies.optJSONObject(index) ?: return null
            val bytes = when (val value = copy.opt("byteCount")) {
                is Int -> value.toLong(); is Long -> value; else -> return null
            }
            if (bytes !in 1..MAX_VIDEO_BYTES) return null
            when (copy.optString("kind")) {
                "standard" -> standard = bytes
                "original" -> original = bytes
            }
        }
        val preferred = standard ?: original ?: return null
        return (if (standard != null) "standard" else "original") to preferred
    }

    internal fun hasVideoCopies(attached: JSONObject): Boolean = videoCopy(attached) != null

    internal fun decodeBase64(text: String, maximum: Int): ByteArray {
        if (text.isEmpty() || text.length > ((maximum + 2) / 3) * 4 || text.length % 4 != 0 ||
            text.any { !(it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=') })
            throw Rejected("Invalid bounded base64")
        val bytes = try { Base64.decode(text, Base64.NO_WRAP) } catch (_: IllegalArgumentException) {
            throw Rejected("Invalid base64")
        }
        if (bytes.isEmpty() || bytes.size > maximum || Base64.encodeToString(bytes, Base64.NO_WRAP) != text)
            throw Rejected("Noncanonical or oversized base64")
        return bytes
    }
    private fun decodeImage(bytes: ByteArray, lease: Lease): Image {
        val reply = JSONObject(String(bytes, Charsets.UTF_8))
        if (reply.optString("kind") != "image") throw Rejected("Image unavailable")
        if (reply.has("pictureMotion")) throw Unsupported("Motion image preview is not supported")
        val encoded = reply.opt("imagePreview") as? String ?: throw Rejected("Missing image preview")
        val image = decodeBase64(encoded, IMAGE_ENCODED_MAX)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        if (bounds.outWidth !in 1..EDGE_MAX || bounds.outHeight !in 1..EDGE_MAX ||
            bounds.outWidth.toLong() * bounds.outHeight > PIXELS_MAX) throw Rejected("Image pixel budget exceeded")
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false }
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size, options)
            ?: throw Rejected("Invalid image preview")
        if (bitmap.width.toLong() * bitmap.height > PIXELS_MAX || bitmap.allocationByteCount > PIXELS_MAX * 4) {
            bitmap.recycle()
            throw Rejected("Decoded image budget exceeded")
        }
        return Image(bitmap, reply.optBoolean("previewLimited", false), lease)
    }

    /** Strict canonical PCM RIFF/WAVE matching shared voices::to_wav output. */
    internal fun validateWave(bytes: ByteArray) {
        if (bytes.size !in 46..WAVE_MAX) throw Rejected("Voice size invalid")
        fun tag(offset: Int, value: String) = value.indices.all { bytes[offset + it].toInt() == value[it].code }
        fun u16(offset: Int) = (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
        fun u32(offset: Int): Long = (0..3).fold(0L) { value, n -> value or ((bytes[offset + n].toLong() and 255) shl (n * 8)) }
        if (!tag(0, "RIFF") || !tag(8, "WAVE") || !tag(12, "fmt ") || !tag(36, "data") ||
            u32(4) != bytes.size.toLong() - 8 || u32(16) != 16L || u16(20) != 1 || u16(22) != 1 ||
            u32(24) != 16000L || u32(28) != 32000L || u16(32) != 2 || u16(34) != 16 ||
            u32(40) != bytes.size.toLong() - 44 || (bytes.size - 44) % 2 != 0)
            throw Rejected("Invalid canonical voice WAVE")
    }

    /** Filmstrip thumbnails are downsampled so the longer edge never exceeds this. */
    internal const val THUMBNAIL_EDGE = 128
    /** Entries kept in the filmstrip cache (one page of siblings plus a margin). */
    internal const val THUMBNAIL_CACHE_CAPACITY = 12
    private val thumbnails = ThumbnailLru<Bitmap>(THUMBNAIL_CACHE_CAPACITY)

    /**
     * Filmstrip thumbnail for an image (variant `thumbnail`) or a video poster
     * (variant `video_poster`). Both go through the bounded picture-preview ABI
     * with their own prefetch reservation and are decoded to ≤[THUMBNAIL_EDGE].
     * This path never reserves from the full-size 40MiB/64MiB budget.
     *
     * Returns null (never throws for expected media problems) so the filmstrip
     * can fall back to the icon + index placeholder. [row] is the stored row.
     */
    suspend fun readThumbnail(session: RustSession, row: JSONObject, account: String): Bitmap? {
        val id = row.optString("id")
        if (id.isEmpty()) return null
        val key = "${row.optString("threadID")}/$id"
        thumbnails.get(key)?.let { return it }
        val attachedVideo = row.optJSONObject("attachedVideo")
        val kind = when {
            row.optJSONObject("attachedImage") != null -> Kind.IMAGE
            attachedVideo != null && hasVideoCopies(attachedVideo) -> Kind.VIDEO
            else -> return null
        }
        val prepared = try { prepare(row, account, kind) } catch (_: Exception) { return null }
        val bitmap = try {
            withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val reservation = MediaNative.offer(prepared.preflight, false).toULong()
                if (reservation == 0uL || reservation > 12uL * 1024uL * 1024uL) return@withContext null
                val variant = if (kind == Kind.VIDEO) "video_poster" else prepared.variant
                if (variant == null) return@withContext null
                val control = JSONObject().put("media", prepared.lookup)
                    .put("reservation", reservation.toLong())
                    .put("variant", variant)
                val transfer = MediaNative.Transfer()
                try {
                    val bytes = suspendCancellableCoroutine<ByteArray> { continuation ->
                        continuation.invokeOnCancellation { transfer.cancel() }
                        try {
                            if (continuation.isActive) {
                                val reply = runBlocking {
                                    session.fetchMediaPreview(control.toString().toByteArray(Charsets.UTF_8),
                                        transfer, MediaNative.PICTURE_PREVIEW, MediaNative.MAX_PICTURE_REPLY_BYTES)
                                } ?: throw Rejected("Thumbnail read rejected")
                                continuation.resume(reply)
                            }
                        } catch (failure: Throwable) { continuation.resumeWithException(failure) }
                    }
                    currentCoroutineContext().ensureActive()
                    decodeThumbnail(bytes)
                } finally { transfer.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (bitmap != null) thumbnails.put(key, bitmap)
        return bitmap
    }

    /** Decodes the image reply and downsamples so the longer edge ≤ [THUMBNAIL_EDGE]. */
    internal fun decodeThumbnail(bytes: ByteArray): Bitmap {
        val reply = JSONObject(String(bytes, Charsets.UTF_8))
        if (reply.optString("kind") != "image") throw Rejected("Image unavailable")
        if (reply.has("pictureMotion")) throw Unsupported("Motion image preview is not supported")
        val encoded = reply.opt("imagePreview") as? String ?: throw Rejected("Missing image preview")
        val image = decodeBase64(encoded, IMAGE_ENCODED_MAX)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        if (bounds.outWidth !in 1..EDGE_MAX || bounds.outHeight !in 1..EDGE_MAX ||
            bounds.outWidth.toLong() * bounds.outHeight > PIXELS_MAX) throw Rejected("Image pixel budget exceeded")
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= THUMBNAIL_EDGE || bounds.outHeight / (sample * 2) >= THUMBNAIL_EDGE) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false; inSampleSize = sample
        }
        val decoded = BitmapFactory.decodeByteArray(image, 0, image.size, options)
            ?: throw Rejected("Invalid image preview")
        val longer = maxOf(decoded.width, decoded.height)
        if (longer <= THUMBNAIL_EDGE) return decoded
        val scale = THUMBNAIL_EDGE.toFloat() / longer.toFloat()
        val scaled = Bitmap.createScaledBitmap(decoded, maxOf(1, (decoded.width * scale).toInt()),
            maxOf(1, (decoded.height * scale).toInt()), true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }
}

/**
 * Bounded LRU for filmstrip thumbnails. Entries are tiny downsampled bitmaps
 * (≤128px edge) and NEVER touch the full-size [MediaReader] 40MiB/64MiB budget.
 * Eviction follows access order (least recently used first), capped by count.
 */
internal class ThumbnailLru<V>(private val capacity: Int) {
    init { require(capacity >= 1) { "Thumbnail LRU capacity must be positive" } }
    private val entries = LinkedHashMap<String, V>(16, 0.75f, true)

    /** Access order is maintained by LinkedHashMap itself. */
    @Synchronized fun get(key: String): V? = entries[key]
    @Synchronized fun put(key: String, value: V) {
        entries.remove(key)
        entries[key] = value
        while (entries.size > capacity) {
            val eldest = entries.entries.iterator().next()
            entries.remove(eldest.key)
        }
    }
    @Synchronized fun size(): Int = entries.size
    @Synchronized fun clear() = entries.clear()

    /** Snapshot of keys in eviction order (LRU first). */
    @Synchronized internal fun keysInEvictionOrder(): List<String> = entries.keys.toList()

    /** Immutable copy for tests. */
    @Synchronized internal fun snapshot(): Map<String, V> = LinkedHashMap(entries)
}
