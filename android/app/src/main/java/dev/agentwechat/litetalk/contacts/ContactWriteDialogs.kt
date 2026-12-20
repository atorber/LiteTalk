package dev.agentwechat.litetalk.contacts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

internal enum class ContactWriteDialogKind { REMARK, PRIVACY, REMOVAL }

/**
 * 联系人写入对话框。每次都先 open_* 取当前 version，写入使用新的 operation；
 * 只有 Rust 回读结果是 confirmed 时才报告完成。needs_review/awaiting_readback 会
 * 锁住当前对话框，提示关闭后重新读取，绝不自动重发提交。
 */
@Composable
internal fun ContactRemarkDialog(
    account: String,
    peer: String,
    displayName: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var loading by remember(account, peer) { mutableStateOf(true) }
    var busy by remember(account, peer) { mutableStateOf(false) }
    var failure by remember(account, peer) { mutableStateOf<String?>(null) }
    var notice by remember(account, peer) { mutableStateOf<String?>(null) }
    var blocked by remember(account, peer) { mutableStateOf(false) }
    var baseline by remember(account, peer) { mutableStateOf<ContactRemarkObservation?>(null) }
    var draft by remember(account, peer) { mutableStateOf("") }

    suspend fun load(resetDraft: Boolean) {
        loading = true
        failure = null
        try {
            val reply = call(ContactWrites.openRemark(peer))
            val value = ContactWrites.remarkObservation(reply)
            if (value == null) {
                failure = contactWriteFailure(reply) ?: tr("无法读取备注")
            } else {
                baseline = value
                blocked = false
                if (resetDraft) draft = value.remark
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: tr("无法读取备注")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(account, peer) { load(true) }

    fun submit() {
        val current = baseline ?: return
        if (busy || loading || blocked) return
        val problem = ContactWrites.remarkProblem(draft)
        if (problem != null) { failure = problem; return }
        if (draft == current.remark) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                val reply = call(
                    ContactWrites.submitRemark(account, peer, ContactWrites.newOperation(), current.version, draft),
                )
                val outcome = ContactWrites.remarkOutcome(reply)
                if (outcome == null) {
                    failure = contactWriteFailure(reply) ?: tr("服务端返回了无法识别的备注结果")
                    blocked = true
                    return@launch
                }
                val observed = outcome.observed?.let(ContactWrites::remarkObservationOf)
                if (observed != null) baseline = observed
                when {
                    outcome.approvalRequired -> {
                        blocked = true
                        notice = tr("需要重新验证身份；请重新连接后再试")
                    }
                    outcome.status == "needs_review" || outcome.status == "awaiting_readback" -> {
                        blocked = true
                        notice = ContactWrites.statusLabel(outcome.status) + tr("；请关闭对话框后重新打开核对")
                    }
                    outcome.confirmed -> {
                        if (observed == null) {
                            blocked = true
                            notice = tr("备注已确认，但未带回最新状态；请关闭后重新打开核对")
                        } else {
                            draft = observed.remark
                            notice = tr("备注已确认")
                            onSaved()
                        }
                    }
                    outcome.status in setOf("stale", "rejected", "not_submitted") -> {
                        notice = ContactWrites.statusLabel(outcome.status)
                        if (observed == null) load(resetDraft = false)
                    }
                    else -> {
                        blocked = true
                        notice = tr("无法确定备注是否已生效；请关闭对话框后重新打开核对")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: tr("备注提交失败")
                blocked = true
            } finally {
                busy = false
            }
        }
    }

    val current = baseline
    val problem = ContactWrites.remarkProblem(draft)
    val editing = !loading && !busy && !blocked
    val canSave = editing && current != null && draft != current.remark && problem == null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("设置备注")) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(tr("联系人：{0}", displayName), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                if (loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(tr("正在读取当前备注…"), style = PyTheme.type.footnote)
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 512) draft = it },
                    enabled = editing,
                    singleLine = true,
                    label = { Text(tr("备注")) },
                    placeholder = { Text(tr("留空表示清除备注")) },
                    isError = problem != null && !loading,
                    supportingText = {
                        Text(if (problem != null && !loading) problem else tr("{0} / {1} 字节，首尾不要留空格", draft.toByteArray().size, ContactWrites.MAX_REMARK_BYTES))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                notice?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.accent) }
            }
        },
        confirmButton = { TextButton(onClick = { submit() }, enabled = canSave) { Text(tr("保存")) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("取消")) } },
    )
}

