package dev.agentwechat.litetalk.miniprogram

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean

/*
 * 纯 Kotlin 小程序本地离线资产路由、路径安全校验、MIME 映射、启动策略、
 * 不支持能力降级与导航栏配色规则（零 android.* / androidx.* 依赖，便于宿主 JVM 单测）。
 */

/** 本地离线资产路由结果。 */
internal sealed interface LocalAssetRouteResult {
    /** 非本虚拟主机请求，交给默认网络/其他拦截器。 */
    data object NotIntercepted : LocalAssetRouteResult

    /** 请求命中本虚拟主机，但因路径越界/非法字符/跨包访问被明确拒绝（返回 403）。 */
    data class Rejected(val reason: String) : LocalAssetRouteResult

    /** 安全解析到 `assets/<assetPath>`。 */
    data class Resolved(
        val assetPath: String,
        val subdirectory: String,
        val relativePath: String,
        val mimeType: String,
        val encoding: String?,
    ) : LocalAssetRouteResult
}

/**
 * 虚拟 HTTPS 离线资产路由器：
 * 将 `https://appassets.androidplatform.net/miniprogram/<subdir>/<relPath>`
 * 严格映射到 APK 内的 `assets/miniprogram/<subdir>/<relPath>`。
 */
internal object MiniProgramLocalAssetRouter {
    const val LOCAL_ASSET_HOST = "appassets.androidplatform.net"
    const val LOCAL_ASSET_ORIGIN = "https://$LOCAL_ASSET_HOST"
    const val LOCAL_ASSET_PATH_PREFIX = "/miniprogram/"
    const val ASSETS_ROOT_DIR = "miniprogram"
    const val ENTRY_FILE = "index.html"

    private val SUBDIR_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

    fun entryUrlFor(subdirectory: String): String {
        require(SUBDIR_PATTERN.matches(subdirectory)) { "Invalid bundle subdirectory: $subdirectory" }
        return "$LOCAL_ASSET_ORIGIN$LOCAL_ASSET_PATH_PREFIX$subdirectory/$ENTRY_FILE"
    }

    fun entryAssetPathFor(subdirectory: String): String {
        require(SUBDIR_PATTERN.matches(subdirectory)) { "Invalid bundle subdirectory: $subdirectory" }
        return "$ASSETS_ROOT_DIR/$subdirectory/$ENTRY_FILE"
    }

    fun isLocalAssetHost(host: String?): Boolean =
        host != null && host.equals(LOCAL_ASSET_HOST, ignoreCase = true)

