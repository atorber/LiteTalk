import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

/// A grant lives in one coordinator. There is no ambient account credential,
/// persistent cookie, page-supplied gateway, or retry of a business request.
@MainActor
final class MiniProgramCloud {
    typealias Binding = MiniProgramCloudBinding
    typealias Failure = MiniProgramCloudError
    typealias Response = MiniProgramCloudHTTP.Response
    typealias Object = [String: Any]
    typealias Review = @MainActor (_ title: String, _ reason: String, _ ticket: UUID) async -> Bool

    struct Operation {
        let method: String
        let path: String
        var query: [URLQueryItem] = []
        var body: Any?
        var confirmation: String?
        var expected: Set<Int> = [200]
        var timeout: TimeInterval?
    }

    let binding: Binding
    let policy: MiniProgramNetworkPolicy
    let files: MiniProgramFileSystem
    private let sessionID: String
    private let transport: MiniProgramCloudHTTP
    private let bridge: MiniProgramBridgeHandler
    private let current: @MainActor () -> Bool
    private let approve: Review
    private let cancelPrompt: @MainActor (UUID) -> Void
    private var approvals: Set<UUID> = []
    private let publishTransfer: @MainActor (Object) -> Void
    let publishSnapshot: @MainActor (Object) -> Void
    var observations = [String: Observation]()
    let socketMetadata: MiniProgramMetadata
    let publishSocket: @MainActor (Object) -> Void
    var socketTransport: (any MiniProgramCloudSocket)?
    var channels = Set<String>()
    private struct Transfer {
        let callback: Int
        let uploading: Bool
        var lastPercent = -1
    }
    private var transfers = [String: Transfer]()
    private var jobs = [Int: Task<String, Never>]()
    private var consumed = [Int]()
    private var active = true
    private var authTask: Task<Credential, Error>?
    private var attemptedLogin = false
    private var credential: Credential?
    private let deviceID = UUID().uuidString
    private var generation = UUID()
    private var transaction: Transaction?

    struct Transaction {
        let handle: String
        let remote: String
        let deadline: ContinuousClock.Instant
    }
    private struct Credential {
        let bearer: String
        let expires: ContinuousClock.Instant
    }

    init?(
        binding: Binding, session: MiniProgramSessionHandle, files: MiniProgramFileSystem,
        transport: MiniProgramCloudHTTP, bridge: @escaping MiniProgramBridgeHandler,
        current: @escaping @MainActor () -> Bool, approve: @escaping Review,
        cancelPrompt: @escaping @MainActor (UUID) -> Void,
        publishTransfer: @escaping @MainActor (Object) -> Void = { _ in },
        publishSnapshot: @escaping @MainActor (Object) -> Void = { _ in },
        publishSocket: @escaping @MainActor (Object) -> Void = { _ in }
    ) {
        guard binding.valid(for: session), current() else { return nil }
        self.binding = binding
        self.sessionID = session.sessionId
        self.files = files
        self.transport = transport
        self.bridge = bridge
        self.policy = MiniProgramNetworkPolicy(session.metadata)
        self.current = current
        self.approve = approve
        self.cancelPrompt = cancelPrompt
        self.publishTransfer = publishTransfer
        self.publishSnapshot = publishSnapshot
        self.publishSocket = publishSocket
        self.socketMetadata = session.metadata
    }

    func invalidate() {
        guard active else { return }
        active = false
        suspend()
    }

    private func suspend() {
        generation = UUID()
        for job in jobs.values { job.cancel() }
        jobs.removeAll()
        transfers.removeAll()
        for watch in observations.values { watch.task.cancel() }
        observations.removeAll()
        channels.removeAll()
        socketTransport?.cancelAll()
        socketTransport = nil
        authTask?.cancel()
        authTask = nil
        credential = nil
        transaction = nil
        for id in approvals { cancelPrompt(id) }
        approvals.removeAll()
    }

    func check() throws {
        guard active, !Task.isCancelled, current() else { throw Failure.interrupted }
    }

