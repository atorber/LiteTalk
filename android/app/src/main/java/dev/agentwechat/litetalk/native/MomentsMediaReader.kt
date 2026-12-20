package dev.agentwechat.litetalk.native

import android.os.ParcelFileDescriptor
import android.system.Os
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.moments.MomentsMedia
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 朋友圈/评论媒体暂存文件读取（对应 iOS NativeWorkspace.fetchMomentMedia）。一次只允许一个下载：
 * 私有 0600 空文件 → Rust 写入 → 校验 byteCount/sha256 → Result（close 即删除暂存文件）。
 * 账号归属由 control 的 account/generation 与 Rust 侧 prepare 校验保证，回执不再重复携带。
 */
internal object MomentsMediaReader {
    class Rejected(message: String) : Exception(message)

    class Result(val file: File, val bytes: Long, val sha256: String, val kind: String) : AutoCloseable {
        private val open = AtomicBoolean(true)
        val ready: Boolean get() = open.get() && file.length() == bytes
        override fun close() {
            if (open.getAndSet(false)) file.delete()
        }
    }

    private val busy = AtomicBoolean(false)

    suspend fun read(session: RustSession, control: ByteArray, cacheDir: File): Result = withContext(Dispatchers.IO) {
        check(control.size in 1..MomentsMedia.MAX_CONTROL_BYTES) { tr("朋友圈媒体请求过大") }
        check(cacheDir.isDirectory) { tr("缓存目录不可用") }
        if (!busy.compareAndSet(false, true)) throw Rejected(tr("已有朋友圈媒体正在下载"))
        var staged: File? = null
        var transfer: MediaNative.Transfer? = null
        var published = false
        try {
            val file = File.createTempFile("moments-media-", ".part", cacheDir)
            staged = file
            Os.chmod(file.absolutePath, 0x180)
            val signal = MediaNative.Transfer()
            transfer = signal
            val reply = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                suspendCancellableCoroutine<ByteArray?> { continuation ->
                    continuation.invokeOnCancellation { signal.cancel() }
                    continuation.resume(runBlocking { session.fetchMomentsInto(control, descriptor.fd, signal) })
                }
            }
            val payload = reply ?: throw Rejected(tr("朋友圈媒体下载未取得回执"))
            val receipt = MomentsMedia.receipt(payload)
            check(file.length() == receipt.bytes) { tr("朋友圈媒体长度与回执不一致") }
            check(digest(file) == receipt.sha256) { tr("朋友圈媒体校验失败") }
            val result = Result(file, receipt.bytes, receipt.sha256, receipt.kind)
            published = true
            result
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
