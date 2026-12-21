package dev.agentwechat.litetalk.contacts

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ContactCardChoice
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

private enum class GroupEditorKind { NAME, MY_NAME, ANNOUNCEMENT, REMARK, ADD, REMOVE, LEAVE, QR }

/** 群管理对话框：先 open_group_management 取得快照/version，每次写入用新 operation。 */
@Composable
internal fun GroupManagementDialog(
    account: String,
    room: String,
    call: suspend (JSONObject) -> JSONObject,
    loadContactChoices: (suspend () -> List<ContactCardChoice>)? = null,
    onDismiss: () -> Unit,
    onLeft: () -> Unit = onDismiss,
) {
    var snapshot by remember(room) { mutableStateOf<GroupSnapshot?>(null) }
    var loading by remember(room) { mutableStateOf(true) }
    var busy by remember(room) { mutableStateOf(false) }
    var failure by remember(room) { mutableStateOf<String?>(null) }
    var notice by remember(room) { mutableStateOf<String?>(null) }
    var editor by remember(room) { mutableStateOf<GroupEditorKind?>(null) }
    var blocked by remember(room) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun load() {
        loading = true
        failure = null
        try {
            val reply = call(GroupRequests.open(room))
            val result = GroupRequests.parseOpen(reply)
            if (result?.departedRoom != null) { onLeft(); return }
            val value = result?.snapshot
            if (value == null) {
                failure = replyProblem(reply) ?: tr("无法读取群管理信息")
            } else {
                snapshot = value
                blocked = false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: tr("无法读取群管理信息")
        } finally {
            loading = false
        }
    }

    fun submit(change: JSONObject, success: String) {
        val current = snapshot ?: return
        if (busy || blocked) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                val reply = call(GroupRequests.edit(account, GroupRequests.newOperation(), current.version, change))
                val result = GroupRequests.parseEdit(reply)
                if (result == null) {
                    failure = replyProblem(reply) ?: tr("服务端返回了无法识别的群管理结果")
                    blocked = true
                } else if (result.departedRoom != null) {
                    editor = null
                    onLeft()
                } else {
                    result.observed?.let { snapshot = it }
                    val conclusive = result.status in setOf("confirmed", "stale", "rejected", "not_submitted")
                    if (result.approvalRequired || result.status == "needs_review" || !conclusive) {
                        blocked = true
                        notice = when {
                            result.approvalRequired -> tr("此操作需要确认，结果尚未确认；请重新读取群资料核对。")
                            result.status == "needs_review" -> GroupRequests.statusLabel(result.status)
                            else -> tr("操作结果未确认；请重新读取群资料核对，不要直接重复提交。")
                        }
                    } else {
                        notice = if (result.confirmed) success else GroupRequests.statusLabel(result.status)
                    }
                    if (!blocked && result.observed == null) load()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: tr("群管理操作失败")
                blocked = true
            } finally {
                busy = false
            }
        }
    }

    fun submitSimple(request: JSONObject, expectedKind: String, success: String) {
        if (busy || blocked) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                val reply = call(request)
                if (reply.optString("kind") == expectedKind && reply.optBoolean("accepted")) {
                    notice = success
                    load()
                } else {
                    failure = replyProblem(reply) ?: tr("群管理操作未完成")
                    blocked = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: tr("群管理操作失败")
                blocked = true
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(room) { load() }

    val value = snapshot
    if (editor == null) {
        AlertDialog(
            onDismissRequest = { if (!busy) onDismiss() },
            title = { Text(tr("群聊管理")) },
            text = {
                Column(
                    Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(tr("正在读取群管理信息…"), style = PyTheme.type.footnote)
                    }
                    failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                    notice?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.accent) }
                    if (blocked) {
                        Text(tr("结果未确认：请先重新读取群资料核对，不要直接重复提交。"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                        TextButton(onClick = { editor = null; scope.launch { load() } }, enabled = !busy) { Text(tr("重新读取群资料")) }
                    }
                    if (value != null) GroupSnapshotContent(
                        snapshot = value,
                        account = account,
                        busy = busy || blocked || loading,
                        canInvite = loadContactChoices != null,
                        onEdit = { editor = it },
                        onClearAnnouncement = { submit(GroupRequests.changeClearAnnouncement(room), tr("群公告已清空")) },
                        onSetSaved = { saved ->
                            submitSimple(
                                GroupRequests.setSavedToContacts(room, saved),
                                "group_saved_set",
                                if (saved) tr("已保存到通讯录") else tr("已从通讯录移除"),
                            )
                        },
                    )
                }
            },
            confirmButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("关闭")) } },
        )
    }

    val snap = value ?: return
    when (editor) {
        GroupEditorKind.NAME -> GroupTextDialog(
            title = tr("修改群聊名称"),
            initial = snap.title.orEmpty(),
            label = tr("群聊名称"),
            validate = { GroupRequests.displayProblem(it) },
            onDismiss = { editor = null },
            onSubmit = { editor = null; submit(GroupRequests.changeRename(room, it), tr("群聊名称已修改")) },
        )
        GroupEditorKind.MY_NAME -> GroupTextDialog(
            title = tr("修改我在本群的昵称"),
            initial = snap.myName.orEmpty(),
            label = tr("群内昵称（留空表示清除）"),
            validate = { GroupRequests.displayProblem(it, allowEmpty = true) },
            onDismiss = { editor = null },
            onSubmit = { editor = null; submit(GroupRequests.changeMyName(room, it), tr("群内昵称已修改")) },
        )
        GroupEditorKind.ANNOUNCEMENT -> GroupTextDialog(
            title = tr("修改群公告"),
            initial = snap.announcement.orEmpty(),
            label = tr("群公告"),
            helper = tr("最多 2000 字；首尾不能有空格或换行。"),
            multiline = true,
            validate = { GroupRequests.announcementProblem(it) },
            onDismiss = { editor = null },
            onSubmit = { editor = null; submit(GroupRequests.changeSetAnnouncement(room, it), tr("群公告已更新")) },
        )
        GroupEditorKind.REMARK -> GroupTextDialog(
            title = tr("修改群备注"),
            initial = snap.remark.orEmpty(),
            label = tr("群备注（留空表示清除）"),
            helper = tr("备注只保存在你这边，不会通知群成员。"),
            validate = { GroupRequests.remarkProblem(it) },
            onDismiss = { editor = null },
            onSubmit = {
                editor = null
                submitSimple(GroupRequests.setRemark(room, it), "group_remark_set", tr("群备注已更新"))
            },
        )
        GroupEditorKind.ADD -> loadContactChoices?.let { loader ->
            GroupAddMembersDialog(
                snapshot = snap,
                account = account,
                load = loader,
                onDismiss = { editor = null },
                onSubmit = { editor = null; submit(GroupRequests.changeAddMembers(room, it), tr("已邀请所选成员")) },
            )
        }
        GroupEditorKind.REMOVE -> GroupRemoveMembersDialog(
            snapshot = snap,
            account = account,
            onDismiss = { editor = null },
            onSubmit = { editor = null; submit(GroupRequests.changeRemoveMembers(room, it), tr("已移出所选成员")) },
        )
        GroupEditorKind.LEAVE -> AlertDialog(
            onDismissRequest = { editor = null },
            title = { Text(tr("退出群聊")) },
            text = { Text(tr("确定退出「{0}」？退出后你将不再收到该群消息，想要回来需由其他成员重新邀请。", snap.displayTitle)) },
            confirmButton = {
                TextButton(onClick = { editor = null; submit(GroupRequests.changeLeave(room), tr("已退出群聊")) }) { Text(tr("退出")) }
            },
            dismissButton = { TextButton(onClick = { editor = null }) { Text(tr("取消")) } },
        )
        GroupEditorKind.QR -> GroupQrCodeDialog(room = room, call = call, onDismiss = { editor = null })
        null -> Unit
    }
}

