package dev.agentwechat.litetalk.profile

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回执解析、位掩码推导与纯文本逻辑的单测（不依赖 Android）。 */
class ProfileModelsTest {
    private fun envelope(payload: JSONObject): JSONObject =
        JSONObject().put("kind", "mobileFeature").put("mobileFeature", payload)

    private fun error(code: String): JSONObject = JSONObject().put("kind", "error").put("error", code)

    private fun profileWith(
        status: Long = 0L,
        pluginFlag: Long = 0L,
        pluginSwitch: Long = 0L,
        extStatus: Long = 0L,
        extStatus2: Long = 0L,
        discoveryPageCtrlFlag: Long = 0L,
    ): OwnProfile = ProfileRequestsTest.sampleProfile().copy(
        status = status,
        pluginFlag = pluginFlag,
        pluginSwitch = pluginSwitch,
        extStatus = extStatus,
        extStatus2 = extStatus2,
        discoveryPageCtrlFlag = discoveryPageCtrlFlag,
    )

    @Test
    fun parseOwnProfileAllFields() {
        val payload = JSONObject()
            .put("ownProfile", JSONObject()
                .put("username", "wxid_test")
                .put("alias", "alice")
                .put("nickname", "Alice")
                .put("sex", 1)
                .put("country", "中国")
                .put("province", "广东")
                .put("city", "深圳")
                .put("signature", "hi")
                .put("bindMobile", "13800138000")
                .put("bigHeadImgUrl", "https://example.invalid/big.jpg")
                .put("smallHeadImgUrl", JSONObject.NULL)
                .put("patSuffix", "头")
                .put("bindUin", 12345L)
                .put("status", 32L)
                .put("pluginFlag", 32768L)
                .put("pluginSwitch", 512L)
                .put("extStatus", 1048576L)
                .put("extStatus2", 140737488355328L)
                .put("discoveryPageCtrlFlag", 32768L)
                .put("snsFlag", 7L)
                .put("snsBgimgId", "bg")
                .put("snsBgobjectId", 22L)
                .put("snsFlagEx", 33L)
                .put("snsPrivacyRecent", 720L))
        val result = ProfileResponses.ownProfile(envelope(payload))
        assertTrue(result is ProfileResult.Ok)
        val profile = (result as ProfileResult.Ok).value
        assertEquals("wxid_test", profile.username)
        assertEquals("alice", profile.alias)
        assertEquals("Alice", profile.nickname)
        assertEquals(1, profile.sex)
        assertEquals("广东", profile.province)
        assertEquals("hi", profile.signature)
        assertEquals("13800138000", profile.bindMobile)
        assertEquals("https://example.invalid/big.jpg", profile.bigHeadImgUrl)
        assertNull(profile.smallHeadImgUrl)
        assertEquals("头", profile.patSuffix)
        assertEquals(12345L, profile.bindUin)
        assertEquals(32L, profile.status)
        assertEquals(32768L, profile.pluginFlag)
        assertEquals(512L, profile.pluginSwitch)
        assertEquals(1048576L, profile.extStatus)
        assertEquals(140737488355328L, profile.extStatus2)
        assertEquals(32768L, profile.discoveryPageCtrlFlag)
        assertEquals(7L, profile.snsFlag)
        assertEquals("bg", profile.snsBgimgId)
        assertEquals(22L, profile.snsBgobjectId)
        assertEquals(33L, profile.snsFlagEx)
        assertEquals(720L, profile.snsPrivacyRecent)
    }

    @Test
    fun parseOwnProfileMissingOptionalFieldsUsesDefaults() {
        val payload = JSONObject().put("ownProfile", JSONObject().put("nickname", "Bob"))
        val result = ProfileResponses.ownProfile(envelope(payload))
        assertTrue(result is ProfileResult.Ok)
        val profile = (result as ProfileResult.Ok).value
        assertEquals("Bob", profile.nickname)
        assertEquals("", profile.username)
        assertEquals(0, profile.sex)
        assertEquals(0L, profile.status)
        assertNull(profile.bigHeadImgUrl)
    }

    @Test
    fun errorEnvelopeReturnsMessage() {
        val result = ProfileResponses.ownProfile(error("busy"))
        assertTrue(result is ProfileResult.Error)
        assertEquals("busy", (result as ProfileResult.Error).message)
    }

    @Test
    fun errorEnvelopeCanCarryChineseDetail() {
        val detail = "个性签名不能超过 60 个字符（30 个汉字）"
        val result = ProfileResponses.ok(error(detail))
        assertEquals(detail, (result as ProfileResult.Error).message)
    }

