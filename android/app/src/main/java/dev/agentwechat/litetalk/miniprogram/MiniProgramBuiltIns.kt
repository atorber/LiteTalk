package dev.agentwechat.litetalk.miniprogram

/*
 * 内置小程序目录（纯逻辑：不 import android.* / androidx.*）。
 *
 * 与 ios/CoreModules/Sources/ChatCore/MiniProgramBuiltIns.swift 的 `MiniProgramBuiltInCatalog` 对齐：
 * 只放结构数据（AppID / 原始 ID / 网页版地址 / 本地离线资产目录 / 导航栏默认配色 / 启动路径），
 * 中文标题与副标题由 UI 层按 appId 用 tr() 字面量传入（tr 依赖 Compose 运行时，纯逻辑文件不能 import）。
 */

/** 内置小程序条目。 */
internal data class MiniProgramBuiltInApp(
    val appId: String,
    val username: String,
    val sessionId: String,
    /** 网页版地址（仅作为显式外链/降级入口，存在本地离线资产时不静默访问）；离线演示为 null。 */
    val fallbackWebUrl: String?,
    /** 启动页路径（不含 query）。 */
    val pagePath: String,
    /** 启动 query。 */
    val query: Map<String, String>,
    /** 是否离线演示（Rust `is_built_in_demo`）。 */
    val isDemo: Boolean,
    /** 打包在 `assets/miniprogram/<subdir>/` 下的离线静态资产目录；纯运行时演示为 null。 */
    val bundleSubdirectory: String? = null,
    /** 导航栏默认背景色（#RRGGBB）；null 表示跟随宿主主题。 */
    val navigationBackgroundHex: String? = null,
    /** 导航栏默认前景色是否为浅色（白色文字/图标）。 */
    val navigationTextLight: Boolean = false,
    /** 品牌强调色（#RRGGBB）。 */
    val accentHex: String? = null,
) {
    val id: String get() = appId

    /** 是否随 APK 打包了本地离线静态资产。 */
    val hasLocalBundle: Boolean get() = !bundleSubdirectory.isNullOrBlank()
}

/** 内置小程序目录。 */
internal object MiniProgramBuiltIns {
    /** 离线演示的固定会话 ID。 */
    const val OFFLINE_DEMO_SESSION_ID = "offline_demo"

    /** 离线演示的启动路径（带 query；Rust 侧会拆成 pagePath + query）。 */
    const val DEMO_PAGE_PATH = "pages/index/index?from=settings"

    /** 离线演示的启动 query。 */
    val DEMO_QUERY: Map<String, String> = mapOf("from" to "settings")

    /** 非演示内置小程序的启动路径。 */
    const val DEFAULT_PAGE_PATH = "pages/index/index"

    /** 来源展示名（iOS 写死「内置小程序」；Android 由 UI 层用 tr 字面量）。 */
    const val SOURCE_DISPLAY_NAME = "内置小程序"

    /** 「寂静地球」网页版（显式外部链接兜底）。 */
    const val SILENT_EARTH_WEB_URL = "https://octopus-os.si/experiments/silent-earth/"

    /** 「更好生活指南」网页版（显式外部链接兜底）。 */
    const val HOW_TO_LIVE_BETTER_WEB_URL = "https://eternity4719.github.io/HowToLiveBetter/"

    /** 兼容旧版 Android 目录使用的演示别名。 */
    private const val LEGACY_SILENT_EARTH_APP_ID = "wx_demo_quiet_earth"
    private const val LEGACY_SILENT_EARTH_USERNAME = "gh_demo_quiet_earth@app"
    private const val LEGACY_HOW_TO_LIVE_BETTER_APP_ID = "wx_demo_better_life"
    private const val LEGACY_HOW_TO_LIVE_BETTER_USERNAME = "gh_demo_better_life@app"

    val silentEarth = MiniProgramBuiltInApp(
        appId = "wx_builtin_silent_earth",
        username = "gh_builtin_silent_earth@app",
        sessionId = "builtin_silent_earth",
        fallbackWebUrl = SILENT_EARTH_WEB_URL,
        pagePath = DEFAULT_PAGE_PATH,
        query = emptyMap(),
        isDemo = false,
        bundleSubdirectory = "silent-earth",
        navigationBackgroundHex = "#000000",
        navigationTextLight = true,
        accentHex = "#1f1f1f",
    )

