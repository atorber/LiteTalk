package dev.agentwechat.litetalk.calls.video

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.native.XmNative
import java.util.concurrent.atomic.AtomicBoolean

/** Compose 观察的视频通话运行时状态（全部在主线程写入）。 */
internal data class CallVideoUiState(
    val camera: CallCameraStatus = CallCameraStatus.UNAVAILABLE,
    val remote: CallVideoRenderer.State = CallVideoRenderer.State(),
    val remotePaused: Boolean = false,
    /** Activity 是否在前台（含画中画）。后台时停止采集与解码。 */
    val foreground: Boolean = false,
    val frontCamera: Boolean = true,
    val captured: Int = 0,
    val encoded: Int = 0,
    val queued: Int = 0,
    val micEnabled: Boolean = true,
    val closed: Boolean = false,
)

/**
 * 一路视频通话的 Android 运行时：持有下行解码 [CallVideoRenderer] 与本机上行 [CallCameraEncoder]，
 * 把 Rust 端口（xm_call_video_*，经 XmNative）的相机状态机接到本机 Camera2/MediaCodec。
 *
 * 线程模型：所有公开方法都在主线程调用；renderer/encoder 的回调均 post 回主线程再写 [state]。
 * 生命周期：宿主在 ON_START 调 [onHostForeground]、ON_STOP（非画中画）调 [onHostBackground]，
 * 通话结束时调 [close]（幂等，释放 Surface/解码器/编码器并归还 Rust 端口）。
 */
