package dev.agentwechat.litetalk.favorites.local

import dev.agentwechat.litetalk.chat.ChatRow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun chatRow(
    id: String,
    body: String,
    payload: JSONObject = JSONObject(),
    outgoing: Boolean = false,
    timestamp: Long = 0L,
): ChatRow = ChatRow(id = id, body = body, outgoing = outgoing, timestamp = timestamp, payload = payload.toString())

private fun forwardItem(
    title: String,
    dataType: Int = 1,
    path: String = "spoofed/path",
    linkUrl: String? = null,
    nested: List<JSONObject> = emptyList(),
    hasMedia: Boolean = false,
): JSONObject = JSONObject().apply {
    put("path", path)
    put("dataType", dataType)
    put("title", title)
    put("desc", "")
    put("senderName", "发送者")
    put("timestampText", "10:00")
    put("hasMedia", hasMedia)
    if (linkUrl != null) put("linkUrl", linkUrl)
    if (nested.isNotEmpty()) put("nestedItems", JSONArray(nested))
}

private fun forwardPayload(title: String, items: List<JSONObject>): JSONObject =
    JSONObject().put(
        "attachedForward",
        JSONObject().apply {
            put("title", title)
            put("summary", "")
            put("transcript", "")
            put("truncated", false)
            put("needsExpansion", false)
            put("hasMedia", false)
            put("items", JSONArray(items))
        },
    )

class ChatRecordFavoritesTest {
    @Test
    fun keepsChatOrderNotSelectionOrderAndSkipsRecalledRows() {
        val messages = listOf(
            chatRow("a", "first", timestamp = 10),
            chatRow("b", "second", outgoing = true, timestamp = 20),
            chatRow("c", "third", timestamp = 30),
            chatRow("recalled", "gone", JSONObject().put("recalled", true), timestamp = 40),
        )
        val selection = linkedSetOf("c", "recalled", "a", "missing")
        val document = ChatRecordFavorites.build("thread-1", " 聊天标题 ", messages, selection)
        assertNotNull(document)
        document!!
        assertEquals(listOf("a", "c"), document.entries.map { it.messageId })
        assertEquals(listOf("0", "1"), document.entries.map { it.path })
        assertEquals(listOf("first", "third"), document.entries.map { it.text })
        assertEquals(listOf(0, 0), document.entries.map { it.depth })
        assertEquals("thread-1", document.threadId)
        assertEquals("聊天标题", document.threadTitle)
        assertEquals(2, document.messageCount)
        assertEquals("first\nthird", ChatRecordFavorites.previewText(document))
        assertTrue(document.entries.none { it.messageId == "recalled" })
    }

    @Test
    fun duplicateIdsAreStoredOnceAndEmptySelectionHasNoDocument() {
        val messages = listOf(
            chatRow("dup", "first"),
            chatRow("dup", "second"),
            chatRow("other", "other"),
        )
        val document = ChatRecordFavorites.build("t", "T", messages, setOf("dup"))!!
        assertEquals(1, document.entries.size)
        assertEquals("first", document.entries.single().text)
        assertNull(ChatRecordFavorites.build("t", "T", messages, emptySet()))
        val recalledOnly = listOf(chatRow("r", "gone", JSONObject().put("recalled", true)))
        assertNull(ChatRecordFavorites.build("t", "T", recalledOnly, setOf("r")))
    }

    @Test
    fun nestedPathsAreDerivedFromOurIndexesAndNeverCollide() {
        val first = chatRow(
            "m1", "",
            forwardPayload(
                "转发一",
                listOf(
                    forwardItem(
                        "甲", path = "0",
                        nested = listOf(forwardItem("甲-子", path = "0/0")),
                    ),
                ),
            ),
        )
        val second = chatRow(
            "m2", "",
            forwardPayload(
                "转发二",
                listOf(
                    forwardItem(
                        "乙", path = "0",
                        nested = listOf(forwardItem("乙-子", path = "0/0")),
                    ),
                ),
            ),
        )
        val document = ChatRecordFavorites.build("t", "T", listOf(first, second), setOf("m2", "m1"))!!
        assertEquals(listOf("0", "0/0", "0/0/0", "1", "1/0", "1/0/0"), document.entries.map { it.path })
        assertEquals(listOf(0, 1, 2, 0, 1, 2), document.entries.map { it.depth })
        assertEquals(listOf("m1", "m1", "m1", "m2", "m2", "m2"), document.entries.map { it.messageId })
        assertEquals(listOf("转发一", "甲", "甲-子", "转发二", "乙", "乙-子"), document.entries.map { it.text })
        assertEquals(6, document.entries.map { it.path }.toSet().size)
        assertTrue(document.entries.filter { it.depth > 0 }.none { it.media })
        assertEquals(2, document.messageCount)
    }

