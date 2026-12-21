package dev.agentwechat.litetalk.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.workspace.AccountLogoutJournal
import dev.agentwechat.litetalk.workspace.InboxController
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.SavedAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/** One pending destructive action, confirmed by the user before anything is written. */
private sealed interface AccountPrompt {
    val account: String

    /** [submit] true asks WeChat to end the session first; false only signs out here. */
    data class Logout(override val account: String, val submit: Boolean) : AccountPrompt

    data class Remove(override val account: String) : AccountPrompt
}

/**
 * 本机账号页（由设置页推入，或由登录落地页推入）。
 *
 * [onBack] 为 null 时不显示返回、不拦截系统返回键。
 * [controller] 是当前账号的前台连接（没有连接时为 null）：只有它在线时「退出登录」才能向微信
 * 提交退出；其余账号操作（刷新路由、诊断、仅本机断开、移除本机授权）不需要连接。
 * [onLoggedOut] 在当前账号退出或被移除后调用，让宿主结束工作区。
 * [onRouteRefreshed] 路由刷新成功后回调，宿主据此更新当前账号的路由，供下次连接使用。
 */
@Composable
internal fun AccountsScreen(
    onBack: (() -> Unit)? = null,
    onSelect: ((SavedAccount) -> Unit)? = null,
    modifier: Modifier = Modifier,
    controller: InboxController? = null,
    onLoggedOut: (() -> Unit)? = null,
    onRouteRefreshed: ((SavedAccount) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val preferences = rememberAppPreferences()
    var accounts by remember { mutableStateOf<List<SavedAccount>>(emptyList()) }
    var error by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var alias by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    // 每个账号最近一次操作的结果行（刷新路由 / 诊断 / 退出 / 移除），随账号列表重新读取而保留。
    var notes by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // 退出记录标题：有记录（已结算或未结算）的账号不会自动恢复，必须重新扫码确认授权。
    var journalTitles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var prompt by remember { mutableStateOf<AccountPrompt?>(null) }
    var logoutChoices by remember { mutableStateOf<String?>(null) }

    fun reread() {
        runCatching { RouteStore.accepted(context) }
            .onSuccess { list ->
                accounts = list
                error = false
                journalTitles = buildMap {
                    list.forEach { saved ->
                        runCatching { AccountLogoutJournal.open(context, saved.account).load()?.title }
                            .fold({ title -> title?.let { put(saved.account, it) } }, { put(saved.account, tr("本机退出记录无法读取。")) })
                    }
                }
            }
            .onFailure {
                accounts = emptyList()
                error = true
            }
        loaded = true
    }
    RefreshOnResume { reread() }
    if (onBack != null) BackHandler(onBack = onBack)

    /** 只有当前账号的前台连接可以提交退出或清除已记住的登录。 */
    fun liveFor(saved: SavedAccount): InboxController? =
        controller?.takeIf { it.account == saved.account && it.liveSession }

    fun perform(account: String, action: suspend () -> String) {
        busy = account
        scope.launch {
            try {
                notes = notes + (account to action())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                notes = notes + (account to (failure.message?.takeIf { it.isNotBlank() } ?: tr("操作未完成，请稍后重试。")))
            } finally {
                busy = null
                reread()
            }
        }
    }

    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("本机账号"), onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    tr("仅显示已在这台设备确认保存的账号。保存的授权是否仍可使用，需要连接时确认。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
            if (error) {
                item {
                    PyEmptyState(icon = PyIcons.warning, title = tr("暂时无法读取本机账号，请返回后重试。"))
                }
            } else if (!loaded) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(tr("正在读取本机账号…"), style = type.footnote, color = colors.secondaryText)
                    }
                }
            } else if (accounts.isEmpty()) {
                item {
                    PyEmptyState(icon = PyIcons.contacts, title = tr("尚未保存账号，请返回登录页面扫码添加。"))
                }
            } else {
                item {
                    PyGroupedCard {
                        accounts.forEachIndexed { index, saved ->
                            if (index > 0) PyRowDivider()
                            val title = remember(saved.account, revision) {
                                preferences.alias(saved.account).ifBlank { saved.account }
                            }
                            val isBusy = busy == saved.account
                            val live = liveFor(saved) != null
                            AccountRow(
                                saved = saved,
                                title = title,
                                journalTitle = journalTitles[saved.account],
                                note = notes[saved.account],
                                busy = isBusy,
                                live = live,
                                onEdit = {
                                    editing = saved.account
                                    alias = preferences.alias(saved.account)
                                },
                                onSelect = onSelect?.let { choose -> { choose(saved) } },
                                onRefreshRoute = {
                                    perform(saved.account) {
                                        val fresh = RustSession.refreshRoute(saved.profile)
                                            ?: return@perform tr("路由刷新未完成（当前网络不可用或路由无效），已保留原路由。")
                                        if (!RustSession.routesMatch(fresh, saved.vault)) {
                                            return@perform tr("刷新的路由与本机授权不匹配，已保留原路由。")
                                        }
                                        val updated = RouteStore.updateRoute(context, saved.account, fresh)
                                            ?: return@perform tr("路由已刷新，但本机授权记录无法更新。")
                                        onRouteRefreshed?.invoke(updated)
                                        tr("路由已刷新，下次连接使用新路由。")
                                    }
                                },
                                onDiagnose = {
                                    perform(saved.account) {
                                        val coverage = RustSession.routeCoverage(saved.profile)
                                        val probe = RustSession.probeRoutes(saved.profile)
                                        AccountOperations.diagnostics(coverage, AccountOperations.routeProbe(probe))
                                    }
                                },
                                onLogout = { if (live) logoutChoices = saved.account else prompt = AccountPrompt.Logout(saved.account, false) },
                                onRemove = { prompt = AccountPrompt.Remove(saved.account) },
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    tr("备注仅在这台设备显示，不会修改微信昵称。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            }
        }
    }

    val account = editing
    if (account != null) {
        PyDialog(
            onDismiss = { editing = null },
            title = tr("账号备注"),
            subtitle = account,
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { editing = null }) { Text(tr("取消")) }
                TextButton(
                    onClick = {
                        preferences.setAlias(account, alias)
                        revision++
                        editing = null
                    },
                ) { Text(tr("保存")) }
            },
        ) {
            OutlinedTextField(
                value = alias,
                onValueChange = { alias = it.take(40) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("本机备注")) },
                supportingText = { Text(tr("最多 40 字；留空恢复账号标识")) },
            )
        }
    }

    val choices = logoutChoices
    if (choices != null) {
        PyDialog(
            onDismiss = { logoutChoices = null },
            title = tr("退出登录"),
            subtitle = choices,
            size = PyDialogSize.Sm,
            actions = { TextButton(onClick = { logoutChoices = null }) { Text(tr("取消")) } },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    tr("向微信提交退出会让这台设备的登录在服务器上失效；仅断开本机则保留服务器上的登录状态，") +
                        tr("但这台设备都不会再自动恢复，需重新扫码确认授权。两种方式都会先写入本机退出记录。"),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
                TextButton(onClick = { logoutChoices = null; prompt = AccountPrompt.Logout(choices, true) }) {
                    Text(tr("向微信提交退出并断开本机"))
                }
                TextButton(onClick = { logoutChoices = null; prompt = AccountPrompt.Logout(choices, false) }) {
                    Text(tr("仅断开本机"))
                }
            }
        }
    }

    val pending = prompt
    if (pending != null) {
        val target = accounts.firstOrNull { it.account == pending.account }
        if (target != null) {
            val (title, body, confirm) = when (pending) {
                is AccountPrompt.Logout -> if (pending.submit) {
                    Triple(tr("向微信提交退出"), tr("将向微信提交退出请求并断开本机。退出结果会记录在这台设备上；之后需重新扫码才能再次使用。"), tr("提交退出"))
                } else {
                    Triple(tr("仅断开本机"), tr("此账号当前没有前台连接，只能在本机断开：微信服务器上的登录状态保持不变。之后需重新扫码确认授权才能再次使用。"), tr("断开本机"))
                }
                is AccountPrompt.Remove -> Triple(
                    tr("移除本机授权"),
                    tr("删除这台设备上的授权记录与退出记录，不会向微信提交退出。之后需重新扫码才能再次使用。"),
                    tr("移除"),
                )
            }
            PyDialog(
                onDismiss = { prompt = null },
                title = title,
                subtitle = target.account,
                size = PyDialogSize.Sm,
                actions = {
                    TextButton(onClick = { prompt = null }) { Text(tr("取消")) }
                    TextButton(
                        enabled = busy == null,
                        onClick = {
                            prompt = null
                            val submit = pending is AccountPrompt.Logout && pending.submit
                            val remove = pending is AccountPrompt.Remove
                            perform(target.account) {
                                val liveNow = liveFor(target)
                                when {
                                    remove -> {
                                        // 先尽力清除已记住的登录，再删路由；不向微信发任何请求。
                                        if (liveNow != null) runCatching { liveNow.featureCall(AccountOperations.forgetRequest()) }
                                        RouteStore.forget(context, target.account)
                                        AccountLogoutJournal.open(context, target.account).clearAfterReapproval()
                                        if (controller?.account == target.account) onLoggedOut?.invoke()
                                        tr("已移除本机授权。")
                                    }
                                    submit && liveNow != null -> {
                                        val journal = withContext(Dispatchers.IO) { AccountLogoutJournal.open(context, target.account) }
                                        // 先落盘意图再发请求：中途退出 App 也不会自动恢复。
                                        val intent = withContext(Dispatchers.IO) { journal.begin() }
                                        val receipt = try {
                                            AccountOperations.logoutReceipt(liveNow.logoutCall(AccountOperations.logoutRequest(target.account, intent.operation)))
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            null
                                        }
                                        val settled = withContext(Dispatchers.IO) { journal.settle(intent, receipt) }
                                        if (controller?.account == target.account) onLoggedOut?.invoke()
                                        settled?.title ?: tr("退出结果未记录，请返回后重试。")
                                    }
                                    else -> {
                                        // 仅本机断开：不向微信发请求；有连接时先清除已记住的登录。
                                        val journal = withContext(Dispatchers.IO) { AccountLogoutJournal.open(context, target.account) }
                                        val forgot = liveNow?.let { live -> runCatching { live.featureCall(AccountOperations.forgetRequest()) }.isSuccess }
                                        val record = withContext(Dispatchers.IO) { journal.signOutLocally(retained = forgot != true) }
                                        if (controller?.account == target.account) onLoggedOut?.invoke()
                                        record.title
                                    }
                                }
                            }
                        },
                    ) { Text(confirm) }
                },
            ) {
                Text(body, style = type.footnote, color = colors.secondaryText)
            }
        }
    }
}

