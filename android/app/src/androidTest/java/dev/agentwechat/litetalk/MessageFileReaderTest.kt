package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.native.MediaNative
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Local metadata/receipt cases only; no session, network or external export. */
@RunWith(AndroidJUnit4::class)
class MessageFileReaderTest {
    private fun row(size: Any = 42) = JSONObject().put("id", "18446744073709551615")
        .put("threadID", "peer").put("attachedFile", JSONObject().put("name", "report.txt")
            .put("byteCount", size).put("protectedPacket", "AQ=="))
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected rejection") } catch (_: MessageFileReader.Rejected) { }
    }
    @Test fun realProjectionPreservesUnsignedServerId() {
        val prepared = MessageFileReader.prepare(row(), "self")
        val control = JSONObject(String(prepared.control, Charsets.UTF_8))
        assertEquals("18446744073709551615", control.getString("server_id"))
        assertEquals("peer", control.getString("thread"))
        assertEquals("AQ==", control.getString("packet"))
        assertEquals(42L, prepared.bytes)
        assertEquals("report.txt", prepared.safeName)
    }
    @Test fun invalidSizesPacketsAndWrongAttachmentsRejectLocally() {
        for (size in listOf(0, -1, MessageFileReader.MAX_BYTES + 1, 1.5, "42")) {
            rejected { MessageFileReader.prepare(row(size), "self") }
        }
        rejected { MessageFileReader.prepare(row().put("id", 123), "self") }
        rejected { MessageFileReader.prepare(row(), "") }
        rejected { MessageFileReader.prepare(JSONObject().put("attachedVideo", JSONObject()), "self") }
        rejected {
            val row = row()
            row.getJSONObject("attachedFile").put("protectedPacket", "https://example.test/a")
            MessageFileReader.prepare(row, "self")
        }
    }
    @Test fun namesAreDisplayOnlyAndRemovePathAndSpoofingCharacters() {
        val name = MessageFileReader.sanitizeName("../a\\b\n\u202etxt")
        assertFalse(name.contains('/'))
        assertFalse(name.contains('\\'))
        assertFalse(name.contains('\n'))
        assertFalse(name.contains('\u202e'))
        assertEquals("Attachment", MessageFileReader.sanitizeName("..."))
        assertTrue(MessageFileReader.sanitizeName("a".repeat(1000)).length <= 160)
    }
    @Test fun receiptMustMatchExpectedKindExactLengthAndLowercaseDigest() {
        fun receipt(kind: String = "verifiedFile", length: Any = 42, hash: String = "a".repeat(64)) =
            JSONObject().put("kind", kind).put("verifiedFile", JSONObject().put("byteCount", length)
                .put("sha256", hash)).toString().toByteArray()
        assertEquals(42L to "a".repeat(64), MessageFileReader.parseReceipt(receipt(), 42))
        rejected { MessageFileReader.parseReceipt(receipt("verifiedVideo"), 42) }
        rejected { MessageFileReader.parseReceipt(receipt(length = 43), 42) }
        rejected { MessageFileReader.parseReceipt(receipt(length = "42"), 42) }
        rejected { MessageFileReader.parseReceipt(receipt(hash = "A".repeat(64)), 42) }
        rejected { MessageFileReader.parseReceipt(receipt(hash = "z".repeat(64)), 42) }
        rejected { MessageFileReader.parseReceipt(receipt(), 0) }
    }

    @Test fun boundedJniRejectsBadCapAndFdBeforeBorrowingFakeSession() {
        for (cap in listOf(0L, -1L, MessageFileReader.MAX_BYTES + 1, Long.MAX_VALUE)) {
            assertNull(MediaNative.fetchFileBounded(1, byteArrayOf(), -1, 0, cap))
        }
        assertNull(MediaNative.fetchFileBounded(0, byteArrayOf(), -1, 0, MessageFileReader.MAX_BYTES))
        assertNull(MediaNative.fetchFileBounded(1, byteArrayOf(), -1, 0, MessageFileReader.MAX_BYTES))
    }
}
