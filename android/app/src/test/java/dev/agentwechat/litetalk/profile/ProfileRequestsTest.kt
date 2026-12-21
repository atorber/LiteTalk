package dev.agentwechat.litetalk.profile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 请求构造：信封、feature 名与参数字段必须与 Rust MobileFeatureCommand 完全一致。 */
class ProfileRequestsTest {
    private fun params(request: JSONObject): JSONObject = request.getJSONObject("params")

    @Test
    fun envelopeHasNoGenerationOrAccount() {
        val request = ProfileRequests.getOwnProfile()
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("get_own_profile", request.getString("feature"))
        assertEquals(0, request.getJSONObject("params").length())
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
    }

    @Test
    fun getOwnProfileIsEmptyParams() {
        val request = ProfileRequests.getOwnProfile()
        assertEquals(0, params(request).length())
    }

    @Test
    fun modOwnProfileOnlyIncludesChangedFields() {
        val original = sampleProfile()
        val changes = ProfileChanges.between(original, " 新名字 ", original.signature, original.sex, original.country, original.province, original.city)
        assertEquals("新名字", changes.nickname)
        assertNull(changes.signature)
        assertNull(changes.sex)
        assertNull(changes.country)
        val p = params(ProfileRequests.modOwnProfile(changes))
        assertEquals("新名字", p.getString("nickname"))
        assertFalse(p.has("signature"))
        assertFalse(p.has("sex"))
        assertFalse(p.has("country"))
        assertFalse(p.has("province"))
        assertFalse(p.has("city"))
    }

    @Test
    fun changesEmptyWhenEverythingMatchesAfterTrim() {
        val original = sampleProfile()
        val changes = ProfileChanges.between(original, "  ${original.nickname} ", " ${original.signature} ", original.sex, " ${original.country} ", original.province, original.city)
        assertTrue(changes.isEmpty)
    }

    @Test
    fun modOwnProfileIncludesSexAndRegion() {
        val original = sampleProfile()
        val changes = ProfileChanges.between(original, original.nickname, original.signature, 2, "美国", "加州", "洛杉矶")
        val p = params(ProfileRequests.modOwnProfile(changes))
        assertEquals(2, p.getInt("sex"))
        assertEquals("美国", p.getString("country"))
        assertEquals("加州", p.getString("province"))
        assertEquals("洛杉矶", p.getString("city"))
    }

    @Test
    fun modPatSuffixTrimsSuffix() {
        val p = params(ProfileRequests.modPatSuffix("  头  "))
        assertEquals("头", p.getString("suffix"))
        assertEquals(1, p.length())
    }

    @Test
    fun uploadHdHeadImgUsesJpegBase64() {
        val request = ProfileRequests.uploadHdHeadImg("QUJD")
        assertEquals("upload_hd_head_img", request.getString("feature"))
        assertEquals("QUJD", params(request).getString("jpeg_base64"))
    }

    @Test
    fun getOnlineInfoDefaultsToZhCn() {
        val request = ProfileRequests.getOnlineInfo()
        assertEquals("get_online_info", request.getString("feature"))
        assertEquals("zh_CN", params(request).getString("language"))
    }

    @Test
    fun extDeviceInfoOnlyHasOpAndUuid() {
        val p = params(ProfileRequests.extDeviceInfo("uuid-1"))
        assertEquals("info", p.getString("op"))
        assertEquals("uuid-1", p.getString("uuid"))
        assertEquals(2, p.length())
    }

    @Test
    fun extDeviceLockUsesLockAndUnlockOps() {
        assertEquals("lock", params(ProfileRequests.extDeviceLock(14, "u", false)).getString("op"))
        assertEquals("unlock", params(ProfileRequests.extDeviceLock(14, "u", true)).getString("op"))
        assertEquals(14, params(ProfileRequests.extDeviceLock(14, "u", false)).getInt("device_type"))
    }

    @Test
    fun extDeviceLogoutIncludesVersionAndUuid() {
        val p = params(ProfileRequests.extDeviceLogout(14, 12345, "u-9"))
        assertEquals("logout", p.getString("op"))
        assertEquals(14, p.getInt("device_type"))
        assertEquals(12345, p.getInt("client_version"))
        assertEquals("u-9", p.getString("uuid"))
    }

