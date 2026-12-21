package dev.agentwechat.litetalk.radar

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 群聊目录（iOS ContactsHome.swift 的 GroupChatsDirectoryPanel）。
 *
 * 先翻完 directory 的全部游标页，再每批最多 2 个账号地调用 directory_names 补资料，
 * 只保留 @chatroom / @im.chatroom / @qy_g 群聊账号。行内的保存/移出操作复用
 * set_group_saved_to_contacts；对 @chatroom 之外的群聊没有 savedToContacts 字段，因此不显示该操作。
 */
@Composable
internal fun GroupChatDirectoryPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    var state by remember(account) { mutableStateOf(GroupDirectoryState()) }

    suspend fun loadGroups() {
        state = state.loadingStarted()
        val result = GroupDirectoryLoader(call).load()
        state = when (result) {
            is RadarCallResult.Ok -> state.loaded(result.value)
            is RadarCallResult.Failure -> state.loadFailed(RadarErrorText.message(result.code))
        }
    }

    fun toggleSaved(group: DirectoryGroup) {
        if (group.id in state.toggling || !canToggleGroupSaved(group)) return
        val saved = group.savedToContacts ?: return
        val target = !saved
        state = state.toggleStarted(group.id)
        scope.launch {
            val reply = try {
                call(GroupDirectoryRequests.setSavedToContacts(group.id, target))
            } catch (e: CancellationException) {
                state = state.copy(toggling = state.toggling - group.id)
                throw e
            } catch (e: Exception) {
                state = state.toggleFailed(group.id, RadarErrorText.message("transport_unavailable"))
                return@launch
            }
            state = when (val parsed = GroupDirectoryResponses.savedToContacts(reply)) {
                is RadarCallResult.Ok -> state.toggleSucceeded(group.id, parsed.value)
                is RadarCallResult.Failure -> state.toggleFailed(group.id, RadarErrorText.message(parsed.code))
            }
        }
    }

    LaunchedEffect(account) { loadGroups() }
    BackHandler(onBack = onBack)

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("群聊目录"),
            onBack = onBack,
            actions = {
                if (state.loading) {
                    PySpinner(size = PySpinnerSize.Sm)
                } else {
                    TextButton(onClick = { scope.launch { loadGroups() } }) {
                        Text(tr("刷新"))
                    }
                }
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
            Spacer(Modifier.height(8.dp))
            PySearchField(
                value = state.query,
                onValueChange = { state = state.queryChanged(it) },
                placeholder = tr("搜索群聊"),
            )
            state.errorMessage?.let { message ->
                Spacer(Modifier.height(8.dp))
                PyNotice(
                    content = message,
                    tone = PyNoticeTone.Error,
                    action = PyNoticeAction(
                        text = tr("重试"),
                        onClick = { scope.launch { loadGroups() } },
                    ),
                )
            }
            if (state.loading && !state.loaded) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 24.dp),
                ) {
                    PySpinner(size = PySpinnerSize.Sm)
                    Text(
                        text = tr("正在加载群聊…"),
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                }
            } else {
                val visible = state.visibleGroups
                Spacer(Modifier.height(4.dp))
                state.summary?.let { summary ->
                    Text(
                        text = summary,
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
                when {
                    state.loaded && visible.isEmpty() && state.errorMessage == null -> {
                        PyEmptyState(
                            icon = PyIcons.contacts,
                            title = if (state.query.isBlank()) tr("暂无群聊") else tr("没有找到匹配的群聊"),
                        )
                    }
                    visible.isNotEmpty() -> {
                        PyGroupedCard {
                            visible.forEachIndexed { index, group ->
                                if (index > 0) {
                                    PyRowDivider(Modifier.padding(start = 70.dp))
                                }
                                GroupDirectoryRow(
                                    group = group,
                                    toggling = group.id in state.toggling,
                                    onToggle = { toggleSaved(group) },
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    state.dialogMessage?.let { message ->
        PyDialog(
            onDismiss = { state = state.dismissDialog() },
            title = tr("群聊"),
            size = PyDialogSize.Sm,
            showClose = false,
            actions = {
                TextButton(onClick = { state = state.dismissDialog() }) {
                    Text(tr("好"))
                }
            },
        ) {
            Text(text = message, style = type.body, color = colors.primaryText)
        }
    }
}

@Composable
private fun GroupDirectoryRow(
    group: DirectoryGroup,
    toggling: Boolean,
    onToggle: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = group.id, size = 46.dp, label = group.title, room = group.id)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(text = group.title, style = type.body, color = colors.primaryText)
            if (group.id != group.title) {
                Text(text = group.id, style = type.caption2, color = colors.secondaryText)
            }
            if (group.savedToContacts == false) {
                Text(
                    text = tr("未保存到通讯录"),
                    style = type.caption2,
                    color = colors.warning,
                )
            }
        }
        if (canToggleGroupSaved(group)) {
            if (toggling) {
                PySpinner(
                    size = PySpinnerSize.Sm,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            } else {
                TextButton(onClick = onToggle) {
                    Text(
                        text = if (group.savedToContacts == true) {
                            tr("移出通讯录")
                        } else {
                            tr("保存到通讯录")
                        },
                        style = type.footnote,
                    )
                }
            }
        }
    }
}
