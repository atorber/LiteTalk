import XCTest
@testable import ChatCore

final class MiniProgramRunnerCoreTests: XCTestCase {
    @MainActor
    func testMiniProgramForegroundBindsAtLaunchAndWaitsForRealReattachment() async {
        final class Link {}
        final class Package {}
        let bindings = MiniProgramSessionBindings<Link, Package>()
        let old = Link(), fresh = Link(), package = Package()
        func status(_ link: Link?, _ active: Bool = true) -> MiniProgramForegroundStatus {
            bindings.status("page", account: "owner", owner: link, active: active)
        }
        XCTAssertFalse(bindings.register("page", account: "owner", owner: old))
        bindings.foreground(old)
        XCTAssertTrue(bindings.register("page", account: "owner", owner: old))
        XCTAssertEqual(status(old), .ready)
        XCTAssertEqual(status(old, false), .waiting)
        bindings.foreground(nil)
        XCTAssertEqual(status(old), .waiting)
        bindings.foreground(old)
        XCTAssertEqual(status(old), .ready)
        bindings.foreground(fresh)
        XCTAssertEqual(status(fresh), .ended, "A new live connection alone cannot take an old session")
        bindings.foreground(nil)
        await bindings.suspend(old) { id in
            XCTAssertEqual(id, "page")
            return package
        }
        XCTAssertEqual(status(nil), .waiting)
        bindings.foreground(fresh)
        XCTAssertEqual(status(fresh), .waiting)
        XCTAssertTrue(bindings.beginRestore("page", package: package, owner: fresh))
        XCTAssertFalse(bindings.beginRestore("page", package: package, owner: fresh))
        XCTAssertFalse(bindings.finish("page", package: Package(), owner: fresh, result: .attached))
        XCTAssertFalse(bindings.finish("page", package: package, owner: old, result: .attached))
        XCTAssertTrue(bindings.finish("page", package: package, owner: fresh, result: .interrupted))
        XCTAssertEqual(status(fresh), .retryable)
        XCTAssertTrue(bindings.beginRestore("page", package: package, owner: fresh))
        XCTAssertEqual(status(fresh), .waiting)
        XCTAssertTrue(bindings.finish("page", package: package, owner: fresh, result: .attached))
        XCTAssertEqual(status(fresh), .ready)
        XCTAssertEqual(bindings.status("page", account: "other", owner: fresh, active: true), .ended)
        XCTAssertFalse(bindings.finish("page", package: package, owner: old, result: .attached))
        XCTAssertTrue(bindings.remove("page") === fresh)
        XCTAssertEqual(status(fresh), .ended)
    }

    @MainActor
    func testMiniProgramForegroundCloseAndLogoutBeatDelayedRestoration() async {
        final class Link {}
        final class Package {}
        let bindings = MiniProgramSessionBindings<Link, Package>()
        let old = Link(), current = Link(), saved = Package()
        bindings.foreground(old)
        for id in ["parent", "child", "denied", "missing"] {
            XCTAssertTrue(bindings.register(id, account: "a", owner: old))
        }
        bindings.foreground(nil)
        await bindings.suspend(old) { id in
            if id == "child" { _ = bindings.remove(id) }
            return id == "missing" ? nil : saved
        }
        XCTAssertEqual(Set(bindings.suspended.keys), ["parent", "denied"])
        bindings.foreground(current)
        XCTAssertTrue(bindings.beginRestore("denied", package: saved, owner: current))
        XCTAssertTrue(bindings.beginRestore("parent", package: saved, owner: current))
        XCTAssertTrue(bindings.finish("denied", package: saved, owner: current, result: .rejected))
        XCTAssertEqual(bindings.status("denied", account: "a", owner: current, active: true), .ended)
        bindings.invalidate()
        XCTAssertFalse(bindings.finish("parent", package: saved, owner: current, result: .attached))
        XCTAssertEqual(bindings.status("parent", account: "a", owner: current, active: true), .ended)
    }

