package dev.agentwechat.litetalk.profile

import org.json.JSONArray
import org.json.JSONObject

/**
 * 个人资料回执载荷，字段与 rust/crates/wechat-ext-compat/src/profile_ext.rs 的 OwnProfileInfo 一致（camelCase）。
 */
internal data class OwnProfile(
    val username: String,
    val alias: String,
    val nickname: String,
    val sex: Int,
    val country: String,
    val province: String,
    val city: String,
    val signature: String,
    val bindMobile: String,
    val bigHeadImgUrl: String?,
    val smallHeadImgUrl: String?,
    val patSuffix: String,
    val bindUin: Long,
    val status: Long,
    val pluginFlag: Long,
    val pluginSwitch: Long,
    val extStatus: Long,
    val extStatus2: Long,
    val discoveryPageCtrlFlag: Long,
    val snsFlag: Long,
    val snsBgimgId: String,
    val snsBgobjectId: Long,
    val snsFlagEx: Long,
    val snsPrivacyRecent: Long,
) {
    /** 展示用微信号：alias 为空时回退到账号本身。 */
    fun displayedAlias(account: String): String = alias.ifBlank { account }

    /** 头像地址：优先小图，其次大图。 */
    fun avatarUrl(): String? = smallHeadImgUrl?.takeIf { it.isNotBlank() } ?: bigHeadImgUrl?.takeIf { it.isNotBlank() }
}

/** 在线设备列表回执中的单台设备（OnlineDeviceEntry）。 */
internal data class OnlineDevice(
    val deviceType: Long,
    val onlineStatus: Long,
    val clientVersion: Long,
    val iconType: Long,
    val deviceName: String,
    val wording: String,
    val uuid: String?,
    val deviceHostName: String?,
    val deviceIdBase64: String?,
    val flag: Long,
    val stype: Long,
    val isLocked: Boolean,
    val showAutoLogin: Boolean,
    val autoLoginEnabled: Boolean,
    val bannerTitle: String,
)

/** 在线设备列表回执（OnlineDevicesReply）。 */
internal data class OnlineDevices(
    val onlineCount: Long,
    val devices: List<OnlineDevice>,
    val summaryText: String?,
)

/** 单台设备的服务器详情（ExtDeviceDetailInfo）。 */
internal data class ExtDeviceDetail(
    val extDeviceName: String,
    val extDeviceType: Long,
    val extDeviceOnline: Boolean,
    val enableExtDeviceAutoLogin: Boolean,
    val extDeviceLastLoginTime: Long,
    val extDeviceClientVersion: Long,
    val supportExtDeviceAutoLogin: Boolean,
    val extDeviceUuid: String,
    val wording: String,
)

/** 个人二维码载荷（PersonalQrCode）。 */
internal data class PersonalQrCode(
    val imageBase64: String,
    val style: Long,
    val footerWording: String?,
    val qrcodeUrl: String?,
)

/** 上传头像回执。 */
internal data class AvatarUpload(
    val bigHeadImgUrl: String?,
    val smallHeadImgUrl: String?,
) {
    fun preferredUrl(): String? = smallHeadImgUrl?.takeIf { it.isNotBlank() } ?: bigHeadImgUrl?.takeIf { it.isNotBlank() }
}

/** 电脑/网页登录确认信息（ExtDeviceLoginConfirmReply）。 */
internal data class LoginConfirmInfo(
    val op: String,
    val ok: Boolean,
    val deviceName: String,
    val title: String,
    val content: String,
    val warning: String,
    val buttonOk: String,
    val buttonCancel: String,
    val autoLoginTip: String,
    val needShowSyncMsgButton: Boolean,
    val loginClientVersion: Long,
    val iconType: Long,
    val expired: Boolean,
    val errorMessage: String?,
    val spamVerifyUrl: String?,
)

/** 登录确认操作回执：外层 ok 与内层 ok 任一为真即视为成功。 */
internal data class LoginConfirmOutcome(
    val ok: Boolean,
    val info: LoginConfirmInfo?,
) {
    val succeeded: Boolean get() = ok || (info?.ok == true)
}

/** 回执统一外壳：成功携带载荷，失败携带错误码或 Rust 的 Detail 中文说明。 */
internal sealed class ProfileResult<out T> {
    data class Ok<T>(val value: T) : ProfileResult<T>()
    data class Error(val message: String) : ProfileResult<Nothing>()
}

