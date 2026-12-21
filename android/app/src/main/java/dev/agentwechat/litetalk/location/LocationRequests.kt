package dev.agentwechat.litetalk.location

import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * 位置 / 实时位置共享的 mobile_feature 请求构造。
 *
 * 每个请求都是 `mobile_feature` 信封，feature 名与 params 键来自
 * rust/crates/protocol-bridge/src/mobile_features.rs 的 MobileFeatureCommand 变体（serde deny_unknown_fields）。
 * generation 由宿主 bindFeatureRequest 注入，这里绝不写入 generation / account。
 */
internal object LocationRequests {
    const val ACTION_MOBILE_FEATURE: String = "mobile_feature"
    const val FEATURE_SEND_LOCATION: String = "send_location"
    const val FEATURE_GET_POI_LIST: String = "get_poi_list"
    const val FEATURE_TRACK_ROOM_ENTER: String = "track_room_enter"
    const val FEATURE_TRACK_ROOM_REFRESH: String = "track_room_refresh"
    const val FEATURE_TRACK_ROOM_EXIT: String = "track_room_exit"

    /** iOS LocationPickerSheet 固定发送 scale: 16。 */
    const val DEFAULT_SCALE: Int = 16

    /** Rust GetPoiList 对 keyword trim 后的 byte 长度上限。 */
    const val MAX_POI_KEYWORD_BYTES: Int = 128

    private fun envelope(feature: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION_MOBILE_FEATURE)
            .put("feature", feature)
            .put("params", params)

    private fun requirePoint(latitude: Double, longitude: Double) {
        require(LocationPoint(latitude, longitude).isValid) { "location coordinates out of range" }
    }

    /** `SendLocation`：向 recipient 发送一条静态位置消息。 */
    fun sendLocation(
        recipient: String,
        latitude: Double,
        longitude: Double,
        name: String,
        address: String = "",
        scale: Int = DEFAULT_SCALE,
        poiId: String? = null,
        operationId: String? = null,
    ): JSONObject {
        require(recipient.isNotBlank()) { "recipient is required" }
        requirePoint(latitude, longitude)
        val params = JSONObject()
            .put("recipient", recipient)
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("scale", scale)
            .put("name", name)
            .put("address", address)
            .put("poi_id", poiId ?: JSONObject.NULL)
            .put("operation_id", operationId ?: JSONObject.NULL)
        return envelope(FEATURE_SEND_LOCATION, params)
    }

    /** `GetPoiList`：按地图中心搜索附近地点，keyword 可为空。 */
    fun getPoiList(latitude: Double, longitude: Double, keyword: String = ""): JSONObject {
        requirePoint(latitude, longitude)
        val trimmed = keyword.trim()
        require(trimmed.toByteArray(Charsets.UTF_8).size <= MAX_POI_KEYWORD_BYTES) { "poi keyword too long" }
        val params = JSONObject()
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("keyword", trimmed)
        return envelope(FEATURE_GET_POI_LIST, params)
    }

    /** 与 Rust 相同的 keyword 长度判定（trim 后 UTF-8 字节数）。 */
    fun poiKeywordTooLong(keyword: String): Boolean =
        keyword.trim().toByteArray(Charsets.UTF_8).size > MAX_POI_KEYWORD_BYTES

    /** `TrackRoomEnter`：加入群聊的实时位置共享房间，回执 trackRoomId。 */
    fun trackRoomEnter(chatName: String): JSONObject {
        require(chatName.isNotBlank()) { "chat_name is required" }
        return envelope(FEATURE_TRACK_ROOM_ENTER, JSONObject().put("chat_name", chatName))
    }

    /** `TrackRoomRefresh`：上报自己的坐标与朝向；首次 refresh_type = 1，之后 0。 */
    fun trackRoomRefresh(
        trackRoomId: String,
        latitude: Double,
        longitude: Double,
        heading: Double = 0.0,
        refreshType: Int = 0,
    ): JSONObject {
        require(trackRoomId.isNotBlank()) { "track_room_id is required" }
        requirePoint(latitude, longitude)
        require(heading.isFinite()) { "heading must be finite" }
        val params = JSONObject()
            .put("track_room_id", trackRoomId)
            .put("latitude", latitude)
            .put("longitude", longitude)
            .put("heading", heading)
            .put("refresh_type", refreshType)
        return envelope(FEATURE_TRACK_ROOM_REFRESH, params)
    }

    /** `TrackRoomExit`：退出实时位置共享房间。 */
    fun trackRoomExit(trackRoomId: String): JSONObject {
        require(trackRoomId.isNotBlank()) { "track_room_id is required" }
        return envelope(FEATURE_TRACK_ROOM_EXIT, JSONObject().put("track_room_id", trackRoomId))
    }

    /** iOS 用 UUID().uuidString.lowercased() 作为 operation_id。 */
    fun newOperationId(): String = UUID.randomUUID().toString().lowercase(Locale.ROOT)
}
