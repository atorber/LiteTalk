package dev.agentwechat.litetalk.piliplus

import android.graphics.Paint
import android.graphics.Typeface
import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.zip.Inflater
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal data class LiveDanmakuMessage(
    val id: Long,
    val sender: String,
    val text: String,
    val colorInt: Int,
    val arrivedMs: Long,
)

/**
 * Pure-Kotlin TLS WebSocket client (RFC 6455) for Bilibili Live real-time danmaku
 * (`wss://<host>:<port>/sub`). Implements Bilibili's 16-byte big-endian binary
 * packet framing: op=7 auth handshake, op=2 30s heartbeat, op=3 popularity, and
 * op=5 command dispatch with zlib (protover=2) decompression.
 */
internal class BiliLiveDanmakuClient(
    private val roomId: Long,
    private val hostInfo: BiliLiveDanmuHost,
    private val onDanmaku: (sender: String, text: String, colorInt: Int) -> Unit,
    private val onPopularity: (Int) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val writeLock = Any()
    private val rng = SecureRandom()
    @Volatile
    private var closed = false
    @Volatile
    private var socket: SSLSocket? = null
    @Volatile
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private var heartbeatJob: Job? = null

    fun start(scope: CoroutineScope) {
        closed = false
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                onStatus("正在连接弹幕服务器…")
                val sslSocket = (SSLSocketFactory.getDefault().createSocket(hostInfo.host, hostInfo.wssPort) as SSLSocket).apply {
                    soTimeout = 45_000
                    startHandshake()
                }
                socket = sslSocket
                val out = sslSocket.outputStream
                output = out
                val input = DataInputStream(BufferedInputStream(sslSocket.inputStream))

                performWebSocketHandshake(out, input)
                onStatus("实时弹幕已连接")

                val authJson = JSONObject().apply {
                    put("uid", 0)
                    put("roomid", roomId)
                    put("protover", 2)
                    put("platform", "web")
                    put("type", 2)
                    if (hostInfo.token.isNotBlank()) put("key", hostInfo.token)
                }.toString().toByteArray(Charsets.UTF_8)
                sendBinaryFrame(packBiliPacket(op = 7, body = authJson))

                heartbeatJob = scope.launch(Dispatchers.IO) {
                    while (isActive && !closed) {
                        delay(30_000)
                        if (closed) break
                        runCatching {
                            sendBinaryFrame(packBiliPacket(op = 2, body = "[object Object]".toByteArray(Charsets.UTF_8)))
                        }
                    }
                }

                while (isActive && !closed) {
                    val frame = readWebSocketFrame(input) ?: break
                    when (frame.opcode) {
                        0x2 -> handleBiliPayload(frame.payload)
                        0x9 -> sendFrame(opcode = 0xA, payload = frame.payload) // Pong
                        0x8 -> break // Close
                    }
                }
            } catch (e: Throwable) {
                if (!closed) {
                    onStatus("弹幕连接已断开：${e.message ?: "网络中断"}")
                }
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        closed = true
        heartbeatJob?.cancel()
        heartbeatJob = null
        readerJob?.cancel()
        readerJob = null
        runCatching { socket?.close() }
        socket = null
        output = null
    }

    private fun performWebSocketHandshake(out: OutputStream, input: DataInputStream) {
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val secKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val req = buildString {
            append("GET /sub HTTP/1.1\r\n")
            append("Host: ${hostInfo.host}:${hostInfo.wssPort}\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: $secKey\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("Origin: https://live.bilibili.com\r\n")
            append("User-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36\r\n")
            append("\r\n")
        }
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val statusLine = readHeaderLine(input)
        if (!statusLine.contains("101")) {
            throw IOException("WebSocket 握手失败: $statusLine")
        }
        while (true) {
            val line = readHeaderLine(input)
            if (line.isEmpty()) break
        }
    }

    private fun readHeaderLine(input: DataInputStream): String {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString("US-ASCII")
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readWebSocketFrame(input: DataInputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            length = input.readUnsignedShort().toLong()
        } else if (length == 127L) {
            length = input.readLong()
        }
        if (length < 0 || length > 4 * 1024 * 1024) {
            throw IOException("弹幕帧大小异常: $length")
        }
        val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val payload = ByteArray(length.toInt())
        input.readFully(payload)
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode = opcode, payload = payload)
    }

    private fun sendBinaryFrame(payload: ByteArray) = sendFrame(opcode = 0x2, payload = payload)

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        val header = ByteArrayOutputStream()
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> header.write(0x80 or len)
            len <= 65_535 -> {
                header.write(0x80 or 126)
                header.write((len shr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(len.toLong()).array()
                header.write(lenBuf)
            }
        }
        header.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        synchronized(writeLock) {
            out.write(header.toByteArray())
            out.write(masked)
            out.flush()
        }
    }

    private fun packBiliPacket(op: Int, body: ByteArray): ByteArray {
        val totalLen = 16 + body.size
        return ByteBuffer.allocate(totalLen)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(totalLen)
            .putShort(16)
            .putShort(1)
            .putInt(op)
            .putInt(1)
            .put(body)
            .array()
    }

    private fun handleBiliPayload(data: ByteArray) {
        var offset = 0
        while (offset + 16 <= data.size) {
            val buf = ByteBuffer.wrap(data, offset, 16).order(ByteOrder.BIG_ENDIAN)
            val packetLen = buf.int
            val headerLen = buf.short.toInt() and 0xFFFF
            val protoVer = buf.short.toInt() and 0xFFFF
            val op = buf.int
            if (packetLen < headerLen || offset + packetLen > data.size || headerLen < 16) break
            val bodyStart = offset + headerLen
            val bodyLen = packetLen - headerLen
            when (op) {
                3 -> if (bodyLen >= 4) {
                    val pop = ByteBuffer.wrap(data, bodyStart, 4).order(ByteOrder.BIG_ENDIAN).int
                    onPopularity(pop)
                }
                5 -> when (protoVer) {
                    0, 1 -> parseCommandJson(String(data, bodyStart, bodyLen, Charsets.UTF_8))
                    2 -> {
                        val inflated = inflateZlib(data, bodyStart, bodyLen)
                        if (inflated != null) handleBiliPayload(inflated)
                    }
                }
            }
            offset += packetLen
        }
    }

    private fun inflateZlib(data: ByteArray, offset: Int, length: Int): ByteArray? = runCatching {
        val inflater = Inflater()
        try {
            inflater.setInput(data, offset, length)
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            while (!inflater.finished() && out.size() < 2 * 1024 * 1024) {
                val n = inflater.inflate(tmp)
                if (n <= 0) break
                out.write(tmp, 0, n)
            }
            out.toByteArray()
        } finally {
            inflater.end()
        }
    }.getOrNull()

    private fun parseCommandJson(raw: String) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val cmd = obj.optString("cmd")
        if (cmd.startsWith("DANMU_MSG")) {
            val info = obj.optJSONArray("info") ?: return
            val text = info.optString(1).trim()
            val sender = info.optJSONArray(2)?.optString(1).orEmpty().ifBlank { "观众" }
            val colorInt = info.optJSONArray(0)?.optInt(3, 0xFFFFFF) ?: 0xFFFFFF
            if (text.isNotEmpty()) {
                onDanmaku(sender, text, colorInt)
            }
        }
    }
}

