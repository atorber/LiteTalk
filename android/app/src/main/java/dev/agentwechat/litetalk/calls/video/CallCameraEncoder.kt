package dev.agentwechat.litetalk.calls.video

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.native.XmNative
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * 本机镜头上行：Camera2 采集 → MediaCodec 表面编码 → Annex-B 帧 → Rust `xm_call_video_camera_frame`。
 *
 * 状态机完全跟着 Rust 的 `xm_call_video_camera_status` / `camera_generation` 走：
 * 只有对端接受（generation != 0）才真正开相机；generation 变化就重建采集与编码器；
 * 状态一掉回 OFF / WAITING / UNAVAILABLE 就释放相机与编码器。
 *
 * 线程模型：一个 loop 线程做状态轮询 + 编码输出消费；相机回调跑在独立的 HandlerThread。
 * 任何公开方法都可以从主线程调用。
 */
internal class CallCameraEncoder(
    context: Context,
    private val port: Long,
    private val onStatus: (CallCameraStatus) -> Unit,
    private val onStats: (Stats) -> Unit,
    private val onError: (String?) -> Unit,
    /** 当前镜头是否前置（用于本机预览镜像）；换镜头成功后回调。 */
    private val onFacing: (Boolean) -> Unit = {},
) {
    data class Stats(val captured: Int = 0, val encoded: Int = 0, val queued: Int = 0)

    private data class CameraChoice(val id: String, val facing: Int, val orientation: Int)

    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val running = AtomicBoolean(false)

    private var loopThread: Thread? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    @Volatile private var device: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    @Volatile private var sessionPreview: Surface? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null

    private var activeGeneration = 0
    private var failedGeneration = 0
    private var generationStartedMs = 0L
    private var lastSentMs = 0
    private var facing = CameraCharacteristics.LENS_FACING_FRONT
    private var sensorOrientation = 0
    private var configs: List<ByteArray> = emptyList()
    private var captured = 0
    private var encoded = 0
    private var queued = 0
    private var lastStatus = CallCameraStatus.UNAVAILABLE

    @Volatile private var previewSurface: Surface? = null
    @Volatile private var pendingSwitch = false

    val isRunning: Boolean get() = running.get()
    val isCameraOpen: Boolean get() = activeGeneration != 0

    /** 前置镜头预览需要水平镜像。 */
    val isFrontCamera: Boolean get() = facing == CameraCharacteristics.LENS_FACING_FRONT

    /** Camera2 的传感器方向（度），用来算本机预览的旋转。 */
    val previewOrientation: Int get() = sensorOrientation

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val thread = HandlerThread("LiteTalkCallCamera").also { it.start() }
        cameraThread = thread
        cameraHandler = Handler(thread.looper)
        loopThread = Thread({ loop() }, "LiteTalkCallCameraLoop").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        loopThread?.interrupt()
        try {
            loopThread?.join(1000)
        } catch (_: InterruptedException) {
        }
        loopThread = null
        releaseCapture()
        activeGeneration = 0
        try {
            cameraThread?.quitSafely()
        } catch (_: Exception) {
        }
        cameraThread = null
        cameraHandler = null
        previewSurface = null
    }

    /** Compose 里 SurfaceView 的 Surface；null 表示预览不可用，但编码仍继续。 */
    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
    }

    /** 前后摄像头切换：保持同一个 Rust generation，重建相机+编码器。 */
    fun switchCamera() {
        pendingSwitch = true
    }

    private fun loop() {
        var lastPoll = 0L
        while (running.get()) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastPoll >= POLL_MILLIS) {
                lastPoll = now
                runCatching { pollStatus() }
            }
            if (pendingSwitch) {
                pendingSwitch = false
                runCatching { switchCameraInternal() }
            }
            if (activeGeneration != 0) {
                runCatching { drainEncoder() }
            }
            try {
                Thread.sleep(4)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun pollStatus() {
        val status = CallCameraStatus.of(XmNative.callVideoCameraStatus(port))
        if (status != lastStatus) {
            lastStatus = status
            onStatus(status)
        }
        val generation = XmNative.callVideoCameraGeneration(port)
        if (status == CallCameraStatus.ON && generation != 0) {
            if (generation != activeGeneration && generation != failedGeneration) {
                startCapture(generation)
            } else if (activeGeneration == generation) {
                if (XmNative.callVideoCameraNeedKeyframe(port, generation)) requestKeyframe()
                if (session != null && sessionPreview !== previewSurface) recreateSession()
            }
            if (activeGeneration == generation) onStats(Stats(captured, encoded, queued))
        } else {
            failedGeneration = 0
            if (activeGeneration != 0) stopCapture()
        }
    }

    private fun startCapture(generation: Int, isSwitch: Boolean = false) {
        releaseCapture()
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            failedGeneration = generation
            onError(tr("没有相机权限，无法开启本机镜头。"))
            return
        }
        val wireCodec = XmNative.callVideoCameraCodec(port)
        val mime = CallVideoCodec.mime(wireCodec)
        if (mime == null) {
            failedGeneration = generation
            onError(tr("设备不支持当前视频编码。"))
            return
        }
        val choice = pickCamera(facing) ?: run {
            failedGeneration = generation
            onError(tr("没有可用的摄像头。"))
            return
        }
        if (!startCodec(mime)) {
            failedGeneration = generation
            onError(tr("无法启动视频编码器。"))
            return
        }
        facing = choice.facing
        sensorOrientation = choice.orientation
        onFacing(facing == CameraCharacteristics.LENS_FACING_FRONT)
        if (!isSwitch) {
            generationStartedMs = SystemClock.elapsedRealtime()
            lastSentMs = 0
            captured = 0
            encoded = 0
            queued = 0
        }
        activeGeneration = generation
        openCamera(choice.id, generation)
        if (XmNative.callVideoCameraNeedKeyframe(port, generation)) requestKeyframe()
    }

    private fun stopCapture() {
        releaseCapture()
        activeGeneration = 0
        onStats(Stats(captured, encoded, queued))
    }

    private fun failCapture(generation: Int, message: String?) {
        if (activeGeneration != generation) return
        releaseCapture()
        activeGeneration = 0
        failedGeneration = generation
        onError(message)
    }

    private fun releaseCapture() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        sessionPreview = null
        runCatching { device?.close() }
        device = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        configs = emptyList()
    }

    private fun startCodec(mime: String): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(mime, ENCODE_WIDTH, ENCODE_HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_INTERVAL_SECONDS)
            }
            val c = MediaCodec.createEncoderByType(mime)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val s = c.createInputSurface()
            c.start()
            codec = c
            inputSurface = s
            true
        } catch (error: Exception) {
            runCatching { codec?.release() }
            codec = null
            inputSurface = null
            false
        }
    }

    private fun pickCamera(preferred: Int): CameraChoice? {
        val ids = try {
            cameraManager.cameraIdList
        } catch (_: CameraAccessException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        val choices = ids.mapNotNull { id ->
            val characteristics = try {
                cameraManager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                return@mapNotNull null
            }
            val lens = characteristics.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
            val orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            CameraChoice(id, lens, orientation)
        }
        return choices.firstOrNull { it.facing == preferred } ?: choices.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(id: String, generation: Int) {
        try {
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running.get() || activeGeneration != generation) {
                        runCatching { camera.close() }
                        return
                    }
                    device = camera
                    createSession(camera, generation)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    failCapture(generation, tr("摄像头已断开。"))
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    failCapture(generation, tr("摄像头发生错误。"))
                }
            }, cameraHandler)
        } catch (error: CameraAccessException) {
            failCapture(generation, tr("无法打开摄像头。"))
        } catch (error: SecurityException) {
            failCapture(generation, tr("没有相机权限，无法开启本机镜头。"))
        }
    }

    private fun createSession(camera: CameraDevice, generation: Int) {
        val encoderSurface = inputSurface ?: return
        val preview = previewSurface
        val surfaces = listOfNotNull(encoderSurface, preview)
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (!running.get() || activeGeneration != generation) {
                    runCatching { configured.close() }
                    return
                }
                session = configured
                sessionPreview = preview
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        surfaces.forEach { addTarget(it) }
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }.build()
                    configured.setRepeatingRequest(request, null, cameraHandler)
                } catch (error: Exception) {
                    failCapture(generation, tr("无法启动摄像头预览。"))
                }
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                failCapture(generation, tr("无法启动摄像头预览。"))
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = surfaces.map { android.hardware.camera2.params.OutputConfiguration(it) }
                val executor = Executor { runnable -> cameraHandler?.post(runnable) }
                camera.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback),
                )
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(surfaces, callback, cameraHandler)
            }
        } catch (error: Exception) {
            failCapture(generation, tr("无法启动摄像头预览。"))
        }
    }

    private fun recreateSession() {
        val cam = device ?: return
        val generation = activeGeneration
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        session = null
        createSession(cam, generation)
    }

    private fun switchCameraInternal() {
        val generation = activeGeneration
        if (generation == 0) return
        val otherFacing = if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        val choice = pickCamera(otherFacing)
        if (choice == null || choice.facing == facing) {
            onError(tr("没有可切换的摄像头。"))
            return
        }
        facing = choice.facing
        onFacing(facing == CameraCharacteristics.LENS_FACING_FRONT)
        startCapture(generation, isSwitch = true)
    }

    private fun drainEncoder() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (running.get() && activeGeneration != 0) {
            val index = try {
                c.dequeueOutputBuffer(info, 0)
            } catch (_: IllegalStateException) {
                return
            }
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                captureCsd(c.outputFormat)
                continue
            }
            if (index < 0) continue
            var released = false
            try {
                val buffer = c.getOutputBuffer(index)
                if (buffer == null) {
                    continue
                }
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val data = ByteArray(info.size)
                buffer.get(data)
                c.releaseOutputBuffer(index, false)
                released = true
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    addConfig(data)
                } else if (data.isNotEmpty()) {
                    onEncodedFrame(data, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0)
                }
            } finally {
                if (!released) runCatching { c.releaseOutputBuffer(index, false) }
            }
        }
    }

    private fun captureCsd(format: MediaFormat) {
        val all = ArrayList<ByteArray>()
        for (i in 0..2) {
            val buffer = format.getByteBuffer("csd-$i") ?: continue
            val data = ByteArray(buffer.remaining())
            buffer.get(data)
            all += splitAnnexB(data)
        }
        if (all.isNotEmpty()) configs = all
        if (format.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
            // no-op: 仅确认输出格式已经就绪。
        }
    }

    private fun addConfig(data: ByteArray) {
        for (unit in splitAnnexB(data)) {
            if (configs.none { it.contentEquals(unit) }) configs = configs + unit
        }
    }

    private fun onEncodedFrame(data: ByteArray, keyframe: Boolean) {
        val generation = activeGeneration
        if (generation == 0) return
        val payload = if (keyframe && configs.isNotEmpty()) {
            val out = ByteArrayOutputStream(data.size + 128)
            for (unit in configs) {
                out.write(byteArrayOf(0, 0, 0, 1))
                out.write(unit)
            }
            out.write(data)
            out.toByteArray()
        } else {
            data
        }
        val elapsed = (SystemClock.elapsedRealtime() - generationStartedMs).toInt().coerceAtLeast(0)
        val captureMs = max(elapsed, lastSentMs + 1)
        val accepted = XmNative.callVideoCameraFrame(port, generation, captureMs, payload)
        if (accepted) lastSentMs = captureMs
        encoded += 1
        captured += 1
        if (accepted) queued += 1
        onStats(Stats(captured, encoded, queued))
    }

    private fun requestKeyframe() {
        val c = codec ?: return
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (_: IllegalStateException) {
        }
    }

    /** 把 Annex-B（含 3/4 字节起始码）切成不含起始码的 NAL 单元。 */
    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val units = ArrayList<ByteArray>()
        var start = -1
        var zeros = 0
        for (i in data.indices) {
            val byte = data[i].toInt() and 0xff
            if (byte == 1 && zeros >= 2) {
                val end = i - zeros
                if (start >= 0 && end > start) units += data.copyOfRange(start, end)
                start = i + 1
            }
            zeros = if (byte == 0) zeros + 1 else 0
        }
        if (start >= 0) {
            val end = data.size - zeros
            if (end > start) units += data.copyOfRange(start, end)
        }
        return units
    }

    private companion object {
        const val POLL_MILLIS = 100L
        const val ENCODE_WIDTH = 640
        const val ENCODE_HEIGHT = 480
        const val FRAME_RATE = 15
        const val BIT_RATE = 350_000
        const val KEYFRAME_INTERVAL_SECONDS = 2
    }
}
