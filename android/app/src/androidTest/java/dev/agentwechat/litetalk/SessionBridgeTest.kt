package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.native.XmNative
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** DNS-only session checks: never request a QR, authenticate, or send messages. */
@RunWith(AndroidJUnit4::class)
class SessionBridgeTest {
    @Test fun malformedProfileAndInstallationAreRejected() {
        assertEquals(0L, XmNative.sessionNewDiscovery(byteArrayOf(1), ByteArray(16)))
        assertEquals(0L, XmNative.sessionNewDiscovery(ByteArray(1), ByteArray(15)))
        assertEquals(0L, XmNative.sessionNewDirectRoute(byteArrayOf(1), byteArrayOf(1), ByteArray(16)))
        assertEquals(0L, XmNative.sessionNewDirectRoute(ByteArray(0), byteArrayOf(1), ByteArray(16)))
        assertEquals(0L, XmNative.sessionNewDirectRoute(byteArrayOf(1), byteArrayOf(1), ByteArray(15)))
        assertNull(XmNative.sessionCall(0, "{}".toByteArray()))
        XmNative.sessionCancel(0)
        XmNative.sessionFree(0)
    }

    @Test fun discoveryCallsSerializeAndCloseIsIdempotent() = runBlocking {
        val session = RustSession.discover(ByteArray(16) { 0x6A })
        try {
            coroutineScope {
                val replies = (1..8).map {
                    async { session.call(JSONObject().put("action", "invalid_test_action")) }
                }
                for (reply in replies) {
                    assertEquals("error", reply.await().getString("kind"))
                    assertEquals("invalid_request", reply.await().getString("error"))
                }
            }
        } finally {
            session.close()
            session.close()
        }
        try {
            session.call(JSONObject().put("action", "poll"))
            fail("A closed session must reject calls")
        } catch (expected: IllegalStateException) {
            assertEquals("Session closed", expected.message)
        }
    }
}
