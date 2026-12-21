package dev.agentwechat.litetalk.status

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.People
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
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
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PySpinnerSize
import dev.agentwechat.litetalk.pyui.PySpinnerTone
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID

/**
 * Android 移植的 iOS TextStatusPanel（微信状态）。
 *
 * 本文件只负责 Compose 界面与异步编排；请求构造、回执解析、纯模型与状态迁移分别在
 * StatusRequests / StatusResponses / StatusModels / StatusLogic / StatusState。
 */
@Composable
internal fun TextStatusPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val context = LocalContext.current

    val directoryStore = remember(account) {
        runCatching { ContactDirectoryStore(context.applicationContext, account) }.getOrNull()
    }
    DisposableEffect(directoryStore) {
        onDispose { runCatching { directoryStore?.close() } }
    }

    var state by remember(account) { mutableStateOf(TextStatusUiState()) }
    var reloadKey by remember(account) { mutableIntStateOf(0) }
    var contactNames by remember(account) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var composerIcon by remember(account) { mutableStateOf<TextStatusIcon?>(null) }
    var composerError by remember(account) { mutableStateOf<String?>(null) }
    var showTopicPicker by remember(account) { mutableStateOf(false) }
    var detailRecord by remember(account) { mutableStateOf<TextStatusRecord?>(null) }
    var detailFriend by remember(account) { mutableStateOf<FriendTextStatus?>(null) }
    var friendDetailNotice by remember(account) { mutableStateOf<String?>(null) }
    var friendActionBusy by remember(account) { mutableStateOf(false) }
    var historyActionMessage by remember(account) { mutableStateOf<String?>(null) }
    var historyLikeBusy by remember(account) { mutableStateOf(false) }

    fun nowSeconds(): Long = System.currentTimeMillis() / 1000L

    fun openComposer(icon: TextStatusIcon) {
        composerError = null
        composerIcon = icon
    }

    fun publishStatus(
        icon: TextStatusIcon,
        description: String,
        backgroundId: String,
        poiName: String,
    ) {
        if (state.busy) return
        composerError = null
        state = TextStatusTransitions.beginBusy(state)
        scope.launch {
            val outcome = runTextStatusCall(
                latestCall,
                StatusRequests.publish(
                    iconId = icon.iconId,
                    iconLabel = icon.label,
                    description = description.trim(),
                    backgroundId = backgroundId,
                    poiName = poiName.trim().takeIf { it.isNotEmpty() },
                ),
                StatusResponses::textStatus,
            )
            when (outcome) {
                is TextStatusOutcome.Success -> {
                    state = TextStatusTransitions.publishSucceeded(
                        state = state,
                        icon = icon,
                        description = description,
                        poiName = poiName,
                        returnedStatusId = outcome.value.publishedStatusId,
                        nowSeconds = nowSeconds(),
                        newStatusId = UUID.randomUUID().toString(),
                        backgroundId = backgroundId,
                    )
                    composerIcon = null
                    composerError = null
                    showTopicPicker = false
                    val historyOutcome = runTextStatusCall(
                        latestCall,
                        StatusRequests.histories(),
                        StatusResponses::textStatus,
                    )
                    state = TextStatusTransitions.applyRefetchedHistories(state, historyOutcome)
                }
                is TextStatusOutcome.Failure -> {
                    state = TextStatusTransitions.publishFailed(state, outcome.failure)
                    composerError = textStatusErrorMessage(outcome.failure)
                }
            }
        }
    }

    fun clearCurrentStatus() {
        if (state.busy) return
        val targetId = state.activeStatusId?.takeIf { it.isNotBlank() }
            ?: ownStatusToShow(
                state.currentOwnStatus,
                state.histories,
                state.activeStatusId,
                nowSeconds(),
            )?.statusId
        state = TextStatusTransitions.beginBusy(state)
        scope.launch {
            val outcome = runTextStatusCall(
                latestCall,
                StatusRequests.clear(targetId),
                StatusResponses::textStatus,
            )
            state = when (outcome) {
                is TextStatusOutcome.Success -> TextStatusTransitions.clearSucceeded(state)
                is TextStatusOutcome.Failure -> TextStatusTransitions.clearFailed(state, outcome.failure)
            }
        }
    }

    fun toggleOwnLikes(statusId: String) {
        state = TextStatusTransitions.toggleLikesDetail(state)
        if (state.showLikesDetail && state.likedUsers.isEmpty() && !state.loadingLikes) {
            state = TextStatusTransitions.beginLikesLoad(state)
            scope.launch {
                val outcome = runTextStatusCall(
                    latestCall,
                    StatusRequests.social(StatusRequests.OP_LIKEDS, statusId = statusId),
                    StatusResponses::social,
                )
                state = TextStatusTransitions.finishLikesLoad(state, outcome)
            }
        }
    }

    fun likeHistory(record: TextStatusRecord) {
        if (record.statusId.isBlank() || historyLikeBusy) return
        historyLikeBusy = true
        historyActionMessage = null
        scope.launch {
            try {
                val outcome = runTextStatusCall(
                    latestCall,
                    StatusRequests.social(
                        op = StatusRequests.OP_LIKE,
                        statusId = record.statusId,
                        topicId = record.iconId,
                    ),
                    StatusResponses::social,
                )
                state = TextStatusTransitions.afterHistoryLike(state, outcome)
                historyActionMessage = when (outcome) {
                    is TextStatusOutcome.Success -> tr("已点赞状态")
                    is TextStatusOutcome.Failure -> textStatusErrorMessage(outcome.failure)
                }
            } finally {
                historyLikeBusy = false
            }
        }
    }

    fun loadHistoryLikes(record: TextStatusRecord) {
        if (record.statusId.isBlank() || state.loadingLikes) return
        historyActionMessage = null
        state = TextStatusTransitions.beginLikesLoad(state)
        scope.launch {
            val outcome = runTextStatusCall(
                latestCall,
                StatusRequests.social(StatusRequests.OP_LIKEDS, statusId = record.statusId),
                StatusResponses::social,
            )
            state = TextStatusTransitions.finishLikesLoad(state, outcome)
            if (outcome is TextStatusOutcome.Failure) {
                historyActionMessage = textStatusErrorMessage(outcome.failure)
            }
        }
    }

    fun toggleFriendLike(friend: FriendTextStatus) {
        if (friendActionBusy) return
        val wasLiked = friendStatusKey(friend) in state.likedFriendStatusIds
        friendActionBusy = true
        scope.launch {
            try {
                val outcome = runTextStatusCall(
                    latestCall,
                    StatusRequests.social(
                        op = StatusRequests.OP_LIKE,
                        statusId = friend.statusId,
                        topicId = friend.iconId,
                        username = friend.username,
                        cancel = wasLiked,
                    ),
                    StatusResponses::social,
                )
                when (outcome) {
                    is TextStatusOutcome.Success -> {
                        state = TextStatusTransitions.setFriendLiked(state, friend, !wasLiked)
                        friendDetailNotice = null
                    }
                    is TextStatusOutcome.Failure -> {
                        friendDetailNotice = textStatusErrorMessage(outcome.failure)
                    }
                }
            } finally {
                friendActionBusy = false
            }
        }
    }

    LaunchedEffect(account, reloadKey) {
        state = TextStatusTransitions.startLoad(state)

        val directRows = withContext(Dispatchers.IO) {
            try {
                directoryStore?.snapshot()?.rows.orEmpty()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }.filter { it.category == ContactCategory.DIRECT }
        contactNames = directRows.associate { it.id to it.title }
        val usernames = textStatusFriendUsernames(directRows.map { it.id })

        val loadTime = nowSeconds()
        val outcomes = coroutineScope {
            val icons = async {
                runTextStatusCall(latestCall, StatusRequests.icons(), StatusResponses::textStatus)
            }
            val histories = async {
                runTextStatusCall(latestCall, StatusRequests.histories(), StatusResponses::textStatus)
            }
            val profile = async {
                runTextStatusCall(latestCall, StatusRequests.ownProfile(), StatusResponses::ownTextStatus)
            }
            Triple(icons.await(), histories.await(), profile.await())
        }
        state = TextStatusTransitions.finishLoad(
            state = state,
            nowSeconds = loadTime,
            iconsResult = outcomes.first,
            historiesResult = outcomes.second,
            profileResult = outcomes.third,
        )
        if (usernames.isNotEmpty()) {
            val friendOutcome = runTextStatusCall(
                latestCall,
                StatusRequests.friendsGet(usernames),
                StatusResponses::friendTextStatuses,
            )
            state = TextStatusTransitions.applyFriends(state, friendOutcome, nowSeconds())
        }
    }

    val nowForUi = nowSeconds()
    val shownOwnStatus = ownStatusToShow(
        state.currentOwnStatus,
        state.histories,
        state.activeStatusId,
        nowForUi,
    )
    val activeFriends = state.friendStatuses.filter { isTextStatusActive(it.expireTime, nowForUi) }
    val sameFriends = sameStatusFriends(shownOwnStatus, activeFriends)
    val displayedFriends = displayedFriendStatuses(
        activeFriends,
        sameFriends,
        state.filterSameStatusOnly,
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyInlineTopBar(
            title = tr("微信状态"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = {
                        if (!state.loading && !state.busy) reloadKey += 1
                    },
                    icon = PyIcons.refresh,
                    enabled = !state.loading && !state.busy,
                )
            },
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (shownOwnStatus != null) {
                CurrentTextStatusCard(
                    state = state,
                    shown = shownOwnStatus,
                    onSwitch = { showTopicPicker = true },
                    onClear = ::clearCurrentStatus,
                    onToggleLikes = { toggleOwnLikes(shownOwnStatus.statusId) },
                )
            } else {
                TextStatusTopicGrid(
                    icons = state.icons,
                    onSelect = ::openComposer,
                )
            }

            if (activeFriends.isNotEmpty()) {
                FriendsStatusSection(
                    displayedFriends = displayedFriends,
                    sameFriends = sameFriends,
                    filterSameStatusOnly = state.filterSameStatusOnly,
                    contactNames = contactNames,
                    onToggleFilter = {
                        state = TextStatusTransitions.toggleSameStatusOnly(state)
                    },
                    onSelectFriend = { friend ->
                        friendDetailNotice = null
                        friendActionBusy = false
                        detailFriend = friend
                    },
                )
            }

            state.statusMessage?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.cardBackground)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }

            MyTextStatusHistory(
                state = state,
                nowSeconds = nowForUi,
                onSelectRecord = { record ->
                    historyActionMessage = null
                    detailRecord = record
                },
            )
        }
    }

    if (showTopicPicker) {
        PyDialog(
            onDismiss = { if (!state.busy) showTopicPicker = false },
            title = tr("设个状态"),
            showClose = false,
            size = PyDialogSize.Lg,
            actions = {
                TextButton(onClick = { if (!state.busy) showTopicPicker = false }) {
                    Text(tr("取消"))
                }
            },
        ) {
            TextStatusTopicGrid(
                icons = state.icons,
                onSelect = { icon ->
                    showTopicPicker = false
                    openComposer(icon)
                },
                showCard = false,
            )
        }
    }

    composerIcon?.let { icon ->
        TextStatusComposerDialog(
            icon = icon,
            initialBackgroundId = state.selectedBackgroundId,
            busy = state.busy,
            error = composerError,
            onDismiss = { if (!state.busy) { composerIcon = null; composerError = null } },
            onPublish = { description, backgroundId, poiName ->
                publishStatus(icon, description, backgroundId, poiName)
            },
        )
    }

    detailRecord?.let { record ->
        TextStatusHistoryDetailDialog(
            record = record,
            icons = state.icons,
            likedUsers = state.likedUsers,
            loadingLikes = state.loadingLikes,
            likeBusy = historyLikeBusy,
            message = historyActionMessage,
            onDismiss = { detailRecord = null; historyActionMessage = null },
            onLike = { likeHistory(record) },
            onLoadLikes = { loadHistoryLikes(record) },
        )
    }

    detailFriend?.let { friend ->
        TextStatusFriendDetailDialog(
            friend = friend,
            displayName = contactNames[friend.username]?.takeIf { it.isNotBlank() } ?: friend.username,
            liked = friendStatusKey(friend) in state.likedFriendStatusIds,
            notice = friendDetailNotice,
            busy = friendActionBusy,
            onDismiss = {
                if (!friendActionBusy) {
                    detailFriend = null
                    friendDetailNotice = null
                }
            },
            onToggleLike = { toggleFriendLike(friend) },
        )
    }
}

