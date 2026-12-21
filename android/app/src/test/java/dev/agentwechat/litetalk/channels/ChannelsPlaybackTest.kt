package dev.agentwechat.litetalk.channels

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelsPlaybackTest {
    private val digest = "a".repeat(64)

    @Test
    fun sourceAcceptsAWellFormedChannelsLink() {
        val source = ChannelsPlayback.source("123@chatroom", "server-1", "cGFja2V0")
        assertNotNull(source)
        assertEquals("123@chatroom", source!!.threadId)
        assertEquals("server-1", source.serverId)
        assertEquals("cGFja2V0", source.packet)
    }

    @Test
    fun sourceRejectsLocalServerIdsAndInvalidPackets() {
        assertFalse(ChannelsPlayback.validServerId("local-4"))
        assertFalse(ChannelsPlayback.validServerId("  "))
        assertTrue(ChannelsPlayback.validServerId("server-1"))
        assertNull(ChannelsPlayback.source("t", "local-4", "cGFja2V0"))
        assertNull(ChannelsPlayback.source("", "server-1", "cGFja2V0"))
        assertNull(ChannelsPlayback.source("t", "server-1", "   "))
        assertNull(ChannelsPlayback.source("t", "server-1", "a".repeat(ChannelsPlayback.MAX_PACKET_BASE64 + 1)))
    }

    @Test
    fun controlCarriesThreadServerIdAndPacketOnly() {
        val json = JSONObject(String(ChannelsPlayback.control(ChannelsPlayback.Source("t", "s", "cA==")), Charsets.UTF_8))
        assertEquals(setOf("thread", "server_id", "packet"), json.keys().asSequence().toSet())
        assertEquals("t", json.getString("thread"))
        assertEquals("s", json.getString("server_id"))
        assertEquals("cA==", json.getString("packet"))
    }

    @Test
    fun sourceForRowReadsTheChannelsPacketFromAttachedLink() {
        val payload = JSONObject().put("attachedLink", JSONObject().put("kind", "channels").put("channelsPacket", "cGFja2V0")).toString()
        val source = ChannelsPlayback.sourceForRow(payload, "t", "s")
        assertNotNull(source)
        assertEquals("cGFja2V0", source!!.packet)
        assertTrue(ChannelsPlayback.hasPlayableLink(payload))

        val other = JSONObject().put("attachedLink", JSONObject().put("kind", "video").put("channelsPacket", "cGFja2V0")).toString()
        assertNull(ChannelsPlayback.sourceForRow(other, "t", "s"))
        assertFalse(ChannelsPlayback.hasPlayableLink(other))

        val empty = JSONObject().put("attachedLink", JSONObject().put("kind", "channels")).toString()
        assertNull(ChannelsPlayback.sourceForRow(empty, "t", "s"))
        assertFalse(ChannelsPlayback.hasPlayableLink(empty))
        assertFalse(ChannelsPlayback.hasPlayableLink("not json"))
    }

    @Test
    fun receiptAcceptsOnlyVerifiedFilesWithAValidDigest() {
        val valid = JSONObject().put("kind", "verifiedFile")
            .put("verifiedFile", JSONObject().put("byteCount", 4096).put("sha256", digest))
        assertEquals(4096L, ChannelsPlayback.receipt(valid.toString().toByteArray())!!.byteCount)

        val wrongKind = JSONObject().put("kind", "error")
        assertNull(ChannelsPlayback.receipt(wrongKind.toString().toByteArray()))
        val badDigest = JSONObject().put("kind", "verifiedFile")
            .put("verifiedFile", JSONObject().put("byteCount", 1).put("sha256", "zz"))
        assertNull(ChannelsPlayback.receipt(badDigest.toString().toByteArray()))
        val zero = JSONObject().put("kind", "verifiedFile")
            .put("verifiedFile", JSONObject().put("byteCount", 0).put("sha256", digest))
        assertNull(ChannelsPlayback.receipt(zero.toString().toByteArray()))
        val tooBig = JSONObject().put("kind", "verifiedFile")
            .put("verifiedFile", JSONObject().put("byteCount", ChannelsPlayback.MAX_BYTES + 1).put("sha256", digest))
        assertNull(ChannelsPlayback.receipt(tooBig.toString().toByteArray()))
        assertNull(ChannelsPlayback.receipt("nope".toByteArray()))
    }

    @Test
    fun errorCodeReadsTheErrorEnvelopeAndFallsBack() {
        assertEquals("cancelled", ChannelsPlayback.errorCode(JSONObject().put("kind", "error").put("error", "cancelled").toString().toByteArray()))
        assertEquals("error", ChannelsPlayback.errorCode(JSONObject().put("kind", "error").toString().toByteArray()))
        assertEquals("invalid_receipt", ChannelsPlayback.errorCode("{".toByteArray()))
    }

    @Test
    fun failureMessagesAreLocalisedAndNonEmpty() {
        for (code in listOf("cancelled", "busy", "invalid_state", "invalid_request", "expired", "unknown")) {
            assertTrue(ChannelsPlayback.messageFor(code).isNotBlank())
        }
        assertEquals("视频下载已取消", ChannelsPlayback.messageFor("cancelled"))
        assertEquals("暂时无法下载视频", ChannelsPlayback.messageFor("whatever"))
    }
}