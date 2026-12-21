import Foundation

/// Trusted metadata comes from WxaAppInfo, never from page JS. Network
/// tasks match an exact origin; web-view business domains may include subdomains.
struct MiniProgramNetworkPolicy: Sendable {
    enum Kind { case request, upload, download, socket, business }
    private let metadata: MiniProgramMetadata
    let publicDisplayImages: Bool

    init(_ metadata: MiniProgramMetadata) {
        self.metadata = metadata
        publicDisplayImages = false
    }

    // Only the page renderer uses this initializer. Never grant wx.downloadFile,
    // a worker, or a native media task additional origins based on a display rule.
    init(displaying session: MiniProgramSessionHandle) {
        metadata = session.metadata
        let launch = session.launchInfo
        publicDisplayImages = !launch.isBuiltInDemo && launch.localWxapkgBase64 == nil
            && launch.versionType == 0 && metadata.appVersion > 0
            && metadata.appId == launch.appId && !metadata.appId.isEmpty
    }

    private func origin(_ raw: String, scheme: String) -> (host: String, port: Int)? {
        let value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, !value.contains("*"),
              let url = URL(string: value.contains("://") ? value : "\(scheme)://\(value)"),
              url.scheme?.lowercased() == scheme, let host = url.host?.lowercased(),
              !host.isEmpty, host.count <= 253, !host.contains("%"), !host.hasSuffix("."),
              url.user == nil, url.password == nil, (1...65535).contains(url.port ?? 443),
              url.path.isEmpty || url.path == "/", url.query == nil, url.fragment == nil else { return nil }
        return (host, url.port ?? 443)
    }

    func allows(_ url: URL, for kind: Kind) -> Bool {
        let scheme = kind == .socket ? "wss" : "https"
        guard url.scheme?.lowercased() == scheme, let host = url.host?.lowercased(),
              !host.isEmpty, url.user == nil, url.password == nil,
              !host.contains("*"), !host.contains("%"), !host.hasSuffix(".") else { return false }
        let domains: [String]?
        switch kind {
        case .request: domains = metadata.requestDomains
        case .upload: domains = metadata.uploadDomains
        case .download: domains = metadata.downloadDomains
        case .socket: domains = metadata.wsRequestDomains
        case .business:
            if host == "mp.weixin.qq.com", (url.port ?? 443) == 443,
               url.path == "/s" || url.path.hasPrefix("/s/") { return true }
            // First-party WeChat / TenPay pages that official mini programs embed as <web-view>
            // (账单明细、客服、交易问题等).
            if (url.port ?? 443) == 443,
               ["tenpay.wechatpay.cn", "payapp.wechatpay.cn", "wx.tenpay.com", "payapp.weixin.qq.com",
                "pay.weixin.qq.com", "kf.qq.com", "weixin110.qq.com", "support.weixin.qq.com"].contains(host) { return true }
            domains = metadata.bizDomains
        }
        return (domains ?? []).contains { raw in
            guard let entry = origin(raw, scheme: scheme), (url.port ?? 443) == entry.port else { return false }
            return host == entry.host || (kind == .business && entry.host.contains(".") && host.hasSuffix("." + entry.host))
        }
    }

    // Fonts and media still require canonical download origins. Never interpolate an entire
    // metadata entry (or a page-supplied string) into a policy directive.
    var pageDownloadOrigins: [String] {
        let origins: Set<String> = Set((metadata.downloadDomains ?? []).compactMap { value in
            guard let (host, port) = origin(value, scheme: "https"),
                  host.utf8.allSatisfy({ (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 46 })
            else { return nil }
            return "https://\(host)" + (port == 443 ? "" : ":\(port)")
        })
        return origins.sorted()
    }

    var pageContentPolicy: String {
        let local = "wxapp: wxfile: data: blob:"
        let origins = pageDownloadOrigins
        let media = ([local] + origins).joined(separator:" ")
        // On older iOS versions the view library prefixes remote WebP URLs with
        // "webp". Keep this alias image-only and scoped to the same verified origins.
        let images = ([publicDisplayImages ? local + " https:" : media] + origins.map { "webp" + $0 })
            .joined(separator: " ")
        return [
            // Release builds of the view library expand //image paths to HTTP.
            // Upgrade before matching CSP; never add plaintext transport.
            "upgrade-insecure-requests", "default-src 'none'", "base-uri 'none'", "form-action 'none'", "object-src 'none'",
            "script-src 'unsafe-inline' 'unsafe-eval' blob:", "worker-src blob:",
            "connect-src \(local)", "frame-src 'self'", "style-src 'unsafe-inline' \(local)",
            "img-src \(images)", "media-src \(media)", "font-src \(media)"
        ].joined(separator:"; ")
    }

    /// Plain transports never inherit HTTP/WebSocket grants. Require an explicitly
    /// registered protocol, hostname and port; invalid ports must not be clamped.
    func permitsTransport(host: String, port: Int, udp: Bool) -> Bool {
        let scheme = udp ? "udp" : "tcp"
        guard (1...65535).contains(port), !host.isEmpty, host.count <= 253,
              host.utf8.allSatisfy({ (48...57).contains($0) || (65...90).contains($0) ||
                  (97...122).contains($0) || $0 == 45 || $0 == 46 }), !host.hasSuffix(".") else { return false }
        let registered = udp ? metadata.udpDomains : metadata.tcpDomains
        return registered?.contains { entry in
            guard let url = URLComponents(string: entry), url.scheme?.lowercased() == scheme,
                  url.host?.lowercased() == host.lowercased(), url.port == port, url.password == nil, url.user == nil,
                  url.path.isEmpty || url.path == "/", url.fragment == nil, url.query == nil else { return false }
            return true
        } ?? false
    }

    /// Service, worker and plugin URL checks use the same origin rules as the
    /// transport. Never resolve a host or make a probe here. The base library
    /// treats isInLAN as a permission exception, which this host does not grant.
    func check(_ params: [String: Any]) -> [String: Any] {
        let invalid = ["errMsg": "checkNetworkAPIURL:fail invalid API or URL"]
        guard let api = params["api"] as? String, let raw = params["url"] as? String,
              !raw.isEmpty, raw.utf8.count <= 8192,
              let url = URL(string: raw, encodingInvalidCharacters: false),
              let host = url.host?.lowercased(), !host.isEmpty, url.scheme != nil,
              url.user == nil, url.password == nil else { return invalid }
        let kind: Kind
        switch api {
        case "request": kind = .request
        case "download", "downloadFile": kind = .download
        case "upload", "uploadFile": kind = .upload
        case "websocket", "connectSocket", "socket": kind = .socket
        default: return invalid
        }
        let local = ["localhost", "[::1]", "::1", "0.0.0.0"].contains(host)
            || host.hasSuffix(".localhost") || host.hasPrefix("127.")
        return ["errMsg": "checkNetworkAPIURL:ok", "isLocalHost": local,
                "isInLAN": false, "isInDomainList": allows(url, for: kind)]
    }

    func permitsRedirect(from source: URL, to target: URL, kind: Kind) -> Bool {
        // Do not forward app credentials or request bodies to a different origin.
        source.host?.lowercased() == target.host?.lowercased()
            && (source.port ?? 443) == (target.port ?? 443)
            && allows(source, for: kind) && allows(target, for: kind)
    }
}

/// Native `URLSession`-backed network runtime for official `publicLib` tasks:
/// - `createRequestTask` / `operateRequestTask` (including `enableChunked` streaming)
/// - `createDownloadTask` / `operateDownloadTask` (progress + temp file on `MiniProgramFileSystem`)
/// - `createUploadTask` / `operateUploadTask` (multipart upload from `MiniProgramFileSystem`)
/// - `createSocketTask` / `operateSocketTask` (`URLSessionWebSocketTask` with custom headers/protocols)
public final class MiniProgramNetworkManager: NSObject, URLSessionDataDelegate, URLSessionDownloadDelegate, URLSessionWebSocketDelegate, @unchecked Sendable {
    public typealias EventEmitter = @Sendable (_ eventName: String, _ payload: [String: Any]) -> Void

