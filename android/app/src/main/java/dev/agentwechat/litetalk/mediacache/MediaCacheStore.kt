package dev.agentwechat.litetalk.mediacache

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/** 配额常量：0 表示无限制，其余为字节数。默认 1 GiB（对齐 iOS 的 768 MiB 量级，安卓取整）。 */
internal object MediaCacheQuotas {
    const val MIB: Long = 1024L * 1024L
    const val UNLIMITED: Long = 0L
    const val DEFAULT_BYTES: Long = 1024L * MIB
    val PRESETS: List<Long> = listOf(UNLIMITED, 100L * MIB, 500L * MIB, 1024L * MIB, 2048L * MIB)

    fun isValid(bytes: Long): Boolean = bytes == UNLIMITED || bytes >= 1L

    fun normalized(bytes: Long): Long = if (isValid(bytes)) bytes else DEFAULT_BYTES
}

/** 一个账号的媒体缓存用量快照（全部以字节计）。retained* 为「保留原件」，不计入配额。 */
internal data class MediaCacheUsage(
    val totalBytes: Long = 0L,
    val retainedBytes: Long = 0L,
    val byKind: Map<MediaCacheKind, Long> = emptyMap(),
    val retainedByKind: Map<MediaCacheKind, Long> = emptyMap(),
    val entryCount: Int = 0,
    val retainedCount: Int = 0,
    val quotaBytes: Long = MediaCacheQuotas.DEFAULT_BYTES,
) {
    /** 会被配额/清理影响的普通缓存字节（总量减去保留原件）。 */
    val evictableBytes: Long get() = totalBytes - retainedBytes
    val isUnlimited: Boolean get() = quotaBytes == MediaCacheQuotas.UNLIMITED

    fun bytesFor(kind: MediaCacheKind): Long = byKind[kind] ?: 0L
    fun retainedBytesFor(kind: MediaCacheKind): Long = retainedByKind[kind] ?: 0L
}

internal enum class MediaCachePutRejection { INVALID_SLOT, TOO_LARGE, QUOTA_EXCEEDED, IO_ERROR }

internal sealed interface MediaCachePutResult {
    /** 写入成功；evictedSlots 是为此腾地方而按 LRU 淘汰的旧条目。 */
    data class Stored(val entry: MediaCacheEntry, val evictedSlots: List<String>) : MediaCachePutResult
    data class Rejected(val reason: MediaCachePutRejection) : MediaCachePutResult
}

internal data class MediaCacheClearResult(
    val removedCount: Int,
    val removedBytes: Long,
    val retainedKeptCount: Int,
    val retainedKeptBytes: Long,
    val protectedSkippedCount: Int = 0,
)

internal data class MediaCacheRefreshResult(
    val entries: Int,
    val recoveredFromDisk: Int,
    val droppedMissing: Int,
    val removedOrphans: Int,
    val rebuiltIndex: Boolean,
)

/** 内存里的解码 LRU（对齐 iOS SharedDecodedMediaCache 的 96 MiB / 128 条；安卓上限可注入）。 */
internal class MediaCacheMemoryLru(private val maxBytes: Long) {
    private val lock = Any()
    private val map = LinkedHashMap<String, ByteArray>(16, 0.75f, true)
    private var total = 0L

    fun put(slot: String, bytes: ByteArray) {
        if (maxBytes <= 0L || bytes.isEmpty() || bytes.size.toLong() > maxBytes) return
        synchronized(lock) {
            map.remove(slot)?.let { total -= it.size }
            map[slot] = bytes
            total += bytes.size
            trimLocked(maxBytes)
        }
    }

    fun get(slot: String): ByteArray? = synchronized(lock) { map[slot] }

    fun remove(slot: String) {
        synchronized(lock) { map.remove(slot)?.let { total -= it.size } }
    }

    fun clear(): Long = synchronized(lock) {
        val freed = total
        map.clear()
        total = 0L
        freed
    }

    fun trimTo(limitBytes: Long) {
        synchronized(lock) { trimLocked(limitBytes) }
    }

