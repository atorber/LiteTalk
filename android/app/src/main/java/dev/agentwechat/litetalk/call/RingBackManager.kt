package dev.agentwechat.litetalk.call

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** `cat1_ext.rs` 的 RingBackItem（camelCase）中来电播放所需的字段。startTs/endTs 单位为秒（与 iOS 一致）。 */
internal data class RingBackItem(
    val ringId: String,
    val audioUrl: String,
    val friendUsername: String? = null,
    val startTs: Int = 0,
    val endTs: Int = 0,
    val isInvalid: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ringId", ringId)
        .put("audioUrl", audioUrl)
        .put("startTs", startTs)
        .put("endTs", endTs)
        .put("isInvalid", isInvalid)
        .apply { if (!friendUsername.isNullOrBlank()) put("friendUsername", friendUsername) }

    companion object {
        fun fromJson(obj: JSONObject?): RingBackItem? {
            obj ?: return null
            val url = obj.optString("audioUrl")
            if (!(url.startsWith("https://") || url.startsWith("http://"))) return null
            return RingBackItem(
                ringId = obj.optString("ringId"),
                audioUrl = url,
                friendUsername = obj.optString("friendUsername").takeIf { it.isNotBlank() },
                startTs = obj.optInt("startTs", 0).coerceAtLeast(0),
                endTs = obj.optInt("endTs", 0).coerceAtLeast(0),
                isInvalid = obj.optBoolean("isInvalid", false),
            )
        }

        /** 拆 `{"kind":"mobileFeature","mobileFeature":{"ringBack":{items,hasMore,nextSeq}}}` 信封。 */
        fun ringBackObject(reply: JSONObject?): JSONObject? {
            reply ?: return null
            if (reply.optString("kind") != "mobileFeature") return null
            return reply.optJSONObject("mobileFeature")?.optJSONObject("ringBack")
        }

        fun parseItems(ringBack: JSONObject): List<RingBackItem> {
            val items: JSONArray = ringBack.optJSONArray("items") ?: return emptyList()
            return buildList {
                for (i in 0 until items.length()) fromJson(items.optJSONObject(i))?.let(this::add)
            }
        }
    }
}

/**
 * 按账号持久化的彩铃缓存 + 好友专属彩铃匹配 + 来电区间循环播放
 * （对齐 iOS `WorkspaceNotifications.swift` 的 `PersistedRingBackCache` / `scheduleRingBackCacheRefresh`）。
 * 无可用彩铃或远端音频失败时回退系统默认来电铃声。
 */
