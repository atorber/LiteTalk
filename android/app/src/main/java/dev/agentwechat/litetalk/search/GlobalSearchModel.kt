package dev.agentwechat.litetalk.search

import org.json.JSONObject

/*
 * 微信「搜一搜」的纯逻辑层：请求构造、回执解析、分页/频道状态与结果点击路由。
 * 本文件不 import android.* / androidx.*，可直接在宿主单测（纯 JVM JUnit4）中执行。
 * 请求字段与 rust/crates/protocol-bridge/src/mobile_features.rs 的
 * MobileFeatureCommand::GlobalWebSearch { query, category, offset, cursor, filter } 一一对应，
 * serde 开启了 deny_unknown_fields，因此多余的键会被宿主拒绝；filter 字段本批不用，不发送。
 */

/** global_web_search 的 feature 名（session_ffi 按 "mobile_feature" + feature 分发）。 */
internal const val GLOBAL_SEARCH_FEATURE = "global_web_search"

/** 回执没有 nextOffset 时的翻页步长（对齐 iOS 的 offset + 10）。 */
internal const val GLOBAL_SEARCH_PAGE_STEP = 10

/** 搜索历史最多保留的条数（对齐 iOS 的 16）。 */
internal const val GLOBAL_SEARCH_HISTORY_LIMIT = 16

/** 输入防抖时长（iOS scheduleSuggest 的 280ms）。 */
internal const val GLOBAL_SEARCH_SUGGEST_DELAY_MS = 280L

/**
 * 搜索频道。wire 值必须与 iOS WeChatSearchVertical 的 rawValue（即 case 名）逐字一致，
 * 宿主侧按该字符串拼 mmsearch 的 category。
 */
internal enum class SearchVertical(val wire: String) {
    ALL("all"),
    MOMENTS("moments"),
    ARTICLES("articles"),
    OFFICIAL_ACCOUNTS("officialAccounts"),
    SERVICE_ACCOUNTS("serviceAccounts"),
    WEAPP("weapp"),
    CHANNELS("channels"),
    MUSIC("music"),
    AUDIO("audio"),
    STICKER("sticker"),
    WX_INDEX("wxIndex"),
    SERVICE("service"),
    WIKI("wiki"),
    QA("qa"),
    NEWS("news"),
    SHOP("shop"),
    NOVEL("novel"),
    WEB("web"),
    ;

    companion object {
        /** 顶部频道顺序与 iOS allCases 一致。 */
        val tabs: List<SearchVertical> = entries.toList()

        /** 首页「搜索指定内容」宫格（对齐 iOS specifyGridItems）。 */
        val landingGrid: List<SearchVertical> = listOf(
            MOMENTS, ARTICLES, OFFICIAL_ACCOUNTS,
            WEAPP, CHANNELS, SERVICE_ACCOUNTS,
            MUSIC, AUDIO, STICKER,
            WX_INDEX, SERVICE, WIKI,
            QA, NEWS, SHOP,
            NOVEL,
        )

        /** 未知 wire 回落到综合，避免脏数据崩溃。 */
        fun ofWire(value: String?): SearchVertical =
            entries.firstOrNull { it.wire == value } ?: ALL
    }
}

/**
 * 一次 global_web_search 的请求参数。
 * [category] 有三种语义（见 iOS）：`suggest` / `suggest:<scope>` 取搜索建议，
 * `guide` 取热搜引导，其余为正式搜索的频道名。
 */
internal data class GlobalSearchCall(
    val query: String,
    val category: String,
    val offset: Int,
    val cursor: String? = null,
) {
    /** 组装成宿主请求；cursor 为空时整个键省略（serde 的 Option 字段）。 */
    fun toRequest(): JSONObject {
        val params = JSONObject()
            .put("query", query)
            .put("category", category)
            .put("offset", offset)
        if (!cursor.isNullOrEmpty()) params.put("cursor", cursor)
        return JSONObject()
            .put("action", "mobile_feature")
            .put("feature", GLOBAL_SEARCH_FEATURE)
            .put("params", params)
    }
}

