package dev.agentwechat.litetalk.piliplus

import org.json.JSONObject

/**
 * PiliPlus API 客户端（编排层），对应 iOS `PiliPlusAPI` 中本批范围内的全部读接口。
 *
 * 依赖注入：传输（[PiliTransport]）、凭据存储（[PiliCredentialStore]）、时间源（[timeMillis]）、
 * mixin key 刷新（[dayOfMonth]，与 iOS 的按天缓存一致）。纯逻辑层可在宿主单测中用假实现覆盖。
 *
 * 所有接口的返回值形状与 iOS 相同：`getData` 在 `code != 0` 时抛 [PiliApiException]（kind=Server），
 * 其余按 `data ?? result` 取有效载荷。
 */
internal class PiliPlusClient(
    private val transport: PiliTransport,
    private val store: PiliCredentialStore,
    private val timeMillis: () -> Long = { System.currentTimeMillis() },
    private val dayOfMonth: () -> Int = { java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH) },
) {

    /** 当前凭据（含 buvid3/buvid4），由导入/扫码登录写入。 */
    var credentials: PiliCredentials = store.load()
        private set

    /** mixin key 按天缓存，对应 iOS `cachedMixinKey / mixinKeyDay`。 */
    private var cachedMixinKey: String = ""
    private var mixinKeyDay: Int = -1

    /** buvid 只在进程内拉取一次，对应 iOS `buvidFetched`。 */
    private var buvidFetched = false

    // ---------- 基础请求 ----------

    /** 保证 buvid3/buvid4 存在（缺失时请求 finger/spi），对应 iOS `ensureBuvidIfNeeded`。 */
    suspend fun ensureBuvidIfNeeded() {
        if (buvidFetched && credentials.buvid3.isNotEmpty()) return
        buvidFetched = true
        if (credentials.buvid3.isNotEmpty()) return
        val response = try {
            transport.execute(PiliHttpRequest(PiliEndpoints.FINGER_SPI, headers = authHeaders(auth = false)))
        } catch (_: PiliApiException) {
            return
        }
        runCatching {
            val root = JSONObject(response.bodyText)
            val data = root.optJSONObject("data") ?: return
            val b3 = data.optString("b_3", "")
            val b4 = data.optString("b_4", "")
            if (b3.isNotEmpty() || b4.isNotEmpty()) {
                var next = credentials
                if (b3.isNotEmpty()) next = next.withCookie("buvid3", b3)
                if (b4.isNotEmpty()) next = next.withCookie("buvid4", b4)
                credentials = next
                store.save(next)
            }
        }
    }

    /** 请求头（含 Cookie），对应 iOS `rawGetJSON` 的 header 组装。 */
    private fun authHeaders(auth: Boolean): Map<String, String> {
        val headers = linkedMapOf(
            "User-Agent" to PiliHttpConstants.browserUserAgent,
            "Referer" to PiliHttpConstants.referer,
            "Accept" to PiliHttpConstants.acceptJson,
        )
        val cookie = PiliCookie.cookieHeader(credentials, includeAuth = auth)
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        return headers
    }

    /** GET 并解析 JSON 根对象；网络失败抛 Network，解析失败抛 DecodeFailed。 */
    private suspend fun rawGetJSON(baseURL: String, query: Map<String, String>, includeAuth: Boolean): JSONObject {
        ensureBuvidIfNeeded()
        val url = PiliEndpoints.buildURL(baseURL, query)
        val request = PiliHttpRequest(url = url, method = "GET", headers = authHeaders(includeAuth))
        val response = transport.execute(request)
        return runCatching { JSONObject(response.bodyText) }.getOrElse {
            throw PiliApiException(PiliErrorKind.DecodeFailed)
        }
    }

    /** 取有效载荷（`data ?? result`），`code != 0` 抛 Server。 */
    private suspend fun getData(
        baseURL: String,
        query: Map<String, String>,
        wbi: Boolean = false,
        includeAuth: Boolean = true,
    ): JSONObject {
        val params = if (wbi) signWBI(query) else query
        val root = rawGetJSON(baseURL, params, includeAuth)
        val code = PiliParsers.rootCode(root)
        if (code != 0) {
            throw PiliApiException(
                kind = PiliErrorKind.Server,
                code = code,
                serverMessage = root.optString("message", ""),
            )
        }
        return PiliParsers.payload(root)
    }

    /** WBI 签名（mixin key 按天缓存），对应 iOS `signWBI`。 */
    private suspend fun signWBI(params: Map<String, String>): Map<String, String> {
        val mixinKey = getMixinKey()
        return PiliWbi.signWBI(params, mixinKey, timeMillis() / 1000L)
    }

    /** 获取 mixin key；失败返回空串（与 iOS 一致，签名退化为空 key）。 */
    private suspend fun getMixinKey(): String {
        val day = dayOfMonth()
        if (cachedMixinKey.isNotEmpty() && mixinKeyDay == day) return cachedMixinKey
        val root = runCatching {
            rawGetJSON(PiliEndpoints.NAV, emptyMap(), includeAuth = true)
        }.getOrNull() ?: return cachedMixinKey
        val wbiImg = root.optJSONObject("data")?.optJSONObject("wbi_img") ?: return cachedMixinKey
        val imgUrl = wbiImg.optString("img_url", "")
        val subUrl = wbiImg.optString("sub_url", "")
        if (imgUrl.isEmpty() || subUrl.isEmpty()) return cachedMixinKey
        val mixed = PiliWbi.buildMixinKey(imgUrl, subUrl)
        if (mixed.isNotEmpty()) {
            cachedMixinKey = mixed
            mixinKeyDay = day
        }
        return mixed
    }

    // ---------- 账号 ----------

    /**
     * 导入粘贴的 Cookie 字符串并校验登录态，对应 iOS `importCookieString`。
     * 校验失败抛 Server(code=-1, kind=Server)；成功后保存并重置 mixin 缓存。
     */
    suspend fun importCookieString(rawCookie: String): PiliAccountSession {
        var next = credentials
        for (part in rawCookie.split(';')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (value.isEmpty()) continue
            next = next.withCookie(name, value)
        }
        if (!next.isLoggedIn) {
            throw PiliApiException(
                kind = PiliErrorKind.Server,
                code = -1,
                serverMessage = "",
            )
        }
        credentials = next
        store.save(next)
        resetMixinCache()
        return fetchAccountInfo()
    }

    /** 登录态校验：`isLogin != true` 或 `code != 0` 时按 iOS 语义抛错。 */
    suspend fun fetchAccountInfo(): PiliAccountSession {
        if (!credentials.isLoggedIn) throw PiliApiException(PiliErrorKind.LoginRequired)
        val root = rawGetJSON(PiliEndpoints.NAV, emptyMap(), includeAuth = true)
        val code = PiliParsers.rootCode(root)
        val data = root.optJSONObject("data")
        val session = data?.let { PiliParsers.parseAccountInfo(it) }
        if (code != 0 || session == null) {
            throw PiliApiException(
                kind = if (code != 0) PiliErrorKind.Server else PiliErrorKind.LoginExpired,
                code = code,
                serverMessage = root.optString("message", ""),
            )
        }
        return session
    }

    /** 生成扫码登录会话。 */
    suspend fun generateWebQRCode(): PiliQrLoginSession {
        val data = getData(PiliEndpoints.QR_GENERATE, emptyMap(), includeAuth = false)
        return PiliParsers.parseQrSession(data) ?: throw PiliApiException(PiliErrorKind.DecodeFailed)
    }

    /**
     * 轮询扫码登录，对应 iOS `pollWebQRCode`。
     * 成功时合并响应头 Cookie 与回跳 URL 参数（后者只补空字段），保存凭据并拉取账号信息。
     */
    suspend fun pollWebQRCode(qrcodeKey: String): PiliQrPollState {
        val request = PiliHttpRequest(
            url = PiliEndpoints.qrPollURL(qrcodeKey),
            method = "GET",
            headers = mapOf(
                "User-Agent" to PiliHttpConstants.browserUserAgent,
                "Referer" to PiliHttpConstants.referer,
            ),
        )
        val response = transport.execute(request)
        val root = runCatching { JSONObject(response.bodyText) }.getOrElse {
            throw PiliApiException(PiliErrorKind.DecodeFailed)
        }
        val d = root.optJSONObject("data") ?: throw PiliApiException(PiliErrorKind.DecodeFailed)
        val code = d.optInt("code", -1)
        return when (code) {
            86101 -> PiliQrPollState.WaitingScan
            86090 -> PiliQrPollState.ScannedNeedConfirm
            86038 -> PiliQrPollState.Expired
            0 -> {
                var next = credentials
                for ((name, value) in PiliCookie.extractCookies(response.headerFields)) {
                    next = next.withCookie(name, value)
                }
                val redirect = d.optString("url", "")
                if (redirect.isNotEmpty()) {
                    for ((name, value) in PiliCookie.parseLoginRedirectQuery(redirect)) {
                        next = next.fillCookieIfEmpty(name, value)
                    }
                }
                if (!next.isLoggedIn) throw PiliApiException(PiliErrorKind.DecodeFailed)
                credentials = next
                store.save(next)
                resetMixinCache()
                PiliQrPollState.Succeeded(fetchAccountInfo())
            }
            else -> throw PiliApiException(
                kind = PiliErrorKind.Server,
                code = code,
                serverMessage = d.optString("message", ""),
            )
        }
    }

    /** 重置 mixin key 缓存。 */
    private fun resetMixinCache() {
        cachedMixinKey = ""
        mixinKeyDay = -1
    }

    // ---------- 首页信息流 ----------

    /**
     * 推荐流；为空或失败时回退到热门（freshIdx 作为页码），对应 iOS `fetchRecommendFeed`。
     */
    suspend fun fetchRecommendFeed(freshIdx: Int): List<PiliVideoItem> {
        runCatching {
            val data = getData(PiliEndpoints.RECOMMEND, PiliEndpoints.recommendQuery(freshIdx), wbi = true)
            val parsed = PiliParsers.parseRecommendList(data)
            if (parsed.isNotEmpty()) return parsed
        }
        return fetchPopular(maxOf(1, freshIdx))
    }

    /** 热门视频，对应 iOS `fetchPopular`。 */
    suspend fun fetchPopular(page: Int): List<PiliVideoItem> {
        val data = getData(PiliEndpoints.POPULAR, PiliEndpoints.popularQuery(page))
        return PiliParsers.parseVideoList(data, "list")
    }

    /** 排行榜，对应 iOS `fetchRanking`。 */
    suspend fun fetchRanking(partition: PiliRankingPartition): List<PiliVideoItem> {
        val data = getData(PiliEndpoints.RANKING, PiliEndpoints.rankingQuery(partition))
        return PiliParsers.parseVideoList(data, "list")
    }

    /** 直播列表，对应 iOS `fetchLiveFeed`。 */
    suspend fun fetchLiveFeed(page: Int): List<PiliLiveRoomItem> {
        val data = getData(PiliEndpoints.LIVE_LIST, PiliEndpoints.liveQuery(page))
        return PiliParsers.parseLiveList(data)
    }

    // ---------- 搜索 ----------

    /** 热搜词，对应 iOS `fetchHotSearch`（不带登录 Cookie）。 */
    suspend fun fetchHotSearch(): List<PiliSearchHotItem> {
        val root = rawGetJSON(PiliEndpoints.HOT_SEARCH, emptyMap(), includeAuth = false)
        return PiliParsers.parseHotSearch(root)
    }

    /** 搜索建议，对应 iOS `fetchSearchSuggest`（任何失败都返回空）。 */
    suspend fun fetchSearchSuggest(term: String): List<String> {
        val trimmed = term.trim()
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching {
            rawGetJSON(PiliEndpoints.SEARCH_SUGGEST, PiliEndpoints.suggestQuery(trimmed), includeAuth = false)
        }.getOrNull() ?: return emptyList()
        return PiliParsers.parseSuggest(root)
    }

    /** 视频搜索，对应 iOS `searchVideos`。 */
    suspend fun searchVideos(keyword: String, page: Int, order: String = "totalrank", duration: Int = 0): List<PiliVideoItem> {
        val data = getData(
            PiliEndpoints.SEARCH_TYPE,
            PiliEndpoints.searchVideoQuery(keyword, page, order, duration),
            wbi = true,
        )
        return PiliParsers.parseSearchVideoList(data)
    }

    /** 用户搜索，对应 iOS `searchUsers`。 */
    suspend fun searchUsers(keyword: String, page: Int): List<PiliSearchUserItem> {
        val data = getData(PiliEndpoints.SEARCH_TYPE, PiliEndpoints.searchUserQuery(keyword, page), wbi = true)
        return PiliParsers.parseSearchUserList(data)
    }

    /** 直播间搜索，对应 iOS `searchLiveRooms`。 */
    suspend fun searchLiveRooms(keyword: String, page: Int): List<PiliLiveRoomItem> {
        val data = getData(PiliEndpoints.SEARCH_TYPE, PiliEndpoints.searchLiveQuery(keyword, page), wbi = true)
        return PiliParsers.parseSearchLiveList(data)
    }

    /** 番剧 / PGC 搜索，对应 iOS `searchBangumi`。 */
    suspend fun searchBangumi(keyword: String, page: Int): List<PiliBangumiItem> {
        val data = getData(PiliEndpoints.SEARCH_TYPE, PiliEndpoints.searchBangumiQuery(keyword, page), wbi = true)
        return PiliParsers.parseSearchBangumiList(data)
    }

    /** 专栏搜索，对应 iOS `searchArticles`。 */
    suspend fun searchArticles(keyword: String, page: Int): List<PiliArticleItem> {
        val data = getData(PiliEndpoints.SEARCH_TYPE, PiliEndpoints.searchArticleQuery(keyword, page), wbi = true)
        return PiliParsers.parseSearchArticleList(data)
    }

    /** 综合搜索，对应 iOS `searchAllMixed`。 */
    suspend fun searchAllMixed(keyword: String, page: Int): PiliSearchAllResult {
        val data = getData(PiliEndpoints.SEARCH_ALL, PiliEndpoints.searchAllQuery(keyword, page), wbi = true)
        return PiliParsers.parseSearchAll(data)
    }

    // ---------- 视频详情 ----------

    /** 视频详情，对应 iOS `fetchVideoDetail`（不含点赞/投币/收藏状态查询）。 */
    suspend fun fetchVideoDetail(bvid: String, aid: Long = 0L): PiliVideoDetail {
        val data = getData(PiliEndpoints.VIDEO_DETAIL, PiliEndpoints.videoDetailQuery(bvid, aid))
        return PiliParsers.parseVideoDetail(data) ?: throw PiliApiException(PiliErrorKind.DecodeFailed)
    }

    /**
     * 播放地址（durl 直链），对应 iOS `fetchVideoPlayStream`：
     * 先请求 WBI 签名的 `wbi/playurl`，失败后用 `platform=html5&high_quality=1` 的非 WBI 接口兜底。
     */
    suspend fun fetchVideoPlayStream(bvid: String, aid: Long, cid: Long, qn: Int = 80): PiliPlayStream {
        val primaryQuery = PiliEndpoints.playStreamQuery(bvid, aid, cid, qn)
        runCatching {
            val data = getData(PiliEndpoints.PLAY_URL_WBI, primaryQuery, wbi = true)
            val parsed = PiliParsers.parsePlayStream(data, qn)
            if (parsed != null) return parsed
        }
        val fallbackQuery = PiliEndpoints.playStreamFallbackQuery(bvid, aid, cid, qn)
        val fallbackData = getData(PiliEndpoints.PLAY_URL, fallbackQuery, wbi = false)
        return PiliParsers.parsePlayStream(fallbackData, qn)
            ?: throw PiliApiException(PiliErrorKind.NoPlayableStream)
    }

    /**
     * 播放地址（DASH + durl），供 Media3 选流：请求 `fnval=17`（durl | DASH），
     * 优先 WBI 接口，失败后用非 WBI 兜底。返回 null 表示两路都没解析出可播放流。
     */
    suspend fun fetchPlayUrlInfo(bvid: String, aid: Long, cid: Long, qn: Int = 80): PiliPlayUrlInfo? {
        val primaryQuery = PiliEndpoints.playStreamDashQuery(bvid, aid, cid, qn)
        runCatching {
            val data = getData(PiliEndpoints.PLAY_URL_WBI, primaryQuery, wbi = true)
            PiliPlayUrl.parse(data, qn)?.let { return it }
        }
        val fallbackQuery = PiliEndpoints.playStreamDashFallbackQuery(bvid, aid, cid, qn)
        val fallbackData = getData(PiliEndpoints.PLAY_URL, fallbackQuery, wbi = false)
        return PiliPlayUrl.parse(fallbackData, qn)
    }

    /**
     * 弹幕列表，对应 iOS `fetchDanmaku`：请求原始字节，必要时 raw-deflate 解压后 SAX 解析。
     */
    suspend fun fetchDanmaku(cid: Long): List<PiliDanmakuItem> {
        if (cid <= 0L) return emptyList()
        val request = PiliHttpRequest(
            url = PiliEndpoints.danmakuURL(cid),
            method = "GET",
            headers = mapOf(
                "User-Agent" to PiliHttpConstants.browserUserAgent,
                "Referer" to PiliHttpConstants.referer,
            ),
        )
        val response = runCatching { transport.execute(request) }.getOrNull() ?: return emptyList()
        return PiliDanmaku.parseResponseBytes(response.bodyBytes)
    }

    // ---------- 评论 ----------

    /** 根评论（含置顶），对应 iOS `fetchRepliesOrdered`。 */
    suspend fun fetchRepliesOrdered(oid: Long, type: Int = 1, page: Int = 1, sort: Int = 2): List<PiliReplyItem> {
        val data = getData(PiliEndpoints.REPLY_MAIN, PiliEndpoints.replyMainQuery(oid, type, page, sort))
        return PiliParsers.parseRepliesOrdered(data, page)
    }

    /** 楼中楼评论，对应 iOS `fetchSubRepliesOrdered`。 */
    suspend fun fetchSubReplies(oid: Long, root: Long, page: Int = 1): List<PiliReplyItem> {
        val data = getData(PiliEndpoints.REPLY_SUB, PiliEndpoints.replySubQuery(oid, 1, root, page))
        return PiliParsers.parseReplies(data)
    }

    /** 强制重读凭据（外部修改 SharedPreferences 后调用）。 */
    fun reloadCredentials() {
        credentials = store.load()
    }
}
