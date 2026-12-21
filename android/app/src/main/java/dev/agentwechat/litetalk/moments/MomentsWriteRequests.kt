package dev.agentwechat.litetalk.moments

import dev.agentwechat.litetalk.chat.ChatRequests
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * moments_submit 的回执信封（native_session_moments.rs moments_submit）解析后的公共状态。
 *
 * accepted 之外的所有状态都不代表“已生效”：写操作会把详情区锁定，直到重新读取详情。
 * 任何状态都不会被自动重放；重试必须由用户再次点击，并使用新的 operation。
 */
internal data class MomentsWriteOutcome(
    val operation: String,
    val post: String,
    val status: String,
    val reason: String,
    val approvalRequired: Boolean,
    val moments: JSONObject?,
    val momentPost: JSONObject?,
) {
    /** 服务端回读确认了本次写入。 */
    val accepted: Boolean get() = status == "accepted"

    /** delete_post 已被接受，动态从列表中移除。 */
    val deleted: Boolean get() = status == "accepted" && reason == "deleted"

    /** 写入已发出但未确认生效；详情必须重新读取后才能继续编辑。 */
    val requiresReadback: Boolean get() = !accepted

    /** 本地环境类失败（请求未发出），用户可以稍后再次点击；绝不自动重试。 */
    val retryable: Boolean get() = reason in RETRYABLE_REASONS

    companion object {
        private val RETRYABLE_REASONS = setOf(
            "sender_display_unavailable",
            "clock_unavailable",
            "sequence_unavailable",
        )
    }
}

/**
 * 朋友圈互动写入的协议适配（moments_submit / moments_forget）。
 *
 * intent 字段与 rust/crates/protocol-bridge/src/moments.rs 的 Intent 逐键对齐：
 * account / operation / post / version / kind / content / comment / reply_comment_id /
 * reply_comment_id2 / reply_username。version 必须来自刚读取的详情，回执会按它判定
 * 目标是否已变化。generation 由 InboxController.bindFeatureRequest 注入，
 * account 只写在 intent 里。
 */
internal object MomentsWrites {
    const val MAX_COMMENT_BYTES = 2000

    fun newOperation(): String = ChatRequests.newOperation()

    fun like(account: String, operation: String, post: MomentPost): JSONObject =
        submit(intent(account, operation, post, "like", ""))

    fun unlike(account: String, operation: String, post: MomentPost): JSONObject =
        submit(intent(account, operation, post, "unlike", ""))

    fun comment(
        account: String,
        operation: String,
        post: MomentPost,
        content: String,
        replyTo: MomentComment? = null,
    ): JSONObject = submit(
        intent(account, operation, post, "comment", content).apply {
            if (replyTo != null) {
                put("reply_username", replyTo.username)
                put("reply_comment_id", replyTo.id ?: JSONObject.NULL)
                put("reply_comment_id2", replyTo.id2 ?: JSONObject.NULL)
            }
        },
    )

    fun deleteComment(
        account: String,
        operation: String,
        post: MomentPost,
        comment: MomentComment,
    ): JSONObject = submit(
        intent(account, operation, post, "delete_comment", "").put("comment", comment.id ?: JSONObject.NULL),
    )

    fun deletePost(account: String, operation: String, post: MomentPost): JSONObject =
        submit(intent(account, operation, post, "delete_post", ""))

    /** 仅从本地列表移除一条已删除的动态；id 必须是规范的非零 u64 十进制串。 */
    fun forget(id: String): JSONObject = JSONObject().put("action", "moments_forget").put("id", id)

    private fun submit(intent: JSONObject): JSONObject =
        JSONObject().put("action", "moments_submit").put("intent", intent)

    private fun intent(
        account: String,
        operation: String,
        post: MomentPost,
        kind: String,
        content: String,
    ): JSONObject = JSONObject()
        .put("account", account)
        .put("operation", operation)
        .put("post", post.id)
        .put("version", post.version)
        .put("kind", kind)
        .put("content", content)
        .put("comment", JSONObject.NULL)
        .put("reply_comment_id", JSONObject.NULL)
        .put("reply_comment_id2", JSONObject.NULL)
        .put("reply_username", JSONObject.NULL)

    /** 本地提示：null 表示可以提交。服务端仍会按 fresh detail 复核。 */
    fun likeProblem(post: MomentPost): String? = when {
        post.deleted -> tr("该动态已删除。")
        post.liked == true -> tr("已经赞过这条动态。")
        post.liked == null -> tr("服务端未返回点赞状态，请重新读取详情后再试。")
        else -> null
    }

    fun unlikeProblem(post: MomentPost): String? = when {
        post.deleted -> tr("该动态已删除。")
        post.liked == false -> tr("当前未点赞。")
        post.liked == null -> tr("服务端未返回点赞状态，请重新读取详情后再试。")
        else -> null
    }

    fun commentProblem(post: MomentPost, content: String, replyTo: MomentComment?): String? {
        if (post.deleted) return tr("该动态已删除。")
        if (content.trim().isEmpty()) return tr("评论内容不能为空。")
        if (content.toByteArray(Charsets.UTF_8).size > MAX_COMMENT_BYTES) {
            return tr("评论最多 {0} 字节。", MAX_COMMENT_BYTES)
        }
        return replyTo?.let { replyProblem(post, it) }
    }

