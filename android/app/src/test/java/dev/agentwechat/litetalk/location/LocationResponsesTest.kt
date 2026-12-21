package dev.agentwechat.litetalk.location

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationResponsesTest {
    private fun envelope(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun errorEnvelope(error: String): JSONObject =
        JSONObject().put("kind", "error").put("error", error)

    private fun <T> LocationOutcome<T>.successValue(): T {
        assertTrue("expected Success but was $this", this is LocationOutcome.Success)
        return (this as LocationOutcome.Success).value
    }

    private fun LocationOutcome<*>.failureCode(): String {
        assertTrue("expected Failure but was $this", this is LocationOutcome.Failure)
        return (this as LocationOutcome.Failure).code
    }

    private fun sendEnvelope(send: JSONObject): JSONObject =
        envelope(JSONObject().put("locationSend", send))

    private fun poiEnvelope(poiList: JSONObject): JSONObject =
        envelope(JSONObject().put("poiList", poiList))

    private fun stateEnvelope(state: JSONObject): JSONObject =
        envelope(JSONObject().put("trackRoomState", state))

    @Test
    fun parseSendLocationReadsAcceptedServerIdAndXml() {
        val result = LocationResponses.parseSendLocation(
            sendEnvelope(
                JSONObject().put("accepted", true).put("serverId", "41").put("xml", "<msg/>"),
            ),
        ).successValue()
        assertTrue(result.accepted)
        assertEquals("41", result.serverId)
        assertEquals("<msg/>", result.xml)
    }

    @Test
    fun parseSendLocationFalseAcceptedIsStillSuccess() {
        val result = LocationResponses.parseSendLocation(sendEnvelope(JSONObject().put("accepted", false)))
            .successValue()
        assertFalse(result.accepted)
        assertEquals("", result.serverId)
        assertEquals("", result.xml)
    }

    @Test
    fun parseSendLocationRejectsMalformedShapes() {
        assertEquals(LocationErrorCodes.MALFORMED, LocationResponses.parseSendLocation(null).failureCode())
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseSendLocation(JSONObject()).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseSendLocation(JSONObject().put("kind", "mobileFeature")).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseSendLocation(envelope(JSONObject())).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseSendLocation(sendEnvelope(JSONObject())).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseSendLocation(sendEnvelope(JSONObject().put("accepted", "yes"))).failureCode(),
        )
    }

    @Test
    fun parsePoiListReadsItemsAndSkipsMalformedEntries() {
        val items = JSONArray()
            .put(
                JSONObject()
                    .put("name", "人民广场")
                    .put("address", "西藏中路")
                    .put("latitude", 31.23)
                    .put("longitude", 121.47)
                    .put("poiId", "p1"),
            )
            .put(
                JSONObject()
                    .put("name", "无地址")
                    .put("latitude", 31.23)
                    .put("longitude", 121.47),
            )
            .put(
                JSONObject()
                    .put("name", "越界")
                    .put("address", "")
                    .put("latitude", 95.0)
                    .put("longitude", 121.47),
            )
            .put(
                JSONObject()
                    .put("name", "没有 poiId")
                    .put("address", "某路")
                    .put("latitude", 31.24)
                    .put("longitude", 121.48)
                    .put("poiId", JSONObject.NULL),
            )
        val result = LocationResponses.parsePoiList(poiEnvelope(JSONObject().put("items", items).put("isEnd", true)))
            .successValue()
        assertEquals(2, result.items.size)
        assertTrue(result.isEnd)
        assertEquals("人民广场", result.items[0].name)
        assertEquals("西藏中路", result.items[0].address)
        assertEquals("p1", result.items[0].poiId)
        assertEquals(31.23, result.items[0].latitude, 1e-9)
        assertEquals(121.47, result.items[0].longitude, 1e-9)
        assertNull(result.items[1].poiId)
        assertEquals("某路", result.items[1].address)
    }

    @Test
    fun parsePoiListDefaultsIsEndAndRejectsMissingItems() {
        val result = LocationResponses.parsePoiList(poiEnvelope(JSONObject())).failureCode()
        assertEquals(LocationErrorCodes.MALFORMED, result)
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parsePoiList(envelope(JSONObject())).failureCode(),
        )
        val empty = LocationResponses.parsePoiList(poiEnvelope(JSONObject().put("items", JSONArray())))
            .successValue()
        assertTrue(empty.items.isEmpty())
        assertFalse(empty.isEnd)
    }

    @Test
    fun parseTrackRoomIdTrimsAndRejectsEmpty() {
        assertEquals(
            "room-1",
            LocationResponses.parseTrackRoomId(envelope(JSONObject().put("trackRoomId", " room-1 "))).successValue(),
        )
        assertEquals(
            LocationErrorCodes.EMPTY_TRACK_ROOM_ID,
            LocationResponses.parseTrackRoomId(envelope(JSONObject().put("trackRoomId", "  "))).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.EMPTY_TRACK_ROOM_ID,
            LocationResponses.parseTrackRoomId(envelope(JSONObject())).failureCode(),
        )
    }

    @Test
    fun parseTrackRoomStateReadsParticipantsAndDefaults() {
        val participants = JSONArray()
            .put(
                JSONObject()
                    .put("username", "alice")
                    .put("latitude", 31.2)
                    .put("longitude", 121.4)
                    .put("heading", 90.0),
            )
            .put(
                JSONObject()
                    .put("username", "bob")
                    .put("latitude", 31.21)
                    .put("longitude", 121.41),
            )
            .put(JSONObject().put("latitude", 31.2).put("longitude", 121.4))
            .put(
                JSONObject()
                    .put("username", "bad")
                    .put("latitude", 999.0)
                    .put("longitude", 121.4),
            )
        val result = LocationResponses.parseTrackRoomState(
            stateEnvelope(
                JSONObject()
                    .put("trackRoomId", "room-1")
                    .put("onlineUserCount", 3)
                    .put("refreshIntervalSecs", 5)
                    .put("participants", participants),
            ),
        ).successValue()
        assertEquals("room-1", result.trackRoomId)
        assertEquals(3, result.onlineUserCount)
        assertEquals(5, result.refreshIntervalSecs)
        assertEquals(2, result.participants.size)
        assertEquals("alice", result.participants[0].username)
        assertEquals(90.0, result.participants[0].heading, 1e-9)
        assertEquals("bob", result.participants[1].username)
        assertEquals(0.0, result.participants[1].heading, 1e-9)
        assertEquals(31.2, result.participants[0].point.latitude, 1e-9)

        val defaults = LocationResponses.parseTrackRoomState(stateEnvelope(JSONObject())).successValue()
        assertEquals("", defaults.trackRoomId)
        assertEquals(0, defaults.onlineUserCount)
        assertEquals(0, defaults.refreshIntervalSecs)
        assertTrue(defaults.participants.isEmpty())
    }

    @Test
    fun parseTrackRoomStateRejectsMissingObject() {
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseTrackRoomState(envelope(JSONObject())).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseTrackRoomState(JSONObject()).failureCode(),
        )
    }

    @Test
    fun parseTrackRoomExitReadsFlags() {
        val exit = JSONObject().put("trackRoomExited", true).put("destroyed", true)
        val result = LocationResponses.parseTrackRoomExit(envelope(exit)).successValue()
        assertTrue(result.exited)
        assertTrue(result.destroyed)

        val minimal = LocationResponses.parseTrackRoomExit(
            envelope(JSONObject().put("trackRoomExited", false)),
        ).successValue()
        assertFalse(minimal.exited)
        assertFalse(minimal.destroyed)

        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseTrackRoomExit(envelope(JSONObject())).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseTrackRoomExit(
                envelope(JSONObject().put("trackRoomExited", JSONObject.NULL)),
            ).failureCode(),
        )
    }

    @Test
    fun errorEnvelopeBecomesFailureWithItsErrorText() {
        assertEquals(
            "房间不存在",
            LocationResponses.parseTrackRoomId(errorEnvelope("房间不存在")).failureCode(),
        )
        assertEquals(
            "track_room_not_found",
            LocationResponses.parseTrackRoomId(
                JSONObject().put("kind", "error").put("code", "track_room_not_found"),
            ).failureCode(),
        )
        assertEquals(
            "boom",
            LocationResponses.parseTrackRoomId(
                JSONObject().put("kind", "error").put("message", "boom"),
            ).failureCode(),
        )
        assertEquals(
            LocationErrorCodes.UNKNOWN,
            LocationResponses.parseTrackRoomId(JSONObject().put("kind", "error")).failureCode(),
        )
    }

    @Test
    fun unexpectedKindIsRejected() {
        assertEquals(
            LocationErrorCodes.UNEXPECTED_KIND,
            LocationResponses.parseTrackRoomExit(JSONObject().put("kind", "sessionFfi"))
                .failureCode(),
        )
        assertEquals(
            LocationErrorCodes.MALFORMED,
            LocationResponses.parseTrackRoomExit(JSONObject().put("kind", "")).failureCode(),
        )
    }

    @Test
    fun locationErrorMessageMapsKnownCodes() {
        assertEquals(tr("位置请求失败，请稍后重试。"), locationErrorMessage(""))
        assertEquals(tr("位置请求失败，请稍后重试。"), locationErrorMessage("   "))
        assertEquals(tr("微信未接受该位置消息"), locationErrorMessage(LocationErrorCodes.NOT_ACCEPTED))
        assertEquals(tr("未能获取共享房间 ID"), locationErrorMessage(LocationErrorCodes.EMPTY_TRACK_ROOM_ID))
        assertEquals(
            tr("位置服务返回了无法识别的结果，请稍后重试。"),
            locationErrorMessage(LocationErrorCodes.MALFORMED),
        )
        assertEquals(
            tr("位置服务返回了无法识别的结果，请稍后重试。"),
            locationErrorMessage(LocationErrorCodes.UNEXPECTED_KIND),
        )
        assertEquals(
            tr("搜索关键词过长，请稍微缩短后重试。"),
            locationErrorMessage(LocationErrorCodes.POI_KEYWORD_TOO_LONG),
        )
        assertEquals(tr("请先填写接收人。"), locationErrorMessage(LocationErrorCodes.EMPTY_RECIPIENT))
        assertEquals(tr("请选择有效的位置。"), locationErrorMessage(LocationErrorCodes.INVALID_SELECTION))
    }

    @Test
    fun locationErrorMessagePassesChineseDetailThrough() {
        assertEquals("网络连接中断，请重试", locationErrorMessage("网络连接中断，请重试"))
        assertEquals("网络连接中断，请重试", locationErrorMessage("  网络连接中断，请重试  "))
        assertEquals(tr("位置请求失败，请稍后重试。"), locationErrorMessage("unknown"))
        assertEquals(tr("位置请求失败，请稍后重试。"), locationErrorMessage("some_unmapped_code"))
    }

    @Test
    fun locationThrowableMessageUsesMessageOrFallback() {
        assertEquals("网络超时", locationThrowableMessage(Exception(" 网络超时 ")))
        assertEquals(tr("位置请求失败，请稍后重试。"), locationThrowableMessage(Exception()))
        assertEquals(tr("位置请求失败，请稍后重试。"), locationThrowableMessage(Exception("   ")))
    }
}