    private let lock = NSLock()
    private let fileSystem: MiniProgramFileSystem
    private let policy: MiniProgramNetworkPolicy
    var pageContentPolicy: String { policy.pageContentPolicy }
    private let referer: String
    private let userAgent: String

    static func hostUserAgent(_ appId: String) -> String {
        let v = ProcessInfo.processInfo.operatingSystemVersion
        let version = "\(v.majorVersion)_\(v.minorVersion)_\(v.patchVersion)"
        #if os(iOS)
        let host = "iPhone; CPU iPhone OS \(version) like Mac OS X"
        #else
        let host = "Macintosh; Intel Mac OS X \(version)"
        #endif
        let identifier = appId.filter { $0.isLetter || $0.isNumber || $0 == "_" || $0 == "-" }.prefix(80)
        return "Mozilla/5.0 (\(host)) AppleWebKit/605.1.15 (KHTML, like Gecko) MicroMessenger/8.0.81(0x18005130) Language/zh_CN miniProgram/\(identifier)"
    }
    private let emitEvent: EventEmitter
    private let isolatedSockets: Bool
    // Both the synchronous JS queue and the main actor submit requests.
    // Do not let them race to initialize different sessions and cookie jars.
    private var session: URLSession!


    private struct RequestContext {
        let taskId: String
        let task: URLSessionDataTask
        let responseType: String
        let enableChunked: Bool
        let manualRedirect: Bool
        var dataBuffer = Data()
        var sentHeaders = false
        var statusCode: Int = 200
        var responseHeaders: [String: String] = [:]
        var cookies: [String] = []
    }

    private struct DownloadContext {
        let taskId: String
        let task: URLSessionDownloadTask
        let explicitFilePath: String?
        var sentHeaders = false
    }

    private struct UploadContext {
        let taskId: String
        let task: URLSessionUploadTask
        var dataBuffer = Data()
        var sentHeaders = false
        var statusCode: Int = 200
        var responseHeaders: [String: String] = [:]
    }

    private struct SocketContext {
        let socketId: String
        let task: URLSessionWebSocketTask
    }

    private var stopped = false
    private static let maxResponseBytes = 128 * 1024 * 1024
    private var nextTaskNum: Int = 1
    private var requestTasks: [Int: RequestContext] = [:]
    private var requestIdToTaskIdent: [String: Int] = [:]
    private var downloadTasks: [Int: DownloadContext] = [:]
    private var downloadIdToTaskIdent: [String: Int] = [:]
    private var uploadTasks: [Int: UploadContext] = [:]
    private var uploadIdToTaskIdent: [String: Int] = [:]
    private var socketTasks: [Int: SocketContext] = [:]
    private var socketIdToTaskIdent: [String: Int] = [:]
    private var closedSocketIds: Set<String> = []

    public init(
        fileSystem: MiniProgramFileSystem,
        appId: String,
        appVersion: UInt32,
        metadata: MiniProgramMetadata = .init(),
        isolatedSockets: Bool = false,
        emitEvent: @escaping EventEmitter
    ) {
        self.policy = MiniProgramNetworkPolicy(metadata)
        self.fileSystem = fileSystem
        self.referer = "https://servicewechat.com/\(appId)/\(appVersion)/page-frame.html"
        self.userAgent = Self.hostUserAgent(appId)
        self.emitEvent = emitEvent
        self.isolatedSockets = isolatedSockets
        super.init()
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieStorage = isolatedSockets ? nil : HTTPCookieStorage()
        cfg.httpShouldSetCookies = !isolatedSockets
        cfg.urlCache = nil
        cfg.urlCredentialStorage = nil
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 300
        let delegateProxy = NetworkSessionDelegateProxy(owner: self)
        session = URLSession(configuration: cfg, delegate: delegateProxy, delegateQueue: nil)
    }

    deinit {
        cancelAll()
    }

    func clearCookies() {
        // Clearing a running app does not end its session. Only clear this app's private jar.
        session.configuration.httpCookieStorage?.removeCookies(since: .distantPast)
    }

