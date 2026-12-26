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
}
