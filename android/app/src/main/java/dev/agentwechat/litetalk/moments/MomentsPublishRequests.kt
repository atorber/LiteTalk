package dev.agentwechat.litetalk.moments

import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 朋友圈发表回执（Rust moments_publish_outcome 信封）：
 * {kind, account, momentsPublishOutcome:{operation,status,reason,code?,postId?,moments?,momentPost?,error?}}。
 * 状态取值：accepted / accepted_sync_pending / rejected / not_submitted / needs_review。
 *
 * postId 只在服务端确已生成动态时出现；accepted 与 syncPending 必须有规范 u64 postId，
 * rejected / notSubmitted 必须没有，否则整份回执不可信（与 iOS NativeIssue.invalidReply 同规则）。
 */
internal data class MomentsPublishOutcome(
    val operation: String,
    val status: String,
    val reason: String?,
    val code: Int?,
    val postID: String?,
    val moments: JSONObject?,
    val momentPost: JSONObject?,
    val approvalRequired: Boolean,
) {
    val accepted: Boolean get() = status == "accepted"

    /** 发布已被微信接受，但本机朋友圈快照尚未更新（列表稍后刷新）。仍属已发表。 */
    val syncPending: Boolean get() = status == "accepted_sync_pending"

    val notSubmitted: Boolean get() = status == "not_submitted"
    val rejected: Boolean get() = status == "rejected"

    /** 服务端已收下（含待追认）。 */
    val published: Boolean get() = accepted || syncPending

    /** 只有明确 accepted 才允许清空草稿并解除锁定；其余状态都必须保留现场。 */
    val clearsDraft: Boolean get() = accepted
}

/**
 * 朋友圈发表的纯函数部分：PublishIntent 构造与本地预校验、回执解析、状态文案。
 *
 * Rust PublishIntent（rust/crates/protocol-bridge/src/moments.rs:167-210）是 deny_unknown_fields，
 * 只有 account / operation / createdAt / visibility 是必填，其余都有 serde 默认值；
 * 因此构造器只写确实需要的键，可选键（location / shareCard / videoMultiSpec 等）一律不写。
 */
internal object MomentsPublish {

    /** moments.rs MAX_MOMENT_POST_IMAGES / native_session_moments.rs MAX_PUBLISH_MEDIA_ITEMS。 */
    const val MAX_IMAGES = 9
    /** moments.rs 正文上限（字节，UTF-8）。 */
    const val MAX_CONTENT_BYTES = 16 * 1024
    /** native_session_moments.rs 图片上限（picture 模块 MAX_UPLOAD_JPEG）。 */
    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
    /** native_session_moments.rs 视频上限（video 模块 MAX_BYTES）。 */
    const val MAX_VIDEO_BYTES = 16 * 1024 * 1024
    /** wechat_protocol::moments::MAX_SNS_COVER_BYTES（视频封面）。 */
    const val MAX_POSTER_BYTES = 192 * 1024
    const val MIN_POSTER_BYTES = 4 * 1024
    /** videos.rs MAX_SECONDS；Rust 侧另有 86400 的硬上限。 */
    const val MAX_VIDEO_SECONDS = 120
    const val MAX_VISIBLE_USERS = 2000
    const val MAX_HIDDEN_USERS = 2000
    const val MAX_REMIND_USERS = 200

    val OPERATION = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** 正文：≤16 KiB，只允许制表/换行/回车这三个控制字符（Rust 同一规则）。 */
    fun contentProblem(text: String): String? {
        if (text.toByteArray().size > MAX_CONTENT_BYTES) return tr("正文超出 16384 字节上限。")
        if (text.any { it.isISOControl() && it.code != 9 && it.code != 10 && it.code != 13 }) {
            return tr("正文包含不支持的控制字符。")
        }
        return null
    }

    /** 图片：4 B..4 MiB，JPEG（FFD8FF 开头、FFD9 结尾）；Rust 拒绝任何非 JPEG 字节。 */
    fun imageProblem(jpeg: ByteArray): String? {
        if (jpeg.size !in 4..MAX_IMAGE_BYTES) return tr("图片大小不在可发表范围（4 字节–4 MiB）。")
        if (!isJpeg(jpeg)) return tr("图片必须重新编码为 JPEG 后才能发表。")
        return null
    }

    fun isJpeg(bytes: ByteArray): Boolean = bytes.size >= 4 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() &&
        bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()

    /** 视频：movie 为 MP4（ftyp）、>12 字节、≤16 MiB；封面 JPEG 4–192 KiB；时长 1..120 秒。 */
    fun videoProblem(movie: ByteArray, poster: ByteArray, seconds: Long): String? {
        if (movie.size <= 12) return tr("视频文件为空或不完整。")
        if (movie.size > MAX_VIDEO_BYTES) return tr("视频超出 16 MiB 上限，请剪辑后再发表。")
        if (!isMp4(movie)) return tr("只支持 MP4 视频。")
        if (poster.size !in MIN_POSTER_BYTES..MAX_POSTER_BYTES) return tr("视频封面不可用，请换一个视频。")
        if (!isJpeg(poster)) return tr("视频封面必须是 JPEG。")
        if (seconds !in 1..MAX_VIDEO_SECONDS.toLong()) return tr("视频需在 1–120 秒之间。")
        return null
    }

