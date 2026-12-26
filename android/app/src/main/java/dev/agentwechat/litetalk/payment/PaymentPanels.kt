package dev.agentwechat.litetalk.payment

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class PaymentCardKind { RED_PACKET, TRANSFER, GROUP_AA, UNKNOWN }

internal data class PaymentCardTarget(
    val kind: PaymentCardKind,
    val peer: String,
    val messageId: String,
    val packetBase64: String,
    val title: String,
    val amount: String?,
)

internal fun extractPaymentCardTarget(threadId: String, row: ChatRow): PaymentCardTarget? {
    val raw = runCatching { JSONObject(row.payload) }.getOrNull() ?: return null
    val appMsg = raw.optJSONObject("applicationMessage") ?: return null
    val card = appMsg.optJSONObject("paymentCard") ?: return null
    val packet = raw.optString("packet").ifBlank { raw.optString("rawPacket") }
    val msgId = raw.optString("serverMessageID")
        .ifBlank { raw.optString("serverMessageId") }
        .ifBlank { row.id }
    val kindStr = card.optString("kind").lowercase()
    val kind = when {
        kindStr.contains("red") || kindStr.contains("hongbao") || kindStr.contains("packet") -> PaymentCardKind.RED_PACKET
        kindStr.contains("transfer") -> PaymentCardKind.TRANSFER
        kindStr.contains("aa") || kindStr.contains("split") -> PaymentCardKind.GROUP_AA
        else -> PaymentCardKind.UNKNOWN
    }
    val title = card.optString("title").ifBlank { card.optString("wishing").ifBlank { "支付消息" } }
    val amount = card.optString("amount").ifBlank { card.optString("feeDesc") }.ifBlank { null }
    return PaymentCardTarget(kind, threadId, msgId, packet, title, amount)
}

/**
 * Interactive Payment dialog for Red Packet (check / open / detail),
 * Transfer (query / confirm / refund), and Group AA detail.
 */