@Composable
internal fun ContactPrivacyDialog(
    account: String,
    peer: String,
    displayName: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onSaved: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var loading by remember(account, peer) { mutableStateOf(true) }
    var busy by remember(account, peer) { mutableStateOf(false) }
    var failure by remember(account, peer) { mutableStateOf<String?>(null) }
    var notice by remember(account, peer) { mutableStateOf<String?>(null) }
    var blocked by remember(account, peer) { mutableStateOf(false) }
    var baseline by remember(account, peer) { mutableStateOf<ContactPrivacyObservation?>(null) }
    var desired by remember(account, peer) { mutableStateOf(ContactPrivacySettings(chatsOnly = false, hideMyPosts = false, hideTheirPosts = false)) }

    suspend fun load(resetDraft: Boolean) {
        loading = true
        failure = null
        try {
            val reply = call(ContactWrites.openPrivacy(peer))
            val value = ContactWrites.privacyObservation(reply)
            if (value == null) {
                failure = contactWriteFailure(reply) ?: tr("无法读取朋友圈权限")
            } else {
                baseline = value
                blocked = false
                if (resetDraft) desired = value.settings
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: tr("无法读取朋友圈权限")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(account, peer) { load(true) }

    fun submit() {
        val current = baseline ?: return
        if (busy || loading || blocked || desired == current.settings) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                val reply = call(
                    ContactWrites.submitPrivacy(account, peer, ContactWrites.newOperation(), current.version, desired),
                )
                val outcome = ContactWrites.privacyOutcome(reply)
                if (outcome == null) {
                    failure = contactWriteFailure(reply) ?: tr("服务端返回了无法识别的权限结果")
                    blocked = true
                    return@launch
                }
                val observed = outcome.observed?.let(ContactWrites::privacyObservationOf)
                if (observed != null) baseline = observed
                when {
                    outcome.approvalRequired -> {
                        blocked = true
                        notice = tr("需要重新验证身份；请重新连接后再试")
                    }
                    outcome.status == "needs_review" || outcome.status == "awaiting_readback" || outcome.status == "partial_pending" -> {
                        blocked = true
                        notice = ContactWrites.statusLabel(outcome.status) + tr("；请关闭对话框后重新打开核对")
                    }
                    outcome.confirmed -> {
                        if (observed == null) {
                            blocked = true
                            notice = tr("朋友圈权限已确认，但未带回最新状态；请关闭后重新打开核对")
                        } else {
                            desired = observed.settings
                            notice = tr("朋友圈权限已确认")
                            onSaved()
                        }
                    }
                    outcome.status == "partial" -> {
                        if (observed == null) {
                            blocked = true
                            notice = tr("部分设置的结果未确认；请关闭对话框后重新打开核对")
                        } else {
                            desired = observed.settings
                            notice = tr("部分设置已生效，请核对后继续设置")
                        }
                    }
                    outcome.status == "stale" -> {
                        notice = ContactWrites.statusLabel(outcome.status)
                        if (observed != null) {
                            desired = observed.settings
                        } else {
                            blocked = true
                            notice = tr("资料已变化，但未带回最新状态；请关闭对话框后重新打开核对")
                        }
                    }
                    outcome.status in setOf("rejected", "not_submitted") -> {
                        notice = ContactWrites.statusLabel(outcome.status)
                        if (observed != null) desired = observed.settings else load(resetDraft = true)
                    }
                    else -> {
                        blocked = true
                        notice = tr("无法确定朋友圈权限是否已生效；请关闭后重新打开核对")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: tr("朋友圈权限提交失败")
                blocked = true
            } finally {
                busy = false
            }
        }
    }

    val currentSettings = baseline?.settings
    val editing = !loading && !busy && !blocked
    val canSave = editing && currentSettings != null && desired != currentSettings
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("朋友圈权限")) },
        text = {
            Column(
                Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(tr("联系人：{0}", displayName), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                if (loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(tr("正在读取当前权限…"), style = PyTheme.type.footnote)
                }
                PrivacyToggle(tr("仅聊天"), tr("不让对方查看我的朋友圈和状态"), desired.chatsOnly, editing) { desired = desired.copy(chatsOnly = it) }
                PrivacyToggle(tr("不让他看我"), tr("不让他看我的朋友圈"), desired.hideMyPosts, editing) { desired = desired.copy(hideMyPosts = it) }
                PrivacyToggle(tr("不看他"), tr("不看他（她）的朋友圈"), desired.hideTheirPosts, editing) { desired = desired.copy(hideTheirPosts = it) }
                failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                notice?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.accent) }
                Text(tr("提交后会回读服务端当前设置；只有回读一致才显示已确认。"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
            }
        },
        confirmButton = { TextButton(onClick = { submit() }, enabled = canSave) { Text(tr("保存")) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("取消")) } },
    )
}