    public func cancelAll() {
        lock.lock()
        guard !stopped else { lock.unlock(); return }
        stopped = true
        let reqs = Array(requestTasks.values)
        let dls = Array(downloadTasks.values)
        let ups = Array(uploadTasks.values)
        let socks = Array(socketTasks.values)
        requestTasks.removeAll(); requestIdToTaskIdent.removeAll()
        downloadTasks.removeAll(); downloadIdToTaskIdent.removeAll()
        uploadTasks.removeAll(); uploadIdToTaskIdent.removeAll()
        socketTasks.removeAll(); socketIdToTaskIdent.removeAll()
        closedSocketIds.removeAll()
        lock.unlock()

        reqs.forEach { $0.task.cancel() }
        dls.forEach { $0.task.cancel() }
        ups.forEach { $0.task.cancel() }
        socks.forEach { $0.task.cancel(with: .goingAway, reason: nil) }
        session.invalidateAndCancel()
    }

    // A task's first progress or header event must not overtake the
    // create callback that registers its id in WAServiceMainContext/WAWorker.
    enum DispatchResult { case immediate(String), pending }

    static func handles(_ event: String) -> Bool {
        switch event {
        case "createRequestTask", "createRequestTaskAsync", "createDownloadTask", "createDownloadTaskAsync",
             "createUploadTask", "createUploadTaskAsync", "createSocketTask", "createSocketTaskAsync",
             "listenRequestTaskStateChange", "listenDownloadTaskStateChange", "listenUploadTaskStateChange",
             "listenSocketTaskStateChange", "operateRequestTask", "operateDownloadTask", "operateUploadTask", "operateSocketTask":
            return true
        default: return false
        }
    }

    private static func json(_ row: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: row) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    func dispatchTask(event: String, params: [String: Any], runtime: MiniProgramServiceRuntime?,
                      reply: @escaping @Sendable (String) -> Void) -> DispatchResult {
        let name = event.hasSuffix("Async") ? String(event.dropLast(5)) : event
        var result: [String: Any]
        switch name {
        case "createRequestTask": result = createRequestTask(params: params, deferResume: true)
        case "createDownloadTask": result = createDownloadTask(params: params, deferResume: true)
        case "createUploadTask": result = createUploadTask(params: params, deferResume: true)
        case "createSocketTask": result = createSocketTask(params: params, deferResume: true)
        case "operateRequestTask": result = operateRequestTask(params: params)
        case "operateDownloadTask": result = operateDownloadTask(params: params)
        case "operateUploadTask": result = operateUploadTask(params: params)
        case "operateSocketTask":
            operateSocketTask(params: params) { reply(Self.json($0)) }
            return .pending
        case "listenRequestTaskStateChange", "listenDownloadTaskStateChange", "listenUploadTaskStateChange",
             "listenSocketTaskStateChange": result = ["errMsg": "\(event):ok"]
        default: result = ["errMsg": "\(event):fail unsupported"]
        }
        if event != name, let message = result["errMsg"] as? String, message.hasPrefix(name + ":") {
            result["errMsg"] = event + String(message.dropFirst(name.count))
        }
        let body = Self.json(result)
        let async = event != name || runtime == nil
        if async { reply(body) }
        if name.hasPrefix("create"), let id = result.first(where: { $0.key.hasSuffix("TaskId") })?.value as? String {
            let start: @Sendable () -> Void = { [weak self] in self?.startTask(name, id: id) }
            if let runtime { runtime.performAfterCurrentTurn(start) }
            else { DispatchQueue.main.async(execute: start) }
        }
        return async ? .pending : .immediate(body)
    }

    private func startTask(_ name: String, id: String) {
        let task: URLSessionTask? = lock.withLock {
            guard !stopped else { return nil }
            switch name {
            case "createRequestTask": return requestIdToTaskIdent[id].flatMap { requestTasks[$0]?.task }
            case "createDownloadTask": return downloadIdToTaskIdent[id].flatMap { downloadTasks[$0]?.task }
            case "createUploadTask": return uploadIdToTaskIdent[id].flatMap { uploadTasks[$0]?.task }
            case "createSocketTask": return socketIdToTaskIdent[id].flatMap { socketTasks[$0]?.task }
            default: return nil
            }
        }
        guard let task, task.state == .suspended else { return }
        task.resume()
        if let socket = task as? URLSessionWebSocketTask { receiveNextSocketMessage(task: socket, socketId: id) }
    }

    // MARK: - createRequestTask / operateRequestTask

    private static func normalizedURLString(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.hasPrefix("//") ? "https:\(trimmed)" : trimmed
    }

    internal static func resolvedRequestURL(urlString: String, method: String, data: Any?) -> URL? {
        guard let parsedURL = URL(string: normalizedURLString(urlString)) else {
            return nil
        }
        var finalURL = parsedURL
        if (method == "GET" || method == "HEAD"),
           let dict = data as? [String: Any], !dict.isEmpty,
           var comps = URLComponents(url: parsedURL, resolvingAgainstBaseURL: false) {
            var items = comps.queryItems ?? []
            let existingNames = Set(items.map(\.name))
            var appended = false
            for key in dict.keys.sorted() where !existingNames.contains(key) {
                if let val = dict[key], !(val is NSNull) {
                    items.append(URLQueryItem(name: key, value: "\(val)"))
                    appended = true
                }
            }
            if appended {
                comps.queryItems = items
                if let built = comps.url { finalURL = built }
            }
        }
        return finalURL
    }

    public func createRequestTask(params: [String: Any], deferResume: Bool = false) -> [String: Any] {
        let method = (params["method"] as? String ?? "GET").uppercased()
        guard let urlStr = params["url"] as? String,
              let finalURL = Self.resolvedRequestURL(urlString: urlStr, method: method, data: params["data"]) else {
            return ["errMsg": "createRequestTask:fail invalid url"]
        }
        guard policy.allows(finalURL, for: .request) else {
            return ["errMsg": "createRequestTask:fail url not in domain list"]
        }
        guard ["GET", "HEAD", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"].contains(method) else {
            return ["errMsg": "createRequestTask:fail invalid method"]
        }
        let enableChunked = (params["enableChunked"] as? Bool) ?? false
        var req = URLRequest(url: finalURL)
        req.httpMethod = method
        if enableChunked {
            req.cachePolicy = .reloadIgnoringLocalCacheData
        }
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)
        if method != "GET" && method != "HEAD" {
            if let bufs = params["__nativeBuffers__"] as? [[String: Any]],
               let first = bufs.first(where: { ($0["key"] as? String) == "data" }) ?? bufs.first,
               let b64 = first["base64"] as? String {
                if b64.isEmpty {
                    req.httpBody = Data()
                } else if let bodyData = Data(base64Encoded: b64) {
                    req.httpBody = bodyData
                }
            } else if let str = params["data"] as? String {
                req.httpBody = Data(str.utf8)
            } else if let obj = params["data"], !(obj is NSNull),
                      JSONSerialization.isValidJSONObject(obj),
                      let jsonData = try? JSONSerialization.data(withJSONObject: obj) {
                req.httpBody = jsonData
                if req.value(forHTTPHeaderField: "Content-Type") == nil {
                    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
                }
            }
        }

