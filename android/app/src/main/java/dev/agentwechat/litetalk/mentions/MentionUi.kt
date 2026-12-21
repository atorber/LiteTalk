package dev.agentwechat.litetalk.mentions

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import org.json.JSONObject

/**
 * Group member picker for composing a mention. Mirrors iOS ChatConversationUI MemberPicker:
 * verified members, search, multi-select, @everyone (owner/admin only) and confirm.
 *
 * Passing [call] = InboxController.featureCall makes the picker re-verify the roster on
 * every open and on retry. Passing call = null trusts [initialRoster] (cached roster) and
 * does no network work. onConfirm receives the selected member ids in pick order (empty when
 * everyone=true) and everyone; it does NOT close the dialog. Close the picker from the
 * callback after applying the selection. onDismiss handles cancel/back/close.
 */
@Composable
internal fun MemberPicker(
    threadId: String,
    account: String,
    chosen: List<String>,
    everyone: Boolean,
    onConfirm: (List<String>, Boolean) -> Unit,
    onDismiss: () -> Unit,
    initialRoster: MentionRoster? = null,
    call: (suspend (JSONObject) -> JSONObject)? = null,
) {
    key(threadId) {
        MemberPickerBody(
            threadId = threadId,
            account = account,
            chosen = chosen,
            everyone = everyone,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            initialRoster = initialRoster,
            call = call,
        )
    }
}