/** 输入建议请求：scope 为 null 或综合时用 `suggest`，否则用 `suggest:<wire>`。 */
internal fun suggestCall(query: String, scope: SearchVertical?): GlobalSearchCall {
    val category = if (scope == null || scope == SearchVertical.ALL) "suggest" else "suggest:${scope.wire}"
    return GlobalSearchCall(query = query, category = category, offset = 0)
}

/** 热搜引导请求：query 空串、category=guide。 */
internal fun guideCall(): GlobalSearchCall = GlobalSearchCall(query = "", category = "guide", offset = 0)

/**
 * 正式搜索请求。只有朋友圈频道在翻页时需要带上一次回执的 sessionBufferBase64；
 * 首页（offset==0）永远不带 cursor。
 */
internal fun searchCall(
    query: String,
    vertical: SearchVertical,
    offset: Int,
    cursor: String? = null,
): GlobalSearchCall {
    val nextCursor = if (vertical == SearchVertical.MOMENTS && offset > 0) {
        cursor?.takeIf { it.isNotEmpty() }
    } else {
        null
    }
    return GlobalSearchCall(query = query, category = vertical.wire, offset = offset, cursor = nextCursor)
}

/**
 * 一条搜索结果。字段与 Rust GlobalSearchResultItem 的 camelCase 序列化逐个对应；
 * 未知种类不丢弃 [raw]，展示层仍可拿 title/summary 兜底。
 */
internal data class GlobalSearchResult(
    val title: String,
    val summary: String,
    val url: String,
    val source: String,
    val category: String,
    val bizUsername: String? = null,
    val iconUrl: String? = null,
    val itemType: String? = null,
    val weappUsername: String? = null,
    val weappPath: String? = null,
    val publishTime: String? = null,
    val weappAppId: String? = null,
    val finderObjectId: String? = null,
    val finderNonceId: String? = null,
    val finderUsername: String? = null,
    val finderDecodeKey: String? = null,
    val avatarUrl: String? = null,
    val durationSecs: Int? = null,
    val likeCount: Int? = null,
    val commentCount: Int? = null,
    val listenId: String? = null,
    val audioUrl: String? = null,
    val durationMs: Int? = null,
    val verifiedInfo: String? = null,
    val priceText: String? = null,
    val tagLabel: String? = null,
    val isServiceAccount: Boolean? = null,
    val snsFeedId: String? = null,
    val snsPublisher: String? = null,
    val snsCreateTime: Long? = null,
    val indexValue: Long? = null,
    val indexDayRate: String? = null,
    val indexSeries: List<Long> = emptyList(),
    val raw: JSONObject? = null,
) {
    /** 去重键：朋友圈优先用 snsFeedId，其余用 url + 换行 + 标题（URL 不可能含换行，拆分无歧义）。 */
    val identity: String
        get() = snsFeedId?.takeIf { it.isNotEmpty() } ?: (url + '\n' + title)
}

/** 一页回执（WebSearchReply）。 */
internal data class GlobalSearchPage(
    val items: List<GlobalSearchResult> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val relatedQueries: List<String> = emptyList(),
    val nextOffset: Int = GLOBAL_SEARCH_PAGE_STEP,
    val hasMore: Boolean = false,
    val sessionBufferBase64: String? = null,
)

/** 解析后的回执：成功带一页数据，失败带宿主错误码。 */
internal sealed class GlobalSearchReply {
    class Success(val page: GlobalSearchPage) : GlobalSearchReply()

    class Failure(val code: String, val detail: String? = null) : GlobalSearchReply()
}