    /**
     * 解析 WebView 拦截到的请求 URI。
     *
     * @param allowedSubdirectory 非空时额外限制只能访问当前内置小程序所属子目录，防止跨包读取。
     * @param allowAnySubdirectory 为 false 且 [allowedSubdirectory] 为空时拒绝访问本地资产，
     *   防止运行时（非内置离线）小程序读取 APK 内的内置离线包。
     */
    fun resolveRequest(
        scheme: String?,
        host: String?,
        rawPath: String?,
        allowedSubdirectory: String? = null,
        allowAnySubdirectory: Boolean = true,
    ): LocalAssetRouteResult {
        if (!isLocalAssetHost(host)) return LocalAssetRouteResult.NotIntercepted
        if (!scheme.equals("https", ignoreCase = true)) {
            return LocalAssetRouteResult.Rejected("仅允许 HTTPS 虚拟源访问本地离线资产")
        }
        if (!allowAnySubdirectory && allowedSubdirectory == null) {
            return LocalAssetRouteResult.Rejected("仅内置离线小程序可访问本地离线资产")
        }
        val pathOnly = (rawPath ?: "").substringBefore('?').substringBefore('#')
        if (pathOnly.isEmpty()) {
            return LocalAssetRouteResult.Rejected("路径为空")
        }
        if (containsRawUnsafeChars(pathOnly)) {
            return LocalAssetRouteResult.Rejected("路径包含非法字符")
        }

        val decodedPath = decodePercentPathUtf8(pathOnly)
            ?: return LocalAssetRouteResult.Rejected("路径编码格式无效")

        if (decodedPath.contains('\\') || decodedPath.contains('\u0000')) {
            return LocalAssetRouteResult.Rejected("路径包含禁止的分隔符或空字符")
        }

        val normalizedPrefix = if (decodedPath == "/miniprogram") {
            return LocalAssetRouteResult.Rejected("缺少内置小程序目录名")
        } else if (decodedPath.startsWith(LOCAL_ASSET_PATH_PREFIX)) {
            decodedPath.removePrefix(LOCAL_ASSET_PATH_PREFIX)
        } else {
            return LocalAssetRouteResult.Rejected("仅允许访问 /miniprogram/ 下的离线资产")
        }

        val rawSegments = normalizedPrefix.split('/')
        // 检查空段之外的 `.` / `..` 穿越段；保留末尾空段以识别目录路径（如 /miniprogram/howtolivebetter/）
        val hasTrailingSlash = normalizedPrefix.endsWith("/")
        val nonEmptySegments = mutableListOf<String>()
        for ((idx, seg) in rawSegments.withIndex()) {
            if (seg.isEmpty()) {
                val isOnlyTrailingSlash = hasTrailingSlash && idx == rawSegments.lastIndex
                if (!isOnlyTrailingSlash) {
                    return LocalAssetRouteResult.Rejected("路径包含非法空段")
                }
                continue
            }
            if (seg == "." || seg == ".." || seg.contains("..")) {
                // 允许普通文件名中的连续点？为了绝对安全，仅拒绝 `.` / `..` 段及任何含 `\` / NUL；
                // 但为防止奇异绕过，若段正好为 `.` 或 `..` 则直接拒绝。
                if (seg == "." || seg == "..") {
                    return LocalAssetRouteResult.Rejected("禁止路径穿越（. 或 ..）")
                }
            }
            if (seg.any { it.code < 0x20 || it.code == 0x7F }) {
                return LocalAssetRouteResult.Rejected("路径包含控制字符")
            }
            nonEmptySegments.add(seg)
        }

        if (nonEmptySegments.isEmpty()) {
            return LocalAssetRouteResult.Rejected("缺少内置小程序目录名")
        }

        val subdir = nonEmptySegments.first()
        if (!SUBDIR_PATTERN.matches(subdir)) {
            return LocalAssetRouteResult.Rejected("非法的小程序资产目录名: $subdir")
        }
        if (allowedSubdirectory != null && subdir != allowedSubdirectory) {
            return LocalAssetRouteResult.Rejected("禁止跨小程序目录访问: $subdir")
        }

        val tailSegments = nonEmptySegments.drop(1)
        val relativePath = when {
            tailSegments.isEmpty() -> ENTRY_FILE
            tailSegments.size == 1 && tailSegments[0] == "__boot__.html" -> ENTRY_FILE
            hasTrailingSlash -> tailSegments.joinToString("/") + "/$ENTRY_FILE"
            else -> tailSegments.joinToString("/")
        }

        // 二次规范校验：保证拼出的路径严格位于 miniprogram/<subdir>/ 之下。
        val assetPath = "$ASSETS_ROOT_DIR/$subdir/$relativePath"
        val expectedRoot = "$ASSETS_ROOT_DIR/$subdir/"
        if (!assetPath.startsWith(expectedRoot) || assetPath.contains("/../") || assetPath.endsWith("/..")) {
            return LocalAssetRouteResult.Rejected("规范路径越界")
        }

        val (mime, encoding) = mimeTypeAndEncoding(relativePath)
        return LocalAssetRouteResult.Resolved(
            assetPath = assetPath,
            subdirectory = subdir,
            relativePath = relativePath,
            mimeType = mime,
            encoding = encoding,
        )
    }

    private fun containsRawUnsafeChars(raw: String): Boolean {
        if (raw.contains('\\') || raw.contains('\u0000')) return true
        val lower = raw.lowercase()
        if (lower.contains("%00") || lower.contains("%5c")) return true
        return false
    }

