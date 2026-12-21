package dev.agentwechat.litetalk.official

import org.json.JSONArray
import org.json.JSONObject

/**
 * 回执解析。
 *
 * 功能请求的回执形状是 `{"kind":"mobileFeature","mobileFeature":{…}}` 或
 * `{"kind":"error","error":"<code>"}`；会话请求（directory / directory_names）同理，
 * 只是 kind 与负载键不同。
 *
 * 解析策略：信封与界面依赖的必需字段缺失时判为 [OfficialOutcome.CODE_MALFORMED]；
 * 列表里的单条记录缺必需字段时只丢弃这一条；可选字段缺失时取默认值。
 */
object OfficialResponses {
    private const val KIND_MOBILE_FEATURE = "mobileFeature"
    private const val KIND_ERROR = "error"
    private const val KIND_DIRECTORY = "directory"
    private const val KIND_DIRECTORY_NAMES = "directory_names"

    /** 拆功能请求的信封，成功时返回 mobileFeature 对象。 */
    fun envelope(reply: JSONObject): OfficialOutcome<JSONObject> = when (reply.stringOrNull("kind")) {
        KIND_MOBILE_FEATURE ->
            reply.objectOrNull("mobileFeature")?.let { OfficialOutcome.Success(it) }
                ?: malformed()
        KIND_ERROR -> OfficialOutcome.Failure(OfficialFailure(reply.stringOrNull("error") ?: OfficialOutcome.CODE_UNKNOWN))
        null -> malformed()
        else -> OfficialOutcome.Failure(OfficialFailure(OfficialOutcome.CODE_UNEXPECTED_KIND))
    }

    /** biz_profile_v2 → bizProfile。 */
    fun profile(payload: JSONObject): OfficialOutcome<OfficialProfile> {
        val source = payload.objectOrNull("bizProfile") ?: return malformed()
        val username = source.stringOrNull("username") ?: return malformed()
        val isSubscribed = source.boolOrNull("isSubscribed") ?: return malformed()
        val hasMore = source.boolOrNull("hasMore") ?: return malformed()
        val articles = source.arrayOrNull("articles") ?: return malformed()
        return OfficialOutcome.Success(
            OfficialProfile(
                username = username,
                nickname = source.stringOrNull("nickname"),
                brandIconUrl = source.stringOrNull("brandIconUrl"),
                serviceType = source.intOrNull("serviceType") ?: 0,
                originalArticleCount = source.longOrNull("originalArticleCount") ?: 0L,
                friendSubscribeCount = source.longOrNull("friendSubscribeCount") ?: 0L,
                originalContentStr = source.stringOrNull("originalContentStr"),
                friendSubscribeStr = source.stringOrNull("friendSubscribeStr"),
                signature = source.stringOrNull("signature"),
                verifyInfo = source.stringOrNull("verifyInfo"),
                isVerified = source.boolOrNull("isVerified") ?: false,
                region = source.stringOrNull("region"),
                isSubscribed = isSubscribed,
                articles = articles.objects().mapNotNull(::article),
                menuButtons = source.arrayOrNull("menuButtons")?.objects()?.mapNotNull(::menuButton).orEmpty(),
                nextOffsetBase64 = source.stringOrNull("nextOffsetBase64"),
                hasMore = hasMore,
            ),
        )
    }

    /** biz_search / global_web_search → webSearch。 */
    fun webSearch(payload: JSONObject): OfficialOutcome<OfficialWebSearch> {
        val source = payload.objectOrNull("webSearch") ?: return malformed()
        val items = source.arrayOrNull("items") ?: return malformed()
        return OfficialOutcome.Success(
            OfficialWebSearch(
                items = items.objects().mapNotNull(::searchItem),
                suggestions = source.arrayOrNull("suggestions")?.strings().orEmpty(),
                relatedQueries = source.arrayOrNull("relatedQueries")?.strings().orEmpty(),
                nextOffset = source.intOrNull("nextOffset"),
                hasMore = source.boolOrNull("hasMore") ?: false,
                sessionBufferBase64 = source.stringOrNull("sessionBufferBase64"),
            ),
        )
    }

