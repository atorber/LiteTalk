package dev.agentwechat.litetalk.channels

import android.os.ParcelFileDescriptor
import android.system.Os
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.native.RustSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 视频号视频暂存文件读取（对应 iOS `VideoStreaming.swift` 的暂存 → 校验 → 播放）。
 * 一次只允许一个下载：私有 0600 空文件 → Rust 写入原始流 → 校验 byteCount/sha256 → Result。
 * Result.close() 删除暂存文件并释放并发位。
 */
internal object ChannelsPlaybackReader {
    class Rejected(message: String) : Exception(message)

    class Result(val file: File, val bytes: Long, val sha256: String) : AutoCloseable {
        private val open = AtomicBoolean(true)
        val ready: Boolean get() = open.get() && file.length() == bytes
        override fun close() {
            if (open.getAndSet(false)) {
                file.delete()
                busy.set(false)
            }
        }
    }

    private val busy = AtomicBoolean(false)

    suspend fun read(session: RustSession, control: ByteArray, cacheDir: File): Result = withContext(Dispatchers.IO) {
        check(control.size in 1..ChannelsPlayback.MAX_PACKET_BASE64 + 256) { tr("视频请求过大") }
        check(cacheDir.isDirectory) { tr("缓存目录不可用") }
        if (!busy.compareAndSet(false, true)) throw Rejected(tr("已有视频正在下载"))
        var staged: File? = null
        var transfer: MediaNative.Transfer? = null
        var published = false
        try {
            val file = File.createTempFile("channels-video-", ".part", cacheDir)
            staged = file
            Os.chmod(file.absolutePath, 0x180)
            val signal = MediaNative.Transfer()
            transfer = signal
            val reply = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                suspendCancellableCoroutine<ByteArray?> { continuation ->
                    continuation.invokeOnCancellation { signal.cancel() }
                    continuation.resume(runBlocking { session.fetchChannelsInto(control, descriptor.fd, signal) })
                }
            }
            val payload = reply ?: throw Rejected(tr("视频下载未取得回执"))
            val receipt = ChannelsPlayback.receipt(payload)
                ?: throw Rejected(ChannelsPlayback.messageFor(ChannelsPlayback.errorCode(payload)))
            if (file.length() != receipt.byteCount) throw Rejected(tr("视频长度与回执不一致"))
            if (digest(file) != receipt.sha256) throw Rejected(tr("视频校验失败"))
            val result = Result(file, receipt.byteCount, receipt.sha256)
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