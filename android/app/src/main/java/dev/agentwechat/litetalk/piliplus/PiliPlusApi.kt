package dev.agentwechat.litetalk.piliplus

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

internal data class BiliVideoItem(
    val bvid: String,
    val aid: Long,
    val cid: Long,
    val title: String,
    val author: String,
    val coverUrl: String,
    val durationSec: Int,
    val viewCount: Long,
    val danmakuCount: Long,
    val description: String = "",
)

internal data class BiliCommentItem(
    val id: Long,
    val author: String,
    val message: String,
    val likes: Int,
)

internal data class BiliDanmakuItem(
    val timeSec: Float,
    val text: String,
    val colorInt: Int,
)

internal data class BiliQrSession(
    val url: String,
    val qrKey: String,
)

internal data class BiliQrPollResult(
    val code: Int,
    val message: String,
    val cookies: String? = null,
)

internal data class BiliUserProfile(
    val isLoggedIn: Boolean,
    val mid: Long,
    val username: String,
    val level: Int,
    val coins: Double,
)

internal data class BiliDynamicItem(
    val id: String,
    val author: String,
    val timeLabel: String,
    val text: String,
    val bvid: String,
    val videoTitle: String,
)

internal data class BiliPmSessionItem(
    val talkerId: Long,
    val title: String,
    val lastPreview: String,
    val unreadCount: Int,
)

internal data class BiliSponsorSegment(
    val uuid: String,
    val category: String,
    val startSec: Float,
    val endSec: Float,
) {
    val label: String
        get() = when (category) {
            "sponsor" -> "赞助广告"
            "selfpromo" -> "无偿推广"
            "intro" -> "片头"
            "outro" -> "片尾"
            "interaction" -> "一键三连提醒"
            else -> "跳过片段"
        }
}

internal data class BiliArticleSummary(
    val cvId: Long,
    val title: String,
    val author: String,
    val summary: String,
    val views: Long,
    val likes: Long,
)

internal data class BiliArticleDetail(
    val cvId: Long,
    val title: String,
    val author: String,
    val publishTime: String,
    val paragraphs: List<String>,
    val webUrl: String,
)

internal data class BiliLiveDanmuHost(
    val host: String,
    val wssPort: Int,
    val token: String,
)

internal data class PiliSettingsSnapshot(
    val defaultQuality: Int,
    val danmakuEnabled: Boolean,
    val danmakuOpacity: Float,
    val danmakuFontScale: Float,
    val autoPlay: Boolean,
    val sponsorBlockEnabled: Boolean = true,
)

/**
 * Pure-Kotlin Bilibili Web API client with WBI signing, XML danmaku parsing,
 * QR login (`passport.bilibili.com`), and per-WeChat-account cookie persistence.
 */
