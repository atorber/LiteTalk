package dev.agentwechat.litetalk.migration

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * LAN Chat Migration receiver (aligned with iOS `chat_migration.rs` receiver workflow).
 * Calls Rust `mobile_feature`: `migration_inspect_qr`, `migration_resolve_qr`,
 * `migration_start`, `migration_poll`, `migration_cancel`, `migration_accept_mobile`.
 */
@Composable
internal fun ChatMigrationScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var qrUri by remember { mutableStateOf("") }
    var ticketId by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf("未开始") }
    var detail by remember { mutableStateOf("在旧手机微信选择「迁移聊天记录到电脑」，复制二维码链接并粘贴于此，或使用局域网直连监听。") }
    var progress by remember { mutableFloatStateOf(0f) }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pollJob by remember { mutableStateOf<Job?>(null) }
    val localIps = remember { discoverLocalIpv4Addresses() }

    BackHandler(onBack = onBack)

    DisposableEffect(Unit) {
        onDispose { pollJob?.cancel() }
    }

    fun stagingDir(): String {
        val dir = File(context.filesDir, "migration/$account").apply { mkdirs() }
        return dir.absolutePath
    }

    fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && running) {
                val reply = runCatching {
                    call(
                        JSONObject()
                            .put("action", "mobile_feature")
                            .put("feature", "migration_poll")
                            .put("params", JSONObject()),
                    )
                }.getOrNull()
                if (reply != null && reply.optString("kind") != "error") {
                    val res = reply.optJSONObject("result") ?: reply
                    val st = res.optString("phase").ifBlank { res.optString("state").ifBlank { phase } }
                    phase = st
                    val pct = res.optDouble("progress", -1.0)
                    if (pct >= 0.0) progress = pct.toFloat().coerceIn(0f, 1f)
                    val msg = res.optString("message").ifBlank { res.optString("summary") }
                    if (msg.isNotBlank()) detail = msg
                    if (st.lowercase() in setOf("completed", "done", "failed", "canceled", "cancelled")) {
                        running = false
                        break
                    }
                }
                delay(1500L)
            }
        }
    }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = "从手机导入聊天记录", onBack = onBack)
        PyRowDivider()
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                PySectionHeader("本机局域网信息")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("需确保两台设备处于同一 Wi-Fi 局域网。", style = type.footnote, color = colors.secondaryText)
                        Text(
                            "本机 IPv4：${localIps.ifEmpty { listOf("未检测到局域网 IP") }.joinToString("、")}",
                            style = type.subheadline,
                            color = colors.primaryText,
                        )
                    }
                }
            }

            item {
                PySectionHeader("方式一：解析微信迁移二维码链接")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = qrUri,
                            onValueChange = { qrUri = it },
                            label = { Text("粘贴迁移二维码 URL") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                            enabled = !running,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            PySecondaryButton(
                                text = "校验并解析",
                                enabled = !running && qrUri.isNotBlank(),
                                onClick = {
                                    scope.launch {
                                        error = null
                                        runCatching {
                                            val r = call(
                                                JSONObject()
                                                    .put("action", "mobile_feature")
                                                    .put("feature", "migration_resolve_qr")
                                                    .put("params", JSONObject().put("raw_uri", qrUri.trim())),
                                            )
                                            if (r.optString("kind") == "error") {
                                                error = r.optString("message").ifBlank { "解析迁移二维码失败" }
                                            } else {
                                                val res = r.optJSONObject("result") ?: r
                                                ticketId = res.optString("ticketId").ifBlank { res.optString("ticket_id") }.ifBlank { null }
                                                phase = "已解析凭证"
                                                detail = "迁移凭证已就绪，点击「开始导入」连接旧手机传输聊天记录。"
                                            }
                                        }.onFailure { error = it.message ?: "解析失败" }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PyPrimaryButton(
                                text = "开始导入",
                                enabled = !running && !ticketId.isNullOrBlank(),
                                onClick = {
                                    scope.launch {
                                        error = null
                                        running = true
                                        val r = runCatching {
                                            call(
                                                JSONObject()
                                                    .put("action", "mobile_feature")
                                                    .put("feature", "migration_start")
                                                    .put(
                                                        "params",
                                                        JSONObject()
                                                            .put("ticket_id", ticketId)
                                                            .put("staging_dir", stagingDir()),
                                                    ),
                                            )
                                        }.getOrNull()
                                        if (r == null || r.optString("kind") == "error") {
                                            running = false
                                            error = r?.optString("message")?.ifBlank { null } ?: "启动迁移失败"
                                        } else {
                                            phase = "连接传输中"
                                            startPolling()
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("方式二：局域网接收端等待旧手机连接")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PyPrimaryButton(
                            text = if (running) "传输进行中…" else "开启局域网接收端",
                            enabled = !running && localIps.isNotEmpty(),
                            onClick = {
                                scope.launch {
                                    error = null
                                    running = true
                                    val r = runCatching {
                                        call(
                                            JSONObject()
                                                .put("action", "mobile_feature")
                                                .put("feature", "migration_accept_mobile")
                                                .put(
                                                    "params",
                                                    JSONObject()
                                                        .put("pc_name", android.os.Build.MODEL ?: "LiteTalk-Android")
                                                        .put("local_ips", JSONArray(localIps))
                                                        .put("staging_dir", stagingDir()),
                                                ),
                                        )
                                    }.getOrNull()
                                    if (r == null || r.optString("kind") == "error") {
                                        running = false
                                        error = r?.optString("message")?.ifBlank { null } ?: "启动接收端失败"
                                    } else {
                                        phase = "等待手机连接"
                                        detail = "已在局域网开启接收端，请在手机微信端确认迁移。"
                                        startPolling()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            item {
                PySectionHeader("迁移状态")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(phase, style = type.headline.copy(fontWeight = FontWeight.SemiBold), color = colors.primaryText)
                        Text(detail, style = type.subheadline, color = colors.secondaryText)
                        if (running || progress > 0f) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                                color = colors.accent,
                            )
                        }
                        error?.let { Text(it, style = type.footnote, color = colors.destructive) }
                        if (running) {
                            PySecondaryButton(
                                text = "停止迁移",
                                onClick = {
                                    scope.launch {
                                        running = false
                                        pollJob?.cancel()
                                        runCatching {
                                            call(
                                                JSONObject()
                                                    .put("action", "mobile_feature")
                                                    .put("feature", "migration_cancel")
                                                    .put("params", JSONObject()),
                                            )
                                        }
                                        phase = "已取消"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun discoverLocalIpv4Addresses(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .mapNotNull { it.hostAddress }
        .filter { !it.startsWith("127.") }
        .distinct()
}.getOrDefault(emptyList())
