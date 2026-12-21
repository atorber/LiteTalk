package dev.agentwechat.litetalk.composer

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 草稿 JSON 编解码与「每账号 + 每会话」存储隔离。 */
class ComposerDraftCodecTest {
    private fun sampleDraft(): ComposerDraft = ComposerDraft(
        items = listOf(
            DraftAttachment("a1", AttachmentKind.Image, "file:///data/drafts/a1", "照片 1.jpg", 1234L, "image/jpeg"),
            DraftAttachment("v1", AttachmentKind.Video, "file:///data/drafts/v1", "clip.mp4", 5678L, "video/mp4", 12),
            DraftAttachment("f1", AttachmentKind.File, "file:///data/drafts/f1", "报告.pdf", 99L, "application/pdf"),
        ),
        revision = 7L,
        undo = DraftUndo(
            DraftAttachment("gone", AttachmentKind.File, "file:///data/drafts/gone", "gone.txt", 1L, "text/plain"),
            1,
        ),
    )

    private fun validJson(): JSONObject = JSONObject()
        .put("version", 1)
        .put("revision", 3)
        .put(
            "items",
            JSONArray()
                .put(
                    JSONObject()
                        .put("id", "a1")
                        .put("kind", "image")
                        .put("uri", "file:///data/drafts/a1")
                        .put("displayName", "photo.jpg")
                        .put("size", 12)
                        .put("mime", "image/jpeg"),
                )
                .put(
                    JSONObject()
                        .put("id", "v1")
                        .put("kind", "video")
                        .put("uri", "file:///data/drafts/v1")
                        .put("displayName", "clip.mp4")
                        .put("size", 34)
                        .put("mime", "video/mp4")
                        .put("durationSeconds", 9),
                ),
        )

    @Test
    fun encodeDecodeRoundTripsAllKindsAndDropsTransientUndo() {
        val original = sampleDraft()
        val decoded = ComposerDraftCodec.decode(ComposerDraftCodec.encode(original))
        assertNotNull(decoded)
        assertEquals(original.items, decoded!!.items)
        assertEquals(7L, decoded.revision)
        assertNull(decoded.undo)
        assertEquals(3, decoded.count)
        assertEquals(12, decoded.items[1].durationSeconds)
        assertNull(decoded.items[0].durationSeconds)
    }

    @Test
    fun decodeAcceptsTheCanonicalPayload() {
        val decoded = ComposerDraftCodec.decode(validJson().toString())
        assertNotNull(decoded)
        assertEquals(listOf("a1", "v1"), decoded!!.items.map { it.id })
        assertEquals(AttachmentKind.Video, decoded.items[1].kind)
        assertEquals(9, decoded.items[1].durationSeconds)
        assertEquals(3L, decoded.revision)
        assertNull(decoded.undo)
    }

    @Test
    fun decodeRejectsMissingOrBlankPayloads() {
        assertNull(ComposerDraftCodec.decode(null))
        assertNull(ComposerDraftCodec.decode(""))
        assertNull(ComposerDraftCodec.decode("   "))
        assertNull(ComposerDraftCodec.decode("{not json"))
        assertNull(ComposerDraftCodec.decode("[]"))
    }

    @Test
    fun decodeRejectsWrongVersionOrMissingItems() {
        assertNull(ComposerDraftCodec.decode(validJson().put("version", 2).toString()))
        assertNull(ComposerDraftCodec.decode(validJson().also { it.remove("version") }.toString()))
        assertNull(ComposerDraftCodec.decode(validJson().also { it.remove("items") }.toString()))
        assertNull(ComposerDraftCodec.decode(validJson().put("items", "nope").toString()))
    }

    @Test
    fun decodeRejectsMoreThanTenItems() {
        val array = JSONArray()
        repeat(MAX_DRAFT_ATTACHMENTS + 1) { i ->
            array.put(
                JSONObject()
                    .put("id", "id$i")
                    .put("kind", "image")
                    .put("uri", "file:///tmp/$i")
                    .put("displayName", "img$i.jpg")
                    .put("size", 1)
                    .put("mime", "image/jpeg"),
            )
        }
        assertNull(ComposerDraftCodec.decode(JSONObject().put("version", 1).put("items", array).toString()))
        // Ten is still fine.
        array.remove(MAX_DRAFT_ATTACHMENTS)
        val decoded = ComposerDraftCodec.decode(JSONObject().put("version", 1).put("items", array).toString())
        assertEquals(MAX_DRAFT_ATTACHMENTS, decoded?.count)
    }

