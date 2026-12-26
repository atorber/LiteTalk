package dev.agentwechat.litetalk.piliplus

/**
 * PiliPlus 接口端点与查询参数构造，集中管理所有 URL（与 iOS 调用点一一对应）。
 *
 * 纯逻辑层：URL 拼装用 `StringBuilder`，避免依赖 `android.net.Uri`。
 */

internal object PiliEndpoints {

    // ---------- 端点 ----------

    const val NAV = "https://api.bilibili.com/x/web-interface/nav"
    const val FINGER_SPI = "https://api.bilibili.com/x/frontend/finger/spi"
    const val QR_GENERATE = "https://passport.bilibili.com/x/passport-login/web/qrcode/generate"
    const val QR_POLL = "https://passport.bilibili.com/x/passport-login/web/qrcode/poll"
    const val RECOMMEND = "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd"
    const val POPULAR = "https://api.bilibili.com/x/web-interface/popular"
    const val RANKING = "https://api.bilibili.com/x/web-interface/ranking/v2"
    const val LIVE_LIST = "https://api.live.bilibili.com/xlive/web-interface/v1/second/getListByArea"
    const val HOT_SEARCH = "https://s.search.bilibili.com/main/hotword"
    const val SEARCH_SUGGEST = "https://s.search.bilibili.com/main/suggest"
    const val SEARCH_TYPE = "https://api.bilibili.com/x/web-interface/wbi/search/type"
    const val SEARCH_ALL = "https://api.bilibili.com/x/web-interface/wbi/search/all/v2"
    const val VIDEO_DETAIL = "https://api.bilibili.com/x/web-interface/view/detail"
    const val PLAY_URL_WBI = "https://api.bilibili.com/x/player/wbi/playurl"
    const val PLAY_URL = "https://api.bilibili.com/x/player/playurl"
    const val DANMAKU_LIST = "https://api.bilibili.com/x/v1/dm/list.so"
    const val REPLY_MAIN = "https://api.bilibili.com/x/v2/reply"
    const val REPLY_SUB = "https://api.bilibili.com/x/v2/reply/reply"

    // ---------- 查询串构造 ----------

    /**
     * 拼接 GET 查询串：键按字典序排序后百分号编码（与 iOS `queryItems` 生成 URL 的结果一致）。
     */
    fun buildURL(baseURL: String, query: Map<String, String>): String {
        if (query.isEmpty()) return baseURL
        val sb = StringBuilder(baseURL)
        sb.append(if (baseURL.contains('?')) '&' else '?')
        val parts = query.toSortedMap().map { (k, v) ->
            PiliWbi.encodeComponent(k) + "=" + PiliWbi.encodeComponent(v)
        }
        sb.append(parts.joinToString("&"))
        return sb.toString()
    }

    // ---------- 各端点参数 ----------

    /** 推荐流，对应 iOS `fetchRecommendFeed` 的 query。 */
    fun recommendQuery(freshIdx: Int): Map<String, String> {
        val idx = maxOf(1, freshIdx)
        return mapOf(
            "fresh_type" to if (freshIdx <= 1) "3" else "4",
            "version" to "1",
            "ps" to "20",
            "fresh_idx" to idx.toString(),
            "fresh_idx_1h" to idx.toString(),
            "homepage_ver" to "1",
            "feed_version" to "V8",
        )
    }

    /** 热门，对应 iOS `fetchPopular` 的 query。 */
    fun popularQuery(page: Int) = mapOf("pn" to maxOf(1, page).toString(), "ps" to "20")

    /** 排行，对应 iOS `fetchRanking` 的 query。 */
    fun rankingQuery(partition: PiliRankingPartition) = mapOf("rid" to partition.rid.toString(), "type" to "all")

    /** 直播列表，对应 iOS `fetchLiveFeed` 的 query。 */
    fun liveQuery(page: Int) = mapOf(
        "platform" to "web",
        "sort_type" to "online",
        "page" to maxOf(1, page).toString(),
        "page_size" to "24",
    )

    /** 搜索建议，对应 iOS `fetchSearchSuggest` 的 query。 */
    fun suggestQuery(term: String) = mapOf("term" to term, "main_ver" to "v1")

    /** 视频搜索，对应 iOS `searchVideos` 的 query（duration>0 时附加）。 */
    fun searchVideoQuery(keyword: String, page: Int, order: String, duration: Int): Map<String, String> {
        val query = linkedMapOf(
            "search_type" to "video",
            "keyword" to keyword,
            "page" to maxOf(1, page).toString(),
            "page_size" to "20",
            "order" to order,
        )
        if (duration > 0) query["duration"] = duration.toString()
        return query
    }

