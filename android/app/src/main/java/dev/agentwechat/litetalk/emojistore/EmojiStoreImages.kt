package dev.agentwechat.litetalk.emojistore

import android.graphics.Bitmap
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
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImageCache
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImages

/**
 * 表情商店图标 / 缩略图加载。
 *
 * 没有图片库依赖：只接受 https，统一走 [BoundedRemoteImageCache] 的有界取字节、
 * 降采样解码与按像素字节预算淘汰的 LRU。
 */
internal object EmojiStoreImages {
    private const val MAX_EDGE = 240

    /** 只接受 https；其余（http / 空串 / 非法）返回 null。 */
    fun resolvable(raw: String?): String? {
        return BoundedRemoteImages.httpsUrl(raw)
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