    fun isMp4(bytes: ByteArray): Boolean =
        bytes.size > 12 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()

    /** 可见性：friends / only_me / visible_to / hidden_from；名单为空的部分可见/不给谁看直接拒绝。 */
    fun visibilityProblem(
        visibility: String,
        visibleUsers: List<String>,
        hiddenUsers: List<String>,
        remindUsers: List<String>,
    ): String? {
        when (visibility) {
            "friends", "only_me" -> Unit
            "visible_to" -> if (visibleUsers.isEmpty()) return tr("部分可见需要至少选择一位联系人。")
            "hidden_from" -> if (hiddenUsers.isEmpty()) return tr("不给谁看需要至少选择一位联系人。")
            else -> return tr("未知的可见范围。")
        }
        if (visibleUsers.size > MAX_VISIBLE_USERS) return tr("可见联系人数超出上限。")
        if (hiddenUsers.size > MAX_HIDDEN_USERS) return tr("不可见联系人数超出上限。")
        if (remindUsers.size > MAX_REMIND_USERS) return tr("提醒人数超出上限。")
        if (visibility == "only_me" && remindUsers.isNotEmpty()) return tr("仅自己可见时不能提醒他人。")
        return null
    }

    fun mediaKindOf(imageCount: Int, hasVideo: Boolean): String? = when {
        hasVideo && imageCount > 0 -> null
        hasVideo -> "video"
        imageCount in 1..MAX_IMAGES -> "images"
        imageCount == 0 -> "none"
        else -> null
    }

    /**
     * 构造 PublishIntent。不写入 location / shareCard / videoMultiSpec / uploadScene 等可选键：
     * 缺省组合正好命中 Rust 的 standard_moments_upload 判定（与 iOS 现网一致）。
     */
    fun intent(
        account: String,
        operation: String,
        createdAt: Long,
        visibility: String,
        content: String,
        mediaKind: String,
        imageCount: Int,
        videoSeconds: Long = 0,
        visibleUsers: List<String> = emptyList(),
        hiddenUsers: List<String> = emptyList(),
        remindUsers: List<String> = emptyList(),
        platformContext: JSONObject? = null,
    ): JSONObject {
        require(OPERATION.matches(operation)) { tr("operation 必须是规范 UUID") }
        require(createdAt in 1L..0xffff_ffffL) { tr("createdAt 超出 u32 范围") }
        require(mediaKind in listOf("none", "images", "video")) { tr("mediaKind 不在本实现范围") }
        if (mediaKind == "none") require(content.isNotBlank()) { tr("纯文字动态需要非空正文") }
        if (mediaKind == "images") require(imageCount in 1..MAX_IMAGES) { tr("图片数量必须在 1..9") }
        if (mediaKind == "video") require(videoSeconds in 1..MAX_VIDEO_SECONDS.toLong()) { tr("视频时长非法") }
        fun users(values: List<String>) = JSONArray().also { array ->
            values.distinct().sorted().forEach { array.put(it) }
        }
        val intent = JSONObject()
            .put("account", account)
            .put("operation", operation)
            .put("createdAt", createdAt)
            .put("visibility", visibility)
            .put("content", content)
            .put("mediaKind", mediaKind)
            .put("visibleUsers", users(visibleUsers))
            .put("visibleTagIds", JSONArray())
            .put("hiddenUsers", users(hiddenUsers))
            .put("hiddenTagIds", JSONArray())
        // 仅自己可见时 Rust 要求 remindUsers 必须为空；此时省略该键（默认空）。
        if (visibility != "only_me") intent.put("remindUsers", users(remindUsers))
        if (mediaKind == "video") intent.put("videoDurationSeconds", videoSeconds)
        if (platformContext != null) intent.put("platformContext", platformContext)
        return intent
    }

    /** control JSON：{generation, intent}；外层结构体是 deny_unknown_fields，多一个键就被整包拒绝。 */
    fun envelope(generation: Long, intent: JSONObject): JSONObject =
        JSONObject().put("generation", generation).put("intent", intent)

    fun canonicalPostID(value: String?): Boolean {
        if (value == null || value.isEmpty() || value.length > 20) return false
        if (value.length > 1 && value[0] == '0') return false
        if (value.any { it !in '0'..'9' }) return false
        val parsed = value.toULongOrNull() ?: return false
        return parsed in 1uL..ULong.MAX_VALUE
    }

