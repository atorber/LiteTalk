package dev.agentwechat.litetalk.moments

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class MomentsMediaReceiptTest {
    private val digest = "a".repeat(64)

    private fun receipt(
        kind: String = "verifiedFile",
        count: Any = 4096,
        hash: Any = digest,
        mediaKind: String? = "video",
    ): ByteArray {
        val json = JSONObject()
            .put("kind", kind)
            .put("verifiedFile", JSONObject().put("byteCount", count).put("sha256", hash))
        if (mediaKind != null) json.put("momentsMediaKind", mediaKind)
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    @Test fun parseVerified_acceptsValidVideoImageAndStickerReceipts() {
        for (kind in listOf("video", "image", "sticker")) {
            val verified = MomentsMediaReceipt.parseVerified(receipt(mediaKind = kind))
            assertEquals(4096L, verified?.byteCount)
            assertEquals(digest, verified?.sha256)
            assertEquals(kind, verified?.mediaKind)
        }
        assertNull(MomentsMediaReceipt.parseVerified(receipt(mediaKind = null))?.mediaKind)
    }

    @Test fun parseVerified_rejectsWrongKindMissingFieldsAndBadDigest() {
        assertNull(MomentsMediaReceipt.parseVerified(null))
        assertNull(MomentsMediaReceipt.parseVerified(ByteArray(0)))
        assertNull(MomentsMediaReceipt.parseVerified("not json".toByteArray()))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(kind = "error")))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(count = 0)))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(count = -1)))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(count = 4096.5)))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(hash = "a".repeat(63))))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(hash = "A".repeat(64))))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(hash = "g" + "a".repeat(63))))
        assertNull(MomentsMediaReceipt.parseVerified(receipt(mediaKind = "audio")))
        assertNull(MomentsMediaReceipt.parseVerified(
            JSONObject().put("kind", "verifiedFile").toString().toByteArray()
        ))
    }

    @Test fun refusalCode_readsBoundedLengthAndRejectsOversizeOrGarbage() {
        val payload = """{"kind":"error","error":"busy"}""".toByteArray()
        assertEquals("busy", MomentsMediaReceipt.refusalCode(payload, payload.size))
        assertNull(MomentsMediaReceipt.refusalCode(payload, 0))
        assertNull(MomentsMediaReceipt.refusalCode(payload, payload.size + 1))
        assertNull(MomentsMediaReceipt.refusalCode(payload, payload.size - 1))
        assertNull(MomentsMediaReceipt.refusalCode(ByteArray(0), 0))
        assertNull(MomentsMediaReceipt.refusalCode("not json".toByteArray(), 8))
        assertNull(MomentsMediaReceipt.refusalCode("""{"kind":"error"}""".toByteArray(), 17))
        val oversized = ByteArray(MomentsMediaReceipt.MAX_REFUSAL_BYTES + 1)
        assertNull(MomentsMediaReceipt.refusalCode(oversized, oversized.size))
    }

    @Test fun sha256Hex_matchesKnownDigestAndStreamsOversizeFiles() {
        val dir = File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        val file = File.createTempFile("moments-receipt-", ".bin", dir)
        try {
            file.writeText("abc")
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                MomentsMediaReceipt.sha256Hex(file),
            )
            val large = ByteArray(150_000) { (it % 251).toByte() }
            file.writeBytes(large)
            val expected = java.security.MessageDigest.getInstance("SHA-256")
                .digest(large)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(expected, MomentsMediaReceipt.sha256Hex(file))
        } finally {
            file.delete()
        }
    }
}