/** 解析 global_web_search 的回执（{"kind":"mobileFeature",…} 或 {"kind":"error",…}）。 */
internal fun parseGlobalSearchReply(reply: JSONObject?, fallbackOffset: Int = 0): GlobalSearchReply {
    if (reply == null) return GlobalSearchReply.Failure("empty_reply")
    val kind = reply.optString("kind")
    if (kind == "error") {
        val code = reply.optString("error").ifEmpty { "unknown_error" }
        val detail = reply.optText("message") ?: reply.optText("detail")
        return GlobalSearchReply.Failure(code, detail)
    }
    if (kind != "mobileFeature") {
        return GlobalSearchReply.Failure("unexpected_reply", kind.ifEmpty { null })
    }
    val body = reply.optJSONObject("mobileFeature")
    val page = body?.optJSONObject("webSearch") ?: reply.optJSONObject("webSearch")
        ?: return GlobalSearchReply.Failure("missing_web_search")
    return GlobalSearchReply.Success(parseGlobalSearchPage(page, fallbackOffset))
}

/** 解析 WebSearchReply；items 缺失或不是数组时按空列表处理，不让脏数据崩溃。 */
internal fun parseGlobalSearchPage(page: JSONObject, fallbackOffset: Int = 0): GlobalSearchPage {
    val items = page.optJSONArray("items")?.let { array ->
        buildList {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { add(parseGlobalSearchResult(it)) }
            }
        }
    } ?: emptyList()
    val rawNext = page.optLongOrNull("nextOffset")
    val nextOffset = if (rawNext != null && rawNext > 0) {
        rawNext.toInt()
    } else {
        fallbackOffset + GLOBAL_SEARCH_PAGE_STEP
    }
    return GlobalSearchPage(
        items = items,
        suggestions = page.optStringList("suggestions"),
        relatedQueries = page.optStringList("relatedQueries"),
        nextOffset = nextOffset,
        hasMore = page.optBoolean("hasMore", false),
        sessionBufferBase64 = page.optText("sessionBufferBase64"),
    )
}

/** 解析单条结果；title/summary 等必填字段缺失时回落空串而不是抛异常。 */
internal fun parseGlobalSearchResult(json: JSONObject): GlobalSearchResult = GlobalSearchResult(
    title = json.optString("title"),
    summary = json.optString("summary"),
    url = json.optString("url"),
    source = json.optString("source"),
    category = json.optString("category"),
    bizUsername = json.optText("bizUsername"),
    iconUrl = json.optText("iconUrl"),
    itemType = json.optText("itemType"),
    weappUsername = json.optText("weappUsername"),
    weappPath = json.optText("weappPath"),
    publishTime = json.optText("publishTime"),
    weappAppId = json.optText("weappAppId"),
    finderObjectId = json.optText("finderObjectId"),
    finderNonceId = json.optText("finderNonceId"),
    finderUsername = json.optText("finderUsername"),
    finderDecodeKey = json.optText("finderDecodeKey"),
    avatarUrl = json.optText("avatarUrl"),
    durationSecs = json.optIntOrNull("durationSecs"),
    likeCount = json.optIntOrNull("likeCount"),
    commentCount = json.optIntOrNull("commentCount"),
    listenId = json.optText("listenId"),
    audioUrl = json.optText("audioUrl"),
    durationMs = json.optIntOrNull("durationMs"),
    verifiedInfo = json.optText("verifiedInfo"),
    priceText = json.optText("priceText"),
    tagLabel = json.optText("tagLabel"),
    isServiceAccount = json.optBooleanOrNull("isServiceAccount"),
    snsFeedId = json.optText("snsFeedId"),
    snsPublisher = json.optText("snsPublisher"),
    snsCreateTime = json.optLongOrNull("snsCreateTime"),
    indexValue = json.optLongOrNull("indexValue"),
    indexDayRate = json.optText("indexDayRate"),
    indexSeries = json.optLongList("indexSeries"),
    raw = json,
)