    /** 用户搜索，对应 iOS `searchUsers` 的 query。 */
    fun searchUserQuery(keyword: String, page: Int) = mapOf(
        "search_type" to "bili_user",
        "keyword" to keyword,
        "page" to maxOf(1, page).toString(),
        "page_size" to "20",
    )

    /** 综合搜索，对应 iOS `searchAllMixed` 的 query。 */
    fun searchAllQuery(keyword: String, page: Int) = mapOf(
        "keyword" to keyword,
        "page" to maxOf(1, page).toString(),
    )

    /** 直播间搜索，对应 iOS `searchLiveRooms` 的 query。 */
    fun searchLiveQuery(keyword: String, page: Int) = mapOf(
        "search_type" to "live_room",
        "keyword" to keyword,
        "page" to maxOf(1, page).toString(),
        "page_size" to "20",
    )

    /** 番剧 / PGC 搜索，对应 iOS `searchBangumi` 的 query。 */
    fun searchBangumiQuery(keyword: String, page: Int) = mapOf(
        "search_type" to "media_bangumi",
        "keyword" to keyword,
        "page" to maxOf(1, page).toString(),
        "page_size" to "20",
    )

    /** 专栏搜索，对应 iOS `searchArticles` 的 query。 */
    fun searchArticleQuery(keyword: String, page: Int) = mapOf(
        "search_type" to "article",
        "keyword" to keyword,
        "page" to maxOf(1, page).toString(),
        "page_size" to "20",
    )

    /** 视频详情，对应 iOS `fetchVideoDetail` 的 query。 */
    fun videoDetailQuery(bvid: String, aid: Long): Map<String, String> {
        if (bvid.isNotEmpty()) return mapOf("bvid" to bvid)
        if (aid > 0L) return mapOf("aid" to aid.toString())
        throw PiliApiException(PiliErrorKind.InvalidUrl)
    }

    /** 播放地址，对应 iOS `fetchVideoPlayStream` 的 query。 */
    fun playStreamQuery(bvid: String, aid: Long, cid: Long, qn: Int): Map<String, String> {
        val query = linkedMapOf(
            "cid" to cid.toString(),
            "qn" to qn.toString(),
            "fnval" to "1",
            "fnver" to "0",
            "fourk" to "1",
        )
        if (bvid.isNotEmpty()) query["bvid"] = bvid else query["aid"] = aid.toString()
        return query
    }

    /** 播放地址兜底（html5），对应 iOS fallback 的附加参数。 */
    fun playStreamFallbackQuery(bvid: String, aid: Long, cid: Long, qn: Int): Map<String, String> {
        val query = playStreamQuery(bvid, aid, cid, qn).toMutableMap()
        query["platform"] = "html5"
        query["high_quality"] = "1"
        return query
    }

    /** DASH 播放地址（fnval=17 → durl | DASH），供 Media3 选流。 */
    fun playStreamDashQuery(bvid: String, aid: Long, cid: Long, qn: Int): Map<String, String> {
        val query = playStreamQuery(bvid, aid, cid, qn).toMutableMap()
        query["fnval"] = "17"
        return query
    }

    /** DASH 播放地址兜底（html5）。 */
    fun playStreamDashFallbackQuery(bvid: String, aid: Long, cid: Long, qn: Int): Map<String, String> {
        val query = playStreamDashQuery(bvid, aid, cid, qn).toMutableMap()
        query["platform"] = "html5"
        query["high_quality"] = "1"
        return query
    }

    /** 弹幕列表 URL，对应 iOS `fetchDanmaku`。 */
    fun danmakuURL(cid: Long): String = "$DANMAKU_LIST?oid=$cid"

    /** 根评论，对应 iOS `fetchRepliesOrdered` 的 query。 */
    fun replyMainQuery(oid: Long, type: Int, page: Int, sort: Int) = mapOf(
        "oid" to oid.toString(),
        "type" to type.toString(),
        "pn" to maxOf(1, page).toString(),
        "ps" to "20",
        "sort" to sort.toString(),
    )

    /** 楼中楼，对应 iOS `fetchSubRepliesOrdered` 的 query。 */
    fun replySubQuery(oid: Long, type: Int, root: Long, page: Int) = mapOf(
        "oid" to oid.toString(),
        "type" to type.toString(),
        "root" to root.toString(),
        "pn" to maxOf(1, page).toString(),
        "ps" to "20",
    )

    /** 扫码轮询 URL。 */
    fun qrPollURL(qrcodeKey: String): String = "$QR_POLL?qrcode_key=" + PiliWbi.encodeComponent(qrcodeKey)
}