    /**
     * 解析回执并强校验：kind/account/operation 必须匹配；published 必须有规范 postId；
     * rejected/not_submitted 必须没有 postId。任何不符都抛异常——调用方据此进入「结果未知」。
     */
    fun outcome(reply: JSONObject, account: String, operation: String): MomentsPublishOutcome {
        require(reply.optString("kind") == "moments_publish_outcome") { tr("回执 kind 不匹配") }
        require(reply.optString("account") == account) { tr("回执账号不匹配") }
        val node = reply.optJSONObject("momentsPublishOutcome")
            ?: throw IllegalArgumentException(tr("回执缺少 momentsPublishOutcome"))
        require(node.getString("operation") == operation) { tr("回执 operation 不匹配") }
        val status = node.getString("status")
        require(status in listOf("accepted", "accepted_sync_pending", "rejected", "not_submitted", "needs_review")) {
            tr("未知的发表状态：") + status
        }
        val postID = if (node.isNull("postId")) null else node.getString("postId")
        val moments = if (node.isNull("moments")) null else node.getJSONObject("moments")
        val momentPost = if (node.isNull("momentPost")) null else node.getJSONObject("momentPost")
        if (status == "accepted" || status == "accepted_sync_pending") {
            require(canonicalPostID(postID)) { tr("已发表的回执缺少规范 postId") }
            require(momentPost != null) { tr("已发表的回执缺少 momentPost") }
        } else {
            require(postID == null && momentPost == null) { tr("未发表的回执不应带 postId") }
        }
        return MomentsPublishOutcome(
            operation = operation,
            status = status,
            reason = if (node.isNull("reason")) null else node.optString("reason").takeIf { it.isNotEmpty() },
            code = if (node.isNull("code")) null else node.optInt("code"),
            postID = postID,
            moments = moments,
            momentPost = momentPost,
            approvalRequired = node.optString("error") == "approval_required",
        )
    }

    /** 需要用户核对现场的状态（草稿保留 + 入口锁定）。 */
    fun keepsRecord(outcome: MomentsPublishOutcome): Boolean = !outcome.clearsDraft

    fun statusLabel(status: String): String = when (status) {
        "accepted" -> tr("已发表")
        "accepted_sync_pending" -> tr("已发表，等待同步")
        "rejected" -> tr("服务端拒绝")
        "not_submitted" -> tr("未提交")
        else -> tr("结果未知")
    }

    /** 回执 → 面向用户的结果说明（与 iOS MomentsModel 文案同义）。 */
    fun outcomeLabel(outcome: MomentsPublishOutcome): String = when (outcome.status) {
        "accepted" -> tr("朋友圈已发布。")
        "accepted_sync_pending" -> tr("微信已接受发布，正在同步状态……")
        "rejected" -> when (outcome.reason) {
            "media_upload_rejected" -> tr("微信拒绝了媒体上传，未发送动态发布请求。")
            "service_rejected" -> tr("服务端拒绝本次发布") +
                (outcome.code?.let { tr("（错误码 ") + it + "）" } ?: "") + tr("；不会自动重发。")
            else -> tr("发布被拒绝；不会自动重发。")
        }
        "needs_review" -> when (outcome.reason) {
            "media_upload_uncertain" -> tr("媒体上传结果未知，未发送动态发布请求。请先核对，避免重复上传。")
            else -> tr("未取得明确发布回执，请在官方微信核对。不会自动重发。")
        }
        else -> notSubmittedLabel(outcome.reason)
    }

    fun notSubmittedLabel(reason: String?): String = when (reason) {
        null, "" -> tr("未提交；草稿已保留。")
        "account_mismatch" -> tr("未提交：当前账号与会话不一致。")
        "account_ended" -> tr("未提交：会话已结束，请重新登录。")
        "scope_ended", "cancelled" -> tr("未提交：前台会话或操作已取消。")
        "busy" -> tr("未提交：上一条发表仍在处理中。")
        "clock_unavailable" -> tr("未提交：设备时间异常，请校准时间后再发表。")
        "stale_or_invalid_intent" -> tr("未提交：这次发表的记录已失效（可能已提交过），请确认结果后再试。")
        "invalid_visibility" -> tr("未提交：可见范围不合法，请重新选择。")
        "invalid_location" -> tr("未提交：位置信息不合法。")
        "invalid_content" -> tr("未提交：正文超出上限或包含不支持的字符。")
        "invalid_media_payload" -> tr("未提交：媒体文件不符合要求，请重新选择。")
        "unsupported_mixed_media" -> tr("未提交：不支持同一条动态同时混发图片和视频。")
        "invalid_share_card" -> tr("未提交：分享卡片信息不完整或链接格式无效。")
        "platform_report_unavailable" -> tr("未提交：当前构建缺少平台报告数据，已阻止发送。")
        "upload_config_unavailable" -> tr("未提交：当前构建缺少 SNS 上传公钥配置，已阻止发送。")
        "invalid_video_config", "video_config_unavailable" -> tr("未提交：当前构建缺少视频多规格配置，已阻止发送。")
        "cdn_config_unavailable" -> tr("未提交：未能取得当前账号的朋友圈上传配置。")
        "media_upload_failed" -> tr("未提交：媒体上传未完成，未发送动态发布请求。")
        "favorite_unavailable", "favorite_changed" -> tr("未提交：收藏笔记已变更或暂不可读。")
        "submission_precondition_failed" -> tr("未提交：会话前置条件不满足。")
        "authorization_ended" -> tr("未提交：授权已失效，请重新登录。")
        else -> tr("未提交（") + reason + tr("）；草稿已保留。")
    }
}
