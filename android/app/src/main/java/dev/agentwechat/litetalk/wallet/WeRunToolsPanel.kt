package dev.agentwechat.litetalk.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 微信运动管理（对应 iOS WeRunHistoryAndSettingsSheet）。
 *
 * 包含：近期每日步数趋势（op=step_list）、历史步数记录（op=history）、
 * 封面与签名（op=update_cover / rank_setting）、关注好友管理（op=follow）。
 * Android 无 HealthKit，不做步数同步区块。
 */
@Composable
internal fun WeRunToolsPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    initialCoverUrl: String?,
    championCoverUrl: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()

    var history by remember { mutableStateOf<List<WeRunHistoryDay>>(emptyList()) }
    var followers by remember { mutableStateOf<List<String>>(emptyList()) }
    var stepItems by remember { mutableStateOf<List<WeRunStepItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var coverUrl by remember { mutableStateOf(initialCoverUrl?.trim().orEmpty()) }
    var motto by remember { mutableStateOf("") }
    var followInput by remember { mutableStateOf("") }
    var rankPublic by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf<String?>(null) }
    var coverBusy by remember { mutableStateOf(false) }
    var settingBusy by remember { mutableStateOf(false) }
    var followBusy by remember { mutableStateOf(false) }

    suspend fun loadAll() {
        loading = true
        val historyReply = runCatching { call(WalletRequests.werunHistory(account)) }.getOrNull()
        if (historyReply != null) {
            when (val result = WalletResponses.werunExt(historyReply)) {
                is WalletResult.Ok -> history = result.value.history
                is WalletResult.Error -> Unit
            }
        }
        val followersReply = runCatching { call(WalletRequests.werunFollowers()) }.getOrNull()
        if (followersReply != null) {
            when (val result = WalletResponses.werunExt(followersReply)) {
                is WalletResult.Ok -> followers = result.value.followers
                is WalletResult.Error -> Unit
            }
        }
        val stepReply = runCatching { call(WalletRequests.werunStepList()) }.getOrNull()
        if (stepReply != null) {
            when (val result = WalletResponses.werunExt(stepReply)) {
                is WalletResult.Ok -> stepItems = result.value.stepItems
                is WalletResult.Error -> Unit
            }
        }
        loading = false
    }

    LaunchedEffect(Unit) { loadAll() }

    fun submitCover() {
        if (coverBusy) return
        coverBusy = true
        scope.launch {
            val reply = runCatching {
                call(WalletRequests.werunUpdateCover(coverUrl.trim(), motto.trim()))
            }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunExt(reply)
            }
            notice = when (result) {
                is WalletResult.Ok -> tr("已更新运动封面与签名")
                is WalletResult.Error -> result.message
            }
            coverBusy = false
        }
    }

    fun submitSetting(enabled: Boolean) {
        rankPublic = enabled
        if (settingBusy) return
        settingBusy = true
        scope.launch {
            val reply = runCatching { call(WalletRequests.werunRankSetting(enabled)) }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunExt(reply)
            }
            if (result is WalletResult.Error) notice = result.message
            settingBusy = false
        }
    }

    fun setFollow(raw: String, follow: Boolean) {
        val u = raw.trim()
        if (u.isEmpty() || followBusy) return
        followBusy = true
        scope.launch {
            val reply = runCatching { call(WalletRequests.werunFollow(u, follow)) }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunExt(reply)
            }
            when (result) {
                is WalletResult.Ok -> {
                    if (follow) followInput = ""
                    loadAll()
                }
                is WalletResult.Error -> notice = result.message
            }
            followBusy = false
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("微信运动管理"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("关闭"),
                    onClick = onBack,
                    icon = PyIcons.close,
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            if (notice != null) {
                PyNotice(
                    content = notice,
                    tone = PyNoticeTone.Info,
                    action = PyNoticeAction(text = tr("好"), onClick = { notice = null }),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }

            Spacer(Modifier.height(12.dp))
            PySectionHeader(tr("近期每日步数趋势"))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.cardBackground)
                    .padding(16.dp),
            ) {
                if (loading && stepItems.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PySpinner(size = PySpinnerSize.Xs)
                        Spacer(Modifier.padding(start = 6.dp))
                        Text(
                            text = tr("正在加载步数趋势…"),
                            style = PyTheme.type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                } else if (stepItems.isEmpty()) {
                    Text(
                        text = tr("暂无步数趋势数据"),
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                    )
                } else {
                    val recent = WalletLogic.recentStepItems(stepItems)
                    val ceiling = WalletLogic.trendCeiling(recent)
                    recent.forEach { item ->
                        val ratio = (item.step.toFloat() / ceiling.toFloat()).coerceIn(0f, 1f).coerceAtLeast(0.02f)
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = WalletLogic.shortMonthDay(item.timestamp),
                                    style = PyTheme.type.caption.copy(fontWeight = FontWeight.Medium),
                                    color = colors.secondaryText,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = tr("{0} 步", item.step),
                                    style = PyTheme.type.subheadline.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = WeRunGreen,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.separator),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(ratio)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(50))
                                        .background(WeRunGreen.copy(alpha = 0.85f)),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            PySectionHeader(tr("历史步数记录"))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.cardBackground)
                    .padding(16.dp),
            ) {
                if (loading && history.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PySpinner(size = PySpinnerSize.Xs)
                        Spacer(Modifier.padding(start = 6.dp))
                        Text(
                            text = tr("正在加载…"),
                            style = PyTheme.type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                } else if (history.isEmpty()) {
                    Text(
                        text = tr("暂无历史记录"),
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                    )
                } else {
                    WalletLogic.sortedHistory(history).forEachIndexed { index, day ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = WalletLogic.shortMonthDay(day.timestamp),
                                    style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.Bold),
                                    color = colors.primaryText,
                                )
                                if (day.rankDesc.isNotBlank()) {
                                    Text(
                                        text = day.rankDesc,
                                        style = PyTheme.type.caption,
                                        color = colors.secondaryText,
                                    )
                                }
                            }
                            Text(
                                text = tr("{0} 步", day.steps),
                                style = PyTheme.type.headline.copy(fontFeatureSettings = "tnum"),
                                color = colors.tintTeal,
                            )
                        }
                        if (index != history.lastIndex) PyRowDivider()
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            PySectionHeader(tr("封面与签名"))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.cardBackground)
                    .padding(16.dp),
            ) {
                val presetMine = initialCoverUrl?.trim().orEmpty()
                val presetChamp = championCoverUrl?.trim().orEmpty()
                if (presetMine.isNotEmpty() || presetChamp.isNotEmpty()) {
                    Text(
                        text = tr("使用已有封面"),
                        style = PyTheme.type.caption,
                        color = colors.secondaryText,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (presetMine.isNotEmpty()) {
                            CoverPresetChip(
                                label = tr("当前个人封面"),
                                selected = coverUrl == presetMine,
                                onClick = { coverUrl = presetMine },
                            )
                        }
                        if (presetChamp.isNotEmpty() && presetChamp != presetMine) {
                            CoverPresetChip(
                                label = tr("今日冠军封面"),
                                selected = coverUrl == presetChamp,
                                onClick = { coverUrl = presetChamp },
                            )
                        }
                        CoverPresetChip(
                            label = tr("不修改 / 手动指定"),
                            selected = coverUrl.isBlank(),
                            onClick = { coverUrl = "" },
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                }
                OutlinedTextField(
                    value = coverUrl,
                    onValueChange = { coverUrl = it },
                    label = { Text(tr("封面图片 URL (https://...)")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = motto,
                    onValueChange = { motto = it },
                    label = { Text(tr("运动签名 / 座右铭")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                PyPrimaryButton(
                    text = tr("更新封面与签名"),
                    onClick = { submitCover() },
                    enabled = !coverBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr("参与好友步数排行榜"),
                        style = PyTheme.type.body,
                        color = colors.primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    PySwitch(
                        checked = rankPublic,
                        onCheckedChange = { submitSetting(it) },
                        enabled = !settingBusy,
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            PySectionHeader(tr("运动关注好友"))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.cardBackground)
                    .padding(16.dp),
            ) {
                Text(
                    text = tr("暂无可添加的好友联系人，可通过下方手动输入添加。"),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = followInput,
                    onValueChange = { followInput = it },
                    label = { Text(tr("好友微信号")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                PyPrimaryButton(
                    text = tr("关注"),
                    onClick = { setFollow(followInput, true) },
                    enabled = followInput.isNotBlank() && !followBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                followers.forEach { name ->
                    PyRowDivider(Modifier.padding(top = 8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = name,
                            style = PyTheme.type.body,
                            color = colors.primaryText,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = tr("取消关注"),
                            style = PyTheme.type.subheadline,
                            color = colors.destructive,
                            modifier = Modifier
                                .clickable(enabled = !followBusy) { setFollow(name, false) }
                                .padding(horizontal = 6.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 「使用已有封面」预设的小选择条。 */
@Composable
private fun CoverPresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) colors.accent.copy(alpha = 0.16f) else colors.separator.copy(alpha = 0.5f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = PyTheme.type.caption,
            color = if (selected) colors.accent else colors.secondaryText,
        )
    }
}