/** 回执解析（纯 JVM，不依赖 Android）。 */
internal object ProfileResponses {
    private const val KIND_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"
    const val ERROR_MALFORMED = "malformed_reply"
    const val ERROR_UNEXPECTED_KIND = "unexpected_kind"
    const val ERROR_INVALID_STATE = "invalid_state"

    /** 解析 mobile_feature 回执信封，取 mobileFeature 载荷。 */
    fun payload(reply: JSONObject): ProfileResult<JSONObject> {
        return when (reply.optString("kind")) {
            KIND_FEATURE -> {
                val payload = reply.optJSONObject("mobileFeature")
                if (payload == null) ProfileResult.Error(ERROR_MALFORMED) else ProfileResult.Ok(payload)
            }
            KIND_ERROR -> ProfileResult.Error(errorText(reply))
            else -> ProfileResult.Error(ERROR_UNEXPECTED_KIND)
        }
    }

    /** 错误回执中的错误描述；空串时回退为通用说明。 */
    fun errorText(reply: JSONObject): String {
        return reply.optString("error").takeIf { it.isNotBlank() } ?: ERROR_MALFORMED
    }

    private inline fun <T> parse(reply: JSONObject, parse: (JSONObject) -> T?): ProfileResult<T> {
        return when (val envelope = payload(reply)) {
            is ProfileResult.Ok -> {
                val value = parse(envelope.value)
                if (value == null) ProfileResult.Error(ERROR_MALFORMED) else ProfileResult.Ok(value)
            }
            is ProfileResult.Error -> envelope
        }
    }

    /** get_own_profile → {"ownProfile":{…}} */
    fun ownProfile(reply: JSONObject): ProfileResult<OwnProfile> = parse(reply) { p ->
        p.optJSONObject("ownProfile")?.let(::ownProfileFrom)
    }

    /** mod_own_profile / mod_pat_suffix / ext_device_action 等只返回 {"ok":true}。 */
    fun ok(reply: JSONObject): ProfileResult<Boolean> = parse(reply) { p ->
        if (p.has("ok") && !p.isNull("ok")) p.optBoolean("ok", false) else null
    }

    /** upload_hd_head_img → {"bigHeadImgUrl":…,"smallHeadImgUrl":…} */
    fun avatarUpload(reply: JSONObject): ProfileResult<AvatarUpload> = parse(reply) { p ->
        AvatarUpload(p.optStringOrNull("bigHeadImgUrl"), p.optStringOrNull("smallHeadImgUrl"))
    }

    /** get_online_info → {"onlineDevices":{…}} */
    fun onlineDevices(reply: JSONObject): ProfileResult<OnlineDevices> = parse(reply) { p ->
        p.optJSONObject("onlineDevices")?.let(::onlineDevicesFrom)
    }

    /** ext_device_action op=info → {"ok":true,"extDeviceInfo":{…}} */
    fun extDeviceDetail(reply: JSONObject): ProfileResult<ExtDeviceDetail> = parse(reply) { p ->
        p.optJSONObject("extDeviceInfo")?.let(::extDeviceDetailFrom)
    }

    /** privacy_switch_action → {"ok":bool} */
    fun privacySwitch(reply: JSONObject): ProfileResult<Boolean> = ok(reply)

    /** personal_qrcode → {"personalQrCode":{…}} */
    fun personalQrCode(reply: JSONObject): ProfileResult<PersonalQrCode> = parse(reply) { p ->
        p.optJSONObject("personalQrCode")?.let(::personalQrCodeFrom)
    }

    /** ext_device_login_confirm → {"extDeviceLoginConfirm":{…},"ok":bool} */
    fun loginConfirm(reply: JSONObject): ProfileResult<LoginConfirmOutcome> = parse(reply) { p ->
        val info = p.optJSONObject("extDeviceLoginConfirm")?.let(::loginConfirmInfoFrom)
        if (info == null && !p.has("ok")) null else LoginConfirmOutcome(p.optBoolean("ok", false), info)
    }