@Composable
private fun MemberPickerBody(
    threadId: String,
    account: String,
    chosen: List<String>,
    everyone: Boolean,
    onConfirm: (List<String>, Boolean) -> Unit,
    onDismiss: () -> Unit,
    initialRoster: MentionRoster?,
    call: (suspend (JSONObject) -> JSONObject)?,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    var limit by remember { mutableStateOf(50) }
    var roster by remember { mutableStateOf(initialRoster) }
    var verified by remember { mutableStateOf(call == null) }
    var loading by remember { mutableStateOf(call != null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var localChosen by remember { mutableStateOf(if (everyone) emptyList() else chosen.distinct()) }
    var localEveryone by remember { mutableStateOf(everyone) }

    LaunchedEffect(threadId, attempt) {
        val loader = call ?: return@LaunchedEffect
        loading = true
        failed = false
        val result = loadMentionCandidates(account, threadId, loader)
        result.onSuccess { loaded ->
            roster = loaded
            verified = true
            failed = false
            loading = false
            if (localEveryone && !MentionRules.canOfferEveryone(loaded, account, threadId)) {
                localEveryone = false
            }
        }.onFailure {
            verified = false
            failed = true
            loading = false
            localEveryone = false
        }
    }

    val choices = MentionRules.mentionChoices(roster, account)
    val offersEveryone = verified && MentionRules.canOfferEveryone(roster, account, threadId)
    val validRoom = MentionRules.validRoom(threadId)
    val filtered = MentionTrigger.filter(choices, query)
    val visible = filtered.take(limit)
    val doneLabel = when {
        localEveryone -> tr("完成（所有人）")
        localChosen.isNotEmpty() -> tr("完成（{0}）", localChosen.size)
        else -> tr("完成")
    }

    PyDialog(
        onDismiss = onDismiss,
        title = tr("提及群成员"),
        size = PyDialogSize.Lg,
        onBack = onDismiss,
        actions = {
            TextButton(onClick = onDismiss) { Text(tr("取消")) }
            PyPrimaryButton(
                text = doneLabel,
                onClick = { onConfirm(if (localEveryone) emptyList() else localChosen.toList(), localEveryone) },
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PySearchField(
                value = query,
                onValueChange = {
                    query = it
                    limit = 50
                },
                placeholder = tr("群昵称、备注或账号"),
                modifier = Modifier.fillMaxWidth(),
            )

            if (validRoom) {
                PyGroupedCard {
                    when {
                        loading -> Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PySpinner(size = PySpinnerSize.Sm)
                            Spacer(Modifier.width(8.dp))
                            Text(tr("正在核验群权限"), style = type.footnote, color = colors.secondaryText)
                        }

                        failed -> Column(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PySecondaryButton(
                                text = tr("重新核验群权限"),
                                onClick = {
                                    loading = true
                                    attempt += 1
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }

                        offersEveryone -> EveryoneRow(
                            selected = localEveryone,
                            onValueChange = { checked ->
                                localEveryone = checked
                                if (checked) localChosen = emptyList()
                            },
                        )

                        else -> Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = PyIcons.shield,
                                contentDescription = null,
                                tint = colors.secondaryText,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(tr("当前无法使用 @所有人"), style = type.body, color = colors.secondaryText)
                        }
                    }
                }
                Text(
                    text = tr("仅群主或管理员可使用。不能与单个成员一起选择，发送前需再次确认。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (failed) {
                Text(
                    text = tr("未能更新，未变更当前选择。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            when {
                choices.isEmpty() -> {
                    PyEmptyState(
                        icon = PyIcons.person,
                        title = tr("暂无已核实的群成员"),
                        description = tr("更新群成员名单后再选择。"),
                    )
                    PySecondaryButton(
                        text = if (loading) tr("正在更新群成员") else tr("更新群成员"),
                        onClick = {
                            loading = true
                            attempt += 1
                        },
                        enabled = call != null && !loading,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                filtered.isEmpty() -> PyEmptyState(
                    icon = PyIcons.search,
                    title = tr("没有匹配的群成员"),
                    description = tr("试试群昵称、好友备注、昵称或账号。"),
                )

                else -> {
                    PyGroupedCard {
                        visible.forEachIndexed { index, member ->
                            val selected = member.id in localChosen
                            MemberRow(
                                member = member,
                                threadId = threadId,
                                selected = selected,
                                enabled = !localEveryone,
                                onSelect = { checked ->
                                    localChosen = if (checked) {
                                        if (member.id in localChosen) localChosen else localChosen + member.id
                                    } else {
                                        localChosen - member.id
                                    }
                                },
                            )
                            if (index != visible.lastIndex) PyRowDivider(Modifier.padding(start = 56.dp))
                        }
                    }
                    if (filtered.size > limit) {
                        PySecondaryButton(
                            text = tr("显示更多成员"),
                            onClick = { limit += 50 },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EveryoneRow(selected: Boolean, onValueChange: (Boolean) -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = onValueChange)
            .semantics { stateDescription = if (selected) tr("已选") else tr("未选") }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = PyIcons.contacts,
            contentDescription = null,
            tint = colors.tintOrange,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = tr("所有人"),
            style = type.body,
            color = colors.primaryText,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
        )
        SelectionMark(selected)
    }
}

@Composable
private fun MemberRow(
    member: MentionMember,
    threadId: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val displayName = MentionRules.displayName(member)
    val details = MentionRules.memberSearchDetails(member).joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = onSelect)
            .semantics { stateDescription = if (selected) tr("已选") else tr("未选") }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = member.id, size = 32.dp, label = displayName, room = threadId)
        Column(
            modifier = Modifier.weight(1f).padding(start = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = displayName,
                style = type.body,
                color = if (enabled) colors.primaryText else colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (details.isNotBlank()) {
                Text(
                    text = details,
                    style = type.caption,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (member.displayName != member.id) {
                Text(
                    text = member.id,
                    style = type.caption2,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(modifier = Modifier.padding(start = 8.dp)) { SelectionMark(selected) }
    }
}

@Composable
private fun SelectionMark(selected: Boolean) {
    val colors = PyTheme.colors
    if (selected) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(colors.accent),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = null,
                tint = colors.accentContentColor(),
                modifier = Modifier.size(16.dp),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .size(22.dp)
                .border(1.5.dp, colors.tertiaryText, CircleShape),
        )
    }
}

