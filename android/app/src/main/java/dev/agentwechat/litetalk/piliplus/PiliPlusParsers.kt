package dev.agentwechat.litetalk.piliplus

/**
 * B 站 JSON 解析器集合，对应 iOS `PiliPlusAPI` 中的各 `parse*` 函数。
 *
 * 统一使用 `org.json`，字段缺省语义与 iOS 一致：数值缺省 0、字符串缺省空、跳过无关键字段的条目。
 * 用户可见的中文兜底文案不在此层生成（空字符串由界面层 `tr(...)` 兜底）。
 */

internal object PiliParsers {

    // ---------- 通用取值 ----------

    private fun obj(json: org.json.JSONObject?, key: String): org.json.JSONObject? =
        json?.optJSONObject(key)

    private fun str(json: org.json.JSONObject?, key: String): String = json?.optString(key, "") ?: ""

    private fun optLong(json: org.json.JSONObject?, key: String): Long =
        when {
            json == null -> 0L
            json.opt(key) is String -> json.optString(key, "0").toLongOrNull() ?: 0L
            else -> json.optLong(key, 0L)
        }

    private fun optInt(json: org.json.JSONObject?, key: String): Int =
        when {
            json == null -> 0
            json.opt(key) is String -> json.optString(key, "0").toIntOrNull() ?: 0
            else -> json.optInt(key, 0)
        }

    private fun optDouble(json: org.json.JSONObject?, key: String): Double = json?.optDouble(key, 0.0) ?: 0.0

    private fun optBool(json: org.json.JSONObject?, key: String): Boolean = json?.optBoolean(key, false) ?: false

    /** 顶层 `code`：`getData` 的判定与其一致。 */
    fun rootCode(root: org.json.JSONObject): Int =
        if (root.opt("code") is String) root.optString("code", "-1").toIntOrNull() ?: -1
        else root.optInt("code", -1)

    /** 顶层 `data` / `result` 二选一，优先 `data`。 */
    fun payload(root: org.json.JSONObject): org.json.JSONObject {
        val data = root.optJSONObject("data")
        if (data != null) return data
        return root.optJSONObject("result") ?: org.json.JSONObject()
    }

    // ---------- 视频条目 ----------

    /** 推荐流条目，对应 iOS `parseRecommendVideo`。 */
    fun parseRecommendVideo(item: org.json.JSONObject): PiliVideoItem? {
        val bvid = item.optString("bvid", "")
        val aid = if (item.opt("id") != org.json.JSONObject.NULL && item.has("id")) item.optLong("id", 0L) else item.optLong("aid", 0L)
        if (bvid.isEmpty() && aid <= 0L) return null
        val owner = item.optJSONObject("owner")
        val stat = item.optJSONObject("stat")
        return PiliVideoItem(
            aid = aid,
            bvid = bvid,
            cid = optLong(item, "cid"),
            title = str(item, "title"),
            desc = "",
            coverURL = PiliFormat.httpsURL(str(item, "pic")),
            authorName = str(owner, "name"),
            authorMid = optLong(owner, "mid"),
            authorFace = PiliFormat.httpsURL(str(owner, "face")),
            durationSeconds = optInt(item, "duration"),
            viewCount = optLong(stat, "view"),
            danmakuCount = optLong(stat, "danmaku"),
            likeCount = optLong(stat, "like"),
            pubDate = optLong(item, "pubdate"),
            rcmdReason = str(item.optJSONObject("rcmd_reason"), "content"),
        )
    }

