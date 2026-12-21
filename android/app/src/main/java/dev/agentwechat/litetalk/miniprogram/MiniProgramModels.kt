package dev.agentwechat.litetalk.miniprogram

import org.json.JSONArray
import org.json.JSONObject

/*
 * 小程序数据模型（纯逻辑：不 import android.* / androidx.*）。
 * 回执侧字段名与 Rust wechat-ext-miniprogram 的 camelCase serde 输出一一对应；
 * 请求侧字段名（Rust enum Request 是 snake_case）见 MiniProgramRequests.kt。
 */

/** 小程序场景码，与 Rust `wechat-ext-miniprogram/src/launch.rs` 的 `scene` 模块一致。 */
internal object MiniProgramScene {
    const val DISCOVERY_RECENT = 1001
    const val SINGLE_CHAT_CARD = 1007
    const val GROUP_CHAT_CARD = 1008
    const val QR_SCAN = 1011
    const val APP_SHARE = 1036
    const val GROUP_CARD_WITH_SHARE_TICKET = 1044
    const val MOMENTS_CARD = 1154
    const val MOMENTS_FEED = 1155

    /** iOS 搜索结果点击使用的场景码；Rust 侧 scene 只是 u32 透传，不校验取值。 */
    const val DISCOVERY_SEARCH = 1006
}

// ---- JSON 读取兜底：缺失 / JSON null / 类型不符都归一成默认值 ----

/** 取字符串字段：缺失、JSON null 都归一成空串；非字符串按 toString()。 */
internal fun JSONObject.mpText(key: String): String {
    if (!has(key) || isNull(key)) return ""
    val raw = opt(key) ?: return ""
    return if (raw is String) raw else raw.toString()
}

/** 取可选字符串：缺失、JSON null、空串都返回 null。 */
internal fun JSONObject.mpTextOrNull(key: String): String? = mpText(key).takeIf { it.isNotEmpty() }

/** 取整数字段（u32 语义，缺失按 [fallback]）。 */
internal fun JSONObject.mpInt(key: String, fallback: Int = 0): Int =
    if (!has(key) || isNull(key)) fallback else optLong(key, fallback.toLong()).toInt()

/** 取长整数字段（缺失按 [fallback]）。 */
internal fun JSONObject.mpLong(key: String, fallback: Long = 0L): Long =
    if (!has(key) || isNull(key)) fallback else optLong(key, fallback)

/** 取布尔字段（缺失按 [fallback]）。 */
internal fun JSONObject.mpBool(key: String, fallback: Boolean = false): Boolean =
    if (!has(key) || isNull(key)) fallback else optBoolean(key, fallback)

/** 取可选浮点字段：缺失、JSON null、NaN 都返回 null。 */
internal fun JSONObject.mpDoubleOrNull(key: String): Double? =
    if (!has(key) || isNull(key)) null else optDouble(key).takeIf { !it.isNaN() }

/** 取可选对象字段：缺失、JSON null、类型不符都返回 null。 */
internal fun JSONObject.mpObjectOrNull(key: String): JSONObject? =
    if (!has(key) || isNull(key)) null else optJSONObject(key)

/** 取可选数组字段：缺失、JSON null、类型不符都返回 null。 */
internal fun JSONObject.mpArrayOrNull(key: String): JSONArray? =
    if (!has(key) || isNull(key)) null else optJSONArray(key)

/** 数组元素逐个取字符串（缺失 / null 归一成空串）。 */
internal fun JSONArray.mpStrings(): List<String> = List(length()) { index ->
    if (isNull(index)) "" else opt(index)?.toString() ?: ""
}

/** 可选字符串写入请求：null / 空串不写键（Rust 侧 Option 字段缺省即可）。 */
internal fun String?.mpPutText(out: JSONObject, key: String) {
    if (!isNullOrEmpty()) out.put(key, this)
}

/**
 * 「我的 / 最近使用」列表条目，对应 Rust `WxaUsageRecordItem`（camelCase）。
 *
 * Rust 侧 username / appId / updateTime / versionType / appVersion / isStar 必填，
 * nickname / iconUrl 有默认值；解析时全部按默认值兜底，字段缺失不至于整条丢弃。
 */
