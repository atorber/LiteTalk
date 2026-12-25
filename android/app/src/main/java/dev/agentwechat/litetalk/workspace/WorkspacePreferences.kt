package dev.agentwechat.litetalk.workspace

import android.content.Context
import org.json.JSONObject

/**
 * 「消息」标签的本地偏好：分类筛选选择 + 已确认的会话置顶/免打扰快照。
 *
 * 沿用本应用已有的键值存储机制（`settings/AppPreferences.kt:29` 的
 * `getSharedPreferences("app_preferences_v1", MODE_PRIVATE)`），只写自己的键前缀
 * （`workspace_`），不改动 settings/ 里的任何文件。
 *
 * 为什么需要它：`storage/MessageStore.kt` 只持久化会话、游标、草稿与 outbox，没有通用键值表；
 * 而置顶/免打扰必须跨进程重启保留，筛选选择也要记住。两类数据都很小（每条偏好约 150 字节，
 * 上限是会话条数），SharedPreferences 足够。
 *
 * 只持久化**已确认**的状态：在途的乐观预览（[ThreadPreferenceEntry.pending]）不落盘，
 * 进程被杀后不会留下「图标在但服务端没生效」的假状态。
 */
internal class WorkspacePreferences(context: Context, account: String) {
    private val store = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val scope = accountKey(account)

    fun readFilter(): Set<ConversationCategory> = decodeCategories(store.getString("$scope.filter", null))

    fun writeFilter(selected: Set<ConversationCategory>) {
        store.edit().putString("$scope.filter", encodeCategories(selected)).apply()
    }

    /** 读回已确认的偏好；版本号不合法的条目直接丢弃（与网络解析同一套规则）。 */
    fun readPreferences(): Map<String, ThreadPreferenceEntry> {
        val raw = store.getString("$scope.preferences", null) ?: return emptyMap()
        return runCatching {
            val root = JSONObject(raw)
            val result = LinkedHashMap<String, ThreadPreferenceEntry>()
            for (thread in root.keys()) {
                val item = root.optJSONObject(thread) ?: continue
                val version = item.optString("version")
                if (thread.isEmpty() || !VERSION_PATTERN.matches(version)) continue
                result[thread] = ThreadPreferenceEntry(
                    version = version,
                    pinned = item.booleanOrNull("pinned"),
                    muted = item.booleanOrNull("muted"),
                    groupFolded = item.booleanOrNull("groupFolded"),
                    canPin = item.optBoolean("canPin", true),
                    canMute = item.optBoolean("canMute", true),
                )
            }
            result
        }.getOrDefault(emptyMap())
    }

    /** 只写已确认的条目；在途预览与未知状态的会话都不写。 */
    fun writePreferences(entries: Map<String, ThreadPreferenceEntry>) {
        val root = JSONObject()
        for ((thread, entry) in entries) {
            val version = entry.version ?: continue
            if (entry.pending != null) continue
            root.put(thread, JSONObject()
                .put("version", version)
                .put("pinned", entry.pinned)
                .put("muted", entry.muted)
                .put("groupFolded", entry.groupFolded)
                .put("canPin", entry.canPin)
                .put("canMute", entry.canMute))
        }
        store.edit().putString("$scope.preferences", root.toString()).apply()
    }

    fun readHiddenThreads(): Set<String> =
        store.getStringSet("$scope.hidden_threads", emptySet())?.toSet().orEmpty()

    fun writeHiddenThreads(threads: Set<String>) {
        store.edit().putStringSet("$scope.hidden_threads", threads.toSet()).apply()
    }

    fun readManualUnread(): Set<String> =
        store.getStringSet("$scope.manual_unread", emptySet())?.toSet().orEmpty()

    fun writeManualUnread(threads: Set<String>) {
        store.edit().putStringSet("$scope.manual_unread", threads.toSet()).apply()
    }

    fun readContactCursor(): String =
        store.getString("$scope.contact_cursor", "").orEmpty()

    fun writeContactCursor(cursor: String) {
        store.edit().putString("$scope.contact_cursor", cursor).apply()
    }

    private companion object {
        const val FILE = "app_preferences_v1"

        /**
         * 账号 id 直接进键名会撞上 SharedPreferences 的键长度与字符限制，
         * 这里保留可读前缀并追加稳定哈希，避免不同账号互相覆盖。
         */
        fun accountKey(account: String): String {
            val readable = account.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }.take(48)
            val digest = account.hashCode().toUInt().toString(16)
            return "workspace_$readable-$digest"
        }
    }
}

private fun JSONObject.booleanOrNull(key: String): Boolean? = when (val value = opt(key)) {
    is Boolean -> value
    else -> null
}
