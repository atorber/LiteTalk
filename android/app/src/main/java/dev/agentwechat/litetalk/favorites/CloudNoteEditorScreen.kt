package dev.agentwechat.litetalk.favorites

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.system.Os
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatMediaPreparer
import dev.agentwechat.litetalk.chat.ChatRequests
import dev.agentwechat.litetalk.chat.LocationPickerDialog
import dev.agentwechat.litetalk.chat.VoicePcmRecorder
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

internal enum class NoteBlockKind { PARAGRAPH, TODO, LINK, DIVIDER, IMAGE, VIDEO, FILE, VOICE, LOCATION }

internal data class StagedNoteFile(
    val file: File,
    val size: Long,
    val sha256: String,
)

internal data class NoteMediaAttachment(
    val wireMedia: String, // "image" | "video" | "file"
    val title: String,
    val format: String,
    val durationSeconds: Int,
    val main: StagedNoteFile,
    val thumb: StagedNoteFile? = null,
)

internal data class NoteDraftBlock(
    val id: Int,
    val kind: NoteBlockKind,
    val text: String = "",
    val checked: Boolean = false,
    val attachment: NoteMediaAttachment? = null,
)

/**
 * 微信云笔记富媒体块编辑器：
 * 支持段落、待办清单、链接、分割线，以及真实图片、视频、文件、录音、位置块，
 * 严格遵循 `favorite_notes.rs` (`verify_frozen` 0600 私有暂存文件 + SHA-256 + FD 顺序) 通过
 * `xm_session_favorite_upload` 上传。
 */
