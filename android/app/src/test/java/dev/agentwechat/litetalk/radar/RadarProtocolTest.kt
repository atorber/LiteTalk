package dev.agentwechat.litetalk.radar

import dev.agentwechat.litetalk.contacts.FriendRequestOutcome
import dev.agentwechat.litetalk.contacts.FriendRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 雷达加朋友：mobile_feature 信封、回执解析、状态机与好友申请流程的宿主单测。 */
class RadarProtocolTest {
    private fun memberJson(
        username: String,
        encodeUsername: String = "",
        nickname: String = "",
        distance: Long = 0,
        smallImgUrl: String = "",
        antispamTicket: String = "",
    ): JSONObject = JSONObject()
        .put("username", username)
        .put("encodeUsername", encodeUsername)
        .put("nickname", nickname)
        .put("distance", distance)
        .put("smallImgUrl", smallImgUrl)
        .put("antispamTicket", antispamTicket)

    private fun searchReply(
        ok: Boolean = true,
        ticket: String? = "ticket-1",
        opCode: Int = 1,
        detail: String? = null,
        members: List<JSONObject> = emptyList(),
        payloadOk: Boolean = true,
    ): JSONObject {
        val radar = JSONObject().put("ok", ok).put("opCode", opCode)
        if (ticket != null) radar.put("ticket", ticket)
        if (detail != null) radar.put("detail", detail)
        val array = JSONArray()
        members.forEach { array.put(it) }
        radar.put("members", array)
        return JSONObject().put("kind", "mobileFeature").put(
            "mobileFeature",
            JSONObject().put("ok", payloadOk).put("radarSearch", radar),
        )
    }

