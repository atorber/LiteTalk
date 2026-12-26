package dev.agentwechat.litetalk.profile

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import dev.agentwechat.litetalk.mediacache.BoundedRemoteImageCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 头像编码结果：区分读取失败与编码失败，便于给出与 iOS 一致的提示。 */
internal sealed class AvatarEncode {
    /** 已得到可直接交给 upload_hd_head_img 的 base64（不含换行）。 */
    data class Ready(val base64: String) : AvatarEncode()

    /** 无法从相册读取图片字节。 */
    object ReadFailed : AvatarEncode()

    /** 读取成功但无法解码或重新编码为 JPEG。 */
    object EncodeFailed : AvatarEncode()
}

/**
 * 读取相册图片并编码为 upload_hd_head_img 需要的 base64。
 *
 * 约定（供宿主接线参考）：
 * - 调用方用 `rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia())`
 *   选图，拿到 `Uri` 后在协程里调用本函数；本函数内部已切到 IO 线程。
 * - 原始字节是 PNG/JPEG 且 ≤10 MiB 时原样直传（与 iOS 一致，Rust 侧会自行处理）；
 *   其它格式或超限时先解码再按 JPEG 质量 88 重新编码。
 * - 不申请任何存储权限：PickVisualMedia 使用系统照片选择器，无需运行时权限。
 */
internal suspend fun encodeAvatarForUpload(resolver: ContentResolver, uri: Uri): AvatarEncode {
    return withContext(Dispatchers.IO) {
        val raw = runCatching {
            resolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (raw == null || raw.isEmpty()) return@withContext AvatarEncode.ReadFailed
        if (ProfileImage.isRawUploadable(raw)) {
            return@withContext AvatarEncode.Ready(Base64.encodeToString(raw, Base64.NO_WRAP))
        }
        val bitmap = runCatching { BitmapFactory.decodeByteArray(raw, 0, raw.size) }.getOrNull()
            ?: return@withContext AvatarEncode.EncodeFailed
        val out = ByteArrayOutputStream()
        val compressed = runCatching { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out) }.getOrDefault(false)
        bitmap.recycle()
        val jpeg = out.toByteArray()
        if (!compressed || jpeg.isEmpty() || jpeg.size > ProfileImage.MAX_INPUT_BYTES) {
            return@withContext AvatarEncode.EncodeFailed
        }
        AvatarEncode.Ready(Base64.encodeToString(jpeg, Base64.NO_WRAP))
    }
}

/**
 * 读取远程图片（头像地址）并解码为 [ImageBitmap]；失败或加载中返回 null，由调用方回退占位头像。
 */
@Composable
internal fun rememberRemoteImage(url: String?): ImageBitmap? {
    val state = produceState<ImageBitmap?>(initialValue = null, key1 = url) {
        value = if (url.isNullOrBlank()) {
            null
        } else {
            runCatching {
                BoundedRemoteImageCache.load(url, REMOTE_AVATAR_MAX_EDGE, upgradeHttp = true)
                    ?.asImageBitmap()
            }.getOrNull()
        }
    }
    return state.value
}

private const val REMOTE_AVATAR_MAX_EDGE = 512

/** 把远程头像画成圆形裁剪的图片；[bitmap] 为空时由调用方决定占位。 */
@Composable
internal fun RemoteAvatarImage(bitmap: ImageBitmap, modifier: Modifier = Modifier) {
    Image(
        bitmap = bitmap,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier,
    )
}