/** 合并分页结果：按 [GlobalSearchResult.identity] 去重，保持先到先得。 */
internal fun mergeSearchResults(
    existing: List<GlobalSearchResult>,
    incoming: List<GlobalSearchResult>,
): List<GlobalSearchResult> {
    if (existing.isEmpty()) return incoming
    if (incoming.isEmpty()) return existing
    val seen = existing.mapTo(HashSet(existing.size + incoming.size)) { it.identity }
    val merged = ArrayList<GlobalSearchResult>(existing.size + incoming.size)
    merged.addAll(existing)
    for (item in incoming) {
        if (seen.add(item.identity)) merged.add(item)
    }
    return merged
}

/** 记住一次搜索：置顶、去重、最多 [limit] 条。 */
internal fun rememberSearchTerm(
    history: List<String>,
    term: String,
    limit: Int = GLOBAL_SEARCH_HISTORY_LIMIT,
): List<String> {
    val clean = term.trim()
    if (clean.isEmpty() || limit <= 0) return history
    val next = ArrayList<String>(minOf(history.size + 1, limit))
    next.add(clean)
    for (old in history) {
        if (old == clean) continue
        if (next.size >= limit) break
        next.add(old)
    }
    return next
}

/** 删除一条历史。 */
internal fun forgetSearchTerm(history: List<String>, term: String): List<String> =
    history.filter { it != term }

/** 朋友圈搜索的时间范围（iOS MomentsSearchTimeScope）。 */
internal enum class MomentTimeScope {
    ALL,
    WEEK,
    MONTH,
    HALF_YEAR,
    ;

    /** 截止时间戳（秒）；null 表示不限时间。 */
    fun cutoffSeconds(nowSeconds: Long): Long? = when (this) {
        ALL -> null
        WEEK -> agoCutoff(nowSeconds, 7L * 86400L)
        MONTH -> agoCutoff(nowSeconds, 30L * 86400L)
        HALF_YEAR -> agoCutoff(nowSeconds, 180L * 86400L)
    }

    companion object {
        val bar: List<MomentTimeScope> = entries.toList()

        private fun agoCutoff(now: Long, span: Long): Long = if (now > span) now - span else 0L
    }
}

/**
 * 朋友圈结果过滤：只保留朋友圈条目，剔除公众号/小程序/视频号/听一听混入项，
 * 按时间范围裁剪后按发布时间倒序。好友维度的筛选需要本地通讯录，本批不做。
 */
internal fun filterMomentResults(
    items: List<GlobalSearchResult>,
    cutoffSeconds: Long?,
): List<GlobalSearchResult> = items.asSequence()
    .filter { item ->
        val isMoment = !item.snsFeedId.isNullOrEmpty() || item.itemType == "moments"
        isMoment &&
            item.bizUsername == null &&
            item.weappUsername == null &&
            item.finderObjectId == null &&
            item.listenId == null &&
            (item.itemType.isNullOrEmpty() || item.itemType == "moments") &&
            (cutoffSeconds == null || item.snsCreateTime == null || item.snsCreateTime == 0L ||
                item.snsCreateTime >= cutoffSeconds)
    }
    .sortedByDescending { it.snsCreateTime ?: 0L }
    .toList()

/** 点击结果后的路由（Android 本批只区分文章/普通链接/只读）。 */
internal enum class SearchOpenKind { ARTICLE, LINK, READ_ONLY }

/** 结果种类：优先 itemType，回落到 category。 */
internal fun searchResultKind(item: GlobalSearchResult): String {
    val type = item.itemType
    return if (!type.isNullOrEmpty()) type else item.category
}

/** 是否按「账号行」（公众号/服务号）渲染头像。 */
internal fun isAccountRow(item: GlobalSearchResult): Boolean {
    val kind = searchResultKind(item)
    return kind == "biz" ||
        kind == "officialAccounts" ||
        kind == "serviceAccount" ||
        kind == "serviceAccounts" ||
        item.isServiceAccount == true
}