internal data class MiniProgramUsageItem(
    val username: String = "",
    val appId: String = "",
    val updateTime: Long = 0L,
    val versionType: Int = 0,
    val appVersion: Int = 0,
    val isStar: Boolean = false,
    val nickname: String = "",
    val iconUrl: String = "",
) {
    /** 与 iOS 一致：username 非空时按 username 定位，否则按 appId。 */
    val id: String get() =
        if (username.isNotEmpty()) "username:$username:$versionType" else "appId:$appId:$versionType"

    /** 展示名：昵称 → AppID → 原始 ID。 */
    val displayName: String get() = nickname.ifEmpty { appId.ifEmpty { username } }

    /** 缺昵称 / 图标 / AppID 的条目需要走 attr_batch 回填。 */
    val needsMetadata: Boolean get() = nickname.isEmpty() || iconUrl.isEmpty() || appId.isEmpty()

    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramUsageItem? {
            if (raw == null) return null
            return MiniProgramUsageItem(
                username = raw.mpText("username"),
                appId = raw.mpText("appId"),
                updateTime = raw.mpLong("updateTime"),
                versionType = raw.mpInt("versionType"),
                appVersion = raw.mpInt("appVersion"),
                isStar = raw.mpBool("isStar"),
                nickname = raw.mpText("nickname"),
                iconUrl = raw.mpText("iconUrl"),
            )
        }

        fun listFromJson(array: JSONArray?): List<MiniProgramUsageItem> {
            if (array == null) return emptyList()
            return List(array.length()) { index -> array.optJSONObject(index) }
                .mapNotNull { fromJson(it) }
        }
    }
}

/**
 * 在线搜索结果条目，对应 Rust `MiniProgramSearchItem`（camelCase）。
 */
internal data class MiniProgramSearchItem(
    val appId: String = "",
    val username: String = "",
    val nickname: String = "",
    val iconUrl: String = "",
    val description: String = "",
    val pagePath: String = "",
    val category: String = "",
    val score: String = "",
    val appVersion: Int = 0,
    val sourceTag: String = "",
) {
    /** 与 iOS 一致：AppID → 原始 ID → 昵称+页面路径。 */
    val id: String get() = appId.ifEmpty { username.ifEmpty { "nickname:$pagePath" } }

    /** 展示名：昵称 → AppID → 原始 ID。 */
    val displayName: String get() = nickname.ifEmpty { appId.ifEmpty { username } }

    /** 角标：分类优先，其次来源标签。 */
    val badge: String get() = category.ifEmpty { sourceTag }

    /** 副标题：简介优先，其次 AppID。 */
    val subtitle: String get() = description.ifEmpty { appId }

    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramSearchItem? {
            if (raw == null) return null
            return MiniProgramSearchItem(
                appId = raw.mpText("appId"),
                username = raw.mpText("username"),
                nickname = raw.mpText("nickname"),
                iconUrl = raw.mpText("iconUrl"),
                description = raw.mpText("description"),
                pagePath = raw.mpText("pagePath"),
                category = raw.mpText("category"),
                score = raw.mpText("score"),
                appVersion = raw.mpInt("appVersion"),
                sourceTag = raw.mpText("sourceTag"),
            )
        }

        fun listFromJson(array: JSONArray?): List<MiniProgramSearchItem> {
            if (array == null) return emptyList()
            return List(array.length()) { index -> array.optJSONObject(index) }
                .mapNotNull { fromJson(it) }
        }
    }
}

/**
 * 小程序元数据，对应 Rust `MiniProgramMetadata`（camelCase）。
 *
 * modules / widgets / plugins 在 Rust 侧是嵌套结构体数组，这里只保留条数，
 * 面板不需要展开；requestDomains 保留字符串列表。
 */
internal data class MiniProgramMetadata(
    val appId: String = "",
    val username: String = "",
    val nickname: String = "",
    val iconUrl: String = "",
    val signature: String = "",
    val appVersion: Int = 0,
    val versionMd5: String = "",
    val withoutLibMd5: String = "",
    val hasSeparatedPlugins: Boolean = false,
    val moduleCount: Int = 0,
    val widgetCount: Int = 0,
    val pluginCount: Int = 0,
    val requestDomains: List<String> = emptyList(),
) {
    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramMetadata? {
            if (raw == null) return null
            return MiniProgramMetadata(
                appId = raw.mpText("appId"),
                username = raw.mpText("username"),
                nickname = raw.mpText("nickname"),
                iconUrl = raw.mpText("iconUrl"),
                signature = raw.mpText("signature"),
                appVersion = raw.mpInt("appVersion"),
                versionMd5 = raw.mpText("versionMd5"),
                withoutLibMd5 = raw.mpText("withoutLibMd5"),
                hasSeparatedPlugins = raw.mpBool("hasSeparatedPlugins"),
                moduleCount = raw.mpArrayOrNull("modules")?.length() ?: 0,
                widgetCount = raw.mpArrayOrNull("widgets")?.length() ?: 0,
                pluginCount = raw.mpArrayOrNull("plugins")?.length() ?: 0,
                requestDomains = raw.mpArrayOrNull("requestDomains")?.mpStrings() ?: emptyList(),
            )
        }

        fun listFromJson(array: JSONArray?): List<MiniProgramMetadata> {
            if (array == null) return emptyList()
            return List(array.length()) { index -> array.optJSONObject(index) }
                .mapNotNull { fromJson(it) }
        }
    }
}

