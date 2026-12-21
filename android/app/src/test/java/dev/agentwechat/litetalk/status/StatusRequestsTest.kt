package dev.agentwechat.litetalk.status

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 微信状态请求构造：action / feature / params 必须和 mobile_features.rs 完全同形。 */
class StatusRequestsTest {
    private fun keys(json: JSONObject): Set<String> = json.keys().asSequence().toSet()

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun iconsRequestHasEmptyParamsAndMobileFeatureEnvelope() {
        val request = StatusRequests.icons()
        assertEquals(setOf("action", "feature", "params"), keys(request))
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("text_status_icons", request.getString("feature"))
        assertEquals(0, request.getJSONObject("params").length())
    }

    @Test
    fun historiesRequestHasEmptyParams() {
        val request = StatusRequests.histories()
        assertEquals("text_status_histories", request.getString("feature"))
        assertEquals(0, request.getJSONObject("params").length())
        assertEquals("mobile_feature", request.getString("action"))
    }

    @Test
    fun ownProfileRequestHasEmptyParams() {
        val request = StatusRequests.ownProfile()
        assertEquals("get_own_profile", request.getString("feature"))
        assertEquals(0, request.getJSONObject("params").length())
    }

    @Test
    fun publishMinimalHasOnlyIconIdAndDescription() {
        val request = StatusRequests.publish("1010")
        assertEquals("text_status_publish", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("icon_id", "description"), keys(params))
        assertEquals("1010", params.getString("icon_id"))
        assertEquals("", params.getString("description"))
        assertFalse(params.has("icon_label"))
        assertFalse(params.has("background_id"))
        assertFalse(params.has("poi_name"))
        assertFalse(params.has("existing_id"))
        assertFalse(params.has("longitude"))
        assertFalse(params.has("latitude"))
    }

    @Test
    fun publishFullCarriesAllOptionalFields() {
        val params = StatusRequests.publish(
            iconId = "1021",
            iconLabel = "搬砖中",
            description = "上班",
            existingId = "old-1",
            backgroundId = "text_state_default_image_3",
            poiName = "外滩",
            longitude = 121.49,
            latitude = 31.24,
        ).getJSONObject("params")
        assertEquals(
            setOf("icon_id", "icon_label", "description", "existing_id", "background_id", "poi_name", "longitude", "latitude"),
            keys(params),
        )
        assertEquals("1021", params.getString("icon_id"))
        assertEquals("搬砖中", params.getString("icon_label"))
        assertEquals("上班", params.getString("description"))
        assertEquals("old-1", params.getString("existing_id"))
        assertEquals("text_state_default_image_3", params.getString("background_id"))
        assertEquals("外滩", params.getString("poi_name"))
        assertEquals(121.49, params.getDouble("longitude"), 0.0001)
        assertEquals(31.24, params.getDouble("latitude"), 0.0001)
    }

    @Test
    fun publishOmitsBlankOptionalStringsButKeepsExplicitEmptyIconLabel() {
        val params = StatusRequests.publish(
            iconId = "1010",
            iconLabel = "",
            description = "hi",
            existingId = "  ",
            backgroundId = "",
            poiName = "   ",
        ).getJSONObject("params")
        assertEquals(setOf("icon_id", "icon_label", "description"), keys(params))
        assertEquals("", params.getString("icon_label"))
        assertFalse(params.has("existing_id"))
        assertFalse(params.has("background_id"))
        assertFalse(params.has("poi_name"))
    }

    @Test
    fun publishRejectsBlankIconId() {
        assertRejected { StatusRequests.publish(" ") }
        assertRejected { StatusRequests.publish("") }
    }

    @Test
    fun clearWithoutIdSendsEmptyParams() {
        val request = StatusRequests.clear()
        assertEquals("text_status_clear", request.getString("feature"))
        assertEquals(0, request.getJSONObject("params").length())
        assertEquals(0, StatusRequests.clear("   ").getJSONObject("params").length())
    }

    @Test
    fun clearWithIdSendsExistingId() {
        val params = StatusRequests.clear("status-123").getJSONObject("params")
        assertEquals(setOf("existing_id"), keys(params))
        assertEquals("status-123", params.getString("existing_id"))
    }

    @Test
    fun friendsGetSendsUsernamesArrayInOrder() {
        val request = StatusRequests.friendsGet(listOf("wxid_a", "wxid_b"))
        assertEquals("text_status_friends_get", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("usernames"), keys(params))
        val array: JSONArray = params.getJSONArray("usernames")
        assertEquals(2, array.length())
        assertEquals("wxid_a", array.getString(0))
        assertEquals("wxid_b", array.getString(1))
    }

    @Test
    fun friendsGetSupportsEmptyUsernameList() {
        val params = StatusRequests.friendsGet(emptyList()).getJSONObject("params")
        assertEquals(0, params.getJSONArray("usernames").length())
    }

    @Test
    fun socialLikeCarriesStatusIdTopicIdAndNoFalseCancel() {
        val request = StatusRequests.social(
            op = StatusRequests.OP_LIKE,
            statusId = "s1",
            topicId = "1010",
            username = "wxid_a",
        )
        assertEquals("text_status_social", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("op", "status_id", "topic_id", "username"), keys(params))
        assertEquals("like", params.getString("op"))
        assertEquals("s1", params.getString("status_id"))
        assertEquals("1010", params.getString("topic_id"))
        assertEquals("wxid_a", params.getString("username"))
        assertFalse(params.has("cancel"))
    }

    @Test
    fun socialLikeCancelCarriesCancelTrue() {
        val params = StatusRequests.social(
            op = StatusRequests.OP_LIKE,
            statusId = "s1",
            topicId = "1010",
            username = "wxid_a",
            cancel = true,
        ).getJSONObject("params")
        assertTrue(params.getBoolean("cancel"))
    }

    @Test
    fun socialLikedsOnlyCarriesOpAndStatusId() {
        val params = StatusRequests.social(StatusRequests.OP_LIKEDS, statusId = "s1").getJSONObject("params")
        assertEquals(setOf("op", "status_id"), keys(params))
        assertEquals("likeds", params.getString("op"))
    }

    @Test
    fun socialOmitsBlankOptionalsAndRejectsBlankOp() {
        val params = StatusRequests.social("like", statusId = " ", topicId = "", username = "  ").getJSONObject("params")
        assertEquals(setOf("op"), keys(params))
        assertRejected { StatusRequests.social(" ") }
        assertRejected { StatusRequests.social("") }
    }

    @Test
    fun noRequestContainsGenerationOrAccount() {
        val requests = listOf(
            StatusRequests.icons(),
            StatusRequests.histories(),
            StatusRequests.ownProfile(),
            StatusRequests.publish("1010", iconLabel = "x", description = "d", backgroundId = "b", poiName = "p"),
            StatusRequests.clear("s1"),
            StatusRequests.friendsGet(listOf("wxid_a")),
            StatusRequests.social("like", statusId = "s1", topicId = "t", username = "u", cancel = true),
        )
        for (request in requests) {
            assertFalse(request.has("generation"))
            assertFalse(request.has("account"))
            val params = request.getJSONObject("params")
            assertFalse(params.has("generation"))
            assertFalse(params.has("account"))
            assertEquals("mobile_feature", request.getString("action"))
            assertNotNull(request.get("params"))
            assertTrue(request.get("params") is JSONObject)
        }
    }
}
