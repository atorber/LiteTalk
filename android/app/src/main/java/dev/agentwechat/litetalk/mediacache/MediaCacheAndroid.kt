package dev.agentwechat.litetalk.mediacache

import android.content.ComponentCallbacks2
import android.content.Context
import java.io.File

/**
 * Android 适配层：本包唯一触碰 Context 的地方。
 * 目录用 context.applicationContext.cacheDir，索引用系统 SQLite（[SqliteMediaCacheIndex]）。
 * 纯逻辑全部在 [MediaCacheStore]（可在 JVM 单测里用临时目录直接构造）。
 */
internal object MediaCacheAndroid {
    @Volatile private var sharedStore: MediaCacheStore? = null
    @Volatile private var sharedKey: String? = null

    fun open(context: Context, account: String): MediaCacheStore =
        open(context.applicationContext.cacheDir, account)

    fun open(cacheDir: File, account: String): MediaCacheStore =
        MediaCacheStore(
            cacheDir = cacheDir,
            account = account,
            indexFactory = { indexDir ->
                SqliteMediaCacheIndex(File(indexDir, SqliteMediaCacheIndex.FILE_NAME))
            },
        )

    /** 进程内共享的同一账号 store（换账号时关闭旧的）。 */
    fun shared(context: Context, account: String): MediaCacheStore {
        val key = context.applicationContext.cacheDir.absolutePath + "\u0000" + account
        synchronized(this) {
            val existing = sharedStore
            if (existing != null && sharedKey == key) return existing
            try { existing?.close() } catch (_: Exception) {}
            val opened = open(context, account)
            sharedStore = opened
            sharedKey = key
            return opened
        }
    }

    fun closeShared() {
        synchronized(this) {
            try { sharedStore?.close() } catch (_: Exception) {}
            sharedStore = null
            sharedKey = null
        }
    }

    /** Application.onLowMemory 时调用：只释放内存里的解码缓存，磁盘缓存与索引不受影响。 */
    fun onLowMemory(): Long = sharedStore?.onLowMemory() ?: 0L

    /** Application.onTrimMemory 适配：运行中内存偏低及以上时同样释放内存缓存。 */
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) sharedStore?.onLowMemory()
    }
}