    func review(_ title: String, _ message: String) async throws {
        try check()
        let ticket = UUID()
        approvals.insert(ticket)
        defer { approvals.remove(ticket) }
        let allowed = await withTaskCancellationHandler(
            operation: { await approve(title, message, ticket) },
            onCancel: {
                Task { @MainActor [weak self] in
                    guard let self, self.approvals.contains(ticket) else { return }
                    self.cancelPrompt(ticket)
                }
            })
        guard allowed else { throw Failure("cancel") }
        try check()
    }

    nonisolated static func errorJSON(_ failure: Failure) -> String {
        var out: Object = ["errMsg": "ltCloudOperation:fail " + failure.reason]
        if let status = failure.status { out["statusCode"] = status }
        if let id = failure.requestID { out["requestID"] = id }
        return String(decoding: (try? JSONSerialization.data(withJSONObject: out)) ?? Data("{}".utf8), as: UTF8.self)
    }

    /// Requests are keyed by the base library's own service callback ID. Never
    /// accept a caller-provided identifier to resurrect an earlier write.
    func call(_ raw: String, callback: Int) async -> String {
        guard active, current(), !Task.isCancelled else { return Self.errorJSON(.interrupted) }
        guard callback > 0, jobs[callback] == nil, !consumed.contains(callback) else {
            return Self.errorJSON(Failure("busy or duplicate request"))
        }
        guard raw.utf8.count <= 1024 * 1024,
            let params = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? Object,
            params["env"] as? String == binding.endpoint.env, let method = params["method"] as? String,
            let arguments = params["arguments"] as? Object
        else { return Self.errorJSON(.invalid) }
        if binding.game
            && ![
                "database.get", "database.count", "database.watch", "database.unwatch",
                "callFunction", "callContainer",
            ].contains(method)
        {
            return Self.errorJSON(.denied)
        }
        consumed.append(callback)
        if consumed.count > 256 { consumed.removeFirst() }
        if method == "database.unwatch" {
            guard let id = arguments["id"] as? String, Binding.resource(id) else { return Self.errorJSON(.invalid) }
            observations.removeValue(forKey: id)?.task.cancel()
            if observations.isEmpty && jobs.isEmpty { authTask?.cancel() }
            return #"{"errMsg":"ltCloudOperation:ok"}"#
        }
        if method == "abortTransfer" {
            guard let key = arguments["id"] as? String, let item = transfers[key],
                let job = jobs[item.callback]
            else { return Self.errorJSON(.invalid) }
            job.cancel()
            if observations.isEmpty && jobs.values.allSatisfy({ $0.isCancelled }) { authTask?.cancel() }
            return #"{"errMsg":"ltCloudOperation:ok"}"#
        }
        guard jobs.count < 12 else { return Self.errorJSON(Failure("busy")) }
        let transfer = params["transfer"] as? String
        if params["transfer"] != nil {
            guard let transfer, Binding.resource(transfer), transfers[transfer] == nil,
                method == "downloadFile" || method == "uploadFile"
            else { return Self.errorJSON(.invalid) }
            transfers[transfer] = Transfer(callback: callback, uploading: method == "uploadFile")
        }
        let epoch = generation
        let task = Task { @MainActor [weak self] () -> String in
            guard let self else { return Self.errorJSON(.interrupted) }
            do {
                try self.check()
                var payload = try await self.process(method, params: arguments, transfer: transfer)
                try self.check()
                payload["errMsg"] = "ltCloudOperation:ok"
                guard JSONSerialization.isValidJSONObject(payload),
                    let data = try? JSONSerialization.data(withJSONObject: payload), data.count <= 6 * 1024 * 1024
                else {
                    throw Failure.malformed
                }
                return String(decoding: data, as: UTF8.self)
            } catch let error as Failure { return Self.errorJSON(error) } catch is CancellationError {
                return Self.errorJSON(.interrupted)
            } catch { return Self.errorJSON(Failure("cloud network unavailable")) }
        }
        jobs[callback] = task
        let response = await withTaskCancellationHandler(operation: { await task.value }, onCancel: { task.cancel() })
        guard generation == epoch else { return Self.errorJSON(.interrupted) }
        jobs.removeValue(forKey: callback)
        if let transfer {
            transfers.removeValue(forKey: transfer)
            if task.isCancelled { return Self.errorJSON(Failure("abort")) }
        }
        return active && current() && !Task.isCancelled ? response : Self.errorJSON(.interrupted)
    }

