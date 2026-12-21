package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * 视频播放器：`VideoView` + 播放 / 暂停 / 进度。
 *
 * 与 iOS `PiliPlusPlayerView` 对齐本批范围：只做 durl 直链渐进式播放，
 * 不做横屏全屏 / 画中画 / 弹幕覆盖；清晰度切换由视频页替换 [stream] 完成。
 * B 站直链需要 Referer 与 UA 请求头，因此用 `setVideoURI(uri, headers)`。
 */

/**
 * 内嵌播放器。
 *
 * - [stream]：当前播放流（切换分 P / 清晰度后替换即重新加载）；
 * - [modifier]：外层修饰，默认 16:9 画幅；
 * - [autoPlay]：流就绪后是否自动播放；
 * - [onEnded]：播放完成；
 * - [onError]：播放出错，参数为已翻译的提示文案。
 */
@Composable
internal fun PiliPlayerView(
    stream: PiliPlayStream?,
    modifier: Modifier = Modifier,
    autoPlay: Boolean = true,
    onEnded: () -> Unit = {},
    onError: (String) -> Unit = {},
) {
    var playing by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    var seekTo by remember { mutableStateOf<Int?>(null) }
    var videoView by remember { mutableStateOf<android.widget.VideoView?>(null) }

    Box(
        modifier = modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(PyDim.smallCorner))
            .background(Color.Black),
    ) {
        if (stream == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr("暂无可播放的视频流"), color = Color.White, style = PyTheme.type.footnote)
            }
            return@Box
        }
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                android.widget.VideoView(ctx).apply {
                    videoView = this
                    setOnPreparedListener { mp ->
                        duration = mp.duration
                        loading = false
                        if (autoPlay) {
                            start()
                            playing = true
                        }
                    }
                    setOnCompletionListener { playing = false; onEnded() }
                    setOnErrorListener { _, what, _ ->
                        loading = false
                        playing = false
                        onError(tr("播放出错（{0}）", what))
                        true
                    }
                }
            },
            onRelease = { it.stopPlayback() },
            update = { view ->
                val tag = view.tag as? String
                if (tag != stream.url) {
                    view.tag = stream.url
                    loading = true
                    position = 0
                    duration = 0
                    view.setVideoURI(android.net.Uri.parse(stream.url), stream.headers)
                    if (autoPlay) view.start()
                }
                if (seekTo != null) {
                    view.seekTo(seekTo!!)
                    seekTo = null
                }
            },
        )
        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(tr("正在加载视频…"), color = Color.White, style = PyTheme.type.footnote)
            }
        }
        LaunchedEffect(stream.url) {
            while (true) {
                val view = videoView
                if (view != null) {
                    if (duration == 0 && view.duration > 0) duration = view.duration
                    position = view.currentPosition
                }
                kotlinx.coroutines.delay(500)
            }
        }
        Row(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                val view = videoView ?: return@IconButton
                if (view.isPlaying) {
                    view.pause()
                    playing = false
                } else {
                    view.start()
                    playing = true
                }
            }) {
                Icon(if (playing) PyIcons.pause else PyIcons.play, contentDescription = tr("播放"))
            }
            Text(
                text = PiliFormat.duration(position / 1000) + " / " + PiliFormat.duration(duration / 1000),
                color = Color.White,
                style = PyTheme.type.caption,
            )
            Spacer(Modifier.weight(1f))
            Slider(
                value = if (duration > 0) position.toFloat() / duration else 0f,
                onValueChange = { f -> seekTo = (f * duration).toInt() },
                modifier = Modifier.weight(2f),
            )
        }
    }
}

/** 独立播放器页（由视频页复用）。 */
@Composable
internal fun PiliPlayerScreen(
    stream: PiliPlayStream?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("播放"), onBack = onBack)
        PiliPlayerView(stream = stream, modifier = Modifier.fillMaxWidth())
    }
}
