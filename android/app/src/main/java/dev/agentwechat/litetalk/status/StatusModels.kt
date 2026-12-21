package dev.agentwechat.litetalk.status

/** iOS `TextStatusIconPayload`：状态图标列表里的一项。 */
internal data class TextStatusIcon(
    val iconId: String,
    val label: String,
    val groupName: String,
)

/** iOS `TextStatusRecordPayload`：我发布过的状态（历史记录）。 */
internal data class TextStatusRecord(
    val statusId: String,
    val iconId: String,
    val topicTitle: String?,
    val description: String,
    val createTime: Long,
    val likedCount: Int,
)

/** iOS `FriendTextStatusPayload`：好友当前的状态。 */
internal data class FriendTextStatus(
    val username: String,
    val statusId: String,
    val iconId: String,
    val topicTitle: String?,
    val description: String,
    val createTime: Long,
    val expireTime: Long,
)

/** iOS `TextStatusLikedUserPayload`：给我状态点过赞的人。 */
internal data class TextStatusLikedUser(
    val nickname: String,
    val headImgUrl: String?,
    val hashUsername: String,
    val createTime: Long,
)

/** iOS `TextStatusSocialReplyPayload`：text_status_social 的回执。 */
internal data class TextStatusSocialReply(
    val likedCount: Int,
    val liveMemberCount: Int,
    val referencedCount: Int,
    val likeds: List<TextStatusLikedUser>,
    val liked: Boolean?,
)

/** iOS `TextStatusReplyPayload`：icons / histories / publish / clear 共用的回执。 */
internal data class TextStatusReply(
    val icons: List<TextStatusIcon>,
    val histories: List<TextStatusRecord>,
    val publishedStatusId: String?,
)

/** iOS `TextStatusSnapshotPayload`：当前生效中的状态快照。 */
internal data class TextStatusSnapshot(
    val statusId: String,
    val iconId: String,
    val topicTitle: String?,
    val description: String,
    val createTime: Long,
    val expireTime: Long,
)

/**
 * get_own_profile 回执里本面板需要的部分。
 *
 * Android 的 profile 包只解析了自己的字段，没有 textStatusId / textStatus，
 * 所以 status 包直接读取 mobileFeature.ownProfile 的原始 JSON。 [textStatusId]
 * 是服务端 profile 上记录的状态 id；[textStatus] 可能是 null。
 */
internal data class OwnTextStatus(
    val textStatusId: String?,
    val textStatus: TextStatusSnapshot?,
)