    private func process(_ method: String, params p: Object, transfer: String?) async throws -> Object {
        switch method {
        case "callFunction":
            guard let name = p["name"] as? String, binding.functions.contains(name),
                let data = (p["data"] ?? Object()) as? Object
            else { throw Failure.denied }
            if binding.game {
                try await review("允许调用小游戏云函数？", "\(binding.appID) · \(binding.endpoint.env)\n函数：\(name)。此操作可能修改云端数据。")
            }
            let response = try await send(.init(method: "POST", path: "/v1/functions/" + name, body: data))
            var result = try Self.content(response)
            var id = response.requestID
            // The v1 endpoint normally returns the function's raw result. Only
            // unwrap the documented result+requestId envelope, not business fields.
            if let dict = result as? Object, dict.count == 2, let nested = dict["result"],
                let request = dict["requestId"] as? String, Binding.resource(request),
                id == nil || id == request
            {
                result = nested
                id = request
            }
            return Self.withID(["result": result], id)
        case "connectContainer": return try connect(p)
        case "socket.send", "socket.close": return try await operateChannel(method, p)
        case "callContainer", "Gateway.call", "Gateway.request":
            let response: Response
            if method == "callContainer" {
                guard let service = p["service"] as? String, binding.services.contains(service) else {
                    throw Failure.invalid
                }
                let op = try container(p, prefix: "/v1/cloudrun/" + service)
                if binding.game {
                    try await review(
                        "允许调用小游戏云托管？",
                        "\(binding.appID) · \(binding.endpoint.env)\n服务：\(service) · \(op.method)。此操作可能修改云端数据。")
                }
                response = try await send(op)
            } else {
                let request = try publicRoute(p, socket: false)
                response = try await exchange(request)
                try response.require([200,201,202,204])
            }
            var header = [String: String]()
            if let id = response.requestID { header["x-request-id"] = id }
            if let mime = response.mime { header["content-type"] = mime }
            var output: Object = ["statusCode": response.status, "header": header]
            if p["dataType"] as? String == "text" {
                guard let value = String(data: response.bytes, encoding: .utf8) else { throw Failure.malformed }
                output["data"] = value
            } else {
                output["data"] = try Self.content(response)
            }
            if let id = response.requestID { output["callID"] = id }
            return Self.withID(output, response.requestID)
        case "getTempFileURL", "downloadFile", "uploadFile", "deleteFile":
            return try await storage(method, p, transfer: transfer)
        case "database.watch":
            try observeSnapshot(p)
            return [:]
        case "database.startTransaction", "database.commit", "database.rollback":
            return try await transactionControl(method, p)
        case "database.get", "database.add", "database.set", "database.update", "database.remove", "database.count",
            "database.aggregate":
            let handle = p["transaction"] as? String
            // A pending confirmation belongs to exactly one open transaction.
            // Commit and rollback cannot race that prompt or an in-flight write.
            if handle != nil {
                guard !changingTransaction else { throw Failure("transaction busy") }
                changingTransaction = true
            }
            defer { if handle != nil { changingTransaction = false } }
            let op = try databaseOperation(method, p, transactionID: try transactionID(handle))
            let response = try await send(op, inTransaction: handle)
            if let handle { _ = try transactionID(handle) }
            return try Self.databaseResponse(method, p, response)
        default: throw Failure("unsupported cloud operation")
        }
    }

