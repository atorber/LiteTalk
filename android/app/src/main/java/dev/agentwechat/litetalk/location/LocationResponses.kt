package dev.agentwechat.litetalk.location

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject

/** 位置请求回执解析的结果：成功值或失败 code（错误字符串）。 */
internal sealed interface LocationOutcome<out T> {
    data class Success<T>(val value: T) : LocationOutcome<T>
    data class Failure(val code: String) : LocationOutcome<Nothing>
}

internal object LocationErrorCodes {
    /** 回执不是预期的 mobileFeature 形状。 */
    const val MALFORMED: String = "malformed_reply"
    const val UNEXPECTED_KIND: String = "unexpected_kind"
    const val UNKNOWN: String = "unknown"
    /** SendLocation 回执 accepted == false。 */
    const val NOT_ACCEPTED: String = "location_not_accepted"
    /** TrackRoomEnter 回执 trackRoomId 缺失或为空。 */
    const val EMPTY_TRACK_ROOM_ID: String = "empty_track_room_id"
    const val POI_KEYWORD_TOO_LONG: String = "poi_keyword_too_long"
    const val EMPTY_RECIPIENT: String = "empty_recipient"
    const val INVALID_SELECTION: String = "invalid_location_selection"
}

/**
 * 回执解析。全部是纯 Kotlin + org.json，宿主单元测试可直接覆盖。
 *
 * 回执外层形如 {"kind":"mobileFeature","mobileFeature":{...}}；
 * kind == "error" 时宿主通常已抛异常，这里仍防御性地抽出 error 文本。
 */
internal object LocationResponses {
    fun parseSendLocation(reply: JSONObject?): LocationOutcome<LocationSendResult> {
        val payload = when (val envelope = locationEnvelope(reply)) {
            is LocationOutcome.Failure -> return envelope
            is LocationOutcome.Success -> envelope.value
        }
        val send = payload.objectField("locationSend")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        val accepted = send.boolField("accepted")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        return LocationOutcome.Success(
            LocationSendResult(
                accepted = accepted,
                serverId = send.stringField("serverId") ?: "",
                xml = send.stringField("xml") ?: "",
            ),
        )
    }

    fun parsePoiList(reply: JSONObject?): LocationOutcome<PoiListResult> {
        val payload = when (val envelope = locationEnvelope(reply)) {
            is LocationOutcome.Failure -> return envelope
            is LocationOutcome.Success -> envelope.value
        }
        val poiList = payload.objectField("poiList")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        val rawItems = poiList.arrayField("items")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        val items = rawItems.objects().mapNotNull(::parsePoiItem)
        return LocationOutcome.Success(
            PoiListResult(items = items, isEnd = poiList.boolField("isEnd") ?: false),
        )
    }

    fun parseTrackRoomId(reply: JSONObject?): LocationOutcome<String> {
        val payload = when (val envelope = locationEnvelope(reply)) {
            is LocationOutcome.Failure -> return envelope
            is LocationOutcome.Success -> envelope.value
        }
        val roomId = payload.stringField("trackRoomId")?.trim().orEmpty()
        if (roomId.isEmpty()) return LocationOutcome.Failure(LocationErrorCodes.EMPTY_TRACK_ROOM_ID)
        return LocationOutcome.Success(roomId)
    }

    fun parseTrackRoomState(reply: JSONObject?): LocationOutcome<TrackRoomState> {
        val payload = when (val envelope = locationEnvelope(reply)) {
            is LocationOutcome.Failure -> return envelope
            is LocationOutcome.Success -> envelope.value
        }
        val state = payload.objectField("trackRoomState")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        val participants = state.arrayField("participants")?.objects()?.mapNotNull(::parseTrackParticipant).orEmpty()
        return LocationOutcome.Success(
            TrackRoomState(
                trackRoomId = state.stringField("trackRoomId") ?: "",
                onlineUserCount = state.intField("onlineUserCount") ?: 0,
                refreshIntervalSecs = state.intField("refreshIntervalSecs") ?: 0,
                participants = participants,
            ),
        )
    }

    fun parseTrackRoomExit(reply: JSONObject?): LocationOutcome<TrackRoomExitResult> {
        val payload = when (val envelope = locationEnvelope(reply)) {
            is LocationOutcome.Failure -> return envelope
            is LocationOutcome.Success -> envelope.value
        }
        val exited = payload.boolField("trackRoomExited")
            ?: return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        return LocationOutcome.Success(
            TrackRoomExitResult(exited = exited, destroyed = payload.boolField("destroyed") ?: false),
        )
    }

