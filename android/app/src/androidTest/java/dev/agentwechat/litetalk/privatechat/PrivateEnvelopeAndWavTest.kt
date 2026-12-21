package dev.agentwechat.litetalk.privatechat

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.chat.ChatRow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivateEnvelopeAndWavTest {
    private fun row(id: String, payload: String) = ChatRow(id, "[文件]", outgoing = false, timestamp = 100, payload = payload)

    @Test fun envelopeRowsComeOnlyFromPrivateAttachmentNames() {
        val first = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val second = UUID.fromString("22222222-2222-4222-8222-222222222222")
        fun file(name: String) = JSONObject().put("attachedFile", JSONObject().put("name", name)).toString()
        val rows = listOf(
            row("m1", file(PrivateMessageCodec.filename(first))),
            row("m2", file(PrivateMessageCodec.filename(second))),
            row("m3", file("notes.bin")),
            row("m4", file("11111111-1111-4111-8111-11111111111A.xmepriv")),
            row("m5", "not json"),
            row("m6", JSONObject().put("attachedImage", JSONObject().put("name", PrivateMessageCodec.filename(first))).toString()),
            row("m7", file("")),
        )
        val envelopes = privateEnvelopeRows(rows)
        assertEquals(2, envelopes.size)
        assertEquals("m1", envelopes[0].messageID)
        assertEquals(first, envelopes[0].privateID)
        assertEquals(100L, envelopes[0].timestamp)
        assertFalse(envelopes[0].outgoing)
        assertEquals(second, envelopes[1].privateID)
    }

    @Test fun outOfPlaceUuidInAPrivateNameIsRejected() {
        val id = UUID.fromString("33333333-3333-4333-8333-333333333333")
        assertEquals(id, PrivateMessageCodec.idFor(PrivateMessageCodec.filename(id)))
        assertEquals(UUID.fromString("33333333-3333-4333-8333-333333333334"), PrivateMessageCodec.idFor("33333333-3333-4333-8333-333333333334.xmepriv"))
        assertNull(PrivateMessageCodec.idFor("33333333-3333-4333-8333-33333333333A.xmepriv"))
        assertNull(PrivateMessageCodec.idFor("33333333-3333-4333-8333-33333333333.xmepriv"))
    }

    @Test fun wavWrapUnwrapRoundTripsAndRejectsForeignShapes() {
        val pcm = ByteArray(3200) { (it * 7).toByte() }
        val wav = PrivateWav.wrap(pcm)!!
        assertEquals(44 + 3200, wav.size)
        val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(wav.size - 8, header.getInt(4))
        assertEquals(16, header.getInt(16))
        assertEquals(PrivateWav.SAMPLE_RATE, header.getInt(24))
        assertEquals(PrivateWav.SAMPLE_RATE * 2, header.getInt(28))
        assertEquals(wav.size - 44, header.getInt(40))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(2, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertArrayEquals(pcm, PrivateWav.unwrap(wav))
        assertNull(PrivateWav.wrap(ByteArray(0)))
        assertNull(PrivateWav.wrap(ByteArray(3)))
        assertNull(PrivateWav.unwrap(wav.copyOf(46)))
        assertNull(PrivateWav.unwrap(wav.copyOf().also { it[12] = 'X'.code.toByte() }))
        assertNull(PrivateWav.unwrap(wav.copyOf().also { it[24] = 0 }))
        assertNull(PrivateWav.unwrap(wav.copyOf().also { it[22] = 2 }))
    }
}
