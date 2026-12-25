package dev.agentwechat.litetalk.services

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.ContactCategory
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * iOS CareQuickCallSheet 的 Android 版：常用家人名单、编辑删除与通讯录选择。
 *
 * Rust mobile_features 里没有语音/视频通话契约，Android 入口也没有通话控制器参数，
 * 所以不伪造拨号：按“关怀一键通话”的 iOS 交互保留按钮，点击时如实提示尚未接入。
 */
@Composable
internal fun CareQuickCallPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onStartCall: ((peerId: String, peerName: String, video: Boolean) -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val context = LocalContext.current.applicationContext
    val store = remember(context, account) { ServicesLocalStore(context, account) }
    var peers by remember(account) { mutableStateOf(CareQuickCallRules.normalizePeers(store.carePeers())) }
    var editing by remember(account) { mutableStateOf(false) }
    var showPicker by remember(account) { mutableStateOf(false) }
    var search by remember(account) { mutableStateOf("") }
    var alertMessage by remember(account) { mutableStateOf<String?>(null) }
    var directoryContacts by remember(account) { mutableStateOf<List<CareContact>>(emptyList()) }
    var directoryLoaded by remember(account) { mutableStateOf(false) }
    var directoryReload by remember(account) { mutableStateOf(0) }

    val directory = remember(context, account) {
        if (account.isBlank()) null
        else runCatching { ContactDirectoryStore(context, account) }.getOrNull()
    }
    DisposableEffect(directory) {
        onDispose { directory?.close() }
    }
    LaunchedEffect(directory, directoryReload) {
        val storeHandle = directory
        if (storeHandle == null) {
            directoryContacts = emptyList()
            directoryLoaded = true
            return@LaunchedEffect
        }
        directoryLoaded = false
        try {
            val rows = withContext(Dispatchers.IO) { storeHandle.snapshot().rows }
            directoryContacts = rows
                .filter { it.category == ContactCategory.DIRECT }
                .map { CareContact(it.id, it.title) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            directoryContacts = emptyList()
        } finally {
            directoryLoaded = true
        }
    }

    val displayNameFor: (String) -> String = { username ->
        directoryContacts.firstOrNull { it.username == username }?.displayName
            ?.takeIf { it.isNotBlank() } ?: username
    }
    val pickerCandidates = CareQuickCallRules.filterCandidates(directoryContacts, peers, search)
    val openPicker: () -> Unit = {
        directoryReload += 1
        showPicker = true
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("关怀一键通话"),
            onBack = onBack,
            actions = {
                if (peers.isNotEmpty()) {
                    ServicesTextAction(
                        text = if (editing) tr("完成") else tr("管理"),
                        onClick = { editing = !editing },
                    )
                }
                PyIconButton(
                    label = tr("添加联系人"),
                    onClick = openPicker,
                    icon = PyIcons.add,
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = tr("常用家人快捷通话"),
                    style = PyTheme.type.headline.copy(fontWeight = FontWeight.Bold),
                    color = colors.primaryText,
                )
                Text(
                    text = tr("点击下方大按钮即可直接向家人发起语音或视频通话"),
                    style = PyTheme.type.subheadline,
                    color = colors.secondaryText,
                )
            }
            ServicesHint(
                tr("当前 Android 版本尚未接入语音与视频通话，可先在这里管理常用联系人。"),
            )
            if (peers.isEmpty()) {
                EmptyCareQuickCallCard(onAdd = openPicker)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    peers.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            pair.forEach { peer ->
                                CarePeerCard(
                                    peer = peer,
                                    displayName = displayNameFor(peer),
                                    editing = editing,
                                    onVoice = {
                                        if (onStartCall != null && account.isNotBlank()) {
                                            onStartCall(peer, displayNameFor(peer), false)
                                        } else {
                                            alertMessage = careCallUnavailableMessage(
                                                account = account,
                                                displayName = displayNameFor(peer),
                                                video = false,
                                            )
                                        }
                                    },
                                    onVideo = {
                                        if (onStartCall != null && account.isNotBlank()) {
                                            onStartCall(peer, displayNameFor(peer), true)
                                        } else {
                                            alertMessage = careCallUnavailableMessage(
                                                account = account,
                                                displayName = displayNameFor(peer),
                                                video = true,
                                            )
                                        }
                                    },
                                    onRemove = {
                                        val updated = CareQuickCallRules.removePeer(peers, peer)
                                        peers = updated
                                        store.saveCarePeers(updated)
                                        if (updated.isEmpty()) editing = false
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    if (showPicker) {
        CareContactPickerDialog(
            candidates = pickerCandidates,
            loading = !directoryLoaded,
            search = search,
            onSearchChange = { search = it },
            onSelect = { contact ->
                val updated = CareQuickCallRules.addPeer(peers, contact.username)
                peers = updated
                store.saveCarePeers(updated)
                showPicker = false
                search = ""
            },
            onDismiss = {
                showPicker = false
                search = ""
            },
        )
    }

    alertMessage?.let { message ->
        PyDialog(
            onDismiss = { alertMessage = null },
            title = tr("无法发起通话"),
            showClose = false,
            size = PyDialogSize.Sm,
            actions = {
                PyPrimaryButton(
                    text = tr("知道了"),
                    onClick = { alertMessage = null },
                )
            },
        ) {
            Text(
                text = message,
                style = PyTheme.type.body,
                color = colors.primaryText,
            )
        }
    }
}

private fun careCallUnavailableMessage(account: String, displayName: String, video: Boolean): String {
    if (!CareQuickCallRules.canStartCall(account)) {
        return tr("请先连接微信账号后再发起通话。")
    }
    return if (video) {
        tr("当前 Android 版本尚未接入通话控制器，暂无法向「{0}」发起视频通话。", displayName)
    } else {
        tr("当前 Android 版本尚未接入通话控制器，暂无法向「{0}」发起语音通话。", displayName)
    }
}

@Composable
private fun EmptyCareQuickCallCard(onAdd: () -> Unit) {
    val colors = PyTheme.colors
    PyGroupedCard {
        Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                imageVector = PyIcons.person,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(54.dp),
            )
            Text(
                text = tr("暂未添加常用联系人"),
                style = PyTheme.type.headline.copy(fontWeight = FontWeight.Bold),
                color = colors.primaryText,
                textAlign = TextAlign.Center,
            )
            Text(
                text = tr("可从通讯录添加家人或常用联系人，开启大字高对比度一键呼叫。"),
                style = PyTheme.type.body,
                color = colors.secondaryText,
                textAlign = TextAlign.Center,
            )
            PyPrimaryButton(
                text = tr("从通讯录添加家人"),
                onClick = onAdd,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CarePeerCard(
    peer: String,
    displayName: String,
    editing: Boolean,
    onVoice: () -> Unit,
    onVideo: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(colors.cardBackground)
            .border(1.dp, colors.separator, shape)
            .padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(78.dp)) {
            PyAvatar(id = peer, size = 78.dp, label = displayName)
            if (editing) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onRemove),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(colors.destructive),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = PyIcons.close,
                            contentDescription = tr("移除联系人"),
                            tint = colors.tokenWhite,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = displayName,
            style = PyTheme.type.headline.copy(fontWeight = FontWeight.Bold),
            color = colors.primaryText,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.heightIn(min = 44.dp),
        )
        Spacer(Modifier.height(8.dp))
        CareCallButton(
            text = tr("语音通话"),
            icon = PyIcons.call,
            tint = colors.tintTeal,
            enabled = !editing,
            onClick = onVoice,
        )
        Spacer(Modifier.height(8.dp))
        CareCallButton(
            text = tr("视频通话"),
            icon = PyIcons.video,
            tint = colors.tintBlue,
            enabled = !editing,
            onClick = onVideo,
        )
    }
}

@Composable
private fun CareCallButton(
    text: String,
    icon: ImageVector,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val contentColor = if (tint.luminance() > 0.45f) Color(0xFF111111) else colors.tokenWhite
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = tint,
            contentColor = contentColor,
            disabledContainerColor = tint.copy(alpha = 0.32f),
            disabledContentColor = contentColor.copy(alpha = 0.6f),
        ),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(text = text, style = PyTheme.type.headline, maxLines = 1)
        }
    }
}

@Composable
private fun CareContactPickerDialog(
    candidates: List<CareContact>,
    loading: Boolean,
    search: String,
    onSearchChange: (String) -> Unit,
    onSelect: (CareContact) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    PyDialog(
        onDismiss = onDismiss,
        title = tr("添加常用联系人"),
        showClose = false,
        size = PyDialogSize.Lg,
        actions = {
            PySecondaryButton(text = tr("取消"), onClick = onDismiss)
        },
    ) {
        PySearchField(
            value = search,
            onValueChange = onSearchChange,
            placeholder = tr("搜索家人或好友"),
        )
        Spacer(Modifier.height(10.dp))
        when {
            loading -> ServicesLoading(tr("正在读取通讯录…"))
            candidates.isEmpty() -> PyEmptyState(
                icon = PyIcons.person,
                title = tr("没有可选联系人"),
                description = tr("请先同步通讯录，或所有合适联系人均已添加。"),
            )
            else -> Column(Modifier.fillMaxWidth()) {
                candidates.forEachIndexed { index, contact ->
                    CareContactCandidateRow(
                        contact = contact,
                        onClick = { onSelect(contact) },
                    )
                    if (index < candidates.lastIndex) {
                        PyRowDivider(Modifier.padding(horizontal = 4.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun CareContactCandidateRow(
    contact: CareContact,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = contact.username, size = 42.dp, label = contact.displayName)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.displayName,
                style = PyTheme.type.headline,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (contact.username != contact.displayName) {
                Text(
                    text = contact.username,
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            imageVector = PyIcons.add,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(22.dp),
        )
    }
}