/** 来源信息，对应 Rust `MiniProgramReferrerInfo`（camelCase）。 */
internal data class MiniProgramReferrerInfo(
    val appId: String? = null,
    val extraData: JSONObject? = null,
) {
    fun toJson(): JSONObject {
        val out = JSONObject()
        appId.mpPutText(out, "appId")
        extraData?.let { out.put("extraData", it) }
        return out
    }

    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramReferrerInfo? {
            if (raw == null) return null
            return MiniProgramReferrerInfo(
                appId = raw.mpTextOrNull("appId"),
                extraData = raw.mpObjectOrNull("extraData"),
            )
        }
    }
}

/**
 * 启动上下文，对应 Rust `MiniProgramLaunchContext`（camelCase）。
 *
 * 请求侧只写非空字段：Rust 的 Option 字段缺省即 None，多写未知键会被
 * `deny_unknown_fields` 拒绝，所以 [toJson] 的键集合必须与结构体逐字对应。
 */
internal data class MiniProgramLaunchContext(
    val appId: String = "",
    val username: String? = null,
    val pagePath: String? = null,
    val query: Map<String, String> = emptyMap(),
    val scene: Int = MiniProgramScene.DISCOVERY_RECENT,
    val shareTicket: String? = null,
    val version: Int? = null,
    val versionType: Int = 0,
    val title: String? = null,
    val sourceDisplayName: String? = null,
    val description: String? = null,
    val iconUrl: String? = null,
    val coverUrl: String? = null,
    val webUrl: String? = null,
    val referrerInfo: MiniProgramReferrerInfo? = null,
    val chatPeerId: String? = null,
    val accountUsername: String? = null,
    val accountDisplayName: String? = null,
    val localWxapkgBase64: String? = null,
    val isBuiltInDemo: Boolean = false,
    val shortLink: String? = null,
) {
    /** 展示标题：标题 → 来源名 → AppID → 原始 ID；都没有时返回空串由界面兜底。 */
    val displayTitle: String
        get() = title?.takeIf { it.isNotEmpty() }
            ?: sourceDisplayName?.takeIf { it.isNotEmpty() }
            ?: appId.takeIf { it.isNotEmpty() }
            ?: username?.takeIf { it.isNotEmpty() }
            ?: ""

    /** 可交给网页查看器打开的地址：仅 http(s) 的 webUrl，其次 shortLink。 */
    fun openableWebUrl(): String? {
        val candidate = webUrl?.takeIf { it.isNotBlank() } ?: shortLink?.takeIf { it.isNotBlank() } ?: return null
        val lower = candidate.lowercase()
        return candidate.takeIf { lower.startsWith("http://") || lower.startsWith("https://") }
    }

    /** 序列化成 `miniprogram_launch` 的 `launch` 字段。 */
    fun toJson(): JSONObject {
        val out = JSONObject()
        out.put("appId", appId)
        username.mpPutText(out, "username")
        pagePath.mpPutText(out, "pagePath")
        val queryObject = JSONObject()
        for ((key, value) in query) queryObject.put(key, value)
        out.put("query", queryObject)
        out.put("scene", scene)
        shareTicket.mpPutText(out, "shareTicket")
        version?.let { out.put("version", it) }
        out.put("versionType", versionType)
        title.mpPutText(out, "title")
        sourceDisplayName.mpPutText(out, "sourceDisplayName")
        description.mpPutText(out, "description")
        iconUrl.mpPutText(out, "iconUrl")
        coverUrl.mpPutText(out, "coverUrl")
        webUrl.mpPutText(out, "webUrl")
        referrerInfo?.let { out.put("referrerInfo", it.toJson()) }
        chatPeerId.mpPutText(out, "chatPeerId")
        accountUsername.mpPutText(out, "accountUsername")
        accountDisplayName.mpPutText(out, "accountDisplayName")
        localWxapkgBase64.mpPutText(out, "localWxapkgBase64")
        out.put("isBuiltInDemo", isBuiltInDemo)
        shortLink.mpPutText(out, "shortLink")
        return out
    }

    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramLaunchContext? {
            if (raw == null) return null
            val queryObject = raw.mpObjectOrNull("query")
            val query = LinkedHashMap<String, String>()
            if (queryObject != null) {
                for (key in queryObject.keys()) query[key] = queryObject.mpText(key)
            }
            return MiniProgramLaunchContext(
                appId = raw.mpText("appId"),
                username = raw.mpTextOrNull("username"),
                pagePath = raw.mpTextOrNull("pagePath"),
                query = query,
                scene = raw.mpInt("scene", MiniProgramScene.DISCOVERY_RECENT),
                shareTicket = raw.mpTextOrNull("shareTicket"),
                version = if (raw.has("version") && !raw.isNull("version")) raw.mpInt("version") else null,
                versionType = raw.mpInt("versionType"),
                title = raw.mpTextOrNull("title"),
                sourceDisplayName = raw.mpTextOrNull("sourceDisplayName"),
                description = raw.mpTextOrNull("description"),
                iconUrl = raw.mpTextOrNull("iconUrl"),
                coverUrl = raw.mpTextOrNull("coverUrl"),
                webUrl = raw.mpTextOrNull("webUrl"),
                referrerInfo = MiniProgramReferrerInfo.fromJson(raw.mpObjectOrNull("referrerInfo")),
                chatPeerId = raw.mpTextOrNull("chatPeerId"),
                accountUsername = raw.mpTextOrNull("accountUsername"),
                accountDisplayName = raw.mpTextOrNull("accountDisplayName"),
                localWxapkgBase64 = raw.mpTextOrNull("localWxapkgBase64"),
                isBuiltInDemo = raw.mpBool("isBuiltInDemo"),
                shortLink = raw.mpTextOrNull("shortLink"),
            )
        }
    }
}