    private fun trimLocked(limit: Long) {
        val iterator = map.entries.iterator()
        while (total > limit && iterator.hasNext()) {
            val entry = iterator.next()
            total -= entry.value.size
            iterator.remove()
        }
    }

    fun bytes(): Long = synchronized(lock) { total }
    fun count(): Int = synchronized(lock) { map.size }

    /** 从最久未用到最近使用。 */
    fun slots(): List<String> = synchronized(lock) { map.keys.toList() }
}

internal fun mediaCacheSha256Hex(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val out = StringBuilder(digest.size * 2)
    for (b in digest) out.append("%02x".format(b))
    return out.toString()
}

/**
 * 本机媒体缓存：按账号隔离的目录 + 索引 + 配额 + LRU 淘汰。纯 Kotlin / java.io，可用临时目录在 JVM 单测；
 * Context 只存在于 [MediaCacheAndroid] 适配层。
 *
 * 目录：<cacheDir>/media-cache-v1/<sha256(account)>/
 *   - <kind>/<slot>  真实文件（slot = 64hex-64hex）
 *   - .index/index.json  FileMediaCacheIndex 索引（生产可注入 SqliteMediaCacheIndex）
 *   - quota.txt      该账号的配额（字节，0 = 无限制）
 *
 * 配额只约束「普通缓存」（totalBytes - retainedBytes）：保留原件与 iOS 一样不计入额度、不会被 LRU 淘汰或清理。
 */
