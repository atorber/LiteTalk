package dev.agentwechat.litetalk.scanner

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 扫码页（入口）。
 *
 * - 首次进入自动申请相机权限；拒绝后显示说明与「授权相机」按钮；
 * - 预览用 [TextureView]，取帧解码走 [QrCameraController]（camera2 + ImageReader + zxing）；
 * - 识别到二维码后按 [QrScanResult.classify] 分类，**只回调一次** [onResult] 并关闭相机，
 *   页面底部给出分类标题与原文，可点「继续扫描」重新打开相机；
 * - 页面离开（onDispose）或 ON_PAUSE 时关闭相机，ON_RESUME 时重新打开。
 *
 * [onResult] 之后怎么处理（打开网页、发起聊天记录迁移、确认电脑登录等）由宿主决定，本页不做后续动作。
 *
 * @param modifier 根布局修饰符（整页 Column）。
 * @param onBack 返回键与顶部返回按钮回调。
 * @param onResult 识别到二维码后的唯一回调（在主线程），参数是已分类的结果。
 */
@Composable
internal fun QrScannerScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
    onResult: (QrScanResult) -> Unit,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestOnResult by rememberUpdatedState(onResult)
    val latestOnBack by rememberUpdatedState(onBack)

    val granted = remember { mutableStateOf(hasCameraPermission(context)) }
    val failure = remember { mutableStateOf<QrCameraFailure?>(null) }
    val detected = remember { mutableStateOf<QrScanResult?>(null) }
    val surface = remember { mutableStateOf<Surface?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted.value = allowed
        if (allowed) failure.value = null
    }
    LaunchedEffect(Unit) {
        if (!granted.value) launcher.launch(Manifest.permission.CAMERA)
    }

    val controller = remember(attempt) {
        QrCameraController(
            context = context,
            onDecoded = { text ->
                val result = QrScanResult.classify(text)
                detected.value = result
                latestOnResult(result)
            },
            onFailure = { failure.value = it },
        )
    }

    val latestStart by rememberUpdatedState<(Surface) -> Unit> { target ->
        val active = granted.value && failure.value == null && detected.value == null &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        if (active) controller.start(target)
    }
    val latestTransform by rememberUpdatedState<(TextureView, SurfaceTexture) -> Unit> { view, texture ->
        val buffer = controller.previewSize
        if (buffer != null) {
            texture.setDefaultBufferSize(buffer.width, buffer.height)
            applyPreviewTransform(
                view = view,
                buffer = buffer,
                sensorOrientation = controller.sensorOrientation,
                displayRotation = view.display?.rotation ?: Surface.ROTATION_0,
            )
        }
    }

    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> controller.stop()
                Lifecycle.Event.ON_RESUME -> surface.value?.let { latestStart(it) }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        surface.value?.let { latestStart(it) }
        onDispose {
            lifecycle.removeObserver(observer)
            controller.stop()
        }
    }
    LaunchedEffect(detected.value, controller) {
        if (detected.value != null) controller.stop()
    }

    BackHandler { latestOnBack() }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("扫一扫"), onBack = onBack)
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when {
                !granted.value -> QrScannerPermissionPrompt(
                    onRequest = { launcher.launch(Manifest.permission.CAMERA) },
                    modifier = Modifier.fillMaxSize(),
                )
                failure.value != null -> QrScannerFailurePrompt(
                    message = failure.value?.message.orEmpty(),
                    onRetry = {
                        failure.value = null
                        attempt += 1
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                else -> QrScannerPreview(
                    hintVisible = detected.value == null,
                    start = latestStart,
                    transform = latestTransform,
                    onSurfaceReady = { ready -> surface.value = ready },
                    onSurfaceReleased = {
                        controller.stop()
                        surface.value?.release()
                        surface.value = null
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            detected.value?.let { result ->
                QrScanResultStrip(
                    result = result,
                    onRescan = {
                        detected.value = null
                        failure.value = null
                        surface.value?.let { latestStart(it) }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(PyDim.pagePadding),
                )
            }
        }
    }
}

/** 预览：TextureView + 取景框 + 提示语。 */
@Composable
private fun QrScannerPreview(
    hintVisible: Boolean,
    start: (Surface) -> Unit,
    transform: (TextureView, SurfaceTexture) -> Unit,
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceReleased: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val type = PyTheme.type
    val latestStart by rememberUpdatedState(start)
    val latestTransform by rememberUpdatedState(transform)
    val latestReady by rememberUpdatedState(onSurfaceReady)
    val latestReleased by rememberUpdatedState(onSurfaceReleased)
    Box(modifier.background(Color.Black)) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).also { view ->
                    view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                            latestTransform(view, texture)
                            val ready = Surface(texture)
                            latestReady(ready)
                            latestStart(ready)
                        }

                        override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
                            latestTransform(view, texture)
                        }

                        override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                            latestReleased()
                            return true
                        }

                        override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                    }
                }
            },
        )
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .fillMaxWidth(0.62f)
                .aspectRatio(1f)
                .border(2.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(18.dp))
        )
        if (hintVisible) {
            Text(
                text = tr("将二维码放入框内，即可自动识别"),
                style = type.footnote,
                color = Color.White.copy(alpha = 0.8f),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp),
            )
        }
    }
}

/** 权限提示：说明用途并提供重新申请按钮。 */
@Composable
private fun QrScannerPermissionPrompt(onRequest: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PyEmptyState(icon = PyIcons.warning, title = tr("需要相机权限才能扫码"))
        Spacer(Modifier.height(16.dp))
        PyPrimaryButton(text = tr("授权相机"), onClick = onRequest)
    }
}

/** 相机失败提示：可读原因 + 重试。 */
@Composable
private fun QrScannerFailurePrompt(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PyEmptyState(
            icon = PyIcons.warning,
            title = message,
            description = tr("请检查相机权限，或关闭其他占用相机的应用后重试。"),
        )
        Spacer(Modifier.height(16.dp))
        PySecondaryButton(text = tr("重试"), onClick = onRetry)
    }
}

/** 识别结果条：分类标题 + 原文 + 继续扫描。 */
@Composable
private fun QrScanResultStrip(result: QrScanResult, onRescan: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyGroupedCard(modifier = modifier) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text = result.label, style = type.headline, color = colors.primaryText)
            Spacer(Modifier.height(6.dp))
            Text(
                text = result.raw,
                style = type.footnote,
                color = colors.secondaryText,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(12.dp))
            PySecondaryButton(text = tr("继续扫描"), onClick = onRescan, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** 是否已授予相机权限。 */
private fun hasCameraPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
