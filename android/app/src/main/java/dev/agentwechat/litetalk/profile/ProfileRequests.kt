package dev.agentwechat.litetalk.profile

import org.json.JSONObject
import java.net.URI

/**
 * 资料相关的本地校验结果。
 */
internal enum class ProfileValidationError {
    /** 签名超过 60 个显示单位。 */
    SIGNATURE_TOO_LONG,
    /** 拍一拍后缀超过 16 字节。 */
    PAT_SUFFIX_TOO_LONG,
}

/**
 * 个人资料修改：只保留相对原值真正发生变化的字段。
 * 与 MobileFeatureCommand::ModOwnProfile 的字段一一对应（Option 类型，None 不发送）。
 */
internal data class ProfileChanges(
    val nickname: String?,
    val signature: String?,
    val sex: Int?,
    val country: String?,
    val province: String?,
    val city: String?,
) {
    val isEmpty: Boolean
        get() = nickname == null && signature == null && sex == null &&
            country == null && province == null && city == null

    companion object {
        /** 比较草稿与原值，返回仅含变化字段（字符串去空白后比较）的修改集。 */
        fun between(
            original: OwnProfile,
            nickname: String,
            signature: String,
            sex: Int,
            country: String,
            province: String,
            city: String,
        ): ProfileChanges {
            val trimmedNickname = nickname.trim()
            val trimmedSignature = signature.trim()
            val trimmedCountry = country.trim()
            val trimmedProvince = province.trim()
            val trimmedCity = city.trim()
            return ProfileChanges(
                nickname = trimmedNickname.takeIf { it != original.nickname },
                signature = trimmedSignature.takeIf { it != original.signature },
                sex = sex.takeIf { it != original.sex },
                country = trimmedCountry.takeIf { it != original.country },
                province = trimmedProvince.takeIf { it != original.province },
                city = trimmedCity.takeIf { it != original.city },
            )
        }
    }
}

/**
 * 资料相关请求构造与纯逻辑（不依赖 Android，便于 JVM 单测）。
 * 外层信封固定为 {"action":"mobile_feature","feature":"<name>","params":{…}}；
 * generation 与 account 由宿主注入，这里不加。
 */
internal object ProfileRequests {
    const val ACTION = "mobile_feature"

    /** 默认在线信息语言，与 iOS 一致。 */
    const val DEFAULT_LANGUAGE = "zh_CN"

    /** 个人二维码样式：炫彩为 994，经典传 1（Rust 侧非 0/994 即 Classic）。 */
    const val QR_STYLE_COLORFUL = 994L
    const val QR_STYLE_CLASSIC = 1L

    private const val FEATURE_GET_OWN_PROFILE = "get_own_profile"
    private const val FEATURE_MOD_OWN_PROFILE = "mod_own_profile"
    private const val FEATURE_MOD_PAT_SUFFIX = "mod_pat_suffix"
    private const val FEATURE_UPLOAD_HD_HEAD_IMG = "upload_hd_head_img"
    private const val FEATURE_GET_ONLINE_INFO = "get_online_info"
    private const val FEATURE_EXT_DEVICE_ACTION = "ext_device_action"
    private const val FEATURE_PRIVACY_SWITCH_ACTION = "privacy_switch_action"
    private const val FEATURE_EXT_DEVICE_LOGIN_CONFIRM = "ext_device_login_confirm"
    private const val FEATURE_PERSONAL_QRCODE = "personal_qrcode"

    private const val OP_INFO = "info"
    private const val OP_LOGOUT = "logout"
    private const val OP_LOCK = "lock"
    private const val OP_UNLOCK = "unlock"
    private const val OP_AUTOLOGIN = "autologin"
    private const val OP_MUTE = "mute"

    private const val OP_GET = "get"
    private const val OP_OK = "ok"
    private const val OP_CANCEL = "cancel"

    private const val BIT_MASK_DEFAULT = 0x8000L

    /** 发现页入口管理项（op → 中文名称 tr 键），顺序与 iOS 一致。 */
    val DISCOVER_OPS: List<String> = listOf(
        "discover_moments",
        "discover_finder",
        "discover_scan",
        "discover_ting",
        "discover_wesee",
        "discover_search",
        "discover_appbrand",
    )

    /** 朋友圈可见范围可选小时数（全部/三天/一个月/半年）。 */
    val SNS_RECENT_HOURS: List<Long> = listOf(0L, 72L, 720L, 4320L)