    @Test
    fun unexpectedKindIsReported() {
        val result = ProfileResponses.ownProfile(JSONObject().put("kind", "somethingElse"))
        assertEquals(ProfileResponses.ERROR_UNEXPECTED_KIND, (result as ProfileResult.Error).message)
    }

    @Test
    fun mobileFeatureWithoutOwnProfileIsMalformed() {
        val result = ProfileResponses.ownProfile(envelope(JSONObject().put("ok", true)))
        assertEquals(ProfileResponses.ERROR_MALFORMED, (result as ProfileResult.Error).message)
    }

    @Test
    fun okParsesTrueAndFalse() {
        val yes = ProfileResponses.ok(envelope(JSONObject().put("ok", true)))
        assertEquals(true, (yes as ProfileResult.Ok).value)
        val no = ProfileResponses.ok(envelope(JSONObject().put("ok", false)))
        assertEquals(false, (no as ProfileResult.Ok).value)
    }

    @Test
    fun okMissingFieldIsMalformed() {
        val result = ProfileResponses.ok(envelope(JSONObject()))
        assertEquals(ProfileResponses.ERROR_MALFORMED, (result as ProfileResult.Error).message)
    }

    @Test
    fun avatarUploadPrefersSmallHeadUrl() {
        val payload = JSONObject()
            .put("bigHeadImgUrl", "https://example.invalid/big.jpg")
            .put("smallHeadImgUrl", "https://example.invalid/small.jpg")
        val upload = (ProfileResponses.avatarUpload(envelope(payload)) as ProfileResult.Ok).value
        assertEquals("https://example.invalid/small.jpg", upload.preferredUrl())
        assertEquals("https://example.invalid/big.jpg", upload.bigHeadImgUrl)
    }

    @Test
    fun avatarUploadFallsBackToBigHeadUrl() {
        val payload = JSONObject().put("bigHeadImgUrl", "https://example.invalid/big.jpg")
        val upload = (ProfileResponses.avatarUpload(envelope(payload)) as ProfileResult.Ok).value
        assertEquals("https://example.invalid/big.jpg", upload.preferredUrl())
    }

    @Test
    fun onlineDevicesParsesCountAndDevices() {
        val devices = JSONArray()
            .put(JSONObject()
                .put("deviceType", 14)
                .put("onlineStatus", 1)
                .put("clientVersion", 100)
                .put("iconType", 2)
                .put("deviceName", "Mac")
                .put("wording", "在线")
                .put("uuid", "u-1")
                .put("deviceHostName", "mac-host")
                .put("deviceIdBase64", "ZGV2")
                .put("flag", 0)
                .put("stype", 1)
                .put("isLocked", true)
                .put("showAutoLogin", true)
                .put("autoLoginEnabled", false)
                .put("bannerTitle", "banner"))
            .put(JSONObject().put("deviceType", 2).put("deviceName", "Linux"))
        val payload = JSONObject().put("onlineDevices", JSONObject()
            .put("onlineCount", 2)
            .put("devices", devices)
            .put("summaryText", "2 devices"))
        val result = ProfileResponses.onlineDevices(envelope(payload))
        val data = (result as ProfileResult.Ok).value
        assertEquals(2L, data.onlineCount)
        assertEquals(2, data.devices.size)
        assertEquals("2 devices", data.summaryText)
        val first = data.devices[0]
        assertEquals(14L, first.deviceType)
        assertEquals(2L, first.iconType)
        assertEquals("Mac", first.deviceName)
        assertEquals("u-1", first.uuid)
        assertEquals("mac-host", first.deviceHostName)
        assertEquals("ZGV2", first.deviceIdBase64)
        assertTrue(first.isLocked)
        assertTrue(first.showAutoLogin)
        assertFalse(first.autoLoginEnabled)
        assertEquals("banner", first.bannerTitle)
        assertNull(data.devices[1].uuid)
    }

    @Test
    fun onlineDevicesWithEmptyArray() {
        val payload = JSONObject().put("onlineDevices", JSONObject().put("onlineCount", 0).put("devices", JSONArray()))
        val data = (ProfileResponses.onlineDevices(envelope(payload)) as ProfileResult.Ok).value
        assertEquals(0L, data.onlineCount)
        assertTrue(data.devices.isEmpty())
        assertNull(data.summaryText)
    }

