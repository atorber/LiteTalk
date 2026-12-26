package dev.agentwechat.litetalk.discover

import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Build
import android.util.Base64
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.min

/**
 * WeChat Channels (视频号) / Top Story (看一看) real-time prefix-decrypted streaming
 * [MediaDataSource]. Fetches remote chunks over HTTPS Range requests and transparently
 * XOR-decrypts the first 128 KiB prefix using the Rust-derived keystream without
 * waiting for a full-file download or using cleartext loopback HTTP.
 */
internal class FinderPrefixMediaDataSource private constructor(
    private val remoteUrl: String,
    private val totalLength: Long,
    private val supportsRanges: Boolean,
    private val initialChunk: ByteArray,
    private val activeKeystream: ByteArray?,
) : MediaDataSource() {

    private val lock = Any()
    private val chunkCache = LinkedHashMap<Long, ByteArray>(MAX_CACHED_CHUNKS, 0.75f, true)
    @Volatile
    private var closed = false

    override fun getSize(): Long = totalLength

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed) return -1
        if (position < 0 || size == 0) return 0
        if (totalLength in 0..position) return -1

        // Fast path: satisfied completely by the already-decrypted initial probe chunk.
        if (position < initialChunk.size) {
            val avail = (initialChunk.size - position.toInt()).coerceAtLeast(0)
            val toCopy = min(size, avail)
            if (toCopy > 0) {
                System.arraycopy(initialChunk, position.toInt(), buffer, offset, toCopy)
                return toCopy
            }
        }

        if (!supportsRanges) {
            // Non-ranged server already delivered the full payload in initialChunk.
            return -1
        }

        val chunkIndex = position / CHUNK_SIZE
        val chunkStart = chunkIndex * CHUNK_SIZE
        val chunkData = getOrFetchChunk(chunkIndex, chunkStart) ?: return -1
        val localOffset = (position - chunkStart).toInt()
        if (localOffset >= chunkData.size) return -1
        val toCopy = min(size, chunkData.size - localOffset)
        System.arraycopy(chunkData, localOffset, buffer, offset, toCopy)
        return toCopy
    }

    private fun getOrFetchChunk(chunkIndex: Long, chunkStart: Long): ByteArray? {
        synchronized(lock) {
            chunkCache[chunkIndex]?.let { return it }
        }
        val endInclusive = if (totalLength > 0) {
            min(chunkStart + CHUNK_SIZE - 1, totalLength - 1)
        } else {
            chunkStart + CHUNK_SIZE - 1
        }
        if (endInclusive < chunkStart) return null

        val fetched = fetchRange(remoteUrl, chunkStart, endInclusive) ?: return null
        val ks = activeKeystream
        if (ks != null && chunkStart < ks.size) {
            val maxIdx = min(fetched.size.toLong(), ks.size - chunkStart).toInt()
            for (i in 0 until maxIdx) {
                val ksIdx = (chunkStart + i).toInt()
                fetched[i] = (fetched[i].toInt() xor ks[ksIdx].toInt()).toByte()
            }
        }

        synchronized(lock) {
            if (!closed) {
                chunkCache[chunkIndex] = fetched
                while (chunkCache.size > MAX_CACHED_CHUNKS) {
                    val oldest = chunkCache.entries.iterator().next().key
                    chunkCache.remove(oldest)
                }
            }
        }
        return fetched
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            chunkCache.clear()
        }
    }

    companion object {
        private const val CHUNK_SIZE = 256 * 1024L // 256 KiB per Range fetch
        private const val PROBE_END = 65_535L      // 64 KiB initial probe
        private const val MAX_CACHED_CHUNKS = 32   // Up to 8 MiB LRU cache
        private const val USER_AGENT = "MicroMessenger/8.0.81 CFNetwork Darwin"
        private const val REFERER = "https://channels.weixin.qq.com/"

        fun open(remoteUrl: String, keystream: ByteArray?): Result<FinderPrefixMediaDataSource> = runCatching {
            val conn = (URL(remoteUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Range", "bytes=0-$PROBE_END")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Referer", REFERER)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IOException("视频下载失败 ($code)")
                }
                val xErrno = conn.getHeaderField("x-errno")?.trim().orEmpty()
                if (xErrno.isNotEmpty() && xErrno != "0") {
                    throw IOException("视频下载受限 (x-errno=$xErrno)")
                }
                val probeBytes = readAllBounded(conn.inputStream, 16 * 1024 * 1024)
                val supportsRanges = code == HttpURLConnection.HTTP_PARTIAL
                val totalLen = parseTotalLength(conn, probeBytes.size.toLong())

                val decrypted = probeBytes.copyOf()
                var activeKs: ByteArray? = null
                if (keystream != null && keystream.isNotEmpty() && !looksLikeMp4Header(probeBytes)) {
                    val n = min(decrypted.size, keystream.size)
                    for (i in 0 until n) {
                        decrypted[i] = (decrypted[i].toInt() xor keystream[i].toInt()).toByte()
                    }
                    activeKs = keystream
                }
                if (decrypted.size < 16 || looksLikeHtmlOrTextError(decrypted) || !looksLikePlayableContainer(decrypted)) {
                    throw IOException("视频解密校验失败（链接可能已过期）")
                }

                FinderPrefixMediaDataSource(
                    remoteUrl = remoteUrl,
                    totalLength = totalLen,
                    supportsRanges = supportsRanges,
                    initialChunk = decrypted,
                    activeKeystream = activeKs,
                )
            } finally {
                conn.disconnect()
            }
        }

        private fun fetchRange(url: String, start: Long, endInclusive: Long): ByteArray? {
            return runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                    setRequestProperty("Range", "bytes=$start-$endInclusive")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Referer", REFERER)
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) return@runCatching null
                    readAllBounded(conn.inputStream, (CHUNK_SIZE + 65_536).toInt())
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }

        private fun readAllBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, min(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray()
        }

        private fun parseTotalLength(conn: HttpURLConnection, fallbackCount: Long): Long {
            val contentRange = conn.getHeaderField("Content-Range")
            if (!contentRange.isNullOrBlank()) {
                val slash = contentRange.lastIndexOf('/')
                if (slash >= 0 && slash + 1 < contentRange.length) {
                    val parsed = contentRange.substring(slash + 1).trim().toLongOrNull()
                    if (parsed != null && parsed > 0) return parsed
                }
            }
            val cl = conn.contentLengthLong
            return if (cl > 0) cl else fallbackCount
        }

        private fun looksLikeMp4Header(data: ByteArray): Boolean {
            if (data.size < 12) return false
            val box = String(data, 4, 4, Charsets.ISO_8859_1)
            return box == "ftyp" || box == "moov" || box == "mdat" || box == "wide" ||
                box == "free" || box == "skip" || box == "styp" || box == "pdin" || box == "uuid"
        }

        private fun looksLikePlayableContainer(data: ByteArray): Boolean {
            if (looksLikeMp4Header(data)) return true
            if (data.size >= 4) {
                // FLV
                if (data[0] == 'F'.code.toByte() && data[1] == 'L'.code.toByte() && data[2] == 'V'.code.toByte()) {
                    return true
                }
                // WebM / Matroska EBML header 0x1A 0x45 0xDF 0xA3
                if ((data[0].toInt() and 0xFF) == 0x1A &&
                    (data[1].toInt() and 0xFF) == 0x45 &&
                    (data[2].toInt() and 0xFF) == 0xDF &&
                    (data[3].toInt() and 0xFF) == 0xA3
                ) {
                    return true
                }
                // MPEG-TS sync byte
                if ((data[0].toInt() and 0xFF) == 0x47 && data.size >= 189 && (data[188].toInt() and 0xFF) == 0x47) {
                    return true
                }
            }
            return false
        }

        private fun looksLikeHtmlOrTextError(data: ByteArray): Boolean {
            val head = String(data, 0, min(64, data.size), Charsets.UTF_8).trimStart().lowercase()
            return head.startsWith("<html") || head.startsWith("<!doctype") || head.startsWith("{\"") || head.startsWith("<?xml")
        }
    }
}

