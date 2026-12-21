package dev.agentwechat.litetalk.location

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

private fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.5f", value)

/**
 * 实时位置共享的会话控制器（Android 无定位 SDK，坐标由用户输入 / 预设提供）。
 *
 * 拥有自己的 CoroutineScope：离开页面时 [close] 取消轮询并在独立 scope 里调用
 * track_room_exit（宿主 call 发起后即使页面销毁也会完成退出请求）。
 */
internal class TrackRoomController(
    private val call: suspend (JSONObject) -> JSONObject,
) {
    private var scope: CoroutineScope? = null
    private var job: Job? = null
    private var roomId: String? = null

    var state by mutableStateOf(TrackRoomSessionState())
        private set

    fun start(chatName: String, point: () -> LocationPoint, heading: () -> Double) {
        job?.cancel()
        scope?.cancel()
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = sessionScope
        roomId = null
        state = TrackRoomSessionState().entering()
        job = sessionScope.launch {
            runTrackRoomSession(
                call = call,
                chatName = chatName,
                point = point,
                heading = heading,
                onState = { state = it },
                onRoomId = { roomId = it },
            )
        }
    }

    /** 退出房间并重置为初始状态；重复调用安全。 */
    fun close() {
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
        val id = roomId
        roomId = null
        state = TrackRoomSessionState()
        if (id != null) {
            val exitScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            exitScope.launch {
                try {
                    exitTrackRoom(call, id)
                } finally {
                    exitScope.cancel()
                }
            }
        }
    }
}

/**
 * 位置与位置共享入口（lead 接在「我」/发现/设置里）。
 * 无聊天上下文时：发送位置 Tab 里填写接收人，实时共享 Tab 里填写群聊 ID。
 */
@Composable
internal fun LocationPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    var tab by remember(account) { mutableStateOf(0) }
    var recipient by remember(account) { mutableStateOf("") }
    var chatName by remember(account) { mutableStateOf("") }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("位置与位置共享"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            Spacer(Modifier.size(8.dp))
            PySegmentedControl(
                options = listOf(tr("发送位置"), tr("实时位置共享")),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
            Spacer(Modifier.size(4.dp))
            if (tab == 0) {
                LocationTextField(
                    value = recipient,
                    onValueChange = { recipient = it },
                    label = tr("接收人"),
                    placeholder = tr("微信号或群聊 ID"),
                )
                LocationPickerContent(recipient = recipient, call = call, onSent = {})
            } else {
                LocationTextField(
                    value = chatName,
                    onValueChange = { chatName = it },
                    label = tr("群聊 ID"),
                    placeholder = tr("例如 12345@chatroom"),
                )
                val controller = remember(account) { TrackRoomController(call) }
                DisposableEffect(controller) {
                    onDispose { controller.close() }
                }
                LiveLocationContent(
                    chatName = chatName,
                    account = account,
                    controller = controller,
                )
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/**
 * 独立「发送位置」面板：lead 可从聊天菜单直接进入（recipient 已知）。
 * 发送成功会回调 [onSent] 并显示「位置已发送」；是否关闭页面由调用方决定。
 */
@Composable
internal fun LocationPickerPanel(
    recipient: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onSent: () -> Unit = {},
) {
    val colors = PyTheme.colors
    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("发送位置"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            LocationPickerContent(recipient = recipient, call = call, onSent = onSent)
            Spacer(Modifier.size(24.dp))
        }
    }
}

/**
 * 独立「实时位置共享」面板：lead 可从群聊菜单进入（chatName 已知）。
 * 进入后立即 track_room_enter；离开 / 退出共享会 track_room_exit。
 */
@Composable
internal fun LiveLocationPanel(
    chatName: String,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val controller = remember(account) { TrackRoomController(call) }
    val leave: () -> Unit = {
        controller.close()
        onBack()
    }
    DisposableEffect(controller) {
        onDispose { controller.close() }
    }
    BackHandler(onBack = leave)

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("实时位置共享"), onBack = leave)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            LiveLocationContent(
                chatName = chatName,
                account = account,
                controller = controller,
                onExit = leave,
            )
            Spacer(Modifier.size(24.dp))
        }
    }
}

