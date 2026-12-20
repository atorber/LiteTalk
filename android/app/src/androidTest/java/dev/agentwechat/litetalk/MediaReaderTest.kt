package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.MediaReader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Pure local projection/decoder checks; never creates a session or invokes network. */
@RunWith(AndroidJUnit4::class)
class MediaReaderTest {
    private fun row(field: String, attachment: JSONObject) = JSONObject()
        .put("id", "18446744073709551615").put("threadID", "peer").put(field, attachment)
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Expected local rejection") }
        catch (_: MediaReader.Rejected) { }
        catch (_: MediaReader.Unsupported) { }
    }

    @Test fun projectionUsesRealAttachedImageAndExactStringServerId() {
        val row = row("attachedImage", JSONObject().put("protectedPacket", "AQ==")
            .put("variants", org.json.JSONArray().put("standard").put("thumbnail")))
        val prepared = MediaReader.prepare(row, "self", MediaReader.Kind.IMAGE)
        assertEquals("18446744073709551615", prepared.lookup.getString("server_id"))
        assertEquals("peer", prepared.lookup.getString("thread"))
        assertEquals("AQ==", prepared.lookup.getString("packet"))
        assertEquals("thumbnail", prepared.variant)
        val admission = JSONObject(String(prepared.preflight, Charsets.UTF_8))
        assertEquals("self", admission.getString("account"))
        assertEquals("thumbnail", admission.getString("kind"))
    }

    @Test fun unsupportedOrUnfinalizedMessagesAreRejectedLocally() {
        rejected { MediaReader.prepare(row("attachedPicture", JSONObject()), "self", MediaReader.Kind.IMAGE) }
        rejected { MediaReader.prepare(row("attachedVoice", JSONObject().put("streamState", "pending")), "self", MediaReader.Kind.VOICE) }
        rejected { MediaReader.prepare(row("attachedVoice", JSONObject().put("protectedPacket", "https://example.test/a")), "self", MediaReader.Kind.VOICE) }
        rejected { MediaReader.prepare(row("attachedVoice", JSONObject().put("protectedPacket", "AQ==")).put("id", 123), "self", MediaReader.Kind.VOICE) }
    }

    @Test fun base64HasCanonicalAndAllocationBounds() {
        assertArrayEquals(byteArrayOf(1), MediaReader.decodeBase64("AQ==", 1))
        for (bad in listOf("", "AQ", "AQ==\n", "A===", "AR==", "https://example.test")) {
            rejected { MediaReader.decodeBase64(bad, 24 * 1024) }
        }
        rejected { MediaReader.decodeBase64("AQID", 2) }
    }

    private fun wave(): ByteArray {
        val bytes = ByteArray(46)
        fun text(offset: Int, value: String) { value.toByteArray().copyInto(bytes, offset) }
        fun number(offset: Int, value: Int, count: Int) { repeat(count) { bytes[offset + it] = (value ushr (it * 8)).toByte() } }
        text(0, "RIFF"); number(4, 38, 4); text(8, "WAVE"); text(12, "fmt ")
        number(16, 16, 4); number(20, 1, 2); number(22, 1, 2); number(24, 16000, 4)
        number(28, 32000, 4); number(32, 2, 2); number(34, 16, 2)
        text(36, "data"); number(40, 2, 4)
        return bytes
    }

    @Test fun voiceOnlyAdmitsCanonicalBoundedPcmWave() {
        MediaReader.validateWave(wave())
        for (offset in listOf(0, 4, 8, 12, 16, 20, 22, 24, 28, 32, 34, 36, 40)) {
            rejected { MediaReader.validateWave(wave().apply { this[offset] = (this[offset].toInt() xor 1).toByte() }) }
        }
        rejected { MediaReader.validateWave("{\"kind\":\"error\",\"error\":\"cancelled\"}".toByteArray()) }
        rejected { MediaReader.validateWave(wave().copyOf(45)) }
    }
}
