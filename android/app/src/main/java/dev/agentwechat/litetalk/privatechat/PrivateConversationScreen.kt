package dev.agentwechat.litetalk.privatechat

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.WindowManager
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.chat.VoiceCapture
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.isPrivateFileEnvelope
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import dev.agentwechat.litetalk.i18n.tr

/** 普通聊天里的一条私密信封：附件名为 `<uuid>.xmepriv` 的文件消息。 */
internal class PrivateEnvelopeRow(
    val messageID: String,
    val privateID: UUID,
    val timestamp: Long,
    val outgoing: Boolean,
)

/** 从聊天行里挑出私密信封：只认附件名，不解析正文。 */
internal fun privateEnvelopeRows(rows: List<ChatRow>): List<PrivateEnvelopeRow> {
    val out = ArrayList<PrivateEnvelopeRow>()
    for (row in rows) {
        val payload = try {
            JSONObject(row.payload)
        } catch (_: Exception) {
            continue
        }
        val name = payload.optJSONObject("attachedFile")?.optString("name")?.takeIf { it.isNotEmpty() } ?: continue
        if (!isPrivateFileEnvelope(name)) continue
        val id = PrivateMessageCodec.idFor(name) ?: continue
        out.add(PrivateEnvelopeRow(row.id, id, row.timestamp, row.outgoing))
    }
    return out
}

/** 私密语音容器：16 kHz 单声道 s16le WAV，与 native/MediaReader.validateWave 的读法一致。 */
internal object PrivateWav {
    const val SAMPLE_RATE = 16_000
    private const val HEADER = 44

