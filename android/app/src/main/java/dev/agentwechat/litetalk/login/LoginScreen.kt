package dev.agentwechat.litetalk.login

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySpinnerTone
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite
import dev.agentwechat.litetalk.i18n.tr

@Composable
internal fun LoginScreen(
    modifier: Modifier = Modifier,
    onAccepted: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val controller = remember { LoginController(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var active by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        snapshotFlow { controller.state }.collect { current ->
            if (current is LoginState.Accepted) onAccepted(current.account)
        }
    }
    DisposableEffect(controller, lifecycle) {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        fun updateForeground() {
            active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !keyguard.isKeyguardLocked
            controller.setForeground(active)
        }
        val observer = LifecycleEventObserver { _, _ ->
            updateForeground()
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    active = false
                    controller.setForeground(false)
                } else updateForeground()
            }
        }
        ContextCompat.registerReceiver(
            context, receiver,
            IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycle.addObserver(observer)
        updateForeground()
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
            controller.dispose()
        }
    }
    val state = controller.state
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyGroupedCard(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(tr("添加微信账号"), style = type.headline, color = colors.primaryText)
            when (state) {
                LoginState.Idle -> Text(
                    tr("获取二维码后，使用另一台已登录设备的微信扫一扫。"),
                    style = type.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LoginState.Preparing -> Progress(tr("正在准备连接并获取二维码…"))
                is LoginState.Waiting -> {
                    Image(
                        state.qr.asImageBitmap(), tr("微信授权二维码"),
                        Modifier
                            .size(240.dp)
                            .clip(RoundedCornerShape(PyDim.smallCorner))
                            .background(colors.tokenWhite)
                            .padding(12.dp),
                        filterQuality = FilterQuality.None,
                    )
                    Text(tr("等待扫码 · 约 {0} 秒", state.seconds), style = type.footnote, color = colors.secondaryText)
                }
                is LoginState.Scanned -> Progress(tr("已扫码，请在微信中确认 · 约 {0} 秒", state.seconds))
                LoginState.Discovering -> Progress(tr("正在核对微信返回的账号…"))
                is LoginState.Discovered -> {
                    Text(tr("发现账号"), style = type.footnote, color = colors.secondaryText)
                    Text(state.account, style = type.headline, color = colors.primaryText)
                    Text(
                        tr("请核对账号。点击确认后，将在本机安全存储中保存授权，并保存恢复所需的账号与路由信息。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        textAlign = TextAlign.Center,
                    )
                    PyPrimaryButton(
                        text = tr("确认保存此账号"),
                        onClick = controller::accept,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = active,
                    )
                }
                is LoginState.Accepting -> Progress(tr("正在保存已确认账号…"))
                is LoginState.Accepted -> {
                    Text(tr("已确认账号：{0}", state.account), style = type.headline, color = colors.primaryText)
                    Text(tr("授权已保存，正在进入会话…"), style = type.footnote, color = colors.secondaryText)
                }
                is LoginState.Cancelled -> Text(
                    if (state.background) tr("已因切到后台取消，请重新获取二维码。") else tr("此次登录已取消。"),
                    style = type.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                LoginState.Expired -> Text(
                    tr("二维码或连接已超时，请重新获取二维码。"),
                    style = type.subheadline,
                    color = colors.secondaryText,
                    textAlign = TextAlign.Center,
                )
                is LoginState.Failed -> Text(
                    state.message,
                    style = type.subheadline,
                    color = colors.destructive,
                    textAlign = TextAlign.Center,
                )
            }
            val busy = state is LoginState.Preparing || state is LoginState.Waiting ||
                state is LoginState.Scanned || state is LoginState.Discovering || state is LoginState.Accepting
            if (busy || state is LoginState.Discovered) {
                PySecondaryButton(
                    text = tr("取消此次登录"),
                    onClick = { controller.cancel() },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                PyPrimaryButton(
                    text = if (state == LoginState.Idle) tr("获取登录二维码") else tr("重新获取二维码"),
                    onClick = controller::start,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = active,
                )
            }
        }
    }
}

@Composable
private fun Progress(message: String) {
    PySpinner(size = PySpinnerSize.Md, tone = PySpinnerTone.Accent, label = message)
    Text(message, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText, textAlign = TextAlign.Center)
}
