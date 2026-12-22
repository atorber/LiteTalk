package dev.agentwechat.litetalk

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.login.LoginScreen
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.settings.AccountsScreen
import dev.agentwechat.litetalk.settings.AppPreferences
import dev.agentwechat.litetalk.settings.SettingsScreen
import dev.agentwechat.litetalk.workspace.DeveloperSelfCheck
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.SavedAccount
import dev.agentwechat.litetalk.workspace.WorkspaceShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Activity-level Picture-in-Picture hook shared with [WorkspaceShell]. */
internal object CallPipHost {
    @Volatile var shouldAutoEnterPip: () -> Boolean = { false }
    @Volatile var onPipModeChanged: (Boolean) -> Unit = {}
}

/** Activity-level App Switcher privacy (`FLAG_SECURE`) hook. */
internal object AppPrivacyHost {
    @Volatile var applySecureFlag: (Boolean) -> Unit = {}
}

/** 从系统分享面板（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）接收到的待发送内容。 */
internal data class PendingExternalShare(
    val text: String?,
    val uris: List<Uri>,
    val mimeType: String?,
)

/** 登录入口；有已保存账号时直接进入五栏 [WorkspaceShell]（原生的开发者自检已移到设置标签）。 */
class MainActivity : ComponentActivity() {
    private var pendingShareState by mutableStateOf<PendingExternalShare?>(null)
    private var pendingOpenThreadState by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyPrivacyFlag(AppPreferences(this).appSwitcherPrivacy())
        AppPrivacyHost.applySecureFlag = { enabled -> runOnUiThread { applyPrivacyFlag(enabled) } }
        consumeIncomingIntent(intent)
        enableEdgeToEdge()
        setContent {
            PyTheme {
                HomeScreen(
                    pendingShare = pendingShareState,
                    onClearPendingShare = { pendingShareState = null },
                    pendingOpenThreadId = pendingOpenThreadState,
                    onClearPendingOpenThread = { pendingOpenThreadState = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIncomingIntent(intent)
    }

    private fun consumeIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val threadId = intent.getStringExtra(EXTRA_OPEN_THREAD_ID)?.takeIf { it.isNotBlank() }
        if (threadId != null) {
            pendingOpenThreadState = threadId
            intent.removeExtra(EXTRA_OPEN_THREAD_ID)
        }
        val action = intent.action
        if (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) {
            val mime = intent.type
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
                ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }
            val uris = buildList<Uri> {
                if (action == Intent.ACTION_SEND) {
                    val single: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (single != null) add(single)
                } else {
                    val multiple: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                    }
                    if (multiple != null) addAll(multiple)
                }
            }
            if (text != null || uris.isNotEmpty()) {
                pendingShareState = PendingExternalShare(
                    text = text,
                    uris = uris,
                    mimeType = mime,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyPrivacyFlag(AppPreferences(this).appSwitcherPrivacy())
    }

    private fun applyPrivacyFlag(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (CallPipHost.shouldAutoEnterPip()) {
            enterCallPictureInPicture()
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        CallPipHost.onPipModeChanged(isInPictureInPictureMode)
    }

    internal fun enterCallPictureInPicture(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(9, 16))
                .build()
            enterPictureInPictureMode(params)
        }.getOrDefault(false)
    }
    companion object {
        const val EXTRA_OPEN_THREAD_ID = "dev.agentwechat.litetalk.EXTRA_OPEN_THREAD_ID"
    }
}

@Composable
private fun HomeScreen(
    pendingShare: PendingExternalShare? = null,
    onClearPendingShare: () -> Unit = {},
    pendingOpenThreadId: String? = null,
    onClearPendingOpenThread: () -> Unit = {},
) {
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
            pendingShare = pendingShare,
            onClearPendingShare = onClearPendingShare,
            pendingOpenThreadId = pendingOpenThreadId,
            onClearPendingOpenThread = onClearPendingOpenThread,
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
    val pillShape = RoundedCornerShape(percent = 50)
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = PyDim.pagePadding, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "小而美",
                style = type.largeTitle,
                color = colors.primaryText,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "已保存账号",
                style = type.footnote,
                color = colors.accent,
                maxLines = 1,
                modifier = Modifier
                    .clip(pillShape)
                    .background(colors.cardBackground)
                    .border(0.5.dp, colors.separator, pillShape)
                    .clickable(onClick = onOpenAccounts)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
            Text(
                text = "设置",
                style = type.footnote,
                color = colors.secondaryText,
                maxLines = 1,
                modifier = Modifier
                    .clip(pillShape)
                    .background(colors.cardBackground)
                    .border(0.5.dp, colors.separator, pillShape)
                    .clickable(onClick = onOpenSettings)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        Text(
            "扫码添加账号，使用与 iOS 共享的 Rust 协议核心。",
            style = type.subheadline,
            color = colors.secondaryText,
        )

        if (selected != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(PyDim.smallCorner))
                    .background(colors.accent.copy(alpha = 0.12f))
                    .border(0.5.dp, colors.accent.copy(alpha = 0.35f), RoundedCornerShape(PyDim.smallCorner))
                    .clickable(onClick = onBackToSaved)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = PyIcons.back,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "返回当前账号：${selected.account}",
                    style = type.subheadline,
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        LoginScreen(
            modifier = Modifier.fillMaxWidth(),
            onAccepted = onAccepted,
        )

        if (BuildConfig.DEBUG) {
            DeveloperSelfCheck(modifier = Modifier.fillMaxWidth(), initiallyExpanded = false)
        }

        Spacer(Modifier.height(4.dp))
        Text(
            "合规提示：这是第三方微信客户端，使用非官方协议，存在账号风险；不要公开发布。",
            style = type.caption,
            color = colors.tertiaryText,
            textAlign = TextAlign.Start,
        )
    }
}