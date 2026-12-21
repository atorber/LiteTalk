package dev.agentwechat.litetalk.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** QrFrameGate：200ms 取帧节流与 2 秒同内容去重。 */
class QrFrameGateTest {
    @Test
    fun defaultsAre200MillisAnd2000Millis() {
        assertEquals(200L, QrFrameGate.DEFAULT_DECODE_INTERVAL_MILLIS)
        assertEquals(2_000L, QrFrameGate.DEFAULT_REPEAT_WINDOW_MILLIS)
    }

    @Test
    fun shouldDecodeThrottlesTo200Millis() {
        val gate = QrFrameGate()
        assertTrue(gate.shouldDecode(1_000))
        assertFalse(gate.shouldDecode(1_100))
        assertTrue(gate.shouldDecode(1_200))
        assertFalse(gate.shouldDecode(1_300))
        assertTrue(gate.shouldDecode(1_400))
    }

    @Test
    fun acceptDeduplicatesSameContentForTwoSeconds() {
        val gate = QrFrameGate()
        assertTrue(gate.accept("a", 0))
        assertFalse(gate.accept("a", 1_999))
        assertTrue(gate.accept("a", 2_000))
        assertFalse(gate.accept("a", 2_001))
    }

    @Test
    fun differentContentIsAcceptedImmediately() {
        val gate = QrFrameGate()
        assertTrue(gate.accept("a", 0))
        assertTrue(gate.accept("b", 100))
        assertTrue(gate.accept("a", 200))
        assertFalse(gate.accept("a", 300))
    }

    @Test
    fun resetClearsThrottleAndDedupState() {
        val gate = QrFrameGate()
        gate.shouldDecode(1_000)
        assertTrue(gate.accept("a", 1_000))
        gate.reset()
        assertTrue(gate.shouldDecode(1_000))
        assertTrue(gate.accept("a", 1_000))
    }

    @Test
    fun customWindowsHonourTheirValues() {
        val gate = QrFrameGate(decodeIntervalMillis = 50, repeatWindowMillis = 500)
        assertTrue(gate.shouldDecode(0))
        assertFalse(gate.shouldDecode(49))
        assertTrue(gate.shouldDecode(50))
        assertTrue(gate.accept("x", 0))
        assertFalse(gate.accept("x", 499))
        assertTrue(gate.accept("x", 500))
    }

    @Test
    fun acceptDoesNotResetDecodeThrottle() {
        val gate = QrFrameGate()
        assertTrue(gate.shouldDecode(0))
        assertTrue(gate.accept("a", 0))
        assertFalse(gate.shouldDecode(199))
        assertTrue(gate.shouldDecode(200))
    }
}