    func container(_ p: Object, prefix: String = "") throws -> Operation {
        guard let path = p["path"] as? String, path.utf8.count <= 2048, path.hasPrefix("/"), !path.hasPrefix("//"),
            !path.contains("#"), !path.contains("\\"), !path.utf8.contains(where: { $0 < 32 || $0 == 127 }),
            let parts = URLComponents(string: path), parts.scheme == nil, parts.host == nil,
            let method = (p["verb"] ?? "GET") as? String, ["GET", "POST"].contains(method)
        else { throw Failure.invalid }
        let segments = parts.percentEncodedPath.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
        for (index, item) in segments.enumerated() {
            guard item != ".", item != "..", !item.isEmpty || index == segments.count - 1,
                item.utf8.allSatisfy({
                    (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0)
                        || [45, 46, 95, 126].contains($0)
                })
            else { throw Failure.invalid }
        }
        let data = (p["data"] ?? Object()) as? Object
        guard let data, data.count <= 80 else { throw Failure.invalid }
        var query = parts.queryItems ?? []
        if method == "GET" {
            for key in data.keys.sorted() {
                guard let raw = data[key], raw is NSNumber || raw is String else { throw Failure.invalid }
                let value: String
                if let n = raw as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() {
                    value = n.boolValue ? "true" : "false"
                } else {
                    value = String(describing: raw)
                }
                query.append(.init(name: key, value: value))
            }
        }
        guard query.count <= 100,
            query.allSatisfy({ !$0.name.isEmpty && $0.name.utf8.count <= 256 && ($0.value?.utf8.count ?? 0) <= 4096 })
        else { throw Failure.invalid }
        guard let type = (p["dataType"] ?? "json") as? String, ["text", "json"].contains(type) else {
            throw Failure.invalid
        }
        var timeout: TimeInterval?
        if let value = p["timeout"] {
            guard let ms = value as? Int, let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
                (1...45000).contains(ms)
            else { throw Failure.invalid }
            timeout = TimeInterval(ms) / 1000
        }
        return Operation(
            method: method, path: prefix + parts.percentEncodedPath, query: query,
            body: method == "GET" ? nil : data,
            expected: [200, 201, 202, 204], timeout: timeout)
    }

    static func withID(_ obj: Object, _ id: String?) -> Object {
        var result = obj
        if let id { result["requestID"] = id }
        return result
    }

    private static func content(_ response: Response) throws -> Any {
        if response.status == 204 { return NSNull() }
        if response.mime?.lowercased() == "text/plain" {
            guard let text = String(data: response.bytes, encoding: .utf8) else { throw Failure.malformed }
            return text
        }
        if let mime = response.mime, mime.lowercased() != "application/json" && !mime.hasSuffix("+json") {
            throw Failure.malformed
        }
        return try response.json()
    }

    // One native login for concurrent requests. No login code, provider token
    // or refresh token is cached on disk, passed to JavaScript or auto-retried.
    private func bearer() async throws -> String {
        try check()
        switch binding.identity {
        case .publicAccess(let key):
            guard binding.endpoint.acceptsPublishableKey(key) else { throw Failure.denied }
            return key
        case .existingWeChatUser: break
        }
        if let credential, credential.expires > .now { return credential.bearer }
        if let pending = authTask { return try await pending.value.bearer }
        guard !attemptedLogin else { throw Failure("sign in again from cloud settings") }
        attemptedLogin = true
        let epoch = generation
        let pending = Task { @MainActor [weak self] () throws -> Credential in
            guard let self else { throw Failure.interrupted }
            let fresh = try await self.authorize()
            try self.check()
            guard self.generation == epoch else { throw Failure.interrupted }
            self.credential = fresh
            return fresh
        }
        authTask = pending
        defer { if generation == epoch { authTask = nil } }
        let value = try await pending.value
        guard generation == epoch else { throw Failure.interrupted }
        try check()
        return value.bearer
    }