    private fun feature(name: String, params: JSONObject): JSONObject {
        return JSONObject()
            .put("action", ACTION)
            .put("feature", name)
            .put("params", params)
    }

    private fun params(vararg entries: Pair<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in entries) {
            when (value) {
                null -> Unit
                is String -> out.put(key, value)
                is Long -> out.put(key, value)
                is Int -> out.put(key, value)
                is Boolean -> out.put(key, value)
                else -> out.put(key, value)
            }
        }
        return out
    }

    /** get_own_profile → {"ownProfile":{…}} */
    fun getOwnProfile(): JSONObject = feature(FEATURE_GET_OWN_PROFILE, JSONObject())

    /** mod_own_profile：只带非空字段，未修改的字段不发送。 */
    fun modOwnProfile(changes: ProfileChanges): JSONObject {
        return feature(
            FEATURE_MOD_OWN_PROFILE,
            params(
                "nickname" to changes.nickname,
                "signature" to changes.signature,
                "country" to changes.country,
                "province" to changes.province,
                "city" to changes.city,
                "sex" to changes.sex,
            ),
        )
    }

    /** mod_pat_suffix{suffix}，后缀先去空白。 */
    fun modPatSuffix(suffix: String): JSONObject {
        return feature(FEATURE_MOD_PAT_SUFFIX, params("suffix" to suffix.trim()))
    }

    /** upload_hd_head_img{jpeg_base64} */
    fun uploadHdHeadImg(jpegBase64: String): JSONObject {
        return feature(FEATURE_UPLOAD_HD_HEAD_IMG, params("jpeg_base64" to jpegBase64))
    }

    /** get_online_info{language} */
    fun getOnlineInfo(language: String = DEFAULT_LANGUAGE): JSONObject {
        return feature(FEATURE_GET_ONLINE_INFO, params("language" to language))
    }

    /** ext_device_action op=info{uuid}，读取单台设备详情。 */
    fun extDeviceInfo(uuid: String): JSONObject {
        require(uuid.isNotBlank()) { "uuid must not be blank" }
        return feature(FEATURE_EXT_DEVICE_ACTION, params("op" to OP_INFO, "uuid" to uuid))
    }

    /** ext_device_action op=logout{device_type, client_version, uuid?} */
    fun extDeviceLogout(deviceType: Long, clientVersion: Long, uuid: String?): JSONObject {
        return feature(
            FEATURE_EXT_DEVICE_ACTION,
            params("op" to OP_LOGOUT, "device_type" to deviceType, "client_version" to clientVersion, "uuid" to uuid),
        )
    }

    /** ext_device_action op=lock/unlock{device_type, uuid?} */
    fun extDeviceLock(deviceType: Long, uuid: String?, locked: Boolean): JSONObject {
        return feature(
            FEATURE_EXT_DEVICE_ACTION,
            params("op" to (if (locked) OP_UNLOCK else OP_LOCK), "device_type" to deviceType, "uuid" to uuid),
        )
    }

    /** ext_device_action op=autologin{client_version, enabled, uuid?, device_id_base64?} */
    fun extDeviceAutoLogin(
        clientVersion: Long,
        enabled: Boolean,
        uuid: String?,
        deviceIdBase64: String?,
    ): JSONObject {
        return feature(
            FEATURE_EXT_DEVICE_ACTION,
            params(
                "op" to OP_AUTOLOGIN,
                "client_version" to clientVersion,
                "enabled" to enabled,
                "uuid" to uuid,
                "device_id_base64" to deviceIdBase64,
            ),
        )
    }

    /** ext_device_action op=mute{enabled}（enabled=true 表示关闭手机通知）。 */
    fun extDeviceMute(enabled: Boolean): JSONObject {
        return feature(FEATURE_EXT_DEVICE_ACTION, params("op" to OP_MUTE, "enabled" to enabled))
    }

    /**
     * privacy_switch_action{op, enabled, bit_mask?, bit_val?}。
     * discover_moments 需 bit_mask=0x8000；discover_ting 需 bit_mask=0x8000 且 bit_val=discoveryPageCtrlFlag。
     */
    fun privacyDiscover(op: String, enabled: Boolean, bitMask: Long? = null, bitVal: Long? = null): JSONObject {
        return feature(
            FEATURE_PRIVACY_SWITCH_ACTION,
            params("op" to op, "enabled" to enabled, "bit_mask" to bitMask, "bit_val" to bitVal),
        )
    }

    /**
     * 发现页入口开关：discover_moments 带 bit_mask=0x8000；
     * discover_ting 带 bit_mask=0x8000 且 bit_val 取当前 discoveryPageCtrlFlag。
     */
    fun privacyDiscoverEntry(op: String, enabled: Boolean, profile: OwnProfile): JSONObject = when (op) {
        "discover_moments" -> privacyDiscover(op, enabled, BIT_MASK_DEFAULT, null)
        "discover_ting" -> privacyDiscover(op, enabled, BIT_MASK_DEFAULT, profile.discoveryPageCtrlFlag)
        else -> privacyDiscover(op, enabled)
    }

    fun privacySwitch(op: String, enabled: Boolean): JSONObject {
        return feature(FEATURE_PRIVACY_SWITCH_ACTION, params("op" to op, "enabled" to enabled))
    }

    /**
     * sns_recent_scope：begin_min 取 0/72/720/4320，其余字段原样回传服务器给的值。
     */
    fun privacySnsRecentScope(hours: Long, profile: OwnProfile): JSONObject {
        require(hours in SNS_RECENT_HOURS) { "invalid sns recent hours: $hours" }
        return feature(
            FEATURE_PRIVACY_SWITCH_ACTION,
            params(
                "op" to "sns_recent_scope",
                "begin_min" to hours,
                "sns_flag" to profile.snsFlag,
                "sns_bgimg_id" to profile.snsBgimgId,
                "sns_bgobject_id" to profile.snsBgobjectId,
                "sns_flag_ex" to profile.snsFlagEx,
            ),
        )
    }

    /** privacy_switch_action op=disturb{enabled, begin_min, end_min}（当日分钟数）。 */
    fun privacyDisturb(enabled: Boolean, beginMinute: Int, endMinute: Int): JSONObject {
        require(beginMinute in 0..1439 && endMinute in 0..1439) { "invalid disturb minute" }
        return feature(
            FEATURE_PRIVACY_SWITCH_ACTION,
            params(
                "op" to "disturb",
                "enabled" to enabled,
                "begin_min" to beginMinute,
                "end_min" to endMinute,
            ),
        )
    }

    /**
     * ext_device_login_confirm{op:"get"/"ok"/"cancel", login_url, sync_msg, enable_auto_login}。
     */
    fun extDeviceLoginConfirm(
        op: String,
        loginURL: String,
        syncMsg: Boolean = false,
        enableAutoLogin: Boolean = false,
    ): JSONObject {
        require(op == OP_GET || op == OP_OK || op == OP_CANCEL) { "invalid login confirm op: $op" }
        require(loginURL.isNotBlank()) { "login_url must not be blank" }
        return feature(
            FEATURE_EXT_DEVICE_LOGIN_CONFIRM,
            params(
                "op" to op,
                "login_url" to loginURL,
                "sync_msg" to syncMsg,
                "enable_auto_login" to enableAutoLogin,
            ),
        )
    }

    /** personal_qrcode{style, reset, current_url?} */
    fun personalQrcode(style: Long, reset: Boolean = false, currentUrl: String? = null): JSONObject {
        return feature(
            FEATURE_PERSONAL_QRCODE,
            params("style" to style, "reset" to reset, "current_url" to currentUrl?.takeIf { it.isNotBlank() }),
        )
    }

    /** 默认二维码样式值：炫彩 994、经典 1。 */
    fun qrStyle(colorful: Boolean): Long = if (colorful) QR_STYLE_COLORFUL else QR_STYLE_CLASSIC

    /** 电脑/网页登录二维码的判定（与 iOS QRKind.classify 一致）：http(s) 且 host 为 login.weixin.qq.com / login.wechat.com，路径以 /l/ 开头。 */
    fun isDesktopLoginUrl(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        if (host != "login.weixin.qq.com" && host != "login.wechat.com") return false
        return uri.path?.startsWith("/l/") == true
    }

    /** 免打扰时段的本地时间解析："HH:mm" → 当日分钟数，非法返回 null。 */
    fun parseMinuteOfDay(text: String): Int? {
        val match = Regex("^(\\d{1,2}):(\\d{2})$").find(text.trim()) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    /** 当日分钟数格式化为 "HH:mm"。 */
    fun formatMinuteOfDay(minute: Int): String {
        val clamped = minute.coerceIn(0, 1439)
        return String.format("%02d:%02d", clamped / 60, clamped % 60)
    }
}
