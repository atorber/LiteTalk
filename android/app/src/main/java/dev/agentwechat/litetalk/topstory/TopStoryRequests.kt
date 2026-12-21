package dev.agentwechat.litetalk.topstory

import org.json.JSONArray
import org.json.JSONObject

/**
 * 看一看（topstory_action）的 mobile_feature 请求构造器。
 *
 * 信封固定为 {"action":"mobile_feature","feature":"topstory_action","params":{…}}；
 * generation / account 由宿主 bindFeatureRequest 注入，这里绝不添加。
 * params 的键严格使用 MobileFeatureCommand::TopStoryAction 的字段名
 * （serde deny_unknown_fields），未用到的 Option 字段直接省略。
 */
internal object TopStoryRequests {
    const val ACTION = "mobile_feature"
    const val FEATURE = "topstory_action"

    const val OP_FRIENDS = "friends"
    const val OP_RECOMMEND = "recommend"
    const val OP_BIZ_RECOMMEND = "biz_recommend"
    const val OP_VIDEO = "video"
    const val OP_WOW = "wow"
    const val OP_DISLIKE = "dislike"
    const val OP_COMMENT = "comment"
    const val OP_COMMENT_LIST = "comment_list"
    const val OP_SET_COMMENT = "set_comment"
    const val OP_GET_BLOCK_LIST = "get_colike_block_list"
    const val OP_SET_BLOCK = "set_colike_block"

    /** comment 的 scene：看一看评论（iOS 固定 21）。 */
    const val COMMENT_SCENE = 21
    const val COMMENT_OP_LIKE = 1
    const val COMMENT_OP_UNLIKE = 2
    const val COMMENT_OP_DELETE = 3

    /** TopStoryAction 允许的全部 params 键（用于测试防漏/防多）。 */
    val ALLOWED_PARAMS: Set<String> = setOf(
        "op", "channel", "offset", "last_buffer_base64", "doc_id", "doc_url", "title",
        "content", "object_buffer", "comment_id", "reply_id", "sub_reply_id", "usernames",
        "block_type", "version", "action", "op_type", "scene",
    )

    private fun feature(params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION)
            .put("feature", FEATURE)
            .put("params", params)

    private fun params(vararg entries: Pair<String, Any?>): JSONObject {
        val out = JSONObject()
        for ((key, value) in entries) {
            if (value != null) out.put(key, value)
        }
        return out
    }

    /**
     * 列表请求：friends / recommend / biz_recommend / video。
     * offset 必须传（首屏 0）；last_buffer_base64 仅非空时传（Rust 用它做翻页游标）。
     */
    fun list(op: String, offset: Int, lastBufferBase64: String? = null): JSONObject =
        feature(
            params(
                "op" to op,
                "offset" to offset.coerceAtLeast(0),
                "last_buffer_base64" to lastBufferBase64?.takeIf { it.isNotBlank() },
            ),
        )

    fun list(tab: TopStoryFeedTab, offset: Int, lastBufferBase64: String? = null): JSONObject =
        list(tab.op, offset, lastBufferBase64)

    /** 在看：wow {doc_id, doc_url, title, object_buffer?}（iOS 的四个字段）。 */
    fun wow(
        docId: String,
        docUrl: String,
        title: String,
        objectBuffer: String? = null,
    ): JSONObject = feature(
        params(
            "op" to OP_WOW,
            "doc_id" to docId,
            "doc_url" to docUrl,
            "title" to title,
            "object_buffer" to objectBuffer?.takeIf { it.isNotBlank() },
        ),
    )

    fun wow(item: TopStoryItem): JSONObject =
        wow(docId = item.docKey, docUrl = item.url, title = item.title, objectBuffer = item.objectBuffer)

    /** 不感兴趣 / 减少推荐：dislike {doc_id}。 */
    fun dislike(docId: String): JSONObject =
        feature(params("op" to OP_DISLIKE, "doc_id" to docId))

    fun dislike(item: TopStoryItem): JSONObject = dislike(item.docKey)

    /** 发表评论：comment {doc_id, doc_url, title, content, scene:21, reply_id?, sub_reply_id?}。 */
    fun comment(
        docId: String,
        docUrl: String,
        title: String,
        content: String,
        replyId: String? = null,
        subReplyId: String? = null,
        scene: Int = COMMENT_SCENE,
    ): JSONObject = feature(
        params(
            "op" to OP_COMMENT,
            "doc_id" to docId,
            "doc_url" to docUrl,
            "title" to title,
            "content" to content,
            "reply_id" to replyId?.takeIf { it.isNotBlank() },
            "sub_reply_id" to subReplyId?.takeIf { it.isNotBlank() },
            "scene" to scene,
        ),
    )

    /** 评论列表：comment_list {doc_id, doc_url}。 */
    fun commentList(docId: String, docUrl: String): JSONObject =
        feature(params("op" to OP_COMMENT_LIST, "doc_id" to docId, "doc_url" to docUrl))

    /** 评论操作：set_comment {doc_id, comment_id, op_type}（1 赞 / 2 取消赞 / 3 删除）。 */
    fun setComment(docId: String, commentId: String, opType: Int): JSONObject =
        feature(
            params(
                "op" to OP_SET_COMMENT,
                "doc_id" to docId,
                "comment_id" to commentId,
                "op_type" to opType,
            ),
        )

    /** 隐私名单：get_colike_block_list {block_type, offset, version}。 */
    fun getColikeBlockList(kind: TopStoryBlockKind, version: Long = 0L): JSONObject =
        feature(
            params(
                "op" to OP_GET_BLOCK_LIST,
                "block_type" to kind.wire,
                "offset" to 0,
                "version" to version.coerceAtLeast(0L),
            ),
        )

    /** 隐私名单改写：set_colike_block {action, usernames:[…]}。 */
    fun setColikeBlock(action: Int, username: String): JSONObject =
        feature(
            params(
                "op" to OP_SET_BLOCK,
                "action" to action,
                "usernames" to JSONArray().put(username),
            ),
        )

    fun setColikeBlock(kind: TopStoryBlockKind, add: Boolean, username: String): JSONObject =
        setColikeBlock(if (add) kind.addAction else kind.removeAction, username)

    /** 列表翻页的 offset 进度：下一次请求使用的 offset（Rust 回执 nextOffset）。 */
    fun nextOffsetFor(reply: TopStoryReply, currentOffset: Int): Int =
        reply.nextOffset.coerceAtLeast(0).takeIf { reply.hasMore } ?: currentOffset
}
