import Foundation

/// Metadata and configuration for a bundled offline built-in Mini Program.
public struct MiniProgramBuiltInApp: Identifiable, Equatable, Sendable {
    public var id: String { appId }
    public let appId: String
    public let username: String
    public let sessionId: String
    public let title: String
    public let subtitle: String
    public let iconFallback: String
    public let iconSystemImage: String
    public let accentHex: String
    public let navigationBackgroundHex: String
    public let navigationTextLight: Bool
    public let fallbackWebURL: String?
    public let appConfig: MiniProgramAppConfig
    public let bundleSubdirectory: String?

    public init(
        appId: String,
        username: String,
        sessionId: String,
        title: String,
        subtitle: String,
        iconFallback: String,
        iconSystemImage: String,
        accentHex: String,
        navigationBackgroundHex: String,
        navigationTextLight: Bool,
        fallbackWebURL: String?,
        appConfig: MiniProgramAppConfig,
        bundleSubdirectory: String?
    ) {
        self.appId = appId
        self.username = username
        self.sessionId = sessionId
        self.title = title
        self.subtitle = subtitle
        self.iconFallback = iconFallback
        self.iconSystemImage = iconSystemImage
        self.accentHex = accentHex
        self.navigationBackgroundHex = navigationBackgroundHex
        self.navigationTextLight = navigationTextLight
        self.fallbackWebURL = fallbackWebURL
        self.appConfig = appConfig
        self.bundleSubdirectory = bundleSubdirectory
    }
}

/// Catalog and offline asset loader for built-in Mini Programs bundled inside `ChatCore`.
public enum MiniProgramBuiltInCatalog {
    public static let silentEarth = MiniProgramBuiltInApp(
        appId: "wx_builtin_silent_earth",
        username: "gh_builtin_silent_earth@app",
        sessionId: "builtin_silent_earth",
        title: "静默地球 · Silent Earth",
        subtitle: "人类消失后五个前沿模型的 21 轮行为实验（中文完整版）",
        iconFallback: "静",
        iconSystemImage: "globe.europe.africa.fill",
        accentHex: "#1f1f1f",
        navigationBackgroundHex: "#000000",
        navigationTextLight: true,
        fallbackWebURL: "https://octopus-os.si/experiments/silent-earth/",
        appConfig: MiniProgramAppConfig(
            entryPagePath: "pages/index/index.html",
            pages: ["pages/index/index"],
            tabBar: nil
        ),
        bundleSubdirectory: "silent-earth"
    )

    public static let howToLiveBetter = MiniProgramBuiltInApp(
        appId: "wx_builtin_howtolivebetter",
        username: "gh_builtin_howtolivebetter@app",
        sessionId: "builtin_howtolivebetter",
        title: "高性价比人生指南",
        subtitle: "35 节 785 条循证决策指南 · 多维度检索与生活自查",
        iconFallback: "生",
        iconSystemImage: "book.pages.fill",
        accentHex: "#3451b2",
        navigationBackgroundHex: "#ffffff",
        navigationTextLight: false,
        fallbackWebURL: "https://eternity4719.github.io/HowToLiveBetter/",
        appConfig: MiniProgramAppConfig(
            entryPagePath: "pages/index/index.html",
            pages: ["pages/index/index", "pages/selfcheck/index"],
            tabBar: MiniProgramTabBarConfig(
                color: "#666666",
                selectedColor: "#3451b2",
                backgroundColor: "#ffffff",
                list: [
                    MiniProgramTabBarItem(pagePath: "pages/index/index.html", text: "指南"),
                    MiniProgramTabBarItem(pagePath: "pages/selfcheck/index.html", text: "自查")
                ]
            )
        ),
        bundleSubdirectory: "howtolivebetter"
    )

    public static let offlineDemo = MiniProgramBuiltInApp(
        appId: "wx_litetalk_demo",
        username: "gh_litetalk_demo@app",
        sessionId: "offline_demo",
        title: "内置跨平台演示小程序",
        subtitle: "WXML / WXSS / JSBridge 本地运行时测试",
        iconFallback: "演",
        iconSystemImage: "cpu",
        accentHex: "#07c160",
        navigationBackgroundHex: "#07c160",
        navigationTextLight: true,
        fallbackWebURL: nil,
        appConfig: MiniProgramBuiltInDemo.appConfig,
        bundleSubdirectory: nil
    )

    public static let allApps: [MiniProgramBuiltInApp] = [
        silentEarth,
        howToLiveBetter,
        offlineDemo
    ]

    public static func isBuiltInSessionId(_ sessionId: String) -> Bool {
        sessionId == "offline_demo" || sessionId.hasPrefix("builtin_")
    }

    public static func app(for launch: MiniProgramLaunchInfo) -> MiniProgramBuiltInApp? {
        if let byAppId = allApps.first(where: { !launch.appId.isEmpty && $0.appId == launch.appId }) {
            return byAppId
        }
        if let user = launch.username, !user.isEmpty,
           let byUser = allApps.first(where: { $0.username == user }) {
            return byUser
        }
        if launch.isBuiltInDemo {
            return offlineDemo
        }
        return nil
    }

