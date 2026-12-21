package dev.agentwechat.litetalk.wallet

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 请求构造：信封、feature 名与 params 键必须与 Rust MobileFeatureCommand 字段完全一致。 */
class WalletRequestsTest {
    private fun params(request: JSONObject): JSONObject = request.getJSONObject("params")

    private fun assertEnvelope(request: JSONObject, feature: String) {
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals(feature, request.getString("feature"))
        assertTrue(request.get("params") is JSONObject)
        assertFalse("host injects generation", request.has("generation"))
        assertFalse("host injects account", request.has("account"))
        val allowed = WalletRequests.ALLOWED_PARAMS.getValue(feature)
        val keys = params(request).keys().asSequence().toSet()
        assertTrue("unexpected params $keys for $feature", allowed.containsAll(keys))
    }

    @Test
    fun werunRankDefaultsToEmptyParams() {
        val request = WalletRequests.werunRank()
        assertEnvelope(request, "werun_rank")
        assertEquals(0, params(request).length())
    }

    @Test
    fun werunRankIncludesRankIdWhenProvided() {
        val request = WalletRequests.werunRank("rank-1")
        assertEnvelope(request, "werun_rank")
        assertEquals("rank-1", params(request).getString("rank_id"))
        assertEquals(1, params(request).length())
    }

    @Test
    fun werunRankOmitsBlankRankId() {
        assertFalse(params(WalletRequests.werunRank("")).has("rank_id"))
    }

    @Test
    fun werunProfileSendsUsername() {
        val request = WalletRequests.werunProfile("wxid_friend")
        assertEnvelope(request, "werun_profile")
        assertEquals("wxid_friend", params(request).getString("username"))
        assertEquals(1, params(request).length())
    }

    @Test
    fun werunLikeAlwaysSendsRankIdAndFallsBackToEmptyString() {
        val request = WalletRequests.werunLike("wxid_friend", null, true)
        assertEnvelope(request, "werun_like")
        val p = params(request)
        assertEquals("wxid_friend", p.getString("username"))
        assertEquals("", p.getString("rank_id"))
        assertTrue(p.has("rank_id"))
        assertTrue(p.getBoolean("like"))
        assertEquals(3, p.length())
    }

    @Test
    fun werunLikePassesRankIdAndUnlikeFlag() {
        val p = params(WalletRequests.werunLike("friend", "rank-9", false))
        assertEquals("rank-9", p.getString("rank_id"))
        assertFalse(p.getBoolean("like"))
    }

    @Test
    fun cardPackListHasEmptyParams() {
        val request = WalletRequests.cardPackList()
        assertEnvelope(request, "card_pack_list")
        assertEquals(0, params(request).length())
    }

    @Test
    fun werunHistorySendsOpAndUsername() {
        val p = params(WalletRequests.werunHistory("friend"))
        assertEnvelope(WalletRequests.werunHistory("friend"), "werun_ext_action")
        assertEquals("history", p.getString("op"))
        assertEquals("friend", p.getString("username"))
        assertEquals(2, p.length())
    }

    @Test
    fun werunFollowersSendsOnlyOp() {
        val request = WalletRequests.werunFollowers()
        assertEnvelope(request, "werun_ext_action")
        val p = params(request)
        assertEquals("followers", p.getString("op"))
        assertEquals(1, p.length())
    }

    @Test
    fun werunFollowSendsUsernameAndFlag() {
        val follow = WalletRequests.werunFollow("friend", true)
        assertEnvelope(follow, "werun_ext_action")
        assertEquals("follow", params(follow).getString("op"))
        assertEquals("friend", params(follow).getString("username"))
        assertTrue(params(follow).getBoolean("follow"))
        val unfollow = WalletRequests.werunFollow("friend", false)
        assertFalse(params(unfollow).getBoolean("follow"))
    }

    @Test
    fun werunStepListOmitsNullTimes() {
        val request = WalletRequests.werunStepList()
        assertEnvelope(request, "werun_ext_action")
        val p = params(request)
        assertEquals("step_list", p.getString("op"))
        assertFalse(p.has("begin_time"))
        assertFalse(p.has("end_time"))
        assertEquals(1, p.length())
    }

    @Test
    fun werunStepListIncludesProvidedTimes() {
        val p = params(WalletRequests.werunStepList(100L, 200L))
        assertEquals(100L, p.getLong("begin_time"))
        assertEquals(200L, p.getLong("end_time"))
    }

    @Test
    fun werunUploadStepSendsStepCount() {
        val request = WalletRequests.werunUploadStep(4321)
        assertEnvelope(request, "werun_ext_action")
        val p = params(request)
        assertEquals("upload_step", p.getString("op"))
        assertEquals(4321, p.getInt("step_count"))
        assertFalse(p.has("begin_time"))
        assertFalse(p.has("end_time"))
    }

    @Test
    fun werunUpdateCoverSendsUrlAndMotto() {
        val request = WalletRequests.werunUpdateCover("https://example.com/c.jpg", "加油")
        assertEnvelope(request, "werun_ext_action")
        val p = params(request)
        assertEquals("update_cover", p.getString("op"))
        assertEquals("https://example.com/c.jpg", p.getString("cover_url"))
        assertEquals("加油", p.getString("motto"))
    }

    @Test
    fun werunRankSettingUsesNumericFlag() {
        val on = WalletRequests.werunRankSetting(true)
        assertEnvelope(on, "werun_ext_action")
        assertEquals("rank_setting", params(on).getString("op"))
        assertEquals(1, params(on).getInt("flag"))
        assertEquals(0, params(WalletRequests.werunRankSetting(false)).getInt("flag"))
    }

    @Test
    fun allowedParamsMatchRustVariantFields() {
        assertEquals(setOf("rank_id"), WalletRequests.ALLOWED_PARAMS.getValue("werun_rank"))
        assertEquals(setOf("username"), WalletRequests.ALLOWED_PARAMS.getValue("werun_profile"))
        assertEquals(setOf("username", "rank_id", "like"), WalletRequests.ALLOWED_PARAMS.getValue("werun_like"))
        assertTrue(WalletRequests.ALLOWED_PARAMS.getValue("card_pack_list").isEmpty())
        assertEquals(
            setOf("op", "username", "cover_url", "motto", "flag", "follow", "begin_time", "end_time", "step_count"),
            WalletRequests.ALLOWED_PARAMS.getValue("werun_ext_action"),
        )
    }
}