    @Test
    fun extDeviceAutoLoginFields() {
        val p = params(ProfileRequests.extDeviceAutoLogin(100, true, "u", "ZGV2"))
        assertEquals("autologin", p.getString("op"))
        assertEquals(100, p.getInt("client_version"))
        assertTrue(p.getBoolean("enabled"))
        assertEquals("u", p.getString("uuid"))
        assertEquals("ZGV2", p.getString("device_id_base64"))
    }

    @Test
    fun extDeviceAutoLoginOmitsNullOptionalFields() {
        val p = params(ProfileRequests.extDeviceAutoLogin(100, false, null, null))
        assertFalse(p.has("uuid"))
        assertFalse(p.has("device_id_base64"))
    }

    @Test
    fun extDeviceMuteHasOnlyOpAndEnabled() {
        val p = params(ProfileRequests.extDeviceMute(true))
        assertEquals("mute", p.getString("op"))
        assertTrue(p.getBoolean("enabled"))
        assertEquals(2, p.length())
    }

    @Test
    fun privacySwitchHasOpAndEnabled() {
        val request = ProfileRequests.privacySwitch("need_verify_friend", true)
        assertEquals("privacy_switch_action", request.getString("feature"))
        val p = params(request)
        assertEquals("need_verify_friend", p.getString("op"))
        assertTrue(p.getBoolean("enabled"))
        assertEquals(2, p.length())
    }

    @Test
    fun discoverMomentsCarriesBitMaskOnly() {
        val p = params(ProfileRequests.privacyDiscoverEntry("discover_moments", false, sampleProfile()))
        assertEquals("discover_moments", p.getString("op"))
        assertFalse(p.getBoolean("enabled"))
        assertEquals(0x8000L, p.getLong("bit_mask"))
        assertFalse(p.has("bit_val"))
    }

    @Test
    fun discoverTingCarriesBitMaskAndDiscoveryPageCtrlFlag() {
        val p = params(ProfileRequests.privacyDiscoverEntry("discover_ting", true, sampleProfile()))
        assertEquals(0x8000L, p.getLong("bit_mask"))
        assertEquals(0x37L, p.getLong("bit_val"))
    }

    @Test
    fun otherDiscoverEntryHasOnlyOpAndEnabled() {
        val p = params(ProfileRequests.privacyDiscoverEntry("discover_scan", true, sampleProfile()))
        assertEquals(2, p.length())
    }

