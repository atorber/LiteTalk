package dev.agentwechat.litetalk.wallet

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 微信运动历史记录（对应 iOS WeRunSportHistoryView）。
 *
 * 通过 werun_ext_action op=history 读取；若返回空或失败但调用方带来了 recentSteps，
 * 则回退到 profile 的近期步数（likeCount=0）。
 */
@Composable
internal fun WeRunHistoryPanel(
    account: String,
    username: String,
    displayName: String,
    rankId: String?,
    fallbackRecentSteps: List<WeRunStepDay>,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val scope = rememberCoroutineScope()
    val isSelf = account.isNotEmpty() && account == username
    val fallbackDays = remember(fallbackRecentSteps) { WalletLogic.fallbackHistory(fallbackRecentSteps) }

    var state by remember(username) { mutableStateOf(WeRunHistoryState()) }
    var refreshTick by remember(username) { mutableStateOf(0) }
    var likeDayTs by remember(username) { mutableStateOf<Long?>(null) }

    suspend fun loadHistory() {
        state = state.startLoading()
        val reply = runCatching { call(WalletRequests.werunHistory(username)) }.getOrNull()
        state = if (reply == null) {
            if (fallbackDays.isNotEmpty()) state.onLoaded(fallbackDays)
            else state.onLoadFailed(tr("网络请求失败，请稍后重试。"))
        } else {
            when (val result = WalletResponses.werunExt(reply)) {
                is WalletResult.Ok -> {
                    if (result.value.history.isNotEmpty()) {
                        state.onLoaded(result.value.history)
                    } else if (fallbackDays.isNotEmpty()) {
                        state.onLoaded(fallbackDays)
                    } else {
                        state.onLoaded(emptyList())
                    }
                }
                is WalletResult.Error -> {
                    if (fallbackDays.isNotEmpty()) state.onLoaded(fallbackDays)
                    else state.onLoadFailed(result.message)
                }
            }
        }
    }

    LaunchedEffect(username, refreshTick) { loadHistory() }

    fun toggleDayLike(day: WeRunHistoryDay) {
        val ts = day.timestamp
        if (isSelf || state.likingDays.contains(ts)) return
        val previous = state.days
        val nextLiked = !day.isLike
        state = state.optimisticLike(ts)
        scope.launch {
            val reply = runCatching {
                call(WalletRequests.werunLike(username, rankId, nextLiked))
            }.getOrNull()
            val result = if (reply == null) {
                WalletResult.Error(tr("网络请求失败，请稍后重试。"))
            } else {
                WalletResponses.werunLike(reply)
            }
            state = when (result) {
                is WalletResult.Ok -> state.finishLike(ts)
                is WalletResult.Error -> state.rollbackLike(
                    previousDays = previous,
                    timestamp = ts,
                    message = if (WalletLogic.isToday(ts)) {
                        result.message
                    } else {
                        tr("历史日期暂不支持再次点赞（{0}）", result.message)
                    },
                )
            }
        }
    }

    val likedDay = likeDayTs?.let { ts -> state.days.firstOrNull { it.timestamp == ts } }
    if (likedDay != null) {
        WeRunLikeListPanel(
            account = account,
            call = call,
            users = likedDay.likeList,
            onBack = { likeDayTs = null },
            modifier = modifier,
        )
        return
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = tr("运动记录"),
            subtitle = displayName.takeIf { it.isNotBlank() },
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = { refreshTick += 1 },
                    icon = PyIcons.refresh,
                    enabled = !state.loading,
                )
            },
        )
        if (state.loading && state.days.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                PySpinner(label = tr("正在加载运动记录…"))
            }
        } else if (state.days.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                PyEmptyState(
                    icon = Icons.AutoMirrored.Filled.DirectionsWalk,
                    title = tr("暂无运动记录"),
                    description = state.errorMessage ?: tr("对方可能未开启或暂无近期步数记录。"),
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
                Spacer(Modifier.height(8.dp))
                if (state.errorMessage != null) {
                    Text(
                        text = state.errorMessage ?: "",
                        style = PyTheme.type.footnote,
                        color = colors.tintOrange,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                state.days.forEach { day ->
                    Text(
                        text = WalletLogic.dateHeader(day.timestamp),
                        style = PyTheme.type.headline,
                        color = colors.primaryText,
                        modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.cardBackground)
                            .padding(horizontal = 18.dp, vertical = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = tr("步数"),
                                style = PyTheme.type.subheadline,
                                color = colors.secondaryText,
                            )
                            Spacer(Modifier.width(4.dp))
                            WeRunStepsNumber(
                                steps = day.steps,
                                size = 32,
                                weight = FontWeight.Normal,
                            )
                            Text(
                                text = tr("步"),
                                style = PyTheme.type.subheadline,
                                color = colors.secondaryText,
                            )
                        }
                        WeRunLikeCountHeart(
                            liked = day.isLike,
                            likeCount = day.likeCount,
                            enabled = isSelf || !state.likingDays.contains(day.timestamp),
                            busy = state.likingDays.contains(day.timestamp),
                            selfMode = isSelf,
                            onClick = {
                                if (isSelf) likeDayTs = day.timestamp else toggleDayLike(day)
                            },
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}