@Composable
private fun AccountRow(
    saved: SavedAccount,
    title: String,
    journalTitle: String?,
    note: String?,
    busy: Boolean,
    live: Boolean,
    onEdit: () -> Unit,
    onSelect: (() -> Unit)?,
    onRefreshRoute: () -> Unit,
    onDiagnose: () -> Unit,
    onLogout: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PyAvatar(id = saved.account, label = title, size = 40.dp)
            Spacer(Modifier.width(PyDim.rowSpacing))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = type.body, color = colors.primaryText)
                if (title != saved.account) Text(saved.account, style = type.footnote, color = colors.secondaryText)
                Text(
                    journalTitle ?: if (live) tr("已保存本机授权，当前已连接") else tr("已保存本机授权"),
                    style = type.caption,
                    color = colors.secondaryText,
                )
            }
            if (busy) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PySecondaryButton(text = tr("编辑备注"), onClick = onEdit, enabled = !busy, modifier = Modifier.weight(1f))
            if (onSelect != null) {
                PyPrimaryButton(text = tr("使用此账号"), onClick = onSelect, enabled = !busy, modifier = Modifier.weight(1f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = onRefreshRoute, enabled = !busy, modifier = Modifier.weight(1f)) { Text(tr("刷新路由")) }
            TextButton(onClick = onDiagnose, enabled = !busy, modifier = Modifier.weight(1f)) { Text(tr("诊断")) }
            TextButton(onClick = onLogout, enabled = !busy, modifier = Modifier.weight(1f)) { Text(tr("退出登录")) }
            TextButton(onClick = onRemove, enabled = !busy, modifier = Modifier.weight(1f)) { Text(tr("移除")) }
        }
        if (note != null) {
            Text(note, style = type.footnote, color = colors.secondaryText)
        }
    }
}
