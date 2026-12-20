package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.MediaNative
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Offline: no session creation, DNS, account access or network request. */
@RunWith(AndroidJUnit4::class)
class MediaBridgeTest {
    private val empty = "{}".toByteArray()

    @Test fun zeroSessionAndInvalidDescriptorsFailBeforeRustSessionAccess() {
        MediaNative.Transfer().use { transfer ->
            for (kind in 0..2) {
                assertNull(MediaNative.fetchInto(0, empty, -1, transfer.id, kind))
                // 1 is deliberately NOT a valid pointer. A rejected FD must
                // prevent dereferencing it. Never use a fake handle with a good FD.
                assertNull(MediaNative.fetchInto(1, empty, -1, transfer.id, kind))
                assertNull(MediaNative.fetchInto(1, empty, Int.MAX_VALUE, transfer.id, kind))
            }
            assertNull(MediaNative.fetchPreview(0, empty, transfer.id, 0, 1024))
            assertNull(MediaNative.fetchPreview(1, empty, transfer.id, 2, 1024))
            assertNull(MediaNative.fetchPreview(1, empty, transfer.id, 0, 0))
            assertNull(MediaNative.fetchPreview(1, empty, transfer.id, 0, Int.MAX_VALUE))
        }
    }

    @Test fun invalidAndClosedTransferIdsAreNeverDereferenced() {
        for (id in listOf(0L, -1L, Long.MAX_VALUE)) {
            MediaNative.transferCancel(id)
            MediaNative.transferClose(id)
            assertEquals(0L, MediaNative.transferProgress(id))
            assertNull(MediaNative.fetchPreview(1, empty, id, 0, 1024))
        }
        val id = MediaNative.transferNew()
        assertTrue(id > 0)
        MediaNative.transferCancel(id)
        MediaNative.transferClose(id)
        MediaNative.transferClose(id)
        MediaNative.transferCancel(id)
        assertEquals(0L, MediaNative.transferProgress(id))
        assertNull(MediaNative.fetchPreview(1, empty, id, 0, 1024))
        val next = MediaNative.transferNew()
        try { assertTrue(next > id) } finally { MediaNative.transferClose(next) }
    }

    @Test fun localOffersRejectMalformedAndOversizedControl() {
        for (control in listOf(empty, byteArrayOf(), "not json".toByteArray(),
            ByteArray(MediaNative.MAX_CONTROL_BYTES + 1))) {
            assertEquals(0L, MediaNative.offer(control, true))
            assertEquals(0L, MediaNative.offer(control, false))
        }
    }

    @Test fun unsignedProgressKeepsHighStageAndAllLow56Bits() {
        val progress = MediaNative.Progress(0xff12_3456_789a_bcdeuL)
        assertEquals(255, progress.stage)
        assertEquals(0x0012_3456_789a_bcdeuL, progress.bytes)
        assertEquals(ULong.MAX_VALUE, (-1L).toULong())
    }
}