@Composable
private fun CurrentTextStatusCard(
    state: TextStatusUiState,
    shown: TextStatusSnapshot,
    onSwitch: () -> Unit,
    onClear: () -> Unit,
    onToggleLikes: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val label = shown.topicTitle?.takeIf { it.isNotEmpty() } ?: resolvedIconLabel(shown.iconId, state.icons)
    val style = statusGlyphStyle(label, shown.iconId)
    val tint = statusBackgroundPreset(state.selectedBackgroundId)?.toComposeColor() ?: style.toComposeColor()
    val white92 = Color.White.copy(alpha = 0.92f)
    val white75 = Color.White.copy(alpha = 0.75f)
    val white16 = Color.White.copy(alpha = 0.16f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Brush.linearGradient(listOf(tint, tint.copy(alpha = 0.76f))))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            StatusGlyphBadge(
                style = style,
                boxSize = 58.dp,
                glyphSize = 28.dp,
                background = Color.White.copy(alpha = 0.22f),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = label,
                    style = type.headline.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (shown.description.isNotEmpty() && shown.description != label) {
                    Text(
                        text = shown.description,
                        style = type.subheadline,
                        color = white92,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.activePoiName.isNotBlank() || shown.createTime > 0) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.activePoiName.isNotBlank()) {
                            Row(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(white16)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = PyIcons.location,
                                    contentDescription = null,
                                    tint = white92,
                                    modifier = Modifier.size(11.dp),
                                )
                                Text(
                                    text = state.activePoiName,
                                    style = type.caption2,
                                    color = white92,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (shown.createTime > 0) {
                            Text(
                                text = formatStatusDateTime(shown.createTime, includeYear = false),
                                style = type.caption,
                                color = white75,
                            )
                        }
                    }
                }
            }
        }

        if (shown.statusId.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(white16)
                    .clickable(role = Role.Button, onClick = onToggleLikes)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = white92,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = if (state.likedUsers.isEmpty()) {
                        tr("谁赞了我")
                    } else {
                        tr("{0} 人赞过", state.likedUsers.size)
                    },
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = white92,
                )
                Icon(
                    imageVector = if (state.showLikesDetail) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = white92,
                    modifier = Modifier.size(14.dp),
                )
            }
            if (state.showLikesDetail) {
                when {
                    state.loadingLikes -> {
                        PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Light)
                    }
                    state.likedUsers.isEmpty() -> {
                        Text(
                            text = tr("还没有人赞过这个状态"),
                            style = type.caption,
                            color = Color.White.copy(alpha = 0.80f),
                        )
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            state.likedUsers.forEach { user ->
                                Text(
                                    text = tr("♥ {0}", user.nickname),
                                    style = type.caption,
                                    color = white92,
                                )
                            }
                        }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.24f))
                    .clickable(enabled = !state.busy, role = Role.Button, onClick = onSwitch)
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tr("换个状态"),
                    style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.24f))
                    .clickable(enabled = !state.busy, role = Role.Button, onClick = onClear)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.busy) {
                    PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Light)
                }
                Text(
                    text = tr("结束状态"),
                    style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun FriendsStatusSection(
    displayedFriends: List<FriendTextStatus>,
    sameFriends: List<FriendTextStatus>,
    filterSameStatusOnly: Boolean,
    contactNames: Map<String, String>,
    onToggleFilter: () -> Unit,
    onSelectFriend: (FriendTextStatus) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val sameKeys = sameFriends.map(::friendStatusKey).toSet()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.cardBackground)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = tr("朋友的状态"),
                style = type.subheadline.copy(fontWeight = FontWeight.Medium),
                color = colors.secondaryText,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (sameFriends.isNotEmpty()) {
                val fg = if (filterSameStatusOnly) Color.White else colors.tintTeal
                val bg = if (filterSameStatusOnly) colors.tintTeal else colors.tintTeal.copy(alpha = 0.14f)
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(bg)
                        .clickable(role = Role.Checkbox, onClick = onToggleFilter)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = if (filterSameStatusOnly) Icons.Filled.AutoAwesome else Icons.Filled.People,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = tr("{0} 位好友与你同状态", sameFriends.size),
                        style = type.caption.copy(fontWeight = FontWeight.Medium),
                        color = fg,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            displayedFriends.forEach { friend ->
                FriendStatusCell(
                    friend = friend,
                    displayName = contactNames[friend.username]?.takeIf { it.isNotBlank() } ?: friend.username,
                    sameStatus = friendStatusKey(friend) in sameKeys,
                    onSelect = onSelectFriend,
                )
            }
        }
    }
}