@Composable
private fun LocationTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

@Composable
private fun LocationChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = type.headline, color = colors.primaryText)
            Text(text = subtitle, style = type.caption, color = colors.secondaryText)
        }
        if (selected) {
            Spacer(Modifier.size(8.dp))
            Icon(
                imageVector = PyIcons.check,
                contentDescription = null,
                tint = colors.tintTeal,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun PresetChips(presets: List<LocationPreset>, onPick: (LocationPoint) -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        presets.forEach { preset ->
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.groupedBackground)
                    .clickable { onPick(preset.point) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(text = preset.label, style = type.footnote, color = colors.accent)
            }
        }
    }
}

@Composable
private fun LocationPickerContent(
    recipient: String,
    call: suspend (JSONObject) -> JSONObject,
    onSent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(LocationPickerState()) }
    var latitudeText by remember { mutableStateOf(formatCoordinate(state.center.latitude)) }
    var longitudeText by remember { mutableStateOf(formatCoordinate(state.center.longitude)) }
    var justSent by remember { mutableStateOf(false) }
    val presets = listOf(
        LocationPreset(tr("人民广场"), LocationPoint(31.2288, 121.4720)),
        LocationPreset(tr("外滩"), LocationPoint(31.2400, 121.4900)),
        LocationPreset(tr("天安门广场"), LocationPoint(39.9087, 116.3975)),
        LocationPreset(tr("西湖"), LocationPoint(30.2440, 120.1500)),
    )

    fun applyPoint(point: LocationPoint) {
        state = state.moveCenter(point)
        latitudeText = formatCoordinate(point.latitude)
        longitudeText = formatCoordinate(point.longitude)
        justSent = false
    }

    suspend fun performSearch() {
        if (state.searching) return
        val center = state.center
        val keyword = state.query
        state = state.startSearch()
        justSent = false
        state = when (val outcome = searchPoiList(call, center, keyword)) {
            is LocationOutcome.Success -> state.searchSucceeded(outcome.value.items)
            is LocationOutcome.Failure -> state.searchFailed(locationErrorMessage(outcome.code))
        }
    }

    fun runSearch() {
        if (state.searching) return
        scope.launch { performSearch() }
    }

    fun selectPoi(poi: PoiItem) {
        state = state.selectPoi(poi)
        latitudeText = formatCoordinate(poi.latitude)
        longitudeText = formatCoordinate(poi.longitude)
        justSent = false
    }

    fun sendSelected() {
        val selection = state.selected ?: return
        if (state.sending) return
        state = state.sendingStarted()
        justSent = false
        scope.launch {
            when (val outcome = sendLocationSelection(call, recipient.trim(), selection)) {
                is LocationOutcome.Success -> {
                    state = state.sendAccepted()
                    justSent = true
                    onSent()
                }
                is LocationOutcome.Failure ->
                    state = if (outcome.code == LocationErrorCodes.NOT_ACCEPTED) {
                        state.sendRejected()
                    } else {
                        state.sendFailed(locationErrorMessage(outcome.code))
                    }
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!state.searching && state.pois.isEmpty()) performSearch()
    }

    Column(modifier.fillMaxWidth()) {
        Text(
            text = tr("未接入系统定位：请手动输入经纬度、选择预设地点，或搜索附近地点。"),
            style = type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.padding(top = 4.dp),
        )
        PySectionHeader(tr("地图中心"))
        PyGroupedCard {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = PyIcons.location,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.size(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tr("当前地图中心位置"), style = type.headline, color = colors.primaryText)
                        Text(state.center.label(), style = type.caption, color = colors.secondaryText)
                    }
                }
                Spacer(Modifier.size(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = latitudeText,
                        onValueChange = { latitudeText = it },
                        label = { Text(tr("纬度")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = longitudeText,
                        onValueChange = { longitudeText = it },
                        label = { Text(tr("经度")) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.size(8.dp))
                PySecondaryButton(
                    text = tr("应用坐标"),
                    onClick = {
                        val point = LocationPoint.parse(latitudeText, longitudeText)
                        if (point == null) {
                            state = state.copy(error = tr("请输入有效的经纬度（纬度 -90 至 90，经度 -180 至 180）。"))
                        } else {
                            applyPoint(point)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.size(8.dp))
                PresetChips(presets = presets, onPick = { applyPoint(it) })
            }
        }
        Spacer(Modifier.size(8.dp))
        PySearchField(
            value = state.query,
            onValueChange = { state = state.withQuery(it) },
            placeholder = tr("搜索地点、商圈或门牌"),
            onSubmit = { runSearch() },
        )
        Spacer(Modifier.size(8.dp))
        PySecondaryButton(
            text = tr("搜索附近地点"),
            onClick = { runSearch() },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.searching,
        )
        if (state.searching) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PySpinner(size = PySpinnerSize.Sm)
                Spacer(Modifier.size(8.dp))
                Text(tr("正在搜索附近地点…"), style = type.footnote, color = colors.secondaryText)
            }
        }
        PySectionHeader(tr("附近地点"))
        PyGroupedCard {
            LocationChoiceRow(
                title = tr("当前地图中心位置"),
                subtitle = state.center.label(),
                selected = state.centerSelected,
                onClick = {
                    state = state.selectCenter()
                    justSent = false
                },
            )
            state.pois.forEach { poi ->
                PyRowDivider()
                LocationChoiceRow(
                    title = poi.name,
                    subtitle = poi.address,
                    selected = state.isPoiSelected(poi),
                    onClick = { selectPoi(poi) },
                )
            }
        }
        if (state.pois.isEmpty() && !state.searching) {
            Text(
                text = tr("暂无附近地点，可调整坐标或关键词后重试。"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (state.selected == null) {
            Text(
                text = tr("尚未选择位置：点击「当前地图中心位置」或搜索到的地点。"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        state.error?.let { message ->
            Spacer(Modifier.size(8.dp))
            PyNotice(content = message, tone = PyNoticeTone.Error)
        }
        if (justSent) {
            Spacer(Modifier.size(8.dp))
            PyNotice(content = tr("位置已发送"), tone = PyNoticeTone.Success)
        }
        Spacer(Modifier.size(12.dp))
        PyPrimaryButton(
            text = if (state.sending) tr("发送中…") else tr("发送"),
            onClick = { sendSelected() },
            modifier = Modifier.fillMaxWidth(),
            enabled = state.canSend,
        )
    }
}

@Composable
private fun LiveLocationContent(
    chatName: String,
    account: String,
    controller: TrackRoomController,
    onExit: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var latitudeText by remember { mutableStateOf(formatCoordinate(LocationPoint.DEFAULT.latitude)) }
    var longitudeText by remember { mutableStateOf(formatCoordinate(LocationPoint.DEFAULT.longitude)) }
    var headingText by remember { mutableStateOf("0") }
    var activePoint by remember { mutableStateOf(LocationPoint.DEFAULT) }
    var activeHeading by remember { mutableStateOf(0.0) }
    var inputError by remember { mutableStateOf<String?>(null) }
    val state = controller.state
    val presets = listOf(
        LocationPreset(tr("人民广场"), LocationPoint(31.2288, 121.4720)),
        LocationPreset(tr("外滩"), LocationPoint(31.2400, 121.4900)),
        LocationPreset(tr("天安门广场"), LocationPoint(39.9087, 116.3975)),
        LocationPreset(tr("西湖"), LocationPoint(30.2440, 120.1500)),
    )

    fun parseInput(): Pair<LocationPoint, Double>? {
        val point = LocationPoint.parse(latitudeText, longitudeText) ?: return null
        val heading = headingText.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return point to heading
    }

    fun start() {
        val parsed = parseInput()
        if (parsed == null) {
            inputError = tr("共享参数无效，请检查经纬度与朝向。")
            return
        }
        inputError = null
        activePoint = parsed.first
        activeHeading = parsed.second
        controller.start(chatName.trim(), point = { activePoint }, heading = { activeHeading })
    }

    Column(modifier.fillMaxWidth()) {
        if (state.phase == TrackRoomPhase.Idle) {
            Text(
                text = tr("未接入系统定位：共享期间会上报下方填写的坐标与朝向。"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
            PySectionHeader(tr("我的位置"))
            PyGroupedCard {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = latitudeText,
                            onValueChange = { latitudeText = it },
                            label = { Text(tr("纬度")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = longitudeText,
                            onValueChange = { longitudeText = it },
                            label = { Text(tr("经度")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.size(8.dp))
                    OutlinedTextField(
                        value = headingText,
                        onValueChange = { headingText = it },
                        label = { Text(tr("朝向（度）")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.size(8.dp))
                    PresetChips(presets = presets, onPick = {
                        activePoint = it
                        latitudeText = formatCoordinate(it.latitude)
                        longitudeText = formatCoordinate(it.longitude)
                        inputError = null
                    })
                }
            }
            inputError?.let { message ->
                Spacer(Modifier.size(8.dp))
                PyNotice(content = message, tone = PyNoticeTone.Error)
            }
            if (chatName.isBlank()) {
                Text(
                    text = tr("请先填写群聊 ID。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Spacer(Modifier.size(12.dp))
            PyPrimaryButton(
                text = tr("开始共享"),
                onClick = { start() },
                modifier = Modifier.fillMaxWidth(),
                enabled = chatName.isNotBlank(),
            )
        } else {
            PySectionHeader(tr("共享状态"))
            PyGroupedCard {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = PyIcons.location,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            text = state.room?.let { tr("在线共享人数：{0}", it.onlineUserCount) }
                                ?: tr("正在加入实时位置共享…"),
                            style = type.headline,
                            color = colors.primaryText,
                        )
                    }
                    if (state.participants.isNotEmpty()) {
                        Spacer(Modifier.size(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            state.participants.forEach { participant ->
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(colors.groupedBackground)
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = trackRoomDisplayName(participant.username, account),
                                        style = type.caption,
                                        color = colors.primaryText,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            state.error?.let { message ->
                Spacer(Modifier.size(8.dp))
                PyNotice(content = message, tone = PyNoticeTone.Error)
            }
            if (state.room == null && state.error == null) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PySpinner(size = PySpinnerSize.Sm)
                    Spacer(Modifier.size(8.dp))
                    Text(tr("正在加入实时位置共享…"), style = type.footnote, color = colors.secondaryText)
                }
            }
            if (state.room != null && state.error == null) {
                Text(
                    text = tr("保持此页面打开将每 5 秒同步一次位置，关闭后自动退出共享。"),
                    style = type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            PySectionHeader(tr("当前上报坐标"))
            PyGroupedCard {
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = latitudeText,
                            onValueChange = { latitudeText = it },
                            label = { Text(tr("纬度")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = longitudeText,
                            onValueChange = { longitudeText = it },
                            label = { Text(tr("经度")) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.size(8.dp))
                    OutlinedTextField(
                        value = headingText,
                        onValueChange = { headingText = it },
                        label = { Text(tr("朝向（度）")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.size(8.dp))
                    PySecondaryButton(
                        text = tr("更新上报坐标"),
                        onClick = {
                            val parsed = parseInput()
                            if (parsed == null) {
                                inputError = tr("共享参数无效，请检查经纬度与朝向。")
                            } else {
                                inputError = null
                                activePoint = parsed.first
                                activeHeading = parsed.second
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            inputError?.let { message ->
                Spacer(Modifier.size(8.dp))
                PyNotice(content = message, tone = PyNoticeTone.Error)
            }
            Spacer(Modifier.size(12.dp))
            if (state.phase == TrackRoomPhase.Failed) {
                PySecondaryButton(
                    text = tr("重试"),
                    onClick = { start() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.size(8.dp))
            }
            PyPrimaryButton(
                text = tr("退出共享"),
                onClick = {
                    controller.close()
                    onExit?.invoke()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