    /** 严格单次 UTF-8 百分号解码，遇到非法 `%` 序列返回 null。 */
    internal fun decodePercentPathUtf8(input: String): String? {
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%') {
                if (i + 2 >= input.length) return null
                val hi = hexDigit(input[i + 1])
                val lo = hexDigit(input[i + 2])
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i += 1
            }
        }
        return try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(out.toByteArray())).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** 根据扩展名返回准确的 MIME 类型与字符编码（保证 ES Module / CSS / JSON / 字体 / SVG 离线正常加载）。 */
    fun mimeTypeAndEncoding(path: String): Pair<String, String?> {
        val clean = path.substringBefore('?').substringBefore('#').lowercase()
        val dot = clean.lastIndexOf('.')
        val ext = if (dot >= 0 && dot < clean.lastIndex) clean.substring(dot + 1) else ""
        return when (ext) {
            "html", "htm" -> "text/html" to "UTF-8"
            "js", "mjs", "cjs" -> "application/javascript" to "UTF-8"
            "css", "wxss" -> "text/css" to "UTF-8"
            "json", "map" -> "application/json" to "UTF-8"
            "md", "markdown" -> "text/markdown" to "UTF-8"
            "txt" -> "text/plain" to "UTF-8"
            "xml" -> "application/xml" to "UTF-8"
            "svg" -> "image/svg+xml" to "UTF-8"
            "png" -> "image/png" to null
            "jpg", "jpeg" -> "image/jpeg" to null
            "webp" -> "image/webp" to null
            "gif" -> "image/gif" to null
            "ico" -> "image/x-icon" to null
            "avif" -> "image/avif" to null
            "woff2" -> "font/woff2" to null
            "woff" -> "font/woff" to null
            "ttf" -> "font/ttf" to null
            "otf" -> "font/otf" to null
            "wasm" -> "application/wasm" to null
            "mp3" -> "audio/mpeg" to null
            "mp4" -> "video/mp4" to null
            else -> "application/octet-stream" to null
        }
    }

    /** 返回响应头（允许同虚拟源 fetch / ES module，禁止 MIME 嗅探）。 */
    fun responseHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to LOCAL_ASSET_ORIGIN,
        "X-Content-Type-Options" to "nosniff",
        "Cache-Control" to "no-store",
    )
}

/**
 * 内置小程序启动策略：
 * - 命中带 `bundleSubdirectory` 的内置小程序且本地入口文件存在时，必须走本地离线包，禁止静默跳远端 `fallbackWebUrl`；
 * - 若本地入口文件缺失，明确返回 [MissingLocalBundle]，仅把 `fallbackWebUrl` 暴露为显式降级按钮；
 * - 其他小程序继续走 Rust 运行时启动。
 */
internal sealed interface MiniProgramLaunchStrategy {
    data class LocalOfflineBundle(
        val app: MiniProgramBuiltInApp,
        val subdirectory: String,
        val entryUrl: String,
        val entryAssetPath: String,
        val explicitFallbackWebUrl: String?,
    ) : MiniProgramLaunchStrategy

    data class MissingLocalBundle(
        val app: MiniProgramBuiltInApp,
        val expectedAssetPath: String,
        val explicitFallbackWebUrl: String?,
        val userMessage: String,
    ) : MiniProgramLaunchStrategy

    data class RuntimeLaunch(
        val explicitFallbackWebUrl: String?,
    ) : MiniProgramLaunchStrategy
}