    @MainActor
    func testMiniProgramForegroundSecondRetirementOwnsOnlyCommittedMove() async throws {
        final class Link {}
        final class Package {}
        let bindings = MiniProgramSessionBindings<Link, Package>()
        let first = Link(), second = Link(), third = Link()
        let before = Package(), after = Package(), busy = Package(), closed = Package()
        bindings.foreground(first)
        for id in ["committed", "busy", "closed"] {
            XCTAssertTrue(bindings.register(id, account: "a", owner: first))
        }
        bindings.foreground(nil)
        await bindings.suspend(first) { id in id == "committed" ? before : id == "busy" ? busy : closed }
        bindings.foreground(second)
        for (id, package) in bindings.suspended {
            XCTAssertTrue(bindings.beginRestore(id, package: package, owner: second))
        }
        bindings.foreground(nil)
        await bindings.suspend(second) { id in
            if id == "closed" { _ = bindings.remove(id); return Package() }
            return id == "committed" ? after : nil
        }
        bindings.foreground(third)
        XCTAssertNil(bindings.suspended["closed"])
        XCTAssertTrue(bindings.suspended["committed"] === after)
        XCTAssertFalse(bindings.finish("committed", package: before, owner: second, result: .attached))
        XCTAssertTrue(bindings.beginRestore("committed", package: after, owner: third))
        XCTAssertTrue(bindings.finish("committed", package: after, owner: third, result: .attached))
        XCTAssertEqual(bindings.status("committed", account: "a", owner: third, active: true), .ready)
        XCTAssertFalse(bindings.beginRestore("busy", package: busy, owner: third))
        XCTAssertTrue(bindings.finish("busy", package: busy, owner: second, result: .interrupted))
        XCTAssertEqual(bindings.status("busy", account: "a", owner: third, active: true), .retryable)
        XCTAssertTrue(bindings.beginRestore("busy", package: busy, owner: third))
        XCTAssertTrue(bindings.finish("busy", package: busy, owner: third, result: .attached))
        XCTAssertEqual(bindings.status("busy", account: "a", owner: third, active: true), .ready)
        XCTAssertEqual(bindings.status("busy", account: "b", owner: third, active: true), .ended)
    }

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
        XCTAssertTrue(html.contains("post('firstPaint'"))
        XCTAssertTrue(html.contains("childElementCount"))
        XCTAssertFalse(html.contains("innerHTML = launchInfo"))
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

    #if os(macOS)
    static func libraryResource(_ name: String) throws -> Data {
        let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("rust/crates/wechat-ext-miniprogram/assets/publiclib")
        guard name == (name as NSString).lastPathComponent, name != ".", name != ".." else {
            throw CocoaError(.fileReadInvalidFileName)
        }
        let file = root.appendingPathComponent(name)
        if !name.hasSuffix(".js") { return try Data(contentsOf: file) }
        let decoder = Process()
        decoder.executableURL = URL(fileURLWithPath: "/usr/bin/gzip")
        decoder.arguments = ["-dc", file.appendingPathExtension("gz").path]
        let pipe = Pipe()
        decoder.standardOutput = pipe
        try decoder.run()
        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        decoder.waitUntilExit()
        guard decoder.terminationStatus == 0, !data.isEmpty else { throw CocoaError(.fileReadCorruptFile) }
        return data
    }