@Composable
private fun PrivacyToggle(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onCheckedChange(!checked) }.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = if (enabled) onCheckedChange else null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(title, style = PyTheme.type.body, color = PyTheme.colors.primaryText)
            Text(description, style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
        }
    }
}

@Composable
internal fun ContactRemovalDialog(
    account: String,
    peer: String,
    displayName: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onRemoved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember(account, peer) { mutableStateOf(true) }
    var busy by remember(account, peer) { mutableStateOf(false) }
    var failure by remember(account, peer) { mutableStateOf<String?>(null) }
    var notice by remember(account, peer) { mutableStateOf<String?>(null) }
    var blocked by remember(account, peer) { mutableStateOf(false) }
    var observation by remember(account, peer) { mutableStateOf<ContactRemovalObservation?>(null) }

    suspend fun load() {
        loading = true
        failure = null
        try {
            val reply = call(ContactWrites.openRemoval(peer))
            val value = ContactWrites.removalObservation(reply)
            if (value == null) {
                failure = contactWriteFailure(reply) ?: tr("无法读取联系人关系")
            } else {
                observation = value
                blocked = false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failure = error.message ?: tr("无法读取联系人关系")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(account, peer) { load() }

    fun submit() {
        val current = observation ?: return
        if (busy || loading || blocked || !current.member) return
        busy = true
        notice = null
        failure = null
        scope.launch {
            try {
                val reply = call(
                    ContactWrites.submitRemoval(account, peer, ContactWrites.newOperation(), current.version),
                )
                val outcome = ContactWrites.removalOutcome(reply)
                if (outcome == null) {
                    failure = contactWriteFailure(reply) ?: tr("服务端返回了无法识别的删除结果")
                    blocked = true
                    return@launch
                }
                val observed = outcome.observed?.let(ContactWrites::removalObservationOf)
                if (observed != null) observation = observed
                when {
                    outcome.approvalRequired -> {
                        blocked = true
                        notice = tr("需要重新验证身份；请重新连接后再试")
                    }
                    outcome.confirmed -> {
                        if (observed == null) {
                            blocked = true
                            notice = tr("删除已确认，但未带回最新状态；请关闭后重新打开核对")
                        } else {
                            onRemoved()
                            return@launch
                        }
                    }
                    outcome.status == "needs_review" || outcome.status == "awaiting_readback" -> {
                        blocked = true
                        notice = ContactWrites.statusLabel(outcome.status) + tr("；请关闭对话框后重新打开核对")
                    }
                    outcome.status in setOf("stale", "rejected", "not_submitted") -> {
                        notice = ContactWrites.statusLabel(outcome.status)
                        if (observed == null) load()
                    }
                    else -> {
                        blocked = true
                        notice = tr("无法确定删除是否已生效；请关闭对话框后重新打开核对")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: tr("删除联系人失败")
                blocked = true
            } finally {
                busy = false
            }
        }
    }

    val current = observation
    val canSave = current?.member == true && !loading && !busy && !blocked
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(tr("删除好友")) },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(tr("正在核对好友关系…"), style = PyTheme.type.footnote)
                }
                Text(tr("确定从通讯录中删除「{0}」？", displayName), style = PyTheme.type.body)
                Text(tr("删除会提交到服务端；提交后需要回读服务端确认，结果待确认时请不要重复操作。"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                if (!loading && current != null && !current.member) {
                    Text(tr("当前不是有效好友关系，无需删除。"), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                }
                failure?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.destructive) }
                notice?.let { Text(it, style = PyTheme.type.footnote, color = PyTheme.colors.accent) }
            }
        },
        confirmButton = { TextButton(onClick = { submit() }, enabled = canSave) { Text(tr("删除")) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("取消")) } },
    )
}

/** 将 Rust reply 中的 kind/error 变为可读提示，不把 not_submitted 误报成成功。 */
private fun contactWriteFailure(reply: JSONObject): String? {
    val code = reply.optString("error").takeIf { it.isNotBlank() && it != "null" }
    if (code != null) return readError(code)
    val kind = reply.optString("kind")
    if (kind.isNotBlank()) return tr("操作未完成：{0}", kind)
    return null
}
