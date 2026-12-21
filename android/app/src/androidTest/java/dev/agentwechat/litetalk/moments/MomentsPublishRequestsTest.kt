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
 * 朋友圈发表纯函数测试：PublishIntent 形状/本地预校验、回执强校验、状态文案。
 *
 * 无会话、无网络、不落盘：只验证「发给 Rust 的 JSON 只含契约允许的键」与「回执不可信时必须拒绝」。
 * 键名与 rust/crates/protocol-bridge/src/moments.rs 的 PublishIntent（deny_unknown_fields + camelCase）逐键对齐。
 */
class MomentsPublishRequestsTest {
    private val account = "wxid_me"
    private val operation = "11111111-2222-3333-4444-555555555555"
    private val createdAt = 1_700_000_000L

    // ---- intent 请求体 ----

    @Test
    fun friendsTextIntentCarriesExactlyTheKeysTheRustContractDefaults() {
        val intent = textIntent("正文")
        assertEquals(
            setOf(
                "account", "operation", "createdAt", "visibility", "content", "mediaKind",
                "visibleUsers", "visibleTagIds", "hiddenUsers", "hiddenTagIds", "remindUsers",
            ),
            keys(intent),
        )
        assertEquals(account, intent.getString("account"))
        assertEquals(operation, intent.getString("operation"))
        assertEquals(createdAt, intent.getLong("createdAt"))
        assertEquals("friends", intent.getString("visibility"))
        assertEquals("正文", intent.getString("content"))
        assertEquals("none", intent.getString("mediaKind"))
        assertEquals(0, intent.getJSONArray("visibleUsers").length())
        assertEquals(0, intent.getJSONArray("visibleTagIds").length())
        assertEquals(0, intent.getJSONArray("hiddenUsers").length())
        assertEquals(0, intent.getJSONArray("hiddenTagIds").length())
        assertEquals(0, intent.getJSONArray("remindUsers").length())
        // location / shareCard / videoMultiSpec / uploadScene / fileEncrypted 等可选键一律不写：
        // 缺省组合正好命中 Rust 的 standard_moments_upload 判定，多写一个键都会被 deny_unknown_fields 整包拒绝。
        assertFalse(intent.has("fileEncrypted"))
        assertFalse(intent.has("location"))
        assertFalse(intent.has("shareCard"))
        assertFalse(intent.has("videoMultiSpec"))
        assertFalse(intent.has("uploadScene"))
        assertFalse(intent.has("videoDurationSeconds"))
        assertFalse(intent.has("platformContext"))
    }

    @Test
    fun onlyMeOmitsRemindUsersBecauseRustRequiresAnEmptyList() {
        val intent = MomentsPublish.intent(
            account, operation, createdAt, "only_me", "正文", "none", 0,
            remindUsers = listOf("wxid_friend"),
        )
        assertEquals("only_me", intent.getString("visibility"))
        assertFalse(intent.has("remindUsers"))
        assertEquals(10, keys(intent).size)
    }

    @Test
    fun videoIntentWritesTheDurationAndImageIntentDoesNot() {
        val video = MomentsPublish.intent(account, operation, createdAt, "friends", "正文", "video", 0, videoSeconds = 17L)
        assertEquals("video", video.getString("mediaKind"))
        assertEquals(17L, video.getLong("videoDurationSeconds"))
        assertTrue(keys(video).contains("videoDurationSeconds"))

        val images = MomentsPublish.intent(account, operation, createdAt, "friends", "", "images", 3)
        assertEquals("images", images.getString("mediaKind"))
        assertFalse(images.has("videoDurationSeconds"))
        assertEquals(0, images.getJSONArray("remindUsers").length())
    }

    @Test
    fun platformContextIsOmittedWhenNullAndCopiedVerbatimOtherwise() {
        assertFalse(textIntent("正文").has("platformContext"))
        val context = JSONObject().put("osVersion", "35").put("hwNcpu", 8)
        val intent = MomentsPublish.intent(
            account, operation, createdAt, "friends", "正文", "none", 0, platformContext = context,
        )
        val copied = intent.getJSONObject("platformContext")
        assertEquals("35", copied.getString("osVersion"))
        assertEquals(8, copied.getInt("hwNcpu"))
        assertEquals(setOf("hwNcpu", "osVersion"), keys(copied))
    }

