package dev.agentwechat.litetalk.migration

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySpinnerTone
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * 聊天记录迁移（从手机导入）—— iOS ChatMigrationPanel 的 Android 移植
 * (ios/App/FinderAndUtilitiesPanels.swift:2123-2702).
 *
 * 不自行扫码：lead 的二维码页面把 [initialQrPayload] 传入，或通过 [onScanRequest] 回调打开
 * 扫码页并把结果回传。 [onImportBatch] / [onCacheMedia] 是宿主消息库的落盘入口：
 * - onImportBatch(messages, sessionTitles) 返回本次新增的消息条数（去重后）；
 * - onCacheMedia(media) 返回成功缓存的媒体数量。
 */
@Composable
internal fun ChatMigrationPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialQrPayload: String? = "",
    incomingMobileEvent: IncomingMobileMigrationEvent? = null,
    connected: Boolean = true,
    onScanRequest: (() -> Unit)? = null,
    onOpenNetworkSettings: (() -> Unit)? = null,
    onImportBatch: suspend (List<JSONObject>, Map<String, String>) -> Int = { _, _ -> 0 },
    onCacheMedia: suspend (List<MigrationMediaImport>) -> Int = { _ -> 0 },
    onIncomingHandled: () -> Unit = {},
    pcName: String = "LiteTalk",
    localIps: () -> List<String> = { emptyList() },
    stagingRoot: String? = null,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resolvedStagingRoot = remember(stagingRoot) {
        stagingRoot?.takeIf { it.isNotBlank() } ?: context.cacheDir.absolutePath
    }
    val latestCall by rememberUpdatedState(call)
    val latestImportBatch by rememberUpdatedState(onImportBatch)
    val latestCacheMedia by rememberUpdatedState(onCacheMedia)

    val controller = remember(account) {
        MigrationController(
            scope = scope,
            call = { latestCall(it) },
            connected = connected,
            pcName = pcName,
            localIps = localIps,
            stagingRoot = resolvedStagingRoot,
            onImportBatch = { messages, titles -> latestImportBatch(messages, titles) },
            onCacheMedia = { media -> latestCacheMedia(media) },
        )
    }

    LaunchedEffect(account, connected, initialQrPayload, incomingMobileEvent) {
        controller.connected = connected
        controller.bootstrap(initialQrPayload, incomingMobileEvent)
    }

    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(title = tr("从手机导入聊天记录"), onBack = onBack)
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = PyDim.pagePadding)
                .padding(bottom = 28.dp),
        ) {
            val incoming = incomingMobileEvent
            if (incoming != null && !controller.initiatedFromMobile && !controller.isImporting) {
                IncomingMobileMigrationPrompt(
                    event = incoming,
                    enabled = connected && !controller.resolving,
                    onAccept = {
                        onIncomingHandled()
                        scope.launch { controller.acceptMobileExport(incoming) }
                    },
                    onDecline = {
                        onIncomingHandled()
                        scope.launch {
                            controller.notifyMobileStop(code = 19, serverId = incoming.serverId.orEmpty())
                        }
                    },
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            MigrationGuideCard()
            if (!controller.initiatedFromMobile) {
                Spacer(Modifier.height(16.dp))
                MigrationScanCard(
                    controller = controller,
                    connected = connected,
                    onScanRequest = onScanRequest,
                    onResolve = { scope.launch { controller.submitQr(controller.qrInput) } },
                )
            }
            controller.connectInfo?.let { info ->
                Spacer(Modifier.height(16.dp))
                MigrationConnectInfoSection(
                    info = info,
                    isImporting = controller.isImporting,
                    connected = connected,
                    onStart = { controller.startImport(info) },
                )
            }
            controller.progress?.let { p ->
                Spacer(Modifier.height(16.dp))
                MigrationProgressSection(
                    p = p,
                    isImporting = controller.isImporting,
                    totalCommittedMessages = controller.totalCommittedMessages,
                    totalCachedMedia = controller.totalCachedMedia,
                    onStop = { scope.launch { controller.cancelImport() } },
                )
            }
            controller.errorMessage?.let { message ->
                Spacer(Modifier.height(16.dp))
                MigrationErrorSection(message = message, onOpenNetworkSettings = onOpenNetworkSettings)
            }
        }
    }
}