/**
 * Reusable Compose streaming video player for Channels (视频号) and Top Story (看一看).
 * Uses Rust `finder_prefix_keystream` + [FinderPrefixMediaDataSource] for instant
 * prefix-decrypted streaming playback, with automatic fallback to `finder_prepare_video`.
 */
@Composable
internal fun FinderStreamingVideoPlayer(
    mediaUrl: String,
    decodeKey: String?,
    featureCall: suspend (JSONObject) -> JSONObject,
    modifier: Modifier = Modifier,
    onFeedback: (String) -> Unit = {},
) {
    val type = PyTheme.type

    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var dataSource by remember { mutableStateOf<FinderPrefixMediaDataSource?>(null) }
    var surfaceHolder by remember { mutableStateOf<SurfaceHolder?>(null) }
    var surfaceReady by remember { mutableStateOf(false) }

    var loading by remember(mediaUrl, decodeKey) { mutableStateOf(true) }
    var streamModeLabel by remember(mediaUrl, decodeKey) { mutableStateOf("正在准备边下边播…") }
    var errorMessage by remember(mediaUrl, decodeKey) { mutableStateOf<String?>(null) }
    var isPaused by remember(mediaUrl, decodeKey) { mutableStateOf(false) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var seekHudText by remember { mutableStateOf<String?>(null) }
    var positionMs by remember(mediaUrl, decodeKey) { mutableIntStateOf(0) }
    var durationMs by remember(mediaUrl, decodeKey) { mutableIntStateOf(0) }

    fun releasePlayer() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.reset()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching { dataSource?.close() }
        dataSource = null
    }

    // Load & bind stream whenever mediaUrl/decodeKey or Surface readiness changes.
    LaunchedEffect(mediaUrl, decodeKey, surfaceReady) {
        if (!surfaceReady || mediaUrl.isBlank()) return@LaunchedEffect
        releasePlayer()
        loading = true
        errorMessage = null
        streamModeLabel = "获取解密密钥流…"

        val preparedResult = runCatching {
            withContext(Dispatchers.IO) {
                val keyReply = runCatching {
                    featureCall(
                        JSONObject().apply {
                            put("action", "mobile_feature")
                            put("feature", "finder_prefix_keystream")
                            put(
                                "params",
                                JSONObject().apply {
                                    put("media_url", mediaUrl)
                                    if (!decodeKey.isNullOrBlank()) put("decode_key", decodeKey)
                                },
                            )
                        },
                    )
                }.getOrNull()

                val fv = keyReply?.optJSONObject("finderVideo")
                    ?: keyReply?.optJSONObject("data")?.optJSONObject("finderVideo")
                val normalizedUrl = fv?.optString("normalizedUrl").orEmpty().ifBlank { mediaUrl }
                val keystreamB64 = fv?.optString("keystreamBase64").orEmpty()
                val keystream = if (keystreamB64.isNotBlank() && keystreamB64 != "null") {
                    runCatching { Base64.decode(keystreamB64, Base64.DEFAULT) }.getOrNull()
                } else {
                    null
                }

                // Primary path: real-time prefix-decrypted streaming via MediaDataSource
                val dsResult = FinderPrefixMediaDataSource.open(normalizedUrl, keystream)
                if (dsResult.isSuccess) {
                    Pair(dsResult.getOrNull(), null as String?)
                } else {
                    // Fallback: Rust full-file decrypt cache (finder_prepare_video)
                    val prepReply = runCatching {
                        featureCall(
                            JSONObject().apply {
                                put("action", "mobile_feature")
                                put("feature", "finder_prepare_video")
                                put(
                                    "params",
                                    JSONObject().apply {
                                        put("media_url", mediaUrl)
                                        if (!decodeKey.isNullOrBlank()) put("decode_key", decodeKey)
                                    },
                                )
                            },
                        )
                    }.getOrNull()
                    val localPath = prepReply?.optJSONObject("finderVideo")?.optString("localPath")
                        ?: prepReply?.optJSONObject("data")?.optJSONObject("finderVideo")?.optString("localPath")
                        ?: ""
                    if (localPath.isNotBlank()) {
                        Pair(null, localPath)
                    } else {
                        throw dsResult.exceptionOrNull() ?: IOException("视频无法加载")
                    }
                }
            }
        }

        val prepared = preparedResult.getOrElse { err ->
            loading = false
            errorMessage = err.message ?: "视频加载失败"
            return@LaunchedEffect
        }
        val (streamDs, fallbackPath) = prepared
        val holder = surfaceHolder
        if (holder == null) {
            streamDs?.close()
            return@LaunchedEffect
        }

        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            setDisplay(holder)
            isLooping = true
            setOnPreparedListener { player ->
                loading = false
                durationMs = player.duration.coerceAtLeast(0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    runCatching { player.playbackParams = player.playbackParams.setSpeed(playbackSpeed) }
                }
                isPaused = false
                player.start()
            }
            setOnErrorListener { _, what, extra ->
                loading = false
                errorMessage = "视频播放失败 ($what/$extra)"
                true
            }
        }

        runCatching {
            if (streamDs != null) {
                dataSource = streamDs
                streamModeLabel = if (decodeKey.isNullOrBlank()) "实时流式播放" else "前缀实时解密 · 边下边播"
                mp.setDataSource(streamDs)
            } else if (!fallbackPath.isNullOrBlank()) {
                streamModeLabel = "本地解密缓存播放"
                mp.setDataSource(fallbackPath)
            }
            mediaPlayer = mp
            mp.prepareAsync()
        }.onFailure { err ->
            loading = false
            errorMessage = err.message ?: "播放器初始化失败"
            runCatching { mp.release() }
            runCatching { streamDs?.close() }
        }
    }

    // Apply playback speed dynamically
    LaunchedEffect(playbackSpeed, mediaPlayer) {
        val mp = mediaPlayer ?: return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                if (mp.isPlaying) {
                    mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed)
                }
            }
        }
    }

    // Poll playback progress for scrubber bar
    LaunchedEffect(mediaPlayer) {
        while (isActive) {
            val mp = mediaPlayer
            if (mp != null) {
                runCatching {
                    if (mp.isPlaying) {
                        positionMs = mp.currentPosition
                        if (durationMs <= 0) durationMs = mp.duration.coerceAtLeast(0)
                    }
                }
            }
            delay(400)
        }
    }

    DisposableEffect(Unit) {
        onDispose { releasePlayer() }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(236.dp)
            .background(Color.Black)
            .pointerInput(mediaUrl) {
                detectTapGestures(
                    onDoubleTap = {
                        val mp = mediaPlayer ?: return@detectTapGestures
                        runCatching {
                            if (mp.isPlaying) {
                                mp.pause()
                                isPaused = true
                            } else {
                                mp.start()
                                isPaused = false
                            }
                        }
                    },
                )
            }
            .pointerInput(mediaUrl) {
                var deltaMs = 0
                detectHorizontalDragGestures(
                    onDragStart = { deltaMs = 0 },
                    onHorizontalDrag = { _, dragAmount ->
                        deltaMs += (dragAmount * 120).toInt()
                        val sec = deltaMs / 1000
                        seekHudText = if (sec >= 0) "快进 +${sec}s" else "快退 ${sec}s"
                    },
                    onDragEnd = {
                        val mp = mediaPlayer
                        if (mp != null && deltaMs != 0) {
                            runCatching {
                                val target = (mp.currentPosition + deltaMs).coerceAtLeast(0)
                                mp.seekTo(target)
                                positionMs = target
                            }
                        }
                        seekHudText = null
                    },
                    onDragCancel = { seekHudText = null },
                )
            },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(
                        object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) {
                                surfaceHolder = h
                                surfaceReady = true
                            }

                            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                                surfaceHolder = h
                            }

                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                surfaceReady = false
                                surfaceHolder = null
                                releasePlayer()
                            }
                        },
                    )
                }
            },
        )

        if (loading) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                Text(streamModeLabel, style = type.caption, color = Color.White.copy(alpha = 0.85f))
            }
        }

        errorMessage?.let { err ->
            Text(
                text = err,
                style = type.footnote,
                color = Color(0xFFFF8A80),
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        if (isPaused && !loading && errorMessage == null) {
            Icon(
                imageVector = PyIcons.play,
                contentDescription = "已暂停",
                tint = Color.White.copy(alpha = 0.88f),
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(52.dp)
                    .clickable {
                        runCatching {
                            mediaPlayer?.start()
                            isPaused = false
                        }
                    },
            )
        }

        seekHudText?.let { hud ->
            Text(
                text = hud,
                style = type.headline,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        // Top-left streaming status badge & top-right playback speed button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = streamModeLabel,
                style = type.caption,
                color = Color.White.copy(alpha = 0.9f),
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.52f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
            Text(
                text = "${playbackSpeed}x",
                style = type.caption,
                color = Color.White,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable {
                        playbackSpeed = when (playbackSpeed) {
                            1.0f -> 1.5f
                            1.5f -> 2.0f
                            else -> 1.0f
                        }
                        onFeedback("已切换倍速：${playbackSpeed}x（双击暂停/播放，左右滑快进退）")
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }

        // Bottom playback progress bar & timecode
        if (durationMs > 0) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                LinearProgressIndicator(
                    progress = { (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.28f),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatStreamDuration(positionMs), style = type.caption, color = Color.White.copy(alpha = 0.85f))
                    Text(formatStreamDuration(durationMs), style = type.caption, color = Color.White.copy(alpha = 0.85f))
                }
            }
        }
    }
}

private fun formatStreamDuration(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val min = totalSec / 60
    val sec = totalSec % 60
    return "%d:%02d".format(min, sec)
}
