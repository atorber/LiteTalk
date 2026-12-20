package dev.agentwechat.litetalk.chat

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/**
 * 消息文件对话框：复用统一下载状态机（[MediaDownloadState] / [MediaDownloadButton]），
 * 保留原有的有界下载、SAF 另存为、`waitingPicker` 生命周期例外、64KiB 流式写入、
 * 失败清理目标 URI 的行为。
 *
 * 主按钮的三步（下载 → 另存为 → 导出）由 [mediaFileAction] 推导；传输状态本身
 * 只由状态机维护。
 *
 * @param readWithProgress 可选：带进度回调的宿主读取。缺省时仍走 [read]，按钮只显示
 *   「准备下载…」（不确定进度）。传入时下载期间按钮显示「下载中 N%」并画确定进度条，
 *   进度由 [MessageFileReader.read] 的 `onProgress`（0f..0.99f）转成
 *   [MediaDownloadEvent.Progress]。
 */
@Composable
internal fun MessageFileDialog(
    row: ChatRow,
    read: suspend (ChatRow) -> MessageFileReader.Result,
    onDismiss: () -> Unit,
    readWithProgress: (suspend (ChatRow, (Float) -> Unit) -> MessageFileReader.Result)? = null,
) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val initial = remember(row.id, row.payload) { MediaDownloadPrecheck.evaluate(row.payload) }
    val resources = remember(row.id, row.payload) { FileDialogResources(resolver, initial) }
    val scope = rememberCoroutineScope()
    val latestRead by rememberUpdatedState(read)
    val latestReadWithProgress by rememberUpdatedState(readWithProgress)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val colors = PyTheme.colors
    val type = PyTheme.type

    fun dismiss() {
        if (resources.closed) return
        resources.close()
        latestDismiss()
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        resources.waitingPicker = false
        if (resources.closed) {
            // Only delete the document this particular CreateDocument call created.
            if (uri != null) FileDocumentCleanup.remove(resolver, uri)
        } else if (uri != null) {
            resources.pending = uri
            resources.send(MediaDownloadEvent.Reset)
            resources.notice = null
            // Recording a destination never begins an export, including after resume.
        }
    }

    fun chooseDestination() {
        val result = resources.result
        if (result == null || resources.closed || resources.waitingPicker) return
        resources.waitingPicker = true
        try {
            picker.launch(result.safeName)
        } catch (_: Exception) {
            resources.waitingPicker = false
            resources.notice = tr("无法打开保存位置选择器，请稍后重试。")
        }
    }

    DisposableEffect(resources, lifecycle) {
        resources.started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val observer = LifecycleEventObserver { _, event ->
            resources.started = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    resources.cancel()
                    // Explicit system picker is the sole background retention exception.
                    if (!resources.waitingPicker) dismiss()
                }
                Lifecycle.Event.ON_DESTROY -> dismiss()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (!resources.started && !resources.waitingPicker) dismiss()
        onDispose {
            lifecycle.removeObserver(observer)
            resources.close()
        }
    }

    val action = mediaFileAction(resources.download, resources.result != null, resources.pending != null)

    AlertDialog(
        onDismissRequest = ::dismiss,
        title = { Text(tr("消息文件")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val result = resources.result
                when {
                    resources.download.phase == MediaDownloadPhase.UNAVAILABLE ->
                        Text(tr("这条文件当前不能下载，原因见下方。"))
                    resources.download.busy -> Text(
                        if (resources.download.phase == MediaDownloadPhase.SAVING) {
                            tr("正在写入所选位置，关闭可取消。")
                        } else {
                            val percent = resources.download.progress?.let { "${(it * 100).toInt()}%" }
                            if (percent == null) {
                                tr("正在下载并校验，关闭可取消。")
                            } else {
                                tr("正在下载并校验（{0}），关闭可取消。", percent)
                            }
                        },
                    )
                    result != null -> {
                        Text(result.safeName, style = type.headline)
                        Text(tr("已校验 {0} 字节", result.bytes), style = type.body)
                        SelectionContainer {
                            Text("SHA-256\n${result.sha256}", style = type.footnote, color = colors.secondaryText)
                        }
                        Text(
                            when {
                                resources.pending != null -> tr("已选择保存位置。点击「导出到所选位置」后开始写入。")
                                resources.exported -> tr("文件已保存到所选位置。关闭后仅删除本机临时副本。")
                                else -> tr("文件暂存于应用私有目录。点击「另存为」选择保存位置。")
                            },
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                    else -> Text(
                        tr("下载可能使用网络，完成后可校验并另存为。"),
                        style = type.body,
                        color = colors.secondaryText,
                    )
                }
                MediaDownloadButton(
                    state = resources.download,
                    label = if (action == MediaFileAction.BLOCKED) null else action.label,
                    enabled = resources.started && !resources.closed && action.enabled,
                    onClick = {
                        if (resources.started && !resources.closed && action.enabled) {
                            when (action) {
                                MediaFileAction.DOWNLOAD ->
                                    startDownload(scope, resources, row, latestRead, latestReadWithProgress)
                                // 重试可能是重试下载，也可能是重试导出；按当前进度决定。
                                MediaFileAction.RETRY -> when {
                                    resources.result == null ->
                                        startDownload(scope, resources, row, latestRead, latestReadWithProgress)
                                    resources.pending != null -> startExport(scope, resources, resolver)
                                    else -> chooseDestination()
                                }
                                MediaFileAction.CHOOSE_DESTINATION ->
                                    chooseDestination()
                                MediaFileAction.EXPORT -> startExport(scope, resources, resolver)
                                MediaFileAction.BLOCKED -> Unit
                            }
                        }
                    },
                    onCancel = { resources.cancel() },
                )
                resources.notice?.let { Text(it, style = type.footnote, color = colors.destructive) }
            }
        },
        confirmButton = { TextButton(onClick = ::dismiss) { Text(tr("关闭")) } },
    )
}

/**
 * 阶段 1：有界下载 + 校验。宿主 [read] / [readWithProgress] 自带账号/代际校验与 wire 锁。
 *
 * 进度回调来自 `MessageFileReader` 的后台轮询线程，所以用 conflated channel 把最新
 * 比例送到本协程的调度器（主线程）再喂状态机；下载返回后立刻关闭 channel，状态机在
 * 非下载阶段会忽略迟到的 [MediaDownloadEvent.Progress]。
 */
private fun startDownload(
    scope: CoroutineScope,
    resources: FileDialogResources,
    row: ChatRow,
    read: suspend (ChatRow) -> MessageFileReader.Result,
    readWithProgress: (suspend (ChatRow, (Float) -> Unit) -> MessageFileReader.Result)?,
) {
    if (resources.closed || resources.download.busy) return
    if (resources.download.phase == MediaDownloadPhase.UNAVAILABLE) return
    resources.send(MediaDownloadEvent.BeginDownload())
    resources.notice = null
    resources.downloadJob = scope.launch {
        var received: MessageFileReader.Result? = null
        val fractions = Channel<Float>(Channel.CONFLATED)
        val pump = launch {
            for (fraction in fractions) {
                if (resources.closed) break
                resources.send(MediaDownloadEvent.Progress(fraction))
            }
        }
        try {
            received = if (readWithProgress != null) {
                readWithProgress(row) { fraction -> fractions.trySend(fraction) }
            } else {
                read(row)
            }
            ensureActive()
            if (!resources.closed && resources.started) {
                resources.result = received
                received = null // Ownership moves to FileDialogResources.
                resources.send(MediaDownloadEvent.DownloadVerified)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MessageFileReader.Rejected) {
            resources.send(MediaDownloadEvent.Fail(tr("文件暂不可用：可能已过期或连接已切换。")))
        } catch (_: Exception) {
            resources.send(MediaDownloadEvent.Fail(tr("文件下载或校验失败，请稍后重试。")))
        } finally {
            fractions.close()
            pump.cancel()
            received?.close()
            // 被 ON_STOP / 取消打断时不能停在「准备下载」。
            if (resources.download.busy) resources.send(MediaDownloadEvent.Cancel)
        }
    }
}

/** 阶段 2：把临时文件写入用户选定的 SAF 位置（64KiB 流式，校验总字节）。 */
private fun startExport(
    scope: CoroutineScope,
    resources: FileDialogResources,
    resolver: ContentResolver,
) {
    val result = resources.result ?: return
    val destination = resources.pending ?: return
    if (resources.closed || resources.download.busy) return
    // Ownership moves from pending to this export's cleanup path.
    resources.pending = null
    resources.send(MediaDownloadEvent.BeginSaving)
    resources.notice = null
    resources.exportJob = scope.launch {
        var completed = false
        try {
            withContext(Dispatchers.IO) {
                resolver.openOutputStream(destination, "w")?.use { output ->
                    result.file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            total += count
                        }
                        check(total == result.bytes)
                        output.flush()
                    }
                } ?: error("Destination unavailable")
                currentCoroutineContext().ensureActive()
            }
            ensureActive()
            if (!resources.closed) {
                completed = true
                resources.exported = true
                resources.send(MediaDownloadEvent.Saved)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            resources.send(MediaDownloadEvent.Fail(tr("导出失败，已尝试清理未完成的文件。")))
        } finally {
            if (!completed) withContext(NonCancellable + Dispatchers.IO) {
                FileDocumentCleanup.removeNow(resolver, destination)
            }
            if (resources.download.busy) resources.send(MediaDownloadEvent.Cancel)
        }
    }
}

private class FileDialogResources(
    private val resolver: ContentResolver,
    availability: MediaDownloadAvailability,
) : AutoCloseable {
    var result by mutableStateOf<MessageFileReader.Result?>(null)
    var download by mutableStateOf(
        when (availability) {
            is MediaDownloadAvailability.Unavailable -> MediaDownloadState(
                phase = MediaDownloadPhase.UNAVAILABLE,
                unavailableReason = availability.reason,
            )
            MediaDownloadAvailability.Ready -> MediaDownloadState()
        },
    )
    var waitingPicker by mutableStateOf(false)
    var started by mutableStateOf(false)
    var closed by mutableStateOf(false)
    var pending by mutableStateOf<Uri?>(null)
    var exported by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)
    var downloadJob: Job? = null
    var exportJob: Job? = null

    fun send(event: MediaDownloadEvent) {
        download = MediaDownloadMachine.reduce(download, event)
    }

    fun cancel() {
        downloadJob?.cancel()
        exportJob?.cancel()
        send(MediaDownloadEvent.Cancel)
    }

    override fun close() {
        if (closed) return
        closed = true
        downloadJob?.cancel()
        exportJob?.cancel()
        pending?.let { FileDocumentCleanup.remove(resolver, it) }
        pending = null
        val previous = result
        result = null
        previous?.close()
    }
}

/** Cleanup survives composition cancellation; it only receives newly created documents. */
private object FileDocumentCleanup {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun remove(resolver: ContentResolver, uri: Uri) { scope.launch { removeNow(resolver, uri) } }
    fun removeNow(resolver: ContentResolver, uri: Uri) {
        try { DocumentsContract.deleteDocument(resolver, uri) } catch (_: Exception) { /* Best effort. */ }
    }
}
