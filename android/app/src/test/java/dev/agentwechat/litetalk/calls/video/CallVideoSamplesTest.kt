package dev.agentwechat.litetalk.calls.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class CallVideoSamplesTest {
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1f, 0xaa.toByte())
    private val pps = byteArrayOf(0x68, 0xee.toByte(), 0x3c, 0x80.toByte())
    private val idr = byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x11)
    private val delta = byteArrayOf(0x41, 0x9a.toByte(), 0x22, 0x33)

    private fun annexB(vararg units: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (unit in units) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(unit)
        }
        return out.toByteArray()
    }

    private fun expect(error: CallVideoError, block: () -> Unit) {
        try {
            block()
            fail("expected $error")
        } catch (e: CallVideoSampleException) {
            assertEquals(error, e.error)
        }
    }

    @Test fun h264KeyframeWithConfigBecomesLengthPrefixedSample() {
        val samples = CallVideoSamples()
        val sample = samples.sample(annexB(sps, pps, idr), 1000, CallVideoCodec.H264, 0, 3)
        assertTrue(sample.keyframe)
        assertTrue(sample.formatChanged)
        assertFalse(sample.reset)
        assertEquals(1000L, sample.timestampMs)
        assertEquals(CallVideoCodec.H264, sample.codec)
        assertEquals(2, sample.format.csdCount)
        assertEquals("video/avc", sample.format.mime)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1f, 0xaa.toByte()), sample.format.csd(0))
        assertArrayEquals(delta.size.toByte().let { byteArrayOf(0, 0, 0, it, 0x41, 0x9a.toByte(), 0x22, 0x33) },
            samples.sample(annexB(delta), 1040, CallVideoCodec.H264, 0, 0).bytes)
        val expected = byteArrayOf(0, 0, 0, 5, 0x65, 0x88.toByte(), 0x84.toByte(), 0x00, 0x11)
        assertArrayEquals(expected, sample.bytes)
        assertNotNull(samples.format)
    }

    @Test fun configIsRejectedWhenFlagsOrKeyframeMissing() {
        val samples = CallVideoSamples()
        expect(CallVideoError.MISSING_KEYFRAME) { samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 1) }
        expect(CallVideoError.MISSING_KEYFRAME) { samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 2) }
        expect(CallVideoError.MISSING_KEYFRAME) { samples.sample(annexB(sps, pps, delta), 1, CallVideoCodec.H264, 0, 3) }
        expect(CallVideoError.MISSING_KEYFRAME) { samples.sample(annexB(sps, idr), 1, CallVideoCodec.H264, 0, 3) }
        assertNull(samples.format)
    }

    @Test fun deltaBeforeAnyConfigIsMissingKeyframe() {
        expect(CallVideoError.MISSING_KEYFRAME) {
            CallVideoSamples().sample(annexB(delta), 1, CallVideoCodec.H264, 0, 0)
        }
    }

    @Test fun repeatedKeyframeWithSameConfigDoesNotReconfigure() {
        val samples = CallVideoSamples()
        samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 3)
        val again = samples.sample(annexB(sps, pps, idr), 2, CallVideoCodec.H264, 0, 3)
        assertTrue(again.keyframe)
        assertFalse(again.formatChanged)
    }

    @Test fun changedParameterSetsMarksFormatChanged() {
        val samples = CallVideoSamples()
        samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 3)
        val newSps = byteArrayOf(0x67, 0x42, 0x00, 0x1e, 0xab.toByte())
        val sample = samples.sample(annexB(newSps, pps, idr), 2, CallVideoCodec.H264, 0, 3)
        assertTrue(sample.formatChanged)
        assertArrayEquals(newSps, sample.format.parameterSets[0])
    }

    @Test fun resetRequiresKeyframeWithParameterSets() {
        val samples = CallVideoSamples()
        samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 3)
        expect(CallVideoError.MISSING_KEYFRAME) { samples.sample(annexB(delta), 2, CallVideoCodec.H264, 0, 4) }
        assertNull(samples.format)
        val fresh = samples.sample(annexB(sps, pps, idr), 3, CallVideoCodec.H264, 0, 7)
        assertTrue(fresh.reset)
        assertTrue(fresh.formatChanged)
    }

    @Test fun codecChangeClearsOldFormat() {
        val samples = CallVideoSamples()
        samples.sample(annexB(sps, pps, idr), 1, CallVideoCodec.H264, 0, 3)
        // iOS clear()s the old format first, then parses H.264-type bytes as HEVC: 0x41 becomes a VPS unit.
        expect(CallVideoError.INVALID_UNIT) { samples.sample(annexB(delta), 2, CallVideoCodec.HEVC, 0, 0) }
        assertEquals(null, samples.format)
    }

    @Test fun hevcParameterSetsIncludeVpsSpsPps() {
        val vps = byteArrayOf(0x40, 0x01, 0x0c, 0x01)
        val hsps = byteArrayOf(0x42, 0x01, 0x01, 0x01, 0x60)
        val hpps = byteArrayOf(0x44, 0x01, 0xc1.toByte(), 0x72)
        val hIdr = byteArrayOf(0x26, 0x01, 0xaf.toByte(), 0x08)
        val sample = CallVideoSamples().sample(
            annexB(vps, hsps, hpps, hIdr), 55, CallVideoCodec.HEVC, 1, 3,
        )
        assertTrue(sample.formatChanged)
        assertEquals("video/hevc", sample.format.mime)
        assertEquals(3, sample.format.csdCount)
        assertEquals(1, sample.orientation)
        assertEquals(4 + 4, sample.bytes.size)
        assertEquals(0x26, sample.bytes[4].toInt() and 0xff)
        // HEVC unit too short to carry a two-byte NAL header is rejected.
        expect(CallVideoError.INVALID_UNIT) {
            CallVideoSamples().sample(annexB(byteArrayOf(0x40)), 1, CallVideoCodec.HEVC, 0, 3)
        }
    }

    @Test fun malformedUnitsAreRejected() {
        expect(CallVideoError.INVALID_UNIT) { CallVideoSamples().sample(byteArrayOf(1, 2, 3), 1, CallVideoCodec.H264, 0, 0) }
        expect(CallVideoError.INVALID_UNIT) { CallVideoSamples().sample(ByteArray(0), 1, CallVideoCodec.H264, 0, 0) }
        val forbidden = annexB(byteArrayOf(0x80.toByte(), 0x65, 0x01))
        expect(CallVideoError.INVALID_UNIT) { CallVideoSamples().sample(forbidden, 1, CallVideoCodec.H264, 0, 0) }
        expect(CallVideoError.INVALID_FORMAT) { CallVideoSamples().sample(annexB(sps, pps, idr), 1, 0, 0, 3) }
        // duplicate parameter set type
        expect(CallVideoError.INVALID_FORMAT) { CallVideoSamples().sample(annexB(sps, sps, pps, idr), 1, CallVideoCodec.H264, 0, 3) }
        // empty NAL between start codes
        val emptyUnit = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 0x65, 0x01)
        expect(CallVideoError.INVALID_UNIT) { CallVideoSamples().sample(emptyUnit, 1, CallVideoCodec.H264, 0, 0) }
    }

    @Test fun unitsHandlesThreeByteStartCodesAndTrailingZeros() {
        val payload = byteArrayOf(0, 0, 1, 0x67, 0x64, 0, 0, 0, 1, 0x68, 0x01, 0)
        val units = CallVideoSamples.units(payload)!!
        assertEquals(2, units.size)
        assertEquals(3..4, units[0])
        assertEquals(9..10, units[1])
        assertTrue(CallVideoSamples.units(byteArrayOf(0, 0, 0, 1)) == null)
        assertTrue(CallVideoSamples.units(byteArrayOf(9, 0, 0, 0, 1, 0x65, 1)) == null)
    }

    @Test fun tooManyUnitsAreRejected() {
        val one = annexB(byteArrayOf(0x41, 0x01))
        val many = ByteArrayOutputStream()
        // 128 spans are legal in the iOS loop (the final span is appended without the guard);
        // 129 units trip the `spans.count < 127` guard at the last start code.
        repeat(129) { many.write(one) }
        expect(CallVideoError.INVALID_UNIT) {
            CallVideoSamples().sample(many.toByteArray(), 1, CallVideoCodec.H264, 0, 0)
        }
    }
}
