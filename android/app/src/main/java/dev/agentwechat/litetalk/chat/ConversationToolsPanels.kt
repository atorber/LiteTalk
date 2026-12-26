package dev.agentwechat.litetalk.chat

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class MediaShelfTab(val label: String) {
    Images("图片"),
    Videos("视频"),
    Files("文件"),
    Links("链接"),
}

/**
 * 会话媒体库 + 批量导出与一键存相册（对齐 iOS ConversationMediaShelf + BatchExportPanel + PhotosMediaExport）。
 */
@Composable
internal fun ConversationMediaShelfDialog(
    threadTitle: String,
    messages: List<ChatRow>,
    readMedia: (suspend (ChatRow) -> MediaReader.Result)?,
    canReadMedia: Boolean,
    onOpenMedia: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onOpenUrl: ((url: String, title: String?) -> Unit)?,
    onJumpToMessage: (String) -> Unit,
    onDismiss: () -> Unit,
    readFile: (suspend (ChatRow) -> MessageFileReader.Result)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var selectedTab by remember { mutableIntStateOf(0) }
    var exporting by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var showBatchExport by remember { mutableStateOf(false) }

    val imageRows = remember(messages) {
        messages.asReversed().filter { !MessageActionRules.isRecalled(it) && it.payloadObject().optJSONObject("attachedImage") != null }
    }
    val videoRows = remember(messages) {
        messages.asReversed().filter { !MessageActionRules.isRecalled(it) && it.payloadObject().optJSONObject("attachedVideo") != null }
    }
    val fileRows = remember(messages) {
        messages.asReversed().filter { !MessageActionRules.isRecalled(it) && it.payloadObject().optJSONObject("attachedFile") != null }
    }
    val linkRows = remember(messages) {
        messages.asReversed().filter { !MessageActionRules.isRecalled(it) && it.payloadObject().optJSONObject("attachedLink") != null }
    }

    val currentRows = when (MediaShelfTab.entries[selectedTab]) {
        MediaShelfTab.Images -> imageRows
        MediaShelfTab.Videos -> videoRows
        MediaShelfTab.Files -> fileRows
        MediaShelfTab.Links -> linkRows
    }

    val groupedByMonth = remember(currentRows) {
        val fmt = SimpleDateFormat("yyyy年MM月", Locale.getDefault())
        currentRows.groupBy { row ->
            val ms = if (row.timestamp < 10_000_000_000L) row.timestamp * 1_000L else row.timestamp
            if (ms > 0L) fmt.format(Date(ms)) else "未知日期"
        }
    }

    // 导出完整聊天记录文本文件
    val exportTranscriptLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            exporting = true
            statusText = "正在导出聊天记录…"
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    val text = buildString {
                        appendLine("# 聊天记录导出：$threadTitle")
                        appendLine("# 消息总数：${messages.size}")
                        appendLine()
                        messages.forEach { row ->
                            val ms = if (row.timestamp < 10_000_000_000L) row.timestamp * 1_000L else row.timestamp
                            val stamp = if (ms > 0L) fmt.format(Date(ms)) else "--"
                            val who = if (row.outgoing) "我" else threadTitle
                            appendLine("[$stamp] $who: ${row.body}")
                        }
                    }
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                    }
                    true
                }.getOrDefault(false)
            }
            exporting = false
            statusText = if (ok) "已导出 ${messages.size} 条聊天记录到所选文件。" else "导出失败，请重试。"
        }
    }

    PyDialog(
        title = "会话媒体与导出",
        onDismiss = onDismiss,
        size = PyDialogSize.Lg,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PySegmentedControl(
                options = MediaShelfTab.entries.map { tab ->
                    val count = when (tab) {
                        MediaShelfTab.Images -> imageRows.size
                        MediaShelfTab.Videos -> videoRows.size
                        MediaShelfTab.Files -> fileRows.size
                        MediaShelfTab.Links -> linkRows.size
                    }
                    "${tab.label}($count)"
                },
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
            )

            statusText?.let { msg ->
                Text(msg, style = type.footnote, color = colors.accent)
            }

            if (currentRows.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(160.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    PyEmptyState(
                        icon = PyIcons.image,
                        title = "该分类下暂无记录",
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    groupedByMonth.forEach { (month, itemsInMonth) ->
                        item(key = "hdr-$month") {
                            Text(
                                text = month,
                                style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.secondaryText,
                                modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                            )
                        }
                        items(itemsInMonth, key = { it.id }) { row ->
                            val payload = remember(row.id) { row.payloadObject() }
                            val tab = MediaShelfTab.entries[selectedTab]
                            val label = when (tab) {
                                MediaShelfTab.Images -> "图片消息"
                                MediaShelfTab.Videos -> {
                                    val sec = payload.optJSONObject("attachedVideo")?.optLong("seconds", 0L) ?: 0L
                                    if (sec > 0) "视频 (${sec}秒)" else "视频消息"
                                }
                                MediaShelfTab.Files -> payload.optJSONObject("attachedFile")?.optString("name")
                                    ?.ifBlank { "文件附件" } ?: "文件附件"
                                MediaShelfTab.Links -> payload.optJSONObject("attachedLink")?.optString("title")
                                    ?.ifBlank { payload.optJSONObject("attachedLink")?.optString("url") } ?: "链接分享"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(PyDim.smallCorner))
                                    .background(colors.groupedBackground)
                                    .clickable {
                                        when (tab) {
                                            MediaShelfTab.Images, MediaShelfTab.Videos -> {
                                                if (canReadMedia) onOpenMedia(row.id) else onJumpToMessage(row.id)
                                            }
                                            MediaShelfTab.Files -> onOpenFile(row.id)
                                            MediaShelfTab.Links -> {
                                                val link = payload.optJSONObject("attachedLink")
                                                val url = link?.optString("url").orEmpty()
                                                if (url.startsWith("http") && onOpenUrl != null) {
                                                    onOpenUrl(url, link?.optString("title"))
                                                } else {
                                                    onJumpToMessage(row.id)
                                                }
                                            }
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = when (tab) {
                                        MediaShelfTab.Images -> PyIcons.image
                                        MediaShelfTab.Videos -> PyIcons.video
                                        MediaShelfTab.Files -> PyIcons.file
                                        MediaShelfTab.Links -> PyIcons.link
                                    },
                                    contentDescription = null,
                                    tint = colors.accent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = label,
                                        style = type.footnote.copy(fontWeight = FontWeight.Medium),
                                        color = colors.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = formatShelfTimestamp(row.timestamp),
                                        style = type.caption2,
                                        color = colors.tertiaryText,
                                    )
                                }
                                Text(
                                    text = "定位",
                                    style = type.caption,
                                    color = colors.accent,
                                    modifier = Modifier.clickable { onJumpToMessage(row.id) }.padding(horizontal = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            PyRowDivider()

            val mediaReadAvailable = canReadMedia && readMedia != null
            val exportableMediaCount = if (mediaReadAvailable) imageRows.size + videoRows.size else 0
            val exportableFileCount = if (readFile != null) fileRows.size else 0
            val exportableCount = exportableMediaCount + exportableFileCount
            if (exportableCount == 0 && (imageRows.isNotEmpty() || videoRows.isNotEmpty() || fileRows.isNotEmpty())) {
                Text(
                    text = "当前会话媒体读取租约未就绪，暂无法批量导出；请保持会话连接后重试。",
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PyPrimaryButton(
                    text = "批量导出 ($exportableCount)",
                    enabled = !exporting && exportableCount > 0,
                    onClick = { showBatchExport = true },
                    modifier = Modifier.weight(1f),
                )
                PySecondaryButton(
                    text = "导出文字记录",
                    enabled = !exporting && messages.isNotEmpty(),
                    onClick = {
                        val safeName = threadTitle.replace(Regex("[^\\p{L}\\p{N}_-]"), "_").take(24).ifBlank { "chat" }
                        exportTranscriptLauncher.launch("${safeName}_history.txt")
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            PySecondaryButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (showBatchExport) {
        BatchMediaExportDialog(
            threadTitle = threadTitle,
            messages = messages,
            readMedia = readMedia,
            canReadMedia = canReadMedia,
            readFile = readFile,
            onDismiss = { showBatchExport = false },
        )
    }
}

/**
 * `@我` 提及历史快速跳转弹窗（对齐 iOS LocalMentionHistory）。
 */
@Composable
internal fun MentionHistoryDialog(
    mentions: List<ChatRow>,
    senderNames: Map<String, String>,
    fallbackTitle: String,
    onJumpToMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type

    PyDialog(
        title = "@我 提及记录（${mentions.size}）",
        onDismiss = onDismiss,
        size = PyDialogSize.Md,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (mentions.isEmpty()) {
                PyEmptyState(
                    icon = PyIcons.notifications,
                    title = "当前窗口内暂无 @我 记录",
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(mentions, key = { it.id }) { row ->
                        val senderId = row.payloadObject().optString("groupSenderID")
                        val sender = senderNames[senderId] ?: senderId.ifBlank { fallbackTitle }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(PyDim.smallCorner))
                                .background(colors.groupedBackground)
                                .clickable { onJumpToMessage(row.id) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(sender, style = type.caption.copy(fontWeight = FontWeight.SemiBold), color = colors.accent)
                                Text(formatShelfTimestamp(row.timestamp), style = type.caption2, color = colors.tertiaryText)
                            }
                            Text(
                                text = row.body,
                                style = type.footnote,
                                color = colors.primaryText,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            PySecondaryButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 筛选当前会话窗口中提及本人或 @所有人的入站消息（最新在前）。 */
internal fun extractMentionHistory(messages: List<ChatRow>, ownAccount: String): List<ChatRow> {
    if (ownAccount.isBlank()) return emptyList()
    return messages.asReversed().filter { row ->
        if (row.outgoing || MessageActionRules.isRecalled(row)) return@filter false
        val payload = row.payloadObject()
        val ids = payload.optJSONArray("mentionIDs")
        val hasId = ids != null && (0 until ids.length()).any { idx ->
            val target = ids.optString(idx)
            target == ownAccount || target == "@all" || target == "notify@all"
        }
        hasId || row.body.contains("@所有人") || row.body.contains("@$ownAccount")
    }
}

internal suspend fun saveBitmapToGallery(context: Context, bitmap: Bitmap, fileName: String): Boolean =
    withContext(Dispatchers.IO) {
        val cleanups = mutableListOf<suspend () -> Unit>()
        try {
            val result = BatchMediaExportIo.writeImageToMediaStore(
                context = context,
                bitmap = bitmap,
                fileName = fileName,
                registerCleanup = { cleanups.add(it) },
            )
            if (result is BatchExportActionResult.Succeeded) {
                true
            } else {
                cleanups.asReversed().forEach { runCatching { it() } }
                false
            }
        } catch (_: Throwable) {
            cleanups.asReversed().forEach { runCatching { it() } }
            false
        }
    }

internal suspend fun saveVideoFileToGallery(context: Context, source: File, fileName: String): Boolean =
    withContext(Dispatchers.IO) {
        val cleanups = mutableListOf<suspend () -> Unit>()
        try {
            val result = BatchMediaExportIo.writeVideoToMediaStore(
                context = context,
                source = source,
                fileName = fileName,
                registerCleanup = { cleanups.add(it) },
            )
            if (result is BatchExportActionResult.Succeeded) {
                true
            } else {
                cleanups.asReversed().forEach { runCatching { it() } }
                false
            }
        } catch (_: Throwable) {
            cleanups.asReversed().forEach { runCatching { it() } }
            false
        }
    }

private fun formatShelfTimestamp(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    val ms = if (timestamp < 10_000_000_000L) timestamp * 1_000L else timestamp
    return SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))
}
