package dev.agentwechat.litetalk.chat

import android.Manifest
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import dev.agentwechat.litetalk.native.UploadPushNative
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import dev.agentwechat.litetalk.pyui.tokenWhite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class ComposerPanelMode { NONE, PLUS_TRAY, VOICE, STICKERS }

private data class TrayAction(
    val id: String,
    val label: String,
    val icon: ImageVector,
)

/**
 * 聊天输入框下方可扩展面板：
 * - `+` 附件托盘（照片 / 原图 / 视频 / 文件 / 链接卡片 / 音乐卡片 / 名片 / 群接龙 / 拍一拍 / 制作表情）
 * - 语音录制面板（16 kHz PCM -> `xm_session_send_voice`）
 * - 表情包面板（内置表情 + 云端收藏 `sticker_library` + 表情商店包）
 */
@Composable
internal fun ChatComposerTray(
    mode: ComposerPanelMode,
    threadID: String,
    richHost: ChatRichSendHost,
    pendingQuote: QuoteTarget?,
    onClearQuote: () -> Unit,
    onClosePanel: () -> Unit,
    onNotice: (String) -> Unit,
    onStartAudioCall: (() -> Unit)? = null,
    onStartVideoCall: (() -> Unit)? = null,
) {
    if (mode == ComposerPanelMode.NONE) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val isGroup = threadID.endsWith("@chatroom")

    var busyLabel by remember { mutableStateOf<String?>(null) }
    var keepOriginalImage by remember { mutableStateOf(false) }
    var keepOriginalVideo by remember { mutableStateOf(false) }
    var saveStickerToCloud by remember { mutableStateOf(false) }
    var showLinkDialog by remember { mutableStateOf(false) }
    var showMusicDialog by remember { mutableStateOf(false) }
    var showContactCardDialog by remember { mutableStateOf(false) }
    var showGroupNoteDialog by remember { mutableStateOf(false) }
    var showPatDialog by remember { mutableStateOf(false) }
    var showLocationDialog by remember { mutableStateOf(false) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val picked = uris.take(9)
        scope.launch {
            var sentCount = 0
            var lastNotice = ""
            try {
                picked.forEachIndexed { idx, uri ->
                    val prefix = if (keepOriginalImage) "原图" else "图片"
                    busyLabel = if (picked.size == 1) {
                        "正在发送$prefix…"
                    } else {
                        "正在发送$prefix (${idx + 1}/${picked.size})…"
                    }
                    val prepared = ChatMediaPreparer.prepareImage(context, uri, keepOriginalImage)
                    if (prepared == null) {
                        lastNotice = "无法读取第 ${idx + 1} 张图片。"
                    } else {
                        val quoteForThis = if (idx == 0) pendingQuote else null
                        val reply = if (keepOriginalImage && prepared.originalTempFile != null && prepared.originalSha256 != null) {
                            try {
                                richHost.sendOriginalPicture(
                                    threadID,
                                    prepared.jpeg,
                                    prepared.originalTempFile,
                                    prepared.originalByteCount,
                                    prepared.originalSha256,
                                    quoteForThis,
                                )
                            } finally {
                                prepared.originalTempFile.delete()
                            }
                        } else {
                            richHost.sendPicture(threadID, prepared.jpeg, quoteForThis)
                        }
                        if (idx == 0) onClearQuote()
                        lastNotice = describeUploadReply(reply, prefix)
                        if (reply.optString("kind") == "accepted" || reply.optString("error").isBlank()) {
                            sentCount++
                        }
                    }
                }
                if (picked.size > 1) {
                    onNotice("已批量发送 $sentCount / ${picked.size} 张图片。")
                } else if (lastNotice.isNotBlank()) {
                    onNotice(lastNotice)
                }
            } catch (_: Throwable) {
                onNotice("图片发送未确认，请检查网络连接。")
            } finally {
                busyLabel = null
            }
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val useOriginal = keepOriginalVideo && richHost.sendOriginalVideo != null
            busyLabel = if (useOriginal) "正在发送原画视频…" else "正在压缩并发送视频…"
            try {
                val prepared = ChatMediaPreparer.prepareVideo(context, uri, keepOriginal = useOriginal)
                if (prepared == null) {
                    onNotice(if (useOriginal) "无法读取视频，或视频超过 100 MB 限制。" else "无法读取视频，或视频超过 24 MB 限制。")
                } else {
                    val reply = if (useOriginal && prepared.originalTempFile != null && prepared.originalSha256 != null) {
                        try {
                            richHost.sendOriginalVideo.invoke(
                                threadID,
                                prepared.movieBytes,
                                prepared.posterJpeg,
                                prepared.durationSeconds,
                                prepared.displayName,
                                prepared.originalTempFile,
                                prepared.originalByteCount,
                                prepared.originalSha256,
                            )
                        } finally {
                            prepared.originalTempFile.delete()
                        }
                    } else {
                        richHost.sendVideo(threadID, prepared.movieBytes, prepared.posterJpeg, prepared.durationSeconds)
                    }
                    onNotice(describeUploadReply(reply, if (useOriginal) "原画视频" else "视频"))
                }
            } catch (_: Throwable) {
                onNotice("视频发送未确认，请稍后重试。")
            } finally {
                busyLabel = null
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyLabel = "正在上传文件…"
            try {
                val prepared = ChatMediaPreparer.prepareFile(context, uri)
                if (prepared == null) {
                    onNotice("无法读取所选文件，或文件超过 100 MB。")
                } else {
                    try {
                        val reply = richHost.sendFile(
                            threadID,
                            prepared.displayName,
                            prepared.tempFile,
                            prepared.byteCount,
                            prepared.sha256,
                        )
                        onNotice(describeUploadReply(reply, "文件「${prepared.displayName}」"))
                    } finally {
                        prepared.tempFile.delete()
                    }
                }
            } catch (_: Throwable) {
                onNotice("文件发送未确认，请稍后重试。")
            } finally {
                busyLabel = null
            }
        }
    }

    val stickerMakerPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saveOnly = saveStickerToCloud && richHost.savePreparedSticker != null
            busyLabel = if (saveOnly) "正在制作并收藏表情…" else "正在制作并发送表情…"
            try {
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }
                if (raw == null || raw.isEmpty()) {
                    onNotice("无法读取所选图片。")
                } else {
                    val preparedGif = withContext(Dispatchers.IO) {
                        val opts = JSONObject().put("max_edge", 240).toString().toByteArray(Charsets.UTF_8)
                        UploadPushNative.makeSticker(opts, raw) ?: if (UploadPushNative.stickerCanSend(raw)) raw else null
                    }
                    if (preparedGif == null) {
                        onNotice("该图片无法转换为可发送的微信表情。")
                    } else if (saveOnly) {
                        val reply = richHost.savePreparedSticker.invoke(preparedGif)
                        onNotice(describeUploadReply(reply, "收藏表情"))
                    } else {
                        val reply = richHost.sendSticker(threadID, preparedGif)
                        onNotice(describeUploadReply(reply, "自定义表情"))
                    }
                }
            } catch (_: Throwable) {
                onNotice(if (saveOnly) "收藏表情失败。" else "表情发送失败。")
            } finally {
                busyLabel = null
                saveStickerToCloud = false
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.groupedBackground,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            PyRowDivider()
            if (busyLabel != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(busyLabel!!, style = type.footnote, color = colors.secondaryText)
                }
            }

            when (mode) {
                ComposerPanelMode.PLUS_TRAY -> {
                    val actions = buildList {
                        add(TrayAction("photo", "相册图片", PyIcons.image))
                        add(TrayAction("original_photo", "发送原图", PyIcons.camera))
                        add(TrayAction("video", "视频", PyIcons.video))
                        if (richHost.sendOriginalVideo != null) add(TrayAction("original_video", "原画视频", PyIcons.finder))
                        add(TrayAction("file", "文件", PyIcons.attachFile))
                        add(TrayAction("location", "位置", PyIcons.location))
                        add(TrayAction("link", "链接卡片", PyIcons.link))
                        add(TrayAction("music", "音乐卡片", PyIcons.music))
                        add(TrayAction("contact", "联系人名片", PyIcons.contacts))
                        if (isGroup) add(TrayAction("group_note", "群接龙", PyIcons.checklist))
                        add(TrayAction("pat", "拍一拍", PyIcons.thumbUp))
                        add(TrayAction("make_sticker", "制作表情", PyIcons.emoji))
                        if (onStartAudioCall != null) add(TrayAction("voice_call", "语音通话", PyIcons.call))
                        if (onStartVideoCall != null) add(TrayAction("video_call", "视频通话", PyIcons.finder))
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 230.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(actions, key = { it.id }) { action ->
                            Column(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(enabled = busyLabel == null) {
                                        when (action.id) {
                                            "photo" -> {
                                                keepOriginalImage = false
                                                imagePicker.launch("image/*")
                                            }
                                            "original_photo" -> {
                                                keepOriginalImage = true
                                                imagePicker.launch("image/*")
                                            }
                                            "video" -> {
                                                keepOriginalVideo = false
                                                videoPicker.launch("video/*")
                                            }
                                            "original_video" -> {
                                                keepOriginalVideo = true
                                                videoPicker.launch("video/*")
                                            }
                                            "file" -> filePicker.launch(arrayOf("*/*"))
                                            "location" -> showLocationDialog = true
                                            "link" -> showLinkDialog = true
                                            "music" -> showMusicDialog = true
                                            "contact" -> showContactCardDialog = true
                                            "group_note" -> showGroupNoteDialog = true
                                            "pat" -> showPatDialog = true
                                            "make_sticker" -> {
                                                saveStickerToCloud = false
                                                stickerMakerPicker.launch("image/*")
                                            }
                                            "voice_call" -> {
                                                onClosePanel()
                                                onStartAudioCall?.invoke()
                                            }
                                            "video_call" -> {
                                                onClosePanel()
                                                onStartVideoCall?.invoke()
                                            }
                                        }
                                    }
                                    .padding(vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(colors.cardBackground),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = action.icon,
                                        contentDescription = action.label,
                                        tint = colors.primaryText,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                                Text(
                                    text = action.label,
                                    style = type.caption,
                                    color = colors.secondaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                ComposerPanelMode.VOICE -> {
                    VoiceRecorderTray(
                        onSendPcm = { pcm ->
                            scope.launch {
                                busyLabel = "正在编码并发送语音…"
                                try {
                                    val reply = richHost.sendVoice(threadID, pcm)
                                    onNotice(describeUploadReply(reply, "语音消息"))
                                } catch (_: Throwable) {
                                    onNotice("语音发送未确认，请稍后重试。")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        onNotice = onNotice,
                    )
                }

                ComposerPanelMode.STICKERS -> {
                    StickerPickerTray(
                        richHost = richHost,
                        onSendSticker = { bytes ->
                            scope.launch {
                                busyLabel = "正在发送表情…"
                                try {
                                    val reply = richHost.sendSticker(threadID, bytes)
                                    onNotice(describeUploadReply(reply, "表情"))
                                } catch (_: Throwable) {
                                    onNotice("表情发送失败。")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                        onPickCustomSticker = {
                            saveStickerToCloud = false
                            stickerMakerPicker.launch("image/*")
                        },
                        onSaveCustomSticker = if (richHost.savePreparedSticker != null) {
                            {
                                saveStickerToCloud = true
                                stickerMakerPicker.launch("image/*")
                            }
                        } else null,
                        onNotice = onNotice,
                    )
                }

                ComposerPanelMode.NONE -> Unit
            }
        }
    }

    if (showLinkDialog) {
        LinkCardComposerDialog(
            onDismiss = { showLinkDialog = false },
            onSubmit = { title, url, summary ->
                showLinkDialog = false
                scope.launch {
                    busyLabel = "正在发送链接卡片…"
                    try {
                        val req = ChatMediaPreparer.sendShareRequest(
                            richHost.account, threadID, title, url, summary, null,
                        )
                        val reply = richHost.callFeature(req)
                        onNotice(describeUploadReply(reply, "链接卡片"))
                    } catch (_: Throwable) {
                        onNotice("链接卡片发送失败。")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        )
    }

    if (showMusicDialog) {
        MusicCardComposerDialog(
            onDismiss = { showMusicDialog = false },
            onSubmit = { title, singer, url, streamUrl ->
                showMusicDialog = false
                scope.launch {
                    busyLabel = "正在发送音乐卡片…"
                    try {
                        val req = ChatMediaPreparer.sendMusicCardRequest(
                            richHost.account, threadID, title, singer, url, streamUrl, null,
                        )
                        val reply = richHost.callFeature(req)
                        onNotice(describeUploadReply(reply, "音乐卡片"))
                    } catch (_: Throwable) {
                        onNotice("音乐卡片发送失败。")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        )
    }

    if (showContactCardDialog) {
        ContactCardPickerDialog(
            contacts = richHost.knownContacts(),
            onDismiss = { showContactCardDialog = false },
            onSelect = { username, nickname ->
                showContactCardDialog = false
                scope.launch {
                    busyLabel = "正在发送联系人名片…"
                    try {
                        val req = ChatMediaPreparer.sendContactCardRequest(threadID, username, nickname)
                        val reply = richHost.callFeature(req)
                        onNotice(describeUploadReply(reply, "名片"))
                    } catch (_: Throwable) {
                        onNotice("名片发送失败。")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        )
    }

    if (showGroupNoteDialog) {
        GroupNoteComposerDialog(
            ownAccount = richHost.account,
            onDismiss = { showGroupNoteDialog = false },
            onSubmit = { title, entries ->
                showGroupNoteDialog = false
                scope.launch {
                    busyLabel = "正在发布群接龙…"
                    try {
                        val req = ChatMediaPreparer.sendGroupNoteRequest(threadID, title, entries)
                        val reply = richHost.callFeature(req)
                        onNotice(describeUploadReply(reply, "群接龙"))
                    } catch (_: Throwable) {
                        onNotice("群接龙发送失败。")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        )
    }

    if (showPatDialog) {
        val candidates = if (isGroup) {
            richHost.groupMembers(threadID).ifEmpty { listOf(richHost.account to "自己") }
        } else {
            listOf(threadID to "对方", richHost.account to "自己")
        }
        PatTargetDialog(
            targets = candidates,
            onDismiss = { showPatDialog = false },
            onPat = { targetUser ->
                showPatDialog = false
                scope.launch {
                    try {
                        val reply = richHost.callFeature(ChatMediaPreparer.sendPatRequest(threadID, targetUser))
                        onNotice(describeUploadReply(reply, "拍一拍"))
                    } catch (_: Throwable) {
                        onNotice("拍一拍发送失败。")
                    }
                }
            },
        )
    }

    if (showLocationDialog) {
        LocationPickerDialog(
            callFeature = richHost.callFeature,
            recipientForLiveShare = threadID,
            onDismiss = { showLocationDialog = false },
            onConfirm = { picked ->
                showLocationDialog = false
                scope.launch {
                    busyLabel = "正在发送位置…"
                    try {
                        val params = JSONObject()
                            .put("recipient", threadID)
                            .put("latitude", picked.latitude)
                            .put("longitude", picked.longitude)
                            .put("scale", 15)
                            .put("name", picked.name)
                            .put("address", picked.address)
                            .put("operation_id", java.util.UUID.randomUUID().toString())
                        if (!picked.poiId.isNullOrBlank()) params.put("poi_id", picked.poiId)
                        val reply = richHost.callFeature(
                            JSONObject()
                                .put("action", "mobile_feature")
                                .put("feature", "send_location")
                                .put("params", params),
                        )
                        onNotice(describeUploadReply(reply, "位置「${picked.name}」"))
                    } catch (_: Throwable) {
                        onNotice("位置发送失败。")
                    } finally {
                        busyLabel = null
                    }
                }
            },
        )
    }
}

@Composable
private fun VoiceRecorderTray(
    onSendPcm: (ByteArray) -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val cancelThresholdPx = with(density) { 64.dp.toPx() }
    val recorder = remember(context) { VoicePcmRecorder(context) }
    var recording by remember { mutableStateOf(false) }
    var slideCancelling by remember { mutableStateOf(false) }
    var tapMode by remember { mutableStateOf(false) }
    var elapsedSeconds by remember { mutableStateOf(0) }
    var amplitude by remember { mutableFloatStateOf(0.15f) }
    val bars = remember { mutableStateListOf(0.2f, 0.3f, 0.25f, 0.4f, 0.35f, 0.4f, 0.25f, 0.3f, 0.2f) }

    DisposableEffect(recorder) {
        onDispose { recorder.stopAndDiscard() }
    }

    fun startRecordingSession(): Boolean {
        elapsedSeconds = 0
        slideCancelling = false
        val ok = recorder.start(
            scope = scope,
            onElapsedSeconds = { elapsedSeconds = it },
            onLimitReached = {
                recording = false
                slideCancelling = false
                recorder.stopAndTakePcm()?.let(onSendPcm)
            },
            onAmplitude = { level ->
                amplitude = level
                if (bars.isNotEmpty()) {
                    bars.removeAt(0)
                    bars.add(level)
                }
            },
        )
        recording = ok
        if (!ok) onNotice("麦克风初始化失败。")
        return ok
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            onNotice("已获得麦克风权限，请按住说话。")
        } else {
            onNotice("需要麦克风权限才能录制语音消息。")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (recording) {
            Row(
                modifier = Modifier.height(34.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                bars.forEach { level ->
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .height((8 + (level * 24f)).dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (slideCancelling) colors.destructive else colors.accent),
                    )
                }
            }
            Text(
                text = if (slideCancelling) {
                    "松开手指，取消发送"
                } else {
                    "正在录音 ${elapsedSeconds}s / 60s · 上滑取消"
                },
                style = type.subheadline,
                color = if (slideCancelling) colors.destructive else colors.accent,
                fontWeight = FontWeight.Medium,
            )
        } else {
            Text(
                text = if (tapMode) "点击下方按钮开始/结束录音" else "按住下方按钮说话，上滑取消发送",
                style = type.footnote,
                color = colors.secondaryText,
            )
        }

        if (!tapMode) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(RoundedCornerShape(26.dp))
                    .background(
                        when {
                            recording && slideCancelling -> colors.destructive
                            recording -> colors.accent.copy(alpha = 0.85f)
                            else -> colors.cardBackground
                        },
                    )
                    .pointerInput(recorder) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (!recorder.hasPermission()) {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                return@awaitEachGesture
                            }
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (!startRecordingSession()) return@awaitEachGesture
                            var totalDy = 0f
                            var cancelled = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                                if (change == null || !change.pressed) {
                                    break
                                }
                                totalDy += change.position.y - change.previousPosition.y
                                val shouldCancel = totalDy < -cancelThresholdPx
                                if (shouldCancel != cancelled) {
                                    cancelled = shouldCancel
                                    slideCancelling = shouldCancel
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                change.consume()
                            }
                            if (recording) {
                                recording = false
                                slideCancelling = false
                                if (cancelled) {
                                    recorder.stopAndDiscard()
                                    onNotice("已取消语音录制。")
                                } else {
                                    val pcm = recorder.stopAndTakePcm()
                                    if (pcm == null) {
                                        onNotice("说话时间太短，未发送。")
                                    } else {
                                        onSendPcm(pcm)
                                    }
                                }
                                elapsedSeconds = 0
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = if (recording && slideCancelling) PyIcons.close else PyIcons.voice,
                        contentDescription = null,
                        tint = when {
                            recording && slideCancelling -> colors.tokenWhite
                            recording -> colors.accentContentColor()
                            else -> colors.primaryText
                        },
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = when {
                            recording && slideCancelling -> "松开取消"
                            recording -> "松开发送"
                            else -> "按住 说话"
                        },
                        style = type.headline,
                        color = when {
                            recording && slideCancelling -> colors.tokenWhite
                            recording -> colors.accentContentColor()
                            else -> colors.primaryText
                        },
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (recording) {
                    PySecondaryButton(
                        text = "取消",
                        onClick = {
                            recorder.stopAndDiscard()
                            recording = false
                            elapsedSeconds = 0
                        },
                        modifier = Modifier.weight(1f),
                    )
                    PyPrimaryButton(
                        text = "停止并发送",
                        onClick = {
                            recording = false
                            val pcm = recorder.stopAndTakePcm()
                            elapsedSeconds = 0
                            if (pcm == null) onNotice("录音时间太短，未发送。") else onSendPcm(pcm)
                        },
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    PyPrimaryButton(
                        text = "开始录音",
                        onClick = {
                            if (recorder.hasPermission()) startRecordingSession()
                            else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        TextButton(
            onClick = {
                if (recording) {
                    recorder.stopAndDiscard()
                    recording = false
                    slideCancelling = false
                    elapsedSeconds = 0
                }
                tapMode = !tapMode
            },
        ) {
            Text(
                text = if (tapMode) "切回「按住说话」" else "切换为点击录音（无障碍）",
                style = type.caption,
                color = colors.secondaryText,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerPickerTray(
    richHost: ChatRichSendHost,
    onSendSticker: (ByteArray) -> Unit,
    onPickCustomSticker: () -> Unit,
    onSaveCustomSticker: (() -> Unit)? = null,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    var selectedTab by remember { mutableStateOf(0) } // 0=内置, 1=收藏, 2=商店
    var savedIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var packs by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var manageSaved by remember { mutableStateOf(false) }
    var managingStickerId by remember { mutableStateOf<String?>(null) }
    var mutatingSaved by remember { mutableStateOf(false) }

    val savedBytesCache = remember { mutableStateMapOf<String, ByteArray>() }
    val savedBitmapCache = remember { mutableStateMapOf<String, ImageBitmap>() }
    val savedFailedIds = remember { mutableStateMapOf<String, Boolean>() }

    fun parseSavedList(reply: JSONObject): List<String> {
        val items = reply.optJSONArray("saved") ?: reply.optJSONArray("items") ?: org.json.JSONArray()
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i)
                val id = obj?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: items.optString(i).takeIf { it.isNotBlank() }
                if (id != null) add(id)
            }
        }
    }

    fun mutateSavedSticker(command: String, stickerId: String) {
        if (mutatingSaved) return
        scope.launch {
            mutatingSaved = true
            runCatching {
                val expected = org.json.JSONArray().apply { savedIds.forEach { put(it) } }
                val query = JSONObject()
                    .put("command", command)
                    .put("operation", UUID.randomUUID().toString().replace("-", ""))
                    .put("id", stickerId)
                    .put("expected_order", expected)
                richHost.callFeature(
                    JSONObject()
                        .put("action", "sticker_library")
                        .put("query", query),
                )
            }.onSuccess { reply ->
                val status = reply.optString("status")
                val projected = parseSavedList(reply)
                if (projected.isNotEmpty() || reply.has("saved") || reply.has("items")) {
                    savedIds = projected
                } else if (status != "not_submitted" && reply.optString("kind") != "error") {
                    savedIds = when (command) {
                        "remove_saved" -> savedIds.filterNot { it == stickerId }
                        "move_saved" -> listOf(stickerId) + savedIds.filterNot { it == stickerId }
                        else -> savedIds
                    }
                }
                if (command == "remove_saved" && status != "not_submitted" && reply.optString("kind") != "error") {
                    savedBytesCache.remove(stickerId)
                    savedBitmapCache.remove(stickerId)
                    savedFailedIds.remove(stickerId)
                    onNotice("已从收藏表情中移除。")
                } else if (command == "move_saved" && status != "not_submitted" && reply.optString("kind") != "error") {
                    onNotice("已将表情移到最前。")
                } else if (status == "not_submitted" || reply.optString("kind") == "error") {
                    onNotice("收藏列表已更新，请重试刚才的操作。")
                }
            }.onFailure {
                onNotice(it.message ?: "收藏表情更新失败。")
            }
            managingStickerId = null
            mutatingSaved = false
        }
    }

    val builtinStickers = remember {
        (0 until 12).mapNotNull { idx ->
            runCatching { UploadPushNative.builtinSticker(idx) }.getOrNull()?.let { bytes ->
                idx to bytes
            }
        }
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab != 1) manageSaved = false
        if (selectedTab == 1 && savedIds.isEmpty()) {
            loading = true
            runCatching {
                val reply = richHost.callFeature(
                    JSONObject()
                        .put("action", "sticker_library")
                        .put("query", JSONObject().put("command", "saved")),
                )
                parseSavedList(reply)
            }.onSuccess { savedIds = it }
            loading = false
        } else if (selectedTab == 2 && packs.isEmpty()) {
            loading = true
            runCatching {
                val reply = richHost.callFeature(
                    JSONObject()
                        .put("action", "sticker_library")
                        .put("query", JSONObject().put("command", "packs").put("added", false).put("more", false)),
                )
                val arr = reply.optJSONArray("packs") ?: org.json.JSONArray()
                buildList {
                    for (i in 0 until arr.length()) {
                        val p = arr.optJSONObject(i) ?: continue
                        val id = p.optString("id").ifBlank { p.optString("productId") }
                        val title = p.optString("name").ifBlank { p.optString("title", id) }
                        if (id.isNotBlank()) add(id to title)
                    }
                }
            }.onSuccess { packs = it }
            loading = false
        }
    }

    Column(modifier = Modifier.fillMaxWidth().height(230.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf("精选表情", "我的收藏", "表情商店").forEachIndexed { idx, label ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (selectedTab == idx) colors.accent.copy(alpha = 0.14f) else colors.cardBackground,
                    modifier = Modifier.clickable { selectedTab = idx },
                ) {
                    Text(
                        text = label,
                        style = type.footnote,
                        color = if (selectedTab == idx) colors.accent else colors.primaryText,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (selectedTab == 1 && savedIds.isNotEmpty()) {
                TextButton(onClick = { manageSaved = !manageSaved }) {
                    Text(if (manageSaved) "完成" else "管理", style = type.footnote, color = colors.accent)
                }
            }
            if (onSaveCustomSticker != null) {
                TextButton(onClick = onSaveCustomSticker) {
                    Text("收藏", style = type.footnote, color = colors.accent)
                }
            }
            TextButton(onClick = onPickCustomSticker) {
                Text("制作", style = type.footnote, color = colors.accent)
            }
        }
        PyRowDivider()

        when (selectedTab) {
            0 -> {
                if (builtinStickers.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text("暂无本地内置表情，可点击右上角「制作」导入图片。", style = type.footnote, color = colors.secondaryText)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(builtinStickers, key = { it.first }) { (idx, bytes) ->
                            val bmp = remember(idx) {
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.cardBackground)
                                    .clickable { onSendSticker(bytes) },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = "表情 $idx",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(54.dp),
                                    )
                                } else {
                                    Text("#$idx", style = type.caption, color = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                if (loading) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                } else if (savedIds.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text("云端收藏表情为空，点击「制作」可从相册添加。", style = type.footnote, color = colors.secondaryText)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(savedIds, key = { it }) { id ->
                            val cachedBitmap = savedBitmapCache[id]
                            val failed = savedFailedIds[id] == true
                            LaunchedEffect(id) {
                                if (cachedBitmap == null && !failed) {
                                    val result = withContext(Dispatchers.IO) {
                                        val (_, data) = runCatching {
                                            richHost.loadLibrarySticker(JSONObject().put("id", id))
                                        }.getOrElse { 1 to null }
                                        if (data == null || data.isEmpty()) {
                                            null
                                        } else {
                                            val previewBytes = runCatching {
                                                UploadPushNative.stickerStillPreview(data)
                                            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: data
                                            val img = BitmapFactory.decodeByteArray(
                                                previewBytes,
                                                0,
                                                previewBytes.size,
                                            )?.asImageBitmap()
                                            data to img
                                        }
                                    }
                                    if (result != null) {
                                        if (savedBytesCache.size >= 48) {
                                            savedBytesCache.keys.firstOrNull()?.let { savedBytesCache.remove(it) }
                                        }
                                        savedBytesCache[id] = result.first
                                        val img = result.second
                                        if (img != null) {
                                            savedBitmapCache[id] = img
                                        } else {
                                            savedFailedIds[id] = true
                                        }
                                    } else {
                                        savedFailedIds[id] = true
                                    }
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.cardBackground)
                                    .combinedClickable(
                                        onClick = {
                                            if (manageSaved) {
                                                managingStickerId = id
                                            } else {
                                                val cached = savedBytesCache[id]
                                                if (cached != null && cached.isNotEmpty()) {
                                                    onSendSticker(cached)
                                                } else {
                                                    scope.launch {
                                                        val (_, data) = richHost.loadLibrarySticker(
                                                            JSONObject().put("id", id),
                                                        )
                                                        if (data != null && data.isNotEmpty()) {
                                                            savedBytesCache[id] = data
                                                            onSendSticker(data)
                                                        } else {
                                                            onNotice("暂未获取到该收藏表情原图。")
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        onLongClick = { managingStickerId = id },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                when {
                                    cachedBitmap != null -> {
                                        Image(
                                            bitmap = cachedBitmap,
                                            contentDescription = "收藏表情",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.size(54.dp),
                                        )
                                    }
                                    failed -> {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Icon(
                                                imageVector = PyIcons.emoji,
                                                contentDescription = null,
                                                tint = colors.tertiaryText,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Text(
                                                text = id.take(6),
                                                style = type.caption,
                                                color = colors.tertiaryText,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                    else -> {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 1.5.dp,
                                            color = colors.tertiaryText,
                                        )
                                    }
                                }
                                if (manageSaved) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(4.dp)
                                            .size(16.dp)
                                            .clip(CircleShape)
                                            .background(colors.destructive),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = PyIcons.close,
                                            contentDescription = "管理表情",
                                            tint = colors.tokenWhite,
                                            modifier = Modifier.size(10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                if (loading) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    }
                } else if (packs.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text("暂无可浏览的表情商店专辑。", style = type.footnote, color = colors.secondaryText)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(packs, key = { it.first }) { (packId, title) ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cardBackground)
                                    .clickable {
                                        scope.launch {
                                            val reply = richHost.callFeature(
                                                JSONObject()
                                                    .put("action", "sticker_library")
                                                    .put("query", JSONObject().put("command", "detail").put("pack", packId)),
                                            )
                                            onNotice(reply.optString("title").ifBlank { "已加载专辑「$title」详情。" })
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(PyIcons.emoji, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(title, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (richHost.downloadStickerPack != null) {
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                onNotice("正在下载表情专辑「$title」…")
                                                val archive = runCatching { richHost.downloadStickerPack.invoke(packId) }.getOrNull()
                                                onNotice(
                                                    if (archive != null && archive.isNotEmpty()) {
                                                        "已下载表情专辑「$title」（${archive.size / 1024} KB）。"
                                                    } else {
                                                        "下载表情专辑「$title」失败。"
                                                    },
                                                )
                                            }
                                        },
                                    ) {
                                        Text("下载", style = type.caption, color = colors.accent)
                                    }
                                } else {
                                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    managingStickerId?.let { targetId ->
        val previewBmp = savedBitmapCache[targetId]
        PyDialog(
            title = "管理收藏表情",
            onDismiss = { if (!mutatingSaved) managingStickerId = null },
            size = PyDialogSize.Sm,
            actions = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PyPrimaryButton(
                        text = if (mutatingSaved) "处理中…" else "移到最前",
                        enabled = !mutatingSaved,
                        onClick = { mutateSavedSticker("move_saved", targetId) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PySecondaryButton(
                        text = "从收藏移除",
                        enabled = !mutatingSaved,
                        onClick = { mutateSavedSticker("remove_saved", targetId) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PySecondaryButton(
                        text = "取消",
                        enabled = !mutatingSaved,
                        onClick = { managingStickerId = null },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (previewBmp != null) {
                    Image(
                        bitmap = previewBmp,
                        contentDescription = "收藏表情预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(84.dp),
                    )
                }
                Text(
                    text = "可将此收藏表情置顶或从云端收藏列表中移除。",
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
        }
    }
}

@Composable
private fun LinkCardComposerDialog(
    onDismiss: () -> Unit,
    onSubmit: (title: String, url: String, summary: String) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    var summary by remember { mutableStateOf("") }
    val valid = title.trim().isNotEmpty() && (url.trim().startsWith("https://") || url.trim().startsWith("http://"))

    PyDialog(
        onDismiss = onDismiss,
        title = "发送链接卡片",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(title, url, summary) }, enabled = valid) { Text("发送") }
        },
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(120) },
            label = { Text("标题") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.take(1024) },
            label = { Text("链接地址（http/https）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = summary,
            onValueChange = { summary = it.take(240) },
            label = { Text("摘要（可选）") },
            maxLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun MusicCardComposerDialog(
    onDismiss: () -> Unit,
    onSubmit: (title: String, singer: String, url: String, streamUrl: String) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var singer by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    var streamUrl by remember { mutableStateOf("") }
    val valid = title.trim().isNotEmpty() && (url.trim().startsWith("https://") || url.trim().startsWith("http://"))

    PyDialog(
        onDismiss = onDismiss,
        title = "发送音乐卡片",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(title, singer, url, streamUrl) }, enabled = valid) { Text("发送") }
        },
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(120) },
            label = { Text("歌曲名称") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = singer,
            onValueChange = { singer = it.take(80) },
            label = { Text("歌手（可选）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.take(1024) },
            label = { Text("歌曲网页链接") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = streamUrl,
            onValueChange = { streamUrl = it.take(1024) },
            label = { Text("音频直链（可选）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ContactCardPickerDialog(
    contacts: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onSelect: (username: String, nickname: String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    val filtered = remember(contacts, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) contacts else contacts.filter { (id, name) ->
            id.lowercase().contains(q) || name.lowercase().contains(q)
        }
    }

    PyDialog(
        onDismiss = onDismiss,
        title = "选择要发送的名片",
        size = PyDialogSize.Md,
        actions = { TextButton(onClick = onDismiss) { Text("关闭") } },
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索联系人") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        if (filtered.isEmpty()) {
            Text("暂无可推荐的联系人。", style = type.footnote, color = colors.secondaryText)
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                items(filtered.take(80), key = { it.first }) { (id, name) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(id, name) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PyAvatar(id = id, label = name, size = 34.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(name, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (name != id) Text(id, style = type.caption, color = colors.secondaryText, maxLines = 1)
                        }
                    }
                    PyRowDivider()
                }
            }
        }
    }
}

@Composable
private fun GroupNoteComposerDialog(
    ownAccount: String,
    onDismiss: () -> Unit,
    onSubmit: (title: String, entries: List<Triple<String, String, String>>) -> Unit,
) {
    var title by remember { mutableStateOf("#接龙 ") }
    val entries = remember { mutableStateListOf("") }
    val valid = title.trim().isNotEmpty() && entries.any { it.trim().isNotEmpty() }

    PyDialog(
        onDismiss = onDismiss,
        title = "发起群接龙",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                onClick = {
                    val now = (System.currentTimeMillis() / 1000L).toString()
                    val cleaned = entries.map { it.trim() }.filter { it.isNotEmpty() }
                        .map { Triple(it, ownAccount, now) }
                    onSubmit(title.trim(), cleaned)
                },
                enabled = valid,
            ) { Text("发送") }
        },
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(200) },
            label = { Text("接龙主题") },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        entries.forEachIndexed { idx, value ->
            OutlinedTextField(
                value = value,
                onValueChange = { entries[idx] = it.take(160) },
                label = { Text("第 ${idx + 1} 项") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            )
        }
        TextButton(onClick = { if (entries.size < 20) entries.add("") }) {
            Text("+ 添加一项")
        }
    }
}

@Composable
private fun PatTargetDialog(
    targets: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onPat: (String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyDialog(
        onDismiss = onDismiss,
        title = "拍一拍",
        subtitle = "选择要轻拍的成员",
        size = PyDialogSize.Sm,
        actions = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) {
        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
            items(targets.take(60), key = { it.first }) { (id, name) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPat(id) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PyAvatar(id = id, label = name, size = 32.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(name, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PyRowDivider()
            }
        }
    }
}

/** 群聊 `@` 成员选择器（含 `@所有人`）。 */
@Composable
internal fun GroupMentionPickerDialog(
    members: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onMentionEveryone: () -> Unit,
    onMentionMember: (username: String, displayName: String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    val filtered = remember(members, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) members else members.filter { (id, name) ->
            id.lowercase().contains(q) || name.lowercase().contains(q)
        }
    }

    PyDialog(
        onDismiss = onDismiss,
        title = "选择提醒的人",
        size = PyDialogSize.Md,
        actions = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索群成员") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { onMentionEveryone() }
                .padding(vertical = 10.dp, horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(PyIcons.contacts, contentDescription = null, tint = colors.accent, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(10.dp))
            Text("所有人", style = type.body, color = colors.accent)
        }
        PyRowDivider()
        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp)) {
            items(filtered.take(100), key = { it.first }) { (id, name) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onMentionMember(id, name) }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PyAvatar(id = id, label = name, size = 32.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(name, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                PyRowDivider()
            }
        }
    }
}

private fun describeUploadReply(reply: JSONObject, label: String): String {
    val kind = reply.optString("kind")
    val status = reply.optString("status")
    val error = reply.optString("error")
    return when {
        kind.contains("accepted") || status == "accepted" || status == "ok" -> "${label}已发送。"
        kind.contains("needs_review") || status == "needs_review" -> "${label}已提交，结果待确认，请勿重复发送。"
        error.isNotBlank() -> "${label}发送失败（$error）。"
        kind.contains("rejected") || kind.contains("not_submitted") -> "${label}未能发送。"
        else -> "${label}已处理。"
    }
}
