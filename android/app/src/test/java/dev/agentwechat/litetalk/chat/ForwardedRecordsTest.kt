package dev.agentwechat.litetalk.chat

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardedRecordsTest {
    private fun item(
        path: String = "0",
        senderName: String? = "A",
        title: String? = "标题",
        desc: String? = null,
        linkUrl: String? = null,
        linkURL: String? = null,
        nested: List<JSONObject> = emptyList(),
    ): JSONObject = JSONObject().apply {
        put("path", path)
        put("depth", 0)
        put("dataType", 1)
        if (senderName != null) put("senderName", senderName)
        if (title != null) put("title", title)
        if (desc != null) put("desc", desc)
        if (linkUrl != null) put("linkUrl", linkUrl)
        if (linkURL != null) put("linkURL", linkURL)
        put("fileSize", 2048)
        put("hasMedia", false)
        put("hasThumb", false)
        if (nested.isNotEmpty()) put("nestedItems", JSONArray(nested))
    }

    private fun payload(vararg items: JSONObject, recalled: Boolean = false): String = JSONObject().apply {
        if (recalled) put("recalled", true)
        put("attachedForward", JSONObject().apply {
            put("title", "群聊记录")
            put("summary", "A: hi")
            put("transcript", "A: hi")
            put("truncated", false)
            put("needsExpansion", true)
            put("hasMedia", true)
            put("items", JSONArray(items.toList()))
        })
    }.toString()

    @Test
    fun parsesProjectedItems() {
        val record = ForwardedRecords.of(payload(item()))
        assertNotNull(record)
        requireNotNull(record)
        assertEquals("群聊记录", record.title)
        assertEquals("A: hi", record.summary)
        assertTrue(record.needsExpansion)
        assertTrue(record.hasMedia)
        assertFalse(record.truncated)
        assertEquals(1, record.items.size)
        val first = record.items.first()
        assertEquals("0", first.path)
        assertEquals("A", first.senderName)
        assertEquals("标题", first.title)
        assertEquals("标题", first.headline)
        assertEquals(2048L, first.fileSize)
        assertNull(first.linkUrl)
        assertEquals(0, record.linkCount)
    }

    @Test
    fun headlineFallsBackToDescriptionThenDataType() {
        val record = ForwardedRecords.of(payload(item(title = null, desc = "描述")))
        requireNotNull(record)
        assertEquals("描述", record.items.first().headline)
        val bare = ForwardedRecords.of(payload(item(title = null)))
        requireNotNull(bare)
        assertEquals("1", bare.items.first().headline)
    }

    @Test
    fun acceptsBothLinkKeySpellings() {
        val record = ForwardedRecords.of(
            payload(item(path = "0", linkUrl = "https://example.com/a"), item(path = "1", linkURL = "http://example.com/b")),
        )
        requireNotNull(record)
        assertEquals("https://example.com/a", record.items[0].linkUrl)
        assertEquals("http://example.com/b", record.items[1].linkUrl)
        assertEquals(2, record.linkCount)
    }

    @Test
    fun rejectsLinksThatAreNotHttp() {
        val record = ForwardedRecords.of(
            payload(
                item(path = "0", linkUrl = "ftp://example.com/a"),
                item(path = "1", linkUrl = "javascript:alert(1)"),
                item(path = "2", linkUrl = "https://exa mple.com/a"),
                item(path = "3", linkUrl = "   "),
                item(path = "4", linkUrl = "https://"),
            ),
        )
        requireNotNull(record)
        assertEquals(5, record.items.size)
        assertTrue(record.flattened.all { it.linkUrl == null })
        assertEquals(0, record.linkCount)
    }

    @Test
    fun flattensNestedItemsAndCountsLinks() {
        val record = ForwardedRecords.of(
            payload(
                item(
                    path = "0",
                    nested = listOf(
                        item(path = "0/0", linkUrl = "https://a.example.com/x"),
                        item(path = "0/1", nested = listOf(item(path = "0/1/0"))),
                    ),
                ),
            ),
        )
        requireNotNull(record)
        assertEquals(1, record.items.size)
        assertEquals(2, record.items.first().nested.size)
        assertEquals(4, record.flattened.size)
        assertEquals(1, record.linkCount)
        assertEquals("0/1/0", record.flattened.last().path)
    }

    @Test
    fun capsNestingDepth() {
        var deepest = item(path = "d5")
        for (level in 4 downTo 0) {
            deepest = item(path = "d$level", nested = listOf(deepest))
        }
        val record = ForwardedRecords.of(payload(deepest))
        requireNotNull(record)
        assertEquals(ForwardedRecords.MAX_DEPTH, record.flattened.size)
    }

    @Test
    fun capsItemCount() {
        val many = (0 until ForwardedRecords.MAX_ITEMS + 5).map { item(path = "p$it") }
        val record = ForwardedRecords.of(payload(*many.toTypedArray()))
        requireNotNull(record)
        assertEquals(ForwardedRecords.MAX_ITEMS, record.flattened.size)
    }

    @Test
    fun ignoresRowsWithoutAForwardRecord() {
        assertNull(ForwardedRecords.of(""))
        assertNull(ForwardedRecords.of("   "))
        assertNull(ForwardedRecords.of("not json"))
        assertNull(ForwardedRecords.of("{}"))
        assertNull(ForwardedRecords.of("[1,2]"))
        assertNull(ForwardedRecords.of(payload(item(), recalled = true)))
        assertNull(ForwardedRecords.of(null as JSONObject?))
    }

    @Test
    fun recordWithoutItemsIsEmpty() {
        val row = JSONObject().put("attachedForward", JSONObject()).toString()
        val record = ForwardedRecords.of(row)
        assertNotNull(record)
        requireNotNull(record)
        assertTrue(record.items.isEmpty())
        assertTrue(record.flattened.isEmpty())
        assertEquals(0, record.linkCount)
    }
}
