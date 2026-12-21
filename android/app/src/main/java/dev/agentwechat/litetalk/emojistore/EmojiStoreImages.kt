package dev.agentwechat.litetalk.emojistore

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 表情商店图标 / 缩略图加载。
 *
 * 没有图片库依赖：只接受 https，用 HttpURLConnection 取字节（<= 8 MiB），
 * BitmapFactory 按 2 的幂降采样解码，LruCache 记 64 张。
 */
internal object EmojiStoreImages {
    private const val MAX_EDGE = 240
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val CACHE_ENTRIES = 64
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private val cache = object : LruCache<String, Bitmap>(CACHE_ENTRIES) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    /** 只接受 https；其余（http / 空串 / 非法）返回 null。 */
    fun resolvable(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        return try {
            val uri = java.net.URL(value)
            if (uri.protocol.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty()) value else null
        } catch (_: Exception) {
            null
        }
    }

    fun cached(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        return cache.get(url)
    }

    suspend fun load(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        cache.get(url)?.let { return it }
        val bitmap = withContext(Dispatchers.IO) { download(url) } ?: return null
        cache.put(url, bitmap)
        return bitmap
    }

    private fun download(url: String): Bitmap? {
        val connection = try {
            java.net.URL(url).openConnection() as? java.net.HttpURLConnection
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
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

/** 圆角远程图：地址不可用或解码失败时只留一块占位底色；尺寸由调用方的 modifier 决定。 */
@Composable
internal fun EmojiStoreRemoteImage(
    url: String?,
    modifier: Modifier = Modifier,
    corner: Dp = 10.dp,
    contentDescription: String? = null,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val shape = RoundedCornerShape(corner)
    val bitmap by produceState(initialValue = EmojiStoreImages.cached(url), key1 = url) {
        value = EmojiStoreImages.cached(url) ?: EmojiStoreImages.load(url)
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