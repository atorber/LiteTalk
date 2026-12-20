package dev.agentwechat.litetalk.contacts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 发起群聊：从已同步的联系人（DIRECT 分类）勾选 2..40 人，可选群名，一次性 create_chatroom。
 * 提交后结果不再自动重试；needs_review 时提示用户核对。
 */
@Composable
internal fun GroupCreationDialog(
    account: String,
    rows: List<ContactRow>,
    call: suspend (JSONObject) -> JSONObject,
    onClose: () -> Unit,
    onCreated: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val candidates = remember(rows) {
        rows.filter { it.category == ContactCategory.DIRECT }.sortedBy { it.title }
    }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var name by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var outcomeText by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val colors = PyTheme.colors
    val type = PyTheme.type
    val shown = remember(query, candidates) {
        if (query.isBlank()) candidates else candidates.filter { it.matches(query) }
    }
    val nameProblem = GroupCreation.nameProblem(name)
    val sizeProblem = when {
        selectedIds.size < 2 -> tr("至少选择 2 位联系人")
        selectedIds.size > FriendRequests.MAX_MEMBERS -> tr("最多选择 ") + FriendRequests.MAX_MEMBERS + tr(" 人")
        else -> null
    }

    fun submit() {
        if (submitting || outcomeText != null) return
        if (sizeProblem != null || nameProblem != null) return
        val members = selectedIds.map { it.lowercase() }.sorted()
        val operation = FriendRequests.newOperation()
        val trimmedName = name.trim().takeIf { it.isNotEmpty() }
        submitting = true
        scope.launch {
            var result: GroupCreationResult? = null
            try {
                val reply = call(FriendRequests.createChatroom(account, operation, members, trimmedName))
                result = GroupCreation.parse(reply)
            } catch (_: Exception) {
                result = null
            } finally {
                submitting = false
            }
            outcomeText = GroupCreation.statusLabel(result ?: GroupCreationResult(
                operation = operation, status = "needs_review", approvalRequired = false, roomID = null, name = null, reportedMembers = null,
            ))
            if (result?.created == true && result.roomID != null) {
                onCreated(result.roomID ?: "")
            }
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("发起群聊"), onBack = onClose)
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = PyDim.pagePadding),
        ) {
            outcomeText?.let { text ->
                Text(text, style = type.body, color = colors.primaryText, modifier = Modifier.padding(vertical = 8.dp))
                PySecondaryButton(text = tr("完成"), onClick = onClose, modifier = Modifier.fillMaxWidth())
                return@Column
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(tr("群聊名称（可选）")) },
                isError = name.isNotEmpty() && nameProblem != null,
                supportingText = { nameProblem?.let { Text(it) } },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.padding(top = 8.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text(tr("搜索联系人")) },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.padding(top = 8.dp))
            Text(tr("已选 ") + selectedIds.size + tr(" 人") + (sizeProblem?.let { " · " + it } ?: ""), style = type.footnote, color = sizeProblem?.let { colors.destructive } ?: colors.secondaryText)
            Spacer(Modifier.padding(top = 8.dp))
            if (shown.isEmpty()) {
                Text(tr("没有可选择的联系人。"), style = type.footnote, color = colors.secondaryText)
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                    items(shown, key = { it.id }) { row ->
                        val checked = row.id in selectedIds
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedIds = if (checked) selectedIds - row.id else selectedIds + row.id
                                }
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    selectedIds = if (checked) selectedIds - row.id else selectedIds + row.id
                                },
                            )
                            PyAvatar(id = row.id, label = row.title, size = 40.dp)
                            Text(
                                text = row.title,
                                style = PyTheme.type.body,
                                color = colors.primaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.padding(top = 8.dp))
            PyPrimaryButton(
                text = if (submitting) tr("正在创建…") else tr("创建群聊"),
                onClick = { confirm = true },
                enabled = !submitting && sizeProblem == null && nameProblem == null,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(tr("创建群聊（") + selectedIds.size + tr(" 人）？")) },
            text = { Text(tr("提交后不能撤回；结果以微信为准。")) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    submit()
                }) { Text(tr("创建")) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(tr("取消")) } },
        )
    }
}