/** 手机在「导出到电脑」时发来的迁移请求提示（iOS incomingMobilePromptSection）。 */
@Composable
internal fun IncomingMobileMigrationPrompt(
    event: IncomingMobileMigrationEvent,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = PyTheme.colors
    val target = event.contactName?.takeIf { it.isNotBlank() }
    val message = if (target != null) tr("导出「{0}」的聊天记录到本机", target)
        else tr("手机正在请求迁移聊天记录到本机")
    PyNotice(
        tone = dev.agentwechat.litetalk.pyui.PyNoticeTone.Info,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = tr("收到手机导出请求"),
            style = PyTheme.type.headline,
            color = colors.primaryText,
        )
        Spacer(Modifier.height(4.dp))
        Text(text = message, style = PyTheme.type.footnote, color = colors.secondaryText)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PyPrimaryButton(
                text = tr("开始接收"),
                onClick = onAccept,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
            PySecondaryButton(
                text = tr("忽略"),
                onClick = onDecline,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MigrationGuideCard() {
    val colors = PyTheme.colors
    PyGroupedCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.accent.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        PyIcons.devices,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        tr("从原手机微信导入聊天记录"),
                        style = PyTheme.type.headline,
                        color = colors.primaryText,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        tr("通过同一 Wi-Fi 局域网高速加密接收历史消息与媒体"),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            MigrationGuideStep("1", tr("确保本机与原手机连接同一 Wi-Fi 局域网，并登录同一微信账号。"))
            MigrationGuideStep("2", tr("在原手机微信打开：我 → 设置 → 通用 → 聊天记录迁移与备份 → 迁移 → 迁移到另一台手机或平板。"))
            MigrationGuideStep("3", tr("选择要迁移的聊天记录后生成二维码，使用下方按钮扫码开始导入。"))
            MigrationGuideStep("4", tr("若在手机端点击「导出到电脑 / 迁移到电脑」，App 顶部会自动弹出确认横幅，点击接收即可直接建立局域网连接并导入。"))
        }
    }
}

@Composable
private fun MigrationGuideStep(index: String, text: String) {
    val colors = PyTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(16.dp).clip(CircleShape).background(colors.accent),
            contentAlignment = Alignment.Center,
        ) {
            Text(index, style = PyTheme.type.caption2, color = colors.accentContentColor())
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = PyTheme.type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MigrationScanCard(
    controller: MigrationController,
    connected: Boolean,
    onScanRequest: (() -> Unit)?,
    onResolve: () -> Unit,
) {
    val colors = PyTheme.colors
    val busy = controller.resolving || controller.isImporting

    PySectionHeader(tr("扫描迁移二维码"))
    PyGroupedCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            if (onScanRequest != null) {
                PyPrimaryButton(
                    text = if (controller.resolving) tr("正在解析连接信息…")
                        else tr("扫描原手机迁移二维码"),
                    onClick = onScanRequest,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = connected && !busy,
                )
                Spacer(Modifier.height(10.dp))
            }
            if (controller.resolving) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Accent)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        tr("正在解析连接信息…"),
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            Text(
                tr("手动输入二维码链接"),
                style = PyTheme.type.subheadline,
                color = colors.primaryText,
            )
            Spacer(Modifier.height(6.dp))
            OutlinedTextField(
                value = controller.qrInput,
                onValueChange = { controller.qrInput = it },
                placeholder = {
                    Text(
                        tr("https://weixin.qq.com/g/... 或 weixin://dl/chatmigrate?..."),
                        style = PyTheme.type.body,
                        color = colors.tertiaryText,
                    )
                },
                singleLine = true,
                textStyle = PyTheme.type.body,
                modifier = Modifier.fillMaxWidth(),
                enabled = connected && !busy,
            )
            Spacer(Modifier.height(8.dp))
            PySecondaryButton(
                text = tr("解析连接信息"),
                onClick = onResolve,
                modifier = Modifier.fillMaxWidth(),
                enabled = connected && !busy && controller.qrInput.trim().isNotEmpty(),
            )
            if (!connected) {
                Spacer(Modifier.height(8.dp))
                Text(
                    tr("请先连接微信账号后再进行聊天记录迁移。"),
                    style = PyTheme.type.caption,
                    color = colors.warning,
                )
            }
            controller.inspectedQr?.let { qr ->
                Spacer(Modifier.height(12.dp))
                MigrationQrResult(qr)
            }
        }
    }
}

