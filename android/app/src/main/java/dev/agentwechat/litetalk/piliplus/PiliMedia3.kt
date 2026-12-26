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
import androidx.media3.extractor.DefaultExtractorsFactory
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

/**
 * 播放来源描述：
 * - [DashTracks]：B 站 DASH 直链分轨（`.m4s` 等），**不是** MPD 清单，用
 *   `ProgressiveMediaSource` 分别承载再经 `MergingMediaSource` 合并；
 * - [DashManifest]：真正的 `.mpd` 清单，才使用 `DashMediaSource`；
 * - [Progressive]：渐进流（mp4 / durl，以及 FLV 也没问题，MIME 可选）；
 * - [Hls]：直播 HLS。
 */
internal sealed interface PiliMediaSourceSpec {
    data class LocalFile(val path: String) : PiliMediaSourceSpec

    data class Progressive(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String? = null,
    ) : PiliMediaSourceSpec

    data class DashTracks(
        val videoUrl: String,
        val audioUrl: String?,
        val headers: Map<String, String> = emptyMap(),
    ) : PiliMediaSourceSpec

    data class DashManifest(val url: String, val headers: Map<String, String> = emptyMap()) : PiliMediaSourceSpec

    data class Hls(val url: String, val headers: Map<String, String> = emptyMap()) : PiliMediaSourceSpec
}

/** 建源计划种类：宿主单测据此断言“DASH 直链不会生成 DashMediaSource”。 */
internal enum class PiliSourceKind {
    LOCAL_FILE,
    PROGRESSIVE_HTTP,
    HLS,
    /** 音视频分离的直链分轨，经 ProgressiveMediaSource + MergingMediaSource 合并。 */
    DASH_DIRECT_TRACKS,
    /** 真正的 MPD 清单，唯一使用 DashMediaSource 的分支。 */
    DASH_MANIFEST,
}

internal data class PiliSourcePlan(
    val kind: PiliSourceKind,
    val primaryUrl: String,
    val secondaryUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
) {
    val usesDashMediaSource: Boolean get() = kind == PiliSourceKind.DASH_MANIFEST
}

/**
 * 纯逻辑建源规划（零 Android 依赖，可宿主单测断言）：
 * - B 站 DASH 响应里的 `baseUrl` 是分片直链（通常 `.m4s`），必须映射为
 *   [PiliSourceKind.DASH_DIRECT_TRACKS] 而非 `DashMediaSource`；
 * - 只有路径以 `.mpd` 结尾（查询/片段前）才视为 MPD 清单；
 * - 直播/点播 HTTP URL 按扩展名区分 HLS / FLV / 普通渐进流。
 */
internal object PiliMedia3Planner {
    fun isMpdUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".mpd")
    }

    fun isHlsUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".m3u8") || path.contains(".m3u8/")
    }

    fun isFlvUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".flv")
    }

    /** DASH 分轨 URL → 正确的建源 spec；仅真正的 `.mpd` 单清单才使用 DashMediaSource。 */
    fun dashSpec(
        videoUrl: String,
        audioUrl: String?,
        headers: Map<String, String>,
    ): PiliMediaSourceSpec =
        if (isMpdUrl(videoUrl) && audioUrl.isNullOrBlank()) {
            PiliMediaSourceSpec.DashManifest(videoUrl, headers)
        } else {
            PiliMediaSourceSpec.DashTracks(videoUrl, audioUrl?.takeIf { it.isNotBlank() }, headers)
        }

    /** 直播 HLS/FLV 与普通直链的统一分类。 */
    fun classifyHttpStream(url: String, headers: Map<String, String>): PiliMediaSourceSpec = when {
        isHlsUrl(url) -> PiliMediaSourceSpec.Hls(url, headers)
        isFlvUrl(url) -> PiliMediaSourceSpec.Progressive(url, headers, mimeType = "video/x-flv")
        isMpdUrl(url) -> PiliMediaSourceSpec.DashManifest(url, headers)
        else -> PiliMediaSourceSpec.Progressive(url, headers)
    }

    fun plan(spec: PiliMediaSourceSpec): PiliSourcePlan = when (spec) {
        is PiliMediaSourceSpec.LocalFile -> PiliSourcePlan(
            kind = PiliSourceKind.LOCAL_FILE,
            primaryUrl = spec.path,
        )
        is PiliMediaSourceSpec.Progressive -> PiliSourcePlan(
            kind = PiliSourceKind.PROGRESSIVE_HTTP,
            primaryUrl = spec.url,
            headers = spec.headers,
            mimeType = spec.mimeType,
        )
        is PiliMediaSourceSpec.Hls -> PiliSourcePlan(
            kind = PiliSourceKind.HLS,
            primaryUrl = spec.url,
            headers = spec.headers,
        )
        is PiliMediaSourceSpec.DashTracks -> PiliSourcePlan(
            kind = PiliSourceKind.DASH_DIRECT_TRACKS,
            primaryUrl = spec.videoUrl,
            secondaryUrl = spec.audioUrl,
            headers = spec.headers,
        )
        is PiliMediaSourceSpec.DashManifest -> PiliSourcePlan(
            kind = PiliSourceKind.DASH_MANIFEST,
            primaryUrl = spec.url,
            headers = spec.headers,
        )
    }
}