internal class PiliPlusApi(
    context: Context,
    accountId: String,
) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        "piliplus_acct_${accountId.hashCode()}",
        Context.MODE_PRIVATE,
    )

    @Volatile private var wbiMixinKey: String? = null

    var cookieHeader: String
        get() = prefs.getString(KEY_COOKIE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_COOKIE, value).apply()
        }

    fun importCookieOrSessData(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        cookieHeader = if (trimmed.contains('=')) trimmed else "SESSDATA=$trimmed"
    }

    fun readSettings(): PiliSettingsSnapshot = PiliSettingsSnapshot(
        defaultQuality = prefs.getInt(KEY_DEFAULT_QUALITY, 64),
        danmakuEnabled = prefs.getBoolean(KEY_DANMAKU_ENABLED, true),
        danmakuOpacity = prefs.getFloat(KEY_DANMAKU_OPACITY, 0.88f).coerceIn(0.25f, 1.0f),
        danmakuFontScale = prefs.getFloat(KEY_DANMAKU_SCALE, 1.0f).coerceIn(0.75f, 1.4f),
        autoPlay = prefs.getBoolean(KEY_AUTO_PLAY, true),
        sponsorBlockEnabled = prefs.getBoolean(KEY_SPONSORBLOCK_ENABLED, true),
    )

    fun saveSettings(next: PiliSettingsSnapshot) {
        prefs.edit()
            .putInt(KEY_DEFAULT_QUALITY, next.defaultQuality)
            .putBoolean(KEY_DANMAKU_ENABLED, next.danmakuEnabled)
            .putFloat(KEY_DANMAKU_OPACITY, next.danmakuOpacity.coerceIn(0.25f, 1.0f))
            .putFloat(KEY_DANMAKU_SCALE, next.danmakuFontScale.coerceIn(0.75f, 1.4f))
            .putBoolean(KEY_AUTO_PLAY, next.autoPlay)
            .putBoolean(KEY_SPONSORBLOCK_ENABLED, next.sponsorBlockEnabled)
            .apply()
    }

    fun clearSession() {
        prefs.edit().remove(KEY_COOKIE).apply()
    }

    /** 播放器 / 弹幕设置（手势、倍速、弹幕过滤、省流等），整合到本地偏好存储。 */
    fun readPlayerSettings(): PiliPlayerSettings =
        PiliSettingsCodec.fromMap(prefs.all.mapValues { it.value.toString() })

    fun savePlayerSettings(settings: PiliPlayerSettings) {
        val editor = prefs.edit()
        for ((key, value) in PiliSettingsCodec.toMap(settings)) {
            editor.putString(key, value)
        }
        editor.apply()
    }

    suspend fun fetchPopular(page: Int = 1): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val json = getJson("https://api.bilibili.com/x/web-interface/popular?pn=$page&ps=20")
        val list = json.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
        parseVideoArray(list)
    }

    suspend fun fetchRecommend(): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val signed = signWbiParams(mapOf("fresh_type" to "4", "ps" to "20", "version" to "1"))
        val url = "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd?$signed"
        val json = runCatching { getJson(url) }.getOrNull()
        val items = json?.optJSONObject("data")?.optJSONArray("item")
        if (items != null && items.length() > 0) {
            return@withContext parseVideoArray(items)
        }
        fetchPopular(1)
    }

    suspend fun fetchBangumiTimeline(): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val json = getJson("https://api.bilibili.com/pgc/web/rank/list?day=3&season_type=1")
        val list = json.optJSONObject("result")?.optJSONArray("list")
            ?: json.optJSONObject("data")?.optJSONArray("list")
            ?: return@withContext emptyList()
        buildList {
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val title = obj.optString("title")
                if (title.isBlank()) continue
                val stat = obj.optJSONObject("stat")
                add(
                    BiliVideoItem(
                        bvid = obj.optString("bvid"),
                        aid = obj.optLong("aid", 0L),
                        cid = obj.optLong("cid", 0L),
                        title = title,
                        author = obj.optString("new_ep_index_show")
                            .ifBlank { obj.optJSONObject("new_ep")?.optString("index_show").orEmpty() }
                            .ifBlank { "番剧" },
                        coverUrl = obj.optString("cover"),
                        durationSec = 0,
                        viewCount = stat?.optLong("view", 0L) ?: 0L,
                        danmakuCount = stat?.optLong("danmaku", 0L) ?: 0L,
                        description = obj.optString("badge"),
                    ),
                )
            }
        }
    }

    suspend fun fetchLiveRecommend(): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val json = getJson("https://api.live.bilibili.com/xlive/web-interface/v1/second/getListByArea?platform=web&sort=online&page_size=20&page=1")
        val list = json.optJSONObject("data")?.optJSONArray("list") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val roomId = obj.optLong("roomid", 0L)
                add(
                    BiliVideoItem(
                        bvid = "live_$roomId",
                        aid = roomId,
                        cid = roomId,
                        title = obj.optString("title").ifBlank { "直播间 $roomId" },
                        author = obj.optString("uname"),
                        coverUrl = obj.optString("cover"),
                        durationSec = 0,
                        viewCount = obj.optLong("online", 0L),
                        danmakuCount = 0L,
                        description = obj.optString("area_name"),
                    ),
                )
            }
        }
    }

    suspend fun searchVideos(keyword: String): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val json = getJson("https://api.bilibili.com/x/web-interface/search/type?search_type=video&keyword=$encoded&page=1")
        val result = json.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until result.length()) {
                val obj = result.optJSONObject(i) ?: continue
                val bvid = obj.optString("bvid")
                if (bvid.isBlank()) continue
                add(
                    BiliVideoItem(
                        bvid = bvid,
                        aid = obj.optLong("aid", 0L),
                        cid = 0L,
                        title = stripHtmlTags(obj.optString("title")),
                        author = obj.optString("author"),
                        coverUrl = normalizeCoverUrl(obj.optString("pic")),
                        durationSec = parseDurationText(obj.optString("duration")),
                        viewCount = obj.optLong("play", 0L),
                        danmakuCount = obj.optLong("video_review", 0L),
                        description = obj.optString("description"),
                    ),
                )
            }
        }
    }

    /** 直播间搜索（返回 bvid=`live_<roomid>` 的条目，供既有路由直接打开直播间）。 */
    suspend fun searchLiveRooms(keyword: String): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val json = getJson("https://api.bilibili.com/x/web-interface/search/type?search_type=live_room&keyword=$encoded&page=1")
        val result = json.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until result.length()) {
                val obj = result.optJSONObject(i) ?: continue
                val roomId = obj.optLong("roomid", 0L)
                if (roomId <= 0L) continue
                add(
                    BiliVideoItem(
                        bvid = "live_$roomId",
                        aid = roomId,
                        cid = roomId,
                        title = stripHtmlTags(obj.optString("title")).ifBlank { "直播间 $roomId" },
                        author = obj.optString("uname"),
                        coverUrl = normalizeCoverUrl(obj.optString("cover")),
                        durationSec = 0,
                        viewCount = obj.optLong("online", 0L),
                        danmakuCount = 0L,
                        description = obj.optString("cate_name"),
                    ),
                )
            }
        }
    }

    /** 番剧 / PGC 搜索（返回 bvid=`pgc_<season_id>` 的条目，点击落到网页播放）。 */
    suspend fun searchBangumi(keyword: String): List<BiliVideoItem> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val json = getJson("https://api.bilibili.com/x/web-interface/search/type?search_type=media_bangumi&keyword=$encoded&page=1")
        val result = json.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until result.length()) {
                val obj = result.optJSONObject(i) ?: continue
                val seasonId = obj.optLong("season_id", 0L)
                if (seasonId <= 0L) continue
                add(
                    BiliVideoItem(
                        bvid = "pgc_$seasonId",
                        aid = seasonId,
                        cid = seasonId,
                        title = stripHtmlTags(obj.optString("title")),
                        author = obj.optString("season_type_name"),
                        coverUrl = normalizeCoverUrl(obj.optString("cover")),
                        durationSec = 0,
                        viewCount = 0L,
                        danmakuCount = 0L,
                        description = obj.optString("index_show"),
                    ),
                )
            }
        }
    }

    /** 专栏搜索。 */
    suspend fun searchArticles(keyword: String): List<BiliArticleSummary> = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val json = getJson("https://api.bilibili.com/x/web-interface/search/type?search_type=article&keyword=$encoded&page=1")
        val result = json.optJSONObject("data")?.optJSONArray("result") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until result.length()) {
                val obj = result.optJSONObject(i) ?: continue
                val cvId = obj.optLong("id", 0L)
                if (cvId <= 0L) continue
                add(
                    BiliArticleSummary(
                        cvId = cvId,
                        title = stripHtmlTags(obj.optString("title")),
                        author = obj.optString("author"),
                        summary = stripHtmlTags(obj.optString("desc")),
                        views = obj.optLong("view", 0L),
                        likes = obj.optLong("like", 0L),
                    ),
                )
            }
        }
    }

    suspend fun fetchVideoDetail(bvid: String): BiliVideoItem? = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || bvid.startsWith("live_")) return@withContext null
        val json = getJson("https://api.bilibili.com/x/web-interface/view?bvid=$bvid")
        val data = json.optJSONObject("data") ?: return@withContext null
        val owner = data.optJSONObject("owner")
        val stat = data.optJSONObject("stat")
        BiliVideoItem(
            bvid = data.optString("bvid", bvid),
            aid = data.optLong("aid", 0L),
            cid = data.optLong("cid", 0L),
            title = data.optString("title"),
            author = owner?.optString("name").orEmpty(),
            coverUrl = normalizeCoverUrl(data.optString("pic")),
            durationSec = data.optInt("duration", 0),
            viewCount = stat?.optLong("view", 0L) ?: 0L,
            danmakuCount = stat?.optLong("danmaku", 0L) ?: 0L,
            description = data.optString("desc"),
        )
    }

    suspend fun fetchPlayableMp4Url(bvid: String, cid: Long, qnOverride: Int? = null): String? = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext null
        val qn = (qnOverride?.takeIf { it > 0 } ?: readSettings().defaultQuality).toString()
        val signed = signWbiParams(
            mapOf(
                "bvid" to bvid,
                "cid" to cid.toString(),
                "qn" to qn,
                "fnval" to "1",
                "platform" to "html5",
            ),
        )
        val json = getJson("https://api.bilibili.com/x/player/wbi/playurl?$signed")
        val durl = json.optJSONObject("data")?.optJSONArray("durl")
        if (durl != null && durl.length() > 0) {
            return@withContext durl.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() }
        }
        null
    }

    /** 供 Media3 播放的请求头（Referer / UA / Cookie）。 */
    fun playHeaders(): Map<String, String> = buildMap {
        put("Referer", "https://www.bilibili.com/")
        put("User-Agent", USER_AGENT)
        val cookie = cookieHeader
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    /** DASH + durl 播放信息（fnval=17），供 Media3 选流；取不到返回 null。 */
    suspend fun fetchPlayUrlInfo(bvid: String, cid: Long, qn: Int = 64): PiliPlayUrlInfo? = withContext(Dispatchers.IO) {
        if (bvid.isBlank() || cid <= 0L) return@withContext null
        val query = mapOf(
            "bvid" to bvid,
            "cid" to cid.toString(),
            "qn" to qn.toString(),
            "fnval" to "17",
            "fnver" to "0",
            "fourk" to "1",
        )
        val signed = signWbiParams(query)
        val primary = runCatching { getJson("https://api.bilibili.com/x/player/wbi/playurl?$signed") }.getOrNull()
        primary?.optJSONObject("data")?.let { data ->
            PiliPlayUrl.parse(data, qn)?.let { return@withContext it }
        }
        val fbUrl = "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=$qn&fnval=17&fnver=0&fourk=1&platform=html5&high_quality=1"
        val fallback = runCatching { getJson(fbUrl) }.getOrNull()
        fallback?.optJSONObject("data")?.let { PiliPlayUrl.parse(it, qn) }
    }

    suspend fun fetchDynamicFeed(): List<BiliDynamicItem> = withContext(Dispatchers.IO) {
        val json = getJson("https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/all?type=all&page=1")
        val items = json.optJSONObject("data")?.optJSONArray("items") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val modules = obj.optJSONObject("modules") ?: continue
                val authorObj = modules.optJSONObject("module_author")
                val dynObj = modules.optJSONObject("module_dynamic")
                val descText = dynObj?.optJSONObject("desc")?.optString("text").orEmpty()
                val archive = dynObj?.optJSONObject("major")?.optJSONObject("archive")
                val bvid = archive?.optString("bvid").orEmpty()
                val videoTitle = archive?.optString("title").orEmpty()
                val author = authorObj?.optString("name").orEmpty().ifBlank { "UP 主" }
                val timeLabel = authorObj?.optString("pub_time").orEmpty()
                if (descText.isBlank() && videoTitle.isBlank()) continue
                add(
                    BiliDynamicItem(
                        id = obj.optString("id_str", i.toString()),
                        author = author,
                        timeLabel = timeLabel,
                        text = descText,
                        bvid = bvid,
                        videoTitle = videoTitle,
                    ),
                )
            }
        }
    }

    suspend fun fetchPrivateMessages(): List<BiliPmSessionItem> = withContext(Dispatchers.IO) {
        val json = getJson(
            "https://api.vc.bilibili.com/session_svr/v1/session_svr/get_sessions?session_type=1&group_fold=1&unfollow_fold=0&sort_rule=2",
        )
        val list = json.optJSONObject("data")?.optJSONArray("session_list") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val talkerId = obj.optLong("talker_id", 0L)
                val unread = obj.optInt("unread_count", 0)
                val lastMsg = obj.optJSONObject("last_msg")
                val rawContent = lastMsg?.optString("content").orEmpty()
                val preview = runCatching {
                    val c = JSONObject(rawContent)
                    c.optString("content").ifBlank { c.optString("title") }.ifBlank { rawContent }
                }.getOrDefault(rawContent).ifBlank { "[私信消息]" }
                val accountInfo = obj.optJSONObject("account_info")
                val title = accountInfo?.optString("name").orEmpty().ifBlank { "用户 $talkerId" }
                add(
                    BiliPmSessionItem(
                        talkerId = talkerId,
                        title = title,
                        lastPreview = preview,
                        unreadCount = unread,
                    ),
                )
            }
        }
    }

    suspend fun fetchDanmaku(
        cid: Long,
        aid: Long = 0L,
        durationSec: Int = 0,
    ): List<BiliDanmakuItem> = withContext(Dispatchers.IO) {
        if (cid <= 0L) return@withContext emptyList()
        val protoItems = runCatching {
            PiliProtobufDanmaku.fetchSegmentedDanmaku(
                cid = cid,
                aid = aid,
                durationSec = durationSec,
                cookieHeader = cookieHeader,
                userAgent = USER_AGENT,
            )
        }.getOrDefault(emptyList())
        if (protoItems.isNotEmpty()) return@withContext protoItems

        val conn = openConnection("https://comment.bilibili.com/$cid.xml")
        try {
            val rawStream = conn.inputStream
            val text = if (conn.contentEncoding?.contains("deflate", ignoreCase = true) == true) {
                InflaterInputStream(rawStream, Inflater(true)).bufferedReader(Charsets.UTF_8).readText()
            } else {
                rawStream.bufferedReader(Charsets.UTF_8).readText()
            }
            parseDanmakuXml(text)
        } catch (_: Throwable) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    suspend fun fetchComments(aid: Long): List<BiliCommentItem> = withContext(Dispatchers.IO) {
        if (aid <= 0L) return@withContext emptyList()
        val json = getJson("https://api.bilibili.com/x/v2/reply?type=1&oid=$aid&sort=2&pn=1&ps=20")
        val replies = json.optJSONObject("data")?.optJSONArray("replies") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until replies.length()) {
                val obj = replies.optJSONObject(i) ?: continue
                val member = obj.optJSONObject("member")
                val content = obj.optJSONObject("content")
                add(
                    BiliCommentItem(
                        id = obj.optLong("rpid", i.toLong()),
                        author = member?.optString("uname").orEmpty().ifBlank { "观众" },
                        message = content?.optString("message").orEmpty(),
                        likes = obj.optInt("like", 0),
                    ),
                )
            }
        }
    }

    suspend fun fetchUserProfile(): BiliUserProfile = withContext(Dispatchers.IO) {
        val json = getJson("https://api.bilibili.com/x/web-interface/nav")
        val data = json.optJSONObject("data")
        val isLogin = data?.optBoolean("isLogin", false) ?: false
        BiliUserProfile(
            isLoggedIn = isLogin,
            mid = data?.optLong("mid", 0L) ?: 0L,
            username = data?.optString("uname").orEmpty(),
            level = data?.optJSONObject("level_info")?.optInt("current_level", 0) ?: 0,
            coins = data?.optDouble("money", 0.0) ?: 0.0,
        )
    }

    suspend fun generateQrLogin(): BiliQrSession? = withContext(Dispatchers.IO) {
        val json = getJson("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
        val data = json.optJSONObject("data") ?: return@withContext null
        val url = data.optString("url")
        val key = data.optString("qrcode_key")
        if (url.isBlank() || key.isBlank()) null else BiliQrSession(url = url, qrKey = key)
    }

    suspend fun pollQrLogin(qrKey: String): BiliQrPollResult = withContext(Dispatchers.IO) {
        val conn = openConnection("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=$qrKey")
        try {
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val json = JSONObject(body)
            val data = json.optJSONObject("data")
            val code = data?.optInt("code", -1) ?: -1
            val msg = data?.optString("message").orEmpty()
            var extractedCookies: String? = null
            if (code == 0) {
                val setCookies = conn.headerFields["Set-Cookie"].orEmpty()
                if (setCookies.isNotEmpty()) {
                    extractedCookies = setCookies.mapNotNull { raw ->
                        raw.substringBefore(';').trim().takeIf { it.contains('=') }
                    }.joinToString("; ")
                    if (extractedCookies.isNotBlank()) {
                        cookieHeader = extractedCookies
                    }
                }
            }
            BiliQrPollResult(code = code, message = msg, cookies = extractedCookies)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Fetches community-curated SponsorBlock (BilibiliSponsorBlock `bsbsb.top`)
     * skip segments for a given BV video ID.
     */
    suspend fun fetchSponsorSegments(bvid: String): List<BiliSponsorSegment> = withContext(Dispatchers.IO) {
        if (bvid.isBlank()) return@withContext emptyList()
        val categories = URLEncoder.encode(
            "[\"sponsor\",\"selfpromo\",\"intro\",\"outro\",\"interaction\"]",
            "UTF-8",
        )
        val url = "https://bsbsb.top/api/skipSegments?videoID=${URLEncoder.encode(bvid, "UTF-8")}&categories=$categories"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "LiteTalk-PiliPlus/1.0")
        }
        try {
            if (conn.responseCode != 200) return@withContext emptyList()
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val arr = JSONArray(body)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val seg = obj.optJSONArray("segment") ?: continue
                    if (seg.length() < 2) continue
                    val start = seg.optDouble(0, -1.0).toFloat()
                    val end = seg.optDouble(1, -1.0).toFloat()
                    if (start < 0f || end <= start) continue
                    add(
                        BiliSponsorSegment(
                            uuid = obj.optString("UUID").ifBlank { "$bvid-$i" },
                            category = obj.optString("category", "sponsor"),
                            startSec = start,
                            endSec = end,
                        ),
                    )
                }
            }.sortedBy { it.startSec }
        } catch (_: Throwable) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    suspend fun fetchArticleList(): List<BiliArticleSummary> = withContext(Dispatchers.IO) {
        val json = getJson("https://api.bilibili.com/x/article/recommends?cid=0&pn=1&ps=20")
        val arr = json.optJSONArray("data") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val cvId = obj.optLong("id", 0L)
                val title = stripHtmlTags(obj.optString("title"))
                if (cvId <= 0L || title.isBlank()) continue
                val author = obj.optJSONObject("author")?.optString("name").orEmpty().ifBlank { "专栏作者" }
                val stats = obj.optJSONObject("stats")
                add(
                    BiliArticleSummary(
                        cvId = cvId,
                        title = title,
                        author = author,
                        summary = stripHtmlTags(obj.optString("summary")),
                        views = stats?.optLong("view", 0L) ?: 0L,
                        likes = stats?.optLong("like", 0L) ?: 0L,
                    ),
                )
            }
        }
    }

    suspend fun fetchArticleDetail(cvId: Long): BiliArticleDetail = withContext(Dispatchers.IO) {
        val webUrl = "https://www.bilibili.com/read/cv$cvId"
        val meta = runCatching { getJson("https://api.bilibili.com/x/article/viewinfo?id=$cvId") }.getOrNull()
        val data = meta?.optJSONObject("data")
        val title = stripHtmlTags(data?.optString("title").orEmpty()).ifBlank { "专栏 cv$cvId" }
        val author = data?.optString("author_name").orEmpty().ifBlank { "专栏作者" }

        val html = runCatching {
            val conn = openConnection(webUrl)
            try {
                if (conn.responseCode in 200..299) {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                } else {
                    ""
                }
            } finally {
                conn.disconnect()
            }
        }.getOrDefault("")

        val paragraphs = extractArticleParagraphs(html)
        BiliArticleDetail(
            cvId = cvId,
            title = title,
            author = author,
            publishTime = "cv$cvId",
            paragraphs = if (paragraphs.isNotEmpty()) paragraphs else listOf("该专栏包含动态渲染排版，可点击右上角在内置浏览器阅读全文。"),
            webUrl = webUrl,
        )
    }

    suspend fun fetchLiveDanmuInfo(roomId: Long): BiliLiveDanmuHost? = withContext(Dispatchers.IO) {
        if (roomId <= 0L) return@withContext null
        val json = getJson("https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?id=$roomId&type=0")
        val data = json.optJSONObject("data") ?: return@withContext null
        val token = data.optString("token")
        val hosts = data.optJSONArray("host_list")
        val first = hosts?.optJSONObject(0)
        val host = first?.optString("host").orEmpty().ifBlank { "broadcastlv.chat.bilibili.com" }
        val port = first?.optInt("wss_port", 443)?.takeIf { it > 0 } ?: 443
        BiliLiveDanmuHost(host = host, wssPort = port, token = token)
    }

    suspend fun fetchLivePlayUrl(roomId: Long): String? = withContext(Dispatchers.IO) {
        if (roomId <= 0L) return@withContext null
        val json = getJson(
            "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=$roomId&protocol=0,1&format=0,1,2&codec=0,1&qn=150",
        )
        val streams = json.optJSONObject("data")
            ?.optJSONObject("playurl_info")
            ?.optJSONObject("playurl")
            ?.optJSONArray("stream")
            ?: return@withContext null

        var fallbackUrl: String? = null
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val protoName = s.optString("protocol_name")
            val formats = s.optJSONArray("format") ?: continue
            for (j in 0 until formats.length()) {
                val fmt = formats.optJSONObject(j) ?: continue
                val codecs = fmt.optJSONArray("codec") ?: continue
                for (k in 0 until codecs.length()) {
                    val codec = codecs.optJSONObject(k) ?: continue
                    val baseUrl = codec.optString("base_url")
                    val urlInfos = codec.optJSONArray("url_info") ?: continue
                    val info = urlInfos.optJSONObject(0) ?: continue
                    val host = info.optString("host")
                    val extra = info.optString("extra")
                    if (host.isBlank() || baseUrl.isBlank()) continue
                    val full = normalizeCoverUrl("$host$baseUrl$extra")
                    if (protoName == "http_hls" || full.contains(".m3u8")) {
                        return@withContext full
                    }
                    if (fallbackUrl == null) fallbackUrl = full
                }
            }
        }
        fallbackUrl
    }

    private fun extractArticleParagraphs(html: String): List<String> {
        if (html.isBlank()) return emptyList()
        val bodySection = html.substringAfter("read-article-holder", missingDelimiterValue = html)
            .substringBefore("article-footer-box", missingDelimiterValue = html)
            .take(120_000)
        val regex = Regex("<(?:p|h[1-6]|li)[^>]*>(.*?)</(?:p|h[1-6]|li)>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return regex.findAll(bodySection)
            .map { match ->
                stripHtmlTags(match.groupValues[1])
                    .replace("&nbsp;", " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .trim()
            }
            .filter { it.length >= 2 }
            .take(120)
            .toList()
    }

    private fun parseVideoArray(arr: JSONArray): List<BiliVideoItem> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val bvid = obj.optString("bvid")
            val title = obj.optString("title")
            if (bvid.isBlank() || title.isBlank()) continue
            val owner = obj.optJSONObject("owner")
            val stat = obj.optJSONObject("stat")
            add(
                BiliVideoItem(
                    bvid = bvid,
                    aid = obj.optLong("aid", obj.optLong("id", 0L)),
                    cid = obj.optLong("cid", 0L),
                    title = title,
                    author = owner?.optString("name").orEmpty(),
                    coverUrl = normalizeCoverUrl(obj.optString("pic")),
                    durationSec = obj.optInt("duration", 0),
                    viewCount = stat?.optLong("view", 0L) ?: 0L,
                    danmakuCount = stat?.optLong("danmaku", 0L) ?: 0L,
                    description = obj.optString("desc"),
                ),
            )
        }
    }

    private fun parseDanmakuXml(xml: String): List<BiliDanmakuItem> {
        val out = mutableListOf<BiliDanmakuItem>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && out.size < 300) {
            if (event == XmlPullParser.START_TAG && parser.name == "d") {
                val pAttr = parser.getAttributeValue(null, "p").orEmpty()
                val parts = pAttr.split(',')
                val time = parts.getOrNull(0)?.toFloatOrNull() ?: 0f
                val color = parts.getOrNull(3)?.toIntOrNull() ?: 0xFFFFFF
                val text = runCatching { parser.nextText() }.getOrDefault("").trim()
                if (text.isNotEmpty()) {
                    out += BiliDanmakuItem(timeSec = time, text = text, colorInt = color)
                }
            }
            event = parser.next()
        }
        return out.sortedBy { it.timeSec }
    }

    private fun signWbiParams(params: Map<String, String>): String {
        val mixinKey = ensureWbiMixinKey()
        val sorted = TreeMap<String, String>(params)
        sorted["wts"] = (System.currentTimeMillis() / 1000L).toString()
        val query = sorted.entries.joinToString("&") { (k, v) ->
            val clean = v.filterNot { it in "!'()*" }
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(clean, "UTF-8")}"
        }
        if (mixinKey.isNullOrBlank()) return query
        val wRid = md5Hex(query + mixinKey)
        return "$query&w_rid=$wRid"
    }

    private fun ensureWbiMixinKey(): String? {
        wbiMixinKey?.let { return it }
        val nav = runCatching { getJson("https://api.bilibili.com/x/web-interface/nav") }.getOrNull()
        val wbi = nav?.optJSONObject("data")?.optJSONObject("wbi_img") ?: return null
        val imgKey = wbi.optString("img_url").substringAfterLast('/').substringBefore('.')
        val subKey = wbi.optString("sub_url").substringAfterLast('/').substringBefore('.')
        if (imgKey.isBlank() || subKey.isBlank()) return null
        val raw = imgKey + subKey
        val mixed = buildString {
            for (idx in WBI_MIXIN_KEY_ENC_TAB) {
                if (idx < raw.length) append(raw[idx])
            }
        }.take(32)
        wbiMixinKey = mixed
        return mixed
    }

    private fun getJson(urlStr: String): JSONObject {
        var currentUrl = urlStr
        var includeCookie = true
        var redirects = 0
        while (true) {
            val conn = openConnection(currentUrl, includeCookie)
            val responseCode: Int
            val body: String
            try {
                conn.instanceFollowRedirects = false
                responseCode = conn.responseCode
                if (responseCode in 300..399 && responseCode != 304) {
                    val location = conn.getHeaderField("Location")
                    val next = PiliSafeRedirect.next(
                        currentUrl = currentUrl,
                        location = location,
                        hopsRemaining = PiliSafeRedirect.MAX_REDIRECTS - redirects,
                    ) ?: return JSONObject()
                    includeCookie = includeCookie && PiliSafeRedirect.isSameOrigin(currentUrl, next)
                    currentUrl = next
                    redirects++
                    continue
                }
                val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
                body = stream?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            } finally {
                conn.disconnect()
            }
            return if (body.isBlank()) JSONObject() else JSONObject(body)
        }
    }

    private fun openConnection(urlStr: String, includeCookie: Boolean = true): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 12_000
        // Sensitive Cookie/Referer headers must not be auto-replayed across a
        // protocol downgrade; getJson follows only validated HTTPS redirects.
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Referer", "https://www.bilibili.com/")
        val cookie = cookieHeader
        if (includeCookie && cookie.isNotBlank()) {
            conn.setRequestProperty("Cookie", cookie)
        }
        return conn
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun stripHtmlTags(raw: String): String =
        raw.replace(Regex("<[^>]*>"), "").trim()

    private fun normalizeCoverUrl(raw: String): String = when {
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("http://") -> raw.replaceFirst("http://", "https://")
        else -> raw
    }

    private fun parseDurationText(raw: String): Int {
        val parts = raw.split(':').mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }

    companion object {
        private const val KEY_COOKIE = "bili_cookie"
        private const val KEY_DEFAULT_QUALITY = "pili_default_quality"
        private const val KEY_DANMAKU_ENABLED = "pili_danmaku_enabled"
        private const val KEY_DANMAKU_OPACITY = "pili_danmaku_opacity"
        private const val KEY_DANMAKU_SCALE = "pili_danmaku_scale"
        private const val KEY_AUTO_PLAY = "pili_auto_play"
        private const val KEY_SPONSORBLOCK_ENABLED = "pili_sponsorblock_enabled"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private val WBI_MIXIN_KEY_ENC_TAB = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
            37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
        )
    }
}