@Composable
private fun GroupSnapshotContent(
    snapshot: GroupSnapshot,
    account: String,
    busy: Boolean,
    canInvite: Boolean,
    onEdit: (GroupEditorKind) -> Unit,
    onClearAnnouncement: () -> Unit,
    onSetSaved: (Boolean) -> Unit,
) {
    val text = PyTheme.type
    val colors = PyTheme.colors
    Text(snapshot.displayTitle, style = text.headline, color = colors.primaryText)
    Text(tr("群聊 ID：{0}", snapshot.room), style = text.footnote, color = colors.secondaryText)
    Text(tr("群聊名称：{0}", snapshot.title ?: "未读取到"), style = text.body)
    Text(tr("我在本群的昵称：{0}", snapshot.myName?.ifEmpty { "（空）" } ?: "未读取到"), style = text.body)
    Text(tr("群备注：{0}", snapshot.remark ?: "（未设置）"), style = text.body)
    snapshot.savedToContacts?.let { saved ->
        Text(tr("保存到通讯录：{0}", if (saved) "已保存" else "未保存"), style = text.body)
    }
    Text(tr("群公告：{0}", snapshot.announcement ?: "（无，或未读取到）"), style = text.body)
    if (!snapshot.rosterComplete) Text(tr("群成员名单不完整，以下成员可能缺少部分信息。"), style = text.footnote, color = colors.secondaryText)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onEdit(GroupEditorKind.NAME) }, enabled = !busy) { Text(tr("改群名")) }
        TextButton(onClick = { onEdit(GroupEditorKind.MY_NAME) }, enabled = !busy) { Text(tr("改我的昵称")) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onEdit(GroupEditorKind.REMARK) }, enabled = !busy) { Text(tr("改群备注")) }
        TextButton(onClick = { onEdit(GroupEditorKind.ADD) }, enabled = !busy && canInvite) { Text(tr("邀请成员")) }
    }
    if (snapshot.canRemove && snapshot.announcement != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { onEdit(GroupEditorKind.ANNOUNCEMENT) }, enabled = !busy) { Text(if (snapshot.announcement.isEmpty()) tr("发布群公告") else tr("改群公告")) }
            if (snapshot.announcement.isNotEmpty()) TextButton(onClick = onClearAnnouncement, enabled = !busy) { Text(tr("清空群公告")) }
        }
    } else if (snapshot.announcement != null && snapshot.announcement.isNotEmpty()) {
        Text(tr("只有群主或管理员可以修改群公告。"), style = text.footnote, color = colors.secondaryText)
    }
    snapshot.savedToContacts?.let { saved ->
        TextButton(onClick = { onSetSaved(!saved) }, enabled = !busy) { Text(if (saved) tr("从通讯录移除") else tr("保存到通讯录")) }
    }
    if (snapshot.canRemove && snapshot.removableMembers(account).isNotEmpty()) {
        TextButton(onClick = { onEdit(GroupEditorKind.REMOVE) }, enabled = !busy) { Text(tr("移出成员")) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onEdit(GroupEditorKind.QR) }, enabled = !busy) { Text(tr("群二维码")) }
        TextButton(onClick = { onEdit(GroupEditorKind.LEAVE) }, enabled = !busy) { Text(tr("退出群聊")) }
    }
    Text(tr("群成员（{0}）", snapshot.members.size), style = text.headline, color = colors.primaryText)
    snapshot.members.forEach { member ->
        val suffix = when { member.isOwner -> tr(" · 群主"); member.isAdmin -> tr(" · 管理员"); else -> "" }
        Text("${member.displayName}${suffix}  ${member.id}", style = text.footnote, color = colors.primaryText)
    }
}

