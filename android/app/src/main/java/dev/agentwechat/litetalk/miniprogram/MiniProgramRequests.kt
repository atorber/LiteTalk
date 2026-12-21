package dev.agentwechat.litetalk.miniprogram

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/*
 * 小程序请求构造（纯逻辑：不 import android.* / androidx.*）。
 *
 * Rust 侧 `enum Request` 是 `#[serde(tag = "action", rename_all = "snake_case",
 * deny_unknown_fields)]`，所以这里发的是**顶层 action**（不是 mobile_feature 包装），
 * 且只写目标变体声明的键：`generation` / `account` 由宿主 featureCall 注入，
 * 调用方一律不带（见 workspace/InboxController.kt 的 bindFeatureRequest）。
 */

/** Rust `enum Request` 里的小程序动作名。 */
internal object MiniProgramAction {
    const val USAGE_LIST = "miniprogram_usage_list"
    const val SEARCH = "miniprogram_search"
    const val LAUNCH = "miniprogram_launch"
    const val LAUNCH_PROGRESS = "miniprogram_launch_progress"
    const val ASSET = "miniprogram_asset"
    const val BRIDGE = "miniprogram_bridge"
    const val ATTR_LOOKUP = "miniprogram_attr_lookup"
    const val ATTR_BATCH = "miniprogram_attr_batch"
    const val SEND_CARD = "send_mini_program_card"
}

/** `updateUsageRecord` 的 recordType：1 = 最近使用，2 = 星标。 */
internal object MiniProgramUsageRecordType {
    const val RECENT = 1
    const val STAR = 2
}

/** 小程序请求构造器。 */
internal object MiniProgramRequests {
    /** iOS 默认取 30 条历史；Rust 侧 `history_count.unwrap_or(20).clamp(1, 50)`。 */
    const val DEFAULT_HISTORY_COUNT = 30
    const val MIN_HISTORY_COUNT = 1
    const val MAX_HISTORY_COUNT = 50

    /** Rust 侧 attr_batch 会去重并截断到 24 条。 */
    const val ATTR_BATCH_LIMIT = 24

    /** Rust 只在 launch_id 非空且不超过 128 字符时登记进度。 */
    const val MAX_LAUNCH_ID_LENGTH = 128

    /** 每次启动生成一个新的 launch_id（同时用作进度轮询的凭据）。 */
    fun newLaunchId(): String = UUID.randomUUID().toString()

    /**
     * 我的 / 最近使用列表。
     *
     * @param historyCount 历史条数，夹到 1..50（Rust 侧同样会夹）。
     * @param cacheDir 可选的本地缓存目录；null / 空串不写键。
     */
    fun usageList(
        historyCount: Int = DEFAULT_HISTORY_COUNT,
        cacheDir: String? = null,
    ): JSONObject {
        val out = JSONObject()
            .put("action", MiniProgramAction.USAGE_LIST)
            .put("history_count", historyCount.coerceIn(MIN_HISTORY_COUNT, MAX_HISTORY_COUNT))
        cacheDir.mpPutText(out, "cache_dir")
        return out
    }

    /**
     * 在线搜索（分页）。
     *
     * @param query 关键词，构造前 trim；空串直接拒绝（Rust 侧空查询没有意义）。
     * @param offset 分页偏移，负数按 0。
     * @param searchId 上一页回执给的 search_id；首页传空串。
     * @param sessionId 本次搜索会话 ID（iOS 每次重置搜索换新 UUID）。
     */
    fun search(
        query: String,
        offset: Int = 0,
        searchId: String = "",
        sessionId: String = "",
        cacheDir: String? = null,
    ): JSONObject {
        val trimmed = query.trim()
        require(trimmed.isNotEmpty()) { "miniprogram_search 需要非空 query" }
        val out = JSONObject()
            .put("action", MiniProgramAction.SEARCH)
            .put("query", trimmed)
            .put("offset", offset.coerceAtLeast(0))
            .put("search_id", searchId)
            .put("session_id", sessionId)
        cacheDir.mpPutText(out, "cache_dir")
        return out
    }

    /**
     * 启动小程序。
     *
     * @param launchId 进度轮询凭据：非空且 ≤128 字符时 Rust 才登记进度。
     */
    fun launch(
        context: MiniProgramLaunchContext,
        launchId: String,
        cacheDir: String? = null,
    ): JSONObject {
        require(launchId.isNotEmpty() && launchId.length <= MAX_LAUNCH_ID_LENGTH) {
            "launch_id 需为 1..$MAX_LAUNCH_ID_LENGTH 字符"
        }
        val out = JSONObject()
            .put("action", MiniProgramAction.LAUNCH)
            .put("launch", context.toJson())
            .put("launch_id", launchId)
        cacheDir.mpPutText(out, "cache_dir")
        return out
    }

    /** 轮询启动进度。 */
    fun launchProgress(launchId: String): JSONObject = JSONObject()
        .put("action", MiniProgramAction.LAUNCH_PROGRESS)
        .put("launch_id", launchId)

    /**
     * 读取已启动会话里的资源（图标 / 页面 / publicLib）。
     *
     * 面板只负责构造请求与解析回执，实际下载与缓存由宿主的媒体通道完成。
     */
    fun asset(sessionId: String, path: String): JSONObject = JSONObject()
        .put("action", MiniProgramAction.ASSET)
        .put("session_id", sessionId)
        .put("path", path)

    /**
     * 调用小程序 JSBridge。
     *
     * @param params 可选参数对象；null 时不写 `params` 键（Rust 侧有默认值）。
     */
    fun bridge(sessionId: String, method: String, params: JSONObject? = null): JSONObject {
        val out = JSONObject()
            .put("action", MiniProgramAction.BRIDGE)
            .put("session_id", sessionId)
            .put("method", method)
        if (params != null) out.put("params", params)
        return out
    }

