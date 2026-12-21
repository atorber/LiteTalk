package dev.agentwechat.litetalk.services

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.ContactCategory
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.ContactRow
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val NOTIFICATION_HOLDER_IDS: Set<String> = setOf(
    "notifymessage", "notification_messages",
    "brandsessionholder", "brandservicesessionholder",
    "service_officialaccounts", "appbrandcustomerservicemsg",
    "wa_app_kefu_message",
)

/** iOS `ServiceNotificationManageSheet`: subscribe-message reject manager with local cache. */
@Composable
internal fun SubscribeMsgPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(context, account) { ServicesLocalStore(context, account) }
    var rejected by remember(account) { mutableStateOf(store.rejectedSenders()) }
    var known by remember(account) { mutableStateOf(store.knownSenders()) }
    var searchText by remember(account) { mutableStateOf("") }
    var customUsername by remember(account) { mutableStateOf("") }
    var busyAccount by remember(account) { mutableStateOf<String?>(null) }
    var loadingStatusFor by remember(account) { mutableStateOf<String?>(null) }
    var serverStatusByAccount by remember(account) { mutableStateOf<Map<String, SubscribeMsgReply>>(emptyMap()) }
    var statusNotice by remember(account) { mutableStateOf<String?>(null) }
    var directoryRows by remember(account) { mutableStateOf<List<ContactRow>>(emptyList()) }
    var directoryLoaded by remember(account) { mutableStateOf(account.isBlank()) }

    val directoryStore = remember(context, account) {
        if (account.isBlank()) null else runCatching { ContactDirectoryStore(context, account) }.getOrNull()
    }
    DisposableEffect(directoryStore) {
        onDispose { try { directoryStore?.close() } catch (_: Exception) { } }
    }
    LaunchedEffect(account, directoryStore) {
        if (directoryStore != null) {
            directoryRows = try {
                withContext(Dispatchers.IO) { directoryStore.snapshot().rows }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            directoryRows = emptyList()
        }
        directoryLoaded = true
    }

    val directoryEntries = remember(directoryRows) { directoryRows.mapNotNull(::notificationDirectoryEntry) }
    val directoryUsernames = remember(directoryEntries) { directoryEntries.map { it.username }.toSet() }
    val candidates = remember(directoryEntries, known, rejected, searchText) {
        SubscribeMsgRules.mergeCandidates(directoryEntries, known, rejected, searchText)
    }

    val updateLocal: (String, Boolean) -> Unit = { raw, rejectNow ->
        val username = SubscribeMsgRules.normalizeUsername(raw)
        if (username.isNotEmpty()) {
            rejected = SubscribeMsgRules.markRejected(rejected, username, rejectNow)
            store.saveRejectedSenders(rejected)
        }
    }
    val rememberManualSender: (String) -> Unit = { raw ->
        val username = SubscribeMsgRules.normalizeUsername(raw)
        if (username.isNotEmpty()) {
            val updated = SubscribeMsgRules.upsertKnown(known, username, null)
            known = updated
            store.saveKnownSenders(updated)
        }
    }
    val setRejected: suspend (String, Boolean) -> ServicesResult<Unit> = { raw, rejectNow ->
        val username = SubscribeMsgRules.normalizeUsername(raw)
        if (!SubscribeMsgRules.isValidUsername(username)) {
            ServicesResult.Error(tr("无效的账号标识"))
        } else if (account.isNotBlank()) {
            when (val result = ServicesGateway.subscribeMsgSet(call, username, !rejectNow)) {
                is ServicesResult.Ok -> {
                    updateLocal(username, rejectNow)
                    ServicesResult.Ok(Unit)
                }
                is ServicesResult.Error -> result
            }
        } else {
            updateLocal(username, rejectNow)
            ServicesResult.Ok(Unit)
        }
    }
    val queryServerTemplates: suspend (String) -> Unit = { raw ->
        if (account.isNotBlank()) {
            val username = SubscribeMsgRules.normalizeUsername(raw)
            loadingStatusFor = username
            try {
                when (val result = ServicesGateway.subscribeMsgGet(call, username)) {
                    is ServicesResult.Ok -> {
                        serverStatusByAccount = serverStatusByAccount + (username to result.value)
                        if (!result.value.isOpen) updateLocal(username, true)
                    }
                    is ServicesResult.Error -> {
                        statusNotice = servicesErrorMessage(result.message)
                    }
                }
            } finally {
                loadingStatusFor = null
            }
        }
    }
    val toggleReject: suspend (ServiceSenderCandidate, Boolean) -> Unit = { candidate, toRejected ->
        busyAccount = candidate.username
        try {
            when (val result = setRejected(candidate.username, toRejected)) {
                is ServicesResult.Ok -> {
                    statusNotice = if (toRejected) {
                        tr("已拒收「{0}」的服务通知", candidate.username)
                    } else {
                        tr("已恢复接收「{0}」的服务通知", candidate.username)
                    }
                    if (account.isNotBlank()) queryServerTemplates(candidate.username)
                }
                is ServicesResult.Error -> {
                    updateLocal(candidate.username, toRejected)
                    statusNotice = if (toRejected) {
                        tr("已本地拒收，服务端同步提示：{0}", servicesErrorMessage(result.message))
                    } else {
                        tr("已本地恢复，服务端同步提示：{0}", servicesErrorMessage(result.message))
                    }
                }
            }
        } finally {
            busyAccount = null
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("服务通知拒收管理"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PySectionHeader(text = tr("添加管理账号"))
            PyGroupedCard {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ServicesTextField(
                        value = customUsername,
                        onValueChange = { customUsername = it },
                        modifier = Modifier.weight(1f),
                        placeholder = tr("输入账号 ID（如 gh_xxx 或 xxx@app）"),
                        enabled = busyAccount == null,
                    )
                    PySecondaryButton(
                        text = tr("查询/拒收"),
                        onClick = {
                            val target = SubscribeMsgRules.normalizeUsername(customUsername)
                            if (target.isNotEmpty()) {
                                customUsername = ""
                                rememberManualSender(target)
                                scope.launch {
                                    queryServerTemplates(target)
                                    when (val result = setRejected(target, true)) {
                                        is ServicesResult.Ok -> Unit
                                        is ServicesResult.Error -> statusNotice = servicesErrorMessage(result.message)
                                    }
                                }
                            }
                        },
                        enabled = customUsername.trim().isNotEmpty() && busyAccount == null && loadingStatusFor == null,
                    )
                }
            }
            ServicesHint(tr("关闭接收将调用微信订阅消息开关并记入本地拒收列表；拒收后不再提醒该账号的服务通知。"))
            statusNotice?.let { text ->
                Text(
                    text = text,
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            PySearchField(
                value = searchText,
                onValueChange = { searchText = it },
                placeholder = tr("筛选账号名称或 ID"),
            )
            PySectionHeader(text = tr("通知账号（{0}）", candidates.size))
            when {
                !directoryLoaded -> ServicesLoading(tr("正在读取通讯录…"))
                candidates.isEmpty() -> PyEmptyState(
                    icon = PyIcons.muted,
                    title = tr("暂无可管理的服务通知账号"),
                    description = tr("收到服务号、小程序通知或在上方输入账号 ID 后可在此设置接收或拒收。"),
                )
                else -> PyGroupedCard {
                    candidates.forEachIndexed { index, candidate ->
                        val hint = if (candidate.username !in directoryUsernames && candidate.rejected) {
                            tr("已拒收")
                        } else {
                            serviceSenderKindLabel(candidate.kind)
                        }
                        ServiceSenderRow(
                            candidate = candidate,
                            sourceHint = hint,
                            busy = busyAccount == candidate.username,
                            loadingStatus = loadingStatusFor == candidate.username,
                            toggleEnabled = busyAccount == null,
                            queryEnabled = account.isNotBlank() && loadingStatusFor == null && busyAccount == null,
                            serverStatus = serverStatusByAccount[candidate.username],
                            onToggle = {
                                scope.launch { toggleReject(candidate, !candidate.rejected) }
                            },
                            onQuery = {
                                scope.launch { queryServerTemplates(candidate.username) }
                            },
                        )
                        if (index < candidates.lastIndex) PyRowDivider()
                    }
                }
            }
            Spacer(Modifier.padding(bottom = 20.dp))
        }
    }
}

private fun notificationDirectoryEntry(row: ContactRow): ServiceDirectoryEntry? {
    val id = row.id
    if (id in NOTIFICATION_HOLDER_IDS) return null
    val kind = when {
        id.endsWith("@app") -> ServiceSenderKind.MiniProgram
        id.startsWith("gh_") || row.category == ContactCategory.SERVICE -> ServiceSenderKind.ServiceAccount
        else -> return null
    }
    return ServiceDirectoryEntry(username = id, displayName = row.title, kindHint = kind)
}

private fun serviceSenderKindLabel(kind: ServiceSenderKind): String = when (kind) {
    ServiceSenderKind.MiniProgram -> tr("小程序")
    ServiceSenderKind.ServiceAccount -> tr("服务号")
    ServiceSenderKind.ServiceNotice -> tr("服务通知")
}

@Composable
private fun ServiceSenderRow(
    candidate: ServiceSenderCandidate,
    sourceHint: String,
    busy: Boolean,
    loadingStatus: Boolean,
    toggleEnabled: Boolean,
    queryEnabled: Boolean,
    serverStatus: SubscribeMsgReply?,
    onToggle: () -> Unit,
    onQuery: () -> Unit,
) {
    val colors = PyTheme.colors
    val rejected = candidate.rejected
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = candidate.displayName,
                        style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.Medium),
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(6.dp))
                    ServicesBadge(text = sourceHint, tint = colors.secondaryText)
                }
                Text(
                    text = candidate.username,
                    style = PyTheme.type.caption2.copy(fontFamily = FontFamily.Monospace),
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (busy) {
                PySpinner(size = PySpinnerSize.Xs)
            } else {
                ServicesTextAction(
                    text = if (rejected) tr("恢复接收") else tr("拒收通知"),
                    onClick = onToggle,
                    enabled = toggleEnabled,
                    destructive = !rejected,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (rejected) PyIcons.muted else PyIcons.messages,
                contentDescription = null,
                tint = if (rejected) colors.destructive else colors.tintTeal,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = if (rejected) tr("已拒收此账号通知") else tr("正常接收通知"),
                style = PyTheme.type.caption,
                color = if (rejected) colors.destructive else colors.tintTeal,
            )
            Spacer(Modifier.weight(1f))
            if (loadingStatus) {
                PySpinner(size = PySpinnerSize.Xs)
            } else {
                ServicesTextAction(
                    text = tr("查询模板状态"),
                    onClick = onQuery,
                    enabled = queryEnabled,
                )
            }
        }
        if (serverStatus != null) {
            SubscribeServerStatus(reply = serverStatus)
        }
    }
}

@Composable
private fun SubscribeServerStatus(reply: SubscribeMsgReply) {
    val colors = PyTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.groupedBackground)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = tr(
                "服务端订阅总开关：{0}（模板 {1} 项）",
                if (reply.isOpen) tr("已开启") else tr("已关闭"),
                reply.items.size,
            ),
            style = PyTheme.type.caption2,
            color = colors.secondaryText,
        )
        reply.items.forEach { template ->
            val available = template.isOpen && !template.isBan
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = if (available) PyIcons.check else PyIcons.close,
                    contentDescription = null,
                    tint = if (available) colors.tintTeal else colors.secondaryText,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = template.title.ifBlank { template.templateId },
                    style = PyTheme.type.caption2,
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (template.isBan) {
                    Text(
                        text = tr("已封禁"),
                        style = PyTheme.type.caption2,
                        color = colors.destructive,
                    )
                }
            }
        }
    }
}

