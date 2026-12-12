import Foundation

/// Native `URLSession`-backed network runtime for official `publicLib` tasks:
/// - `createRequestTask` / `operateRequestTask` (including `enableChunked` streaming)
/// - `createDownloadTask` / `operateDownloadTask` (progress + temp file on `MiniProgramFileSystem`)
/// - `createUploadTask` / `operateUploadTask` (multipart upload from `MiniProgramFileSystem`)
/// - `createSocketTask` / `operateSocketTask` (`URLSessionWebSocketTask` with custom headers/protocols)
public final class MiniProgramNetworkManager: NSObject, URLSessionDataDelegate, URLSessionDownloadDelegate, URLSessionWebSocketDelegate, @unchecked Sendable {
    public typealias EventEmitter = @Sendable (_ eventName: String, _ payload: [String: Any]) -> Void

    private let lock = NSLock()
    private let fileSystem: MiniProgramFileSystem
    private let referer: String
    private let userAgent: String
    private let emitEvent: EventEmitter
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieStorage = HTTPCookieStorage()
        cfg.httpShouldSetCookies = true
        cfg.timeoutIntervalForRequest = 60
        cfg.timeoutIntervalForResource = 300
        return URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }()

    private struct RequestContext {
        let taskId: String
        let task: URLSessionDataTask
        let responseType: String
        let enableChunked: Bool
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

    private var nextTaskNum: Int = 1
    private var requestTasks: [Int: RequestContext] = [:]
    private var requestIdToTaskIdent: [String: Int] = [:]
    private var downloadTasks: [Int: DownloadContext] = [:]
    private var downloadIdToTaskIdent: [String: Int] = [:]
    private var uploadTasks: [Int: UploadContext] = [:]
    private var uploadIdToTaskIdent: [String: Int] = [:]
    private var socketTasks: [Int: SocketContext] = [:]
    private var socketIdToTaskIdent: [String: Int] = [:]

    public init(
        fileSystem: MiniProgramFileSystem,
        appId: String,
        appVersion: UInt32,
        emitEvent: @escaping EventEmitter
    ) {
        self.fileSystem = fileSystem
        self.referer = "https://servicewechat.com/\(appId)/\(appVersion)/page-frame.html"
        self.userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 MicroMessenger/8.0.50(0x18003230) NetType/WIFI Language/zh_CN miniProgram/\(appId)"
        self.emitEvent = emitEvent
        super.init()
    }

    public func cancelAll() {
        lock.lock()
        let reqs = Array(requestTasks.values)
        let dls = Array(downloadTasks.values)
        let ups = Array(uploadTasks.values)
        let socks = Array(socketTasks.values)
        requestTasks.removeAll(); requestIdToTaskIdent.removeAll()
        downloadTasks.removeAll(); downloadIdToTaskIdent.removeAll()
        uploadTasks.removeAll(); uploadIdToTaskIdent.removeAll()
        socketTasks.removeAll(); socketIdToTaskIdent.removeAll()
        lock.unlock()

        reqs.forEach { $0.task.cancel() }
        dls.forEach { $0.task.cancel() }
        ups.forEach { $0.task.cancel() }
        socks.forEach { $0.task.cancel(with: .goingAway, reason: nil) }
        session.invalidateAndCancel()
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
        nextTaskNum += 1
        let passedId = stringOrIntId(params["requestTaskId"])
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.dataTask(with: req)
        requestTasks[task.taskIdentifier] = RequestContext(
            taskId: taskId,
            task: task,
            responseType: responseType,
            enableChunked: enableChunked
        )
        requestIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        if !deferResume {
            task.resume()
        }
        return ["errMsg": "createRequestTask:ok", "requestTaskId": taskId]
    }

    public func resumeRequestTask(taskId: String) {
        guard !taskId.isEmpty else { return }
        lock.lock()
        let task = requestIdToTaskIdent[taskId].flatMap { requestTasks[$0]?.task }
        lock.unlock()
        task?.resume()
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

    public func createDownloadTask(params: [String: Any]) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: Self.normalizedURLString(urlStr)) else {
            return ["errMsg": "createDownloadTask:fail invalid url"]
        }
        var req = URLRequest(url: url)
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)

        lock.lock()
        nextTaskNum += 1
        let passedId = stringOrIntId(params["downloadTaskId"])
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.downloadTask(with: req)
        downloadTasks[task.taskIdentifier] = DownloadContext(
            taskId: taskId,
            task: task,
            explicitFilePath: params["filePath"] as? String
        )
        downloadIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        task.resume()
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

    public func createUploadTask(params: [String: Any]) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: urlStr),
              let filePath = params["filePath"] as? String else {
            return ["errMsg": "createUploadTask:fail invalid arguments"]
        }
        let fieldName = (params["name"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "file"
        guard let resolved = fileSystem.resolve(filePath),
              case .local(let localURL, _) = resolved,
              let fileData = try? Data(contentsOf: localURL) else {
            return ["errMsg": "createUploadTask:fail file not found"]
        }

        let boundary = "----WXUploadBoundary\(UUID().uuidString.replacingOccurrences(of: "-", with: ""))"
        var body = Data()
        if let formData = params["formData"] as? [String: Any] {
            for (k, v) in formData {
                body.append(Data("--\(boundary)\r\n".utf8))
                body.append(Data("Content-Disposition: form-data; name=\"\(k)\"\r\n\r\n".utf8))
                body.append(Data("\(v)\r\n".utf8))
            }
        }
        let filename = localURL.lastPathComponent.isEmpty ? "upload.bin" : localURL.lastPathComponent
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
        nextTaskNum += 1
        let passedId = stringOrIntId(params["uploadTaskId"])
        let taskId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.uploadTask(with: req, from: body)
        uploadTasks[task.taskIdentifier] = UploadContext(taskId: taskId, task: task)
        uploadIdToTaskIdent[taskId] = task.taskIdentifier
        lock.unlock()

        task.resume()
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

    public func createSocketTask(params: [String: Any]) -> [String: Any] {
        guard let urlStr = params["url"] as? String,
              let url = URL(string: urlStr) else {
            return ["errMsg": "createSocketTask:fail invalid url"]
        }
        var req = URLRequest(url: url)
        if let timeoutMs = params["timeout"] as? Double, timeoutMs > 0 {
            req.timeoutInterval = timeoutMs / 1000.0
        }
        applyHeaders(params["header"] as? [String: Any], to: &req)
        if let protocols = params["protocols"] as? [String], !protocols.isEmpty {
            req.setValue(protocols.joined(separator: ", "), forHTTPHeaderField: "Sec-WebSocket-Protocol")
        }

        lock.lock()
        nextTaskNum += 1
        let passedId = stringOrIntId(params["socketTaskId"])
        let socketId = passedId.isEmpty ? String(nextTaskNum) : passedId
        let task = session.webSocketTask(with: req)
        socketTasks[task.taskIdentifier] = SocketContext(socketId: socketId, task: task)
        socketIdToTaskIdent[socketId] = task.taskIdentifier
        lock.unlock()

        task.resume()
        receiveNextSocketMessage(task: task, socketId: socketId)
        return ["errMsg": "createSocketTask:ok", "socketTaskId": socketId]
    }

    public func operateSocketTask(params: [String: Any], completion: @escaping ([String: Any]) -> Void) {
        let socketId = stringOrIntId(params["socketTaskId"])
        let op = params["operationType"] as? String ?? ""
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
        case "close":
            let code = URLSessionWebSocketTask.CloseCode(rawValue: params["code"] as? Int ?? 1000) ?? .normalClosure
            let reason = (params["reason"] as? String).map { Data($0.utf8) }
            ctx.task.cancel(with: code, reason: reason)
            completion(["errMsg": "operateSocketTask:ok"])
        default:
            completion(["errMsg": "operateSocketTask:fail invalid operationType"])
        }
    }

    // MARK: - URLSession Delegates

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
        if var ctx = requestTasks[dataTask.taskIdentifier] {
            if ctx.enableChunked {
                lock.unlock()
                emitEvent("onRequestTaskStateChange", [
                    "requestTaskId": ctx.taskId,
                    "state": "chunked",
                    "__nativeBuffers__": [["key": "data", "base64": data.base64EncodedString()]]
                ])
                return
            }
            ctx.dataBuffer.append(data)
            requestTasks[dataTask.taskIdentifier] = ctx
        } else if var uctx = uploadTasks[dataTask.taskIdentifier] {
            uctx.dataBuffer.append(data)
            uploadTasks[dataTask.taskIdentifier] = uctx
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
        if let dctx = downloadTasks.removeValue(forKey: task.taskIdentifier), let error {
            downloadIdToTaskIdent.removeValue(forKey: dctx.taskId)
            lock.unlock()
            emitEvent("onDownloadTaskStateChange", [
                "downloadTaskId": dctx.taskId,
                "state": "fail",
                "errMsg": "downloadFile:fail \(error.localizedDescription)"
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
        lock.unlock()
        guard let dctx else { return }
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
        let destWx: String
        let destURL: URL
        if let explicit = dctx.explicitFilePath, !explicit.isEmpty,
           let res = fileSystem.resolve(explicit), case .local(let u, true) = res {
            destWx = explicit
            destURL = u
        } else {
            let tmp = fileSystem.makeTempPath(ext: ext.isEmpty ? "tmp" : ext)
            destWx = tmp.wxPath
            destURL = tmp.fileURL
        }
        do {
            try FileManager.default.createDirectory(at: destURL.deletingLastPathComponent(), withIntermediateDirectories: true)
            if FileManager.default.fileExists(atPath: destURL.path) {
                try FileManager.default.removeItem(at: destURL)
            }
            try FileManager.default.moveItem(at: location, to: destURL)
            let attrs = try? FileManager.default.attributesOfItem(atPath: destURL.path)
            let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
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
                "errMsg": "downloadFile:fail \(error.localizedDescription)"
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
        if let sctx { socketIdToTaskIdent.removeValue(forKey: sctx.socketId) }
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
                if stillTracked { self.socketIdToTaskIdent.removeValue(forKey: socketId) }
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
        if lowercasedName.isEmpty || lowercasedName.hasPrefix(":") {
            return true
        }
        switch lowercasedName {
        case "host", "content-length", "connection", "transfer-encoding",
             "upgrade", "te", "proxy-connection", "keep-alive":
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
        var hasReferer = false
        if let raw {
            for (k, v) in raw {
                let lower = k.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                guard !Self.isForbiddenHeaderName(lower),
                      let sanitized = Self.sanitizedHeaderValue(v) else { continue }
                if lower == "user-agent" { hasUA = true }
                if lower == "referer" { hasReferer = true }
                req.setValue(sanitized, forHTTPHeaderField: k)
            }
        }
        if !hasUA { req.setValue(userAgent, forHTTPHeaderField: "User-Agent") }
        if !hasReferer { req.setValue(referer, forHTTPHeaderField: "Referer") }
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