    private func authorize() async throws -> Credential {
        try await review(
            "使用当前微信账号登录云环境？",
            "小程序 \(binding.appID) 将向已登记环境 \(binding.endpoint.env) 提供一次性登录凭证。仅登录已有账号，不自动注册，不同步头像昵称。")
        let receipt = await bridge(sessionID, "login", "{}")
        try check()
        guard receipt.ok,
            let response = try? JSONSerialization.jsonObject(with: Data(receipt.resultJSON.utf8)) as? Object,
            response["errMsg"] as? String == "login:ok", let code = Self.token(response["code"]),
            !code.hasPrefix("demo_code_")
        else {
            throw Failure("mini program login failed")
        }
        let proof = try await authStep(
            "/auth/v1/provider/token", ["provider_id": binding.appID, "provider_code": code])
        guard let provider = Self.token(proof["provider_token"]) else { throw Failure.malformed }
        let auth = try await authStep(
            "/auth/v1/signin/with/provider",
            [
                "provider_id": binding.appID, "provider_token": provider, "force_disable_sign_up": true,
                "sync_profile": false,
            ])
        guard let access = Self.token(auth["access_token"]),
            (auth["token_type"] as? String)?.lowercased() == "bearer",
            let lifetime = auth["expires_in"] as? Int, lifetime > 10, lifetime <= 31_536_000
        else { throw Failure.malformed }
        return Credential(bearer: access, expires: ContinuousClock.now.advanced(by: .seconds(min(lifetime - 5, 3600))))
    }
    private func authStep(_ path: String, _ data: Object) async throws -> Object {
        var request = try build(.init(method: "POST", path: path, body: data))
        request.setValue(deviceID, forHTTPHeaderField: "x-device-id")
        let response = try await exchange(request, limit: 65536)
        try response.require([200])
        return try response.object()
    }
    static func token(_ raw: Any?) -> String? {
        guard let token = raw as? String, (1...8192).contains(token.utf8.count),
            token.utf8.allSatisfy({ (33...126).contains($0) })
        else { return nil }
        return token
    }

    func build(_ operation: Operation) throws -> URLRequest {
        try routedRequest(operation, origin: binding.endpoint.origin, socket: false)
    }

    func routedRequest(_ operation: Operation, origin: URL, socket: Bool) throws -> URLRequest {
        guard operation.path.hasPrefix("/"), !operation.path.hasPrefix("//"),
            var parts = URLComponents(url: origin, resolvingAgainstBaseURL: false)
        else { throw Failure.invalid }
        parts.path = operation.path
        if !operation.query.isEmpty {
            parts.queryItems = operation.query
            parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        }
        guard let url = parts.url, url.absoluteString.utf8.count <= 32_768,
            policy.allows(url, for: socket ? .socket : .request),
            url.host == origin.host
        else { throw Failure.denied }
        var request = URLRequest(url: url)
        request.httpMethod = operation.method
        if let timeout = operation.timeout { request.timeoutInterval = timeout }
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        if let body = operation.body {
            guard JSONSerialization.isValidJSONObject(body),
                let bytes = try? JSONSerialization.data(withJSONObject: body),
                bytes.count <= 1_048_576
            else { throw Failure.invalid }
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = bytes
        }
        return request
    }

    func send(_ op: Operation, inTransaction handle: String? = nil) async throws -> Response {
        var request = try build(op)
        if op.confirmation != nil && !binding.allowWrites { throw Failure.denied }
        let key = try await bearer()
        try check()
        if let reason = op.confirmation {
            try await review("确认云端写入？", "\(binding.appID) · \(binding.endpoint.env)\n\(reason)")
        }
        // Authorization or the transaction may expire while a sheet is open.
        _ = try transactionID(handle)
        switch binding.identity {
        case .publicAccess: guard binding.endpoint.acceptsPublishableKey(key) else { throw Failure.denied }
        case .existingWeChatUser:
            guard let credential, credential.expires > .now, credential.bearer == key else { throw Failure.denied }
        }
        request.setValue("Bearer " + key, forHTTPHeaderField: "Authorization")
        let response = try await exchange(request)
        if response.status == 401 { credential = nil }
        // Never expose the session bearer via echoed request headers or bodies.
        guard response.requestID?.contains(key) != true, response.mime?.contains(key) != true else {
            throw Failure.malformed
        }
        try response.require(op.expected)
        guard response.bytes.range(of: Data(key.utf8)) == nil else { throw Failure.malformed }
        return response
    }

