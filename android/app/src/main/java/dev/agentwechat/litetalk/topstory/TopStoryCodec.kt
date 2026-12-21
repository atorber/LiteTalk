package dev.agentwechat.litetalk.topstory

import org.json.JSONArray
import org.json.JSONObject

/**
 * 「稍后看 / 我的在看」的本地持久化编解码（纯 Kotlin + org.json）。
 *
 * 编码字段沿用服务端 topStory 回执的 camelCase 名，因此可以用
 * [TopStoryResponses.itemFrom] 原样读回（编解码往返测试见 TopStoryCodecTest）。
 */
internal object TopStoryCodec {
    fun encodeItems(items: List<TopStoryItem>): String {
        val array = JSONArray()
        for (item in items) array.put(encodeItem(item))
        return array.toString()
    }

    fun decodeItems(raw: String?): List<TopStoryItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let(TopStoryResponses::itemFrom)
            }
        }.getOrDefault(emptyList())
    }

    fun encodeItem(item: TopStoryItem): JSONObject {
        val o = JSONObject()
            .put("docId", item.docId)
            .put("title", item.title)
            .put("summary", item.summary)
            .put("url", item.url)
            .put("source", item.source)
            .put("wowCount", item.wowCount)
            .put("commentCount", item.commentCount)
            .put("isWow", item.isWow)
            .put("itemType", item.itemType)
        putIfNotNull(o, "sourceAvatar", item.sourceAvatar)
        putStrings(o, "thumbUrls", item.thumbUrls)
        putIfNotNull(o, "publishTime", item.publishTime)
        putStrings(o, "friendNames", item.friendNames)
        putStrings(o, "friendAvatars", item.friendAvatars)
        putIfNotNull(o, "friendComment", item.friendComment)
        putIfNotNull(o, "tagLabel", item.tagLabel)
        putIfNotNull(o, "objectBuffer", item.objectBuffer)
        item.finderFeed?.let { o.put("finderFeed", encodeFinderFeed(it)) }
        if (item.comments.isNotEmpty()) {
            val comments = JSONArray()
            for (comment in item.comments) comments.put(encodeComment(comment))
            o.put("comments", comments)
        }
        return o
    }

    fun encodeComment(comment: TopStoryComment): JSONObject {
        val o = JSONObject()
            .put("commentId", comment.commentId)
            .put("nickname", comment.nickname)
            .put("content", comment.content)
            .put("likeCount", comment.likeCount)
            .put("isLiked", comment.isLiked)
            .put("isMine", comment.isMine)
            .put("createTime", comment.createTime)
        putIfNotNull(o, "avatarUrl", comment.avatarUrl)
        putIfNotNull(o, "replyTo", comment.replyTo)
        return o
    }

    fun encodeFinderFeed(feed: TopStoryFinderFeed): JSONObject {
        val o = JSONObject()
            .put("objectId", feed.objectId)
            .put("nonceId", feed.nonceId)
            .put("username", feed.username)
            .put("nickname", feed.nickname)
            .put("description", feed.description)
            .put("likeCount", feed.likeCount)
            .put("commentCount", feed.commentCount)
            .put("durationSecs", feed.durationSecs)
        putIfNotNull(o, "coverUrl", feed.coverUrl)
        putIfNotNull(o, "mediaUrl", feed.mediaUrl)
        putIfNotNull(o, "decodeKey", feed.decodeKey)
        feed.favCount?.let { o.put("favCount", it) }
        feed.favByMe?.let { o.put("favByMe", it) }
        feed.likedByMe?.let { o.put("likedByMe", it) }
        putIfNotNull(o, "avatarUrl", feed.avatarUrl)
        return o
    }

    private fun putIfNotNull(o: JSONObject, key: String, value: String?) {
        if (value != null) o.put(key, value)
    }

    private fun putStrings(o: JSONObject, key: String, values: List<String>) {
        if (values.isEmpty()) return
        val array = JSONArray()
        for (value in values) array.put(value)
        o.put(key, array)
    }
}
