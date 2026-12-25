package dev.agentwechat.litetalk.moments

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Per-account Moments feed unread indicator & read-state sync
 * (aligned with iOS `MomentsFeedStore.feedReadThrough` / `hasUnreadFriendFeed`).
 */
internal object MomentsFeedReadState {
    private var loadedAccount: String = ""

    var feedReadThrough by mutableLongStateOf(0L)
        private set

    var latestFriendPostTime by mutableLongStateOf(0L)
        private set

    var latestFriendAuthor by mutableStateOf<String?>(null)
        private set

    val hasUnreadFriendFeed: Boolean
        get() = latestFriendPostTime > feedReadThrough

    private fun prefs(context: Context) =
        context.getSharedPreferences("litetalk_moments_read_state", Context.MODE_PRIVATE)

    private fun keyFor(account: String) = "xm.moments.feedReadThrough.${account.ifBlank { "default" }}"

    fun loadForAccount(context: Context, account: String) {
        if (loadedAccount == account) return
        loadedAccount = account
        feedReadThrough = if (account.isBlank()) {
            0L
        } else {
            prefs(context).getLong(keyFor(account), 0L).coerceAtLeast(0L)
        }
        latestFriendPostTime = 0L
        latestFriendAuthor = null
    }

    fun noteFriendFeedPost(account: String, createdAtSec: Long, author: String) {
        if (createdAtSec <= 0L || author == account) return
        if (createdAtSec > latestFriendPostTime) {
            latestFriendPostTime = createdAtSec
            latestFriendAuthor = author
        }
    }

    fun markFeedRead(context: Context, account: String, throughSec: Long) {
        loadForAccount(context, account)
        val safeThrough = throughSec.coerceAtLeast(0L)
        if (safeThrough <= feedReadThrough) return
        feedReadThrough = safeThrough
        if (account.isNotBlank()) {
            prefs(context).edit().putLong(keyFor(account), safeThrough).apply()
        }
    }

    fun reconcileRemoteFeedRead(context: Context, account: String, throughSec: Long?) {
        if (throughSec != null && throughSec > feedReadThrough) {
            markFeedRead(context, account, throughSec)
        }
    }
}
