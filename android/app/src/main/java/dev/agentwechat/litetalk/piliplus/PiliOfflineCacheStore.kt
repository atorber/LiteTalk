package dev.agentwechat.litetalk.piliplus

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class PiliOfflineEntry(
    val bvid: String,
    val cid: Long,
    val title: String,
    val author: String,
    val sourceUrl: String,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val status: String, // "downloading" | "paused" | "completed" | "failed"
    val localPath: String,
    val updatedAtMs: Long,
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val isCompleted: Boolean
        get() = status == "completed" && localPath.isNotBlank() && File(localPath).exists()
}

/**
 * Per-account offline video cache with HTTP `Range` resumable download support.
 * Stores partial `.part` files and finalized `.mp4` files inside app-private storage.
 */
internal class PiliOfflineCacheStore(
    context: Context,
    accountId: String,
) {
    private val appContext = context.applicationContext
    private val cacheDir = File(appContext.filesDir, "pili_offline_cache/acct_${accountId.hashCode()}").apply {
        mkdirs()
    }
    private val indexFile = File(cacheDir, "index.json")
    private val ioLock = Any()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()

    fun listEntries(): List<PiliOfflineEntry> = synchronized(ioLock) {
        readIndexLocked().sortedByDescending { it.updatedAtMs }
    }

    fun findCompletedPath(bvid: String): String? = synchronized(ioLock) {
        readIndexLocked().firstOrNull { it.bvid == bvid && it.isCompleted }?.localPath
    }

    fun cancelDownload(bvid: String) {
        cancelFlags[bvid]?.set(true)
    }

    fun deleteEntry(bvid: String) {
        cancelDownload(bvid)
        synchronized(ioLock) {
            val safe = sanitizeFileId(bvid)
            File(cacheDir, "$safe.mp4").delete()
            File(cacheDir, "$safe.part").delete()
            val remaining = readIndexLocked().filterNot { it.bvid == bvid }
            writeIndexLocked(remaining)
        }
    }

    suspend fun downloadWithRangeResume(
        item: BiliVideoItem,
        playUrl: String,
        cookieHeader: String,
        onProgress: (PiliOfflineEntry) -> Unit,
    ): Result<PiliOfflineEntry> = withContext(Dispatchers.IO) {
        val safe = sanitizeFileId(item.bvid)
        val partFile = File(cacheDir, "$safe.part")
        val finalFile = File(cacheDir, "$safe.mp4")
        val cancelFlag = AtomicBoolean(false)
        cancelFlags[item.bvid] = cancelFlag

        runCatching {
            if (finalFile.exists() && finalFile.length() > 0L) {
                val done = PiliOfflineEntry(
                    bvid = item.bvid,
                    cid = item.cid,
                    title = item.title,
                    author = item.author,
                    sourceUrl = playUrl,
                    totalBytes = finalFile.length(),
                    downloadedBytes = finalFile.length(),
                    status = "completed",
                    localPath = finalFile.absolutePath,
                    updatedAtMs = System.currentTimeMillis(),
                )
                upsertEntry(done)
                onProgress(done)
                return@runCatching done
            }

            val existingBytes = if (partFile.exists()) partFile.length() else 0L
            val conn = (URL(playUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("Referer", "https://www.bilibili.com/")
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
                )
                if (cookieHeader.isNotBlank()) {
                    setRequestProperty("Cookie", cookieHeader)
                }
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }

            try {
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("离线缓存下载失败 (HTTP $code)")
                }
                val isResume = code == HttpURLConnection.HTTP_PARTIAL && existingBytes > 0L
                val startOffset = if (isResume) existingBytes else 0L
                val totalBytes = parseTotalBytes(conn, startOffset)

                var downloaded = startOffset
                var lastEmit = 0L
                PiliDownloadService.reportProgress(appContext, item.title, 0, "正在连接并准备 Range 续传…")

                FileOutputStream(partFile, isResume).use { fos ->
                    conn.inputStream.use { input ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (cancelFlag.get()) {
                                val paused = PiliOfflineEntry(
                                    bvid = item.bvid,
                                    cid = item.cid,
                                    title = item.title,
                                    author = item.author,
                                    sourceUrl = playUrl,
                                    totalBytes = totalBytes,
                                    downloadedBytes = downloaded,
                                    status = "paused",
                                    localPath = "",
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                                upsertEntry(paused)
                                onProgress(paused)
                                PiliDownloadService.stop(appContext)
                                return@runCatching paused
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            downloaded += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 350L) {
                                lastEmit = now
                                val entry = PiliOfflineEntry(
                                    bvid = item.bvid,
                                    cid = item.cid,
                                    title = item.title,
                                    author = item.author,
                                    sourceUrl = playUrl,
                                    totalBytes = maxOf(totalBytes, downloaded),
                                    downloadedBytes = downloaded,
                                    status = "downloading",
                                    localPath = "",
                                    updatedAtMs = now,
                                )
                                upsertEntry(entry)
                                onProgress(entry)
                                PiliDownloadService.reportProgress(
                                    appContext,
                                    item.title,
                                    (entry.progress * 100).toInt(),
                                )
                            }
                        }
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
                val completed = PiliOfflineEntry(
                    bvid = item.bvid,
                    cid = item.cid,
                    title = item.title,
                    author = item.author,
                    sourceUrl = playUrl,
                    totalBytes = finalFile.length(),
                    downloadedBytes = finalFile.length(),
                    status = "completed",
                    localPath = finalFile.absolutePath,
                    updatedAtMs = System.currentTimeMillis(),
                )
                upsertEntry(completed)
                onProgress(completed)
                PiliDownloadService.reportCompleted(appContext, item.title)
                completed
            } finally {
                conn.disconnect()
                cancelFlags.remove(item.bvid)
            }
        }.onFailure {
            PiliDownloadService.stop(appContext)
            val failed = PiliOfflineEntry(
                bvid = item.bvid,
                cid = item.cid,
                title = item.title,
                author = item.author,
                sourceUrl = playUrl,
                totalBytes = 0L,
                downloadedBytes = if (partFile.exists()) partFile.length() else 0L,
                status = "failed",
                localPath = "",
                updatedAtMs = System.currentTimeMillis(),
            )
            upsertEntry(failed)
            onProgress(failed)
        }
    }

    private fun parseTotalBytes(conn: HttpURLConnection, startOffset: Long): Long {
        val range = conn.getHeaderField("Content-Range")
        if (!range.isNullOrBlank()) {
            val total = range.substringAfterLast('/').trim().toLongOrNull()
            if (total != null && total > 0L) return total
        }
        val cl = conn.contentLengthLong
        return if (cl > 0L) startOffset + cl else 0L
    }

    private fun upsertEntry(entry: PiliOfflineEntry) = synchronized(ioLock) {
        val next = readIndexLocked().filterNot { it.bvid == entry.bvid } + entry
        writeIndexLocked(next)
    }

    private fun readIndexLocked(): List<PiliOfflineEntry> {
        if (!indexFile.exists()) return emptyList()
        val raw = runCatching { indexFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val bvid = obj.optString("bvid")
                if (bvid.isBlank()) continue
                add(
                    PiliOfflineEntry(
                        bvid = bvid,
                        cid = obj.optLong("cid", 0L),
                        title = obj.optString("title", bvid),
                        author = obj.optString("author", ""),
                        sourceUrl = obj.optString("sourceUrl", ""),
                        totalBytes = obj.optLong("totalBytes", 0L),
                        downloadedBytes = obj.optLong("downloadedBytes", 0L),
                        status = obj.optString("status", "paused"),
                        localPath = obj.optString("localPath", ""),
                        updatedAtMs = obj.optLong("updatedAtMs", 0L),
                    ),
                )
            }
        }
    }

    private fun writeIndexLocked(entries: List<PiliOfflineEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("bvid", e.bvid)
                    put("cid", e.cid)
                    put("title", e.title)
                    put("author", e.author)
                    put("sourceUrl", e.sourceUrl)
                    put("totalBytes", e.totalBytes)
                    put("downloadedBytes", e.downloadedBytes)
                    put("status", e.status)
                    put("localPath", e.localPath)
                    put("updatedAtMs", e.updatedAtMs)
                },
            )
        }
        runCatching { indexFile.writeText(arr.toString(), Charsets.UTF_8) }
    }

    private fun sanitizeFileId(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "video" }
}
