package dev.agentwechat.litetalk

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.native.XmNative
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

/**
 * M0 shell: proves the Kotlin -> JNI -> shared Rust core path on a device
 * before any chat surface is built on top of it.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Scaffold { insets ->
                    HomeScreen(Modifier.padding(insets))
                }
            }
        }
    }
}

private sealed interface CheckState {
    data object Idle : CheckState
    data object Running : CheckState
    data class Done(val loopback: Int, val pictureBytes: Int, val abi: String) : CheckState
    data class Failed(val message: String) : CheckState
}

@Composable
private fun HomeScreen(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<CheckState>(CheckState.Idle) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("小而美 · Android", style = MaterialTheme.typography.headlineMedium)
        Text(
            "M0 垂直切片：Compose 界面 + JNI + 与 iOS 共享的 Rust 协议核心。",
            style = MaterialTheme.typography.bodyMedium,
        )

        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("原生层", style = MaterialTheme.typography.titleMedium)
                Text("库：libxiaomei.so（libxiaomei_protocol_bridge.a 静态链接）")
                Text("构建目标：${XmNative.runCatching { buildTarget() }.getOrDefault("未加载")}")
                Text("包名：${BuildConfig.APPLICATION_ID}")
            }
        }

        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = state !is CheckState.Running,
            onClick = {
                state = CheckState.Running
                scope.launch {
                    val next = withContext(Dispatchers.IO) {
                        runCatching {
                            CheckState.Done(
                                loopback = XmNative.loopbackCheck(),
                                pictureBytes = XmNative.demoPicture()?.size ?: 0,
                                abi = XmNative.buildTarget(),
                            )
                        }.getOrElse { CheckState.Failed(it.message ?: it.toString()) }
                    }
                    state = next
                }
            },
        ) {
            Text(if (state is CheckState.Running) "自检中…" else "运行原生自检")
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("结果", style = MaterialTheme.typography.titleMedium)
                when (val current = state) {
                    CheckState.Idle -> Text("尚未运行。")
                    CheckState.Running -> Text("正在调用 xm_loopback_check 与 xm_demo_picture…")
                    is CheckState.Failed -> Text("失败：${current.message}")
                    is CheckState.Done -> {
                        Text("xm_loopback_check = ${current.loopback}（1 表示通过）")
                        Text("xm_demo_picture = ${current.pictureBytes} 字节")
                        Text("ABI = ${current.abi}")
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "合规提示：这是第三方微信客户端，使用非官方协议，存在账号风险；不要公开发布。",
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Start,
        )
    }
}