    /**
     * biz_follow → bizFollow。
     *
     * 回执缺 bizFollow 或缺 isSubscribed 时不判失败，isSubscribed 为 null，由状态层按请求值落地
     * （对齐 iOS 的 `reply.bizFollow?.isSubscribed ?? follow`）。
     */
    fun follow(payload: JSONObject): OfficialOutcome<OfficialFollowResult> {
        val source = payload.objectOrNull("bizFollow")
            ?: return OfficialOutcome.Success(OfficialFollowResult(username = "", isSubscribed = null))
        return OfficialOutcome.Success(
            OfficialFollowResult(
                username = source.stringOrNull("username").orEmpty(),
                isSubscribed = source.boolOrNull("isSubscribed"),
            ),
        )
    }

    /** biz_listen_article → bizListenArticle（ok 可回退到外层的 ok）。 */
    fun listenArticle(payload: JSONObject): OfficialOutcome<OfficialListenArticle> {
        val source = payload.objectOrNull("bizListenArticle") ?: return malformed()
        val ok = source.boolOrNull("ok") ?: payload.boolOrNull("ok") ?: return malformed()
        return OfficialOutcome.Success(
            OfficialListenArticle(
                ok = ok,
                fallbackTts = source.boolOrNull("fallbackTts") ?: false,
                listenId = source.stringOrNull("listenId"),
                audioUrl = source.stringOrNull("audioUrl"),
                title = source.stringOrNull("title"),
                summary = source.stringOrNull("summary"),
            ),
        )
    }

    /** directory → directory。 */
    fun directory(reply: JSONObject): OfficialOutcome<OfficialDirectoryPage> {
        sessionFailure(reply)?.let { return OfficialOutcome.Failure(it) }
        if (reply.stringOrNull("kind") != KIND_DIRECTORY) return unexpectedKind(reply)
        val source = reply.objectOrNull(KIND_DIRECTORY) ?: return malformed()
        val contacts = source.intOrNull("contacts") ?: return malformed()
        val rooms = source.intOrNull("rooms") ?: return malformed()
        val more = source.boolOrNull("more") ?: return malformed()
        val identities = source.arrayOrNull("identities") ?: return malformed()
        return OfficialOutcome.Success(
            OfficialDirectoryPage(
                contacts = contacts,
                rooms = rooms,
                more = more,
                identities = identities.strings(),
            ),
        )
    }

    /** directory_names → directoryNames。 */
    fun directoryNames(reply: JSONObject): OfficialOutcome<List<OfficialContactProfile>> {
        sessionFailure(reply)?.let { return OfficialOutcome.Failure(it) }
        if (reply.stringOrNull("kind") != KIND_DIRECTORY_NAMES) return unexpectedKind(reply)
        val rows = reply.arrayOrNull("directoryNames") ?: return malformed()
        return OfficialOutcome.Success(rows.objects().mapNotNull(::contactProfile))
    }

    private fun article(source: JSONObject): OfficialArticle? {
        val title = source.stringOrNull("title") ?: return null
        val contentUrl = source.stringOrNull("contentUrl") ?: return null
        return OfficialArticle(
            title = title,
            digest = source.stringOrNull("digest").orEmpty(),
            contentUrl = contentUrl,
            coverUrl = source.stringOrNull("coverUrl"),
            coverUrlSquare = source.stringOrNull("coverUrlSquare"),
            author = source.stringOrNull("author"),
            createTime = source.longOrNull("createTime") ?: 0L,
            groupId = source.longOrNull("groupId") ?: 0L,
            itemIndex = source.intOrNull("itemIndex") ?: 0,
            itemShowType = source.intOrNull("itemShowType") ?: 0,
            readNum = source.longOrNull("readNum") ?: 0L,
            likeNum = source.longOrNull("likeNum") ?: 0L,
        )
    }