@Composable
private fun GroupTextDialog(
    title: String,
    initial: String,
    label: String,
    validate: (String) -> String?,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
    helper: String? = null,
    multiline: Boolean = false,
) {
    var value by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (helper != null) Text(helper, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it; error = null },
                    label = { Text(label) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = !multiline,
                    minLines = if (multiline) 3 else 1,
                    maxLines = if (multiline) 8 else 1,
                )
                error?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val problem = validate(value)
                if (problem != null) error = problem else onSubmit(value)
            }) { Text(tr("保存")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
private fun GroupAddMembersDialog(
    snapshot: GroupSnapshot,
    account: String,
    load: suspend () -> List<ContactCardChoice>,
    onDismiss: () -> Unit,
    onSubmit: (List<String>) -> Unit,
) {
    var all by remember { mutableStateOf<List<ContactCardChoice>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf(setOf<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            all = snapshot.addableChoices(load(), account)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { failure = e.message ?: tr("无法读取联系人") }
    }
    val candidates = remember(all, query) {
        val q = query.trim()
        all.orEmpty().filter { q.isEmpty() || it.name.contains(q, ignoreCase = true) || it.username.contains(q, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("邀请成员 · 已选 {0}", chosen.size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 420.dp)) {
                OutlinedTextField(
                    value = query, onValueChange = { if (it.length <= 128) query = it },
                    label = { Text(tr("搜索联系人")) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                )
                failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                if (all == null && failure == null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(tr("正在读取联系人…"), style = PyTheme.type.footnote)
                }
                if (all != null && candidates.isEmpty()) Text(tr("没有可邀请的联系人"), style = PyTheme.type.footnote)
                LazyColumn(Modifier.heightIn(max = 260.dp)) {
                    items(candidates, key = { it.username }) { choice ->
                        val checked = choice.username in chosen
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (checked) chosen = chosen - choice.username else chosen = chosen + choice.username
                                error = null
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Column {
                                Text(choice.name, style = PyTheme.type.body)
                                Text(choice.username, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                            }
                        }
                    }
                }
                error?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
            }
        },
        confirmButton = {
            TextButton(enabled = chosen.isNotEmpty(), onClick = {
                val members = chosen.toList()
                val problem = GroupRequests.membersProblem(members, account)
                if (problem != null) error = problem else onSubmit(members)
            }) { Text(tr("邀请")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
private fun GroupRemoveMembersDialog(
    snapshot: GroupSnapshot,
    account: String,
    onDismiss: () -> Unit,
    onSubmit: (List<String>) -> Unit,
) {
    val candidates = remember(snapshot, account) { snapshot.removableMembers(account) }
    var chosen by remember { mutableStateOf(setOf<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("移出成员 · 已选 {0}", chosen.size)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 420.dp)) {
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(candidates, key = { it.id }) { member ->
                        val checked = member.id in chosen
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (checked) chosen = chosen - member.id else chosen = chosen + member.id
                                error = null
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Column {
                                Text(member.displayName, style = PyTheme.type.body)
                                Text(member.id, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                            }
                        }
                    }
                }
                error?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
            }
        },
        confirmButton = {
            TextButton(enabled = chosen.isNotEmpty(), onClick = {
                val members = chosen.toList()
                val problem = GroupRequests.membersProblem(members, account)
                if (problem != null) error = problem else onSubmit(members)
            }) { Text(tr("移出")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
private fun GroupQrCodeDialog(room: String, call: suspend (JSONObject) -> JSONObject, onDismiss: () -> Unit) {
    var code by remember { mutableStateOf<GroupQrCode?>(null) }
    var bitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(room) {
        try {
            val reply = call(GroupRequests.qrCode(room))
            val value = GroupRequests.parseQrCode(reply)
            if (value == null) {
                failure = replyProblem(reply) ?: tr("暂时无法获取群二维码")
            } else {
                code = value
                val encoded = value.imageBase64
                if (encoded.length > 8_000_000) failure = tr("二维码图片过大")
                else bitmap = withContext(Dispatchers.Default) {
                    runCatching {
                        val bytes = Base64.decode(encoded, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                }
                if (bitmap == null && failure == null) failure = tr("无法解码群二维码")
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: Exception) { failure = e.message ?: tr("暂时无法获取群二维码") }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("群二维码")) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (bitmap == null && failure == null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                bitmap?.let { Image(bitmap = it.asImageBitmap(), contentDescription = tr("群二维码"), modifier = Modifier.size(240.dp)) }
                code?.footerWording?.let { Text(it, style = PyTheme.type.footnote) }
                code?.revokeWording?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("关闭")) } },
    )
}

private fun replyProblem(reply: JSONObject): String? {
    val kind = reply.optString("kind")
    val code = reply.optString("error").takeIf { it.isNotBlank() && it != "null" }
    if (code != null) return readError(code)
    if (kind.isNotBlank()) return tr("操作未完成：{0}", kind)
    return null
}
