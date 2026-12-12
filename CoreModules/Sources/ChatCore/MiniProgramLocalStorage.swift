import Compression
import CryptoKit
import Foundation
#if canImport(WebKit)
import WebKit
#endif

/// Persistent per-account, per-app Key-Value storage backing `wx.setStorage` / `wx.getStorage` / `GlobalStorage`.
public final class MiniProgramKVStore: @unchecked Sendable {
    public struct StoredEntry: Codable, Sendable {
        public var data: String
        public var dataType: String

        public init(data: String, dataType: String) {
            self.data = data
            self.dataType = dataType
        }
    }

    private let lock = NSLock()
    private let fileURL: URL
    private let maxBytes: Int = 10 * 1024 * 1024
    private var buckets: [String: [String: StoredEntry]] = [:]
    private var saveWorkItem: DispatchWorkItem?

    public init(rootDirectory: URL, fileName: String = "kv_storage.json") {
        try? FileManager.default.createDirectory(at: rootDirectory, withIntermediateDirectories: true)
        self.fileURL = rootDirectory.appendingPathComponent(fileName)
        if let raw = try? Data(contentsOf: fileURL),
           let decoded = try? JSONDecoder().decode([String: [String: StoredEntry]].self, from: raw) {
            self.buckets = decoded
        }
    }

    public static func accountRootDirectory(accountUsername: String?) -> URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        let accountSeed = (accountUsername?.isEmpty == false) ? accountUsername! : "offline"
        let digest = SHA256.hash(data: Data(accountSeed.utf8))
        let acctHex = digest.prefix(8).map { String(format: "%02x", $0) }.joined()
        return base
            .appendingPathComponent("MiniProgramData", isDirectory: true)
            .appendingPathComponent(acctHex, isDirectory: true)
    }

    public static func defaultRootDirectory(accountUsername: String?, appId: String) -> URL {
        let safeApp = appId.isEmpty ? "default_app" : appId.replacingOccurrences(of: "/", with: "_")
        return accountRootDirectory(accountUsername: accountUsername)
            .appendingPathComponent(safeApp, isDirectory: true)
    }

    public func get(storageId: Int = 0, key: String) -> StoredEntry? {
        lock.lock()
        defer { lock.unlock() }
        return buckets[String(storageId)]?[key]
    }

    public func set(storageId: Int = 0, key: String, data: String, dataType: String) {
        lock.lock()
        let bid = String(storageId)
        var map = buckets[bid] ?? [:]
        map[key] = StoredEntry(data: data, dataType: dataType)
        buckets[bid] = map
        scheduleSaveLocked()
        lock.unlock()
    }

    public func remove(storageId: Int = 0, key: String) {
        lock.lock()
        let bid = String(storageId)
        buckets[bid]?.removeValue(forKey: key)
        scheduleSaveLocked()
        lock.unlock()
    }

    public func clear(storageId: Int = 0) {
        lock.lock()
        buckets.removeValue(forKey: String(storageId))
        scheduleSaveLocked()
        lock.unlock()
    }

    public func clearAll() {
        lock.lock()
        buckets.removeAll()
        saveWorkItem?.cancel()
        saveWorkItem = nil
        try? FileManager.default.removeItem(at: fileURL)
        lock.unlock()
    }

    public func info(storageId: Int = 0) -> (keys: [String], currentSizeKB: Int, limitSizeKB: Int) {
        lock.lock()
        let map = buckets[String(storageId)] ?? [:]
        let keys = Array(map.keys).sorted()
        let totalBytes = map.reduce(0) { acc, kv in
            acc + kv.key.utf8.count + kv.value.data.utf8.count
        }
        lock.unlock()
        let kb = max(keys.isEmpty ? 0 : 1, (totalBytes + 1023) / 1024)
        return (keys, kb, maxBytes / 1024)
    }

    public func flushSync() {
        lock.lock()
        saveWorkItem?.cancel()
        saveWorkItem = nil
        let snapshot = buckets
        let targetURL = fileURL
        lock.unlock()
        if let encoded = try? JSONEncoder().encode(snapshot) {
            try? encoded.write(to: targetURL, options: .atomic)
        }
    }

    private func scheduleSaveLocked() {
        saveWorkItem?.cancel()
        let snapshot = buckets
        let targetURL = fileURL
        let work = DispatchWorkItem {
            if let encoded = try? JSONEncoder().encode(snapshot) {
                try? encoded.write(to: targetURL, options: .atomic)
            }
        }
        saveWorkItem = work
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15, execute: work)
    }
}

