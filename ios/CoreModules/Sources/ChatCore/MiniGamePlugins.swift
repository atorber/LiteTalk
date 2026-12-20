#if canImport(WebKit) && canImport(SwiftUI)
import CryptoKit
import Foundation

/// A script name is relative to exactly one package. The plan contains no code;
/// verify the bytes returned by this launch's loader before handing them to WebKit.
struct MiniGameScript: Sendable {
    let path: String
    let bytes: Int
    private let digest: String?

    static func validPath(_ path: String, absolute: Bool = false, allowJSON: Bool = false) -> Bool {
        guard path.hasPrefix("/") == absolute,
            path.hasSuffix(".js")
                || (allowJSON && path.hasSuffix(".json")
                    && !["plugin.json", "plugin-config.json", "app-config.json", "game.json"].contains(path)),
            path.utf8.count <= 512,
            !path.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }),
            path.rangeOfCharacter(from: CharacterSet(charactersIn: "\\:%?#")) == nil
        else { return false }
        let relative = path.dropFirst(absolute ? 1 : 0)
        return !relative.hasPrefix("__") &&
            relative.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({
                !$0.isEmpty && $0 != "." && $0 != ".."
            })
    }

    init?(_ row: [String: Any], absolute: Bool, requireDigest: Bool = true, allowJSON: Bool = false) {
        guard let path = row["path"] as? String, Self.validPath(path, absolute: absolute, allowJSON: allowJSON),
              let bytes = row["bytes"] as? Int, (1...16 * 1024 * 1024).contains(bytes) else { return nil }
        if requireDigest || row["sha256"] != nil {
            guard let digest = row["sha256"] as? String, digest.utf8.count == 64,
                digest.utf8.allSatisfy(Self.isHex)
            else { return nil }
            self.digest = digest
        } else {
            // Older native readers omitted the digest of the game's own files.
            self.digest = nil
        }
        self.path = path
        self.bytes = bytes
    }

    static func isHex(_ byte: UInt8) -> Bool {
        (48...57).contains(byte) || (97...102).contains(byte)
    }

    func read(_ sessionID: String, root: String = "", loader: MiniProgramAssetLoader) async throws -> String? {
        try Task.checkCancellation()
        guard let payload = try await loader(sessionID, root + path) else { return nil }
        try Task.checkCancellation()
        let mime = payload.mime.split(separator: ";", maxSplits: 1).first?.lowercased()
        guard
            path.hasSuffix(".json")
                ? (mime == "application/json" && bytes <= 512 * 1024)
                : (mime == "application/javascript" || mime == "text/javascript"
                    || (digest == nil && mime == "application/octet-stream")),
            payload.bodyBase64.utf8.count == ((bytes + 2) / 3) * 4,
            let data = Data(base64Encoded: payload.bodyBase64), data.count == bytes
        else { return nil }
        if let digest, SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() != digest {
            return nil
        }
        guard let code = String(data: data, encoding: .utf8), !code.contains("\0"),
            !code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        else { return nil }
        return code
    }
}

struct MiniGamePlugins: Sendable {
    struct Packet: Sendable {
        let alias: String
        let provider: String
        let version: String
        let context: String
        let entry: String
        let moduleEntry: String?
        let delivery: String
        let mount: String
        let sources: [String: String]

        var arguments: [String: Any] {
            var args: [String: Any] = ["alias": alias, "provider": provider, "version": version,
                                       "context": context, "entry": entry, "mount": mount, "sources": sources]
            args["moduleEntry"] = moduleEntry
            return args
        }
    }

    struct Prepared: Sendable {
        var packets = [Packet]()
        var warnings = [String]()

