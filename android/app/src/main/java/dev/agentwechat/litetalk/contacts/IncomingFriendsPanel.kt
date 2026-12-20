package dev.agentwechat.litetalk.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 「新的朋友」面板：只读 MessageStore 里由 sync 页落的 friendRequests 投影（Rust 同时投影
 * 我方发出的申请，incoming=false、eligible=false）。支持接受（可带隐私开关）、拒绝、
 * 回复验证、删除本机历史。所有操作只发一次，不自动重试。
 */
@Composable
internal fun IncomingFriendsPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    rows: suspend () -> List<JSONObject>,
    forget: suspend (String) -> Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<IncomingFriendRequest>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<IncomingFriendRequest?>(null) }
    var working by remember { mutableStateOf(false) }
    var busyNote by remember { mutableStateOf<String?>(null) }
    val colors = PyTheme.colors
    val type = PyTheme.type

    suspend fun reload() {
        try {
            val raw = rows()
            items = raw.map { IncomingFriendRequest.parse(it) }
            error = null
        } catch (_: Exception) {
            error = tr("读取新朋友列表失败，稍后重试。")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(Unit) { reload() }

    fun accept(request: IncomingFriendRequest, privacy: FriendPrivacy?) {
        if (working) return
        val operation = FriendRequests.newOperation()
        working = true
        busyNote = null
        scope.launch {
            var outcome = FriendRequestOutcome.NEEDS_REVIEW
            try {
                val reply = call(
                    FriendRequests.acceptIncoming(
                        account = account,
                        peer = request.peer,
                        serverID = request.serverID,
                        operation = operation,
                        packet = request.protectedPacket ?: "",
                        privacy = privacy,
                    )
                )
                outcome = FriendRequests.parseOutcome(reply)?.outcome ?: FriendRequestOutcome.NEEDS_REVIEW
            } catch (_: Exception) {
                outcome = FriendRequestOutcome.NEEDS_REVIEW
            } finally {
                working = false
            }
            busyNote = outcome.title
            if (outcome == FriendRequestOutcome.ACCEPTED || outcome == FriendRequestOutcome.ADDED) {
                reload()
            }
        }
    }

    fun reject(request: IncomingFriendRequest) {
        if (working) return
        val operation = FriendRequests.newOperation()
        working = true
        busyNote = null
        scope.launch {
            var outcome = FriendRequestOutcome.NEEDS_REVIEW
            try {
                val reply = call(
                    FriendRequests.rejectIncoming(
                        account = account,
                        peer = request.peer,
                        serverID = request.serverID,
                        operation = operation,
                        packet = request.protectedPacket ?: "",
                    )
                )
                outcome = FriendRequests.parseOutcome(reply)?.outcome ?: FriendRequestOutcome.NEEDS_REVIEW
            } catch (_: Exception) {
                outcome = FriendRequestOutcome.NEEDS_REVIEW
            } finally {
                working = false
            }
            busyNote = if (outcome == FriendRequestOutcome.NOT_SUBMITTED) tr("拒绝未提交，可重试一次。") else outcome.title
        }
    }

    fun reply(request: IncomingFriendRequest, text: String) {
        if (working) return
        if (FriendRequests.replyProblem(text) != null) return
        // Rust reply_packet_target 直接拒绝企业微信与没有可操作数据包的请求。
        if (request.isWeCom || !request.actionable) {
            busyNote = tr("这条验证消息不支持回复。")
            return
        }
        val operation = FriendRequests.newOperation()
        working = true
        busyNote = null
        scope.launch {
            var outcome = FriendRequestOutcome.NEEDS_REVIEW
            try {
                val reply = call(
                    FriendRequests.replyIncoming(
                        account = account,
                        peer = request.peer,
                        serverID = request.serverID,
                        operation = operation,
                        packet = request.protectedPacket ?: "",
                        replyText = text.trim(),
                    )
                )
                outcome = FriendRequests.parseOutcome(reply)?.outcome ?: FriendRequestOutcome.NEEDS_REVIEW
            } catch (_: Exception) {
                outcome = FriendRequestOutcome.NEEDS_REVIEW
            } finally {
                working = false
            }
            busyNote = outcome.title
            if (outcome == FriendRequestOutcome.ACCEPTED) reload()
        }
    }

    fun removeLocal(request: IncomingFriendRequest) {
        scope.launch {
            try {
                forget(request.serverID)
                items = items.filter { it.serverID != request.serverID }
                if (selected?.serverID == request.serverID) selected = null
            } catch (_: Exception) {
                busyNote = tr("未能删除本机记录，请稍后重试。")
            }
        }
    }

    BackHandler(onBack = { if (selected != null) selected = null else onClose() })
    Column(modifier.fillMaxSize()) {
        if (selected == null) {
            PyInlineTopBar(title = tr("新的朋友"), onBack = onClose)
            Column(Modifier.weight(1f)) {
                busyNote?.let { Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
                error?.let { Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(PyDim.pagePadding)) {
                        Text(tr("正在读取验证消息…"), style = type.footnote, color = colors.secondaryText)
                    }
                }
                if (!loading && items.isEmpty() && error == null) {
                    PyEmptyState(
                        icon = PyIcons.contacts,
                        title = tr("暂无新的朋友"),
                        description = tr("来自通讯录同步的验证消息会出现在这里。"),
                    )
                }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
                    items(items, key = { it.serverID }) { request ->
                        IncomingFriendRow(
                            request = request,
                            onClick = { selected = request },
                            onAccept = { accept(request, null) },
                            onReject = { reject(request) },
                            working = working,
                        )
                    }
                }
            }
        } else {
            IncomingFriendDetail(
                request = selected!!,
                working = working,
                busyNote = busyNote,
                onAccept = { privacy -> accept(selected!!, privacy) },
                onReject = { reject(selected!!) },
                onReply = { reply(selected!!, it) },
                onDelete = { removeLocal(selected!!) },
                onBack = { selected = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun IncomingFriendRow(
    request: IncomingFriendRequest,
    onClick: () -> Unit,
    onAccept: () -> Unit,
    onReject: () -> Unit,
    working: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyGroupedCard(modifier = modifier.padding(horizontal = PyDim.pagePadding)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PyAvatar(id = request.peer, label = request.displayName, size = 44.dp)
            Column(Modifier.weight(1f)) {
                Text(
                    text = request.displayName,
                    style = type.body.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(tr("验证消息：") + request.greeting, style = type.caption, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    text = request.sourceDescription + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(request.timestamp * 1000)),
                    style = type.caption2,
                    color = colors.secondaryText,
                    maxLines = 1,
                )
            }
            if (request.effectiveIncoming) {
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onAccept, enabled = !working && request.actionable) { Text(tr("接受")) }
                    TextButton(onClick = onReject, enabled = !working && request.actionable) { Text(tr("拒绝")) }
                }
            } else {
                Text(tr("已处理"), style = type.caption, color = colors.secondaryText)
            }
        }
    }
}

/** 验证消息详情：接受（隐私开关）/ 拒绝 / 回复 / 删除本机记录。 */
@Composable
private fun IncomingFriendDetail(
    request: IncomingFriendRequest,
    working: Boolean,
    busyNote: String?,
    onAccept: (FriendPrivacy?) -> Unit,
    onReject: () -> Unit,
    onReply: (String) -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var replyText by remember { mutableStateOf("") }
    var chatsOnly by remember { mutableStateOf(false) }
    var hideMyPosts by remember { mutableStateOf(false) }
    var confirmAccept by remember { mutableStateOf(false) }
    var confirmReject by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("验证消息"), onBack = onBack)
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
        PyGroupedCard {
            Column(Modifier.padding(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    PyAvatar(id = request.peer, label = request.displayName, size = 60.dp)
                    Column {
                        Text(request.displayName, style = type.headline, color = colors.primaryText)
                        Text(tr("账号：") + request.peer, style = type.footnote, color = colors.secondaryText)
                        if (request.isWeCom) Text(tr("企业微信账号"), style = type.caption2, color = colors.accent)
                    }
                }
                Spacer(Modifier.padding(top = 8.dp))
                Text(tr("来源：") + request.sourceDescription, style = type.footnote, color = colors.secondaryText)
                Text(tr("时间：") + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(request.timestamp * 1000)), style = type.footnote, color = colors.secondaryText)
                Text(tr("验证消息：") + request.greeting, style = type.body, color = colors.primaryText)
                request.suspiciousWarning?.let { Text(tr("提醒：") + it, style = type.footnote, color = colors.destructive) }
            }
        }
        busyNote?.let { Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(vertical = 4.dp)) }
        if (request.effectiveIncoming && request.actionable) {
            if (!request.isWeCom) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                    androidx.compose.material3.Checkbox(checked = chatsOnly, onCheckedChange = { chatsOnly = it })
                    Text(tr("仅聊天"), style = type.footnote, color = colors.primaryText)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                    androidx.compose.material3.Checkbox(checked = hideMyPosts, onCheckedChange = { hideMyPosts = it })
                    Text(tr("不让他看我"), style = type.footnote, color = colors.primaryText)
                }
            }
            Spacer(Modifier.padding(top = 8.dp))
            PyPrimaryButton(
                text = if (working) tr("正在提交…") else tr("通过验证"),
                onClick = { confirmAccept = true },
                enabled = !working,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.padding(top = 8.dp))
            PySecondaryButton(text = tr("拒绝"), onClick = { confirmReject = true }, enabled = !working, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.padding(top = 16.dp))
            if (!request.isWeCom) {
                OutlinedTextField(
                    value = replyText,
                    onValueChange = { replyText = it },
                    label = { Text(tr("回复验证")) },
                    minLines = 2,
                    enabled = !working,
                    isError = replyText.isNotBlank() && FriendRequests.replyProblem(replyText) != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(top = 4.dp))
                PySecondaryButton(
                    text = tr("回复"),
                    onClick = { onReply(replyText) },
                    enabled = !working && replyText.isNotBlank() && FriendRequests.replyProblem(replyText) == null,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(tr("企业微信的验证消息不支持回复。"), style = type.footnote, color = colors.secondaryText)
            }
        } else {
            Text(tr("该消息已处理或不可操作。"), style = type.footnote, color = colors.secondaryText)
        }
        Spacer(Modifier.padding(top = 16.dp))
            PyGroupedCard {
                Row(Modifier.fillMaxWidth().clickable(onClick = onDelete).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("删除本机记录"), style = type.body, color = colors.destructive)
                }
            }
        }
    }
    if (confirmAccept) {
        AlertDialog(
            onDismissRequest = { confirmAccept = false },
            title = { Text(tr("通过验证并添加朋友？")) },
            text = { Text(tr("提交后不能撤回；结果以微信为准。")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmAccept = false
                    onAccept(FriendPrivacy(chatsOnly = chatsOnly, hideMyPosts = hideMyPosts))
                }) { Text(tr("通过")) }
            },
            dismissButton = { TextButton(onClick = { confirmAccept = false }) { Text(tr("取消")) } },
        )
    }
    if (confirmReject) {
        AlertDialog(
            onDismissRequest = { confirmReject = false },
            title = { Text(tr("拒绝这条验证消息？")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReject = false
                    onReject()
                }) { Text(tr("拒绝")) }
            },
            dismissButton = { TextButton(onClick = { confirmReject = false }) { Text(tr("取消")) } },
        )
    }
}
