package dev.agentwechat.litetalk.piliplus

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * `PiliTransport` 的 HttpURLConnection 实现：
 * 所有请求都带浏览器 UA / Referer；错误响应也把主体读出来（便于排查），
 * 网络异常统一转成 [PiliApiException]（kind=Network）。
 */
internal class PiliHttpTransport(private val connectTimeoutMs: Int = 15_000, private val readTimeoutMs: Int = 20_000) : PiliTransport {

    override suspend fun execute(request: PiliHttpRequest): PiliHttpResponse = withContext(Dispatchers.IO) {
        runCatching { perform(request) }.getOrElse { error ->
            val detail = (error as? IOException)?.message ?: error.message ?: ""
            throw PiliApiException(
                kind = PiliErrorKind.Network,
                networkDetail = detail,
            )
        }
    }

    private fun perform(request: PiliHttpRequest): PiliHttpResponse {
        val connection = (URL(request.url).openConnection() as HttpURLConnection)
        try {
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = request.method
            connection.instanceFollowRedirects = true
            for ((name, value) in request.headers) {
                connection.setRequestProperty(name, value)
            }
            val code = connection.responseCode
            val bytes = (if (code in 200..399) connection.inputStream else connection.errorStream)
                ?.use { it.readBytes() } ?: ByteArray(0)
            val headerFields = mutableMapOf<String, List<String>>()
            for ((key, values) in connection.headerFields) {
                if (key == null || values == null) continue
                headerFields[key] = values.toList()
            }
            return PiliHttpResponse(
                statusCode = code,
                bodyBytes = bytes,
                headerFields = headerFields,
            )
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * 凭据持久化（SharedPreferences「piliplus」），对应 iOS 的 `UserDefaults` 存储。
 */
internal class PiliPrefsCredentialStore(private val context: Context) : PiliCredentialStore {

    private fun prefs() = context.getSharedPreferences("piliplus", Context.MODE_PRIVATE)

    override fun load(): PiliCredentials {
        val p = prefs()
        return PiliCredentials(
            sessdata = p.getString(KEY_SESSDATA, "") ?: "",
            biliJct = p.getString(KEY_BILI_JCT, "") ?: "",
            dedeUserID = p.getString(KEY_DEDE, "") ?: "",
            buvid3 = p.getString(KEY_BUVID3, "") ?: "",
            buvid4 = p.getString(KEY_BUVID4, "") ?: "",
        )
    }

    override fun save(credentials: PiliCredentials) {
        prefs().edit()
            .putString(KEY_SESSDATA, credentials.sessdata)
            .putString(KEY_BILI_JCT, credentials.biliJct)
            .putString(KEY_DEDE, credentials.dedeUserID)
            .putString(KEY_BUVID3, credentials.buvid3)
            .putString(KEY_BUVID4, credentials.buvid4)
            .apply()
    }

    override fun clear() {
        prefs().edit().clear().apply()
    }

    private companion object {
        const val KEY_SESSDATA = "sessdata"
        const val KEY_BILI_JCT = "bili_jct"
        const val KEY_DEDE = "dede_user_id"
        const val KEY_BUVID3 = "buvid3"
        const val KEY_BUVID4 = "buvid4"
    }
}

/**
 * 弹幕磁盘缓存（`cacheDir/piliplus/danmaku`），按 cid 存取；清理缓存时整目录删除。
 * 只缓存最近一次响应（与 iOS 的内存缓存相比限制在磁盘），读取在 IO 线程完成。
 */
internal object PiliDanmakuDiskCache {

    private const val DIR_NAME = "piliplus"

    private fun dir(context: Context) = java.io.File(context.cacheDir, DIR_NAME)

    /** 读取缓存的弹幕字节；不存在返回 null。 */
    fun read(context: Context, cid: Long): ByteArray? = runCatching {
        val file = java.io.File(dir(context), "danmaku_$cid.bin")
        if (!file.exists()) null else file.readBytes()
    }.getOrNull()

    /** 写入缓存（失败静默忽略）。 */
    fun write(context: Context, cid: Long, bytes: ByteArray) {
        runCatching {
            val parent = dir(context)
            if (!parent.exists()) parent.mkdirs()
            java.io.File(parent, "danmaku_$cid.bin").writeBytes(bytes)
        }
    }

    /** 清空缓存目录，返回删除的文件数。 */
    fun clear(context: Context): Int {
        val parent = dir(context)
        if (!parent.exists()) return 0
        var count = 0
        val files = parent.listFiles() ?: return 0
        for (f in files) {
            if (f.delete()) count++
        }
        if (parent.delete()) Unit
        return count
    }

    /** 当前缓存占用字节数（用于设置页展示）。 */
    fun sizeBytes(context: Context): Long {
        val files = dir(context).listFiles() ?: return 0L
        return files.sumOf { it.length() }
    }
}

/** 调试日志开关（仅内部排障使用）。 */
internal fun piliLogDebug(message: String) {
    if (Log.isLoggable("PiliPlus", Log.DEBUG)) {
        Log.d("PiliPlus", message)
    }
}
