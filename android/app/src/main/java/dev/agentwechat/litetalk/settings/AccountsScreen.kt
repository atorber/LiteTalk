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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.SavedAccount

/**
 * 本机账号页（由设置页推入，或由登录落地页推入）。
 * [onBack] 为 null 时不显示返回、不拦截系统返回键。
 */
@Composable
internal fun AccountsScreen(
    onBack: (() -> Unit)? = null,
    onSelect: ((SavedAccount) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val preferences = rememberAppPreferences()
    var accounts by remember { mutableStateOf<List<SavedAccount>>(emptyList()) }
    var error by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var alias by rememberSaveable { mutableStateOf("") }
    var revision by remember { mutableStateOf(0) }
    RefreshOnResume {
        runCatching { RouteStore.accepted(context) }
            .onSuccess {
                accounts = it
                error = false
            }
            .onFailure {
                accounts = emptyList()
                error = true
            }
        loaded = true
    }
    if (onBack != null) BackHandler(onBack = onBack)

    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "本机账号", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    "仅显示已在这台设备确认保存的账号。保存的授权是否仍可使用，需要连接时确认。",
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
            if (error) {
                item {
                    PyEmptyState(icon = PyIcons.warning, title = "暂时无法读取本机账号，请返回后重试。")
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
                        Text("正在读取本机账号…", style = type.footnote, color = colors.secondaryText)
                    }
                }
            } else if (accounts.isEmpty()) {
                item {
                    PyEmptyState(icon = PyIcons.contacts, title = "尚未保存账号，请返回登录页面扫码添加。")
                }
            } else {
                item {
                    PyGroupedCard {
                        accounts.forEachIndexed { index, saved ->
                            if (index > 0) PyRowDivider()
                            val title = remember(saved.account, revision) {
                                preferences.alias(saved.account).ifBlank { saved.account }
                            }
                            AccountRow(
                                saved = saved,
                                title = title,
                                onEdit = {
                                    editing = saved.account
                                    alias = preferences.alias(saved.account)
                                },
                                onSelect = onSelect?.let { choose -> { choose(saved) } },
                            )
                        }
                    }
                }
            }
            item {
                Text(
                    "备注仅在这台设备显示，不会修改微信昵称。",
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            }
        }
    }

    val account = editing
    if (account != null) {
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("账号备注") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(account)
                    OutlinedTextField(
                        value = alias,
                        onValueChange = { alias = it.take(40) },
                        singleLine = true,
                        label = { Text("本机备注") },
                        supportingText = { Text("最多 40 字；留空恢复账号标识") },
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        preferences.setAlias(account, alias)
                        revision++
                        editing = null
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun AccountRow(
    saved: SavedAccount,
    title: String,
    onEdit: () -> Unit,
    onSelect: (() -> Unit)?,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PyAvatar(id = saved.account, size = 36.dp)
            Spacer(Modifier.width(PyDim.rowSpacing))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = type.body, color = colors.primaryText)
                if (title != saved.account) Text(saved.account, style = type.footnote, color = colors.secondaryText)
                Text("已保存本机授权", style = type.caption, color = colors.secondaryText)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PySecondaryButton(text = "编辑备注", onClick = onEdit, modifier = Modifier.weight(1f))
            if (onSelect != null) {
                PyPrimaryButton(text = "使用此账号", onClick = onSelect, modifier = Modifier.weight(1f))
            }
        }
    }
}