        /// Worker errors cross this boundary as fixed codes, never exception text,
        /// URLs, stack traces or arbitrary strings from a package.
        func startupDiagnostics(_ codes: [Int]) -> [(kind: String, message: String)] {
            zip(packets, codes).map { packet, code in
                let reason: String
                switch code {
                case 0:
                    return ("info", "小游戏插件 \(packet.alias)：\(packet.delivery)，隔离入口已加载。")
                case 10:
                    return ("info", "小游戏插件 \(packet.alias)：\(packet.delivery)，游戏上下文入口已加载。")
                case 1: reason = "隔离环境不可用"
                case 2: reason = "初始化超时"
                case 4: reason = "入口脚本执行异常"
                case 5: reason = "模块路径或依赖解析失败"
                case 6: reason = "编译入口未注册"
                case 7: reason = "导出对象不兼容"
                case 8: reason = "入口脚本语法不兼容"
                default: reason = "入口或导出不兼容"
                }
                return ("warn", Self.message(packet.alias, reason))
            }
        }

        static func message(_ name: String, _ reason: String) -> String {
            "小游戏插件 \(name)：\(reason)，继续尝试启动主游戏。"
        }
    }

    private struct Dependency: Sendable {
        let alias: String
        let provider: String
        let version: String
        let context: String
        let root: String
        let entry: String
        let moduleEntry: String?
        let delivery: String
        let mount: String
        let files: [MiniGameScript]
    }

    private var dependencies = [Dependency]()
    private var warnings = [String]()