    @Test
    fun externalLinksAreCollectedFromTopLevelAndNestedItemsForConfirmation() {
        val topLink = JSONObject().put(
            "attachedLink",
            JSONObject().put("title", "官网").put("url", "https://example.com/a").put("summary", "说明"),
        )
        val nested = chatRow(
            "m2", "",
            forwardPayload(
                "记录",
                listOf(
                    forwardItem("链接条", dataType = 5, linkUrl = "https://example.com/b"),
                    forwardItem("坏链", dataType = 5, linkUrl = "javascript:alert(1)"),
                ),
            ),
        )
        val document = ChatRecordFavorites.build(
            "t", "T", listOf(chatRow("m1", "", topLink), nested), setOf("m1", "m2"),
        )!!
        assertEquals(listOf("https://example.com/a", "https://example.com/b"), document.links.map { it.url })
        assertEquals(listOf("0", "1/0"), document.links.map { it.path })
        assertEquals("官网", document.links.first().title)
        assertTrue(ChatRecordFavorites.needsExternalLinkConfirmation(document))
        assertTrue(ChatRecordFavorites.externalLinkPrompt(document)!!.contains("2"))
        assertTrue(ChatRecordFavorites.links(document).size == 2)

        val plain = ChatRecordFavorites.build("t", "T", listOf(chatRow("m3", "普通文本")), setOf("m3"))!!
        assertTrue(plain.links.isEmpty())
        assertFalse(ChatRecordFavorites.needsExternalLinkConfirmation(plain))
        assertNull(ChatRecordFavorites.externalLinkPrompt(plain))
    }

    @Test
    fun onlyChosenDirectMediaIsDownloadedInRecordOrder() {
        val image = chatRow(
            "img", "",
            JSONObject().put("attachedImage", JSONObject().put("variants", JSONArray(listOf("standard", "thumbnail", "original")))),
        )
        val text = chatRow("text", "hello")
        val video = chatRow("video", "", JSONObject().put("attachedVideo", JSONObject().put("seconds", 12)))
        val file = chatRow(
            "file", "",
            JSONObject().put("attachedFile", JSONObject().put("name", "a.pdf").put("byteCount", 2048)),
        )
        val voice = chatRow("voice", "语音消息", JSONObject().put("attachedVoice", JSONObject().put("durationMS", 5000)))
        val forward = chatRow(
            "fwd", "",
            forwardPayload(
                "含图转发",
                listOf(forwardItem("图片", dataType = 2), forwardItem("视频", dataType = 4)),
            ),
        )
        val document = ChatRecordFavorites.build(
            "t", "T", listOf(image, text, video, file, voice, forward), setOf("img", "text", "video", "file", "voice", "fwd"),
        )!!
        assertEquals(listOf("0", "2", "3", "4"), document.directMedia.map { it.path })
        assertEquals(listOf("image", "video", "file", "voice"), document.directMedia.map { it.kind })
        assertFalse(document.entries.first { it.path == "5/0" }.media)
        assertFalse(document.entries.first { it.path == "5/1" }.media)
        assertEquals(
            listOf("0", "3"),
            ChatRecordFavorites.chosenMedia(document, setOf("3", "0", "5/0", "missing")).map { it.path },
        )
        assertTrue(ChatRecordFavorites.chosenMedia(document, emptySet()).isEmpty())

        val downloaded = mutableListOf<String>()
        val chosen = runBlocking {
            ChatRecordFavorites.downloadChosen(document, setOf("4", "0", "5/0")) { downloaded += it.path }
        }
        assertEquals(listOf("0", "4"), downloaded)
        assertEquals(listOf("0", "4"), chosen.map { it.path })
    }
}