    fun wrap(pcm: ByteArray): ByteArray? {
        if (pcm.isEmpty() || pcm.size % 2 != 0 || pcm.size + HEADER > PrivateMessageCodec.MAX_PAYLOAD) return null
        val out = ByteBuffer.allocate(HEADER + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
        out.putInt(36 + pcm.size)
        out.put("WAVE".toByteArray(StandardCharsets.US_ASCII))
        out.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
        out.putInt(16)
        out.putShort(1.toShort())
        out.putShort(1.toShort())
        out.putInt(SAMPLE_RATE)
        out.putInt(SAMPLE_RATE * 2)
        out.putShort(2.toShort())
        out.putShort(16.toShort())
        out.put("data".toByteArray(StandardCharsets.US_ASCII))
        out.putInt(pcm.size)
        out.put(pcm)
        return out.array()
    }

    /** 去掉本容器写出的 WAV 头；不是本容器写出的形状一律返回 null。 */
    fun unwrap(bytes: ByteArray): ByteArray? {
        if (bytes.size < HEADER + 2 || bytes.size % 2 != 0) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(offset: Int, text: String): Boolean {
            for (index in text.indices) if (bytes[offset + index] != text[index].code.toByte()) return false
            return true
        }
        if (!tag(0, "RIFF") || !tag(8, "WAVE") || !tag(12, "fmt ") || !tag(36, "data")) return null
        if (buffer.getInt(4) != bytes.size - 8 || buffer.getInt(16) != 16 || buffer.getInt(24) != SAMPLE_RATE) return null
        if (buffer.getInt(28) != SAMPLE_RATE * 2 || buffer.getInt(40) != bytes.size - HEADER) return null
        if (buffer.getShort(20) != 1.toShort() || buffer.getShort(22) != 1.toShort()) return null
        if (buffer.getShort(32) != 2.toShort() || buffer.getShort(34) != 16.toShort()) return null
        return bytes.copyOfRange(HEADER, bytes.size)
    }
}

/** 私密会话页：按阶段展示 锁定 / 配对 / 就绪 / 销毁中 / 未连接。 */
@Composable
internal fun PrivateConversationScreen(
    account: String,
    peer: String,
    title: String,
    activity: FragmentActivity,
    host: PrivateConversationHost,
    envelopes: suspend () -> List<PrivateEnvelopeRow>,
    connected: Boolean,
    onReturnToNormal: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val vault = remember(account, peer) { PrivateVault.forThread(context, account, peer) }
    val keyStore = remember(account, peer) { PrivateKeyStore(PrivateKeyStore.aliasFor(vault.token)) }
    val scope = rememberCoroutineScope()
    val controller = remember(account, peer, host) {
        PrivateConversationController(account, peer, vault, keyStore, host, scope)
    }
    LaunchedEffect(controller) { controller.start() }
    LaunchedEffect(controller, connected) { controller.setConnected(connected) }

    // 解锁后把聊天里已同步到的私密信封拉入保险库；已入库的按信封 id 跳过，不重复下载。
    val pending by produceState<List<PrivateEnvelopeRow>>(emptyList(), connected) {
        value = if (connected) runCatching { envelopes() }.getOrDefault(emptyList()) else emptyList()
    }
    LaunchedEffect(pending, controller.identity != null) {
        if (controller.identity == null || !connected) return@LaunchedEffect
        val known = controller.records.mapTo(HashSet()) { it.id }
        for (row in pending) {
            if (row.privateID in known) continue
            controller.retainIncoming(row.messageID, row.privateID, row.timestamp, row.outgoing)
        }
    }

    // 退到后台或离开页面：锁定（丢弃明文身份与预览）并清掉播放临时文件；屏幕不进最近任务缩略图、不可截屏。
    DisposableEffect(controller, vault) {
        onDispose { controller.lock(); vault.clearTemporary() }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller, vault) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { controller.lock(); vault.clearTemporary() }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(activity) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
    BackHandler(onBack = onBack)

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = title,
            subtitle = tr("私密会话"),
            onBack = onBack,
            actions = {
                if (controller.identity != null) PrivateActionText(tr("锁定")) { controller.lock() }
                if (controller.cutoff == null) PrivateActionText(tr("返回普通模式"), onReturnToNormal)
            },
        )
        PyRowDivider()
        Column(Modifier.weight(1f)) {
            controller.error?.let { PrivateBanner(it, colors.destructive) { controller.dismissError() } }
            controller.notice?.let { PrivateBanner(it, colors.secondaryText) { controller.dismissError() } }
            if (controller.busy) {
                Row(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(tr("正在处理…"), style = PyTheme.type.footnote, color = colors.secondaryText)
                }
            }
            val hasKey = keyStore.hasKey()
            when (controller.stage) {
                PrivateStage.DISCONNECTED -> LockedStage(controller, activity, connected, hasKey = false, disconnected = true)
                PrivateStage.DESTROYING -> DestroyingStage(controller, activity, connected)
                PrivateStage.LOCKED -> LockedStage(controller, activity, connected, hasKey = hasKey, disconnected = false)
                PrivateStage.PAIRING -> PairingStage(controller)
                PrivateStage.READY -> ReadyStage(controller, vault, connected)
            }
        }
    }
    controller.preview?.let { preview -> PrivatePreviewDialog(controller, preview, vault) }
}

// ---------------------------------------------------------------- 阶段页

@Composable
private fun LockedStage(
    controller: PrivateConversationController,
    activity: FragmentActivity,
    connected: Boolean,
    hasKey: Boolean,
    disconnected: Boolean,
) {
    val colors = PyTheme.colors
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        when {
            disconnected -> PrivateStatusCard(
                PyIcons.call,
                tr("未连接"),
                tr("私密会话需要已连接的微信账号；连接后才能解锁、收发与销毁。"),
            )
            hasKey -> PrivateStatusCard(
                Icons.Filled.Lock,
                tr("已锁定"),
                tr("解锁后才能查看密文、配对与发送。解锁需要强生物识别，不会回退到设备密码。"),
            )
            else -> PrivateStatusCard(
                Icons.Filled.Lock,
                tr("尚未创建私密会话"),
                tr("创建后，本机会生成一把仅用于此联系人的私钥，用强生物识别包裹保存；私钥不会展示、复制或备份。"),
            )
        }
        if (!controller.keySupported) {
            Text(PrivateBiometrics.UNAVAILABLE, color = colors.destructive, style = PyTheme.type.footnote)
        }
        PyPrimaryButton(
            text = if (hasKey) tr("解锁") else tr("创建私密会话凭据"),
            onClick = { controller.unlock(activity) },
            modifier = Modifier.fillMaxWidth(),
            enabled = connected && !controller.busy && controller.keySupported,
        )
        if (hasKey) {
            PySecondaryButton(
                text = tr("销毁本机私密会话"),
                onClick = { controller.destroy(activity) },
                modifier = Modifier.fillMaxWidth(),
                enabled = connected && !controller.busy,
            )
            Text(
                tr("销毁需要生物识别：只删除本机全部密文与配对凭据（已发出的文件仍留在服务端）；完成后返回普通模式。"),
                style = PyTheme.type.footnote,
                color = colors.secondaryText,
            )
        }
    }
}

