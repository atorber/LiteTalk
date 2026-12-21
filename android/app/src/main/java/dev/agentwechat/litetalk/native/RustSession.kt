package dev.agentwechat.litetalk.native

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** One native owner. Calls serialize, cancellation can interrupt an in-flight call. */
class RustSession private constructor(private var handle: Long) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val calls = java.util.concurrent.locks.ReentrantLock()
    // Cancellation and calls may coexist. Free requires the exclusive lock.
    private val lifetime = ReentrantReadWriteLock()

    suspend fun call(request: JSONObject): JSONObject {
        val bytes = request.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2 * 1024 * 1024) { "Request too large" }
        return withContext(Dispatchers.IO) {
            calls.lock()
            try {
                lifetime.read {
                    check(!closed.get()) { "Session closed" }
                    val reply = XmNative.sessionCall(handle, bytes)
                        ?: error("Native session returned no reply")
                    JSONObject(String(reply, Charsets.UTF_8))
                }
            } finally {
                calls.unlock()
            }
        }
    }

    class TimedOut : Exception("Native call timed out")

    fun setForeground(active: Boolean): Long = lifetime.read {
        check(!closed.get()) { "Session closed" }
        XmNative.sessionForeground(handle, active)
    }

    /** Borrow the pointer only while native work holds the lifetime lock. */
    internal suspend fun fetchMediaInto(
        control: ByteArray, fd: Int, transfer: MediaNative.Transfer, kind: Int
    ): ByteArray? = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchInto(handle, control, fd, transfer.id, kind)
        }
    }

    internal suspend fun fetchFileIntoBounded(
        control: ByteArray, fd: Int, transfer: MediaNative.Transfer, maximum: Long
    ): ByteArray? = withContext(Dispatchers.IO) {
        require(maximum in 1..32L * 1024 * 1024)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchFileBounded(handle, control, fd, transfer.id, maximum)
        }
    }

    internal suspend fun fetchMediaPreview(
        control: ByteArray, transfer: MediaNative.Transfer, kind: Int, maximum: Int
    ): ByteArray? = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchPreview(handle, control, transfer.id, kind, maximum)
        }
    }

    /**
     * Binary submissions never travel through [call]: the control JSON is already final and the
     * payload is passed to its own ABI. A null reply means the native side refused the call
     * outright, which callers must treat as "not submitted" and never retry blindly.
     *
     * The deadline closes the session exactly like [call] with a timeout, so a hung upload can
     * never keep the call lock forever. The session is unusable afterwards.
     */
    private suspend fun <T> native(timeoutMillis: Long, block: () -> T?): T? = coroutineScope {
        require(timeoutMillis > 0) { "Timeout must be positive" }
        val timedOut = AtomicBoolean(false)
        val watchdog = launch(Dispatchers.IO) {
            delay(timeoutMillis)
            timedOut.set(true)
            close()
        }
        try {
            val reply = withContext(Dispatchers.IO) {
                calls.lock()
                try {
                    lifetime.read {
                        check(!closed.get()) { "Session closed" }
                        block()
                    }
                } finally {
                    calls.unlock()
                }
            }
            if (timedOut.get()) throw TimedOut()
            reply
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            throw if (timedOut.get()) TimedOut() else failure
        } finally {
            watchdog.cancel()
        }
    }

    /** request = {"generation": lease, "intent": {...}}; media = 0..9 JPEGs or [mp4, poster]. */
    internal suspend fun publishMoment(
        request: ByteArray, media: Array<ByteArray>, transfer: Long, timeoutMillis: Long = 180_000
    ): ByteArray? = native(timeoutMillis) { XmNative.publishMoment(handle, request, media, transfer) }

    internal suspend fun sendPicture(
        request: ByteArray, jpeg: ByteArray, timeoutMillis: Long = 60_000
    ): ByteArray? = native(timeoutMillis) { XmNative.sendPicture(handle, request, jpeg) }

    internal suspend fun sendFile(
        request: ByteArray, file: ByteArray, timeoutMillis: Long = 120_000
    ): ByteArray? = native(timeoutMillis) { XmNative.sendFile(handle, request, file) }

    internal suspend fun sendVideo(
        request: ByteArray, movie: ByteArray, poster: ByteArray, timeoutMillis: Long = 120_000
    ): ByteArray? = native(timeoutMillis) { XmNative.sendVideo(handle, request, movie, poster) }

    internal suspend fun sendVoice(
        request: ByteArray, pcm: ByteArray, timeoutMillis: Long = 60_000
    ): ByteArray? = native(timeoutMillis) { XmNative.sendVoice(handle, request, pcm) }

    internal suspend fun sendSticker(
        request: ByteArray, gif: ByteArray, timeoutMillis: Long = 60_000
    ): ByteArray? = native(timeoutMillis) { XmNative.sendSticker(handle, request, gif) }

    /** 表情原图读取结果：bytes 为 null 表示失败，status 是 Rust 的 ReadError 码（0 = 成功）。 */
    internal class StickerAsset(val bytes: ByteArray?, val status: Int)

    /** 读取收藏表情或已添加表情包条目的原图（Asset control JSON）。 */
    internal suspend fun librarySticker(control: ByteArray, timeoutMillis: Long = 60_000): StickerAsset =
        native(timeoutMillis) {
            val status = ByteArray(1)
            StickerAsset(XmNative.librarySticker(handle, control, status), status[0].toInt() and 0xFF)
        } ?: StickerAsset(null, 0)

    /** 把制作好的 GIF 存进微信收藏；回执是 library 或 error 的 JSON。 */
    internal suspend fun savePreparedSticker(
        control: ByteArray, gif: ByteArray, timeoutMillis: Long = 120_000
    ): ByteArray? = native(timeoutMillis) { XmNative.savePreparedSticker(handle, control, gif) }

    /** 收藏附件下载：control = {generation, account, selection}；回执是 verifiedFile 或 problem。 */
    internal suspend fun fetchFavoriteInto(
        control: ByteArray, fd: Int, transfer: MediaNative.Transfer
    ): ByteArray? = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchFavoriteInto(handle, control, fd, transfer.id)
        }
    }

    /**
     * 朋友圈媒体下载：control = {account, generation, post, version, index, preview,
     * comment_index?, comment_kind?}；回执是 verifiedFile（含 momentsMediaKind）或 problem。
     * 源地址与密钥只存在于 Rust 侧已认证的动态快照里，控制面不携带 URL。
     */
    internal suspend fun fetchMomentsInto(
        control: ByteArray, fd: Int, transfer: MediaNative.Transfer
    ): ByteArray? = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchMomentsInto(handle, control, fd, transfer.id)
        }
    }

    /**
     * 视频号视频下载：control = {thread, server_id, packet}；回执是 verifiedFile 或 problem。
     * 上限 512 MiB，由 Rust 侧校验容器与字节数。
     */
    internal suspend fun fetchChannelsInto(
        control: ByteArray, fd: Int, transfer: MediaNative.Transfer
    ): ByteArray? = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            MediaNative.fetchChannelsInto(handle, control, fd, transfer.id)
        }
    }

    /** 云笔记新建/编辑（favorite_notes::Request）；fds 为空表示纯文字笔记。 */
    internal suspend fun favoriteUpload(
        request: ByteArray, fds: IntArray?, transfer: Long, timeoutMillis: Long = 180_000
    ): ByteArray? = native(timeoutMillis) { XmNative.favoriteUpload(handle, request, fds, transfer) }

    /**
     * 取当前前台通话的 PCM 端口；返回 0 表示这次通话没有可取端口（未接通、已结束或租约失效）。
     * Rust 侧只用 try_lock 取会话状态，所以这里不持有调用锁；失败一律以 0 表达，调用方按未接通处理。
     */
    internal suspend fun takeCallAudio(generation: Long, id: String): Long = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            XmNative.takeCallAudio(handle, generation, id.toByteArray(Charsets.UTF_8))
        }
    }

    /** 同一次通话的视频端口；0 表示不可用。语义与 [takeCallAudio] 相同。 */
    internal suspend fun takeCallVideo(generation: Long, id: String): Long = withContext(Dispatchers.IO) {
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            XmNative.takeCallVideo(handle, generation, id.toByteArray(Charsets.UTF_8))
        }
    }

    /**
    * A blocking JNI call cannot be interrupted by coroutine cancellation, so
     * the deadline closes the session, which revokes the in-flight native call.
     * The session is unusable afterwards.
     */
    suspend fun call(request: JSONObject, timeoutMillis: Long): JSONObject = coroutineScope {
        require(timeoutMillis > 0) { "Timeout must be positive" }
        val timedOut = AtomicBoolean(false)
        val watchdog = launch(Dispatchers.IO) {
            delay(timeoutMillis)
            timedOut.set(true)
            close()
        }
        try {
            val reply = call(request)
            if (timedOut.get()) throw TimedOut()
            reply
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            throw if (timedOut.get()) TimedOut() else failure
        } finally {
            watchdog.cancel()
        }
    }

    /** Revoke promptly, then release off the UI thread after the last call drains. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        lifetime.read { XmNative.sessionCancel(handle) }
        cleanup.execute {
            lifetime.write {
                XmNative.sessionFree(handle)
                handle = 0
            }
        }
    }

    companion object {
        private val cleanup = Executors.newSingleThreadExecutor { task ->
            Thread(task, "litetalk-session-cleanup").apply { isDaemon = true }
        }

        /** DNS preparation creates a transient device; it does not request a QR or log in. */
        suspend fun discover(installation: ByteArray): RustSession {
            require(installation.size == 16)
            // Return through withContext can be cancelled after allocating the handle.
            // Retain it here so that cancellation cannot leak native ownership.
            var created: RustSession? = null
            try {
                return withContext(Dispatchers.IO) {
                    val bytes = XmNative.prepareDiscovery()
                        ?: error("Direct route preparation unavailable")
                    val envelope = JSONObject(String(bytes, Charsets.UTF_8))
                    check(envelope.optString("kind") == "direct_profile") {
                        "Direct route preparation failed"
                    }
                    val profile = Base64.decode(envelope.getString("profile"), Base64.DEFAULT)
                    val handle = XmNative.sessionNewDiscovery(profile, installation)
                    check(handle != 0L) { "Invalid discovery profile" }
                    RustSession(handle).also { created = it }
                }
            } catch (failure: Throwable) {
                created?.close()
                throw failure
            }
        }

        /**
         * Reopen an accepted account from its saved route. [route] may be
         * refreshed later; [vault] must stay the bytes that located the slot
         * `accept_discovered` wrote. Neither the network nor Keystore is
         * touched here.
         */
        suspend fun reopen(route: ByteArray, vault: ByteArray, installation: ByteArray): RustSession {
            require(installation.size == 16)
            require(route.isNotEmpty() && route.size <= 16 * 1024)
            require(vault.isNotEmpty() && vault.size <= 16 * 1024)
            var created: RustSession? = null
            try {
                return withContext(Dispatchers.IO) {
                    val handle = XmNative.sessionNewDirectRoute(route, vault, installation)
                    check(handle != 0L) { "Saved route was rejected" }
                    RustSession(handle).also { created = it }
                }
            } catch (failure: Throwable) {
                created?.close()
                throw failure
            }
        }

        /**
         * Re-resolves the bootstrap addresses of a stored route without opening a session.
         * Returns the refreshed profile, or null when the host answered a problem (offline,
         * busy or an invalid profile); the caller keeps the previous route in that case.
         */
        suspend fun refreshRoute(route: ByteArray): ByteArray? = withContext(Dispatchers.IO) {
            require(route.isNotEmpty() && route.size <= 16 * 1024)
            val bytes = XmNative.refreshDirectProfile(route) ?: return@withContext null
            val envelope = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
                ?: return@withContext null
            if (envelope.optString("kind") != "direct_profile") return@withContext null
            val profile = runCatching { Base64.decode(envelope.getString("profile"), Base64.DEFAULT) }.getOrNull()
            profile?.takeIf { it.isNotEmpty() && it.size <= 16 * 1024 }
        }

        /** XM_DIRECT_ROUTE_* bits of a stored route, 0 when it cannot be decoded. */
        suspend fun routeCoverage(route: ByteArray): Int = withContext(Dispatchers.IO) {
            if (route.isEmpty() || route.size > 16 * 1024) 0 else XmNative.directRouteCoverage(route)
        }

        /** True when [route] still describes the same enrollment as the [vault] binding. */
        suspend fun routesMatch(route: ByteArray, vault: ByteArray): Boolean = withContext(Dispatchers.IO) {
            route.isNotEmpty() && vault.isNotEmpty() && XmNative.directProfilesMatch(route, vault)
        }

        /**
         * One short and one long bootstrap connect-and-close probe; never logs in.
         * The Rust probe bounds each connect itself, so this only awaits the reply.
         */
        suspend fun probeRoutes(route: ByteArray): JSONObject? = withContext(Dispatchers.IO) {
            if (route.isEmpty() || route.size > 16 * 1024) return@withContext null
            XmNative.probeDirectRoutes(route)?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }
        }
    }
}