    val howToLiveBetter = MiniProgramBuiltInApp(
        appId = "wx_builtin_howtolivebetter",
        username = "gh_builtin_howtolivebetter@app",
        sessionId = "builtin_howtolivebetter",
        fallbackWebUrl = HOW_TO_LIVE_BETTER_WEB_URL,
        pagePath = DEFAULT_PAGE_PATH,
        query = emptyMap(),
        isDemo = false,
        bundleSubdirectory = "howtolivebetter",
        navigationBackgroundHex = "#ffffff",
        navigationTextLight = false,
        accentHex = "#3451b2",
    )

    val offlineDemo = MiniProgramBuiltInApp(
        appId = "wx_litetalk_demo",
        username = "gh_litetalk_demo@app",
        sessionId = OFFLINE_DEMO_SESSION_ID,
        fallbackWebUrl = null,
        pagePath = DEMO_PAGE_PATH,
        query = DEMO_QUERY,
        isDemo = true,
        bundleSubdirectory = null,
        navigationBackgroundHex = "#07c160",
        navigationTextLight = true,
        accentHex = "#07c160",
    )

    val allApps: List<MiniProgramBuiltInApp> = listOf(silentEarth, howToLiveBetter, offlineDemo)

    /** 与 iOS 一致：offline_demo 或 builtin_ 前缀都是内置会话。 */
    fun isBuiltInSessionId(sessionId: String): Boolean =
        sessionId == OFFLINE_DEMO_SESSION_ID || sessionId.startsWith("builtin_")

    /** 按 appId → username → 旧版别名 → isBuiltInDemo 匹配内置条目。 */
    fun appForLaunch(appId: String, username: String?, isBuiltInDemo: Boolean): MiniProgramBuiltInApp? {
        val directByAppId = allApps.firstOrNull { appId.isNotEmpty() && it.appId == appId }
            ?: legacyAliasByAppId(appId)
        if (directByAppId != null) return directByAppId

        val directByUsername = username?.takeIf { it.isNotEmpty() }?.let { name ->
            allApps.firstOrNull { it.username == name } ?: legacyAliasByUsername(name)
        }
        if (directByUsername != null) return directByUsername

        return if (isBuiltInDemo) offlineDemo else null
    }

    private fun legacyAliasByAppId(appId: String): MiniProgramBuiltInApp? = when (appId) {
        LEGACY_SILENT_EARTH_APP_ID -> silentEarth
        LEGACY_HOW_TO_LIVE_BETTER_APP_ID -> howToLiveBetter
        else -> null
    }

    private fun legacyAliasByUsername(username: String): MiniProgramBuiltInApp? = when (username) {
        LEGACY_SILENT_EARTH_USERNAME -> silentEarth
        LEGACY_HOW_TO_LIVE_BETTER_USERNAME -> howToLiveBetter
        else -> null
    }

    /** 按会话 ID 匹配内置条目。 */
    fun appForSessionId(sessionId: String): MiniProgramBuiltInApp? =
        allApps.firstOrNull { it.sessionId == sessionId }

    /**
     * 构造内置小程序的启动上下文（对应 iOS makeLaunchInfo）。
     *
     * @param title 条目的中文标题（UI 层 tr）。
     * @param subtitle 条目的中文副标题（UI 层 tr）。
     * @param sourceDisplayName 来源展示名（UI 层 tr「内置小程序」）。
     * @param accountUsername 当前账号，交给 Rust 侧给 JSBridge 用；可为 null。
     */
    fun makeLaunchContext(
        app: MiniProgramBuiltInApp,
        title: String,
        subtitle: String,
        sourceDisplayName: String,
        accountUsername: String?,
    ): MiniProgramLaunchContext = MiniProgramLaunchContext(
        appId = app.appId,
        username = app.username,
        pagePath = app.pagePath,
        query = app.query,
        scene = MiniProgramScene.DISCOVERY_RECENT,
        version = 1,
        title = title,
        sourceDisplayName = sourceDisplayName,
        description = subtitle,
        webUrl = app.fallbackWebUrl,
        accountUsername = accountUsername,
        isBuiltInDemo = true,
    )
}