internal object MiniProgramBuiltInLaunchPolicy {
    fun resolve(
        appId: String,
        username: String?,
        isBuiltInDemo: Boolean,
        fallbackWebUrl: String?,
        assetExists: (String) -> Boolean,
    ): MiniProgramLaunchStrategy {
        val matched = MiniProgramBuiltIns.appForLaunch(
            appId = appId,
            username = username,
            isBuiltInDemo = isBuiltInDemo,
        )
        val subdir = matched?.bundleSubdirectory
        if (matched != null && !subdir.isNullOrBlank()) {
            val entryAssetPath = MiniProgramLocalAssetRouter.entryAssetPathFor(subdir)
            val explicitUrl = matched.fallbackWebUrl ?: fallbackWebUrl?.takeIf { it.isNotBlank() }
            return if (assetExists(entryAssetPath)) {
                MiniProgramLaunchStrategy.LocalOfflineBundle(
                    app = matched,
                    subdirectory = subdir,
                    entryUrl = MiniProgramLocalAssetRouter.entryUrlFor(subdir),
                    entryAssetPath = entryAssetPath,
                    explicitFallbackWebUrl = explicitUrl,
                )
            } else {
                MiniProgramLaunchStrategy.MissingLocalBundle(
                    app = matched,
                    expectedAssetPath = entryAssetPath,
                    explicitFallbackWebUrl = explicitUrl,
                    userMessage = "未找到内置小程序离线资源（$entryAssetPath），无法离线加载。你可以点击重试或显式打开网页版。",
                )
            }
        }
        return MiniProgramLaunchStrategy.RuntimeLaunch(
            explicitFallbackWebUrl = matched?.fallbackWebUrl ?: fallbackWebUrl?.takeIf { it.isNotBlank() },
        )
    }
}

/**
 * Android 单 WebView 宿主明确不支持的高级能力清单。
 * 不静默吞掉、不伪造成功：统一返回结构化错误载荷 + 友好的中文提示。
 */
internal enum class MiniProgramUnsupportedCapability(
    val code: String,
    val errCode: Int,
    val title: String,
    val userMessage: String,
) {
    MINIGAME_WEBGL(
        code = "minigame_webgl",
        errCode = -10001,
        title = "暂不支持小游戏 WebGL",
        userMessage = "当前 Android 单 WebView 宿主暂不支持小游戏原生 WebGL 渲染接口，相关功能已安全降级。",
    ),
    RTMP_LIVE_PUSHER(
        code = "rtmp_live_pusher",
        errCode = -10002,
        title = "暂不支持 RTMP 直播推流",
        userMessage = "当前 Android 单 WebView 宿主暂不支持 RTMP 直播推流（createLivePusherContext），无法开启推流。",
    ),
    NATIVE_MAP_OVERLAY(
        code = "native_map_overlay",
        errCode = -10003,
        title = "暂不支持原生地图覆盖层",
        userMessage = "当前 Android 单 WebView 宿主暂不支持原生地图覆盖层（createMapContext），地图组件无法挂载。",
    ),
    CLOUD_DB_WATCH(
        code = "cloud_db_watch",
        errCode = -10004,
        title = "暂不支持云数据库实时监听",
        userMessage = "当前 Android 宿主暂不支持云数据库实时 Watch（watch），请改用主动查询（get）获取最新数据。",
    ),
}

internal object MiniProgramUnsupportedCapabilities {
    private val WEBGL_METHODS = setOf(
        "createWebGLContext",
        "getWebGLContext",
        "createCanvasContext3D",
        "createInnerWebGLContext",
        "initMiniGameWebGL",
        "createMiniGameCanvas",
        "createGameCanvas",
    )

    private val LIVE_PUSHER_METHODS = setOf(
        "createLivePusherContext",
        "operateLivePusher",
        "insertLivePusher",
        "updateLivePusher",
        "removeLivePusher",
    )

    private val MAP_OVERLAY_METHODS = setOf(
        "createMapContext",
        "operateMap",
        "insertMap",
        "updateMap",
        "removeMap",
        "addMapMarkers",
        "addMapCustomLayer",
    )

    private val CLOUD_WATCH_METHODS = setOf(
        "watch",
        "cloud.database.watch",
        "cloudDbWatch",
        "database.watch",
        "collection.watch",
    )

    fun match(method: String, params: JSONObject? = null): MiniProgramUnsupportedCapability? {
        val m = method.trim()
        if (m.isEmpty()) return null
        return when {
            m in WEBGL_METHODS || m.startsWith("webgl.", ignoreCase = true) ->
                MiniProgramUnsupportedCapability.MINIGAME_WEBGL
            (m == "createCanvas" || m == "createOffscreenCanvas") &&
                params?.optString("type").orEmpty().contains("webgl", ignoreCase = true) ->
                MiniProgramUnsupportedCapability.MINIGAME_WEBGL
            m in LIVE_PUSHER_METHODS || m.startsWith("livePusher.", ignoreCase = true) ->
                MiniProgramUnsupportedCapability.RTMP_LIVE_PUSHER
            m in MAP_OVERLAY_METHODS || m.startsWith("map.", ignoreCase = true) ->
                MiniProgramUnsupportedCapability.NATIVE_MAP_OVERLAY
            m in CLOUD_WATCH_METHODS ->
                MiniProgramUnsupportedCapability.CLOUD_DB_WATCH
            else -> null
        }
    }