    private fun menuButton(source: JSONObject): OfficialMenuButton? {
        val id = source.longOrNull("id") ?: return null
        return OfficialMenuButton(
            id = id,
            name = source.stringOrNull("name").orEmpty(),
            key = source.stringOrNull("key").orEmpty(),
            value = source.stringOrNull("value").orEmpty(),
            buttonType = source.intOrNull("buttonType") ?: 0,
            actType = source.intOrNull("actType") ?: 0,
            showIconType = source.intOrNull("showIconType") ?: 0,
            nativeUrl = source.stringOrNull("nativeUrl"),
            subButtons = source.arrayOrNull("subButtons")?.objects()?.mapNotNull(::menuButton).orEmpty(),
        )
    }

    private fun searchItem(source: JSONObject): OfficialSearchItem? {
        val title = source.stringOrNull("title") ?: return null
        val url = source.stringOrNull("url") ?: return null
        val bizUsername = source.stringOrNull("bizUsername")
        val weappUsername = source.stringOrNull("weappUsername")
        // 去重键与 iOS `GlobalSearchResultPayload.id` 的拼法保持一致。
        val id = listOf(
            source.stringOrNull("snsFeedId").orEmpty(),
            source.stringOrNull("finderObjectId").orEmpty(),
            source.stringOrNull("listenId").orEmpty(),
            source.stringOrNull("weappAppId").orEmpty(),
            url,
            bizUsername.orEmpty(),
            weappUsername.orEmpty(),
            title,
        ).joinToString("-")
        return OfficialSearchItem(
            id = id,
            title = title,
            summary = source.stringOrNull("summary").orEmpty(),
            url = url,
            source = source.stringOrNull("source").orEmpty(),
            category = source.stringOrNull("category").orEmpty(),
            bizUsername = bizUsername,
            iconUrl = source.stringOrNull("iconUrl"),
            itemType = source.stringOrNull("itemType"),
            weappUsername = weappUsername,
            weappPath = source.stringOrNull("weappPath"),
            publishTime = source.stringOrNull("publishTime"),
            verifiedInfo = source.stringOrNull("verifiedInfo"),
        )
    }

    private fun contactProfile(source: JSONObject): OfficialContactProfile? {
        val id = source.stringOrNull("id") ?: return null
        return OfficialContactProfile(
            id = id,
            displayName = source.stringOrNull("displayName").orEmpty(),
            remark = source.stringOrNull("remark"),
            nickname = source.stringOrNull("nickname"),
            businessKind = source.stringOrNull("businessKind"),
            avatarDigest = source.stringOrNull("avatarDigest"),
        )
    }

    private fun sessionFailure(reply: JSONObject): OfficialFailure? =
        if (reply.stringOrNull("kind") == KIND_ERROR) {
            OfficialFailure(reply.stringOrNull("error") ?: OfficialOutcome.CODE_UNKNOWN)
        } else {
            null
        }

    private fun unexpectedKind(reply: JSONObject): OfficialOutcome.Failure =
        if (reply.stringOrNull("kind") == null) malformed() else OfficialOutcome.Failure(OfficialFailure(OfficialOutcome.CODE_UNEXPECTED_KIND))

    private fun malformed(): OfficialOutcome.Failure =
        OfficialOutcome.Failure(OfficialFailure(OfficialOutcome.CODE_MALFORMED))
}

private fun JSONObject.stringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return get(key) as? String
}

private fun JSONObject.longOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return when (val value = get(key)) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }
}

private fun JSONObject.intOrNull(key: String): Int? = longOrNull(key)?.toInt()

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

private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { opt(it) as? JSONObject }

private fun JSONArray.strings(): List<String> = (0 until length()).mapNotNull { opt(it) as? String }