/// Per-account, per-app virtual filesystem implementing WeChat `wxfile://` + package read-only fallback.
public final class MiniProgramFileSystem: @unchecked Sendable {
    public typealias PackageReadFn = @Sendable (String) -> Data?

    public let rootDir: URL
    public let usrDir: URL
    public let tempDir: URL
    public let storeDir: URL
    public let sdkDir: URL

    private let lock = NSLock()
    private var openFds: [String: FileHandle] = [:]
    private var nextFd: Int = 10
    private let packageRead: PackageReadFn

    public init(rootDirectory: URL, packageRead: @escaping PackageReadFn = { _ in nil }) {
        self.rootDir = rootDirectory
        self.usrDir = rootDirectory.appendingPathComponent("usr", isDirectory: true)
        self.tempDir = rootDirectory.appendingPathComponent("temp", isDirectory: true)
        self.storeDir = rootDirectory.appendingPathComponent("store", isDirectory: true)
        self.sdkDir = rootDirectory.appendingPathComponent("sdk", isDirectory: true)
        self.packageRead = packageRead
        let fm = FileManager.default
        for d in [rootDir, usrDir, tempDir, storeDir, sdkDir] {
            try? fm.createDirectory(at: d, withIntermediateDirectories: true)
        }
    }

    public func makeTempPath(ext: String = "tmp") -> (wxPath: String, fileURL: URL) {
        let cleanExt = ext.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        let name = "tmp_\(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).\(cleanExt.isEmpty ? "tmp" : cleanExt)"
        return ("wxfile://\(name)", tempDir.appendingPathComponent(name))
    }

    public func clearAll() {
        lock.lock()
        for (_, fh) in openFds {
            try? fh.close()
        }
        openFds.removeAll()
        lock.unlock()
        let fm = FileManager.default
        for d in [usrDir, tempDir, storeDir, sdkDir] {
            try? fm.removeItem(at: d)
            try? fm.createDirectory(at: d, withIntermediateDirectories: true)
        }
    }

    public enum ResolvedPath {
        case local(URL, isWritable: Bool)
        case package(String)
    }

    public func resolve(_ rawPath: String) -> ResolvedPath? {
        let trimmed = rawPath.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if trimmed.hasPrefix("wxfile://") {
            let rest = String(trimmed.dropFirst("wxfile://".count))
            if rest == "usr" || rest.hasPrefix("usr/") {
                let rel = rest == "usr" ? "" : String(rest.dropFirst("usr/".count))
                guard let url = safeJoin(base: usrDir, rel: rel) else { return nil }
                return .local(url, isWritable: true)
            }
            if rest == "sdk" || rest.hasPrefix("sdk/") {
                let rel = rest == "sdk" ? "" : String(rest.dropFirst("sdk/".count))
                guard let url = safeJoin(base: sdkDir, rel: rel) else { return nil }
                return .local(url, isWritable: true)
            }
            if rest.hasPrefix("tmp_") || rest.hasPrefix("temp/") {
                let rel = rest.hasPrefix("temp/") ? String(rest.dropFirst("temp/".count)) : rest
                guard let url = safeJoin(base: tempDir, rel: rel) else { return nil }
                return .local(url, isWritable: true)
            }
            if rest.hasPrefix("store_") || rest.hasPrefix("store/") {
                let rel = rest.hasPrefix("store/") ? String(rest.dropFirst("store/".count)) : rest
                guard let url = safeJoin(base: storeDir, rel: rel) else { return nil }
                return .local(url, isWritable: true)
            }
            guard let url = safeJoin(base: usrDir, rel: rest) else { return nil }
            return .local(url, isWritable: true)
        }
        return .package(trimmed)
    }

    private func safeJoin(base: URL, rel: String) -> URL? {
        let cleaned = rel.split(separator: "/").filter { !$0.isEmpty && $0 != "." }
        if cleaned.contains("..") { return nil }
        var url = base
        for part in cleaned {
            url.appendPathComponent(String(part))
        }
        return url
    }

    // MARK: - Core FileSystemManager Operations