@Composable
internal fun CloudNoteEditorScreen(
    ownAccount: String,
    editingId: Long? = null,
    editingSequence: Long? = null,
    editingRevision: String? = null,
    initialText: String = "",
    uploadNotePlan: suspend (plan: JSONObject, operation: String, stagedFiles: List<File>) -> JSONObject,
    onSaved: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var nextId by remember { mutableStateOf(2) }
    val blocks = remember(initialText) {
        mutableStateListOf<NoteDraftBlock>().apply {
            if (initialText.isBlank()) {
                add(NoteDraftBlock(1, NoteBlockKind.PARAGRAPH, ""))
            } else {
                initialText.lines().forEachIndexed { idx, line ->
                    val trimmed = line.trimStart()
                    when {
                        trimmed.startsWith("[x] ") || trimmed.startsWith("[X] ") ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.TODO, trimmed.drop(4), checked = true))
                        trimmed.startsWith("[ ] ") ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.TODO, trimmed.drop(4), checked = false))
                        trimmed == "---" ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.DIVIDER, "---"))
                        else ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.PARAGRAPH, line))
                    }
                }
                nextId = size + 1
            }
        }
    }
    var saving by remember { mutableStateOf(false) }
    var stagingBusy by remember { mutableStateOf(false) }
    var showLocationPicker by remember { mutableStateOf(false) }
    var recordingVoice by remember { mutableStateOf(false) }
    var voiceSeconds by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }

    val voiceRecorder = remember(context) { VoicePcmRecorder(context) }
    DisposableEffect(Unit) {
        onDispose {
            voiceRecorder.stopAndDiscard()
            blocks.forEach { b ->
                b.attachment?.let { att ->
                    runCatching { att.main.file.delete() }
                    att.thumb?.let { runCatching { it.file.delete() } }
                }
            }
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            stagingBusy = true
            notice = null
            val prepared = ChatMediaPreparer.prepareImage(context, uri, keepOriginal = false)
            if (prepared == null) {
                notice = "无法读取所选图片。"
            } else {
                val att = withContext(Dispatchers.IO) { stageImageForNote(context, prepared.jpeg) }
                if (att != null) {
                    blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.IMAGE, text = att.title, attachment = att))
                } else {
                    notice = "图片暂存失败。"
                }
            }
            stagingBusy = false
        }
    }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            stagingBusy = true
            notice = null
            val prepared = ChatMediaPreparer.prepareVideo(context, uri, keepOriginal = false)
            if (prepared == null) {
                notice = "无法读取所选视频，或视频超过大小限制。"
            } else {
                val att = withContext(Dispatchers.IO) {
                    stageVideoForNote(
                        context = context,
                        mp4Bytes = prepared.movieBytes,
                        posterJpeg = prepared.posterJpeg,
                        title = prepared.displayName,
                        durationSeconds = prepared.durationSeconds.coerceAtLeast(1),
                    )
                }
                if (att != null) {
                    blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.VIDEO, text = att.title, attachment = att))
                } else {
                    notice = "视频暂存失败。"
                }
            }
            stagingBusy = false
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            stagingBusy = true
            notice = null
            val att = withContext(Dispatchers.IO) { stageDocumentForNote(context, uri) }
            if (att != null) {
                blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.FILE, text = att.title, attachment = att))
            } else {
                notice = "无法读取所选文件，或文件超过限制。"
            }
            stagingBusy = false
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            notice = "已获取麦克风权限，请再次点击「+ 录音」。"
        } else {
            notice = "需要麦克风权限才能录制笔记语音。"
        }
    }

    val hasContent = blocks.any {
        it.kind == NoteBlockKind.DIVIDER ||
            it.attachment != null ||
            it.text.trim().isNotEmpty()
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = if (editingId != null) "编辑云笔记" else "新建云笔记",
            onBack = onBack,
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            notice?.let { msg ->
                item {
                    PyNotice(
                        content = msg,
                        action = PyNoticeAction("知道了", onClick = { notice = null }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PySecondaryButton(
                            text = "+ 段落",
                            onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.PARAGRAPH)) },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = "+ 待办",
                            onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.TODO)) },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = "+ 链接",
                            onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.LINK, "https://")) },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = "+ 分割线",
                            onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.DIVIDER, "---")) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PySecondaryButton(
                            text = "+ 图片",
                            enabled = !stagingBusy && !saving,
                            onClick = { imagePicker.launch("image/*") },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = "+ 视频",
                            enabled = !stagingBusy && !saving,
                            onClick = { videoPicker.launch("video/*") },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = "+ 文件",
                            enabled = !stagingBusy && !saving,
                            onClick = { filePicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = if (recordingVoice) "完成(${voiceSeconds}s)" else "+ 录音",
                            enabled = !stagingBusy && !saving,
                            onClick = {
                                if (!recordingVoice) {
                                    if (!voiceRecorder.hasPermission()) {
                                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    } else {
                                        voiceSeconds = 0
                                        recordingVoice = voiceRecorder.start(
                                            scope = scope,
                                            onElapsedSeconds = { voiceSeconds = it },
                                            onLimitReached = {
                                                recordingVoice = false
                                                val pcm = voiceRecorder.stopAndTakePcm()
                                                if (pcm != null) {
                                                    scope.launch {
                                                        val att = withContext(Dispatchers.IO) {
                                                            stageWavVoiceForNote(context, pcm, voiceSeconds.coerceAtLeast(1))
                                                        }
                                                        if (att != null) {
                                                            blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.VOICE, text = att.title, attachment = att))
                                                        }
                                                    }
                                                }
                                            },
                                        )
                                    }
                                } else {
                                    recordingVoice = false
                                    val secs = voiceSeconds.coerceAtLeast(1)
                                    val pcm = voiceRecorder.stopAndTakePcm()
                                    if (pcm == null) {
                                        notice = "录音时间太短。"
                                    } else {
                                        scope.launch {
                                            stagingBusy = true
                                            val att = withContext(Dispatchers.IO) { stageWavVoiceForNote(context, pcm, secs) }
                                            if (att != null) {
                                                blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.VOICE, text = att.title, attachment = att))
                                            } else {
                                                notice = "语音暂存失败。"
                                            }
                                            stagingBusy = false
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    PySecondaryButton(
                        text = "+ 插入位置标记",
                        enabled = !stagingBusy && !saving,
                        onClick = { showLocationPicker = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            itemsIndexed(blocks, key = { _, b -> b.id }) { index, block ->
                PyGroupedCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (block.kind) {
                            NoteBlockKind.PARAGRAPH -> {
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(4000)) },
                                    label = { Text("段落 ${index + 1}") },
                                    minLines = 2,
                                    maxLines = 8,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.TODO -> {
                                Checkbox(
                                    checked = block.checked,
                                    onCheckedChange = { blocks[index] = block.copy(checked = it) },
                                )
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(400)) },
                                    label = { Text("待办事项") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.LINK -> {
                                Icon(PyIcons.link, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(1024)) },
                                    label = { Text("网页链接") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.DIVIDER -> {
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text("分割线", style = type.caption, color = colors.tertiaryText)
                                    Spacer(Modifier.height(4.dp))
                                    PyRowDivider()
                                }
                            }
                            NoteBlockKind.IMAGE, NoteBlockKind.VIDEO, NoteBlockKind.FILE, NoteBlockKind.VOICE -> {
                                val icon = when (block.kind) {
                                    NoteBlockKind.IMAGE -> PyIcons.image
                                    NoteBlockKind.VIDEO -> PyIcons.video
                                    NoteBlockKind.VOICE -> PyIcons.voice
                                    else -> PyIcons.attachFile
                                }
                                val kindLabel = when (block.kind) {
                                    NoteBlockKind.IMAGE -> "图片附件"
                                    NoteBlockKind.VIDEO -> "视频附件"
                                    NoteBlockKind.VOICE -> "语音附件"
                                    else -> "文件附件"
                                }
                                val sizeKb = ((block.attachment?.main?.size ?: 0L) / 1024L).coerceAtLeast(1L)
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.groupedBackground)
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(icon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(22.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = block.attachment?.title ?: block.text,
                                            style = type.subheadline,
                                            color = colors.primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "$kindLabel · ${sizeKb} KB",
                                            style = type.caption,
                                            color = colors.secondaryText,
                                        )
                                    }
                                }
                            }
                            NoteBlockKind.LOCATION -> {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(colors.groupedBackground)
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(PyIcons.location, contentDescription = null, tint = colors.destructive, modifier = Modifier.size(20.dp))
                                    Text(
                                        text = block.text,
                                        style = type.footnote,
                                        color = colors.primaryText,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        if (blocks.size > 1) {
                            IconButton(
                                onClick = {
                                    val removed = blocks.removeAt(index)
                                    removed.attachment?.let { att ->
                                        runCatching { att.main.file.delete() }
                                        att.thumb?.let { runCatching { it.file.delete() } }
                                    }
                                },
                            ) {
                                Icon(PyIcons.delete, contentDescription = "移除此块", tint = colors.secondaryText)
                            }
                        }
                    }
                }
            }

            item {
                PyPrimaryButton(
                    text = if (saving) "正在保存到微信收藏…" else "保存云笔记",
                    enabled = !saving && !stagingBusy && hasContent,
                    onClick = {
                        scope.launch {
                            saving = true
                            notice = null
                            val parts = JSONArray()
                            val stagedFiles = mutableListOf<File>()
                            blocks.forEach { b ->
                                val att = b.attachment
                                if (att != null) {
                                    val uploadObj = JSONObject()
                                        .put("kind", "upload")
                                        .put("media", att.wireMedia)
                                        .put("title", att.title)
                                        .put("format", att.format)
                                        .put("duration", att.durationSeconds)
                                        .put(
                                            "file",
                                            JSONObject()
                                                .put("size", att.main.size)
                                                .put("sha256", att.main.sha256),
                                        )
                                    stagedFiles.add(att.main.file)
                                    if (att.thumb != null) {
                                        uploadObj.put(
                                            "thumb",
                                            JSONObject()
                                                .put("size", att.thumb.size)
                                                .put("sha256", att.thumb.sha256),
                                        )
                                        stagedFiles.add(att.thumb.file)
                                    }
                                    parts.put(uploadObj)
                                } else {
                                    val textLine = when (b.kind) {
                                        NoteBlockKind.PARAGRAPH -> b.text
                                        NoteBlockKind.TODO -> (if (b.checked) "[x] " else "[ ] ") + b.text
                                        NoteBlockKind.LINK -> b.text
                                        NoteBlockKind.DIVIDER -> "---"
                                        NoteBlockKind.LOCATION -> b.text
                                        else -> ""
                                    }
                                    if (textLine.isNotEmpty()) {
                                        parts.put(JSONObject().put("kind", "text").put("text", textLine))
                                    }
                                }
                            }
                            val isEdit = editingId != null && editingSequence != null && !editingRevision.isNullOrBlank()
                            val plan = JSONObject()
                                .put("kind", if (isEdit) "edit" else "create")
                                .put("blocks", parts)
                            if (isEdit) {
                                plan.put(
                                    "version",
                                    JSONObject()
                                        .put("id", editingId)
                                        .put("sequence", editingSequence)
                                        .put("revision", editingRevision),
                                )
                            }
                            val op = ChatRequests.newFavoriteOperation()
                            runCatching { uploadNotePlan(plan, op, stagedFiles) }
                                .onSuccess { reply ->
                                    val outcome = reply.optJSONObject("cloudFavoriteWrite")?.optString("outcome").orEmpty()
                                    when (outcome) {
                                        "accepted", "saved", "ok" -> onSaved()
                                        "needs_review" -> notice = "笔记已提交，请下拉刷新收藏确认结果，不要重复提交。"
                                        else -> notice = reply.optString("error").ifBlank { "云笔记保存未成功（$outcome）。" }
                                    }
                                }
                                .onFailure { notice = "云笔记保存失败，请检查网络连接。" }
                            saving = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showLocationPicker) {
        LocationPickerDialog(
            onDismiss = { showLocationPicker = false },
            onConfirm = { loc ->
                showLocationPicker = false
                val coord = String.format(Locale.US, "%.5f, %.5f", loc.latitude, loc.longitude)
                val summary = buildString {
                    append("[位置] ")
                    append(loc.name)
                    if (loc.address.isNotBlank()) append(" · ").append(loc.address)
                    append(" (").append(coord).append(")")
                }
                blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.LOCATION, text = summary))
            },
        )
    }
}

private fun stagePrivateTempBytes(context: Context, prefix: String, ext: String, bytes: ByteArray): StagedNoteFile? {
    if (bytes.isEmpty()) return null
    val dir = File(context.cacheDir, "note_stage").apply { mkdirs() }
    val out = File(dir, "${prefix}_${UUID.randomUUID().toString().take(8)}.$ext")
    return runCatching {
        FileOutputStream(out).use { it.write(bytes) }
        runCatching { Os.chmod(out.absolutePath, 0b110_000_000) } // 0600 required by verify_frozen
        out.setReadable(false, false)
        out.setReadable(true, true)
        out.setWritable(false, false)
        out.setWritable(true, true)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        StagedNoteFile(file = out, size = bytes.size.toLong(), sha256 = sha)
    }.getOrNull()
}

private fun makeThumbJpeg(jpegBytes: ByteArray): ByteArray {
    val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return jpegBytes
    val maxEdge = 320
    val scale = minOf(maxEdge.toFloat() / bmp.width.coerceAtLeast(1), maxEdge.toFloat() / bmp.height.coerceAtLeast(1), 1f)
    val scaled = if (scale < 1f) {
        Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
    } else bmp
    val out = ByteArrayOutputStream()
    scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
    if (scaled !== bmp) scaled.recycle()
    bmp.recycle()
    return out.toByteArray()
}

private fun stageImageForNote(context: Context, jpegBytes: ByteArray): NoteMediaAttachment? {
    val main = stagePrivateTempBytes(context, "note_img", "jpg", jpegBytes) ?: return null
    val thumbBytes = makeThumbJpeg(jpegBytes)
    val thumb = stagePrivateTempBytes(context, "note_img_thumb", "jpg", thumbBytes) ?: return null
    return NoteMediaAttachment(
        wireMedia = "image",
        title = "note_${System.currentTimeMillis() % 100000}.jpg",
        format = "jpg",
        durationSeconds = 0,
        main = main,
        thumb = thumb,
    )
}

private fun stageVideoForNote(
    context: Context,
    mp4Bytes: ByteArray,
    posterJpeg: ByteArray,
    title: String,
    durationSeconds: Int,
): NoteMediaAttachment? {
    val safeName = title.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]"), "_").ifBlank { "note_video.mp4" }
    val main = stagePrivateTempBytes(context, "note_vid", "mp4", mp4Bytes) ?: return null
    val thumb = stagePrivateTempBytes(context, "note_vid_thumb", "jpg", makeThumbJpeg(posterJpeg)) ?: return null
    return NoteMediaAttachment(
        wireMedia = "video",
        title = safeName,
        format = "mp4",
        durationSeconds = durationSeconds.coerceIn(1, 86400),
        main = main,
        thumb = thumb,
    )
}

private fun stageDocumentForNote(context: Context, uri: Uri): NoteMediaAttachment? {
    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
    if (raw.isEmpty() || raw.size > 50 * 1024 * 1024) return null
    var displayName = "attachment.bin"
    context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            val n = c.getString(0)
            if (!n.isNullOrBlank()) displayName = n
        }
    }
    val safeName = displayName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]"), "_").take(80).ifBlank { "attachment.bin" }
    val ext = safeName.substringAfterLast('.', "").filter { it.isLetterOrDigit() }.lowercase(Locale.US).take(12)
    val main = stagePrivateTempBytes(context, "note_file", ext.ifBlank { "bin" }, raw) ?: return null
    return NoteMediaAttachment(
        wireMedia = "file",
        title = safeName,
        format = ext,
        durationSeconds = 0,
        main = main,
        thumb = null,
    )
}

