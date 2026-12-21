package dev.agentwechat.litetalk.calls

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import dev.agentwechat.litetalk.native.XmNative
import kotlin.concurrent.thread

/**
 * 通话音频引擎：16 kHz mono PCM16。一对线程分别驱动 [AudioRecord] 采集与 [AudioTrack] 播放，
 * 每 20 ms（320 样本）一帧走 JNI 端口；静音时上行补零、播放可整体关断（对方静音感）。端口由
 * 调用方取回并传入，引擎只负责线程与缓冲管理，绝不重试已取消的通话。
 */
internal class CallAudioEngine(
    private val port: Long,
    private val onCallEnded: (String) -> Unit,
) {
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private var renderThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var muted = true
    private var captureGeneration = XmNative.callAudioCaptureGeneration(port)
    private var endNotified = false
    private val endLock = Any()

    fun start() {
        if (running) return
        running = true
        captureGeneration = XmNative.callAudioCaptureGeneration(port)

        val minRecord = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val minTrack = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minRecord, SAMPLES_PER_BUFFER * 4),
        )
        track = AudioTrack(
            AudioManager.STREAM_VOICE_CALL,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minTrack, SAMPLES_PER_BUFFER * 4),
            AudioTrack.MODE_STREAM,
        )
        record?.startRecording()
        track?.play()

        captureThread = thread(name = "call-audio-capture", isDaemon = true) { captureLoop() }
        renderThread = thread(name = "call-audio-render", isDaemon = true) { renderLoop() }
    }

    fun stop() {
        if (!running && record == null && track == null) return
        running = false
        XmNative.callAudioStop(port)
        captureThread?.join(1500)
        renderThread?.join(1500)
        captureThread = null
        renderThread = null
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.pause()
        } catch (_: Exception) {
        }
        record?.release()
        track?.release()
        record = null
        track = null
    }

    fun free() {
        stop()
        XmNative.callAudioFree(port)
    }

    /** mic 开关：mute=true 时上行补零。 */
    fun setMuted(value: Boolean): Boolean {
        if (!running) return false
        if (!XmNative.callAudioSetMuted(port, value)) return false
        muted = value
        return true
    }

    val isMuted: Boolean
        get() = muted

    private fun captureLoop() {
        val buffer = ShortArray(SAMPLES_PER_BUFFER)
        while (running) {
            val read = try {
                record?.read(buffer, 0, buffer.size) ?: -1
            } catch (_: Exception) {
                -1
            }
            if (read <= 0) {
                notifyEnded("capture")
                return
            }
            if (!muted) {
                XmNative.callAudioCapture(port, captureGeneration, buffer.copyOf(read.coerceAtMost(buffer.size)))
            } else {
                val zeros = ShortArray(read)
                XmNative.callAudioCapture(port, captureGeneration, zeros)
            }
            if (!XmNative.callAudioActive(port)) {
                notifyEnded("inactive")
                return
            }
        }
    }

    private fun renderLoop() {
        val buffer = ShortArray(SAMPLES_PER_BUFFER)
        while (running) {
            if (!XmNative.callAudioRender(port, buffer)) {
                notifyEnded("render")
                return
            }
            try {
                track?.write(buffer, 0, buffer.size)
            } catch (_: Exception) {
                notifyEnded("write")
                return
            }
            if (!XmNative.callAudioActive(port)) {
                notifyEnded("inactive")
                return
            }
        }
    }

    private fun notifyEnded(reason: String) {
        synchronized(endLock) {
            if (endNotified) return
            endNotified = true
        }
        onCallEnded(reason)
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val SAMPLES_PER_BUFFER = XmNative.CALL_FRAME_SAMPLES
    }
}