    /** 构造给 JS 回调的结构化失败载荷（同时兼容 `__xmBridgeResolve` 的 `error` 判定与微信 `errMsg`/`errCode` 约定）。 */
    fun buildErrorPayload(method: String, capability: MiniProgramUnsupportedCapability): JSONObject {
        val safeMethod = method.trim().ifEmpty { capability.code }
        val errMsg = "$safeMethod:fail unsupported capability (${capability.code}): ${capability.userMessage}"
        return JSONObject()
            .put("error", errMsg)
            .put("errMsg", errMsg)
            .put("errCode", capability.errCode)
            .put("unsupported", true)
            .put("capability", capability.code)
            .put("title", capability.title)
            .put("reason", capability.userMessage)
    }
}

/** 导航栏配色计算（纯 Kotlin，可单测）。 */
internal data class MiniProgramNavigationBarStyle(
    val backgroundArgb: Long?,
    val lightForeground: Boolean,
)

internal object MiniProgramHostUiRules {
    /** 解析 `#RGB` / `#RRGGBB` / `#AARRGGBB` 为无符号 32 位 ARGB Long；非法输入返回 null。 */
    fun parseHexColorArgb(raw: String?): Long? {
        val s = raw?.trim()?.removePrefix("#") ?: return null
        return when (s.length) {
            3 -> {
                val r = s[0].digitToIntOrNull(16) ?: return null
                val g = s[1].digitToIntOrNull(16) ?: return null
                val b = s[2].digitToIntOrNull(16) ?: return null
                0xFF000000L or
                    (((r shl 4) or r).toLong() shl 16) or
                    (((g shl 4) or g).toLong() shl 8) or
                    ((b shl 4) or b).toLong()
            }
            6 -> {
                val rgb = s.toLongOrNull(16) ?: return null
                0xFF000000L or rgb
            }
            8 -> s.toLongOrNull(16)
            else -> null
        }
    }

    /** 计算相对亮度，判断颜色是否为深色背景（需要浅色/白色前景图标）。 */
    fun isDarkColor(argb: Long): Boolean {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        val luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        return luminance < 0.5
    }

    /** 根据 `setNavigationBarColor` 参数计算最终背景色与前景亮暗对比度。 */
    fun resolveNavigationBarStyle(
        backgroundHex: String?,
        frontColorHex: String?,
        fallbackLightForeground: Boolean,
    ): MiniProgramNavigationBarStyle {
        val bg = parseHexColorArgb(backgroundHex)
        val front = frontColorHex?.trim()?.lowercase()
        val lightFg = when (front) {
            "#ffffff", "#fff" -> true
            "#000000", "#000" -> false
            else -> if (bg != null) isDarkColor(bg) else fallbackLightForeground
        }
        return MiniProgramNavigationBarStyle(
            backgroundArgb = bg,
            lightForeground = lightFg,
        )
    }

    /** Toast 展示时长归一到 500..10000ms（默认 1500ms）。 */
    fun normalizeToastDurationMs(rawDurationMs: Long?): Long =
        (rawDurationMs ?: 1500L).coerceIn(500L, 10_000L)
}

/** 一次性安全回调包装：确保每个原生弹窗/选择器/授权框只向 JS 回传一次结果。 */
internal class MiniProgramOneShotCallback(
    val callbackId: String,
    private val deliver: (String, JSONObject) -> Unit,
) {
    private val invoked = AtomicBoolean(false)

    val isDelivered: Boolean get() = invoked.get()

    fun complete(payload: JSONObject): Boolean {
        if (!invoked.compareAndSet(false, true)) return false
        deliver(callbackId, payload)
        return true
    }
}
