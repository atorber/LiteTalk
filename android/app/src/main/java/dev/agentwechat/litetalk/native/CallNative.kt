package dev.agentwechat.litetalk.native

import java.util.concurrent.atomic.AtomicLong

/**
 * Kotlin JNI surface for real-time VoIP audio/video ports, PiP suspension,
 * MiniProgram package handoff, video streaming, and forwarded calls (`call_bridge.c`).
 */
internal object CallNative {
    init {
        System.loadLibrary("xiaomei")
    }

    const val AUDIO_SAMPLE_RATE = 16000
    const val AUDIO_FRAME_SAMPLES = 320

    class VideoFrame(
        val timestampMs: Long,
        val codec: Int,
        val orientation: Int,
        val flags: Int,
        val payload: ByteArray,
    ) {
        val isHevc: Boolean get() = codec == 2
        val isKeyframe: Boolean get() = (flags and 0x01) != 0
    }

    class AudioPort internal constructor(handle: Long) : AutoCloseable {
        private val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L

        fun isActive(): Boolean {
            val h = raw.get()
            return h != 0L && audioActive(h)
        }

        fun captureGeneration(): Int {
            val h = raw.get()
            return if (h == 0L) 0 else audioCaptureGeneration(h)
        }

        fun render(outPcm: ShortArray): Boolean {
            val h = raw.get()
            return h != 0L && audioRender(h, outPcm)
        }

        fun capture(generation: Int, inPcm: ShortArray): Boolean {
            val h = raw.get()
            return h != 0L && audioCapture(h, generation, inPcm)
        }

        fun setMuted(muted: Boolean): Boolean {
            val h = raw.get()
            return h != 0L && audioSetMuted(h, muted)
        }

