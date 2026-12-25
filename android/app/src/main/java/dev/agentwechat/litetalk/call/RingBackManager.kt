package dev.agentwechat.litetalk.call

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal data class RingBackItem(
    val id: String,
    val audioUrl: String,
    val friendUsername: String? = null,
    val startTs: Int = 0,
    val endTs: Int = 0,
    val isInvalid: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("audioUrl", audioUrl)
        .put("startTs", startTs)
        .put("endTs", endTs)
        .put("isInvalid", isInvalid)
        .apply {
            if (!friendUsername.isNullOrBlank()) put("friendUsername", friendUsername)
        }

    companion object {
        fun fromJson(obj: JSONObject?): RingBackItem? {
            obj ?: return null
            val url = obj.optString("audioUrl")
                .ifBlank { obj.optString("url") }
                .ifBlank { obj.optString("musicUrl") }
            if (url.isBlank()) return null
            return RingBackItem(
                id = obj.optString("id").ifBlank { obj.optString("ringId") },
                audioUrl = url,
                friendUsername = obj.optString("friendUsername")
                    .ifBlank { obj.optString("username") }
                    .takeIf { it.isNotBlank() },
                startTs = obj.optInt("startTs", 0).coerceAtLeast(0),
                endTs = obj.optInt("endTs", 0).coerceAtLeast(0),
                isInvalid = obj.optBoolean("isInvalid", false),
            )
        }
    }
}

/**
 * Manages persisted per-account RingBack (彩铃) cache, friend-exclusive ringtone matching,
 * and incoming/outgoing interval playback (aligned with iOS `WorkspaceNotifications.swift`).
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
        val raw = prefs.getString(cacheKey(), null) ?: return
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        myRingBack = RingBackItem.fromJson(obj.optJSONObject("my"))
        friendRingBacks.clear()
        val friendsObj = obj.optJSONObject("friends") ?: return
        friendsObj.keys().forEach { key ->
            val item = RingBackItem.fromJson(friendsObj.optJSONObject(key))
            if (item != null) {
                friendRingBacks[key.trim().lowercase()] = item
            }
        }
    }

    @Synchronized
    private fun persistCache() {
        val root = JSONObject()
        myRingBack?.let { root.put("my", it.toJson()) }
        val friendsObj = JSONObject()
        friendRingBacks.forEach { (k, v) -> friendsObj.put(k, v.toJson()) }
        root.put("friends", friendsObj)
        prefs.edit().putString(cacheKey(), root.toString()).apply()
    }

    @Synchronized
    fun resolveIncoming(caller: String, isGroup: Boolean): Pair<RingBackItem, Boolean>? {
        loadCacheIfNeeded()
        if (!isGroup && caller.isNotBlank()) {
            val exclusive = friendRingBacks[caller.trim().lowercase()]
            if (exclusive != null && !exclusive.isInvalid) {
                return exclusive to true
            }
        }
        val mine = myRingBack
        if (mine != null && !mine.isInvalid) {
            return mine to false
        }
        return null
    }

    fun scheduleCacheRefresh() {
        loadCacheIfNeeded()
        refreshJob?.cancel()
        refreshJob = scope.launch(Dispatchers.IO) {
            val myReply = runCatching {
                featureCall(
                    JSONObject()
                        .put("action", "ringback_action")
                        .put("op", "list_my")
                        .put("is_sender", false),
                )
            }.getOrNull()
            val friendsReply = runCatching {
                featureCall(
                    JSONObject()
                        .put("action", "ringback_action")
                        .put("op", "list_friends")
                        .put("is_sender", false),
                )
            }.getOrNull()

            val nextMy = extractItems(myReply).firstOrNull { !it.isInvalid }
            val nextFriends = extractItems(friendsReply).filter { !it.isInvalid && !it.friendUsername.isNullOrBlank() }
            if (nextMy != null || friendsReply != null) {
                synchronized(this@RingBackManager) {
                    if (myReply != null) myRingBack = nextMy
                    if (friendsReply != null) {
                        friendRingBacks.clear()
                        nextFriends.forEach { item ->
                            item.friendUsername?.trim()?.lowercase()?.let { key ->
                                friendRingBacks[key] = item
                            }
                        }
                    }
                    persistCache()
                }
            }
        }
    }

    fun startIncomingRinging(caller: String, isGroup: Boolean) {
        stopRinging()
        val matched = resolveIncoming(caller, isGroup)?.first
        if (matched != null && playRemoteInterval(matched)) {
            return
        }
        playSystemRingtone()
    }

    fun stopRinging() {
        loopJob?.cancel()
        loopJob = null
        runCatching {
            mediaPlayer?.stop()
        }
        runCatching {
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching {
            fallbackRingtone?.stop()
        }
        fallbackRingtone = null
    }

    fun close() {
        refreshJob?.cancel()
        refreshJob = null
        stopRinging()
    }

    private fun playRemoteInterval(item: RingBackItem): Boolean {
        return runCatching {
            val startMs = item.startTs * 1000
            val endMs = if (item.endTs > item.startTs) item.endTs * 1000 else 0
            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                setDataSource(item.audioUrl)
                isLooping = endMs <= 0
                setOnPreparedListener { mp ->
                    if (startMs > 0) {
                        mp.seekTo(startMs)
                    }
                    mp.start()
                    if (endMs > startMs) {
                        loopJob?.cancel()
                        loopJob = scope.launch(Dispatchers.Main) {
                            while (isActive && mediaPlayer === mp) {
                                delay(250L)
                                val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                                if (pos >= endMs) {
                                    runCatching { mp.seekTo(startMs) }
                                }
                            }
                        }
                    }
                }
                setOnErrorListener { _, _, _ ->
                    stopRinging()
                    playSystemRingtone()
                    true
                }
                prepareAsync()
            }
            mediaPlayer = player
            true
        }.getOrDefault(false)
    }

    private fun playSystemRingtone() {
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
            val ringtone = RingtoneManager.getRingtone(context, uri) ?: return
            ringtone.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone.play()
            fallbackRingtone = ringtone
        }
    }

    private fun extractItems(reply: JSONObject?): List<RingBackItem> {
        reply ?: return emptyList()
        val ringBack = reply.optJSONObject("ringBack") ?: reply.optJSONObject("ring_back") ?: reply
        val items: JSONArray = ringBack.optJSONArray("items")
            ?: reply.optJSONArray("items")
            ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                RingBackItem.fromJson(items.optJSONObject(i))?.let(this::add)
            }
        }
    }
}
