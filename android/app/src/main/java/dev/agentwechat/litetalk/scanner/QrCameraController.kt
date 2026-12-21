package dev.agentwechat.litetalk.scanner

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.ChecksumException
import com.google.zxing.DecodeHintType
import com.google.zxing.FormatException
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * camera2 扫码取帧器：预览 + YUV_420_888 分析流 + zxing 二维码解码。
 *
 * - [start] / [stop] 幂等，在主线程调用；
 * - 相机回调、ImageReader 回调与解码都在后台 [HandlerThread] 上跑，
 *   解码结果与失败原因都 post 回主线程；
 * - 每 ~200ms 解码一帧，同一内容 2 秒内只回调一次（[QrFrameGate]）。
 */
internal class QrCameraController(
    context: Context,
    private val onDecoded: (String) -> Unit,
    private val onFailure: (QrCameraFailure) -> Unit,
) {
    private val appContext = context.applicationContext
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gate = QrFrameGate()
    private val running = AtomicBoolean(false)

    private var thread: HandlerThread? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var decoder: MultiFormatReader? = null

    private val cameraId: String?
    private val analysisSize: Size?

    /** 预览缓冲区尺寸（传感器方向），供 [applyPreviewTransform] 摆放画面；无可用摄像头时为 null。 */
    val previewSize: Size?

    /** 传感器朝向（度），供 [applyPreviewTransform] 计算需要补的旋转。 */
    val sensorOrientation: Int

    /** 相机存在但没有 YUV_420_888 输出尺寸（区分「没有摄像头」）。 */
    private val formatUnsupported: Boolean

    init {
        var chosenId: String? = null
        var chosenAnalysis: Size? = null
        var chosenPreview: Size? = null
        var orientation = 0
        var unsupported = false
        try {
            val ids = cameraManager.cameraIdList
            val backId = ids.firstOrNull { id ->
                characteristicsOf(id)?.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            val id = backId ?: ids.firstOrNull()
            val characteristics = id?.let { characteristicsOf(it) }
            val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = if (id != null && map != null) pickSizes(map) else null
            if (id != null && map != null && sizes == null) unsupported = true
            if (id != null && sizes != null) {
                chosenId = id
                chosenPreview = sizes.first
                chosenAnalysis = sizes.second
                orientation = characteristics?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            }
        } catch (error: CameraAccessException) {
            // 读取相机列表失败：按「没有可用摄像头」处理，start() 时再上报。
        } catch (error: SecurityException) {
            // 没有相机权限时读取相机列表可能被拒：start() 会先做权限检查。
        }
        cameraId = chosenId
        analysisSize = chosenAnalysis
        previewSize = chosenPreview
        sensorOrientation = orientation
        formatUnsupported = unsupported
    }

    /** 打开相机并开始取帧解码；已在运行时忽略。 */
    fun start(previewSurface: Surface) {
        if (!running.compareAndSet(false, true)) return
        val id = cameraId
        val analysis = analysisSize
        val buffer = previewSize
        if (id == null || analysis == null || buffer == null) {
            fail(if (formatUnsupported) QrCameraFailure.UnsupportedFormat else QrCameraFailure.NoCamera)
            return
        }
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            fail(QrCameraFailure.PermissionDenied)
            return
        }
        val worker = HandlerThread(THREAD_NAME).apply { start() }
        val workerHandler = Handler(worker.looper)
        thread = worker
        decoder = newDecoder()
        val reader = ImageReader.newInstance(analysis.width, analysis.height, ImageFormat.YUV_420_888, 2)
        reader.setOnImageAvailableListener({ source -> onFrame(source) }, workerHandler)
        imageReader = reader
        try {
            cameraManager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get()) {
                            camera.close()
                            return
                        }
                        device = camera
                        createSession(camera, previewSurface, reader.surface, workerHandler)
                    }

                    override fun onDisconnected(camera: CameraDevice) = failIfRunning(QrCameraFailure.InUse)

                    override fun onError(camera: CameraDevice, error: Int) = failIfRunning(failureOfDeviceError(error))
                },
                workerHandler,
            )
        } catch (error: CameraAccessException) {
            fail(failureOfAccessError(error))
        } catch (error: SecurityException) {
            fail(QrCameraFailure.PermissionDenied)
        }
    }

    /** 关闭相机与后台线程；未运行时安全。 */
    fun stop() {
        running.set(false)
        runCatching { session?.stopRepeating() }
        session?.close()
        session = null
        device?.close()
        device = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null
        decoder = null
        thread?.quitSafely()
        thread = null
    }

    /** 停止相机并把失败原因交给页面（主线程回调）。 */
    private fun fail(failure: QrCameraFailure) {
        stop()
        mainHandler.post { onFailure(failure) }
    }

    /** 已经主动 stop() 之后到达的回调不再上报。 */
    private fun failIfRunning(failure: QrCameraFailure) {
        if (running.get()) fail(failure)
    }

    private fun createSession(
        camera: CameraDevice,
        previewSurface: Surface,
        analysisSurface: Surface,
        workerHandler: Handler,
    ) {
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configured: CameraCaptureSession) {
                if (!running.get()) {
                    configured.close()
                    return
                }
                session = configured
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface)
                        addTarget(analysisSurface)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }.build()
                    configured.setRepeatingRequest(request, null, workerHandler)
                } catch (error: CameraAccessException) {
                    fail(failureOfAccessError(error))
                } catch (error: IllegalStateException) {
                    fail(QrCameraFailure.Unexpected(error.message))
                }
            }

            override fun onConfigureFailed(failed: CameraCaptureSession) {
                failIfRunning(QrCameraFailure.Unexpected(null))
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputs = listOf(OutputConfiguration(previewSurface), OutputConfiguration(analysisSurface))
                val executor = Executor { runnable -> workerHandler.post(runnable) }
                camera.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor, callback)
                )
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(previewSurface, analysisSurface), callback, workerHandler)
            }
        } catch (error: CameraAccessException) {
            fail(failureOfAccessError(error))
        } catch (error: IllegalArgumentException) {
            fail(QrCameraFailure.Unexpected(error.message))
        }
    }

    /** ImageReader 回调：节流后取 Y 平面解码，成功且未重复时回主线程。 */
    private fun onFrame(source: ImageReader) {
        val image = try {
            source.acquireLatestImage()
        } catch (error: IllegalStateException) {
            null
        } ?: return
        try {
            if (!running.get()) return
            if (!gate.shouldDecode(SystemClock.elapsedRealtime())) return
            val luminance = image.toLuminanceSource() ?: return
            val text = decode(luminance) ?: return
            if (!gate.accept(text, SystemClock.elapsedRealtime())) return
            mainHandler.post { if (running.get()) onDecoded(text) }
        } finally {
            image.close()
        }
    }

    private fun decode(source: PlanarYUVLuminanceSource): String? {
        val reader = decoder ?: return null
        return try {
            reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text?.takeIf { it.isNotBlank() }
        } catch (error: NotFoundException) {
            null
        } catch (error: ChecksumException) {
            null
        } catch (error: FormatException) {
            null
        } catch (error: ArrayIndexOutOfBoundsException) {
            null
        } finally {
            reader.reset()
        }
    }

    /**
     * 把 YUV_420_888 的 Y 平面拷成 zxing 的 [PlanarYUVLuminanceSource]。
     *
     * 平面缓冲区按 rowStride 逐行排布；pixelStride 通常为 1（Y 平面），
     * 非 1 时逐像素取样。必须在 [Image.close] 之前调用。
     */
    private fun Image.toLuminanceSource(): PlanarYUVLuminanceSource? {
        val plane = planes.firstOrNull() ?: return null
        val width = this.width
        val height = this.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        val raw = ByteArray(buffer.remaining())
        buffer.get(raw)
        if (pixelStride == 1 && rowStride == width) {
            return PlanarYUVLuminanceSource(raw, width, height, 0, 0, width, height, false)
        }
        val needed = (height - 1) * rowStride + (width - 1) * pixelStride + 1
        if (raw.size < needed) return null
        val luma = ByteArray(width * height)
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (pixelStride == 1) {
                System.arraycopy(raw, rowStart, luma, row * width, width)
            } else {
                for (column in 0 until width) luma[row * width + column] = raw[rowStart + column * pixelStride]
            }
        }
        return PlanarYUVLuminanceSource(luma, width, height, 0, 0, width, height, false)
    }

    private fun newDecoder(): MultiFormatReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
            )
        )
    }

    /**
     * 选一组宽高比一致的（预览尺寸, 分析尺寸）：
     * 分析尺寸取最接近 1280x720 的 YUV_420_888 输出，预览尺寸取同宽高比里最接近的一个，
     * 这样取景框和识别区域基本重合。
     */
    private fun pickSizes(map: StreamConfigurationMap): Pair<Size, Size>? {
        val analysisSizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        if (analysisSizes.isEmpty()) return null
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        val sorted = analysisSizes.sortedBy { abs(it.width.toLong() * it.height - TARGET_ANALYSIS_AREA) }
        val candidates = sorted.filter { it.width in MIN_ANALYSIS_WIDTH..MAX_ANALYSIS_WIDTH }.ifEmpty { sorted }
        for (analysis in candidates) {
            val ratio = analysis.width.toFloat() / analysis.height.toFloat()
            val sameRatio = previewSizes.filter { size ->
                abs(size.width.toFloat() / size.height.toFloat() - ratio) < RATIO_TOLERANCE
            }
            val preview = sameRatio.minByOrNull {
                abs(it.width.toLong() * it.height - analysis.width.toLong() * analysis.height)
            }
            if (preview != null) return preview to analysis
        }
        val analysis = candidates.first()
        val ratio = analysis.width.toFloat() / analysis.height.toFloat()
        val preview = previewSizes.minByOrNull { size ->
            abs(size.width.toFloat() / size.height.toFloat() - ratio)
        } ?: analysis
        return preview to analysis
    }

    private fun characteristicsOf(id: String): CameraCharacteristics? = try {
        cameraManager.getCameraCharacteristics(id)
    } catch (error: CameraAccessException) {
        null
    }

    private fun failureOfDeviceError(error: Int): QrCameraFailure = when (error) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> QrCameraFailure.InUse
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> QrCameraFailure.Disabled
        else -> QrCameraFailure.Unexpected(null)
    }

    private fun failureOfAccessError(error: CameraAccessException): QrCameraFailure = when (error.reason) {
        CameraAccessException.CAMERA_IN_USE,
        CameraAccessException.MAX_CAMERAS_IN_USE,
        CameraAccessException.CAMERA_DISCONNECTED -> QrCameraFailure.InUse
        CameraAccessException.CAMERA_DISABLED -> QrCameraFailure.Disabled
        else -> QrCameraFailure.Unexpected(error.message)
    }

    private companion object {
        const val THREAD_NAME = "LiteTalkQrScanner"
        const val TARGET_ANALYSIS_AREA = 1280L * 720L
        const val MIN_ANALYSIS_WIDTH = 640
        const val MAX_ANALYSIS_WIDTH = 1920
        const val RATIO_TOLERANCE = 0.02f
    }
}

