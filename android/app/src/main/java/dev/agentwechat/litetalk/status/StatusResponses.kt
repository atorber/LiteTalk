package dev.agentwechat.litetalk.status

import org.json.JSONArray
import org.json.JSONObject

/** 一次功能请求失败：code 是 Rust 错误码，detail 是宿主调用异常信息。 */
internal data class TextStatusFailure(
    val code: String,
    val detail: String? = null,
)

/** 与 official / profile 包同样的结果信封；成功时携带解析后的模型。 */
internal sealed interface TextStatusOutcome<out T> {
    data class Success<T>(val value: T) : TextStatusOutcome<T>
    data class Failure(val failure: TextStatusFailure) : TextStatusOutcome<Nothing>

    companion object {
        const val CODE_MALFORMED = "malformed"
        const val CODE_UNEXPECTED_KIND = "unexpected_kind"
        const val CODE_UNKNOWN = "unknown"
        const val CODE_CALL_FAILED = "call_failed"
    }
}

/**
 * 微信状态回执解析。
 *
 * 成功回执：`{"kind":"mobileFeature","mobileFeature":{...}}`；
 * 失败回执：`{"kind":"error","error":"<code>"}`。
 * 必需字段缺失判 malformed；数组中的单条坏记录只丢弃该条。
 */
internal object StatusResponses {
    private const val KIND_MOBILE_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"

    /** 拆 mobile_feature 信封，成功时返回 mobileFeature 对象。 */
    fun envelope(reply: JSONObject): TextStatusOutcome<JSONObject> = when (reply.stringOrNull("kind")) {
        KIND_MOBILE_FEATURE ->
            reply.objectOrNull("mobileFeature")?.let { TextStatusOutcome.Success(it) } ?: malformed()
        KIND_ERROR ->
            TextStatusOutcome.Failure(TextStatusFailure(reply.stringOrNull("error") ?: TextStatusOutcome.CODE_UNKNOWN))
        null -> malformed()
        else -> TextStatusOutcome.Failure(TextStatusFailure(TextStatusOutcome.CODE_UNEXPECTED_KIND))
    }

    /** text_status_icons / text_status_histories / text_status_publish / text_status_clear 回执。 */
    fun textStatus(reply: JSONObject): TextStatusOutcome<TextStatusReply> =
        when (val env = envelope(reply)) {
            is TextStatusOutcome.Success -> textStatusPayload(env.value)
            is TextStatusOutcome.Failure -> env
        }

    fun textStatusPayload(payload: JSONObject): TextStatusOutcome<TextStatusReply> {
        val source = payload.objectOrNull("textStatus") ?: return malformed()
        val icons = source.arrayOrNull("icons") ?: return malformed()
        val histories = source.arrayOrNull("histories") ?: return malformed()
        return TextStatusOutcome.Success(
            TextStatusReply(
                icons = parseIcons(icons),
                histories = parseHistories(histories),
                publishedStatusId = source.stringOrNull("publishedStatusId"),
            ),
        )
    }

    /** text_status_friends_get 回执：mobileFeature.friendTextStatuses。 */
    fun friendTextStatuses(reply: JSONObject): TextStatusOutcome<List<FriendTextStatus>> =
        when (val env = envelope(reply)) {
            is TextStatusOutcome.Success -> friendTextStatusesPayload(env.value)
            is TextStatusOutcome.Failure -> env
        }

    fun friendTextStatusesPayload(payload: JSONObject): TextStatusOutcome<List<FriendTextStatus>> {
        val array = payload.arrayOrNull("friendTextStatuses") ?: return malformed()
        return TextStatusOutcome.Success(parseFriends(array))
    }

    /** text_status_social 回执：mobileFeature.textStatusSocial。 */
    fun social(reply: JSONObject): TextStatusOutcome<TextStatusSocialReply> =
        when (val env = envelope(reply)) {
            is TextStatusOutcome.Success -> socialPayload(env.value)
            is TextStatusOutcome.Failure -> env
        }

    fun socialPayload(payload: JSONObject): TextStatusOutcome<TextStatusSocialReply> {
        val source = payload.objectOrNull("textStatusSocial") ?: return malformed()
        val likeds = source.arrayOrNull("likeds")?.let(::parseLikedUsers).orEmpty()
        return TextStatusOutcome.Success(
            TextStatusSocialReply(
                likedCount = source.intOrNull("likedCount") ?: 0,
                liveMemberCount = source.intOrNull("liveMemberCount") ?: 0,
                referencedCount = source.intOrNull("referencedCount") ?: 0,
                likeds = likeds,
                liked = source.boolOrNull("liked"),
            ),
        )
    }

