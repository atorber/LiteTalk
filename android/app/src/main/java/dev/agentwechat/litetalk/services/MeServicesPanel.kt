package dev.agentwechat.litetalk.services

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.wallet.CardAndWeRunPanel
import org.json.JSONObject

private enum class ServicesPage { Root, WeRun, RedPacketCovers, InvoiceTitles, SubscribeMsg, CareQuickCall }

/**
 * iOS `MeServicesPanel` 的 Android 版：服务入口及四个子面板。
 * 子页面切换全部在本包内完成；[onBack] 只负责离开服务根页。
 */
@Composable
internal fun MeServicesPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onStartCall: ((peerId: String, peerName: String, video: Boolean) -> Unit)? = null,
) {
    var page by remember(account) { mutableStateOf(ServicesPage.Root) }
    val backToServices: () -> Unit = { page = ServicesPage.Root }
    BackHandler(enabled = page != ServicesPage.Root) { page = ServicesPage.Root }

    when (page) {
        ServicesPage.WeRun -> {
            CardAndWeRunPanel(account = account, call = call, onBack = backToServices, modifier = modifier)
            return
        }
        ServicesPage.RedPacketCovers -> {
            RedPacketCoversPanel(account = account, call = call, onBack = backToServices, modifier = modifier)
            return
        }
        ServicesPage.InvoiceTitles -> {
            InvoiceTitlesPanel(account = account, call = call, onBack = backToServices, modifier = modifier)
            return
        }
        ServicesPage.SubscribeMsg -> {
            SubscribeMsgPanel(account = account, call = call, onBack = backToServices, modifier = modifier)
            return
        }
        ServicesPage.CareQuickCall -> {
            CareQuickCallPanel(
                account = account,
                call = call,
                onBack = backToServices,
                modifier = modifier,
                onStartCall = onStartCall,
            )
            return
        }
        ServicesPage.Root -> Unit
    }

    val colors = PyTheme.colors
    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(title = tr("服务"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PyGroupedCard {
                ServicesNavRow(
                    title = tr("微信运动"),
                    icon = Icons.AutoMirrored.Filled.DirectionsWalk,
                    tint = colors.tintTeal,
                    onClick = { page = ServicesPage.WeRun },
                )
                PyRowDivider(Modifier.padding(horizontal = 16.dp))
                ServicesNavRow(
                    title = tr("我的红包封面"),
                    icon = PyIcons.image,
                    tint = colors.destructive,
                    onClick = { page = ServicesPage.RedPacketCovers },
                )
                PyRowDivider(Modifier.padding(horizontal = 16.dp))
                ServicesNavRow(
                    title = tr("发票抬头"),
                    icon = PyIcons.qrcode,
                    tint = colors.tintBlue,
                    onClick = { page = ServicesPage.InvoiceTitles },
                )
            }
            PyGroupedCard {
                ServicesNavRow(
                    title = tr("服务通知管理"),
                    icon = PyIcons.messages,
                    tint = colors.tintOrange,
                    onClick = { page = ServicesPage.SubscribeMsg },
                )
                PyRowDivider(Modifier.padding(horizontal = 16.dp))
                ServicesNavRow(
                    title = tr("关怀一键通话"),
                    icon = PyIcons.call,
                    tint = colors.tintTeal,
                    onClick = { page = ServicesPage.CareQuickCall },
                )
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ServicesNavRow(
    title: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(tint.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(title, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
    }
}