/**
 * 把相机缓冲区（传感器方向）摆正并居中裁剪填满 [view]。
 *
 * 后置摄像头需要补的顺时针旋转 = (传感器朝向 - 显示旋转 + 360) % 360；
 * 先按补完旋转后的宽高算出「填满视图」的缩放，再绕视图中心旋转。
 */
internal fun applyPreviewTransform(
    view: TextureView,
    buffer: Size,
    sensorOrientation: Int,
    displayRotation: Int,
) {
    val viewWidth = view.width.toFloat()
    val viewHeight = view.height.toFloat()
    if (viewWidth <= 0f || viewHeight <= 0f) return
    val displayDegrees = when (displayRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }
    val rotate = ((sensorOrientation - displayDegrees) % 360 + 360) % 360
    val bufferWidth = buffer.width.toFloat()
    val bufferHeight = buffer.height.toFloat()
    val uprightWidth = if (rotate % 180 == 0) bufferWidth else bufferHeight
    val uprightHeight = if (rotate % 180 == 0) bufferHeight else bufferWidth
    val scale = max(viewWidth / uprightWidth, viewHeight / uprightHeight)
    val centerX = viewWidth / 2f
    val centerY = viewHeight / 2f
    val matrix = Matrix()
    matrix.setRectToRect(
        RectF(0f, 0f, bufferWidth, bufferHeight),
        RectF(0f, 0f, bufferWidth * scale, bufferHeight * scale),
        Matrix.ScaleToFit.FILL,
    )
    matrix.postTranslate(centerX - bufferWidth * scale / 2f, centerY - bufferHeight * scale / 2f)
    matrix.postRotate(rotate.toFloat(), centerX, centerY)
    view.setTransform(matrix)
}