    /** 通用视频条目，对应 iOS `parseArchiveVideo`（含分 P）。 */
    fun parseArchiveVideo(item: org.json.JSONObject): PiliVideoItem? {
        val bvid = item.optString("bvid", "")
        val aid = optLong(item, "aid")
        if (bvid.isEmpty() && aid <= 0L) return null
        val owner = item.optJSONObject("owner")
        val stat = item.optJSONObject("stat")
        val pages = mutableListOf<PiliVideoPage>()
        val pagesRaw = item.optJSONArray("pages")
        if (pagesRaw != null) {
            for (i in 0 until pagesRaw.length()) {
                val row = pagesRaw.optJSONObject(i) ?: continue
                val cid = optLong(row, "cid")
                if (cid <= 0L) continue
                pages.add(
                    PiliVideoPage(
                        cid = cid,
                        page = optInt(row, "page").let { if (it <= 0) 1 else it },
                        part = str(row, "part"),
                        duration = optInt(row, "duration"),
                    )
                )
            }
        }
        return PiliVideoItem(
            aid = aid,
            bvid = bvid,
            cid = optLong(item, "cid").let { if (it > 0L) it else pages.firstOrNull()?.cid ?: 0L },
            title = str(item, "title"),
            desc = str(item, "desc"),
            coverURL = PiliFormat.httpsURL(str(item, "pic")),
            authorName = str(owner, "name"),
            authorMid = optLong(owner, "mid"),
            authorFace = PiliFormat.httpsURL(str(owner, "face")),
            durationSeconds = optInt(item, "duration"),
            viewCount = optLong(stat, "view"),
            danmakuCount = optLong(stat, "danmaku"),
            likeCount = optLong(stat, "like"),
            coinCount = optLong(stat, "coin"),
            favCount = optLong(stat, "favorite"),
            shareCount = optLong(stat, "share"),
            pubDate = optLong(item, "pubdate"),
            tname = str(item, "tname"),
            pages = pages,
        )
    }

    // ---------- 搜索 ----------