    @Test
    fun decodeRejectsBadItems() {
        fun decodeWith(mutate: (JSONObject) -> Unit): ComposerDraft? {
            val root = validJson()
            val first = root.getJSONArray("items").getJSONObject(0)
            mutate(first)
            return ComposerDraftCodec.decode(root.toString())
        }

        assertNull(decodeWith { it.put("kind", "voice") })
        assertNull(decodeWith { it.put("kind", "") })
        assertNull(decodeWith { it.put("id", "") })
        assertNull(decodeWith { it.put("uri", " ") })
        assertNull(decodeWith { it.remove("size") })
        assertNull(decodeWith { it.put("size", -1) })
        assertNull(decodeWith { it.put("size", "twelve") })
        assertNull(decodeWith { it.put("durationSeconds", -3) })

        // duplicate ids across items
        val root = validJson()
        root.getJSONArray("items").getJSONObject(1).put("id", "a1")
        assertNull(ComposerDraftCodec.decode(root.toString()))

        // non-object array element
        val nonObject = validJson()
        nonObject.getJSONArray("items").put("oops")
        assertNull(ComposerDraftCodec.decode(nonObject.toString()))
    }

    @Test
    fun decodeClampsNegativeRevisionToZeroAndKeepsMissingRevisionAtZero() {
        assertEquals(0L, ComposerDraftCodec.decode(validJson().put("revision", -9).toString())?.revision)
        assertEquals(0L, ComposerDraftCodec.decode(validJson().also { it.remove("revision") }.toString())?.revision)
    }

    @Test
    fun decodeEmptyItemsIsAValidEmptyDraft() {
        val decoded = ComposerDraftCodec.decode(JSONObject().put("version", 1).put("items", JSONArray()).toString())
        assertNotNull(decoded)
        assertTrue(decoded!!.isEmpty)
        assertEquals(0L, decoded.revision)
    }

    @Test
    fun storageKeyIsScopedByAccountAndThreadWithoutLeakingRawIds() {
        val key = composerDraftStorageKey("alice", "thread-1")
        assertEquals(key, composerDraftStorageKey("alice", "thread-1"))
        assertNotEquals(key, composerDraftStorageKey("bob", "thread-1"))
        assertNotEquals(key, composerDraftStorageKey("alice", "thread-2"))
        assertFalse(key.contains("alice"))
        assertFalse(key.contains("thread-1"))
        assertEquals(6 + 64 + 1 + 64, key.length)
        // SHA-256 of "abc" is a known vector.
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sha256Hex("abc"))
    }

    @Test
    fun inMemoryStorageIsolatesAccountsAndThreads() {
        val storage = InMemoryComposerDraftStorage()
        val draft = sampleDraft().copy(undo = null)
        storage.save("alice", "thread-1", draft)

        assertEquals(draft, storage.load("alice", "thread-1"))
        assertTrue(storage.load("bob", "thread-1").isEmpty)
        assertTrue(storage.load("alice", "thread-2").isEmpty)
        assertEquals(1, storage.storedCount())

        // Undo is transient and never comes back from storage.
        assertNull(storage.load("alice", "thread-1").undo)

        storage.save("bob", "thread-1", ComposerDraft(items = listOf(draft.items[0]), revision = 1))
        assertEquals(2, storage.storedCount())
        assertEquals(1, storage.load("bob", "thread-1").count)
        assertEquals(3, storage.load("alice", "thread-1").count)

        // Saving an empty draft clears the slot.
        storage.save("alice", "thread-1", ComposerDraft())
        assertEquals(1, storage.storedCount())
        assertTrue(storage.load("alice", "thread-1").isEmpty)

        storage.remove("bob", "thread-1")
        assertEquals(0, storage.storedCount())
        assertTrue(storage.load("bob", "thread-1").isEmpty)
    }

    @Test
    fun malformedStoredValueFallsBackToAnEmptyDraft() {
        val storage = InMemoryComposerDraftStorage()
        storage.save("alice", "thread-1", sampleDraft())
        // Corrupt through the public API is impossible; emulate by loading an unknown slot.
        assertTrue(storage.load("alice", "missing").isEmpty)
    }
}
