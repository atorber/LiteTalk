package dev.agentwechat.litetalk.call

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import dev.agentwechat.litetalk.native.CallNative
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bidirectional real-time VoIP video engine bridging Rust's `XMCallVideoPort`
 * with Android `MediaCodec` (H.264/HEVC remote decoder + H.264 camera encoder)
 * and `Camera2`.
 *
 * Mirrors iOS `CallVideo.swift` & `CallVideoSender.swift`.
 */
internal class CallVideoEngine(
    private val context: Context,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val cameraEnabled = AtomicBoolean(false)
    private val frontCamera = AtomicBoolean(true)
    /** 1v1 直连通话走 720p@24fps 高清上行；群会议保持 480p@15fps（对齐 iOS `hdDirect`）。 */
    private val hdDirect = AtomicBoolean(true)

    @Volatile private var port: CallNative.VideoPort? = null
    @Volatile private var remoteSurface: Surface? = null
    @Volatile private var localPreviewSurface: Surface? = null
    @Volatile private var decoderThread: Thread? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var encoderInputSurface: Surface? = null
    private var encoderDrainThread: Thread? = null
    private val encoderLock = Any()

    fun start(videoPort: CallNative.VideoPort, enableCamera: Boolean, hd: Boolean = true) {
        if (!running.compareAndSet(false, true)) return
        port = videoPort
        hdDirect.set(hd)
        cameraEnabled.set(enableCamera)
        videoPort.setWatching(true)
        videoPort.requestKeyframe()

        decoderThread = Thread({ runDecoderLoop(videoPort) }, "litetalk-call-vdec").apply {
            isDaemon = true
            start()
        }

        if (enableCamera) {
            startCameraPipeline(videoPort)
        }
    }

    fun attachRemoteSurface(surface: Surface?) {
        remoteSurface = surface
        if (surface != null) {
            port?.requestKeyframe()
        }
    }

    fun attachLocalPreviewSurface(surface: Surface?) {
        val changed = localPreviewSurface !== surface
        localPreviewSurface = surface
        if (changed && running.get() && cameraEnabled.get()) {
            val activePort = port ?: return
            restartCameraPipeline(activePort)
        }
    }

    fun setCameraEnabled(enabled: Boolean, micActive: Boolean = true) {
        val previous = cameraEnabled.getAndSet(enabled)
        val activePort = port ?: return
        activePort.requestCamera(enabled = enabled, mic = micActive, micOnly = false)
        if (enabled && !previous && running.get()) {
            startCameraPipeline(activePort)
        } else if (!enabled && previous) {
            stopCameraPipeline()
        }
    }

    fun switchCamera() {
        frontCamera.set(!frontCamera.get())
        val activePort = port ?: return
        if (running.get() && cameraEnabled.get()) {
            restartCameraPipeline(activePort)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        stopCameraPipeline()
        val activePort = port
        port = null
        activePort?.setWatching(false)

        decoderThread?.interrupt()
        try {
            decoderThread?.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        decoderThread = null
        activePort?.close()
    }

    override fun close() {
        stop()
    }

    private fun runDecoderLoop(videoPort: CallNative.VideoPort) {
        var codec: MediaCodec? = null
        var currentMime: String? = null
        var boundSurface: Surface? = null
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            while (running.get() && videoPort.isActive()) {
                val targetSurface = remoteSurface
                if (targetSurface == null || !targetSurface.isValid) {
                    if (codec != null) {
                        releaseCodec(codec)
                        codec = null
                        boundSurface = null
                        currentMime = null
                    }
                    Thread.sleep(40)
                    continue
                }

                val frame = videoPort.popFrame()
                if (frame == null) {
                    Thread.sleep(10)
                    continue
                }
                if (frame.payload.isEmpty()) continue

                val wantedMime = if (frame.isHevc) {
                    MediaFormat.MIMETYPE_VIDEO_HEVC
                } else {
                    MediaFormat.MIMETYPE_VIDEO_AVC
                }

                if (codec == null || currentMime != wantedMime || boundSurface !== targetSurface) {
                    releaseCodec(codec)
                    codec = createDecoder(wantedMime, targetSurface)
                    currentMime = wantedMime
                    boundSurface = targetSurface
                    if (codec == null) {
                        Thread.sleep(100)
                        continue
                    }
                }

                val activeCodec = codec
                try {
                    val inputIndex = activeCodec.dequeueInputBuffer(15_000)
                    if (inputIndex >= 0) {
                        val inputBuffer = activeCodec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            val toCopy = minOf(frame.payload.size, inputBuffer.remaining())
                            inputBuffer.put(frame.payload, 0, toCopy)
                            val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            activeCodec.queueInputBuffer(
                                inputIndex,
                                0,
                                toCopy,
                                frame.timestampMs * 1000L,
                                flags,
                            )
                        }
                    }

                    var outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 0)
                    while (outIndex >= 0) {
                        activeCodec.releaseOutputBuffer(outIndex, true)
                        outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, 0)
                    }
                } catch (_: Throwable) {
                    releaseCodec(codec)
                    codec = null
                    currentMime = null
                    boundSurface = null
                    videoPort.requestKeyframe()
                }
            }
        } catch (_: InterruptedException) {
            // Normal teardown
        } finally {
            releaseCodec(codec)
        }
    }

    private fun createDecoder(mime: String, surface: Surface): MediaCodec? = runCatching {
        val format = MediaFormat.createVideoFormat(mime, 480, 640)
        MediaCodec.createDecoderByType(mime).apply {
            configure(format, surface, null, 0)
            start()
        }
    }.getOrNull()

    private fun releaseCodec(codec: MediaCodec?) {
        if (codec == null) return
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }

    private fun restartCameraPipeline(videoPort: CallNative.VideoPort) {
        stopCameraPipeline()
        if (running.get() && cameraEnabled.get()) {
            startCameraPipeline(videoPort)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCameraPipeline(videoPort: CallNative.VideoPort) {
        synchronized(encoderLock) {
            if (cameraDevice != null) return
            val thread = HandlerThread("litetalk-call-cam").apply { start() }
            cameraThread = thread
            val handler = Handler(thread.looper)
            cameraHandler = handler

            val codec = if (hdDirect.get()) {
                runCatching {
                    createAvcEncoder(width = 720, height = 1280, bitRate = 1_100_000, fps = 24)
                }.getOrNull() ?: runCatching {
                    createAvcEncoder(width = 480, height = 640, bitRate = 450_000, fps = 15)
                }.getOrNull()
            } else {
                runCatching {
                    createAvcEncoder(width = 480, height = 640, bitRate = 450_000, fps = 15)
                }.getOrNull()
            }

            if (codec == null) {
                stopCameraPipeline()
                return
            }

            val inputSurface = codec.createInputSurface()
            codec.start()
            encoder = codec
            encoderInputSurface = inputSurface

            videoPort.requestCamera(enabled = true, mic = true, micOnly = false)

            encoderDrainThread = Thread({ runEncoderDrainLoop(videoPort, codec) }, "litetalk-call-venc").apply {
                isDaemon = true
                start()
            }

            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val cameraId = selectCameraId(manager, frontCamera.get()) ?: return
            try {
                manager.openCamera(
                    cameraId,
                    object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            synchronized(encoderLock) {
                                if (!running.get() || !cameraEnabled.get()) {
                                    camera.close()
                                    return
                                }
                                cameraDevice = camera
                                createCameraSession(camera, inputSurface, handler)
                            }
                        }

                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                        }

                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                        }
                    },
                    handler,
                )
            } catch (_: SecurityException) {
                stopCameraPipeline()
            } catch (_: Throwable) {
                stopCameraPipeline()
            }
        }
    }

    private fun createAvcEncoder(width: Int, height: Int, bitRate: Int, fps: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun createCameraSession(
        camera: CameraDevice,
        encoderSurface: Surface,
        handler: Handler,
    ) {
        val targets = buildList {
            add(encoderSurface)
            val preview = localPreviewSurface
            if (preview != null && preview.isValid) {
                add(preview)
            }
        }
        val requestBuilder = runCatching {
            camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                targets.forEach { addTarget(it) }
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
        }.getOrNull() ?: return

        @Suppress("DEPRECATION")
        runCatching {
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        synchronized(encoderLock) {
                            if (!running.get() || !cameraEnabled.get()) {
                                session.close()
                                return
                            }
                            captureSession = session
                            runCatching {
                                session.setRepeatingRequest(requestBuilder.build(), null, handler)
                            }
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        session.close()
                    }
                },
                handler,
            )
        }
    }

    private fun runEncoderDrainLoop(videoPort: CallNative.VideoPort, codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var cachedConfig: ByteArray? = null
        val startMs = SystemClock.elapsedRealtime()
        try {
            while (running.get() && cameraEnabled.get() && videoPort.isActive()) {
                val gen = videoPort.cameraGeneration()
                if (videoPort.cameraNeedsKeyframe(gen)) {
                    val params = Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
                    }
                    runCatching { codec.setParameters(params) }
                }

                val outIndex = codec.dequeueOutputBuffer(info, 25_000)
                if (outIndex < 0) continue
                try {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0) {
                        val chunk = extractBufferBytes(outBuf, info.offset, info.size)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                        if (isConfig) {
                            cachedConfig = chunk
                        } else {
                            val payload = if (isKey && cachedConfig != null) {
                                ByteArray(cachedConfig!!.size + chunk.size).also { combined ->
                                    System.arraycopy(cachedConfig!!, 0, combined, 0, cachedConfig!!.size)
                                    System.arraycopy(chunk, 0, combined, cachedConfig!!.size, chunk.size)
                                }
                            } else {
                                chunk
                            }
                            val captureMs = (SystemClock.elapsedRealtime() - startMs).toInt().coerceAtLeast(0)
                            videoPort.sendCameraFrame(gen, captureMs, payload)
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(outIndex, false)
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown
        } catch (_: Throwable) {
            // Encoder released
        }
    }

    private fun extractBufferBytes(buffer: ByteBuffer, offset: Int, size: Int): ByteArray {
        val out = ByteArray(size)
        val prevPos = buffer.position()
        val prevLim = buffer.limit()
        buffer.position(offset)
        buffer.limit(offset + size)
        buffer.get(out)
        buffer.position(prevPos)
        buffer.limit(prevLim)
        return out
    }

    private fun selectCameraId(manager: CameraManager, preferFront: Boolean): String? {
        val targetFacing = if (preferFront) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = runCatching { manager.cameraIdList }.getOrNull().orEmpty()
        return ids.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == targetFacing
            }.getOrDefault(false)
        } ?: ids.firstOrNull()
    }

    private fun stopCameraPipeline() {
        synchronized(encoderLock) {
            runCatching { captureSession?.close() }
            captureSession = null
            runCatching { cameraDevice?.close() }
            cameraDevice = null

            encoderDrainThread?.interrupt()
            encoderDrainThread = null

            releaseCodec(encoder)
            encoder = null
            runCatching { encoderInputSurface?.release() }
            encoderInputSurface = null

            cameraThread?.quitSafely()
            cameraThread = null
            cameraHandler = null
        }
    }
}