    private fun parsePoiItem(raw: JSONObject): PoiItem? {
        val name = raw.stringField("name") ?: return null
        val address = raw.stringField("address") ?: return null
        val latitude = raw.numberField("latitude") ?: return null
        val longitude = raw.numberField("longitude") ?: return null
        if (!LocationPoint(latitude, longitude).isValid) return null
        return PoiItem(
            name = name,
            address = address,
            latitude = latitude,
            longitude = longitude,
            poiId = raw.stringField("poiId"),
        )
    }

    private fun parseTrackParticipant(raw: JSONObject): TrackParticipant? {
        val username = raw.stringField("username") ?: return null
        val latitude = raw.numberField("latitude") ?: return null
        val longitude = raw.numberField("longitude") ?: return null
        if (!LocationPoint(latitude, longitude).isValid) return null
        val heading = raw.numberField("heading") ?: 0.0
        return TrackParticipant(username, latitude, longitude, heading)
    }
}

private val SNAKE_CASE_CODE = Regex("^[a-z0-9_]+$")

/**
 * 把 Rust / 宿主返回的 error 字符串翻译成可展示的文案。
 * `classify_mobile_error` 多数时候直接返回中文句子（原样展示）；
 * 少数纯 code 做映射，未知 code 回退到通用文案。
 */
internal fun locationErrorMessage(code: String): String {
    val raw = code.trim()
    return when (raw) {
        "" -> tr("位置请求失败，请稍后重试。")
        LocationErrorCodes.NOT_ACCEPTED -> tr("微信未接受该位置消息")
        LocationErrorCodes.EMPTY_TRACK_ROOM_ID -> tr("未能获取共享房间 ID")
        LocationErrorCodes.MALFORMED, LocationErrorCodes.UNEXPECTED_KIND ->
            tr("位置服务返回了无法识别的结果，请稍后重试。")
        LocationErrorCodes.POI_KEYWORD_TOO_LONG -> tr("搜索关键词过长，请稍微缩短后重试。")
        LocationErrorCodes.EMPTY_RECIPIENT -> tr("请先填写接收人。")
        LocationErrorCodes.INVALID_SELECTION -> tr("请选择有效的位置。")
        else -> if (SNAKE_CASE_CODE.matches(raw)) tr("位置请求失败，请稍后重试。") else raw
    }
}

/** 宿主 call 抛出的异常消息（通常是中文）或通用回退文案。 */
internal fun locationThrowableMessage(error: Throwable): String =
    error.message?.trim()?.takeIf { it.isNotEmpty() } ?: tr("位置请求失败，请稍后重试。")

private fun locationEnvelope(reply: JSONObject?): LocationOutcome<JSONObject> {
    if (reply == null) return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
    return when (reply.optString("kind", "")) {
        "mobileFeature" -> {
            val payload = reply.objectField("mobileFeature")
            if (payload == null) LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
            else LocationOutcome.Success(payload)
        }
        "error" -> LocationOutcome.Failure(reply.errorCode())
        "" -> LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
        else -> LocationOutcome.Failure(LocationErrorCodes.UNEXPECTED_KIND)
    }
}

private fun JSONObject.errorCode(): String {
    val error = stringField("error")?.trim().orEmpty()
    if (error.isNotEmpty()) return error
    val code = stringField("code")?.trim().orEmpty()
    if (code.isNotEmpty()) return code
    val message = stringField("message")?.trim().orEmpty()
    return message.ifEmpty { LocationErrorCodes.UNKNOWN }
}

private fun JSONObject.stringField(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? String
}

private fun JSONObject.boolField(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? Boolean
}

private fun JSONObject.objectField(key: String): JSONObject? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? JSONObject
}

private fun JSONObject.arrayField(key: String): JSONArray? {
    if (!has(key) || isNull(key)) return null
    return opt(key) as? JSONArray
}

private fun JSONObject.numberField(key: String): Double? {
    if (!has(key) || isNull(key)) return null
    val value = (opt(key) as? Number)?.toDouble() ?: return null
    return value.takeIf { it.isFinite() }
}

private fun JSONObject.intField(key: String): Int? = numberField(key)?.toInt()

private fun JSONArray.objects(): List<JSONObject> =
    (0 until length()).mapNotNull { opt(it) as? JSONObject }
