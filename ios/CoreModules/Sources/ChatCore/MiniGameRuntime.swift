#if canImport(WebKit) && canImport(SwiftUI)
import Foundation
import WebKit

/// Mini Games have a single package entry, not an App/Page service + WXML.
/// The manifest is synthesized by the package reader; no game-specific names,
/// assets, external code URLs or privileged service bridges are used.
@MainActor
struct MiniGameRuntime {
    struct GameError: LocalizedError {
        let message: String
        var errorDescription: String? { message }
        init(_ message: String) { self.message = message }
    }

    static let html = """
        <!doctype html><html><head><meta charset="UTF-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
        <style>html,body{margin:0;width:100%;height:100%;overflow:hidden;touch-action:none;
        background:#000;overscroll-behavior:none;-webkit-user-select:none;-webkit-touch-callout:none}
        body>canvas{display:block;position:fixed;inset:0;width:100%!important;height:100%!important;touch-action:none}
        </style></head><body></body></html>
        """

    private let files: [MiniGameScript]
    let plugins: MiniGamePlugins
    let packages: MiniGamePackages
    let orientation: String
    let hasDigests: Bool

    init(plan: Any) throws {
        let invalid = GameError("小游戏入口清单无效。")
        guard let spec = plan as? [String: Any], spec["entry"] as? String == "/game.js",
            let bytes = spec["bytes"] as? Int, let modules = spec["modules"] as? [[String: Any]],
            let orientation = spec["orientation"] as? String, ["portrait", "landscape"].contains(orientation)
        else { throw invalid }
        guard (1...16 * 1024 * 1024).contains(bytes), modules.count <= 256 else {
            throw GameError("小游戏 game.js 为空或脚本包超出限制。")
        }
        let hashed = spec["sha256"] != nil
        var entry = spec
        entry["path"] = "/game.js"
        var paths = Set<String>()
        var all = [MiniGameScript]()
        var total = 0
        for row in [entry] + modules {
            guard let file = MiniGameScript(row, absolute: true, requireDigest: hashed),
                paths.insert(file.path).inserted
            else { throw invalid }
            total += file.bytes
            guard total <= 24 * 1024 * 1024 else { throw GameError("小游戏脚本总大小超出限制。") }
            all.append(file)
        }
        self.files = all
        self.hasDigests = hashed
        self.orientation = orientation
        self.plugins = MiniGamePlugins(spec["dependencies"])
        self.packages = MiniGamePackages(spec["domains"], main: paths)
    }

    func sources(sessionID: String, loader: MiniProgramAssetLoader) async throws -> [String: String] {
        var modules = [String: String]()
        for item in files {
            guard let code = try await item.read(sessionID, loader: loader)
            else { throw GameError(item.path == "/game.js" ? "小游戏 game.js 缺失或已损坏。" : "小游戏本地模块缺失或已损坏。") }
            modules[String(item.path.dropFirst())] = code
        }
        return modules
    }

    /// Do not pass __wxConfig (including account metadata), a filesystem
    /// path, an environment grant or the contents of another storage bucket.
    func start(
        page: MiniProgramPageViewInstance, scripts: [String: String], info: [String: Any],
        storage: MiniProgramKVStore, prepared: MiniGamePlugins.Prepared, diagnostic: (String, String) -> Void
    ) async throws {
        var saved = [String: [String: String]]()
        for key in storage.info().keys {
            if let entry = storage.get(key: key) {
                saved[key] = ["data": entry.data, "dataType": entry.dataType]
            }
        }
        try Task.checkCancellation()
        let result: [Int]
        do {
            result =
                try await page.webView.callAsyncJavaScript(
                    "return await globalThis.__ltStartGame(scripts, info, stored, packets);",
                    arguments: [
                        "scripts": scripts, "info": info, "stored": saved,
                        "packets": prepared.packets.map(\.arguments),
                    ],
                    in: nil, contentWorld: .page) as? [Int] ?? []
        } catch { throw GameError("小游戏兼容环境初始化失败。") }
        try Task.checkCancellation()
        guard let status = result.first, result.count == prepared.packets.count + 1 else {
            throw GameError("小游戏兼容环境未返回启动状态。")
        }
        for event in prepared.startupDiagnostics(Array(result.dropFirst())) { diagnostic(event.kind, event.message) }
        if status < 0 { throw GameError(Self.message(for: status)) }
    }

