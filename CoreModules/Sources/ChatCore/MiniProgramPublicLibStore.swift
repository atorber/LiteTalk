import Foundation

#if canImport(SwiftUI) && canImport(WebKit)
import JavaScriptCore

/// Thread-safe in-memory cache of official WeChat Base Library (`publicLib` v3.17.5) assets
/// loaded from Rust via `/__publiclib__/<name>`.
public final class MiniProgramPublicLibStore: @unchecked Sendable {
    public static let shared = MiniProgramPublicLibStore()

    private let lock = NSLock()
    private var cache: [String: String] = [:]

    private init() {}

    public func preloadEssential(
        sessionId: String,
        assetLoader: @escaping MiniProgramAssetLoader
    ) async throws {
        let names = [
            "WAServiceMainContext.js",
            "WASubContext.js",
            "WAWebview.js",
            "WAPageFrame.html"
        ]
        try await withThrowingTaskGroup(of: (String, String).self) { group in
            for name in names {
                if getCached(name) != nil { continue }
                group.addTask {
                    guard let payload = try await assetLoader(sessionId, "/__publiclib__/\(name)"),
                          let data = Data(base64Encoded: payload.bodyBase64),
                          let text = String(data: data, encoding: .utf8),
                          !text.isEmpty else {
                        throw NSError(
                            domain: "MiniProgramPublicLib",
                            code: -1,
                            userInfo: [NSLocalizedDescriptionKey: "Failed to load publicLib/\(name)"]
                        )
                    }
                    return (name, text)
                }
            }
            for try await (name, text) in group {
                setCached(name, value: text)
            }
        }
    }

    /// Preflight just the optional SDKs used by canIUse. Absence is normal;
    /// never store a missing-library shim as a genuine script. Sources are
    /// exclusively the build-time /__publiclib__/ namespace.
    static let rewardedVideoLibraries: Set<String> = [
        "WAAppAd.js", "WARccEngineBaseFrontend.js", "WAAppRccEngine.js"
    ]
    static let capabilityLibraries = rewardedVideoLibraries.union(["WACloud.js"])
    static let optionalLibraries = capabilityLibraries.union([
        "WAMidasSDK.js", "WAOrderMidasSDK.js", "WAIdaas.js", "WAProgneService.js",
        "WASplashAdFloatWindow.js", "WASubAppSclEngine.js",
    ])

    var supportsRewardedVideo: Bool {
        Self.rewardedVideoLibraries.allSatisfy { getCached($0) != nil }
    }

    static func optionalText(_ payload: MiniProgramAssetPayload, name: String) -> String? {
        let mime = payload.mime.split(separator: ";").first?.trimmingCharacters(in: .whitespaces).lowercased()
        guard optionalLibraries.contains(name), ["application/javascript", "text/javascript"].contains(mime ?? ""),
            payload.bodyBase64.utf8.count <= 45_000_000, let bytes = Data(base64Encoded: payload.bodyBase64),
            bytes.count <= 32 * 1024 * 1024, let value = String(data: bytes, encoding: .utf8),
            !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !value.contains("\0")
        else { return nil }
        // Only parse: a broken optional SDK must not crash the application's
        // first lazy load, and a probe must not run any top-level code.
        guard let context = JSGlobalContextCreate(nil) else { return nil }
        defer { JSGlobalContextRelease(context) }
        guard let source = value.withCString({ JSStringCreateWithUTF8CString($0) }) else { return nil }
        defer { JSStringRelease(source) }
        guard JSCheckScriptSyntax(context, source, nil, 1, nil) else { return nil }
        return value
    }

    func loadCapabilities(sessionId: String, assetLoader: @escaping MiniProgramAssetLoader) async {
        await withTaskGroup(of: (String, String)?.self) { group in
            for name in Self.capabilityLibraries where getCached(name) == nil {
                group.addTask {
                    guard !Task.isCancelled, let payload = try? await assetLoader(sessionId, "/__publiclib__/" + name),
                        let text = Self.optionalText(payload, name: name)
                    else { return nil }
                    return (name, text)
                }
            }
            for await hit in group {
                if !Task.isCancelled, let (name, text) = hit { setCached(name, value: text) }
            }
        }
    }

    public func text(for name: String) -> String? {
        Self.normalizedName(name).flatMap(getCached)
    }

    public func loadText(
        name: String,
        sessionId: String,
        assetLoader: @escaping MiniProgramAssetLoader
    ) async throws -> String {
        guard let key = Self.normalizedName(name) else { throw CocoaError(.fileReadInvalidFileName) }
        if let hit = getCached(key) { return hit }
        guard let payload = try await assetLoader(sessionId, "/__publiclib__/\(key)"),
              let data = Data(base64Encoded: payload.bodyBase64),
              let text = String(data: data, encoding: .utf8), !text.isEmpty else {
            throw NSError(
                domain: "MiniProgramPublicLib",
                code: -2,
                userInfo: [NSLocalizedDescriptionKey: "Missing publicLib/\(key)"]
            )
        }
        if Self.optionalLibraries.contains(key), Self.optionalText(payload, name: key) == nil {
            throw CocoaError(.fileReadCorruptFile)
        }
        setCached(key, value: text)
        return text
    }

    static func normalizedName(_ raw: String) -> String? {
        var s = String(raw.prefix(while: { $0 != "?" })).trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasPrefix("/") { s.removeFirst() }
        if s.hasPrefix("__publiclib__/") {
            s.removeFirst("__publiclib__/".count)
        }
        guard s.count <= 100, s == "version.json" ||
            s.range(of: #"^WA[A-Za-z0-9_-]+\.(js|html)$"#, options: .regularExpression) != nil else { return nil }
        return s
    }

    private func getCached(_ key: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return cache[key]
    }

    public func clear() {
        lock.lock()
        cache.removeAll()
        lock.unlock()
    }

    private func setCached(_ key: String, value: String) {
        lock.lock()
        cache[key] = value
        lock.unlock()
    }
}

#endif