@Composable
internal fun PiliLiveRoomScreen(
    api: PiliPlusApi,
    roomId: Long,
    title: String,
    author: String,
    onOpenInWebView: (url: String, title: String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val settings = remember(api) { api.readSettings() }
    val playerSettings = remember(api) { api.readPlayerSettings() }

    var streamUrl by remember(roomId) { mutableStateOf<String?>(null) }
    var loading by remember(roomId) { mutableStateOf(true) }
    var wsStatus by remember(roomId) { mutableStateOf("准备连接弹幕…") }
    var popularity by remember(roomId) { mutableIntStateOf(0) }
    var showDanmaku by remember { mutableStateOf(settings.danmakuEnabled) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val messages = remember(roomId) { mutableStateListOf<LiveDanmakuMessage>() }
    var clientRef by remember { mutableStateOf<BiliLiveDanmakuClient?>(null) }
    var reconnectTick by remember { mutableIntStateOf(0) }
    var msgSeq by remember { mutableLongStateOf(0L) }

    val webUrl = "https://live.bilibili.com/$roomId"

    val liveSpec = remember(streamUrl) {
        val url = streamUrl
        if (url.isNullOrBlank()) {
            null
        } else {
            val headers = mapOf(
                "Referer" to "https://live.bilibili.com/",
                "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0.0.0 Mobile Safari/537.36",
            )
            PiliMedia3Planner.classifyHttpStream(url, headers)
        }
    }

    LaunchedEffect(roomId, reconnectTick) {
        loading = true
        clientRef?.stop()
        streamUrl = runCatching { api.fetchLivePlayUrl(roomId) }.getOrNull()
        val hostInfo = runCatching { api.fetchLiveDanmuInfo(roomId) }.getOrNull()
            ?: BiliLiveDanmuHost("broadcastlv.chat.bilibili.com", 443, "")
        loading = false
        val client = BiliLiveDanmakuClient(
            roomId = roomId,
            hostInfo = hostInfo,
            onDanmaku = { sender, text, colorInt ->
                scope.launch {
                    msgSeq += 1L
                    messages.add(
                        LiveDanmakuMessage(
                            id = msgSeq,
                            sender = sender,
                            text = text,
                            colorInt = colorInt,
                            arrivedMs = System.currentTimeMillis(),
                        ),
                    )
                    while (messages.size > 150) {
                        messages.removeAt(0)
                    }
                }
            },
            onPopularity = { pop ->
                scope.launch { popularity = pop }
            },
            onStatus = { status ->
                scope.launch { wsStatus = status }
            },
        )
        clientRef = client
        client.start(scope)
    }

    LaunchedEffect(showDanmaku) {
        if (!showDanmaku) return@LaunchedEffect
        while (isActive) {
            nowMs = System.currentTimeMillis()
            delay(45)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            clientRef?.stop()
            clientRef = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(
            title = author.ifBlank { "直播间 $roomId" },
            onBack = onBack,
            actions = {
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { reconnectTick++ },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.refresh, contentDescription = "重连直播间", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { onOpenInWebView(webUrl, title) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.openInBrowser, contentDescription = "网页观看", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
            },
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(225.dp)
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when {
                loading -> CircularProgressIndicator(color = Color.White)
                !streamUrl.isNullOrBlank() -> {
                    key(reconnectTick) {
                        PiliExoPlayerHost(
                            spec = liveSpec,
                            modifier = Modifier.fillMaxSize(),
                            autoPlay = true,
                            useController = true,
                            onError = { /* ExoPlayer 自带弱网重试；用户可用顶部刷新或网页观看兜底 */ },
                        )
                    }
                }
                else -> {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("当前直播流暂不可直连，可网页观看", style = type.footnote, color = Color.White)
                        PyPrimaryButton(text = "在内置浏览器打开直播间", onClick = { onOpenInWebView(webUrl, title) })
                    }
                }
            }

            if (showDanmaku && messages.isNotEmpty()) {
                val opacityAlpha = (settings.danmakuOpacity * 255f).toInt().coerceIn(60, 255)
                val fontScale = settings.danmakuFontScale
                val fillPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD } }
                val strokePaint = remember {
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        typeface = Typeface.DEFAULT_BOLD
                        style = Paint.Style.STROKE
                        strokeWidth = 3f
                    }
                }
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val windowMs = PiliDanmakuFilter.animationWindowMs(playerSettings.danmakuSpeed).toFloat()
                    val laneCount = 5
                    val textPx = 32f * fontScale
                    fillPaint.textSize = textPx
                    strokePaint.textSize = textPx
                    val laneHeight = (size.height * 0.78f) / laneCount
                    val active = messages.filter {
                        nowMs - it.arrivedMs in 0L..windowMs.toLong() &&
                            !PiliDanmakuFilter.keywordBlocked(it.text, playerSettings.filterRules)
                    }.takeLast(30)
                    active.forEach { msg ->
                        val progress = ((nowMs - msg.arrivedMs) / windowMs).coerceIn(0f, 1f)
                        val textWidth = fillPaint.measureText(msg.text)
                        val x = size.width - progress * (size.width + textWidth + 32f)
                        val lane = ((msg.id and 0x7FFFFFFFL) % laneCount).toInt()
                        val y = (lane + 1) * laneHeight
                        val rgb = if (msg.colorInt == 0) 0xFFFFFF else (msg.colorInt and 0xFFFFFF)
                        fillPaint.color = (opacityAlpha shl 24) or rgb
                        strokePaint.color = (opacityAlpha shl 24) or 0x000000
                        drawContext.canvas.nativeCanvas.drawText(msg.text, x, y, strokePaint)
                        drawContext.canvas.nativeCanvas.drawText(msg.text, x, y, fillPaint)
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = type.headline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    text = buildString {
                        append(wsStatus)
                        if (popularity > 0) append(" · 人气 $popularity")
                    },
                    style = type.caption,
                    color = colors.secondaryText,
                )
            }
            PyFilterPill(
                label = if (showDanmaku) "弹幕开" else "弹幕关",
                selected = showDanmaku,
                onClick = { showDanmaku = !showDanmaku },
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (messages.isEmpty()) {
                item {
                    PyGroupedCard {
                        PyEmptyState(
                            icon = PyIcons.messages,
                            title = "等待实时弹幕",
                            description = "已接入直播间 WebSocket 弹幕通道，新弹幕会实时滚动显示。",
                        )
                    }
                }
            } else {
                items(messages.asReversed(), key = { it.id }) { msg ->
                    PyGroupedCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(msg.sender, style = type.footnote, color = colors.accent)
                            Text(msg.text, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PiliArticleReaderScreen(
    api: PiliPlusApi,
    summary: BiliArticleSummary,
    onOpenInWebView: (url: String, title: String) -> Unit,
    onBack: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var detail by remember(summary.cvId) { mutableStateOf<BiliArticleDetail?>(null) }
    var loading by remember(summary.cvId) { mutableStateOf(true) }
    var largeFont by remember { mutableStateOf(false) }

    LaunchedEffect(summary.cvId) {
        loading = true
        detail = runCatching { api.fetchArticleDetail(summary.cvId) }.getOrNull()
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(
            title = "专栏阅读",
            onBack = onBack,
            actions = {
                Text(
                    text = if (largeFont) "标准字" else "大字号",
                    style = type.footnote,
                    color = colors.accent,
                    modifier = Modifier
                        .clickable { largeFont = !largeFont }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable {
                            onOpenInWebView("https://www.bilibili.com/read/cv${summary.cvId}", summary.title)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(PyIcons.openInBrowser, contentDescription = "网页阅读", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
            },
        )

        if (loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = colors.accent)
            }
        } else {
            val art = detail
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    PyGroupedCard {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = art?.title ?: summary.title,
                                style = type.headline,
                                color = colors.primaryText,
                            )
                            Text(
                                text = "${art?.author ?: summary.author} · cv${summary.cvId}",
                                style = type.caption,
                                color = colors.secondaryText,
                            )
                            PyRowDivider()
                            val paras = art?.paragraphs ?: listOf(summary.summary.ifBlank { "暂无正文" })
                            paras.forEach { para ->
                                Text(
                                    text = para,
                                    style = type.body.copy(
                                        fontSize = if (largeFont) 18.sp else 15.sp,
                                        lineHeight = if (largeFont) 28.sp else 24.sp,
                                    ),
                                    color = colors.primaryText,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
