package dev.agentwechat.litetalk.workspace

import dev.agentwechat.litetalk.migration.ChatMigrationPanel
import dev.agentwechat.litetalk.services.MeServicesPanel

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.translate.TranslatePanel
import dev.agentwechat.litetalk.profile.OnlineDevicesPanel
import dev.agentwechat.litetalk.profile.OwnProfile
import dev.agentwechat.litetalk.profile.PersonalQrPanel
import dev.agentwechat.litetalk.profile.PrivacyPanel
import dev.agentwechat.litetalk.profile.ProfilePanel
import dev.agentwechat.litetalk.profile.ProfileResponses
import dev.agentwechat.litetalk.profile.ProfileResult
import dev.agentwechat.litetalk.profile.ProfileRequests
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.status.TextStatusPanel
import dev.agentwechat.litetalk.wallet.CardAndWeRunPanel
import dev.agentwechat.litetalk.emojistore.EmojiStorePanel
import org.json.JSONObject

/** 我页里的二级页面（iOS `MeTabView` 的 NavigationLink）。 */
private enum class MePage { Root, Profile, Privacy, Devices, Qr, Favorites, LocalFavorites, Settings, Status, Wallet, EmojiStore, Migration, Translate, Services }

/**
 * 我页（iOS `MeTabView`）：表头读 `get_own_profile`，下面是我的二维码 / 个人信息 / 朋友权限与隐私 /
 * 已登录设备，以及收藏与设置。收藏与设置保留宿主原本的接线（它们需要控制器的媒体与退出流程），
 * 因此以 composable 参数传入，而不是在这里重新构造。
 */
@Composable
internal fun MeTab(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    connected: Boolean,
    favorites: @Composable () -> Unit,
    localFavorites: @Composable (onBack: () -> Unit) -> Unit,
    settings: @Composable () -> Unit,
    favoritesHint: Boolean,
    modifier: Modifier = Modifier,
) {
    var page by remember(account) { mutableStateOf(MePage.Root) }
    val back: () -> Unit = { page = MePage.Root }
    // 二级页面先于壳层的“回消息标签”拦截系统返回键：先回到我页根页。
    BackHandler(enabled = page != MePage.Root) { page = MePage.Root }

    when (page) {
        MePage.Profile -> {
            ProfilePanel(
                account = account,
                call = call,
                onBack = back,
                modifier = modifier,
                onOpenPersonalQr = { page = MePage.Qr },
                onOpenOnlineDevices = { page = MePage.Devices },
                onOpenPrivacy = { page = MePage.Privacy },
            )
            return
        }
        MePage.Privacy -> {
            PrivacyPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Devices -> {
            OnlineDevicesPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Qr -> {
            PersonalQrPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Status -> {
            TextStatusPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Wallet -> {
            CardAndWeRunPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.EmojiStore -> {
            EmojiStorePanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Migration -> {
            ChatMigrationPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Translate -> {
            TranslatePanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Services -> {
            MeServicesPanel(account = account, call = call, onBack = back, modifier = modifier)
            return
        }
        MePage.Favorites -> {
            favorites()
            return
        }
        MePage.LocalFavorites -> {
            localFavorites(back)
            return
        }
        MePage.Settings -> {
            settings()
            return
        }
        MePage.Root -> Unit
    }

    MeRoot(
        account = account,
        call = call,
        connected = connected,
        favoritesHint = favoritesHint,
        onOpenPage = { page = it },
        modifier = modifier,
    )
}

@Composable
private fun MeRoot(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    connected: Boolean,
    favoritesHint: Boolean,
    onOpenPage: (MePage) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var profile by remember(account) { mutableStateOf<OwnProfile?>(null) }
    // 与 iOS 一致：进入我页（以及每次连接状态变化）都重新读一次 own profile，供表头与可见性使用。
    LaunchedEffect(account, connected) {
        profile = null
        if (!connected) return@LaunchedEffect
        val result = runCatching { ProfileResponses.ownProfile(call(ProfileRequests.getOwnProfile())) }.getOrNull()
        profile = (result as? ProfileResult.Ok)?.value
    }
    val nickname = profile?.nickname?.takeIf { it.isNotBlank() } ?: account
    val wechatId = profile?.alias?.takeIf { it.isNotBlank() } ?: profile?.username?.takeIf { it.isNotBlank() } ?: account

    Column(modifier.fillMaxSize()) {
        PyLargeTitle(title = tr("我"))
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PyAvatar(id = account, label = nickname)
                    Spacer(Modifier.width(PyDim.rowSpacing))
                    Column(Modifier.weight(1f)) {
                        Text(nickname, style = type.headline, color = colors.primaryText)
                        Spacer(Modifier.height(2.dp))
                        Text(tr("微信号：{0}", wechatId), style = type.footnote, color = colors.secondaryText)
                    }
                }
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("我的二维码"),
                    icon = PyIcons.qrcode,
                    onClick = { onOpenPage(MePage.Qr) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("个人信息"),
                    icon = PyIcons.personCircle,
                    onClick = { onOpenPage(MePage.Profile) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("朋友权限与隐私"),
                    icon = PyIcons.shield,
                    onClick = { onOpenPage(MePage.Privacy) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("已登录设备"),
                    icon = PyIcons.devices,
                    onClick = { onOpenPage(MePage.Devices) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("微信状态"),
                    icon = PyIcons.mood,
                    onClick = { onOpenPage(MePage.Status) },
                )
            }
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                WorkspaceNavRow(
                    title = tr("服务"),
                    icon = PyIcons.payment,
                    onClick = { onOpenPage(MePage.Services) },
                )
            }
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                WorkspaceNavRow(
                    title = tr("收藏"),
                    icon = PyIcons.favorites,
                    onClick = { onOpenPage(MePage.Favorites) },
                    badgeText = if (favoritesHint) tr("新") else null,
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("本机收藏"),
                    icon = PyIcons.favorites,
                    onClick = { onOpenPage(MePage.LocalFavorites) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("卡包"),
                    icon = PyIcons.payment,
                    onClick = { onOpenPage(MePage.Wallet) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("表情商店"),
                    icon = PyIcons.sticker,
                    onClick = { onOpenPage(MePage.EmojiStore) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("聊天记录迁移"),
                    icon = PyIcons.devices,
                    onClick = { onOpenPage(MePage.Migration) },
                )
            }
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                WorkspaceNavRow(
                    title = tr("翻译"),
                    icon = PyIcons.translate,
                    onClick = { onOpenPage(MePage.Translate) },
                )
                PyRowDivider()
                WorkspaceNavRow(
                    title = tr("设置"),
                    icon = PyIcons.settings,
                    onClick = { onOpenPage(MePage.Settings) },
                )
            }
        }
    }
}