    @Test
    fun audienceListsAreDeduplicatedAndSorted() {
        val intent = MomentsPublish.intent(
            account, operation, createdAt, "visible_to", "正文", "none", 0,
            visibleUsers = listOf("wxid_b", "wxid_a", "wxid_b"),
            hiddenUsers = listOf("wxid_d", "wxid_c"),
            remindUsers = listOf("wxid_f", "wxid_e"),
        )
        assertEquals(listOf("wxid_a", "wxid_b"), strings(intent.getJSONArray("visibleUsers")))
        assertEquals(listOf("wxid_c", "wxid_d"), strings(intent.getJSONArray("hiddenUsers")))
        assertEquals(listOf("wxid_e", "wxid_f"), strings(intent.getJSONArray("remindUsers")))
    }

    @Test
    fun intentRejectsNonCanonicalOperationOutOfRangeClockAndUnknownMediaKind() {
        rejects { MomentsPublish.intent(account, "not-a-uuid", createdAt, "friends", "正文", "none", 0) }
        rejects { MomentsPublish.intent(account, "ABCDEFAB-1234-4ABC-8DEF-ABCDEFABCDEF", createdAt, "friends", "正文", "none", 0) }
        rejects { MomentsPublish.intent(account, "abcdefab-1234-4abc-8def-ABCDEFABCDEF", createdAt, "friends", "正文", "none", 0) }
        rejects { MomentsPublish.intent(account, operation, 0L, "friends", "正文", "none", 0) }
        rejects { MomentsPublish.intent(account, operation, 0xffff_ffffL + 1, "friends", "正文", "none", 0) }
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "正文", "audio", 0) }
        // 上界本身合法：u32 秒。
        assertEquals(0xffff_ffffL, MomentsPublish.intent(account, operation, 0xffff_ffffL, "friends", "正文", "none", 0).getLong("createdAt"))
    }

    @Test
    fun intentRequiresTheFieldsEachMediaKindDependsOn() {
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "   ", "none", 0) }
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "", "images", 0) }
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "", "images", 10) }
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "", "video", 0, videoSeconds = 0L) }
        rejects { MomentsPublish.intent(account, operation, createdAt, "friends", "", "video", 0, videoSeconds = 121L) }
        // 图片可以没有正文；视频时长边界 1/120 合法。
        assertNotNull(MomentsPublish.intent(account, operation, createdAt, "friends", "", "images", 1))
        assertEquals(1L, MomentsPublish.intent(account, operation, createdAt, "friends", "", "video", 0, videoSeconds = 1L).getLong("videoDurationSeconds"))
        assertEquals(120L, MomentsPublish.intent(account, operation, createdAt, "friends", "", "video", 0, videoSeconds = 120L).getLong("videoDurationSeconds"))
    }

    @Test
    fun envelopeWrapsOnlyTheGenerationAndTheIntent() {
        val envelope = MomentsPublish.envelope(7L, textIntent("正文"))
        assertEquals(setOf("generation", "intent"), keys(envelope))
        assertEquals(7L, envelope.getLong("generation"))
        assertEquals(operation, envelope.getJSONObject("intent").getString("operation"))
    }

    // ---- 可见性 ----

    @Test
    fun visibilityFollowsTheImpliedAudience() {
        assertNull(MomentsPublish.visibilityProblem("friends", emptyList(), emptyList(), emptyList()))
        assertNull(MomentsPublish.visibilityProblem("only_me", emptyList(), emptyList(), emptyList()))
        // 本实现只暴露 users 列表（标签选择器未接入），因此「部分可见/不给谁看」必须自带至少一位联系人。
        assertEquals("部分可见需要至少选择一位联系人。", MomentsPublish.visibilityProblem("visible_to", emptyList(), emptyList(), emptyList()))
        assertNull(MomentsPublish.visibilityProblem("visible_to", listOf("wxid_a"), emptyList(), emptyList()))
        assertEquals("不给谁看需要至少选择一位联系人。", MomentsPublish.visibilityProblem("hidden_from", emptyList(), emptyList(), emptyList()))
        assertNull(MomentsPublish.visibilityProblem("hidden_from", emptyList(), listOf("wxid_a"), emptyList()))
        assertEquals("未知的可见范围。", MomentsPublish.visibilityProblem("everyone", emptyList(), emptyList(), emptyList()))
    }

    @Test
    fun audienceLimitsAndTheOnlyMeRemindRuleAreEnforced() {
        val visible = List(MomentsPublish.MAX_VISIBLE_USERS) { "wxid_" + it }
        assertNull(MomentsPublish.visibilityProblem("visible_to", visible, emptyList(), emptyList()))
        assertNotNull(MomentsPublish.visibilityProblem("visible_to", visible + "wxid_extra", emptyList(), emptyList()))

        val hidden = List(MomentsPublish.MAX_HIDDEN_USERS) { "wxid_" + it }
        assertNull(MomentsPublish.visibilityProblem("hidden_from", emptyList(), hidden, emptyList()))
        assertNotNull(MomentsPublish.visibilityProblem("hidden_from", emptyList(), hidden + "wxid_extra", emptyList()))

        val remind = List(MomentsPublish.MAX_REMIND_USERS) { "wxid_" + it }
        assertNull(MomentsPublish.visibilityProblem("friends", emptyList(), emptyList(), remind))
        assertNotNull(MomentsPublish.visibilityProblem("friends", emptyList(), emptyList(), remind + "wxid_extra"))

        assertEquals("仅自己可见时不能提醒他人。", MomentsPublish.visibilityProblem("only_me", emptyList(), emptyList(), listOf("wxid_a")))
    }

    // ---- 正文/媒体 ----

    @Test
    fun contentProblemRejectsOversizedTextAndControlCharacters() {
        assertNull(MomentsPublish.contentProblem(""))
        // 纯空白由调用方（发布页/Publisher）另行拦截：contentProblem 只负责长度与控制字符。
        assertNull(MomentsPublish.contentProblem("   "))
        assertNull(MomentsPublish.contentProblem("x".repeat(MomentsPublish.MAX_CONTENT_BYTES)))
        assertEquals("正文超出 16384 字节上限。", MomentsPublish.contentProblem("x".repeat(MomentsPublish.MAX_CONTENT_BYTES + 1)))
        assertNull(MomentsPublish.contentProblem("a\tb\nc\rd"))
        for (control in listOf("\u0000", "\u0001", "\u0008", "\u001f", "\u007f")) {
            assertEquals("正文包含不支持的控制字符。", MomentsPublish.contentProblem("a" + control + "b"))
        }
    }

    @Test
    fun contentProblemMeasuresUtf8BytesNotCharacters() {
        // 「中」占 3 字节：5461 个字符 16383 字节，5462 个字符 16386 字节。
        assertNull(MomentsPublish.contentProblem("中".repeat(5461)))
        assertNotNull(MomentsPublish.contentProblem("中".repeat(5462)))
    }

    @Test
    fun imageProblemRequiresARealJpegWithinFourMebibytes() {
        assertNotNull(MomentsPublish.imageProblem(ByteArray(0)))
        assertNotNull(MomentsPublish.imageProblem(ByteArray(3)))
        assertNotNull(MomentsPublish.imageProblem(ByteArray(64)))
        assertNull(MomentsPublish.imageProblem(jpeg(4)))
        assertNull(MomentsPublish.imageProblem(jpeg(64 * 1024)))
        // 有合法头尾但超 4 MiB。
        assertNotNull(MomentsPublish.imageProblem(jpeg(MomentsPublish.MAX_IMAGE_BYTES + 1)))
        assertTrue(MomentsPublish.isJpeg(jpeg(64)))
        assertFalse(MomentsPublish.isJpeg(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00)))
    }

    @Test
    fun videoProblemEnforcesEveryMoviePosterAndDurationBound() {
        val movie = mp4(1024)
        val poster = jpeg(MomentsPublish.MIN_POSTER_BYTES)
        assertNull(MomentsPublish.videoProblem(movie, poster, 10L))
        assertNull(MomentsPublish.videoProblem(movie, jpeg(MomentsPublish.MAX_POSTER_BYTES), 1L))
        assertNull(MomentsPublish.videoProblem(movie, poster, MomentsPublish.MAX_VIDEO_SECONDS.toLong()))

        assertEquals("视频文件为空或不完整。", MomentsPublish.videoProblem(ByteArray(12), poster, 10L))
        assertEquals("视频超出 16 MiB 上限，请剪辑后再发表。", MomentsPublish.videoProblem(mp4(MomentsPublish.MAX_VIDEO_BYTES + 1), poster, 10L))
        assertEquals("只支持 MP4 视频。", MomentsPublish.videoProblem(ByteArray(1024), poster, 10L))
        assertEquals("视频封面不可用，请换一个视频。", MomentsPublish.videoProblem(movie, jpeg(MomentsPublish.MIN_POSTER_BYTES - 1), 10L))
        assertEquals("视频封面不可用，请换一个视频。", MomentsPublish.videoProblem(movie, jpeg(MomentsPublish.MAX_POSTER_BYTES + 1), 10L))
        assertEquals("视频封面必须是 JPEG。", MomentsPublish.videoProblem(movie, ByteArray(MomentsPublish.MIN_POSTER_BYTES), 10L))
        assertEquals("视频需在 1–120 秒之间。", MomentsPublish.videoProblem(movie, poster, 0L))
        assertEquals("视频需在 1–120 秒之间。", MomentsPublish.videoProblem(movie, poster, MomentsPublish.MAX_VIDEO_SECONDS.toLong() + 1))

        assertTrue(MomentsPublish.isMp4(movie))
        assertFalse(MomentsPublish.isMp4(mp4(12)))
    }

    @Test
    fun mediaKindOfCoversEveryCombination() {
        assertEquals("none", MomentsPublish.mediaKindOf(0, false))
        assertEquals("images", MomentsPublish.mediaKindOf(1, false))
        assertEquals("images", MomentsPublish.mediaKindOf(MomentsPublish.MAX_IMAGES, false))
        assertNull(MomentsPublish.mediaKindOf(MomentsPublish.MAX_IMAGES + 1, false))
        assertNull(MomentsPublish.mediaKindOf(-1, false))
        assertEquals("video", MomentsPublish.mediaKindOf(0, true))
        assertNull(MomentsPublish.mediaKindOf(1, true))
    }

    // ---- 回执映射 ----

    @Test
    fun acceptedOutcomeRequiresACanonicalPostIdAndThePost() {
        val momentPost = JSONObject().put("id", "42").put("content", "正文")
        val outcome = MomentsPublish.outcome(
            reply(status = "accepted", postId = "42", momentPost = momentPost, moments = JSONObject().put("account", account)),
            account, operation,
        )
        assertEquals(operation, outcome.operation)
        assertEquals("accepted", outcome.status)
        assertTrue(outcome.accepted)
        assertFalse(outcome.syncPending)
        assertTrue(outcome.published)
        assertTrue(outcome.clearsDraft)
        assertFalse(MomentsPublish.keepsRecord(outcome))
        assertEquals("42", outcome.postID)
        assertNotNull(outcome.moments)
        assertEquals("正文", outcome.momentPost!!.getString("content"))
        assertNull(outcome.reason)
        assertNull(outcome.code)
        assertFalse(outcome.approvalRequired)
        assertEquals("已发表", MomentsPublish.statusLabel(outcome.status))
        assertEquals("朋友圈已发布。", MomentsPublish.outcomeLabel(outcome))
    }

    @Test
    fun syncPendingOutcomeIsPublishedButNeverClearsTheDraft() {
        val outcome = MomentsPublish.outcome(
            reply(status = "accepted_sync_pending", postId = "18446744073709551615", momentPost = JSONObject().put("id", "18446744073709551615")),
            account, operation,
        )
        assertFalse(outcome.accepted)
        assertTrue(outcome.syncPending)
        assertTrue(outcome.published)
        // 只有明确 accepted 才能清空草稿并解除锁定。
        assertFalse(outcome.clearsDraft)
        assertTrue(MomentsPublish.keepsRecord(outcome))
        assertEquals("已发表，等待同步", MomentsPublish.statusLabel(outcome.status))
        assertEquals("微信已接受发布，正在同步状态……", MomentsPublish.outcomeLabel(outcome))
    }

    @Test
    fun rejectedAndNotSubmittedOutcomesMustNotCarryAPostId() {
        val rejected = MomentsPublish.outcome(
            reply(status = "rejected", reason = "service_rejected", code = 12), account, operation,
        )
        assertTrue(rejected.rejected)
        assertFalse(rejected.published)
        assertFalse(rejected.clearsDraft)
        assertNull(rejected.postID)
        assertNull(rejected.momentPost)
        assertEquals(12, rejected.code)
        assertEquals("服务端拒绝", MomentsPublish.statusLabel(rejected.status))
        assertTrue(MomentsPublish.outcomeLabel(rejected).contains("错误码 12"))
        assertTrue(MomentsPublish.outcomeLabel(rejected).contains("不会自动重发"))

        val mediaRejected = MomentsPublish.outcome(
            reply(status = "rejected", reason = "media_upload_rejected"), account, operation,
        )
        assertEquals("微信拒绝了媒体上传，未发送动态发布请求。", MomentsPublish.outcomeLabel(mediaRejected))

        val notSubmitted = MomentsPublish.outcome(
            reply(status = "not_submitted", reason = "clock_unavailable"), account, operation,
        )
        assertTrue(notSubmitted.notSubmitted)
        assertEquals("未提交", MomentsPublish.statusLabel(notSubmitted.status))
        assertEquals(MomentsPublish.notSubmittedLabel("clock_unavailable"), MomentsPublish.outcomeLabel(notSubmitted))
    }

    @Test
    fun approvalRequiredIsReadFromTheErrorField() {
        val approval = MomentsPublish.outcome(
            reply(status = "needs_review", reason = "authorization_ended", error = "approval_required"),
            account, operation,
        )
        assertTrue(approval.approvalRequired)
        assertFalse(approval.clearsDraft)
        val plain = MomentsPublish.outcome(reply(status = "needs_review", reason = "result_unavailable"), account, operation)
        assertFalse(plain.approvalRequired)
        assertEquals("结果未知", MomentsPublish.statusLabel(plain.status))
        assertTrue(MomentsPublish.outcomeLabel(plain).contains("不会自动重发"))
        val uncertain = MomentsPublish.outcome(reply(status = "needs_review", reason = "media_upload_uncertain"), account, operation)
        assertEquals("媒体上传结果未知，未发送动态发布请求。请先核对，避免重复上传。", MomentsPublish.outcomeLabel(uncertain))
    }

    @Test
    fun outcomeRejectsMismatchedEnvelopesAndImpossiblePostCombinations() {
        rejects { MomentsPublish.outcome(reply(status = "accepted").put("kind", "moments_outcome"), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "accepted").put("account", "wxid_other"), account, operation) }
        rejects { MomentsPublish.outcome(reply(operation = "22222222-2222-3333-4444-555555555555", status = "accepted"), account, operation) }
        rejects { MomentsPublish.outcome(JSONObject().put("kind", "moments_publish_outcome").put("account", account), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "surprise"), account, operation) }
        // accepted 系缺少 postId / momentPost。
        rejects { MomentsPublish.outcome(reply(status = "accepted"), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "accepted", postId = "42"), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "accepted", momentPost = JSONObject().put("id", "42")), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "accepted_sync_pending", postId = "42"), account, operation) }
        // postId 必须规范：前导零 / 非数字都不行。
        rejects { MomentsPublish.outcome(reply(status = "accepted", postId = "042", momentPost = JSONObject()), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "accepted", postId = "4a", momentPost = JSONObject()), account, operation) }
        // 非 accepted 系带上 postId / momentPost 同样不可信。
        rejects { MomentsPublish.outcome(reply(status = "rejected", postId = "42"), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "needs_review", postId = "42"), account, operation) }
        rejects { MomentsPublish.outcome(reply(status = "not_submitted", momentPost = JSONObject()), account, operation) }
    }

    @Test
    fun canonicalPostIdRejectsEverythingOutsideNonZeroDecimal() {
        assertTrue(MomentsPublish.canonicalPostID("1"))
        assertTrue(MomentsPublish.canonicalPostID("42"))
        assertTrue(MomentsPublish.canonicalPostID("18446744073709551615"))
        assertFalse(MomentsPublish.canonicalPostID(null))
        assertFalse(MomentsPublish.canonicalPostID(""))
        assertFalse(MomentsPublish.canonicalPostID("0"))
        assertFalse(MomentsPublish.canonicalPostID("00"))
        assertFalse(MomentsPublish.canonicalPostID("042"))
        assertFalse(MomentsPublish.canonicalPostID("12a"))
        assertFalse(MomentsPublish.canonicalPostID(" 42"))
        // 超过 20 位。
        assertFalse(MomentsPublish.canonicalPostID("184467440737095516151"))
        // 超出 u64 上界。
        assertFalse(MomentsPublish.canonicalPostID("18446744073709551616"))
    }

    @Test
    fun labelsCoverEveryDocumentedStateAndReason() {
        assertEquals("已发表", MomentsPublish.statusLabel("accepted"))
        assertEquals("已发表，等待同步", MomentsPublish.statusLabel("accepted_sync_pending"))
        assertEquals("服务端拒绝", MomentsPublish.statusLabel("rejected"))
        assertEquals("未提交", MomentsPublish.statusLabel("not_submitted"))
        assertEquals("结果未知", MomentsPublish.statusLabel("needs_review"))

        assertEquals("未提交；草稿已保留。", MomentsPublish.notSubmittedLabel(null))
        assertEquals("未提交；草稿已保留。", MomentsPublish.notSubmittedLabel(""))
        assertEquals("未提交：当前账号与会话不一致。", MomentsPublish.notSubmittedLabel("account_mismatch"))
        assertEquals("未提交：上一条发表仍在处理中。", MomentsPublish.notSubmittedLabel("busy"))
        assertTrue(MomentsPublish.notSubmittedLabel("scope_ended").contains("已取消"))
        assertTrue(MomentsPublish.notSubmittedLabel("unsupported_mixed_media").contains("混发"))
        assertEquals("未提交（surprise_reason）；草稿已保留。", MomentsPublish.notSubmittedLabel("surprise_reason"))
    }

    // ---- fixtures ----

    private fun textIntent(content: String): JSONObject = MomentsPublish.intent(
        account, operation, createdAt, "friends", content, "none", 0,
    )

    private fun reply(
        status: String,
        operation: String = this.operation,
        reason: String? = null,
        postId: String? = null,
        momentPost: JSONObject? = null,
        moments: JSONObject? = null,
        code: Int? = null,
        error: String? = null,
    ): JSONObject {
        val node = JSONObject().put("operation", operation).put("status", status)
        if (reason != null) node.put("reason", reason)
        if (postId != null) node.put("postId", postId)
        if (momentPost != null) node.put("momentPost", momentPost)
        if (moments != null) node.put("moments", moments)
        if (code != null) node.put("code", code)
        if (error != null) node.put("error", error)
        return JSONObject()
            .put("kind", "moments_publish_outcome")
            .put("account", account)
            .put("momentsPublishOutcome", node)
    }

    /** 合法 JPEG：FFD8FF 开头、FFD9 结尾。 */
    private fun jpeg(size: Int): ByteArray {
        require(size >= 4)
        val bytes = ByteArray(size)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[size - 2] = 0xFF.toByte()
        bytes[size - 1] = 0xD9.toByte()
        return bytes
    }

    /** MP4：下标 4..7 为 ftyp。 */
    private fun mp4(size: Int): ByteArray {
        val bytes = ByteArray(size)
        if (size > 12) {
            bytes[4] = 0x66
            bytes[5] = 0x74
            bytes[6] = 0x79
            bytes[7] = 0x70
        }
        return bytes
    }

    /** org.json 的 JSONObject 只有 keys() 迭代器，没有 keySet()。 */
    private fun keys(value: JSONObject): Set<String> {
        val out = mutableSetOf<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) out += iterator.next()
        return out
    }

    private fun strings(value: JSONArray): List<String> = List(value.length()) { value.getString(it) }

    private fun rejects(block: () -> Unit): Exception {
        try { block() } catch (failure: Exception) { return failure }
        throw AssertionError("不符合契约的输入必须被拒绝")
    }
}
