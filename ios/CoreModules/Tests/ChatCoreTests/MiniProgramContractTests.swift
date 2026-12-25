import Foundation
import XCTest
#if canImport(WebKit)
import WebKit
import ImageIO
#endif
@testable import ChatCore

@MainActor
final class MiniProgramContractTests: XCTestCase {
    typealias Coordinator = MiniProgramDualRuntimeCoordinator
    private let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)

    private func makeHost(account: String? = nil, bridge: @escaping MiniProgramBridgeHandler) -> (MiniProgramRuntimeState, MiniProgramHostPermissions) {
        let launch = MiniProgramLaunchInfo(appId: "wx_test_contract", accountUsername: account)
        let session = MiniProgramSessionHandle(sessionId: "unit", bootUrl: "wxapp://wx_test_contract",
                                               launchInfo: launch, metadata: .init(), appConfig: .init())
        let state = MiniProgramRuntimeState(launch: launch)
        let permissions = MiniProgramHostPermissions(session: session, state: state, root: root, bridge: bridge)
        return (state, permissions)
    }

    func testDetachedCaptureCancelsOnlyItsPromptWithoutPersistingDenial() async throws {
        let (state, host) = makeHost { _,_,_ in
            XCTFail("no business RPC during local capture review")
            return .init(ok:false,resultJSON:"{}")
        }
        defer { host.stop(); try? FileManager.default.removeItem(at: root) }
        let ticket = UUID()
        let result = Task { @MainActor in await host.requireLocal("scope.camera", owner: ticket) }
        for _ in 0..<30 where state.hostConsent == nil { await Task.yield() }
        let first = try XCTUnwrap(state.hostConsent)
        host.cancelDecision(owner: UUID())
        XCTAssertEqual(state.hostConsent?.id, first.id)
        host.cancelDecision(owner: ticket)
        let granted = await result.value
        XCTAssertFalse(granted)
        XCTAssertNil(state.hostConsent)
        XCTAssertNil(state.localScopeOverrides["scope.camera"])
        let next = UUID()
        let second = Task { @MainActor in await host.ask(title: "本次直播", message: "离线回归", owner: next) }
        for _ in 0..<30 where state.hostConsent == nil { await Task.yield() }
        let prompt = try XCTUnwrap(state.hostConsent)
        host.resolve(id: first.id, allowed: true)
        XCTAssertEqual(state.hostConsent?.id, prompt.id)
        host.cancelDecision(owner: next)
        let accepted = await second.value
        XCTAssertFalse(accepted)
        XCTAssertTrue(host.canPrompt)
    }

    func testConsentIsSingleUseAndBoundToExactScope() async throws {
        let confirm = expectation(description: "single decision")
        confirm.assertForOverFulfill = true
        let (state, host) = makeHost { sid, method, args in
            XCTAssertEqual(sid, "unit")
            let body = try? JSONSerialization.jsonObject(with: Data(args.utf8)) as? [String: Any]
            XCTAssertEqual(body?["scope"] as? String, "scope.userInfo")
            if method == "authorize" {
                return .init(ok: true, resultJSON: #"{"needsConfirm":true,"scope":"scope.userInfo","errMsg":"authorize:confirm"}"#)
            }
            XCTAssertEqual(method, "authorizeConfirm")
            XCTAssertEqual(body?["allow"] as? Bool, true)
            confirm.fulfill()
            return .init(ok: true, resultJSON: #"{"errMsg":"authorize:ok"}"#)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at: root) }
        XCTAssertNil(MiniProgramHostPermissions.scope(["scope.camera", "scope.userInfo"]))
        XCTAssertNil(MiniProgramHostPermissions.scope([1]))
        XCTAssertEqual(MiniProgramHostPermissions.scope(["scope.record"]), "scope.record")
        XCTAssertEqual(MiniProgramHostPermissions.scope("scope.userInfo"), "scope.userInfo")
        let task = Task { await host.authorize(["scope": ["scope.userInfo"]]) }
        for _ in 0..<100 where state.hostConsent == nil { try await Task.sleep(for: .milliseconds(5)) }
        let id = try XCTUnwrap(state.hostConsent?.id)
        host.resolve(id: UUID(), allowed: true)
        XCTAssertNotNil(state.hostConsent)
        host.resolve(id: id, allowed: true)
        host.resolve(id: id, allowed: false)
        let reply = await task.value
        XCTAssertTrue(reply.contains("authorize:ok"))
        await fulfillment(of: [confirm], timeout: 1)
    }

    func testOpenSettingWaitsAndReturnsNativeRows() async throws {
        let (state, host) = makeHost { _, method, _ in
            XCTAssertEqual(method, "getSetting")
            return .init(ok: true, resultJSON: #"{"errMsg":"getSetting:ok","authSetting":{"scope.userInfo":true,"scope.camera":true}}"#)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at: root) }
        let task = Task { await host.openSettings("{}", fromJS: true) }
        for _ in 0..<100 where !state.showPermissionsSheet || state.permissionsLoading {
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTAssertTrue(state.showPermissionsSheet)
        XCTAssertNil(state.localScopeOverrides["scope.camera"])
        await host.change("scope.record", granted: false)
        host.closeSettings()
        let reply = await task.value
        let payload = try XCTUnwrap(MiniProgramHostPermissions.object(reply))
        let rows = try XCTUnwrap(payload["authSetting"] as? [[String: Any]])
        XCTAssertEqual(rows.map { $0["scope"] as? String }, ["scope.record", "scope.userInfo"])
        XCTAssertEqual(rows.map { $0["state"] as? Int }, [2, 1])
        let allowed = await host.requireLocal("scope.record")
        XCTAssertFalse(allowed)
        XCTAssertNil(state.hostConsent)
    }

    func testUpdateManagerSequenceAndScopeGuards() async {
        func events(_ raw: String, ok: Bool = true) -> [String] {
            Coordinator.updateEvents(.init(ok: ok, resultJSON: raw), running: 3).compactMap { $0["state"] as? String }
        }
        XCTAssertEqual(events(#"{"hasUpdate":true,"version":5}"#), ["updating","updateReady"])
        XCTAssertEqual(events(#"{"hasUpdate":false}"#), ["noUpdate"])
        XCTAssertEqual(events(#"{"hasUpdate":true,"version":3}"#), ["updateFailed"])
        XCTAssertEqual(events("{}", ok: false), ["updateFailed"])
        XCTAssertEqual(Coordinator.requiredScope("getFuzzyLocation", params: [:]), "scope.userFuzzyLocation")
        XCTAssertEqual(Coordinator.requiredScope("operateRecorder", params: ["operationType":"start"]), "scope.record")
        XCTAssertNil(Coordinator.requiredScope("operateRecorder", params: ["operationType":"stop"]))
    }

    func testClassicServiceIconUsesOnlyPackageGlyphWhenRemoteFontIsBlocked() throws {
        let sample = #"""
            @font-face{font-family:iconfont;src:url(\x22//fonts.example/a.woff2\x22)}
            icon-kefu:before{content:\x22\\e62d\x22}
            @font-face{font-family:l-iconfont;src:url(\x22data:font/woff2;base64,d09GMg==\x22)}
            l-icon-customer-service:before{content:\x22\\e60f\x22}
            """#
        var metadata = MiniProgramMetadata()
        func renderer() -> MiniProgramWebRenderer {
            .init(route: "pages/home", root: "", requested: nil, config: [:], policy: .init(metadata))
        }
        // The test uses only the WOFF2 header. WebKit must load the full font
        // before the renderer installs an override.
        let icon = try XCTUnwrap(renderer().packagedServiceIcon(in: sample))
        XCTAssertEqual(icon.glyph, "\u{e60f}")
        XCTAssertEqual(icon.font, "d09GMg==")
        for invalid in [("d09GMg==", "AAAA"), ("e60f", "0041"), ("icon-kefu", "icon-other"),
                        ("data:font/woff2", "https://fonts.example/b")] {
            XCTAssertNil(renderer().packagedServiceIcon(in: sample.replacingOccurrences(of: invalid.0, with: invalid.1)))
        }
        metadata.downloadDomains = ["https://fonts.example"]
        XCTAssertNil(renderer().packagedServiceIcon(in: sample))
    }

    func testNetworkPolicyRoutesAndRedirects() async throws {
        var meta = MiniProgramMetadata(appId: "wx_test")
        meta.requestDomains = ["https://api.example.org"]
        meta.uploadDomains = ["up.example.org"]
        meta.downloadDomains = ["cdn.example.org:8443"]
        meta.wsRequestDomains = ["wss://socket.example.org"]
        meta.bizDomains = ["https://docs.example.org"]
        let policy = MiniProgramNetworkPolicy(meta)
        let api = try XCTUnwrap(URL(string: "https://api.example.org/v1"))
        XCTAssertTrue(policy.allows(api, for: .request))
        XCTAssertFalse(policy.allows(api, for: .upload))
        XCTAssertTrue(policy.allows(URL(string: "https://up.example.org/file")!, for: .upload))
        XCTAssertTrue(policy.allows(URL(string: "wss://socket.example.org/")!, for: .socket))
        XCTAssertFalse(policy.allows(URL(string: "https://socket.example.org/")!, for: .socket))
        XCTAssertFalse(policy.allows(URL(string: "https://cdn.example.org/abc")!, for: .download))
        XCTAssertTrue(policy.allows(URL(string: "https://cdn.example.org:8443/abc")!, for: .download))
        let csp = policy.pageContentPolicy
        XCTAssertTrue(csp.components(separatedBy: "; ").contains("upgrade-insecure-requests"))
        XCTAssertFalse(csp.contains("http:"))
        XCTAssertFalse(policy.allows(URL(string: "http://cdn.example.org:8443/company.jpg")!, for: .download))
        XCTAssertTrue(csp.contains("img-src wxapp: wxfile: data: blob: https://cdn.example.org:8443"))
        XCTAssertTrue(csp.contains("connect-src wxapp: wxfile: data: blob:;"))
        XCTAssertFalse(csp.contains("api.example.org"))
        XCTAssertFalse(csp.contains("socket.example.org"))
        XCTAssertFalse(csp.contains("docs.example.org"))
        var bad = meta
        bad.downloadDomains = ["https://cdn.invalid/path", "http://plain.invalid", "*.unsafe.invalid", "bad.invalid; script-src *",
                               "https://user@evil.invalid", "https://bad.invalid:99999", "cdn.test", "https://cdn.test:443/"]
        let locked = MiniProgramNetworkPolicy(bad).pageContentPolicy
        XCTAssertFalse(locked.contains(".invalid"))
        XCTAssertFalse(locked.contains("*"))
        XCTAssertTrue(locked.contains("https://cdn.test"))
        XCTAssertEqual(locked.components(separatedBy: " ").filter { $0 == "https://cdn.test" || $0 == "https://cdn.test;" }.count, 3)
        XCTAssertEqual(locked.components(separatedBy: ";").filter { $0.contains("webphttps://cdn.test") }.count, 1)
        XCTAssertTrue(csp.contains("webphttps://cdn.example.org:8443;"))
        XCTAssertFalse(MiniProgramNetworkPolicy(.init()).pageContentPolicy.contains("webphttps"))
        let alias = try XCTUnwrap(URL(string: "webphttps://cdn.example.org:8443/cover%20name.webp?id=12%2B"))
        let target = try XCTUnwrap(MiniProgramURLSchemeHandler.webpImageURL(from: alias))
        XCTAssertEqual(target.absoluteString, "https://cdn.example.org:8443/cover%20name.webp?id=12%2B")
        XCTAssertTrue(policy.allows(target, for: .download))
        XCTAssertFalse(policy.allows(target, for: .request))
        for name in ["webphttps://guest@cdn.example.org/x", "webphttp://cdn.example.org/x", "webphttps:///x"] {
            XCTAssertNil(MiniProgramURLSchemeHandler.webpImageURL(from: try XCTUnwrap(URL(string: name))))
        }
        XCTAssertTrue(policy.allows(URL(string: "https://sub.docs.example.org/")!, for: .business))
        XCTAssertFalse(policy.allows(URL(string: "https://fakedocs.example.org/")!, for: .business))
        for input in ["http://api.example.org", "https://api.example.org:8443", "https://api.example.org.invalid",
                      "https://user@api.example.org", "https://api.example.org@bad.invalid", "file:///example"] {
            let url = try XCTUnwrap(URL(string: input))
            XCTAssertFalse(policy.allows(url, for: .request), input)
            XCTAssertFalse(policy.permitsRedirect(from: api, to: url, kind: .request))
        }
        XCTAssertTrue(policy.permitsRedirect(from: api, to: URL(string: "https://api.example.org:443/v2")!, kind: .request))
        let fs = MiniProgramFileSystem(rootDirectory: root)
        let net = MiniProgramNetworkManager(fileSystem: fs, appId: meta.appId, appVersion: 1, metadata: meta) { _, _ in }
        defer { net.cancelAll(); try? FileManager.default.removeItem(at: root) }
        let args = ["url": "https://other.example.org/", "filePath": "wxfile://usr/file"]
        for reply in [net.createRequestTask(params: args, deferResume: true), net.createSocketTask(params: args),
                      net.createUploadTask(params: args), net.createDownloadTask(params: args)] {
            XCTAssertTrue((reply["errMsg"] as? String)?.contains("not in domain list") == true)
        }
    }

    func testShareRequestsUseRunningAppAndPublicPathOnly() throws {
        typealias Request = MiniProgramRuntimeState.MiniProgramShareRequest
        let id = "wx0123456789abcdef"
        let launch = MiniProgramLaunchInfo(appId: id, accountUsername: "fixture")
        var session = MiniProgramSessionHandle(sessionId: "fixture-session", bootUrl: "",
            launchInfo: launch, metadata: .init(appId: id, username: "gh_test@app", nickname: "Test", appVersion: 99),
            appConfig: .init(pages: ["pages/home"]))
        let raw: [String: Any] = ["title": "A & B", "appId": "spoof", "query": "id=2&lang=zh",
                                  "imageUrl": "https://untrusted.invalid/token"]
        let req = try XCTUnwrap(Request.make(session: session, event: "shareTimeline", params: raw,
                                             route: "/pages/home?code=private", token: "cb"))
        XCTAssertEqual(req.path, "pages/home?id=2&lang=zh")
        XCTAssertEqual(req.appId, id)
        XCTAssertEqual(req.username, "gh_test@app")
        XCTAssertTrue(req.isTimeline)
        XCTAssertTrue(req.imageUrl.isEmpty)
        XCTAssertEqual(req.version, 99)
        for path in ["", "//bad", "pages/../secret", "pages/a?token=t", "pages/a?id=1&id=2",
                     "pages/a?id=a%26b", "pages/a?lang=zh#fragment", "pages/a?id=1&"] {
            XCTAssertNil(Request.publicPath(path), path)
        }
        session.launchInfo.localWxapkgBase64 = "AA=="
        XCTAssertNil(Request.make(session: session, event: "shareAppMessage", params: raw, route: "pages/home", token: "cb"))
        var menu = MiniProgramMenuState()
        XCTAssertTrue(menu.apply("showShareTimelineMenu", ticket: false))
        XCTAssertTrue(menu.timeline)
        XCTAssertTrue(menu.apply("hideShareMenu", ticket: false))
        XCTAssertFalse(menu.timeline)
        XCTAssertFalse(menu.conversation)
        XCTAssertFalse(menu.apply("showShareMenuWithShareTicket", ticket: true))
        XCTAssertFalse(menu.conversation)
    }

    func testSubscriptionRequiresReviewedTemplatesAndVerifiedCommit() async throws {
        for (consent, commit, expected) in [(true, 0, "accept"), (false, 0, "reject"), (true, 7, "fail")] {
            let commitOnce = expectation(description: "verified decision")
            commitOnce.assertForOverFulfill = true
            let (state, host) = makeHost { session, method, raw in
                XCTAssertEqual(session, "unit")
                XCTAssertEqual(method, "operateWXData")
                let parameters = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
                let envelope = parameters?["data"] as? [String: Any]
                XCTAssertEqual(envelope?["api_name"] as? String, "webapi_subscribe_msg")
                let request = envelope?["data"] as? [String: Any]
                XCTAssertEqual(request?["AppId"] as? String, "wx_test_contract")
                if request?["ActionType"] as? Int == 1 {
                    return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":"{\"err_code\":0,\"data\":{\"InfoList\":[{\"TemplateId\":\"A-1\",\"Title\":\"配送提醒\",\"TemplateType\":3},{\"TemplateId\":\"extra\",\"Title\":\"Ignore\",\"TemplateType\":1}]}}"}"#)
                }
                XCTAssertEqual(request?["ActionType"] as? Int, 2)
                let decision = request?["UIData"] as? [String: Any]
                XCTAssertEqual(decision?["OpType"] as? Int, consent ? 1 : 2)
                let choices = decision?["UIItem"] as? [[String: Any]]
                XCTAssertEqual(choices?.count, 1)
                XCTAssertEqual(choices?.first?["TemplateId"] as? String, "A-1")
                commitOnce.fulfill()
                return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":{"err_code":0,"data":{"errcode":\#(commit)}}}"#)
            }
            defer { host.stop(); try? FileManager.default.removeItem(at: root) }
            let task = Task { await host.subscribe(["tmplIds": ["A-1", "missing"]]) }
            for _ in 0..<100 where state.hostConsent == nil { try await Task.sleep(for: .milliseconds(5)) }
            let review = try XCTUnwrap(state.hostConsent)
            XCTAssertTrue(review.message.contains("长期：配送提醒"))
            XCTAssertFalse(review.message.contains("Ignore"))
            let busy = await host.subscribe(["tmplIds": ["A-1"]])
            XCTAssertTrue(busy.contains(":fail"))
            host.resolve(id: review.id, allowed: consent)
            host.resolve(id: review.id, allowed: !consent)
            let response = await task.value
            let payload = try XCTUnwrap(MiniProgramHostPermissions.object(response))
            if expected == "fail" {
                XCTAssertNil(payload["A-1"])
                XCTAssertTrue(response.contains(":fail"))
            } else {
                XCTAssertEqual(payload["A-1"] as? String, expected)
                XCTAssertEqual(payload["missing"] as? String, "ban")
            }
            await fulfillment(of: [commitOnce], timeout: 1)
        }
    }

    func testSubscriptionRememberedPerTemplateStillChecksMetadataAndCommitsOncePerRequest() async throws {
        let lookups = expectation(description: "read each time")
        let commits = expectation(description: "one receipt per request")
        for check in [lookups, commits] {
            check.expectedFulfillmentCount = 2
            check.assertForOverFulfill = true
        }
        let bridge: MiniProgramBridgeHandler = { _, method, raw in
            XCTAssertEqual(method, "operateWXData")
            let args = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])?["data"] as? [String: Any]
            let request = args?["data"] as? [String: Any]
            if request?["ActionType"] as? Int == 1 {
                lookups.fulfill()
                return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":{"err_code":0,"InfoList":[{"TemplateId":"A","Title":"优惠券领取提醒","TemplateType":1},{"TemplateId":"B","Title":"配送提醒","TemplateType":3}]}}"#)
            }
            let ui = request?["UIData"] as? [String: Any]
            XCTAssertEqual(ui?["OpType"] as? Int, 1)
            let rows = ui?["UIItem"] as? [[String: Any]]
            XCTAssertEqual(rows?.compactMap { $0["TemplateId"] as? String }, ["A", "B"])
            XCTAssertEqual(rows?.compactMap { $0["ChooseStatus"] as? Int }, [1, 0])
            commits.fulfill()
            return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":{"err_code":0}}"#)
        }
        defer { try? FileManager.default.removeItem(at: root) }
        for first in [true, false] {
            let (state, host) = makeHost(account: "account", bridge: bridge)
            defer { host.stop() }
            let task = Task { await host.subscribe(["tmplIds": ["A", "B"]]) }
            if first {
                for _ in 0..<100 where state.hostConsent == nil { try await Task.sleep(for: .milliseconds(5)) }
                let prompt = try XCTUnwrap(state.hostConsent)
                XCTAssertTrue(prompt.canRemember)
                XCTAssertEqual(prompt.subscriptions.map(\.id), ["A", "B"])
                host.resolve(id: prompt.id, allowed: true, selected: ["A"], remember: true)
                host.resolve(id: prompt.id, allowed: false, remember: true)
            } else {
                try await Task.sleep(for: .milliseconds(50))
                XCTAssertNil(state.hostConsent)
                if let prompt = state.hostConsent { host.resolve(id: prompt.id, allowed: false) }
            }
            let response = await task.value
            let parsed = try XCTUnwrap(MiniProgramHostPermissions.object(response))
            XCTAssertEqual(parsed["A"] as? String, "accept")
            XCTAssertEqual(parsed["B"] as? String, "reject")
            XCTAssertEqual(state.rememberedSubscriptions["A"]?.allowed, true)
            XCTAssertEqual(state.rememberedSubscriptions["B"]?.allowed, false)
        }
        await fulfillment(of: [lookups, commits], timeout: 1)
    }

    func testSubscriptionOptInReceiptTemplateChangesAndReset() async throws {
        defer { try? FileManager.default.removeItem(at: root) }
        for (type, remember, confirmed, allowed) in [
            (1, false, true, true), (1, true, false, true), (1, true, true, false),
            (3, true, true, true), (3, true, true, false)
        ] {
            let (state, host) = makeHost(account: "account") { _, _, raw in
                let args = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])?["data"] as? [String: Any]
                let request = args?["data"] as? [String: Any]
                if request?["ActionType"] as? Int == 1 {
                    return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":{"err_code":0,"InfoList":[{"TemplateId":"A","Title":"领取提醒","TemplateType":\#(type)}]}}"#)
                }
                let ui = request?["UIData"] as? [String: Any]
                XCTAssertEqual(ui?["OpType"] as? Int, allowed ? 1 : 2)
                return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":{"err_code":\#(confirmed ? 0 : 7)}}"#)
            }
            defer { host.stop() }
            let task = Task { await host.subscribe(["tmplIds": ["A"], "remember": true]) }
            for _ in 0..<100 where state.hostConsent == nil { try await Task.sleep(for: .milliseconds(5)) }
            let prompt = try XCTUnwrap(state.hostConsent)
            XCTAssertTrue(state.rememberedSubscriptions.isEmpty)
            host.resolve(id: prompt.id, allowed: allowed, remember: remember)
            let result = await task.value
            XCTAssertEqual(result.contains(":ok"), confirmed)
            XCTAssertEqual(state.rememberedSubscriptions["A"]?.allowed, remember && confirmed ? allowed : nil)
            if type == 3 && allowed { host.forgetSubscription("A") }
            if type == 3 && !allowed {
                XCTAssertTrue(host.reset())
                XCTAssertTrue(state.rememberedSubscriptions.isEmpty)
            }
        }
    }

    func testInvalidSubscriptionAndCustomerServiceInputsNeverReachHost() async {
        typealias Host = MiniProgramHostPermissions
        let (_, host) = makeHost { _, _, _ in
            XCTFail("Invalid template sent to bridge")
            return .init(ok: false, resultJSON: "{}")
        }
        defer { host.stop(); try? FileManager.default.removeItem(at: root) }
        for ids in [[], [""], ["bad id"], ["errMsg"], ["a", "a"], ["a","b","c","d","e","f"]] {
            let response = await host.subscribe(["tmplIds": ids])
            XCTAssertTrue(response.contains(":fail"))
        }
        let unsafe: [String: Any] = ["api_name": "webapi_subscribe_msg", "data": ["ActionType": 2]]
        XCTAssertFalse(Host.permitsOperation(["data": unsafe], profile: true))
        XCTAssertFalse(Host.permitsOperation(["data": ["data_list": [unsafe]]], profile: false))
        XCTAssertFalse(Host.permitsOperation(["data": #"{"api_name":"webapi_getuserinfo"}"#], profile: false))
        XCTAssertTrue(Host.permitsOperation(["data": ["api_name": "webapi_test"]], profile: false))
        func valid(_ url: String) -> Bool {
            Host.customerServiceURL(["corpId": "wwTest", "extInfo": ["url": url]]) != nil
        }
        XCTAssertTrue(valid("https://work.weixin.qq.com/kf/abc_1?scene=ok"))
        for bad in ["http://work.weixin.qq.com/kf/id", "https://work.weixin.qq.com.invalid/kf/id",
                    "https://other@work.weixin.qq.com/kf/id", "https://work.weixin.qq.com:81/kf/id",
                    "https://work.weixin.qq.com/kf/../a", "https://work.weixin.qq.com/kf/x?redirect=other"] {
            XCTAssertFalse(valid(bad), bad)
        }
    }

    func testDeviceStatesDoNotInventWiFiOrPermissions() async {
        let device = MiniProgramDeviceState()
        XCTAssertEqual(device.network, "unknown")
        let auth = device.authorization("getAppAuthorizeSetting")
        for key in ["cameraAuthorized","albumAuthorized","microphoneAuthorized","bluetoothAuthorized","notificationAuthorized"] {
            XCTAssertEqual(auth[key] as? String, "not determined")
        }
        XCTAssertEqual(MiniProgramDeviceState.status(true), "authorized")
        XCTAssertEqual(MiniProgramDeviceState.status(false), "denied")
        let nearby = MiniProgramNearby()
        let id = UUID()
        XCTAssertNil(MiniProgramNearby.identifiers(["bad"]))
        XCTAssertNil(MiniProgramNearby.identifiers([id.uuidString, id.uuidString]))
        XCTAssertEqual(MiniProgramNearby.identifiers([id.uuidString]), [id])
        let wifi = await nearby.currentWifi(partial: false)
        XCTAssertNil(wifi["wifi"])
        XCTAssertEqual(wifi["errCode"] as? Int, 12000)
        XCTAssertEqual(nearby.beacons()["errCode"] as? Int, 11000)
        nearby.stop()
        let hardware = MiniProgramHardwareBridge { _, _ in }
        defer { hardware.teardown() }
        let proof = await hardware.startSoterAuth(challenge: "unit", authContent: "not used")
        XCTAssertNil(proof["resultJSONSignature"])
        XCTAssertTrue((proof["errMsg"] as? String)?.contains(":fail") == true)
    }

    func testAudioRejectsUnboundMediaAndInactiveRecorder() async {
        #if canImport(AVFoundation)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        let manager = MiniProgramAudioManager(sessionId: "test", fileSystem: fs, assetLoader: { _, _ in nil },
                                              onServiceEvent: { _, _ in })
        defer { manager.teardown(); try? FileManager.default.removeItem(at: root) }
        XCTAssertEqual(manager.configure(["mixWithOther": false, "obeyMuteSwitch": true])["errMsg"] as? String, "setInnerAudioOption:ok")
        for op in ["pause", "resume", "stop", "unknown"] {
            let result = manager.operateRecorder(params: ["operationType": op])
            XCTAssertTrue((result["errMsg"] as? String)?.contains(":fail") == true)
        }
        let id = manager.createAudioInstance()
        let success = await manager.setAudioState(audioId: id, params: ["src": "https://test.invalid/private.mp3"])
        XCTAssertFalse(success)
        XCTAssertTrue((manager.operateAudio(audioId: id, operationType: "play", currentTime: nil)["errMsg"] as? String)?.contains(":fail") == true)
        #endif
    }

    func testRawTransportsRequireIndependentIdAndExactProtocolHostPort() async {
        var meta = MiniProgramMetadata()
        meta.requestDomains = ["https://stream.invalid"]
        meta.tcpDomains = ["tcp://stream.invalid:9010"]
        meta.udpDomains = ["udp://packet.invalid:80"]
        let policy = MiniProgramNetworkPolicy(meta)
        XCTAssertTrue(policy.permitsTransport(host: "STREAM.invalid", port: 9010, udp: false))
        XCTAssertFalse(policy.permitsTransport(host: "stream.invalid", port: 9010, udp: true))
        XCTAssertFalse(policy.permitsTransport(host: "stream.invalid", port: 443, udp: false))
        XCTAssertFalse(policy.permitsTransport(host: "other.stream.invalid", port: 9010, udp: false))
        XCTAssertFalse(policy.permitsTransport(host: "stream.invalid", port: 65536, udp: false))
        var events = [String]()
        let hw = MiniProgramHardwareBridge(metadata: meta) { event, _ in events.append(event) }
        defer { hw.teardown() }
        XCTAssertEqual(hw.createSocket(isUDP: false, requested: 7), 7)
        XCTAssertEqual(hw.createSocket(isUDP: true, requested: 7), 7)
        XCTAssertEqual(hw.createSocket(isUDP: false, requested: 7), 0)
        let fail = hw.socket(event: "connectTCPSocket", udp: false, id: 7, operation: "connect",
                             params: ["address": "stream.invalid", "port": -3])
        XCTAssertEqual(fail["errMsg"] as? String, "connectTCPSocket:fail endpoint not allowed")
        let invalid = hw.socket(event: "sendUDPSocketMessage", udp: true, id: 7, operation: "send",
                                params: ["address": "packet.invalid", "port": 80])
        XCTAssertEqual(invalid["errMsg"] as? String, "sendUDPSocketMessage:fail invalid message")
        _ = hw.socket(event: "closeUDPSocket", udp: true, id: 7, operation: "close", params: [:])
        _ = hw.socket(event: "closeTCPSocket", udp: false, id: 7, operation: "close", params: [:])
        _ = hw.socket(event: "closeTCPSocket", udp: false, id: 7, operation: "close", params: [:])
        XCTAssertEqual(events, ["onUDPSocketClose", "onTCPSocketClose"])
    }

    func testPageChromeAndSystemWriteReview() async {
        var appearance = MiniProgramPageAppearance()
        XCTAssertTrue(appearance.apply("setBackgroundColor", params: ["backgroundColor": "#fa0", "backgroundColorBottom": "#000011"]))
        XCTAssertFalse(appearance.apply("setBackgroundColor", params: ["backgroundColor": "#fff", "backgroundColorTop": "not-color"]))
        XCTAssertEqual(appearance.background, "#fa0")
        XCTAssertTrue(appearance.apply("setBackgroundTextStyle", params: ["textStyle": "light"]))
        XCTAssertEqual(appearance.light, true)
        XCTAssertTrue(appearance.apply("setTopBarText", params: ["text": "订单详情"]))
        XCTAssertFalse(appearance.apply("setTopBarText", params: ["text": " "]))
        XCTAssertNil(Coordinator.deviceWriteReview("addPhoneContact", params: [:]))
        XCTAssertNil(Coordinator.deviceWriteReview("addPhoneCalendar", params: ["title":"Test", "startTime":120, "endTime":99]))
        XCTAssertNil(Coordinator.deviceWriteReview("addPhoneContact", params: ["firstName":"A\nB"]))
        let info = Coordinator.deviceWriteReview("addPhoneContact", params: ["firstName":"Test","organization":"Fixture"])
        XCTAssertEqual(info, "Test\nFixture")
    }

    #if os(macOS)
    func testPageVideoLifecycleIsBoundToComponentID() async throws {
        let view = WKWebView(frame: CGRect(x: 0,y: 0,width: 320,height: 200))
        view.loadHTMLString("<html><body><video id='other'></video></body></html>", baseURL: nil)
        for _ in 0..<100 where view.isLoading { try await Task.sleep(for: .milliseconds(30)) }
        func run(_ event: String, _ id: Int, params: [String: Any] = [:]) async -> Bool {
            var p = params
            p["videoPlayerId"] = id
            return await MiniProgramPageMedia.run(webView: view, pageId: 4, event: event, params: p, data: nil)
        }
        let a = await run("insertVideoPlayer", 1)
        let b = await run("insertVideoPlayer", 2)
        let duplicate = await run("insertVideoPlayer", 1)
        let wrong = await run("operateVideoPlayer", 3, params: ["type":"mute"])
        let actual = await run("operateVideoPlayer", 2, params: ["type":"mute"])
        let badSource = await run("updateVideoPlayer", 1, params: ["filePath":"https://test.invalid/movie.mp4"])
        XCTAssertTrue(a, "first insert")
        XCTAssertTrue(b, "second insert")
        XCTAssertTrue(actual, "mute known id")
        XCTAssertFalse(duplicate || wrong || badSource)
        let flags = try await view.evaluateJavaScript("Array.from(document.querySelectorAll('video')).map(x=>x.muted)") as? [Bool]
        XCTAssertEqual(flags, [false, false, true])
        let firstRemoval = await run("removeVideoPlayer", 2)
        let repeated = await run("removeVideoPlayer", 2)
        XCTAssertTrue(firstRemoval)
        XCTAssertFalse(repeated)
        let count = try await view.evaluateJavaScript("document.querySelectorAll('video').length") as? Int
        XCTAssertEqual(count, 2)
    }
    #endif

    func testOptionalLibrariesAreAtomicAndUnavailableSDKsNeverReportSuccess() async {
        XCTAssertNil(MiniProgramPublicLibStore.normalizedName("../WACloud.js"))
        XCTAssertNil(Coordinator.lazyLibShim(for: "unknown.js"))
        XCTAssertEqual(MiniProgramPublicLibStore.normalizedName("/__publiclib__/WACloud.js?v=12"), "WACloud.js")
        let result = expectation(description: "non-success cloud and ads")
        result.assertForOverFulfill = true
        let runtime = MiniProgramServiceRuntime(
            onInvoke: { event, payload, _, _ in
                if event == "contract" {
                    let body = try? JSONSerialization.jsonObject(with: Data(payload.utf8)) as? [String: Any]
                    XCTAssertEqual(body?["batch"] as? Int, 0)
                    XCTAssertEqual(body?["missing"] as? Int, 0)
                    XCTAssertEqual(body?["throwing"] as? Int, 0)
                    XCTAssertEqual(body?["injections"] as? Int, 1)
                    XCTAssertEqual(body?["success"] as? Int, 0)
                    XCTAssertEqual(body?["fail"] as? Int, 2)
                    XCTAssertEqual(body?["complete"] as? Int, 1)
                    XCTAssertEqual(body?["adErrors"] as? Int, 1)
                    result.fulfill()
                }
                return #"{"errMsg":"contract:ok"}"#
            },
            onPublishToView: { _, _, _ in },
            readPackageTextSync: { path in
                if path == "throws.js" { return "throw new Error('package failure')" }
                if path == "good.js" { return "globalThis.injected += 100;" }
                return nil
            },
            readLibTextSync: { name in
                if name == "WAIncluded.js" { return "globalThis.injected += 1;" }
                return MiniProgramDualRuntimeCoordinator.lazyLibShim(for: name)
            })
        defer { runtime.teardown() }
        let ready = await runtime.boot(wxConfigJSON: "{}", serviceLibJS: """
        var WeixinJSBridge = {subscribeHandler:function(){},invokeCallbackHandler:function(){}};
        """, subContextLibJS: "")
        XCTAssertTrue(ready)
        runtime.evaluateOnMain("""
        globalThis.injected=0;
        var js=WeixinJSContext;
        var batch=js.loadJsFiles(1,JSON.stringify(['good.js','missing.js']),0);
        var missing=js.loadLibFiles(1,JSON.stringify(['WAIncluded.js','WAMissing.js']));
        var throwing=js.evaluateScriptFile(1,'throws.js');
        js.loadLibFiles(1,JSON.stringify(['WAIncluded.js','WACloud.js','WAAppAd.js']));
        js.loadLibFiles(1,JSON.stringify(['WAIncluded.js']));
        var api=__cloudSDKMain__.getCloudAPI(),ok=0,bad=0,done=0,errors=0;
        api.callFunction({success:function(){ok++},fail:function(){bad++},complete:function(){done++}});
        var ad=AD.createRewardedVideoAd();
        ad.onError(function(){errors++});
        ad.onClose(function(){ok++});
        Promise.all([api.database().collection('test').where({}).get().then(function(){ok++},function(){bad++}),
            ad.show().then(function(){ok++},function(){})]).then(function(){
            WeixinJSCore.invokeHandler('contract',JSON.stringify({batch:batch,missing:missing,throwing:throwing,
              injections:globalThis.injected,success:ok,fail:bad,complete:done,adErrors:errors}),0);
        });
        """)
        await fulfillment(of: [result], timeout: 3)
    }

    func testDeniedLocalScopePersistsAndBackgroundFetchIsNotBusinessStorage() async throws {
        let bridge: MiniProgramBridgeHandler = { _,_,_ in
            XCTFail("local decision should not invoke server")
            return .init(ok: false, resultJSON: "{}")
        }
        let (state, first) = makeHost(bridge: bridge)
        defer { first.stop(); try? FileManager.default.removeItem(at: root) }
        let call = Task { await first.requireLocal("scope.camera") }
        for _ in 0..<100 where state.hostConsent == nil { try await Task.sleep(for: .milliseconds(5)) }
        first.resolve(id: try XCTUnwrap(state.hostConsent?.id), allowed: false)
        let consent = await call.value
        XCTAssertFalse(consent)
        let token = first.fetchRegistration("setBackgroundFetchToken", params: ["token":"fixture-registration"])
        XCTAssertTrue(token.contains(":ok"))
        first.stop()
        let storage = MiniProgramKVStore(rootDirectory: root)
        XCTAssertTrue(storage.info().keys.isEmpty)
        storage.set(key: "__bgfetch_data_pre__", data: "unverified", dataType: "String")
        storage.flushSync()
        let (nextState, next) = makeHost(bridge: bridge)
        defer { next.stop() }
        XCTAssertEqual(nextState.localScopeOverrides["scope.camera"], false)
        let permitted = await next.requireLocal("scope.camera")
        XCTAssertFalse(permitted)
        XCTAssertNil(nextState.hostConsent)
        XCTAssertTrue(next.fetchRegistration("getBackgroundFetchToken", params: [:]).contains("fixture-registration"))
        XCTAssertTrue(next.fetchRegistration("getBackgroundFetchData", params: ["fetchType":"pre"]).contains(":fail"))
        XCTAssertTrue(next.fetchRegistration("getBackgroundFetchData", params: ["fetchType":"other"]).contains("invalid"))
        next.reset()
        XCTAssertTrue(next.fetchRegistration("getBackgroundFetchToken", params: [:]).contains(":fail"))
        XCTAssertTrue(nextState.localScopeOverrides.isEmpty)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        XCTAssertEqual(fs.makeTempPath(ext: "not/a/type").fileURL.pathExtension, "tmp")
    }

    func testCameraIsBoundToOneVisibleComponentAndScanModeCannotRecord() throws {
        let options = try XCTUnwrap(MiniProgramCameraOptions([
            "cameraId": 42, "mode": "normal", "devicePosition": "front",
            "position":["top":15, "left":3, "width":320, "height":240]
        ]))
        XCTAssertTrue(options.permits("takePhoto") && options.permits("startRecord"))
        XCTAssertFalse(options.permits("listenFrameChange"))
        XCTAssertEqual(options.identifier as? Int, 42)
        XCTAssertNil(MiniProgramCameraOptions(["cameraId":41], previous: options))
        XCTAssertNil(MiniProgramCameraOptions(["cameraId":42,"position":["width":-1]], previous: options))
        XCTAssertNil(MiniProgramCameraOptions(["cameraId":42,"flash":"bad"], previous: options))
        let hidden = try XCTUnwrap(MiniProgramCameraOptions(["cameraId":42, "hide":true,
            "position":["width":0, "height":0]], previous: options))
        XCTAssertFalse(hidden.permits("takePhoto"))
        let scanner = try XCTUnwrap(MiniProgramCameraOptions(["cameraId":42, "mode":"scanCode",
            "scanArea":[25, 10, 800, 800]], previous: options))
        XCTAssertEqual(scanner.scanArea?.width, 295)
        XCTAssertEqual(scanner.device, "back")
        XCTAssertTrue(scanner.permits("setZoom"))
        XCTAssertFalse(scanner.permits("takePhoto") || scanner.permits("startRecord"))
        XCTAssertNil(MiniProgramCameraOptions.key(["cameraId":true]))
        XCTAssertNil(MiniProgramCameraOptions.key(["cameraId":"id/other"]))
        XCTAssertNil(MiniProgramCameraOptions(["cameraId":42,"mode":"scanCode","scanArea":[1,2]], previous: options))
    }

    func testMapContractsArePageLocalAndOnlyReturnMeasuredRegion() throws {
        var maps: [MiniProgramMapState] = []
        @discardableResult func run(_ event: String, _ p: [String: Any] = [:], page: Int = 1, ok: Bool = true) -> [String: Any] {
            var args = p
            args["mapId"] = 17
            let response = MiniProgramMapOperations.run(event, params: args, page: page, maps: &maps)
            XCTAssertEqual((response["errMsg"] as? String)?.hasPrefix("\(event):" + (ok ? "ok" : "fail")), true, event)
            return response
        }
        let initial: [String: Any] = ["centerLatitude": 31.2, "centerLongitude": 121.4,
                                      "position":["top":2, "left": 4, "width":320,"height":240]]
        let start = run("insertMap", initial)
        XCTAssertEqual(start["containerId"] as? Int, 17)
        let map = try XCTUnwrap(maps.first)
        let screen = CGSize(width: 300, height: 400)
        let visible = map.layout(offset: CGPoint(x: 10, y: 42), viewport: screen)
        XCTAssertEqual(visible.origin, CGPoint(x: -6, y: -40))
        XCTAssertEqual(visible.clip, CGRect(x: 0, y: 0, width: 300, height: 200))
        XCTAssertTrue(map.layout(offset: CGPoint(x: 0, y: 250), viewport: screen).clip.isEmpty)
        XCTAssertEqual(map.layout(offset: CGPoint(x: 0, y: -10), viewport: screen).clip.minY, 12)
        run("insertXWebMap", initial, page: 2)
        run("insertMap", initial, ok: false)
        run("getMapRegion", ok: false)
        let points = [["latitude":31.1, "longitude":121.4], ["latitude":31.3, "longitude":121.6]]
        run("includeMapPoints", ["points":points, "padding":[4,8,4,8]])
        let center = run("getMapCenterLocation")
        XCTAssertEqual(try XCTUnwrap(center["longitude"] as? Double), 121.5, accuracy: 0.00001)
        XCTAssertEqual(maps[1].centerLongitude, 121.4)
        let sw = try XCTUnwrap(MiniProgramMapPoint(points[0]))
        let ne = try XCTUnwrap(MiniProgramMapPoint(points[1]))
        maps[0].viewport = .init(center: sw, southwest: sw, northeast: ne, scale: 12)
        XCTAssertEqual(run("getMapRegion")["southwest"] as? [String: Double], points[0])
        run("moveToMapLocation", points[1])
        XCTAssertNil(maps[0].viewport)
        run("addMapMarkers", ["markers":[["id":11, "latitude":2, "longitude":4]]])
        run("addMapMarkers", ["markers":[["id":11, "latitude":3, "longitude":4]]])
        run("updateMapMarkers", ["markers":[["id":11, "title":"店"]]])
        run("addMapMarkers", ["markers":[["id":22, "latitude":100, "longitude":4]],"clear":true], ok: false)
        XCTAssertEqual(maps[0].markers.count, 1)
        XCTAssertEqual(maps[0].markers.first?.identifier as? Int, 11)
        XCTAssertEqual(maps[0].markers.first?.title, "店")
        run("translateMapMarker", ["markerId":11, "keyFrames":[["rotate":25],points[0]]])
        XCTAssertEqual(maps[0].markers.first?.rotation, 25)
        XCTAssertEqual(maps[0].markers.first?.longitude, 121.4)
        run("removeMapMarkers", ["markers":[11]])
        XCTAssertTrue(maps[0].markers.isEmpty)
        run("addMapLines", ["lines":[["id":5, "points":points]]])
        run("addMapCircles", ["circles":[["radius":50, "latitude":2,"longitude":3]]])
        run("addMapPolygons", ["polygons":[["points":points+points]]])
        XCTAssertEqual(maps[0].lines.count + maps[0].circles.count + maps[0].polygons.count, 3)
        run("removeMapLines", ["lines":[5]])
        XCTAssertTrue(maps[0].lines.isEmpty)
        run("removeMap")
        run("getMapCenterLocation", ok: false)
        XCTAssertEqual(maps.first?.hostWebviewId, 2)
    }

    #if canImport(WebKit)
    func testCanvasNativeBuffersCropAndPageLifetime() async throws {
        let fs = MiniProgramFileSystem(rootDirectory: root)
        func page(_ id: Int) -> MiniProgramPageViewInstance {
            MiniProgramPageViewInstance(webviewId: id, sessionId: "unit", appId: "wx_unit", accountUsername: "offline",
                                        assetLoader: { _,_ in nil }, fileSystem: fs,
                                        onViewInvoke: { _,_,_,_ in }, onViewPublish: { _,_,_ in })
        }
        let p = page(1), other = page(2)
        defer { p.teardown(); other.teardown(); try? FileManager.default.removeItem(at: root) }
        func call(_ event: String, _ params: [String: Any], _ host: MiniProgramPageViewInstance? = nil) async -> [String: Any] {
            await (host ?? p).canvasEvent(event, params: params, scale: 2, files: fs, load: { _ in nil })
        }
        let setup: [String: Any] = ["viewId":42, "position":["height":4, "width":5]]
        let inserted = await call("insertXWebCanvas", setup)
        XCTAssertEqual(inserted["containerId"] as? Int, 42)
        let rgba = Data([255,0,0,128, 0,255,0,255])
        var args: [String: Any] = ["canvasId":42,"x":2,"y":1,"width":2,"height":1]
        let bad = await call("canvasPutImageData", args)
        XCTAssertTrue((bad["errMsg"] as? String)?.contains(":fail") == true)
        args["__nativeBuffers__"] = [["key":"data","base64":rgba.base64EncodedString()]]
        let write = await call("canvasPutImageData", args)
        XCTAssertEqual(write["errMsg"] as? String, "canvasPutImageData:ok")
        args["__nativeBuffers__"] = nil
        let pixels = await call("canvasGetImageData", args)
        XCTAssertEqual(MiniProgramCanvasManager.buffer(pixels), rgba)
        XCTAssertNil(pixels["data"])
        let unknown = await call("canvasGetImageData", args, other)
        XCTAssertTrue((unknown["errMsg"] as? String)?.contains(":fail") == true)
        args["destWidth"] = 8
        args["destHeight"] = 4
        let result = await call("canvasToTempFilePath", args)
        let path = try XCTUnwrap(result["tempFilePath"] as? String)
        guard case .local(let url, _)? = fs.resolve(path) else { return XCTFail("missing scoped temp file") }
        let source = try XCTUnwrap(CGImageSourceCreateWithURL(url as CFURL, nil))
        let image = try XCTUnwrap(CGImageSourceCreateImageAtIndex(source, 0, nil))
        XCTAssertEqual(image.width, 8)
        XCTAssertEqual(image.height, 4)
        args["canvasId"] = nil
        args["__nativeBuffers__"] = [["key":"data","base64":rgba.base64EncodedString()]]
        let fallback = await call("canvasToTempFilePath", args)
        XCTAssertNotNil(fallback["tempFilePath"])
        let mgr = p.canvasManager
        XCTAssertFalse(mgr.insertCanvas(id: "large", width: 4096, height: 4096, scale: 3))
        XCTAssertNil(mgr.getImageData(id: "42", x: Int.max, y: 0, width: 1, height: 1))
        XCTAssertFalse(mgr.putImageData(id: "42", x: 0, y: 0, width: Int.max, height: 5, data: []))
        let removed = await call("removeXWebCanvas", ["viewId":42])
        XCTAssertEqual(removed["errMsg"] as? String, "removeXWebCanvas:ok")
        XCTAssertNil(mgr.instance("42"))
    }
    #endif

    func testFeatureBytesAndBatteryOnlyDescribeSupportedCapabilities() {
        var state = MiniProgramDeviceState()
        XCTAssertNil(state.battery("getBatteryInfo")["level"])
        state.batteryLevel = 39
        state.charging = false
        XCTAssertEqual(state.battery("getBatteryInfo")["level"] as? Int, 39)
        XCTAssertEqual(state.battery("getBatteryInfo")["isCharging"] as? Bool, false)
        var meta = MiniProgramMetadata(appId:"wx_test")
        let indexes = [606,1025,775,955,740,909,1266,1305,1335,1336,1337,-1,99000]
        XCTAssertEqual(MiniProgramDeviceState.features(indexes, metadata: meta, release: false),
                       [0,0,1,1,0,0,0,0,0,0,0,0,0])
        meta.udpDomains = ["udp://unit.invalid:1000"]
        XCTAssertEqual(MiniProgramDeviceState.features(indexes, metadata: meta, release: true),
                       [1,0,1,1,1,1,0,0,0,0,0,0,0])
        state.plugins = ["wx_provider"]
        XCTAssertEqual(state.pluginFeatures([987, 1022, 915], provider:"unknown"), [0,0,0])
        XCTAssertEqual(state.pluginFeatures([987, 1022, 915], provider:"wx_provider"), [1,1,0])
        let ua = MiniProgramNetworkManager.hostUserAgent("wx_test")
        XCTAssertTrue(ua.contains("miniProgram/wx_test"))
        XCTAssertFalse(ua.contains("NetType/WIFI"))
    }

    func testHostStorageIsolationAndAtomicQuotaFailure() async throws {
        var info = MiniProgramLaunchInfo(appId:"wx_unit", accountUsername:"fixture")
        XCTAssertEqual(info.storageAccount, "fixture")
        info.localWxapkgBase64 = "offline-1"
        let local = info.storageAccount
        XCTAssertNotEqual(local, "fixture")
        info.localWxapkgBase64 = "offline-2"
        XCTAssertNotEqual(info.storageAccount, local)
        info.localWxapkgBase64 = nil
        info.versionType = 1
        XCTAssertNotEqual(info.storageAccount, "fixture")
        let unusual = MiniProgramKVStore.defaultRootDirectory(accountUsername:"offline", appId:"..")
        XCTAssertTrue(unusual.lastPathComponent.hasPrefix("opaque-"))
        let store = MiniProgramKVStore(rootDirectory: root)
        defer { try? FileManager.default.removeItem(at: root) }
        XCTAssertTrue(store.set(key:"a", data:"original", dataType:"String"))
        let oversized = String(repeating:"b", count:1_048_577)
        XCTAssertFalse(store.setBatch(storageId:0, values:[("a","changed","String"),("b",oversized,"String")]))
        XCTAssertEqual(store.get(key:"a")?.data, "original")
        XCTAssertNil(store.get(key:"b"))
        XCTAssertTrue(store.clearAll())
        try await Task.sleep(for: .milliseconds(180))
        XCTAssertNil(MiniProgramKVStore(rootDirectory:root).get(key:"a"))
    }

    func testPrivacyGuideNeedsVerifiedLinkAndMatchingDecision() async throws {
        @Sendable func response(_ url: String, scope: String = "jsapi_location", code: Int = 0) -> MiniProgramBridgeResult {
            let info: [String:Any] = ["action_code":1,"need_popup_scope_list":[scope],
                "wording":["privacy_protocol_desc":"查看<a href=\"\(url)\">隐私指引</a>"]]
            let value = try! JSONSerialization.data(withJSONObject: ["err_code":code, "data":info])
            let payload = try! JSONSerialization.data(withJSONObject: ["errMsg":"operateWXData:ok", "data":String(decoding:value,as:UTF8.self)])
            return .init(ok:true, resultJSON:String(decoding:payload, as:UTF8.self))
        }
        let guideURL = "https://mp.weixin.qq.com/mp/fixture?appId=wx_test_contract"
        let (_, host) = makeHost { _, method, raw in
            XCTAssertEqual(method,"operateWXData")
            XCTAssertTrue(raw.contains("webapi_getwxauserprivacyauthinfo"))
            return response(guideURL)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at:root) }
        let guide = await host.privacyGuide()
        XCTAssertEqual(guide?.url.absoluteString, guideURL)
        XCTAssertEqual(guide?.title, "隐私指引")
        XCTAssertFalse(host.privacyAgreed)
        let digest = try XCTUnwrap(guide?.digest)
        XCTAssertFalse(host.recordPrivacy(true,digest:"different"))
        XCTAssertTrue(host.recordPrivacy(true,digest:digest))
        XCTAssertTrue(host.privacyAgreed)
        host.acceptGuideResponse(response(guideURL,scope:"jsapi_record"))
        XCTAssertFalse(host.privacyAgreed)
        XCTAssertFalse(host.recordPrivacy(true,digest:digest))
        host.acceptGuideResponse(response("https://mp.weixin.qq.com.invalid/mp/fixture"))
        XCTAssertFalse(host.recordPrivacy(true,digest:digest))
        host.acceptGuideResponse(response(guideURL,code:7))
        XCTAssertFalse(host.privacyAgreed)
    }

    func testWeRunRequiresScopeAndReturnsOnlyEncryptedPayload() async throws {
        let (state, host) = makeHost { _,method,raw in
            if method == "authorize" {
                XCTAssertTrue(raw.contains("scope.werun"))
                return .init(ok:true,resultJSON:#"{"errMsg":"authorize:ok"}"#)
            }
            XCTAssertEqual(method,"operateWXData")
            XCTAssertTrue(raw.contains("webapi_getwerunstep_history"))
            return .init(ok:true,resultJSON:#"{"errMsg":"operateWXData:ok","data":{"err_code":0,"data":{"encrypted_data":"fixture-only","iv":"iv","plain":"not-forwarded"}}}"#)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at:root) }
        let first = await host.weRun()
        XCTAssertTrue(first.contains("getWeRunData:ok"))
        XCTAssertFalse(first.contains("not-forwarded"))
        XCTAssertEqual(state.localScopeOverrides["scope.werun"],true)
        host.foreground = false
        let second = await host.weRun()
        XCTAssertTrue(second.contains(":fail"))
        host.foreground = true
        state.localScopeOverrides["scope.werun"] = false
        let third = await host.weRun()
        XCTAssertTrue(third.contains(":fail"))
        XCTAssertFalse(MiniProgramHostPermissions.permitsOperation(["data":["data_list":[["api_name":"webapi_getwerunstep_history"]]]], profile:true))
    }

    func testPhoneV2OnlyExposesConfirmedFieldsAndDialerRejectsControlSequences() throws {
        typealias Host = MiniProgramHostPermissions
        let receipt = MiniProgramBridgeResult(ok: true, resultJSON:
            #"{"errMsg":"getPhoneNumber:ok","data":"{\"code\":\"fixture\",\"mobile\":\"private\"}","token":"sensitive","cloudID":"cloud"}"#)
        let value = Host.phoneReply(method: "getPhoneNumberV2", allowed: true, receipt: receipt)
        XCTAssertTrue(value.ok)
        let result = try XCTUnwrap(Host.object(value.resultJSON))
        XCTAssertEqual(result["errMsg"] as? String, "getPhoneNumberV2:ok")
        let data = try XCTUnwrap(Host.object(try XCTUnwrap(result["data"] as? String)))
        XCTAssertEqual(data["code"] as? String, "fixture")
        XCTAssertEqual(result["cloud_id"] as? String, "cloud")
        XCTAssertFalse(value.resultJSON.contains("private"))
        XCTAssertFalse(value.resultJSON.contains("sensitive"))
        let denied = Host.phoneReply(method: "getPhoneNumberV2", allowed: false, receipt: receipt)
        XCTAssertFalse(denied.ok)
        XCTAssertTrue(denied.resultJSON.contains("getPhoneNumberV2:fail user deny"))
        XCTAssertFalse(denied.resultJSON.contains("fixture"))
        for raw in [#"{"errMsg":"getPhoneNumber:ok","code":"no","err_no":1}"#,
                    #"{"errMsg":"getPhoneNumber:ok","encryptedData":"incomplete"}"#,
                    #"{"errMsg":"getPhoneNumberPrepare:ok","token":"private"}"#] {
            let reply = Host.phoneReply(method:"getPhoneNumber",allowed:true,receipt:.init(ok:true,resultJSON:raw))
            XCTAssertFalse(reply.ok)
            XCTAssertFalse(reply.resultJSON.contains("private"))
        }
        XCTAssertFalse(Host.permitsOperation(["data":["api_name":"webapi_getwxauserallphone"]],profile:true))
        XCTAssertEqual(Host.telephone(" +1 (202) 555-0100 ")?.absoluteString,"tel:+12025550100")
        for number in ["", "+", "1#2","1;2","1,2","a123","++1", "555+123"] { XCTAssertNil(Host.telephone(number)) }
    }

    func testBusyPromptCannotPersistDenialAndErrorEnvelopeCannotSubscribe() async throws {
        let (state, host) = makeHost { _,method,_ in
            XCTAssertEqual(method,"operateWXData")
            return .init(ok:true,resultJSON:#"{"errMsg":"operateWXData:ok","data":{"err_no":4,"data":{"InfoList":[{"TemplateId":"x","Title":"Ignore","TemplateType":2}]}}}"#)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at:root) }
        let ask = Task { await host.ask(title:"Existing",message:"fixture") }
        for _ in 0..<25 where state.hostConsent == nil { try await Task.sleep(for:.milliseconds(10)) }
        let current = try XCTUnwrap(state.hostConsent)
        let allowed = await host.requireLocal("scope.camera")
        XCTAssertFalse(allowed)
        XCTAssertNil(state.localScopeOverrides["scope.camera"])
        host.resolve(id:current.id,allowed:false)
        _ = await ask.value
        let response = await host.subscribe(["tmplIds":["x"]])
        XCTAssertTrue(response.contains(":fail"))
        XCTAssertNil(state.hostConsent)
    }

    #if canImport(AVFoundation) && canImport(ImageIO)
    func testMediaPickerValidatesFilesSourcesAndBatchBeforeSuccess() async throws {
        typealias Request = MiniProgramMediaRequest
        typealias Item = MiniProgramSelectedMedia
        let images = try XCTUnwrap(Request("chooseImage",["count":20,"mediaType":["video"]]))
        let videos = try XCTUnwrap(Request("chooseVideo",["count":20,"sourceType":["camera"]]))
        let media = try XCTUnwrap(Request("chooseMedia",["count":99]))
        XCTAssertEqual(images.limit,9)
        XCTAssertEqual(videos.limit,1)
        XCTAssertEqual(media.limit,20)
        XCTAssertEqual(images.sources,[.album,.photo])
        XCTAssertEqual(videos.sources,[.movie])
        XCTAssertEqual(media.sources,[.album,.photo,.movie])
        XCTAssertNil(Request("chooseMedia",["mediaType":["unsupported"]]))
        XCTAssertNil(Request("chooseImage",["sourceType":["album","background"]]))
        let fs = MiniProgramFileSystem(rootDirectory:root)
        defer { try? FileManager.default.removeItem(at:root) }
        let data = try XCTUnwrap(Data(base64Encoded:"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
        XCTAssertNil(Item.image(Data(),files:fs))
        XCTAssertNil(Item.image(Data("not-an-image".utf8),files:fs))
        XCTAssertNil(Item.payload([],request:images))
        let first = try XCTUnwrap(Item.image(data,files:fs))
        let second = try XCTUnwrap(Item.image(data,files:fs))
        XCTAssertNotEqual(first.path.wxPath,second.path.wxPath)
        XCTAssertEqual(try Data(contentsOf:first.path.fileURL),data)
        XCTAssertNil(Item.payload([first],request:videos))
        let batch = try XCTUnwrap(Item.payload([first,second],request:images))
        XCTAssertEqual(batch["tempFilePaths"] as? [String],[first.path.wxPath,second.path.wxPath])
        let mixed = try XCTUnwrap(Item.payload([second,first],request:media))
        XCTAssertEqual(mixed["type"] as? String,"image")
        let files = try XCTUnwrap(mixed["tempFiles"] as? [[String:Any]])
        XCTAssertEqual(files.first?["tempFilePath"] as? String,second.path.wxPath)
        XCTAssertEqual(files.last?["size"] as? Int,data.count)
        XCTAssertNil(Item.movie(first.path.fileURL,files:fs,remaining:data.count-1))
        let invalid = try XCTUnwrap(Item.movie(first.path.fileURL,files:fs,remaining:999))
        let rejected = await invalid.inspected(files:fs)
        XCTAssertNil(rejected)
        XCTAssertNil(Item.payload([invalid],request:videos))
        invalid.remove()
        let sample = URL(fileURLWithPath:#filePath).deletingLastPathComponent().deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Fixtures/sample.mp4")
        let copied = try XCTUnwrap(Item.movie(sample,files:fs,remaining:Item.batchLimit))
        let metadata = await copied.inspected(files:fs)
        let video = try XCTUnwrap(metadata)
        XCTAssertTrue(video.duration > 0 && video.width > 0 && video.height > 0)
        let single = try XCTUnwrap(Item.payload([video],request:videos))
        XCTAssertEqual(single["tempFilePath"] as? String,video.path.wxPath)
        let mixedResult = try XCTUnwrap(Item.payload([second,video,first],request:media))
        XCTAssertEqual(mixedResult["type"] as? String,"mix")
        let values = try XCTUnwrap(mixedResult["tempFiles"] as? [[String:Any]])
        XCTAssertEqual(values.compactMap { $0["fileType"] as? String },["image","video","image"])
        XCTAssertEqual(values[1]["duration"] as? Double,video.duration)
        XCTAssertNotNil(video.thumb)
        video.remove()
        XCTAssertTrue(FileManager.default.fileExists(atPath:sample.path))
        first.remove()
        XCTAssertNil(Item.payload([first,second],request:media))
        second.remove()
        XCTAssertTrue(try FileManager.default.contentsOfDirectory(atPath:fs.tempDir.path).isEmpty)
    }
    #endif

    func testPaymentPollRequiresMatchingTerminalStatus() {
        typealias Poll = MiniProgramPaymentPoll
        func poll(_ raw: String, ok: Bool = true) -> Poll { Poll(.init(ok:ok,resultJSON:raw)) }
        let confirmed = #"{"status":"paid","retCode":405,"transitiveData":"fixture"}"#
        XCTAssertEqual(poll(confirmed),.confirmed("fixture"))
        XCTAssertEqual(poll(confirmed,ok:false),.unavailable)
        XCTAssertEqual(poll(#"{"status":"paid","retCode":404}"#),.unavailable)
        XCTAssertEqual(poll(#"{"status":"paid","retCode":405,"error":"invalid"}"#),.unavailable)
        XCTAssertEqual(poll(#"{"status":"paid"}"#),.unavailable)
        XCTAssertEqual(poll(#"{"status":"scanned","retCode":404}"#),.scanned)
        XCTAssertEqual(poll(#"{"status":"expired","retCode":402}"#),.expired)
        XCTAssertEqual(poll(#"{"status":"cancelled","retCode":403}"#),.cancelled)
        XCTAssertEqual(poll(#"{"status":"waiting","retCode":408}"#),.waiting)
    }

    func testSubscriptionSettingsPreserveDenialsAndUnavailability() async throws {
        typealias Snapshot = MiniProgramSubscriptionSnapshot
        let duplicate = ["template_id":"dup","setting_status":1] as [String:Any]
        XCTAssertNil(Snapshot(["sub_msg_switch":1, "sub_msg_list":[duplicate,duplicate]]))
        XCTAssertNil(Snapshot(["sub_msg_list":[]]))
        let sample = try XCTUnwrap(Snapshot(["sub_msg_switch":0,"sub_msg_list":[
            ["template_id":"blocked","setting_status":1,"ban_flag":1,"is_accept_with_audio":1],
            ["template_id":"not_allowed","setting_status":0,"is_accept_with_audio":1],
            ["template_id":"__proto__","setting_status":1],
            ["sys_msg_type":2,"setting_status":1]
        ]]))
        XCTAssertFalse(sample.enabled)
        XCTAssertEqual(sample.items.map(\.status),[-1,0,1])
        XCTAssertEqual(sample.items.map(\.audio),[false,false,false])
        XCTAssertEqual(sample.items.last?.systemID,4668)
        let (state,host) = makeHost { _,method,_ in
            if method == "operateWXData" { return .init(ok:false,resultJSON:#"{"errMsg":"operateWXData:fail unavailable"}"#) }
            XCTAssertEqual(method,"getSetting")
            return .init(ok:true,resultJSON:#"{"errMsg":"getSetting:ok","authSetting":{"scope.userInfo":true}}"#)
        }
        defer { host.stop(); try? FileManager.default.removeItem(at:root) }
        let task = Task { await host.openSettings(#"{"withSubscriptions":true}"#, fromJS:true) }
        for _ in 0..<100 where !state.showPermissionsSheet || state.permissionsLoading {
            try await Task.sleep(for:.milliseconds(5))
        }
        XCTAssertNil(state.subscriptionSnapshot)
        host.closeSettings()
        let raw = await task.value
        XCTAssertFalse(raw.contains("subscriptionsSetting"))
        XCTAssertTrue(raw.contains("scope.userInfo"))
    }

    func testOpenUrlAppContactInfoAndFirstPartyBusinessAllowlist() throws {
        let json = """
        {
          "appId": "wx0d87bfbf7254037a",
          "username": "gh_test@app",
          "nickname": "我的账单",
          "iconUrl": "",
          "signature": "",
          "appVersion": 12,
          "openUrlDomains": ["tenpay.wechatpay.cn", "kf.qq.com"],
          "stablePassThroughInfoJson": "{\\"wxa_open_url_domain_list\\":[\\"tenpay.wechatpay.cn\\",\\"payapp.wechatpay.cn\\"]}"
        }
        """
        let meta = try JSONDecoder().decode(MiniProgramMetadata.self, from: Data(json.utf8))
        XCTAssertEqual(meta.openUrlDomains, ["tenpay.wechatpay.cn", "kf.qq.com"])
        XCTAssertNotNil(meta.stablePassThroughInfoJson)

        let legacyJson = """
        {"appId":"wx_legacy","username":"gh@app","nickname":"Legacy","iconUrl":"","signature":"","appVersion":1}
        """
        let legacyMeta = try JSONDecoder().decode(MiniProgramMetadata.self, from: Data(legacyJson.utf8))
        XCTAssertNil(legacyMeta.openUrlDomains)
        XCTAssertNil(legacyMeta.stablePassThroughInfoJson)

        let launch = MiniProgramLaunchInfo(appId: "wx0d87bfbf7254037a")
        let contactInfo = MiniProgramDualRuntimeCoordinator.buildAppContactInfo(metadata: meta, launchInfo: launch)
        let stable = try XCTUnwrap(contactInfo["stablePassThroughInfo"] as? [String: Any])
        let list = try XCTUnwrap(stable["wxa_open_url_domain_list"] as? [String])
        XCTAssertTrue(list.contains("tenpay.wechatpay.cn"))
        XCTAssertTrue(list.contains("payapp.wechatpay.cn"))
        XCTAssertTrue(list.contains("kf.qq.com"))

        let policy = MiniProgramNetworkPolicy(meta)
        XCTAssertTrue(policy.allows(try XCTUnwrap(URL(string: "https://tenpay.wechatpay.cn/userroll/readtemplate?t=userroll/index_tmpl")), for: .business))
        XCTAssertTrue(policy.allows(try XCTUnwrap(URL(string: "https://payapp.wechatpay.cn/mchqcplatform/outerapi/mmpaymchqcweb/BankTradeQuery/index.html")), for: .business))
    }

    func testNetworkManagerDeallocatesWithoutExplicitCancelAll() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("mp-net-deinit-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: root) }
        let fs = MiniProgramFileSystem(rootDirectory: root)
        weak var weakManager: MiniProgramNetworkManager?
        autoreleasepool {
            let manager = MiniProgramNetworkManager(fileSystem: fs, appId: "wx_deinit_test", appVersion: 1) { _, _ in }
            weakManager = manager
            XCTAssertNotNil(weakManager)
        }
        XCTAssertNil(weakManager, "MiniProgramNetworkManager must not leak via URLSession strong delegate cycle")
    }
}