private fun stageWavVoiceForNote(context: Context, pcm16kMono: ByteArray, durationSeconds: Int): NoteMediaAttachment? {
    val wav = wrapPcmAsWav(pcm16kMono, sampleRate = 16000, channels = 1, bitsPerSample = 16)
    val title = "voice_${durationSeconds}s.wav"
    val main = stagePrivateTempBytes(context, "note_voice", "wav", wav) ?: return null
    return NoteMediaAttachment(
        wireMedia = "file",
        title = title,
        format = "wav",
        durationSeconds = 0,
        main = main,
        thumb = null,
    )
}

private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
    val byteRate = sampleRate * channels * bitsPerSample / 8
    val dataLen = pcm.size
    val totalLen = 36 + dataLen
    val out = ByteArray(44 + dataLen)
    fun putAscii(offset: Int, s: String) { for (i in s.indices) out[offset + i] = s[i].code.toByte() }
    fun putIntLE(offset: Int, v: Int) {
        out[offset] = (v and 0xff).toByte()
        out[offset + 1] = ((v ushr 8) and 0xff).toByte()
        out[offset + 2] = ((v ushr 16) and 0xff).toByte()
        out[offset + 3] = ((v ushr 24) and 0xff).toByte()
    }
    fun putShortLE(offset: Int, v: Int) {
        out[offset] = (v and 0xff).toByte()
        out[offset + 1] = ((v ushr 8) and 0xff).toByte()
    }
    putAscii(0, "RIFF")
    putIntLE(4, totalLen)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLE(16, 16)
    putShortLE(20, 1) // PCM
    putShortLE(22, channels)
    putIntLE(24, sampleRate)
    putIntLE(28, byteRate)
    putShortLE(32, channels * bitsPerSample / 8)
    putShortLE(34, bitsPerSample)
    putAscii(36, "data")
    putIntLE(40, dataLen)
    System.arraycopy(pcm, 0, out, 44, dataLen)
    return out
}

