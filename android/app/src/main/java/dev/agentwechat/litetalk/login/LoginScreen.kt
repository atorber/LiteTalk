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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow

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
    OutlinedCard(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("添加微信账号", style = MaterialTheme.typography.titleLarge)
            when (state) {
                LoginState.Idle -> Text("获取二维码后，使用另一台已登录设备的微信扫一扫。")
                LoginState.Preparing -> Progress("正在准备连接并获取二维码…")
                is LoginState.Waiting -> {
                    Image(
                        state.qr.asImageBitmap(), "微信授权二维码",
                        Modifier.size(240.dp).background(Color.White).padding(12.dp),
                        filterQuality = FilterQuality.None,
                    )
                    Text("等待扫码 · 约 ${state.seconds} 秒")
                }
                is LoginState.Scanned -> Progress("已扫码，请在微信中确认 · 约 ${state.seconds} 秒")
                LoginState.Discovering -> Progress("正在核对微信返回的账号…")
                is LoginState.Discovered -> {
                    Text("发现账号", style = MaterialTheme.typography.labelLarge)
                    Text(state.account, style = MaterialTheme.typography.titleMedium)
                    Text("请核对账号。点击确认后，将在本机安全存储中保存授权，并保存恢复所需的账号与路由信息。")
                    Button(onClick = controller::accept, enabled = active) { Text("确认保存此账号") }
                }
                is LoginState.Accepting -> Progress("正在保存已确认账号…")
                is LoginState.Accepted -> {
                    Text("已确认账号：${state.account}")
                    Text("授权已保存，正在进入会话…")
                }
                is LoginState.Cancelled -> Text(if (state.background) "已因切到后台取消，请重新获取二维码。" else "此次登录已取消。")
                LoginState.Expired -> Text("二维码或连接已超时，请重新获取二维码。")
                is LoginState.Failed -> Text(state.message, color = MaterialTheme.colorScheme.error)
            }
            val busy = state is LoginState.Preparing || state is LoginState.Waiting ||
                state is LoginState.Scanned || state is LoginState.Discovering || state is LoginState.Accepting
            if (busy || state is LoginState.Discovered) {
                OutlinedButton(onClick = { controller.cancel() }) { Text("取消此次登录") }
            } else {
                Button(onClick = controller::start, enabled = active) {
                    Text(if (state == LoginState.Idle) "获取登录二维码" else "重新获取二维码")
                }
            }
        }
    }
}

@Composable
private fun Progress(message: String) {
    CircularProgressIndicator(Modifier.size(28.dp))
    Text(message)
}
