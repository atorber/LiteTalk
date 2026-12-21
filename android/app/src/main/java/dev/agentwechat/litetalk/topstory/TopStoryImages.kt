package dev.agentwechat.litetalk.topstory

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * 看一看的封面 / 头像远程图。
 *
 * 仓库无图片库，Application 又关掉了明文流量：只接受 https，用 HttpURLConnection 取字节，
 * BitmapFactory 降采样解码并放进 LruCache（与 official/OfficialImages.kt 同一做法）。
 * 与公众号封面不同的是这里不限定正方形——竖向卡片 / 视频封面用调用方给的 Modifier 定尺寸。
 */
internal object TopStoryImageBitmaps {
    private const val MAX_EDGE = 480
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val CACHE_ENTRIES = 64
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private val cache = object : LruCache<String, Bitmap>(CACHE_ENTRIES) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    /** 只允许 https 且 host 非空的地址。 */
    fun resolvable(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            val uri = URI(text)
            if (uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank()) text else null
        } catch (_: Exception) {
            null
        }
    }

    fun cached(raw: String?): Bitmap? = resolvable(raw)?.let { cache.get(it) }

    suspend fun load(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        cache.get(url)?.let { return it }
        val bitmap = withContext(Dispatchers.IO) { download(url) } ?: return null
        cache.put(url, bitmap)
        return bitmap
    }

    private fun download(url: String): Bitmap? {
        val connection = try {
            URL(url).openConnection() as? HttpURLConnection
        } catch (_: Exception) {
            null
        } ?: return null
        return try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "image/*")
            connection.setRequestProperty("User-Agent", "LiteTalk-Android")
            if (connection.responseCode !in 200..299) {
                null
            } else {
                connection.inputStream.use { stream ->
                    val bytes = readLimited(stream, MAX_BYTES)
                    if (bytes.isEmpty()) null else decode(bytes)
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(stream: InputStream, limit: Int): ByteArray {
        val buffer = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > limit) return ByteArray(0)
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (width / (sample * 2) >= MAX_EDGE && height / (sample * 2) >= MAX_EDGE) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }
}

/** 任意尺寸的圆角远程图；地址无效/加载失败时留一块底色占位。 */
@Composable
internal fun TopStoryRemoteImage(
    url: String?,
    modifier: Modifier = Modifier,
    corner: Dp = 8.dp,
    contentDescription: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val shape = RoundedCornerShape(corner)
    val bitmap by produceState(initialValue = TopStoryImageBitmaps.cached(url), key1 = url) {
        value = TopStoryImageBitmaps.cached(url) ?: TopStoryImageBitmaps.load(url)
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(PyTheme.colors.groupedBackground),
    ) {
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = contentDescription,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** 头像：有 https 地址用远程图，否则退化成 [PyAvatar]（首字颜色块）。 */
@Composable
internal fun TopStoryAvatar(id: String, url: String?, size: Dp, label: String, modifier: Modifier = Modifier) {
    if (TopStoryImageBitmaps.resolvable(url) != null) {
        TopStoryRemoteImage(
            url = url,
            modifier = modifier.size(size),
            corner = size / 2,
            contentDescription = label,
        )
    } else {
        PyAvatar(id = id, modifier = modifier, size = size, label = label.ifBlank { id })
    }
}