    @Test
    fun snsRecentScopeCarriesAllServerFields() {
        val profile = sampleProfile().copy(snsFlag = 11L, snsBgimgId = "bg", snsBgobjectId = 22L, snsFlagEx = 33L)
        val p = params(ProfileRequests.privacySnsRecentScope(720, profile))
        assertEquals("sns_recent_scope", p.getString("op"))
        assertEquals(720L, p.getLong("begin_min"))
        assertEquals(11L, p.getLong("sns_flag"))
        assertEquals("bg", p.getString("sns_bgimg_id"))
        assertEquals(22L, p.getLong("sns_bgobject_id"))
        assertEquals(33L, p.getLong("sns_flag_ex"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun snsRecentScopeRejectsUnknownHours() {
        ProfileRequests.privacySnsRecentScope(48, sampleProfile())
    }

    @Test
    fun disturbCarriesMinutes() {
        val p = params(ProfileRequests.privacyDisturb(true, 22 * 60, 7 * 60))
        assertEquals("disturb", p.getString("op"))
        assertTrue(p.getBoolean("enabled"))
        assertEquals(1320, p.getInt("begin_min"))
        assertEquals(420, p.getInt("end_min"))
    }

    @Test
    fun loginConfirmGetAlwaysCarriesAllFourParams() {
        val p = params(ProfileRequests.extDeviceLoginConfirm("get", "https://login.weixin.qq.com/l/abc"))
        assertEquals("get", p.getString("op"))
        assertEquals("https://login.weixin.qq.com/l/abc", p.getString("login_url"))
        assertFalse(p.getBoolean("sync_msg"))
        assertFalse(p.getBoolean("enable_auto_login"))
        assertEquals(4, p.length())
    }

    @Test
    fun loginConfirmOkCarriesUserChoices() {
        val p = params(ProfileRequests.extDeviceLoginConfirm("ok", "https://login.weixin.qq.com/l/abc", true, true))
        assertEquals("ok", p.getString("op"))
        assertTrue(p.getBoolean("sync_msg"))
        assertTrue(p.getBoolean("enable_auto_login"))
    }

    @Test
    fun loginConfirmRejectsUnknownOp() {
        var threw = false
        try {
            ProfileRequests.extDeviceLoginConfirm("other", "https://login.weixin.qq.com/l/abc")
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun personalQrcodeOmitsBlankCurrentUrl() {
        val p = params(ProfileRequests.personalQrcode(994, false, null))
        assertEquals(994L, p.getLong("style"))
        assertFalse(p.getBoolean("reset"))
        assertFalse(p.has("current_url"))
    }

    @Test
    fun personalQrcodeCarriesCurrentUrlOnReset() {
        val p = params(ProfileRequests.personalQrcode(1, true, "https://example.invalid/qr"))
        assertEquals(1L, p.getLong("style"))
        assertTrue(p.getBoolean("reset"))
        assertEquals("https://example.invalid/qr", p.getString("current_url"))
    }

    @Test
    fun qrStyleMapping() {
        assertEquals(994L, ProfileRequests.qrStyle(true))
        assertEquals(1L, ProfileRequests.qrStyle(false))
    }

    @Test
    fun parseMinuteOfDay() {
        assertEquals(1320, ProfileRequests.parseMinuteOfDay("22:00"))
        assertEquals(420, ProfileRequests.parseMinuteOfDay("07:00"))
        assertEquals(0, ProfileRequests.parseMinuteOfDay("00:00"))
        assertEquals(1439, ProfileRequests.parseMinuteOfDay("23:59"))
        assertNull(ProfileRequests.parseMinuteOfDay("24:00"))
        assertNull(ProfileRequests.parseMinuteOfDay("22:60"))
        assertNull(ProfileRequests.parseMinuteOfDay("abc"))
    }

    @Test
    fun formatMinuteOfDay() {
        assertEquals("22:00", ProfileRequests.formatMinuteOfDay(1320))
        assertEquals("07:00", ProfileRequests.formatMinuteOfDay(420))
        assertEquals("00:00", ProfileRequests.formatMinuteOfDay(0))
    }

    @Test
    fun desktopLoginUrlClassification() {
        assertTrue(ProfileRequests.isDesktopLoginUrl("https://login.weixin.qq.com/l/abc123"))
        assertTrue(ProfileRequests.isDesktopLoginUrl("http://login.wechat.com/l/abc123"))
        assertFalse(ProfileRequests.isDesktopLoginUrl("https://login.weixin.qq.com/cgi-bin/abc"))
        assertFalse(ProfileRequests.isDesktopLoginUrl("https://example.invalid/l/abc123"))
        assertFalse(ProfileRequests.isDesktopLoginUrl("weixin://login.weixin.qq.com/l/abc"))
        assertFalse(ProfileRequests.isDesktopLoginUrl("not a url"))
        assertFalse(ProfileRequests.isDesktopLoginUrl(""))
    }

    companion object {
        internal fun sampleProfile(): OwnProfile = OwnProfile(
            username = "wxid_test",
            alias = "alice",
            nickname = "Alice",
            sex = 1,
            country = "中国",
            province = "广东",
            city = "深圳",
            signature = "hi",
            bindMobile = "13800138000",
            bigHeadImgUrl = "https://example.invalid/big.jpg",
            smallHeadImgUrl = null,
            patSuffix = "",
            bindUin = 0L,
            status = 0L,
            pluginFlag = 0L,
            pluginSwitch = 0L,
            extStatus = 0L,
            extStatus2 = 0L,
            discoveryPageCtrlFlag = 0x37L,
            snsFlag = 0L,
            snsBgimgId = "",
            snsBgobjectId = 0L,
            snsFlagEx = 0L,
            snsPrivacyRecent = 0L,
        )
    }
}