        let responseType = (params["responseType"] as? String ?? "text").lowercased()

        lock.lock()
        let passedId = stringOrIntId(params["requestTaskId"])
        guard !stopped, requestTasks.count < 32, passedId.utf8.count <= 128,
              requestIdToTaskIdent[passedId] == nil else {
            lock.unlock()
            return ["errMsg": "createRequestTask:fail duplicate id, task limit or closed session"]
        }
        repeat { nextTaskNum += 1 } while requestIdToTaskIdent[String(nextTaskNum)] != nil
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.dataTask(with: req)
        requestTasks[task.taskIdentifier] = RequestContext(
            taskId: taskId,
            task: task,
            responseType: responseType,
            enableChunked: enableChunked,
            manualRedirect: (params["redirect"] as? String)?.lowercased() == "manual"
        )
        requestIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        if !deferResume {
            task.resume()
        }
        return ["errMsg": "createRequestTask:ok", "requestTaskId": taskId]
    }

    public func resumeRequestTask(taskId: String) {
        startTask("createRequestTask", id: taskId)
    }

    public func operateRequestTask(params: [String: Any]) -> [String: Any] {
        let taskId = stringOrIntId(params["requestTaskId"])
        let op = params["operationType"] as? String ?? ""
        lock.lock()
        let ident = requestIdToTaskIdent[taskId]
        let ctx = ident.flatMap { requestTasks[$0] }
        lock.unlock()
        guard let ctx else {
            return ["errMsg": "operateRequestTask:fail invalid requestTaskId"]
        }
        if op == "abort" {
            ctx.task.cancel()
            return ["errMsg": "operateRequestTask:ok"]
        }
        return ["errMsg": "operateRequestTask:fail invalid operationType"]
    }

    // MARK: - createDownloadTask / operateDownloadTask

