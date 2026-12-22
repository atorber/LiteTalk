package dev.agentwechat.litetalk.discover

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 真实相机「扫一扫」页面：
 * - 基于 Android Camera2 + TextureView + ImageReader(YUV_420_888) 实时帧流
 * - 使用已集成的 ZXing MultiFormatReader 实时识别二维码与一维条码
 * - 支持相册选图识别、手电筒补光与手动粘贴链接兜底
 * - 识别结果自动分流：HTTP/HTTPS 网页、微信扫码协议（`mobile_feature: scan_qrcode`）、或文本复制
 */
@Composable
internal fun QrScannerScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onOpenWebUrl: (url: String, title: String?) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboardManager.current
    val colors = PyTheme.colors
    val type = PyTheme.type

    BackHandler(onBack = onBack)

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var torchOn by remember { mutableStateOf(false) }
    var scannedText by remember { mutableStateOf<String?>(null) }
    var manualDialogOpen by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var processingScan by remember { mutableStateOf(false) }
    val cameraController = remember { Camera2QrController(context.applicationContext) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasPermission = granted
        if (!granted) statusNotice = "未授予相机权限，仍可通过「相册识码」或「手动输入」完成扫码。"
    }

    val albumPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            statusNotice = "正在识别相册图片中的二维码…"
            val decoded = withContext(Dispatchers.Default) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream) ?: return@use null
                        try {
                            decodeQrFromBitmap(bmp)
                        } finally {
                            bmp.recycle()
                        }
                    }
                }.getOrNull()
            }
            if (!decoded.isNullOrBlank()) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                statusNotice = null
                scannedText = decoded
            } else {
                statusNotice = "未在该图片中识别到有效二维码或条码。"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    LaunchedEffect(torchOn) {
        cameraController.setTorch(torchOn)
    }

    DisposableEffect(Unit) {
        onDispose { cameraController.stop() }
    }

    fun handleDetected(raw: String) {
        if (scannedText != null) return
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        scannedText = raw
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (hasPermission) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).also { tv ->
                        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                                cameraController.start(surface, width, height) { code ->
                                    scope.launch(Dispatchers.Main) { handleDetected(code) }
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                cameraController.stop()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                },
            )
        } else {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = PyIcons.qrScanner,
                    contentDescription = null,
                    tint = colors.tokenWhite.copy(alpha = 0.72f),
                    modifier = Modifier.size(56.dp),
                )
                Text(
                    text = "需要相机权限以实时扫一扫",
                    style = type.headline,
                    color = colors.tokenWhite,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "你也可以直接点击下方「相册」识别截图中的二维码。",
                    style = type.footnote,
                    color = colors.tokenWhite.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center,
                )
                PyPrimaryButton(
                    text = "授予相机权限",
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                )
            }
        }

        // 顶部透明控制栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.close,
                    contentDescription = "关闭扫一扫",
                    tint = colors.tokenWhite,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = "扫一扫",
                style = type.headline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.tokenWhite,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable { manualDialogOpen = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text("手动输入", style = type.caption, color = colors.tokenWhite)
            }
        }

        // 中央取景框
        if (hasPermission) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .border(2.dp, colors.accent, RoundedCornerShape(18.dp)),
                )
                Text(
                    text = statusNotice ?: "将二维码 / 条形码放入框内，即可自动扫描",
                    style = type.footnote,
                    color = colors.tokenWhite.copy(alpha = 0.9f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.5f))
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
        }

        // 底部功能按钮：手电筒 + 相册识码
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 40.dp, vertical = 36.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ScannerBottomAction(
                icon = PyIcons.visibilityOff,
                label = if (torchOn) "关闭照明" else "轻触照亮",
                active = torchOn,
                onClick = { torchOn = !torchOn },
            )
            ScannerBottomAction(
                icon = PyIcons.image,
                label = "相册",
                active = false,
                onClick = { albumPicker.launch("image/*") },
            )
        }
    }

    if (manualDialogOpen) {
        PyDialog(
            title = "手动输入二维码内容",
            onDismiss = { manualDialogOpen = false },
            size = PyDialogSize.Md,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it },
                    label = { Text("二维码文本或链接") },
                    placeholder = { Text("https://... 或 weixin://...") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PySecondaryButton(
                        text = "取消",
                        onClick = { manualDialogOpen = false },
                        modifier = Modifier.weight(1f),
                    )
                    PyPrimaryButton(
                        text = "识别处理",
                        enabled = manualInput.isNotBlank(),
                        onClick = {
                            val value = manualInput.trim()
                            manualDialogOpen = false
                            manualInput = ""
                            scannedText = value
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    val detected = scannedText
    if (detected != null) {
        val isHttpUrl = detected.startsWith("http://", ignoreCase = true) ||
            detected.startsWith("https://", ignoreCase = true)
        PyDialog(
            title = "扫码结果",
            onDismiss = { scannedText = null },
            size = PyDialogSize.Md,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(PyDim.smallCorner))
                        .background(colors.groupedBackground)
                        .padding(12.dp),
                ) {
                    Text(
                        text = detected,
                        style = type.body,
                        color = colors.primaryText,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isHttpUrl) {
                    PyPrimaryButton(
                        text = "在内置浏览器中打开",
                        onClick = {
                            scannedText = null
                            onOpenWebUrl(detected, "扫码网页")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PyPrimaryButton(
                    text = if (processingScan) "正在提交微信扫码协议…" else "通过微信协议解析此二维码",
                    enabled = !processingScan,
                    onClick = {
                        scope.launch {
                            processingScan = true
                            val reply = runCatching {
                                featureCall(
                                    JSONObject()
                                        .put("action", "mobile_feature")
                                        .put("feature", "scan_qrcode")
                                        .put("params", JSONObject().put("url", detected)),
                                )
                            }.getOrNull()
                            processingScan = false
                            val data = reply?.optJSONObject("data") ?: reply?.optJSONObject("result") ?: reply
                            val openUrl = data?.optString("url")
                                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                            if (openUrl != null) {
                                scannedText = null
                                onOpenWebUrl(openUrl, data.optString("title").ifBlank { "扫码结果" })
                            } else {
                                val msg = data?.optString("message")
                                    ?.ifBlank { data.optString("text") }
                                    ?.ifBlank { reply?.optString("error") }
                                statusNotice = msg?.ifBlank { null } ?: "二维码已解析完成。"
                                scannedText = null
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PySecondaryButton(
                        text = "复制内容",
                        onClick = {
                            clipboard.setText(AnnotatedString(detected))
                            statusNotice = "已复制扫码结果"
                            scannedText = null
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PySecondaryButton(
                        text = "继续扫码",
                        onClick = { scannedText = null },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerBottomAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(if (active) colors.accent else Color.Black.copy(alpha = 0.52f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = colors.tokenWhite,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(label, style = PyTheme.type.caption, color = colors.tokenWhite)
    }
}

/** 通用静态位图二维码/条码识别（相册识码与图片 OCR 兜底共用）。 */
internal fun decodeQrFromBitmap(bitmap: Bitmap): String? {
    val maxDim = 1280
    val scaled = if (bitmap.width > maxDim || bitmap.height > maxDim) {
        val ratio = maxDim.toFloat() / maxOf(bitmap.width, bitmap.height).toFloat()
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * ratio).toInt().coerceAtLeast(1),
            (bitmap.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bitmap
    }
    return try {
        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val reader = createQrReader()
        runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text }.getOrNull()
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}

private fun createQrReader(): MultiFormatReader = MultiFormatReader().apply {
    setHints(
        mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(
                BarcodeFormat.QR_CODE,
                BarcodeFormat.EAN_13,
                BarcodeFormat.EAN_8,
                BarcodeFormat.CODE_128,
                BarcodeFormat.DATA_MATRIX,
                BarcodeFormat.AZTEC,
            ),
        ),
    )
}

/** 轻量 Camera2 实时二维码分析控制器（无需外部 CameraX 依赖）。 */
private class Camera2QrController(private val appContext: Context) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private val reader = createQrReader()
    private val lastDecodeAt = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture, width: Int, height: Int, onResult: (String) -> Unit) {
        stop()
        closed.set(false)
        val bgThread = HandlerThread("QrScannerCamera").apply { start() }
        val bgHandler = Handler(bgThread.looper)
        thread = bgThread
        handler = bgHandler

        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
        val cameraId = runCatching {
            manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull() ?: return

        val analysisWidth = 640
        val analysisHeight = 480
        surfaceTexture.setDefaultBufferSize(width.coerceAtLeast(640), height.coerceAtLeast(480))
        val pSurface = Surface(surfaceTexture)
        previewSurface = pSurface

        val imgReader = ImageReader.newInstance(analysisWidth, analysisHeight, ImageFormat.YUV_420_888, 2)
        imgReader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                if (now - lastDecodeAt.get() < 180L || closed.get()) return@setOnImageAvailableListener
                lastDecodeAt.set(now)
                val yPlane = image.planes[0]
                val buf = yPlane.buffer
                val data = ByteArray(buf.remaining())
                buf.get(data)
                val source = PlanarYUVLuminanceSource(
                    data,
                    yPlane.rowStride,
                    image.height,
                    0,
                    0,
                    image.width.coerceAtMost(yPlane.rowStride),
                    image.height,
                    false,
                )
                val decoded = runCatching {
                    reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
                }.getOrNull()
                if (!decoded.isNullOrBlank()) {
                    onResult(decoded)
                }
            } finally {
                image.close()
            }
        }, bgHandler)
        imageReader = imgReader

        runCatching {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    runCatching {
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(pSurface)
                            addTarget(imgReader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        }
                        previewRequestBuilder = builder
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(pSurface, imgReader.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (closed.get()) {
                                        session.close()
                                        return
                                    }
                                    captureSession = session
                                    runCatching { session.setRepeatingRequest(builder.build(), null, bgHandler) }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                            },
                            bgHandler,
                        )
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                }
            }, bgHandler)
        }
    }

    fun setTorch(enabled: Boolean) {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val h = handler ?: return
        runCatching {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (enabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
            )
            session.setRepeatingRequest(builder.build(), null, h)
        }
    }

    fun stop() {
        closed.set(true)
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        previewRequestBuilder = null
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
    }
}
