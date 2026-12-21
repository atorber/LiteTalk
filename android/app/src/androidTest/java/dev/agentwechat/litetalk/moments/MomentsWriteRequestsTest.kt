package dev.agentwechat.litetalk.moments

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * moments_submit 请求体与回执映射的纯构造测试（无会话、无网络、不提交任何写入）。
 *
 * 字段与 rust/crates/protocol-bridge/src/moments.rs 的 Intent 逐键对齐：
 * account / operation / post / version / kind / content / comment /
 * reply_comment_id / reply_comment_id2 / reply_username。
 */
class MomentsWriteRequestsTest {
    private val account = "wxid_me"
    private val version = "a".repeat(64)

    // ---- intent 请求体 ----

    @Test
    fun likeAndUnlikeCarryEveryIntentKeyWithNullOptionals() {
        val post = parseMoment(post("30"))
        for ((request, kind) in listOf(
            MomentsWrites.like(account, "op-1", post) to "like",
            MomentsWrites.unlike(account, "op-2", post) to "unlike",
        )) {
            assertEquals("moments_submit", request.getString("action"))
            val intent = request.getJSONObject("intent")
            assertEquals(
                setOf(
                    "account", "operation", "post", "version", "kind", "content",
                    "comment", "reply_comment_id", "reply_comment_id2", "reply_username",
                ),
                keys(intent),
            )
            assertEquals(account, intent.getString("account"))
            assertEquals(kind, intent.getString("kind"))
            assertEquals("30", intent.getString("post"))
            assertEquals(version, intent.getString("version"))
            assertEquals("", intent.getString("content"))
            assertTrue(intent.isNull("comment"))
            assertTrue(intent.isNull("reply_comment_id"))
            assertTrue(intent.isNull("reply_comment_id2"))
            assertTrue(intent.isNull("reply_username"))
            // generation 由 InboxController.bindFeatureRequest 注入，构造器不写。
            assertFalse(request.has("generation"))
            assertFalse(request.has("account"))
        }
        assertTrue(MomentsWrites.like(account, "op-3", post).getJSONObject("intent").getString("operation").isNotBlank())
    }

    @Test
    fun operationsAreUniquePerSubmission() {
        val first = MomentsWrites.newOperation()
        val second = MomentsWrites.newOperation()
        assertTrue(first.isNotBlank())
        assertFalse(first == second)
    }

    @Test
    fun commentKeepsContentAndReplyTargetIdentifiersVerbatim() {
        val target = comment("wxid_friend", id = 7, id2 = "18446744073709551615")
        val post = parseMoment(post("30").put("comments", JSONArray().put(target)))
        val reply = post.comments.single()
        val intent = MomentsWrites.comment(account, "op-1", post, "回复正文", reply).getJSONObject("intent")
        assertEquals("comment", intent.getString("kind"))
        assertEquals("回复正文", intent.getString("content"))
        assertEquals("wxid_friend", intent.getString("reply_username"))
        assertEquals(7, intent.getInt("reply_comment_id"))
        assertEquals("18446744073709551615", intent.getString("reply_comment_id2"))
        assertTrue(intent.isNull("comment"))

        // 顶层评论不写回复键：三个键仍存在但为 null。
        val top = MomentsWrites.comment(account, "op-2", post, "顶层评论").getJSONObject("intent")
        assertTrue(top.isNull("reply_username"))
        assertTrue(top.isNull("reply_comment_id"))
        assertTrue(top.isNull("reply_comment_id2"))
    }

    @Test
    fun replyTargetWithoutSignedIdKeepsNullIdAndWideId() {
        val wide = comment("wxid_friend", id = null, id2 = "12345678901234567890")
        val post = parseMoment(post("30").put("comments", JSONArray().put(wide)))
        val reply = post.comments.single()
        assertNull(reply.id)
        assertEquals("12345678901234567890", reply.id2)
        val intent = MomentsWrites.comment(account, "op-1", post, "回复", reply).getJSONObject("intent")
        assertTrue(intent.isNull("reply_comment_id"))
        assertEquals("12345678901234567890", intent.getString("reply_comment_id2"))
    }

