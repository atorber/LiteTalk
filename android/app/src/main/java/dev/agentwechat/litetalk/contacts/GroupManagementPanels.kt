package dev.agentwechat.litetalk.contacts

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 发起群聊页 (`create_chatroom`)：选择 2 位及以上联系人并可选填写群名。
 */
@Composable
internal fun CreateGroupScreen(
    ownAccount: String,
    candidates: List<Pair<String, String>>,
    callFeature: suspend (JSONObject) -> JSONObject,
    onGroupCreated: (roomID: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var groupName by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }
    var submitting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val filtered = remember(candidates, filter) {
        val q = filter.trim().lowercase()
        candidates.filter { (id, name) ->
            !id.contains("@") && id != ownAccount &&
                (q.isEmpty() || id.lowercase().contains(q) || name.lowercase().contains(q))
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "发起群聊", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }
            item {
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = groupName,
                            onValueChange = { groupName = it.take(64) },
                            label = { Text("群聊名称（可选）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = filter,
                            onValueChange = { filter = it.take(64) },
                            label = { Text("搜索联系人（已选 ${selected.size} 人，至少选 2 人）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PyPrimaryButton(
                            text = if (submitting) "正在创建群聊…" else "创建群聊（${selected.size}）",
                            enabled = !submitting && selected.size >= 2,
                            onClick = {
                                scope.launch {
                                    submitting = true
                                    notice = null
                                    val intent = JSONObject()
                                        .put("account", ownAccount)
                                        .put("operation", UUID.randomUUID().toString())
                                        .put("members", JSONArray(selected.sorted()))
                                    groupName.trim().takeIf { it.isNotEmpty() }?.let { intent.put("name", it) }
                                    runCatching {
                                        callFeature(
                                            JSONObject()
                                                .put("action", "create_chatroom")
                                                .put("intent", intent),
                                        )
                                    }.onSuccess { reply ->
                                        val room = reply.optString("room")
                                            .ifBlank { reply.optJSONObject("groupCreation")?.optString("room").orEmpty() }
                                        if (room.endsWith("@chatroom")) {
                                            onGroupCreated(room)
                                        } else {
                                            notice = reply.optString("error").ifBlank { "群聊创建未确认，请在通讯录查看。" }
                                        }
                                    }.onFailure {
                                        notice = "创建群聊失败，请检查网络连接。"
                                    }
                                    submitting = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            item { PySectionHeader("选择好友") }
            items(filtered, key = { it.first }) { (id, name) ->
                val checked = selected.contains(id)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (checked) selected.remove(id) else if (selected.size < 40) selected.add(id)
                        }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { c ->
                            if (c) {
                                if (!selected.contains(id) && selected.size < 40) selected.add(id)
                            } else {
                                selected.remove(id)
                            }
                        },
                    )
                    PyAvatar(id = id, label = name, size = 36.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (name != id) Text(id, style = type.caption, color = colors.secondaryText, maxLines = 1)
                    }
                }
                PyRowDivider()
            }
        }
    }
}

/**
 * 群聊管理与会话设置页：
 * - `open_group_management` + `edit_group`（改群名、我在本群昵称、发/清群公告、邀请/移出成员、退出群聊）
 * - `group_qrcode`（展示群二维码）、`set_group_remark`（群备注）、`set_group_saved_to_contacts`（保存到通讯录）
 * - `open_thread_preferences` + `edit_thread_preference`（免打扰 / 置顶 / 折叠）
 */
@Composable
internal fun GroupManagementScreen(
    ownAccount: String,
    roomID: String,
    roomTitle: String,
    allContacts: List<Pair<String, String>>,
    callFeature: suspend (JSONObject) -> JSONObject,
    onLeftGroup: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    var version by remember { mutableStateOf<String?>(null) }
    var groupName by remember { mutableStateOf(roomTitle) }
    var myDisplayName by remember { mutableStateOf("") }
    var groupRemark by remember { mutableStateOf("") }
    var announcementText by remember { mutableStateOf("") }
    var savedToContacts by remember { mutableStateOf(false) }
    var members by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    var prefVersion by remember { mutableStateOf<String?>(null) }
    var muted by remember { mutableStateOf(false) }
    var pinned by remember { mutableStateOf(false) }

    var qrBytes by remember { mutableStateOf<ByteArray?>(null) }
    var showAddMemberDialog by remember { mutableStateOf(false) }
    var showRemoveMemberDialog by remember { mutableStateOf(false) }
    var confirmingLeave by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        runCatching {
            val r = callFeature(
                JSONObject()
                    .put("action", "open_group_management")
                    .put("room", roomID)
                    .put("check_departure", false),
            )
            val snap = r.optJSONObject("groupManagement") ?: r
            version = snap.optString("version").takeIf { it.isNotBlank() }
            snap.optString("name").takeIf { it.isNotBlank() }?.let { groupName = it }
            snap.optString("myDisplayName").let { if (it.isNotBlank()) myDisplayName = it }
            savedToContacts = snap.optBoolean("savedToContacts", savedToContacts)
            val arr = snap.optJSONArray("members") ?: JSONArray()
            members = buildList {
                for (i in 0 until arr.length()) {
                    val m = arr.optJSONObject(i) ?: continue
                    val id = m.optString("username").ifBlank { m.optString("id") }
                    val name = m.optString("displayName").ifBlank { m.optString("nickname").ifBlank { id } }
                    if (id.isNotBlank()) add(id to name)
                }
            }
        }
        runCatching {
            val ann = callFeature(JSONObject().put("action", "group_announcement").put("room", roomID))
            val obj = ann.optJSONObject("announcement") ?: ann
            announcementText = obj.optString("text").ifBlank { announcementText }
        }
        runCatching {
            val pref = callFeature(JSONObject().put("action", "open_thread_preferences").put("thread", roomID))
            val obj = pref.optJSONObject("threadPreferences") ?: pref
            prefVersion = obj.optString("version").takeIf { it.isNotBlank() }
            muted = obj.optBoolean("muted", muted)
            pinned = obj.optBoolean("pinned", pinned)
        }
        loading = false
    }

    LaunchedEffect(roomID) { reload() }

    suspend fun submitEdit(action: String, fill: JSONObject.() -> Unit = {}): Boolean {
        val ver = version
        if (ver.isNullOrBlank()) {
            notice = "群管理版本尚未就绪，请先刷新。"
            return false
        }
        busy = true
        return try {
            val change = JSONObject().put("action", action).put("groupId", roomID).apply { fill() }
            val reply = callFeature(
                JSONObject().put("action", "edit_group").put(
                    "intent",
                    JSONObject()
                        .put("account", ownAccount)
                        .put("operation", UUID.randomUUID().toString())
                        .put("expected_version", ver)
                        .put("change", change),
                ),
            )
            val err = reply.optString("error")
            if (err.isBlank()) {
                notice = "群设置已提交更新。"
                reload()
                true
            } else {
                notice = "操作未通过（$err）。"
                false
            }
        } catch (_: Throwable) {
            notice = "群管理请求失败。"
            false
        } finally {
            busy = false
        }
    }

    suspend fun togglePref(kind: String, value: Boolean) {
        val ver = prefVersion ?: return
        busy = true
        try {
            val reply = callFeature(
                JSONObject().put("action", "edit_thread_preference").put(
                    "intent",
                    JSONObject()
                        .put("account", ownAccount)
                        .put("thread", roomID)
                        .put("operation", UUID.randomUUID().toString())
                        .put("expected_version", ver)
                        .put("kind", kind)
                        .put("value", value)
                        .put("require_unfold", false),
                ),
            )
            if (reply.optString("error").isBlank()) {
                if (kind == "mute") muted = value else if (kind == "pin") pinned = value
                notice = "会话偏好已同步到微信。"
                reload()
            } else {
                notice = reply.optString("error")
            }
        } catch (_: Throwable) {
            notice = "会话偏好更新失败。"
        } finally {
            busy = false
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "群聊管理", onBack = onBack)
        if (loading) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在读取群聊信息…", style = type.footnote, color = colors.secondaryText)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }

                item {
                    PySectionHeader("群成员（${members.size}）")
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PyPrimaryButton(
                                    text = "邀请成员",
                                    enabled = !busy,
                                    onClick = { showAddMemberDialog = true },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "移出成员",
                                    enabled = !busy && members.isNotEmpty(),
                                    onClick = { showRemoveMemberDialog = true },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            members.take(8).forEach { (id, name) ->
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    PyAvatar(id = id, label = name, size = 30.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text(name, style = type.subheadline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (members.size > 8) {
                                Text("等共 ${members.size} 位群成员", style = type.caption, color = colors.secondaryText)
                            }
                        }
                    }
                }

                item {
                    PySectionHeader("群名称、昵称与公告")
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = groupName,
                                    onValueChange = { groupName = it.take(64) },
                                    label = { Text("群聊名称") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "修改",
                                    enabled = !busy && groupName.trim().isNotEmpty(),
                                    onClick = { scope.launch { submitEdit("rename") { put("name", groupName.trim()) } } },
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = myDisplayName,
                                    onValueChange = { myDisplayName = it.take(64) },
                                    label = { Text("我在本群的昵称") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "保存",
                                    enabled = !busy,
                                    onClick = { scope.launch { submitEdit("my_name") { put("displayName", myDisplayName.trim()) } } },
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = groupRemark,
                                    onValueChange = { groupRemark = it.take(64) },
                                    label = { Text("群备注（仅自己可见）") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "保存",
                                    enabled = !busy,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            runCatching {
                                                callFeature(
                                                    JSONObject()
                                                        .put("action", "set_group_remark")
                                                        .put("room", roomID)
                                                        .put("remark", groupRemark.trim()),
                                                )
                                            }.onSuccess { r -> notice = r.optString("error").ifBlank { "群备注已保存。" } }
                                                .onFailure { notice = "群备注保存失败。" }
                                            busy = false
                                        }
                                    },
                                )
                            }
                            OutlinedTextField(
                                value = announcementText,
                                onValueChange = { announcementText = it.take(2000) },
                                label = { Text("群公告") },
                                minLines = 2,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PyPrimaryButton(
                                    text = "发布群公告",
                                    enabled = !busy && announcementText.trim().isNotEmpty(),
                                    onClick = {
                                        scope.launch { submitEdit("set_announcement") { put("text", announcementText.trim()) } }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "清空公告",
                                    enabled = !busy,
                                    onClick = { scope.launch { submitEdit("clear_announcement") } },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }

                item {
                    PySectionHeader("群二维码与偏好")
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                    scope.launch {
                                        busy = true
                                        runCatching {
                                            callFeature(JSONObject().put("action", "group_qrcode").put("room", roomID))
                                        }.onSuccess { r ->
                                            val b64 = r.optString("qrPngBase64")
                                                .ifBlank { r.optString("pngBase64") }
                                                .ifBlank { r.optString("imageBase64") }
                                            if (b64.isNotBlank()) {
                                                qrBytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                            } else {
                                                notice = r.optString("error").ifBlank { "未能获取群二维码图片。" }
                                            }
                                        }.onFailure { notice = "获取群二维码失败。" }
                                        busy = false
                                    }
                                }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(PyIcons.qrCode, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Text("查看群二维码", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                                Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                            }
                            PyRowDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("保存到通讯录", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                                PySwitch(
                                    checked = savedToContacts,
                                    onCheckedChange = { checked ->
                                        scope.launch {
                                            busy = true
                                            runCatching {
                                                callFeature(
                                                    JSONObject()
                                                        .put("action", "set_group_saved_to_contacts")
                                                        .put("room", roomID)
                                                        .put("saved", checked),
                                                )
                                            }.onSuccess { r ->
                                                if (r.optString("error").isBlank()) {
                                                    savedToContacts = checked
                                                    notice = if (checked) "已保存到通讯录。" else "已取消保存到通讯录。"
                                                } else {
                                                    notice = r.optString("error")
                                                }
                                            }
                                            busy = false
                                        }
                                    },
                                )
                            }
                            if (prefVersion != null) {
                                PyRowDivider()
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("消息免打扰（云端同步）", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                                    PySwitch(checked = muted, onCheckedChange = { scope.launch { togglePref("mute", it) } })
                                }
                                PyRowDivider()
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("置顶聊天（云端同步）", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                                    PySwitch(checked = pinned, onCheckedChange = { scope.launch { togglePref("pin", it) } })
                                }
                            }
                        }
                    }
                }

                item {
                    PyGroupedCard {
                        TextButton(
                            onClick = { confirmingLeave = true },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        ) {
                            Text("退出该群聊", color = colors.destructive)
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    if (qrBytes != null) {
        val bmp = remember(qrBytes) { BitmapFactory.decodeByteArray(qrBytes!!, 0, qrBytes!!.size)?.asImageBitmap() }
        PyDialog(
            onDismiss = { qrBytes = null },
            title = "群二维码",
            subtitle = groupName,
            size = PyDialogSize.Sm,
            actions = { TextButton(onClick = { qrBytes = null }) { Text("关闭") } },
        ) {
            if (bmp != null) {
                Image(bitmap = bmp, contentDescription = "群二维码", modifier = Modifier.size(220.dp).align(Alignment.CenterHorizontally))
            } else {
                Text("二维码图像解码失败。", style = type.body, color = colors.secondaryText)
            }
        }
    }

    if (showAddMemberDialog) {
        val existingIds = remember(members) { members.map { it.first }.toSet() }
        val pool = remember(allContacts, existingIds) {
            allContacts.filter { (id, _) -> !id.contains("@") && id != ownAccount && id !in existingIds }
        }
        MemberPickDialog(
            title = "邀请成员入群",
            confirmLabel = "邀请",
            candidates = pool,
            onDismiss = { showAddMemberDialog = false },
            onConfirm = { picked ->
                showAddMemberDialog = false
                scope.launch { submitEdit("add_members") { put("members", JSONArray(picked.sorted())) } }
            },
        )
    }

    if (showRemoveMemberDialog) {
        val removable = remember(members, ownAccount) { members.filter { it.first != ownAccount } }
        MemberPickDialog(
            title = "移出群成员",
            confirmLabel = "移出",
            candidates = removable,
            onDismiss = { showRemoveMemberDialog = false },
            onConfirm = { picked ->
                showRemoveMemberDialog = false
                scope.launch { submitEdit("remove_members") { put("members", JSONArray(picked.sorted())) } }
            },
        )
    }

    if (confirmingLeave) {
        PyDialog(
            onDismiss = { confirmingLeave = false },
            title = "确认退出群聊？",
            subtitle = groupName,
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmingLeave = false }) { Text("取消") }
                TextButton(
                    onClick = {
                        confirmingLeave = false
                        scope.launch {
                            if (submitEdit("leave")) onLeftGroup()
                        }
                    },
                ) { Text("退出群聊", color = colors.destructive) }
            },
        ) {
            Text("退出后将不再接收该群聊的新消息，此操作不可撤销。", style = type.body, color = colors.secondaryText)
        }
    }
}

@Composable
private fun MemberPickDialog(
    title: String,
    confirmLabel: String,
    candidates: List<Pair<String, String>>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val selected = remember { mutableStateListOf<String>() }

    PyDialog(
        onDismiss = onDismiss,
        title = title,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(
                enabled = selected.isNotEmpty(),
                onClick = { onConfirm(selected.toList()) },
            ) { Text("$confirmLabel（${selected.size}）") }
        },
    ) {
        if (candidates.isEmpty()) {
            Text("暂无可选成员。", style = type.body, color = colors.secondaryText)
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                items(candidates.take(100), key = { it.first }) { (id, name) ->
                    val checked = selected.contains(id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { if (checked) selected.remove(id) else selected.add(id) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { c ->
                            if (c) {
                                if (!selected.contains(id)) selected.add(id)
                            } else {
                                selected.remove(id)
                            }
                        })
                        PyAvatar(id = id, label = name, size = 32.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(name, style = type.body, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    PyRowDivider()
                }
            }
        }
    }
}
