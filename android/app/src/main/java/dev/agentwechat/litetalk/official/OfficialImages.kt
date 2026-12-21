package dev.agentwechat.litetalk.official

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
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Locale

/**
 * 公众号图标与封面图加载。
 *
 * 仓库没有图片库（无 Coil / Glide），[android.app.Application] 的 manifest 又关掉了明文流量
 * （usesCleartextTraffic=false），所以这里只接受 https：用 [java.net.HttpURLConnection] 取字节，
 * [BitmapFactory] 降采样解码，结果放 [LruCache]（对齐 moments/MomentsMediaViews 的做法）。
 */
internal object OfficialImageBitmaps {
    /** 解码目标：最长边超过这个值就按 2 的幂降采样。 */
    private const val MAX_EDGE = 240

    /** 单个响应最多读 8 MiB，避免异常大图打爆内存。 */
    private const val MAX_BYTES = 8 * 1024 * 1024

    private const val CACHE_ENTRIES = 64
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private val cache = object : LruCache<String, Bitmap>(CACHE_ENTRIES) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    /** 只允许 https；其余一律拒绝（http 在本应用里会被系统拦截）。 */
    fun resolvable(raw: String?): String? {
        val url = OfficialLinks.openableUrl(raw) ?: return null
        val scheme = url.substringBefore(':').lowercase(Locale.ROOT)
        return if (scheme == "https") url else null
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

/**
 * 圆角远程图：地址不可用或解码失败时只留一块占位底色。
 *
 * @param url 图标 / 封面地址（http 会被忽略）
 * @param size 正方形边长
 * @param corner 圆角半径
 * @param contentDescription 无障碍描述，装饰性图片传 null
 */
@Composable
internal fun OfficialRemoteImage(
    url: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    corner: Dp = 8.dp,
    contentDescription: String? = null,
) {
    val shape = RoundedCornerShape(corner)
    val bitmap by produceState(initialValue = OfficialImageBitmaps.cached(url), key1 = url) {
        value = OfficialImageBitmaps.cached(url) ?: OfficialImageBitmaps.load(url)
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(PyTheme.colors.groupedBackground),
    ) {
        bitmap?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** 账号头像：有图标地址用远程图，没有则退化成 [dev.agentwechat.litetalk.pyui.PyAvatar]。 */
@Composable
internal fun OfficialAccountAvatar(
    id: String,
    url: String?,
    size: Dp,
    modifier: Modifier = Modifier,
    label: String = id,
) {
    if (OfficialImageBitmaps.resolvable(url) != null) {
        OfficialRemoteImage(url = url, size = size, modifier = modifier, corner = size / 2, contentDescription = label)
    } else {
        dev.agentwechat.litetalk.pyui.PyAvatar(id = id, modifier = modifier, size = size, label = label)
    }
}
