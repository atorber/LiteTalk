package dev.agentwechat.litetalk.chat

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 会话媒体批量导出面板（对齐 iOS `BatchExportPanel.swift` + `PhotosMediaExport.swift`）：
 * - 按类型筛选：全部 / 图片 / 视频 / 文件（带计数 + 全选当前 / 清空选择）；
 * - 双导出模式：保存到相册（MediaStore `IS_PENDING`） / 导出到目录（SAF `OpenDocumentTree`）；
 * - 实时逐项进度、当前项索引与名称、成功/跳过/失败计数与可取消导出（取消/失败自动清理半成品）。
 */
@Composable
internal fun BatchMediaExportDialog(
    threadTitle: String,
    messages: List<ChatRow>,
    readMedia: (suspend (ChatRow) -> MediaReader.Result)?,
    canReadMedia: Boolean,
    readFile: (suspend (ChatRow) -> MessageFileReader.Result)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    val (allCandidates, rowById) = remember(messages) { BatchMediaExportIo.extractCandidates(messages) }
    val mediaReadAvailable = canReadMedia && readMedia != null
    val candidates = remember(allCandidates, mediaReadAvailable) {
        BatchMediaExportReducer.exportableCandidates(allCandidates, mediaReadAvailable)
    }
    val initialMode = if (mediaReadAvailable) {
        BatchExportMode.GALLERY_MEDIA_STORE
    } else {
        BatchExportMode.DIRECTORY_SAF
    }
    var state by remember(candidates, initialMode) {
        mutableStateOf(BatchMediaExportReducer.initial(candidates, initialMode = initialMode))
    }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    val cancelFlag = remember { AtomicBoolean(false) }
    var legacyPermissionDenied by remember { mutableStateOf(false) }
    var mediaModeBlocked by remember { mutableStateOf(false) }

    fun cancelActiveExport() {
        cancelFlag.set(true)
        state = BatchMediaExportReducer.requestCancel(state)
        activeJob?.cancel()
    }

    DisposableEffect(Unit) {
        onDispose {
            cancelFlag.set(true)
            activeJob?.cancel()
            activeJob = null
        }
    }

    fun launchExport(mode: BatchExportMode, safTreeUri: Uri?) {
        val chosen = state.selectedCandidates
        if (chosen.isEmpty() || state.isBusy) return
        cancelFlag.set(false)
        state = BatchMediaExportReducer.startRun(state.copy(mode = mode))
        val usedNames = mutableSetOf<String>()

        activeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val summary = BatchMediaExportCoordinator.run(
                    candidates = chosen,
                    mode = mode,
                    isCancelled = { cancelFlag.get() },
                    onProgress = { progress ->
                        state = BatchMediaExportReducer.updateProgress(state, progress)
                    },
                    onSummaryReady = { readySummary ->
                        state = BatchMediaExportReducer.complete(state, readySummary)
                    },
                ) { candidate, registerCleanup ->
                    val row = rowById[candidate.id]
                        ?: return@run BatchExportActionResult.Failed("原始消息已不在当前列表中")
                    val ext = when (candidate.type) {
                        BatchExportMediaType.IMAGE -> "jpg"
                        BatchExportMediaType.VIDEO -> "mp4"
                        BatchExportMediaType.FILE -> candidate.displayName.substringAfterLast('.', "bin")
                    }
                    val safeName = BatchMediaExportReducer.uniqueSafeFileName(
                        rawName = candidate.displayName,
                        fallbackPrefix = "litetalk_${candidate.id}",
                        defaultExtension = ext,
                        usedNames = usedNames,
                    )
                    when (mode) {
                        BatchExportMode.GALLERY_MEDIA_STORE -> BatchMediaExportIo.exportToMediaStore(
                                        context = context,
                                        candidate = candidate,
                                        row = row,
                                        readMedia = if (mediaReadAvailable) readMedia else null,
                            safeFileName = safeName,
                            registerCleanup = registerCleanup,
                        )
                        BatchExportMode.DIRECTORY_SAF -> {
                            val tree = safTreeUri
                                ?: return@run BatchExportActionResult.Failed("未选择导出目录")
                            BatchMediaExportIo.exportToSafDirectory(
                                context = context,
                                treeUri = tree,
                                candidate = candidate,
                                row = row,
                                readMedia = if (mediaReadAvailable) readMedia else null,
                                readFile = readFile,
                                safeFileName = safeName,
                                registerCleanup = registerCleanup,
                            )
                        }
                    }
                }
                state = BatchMediaExportReducer.complete(state, summary)
            } catch (_: CancellationException) {
                // Usually onSummaryReady already transitioned UI to Completed(cancelled = true);
                // if cancellation arrived before the coordinator ran, complete as cancelled
                // here so the dialog can never stay stuck in Cancelling.
                if (state.isBusy) {
                    state = BatchMediaExportReducer.forceCompleteCancelled(state)
                }
            } finally {
                activeJob = null
            }
        }
    }

    val safTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            launchExport(BatchExportMode.DIRECTORY_SAF, safTreeUri = treeUri)
        }
    }
    val legacyPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            legacyPermissionDenied = false
            launchExport(BatchExportMode.GALLERY_MEDIA_STORE, safTreeUri = null)
        } else {
            legacyPermissionDenied = true
        }
    }

    PyDialog(
        title = "媒体批量导出",
        subtitle = threadTitle.takeIf { it.isNotBlank() },
        onDismiss = {
            if (state.isBusy) cancelActiveExport() else onDismiss()
        },
        closeDisabled = false,
        busy = state.isBusy,
        size = PyDialogSize.Lg,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val phase = state.phase) {
                BatchExportPhase.Idle -> {
                    // 导出模式选择
                    PySegmentedControl(
                        options = listOf("保存到相册（MediaStore）", "导出到目录（SAF）"),
                        selectedIndex = if (state.mode == BatchExportMode.GALLERY_MEDIA_STORE) 0 else 1,
                        onSelect = { idx ->
                            val nextMode = if (idx == 0) {
                                BatchExportMode.GALLERY_MEDIA_STORE
                            } else {
                                BatchExportMode.DIRECTORY_SAF
                            }
                            if (nextMode == BatchExportMode.GALLERY_MEDIA_STORE && !mediaReadAvailable) {
                                mediaModeBlocked = true
                            } else {
                                mediaModeBlocked = false
                                state = BatchMediaExportReducer.setMode(state, nextMode)
                            }
                        },
                    )
                    if (!mediaReadAvailable) {
                        PyNotice(
                            title = "相册模式不可用",
                            content = if (mediaModeBlocked) {
                                "当前会话缺少媒体读取租约，无法保存到相册；请使用「导出到目录（SAF）」导出普通文件。"
                            } else {
                                "当前会话缺少媒体读取租约，已切换为「导出到目录（SAF）」；普通文件由 SAF 流式导出。"
                            },
                            tone = if (mediaModeBlocked) PyNoticeTone.Warning else PyNoticeTone.Info,
                        )
                    }

                    // 类型筛选（带计数）
                    PySegmentedControl(
                        options = listOf(
                            "全部(${candidates.size})",
                            "图片(${state.imageCount})",
                            "视频(${state.videoCount})",
                            "文件(${state.fileCount})",
                        ),
                        selectedIndex = state.filter.ordinal,
                        onSelect = { idx ->
                            state = BatchMediaExportReducer.setFilter(state, BatchExportFilter.entries[idx])
                        },
                    )

                    if (state.mode == BatchExportMode.GALLERY_MEDIA_STORE && state.selectedFileCount > 0) {
                        PyNotice(
                            title = "普通文件将被跳过",
                            content = "已选中 ${state.selectedFileCount} 个普通文件。保存到系统相册仅支持图片和视频；如需导出普通文件请切换「导出到目录（SAF）」。",
                            tone = PyNoticeTone.Info,
                        )
                    }
                    if (state.mode == BatchExportMode.GALLERY_MEDIA_STORE &&
                        BatchMediaExportIo.requiresLegacyStoragePermission()
                    ) {
                        PyNotice(
                            title = "Android 8/9 存储权限说明",
                            content = if (legacyPermissionDenied) {
                                "未授予存储权限，无法写入相册；可改用「导出到目录（SAF）」，或在系统设置中授予存储权限。"
                            } else {
                                "当前系统（API ${Build.VERSION.SDK_INT}）保存到相册需要 WRITE_EXTERNAL_STORAGE 权限；按提示授权即可，也可改用「导出到目录（SAF）」。"
                            },
                            tone = if (legacyPermissionDenied) PyNoticeTone.Warning else PyNoticeTone.Info,
                        )
                    }
                    if (state.mode == BatchExportMode.DIRECTORY_SAF) {
                        Text(
                            text = "SAF 目录导出无需存储权限，适用于 Android 8.0+ 全部版本。",
                            style = type.caption,
                            color = colors.secondaryText,
                        )
                    }

                    // 全选 / 清空选择工具条
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "已选 ${state.selectedCount} / ${candidates.size} 项",
                            style = type.footnote.copy(fontWeight = FontWeight.Medium),
                            color = colors.primaryText,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(
                                text = "全选当前",
                                style = type.footnote,
                                color = colors.accent,
                                modifier = Modifier.clickable {
                                    state = BatchMediaExportReducer.selectAllVisible(state)
                                },
                            )
                            Text(
                                text = "清空",
                                style = type.footnote,
                                color = colors.secondaryText,
                                modifier = Modifier.clickable {
                                    state = BatchMediaExportReducer.clearSelection(state)
                                },
                            )
                        }
                    }

                    if (state.visibleCandidates.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(150.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            PyEmptyState(
                                icon = PyIcons.image,
                                title = "当前分类下暂无可导出媒体",
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(state.visibleCandidates, key = { it.id }) { item ->
                                val selected = item.id in state.selectedIds
                                BatchExportCandidateRow(
                                    item = item,
                                    selected = selected,
                                    onToggle = {
                                        state = BatchMediaExportReducer.toggleSelection(state, item.id)
                                    },
                                )
                            }
                        }
                    }

                    PyRowDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PySecondaryButton(
                            text = "关闭",
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                        PyPrimaryButton(
                            text = if (state.mode == BatchExportMode.GALLERY_MEDIA_STORE) {
                                "保存到相册 (${state.selectedCount})"
                            } else {
                                "选择目录并导出 (${state.selectedCount})"
                            },
                            enabled = state.selectedCount > 0 &&
                                (state.mode != BatchExportMode.GALLERY_MEDIA_STORE || mediaReadAvailable),
                            onClick = {
                                if (state.mode == BatchExportMode.GALLERY_MEDIA_STORE) {
                                    if (!mediaReadAvailable) {
                                        mediaModeBlocked = true
                                    } else if (BatchMediaExportIo.requiresLegacyStoragePermission() &&
                                        !BatchMediaExportIo.hasLegacyStoragePermission(context)
                                    ) {
                                        legacyPermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                    } else {
                                        legacyPermissionDenied = false
                                        launchExport(BatchExportMode.GALLERY_MEDIA_STORE, safTreeUri = null)
                                    }
                                } else {
                                    safTreeLauncher.launch(null)
                                }
                            },
                            modifier = Modifier.weight(1.4f),
                        )
                    }
                }

                is BatchExportPhase.Running, is BatchExportPhase.Cancelling -> {
                    val progress = when (phase) {
                        is BatchExportPhase.Running -> phase.progress
                        is BatchExportPhase.Cancelling -> phase.progress
                        else -> return@Column
                    }
                    val cancelling = phase is BatchExportPhase.Cancelling
                    Text(
                        text = if (cancelling) {
                            "正在取消导出并清理未完成文件…"
                        } else {
                            "正在导出 (${progress.currentIndex}/${progress.totalCount})"
                        },
                        style = type.headline,
                        color = colors.primaryText,
                    )
                    Text(
                        text = progress.currentItemName,
                        style = type.footnote,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    LinearProgressIndicator(
                        progress = { progress.fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.accent,
                    )
                    BatchExportCountBadges(
                        succeeded = progress.succeededCount,
                        skipped = progress.skippedCount,
                        failed = progress.failedCount,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    PySecondaryButton(
                        text = if (cancelling) "正在取消…" else "取消导出",
                        enabled = !cancelling,
                        onClick = ::cancelActiveExport,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                is BatchExportPhase.Completed -> {
                    val summary = phase.summary
                    PyNotice(
                        title = if (summary.cancelled) "批量导出已取消" else "批量导出完成",
                        content = buildString {
                            append(
                                if (summary.mode == BatchExportMode.GALLERY_MEDIA_STORE) {
                                    "目标：系统相册（Pictures / Movies / LiteTalk）"
                                } else {
                                    "目标：已选 SAF 目录"
                                },
                            )
                            append(" · 共请求 ${summary.totalRequested} 项")
                            if (summary.cancelled) {
                                append("，未完成写入的临时文件已自动清理。")
                            }
                            if (summary.cleanupFailures.isNotEmpty()) {
                                append(" 清理失败 ${summary.cleanupFailures.size} 项（详见下方）。")
                            }
                        },
                        tone = when {
                            summary.failedCount > 0 -> PyNoticeTone.Warning
                            summary.cancelled -> PyNoticeTone.Info
                            else -> PyNoticeTone.Success
                        },
                    )
                    BatchExportCountBadges(
                        succeeded = summary.succeededCount,
                        skipped = summary.skippedCount,
                        failed = summary.failedCount,
                    )

                    val issueRecords = summary.failed + summary.skipped
                    if (issueRecords.isNotEmpty()) {
                        Text(
                            text = "跳过与失败明细（${issueRecords.size}）",
                            style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.secondaryText,
                        )
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            items(issueRecords, key = { "${it.outcome}-${it.candidate.id}" }) { record ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(PyDim.smallCorner))
                                        .background(colors.groupedBackground)
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = record.candidate.displayName,
                                            style = type.footnote.copy(fontWeight = FontWeight.Medium),
                                            color = colors.primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = if (record.outcome == BatchExportItemOutcome.FAILED) "失败" else "跳过",
                                            style = type.caption2.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (record.outcome == BatchExportItemOutcome.FAILED) {
                                                colors.destructive
                                            } else {
                                                colors.secondaryText
                                            },
                                        )
                                    }
                                    if (!record.detail.isNullOrBlank()) {
                                        Text(
                                            text = record.detail,
                                            style = type.caption,
                                            color = colors.secondaryText,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (summary.cleanupFailures.isNotEmpty()) {
                        Text(
                            text = "清理失败记录（${summary.cleanupFailures.size}）",
                            style = type.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.destructive,
                        )
                        Column(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            summary.cleanupFailures.forEach { issue ->
                                Text(
                                    text = issue,
                                    style = type.caption,
                                    color = colors.secondaryText,
                                )
                            }
                        }
                    }

                    PyRowDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (summary.failedCount > 0) {
                            PyPrimaryButton(
                                text = "重试失败项 (${summary.failedCount})",
                                onClick = { state = BatchMediaExportReducer.selectFailedForRetry(state) },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            PySecondaryButton(
                                text = "继续选择",
                                onClick = { state = BatchMediaExportReducer.resetToIdle(state) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        PySecondaryButton(
                            text = "完成",
                            onClick = onDismiss,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchExportCandidateRow(
    item: BatchExportCandidate,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .background(colors.groupedBackground)
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(if (selected) colors.accent else colors.cardBackground)
                .border(1.dp, if (selected) colors.accent else colors.separator, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Icon(
                    imageVector = PyIcons.check,
                    contentDescription = "已选中",
                    tint = Color.White,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        Icon(
            imageVector = when (item.type) {
                BatchExportMediaType.IMAGE -> PyIcons.image
                BatchExportMediaType.VIDEO -> PyIcons.video
                BatchExportMediaType.FILE -> PyIcons.file
            },
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.displayName,
                style = type.footnote.copy(fontWeight = FontWeight.Medium),
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = buildString {
                append(
                    when (item.type) {
                        BatchExportMediaType.IMAGE -> "图片"
                        BatchExportMediaType.VIDEO -> item.durationSeconds?.let { "视频 · ${it}秒" } ?: "视频"
                        BatchExportMediaType.FILE -> item.sizeBytes?.let { "文件 · ${formatExportBytes(it)}" } ?: "文件"
                    },
                )
                val ts = formatExportTimestamp(item.timestamp)
                if (ts.isNotEmpty()) append(" · $ts")
            }
            Text(
                text = meta,
                style = type.caption2,
                color = colors.tertiaryText,
            )
        }
    }
}

@Composable
private fun BatchExportCountBadges(
    succeeded: Int,
    skipped: Int,
    failed: Int,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SummaryBadge(label = "成功", count = succeeded, accent = colors.accent, modifier = Modifier.weight(1f))
        SummaryBadge(label = "跳过", count = skipped, accent = colors.secondaryText, modifier = Modifier.weight(1f))
        SummaryBadge(label = "失败", count = failed, accent = colors.destructive, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SummaryBadge(
    label: String,
    count: Int,
    accent: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .background(colors.groupedBackground)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = count.toString(),
            style = type.headline,
            color = accent,
        )
        Text(
            text = label,
            style = type.caption2,
            color = colors.secondaryText,
        )
    }
}

private fun formatExportBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun formatExportTimestamp(timestamp: Long): String {
    if (timestamp <= 0L) return ""
    val ms = if (timestamp < 10_000_000_000L) timestamp * 1_000L else timestamp
    return SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))
}
