package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.CallNative
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.native.XmNative
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Offline checks for the Track 1 JNI additions. Zero handles/buffers are rejected
 * before Rust sessions, network, vault or media files are touched. Host unit tests
 * cover the pure reply/buffer validation; this exercises the Android JNI surface.
 */
@RunWith(AndroidJUnit4::class)
class Track1BridgeContractTest {
    @Test fun directProfileAndDeferredWrappersRejectInvalidInputs() {
        assertFalse(XmNative.isDirectProfile(ByteArray(0)))
        assertFalse(XmNative.isDirectProfile(ByteArray(16 * 1024 + 1)))
        assertNull(XmNative.prepareDirectProfile(""))
        assertNull(XmNative.prepareDirectProfile("a".repeat(129)))
        assertNull(XmNative.reprojectDeferred(ByteArray(0), "self"))
        assertNull(XmNative.reprojectDeferred("{}".toByteArray(), ""))
        assertFalse(XmNative.setPushWake(0L, 1L, null))
        XmNative.releasePushWake(0L)
        assertFalse(RustSession.isDirectProfile(ByteArray(0)))
        assertNull(RustSession.prepareDirectProfile(""))
    }

    @Test fun streamingBridgeWrappersFailClosedOnZeroHandles() {
        val failure = ByteArray(RustSession.MOMENTS_FAILURE_BYTES)
        val failureLength = IntArray(1)
        assertEquals(
            0L,
            MediaNative.prepareMomentsMedia(0L, "{}".toByteArray(), failure, failureLength),
        )
        assertEquals(0, failureLength[0])
        assertNull(MediaNative.momentsMediaJobInto(0L, -1, 0L))
        MediaNative.momentsMediaJobFree(0L)

        val error = ByteArray(RustSession.VIDEO_STREAM_ERROR_BYTES)
        assertEquals(0L, CallNative.videoStreamOpen(0L, "{}".toByteArray(), 0L, error))
        assertNull(CallNative.videoStreamRead(0L, 0L, 16, 0L))
        assertEquals(0L, CallNative.videoStreamLength(0L))
        assertEquals(0, CallNative.videoStreamFormat(0L))
        CallNative.videoStreamFree(0L)
    }
}