@Composable
internal fun PaymentActionDialog(
    target: PaymentCardTarget,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    when (target.kind) {
        PaymentCardKind.RED_PACKET -> RedPacketDialog(target, account, call, onDismiss)
        PaymentCardKind.TRANSFER -> TransferDialog(target, account, call, onDismiss)
        PaymentCardKind.GROUP_AA -> GroupAADialog(target, call, onDismiss)
        PaymentCardKind.UNKNOWN -> PyDialog(
            title = target.title,
            onDismiss = onDismiss,
            size = PyDialogSize.Sm,
            actions = {
                PyPrimaryButton("关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            },
        ) {
            Text(
                "暂不支持该类型支付卡片的在线操作，仅提供只读展示。",
                style = PyTheme.type.subheadline,
                color = PyTheme.colors.secondaryText,
            )
        }
    }
}

@Composable
private fun RedPacketDialog(
    target: PaymentCardTarget,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var busy by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<String?>(null) }
    var sender by remember { mutableStateOf("") }
    var wishing by remember { mutableStateOf(target.title) }
    var statusText by remember { mutableStateOf("正在核对红包状态…") }
    var canViewDetail by remember { mutableStateOf(false) }
    var records by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    var journalState by remember(target.messageId) {
        mutableStateOf(PaymentActionJournal.state(context, account, "red_packet_open", target.peer, target.messageId))
    }
    var journalNote by remember(target.messageId) {
        mutableStateOf(PaymentActionJournal.note(context, account, "red_packet_open", target.peer, target.messageId))
    }

    fun sendCommand(command: JSONObject) {
        if (target.packetBase64.isBlank()) {
            error = "该消息缺少原始协议数据包，无法执行在线红包操作。"
            return
        }
        val kind = command.optString("kind")
        if (kind == "open") {
            val admitted = PaymentActionJournal.markInFlight(
                context,
                account,
                "red_packet_open",
                target.peer,
                target.messageId,
                "红包拆开请求已提交",
            )
            if (!admitted) {
                journalState = PaymentActionJournal.state(context, account, "red_packet_open", target.peer, target.messageId)
                journalNote = PaymentActionJournal.note(context, account, "red_packet_open", target.peer, target.messageId)
                error = "本地防重放账本已记录过该红包的领取请求，请点击「查看领取详情」核对结果。"
                return
            }
            journalState = PaymentActionJournal.State.IN_FLIGHT
        }
        scope.launch {
            busy = true
            error = null
            runCatching {
                val paymentKey = WCPaySignKeyStore.readOrInitialize(context)
                val req = JSONObject()
                    .put("action", "red_packet")
                    .put("account", account)
                    .put("peer", target.peer)
                    .put("message_id", target.messageId)
                    .put("packet", target.packetBase64)
                    .put("payment_key", paymentKey)
                    .put("command", command)
                val reply = call(req)
                if (reply.optString("kind") == "error") {
                    if (kind == "open") {
                        PaymentActionJournal.clearInFlight(context, account, "red_packet_open", target.peer, target.messageId)
                        journalState = PaymentActionJournal.State.NONE
                    }
                    error = reply.optString("message").ifBlank { "红包请求失败" }
                } else {
                    val data = reply.optJSONObject("redPacket") ?: reply
                    outcome = data.optString("outcome").ifBlank { outcome }
                    sender = data.optString("sender").ifBlank { sender }
                    wishing = data.optString("wishing").ifBlank { wishing }
                    statusText = data.optString("status").ifBlank {
                        when (outcome) {
                            "available" -> "可领取，点击下方拆开红包"
                            "opened" -> "已拆开"
                            "settled" -> "红包已领完或已过期"
                            "realName" -> "需要实名认证后才能领取"
                            "intercepted" -> "被微信风控拦截，请前往官方客户端处理"
                            "phone" -> "需要验证手机号"
                            "refused" -> "服务端拒绝领取"
                            "detail" -> "领取详情"
                            else -> "状态待核对"
                        }
                    }
                    if (kind == "open" || outcome == "opened" || outcome == "settled") {
                        PaymentActionJournal.markSettled(
                            context,
                            account,
                            "red_packet_open",
                            target.peer,
                            target.messageId,
                            statusText,
                        )
                        journalState = PaymentActionJournal.State.SETTLED
                        journalNote = statusText
                    }
                    canViewDetail = data.optBoolean("canViewDetail", canViewDetail)
                    val recArr = data.optJSONArray("records")
                    if (recArr != null) {
                        records = List(recArr.length()) { i -> recArr.getJSONObject(i) }
                    }
                }
            }.onFailure {
                if (kind == "open") {
                    journalNote = "拆开结果待核对，已锁定防重放，请先查看领取详情"
                }
                error = it.message ?: "请求异常"
            }
            busy = false
        }
    }

    LaunchedEffect(target.messageId) {
        sendCommand(JSONObject().put("kind", "check"))
    }

    PyDialog(
        title = if (sender.isNotBlank()) "${sender}的红包" else "微信红包",
        onDismiss = onDismiss,
        size = PyDialogSize.Md,
        actions = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (outcome == "available" && journalState == PaymentActionJournal.State.NONE) {
                    PyPrimaryButton(
                        text = if (busy) "拆开中…" else "拆开红包",
                        enabled = !busy,
                        onClick = { sendCommand(JSONObject().put("kind", "open")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (canViewDetail || journalState != PaymentActionJournal.State.NONE) {
                    PySecondaryButton(
                        text = "查看领取详情",
                        enabled = !busy,
                        onClick = { sendCommand(JSONObject().put("kind", "detail")) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PySecondaryButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        },
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(wishing, style = type.headline, color = colors.primaryText)
            Text(statusText, style = type.subheadline, color = colors.secondaryText)
            if (journalState != PaymentActionJournal.State.NONE && !journalNote.isNullOrBlank()) {
                Text("防重放账本：$journalNote", style = type.caption, color = colors.tertiaryText)
            }
            if (busy) {
                CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(22.dp))
            }
            error?.let {
                Text(it, style = type.footnote, color = colors.destructive)
            }
            if (records.isNotEmpty()) {
                PyRowDivider()
                Text("领取记录（${records.size}）", style = type.footnote.copy(fontWeight = FontWeight.SemiBold), color = colors.secondaryText)
                records.forEach { r ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.optString("name").ifBlank { r.optString("username") }, style = type.body, color = colors.primaryText)
                            val time = r.optString("time")
                            if (time.isNotBlank()) Text(time, style = type.caption, color = colors.tertiaryText)
                        }
                        val fen = r.optLong("amount", -1L)
                        if (fen >= 0) {
                            Text(String.format("¥%.2f", fen / 100.0), style = type.headline, color = colors.accent)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferDialog(
    target: PaymentCardTarget,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var busy by remember { mutableStateOf(false) }
    var statusDesc by remember { mutableStateOf("正在查询转账状态…") }
    var feeText by remember { mutableStateOf(target.amount.orEmpty()) }
    var canAccept by remember { mutableStateOf(false) }
    var canRefund by remember { mutableStateOf(false) }
    var confirmRefund by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var journalState by remember(target.messageId) {
        mutableStateOf(PaymentActionJournal.state(context, account, "transfer_settle", target.peer, target.messageId))
    }
    var journalNote by remember(target.messageId) {
        mutableStateOf(PaymentActionJournal.note(context, account, "transfer_settle", target.peer, target.messageId))
    }

    fun queryStatus() {
        if (target.packetBase64.isBlank()) {
            error = "该消息缺少原始协议数据包，无法在线查询转账。"
            return
        }
        scope.launch {
            busy = true
            error = null
            runCatching {
                val signingKey = WCPaySignKeyStore.readOrInitialize(context)
                val reply = call(
                    JSONObject()
                        .put("action", "transfer_query")
                        .put("peer", target.peer)
                        .put("message_id", target.messageId)
                        .put("packet", target.packetBase64)
                        .put("signing_key", signingKey),
                )
                if (reply.optString("kind") == "error") {
                    error = reply.optString("message").ifBlank { "查询转账失败" }
                } else {
                    val data = reply.optJSONObject("transfer") ?: reply
                    statusDesc = data.optString("statusDesc").ifBlank {
                        data.optString("status_desc").ifBlank { data.optString("status").ifBlank { "已查询" } }
                    }
                    feeText = data.optString("feeDesc").ifBlank { data.optString("amount").ifBlank { feeText } }
                    canAccept = data.optBoolean("canConfirm", data.optBoolean("can_confirm", false))
                    canRefund = data.optBoolean("canRefund", data.optBoolean("can_refund", false))
                    if (!canAccept && !canRefund && journalState == PaymentActionJournal.State.IN_FLIGHT) {
                        PaymentActionJournal.markSettled(context, account, "transfer_settle", target.peer, target.messageId, statusDesc)
                        journalState = PaymentActionJournal.State.SETTLED
                        journalNote = statusDesc
                    }
                }
            }.onFailure { error = it.message ?: "查询异常" }
            busy = false
        }
    }

    fun performAction(op: String) {
        val label = if (op == "refund") "退还转账已提交" else "确认收款已提交"
        val admitted = PaymentActionJournal.markInFlight(
            context,
            account,
            "transfer_settle",
            target.peer,
            target.messageId,
            label,
        )
        if (!admitted) {
            journalState = PaymentActionJournal.state(context, account, "transfer_settle", target.peer, target.messageId)
            journalNote = PaymentActionJournal.note(context, account, "transfer_settle", target.peer, target.messageId)
            error = "本地防重放账本已记录过该笔转账的收款/退还操作，请点击「刷新状态」核对最新结果。"
            return
        }
        journalState = PaymentActionJournal.State.IN_FLIGHT
        journalNote = label
        scope.launch {
            busy = true
            error = null
            runCatching {
                val signingKey = WCPaySignKeyStore.readOrInitialize(context)
                val reply = call(
                    JSONObject()
                        .put("action", "transfer_action")
                        .put("peer", target.peer)
                        .put("message_id", target.messageId)
                        .put("packet", target.packetBase64)
                        .put("op", op)
                        .put("signing_key", signingKey),
                )
                if (reply.optString("kind") == "error") {
                    PaymentActionJournal.clearInFlight(context, account, "transfer_settle", target.peer, target.messageId)
                    journalState = PaymentActionJournal.State.NONE
                    journalNote = null
                    error = reply.optString("message").ifBlank { "操作失败" }
                } else {
                    val settledText = if (op == "refund") "已提交退还" else "已确认收款"
                    PaymentActionJournal.markSettled(context, account, "transfer_settle", target.peer, target.messageId, settledText)
                    journalState = PaymentActionJournal.State.SETTLED
                    journalNote = settledText
                    confirmRefund = false
                    queryStatus()
                }
            }.onFailure {
                journalNote = "结果待核对，已锁定防重放，请先点击刷新状态"
                error = it.message ?: "操作异常"
            }
            busy = false
        }
    }

    LaunchedEffect(target.messageId) { queryStatus() }

    PyDialog(
        title = "微信转账",
        onDismiss = onDismiss,
        size = PyDialogSize.Sm,
        actions = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (canAccept && journalState == PaymentActionJournal.State.NONE) {
                    PyPrimaryButton(
                        text = if (busy) "处理中…" else "确认收款",
                        enabled = !busy,
                        onClick = { performAction("confirm") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (canRefund && journalState == PaymentActionJournal.State.NONE) {
                    PySecondaryButton(
                        text = if (confirmRefund) "再次点击确认立即退还" else "退还转账",
                        enabled = !busy,
                        onClick = {
                            if (confirmRefund) performAction("refund") else confirmRefund = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                PySecondaryButton(text = "刷新状态", enabled = !busy, onClick = { queryStatus() }, modifier = Modifier.fillMaxWidth())
                PySecondaryButton(text = "关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (feeText.isNotBlank()) {
                Text(feeText, style = type.largeTitle, color = colors.primaryText)
            }
            Text(target.title, style = type.body, color = colors.primaryText)
            Text(statusDesc, style = type.subheadline, color = colors.secondaryText)
            if (journalState != PaymentActionJournal.State.NONE && !journalNote.isNullOrBlank()) {
                Text("防重放账本：$journalNote", style = type.caption, color = colors.tertiaryText)
            }
            if (busy) CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(22.dp))
            error?.let { Text(it, style = type.footnote, color = colors.destructive) }
        }
    }
}

@Composable
private fun GroupAADialog(
    target: PaymentCardTarget,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var loading by remember { mutableStateOf(true) }
    var summary by remember { mutableStateOf("正在查询群收款详情…") }
    var payers by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(target.messageId) {
        loading = true
        runCatching {
            val reply = call(
                JSONObject()
                    .put("action", "mobile_feature")
                    .put("feature", "group_aa_detail")
                    .put(
                        "params",
                        JSONObject()
                            .put("peer", target.peer)
                            .put("msg_id", target.messageId)
                            .put("packet_base64", target.packetBase64),
                    ),
            )
            if (reply.optString("kind") == "error") {
                error = reply.optString("message").ifBlank { "查询群收款失败" }
            } else {
                val data = reply.optJSONObject("result") ?: reply
                summary = data.optString("title").ifBlank { target.title } +
                    data.optString("stateDesc").takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                val arr = data.optJSONArray("payers") ?: data.optJSONArray("items") ?: JSONArray()
                payers = List(arr.length()) { i -> arr.getJSONObject(i) }
            }
        }.onFailure { error = it.message ?: "请求异常" }
        loading = false
    }

    PyDialog(
        title = "群收款（AA）",
        onDismiss = onDismiss,
        size = PyDialogSize.Md,
        actions = { PyPrimaryButton("关闭", onClick = onDismiss, modifier = Modifier.fillMaxWidth()) },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(summary, style = type.headline, color = colors.primaryText)
            if (loading) CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(22.dp))
            error?.let { Text(it, style = type.footnote, color = colors.destructive) }
            payers.forEach { p ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(p.optString("username").ifBlank { p.optString("name") }, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                    Text(p.optString("state").ifBlank { p.optString("amount") }, style = type.footnote, color = colors.secondaryText)
                }
            }
            Text("说明：当前仅支持群收款状态与明细查询，不提供主动发起收款或资金转出。", style = type.caption, color = colors.tertiaryText)
        }
    }
}

/**
 * Payment settings & auxiliary services: WCPaySign key, Red Packet Covers, Invoice Titles, Receipt Addresses.
 */
@Composable
internal fun PaymentServicesScreen(
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var keyInput by remember { mutableStateOf(WCPaySignKeyStore.readOrInitialize(context)) }
    var keyNotice by remember { mutableStateOf<String?>(null) }
    var invoices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var addresses by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loadingExtras by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    fun loadExtras() {
        scope.launch {
            loadingExtras = true
            runCatching {
                val invReply = call(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "invoice_title_action")
                        .put("params", JSONObject().put("action", "list")),
                )
                val invRoot = invReply.optJSONObject("result") ?: invReply
                val invArr = invRoot.optJSONObject("invoiceTitle")?.optJSONArray("items")
                    ?: invRoot.optJSONArray("items")
                    ?: JSONArray()
                invoices = List(invArr.length()) { invArr.getJSONObject(it) }
            }
            runCatching {
                val addrReply = call(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "rcpt_info_action")
                        .put("params", JSONObject().put("op", "list")),
                )
                val addrRoot = addrReply.optJSONObject("result") ?: addrReply
                val addrArr = addrRoot.optJSONObject("rcptInfo")?.optJSONArray("nodes")
                    ?: addrRoot.optJSONObject("rcptInfo")?.optJSONArray("items")
                    ?: addrRoot.optJSONArray("items")
                    ?: JSONArray()
                addresses = List(addrArr.length()) { addrArr.getJSONObject(it) }
            }
            loadingExtras = false
        }
    }

    LaunchedEffect(Unit) { loadExtras() }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = "支付与服务设置", onBack = onBack)
        PyRowDivider()
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                PySectionHeader("本机 WCPaySign 签名密钥")
                PyGroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = keyInput,
                            onValueChange = { keyInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("32 位十六进制密钥") },
                            singleLine = true,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            PyPrimaryButton(
                                text = "保存密钥",
                                onClick = {
                                    keyNotice = if (WCPaySignKeyStore.save(context, keyInput)) {
                                        "已加密保存到 Android Keystore"
                                    } else {
                                        "密钥格式无效：必须为 32 位十六进制字符"
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PySecondaryButton(
                                text = "恢复默认",
                                onClick = {
                                    WCPaySignKeyStore.resetToDefault(context)
                                    keyInput = WCPaySignKeyStore.DEFAULT_KEY
                                    keyNotice = "已恢复默认签名密钥"
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        keyNotice?.let { Text(it, style = type.footnote, color = colors.accent) }
                    }
                }
            }

            item {
                PySectionHeader("发票抬头（${invoices.size}）")
                PyGroupedCard {
                    if (loadingExtras && invoices.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = colors.accent, modifier = Modifier.size(20.dp))
                        }
                    } else if (invoices.isEmpty()) {
                        Text("暂无已保存的发票抬头", style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(16.dp))
                    } else {
                        invoices.forEachIndexed { i, inv ->
                            if (i > 0) PyRowDivider()
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(inv.optString("title").ifBlank { "未命名抬头" }, style = type.body, color = colors.primaryText)
                                val tax = inv.optString("taxNumber").ifBlank { inv.optString("tax_number") }
                                if (tax.isNotBlank()) Text("税号：$tax", style = type.caption, color = colors.secondaryText)
                            }
                        }
                    }
                }
            }

            item {
                PySectionHeader("收货地址（${addresses.size}）")
                PyGroupedCard {
                    if (addresses.isEmpty()) {
                        Text("暂无已保存的收货地址", style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(16.dp))
                    } else {
                        addresses.forEachIndexed { i, addr ->
                            if (i > 0) PyRowDivider()
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "${addr.optString("name")} ${addr.optString("phone")}".trim(),
                                    style = type.body,
                                    color = colors.primaryText,
                                )
                                Text(
                                    listOf(
                                        addr.optString("province"),
                                        addr.optString("city"),
                                        addr.optString("district"),
                                        addr.optString("detail"),
                                    ).filter { it.isNotBlank() }.joinToString(" "),
                                    style = type.footnote,
                                    color = colors.secondaryText,
                                )
                            }
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}
