package dev.agentwechat.litetalk.status

import dev.agentwechat.litetalk.i18n.tr

/** 微信状态面板的全部可持久状态（纯 Kotlin，可在宿主单测里直接驱动）。 */
internal data class TextStatusUiState(
    val icons: List<TextStatusIcon> = emptyList(),
    val histories: List<TextStatusRecord> = emptyList(),
    val activeStatusId: String? = null,
    val currentOwnStatus: TextStatusSnapshot? = null,
    val activePoiName: String = "",
    val selectedBackgroundId: String = DEFAULT_BACKGROUND_ID,
    val friendStatuses: List<FriendTextStatus> = emptyList(),
    val likedFriendStatusIds: Set<String> = emptySet(),
    val likedUsers: List<TextStatusLikedUser> = emptyList(),
    val loadingLikes: Boolean = false,
    val showLikesDetail: Boolean = false,
    val filterSameStatusOnly: Boolean = false,
    val loading: Boolean = false,
    val busy: Boolean = false,
    val statusMessage: String? = null,
)

/**
 * iOS TextStatusPanel 的加载 / 发布 / 清除 / 点赞状态迁移。
 *
 * 所有函数都返回新状态，不修改入参；Composable 只负责把异步请求结果交给这里。
 */
internal object TextStatusTransitions {
    /** load() 开头：loading = true, statusMessage = nil（已有数据不清空）。 */
    fun startLoad(state: TextStatusUiState): TextStatusUiState =
        state.copy(loading = true, statusMessage = null)

    /**
     * 三个并发请求都返回后的合并（对齐 iOS load()）。
     * - iconsResult 为 null 表示本轮没请求图标（缓存已有）；
     * - histories 失败时保留旧 histories，只在还没有 message 时填错误；
     * - profile 失败被忽略；
     * - activeStatusId 为空时，用 24h 内的最新历史兜底。
     */
    fun finishLoad(
        state: TextStatusUiState,
        nowSeconds: Long,
        iconsResult: TextStatusOutcome<TextStatusReply>? = null,
        historiesResult: TextStatusOutcome<TextStatusReply>? = null,
        profileResult: TextStatusOutcome<OwnTextStatus>? = null,
    ): TextStatusUiState {
        var next = state
        var message: String? = null

        when (iconsResult) {
            is TextStatusOutcome.Success -> {
                val loaded = iconsResult.value.icons
                next = next.copy(icons = loaded.ifEmpty { fallbackTextStatusIcons() })
            }
            is TextStatusOutcome.Failure -> {
                next = next.copy(icons = fallbackTextStatusIcons())
                message = textStatusErrorMessage(iconsResult.failure)
            }
            null -> Unit
        }

        when (historiesResult) {
            is TextStatusOutcome.Success -> next = next.copy(histories = historiesResult.value.histories)
            is TextStatusOutcome.Failure -> if (message == null) message = textStatusErrorMessage(historiesResult.failure)
            null -> Unit
        }

        when (profileResult) {
            is TextStatusOutcome.Success -> {
                next = next.copy(currentOwnStatus = profileResult.value.textStatus)
                val id = profileResult.value.textStatusId
                if (!id.isNullOrEmpty()) next = next.copy(activeStatusId = id)
            }
            is TextStatusOutcome.Failure -> Unit
            null -> Unit
        }

        val latest = next.histories.firstOrNull()
        if (next.activeStatusId == null && latest != null &&
            nowSeconds - latest.createTime < STATUS_ACTIVE_SECONDS
        ) {
            next = next.copy(activeStatusId = latest.statusId)
        }

        return next.copy(loading = false, statusMessage = message)
    }

    /** text_status_friends_get 返回：成功时只保留未过期项，失败不改状态。 */
    fun applyFriends(
        state: TextStatusUiState,
        result: TextStatusOutcome<List<FriendTextStatus>>,
        nowSeconds: Long,
    ): TextStatusUiState = when (result) {
        is TextStatusOutcome.Success -> state.copy(
            friendStatuses = activeFriendStatuses(result.value, nowSeconds),
        )
        is TextStatusOutcome.Failure -> state
    }

    fun beginBusy(state: TextStatusUiState): TextStatusUiState = state.copy(busy = true)

