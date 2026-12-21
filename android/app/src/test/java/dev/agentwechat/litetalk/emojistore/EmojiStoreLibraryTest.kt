package dev.agentwechat.litetalk.emojistore

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class EmojiStoreLibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun library(account: String = "alice"): EmojiStoreLibrary =
        EmojiStoreLibrary(temp.root, account)

    private fun md5(ch: Char): String = ch.toString().repeat(32)

    @Test
    fun savePackWritesStickerFilesAndManifest() {
        val library = library()
        val item = EmojiStoreItem(md5 = md5('a'), meaning = "笑")
        val bytes = byteArrayOf(1, 2, 3, 4)
        library.savePack(
            EmojiStorePack(productId = "p1", packName = "开心", packDesc = "desc", iconUrl = "https://i"),
            listOf(item to bytes),
        )
        val packs = library.packs()
        assertEquals(1, packs.size)
        val saved = packs[0]
        assertEquals("p1", saved.productId)
        assertEquals("开心", saved.packName)
        assertEquals("desc", saved.packDesc)
        assertEquals("https://i", saved.iconUrl)
        assertEquals(1, saved.items.size)
        assertEquals(md5('a') + "-0.sticker", saved.items[0].fileName)
        assertEquals("笑", saved.items[0].meaning)
        assertTrue(library.isInstalled("p1"))
        val file = library.itemFile(saved, saved.items[0])
        assertTrue(file.isFile)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals(library.packDirectory("p1"), file.parentFile)
        assertTrue(File(library.root, "packs.json").isFile)
    }

    @Test
    fun savePackDefaultsEmptyNameAndFallsBackToDigestForBadMd5() {
        val library = library()
        val item = EmojiStoreItem(md5 = "not-a-digest")
        val bytes = "hello".toByteArray()
        library.savePack(EmojiStorePack(productId = "p1", packName = ""), listOf(item to bytes))
        val saved = library.packs().single()
        assertTrue(saved.packName.isNotEmpty())
        assertEquals(sha256Hex(bytes) + "-0.sticker", saved.items.single().fileName)
    }

    @Test
    fun newPackGoesFirstAndSamePackIsReplacedNotDuplicated() {
        val library = library()
        library.savePack(EmojiStorePack("p1", "one"), listOf(EmojiStoreItem(md5 = md5('a')) to byteArrayOf(1)))
        library.savePack(EmojiStorePack("p2", "two"), listOf(EmojiStoreItem(md5 = md5('b')) to byteArrayOf(2)))
        assertEquals(listOf("p2", "p1"), library.packs().map { it.productId })
        library.savePack(EmojiStorePack("p1", "one again"), listOf(EmojiStoreItem(md5 = md5('c')) to byteArrayOf(3)))
        val packs = library.packs()
        assertEquals(listOf("p1", "p2"), packs.map { it.productId })
        assertEquals("one again", packs[0].packName)
        assertEquals(listOf(md5('c') + "-0.sticker"), packs[0].items.map { it.fileName })
        val files = library.packDirectory("p1").listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(setOf(md5('c') + "-0.sticker"), files)
    }

    @Test
    fun savePackSkipsEmptyByteEntries() {
        val library = library()
        library.savePack(
            EmojiStorePack("p1"),
            listOf(EmojiStoreItem(md5 = md5('a')) to ByteArray(0), EmojiStoreItem(md5 = md5('b')) to byteArrayOf(7)),
        )
        val saved = library.packs().single()
        assertEquals(1, saved.items.size)
        assertEquals(md5('b') + "-1.sticker", saved.items[0].fileName)
    }

    @Test
    fun accountsAreIsolated() {
        val alice = library("alice")
        val bob = library("bob")
        assertNotEquals(alice.root, bob.root)
        alice.savePack(EmojiStorePack("p1"), listOf(EmojiStoreItem(md5 = md5('a')) to byteArrayOf(1)))
        assertTrue(alice.isInstalled("p1"))
        assertFalse(bob.isInstalled("p1"))
        assertTrue(bob.packs().isEmpty())
    }

    @Test
    fun removePackDeletesDirectoryAndManifestEntry() {
        val library = library()
        library.savePack(EmojiStorePack("p1"), listOf(EmojiStoreItem(md5 = md5('a')) to byteArrayOf(1)))
        library.savePack(EmojiStorePack("p2"), listOf(EmojiStoreItem(md5 = md5('b')) to byteArrayOf(2)))
        val dir = library.packDirectory("p1")
        assertTrue(dir.isDirectory)
        assertTrue(library.removePack("p1"))
        assertFalse(dir.exists())
        assertFalse(library.isInstalled("p1"))
        assertEquals(listOf("p2"), library.packs().map { it.productId })
        assertTrue(library.removePack("missing"))
    }

    @Test
    fun corruptOrMissingManifestIsEmptyLibrary() {
        val library = library()
        assertTrue(library.packs().isEmpty())
        library.root.mkdirs()
        File(library.root, "packs.json").writeText("not json")
        assertTrue(library.packs().isEmpty())
        File(library.root, "packs.json").writeText("{}")
        assertTrue(library.packs().isEmpty())
    }

    @Test
    fun blankAccountCannotSaveOrRead() {
        val library = library("   ")
        assertTrue(library.packs().isEmpty())
        try {
            library.savePack(EmojiStorePack("p1"), listOf(EmojiStoreItem(md5 = md5('a')) to byteArrayOf(1)))
            org.junit.Assert.fail("expected IOException")
        } catch (_: IOException) {
            // expected
        }
        assertFalse(library.removePack("p1"))
    }

    @Test
    fun sha256HexMatchesKnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
        assertNull(library().packs().firstOrNull())
    }
}