/**
 * Pure redirect policy for the legacy PiliPlus HTTP client:
 * - only HTTPS targets are followed (https→http downgrade is refused);
 * - host must be non-blank; relative locations resolve against the current URL;
 * - cross-origin redirects are allowed only over HTTPS and callers must drop
 *   session Cookie headers (see [isSameOrigin]).
 */
internal object PiliSafeRedirect {
    const val MAX_REDIRECTS = 4

    fun next(currentUrl: String, location: String?, hopsRemaining: Int): String? {
        if (hopsRemaining <= 0) return null
        val raw = location.orEmpty()
        if (raw.isEmpty() || raw.any { it.isISOControl() || it.isWhitespace() }) return null
        val resolved = runCatching { URL(URL(currentUrl), raw) }.getOrNull() ?: return null
        if (!resolved.protocol.equals("https", ignoreCase = true)) return null
        if (resolved.host.isNullOrBlank()) return null
        if (resolved.userInfo != null) return null
        return resolved.toString()
    }

    fun isSameOrigin(currentUrl: String, nextUrl: String): Boolean {
        val current = runCatching { URL(currentUrl) }.getOrNull() ?: return false
        val next = runCatching { URL(nextUrl) }.getOrNull() ?: return false
        fun effectivePort(url: URL): Int = if (url.port > 0) url.port else url.defaultPort
        return current.protocol.equals(next.protocol, ignoreCase = true) &&
            current.host.equals(next.host, ignoreCase = true) &&
            effectivePort(current) == effectivePort(next)
    }
}