        fun stop() {
            val h = raw.get()
            if (h != 0L) audioStop(h)
        }

        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) {
                audioStop(h)
                audioFree(h)
            }
        }
    }

    class VideoPort internal constructor(handle: Long) : AutoCloseable {
        private val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L

        fun isActive(): Boolean {
            val h = raw.get()
            return h != 0L && videoActive(h)
        }

        fun setWatching(watching: Boolean): Boolean {
            val h = raw.get()
            return h != 0L && videoSetWatching(h, watching)
        }

        fun requestKeyframe() {
            val h = raw.get()
            if (h != 0L) videoRequestKeyframe(h)
        }

        fun resync() {
            val h = raw.get()
            if (h != 0L) videoResync(h)
        }

        fun popFrame(): VideoFrame? {
            val h = raw.get()
            if (h == 0L) return null
            val packed = videoPopFrame(h) ?: return null
            if (packed.size <= 7) return null
            val ts = ((packed[0].toLong() and 0xFF) shl 24) or
                ((packed[1].toLong() and 0xFF) shl 16) or
                ((packed[2].toLong() and 0xFF) shl 8) or
                (packed[3].toLong() and 0xFF)
            val codec = packed[4].toInt() and 0xFF
            val orientation = packed[5].toInt() and 0xFF
            val flags = packed[6].toInt() and 0xFF
            val payload = packed.copyOfRange(7, packed.size)
            return VideoFrame(ts, codec, orientation, flags, payload)
        }

        fun cameraCodec(): Int {
            val h = raw.get()
            return if (h == 0L) 0 else videoCameraCodec(h)
        }

        fun requestCamera(enabled: Boolean, mic: Boolean, micOnly: Boolean = false): Boolean {
            val h = raw.get()
            return h != 0L && videoCameraRequest(h, enabled, mic, micOnly)
        }

        fun cameraStatus(): Int {
            val h = raw.get()
            return if (h == 0L) 0 else videoCameraStatus(h)
        }

        fun cameraGeneration(): Int {
            val h = raw.get()
            return if (h == 0L) 0 else videoCameraGeneration(h)
        }

        fun cameraNeedsKeyframe(generation: Int): Boolean {
            val h = raw.get()
            return h != 0L && videoCameraNeedsKeyframe(h, generation)
        }

        fun cameraSentPackets(): Long {
            val h = raw.get()
            return if (h == 0L) 0L else videoCameraSentPackets(h)
        }

        fun sendCameraFrame(generation: Int, captureMs: Int, annexB: ByteArray): Boolean {
            val h = raw.get()
            return h != 0L && videoCameraSendFrame(h, generation, captureMs, annexB)
        }

        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) videoFree(h)
        }
    }

    class MiniProgramPackageHandle internal constructor(handle: Long) : AutoCloseable {
        internal val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L

        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) freeMiniProgram(h)
        }
    }

    /**
     * An opened video stream. Rust never retains the signal pointer and re-checks it
     * on every read, so [signal] must stay open for the whole lifetime of this
     * handle: closing the Transfer revokes the stream and reads then return null.
     * Reads are serialized by the owner; the exclusive output buffer holds [length]
     * bytes and no partial output is produced on error.
     */
    class VideoStreamHandle internal constructor(handle: Long, private val signal: Long) : AutoCloseable {
        private val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L
        val length: Long
            get() {
                val h = raw.get()
                return if (h == 0L) 0L else videoStreamLength(h)
            }
        val format: Int
            get() {
                val h = raw.get()
                return if (h == 0L) 0 else videoStreamFormat(h)
            }

        fun read(offset: Long, length: Int): ByteArray? {
            val h = raw.get()
            return if (h == 0L) null else videoStreamRead(h, offset, length, signal)
        }

        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) videoStreamFree(h)
        }
    }

    /** Multi-party conference receive-only video roster (`XMConferenceVideo`). */
    class ConferenceVideoGrid internal constructor(handle: Long) : AutoCloseable {
        private val raw = AtomicLong(handle)
        val isOpen: Boolean get() = raw.get() != 0L

        fun tracks(): IntArray {
            val h = raw.get()
            if (h == 0L) return IntArray(0)
            return conferenceVideoTracks(h) ?: IntArray(0)
        }

        fun setWatching(ticket: Int): Boolean {
            val h = raw.get()
            return h != 0L && conferenceVideoSetWatching(h, ticket)
        }

        fun identity(ticket: Int): String {
            val h = raw.get()
            if (h == 0L) return ""
            val bytes = conferenceVideoIdentity(h, ticket) ?: return ""
            return String(bytes, Charsets.UTF_8)
        }

        fun videoPort(ticket: Int): VideoPort? {
            val h = raw.get()
            if (h == 0L) return null
            val port = conferenceVideoPort(h, ticket)
            return if (port == 0L) null else VideoPort(port)
        }

        fun isFailed(): Boolean {
            val h = raw.get()
            return h == 0L || conferenceVideoFailed(h)
        }

        override fun close() {
            val h = raw.getAndSet(0L)
            if (h != 0L) conferenceVideoFree(h)
        }
    }

    fun openAudioPreview(): AudioPort? {
        val raw = createAudioPreview()
        return if (raw == 0L) null else AudioPort(raw)
    }

    @JvmStatic external fun sessionCallForwarded(handle: Long, request: ByteArray): ByteArray?
    @JvmStatic external fun suspendForCallPip(session: Long, generation: Long, callId: ByteArray): Boolean

    @JvmStatic external fun takeMiniProgram(session: Long, id: ByteArray): Long
    @JvmStatic external fun restoreMiniProgram(session: Long, generation: Long, packageHandle: Long): Int
    @JvmStatic external fun freeMiniProgram(packageHandle: Long)

    @JvmStatic external fun takeCallAudio(session: Long, generation: Long, callId: ByteArray): Long
    @JvmStatic external fun audioRender(port: Long, outPcm: ShortArray): Boolean
    @JvmStatic external fun audioCapture(port: Long, captureGen: Int, inPcm: ShortArray): Boolean
    @JvmStatic external fun audioActive(port: Long): Boolean
    @JvmStatic external fun audioCaptureGeneration(port: Long): Int
    @JvmStatic external fun audioSetMuted(port: Long, muted: Boolean): Boolean
    @JvmStatic external fun audioStop(port: Long)
    @JvmStatic external fun audioFree(port: Long)

    @JvmStatic external fun takeCallVideo(session: Long, generation: Long, callId: ByteArray): Long
    @JvmStatic external fun videoPopFrame(port: Long): ByteArray?
    @JvmStatic external fun videoActive(port: Long): Boolean
    @JvmStatic external fun videoSetWatching(port: Long, watching: Boolean): Boolean
    @JvmStatic external fun videoRequestKeyframe(port: Long)
    @JvmStatic external fun videoResync(port: Long)
    @JvmStatic external fun videoFree(port: Long)
    @JvmStatic external fun videoCameraCodec(port: Long): Int
    @JvmStatic external fun videoCameraRequest(port: Long, enabled: Boolean, mic: Boolean, micOnly: Boolean): Boolean
    @JvmStatic external fun videoCameraStatus(port: Long): Int
    @JvmStatic external fun videoCameraGeneration(port: Long): Int
    @JvmStatic external fun videoCameraNeedsKeyframe(port: Long, gen: Int): Boolean
    @JvmStatic external fun videoCameraSentPackets(port: Long): Long
    @JvmStatic external fun videoCameraSendFrame(port: Long, gen: Int, captureMs: Int, data: ByteArray): Boolean

    /**
     * Open a foreground video stream. [transfer] is a MediaNative.Transfer slot ID;
     * Rust requires a live signal for open and for every later read. When open
     * returns 0, [error] receives a sanitized `stage: detail` reason (no URL, body,
     * cookie or socket address), so a failure is diagnosable instead of silent.
     * [error] must be at least 256 bytes.
     */
    @JvmStatic
    external fun videoStreamOpen(
        session: Long, control: ByteArray, transfer: Long, error: ByteArray,
    ): Long
    @JvmStatic external fun videoStreamLength(stream: Long): Long
    @JvmStatic external fun videoStreamFormat(stream: Long): Int
    @JvmStatic
    external fun videoStreamRead(stream: Long, offset: Long, length: Int, transfer: Long): ByteArray?
    @JvmStatic external fun videoStreamFree(stream: Long)

    @JvmStatic external fun createAudioPreview(): Long

    @JvmStatic external fun takeConferenceVideo(session: Long, generation: Long, callId: ByteArray): Long
    @JvmStatic external fun conferenceVideoTracks(grid: Long): IntArray?
    @JvmStatic external fun conferenceVideoSetWatching(grid: Long, ticket: Int): Boolean
    @JvmStatic external fun conferenceVideoIdentity(grid: Long, ticket: Int): ByteArray?
    @JvmStatic external fun conferenceVideoPort(grid: Long, ticket: Int): Long
    @JvmStatic external fun conferenceVideoFailed(grid: Long): Boolean
    @JvmStatic external fun conferenceVideoFree(grid: Long)
}