@Composable
private fun DestroyingStage(controller: PrivateConversationController, activity: FragmentActivity, connected: Boolean) {
    val colors = PyTheme.colors
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PrivateStatusCard(PyIcons.warning, tr("销毁尚未完成"), tr("本机私密内容已锁定。验证生物识别后继续清理本机密文与配对凭据；完成后返回普通模式。"))
        PyPrimaryButton(
            text = tr("继续销毁"),
            onClick = { controller.destroy(activity) },
            modifier = Modifier.fillMaxWidth(),
            enabled = connected && !controller.busy,
        )
        Text(tr("清理完成前，此联系人的私密内容保持锁定；可随时返回普通聊天。"), style = PyTheme.type.footnote, color = colors.secondaryText)
    }
}

@Composable
private fun PairingStage(controller: PrivateConversationController) {
    val colors = PyTheme.colors
    val clipboard = LocalClipboardManager.current
    var offered by remember { mutableStateOf<String?>(null) }
    val current = controller.state
    val fingerprint = if (current?.remote != null) {
        runCatching { PrivatePair(current.local, current.remote).fingerprint }.getOrNull()
    } else {
        null
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PrivateStatusCard(PyIcons.favorites, tr("尚未配对"), tr("私密会话需要双方各持一张公钥名片。把你的名片通过可信渠道发给对方，再把对方的名片粘贴进来。名片只显示一次。"))
        PrivateStepTitle("1", tr("我的名片"))
        val card = offered ?: ""
        if (current?.offered != true) {
            PyPrimaryButton(text = tr("生成我的名片"), onClick = { offered = controller.offerCard() }, modifier = Modifier.fillMaxWidth())
        } else if (card.isEmpty()) {
            Text(tr("名片已领取，不能再次显示；如需重新生成，请重置配对。"), style = PyTheme.type.footnote, color = colors.secondaryText)
        }
        if (card.isNotEmpty()) {
            SelectionContainer {
                Text(card, style = PyTheme.type.footnote, color = colors.primaryText, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            PySecondaryButton(
                text = tr("复制名片"),
                onClick = { clipboard.setText(AnnotatedString(card)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(tr("复制后请只在可信渠道发送；关闭页面后不再显示。"), style = PyTheme.type.footnote, color = colors.secondaryText)
        }
        PrivateStepTitle("2", tr("对方的名片"))
        OutlinedTextField(
            value = controller.importing,
            onValueChange = { controller.importing = it.take(PrivateMessageCodec.MAX_CARD_BYTES) },
            placeholder = { Text(tr("粘贴 XME1: 开头的名片")) },
            modifier = Modifier.fillMaxWidth(),
            maxLines = 4,
            enabled = !controller.busy,
        )
        PyPrimaryButton(text = tr("导入名片"), onClick = { controller.importCard() }, modifier = Modifier.fillMaxWidth(), enabled = !controller.busy && controller.importing.isNotBlank())
        val remoteName = current?.remote?.account
        if (remoteName != null) {
            Text(tr("已导入 {0} 的名片。", remoteName), style = PyTheme.type.footnote, color = colors.secondaryText)
        }
        PrivateStepTitle("3", tr("核对指纹并启用"));
        if (fingerprint != null) {
            SelectionContainer {
                Text(fingerprint, style = PyTheme.type.body.copy(fontWeight = FontWeight.Medium), color = colors.primaryText)
            }
            Text(tr("请与对方当面或经可信渠道逐组核对完整指纹；不一致说明名片被替换，不要启用。"), style = PyTheme.type.footnote, color = colors.secondaryText)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = controller.fingerprintChecked, onCheckedChange = { controller.fingerprintChecked = it })
                Text(tr("我已核对完整指纹"), style = PyTheme.type.body, modifier = Modifier.weight(1f))
            }
            PyPrimaryButton(
                text = tr("启用私密会话"),
                onClick = { controller.confirmPair() },
                modifier = Modifier.fillMaxWidth(),
                enabled = !controller.busy && controller.fingerprintChecked && current?.offered == true,
            )
        }
    }
}

@Composable
private fun ReadyStage(controller: PrivateConversationController, vault: PrivateVault, connected: Boolean) {
    val colors = PyTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    fun send(uri: Uri, kind: PrivateKind?) {
        scope.launch {
            when (val picked = pickPrivateFile(context, uri, kind)) {
                is PrivatePick.Ready -> controller.send(picked.kind, picked.name, picked.bytes)
                is PrivatePick.Failed -> controller.report(picked.message)
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) send(uri, null) }
    val picturePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) send(uri, PrivateKind.PICTURE)
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) send(uri, PrivateKind.VIDEO)
    }
    val voicePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) controller.report(tr("未获得麦克风权限，无法录音。"))
    }
    val voiceCapture = remember { VoiceCapture() }
    var recording by remember { mutableStateOf(false) }
    var recordingSeconds by remember { mutableIntStateOf(0) }
    LaunchedEffect(recording) {
        while (recording) {
            delay(1_000)
            recordingSeconds += 1
        }
    }
    DisposableEffect(Unit) {
        onDispose { voiceCapture.cancel() }
    }
    fun stopVoice(send: Boolean) {
        val pcm = if (send) voiceCapture.stop() else voiceCapture.cancel()
        recording = false
        if (!send) return
        recordingSeconds = 0
        val wav = pcm?.let { if (it.size < 4_600) null else PrivateWav.wrap(it) }
        if (wav == null) controller.report(tr("录音太短或过长，未发送。")) else controller.send(PrivateKind.VOICE, tr("语音.wav"), wav)
    }
    fun startVoice() {
        controller.dismissError()
        voiceCapture.start()?.let { reason -> controller.report(reason); return }
        recordingSeconds = 0
        recording = true
    }
    var confirmDelete by remember { mutableStateOf<PrivateRecord?>(null) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("已加密 · 指纹 ") + (controller.pair?.fingerprint ?: "—").take(23),
                style = PyTheme.type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            IconButton(onClick = { controller.resetPairing() }) { Icon(PyIcons.undo, contentDescription = tr("重置配对"), tint = colors.secondaryText) }
        }
        val records = controller.records
        if (records.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                PyEmptyState(PyIcons.favorites, tr("还没有私密记录"), Modifier.align(Alignment.Center), description = tr("对方发来的密文会在解锁后自动拉取并解密入库；记录只保存在本机。"))
            }
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(records, key = { it.storageID }) { record ->
                    PrivateRecordRow(record, onClick = { controller.open(record) }, onDelete = { confirmDelete = record })
                }
            }
        }
        if (!connected) {
            Text(tr("未连接：可以查看本机记录，但不能发送或拉取新密文。"), Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp), style = PyTheme.type.footnote, color = colors.destructive)
        }
        OutlinedTextField(
            value = controller.draft,
            onValueChange = { controller.draft = it },
            placeholder = { Text(tr("私密文字（最多 64KB）")) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
            maxLines = 6,
            enabled = connected && !controller.busy && !recording,
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { controller.sendText() }, enabled = connected && !controller.busy && !recording && controller.draft.isNotBlank()) { Text(tr("发送文字")) }
            TextButton(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = connected && !controller.busy && !recording) { Text(tr("文件")) }
            TextButton(onClick = { picturePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }, enabled = connected && !controller.busy && !recording) { Text(tr("图片")) }
            TextButton(onClick = { videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }, enabled = connected && !controller.busy && !recording) { Text(tr("视频")) }
            TextButton(
                onClick = { if (recording) stopVoice(true) else voicePermission.launch(android.Manifest.permission.RECORD_AUDIO) },
                enabled = (connected && !controller.busy) || recording,
            ) { Text(if (recording) tr("结束并发送 {0}s", recordingSeconds) else tr("语音")) }
        }
        if (recording) {
            Row(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("正在录音 {0}s / 60s", recordingSeconds), style = PyTheme.type.footnote, color = colors.destructive, modifier = Modifier.weight(1f))
                TextButton(onClick = { stopVoice(false) }) { Text(tr("取消")) }
            }
            LaunchedEffect(recordingSeconds) { if (recordingSeconds >= 60) stopVoice(true) }
        }
        Spacer(Modifier.height(8.dp))
    }
    confirmDelete?.let { record ->
        PyDialog(
            onDismiss = { confirmDelete = null },
            title = tr("删除这条私密记录？"),
            subtitle = tr("只删除本机密文；对方设备上的副本不受影响。"),
            actions = {
                TextButton(onClick = { confirmDelete = null }) { Text(tr("取消")) }
                TextButton(onClick = { controller.deleteRecord(record); confirmDelete = null }) { Text(tr("删除"), color = colors.destructive) }
            },
        ) {}
    }
}

