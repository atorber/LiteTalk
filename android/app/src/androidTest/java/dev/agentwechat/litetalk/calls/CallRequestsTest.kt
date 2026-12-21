package dev.agentwechat.litetalk.calls

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallRequestsTest {

    private fun envelope(kind: String, body: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject().put("kind", kind).apply(body)

    @Test
    fun phasesCoverWireValuesAndTerminalSet() {
        val wires = listOf(
            "connecting", "ringing", "ready", "ending", "ended", "not_submitted",
            "peer_busy", "peer_declined", "declined", "no_answer", "relay_unavailable", "unconfirmed",
        )
        assertEquals(wires.size, CallPhase.entries.size)
        wires.forEach { wire -> assertNotNull("missing " + wire, CallPhase.of(wire)) }
        assertTrue(CallPhase.of("ended")!!.terminal)
        assertFalse(CallPhase.of("ready")!!.terminal)
        assertTrue(CallPhase.of("unconfirmed")!!.terminal)
        assertEquals("unconfirmed", CallPhase.UNCONFIRMED.journalOutcome)
        assertEquals("settled", CallPhase.ENDED.journalOutcome)
    }

    @Test
    fun unknownPhaseIsRejected() {
        assertNull(CallRequests.voiceCall(envelope("voice_call").put("voiceCall", JSONObject().put("phase", "later"))))
    }

    @Test
    fun voiceCallParsesAllOptionalFields() {
        val reply = envelope("voice_call").put(
            "voiceCall",
            JSONObject()
                .put("id", "a".repeat(64))
                .put("phase", "ringing")
                .put("diagnostic", "CALL-FOREGROUND")
                .put(
                    "invitationSummary",
                    JSONObject().put("submitted", 2).put("rejected", 1).put("unknown", 0).put("verificationRequired", 0),
                )
                .put("inviteResult", JSONObject().put("id", "b".repeat(32)).put("status", "reported"))
                .put("roster", JSONObject().put("peerProgress", "joined"))
                .put("terminalReceipt", JSONObject().put("action", "exit").put("evidence", "confirmed"))
                .put("peerOutcome", "peer_declined"),
        )
        val receipt = CallRequests.voiceCall(reply)!!
        assertEquals("a".repeat(64), receipt.id)
        assertEquals(CallPhase.RINGING, receipt.phase)
        assertEquals("CALL-FOREGROUND", receipt.diagnostic)
        assertEquals(2, receipt.invitationSummary!!.getInt("submitted"))
        assertEquals("b".repeat(32), receipt.inviteResult!!.optString("id"))
        assertEquals("joined", receipt.roster!!.optString("peerProgress"))
        assertEquals(CallTerminalReceipt("exit", "confirmed"), receipt.terminalReceipt)
        assertEquals(CallPhase.PEER_DECLINED, receipt.peerOutcome)
    }

    @Test
    fun voiceCallRejectsForeignKind() {
        assertNull(CallRequests.voiceCall(envelope("voice_call_x").put("voiceCall", JSONObject().put("id", "a".repeat(64)).put("phase", "ready"))))
    }

    @Test
    fun declineReceiptParsesOutcome() {
        val reply = envelope("decline_call").put(
            "callDecline",
            JSONObject()
                .put("account", "own")
                .put("id", "c".repeat(64))
                .put("caller", "peer")
                .put("outcome", "declined")
                .put("video", false),
        )
        val receipt = CallRequests.declineReceipt(reply)!!
        assertEquals("declined", receipt.outcome)
        assertEquals("settled", receipt.journalOutcome)
        assertNotNull(receipt.title)
    }

    @Test
    fun errorKindExtractsBusy() {
        assertEquals("busy", CallRequests.errorKind(JSONObject().put("kind", "error").put("error", "busy")))
        assertNull(CallRequests.errorKind(JSONObject().put("kind", "page")))
    }

    @Test
    fun dialRequestShape() {
        val request = CallRequests.dial("own", "d".repeat(64), "peer", "peer", 100, true)
        assertEquals("dial_voice_call", request.optString("action"))
        assertEquals("own", request.optString("account"))
        assertEquals("peer", request.optString("peer"))
        assertEquals("peer", request.optString("confirmed_peer"))
        assertEquals(100L, request.getLong("created_at"))
        assertTrue(request.getBoolean("video"))
    }

    @Test
    fun answerRequestShape() {
        val request = CallRequests.answer("own", "e".repeat(64), "caller", false)
        assertEquals("answer_call", request.optString("action"))
        assertEquals("caller", request.optString("caller"))
        assertFalse(request.getBoolean("video"))
    }

    @Test
    fun declineRequestShape() {
        val request = CallRequests.decline("own", "f".repeat(64), "caller", true)
        assertEquals("decline_call", request.optString("action"))
        assertEquals("f".repeat(64), request.optString("id"))
        assertTrue(request.getBoolean("video"))
    }

    @Test
    fun conferenceShapes() {
        val create = CallRequests.createConference("own", "1".repeat(64), "room@chatroom", listOf("a", "b"), 200, false)
        assertEquals("create_conference", create.optString("action"))
        val invite = CallRequests.inviteMembers("own", "2".repeat(64), "3".repeat(64), "room@chatroom", listOf("c"), 300)
        assertEquals("invite_conference_members", invite.optString("action"))
        assertEquals("3".repeat(64), invite.optString("call_id"))
        val join = CallRequests.joinConference("own", "4".repeat(64), "room@chatroom", "caller", true)
        assertEquals("join_conference", join.optString("action"))
    }

    @Test
    fun stateAndEndOnlyCarryId() {
        val state = CallRequests.state("5".repeat(64))
        assertEquals("voice_call_state", state.optString("action"))
        assertEquals("5".repeat(64), state.optString("id"))
        val end = CallRequests.end("6".repeat(64))
        assertEquals("end_voice_call", end.optString("action"))
        assertEquals(2, end.length())
    }

    @Test
    fun callIdsAre64Hex() {
        val id = CallRequests.newCallId()
        assertTrue(CallRequests.validCallId(id))
        assertFalse(CallRequests.validCallId("short"))
        assertFalse(CallRequests.validCallId("Z".repeat(64)))
    }

    @Test
    fun invitationSummaryText() {
        val text = CallRequests.invitationSummaryText(
            JSONObject().put("submitted", 2).put("rejected", 1).put("unknown", 1).put("verificationRequired", false),
        )
        assertNotNull(text)
        val verified = CallRequests.invitationSummaryText(
            JSONObject().put("submitted", 1).put("rejected", 0).put("unknown", 0).put("verificationRequired", true),
        )
        assertTrue(verified!!.contains("验证"))
    }

    @Test
    fun terminalReceiptTitlesCoverNineCombinations() {
        val combos = listOf(
            "cancel" to "confirmed",
            "cancel" to "not_submitted",
            "cancel" to "unconfirmed",
            "exit" to "confirmed",
            "exit" to "not_submitted",
            "exit" to "unconfirmed",
            "reject" to "confirmed",
            "reject" to "not_submitted",
            "reject" to "unconfirmed",
        )
        combos.forEach { (action, evidence) ->
            assertNotNull(CallTerminalReceipt(action, evidence).title)
        }
        assertFalse(CallTerminalReceipt("end", "confirmed").valid)
        assertTrue(CallTerminalReceipt("end", "requested").valid)
        assertNull(CallTerminalReceipt.parse(JSONObject().put("action", "end").put("evidence", "requested")))
    }
}