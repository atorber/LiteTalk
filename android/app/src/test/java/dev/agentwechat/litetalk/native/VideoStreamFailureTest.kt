package dev.agentwechat.litetalk.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoStreamFailureTest {
    @Test fun reason_readsUntilNulAndTrims() {
        val buffer = ByteArray(VideoStreamFailure.MAX_BYTES)
        val text = "resolve: destination not allowed".toByteArray()
        text.copyInto(buffer)
        buffer[text.size] = 0
        assertEquals("resolve: destination not allowed", VideoStreamFailure.reason(buffer))
    }

    @Test fun reason_rejectsEmptyZeroAndControlCharacters() {
        assertNull(VideoStreamFailure.reason(null))
        assertNull(VideoStreamFailure.reason(ByteArray(0)))
        assertNull(VideoStreamFailure.reason(ByteArray(VideoStreamFailure.MAX_BYTES)))
        assertNull(VideoStreamFailure.reason("   \u0000".toByteArray()))
        assertNull(VideoStreamFailure.reason("bad\u0007reason".toByteArray()))
    }

    @Test fun reason_requiresNulTerminatorWithinBound() {
        // 256 non-zero bytes without NUL must be rejected (previous code accepted a full read).
        val unterminated = ByteArray(VideoStreamFailure.MAX_BYTES) { 'a'.code.toByte() }
        assertNull(VideoStreamFailure.reason(unterminated))
        // 255 chars + NUL is the maximum safe payload.
        val max = ByteArray(VideoStreamFailure.MAX_BYTES)
        val text = "a".repeat(VideoStreamFailure.MAX_BYTES - 1)
        text.toByteArray().copyInto(max)
        max[text.length] = 0
        assertEquals(text, VideoStreamFailure.reason(max))
        // Oversized buffer still requires a terminator in its first 256 bytes.
        val big = ByteArray(VideoStreamFailure.MAX_BYTES * 2) { 'b'.code.toByte() }
        assertNull(VideoStreamFailure.reason(big))
    }
}
