import Foundation
import XCTest

@testable import ChatCore

#if os(macOS)
import JavaScriptCore

/// No live account, service or object storage. Requests must terminate in the
/// supplied recorder, including the negative and interrupted cases.
@MainActor
final class MiniProgramCloudTests: XCTestCase {
    typealias Grant = MiniProgramCloudBinding
    typealias Cloud = MiniProgramCloud
    typealias Reply = MiniProgramCloudHTTP.Response
    typealias Object = [String: Any]
    nonisolated static let app = "wx0123456789abcdef"
    nonisolated static let env = "unit-cloud-1"
    nonisolated static let gateway = "https://unit-cloud-1.api.tcloudbasegateway.com"
    nonisolated static let publicHost = "unit.sh.app.tcloudbase.com"
    nonisolated static let socketHost = "unit.ap-shanghai.run.tcloudbase.com"
    nonisolated static let bucket = "unit-files-1234567890"
    nonisolated static let storage = "https://unit-files-1234567890.cos.ap-shanghai.myqcloud.com"
    nonisolated static let fileID = "cloud://unit-cloud-1.unit-files-1234567890/folder/picture.png"
    nonisolated static func publishable(_ override: Object = [:]) throws -> String {
        let claims: Object = [
            "role": "anon", "sub": "anon", "meta": ["platform": "PublishableKey"], "aud": env,
            "iss": gateway + "/auth/v1",
        ]
        func segment(_ dict: Object) throws -> String {
            try JSONSerialization.data(withJSONObject: dict, options: .sortedKeys).base64EncodedString()
                .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(
                    of: "=", with: "")
        }
        // Deliberately unsigned offline shape; never valid at the service.
        return try segment(["alg": "TEST"]) + "." + segment(claims.merging(override) { _, v in v }) + ".offline"
    }
    nonisolated static func session(_ account: String = "unit-owner") -> MiniProgramSessionHandle {
        var meta = MiniProgramMetadata(appId: app, appVersion: 7)
        meta.requestDomains = [gateway, "https://" + publicHost]
        meta.wsRequestDomains = ["wss://" + socketHost]
        meta.uploadDomains = [storage]
        meta.downloadDomains = [storage]
        return .init(
            sessionId: "cloud-unit", bootUrl: "wxapp://" + app + "/",
            launchInfo: .init(appId: app, accountUsername: account),
            metadata: meta, appConfig: .init(entryPagePath: "index"))
    }
    nonisolated static func binding(
        _ session: MiniProgramSessionHandle, login: Bool = false, writes: Bool = false, watch: Bool = false,
        routes: Bool = false, game: Bool = false
    )
        throws -> Grant
    {
        let identity: Grant.Identity = login ? .existingWeChatUser : .publicAccess(try publishable())
        return try XCTUnwrap(
            Grant(
                session: session, endpoint: XCTUnwrap(Grant.endpoints(session).first), identity: identity,
                functions: ["echo"], services: ["tasks"], collections: ["items"], bucket: game ? nil : bucket,
                allowWrites: writes, allowSnapshotWatch: watch,
                gatewayHost: routes ? publicHost : nil, socketHost: routes ? socketHost : nil,
                socketService: routes ? "tasks" : nil, game: game))
    }
    final class Recorder: @unchecked Sendable {
        private let lock = NSLock()
        private var log = [URLRequest]()
        var requests: [URLRequest] { lock.withLock { log } }
        func transport(_ reply: @escaping MiniProgramCloudHTTP.Exchange) -> MiniProgramCloudHTTP {
            .init { [self] request, size in
                lock.withLock { log.append(request) }
                return try await reply(request, size)
            }
        }
    }
    nonisolated static func body(_ value: Any, status: Int = 200, id: String = "request-id") throws -> Reply {
        .init(
            status: status, bytes: try JSONSerialization.data(withJSONObject: value, options: .fragmentsAllowed),
            requestID: id, mime: "application/json")
    }

