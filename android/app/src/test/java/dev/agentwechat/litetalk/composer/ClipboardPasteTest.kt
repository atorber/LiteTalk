package dev.agentwechat.litetalk.composer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 剪贴板 ClipData 纯数据解析：图片 / 文件 URI、text/uri-list、纯文本。 */
class ClipboardPasteTest {
    private fun parse(vararg items: ClipItem): ClipboardParseResult = ClipboardPaste.parse(ClipSnapshot(items.toList()))

    @Test
    fun imageUriItemBecomesAttachmentWithMimeHint() {
        val result = parse(ClipItem(mime = "image/jpeg", uri = "content://media/external/images/42"))
        assertNull(result.text)
        assertEquals(1, result.attachments.size)
        assertEquals("content://media/external/images/42", result.attachments[0].uri)
        assertEquals("image/jpeg", result.attachments[0].mime)
        assertFalse(result.isEmpty)
    }

    @Test
    fun mimeParametersAreStrippedAndLowercased() {
        val result = parse(ClipItem(mime = " Image/PNG; charset=binary ", uri = "content://media/1"))
        assertEquals("image/png", result.attachments.single().mime)
    }

    @Test
    fun genericMimesDoNotBecomeMimeHints() {
        val star = parse(ClipItem(mime = "*/*", uri = "content://media/1"))
        assertNull(star.attachments.single().mime)
        val octet = parse(ClipItem(mime = "application/octet-stream", uri = "file:///tmp/doc.pdf"))
        assertEquals("application/octet-stream", octet.attachments.single().mime)
    }

    @Test
    fun uriListBecomesOrderedAttachmentsIgnoringCommentsAndBlankLines() {
        val result = parse(
            ClipItem(
                mime = "text/uri-list",
                text = "content://media/1\r\n# comment\n\nfile:///tmp/two \ncontent://media/1\n",
            ),
        )
        assertNull(result.text)
        assertEquals(listOf("content://media/1", "file:///tmp/two"), result.attachments.map { it.uri })
        assertTrue(result.attachments.all { it.mime == null })
    }

    @Test
    fun plainTextContainingOnlyUrisBecomesAttachments() {
        val result = parse(ClipItem(mime = "text/plain", text = "content://a\n  file:///tmp/b  \n"))
        assertNull(result.text)
        assertEquals(listOf("content://a", "file:///tmp/b"), result.attachments.map { it.uri })
    }

    @Test
    fun plainTextIsKeptExactly() {
        val result = parse(ClipItem(mime = "text/plain", text = "  hello\nworld  "))
        assertEquals("  hello\nworld  ", result.text)
        assertTrue(result.attachments.isEmpty())
        assertFalse(result.isEmpty)
    }

    @Test
    fun httpLinksStayTextAndNeverBecomeAttachments() {
        val result = parse(ClipItem(mime = "text/plain", text = "https://example.com/a.jpg"))
        assertEquals("https://example.com/a.jpg", result.text)
        assertTrue(result.attachments.isEmpty())

        val mixed = parse(ClipItem(mime = "text/plain", text = "content://a\nhttps://example.com"))
        assertEquals("content://a\nhttps://example.com", mixed.text)
        assertTrue(mixed.attachments.isEmpty())
    }

    @Test
    fun mixedSnapshotsYieldBothTextAndAttachments() {
        val result = parse(
            ClipItem(mime = "image/png", uri = "content://img/1"),
            ClipItem(mime = "text/plain", text = "说明文字"),
        )
        assertEquals("说明文字", result.text)
        assertEquals(listOf("content://img/1"), result.attachments.map { it.uri })
    }

    @Test
    fun firstTextWinsAndBlankTextIsSkipped() {
        val result = parse(
            ClipItem(mime = "text/plain", text = "   "),
            ClipItem(mime = "text/plain", text = "first"),
            ClipItem(mime = "text/plain", text = "second"),
        )
        assertEquals("first", result.text)
    }

    @Test
    fun duplicateUrisAreDedupedInOrderKeepingTheFirstMime() {
        val result = parse(
            ClipItem(mime = "image/png", uri = "content://same"),
            ClipItem(mime = "image/jpeg", uri = "content://same"),
            ClipItem(mime = "image/gif", uri = "content://other"),
        )
        assertEquals(listOf("content://same", "content://other"), result.attachments.map { it.uri })
        assertEquals(listOf("image/png", "image/gif"), result.attachments.map { it.mime })
    }

    @Test
    fun uriListWithAnUnsupportedLineFallsBackToText() {
        val raw = "content://a\nnot-a-uri"
        val result = parse(ClipItem(mime = "text/uri-list", text = raw))
        assertEquals(raw, result.text)
        assertTrue(result.attachments.isEmpty())

        val plain = parse(ClipItem(mime = "text/plain", text = raw))
        assertEquals(raw, plain.text)
        assertTrue(plain.attachments.isEmpty())
    }

    @Test
    fun textMimeWithUriOnlyIsIgnoredWithoutText() {
        // A content URI whose MIME says text/* is treated as text-only; without text there is nothing to paste.
        val result = parse(ClipItem(mime = "text/plain", uri = "content://a"))
        assertTrue(result.isEmpty)
    }

    @Test
    fun nonTextMimeWithTextOnlyIsTreatedAsText() {
        val result = parse(ClipItem(mime = "application/x-unknown", text = "some words"))
        assertEquals("some words", result.text)
        assertTrue(result.attachments.isEmpty())
    }

    @Test
    fun htmlAndUnknownTextMimesAreAccepted() {
        assertEquals("<b>hi</b>", parse(ClipItem(mime = "text/html", text = "<b>hi</b>")).text)
        assertEquals("hi", parse(ClipItem(mime = null, text = "hi")).text)
        assertEquals("hi", parse(ClipItem(mime = "text/*", text = "hi")).text)
    }

    @Test
    fun emptyAndBlankSnapshotsAreEmpty() {
        assertTrue(ClipboardPaste.parse(ClipSnapshot()).isEmpty)
        assertTrue(parse(ClipItem(mime = "image/png", uri = "   "), ClipItem(mime = "text/plain", text = "  ")).isEmpty)
    }

    @Test
    fun supportedUriIsTrimmedAndCaseInsensitive() {
        assertTrue(ClipboardPaste.isSupportedUri(" content://x "))
        assertTrue(ClipboardPaste.isSupportedUri("FILE:///tmp/x"))
        assertTrue(ClipboardPaste.isSupportedUri("android.resource://pkg/1"))
        assertFalse(ClipboardPaste.isSupportedUri("https://example.com"))
        assertFalse(ClipboardPaste.isSupportedUri("content:x"))
        assertFalse(ClipboardPaste.isSupportedUri(""))
    }
}
