package dev.agentwechat.litetalk.call

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import dev.agentwechat.litetalk.native.CallNative
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex 16 kHz mono PCM16 (20 ms / 320 samples) Android audio engine
 * bridged directly to Rust's `XMCallAudioPort`.
 *
 * Mirrors iOS `CallDeviceAudio.swift`:
 * - Uses `VOICE_COMMUNICATION` source & usage for platform AEC/NS/AGC.
 * - Tracks `captureGeneration()` so muted/suspended transitions drop stale frames.
 * - Supports earpiece / loudspeaker / Bluetooth routing with proper AudioFocus teardown.
 */
internal class CallAudioEngine(
    private val context: Context,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)

    @Volatile private var port: CallNative.AudioPort? = null
    @Volatile private var captureThread: Thread? = null
    @Volatile private var renderThread: Thread? = null

    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeakerphone: Boolean = false

    fun start(audioPort: CallNative.AudioPort, initialSpeaker: Boolean = false) {
        if (!running.compareAndSet(false, true)) return
        port = audioPort
        speakerOn.set(initialSpeaker)
        configureAudioRouting(initialSpeaker)
        audioPort.setMuted(muted.get())

        val render = Thread({ runRenderLoop(audioPort) }, "litetalk-call-render").apply {
            isDaemon = true
            start()
        }
        val capture = Thread({ runCaptureLoop(audioPort) }, "litetalk-call-capture").apply {
            isDaemon = true
            start()
        }
        renderThread = render
        captureThread = capture
    }

    fun setMuted(isMuted: Boolean) {
        muted.set(isMuted)
        port?.setMuted(isMuted)
    }

    fun setSpeakerphone(enabled: Boolean) {
        speakerOn.set(enabled)
        val manager = audioManager ?: return
        applySpeakerRoute(manager, enabled)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val activePort = port
        port = null
        activePort?.stop()

        captureThread?.interrupt()
        renderThread?.interrupt()
        try {
            captureThread?.join(400)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            renderThread?.join(400)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        captureThread = null
        renderThread = null

        activePort?.close()
        restoreAudioRouting()
    }

    override fun close() {
        stop()
    }

    private fun configureAudioRouting(useSpeaker: Boolean) {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager = manager
        previousAudioMode = manager.mode
        @Suppress("DEPRECATION")
        previousSpeakerphone = manager.isSpeakerphoneOn

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(false)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener {}
            .build()
        focusRequest = request
        manager.requestAudioFocus(request)

        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        applySpeakerRoute(manager, useSpeaker)
    }

    private fun applySpeakerRoute(manager: AudioManager, useSpeaker: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val desiredType = if (useSpeaker) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            val devices = manager.availableCommunicationDevices
            val target = devices.firstOrNull { it.type == desiredType }
                ?: if (!useSpeaker) {
                    devices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
                    }
                } else {
                    null
                }
            if (target != null) {
                manager.setCommunicationDevice(target)
            } else {
                manager.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = useSpeaker
        }
    }

    private fun restoreAudioRouting() {
        val manager = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            manager.isSpeakerphoneOn = previousSpeakerphone
        }
        manager.mode = previousAudioMode
        focusRequest?.let { manager.abandonAudioFocusRequest(it) }
        focusRequest = null
        audioManager = null
    }

    private fun runRenderLoop(audioPort: CallNative.AudioPort) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(
            CallNative.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val frameBytes = CallNative.AUDIO_FRAME_SAMPLES * 2
        val bufferSize = maxOf(minBuf, frameBytes * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(CallNative.AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
            }
            .build()

        val pcm = ShortArray(CallNative.AUDIO_FRAME_SAMPLES)
        try {
            track.play()
            while (running.get() && audioPort.isActive()) {
                val ok = audioPort.render(pcm)
                if (!ok) {
                    pcm.fill(0)
                    Thread.sleep(10)
                    continue
                }
                val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0) break
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (_: Throwable) {
            // Device audio failure ends render cleanly
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(audioPort: CallNative.AudioPort) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(
            CallNative.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val frameBytes = CallNative.AUDIO_FRAME_SAMPLES * 2
        val bufferSize = maxOf(minBuf, frameBytes * 4)

        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(CallNative.AUDIO_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (_: SecurityException) {
            return
        } catch (_: Throwable) {
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        val aec = if (AcousticEchoCanceler.isAvailable()) {
            runCatching {
                AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else {
            null
        }
        val ns = if (NoiseSuppressor.isAvailable()) {
            runCatching {
                NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        } else {
            null
        }

        val pcm = ShortArray(CallNative.AUDIO_FRAME_SAMPLES)
        try {
            recorder.startRecording()
            while (running.get() && audioPort.isActive()) {
                var offset = 0
                while (offset < pcm.size && running.get()) {
                    val read = recorder.read(pcm, offset, pcm.size - offset, AudioRecord.READ_BLOCKING)
                    if (read <= 0) break
                    offset += read
                }
                if (offset < pcm.size || !running.get()) break
                if (muted.get()) {
                    pcm.fill(0)
                }
                val gen = audioPort.captureGeneration()
                audioPort.capture(gen, pcm)
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (_: Throwable) {
            // Recorder teardown
        } finally {
            runCatching { recorder.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { recorder.release() }
        }
    }
}