internal class RingBackManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val accountId: String,
    private val featureCall: suspend (JSONObject) -> JSONObject,
) {
    private val prefs by lazy {
        context.getSharedPreferences("litetalk_ringback_cache", Context.MODE_PRIVATE)
    }

    private var cacheLoaded = false
    private var myRingBack: RingBackItem? = null
    private val friendRingBacks = mutableMapOf<String, RingBackItem>()

    private var mediaPlayer: MediaPlayer? = null
    private var loopJob: Job? = null
    private var fallbackRingtone: Ringtone? = null
    private var refreshJob: Job? = null

    private fun cacheKey(): String = "ringback.v1.${accountId.ifBlank { "default" }}"

    @Synchronized
    fun loadCacheIfNeeded() {
        if (cacheLoaded) return
        cacheLoaded = true
        val obj = prefs.getString(cacheKey(), null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        myRingBack = RingBackItem.fromJson(obj.optJSONObject("my"))
        friendRingBacks.clear()
        val friends = obj.optJSONObject("friends") ?: return
        friends.keys().forEach { key ->
            RingBackItem.fromJson(friends.optJSONObject(key))?.let { friendRingBacks[key.trim().lowercase()] = it }
        }
    }

    @Synchronized
    private fun persistCache() {
        val friends = JSONObject()
        friendRingBacks.forEach { (k, v) -> friends.put(k, v.toJson()) }
        val root = JSONObject().put("friends", friends)
        myRingBack?.let { root.put("my", it.toJson()) }
        prefs.edit().putString(cacheKey(), root.toString()).apply()
    }

    /** 单聊优先好友专属彩铃，其次自己的彩铃；群聊只用自己的彩铃。 */
    @Synchronized
    fun resolveIncoming(caller: String, isGroup: Boolean): Pair<RingBackItem, Boolean>? {
        loadCacheIfNeeded()
        if (!isGroup) {
            val key = caller.trim().lowercase()
            friendRingBacks[key]?.takeIf { key.isNotEmpty() && !it.isInvalid }?.let { return it to true }
        }
        return myRingBack?.takeIf { !it.isInvalid }?.let { it to false }
    }

    private suspend fun ringBackAction(params: JSONObject): JSONObject? = runCatching {
        featureCall(
            JSONObject()
                .put("action", "mobile_feature")
                .put("feature", "ringback_action")
                .put("params", params),
        )
    }.getOrNull()?.let(RingBackItem::ringBackObject)

    /** `op=my` + 最多 4 页 `op=friends`（`cli_min_seq` 翻页），与 iOS 相同的 1.2s 延迟。 */
    fun scheduleCacheRefresh() {
        loadCacheIfNeeded()
        refreshJob?.cancel()
        refreshJob = scope.launch {
            delay(1_200L)
            val mine = ringBackAction(JSONObject().put("op", "my"))
            val allFriends = mutableListOf<RingBackItem>()
            var nextSeq = 0L
            for (page in 0 until 4) {
                val params = JSONObject().put("op", "friends")
                if (page > 0 && nextSeq > 0L) params.put("cli_min_seq", nextSeq)
                val rb = ringBackAction(params) ?: break
                val items = RingBackItem.parseItems(rb)
                allFriends += items
                val seq = rb.optLong("nextSeq", 0L)
                if (!rb.optBoolean("hasMore", false) || seq <= 0L || items.isEmpty()) break
                nextSeq = seq
            }
            synchronized(this@RingBackManager) {
                if (mine != null) myRingBack = RingBackItem.parseItems(mine).firstOrNull()
                if (allFriends.isNotEmpty()) {
                    friendRingBacks.clear()
                    allFriends.forEach { item ->
                        item.friendUsername?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                            ?.let { friendRingBacks[it] = item }
                    }
                }
                persistCache()
            }
        }
    }

    fun startIncomingRinging(caller: String, isGroup: Boolean) {
        stopRinging()
        val matched = resolveIncoming(caller, isGroup)?.first
        if (matched == null || !playRemoteInterval(matched)) playSystemRingtone()
    }

    fun stopRinging() {
        loopJob?.cancel()
        loopJob = null
        mediaPlayer?.let { mp ->
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }
        mediaPlayer = null
        runCatching { fallbackRingtone?.stop() }
        fallbackRingtone = null
    }

    fun close() {
        refreshJob?.cancel()
        refreshJob = null
        stopRinging()
    }

    private fun ringAttributes(content: Int): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(content)
        .build()

    private fun playRemoteInterval(item: RingBackItem): Boolean = runCatching {
        val startMs = item.startTs * 1000
        val endMs = if (item.endTs > item.startTs) item.endTs * 1000 else 0
        val player = MediaPlayer()
        mediaPlayer = player
        player.setAudioAttributes(ringAttributes(AudioAttributes.CONTENT_TYPE_MUSIC))
        player.setDataSource(item.audioUrl)
        player.isLooping = endMs == 0
        player.setOnPreparedListener { mp ->
            if (mediaPlayer !== mp) return@setOnPreparedListener
            if (startMs > 0) mp.seekTo(startMs)
            mp.start()
            if (endMs > 0) {
                loopJob?.cancel()
                loopJob = scope.launch {
                    while (isActive && mediaPlayer === mp) {
                        delay(250L)
                        val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                        if (pos >= endMs) runCatching { mp.seekTo(startMs) }
                    }
                }
            }
        }
        player.setOnErrorListener { mp, _, _ ->
            if (mediaPlayer === mp) {
                stopRinging()
                playSystemRingtone()
            }
            true
        }
        player.prepareAsync()
        true
    }.getOrElse {
        stopRinging()
        false
    }

    private fun playSystemRingtone() {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
            val ringtone = RingtoneManager.getRingtone(context, uri) ?: return
            ringtone.audioAttributes = ringAttributes(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            ringtone.play()
            fallbackRingtone = ringtone
        }
    }
}
