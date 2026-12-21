package dev.agentwechat.litetalk.emojistore

import org.json.JSONObject

/**
 * 表情商店 / 推荐搜索 / 本地表情准备 的 mobile_feature 请求构造。
 *
 * 外壳固定为 {"action":"mobile_feature","feature":"...","params":{...}}；
 * account / generation 由宿主 bindFeatureRequest 注入，这里不写。
 * params 的键必须与 Rust MobileFeatureCommand 变体字段完全一致（deny_unknown_fields）。
 */
internal object EmojiStoreRequests {
    const val ACTION_MOBILE_FEATURE = "mobile_feature"
    const val FEATURE_EMOJI_STORE = "emoji_store_action"
    const val FEATURE_PREPARE_EMOJI_STICKER = "prepare_emoji_sticker"
    const val OP_LIST = "list"
    const val OP_DETAIL = "detail"
    const val OP_RECOMMEND = "recommend"
    const val STORE_REQ_TYPE = 5

    /** 商店列表：op=list, req_type=5；加载更多时附带 cursor_base64。 */
    fun storeList(cursorBase64: String? = null): JSONObject {
        val params = JSONObject().put("op", OP_LIST).put("req_type", STORE_REQ_TYPE)
        if (!cursorBase64.isNullOrEmpty()) params.put("cursor_base64", cursorBase64)
        return feature(FEATURE_EMOJI_STORE, params)
    }

    /** 专辑详情：op=detail + product_id。 */
    fun storeDetail(productId: String): JSONObject {
        require(productId.isNotBlank()) { "product_id must not be blank" }
        val params = JSONObject().put("op", OP_DETAIL).put("product_id", productId)
        return feature(FEATURE_EMOJI_STORE, params)
    }

    /** 联想搜表情：op=recommend + 去掉首尾空白的 query；可选 chat_id / cursor / session。 */
    fun recommend(
        query: String,
        chatId: String? = null,
        cursorBase64: String? = null,
        sessionId: String? = null,
    ): JSONObject {
        val trimmed = query.trim()
        require(trimmed.isNotEmpty()) { "query must not be blank" }
        val params = JSONObject().put("op", OP_RECOMMEND).put("query", trimmed)
        if (!chatId.isNullOrEmpty()) params.put("chat_id", chatId)
        if (!cursorBase64.isNullOrEmpty()) params.put("cursor_base64", cursorBase64)
        if (!sessionId.isNullOrEmpty()) params.put("session_id", sessionId)
        return feature(FEATURE_EMOJI_STORE, params)
    }

    /** prepare_emoji_sticker：md5 必带，其余仅在有值时写（Option 字段）。 */
    fun prepareSticker(item: EmojiStoreItem): JSONObject {
        val params = JSONObject().put("md5", item.md5)
        item.url?.let { params.put("url", it) }
        item.encryptUrl?.let { params.put("encrypt_url", it) }
        item.aesKey?.let { params.put("aes_key", it) }
        item.thumbUrl?.let { params.put("thumb_url", it) }
        item.externUrl?.let { params.put("extern_url", it) }
        return feature(FEATURE_PREPARE_EMOJI_STICKER, params)
    }

    private fun feature(feature: String, params: JSONObject): JSONObject =
        JSONObject()
            .put("action", ACTION_MOBILE_FEATURE)
            .put("feature", feature)
            .put("params", params)
}