    private fun keysOf(value: JSONObject): Set<String> {
        val result = HashSet<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) result.add(iterator.next())
        return result
    }

    private fun member(
        username: String = "wxid_target",
        encodeUsername: String = "",
        nickname: String = "Alice",
        distance: Long = 321,
    ): RadarMember = RadarMember(
        username = username,
        distance = distance,
        nickname = nickname,
        smallImgUrl = "https://img.example/a.jpg",
        encodeUsername = encodeUsername,
        antispamTicket = "ticket-abc",
    )

    // ---- 请求 ----

    @Test
    fun scanRequestUsesMobileFeatureEnvelopeWithExactFields() {
        val coordinates = RadarCoordinates(longitude = 116.397f, latitude = 39.908f)
        val request = RadarRequests.scan(coordinates)

        assertEquals(setOf("action", "feature", "params"), keysOf(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("radar_search_action", request.getString("feature"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("op_code", "longitude", "latitude", "precision"), keysOf(params))
        assertEquals(1, params.getInt("op_code"))
        assertEquals(50, params.getInt("precision"))
        assertEquals(116.397f.toDouble(), params.getDouble("longitude"), 0.0001)
        assertEquals(39.908f.toDouble(), params.getDouble("latitude"), 0.0001)
    }

    @Test
    fun stopRequestSendsOpCodeTwoAndPrecisionMayBeOmitted() {
        val coordinates = RadarCoordinates(longitude = -122.4f, latitude = 37.8f)
        val stop = RadarRequests.stop(coordinates)
        assertEquals("mobile_feature", stop.getString("action"))
        assertEquals("radar_search_action", stop.getString("feature"))
        assertEquals(2, stop.getJSONObject("params").getInt("op_code"))
        assertEquals(-122.4f.toDouble(), stop.getJSONObject("params").getDouble("longitude"), 0.0001)

        val withoutPrecision = RadarRequests.search(2, 1f, 2f, precision = null)
        assertEquals(setOf("op_code", "longitude", "latitude"), keysOf(withoutPrecision.getJSONObject("params")))
    }

    @Test
    fun coordinatesRequireFiniteLongitudeAndLatitudeInRange() {
        val valid = parseRadarCoordinates(" 116.4 ", " -39.9 ")
        assertNotNull(valid)
        assertEquals(116.4f, valid!!.longitude, 0.0001f)
        assertEquals(-39.9f, valid.latitude, 0.0001f)
        assertNotNull(parseRadarCoordinates("180", "-90"))
        assertNull(parseRadarCoordinates("180.001", "0"))
        assertNull(parseRadarCoordinates("0", "90.001"))
        assertNull(parseRadarCoordinates("abc", "30"))
        assertNull(parseRadarCoordinates("30", ""))
        assertNull(parseRadarCoordinates("NaN", "30"))
        assertNull(parseRadarCoordinates("Infinity", "30"))
        assertFalse(RadarCoordinates(Float.NaN, 0f).isValid)
    }

    // ---- 回执 ----

    @Test
    fun searchReplyParsesMembersAndSkipsUnusableEntries() {
        val reply = searchReply(
            ticket = "tk",
            opCode = 1,
            members = listOf(
                memberJson("wxid_a", "enc_a", "Alice", 120, "http://img/a", "anti_a"),
                memberJson("", "enc_b", "", 7),
                memberJson("", ""),
            ),
        )
        val parsed = RadarResponses.search(reply)
        assertTrue(parsed is RadarCallResult.Ok)
        val value = (parsed as RadarCallResult.Ok).value
        assertTrue(value.ok)
        assertEquals("tk", value.ticket)
        assertEquals(1, value.opCode)
        assertNull(value.detail)
        assertEquals(2, value.members.size)

        val first = value.members[0]
        assertEquals("wxid_a", first.targetKey)
        assertEquals("Alice", first.displayName)
        assertEquals(120L, first.distance)
        assertEquals("http://img/a", first.smallImgUrl)
        assertEquals("anti_a", first.antispamTicket)
        assertEquals("enc_a", first.encodeUsername)

        val second = value.members[1]
        assertEquals("enc_b", second.targetKey)
        assertEquals("enc_b", second.displayName)
    }

    @Test
    fun searchFailureAndMalformedRepliesAreClassified() {
        val error = JSONObject().put("kind", "error").put("error", "busy")
        assertEquals(RadarCallResult.Failure("busy"), RadarResponses.search(error))
        val omittedCode = JSONObject().put("kind", "error").put("error", " ")
        assertEquals(RadarCallResult.Failure("unknown_error"), RadarResponses.search(omittedCode))

        val wrongKind = JSONObject().put("kind", "directory")
        assertEquals(RadarCallResult.Failure("unexpected_kind"), RadarResponses.search(wrongKind))

        val noPayload = JSONObject().put("kind", "mobileFeature")
        assertEquals(RadarCallResult.Failure("malformed_reply"), RadarResponses.search(noPayload))

        val noRadar = JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", true))
        assertEquals(RadarCallResult.Failure("malformed_reply"), RadarResponses.search(noRadar))

        val noOk = JSONObject().put("kind", "mobileFeature").put(
            "mobileFeature",
            JSONObject().put("ok", true).put("radarSearch", JSONObject().put("opCode", 1)),
        )
        assertTrue(RadarResponses.search(noOk) is RadarCallResult.Ok)

        val notOk = searchReply(ok = false, detail = "频率过快")
        val parsed = (RadarResponses.search(notOk) as RadarCallResult.Ok).value
        assertFalse(parsed.ok)
        assertEquals("频率过快", parsed.detail)
    }

    @Test
    fun radarTextTreatsNullAndBlankAsMissingButKeepsText() {
        val json = JSONObject()
            .put("nullValue", JSONObject.NULL)
            .put("blank", "   ")
            .put("text", " value ")
            .put("number", 3)
        assertNull(json.radarText("nullValue"))
        assertNull(json.radarText("blank"))
        assertNull(json.radarText("missing"))
        assertNull(json.radarText("number"))
        assertEquals(" value ", json.radarText("text"))
    }

    @Test
    fun errorTextMapsKnownAndUnknownCodesWithoutLeakingBlanks() {
        assertEquals("操作没有完成，请稍后重试。", RadarErrorText.message(null))
        assertEquals("操作没有完成，请稍后重试。", RadarErrorText.message("  "))
        val known = setOf("cancelled", "invalid_state", "terminal", "disconnected")
        assertEquals(RadarErrorText.message("cancelled"), RadarErrorText.message("terminal"))
        assertTrue(known.all { RadarErrorText.message(it) == RadarErrorText.message("invalid_state") })
        assertEquals(RadarErrorText.message("busy"), RadarErrorText.message("transport_unavailable"))
        assertEquals(RadarErrorText.message("not_approved"), RadarErrorText.message("approval_required"))
        assertEquals(RadarErrorText.message("invalid_page"), RadarErrorText.message("malformed_reply"))
        assertEquals(RadarErrorText.message("invalid_page"), RadarErrorText.message("unexpected_kind"))
        assertEquals(RadarErrorText.message("invalid_page"), RadarErrorText.message("invalid_request"))
        assertTrue(RadarErrorText.message("ratelimit").contains("ratelimit"))
    }

    @Test
    fun distanceTextEmbedsDistance() {
        assertTrue(radarDistanceText(42).contains("42"))
    }

    // ---- 状态 ----

    @Test
    fun scanStartedIsIdempotentAndScanSucceededClearsErrorAndFiltersSelf() {
        val started = RadarFriendsState(searching = false)
        assertTrue(started.scanStarted().searching)
        assertEquals(started.scanStarted(), started.scanStarted().scanStarted())

        val reply = RadarSearchReply(
            ok = true,
            ticket = "tk",
            opCode = 1,
            members = listOf(
                member(username = "WXID_ME", nickname = "Me"),
                member(username = "wxid_other", nickname = "Other"),
            ),
            detail = null,
        )
        val next = started.scanStarted().scanFailed("old detail").scanSucceeded(reply, "wxid_me")
        assertFalse(next.searching)
        assertNull(next.errorMessage)
        assertTrue(next.didStartRadar)
        assertEquals(listOf("wxid_other"), next.members.map { it.username })
    }

    @Test
    fun scanSucceededWithNotOkUsesDetailOrFallbackAndDoesNotMarkStarted() {
        val reply = RadarSearchReply(ok = false, ticket = null, opCode = 1, members = emptyList(), detail = " 频率过快 ")
        val failed = RadarFriendsState(searching = true).scanSucceeded(reply, "wxid_me")
        assertFalse(failed.searching)
        assertFalse(failed.didStartRadar)
        assertEquals(" 频率过快 ", failed.errorMessage)

        val withoutDetail = reply.copy(detail = null)
        val fallback = RadarFriendsState(searching = true).scanSucceeded(withoutDetail, "wxid_me")
        assertNotNull(fallback.errorMessage)
        assertTrue(fallback.errorMessage!!.isNotBlank())
    }

    @Test
    fun stopDecisionSendsOnlyOnceAfterASuccessfulStart() {
        val neverStarted = RadarFriendsState(searching = true)
        val first = neverStarted.stopDecision()
        assertFalse(first.sendStop)
        assertFalse(first.state.searching)

        val started = RadarFriendsState(searching = true, didStartRadar = true)
        val decision = started.stopDecision()
        assertTrue(decision.sendStop)
        assertFalse(decision.state.didStartRadar)
        assertFalse(decision.state.searching)
        val second = decision.state.stopDecision()
        assertFalse(second.sendStop)
    }

    @Test
    fun scanAbortedAndScanFailedOnlyResetTheSearchFlag() {
        val state = RadarFriendsState(searching = true, errorMessage = "old", didStartRadar = true)
        assertEquals(state.copy(searching = false), state.scanAborted())
        assertEquals(state.copy(searching = false, errorMessage = "new"), state.scanFailed("new"))
        assertEquals(state, state.scanAborted().scanStarted())
    }

    @Test
    fun applyAddOutcomeStoresNoticeAndRequestedKeyOnlyForRequested() {
        val state = RadarFriendsState()
        val requested = state.applyAddOutcome(RadarAddFriendOutcome.Requested("wxid_a", "Alice：已发送"))
        assertEquals(setOf("wxid_a"), requested.requestedPeers)
        assertEquals("Alice：已发送", requested.statusNotice)
        val failed = requested.applyAddOutcome(RadarAddFriendOutcome.Failed("未发送"))
        assertEquals(setOf("wxid_a"), failed.requestedPeers)
        assertEquals("未发送", failed.statusNotice)
    }

    // ---- 流程 ----

    private fun discovery(query: String, peer: String, reference: String?): JSONObject {
        val discovery = JSONObject().put("query", query).put("peer", peer).put("validForSeconds", 300)
        if (reference != null) discovery.put("reference", reference)
        return JSONObject().put("kind", "discovery").put("discovery", discovery)
    }

    @Test
    fun addFriendDiscoversByUsernameThenSendsTheRequest() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            calls.add(JSONObject(request.toString()))
            when (request.getString("action")) {
                "discover_friend" -> discovery(request.getString("query"), "wxid_target", "reference-1")
                "send_friend_request" -> JSONObject().put("kind", "added")
                else -> error("unexpected action")
            }
        }
        val target = member(username = "wxid_target", nickname = "Alice")
        val outcome = RadarFriendsFlow.addFriend("wxid_me", target, "你好", call, newOperation = { "op-fixed" })

        assertTrue(outcome is RadarAddFriendOutcome.Requested)
        outcome as RadarAddFriendOutcome.Requested
        assertEquals("wxid_target", outcome.targetKey)
        assertEquals("Alice：" + FriendRequestOutcome.ADDED.title, outcome.notice)
        assertEquals(2, calls.size)
        assertEquals("discover_friend", calls[0].getString("action"))
        assertEquals("wxid_target", calls[0].getString("query"))
        assertEquals(setOf("action", "query"), keysOf(calls[0]))

        val send = calls[1]
        assertEquals("send_friend_request", send.getString("action"))
        val intent = send.getJSONObject("intent")
        assertEquals("wxid_me", intent.getString("account"))
        assertEquals("wxid_target", intent.getString("peer"))
        assertEquals("reference-1", intent.getString("reference"))
        assertEquals("op-fixed", intent.getString("operation"))
        assertEquals("你好", intent.getString("greeting"))
        assertFalse(intent.has("privacy"))

        val state = RadarFriendsState().applyAddOutcome(outcome)
        assertTrue("wxid_target" in state.requestedPeers)
        assertEquals(outcome.notice, state.statusNotice)
    }

    @Test
    fun addFriendFallsBackToEncodedUsernameAfterDiscoveryFailure() = runBlocking {
        val calls = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            calls.add(JSONObject(request.toString()))
            when (request.getString("action")) {
                "discover_friend" ->
                    if (request.getString("query") == "wxid_a") JSONObject().put("kind", "error").put("error", "busy")
                    else discovery(request.getString("query"), "wxid_b", "reference-b")
                "send_friend_request" -> JSONObject().put("kind", "accepted")
                else -> error("unexpected action")
            }
        }
        val target = member(username = "wxid_a", encodeUsername = "enc_b", nickname = "Bob")
        val outcome = RadarFriendsFlow.addFriend("wxid_me", target, "hi", call, newOperation = { "op-1" })

        assertTrue(outcome is RadarAddFriendOutcome.Requested)
        assertEquals(listOf("discover_friend", "discover_friend", "send_friend_request"), calls.map { it.getString("action") })
        assertEquals("wxid_a", calls[0].getString("query"))
        assertEquals("enc_b", calls[1].getString("query"))
        assertEquals("wxid_b", calls[2].getJSONObject("intent").getString("peer"))
        assertEquals("wxid_a", (outcome as RadarAddFriendOutcome.Requested).targetKey)
    }

    @Test
    fun addFriendRejectsInvalidGreetingBeforeCalling() = runBlocking {
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = { calls++; error("should not be called") }
        val greeting = "bad\u0001text"
        val outcome = RadarFriendsFlow.addFriend("wxid_me", member(), greeting, call)
        assertTrue(outcome is RadarAddFriendOutcome.Failed)
        assertEquals(FriendRequests.greetingProblem(greeting), (outcome as RadarAddFriendOutcome.Failed).notice)
        assertEquals(0, calls)
    }

    @Test
    fun addFriendReportsPrivacyFailureWhenCandidateHasNoReference() = runBlocking {
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = {
            calls++
            discovery("wxid_target", "wxid_target", null)
        }
        val outcome = RadarFriendsFlow.addFriend("wxid_me", member(username = "wxid_target", nickname = ""), "hi", call)
        assertTrue(outcome is RadarAddFriendOutcome.Failed)
        assertTrue((outcome as RadarAddFriendOutcome.Failed).notice.isNotBlank())
        assertEquals(1, calls)
    }

    @Test
    fun addFriendFailsWithoutAnyQueryWhenMemberHasNoUsableIdentity() = runBlocking {
        var calls = 0
        val outcome = RadarFriendsFlow.addFriend(
            "wxid_me",
            member(username = "bad name", encodeUsername = "bad/id", nickname = ""),
            "hi",
            { calls++; error("should not be called") },
        )
        assertTrue(outcome is RadarAddFriendOutcome.Failed)
        assertTrue((outcome as RadarAddFriendOutcome.Failed).notice.isNotBlank())
        assertEquals(0, calls)
    }

    @Test
    fun addFriendTreatsRejectedOutcomeAsFailure() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { request ->
            when (request.getString("action")) {
                "discover_friend" -> discovery("wxid_target", "wxid_target", "ref-1")
                "send_friend_request" -> JSONObject().put("kind", "rejected")
                else -> error("unexpected action")
            }
        }
        val outcome = RadarFriendsFlow.addFriend("wxid_me", member(username = "wxid_target"), "hi", call)
        assertTrue(outcome is RadarAddFriendOutcome.Failed)
        assertEquals(FriendRequestOutcome.REJECTED.title, (outcome as RadarAddFriendOutcome.Failed).notice)
    }

    @Test
    fun addFriendMapsTransportExceptionsToFailedNotice() = runBlocking {
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = {
            calls++
            throw IllegalStateException("offline")
        }
        val outcome = RadarFriendsFlow.addFriend("wxid_me", member(username = "wxid_target", encodeUsername = ""), "hi", call)
        assertTrue(outcome is RadarAddFriendOutcome.Failed)
        assertTrue((outcome as RadarAddFriendOutcome.Failed).notice.contains("offline"))
        assertEquals(1, calls)
    }

    @Test
    fun addFriendRethrowsCancellation() = runBlocking {
        val call: suspend (JSONObject) -> JSONObject = { throw CancellationException("cancelled") }
        try {
            RadarFriendsFlow.addFriend("wxid_me", member(username = "wxid_target"), "hi", call)
            fail("expected cancellation")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }
}
