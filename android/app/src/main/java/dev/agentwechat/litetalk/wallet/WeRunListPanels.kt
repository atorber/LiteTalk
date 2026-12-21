package dev.agentwechat.litetalk.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import org.json.JSONObject

/**
 * 「收到的赞」名单（对应 iOS WeRunLikeListSheet）。
 *
 * 按 timestamp 降序；点某个好友进入其微信运动主页。
 */
@Composable
internal fun WeRunLikeListPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    users: List<WeRunLikeUser>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val sorted = remember(users) { WalletLogic.sortedLikeUsers(users) }
    var detail by remember { mutableStateOf<String?>(null) }

    val opened = detail
    if (opened != null) {
        key(opened) {
            WeRunUserHomePanel(
                account = account,
                call = call,
                target = WeRunHomeTarget(username = opened),
                onBack = { detail = null },
                modifier = modifier,
            )
        }
        return
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("收到的赞"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("关闭"),
                    onClick = onBack,
                    icon = PyIcons.close,
                )
            },
        )
        if (sorted.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                PyEmptyState(
                    icon = Icons.Filled.Favorite,
                    title = tr("暂无好友点赞"),
                    description = tr("当天收到的好友点赞会在此展示。"),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            ) {
                sorted.forEachIndexed { index, user ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { detail = user.username }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PyAvatar(id = user.username, size = 38.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = user.username,
                                style = PyTheme.type.body,
                                color = colors.primaryText,
                            )
                            if (user.timestamp > 0) {
                                Text(
                                    text = WalletLogic.likeTimeLabel(user.timestamp),
                                    style = PyTheme.type.caption,
                                    color = colors.secondaryText,
                                )
                            }
                        }
                        Icon(
                            imageVector = PyIcons.chevronRight,
                            contentDescription = null,
                            tint = colors.tertiaryText,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (index != sorted.lastIndex) PyRowDivider()
                }
            }
        }
    }
}

/**
 * 「关注的人」名单（对应 iOS WeRunFollowersListSheet）。
 *
 * 进入时先用传入的 follows 展示，再用 werun_ext_action op=followers 刷新。
 */
@Composable
internal fun WeRunFollowersListPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    initialFollows: List<String>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    var follows by remember { mutableStateOf(initialFollows) }
    var loading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(refreshTick) {
        loading = true
        errorMessage = null
        val reply = runCatching { call(WalletRequests.werunFollowers()) }.getOrNull()
        val result = if (reply == null) {
            WalletResult.Error(tr("网络请求失败，请稍后重试。"))
        } else {
            WalletResponses.werunExt(reply)
        }
        when (result) {
            is WalletResult.Ok -> {
                if (result.value.followers.isNotEmpty()) follows = result.value.followers
            }
            is WalletResult.Error -> errorMessage = result.message
        }
        loading = false
    }

    val opened = detail
    if (opened != null) {
        key(opened) {
            WeRunUserHomePanel(
                account = account,
                call = call,
                target = WeRunHomeTarget(username = opened),
                onBack = { detail = null },
                modifier = modifier,
            )
        }
        return
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("关注的人"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = { refreshTick += 1 },
                    icon = PyIcons.refresh,
                    enabled = !loading,
                )
                PyIconButton(
                    label = tr("关闭"),
                    onClick = onBack,
                    icon = PyIcons.close,
                )
            },
        )
        if (loading && follows.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                PySpinner(label = tr("正在加载关注列表…"))
            }
        } else if (follows.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                PyEmptyState(
                    icon = Icons.Filled.Person,
                    title = tr("暂无关注的好友"),
                    description = errorMessage,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            ) {
                if (errorMessage != null) {
                    Text(
                        text = errorMessage ?: "",
                        style = PyTheme.type.footnote,
                        color = colors.tintOrange,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                follows.forEachIndexed { index, name ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { detail = name }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PyAvatar(id = name, size = 38.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = name,
                            style = PyTheme.type.body,
                            color = colors.primaryText,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = PyIcons.chevronRight,
                            contentDescription = null,
                            tint = colors.tertiaryText,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (index != follows.lastIndex) PyRowDivider()
                }
            }
        }
    }
}
