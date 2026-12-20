import Compression
import CryptoKit
import Darwin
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
        let safeApp: String
        if appId.isEmpty { safeApp = "default_app" }
        else if appId.range(of: "^[a-zA-Z0-9_-]{1,128}$", options: .regularExpression) != nil {
            safeApp = appId
        } else {
            let digest = SHA256.hash(data: Data(appId.utf8))
            safeApp = "opaque-" + digest.map { String(format: "%02x", $0) }.joined()
        }
        return accountRootDirectory(accountUsername: accountUsername)
            .appendingPathComponent(safeApp, isDirectory: true)
    }

    public func get(storageId: Int = 0, key: String) -> StoredEntry? {
        lock.lock()
        defer { lock.unlock() }
        return buckets[String(storageId)]?[key]
    }

    @discardableResult
    public func set(storageId: Int = 0, key: String, data: String, dataType: String) -> Bool {
        setBatch(storageId: storageId, values: [(key, data, dataType)])
    }

    func setBatch(storageId: Int, values: [(String, String, String)],
                  resetting: Bool = false, deleting: Set<String> = [], durable: Bool = false) -> Bool {
        guard !values.isEmpty || resetting || !deleting.isEmpty, values.count <= 10_000 else { return false }
        return lock.withLock {
            let bid = String(storageId)
            var next = resetting ? [:] : buckets[bid] ?? [:]
            for key in deleting { next.removeValue(forKey: key) }
            for (key, content, type) in values {
                guard !key.isEmpty, key.utf8.count <= 1024, type.utf8.count <= 64,
                      content.utf8.count <= 1_048_576 else { return false }
                next[key] = StoredEntry(data: content, dataType: type)
            }
            var total = 0
            for (bucket, entries) in buckets where bucket != bid {
                total += entries.reduce(0) { $0 + $1.key.utf8.count + $1.value.data.utf8.count }
            }
            for (key, value) in next {
                total += key.utf8.count + value.data.utf8.count
                guard total <= maxBytes else { return false }
            }
            let previous = buckets[bid]
            buckets[bid] = next
            if durable {
                // A lifecycle save only succeeds once its atomic replacement
                // has completed. Retain earlier buffered writes on failure.
                guard saveLocked() else { buckets[bid] = previous; return false }
                saveWorkItem?.cancel()
                saveWorkItem = nil
            } else {
                scheduleSaveLocked()
            }
            return true
        }
    }

    func getBatch(storageId: Int, keys: [String]) -> [[String: String]]? {
        guard keys.count <= 10_000 else { return nil }
        return lock.withLock {
            let bucket = buckets[String(storageId)]
            var size = 0
            var rows: [[String: String]] = []
            for key in keys {
                guard let e = bucket?[key] else { rows.append([:]); continue }
                size += e.data.utf8.count
                guard size <= maxBytes else { return nil }
                rows.append(["data": e.data, "dataType": e.dataType])
            }
            return rows
        }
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

    @discardableResult
    public func clearAll() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        buckets.removeAll()
        saveWorkItem?.cancel()
        saveWorkItem = nil
        guard FileManager.default.fileExists(atPath: fileURL.path) else { return true }
        do { try FileManager.default.removeItem(at: fileURL); return true }
        catch { return false }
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

    func flushPendingWrites() {
        lock.withLock {
            guard let pending = saveWorkItem else { return }
            pending.cancel()
            saveWorkItem = nil
            saveLocked()
        }
    }

    public func flushSync() {
        lock.withLock {
            saveWorkItem?.cancel()
            saveWorkItem = nil
            saveLocked()
        }
    }

    @discardableResult
    private func saveLocked() -> Bool {
        do {
            try JSONEncoder().encode(buckets).write(to: fileURL, options: .atomic)
            return true
        } catch { return false }
    }

    private func scheduleSaveLocked() {
        saveWorkItem?.cancel()
        // Serialize snapshots with clearAll/flushSync; an old delayed write
        // must never recreate data that was explicitly cleared.
        let work = DispatchWorkItem { [self] in
            lock.withLock {
                if saveWorkItem != nil { saveLocked() }
                saveWorkItem = nil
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
    private struct Descriptor {
        let handle: FileHandle
        let readable: Bool
        let writable: Bool
        let append: Bool
    }
    private var openFds: [String: Descriptor] = [:]
    // Buffer URLs are opaque, read-only capabilities. Their backing directory
    // is not in any writable wxfile tree, even for another instance of this app.
    private let bufferLock = NSLock()
    private let bufferDirectory = FileManager.default.temporaryDirectory
        .appendingPathComponent("mp-buffers-" + UUID().uuidString, isDirectory: true)
    private var buffers: [String: (file: URL, count: Int)] = [:]
    private static let maxTransfer = 10 * 1024 * 1024
    static let maxFileSize = 200 * 1024 * 1024
    private let fileQueue = DispatchQueue(label: "dev.agentwechat.miniprogram.file", qos: .userInitiated)
    private var generation: UInt64 = 0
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
        let suffix = ext.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        let cleanExt = suffix.utf8.count <= 16 && suffix.utf8.allSatisfy {
            (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
        } ? suffix : "tmp"
        let name = "tmp_\(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).\(cleanExt.isEmpty ? "tmp" : cleanExt)"
        return ("wxfile://\(name)", tempDir.appendingPathComponent(name))
    }

    deinit { discardBuffers() }

    private func discardBuffers() {
        bufferLock.withLock {
            if !buffers.isEmpty { try? FileManager.default.removeItem(at: bufferDirectory) }
            buffers.removeAll()
        }
    }

    private func createBufferURL(_ data: Data) -> String? {
        guard data.count <= Self.maxTransfer else { return nil }
        let ext: String
        if data.starts(with: [137,80,78,71,13,10,26,10]) { ext = "png" }
        else if data.starts(with: [0xff,0xd8,0xff]) { ext = "jpg" }
        else if data.starts(with: "GIF8".utf8) { ext = "gif" }
        else if data.starts(with: "RIFF".utf8), data.dropFirst(8).starts(with: "WEBP".utf8) { ext = "webp" }
        else if data.dropFirst(4).starts(with: "ftyp".utf8) { ext = "mp4" }
        else { ext = "bin" }
        return bufferLock.withLock {
            guard buffers.count < 128, buffers.values.reduce(data.count, { $0 + $1.count }) <= 32 * 1024 * 1024 else {
                return nil
            }
            let name = UUID().uuidString.lowercased() + "." + ext
            let path = "wxfile://buffer/" + name
            let url = bufferDirectory.appendingPathComponent(name)
            do {
                try FileManager.default.createDirectory(at: bufferDirectory, withIntermediateDirectories: true,
                                                        attributes: [.posixPermissions: 0o700])
                try data.write(to: url, options: [.atomic])
                buffers[path] = (url, data.count)
                return path
            } catch {
                if buffers.isEmpty { try? FileManager.default.removeItem(at: bufferDirectory) }
                return nil
            }
        }
    }

    private func revokeBufferURL(_ path: String) -> Bool {
        bufferLock.withLock {
            guard let entry = buffers[path] else { return false }
            do { try FileManager.default.removeItem(at: entry.file) } catch { return false }
            buffers.removeValue(forKey: path)
            if buffers.isEmpty { try? FileManager.default.removeItem(at: bufferDirectory) }
            return true
        }
    }

    /// Both the desktop JSAPI branch and iOS NativeGlobal share these limits.
    func bufferOperation(_ event: String, _ p: [String: Any]) -> [String: Any] {
        let failure = ["errMsg": "\(event):fail invalid buffer, encoding or quota"]
        let format = (p["format"] as? String ?? "utf8").lowercased()
        if event == "revokeBufferURL" {
            guard let key = p["bufferId"] as? String, key.utf8.count <= 256 else { return failure }
            let removed = revokeBufferURL(key)
            return ["errMsg": "\(event):ok", "result": removed ? 0 : 1]
        }
        if event == "encodeArrayBufferSync" {
            guard let string = p["data"] as? String, string.utf8.count <= 2 * Self.maxTransfer,
                  let bytes = Self.payload(string, nil, format), bytes.count <= Self.maxTransfer else { return failure }
            return ["errMsg": "\(event):ok", "__nativeBuffers__": [["key":"buffer", "base64":bytes.base64EncodedString()]]]
        }
        let field = event == "createBufferURL" ? "buffer" : "data"
        guard let entries = p["__nativeBuffers__"] as? [[String:Any]],
              let raw = entries.first(where: { $0["key"] as? String == field })?["base64"] as? String,
              raw.utf8.count <= 14_000_000, let data = Data(base64Encoded: raw),
              data.count <= Self.maxTransfer else { return failure }
        if event == "createBufferURL", let url = createBufferURL(data) {
            return ["errMsg": "\(event):ok", "bufferURL": url]
        }
        if event == "decodeArrayBufferSync", let text = Self.decodeData(data, encoding: format) {
            return ["errMsg": "\(event):ok", "result": text]
        }
        return failure
    }

    func closeHandles() {
        discardBuffers()
        lock.withLock {
            generation &+= 1
            for entry in openFds.values { try? entry.handle.close() }
            openFds.removeAll()
        }
    }

    @discardableResult
    public func clearAll() -> Bool {
        closeHandles()
        let fm = FileManager.default
        var ok = true
        for dir in [usrDir, tempDir, storeDir, sdkDir] {
            do {
                if fm.fileExists(atPath: dir.path) { try fm.removeItem(at: dir) }
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            } catch { ok = false }
        }
        return ok
    }

    public enum ResolvedPath {
        case local(URL, isWritable: Bool)
        case package(String)
    }

    public func resolve(_ rawPath: String) -> ResolvedPath? {
        let trimmed = rawPath.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 4096, !trimmed.utf8.contains(0) else { return nil }
        if trimmed.hasPrefix("wxfile://") {
            let rest = String(trimmed.dropFirst("wxfile://".count))
            if rest.hasPrefix("buffer/") {
                return bufferLock.withLock { buffers[trimmed].map { .local($0.file, isWritable: false) } }
            }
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
            if (try? url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink) == true { return nil }
        }
        return url
    }

    // The base library matches the exact invoked name (including fs_ and Sync)
    // before running success/fail. The storage primitives keep canonical names.
    private static let fileAPIs: Set<String> = [
        "access","stat","readFile","writeFile","appendFile","fs_appendFile","mkdir","rmdir","readdir",
        "unlink","copyFile","fs_copyFile","fs_rename","rename","saveFile","truncate","open","close",
        "read","write","fstat","ftruncate","readCompressedFile"
    ]
    static func handles(_ event: String) -> Bool {
        if event.hasSuffix("Sync") { return fileAPIs.contains(String(event.dropLast(4))) }
        return fileAPIs.contains(event) || ["getSavedFileList","getSavedFileInfo","removeSavedFile","getFileInfo","readZipEntry","unzip"].contains(event)
    }

    func dispatch(_ event: String, json: String, game: Bool = false, reply: @escaping @Sendable (String) -> Void) {
        let stamp = lock.withLock { generation }
        fileQueue.async { [weak self] in
            guard let self, self.lock.withLock({ self.generation == stamp }) else { return }
            let params = (try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any] ?? [:]
            #if canImport(WebKit) && canImport(SwiftUI)
            if game {
                let value = MiniGameFiles.reply(event, params, on: self, synchronous: false)
                guard self.lock.withLock({ self.generation == stamp }) else { return }
                reply(value ?? #"{"errMsg":"\#(event):fail local file unavailable"}"#)
                return
            }
            #endif
            let value = self.perform(event, params)
            guard self.lock.withLock({ self.generation == stamp }) else { return }
            if let data = try? JSONSerialization.data(withJSONObject: value) {
                reply(String(decoding: data, as: UTF8.self))
            } else {
                reply(#"{"errMsg":"\#(event):fail invalid file result"}"#)
            }
        }
    }

    #if canImport(WebKit) && canImport(SwiftUI)
    /// Use the same per-session serial queue as asynchronous file calls. Do
    /// not hold the main actor or let a cancelled invocation strand WebKit.
    func gameFileReply(_ request: String) async -> String? {
        let stamp = lock.withLock { generation }
        return await withCheckedContinuation { continuation in
            fileQueue.async { [weak self] in
                guard let self, self.lock.withLock({ self.generation == stamp }) else {
                    continuation.resume(returning: nil)
                    return
                }
                let result = MiniGameFiles.perform(request, on: self)
                continuation.resume(returning: self.lock.withLock { self.generation == stamp } ? result : nil)
            }
        }
    }
    #endif

    func perform(_ event: String, _ p: [String: Any], readLimit: Int? = nil) -> [String: Any] {
        var method = event.hasSuffix("Sync") ? String(event.dropLast(4)) : event
        if method.hasPrefix("fs_") { method.removeFirst(3) }
        let path = p["filePath"] as? String ?? ""
        let fd = p["fd"] as? String ?? ""
        let recursive = p["recursive"] as? Bool == true
        let encoding = p["encoding"] as? String
        let position = p["position"] as? Int
        let length = p["length"] as? Int
        let offset = p["offset"] as? Int ?? 0
        let buffers = p["__nativeBuffers__"] as? [[String: Any]]
        for key in ["position", "offset", "length"] {
            if let number = p[key], !(number is NSNull), number as? Int == nil {
                return ["errMsg": "\(event):fail invalid \(key)"]
            }
        }
        var out: [String: Any]
        switch method {
        case "access": out = access(path: p["path"] as? String ?? "")
        case "stat": out = stat(path: p["path"] as? String ?? "", recursive: recursive)
        case "readFile":
            out = readFile(path: path, encoding: encoding, position: position, length: length, readLimit: readLimit)
        case "writeFile", "appendFile":
            out = writeFile(path:path, dataString:p["data"] as? String, nativeBuffers:buffers,
                            encoding:encoding, append:method == "appendFile")
        case "mkdir": out = mkdir(path:p["dirPath"] as? String ?? "", recursive:recursive)
        case "rmdir": out = rmdir(path:p["dirPath"] as? String ?? "", recursive:recursive)
        case "readdir": out = readdir(path:p["dirPath"] as? String ?? "")
        case "unlink": out = unlink(path:path)
        case "copyFile": out = copyFile(srcPath:p["srcPath"] as? String ?? "", destPath:p["destPath"] as? String ?? "")
        case "rename": out = rename(oldPath:p["oldPath"] as? String ?? "", newPath:p["newPath"] as? String ?? "")
        case "saveFile": out = saveFile(tempFilePath:p["tempFilePath"] as? String ?? "", filePath:p["filePath"] as? String)
        case "getSavedFileList": out = getSavedFileList()
        case "getSavedFileInfo": out = getSavedFileInfo(filePath:path)
        case "removeSavedFile": out = removeSavedFile(filePath:path)
        case "unzip", "readZipEntry":
            let source = method == "unzip" ? (p["zipFilePath"] as? String ?? "") : path
            do {
                let bytes: Data
                switch resolve(source) {
                case .local(let url,_):
                    guard let size = try url.resourceValues(forKeys:[.fileSizeKey]).fileSize,
                          size <= MiniProgramArchive.limit else { throw MiniProgramArchive.Failure.tooLarge }
                    bytes = try Data(contentsOf:url, options:.mappedIfSafe)
                case .package(let key):
                    guard let data = packageRead(key) else { throw MiniProgramArchive.Failure.notFound }
                    bytes = data
                case nil: throw MiniProgramArchive.Failure.notFound
                }
                let archive = try MiniProgramArchive(bytes)
                if method == "unzip" {
                    let dest = p["targetDirectory"] as? String ?? p["targetPath"] as? String ?? ""
                    guard case .local(let url,true) = resolve(dest) else { throw MiniProgramArchive.Failure.invalidPath }
                    try archive.extract(into:url, stagingRoot:rootDir)
                    out = ["errMsg":"unzip:ok"]
                } else {
                    out = try archive.entries(p["entries"],encoding:encoding)
                }
            } catch let error as MiniProgramArchive.Failure { out = ["errMsg":"\(event):fail \(error.rawValue)"] }
              catch { out = ["errMsg":"\(event):fail cannot read or extract archive"] }
        case "getFileInfo": out = getFileInfo(path:path, digestAlgorithm:p["digestAlgorithm"] as? String ?? "md5")
        case "truncate": out = truncate(path:path, length:length ?? 0)
        case "open": out = openFd(path:path, flag:p["flag"] as? String ?? "r")
        case "close": out = closeFd(fd:fd)
        case "read":
            let capacity = p["bufferCapacity"] as? Int ?? (buffers?.first?["base64"] as? String)
                .flatMap { Data(base64Encoded:$0)?.count }
            out = readFd(fd:fd, length:length ?? 0, position:position, offset:offset, capacity:capacity)
        case "write":
            out = writeFd(fd:fd, dataString:p["data"] as? String, nativeBuffers:buffers, encoding:encoding,
                          position:position, offset:offset, length:length)
        case "fstat": out = fstatFd(fd:fd)
        case "ftruncate": out = ftruncateFd(fd:fd, length:length ?? 0)
        case "readCompressedFile":
            out = readCompressedFile(path:path, compressionAlgorithm:p["compressionAlgorithm"] as? String ?? "br")
        default: return ["errMsg":"\(event):fail unsupported"]
        }
        guard let message = out["errMsg"] as? String, let colon = message.firstIndex(of: ":") else {
            return ["errMsg":"\(event):fail missing status"]
        }
        out["errMsg"] = event + message[colon...]
        return out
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
        readFile(path: path, encoding: encoding, position: position, length: length, readLimit: nil)
    }

    private func readFile(path: String, encoding: String?, position: Int?, length: Int?, readLimit: Int?) -> [String:
        Any]
    {
        guard let res = resolve(path) else {
            return ["errMsg": "readFile:fail no such file or directory, open '\(path)'", "errno": 1300002]
        }
        let rawData: Data?
        var start = position ?? 0
        switch res {
        case .local(let url, _):
            if let readLimit {
                guard let info = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
                    info.isRegularFile == true, let size = info.fileSize, (0...size).contains(start),
                    (length ?? 0) >= 0, let file = try? FileHandle(forReadingFrom: url)
                else { return ["errMsg": "readFile:fail invalid file or offset"] }
                defer { try? file.close() }
                let count = min(length ?? size, size - start)
                guard count <= readLimit else { return ["errMsg": "readFile:fail read too large"] }
                do {
                    try file.seek(toOffset: UInt64(start))
                    rawData = try file.read(upToCount: count) ?? Data()
                    start = 0
                } catch { return ["errMsg": "readFile:fail read error"] }
            } else {
                rawData = try? Data(contentsOf: url)
            }
        case .package(let pkgPath): rawData = packageRead(pkgPath)
        }
        guard var data = rawData else {
            return ["errMsg": "readFile:fail no such file or directory, open '\(path)'", "errno": 1300002]
        }
        guard start >= 0, start <= data.count, (length ?? 0) >= 0 else {
            return ["errMsg": "readFile:fail invalid position or length", "errno": 1300022]
        }
        let count = min(length ?? data.count, data.count - start)
        if let readLimit, count > readLimit { return ["errMsg": "readFile:fail read too large"] }
        if start != 0 || count != data.count { data = data.subdata(in: start..<(start + count)) }
        if let enc = encoding?.lowercased(), !enc.isEmpty {
            if let str = Self.decodeData(data, encoding: enc) {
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
        guard let payload = Self.payload(dataString, nativeBuffers, encoding), payload.count <= Self.maxFileSize else {
            return ["errMsg": "writeFile:fail invalid data or encoding"]
        }
        do {
            try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            if append, FileManager.default.fileExists(atPath: url.path) {
                let fh = try FileHandle(forWritingTo: url)
                defer { try? fh.close() }
                let end = try fh.seekToEnd()
                guard end <= Self.maxFileSize, payload.count <= Self.maxFileSize - Int(end) else {
                    return ["errMsg":"appendFile:fail file too large"]
                }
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

    /// Check before starting the transfer and again during publication. Never
    /// replace a directory or silently turn a rejected explicit path into a temp file.
    func downloadDestination(_ path: String) -> URL? {
        guard !path.hasSuffix("/"), path == path.trimmingCharacters(in: .whitespacesAndNewlines),
              case .local(let url, true) = resolve(path), !isRoot(url) else { return nil }
        if FileManager.default.fileExists(atPath: url.path),
           (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) != true { return nil }
        return url
    }

    func publishDownload(_ location: URL, path: String?, ext: String) throws -> (path: String, size: Int) {
        guard let size = try location.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              (0...Self.maxFileSize).contains(size) else { throw CocoaError(.fileWriteOutOfSpace) }
        let target = path.flatMap { $0.isEmpty ? nil : $0 } ?? makeTempPath(ext: ext).wxPath
        guard let url = downloadDestination(target) else { throw CocoaError(.fileWriteInvalidFileName) }
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let data = try Data(contentsOf: location, options: .mappedIfSafe)
        guard data.count == size else { throw CocoaError(.fileReadCorruptFile) }
        try data.write(to: url, options: .atomic)
        return (target, size)
    }

    private func isRoot(_ url: URL) -> Bool {
        [usrDir, tempDir, storeDir, sdkDir].contains { $0.standardizedFileURL.path == url.standardizedFileURL.path }
    }

    public func rmdir(path: String, recursive: Bool) -> [String: Any] {
        guard case .local(let url, true) = resolve(path) else {
            return ["errMsg": "rmdir:fail permission denied"]
        }
        let fm = FileManager.default
        guard !isRoot(url), (try? url.resourceValues(forKeys:[.isDirectoryKey]).isDirectory) == true else {
            return ["errMsg": "rmdir:fail invalid directory"]
        }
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
        guard !isRoot(url), (try? url.resourceValues(forKeys:[.isDirectoryKey]).isDirectory) != true else {
            return ["errMsg": "unlink:fail is a directory"]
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
                guard srcURL.standardizedFileURL != destURL.standardizedFileURL,
                      (try? srcURL.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else {
                    return ["errMsg": "copyFile:fail invalid source"]
                }
                // Never discard a previous destination if reading the source failed.
                try Data(contentsOf: srcURL, options: .mappedIfSafe).write(to: destURL, options: .atomic)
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
            guard !isRoot(oldURL), !isRoot(newURL), Darwin.rename(oldURL.path, newURL.path) == 0 else {
                return ["errMsg": "rename:fail cannot move file"]
            }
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
        guard case .local(let url, true) = resolve(path), (0...Self.maxFileSize).contains(length) else {
            return ["errMsg": "truncate:fail permission denied or invalid length"]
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
        guard case .local(let url, let writable) = resolve(path), !isRoot(url),
              ["r","r+","w","w+","wx","wx+","a","a+","ax","ax+","as","as+"].contains(flag) else {
            return ["errMsg": "open:fail invalid path or flag"]
        }
        let read = flag.hasPrefix("r") || flag.contains("+")
        let write = !flag.hasPrefix("r") || flag.contains("+")
        let append = flag.hasPrefix("a")
        guard writable || !write else { return ["errMsg":"open:fail permission denied"] }
        var flags = O_CLOEXEC | O_NOFOLLOW | (write ? (read ? O_RDWR : O_WRONLY) : O_RDONLY)
        if !flag.hasPrefix("r") { flags |= O_CREAT }
        if flag.hasPrefix("w") { flags |= O_TRUNC }
        if append { flags |= O_APPEND }
        if flag.contains("x") { flags |= O_EXCL }
        if flag.contains("s") { flags |= O_SYNC }
        return lock.withLock {
            guard openFds.count < 128 else { return ["errMsg":"open:fail too many files"] }
            let raw = Darwin.open(url.path, flags, mode_t(0o600))
            guard raw >= 0 else { return ["errMsg":"open:fail \(String(cString: strerror(errno)))"] }
            var status = Darwin.stat()
            guard Darwin.fstat(raw, &status) == 0, status.st_mode & S_IFMT == S_IFREG else {
                Darwin.close(raw)
                return ["errMsg":"open:fail not a file"]
            }
            let fd = String(nextFd)
            nextFd += 1
            openFds[fd] = .init(handle: FileHandle(fileDescriptor: raw, closeOnDealloc: true),
                                readable: read, writable: write, append: append)
            return ["errMsg":"open:ok", "fd":fd]
        }
    }

    public func closeFd(fd: String) -> [String: Any] {
        lock.withLock {
            guard let entry = openFds.removeValue(forKey: fd) else { return ["errMsg":"close:fail bad file descriptor"] }
            do { try entry.handle.close(); return ["errMsg":"close:ok"] }
            catch { return ["errMsg":"close:fail \(error.localizedDescription)"] }
        }
    }

    public func readFd(fd: String, length: Int, position: Int?, offset: Int = 0, capacity: Int? = nil) -> [String: Any] {
        let available = capacity ?? Self.maxTransfer
        guard (0...Self.maxTransfer).contains(available), (0...available).contains(offset),
              (0...(available - offset)).contains(length), (position ?? 0) >= 0 else {
            return ["errMsg":"read:fail invalid buffer range"]
        }
        return lock.withLock {
            guard let entry = openFds[fd], entry.readable else { return ["errMsg":"read:fail bad file descriptor"] }
            var data = Data(count: length)
            let count: Int = length == 0 ? 0 : data.withUnsafeMutableBytes { bytes in
                if let position { return Darwin.pread(entry.handle.fileDescriptor, bytes.baseAddress, length, off_t(position)) }
                return Darwin.read(entry.handle.fileDescriptor, bytes.baseAddress!, length)
            }
            guard count >= 0 else { return ["errMsg":"read:fail read error"] }
            data.count = count
            return ["errMsg":"read:ok", "bytesRead":count,
                    "__nativeBuffers__":[["key":"arrayBuffer","base64":data.base64EncodedString()]]]
        }
    }

    public func writeFd(fd: String, dataString: String?, nativeBuffers: [[String: Any]]?, encoding: String?,
                        position: Int?, offset: Int = 0, length: Int? = nil) -> [String: Any] {
        guard let bytes = Self.payload(dataString, nativeBuffers, encoding),
              (0...bytes.count).contains(offset),
              (0...Self.maxFileSize).contains(position ?? 0) else { return ["errMsg":"write:fail invalid data or position"] }
        let count = length ?? bytes.count - offset
        guard (0...min(bytes.count - offset, Self.maxTransfer)).contains(count) else {
            return ["errMsg":"write:fail invalid length"]
        }
        return lock.withLock {
            guard let entry = openFds[fd], entry.writable else { return ["errMsg":"write:fail bad file descriptor"] }
            let handle = entry.handle.fileDescriptor
            let start = entry.append ? Darwin.lseek(handle, 0, SEEK_END)
                : position.map { off_t($0) } ?? Darwin.lseek(handle, 0, SEEK_CUR)
            guard start >= 0, start <= Self.maxFileSize - count else { return ["errMsg":"write:fail file too large"] }
            let written: Int = count == 0 ? 0 : bytes.withUnsafeBytes { buf in
                let src = buf.baseAddress!.advanced(by: offset)
                if let position, !entry.append { return Darwin.pwrite(handle, src, count, off_t(position)) }
                return Darwin.write(handle, src, count)
            }
            guard written >= 0 else { return ["errMsg":"write:fail write error"] }
            return ["errMsg":"write:ok", "bytesWritten":written]
        }
    }

    public func fstatFd(fd: String) -> [String: Any] {
        lock.withLock {
            var stat = Darwin.stat()
            guard let e = openFds[fd], Darwin.fstat(e.handle.fileDescriptor, &stat) == 0 else {
                return ["errMsg":"fstat:fail bad file descriptor"]
            }
            // The bridge builds Stats from top-level fields, not from result.stats.
            let fields: [String: Any] = ["mode":Int(stat.st_mode), "size":Int(stat.st_size),
                "lastAccessedTime":Int(stat.st_atimespec.tv_sec) * 1000,
                "lastModifiedTime":Int(stat.st_mtimespec.tv_sec) * 1000]
            return fields.merging(["stats":fields, "errMsg":"fstat:ok"]) { old,_ in old }
        }
    }

    public func ftruncateFd(fd: String, length: Int) -> [String: Any] {
        lock.withLock {
            guard let entry = openFds[fd], entry.writable, (0...Self.maxFileSize).contains(length) else {
                return ["errMsg":"ftruncate:fail invalid descriptor or length"]
            }
            do { try entry.handle.truncate(atOffset: UInt64(length)); return ["errMsg":"ftruncate:ok"] }
            catch { return ["errMsg":"ftruncate:fail \(error.localizedDescription)"] }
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
        let decompressed: Data? = (algo == "br" || algo == "brotli") ? Self.decompressBrotli(data, maxBytes: 128 * 1024 * 1024) : nil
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

    static func decodeData(_ data: Data, encoding: String) -> String? {
        switch encoding {
        case "utf8", "utf-8": return String(data: data, encoding: .utf8)
        case "ascii": return String(data: data, encoding: .ascii)
        case "latin1", "binary": return String(data: data, encoding: .isoLatin1)
        case "base64": return data.base64EncodedString()
        case "hex": return data.map { String(format: "%02x", $0) }.joined()
        case "ucs2", "ucs-2", "utf16le", "utf-16le": return String(data:data, encoding:.utf16LittleEndian)
        default: return nil
        }
    }

    private static func payload(_ string: String?, _ buffers: [[String: Any]]?, _ encoding: String?) -> Data? {
        if let buf = buffers?.first(where: { $0["key"] as? String == "data" }), let b64 = buf["base64"] as? String {
            return Data(base64Encoded: b64)
        }
        guard let str = string else { return nil }
        switch encoding?.lowercased() ?? "utf8" {
        case "base64": return Data(base64Encoded: str)
        case "ascii": return str.data(using: .ascii)
        case "latin1", "binary": return str.data(using: .isoLatin1)
        case "ucs2", "ucs-2", "utf16le", "utf-16le": return str.data(using:.utf16LittleEndian)
        case "hex":
            guard str.utf8.count.isMultiple(of: 2), str.utf8.allSatisfy({ $0 < 128 }) else { return nil }
            var out = Data()
            var idx = str.startIndex
            while idx < str.endIndex {
                guard let next = str.index(idx, offsetBy: 2, limitedBy: str.endIndex),
                      let byte = UInt8(str[idx..<next], radix: 16) else { return nil }
                out.append(byte)
                idx = next
            }
            return out
        case "utf-8", "utf8", "": return Data(str.utf8)
        default: return nil
        }
    }

    static func decompressBrotli(_ input: Data, maxBytes: Int = 32 * 1024 * 1024) -> Data? {
        guard !input.isEmpty else { return Data() }
        return input.withUnsafeBytes { rawBuf -> Data? in
            guard let srcPtr = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return nil }
            let limit = maxBytes + 1
            var capacity = min(limit, max(65_536, input.count * 4))
            while capacity <= limit {
                var dst = Data(count: capacity)
                let decodedCount = dst.withUnsafeMutableBytes { dstRaw -> Int in
                    guard let dstPtr = dstRaw.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                    return compression_decode_buffer(dstPtr, capacity, srcPtr, input.count, nil, COMPRESSION_BROTLI)
                }
                if decodedCount > 0 && decodedCount < capacity {
                    dst.count = decodedCount
                    return dst
                }
                if capacity == limit || decodedCount == 0 { break }
                capacity = min(limit, capacity * 2)
            }
            return nil
        }
    }
}

#if canImport(WebKit)
/// Serves `wxfile://` local/temp/saved files directly to `WKWebView` `<image>`/`<video>`/`<audio>` tags.
@MainActor
public final class MiniProgramWxFileSchemeHandler: NSObject, WKURLSchemeHandler {
    private let fileSystem: MiniProgramFileSystem
    private var pending: [ObjectIdentifier: Task<Void, Never>] = [:]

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
        let wantsWasm = urlSchemeTask.request.value(forHTTPHeaderField: "Accept") == "application/wasm"
        let fs = self.fileSystem
        pending[taskID] = Task { @MainActor [weak self] in
            defer { self?.pending.removeValue(forKey: taskID) }
            guard !Task.isCancelled else { return }
            let result = await Task.detached(priority: .userInitiated) { () -> (Data, String)? in
                guard case .local(let file, _)? = fs.resolve(rawURL),
                      let data = try? Data(contentsOf: file, options: .mappedIfSafe) else { return nil }
                if wantsWasm {
                    let wasm = file.pathExtension.lowercased() == "br"
                        ? MiniProgramFileSystem.decompressBrotli(data, maxBytes: 96 * 1024 * 1024)
                        : data
                    guard let wasm, wasm.starts(with: [0x00, 0x61, 0x73, 0x6d]) else { return nil }
                    return (wasm, "wasm")
                }
                return (data, file.pathExtension)
            }.value
            guard !Task.isCancelled, self != nil else { return }
            guard let (data, ext) = result,
                  let response = HTTPURLResponse(url: reqURL, statusCode: 200, httpVersion: "HTTP/1.1",
                    headerFields: ["Content-Type": Self.mimeType(for: ext), "Content-Length": String(data.count),
                                   "Access-Control-Allow-Origin": "*", "Cache-Control": "no-store"]) else {
                urlSchemeTask.didFailWithError(URLError(.fileDoesNotExist))
                return
            }
            urlSchemeTask.didReceive(response)
            guard !Task.isCancelled else { return }
            urlSchemeTask.didReceive(data)
            if !Task.isCancelled { urlSchemeTask.didFinish() }
        }
    }

    public func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {
        pending.removeValue(forKey: ObjectIdentifier(urlSchemeTask))?.cancel()
    }

    private static func mimeType(for ext: String) -> String {
        switch ext.lowercased() {
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "svg": return "image/svg+xml"
        case "mp4": return "video/mp4"
        case "mov": return "video/quicktime"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "json": return "application/json"
        case "wasm": return "application/wasm"
        default: return "application/octet-stream"
        }
    }
}

/// Resolves and serves `cloud://` asset URLs inside MiniProgram `WKWebView`s.
public final class MiniProgramCloudSchemeHandler: NSObject, WKURLSchemeHandler {
    private let resolver: @MainActor (String) async -> URL?
    private var pending: [ObjectIdentifier: Task<Void, Never>] = [:]

    public init(resolver: @escaping @MainActor (String) async -> URL?) {
        self.resolver = resolver
        super.init()
    }

    public func webView(_ webView: WKWebView, start urlSchemeTask: WKURLSchemeTask) {
        let taskID = ObjectIdentifier(urlSchemeTask)
        guard let reqURL = urlSchemeTask.request.url else {
            urlSchemeTask.didFailWithError(NSError(domain: NSURLErrorDomain, code: NSURLErrorBadURL))
            return
        }
        let rawURL = reqURL.absoluteString
        let resolve = self.resolver
        pending[taskID] = Task { @MainActor [weak self] in
            defer { self?.pending.removeValue(forKey: taskID) }
            guard !Task.isCancelled, let resolved = await resolve(rawURL), !Task.isCancelled else {
                if !Task.isCancelled {
                    urlSchemeTask.didFailWithError(URLError(.fileDoesNotExist))
                }
                return
            }
            do {
                let (data, urlResp) = try await URLSession.shared.data(from: resolved)
                guard !Task.isCancelled, self != nil else { return }
                let mime = (urlResp as? HTTPURLResponse)?.mimeType ?? Self.mimeType(for: resolved.pathExtension)
                guard let response = HTTPURLResponse(
                    url: reqURL,
                    statusCode: 200,
                    httpVersion: "HTTP/1.1",
                    headerFields: [
                        "Content-Type": mime,
                        "Content-Length": String(data.count),
                        "Access-Control-Allow-Origin": "*",
                        "Cache-Control": "public, max-age=300",
                    ]
                ) else {
                    urlSchemeTask.didFailWithError(URLError(.cannotDecodeContentData))
                    return
                }
                urlSchemeTask.didReceive(response)
                guard !Task.isCancelled else { return }
                urlSchemeTask.didReceive(data)
                if !Task.isCancelled { urlSchemeTask.didFinish() }
            } catch {
                if !Task.isCancelled { urlSchemeTask.didFailWithError(error) }
            }
        }
    }

    public func webView(_ webView: WKWebView, stop urlSchemeTask: WKURLSchemeTask) {
        pending.removeValue(forKey: ObjectIdentifier(urlSchemeTask))?.cancel()
    }

    private static func mimeType(for ext: String) -> String {
        switch ext.lowercased() {
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "svg": return "image/svg+xml"
        case "mp4": return "video/mp4"
        case "mov": return "video/quicktime"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "json": return "application/json"
        case "wasm": return "application/wasm"
        default: return "application/octet-stream"
        }
    }
}
#endif
