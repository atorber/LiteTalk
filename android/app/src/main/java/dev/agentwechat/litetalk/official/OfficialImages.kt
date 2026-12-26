package dev.agentwechat.litetalk.official

import android.graphics.Bitmap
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
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImageCache
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImages

/**
 * 公众号图标与封面图加载。
 *
 * 仓库没有图片库（无 Coil / Glide），[android.app.Application] 的 manifest 又关掉了明文流量
 * （usesCleartextTraffic=false），所以这里只接受 https。取字节、上限校验、降采样解码与
 * 按字节预算淘汰的内存缓存统一走 [BoundedRemoteImageCache]（Build 144 对齐 iOS
 * `BoundedRemoteImageFetcher` / `MusicArtworkCache`）。
 */
internal object OfficialImageBitmaps {
    /** 解码目标：最长边超过这个值就按 2 的幂降采样。 */
    private const val MAX_EDGE = 240

    /** 只允许 https；其余一律拒绝（http 在本应用里会被系统拦截）。 */
    fun resolvable(raw: String?): String? {
        val url = OfficialLinks.openableUrl(raw) ?: return null
        return BoundedRemoteImages.httpsUrl(url)
    }

    fun cached(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        return BoundedRemoteImageCache.cached(url, MAX_EDGE)
    }

    suspend fun load(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        return BoundedRemoteImageCache.load(url, MAX_EDGE)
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
