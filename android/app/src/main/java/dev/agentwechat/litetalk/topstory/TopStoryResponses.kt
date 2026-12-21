package dev.agentwechat.litetalk.topstory

import org.json.JSONArray
import org.json.JSONObject

/**
 * 看一看回执解析（纯 Kotlin + org.json）。
 *
 * 宿主把 Rust 回执整包交给 call：成功形如
 * {"kind":"mobileFeature","mobileFeature":{"topStory":{…}}}；
 * 宿主 checked() 通常会把 {"kind":"error","error":"…"} 抛成异常，但这里仍兜底解析。
 */
internal object TopStoryResponses {
    private const val KIND_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"

    /** 拆 mobile_feature 信封，取出 mobileFeature 载荷。 */
    fun payload(reply: JSONObject): TopStoryOutcome<JSONObject> = when (reply.optString("kind")) {
        KIND_FEATURE -> {
            val payload = reply.optJSONObject("mobileFeature")
            if (payload == null) {
                TopStoryOutcome.Failure(TopStoryFailure(TopStoryErrorCodes.MALFORMED, null))
            } else {
                TopStoryOutcome.Success(payload)
            }
        }
        KIND_ERROR -> TopStoryOutcome.Failure(
            TopStoryFailure(TopStoryResponses.errorText(reply), TopStoryResponses.errorText(reply)),
        )
        else -> TopStoryOutcome.Failure(TopStoryFailure(TopStoryErrorCodes.UNEXPECTED_KIND, null))
    }

    /** 错误回执里的描述；空串时回退为通用错误码。 */
    fun errorText(reply: JSONObject): String =
        reply.optString("error").takeIf { it.isNotBlank() } ?: TopStoryErrorCodes.MALFORMED

    private inline fun <T> parse(reply: JSONObject, parse: (JSONObject) -> T?): TopStoryOutcome<T> =
        when (val envelope = payload(reply)) {
            is TopStoryOutcome.Success -> parse(envelope.value)?.let { TopStoryOutcome.Success(it) }
                ?: TopStoryOutcome.Failure(TopStoryFailure(TopStoryErrorCodes.MALFORMED, null))
            is TopStoryOutcome.Failure -> envelope
        }

    /** topstory_action → mobileFeature.topStory（TopStoryReply）。 */
    fun topStoryReply(reply: JSONObject): TopStoryOutcome<TopStoryReply> = parse(reply) { payload ->
        payload.optJSONObject("topStory")?.let(::replyFrom)
    }

    fun replyFrom(o: JSONObject): TopStoryReply = TopStoryReply(
        items = o.optJSONArray("items").objects().map(::itemFrom),
        nextOffset = o.optInt("nextOffset", 0),
        lastBufferBase64 = stringOrNull(o, "lastBufferBase64")?.takeIf { it.isNotBlank() },
        hasMore = o.optBoolean("hasMore", false),
        message = stringOrNull(o, "message"),
        comments = o.optJSONArray("comments").objects().map(::commentFrom),
        blockUsernames = stringList(o, "blockUsernames"),
        blockVersion = o.optLong("blockVersion", 0L),
    )

    fun itemFrom(o: JSONObject): TopStoryItem = TopStoryItem(
        docId = o.optString("docId", ""),
        title = o.optString("title", ""),
        summary = o.optString("summary", ""),
        url = o.optString("url", ""),
        source = o.optString("source", ""),
        sourceAvatar = stringOrNull(o, "sourceAvatar"),
        thumbUrls = stringList(o, "thumbUrls"),
        publishTime = stringOrNull(o, "publishTime"),
        wowCount = o.optInt("wowCount", 0),
        commentCount = o.optInt("commentCount", 0),
        isWow = o.optBoolean("isWow", false),
        friendNames = stringList(o, "friendNames"),
        friendAvatars = stringList(o, "friendAvatars"),
        friendComment = stringOrNull(o, "friendComment"),
        tagLabel = stringOrNull(o, "tagLabel"),
        itemType = o.optString("itemType", ""),
        objectBuffer = stringOrNull(o, "objectBuffer"),
        finderFeed = o.optJSONObject("finderFeed")?.let(::finderFeedFrom),
        comments = o.optJSONArray("comments").objects().map(::commentFrom),
    )

    fun commentFrom(o: JSONObject): TopStoryComment = TopStoryComment(
        commentId = o.optString("commentId", ""),
        nickname = o.optString("nickname", ""),
        content = o.optString("content", ""),
        avatarUrl = stringOrNull(o, "avatarUrl"),
        replyTo = stringOrNull(o, "replyTo"),
        likeCount = o.optInt("likeCount", 0),
        isLiked = o.optBoolean("isLiked", false),
        isMine = o.optBoolean("isMine", false),
        createTime = o.optLong("createTime", 0L),
    )

    fun finderFeedFrom(o: JSONObject): TopStoryFinderFeed = TopStoryFinderFeed(
        objectId = o.optString("objectId", ""),
        nonceId = o.optString("nonceId", ""),
        username = o.optString("username", ""),
        nickname = o.optString("nickname", ""),
        description = o.optString("description", ""),
        coverUrl = stringOrNull(o, "coverUrl"),
        mediaUrl = stringOrNull(o, "mediaUrl"),
        likeCount = o.optInt("likeCount", 0),
        commentCount = o.optInt("commentCount", 0),
        decodeKey = stringOrNull(o, "decodeKey"),
        durationSecs = o.optInt("durationSecs", 0),
        favCount = intOrNull(o, "favCount"),
        favByMe = boolOrNull(o, "favByMe"),
        likedByMe = boolOrNull(o, "likedByMe"),
        avatarUrl = stringOrNull(o, "avatarUrl"),
    )
}

private fun stringOrNull(o: JSONObject, key: String): String? =
    if (!o.has(key) || o.isNull(key)) null else o.optString(key, "")

private fun intOrNull(o: JSONObject, key: String): Int? =
    if (!o.has(key) || o.isNull(key)) null else o.optInt(key)

private fun boolOrNull(o: JSONObject, key: String): Boolean? =
    if (!o.has(key) || o.isNull(key)) null else o.optBoolean(key)

private fun stringList(o: JSONObject, key: String): List<String> {
    val array = o.optJSONArray(key) ?: return emptyList()
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
        if (array.isNull(i)) continue
        out.add(array.optString(i, ""))
    }
    return out
}

private fun JSONArray?.objects(): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it) }
}
