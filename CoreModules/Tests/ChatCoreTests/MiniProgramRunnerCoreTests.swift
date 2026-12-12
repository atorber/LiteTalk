import XCTest
@testable import ChatCore

final class MiniProgramRunnerCoreTests: XCTestCase {
    func testLaunchInfoJSONRoundTripPreservesWeChatContext() throws {
        let info = MiniProgramLaunchInfo(
            appId: "wx1234567890abcdef",
            username: "gh_sample@app",
            pagePath: "pages/detail/index.html?id=42",
            query: ["id": "42", "from": "chat"],
            scene: MiniProgramScene.groupCardWithShareTicket.rawValue,
            shareTicket: "ticket_xyz",
            version: 19,
            title: "点餐助手",
            sourceDisplayName: "示例门店",
            chatPeerId: "room@chatroom",
            accountUsername: "wxid_me",
            accountDisplayName: "Me"
        )
        let data = try JSONEncoder().encode(info)
        let decoded = try JSONDecoder().decode(MiniProgramLaunchInfo.self, from: data)
        XCTAssertEqual(decoded, info)
        XCTAssertEqual(decoded.sceneDescription, "群聊分享卡片")
    }

    func testDataStoreUUIDIsolatesAccountsAndApps() {
        let a1 = MiniProgramPolicy.dataStoreUUID(account: "wxid_a", appId: "wx_1")
        let a2 = MiniProgramPolicy.dataStoreUUID(account: "wxid_b", appId: "wx_1")
        let b1 = MiniProgramPolicy.dataStoreUUID(account: "wxid_a", appId: "wx_2")
        XCTAssertNotEqual(a1, a2)
        XCTAssertNotEqual(a1, b1)
        XCTAssertEqual(
            MiniProgramPolicy.serviceReferer(appId: "wx_1", version: 42),
            "https://servicewechat.com/wx_1/42/page-frame.html"
        )
        XCTAssertEqual(
            MiniProgramPolicy.normalizeRoute("/pages/index/index.html?x=1"),
            "pages/index/index"
        )
    }

    func testBuiltInDemoServesBootHTMLWithLaunchInfo() throws {
        let launch = MiniProgramLaunchInfo(
            appId: "wx_demo_app",
            pagePath: "pages/detail/index?id=9",
            query: ["id": "9"],
            scene: MiniProgramScene.momentsCard.rawValue,
            title: "朋友圈演示",
            isBuiltInDemo: true
        )
        let asset = try XCTUnwrap(MiniProgramBuiltInDemo.asset(for: "/__boot__.html", launch: launch))
        let htmlData = try XCTUnwrap(Data(base64Encoded: asset.bodyBase64))
        let html = try XCTUnwrap(String(data: htmlData, encoding: .utf8))
        XCTAssertTrue(html.contains("wx_demo_app"))
        XCTAssertTrue(html.contains("pages\\/detail\\/index") || html.contains("pages/detail/index"))
        XCTAssertTrue(html.contains("1154"))
    }

    @MainActor
    func testRuntimeStateDefaultsAndBridgeResult() throws {
        let launch = MiniProgramLaunchInfo(appId: "wx_state_test", title: "测试")
        let state = MiniProgramRuntimeState(launch: launch)
        XCTAssertFalse(state.disableSwipeBack)
        XCTAssertFalse(state.showHomeButton)
        XCTAssertFalse(state.toastMask)
        XCTAssertFalse(state.loadingHUDMask)
        XCTAssertEqual(state.navigationTitle, "测试")

        let res = MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"scanCode:ok"}"#)
        let data = try JSONEncoder().encode(res)
        let decoded = try JSONDecoder().decode(MiniProgramBridgeResult.self, from: data)
        XCTAssertEqual(decoded, res)

