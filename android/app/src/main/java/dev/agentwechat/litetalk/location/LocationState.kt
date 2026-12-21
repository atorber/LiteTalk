package dev.agentwechat.litetalk.location

import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONObject

/** iOS `LocationPickerSheet` 的纯状态机（无 android.* 依赖，可宿主单测）。 */
internal data class LocationPickerState(
    val center: LocationPoint = LocationPoint.DEFAULT,
    val query: String = "",
    val searching: Boolean = false,
    val pois: List<PoiItem> = emptyList(),
    val selected: LocationSelection? = null,
    val sending: Boolean = false,
    val error: String? = null,
) {
    val canSend: Boolean get() = selected != null && !sending
    val centerSelected: Boolean get() = selected?.isCenter == true

    fun withQuery(value: String): LocationPickerState = copy(query = value)

    /** 开始一次 POI 搜索：清掉上次错误，保留当前选中（iOS 同）。 */
    fun startSearch(): LocationPickerState = copy(searching = true, error = null)

    /** POI 搜索成功：仅当此前没有选中项时自动选第一项（iOS `if selectedPOI == nil`）。 */
    fun searchSucceeded(items: List<PoiItem>): LocationPickerState =
        copy(
            searching = false,
            pois = items,
            selected = selected ?: items.firstOrNull()?.toSelection(),
        )

    /** POI 搜索失败：列表清空并展示错误。 */
    fun searchFailed(message: String): LocationPickerState =
        copy(searching = false, pois = emptyList(), error = message)

    /** 手动输入 / 预设坐标：移动中心并选中「当前地图中心位置」。 */
    fun moveCenter(point: LocationPoint): LocationPickerState {
        if (!point.isValid) return this
        return copy(center = point, selected = centerLocationSelection(point), error = null)
    }

    /** 点选列表第一行「当前地图中心位置」。 */
    fun selectCenter(): LocationPickerState =
        copy(selected = centerLocationSelection(center), error = null)

    /** 点选某个 POI：地图中心同步移动到该 POI。 */
    fun selectPoi(poi: PoiItem): LocationPickerState =
        if (!poi.point.isValid) this
        else copy(center = poi.point, selected = poi.toSelection(), error = null)

    fun isPoiSelected(poi: PoiItem): Boolean {
        val current = selected ?: return false
        if (current.isCenter) return false
        if (current.poiId != null || poi.poiId != null) return current.poiId == poi.poiId
        return current.name == poi.name && current.point == poi.point
    }

    fun sendingStarted(): LocationPickerState = copy(sending = true, error = null)

    fun sendAccepted(): LocationPickerState = copy(sending = false, error = null)

    /** accepted == false（iOS："微信未接受该位置消息"）。 */
    fun sendRejected(): LocationPickerState = copy(sending = false, error = tr("微信未接受该位置消息"))

    fun sendFailed(message: String): LocationPickerState = copy(sending = false, error = message)
}

/** 列表第一行合成的「当前地图中心位置」（poiId = null，isCenter = true）。 */
internal fun centerLocationSelection(point: LocationPoint): LocationSelection =
    LocationSelection(
        name = tr("当前地图中心位置"),
        address = point.label(),
        point = point,
        poiId = null,
        isCenter = true,
    )

internal enum class TrackRoomPhase { Idle, Entering, Sharing, Failed }

/** iOS `LiveLocationSessionSheet` 运行态（纯数据）。 */
internal data class TrackRoomSessionState(
    val phase: TrackRoomPhase = TrackRoomPhase.Idle,
    val roomId: String? = null,
    val room: TrackRoomState? = null,
    val error: String? = null,
    val refreshCount: Int = 0,
) {
    val isSharing: Boolean get() = phase == TrackRoomPhase.Sharing
    val onlineUserCount: Int get() = room?.onlineUserCount ?: 0
    val participants: List<TrackParticipant> get() = room?.participants.orEmpty()

    /** 首次 track_room_refresh 用 refresh_type = 1，之后为 0（iOS 同）。 */
    val nextRefreshType: Int get() = if (refreshCount == 0) 1 else 0

    /** iOS: max(3, min(15, refreshIntervalSecs)) 秒。 */
    val refreshIntervalMillis: Long get() =
        (room?.refreshIntervalSecs ?: DEFAULT_REFRESH_SECS).coerceIn(3, 15) * 1000L

    fun entering(): TrackRoomSessionState = TrackRoomSessionState(phase = TrackRoomPhase.Entering)

    fun entered(roomId: String): TrackRoomSessionState =
        copy(phase = TrackRoomPhase.Sharing, roomId = roomId, error = null)

    fun enterFailed(message: String): TrackRoomSessionState =
        copy(phase = TrackRoomPhase.Failed, error = message)

    fun refreshApplied(state: TrackRoomState): TrackRoomSessionState =
        copy(
            phase = TrackRoomPhase.Sharing,
            room = state,
            error = null,
            refreshCount = refreshCount + 1,
        )

    fun refreshFailed(message: String): TrackRoomSessionState =
        copy(error = message, refreshCount = refreshCount + 1)

    companion object {
        const val DEFAULT_REFRESH_SECS: Int = 5
    }
}

/** 参与者展示名：自己显示「我」，其他人用 username（Android 无通讯录 store）。 */
internal fun trackRoomDisplayName(username: String, account: String): String =
    if (username == account) tr("我") else username

internal const val TRACK_ROOM_RETRY_MILLIS: Long = 5_000L