    public static func app(forSessionId sessionId: String) -> MiniProgramBuiltInApp? {
        allApps.first(where: { $0.sessionId == sessionId })
    }

    public static func makeLaunchInfo(
        for app: MiniProgramBuiltInApp,
        accountUsername: String? = nil,
        accountDisplayName: String? = nil
    ) -> MiniProgramLaunchInfo {
        let isDemo = app.bundleSubdirectory == nil
        return MiniProgramLaunchInfo(
            appId: app.appId,
            username: app.username,
            pagePath: isDemo ? "pages/index/index?from=settings" : "pages/index/index",
            query: isDemo ? ["from": "settings"] : [:],
            scene: MiniProgramScene.discoveryRecent.rawValue,
            version: 1,
            title: app.title,
            sourceDisplayName: "内置小程序",
            description: app.subtitle,
            webUrl: app.fallbackWebURL,
            accountUsername: accountUsername,
            accountDisplayName: accountDisplayName,
            isBuiltInDemo: true
        )
    }

    public static func makeSessionHandle(for launch: MiniProgramLaunchInfo) -> MiniProgramSessionHandle {
        let matched = app(for: launch) ?? offlineDemo
        let effectiveAppId = matched.appId
        var effectiveLaunch = launch
        if effectiveLaunch.appId.isEmpty {
            effectiveLaunch.appId = effectiveAppId
        }
        if (effectiveLaunch.username ?? "").isEmpty {
            effectiveLaunch.username = matched.username
        }
        if (effectiveLaunch.webUrl ?? "").isEmpty {
            effectiveLaunch.webUrl = matched.fallbackWebURL
        }
        effectiveLaunch.isBuiltInDemo = true

        let bootPath = matched.bundleSubdirectory == nil ? "__boot__.html" : "index.html"
        let bootUrl = "\(MiniProgramPolicy.urlScheme)://\(effectiveAppId)/\(bootPath)"
        let metadata = MiniProgramMetadata(
            appId: effectiveAppId,
            username: effectiveLaunch.username ?? matched.username,
            nickname: launch.title?.isEmpty == false ? launch.displayTitle : matched.title,
            iconUrl: "",
            signature: matched.subtitle,
            appVersion: launch.version ?? 1
        )
        return MiniProgramSessionHandle(
            sessionId: matched.sessionId,
            bootUrl: bootUrl,
            launchInfo: effectiveLaunch,
            metadata: metadata,
            appConfig: matched.appConfig
        )
    }

    public static func asset(
        forSessionId sessionId: String,
        path: String,
        launch: MiniProgramLaunchInfo
    ) -> MiniProgramAssetPayload? {
        guard let matched = app(forSessionId: sessionId) else {
            return nil
        }
        guard let subdir = matched.bundleSubdirectory else {
            return MiniProgramBuiltInDemo.asset(for: path, launch: launch)
        }
        guard let baseRoot = Bundle.module.resourceURL?
            .appendingPathComponent("MiniProgramBuiltIns", isDirectory: true)
            .appendingPathComponent(subdir, isDirectory: true)
            .standardizedFileURL else {
            return nil
        }

        let cleanRelative = sanitizeRelativePath(path)
        guard let cleanRelative else { return nil }

        let resolvedRel = (cleanRelative.isEmpty || cleanRelative == "__boot__.html")
            ? "index.html"
            : cleanRelative
        let candidateURL = baseRoot.appendingPathComponent(resolvedRel, isDirectory: false).standardizedFileURL
        let basePathWithSlash = baseRoot.path.hasSuffix("/") ? baseRoot.path : baseRoot.path + "/"
        guard candidateURL.path.hasPrefix(basePathWithSlash) else {
            return nil
        }
        guard let data = try? Data(contentsOf: candidateURL) else {
            return nil
        }
        let mime = mimeType(for: candidateURL.pathExtension)
        return MiniProgramAssetPayload(mime: mime, bodyBase64: data.base64EncodedString())
    }

    private static func sanitizeRelativePath(_ rawPath: String) -> String? {
        var stripped = rawPath
        if let qIdx = stripped.firstIndex(of: "?") {
            stripped = String(stripped[..<qIdx])
        }
        if let hIdx = stripped.firstIndex(of: "#") {
            stripped = String(stripped[..<hIdx])
        }
        while stripped.hasPrefix("/") {
            stripped.removeFirst()
        }
        if stripped.contains("\\") || stripped.contains("\0") {
            return nil
        }
        let components = stripped.split(separator: "/", omittingEmptySubsequences: true)
        for comp in components {
            if comp == "." || comp == ".." {
                return nil
            }
        }
        return components.joined(separator: "/")
    }

    private static func mimeType(for ext: String) -> String {
        switch ext.lowercased() {
        case "html", "htm": return "text/html; charset=utf-8"
        case "css": return "text/css; charset=utf-8"
        case "js", "mjs": return "application/javascript; charset=utf-8"
        case "md", "markdown": return "text/markdown; charset=utf-8"
        case "json": return "application/json; charset=utf-8"
        case "txt": return "text/plain; charset=utf-8"
        case "svg": return "image/svg+xml"
        case "png": return "image/png"
        case "webp": return "image/webp"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "woff2": return "font/woff2"
        default: return "application/octet-stream"
        }
    }
}