@Composable
private fun MigrationQrResult(qr: MigrationQrSummary) {
    val colors = PyTheme.colors
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .background(colors.groupedBackground)
            .padding(12.dp),
    ) {
        Text(tr("二维码识别结果"), style = PyTheme.type.footnote, color = colors.secondaryText)
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (qr.isValidMigrationQr) tr("有效迁移二维码") else tr("无法识别的二维码"),
            style = PyTheme.type.subheadline,
            color = if (qr.isValidMigrationQr) colors.accent else colors.warning,
        )
        if (qr.protocolKind.isNotBlank()) MigrationDetailRow(tr("协议类型"), qr.protocolKind)
        qr.hostHint?.let { MigrationDetailRow(tr("主机"), it) }
        qr.portHint?.let { MigrationDetailRow(tr("端口"), it.toString()) }
        qr.sessionId?.let { MigrationDetailRow(tr("会话标识"), it) }
    }
}

@Composable
private fun MigrationDetailRow(label: String, value: String, valueColor: Color? = null) {
    val colors = PyTheme.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = PyTheme.type.footnote, color = colors.secondaryText)
        Spacer(Modifier.width(12.dp))
        Text(
            text = value,
            style = PyTheme.type.footnote,
            color = valueColor ?: colors.primaryText,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MigrationConnectInfoSection(
    info: MigrationConnectInfo,
    isImporting: Boolean,
    connected: Boolean,
    onStart: suspend () -> Unit,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    var starting by remember(info.ticketId) { mutableStateOf(false) }

    PySectionHeader(tr("原设备连接信息"))
    PyGroupedCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            MigrationDetailRow(tr("来源设备"), info.sourceDeviceName)
            if (info.wifiName.isNotBlank()) MigrationDetailRow(tr("原手机 Wi-Fi"), info.wifiName)
            if (info.estimatedBytes > 0) {
                MigrationDetailRow(tr("预计数据大小"), formatMigrationBytes(info.estimatedBytes))
            }
            info.endpoints.firstOrNull()?.let { MigrationDetailRow(tr("局域网地址"), it) }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tr("账号校验"), style = PyTheme.type.footnote, color = colors.secondaryText)
                Spacer(Modifier.weight(1f))
                if (info.accountMatches) {
                    Icon(
                        PyIcons.check,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        tr("当前账号一致"),
                        style = PyTheme.type.footnote,
                        color = colors.accent,
                    )
                } else {
                    Icon(
                        PyIcons.warning,
                        contentDescription = null,
                        tint = colors.destructive,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        tr("账号不一致（{0}）", info.sourceAccount),
                        style = PyTheme.type.footnote,
                        color = colors.destructive,
                    )
                }
            }
        }
        if (!isImporting) {
            PyPrimaryButton(
                text = tr("开始从手机导入"),
                onClick = {
                    if (!starting) {
                        starting = true
                        scope.launch {
                            try {
                                onStart()
                            } finally {
                                starting = false
                            }
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
                enabled = connected && info.accountMatches && !starting,
            )
        }
    }
}

@Composable
private fun MigrationProgressSection(
    p: MigrationProgress,
    isImporting: Boolean,
    totalCommittedMessages: Int,
    totalCachedMedia: Int,
    onStop: () -> Unit,
) {
    val colors = PyTheme.colors
    val activelyRunning = p.active && isImporting

    PySectionHeader(tr("导入进度"))
    PyGroupedCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    activelyRunning -> PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Accent)
                    p.finished -> Icon(
                        PyIcons.check,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(18.dp),
                    )
                    p.cancelled -> Icon(
                        PyIcons.close,
                        contentDescription = null,
                        tint = colors.warning,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = p.phaseLabel,
                    style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primaryText,
                    modifier = Modifier.weight(1f),
                )
                if (p.speedBytesPerSec > 0 && activelyRunning) {
                    Text(
                        tr("{0}/s", formatMigrationBytes(p.speedBytesPerSec)),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                }
            }
            if (p.totalBytes > 0) {
                Spacer(Modifier.height(8.dp))
                val fraction = p.progressFraction
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                    color = colors.accent,
                    trackColor = colors.separator,
                )
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        tr(
                            "{0} / {1}",
                            formatMigrationBytes(p.receivedBytes),
                            formatMigrationBytes(p.totalBytes),
                        ),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        tr("{0}%", (fraction * 100).toInt().toString()),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                }
            } else if (activelyRunning) {
                Spacer(Modifier.height(8.dp))
                PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Accent)
            }
            Spacer(Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (p.totalSessions > 0) {
                    Text(
                        tr("{0}/{1} 会话", p.completedSessions.toString(), p.totalSessions.toString()),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                }
                Text(
                    tr("{0} 条新消息", totalCommittedMessages.toString()),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                )
                if (totalCachedMedia > 0) {
                    Text(
                        tr("{0} 媒体", totalCachedMedia.toString()),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                }
            }
            if (p.currentSessionName.isNotBlank() && activelyRunning) {
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("当前会话：{0}", p.currentSessionName),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                )
            }
        }
        if (activelyRunning) {
            MigrationStopButton(
                onClick = onStop,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
            )
        } else if (p.finished) {
            Text(
                text = tr(
                    "导入完成！共写入 {0} 条历史消息（自动去重并保留原有时间顺序）。",
                    totalCommittedMessages.toString(),
                ),
                style = PyTheme.type.footnote,
                color = colors.accent,
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun MigrationStopButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    Box(
        modifier = modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.destructive.copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(tr("停止导入"), style = PyTheme.type.headline, color = colors.destructive)
    }
}

@Composable
private fun MigrationErrorSection(message: String, onOpenNetworkSettings: (() -> Unit)?) {
    val colors = PyTheme.colors
    PySectionHeader(tr("提示与排查"))
    PyGroupedCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(message, style = PyTheme.type.footnote, color = colors.destructive)
            Spacer(Modifier.height(8.dp))
            if (onOpenNetworkSettings != null) {
                TextButton(
                    onClick = onOpenNetworkSettings,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Icon(
                        PyIcons.settings,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        tr("前往系统设置检查「本地网络」权限"),
                        style = PyTheme.type.footnote,
                        color = colors.accent,
                    )
                }
            } else {
                Text(
                    tr("前往系统设置检查「本地网络」权限"),
                    style = PyTheme.type.footnote,
                    color = colors.secondaryText,
                )
            }
        }
    }
}

/** iOS ByteCountFormatter .file style (decimal units). */
internal fun formatMigrationBytes(bytes: Long): String {
    if (bytes < 1000L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    while (value >= 1000.0 && index < units.lastIndex) {
        value /= 1000.0
        index++
    }
    val text = if (value >= 100.0) {
        String.format(Locale.US, "%.0f", value)
    } else {
        String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')
    }
    return "$text ${units[index]}"
}
