package dev.agentwechat.litetalk.favorites.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-side account-scoped persistence seam: same shape as the SharedPreferences implementation. */
private class MemoryStorePersistence : LocalFavoritesPersistence {
    val rows = HashMap<String, String>()
    var writes = 0

    override fun read(account: String): String? = rows[account]

    override fun write(account: String, value: String) {
        writes += 1
        rows[account] = value
    }
}

class LocalFavoritesStoreTest {
    @Test
    fun addEditDeleteAndRecoverAcrossRestart() {
        val persistence = MemoryStorePersistence()
        var now = 1_000L
        var nextId = 0
        val store = LocalFavoritesStore(
            account = "acct-a",
            persistence = persistence,
            clock = { now },
            newId = { "id-${++nextId}" },
        )

        val text = store.addText("  标题  ", "  正文  ")
        assertEquals(LocalFavoriteKind.TEXT, text.kind)
        assertEquals("标题", text.title)
        assertEquals("正文", text.text)
        assertEquals(1_000L, text.createdAt)
        assertEquals(1_000L, text.updatedAt)
        assertTrue(text.revision.isNotBlank())
        val link = store.addLink("官网", " https://example.com/a ")
        assertEquals("https://example.com/a", link.address)
        assertEquals(LocalFavoriteKind.LINK, link.kind)
        val note = store.addNote("第一行\n第二行")
        assertEquals("第一行\n第二行", note.text)
        assertEquals(1, store.notes.size)

        now = 2_000L
        val editedText = store.updateText(text.id, "新标题", "新正文")
        assertEquals("新标题", editedText.title)
        assertEquals("新正文", editedText.text)
        assertEquals(1_000L, editedText.createdAt)
        assertEquals(2_000L, editedText.updatedAt)
        assertTrue(editedText.revision != text.revision)
        val editedLink = store.updateLink(link.id, "新官网", "https://example.com/b")
        assertEquals("新官网", editedLink.title)
        assertEquals("https://example.com/b", editedLink.address)
        val editedNote = store.updateNote(note.id, "改过的笔记")
        assertEquals("改过的笔记", editedNote.text)
        assertTrue(editedNote.revision != note.revision)

        val restarted = LocalFavoritesStore("acct-a", persistence, clock = { now }, newId = { "unused" })
        assertNull(restarted.loadProblem)
        assertEquals(store.favorites, restarted.favorites)
        assertEquals(store.notes, restarted.notes)
        assertEquals(editedText, restarted.favorite(text.id))
        assertEquals(editedNote, restarted.note(note.id))

        assertTrue(restarted.deleteFavorite(text.id))
        assertFalse(restarted.deleteFavorite(text.id))
        assertTrue(restarted.deleteNote(note.id))
        assertFalse(restarted.deleteNote(note.id))
        assertNull(restarted.favorite(text.id))
        assertTrue(restarted.notes.isEmpty())

        val reopened = LocalFavoritesStore("acct-a", persistence, clock = { now }, newId = { "unused" })
        assertEquals(listOf(link.id), reopened.favorites.map { it.id })
        assertEquals("新官网", reopened.favorites.single().title)
        assertTrue(reopened.notes.isEmpty())
    }

    @Test
    fun accountIsolationSurvivesRestart() {
        val persistence = MemoryStorePersistence()
        val accountA = LocalFavoritesStore("account-a", persistence)
        val favoriteA = accountA.addText("A 的收藏", "only a")
        val noteA = accountA.addNote("A 的草稿")
        assertEquals(2, persistence.writes)

        val accountB = LocalFavoritesStore("account-b", persistence)
        assertTrue(accountB.favorites.isEmpty())
        assertTrue(accountB.notes.isEmpty())
        val favoriteB = accountB.addText("B 的收藏", "only b")
        val noteB = accountB.addNote("B 的草稿")
        assertTrue(accountA.favorites.none { it.id == favoriteB.id || it.title == "B 的收藏" })
        assertTrue(accountA.notes.none { it.id == noteB.id || it.text == "B 的草稿" })

        val reopenedA = LocalFavoritesStore("account-a", persistence)
        val reopenedB = LocalFavoritesStore("account-b", persistence)
        assertEquals(listOf(favoriteA.id), reopenedA.favorites.map { it.id })
        assertEquals(listOf(noteA.id), reopenedA.notes.map { it.id })
        assertEquals(listOf(favoriteB.id), reopenedB.favorites.map { it.id })
        assertEquals(listOf(noteB.id), reopenedB.notes.map { it.id })
        assertTrue(persistence.rows.keys.containsAll(setOf("account-a", "account-b")))
    }

