package dev.agentwechat.litetalk.native

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Explicit ordinary-file download from an account-scoped stored projection.
 * Host must hold its wire/admission lock and recheck account, generation, thread
 * and stored-row identity before AND after read. cacheDir must be the current
 * Android application's private cache directory, never an external/SAF path.
 * No URL/credentials/new session/export. safeName is display-only, never a path.
 *
 * There is no file variant in xm_media_prefetch_reservation and no xm_media_offer
 * ABI in this revision. Local metadata admission below is NOT authenticated:
 * shared bounded file ABI authenticates packet/account/message binding and
 * rejects a plan above the admitted length before download. The plaintext sink
 * enforces that length on every write. No independent Rust file preflight.
 */
internal object MessageFileReader {
    internal const val MAX_BYTES = 32L * 1024 * 1024
    private const val PACKET_MAX = 24 * 1024
    /** Progress sampling interval; the native transfer call itself is blocking. */
    internal const val PROGRESS_INTERVAL_MILLIS = 120L
    /** Progress never reaches 1f: the bar keeps "downloading" until checks pass. */
    internal const val PROGRESS_CEILING = 0.99f
    private val busy = AtomicBoolean(false)
    class Rejected(message: String) : Exception(message)
    class Result internal constructor(
        val file: File,
        val safeName: String,
        val bytes: Long,
        val sha256: String,
        private val deleteOnClose: Boolean = true,
        private val ownsBusy: Boolean = true,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        /** Idempotent best-effort deletion; no publication or external copy. */
        override fun close() {
            if (closed.compareAndSet(false, true)) {
                if (deleteOnClose) file.delete()
                if (ownsBusy) busy.set(false)
            }
        }
    }
    internal fun cachedResult(file: File, safeName: String, bytes: Long, sha256: String = ""): Result =
        Result(file, safeName, bytes, sha256, deleteOnClose = false, ownsBusy = false)
    internal data class Prepared(val control: ByteArray, val safeName: String, val bytes: Long)