    @Test
    fun extDeviceDetailParses() {
        val payload = JSONObject().put("ok", true).put("extDeviceInfo", JSONObject()
            .put("extDeviceName", "ExtMac")
            .put("extDeviceType", 2)
            .put("extDeviceOnline", true)
            .put("enableExtDeviceAutoLogin", true)
            .put("extDeviceLastLoginTime", 1700000000L)
            .put("extDeviceClientVersion", 200)
            .put("supportExtDeviceAutoLogin", true)
            .put("extDeviceUuid", "ext-u")
            .put("wording", "online"))
        val detail = (ProfileResponses.extDeviceDetail(envelope(payload)) as ProfileResult.Ok).value
        assertEquals("ExtMac", detail.extDeviceName)
        assertEquals(2L, detail.extDeviceType)
        assertTrue(detail.extDeviceOnline)
        assertTrue(detail.enableExtDeviceAutoLogin)
        assertEquals(1700000000L, detail.extDeviceLastLoginTime)
        assertEquals(200L, detail.extDeviceClientVersion)
        assertTrue(detail.supportExtDeviceAutoLogin)
        assertEquals("ext-u", detail.extDeviceUuid)
    }

    @Test
    fun extDeviceDetailMissingIsMalformed() {
        val result = ProfileResponses.extDeviceDetail(envelope(JSONObject().put("ok", true)))
        assertEquals(ProfileResponses.ERROR_MALFORMED, (result as ProfileResult.Error).message)
    }

    @Test
    fun privacySwitchParsesOkBoolean() {
        val result = ProfileResponses.privacySwitch(envelope(JSONObject().put("ok", true)))
        assertEquals(true, (result as ProfileResult.Ok).value)
    }

    @Test
    fun personalQrCodeParses() {
        val payload = JSONObject().put("personalQrCode", JSONObject()
            .put("imageBase64", "aGVsbG8=")
            .put("style", 994)
            .put("footerWording", "扫一扫上面的二维码图案，加我为朋友。")
            .put("qrcodeUrl", "https://example.invalid/qr.png"))
        val qr = (ProfileResponses.personalQrCode(envelope(payload)) as ProfileResult.Ok).value
        assertEquals("aGVsbG8=", qr.imageBase64)
        assertEquals(994L, qr.style)
        assertEquals("扫一扫上面的二维码图案，加我为朋友。", qr.footerWording)
        assertEquals("https://example.invalid/qr.png", qr.qrcodeUrl)
    }

    @Test
    fun personalQrCodeBlankOptionalFieldsBecomeNull() {
        val payload = JSONObject().put("personalQrCode", JSONObject()
            .put("imageBase64", "")
            .put("style", 1)
            .put("footerWording", "  ")
            .put("qrcodeUrl", ""))
        val qr = (ProfileResponses.personalQrCode(envelope(payload)) as ProfileResult.Ok).value
        assertNull(qr.footerWording)
        assertNull(qr.qrcodeUrl)
    }

    @Test
    fun loginConfirmGetSuccess() {
        val payload = JSONObject().put("ok", true).put("extDeviceLoginConfirm", JSONObject()
            .put("op", "get")
            .put("ok", true)
            .put("deviceName", "MacBook")
            .put("title", "MacBook 登录确认")
            .put("content", "你的电脑正在登录微信")
            .put("warning", "如非本人操作请取消")
            .put("buttonOk", "登录")
            .put("buttonCancel", "取消登录")
            .put("autoLoginTip", "自动登录该设备")
            .put("needShowSyncMsgButton", true)
            .put("loginClientVersion", 123)
            .put("iconType", 2)
            .put("expired", false))
        val outcome = (ProfileResponses.loginConfirm(envelope(payload)) as ProfileResult.Ok).value
        assertTrue(outcome.ok)
        assertTrue(outcome.succeeded)
        val info = outcome.info!!
        assertEquals("MacBook", info.deviceName)
        assertEquals("MacBook 登录确认", info.title)
        assertEquals("登录", info.buttonOk)
        assertEquals("取消登录", info.buttonCancel)
        assertTrue(info.needShowSyncMsgButton)
        assertEquals("自动登录该设备", info.autoLoginTip)
        assertEquals(123L, info.loginClientVersion)
        assertEquals(2L, info.iconType)
        assertFalse(info.expired)
        assertNull(info.errorMessage)
        assertNull(info.spamVerifyUrl)
    }

    @Test
    fun loginConfirmExpiredCarriesErrorMessage() {
        val payload = JSONObject().put("ok", false).put("extDeviceLoginConfirm", JSONObject()
            .put("ok", false)
            .put("expired", true)
            .put("errorMessage", "二维码已过期")
            .put("spamVerifyUrl", "https://example.invalid/verify"))
        val outcome = (ProfileResponses.loginConfirm(envelope(payload)) as ProfileResult.Ok).value
        assertFalse(outcome.succeeded)
        val info = outcome.info!!
        assertTrue(info.expired)
        assertEquals("二维码已过期", info.errorMessage)
        assertEquals("https://example.invalid/verify", info.spamVerifyUrl)
    }

