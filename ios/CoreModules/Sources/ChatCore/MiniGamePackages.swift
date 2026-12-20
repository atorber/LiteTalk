#if canImport(WebKit) && canImport(SwiftUI)
import Foundation

/// Code domains are emitted by the native reader, never selected by a JS URL.
/// Main, subpackage, worker and open-data module tables stay separate.
@MainActor
final class MiniGamePackages {
    private struct Domain {
        let role: String
        let name: String
        let root: String
        let entry: String?
        let files: [MiniGameScript]
        var bytes: Int { files.reduce(0) { $0 + $1.bytes } }

        init?(_ row: [String: Any]) {
            guard let role = row["role"] as? String, ["worker", "shared", "package"].contains(role),
                let root = row["root"] as? String, root.hasSuffix("/"), Self.valid(String(root.dropLast())),
                let name = row["name"] as? String, Self.valid(name),
                let list = row["files"] as? [[String: Any]], list.count <= 128
            else { return nil }
            let files = list.compactMap { MiniGameScript($0, absolute: false) }
            guard files.count == list.count, Set(files.map(\.path)).count == files.count,
                files.reduce(0, { $0 + $1.bytes }) <= 8 * 1024 * 1024
            else { return nil }
            let entry = row["entry"] as? String
            if row["state"] as? String == "missing" {
                guard role == "package", files.isEmpty, entry == nil else { return nil }
            } else {
                guard row["state"] as? String == "ready", !files.isEmpty,
                    role == "worker"
                        || (["index.js", "game.js"].contains(entry ?? "") && files.contains { $0.path == entry })
                else { return nil }
            }
            self.role = role
            self.root = root
            self.name = name
            self.files = files
            self.entry = entry
        }

        private static func valid(_ path: String) -> Bool {
            !path.isEmpty && path.utf8.count <= 180 && !path.hasPrefix("__")
                && !path.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) }
                && path.rangeOfCharacter(from: CharacterSet(charactersIn: "\\:%?#")) == nil
                && path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy {
                    !$0.isEmpty && $0 != "." && $0 != ".."
                }
        }

        func read(sessionID: String, loader: MiniProgramAssetLoader) async throws -> [String: Any]? {
            var code = [String: String]()
            for file in files {
                guard let text = try await file.read(sessionID, root: "/" + root, loader: loader) else { return nil }
                code[file.path] = text
            }
            return ["root": root, "name": name, "entry": entry ?? "", "sources": code, "role": role, "bytes": bytes]
        }
    }

    private var domains = [Domain]()
    private var inFlight = [String: UUID]()
    private var delivered = [String: Int]()
    private var committed = 0
    private var closed = false

    init(_ raw: Any?, main: Set<String>) {
        guard let rows = raw as? [[String: Any]], rows.count <= 34 else { return }
        let parsed = rows.compactMap(Domain.init)
        for item in parsed {
            let overlaps = parsed.filter { other in
                item.root.hasPrefix(other.root) || other.root.hasPrefix(item.root) || other.name == item.name
                    || other.root == item.name + "/" || item.root == other.name + "/"
                    || (item.role != "package" && item.role == other.role)
            }
            guard overlaps.count == 1, !main.contains(where: { $0.hasPrefix("/" + item.root) }) else { continue }
            domains.append(item)
        }
    }

    func prepare(sessionID: String, loader: MiniProgramAssetLoader) async throws -> [[String: Any]] {
        var resources = [[String: Any]]()
        for d in domains {
            if d.role == "package" {
                resources.append(["role": d.role, "name": d.name, "root": d.root])
                continue
            }
            do {
                if let payload = try await d.read(sessionID: sessionID, loader: loader) { resources.append(payload) }
            } catch is CancellationError { throw CancellationError() } catch { continue }
        }
        return resources
    }

    func suspend() { inFlight.removeAll() }
    func close() {
        closed = true
        suspend()
    }

    // Only an explicit "no pending callback" allows the same verified bytes
    // to be requested again. Never replay an entry with an unknown outcome.
    func undelivered(_ root: String) {
        if let bytes = delivered.removeValue(forKey: root) { committed -= bytes }
    }

    func package(
        root: String, session: MiniProgramSessionHandle, loader: MiniProgramAssetLoader,
        bridge: MiniProgramBridgeHandler, active: @MainActor () -> Bool
    ) async -> [String: Any]? {
        guard active(), !closed, delivered[root] == nil,
            let declaration = domains.first(where: { $0.role == "package" && $0.root == root }),
            inFlight[root] == nil
        else { return nil }
        let token = UUID()
        inFlight[root] = token
        defer { if inFlight[root] == token { inFlight.removeValue(forKey: root) } }
        var selected = declaration
        if declaration.files.isEmpty {
            let launch = session.launchInfo
            guard !launch.isBuiltInDemo, launch.localWxapkgBase64 == nil, launch.versionType == 0,
                launch.accountUsername?.isEmpty == false, launch.appId == session.metadata.appId,
                session.metadata.appVersion > 0, !Task.isCancelled,
                let body = try? JSONSerialization.data(withJSONObject: ["moduleName": "/" + root])
            else { return nil }
            let res = await bridge(session.sessionId, "loadSubPackage", String(decoding: body, as: UTF8.self))
            guard active(), inFlight[root] == token, !closed, !Task.isCancelled, res.ok,
                res.resultJSON.utf8.count <= 256 * 1024,
                let object = MiniProgramHostPermissions.object(res.resultJSON),
                object["errMsg"] as? String == "loadSubPackage:ok", object["moduleName"] as? String == "/" + root,
                let row = object["gamePackage"] as? [String: Any], let fetched = Domain(row),
                fetched.role == "package", fetched.name == declaration.name, fetched.root == root,
                !fetched.files.isEmpty
            else { return nil }
            selected = fetched
        }
        guard !closed, committed + selected.bytes <= 24 * 1024 * 1024,
            var payload = try? await selected.read(sessionID: session.sessionId, loader: loader),
            active(), inFlight[root] == token, !closed, !Task.isCancelled,
            committed + selected.bytes <= 24 * 1024 * 1024
        else { return nil }
        committed += selected.bytes
        delivered[root] = selected.bytes
        payload["errMsg"] = "ltGameLoadPackage:ok"
        return payload
    }
}
#endif
