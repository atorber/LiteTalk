package dev.agentwechat.litetalk.piliplus

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember

/**
 * 进程级单例：持有一个共享的 [PiliPlusClient]（mixin key 缓存与 buvid 需要跨页面复用）。
 *
 * 传输与凭据存储都在这里装配，界面层只通过 [rememberPiliClient] 取用。
 */
internal object PiliSession {

    @Volatile
    private var client: PiliPlusClient? = null

    @Volatile
    private var transport: PiliTransport? = null

    /** 取（或首次装配）客户端。 */
    fun client(context: Context): PiliPlusClient {
        client?.let { return it }
        return synchronized(this) {
            client ?: PiliPlusClient(
                transport = PiliHttpTransport(),
                store = PiliPrefsCredentialStore(context.applicationContext),
            ).also { client = it }
        }
    }

    /** 取共享传输（播放器与弹幕都用它，便于复用超时配置）。 */
    fun transport(): PiliTransport = transport ?: synchronized(this) {
        transport ?: PiliHttpTransport().also { transport = it }
    }

    /** 清除登录凭据与 WBI 缓存后重建客户端（退出登录时调用）。 */
    fun reset(context: Context) {
        synchronized(this) {
            client = null
        }
        PiliPrefsCredentialStore(context.applicationContext).clear()
    }

    /** 读取当前凭据（不改状态）。 */
    fun credentials(context: Context): PiliCredentials = PiliPrefsCredentialStore(context.applicationContext).load()
}

/** Compose 侧取客户端。 */
@Composable
internal fun rememberPiliClient(context: Context): PiliPlusClient = remember(context) { PiliSession.client(context) }