/**
 * 启动进度，对应 Rust `MiniProgramLaunchProgress`（camelCase）。
 */
internal data class MiniProgramLaunchProgress(
    val stage: String = "",
    val message: String = "",
    val fraction: Double? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long? = null,
    val packageLabel: String = "",
    val logs: List<String> = emptyList(),
) {
    companion object {
        fun fromJson(raw: JSONObject?): MiniProgramLaunchProgress? {
            if (raw == null) return null
            return MiniProgramLaunchProgress(
                stage = raw.mpText("stage"),
                message = raw.mpText("message"),
                fraction = raw.mpDoubleOrNull("fraction"),
                downloadedBytes = raw.mpLong("downloadedBytes"),
                totalBytes = if (raw.has("totalBytes") && !raw.isNull("totalBytes")) raw.mpLong("totalBytes") else null,
                packageLabel = raw.mpText("packageLabel"),
                logs = raw.mpArrayOrNull("logs")?.mpStrings() ?: emptyList(),
            )
        }
    }
}

/**
 * 启动成功后的小程序会话凭据（`miniprogram_launch` 回执的必需字段）。
 *
 * [appConfig] 只做存在性校验，保留原始 JSON 交给宿主运行时。
 */
internal data class MiniProgramSessionHandle(
    val sessionId: String,
    val bootUrl: String,
    val launchInfo: MiniProgramLaunchContext,
    val metadata: MiniProgramMetadata,
    val appConfig: JSONObject,
    val logs: List<String> = emptyList(),
) {
    /** 可交给网页查看器打开的地址（launchInfo 的 webUrl / shortLink）。 */
    val openableUrl: String? get() = launchInfo.openableWebUrl()

    /** 启动页资源路径，供 `miniprogram_asset` 请求使用。 */
    val bootAssetPath: String get() = MiniProgramAssetPaths.bootPath(bootUrl)
}

/** attr_batch 的单项，对应 Rust `MiniProgramAttrBatchItem`（snake_case）。 */
internal data class MiniProgramAttrBatchItem(
    val appId: String? = null,
    val username: String? = null,
) {
    /** appId 与 username 都为空时 Rust 侧无法定位，调用方应丢弃。 */
    val isEmpty: Boolean get() = appId.isNullOrEmpty() && username.isNullOrEmpty()

    fun toJson(): JSONObject {
        val out = JSONObject()
        appId.mpPutText(out, "app_id")
        username.mpPutText(out, "username")
        return out
    }
}

/**
 * 发送到聊天的小程序卡片，对应 Rust `protocol-bridge/src/miniprogram_card.rs`
 * 的 `MiniProgramCard`（snake_case，deny_unknown_fields，全部字段必填）。
 */
internal data class MiniProgramCard(
    val sessionId: String,
    val appId: String,
    val username: String,
    val version: Int,
    val title: String,
    val description: String,
    val path: String,
    val thumbUrl: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("session_id", sessionId)
        .put("app_id", appId)
        .put("username", username)
        .put("version", version)
        .put("title", title)
        .put("description", description)
        .put("path", path)
        .put("thumb_url", thumbUrl)
}