internal class MediaCacheStore(
    cacheDir: File,
    account: String,
    private val indexFactory: (File) -> MediaCacheIndex = { dir ->
        FileMediaCacheIndex(File(dir, FileMediaCacheIndex.FILE_NAME))
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    memoryLimitBytes: Long = DEFAULT_MEMORY_LIMIT_BYTES,
) : Closeable {

    val accountKey: String = mediaCacheSha256Hex(account)
    val rootDir: File = File(File(cacheDir, ROOT_DIR_NAME), accountKey)
    val indexDir: File = File(rootDir, INDEX_DIR_NAME)

    private val memory = MediaCacheMemoryLru(memoryLimitBytes)
    private val lock = Any()
    private val activeReads = HashMap<String, Int>()
    private val writingSlots = HashSet<String>()
    private var index: MediaCacheIndex? = null
    private var initialized = false
    private var quotaBytes: Long = MediaCacheQuotas.DEFAULT_BYTES

    // ---------------------------------------------------------------- 对外读接口

    /** 当前用量快照（加载时会先做一次索引/磁盘对账）。 */
    fun usage(): MediaCacheUsage = synchronized(lock) {
        ensureLoadedLocked()
        val rows = index!!.entries()
        var total = 0L
        var retained = 0L
        val byKind = LinkedHashMap<MediaCacheKind, Long>()
        val retainedByKind = LinkedHashMap<MediaCacheKind, Long>()
        for (row in rows) {
            total += row.size
            byKind[row.kind] = (byKind[row.kind] ?: 0L) + row.size
            if (row.retained) {
                retained += row.size
                retainedByKind[row.kind] = (retainedByKind[row.kind] ?: 0L) + row.size
            }
        }
        MediaCacheUsage(
            totalBytes = total,
            retainedBytes = retained,
            byKind = byKind,
            retainedByKind = retainedByKind,
            entryCount = rows.size,
            retainedCount = rows.count { it.retained },
            quotaBytes = quotaBytes,
        )
    }

    /** 索引中的条目（LRU 顺序）。 */
    fun entries(): List<MediaCacheEntry> = synchronized(lock) {
        ensureLoadedLocked()
        index!!.entries()
    }

    fun quotaBytes(): Long = synchronized(lock) {
        ensureLoadedLocked()
        quotaBytes
    }

    fun fileFor(entry: MediaCacheEntry): File = File(rootDir, entry.relativePath)

    // ---------------------------------------------------------------- 配额

    /** 设置配额（字节）；0 = 无限制。会立刻持久化；已超额的旧缓存留到下次 put 才按 LRU 淘汰。 */
    fun setQuota(bytes: Long) {
        require(MediaCacheQuotas.isValid(bytes)) { "invalid media cache quota: $bytes" }
        synchronized(lock) {
            ensureLoadedLocked()
            quotaBytes = bytes
            writeQuotaLocked(bytes)
        }
    }

    // ---------------------------------------------------------------- 写入

    /** 写入一份内存中的小媒体（图片等）；超配额会按 LRU 淘汰旧条目，仍放不下则拒绝。 */
    fun put(
        slot: String,
        kind: MediaCacheKind,
        bytes: ByteArray,
        retained: Boolean = false,
        now: Long = clock(),
    ): MediaCachePutResult =
        putInternal(slot, kind, bytes.size.toLong(), retained, now, memoryCopy = bytes) { temp -> temp.writeBytes(bytes) }

    /** 写入一份已落盘的文件（视频/语音等较大媒体），会复制进缓存目录并返回是否接受。 */
    fun putFile(
        slot: String,
        kind: MediaCacheKind,
        source: File,
        retained: Boolean = false,
        now: Long = clock(),
    ): MediaCachePutResult {
        if (!source.isFile) return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
        return putInternal(slot, kind, source.length(), retained, now) { temp ->
            source.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
        }
    }

    /** 流式写入：先落临时文件，超过 512 MiB 立即中止。调用方负责关闭 input。 */
    fun putStream(
        slot: String,
        kind: MediaCacheKind,
        input: InputStream,
        retained: Boolean = false,
        now: Long = clock(),
    ): MediaCachePutResult {
        synchronized(lock) {
            ensureLoadedLocked()
            ensureRootDirsLocked()
        }
        val staging = File(indexDir, STAGING_PREFIX + UUID.randomUUID())
        try {
            var total = 0L
            staging.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MediaCacheEntry.MAX_ENTRY_BYTES) {
                        return MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE)
                    }
                    output.write(buffer, 0, read)
                }
            }
            if (total == 0L) return MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE)
            return putFile(slot, kind, staging, retained, now)
        } catch (e: IOException) {
            return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
        } finally {
            staging.delete()
        }
    }

    private fun putInternal(
        slot: String,
        kind: MediaCacheKind,
        size: Long,
        retained: Boolean,
        now: Long,
        memoryCopy: ByteArray? = null,
        writePayload: (File) -> Unit,
    ): MediaCachePutResult {
        synchronized(lock) {
            if (!MediaCacheEntry.validSlot(slot)) return MediaCachePutResult.Rejected(MediaCachePutRejection.INVALID_SLOT)
            if (size < 1L || size > MediaCacheEntry.MAX_ENTRY_BYTES) {
                return MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE)
            }
            ensureLoadedLocked()
            val idx = index!!
            writingSlots.add(slot)
            try {
                val current = idx.entries()
                val existing = current.firstOrNull { it.slot == slot }
                // 覆盖已保留的原件时不丢 retained 标记。
                val effectiveRetained = retained || existing?.retained == true
                val others = current.filter { it.slot != slot && !it.retained }
                var evictableBytes = others.sumOf { it.size }
                var evictableCount = others.size
                val candidates = ArrayList(
                    others.filter { !isProtectedLocked(it.slot) }.sortedWith(MediaCacheEntry.LRU_ORDER),
                )
                val evicted = ArrayList<MediaCacheEntry>()
                if (!effectiveRetained) {
                    while (candidates.isNotEmpty() &&
                        (overQuotaLocked(evictableBytes + size) || evictableCount + 1 > maxEntries)
                    ) {
                        val victim = candidates.removeAt(0)
                        evicted.add(victim)
                        evictableBytes -= victim.size
                        evictableCount -= 1
                    }
                    if (overQuotaLocked(evictableBytes + size) || evictableCount + 1 > maxEntries) {
                        return MediaCachePutResult.Rejected(MediaCachePutRejection.QUOTA_EXCEEDED)
                    }
                }
                val rel = MediaCacheEntry.relativePathFor(kind, slot)
                val dest = safeFileLocked(rel)
                    ?: return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
                dest.parentFile?.mkdirs()
                val temp = File(dest.parentFile, ".tmp-" + UUID.randomUUID())
                try {
                    writePayload(temp)
                    if (!temp.isFile || temp.length() != size) {
                        temp.delete()
                        return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
                    }
                    if (existing != null && existing.relativePath != rel) {
                        safeFileLocked(existing.relativePath)?.delete()
                    }
                    if (dest.exists()) dest.delete()
                    if (!temp.renameTo(dest)) {
                        temp.copyTo(dest, overwrite = true)
                        temp.delete()
                    }
                } catch (e: Exception) {
                    temp.delete()
                    return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
                }
                if (evicted.isNotEmpty()) {
                    idx.remove(evicted.map { it.slot })
                    for (victim in evicted) {
                        safeFileLocked(victim.relativePath)?.delete()
                        memory.remove(victim.slot)
                    }
                }
                val createdAt = existing?.createdAt ?: now
                val entry = MediaCacheEntry(
                    slot = slot,
                    relativePath = rel,
                    kind = kind,
                    size = size,
                    lastAccess = maxOf(now, createdAt),
                    createdAt = createdAt,
                    retained = effectiveRetained,
                )
                if (!entry.isValid) return MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR)
                idx.put(entry)
                if (!entry.retained && memoryCopy != null) memory.put(slot, memoryCopy)
                return MediaCachePutResult.Stored(entry, evicted.map { it.slot })
            } finally {
                writingSlots.remove(slot)
            }
        }
    }

    // ---------------------------------------------------------------- 访问 / 占用

    /** 记录一次访问（更新 LRU 位置）。 */
    fun touch(slot: String, now: Long = clock()): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val idx = index!!
        val entry = idx.entries().firstOrNull { it.slot == slot } ?: return false
        val updated = entry.copy(lastAccess = maxOf(now, entry.createdAt))
        if (updated != entry) idx.put(updated)
        true
    }

    /** 标记某 slot 正在被读取（例如视频正在播放）：淘汰与清理都会跳过它。可嵌套。 */
    fun beginUse(slot: String) {
        synchronized(lock) { activeReads[slot] = (activeReads[slot] ?: 0) + 1 }
    }

    fun endUse(slot: String) {
        synchronized(lock) {
            val next = (activeReads[slot] ?: 0) - 1
            if (next <= 0) activeReads.remove(slot) else activeReads[slot] = next
        }
    }

    fun <T> withSlotInUse(slot: String, block: () -> T): T {
        beginUse(slot)
        try {
            return block()
        } finally {
            endUse(slot)
        }
    }

    private fun isProtectedLocked(slot: String): Boolean =
        (activeReads[slot] ?: 0) > 0 || slot in writingSlots

    // ---------------------------------------------------------------- 删除 / 清理

    fun remove(slot: String): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val idx = index!!
        val entry = idx.entries().firstOrNull { it.slot == slot } ?: return false
        idx.remove(listOf(slot))
        safeFileLocked(entry.relativePath)?.delete()
        memory.remove(slot)
        true
    }

    /** 清理普通缓存：kind == null 清全部，否则只清该分类。保留原件 / 被占用 / 正在写的条目跳过。 */
    fun clear(kind: MediaCacheKind? = null): MediaCacheClearResult = synchronized(lock) {
        ensureLoadedLocked()
        val idx = index!!
        val rows = idx.entries().filter { kind == null || it.kind == kind }
        val retained = rows.filter { it.retained }
        val candidates = rows.filter { !it.retained }
        val protectedRows = candidates.filter { isProtectedLocked(it.slot) }
        val removable = candidates.filter { !isProtectedLocked(it.slot) }
        if (removable.isNotEmpty()) {
            idx.remove(removable.map { it.slot })
            for (row in removable) {
                safeFileLocked(row.relativePath)?.delete()
                memory.remove(row.slot)
            }
        }
        pruneEmptyKindDirsLocked()
        MediaCacheClearResult(
            removedCount = removable.size,
            removedBytes = removable.sumOf { it.size },
            retainedKeptCount = retained.size,
            retainedKeptBytes = retained.sumOf { it.size },
            protectedSkippedCount = protectedRows.size,
        )
    }

    private fun pruneEmptyKindDirsLocked() {
        for (child in rootDir.listFiles().orEmpty()) {
            if (child.isDirectory && child != indexDir && MediaCacheKind.fromWire(child.name) != null) {
                if (child.listFiles().orEmpty().isEmpty()) child.delete()
            }
        }
    }

    // ---------------------------------------------------------------- 索引/磁盘对账

    /**
     * 重新扫描磁盘：删除孤儿文件（非法 slot / 未知分类 / 临时文件），补齐索引里缺的条目，
     * 丢弃文件已不存在的条目；索引损坏（JSON/SQLite 读不出）则删掉索引并按目录全量重建。
     */
    fun refresh(): MediaCacheRefreshResult = synchronized(lock) {
        ensureRootDirsLocked()
        quotaBytes = readQuotaLocked()

        var rebuiltIndex = false
        var loaded: List<MediaCacheEntry> = emptyList()
        try {
            loaded = obtainIndexLocked().entries()
        } catch (e: Exception) {
            rebuiltIndex = true
            discardIndexLocked()
            loaded = obtainIndexLocked().entries()
        }

        val bySlot = LinkedHashMap<String, MediaCacheEntry>()
        var droppedMissing = 0
        for (entry in loaded) {
            val file = safeFileLocked(entry.relativePath)
            if (file == null || !file.isFile || file.length() != entry.size) {
                droppedMissing += 1
                continue
            }
            bySlot[entry.slot] = entry
        }

        var recoveredFromDisk = 0
        var removedOrphans = 0
        for (diskFile in scanDiskFilesLocked()) {
            if (bySlot.containsKey(diskFile.slot)) continue
            val length = diskFile.file.length()
            if (length < 1L || length > MediaCacheEntry.MAX_ENTRY_BYTES) {
                if (diskFile.file.delete()) removedOrphans += 1
                continue
            }
            val stamp = diskFile.file.lastModified().let { if (it > 0L) it else clock() }
            val entry = MediaCacheEntry(
                slot = diskFile.slot,
                relativePath = diskFile.relativePath,
                kind = diskFile.kind,
                size = length,
                lastAccess = stamp,
                createdAt = stamp,
                retained = false,
            )
            if (entry.isValid) {
                bySlot[entry.slot] = entry
                recoveredFromDisk += 1
            } else if (diskFile.file.delete()) {
                removedOrphans += 1
            }
        }

        val livePaths = HashSet<String>()
        for (entry in bySlot.values) livePaths.add(entry.relativePath)
        for (child in rootDir.listFiles().orEmpty()) {
            if (child == indexDir) continue
            if (child.isDirectory) {
                val kind = MediaCacheKind.fromWire(child.name)
                if (kind == null) {
                    removedOrphans += deleteTree(child)
                    continue
                }
                for (file in child.listFiles().orEmpty()) {
                    if (file.isDirectory) {
                        removedOrphans += deleteTree(file)
                        continue
                    }
                    val rel = kind.wire + "/" + file.name
                    if (rel !in livePaths && file.delete()) removedOrphans += 1
                }
            } else if (child.isFile && child.name != QUOTA_FILE_NAME) {
                if (child.delete()) removedOrphans += 1
            }
        }

        val ordered = bySlot.values.sortedWith(MediaCacheEntry.LRU_ORDER)
        if (rebuiltIndex || ordered != loaded.sortedWith(MediaCacheEntry.LRU_ORDER)) {
            obtainIndexLocked().replace(ordered)
        }
        initialized = true
        MediaCacheRefreshResult(
            entries = ordered.size,
            recoveredFromDisk = recoveredFromDisk,
            droppedMissing = droppedMissing,
            removedOrphans = removedOrphans,
            rebuiltIndex = rebuiltIndex,
        )
    }

    /** 释放内存里的解码缓存（系统低内存回调）；磁盘缓存与索引不受影响。 */
    fun onLowMemory(): Long = memory.clear()

    fun memoryBytes(): Long = memory.bytes()
    fun memoryCount(): Int = memory.count()
    fun memorySlots(): List<String> = memory.slots()
    fun memoryGet(slot: String): ByteArray? = memory.get(slot)

    override fun close() {
        synchronized(lock) {
            try { index?.close() } catch (_: Exception) {}
            index = null
            initialized = false
        }
    }

    // ---------------------------------------------------------------- 内部工具

    private fun ensureLoadedLocked() {
        if (!initialized) refresh()
    }

    private fun ensureRootDirsLocked() {
        if (!rootDir.exists()) rootDir.mkdirs()
        if (!indexDir.exists()) indexDir.mkdirs()
    }

    private fun obtainIndexLocked(): MediaCacheIndex {
        index?.let { return it }
        ensureRootDirsLocked()
        val created = indexFactory(indexDir)
        index = created
        return created
    }

    private fun discardIndexLocked() {
        try { index?.close() } catch (_: Exception) {}
        index = null
        for (file in indexDir.listFiles().orEmpty()) {
            if (file.isFile) file.delete()
        }
        indexDir.mkdirs()
    }

    private fun safeFileLocked(relativePath: String): File? {
        if (!MediaCacheEntry.validRelativePath(relativePath)) return null
        return try {
            val root = rootDir.canonicalFile
            val candidate = File(rootDir, relativePath).canonicalFile
            if (candidate == root || !candidate.path.startsWith(root.path + File.separator)) null else candidate
        } catch (e: IOException) {
            null
        }
    }

    private class DiskFile(
        val slot: String,
        val relativePath: String,
        val kind: MediaCacheKind,
        val file: File,
    )

    private fun scanDiskFilesLocked(): List<DiskFile> {
        val out = ArrayList<DiskFile>()
        for (dir in rootDir.listFiles().orEmpty()) {
            if (!dir.isDirectory || dir == indexDir) continue
            val kind = MediaCacheKind.fromWire(dir.name) ?: continue
            for (file in dir.listFiles().orEmpty()) {
                if (!file.isFile) continue
                val slot = file.name
                if (!MediaCacheEntry.validSlot(slot)) continue
                out.add(DiskFile(slot, kind.wire + "/" + slot, kind, file))
            }
        }
        return out
    }

    private fun deleteTree(file: File): Int {
        var count = 0
        try {
            if (Files.isSymbolicLink(file.toPath())) return if (file.delete()) 1 else 0
        } catch (_: Exception) {
            // fall through: treat as plain file
        }
        if (file.isDirectory) {
            for (child in file.listFiles().orEmpty()) count += deleteTree(child)
        }
        if (file.delete()) count += 1
        return count
    }

    private fun overQuotaLocked(bytes: Long): Boolean =
        quotaBytes != MediaCacheQuotas.UNLIMITED && bytes > quotaBytes

    private fun readQuotaLocked(): Long {
        val file = File(rootDir, QUOTA_FILE_NAME)
        if (!file.isFile) return MediaCacheQuotas.DEFAULT_BYTES
        val value = try { file.readText(Charsets.UTF_8).trim().toLongOrNull() } catch (e: Exception) { null }
        return if (value != null && MediaCacheQuotas.isValid(value)) value else MediaCacheQuotas.DEFAULT_BYTES
    }

    private fun writeQuotaLocked(bytes: Long) {
        ensureRootDirsLocked()
        val temp = File(rootDir, QUOTA_FILE_NAME + ".tmp-" + UUID.randomUUID())
        temp.writeText(bytes.toString(), Charsets.UTF_8)
        val target = File(rootDir, QUOTA_FILE_NAME)
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    companion object {
        const val ROOT_DIR_NAME = "media-cache-v1"
        const val INDEX_DIR_NAME = ".index"
        const val QUOTA_FILE_NAME = "quota.txt"
        const val DEFAULT_MAX_ENTRIES = 256
        const val DEFAULT_MEMORY_LIMIT_BYTES = 96L * 1024L * 1024L
        private const val STAGING_PREFIX = "incoming-"
    }
}