/** iOS 首次 GPS 等待 3 秒的等价物：未取到有效点时回退默认中心。 */
internal suspend fun runTrackRoomSession(
    call: suspend (JSONObject) -> JSONObject,
    chatName: String,
    point: () -> LocationPoint,
    heading: () -> Double = { 0.0 },
    onState: (TrackRoomSessionState) -> Unit = {},
    onRoomId: (String) -> Unit = {},
    sleep: suspend (Long) -> Unit = { delay(it) },
): TrackRoomSessionState {
    var state = TrackRoomSessionState().entering()
    onState(state)

    val enterOutcome = safeLocationCall(call, LocationRequests.trackRoomEnter(chatName))
    val roomId = when (enterOutcome) {
        is LocationOutcome.Failure -> {
            state = state.enterFailed(locationErrorMessage(enterOutcome.code))
            onState(state)
            return state
        }
        is LocationOutcome.Success -> when (val parsed = LocationResponses.parseTrackRoomId(enterOutcome.value)) {
            is LocationOutcome.Failure -> {
                state = state.enterFailed(locationErrorMessage(parsed.code))
                onState(state)
                return state
            }
            is LocationOutcome.Success -> parsed.value
        }
    }

    state = state.entered(roomId)
    onState(state)
    onRoomId(roomId)

    while (currentCoroutineContext().isActive) {
        val current = point().takeIf { it.isValid } ?: LocationPoint.DEFAULT
        val request = LocationRequests.trackRoomRefresh(
            trackRoomId = roomId,
            latitude = current.latitude,
            longitude = current.longitude,
            heading = heading(),
            refreshType = state.nextRefreshType,
        )
        when (val outcome = safeLocationCall(call, request)) {
            is LocationOutcome.Failure -> {
                state = state.refreshFailed(locationErrorMessage(outcome.code))
                onState(state)
                sleep(TRACK_ROOM_RETRY_MILLIS)
            }
            is LocationOutcome.Success ->
                when (val parsed = LocationResponses.parseTrackRoomState(outcome.value)) {
                    is LocationOutcome.Failure -> {
                        state = state.refreshFailed(locationErrorMessage(parsed.code))
                        onState(state)
                        sleep(TRACK_ROOM_RETRY_MILLIS)
                    }
                    is LocationOutcome.Success -> {
                        state = state.refreshApplied(parsed.value)
                        onState(state)
                        sleep(state.refreshIntervalMillis)
                    }
                }
        }
    }
    return state
}

/** 退出房间：调用 TrackRoomExit；失败也返回 Failure，不抛异常。 */
internal suspend fun exitTrackRoom(
    call: suspend (JSONObject) -> JSONObject,
    trackRoomId: String,
): LocationOutcome<TrackRoomExitResult> {
    if (trackRoomId.isBlank()) return LocationOutcome.Failure(LocationErrorCodes.EMPTY_TRACK_ROOM_ID)
    return when (val outcome = safeLocationCall(call, LocationRequests.trackRoomExit(trackRoomId))) {
        is LocationOutcome.Failure -> outcome
        is LocationOutcome.Success -> LocationResponses.parseTrackRoomExit(outcome.value)
    }
}

/** 统一把 call 抛出的异常（宿主 InboxFailure 等）转成 Failure，CancellationException 必须继续抛。 */
internal suspend fun safeLocationCall(
    call: suspend (JSONObject) -> JSONObject,
    request: JSONObject,
): LocationOutcome<JSONObject> =
    try {
        LocationOutcome.Success(call(request))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val message = error.message?.trim().orEmpty()
        LocationOutcome.Failure(message.ifEmpty { LocationErrorCodes.UNKNOWN })
    }

/** POI 搜索：先做本地关键词长度检查，再走 GetPoiList 并把回执解析为列表。 */
internal suspend fun searchPoiList(
    call: suspend (JSONObject) -> JSONObject,
    center: LocationPoint,
    keyword: String,
): LocationOutcome<PoiListResult> {
    if (LocationRequests.poiKeywordTooLong(keyword)) {
        return LocationOutcome.Failure(LocationErrorCodes.POI_KEYWORD_TOO_LONG)
    }
    val request = try {
        LocationRequests.getPoiList(center.latitude, center.longitude, keyword)
    } catch (invalid: IllegalArgumentException) {
        return LocationOutcome.Failure(LocationErrorCodes.MALFORMED)
    }
    return when (val outcome = safeLocationCall(call, request)) {
        is LocationOutcome.Failure -> outcome
        is LocationOutcome.Success -> LocationResponses.parsePoiList(outcome.value)
    }
}

/** 发送选中的位置：accepted == false 映射为 NOT_ACCEPTED（与 iOS 同）。 */
internal suspend fun sendLocationSelection(
    call: suspend (JSONObject) -> JSONObject,
    recipient: String,
    selection: LocationSelection,
    operationId: String = LocationRequests.newOperationId(),
): LocationOutcome<LocationSendResult> {
    if (recipient.isBlank()) return LocationOutcome.Failure(LocationErrorCodes.EMPTY_RECIPIENT)
    val request = try {
        LocationRequests.sendLocation(
            recipient = recipient,
            latitude = selection.point.latitude,
            longitude = selection.point.longitude,
            name = selection.name,
            address = selection.address,
            scale = LocationRequests.DEFAULT_SCALE,
            poiId = selection.poiId ?: "",
            operationId = operationId,
        )
    } catch (invalid: IllegalArgumentException) {
        return LocationOutcome.Failure(LocationErrorCodes.INVALID_SELECTION)
    }
    return when (val outcome = safeLocationCall(call, request)) {
        is LocationOutcome.Failure -> outcome
        is LocationOutcome.Success -> when (val parsed = LocationResponses.parseSendLocation(outcome.value)) {
            is LocationOutcome.Failure -> parsed
            is LocationOutcome.Success ->
                if (parsed.value.accepted) parsed
                else LocationOutcome.Failure(LocationErrorCodes.NOT_ACCEPTED)
        }
    }
}
