package dev.agentwechat.litetalk.native

import android.os.ParcelFileDescriptor
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import dev.agentwechat.litetalk.i18n.tr

/**
 * Cloud favorite asset download (xm_session_fetch_favorite_into).
 *
 * The host keeps its private empty MODE_READ_WRITE descriptor open until the call returns;
 * JNI duplicates it and closes only its duplicate. A null reply is bridge rejection and a
 * non-null error envelope (favorite_expired / favorite_temporary / media_unavailable) is NOT
 * a successful download: only a verifiedFile receipt whose byteCount and sha256 match the
 * staged file publishes a [Result].
 *
 * One download at a time per process; [Result.close] releases the slot and deletes the file.
 */
internal object FavoriteAssetReader {
    const val MAX_BYTES = 200L * 1024 * 1024
    const val MAX_CONTROL_BYTES = 4096
    private const val PROGRESS_INTERVAL_MILLIS = 120L
    private const val PROGRESS_CEILING = 0.99f

    class Rejected(message: String) : Exception(message)

    class Result internal constructor(
        val file: File,
        val safeName: String,
        val bytes: Long,
        val sha256: String,
    ) : AutoCloseable {
        private val done = AtomicBoolean(false)
        override fun close() {
            if (done.compareAndSet(false, true)) {
                file.delete()
                busy.set(false)
            }
        }
    }

    internal val busy = AtomicBoolean(false)

    internal fun sanitizeName(value: String): String {
        val cleaned = value.trim().replace(Regex("[\\\\/:*?<>|\u0000-\u001f]"), "_")
        val safe = cleaned.take(120).trim().trim('.')
        return safe.ifBlank { "favorite-asset" }
    }

    internal fun fraction(written: Long, announced: Long): Float {
        if (announced <= 0L || written <= 0L) return 0f
        return (written.toDouble() / announced.toDouble()).coerceIn(0.0, PROGRESS_CEILING.toDouble()).toFloat()
    }

    suspend fun read(
        session: RustSession,
        control: ByteArray,
        account: String,
        cacheDir: File,
        name: String,
        announced: Long,
        onProgress: ((Float) -> Unit)? = null,
    ): Result {
        check(control.size in 1..MAX_CONTROL_BYTES) { tr("收藏附件请求过大") }
        require(announced in 1..MAX_BYTES) { tr("收藏附件大小无效") }
        check(cacheDir.isDirectory) { tr("缓存目录不可用") }
        if (!busy.compareAndSet(false, true)) throw Rejected(tr("已有收藏附件正在下载"))
        var staged: File? = null
        var transfer: MediaNative.Transfer? = null
        var published = false
        try {
            val file = File.createTempFile("favorite-asset-", ".part", cacheDir)
            staged = file
            Os.chmod(file.absolutePath, 0x180)
            val signal = MediaNative.Transfer()
            transfer = signal
            val reply = withContext(Dispatchers.IO) {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                    val poller = onProgress?.let { callback ->
                        Thread {
                            try {
                                var last = -1f
                                while (!Thread.currentThread().isInterrupted) {
                                    val current = fraction(signal.progress().bytes.toLong(), announced)
                                    if (current != last) {
                                        last = current
                                        callback(current)
                                    }
                                    Thread.sleep(PROGRESS_INTERVAL_MILLIS)
                                }
                            } catch (_: InterruptedException) {
                            }
                        }.apply {
                            isDaemon = true
                            start()
                        }
                    }
                    try {
                        suspendCancellableCoroutine<ByteArray?> { continuation ->
                            continuation.invokeOnCancellation { signal.cancel() }
                            continuation.resume(
                                runBlocking { session.fetchFavoriteInto(control, descriptor.fd, signal) },
                            )
                        }
                    } finally {
                        poller?.interrupt()
                    }
                }
            }
            val payload = reply ?: throw Rejected(tr("收藏附件下载未取得回执"))
            val json = JSONObject(String(payload, Charsets.UTF_8))
            check(json.optString("kind") == "verifiedFile") {
                tr("收藏附件下载失败：") + json.optString("error").ifBlank { json.optString("kind", "unknown") }
            }
            check(json.getString("account") == account) { tr("收藏附件回执账号不一致") }
            val verified = json.getJSONObject("verifiedFile")
            val byteCount = verified.getLong("byteCount")
            val sha256 = verified.getString("sha256")
            check(byteCount in 1..MAX_BYTES) { tr("收藏附件回执长度无效") }
            check(sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }) { tr("收藏附件回执校验值无效") }
            check(file.length() == byteCount) { tr("收藏附件长度与回执不一致") }
            check(digest(file) == sha256) { tr("收藏附件校验失败") }
            val result = Result(file, sanitizeName(name), byteCount, sha256)
            published = true
            onProgress?.invoke(1f)
            return result
        } finally {
            transfer?.close()
            if (!published) {
                staged?.delete()
                busy.set(false)
            }
        }
    }

    private fun digest(file: File): String {
        val message = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                message.update(buffer, 0, read)
            }
        }
        return message.digest().joinToString("") { "%02x".format(it) }
    }
}