    @Test
    fun invalidMutationsAreRejectedBeforeAnyWrite() {
        val persistence = MemoryStorePersistence()
        val store = LocalFavoritesStore("acct-a", persistence)
        assertThrows(IllegalArgumentException::class.java) { store.addText("  ", "x") }
        assertThrows(IllegalArgumentException::class.java) { store.addText("t", "   ") }
        assertThrows(IllegalArgumentException::class.java) { store.addNote("  ") }
        assertThrows(IllegalArgumentException::class.java) { store.addLink("t", "example.com/no-scheme") }
        assertThrows(IllegalArgumentException::class.java) { store.addText("t", "a\u0000b") }
        assertEquals(0, persistence.writes)
        assertTrue(store.favorites.isEmpty())
        assertTrue(store.notes.isEmpty())

        val link = store.addLink("链接", "https://example.com")
        val writesBefore = persistence.writes
        assertThrows(IllegalArgumentException::class.java) { store.updateText(link.id, "t", "body") }
        assertThrows(IllegalArgumentException::class.java) { store.updateLink(link.id, "t", "no scheme here") }
        assertFalse(store.deleteFavorite("missing"))
        assertEquals(writesBefore, persistence.writes)

        val doc = ChatRecordDocument(
            threadId = "thread-1",
            threadTitle = "会话",
            entries = listOf(
                ChatRecordEntry(
                    path = "0", depth = 0, messageId = "m1", kind = "link",
                    text = "官网", linkUrl = "https://example.com",
                ),
            ),
        )
        val linkWrites = persistence.writes
        assertThrows(IllegalArgumentException::class.java) {
            store.addChatRecord("聊天记录", doc, externalLinksConfirmed = false)
        }
        assertEquals(linkWrites, persistence.writes)
        val chat = store.addChatRecord("聊天记录", doc, externalLinksConfirmed = true)
        assertEquals(LocalFavoriteKind.CHAT_RECORD, chat.kind)
        assertEquals(doc, chat.record)

        val recovered = LocalFavoritesStore("acct-a", persistence)
        assertEquals(doc, recovered.favorite(chat.id)?.record)
        assertEquals(listOf("0"), recovered.favorite(chat.id)?.record?.entries?.map { it.path })
    }

    @Test
    fun corruptOrForeignSnapshotBlocksWrites() {
        val persistence = MemoryStorePersistence()
        persistence.rows["acct-a"] = "not json"
        val store = LocalFavoritesStore("acct-a", persistence)
        assertNotNull(store.loadProblem)
        assertTrue(store.favorites.isEmpty())
        assertThrows(IllegalStateException::class.java) { store.addText("t", "x") }
        assertEquals(0, persistence.writes)

        persistence.rows["acct-a"] = LocalFavoritesCodec.encode("acct-b", emptyList(), emptyList())
        store.reload()
        assertNotNull(store.loadProblem)
        assertTrue(store.favorites.isEmpty())
        assertThrows(IllegalStateException::class.java) { store.addNote("x") }
        assertEquals(0, persistence.writes)

        persistence.rows["acct-a"] = LocalFavoritesCodec.encode("acct-a", emptyList(), emptyList())
        store.reload()
        assertNull(store.loadProblem)
        val saved = store.addText("t", "x")
        assertEquals(saved.id, store.favorites.single().id)
        assertEquals(1, persistence.writes)
    }
}
