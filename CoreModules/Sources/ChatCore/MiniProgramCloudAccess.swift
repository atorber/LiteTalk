import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

/// CloudBase HTTP access is not WeChat's private WACloud protocol. Only a native
/// reviewer can bind one verified application and an exact, registered gateway.
/// A package's app-config, environment name or JS arguments never grant access.
struct MiniProgramCloudBinding: Sendable {
    struct Endpoint: Hashable, Sendable {
        let env: String
        let origin: URL

        init?(_ value: String) {
            let raw = value.lowercased()
            guard let url = URL(string: raw.contains("://") ? raw : "https://" + raw),
                let host = url.host, url.scheme == "https", url.port == nil || url.port == 443,
                url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
                url.path.isEmpty || url.path == "/",
                let env = host.split(separator: ".").first.map(String.init),
                env.range(of: #"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$"#, options: .regularExpression) != nil,
                [
                    ".api.tcloudbasegateway.com", ".api.tcloudbasegateway.cn", ".api.tcloudbasegateway.com.cn",
                    ".api.intl.tcloudbasegateway.com",
                ].contains(where: { host == env + $0 }),
                let origin = URL(string: "https://" + host)
            else { return nil }
            self.env = env
            self.origin = origin
        }

        /// This only rejects the wrong credential *type*. Signature validation
        /// and all access decisions still belong to the CloudBase gateway.
        func acceptsPublishableKey(_ value: String) -> Bool {
            guard (30...4096).contains(value.utf8.count),
                value.utf8.allSatisfy({ byte in
                    (65...90).contains(byte) || (97...122).contains(byte) || (48...57).contains(byte)
                        || byte == 45 || byte == 46 || byte == 95
                })
            else { return false }
            let pieces = value.split(separator: ".", omittingEmptySubsequences: false)
            guard pieces.count == 3, pieces.allSatisfy({ !$0.isEmpty }) else { return false }
            func claims(_ section: Substring) -> [String: Any]? {
                var part = section.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
                part += String(repeating: "=", count: (4 - part.utf8.count % 4) % 4)
                guard let bytes = Data(base64Encoded: part) else { return nil }
                return try? JSONSerialization.jsonObject(with: bytes) as? [String: Any]
            }
            let primary =
                origin.host == env + ".api.intl.tcloudbasegateway.com"
                ? origin.absoluteString : "https://" + env + ".api.tcloudbasegateway.com"
            guard let header = claims(pieces[0]), let algorithm = header["alg"] as? String,
                !algorithm.isEmpty, algorithm.lowercased() != "none",
                let payload = claims(pieces[1]), payload["role"] as? String == "anon",
                payload["sub"] as? String == "anon",
                payload["aud"] as? String == env,
                let issuer = payload["iss"] as? String,
                issuer == primary + "/auth/v1" || issuer == origin.absoluteString + "/auth/v1",
                payload["project_id"] == nil || payload["project_id"] as? String == env,
                payload["scope"] == nil || payload["scope"] as? String == "anonymous",
                (payload["meta"] as? [String: Any])?["platform"] as? String == "PublishableKey"
            else { return false }
            if let expires = payload["exp"] {
                guard let expires = expires as? Double, expires > Date().timeIntervalSince1970 else { return false }
            }
            return true
        }
    }

    enum Identity: Sendable {
        case publicAccess(String)
        case existingWeChatUser
    }

