package dev.agentwechat.litetalk.payments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import java.text.DateFormat
import java.util.Date
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import dev.agentwechat.litetalk.i18n.tr

/** 一次支付卡片操作，交给宿主异步执行并返回结果或失败原因。 */
internal fun interface PaymentCaller {
    suspend fun call(request: JSONObject): JSONObject
}

/** 详情面板用到的少量宿主能力。 */
internal interface PaymentHost {
    val account: String
    val connected: Boolean
    /** 当前会话是否正被阅读；阅读中不弹新通知，与 iOS `notificationBlock` 一致。 */
    fun isReading(threadID: String): Boolean
}

/**
 * 支付卡片详情（对应 iOS `PaymentDetailSheet`）。
 *
 * - 入参只接收 Rust 投影的 `applicationMessage.paymentCard` + `paymentKey` 与消息 id/会话 id；
 * - 拆红包前先在 [PaymentJournal] 登记，同一支付指纹只拆一次；
 * - 转账/群收款只做查询与「确认收款 / 退还」两个写动作，写之前必须拿到 retcode==0 的最新查询回执；
 * - 操作结果不确定时（异常、回执畸形、journal 仍挂起）一律按「结果待核实」处理，不提供重试。
 */
@Composable
internal fun PaymentDetailDialog(
    target: PaymentTarget,
    journal: PaymentJournal,
    caller: PaymentCaller,
    host: PaymentHost,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var acting by remember(target.messageID) { mutableStateOf(false) }
    var loading by remember(target.messageID) { mutableStateOf(false) }
    var cover by remember(target.messageID) { mutableStateOf<RedPacketReply?>(null) }
    var detail by remember(target.messageID) { mutableStateOf<RedPacketReply?>(null) }
    var reply by remember(target.messageID) { mutableStateOf<PaymentServiceReply?>(null) }
    var groupDetail by remember(target.messageID) { mutableStateOf<GroupAaDetail?>(null) }
    var error by remember(target.messageID) { mutableStateOf<String?>(null) }
    var packetProblem by remember(target.messageID) { mutableStateOf<String?>(null) }
    var needsSigningKey by remember(target.messageID) { mutableStateOf(false) }
    var signingKeyInput by remember(target.messageID) { mutableStateOf("") }
    var confirmRefuse by remember(target.messageID) { mutableStateOf(false) }

    // 请求只在 packetProblemInitial == null（报文存在且合法）时发出，空串只是占位。
    val packet: String = target.packet ?: ""
    val packetProblemInitial = Payments.packetProblem(packet)
    val title = when {
        target.isRedPacket -> tr("微信红包");
        target.isGroupAA -> tr("群收款详情");
        else -> tr("微信转账");
    }

    fun dismiss() {
        if (!acting) onDismiss()
    }

    fun showPacketProblem(message: String) {
        packetProblem = message
    }

    suspend fun loadLiveStatus() {
        if (packetProblemInitial != null) {
            error = tr("该历史消息同步于旧版本，缺少原始报文，暂无法查询或操作；新收发的转账/红包/群收款可直接查询。")
            return
        }
        if (!host.connected) {
            if (target.isRedPacket) showPacketProblem(tr("账号已断开，请重新连接后刷新红包状态。"))
            else error = tr("当前账户未连接，暂无法查询状态。")
            return
        }
        if (loading || acting) return
        loading = true
        try {
            when {
                target.isRedPacket -> {
                    packetProblem = null
                    cover = null
                    detail = null
                    val result = paymentResult(caller, PaymentRequests.redPacketCheck(target.threadID, target.messageID, packet, target.key), target.key) { PaymentReplies.redPacket(it, target.key) }
                    if (result is PaymentReply.RedPacket) {
                        cover = result.reply
                        if (result.reply.outcome != "unknown") {
                            if (result.reply.records.isNotEmpty()) detail = result.reply
                            if (result.reply.showDetail) {
                                val claims = paymentResult(caller, PaymentRequests.redPacketDetail(target.threadID, target.messageID, packet, target.key, null), target.key) { PaymentReplies.redPacket(it, target.key) }
                                if (claims is PaymentReply.RedPacket && claims.reply.outcome == "detail") { detail = claims.reply; cover = applyReceipt(cover, claims.reply) }
                                else error = tr("暂时无法加载领取明细。")
                            }
                        }
                    }
                }
                target.isGroupAA -> {
                    val fetched = paymentResult(caller, PaymentRequests.groupAaDetail(target.threadID, target.messageID, packet), target.key) { PaymentReplies.groupAa(it) }
                    if (fetched is PaymentReply.GroupAa) {
                        groupDetail = fetched.detail
                        if (fetched.detail.retcode != 0 && fetched.detail.retmsg.isNotEmpty()) error = fetched.detail.retmsg
                    }
                }
                else -> {
                    val queried = paymentResult(caller, PaymentRequests.transferQuery(target.threadID, target.messageID, packet, WcPaySignKey.readOrInitialize(context)), target.key) { PaymentReplies.transfer(it, target.key) }
                    if (queried is PaymentReply.Transfer) {
                        reply = queried.reply
                        if (queried.reply.retcode != null && queried.reply.retcode != 0 && !queried.reply.retmsg.isNullOrEmpty()) error = queried.reply.retmsg
                    } else if (queried is PaymentReply.SigningKeyInvalid) {
                        needsSigningKey = true
                        error = tr("尚未配置本机 WCPaySign 签名密钥，无法发起转账查询或收款。")
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (target.isRedPacket) showPacketProblem(tr("暂时无法获取最新状态，请稍后重试。"))
            else error = tr("暂时无法获取最新状态，请稍后重试。")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(target.messageID) { loadLiveStatus() }

    PyDialog(
        onDismiss = ::dismiss,
        title = title,
        subtitle = null,
        closeDisabled = acting,
        busy = acting || loading,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // —— 摘要：金额 / 说明 / 过期时间
            target.amountText?.let {
                Text(it, style = type.headline.copy(fontWeight = FontWeight.SemiBold), color = colors.primaryText)
            }
            (target.title ?: target.subtitle)?.let {
                Text(it, style = type.subheadline, color = colors.secondaryText)
            }
            target.invalidTime?.let {
                Text(
                    tr("过期时间：") + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1000)),
                    style = type.caption, color = colors.tertiaryText,
                )
            }
            error?.let { Text(it, style = type.footnote, color = colors.warning) }
            packetProblem?.let { Text(it, style = type.footnote, color = colors.destructive) }
            if (host.connected && (acting || loading) && packetProblem == null && error == null) {
                Text(if (target.isRedPacket) tr("正在核验红包状态…") else if (target.isGroupAA) tr("正在查询群收款状态…") else tr("正在查询转账状态…"), style = type.footnote, color = colors.secondaryText)
            }
            if (!host.connected) {
                Text(tr("账号已断开，请重新连接后刷新状态。"), style = type.footnote, color = colors.secondaryText)
            }

            // —— 红包区
            if (target.isRedPacket) {
                val current = cover
                if (current != null && current.outcome != "unknown") {
                    current.wishing?.let { Text(it, style = type.body, color = colors.primaryText) }
                    current.extraMessage?.let { Text(it, style = type.footnote, color = colors.secondaryText) };
                    if (current.outcome == "available") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PyPrimaryButton(
                                text = if (acting) tr("正在拆红包…") else tr("拆红包"),
                                onClick = {
                                    if (acting || loading || packetProblem != null) return@PyPrimaryButton;
                                    if (!journal.reserve(target.key ?: return@PyPrimaryButton)) {
                                        error = tr("这个红包已经提交过一次领取请求；请刷新状态，不要重复拆。")
                                        return@PyPrimaryButton;
                                    }
                                    acting = true
                                    scope.launch {
                                        try {
                                            val result = paymentResult(caller, PaymentRequests.redPacketOpen(target.threadID, target.messageID, packet, target.key), target.key) { PaymentReplies.redPacket(it, target.key) }
                                            if (result is PaymentReply.RedPacket) {
                                                cover = result.reply
                                                detail = null
                                                if (result.reply.outcome in setOf("opened", "settled", "refused", "realName", "intercepted", "phone", "notSubmitted", "unavailable")) journal.resolve(target.key)
                                                if (result.reply.outcome == "unknown") error = tr("领取结果待核实，请刷新状态，不要重复领取。")
                                            } else if (result is PaymentReply.ServiceError) {
                                                journal.resolve(target.key)
                                                error = tr("服务返回错误：") + result.reason
                                            } else {
                                                journal.resolve(target.key)
                                                error = tr("领取结果待核实，请刷新状态，不要重复领取。")
                                        }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            error = tr("领取结果待核实，请刷新状态，不要重复领取。")
                                        } finally {
                                            acting = false
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (current.outcome == "opened" && (current.amount ?: 0L) > 0L) {
                        Text(tr("已领取金额 ¥") + centsLabel(current.amount!!), style = type.body, color = colors.primaryText)
                    }
                    current.status?.takeIf { it != current.outcome }?.let { Text(it, style = type.caption, color = colors.secondaryText) }
                }
                detail?.let { d ->
                    if (d.headTitle?.isNotEmpty() == true || d.changeWording?.isNotEmpty() == true) {
                        d.headTitle?.let { Text(it, style = type.subheadline.copy(fontWeight = FontWeight.Medium), color = colors.primaryText) }
                        d.changeWording?.let { Text(it, style = type.footnote, color = colors.secondaryText) }
                    }
                    if (d.received != null && d.total != null) Text(tr("领取份数 {0}/{1}", d.received, d.total), style = type.caption, color = colors.secondaryText)
                    if (d.receivedAmount != null && d.totalAmount != null) Text(tr("已领金额 ¥{0}/¥{1}", centsLabel(d.receivedAmount), centsLabel(d.totalAmount)), style = type.caption, color = colors.secondaryText)
                    if (d.records.isEmpty() && d.received == 0 && d.page == null && d.outcome != "opened" && d.hbStatus != 4) {
                        Text(tr("还没有人领取这个红包。"), style = type.caption, color = colors.tertiaryText)
                    }
                    d.records.forEach { claim ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(claim.name ?: claim.username ?: tr("微信用户"), style = type.subheadline, color = colors.primaryText, modifier = Modifier.weight(1f))
                            Text(centsLabel(claim.amount ?: 0L), style = type.subheadline, color = colors.primaryText)
                        }
                        claim.time?.let { Text(it, style = type.caption2, color = colors.tertiaryText) }
                        claim.gameTips?.let { Text(it, style = type.caption, color = colors.secondaryText) }
                    }
                    if (d.page != null && !acting && !loading) {
                        TextButton(onClick = {
                            acting = true
                            scope.launch {
                                try {
                                    val more = paymentResult(caller, PaymentRequests.redPacketDetail(target.threadID, target.messageID, packet, target.key, d.page), target.key) { PaymentReplies.redPacket(it, target.key) }
                                    if (more is PaymentReply.RedPacket && more.reply.outcome == "detail") {
                                        detail = more.reply.copy(records = d.records + more.reply.records, page = more.reply.page)
                                    } else error = tr("暂时无法加载领取明细。")
                                } finally {
                                    acting = false
                                }
                            }
                        }) { Text(tr("加载更多领取记录")) }
                    }
                }
                if (!host.connected || current == null) {
                    TextButton(onClick = { scope.launch { loadLiveStatus() } }, enabled = !acting && !loading) { Text(tr("刷新红包状态")) }
                }
                if (current != null && current.outcome != "available") {
                    TextButton(onClick = { scope.launch { loadLiveStatus() } }, enabled = !acting && !loading) { Text(tr("刷新红包状态")) }
                }
            }

            // —— 群收款区
            if (target.isGroupAA) {
                val fetched = groupDetail
                if (fetched != null) {
                    Text(groupAaStateLabel(fetched.state), style = type.subheadline.copy(fontWeight = FontWeight.Medium), color = colors.primaryText)
                    Text(tr("{0}/{1} 人 · ¥{2} / ¥{3}", fetched.paidNum, fetched.planNum, centsLabel(fetched.paidAmount), centsLabel(fetched.planAmount)), style = type.caption, color = colors.secondaryText)
                    if (fetched.roleTotalAmount > 0L) {
                        Text(if (fetched.role == 1) tr("我发起总金额") else tr("我需付款") + " ¥" + centsLabel(fetched.roleTotalAmount), style = type.caption, color = colors.secondaryText)
                    }
                    fetched.payers.forEach { payer ->
                        val label = when {
                            payer.payerUsername == host.account -> tr("我")
                            else -> payer.payerUsername;
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(label, style = type.subheadline, color = colors.primaryText, modifier = Modifier.weight(1f))
                            Text(when (payer.payState) { 2 -> tr("已付款"); 3 -> tr("已退款"); else -> tr("待付款") } + " ¥" + centsLabel(payer.totalPayAmount), style = type.caption, color = colors.secondaryText)
                        }
                        payer.payReason?.let { Text(it, style = type.caption2, color = colors.tertiaryText) }
                    }
                    Text(tr("群收款付款需在官方微信客户端使用支付密码/面容确认。"), style = type.caption, color = colors.tertiaryText)
                }
                if (fetched == null) {
                    val role = target.role ?: "notInvolved"
                    Text(
                        when (role) {
                            "creator" -> tr("我发起的群收款（成员付款后将自动入账）")
                            "payer" -> tr("我列为本笔群收款的付款人")
                            else -> tr("原消息未将本账号列为付款人")
                        },
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                    Text(tr("参与人数：{0} 人", target.payerCount), style = type.caption, color = colors.tertiaryText)
                }
                TextButton(onClick = { scope.launch { loadLiveStatus() } }, enabled = !acting && !loading) { Text(if (fetched == null) tr("查询群收款状态") else tr("刷新群收款状态")) }
            }

            // —— 转账区
            if (target.isTransfer) {
                val current = reply
                if (current != null) {
                    (current.statusDesc ?: transferStatusLabel(current.transStatus, target.outgoing))?.let {
                        Text(it, style = type.subheadline.copy(fontWeight = FontWeight.Medium), color = colors.primaryText)
                    }
                    current.fee?.takeIf { it > 0L }?.let { Text(tr("核验金额 ¥") + centsLabel(it), style = type.caption, color = colors.secondaryText) }
                    current.payerName?.let { Text(tr("付款方：") + it, style = type.caption, color = colors.secondaryText) }
                    current.receiverName?.let { Text(tr("收款方：") + it, style = type.caption, color = colors.secondaryText) }
                }
                if (current != null && !target.outgoing && target.key != null && current.retcode == 0 && current.transStatus == 2000 && target.initialStatus in listOf(0, 1, 7)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(
                            text = if (acting) tr("正在确认收款…") else tr("确认收款"),
                            onClick = {
                                if (acting || loading) return@PyPrimaryButton;
                                acting = true
                                reply = null
                                scope.launch {
                                    try {
                                        val result = paymentResult(caller, PaymentRequests.transferAction(target.threadID, target.messageID, packet, "confirm", WcPaySignKey.readOrInitialize(context)), target.key) { PaymentReplies.transfer(it, target.key) }
                                        if (result is PaymentReply.Transfer && result.reply.retcode == 0) loadLiveStatus()
                                        else if (result is PaymentReply.Transfer) error = result.reply.retmsg ?: tr("转账操作返回错误 ({0})", result.reply.retcode)
                                        else if (result is PaymentReply.ServiceError) error = tr("服务返回错误：") + result.reason
                                        else error = tr("操作结果待确认，请刷新转账状态。")
                                    } finally {
                                        acting = false
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { confirmRefuse = true },
                            enabled = !acting && !loading,
                        ) { Text(tr("退还"), color = colors.destructive) }
                    }
                }
                TextButton(
                    onClick = { scope.launch { loadLiveStatus() } },
                    enabled = !acting && !loading && !needsSigningKey,
                ) { Text(if (current == null) tr("查询转账状态") else tr("刷新转账状态")) }
            }

            // —— 签名密钥配置（转账查询报 signing_key 相关错误时出现）
            if (needsSigningKey) {
                Spacer(Modifier.height(4.dp))
                HorizontalDivider(color = colors.separator)
                Text(tr("配置转账签名密钥（本机 Keystore）"), style = type.footnote.copy(fontWeight = FontWeight.Medium), color = colors.primaryText)
                androidx.compose.material3.OutlinedTextField(
                    value = signingKeyInput,
                    onValueChange = { signingKeyInput = it; error = null },
                    label = { Text(tr("32 位十六进制密钥")) },
                    singleLine = true,
                    isError = signingKeyInput.isNotEmpty() && !WcPaySignKey.valid(signingKeyInput),
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = {
                        if (!WcPaySignKey.valid(signingKeyInput)) {
                            error = tr("密钥格式无效：需要 32 位十六进制字符。")
                        } else if (WcPaySignKey.save(context, signingKeyInput)) {
                            needsSigningKey = false;
                            error = null;
                            scope.launch { loadLiveStatus() }
                        } else {
                            error = tr("密钥未能写入本机存储，请稍后重试。")
                        }
                    },
                    enabled = !acting && !loading,
                ) { Text(tr("保存密钥并查询")) }
            }
        }
    }

    if (confirmRefuse) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmRefuse = false },
            title = { Text(tr("退还转账？")) },
            text = { Text(tr("退还后资金将原路退回给对方。")) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRefuse = false
                        acting = true
                        reply = null
                        scope.launch {
                            try {
                                val result = paymentResult(
                                    caller,
                                    PaymentRequests.transferAction(target.threadID, target.messageID, packet, "refuse", WcPaySignKey.readOrInitialize(context)),
                                    target.key,
                                ) { PaymentReplies.transfer(it, target.key) }
                                if (result is PaymentReply.Transfer && result.reply.retcode == 0) {
                                    loadLiveStatus()
                                } else if (result is PaymentReply.Transfer) {
                                    error = result.reply.retmsg ?: tr("转账操作返回错误 ({0})", result.reply.retcode)
                                } else if (result is PaymentReply.ServiceError) {
                                    error = tr("服务返回错误：") + result.reason
                                } else {
                                    error = tr("操作结果待确认，请刷新转账状态。")
                                }
                            } finally {
                                acting = false
                            }
                        }
                    },
                ) { Text(tr("确认退还"), color = colors.destructive) }
            },
            dismissButton = { TextButton(onClick = { confirmRefuse = false }) { Text(tr("取消")) } },
        )
    }
}

/** 调用宿主并归一化失败：异常与畸形回执都映射为 [PaymentReply.ServiceError]。 */
private suspend fun paymentResult(
    caller: PaymentCaller,
    request: JSONObject,
    expectedKey: String?,
    parse: (JSONObject) -> PaymentReply,
): PaymentReply = try {
    parse(caller.call(request))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    PaymentReply.ServiceError("invalid_reply")
}

/** 详情回执提升已有封面（iOS `RedPacketReply.applyingReceipt`）。 */
internal fun applyReceipt(cover: RedPacketReply?, receipt: RedPacketReply): RedPacketReply? {
    if (cover == null) return null
    if (receipt.receiveStatus == 2) {
        return RedPacketReply(outcome = "opened", sender = cover.sender, senderID = cover.senderID, wishing = cover.wishing, status = cover.status, extraMessage = cover.extraMessage, receiveStatus = receipt.receiveStatus, hbStatus = cover.hbStatus, showDetail = cover.showDetail, canViewDetail = cover.canViewDetail, isSender = cover.isSender, headTitle = cover.headTitle, changeWording = cover.changeWording, amount = cover.amount, received = cover.received, total = cover.total, receivedAmount = cover.receivedAmount, totalAmount = cover.totalAmount, records = cover.records, page = cover.page)
    }
    if (receipt.receiveStatus != null && receipt.hbStatus != null && receipt.hbStatus in 4..6) {
        return RedPacketReply(outcome = "settled", sender = cover.sender, senderID = cover.senderID, wishing = cover.wishing, status = cover.status, extraMessage = cover.extraMessage, receiveStatus = receipt.receiveStatus, hbStatus = receipt.hbStatus, showDetail = cover.showDetail, canViewDetail = cover.canViewDetail, isSender = cover.isSender, headTitle = cover.headTitle, changeWording = cover.changeWording, amount = cover.amount, received = cover.received, total = cover.total, receivedAmount = cover.receivedAmount, totalAmount = cover.totalAmount, records = cover.records, page = cover.page)
    }
    return cover
}

/** 红包状态一句话（供外部展示）。 */
internal fun redPacketSummary(reply: RedPacketReply?): String? {
    if (reply == null) return null
    return redPacketOutcomeLabel(reply.outcome)
}