    init(_ plan: Any?) {
        guard let plan else { return }
        let invalid = "小游戏插件声明或隔离上下文无效，已跳过。"
        guard let manifest = plan as? [String: Any], let rows = manifest["plugins"] as? [[String: Any]],
            rows.count <= 8
        else {
            warnings.append(invalid)
            return
        }
        if (manifest["skipped"] as? Int ?? 0) > 0 { warnings.append(invalid) }
        // Reject *both* conflicting declarations, not just the second one.
        let aliases = rows.compactMap { $0["alias"] as? String }
        let providers = rows.compactMap { $0["provider"] as? String }
        var total = 0
        for row in rows {
            guard let name = row["alias"] as? String, (1...64).contains(name.utf8.count),
                name.utf8.allSatisfy({
                    (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 95
                }),
                !["__proto__", "prototype", "constructor"].contains(name),
                let id = row["provider"] as? String, id.hasPrefix("wx"), id.utf8.count == 18,
                id.utf8.dropFirst(2).allSatisfy(MiniGameScript.isHex),
                aliases.filter({ $0 == name }).count == 1, providers.filter({ $0 == id }).count == 1,
                let context = row["context"] as? String, ["isolatedContext", "gameContext"].contains(context),
                let version = row["version"] as? String, Self.validVersion(version)
            else {
                warnings.append(invalid)
                continue
            }
            guard row["state"] as? String == "available" else {
                let reason: String
                switch row["state"] as? String {
                case "missing": reason = "本次未取得插件包"
                case "hostMismatch": reason = "主包版本或摘要与平台的小游戏清单不符"
                case "catalogTimeout": reason = "刷新旧版插件清单超时"
                case "catalogUnavailable": reason = "未能更新旧版插件清单"
                case "denied": reason = "平台拒绝分配插件包"
                case "deliveryUnavailable": reason = "平台下载信息请求失败"
                case "noDelivery": reason = "平台未返回对应插件的下载信息"
                case "ambiguousDelivery": reason = "平台返回多份互相冲突的下载信息"
                case "deliveryMismatch": reason = "下载信息与分配的插件身份、版本或摘要不符"
                case "deliveryIdentity": reason = "下载回包中的插件身份、包类型或发布渠道不符"
                case "deliveryVersion": reason = "下载回包的版本与平台指定的插件版本不符"
                case "deliveryDigest": reason = "下载回包的摘要与平台指定的插件摘要不符"
                case "deliveryIncomplete": reason = "自动更新插件缺少可核验的正式版回包、版本或摘要"
                case "deliveryEncoding": reason = "平台返回了差分包或压缩包，需要完整插件包"
                case "unsafeDelivery": reason = "下载地址未通过校验"
                case "transport": reason = "下载插件包失败"
                case "timeout": reason = "请求或下载插件包超时"
                case "digestMismatch": reason = "下载包摘要校验失败"
                case "badPackage": reason = "插件包的目录、清单或脚本入口无效"
                case "unresolved": reason = "平台元数据未提供可核验的插件版本和摘要"
                case "invalidAssignment": reason = "平台下发的版本或摘要不完整、相互冲突或与声明不符，已拒绝加载"
                case "versionMismatch": reason = "插件版本不匹配"
                case "limit": reason = "脚本超过加载上限"
                default: reason = "插件包或入口无效"
                }
                warnings.append(Prepared.message(name, reason))
                continue
            }
            guard let root = row["root"] as? String, ["/__plugins__/\(id)/", "/__plugin__/\(id)/"].contains(root),
                let entry = row["entry"] as? String,
                let list = row["files"] as? [[String: Any]], (1...128).contains(list.count)
            else {
                warnings.append(invalid)
                continue
            }
            let mount = row["mount"] as? String ?? ""
            if row["mount"] != nil {
                guard (1...160).contains(mount.utf8.count),
                    mount.utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0) ||
                        (48...57).contains($0) || [45, 46, 47, 95].contains($0) }),
                    mount.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({
                        !$0.isEmpty && $0 != "." && $0 != ".." && !$0.hasPrefix("__")
                            && !($0.hasPrefix("wx") && $0.utf8.count == 18 && $0.dropFirst(2).utf8.allSatisfy(MiniGameScript.isHex)
                                 && String($0) != id)
                    })
                else { warnings.append(invalid); continue }
            }
            let files = list.compactMap { MiniGameScript($0, absolute: false, allowJSON: true) }
            let size = files.reduce(0) { $0 + $1.bytes }
            guard files.count == list.count, Set(files.map(\.path)).count == files.count,
                entry.hasSuffix(".js"), files.contains(where: { $0.path == entry }),
                size <= 8 * 1024 * 1024, total + size <= 16 * 1024 * 1024
            else {
                warnings.append(invalid)
                continue
            }
            let moduleEntry = row["moduleEntry"] as? String
            if row["moduleEntry"] != nil {
                // The virtual main is not a path for the host asset loader.
                // Only a single, digest-bound plugin.js may supply its registry.
                guard let moduleEntry, entry == "plugin.js", moduleEntry != entry,
                      MiniGameScript.validPath(moduleEntry),
                      files.filter({ $0.path.hasSuffix(".js") }).count == 1
                else { warnings.append(invalid); continue }
            }
            total += size
            let delivery: String
            switch row["delivery"] as? String {
            case "cache": delivery = "缓存包校验通过"
            case "download": delivery = "下载包校验通过"
            default: delivery = "内置脚本校验通过"
            }
            dependencies.append(Dependency(alias: name, provider: id, version: version, context: context, root: root, entry: entry,
                                           moduleEntry: moduleEntry, delivery: delivery, mount: mount, files: files))
        }
    }

    private static func validVersion(_ version: String) -> Bool {
        if version == "latest" { return true }
        guard version.utf8.count <= 32, version != "0" else { return false }
        let parts = version.split(separator: ".", omittingEmptySubsequences: false)
        return [1, 3].contains(parts.count)
            && parts.allSatisfy { part in
                guard let n = UInt32(part) else { return false }
                return String(n) == part
            }
    }

    func load(sessionID: String, loader: MiniProgramAssetLoader) async throws -> Prepared {
        var result = Prepared(warnings: warnings)
        let deadline = ContinuousClock.now + .seconds(12)
        for dep in dependencies {
            var sources = [String: String]()
            for item in dep.files {
                try Task.checkCancellation()
                guard ContinuousClock.now < deadline else { break }
                do {
                    guard let code = try await item.read(sessionID, root: dep.root, loader: loader) else { break }
                    sources[item.path] = code
                } catch is CancellationError {
                    throw CancellationError()
                } catch { break }
            }
            try Task.checkCancellation()
            guard sources.count == dep.files.count else {
                let reason = ContinuousClock.now >= deadline ? "读取超时" : "脚本缺失或校验失败"
                result.warnings.append(Prepared.message(dep.alias, reason))
                continue
            }
            result.packets.append(Packet(alias: dep.alias, provider: dep.provider, version: dep.version, context: dep.context,
                                         entry: dep.entry, moduleEntry: dep.moduleEntry, delivery: dep.delivery,
                                         mount: dep.mount, sources: sources))
        }
        return result
    }
}
#endif