    static func endpoints(_ session: MiniProgramSessionHandle) -> [Endpoint] {
        let launch = session.launchInfo
        guard !session.sessionId.isEmpty, session.sessionId != "offline_demo", !launch.isBuiltInDemo,
            launch.localWxapkgBase64 == nil, launch.accountUsername?.isEmpty == false,
            session.metadata.appVersion > 0, launch.appId == session.metadata.appId,
            launch.appId.range(of: #"^wx[0-9a-f]{16}$"#, options: .regularExpression) != nil
        else { return [] }
        let policy = MiniProgramNetworkPolicy(session.metadata)
        return Array(
            Set(
                (session.metadata.requestDomains ?? []).compactMap(Endpoint.init).filter {
                    policy.allows($0.origin, for: .request)
                })
        ).sorted { $0.origin.absoluteString < $1.origin.absoluteString }
    }

    /// A public route is explicitly selected from platform metadata, never
    /// derived from a package's service name. It carries no gateway bearer.
    static func publicHosts(_ metadata: MiniProgramMetadata, socket: Bool) -> [String] {
        let policy = MiniProgramNetworkPolicy(metadata)
        let domains = socket ? metadata.wsRequestDomains : metadata.requestDomains
        let scheme = socket ? "wss" : "https"
        let allowed =
            socket ? [".run.tcloudbase.com"] : [".app.tcloudbase.com", ".service.tcloudbase.com", ".wxcloudrun.com"]
        let hosts: [String] = (domains ?? []).compactMap { item in
            let raw = item.lowercased()
            guard let url = URL(string: raw.contains("://") ? raw : scheme + "://" + raw),
                let host = url.host, (url.port ?? 443) == 443, url.query == nil, url.fragment == nil,
                url.path.isEmpty || url.path == "/", policy.allows(url, for: socket ? .socket : .request),
                allowed.contains(where: { host.hasSuffix($0) }),
                host.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({
                    String($0).range(of: #"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$"#, options: .regularExpression) != nil
                })
            else { return nil }
            return host
        }
        return Set(hosts).sorted()
    }

    let game: Bool
    let gatewayHost: String?
    let socketHost: String?
    let socketService: String?
    let endpoint: Endpoint
    let identity: Identity
    let functions, services, collections: Set<String>
    let bucket: String?
    let allowWrites: Bool
    let allowSnapshotWatch: Bool
    let canUpload: Bool
    let canDownload: Bool
    let appID: String
    private let owner: String
    private let version: UInt32
    private let channel: UInt32

    static func objectHost(_ host: String, bucket: String, upload: Bool) -> Bool {
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        let cos =
            labels.count == 5 && labels[0] == bucket && labels[1] == "cos" && !labels[2].isEmpty
            && labels[3] == "myqcloud" && labels[4] == "com"
        return cos || (!upload && host == bucket + ".tcb.qcloud.la")
    }

    static func hasStorageDomain(_ metadata: MiniProgramMetadata, bucket: String?, upload: Bool) -> Bool {
        guard let bucket else { return false }
        let policy = MiniProgramNetworkPolicy(metadata)
        let domains = upload ? metadata.uploadDomains : metadata.downloadDomains
        return (domains ?? []).contains { raw in
            let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let url = URL(string: text.contains("://") ? text : "https://" + text),
                let host = url.host?.lowercased(), (url.port ?? 443) == 443,
                policy.allows(url, for: upload ? .upload : .download)
            else { return false }
            return objectHost(host, bucket: bucket, upload: upload)
        }
    }

    static func resource(_ value: String) -> Bool {
        !value.isEmpty && value.utf8.count <= 64
            && value.utf8.allSatisfy {
                (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || $0 == 45 || $0 == 95
            }
    }

    init?(
        session: MiniProgramSessionHandle, endpoint: Endpoint, identity: Identity,
        functions: Set<String> = [], services: Set<String> = [], collections: Set<String> = [],
        bucket: String? = nil, allowWrites: Bool = false, allowSnapshotWatch: Bool = false,
        gatewayHost: String? = nil, socketHost: String? = nil, socketService: String? = nil, game: Bool = false
    ) {
        guard let owner = session.launchInfo.accountUsername, Self.endpoints(session).contains(endpoint),
            [functions, services, collections].allSatisfy({ $0.count <= 24 && $0.allSatisfy(Self.resource) }),
            gatewayHost.map({ Self.publicHosts(session.metadata, socket: false).contains($0) }) ?? true,
            (socketHost == nil) == (socketService == nil),
            socketHost.map({ Self.publicHosts(session.metadata, socket: true).contains($0) }) ?? true,
            socketService.map(services.contains) ?? true,
            !allowSnapshotWatch || !collections.isEmpty,
            !functions.isEmpty || !services.isEmpty || !collections.isEmpty || bucket != nil || gatewayHost != nil
        else { return nil }
        if case .publicAccess(let key) = identity, !endpoint.acceptsPublishableKey(key) { return nil }
        if let bucket {
            guard bucket.utf8.count <= 63,
                bucket.range(of: #"^[a-z0-9][a-z0-9-]*-[0-9]{5,20}$"#, options: .regularExpression) != nil,
                !bucket.contains("\n")
            else { return nil }
        }
        self.canDownload = Self.hasStorageDomain(session.metadata, bucket: bucket, upload: false)
        self.canUpload = allowWrites && Self.hasStorageDomain(session.metadata, bucket: bucket, upload: true)
        guard bucket == nil || canDownload || allowWrites else { return nil }
        if game {
            // WK games have no privileged service VM. Public, named resources
            // only; never inherit a page grant, account login or storage access.
            guard case .publicAccess = identity, session.launchInfo.versionType == 0,
                !allowWrites, bucket == nil, gatewayHost == nil, socketHost == nil
            else { return nil }
        }
        self.game = game
        self.gatewayHost = gatewayHost
        self.socketHost = socketHost
        self.socketService = socketService
        self.endpoint = endpoint
        self.appID = session.launchInfo.appId
        self.owner = owner
        self.version = session.metadata.appVersion
        self.channel = session.launchInfo.versionType
        self.identity = identity
        self.functions = functions
        self.services = services
        self.collections = collections
        self.bucket = bucket
        self.allowWrites = allowWrites
        self.allowSnapshotWatch = allowSnapshotWatch
    }

    func valid(for session: MiniProgramSessionHandle) -> Bool {
        appID == session.launchInfo.appId && version == session.metadata.appVersion
            && owner == session.launchInfo.accountUsername && channel == session.launchInfo.versionType
            && Self.endpoints(session).contains(endpoint)
            && (gatewayHost.map({ Self.publicHosts(session.metadata, socket: false).contains($0) }) ?? true)
            && (socketHost.map({ Self.publicHosts(session.metadata, socket: true).contains($0) }) ?? true)
            && (!canDownload || Self.hasStorageDomain(session.metadata, bucket: bucket, upload: false))
            && (!canUpload || Self.hasStorageDomain(session.metadata, bucket: bucket, upload: true))
    }

    var supported: Set<String> {
        var result: Set<String> = ["cloud", "cloud.init", "cloud.Cloud"]
        if !functions.isEmpty { result.insert("cloud.callFunction") }
        if !services.isEmpty { result.insert("cloud.callContainer") }
        if gatewayHost != nil {
            result.formUnion([
                "cloud.services.Gateway", "cloud.services.Gateway.call", "cloud.services.Gateway.request",
            ])
        }
        if socketHost != nil { result.insert("cloud.connectContainer") }
        if !collections.isEmpty { result.insert("cloud.database") }
        if allowSnapshotWatch { result.insert("cloud.database.watch") }
        if canDownload { result.formUnion(["cloud.downloadFile", "cloud.getTempFileURL"]) }
        if canUpload { result.insert("cloud.uploadFile") }
        if allowWrites && bucket != nil { result.insert("cloud.deleteFile") }
        return result
    }
}

struct MiniProgramCloudError: Error, Sendable {
    let reason: String
    let status: Int?
    let requestID: String?
    init(_ reason: String, status: Int? = nil, requestID: String? = nil) {
        self.reason = reason
        self.status = status
        self.requestID = requestID
    }
    static let invalid = Self("invalid parameters")
    static let denied = Self("resource not authorized")
    static let interrupted = Self("cancelled or inactive session")
    static let malformed = Self("invalid cloud response")
    static let unavailable = Self("WACloud SDK unavailable")
}

/// Dedicated, cookie-free transport. It is deliberately not a general request
/// API. In particular no redirect can carry a login code, bearer or COS grant.
struct MiniProgramCloudHTTP: Sendable {
    struct Response: Sendable {
        let status: Int
        let bytes: Data
        var requestID: String?
        var mime: String?
        func json() throws -> Any {
            guard let result = try? JSONSerialization.jsonObject(with: bytes, options: [.fragmentsAllowed]) else {
                throw MiniProgramCloudError.malformed
            }
            return result
        }
        func object() throws -> [String: Any] {
            guard let dict = try json() as? [String: Any] else { throw MiniProgramCloudError.malformed }
            return dict
        }
        func require(_ accepted: Set<Int>) throws {
            guard accepted.contains(status) else {
                // Never echo a server body, URL, signed query or token on failure.
                throw MiniProgramCloudError("cloud returned HTTP \(status)", status: status, requestID: requestID)
            }
        }
    }
    typealias Exchange = @Sendable (URLRequest, Int) async throws -> Response
    enum TransferEvent: Sendable {
        case bytes(Int64, Int64)
        case headers(String?, Int64)
    }
    typealias Observer = @Sendable (TransferEvent) -> Void
    typealias MeasuredExchange = @Sendable (URLRequest, Int, Observer?) async throws -> Response
    private let run: MeasuredExchange
    init(exchange: @escaping Exchange) { self.run = { request, limit, _ in try await exchange(request, limit) } }
    init(measured: @escaping MeasuredExchange) { self.run = measured }
    func exchange(_ request: URLRequest, _ limit: Int, observe: Observer? = nil) async throws -> Response {
        try await run(request, limit, observe)
    }

    final class NoRedirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        let observe: Observer?
        init(_ observe: Observer?) { self.observe = observe }

        func urlSession(
            _ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
            totalBytesSent: Int64, totalBytesExpectedToSend: Int64
        ) {
            if totalBytesExpectedToSend > 0 && totalBytesSent < totalBytesExpectedToSend {
                observe?(.bytes(totalBytesSent, totalBytesExpectedToSend))
            }
        }
        func urlSession(
            _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
        ) {
            completionHandler(nil)
        }
    }
    static let live = Self { request, limit, observe in
        try Task.checkCancellation()
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpShouldSetCookies = false
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.timeoutIntervalForRequest = 15
        configuration.timeoutIntervalForResource = 45
        let session = URLSession(configuration: configuration, delegate: NoRedirect(observe), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (bytes, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse, http.url == request.url, http.expectedContentLength <= limit
        else {
            throw MiniProgramCloudError.malformed
        }
        if let observe, (200...299).contains(http.statusCode) {
            // Only metadata of the approved object; never expose signed headers.
            observe(.headers(http.mimeType, http.expectedContentLength))
        }
        let total = http.expectedContentLength
        let reportDownload =
            observe != nil && request.httpMethod == "GET" && total > 0
            && http.value(forHTTPHeaderField: "Content-Encoding") == nil
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { throw MiniProgramCloudError("response too large") }
            if data.count % 16384 == 0 { try Task.checkCancellation() }
            data.append(byte)
            if reportDownload, data.count % 65536 == 0, data.count < total {
                observe?(.bytes(Int64(data.count), total))
            }
        }
        try Task.checkCancellation()
        let rid = http.value(forHTTPHeaderField: "X-Request-Id")
        return Response(
            status: http.statusCode, bytes: data,
            requestID: rid.flatMap { MiniProgramCloudBinding.resource($0) ? $0 : nil }, mime: http.mimeType)
    }
}
#endif
