package dev.agentwechat.litetalk.radar

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.FriendRequests
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 雷达加朋友（iOS ContactsFeatureUI.swift 的 RadarSearchFriendsSheet）。
 *
 * Android 没有系统定位注入，所以经纬度由用户填写；扫描用 RadarSearchAction 的 mobile_feature
 * 信封，每隔 4 秒重扫一次，离开或停止时发送 op_code=2。好友申请复用 contacts 包现有的
 * discover_friend → send_friend_request 流程（Rust 没有独立的雷达加好友 op）。
 */
@Composable
internal fun RadarFriendsPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    var state by remember(account) { mutableStateOf(RadarFriendsState()) }
    var longitudeText by remember(account) { mutableStateOf("") }
    var latitudeText by remember(account) { mutableStateOf("") }
    var coordinateError by remember(account) { mutableStateOf<String?>(null) }
    var scanActive by remember(account) { mutableStateOf(false) }
    var activeCoordinates by remember(account) { mutableStateOf<RadarCoordinates?>(null) }
    var selected by remember(account) { mutableStateOf<RadarMember?>(null) }
    var pendingAdd by remember(account) { mutableStateOf<RadarMember?>(null) }
    var greeting by remember(account) { mutableStateOf(RadarFriendsFlow.defaultGreeting()) }
    var addingFriend by remember(account) { mutableStateOf(false) }

    suspend fun scanOnce(coordinates: RadarCoordinates) {
        if (state.searching) return
        state = state.scanStarted()
        val reply = try {
            call(RadarRequests.scan(coordinates))
        } catch (e: CancellationException) {
            state = state.scanAborted()
            throw e
        } catch (e: Exception) {
            state = state.scanFailed(RadarErrorText.message("transport_unavailable"))
            return
        }
        state = when (val parsed = RadarResponses.search(reply)) {
            is RadarCallResult.Ok -> state.scanSucceeded(parsed.value, account)
            is RadarCallResult.Failure -> state.scanFailed(RadarErrorText.message(parsed.code))
        }
    }

    val leave: () -> Unit = {
        val decision = state.stopDecision()
        state = decision.state
        scanActive = false
        val coordinates = activeCoordinates
        if (decision.sendStop && coordinates != null) {
            scope.launch(NonCancellable) {
                runCatching { call(RadarRequests.stop(coordinates)) }
            }
        }
        onBack()
    }

    val startScanning: () -> Unit = {
        val coordinates = parseRadarCoordinates(longitudeText, latitudeText)
        if (coordinates == null) {
            coordinateError = tr("请输入有效的经度和纬度。")
        } else {
            coordinateError = null
            activeCoordinates = coordinates
            state = state.copy(errorMessage = null, statusNotice = null)
            scanActive = true
        }
    }

    BackHandler(onBack = leave)
    DisposableEffect(account) {
        onDispose {
            val decision = state.stopDecision()
            state = decision.state
            val coordinates = activeCoordinates
            if (decision.sendStop && coordinates != null) {
                scope.launch(NonCancellable) {
                    runCatching { call(RadarRequests.stop(coordinates)) }
                }
            }
        }
    }

    LaunchedEffect(scanActive, activeCoordinates) {
        if (!scanActive) return@LaunchedEffect
        val coordinates = activeCoordinates ?: return@LaunchedEffect
        try {
            delay(RadarRequests.INITIAL_SCAN_DELAY_MS)
            while (true) {
                scanOnce(coordinates)
                delay(RadarRequests.SCAN_INTERVAL_MS)
            }
        } finally {
            withContext(NonCancellable) {
                val decision = state.stopDecision()
                state = decision.state
                if (decision.sendStop) {
                    runCatching { call(RadarRequests.stop(coordinates)) }
                }
            }
        }
    }

    val waitingFirstScan = scanActive && !state.searching && state.errorMessage == null &&
        state.members.isEmpty() && !state.didStartRadar

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("雷达加朋友"), onBack = leave)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            Spacer(Modifier.height(8.dp))
            PyNotice(
                title = tr("雷达加朋友"),
                content = tr("和身边的朋友一起打开「雷达加朋友」即可互相发现。"),
                tone = PyNoticeTone.Info,
            )
            Spacer(Modifier.height(12.dp))
            PySectionHeader(tr("参考坐标"))
            Text(
                text = tr("尚未接入系统定位：请填写参考经纬度后开始搜索。"),
                style = type.footnote,
                color = colors.secondaryText,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = longitudeText,
                    onValueChange = { longitudeText = it },
                    label = { Text(tr("经度")) },
                    singleLine = true,
                    enabled = !scanActive,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = latitudeText,
                    onValueChange = { latitudeText = it },
                    label = { Text(tr("纬度")) },
                    singleLine = true,
                    enabled = !scanActive,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
            }
            coordinateError?.let { message ->
                Text(
                    text = message,
                    style = type.footnote,
                    color = colors.destructive,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
            if (scanActive) {
                PySecondaryButton(
                    text = tr("停止搜索"),
                    onClick = { scanActive = false },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                PyPrimaryButton(
                    text = tr("开始搜索"),
                    onClick = startScanning,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (activeCoordinates != null) {
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PySectionHeader(
                        text = tr("附近的人（{0}）", state.members.size),
                        modifier = Modifier.weight(1f),
                    )
                    if (state.searching) {
                        PySpinner(size = PySpinnerSize.Sm, label = tr("搜索中"))
                    }
                    TextButton(
                        onClick = {
                            val coordinates = activeCoordinates
                            if (coordinates != null) scope.launch { scanOnce(coordinates) }
                        },
                        enabled = scanActive && !state.searching && activeCoordinates != null,
                    ) {
                        Text(tr("刷新"))
                    }
                }
                state.errorMessage?.let { message ->
                    Text(
                        text = message,
                        style = type.footnote,
                        color = colors.warning,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                state.statusNotice?.let { notice ->
                    Text(
                        text = notice,
                        style = type.footnote,
                        color = colors.accent,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                when {
                    state.members.isNotEmpty() -> {
                        Spacer(Modifier.height(4.dp))
                        PyGroupedCard {
                            state.members.forEachIndexed { index, member ->
                                if (index > 0) {
                                    PyRowDivider(Modifier.padding(start = 70.dp))
                                }
                                RadarMemberRow(
                                    member = member,
                                    requested = member.targetKey in state.requestedPeers,
                                    onOpen = { selected = member },
                                    onAdd = {
                                        greeting = RadarFriendsFlow.defaultGreeting()
                                        pendingAdd = member
                                    },
                                )
                            }
                        }
                    }
                    state.searching || waitingFirstScan -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(vertical = 24.dp),
                        ) {
                            PySpinner(size = PySpinnerSize.Sm)
                            Text(
                                text = tr("正在搜索附近同时使用雷达的朋友…"),
                                style = type.footnote,
                                color = colors.secondaryText,
                            )
                        }
                    }
                    state.errorMessage == null -> {
                        PyEmptyState(
                            icon = PyIcons.location,
                            title = tr("暂未发现附近使用雷达的朋友"),
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    selected?.let { member ->
        RadarDetailDialog(
            member = member,
            requested = member.targetKey in state.requestedPeers,
            onDismiss = { selected = null },
        ) {
            selected = null
            greeting = RadarFriendsFlow.defaultGreeting()
            pendingAdd = member
        }
    }

    pendingAdd?.let { member ->
        val problem = FriendRequests.greetingProblem(greeting)
        PyDialog(
            onDismiss = { if (!addingFriend) pendingAdd = null },
            title = tr("发送好友申请"),
            size = PyDialogSize.Sm,
            busy = addingFriend,
            closeDisabled = addingFriend,
            closeOnBackdrop = !addingFriend,
            actions = {
                TextButton(
                    onClick = { pendingAdd = null },
                    enabled = !addingFriend,
                ) {
                    Text(tr("取消"))
                }
                TextButton(
                    onClick = {
                        addingFriend = true
                        scope.launch {
                            val outcome = try {
                                RadarFriendsFlow.addFriend(account, member, greeting, call)
                            } catch (e: CancellationException) {
                                addingFriend = false
                                throw e
                            } catch (e: Exception) {
                                RadarAddFriendOutcome.Failed(RadarErrorText.message("transport_unavailable"))
                            }
                            addingFriend = false
                            state = state.applyAddOutcome(outcome)
                            pendingAdd = null
                        }
                    },
                    enabled = !addingFriend && problem == null,
                ) {
                    Text(if (addingFriend) tr("发送中…") else tr("发送"))
                }
            },
        ) {
            Text(member.displayName, style = type.headline, color = colors.primaryText)
            Text(
                text = radarDistanceText(member.distance),
                style = type.footnote,
                color = colors.secondaryText,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = greeting,
                onValueChange = { greeting = it },
                label = { Text(tr("验证附言")) },
                minLines = 3,
                maxLines = 6,
                enabled = !addingFriend,
                isError = problem != null,
                supportingText = { problem?.let { Text(it) } },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun RadarMemberRow(
    member: RadarMember,
    requested: Boolean,
    onOpen: () -> Unit,
    onAdd: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = member.targetKey, size = 46.dp, label = member.displayName)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(member.displayName, style = type.body, color = colors.primaryText)
            Text(
                text = radarDistanceText(member.distance),
                style = type.footnote,
                color = colors.secondaryText,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (requested) {
            Text(text = tr("已发送"), style = type.footnote, color = colors.accent)
        } else {
            PySecondaryButton(text = tr("加为好友"), onClick = onAdd)
        }
    }
}

@Composable
private fun RadarDetailDialog(
    member: RadarMember,
    requested: Boolean,
    onDismiss: () -> Unit,
    onAdd: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyDialog(
        onDismiss = onDismiss,
        title = tr("详细资料"),
        size = PyDialogSize.Sm,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PyAvatar(id = member.targetKey, size = 56.dp, label = member.displayName)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(member.displayName, style = type.headline, color = colors.primaryText)
                Text(
                    text = radarDistanceText(member.distance),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        PySectionHeader(tr("雷达名片信息"))
        if (member.username.isNotBlank()) {
            RadarInfoRow(label = tr("账号"), value = member.username)
        }
        if (member.encodeUsername.isNotBlank()) {
            RadarInfoRow(label = tr("临时标识"), value = member.encodeUsername)
        }
        Spacer(Modifier.height(12.dp))
        if (requested) {
            Text(text = tr("已发送"), style = type.footnote, color = colors.accent)
        } else {
            PyPrimaryButton(
                text = tr("加为好友"),
                onClick = onAdd,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun RadarInfoRow(label: String, value: String) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            text = label,
            style = type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.width(72.dp),
        )
        Text(
            text = value,
            style = type.footnote,
            color = colors.primaryText,
            modifier = Modifier.weight(1f),
        )
    }
}
