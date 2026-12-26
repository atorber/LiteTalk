package dev.agentwechat.litetalk.piliplus

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import java.io.File

/**
 * Media3 (ExoPlayer) 桥接层：把一个「播放来源」描述转换成 `MediaSource`，
 * 并用一个共享的 Compose 宿主承载 `PlayerView` + `ExoPlayer`。
 *
 * 旧子系统（`PiliVideoDetailScreen` / `PiliLiveRoomScreen`）与新子系统（`PiliPlayerView`）
 * 都复用这里，保证自定义请求头（Referer / UA / Cookie）与生命周期（`release()`）一致。
 */

/** 播放来源描述：本地文件 / 渐进流 / DASH / 直播 HLS / FLV（渐进式 flv 也走 Progressive）。 */
internal sealed interface PiliMediaSourceSpec {
    data class LocalFile(val path: String) : PiliMediaSourceSpec

    data class Progressive(val url: String, val headers: Map<String, String> = emptyMap()) : PiliMediaSourceSpec

    data class Dash(val videoUrl: String, val audioUrl: String?, val headers: Map<String, String> = emptyMap()) : PiliMediaSourceSpec

    data class Hls(val url: String, val headers: Map<String, String> = emptyMap()) : PiliMediaSourceSpec
}

internal object PiliMedia3 {

    /** 带自定义请求头（Referer / Cookie / UA）的 HTTP 数据源工厂。 */
    fun httpFactory(headers: Map<String, String>): DefaultHttpDataSource.Factory {
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: PiliHttpConstants.browserUserAgent
        val props = HashMap<String, String>()
        for ((k, v) in headers) {
            if (!k.equals("User-Agent", ignoreCase = true)) props[k] = v
        }
        return DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setAllowCrossProtocolRedirects(true)
            .apply { if (props.isNotEmpty()) setDefaultRequestProperties(props) }
    }

    fun fileFactory(context: Context): DefaultDataSource.Factory = DefaultDataSource.Factory(context)

    fun buildSource(context: Context, spec: PiliMediaSourceSpec): MediaSource = when (spec) {
        is PiliMediaSourceSpec.LocalFile ->
            ProgressiveMediaSource.Factory(fileFactory(context))
                .createMediaSource(MediaItem.fromUri(Uri.fromFile(File(spec.path))))

        is PiliMediaSourceSpec.Progressive ->
            ProgressiveMediaSource.Factory(httpFactory(spec.headers))
                .createMediaSource(MediaItem.fromUri(spec.url))

        is PiliMediaSourceSpec.Hls ->
            HlsMediaSource.Factory(httpFactory(spec.headers))
                .createMediaSource(MediaItem.fromUri(spec.url))

        is PiliMediaSourceSpec.Dash -> {
            val dashFactory = DashMediaSource.Factory(httpFactory(spec.headers))
            val video = dashFactory.createMediaSource(MediaItem.fromUri(spec.videoUrl))
            val audio = spec.audioUrl?.let { dashFactory.createMediaSource(MediaItem.fromUri(it)) }
            if (audio != null) MergingMediaSource(video, audio) else video
        }
    }
}

/**
 * Media3 播放器宿主：内部管理 [ExoPlayer] 的创建、源切换与释放。
 *
 * - [spec]：播放来源，变化时重建 `MediaSource` 并从头播放；
 * - [onPlayerChanged]：把 `ExoPlayer` 引用交给调用方（用于时钟同步 / seek / pause）；
 * - [onEnded] / [onError]：播放完成与出错回调。
 */
@Composable
internal fun PiliExoPlayerHost(
    spec: PiliMediaSourceSpec?,
    modifier: Modifier = Modifier,
    autoPlay: Boolean = true,
    speed: Float = 1f,
    useController: Boolean = true,
    onPlayerChanged: (ExoPlayer?) -> Unit = {},
    onEnded: () -> Unit = {},
    onError: (String) -> Unit = {},
) {
    val context = LocalContext.current
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    val currentOnEnded by rememberUpdatedState(onEnded)
    val currentOnError by rememberUpdatedState(onError)

    fun rebuildSource(exo: ExoPlayer, current: PiliMediaSourceSpec) {
        exo.setMediaSource(PiliMedia3.buildSource(context, current), 0L)
        exo.prepare()
        if (autoPlay) exo.play()
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PlayerView(ctx).apply {
                this.useController = useController
                val exo = ExoPlayer.Builder(ctx).build().apply {
                    setPlaybackSpeed(speed)
                    addListener(object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) {
                            currentOnError(error.errorCodeName ?: error.message ?: "播放出错")
                        }

                        override fun onPlaybackStateChanged(playbackState: Int) {
                            if (playbackState == Player.STATE_ENDED) currentOnEnded()
                        }
                    })
                }
                this.player = exo
                player = exo
                onPlayerChanged(exo)
                spec?.let { rebuildSource(exo, it) }
            }
        },
        onRelease = { pv ->
            val exo = pv.player
            pv.player = null
            exo?.release()
            player = null
            onPlayerChanged(null)
        },
    )

    androidx.compose.runtime.LaunchedEffect(spec) {
        val exo = player ?: return@LaunchedEffect
        spec?.let { rebuildSource(exo, it) }
    }

    androidx.compose.runtime.LaunchedEffect(speed, player) {
        player?.setPlaybackSpeed(speed)
    }
}