    @Test
    fun deleteRequestsCarryOnlyTheCommentIdentifier() {
        val own = comment(account, id = 11)
        val post = parseMoment(post("30").put("comments", JSONArray().put(own)))
        val target = post.comments.single()
        val deleteComment = MomentsWrites.deleteComment(account, "op-1", post, target).getJSONObject("intent")
        assertEquals("delete_comment", deleteComment.getString("kind"))
        assertEquals(11, deleteComment.getInt("comment"))
        assertEquals("", deleteComment.getString("content"))
        assertTrue(deleteComment.isNull("reply_username"))
        assertTrue(deleteComment.isNull("reply_comment_id"))
        assertTrue(deleteComment.isNull("reply_comment_id2"))

        val deletePost = MomentsWrites.deletePost(account, "op-2", post).getJSONObject("intent")
        assertEquals("delete_post", deletePost.getString("kind"))
        assertTrue(deletePost.isNull("comment"))
        assertEquals("", deletePost.getString("content"))
    }

    @Test
    fun forgetRequestCarriesTheCanonicalPostIdOnly() {
        val request = MomentsWrites.forget("18446744073709551615")
        assertEquals("moments_forget", request.getString("action"))
        assertEquals("18446744073709551615", request.getString("id"))
        assertEquals(setOf("action", "id"), keys(request))
    }

    // ---- 本地前置判定 ----

    @Test
    fun likeAndUnlikeProblemsFollowTheReportedLikeState() {
        val notLiked = parseMoment(post("30").put("liked", false))
        assertNull(MomentsWrites.likeProblem(notLiked))
        assertNotNull(MomentsWrites.unlikeProblem(notLiked))

        val liked = parseMoment(post("30").put("liked", true))
        assertNotNull(MomentsWrites.likeProblem(liked))
        assertNull(MomentsWrites.unlikeProblem(liked))

        val unknown = parseMoment(post("30"))
        assertNull(unknown.liked)
        assertNotNull(MomentsWrites.likeProblem(unknown))
        assertNotNull(MomentsWrites.unlikeProblem(unknown))

        val deleted = parseMoment(post("30").put("liked", false).put("remote_deleted", true))
        assertTrue(deleted.deleted)
        assertNotNull(MomentsWrites.likeProblem(deleted))
        assertNotNull(MomentsWrites.unlikeProblem(deleted))
    }

    @Test
    fun commentProblemsRejectBlankOversizedAndDeletedTargets() {
        val post = parseMoment(post("30"))
        assertNotNull(MomentsWrites.commentProblem(post, "   ", null))
        assertNull(MomentsWrites.commentProblem(post, "正文", null))
        val limit = "x".repeat(MomentsWrites.MAX_COMMENT_BYTES)
        assertNull(MomentsWrites.commentProblem(post, limit, null))
        assertNotNull(MomentsWrites.commentProblem(post, limit + "x", null))
        // 字节而非字符：多字节内容按 UTF-8 长度计。
        assertNotNull(MomentsWrites.commentProblem(post, "中".repeat(MomentsWrites.MAX_COMMENT_BYTES / 3 + 1), null))
        val deleted = parseMoment(post("30").put("remote_deleted", true))
        assertNotNull(MomentsWrites.commentProblem(deleted, "正文", null))
    }

    @Test
    fun replyProblemsRequireAUniquelyLocatableTarget() {
        val target = comment("wxid_friend", id = 7, id2 = "9")
        val post = parseMoment(post("30").put("comments", JSONArray().put(target)))
        val parsed = post.comments.single()
        assertNull(MomentsWrites.replyProblem(post, parsed))
        assertNull(MomentsWrites.commentProblem(post, "回复", parsed))

        // 详情里已经找不到这条评论。
        assertNotNull(MomentsWrites.replyProblem(parseMoment(post("30")), parsed))
        // 同一条评论出现两次，无法唯一定位。
        val duplicated = parseMoment(post("30").put("comments", JSONArray().put(target).put(target)))
        assertNotNull(MomentsWrites.replyProblem(duplicated, parsed))
        // 缺少编号。
        val noIds = parseMoment(post("30").put("comments", JSONArray().put(comment("wxid_friend"))))
        assertNotNull(MomentsWrites.replyProblem(post, noIds.comments.single()))
        // 编号为 0。
        val zero = parseMoment(post("30").put("comments", JSONArray().put(comment("wxid_friend", id = 0))))
        assertNotNull(MomentsWrites.replyProblem(post, zero.comments.single()))
        // id2 不是规范的非零 u64 十进制串。
        val nonCanonical = parseMoment(post("30").put("comments", JSONArray().put(comment("wxid_friend", id = null, id2 = "0123"))))
        assertNotNull(MomentsWrites.replyProblem(post, nonCanonical.comments.single()))
    }