    /** 发布成功：乐观快照 + 历史置顶，随后由调用方再拉一次 histories。 */
    fun publishSucceeded(
        state: TextStatusUiState,
        icon: TextStatusIcon,
        description: String,
        poiName: String,
        returnedStatusId: String?,
        nowSeconds: Long,
        newStatusId: String,
        backgroundId: String = state.selectedBackgroundId,
    ): TextStatusUiState {
        val desc = description.trim()
        val poi = poiName.trim()
        val statusId = returnedStatusId?.trim().orEmpty().ifEmpty { newStatusId }
        val snapshot = TextStatusSnapshot(
            statusId = statusId,
            iconId = icon.iconId,
            topicTitle = icon.label,
            description = desc,
            createTime = nowSeconds,
            expireTime = nowSeconds + STATUS_ACTIVE_SECONDS,
        )
        val record = TextStatusRecord(
            statusId = statusId,
            iconId = icon.iconId,
            topicTitle = icon.label,
            description = desc,
            createTime = nowSeconds,
            likedCount = 0,
        )
        return state.copy(
            busy = false,
            activeStatusId = statusId,
            currentOwnStatus = snapshot,
            activePoiName = poi,
            selectedBackgroundId = backgroundId.ifBlank { state.selectedBackgroundId },
            likedUsers = emptyList(),
            loadingLikes = false,
            showLikesDetail = false,
            histories = listOf(record) + state.histories,
            statusMessage = tr("微信状态已更新"),
        )
    }

    fun publishFailed(state: TextStatusUiState, failure: TextStatusFailure): TextStatusUiState =
        state.copy(busy = false, statusMessage = textStatusErrorMessage(failure))

    /** 清空成功：只清当前状态相关字段，历史记录保持不变。 */
    fun clearSucceeded(state: TextStatusUiState): TextStatusUiState =
        state.copy(
            busy = false,
            activeStatusId = null,
            currentOwnStatus = null,
            activePoiName = "",
            likedUsers = emptyList(),
            loadingLikes = false,
            showLikesDetail = false,
            statusMessage = tr("已结束当前状态"),
        )

    fun clearFailed(state: TextStatusUiState, failure: TextStatusFailure): TextStatusUiState =
        state.copy(busy = false, statusMessage = textStatusErrorMessage(failure))

    /** 发布成功后的历史刷新：只在成功且非空时替换，失败/空数组保持乐观历史。 */
    fun applyRefetchedHistories(
        state: TextStatusUiState,
        result: TextStatusOutcome<TextStatusReply>,
    ): TextStatusUiState = when (result) {
        is TextStatusOutcome.Success ->
            if (result.value.histories.isNotEmpty()) state.copy(histories = result.value.histories) else state
        is TextStatusOutcome.Failure -> state
    }

    /** 历史详情里的「点赞」：成功 = 已点赞状态；失败也显示错误而不是静默吞掉。 */
    fun afterHistoryLike(
        state: TextStatusUiState,
        result: TextStatusOutcome<TextStatusSocialReply>,
    ): TextStatusUiState = when (result) {
        is TextStatusOutcome.Success -> state.copy(statusMessage = tr("已点赞状态"))
        is TextStatusOutcome.Failure -> state.copy(statusMessage = textStatusErrorMessage(result.failure))
    }

    fun toggleLikesDetail(state: TextStatusUiState): TextStatusUiState =
        state.copy(showLikesDetail = !state.showLikesDetail)

    fun beginLikesLoad(state: TextStatusUiState): TextStatusUiState =
        state.copy(loadingLikes = true)

    /** text_status_social op=likeds 的结果（当前状态卡与历史详情共用 likedUsers）。 */
    fun finishLikesLoad(
        state: TextStatusUiState,
        result: TextStatusOutcome<TextStatusSocialReply>,
    ): TextStatusUiState = when (result) {
        is TextStatusOutcome.Success ->
            state.copy(loadingLikes = false, likedUsers = result.value.likeds)
        is TextStatusOutcome.Failure ->
            state.copy(loadingLikes = false, statusMessage = textStatusErrorMessage(result.failure))
    }

    /** 好友详情点赞成功：按点赞前的 liked 状态翻转 set。 */
    fun setFriendLiked(
        state: TextStatusUiState,
        friend: FriendTextStatus,
        liked: Boolean,
    ): TextStatusUiState {
        val key = friendStatusKey(friend)
        val next = if (liked) state.likedFriendStatusIds + key else state.likedFriendStatusIds - key
        return state.copy(likedFriendStatusIds = next)
    }

    fun toggleSameStatusOnly(state: TextStatusUiState): TextStatusUiState =
        state.copy(filterSameStatusOnly = !state.filterSameStatusOnly)
}
