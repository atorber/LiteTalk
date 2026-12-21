package dev.agentwechat.litetalk.location

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale
import java.util.UUID

class LocationRequestsTest {
    private fun keysOf(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    private fun envelopeKeys(request: JSONObject): JSONObject {
        assertEquals(setOf("action", "feature", "params"), keysOf(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        return request.getJSONObject("params")
    }

    @Test
    fun sendLocationBuildsExactEnvelope() {
        val request = LocationRequests.sendLocation(
            recipient = "wxid_alice",
            latitude = 31.2304,
            longitude = 121.4737,
            name = "人民广场",
            address = "南京西路",
            scale = 16,
            poiId = "poi-1",
            operationId = "op-1",
        )
        val params = envelopeKeys(request)
        assertEquals("send_location", request.getString("feature"))
        assertEquals(
            setOf("recipient", "latitude", "longitude", "scale", "name", "address", "poi_id", "operation_id"),
            keysOf(params),
        )
        assertEquals("wxid_alice", params.getString("recipient"))
        assertEquals(31.2304, params.getDouble("latitude"), 1e-9)
        assertEquals(121.4737, params.getDouble("longitude"), 1e-9)
        assertEquals(16, params.getInt("scale"))
        assertEquals("人民广场", params.getString("name"))
        assertEquals("南京西路", params.getString("address"))
        assertEquals("poi-1", params.getString("poi_id"))
        assertEquals("op-1", params.getString("operation_id"))
    }

    @Test
    fun sendLocationOptionalFieldsSerializeAsNull() {
        val params = envelopeKeys(
            LocationRequests.sendLocation("wxid_alice", 31.2304, 121.4737, "当前位置"),
        )
        assertEquals(16, params.getInt("scale"))
        assertEquals("", params.getString("address"))
        assertTrue(params.has("poi_id"))
        assertTrue(params.isNull("poi_id"))
        assertTrue(params.has("operation_id"))
        assertTrue(params.isNull("operation_id"))
    }

    @Test
    fun sendLocationRejectsInvalidInput() {
        assertRejected { LocationRequests.sendLocation("  ", 31.2, 121.4, "x") }
        assertRejected { LocationRequests.sendLocation("a", 91.0, 121.4, "x") }
        assertRejected { LocationRequests.sendLocation("a", 31.2, -180.5, "x") }
        assertRejected { LocationRequests.sendLocation("a", Double.NaN, 121.4, "x") }
        assertRejected { LocationRequests.sendLocation("a", 31.2, Double.POSITIVE_INFINITY, "x") }
    }

    @Test
    fun getPoiListTrimsKeywordAndMatchesRustShape() {
        val request = LocationRequests.getPoiList(31.2304, 121.4737, "  咖啡  ")
        val params = envelopeKeys(request)
        assertEquals("get_poi_list", request.getString("feature"))
        assertEquals(setOf("latitude", "longitude", "keyword"), keysOf(params))
        assertEquals("咖啡", params.getString("keyword"))
        assertEquals(31.2304, params.getDouble("latitude"), 1e-9)
        assertEquals(121.4737, params.getDouble("longitude"), 1e-9)

        val empty = LocationRequests.getPoiList(31.2304, 121.4737).getJSONObject("params")
        assertEquals("", empty.getString("keyword"))
    }

    @Test
    fun getPoiListRejectsOverlongKeyword() {
        val max = "a".repeat(LocationRequests.MAX_POI_KEYWORD_BYTES)
        assertFalse(LocationRequests.poiKeywordTooLong(max))
        assertFalse(LocationRequests.poiKeywordTooLong("  $max  "))
        assertTrue(LocationRequests.poiKeywordTooLong("a" + max))
        assertTrue(LocationRequests.poiKeywordTooLong("汉".repeat(43)))
        assertRejected { LocationRequests.getPoiList(31.2304, 121.4737, "a" + max) }
        assertRejected { LocationRequests.getPoiList(91.0, 121.4737, "") }
    }

    @Test
    fun trackRoomEnterBuildsExactEnvelope() {
        val request = LocationRequests.trackRoomEnter("12345@chatroom")
        val params = envelopeKeys(request)
        assertEquals("track_room_enter", request.getString("feature"))
        assertEquals(setOf("chat_name"), keysOf(params))
        assertEquals("12345@chatroom", params.getString("chat_name"))
        assertRejected { LocationRequests.trackRoomEnter(" ") }
    }

    @Test
    fun trackRoomRefreshBuildsExactEnvelopeAndDefaults() {
        val request = LocationRequests.trackRoomRefresh("room-1", 31.2, 121.4)
        val params = envelopeKeys(request)
        assertEquals("track_room_refresh", request.getString("feature"))
        assertEquals(
            setOf("track_room_id", "latitude", "longitude", "heading", "refresh_type"),
            keysOf(params),
        )
        assertEquals("room-1", params.getString("track_room_id"))
        assertEquals(31.2, params.getDouble("latitude"), 1e-9)
        assertEquals(121.4, params.getDouble("longitude"), 1e-9)
        assertEquals(0.0, params.getDouble("heading"), 1e-9)
        assertEquals(0, params.getInt("refresh_type"))

        val first = LocationRequests.trackRoomRefresh("room-1", 31.2, 121.4, heading = 90.5, refreshType = 1)
            .getJSONObject("params")
        assertEquals(90.5, first.getDouble("heading"), 1e-9)
        assertEquals(1, first.getInt("refresh_type"))
    }

    @Test
    fun trackRoomRefreshRejectsInvalidInput() {
        assertRejected { LocationRequests.trackRoomRefresh(" ", 31.2, 121.4) }
        assertRejected { LocationRequests.trackRoomRefresh("room", 90.1, 121.4) }
        assertRejected { LocationRequests.trackRoomRefresh("room", 31.2, Double.NaN) }
        assertRejected { LocationRequests.trackRoomRefresh("room", 31.2, 121.4, heading = Double.NaN) }
    }

    @Test
    fun trackRoomExitBuildsExactEnvelope() {
        val request = LocationRequests.trackRoomExit("room-1")
        val params = envelopeKeys(request)
        assertEquals("track_room_exit", request.getString("feature"))
        assertEquals(setOf("track_room_id"), keysOf(params))
        assertEquals("room-1", params.getString("track_room_id"))
        assertRejected { LocationRequests.trackRoomExit(" ") }
    }

    @Test
    fun newOperationIdIsLowercaseUuid() {
        val first = LocationRequests.newOperationId()
        val second = LocationRequests.newOperationId()
        assertEquals(36, first.length)
        assertEquals(first, first.lowercase(Locale.ROOT))
        assertNotNull(UUID.fromString(first))
        assertTrue(first != second)
    }

    @Test
    fun allFiveRequestsAreMobileFeatureEnvelopesWithoutHostFields() {
        val requests = listOf(
            LocationRequests.sendLocation("a", 31.2, 121.4, "x"),
            LocationRequests.getPoiList(31.2, 121.4),
            LocationRequests.trackRoomEnter("chat"),
            LocationRequests.trackRoomRefresh("room", 31.2, 121.4),
            LocationRequests.trackRoomExit("room"),
        )
        val features = requests.map { request ->
            val params = envelopeKeys(request)
            assertFalse(params.has("generation"))
            assertFalse(params.has("account"))
            request.getString("feature")
        }
        assertEquals(
            listOf("send_location", "get_poi_list", "track_room_enter", "track_room_refresh", "track_room_exit"),
            features,
        )
    }
}