private sealed interface PrivatePick {
    class Ready(val kind: PrivateKind, val name: String, val bytes: ByteArray) : PrivatePick
    class Failed(val message: String) : PrivatePick
}

/** 读取待加密的文件：≤15MB（信封上限 16MB 减去头部），名字不合法时按类型兜底。 */
private suspend fun pickPrivateFile(context: Context, uri: Uri, requested: PrivateKind?): PrivatePick {
    val limit = PrivateMessageCodec.MAX_PAYLOAD
    val kind = requested ?: when (context.contentResolver.getType(uri)?.substringBefore('/')) {
        "image" -> PrivateKind.PICTURE
        "video" -> PrivateKind.VIDEO
        else -> PrivateKind.FILE
    }
    val raw = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    val fallback = when (kind) {
        PrivateKind.PICTURE -> tr("图片.jpg")
        PrivateKind.VIDEO -> tr("视频.mp4")
        else -> tr("文件.bin")
    }
    val cleaned = (raw ?: fallback).replace('/', '_').replace('\\', '_').trim()
    val name = if (PrivateMessageCodec.validName(cleaned)) cleaned else fallback
    val bytes = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (buffer.size() + count > limit) return@use null
                    buffer.write(chunk, 0, count)
                }
                buffer.toByteArray()
            }
        }.getOrNull()
    }
    return when {
        bytes == null -> PrivatePick.Failed(tr("文件超过 15MB 或无法读取，未加密发送。"))
        bytes.isEmpty() -> PrivatePick.Failed(tr("空文件不能加密发送。"))
        else -> PrivatePick.Ready(kind, name, bytes)
    }
}

