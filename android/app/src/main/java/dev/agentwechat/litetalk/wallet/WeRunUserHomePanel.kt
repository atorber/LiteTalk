package dev.agentwechat.litetalk.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 微信运动好友主页（对应 iOS WeRunUserHomeView）。
 *
 * 进入时用 werun_profile 拉取资料；点赞 / 关注在本地乐观更新，失败回滚并提示。
 * 子屏：运动记录、收到的赞、关注的人、封面与设置，以及点赞名单里再点开的好友主页。
 */
@Composable
internal fun WeRunUserHomePanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    target: WeRunHomeTarget,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val username = target.username
    val isSelf = account.isNotEmpty() && account == username
    val displayName = target.resolvedName

    var profile by remember(username) { mutableStateOf<WeRunUserProfile?>(null) }
    var todaySteps by remember(username) { mutableStateOf(target.initialSteps) }
    var rank by remember(username) { mutableStateOf(target.initialRank) }
    var likeCount by remember(username) { mutableStateOf(target.initialLikeCount) }
    var isLiked by remember(username) { mutableStateOf(target.initialIsLiked) }
    var isFollower by remember(username) { mutableStateOf(false) }
    var loading by remember(username) { mutableStateOf(true) }
    var liking by remember(username) { mutableStateOf(false) }
    var followBusy by remember(username) { mutableStateOf(false) }
    var noticeMessage by remember(username) { mutableStateOf<String?>(null) }
    var showHistory by remember(username) { mutableStateOf(false) }
    var showLikes by remember(username) { mutableStateOf(false) }
    var showFollowers by remember(username) { mutableStateOf(false) }
    var showTools by remember(username) { mutableStateOf(false) }
    var detailTarget by remember(username) { mutableStateOf<WeRunHomeTarget?>(null) }
    var refreshTick by remember(username) { mutableStateOf(0) }

    suspend fun loadProfile() {
        loading = true
        val reply = runCatching { call(WalletRequests.werunProfile(username)) }.getOrNull()
        val result: WalletResult<WeRunUserProfile> = if (reply == null) {
            WalletResult.Error(tr("网络请求失败，请稍后重试。"))
        } else {
            WalletResponses.werunProfile(reply)
        }
        when (result) {
            is WalletResult.Ok -> {
                val p = result.value
                profile = p
                if (p.todaySteps > 0) todaySteps = p.todaySteps
                if (p.rank > 0) rank = p.rank
                likeCount = p.likeCount
                isLiked = p.isLiked
                isFollower = p.isFollower
            }
            is WalletResult.Error -> {
                if (profile == null && todaySteps == 0) noticeMessage = result.message
            }
        }
        loading = false
    }

    LaunchedEffect(username, refreshTick) { loadProfile() }

    fun toggleLike() {
        if (isSelf || liking) return
        val nextLiked = !isLiked
        val previousCount = likeCount
        isLiked = nextLiked
        likeCount = if (nextLiked) previousCount + 1 else maxOf(previousCount - 1, 0)
        liking = true
        scope.launch {
            val reply = runCatching {
                call(WalletRequests.werunLike(username, target.rankId, nextLiked))
            }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunLike(reply)
            }
            when (result) {
                is WalletResult.Ok -> Unit
                is WalletResult.Error -> {
                    isLiked = !nextLiked
                    likeCount = previousCount
                    noticeMessage = result.message
                }
            }
            liking = false
        }
    }

    fun toggleFollow() {
        if (followBusy) return
        val next = !isFollower
        followBusy = true
        scope.launch {
            val reply = runCatching { call(WalletRequests.werunFollow(username, next)) }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunExt(reply)
            }
            when (result) {
                is WalletResult.Ok -> isFollower = next
                is WalletResult.Error -> noticeMessage = result.message
            }
            followBusy = false
        }
    }

    fun openDonation() {
        val url = profile?.donationUrl?.takeIf { it.isNotBlank() }
            ?: target.initialDonationUrl?.takeIf { it.isNotBlank() }
            ?: "https://gongyi.qq.com"
        val opened = runCatching { uriHandler.openUri(url) }.isSuccess
        if (!opened) noticeMessage = tr("无法打开捐赠页面，请稍后重试。")
    }

    val detail = detailTarget
    if (detail != null) {
        key(detail.username) {
            WeRunUserHomePanel(
                account = account,
                call = call,
                target = detail,
                onBack = { detailTarget = null },
                modifier = modifier,
            )
        }
        return
    }
    if (showHistory) {
        WeRunHistoryPanel(
            account = account,
            username = username,
            displayName = displayName,
            rankId = target.rankId,
            fallbackRecentSteps = profile?.recentSteps ?: emptyList(),
            call = call,
            onBack = {
                showHistory = false
                refreshTick += 1
            },
            modifier = modifier,
        )
        return
    }
    if (showLikes) {
        WeRunLikeListPanel(
            account = account,
            call = call,
            users = profile?.likeList ?: emptyList(),
            onBack = {
                showLikes = false
                refreshTick += 1
            },
            modifier = modifier,
        )
        return
    }
    if (showFollowers) {
        WeRunFollowersListPanel(
            account = account,
            call = call,
            initialFollows = profile?.follows ?: emptyList(),
            onBack = {
                showFollowers = false
                refreshTick += 1
            },
            modifier = modifier,
        )
        return
    }
    if (showTools) {
        WeRunToolsPanel(
            account = account,
            call = call,
            initialCoverUrl = profile?.coverUrl ?: target.initialCoverUrl,
            championCoverUrl = null,
            onBack = {
                showTools = false
                refreshTick += 1
            },
            modifier = modifier,
        )
        return
    }

    val coverUrl = profile?.coverUrl?.trim()?.takeIf { it.isNotEmpty() } ?: target.initialCoverUrl
    val motto = profile?.motto?.trim()?.takeIf { it.isNotEmpty() }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("微信运动"),
            onBack = onBack,
            actions = {
                if (isSelf) {
                    PyIconButton(
                        label = tr("更换封面与设置"),
                        onClick = { showTools = true },
                        icon = Icons.Filled.Photo,
                    )
                } else {
                    PyIconButton(
                        label = if (isFollower) tr("取消关注") else tr("关注"),
                        onClick = { toggleFollow() },
                        icon = if (isFollower) Icons.Filled.PersonRemove else Icons.Filled.PersonAdd,
                        enabled = !followBusy,
                    )
                }
                PyIconButton(
                    label = tr("运动记录"),
                    onClick = { showHistory = true },
                    icon = Icons.AutoMirrored.Filled.DirectionsWalk,
                )
                PyIconButton(
                    label = tr("刷新"),
                    onClick = { refreshTick += 1 },
                    icon = PyIcons.refresh,
                    enabled = !loading,
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            Box(modifier = Modifier.fillMaxWidth().height(245.dp)) {
                WeRunCover(
                    url = coverUrl,
                    topColor = WeRunCoverTop,
                    bottomColor = WeRunCoverBottom,
                    modifier = Modifier.matchParentSize(),
                )
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PyAvatar(
                        id = username,
                        size = 64.dp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .border(2.dp, Color.White, RoundedCornerShape(10.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayName,
                            style = PyTheme.type.headline.copy(
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (rank > 0) {
                            Text(
                                text = tr("当前第 {0} 名", rank),
                                style = PyTheme.type.caption,
                                color = Color.White.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 24.dp, bottom = 32.dp),
            ) {
                if (noticeMessage != null) {
                    PyNotice(
                        content = noticeMessage,
                        tone = PyNoticeTone.Error,
                        action = PyNoticeAction(text = tr("好"), onClick = { noticeMessage = null }),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    )
                }
                if (motto != null) {
                    Text(
                        text = motto,
                        style = PyTheme.type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showHistory = true }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tr("今日运动"),
                        style = PyTheme.type.headline,
                        color = colors.primaryText,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = WalletLogic.shortMonthDay(System.currentTimeMillis() / 1000L),
                        style = PyTheme.type.subheadline,
                        color = colors.secondaryText,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = PyIcons.chevronRight,
                        contentDescription = null,
                        tint = colors.tertiaryText,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))

                // 今日步数卡
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.cardBackground)
                        .padding(horizontal = 18.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                        Text(
                            text = tr("步数"),
                            style = PyTheme.type.subheadline,
                            color = colors.secondaryText,
                        )
                        Spacer(Modifier.width(6.dp))
                        WeRunStepsNumber(
                            steps = todaySteps,
                            size = 34,
                            weight = FontWeight.Normal,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = tr("步"),
                            style = PyTheme.type.subheadline,
                            color = colors.secondaryText,
                        )
                    }
                    if (loading && profile == null) {
                        PySpinner(size = PySpinnerSize.Xs)
                        Spacer(Modifier.width(6.dp))
                    }
                    WeRunLikeCountHeart(
                        liked = isLiked,
                        likeCount = likeCount,
                        enabled = isSelf || !liking,
                        busy = liking,
                        selfMode = isSelf,
                        onClick = {
                            if (isSelf) showLikes = true else toggleLike()
                        },
                    )
                }

                Spacer(Modifier.height(16.dp))

                // 操作卡
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.cardBackground),
                ) {
                    if (isSelf) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showFollowers = true }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = tr("关注的人"),
                                style = PyTheme.type.body,
                                color = colors.primaryText,
                                modifier = Modifier.weight(1f),
                            )
                            val count = profile?.follows?.size ?: 0
                            if (count > 0) {
                                Text(
                                    text = count.toString(),
                                    style = PyTheme.type.subheadline,
                                    color = colors.secondaryText,
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Icon(
                                imageVector = PyIcons.chevronRight,
                                contentDescription = null,
                                tint = colors.tertiaryText,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        PyRowDivider(Modifier.padding(horizontal = 18.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { openDonation() }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = tr("捐赠步数"),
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
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !followBusy) { toggleFollow() }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (isFollower) tr("已关注") else tr("关注此好友"),
                                style = PyTheme.type.body,
                                color = if (isFollower) colors.secondaryText else WeRunGreen,
                                modifier = Modifier.weight(1f),
                            )
                            if (followBusy) {
                                PySpinner(size = PySpinnerSize.Xs)
                            } else {
                                Icon(
                                    imageVector = if (isFollower) Icons.Filled.Check else Icons.Filled.Add,
                                    contentDescription = null,
                                    tint = if (isFollower) colors.secondaryText else WeRunGreen,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        PyRowDivider(Modifier.padding(horizontal = 18.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showHistory = true }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = tr("查看历史运动记录"),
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
                    }
                }
            }
        }
    }
}