    /** get_own_profile 回执：只读 mobileFeature.ownProfile 的 textStatusId / textStatus。 */
    fun ownTextStatus(reply: JSONObject): TextStatusOutcome<OwnTextStatus> =
        when (val env = envelope(reply)) {
            is TextStatusOutcome.Success -> ownTextStatusPayload(env.value)
            is TextStatusOutcome.Failure -> env
        }

    fun ownTextStatusPayload(payload: JSONObject): TextStatusOutcome<OwnTextStatus> {
        val source = payload.objectOrNull("ownProfile") ?: return malformed()
        val rawStatus = source.opt("textStatus")
        val snapshot = when {
            rawStatus == null || rawStatus == JSONObject.NULL -> null
            rawStatus is JSONObject -> parseSnapshot(rawStatus) ?: return malformed()
            else -> return malformed()
        }
        return TextStatusOutcome.Success(
            OwnTextStatus(
                textStatusId = source.stringOrNull("textStatusId"),
                textStatus = snapshot,
            ),
        )
    }

    private fun parseIcons(array: JSONArray): List<TextStatusIcon> =
        array.objects().mapNotNull { item ->
            val iconId = item.stringOrNull("iconId") ?: return@mapNotNull null
            val label = item.stringOrNull("label") ?: return@mapNotNull null
            val groupName = item.stringOrNull("groupName") ?: return@mapNotNull null
            TextStatusIcon(iconId = iconId, label = label, groupName = groupName)
        }

    private fun parseHistories(array: JSONArray): List<TextStatusRecord> =
        array.objects().mapNotNull { item ->
            val statusId = item.stringOrNull("statusId") ?: return@mapNotNull null
            val iconId = item.stringOrNull("iconId") ?: return@mapNotNull null
            val description = item.stringOrNull("description") ?: return@mapNotNull null
            TextStatusRecord(
                statusId = statusId,
                iconId = iconId,
                topicTitle = item.stringOrNull("topicTitle"),
                description = description,
                createTime = item.longOrNull("createTime") ?: 0L,
                likedCount = item.intOrNull("likedCount") ?: 0,
            )
        }

    private fun parseFriends(array: JSONArray): List<FriendTextStatus> =
        array.objects().mapNotNull { item ->
            val username = item.stringOrNull("username") ?: return@mapNotNull null
            val statusId = item.stringOrNull("statusId") ?: return@mapNotNull null
            val iconId = item.stringOrNull("iconId") ?: return@mapNotNull null
            val description = item.stringOrNull("description") ?: return@mapNotNull null
            FriendTextStatus(
                username = username,
                statusId = statusId,
                iconId = iconId,
                topicTitle = item.stringOrNull("topicTitle"),
                description = description,
                createTime = item.longOrNull("createTime") ?: 0L,
                expireTime = item.longOrNull("expireTime") ?: 0L,
            )
        }

    private fun parseLikedUsers(array: JSONArray): List<TextStatusLikedUser> =
        array.objects().mapNotNull { item ->
            val nickname = item.stringOrNull("nickname") ?: return@mapNotNull null
            TextStatusLikedUser(
                nickname = nickname,
                headImgUrl = item.stringOrNull("headImgUrl"),
                hashUsername = item.stringOrNull("hashUsername").orEmpty(),
                createTime = item.longOrNull("createTime") ?: 0L,
            )
        }

    private fun parseSnapshot(source: JSONObject): TextStatusSnapshot? {
        val statusId = source.stringOrNull("statusId") ?: return null
        val iconId = source.stringOrNull("iconId") ?: return null
        val description = source.stringOrNull("description") ?: return null
        return TextStatusSnapshot(
            statusId = statusId,
            iconId = iconId,
            topicTitle = source.stringOrNull("topicTitle"),
            description = description,
            createTime = source.longOrNull("createTime") ?: 0L,
            expireTime = source.longOrNull("expireTime") ?: 0L,
        )
    }

    private fun malformed(): TextStatusOutcome.Failure =
        TextStatusOutcome.Failure(TextStatusFailure(TextStatusOutcome.CODE_MALFORMED))
}

private fun JSONObject.stringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return get(key) as? String
}

private fun JSONObject.intOrNull(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    return (get(key) as? Number)?.toInt()
}

private fun JSONObject.longOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return (get(key) as? Number)?.toLong()
}

private fun JSONObject.boolOrNull(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return get(key) as? Boolean
}

private fun JSONObject.objectOrNull(key: String): JSONObject? {
    if (!has(key) || isNull(key)) return null
    return get(key) as? JSONObject
}

private fun JSONObject.arrayOrNull(key: String): JSONArray? {
    if (!has(key) || isNull(key)) return null
    return get(key) as? JSONArray
}

private fun JSONArray.objects(): List<JSONObject> {
    val out = ArrayList<JSONObject>()
    for (index in 0 until length()) {
        val value = opt(index)
        if (value is JSONObject) out.add(value)
    }
    return out
}