    private fun ownProfileFrom(o: JSONObject): OwnProfile = OwnProfile(
        username = o.optString("username"),
        alias = o.optString("alias"),
        nickname = o.optString("nickname"),
        sex = o.optInt("sex", 0),
        country = o.optString("country"),
        province = o.optString("province"),
        city = o.optString("city"),
        signature = o.optString("signature"),
        bindMobile = o.optString("bindMobile"),
        bigHeadImgUrl = o.optStringOrNull("bigHeadImgUrl"),
        smallHeadImgUrl = o.optStringOrNull("smallHeadImgUrl"),
        patSuffix = o.optString("patSuffix"),
        bindUin = o.optLong("bindUin", 0L),
        status = o.optLong("status", 0L),
        pluginFlag = o.optLong("pluginFlag", 0L),
        pluginSwitch = o.optLong("pluginSwitch", 0L),
        extStatus = o.optLong("extStatus", 0L),
        extStatus2 = o.optLong("extStatus2", 0L),
        discoveryPageCtrlFlag = o.optLong("discoveryPageCtrlFlag", 0L),
        snsFlag = o.optLong("snsFlag", 0L),
        snsBgimgId = o.optString("snsBgimgId"),
        snsBgobjectId = o.optLong("snsBgobjectId", 0L),
        snsFlagEx = o.optLong("snsFlagEx", 0L),
        snsPrivacyRecent = o.optLong("snsPrivacyRecent", 0L),
    )

    private fun onlineDevicesFrom(o: JSONObject): OnlineDevices = OnlineDevices(
        onlineCount = o.optLong("onlineCount", 0L),
        devices = o.optJSONArray("devices").objects().map(::onlineDeviceFrom),
        summaryText = o.optStringOrNull("summaryText"),
    )

    private fun onlineDeviceFrom(o: JSONObject): OnlineDevice = OnlineDevice(
        deviceType = o.optLong("deviceType", 0L),
        onlineStatus = o.optLong("onlineStatus", 0L),
        clientVersion = o.optLong("clientVersion", 0L),
        iconType = o.optLong("iconType", 0L),
        deviceName = o.optString("deviceName"),
        wording = o.optString("wording"),
        uuid = o.optStringOrNull("uuid"),
        deviceHostName = o.optStringOrNull("deviceHostName"),
        deviceIdBase64 = o.optStringOrNull("deviceIdBase64"),
        flag = o.optLong("flag", 0L),
        stype = o.optLong("stype", 0L),
        isLocked = o.optBoolean("isLocked", false),
        showAutoLogin = o.optBoolean("showAutoLogin", false),
        autoLoginEnabled = o.optBoolean("autoLoginEnabled", false),
        bannerTitle = o.optString("bannerTitle"),
    )

    private fun extDeviceDetailFrom(o: JSONObject): ExtDeviceDetail = ExtDeviceDetail(
        extDeviceName = o.optString("extDeviceName"),
        extDeviceType = o.optLong("extDeviceType", 0L),
        extDeviceOnline = o.optBoolean("extDeviceOnline", false),
        enableExtDeviceAutoLogin = o.optBoolean("enableExtDeviceAutoLogin", false),
        extDeviceLastLoginTime = o.optLong("extDeviceLastLoginTime", 0L),
        extDeviceClientVersion = o.optLong("extDeviceClientVersion", 0L),
        supportExtDeviceAutoLogin = o.optBoolean("supportExtDeviceAutoLogin", false),
        extDeviceUuid = o.optString("extDeviceUuid"),
        wording = o.optString("wording"),
    )

    private fun personalQrCodeFrom(o: JSONObject): PersonalQrCode = PersonalQrCode(
        imageBase64 = o.optString("imageBase64"),
        style = o.optLong("style", 0L),
        footerWording = o.optStringOrNull("footerWording")?.takeIf { it.isNotBlank() },
        qrcodeUrl = o.optStringOrNull("qrcodeUrl")?.takeIf { it.isNotBlank() },
    )

    private fun loginConfirmInfoFrom(o: JSONObject): LoginConfirmInfo = LoginConfirmInfo(
        op = o.optString("op"),
        ok = o.optBoolean("ok", false),
        deviceName = o.optString("deviceName"),
        title = o.optString("title"),
        content = o.optString("content"),
        warning = o.optString("warning"),
        buttonOk = o.optString("buttonOk"),
        buttonCancel = o.optString("buttonCancel"),
        autoLoginTip = o.optString("autoLoginTip"),
        needShowSyncMsgButton = o.optBoolean("needShowSyncMsgButton", false),
        loginClientVersion = o.optLong("loginClientVersion", 0L),
        iconType = o.optLong("iconType", 0L),
        expired = o.optBoolean("expired", false),
        errorMessage = o.optStringOrNull("errorMessage")?.takeIf { it.isNotBlank() },
        spamVerifyUrl = o.optStringOrNull("spamVerifyUrl")?.takeIf { it.isNotBlank() },
    )
}