    /// Only fixed labels and bounded counters cross into user-facing logs.
    /// There are no script errors, request names, file paths or canvas pixels.
    struct FrameProbe {
        private let values: [String: Int]
        let status: Int

        init?(_ data: Any?) {
            guard let integers = data as? [String: Int], let status = integers["status"],
                (-6...1).contains(status)
            else { return nil }
            self.values = integers
            self.status = status
        }

        private subscript(_ name: String) -> Int { min(999999, max(0, values[name] ?? 0)) }

        var needsRedraw: Bool { self["lost"] == 1 || self["repainting"] == 1 }
        var losses: Int { self["losses"] }
        var hasUnsettledImages: Bool { self["images"] > self["loaded"] + self["imageErrors"] }
        var imageSummary: String {
            "图片已创建 \(self["images"])、已加载 \(self["loaded"])、失败 \(self["imageErrors"])"
        }

        var summary: String {
            let context = self["context"] == 2 ? "WebGL" : self["context"] == 1 ? "2D" : "未建立"
            return "模块 \(self["modules"])，画布 \(self["canvases"])（\(self["width"])×\(self["height"])，\(context)），"
                + "绘制调用 \(self["draws"])，帧回调 \(self["ticks"])/\(self["scheduled"])（定时唤醒 \(self["wakeups"])），"
                + "\(imageSummary)，"
                + "网络待处理 \(self["network"])、失败 \(self["networkErrors"])，"
                + "插件不可用 \(self["pluginMisses"])" + (self["pluginError"] > 0 ? "（代码 \(self["pluginError"])）" : "")
                + "，异步异常 \(self["errors"])。"
        }

        var timeout: String {
            let detail: String
            if self["canvases"] == 0 {
                detail = "尚未创建画布"
            } else if self["connected"] == 0 {
                detail = "主画布未挂载"
            } else if self["width"] == 0 || self["height"] == 0 {
                detail = "主画布尺寸为零"
            } else if self["context"] == 0 {
                detail = "未取得主画布绘图上下文"
            } else if self["draws"] != 0 {
                detail = "尚无有效的主画布绘制"
            } else if self["scheduled"] != 0 && self["ticks"] == 0 {
                detail = "动画帧回调未触发"
            } else {
                detail = "主画布尚未收到绘制调用"
            }
            return "小游戏 game.js 已执行，但未检测到画布首帧：\(detail)。"
        }
    }

    static func message(for status: Int) -> String {
        switch status {
        case -2: return "小游戏需要的本地模块缺失或路径无效。"
        case -3: return "小游戏依赖尚未提供的微信游戏插件。"
        case -4: return "小游戏无法建立需要的 Canvas 或 WebGL 上下文。"
        case -5: return "小游戏 game.js 语法或编码不兼容。"
        case -6: return "小游戏启动需要当前兼容环境未提供的接口。"
        default: return "小游戏 game.js 执行失败。"
        }
    }

    /// Game code runs in an isolated page. Even a direct script message must
    /// pass this narrower surface and then the normal host checks.
    static func allows(_ method: String) -> Bool {
        if method == "ltGameLoadPackage" || MiniGameFiles.methods[method] != nil
            || MiniProgramNetworkManager.handles(method) || MiniGameInteractions.gated.contains(method)
        {
            return true
        }
        switch method {
        case "getSystemInfo", "getNetworkType", "getSetting", "getPrivacySetting", "requirePrivacyAuthorize",
            "login", "authorize", "openSetting", "getStorage", "setStorage", "removeStorage", "clearStorage",
            "getStorageInfo",
            "showModal", "showActionSheet", "showToast", "hideToast", "showLoading", "hideLoading", "exitMiniProgram",
            "vibrateShort", "vibrateLong", "setKeepScreenOn", "applyUpdate":
            return true
        default: return false
        }
    }
}
#endif