@Composable
private fun FriendStatusCell(
    friend: FriendTextStatus,
    displayName: String,
    sameStatus: Boolean,
    onSelect: (FriendTextStatus) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val label = friendStatusLabel(friend)
    val style = statusGlyphStyle(label, friend.iconId)
    Column(
        modifier = Modifier
            .width(76.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button) { onSelect(friend) }
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .then(if (sameStatus) Modifier.border(2.dp, colors.tintTeal, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            Box(modifier = Modifier.size(48.dp).clip(CircleShape)) {
                PyAvatar(
                    id = friend.username,
                    size = 48.dp,
                    label = displayName,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(colors.groupedBackground)
                    .padding(2.dp),
            ) {
                StatusGlyphBadge(
                    style = style,
                    boxSize = 20.dp,
                    glyphSize = 10.dp,
                )
            }
        }
        Text(
            text = displayName,
            style = type.caption,
            color = colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = label,
            style = type.caption2,
            color = if (sameStatus) colors.tintTeal else colors.secondaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun MyTextStatusHistory(
    state: TextStatusUiState,
    nowSeconds: Long,
    onSelectRecord: (TextStatusRecord) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val currentYear = Calendar.getInstance().get(Calendar.YEAR)
    val buckets = groupedStatusHistories(state.histories, state.icons, nowSeconds)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = tr("我的状态"),
            style = type.subheadline.copy(fontWeight = FontWeight.Medium),
            color = colors.secondaryText,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        when {
            state.loading && state.histories.isEmpty() -> {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    PySpinner(size = PySpinnerSize.Sm, tone = PySpinnerTone.Current)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = tr("正在读取状态历史…"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                }
            }
            state.histories.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.cardBackground)
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tr("暂无历史状态记录"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                }
            }
            else -> {
                buckets.forEach { yearBucket ->
                    if (yearBucket.year != currentYear) {
                        Text(
                            text = tr("{0}年", yearBucket.year),
                            style = type.subheadline,
                            color = colors.secondaryText,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    }
                    yearBucket.months.forEach { monthBucket ->
                        TextStatusMonthCard(
                            bucket = monthBucket,
                            icons = state.icons,
                            onSelectRecord = onSelectRecord,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TextStatusMonthCard(
    bucket: TextStatusMonthBucket,
    icons: List<TextStatusIcon>,
    onSelectRecord: (TextStatusRecord) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.cardBackground)
            .padding(16.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier = Modifier.width(86.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = tr("{0}月", bucket.month),
                style = type.headline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.primaryText,
            )
            Text(
                text = tr("最多{0}", bucket.topLabel),
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            bucket.entries.forEach { entry ->
                val record = entry.record
                val label = resolvedIconLabel(record, icons)
                val style = statusGlyphStyle(label, record.iconId)
                Column(
                    modifier = Modifier
                        .width(56.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button) { onSelectRecord(record) }
                        .padding(vertical = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = entry.day.toString(),
                        style = type.caption.copy(fontFeatureSettings = "tnum"),
                        color = colors.secondaryText,
                    )
                    StatusGlyphBadge(
                        style = style,
                        boxSize = 40.dp,
                        glyphSize = 16.dp,
                    )
                    Text(
                        text = label,
                        style = type.caption2,
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private suspend fun <T> runTextStatusCall(
    call: suspend (JSONObject) -> JSONObject,
    request: JSONObject,
    parse: (JSONObject) -> TextStatusOutcome<T>,
): TextStatusOutcome<T> = try {
    parse(call(request))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    TextStatusOutcome.Failure(
        TextStatusFailure(TextStatusOutcome.CODE_CALL_FAILED, error.message),
    )
}