    @Test
    fun deleteProblemsEnforceOwnershipAndIdentifierPresence() {
        val mine = comment(account, id = 11)
        val other = comment("wxid_friend", id = 12)
        val own = parseMoment(post("30").put("comments", JSONArray().put(mine).put(other)))
        assertNull(MomentsWrites.deleteCommentProblem(own, own.comments.first(), account))

        // 自己的动态下可以删除别人的评论。
        assertNull(MomentsWrites.deleteCommentProblem(own, own.comments.last(), account))
        assertNotNull(MomentsWrites.deleteCommentProblem(own, own.comments.last(), "wxid_viewer"))

        val foreign = parseMoment(post("30").put("publisher", "wxid_author").put("comments", JSONArray().put(mine).put(other)))
        assertNull(MomentsWrites.deleteCommentProblem(foreign, foreign.comments.first(), account))
        assertNotNull(MomentsWrites.deleteCommentProblem(foreign, foreign.comments.last(), account))
        assertNull(MomentsWrites.deleteCommentProblem(foreign, foreign.comments.last(), "wxid_author"))

        val missingId = parseMoment(post("30").put("comments", JSONArray().put(comment(account))))
        assertNotNull(MomentsWrites.deleteCommentProblem(missingId, missingId.comments.single(), account))
        val duplicated = parseMoment(post("30").put("comments", JSONArray().put(mine).put(mine)))
        assertNotNull(MomentsWrites.deleteCommentProblem(duplicated, duplicated.comments.first(), account))

        assertNull(MomentsWrites.deletePostProblem(parseMoment(post("30")), account))
        assertNotNull(MomentsWrites.deletePostProblem(parseMoment(post("30").put("publisher", "wxid_author")), account))
        assertNotNull(MomentsWrites.deletePostProblem(parseMoment(post("30").put("remote_deleted", true)), account))
    }

    // ---- 回执映射 ----

    @Test
    fun acceptedOutcomeCarriesTheRefreshedSnapshotAndPost() {
        val outcome = MomentsWrites.outcome(
            outcomeReply("op-1", "30", status = "accepted", reason = "applied")
                .put("moments", snapshot())
                .put("momentPost", post("30").put("liked", true)),
            account, "op-1", "30",
        )
        assertNotNull(outcome)
        requireNotNull(outcome)
        assertTrue(outcome.accepted)
        assertFalse(outcome.deleted)
        assertFalse(outcome.requiresReadback)
        assertFalse(outcome.retryable)
        assertFalse(outcome.approvalRequired)
        assertNotNull(outcome.moments)
        assertEquals(true, parseMoment(outcome.momentPost!!).liked)
        assertEquals("已生效。", MomentsWrites.statusLabel(outcome))
    }

    @Test
    fun deletedOutcomeIsAcceptedButDistinct() {
        val outcome = MomentsWrites.outcome(
            outcomeReply("op-1", "30", status = "accepted", reason = "deleted"),
            account, "op-1", "30",
        )
        requireNotNull(outcome)
        assertTrue(outcome.accepted)
        assertTrue(outcome.deleted)
        assertEquals("已删除。", MomentsWrites.statusLabel(outcome))
        assertNull(outcome.moments)
        assertNull(outcome.momentPost)
    }

    @Test
    fun unconfirmedOutcomesRequireReadbackAndAreNeverRetriedAutomatically() {
        val needsReview = MomentsWrites.outcome(
            outcomeReply("op-1", "30", status = "needs_review", reason = "readback_unavailable"),
            account, "op-1", "30",
        )
        requireNotNull(needsReview)
        assertFalse(needsReview.accepted)
        assertTrue(needsReview.requiresReadback)
        assertFalse(needsReview.retryable)
        assertTrue(MomentsWrites.statusLabel(needsReview).contains("重新读取"))

        val approval = MomentsWrites.outcome(
            outcomeReply("op-2", "30", status = "needs_review", reason = "authorization_ended")
                .put("error", "approval_required"),
            account, "op-2", "30",
        )
        requireNotNull(approval)
        assertTrue(approval.approvalRequired)
        assertTrue(MomentsWrites.statusLabel(approval).contains("重新连接"))

        val notSubmitted = MomentsWrites.outcome(
            outcomeReply("op-3", "30", status = "not_submitted", reason = "clock_unavailable"),
            account, "op-3", "30",
        )
        requireNotNull(notSubmitted)
        assertTrue(notSubmitted.requiresReadback)
        assertTrue(notSubmitted.retryable)
        assertEquals(MomentsWrites.reasonLabel("clock_unavailable"), MomentsWrites.statusLabel(notSubmitted))

        val stale = MomentsWrites.outcome(
            outcomeReply("op-4", "30", status = "not_submitted", reason = "stale_or_invalid_intent"),
            account, "op-4", "30",
        )
        requireNotNull(stale)
        assertFalse(stale.retryable)
        assertTrue(MomentsWrites.statusLabel(stale).contains("重新读取"))
    }

