package dev.agentwechat.litetalk.privatechat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.util.Base64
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
import java.util.UUID

/**
 * End-to-end encrypted Private Chat screen (interoperable with iOS `PrivateConversationUI`).
 * - Pairing card (`XME1:...`) export/import & SHA-256 fingerprint verification
 * - `.xmepriv` HPKE envelope sealing/opening & biometric-guarded local wipe
 */
@Composable
internal fun PrivateChatScreen(
    account: String,
    peer: String,
    peerTitle: String,
    onSendPlainTextEnvelope: ((String) -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val type = PyTheme.type

    var state by remember(account, peer) { mutableStateOf(PrivateMessageVault.loadOrCreatePeer(context, account, peer)) }
    var messages by remember(account, peer) { mutableStateOf(PrivateMessageVault.loadMessages(context, account, peer)) }
    var remoteCardInput by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf("") }
    var decryptInput by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var showDestroyConfirm by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    val pair = remember(state) { state.pair() }

    fun triggerLocalWipe() {
        val executeWipe = {
            PrivateMessageVault.destroyPeer(context, account, peer)
            state = PrivateMessageVault.loadOrCreatePeer(context, account, peer)
            messages = emptyList()
            showDestroyConfirm = false
            notice = "已销毁本机私密配对与全部私密聊天记录（不影响对方设备）。"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val canAuth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bm = context.getSystemService(BiometricManager::class.java)
                bm?.canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                ) == BiometricManager.BIOMETRIC_SUCCESS
            } else {
                false
            }
            if (canAuth && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val prompt = BiometricPrompt.Builder(context)
                    .setTitle("确认销毁本机私密会话")
                    .setSubtitle("清除与 $peerTitle 的本地配对密钥与消息")
                    .setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                    )
                    .build()
                prompt.authenticate(
                    CancellationSignal(),
                    context.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            executeWipe()
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            notice = "已取消销毁：$errString"
                            showDestroyConfirm = false
                        }
                    },
                )
                return
            }
        }
        executeWipe()
    }

    if (showDestroyConfirm) {
        PyDialog(
            title = "销毁本机私密会话",
            onDismiss = { showDestroyConfirm = false },
            size = PyDialogSize.Sm,
            actions = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PyPrimaryButton("确认销毁本机数据", onClick = { triggerLocalWipe() }, modifier = Modifier.fillMaxWidth())
                    PySecondaryButton("取消", onClick = { showDestroyConfirm = false }, modifier = Modifier.fillMaxWidth())
                }
            },
        ) {
            Text(
                "此操作会立即清除这台设备上与「$peerTitle」的私密配对密钥与所有本机密文记录，不会删除对方设备上的副本。",
                style = type.subheadline,
                color = colors.secondaryText,
            )
        }
    }

    Column(modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = "私密会话 · $peerTitle",
            subtitle = if (pair != null) "端到端已配对 (P-256 HPKE)" else "待配对",
            onBack = onBack,
        )
        PyRowDivider()
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PySectionHeader("本机配对卡（可发送给对方 iOS / Android 小而美）")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val cardText = remember(state.localCard) { state.localCard.serialized() }
                        SelectionContainer {
                            Text(cardText, style = type.caption, color = colors.secondaryText, maxLines = 3)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            PyPrimaryButton(
                                text = "复制我的配对卡",
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("xme1", cardText))
                                    notice = "已复制配对卡"
                                },
                                modifier = Modifier.weight(1f),
                            )
                            if (onSendPlainTextEnvelope != null) {
                                PySecondaryButton(
                                    text = "发到聊天",
                                    onClick = {
                                        onSendPlainTextEnvelope(cardText)
                                        notice = "已将配对卡投递至当前会话"
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            item {
                PySectionHeader("导入对方配对卡")
                PyGroupedCard {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (pair != null) {
                            Text("安全指纹（请与对方核对一致）：", style = type.footnote, color = colors.secondaryText)
                            SelectionContainer {
                                Text(pair.fingerprint, style = type.headline, color = colors.accent)
                            }
                        }
                        OutlinedTextField(
                            value = remoteCardInput,
                            onValueChange = { remoteCardInput = it },
                            label = { Text("粘贴对方 XME1:... 配对卡") },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 3,
                        )
                        PyPrimaryButton(
                            text = if (pair == null) "验证并完成配对" else "更新对方配对卡",
                            enabled = remoteCardInput.isNotBlank(),
                            onClick = {
                                runCatching {
                                    val parsed = PrivateMessageCodec.Card.parse(remoteCardInput, fromPeer = peer, toAccount = account)
                                    val updated = state.copy(remoteCard = parsed, enabled = true)
                                    PrivateMessageVault.savePeer(context, account, peer, updated)
                                    state = updated
                                    remoteCardInput = ""
                                    notice = "配对成功，请与对方核对安全指纹。"
                                }.onFailure { notice = it.message ?: "配对卡校验失败" }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            if (pair != null) {
                item {
                    PySectionHeader("加密发送与密文解包")
                    PyGroupedCard {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                label = { Text("输入私密消息") },
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 4,
                            )
                            PyPrimaryButton(
                                text = "加密并封包 (.xmepriv)",
                                enabled = draft.isNotBlank(),
                                onClick = {
                                    runCatching {
                                        val msgId = UUID.randomUUID()
                                        val envelope = PrivateMessageCodec.seal(
                                            content = PrivateMessageCodec.Content(
                                                kind = PrivateMessageCodec.Kind.TEXT,
                                                name = "message.txt",
                                                bytes = draft.toByteArray(Charsets.UTF_8),
                                            ),
                                            id = msgId,
                                            pair = pair,
                                            localPrivateKey = state.privateKey(),
                                        )
                                        val transportText = "XMEPRIV:${PrivateMessageCodec.filename(msgId)}:" +
                                            Base64.encodeToString(envelope, Base64.NO_WRAP)
                                        messages = PrivateMessageVault.appendMessage(context, account, peer, outgoing = true, text = draft, id = msgId.toString())
                                        onSendPlainTextEnvelope?.invoke(transportText)
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        cm?.setPrimaryClip(ClipData.newPlainText("xmepriv", transportText))
                                        draft = ""
                                        notice = "已加密封包并复制（若已接通会话已同步发出）"
                                    }.onFailure { notice = it.message ?: "加密失败" }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            PyRowDivider()
                            OutlinedTextField(
                                value = decryptInput,
                                onValueChange = { decryptInput = it },
                                label = { Text("粘贴收到的 XMEPRIV:... 密文解包") },
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = 3,
                            )
                            PySecondaryButton(
                                text = "解密入站密文",
                                enabled = decryptInput.isNotBlank(),
                                onClick = {
                                    runCatching {
                                        val parts = decryptInput.trim().split(":", limit = 3)
                                        require(parts.size == 3 && parts[0] == "XMEPRIV") { "格式无效" }
                                        val id = PrivateMessageCodec.idForFilename(parts[1]) ?: error("文件名无效")
                                        val envBytes = Base64.decode(parts[2], Base64.DEFAULT)
                                        val opened = PrivateMessageCodec.open(
                                            data = envBytes,
                                            id = id,
                                            pair = pair,
                                            localPrivateKey = state.privateKey(),
                                            outgoing = false,
                                        )
                                        val text = String(opened.bytes, Charsets.UTF_8)
                                        messages = PrivateMessageVault.appendMessage(context, account, peer, outgoing = false, text = text, id = id.toString())
                                        decryptInput = ""
                                        notice = "解密成功并已密封存入本机私密库"
                                    }.onFailure { notice = it.message ?: "解密失败" }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            notice?.let { msg ->
                item { Text(msg, style = type.footnote, color = colors.accent) }
            }

            if (messages.isNotEmpty()) {
                item { PySectionHeader("本机密封私密记录（${messages.size}）") }
                items(messages, key = { it.id }) { msg ->
                    Box(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .align(if (msg.outgoing) Alignment.CenterEnd else Alignment.CenterStart)
                                .widthIn(max = 280.dp)
                                .clip(RoundedCornerShape(PyDim.bubbleCorner))
                                .background(if (msg.outgoing) colors.outgoingBubble else colors.incomingBubble)
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = msg.text,
                                style = type.body,
                                color = if (msg.outgoing) colors.onOutgoingBubble else colors.onIncomingBubble,
                            )
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(8.dp))
                PySecondaryButton(
                    text = "生物识别验证并销毁本机私密会话",
                    onClick = { showDestroyConfirm = true },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