    /** 热搜词条，对应 iOS `fetchHotSearch` 的解析部分。 */
    fun parseHotSearch(root: org.json.JSONObject): List<PiliSearchHotItem> {
        val list = root.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<PiliSearchHotItem>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val keyword = item.optString("keyword", "")
            if (keyword.isEmpty()) continue
            val icon = item.optString("icon", "")
            out.add(
                PiliSearchHotItem(
                    keyword = keyword,
                    showName = item.optString("show_name", keyword.ifEmpty { keyword }),
                    iconURL = if (icon.isEmpty()) "" else PiliFormat.httpsURL(icon),
                )
            )
        }
        return out
    }

    /** 搜索建议，对应 iOS `fetchSearchSuggest`。 */
    fun parseSuggest(root: org.json.JSONObject): List<String> {
        val tags = root.optJSONObject("result")?.optJSONArray("tag") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until tags.length()) {
            val value = tags.optJSONObject(i)?.optString("value", "") ?: continue
            if (value.isNotEmpty()) out.add(value)
        }
        return out
    }

    /** 视频搜索条目，对应 iOS `searchVideos` 的解析部分。 */
    fun parseSearchVideo(item: org.json.JSONObject): PiliVideoItem? {
        val bvid = item.optString("bvid", "")
        val aid = optLong(item, "aid")
        if (aid <= 0L && bvid.isEmpty()) return null
        return PiliVideoItem(
            aid = aid,
            bvid = bvid,
            cid = 0L,
            title = PiliFormat.stripHTMLTags(item.optString("title", "")),
            desc = item.optString("description", ""),
            coverURL = PiliFormat.httpsURL(item.optString("pic", "")),
            authorName = item.optString("author", ""),
            authorMid = optLong(item, "mid"),
            authorFace = PiliFormat.httpsURL(item.optString("upic", "")),
            durationSeconds = PiliFormat.parseDurationString(item.optString("duration", "")),
            viewCount = optLong(item, "play"),
            danmakuCount = optLong(item, "video_review"),
            likeCount = optLong(item, "like"),
            favCount = optLong(item, "favorites"),
            pubDate = optLong(item, "pubdate"),
            tname = item.optString("typename", ""),
        )
    }

    /** 用户搜索条目，对应 iOS `searchUsers` 的解析部分。 */
    fun parseSearchUser(item: org.json.JSONObject): PiliSearchUserItem? {
        val mid = optLong(item, "mid")
        if (mid <= 0L) return null
        return PiliSearchUserItem(
            mid = mid,
            uname = item.optString("uname", ""),
            sign = item.optString("usign", ""),
            avatar = PiliFormat.httpsURL(item.optString("upic", "")),
            fans = optLong(item, "fans"),
            videos = optLong(item, "videos"),
            isFollowed = optInt(item, "is_live") == 999,
        )
    }

    // ---------- 直播 ----------

    /** 直播间条目，对应 iOS `fetchLiveFeed` 的解析部分。 */
    fun parseLiveRoom(item: org.json.JSONObject): PiliLiveRoomItem? {
        val roomid = optLong(item, "roomid")
        if (roomid <= 0L) return null
        return PiliLiveRoomItem(
            roomid = roomid,
            uid = optLong(item, "uid"),
            title = PiliFormat.stripHTMLTags(item.optString("title", "")),
            uname = item.optString("uname", ""),
            face = PiliFormat.httpsURL(item.optString("face", "")),
            coverURL = PiliFormat.httpsURL(item.optString("cover", item.optString("user_cover", ""))),
            areaName = item.optString("area_name", ""),
            parentAreaName = item.optString("parent_area_name", ""),
            online = optLong(item, "online"),
        )
    }

    // ---------- 视频详情 ----------

    /** 视频详情，对应 iOS `fetchVideoDetail` 的解析部分（不含点赞/投币/收藏状态）。 */
    fun parseVideoDetail(root: org.json.JSONObject): PiliVideoDetail? {
        val view = root.optJSONObject("View") ?: return null
        val video = parseArchiveVideo(view) ?: return null
        val card = root.optJSONObject("Card")
        val tags = mutableListOf<String>()
        val tagsRaw = root.optJSONArray("Tags")
        if (tagsRaw != null) {
            for (i in 0 until tagsRaw.length()) {
                val name = tagsRaw.optJSONObject(i)?.optString("tag_name", "") ?: continue
                if (name.isNotEmpty()) tags.add(name)
            }
        }
        val related = mutableListOf<PiliVideoItem>()
        val relatedRaw = root.optJSONArray("Related")
        if (relatedRaw != null) {
            for (i in 0 until relatedRaw.length()) {
                parseArchiveVideo(relatedRaw.optJSONObject(i) ?: continue) ?.let { related.add(it) }
            }
        }
        return PiliVideoDetail(
            video = video,
            followerCount = optLong(card, "follower"),
            following = optBool(card, "following"),
            tags = tags,
            related = related,
            argueMsg = str(view.optJSONObject("argue_info"), "argue_msg"),
        )
    }

    // ---------- 播放地址 ----------

    /** 播放流响应，对应 iOS `parsePlayURLResponse`。 */
    fun parsePlayStream(data: org.json.JSONObject, requestedQn: Int): PiliPlayStream? {
        val durl = data.optJSONArray("durl") ?: return null
        if (durl.length() == 0) return null
        val first = durl.optJSONObject(0) ?: return null
        var url = first.optString("url", "")
        if (url.isEmpty()) {
            val backup = first.optJSONArray("backup_url") ?: return null
            if (backup.length() == 0) return null
            url = backup.optString(0, "")
        }
        if (url.isEmpty()) return null
        val currentQn = optInt(data, "quality").let { if (it > 0) it else requestedQn }
        val acceptQnRaw = data.optJSONArray("accept_quality")
        val acceptDescRaw = data.optJSONArray("accept_description")
        val options = mutableListOf<PiliQualityOption>()
        if (acceptQnRaw != null) {
            for (i in 0 until acceptQnRaw.length()) {
                val q = acceptQnRaw.optInt(i, 0)
                val label = if (acceptDescRaw != null && i < acceptDescRaw.length()) {
                    acceptDescRaw.optString(i, "")
                } else {
                    qualityFallbackLabel(q)
                }
                if (label.isEmpty()) {
                    options.add(PiliQualityOption(q, qualityFallbackLabel(q)))
                } else {
                    options.add(PiliQualityOption(q, label))
                }
            }
        }
        if (options.isEmpty()) {
            options.add(PiliQualityOption(currentQn, qualityFallbackLabel(currentQn)))
        }
        val currentLabel = options.firstOrNull { it.qn == currentQn }?.label ?: qualityFallbackLabel(currentQn)
        return PiliPlayStream(
            url = PiliFormat.httpsURL(url),
            quality = currentQn,
            qualityLabel = currentLabel,
            availableQualities = options,
            headers = mapOf(
                "Referer" to "https://www.bilibili.com/",
                "User-Agent" to PiliHttpConstants.browserUserAgent,
            ),
        )
    }

    /**
     * 清晰度兜底名（ASCII）：界面层负责映射成 `tr` 文案，与 iOS `qualityName` 输出语义一致。
     */
    fun qualityFallbackLabel(qn: Int): String = when (qn) {
        120 -> "4K"
        116 -> "1080P60"
        112 -> "1080P+"
        80 -> "1080P"
        64 -> "720P"
        32 -> "480P"
        16 -> "360P"
        else -> "${qn}P"
    }

    // ---------- 评论 ----------

    /** 评论条目，对应 iOS `parseReply`。 */
    fun parseReply(item: org.json.JSONObject): PiliReplyItem? {
        if (!item.has("rpid") || !item.has("oid")) return null
        val rpid = optLong(item, "rpid")
        val oid = optLong(item, "oid")
        if (rpid <= 0L || oid <= 0L) return null
        val member = item.optJSONObject("member")
        val content = item.optJSONObject("content")
        val replyControl = item.optJSONObject("reply_control")
        val subs = mutableListOf<PiliReplyItem>()
        val subsRaw = item.optJSONArray("replies")
        if (subsRaw != null) {
            for (i in 0 until subsRaw.length()) {
                parseReply(subsRaw.optJSONObject(i) ?: continue)?.let { subs.add(it) }
            }
        }
        val pictures = mutableListOf<PiliReplyPicture>()
        val picsRaw = content?.optJSONArray("pictures")
        if (picsRaw != null) {
            for (i in 0 until picsRaw.length()) {
                val p = picsRaw.optJSONObject(i) ?: continue
                val src = PiliFormat.httpsURL(p.optString("img_src", ""))
                if (src.isEmpty()) continue
                pictures.add(
                    PiliReplyPicture(
                        imgSrc = src,
                        imgWidth = optInt(p, "img_width"),
                        imgHeight = optInt(p, "img_height"),
                    )
                )
            }
        }
        var isGoods = false
        val jumpURL = content?.optJSONObject("jump_url")
        if (jumpURL != null) {
            for (key in jumpURL.keys()) {
                if (key.contains("mall.bilibili") || key.contains("taobao") || key.contains("jd.com")) {
                    isGoods = true
                    break
                }
            }
        }
        val emoteMap = linkedMapOf<String, String>()
        val rawEmotes = content?.optJSONObject("emote")
        if (rawEmotes != null) {
            for (k in rawEmotes.keys()) {
                val url = rawEmotes.optJSONObject(k)?.optString("url", "") ?: ""
                if (url.isNotEmpty()) emoteMap[k] = PiliFormat.httpsURL(url)
            }
        }
        return PiliReplyItem(
            rpid = rpid,
            oid = oid,
            uname = str(member, "uname"),
            mid = optLong(member, "mid"),
            avatar = PiliFormat.httpsURL(str(member, "avatar")),
            message = str(content, "message"),
            likeCount = optLong(item, "like"),
            liked = optInt(item, "action") == 1,
            ctime = optLong(item, "ctime"),
            location = str(replyControl, "location"),
            subReplyCount = if (item.has("rcount")) optInt(item, "rcount") else subs.size,
            subReplies = subs,
            pictures = pictures,
            isGoods = isGoods,
            upLiked = optBool(item.optJSONObject("up_action"), "like"),
            memberLevel = optInt(member?.optJSONObject("level_info"), "current_level"),
            medalName = str(member?.optJSONObject("fans_detail"), "medal_name"),
            medalLevel = optInt(member?.optJSONObject("fans_detail"), "level"),
            emoteMap = emoteMap,
        )
    }

    /**
     * 楼中楼评论页，对应 iOS `fetchSubReplies` 的解析部分。
     * `data.replies` 缺失时返回空列表。
     */
    fun parseReplies(data: org.json.JSONObject): List<PiliReplyItem> {
        val replies = data.optJSONArray("replies") ?: return emptyList()
        val out = mutableListOf<PiliReplyItem>()
        for (i in 0 until replies.length()) {
            parseReply(replies.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /**
     * 根评论页（含置顶），对应 iOS `fetchRepliesOrdered`。
     * 第 1 页会把 `data.upper.top` 前插（去重）。 */
    fun parseRepliesOrdered(data: org.json.JSONObject, page: Int): List<PiliReplyItem> {
        val list = parseReplies(data)
        if (page != 1) return list
        val top = data.optJSONObject("upper")?.optJSONObject("top") ?: return list
        val topItem = parseReply(top) ?: return list
        if (list.any { it.rpid == topItem.rpid }) return list
        return listOf(topItem) + list
    }

    // ---------- 账号 ----------

    /** 账号信息，对应 iOS `fetchAccountInfo` 的解析部分。 */
    fun parseAccountInfo(data: org.json.JSONObject): PiliAccountSession? {
        if (!data.optBoolean("isLogin", false)) return null
        return PiliAccountSession(
            mid = optLong(data, "mid"),
            uname = data.optString("uname", ""),
            face = PiliFormat.httpsURL(data.optString("face", "")),
            level = optInt(data.optJSONObject("level_info"), "current_level"),
            vipStatus = optInt(data, "vipStatus"),
            coinCount = optDouble(data, "money"),
            isLogin = true,
        )
    }

    /** 扫码会话，对应 iOS `generateWebQRCode`。 */
    fun parseQrSession(data: org.json.JSONObject): PiliQrLoginSession? {
        val url = data.optString("url", "")
        val key = data.optString("qrcode_key", "")
        if (url.isEmpty() || key.isEmpty()) return null
        return PiliQrLoginSession(url, key)
    }

    /** 直播条目列表快捷解析。 */
    fun parseLiveList(data: org.json.JSONObject): List<PiliLiveRoomItem> {
        val list = data.optJSONArray("list") ?: return emptyList()
        val out = mutableListOf<PiliLiveRoomItem>()
        for (i in 0 until list.length()) {
            parseLiveRoom(list.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 视频条目列表快捷解析。 */
    fun parseVideoList(data: org.json.JSONObject, key: String): List<PiliVideoItem> {
        val list = data.optJSONArray(key) ?: return emptyList()
        val out = mutableListOf<PiliVideoItem>()
        for (i in 0 until list.length()) {
            parseArchiveVideo(list.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 推荐流条目列表快捷解析。 */
    fun parseRecommendList(data: org.json.JSONObject): List<PiliVideoItem> {
        val list = data.optJSONArray("item") ?: return emptyList()
        val out = mutableListOf<PiliVideoItem>()
        for (i in 0 until list.length()) {
            parseRecommendVideo(list.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 用户搜索结果列表快捷解析。 */
    fun parseSearchUserList(data: org.json.JSONObject): List<PiliSearchUserItem> {
        val result = data.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<PiliSearchUserItem>()
        for (i in 0 until result.length()) {
            parseSearchUser(result.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 视频搜索结果列表快捷解析。 */
    fun parseSearchVideoList(data: org.json.JSONObject): List<PiliVideoItem> {
        val result = data.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<PiliVideoItem>()
        for (i in 0 until result.length()) {
            parseSearchVideo(result.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    // ---------- 搜索分类（直播 / 番剧 / 专栏 / 综合） ----------

    /** 直播间搜索条目，对应 iOS `searchLiveRooms` 的解析部分。 */
    fun parseSearchLive(item: org.json.JSONObject): PiliLiveRoomItem? {
        val roomid = optLong(item, "roomid")
        if (roomid <= 0L) return null
        return PiliLiveRoomItem(
            roomid = roomid,
            uid = optLong(item, "uid"),
            title = PiliFormat.stripHTMLTags(item.optString("title", "")),
            uname = item.optString("uname", ""),
            face = PiliFormat.httpsURL(item.optString("uface", "")),
            coverURL = PiliFormat.httpsURL(item.optString("cover", "")),
            areaName = item.optString("cate_name", ""),
            parentAreaName = "",
            online = optLong(item, "online"),
        )
    }

    /** 直播间搜索列表快捷解析。 */
    fun parseSearchLiveList(data: org.json.JSONObject): List<PiliLiveRoomItem> {
        val result = data.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<PiliLiveRoomItem>()
        for (i in 0 until result.length()) {
            parseSearchLive(result.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 番剧 / PGC 搜索条目，对应 iOS `searchBangumi` 的解析部分。 */
    fun parseSearchBangumi(item: org.json.JSONObject): PiliBangumiItem? {
        val sid = optLong(item, "season_id")
        if (sid <= 0L) return null
        val mediaScore = item.optJSONObject("media_score")
        val score = mediaScore?.opt("score")?.toString()?.takeIf { it != "null" }.orEmpty()
        return PiliBangumiItem(
            seasonId = sid,
            title = PiliFormat.stripHTMLTags(item.optString("title", "")),
            coverURL = PiliFormat.httpsURL(item.optString("cover", "")),
            badge = item.optString("season_type_name", ""),
            newEpDesc = item.optString("index_show", ""),
            score = score,
            viewCount = 0L,
            firstAid = 0L,
            firstBvid = "",
            firstCid = 0L,
        )
    }

    /** 番剧搜索列表快捷解析。 */
    fun parseSearchBangumiList(data: org.json.JSONObject): List<PiliBangumiItem> {
        val result = data.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<PiliBangumiItem>()
        for (i in 0 until result.length()) {
            parseSearchBangumi(result.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /** 专栏搜索条目，对应 iOS `searchArticles` 的解析部分。 */
    fun parseSearchArticle(item: org.json.JSONObject): PiliArticleItem? {
        val cvId = item.optLong("id", 0L)
        if (cvId <= 0L) return null
        val images = item.optJSONArray("image_urls")
        val cover = images?.optString(0, "") ?: ""
        return PiliArticleItem(
            cvId = cvId,
            title = PiliFormat.stripHTMLTags(item.optString("title", "")),
            summary = PiliFormat.stripHTMLTags(item.optString("desc", "")),
            coverURL = PiliFormat.httpsURL(cover),
            authorName = item.optString("author", ""),
            viewCount = optLong(item, "view"),
            likeCount = optLong(item, "like"),
        )
    }

    /** 专栏搜索列表快捷解析。 */
    fun parseSearchArticleList(data: org.json.JSONObject): List<PiliArticleItem> {
        val result = data.optJSONArray("result") ?: return emptyList()
        val out = mutableListOf<PiliArticleItem>()
        for (i in 0 until result.length()) {
            parseSearchArticle(result.optJSONObject(i) ?: continue)?.let { out.add(it) }
        }
        return out
    }

    /**
     * 「综合」搜索（`search/all/v2`）解析，对应 iOS `searchAllMixed`：
     * `data.result` 是按 `result_type` 分块的数组，逐块分发到对应解析器。
     */
    fun parseSearchAll(data: org.json.JSONObject): PiliSearchAllResult {
        val blocks = data.optJSONArray("result") ?: return PiliSearchAllResult()
        val videos = mutableListOf<PiliVideoItem>()
        val users = mutableListOf<PiliSearchUserItem>()
        val bangumi = mutableListOf<PiliBangumiItem>()
        val liveRooms = mutableListOf<PiliLiveRoomItem>()
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: continue
            val resultType = block.optString("result_type", "")
            val rows = block.optJSONArray("data") ?: continue
            for (j in 0 until rows.length()) {
                val row = rows.optJSONObject(j) ?: continue
                when (resultType) {
                    "video" -> parseSearchVideo(row)?.let { videos.add(it) }
                    "bili_user" -> parseSearchUser(row)?.let { users.add(it) }
                    "media_bangumi", "media_ft" -> parseSearchBangumi(row)?.let { bangumi.add(it) }
                    "live_room" -> parseSearchLive(row)?.let { liveRooms.add(it) }
                    else -> Unit
                }
            }
        }
        return PiliSearchAllResult(videos = videos, users = users, bangumi = bangumi, liveRooms = liveRooms)
    }
}

/** HTTP 常量（与 iOS 保持一致，供传输层与解析层共用）。 */
internal object PiliHttpConstants {
    const val browserUserAgent: String =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    const val referer: String = "https://www.bilibili.com/"
    const val acceptJson: String = "application/json"
}
