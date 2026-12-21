package dev.agentwechat.litetalk.official

import org.json.JSONArray
import org.json.JSONObject

/**
 * 公众号中心用到的全部 Rust 请求构造。
 *
 * 约定：功能请求统一是 `action=mobile_feature` + `feature=<snake_name>` + `params`；
 * params 的键名与 Rust `MobileFeatureCommand` 变体字段完全一致（serde deny_unknown_fields，
 * 多余键会被判为 invalid_page）。generation 与 account 由宿主注入，这里绝不添加。
 */
object OfficialRequests {
    const val ACTION_MOBILE_FEATURE = "mobile_feature"
    const val ACTION_DIRECTORY = "directory"
    const val ACTION_DIRECTORY_NAMES = "directory_names"

    const val FEATURE_PROFILE = "biz_profile_v2"
    const val FEATURE_SEARCH = "biz_search"
    const val FEATURE_GLOBAL_SEARCH = "global_web_search"
    const val FEATURE_FOLLOW = "biz_follow"
    const val FEATURE_LISTEN_ARTICLE = "biz_listen_article"

    /** iOS 资料页每页 10 篇。 */
    const val DEFAULT_PROFILE_PAGE_SIZE = 10

    /** 与通讯录一致的读取上限。 */
    const val MAX_DIRECTORY_IDENTITIES = 10_000

    /** 单次目录分页最多翻多少页（每页上限 10000 条）。 */
    const val MAX_DIRECTORY_PAGES = 20

    /** Rust `valid_name_peers` 要求一次 1..=2 个 peer。 */
    const val MAX_NAME_PEERS_PER_REQUEST = 2

    /**
     * 公众号资料与文章列表。
     *
     * @param offsetBase64 翻页游标；为空或空白时不下发该键（首页）。
     */
    fun profile(
        username: String,
        offsetBase64: String? = null,
        pageSize: Int = DEFAULT_PROFILE_PAGE_SIZE,
    ): JSONObject {
        require(username.isNotBlank()) { "biz_username must not be blank" }
        require(pageSize > 0) { "page_size must be positive" }
        val params = JSONObject().put("biz_username", username).put("page_size", pageSize)
        offsetBase64?.takeIf { it.isNotBlank() }?.let { params.put("offset_base64", it) }
        return feature(FEATURE_PROFILE, params)
    }

    /** 公众号 / 服务号搜索（iOS hub 用法）：query + offset。 */
    fun search(query: String, offset: Int = 0): JSONObject {
        require(query.isNotBlank()) { "query must not be blank" }
        require(offset >= 0) { "offset must not be negative" }
        return feature(FEATURE_SEARCH, JSONObject().put("query", query).put("offset", offset))
    }

    /**
     * 全局搜索（iOS GlobalSearchPanel 用法）。
     *
     * @param category 见 [OfficialSearchCategories]；cursor 只在「朋友圈」垂类下传。
     */
    fun globalSearch(
        query: String,
        category: String = OfficialSearchCategories.SUGGEST,
        offset: Int = 0,
        cursor: String? = null,
        filter: String? = null,
    ): JSONObject {
        require(category.isNotBlank()) { "category must not be blank" }
        require(offset >= 0) { "offset must not be negative" }
        val params = JSONObject()
            .put("query", query)
            .put("category", category)
            .put("offset", offset)
        cursor?.takeIf { it.isNotBlank() }?.let { params.put("cursor", it) }
        filter?.takeIf { it.isNotBlank() }?.let { params.put("filter", it) }
        return feature(FEATURE_GLOBAL_SEARCH, params)
    }

    /** 关注 / 取消关注。 */
    fun follow(username: String, follow: Boolean): JSONObject {
        require(username.isNotBlank()) { "biz_username must not be blank" }
        return feature(FEATURE_FOLLOW, JSONObject().put("biz_username", username).put("follow", follow))
    }

    /** 文章朗读（只构造请求，播放未实现）。 */
    fun listenArticle(url: String): JSONObject {
        require(url.isNotBlank()) { "url must not be blank" }
        return feature(FEATURE_LISTEN_ARTICLE, JSONObject().put("url", url))
    }

    /** 通讯录目录分页：contacts / rooms 为游标。 */
    fun directory(contacts: Int, rooms: Int): JSONObject {
        require(contacts >= 0 && rooms >= 0) { "directory cursors must not be negative" }
        return JSONObject().put("action", ACTION_DIRECTORY).put("contacts", contacts).put("rooms", rooms)
    }

    /** 通讯录名称 / 资料查询：一次 1..=2 个互不相同的 peer。 */
    fun directoryNames(peers: List<String>): JSONObject {
        require(peers.isNotEmpty()) { "peers must not be empty" }
        require(peers.size <= MAX_NAME_PEERS_PER_REQUEST) { "at most $MAX_NAME_PEERS_PER_REQUEST peers per request" }
        require(peers.distinct().size == peers.size) { "peers must be distinct" }
        require(peers.none { it.isBlank() }) { "peers must not be blank" }
        return JSONObject().put("action", ACTION_DIRECTORY_NAMES).put("peers", JSONArray(peers))
    }

    /** 把一组 peer 切成满足 Rust 限制的请求批次（去重后每批最多 2 个）。 */
    fun nameBatches(peers: List<String>): List<List<String>> =
        peers.filter { it.isNotBlank() }.distinct().chunked(MAX_NAME_PEERS_PER_REQUEST)

    private fun feature(feature: String, params: JSONObject): JSONObject =
        JSONObject().put("action", ACTION_MOBILE_FEATURE).put("feature", feature).put("params", params)
}

/**
 * global_web_search 的 category 取值（对齐 iOS GlobalSearchPanel）。
 *
 * suggest / suggest:<scope> 用于输入联想，guide 用于搜索发现页，其余为垂类原始值。
 */
object OfficialSearchCategories {
    const val SUGGEST = "suggest"
    const val GUIDE = "guide"
    const val MOMENTS = "moments"

    /** scope 为 all 时用 suggest，否则用 suggest:<scope>。 */
    fun suggest(scope: String): String =
        if (scope.isBlank() || scope == "all") SUGGEST else "$SUGGEST:$scope"

    val VERTICALS: List<String> = listOf(
        "all",
        "moments",
        "articles",
        "officialAccounts",
        "serviceAccounts",
        "weapp",
        "channels",
        "music",
        "audio",
        "sticker",
        "wxIndex",
        "service",
        "wiki",
        "qa",
        "news",
        "shop",
        "novel",
        "web",
    )
}