    @Test
    fun loginConfirmOuterOkWithoutInfoStillParses() {
        val payload = JSONObject().put("ok", true)
        val outcome = (ProfileResponses.loginConfirm(envelope(payload)) as ProfileResult.Ok).value
        assertTrue(outcome.ok)
        assertNull(outcome.info)
        assertTrue(outcome.succeeded)
    }

    @Test
    fun serverPrivacyFlagsAllEnabledWhenBitsCleared() {
        val flags = ServerPrivacyFlags.fromProfile(profileWith())
        assertFalse(flags.needVerifyFriend)
        assertTrue(flags.recommendPhoneContacts)
        assertTrue(flags.findByWeChatID)
        assertTrue(flags.findByPhone)
        assertTrue(flags.findByQQ)
        assertTrue(flags.addByGroup)
        assertTrue(flags.addByQRCode)
        assertTrue(flags.addByCard)
        assertTrue(flags.addByOther)
        assertEquals(7, flags.enabledAddMeCount)
    }

    @Test
    fun serverPrivacyFlagsBitsMeanDisabled() {
        val flags = ServerPrivacyFlags.fromProfile(profileWith(
            status = 0x20L or 0x100L or 0x200L,
            pluginSwitch = 0x200L,
            extStatus = 0x1L or 0x2L or 0x4L,
            extStatus2 = 1L shl 47,
        ))
        assertTrue(flags.needVerifyFriend)
        assertFalse(flags.recommendPhoneContacts)
        assertFalse(flags.findByWeChatID)
        assertFalse(flags.findByPhone)
        assertTrue(flags.findByQQ)
        assertFalse(flags.addByGroup)
        assertFalse(flags.addByQRCode)
        assertFalse(flags.addByCard)
        assertFalse(flags.addByOther)
        assertEquals(1, flags.enabledAddMeCount)
    }

    @Test
    fun findByQQDisabledOnlyWhenBothBitsSet() {
        assertTrue(ServerPrivacyFlags.fromProfile(profileWith(status = 0x8L)).findByQQ)
        assertTrue(ServerPrivacyFlags.fromProfile(profileWith(status = 0x10L)).findByQQ)
        assertFalse(ServerPrivacyFlags.fromProfile(profileWith(status = 0x8L or 0x10L)).findByQQ)
        assertTrue(ServerPrivacyFlags.fromProfile(profileWith(status = 0x20L)).findByQQ)
        assertFalse(ServerPrivacyFlags.fromProfile(profileWith(status = 0x20L or 0x8L or 0x10L)).findByQQ)
    }

    @Test
    fun withSwitchUpdatesOnlyTheTargetFlag() {
        val base = ServerPrivacyFlags.fromProfile(profileWith())
        val updated = base.withSwitch("need_verify_friend", true)
        assertTrue(updated.needVerifyFriend)
        assertEquals(7, updated.enabledAddMeCount)
        assertTrue(updated.findByPhone)
        assertEquals(base, base.withSwitch("unknown_op", true))
    }

    @Test
    fun discoverVisibilityAllShownWhenBitsCleared() {
        val v = DiscoverVisibility.fromProfile(profileWith())
        assertTrue(v.showMoments)
        assertTrue(v.showChannels)
        assertTrue(v.showScan)
        assertTrue(v.showListen)
        assertTrue(v.showWeSee)
        assertTrue(v.showSearch)
        assertTrue(v.showMiniPrograms)
    }

    @Test
    fun discoverVisibilityBitsHideEntries() {
        val v = DiscoverVisibility.fromProfile(profileWith(
            pluginFlag = 0x8000L,
            extStatus = 0x10_0000L or 0x20_0000L or 0x100_0000L or 0x400_0000L or 0x8_0000_0000L,
            discoveryPageCtrlFlag = 0x8000L,
        ))
        assertFalse(v.showMoments)
        assertFalse(v.showChannels)
        assertFalse(v.showScan)
        assertFalse(v.showListen)
        assertFalse(v.showWeSee)
        assertFalse(v.showSearch)
        assertFalse(v.showMiniPrograms)
    }

    @Test
    fun discoverVisibilityFinderLiveBitDoesNotAffectChannels() {
        val v = DiscoverVisibility.fromProfile(profileWith(extStatus = 0x20_0000_0000_0000L))
        assertTrue(v.showChannels)
    }