internal class CallVideoSession(
    context: Context,
    val port: Long,
    val conference: Boolean = false,
    private val callTitle: String = "",
    private val onNotice: (String?) -> Unit = {},
) {
    private val appContext: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private var started = false
    private var hostForeground = false
    private var remoteSurface: Surface? = null
    private var previewSurface: Surface? = null

    var state by mutableStateOf(CallVideoUiState())
        private set

    private val renderer = CallVideoRenderer(port) { next ->
        main.post { if (!closed.get()) state = state.copy(remote = next) }
    }

    private val encoder = CallCameraEncoder(
        context = appContext,
        port = port,
        onStatus = { status ->
            main.post {
                if (!closed.get() && state.camera != status) {
                    state = state.copy(camera = status)
                }
            }
        },
        onStats = { stats ->
            main.post {
                if (!closed.get() && (state.captured != stats.captured || state.encoded != stats.encoded ||
                        state.queued != stats.queued)) {
                    state = state.copy(captured = stats.captured, encoded = stats.encoded, queued = stats.queued)
                }
            }
        },
        onError = { message ->
            if (message != null) main.post { if (!closed.get()) onNotice(message) }
        },
        onFacing = { front ->
            main.post {
                if (!closed.get() && state.frontCamera != front) {
                    val changedBySwitch = state.camera == CallCameraStatus.ON && state.frontCamera != front
                    state = state.copy(frontCamera = front)
                    if (changedBySwitch) {
                        onNotice(if (front) tr("已切换为前置镜头") else tr("已切换为后置镜头"))
                    }
                }
            }
        },
    )

    /** 本机镜头是否可用（Rust 上报的编码格式；0 表示不可用）。 */
    val cameraCodec: Int get() = XmNative.callVideoCameraCodec(port)

    /** 当前是否允许查看对方视频（收到帧并显示）。 */
    val isWatching: Boolean get() = state.foreground && !state.remotePaused

    /** 进入通话页：开始收帧解码，并让编码器轮询相机状态机。 */
    fun start() {
        if (closed.get() || started) return
        started = true
        hostForeground = true
        state = state.copy(
            foreground = true,
            camera = CallCameraStatus.of(safeCameraStatus()),
            frontCamera = encoder.isFrontCamera,
        )
        runCatching { XmNative.callVideoSetWatching(port, !state.remotePaused) }
        renderer.start()
        renderer.setSurface(if (state.remotePaused) null else remoteSurface)
        encoder.start()
        encoder.setPreviewSurface(previewSurface)
        CallVideoForegroundService.start(appContext, callTitle)
    }

    /** ON_START / 从画中画回到全屏时调用。 */
    fun onHostForeground() {
        if (closed.get() || !started || hostForeground) return
        hostForeground = true
        state = state.copy(foreground = true)
        runCatching { XmNative.callVideoSetWatching(port, !state.remotePaused) }
        renderer.start()
        renderer.setSurface(if (state.remotePaused) null else remoteSurface)
        encoder.start()
        encoder.setPreviewSurface(previewSurface)
    }

    /** ON_STOP（非画中画）时调用：释放相机/解码器，只保留语音。 */
    fun onHostBackground() {
        if (closed.get() || !started || !hostForeground) return
        hostForeground = false
        state = state.copy(foreground = false, remote = state.remote.copy(hasVideo = false))
        encoder.stop()
        renderer.setSurface(null)
        renderer.stop()
        runCatching { XmNative.callVideoSetWatching(port, false) }
    }

    /** TextureView 的 Surface；SurfaceTexture 销毁时传 null。 */
    fun setRemoteSurface(surface: Surface?) {
        if (closed.get() || remoteSurface === surface) return
        remoteSurface = surface
        if (started && hostForeground && !state.remotePaused) renderer.setSurface(surface)
    }

    /** 本机预览的 Surface；编码不依赖它。 */
    fun setLocalPreviewSurface(surface: Surface?) {
        if (closed.get() || previewSurface === surface) return
        previewSurface = surface
        if (started) encoder.setPreviewSurface(surface)
    }

    /** 点「开启/关闭本机镜头」。关闭用请求取消；开启前检查权限与编码能力。 */
    fun toggleCamera() {
        if (closed.get() || !started || !hostForeground) return
        if (!state.camera.canToggle) return
        if (state.camera.wantsOn) {
            runCatching { XmNative.callVideoCameraRequest(port, false, state.micEnabled, false) }
            state = state.copy(camera = CallCameraStatus.of(safeCameraStatus()))
            return
        }
        if (!hasCameraPermission()) {
            onNotice(tr("请先在授权连接页或系统设置允许使用镜头。"))
            return
        }
        if (cameraCodec == 0) {
            onNotice(tr("当前设备不支持视频通话。"))
            return
        }
        val accepted = runCatching {
            XmNative.callVideoCameraRequest(port, true, state.micEnabled, false)
        }.getOrDefault(false)
        if (!accepted) {
            state = state.copy(camera = CallCameraStatus.FAILED)
            onNotice(tr("无法开启本机镜头。"))
            return
        }
        state = state.copy(camera = CallCameraStatus.of(safeCameraStatus()))
    }

    /** 仅在镜头已开启（ON）时可切换前后镜头；结果由 encoder.onFacing 反馈。 */
    fun switchCamera() {
        if (closed.get() || !started || !hostForeground) return
        if (state.camera != CallCameraStatus.ON) return
        encoder.switchCamera()
    }

    /** 跟随通话静音按钮：仅改上行麦克风（Rust only_if_wanted），不改变摄像头开关意图。 */
    fun updateMicrophone(enabled: Boolean) {
        if (closed.get() || state.micEnabled == enabled) return
        state = state.copy(micEnabled = enabled)
        if (started) runCatching { XmNative.callVideoCameraRequest(port, false, enabled, true) }
    }

    /** 暂停/恢复接收对方视频：对应 iOS 的 setWatching + 释放解码画面。 */
    fun setRemotePaused(paused: Boolean) {
        if (closed.get() || state.remotePaused == paused) return
        state = state.copy(remotePaused = paused)
        if (!started || !hostForeground) return
        if (paused) {
            runCatching { XmNative.callVideoSetWatching(port, false) }
            renderer.setSurface(null)
            state = state.copy(remote = state.remote.copy(hasVideo = false))
        } else {
            runCatching { XmNative.callVideoSetWatching(port, true) }
            renderer.setSurface(remoteSurface)
            runCatching { XmNative.callVideoRequestKeyframe(port) }
        }
    }

    /** 立刻向对端要一帧关键帧。 */
    fun requestKeyframe() {
        if (!closed.get()) runCatching { XmNative.callVideoRequestKeyframe(port) }
    }

    /** Rust 端重置视频队列并对端请求关键帧（网络切换/解码器重建后用）。 */
    fun resync() {
        if (closed.get()) return
        runCatching {
            XmNative.callVideoResync(port)
            XmNative.callVideoRequestKeyframe(port)
        }
    }

    /** 本机预览应顺时针旋转的角度（前置镜像用 传感器 + 屏幕旋转；后置用 传感器 − 屏幕旋转）。 */
    fun previewRotationDegrees(displayRotationDegrees: Int): Int =
        CallVideoTransform.previewRotationDegrees(
            encoder.previewOrientation,
            displayRotationDegrees,
            state.frontCamera,
        )

    /** 诊断文本（与 iOS 字段兼容），可用于「通话诊断」复制。 */
    fun diagnostic(build: String): String {
        val codec = cameraCodec
        val uplink = if (codec != 0 && state.camera != CallCameraStatus.UNAVAILABLE) {
            CallVideoDiagnostic.Uplink(
                codec = codec,
                captured = state.captured,
                encoded = state.encoded,
                queued = state.queued,
                packets = runCatching { XmNative.callVideoCameraSentPackets(port) }.getOrDefault(0L),
            )
        } else {
            null
        }
        return CallVideoDiagnostic(
            camera = state.camera,
            uplink = uplink,
            downlinkSubmitted = state.remote.submitted,
            downlinkRejected = state.remote.rejected,
            downlinkPresent = state.remote.hasVideo,
            selectedGroupStream = conference,
        ).report(build)
    }

    /** 结束通话 / 离开页面时的幂等释放。调用后不能再复用这个 session。 */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        hostForeground = false
        runCatching { XmNative.callVideoSetWatching(port, false) }
        runCatching { encoder.stop() }
        runCatching { renderer.setSurface(null) }
        runCatching { renderer.stop() }
        encoder.setPreviewSurface(null)
        remoteSurface = null
        previewSurface = null
        main.post { state = state.copy(closed = true, foreground = false, camera = CallCameraStatus.OFF) }
        runCatching { XmNative.callVideoFree(port) }
        CallVideoForegroundService.stop(appContext)
    }

    private fun hasCameraPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun safeCameraStatus(): Int = runCatching { XmNative.callVideoCameraStatus(port) }.getOrDefault(0)
}
