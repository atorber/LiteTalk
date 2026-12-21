package dev.agentwechat.litetalk.mediacache

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID

/** 媒体缓存分类（对齐 iOS DownloadCacheCategory 里的媒体类型）。[wire] 同时是磁盘上的分类目录名。 */
internal enum class MediaCacheKind(val wire: String) {
    IMAGE("image"),
    VIDEO("video"),
    VOICE("voice"),
    FILE("file"),
    OTHER("other");

    companion object {
        fun fromWire(value: String?): MediaCacheKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * 媒体缓存索引的一条记录。对应 iOS MediaCacheIndex.Entry（slot / bytes / verified / accessed），
 * 安卓另加分类、相对路径、创建时间与「保留原件」标记。
 */
internal data class MediaCacheEntry(
    val slot: String,
    val relativePath: String,
    val kind: MediaCacheKind,
    val size: Long,
    val lastAccess: Long,
    val createdAt: Long,
    val retained: Boolean = false,
) {
    fun validationError(): String? = when {
        !validSlot(slot) -> "bad slot"
        !validRelativePath(relativePath) -> "bad relativePath"
        size < 1L || size > MAX_ENTRY_BYTES -> "bad size"
        createdAt < 0L -> "bad createdAt"
        lastAccess < createdAt -> "bad lastAccess"
        else -> null
    }

    val isValid: Boolean get() = validationError() == null

    fun toJson(): JSONObject = JSONObject()
        .put("slot", slot)
        .put("relativePath", relativePath)
        .put("kind", kind.wire)
        .put("size", size)
        .put("lastAccess", lastAccess)
        .put("createdAt", createdAt)
        .put("retained", retained)

    companion object {
        /** 单条媒体上限，对齐 iOS AttachedFile.maxDownloadBytes（512 MiB）。 */
        const val MAX_ENTRY_BYTES: Long = 512L * 1024L * 1024L

        /** LRU 淘汰顺序：lastAccess 升序，同一时间按 slot 升序（与 iOS media_lru 索引一致）。 */
        val LRU_ORDER: Comparator<MediaCacheEntry> =
            compareBy<MediaCacheEntry> { it.lastAccess }.thenBy { it.slot }

        /** iOS MediaCacheIndex.validSlot：64 位小写 hex + '-' + 64 位小写 hex，共 129 个字符。 */
        fun validSlot(slot: String): Boolean {
            if (slot.length != 129 || slot[64] != '-') return false
            for (i in slot.indices) {
                if (i == 64) continue
                val c = slot[i]
                if (!((c in '0'..'9') || (c in 'a'..'f'))) return false
            }
            return true
        }

        /** 相对路径必须留在账号缓存目录内：无绝对路径、无 . / .. 段、无反斜杠与控制字符。 */
        fun validRelativePath(path: String): Boolean {
            if (path.isEmpty() || path.length > 512) return false
            if (path.startsWith("/") || path.endsWith("/")) return false
            if (path.indexOf('\\') >= 0 || path.indexOf('\u0000') >= 0) return false
            val parts = path.split('/')
            if (parts.size < 2) return false
            for (part in parts) {
                if (part.isEmpty() || part == "." || part == "..") return false
                if (part.any { it.code < 0x20 || it.code == 0x7f }) return false
            }
            return true
        }

        /** 分类目录下的规范相对路径：<kind>/<slot>。 */
        fun relativePathFor(kind: MediaCacheKind, slot: String): String = kind.wire + "/" + slot

        fun fromJson(obj: JSONObject): MediaCacheEntry? {
            val slot = obj.optString("slot", "")
            val path = obj.optString("relativePath", "")
            val kind = MediaCacheKind.fromWire(obj.optString("kind", "")) ?: return null
            val size = (obj.opt("size") as? Number)?.toLong() ?: return null
            val lastAccess = (obj.opt("lastAccess") as? Number)?.toLong() ?: return null
            val createdAt = (obj.opt("createdAt") as? Number)?.toLong() ?: return null
            if (obj.opt("retained") !is Boolean) return null
            val entry = MediaCacheEntry(slot, path, kind, size, lastAccess, createdAt, obj.optBoolean("retained"))
            return entry.takeIf { it.isValid }
        }
    }
}

/** 索引存储损坏（坏 JSON / 坏 SQLite / 行校验失败）时抛出；[MediaCacheStore] 会删索引并按磁盘扫描重建。 */
internal class MediaCacheIndexCorruptException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 媒体缓存索引的读写接口；安卓生产实现是 SQLite，JVM 单测/无 Context 场景用 JSON 文件索引。 */
internal interface MediaCacheIndex : Closeable {
    /** 按 LRU 顺序（lastAccess 升序、slot 升序）返回全部条目。 */
    fun entries(): List<MediaCacheEntry>

    /** 插入或覆盖同 slot 的条目。 */
    fun put(entry: MediaCacheEntry)

    /** 用给定条目整表替换（清空后重建，用于索引重建）。 */
    fun replace(entries: Collection<MediaCacheEntry>)

    /** 按 slot 批量删除。 */
    fun remove(slots: Collection<String>)

    override fun close() {}
}

/**
 * 纯 Kotlin + org.json 的持久化索引（宿主 JVM 单测、以及无 Context 的调用方可直接用）。
 * 文件为 `{version:1, entries:[...]}`，每次写入走临时文件再 rename，损坏时抛 [MediaCacheIndexCorruptException]。
 * 生产 Android 走 [SqliteMediaCacheIndex]。
 */
internal class FileMediaCacheIndex(private val file: File) : MediaCacheIndex {
    private val lock = Any()

    override fun entries(): List<MediaCacheEntry> = synchronized(lock) {
        readLocked().sortedWith(MediaCacheEntry.LRU_ORDER)
    }

    override fun put(entry: MediaCacheEntry) {
        require(entry.isValid) { "invalid media cache entry: ${entry.validationError()}" }
        synchronized(lock) {
            val rows = ArrayList(readLocked().filter { it.slot != entry.slot })
            rows.add(entry)
            writeLocked(rows)
        }
    }

    override fun replace(entries: Collection<MediaCacheEntry>) {
        val rows = entries.toList()
        require(rows.all { it.isValid }) { "invalid media cache entry" }
        synchronized(lock) { writeLocked(rows) }
    }

    override fun remove(slots: Collection<String>) {
        if (slots.isEmpty()) return
        synchronized(lock) {
            val drop = slots.toHashSet()
            val rows = readLocked()
            val kept = rows.filter { it.slot !in drop }
            if (kept.size != rows.size) writeLocked(kept)
        }
    }

    private fun readLocked(): List<MediaCacheEntry> {
        if (!file.exists()) return emptyList()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            throw MediaCacheIndexCorruptException("unable to read media cache index", e)
        }
        if (text.isBlank()) throw MediaCacheIndexCorruptException("media cache index is empty")
        val root = try { JSONObject(text) } catch (e: Exception) {
            throw MediaCacheIndexCorruptException("media cache index is not valid JSON", e)
        }
        if (root.optInt("version", -1) != FORMAT_VERSION) {
            throw MediaCacheIndexCorruptException("unsupported media cache index version")
        }
        val array = root.optJSONArray("entries") ?: throw MediaCacheIndexCorruptException("media cache index missing entries")
        val out = ArrayList<MediaCacheEntry>(array.length())
        val seen = HashSet<String>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: throw MediaCacheIndexCorruptException("media cache index entry is damaged")
            val entry = MediaCacheEntry.fromJson(obj) ?: throw MediaCacheIndexCorruptException("media cache index entry failed validation")
            if (!seen.add(entry.slot)) throw MediaCacheIndexCorruptException("duplicate slot in media cache index")
            out.add(entry)
        }
        return out
    }

    private fun writeLocked(rows: List<MediaCacheEntry>) {
        val array = JSONArray()
        for (row in rows) array.put(row.toJson())
        val json = JSONObject().put("version", FORMAT_VERSION).put("entries", array)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp-" + UUID.randomUUID())
        try {
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        const val FILE_NAME = "index.json"
        private const val FORMAT_VERSION = 1

        /** 索引文件缺失不算损坏；内容不是合法索引（JSON/版本/条目校验失败）才算。 */
        fun isCorrupt(file: File): Boolean = try {
            FileMediaCacheIndex(file).entries()
            false
        } catch (e: Exception) {
            true
        }
    }
}
