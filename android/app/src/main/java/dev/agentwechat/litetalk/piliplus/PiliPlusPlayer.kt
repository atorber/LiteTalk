package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.media3.exoplayer.ExoPlayer
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay

/**
 * 视频播放器：AndroidX Media3 (ExoPlayer) 内核。
 *
 * 与 iOS `PiliPlusPlayerView` 对齐本批范围：渐进流（durl）播放 + 播放/暂停/进度 + 倍速；
 * DASH/清晰度切换由视频页完成，这里只消费 [stream] 已解析出的直链。
 * B 站直链需要 Referer / UA 请求头，由 [PiliExoPlayerHost] 的 `DefaultHttpDataSource` 注入。
 */

/** 可选倍速档位（离散点击切换，避免滑动手势误触）。 */
private val piliPlaybackSpeeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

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
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    var seekTo by remember { mutableStateOf<Int?>(null) }
    var speedIndex by remember { mutableIntStateOf(1) }

    val spec = remember(stream) {
        stream?.let { PiliMedia3Planner.classifyHttpStream(it.url, it.headers) }
    }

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
        PiliExoPlayerHost(
            spec = spec,
            modifier = Modifier.fillMaxSize(),
            autoPlay = autoPlay,
            speed = piliPlaybackSpeeds[speedIndex],
            useController = false,
            onPlayerChanged = { exo ->
                player = exo
                playing = exo?.isPlaying ?: false
            },
            onEnded = {
                playing = false
                onEnded()
            },
            onError = { onError(it) },
        )
        LaunchedEffect(stream.url, player) {
            while (true) {
                val exo = player
                if (exo != null) {
                    if (duration == 0 && exo.duration > 0) duration = exo.duration.toInt()
                    position = exo.currentPosition.toInt()
                    playing = exo.isPlaying
                    if (seekTo != null) {
                        exo.seekTo(seekTo!!.toLong())
                        seekTo = null
                    }
                }
                delay(500)
            }
        }
        Row(
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.5f))
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = {
                val exo = player ?: return@IconButton
                if (exo.isPlaying) {
                    exo.pause()
                    playing = false
                } else {
                    exo.play()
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
            Text(
                text = piliPlaybackSpeeds[speedIndex].let { if (it == 1f) "倍速" else "${it}x" },
                color = Color.White,
                style = PyTheme.type.caption,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { speedIndex = (speedIndex + 1) % piliPlaybackSpeeds.size }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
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