internal object PiliMedia3 {
    /** Session Cookie/Referer headers must never be replayed over an https→http downgrade. */
    internal const val ALLOW_CROSS_PROTOCOL_REDIRECTS = false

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
            // Never downgrade https->http while replaying Cookie/Referer headers.
            // Cross-protocol redirects stay disabled (Media3 default) so session
            // credentials cannot leak in cleartext on a CDN redirect.
            .setAllowCrossProtocolRedirects(ALLOW_CROSS_PROTOCOL_REDIRECTS)
            .apply { if (props.isNotEmpty()) setDefaultRequestProperties(props) }
    }

    fun fileFactory(context: Context): DefaultDataSource.Factory = DefaultDataSource.Factory(context)

    /** 手势关闭时控制器保持常显（不响应触摸隐藏）；开启时按默认 5s 自动隐藏。 */
    fun controllerShowTimeoutMs(gesturesEnabled: Boolean): Int = if (gesturesEnabled) 5_000 else 0

    fun buildSource(context: Context, spec: PiliMediaSourceSpec): MediaSource = when (spec) {
        is PiliMediaSourceSpec.LocalFile ->
            ProgressiveMediaSource.Factory(fileFactory(context))
                .createMediaSource(MediaItem.fromUri(Uri.fromFile(File(spec.path))))

        is PiliMediaSourceSpec.Progressive -> {
            val item = MediaItem.Builder().setUri(spec.url).apply {
                spec.mimeType?.let { setMimeType(it) }
            }.build()
            ProgressiveMediaSource.Factory(httpFactory(spec.headers), DefaultExtractorsFactory())
                .createMediaSource(item)
        }

        is PiliMediaSourceSpec.Hls ->
            HlsMediaSource.Factory(httpFactory(spec.headers))
                .createMediaSource(MediaItem.fromUri(spec.url))

        is PiliMediaSourceSpec.DashTracks -> {
            // B 站 DASH 分轨直链是 fMP4 媒体流，不是 MPD 清单；不能用 DashMediaSource。
            // 用 ProgressiveMediaSource 分别承载视频/音频轨，再用 MergingMediaSource 合并。
            // DefaultExtractorsFactory 会按内容自动识别 fragmented MP4。
            val videoFactory = ProgressiveMediaSource.Factory(httpFactory(spec.headers), DefaultExtractorsFactory())
            val video = videoFactory.createMediaSource(
                MediaItem.Builder()
                    .setUri(spec.videoUrl)
                    .setMimeType("video/mp4")
                    .build(),
            )
            val audio = spec.audioUrl?.let { audioUrl ->
                val audioFactory = ProgressiveMediaSource.Factory(httpFactory(spec.headers), DefaultExtractorsFactory())
                audioFactory.createMediaSource(
                    MediaItem.Builder()
                        .setUri(audioUrl)
                        .setMimeType("audio/mp4")
                        .build(),
                )
            }
            if (audio != null) MergingMediaSource(video, audio) else video
        }

        is PiliMediaSourceSpec.DashManifest -> {
            val dashFactory = DashMediaSource.Factory(httpFactory(spec.headers))
            dashFactory.createMediaSource(MediaItem.fromUri(spec.url))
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
    gesturesEnabled: Boolean = true,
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
                this.setControllerHideOnTouch(gesturesEnabled)
                this.controllerShowTimeoutMs = PiliMedia3.controllerShowTimeoutMs(gesturesEnabled)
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
