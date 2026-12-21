package dev.agentwechat.litetalk.topstory

import android.content.Context

/**
 * 「看一看」的本地持久化：稍后看 + 我的在看。
 *
 * 用独立的 SharedPreferences 文件，不改 settings/ 里的既有键。账号以稳定哈希分桶
 * （照抄 workspace/WorkspacePreferences.kt 的 accountKey 做法），避免账号间串数据。
 */
internal class TopStoryLocalStore(context: Context, account: String) {
    private val store = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val scope = accountKey(account)

    fun loadWatchLater(): List<TopStoryItem> =
        TopStoryCodec.decodeItems(store.getString("$scope.watch_later", null))

    fun saveWatchLater(items: List<TopStoryItem>) {
        store.edit().putString("$scope.watch_later", TopStoryCodec.encodeItems(items)).apply()
    }

    fun loadMyWow(): List<TopStoryItem> =
        TopStoryCodec.decodeItems(store.getString("$scope.my_wow", null))

    fun saveMyWow(items: List<TopStoryItem>) {
        store.edit().putString("$scope.my_wow", TopStoryCodec.encodeItems(items)).apply()
    }

    private companion object {
        const val FILE = "topstory_preferences_v1"

        fun accountKey(account: String): String {
            val readable = account.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.take(48)
            val digest = account.hashCode().toUInt().toString(16)
            return "topstory_$readable-$digest"
        }
    }
}