    /**
     * 目录动作：星标 / 取消星标 / 从最近使用移除。
     *
     * Rust 侧空 session_id 时只接受 `updateUsageRecord` 与 `clearCache`。
     */
    fun updateUsageRecord(
        username: String,
        versionType: Int,
        recordType: Int,
        isDelete: Boolean,
        sessionId: String = "",
    ): JSONObject {
        val params = JSONObject()
            .put("username", username)
            .put("versionType", versionType)
            .put("recordType", recordType)
            .put("isDelete", isDelete)
        return bridge(sessionId = sessionId, method = "updateUsageRecord", params = params)
    }

    /** 目录动作：清缓存。`all = true` 时清全部，否则按 appId 清。 */
    fun clearCache(appId: String? = null, all: Boolean = false, sessionId: String = ""): JSONObject {
        val params = JSONObject().put("all", all)
        appId.mpPutText(params, "appId")
        return bridge(sessionId = sessionId, method = "clearCache", params = params)
    }

    /**
     * 单个元数据查询。app_id 与 username 至少给一个，否则 Rust 侧直接 InvalidPage。
     */
    fun attrLookup(appId: String? = null, username: String? = null, cacheDir: String? = null): JSONObject {
        val trimmedAppId = appId?.trim()?.takeIf { it.isNotEmpty() }
        val trimmedUsername = username?.trim()?.takeIf { it.isNotEmpty() }
        require(trimmedAppId != null || trimmedUsername != null) { "attr_lookup 需要 app_id 或 username" }
        val out = JSONObject().put("action", MiniProgramAction.ATTR_LOOKUP)
        trimmedAppId.mpPutText(out, "app_id")
        trimmedUsername.mpPutText(out, "username")
        cacheDir.mpPutText(out, "cache_dir")
        return out
    }

    /**
     * 批量元数据查询。
     *
     * 丢弃 app_id / username 都为空的项，按 (app_id, username) 去重，并截断到
     * [ATTR_BATCH_LIMIT] 条，与 Rust 侧一致。
     */
    fun attrBatch(items: List<MiniProgramAttrBatchItem>, cacheDir: String? = null): JSONObject {
        val seen = LinkedHashSet<Pair<String, String>>()
        val array = JSONArray()
        for (item in items) {
            if (item.isEmpty) continue
            val appId = item.appId?.trim().orEmpty()
            val username = item.username?.trim().orEmpty()
            if (appId.isEmpty() && username.isEmpty()) continue
            if (!seen.add(appId to username)) continue
            if (array.length() >= ATTR_BATCH_LIMIT) break
            array.put(MiniProgramAttrBatchItem(appId.takeIf { it.isNotEmpty() }, username.takeIf { it.isNotEmpty() }).toJson())
        }
        val out = JSONObject()
            .put("action", MiniProgramAction.ATTR_BATCH)
            .put("items", array)
        cacheDir.mpPutText(out, "cache_dir")
        return out
    }

    /**
     * 发送到聊天的小程序卡片（仅请求构造器，界面未接线）。
     *
     * `generation` 与 `account` 由宿主注入：send_mini_program_card 在
     * ACTIONS_WITH_ACCOUNT 里，宿主会用当前账号覆盖调用方传的值。
     *
     * @param operation 幂等操作号（iOS 用请求 UUID 的小写字符串）。
     * @param recipient 接收会话。
     * @param confirmedRecipient 二次确认后的接收方。
     * @param clientId 客户端消息 ID。
     * @param createdAt 秒级时间戳。
     */
    fun sendCard(
        operation: String,
        recipient: String,
        confirmedRecipient: String,
        clientId: Int,
        createdAt: Int,
        card: MiniProgramCard,
    ): JSONObject = JSONObject()
        .put("action", MiniProgramAction.SEND_CARD)
        .put("operation", operation)
        .put("recipient", recipient)
        .put("confirmed_recipient", confirmedRecipient)
        .put("client_id", clientId)
        .put("created_at", createdAt)
        .put("card", card.toJson())
}

/**
 * `miniprogram_asset` 的路径约定（纯逻辑）。
 *
 * 启动回执的 `bootUrl` 形如 `wxapp://<app_id>/__boot__.html`，只用于运行时拦截，
 * 真正取资源要走 `miniprogram_asset(session_id, path)`；publicLib 走 `/__publiclib__/` 前缀
 * （与 iOS MiniProgramPublicLibStore.swift:30 一致）。
 */
internal object MiniProgramAssetPaths {
    const val BOOT_PAGE = "/__boot__.html"
    const val PUBLIC_LIB_PREFIX = "/__publiclib__/"

    /** 从 bootUrl 里取出资源路径；解析不到时回退到 [BOOT_PAGE]。 */
    fun bootPath(bootUrl: String): String {
        val schemeEnd = bootUrl.indexOf("://")
        if (schemeEnd < 0) return bootUrl.takeIf { it.startsWith("/") } ?: BOOT_PAGE
        val slash = bootUrl.indexOf('/', schemeEnd + 3)
        if (slash < 0) return BOOT_PAGE
        val path = bootUrl.substring(slash).substringBefore('?')
        return path.takeIf { it.isNotEmpty() } ?: BOOT_PAGE
    }

    /** publicLib 资源路径。 */
    fun publicLib(name: String): String = PUBLIC_LIB_PREFIX + name.trim().trimStart('/')

    /** 归一成以 `/` 开头的资源路径。 */
    fun normalize(path: String): String {
        val trimmed = path.trim()
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }
}
