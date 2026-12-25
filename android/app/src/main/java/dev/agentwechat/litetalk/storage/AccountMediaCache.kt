package dev.agentwechat.litetalk.storage

import android.content.Context
import android.system.Os
import java.io.File
import java.security.MessageDigest

/**
 * 账号隔离的有界磁盘媒体缓存（LRU 按文件 mtime 驱逐，单账号上限 128 MiB / 512 项）。
 * 所有目录与文件均设为本应用私有（0700 / 0600），不同账号按 SHA-256 哈希目录完全隔离。
 */
internal class AccountMediaCache(context: Context, account: String) {
    private val rootDir: File = File(
        File(context.applicationContext.cacheDir, "media_cache"),
        sha256Hex(account).take(24),
    )
    private val lock = Any()

    init {
        ensureDir(rootDir)
    }

    fun readBytes(category: String, key: String): ByteArray? = synchronized(lock) {
        val file = targetFile(category, key)
        if (!file.isFile || file.length() <= 0L) return null
        file.setLastModified(System.currentTimeMillis())
        runCatching { file.readBytes() }.getOrNull()
    }

    fun writeBytes(category: String, key: String, bytes: ByteArray): File? = synchronized(lock) {
        if (bytes.isEmpty() || bytes.size.toLong() > MAX_SINGLE_ENTRY_BYTES) return null
        val target = targetFile(category, key)
        ensureDir(target.parentFile ?: rootDir)
        val tmp = runCatching { File.createTempFile("cache-", ".tmp", target.parentFile ?: rootDir) }.getOrNull()
            ?: return null
        return try {
            runCatching { Os.chmod(tmp.path, 0x180) }
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                target.setLastModified(System.currentTimeMillis())
                evictLocked()
                target
            } else {
                tmp.delete()
                null
            }
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    /** 返回已缓存的文件句柄（若存在且非空），并刷新访问时间。 */
    fun getFile(category: String, key: String): File? = synchronized(lock) {
        val file = targetFile(category, key)
        if (!file.isFile || file.length() <= 0L) return null
        file.setLastModified(System.currentTimeMillis())
        file
    }

    /** 将一个已验证的本地文件复制到账号隔离缓存中，返回持久化后的缓存文件。 */
    fun putFile(category: String, key: String, source: File, ext: String = "bin"): File? = synchronized(lock) {
        val length = source.length()
        if (!source.isFile || length <= 0L || length > MAX_SINGLE_ENTRY_BYTES) return null
        val target = targetFile(category, key, ext)
        ensureDir(target.parentFile ?: rootDir)
        val tmp = runCatching { File.createTempFile("cache-", ".tmp", target.parentFile ?: rootDir) }.getOrNull()
            ?: return null
        return try {
            runCatching { Os.chmod(tmp.path, 0x180) }
            source.inputStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            }
            if (target.exists()) target.delete()
            if (tmp.renameTo(target)) {
                target.setLastModified(System.currentTimeMillis())
                evictLocked()
                target
            } else {
                tmp.delete()
                null
            }
        } catch (_: Throwable) {
            tmp.delete()
            null
        }
    }

    /** 按前缀查找带扩展名的缓存文件（用于视频/朋友圈/收藏附件保留真实后缀）。 */
    fun findFileWithAnyExt(category: String, key: String): File? = synchronized(lock) {
        val dir = File(rootDir, safeSegment(category))
        if (!dir.isDirectory) return null
        val prefix = "${sha256Hex(key).take(32)}."
        val hit = dir.listFiles()?.firstOrNull { it.isFile && it.name.startsWith(prefix) && it.length() > 0L }
            ?: return null
        hit.setLastModified(System.currentTimeMillis())
        hit
    }

    fun clear() = synchronized(lock) {
        runCatching { rootDir.deleteRecursively() }
        ensureDir(rootDir)
    }

    private fun targetFile(category: String, key: String, ext: String = "dat"): File {
        val cleanExt = ext.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(8).ifBlank { "dat" }
        val dir = File(rootDir, safeSegment(category))
        return File(dir, "${sha256Hex(key).take(32)}.$cleanExt")
    }

    private fun evictLocked() {
        val all = rootDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.toList()
        var totalBytes = all.sumOf { it.length() }
        if (totalBytes <= MAX_CACHE_BYTES && all.size <= MAX_ENTRIES) return
        val sorted = all.sortedBy { it.lastModified() }
        var remainingCount = sorted.size
        for (file in sorted) {
            if (totalBytes <= MAX_CACHE_BYTES && remainingCount <= MAX_ENTRIES) break
            val size = file.length()
            if (file.delete()) {
                totalBytes -= size
                remainingCount--
            }
        }
    }

    private fun ensureDir(dir: File) {
        if (!dir.exists()) dir.mkdirs()
        runCatching { Os.chmod(dir.path, 0x1c0) } // 0700
    }

    private fun safeSegment(raw: String): String =
        raw.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(24).ifBlank { "misc" }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val MAX_CACHE_BYTES = 128L * 1024 * 1024
        private const val MAX_SINGLE_ENTRY_BYTES = 48L * 1024 * 1024
        private const val MAX_ENTRIES = 512
    }
}