    /**
     * [onProgress] is optional and is invoked from a background poller thread with
     * a fraction in `0f..0.99f` while the native download runs. The poller is
     * cancelled and joined before the reply is validated, so no callback can
     * arrive after the transfer returns; callers marshal to the UI thread.
     */
    suspend fun read(session: RustSession, message: JSONObject, account: String, cacheDir: File,
        onProgress: ((Float) -> Unit)? = null): Result {
        val prepared = prepare(message, account)
        if (!busy.compareAndSet(false, true)) throw Rejected("File download busy")
        var staging: File? = null
        var output: Result? = null
        try {
            val result = withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                val root = cacheDir.canonicalFile
                val rootStat = Os.lstat(root.path)
                if (!OsConstants.S_ISDIR(rootStat.st_mode) || rootStat.st_uid != Os.getuid() ||
                    rootStat.st_mode and 0x3f != 0) throw Rejected("Private cache directory required")
                if (root.usableSpace < MAX_BYTES + 1024 * 1024) throw Rejected("Insufficient cache space")
                val file = File.createTempFile("message-file-", ".part", root).also { staging = it }
                Os.chmod(file.path, 0x180) // 0600
                val stat = Os.lstat(file.path)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1L || stat.st_uid != Os.getuid() ||
                    stat.st_size != 0L || stat.st_mode and 0x3f != 0) throw Rejected("Invalid staging file")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                    val transfer = MediaNative.Transfer()
                    var poller: Job? = null
                    try {
                        if (onProgress != null) {
                            poller = launch(Dispatchers.Default) {
                                while (isActive) {
                                    val written = try {
                                        transfer.progress().bytes.toLong()
                                    } catch (_: Throwable) {
                                        return@launch
                                    }
                                    val fraction = progressFraction(written, prepared.bytes)
                                    try {
                                        onProgress(fraction)
                                    } catch (_: Throwable) {
                                        return@launch
                                    }
                                    delay(PROGRESS_INTERVAL_MILLIS)
                                }
                            }
                        }
                        val receipt = suspendCancellableCoroutine<ByteArray> { continuation ->
                            continuation.invokeOnCancellation { transfer.cancel() }
                            try {
                                if (continuation.isActive) {
                                    val reply = runBlocking {
                                        session.fetchFileIntoBounded(prepared.control, descriptor.fd, transfer, prepared.bytes)
                                    } ?: throw Rejected("File download rejected")
                                    continuation.resume(reply)
                                }
                            } catch (failure: Throwable) { continuation.resumeWithException(failure) }
                        }
                        // The native call returned: stop sampling before the reply is
                        // validated so no stale percentage can follow the transfer.
                        withContext(NonCancellable) { poller?.cancelAndJoin() }
                        poller = null
                        currentCoroutineContext().ensureActive()
                        val verified = parseReceipt(receipt, prepared.bytes)
                        if (file.length() != verified.first) throw Rejected("File length mismatch")
                        val digest = MessageDigest.getInstance("SHA-256")
                        var count = 0L
                        val context = currentCoroutineContext()
                        file.inputStream().use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                context.ensureActive()
                                val n = stream.read(buffer)
                                if (n < 0) break
                                count += n
                                if (count > MAX_BYTES || count > verified.first) throw Rejected("File budget exceeded")
                                digest.update(buffer, 0, n)
                            }
                        }
                        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                        if (count != verified.first || actual != verified.second) throw Rejected("File digest mismatch")
                        context.ensureActive()
                        Result(file, prepared.safeName, count, actual).also { output = it }
                    } finally {
                        withContext(NonCancellable) { poller?.cancelAndJoin() }
                        transfer.close()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (failure: Throwable) {
            output?.close()
            staging?.delete()
            throw failure
        } finally { if (output == null) busy.set(false) }
    }

    internal fun prepare(message: JSONObject, account: String): Prepared {
        if (account.isBlank() || account.length > 256) throw Rejected("Invalid account")
        fun field(row: JSONObject, name: String, max: Int): String {
            val value = row.opt(name) as? String ?: throw Rejected("Missing stored $name")
            if (value.isEmpty() || value.length > max) throw Rejected("Invalid stored $name")
            return value
        }
        val thread = field(message, "threadID", 256)
        val id = field(message, "id", 20)
        if (id.first() !in '1'..'9' || id.any { it !in '0'..'9' } || id.toULongOrNull() == null)
            throw Rejected("Invalid server message ID")
        val attached = message.optJSONObject("attachedFile") ?: throw Rejected("No ordinary file projection")
        val lengthValue = attached.opt("byteCount")
        val length = when (lengthValue) {
            is Int -> lengthValue.toLong()
            is Long -> lengthValue
            else -> throw Rejected("Invalid file size")
        }
        if (length !in 1..MAX_BYTES) throw Rejected("File exceeds job budget")
        val packet = field(attached, "protectedPacket", PACKET_MAX / 3 * 4)
        if (packet.length % 4 != 0) throw Rejected("Invalid file packet")
        val decoded = try { Base64.decode(packet, Base64.NO_WRAP) }
            catch (_: IllegalArgumentException) { throw Rejected("Invalid file packet") }
        if (decoded.isEmpty() || decoded.size > PACKET_MAX || Base64.encodeToString(decoded, Base64.NO_WRAP) != packet)
            throw Rejected("Invalid file packet")
        val control = JSONObject().put("thread", thread).put("server_id", id).put("packet", packet)
            .toString().toByteArray(Charsets.UTF_8)
        return Prepared(control, sanitizeName(field(attached, "name", 4096)), length)
    }

    internal fun sanitizeName(value: String): String {
        val clean = value.map { if (it == '/' || it == '\\' || it == ':' || it.isISOControl() ||
            it == '\u061c' || it in '\u200e'..'\u200f' ||
            it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069') '_' else it }
            .joinToString("").trim().trim('.').take(160)
        return clean.ifBlank { "Attachment" }
    }
    /** Pure progress fraction: 0 when nothing is announced, clamped to [0, 0.99]. */
    internal fun progressFraction(written: Long, announced: Long): Float =
        if (announced <= 0L || written <= 0L) 0f
        else (written.toDouble() / announced.toDouble()).toFloat().coerceIn(0f, PROGRESS_CEILING)

    internal fun parseReceipt(bytes: ByteArray, announced: Long): Pair<Long, String> {
        if (bytes.size !in 1..4096) throw Rejected("Invalid file receipt")
        val reply = JSONObject(String(bytes, Charsets.UTF_8))
        if (reply.optString("kind") != "verifiedFile") throw Rejected("File not verified")
        val payload = reply.optJSONObject("verifiedFile") ?: throw Rejected("Missing verified receipt")
        val number = payload.opt("byteCount")
        val length = when (number) { is Long -> number; is Int -> number.toLong()
            else -> throw Rejected("Invalid verified length") }
        val hash = payload.opt("sha256") as? String ?: throw Rejected("Missing digest")
        if (length !in 1..MAX_BYTES || length != announced || hash.length != 64 ||
            hash.any { it !in '0'..'9' && it !in 'a'..'f' }) throw Rejected("Invalid verified receipt")
        return length to hash
    }
}
