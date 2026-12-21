package dev.agentwechat.litetalk.mediacache

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

class MediaCacheStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_000L

    private fun slot(seed: String): String =
        mediaCacheSha256Hex("slot-left:" + seed) + "-" + mediaCacheSha256Hex("slot-right:" + seed)

    private fun newStore(
        cacheDir: File = tmp.root,
        account: String = "account-1",
        maxEntries: Int = 256,
        memoryLimitBytes: Long = 96L * 1024L * 1024L,
    ): MediaCacheStore = MediaCacheStore(
        cacheDir = cacheDir,
        account = account,
        indexFactory = { dir -> FileMediaCacheIndex(File(dir, FileMediaCacheIndex.FILE_NAME)) },
        clock = { now },
        maxEntries = maxEntries,
        memoryLimitBytes = memoryLimitBytes,
    )

    private fun MediaCacheStore.putOk(
        seed: String,
        kind: MediaCacheKind = MediaCacheKind.IMAGE,
        size: Int = 10,
        retained: Boolean = false,
    ): MediaCachePutResult.Stored {
        val result = put(slot(seed), kind, ByteArray(size) { (it + 1).toByte() }, retained, now)
        assertTrue("expected Stored for $seed but was $result", result is MediaCachePutResult.Stored)
        return result as MediaCachePutResult.Stored
    }

    @Test
    fun put_storesFileAndUsageByKind() {
        val store = newStore()
        store.use {
            val s = store.putOk("a", MediaCacheKind.IMAGE, 10)
            assertEquals(slot("a"), s.entry.slot)
            assertEquals("image/" + slot("a"), s.entry.relativePath)
            assertEquals(10L, s.entry.size)
            assertEquals(1_000L, s.entry.createdAt)
            assertTrue(s.evictedSlots.isEmpty())
            val file = store.fileFor(s.entry)
            assertTrue(file.isFile)
            assertEquals(10L, file.length())

            store.putOk("b", MediaCacheKind.VIDEO, 20)
            store.putOk("c", MediaCacheKind.VIDEO, 5)
            val usage = store.usage()
            assertEquals(35L, usage.totalBytes)
            assertEquals(0L, usage.retainedBytes)
            assertEquals(3, usage.entryCount)
            assertEquals(10L, usage.bytesFor(MediaCacheKind.IMAGE))
            assertEquals(25L, usage.bytesFor(MediaCacheKind.VIDEO))
            assertEquals(0L, usage.bytesFor(MediaCacheKind.VOICE))
            assertEquals(35L, usage.evictableBytes)
            assertEquals(3, store.entries().size)
        }
    }

    @Test
    fun quotaBoundary_exactFitAllowedAndNextPutEvictsOldest() {
        val store = newStore()
        store.use {
            store.setQuota(20L)
            val a = store.putOk("a", size = 10)
            now = 2_000L
            val b = store.putOk("b", size = 10)
            assertEquals(0, b.evictedSlots.size)
            assertEquals(20L, store.usage().totalBytes)

            now = 3_000L
            val c = store.putOk("c", size = 1)
            assertEquals(listOf(slot("a")), c.evictedSlots)
            assertFalse(store.fileFor(a.entry).exists())
            assertTrue(store.fileFor(b.entry).exists())
            assertEquals(11L, store.usage().totalBytes)
            assertEquals(2, store.entries().size)
        }
    }

    @Test
    fun singleEntryEqualToQuotaSucceeds_thenEvictedByNextPut() {
        val store = newStore()
        store.use {
            store.setQuota(20L)
            store.putOk("big", size = 20)
            assertEquals(20L, store.usage().totalBytes)
            now = 5_000L
            val next = store.putOk("tiny", size = 1)
            assertEquals(listOf(slot("big")), next.evictedSlots)
            assertEquals(1L, store.usage().totalBytes)
        }
    }

    @Test
    fun entryLargerThanQuota_isRejectedWithoutWriting() {
        val store = newStore()
        store.use {
            store.setQuota(10L)
            val rejected = store.put(slot("x"), MediaCacheKind.IMAGE, ByteArray(11), false, now)
            assertEquals(MediaCachePutResult.Rejected(MediaCachePutRejection.QUOTA_EXCEEDED), rejected)
            assertEquals(0, store.entries().size)
            assertFalse(File(store.rootDir, "image/${slot("x")}").exists())
        }
    }

    @Test
    fun unlimitedQuota_neverEvicts() {
        val store = newStore()
        store.use {
            store.setQuota(MediaCacheQuotas.UNLIMITED)
            for (i in 0 until 20) {
                now += 1
                store.putOk("u$i", size = 5)
            }
            assertEquals(20, store.entries().size)
            assertEquals(100L, store.usage().totalBytes)
            assertTrue(store.usage().isUnlimited)
        }
    }

    @Test
    fun lru_evictsLeastRecentlyAccessedAndTouchRefreshesOrder() {
        val store = newStore()
        store.use {
            store.setQuota(30L)
            now = 100L; store.putOk("a")
            now = 200L; store.putOk("b")
            now = 300L; store.putOk("c")

            assertTrue(store.touch(slot("a"), now = 400L))
            assertEquals(listOf(slot("b"), slot("c"), slot("a")), store.entries().map { it.slot })

            now = 500L
            val d = store.putOk("d")
            assertEquals(listOf(slot("b")), d.evictedSlots)
            assertEquals(setOf(slot("a"), slot("c"), slot("d")), store.entries().map { it.slot }.toSet())
            assertFalse(store.touch("missing", 600L))
        }
    }

    @Test
    fun lru_tiesAreBrokenBySlotAscending() {
        val store = newStore()
        store.use {
            store.setQuota(20L)
            now = 100L
            store.putOk("t1")
            store.putOk("t2")
            val expectedVictim = listOf(slot("t1"), slot("t2")).sorted().first()
            val third = store.putOk("t3")
            assertEquals(listOf(expectedVictim), third.evictedSlots)
        }
    }

    @Test
    fun retained_bypassesQuotaAndIsNeverEvictedOrCleared() {
        val store = newStore()
        store.use {
            store.setQuota(20L)
            val kept = store.putOk("kept", MediaCacheKind.VIDEO, 30, retained = true)
            assertTrue(kept.entry.retained)
            assertEquals(30L, store.usage().totalBytes)
            assertEquals(30L, store.usage().retainedBytes)

            val normal = store.putOk("normal", MediaCacheKind.IMAGE, 15)
            assertFalse(normal.entry.retained)
            val usage = store.usage()
            assertEquals(45L, usage.totalBytes)
            assertEquals(30L, usage.retainedBytes)
            assertEquals(15L, usage.evictableBytes)
            assertEquals(30L, usage.retainedBytesFor(MediaCacheKind.VIDEO))
            assertEquals(1, usage.retainedCount)

            now = 4_000L
            val second = store.putOk("normal2", MediaCacheKind.IMAGE, 10)
            assertEquals(listOf(slot("normal")), second.evictedSlots)
            assertTrue(store.fileFor(kept.entry).isFile)
            assertEquals(slot("kept"), store.entries().first { it.retained }.slot)

            val cleared = store.clear()
            assertEquals(1, cleared.removedCount)
            assertEquals(10L, cleared.removedBytes)
            assertEquals(1, cleared.retainedKeptCount)
            assertEquals(30L, cleared.retainedKeptBytes)
            assertTrue(store.fileFor(kept.entry).isFile)
            assertEquals(30L, store.usage().totalBytes)
            assertEquals(1, store.entries().size)
        }
    }

    @Test
    fun replacingRetainedEntryWithoutFlag_keepsRetained() {
        val store = newStore()
        store.use {
            store.putOk("keep", MediaCacheKind.FILE, 12, retained = true)
            now = 2_000L
            val replaced = store.putOk("keep", MediaCacheKind.FILE, 18, retained = false)
            assertTrue(replaced.entry.retained)
            assertEquals(1, store.entries().size)
            assertEquals(18L, store.entries().single().size)
            assertEquals(1_000L, store.entries().single().createdAt)
            assertEquals(2_000L, store.entries().single().lastAccess)
        }
    }

    @Test
    fun inUseEntry_isNotEvictedOrClearedUntilReleased() {
        val store = newStore()
        store.use {
            store.setQuota(20L)
            store.putOk("a", size = 10)
            store.beginUse(slot("a"))
            val rejected = store.put(slot("b"), MediaCacheKind.IMAGE, ByteArray(15), false, now + 1)
            assertEquals(MediaCachePutResult.Rejected(MediaCachePutRejection.QUOTA_EXCEEDED), rejected)
            assertEquals(listOf(slot("a")), store.entries().map { it.slot })

            store.setQuota(MediaCacheQuotas.UNLIMITED)
            store.putOk("c", size = 10)
            val cleared = store.clear()
            assertEquals(1, cleared.protectedSkippedCount)
            assertEquals(listOf(slot("a")), store.entries().map { it.slot })

            store.endUse(slot("a"))
            store.setQuota(10L)
            val after = store.putOk("d", size = 1)
            assertEquals(listOf(slot("a")), after.evictedSlots)
        }
    }

    @Test
    fun withSlotInUse_marksAndReleases() {
        val store = newStore()
        store.use {
            store.putOk("a")
            val seen = store.withSlotInUse(slot("a")) { store.clear().protectedSkippedCount }
            assertEquals(1, seen)
            assertEquals(1, store.entries().size)
            assertEquals(1, store.clear().removedCount)
            assertEquals(0, store.entries().size)
        }
    }

    @Test
    fun maxEntries_evictsOldestWhenFull_andReplacementIsAllowed() {
        val store = newStore(maxEntries = 2)
        store.use {
            store.setQuota(MediaCacheQuotas.UNLIMITED)
            now = 100L; store.putOk("a")
            now = 200L; store.putOk("b")
            now = 300L; store.putOk("same-slot", size = 3)
            assertEquals(2, store.entries().size)
            // 用第 2 个槽位替换（不新增名额）。
            now = 400L
            val replace = store.put(slot("b"), MediaCacheKind.IMAGE, ByteArray(4), false, now)
            assertTrue(replace is MediaCachePutResult.Stored)
            assertTrue((replace as MediaCachePutResult.Stored).evictedSlots.isEmpty())
            assertEquals(2, store.entries().size)
            now = 500L; store.putOk("c")
            assertEquals(2, store.entries().size)
            assertTrue(store.entries().none { it.slot == slot("a") })
        }
    }

    @Test
    fun invalidSlotAndOversizeAndBadSource_areRejected() {
        val store = newStore()
        store.use {
            assertEquals(
                MediaCachePutResult.Rejected(MediaCachePutRejection.INVALID_SLOT),
                store.put("not-a-slot", MediaCacheKind.IMAGE, ByteArray(1)),
            )
            assertEquals(
                MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE),
                store.put(slot("zero"), MediaCacheKind.IMAGE, ByteArray(0)),
            )
            val sparse = File(tmp.root, "sparse.bin")
            RandomAccessFile(sparse, "rw").use { it.setLength(MediaCacheEntry.MAX_ENTRY_BYTES + 1L) }
            assertEquals(
                MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE),
                store.putFile(slot("huge"), MediaCacheKind.VIDEO, sparse),
            )
            assertEquals(
                MediaCachePutResult.Rejected(MediaCachePutRejection.IO_ERROR),
                store.putFile(slot("nosrc"), MediaCacheKind.FILE, File(tmp.root, "does-not-exist")),
            )
            assertEquals(0, store.entries().size)
        }
    }

    @Test
    fun putFileAndPutStream_storeContentAndRejectEmptyStream() {
        val store = newStore()
        store.use {
            val source = File(tmp.root, "source.bin").apply { writeBytes(ByteArray(7) { 7 } ) }
            val fromFile = store.putFile(slot("file"), MediaCacheKind.FILE, source)
            assertTrue(fromFile is MediaCachePutResult.Stored)
            fromFile as MediaCachePutResult.Stored
            assertEquals(7L, fromFile.entry.size)
            assertArrayEquals(ByteArray(7) { 7 }, store.fileFor(fromFile.entry).readBytes())
            assertNull(store.memoryGet(slot("file")))

            val fromStream = store.putStream(
                slot("voice"),
                MediaCacheKind.VOICE,
                ByteArrayInputStream(ByteArray(5) { 3 }),
            )
            assertTrue(fromStream is MediaCachePutResult.Stored)
            assertEquals(5L, (fromStream as MediaCachePutResult.Stored).entry.size)
            assertEquals(MediaCachePutResult.Rejected(MediaCachePutRejection.TOO_LARGE),
                store.putStream(slot("empty"), MediaCacheKind.VOICE, ByteArrayInputStream(ByteArray(0))),
            )
        }
    }

    @Test
    fun clearByKind_onlyRemovesThatKindAndSkipsRetained() {
        val store = newStore()
        store.use {
            store.setQuota(MediaCacheQuotas.UNLIMITED)
            store.putOk("img", MediaCacheKind.IMAGE, 4)
            store.putOk("vid", MediaCacheKind.VIDEO, 8)
            store.putOk("vidKept", MediaCacheKind.VIDEO, 10, retained = true)
            store.putOk("voice", MediaCacheKind.VOICE, 6)

            val r = store.clear(MediaCacheKind.VIDEO)
            assertEquals(1, r.removedCount)
            assertEquals(8L, r.removedBytes)
            assertEquals(1, r.retainedKeptCount)
            assertEquals(10L, r.retainedKeptBytes)
            assertEquals(setOf(slot("img"), slot("vidKept"), slot("voice")), store.entries().map { it.slot }.toSet())

            val all = store.clear()
            assertEquals(2, all.removedCount)
            assertEquals(10L, all.removedBytes)
            assertEquals(1, all.retainedKeptCount)
            assertEquals(1, store.entries().size)
            assertTrue(store.entries().single().retained)
            assertEquals(10L, store.usage().totalBytes)
        }
    }

    @Test
    fun missingFile_droppedOnRefresh() {
        val store = newStore()
        val stored = store.putOk("gone", MediaCacheKind.IMAGE, 10)
        assertTrue(store.fileFor(stored.entry).delete())
        store.refresh()
        assertEquals(0, store.entries().size)
        assertEquals(0L, store.usage().totalBytes)
        store.close()

        val reopened = newStore()
        assertEquals(0, reopened.entries().size)
        reopened.close()
    }

    @Test
    fun refresh_reportDropsMissingEntriesAndRecordsCounts() {
        val store = newStore()
        store.putOk("a", size = 3)
        val b = store.putOk("b", size = 4)
        assertTrue(store.fileFor(b.entry).delete())
        val report = store.refresh()
        assertEquals(1, report.droppedMissing)
        assertEquals(1, report.entries)
        assertEquals(0, report.recoveredFromDisk)
        assertEquals(0, report.removedOrphans)
        assertFalse(report.rebuiltIndex)
    }

    @Test
    fun corruptIndexFile_isRebuiltFromDiskScan() {
        val store = newStore()
        store.putOk("a", MediaCacheKind.IMAGE, 3)
        store.putOk("b", MediaCacheKind.VIDEO, 4)
        val indexFile = File(store.indexDir, FileMediaCacheIndex.FILE_NAME)
        store.close()
        assertTrue(indexFile.isFile)
        indexFile.writeText("{{ corrupted")

        val reopened = newStore()
        val report = reopened.refresh()
        assertTrue(report.rebuiltIndex)
        assertEquals(2, report.recoveredFromDisk)
        assertEquals(2, report.entries)
        assertEquals(setOf(slot("a"), slot("b")), reopened.entries().map { it.slot }.toSet())
        assertEquals(7L, reopened.usage().totalBytes)
        assertFalse(FileMediaCacheIndex.isCorrupt(indexFile))
        reopened.close()
    }

    @Test
    fun deletedIndexFile_isRebuiltFromDiskScan() {
        val store = newStore()
        store.putOk("a", MediaCacheKind.VIDEO, 6)
        val indexFile = File(store.indexDir, FileMediaCacheIndex.FILE_NAME)
        store.close()
        assertTrue(indexFile.delete())

        val reopened = newStore()
        val report = reopened.refresh()
        assertFalse(report.rebuiltIndex)
        assertEquals(1, report.recoveredFromDisk)
        assertEquals(1, report.entries)
        val entry = reopened.entries().single()
        assertEquals(MediaCacheKind.VIDEO, entry.kind)
        assertEquals(6L, entry.size)
        assertFalse(entry.retained)
        assertEquals(6L, reopened.fileFor(entry).length())
        reopened.close()
    }

    @Test
    fun refresh_recoversValidOrphansAndDeletesInvalidOnes() {
        val store = newStore()
        store.usage() // 初始化空索引
        val recoveredSlot = slot("orphan-ok")
        val recoveredFile = File(store.rootDir, "image/$recoveredSlot")
        recoveredFile.parentFile?.mkdirs()
        recoveredFile.writeBytes(ByteArray(5) { 1 })
        val badName = File(store.rootDir, "image/not-a-slot.txt").apply { writeText("x") }
        val tmpFile = File(store.rootDir, "video/.tmp-leftover").apply { parentFile?.mkdirs(); writeText("x") }
        val junkDir = File(store.rootDir, "unknown-dir").apply { mkdirs(); File(this, "x").writeText("x") }

        val report = store.refresh()
        assertEquals(1, report.recoveredFromDisk)
        assertTrue(report.removedOrphans >= 3)
        assertTrue(recoveredFile.isFile)
        assertFalse(badName.exists())
        assertFalse(tmpFile.exists())
        assertFalse(junkDir.exists())
        val entry = store.entries().single()
        assertEquals(recoveredSlot, entry.slot)
        assertEquals(MediaCacheKind.IMAGE, entry.kind)
        assertEquals(5L, entry.size)
        assertEquals(5L, store.usage().totalBytes)
    }

    @Test
    fun quota_isPersistedPerAccountAndValidated() {
        val a = newStore(account = "alice")
        val b = newStore(account = "bob")
        a.setQuota(12345L)
        assertEquals(12345L, a.quotaBytes())
        assertEquals(MediaCacheQuotas.DEFAULT_BYTES, b.quotaBytes())
        assertThrows(IllegalArgumentException::class.java) { a.setQuota(-1L) }
        a.close()
        b.close()

        val reopened = newStore(account = "alice")
        assertEquals(12345L, reopened.quotaBytes())
        assertNotNull(reopened.entries())
        reopened.close()

        val unlimited = newStore(account = "unlimited")
        unlimited.setQuota(MediaCacheQuotas.UNLIMITED)
        unlimited.close()
        val reopenedUnlimited = newStore(account = "unlimited")
        assertEquals(0L, reopenedUnlimited.quotaBytes())
        assertTrue(reopenedUnlimited.usage().isUnlimited)
        reopenedUnlimited.close()
    }

    @Test
    fun accountsAreIsolatedByDirectory() {
        val a = newStore(account = "alice")
        val b = newStore(account = "bob")
        a.putOk("a", size = 9)
        assertEquals(9L, a.usage().totalBytes)
        assertEquals(0L, b.usage().totalBytes)
        assertTrue(a.rootDir != b.rootDir)
        a.close()
        b.close()
    }

    @Test
    fun setQuotaLower_doesNotEvictUntilNextPut() {
        val store = newStore()
        store.use {
            store.setQuota(MediaCacheQuotas.UNLIMITED)
            now = 100L; store.putOk("a", size = 10)
            now = 200L; store.putOk("b", size = 10)
            store.setQuota(15L)
            assertEquals(2, store.entries().size)
            now = 300L
            val c = store.putOk("c", size = 5)
            assertEquals(listOf(slot("a")), c.evictedSlots)
            assertEquals(15L, store.usage().totalBytes)
            assertEquals(setOf(slot("b"), slot("c")), store.entries().map { it.slot }.toSet())
        }
    }

    @Test
    fun memoryLru_isTouchedByGetAndClearedByOnLowMemory() {
        val store = newStore(memoryLimitBytes = 10L)
        store.use {
            store.putOk("a", size = 4)
            store.putOk("b", size = 4)
            assertNotNull(store.memoryGet(slot("a")))
            store.putOk("c", size = 4)
            assertEquals(listOf(slot("a"), slot("c")), store.memorySlots())
            assertEquals(8L, store.memoryBytes())
            assertEquals(2, store.memoryCount())

            val freed = store.onLowMemory()
            assertEquals(8L, freed)
            assertEquals(0L, store.memoryBytes())
            assertEquals(0, store.memoryCount())
            assertEquals(3, store.entries().size) // 磁盘缓存不动
        }
    }

    @Test
    fun memoryLru_retainedPutIsNotCached() {
        val store = newStore()
        store.use {
            store.putOk("kept", size = 4, retained = true)
            assertNull(store.memoryGet(slot("kept")))
            assertEquals(0L, store.memoryBytes())
        }
    }

    @Test
    fun memoryLruUnit_evictsLeastRecentlyUsedAndTrimToWorks() {
        val lru = MediaCacheMemoryLru(10L)
        lru.put("a", ByteArray(4))
        lru.put("b", ByteArray(4))
        assertNotNull(lru.get("a"))
        lru.put("c", ByteArray(4))
        assertEquals(listOf("a", "c"), lru.slots())
        lru.trimTo(4L)
        assertEquals(listOf("c"), lru.slots())
        assertEquals(4L, lru.clear())
        assertEquals(0, lru.count())
        lru.put("tooBig", ByteArray(11))
        assertEquals(0, lru.count())
    }

    @Test
    fun touchUnknownSlotReturnsFalse_andExistingEntryKeepsCreatedAt() {
        val store = newStore()
        store.use {
            now = 500L
            store.putOk("a", size = 2)
            assertTrue(store.touch(slot("a"), 600L))
            val e = store.entries().single()
            assertEquals(600L, e.lastAccess)
            assertEquals(500L, e.createdAt)
            assertFalse(store.touch(slot("nope"), 600L))
        }
    }

    @Test
    fun removeDeletesFileAndIndex_entryCountDecreases() {
        val store = newStore()
        store.use {
            val s = store.putOk("a", size = 4)
            assertTrue(store.remove(slot("a")))
            assertFalse(store.fileFor(s.entry).exists())
            assertEquals(0, store.entries().size)
            assertFalse(store.remove(slot("a")))
        }
    }
}
