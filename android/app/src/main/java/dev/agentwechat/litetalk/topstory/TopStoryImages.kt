package dev.agentwechat.litetalk.topstory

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
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImageCache
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImages

/**
 * 看一看的封面 / 头像远程图。
 *
 * 仓库无图片库，Application 又关掉了明文流量：只接受 https，统一走
 * [BoundedRemoteImageCache] 的有界取字节、降采样解码与按像素字节预算淘汰的 LRU。
 * 与公众号封面不同的是这里不限定正方形——竖向卡片 / 视频封面用调用方给的 Modifier 定尺寸。
 */
internal object TopStoryImageBitmaps {
    private const val MAX_EDGE = 480

    /** 只允许 https 且 host 非空的地址。 */
    fun resolvable(raw: String?): String? {
        return BoundedRemoteImages.httpsUrl(raw)
    }

    fun cached(raw: String?): Bitmap? = resolvable(raw)?.let { BoundedRemoteImageCache.cached(it, MAX_EDGE) }

    suspend fun load(raw: String?): Bitmap? {
        val url = resolvable(raw) ?: return null
        return BoundedRemoteImageCache.load(url, MAX_EDGE)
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