    public func createDownloadTask(params: [String: Any], deferResume: Bool = false) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: Self.normalizedURLString(urlStr)) else {
            return ["errMsg": "createDownloadTask:fail invalid url"]
        }
        guard policy.allows(url, for: .download) else {
            return ["errMsg": "createDownloadTask:fail url not in domain list"]
        }
        if let path = params["filePath"] as? String, !path.isEmpty, fileSystem.downloadDestination(path) == nil {
            return ["errMsg": "createDownloadTask:fail invalid destination"]
        }
        var req = URLRequest(url: url)
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)

        lock.lock()
        let passedId = stringOrIntId(params["downloadTaskId"])
        guard !stopped, downloadTasks.count < 32, passedId.utf8.count <= 128,
              downloadIdToTaskIdent[passedId] == nil else {
            lock.unlock()
            return ["errMsg": "createDownloadTask:fail duplicate id, task limit or closed session"]
        }
        repeat { nextTaskNum += 1 } while downloadIdToTaskIdent[String(nextTaskNum)] != nil
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.downloadTask(with: req)
        downloadTasks[task.taskIdentifier] = DownloadContext(
            taskId: taskId,
            task: task,
            explicitFilePath: params["filePath"] as? String
        )
        downloadIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        if !deferResume { task.resume() }
        return ["errMsg": "createDownloadTask:ok", "downloadTaskId": taskId]
    }

    public func operateDownloadTask(params: [String: Any]) -> [String: Any] {
        let taskId = stringOrIntId(params["downloadTaskId"])
        let op = params["operationType"] as? String ?? ""
        lock.lock()
        let ctx = downloadIdToTaskIdent[taskId].flatMap { downloadTasks[$0] }
        lock.unlock()
        guard let ctx else { return ["errMsg": "operateDownloadTask:fail invalid downloadTaskId"] }
        if op == "abort" {
            ctx.task.cancel()
            return ["errMsg": "operateDownloadTask:ok"]
        }
        return ["errMsg": "operateDownloadTask:fail invalid operationType"]
    }

    // MARK: - createUploadTask / operateUploadTask

    public func createUploadTask(params: [String: Any], deferResume: Bool = false) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: urlStr),
              let filePath = params["filePath"] as? String else {
            return ["errMsg": "createUploadTask:fail invalid arguments"]
        }
        guard policy.allows(url, for: .upload) else {
            return ["errMsg": "createUploadTask:fail url not in domain list"]
        }
        let fieldName = (params["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "file"
        guard let resolved = fileSystem.resolve(filePath),
              case .local(let localURL, _) = resolved,
              let attributes = try? localURL.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
              attributes.isRegularFile == true, let size = attributes.fileSize, size <= MiniProgramFileSystem.maxFileSize,
              let fileData = try? Data(contentsOf: localURL, options: .mappedIfSafe), fileData.count == size else {
            return ["errMsg": "createUploadTask:fail file not found"]
        }

        let filename = localURL.lastPathComponent.isEmpty ? "upload.bin" : localURL.lastPathComponent
        let fields = params["formData"] as? [String: Any] ?? [:]
        guard fields.count <= 512, ([fieldName, filename] + Array(fields.keys)).allSatisfy({
            !$0.isEmpty && $0.utf8.count <= 1024 && !$0.contains("\\") && !$0.contains("\"") &&
                $0.rangeOfCharacter(from: .controlCharacters) == nil
        }) else { return ["errMsg": "createUploadTask:fail invalid multipart name"] }
        let boundary = "----WXUploadBoundary\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
        var body = Data()
        for (k, v) in fields {
            body.append(Data("--\(boundary)\r\n".utf8))
            body.append(Data("Content-Disposition: form-data; name=\"\(k)\"\r\n\r\n".utf8))
            body.append(Data("\(v)\r\n".utf8))
            guard body.count <= 2 * 1024 * 1024 else { return ["errMsg": "createUploadTask:fail form data too large"] }
        }
        body.append(Data("--\(boundary)\r\n".utf8))
        body.append(Data("Content-Disposition: form-data; name=\"\(fieldName)\"; filename=\"\(filename)\"\r\n".utf8))
        body.append(Data("Content-Type: application/octet-stream\r\n\r\n".utf8))
        body.append(fileData)
        body.append(Data("\r\n--\(boundary)--\r\n".utf8))

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)
        req.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")

        lock.lock()
        let passedId = stringOrIntId(params["uploadTaskId"])
        guard !stopped, uploadTasks.count < 32, passedId.utf8.count <= 128,
              uploadIdToTaskIdent[passedId] == nil else {
            lock.unlock()
            return ["errMsg": "createUploadTask:fail duplicate id, task limit or closed session"]
        }
        repeat { nextTaskNum += 1 } while uploadIdToTaskIdent[String(nextTaskNum)] != nil
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.uploadTask(with: req, from: body)
        uploadTasks[task.taskIdentifier] = UploadContext(taskId: taskId, task: task)
        uploadIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        if !deferResume { task.resume() }
        return ["errMsg": "createUploadTask:ok", "uploadTaskId": taskId]
    }

    public func operateUploadTask(params: [String: Any]) -> [String: Any] {
        let taskId = stringOrIntId(params["uploadTaskId"])
        let op = params["operationType"] as? String ?? ""
        lock.lock()
        let ctx = uploadIdToTaskIdent[taskId].flatMap { uploadTasks[$0] }
        lock.unlock()
        guard let ctx else { return ["errMsg": "operateUploadTask:fail invalid uploadTaskId"] }
        if op == "abort" {
            ctx.task.cancel()
            return ["errMsg": "operateUploadTask:ok"]
        }
        return ["errMsg": "operateUploadTask:fail invalid operationType"]
    }

    // MARK: - createSocketTask / operateSocketTask

    public func createSocketTask(params: [String: Any], deferResume: Bool = false) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: urlStr) else {
            return ["errMsg": "createSocketTask:fail invalid url"]
        }
        guard policy.allows(url, for: .socket) else {
            return ["errMsg": "createSocketTask:fail url not in domain list"]
        }
        var req = URLRequest(url: url)
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)
        if let protocols = params["protocols"] as? [String], !protocols.isEmpty {
            guard protocols.count <= 32, protocols.allSatisfy({
                !$0.isEmpty && $0.utf8.count <= 128 && $0.utf8.allSatisfy { (33...126).contains($0) && $0 != 44 }
            }) else { return ["errMsg": "createSocketTask:fail invalid protocol"] }
            req.setValue(protocols.joined(separator: ", "), forHTTPHeaderField: "Sec-WebSocket-Protocol")
        }

        lock.lock()
        let passedId = stringOrIntId(params["socketTaskId"])
        guard !stopped, socketTasks.count < 8, passedId.utf8.count <= 128,
              socketIdToTaskIdent[passedId] == nil else {
            lock.unlock()
            return ["errMsg": "createSocketTask:fail duplicate id, task limit or closed session"]
        }
        repeat { nextTaskNum += 1 } while socketIdToTaskIdent[String(nextTaskNum)] != nil
        let socketId = passedId.isEmpty ? String(nextTaskNum) : passedId
        if isolatedSockets { req.httpShouldHandleCookies = false }
        let task = session.webSocketTask(with: req)
        if isolatedSockets { task.maximumMessageSize = 512 * 1024 }
        socketTasks[task.taskIdentifier] = SocketContext(socketId: socketId, task: task)
        socketIdToTaskIdent[socketId] = task.taskIdentifier
        lock.unlock()

        if !deferResume {
            task.resume()
            receiveNextSocketMessage(task: task, socketId: socketId)
        }
        return ["errMsg": "createSocketTask:ok", "socketTaskId": socketId]
    }

    private func recordClosedSocketId(_ socketId: String) {
        guard !socketId.isEmpty else { return }
        if closedSocketIds.count >= 256 {
            closedSocketIds.removeAll()
        }
        closedSocketIds.insert(socketId)
    }

    public func operateSocketTask(params: [String: Any], completion: @escaping ([String: Any]) -> Void) {
        let socketId = stringOrIntId(params["socketTaskId"])
        let op = params["operationType"] as? String ?? ""
        if op == "close" {
            let rawCode = params["code"] as? Int ?? 1000
            let validCode = (rawCode == 1000 || (3000...4999).contains(rawCode)) ? rawCode : 1000
            let closeCode = URLSessionWebSocketTask.CloseCode(rawValue: validCode) ?? .normalClosure
            let rawReason = params["reason"] as? String ?? ""
            var reasonData = Data(rawReason.utf8)
            if reasonData.count > 123 {
                reasonData = reasonData.prefix(123)
            }
            let reasonStr = String(decoding: reasonData, as: UTF8.self)
            lock.lock()
            let ctx = socketIdToTaskIdent.removeValue(forKey: socketId).flatMap {
                socketTasks.removeValue(forKey: $0)
            }
            recordClosedSocketId(socketId)
            lock.unlock()
            if let ctx {
                ctx.task.cancel(with: closeCode, reason: reasonData.isEmpty ? nil : reasonData)
                emitEvent("onSocketTaskStateChange", [
                    "socketTaskId": socketId,
                    "state": "close",
                    "code": closeCode.rawValue,
                    "reason": reasonStr
                ])
            }
            completion(["errMsg": "operateSocketTask:ok"])
            return
        }
        lock.lock()
        let ctx = socketIdToTaskIdent[socketId].flatMap { socketTasks[$0] }
        lock.unlock()
        guard let ctx else {
            completion(["errMsg": "operateSocketTask:fail invalid socketTaskId"])
            return
        }
        switch op {
        case "send":
            let msg: URLSessionWebSocketTask.Message
            if let bufs = params["__nativeBuffers__"] as? [[String: Any]],
               let first = bufs.first,
               let b64 = first["base64"] as? String,
               let data = Data(base64Encoded: b64) {
                msg = .data(data)
            } else {
                msg = .string(params["data"] as? String ?? "")
            }
            ctx.task.send(msg) { err in
                if let err {
                    completion(["errMsg": "operateSocketTask:fail \(err.localizedDescription)"])
                } else {
                    completion(["errMsg": "operateSocketTask:ok"])
                }
            }
        default:
            completion(["errMsg": "operateSocketTask:fail invalid operationType"])
        }
    }

    // MARK: - URLSession Delegates

    public func urlSession(
        _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let id = task.taskIdentifier
        lock.lock()
        let manual = requestTasks[id]?.manualRedirect == true
        let kind: MiniProgramNetworkPolicy.Kind = requestTasks[id] != nil ? .request
            : uploadTasks[id] != nil ? .upload : socketTasks[id] != nil ? .socket : .download
        lock.unlock()
        guard !isolatedSockets, !manual, let source = task.originalRequest?.url, let target = request.url,
              policy.permitsRedirect(from: source, to: target, kind: kind) else {
            completionHandler(nil)
            return
        }
        completionHandler(request)
    }

    func downloadData(_ url: URL) async throws -> Data {
        try await downloadMedia(url).0
    }

    static func validateMediaRange(_ range: Range<Int>, status: Int, header: String?, bytes: Int) -> Bool {
        guard range.lowerBound >= 0, !range.isEmpty, range.count <= 12*1024*1024,
              status == 206, bytes == range.count, let header else { return false }
        let parts = header.lowercased().split(separator:"/",omittingEmptySubsequences:false)
        guard parts.count == 2, parts[0] == "bytes \(range.lowerBound)-\(range.upperBound-1)" else { return false }
        return parts[1] == "*" || (Int(parts[1]) ?? -1) >= range.upperBound
    }

    func downloadMedia(_ url: URL, byteRange: Range<Int>? = nil) async throws -> (Data, HTTPURLResponse) {
        guard policy.allows(url, for: .download) else { throw URLError(.unsupportedURL) }
        var request = URLRequest(url: url, timeoutInterval: 15)
        applyHeaders(nil, to: &request)
        if let interval = byteRange {
            guard interval.lowerBound >= 0, !interval.isEmpty, interval.count <= 12*1024*1024 else {
                throw URLError(.badURL)
            }
            request.setValue("bytes=\(interval.lowerBound)-\(interval.upperBound-1)",forHTTPHeaderField:"Range")
            request.setValue("identity",forHTTPHeaderField:"Accept-Encoding")
        }
        let (file, response) = try await session.download(for: request)
        defer { try? FileManager.default.removeItem(at: file) }
        try Task.checkCancellation()
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode),
              let final = http.url, policy.permitsRedirect(from: url, to: final, kind: .download),
              let size = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              size <= 20 * 1024 * 1024 else { throw URLError(.badServerResponse) }
        if let interval = byteRange, !Self.validateMediaRange(interval,status:http.statusCode,
              header:http.value(forHTTPHeaderField:"Content-Range"),bytes:size) { throw URLError(.badServerResponse) }
        return (try Data(contentsOf: file, options: .mappedIfSafe), http)
    }

    public func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let http = response as? HTTPURLResponse
        let status = http?.statusCode ?? 200
        let headers = stringifyHeaders(http?.allHeaderFields)
        let cookies = extractCookies(for: response.url)

        lock.lock()
        if var ctx = requestTasks[dataTask.taskIdentifier] {
            ctx.statusCode = status
            ctx.responseHeaders = headers
            ctx.cookies = cookies
            if !ctx.sentHeaders {
                ctx.sentHeaders = true
                requestTasks[dataTask.taskIdentifier] = ctx
                lock.unlock()
                emitEvent("onRequestTaskStateChange", [
                    "requestTaskId": ctx.taskId,
                    "state": "headersReceived",
                    "statusCode": status,
                    "header": headers,
                    "cookies": cookies
                ])
                completionHandler(.allow)
                return
            }
            requestTasks[dataTask.taskIdentifier] = ctx
        } else if var uctx = uploadTasks[dataTask.taskIdentifier] {
            uctx.statusCode = status
            uctx.responseHeaders = headers
            if !uctx.sentHeaders {
                uctx.sentHeaders = true
                uploadTasks[dataTask.taskIdentifier] = uctx
                lock.unlock()
                emitEvent("onUploadTaskStateChange", [
                    "uploadTaskId": uctx.taskId,
                    "state": "headersReceived",
                    "statusCode": status,
                    "header": headers
                ])
                completionHandler(.allow)
                return
            }
            uploadTasks[dataTask.taskIdentifier] = uctx
        }
        lock.unlock()
        completionHandler(.allow)
    }

    public func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        if let ctx = requestTasks[dataTask.taskIdentifier] {
            if ctx.enableChunked {
                lock.unlock()
                emitEvent("onRequestTaskStateChange", [
                    "requestTaskId": ctx.taskId,
                    "state": "chunked",
                    "__nativeBuffers__": [["key": "data", "base64": data.base64EncodedString()]]
                ])
                return
            }
            if data.count > Self.maxResponseBytes - ctx.dataBuffer.count {
                requestTasks.removeValue(forKey: dataTask.taskIdentifier)
                requestIdToTaskIdent.removeValue(forKey: ctx.taskId)
                lock.unlock()
                dataTask.cancel()
                emitEvent("onRequestTaskStateChange", ["requestTaskId":ctx.taskId, "state":"fail",
                           "errMsg":"request:fail response too large"])
                return
            }
            requestTasks[dataTask.taskIdentifier]?.dataBuffer.append(data)
        } else if let uctx = uploadTasks[dataTask.taskIdentifier] {
            if data.count > Self.maxResponseBytes - uctx.dataBuffer.count {
                uploadTasks.removeValue(forKey: dataTask.taskIdentifier)
                uploadIdToTaskIdent.removeValue(forKey: uctx.taskId)
                lock.unlock()
                dataTask.cancel()
                emitEvent("onUploadTaskStateChange", ["uploadTaskId":uctx.taskId, "state":"fail",
                           "errMsg":"uploadFile:fail response too large"])
                return
            }
            uploadTasks[dataTask.taskIdentifier]?.dataBuffer.append(data)
        }
        lock.unlock()
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64, totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        lock.lock()
        let uctx = uploadTasks[task.taskIdentifier]
        lock.unlock()
        guard let uctx else { return }
        let expected = max(totalBytesExpectedToSend, totalBytesSent)
        let pct = expected > 0 ? Int((Double(totalBytesSent) / Double(expected)) * 100.0) : 0
        emitEvent("onUploadTaskStateChange", [
            "uploadTaskId": uctx.taskId,
            "state": "progressUpdate",
            "progress": pct,
            "totalBytesSent": totalBytesSent,
            "totalBytesExpectedToSend": expected
        ])
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        if let ctx = requestTasks.removeValue(forKey: task.taskIdentifier) {
            requestIdToTaskIdent.removeValue(forKey: ctx.taskId)
            lock.unlock()
            if let error {
                emitEvent("onRequestTaskStateChange", [
                    "requestTaskId": ctx.taskId,
                    "state": "fail",
                    "errMsg": "request:fail \(error.localizedDescription)",
                    "errno": 600001
                ])
                return
            }
            var payload: [String: Any] = [
                "requestTaskId": ctx.taskId,
                "state": "success",
                "statusCode": ctx.statusCode,
                "header": ctx.responseHeaders,
                "cookies": ctx.cookies
            ]
            if !ctx.enableChunked {
                if ctx.responseType == "arraybuffer" {
                    payload["__nativeBuffers__"] = [["key": "data", "base64": ctx.dataBuffer.base64EncodedString()]]
                } else {
                    payload["data"] = String(data: ctx.dataBuffer, encoding: .utf8) ?? ctx.dataBuffer.base64EncodedString()
                }
            }
            emitEvent("onRequestTaskStateChange", payload)
            return
        }
        if let uctx = uploadTasks.removeValue(forKey: task.taskIdentifier) {
            uploadIdToTaskIdent.removeValue(forKey: uctx.taskId)
            lock.unlock()
            if let error {
                emitEvent("onUploadTaskStateChange", [
                    "uploadTaskId": uctx.taskId,
                    "state": "fail",
                    "errMsg": "uploadFile:fail \(error.localizedDescription)"
                ])
            } else {
                emitEvent("onUploadTaskStateChange", [
                    "uploadTaskId": uctx.taskId,
                    "state": "success",
                    "statusCode": uctx.statusCode,
                    "header": uctx.responseHeaders,
                    "data": String(data: uctx.dataBuffer, encoding: .utf8) ?? ""
                ])
            }
            return
        }
        if let dctx = downloadTasks.removeValue(forKey: task.taskIdentifier) {
            downloadIdToTaskIdent.removeValue(forKey: dctx.taskId)
            lock.unlock()
            emitEvent("onDownloadTaskStateChange", [
                "downloadTaskId": dctx.taskId,
                "state": "fail",
                "errMsg": "downloadFile:fail \(error?.localizedDescription ?? "no file received")"
            ])
            return
        }
        lock.unlock()
    }

    public func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        lock.lock()
        let dctx = downloadTasks[downloadTask.taskIdentifier]
        downloadTasks[downloadTask.taskIdentifier]?.sentHeaders = downloadTask.response != nil
        lock.unlock()
        guard let dctx else { return }
        if !dctx.sentHeaders { emitDownloadHeaders(dctx) }
        guard max(totalBytesExpectedToWrite, totalBytesWritten) <= MiniProgramFileSystem.maxFileSize else {
            downloadTask.cancel()
            return
        }
        let expected = max(totalBytesExpectedToWrite, totalBytesWritten)
        let pct = expected > 0 ? Int((Double(totalBytesWritten) / Double(expected)) * 100.0) : 0
        emitEvent("onDownloadTaskStateChange", [
            "downloadTaskId": dctx.taskId,
            "state": "progressUpdate",
            "progress": pct,
            "totalBytesWritten": totalBytesWritten,
            "totalBytesExpectedToWrite": expected
        ])
    }

    private func emitDownloadHeaders(_ context: DownloadContext) {
        guard let http = context.task.response as? HTTPURLResponse else { return }
        emitEvent("onDownloadTaskStateChange", ["downloadTaskId": context.taskId, "state": "headersReceived",
                  "header": stringifyHeaders(http.allHeaderFields), "statusCode": http.statusCode])
    }

    public func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        lock.lock()
        let dctx = downloadTasks.removeValue(forKey: downloadTask.taskIdentifier)
        if let dctx { downloadIdToTaskIdent.removeValue(forKey: dctx.taskId) }
        lock.unlock()
        guard let dctx else { return }

        let http = downloadTask.response as? HTTPURLResponse
        let status = http?.statusCode ?? 200
        let headers = stringifyHeaders(http?.allHeaderFields)
        let ext = downloadTask.response?.suggestedFilename.flatMap { URL(fileURLWithPath: $0).pathExtension } ?? "tmp"
        if !dctx.sentHeaders { emitDownloadHeaders(dctx) }
        do {
            guard http != nil, downloadTask.state != .canceling else { throw URLError(.cancelled) }
            let (destWx, size) = try fileSystem.publishDownload(location, path: dctx.explicitFilePath, ext: ext)
            emitEvent("onDownloadTaskStateChange", [
                "downloadTaskId": dctx.taskId,
                "state": "success",
                "tempFilePath": destWx,
                "filePath": destWx,
                "statusCode": status,
                "header": headers,
                "dataLength": size
            ])
        } catch {
            emitEvent("onDownloadTaskStateChange", [
                "downloadTaskId": dctx.taskId,
                "state": "fail",
                "errMsg": "downloadFile:fail could not save file"
            ])
        }
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        lock.lock()
        let sctx = socketTasks[webSocketTask.taskIdentifier]
        lock.unlock()
        guard let sctx else { return }
        emitEvent("onSocketTaskStateChange", [
            "socketTaskId": sctx.socketId,
            "state": "open",
            "header": [:]
        ])
    }

    public func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didCloseWith closeCode: URLSessionWebSocketTask.CloseCode, reason: Data?) {
        lock.lock()
        let sctx = socketTasks.removeValue(forKey: webSocketTask.taskIdentifier)
        if let sctx {
            socketIdToTaskIdent.removeValue(forKey: sctx.socketId)
            recordClosedSocketId(sctx.socketId)
        }
        lock.unlock()
        guard let sctx else { return }
        emitEvent("onSocketTaskStateChange", [
            "socketTaskId": sctx.socketId,
            "state": "close",
            "code": closeCode.rawValue,
            "reason": reason.flatMap { String(data: $0, encoding: .utf8) } ?? ""
        ])
    }

    private func receiveNextSocketMessage(task: URLSessionWebSocketTask, socketId: String) {
        task.receive { [weak self] result in
            guard let self else { return }
            switch result {
            case .success(let message):
                switch message {
                case .string(let text):
                    self.emitEvent("onSocketTaskStateChange", [
                        "socketTaskId": socketId,
                        "state": "message",
                        "data": text,
                        "isBuffer": false
                    ])
                case .data(let data):
                    self.emitEvent("onSocketTaskStateChange", [
                        "socketTaskId": socketId,
                        "state": "message",
                        "isBuffer": true,
                        "__nativeBuffers__": [["key": "data", "base64": data.base64EncodedString()]]
                    ])
                @unknown default:
                    break
                }
                self.receiveNextSocketMessage(task: task, socketId: socketId)
            case .failure(let err):
                self.lock.lock()
                let stillTracked = self.socketTasks.removeValue(forKey: task.taskIdentifier) != nil
                if stillTracked {
                    self.socketIdToTaskIdent.removeValue(forKey: socketId)
                    self.recordClosedSocketId(socketId)
                }
                self.lock.unlock()
                if stillTracked {
                    self.emitEvent("onSocketTaskStateChange", [
                        "socketTaskId": socketId,
                        "state": "error",
                        "errMsg": err.localizedDescription
                    ])
                }
            }
        }
    }

    // MARK: - Helpers

    internal static func isForbiddenHeaderName(_ lowercasedName: String) -> Bool {
        if lowercasedName.isEmpty || !lowercasedName.utf8.allSatisfy({
            (97...122).contains($0) || (48...57).contains($0) || "!#$%&'*+-.^_`|~".utf8.contains($0)
        }) {
            return true
        }
        switch lowercasedName {
        case "host", "content-length", "connection", "transfer-encoding",
             "upgrade", "te", "proxy-connection", "keep-alive", "referer", "proxy-authorization", "trailer":
            return true
        default:
            return false
        }
    }

    internal static func sanitizedHeaderValue(_ value: Any) -> String? {
        if let str = value as? String {
            return str.replacingOccurrences(of: "\r", with: "")
                .replacingOccurrences(of: "\n", with: "")
        }
        if let num = value as? NSNumber {
            if CFGetTypeID(num) == CFBooleanGetTypeID() {
                return num.boolValue ? "true" : "false"
            }
            return num.stringValue
        }
        return nil
    }

    internal func applyHeaders(_ raw: [String: Any]?, to req: inout URLRequest) {
        var hasUA = false
        if let raw {
            for (k, v) in raw {
                let lower = k.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                guard k == k.trimmingCharacters(in: .whitespacesAndNewlines), !Self.isForbiddenHeaderName(lower),
                      let sanitized = Self.sanitizedHeaderValue(v) else { continue }
                if lower == "user-agent" { hasUA = true }
                req.setValue(sanitized, forHTTPHeaderField: k)
            }
        }
        if !hasUA { req.setValue(userAgent, forHTTPHeaderField: "User-Agent") }
        req.setValue(referer, forHTTPHeaderField: "Referer")
    }

    private func stringifyHeaders(_ raw: [AnyHashable: Any]?) -> [String: String] {
        var out: [String: String] = [:]
        if let raw {
            for (k, v) in raw { out["\(k)"] = "\(v)" }
        }
        return out
    }

    private func extractCookies(for url: URL?) -> [String] {
        guard let url, let cookies = session.configuration.httpCookieStorage?.cookies(for: url) else {
            return []
        }
        return cookies.map { "\($0.name)=\($0.value)" }
    }

    private func stringOrIntId(_ val: Any?) -> String {
        if let s = val as? String { return s }
        if let n = val as? NSNumber { return n.stringValue }
        return ""
    }
}