        XCTAssertNil(state.embeddedWebView)
        let wvA = MiniProgramRuntimeState.EmbeddedWebViewState(
            src: "https://m.lkcoffee.com/appClient/helpCenter/memberAgreement",
            route: "pages/webview/common"
        )
        let wvB = MiniProgramRuntimeState.EmbeddedWebViewState(
            src: "https://m.lkcoffee.com/appClient/helpCenter/memberAgreement",
            route: "pages/webview/common"
        )
        XCTAssertEqual(wvA, wvB)
        XCTAssertTrue(wvA.loading)
        XCTAssertFalse(wvA.canGoBack)
        state.embeddedWebView = wvA
        XCTAssertEqual(state.embeddedWebView?.route, "pages/webview/common")
    }

    func testKVStoreAndFileSystemOperations() throws {
        let tmp = FileManager.default.temporaryDirectory
            .appendingPathComponent("mp_fs_test_\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmp) }

        let kv = MiniProgramKVStore(rootDirectory: tmp)
        XCTAssertNil(kv.get(storageId: 0, key: "k1"))
        kv.set(storageId: 0, key: "k1", data: "hello", dataType: "String")
        XCTAssertEqual(kv.get(storageId: 0, key: "k1")?.data, "hello")
        XCTAssertEqual(kv.info(storageId: 0).keys, ["k1"])
        kv.remove(storageId: 0, key: "k1")
        XCTAssertNil(kv.get(storageId: 0, key: "k1"))

        let fs = MiniProgramFileSystem(rootDirectory: tmp) { path in
            path == "/pkg.txt" ? Data("from-pkg".utf8) : nil
        }
        let mk = fs.mkdir(path: "wxfile://usr/sub", recursive: true)
        XCTAssertEqual(mk["errMsg"] as? String, "mkdir:ok")

        let wr = fs.writeFile(path: "wxfile://usr/sub/a.txt", dataString: "abc123", nativeBuffers: nil, encoding: "utf8", append: false)
        XCTAssertEqual(wr["errMsg"] as? String, "writeFile:ok")

        let rd = fs.readFile(path: "wxfile://usr/sub/a.txt", encoding: "utf8")
        XCTAssertEqual(rd["errMsg"] as? String, "readFile:ok")
        XCTAssertEqual(rd["data"] as? String, "abc123")

        let pkgRd = fs.readFile(path: "/pkg.txt", encoding: "utf8")
        XCTAssertEqual(pkgRd["data"] as? String, "from-pkg")

        let st = fs.stat(path: "wxfile://usr/sub/a.txt", recursive: false)
        XCTAssertEqual(st["errMsg"] as? String, "stat:ok")
        XCTAssertEqual(st["size"] as? Int, 6)
        XCTAssertEqual(st["mode"] as? Int, 0o100644)
        let stats = st["stats"] as? [String: Any]
        XCTAssertEqual(stats?["size"] as? Int, 6)
        XCTAssertEqual(stats?["mode"] as? Int, 0o100644)

        let trav = fs.readFile(path: "wxfile://usr/../../etc/passwd", encoding: "utf8")
        XCTAssertTrue((trav["errMsg"] as? String)?.contains(":fail") == true)
    }

    func testServiceRuntimeBootsOfficialPublicLib() async throws {
        let libDir = "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/rea_audit/publiclib"
        guard FileManager.default.fileExists(atPath: "\(libDir)/WAServiceMainContext.js") else {
            return
        }
        let svcJS = try String(contentsOfFile: "\(libDir)/WAServiceMainContext.js", encoding: .utf8)
        let subJS = try String(contentsOfFile: "\(libDir)/WASubContext.js", encoding: .utf8)
        let cfgJSON = #"{"appId":"wx_unit","SDKVersion":"3.17.5","isIsolateContext":true,"isLazyLoad":false,"platform":"ios","preload":false,"debug":false,"host":{"env":"WeChat","version":402670880},"accountInfo":{"appId":"wx_unit","nickname":"Unit"},"appLaunchInfo":{"path":"pages/index/index","query":{},"scene":1001},"expt":{},"pages":["pages/index/index"],"page":{"pages/index/index.html":{}},"global":{"window":{}}}"#

        let exp = expectation(description: "subcontext evaluated app-service")
        let svc = MiniProgramServiceRuntime(
            onInvoke: { event, _, _, _ in
                if event == "getSystemInfo" || event == "getSystemInfoSync" || event == "getDeviceInfo" || event == "getWindowInfo" || event == "getAppBaseInfo" {
                    return #"{"errMsg":"\#(event):ok","platform":"ios","SDKVersion":"3.17.5","screenWidth":390,"screenHeight":844,"windowWidth":390,"windowHeight":760,"pixelRatio":2}"#
                }
                if event == "getPermissionBytes" { return #"{"errMsg":"getPermissionBytes:ok","permissionBytes":[]}"# }
                if event == "getABTestConfig" { return #"{"errMsg":"getABTestConfig:ok","result":""}"# }
                if event == "getNetworkType" { return #"{"errMsg":"getNetworkType:ok","networkType":"wifi"}"# }
                return #"{"errMsg":"\#(event):ok"}"#
            },
            onPublishToView: { _, _, _ in },
            readPackageTextSync: { path in
                if path == "/app-service.js" {
                    exp.fulfill()
                    return "App({ onLaunch: function() {} });"
                }
                return nil
            },
            readLibTextSync: { _ in nil }
        )
        await svc.boot(wxConfigJSON: cfgJSON, serviceLibJS: svcJS, subContextLibJS: subJS)
        svc.subscribeHandler(event: "onSubPackageReady", paramsJSON: #"{"moduleName":"__APP__","separatedPlugins":[]}"#, webviewId: 0)
        await fulfillment(of: [exp], timeout: 5.0)
        svc.teardown()
    }

    #if os(macOS)
    @MainActor
    func testDualRuntimeCoordinatorE2EOnRealCommercialMiniPrograms() async throws {
        let libDir = "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/rea_audit/publiclib"
        guard FileManager.default.fileExists(atPath: "\(libDir)/WAServiceMainContext.js"),
              FileManager.default.fileExists(atPath: "\(libDir)/WAWebview.js") else {
            return
        }

        let apps: [(name: String, appId: String, dir: String)] = [
            ("Mutong", "wx3cfb04cf8eac2c37", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/unpacked_all11/wx3cfb04cf8eac2c37"),
            ("Luckin", "wx21c7506e98a2fe75", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/unpacked_luckin"),
            ("Meituan", "wx2c348cf579069f99", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/iphone_mp_cache_v2/unpacked_meituan"),
            ("TencentAnimation", "wxcfa496c3eca687e7", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/unpacked_all11/wxcfa496c3eca687e7"),
            ("ClassicPageFrame", "wxc3615ba7c5ae2ea2", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/unpacked_all11/wxc3615ba7c5ae2ea2"),
            ("TencentMeeting", "wx33fd6cdc62520063", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/unpacked_all11/wx33fd6cdc62520063"),
            ("FakeCouple", "wx82c71dba14b15acc", "/Users/mac/.gemini/antigravity/brain/e29fbab8-59de-4d68-bdc7-8d133609ac5b/scratch/iphone_mp_cache_v2/unpacked_cp_main"),
        ]
        for entry in apps {
            guard FileManager.default.fileExists(atPath: "\(entry.dir)/app-config.json") else {
                return
            }
        }

        @Sendable nonisolated func extractHtmlScripts(_ html: String) -> String {
            var bodies: [String] = []
            var searchStart = html.startIndex
            while let openRange = html.range(of: "<script", range: searchStart..<html.endIndex),
                  let tagClose = html.range(of: ">", range: openRange.upperBound..<html.endIndex),
                  let endRange = html.range(of: "</script>", range: tagClose.upperBound..<html.endIndex) {
                let body = String(html[tagClose.upperBound..<endRange.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
                if !body.isEmpty {
                    bodies.append(body)
                }
                searchStart = endRange.upperBound
            }
            return bodies.joined(separator: "\n")
        }

        func makeAssetLoader(dir: String, appId: String, appConfigObj: [String: Any]) -> MiniProgramAssetLoader {
            return { _, path in
                let parts = path.split(separator: "?", maxSplits: 1)
                let clean = String(parts[0])
                let queryStr = parts.count > 1 ? String(parts[1]) : ""
                if clean.hasPrefix("/__publiclib__/") {
                    let name = String(clean.dropFirst("/__publiclib__/".count))
                    let primary = "\(libDir)/\(name)"
                    let fallback = "/Users/mac/Documents/wechat/litetalk-ios/rust/crates/wechat-ext-miniprogram/assets/publiclib/\(name)"
                    let chosen = FileManager.default.fileExists(atPath: primary) ? primary : fallback
                    let data = try Data(contentsOf: URL(fileURLWithPath: chosen))
                    return MiniProgramAssetPayload(
                        mime: name.hasSuffix(".html") ? "text/html" : "application/javascript",
                        bodyBase64: data.base64EncodedString()
                    )
                }
                if clean == "/__dual__/wx_config.json" {
                    let pages = (appConfigObj["pages"] as? [String]) ?? ["pages/index/index"]
                    let entryPage = (appConfigObj["entryPagePath"] as? String) ?? pages.first ?? "pages/index/index"
                    let normEntry = MiniProgramPolicy.normalizeRoute(entryPage)
                    var cfg: [String: Any] = appConfigObj
                    cfg["appId"] = appId
                    cfg["SDKVersion"] = "3.17.5"
                    cfg["isIsolateContext"] = true
                    cfg["isLazyLoad"] = FileManager.default.fileExists(atPath: "\(dir)/common.app.js") || FileManager.default.fileExists(atPath: "\(dir)/appservice.app.js")
                    cfg["preload"] = false
                    cfg["debug"] = false
                    cfg["host"] = ["env": "WeChat", "version": 402670880]
                    cfg["accountInfo"] = ["appId": appId, "nickname": appId]
                    cfg["appLaunchInfo"] = ["path": "\(normEntry).html", "query": [:], "scene": 1001]
                    cfg["expt"] = [:]
                    if cfg["global"] == nil, let win = appConfigObj["window"] {
                        cfg["global"] = ["window": win]
                    }
                    let data = try JSONSerialization.data(withJSONObject: cfg)
                    return MiniProgramAssetPayload(mime: "application/json", bodyBase64: data.base64EncodedString())
                }
                if clean == "/__dual__/page_scripts.json" {
                    var routeParam = ""
                    for pair in queryStr.split(separator: "&") {
                        let kv = pair.split(separator: "=", maxSplits: 1)
                        if kv.count == 2 && kv[0] == "path" {
                            routeParam = String(kv[1]).removingPercentEncoding ?? String(kv[1])
                        }
                    }
                    let route = MiniProgramPolicy.normalizeRoute(routeParam)
                    let subPackages = (appConfigObj["subPackages"] as? [[String: Any]]) ?? (appConfigObj["subpackages"] as? [[String: Any]]) ?? []
                    var matchedRoot: String?
                    var matchedIndependent = false
                    for sp in subPackages {
                        guard let rawRoot = sp["root"] as? String else { continue }
                        let spRoot = rawRoot.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                        guard !spRoot.isEmpty else { continue }
                        if route == spRoot || route.hasPrefix(spRoot + "/") {
                            if matchedRoot == nil || spRoot.count > matchedRoot!.count {
                                matchedRoot = spRoot
                                matchedIndependent = (sp["independent"] as? Bool) ?? false
                            }
                        }
                    }
                    var pkgRoots: [String] = []
                    if let root = matchedRoot {
                        if !matchedIndependent { pkgRoots.append("/") }
                        pkgRoots.append("/\(root)/")
                    } else {
                        pkgRoots.append("/")
                    }

                    let hasNonEmpty: (String) -> Bool = { p in
                        let rel = p.hasPrefix("/") ? String(p.dropFirst()) : p
                        if let attrs = try? FileManager.default.attributesOfItem(atPath: "\(dir)/\(rel)"),
                           let sz = attrs[.size] as? NSNumber {
                            return sz.intValue > 0
                        }
                        return false
                    }
                    let isLazy = FileManager.default.fileExists(atPath: "\(dir)/common.app.js")
                        && FileManager.default.fileExists(atPath: "\(dir)/webview.app.js")
                    var scripts: [String] = []
                    let pushUnique: (String) -> Void = { item in
                        if !scripts.contains(item) { scripts.append(item) }
                    }

                    if isLazy {
                        for p in pkgRoots {
                            let wxss = "\(p)app-wxss.js"
                            let pfHtml = "\(p)page-frame.html"
                            if hasNonEmpty(wxss) { pushUnique(wxss) }
                            else if hasNonEmpty(pfHtml) { pushUnique("/__dual__/html_script\(pfHtml)") }
                            let common = "\(p)common.app.js"
                            let webview = "\(p)webview.app.js"
                            if hasNonEmpty(common) { pushUnique(common) }
                            if hasNonEmpty(webview) { pushUnique(webview) }
                        }
                    } else {
                        for p in pkgRoots {
                            let pfJs = "\(p)page-frame.js"
                            let pfHtml = "\(p)page-frame.html"
                            let wxss = "\(p)app-wxss.js"
                            if hasNonEmpty(pfJs) { pushUnique(pfJs) }
                            if hasNonEmpty(pfHtml) { pushUnique("/__dual__/html_script\(pfHtml)") }
                            if hasNonEmpty(wxss) { pushUnique(wxss) }
                        }
                        if !route.isEmpty {
                            let pageHtml = "/\(route).html"
                            let pageWv = "/\(route).webview.js"
                            if hasNonEmpty(pageHtml) { pushUnique("/__dual__/html_script\(pageHtml)") }
                            else if hasNonEmpty(pageWv) { pushUnique(pageWv) }
                        }
                    }

                    let plan: [String: Any] = [
                        "subpackageRoot": matchedRoot.map { "/\($0)/" } ?? "",
                        "scripts": scripts
                    ]
                    let data = try JSONSerialization.data(withJSONObject: plan)
                    return MiniProgramAssetPayload(mime: "application/json", bodyBase64: data.base64EncodedString())
                }
                if clean.hasPrefix("/__dual__/html_script/") {
                    let relPath = String(clean.dropFirst("/__dual__/html_script/".count))
                    let full = URL(fileURLWithPath: dir).appendingPathComponent(relPath)
                    if let raw = try? Data(contentsOf: full),
                       let html = String(data: raw, encoding: .utf8) {
                        let js = extractHtmlScripts(html)
                        return MiniProgramAssetPayload(mime: "application/javascript", bodyBase64: Data(js.utf8).base64EncodedString())
                    }
                    return MiniProgramAssetPayload(mime: "application/javascript", bodyBase64: "")
                }
                let rel = clean.hasPrefix("/") ? String(clean.dropFirst()) : clean
                let full = URL(fileURLWithPath: dir).appendingPathComponent(rel)
                if let data = try? Data(contentsOf: full) {
                    let mime = clean.hasSuffix(".js") ? "application/javascript" : (clean.hasSuffix(".json") ? "application/json" : "application/octet-stream")
                    return MiniProgramAssetPayload(mime: mime, bodyBase64: data.base64EncodedString())
                }
                throw NSError(domain: "TestAsset", code: 404, userInfo: [NSLocalizedDescriptionKey: "Not found: \(clean)"])
            }
        }

        for entry in apps {
            let cfgData = try Data(contentsOf: URL(fileURLWithPath: "\(entry.dir)/app-config.json"))
            let cfgObj = (try JSONSerialization.jsonObject(with: cfgData)) as? [String: Any] ?? [:]
            let pages = cfgObj["pages"] as? [String] ?? ["pages/index/index"]
            let entryPath = (cfgObj["entryPagePath"] as? String) ?? pages.first ?? "pages/index/index"

            var tabBar: MiniProgramTabBarConfig? = nil
            if let tb = cfgObj["tabBar"] as? [String: Any], let list = tb["list"] as? [[String: Any]] {
                let items = list.map {
                    MiniProgramTabBarItem(
                        pagePath: $0["pagePath"] as? String ?? "",
                        text: $0["text"] as? String ?? ""
                    )
                }
                tabBar = MiniProgramTabBarConfig(list: items)
            }
            let appConfig = MiniProgramAppConfig(
                entryPagePath: entryPath,
                pages: pages,
                tabBar: tabBar
            )
            let launch = MiniProgramLaunchInfo(
                appId: entry.appId,
                pagePath: entryPath,
                scene: 1001,
                title: entry.name,
                accountUsername: "wxid_e2e_test"
            )
            let session = MiniProgramSessionHandle(
                sessionId: "e2e_\(entry.appId)",
                bootUrl: "wxapp://\(entry.appId)/page-frame.html",
                launchInfo: launch,
                metadata: MiniProgramMetadata(appId: entry.appId, nickname: entry.name),
                appConfig: appConfig
            )
            let state = MiniProgramRuntimeState(launch: launch)
            let loader = makeAssetLoader(dir: entry.dir, appId: entry.appId, appConfigObj: cfgObj)
            let bridge: MiniProgramBridgeHandler = { _, method, _ in
                if method == "login" {
                    return MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"login:ok","code":"e2e_code"}"#)
                }
                if method == "getSetting" {
                    return MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"getSetting:ok","authSetting":{"scope.userInfo":true},"subscriptionsSetting":{"mainSwitch":true,"itemSettings":{}}}"#)
                }
                if method == "checkSession" {
                    return MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"checkSession:ok"}"#)
                }
                return MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"\#(method):ok"}"#)
            }

            let coord = MiniProgramDualRuntimeCoordinator(
                session: session,
                state: state,
                assetLoader: loader,
                bridgeHandler: bridge,
                onClose: {},
                onApplyUpdate: {}
            )

            let win = NSWindow(
                contentRect: NSRect(x: -2000, y: -2000, width: 390, height: 844),
                styleMask: [.borderless],
                backing: .buffered,
                defer: false
            )
            win.isReleasedWhenClosed = false
            await coord.launch()

            guard let initialWV = coord.currentPage?.webView else {
                XCTFail("[\(entry.name)] missing currentPage, error: \(state.errorMessage ?? "nil"), logs: \(state.diagnosticLogs)")
                coord.teardown()
                continue
            }
            initialWV.frame = NSRect(x: 0, y: 0, width: 390, height: 844)
            win.contentView?.addSubview(initialWV)

            let minWxNodes = switch entry.name {
            case "FakeCouple": 50
            case "Meituan": 12
            case "TencentMeeting": 10
            default: 1
            }
            let minHtmlLen = switch entry.name {
            case "FakeCouple": 5000
            case "TencentMeeting": 500
            case "Meituan": 150
            default: 100
            }
            var stats: [String: Any] = [:]
            var wv = initialWV
            for _ in 0..<40 {
                try? await Task.sleep(for: .milliseconds(200))
                guard let activeWV = coord.currentPage?.webView else { continue }
                wv = activeWV
                if activeWV.superview !== win.contentView {
                    activeWV.frame = NSRect(x: 0, y: 0, width: 390, height: 844)
                    win.contentView?.addSubview(activeWV)
                }
                if entry.name == "TencentAnimation" && coord.currentPage?.route != "pages/tab1/tab1" {
                    continue
                }
                let res = try? await activeWV.evaluateJavaScript("""
                (() => {
                    const body = document.body;
                    const wxNodes = document.querySelectorAll('wx-view,wx-text,wx-image,wx-scroll-view,wx-swiper,wx-button,view,text').length;
                    const styles = document.querySelectorAll('style').length;
                    const textLen = (body ? body.innerText : '').trim().length;
                    const htmlLen = body ? body.innerHTML.length : 0;
                    return { wxNodes, styles, textLen, htmlLen };
                })()
                """)
                if let dict = res as? [String: Any] {
                    stats = dict
                    let wxNodes = dict["wxNodes"] as? Int ?? 0
                    let styles = dict["styles"] as? Int ?? 0
                    let htmlLen = dict["htmlLen"] as? Int ?? 0
                    if wxNodes >= minWxNodes && styles > 0 && htmlLen >= minHtmlLen && state.webContentReady {
                        break
                    }
                }
            }

            if entry.name == "TencentAnimation" {
                XCTAssertEqual(coord.currentPage?.route, "pages/tab1/tab1", "[TencentAnimation] expected homeEntry to redirectTo pages/tab1/tab1")
            }

            let wxNodes = stats["wxNodes"] as? Int ?? 0
            let styles = stats["styles"] as? Int ?? 0
            let htmlLen = stats["htmlLen"] as? Int ?? 0
            XCTAssertGreaterThan(styles, 0, "[\(entry.name)] expected <style> > 0, got \(stats), logs: \(state.diagnosticLogs)")
            XCTAssertGreaterThanOrEqual(wxNodes, minWxNodes, "[\(entry.name)] expected wxNodes >= \(minWxNodes), got \(stats), logs: \(state.diagnosticLogs)")
            XCTAssertGreaterThanOrEqual(htmlLen, minHtmlLen, "[\(entry.name)] expected htmlLen >= \(minHtmlLen), got \(stats), logs: \(state.diagnosticLogs)")
            XCTAssertTrue(state.webContentReady, "[\(entry.name)] expected state.webContentReady == true, logs: \(state.diagnosticLogs)")
            if entry.name == "Luckin" {
                let hasFontRecords = (try? await wv.evaluateJavaScript("Array.isArray(window.__fontFaceRecords__)")) as? Bool ?? false
                XCTAssertTrue(hasFontRecords, "[Luckin] expected window.__fontFaceRecords__ to be an Array")
                let viewPlatform = (try? await wv.evaluateJavaScript("window.__wxConfig && window.__wxConfig.platform")) as? String
                XCTAssertEqual(viewPlatform, "mac", "[Luckin] View-layer platform must stay 'mac' so <image webp> renders natively")

                // Wait past App.onLaunch's 1000ms timer so wx.loadFontFace('iconluckin') runs
                try? await Task.sleep(for: .milliseconds(1800))
                await coord.switchTab(url: "pages/index/member/center")
                if let centerWV = coord.currentPage?.webView {
                    centerWV.frame = NSRect(x: 0, y: 0, width: 390, height: 844)
                    win.contentView?.addSubview(centerWV)
                    var fontFamilies = ""
                    for _ in 0..<20 {
                        try? await Task.sleep(for: .milliseconds(200))
                        fontFamilies = (try? await centerWV.evaluateJavaScript("Array.from(document.fonts).map(f => f.family + ':' + f.status).join(',')")) as? String ?? ""
                        if fontFamilies.contains("iconluckin") {
                            break
                        }
                    }
                    XCTAssertTrue(fontFamilies.contains("iconluckin"), "[Luckin] expected iconluckin in member/center document.fonts, got: \(fontFamilies)")
                } else {
                    XCTFail("[Luckin] missing member/center webView after switchTab")
                }
            }
            if entry.name == "TencentMeeting" || entry.name == "FakeCouple" || entry.name == "Meituan" {
                let fatalLogs = state.diagnosticLogs.filter {
                    $0.contains("Component is not found in path \"wx://not-found\"")
                        || $0.contains("undefined is not an object (evaluating 'Object.keys(i)')")
                        || $0.contains("undefined is not an object (evaluating 'e.initSDK')")
                        || $0.contains("undefined is not an object (evaluating 't[c]=()=>{}')")
                }
                XCTAssertTrue(fatalLogs.isEmpty, "[\(entry.name)] unexpected fatal runtime logs: \(fatalLogs)")
            }

            // Also test navigation + KV storage persistence on Mutong
            if entry.name == "Mutong", pages.count > 1 {
                let secondRoute = MiniProgramPolicy.normalizeRoute(pages[1])
                await coord.navigateTo(url: secondRoute)
                XCTAssertEqual(state.pageDepth, 2)
                XCTAssertEqual(state.activeRoute, secondRoute)
                coord.navigateBack(delta: 1)
                XCTAssertEqual(state.pageDepth, 1)

                let kvDir = MiniProgramKVStore.defaultRootDirectory(accountUsername: "wxid_e2e_test", appId: entry.appId)
                let kv = MiniProgramKVStore(rootDirectory: kvDir, fileName: "kv_storage.json")
                kv.set(storageId: 0, key: "e2e_persist", data: "ok_123", dataType: "String")
                kv.flushSync()
                let kvReloaded = MiniProgramKVStore(rootDirectory: kvDir, fileName: "kv_storage.json")
                XCTAssertEqual(kvReloaded.get(storageId: 0, key: "e2e_persist")?.data, "ok_123")
                kvReloaded.remove(storageId: 0, key: "e2e_persist")
                kvReloaded.flushSync()
            }

            if entry.name == "ClassicPageFrame" {
                var classicFonts = ""
                for _ in 0..<20 {
                    try? await Task.sleep(for: .milliseconds(150))
                    classicFonts = (try? await wv.evaluateJavaScript("Array.from(document.fonts).map(f => f.family + ':' + f.status).join(',')")) as? String ?? ""
                    if classicFonts.contains("iconfont:loaded") {
                        break
                    }
                }
                XCTAssertTrue(classicFonts.contains("iconfont:loaded"), "[ClassicPageFrame] expected protocol-relative iconfont:loaded in document.fonts, got: \(classicFonts)")
            }

            if let tbList = tabBar?.list, tbList.count >= 2 {
                let secondTab = MiniProgramPolicy.normalizeRoute(tbList[1].pagePath)
                await coord.switchTab(url: secondTab)
                XCTAssertEqual(state.activeRoute, secondTab)
            }

            coord.teardown()
            win.close()
        }
    }

    @MainActor
    func testFileSystemDispatchOffMainActorDoesNotDeadlockWithMainActorAssetLoader() async {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("mp-deadlock-test-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

        @MainActor
        func mainActorFetch(path: String) -> MiniProgramAssetPayload? {
            if path == "/assets/sample.txt" || path == "assets/sample.txt" {
                return MiniProgramAssetPayload(
                    mime: "text/plain",
                    bodyBase64: Data("hello-mp".utf8).base64EncodedString()
                )
            }
            return nil
        }

        let loader: MiniProgramAssetLoader = { _, path in
            await MainActor.run { mainActorFetch(path: path) }
        }
        let fs = MiniProgramFileSystem(rootDirectory: dir) { pkgPath in
            if Thread.isMainThread { return nil }
            let sem = DispatchSemaphore(value: 0)
            var out: Data?
            Task.detached {
                if let p = try? await loader("s", pkgPath) {
                    out = Data(base64Encoded: p.bodyBase64)
                }
                sem.signal()
            }
            _ = sem.wait(timeout: .now() + .seconds(3))
            return out
        }

        // Calling from a detached task (just like handleAsyncJSAPI does now) must succeed
        // even when `assetLoader` hops back to `@MainActor`.
        let result = await Task.detached {
            fs.readFile(path: "assets/sample.txt", encoding: "utf8", position: nil, length: nil)
        }.value
        XCTAssertEqual(result["data"] as? String, "hello-mp")
    }
    #endif

    func testNetworkManagerDoesNotDuplicateGetQueryStringFromPublicLibDataStr() {
        let prebuilt = "https://capi.luckincoffee.com/resource/m/sys/base/myPageSectionShow/newUI?cid=230101&q=abc%2Bdef%3D&sign=123"
        let resolvedFromDataStr = MiniProgramNetworkManager.resolvedRequestURL(
            urlString: prebuilt,
            method: "GET",
            data: "cid=230101&q=abc%2Bdef%3D&sign=123"
        )
        XCTAssertEqual(resolvedFromDataStr?.absoluteString, prebuilt)

        let resolvedFromJSONStr = MiniProgramNetworkManager.resolvedRequestURL(
            urlString: prebuilt,
            method: "GET",
            data: #"{"cid":230101}"#
        )
        XCTAssertEqual(resolvedFromJSONStr?.absoluteString, prebuilt)

        let resolvedFromDict = MiniProgramNetworkManager.resolvedRequestURL(
            urlString: "https://example.com/api",
            method: "GET",
            data: ["a": "1", "b": "2"]
        )
        XCTAssertEqual(resolvedFromDict?.absoluteString, "https://example.com/api?a=1&b=2")

        let resolvedProtocolRelative = MiniProgramNetworkManager.resolvedRequestURL(
            urlString: "//at.alicdn.com/t/c/font_1629844_i7tvipn4lfq.woff2?t=1",
            method: "GET",
            data: nil
        )
        XCTAssertEqual(resolvedProtocolRelative?.absoluteString, "https://at.alicdn.com/t/c/font_1629844_i7tvipn4lfq.woff2?t=1")
    }

    func testURLSchemeHandlerProtocolRelativeHTTPSMapping() {
        let external = URL(string: "wxapp://at.alicdn.com/t/c/font_1629844_i7tvipn4lfq.woff2?t=1732196845915")!
        XCTAssertEqual(
            MiniProgramURLSchemeHandler.protocolRelativeHTTPSURL(from: external)?.absoluteString,
            "https://at.alicdn.com/t/c/font_1629844_i7tvipn4lfq.woff2?t=1732196845915"
        )
        let localApp = URL(string: "wxapp://wxc3615ba7c5ae2ea2/page-frame.html")!
        XCTAssertNil(MiniProgramURLSchemeHandler.protocolRelativeHTTPSURL(from: localApp))
        let fallbackLocal = URL(string: "wxapp://app/index.html")!
        XCTAssertNil(MiniProgramURLSchemeHandler.protocolRelativeHTTPSURL(from: fallbackLocal))
        XCTAssertEqual(
            MiniProgramURLSchemeHandler.resolvedContentType(upstream: "application/octet-stream", pathExtension: "woff2"),
            "font/woff2"
        )
    }

    func testServiceRuntimeTimersSurviveGarbageCollection() async {
        let expectationFired = expectation(description: "delayed setTimeout survives GC")
        let cancelledFired = expectation(description: "cleared setTimeout must not fire")
        cancelledFired.isInverted = true

        let runtime = MiniProgramServiceRuntime(
            onInvoke: { event, paramsJSON, _, _ in
                if event == "reportKeyValue" {
                    if paramsJSON.contains("TIMER_FIRED") {
                        expectationFired.fulfill()
                    } else if paramsJSON.contains("CANCELLED_FIRED") {
                        cancelledFired.fulfill()
                    }
                }
                return #"{"errMsg":"\#(event):ok"}"#
            },
            onPublishToView: { _, _, _ in },
            readPackageTextSync: { _ in nil },
            readLibTextSync: { _ in nil }
        )

        let serviceStub = """
        setTimeout(function() {
          WeixinJSCore.invokeHandler('reportKeyValue', JSON.stringify({ tag: 'TIMER_FIRED' }), 0);
        }, 150);
        var cancelId = setTimeout(function() {
          WeixinJSCore.invokeHandler('reportKeyValue', JSON.stringify({ tag: 'CANCELLED_FIRED' }), 0);
        }, 100);
        clearTimeout(cancelId);
        // Allocate enough temporary JS objects to trigger JavaScriptCore GC before timer fires.
        var junk = [];
        for (var i = 0; i < 60000; i++) {
          junk.push({ i: i, s: 'xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx' });
        }
        junk = null;
        """
        await runtime.boot(wxConfigJSON: "{}", serviceLibJS: serviceStub, subContextLibJS: "")
        await fulfillment(of: [expectationFired, cancelledFired], timeout: 2.0)
        runtime.teardown()
    }

    func testResolveRouteURLHandlesRelativeAndAbsolutePaths() {
        XCTAssertEqual(
            MiniProgramPolicy.resolveRouteURL("../login/index", relativeTo: "pages/login/index"),
            "pages/login/index"
        )
        XCTAssertEqual(
            MiniProgramPolicy.resolveRouteURL("../other/page?a=1", relativeTo: "pages/login/index"),
            "pages/other/page?a=1"
        )
        XCTAssertEqual(
            MiniProgramPolicy.resolveRouteURL("./child", relativeTo: "sub/pages/index"),
            "sub/pages/child"
        )
        XCTAssertEqual(
            MiniProgramPolicy.resolveRouteURL("/waimai-mt/pages/web-view/web-view?x=1", relativeTo: "index/pages/mt/mt"),
            "waimai-mt/pages/web-view/web-view?x=1"
        )
    }

    func testParseEmbeddedWebViewURLEncodesUnescapedCharactersWithoutDoubleEncoding() {
        let plain = MiniProgramPolicy.parseEmbeddedWebViewURL("https://example.com/a?x=1%2F2&y=a%3Db")
        XCTAssertEqual(plain?.absoluteString, "https://example.com/a?x=1%2F2&y=a%3Db")

        let unescaped = MiniProgramPolicy.parseEmbeddedWebViewURL("https://example.com/path?a={\"k\":1}|2&title=神券 100%")
        XCTAssertNotNil(unescaped)
        XCTAssertEqual(unescaped?.host, "example.com")
        XCTAssertTrue(unescaped?.absoluteString.contains("%25") == true)
    }

    func testEmbeddedWebViewStateRetainsHtmlIdAndHostWebviewId() {
        let embedded = MiniProgramRuntimeState.EmbeddedWebViewState(
            src: "https://market.waimai.meituan.com/gundam/dv1y2Vav/index.html",
            route: "waimai-mt/pages/web-view/web-view",
            loading: true,
            progress: 0.1,
            canGoBack: false,
            pageTitle: nil,
            htmlId: 42,
            hostWebviewId: 7
        )
        XCTAssertEqual(embedded.htmlId, 42)
        XCTAssertEqual(embedded.hostWebviewId, 7)
    }

    @MainActor
    func testCanvasManagerDrawExportAndPixelRoundTrip() {
        let mgr = MiniProgramCanvasManager()
        mgr.insertCanvas(id: "c1", width: 40, height: 40, scale: 1)
        let ok = mgr.drawCanvas(
            id: "c1",
            actions: [
                ["method": "setFillStyle", "data": ["#ff0000"]],
                ["method": "fillRect", "data": [0, 0, 20, 20]]
            ],
            reserve: false,
            imageResolver: { _ in nil }
        )
        XCTAssertTrue(ok)
        let png = mgr.exportToImageData(id: "c1", fileType: "png", quality: 1.0)
        XCTAssertNotNil(png)
        XCTAssertGreaterThan(png?.count ?? 0, 20)
        let pixels = mgr.getImageData(id: "c1", x: 0, y: 0, width: 10, height: 10)
        XCTAssertEqual(pixels?.count, 10 * 10 * 4)
        XCTAssertEqual(pixels?[0], 255)
        XCTAssertEqual(pixels?[1], 0)
        mgr.teardown()
    }

    @MainActor
    func testAudioManagerInstanceLifecycle() {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("mp_audio_test_\(UUID().uuidString)")
        let fs = MiniProgramFileSystem(rootDirectory: dir) { _ in nil }
        let mgr = MiniProgramAudioManager(
            sessionId: "s1",
            fileSystem: fs,
            assetLoader: { _, _ in nil },
            onServiceEvent: { _, _ in }
        )
        let aid = mgr.createAudioInstance()
        XCTAssertFalse(aid.isEmpty)
        let state = mgr.getAudioState(audioId: aid)
        XCTAssertEqual(state["errMsg"] as? String, "getAudioState:ok")
        XCTAssertEqual(state["paused"] as? Bool, true)
        mgr.destroyAudioInstance(audioId: aid)
        let missing = mgr.getAudioState(audioId: aid)
        XCTAssertEqual(missing["errMsg"] as? String, "getAudioState:fail audio instance not found")
        mgr.teardown()
        try? FileManager.default.removeItem(at: dir)
    }

    func testWorkerManagerExecutesAndPostsMessageBack() {
        let exp = expectation(description: "worker posts message to app service")
        let wm = MiniProgramWorkerManager(
            readPackageTextSync: { path in
                if path == "/workers/calc.js" {
                    return "WeixinWorker.postMsgToAppService({ sum: 42 });"
                }
                return nil
            },
            readLibTextSync: { _ in nil },
            onWorkerToService: { _, msg in
                if msg.contains("42") {
                    exp.fulfill()
                }
            }
        )
        let wid = wm.createWorker(scriptPath: "workers/calc.js", wxConfigJSON: "{}")
        XCTAssertGreaterThan(wid, 0)
        wait(for: [exp], timeout: 3.0)
        wm.terminate(workerId: wid)
        wm.teardown()
    }

    @MainActor
    func testHardwareBridgeAndMapStateAndTabBarOverrides() {
        let hw = MiniProgramHardwareBridge { _, _ in }
        let s1 = hw.createSocket(isUDP: true)
        let s2 = hw.createSocket(isUDP: false)
        XCTAssertNotEqual(s1, s2)
        XCTAssertEqual(hw.operateUDPSocket(socketId: s1, operation: "close", params: [:])["errMsg"] as? String, "operateUDPSocket:ok")
        XCTAssertEqual(hw.operateTCPSocket(socketId: s2, operation: "close", params: [:])["errMsg"] as? String, "operateTCPSocket:ok")
        hw.teardown()

        let mapState = MiniProgramMapState(
            id: "m1",
            frame: CGRect(x: 0, y: 0, width: 320, height: 240),
            centerLatitude: 31.2304,
            centerLongitude: 121.4737,
            markers: [MiniProgramMapMarker(id: "mk1", latitude: 31.23, longitude: 121.47, title: "店")]
        )
        XCTAssertEqual(mapState.markers.count, 1)

        let runtimeState = MiniProgramRuntimeState(launch: MiniProgramLaunchInfo(appId: "wxtest"))
        runtimeState.tabBarItemOverrides[0] = .init(text: "新标题")
        runtimeState.tabBarStyleOverride = .init(color: "#111111", selectedColor: "#07c160", backgroundColor: "#000000", borderStyle: "white")
        XCTAssertEqual(runtimeState.tabBarItemOverrides[0]?.text, "新标题")
        XCTAssertEqual(runtimeState.tabBarStyleOverride?.backgroundColor, "#000000")
    }

    func testMiniProgramSearchItemDecodingAndScene() throws {
        XCTAssertEqual(MiniProgramScene.topSearch.rawValue, 1005)
        XCTAssertEqual(MiniProgramScene.discoverySearch.rawValue, 1006)
        let json = """
        {
          "appId": "wx21c7506e98a2fe75",
          "username": "gh_luckin@app",
          "nickname": "瑞幸咖啡",
          "iconUrl": "https://cdn.example.com/icon.png",
          "description": "专业咖啡服务",
          "pagePath": "pages/index/index",
          "category": "餐饮",
          "score": "4.9",
          "appVersion": 42,
          "sourceTag": "朋友使用过"
        }
        """
        let item = try JSONDecoder().decode(MiniProgramSearchItem.self, from: Data(json.utf8))
        XCTAssertEqual(item.id, "wx21c7506e98a2fe75")
        XCTAssertEqual(item.displayName, "瑞幸咖啡")
        XCTAssertEqual(item.appVersion, 42)
        XCTAssertEqual(item.sourceTag, "朋友使用过")

        let fallbackOnly = MiniProgramSearchItem(username: "gh_only@app")
        XCTAssertEqual(fallbackOnly.id, "gh_only@app")
        XCTAssertEqual(fallbackOnly.displayName, "gh_only@app")
    }

    func testNetworkManagerSanitizesForbiddenAndNonScalarHeaders() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("mp_hdr_\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmp) }
        let fs = MiniProgramFileSystem(rootDirectory: tmp) { _ in nil }
        let nm = MiniProgramNetworkManager(fileSystem: fs, appId: "wxheaderstest", appVersion: 1) { _, _ in }
        var req = URLRequest(url: URL(string: "https://lovelove-api.codefuture.top/1.0/user/profile")!)
        nm.applyHeaders([
            "Host": "evil.example.com",
            "host": ["env": "WeChat"],
            "Content-Length": 999,
            "Transfer-Encoding": "chunked",
            "x-jike-access-token": "tok_abc\r\nInjected: 1",
            "brand": "iPhone",
            "benchmarkLevel": 50,
            "isAudit": false,
            "safeArea": ["top": 47],
            "badNull": NSNull(),
            "badArray": [1, 2, 3],
        ], to: &req)

        XCTAssertNil(req.value(forHTTPHeaderField: "Host"))
        XCTAssertNil(req.value(forHTTPHeaderField: "Content-Length"))
        XCTAssertNil(req.value(forHTTPHeaderField: "Transfer-Encoding"))
        XCTAssertNil(req.value(forHTTPHeaderField: "safeArea"))
        XCTAssertNil(req.value(forHTTPHeaderField: "badNull"))
        XCTAssertNil(req.value(forHTTPHeaderField: "badArray"))
        XCTAssertEqual(req.value(forHTTPHeaderField: "x-jike-access-token"), "tok_abcInjected: 1")
        XCTAssertEqual(req.value(forHTTPHeaderField: "brand"), "iPhone")
        XCTAssertEqual(req.value(forHTTPHeaderField: "benchmarkLevel"), "50")
        XCTAssertEqual(req.value(forHTTPHeaderField: "isAudit"), "false")
    }

    @MainActor
    func testDeviceWindowAndAppBaseInfoAreSeparated() {
        let launch = MiniProgramLaunchInfo(appId: "wx82c71dba14b15acc")
        let session = MiniProgramSessionHandle(
            sessionId: "test_sep",
            bootUrl: "wxapp://wx82c71dba14b15acc/page-frame.html",
            launchInfo: launch,
            metadata: MiniProgramMetadata(appId: "wx82c71dba14b15acc"),
            appConfig: MiniProgramAppConfig()
        )
        let state = MiniProgramRuntimeState(launch: launch)
        let router = MiniProgramDualRuntimeCoordinator(
            session: session,
            state: state,
            assetLoader: { _, _ in nil },
            bridgeHandler: { _, m, _ in MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"\#(m):ok"}"#) },
            onClose: {},
            onApplyUpdate: {}
        )

        let dev = router.handleSyncJSAPI(event: "getDeviceInfo", params: [:])
        XCTAssertEqual(dev?["errMsg"] as? String, "getDeviceInfo:ok")
        XCTAssertNotNil(dev?["brand"])
        XCTAssertNotNil(dev?["model"])
        XCTAssertNotNil(dev?["system"])
        XCTAssertNotNil(dev?["platform"])
        XCTAssertNil(dev?["host"])
        XCTAssertNil(dev?["safeArea"])

        let base = router.handleSyncJSAPI(event: "getAppBaseInfo", params: [:])
        XCTAssertEqual(base?["errMsg"] as? String, "getAppBaseInfo:ok")
        XCTAssertNotNil(base?["host"])
        XCTAssertEqual(base?["SDKVersion"] as? String, "3.17.5")

        let win = router.handleSyncJSAPI(event: "getWindowInfo", params: [:])
        XCTAssertEqual(win?["errMsg"] as? String, "getWindowInfo:ok")
        XCTAssertNotNil(win?["safeArea"])
        XCTAssertNotNil(win?["windowHeight"])
    }

    func testServiceRuntimeBtoaAtobRoundTripsBinaryBytes() async {
        let resultBox = LockedBox<String>("")
        let exp = expectation(description: "btoa/atob binary roundtrip")
        let runtime = MiniProgramServiceRuntime(
            onInvoke: { ev, paramsJSON, _, _ in
                if ev == "binaryProbe" {
                    resultBox.set(paramsJSON)
                    exp.fulfill()
                }
                return nil
            },
            onPublishToView: { _, _, _ in },
            readPackageTextSync: { _ in nil },
            readLibTextSync: { _ in nil }
        )

        let serviceJS = """
        (function() {
          var s = '';
          for (var i = 0; i < 256; i++) s += String.fromCharCode(i);
          var b64 = btoa(s);
          var back = atob(b64);
          var match = back.length === 256;
          for (var j = 0; j < 256 && match; j++) {
            if (back.charCodeAt(j) !== j) match = false;
          }
          WeixinJSCore.invokeHandler('binaryProbe', JSON.stringify({
            match: match,
            len: b64.length,
            protoPrefix: btoa(String.fromCharCode(0x08, 0x96, 0x01, 0xE4, 0xBD, 0xA0, 0xFF))
          }), 0);
        })();
        """
        await runtime.boot(wxConfigJSON: "{}", serviceLibJS: serviceJS, subContextLibJS: "")
        await fulfillment(of: [exp], timeout: 3.0)
        runtime.teardown()

        let jsonData = Data(resultBox.get().utf8)
        let obj = try? JSONSerialization.jsonObject(with: jsonData) as? [String: Any]
        XCTAssertEqual(obj?["match"] as? Bool, true)
        let expectedProtoB64 = Data([0x08, 0x96, 0x01, 0xE4, 0xBD, 0xA0, 0xFF]).base64EncodedString()
        XCTAssertEqual(obj?["protoPrefix"] as? String, expectedProtoB64)
    }

    func testServiceRuntimeTextDecoderSupportsViewsAndStreamingUTF8() async {
        let resultBox = LockedBox<String>("")
        let exp = expectation(description: "TextDecoder streaming")
        let runtime = MiniProgramServiceRuntime(
            onInvoke: { ev, paramsJSON, _, _ in
                if ev == "tdProbe" {
                    resultBox.set(paramsJSON)
                    exp.fulfill()
                }
                return nil
            },
            onPublishToView: { _, _, _ in },
            readPackageTextSync: { _ in nil },
            readLibTextSync: { _ in nil }
        )

        let serviceJS = """
        (function() {
          // "你好" = E4 BD A0 E5 A5 BD; test offset view + split mid-character
          var full = new Uint8Array([0x00, 0xFF, 0xE4, 0xBD, 0xA0, 0xE5, 0xA5, 0xBD, 0x21]);
          var sliced = full.subarray(2, 9);
          var td1 = new TextDecoder('utf-8');
          var whole = td1.decode(sliced);

          var td2 = new TextDecoder();
          var part1 = td2.decode(new Uint8Array([0xE4, 0xBD]), { stream: true });
          var part2 = td2.decode(new Uint8Array([0xA0, 0xE5, 0xA5]), { stream: true });
          var part3 = td2.decode(new Uint8Array([0xBD, 0x21]));

          WeixinJSCore.invokeHandler('tdProbe', JSON.stringify({
            whole: whole,
            streamed: part1 + part2 + part3
          }), 0);
        })();
        """
        await runtime.boot(wxConfigJSON: "{}", serviceLibJS: serviceJS, subContextLibJS: "")
        await fulfillment(of: [exp], timeout: 3.0)
        runtime.teardown()

        let obj = try? JSONSerialization.jsonObject(with: Data(resultBox.get().utf8)) as? [String: Any]
        XCTAssertEqual(obj?["whole"] as? String, "你好!")
        XCTAssertEqual(obj?["streamed"] as? String, "你好!")
    }

    func testNetworkManagerDeferredResumeAndNativeBufferDataKey() throws {
        let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("mp_defer_\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: tmp, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmp) }
        let fs = MiniProgramFileSystem(rootDirectory: tmp) { _ in nil }
        let nm = MiniProgramNetworkManager(fileSystem: fs, appId: "wxdefertest", appVersion: 1) { _, _ in }
        let payload = Data([0x08, 0x96, 0x01, 0xFF]).base64EncodedString()
        let res = nm.createRequestTask(params: [
            "url": "https://kimi.moonshot.cn/api/chat",
            "method": "POST",
            "enableChunked": true,
            "__nativeBuffers__": [
                ["key": "other", "base64": "AAAA"],
                ["key": "data", "base64": payload],
            ],
        ], deferResume: true)
        XCTAssertEqual(res["errMsg"] as? String, "createRequestTask:ok")
        let tid = res["requestTaskId"] as? String ?? ""
        XCTAssertFalse(tid.isEmpty)
        nm.resumeRequestTask(taskId: tid)
        _ = nm.operateRequestTask(params: ["requestTaskId": tid, "operationType": "abort"])
        nm.cancelAll()
    }
}

private final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T
    init(_ value: T) { self.value = value }
    func set(_ v: T) { lock.lock(); value = v; lock.unlock() }
    func get() -> T { lock.lock(); defer { lock.unlock() }; return value }
}
