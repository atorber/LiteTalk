package dev.agentwechat.litetalk.radar

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject

/** 雷达请求使用的坐标。Android 版未接入系统定位，坐标由用户在界面中填写。 */
internal data class RadarCoordinates(
    val longitude: Float,
    val latitude: Float,
) {
    val isValid: Boolean
        get() = longitude.isFinite() && latitude.isFinite() &&
            longitude in -180f..180f && latitude in -90f..90f
}

internal fun parseRadarCoordinates(longitudeText: String, latitudeText: String): RadarCoordinates? {
    val longitude = longitudeText.trim().toFloatOrNull() ?: return null
    val latitude = latitudeText.trim().toFloatOrNull() ?: return null
    val coordinates = RadarCoordinates(longitude, latitude)
    return coordinates.takeIf { it.isValid }
}

/** RadarMemberSummary（serde camelCase）的 Kotlin 投影。 */
internal data class RadarMember(
    val username: String,
    val distance: Long,
    val nickname: String,
    val smallImgUrl: String,
    val encodeUsername: String,
    val antispamTicket: String,
) {
    /** 去重、已发送标记与头像缓存用的稳定键：优先微信号，其次雷达临时标识。 */
    val targetKey: String get() = username.ifBlank { encodeUsername }
    val displayName: String get() = nickname.ifBlank { targetKey }
}

internal data class RadarSearchReply(
    val ok: Boolean,
    val ticket: String?,
    val opCode: Int,
    val members: List<RadarMember>,
    val detail: String?,
)

internal object RadarRequests {
    const val ACTION = "mobile_feature"
    const val FEATURE = "radar_search_action"
    const val OP_SCAN = 1
    const val OP_STOP = 2
    const val DEFAULT_PRECISION = 50
    const val INITIAL_SCAN_DELAY_MS = 350L
    const val SCAN_INTERVAL_MS = 4000L

    /**
     * mobile_feature 信封：feature 名必须是 MobileFeatureCommand::RadarSearchAction 的 snake_case，
     * params 只能包含变体字段 op_code / longitude / latitude / precision（serde deny_unknown_fields）。
     * 不填 generation / account：宿主 bindFeatureRequest 会自动补 generation。
     */
    fun search(
        opCode: Int,
        longitude: Float,
        latitude: Float,
        precision: Int? = DEFAULT_PRECISION,
    ): JSONObject {
        val params = JSONObject()
            .put("op_code", opCode)
            .put("longitude", longitude.toDouble())
            .put("latitude", latitude.toDouble())
        if (precision != null) params.put("precision", precision)
        return JSONObject()
            .put("action", ACTION)
            .put("feature", FEATURE)
            .put("params", params)
    }

    fun scan(coordinates: RadarCoordinates): JSONObject =
        search(OP_SCAN, coordinates.longitude, coordinates.latitude)

    /** 停止雷达：只在本次会话曾经成功开始雷达后发送 op_code=2。 */
    fun stop(coordinates: RadarCoordinates): JSONObject =
        search(OP_STOP, coordinates.longitude, coordinates.latitude)
}

internal fun radarDistanceText(distance: Long): String = tr("距离约 {0} 米", distance)

internal object RadarResponses {
    /** 解析 {"kind":"mobileFeature","mobileFeature":{"radarSearch":<RadarSearchReply>,"ok":true}}。 */
    fun search(reply: JSONObject): RadarCallResult<RadarSearchReply> {
        radarReplyFailure(reply)?.let { return it }
        if (reply.optString("kind") != "mobileFeature") {
            return RadarCallResult.Failure("unexpected_kind")
        }
        val payload = reply.optJSONObject("mobileFeature")
            ?: return RadarCallResult.Failure("malformed_reply")
        val value = payload.optJSONObject("radarSearch")
            ?: return RadarCallResult.Failure("malformed_reply")
        val array = value.optJSONArray("members") ?: JSONArray()
        val members = ArrayList<RadarMember>(array.length())
        for (index in 0 until array.length()) {
            val member = array.optJSONObject(index) ?: continue
            val username = member.radarText("username").orEmpty()
            val encodeUsername = member.radarText("encodeUsername").orEmpty()
            // 与 Rust 解码一致：两个身份键都为空的成员无法操作，直接略过。
            if (username.isEmpty() && encodeUsername.isEmpty()) continue
            members.add(
                RadarMember(
                    username = username,
                    distance = member.optLong("distance", 0L),
                    nickname = member.radarText("nickname").orEmpty(),
                    smallImgUrl = member.radarText("smallImgUrl").orEmpty(),
                    encodeUsername = encodeUsername,
                    antispamTicket = member.radarText("antispamTicket").orEmpty(),
                )
            )
        }
        return RadarCallResult.Ok(
            RadarSearchReply(
                ok = value.optBoolean("ok", payload.optBoolean("ok", false)),
                ticket = value.radarText("ticket"),
                opCode = value.optInt("opCode", 0),
                members = members,
                detail = value.radarText("detail"),
            )
        )
    }
}

/** org.json 的 optString 会把 JSON null 读成 "null"；这里按字段类型做一次干净读取。 */
internal fun JSONObject.radarText(key: String): String? {
    val raw = opt(key) ?: return null
    if (raw == JSONObject.NULL) return null
    return (raw as? String)?.takeIf { it.isNotBlank() }
}