    func testServiceRuntimeBootsOfficialPublicLib() async throws {
        let svcJS = String(decoding: try Self.libraryResource("WAServiceMainContext.js"), as: UTF8.self)
        let subJS = String(decoding: try Self.libraryResource("WASubContext.js"), as: UTF8.self)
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
        let ready = await svc.boot(wxConfigJSON: cfgJSON, serviceLibJS: svcJS, subContextLibJS: subJS)
        XCTAssertTrue(ready)
        svc.subscribeHandler(event: "onSubPackageReady", paramsJSON: #"{"moduleName":"__APP__","separatedPlugins":[]}"#, webviewId: 0)
        await fulfillment(of: [exp], timeout: 5.0)
        svc.teardown()
    }

    @MainActor
    func testDualRuntimeOfficialLibraryRouteFailureAndUpdate() async throws {
        let launch = MiniProgramLaunchInfo(appId: "wx_unit", accountUsername: "unit_" + UUID().uuidString)
        let session = MiniProgramSessionHandle(sessionId: "offline_contract", bootUrl: "wxapp://wx_unit/page-frame.html",
            launchInfo: launch, metadata: MiniProgramMetadata(appId: launch.appId, appVersion: 1),
            appConfig: .init(entryPagePath: "pages/index/index.html", pages: ["pages/index/index", "pages/detail/index","pages/ok/index"]))
        let state = MiniProgramRuntimeState(launch: launch)
        state.session = session
        let loader: MiniProgramAssetLoader = { _, path in
            if path.hasPrefix("/__publiclib__/") {
                let data = try Self.libraryResource(String(path.dropFirst("/__publiclib__/".count)))
                return .init(mime: "application/javascript", bodyBase64: data.base64EncodedString())
            }
            let text: String
            switch path {
            case "/__dual__/wx_config.json":
                text = #"{"appId":"wx_unit","SDKVersion":"3.17.5","isIsolateContext":true,"isLazyLoad":false,"platform":"ios","preload":false,"debug":false,"host":{"env":"WeChat","version":402670880},"accountInfo":{"appId":"wx_unit","nickname":"Unit"},"appLaunchInfo":{"path":"pages/index/index","query":{},"scene":1001},"expt":{},"pages":["pages/index/index","pages/detail/index","pages/ok/index"],"subPackages":[{"root":"extra/","pages":["item"]},{"root":"feed/","name":"news","pages":["item"]}],"page":{"pages/index/index.html":{},"pages/detail/index.html":{},"pages/ok/index.html":{}},"global":{"window":{}}}"#
            case "/app-service.js", "app-service.js":
                text = """
                App({onHide:function(){wx.setStorageSync("hidden","yes")},
                  onShow:function(){if(wx.getStorageSync("hidden")==="yes") wx.setStorageSync("foreground","yes")},
                  onLaunch:function() {
                  wx.openSetting({withSubscriptions:true,success:function(r){
                    wx.setStorageSync("settings_result",r.authSetting["scope.userInfo"] ? "yes" : "no");
                    var items = (r.subscriptionsSetting || {}).itemSettings || {};
                    wx.setStorageSync("sub_settings",items.notice==="acceptWithAudio" && items.blocked==="ban" &&
                      items.SYS_MSG_TYPE_INTERACTIVE==="reject" ? "converted" : "bad");
                    wx.getSetting({withSubscriptions:true,success:function(s){
                      wx.setStorageSync("get_settings",s.authSetting["scope.camera"]===false &&
                        s.authSetting["scope.userInfo"]===true && s.subscriptionsSetting.mainSwitch ? "merged" : "bad")
                    },fail:function(){wx.setStorageSync("get_settings","fail")}});
                    wx.hideShareMenu({success:function(){wx.setStorageSync("menu","hidden")},
                                      fail:function(e){wx.setStorageSync("menu",e.errMsg)}});
                    wx.authorize({scope:"scope.werun",success:function(){wx.setStorageSync("auth","granted")},
                                 fail:function(e){wx.setStorageSync("auth",e.errMsg)}});
                    wx.request({url:"https://not-allowed.invalid/",success:function(){wx.setStorageSync("net","unexpected")},
                                fail:function(e){wx.setStorageSync("net",e.errMsg.indexOf("domain")>=0?"blocked":e.errMsg)}});
                    var loaded=0;
                    try {
                      define("loader.js",function(require,module,exports) {
                        module.exports=function(){return require.async("./feed/thing.js")};
                      });
                      var load=require("loader.js");
                      function preload(){
                        load().then(function(val){wx.setStorageSync("package_result",val==="feed" ? String(++loaded) : "bad")},
                                    function(e){wx.setStorageSync("package_result",e.errMsg||e.message||"failed")})
                      }
                      preload();preload();
                    } catch(e) {wx.setStorageSync("package_result",e.message||"unsupported")}
                    wx.requestSubscribeMessage({tmplIds:["fixture_tpl"],success:function(s){
                      wx.setStorageSync("subscription",s.fixture_tpl)
                    },fail:function(){wx.setStorageSync("subscription",/TAP/.test(arguments[0].errMsg)?"gesture_required":"fail")}});
                  }});
                  var m=wx.getUpdateManager();
                  m.onCheckForUpdate(function(r){wx.setStorageSync("version_result",r.hasUpdate?"new":"old")});
                  m.onUpdateReady(function(){wx.setStorageSync("ready_result","ready");m.applyUpdate()});
                }});
                """
            case "/visible.js":
                text = #"var t=document.createElement("div"); t.innerText="offline fixture";document.body.append(t);"#
            case "/feed/app-service.js", "feed/app-service.js":
                text = #"define("feed/thing.js",function(require,module,exports){module.exports="feed"}); wx.setStorageSync("feed_service",String(Number(wx.getStorageSync("feed_service")||0)+1))"#
            case "/broken.js": text = #"throw new Error("fixture failure")"#
            default:
                guard path.hasPrefix("/__dual__/page_scripts.json?") else { return nil }
                text = path.contains("detail") ? #"{"scripts":["/broken.js"]}"# : #"{"scripts":["/visible.js"]}"#
            }
            return .init(mime: "application/javascript", bodyBase64: Data(text.utf8).base64EncodedString())
        }
        let checked = expectation(description: "single update check")
        checked.assertForOverFulfill = true
        let packageLoad = expectation(description: "one native load for duplicate preload and subsequent navigation")
        packageLoad.assertForOverFulfill = true
        let authorized = expectation(description: "one normalized scope sent to the bridge")
        authorized.assertForOverFulfill = true
        let applied = expectation(description: "single apply from updateApp")
        applied.assertForOverFulfill = true
        let bridge: MiniProgramBridgeHandler = { _, method, raw in
            switch method {
            case "getSetting": return .init(ok: true, resultJSON: #"{"errMsg":"getSetting:ok","authSetting":{"scope.userInfo":true}}"#)
            case "loadSubPackage":
                let body = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
                if body?["moduleName"] as? String == "/feed/" {
                    packageLoad.fulfill()
                    try? await Task.sleep(for:.milliseconds(20))
                    return .init(ok:true,resultJSON:#"{"errMsg":"loadSubPackage:ok","moduleName":"/feed/","root":"feed","serviceScripts":["/feed/app-service.js"],"pageConfigs":{"feed/item.html":{"window":{"navigationBarTitleText":"Feed"}}}}"#)
                }
                return .init(ok: false, resultJSON: #"{"errMsg":"loadSubPackage:fail unavailable"}"#)
            case "authorize":
                let body = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
                XCTAssertEqual(body?["scope"] as? String, "scope.werun")
                authorized.fulfill()
                return .init(ok: true, resultJSON: #"{"errMsg":"authorize:ok"}"#)
            case "operateWXData":
                let params = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]
                let envelope = (params?["data"] as? [String: Any]) ?? (params?["data"] as? String).flatMap {
                    try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any]
                }
                if envelope?["api_name"] as? String == "webapi_getuserallappauth" {
                    return .init(ok: true, resultJSON: #"{"errMsg":"operateWXData:ok","data":"{\"err_code\":0,\"data\":{\"auth_item\":[{\"scope\":\"scope.userInfo\",\"state\":1},{\"scope\":\"scope.camera\",\"state\":1}],\"sub_msg_switch\":1,\"sub_msg_list\":[{\"template_id\":\"notice\",\"setting_status\":1,\"is_accept_with_audio\":1},{\"template_id\":\"blocked\",\"ban_flag\":1},{\"sys_msg_type\":1,\"setting_status\":0}]}}"}"#)
                }
                XCTAssertNotEqual(envelope?["api_name"] as? String, "webapi_subscribe_msg",
                                  "no RPC is allowed without a user tap")
                return .init(ok: false, resultJSON: #"{"errMsg":"operateWXData:fail offline fixture"}"#)
            case "checkUpdate":
                checked.fulfill()
                return .init(ok: true, resultJSON: #"{"errMsg":"checkUpdate:ok","hasUpdate":true,"version":2}"#)
            default: return .init(ok: false, resultJSON: #"{"errMsg":"\#(method):fail offline fixture"}"#)
            }
        }
        let coord = MiniProgramDualRuntimeCoordinator(session: session, state: state, assetLoader: loader,
            bridgeHandler: bridge, onClose: {}, onApplyUpdate: { applied.fulfill() })
        let root = MiniProgramKVStore.accountRootDirectory(accountUsername: launch.accountUsername)
        let win = NSWindow(contentRect: NSRect(x: -2000, y: -2000, width: 390, height: 844),
                           styleMask: [.borderless], backing: .buffered, defer: false)
        win.isReleasedWhenClosed = false
        defer { coord.teardown(); win.close(); try? FileManager.default.removeItem(at: root) }
        await coord.launch()
        let page = try XCTUnwrap(coord.currentPage, state.errorMessage ?? "missing initial page")
        win.contentView?.addSubview(page.webView)
        let appliedPolicy = try await page.webView.evaluateJavaScript(
            #"document.querySelector('meta[http-equiv="Content-Security-Policy"]')?.content || ''"#) as? String
        // This fixture is a release session. The WebKit display rule may broaden
        // images only; it must never grant the page or bridge remote API access.
        let display = MiniProgramNetworkPolicy(displaying: session)
        XCTAssertEqual(appliedPolicy, display.pageContentPolicy)
        let rendered = try XCTUnwrap(appliedPolicy).components(separatedBy: "; ")
        let ordinary = MiniProgramNetworkPolicy(session.metadata).pageContentPolicy.components(separatedBy: "; ")
        XCTAssertEqual(rendered.filter { !$0.hasPrefix("img-src ") }, ordinary.filter { !$0.hasPrefix("img-src ") })
        XCTAssertEqual(rendered.filter { $0.hasPrefix("img-src ") }, ["img-src wxapp: wxfile: data: blob: https:"])
        let unregistered = try XCTUnwrap(URL(string: "https://not-allowed.invalid/"))
        for kind: MiniProgramNetworkPolicy.Kind in [.request, .upload, .download] {
            XCTAssertFalse(display.allows(unregistered, for: kind))
        }
        // A data URL is a valid image source, but never executable page code.
        // This exercises the actual WebKit policy without opening a connection.
        let checkPolicy = """
            return await new Promise(resolve=>{
              const s = document.createElement("script");
              s.onerror=()=>{s.remove(); resolve(!window.offlineExternalScript)};
              s.onload=()=>{s.remove(); resolve(false)};
              s.src="data:text/javascript,window.offlineExternalScript%3Dtrue";
              document.head.appendChild(s);
              setTimeout(()=>resolve(false),1000);
            })
            """
        let blocked: Bool = await withCheckedContinuation { waiter in
            page.webView.callAsyncJavaScript(checkPolicy, arguments:[:], in:nil, in:.page) { result in
                if case .success(let value) = result {
                    waiter.resume(returning:(value as? NSNumber)?.boolValue == true)
                } else { waiter.resume(returning:false) }
            }
        }
        XCTAssertTrue(blocked)
        for _ in 0..<100 where !state.showPermissionsSheet || state.permissionsLoading {
            try await Task.sleep(for: .milliseconds(35))
        }
        XCTAssertTrue(state.showPermissionsSheet, "\(state.diagnosticLogs.suffix(3))")
        XCTAssertEqual(state.subscriptionSnapshot?.items.count,3)
        state.localScopeOverrides["scope.camera"] = false
        coord.permissions.closeSettings()
        XCTAssertNil(state.subscriptionSnapshot)
        // Automatic subscriptions must be rejected by the real JS gesture
        // gate. The host tests cover a reviewed choice and its server receipt.
        await fulfillment(of: [checked, authorized, packageLoad], timeout: 5)
        for _ in 0..<60 where state.modalAlert == nil { try await Task.sleep(for: .milliseconds(35)) }
        if let modal = state.modalAlert {
            XCTAssertFalse(modal.showCancel)
            state.modalAlert = nil
            coord.resolveModal(callbackId: modal.callbackId, confirm: true, content: nil)
        }
        await fulfillment(of: [applied], timeout: 2)
        XCTAssertNil(state.hostConsent)
        for _ in 0..<60 {
            let value = coord.handleSyncJSAPI(event: "getStorage", params: ["key":"ready_result"])
            if value?["data"] as? String == "ready", state.webContentReady,
               coord.handleSyncJSAPI(event: "getStorage", params: ["key":"subscription"])?["data"] != nil { break }
            try await Task.sleep(for: .milliseconds(50))
        }
        for (key, expected) in [("settings_result","yes"), ("version_result","new"), ("ready_result","ready"),
                                ("get_settings","merged"), ("subscription","gesture_required"), ("sub_settings","converted"),
                                ("auth","granted"), ("net","blocked"), ("menu","hidden"), ("package_result","2")] {
            let value = coord.handleSyncJSAPI(event: "getStorage", params: ["key":key])
            XCTAssertEqual(value?["data"] as? String, expected, "\(key): \(state.diagnosticLogs.suffix(3))")
        }
        XCTAssertTrue(state.webContentReady)
        XCTAssertFalse(state.menu.conversation)
        XCTAssertFalse(state.menu.timeline)
        XCTAssertFalse(state.diagnosticLogs.contains { $0.contains("reduce is not a function") })
        let badScript = await coord.redirectTo(url: "pages/detail/index")
        let missing = await coord.navigateTo(url: "/missing")
        let missingModule = await coord.navigateTo(url: "/extra/item")
        XCTAssertFalse(badScript)
        XCTAssertFalse(missing)
        XCTAssertFalse(missingModule)
        XCTAssertTrue(coord.currentPage === page)
        XCTAssertEqual(state.pageDepth, 1)
        XCTAssertFalse(coord.navigateBack())
        let pushed = await coord.navigateTo(url: "pages/ok/index?k=a=b")
        XCTAssertTrue(pushed)
        XCTAssertEqual(state.pageDepth, 2)
        XCTAssertTrue(state.menu.conversation)
        XCTAssertTrue(coord.navigateBack())
        XCTAssertTrue(coord.currentPage === page)
        XCTAssertFalse(state.menu.conversation)
        XCTAssertEqual(state.pageDepth, 1)
        let news = await coord.navigateTo(url: "feed/item")
        XCTAssertTrue(news)
        XCTAssertEqual(state.navigationTitle,"Feed")
        XCTAssertTrue(coord.navigateBack())
        XCTAssertTrue(coord.currentPage === page)
        XCTAssertEqual(coord.handleSyncJSAPI(event:"getStorage",params:["key":"feed_service"])?["data"] as? String,"1")
        coord.notifyAppBackground()
        coord.notifyAppForeground()
        for key in ["hidden","foreground"] {
            for _ in 0..<40 {
                if coord.handleSyncJSAPI(event: "getStorage", params: ["key":key])?["data"] as? String == "yes" { break }
                try await Task.sleep(for: .milliseconds(35))
            }
            XCTAssertEqual(coord.handleSyncJSAPI(event: "getStorage", params: ["key":key])?["data"] as? String, "yes", key)
        }
    }

    private struct UnpackedFixture: Sendable {
        let dir: URL
        var appID: String { dir.lastPathComponent }

        static func find(in root: URL) throws -> [Self] {
            let dirs = try FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil,
                                                                    options: .skipsHiddenFiles)
            return dirs.sorted { $0.lastPathComponent < $1.lastPathComponent }.compactMap { dir in
                guard dir.lastPathComponent.range(of: #"^wx[0-9a-f]{16}$"#, options: .regularExpression) != nil,
                      let flags = try? dir.resourceValues(forKeys: [.isDirectoryKey, .isSymbolicLinkKey]),
                      flags.isDirectory == true, flags.isSymbolicLink == false else { return nil }
                let candidate = Self(dir: dir)
                return candidate.file("app-config.json") == nil ? nil : candidate
            }
        }

        /// An unpacked app must not cause the test loader to read adjacent
        /// files, including through symlinks below an otherwise permitted root.
        func file(_ path: String, folder: Bool = false) -> URL? {
            guard !path.isEmpty, path.utf8.count <= 2048, !path.contains("\0"), !path.contains("\\"),
                  !path.contains(":") else { return nil }
            let parts = path.split(separator: "/")
            guard !parts.isEmpty, parts.count <= 64 else { return nil }
            var url = dir
            for part in parts {
                guard part != "..", part != "." else { return nil }
                url.appendPathComponent(String(part))
                guard (try? url.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink) == false else { return nil }
            }
            if folder {
                return (try? url.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true ? url : nil
            }
            guard let flags = try? url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey]),
                  flags.isRegularFile == true, let length = flags.fileSize, length <= 100 * 1024 * 1024 else { return nil }
            return url
        }

        func children(_ parent: String) -> [String] {
            guard let base = parent == "/" ? dir : file(parent, folder: true) else { return [] }
            return ((try? FileManager.default.contentsOfDirectory(atPath: base.path)) ?? []).sorted()
        }

        func nonempty(_ name: String) -> Bool {
            guard let url = file(name), let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize else {
                return false
            }
            return size > 0
        }
    }

    @MainActor
    func testUnpackedFixtureDiscoveryIsolationAndMixedRendererOffline() async throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let dir = root.appendingPathComponent("wx0011223344556677", isDirectory: true)
        try manager.createDirectory(at: dir.appendingPathComponent("pages/entry"), withIntermediateDirectories: true)
        defer { try? manager.removeItem(at: root) }
        let files = [
            "app-config.json": """
                {"entryPagePath":"pages/entry/main.html","renderer":"skyline","pages":["pages/entry/main"],
                 "page":{"pages/entry/main.html":{}},"global":{"window":{}}}
                """,
            "app-service.js": """
                App({});
                __wxRoute="pages/entry/main";__wxRouteBegin=true;
                Page({data:{message:"Fixture page is using an actual component rather than a mock success document."}});
                """,
            "webview.app.js": "window.fixtureParts = ['app'];",
            "chunk_example.webview.js": "window.fixtureParts.push('chunk');",
            "pages/entry/main.html": "<html><body></body></html>",
            "pages/entry/main.webview.js": """
                if (window.fixtureParts.join() === 'app,chunk') {
                  window.__wxAppCode__["pages/entry/main.wxml"] = function(env){
                    return {tag:"wx-page",attr:{},children:[{tag:"wx-view",attr:{class:"offline"},
                            children:[String(env.message?.__value__??env.message)]}]}
                  };
                  window.__wxAppCode__["pages/entry/main.wxss"] = function(){};
                }
                """
        ]
        for (path, data) in files { try Data(data.utf8).write(to: dir.appendingPathComponent(path)) }
        try manager.createSymbolicLink(at: root.appendingPathComponent("wx1122334455667788"), withDestinationURL: dir)
        try manager.createSymbolicLink(at: dir.appendingPathComponent("alias"), withDestinationURL: dir)
        let found = try UnpackedFixture.find(in: root)
        XCTAssertEqual(found.map(\.appID), ["wx0011223344556677"])
        let fixture = try XCTUnwrap(found.first)
        XCTAssertNil(fixture.file("alias/app-config.json"))
        XCTAssertNil(fixture.file("../wx0011223344556677/app-config.json"))
        XCTAssertNil(fixture.file("file:///untouched.txt"))
        try await runUnpackedFixtures(at: root)
    }

    @MainActor
    func testDualRuntimeCoordinatorE2EOnRealCommercialMiniPrograms() async throws {
        // External commercial fixtures are opt-in. Each child is named by its app id.
        guard let root = ProcessInfo.processInfo.environment["MINIPROGRAM_FIXTURE_ROOT"], !root.isEmpty else {
            throw XCTSkip("Set MINIPROGRAM_FIXTURE_ROOT to an authorized unpacked fixture directory")
        }
        try await runUnpackedFixtures(at: URL(fileURLWithPath: root, isDirectory: true))
    }

    @MainActor
    private func runUnpackedFixtures(at root: URL) async throws {
        let catalogue = [
            ("Mutong", "wx3cfb04cf8eac2c37"), ("Luckin", "wx21c7506e98a2fe75"),
            ("Meituan", "wx2c348cf579069f99"), ("TencentAnimation", "wxcfa496c3eca687e7"),
            ("ClassicPageFrame", "wxc3615ba7c5ae2ea2"), ("TencentMeeting", "wx33fd6cdc62520063"),
            ("FakeCouple", "wx82c71dba14b15acc")
        ]
        let apps = try UnpackedFixture.find(in: root).map { fixture in
            let name = catalogue.first { $0.1 == fixture.appID }?.0 ?? fixture.appID
            return (name: name, appId: fixture.appID, fixture: fixture)
        }
        XCTAssertFalse(apps.isEmpty, "Expected an authorized wx<AppID>/app-config.json below the fixture root")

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

        func makeAssetLoader(fixture: UnpackedFixture, appId: String, appConfigObj: [String: Any]) -> MiniProgramAssetLoader {
            return { _, path in
                let parts = path.split(separator: "?", maxSplits: 1)
                guard let first = parts.first else { return nil }
                let clean = String(first)
                let queryStr = parts.count > 1 ? String(parts[1]) : ""
                if clean.hasPrefix("/__publiclib__/") {
                    let name = String(clean.dropFirst("/__publiclib__/".count))
                    let data = try Self.libraryResource(name)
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
                    let common = fixture.nonempty("common.app.js")
                    cfg["isLazyLoad"] = (common && fixture.nonempty("appservice.app.js")) ||
                        (!fixture.nonempty("app-service.js") && (appConfigObj["lazyCodeLoading"] as? String == "requiredComponents"
                            || (common && fixture.nonempty("webview.app.js"))))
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

                    var scripts: [String] = []
                    func push(_ name: String) { if !scripts.contains(name) { scripts.append(name) } }
                    func inline(_ name: String) -> Bool {
                        guard let file = fixture.file(name), let html = try? String(contentsOf: file, encoding: .utf8)
                        else { return false }
                        return !extractHtmlScripts(html).isEmpty
                    }

                    // Mirror collect_dual_page_scripts: decide per package, not
                    // from the presence of common.app.js at the top level.
                    var lazy = false
                    for p in pkgRoots {
                        let style = p + "app-wxss.js", html = p + "page-frame.html"
                        let common = p + "common.app.js", view = p + "webview.app.js"
                        let frame = [p + "page-frame.js", p + "pageframe.js"].first(where: fixture.nonempty)
                        let split = fixture.nonempty(view), shared = fixture.nonempty(common)
                        if !split || !shared {
                            if let frame { push(frame) }
                            else if inline(html) { push("/__dual__/html_script" + html) }
                        } else if !fixture.nonempty(style), inline(html) { push("/__dual__/html_script" + html) }
                        if fixture.nonempty(style) { push(style) }
                        if split && (shared || frame == nil) {
                            if shared { push(common); lazy = true }
                            push(view)
                            if !shared {
                                for name in fixture.children(p) where name.hasPrefix("chunk_") &&
                                    name.hasSuffix(".webview.js") && fixture.nonempty(p + name) { push(p + name) }
                            }
                        }
                    }
                    let html = "/\(route).html", view = "/\(route).webview.js"
                    if inline(html) { push("/__dual__/html_script" + html) }
                    else if fixture.nonempty(view) { push(view) }
                    for provider in fixture.children("/__plugins__") {
                        let prefix = "/__plugins__/\(provider)/"
                        let names = ["app-wxss.js", "page-frame.js", "pageframe.js"].map { prefix + $0 }
                            .filter(fixture.nonempty)
                        for name in names { push(name) }
                        if names.isEmpty {
                            if inline(prefix + "page-frame.html") { push("/__dual__/html_script" + prefix + "page-frame.html") }
                            else if fixture.nonempty(prefix + "webview.app.js") { push(prefix + "webview.app.js") }
                        }
                    }
                    let base = matchedRoot.map { "/\($0)/" } ?? ""
                    let renderer = MiniProgramWebRenderer(route: route, root: base, requested: nil, config: appConfigObj)
                    let plan: [String: Any] = [
                        "subpackageRoot": base, "route": route, "isLazy": lazy,
                        "requestedRenderer": renderer.skyline ? "skyline" : "webview", "scripts": scripts
                    ]
                    let data = try JSONSerialization.data(withJSONObject: plan)
                    return MiniProgramAssetPayload(mime: "application/json", bodyBase64: data.base64EncodedString())
                }
                if clean.hasPrefix("/__dual__/html_script/") {
                    let relPath = String(clean.dropFirst("/__dual__/html_script/".count))
                    if let full = fixture.file(relPath), let raw = try? Data(contentsOf: full),
                       let html = String(data: raw, encoding: .utf8) {
                        let js = extractHtmlScripts(html)
                        return MiniProgramAssetPayload(mime: "application/javascript", bodyBase64: Data(js.utf8).base64EncodedString())
                    }
                    return MiniProgramAssetPayload(mime: "application/javascript", bodyBase64: "")
                }
                let rel = clean.hasPrefix("/") ? String(clean.dropFirst()) : clean
                if let full = fixture.file(rel), let data = try? Data(contentsOf: full) {
                    let mime = clean.hasSuffix(".js") ? "application/javascript" : (clean.hasSuffix(".json") ? "application/json" : "application/octet-stream")
                    return MiniProgramAssetPayload(mime: mime, bodyBase64: data.base64EncodedString())
                }
                throw NSError(domain: "TestAsset", code: 404, userInfo: [NSLocalizedDescriptionKey: "Not found: \(clean)"])
            }
        }

        for entry in apps {
            let cfgData = try Data(contentsOf: XCTUnwrap(entry.fixture.file("app-config.json")))
            let cfgObj = try XCTUnwrap(try JSONSerialization.jsonObject(with: cfgData) as? [String: Any])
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
                accountUsername: "offline_fixture_" + UUID().uuidString
            )
            let storageRoot = MiniProgramKVStore.accountRootDirectory(accountUsername: launch.accountUsername)
            defer { try? FileManager.default.removeItem(at: storageRoot) }
            let session = MiniProgramSessionHandle(
                sessionId: "e2e_\(entry.appId)",
                bootUrl: "wxapp://\(entry.appId)/page-frame.html",
                launchInfo: launch,
                metadata: MiniProgramMetadata(appId: entry.appId, nickname: entry.name),
                appConfig: appConfig
            )
            let state = MiniProgramRuntimeState(launch: launch)
            let loader = makeAssetLoader(fixture: entry.fixture, appId: entry.appId, appConfigObj: cfgObj)
            let bridge: MiniProgramBridgeHandler = { _, method, _ in
                // No live session or blanket :ok for unimplemented business APIs.
                if method == "getSetting" {
                    return MiniProgramBridgeResult(ok: true, resultJSON: #"{"errMsg":"getSetting:ok","authSetting":{}}"#)
                }
                return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"\#(method):fail offline fixture"}"#)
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
            defer { coord.teardown(); win.close() }
            await coord.launch()

            guard let initialWV = coord.currentPage?.webView else {
                XCTFail("[\(entry.name)] missing currentPage, error: \(state.errorMessage ?? "nil"), logs: \(state.diagnosticLogs)")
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

                let kvDir = MiniProgramKVStore.defaultRootDirectory(accountUsername: launch.accountUsername, appId: entry.appId)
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
        var meta = MiniProgramMetadata(appId: "wxdefertest")
        meta.requestDomains = ["https://test.invalid"]
        let nm = MiniProgramNetworkManager(fileSystem: fs, appId: "wxdefertest", appVersion: 1, metadata: meta) { _, _ in }
        let payload = Data([0x08, 0x96, 0x01, 0xFF]).base64EncodedString()
        let res = nm.createRequestTask(params: [
            "url": "https://test.invalid/api/chat",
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
        // This test must stay offline; cancel while suspended.
        _ = nm.operateRequestTask(params: ["requestTaskId": tid, "operationType": "abort"])
        nm.cancelAll()
    }

    @MainActor
    func testLaunchProgressDecodingAndDiagnosticLogFormatting() throws {
        let json = """
        {"stage":"downloading","message":"正在下载小程序主包…","fraction":0.5,"downloadedBytes":2048,"totalBytes":4096,"packageLabel":"__APP__(pt=13)","logs":["[+10ms] [init] app_id=wxde8ac0a21135c07d"]}
        """
        let progress = try JSONDecoder().decode(MiniProgramLaunchProgress.self, from: Data(json.utf8))
        XCTAssertEqual(progress.stage, "downloading")
        XCTAssertEqual(progress.fraction, 0.5)
        XCTAssertEqual(progress.downloadedBytes, 2048)
        XCTAssertEqual(progress.totalBytes, 4096)
        XCTAssertEqual(progress.packageLabel, "__APP__(pt=13)")
        XCTAssertEqual(progress.logs, ["[+10ms] [init] app_id=wxde8ac0a21135c07d"])

        let launch = MiniProgramLaunchInfo(appId: "wxde8ac0a21135c07d", title: "美团")
        let state = MiniProgramRuntimeState(launch: launch)
        state.launchProgress = progress
        state.launchLogs = progress.logs
        let formatted = state.formattedDiagnosticLog(launch: launch, error: "测试错误")
        XCTAssertTrue(formatted.contains("wxde8ac0a21135c07d"))
        XCTAssertTrue(formatted.contains("__APP__(pt=13)"))
        XCTAssertTrue(formatted.contains("50%"))
        XCTAssertTrue(formatted.contains("测试错误"))
        XCTAssertTrue(formatted.contains("[+10ms] [init] app_id=wxde8ac0a21135c07d"))
    }

    func testServiceRuntimeDeallocatesJSVirtualMachineOnTeardown() async throws {
        final class Canary: @unchecked Sendable {}
        weak var weakRuntime: MiniProgramServiceRuntime?
        weak var weakCanary: Canary?

        do {
            let canary = Canary()
            weakCanary = canary
            let runtime = MiniProgramServiceRuntime(
                onInvoke: { _, _, _, _ in nil },
                onPublishToView: { _, _, _ in },
                readPackageTextSync: { path in
                    if path == "/sub.js" { return "globalThis.__subLoaded = true;" }
                    return nil
                },
                readLibTextSync: { _ in nil },
                readPackageDataSync: { [canary] _ in
                    _ = canary
                    return nil
                }
            )
            weakRuntime = runtime

            let booted = await runtime.boot(
                wxConfigJSON: #"{"appId":"wx_leak_test"}"#,
                serviceLibJS: """
                globalThis.WeixinJSBridge = {
                  subscribeHandler: function() {},
                  invokeCallbackHandler: function() {}
                };
                (function() {
                  const bridge = globalThis.WeixinJSContext;
                  delete globalThis.WeixinJSContext;
                  const cid = bridge.alloc("appContext");
                  const emptyId = bridge.allocEmpty("emptyContext");
                  if (cid <= 1 || emptyId <= 1) { throw new Error("subContext alloc failed"); }
                  if (bridge.evaluateScriptFile(cid, "/sub.js") !== 1) { throw new Error("eval failed"); }
                  bridge.destroy(emptyId);
                })();
                """,
                subContextLibJS: "globalThis.__subLibReady = true;"
            )
            XCTAssertTrue(booted)
            runtime.teardown()
        }

        for _ in 0..<30 {
            if weakRuntime == nil && weakCanary == nil { break }
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTAssertNil(weakRuntime, "MiniProgramServiceRuntime should deallocate after teardown")
        XCTAssertNil(weakCanary, "JSVirtualMachine and JSContext closures should fully deallocate without JSValue retain cycles")
    }
}

private final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T
    init(_ value: T) { self.value = value }
    func set(_ v: T) { lock.lock(); value = v; lock.unlock() }
    func get() -> T { lock.lock(); defer { lock.unlock() }; return value }
}
