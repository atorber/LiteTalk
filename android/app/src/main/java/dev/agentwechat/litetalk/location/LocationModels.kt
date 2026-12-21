package dev.agentwechat.litetalk.location

import java.util.Locale

/** 经纬度点。Android 端没有定位 SDK，所有坐标均由用户输入、预设或 POI 结果提供。 */
internal data class LocationPoint(val latitude: Double, val longitude: Double) {
    val isValid: Boolean
        get() = latitude.isFinite() && longitude.isFinite() &&
            latitude in -90.0..90.0 && longitude in -180.0..180.0

    /** 与 iOS `String(format: "%.5f, %.5f")` 一致的展示格式。 */
    fun label(): String = String.format(Locale.US, "%.5f, %.5f", latitude, longitude)

    companion object {
        /** iOS LocationPickerSheet 的默认地图中心。 */
        val DEFAULT: LocationPoint = LocationPoint(31.2304, 121.4737)

        /** 手输坐标解析：必须是有限数字且在合法经纬度范围内。 */
        fun parse(latitudeText: String, longitudeText: String): LocationPoint? {
            val latitude = latitudeText.trim().toDoubleOrNull() ?: return null
            val longitude = longitudeText.trim().toDoubleOrNull() ?: return null
            return LocationPoint(latitude, longitude).takeIf { it.isValid }
        }
    }
}

/** 无地图 SDK 时的快捷坐标。 */
internal data class LocationPreset(val label: String, val point: LocationPoint)

internal data class PoiItem(
    val name: String,
    val address: String,
    val latitude: Double,
    val longitude: Double,
    val poiId: String? = null,
) {
    val point: LocationPoint get() = LocationPoint(latitude, longitude)

    fun toSelection(): LocationSelection =
        LocationSelection(
            name = name,
            address = address,
            point = point,
            poiId = poiId,
            isCenter = false,
        )
}

/** 当前选中的“要发送的位置”：合成的地图中心项或一个 POI。 */
internal data class LocationSelection(
    val name: String,
    val address: String,
    val point: LocationPoint,
    val poiId: String?,
    val isCenter: Boolean = false,
)

internal data class LocationSendResult(
    val accepted: Boolean,
    val serverId: String,
    val xml: String,
)

internal data class PoiListResult(val items: List<PoiItem>, val isEnd: Boolean)

internal data class TrackParticipant(
    val username: String,
    val latitude: Double,
    val longitude: Double,
    val heading: Double,
) {
    val point: LocationPoint get() = LocationPoint(latitude, longitude)
}

internal data class TrackRoomState(
    val trackRoomId: String,
    val onlineUserCount: Int,
    val refreshIntervalSecs: Int,
    val participants: List<TrackParticipant>,
)

internal data class TrackRoomExitResult(val exited: Boolean, val destroyed: Boolean)