    public func access(path: String) -> [String: Any] {
        guard let res = resolve(path) else {
            return ["errMsg": "access:fail no such file or directory, access '\(path)'", "errno": 1300002]
        }
        switch res {
        case .local(let url, _):
            if FileManager.default.fileExists(atPath: url.path) {
                return ["errMsg": "access:ok"]
            }
            return ["errMsg": "access:fail no such file or directory, access '\(path)'", "errno": 1300002]
        case .package(let pkgPath):
            if packageRead(pkgPath) != nil {
                return ["errMsg": "access:ok"]
            }
            return ["errMsg": "access:fail no such file or directory, access '\(path)'", "errno": 1300002]
        }
    }

    public func stat(path: String, recursive: Bool = false) -> [String: Any] {
        guard let res = resolve(path) else {
            return ["errMsg": "stat:fail no such file or directory, stat '\(path)'", "errno": 1300002]
        }
        switch res {
        case .local(let url, _):
            let fm = FileManager.default
            var isDir: ObjCBool = false
            guard fm.fileExists(atPath: url.path, isDirectory: &isDir) else {
                return ["errMsg": "stat:fail no such file or directory, stat '\(path)'", "errno": 1300002]
            }
            let baseStat = fileStatDict(url: url, isDir: isDir.boolValue)
            if !recursive || !isDir.boolValue {
                var out: [String: Any] = ["errMsg": "stat:ok", "stats": baseStat]
                for (k, v) in baseStat { out[k] = v }
                return out
            }
            var map: [String: Any] = ["": baseStat]
            if let enumerator = fm.enumerator(at: url, includingPropertiesForKeys: [.isDirectoryKey, .fileSizeKey, .contentModificationDateKey]) {
                let prefixLen = url.path.count
                for case let itemURL as URL in enumerator {
                    var subDir: ObjCBool = false
                    fm.fileExists(atPath: itemURL.path, isDirectory: &subDir)
                    var rel = String(itemURL.path.dropFirst(prefixLen))
                    if !rel.hasPrefix("/") { rel = "/" + rel }
                    map[rel] = fileStatDict(url: itemURL, isDir: subDir.boolValue)
                }
            }
            return ["errMsg": "stat:ok", "stats": map]
        case .package(let pkgPath):
            guard let data = packageRead(pkgPath) else {
                return ["errMsg": "stat:fail no such file or directory, stat '\(path)'", "errno": 1300002]
            }
            let now = Int(Date().timeIntervalSince1970)
            let baseStat: [String: Any] = [
                "mode": 0o100644,
                "size": data.count,
                "lastAccessedTime": now,
                "lastModifiedTime": now
            ]
            return [
                "errMsg": "stat:ok",
                "mode": 0o100644,
                "size": data.count,
                "lastAccessedTime": now,
                "lastModifiedTime": now,
                "stats": baseStat
            ]
        }
    }

    public func readFile(path: String, encoding: String?, position: Int? = nil, length: Int? = nil) -> [String: Any] {
        guard let res = resolve(path) else {
            return ["errMsg": "readFile:fail no such file or directory, open '\(path)'", "errno": 1300002]
        }
        let rawData: Data? = switch res {
        case .local(let url, _): try? Data(contentsOf: url)
        case .package(let pkgPath): packageRead(pkgPath)
        }
        guard var data = rawData else {
            return ["errMsg": "readFile:fail no such file or directory, open '\(path)'", "errno": 1300002]
        }
        if let pos = position, pos >= 0, pos < data.count {
            let end = length.map { min(data.count, pos + max(0, $0)) } ?? data.count
            data = data.subdata(in: pos..<end)
        }
        if let enc = encoding?.lowercased(), !enc.isEmpty {
            if let str = decodeData(data, encoding: enc) {
                return ["errMsg": "readFile:ok", "data": str]
            }
            return ["errMsg": "readFile:fail invalid encoding \(enc)"]
        }
        return [
            "errMsg": "readFile:ok",
            "__nativeBuffers__": [
                ["key": "data", "base64": data.base64EncodedString()]
            ]
        ]
    }

