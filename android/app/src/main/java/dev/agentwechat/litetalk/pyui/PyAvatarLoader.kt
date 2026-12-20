package dev.agentwechat.litetalk.pyui

import android.graphics.Bitmap
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 头像加载器契约：由工作区壳层通过 [LocalPyAvatarLoader] 注入。
 *
 * 未注入时（例如未登录页或独立组件单测），[PyAvatar] 自动回退为彩色首字占位符，零副作用。
 */
internal interface PyAvatarLoader {
    /** Compose 可观察修订号：任意新头像解码入库后递增，触发同屏复用同一身份的组件刷新。 */
    val revision: Int

    /** 连接租约代际：从离线/恢复态切到已连接态时递增，驱动尚未命中的头像自动拉取。 */
    val epoch: Long

    /** 同步读取内存缓存，确保列表滚动首帧无闪烁。 */
    fun peek(peer: String, room: String? = null): Bitmap?

    /**
     * 异步加载头像：优先读取账号隔离磁盘缓存，未命中或需刷新时再走低优先级串行网络通道。
     * 列表快速滚动导致协程取消时不会发出多余网络请求。
     */
    suspend fun load(peer: String, room: String? = null, forceRefresh: Boolean = false): Bitmap?
}

internal val LocalPyAvatarLoader = staticCompositionLocalOf<PyAvatarLoader?> { null }