// ---------------------------------------------------------------- 预览

@Composable
private fun PrivatePreviewDialog(controller: PrivateConversationController, preview: PrivatePreview, vault: PrivateVault) {
    val colors = PyTheme.colors
    val context = LocalContext.current
    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(preview.record.date * 1000))
    val subtitle = (if (preview.record.outgoing) tr("我发送") else tr("对方发送")) + " · " + date +
        " · " + Formatter.formatShortFileSize(context, preview.size.toLong())
    PyDialog(
        onDismiss = { controller.closePreview() },
        title = preview.name ?: tr("私密内容"),
        subtitle = subtitle,
        actions = { TextButton(onClick = { controller.closePreview() }) { Text(tr("关闭")) } },
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (preview.kind) {
                PrivateKind.TEXT -> SelectionContainer {
                    Text(preview.text ?: tr("（内容不是有效 UTF-8 文字）"), style = PyTheme.type.body, color = colors.primaryText)
                }
                PrivateKind.PICTURE -> {
                    val bitmap = remember(preview.record.storageID) { BitmapFactory.decodeByteArray(preview.bytes, 0, preview.bytes.size) }
                    if (bitmap == null) {
                        Text(tr("图片无法解码。"), color = colors.destructive)
                    } else {
                        Image(bitmap = bitmap.asImageBitmap(), contentDescription = preview.name, modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp), contentScale = ContentScale.Fit)
                    }
                }
                PrivateKind.VIDEO, PrivateKind.VOICE -> PrivatePlayback(preview.kind, preview.bytes, vault.playbackDirectory())
                else -> Text(tr("内容只在本机解密查看，不提供导出或转发。"), style = PyTheme.type.footnote, color = colors.secondaryText)
            }
            Text(tr("关闭后明文立即丢弃。"), style = PyTheme.type.footnote, color = colors.secondaryText)
        }
    }
}

