package dev.agentwechat.litetalk.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import dev.agentwechat.litetalk.discover.decodeQrFromBitmap
import dev.agentwechat.litetalk.native.MediaReader
import java.io.ByteArrayOutputStream
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.translate.ChatImageOcrOutcome
import dev.agentwechat.litetalk.translate.ChatImageOcrPolicy
import dev.agentwechat.litetalk.translate.MlKitChineseImageOcrEngine
import org.json.JSONArray
import org.json.JSONObject

/**
 * 合并转发聊天记录展开弹窗：
 * 调用 Rust bridge `forwarded`（传入 `thread` / `server_id` / `packet`），
 * 逐条呈现合并记录，并支持对内嵌卡片/媒体发起二次展开。
 */
@Composable
internal fun ForwardedRecordDialog(
    threadID: String,
    row: ChatRow,
    callFeature: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onOpenUrl: ((String, String) -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val payload = remember(row.id) { row.payloadObject() }
    val forwardObj = remember(row.id) { payload.optJSONObject("attachedForward") }
    val title = forwardObj?.optString("title")?.takeIf { it.isNotBlank() } ?: "聊天记录"
    val packet = forwardObj?.optString("protectedPacket")?.takeIf { it.isNotBlank() }
        ?: payload.optString("protectedPacket").takeIf { it.isNotBlank() }
    val serverID = MessageActionRules.serverID(row)

    var loading by remember { mutableStateOf(true) }
    var entries by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val avatars = remember(row.id) { mutableStateMapOf<String, ImageBitmap>() }
    val mediaPreviews = remember(row.id) { mutableStateMapOf<String, ImageBitmap>() }
    val mediaStatus = remember(row.id) { mutableStateMapOf<String, String>() }

    LaunchedEffect(row.id) {
        loading = true
        errorText = null
        if (packet == null || serverID == null) {
            val transcript = forwardObj?.optString("transcript").orEmpty()
            if (transcript.isNotBlank()) {
                entries = transcript.lines().filter { it.isNotBlank() }.map { line ->
                    JSONObject().put("sender", "").put("text", line)
                }
            } else {
                errorText = "该合并转发记录缺少可展开的数据凭据。"
            }
            loading = false
            return@LaunchedEffect
        }
        runCatching {
            callFeature(
                JSONObject()
                    .put("action", "forwarded")
                    .put("thread", threadID)
                    .put("server_id", serverID)
                    .put("packet", packet),
            )
        }.onSuccess { reply ->
            val items = reply.optJSONArray("items")
                ?: reply.optJSONObject("forwarded")?.optJSONArray("items")
                ?: JSONArray()
            val list = buildList {
                for (i in 0 until items.length()) {
                    items.optJSONObject(i)?.let { add(it) }
                }
            }
            if (list.isNotEmpty()) {
                entries = list
            } else {
                val fallback = forwardObj?.optString("transcript").orEmpty()
                if (fallback.isNotBlank()) {
                    entries = fallback.lines().filter { it.isNotBlank() }.map {
                        JSONObject().put("sender", "").put("text", it)
                    }
                } else {
                    errorText = reply.optString("error").ifBlank { "未解析出可显示的记录条目。" }
                }
            }
        }.onFailure {
            errorText = "展开聊天记录失败，请检查网络连接。"
        }
        loading = false
    }

    // 异步按需拉取合并转发里嵌套发送者头像（`load_forwarded_avatar`）。
    LaunchedEffect(entries) {
        val urls = entries.mapNotNull { item ->
            item.optString("avatarURL").ifBlank { item.optString("avatarUrl") }
                .takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }.distinct().take(12)
        for (avatarUrl in urls) {
            if (avatars.containsKey(avatarUrl)) continue
            val reply = runCatching {
                callFeature(
                    JSONObject()
                        .put("action", "load_forwarded_avatar")
                        .put("url", avatarUrl),
                )
            }.getOrNull() ?: continue
            val b64 = reply.optString("imagePreview")
            if (b64.isNotBlank()) {
                val bmp = withContext(Dispatchers.Default) {
                    runCatching {
                        val bytes = Base64.decode(b64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                    }.getOrNull()
                }
                if (bmp != null) avatars[avatarUrl] = bmp
            }
        }
    }

    PyDialog(
        onDismiss = onDismiss,
        title = title,
        size = PyDialogSize.Lg,
        actions = { TextButton(onClick = onDismiss) { Text("关闭") } },
    ) {
        when {
            loading -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(10.dp))
                    Text("正在解析合并转发记录…", style = type.footnote, color = colors.secondaryText)
                }
            }
            errorText != null -> {
                Text(errorText!!, style = type.body, color = colors.secondaryText)
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    itemsIndexed(entries) { idx, item ->
                        val sender = item.optString("name").ifBlank { item.optString("sender") }
                        val time = item.optString("timeLabel").ifBlank { item.optString("time_label") }
                        val text = item.optString("text").ifBlank { item.optString("body") }
                        val linkUrl = item.optString("url").takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        val avatarUrl = item.optString("avatarURL").ifBlank { item.optString("avatarUrl") }
                        val itemPath = item.optString("itemPath")
                            .ifBlank { item.optString("item_path") }
                            .ifBlank { item.optString("path") }
                            .ifBlank { idx.toString() }
                        val hasMedia = item.optBoolean("hasMedia", false) ||
                            item.optBoolean("hasThumbnail", false) ||
                            item.optInt("dataType", 0) in setOf(2, 4, 8, 15, 29)
                        val loadedPreview = mediaPreviews[itemPath]
                        val statusLabel = mediaStatus[itemPath]
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.groupedBackground)
                                .clickable(enabled = linkUrl != null && onOpenUrl != null) {
                                    if (linkUrl != null) onOpenUrl?.invoke(text.ifBlank { linkUrl }, linkUrl)
                                }
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (sender.isNotBlank() || time.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    val avatarBmp = avatars[avatarUrl]
                                    if (avatarBmp != null) {
                                        Image(
                                            bitmap = avatarBmp,
                                            contentDescription = sender,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.size(22.dp).clip(CircleShape),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    Text(sender, style = type.caption, color = colors.accent, modifier = Modifier.weight(1f))
                                    Text(time, style = type.caption2, color = colors.tertiaryText)
                                }
                            }
                            if (text.isNotBlank() || !hasMedia) {
                                Text(text.ifBlank { "[媒体或卡片条目 #${idx + 1}]" }, style = type.body, color = colors.primaryText)
                            }
                            if (loadedPreview != null) {
                                Image(
                                    bitmap = loadedPreview,
                                    contentDescription = "转发媒体预览",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 200.dp)
                                        .clip(RoundedCornerShape(8.dp)),
                                )
                            } else if (hasMedia && packet != null && serverID != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = statusLabel ?: "查看内嵌媒体",
                                        style = type.caption,
                                        color = colors.accent,
                                        modifier = Modifier.clickable {
                                            mediaStatus[itemPath] = "正在加载媒体…"
                                            scope.launch {
                                                val reply = runCatching {
                                                    callFeature(
                                                        JSONObject()
                                                            .put("action", "load_forwarded_media")
                                                            .put("peer", threadID)
                                                            .put("message_id", serverID)
                                                            .put("packet", packet)
                                                            .put("item_path", itemPath)
                                                            .put("thumbnail", false),
                                                    )
                                                }.getOrNull()
                                                val previewB64 = reply?.optString("imagePreview").orEmpty()
                                                val mediaB64 = reply?.optString("mediaBytes").orEmpty()
                                                when {
                                                    previewB64.isNotBlank() -> {
                                                        val bmp = withContext(Dispatchers.Default) {
                                                            runCatching {
                                                                val bytes = Base64.decode(previewB64, Base64.DEFAULT)
                                                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                                            }.getOrNull()
                                                        }
                                                        if (bmp != null) {
                                                            mediaPreviews[itemPath] = bmp
                                                            mediaStatus.remove(itemPath)
                                                        } else {
                                                            mediaStatus[itemPath] = "图片解码失败"
                                                        }
                                                    }
                                                    mediaB64.isNotBlank() -> {
                                                        val ext = reply?.optString("fileExt").orEmpty()
                                                        val name = reply?.optString("title").orEmpty().ifBlank { "附件.$ext" }
                                                        mediaStatus[itemPath] = "已获取附件：$name（${mediaB64.length * 3 / 4 / 1024} KB）"
                                                    }
                                                    else -> {
                                                        mediaStatus[itemPath] = reply?.optString("error")?.ifBlank { null }
                                                            ?: "媒体加载失败"
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                            if (linkUrl != null) {
                                Text(linkUrl, style = type.caption, color = colors.accent)
                            }
                        }
                        if (idx < entries.lastIndex) PyRowDivider()
                    }
                }
            }
        }
    }
}

/**
 * 消息翻译 / 语音转文字 / 图片文字识别(OCR)面板：
 * 通过 `mobile_feature` 调用 Rust `translate_text` / `voice_transcribe` / `ocr_image`，
 * 图片 OCR 同时内置本地 ZXing 码文识别兜底。
 */
@Composable
internal fun MessageTranslateOcrDialog(
    mode: String, // "translate" | "voice_to_text" | "image_ocr"
    sourceText: String,
    threadID: String,
    serverID: String?,
    callFeature: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    voiceRow: ChatRow? = null,
    ownAccount: String = "",
    readMedia: (suspend (ChatRow) -> MediaReader.Result)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val clipboard = LocalClipboardManager.current
    var loading by remember { mutableStateOf(true) }
    var resultText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var useRemoteOcr by remember(mode, serverID) { mutableStateOf(false) }
    var ocrAttempt by remember(mode, serverID) { mutableIntStateOf(0) }
    var ocrFallbackAllowed by remember(mode, serverID) { mutableStateOf(false) }
    var ocrSourceLabel by remember(mode, serverID) { mutableStateOf<String?>(null) }
    val localOcrEngine = remember { MlKitChineseImageOcrEngine() }

    val isVoice = mode == "voice_to_text"
    val isOcr = mode == "image_ocr"

    LaunchedEffect(mode, sourceText, serverID, useRemoteOcr, ocrAttempt) {
        loading = true
        errorText = null
        resultText = null
        if (isOcr) {
            val row = voiceRow
            val reader = readMedia
            if (row == null || reader == null) {
                errorText = "图片会话未就绪，无法读取图片进行识别。"
                loading = false
                return@LaunchedEffect
            }
            if (!useRemoteOcr) {
                var localOutcome: ChatImageOcrOutcome? = null
                var readFailure: String? = null
                val read = runCatching {
                    reader(row).use { media ->
                        val bmp = (media as? MediaReader.Image)?.bitmap
                        if (bmp == null) {
                            readFailure = "当前图片消息不是可识别的图片类型。"
                        } else {
                            val qr = withContext(Dispatchers.Default) { decodeQrFromBitmap(bmp) }
                            val result = localOcrEngine.recognize(bmp)
                            localOutcome = ChatImageOcrPolicy.decide(result, qr)
                        }
                    }
                }
                if (read.isFailure && localOutcome == null) {
                    readFailure = read.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: "图片读取失败，请稍后重试。"
                }
                when (val outcome = localOutcome) {
                    is ChatImageOcrOutcome.Ready -> {
                        resultText = outcome.text
                        ocrSourceLabel = outcome.engineLabel
                        ocrFallbackAllowed = false
                    }
                    is ChatImageOcrOutcome.LocalFailed -> {
                        errorText = "${outcome.reason} 可重试本地识别，或改用远端识别（会上传图片）。"
                        ocrSourceLabel = null
                        ocrFallbackAllowed = true
                    }
                    null -> {
                        errorText = readFailure ?: "图片读取失败，请稍后重试。"
                        ocrSourceLabel = null
                        ocrFallbackAllowed = true
                    }
                }
                loading = false
                return@LaunchedEffect
            }
            val (jpegB64, localQr) = runCatching {
                reader(row).use { media ->
                    val bmp = (media as? MediaReader.Image)?.bitmap ?: return@use null to null
                    val qr = withContext(Dispatchers.Default) { decodeQrFromBitmap(bmp) }
                    val b64 = withContext(Dispatchers.Default) {
                        val out = ByteArrayOutputStream()
                        if (bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)) {
                            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        } else null
                    }
                    b64 to qr
                }
            }.getOrDefault(null to null)

            if (jpegB64 == null) {
                errorText = "图片读取失败，请稍后重试。"
                ocrFallbackAllowed = true
                loading = false
                return@LaunchedEffect
            }

            val remoteOcr = runCatching {
                callFeature(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "ocr_image")
                        .put(
                            "params",
                            JSONObject()
                                .put("image_base64", jpegB64)
                                .put("thread", threadID)
                                .put("server_id", serverID.orEmpty()),
                        ),
                )
            }.getOrNull()

            val inner = remoteOcr?.optJSONObject("result") ?: remoteOcr?.optJSONObject("data") ?: remoteOcr
            val lines = buildList {
                val direct = inner?.optString("text")
                    ?.ifBlank { inner.optString("ocrText") }
                    ?.ifBlank { inner.optString("recognizedText") }
                    .orEmpty()
                if (direct.isNotBlank()) add(direct)
                val blocks = inner?.optJSONArray("lines") ?: inner?.optJSONArray("blocks")
                if (blocks != null) {
                    for (i in 0 until blocks.length()) {
                        val item = blocks.opt(i)
                        val line = when (item) {
                            is String -> item
                            is JSONObject -> item.optString("text")
                            else -> ""
                        }
                        if (line.isNotBlank()) add(line)
                    }
                }
                if (!localQr.isNullOrBlank()) {
                    add("【二维码/条码内容】\n$localQr")
                }
            }.distinct()

            if (lines.isNotEmpty()) {
                resultText = lines.joinToString("\n\n")
                ocrSourceLabel = "远端 ocr_image 识别"
                ocrFallbackAllowed = true
            } else {
                errorText = "未在图片中识别到文字或二维码内容。"
                ocrSourceLabel = null
                ocrFallbackAllowed = true
            }
            loading = false
            return@LaunchedEffect
        }

        val isRoom = threadID.endsWith("@chatroom") || threadID.endsWith("@im.chatroom")
        val feature: String
        val params: JSONObject
        if (isVoice) {
            feature = "voice_transcribe"
            val payload = voiceRow?.payloadObject() ?: JSONObject()
            val voiceObj = payload.optJSONObject("attachedVoice") ?: JSONObject()
            val voiceId = voiceObj.optString("clientMsgId")
                .ifBlank { voiceObj.optString("voiceId") }
                .ifBlank { serverID.orEmpty() }
            val sender = if (voiceRow?.outgoing == true) {
                ownAccount
            } else {
                payload.optString("groupSenderID").ifBlank { threadID }
            }
            val receiver = if (voiceRow?.outgoing == true) threadID else ownAccount
            params = JSONObject()
                .put("voice_id", voiceId)
                .put("new_msg_id", serverID?.toLongOrNull() ?: 0L)
                .put("from_user", sender)
                .put("to_user", receiver)
                .put("scene", if (isRoom) 2 else 1)
                .put("sample_rate", 24_000)
        } else {
            feature = "translate_text"
            params = JSONObject()
                .put("text", sourceText)
                .put("target_lang", "zh_CN")
                .put("scene", if (isRoom) 2 else 1)
                .also { p -> if (isRoom) p.put("chat_room_id", threadID) }
        }
        runCatching {
            callFeature(
                JSONObject()
                    .put("action", "mobile_feature")
                    .put("feature", feature)
                    .put("params", params),
            )
        }.onSuccess { reply ->
            val inner = reply.optJSONObject("result") ?: reply
            val translated = if (isVoice) {
                inner.optString("voiceTranscript")
                    .ifBlank { inner.optString("text") }
            } else {
                inner.optString("translatedText")
                    .ifBlank { inner.optString("text") }
            }
            if (translated.isNotBlank()) {
                resultText = translated
            } else {
                val err = reply.optString("message")
                    .ifBlank { reply.optString("error") }
                errorText = if (err.isNotBlank()) {
                    "当前账号或协议暂不支持该功能（$err）。"
                } else {
                    "未返回识别结果。"
                }
            }
        }.onFailure {
            errorText = "请求失败，请检查网络连接。"
        }
        loading = false
    }

    PyDialog(
        onDismiss = onDismiss,
        title = when {
            isVoice -> "语音转文字"
            isOcr -> "提取图中文字 (OCR)"
            else -> "消息翻译"
        },
        size = PyDialogSize.Md,
        actions = {
            if (!resultText.isNullOrBlank()) {
                TextButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(resultText!!))
                        onDismiss()
                    },
                ) { Text("复制结果") }
            }
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    ) {
        if (sourceText.isNotBlank() && !isVoice && !isOcr) {
            Text("原文", style = type.caption, color = colors.secondaryText)
            Spacer(Modifier.height(4.dp))
            Text(sourceText, style = type.subheadline, color = colors.secondaryText)
            Spacer(Modifier.height(10.dp))
            PyRowDivider()
            Spacer(Modifier.height(10.dp))
        }
        when {
            loading -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        when {
                            isVoice -> "正在转换语音文字…"
                            isOcr -> "正在识别图片文字与二维码…"
                            else -> "正在翻译…"
                        },
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                }
            }
            errorText != null -> {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(PyIcons.warning, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(18.dp))
                        Text(errorText!!, style = type.body, color = colors.secondaryText)
                    }
                    if (isOcr && ocrFallbackAllowed) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!useRemoteOcr) {
                                PyPrimaryButton(
                                    text = "改用远端识别",
                                    onClick = {
                                        useRemoteOcr = true
                                        ocrFallbackAllowed = false
                                        ocrAttempt++
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "重试本地识别",
                                    onClick = { ocrAttempt++ },
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                PyPrimaryButton(
                                    text = "重试远端识别",
                                    onClick = { ocrAttempt++ },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "重试本地离线识别",
                                    onClick = {
                                        useRemoteOcr = false
                                        ocrAttempt++
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
            else -> {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(resultText.orEmpty(), style = type.body, color = colors.primaryText)
                    if (isOcr && !ocrSourceLabel.isNullOrBlank()) {
                        Text(ocrSourceLabel!!, style = type.caption, color = colors.tertiaryText)
                    }
                }
            }
        }
    }
}

/**
 * 轻量级 Markdown 与行内公式（`$...$`）渲染器，与 iOS `RichTextMessageView` 对齐。
 * 当文本包含 Markdown 标记或公式时自动启用富文本排版，普通纯文本零额外开销。
 */
internal object RichMarkdownParser {
    private val markerRegex = Regex("(\\*\\*[^*]+\\*\\*|`[^`]+`|\\$[^$]+\\$|(?m)^#{1,3}\\s+|(?m)^```|(?m)^>\\s+)")

    fun hasRichSyntax(text: String): Boolean =
        text.length <= 16_384 && markerRegex.containsMatchIn(text)

    fun format(text: String, accentColor: Color, codeBg: Color): AnnotatedString = buildAnnotatedString {
        val lines = text.lines()
        var inCodeFence = false
        lines.forEachIndexed { idx, rawLine ->
            if (idx > 0) append('\n')
            val trimmed = rawLine.trimStart()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                return@forEachIndexed
            }
            if (inCodeFence) {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
                    append(rawLine)
                }
                return@forEachIndexed
            }
            when {
                trimmed.startsWith("### ") -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                    appendInline(trimmed.removePrefix("### "), accentColor, codeBg)
                }
                trimmed.startsWith("## ") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInline(trimmed.removePrefix("## "), accentColor, codeBg)
                }
                trimmed.startsWith("# ") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    appendInline(trimmed.removePrefix("# "), accentColor, codeBg)
                }
                trimmed.startsWith("> ") -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append("▏")
                    appendInline(trimmed.removePrefix("> "), accentColor, codeBg)
                }
                else -> appendInline(rawLine, accentColor, codeBg)
            }
        }
    }

    private fun AnnotatedString.Builder.appendInline(line: String, accentColor: Color, codeBg: Color) {
        var i = 0
        while (i < line.length) {
            when {
                line.startsWith("**", i) -> {
                    val end = line.indexOf("**", i + 2)
                    if (end > i + 2) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(line.substring(i + 2, end))
                        }
                        i = end + 2
                        continue
                    }
                }
                line[i] == '`' -> {
                    val end = line.indexOf('`', i + 1)
                    if (end > i + 1) {
                        withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBg)) {
                            append(line.substring(i + 1, end))
                        }
                        i = end + 1
                        continue
                    }
                }
                line[i] == '$' -> {
                    val end = line.indexOf('$', i + 1)
                    if (end > i + 1) {
                        val expr = prettifyLatex(line.substring(i + 1, end))
                        withStyle(SpanStyle(fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic, color = accentColor)) {
                            append(expr)
                        }
                        i = end + 1
                        continue
                    }
                }
            }
            append(line[i])
            i++
        }
    }

    private fun prettifyLatex(raw: String): String = raw
        .replace("\\times", "×")
        .replace("\\div", "÷")
        .replace("\\pm", "±")
        .replace("\\leq", "≤")
        .replace("\\geq", "≥")
        .replace("\\neq", "≠")
        .replace("\\approx", "≈")
        .replace("\\infty", "∞")
        .replace("\\pi", "π")
        .replace("\\alpha", "α")
        .replace("\\beta", "β")
        .replace("\\theta", "θ")
        .replace("\\sum", "∑")
        .replace("\\sqrt", "√")
        .replace("\\rightarrow", "→")
}
