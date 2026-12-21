package dev.agentwechat.litetalk.location

import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocationStateTest {
    private fun envelope(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun errorEnvelope(error: String): JSONObject =
        JSONObject().put("kind", "error").put("error", error)

    private fun enterEnvelope(id: String): JSONObject =
        envelope(JSONObject().put("trackRoomId", id))

    private fun stateEnvelope(
        count: Int = 2,
        secs: Int = 5,
        participants: JSONArray = JSONArray()
            .put(
                JSONObject()
                    .put("username", "alice")
                    .put("latitude", 31.2)
                    .put("longitude", 121.4)
                    .put("heading", 90.0),
            ),
    ): JSONObject = envelope(
        JSONObject().put(
            "trackRoomState",
            JSONObject()
                .put("trackRoomId", "room-1")
                .put("onlineUserCount", count)
                .put("refreshIntervalSecs", secs)
                .put("participants", participants),
        ),
    )

    private val poi = PoiItem("咖啡馆", "南京西路 1 号", 31.2310, 121.4740, "p1")

    // ---- LocationPoint / 模型 ----

    @Test
    fun locationPointValidatesAndFormatsLikeIos() {
        assertEquals("31.23040, 121.47370", LocationPoint.DEFAULT.label())
        assertEquals(LocationPoint.DEFAULT, LocationPoint.parse(" 31.2304 ", "121.4737"))
        assertNull(LocationPoint.parse("abc", "1"))
        assertNull(LocationPoint.parse("91", "0"))
        assertNull(LocationPoint.parse("0", "-181"))
        assertNull(LocationPoint.parse("NaN", "0"))
        assertFalse(LocationPoint(Double.POSITIVE_INFINITY, 0.0).isValid)
        assertTrue(LocationPoint(-90.0, 180.0).isValid)
        assertTrue(LocationPoint(90.0, -180.0).isValid)
    }

    @Test
    fun centerSelectionUsesIosLabelAndNoPoiId() {
        val selection = centerLocationSelection(LocationPoint.DEFAULT)
        assertEquals(tr("当前地图中心位置"), selection.name)
        assertEquals("31.23040, 121.47370", selection.address)
        assertEquals(LocationPoint.DEFAULT, selection.point)
        assertNull(selection.poiId)
        assertTrue(selection.isCenter)
    }

    // ---- LocationPickerState ----

    @Test
    fun pickerInitialStateCannotSendAndHasDefaultCenter() {
        val state = LocationPickerState()
        assertEquals(LocationPoint.DEFAULT, state.center)
        assertNull(state.selected)
        assertFalse(state.canSend)
        assertFalse(state.centerSelected)
        assertFalse(state.searching)
        assertTrue(state.pois.isEmpty())
    }

    @Test
    fun pickerSearchFlowSelectsFirstPoiWhenNothingWasSelected() {
        val started = LocationPickerState().withQuery("咖啡").startSearch()
        assertEquals("咖啡", started.query)
        assertTrue(started.searching)

        val success = started.searchSucceeded(listOf(poi))
        assertFalse(success.searching)
        assertEquals(listOf(poi), success.pois)
        assertEquals(poi.toSelection(), success.selected)
        assertTrue(success.canSend)
        assertFalse(success.centerSelected)
        assertTrue(success.isPoiSelected(poi))
    }

    @Test
    fun pickerSearchKeepsExistingSelection() {
        val center = LocationPickerState().moveCenter(LocationPoint(30.0, 120.0))
        val after = center.searchSucceeded(listOf(poi))
        assertEquals(center.selected, after.selected)
        assertTrue(after.centerSelected)
        assertFalse(after.isPoiSelected(poi))

        val empty = LocationPickerState().startSearch().searchSucceeded(emptyList())
        assertNull(empty.selected)
        assertFalse(empty.canSend)
    }

    @Test
    fun pickerSearchFailureClearsPoisAndShowsError() {
        val state = LocationPickerState().withQuery("x").startSearch().searchFailed("搜索失败")
        assertFalse(state.searching)
        assertTrue(state.pois.isEmpty())
        assertEquals("搜索失败", state.error)
    }

    @Test
    fun pickerMoveCenterSelectsCenterAndRejectsInvalidPoint() {
        val point = LocationPoint(30.0, 120.0)
        val moved = LocationPickerState().copy(error = "旧错误").moveCenter(point)
        assertEquals(point, moved.center)
        assertTrue(moved.centerSelected)
        assertTrue(moved.selected!!.isCenter)
        assertNull(moved.selected!!.poiId)
        assertEquals(tr("当前地图中心位置"), moved.selected!!.name)
        assertEquals(point.label(), moved.selected!!.address)
        assertNull(moved.error)

        val bad = LocationPickerState()
        assertSame(bad, bad.moveCenter(LocationPoint(91.0, 0.0)))
    }

    @Test
    fun pickerSelectCenterAndPoiSyncMapCenter() {
        val state = LocationPickerState().selectPoi(poi)
        assertEquals(poi.point, state.center)
        assertEquals("p1", state.selected!!.poiId)
        assertFalse(state.selected!!.isCenter)
        assertTrue(state.isPoiSelected(poi))
        assertFalse(state.centerSelected)

        val centered = state.selectCenter()
        assertTrue(centered.centerSelected)
        assertEquals(poi.point, centered.center)
        assertFalse(centered.isPoiSelected(poi))
    }

    @Test
    fun pickerIsPoiSelectedComparesPoiIdWhenPresentElseNameAndPoint() {
        val byId = LocationPickerState().selectPoi(poi)
        assertTrue(byId.isPoiSelected(PoiItem("别的名字", "别的地址", 1.0, 2.0, "p1")))
        assertFalse(byId.isPoiSelected(PoiItem("咖啡馆", "南京西路 1 号", 31.2310, 121.4740, "p2")))

        val noId = PoiItem("同名", "同地址", 31.2, 121.4, null)
        val selected = LocationPickerState().selectPoi(noId)
        assertTrue(selected.isPoiSelected(PoiItem("同名", "同地址", 31.2, 121.4, null)))
        assertFalse(selected.isPoiSelected(PoiItem("同名", "同地址", 31.3, 121.4, null)))

        val invalidState = LocationPickerState()
        assertSame(invalidState, invalidState.selectPoi(PoiItem("x", "y", 999.0, 0.0)))
    }

    @Test
    fun pickerSendingTransitions() {
        val selected = LocationPickerState().selectPoi(poi)
        val sending = selected.sendingStarted()
        assertTrue(sending.sending)
        assertFalse(sending.canSend)
        assertNull(sending.error)

        val accepted = sending.sendAccepted()
        assertFalse(accepted.sending)
        assertNull(accepted.error)
        assertTrue(accepted.canSend)

        val rejected = sending.sendRejected()
        assertFalse(rejected.sending)
        assertEquals(tr("微信未接受该位置消息"), rejected.error)
        assertEquals("失败", sending.sendFailed("失败").error)
    }

    // ---- TrackRoomSessionState ----

    @Test
    fun trackRoomStateInitialAndTransitions() {
        val idle = TrackRoomSessionState()
        assertEquals(TrackRoomPhase.Idle, idle.phase)
        assertFalse(idle.isSharing)
        assertEquals(1, idle.nextRefreshType)
        assertEquals(5000L, idle.refreshIntervalMillis)
        assertEquals(0, idle.onlineUserCount)
        assertTrue(idle.participants.isEmpty())

        val entering = idle.entering()
        assertEquals(TrackRoomPhase.Entering, entering.phase)
        assertEquals(1, entering.nextRefreshType)

        val entered = entering.entered("room-1")
        assertEquals(TrackRoomPhase.Sharing, entered.phase)
        assertEquals("room-1", entered.roomId)
        assertTrue(entered.isSharing)
        assertNull(entered.error)

        val failedEnter = entering.enterFailed("房间不存在")
        assertEquals(TrackRoomPhase.Failed, failedEnter.phase)
        assertEquals("房间不存在", failedEnter.error)
        assertFalse(failedEnter.isSharing)
    }

    @Test
    fun trackRoomRefreshAppliedUpdatesCountAndNextRefreshType() {
        val entered = TrackRoomSessionState().entering().entered("room-1")
        val room = TrackRoomState(
            trackRoomId = "room-1",
            onlineUserCount = 4,
            refreshIntervalSecs = 7,
            participants = listOf(TrackParticipant("alice", 31.2, 121.4, 90.0)),
        )
        val applied = entered.refreshApplied(room)
        assertTrue(applied.isSharing)
        assertEquals(4, applied.onlineUserCount)
        assertEquals(1, applied.participants.size)
        assertEquals(1, applied.refreshCount)
        assertEquals(0, applied.nextRefreshType)
        assertEquals(7000L, applied.refreshIntervalMillis)
        assertNull(applied.error)

        val failed = applied.refreshFailed("网络连接中断，请重试")
        assertEquals("网络连接中断，请重试", failed.error)
        assertEquals(2, failed.refreshCount)
        assertEquals(TrackRoomPhase.Sharing, failed.phase)
        assertEquals(0, failed.nextRefreshType)
    }

    @Test
    fun trackRoomRefreshIntervalClampsToThreeThroughFifteenSeconds() {
        val entered = TrackRoomSessionState().entering().entered("room-1")
        fun room(secs: Int) = TrackRoomState("room-1", 0, secs, emptyList())
        assertEquals(3000L, entered.refreshApplied(room(0)).refreshIntervalMillis)
        assertEquals(3000L, entered.refreshApplied(room(2)).refreshIntervalMillis)
        assertEquals(8000L, entered.refreshApplied(room(8)).refreshIntervalMillis)
        assertEquals(15000L, entered.refreshApplied(room(99)).refreshIntervalMillis)
    }

    @Test
    fun trackRoomDisplayNameShowsMeForOwnAccount() {
        assertEquals(tr("我"), trackRoomDisplayName("me", "me"))
        assertEquals("alice", trackRoomDisplayName("alice", "me"))
    }

    // ---- runTrackRoomSession ----

    @Test
    fun runTrackRoomSessionEntersThenRefreshesWithFirstTypeOne() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val states = mutableListOf<TrackRoomSessionState>()
        val roomIds = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        val gate = CompletableDeferred<Unit>()

        val job = launch {
            runTrackRoomSession(
                call = { request ->
                    requests += request
                    when (request.getString("feature")) {
                        "track_room_enter" -> enterEnvelope("room-1")
                        else -> stateEnvelope(count = 2, secs = 7)
                    }
                },
                chatName = "12345@chatroom",
                point = { LocationPoint(31.2, 121.4) },
                heading = { 45.0 },
                onState = { states += it },
                onRoomId = { roomIds += it },
                sleep = { ms ->
                    sleeps += ms
                    if (sleeps.size >= 2) gate.await() else yield()
                },
            )
        }

        yield()
        while (sleeps.size < 2) yield()
        job.cancelAndJoin()

        assertEquals(
            listOf("track_room_enter", "track_room_refresh", "track_room_refresh"),
            requests.map { it.getString("feature") },
        )
        val enterParams = requests[0].getJSONObject("params")
        assertEquals(setOf("chat_name"), enterParams.keys().asSequence().toSet())
        assertEquals("12345@chatroom", enterParams.getString("chat_name"))

        val firstRefresh = requests[1].getJSONObject("params")
        assertEquals("room-1", firstRefresh.getString("track_room_id"))
        assertEquals(1, firstRefresh.getInt("refresh_type"))
        assertEquals(45.0, firstRefresh.getDouble("heading"), 1e-9)
        assertEquals(31.2, firstRefresh.getDouble("latitude"), 1e-9)
        assertEquals(121.4, firstRefresh.getDouble("longitude"), 1e-9)

        val secondRefresh = requests[2].getJSONObject("params")
        assertEquals(0, secondRefresh.getInt("refresh_type"))

        assertEquals(listOf("room-1"), roomIds)
        assertEquals(listOf(7000L, 7000L), sleeps)
        assertEquals(TrackRoomPhase.Entering, states.first().phase)
        assertEquals(TrackRoomPhase.Sharing, states[1].phase)
        assertEquals("room-1", states[1].roomId)
        assertEquals(2, states.last().refreshCount)
        assertEquals(2, states.last().room?.onlineUserCount)
        assertEquals(1, states.last().participants.size)
        assertEquals("alice", states.last().participants[0].username)
    }

    @Test
    fun runTrackRoomSessionStopsOnEnterFailure() = runBlocking {
        var calls = 0
        val states = mutableListOf<TrackRoomSessionState>()
        val result = runTrackRoomSession(
            call = {
                calls += 1
                errorEnvelope("网络连接中断，请重试")
            },
            chatName = "12345@chatroom",
            point = { LocationPoint.DEFAULT },
            onState = { states += it },
            sleep = { fail("sleep must not run after enter failure") },
        )
        assertEquals(1, calls)
        assertEquals(TrackRoomPhase.Failed, result.phase)
        assertEquals("网络连接中断，请重试", result.error)
        assertEquals(TrackRoomPhase.Failed, states.last().phase)
        assertNull(result.roomId)
    }

    @Test
    fun runTrackRoomSessionRejectsEmptyRoomId() = runBlocking {
        var calls = 0
        val result = runTrackRoomSession(
            call = {
                calls += 1
                enterEnvelope("   ")
            },
            chatName = "12345@chatroom",
            point = { LocationPoint.DEFAULT },
            sleep = { fail("sleep must not run when room id is empty") },
        )
        assertEquals(1, calls)
        assertEquals(TrackRoomPhase.Failed, result.phase)
        assertEquals(tr("未能获取共享房间 ID"), result.error)
    }

    @Test
    fun runTrackRoomSessionRetriesAfterRefreshFailureAndFallsBackToDefaultPoint() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val sleeps = mutableListOf<Long>()
        val gate = CompletableDeferred<Unit>()
        var refreshCalls = 0

        val job = launch {
            runTrackRoomSession(
                call = { request ->
                    requests += request
                    when (request.getString("feature")) {
                        "track_room_enter" -> enterEnvelope("room-9")
                        else -> {
                            refreshCalls += 1
                            if (refreshCalls == 1) errorEnvelope("网络连接中断，请重试")
                            else stateEnvelope(secs = 30)
                        }
                    }
                },
                chatName = "12345@chatroom",
                point = { LocationPoint(Double.NaN, 0.0) },
                sleep = { ms ->
                    sleeps += ms
                    if (sleeps.size >= 2) gate.await() else yield()
                },
            )
        }

        yield()
        while (sleeps.size < 2) yield()
        job.cancelAndJoin()

        assertEquals(listOf(5000L, 15000L), sleeps)
        val firstRefresh = requests[1].getJSONObject("params")
        assertEquals(1, firstRefresh.getInt("refresh_type"))
        assertEquals(LocationPoint.DEFAULT.latitude, firstRefresh.getDouble("latitude"), 1e-9)
        assertEquals(LocationPoint.DEFAULT.longitude, firstRefresh.getDouble("longitude"), 1e-9)
        val secondRefresh = requests[2].getJSONObject("params")
        assertEquals(0, secondRefresh.getInt("refresh_type"))
    }

    // ---- exitTrackRoom / safeLocationCall / 高层 helper ----

    @Test
    fun exitTrackRoomSendsExitAndParsesResult() = runBlocking {
        var captured: JSONObject? = null
        val outcome = exitTrackRoom(
            call = { request ->
                captured = request
                envelope(JSONObject().put("trackRoomExited", true).put("destroyed", false))
            },
            trackRoomId = "room-7",
        )
        val result = (outcome as LocationOutcome.Success).value
        assertTrue(result.exited)
        assertFalse(result.destroyed)
        assertEquals("track_room_exit", captured!!.getString("feature"))
        val params = captured!!.getJSONObject("params")
        assertEquals(setOf("track_room_id"), params.keys().asSequence().toSet())
        assertEquals("room-7", params.getString("track_room_id"))
    }

    @Test
    fun exitTrackRoomBlankIdFailsWithoutCalling() = runBlocking {
        var calls = 0
        val outcome = exitTrackRoom({ calls += 1; JSONObject() }, "   ")
        assertEquals(LocationErrorCodes.EMPTY_TRACK_ROOM_ID, (outcome as LocationOutcome.Failure).code)
        assertEquals(0, calls)
    }

    @Test
    fun exitTrackRoomPropagatesCallFailure() = runBlocking {
        val outcome = exitTrackRoom({ throw IllegalStateException("网络断开") }, "room-1")
        assertEquals("网络断开", (outcome as LocationOutcome.Failure).code)
    }

    @Test
    fun safeLocationCallWrapsExceptionAsFailure() = runBlocking {
        val failed = safeLocationCall({ throw IllegalStateException(" 网络断开 ") }, JSONObject())
        assertEquals("网络断开", (failed as LocationOutcome.Failure).code)
        val blank = safeLocationCall({ throw RuntimeException() }, JSONObject())
        assertEquals(LocationErrorCodes.UNKNOWN, (blank as LocationOutcome.Failure).code)
        val ok = safeLocationCall({ JSONObject().put("kind", "mobileFeature") }, JSONObject())
        assertTrue(ok is LocationOutcome.Success)
    }

    @Test
    fun safeLocationCallRethrowsCancellation() = runBlocking {
        try {
            safeLocationCall({ throw CancellationException("stop") }, JSONObject())
            fail("CancellationException must propagate")
        } catch (expected: CancellationException) {
            assertEquals("stop", expected.message)
        }
    }

    @Test
    fun searchPoiListRejectsOverlongKeywordWithoutCalling() = runBlocking {
        var calls = 0
        val outcome = searchPoiList({ calls += 1; JSONObject() }, LocationPoint.DEFAULT, "a".repeat(129))
        assertEquals(LocationErrorCodes.POI_KEYWORD_TOO_LONG, (outcome as LocationOutcome.Failure).code)
        assertEquals(0, calls)
    }

    @Test
    fun searchPoiListParsesReplyAndSendsTrimmedKeyword() = runBlocking {
        var captured: JSONObject? = null
        val reply = envelope(
            JSONObject().put(
                "poiList",
                JSONObject()
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "咖啡店")
                                .put("address", "路")
                                .put("latitude", 31.2)
                                .put("longitude", 121.4),
                        ),
                    )
                    .put("isEnd", true),
            ),
        )
        val outcome = searchPoiList(
            call = { request ->
                captured = request
                reply
            },
            center = LocationPoint.DEFAULT,
            keyword = "  咖啡 ",
        )
        val result = (outcome as LocationOutcome.Success).value
        assertEquals(1, result.items.size)
        assertEquals("咖啡店", result.items[0].name)
        assertTrue(result.isEnd)
        assertEquals("get_poi_list", captured!!.getString("feature"))
        val params = captured!!.getJSONObject("params")
        assertEquals("咖啡", params.getString("keyword"))
        assertEquals(31.2304, params.getDouble("latitude"), 1e-9)
    }

    @Test
    fun searchPoiListPropagatesCallException() = runBlocking {
        val outcome = searchPoiList({ throw IllegalStateException("网络断开") }, LocationPoint.DEFAULT, "")
        assertEquals("网络断开", (outcome as LocationOutcome.Failure).code)
    }

    @Test
    fun sendLocationSelectionRejectsBlankRecipientWithoutCalling() = runBlocking {
        var calls = 0
        val outcome = sendLocationSelection(
            call = { calls += 1; JSONObject() },
            recipient = "   ",
            selection = centerLocationSelection(LocationPoint.DEFAULT),
        )
        assertEquals(LocationErrorCodes.EMPTY_RECIPIENT, (outcome as LocationOutcome.Failure).code)
        assertEquals(0, calls)
    }

    @Test
    fun sendLocationSelectionBuildsRequestAndAcceptsSuccess() = runBlocking {
        var captured: JSONObject? = null
        val selection = LocationSelection(
            name = "咖啡店",
            address = "南京西路 1 号",
            point = LocationPoint(31.23, 121.47),
            poiId = "poi-1",
            isCenter = false,
        )
        val outcome = sendLocationSelection(
            call = { request ->
                captured = request
                envelope(
                    JSONObject().put(
                        "locationSend",
                        JSONObject().put("accepted", true).put("serverId", "7").put("xml", "<x/>"),
                    ),
                )
            },
            recipient = "wxid_alice",
            selection = selection,
            operationId = "op-42",
        )
        val result = (outcome as LocationOutcome.Success).value
        assertTrue(result.accepted)
        assertEquals("7", result.serverId)
        assertEquals("<x/>", result.xml)
        assertEquals("send_location", captured!!.getString("feature"))
        val params = captured!!.getJSONObject("params")
        assertEquals("wxid_alice", params.getString("recipient"))
        assertEquals(16, params.getInt("scale"))
        assertEquals("咖啡店", params.getString("name"))
        assertEquals("南京西路 1 号", params.getString("address"))
        assertEquals("poi-1", params.getString("poi_id"))
        assertEquals("op-42", params.getString("operation_id"))
        assertEquals(31.23, params.getDouble("latitude"), 1e-9)
        assertEquals(121.47, params.getDouble("longitude"), 1e-9)
    }

    @Test
    fun sendLocationSelectionMapsAcceptedFalseToNotAccepted() = runBlocking {
        val outcome = sendLocationSelection(
            call = { envelope(JSONObject().put("locationSend", JSONObject().put("accepted", false))) },
            recipient = "wxid_alice",
            selection = centerLocationSelection(LocationPoint.DEFAULT),
            operationId = "op-1",
        )
        assertEquals(LocationErrorCodes.NOT_ACCEPTED, (outcome as LocationOutcome.Failure).code)
    }

    @Test
    fun sendLocationSelectionForCenterSendsEmptyPoiId() = runBlocking {
        var captured: JSONObject? = null
        sendLocationSelection(
            call = { request ->
                captured = request
                envelope(JSONObject().put("locationSend", JSONObject().put("accepted", true)))
            },
            recipient = "wxid_alice",
            selection = centerLocationSelection(LocationPoint.DEFAULT),
            operationId = "op-1",
        )
        val params = captured!!.getJSONObject("params")
        assertEquals("", params.getString("poi_id"))
        assertEquals(tr("当前地图中心位置"), params.getString("name"))
        assertEquals(LocationPoint.DEFAULT.label(), params.getString("address"))
    }

    @Test
    fun sendLocationSelectionPropagatesCallFailure() = runBlocking {
        val outcome = sendLocationSelection(
            call = { throw IllegalStateException("网络断开") },
            recipient = "wxid_alice",
            selection = centerLocationSelection(LocationPoint.DEFAULT),
        )
        assertEquals("网络断开", (outcome as LocationOutcome.Failure).code)
    }
}