private final class NetworkSessionDelegateProxy: NSObject, URLSessionDataDelegate, URLSessionDownloadDelegate, URLSessionWebSocketDelegate, @unchecked Sendable {
    private weak var owner: MiniProgramNetworkManager?

    init(owner: MiniProgramNetworkManager) {
        self.owner = owner
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        guard let owner else {
            completionHandler(nil)
            return
        }
        owner.urlSession(session, task: task, willPerformHTTPRedirection: response, newRequest: request, completionHandler: completionHandler)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        guard let owner else {
            completionHandler(.cancel)
            return
        }
        owner.urlSession(session, dataTask: dataTask, didReceive: response, completionHandler: completionHandler)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        owner?.urlSession(session, dataTask: dataTask, didReceive: data)
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64,
        totalBytesExpectedToSend: Int64
    ) {
        owner?.urlSession(
            session,
            task: task,
            didSendBodyData: bytesSent,
            totalBytesSent: totalBytesSent,
            totalBytesExpectedToSend: totalBytesExpectedToSend
        )
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        owner?.urlSession(session, task: task, didCompleteWithError: error)
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        owner?.urlSession(
            session,
            downloadTask: downloadTask,
            didWriteData: bytesWritten,
            totalBytesWritten: totalBytesWritten,
            totalBytesExpectedToWrite: totalBytesExpectedToWrite
        )
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didFinishDownloadingTo location: URL
    ) {
        owner?.urlSession(session, downloadTask: downloadTask, didFinishDownloadingTo: location)
    }

    func urlSession(_ session: URLSession, webSocketTask: URLSessionWebSocketTask, didOpenWithProtocol protocol: String?) {
        owner?.urlSession(session, webSocketTask: webSocketTask, didOpenWithProtocol: `protocol`)
    }

    func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        owner?.urlSession(session, webSocketTask: webSocketTask, didCloseWith: closeCode, reason: reason)
    }
}
