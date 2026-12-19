package dev.agentwechat.litetalk

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.login.LoginScreen
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.settings.AccountsScreen
import dev.agentwechat.litetalk.settings.SettingsScreen
import dev.agentwechat.litetalk.workspace.DeveloperSelfCheck
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.SavedAccount
import dev.agentwechat.litetalk.workspace.WorkspaceShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 登录入口；有已保存账号时直接进入五栏 [WorkspaceShell]（原生的开发者自检已移到设置标签）。 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PyTheme {
                HomeScreen()
            }
        }
    }
}

@Composable
private fun HomeScreen() {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var selected by remember { mutableStateOf<SavedAccount?>(null) }
    var chooser by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var accounts by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        selected = withContext(Dispatchers.IO) { RouteStore.accepted(context).firstOrNull() }
    }

    val current = selected
    if (current != null && !chooser && !settings && !accounts) {
        // 壳层自带 Scaffold / 系统栏处理，这里不再套一层 Scaffold 的 insets。
        WorkspaceShell(
            saved = current,
            modifier = Modifier.fillMaxSize(),
            onSwitchAccount = { chooser = true },
        )
        return
    }

    Scaffold { insets ->
        val modifier = Modifier.fillMaxSize().padding(insets)
        if (settings) {
            SettingsScreen(
                onBack = { settings = false },
                modifier = modifier,
                onSelectAccount = { selected = it; settings = false; chooser = false },
            )
            return@Scaffold
        }
        if (accounts) {
            AccountsScreen(
                onBack = { accounts = false },
                onSelect = {
                    selected = it; accounts = false; chooser = false
                },
                modifier = modifier,
            )
            return@Scaffold
        }
        LoginLanding(
            selected = selected,
            modifier = modifier,
            onOpenAccounts = { accounts = true },
            onOpenSettings = { settings = true },
            onBackToSaved = { chooser = false },
            onAccepted = { account ->
                scope.launch {
                    selected = withContext(Dispatchers.IO) {
                        RouteStore.accepted(context).firstOrNull { it.account == account }
                    }
                    if (selected != null) chooser = false
                }
            },
        )
    }
}

@Composable
private fun LoginLanding(
    selected: SavedAccount?,
    onOpenAccounts: () -> Unit,
    onOpenSettings: () -> Unit,
    onBackToSaved: () -> Unit,
    onAccepted: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = PyDim.pagePadding, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("小而美 · Android", style = type.largeTitle, color = colors.primaryText)
        PySecondaryButton(
            text = "选择已保存账号",
            onClick = onOpenAccounts,
            modifier = Modifier.fillMaxWidth(),
        )
        PySecondaryButton(
            text = "设置",
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "扫码添加账号，使用与 iOS 共享的 Rust 协议核心。",
            style = type.body,
            color = colors.secondaryText,
        )

        if (selected != null) {
            PySecondaryButton(
                text = "返回已保存账号：${selected.account}",
                onClick = onBackToSaved,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        LoginScreen(
            modifier = Modifier.fillMaxWidth(),
            onAccepted = onAccepted,
        )

        // 开发者自检（原生层自检入口）：登录页底部默认展开，设置标签底部默认折叠。
        DeveloperSelfCheck(modifier = Modifier.fillMaxWidth(), initiallyExpanded = true)

        Spacer(Modifier.height(8.dp))
        Text(
            "合规提示：这是第三方微信客户端，使用非官方协议，存在账号风险；不要公开发布。",
            style = type.footnote,
            color = colors.secondaryText,
            textAlign = TextAlign.Start,
        )
    }
}