    func exchange(_ request: URLRequest, limit: Int = 4 * 1024 * 1024, transfer: String? = nil) async throws -> Response
    {
        try check()
        var observer: MiniProgramCloudHTTP.Observer?
        if let transfer, let task = transfers[transfer] {
            observer = { [weak self] event in
                Task { @MainActor in self?.report(event, id: transfer, callback: task.callback) }
            }
        }
        let response = try await transport.exchange(request, limit, observe: observer)
        try check()
        guard response.bytes.count <= limit else { throw Failure.malformed }
        return response
    }

    // Only COS data legs can emit progress. Credentials and response bodies
    // are never part of this event, nor are task IDs shared between sessions.
    private func report(_ event: MiniProgramCloudHTTP.TransferEvent, id: String, callback: Int, done: Bool = false) {
        guard active, current(), let task = transfers[id], task.callback == callback,
            jobs[callback]?.isCancelled == false
        else { return }
        var payload: Object = ["id": id]
        switch event {
        case .headers(let mime, let size):
            var header = [String: String]()
            if let mime, mime.utf8.count <= 128 { header["content-type"] = mime }
            if size >= 0 { header["content-length"] = String(size) }
            payload["header"] = header
        case .bytes(let bytes, let total):
            guard bytes >= 0, bytes <= total, total <= 16 * 1024 * 1024, done || (total > 0 && bytes < total) else {
                return
            }
            let percent = done ? 100 : Int(bytes * 100 / total)
            guard percent > task.lastPercent else { return }
            transfers[id]?.lastPercent = percent
            payload["progress"] = percent
            payload[task.uploading ? "totalBytesSent" : "totalBytesWritten"] = bytes
            payload[task.uploading ? "totalBytesExpectedToSend" : "totalBytesExpectedToWrite"] = total
        }
        publishTransfer(payload)
    }

    func finishTransfer(_ id: String?, size: Int) {
        guard let id, let task = transfers[id] else { return }
        report(.bytes(Int64(size), Int64(size)), id: id, callback: task.callback, done: true)
    }

    static let databaseRoot = "/v1/database/instances/(default)/databases/(default)"
    private func transactionID(_ handle: String?) throws -> String? {
        guard let handle else { return nil }
        guard let transaction, transaction.handle == handle, transaction.deadline > .now else {
            throw Failure("transaction unavailable")
        }
        return transaction.remote
    }
    private var changingTransaction = false
    private func transactionControl(_ method: String, _ params: Object) async throws -> Object {
        guard binding.allowWrites, !binding.collections.isEmpty, !changingTransaction else { throw Failure.denied }
        changingTransaction = true
        defer { changingTransaction = false }
        let path = Self.databaseRoot + "/transactions"
        if method == "database.startTransaction" {
            guard params.isEmpty else { throw Failure.invalid }
            if let transaction, transaction.deadline > .now { throw Failure("transaction busy") }
            let response = try await send(.init(method: "POST", path: path, expected: [201]))
            guard let remote = try response.object()["transactionId"] as? String, Binding.resource(remote) else {
                throw Failure.malformed
            }
            let id = UUID().uuidString
            transaction = Transaction(
                handle: id, remote: remote, deadline: ContinuousClock.now.advanced(by: .seconds(60)))
            return ["transaction": id]
        }
        guard let handle = params["transaction"] as? String, let remote = try transactionID(handle) else {
            throw Failure.invalid
        }
        transaction = nil
        let suffix = method == "database.commit" ? "commit" : "rollback"
        let response = try await send(.init(method: "POST", path: path + "/" + remote + "/" + suffix, expected: [204]))
        return Self.withID([:], response.requestID)
    }
}
#endif
