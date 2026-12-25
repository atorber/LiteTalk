package dev.agentwechat.litetalk.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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

/** 收到的好友申请条目（投影自 `friend_inbox` / `fmessage`）。 */
internal data class IncomingFriendItem(
    val peer: String,
    val displayName: String,
    val greeting: String,
    val serverId: String,
    val packet: String,
)

/**
 * 添加好友页：搜索微信号/手机号 (`discover_friend`) -> 查看资料 -> 设置隐私与打招呼 -> 发送好友申请 (`send_friend_request`)。
 */
@Composable
internal fun FriendDiscoveryScreen(
    ownAccount: String,
    callFeature: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    var discoveredPeer by remember { mutableStateOf<String?>(null) }
    var discoveredName by remember { mutableStateOf("") }
    var discoveredReference by remember { mutableStateOf("") }
    var discoveredSignature by remember { mutableStateOf("") }

    var greeting by remember { mutableStateOf("你好，我是…") }
    var chatsOnly by remember { mutableStateOf(false) }
    var hideMyPosts by remember { mutableStateOf(false) }
    var hideTheirPosts by remember { mutableStateOf(false) }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "添加朋友", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { msg ->
                item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) }
            }
            item {
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it.take(64) },
                            label = { Text("微信号 / 手机号 / QQ 号") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        PyPrimaryButton(
                            text = if (searching) "正在查找…" else "查找用户",
                            enabled = !searching && query.trim().isNotEmpty(),
                            onClick = {
                                scope.launch {
                                    searching = true
                                    notice = null
                                    discoveredPeer = null
                                    runCatching {
                                        callFeature(
                                            JSONObject()
                                                .put("action", "discover_friend")
                                                .put("query", query.trim()),
                                        )
                                    }.onSuccess { reply ->
                                        val candidate = reply.optJSONObject("candidate")
                                            ?: reply.optJSONObject("friend")
                                            ?: reply
                                        val peer = candidate.optString("peer").ifBlank { candidate.optString("username") }
                                        val ref = candidate.optString("reference").ifBlank { reply.optString("reference") }
                                        if (peer.isNotBlank() && ref.isNotBlank()) {
                                            discoveredPeer = peer
                                            discoveredName = candidate.optString("nickname").ifBlank { peer }
                                            discoveredReference = ref
                                            discoveredSignature = candidate.optString("signature")
                                        } else {
                                            notice = reply.optString("error").ifBlank { "未找到匹配的用户，或账号已禁止被搜索。" }
                                        }
                                    }.onFailure {
                                        notice = "查找失败，请检查网络连接。"
                                    }
                                    searching = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            val peer = discoveredPeer
            if (peer != null) {
                item {
                    PySectionHeader("查找到的用户")
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PyAvatar(id = peer, label = discoveredName, size = 48.dp)
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(discoveredName, style = type.headline, color = colors.primaryText)
                                    Text(peer, style = type.footnote, color = colors.secondaryText)
                                    if (discoveredSignature.isNotBlank()) {
                                        Text(discoveredSignature, style = type.caption, color = colors.tertiaryText)
                                    }
                                }
                            }
                            PyRowDivider()
                            OutlinedTextField(
                                value = greeting,
                                onValueChange = { greeting = it.take(120) },
                                label = { Text("验证申请打招呼") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            PrivacySwitchRow("仅聊天", chatsOnly) { chatsOnly = it }
                            PrivacySwitchRow("不让他(她)看我的朋友圈", hideMyPosts) { hideMyPosts = it }
                            PrivacySwitchRow("不看他(她)的朋友圈", hideTheirPosts) { hideTheirPosts = it }
                            PyPrimaryButton(
                                text = if (submitting) "正在发送申请…" else "发送好友申请",
                                enabled = !submitting,
                                onClick = {
                                    scope.launch {
                                        submitting = true
                                        notice = null
                                        val intent = JSONObject()
                                            .put("account", ownAccount)
                                            .put("peer", peer)
                                            .put("reference", discoveredReference)
                                            .put("operation", UUID.randomUUID().toString())
                                            .put("greeting", greeting.trim())
                                        if (chatsOnly || hideMyPosts || hideTheirPosts) {
                                            intent.put(
                                                "privacy",
                                                JSONObject()
                                                    .put("chats_only", chatsOnly)
                                                    .put("hide_my_posts", hideMyPosts)
                                                    .put("hide_their_posts", hideTheirPosts),
                                            )
                                        }
                                        runCatching {
                                            callFeature(
                                                JSONObject()
                                                    .put("action", "send_friend_request")
                                                    .put("intent", intent),
                                            )
                                        }.onSuccess { reply ->
                                            val outcome = reply.optString("outcome").ifBlank { reply.optString("kind") }
                                            notice = when {
                                                outcome.contains("added") -> "已直接添加为好友。"
                                                outcome.contains("accepted") -> "好友验证申请已发送。"
                                                outcome.contains("needs_review") -> "申请已提交，结果待确认，请勿重复发送。"
                                                else -> reply.optString("error").ifBlank { "好友申请未能通过（$outcome）。" }
                                            }
                                        }.onFailure {
                                            notice = "好友申请发送失败。"
                                        }
                                        submitting = false
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 新的朋友（入站好友申请处理）：支持通过、拒绝、以及带文本回复验证消息。
 */
@Composable
internal fun IncomingFriendsScreen(
    ownAccount: String,
    items: List<IncomingFriendItem>,
    callFeature: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onHandled: ((String) -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var notice by remember { mutableStateOf<String?>(null) }
    var busyPeer by remember { mutableStateOf<String?>(null) }
    var replyingTarget by remember { mutableStateOf<IncomingFriendItem?>(null) }
    var replyText by remember { mutableStateOf("") }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "新的朋友", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { msg ->
                item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) }
            }
            if (items.isEmpty()) {
                item {
                    PyEmptyState(
                        icon = PyIcons.personAdd,
                        title = "暂无待处理的好友申请",
                        description = "收到新的好友验证消息时会在此显示，支持通过、回复或忽略。",
                    )
                }
            } else {
                items(items, key = { "${it.peer}:${it.serverId}" }) { item ->
                    PyGroupedCard {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PyAvatar(id = item.peer, label = item.displayName, size = 44.dp)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(item.displayName, style = type.headline, color = colors.primaryText)
                                    Text(item.greeting.ifBlank { "请求添加你为好友" }, style = type.subheadline, color = colors.secondaryText)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                PyPrimaryButton(
                                    text = "通过",
                                    enabled = busyPeer == null,
                                    onClick = {
                                        scope.launch {
                                            busyPeer = item.peer
                                            val intent = JSONObject()
                                                .put("account", ownAccount)
                                                .put("peer", item.peer)
                                                .put("server_id", item.serverId)
                                                .put("operation", UUID.randomUUID().toString())
                                                .put("packet", item.packet)
                                            runCatching {
                                                callFeature(
                                                    JSONObject()
                                                        .put("action", "accept_incoming_friend")
                                                        .put("intent", intent),
                                                )
                                            }.onSuccess { reply ->
                                                val err = reply.optString("error")
                                                if (err.isBlank()) {
                                                    notice = "已通过「${item.displayName}」的好友申请。"
                                                    onHandled?.invoke(item.serverId)
                                                } else {
                                                    notice = err
                                                }
                                            }.onFailure {
                                                notice = "操作失败，请检查网络。"
                                            }
                                            busyPeer = null
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "回复",
                                    enabled = busyPeer == null,
                                    onClick = {
                                        replyingTarget = item
                                        replyText = ""
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = "拒绝",
                                    enabled = busyPeer == null,
                                    onClick = {
                                        scope.launch {
                                            busyPeer = item.peer
                                            val intent = JSONObject()
                                                .put("account", ownAccount)
                                                .put("peer", item.peer)
                                                .put("server_id", item.serverId)
                                                .put("operation", UUID.randomUUID().toString())
                                                .put("packet", item.packet)
                                            runCatching {
                                                callFeature(
                                                    JSONObject()
                                                        .put("action", "reject_incoming_friend")
                                                        .put("intent", intent),
                                                )
                                            }.onSuccess { reply ->
                                                val err = reply.optString("error")
                                                if (err.isBlank()) {
                                                    notice = "已拒绝该好友申请。"
                                                    onHandled?.invoke(item.serverId)
                                                } else {
                                                    notice = err
                                                }
                                            }.onFailure {
                                                notice = "操作失败。"
                                            }
                                            busyPeer = null
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val target = replyingTarget
    if (target != null) {
        PyDialog(
            onDismiss = { replyingTarget = null },
            title = "回复 ${target.displayName}",
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { replyingTarget = null }) { Text("取消") }
                TextButton(
                    enabled = replyText.trim().isNotEmpty(),
                    onClick = {
                        val msg = replyText.trim()
                        replyingTarget = null
                        scope.launch {
                            busyPeer = target.peer
                            val intent = JSONObject()
                                .put("account", ownAccount)
                                .put("peer", target.peer)
                                .put("server_id", target.serverId)
                                .put("operation", UUID.randomUUID().toString())
                                .put("packet", target.packet)
                                .put("reply_text", msg)
                            runCatching {
                                callFeature(
                                    JSONObject()
                                        .put("action", "reply_incoming_friend")
                                        .put("intent", intent),
                                )
                            }.onSuccess { reply ->
                                notice = reply.optString("error").ifBlank { "已向对方发送回复消息。" }
                            }.onFailure {
                                notice = "回复发送失败。"
                            }
                            busyPeer = null
                        }
                    },
                ) { Text("发送") }
            },
        ) {
            OutlinedTextField(
                value = replyText,
                onValueChange = { replyText = it.take(120) },
                label = { Text("回复内容") },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * 联系人管理弹窗：集中提供备注名编辑、朋友圈权限、星标/黑名单/标签（Directory Tools）、以及删除好友（需二次确认）。
 */
@Composable
internal fun ContactManageDialog(
    ownAccount: String,
    peer: String,
    displayName: String,
    callFeature: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    onOpenChat: (() -> Unit)? = null,
    onContactRemoved: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    var remarkVersion by remember { mutableStateOf<String?>(null) }
    var remarkText by remember { mutableStateOf("") }

    var privacyVersion by remember { mutableStateOf<String?>(null) }
    var chatsOnly by remember { mutableStateOf(false) }
    var hideMyPosts by remember { mutableStateOf(false) }
    var hideTheirPosts by remember { mutableStateOf(false) }

    var directoryVersion by remember { mutableStateOf<String?>(null) }
    var isStarred by remember { mutableStateOf(false) }
    var isBlocked by remember { mutableStateOf(false) }

    var confirmingDelete by remember { mutableStateOf(false) }
    var removalVersion by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(peer) {
        loading = true
        runCatching {
            val r = callFeature(JSONObject().put("action", "open_remark").put("peer", peer))
            val obs = r.optJSONObject("remark") ?: r
            remarkVersion = obs.optString("version").takeIf { it.isNotBlank() }
            remarkText = obs.optString("remark").ifBlank { obs.optString("desired") }
        }
        runCatching {
            val p = callFeature(JSONObject().put("action", "open_contact_privacy").put("peer", peer))
            val obs = p.optJSONObject("privacy") ?: p
            privacyVersion = obs.optString("version").takeIf { it.isNotBlank() }
            val s = obs.optJSONObject("settings")
            if (s != null) {
                chatsOnly = s.optBoolean("chatsOnly", s.optBoolean("chats_only", false))
                hideMyPosts = s.optBoolean("hideMyPosts", s.optBoolean("hide_my_posts", false))
                hideTheirPosts = s.optBoolean("hideTheirPosts", s.optBoolean("hide_their_posts", false))
            }
        }
        runCatching {
            val d = callFeature(JSONObject().put("action", "directory_tools").put("peer", peer))
            val obs = d.optJSONObject("directoryTools") ?: d
            directoryVersion = obs.optString("version").takeIf { it.isNotBlank() }
            isStarred = obs.optBoolean("starred", false)
            isBlocked = obs.optBoolean("blocked", false)
        }
        loading = false
    }

    PyDialog(
        onDismiss = onDismiss,
        title = displayName,
        subtitle = peer,
        size = PyDialogSize.Lg,
        actions = {
            if (onOpenChat != null) {
                TextButton(onClick = { onDismiss(); onOpenChat() }) { Text("发消息") }
            }
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    ) {
        if (notice != null) {
            PyNotice(content = notice!!, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
        }
        if (loading) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在读取联系人资料…", style = type.footnote, color = colors.secondaryText)
            }
        } else {
            // 1. 备注名
            Text("备注名", style = type.caption, color = colors.secondaryText)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = remarkText,
                    onValueChange = { remarkText = it.take(64) },
                    singleLine = true,
                    placeholder = { Text("输入备注名") },
                    modifier = Modifier.weight(1f),
                )
                PySecondaryButton(
                    text = "保存",
                    enabled = !busy && remarkVersion != null,
                    onClick = {
                        val ver = remarkVersion ?: return@PySecondaryButton
                        scope.launch {
                            busy = true
                            val isWecom = peer.endsWith("@openim")
                            val req = if (isWecom && directoryVersion != null) {
                                JSONObject().put("action", "edit_directory").put(
                                    "intent",
                                    JSONObject()
                                        .put("account", ownAccount)
                                        .put("peer", peer)
                                        .put("operation", UUID.randomUUID().toString())
                                        .put("expected_version", directoryVersion)
                                        .put("change", JSONObject().put("kind", "wecom_remark").put("name", remarkText.trim())),
                                )
                            } else {
                                JSONObject().put("action", "submit_remark").put(
                                    "intent",
                                    JSONObject()
                                        .put("account", ownAccount)
                                        .put("peer", peer)
                                        .put("operation", UUID.randomUUID().toString())
                                        .put("expected_version", ver)
                                        .put("desired", remarkText.trim()),
                                )
                            }
                            runCatching { callFeature(req) }
                                .onSuccess { r -> notice = r.optString("error").ifBlank { "备注已更新。" } }
                                .onFailure { notice = "备注修改失败。" }
                            busy = false
                        }
                    },
                )
            }

            Spacer(Modifier.height(12.dp))
            PyRowDivider()
            Spacer(Modifier.height(10.dp))

            // 2. 朋友权限
            Text("朋友权限", style = type.caption, color = colors.secondaryText)
            PrivacySwitchRow("仅聊天", chatsOnly) { chatsOnly = it }
            PrivacySwitchRow("不让他(她)看我的朋友圈", hideMyPosts) { hideMyPosts = it }
            PrivacySwitchRow("不看他(她)的朋友圈", hideTheirPosts) { hideTheirPosts = it }
            PySecondaryButton(
                text = "保存朋友权限",
                enabled = !busy && privacyVersion != null,
                onClick = {
                    val ver = privacyVersion ?: return@PySecondaryButton
                    scope.launch {
                        busy = true
                        val req = JSONObject().put("action", "submit_contact_privacy").put(
                            "intent",
                            JSONObject()
                                .put("account", ownAccount)
                                .put("peer", peer)
                                .put("operation", UUID.randomUUID().toString())
                                .put("expected_version", ver)
                                .put(
                                    "desired",
                                    JSONObject()
                                        .put("chatsOnly", chatsOnly)
                                        .put("hideMyPosts", hideMyPosts)
                                        .put("hideTheirPosts", hideTheirPosts),
                                ),
                        )
                        runCatching { callFeature(req) }
                            .onSuccess { r -> notice = r.optString("error").ifBlank { "朋友权限已更新。" } }
                            .onFailure { notice = "权限修改失败。" }
                        busy = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(12.dp))
            PyRowDivider()
            Spacer(Modifier.height(10.dp))

            // 3. 星标与黑名单（Directory Tools）
            if (directoryVersion != null) {
                PrivacySwitchRow("设为星标朋友", isStarred) { enabled ->
                    val ver = directoryVersion ?: return@PrivacySwitchRow
                    scope.launch {
                        busy = true
                        runCatching {
                            callFeature(
                                JSONObject().put("action", "edit_directory").put(
                                    "intent",
                                    JSONObject()
                                        .put("account", ownAccount)
                                        .put("peer", peer)
                                        .put("operation", UUID.randomUUID().toString())
                                        .put("expected_version", ver)
                                        .put("change", JSONObject().put("kind", "star").put("enabled", enabled)),
                                ),
                            )
                        }.onSuccess { r ->
                            isStarred = enabled
                            notice = r.optString("error").ifBlank { if (enabled) "已设为星标。" else "已取消星标。" }
                        }.onFailure { notice = "星标设置失败。" }
                        busy = false
                    }
                }
                PrivacySwitchRow("加入黑名单", isBlocked) { enabled ->
                    val ver = directoryVersion ?: return@PrivacySwitchRow
                    scope.launch {
                        busy = true
                        runCatching {
                            callFeature(
                                JSONObject().put("action", "edit_directory").put(
                                    "intent",
                                    JSONObject()
                                        .put("account", ownAccount)
                                        .put("peer", peer)
                                        .put("operation", UUID.randomUUID().toString())
                                        .put("expected_version", ver)
                                        .put("change", JSONObject().put("kind", "block").put("enabled", enabled)),
                                ),
                            )
                        }.onSuccess { r ->
                            isBlocked = enabled
                            notice = r.optString("error").ifBlank { if (enabled) "已加入黑名单。" else "已移出黑名单。" }
                        }.onFailure { notice = "黑名单设置失败。" }
                        busy = false
                    }
                }
                Spacer(Modifier.height(8.dp))
            }

            // 4. 删除联系人（显式二次确认）
            if (!confirmingDelete) {
                TextButton(
                    onClick = {
                        scope.launch {
                            busy = true
                            runCatching {
                                val r = callFeature(JSONObject().put("action", "open_contact_removal").put("peer", peer))
                                removalVersion = (r.optJSONObject("removal") ?: r).optString("version").takeIf { it.isNotBlank() }
                            }
                            busy = false
                            confirmingDelete = true
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("删除联系人", color = colors.destructive)
                }
            } else {
                Text(
                    "确认删除「$displayName」？删除后将解除好友关系且无法撤销。",
                    style = type.footnote,
                    color = colors.destructive,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PySecondaryButton(
                        text = "取消",
                        onClick = { confirmingDelete = false },
                        modifier = Modifier.weight(1f),
                    )
                    PyPrimaryButton(
                        text = "确认删除",
                        enabled = !busy && (removalVersion != null || (peer.endsWith("@openim") && directoryVersion != null)),
                        onClick = {
                            scope.launch {
                                busy = true
                                val req = if (peer.endsWith("@openim") && directoryVersion != null) {
                                    JSONObject().put("action", "edit_directory").put(
                                        "intent",
                                        JSONObject()
                                            .put("account", ownAccount)
                                            .put("peer", peer)
                                            .put("operation", UUID.randomUUID().toString())
                                            .put("expected_version", directoryVersion)
                                            .put("change", JSONObject().put("kind", "wecom_remove")),
                                    )
                                } else {
                                    JSONObject().put("action", "submit_contact_removal").put(
                                        "intent",
                                        JSONObject()
                                            .put("account", ownAccount)
                                            .put("peer", peer)
                                            .put("operation", UUID.randomUUID().toString())
                                            .put("expected_version", removalVersion ?: ""),
                                    )
                                }
                                runCatching { callFeature(req) }
                                    .onSuccess { r ->
                                        val err = r.optString("error")
                                        if (err.isBlank()) {
                                            onContactRemoved?.invoke()
                                            onDismiss()
                                        } else {
                                            notice = "删除未能完成（$err）。"
                                            confirmingDelete = false
                                        }
                                    }
                                    .onFailure {
                                        notice = "删除请求失败。"
                                        confirmingDelete = false
                                    }
                                busy = false
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun PrivacySwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        PySwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