    func withHost(
        writes: Bool = false, login: Bool = false, watch: Bool = false, routes: Bool = false,
        transport: MiniProgramCloudHTTP,
        owner: @escaping @MainActor () -> Bool = { true },
        approve: @escaping Cloud.Review = { _, _, _ in
            XCTFail("unexpected prompt")
            return false
        },
        bridge: @escaping MiniProgramBridgeHandler = { _, _, _ in
            XCTFail("unexpected RPC")
            return .init(ok: false, resultJSON: "{}")
        },
        run: @MainActor (Cloud) async throws -> Void
    ) async throws {
        let session = Self.session()
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let files = MiniProgramFileSystem(rootDirectory: root)
        defer {
            files.closeHandles()
            try? FileManager.default.removeItem(at: root)
        }
        let client = try XCTUnwrap(
            Cloud(
                binding: Self.binding(session, login: login, writes: writes, watch: watch, routes: routes),
                session: session, files: files,
                transport: transport, bridge: bridge, current: owner, approve: approve, cancelPrompt: { _ in }))
        defer { client.invalidate() }
        try await run(client)
    }
    func invoke(
        _ cloud: Cloud, _ method: String, _ arguments: Object, _ id: Int, env: String = MiniProgramCloudTests.env
    ) async throws -> Object {
        let raw = try JSONSerialization.data(withJSONObject: ["method": method, "env": env, "arguments": arguments])
        let response = await cloud.call(String(decoding: raw, as: UTF8.self), callback: id)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: Data(response.utf8)) as? Object)
    }

    func testCloudAccessRequiresBoundAppExactGatewayAndNonAdminCredential() throws {
        var session = Self.session()
        let binding = try Self.binding(session)
        let gateway = binding.endpoint
        XCTAssertTrue(gateway.acceptsPublishableKey(try Self.publishable()))
        for item: Object in [
            ["aud": "other"], ["role": "service_role"], ["meta": ["platform": "ApiKey"]], ["sub": "some-user"],
            ["iss": "https://other.invalid/auth/v1"], ["exp": 1],
        ] {
            XCTAssertFalse(gateway.acceptsPublishableKey(try Self.publishable(item)))
        }
        XCTAssertFalse(gateway.acceptsPublishableKey("not a credential"))
        XCTAssertFalse(binding.valid(for: Self.session("another")))
        session.metadata.appVersion += 1
        XCTAssertFalse(binding.valid(for: session))
        session = Self.session()
        session.launchInfo.localWxapkgBase64 = "local"
        XCTAssertTrue(Grant.endpoints(session).isEmpty)
        session = Self.session()
        session.metadata.requestDomains = [
            "https://example.org", Self.gateway + "/other", Self.gateway + ".invalid", Self.gateway + ":8443",
            "http://unit-cloud-1.api.tcloudbasegateway.com", "https://user@unit-cloud-1.api.tcloudbasegateway.com",
            "https://*.api.tcloudbasegateway.com",
        ]
        XCTAssertTrue(Grant.endpoints(session).isEmpty)
        session = Self.session()
        session.launchInfo.isBuiltInDemo = true
        XCTAssertTrue(Grant.endpoints(session).isEmpty)
        XCTAssertNotNil(Grant.Endpoint("hello1.api.intl.tcloudbasegateway.com"))
        let standby = try XCTUnwrap(Grant.Endpoint(Self.env + ".api.tcloudbasegateway.com.cn"))
        XCTAssertTrue(standby.acceptsPublishableKey(try Self.publishable()))
        XCTAssertFalse(Grant.endpoints(Self.session()).contains(standby))
        XCTAssertFalse(gateway.acceptsPublishableKey(try Self.publishable(["scope": "admin"])))
        session = Self.session()
        session.metadata.downloadDomains = ["https://other.example.com"]
        session.metadata.uploadDomains = nil
        XCTAssertFalse(binding.valid(for: session))
        XCTAssertNil(Grant(session: session, endpoint: gateway, identity: .existingWeChatUser, bucket: Self.bucket))
        let noCOS = try Self.binding(session, writes: true)
        XCTAssertTrue(noCOS.supported.contains("cloud.deleteFile"))
        XCTAssertFalse(noCOS.supported.contains("cloud.uploadFile"))
        XCTAssertFalse(noCOS.supported.contains("cloud.downloadFile"))
        XCTAssertFalse(noCOS.supported.contains("cloud.getTempFileURL"))
    }

    func testCloudRequestsAreBoundAndCannotChooseAnOriginOrReplay() async throws {
        let log = Recorder()
        try await withHost(
            transport: log.transport { request, _ in
                XCTAssertEqual(request.url?.host, "unit-cloud-1.api.tcloudbasegateway.com")
                return try Self.body(["echo": 13])
            }
        ) { cloud in
            let a = try await invoke(cloud, "callFunction", ["name": "echo", "data": ["value": 1]], 1)
            XCTAssertEqual(a["errMsg"] as? String, "ltCloudOperation:ok")
            XCTAssertEqual(a["requestID"] as? String, "request-id")
            let replay = try await invoke(cloud, "callFunction", ["name": "echo"], 1)
            XCTAssertTrue((replay["errMsg"] as? String)?.contains("duplicate") == true)
            for (i, p) in [
                ["service": "unknown", "path": "/"], ["service": "tasks", "path": "//bad.invalid"],
                ["service": "tasks", "path": "/../foo"], ["service": "tasks", "path": "/%2e%2e"],
                ["service": "tasks", "path": "/foo", "verb": "DELETE"],
            ].enumerated() {
                let reply = try await invoke(cloud, "callContainer", p, i + 10)
                XCTAssertTrue((reply["errMsg"] as? String)?.contains(":fail") == true)
            }
            let mismatch = try await invoke(cloud, "callFunction", ["name": "echo"], 20, env: "evil")
            XCTAssertTrue((mismatch["errMsg"] as? String)?.contains(":fail") == true)
            let write = try await invoke(cloud, "database.remove", ["collection": "items", "doc": "x"], 21)
            XCTAssertTrue((write["errMsg"] as? String)?.contains(":fail") == true)
            let result = try await invoke(
                cloud, "callContainer", ["service": "tasks", "path": "/v/list", "data": ["foo": "a+b"]], 22)
            XCTAssertEqual(result["statusCode"] as? Int, 200)
            XCTAssertEqual(log.requests.count, 2)
            XCTAssertEqual(log.requests.last?.url?.absoluteString, Self.gateway + "/v1/cloudrun/tasks/v/list?foo=a%2Bb")
        }
    }

    func testCloudIdentityUsesOneConsentAndExistingAccountOnly() async throws {
        let recorder = Recorder()
        var prompts = 0
        let transport = recorder.transport { request, _ in
            let url = try XCTUnwrap(request.url)
            XCTAssertEqual(request.httpMethod, "POST")
            let data = try XCTUnwrap(request.httpBody)
            let body = try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? Object)
            if url.path.hasPrefix("/auth/") {
                XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
                XCTAssertNotNil(request.value(forHTTPHeaderField: "x-device-id"))
                XCTAssertEqual(body["provider_id"] as? String, Self.app)
                if url.path == "/auth/v1/provider/token" {
                    XCTAssertEqual(body["provider_code"] as? String, "test-login-code")
                    return try Self.body(["provider_token": "test-provider-token"])
                }
                XCTAssertEqual(url.path, "/auth/v1/signin/with/provider")
                XCTAssertEqual(body["provider_token"] as? String, "test-provider-token")
                XCTAssertEqual(body["force_disable_sign_up"] as? Bool, true)
                XCTAssertEqual(body["sync_profile"] as? Bool, false)
                return try Self.body([
                    "access_token": "test-access-bearer", "token_type": "Bearer",
                    "refresh_token": "test-refresh-token", "expires_in": 120,
                ])
            }
            XCTAssertEqual(url.path, "/v1/functions/echo")
            XCTAssertEqual(request.value(forHTTPHeaderField: "Authorization"), "Bearer test-access-bearer")
            XCTAssertNil(request.value(forHTTPHeaderField: "x-device-id"))
            if body["mode"] as? String == "echo" { return try Self.body(["header": "Bearer test-access-bearer"]) }
            if body["mode"] as? String == "expired" {
                return try Self.body(["detail": "test-access-bearer"], status: 401)
            }
            return try Self.body(["result": 7, "requestId": "request-id"])
        }
        try await withHost(
            login: true, transport: transport,
            approve: { title, message, _ in
                XCTAssertTrue(title.contains("登录"))
                XCTAssertTrue(message.contains(Self.env) && message.contains(Self.app))
                prompts += 1
                await Task.yield()
                return true
            },
            bridge: { session, method, params in
                XCTAssertEqual(session, "cloud-unit")
                XCTAssertEqual(method, "login")
                XCTAssertEqual(params, "{}")
                return .init(ok: true, resultJSON: #"{"errMsg":"login:ok","code":"test-login-code"}"#)
            }
        ) { cloud in
            let one = Task { @MainActor in
                try await self.invoke(cloud, "callFunction", ["name": "echo"], 1)["result"] as? Int
            }
            let two = try await invoke(cloud, "callFunction", ["name": "echo"], 2)
            let first = try await one.value
            XCTAssertEqual(first, 7)
            XCTAssertEqual(two["result"] as? Int, 7)
            XCTAssertEqual(recorder.requests.count, 4)
            XCTAssertEqual(
                recorder.requests.first?.value(forHTTPHeaderField: "x-device-id"),
                recorder.requests.dropFirst().first?.value(forHTTPHeaderField: "x-device-id"))
            let reflected = try await invoke(cloud, "callFunction", ["name": "echo", "data": ["mode": "echo"]], 3)
            XCTAssertNil(reflected["result"])
            XCTAssertFalse(String(describing: reflected).contains("test-access"))
            let expired = try await invoke(cloud, "callFunction", ["name": "echo", "data": ["mode": "expired"]], 4)
            XCTAssertEqual(expired["statusCode"] as? Int, 401)
            XCTAssertFalse(String(describing: expired).contains("test-access"))
            let blocked = try await invoke(cloud, "callFunction", ["name": "echo"], 5)
            XCTAssertTrue((blocked["errMsg"] as? String)?.contains(":fail") == true)
            XCTAssertEqual(prompts, 1)
            XCTAssertEqual(recorder.requests.count, 6)
        }
    }

    func testCloudLoginDenialOrOfflineCodeNeverReachesGateway() async throws {
        let denied = MiniProgramCloudHTTP { _, _ in
            XCTFail("unexpected exchange")
            throw URLError(.cancelled)
        }
        var prompts = 0
        try await withHost(
            login: true, transport: denied,
            approve: { _, _, _ in
                prompts += 1
                return false
            }
        ) { cloud in
            for i in 1...2 {
                let response = try await invoke(cloud, "callFunction", ["name": "echo"], i)
                XCTAssertTrue((response["errMsg"] as? String)?.contains(":fail") == true)
            }
            XCTAssertEqual(prompts, 1)
        }
        try await withHost(
            login: true, transport: denied, approve: { _, _, _ in true },
            bridge: { _, _, _ in
                .init(ok: true, resultJSON: #"{"errMsg":"login:ok","code":"demo_code_test"}"#)
            }
        ) { cloud in
            let result = try await invoke(cloud, "callFunction", ["name": "echo"], 1)
            XCTAssertEqual(result["errMsg"] as? String, "ltCloudOperation:fail mini program login failed")
        }
    }

    @MainActor
    private final class Scope {
        var current = true
        var reply: CheckedContinuation<Void, Never>?
        func pause() async { await withCheckedContinuation { reply = $0 } }
        func finish() {
            reply?.resume()
            reply = nil
        }
    }

    func testCloudAccountChangeAndRevocationDiscardLateResults() async throws {
        for invalidate in [false, true] {
            let scope = Scope()
            let log = Recorder()
            try await withHost(
                transport: log.transport { _, _ in
                    await scope.pause()
                    return try Self.body(["answer": "late"])
                }, owner: { scope.current }
            ) { cloud in
                let task = Task { @MainActor in
                    await cloud.call(
                        #"{"method":"callFunction","arguments":{"name":"echo"},"env":"unit-cloud-1"}"#, callback: 1)
                }
                for _ in 0..<300 where scope.reply == nil { try await Task.sleep(for: .milliseconds(2)) }
                guard scope.reply != nil else {
                    task.cancel()
                    return XCTFail("no request entered transport")
                }
                if invalidate { cloud.invalidate() } else { scope.current = false }
                scope.finish()
                let late = await task.value
                XCTAssertTrue(late.contains(":fail"))
                XCTAssertFalse(late.contains("late"))
                let again = try await invoke(cloud, "callFunction", ["name": "echo"], 2)
                XCTAssertTrue((again["errMsg"] as? String)?.contains(":fail") == true)
                XCTAssertEqual(log.requests.count, 1)
            }
        }
    }

    func testCloudDatabaseTransformsAndScopedWriteConfirmations() async throws {
        let log = Recorder()
        var prompts = [String]()
        let transport = log.transport { request, _ in
            let url = try XCTUnwrap(request.url)
            let path = url.path
            let data: Object =
                try request.httpBody.map { try XCTUnwrap(JSONSerialization.jsonObject(with: $0) as? Object) } ?? [:]
            XCTAssertTrue(
                path.hasPrefix("/v1/database/instances/(default)/databases/(default)/collections/items/documents"))
            switch request.httpMethod {
            case "GET":
                let params = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems ?? []
                if params.contains(where: { $0.name == "count" && $0.value == "true" }) {
                    return try Self.body(["total": 2])
                }
                XCTAssertTrue(params.contains(where: { $0.name == "projection" && $0.value == #"{"name":1}"# }))
                return try Self.body(["name": "one"])
            case "POST" where path.hasSuffix("/aggregations"):
                XCTAssertEqual((data["pipeline"] as? [Object])?.count, 2)
                return try Self.body(["list": [["_id": "one", "value": 2]]])
            case "POST" where path.hasSuffix("/remove"):
                XCTAssertEqual(data["multi"] as? Bool, true)
                return try Self.body(["deleted": 2])
            case "POST":
                let rows = try XCTUnwrap(data["data"] as? [Object])
                let clock = rows.first?["created"] as? Object
                XCTAssertEqual((clock?["$tcb_server_date"] as? Object)?["offset"] as? Int, -100)
                return try Self.body(["insertedIds": ["one", "two"]], status: 201)
            case "PATCH" where path.hasSuffix("/one"):
                XCTAssertEqual(data["replaceMode"] as? Bool, true)
                XCTAssertEqual(data["upsert"] as? Bool, true)
                return try Self.body(["updated": 0, "upsert_id": "one"])
            case "PATCH":
                XCTAssertEqual(data["multi"] as? Bool, true)
                XCTAssertEqual(data["upsert"] as? Bool, false)
                let payload = try XCTUnwrap(data["data"] as? [String: Object])
                XCTAssertEqual(payload["$set"]?["ok"] as? Bool, true)
                XCTAssertEqual(payload["$inc"]?["num"] as? Int, 2)
                return try Self.body(["updated": 2])
            case "DELETE":
                XCTAssertTrue(path.hasSuffix("/one"))
                return try Self.body(["deleted": 1])
            default: throw URLError(.unsupportedURL)
            }
        }
        try await withHost(
            writes: true, transport: transport,
            approve: { _, text, _ in
                prompts.append(text)
                return true
            }
        ) { cloud in
            let doc = try await invoke(
                cloud, "database.get", ["collection": "items", "doc": "one", "projection": ["name": true]], 1)
            XCTAssertEqual((doc["data"] as? Object)?["name"] as? String, "one")
            let count = try await invoke(cloud, "database.count", ["collection": "items"], 2)
            XCTAssertEqual(count["total"] as? Int, 2)
            let pipeline: [Object] = [
                ["$match": ["ok": true]], ["$group": ["_id": "$name", "value": ["$sum": "$num"]]],
            ]
            let agg = try await invoke(cloud, "database.aggregate", ["collection": "items", "pipeline": pipeline], 3)
            XCTAssertEqual((agg["list"] as? [Object])?.first?["value"] as? Int, 2)
            XCTAssertTrue(prompts.isEmpty)
            let rows: [Object] = [["created": ["$tcb_server_date": ["offset": -100]]], ["ok": true]]
            let added = try await invoke(cloud, "database.add", ["collection": "items", "data": rows], 4)
            XCTAssertEqual(added["_ids"] as? [String], ["one", "two"])
            let set = try await invoke(
                cloud, "database.set", ["collection": "items", "doc": "one", "data": ["ok": false]], 5)
            XCTAssertEqual(set["_id"] as? String, "one")
            XCTAssertEqual((set["stats"] as? Object)?["created"] as? Int, 1)
            let patch: Object = ["num": ["$inc": 2], "ok": true]
            let update = try await invoke(
                cloud, "database.update", ["collection": "items", "query": ["ok": false], "data": patch], 6)
            XCTAssertEqual((update["stats"] as? Object)?["updated"] as? Int, 2)
            let remove = try await invoke(cloud, "database.remove", ["collection": "items", "doc": "one"], 7)
            let multiple = try await invoke(
                cloud, "database.remove", ["collection": "items", "query": ["ok": true]], 8)
            XCTAssertEqual((remove["stats"] as? Object)?["removed"] as? Int, 1)
            XCTAssertEqual((multiple["stats"] as? Object)?["removed"] as? Int, 2)
            XCTAssertEqual(log.requests.count, 8)
            XCTAssertEqual(prompts.count, 5)
            XCTAssertTrue(prompts.allSatisfy { $0.contains(Self.app) && $0.contains(Self.env) && $0.contains("items") })
        }
    }

    func testCloudRejectsInvalidDatabaseScopeAndCancelledWritesBeforeTransport() async throws {
        let blocked = MiniProgramCloudHTTP { _, _ in
            XCTFail("unexpected transport")
            throw URLError(.cancelled)
        }
        var reviews = 0
        try await withHost(
            writes: true, transport: blocked,
            approve: { _, _, _ in
                reviews += 1
                return false
            }
        ) { cloud in
            let bad: [(String, Object)] = [
                ("get", ["collection": "unlisted"]), ("get", ["doc": "../test"]), ("get", ["transaction": 7]),
                ("get", ["query": ["$where": "bad"]]), ("get", ["limit": true]),
                ("get", ["query": ["foo": ["$tcb_server_date": ["offset": 1]]]]),
                ("aggregate", ["pipeline": [["$out": "other"]]]),
                ("aggregate", ["pipeline": [["$lookup": ["from": "other"]]]]),
                ("add", ["data": ["_openid": "manual"]]), ("remove", ["query": Object()]),
                ("update", ["query": ["ok": true], "data": ["_openid.key": "bad"]]),
                ("update", ["doc": "one", "data": ["bad": ["$inc": true]]]),
                ("set", ["doc": "one", "data": ["bad": ["$tcb_server_date": ["offset": "nan"]]]]),
                ("set", ["doc": "one", "data": ["_id": "two"]]),
                ("remove", ["doc": "one", "limit": 1]), ("commit", ["transaction": "remote-transaction"]),
            ]
            for (i, entry) in bad.enumerated() {
                let args = entry.1.merging(["collection": "items"]) { first, _ in first }
                let answer = try await invoke(cloud, "database." + entry.0, args, i + 1)
                XCTAssertTrue((answer["errMsg"] as? String)?.contains(":fail") == true, "case \(i)")
            }
            XCTAssertEqual(reviews, 0)
            let denied = try await invoke(cloud, "database.remove", ["collection": "items", "doc": "one"], 100)
            XCTAssertEqual(denied["errMsg"] as? String, "ltCloudOperation:fail cancel")
            XCTAssertEqual(reviews, 1)
        }
    }

    func testCloudTransactionScopePreventsCommitWhileWriteAwaitingConsent() async throws {
        let log = Recorder()
        let scope = Scope()
        let transport = log.transport { request, _ in
            let url = try XCTUnwrap(request.url)
            if url.path.hasSuffix("/transactions") {
                return try Self.body(["transactionId": "server-transaction"], status: 201)
            }
            if url.path.hasSuffix("/transactions/server-transaction/commit") {
                return .init(status: 204, bytes: Data())
            }
            XCTAssertEqual(request.httpMethod, "PATCH")
            let body = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(request.httpBody)) as? Object)
            XCTAssertEqual(body["transactionId"] as? String, "server-transaction")
            return try Self.body(["updated": 1])
        }
        try await withHost(
            writes: true, transport: transport,
            approve: { _, _, _ in
                await scope.pause()
                return true
            }
        ) { cloud in
            let start = try await invoke(cloud, "database.startTransaction", [:], 1)
            let handle = try XCTUnwrap(start["transaction"] as? String)
            XCTAssertNotEqual(handle, "server-transaction")
            let work = Task { @MainActor in
                try await self.invoke(
                    cloud, "database.update",
                    ["collection": "items", "transaction": handle, "doc": "one", "data": ["n": 2]], 2)["errMsg"]
                    as? String
            }
            for _ in 0..<300 where scope.reply == nil { try await Task.sleep(for: .milliseconds(2)) }
            guard scope.reply != nil else {
                work.cancel()
                return XCTFail("no prompt")
            }
            let raced = try await invoke(cloud, "database.commit", ["transaction": handle], 3)
            XCTAssertTrue((raced["errMsg"] as? String)?.contains(":fail") == true)
            XCTAssertEqual(log.requests.count, 1)
            scope.finish()
            let updated = try await work.value
            XCTAssertEqual(updated, "ltCloudOperation:ok")
            let committed = try await invoke(cloud, "database.commit", ["transaction": handle], 4)
            XCTAssertEqual(committed["errMsg"] as? String, "ltCloudOperation:ok")
            let old = try await invoke(cloud, "database.get", ["collection": "items", "transaction": handle], 5)
            XCTAssertTrue((old["errMsg"] as? String)?.contains(":fail") == true)
            XCTAssertEqual(log.requests.count, 3)
        }
    }

    func testCloudStorageBindsEachFileAndDoesNotForwardSessionToCOS() async throws {
        let log = Recorder()
        var prompts = 0
        let bytes = Data([0x01, 0x02, 0x03])
        let path = "folder/picture.png"
        let transport = log.transport { request, _ in
            let url = try XCTUnwrap(request.url)
            let auth = request.value(forHTTPHeaderField: "Authorization")
            if url.host == URL(string: Self.storage)?.host {
                XCTAssertEqual(url.path, "/" + path)
                if request.httpMethod == "PUT" {
                    XCTAssertEqual(auth, "unit-cos-signature")
                    XCTAssertEqual(request.value(forHTTPHeaderField: "Content-Type"), "image/png")
                    XCTAssertEqual(request.value(forHTTPHeaderField: "X-Cos-Security-Token"), "unit-upload-ticket")
                    XCTAssertEqual(request.value(forHTTPHeaderField: "X-Cos-Meta-Fileid"), "unit-object")
                    XCTAssertEqual(request.httpBody, bytes)
                    return Reply(status: 200, bytes: Data())
                }
                XCTAssertEqual(request.httpMethod, "GET")
                XCTAssertNil(auth)
                XCTAssertNil(request.value(forHTTPHeaderField: "X-Cos-Security-Token"))
                return Reply(status: 200, bytes: bytes)
            }
            XCTAssertEqual(auth, "Bearer " + (try Self.publishable()))
            XCTAssertEqual(request.httpMethod, "POST")
            let rows = try XCTUnwrap(JSONSerialization.jsonObject(with: XCTUnwrap(request.httpBody)) as? [Object])
            if url.path.hasSuffix("/get-objects-upload-info") {
                XCTAssertEqual(rows.first?["objectId"] as? String, path)
                XCTAssertEqual((rows.first?["signedHeader"] as? [String: [String]])?["content-type"], ["image/png"])
                return try Self.body([
                    [
                        "objectId": path, "cloudObjectId": Self.fileID,
                        "uploadUrl": Self.storage + "/" + path, "authorization": "unit-cos-signature",
                        "token": "unit-upload-ticket", "cloudObjectMeta": "unit-object",
                    ]
                ])
            }
            XCTAssertEqual(rows.first?["cloudObjectId"] as? String, Self.fileID)
            if url.path.hasSuffix("/delete-objects") { return try Self.body([["cloudObjectId": Self.fileID]]) }
            XCTAssertTrue(url.path.hasSuffix("/get-objects-download-info"))
            return try Self.body([
                [
                    "cloudObjectId": Self.fileID, "downloadUrl": Self.storage + "/" + path + "?expires=10",
                    "downloadUrlEncoded": Self.storage + "/" + path + "%3Fexpires%3D10",
                ]
            ])
        }
        var original: URL?
        try await withHost(
            writes: true, transport: transport,
            approve: { _, text, _ in
                prompts += 1
                XCTAssertTrue(text.contains(path))
                if prompts == 1, let original { try? Data([0xFF]).write(to: original) }
                return true
            }
        ) { cloud in
            let tmp = cloud.files.makeTempPath(ext: "png")
            try bytes.write(to: tmp.fileURL)
            original = tmp.fileURL
            let uploaded = try await invoke(
                cloud, "uploadFile", ["filePath": tmp.wxPath, "cloudPath": path, "contentType": "image/png"], 1)
            XCTAssertEqual(uploaded["fileID"] as? String, Self.fileID)
            XCTAssertFalse(String(describing: uploaded).contains("unit-upload-ticket"))
            let downloaded = try await invoke(cloud, "downloadFile", ["fileID": Self.fileID], 2)
            let key = try XCTUnwrap(downloaded["tempFilePath"] as? String)
            guard case .local(let target, true) = cloud.files.resolve(key) else { return XCTFail("not temporary") }
            XCTAssertTrue(key.hasPrefix("wxfile://tmp_"))
            XCTAssertEqual(try Data(contentsOf: target), bytes)
            let ttl = try await invoke(
                cloud, "getTempFileURL", ["fileList": [["fileID": Self.fileID, "maxAge": 120] as Object]], 3)
            XCTAssertEqual(
                (ttl["fileList"] as? [Object])?.first?["tempFileURL"] as? String,
                Self.storage + "/" + path + "?expires=10")
            let last = try XCTUnwrap(log.requests.last?.httpBody)
            XCTAssertEqual((try JSONSerialization.jsonObject(with: last) as? [Object])?.first?["maxAge"] as? Int, 120)
            let removed = try await invoke(cloud, "deleteFile", ["fileList": [Self.fileID]], 4)
            XCTAssertEqual((removed["fileList"] as? [Object])?.first?["status"] as? Int, 0)
            XCTAssertEqual(prompts, 2)
            XCTAssertEqual(log.requests.count, 6)
        }
    }

    func testCloudStorageRejectsUnregisteredOriginsAndChangedObjects() async throws {
        let log = Recorder()
        let transport = log.transport { request, _ in
            XCTAssertEqual(request.url?.host, URL(string: Self.gateway)?.host)
            return try Self.body([["cloudObjectId": Self.fileID, "downloadUrl": Self.storage + "/folder/changed.png"]])
        }
        try await withHost(writes: true, transport: transport) { cloud in
            for bad in [
                "http://unit-files-1234567890.cos.ap-shanghai.myqcloud.com/folder/picture.png",
                Self.storage + ".invalid/folder/picture.png", Self.storage + ":84/folder/picture.png",
                Self.storage + "/folder%2fpicture.png", Self.storage + "/folder/picture.png#x", Self.storage + "/other",
                "https://unit-files-1234567890.cos.ap-guangzhou.myqcloud.com/folder/picture.png",
            ] {
                XCTAssertThrowsError(try cloud.objectURL(bad, path: "folder/picture.png", upload: false))
            }
            let attempts: [(String, Object)] = [
                ("uploadFile", ["filePath": "wxfile://sdk/file", "cloudPath": "file"]),
                ("uploadFile", ["filePath": "file:///local", "cloudPath": "file"]),
                ("uploadFile", ["filePath": "wxfile://usr/../file", "cloudPath": "file"]),
                (
                    "uploadFile",
                    ["filePath": "wxfile://usr/name", "cloudPath": "file", "contentType": "a/b\nOrigin:bad"]
                ),
                ("getTempFileURL", ["fileList": [Self.fileID, Self.fileID]]),
                ("getTempFileURL", ["fileList": [["fileID": Self.fileID, "maxAge": true] as Object]]),
                ("deleteFile", ["fileList": [Self.fileID + "/.."]]),
                ("downloadFile", ["fileID": Self.fileID.replacingOccurrences(of: Self.env, with: "other")]),
                ("downloadFile", ["fileID": Self.fileID.replacingOccurrences(of: Self.bucket, with: "other")]),
            ]
            for (i, attempt) in attempts.enumerated() {
                let r = try await invoke(cloud, attempt.0, attempt.1, i + 1)
                XCTAssertTrue((r["errMsg"] as? String)?.contains(":fail") == true)
            }
            XCTAssertTrue(log.requests.isEmpty)
            let result = try await invoke(cloud, "downloadFile", ["fileID": Self.fileID], 25)
            XCTAssertNil(result["tempFilePath"])
            XCTAssertTrue((result["errMsg"] as? String)?.contains(":fail") == true)
            XCTAssertEqual(log.requests.count, 1)
        }
    }

    func testCloudSnapshotWindowDetectsOnlyRealDifferences() throws {
        var window = Cloud.SnapshotWindow(limit: 2, filtered: false)
        let a: Object = ["_id": "a", "score": 1], b: Object = ["_id": "b", "score": 3]
        let initial = try XCTUnwrap(window.accept([a]))
        XCTAssertEqual(initial["type"] as? String, "init")
        XCTAssertNil(try window.accept([["score": 1, "_id": "a"]]))
        let changed = try XCTUnwrap(window.accept([["_id": "a", "score": 2], b]))
        let delta = try XCTUnwrap(changed["docChanges"] as? [Object])
        XCTAssertEqual(delta.map { $0["dataType"] as? String }, ["update", "add"])
        XCTAssertThrowsError(try window.accept([a, a]))
        XCTAssertThrowsError(try window.accept([["name": "missing-id"]]))
        XCTAssertThrowsError(try window.accept([a, b, ["_id": "c"]]))
        let evicted = try XCTUnwrap(window.accept([b, ["_id": "c"]])?["docChanges"] as? [Object])
        XCTAssertEqual(evicted.map { $0["dataType"] as? String }, ["limit", "limit"])
        XCTAssertEqual(evicted.map { $0["queueType"] as? String }, ["dequeue", "enqueue"])
        let empty = try XCTUnwrap(window.accept([])?["docChanges"] as? [Object])
        XCTAssertEqual(empty.map { $0["dataType"] as? String }, ["remove", "remove"])
        XCTAssertNil(try window.accept([]))
    }

    func testCloudWatchRequiresGrantAndCloseCancelsOutstandingRead() async throws {
        let log = Recorder()
        let transport = log.transport { _, _ in
            try await Task.sleep(for: .seconds(12))
            XCTFail("expected cancellation")
            return try Self.body(["list": []])
        }
        let args: Object = ["id": "watch1", "source": ["collection": "items", "doc": "first"]]
        try await withHost(transport: transport) { client in
            let denied = try await self.invoke(client, "database.watch", args, 1)
            XCTAssertTrue((denied["errMsg"] as? String)?.contains("not authorized") == true)
            XCTAssertFalse(client.binding.supported.contains("cloud.database.watch"))
        }
        try await withHost(watch: true, transport: transport) { client in
            for (n, source) in [
                ["collection": "not_allowed"], ["collection": "items", "transaction": "tx"],
                ["collection": "items", "doc": ".."],
            ].enumerated() {
                let denied = try await self.invoke(client, "database.watch", ["id": "watch1", "source": source], n + 1)
                XCTAssertTrue((denied["errMsg"] as? String)?.contains(":fail") == true)
            }
            XCTAssertEqual(log.requests.count, 0)
            let ok = try await self.invoke(client, "database.watch", args, 10)
            XCTAssertEqual(ok["errMsg"] as? String, "ltCloudOperation:ok")
            let duplicate = try await self.invoke(client, "database.watch", args, 11)
            XCTAssertTrue((duplicate["errMsg"] as? String)?.contains(":fail") == true)
            for _ in 0..<30 where log.requests.isEmpty { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertEqual(log.requests.count, 1)
            let task = try XCTUnwrap(client.observations["watch1"]?.task)
            _ = try await self.invoke(client, "database.unwatch", ["id": "watch1"], 12)
            XCTAssertTrue(task.isCancelled)
            await task.value
            XCTAssertTrue(client.observations.isEmpty)
        }
    }

    private final class OfflineSocket: MiniProgramCloudSocket {
        var setups = [Object](), actions = [Object]()
        var stopped = false
        func createSocketTask(params: Object, deferResume: Bool) -> Object {
            setups.append(params)
            return ["errMsg": "createSocketTask:ok", "socketTaskId": params["socketTaskId"]!]
        }
        func operateSocketTask(params: Object, completion: @escaping (Object) -> Void) {
            actions.append(params)
            completion(["errMsg": "operateSocketTask:ok"])
        }
        func cancelAll() { stopped = true }
    }

    func testCloudPublicRoutesRecheckHostsServiceAndCloseOnRevocation() async throws {
        var session = Self.session()
        let approved = try Self.binding(session, routes: true)
        XCTAssertTrue(approved.supported.contains("cloud.connectContainer"))
        XCTAssertTrue(approved.supported.contains("cloud.services.Gateway"))
        session.metadata.wsRequestDomains = ["wss://unit.sh.run.tcloudbase.com.invalid", "wss://*.run.tcloudbase.com"]
        XCTAssertTrue(Grant.publicHosts(session.metadata, socket: true).isEmpty)
        XCTAssertFalse(approved.valid(for: session))
        let recorder = Recorder()
        let http = recorder.transport { _, _ in throw MiniProgramCloudError.denied }
        let socket = OfflineSocket()
        let args = ["id": "unit1", "service": "tasks", "path": "/feed?x=a+b"]
        try await withHost(transport: http) { client in
            client.socketTransport = socket
            XCTAssertThrowsError(try client.connect(args))
        }
        let approvedSocket = OfflineSocket()
        try await withHost(routes: true, transport: http) { client in
            client.socketTransport = approvedSocket
            for (key, value) in [
                ("path", "//another"), ("path", "/%2e%2e/private"), ("path", "/x/../y"),
                ("service", "other"), ("header", "x"), ("url", "wss://other"),
            ] {
                var invalid = args
                invalid[key] = value
                XCTAssertThrowsError(try client.connect(invalid))
            }
            XCTAssertEqual(approvedSocket.setups.count, 0)
            let result = try await self.invoke(client, "connectContainer", args, 1)
            XCTAssertEqual(result["mode"] as? String, "public")
            let setup = try XCTUnwrap(approvedSocket.setups.first)
            XCTAssertEqual(setup["url"] as? String, "wss://" + Self.socketHost + "/feed?x=a%2Bb")
            XCTAssertNil(setup["header"])
            XCTAssertThrowsError(try client.connect(args))
            let bad = try await self.invoke(client, "socket.close", ["id": "unit1", "code": 1006], 2)
            XCTAssertTrue((bad["errMsg"] as? String)?.contains(":fail") == true)
            _ = try await self.invoke(client, "socket.send", ["id": "unit1", "binary": "AP8="], 3)
            let raw = try XCTUnwrap(approvedSocket.actions.first?["__nativeBuffers__"] as? [[String: String]])
            XCTAssertEqual(raw.first?["base64"], "AP8=")
            client.invalidate()
            XCTAssertTrue(approvedSocket.stopped)
            XCTAssertTrue(client.channels.isEmpty)
            XCTAssertTrue(recorder.requests.isEmpty)
        }
    }

    func testCloudSocketAdapterDoesNotOpenUntilTransportAndSilencesStaleCallbacks() throws {
        let context = try XCTUnwrap(JSContext())
        context.evaluateScript(
            """
            const handlers={},setup=[],later=[];
            const setTimeout=f=>later.push(f);
            const WeixinJSBridge={
              on:(name,fn)=>handlers[name]=fn,
              invoke:(name,msg,cb)=>{
                setup.push([name,msg.method,msg.arguments]);
                cb({errMsg:"ltCloudOperation:ok"})
              }
            };
            globalThis.WeixinJSBridge=WeixinJSBridge;
            """)
        context.evaluateScript(MiniProgramCloudAPI.source(env: Self.env, appID: Self.app))
        context.evaluateScript(
            """
            const cloud=__cloudSDKMain__.getCloudAPI(false);
            cloud.init();
            const notes=[];
            let socket;
            cloud.connectContainer({service:"tasks",path:"/public"}).then(o=>{
              socket=o.socketTask;
              socket.onOpen(()=>notes.push("open"));
              socket.onMessage(e=>notes.push(e.data));
              socket.onClose(e=>notes.push("close:"+e.code));
            }).catch(e=>notes.push(e.errMsg))
            """)
        XCTAssertNil(context.exception)
        XCTAssertEqual(context.evaluateScript("setup[0][1]")?.toString(), "connectContainer")
        XCTAssertEqual(context.evaluateScript("notes.join()")?.toString(), "")
        context.evaluateScript(
            """
            const dispatch=(state,extras={})=>handlers.onLtCloudSocket({id:setup[0][2].id,state,...extras});
            dispatch("open");later.splice(0).forEach(f=>f());
            dispatch("message",{data:"hello"});
            socket.send({data:"sent"}).then(()=>socket.close());
            """)
        XCTAssertNil(context.exception)
        XCTAssertEqual(
            context.evaluateScript("setup.map(e=>e[1]).join()")?.toString(), "connectContainer,socket.send,socket.close"
        )
        context.evaluateScript(
            """
            dispatch("close",{code:1000});dispatch("message",{data:"late"});
            handlers.onLtCloudRevoked({});
            """)
        XCTAssertEqual(context.evaluateScript("notes.join()")?.toString(), "open,hello,close:1000")
        XCTAssertFalse(context.evaluateScript("cloud.inited")?.toBool() ?? true)
    }
}
#endif
