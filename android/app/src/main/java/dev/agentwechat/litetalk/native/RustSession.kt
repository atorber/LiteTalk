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

    /** Large-payload forwarded session call (e.g. MiniProgram assets / JSAPI bridge). */
    suspend fun callForwarded(request: JSONObject): JSONObject {
        val bytes = request.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 4 * 1024 * 1024) { "Forwarded request too large" }
        return withContext(Dispatchers.IO) {
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = CallNative.sessionCallForwarded(handle, bytes)
                    ?: error("Native forwarded call returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }
    }

    internal suspend fun takeCallAudio(generation: Long, callId: String): CallNative.AudioPort? =
        withContext(Dispatchers.IO) {
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val raw = CallNative.takeCallAudio(handle, generation, callId.toByteArray(Charsets.UTF_8))
                if (raw == 0L) null else CallNative.AudioPort(raw)
            }
        }

    internal suspend fun takeCallVideo(generation: Long, callId: String): CallNative.VideoPort? =
        withContext(Dispatchers.IO) {
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val raw = CallNative.takeCallVideo(handle, generation, callId.toByteArray(Charsets.UTF_8))
                if (raw == 0L) null else CallNative.VideoPort(raw)
            }
        }

    internal suspend fun takeConferenceVideo(generation: Long, callId: String): CallNative.ConferenceVideoGrid? =
        withContext(Dispatchers.IO) {
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val raw = CallNative.takeConferenceVideo(handle, generation, callId.toByteArray(Charsets.UTF_8))
                if (raw == 0L) null else CallNative.ConferenceVideoGrid(raw)
            }
        }

    internal fun suspendForCallPip(generation: Long, callId: String): Boolean = lifetime.read {
        if (closed.get() || handle == 0L) return@read false
        CallNative.suspendForCallPip(handle, generation, callId.toByteArray(Charsets.UTF_8))
    }

    internal suspend fun takeMiniProgram(sessionId: String): CallNative.MiniProgramPackageHandle? =
        withContext(Dispatchers.IO) {
            lifetime.read {
                if (handle == 0L) return@read null
                val raw = CallNative.takeMiniProgram(handle, sessionId.toByteArray(Charsets.UTF_8))
                if (raw == 0L) null else CallNative.MiniProgramPackageHandle(raw)
            }
        }

    internal suspend fun restoreMiniProgram(
        generation: Long,
        pkg: CallNative.MiniProgramPackageHandle,
    ): Int = withContext(Dispatchers.IO) {
        lifetime.read {
            if (closed.get() || handle == 0L) return@read 0
            val pkgPtr = pkg.raw.get()
            if (pkgPtr == 0L) return@read 2
            CallNative.restoreMiniProgram(handle, generation, pkgPtr)
        }
    }

    internal suspend fun openVideoStream(control: ByteArray): CallNative.VideoStreamHandle? =
        withContext(Dispatchers.IO) {
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val raw = CallNative.videoStreamOpen(handle, control)
                if (raw == 0L) null else CallNative.VideoStreamHandle(raw)
            }
        }

    internal suspend fun sendPicture(control: JSONObject, jpeg: ByteArray): JSONObject =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = UploadPushNative.sendPicture(handle, bytes, jpeg)
                    ?: error("Native picture send returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }

    internal suspend fun sendOriginalPicture(
        control: JSONObject,
        jpeg: ByteArray,
        sourceFd: Int,
        journalFd: Int,
        transfer: MediaNative.Transfer,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.sendOriginalPicture(
                handle, bytes, jpeg, sourceFd, journalFd, transfer.id,
            ) ?: error("Native original picture send returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun sendVideo(
        control: JSONObject,
        movie: ByteArray,
        poster: ByteArray,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.sendVideo(handle, bytes, movie, poster)
                ?: error("Native video send returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun sendOriginalVideo(
        control: JSONObject,
        movie: ByteArray,
        poster: ByteArray,
        sourceFd: Int,
        journalFd: Int,
        transfer: MediaNative.Transfer,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.sendOriginalVideo(
                handle, bytes, movie, poster, sourceFd, journalFd, transfer.id,
            ) ?: error("Native original video send returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun sendVoice(control: JSONObject, pcm: ByteArray): JSONObject =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = UploadPushNative.sendVoice(handle, bytes, pcm)
                    ?: error("Native voice send returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }

    internal suspend fun sendFile(control: JSONObject, contents: ByteArray): JSONObject =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = UploadPushNative.sendFile(handle, bytes, contents)
                    ?: error("Native file send returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }

    internal suspend fun sendFileFromFd(
        control: JSONObject,
        sourceFd: Int,
        journalFd: Int,
        transfer: MediaNative.Transfer,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.sendFileFromFd(
                handle, bytes, sourceFd, journalFd, transfer.id,
            ) ?: error("Native file fd send returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun sendSticker(control: JSONObject, gif: ByteArray): JSONObject =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = UploadPushNative.sendSticker(handle, bytes, gif)
                    ?: error("Native sticker send returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }

    internal suspend fun publishMoment(
        control: JSONObject,
        mediaBlobs: List<ByteArray>,
        transfer: MediaNative.Transfer,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        val array = if (mediaBlobs.isEmpty()) null else mediaBlobs.toTypedArray()
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.publishMoment(handle, bytes, array, transfer.id)
                ?: error("Native moment publish returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun favoriteUpload(
        control: JSONObject,
        fds: IntArray?,
        transfer: MediaNative.Transfer,
    ): JSONObject = withContext(Dispatchers.IO) {
        val bytes = control.toString().toByteArray(Charsets.UTF_8)
        lifetime.read {
            check(!closed.get()) { "Session closed" }
            val reply = UploadPushNative.favoriteUpload(handle, bytes, fds, transfer.id)
                ?: error("Native favorite upload returned no reply")
            JSONObject(String(reply, Charsets.UTF_8))
        }
    }

    internal suspend fun librarySticker(control: JSONObject): Pair<Int, ByteArray?> =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            val status = IntArray(1)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val data = UploadPushNative.librarySticker(handle, bytes, status)
                status[0] to data
            }
        }

    internal suspend fun savePreparedSticker(control: JSONObject, gif: ByteArray): JSONObject =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                val reply = UploadPushNative.savePreparedSticker(handle, bytes, gif)
                    ?: error("Native save sticker returned no reply")
                JSONObject(String(reply, Charsets.UTF_8))
            }
        }

    internal suspend fun downloadStickerPack(control: JSONObject): ByteArray? =
        withContext(Dispatchers.IO) {
            val bytes = control.toString().toByteArray(Charsets.UTF_8)
            lifetime.read {
                check(!closed.get()) { "Session closed" }
                UploadPushNative.downloadStickerPack(handle, bytes)
            }
        }

    internal fun enterPassivePush(generation: Long, allowReconnect: Boolean): Boolean = lifetime.read {
        if (closed.get() || handle == 0L) return@read false
        UploadPushNative.enterPassivePush(handle, generation, allowReconnect)
    }

    internal fun resumePassivePush(generation: Long): Boolean = lifetime.read {
        if (closed.get() || handle == 0L) return@read false
        UploadPushNative.resumePassivePush(handle, generation)
    }

    internal fun takePushEvents(generation: Long): Long = lifetime.read {
        if (closed.get() || handle == 0L) return@read 0L
        UploadPushNative.takePushEvents(handle, generation)
    }

    internal fun setPushNetworkPath(generation: Long, path: Int): Boolean = lifetime.read {
        if (closed.get() || handle == 0L) return@read false
        UploadPushNative.setPushNetworkPath(handle, generation, path)
    }

    internal fun setSceneParked(parked: Boolean): Boolean = lifetime.read {
        if (closed.get() || handle == 0L) return@read false
        UploadPushNative.setSceneParked(handle, parked)
    }

    internal fun drainPush() {
        lifetime.read {
            if (!closed.get() && handle != 0L) UploadPushNative.drainPush(handle)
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
    }
}
