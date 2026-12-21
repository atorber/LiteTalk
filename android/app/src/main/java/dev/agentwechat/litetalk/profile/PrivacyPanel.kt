package dev.agentwechat.litetalk.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 隐私与显示设置面板（对应 iOS PrivacyAndDisplaySettingsPanel 与 AddMeWaysSettingsPanel）。
 *
 * 所有开关先乐观更新，失败回滚并提示；成功后重新拉取 get_own_profile 与服务器对齐。
 * [call] 唯一的 Rust 数据入口。
 */
@Composable
internal fun PrivacyPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    var profile by remember { mutableStateOf<OwnProfile?>(null) }
    var flags by remember { mutableStateOf<ServerPrivacyFlags?>(null) }
    var visibility by remember { mutableStateOf<DiscoverVisibility?>(null) }
    var snsRecentHours by remember { mutableStateOf(0L) }
    var loading by remember { mutableStateOf(true) }
    var busyOp by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }
    var showAddMe by rememberSaveable { mutableStateOf(false) }
    var disturbEnabled by rememberSaveable { mutableStateOf(false) }
    var disturbBegin by rememberSaveable { mutableStateOf("22:00") }
    var disturbEnd by rememberSaveable { mutableStateOf("07:00") }

    suspend fun loadServerSettings() {
        loading = true
        when (val r = ProfileResponses.ownProfile(call(ProfileRequests.getOwnProfile()))) {
            is ProfileResult.Ok -> {
                val p = r.value
                profile = p
                flags = ServerPrivacyFlags.fromProfile(p)
                visibility = DiscoverVisibility.fromProfile(p)
                snsRecentHours = if (p.snsPrivacyRecent in ProfileRequests.SNS_RECENT_HOURS) p.snsPrivacyRecent else 0L
                error = null
            }
            is ProfileResult.Error -> error = tr("读取微信服务器设置失败：{0}", profileErrorMessage(r.message))
        }
        loading = false
    }

    LaunchedEffect(account, revision) { loadServerSettings() }

    /** 通用服务器开关：乐观更新，失败回滚。 */
    fun toggleServerSwitch(op: String, next: Boolean) {
        val previous = flags ?: run {
            error = tr("请先连接微信账号")
            return
        }
        profile ?: return
        flags = previous.withSwitch(op, next)
        scope.launch {
            busyOp = op
            when (val r = ProfileResponses.privacySwitch(call(ProfileRequests.privacySwitch(op, next)))) {
                is ProfileResult.Ok -> {
                    if (r.value) {
                        notice = tr("已保存到微信服务器")
                        revision++
                    } else {
                        flags = previous
                        error = tr("保存失败：{0}", tr("微信未接受该设置"))
                    }
                }
                is ProfileResult.Error -> {
                    flags = previous
                    error = tr("保存失败：{0}", profileErrorMessage(r.message))
                }
            }
            busyOp = null
        }
    }

    /** 发现页入口开关。 */
    fun toggleDiscover(op: String, next: Boolean) {
        val previous = visibility ?: run {
            error = tr("请先连接微信账号")
            return
        }
        val p = profile ?: return
        visibility = previous.withEntry(op, next)
        scope.launch {
            busyOp = op
            when (val r = ProfileResponses.privacySwitch(call(ProfileRequests.privacyDiscoverEntry(op, next, p)))) {
                is ProfileResult.Ok -> {
                    if (r.value) {
                        notice = tr("已同步发现页设置到微信")
                        revision++
                    } else {
                        visibility = previous
                        error = tr("同步微信失败：{0}", tr("微信未接受该设置"))
                    }
                }
                is ProfileResult.Error -> {
                    visibility = previous
                    error = tr("同步微信失败：{0}", profileErrorMessage(r.message))
                }
            }
            busyOp = null
        }
    }

    fun saveSnsScope(hours: Long) {
        val p = profile ?: run {
            error = tr("请先连接微信账号")
            return
        }
        val previous = snsRecentHours
        snsRecentHours = hours
        scope.launch {
            busyOp = "sns_recent_scope"
            when (val r = ProfileResponses.privacySwitch(call(ProfileRequests.privacySnsRecentScope(hours, p)))) {
                is ProfileResult.Ok -> {
                    if (r.value) {
                        notice = tr("已更新朋友圈可见范围")
                        revision++
                    } else {
                        snsRecentHours = previous
                        error = tr("保存失败：{0}", tr("微信未接受该设置"))
                    }
                }
                is ProfileResult.Error -> {
                    snsRecentHours = previous
                    error = tr("保存失败：{0}", profileErrorMessage(r.message))
                }
            }
            busyOp = null
        }
    }

    fun saveDisturb() {
        val begin = ProfileRequests.parseMinuteOfDay(disturbBegin)
        val end = ProfileRequests.parseMinuteOfDay(disturbEnd)
        if (begin == null || end == null) {
            error = tr("请输入有效的时间（HH:mm）")
            return
        }
        scope.launch {
            busyOp = "disturb"
            when (val r = ProfileResponses.privacySwitch(call(ProfileRequests.privacyDisturb(disturbEnabled, begin, end)))) {
                is ProfileResult.Ok -> {
                    if (r.value) {
                        notice = tr("已同步勿扰时段设置")
                        error = null
                    } else {
                        error = tr("保存失败：{0}", tr("微信未接受该设置"))
                    }
                }
                is ProfileResult.Error -> error = tr("保存失败：{0}", profileErrorMessage(r.message))
            }
            busyOp = null
        }
    }

    if (showAddMe) {
        AddMeWaysPanel(
            account = account,
            call = call,
            onBack = { showAddMe = false },
            modifier = modifier,
        )
        return
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(title = tr("朋友权限与隐私"), onBack = onBack)
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let { Text(it, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 6.dp)) }
            error?.let { PyErrorLine(it) }

            ProfileSection(
                tr("朋友添加与验证"),
                footer = tr("开启验证后，他人添加你为朋友时需要通过你的验证确认。开关状态从微信服务器实时同步。"),
            ) {
                SwitchRow(
                    tr("加我为朋友时需要验证"),
                    flags?.needVerifyFriend == true,
                    busy = busyOp == "need_verify_friend",
                ) { toggleServerSwitch("need_verify_friend", it) }
                ProfileNavRow(tr("添加我的方式"), subtitle = tr("{0}/7 项已开启", flags?.enabledAddMeCount ?: 0)) { showAddMe = true }
                PyRowDivider()
                SwitchRow(
                    tr("向我推荐通讯录朋友"),
                    flags?.recommendPhoneContacts == true,
                    busy = busyOp == "recommend_phone_contacts",
                ) { toggleServerSwitch("recommend_phone_contacts", it) }
            }

            ProfileSection(
                tr("朋友圈"),
                footer = tr("设置后，朋友查看你的朋友圈时仅能看到选定时间范围内的动态。"),
            ) {
                Text(
                    tr("允许朋友查看朋友圈的范围"),
                    style = PyTheme.type.body,
                    color = colors.primaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                )
                val options = listOf(tr("全部"), tr("最近三天"), tr("最近一个月"), tr("最近半年"))
                val selected = ProfileRequests.SNS_RECENT_HOURS.indexOf(snsRecentHours).coerceAtLeast(0)
                PySegmentedControl(
                    options = options,
                    selectedIndex = selected,
                    onSelect = { index -> saveSnsScope(ProfileRequests.SNS_RECENT_HOURS[index]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
            }

            ProfileSection(
                tr("发现页入口管理"),
                footer = tr("关闭后，仅隐藏「发现」中的对应入口，不会清空数据。每次切换都会实时同步至微信服务器，并与官方微信保持一致。"),
            ) {
                val entries = listOf(
                    "discover_moments" to tr("朋友圈"),
                    "discover_finder" to tr("视频号"),
                    "discover_scan" to tr("扫一扫"),
                    "discover_ting" to tr("听一听"),
                    "discover_wesee" to tr("看一看"),
                    "discover_search" to tr("搜一搜"),
                    "discover_appbrand" to tr("小程序"),
                )
                entries.forEachIndexed { index, (op, label) ->
                    if (index > 0) PyRowDivider()
                    SwitchRow(
                        label,
                        visibility?.let { v ->
                            when (op) {
                                "discover_moments" -> v.showMoments
                                "discover_finder" -> v.showChannels
                                "discover_scan" -> v.showScan
                                "discover_ting" -> v.showListen
                                "discover_wesee" -> v.showWeSee
                                "discover_search" -> v.showSearch
                                else -> v.showMiniPrograms
                            }
                        } == true,
                        busy = busyOp == op,
                    ) { toggleDiscover(op, it) }
                }
            }

            ProfileSection(tr("消息免打扰时段")) {
                SwitchRow(tr("开启夜间免打扰"), disturbEnabled, busy = busyOp == "disturb") { disturbEnabled = it }
                if (disturbEnabled) {
                    PyRowDivider()
                    ProfileFieldRow(tr("开始时间"), disturbBegin, { disturbBegin = it }, keyboardType = KeyboardType.Number)
                    ProfileFieldRow(tr("结束时间"), disturbEnd, { disturbEnd = it }, keyboardType = KeyboardType.Number)
                }
                PyRowDivider()
                PyPrimaryButton(
                    text = tr("保存免打扰设置"),
                    onClick = { saveDisturb() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                    enabled = !loading && busyOp == null,
                )
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** 「添加我的方式」子面板（iOS AddMeWaysSettingsPanel）。 */
@Composable
private fun AddMeWaysPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var profile by remember { mutableStateOf<OwnProfile?>(null) }
    var flags by remember { mutableStateOf<ServerPrivacyFlags?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busyOp by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }

    suspend fun loadFromServer() {
        loading = true
        when (val r = ProfileResponses.ownProfile(call(ProfileRequests.getOwnProfile()))) {
            is ProfileResult.Ok -> {
                profile = r.value
                flags = ServerPrivacyFlags.fromProfile(r.value)
                error = null
            }
            is ProfileResult.Error -> error = tr("未能读取服务器配置：{0}", profileErrorMessage(r.message))
        }
        loading = false
    }

    LaunchedEffect(account, revision) { loadFromServer() }

    fun saveSwitch(op: String, next: Boolean) {
        val previous = flags ?: run {
            error = tr("请先连接微信账号")
            return
        }
        flags = previous.withSwitch(op, next)
        scope.launch {
            busyOp = op
            when (val r = ProfileResponses.privacySwitch(call(ProfileRequests.privacySwitch(op, next)))) {
                is ProfileResult.Ok -> {
                    if (r.value) {
                        notice = tr("已保存到微信服务器")
                        revision++
                    } else {
                        flags = previous
                        error = tr("保存失败：{0}", tr("微信未接受该设置"))
                    }
                }
                is ProfileResult.Error -> {
                    flags = previous
                    error = tr("保存失败：{0}", profileErrorMessage(r.message))
                }
            }
            busyOp = null
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(title = tr("添加我的方式"), onBack = onBack)
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText, modifier = Modifier.padding(vertical = 6.dp)) }
            error?.let { PyErrorLine(it) }
            if (loading) PySectionHeader(tr("正在读取服务器配置…"))

            ProfileSection(
                tr("可通过以下方式搜索到我"),
                footer = tr("关闭后，其他用户将不能通过上述信息搜索到你。"),
            ) {
                SwitchRow(tr("微信号"), flags?.findByWeChatID == true, subtitle = profile?.displayedAlias(account), busy = busyOp == "find_by_wechat_id") {
                    saveSwitch("find_by_wechat_id", it)
                }
                PyRowDivider()
                SwitchRow(tr("手机号"), flags?.findByPhone == true, subtitle = profile?.bindMobile?.takeIf { it.isNotBlank() } ?: tr("未绑定"), busy = busyOp == "find_by_phone") {
                    saveSwitch("find_by_phone", it)
                }
                PyRowDivider()
                SwitchRow(tr("QQ号"), flags?.findByQQ == true, subtitle = (profile?.bindUin ?: 0L).takeIf { it > 0 }?.toString() ?: tr("未绑定"), busy = busyOp == "find_by_qq") {
                    saveSwitch("find_by_qq", it)
                }
            }

            ProfileSection(
                tr("可通过以下方式添加我"),
                footer = tr("关闭后，其他用户将不能通过上述方式添加你为朋友。"),
            ) {
                SwitchRow(tr("群聊"), flags?.addByGroup == true, busy = busyOp == "add_by_group") { saveSwitch("add_by_group", it) }
                PyRowDivider()
                SwitchRow(tr("我的二维码"), flags?.addByQRCode == true, busy = busyOp == "add_by_qrcode") { saveSwitch("add_by_qrcode", it) }
                PyRowDivider()
                SwitchRow(tr("名片"), flags?.addByCard == true, busy = busyOp == "add_by_card") { saveSwitch("add_by_card", it) }
                PyRowDivider()
                SwitchRow(tr("其他方式"), flags?.addByOther == true, subtitle = tr("如视频号、小程序等"), busy = busyOp == "add_by_other") {
                    saveSwitch("add_by_other", it)
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** 开关行：标题 + 可选副标题 + PySwitch。 */
@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    subtitle: String? = null,
    busy: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = PyTheme.type.body, color = PyTheme.colors.primaryText)
            if (subtitle != null) Text(subtitle, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
        }
        PySwitch(checked = checked, onCheckedChange = onCheckedChange, enabled = !busy, loading = busy)
    }
}