/** 新增网页链接收藏弹窗 (`save_link`)。 */
@Composable
internal fun CloudFavoriteLinkDialog(
    onDismiss: () -> Unit,
    onSubmit: (title: String, url: String) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    val valid = title.trim().isNotEmpty() && (url.trim().startsWith("https://") || url.trim().startsWith("http://"))

    PyDialog(
        onDismiss = onDismiss,
        title = "收藏网页链接",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(title.trim(), url.trim()) }, enabled = valid) { Text("保存") }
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
    }
}

/** 批量给收藏项打标签弹窗 (`add_tags_batch`)。 */
@Composable
internal fun CloudFavoriteBatchTagsDialog(
    selectedCount: Int,
    onDismiss: () -> Unit,
    onSubmit: (List<String>) -> Unit,
) {
    var tagsRaw by remember { mutableStateOf("") }
    val parsed = remember(tagsRaw) {
        tagsRaw.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }
    PyDialog(
        onDismiss = onDismiss,
        title = "批量添加标签（已选 $selectedCount 条）",
        size = PyDialogSize.Sm,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(parsed) }, enabled = parsed.isNotEmpty()) { Text("应用") }
        },
    ) {
        OutlinedTextField(
            value = tagsRaw,
            onValueChange = { tagsRaw = it.take(200) },
            label = { Text("多个标签用逗号分隔") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