/** 视频 / 语音在保险库的临时目录里播放；离开预览即删除临时文件。 */
@Composable
private fun PrivatePlayback(kind: PrivateKind, bytes: ByteArray, directory: File?) {
    if (directory == null) {
        Text(tr("本机播放目录不可用。"), color = PyTheme.colors.destructive)
        return
    }
    val file = remember(directory, bytes.size) {
        runCatching { File(directory, "playback-" + UUID.randomUUID()).apply { writeBytes(bytes) } }.getOrNull()
    }
    DisposableEffect(file) {
        onDispose { file?.delete() }
    }
    if (file == null) {
        Text(tr("无法写入播放临时文件。"), color = PyTheme.colors.destructive)
        return
    }
    if (kind == PrivateKind.VIDEO) {
        AndroidView(
            factory = { viewContext ->
                VideoView(viewContext).apply {
                    setVideoPath(file.absolutePath)
                    setOnPreparedListener { player -> player.isLooping = false; start() }
                }
            },
            modifier = Modifier.fillMaxWidth().height(240.dp),
        )
        return
    }
    var failed by remember(file) { mutableStateOf(false) }
    var player by remember(file) { mutableStateOf<MediaPlayer?>(null) }
    DisposableEffect(file) {
        val created = runCatching { MediaPlayer().apply { setDataSource(file.absolutePath); prepare() } }.getOrNull()
        failed = created == null
        created?.start()
        player = created
        onDispose { created?.release(); player = null }
    }
    if (failed) {
        Text(tr("无法播放这段语音。"), color = PyTheme.colors.destructive)
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("正在播放…"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText, modifier = Modifier.weight(1f))
            PySecondaryButton(text = tr("停止"), onClick = { player?.release(); player = null })
        }
    }
}

// ---------------------------------------------------------------- 小部件

@Composable
private fun PrivateRecordRow(record: PrivateRecord, onClick: () -> Unit, onDelete: () -> Unit) {
    val colors = PyTheme.colors
    val context = LocalContext.current
    PyGroupedCard(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (record.outgoing) PyIcons.forward else PyIcons.reply, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    (if (record.outgoing) tr("我发送") else tr("对方发送")) + " · " + Formatter.formatShortFileSize(context, record.bytes ?: 0L),
                    style = PyTheme.type.body,
                    color = colors.primaryText,
                )
                Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(record.date * 1000)), style = PyTheme.type.footnote, color = colors.secondaryText)
            }
            IconButton(onClick = onDelete) { Icon(PyIcons.delete, contentDescription = tr("删除本机记录"), tint = colors.secondaryText) }
        }
    }
}

@Composable
private fun PrivateStatusCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) {
    val colors = PyTheme.colors
    PyGroupedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(28.dp))
            Text(title, style = PyTheme.type.headline, color = colors.primaryText)
            Text(body, style = PyTheme.type.footnote, color = colors.secondaryText)
        }
    }
}

@Composable
private fun PrivateStepTitle(step: String, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(step, style = PyTheme.type.headline, color = PyTheme.colors.accent)
        Spacer(Modifier.width(8.dp))
        Text(title, style = PyTheme.type.headline, color = PyTheme.colors.primaryText)
    }
}

@Composable
private fun PrivateBanner(message: String, color: androidx.compose.ui.graphics.Color, onDismiss: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(color.copy(alpha = 0.12f)).padding(start = PyDim.pagePadding, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(message, style = PyTheme.type.footnote, color = color, modifier = Modifier.weight(1f))
        IconButton(onClick = onDismiss) { Icon(PyIcons.close, contentDescription = tr("关闭提示"), tint = color) }
    }
}

@Composable
private fun PrivateActionText(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(label, color = PyTheme.colors.accent, style = PyTheme.type.footnote) }
}
