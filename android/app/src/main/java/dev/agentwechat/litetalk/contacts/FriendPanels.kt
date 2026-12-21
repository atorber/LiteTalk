package dev.agentwechat.litetalk.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 「添加朋友」面板：discover_friend 搜索 + 选中候选 → 填验证消息发送 send_friend_request。
 * 台账（FriendRequestLedger）负责同目标防重与提交记录；面板只做一次提交，不自动重试。
 */
@Composable
internal fun FriendAddPanel(
    account: String,
    ledger: FriendRequestLedger,
    call: suspend (JSONObject) -> JSONObject,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    initialQuery: String = "",
) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(initialQuery) }
    var searching by remember { mutableStateOf(false) }
    var discovery by remember { mutableStateOf<FriendDiscovery?>(null) }
    var notFound by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<FriendDiscoveryCandidate?>(null) }
    var submitGreeting by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var submitOutcome by remember { mutableStateOf<String?>(null) }
    var busyNote by remember { mutableStateOf<String?>(null) }
    val colors = PyTheme.colors
    val type = PyTheme.type

    LaunchedEffect(selected?.peer) {
        if (selected != null) {
            submitGreeting = tr("你好，请求添加你为朋友")
            submitOutcome = null
            busyNote = null
        }
    }

    fun doSearch() {
        val input = query.trim()
        if (input.isEmpty() || !FriendRequests.validQuery(input) || searching) return
        selected = null
        notFound = null
        discovery = null
        searching = true
        scope.launch {
            try {
                val reply = call(FriendRequests.discover(input))
                discovery = FriendRequests.parseDiscovery(reply)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                notFound = input
            } finally {
                searching = false
            }
        }
    }

    // 扫码结果带入的微信号：进入面板即搜索一次（对齐 iOS 扫码结果里的「查看详细资料」）。
    LaunchedEffect(initialQuery) {
        if (initialQuery.isNotBlank()) doSearch()
    }

    fun submitRequest(candidate: FriendDiscoveryCandidate, greeting: String) {
        if (submitting || submitOutcome != null) return
        if (candidate.reference.isNullOrBlank()) return
        if (FriendRequests.greetingProblem(greeting) != null) return
        if (ledger.blocked(candidate.peer)) {
            busyNote = tr("这个账号已有待确认的申请记录，不能重复发起。")
            return
        }
        val operation = FriendRequests.newOperation()
        val record = FriendRequestRecord(
            operation = operation,
            peer = candidate.peer,
            submittedAt = System.currentTimeMillis() / 1000,
            outcome = FriendRequestOutcome.SUBMITTING.wire,
            nickname = candidate.displayName,
            greeting = greeting.take(200),
        )
        if (!ledger.begin(record)) {
            busyNote = tr("无法记录本次申请，已停止提交。")
            return
        }
        submitting = true
        busyNote = null
        scope.launch {
            var outcome = FriendRequestOutcome.NEEDS_REVIEW
            try {
                val reply = call(
                    FriendRequests.sendFriendRequest(
                        account = account,
                        peer = candidate.peer,
                        reference = candidate.reference ?: "",
                        operation = operation,
                        greeting = greeting,
                    )
                )
                outcome = FriendRequests.parseOutcome(reply)?.outcome ?: FriendRequestOutcome.NEEDS_REVIEW
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                outcome = FriendRequestOutcome.NEEDS_REVIEW
            } finally {
                ledger.finish(operation, outcome)
                submitting = false
            }
            submitOutcome = outcome.title
        }
    }

    BackHandler(onBack = { if (selected != null) selected = null else onClose() })
    Column(modifier.fillMaxSize()) {
        if (selected == null) {
            PyInlineTopBar(title = tr("添加朋友"), onBack = onClose)
            PySearchField(
                value = query,
                onValueChange = { if (it.length <= 512) query = it },
                placeholder = tr("微信号 / 手机号"),
                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                onSubmit = ::doSearch,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PyDim.pagePadding)
            ) {
                if (searching) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.width(18.dp))
                        Text(tr("正在查找账号…"), style = type.footnote, color = colors.secondaryText)
                    }
                }
                notFound?.let { Text(tr("未找到：") + it + tr("，请检查微信号或手机号。"), style = type.footnote, color = colors.secondaryText) }
                discovery?.let { found ->
                    val items = found.candidates
                    Text(tr("查找结果（") + items.size + "）", style = type.caption, color = colors.secondaryText, modifier = Modifier.padding(vertical = 8.dp))
                    PyGroupedCard {
                        items.forEachIndexed { index, item ->
                            if (index > 0) PyRowDivider()
                            FriendCandidateRow(candidate = item, onClick = { if (item.canRequest || ledger.blocked(item.peer)) selected = item })
                        }
                    }
                }
                if (!searching && discovery == null && notFound == null) {
                    PyEmptyState(
                        icon = PyIcons.contacts,
                        title = tr("输入微信号或手机号查找"),
                        description = tr("只搜索本账号可见的公开信息。"),
                    )
                }
                Spacer(Modifier.padding(top = 16.dp))
            }
        } else {
            FriendCandidateProfile(
                candidate = selected!!,
                greeting = submitGreeting,
                onGreetingChange = { submitGreeting = it },
                submitting = submitting,
                outcomeText = submitOutcome,
                note = busyNote,
                blocked = ledger.blocked(selected!!.peer),
                onSend = { submitRequest(selected!!, it) },
                onBack = { selected = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun FriendCandidateRow(candidate: FriendDiscoveryCandidate, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = candidate.peer, label = candidate.displayName, size = 44.dp)
        Column(Modifier.weight(1f)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = candidate.displayName,
                    style = type.body.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (candidate.isOpenIM) {
                    Text(tr("企业微信"), style = type.caption2, color = colors.accent, maxLines = 1)
                }
            }
            val sub = candidate.signature ?: candidate.region ?: candidate.alias ?: candidate.peer
            Text(sub, style = type.caption, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            text = if (candidate.canRequest) tr("可申请") else tr("暂不支持"),
            style = type.caption,
            color = if (candidate.canRequest) colors.accent else colors.secondaryText,
        )
    }
}

/** 搜索结果「详细资料」+ 验证消息发送（iOS FriendSearchResultProfileView + SendFriendVerifyView 的简化版）。 */
@Composable
private fun FriendCandidateProfile(
    candidate: FriendDiscoveryCandidate,
    greeting: String,
    onGreetingChange: (String) -> Unit,
    submitting: Boolean,
    outcomeText: String?,
    note: String?,
    blocked: Boolean,
    onSend: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("详细资料"), onBack = onBack)
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
        ) {
        PyGroupedCard {
            Column(Modifier.padding(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    PyAvatar(id = candidate.peer, label = candidate.displayName, size = 60.dp)
                    Column {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(candidate.displayName, style = type.headline, color = colors.primaryText)
                            if (candidate.isOpenIM) {
                                Text(tr("企业微信"), style = type.caption2, color = colors.accent)
                            }
                        }
                        candidate.alias?.let { Text(tr("微信号：") + it, style = type.footnote, color = colors.secondaryText) }
                        candidate.region?.let { Text(tr("地区：") + it, style = type.footnote, color = colors.secondaryText) }
                    }
                }
                Spacer(Modifier.padding(top = 8.dp))
                candidate.signature?.let {
                    Text(tr("个性签名：") + it, style = type.footnote, color = colors.secondaryText)
                }
                candidate.verifyInfo?.let {
                    Text(tr("认证信息：") + it, style = type.footnote, color = colors.secondaryText)
                }
                Text(tr("来源：") + candidate.sourceDescription, style = type.footnote, color = colors.secondaryText)
            }
        }
        Spacer(Modifier.padding(top = 12.dp))
        note?.let { Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(vertical = 4.dp)) }
        if (outcomeText == null) {
            val greetingProblem = FriendRequests.greetingProblem(greeting)
            if (blocked) {
                Text(tr("该账号已有待确认的申请记录，请等待结果确认后再试。"), style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 8.dp))
            } else if (candidate.reference.isNullOrBlank()) {
                Text(tr("对方隐私设置暂不支持当前方式添加。"), style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 8.dp))
            } else {
                OutlinedTextField(
                    value = greeting,
                    onValueChange = onGreetingChange,
                    label = { Text(tr("验证消息")) },
                    minLines = 3,
                    enabled = !submitting,
                    isError = greetingProblem != null,
                    supportingText = { greetingProblem?.let { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.padding(top = 8.dp))
                PyPrimaryButton(
                    text = if (submitting) tr("正在发送…") else tr("发送申请"),
                    onClick = { onSend(greeting) },
                    enabled = !submitting && greetingProblem == null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            Text(outcomeText, style = type.body, color = colors.primaryText, modifier = Modifier.padding(vertical = 8.dp))
            PySecondaryButton(text = tr("完成"), onClick = onBack, modifier = Modifier.fillMaxWidth())
        }
        }
    }
}

/** 候选来源描述（与 iOS sourceDescription 的场景文案一致，简单版）。 */
internal val FriendDiscoveryCandidate.sourceDescription: String
    get() = when (scene) {
        15 -> tr("通过搜索手机号")
        1 -> tr("通过搜索 QQ 号")
        17 -> tr("通过名片分享")
        else -> tr("通过搜索微信号")
    }
