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
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 卡包 + 微信运动面板（对应 iOS CardAndWeRunPanel）。
 *
 * 分段：微信运动（排行榜 / 摘要卡 / 冠军封面 / 好友点赞）与卡包（只读列表）。
 * 点任意好友进入 [WeRunUserHomePanel]；工具栏的柱状图按钮进入 [WeRunToolsPanel]。
 * 所有数据经由 mobile_feature：werun_rank / card_pack_list / werun_like。
 */
@Composable
internal fun CardAndWeRunPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()

    var section by rememberSaveable { mutableStateOf(0) }
    var board by remember { mutableStateOf(WeRunBoardState()) }
    var cards by remember { mutableStateOf<List<CardPackEntry>>(emptyList()) }
    var cardsLoading by remember { mutableStateOf(false) }
    var cardsLoaded by remember { mutableStateOf(false) }
    var cardsError by remember { mutableStateOf<String?>(null) }
    var loadedSection by remember { mutableStateOf(-1) }
    var refreshTick by remember { mutableStateOf(0) }
    var homeTarget by remember { mutableStateOf<WeRunHomeTarget?>(null) }
    var showTools by remember { mutableStateOf(false) }

    val isConnected = account.isNotBlank()

    suspend fun loadWeRun() {
        board = board.startLoading()
        val reply = runCatching { call(WalletRequests.werunRank()) }.getOrNull()
        board = if (reply == null) {
            board.onLoadFailed(tr("网络请求失败，请稍后重试。"))
        } else {
            when (val result = WalletResponses.werunRank(reply)) {
                is WalletResult.Ok -> board.onLoaded(result.value)
                is WalletResult.Error -> board.onLoadFailed(result.message)
            }
        }
    }

    suspend fun loadCards() {
        cardsLoading = true
        cardsError = null
        val reply = runCatching { call(WalletRequests.cardPackList()) }.getOrNull()
        if (reply == null) {
            cardsError = tr("网络请求失败，请稍后重试。")
            cardsLoaded = true
            cardsLoading = false
            return
        }
        when (val result = WalletResponses.cardPack(reply)) {
            is WalletResult.Ok -> {
                cards = result.value
                cardsError = null
            }
            is WalletResult.Error -> cardsError = result.message
        }
        cardsLoaded = true
        cardsLoading = false
    }

    LaunchedEffect(section, refreshTick) {
        if (section == 0) {
            loadWeRun()
            loadedSection = 0
        } else {
            loadCards()
            loadedSection = 1
        }
    }

    val openTarget = homeTarget
    if (openTarget != null) {
        WeRunUserHomePanel(
            account = account,
            call = call,
            target = openTarget,
            onBack = {
                homeTarget = null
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
            initialCoverUrl = board.meta?.myCoverUrl,
            championCoverUrl = board.meta?.championCoverUrl,
            onBack = {
                showTools = false
                refreshTick += 1
            },
            modifier = modifier,
        )
        return
    }

    fun toggleLike(entry: WeRunRankEntry) {
        if (entry.username == account || board.likingUsers.contains(entry.username)) return
        val previous = board.entries
        val nextLiked = !entry.likedByMe
        val rankId = board.meta?.rankId
        board = board.optimisticLike(entry.username)
        scope.launch {
            val reply = runCatching {
                call(WalletRequests.werunLike(entry.username, rankId, nextLiked))
            }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunLike(reply)
            }
            board = when (result) {
                is WalletResult.Ok -> board.finishLike(entry.username)
                is WalletResult.Error -> board.rollbackLike(previous, entry.username, result.message)
            }
        }
    }

    val werunLoading = board.loading || loadedSection != 0
    val cardsBusy = cardsLoading || loadedSection != 1
    val refreshEnabled = if (section == 0) !werunLoading else !cardsBusy

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("卡包与微信运动"),
            onBack = onBack,
            actions = {
                if (section == 0) {
                    PyIconButton(
                        label = tr("微信运动管理"),
                        onClick = { showTools = true },
                        icon = Icons.Filled.BarChart,
                    )
                }
                PyIconButton(
                    label = tr("刷新"),
                    onClick = { refreshTick += 1 },
                    icon = PyIcons.refresh,
                    enabled = refreshEnabled,
                )
            },
        )
        PySegmentedControl(
            options = listOf(tr("微信运动"), tr("卡包（只读）")),
            selectedIndex = section,
            onSelect = { if (section != it) section = it },
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        )

        if (section == 0) {
            if (werunLoading) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    PySpinner(label = tr("正在读取…"))
                }
            } else if (board.entries.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                    PyEmptyState(
                        icon = Icons.AutoMirrored.Filled.DirectionsWalk,
                        title = tr("微信运动排行榜"),
                        description = board.errorMessage ?: if (isConnected) {
                            tr("暂无今日步数排行数据（请确认手机微信已开启「微信运动」并同步步数）。")
                        } else {
                            tr("连接微信账号后可查看步数排行榜。")
                        },
                    )
                }
            } else {
                val entries = board.entries
                val meta = board.meta
                val champion = entries.firstOrNull()
                val summary = board.summary(account)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = PyDim.pagePadding),
                ) {
                    if (board.errorMessage != null) {
                        Text(
                            board.errorMessage ?: "",
                            style = PyTheme.type.footnote,
                            color = colors.tintOrange,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    if (champion != null) {
                        ChampionHero(
                            champion = champion,
                            motto = meta?.championMotto,
                            coverUrl = meta?.championCoverUrl,
                            onClick = {
                                homeTarget = WalletLogic.homeTargetFor(champion, account, meta)
                            },
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    if (summary != null) {
                        SummaryHeaderCard(
                            entry = summary,
                            isMe = summary.username == account,
                            onClick = { homeTarget = WalletLogic.homeTargetFor(summary, account, meta) },
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    PySectionHeader(tr("今日好友步数排行"))
                    entries.forEachIndexed { index, entry ->
                        RankingRow(
                            entry = entry,
                            isMe = entry.username == account,
                            motto = if (entry.rank == 1) meta?.championMotto else null,
                            liking = board.likingUsers.contains(entry.username),
                            onClick = { homeTarget = WalletLogic.homeTargetFor(entry, account, meta) },
                            onLike = { toggleLike(entry) },
                        )
                        if (index != entries.lastIndex) PyRowDivider()
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        } else {
            if (cardsBusy) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    PySpinner(label = tr("正在读取…"))
                }
            } else if (cards.isEmpty()) {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                    PyEmptyState(
                        icon = Icons.Filled.CreditCard,
                        title = tr("卡包"),
                        description = cardsError ?: if (isConnected) {
                            tr("当前卡包暂无可展示卡券。")
                        } else {
                            tr("连接微信账号后可查看卡包。")
                        },
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = PyDim.pagePadding),
                ) {
                    if (cardsError != null) {
                        Text(
                            cardsError ?: "",
                            style = PyTheme.type.footnote,
                            color = colors.tintOrange,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    cards.forEachIndexed { index, card ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = card.title.ifBlank { tr("未命名卡券") },
                                    style = PyTheme.type.headline,
                                    color = colors.primaryText,
                                    modifier = Modifier.weight(1f),
                                )
                                if (card.cardType.isNotBlank()) {
                                    Text(
                                        text = card.cardType,
                                        style = PyTheme.type.caption,
                                        color = colors.secondaryText,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                            if (card.brandLine.isNotEmpty()) {
                                Text(
                                    text = card.brandLine,
                                    style = PyTheme.type.caption,
                                    color = colors.secondaryText,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                        if (index != cards.lastIndex) PyRowDivider()
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

/** 冠军封面横幅：205dp 封面 + 底部渐变 + 头像/名字/座右铭/步数。 */
@Composable
private fun ChampionHero(
    champion: WeRunRankEntry,
    motto: String?,
    coverUrl: String?,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(205.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        WeRunCover(
            url = coverUrl,
            topColor = WeRunChampionTop,
            bottomColor = WeRunChampionBottom,
            modifier = Modifier.matchParentSize(),
        )
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .border(1.5.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(6.dp)),
            ) {
                PyAvatar(id = champion.username, label = champion.displayName, size = 36.dp)
            }
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Text(
                    text = tr("{0} 占领了封面", champion.displayName),
                    style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!motto.isNullOrBlank()) {
                    Text(
                        text = motto,
                        style = PyTheme.type.caption2,
                        color = Color.White.copy(alpha = 0.82f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = tr("{0} 步", champion.steps),
                style = PyTheme.type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
            )
        }
    }
}

/** 摘要卡：我（没有则第一名）的头像、名次、获赞数与步数。 */
@Composable
private fun SummaryHeaderCard(
    entry: WeRunRankEntry,
    isMe: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.cardBackground)
            .clickable(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PyAvatar(id = entry.username, label = entry.displayName, size = 48.dp)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.displayName,
                    style = PyTheme.type.headline,
                    color = colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isMe) {
                    Spacer(Modifier.width(6.dp))
                    WeRunMeBadge()
                }
            }
            Text(
                text = tr("第 {0} 名 · 收到 {1} 个赞 · 点击查看主页", entry.rank, entry.likeCount),
                style = PyTheme.type.caption,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        WeRunStepsNumber(
            steps = entry.steps,
            size = 22,
            weight = FontWeight.Bold,
            color = if (WalletLogic.isHotSteps(entry.steps)) colors.tintOrange else WeRunGreen,
        )
    }
}

/** 好友步数排行的单行：名次 + 头像 + 名字/我徽标/冠军座右铭 + 步数 + 点赞。 */
@Composable
private fun RankingRow(
    entry: WeRunRankEntry,
    isMe: Boolean,
    motto: String?,
    liking: Boolean,
    onClick: () -> Unit,
    onLike: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).clickable(onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = entry.rank.toString(),
                style = PyTheme.type.headline,
                color = WeRunRankColor(entry.rank),
                textAlign = TextAlign.Center,
                modifier = Modifier.width(26.dp),
            )
            Spacer(Modifier.width(4.dp))
            PyAvatar(id = entry.username, label = entry.displayName, size = 42.dp)
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = entry.displayName,
                        style = PyTheme.type.body.copy(
                            fontWeight = if (isMe) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = colors.primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isMe) {
                        Spacer(Modifier.width(5.dp))
                        WeRunMeBadge()
                    }
                }
                if (entry.rank == 1 && !motto.isNullOrBlank()) {
                    Text(
                        text = motto,
                        style = PyTheme.type.caption2,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            WeRunStepsNumber(
                steps = entry.steps,
                size = 19,
                color = if (WalletLogic.isHotSteps(entry.steps)) colors.tintOrange else WeRunGreen,
            )
        }
        Spacer(Modifier.width(6.dp))
        WeRunLikeControl(
            liked = entry.likedByMe,
            likeCount = entry.likeCount,
            enabled = !isMe,
            busy = liking,
            onClick = onLike,
        )
    }
}