    /** 回复目标必须能在当前详情里按 (username, id, id2) 唯一定位。 */
    fun replyProblem(post: MomentPost, target: MomentComment): String? {
        if (target.username.isBlank()) return tr("无法回复这条评论（缺少作者）。")
        if (target.id == 0) return tr("无法回复这条评论（评论编号无效）。")
        if (target.id == null && target.id2 == null) return tr("无法回复这条评论（缺少评论编号）。")
        if (target.id2 != null && !canonicalWide(target.id2)) return tr("无法回复这条评论（评论编号无效）。")
        val matches = post.comments.count {
            it.username == target.username && it.id == target.id && it.id2 == target.id2
        }
        if (matches != 1) return tr("回复的评论已变化，请重新读取详情后再试。")
        return null
    }

    fun deleteCommentProblem(post: MomentPost, comment: MomentComment, account: String): String? {
        if (post.deleted) return tr("该动态已删除。")
        val id = comment.id
        if (id == null || id == 0) return tr("这条评论没有可删除的编号。")
        if (comment.username != account && post.publisher != account) {
            return tr("只能删除自己的评论，或自己动态下的评论。")
        }
        if (post.comments.count { it.id == id } != 1) return tr("这条评论已变化，请重新读取详情后再试。")
        return null
    }

    fun deletePostProblem(post: MomentPost, account: String): String? = when {
        post.deleted -> tr("该动态已删除。")
        post.publisher != account -> tr("只能删除自己发布的动态。")
        else -> null
    }

    /**
     * 回执不是 moments_outcome 时返回 null（会话级错误由调用方按 error 码处理）；
     * 账号、operation 或 post 不匹配说明回执属于另一次写入，直接拒绝。
     */
    fun outcome(reply: JSONObject, account: String, operation: String, post: String): MomentsWriteOutcome? {
        if (reply.optString("kind") != "moments_outcome") return null
        require(reply.getString("account") == account) { tr("朋友圈响应账号不匹配。") }
        val value = reply.optJSONObject("momentsOutcome")
            ?: throw IllegalStateException(tr("朋友圈写入回执缺少结果。"))
        require(value.optString("operation") == operation && value.optString("post") == post) {
            tr("朋友圈写入回执与本次操作不匹配。")
        }
        return MomentsWriteOutcome(
            operation = value.optString("operation"),
            post = value.optString("post"),
            status = value.optString("status"),
            reason = value.optString("reason"),
            approvalRequired = reply.optString("error") == "approval_required",
            moments = reply.optJSONObject("moments"),
            momentPost = reply.optJSONObject("momentPost"),
        )
    }

    /** 会话级错误码（{"kind":"error","error":...}），用于区分“未提交”与“需重连”。 */
    fun problemCode(reply: JSONObject): String? =
        if (reply.optString("kind") == "error") reply.optString("error").takeIf(String::isNotEmpty) else null

    fun statusLabel(outcome: MomentsWriteOutcome): String = when (outcome.status) {
        "accepted" -> if (outcome.deleted) tr("已删除。") else tr("已生效。")
        "accepted_sync_pending" -> tr("已提交但尚未确认，请重新读取详情核对，勿重复发送。")
        "rejected" -> tr("服务端未接受本次操作，请重新读取详情后再试。")
        "needs_review" -> if (outcome.approvalRequired) {
            tr("当前账号需要重新授权，请重新连接后再试。")
        } else {
            tr("结果待确认，请重新读取详情查看，勿重复发送。")
        }
        "not_submitted" -> reasonLabel(outcome.reason).ifBlank { tr("未提交，请重新读取详情后再试。") }
        else -> outcome.status.ifBlank { tr("未知结果，请重新读取详情确认。") }
    }

    fun problemLabel(code: String): String = when (code) {
        "cancelled" -> tr("当前会话已结束，请返回后重试。")
        "invalid_state", "approval_required" -> tr("当前账号会话不可用，请重新连接。")
        else -> tr("未取得有效的写入回执，请重新读取详情确认。")
    }

    fun reasonLabel(reason: String): String = when (reason) {
        "stale_or_invalid_intent", "target_changed" -> tr("动态内容已变化，请重新读取详情后再试。")
        "invalid_target" -> tr("目标动态无效，请重新读取详情。")
        "own_post_deleted", "post_deleted" -> tr("该动态已被删除。")
        "like_state_changed" -> tr("点赞状态已变化，请重新读取详情后再试。")
        "comment_not_owned_or_missing" -> tr("这条评论已不存在或不属于你，请重新读取详情。")
        "reply_target_missing" -> tr("回复的评论已不存在，请重新读取详情。")
        "post_not_owned" -> tr("只能删除自己发布的动态。")
        "invalid_action" -> tr("该操作不被支持。")
        "readback_unavailable" -> tr("未能确认结果，请重新读取详情核对，勿重复发送。")
        "service_rejected" -> tr("朋友圈服务拒绝了本次操作，请稍后重试。")
        "account_ended", "scope_ended" -> tr("当前账号会话已结束，请重新连接。")
        "authorization_ended" -> tr("当前账号需要重新授权，请重新连接。")
        "sender_display_unavailable", "clock_unavailable", "sequence_unavailable" ->
            tr("本地环境暂不可用，本次未提交，可稍后重试。")
        "submission_result_unavailable" -> tr("提交结果未知，请重新读取详情确认，勿重复发送。")
        "deleted" -> tr("已删除。")
        else -> ""
    }

    private fun canonicalWide(value: String): Boolean =
        value.toULongOrNull()?.let { it != 0uL && it.toString() == value } == true
}