    public func writeFile(path: String, dataString: String?, nativeBuffers: [[String: Any]]?, encoding: String?, append: Bool = false) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "writeFile:fail permission denied, open '\(path)'", "errno": 1300013]
        }
        let payload: Data
        if let buf = nativeBuffers?.first(where: { ($0["key"] as? String) == "data" }) ?? nativeBuffers?.first,
           let b64 = buf["base64"] as? String,
           let d = Data(base64Encoded: b64) {
            payload = d
        } else if let str = dataString {
            payload = encodeString(str, encoding: encoding ?? "utf8")
        } else {
            payload = Data()
        }
        do {
            try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            if append, FileManager.default.fileExists(atPath: url.path) {
                let fh = try FileHandle(forWritingTo: url)
                defer { try? fh.close() }
                try fh.seekToEnd()
                try fh.write(contentsOf: payload)
            } else {
                try payload.write(to: url, options: .atomic)
            }
            return ["errMsg": append ? "appendFile:ok" : "writeFile:ok"]
        } catch {
            return ["errMsg": "writeFile:fail \(error.localizedDescription)"]
        }
    }

    public func mkdir(path: String, recursive: Bool) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "mkdir:fail permission denied"]
        }
        do {
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: recursive)
            return ["errMsg": "mkdir:ok"]
        } catch {
            return ["errMsg": "mkdir:fail \(error.localizedDescription)"]
        }
    }

    public func rmdir(path: String, recursive: Bool) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "rmdir:fail permission denied"]
        }
        let fm = FileManager.default
        if !recursive, let contents = try? fm.contentsOfDirectory(atPath: url.path), !contents.isEmpty {
            return ["errMsg": "rmdir:fail directory not empty"]
        }
        do {
            try fm.removeItem(at: url)
            return ["errMsg": "rmdir:ok"]
        } catch {
            return ["errMsg": "rmdir:fail \(error.localizedDescription)"]
        }
    }

    public func readdir(path: String) -> [String: Any] {
        guard case .local(let url, _) = resolve(path) else {
            return ["errMsg": "readdir:fail no such file or directory"]
        }
        do {
            let files = try FileManager.default.contentsOfDirectory(atPath: url.path).sorted()
            return ["errMsg": "readdir:ok", "files": files]
        } catch {
            return ["errMsg": "readdir:fail \(error.localizedDescription)"]
        }
    }

    public func unlink(path: String) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "unlink:fail permission denied"]
        }
        do {
            try FileManager.default.removeItem(at: url)
            return ["errMsg": "unlink:ok"]
        } catch {
            return ["errMsg": "unlink:fail \(error.localizedDescription)"]
        }
    }

    public func copyFile(srcPath: String, destPath: String) -> [String: Any] {
        guard let src = resolve(srcPath),
              case .local(let destURL, true) = resolve(destPath) else {
            return ["errMsg": "copyFile:fail invalid path"]
        }
        do {
            try FileManager.default.createDirectory(at: destURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            switch src {
            case .local(let srcURL, _):
                if FileManager.default.fileExists(atPath: destURL.path) {
                    try FileManager.default.removeItem(at: destURL)
                }
                try FileManager.default.copyItem(at: srcURL, to: destURL)
            case .package(let pkgPath):
                guard let data = packageRead(pkgPath) else {
                    return ["errMsg": "copyFile:fail no such file"]
                }
                try data.write(to: destURL, options: .atomic)
            }
            return ["errMsg": "copyFile:ok"]
        } catch {
            return ["errMsg": "copyFile:fail \(error.localizedDescription)"]
        }
    }

    public func rename(oldPath: String, newPath: String) -> [String: Any] {
        guard case .local(let oldURL, true) = resolve(oldPath),
              case .local(let newURL, true) = resolve(newPath) else {
            return ["errMsg": "rename:fail permission denied"]
        }
        do {
            try FileManager.default.createDirectory(at: newURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: newURL.path) {
                try FileManager.default.removeItem(at: newURL)
            }
            try FileManager.default.moveItem(at: oldURL, to: newURL)
            return ["errMsg": "rename:ok"]
        } catch {
            return ["errMsg": "rename:fail \(error.localizedDescription)"]
        }
    }

    public func saveFile(tempFilePath: String, filePath: String?) -> [String: Any] {
        let destWx: String
        if let fp = filePath, !fp.isEmpty {
            destWx = fp
        } else {
            let ext = URL(fileURLWithPath: tempFilePath).pathExtension
            let suffix = ext.isEmpty ? "" : ".\(ext)"
            destWx = "wxfile://store_\(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16))\(suffix)"
        }
        let copyRes = copyFile(srcPath: tempFilePath, destPath: destWx)
        if (copyRes["errMsg"] as? String)?.hasSuffix(":ok") == true {
            return ["errMsg": "saveFile:ok", "savedFilePath": destWx]
        }
        return ["errMsg": "saveFile:fail \(copyRes["errMsg"] ?? "unknown")"]
    }

    public func getSavedFileList() -> [String: Any] {
        let fm = FileManager.default
        let names = (try? fm.contentsOfDirectory(atPath: storeDir.path)) ?? []
        let list: [[String: Any]] = names.compactMap { name in
            let url = storeDir.appendingPathComponent(name)
            let attrs = try? fm.attributesOfItem(atPath: url.path)
            let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
            let createTime = Int((attrs?[.creationDate] as? Date)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)
            return ["filePath": "wxfile://\(name)", "size": size, "createTime": createTime]
        }
        return ["errMsg": "getSavedFileList:ok", "fileList": list]
    }

    public func getSavedFileInfo(filePath: String) -> [String: Any] {
        guard case .local(let url, _) = resolve(filePath),
              let attrs = try? FileManager.default.attributesOfItem(atPath: url.path) else {
            return ["errMsg": "getSavedFileInfo:fail file not exist"]
        }
        let size = (attrs[.size] as? NSNumber)?.intValue ?? 0
        let createTime = Int((attrs[.creationDate] as? Date)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)
        return ["errMsg": "getSavedFileInfo:ok", "size": size, "createTime": createTime]
    }

    public func removeSavedFile(filePath: String) -> [String: Any] {
        let res = unlink(path: filePath)
        if (res["errMsg"] as? String)?.hasSuffix(":ok") == true {
            return ["errMsg": "removeSavedFile:ok"]
        }
        return ["errMsg": "removeSavedFile:fail \(res["errMsg"] ?? "unknown")"]
    }

    public func getFileInfo(path: String, digestAlgorithm: String = "md5") -> [String: Any] {
        guard let res = resolve(path) else {
            return ["errMsg": "getFileInfo:fail file not exist"]
        }
        let data: Data? = switch res {
        case .local(let url, _): try? Data(contentsOf: url)
        case .package(let pkgPath): packageRead(pkgPath)
        }
        guard let data else {
            return ["errMsg": "getFileInfo:fail file not exist"]
        }
        let digest: String = if digestAlgorithm.lowercased() == "sha1" {
            Insecure.SHA1.hash(data: data).map { String(format: "%02x", $0) }.joined()
        } else {
            Insecure.MD5.hash(data: data).map { String(format: "%02x", $0) }.joined()
        }
        return ["errMsg": "getFileInfo:ok", "size": data.count, "digest": digest]
    }

    public func truncate(path: String, length: Int) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "truncate:fail permission denied"]
        }
        do {
            let fh = try FileHandle(forUpdating: url)
            defer { try? fh.close() }
            try fh.truncate(atOffset: UInt64(max(0, length)))
            return ["errMsg": "truncate:ok"]
        } catch {
            return ["errMsg": "truncate:fail \(error.localizedDescription)"]
        }
    }

    public func openFd(path: String, flag: String) -> [String: Any] {
        guard case .local(let url, let writable) = resolve(path) else {
            return ["errMsg": "open:fail invalid path"]
        }
        if !writable && (flag.contains("w") || flag.contains("a") || flag.contains("+")) {
            return ["errMsg": "open:fail permission denied"]
        }
        if flag.contains("w") || flag.contains("a") {
            try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            if !FileManager.default.fileExists(atPath: url.path) {
                FileManager.default.createFile(atPath: url.path, contents: nil)
            }
        }
        do {
            let fh = try FileHandle(forUpdating: url)
            if flag.hasPrefix("w") && !flag.contains("+") {
                try fh.truncate(atOffset: 0)
            }
            lock.lock()
            nextFd += 1
            let fd = String(nextFd)
            openFds[fd] = fh
            lock.unlock()
            return ["errMsg": "open:ok", "fd": fd]
        } catch {
            return ["errMsg": "open:fail \(error.localizedDescription)"]
        }
    }

    public func closeFd(fd: String) -> [String: Any] {
        lock.lock()
        let fh = openFds.removeValue(forKey: fd)
        lock.unlock()
        guard let fh else { return ["errMsg": "close:fail bad file descriptor"] }
        try? fh.close()
        return ["errMsg": "close:ok"]
    }

    public func readFd(fd: String, length: Int, position: Int?) -> [String: Any] {
        lock.lock()
        let fh = openFds[fd]
        lock.unlock()
        guard let fh else { return ["errMsg": "read:fail bad file descriptor"] }
        do {
            if let pos = position, pos >= 0 {
                try fh.seek(toOffset: UInt64(pos))
            }
            let data = try fh.read(upToCount: max(0, length)) ?? Data()
            return [
                "errMsg": "read:ok",
                "bytesRead": data.count,
                "__nativeBuffers__": [["key": "arrayBuffer", "base64": data.base64EncodedString()]]
            ]
        } catch {
            return ["errMsg": "read:fail \(error.localizedDescription)"]
        }
    }

    public func writeFd(fd: String, dataString: String?, nativeBuffers: [[String: Any]]?, encoding: String?, position: Int?) -> [String: Any] {
        lock.lock()
        let fh = openFds[fd]
        lock.unlock()
        guard let fh else { return ["errMsg": "write:fail bad file descriptor"] }
        let payload: Data
        if let buf = nativeBuffers?.first, let b64 = buf["base64"] as? String, let d = Data(base64Encoded: b64) {
            payload = d
        } else if let str = dataString {
            payload = encodeString(str, encoding: encoding ?? "utf8")
        } else {
            payload = Data()
        }
        do {
            if let pos = position, pos >= 0 {
                try fh.seek(toOffset: UInt64(pos))
            }
            try fh.write(contentsOf: payload)
            return ["errMsg": "write:ok", "bytesWritten": payload.count]
        } catch {
            return ["errMsg": "write:fail \(error.localizedDescription)"]
        }
    }

    public func fstatFd(fd: String) -> [String: Any] {
        lock.lock()
        let fh = openFds[fd]
        lock.unlock()
        guard let fh else { return ["errMsg": "fstat:fail bad file descriptor"] }
        let cur = (try? fh.offset()) ?? 0
        let end = (try? fh.seekToEnd()) ?? 0
        try? fh.seek(toOffset: cur)
        let now = Int(Date().timeIntervalSince1970)
        return [
            "errMsg": "fstat:ok",
            "stats": ["mode": 0o100644, "size": Int(end), "lastAccessedTime": now, "lastModifiedTime": now]
        ]
    }

    public func ftruncateFd(fd: String, length: Int) -> [String: Any] {
        lock.lock()
        let fh = openFds[fd]
        lock.unlock()
        guard let fh else { return ["errMsg": "ftruncate:fail bad file descriptor"] }
        do {
            try fh.truncate(atOffset: UInt64(max(0, length)))
            return ["errMsg": "ftruncate:ok"]
        } catch {
            return ["errMsg": "ftruncate:fail \(error.localizedDescription)"]
        }
    }

    public func readCompressedFile(path: String, compressionAlgorithm: String) -> [String: Any] {
        guard let res = resolve(path) else {
            return ["errMsg": "readCompressedFile:fail no such file"]
        }
        let rawData: Data? = switch res {
        case .local(let url, _): try? Data(contentsOf: url)
        case .package(let pkgPath): packageRead(pkgPath)
        }
        guard let data = rawData else {
            return ["errMsg": "readCompressedFile:fail no such file"]
        }
        let algo = compressionAlgorithm.lowercased()
        let decompressed: Data? = (algo == "br" || algo == "brotli") ? decompressBrotli(data) : data
        guard let out = decompressed else {
            return ["errMsg": "readCompressedFile:fail decompress failed"]
        }
        return [
            "errMsg": "readCompressedFile:ok",
            "__nativeBuffers__": [["key": "data", "base64": out.base64EncodedString()]]
        ]
    }

    // MARK: - Helpers

    private func fileStatDict(url: URL, isDir: Bool) -> [String: Any] {
        let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
        let size = isDir ? 0 : ((attrs?[.size] as? NSNumber)?.intValue ?? 0)
        let mtime = Int((attrs?[.modificationDate] as? Date)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970)
        return [
            "mode": isDir ? 0o040755 : 0o100644,
            "size": size,
            "lastAccessedTime": mtime,
            "lastModifiedTime": mtime
        ]
    }

    private func decodeData(_ data: Data, encoding: String) -> String? {
        switch encoding {
        case "utf8", "utf-8": return String(data: data, encoding: .utf8)
        case "ascii": return String(data: data, encoding: .ascii)
        case "latin1", "binary": return String(data: data, encoding: .isoLatin1)
        case "base64": return data.base64EncodedString()
        case "hex": return data.map { String(format: "%02x", $0) }.joined()
        default: return String(data: data, encoding: .utf8)
        }
    }

    private func encodeString(_ str: String, encoding: String) -> Data {
        switch encoding.lowercased() {
        case "base64": return Data(base64Encoded: str) ?? Data()
        case "ascii": return str.data(using: .ascii) ?? Data(str.utf8)
        case "latin1", "binary": return str.data(using: .isoLatin1) ?? Data(str.utf8)
        case "hex":
            var out = Data()
            var idx = str.startIndex
            while idx < str.endIndex {
                let next = str.index(idx, offsetBy: 2, limitedBy: str.endIndex) ?? str.endIndex
                if let byte = UInt8(str[idx..<next], radix: 16) { out.append(byte) }
                idx = next
            }
            return out
        default: return Data(str.utf8)
        }
    }

    private func decompressBrotli(_ input: Data) -> Data? {
        guard !input.isEmpty else { return Data() }
        return input.withUnsafeBytes { rawBuf -> Data? in
            guard let srcPtr = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return nil }
            var capacity = max(65_536, input.count * 6)
            for _ in 0..<4 {
                var dst = Data(count: capacity)
                let decodedCount = dst.withUnsafeMutableBytes { dstRaw -> Int in
                    guard let dstPtr = dstRaw.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                    return compression_decode_buffer(dstPtr, capacity, srcPtr, input.count, nil, COMPRESSION_BROTLI)
                }
                if decodedCount > 0 && decodedCount < capacity {
                    dst.count = decodedCount
                    return dst
                }
                capacity *= 2
            }
            return nil
        }
    }
}