    @Test
    fun unknownStatusOrReasonNeverPretendsSuccess() {
        val unknown = MomentsWrites.outcome(
            outcomeReply("op-1", "30", status = "surprise", reason = "surprise"),
            account, "op-1", "30",
        )
        requireNotNull(unknown)
        assertFalse(unknown.accepted)
        assertTrue(unknown.requiresReadback)
        assertEquals("surprise", MomentsWrites.statusLabel(unknown))
        assertEquals("", MomentsWrites.reasonLabel("surprise"))
        assertTrue(MomentsWrites.problemLabel("surprise").contains("重新读取"))
    }

    @Test
    fun outcomeIsNullForOtherKindsAndRejectsMismatchedEnvelopes() {
        assertNull(MomentsWrites.outcome(JSONObject().put("kind", "moments_detail"), account, "op-1", "30"))
        assertNull(MomentsWrites.outcome(JSONObject().put("kind", "error").put("error", "cancelled"), account, "op-1", "30"))
        rejects { MomentsWrites.outcome(outcomeReply("op-1", "30").put("account", "wxid_other"), account, "op-1", "30") }
        rejects { MomentsWrites.outcome(outcomeReply("op-2", "30"), account, "op-1", "30") }
        rejects { MomentsWrites.outcome(outcomeReply("op-1", "31"), account, "op-1", "30") }
        rejects { MomentsWrites.outcome(JSONObject().put("kind", "moments_outcome").put("account", account), account, "op-1", "30") }
    }

    @Test
    fun sessionLevelProblemsAreSeparatedFromOutcomes() {
        assertEquals("cancelled", MomentsWrites.problemCode(JSONObject().put("kind", "error").put("error", "cancelled")))
        assertNull(MomentsWrites.problemCode(outcomeReply("op-1", "30")))
        assertNull(MomentsWrites.problemCode(JSONObject().put("kind", "error")))
        assertTrue(MomentsWrites.problemLabel("cancelled").contains("会话已结束"))
        assertTrue(MomentsWrites.problemLabel("approval_required").contains("重新连接"))
    }

    // ---- fixtures ----

    private fun outcomeReply(
        operation: String,
        post: String,
        status: String = "accepted",
        reason: String = "applied",
    ): JSONObject = JSONObject()
        .put("kind", "moments_outcome")
        .put("account", account)
        .put(
            "momentsOutcome",
            JSONObject()
                .put("operation", operation)
                .put("post", post)
                .put("status", status)
                .put("reason", reason),
        )

    private fun snapshot(): JSONObject = JSONObject()
        .put("account", account)
        .put("posts", JSONArray().put(post("30")))
        .put("canLoadMore", false)
        .put("limited", false)

    private fun comment(username: String, id: Int? = null, id2: String? = null): JSONObject = JSONObject()
        .put("id", id ?: JSONObject.NULL)
        .put("id2", id2 ?: JSONObject.NULL)
        .put("username", username)
        .put("nickname", "")
        .put("content", "评论正文")
        .put("created_at", 1_700_000_001L)

    private fun post(id: String): JSONObject = JSONObject()
        .put("id", id)
        .put("publisher", account)
        .put("nickname", "")
        .put("created_at", 1_700_000_000L)
        .put("content", "正文")
        .put("media_count", 0)
        .put("media", JSONArray())
        .put("media_issue", JSONObject.NULL)
        .put("share", JSONObject.NULL)
        .put("liked", JSONObject.NULL)
        .put("like_count", JSONObject.NULL)
        .put("comment_count", JSONObject.NULL)
        .put("likes", JSONArray())
        .put("comments", JSONArray())
        .put("version", version)

    /** org.json 的 JSONObject 只有 keys() 迭代器，没有 keySet()。 */
    private fun keys(value: JSONObject): Set<String> {
        val out = mutableSetOf<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) out += iterator.next()
        return out
    }

    private fun rejects(block: () -> Unit): Exception {
        try { block() } catch (failure: Exception) { return failure }
        throw AssertionError("不匹配的回执必须被拒绝")
    }
}
