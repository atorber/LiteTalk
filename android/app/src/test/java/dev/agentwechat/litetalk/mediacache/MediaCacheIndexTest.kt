package dev.agentwechat.litetalk.mediacache

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MediaCacheIndexTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun slot(seed: String): String = mediaCacheSha256Hex("left:" + seed) + "-" + mediaCacheSha256Hex("right:" + seed)

    private fun entry(
        seed: String = "a",
        kind: MediaCacheKind = MediaCacheKind.IMAGE,
        size: Long = 10L,
        lastAccess: Long = 2000L,
        createdAt: Long = 1000L,
        retained: Boolean = false,
    ): MediaCacheEntry {
        val s = slot(seed)
        return MediaCacheEntry(
            slot = s,
            relativePath = MediaCacheEntry.relativePathFor(kind, s),
            kind = kind,
            size = size,
            lastAccess = lastAccess,
            createdAt = createdAt,
            retained = retained,
        )
    }

    @Test
    fun validSlot_acceptsTwoLowercaseHexHashesWithDash() {
        val ok = "a".repeat(64) + "-" + "f".repeat(64)
        assertTrue(MediaCacheEntry.validSlot(ok))
        assertTrue(MediaCacheEntry.validSlot(slot("x")))
    }

    @Test
    fun validSlot_rejectsWrongLengthCaseSeparatorAndCharacters() {
        val good = "a".repeat(64) + "-" + "b".repeat(64)
        assertFalse(MediaCacheEntry.validSlot(good.dropLast(1)))
        assertFalse(MediaCacheEntry.validSlot(good + "a"))
        assertFalse(MediaCacheEntry.validSlot(good.replace('-', '_')))
        assertFalse(MediaCacheEntry.validSlot(good.replaceFirst('a', 'A')))
        assertFalse(MediaCacheEntry.validSlot(good.dropLast(1) + "g"))
        assertFalse(MediaCacheEntry.validSlot(good.dropLast(1) + " " ))
        assertFalse(MediaCacheEntry.validSlot(""))
        assertFalse(MediaCacheEntry.validSlot("../" + good))
    }

    @Test
    fun entryValidation_rejectsBadSlotPathSizeAndTimes() {
        val good = entry()
        assertTrue(good.isValid)
        assertNull(good.validationError())

        assertNotNull(good.copy(slot = "nope").validationError())
        assertNotNull(good.copy(relativePath = "/etc/passwd").validationError())
        assertNotNull(good.copy(relativePath = "image/../secret").validationError())
        assertNotNull(good.copy(relativePath = "noseparator").validationError())
        assertNotNull(good.copy(size = 0L).validationError())
        assertNotNull(good.copy(size = -1L).validationError())
        assertNotNull(good.copy(size = MediaCacheEntry.MAX_ENTRY_BYTES + 1L).validationError())
        assertNotNull(good.copy(createdAt = -1L).validationError())
        assertNotNull(good.copy(lastAccess = 999L, createdAt = 1000L).validationError())
    }

    @Test
    fun entryValidation_acceptsBoundarySizeAndEqualTimes() {
        assertTrue(entry(size = 1L).isValid)
        assertTrue(entry(size = MediaCacheEntry.MAX_ENTRY_BYTES).isValid)
        assertTrue(entry(lastAccess = 1000L, createdAt = 1000L).isValid)
    }

    @Test
    fun validRelativePath_rejectsEscapesControlsAndTrailingSlash() {
        assertTrue(MediaCacheEntry.validRelativePath("image/abc"))
        assertFalse(MediaCacheEntry.validRelativePath(""))
        assertFalse(MediaCacheEntry.validRelativePath("image/"))
        assertFalse(MediaCacheEntry.validRelativePath("image"))
        assertFalse(MediaCacheEntry.validRelativePath("image\\abc"))
        assertFalse(MediaCacheEntry.validRelativePath("image/./abc"))
        assertFalse(MediaCacheEntry.validRelativePath("image//abc"))
        assertFalse(MediaCacheEntry.validRelativePath("image/a\u0000b"))
        assertFalse(MediaCacheEntry.validRelativePath("image/a\nb"))
        assertFalse(MediaCacheEntry.validRelativePath("a/" + "b".repeat(600)))
    }

    @Test
    fun fileIndex_put_ordersByLruThenSlot_andRemoves() {
        val file = File(tmp.root, "index.json")
        val index = FileMediaCacheIndex(file)
        val late = entry("late", lastAccess = 5000L, createdAt = 1000L)
        val early = entry("early", lastAccess = 2000L, createdAt = 1000L)
        val tieA = entry("tie-a", lastAccess = 3000L, createdAt = 1000L)
        val tieB = entry("tie-b", lastAccess = 3000L, createdAt = 1000L)
        index.put(late)
        index.put(early)
        index.put(tieB)
        index.put(tieA)
        val all = index.entries()
        assertEquals(4, all.size)
        assertEquals(early.slot, all[0].slot)
        assertEquals(listOf(tieA.slot, tieB.slot).sorted(), listOf(all[1].slot, all[2].slot).sorted())
        assertEquals(late.slot, all[3].slot)
        assertEquals(early, all.first { it.slot == early.slot })
        index.remove(listOf(early.slot, late.slot))
        assertEquals(2, index.entries().size)
        assertTrue(index.entries().none { it.slot == early.slot || it.slot == late.slot })
        index.close()
    }

    @Test
    fun fileIndex_put_replacesSameSlotAndSurvivesReopen() {
        val file = File(tmp.root, "index.json")
        val index = FileMediaCacheIndex(file)
        val first = entry("same")
        index.put(first)
        val replaced = first.copy(size = 42L, kind = MediaCacheKind.VIDEO, retained = true, lastAccess = 3000L)
            .let { it.copy(relativePath = MediaCacheEntry.relativePathFor(it.kind, it.slot)) }
        index.put(replaced)
        assertEquals(1, index.entries().size)
        assertEquals(replaced, index.entries().single())
        index.close()
        val reopened = FileMediaCacheIndex(file)
        assertEquals(replaced, reopened.entries().single())
        assertFalse(FileMediaCacheIndex.isCorrupt(file))
    }

    @Test
    fun fileIndex_replace_wipesPreviousEntries() {
        val file = File(tmp.root, "index.json")
        val index = FileMediaCacheIndex(file)
        index.put(entry("old"))
        val fresh = listOf(entry("new1"), entry("new2"))
        index.replace(fresh)
        assertEquals(fresh.map { it.slot }.sorted(), index.entries().map { it.slot }.sorted())
        index.replace(emptyList())
        assertEquals(0, index.entries().size)
    }

    @Test
    fun fileIndex_missingFile_isEmptyAndNotCorrupt() {
        val file = File(tmp.root, "missing.json")
        assertFalse(file.exists())
        assertFalse(FileMediaCacheIndex.isCorrupt(file))
        assertEquals(0, FileMediaCacheIndex(file).entries().size)
    }

    @Test
    fun fileIndex_garbageJson_isCorruptAndThrows() {
        val file = File(tmp.root, "index.json")
        file.writeText("not json at all")
        assertTrue(FileMediaCacheIndex.isCorrupt(file))
        assertThrows(MediaCacheIndexCorruptException::class.java) { FileMediaCacheIndex(file).entries() }
    }

    @Test
    fun fileIndex_blank_isCorrupt() {
        val file = File(tmp.root, "index.json")
        file.writeText("   ")
        assertTrue(FileMediaCacheIndex.isCorrupt(file))
        assertThrows(MediaCacheIndexCorruptException::class.java) { FileMediaCacheIndex(file).entries() }
    }

    @Test
    fun fileIndex_wrongVersionOrMissingEntries_isCorrupt() {
        val file = File(tmp.root, "index.json")
        file.writeText(JSONObject().put("version", 99).put("entries", org.json.JSONArray()).toString())
        assertTrue(FileMediaCacheIndex.isCorrupt(file))
        file.writeText(JSONObject().put("version", 1).toString())
        assertTrue(FileMediaCacheIndex.isCorrupt(file))
    }

    @Test
    fun fileIndex_invalidRowOrDuplicateSlot_isCorrupt() {
        val file = File(tmp.root, "index.json")
        val bad = entry("bad")
        val rows = org.json.JSONArray().put(bad.toJson().put("size", 0))
        file.writeText(JSONObject().put("version", 1).put("entries", rows).toString())
        assertTrue(FileMediaCacheIndex.isCorrupt(file))

        val duplicate = org.json.JSONArray().put(bad.toJson()).put(bad.toJson())
        file.writeText(JSONObject().put("version", 1).put("entries", duplicate).toString())
        assertTrue(FileMediaCacheIndex.isCorrupt(file))
    }

    @Test
    fun fileIndex_rejectsInvalidEntryOnPut() {
        val index = FileMediaCacheIndex(File(tmp.root, "index.json"))
        val e = entry("bad")
        assertThrows(IllegalArgumentException::class.java) { index.put(e.copy(slot = "bad")) }
        assertEquals(0, index.entries().size)
    }

    @Test
    fun entryToJsonFromJson_roundTripsAndRejectsMissingFields() {
        val e = entry("round", kind = MediaCacheKind.VOICE, size = 77L, retained = true)
        assertEquals(e, MediaCacheEntry.fromJson(e.toJson()))
        assertNull(MediaCacheEntry.fromJson(JSONObject(e.toJson().toString()).apply { remove("retained") }))
        assertNull(MediaCacheEntry.fromJson(JSONObject(e.toJson().toString()).put("kind", "bogus")))
        assertNull(MediaCacheEntry.fromJson(JSONObject(e.toJson().toString()).put("retained", "yes")))
    }
}