/** 结果上的种类角标。 */
internal enum class SearchBadge {
    SERVICE_ACCOUNT,
    OFFICIAL_ACCOUNT,
    MINI_PROGRAM,
    CHANNEL,
    WIKI,
    QA,
    NEWS,
    SHOP,
    NOVEL,
    SERVICE,
    MOMENTS,
    WX_INDEX,
    MUSIC,
    ARTICLE,
    WEB,
}

/** 角标映射（对齐 iOS typeBadge）；未知种类返回 null，只展示标题与摘要。 */
internal fun searchResultBadge(item: GlobalSearchResult): SearchBadge? {
    return when (searchResultKind(item)) {
        "serviceAccount", "serviceAccounts" -> SearchBadge.SERVICE_ACCOUNT
        "biz", "officialAccounts" ->
            if (item.isServiceAccount == true) SearchBadge.SERVICE_ACCOUNT else SearchBadge.OFFICIAL_ACCOUNT
        "weapp", "miniProgram" -> SearchBadge.MINI_PROGRAM
        "channel", "channels", "finder" -> SearchBadge.CHANNEL
        "wiki", "baike" -> SearchBadge.WIKI
        "qa", "wenda" -> SearchBadge.QA
        "news" -> SearchBadge.NEWS
        "shop", "goods" -> SearchBadge.SHOP
        "novel", "book" -> SearchBadge.NOVEL
        "service", "services" -> SearchBadge.SERVICE
        "moments" -> SearchBadge.MOMENTS
        "wxindex" -> SearchBadge.WX_INDEX
        "music", "audio", "ting" -> SearchBadge.MUSIC
        "article", "articles" -> SearchBadge.ARTICLE
        "web" -> SearchBadge.WEB
        else -> null
    }
}

/** 结果点击后的打开方式：文章/网页走阅读页，其余有 http 链接的走外部打开。 */
internal fun searchOpenKind(item: GlobalSearchResult): SearchOpenKind {
    val url = item.url.trim()
    val openable = url.startsWith("http://") || url.startsWith("https://")
    return when (searchResultKind(item)) {
        "article", "articles", "web" -> if (openable) SearchOpenKind.ARTICLE else SearchOpenKind.READ_ONLY
        else -> if (openable) SearchOpenKind.LINK else SearchOpenKind.READ_ONLY
    }
}

/** 去掉搜索摘要里的标签与 HTML 实体（iOS sanitizedSearchText）。 */
internal fun sanitizeSearchText(raw: String): String {
    if (raw.isEmpty()) return ""
    var text = raw.replace(TAG_PATTERN, "")
    text = text.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
    return text.trim()
}

/** 结果是否可直接打开（展示层据此决定是否显示点击态）。 */
internal fun isSearchResultOpenable(item: GlobalSearchResult): Boolean =
    searchOpenKind(item) != SearchOpenKind.READ_ONLY

private val TAG_PATTERN = Regex("<[^>]+>")

private fun JSONObject.optText(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeIf { it.isNotEmpty() }
}

private fun JSONObject.optIntOrNull(key: String): Int? =
    optLongOrNull(key)?.let { if (it > Int.MAX_VALUE) Int.MAX_VALUE else it.toInt() }

private fun JSONObject.optLongOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return (opt(key) as? Number)?.toLong()
}

private fun JSONObject.optBooleanOrNull(key: String): Boolean? {
    if (!has(key) || isNull(key)) return null
    return when (val value = opt(key)) {
        is Boolean -> value
        is String -> value.equals("true", ignoreCase = true)
        is Number -> value.toInt() != 0
        else -> null
    }
}

private fun JSONObject.optStringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            array.optString(index).takeIf { it.isNotEmpty() }?.let { add(it) }
        }
    }
}

private fun JSONObject.optLongList(key: String): List<Long> {
    val array = optJSONArray(key) ?: return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            (array.opt(index) as? Number)?.let { add(it.toLong()) }
        }
    }
}