    @Test
    fun withEntryUpdatesTargetVisibility() {
        val base = DiscoverVisibility.fromProfile(profileWith())
        assertFalse(base.withEntry("discover_scan", false).showScan)
        assertTrue(base.withEntry("discover_scan", false).showSearch)
        assertEquals(base, base.withEntry("unknown_op", false))
    }

    @Test
    fun signatureDisplayUnitsCountsAsciiAndNonAscii() {
        assertEquals(3, ProfileText.signatureDisplayUnits("abc"))
        assertEquals(4, ProfileText.signatureDisplayUnits("中文"))
        assertEquals(2, ProfileText.signatureDisplayUnits("😀"))
        assertEquals(60, ProfileText.signatureDisplayUnits("a".repeat(30) + "汉".repeat(15)))
        assertEquals(61, ProfileText.signatureDisplayUnits("a".repeat(30) + "汉".repeat(15) + "x"))
        assertEquals(0, ProfileText.signatureDisplayUnits(""))
    }

    @Test
    fun patSuffixBytesCountsUtf8AfterTrim() {
        assertEquals(3, ProfileText.patSuffixBytes(" 中 "))
        assertEquals(0, ProfileText.patSuffixBytes("   "))
        assertEquals(15, ProfileText.patSuffixBytes("五个汉字测"))
        assertEquals(18, ProfileText.patSuffixBytes("五个汉字测试"))
        assertEquals(16, ProfileText.patSuffixBytes("a".repeat(16)))
        assertEquals(17, ProfileText.patSuffixBytes("a".repeat(17)))
    }

    @Test
    fun maskedMobileFormatsLongNumbers() {
        assertEquals("138******00", ProfileText.maskedMobile("13800138000"))
        assertEquals("123******67", ProfileText.maskedMobile("1234567"))
        assertEquals("123456", ProfileText.maskedMobile("123456"))
        assertEquals("", ProfileText.maskedMobile("   "))
    }

    @Test
    fun imageMagicSniffing() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertTrue(ProfileImage.isPng(png))
        assertFalse(ProfileImage.isPng(jpeg))
        assertTrue(ProfileImage.isJpeg(jpeg))
        assertFalse(ProfileImage.isJpeg(png))
        assertTrue(ProfileImage.isRawUploadable(png))
        assertTrue(ProfileImage.isRawUploadable(jpeg))
        assertFalse(ProfileImage.isRawUploadable(byteArrayOf(1, 2, 3)))
        assertFalse(ProfileImage.isRawUploadable(ByteArray(0)))
    }

    @Test
    fun imageOverInputLimitIsNotRawUploadable() {
        val big = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(ProfileImage.MAX_INPUT_BYTES)
        assertFalse(ProfileImage.isRawUploadable(big))
    }

    @Test
    fun changesBetweenDetectsEachField() {
        val original = ProfileRequestsTest.sampleProfile()
        val changed = ProfileChanges.between(original, original.nickname, "new", 2, "美国", "加州", "洛杉矶")
        assertNull(changed.nickname)
        assertEquals("new", changed.signature)
        assertEquals(2, changed.sex)
        assertEquals("美国", changed.country)
        assertEquals("加州", changed.province)
        assertEquals("洛杉矶", changed.city)
        assertFalse(changed.isEmpty)
    }

    @Test
    fun changesBetweenTrimsWhitespaceBeforeComparing() {
        val original = ProfileRequestsTest.sampleProfile()
        assertTrue(ProfileChanges.between(original, " Alice ", " hi ", 1, " 中国 ", "广东 ", " 深圳").isEmpty)
    }

    @Test
    fun ownProfileHelpers() {
        val profile = ProfileRequestsTest.sampleProfile()
        assertEquals("alice", profile.displayedAlias("acct"))
        assertEquals("https://example.invalid/big.jpg", profile.avatarUrl())
        assertEquals("acct", profile.copy(alias = "  ").displayedAlias("acct"))
        assertEquals("https://example.invalid/small.jpg", profile.copy(smallHeadImgUrl = "https://example.invalid/small.jpg").avatarUrl())
    }

    @Test
    fun validateLocalRejectsTooLongInputs() {
        assertNull(validateLocal("abc", "后缀"))
        assertEquals(ProfileValidationError.SIGNATURE_TOO_LONG, validateLocal("a".repeat(61), ""))
        assertEquals(ProfileValidationError.PAT_SUFFIX_TOO_LONG, validateLocal("", "a".repeat(17)))
        assertEquals(ProfileValidationError.SIGNATURE_TOO_LONG, validateLocal("a".repeat(61), "a".repeat(17)))
    }
}