/** 隐私开关的位掩码推导（与 iOS ServerPrivacyFlags 一致，置位含义见各字段注释）。 */
internal data class ServerPrivacyFlags(
    /** 加我为朋友时需要验证（status & 0x20）。 */
    val needVerifyFriend: Boolean,
    /** 向我推荐通讯录朋友（status & 0x100 置位表示关闭）。 */
    val recommendPhoneContacts: Boolean,
    /** 可通过微信号搜索到我（pluginSwitch & 0x200 置位表示关闭）。 */
    val findByWeChatID: Boolean,
    /** 可通过手机号搜索到我（status & 0x200 置位表示关闭）。 */
    val findByPhone: Boolean,
    /** 可通过 QQ 号搜索到我（status 的 0x8 或 0x10 任一置位表示关闭）。 */
    val findByQQ: Boolean,
    /** 可通过群聊添加我（extStatus & 0x1 置位表示关闭）。 */
    val addByGroup: Boolean,
    /** 可通过二维码添加我（extStatus & 0x2 置位表示关闭）。 */
    val addByQRCode: Boolean,
    /** 可通过名片添加我（extStatus & 0x4 置位表示关闭）。 */
    val addByCard: Boolean,
    /** 可通过其他方式添加我（extStatus2 的 1<<47 置位表示关闭）。 */
    val addByOther: Boolean,
) {
    /** 添加我的方式中已开启的数量（共 7 项，不含搜索方式）。 */
    val enabledAddMeCount: Int
        get() = listOf(addByGroup, addByQRCode, addByCard, addByOther).count { it } +
            listOf(findByWeChatID, findByPhone, findByQQ).count { it }

    companion object {
            private const val STATUS_NEED_VERIFY = 0x20L
            private const val STATUS_RECOMMEND_PHONE = 0x100L
            private const val STATUS_FIND_BY_PHONE = 0x200L
            private const val STATUS_FIND_BY_QQ_A = 0x8L
            private const val STATUS_FIND_BY_QQ_B = 0x10L
            private const val PLUGIN_FIND_BY_WECHAT_ID = 0x200L
            private const val EXT_ADD_BY_GROUP = 0x1L
            private const val EXT_ADD_BY_QRCODE = 0x2L
            private const val EXT_ADD_BY_CARD = 0x4L
            private const val EXT2_ADD_BY_OTHER = 1L shl 47

            fun fromProfile(p: OwnProfile): ServerPrivacyFlags = ServerPrivacyFlags(
                needVerifyFriend = (p.status and STATUS_NEED_VERIFY) != 0L,
                recommendPhoneContacts = (p.status and STATUS_RECOMMEND_PHONE) == 0L,
                findByWeChatID = (p.pluginSwitch and PLUGIN_FIND_BY_WECHAT_ID) == 0L,
                findByPhone = (p.status and STATUS_FIND_BY_PHONE) == 0L,
                findByQQ = (p.status and STATUS_FIND_BY_QQ_A) == 0L || (p.status and STATUS_FIND_BY_QQ_B) == 0L,
                addByGroup = (p.extStatus and EXT_ADD_BY_GROUP) == 0L,
                addByQRCode = (p.extStatus and EXT_ADD_BY_QRCODE) == 0L,
                addByCard = (p.extStatus and EXT_ADD_BY_CARD) == 0L,
                addByOther = (p.extStatus2 and EXT2_ADD_BY_OTHER) == 0L,
            )
        }
}

/** 发现页入口可见性（置位表示隐藏，与 iOS DiscoverVisibilityStore 一致）。 */
internal data class DiscoverVisibility(
    val showMoments: Boolean,
    val showChannels: Boolean,
    val showScan: Boolean,
    val showListen: Boolean,
    val showWeSee: Boolean,
    val showSearch: Boolean,
    val showMiniPrograms: Boolean,
) {
    companion object {
            private const val EXT_SCAN = 0x10_0000L
            private const val EXT_SEARCH = 0x20_0000L
            private const val EXT_APP_BRAND = 0x100_0000L
            private const val EXT_WE_SEE = 0x400_0000L
            private const val EXT_FINDER = 0x8_0000_0000L
            private const val EXT_FINDER_LIVE = 0x20_0000_0000_0000L
            private const val CTRL_TING = 0x8000L
            private const val PLUGIN_MOMENTS = 0x8000L

            fun fromProfile(p: OwnProfile): DiscoverVisibility = DiscoverVisibility(
                showMoments = (p.pluginFlag and PLUGIN_MOMENTS) == 0L,
                showChannels = (p.extStatus and EXT_FINDER) == 0L,
                showScan = (p.extStatus and EXT_SCAN) == 0L,
                showListen = (p.discoveryPageCtrlFlag and CTRL_TING) == 0L,
                showWeSee = (p.extStatus and EXT_WE_SEE) == 0L,
                showSearch = (p.extStatus and EXT_SEARCH) == 0L,
                showMiniPrograms = (p.extStatus and EXT_APP_BRAND) == 0L,
            )
        }
}

