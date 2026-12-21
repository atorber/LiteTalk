package dev.agentwechat.litetalk.channels

import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun interface ChannelsPlaybackTransport {
    suspend fun download(control: ByteArray): ChannelsPlaybackReader.Result
}

/**
 * 视频号视频播放面板：下载 → 校验 → VideoView 播放 + 保存到文件。
 * 与 iOS `ChannelsPlaybackPanel` 的差异（已记录在 PARITY）：没有流式预播/后台播放，
 * 下载完成后才起播；离开面板即停止并删除暂存文件。
 */
@Composable
internal fun ChannelsPlaybackPanel(
    title: String,
    source: ChannelsPlayback.Source,
    transport: ChannelsPlaybackTransport,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var attempt by remember(source) { mutableIntStateOf(0) }
    var loading by remember(source) { mutableStateOf(true) }
    var error by remember(source) { mutableStateOf<String?>(null) }
    var result by remember(source) { mutableStateOf<ChannelsPlaybackReader.Result?>(null) }
    var prepared by remember(source) { mutableStateOf(false) }
    var playing by remember(source) { mutableStateOf(false) }
    var saved by remember(source) { mutableStateOf<String?>(null) }
    var view by remember(source) { mutableStateOf<VideoView?>(null) }

    LaunchedEffect(source, attempt) {
        result?.close()
        result = null
        error = null
        prepared = false
        playing = false
        saved = null
        loading = true
        try {
            result = transport.download(ChannelsPlayback.control(source))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: tr("暂时无法下载视频")
        } finally {
            loading = false
        }
    }
    DisposableEffect(source) {
        onDispose { result?.close() }
    }
    BackHandler(onBack = onBack)

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        val current = result
        if (uri == null || current == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { output ->
                        current.file.inputStream().use { input -> input.copyTo(output) }
                        true
                    } ?: false
                }
            }.getOrDefault(false)
            saved = if (ok) tr("已保存到文件") else tr("保存失败")
        }
    }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = title, onBack = onBack)
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(PyDim.pagePadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                loading -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.fillMaxWidth(0.06f))
                    Text(tr("正在下载视频…"), style = type.subheadline, color = colors.secondaryText)
                }
                error != null -> {
                    Text(error.orEmpty(), style = type.subheadline, color = colors.secondaryText)
                    PyPrimaryButton(text = tr("重试"), onClick = { attempt += 1 }, modifier = Modifier.fillMaxWidth())
                }
                result != null -> {
                    val current = result!!
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(12.dp)).background(Color.Black),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                setVideoPath(current.file.absolutePath)
                                setOnPreparedListener {
                                    prepared = true
                                    start()
                                    playing = true
                                }
                                setOnCompletionListener { playing = false }
                                setOnErrorListener { _, _, _ ->
                                    error = tr("视频无法播放")
                                    true
                                }
                                view = this
                            }
                        },
                        onRelease = { it.stopPlayback() },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PySecondaryButton(
                            text = if (playing) tr("暂停") else tr("播放"),
                            onClick = {
                                val player = view ?: return@PySecondaryButton
                                if (playing) {
                                    player.pause()
                                    playing = false
                                } else {
                                    if (prepared && player.duration > 0 && player.currentPosition >= player.duration - 200) player.seekTo(0)
                                    player.start()
                                    playing = true
                                }
                            },
                            enabled = prepared,
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = tr("保存到文件"),
                            onClick = { saver.launch("channels-${source.serverId}.mp4") },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    saved?.let { Text(it, style = type.footnote, color = colors.secondaryText) }
                    Text(
                        tr("视频号视频下载后会先校验长度与摘要，校验通过才播放；暂存文件在离开本页时删除。"),
                        style = type.footnote,
                        color = colors.tertiaryText,
                    )
                }
            }
        }
    }
}