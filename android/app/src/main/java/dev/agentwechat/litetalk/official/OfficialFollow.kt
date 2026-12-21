package dev.agentwechat.litetalk.official

/** 关注操作完成后的提示。 */
enum class OfficialFollowNotice { FOLLOWED, UNFOLLOWED }

/** 关注按钮状态。 */
data class OfficialFollowState(
    val subscribed: Boolean,
    val pending: Boolean = false,
    val notice: OfficialFollowNotice? = null,
    val failure: OfficialFailure? = null,
)

/** 关注状态机（纯函数）。 */
object OfficialFollowReducer {
    fun start(state: OfficialFollowState): OfficialFollowState =
        state.copy(pending = true, notice = null, failure = null)

    /**
     * 请求结束：成功时以回执的 isSubscribed 为准，缺字段时按请求值落地；失败时保持原状态并记录原因。
     */
    fun finish(
        state: OfficialFollowState,
        requested: Boolean,
        outcome: OfficialOutcome<OfficialFollowResult>,
    ): OfficialFollowState = when (outcome) {
        is OfficialOutcome.Success -> {
            val now = outcome.value.isSubscribed ?: requested
            OfficialFollowState(
                subscribed = now,
                pending = false,
                notice = if (now) OfficialFollowNotice.FOLLOWED else OfficialFollowNotice.UNFOLLOWED,
            )
        }
        is OfficialOutcome.Failure -> state.copy(pending = false, failure = outcome.failure)
    }

    /** 清掉提示与错误。 */
    fun dismiss(state: OfficialFollowState): OfficialFollowState = state.copy(notice = null, failure = null)
}