#if canImport(WebKit)
/// Serves `wxfile://` local/temp/saved files directly to `WKWebView` `<image>`/`<video>`/`<audio>` tags.
public final class MiniProgramWxFileSchemeHandler: NSObject, WKURLSchemeHandler {
    private let fileSystem: MiniProgramFileSystem
    private let lock = NSLock()
    private var cancelledTasks = Set<ObjectIdentifier>()

    public init(fileSystem: MiniProgramFileSystem) {
        self.fileSystem = fileSystem
        super.init()
    }

    public func webView(_ webView: WKWebView, start urlSchemeTask: WKURLSchemeTask) {
        let taskID = ObjectIdentifier(urlSchemeTask)
        guard let reqURL = urlSchemeTask.request.url else {
            urlSchemeTask.didFailWithError(NSError(domain: NSURLErrorDomain, code: NSURLErrorBadURL))
            return
        }
        let rawURL = reqURL.absoluteString
        let fs = self.fileSystem
        Task.detached(priority: .userInitiated) { [weak self] in
            guard let self else { return }
            let cancelledBefore: Bool = self.lock.withLock { self.cancelledTasks.contains(taskID) }
            guard !cancelledBefore else { return }
            guard let resolved = fs.resolve(rawURL),
                  case .local(let fileURL, _) = resolved,
                  let data = try? Data(contentsOf: fileURL) else {
                let err = NSError(domain: NSURLErrorDomain, code: NSURLErrorFileDoesNotExist)
                await MainActor.run {
                    let stillCancelled = self.lock.withLock { self.cancelledTasks.contains(taskID) }
                    guard !stillCancelled else { return }
                    urlSchemeTask.didFailWithError(err)
                }
                return
            }
            let mime = Self.mimeType(for: fileURL.pathExtension)
            let response = HTTPURLResponse(
                url: reqURL,
                statusCode: 200,
                httpVersion: "HTTP/1.1",
                headerFields: [
                    "Content-Type": mime,
                    "Content-Length": String(data.count),
                    "Access-Control-Allow-Origin": "*"
                ]
            )!
            await MainActor.run {
                let stillCancelled = self.lock.withLock { self.cancelledTasks.contains(taskID) }
                guard !stillCancelled else { return }
                urlSchemeTask.didReceive(response)
                urlSchemeTask.didReceive(data)
                urlSchemeTask.didFinish()
            }
        }
    }

    public func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {
        let taskID = ObjectIdentifier(urlSchemeTask)
        lock.withLock {
            _ = cancelledTasks.insert(taskID)
        }
    }

    private static func mimeType(for ext: String) -> String {
        switch ext.lowercased() {
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "svg": return "image/svg+xml"
        case "mp4": return "video/mp4"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "json": return "application/json"
        default: return "application/octet-stream"
        }
    }
}
#endif
