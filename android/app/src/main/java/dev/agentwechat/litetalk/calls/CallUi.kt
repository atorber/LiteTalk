package dev.agentwechat.litetalk.calls

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import dev.agentwechat.litetalk.chat.ContactCardChoice
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay
import dev.agentwechat.litetalk.i18n.tr

/** 来电横幅：直聊来电（接听 / 拒接）与群通话邀请（加入）。 */
@Composable
internal fun IncomingCallBanner(
    notice: CallNotices.Notice?,
    conference: CallNotices.Conference?,
    canAnswer: Boolean,
    canDecline: Boolean,
    canJoin: Boolean,
    declining: Boolean,
    onAnswer: () -> Unit,
    onDecline: () -> Unit,
    onJoin: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (notice == null && conference == null) return
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
        PyGroupedCard {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PyAvatar(
                        id = notice?.caller ?: conference?.groupId ?: "",
                        size = 40.dp,
                        symbol = if (notice?.video == true) PyIcons.video else PyIcons.call,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (notice != null) {
                                if (notice.video) tr("视频通话来电") else tr("语音通话来电")
                            } else {
                                tr("群通话邀请")
                            },
                            style = type.headline,
                            color = colors.primaryText,
                        )
                        Text(
                            text = notice?.caller ?: conference?.caller ?: "",
                            style = type.footnote,
                            color = colors.secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (conference != null) {
                            Text(
                                text = conference.groupId,
                                style = type.footnote,
                                color = colors.tertiaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (notice != null) {
                        PyPrimaryButton(
                            text = if (canAnswer) tr("接听") else tr("暂不可接听"),
                            onClick = onAnswer,
                            enabled = canAnswer,
                            modifier = Modifier.weight(1f),
                        )
                        PySecondaryButton(
                            text = if (declining) tr("正在拒接…") else if (canDecline) tr("拒接") else tr("暂不可拒接"),
                            onClick = onDecline,
                            enabled = canDecline && !declining,
                            modifier = Modifier.weight(1f),
                        )
                    } else if (conference != null) {
                        PyPrimaryButton(
                            text = if (canJoin) tr("加入") else tr("暂不可加入"),
                            onClick = onJoin,
                            enabled = canJoin,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/** 全屏通话界面：通话音量的静音 / 免提 / 挂断，群通话可追加邀请成员。 */
@Composable
internal fun CallScreen(
    display: CallDisplay,
    candidates: List<ContactCardChoice>,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onInvite: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var inviteOpen by remember(display.id) { mutableStateOf(false) }
    var elapsed by remember(display.id) { mutableIntStateOf(0) }
    LaunchedEffect(display.id, display.phase) {
        if (display.phase != CallPhase.READY) return@LaunchedEffect
        while (true) {
            delay(1000)
            elapsed++
        }
    }
    Column(
        modifier.fillMaxSize().background(colors.groupedBackground).padding(PyDim.pagePadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(24.dp))
        PyAvatar(
            id = display.directPeer ?: display.conferenceGroup ?: "",
            size = 96.dp,
            symbol = if (display.video) PyIcons.video else PyIcons.call,
        )
        Text(
            text = display.name.ifBlank { display.directPeer ?: display.conferenceGroup ?: tr("通话") },
            style = type.largeTitle,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = display.phase.title,
            style = type.body,
            color = colors.secondaryText,
        )
        if (display.phase == CallPhase.READY) {
            Text(
                text = formatElapsed(elapsed),
                style = type.footnote,
                color = colors.tertiaryText,
            )
        }
        val summary = CallRequests.invitationSummaryText(display.invitationSummary)
        if (summary != null) {
            Text(text = summary, style = type.footnote, color = colors.secondaryText)
        }
        if (display.invitedMembers.isNotEmpty()) {
            Text(
                text = tr("已邀请 ") + display.invitedMembers.size + tr(" 位成员"),
                style = type.footnote,
                color = colors.tertiaryText,
            )
        }
        Spacer(Modifier.weight(1f))
        if (display.conference && display.phase == CallPhase.READY) {
            PySecondaryButton(
                text = if (display.invitationsHeld || display.pendingInvite != null) tr("邀请成员（暂不可再发）") else tr("邀请成员"),
                onClick = { inviteOpen = true },
                enabled = !display.invitationsHeld && display.pendingInvite == null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onToggleMute, enabled = display.phase == CallPhase.READY) {
                Icon(
                    imageVector = if (display.muted) PyIcons.muted else PyIcons.voice,
                    contentDescription = if (display.muted) tr("取消静音") else tr("静音"),
                    tint = if (display.phase == CallPhase.READY) colors.accent else colors.tertiaryText,
                )
            }
            IconButton(onClick = onToggleSpeaker, enabled = display.phase == CallPhase.READY) {
                Icon(
                    imageVector = PyIcons.video,
                    contentDescription = if (display.speakerEnabled) tr("关闭免提") else tr("打开免提"),
                    tint = if (display.speakerEnabled) colors.accent else colors.tertiaryText,
                )
            }
            IconButton(onClick = onHangup) {
                Icon(
                    imageVector = PyIcons.close,
                    contentDescription = tr("挂断"),
                    tint = colors.destructive,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    if (inviteOpen) {
        CallInviteDialog(
            candidates = candidates.filter { it.username !in display.invitedMembers },
            onPick = {
                inviteOpen = false
                onInvite(it)
            },
            onClose = { inviteOpen = false },
        )
    }
}

/** 「邀请成员」：从本机通讯录缓存里挑普通联系人（首期不上媒体、不搜索云端）。 */
@Composable
private fun CallInviteDialog(
    candidates: List<ContactCardChoice>,
    onPick: (List<String>) -> Unit,
    onClose: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var selected by remember { mutableStateOf(setOf<String>()) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(tr("邀请成员"), style = type.headline) },
        text = {
            if (candidates.isEmpty()) {
                Text(tr("本机通讯录缓存里没有可邀请的联系人。"), style = type.footnote, color = colors.secondaryText)
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(candidates, key = { it.username }) { choice ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = PyDim.minTouch)
                                .clickable {
                                    selected = if (choice.username in selected) {
                                        selected - choice.username
                                    } else {
                                        selected + choice.username
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = choice.username in selected,
                                onCheckedChange = { checked ->
                                    selected = if (checked) selected + choice.username else selected - choice.username
                                },
                            )
                            Text(
                                text = choice.name.ifBlank { choice.username },
                                style = type.body,
                                color = colors.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPick(selected.toList()) }, enabled = selected.isNotEmpty()) {
                Text(tr("邀请 "), color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(tr("取消"), color = colors.secondaryText) }
        },
    )
}

/** 通话计时文案（秒 → mm:ss）。 */
internal fun formatElapsed(seconds: Int): String {
    val safe = if (seconds < 0) 0 else seconds
    val minutes = safe / 60
    val remainder = safe % 60
    return minutes.toString().padStart(2, '0') + ":" + remainder.toString().padStart(2, '0')
}