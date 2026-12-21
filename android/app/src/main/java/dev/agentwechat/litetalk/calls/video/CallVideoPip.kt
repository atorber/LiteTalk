package dev.agentwechat.litetalk.calls.video

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay

/**
 * Android 系统画中画（与 iOS `AVPictureInPictureVideoCallViewController` 等价）。
 *
 * - 必须先在 AndroidManifest 给 MainActivity 声明 supportsPictureInPicture=true；
 * - [enter] 只应在对方画面已出现（hasVideo）后由「系统画中画」按钮调用；
 * - API 31+ 用 [setAutoEnter] 支持按 Home 自动进入；API 26–30 的 Home 自动进入需要在
 *   MainActivity.onUserLeaveHint 里调 [enter]（见交付说明）。
 */
internal object CallVideoPip {
    /** 竖屏 9:16 的 PiP 窗口比例；横屏也保持这个比例，画面由 center-crop 填满。 */
    val aspectRatio: Rational = Rational(9, 16)

    fun isSupported(activity: Activity): Boolean =
        activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    fun params(autoEnter: Boolean = false): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(aspectRatio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter).setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    /** 手动进入画中画。返回是否真的发出请求（系统可能因当前状态拒绝）。 */
    fun enter(activity: Activity): Boolean {
        if (!isSupported(activity)) return false
        return try {
            activity.enterPictureInPictureMode(params(autoEnter = false))
        } catch (_: Exception) {
            false
        }
    }

    /** 最近一次「有远端视频、可以自动进入 PiP」状态；API 26–30 在 onUserLeaveHint 里读取。 */
    @Volatile
    var wantsAutoEnter: Boolean = false
        private set

    /** API 31+：让对方画面出现后按 Home 自动进入 PiP；离开全屏时关掉。 */
    fun setAutoEnter(activity: Activity?, enabled: Boolean) {
        wantsAutoEnter = enabled && activity != null
        val target = activity ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (!isSupported(target)) return
        try {
            target.setPictureInPictureParams(params(autoEnter = enabled))
        } catch (_: Exception) {
        }
    }

    /** 退出画中画恢复全屏（用户从 PiP 窗口点展开时系统自己会做，这里仅给 UI 用）。 */
    fun exit(activity: Activity?) {
        if (activity == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                activity.setPictureInPictureParams(params(autoEnter = false))
            } catch (_: Exception) {
            }
        }
    }
}

/** 从 Compose 的 Context 一路往上找宿主 Activity。 */
internal fun Context.findCallActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

/**
 * 轮询 Activity.isInPictureInPictureMode。MainActivity 不能改，所以不依赖
 * onPictureInPictureModeChanged 回调；250ms 一次足够驱动画面切换。
 */
@Composable
internal fun rememberInPictureInPictureMode(): Boolean {
    val context = LocalContext.current
    val activity = remember(context) { context.findCallActivity() }
    var inPip by remember(activity) { mutableStateOf(activity?.isInPictureInPictureMode == true) }
    LaunchedEffect(activity) {
        while (activity != null) {
            inPip = activity.isInPictureInPictureMode
            delay(250)
        }
    }
    return inPip
}

/**
 * 把宿主的 ON_START / ON_STOP 接到 [CallVideoSession] 的前后台切换。
 * 进入系统画中画时不触发 onStop，所以视频采集与解码会继续。
 */
@Composable
internal fun CallVideoLifecycleEffect(session: CallVideoSession) {
    val context = LocalContext.current
    val activity = remember(context) { context.findCallActivity() }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, session) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> session.onHostForeground()
                Lifecycle.Event.ON_STOP -> {
                    if (activity?.isInPictureInPictureMode != true) session.onHostBackground()
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}