/** 按 op 乐观更新隐私开关（提交前先更新 UI，失败时由调用方回滚）。 */
internal fun ServerPrivacyFlags.withSwitch(op: String, enabled: Boolean): ServerPrivacyFlags = when (op) {
    "need_verify_friend" -> copy(needVerifyFriend = enabled)
    "recommend_phone_contacts" -> copy(recommendPhoneContacts = enabled)
    "find_by_wechat_id" -> copy(findByWeChatID = enabled)
    "find_by_phone" -> copy(findByPhone = enabled)
    "find_by_qq" -> copy(findByQQ = enabled)
    "add_by_group" -> copy(addByGroup = enabled)
    "add_by_qrcode" -> copy(addByQRCode = enabled)
    "add_by_card" -> copy(addByCard = enabled)
    "add_by_other" -> copy(addByOther = enabled)
    else -> this
}

/** 按 op 乐观更新发现页入口可见性。 */
internal fun DiscoverVisibility.withEntry(op: String, enabled: Boolean): DiscoverVisibility = when (op) {
    "discover_moments" -> copy(showMoments = enabled)
    "discover_finder" -> copy(showChannels = enabled)
    "discover_scan" -> copy(showScan = enabled)
    "discover_ting" -> copy(showListen = enabled)
    "discover_wesee" -> copy(showWeSee = enabled)
    "discover_search" -> copy(showSearch = enabled)
    "discover_appbrand" -> copy(showMiniPrograms = enabled)
    else -> this
}

/** 纯文本工具：签名长度单位、拍一拍字节数、手机号掩码。 */
internal object ProfileText {
    const val MAX_SIGNATURE_UNITS = 60
    const val MAX_PAT_SUFFIX_BYTES = 16

    /** 签名显示长度：ASCII 码点计 1，其它码点计 2（与 iOS signatureDisplayUnits 一致，代理对算一个码点）。 */
    fun signatureDisplayUnits(text: String): Int {
        var units = 0
        var index = 0
        while (index < text.length) {
            val codePoint = Character.codePointAt(text, index)
            units += if (codePoint < 0x80) 1 else 2
            index += Character.charCount(codePoint)
        }
        return units
    }

    /** 拍一拍后缀去空白后的 UTF-8 字节数。 */
    fun patSuffixBytes(text: String): Int = text.trim().toByteArray(Charsets.UTF_8).size

    /** 手机号掩码：长度 ≥7 时前 3 位 + ****** + 后 2 位，否则原样返回。 */
    fun maskedMobile(raw: String): String {
        val value = raw.trim()
        if (value.length < 7) return value
        return value.take(3) + "******" + value.takeLast(2)
    }
}

/** org.json 取值扩展（容忍 null 与缺失）。 */
internal fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key)
}

internal fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return buildList(length()) {
        for (i in 0 until length()) {
            optJSONObject(i)?.let(::add)
        }
    }
}

/** 头像图片的纯逻辑判断（不依赖 Android，便于 JVM 单测）。 */
internal object ProfileImage {
    /** Rust 侧 upload_hd_head_img 的输入上限：10 MiB。 */
    const val MAX_INPUT_BYTES = 10 * 1024 * 1024

    /** 是否为 PNG 文件头。 */
    fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in magic.indices) if (bytes[i] != magic[i]) return false
        return true
    }

    /** 是否为 JPEG 文件头。 */
    fun isJpeg(bytes: ByteArray): Boolean {
        return bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
    }

    /**
     * 是否可以把原始字节直接交给 Rust：PNG/JPEG 且不超过 10 MiB。
     * 其它格式（或过大）需要先在本地缩转成 JPEG。
     */
    fun isRawUploadable(bytes: ByteArray): Boolean {
        return bytes.isNotEmpty() && bytes.size <= MAX_INPUT_BYTES && (isPng(bytes) || isJpeg(bytes))
    }
}
