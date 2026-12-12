import Foundation

#if canImport(SwiftUI) && canImport(WebKit)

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

    public func text(for name: String) -> String? {
        getCached(normalizeName(name))
    }

    public func loadText(
        name: String,
        sessionId: String,
        assetLoader: @escaping MiniProgramAssetLoader
    ) async throws -> String {
        let key = normalizeName(name)
        if let hit = getCached(key) { return hit }
        guard let payload = try await assetLoader(sessionId, "/__publiclib__/\(key)"),
              let data = Data(base64Encoded: payload.bodyBase64),
              let text = String(data: data, encoding: .utf8) else {
            throw NSError(
                domain: "MiniProgramPublicLib",
                code: -2,
                userInfo: [NSLocalizedDescriptionKey: "Missing publicLib/\(key)"]
            )
        }
        setCached(key, value: text)
        return text
    }

    private func normalizeName(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasPrefix("/") { s.removeFirst() }
        if s.hasPrefix("__publiclib__/") {
            s.removeFirst("__publiclib__/".count)
        }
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
