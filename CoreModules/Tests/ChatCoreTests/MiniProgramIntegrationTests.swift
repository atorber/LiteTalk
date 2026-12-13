#if os(macOS)
import AppKit
import AVFoundation
import CoreImage
import UniformTypeIdentifiers
import WebKit
import XCTest
@testable import ChatCore

/// Offline probes against the actual bundled publicLib. No account, live RPC, recipient or device.
@MainActor
final class MiniProgramIntegrationTests: XCTestCase {
    private static let config =
        #"{"appId":"wx_unit","SDKVersion":"3.17.5","isIsolateContext":true,"isLazyLoad":false,"platform":"ios","preload":false,"debug":false,"host":{"env":"WeChat","version":402670880},"accountInfo":{"appId":"wx_unit","nickname":"Unit"},"appLaunchInfo":{"path":"pages/index/index","query":{},"scene":1001},"env":{"USER_DATA_PATH":"wxfile://usr"},"expt":{},"workers":"workers","pages":["pages/index/index","pages/detail/index"],"page":{"pages/index/index.html":{},"pages/detail/index.html":{}},"global":{"window":{}}}"#

    private func makeSession(tabBar: MiniProgramTabBarConfig? = nil, transportFixture: Bool = false)
        -> MiniProgramSessionHandle
    {
        let launch = MiniProgramLaunchInfo(appId: "wx_unit", accountUsername: "offline_test_" + UUID().uuidString)
        var metadata = MiniProgramMetadata(appId: launch.appId, appVersion: 1)
        if transportFixture {
            metadata.tcpDomains = ["tcp://fixture.invalid:9010"]
            metadata.udpDomains = ["udp://fixture.invalid:9020"]
        }
        return .init(
            sessionId: "test", bootUrl: "wxapp://wx_unit/page-frame.html", launchInfo: launch,
            metadata: metadata,
            appConfig: .init(
                entryPagePath: "pages/index/index.html", pages: ["pages/index/index", "pages/detail/index"],
                tabBar: tabBar))
    }

    private nonisolated static func json(_ object: [String: Any]) -> String {
        String(decoding: (try? JSONSerialization.data(withJSONObject: object)) ?? Data("{}".utf8), as: UTF8.self)
    }

    private func runService(
        _ script: String, expected: [String: String], assets: [String: Data] = [:],
        config: String? = nil
    ) async throws {
        let session = makeSession()
        let root = MiniProgramKVStore.accountRootDirectory(accountUsername: session.launchInfo.accountUsername)
        let state = MiniProgramRuntimeState(launch: session.launchInfo)
        let host = MiniProgramDualRuntimeCoordinator(
            session: session, state: state, assetLoader: { _, _ in nil },
            bridgeHandler: { _, _, _ in .init(ok: false, resultJSON: "{}") }, onClose: {}, onApplyUpdate: {})
        let fs = MiniProgramFileSystem(rootDirectory: root.appendingPathComponent("files")) { assets[$0] }
        let service = MiniProgramServiceRuntime(
            onInvoke: { event, raw, _, reply in
                let object = (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) as? [String: Any] ?? [:]
                if MiniProgramFileSystem.handles(event) {
                    if event.hasSuffix("Sync") { return Self.json(fs.perform(event, object)) }
                    fs.dispatch(event, json: raw, reply: reply)
                    return nil
                }
                if let result = host.handleSyncJSAPI(event: event, params: object) { return Self.json(result) }
                return #"{"errMsg":"\#(event):fail offline"}"#
            }, onPublishToView: { _, _, _ in },
            readPackageTextSync: { path in
                if path == "/app-service.js" || path == "app-service.js" {
                    return """
                        App({onLaunch:function(){
                            function put(k,v){wx.setStorageSync(k,String(v))}
                            try { \(script) } catch(e){put('caught',String(e.message||e))}
                        }});
                        """
                }
                return nil
            }, readLibTextSync: { _ in nil }, readPackageDataSync: { assets[$0] })
        defer {
            service.teardown()
            host.teardown()
            fs.closeHandles()
            try? FileManager.default.removeItem(at: root)
        }
        let ready = await service.boot(
            wxConfigJSON: config ?? Self.config,
            serviceLibJS: String(
                decoding: try MiniProgramRunnerCoreTests.libraryResource("WAServiceMainContext.js"), as: UTF8.self),
            subContextLibJS: String(
                decoding: try MiniProgramRunnerCoreTests.libraryResource("WASubContext.js"), as: UTF8.self))
        XCTAssertTrue(ready)
        service.subscribeHandler(
            event: "onSubPackageReady", paramsJSON: #"{"moduleName":"__APP__","separatedPlugins":[]}"#)
        let route =
            #"{"path":"pages/index/index.html","rawPath":"pages/index/index","query":{},"openType":"appLaunch","webviewId":1,"renderer":"webview","page":{}}"#
        service.subscribeHandler(event: "onAppRoute", paramsJSON: route, webviewId: 1)
        service.subscribeHandler(event: "onAppRouteDone", paramsJSON: route, webviewId: 1)
        func value(_ k: String) -> String? {
            host.handleSyncJSAPI(event: "getStorage", params: ["key": k])?["data"] as? String
        }
        for _ in 0..<120 {
            if value("caught") != nil || expected.keys.allSatisfy({ value($0) != nil }) { break }
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTAssertNil(value("caught"))
        for (k, v) in expected { XCTAssertEqual(value(k), v, k) }
    }

    func testPublicLibFilesAndBatchContract() async throws {
        try await runService(
            """
            const f=wx.getFileSystemManager(), p=wx.env.USER_DATA_PATH+'/file';
            f.writeFileSync(p,'abcdef','utf8');
            put('content',f.readFileSync(p,'utf8'));
            put('segment',f.readFileSync(p,'utf8',2,3));
            put('eof',f.readFileSync(p,'utf8',6,1));
            put('stat',f.statSync(p).size);
            put('list',f.readdirSync(wx.env.USER_DATA_PATH).indexOf('file')>=0);
            try {f.readFileSync(p+'.absent');put('missing','no error')}catch(e){put('missing',e.errno)}
            f.copyFileSync(p,p+'.x');
            f.rename({oldPath:p+'.x',newPath:p+'.y',success:function(){put('renamed',f.readFileSync(p+'.y','utf8'))}});
            f.copyFile({srcPath:p,destPath:p+'.copy',success:function(r){put('copy',r.errMsg)}});
            f.appendFile({filePath:p,data:'X',success:function(r){put('appended',r.errMsg)}});
            f.copyFile({srcPath:p+'.absent',destPath:p+'.copy',fail:function(r){put('failed',/^copyFile:fail/.test(r.errMsg))}});
            wx.batchSetStorage({kvList:[{key:'pair',value:[1,2]},{key:'n',value:0}],success:function(){
                wx.batchGetStorage({keyList:['pair','noSuchKey','n'],success:function(r){put('listA',JSON.stringify(r.dataList))}})
            }});
            """,
            expected: [
                "content": "abcdef", "segment": "cde", "eof": "", "stat": "6", "list": "true", "missing": "1300002",
                "renamed": "abcdef", "copy": "copyFile:ok", "appended": "fs_appendFile:ok", "failed": "true",
                "listA": #"[[1,2],"",0]"#,
            ])
    }

    func testPublicLibDescriptorSlicesAndOriginalBuffer() async throws {
        try await runService(
            """
            const f=wx.getFileSystemManager(),p=wx.env.USER_DATA_PATH+'/f';
            const fd=f.openSync({filePath:p,flag:'w+'});
            put('write',f.writeSync({fd:fd,data:new Uint8Array([1,2,3,4,5]).buffer,offset:1,length:2}).bytesWritten);
            put('size',f.fstatSync({fd:fd}).size);
            const buf=new Uint8Array([9,9,9,9,9]);
            const r=f.readSync({fd:fd,arrayBuffer:buf.buffer,offset:1,length:2,position:0});
            put('sync',[r.bytesRead,r.arrayBuffer===buf.buffer,Array.from(buf)].join(','));
            f.read({fd:fd,arrayBuffer:buf.buffer,offset:3,length:2,position:0,success:function(r){
                put('async',[r.bytesRead,r.arrayBuffer===buf.buffer,Array.from(buf)].join(','));
                f.closeSync({fd:fd});
            }});
            """, expected: ["write": "2", "size": "2", "sync": "2,true,9,2,3,9,9", "async": "2,true,9,2,3,2,3"])
    }

    func testFileFlagsAndRanges() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        defer {
            fs.closeHandles()
            try? FileManager.default.removeItem(at: root)
        }
        let p = "wxfile://usr/f"
        _ = fs.writeFile(path: p, dataString: "abcdef", nativeBuffers: nil, encoding: "utf8")
        XCTAssertEqual(fs.readFile(path: p, encoding: "utf8", length: 2)["data"] as? String, "ab")
        XCTAssertNil(fs.readFile(path: p, encoding: "utf8", position: 9)["data"])
        XCTAssertNil(fs.openFd(path: p, flag: "wx")["fd"])
        let r = try XCTUnwrap(fs.openFd(path: p, flag: "r")["fd"] as? String)
        XCTAssertNil(
            fs.writeFd(fd: r, dataString: "C", nativeBuffers: nil, encoding: nil, position: nil)["bytesWritten"])
        XCTAssertNil(fs.readFd(fd: r, length: Int.max, position: nil)["bytesRead"])
        let a = try XCTUnwrap(fs.openFd(path: p, flag: "a")["fd"] as? String)
        _ = fs.writeFd(fd: a, dataString: "7", nativeBuffers: nil, encoding: nil, position: 0)
        XCTAssertEqual(fs.readFile(path: p, encoding: "utf8")["data"] as? String, "abcdef7")
        XCTAssertNil(fs.readFd(fd: a, length: 1, position: nil)["bytesRead"])
        let w = try XCTUnwrap(fs.openFd(path: p, flag: "w+")["fd"] as? String)
        XCTAssertEqual(fs.fstatFd(fd: w)["size"] as? Int, 0)
        XCTAssertTrue(fs.clearAll())
        XCTAssertNil(fs.fstatFd(fd: r)["size"])
    }

    func testPublicLibZIPReadAndAtomicExtraction() async throws {
        // Standard ZIP, one deflated text file and one stored binary file.
        let zip = try XCTUnwrap(
            Data(
                base64Encoded:
                    "UEsDBBQAAAAIAAAAIQDl55vKCAAAAAYAAAAJAAAAZGlyL2EudHh0c3RyrqisAgBQSwMEFAAAAAAAAAAhACQ4sj8EAAAABAAAAAUAAABiLmJpbgABAv9QSwECFAMUAAAACAAAACEA5eebyggAAAAGAAAACQAAAAAAAAAAAAAAgAEAAAAAZGlyL2EudHh0UEsBAhQDFAAAAAAAAAAhACQ4sj8EAAAABAAAAAUAAAAAAAAAAAAAAIABLwAAAGIuYmluUEsFBgAAAAACAAIAagAAAFYAAAAAAA=="
            ))
        try await runService(
            """
            const f=wx.getFileSystemManager(), file=wx.env.USER_DATA_PATH+'/x.zip', dst=wx.env.USER_DATA_PATH+'/out';
            f.writeFileSync(file,f.readFileSync('/fixture.zip'));
            f.readZipEntry({filePath:file,entries:'all',success:function(r){
                put('binary',Array.from(new Uint8Array(r.entries['b.bin'].data)).join(','))
            }, fail:function(e){put('binary',e.errMsg)}});
            f.readZipEntry({filePath:file,entries:[{path:'dir/a.txt',encoding:'utf8',position:1,length:2}],success:function(r){
                put('segment',r.entries['dir/a.txt'].data)
            },fail:function(e){put('segment',e.errMsg)}});
            f.unzip({zipFilePath:file,targetPath:dst,success:function(){
                put('unpacked',f.readFileSync(dst+'/dir/a.txt','utf8'))
            },fail:function(e){put('unpacked',e.errMsg)}});
            """, expected: ["binary": "0,1,2,255", "segment": "BC", "unpacked": "ABCxyz"], assets: ["/fixture.zip": zip]
        )
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let dest = root.appendingPathComponent("out")
        var damaged = zip
        damaged[41] ^= 1
        XCTAssertThrowsError(try MiniProgramArchive(damaged).extract(into: dest, stagingRoot: root))
        XCTAssertFalse(FileManager.default.fileExists(atPath: dest.path))
        let invalid = try XCTUnwrap(
            Data(
                base64Encoded:
                    "UEsDBBQAAAAIAAAAIQCAepn7CQAAAAcAAAAKAAAALi4vYmFkLnR4dMvMK0vMyUwBAFBLAQIUAxQAAAAIAAAAIQCAepn7CQAAAAcAAAAKAAAAAAAAAAAAAACAAQAAAAAuLi9iYWQudHh0UEsFBgAAAAABAAEAOAAAADEAAAAAAA=="
            ))
        XCTAssertThrowsError(try MiniProgramArchive(invalid))
        XCTAssertThrowsError(try MiniProgramArchive(Data(zip.dropLast())))
    }

    private typealias Host = MiniProgramDualRuntimeCoordinator

    private func withDual(
        app: String, view: String = "document.body.innerText='fixture';",
        detail: String = "document.body.innerText='detail';",
        config: [String: Any] = [:], files: [String: String] = [:], assets: [String: Data] = [:],
        network: String = "unknown", transportFixture: Bool = false,
        routePlan: String? = nil, phoneView: Bool = false,
        bridge: @escaping MiniProgramBridgeHandler = { _, event, _ in
            .init(ok: false, resultJSON: #"{"errMsg":"\#(event):fail offline fixture"}"#)
        }, run: @MainActor (Host) async throws -> Void
    ) async throws {
        var cfg = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Self.config.utf8)) as? [String: Any])
        cfg.merge(config) { _, new in new }
        let cfgJSON = Self.json(cfg)
        let tab = try config["tabBar"].map {
            try JSONDecoder().decode(MiniProgramTabBarConfig.self, from: JSONSerialization.data(withJSONObject: $0))
        }
        let session = makeSession(tabBar: tab, transportFixture: transportFixture)
        let root = MiniProgramKVStore.accountRootDirectory(accountUsername: session.launchInfo.accountUsername)
        let state = MiniProgramRuntimeState(launch: session.launchInfo)
        state.session = session
        let loader: MiniProgramAssetLoader = { _, path in
            let text: String
            switch path {
            case "/__dual__/wx_config.json": text = cfgJSON
            case "/app-service.js", "app-service.js": text = app
            case "/first.js":
                // These fixtures use an offscreen NSWindow. Unlike the desktop SDK, the iOS
                // library waits for a display tick before publishing __DOMReady.
                text = phoneView ? """
                    window.requestAnimationFrame=f=>setTimeout(()=>f(performance.now()),16);
                    window.cancelAnimationFrame=id=>clearTimeout(id);
                    \(view)
                    """ : view
            case "/second.js": text = detail
            default:
                if path.hasPrefix("/__publiclib__/") {
                    let name = String(path.dropFirst("/__publiclib__/".count))
                    guard
                        [
                            "WAServiceMainContext.js", "WASubContext.js", "WAWebview.js", "WAPageFrame.html",
                            "WAWorker.js",
                            "WAWorkerSubContext.js",
                        ].contains(name)
                    else { return nil }
                    return .init(
                        mime: "application/javascript",
                        bodyBase64: try MiniProgramRunnerCoreTests.libraryResource(name).base64EncodedString())
                }
                if path.hasPrefix("/__dual__/page_scripts.json?") {
                    text =
                        routePlan
                        ?? (path.contains("detail") ? #"{"scripts":["/second.js"]}"# : #"{"scripts":["/first.js"]}"#)
                } else if let bytes = assets[path] {
                    return .init(mime: "application/octet-stream", bodyBase64: bytes.base64EncodedString())
                } else if let asset = files[path] {
                    text = asset
                } else {
                    return nil
                }
            }
            return .init(mime: "application/javascript", bodyBase64: Data(text.utf8).base64EncodedString())
        }
        let host = Host(
            session: session, state: state, assetLoader: loader, bridgeHandler: bridge, onClose: {}, onApplyUpdate: {})
        let win = NSWindow(
            contentRect: NSRect(x: -2000, y: -2000, width: 390, height: 844), styleMask: .borderless,
            backing: .buffered, defer: false)
        win.isReleasedWhenClosed = false
        defer {
            host.teardown()
            win.close()
            try? FileManager.default.removeItem(at: root)
        }
        host.usesPhoneViewForTesting = phoneView
        host.updateNetwork(connected: network != "none", type: network, wifiAvailable: network == "wifi")
        await host.launch()
        if let view = host.currentPage?.webView { win.contentView?.addSubview(view) }
        try await run(host)
    }

    private func waitFor(_ predicate: @MainActor () -> Bool, file: StaticString = #filePath, line: UInt = #line)
        async throws
    {
        for _ in 0..<150 {
            if predicate() { return }
            try await Task.sleep(for: .milliseconds(25))
        }
        XCTFail("Timed out waiting for offline contract", file: file, line: line)
    }

    private func storage(_ host: Host, _ key: String) -> String? {
        host.handleSyncJSAPI(event: "getStorage", params: ["key": key])?["data"] as? String
    }

    func testThrownServiceCannotPassDOMReadiness() async throws {
        try await withDual(app: "throw new Error('fixture entry error')") { host in
            try await waitFor { host.state.errorMessage != nil }
            XCTAssertFalse(host.state.webContentReady)
            XCTAssertNil(host.currentPage)
            XCTAssertTrue(host.state.errorMessage?.contains("服务入口") == true)
        }
    }

    func testBlankRedirectRollsBackLivePageAndReturnsFailure() async throws {
        try await withDual(app: "App({})", detail: "void 0;") { host in
            try await waitFor { host.state.webContentReady }
            let original = try XCTUnwrap(host.currentPage)
            let success = await host.redirectTo(url: "/pages/detail/index")
            XCTAssertFalse(success)
            XCTAssertTrue(host.currentPage === original)
            XCTAssertTrue(host.state.webContentReady)
            XCTAssertEqual(host.state.activeRoute, "pages/index/index")
            XCTAssertNil(host.state.errorMessage)
            XCTAssertEqual(host.state.pageDepth, 1)
            let rendered = await original.hasRenderedContent()
            XCTAssertTrue(rendered)
        }
    }

    func testEmbeddedFailureIsNotACompletedPage() async throws {
        try await withDual(app: "App({})", view: "void 0;") { host in
            let page = try XCTUnwrap(host.currentPage)
            host.state.embeddedWebView = .init(
                src: "https://fixture.invalid/web", route: page.route, htmlId: 3, hostWebviewId: page.webviewId)
            host.dispatchEmbeddedWebViewEvent(kind: "startLoad", detail: [:])
            host.state.embeddedWebView?.loading = false
            try await Task.sleep(for: .milliseconds(350))
            XCTAssertFalse(host.state.webContentReady)
            host.dispatchEmbeddedWebViewEvent(kind: "load", detail: ["httpCode": 404])
            try await waitFor { host.state.errorMessage != nil }
            XCTAssertFalse(host.state.webContentReady)
            XCTAssertTrue(host.state.errorMessage?.contains("404") == true)
        }
    }

    func testNativeTabTapAndProgrammaticRefresh() async throws {
        let config: [String: Any] = [
            "tabBar": [
                "list": [
                    ["pagePath": "pages/index/index.html", "text": "one"],
                    ["pagePath": "pages/detail/index.html", "text": "two"],
                ]
            ], "global": ["window": ["enablePullDownRefresh": true]],
        ]
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                    wx.setTabBarBadge({index:9,text:'x',fail:function(){wx.setStorageSync('invalid','yes')}});
                    setTimeout(function(){wx.startPullDownRefresh({})},100)
                },onPullDownRefresh:function(){wx.setStorageSync('pulled','yes');wx.stopPullDownRefresh({})}});
                __wxRoute="pages/detail/index";__wxRouteBegin=true;
                Page({onTabItemTap:function(d){wx.setStorageSync('tap',d.text+String(Number(wx.getStorageSync('hits')||0)+1));
                  wx.setStorageSync('hits',String(Number(wx.getStorageSync('hits')||0)+1))}});
                """, config: config
        ) { host in
            try await waitFor { self.storage(host, "pulled") != nil && host.state.webContentReady }
            XCTAssertEqual(self.storage(host, "invalid"), "yes")
            XCTAssertTrue(host.state.tabBarBadges.isEmpty)
            for i in 1...2 {
                let tapped = await host.tapTab(at: 1)
                XCTAssertTrue(tapped)
                try await self.waitFor { self.storage(host, "tap") == "two\(i)" }
            }
            XCTAssertEqual(host.state.pageDepth, 1)
        }
    }

    func testWiFiPreloadDoesNotRunOnCellularAndResumesOnce() async throws {
        let config: [String: Any] = [
            "subPackages": [["root": "feed/", "name": "news", "pages": ["item"]]],
            "preloadRule": ["pages/index/index": ["network": "wifi", "packages": ["news"]]],
        ]
        let loads = expectation(description: "loads on connecting wifi")
        loads.assertForOverFulfill = true
        let counter = Count()
        try await withDual(
            app: "App({})", config: config, files: ["/feed/app-service.js": "void 0;"], network: "4g",
            bridge: { _, event, _ in
                if event == "loadSubPackage" {
                    counter.increment()
                    loads.fulfill()
                    return .init(
                        ok: true,
                        resultJSON: #"{"errMsg":"loadSubPackage:ok","moduleName":"/feed/","separatedPlugins":[]}"#)
                }
                return .init(ok: false, resultJSON: #"{"errMsg":"\#(event):fail offline"}"#)
            }
        ) { host in
            try await Task.sleep(for: .milliseconds(2200))
            XCTAssertEqual(counter.value, 0)
            host.updateNetwork(connected: true, type: "wifi", wifiAvailable: true)
            host.updateNetwork(connected: true, type: "wifi", wifiAvailable: true)
            await self.fulfillment(of: [loads], timeout: 3)
            XCTAssertEqual(counter.value, 1)
        }
    }

    private final class Count: @unchecked Sendable {
        private let lock = NSLock()
        private var number = 0
        var value: Int { lock.withLock { number } }
        func increment() { lock.withLock { number += 1 } }
    }

    func testPublicLibWasmAndBrotliFromPackage() async throws {
        // Fixture exports one integer function: answer() -> 42.
        let raw = try XCTUnwrap(Data(base64Encoded: "AGFzbQEAAAABBQFgAAF/AwIBAAcKAQZhbnN3ZXIAAAoGAQQAQSoL"))
        let br = try XCTUnwrap(Data(base64Encoded: "CxOAAGFzbQEAAAABBQFgAAF/AwIBAAcKAQZhbnN3ZXIAAAoGAQQAQSoLAw=="))
        try await runService(
            """
            function check(k,path){
              WXWebAssembly.instantiate(path,{}).then(function(r){
                put(k,r.instance.exports.answer())
              },function(e){put(k,'rejected')})
            }
            check('raw','/a.wasm');check('br','/a.wasm.br');check('missing','/missing.wasm');check('bad','/bad.wasm')
            """, expected: ["raw": "42", "br": "42", "missing": "rejected", "bad": "rejected"],
            assets: ["/a.wasm": raw, "/a.wasm.br": br, "/bad.wasm": Data("wrong".utf8)])
    }

    func testRealWorkerBundleRoundTripAndIsolatedTimers() async throws {
        let worker = """
            define("workers/calc.js",function(require,module,exports){
              worker.onMessage(function(msg){
                var suffix='';
                try{suffix=worker.getFileSystemManager().readFileSync('/marker.txt','utf8')}catch(e){suffix=String(e)}
                setTimeout(function(){worker.postMessage({answer:msg.n+1,suffix:suffix})},20)
              })
            });
            """
        try await withDual(
            app: """
                App({onLaunch:function(){
                  var wk=wx.createWorker("workers/calc.js");
                  var values=[];
                  wk.onMessage(function(r){
                    values.push(r.answer+':'+r.suffix);
                    if(values.length===2){wx.setStorageSync("worker",values.join(','));wk.terminate()}
                  });
                  wk.postMessage({n:41});wk.postMessage({n:43})
                }});
                """, files: ["/workers.js": worker, "/marker.txt": "ok"]
        ) { host in
            try await self.waitFor { self.storage(host, "worker") != nil }
            XCTAssertEqual(self.storage(host, "worker"), "42:ok,44:ok", host.state.diagnosticLogs.suffix(3).description)
        }
    }

    func testWorkerLimitDoesNotEvictActiveWorker() async throws {
        let old = expectation(description: "first is still alive")
        let stale = expectation(description: "no delayed reply after terminate")
        stale.isInverted = true
        let m = MiniProgramWorkerManager(
            readPackageTextSync: { _ in
                """
                globalThis.onmessage=function(e){
                  if(e.data===1)WeixinWorker.postMsgToAppService("alive");
                  if(e.data===2)setTimeout(function(){WeixinWorker.postMsgToAppService("late")},120);
                };
                """
            }, readLibTextSync: { _ in nil },
            onWorkerToService: { _, msg in
                if msg == "alive" { old.fulfill() } else if msg == "late" { stale.fulfill() }
            })
        let first = m.createWorker(scriptPath: "one.js", wxConfigJSON: "{}")
        let second = m.createWorker(scriptPath: "two.js", wxConfigJSON: "{}")
        XCTAssertGreaterThan(first, 0)
        XCTAssertGreaterThan(second, 0)
        XCTAssertLessThan(m.createWorker(scriptPath: "other.js", wxConfigJSON: "{}"), 0)
        m.postMessage(workerId: first, msgJSON: "1")
        await fulfillment(of: [old], timeout: 2)
        m.postMessage(workerId: second, msgJSON: "2")
        m.terminate(workerId: second)
        await fulfillment(of: [stale], timeout: 0.25)
        m.teardown()
        XCTAssertLessThan(m.createWorker(scriptPath: "one.js", wxConfigJSON: "{}"), 0)
    }

    func testPublicLibOffscreenCanvasPixelsGradientsAndExport() async throws {
        try await runService(
            """
            const c=wx.createOffscreenCanvas({type:'2d',width:8,height:8});
            const g=c.getContext('2d');
            g.fillStyle='#f00';g.fillRect(0,0,2,2);
            function pixels(x,y){return Array.from(g.getImageData(x,y,1,1).data).join(',')}
            put('fill',pixels(0,0));
            const px=g.createImageData(1,1);px.data.set([0,42,255,255]);g.putImageData(px,2,3);put('put',pixels(2,3));
            g.save();g.translate(3,2);g.fillStyle='rgba(255, 255, 0, 0.5)';g.fillRect(0,0,2,2);g.restore();
            put('alpha',pixels(3,2));
            g.beginPath();g.rect(5,5,3,3);g.fillStyle='blue';g.fill();put('path',pixels(6,6));
            const gradient=g.createLinearGradient(0,0,8,0);
            gradient.addColorStop(0,'red');gradient.addColorStop(1,'blue');g.fillStyle=gradient;g.fillRect(0,4,8,1);
            const color=g.getImageData(0,4,8,1).data;put('gradient',color[0]>color[2] && color[28]<color[30]);
            const url=c.toDataURL('image/png');
            put('png',/^data:image\\/png;base64,iVBOR/.test(url)&&url.length>100);
            put('jpg',c.toDataURL('image/jpeg',0.8).indexOf('data:image/jpeg;base64,/9j/')===0);
            const c2=wx.createOffscreenCanvas({type:'2d',width:8,height:8}), g2=c2.getContext('2d');
            g2.drawImage(c,0,0);put('copy',Array.from(g2.getImageData(0,0,1,1).data).join(','));
            c.width=4;put('resize',pixels(0,0));
            """,
            expected: [
                "fill": "255,0,0,255", "put": "0,42,255,255", "alpha": "255,255,0,128", "path": "0,0,255,255",
                "gradient": "true", "png": "true", "jpg": "true", "copy": "255,0,0,255", "resize": "0,0,0,0",
            ])
    }

    func testDualRuntimeDesktopCanvasNeverReturnsAnEmptyImage() async throws {
        try await withDual(
            app: """
                App({onLaunch:function(){
                  try{
                    const c=wx.createOffscreenCanvas({type:'2d',width:8,height:8}),g=c.getContext('2d');
                    g.fillStyle='#00ff00';g.fillRect(0,0,8,8);
                    wx.setStorageSync('image',String(c.toDataURL('image/png').length>100));
                  }catch(e){wx.setStorageSync('image',String(e))}
                }});
                """
        ) { host in
            try await self.waitFor { self.storage(host, "image") != nil }
            XCTAssertEqual(self.storage(host, "image"), "true")
        }
    }

    func testPickerFieldsBoundsLeapDayAndRegionCodes() async throws {
        typealias Picker = MiniProgramRuntimeState.PickerPromptState
        let month = try XCTUnwrap(
            Picker(
                event: "showDatePickerView", token: "1:2", page: 1,
                params: [
                    "mode": "date", "current": "2026-11-30", "fields": "month",
                    "range": ["start": "2025-05", "end": "2026-10"],
                ]))
        XCTAssertEqual(month.selection as? String, "2026-10")
        XCTAssertEqual(month.columns[1].last, "10")
        XCTAssertTrue(month.select(column: 0, index: 0))
        XCTAssertEqual(month.columns[1].first, "05")
        XCTAssertEqual(month.selection as? String, "2025-10")
        let date = try XCTUnwrap(
            Picker(
                event: "showDatePickerView", token: "1:2", page: 1,
                params: [
                    "mode": "date", "current": "2024-02-29", "range": ["start": "2024-01-01", "end": "2025-02-28"],
                ]))
        XCTAssertEqual(date.selection as? String, "2024-02-29")
        XCTAssertTrue(date.select(column: 0, index: 1))
        XCTAssertEqual(date.selection as? String, "2025-02-28")
        let time = try XCTUnwrap(
            Picker(
                event: "showDatePickerView", token: "1:2", page: 1,
                params: ["mode": "time", "current": "11:25", "range": ["start": "08:30", "end": "10:20"]]))
        XCTAssertEqual(time.selection as? String, "10:20")
        XCTAssertEqual(time.response(nil)["errMsg"] as? String, "showDatePickerView:fail cancel")
        XCTAssertNil(
            Picker(
                event: "showDatePickerView", token: "1:2", page: 1,
                params: ["mode": "time", "range": ["start": "09:30", "end": "07:20"]]))
        let loaded = await MiniProgramRegions.load()
        let regions = try XCTUnwrap(loaded)
        XCTAssertEqual(regions.children("0").count, 34)
        XCTAssertTrue(regions.legacyData.contains("110101 东城区 100010"))
        let picker = try XCTUnwrap(
            Picker(
                event: "showAddressPickerView", token: "1:2", page: 1,
                params: ["mode": "sub-district", "current": ["浙江省", "杭州市", "西湖区", "灵隐街道"]], regions: regions))
        let result = try XCTUnwrap(picker.selection as? [String: Any])
        XCTAssertEqual(result["value"] as? [String], ["浙江省", "杭州市", "西湖区", "灵隐街道"])
        XCTAssertEqual(result["code"] as? [String], ["330000", "330100", "330106", "330106003"])
        XCTAssertEqual(result["postcode"] as? String, "310012")
        XCTAssertTrue(picker.select(column: 0, index: 0))
        XCTAssertEqual(
            (picker.selection as? [String: Any])?["value"] as? [String],
            ["北京市", "北京市", "东城区", "东华门街道"])
    }

    func testWKPickerCallbacksAndDynamicColumns() async throws {
        try await withDual(app: "App({})") { host in
            try await self.waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let view = page.webView
            @MainActor func invoke(_ event: String, _ arg: String) async throws
                -> MiniProgramRuntimeState.PickerPromptState
            {
                _ = try await view.evaluateJavaScript(
                    """
                    window.answer=null;window.count=0;
                    WeixinJSBridge.invoke('\(event)',\(arg),r=>{window.count++;window.answer=r});true
                    """)
                try await self.waitFor { host.state.pickerPrompt != nil }
                return try XCTUnwrap(host.state.pickerPrompt)
            }
            @MainActor func finish(_ picker: MiniProgramRuntimeState.PickerPromptState, cancel: Bool = false)
                async throws -> [String: Any]
            {
                host.resolvePicker(callbackId: picker.callbackId, value: cancel ? nil : picker.selection)
                host.resolvePicker(callbackId: picker.callbackId, value: nil)
                let response = try await view.evaluateJavaScript("window.answer")
                let count = try await view.evaluateJavaScript("window.count")
                XCTAssertEqual(count as? Int, 1)
                return try XCTUnwrap(response as? [String: Any])
            }
            let first = try await invoke("showPickerView", "{array:['A','B'],current:1}")
            let a = try await finish(first)
            XCTAssertEqual(a["index"] as? Int, 1)
            XCTAssertNil(a["value"])
            _ = try await view.evaluateJavaScript(
                """
                WeixinJSBridge.on("onMultiPickerViewChange", e=>{
                  window.columnEvent=e;WeixinJSBridge.invoke("updateMultiPickerView",{column:1,array:["new","next"],current:1},r=>{window.changed=r.errMsg})
                });true
                """)
            let multi = try await invoke("showMultiPickerView", "{array:[['A','B'],['old']],current:[0,0]}")
            host.selectPicker(id: multi.id, column: 0, index: 1)
            try await self.waitFor { multi.columns[1].count == 2 }
            let b = try await finish(multi)
            XCTAssertEqual(b["current"] as? [Int], [1, 1])
            XCTAssertEqual(b["errMsg"] as? String, "showMultiPickerView:ok")
            let region = try await invoke("showAddressPickerView", "{mode:'region',current:['北京市','北京市','东城区']}")
            let c = try await finish(region)
            XCTAssertEqual((c["value"] as? [String: Any])?["code"] as? [String], ["110000", "110100", "110101"])
            let date = try await invoke("showDatePickerView", "{mode:'date',fields:'year',current:'2025-12-25'}")
            let d = try await finish(date)
            XCTAssertEqual(d["value"] as? String, "2025")
            let cancel = try await invoke("showDatePickerView", "{mode:'time',current:'15:45'}")
            let e = try await finish(cancel, cancel: true)
            XCTAssertEqual(e["errMsg"] as? String, "showDatePickerView:fail cancel")
        }
    }

    func testBluetoothContractsDoNotOpenOrWriteWithoutApproval() async throws {
        typealias BLE = MiniProgramBluetooth
        let heartRate = "0000180D-0000-1000-8000-00805F9B34FB"
        XCTAssertEqual(BLE.normalizedUUID("180d"), heartRate)
        XCTAssertEqual(BLE.normalizedUUID("0000180D"), heartRate)
        XCTAssertEqual(BLE.serviceFilters([heartRate.lowercased()]), [heartRate])
        XCTAssertEqual(BLE.serviceFilters(nil), [])
        XCTAssertNil(BLE.serviceFilters(["180d", "not a UUID"]))
        XCTAssertNil(BLE.serviceFilters(Array(repeating: "180d", count: 65)))
        XCTAssertNil(BLE.normalizedUUID("aa/g"))
        let bytes = Data([0, 255, 128])
        XCTAssertEqual(BLE.writePayload(["value": bytes.base64EncodedString()]), bytes)
        XCTAssertEqual(BLE.writePayload(["__nativeBuffers__": [["key": "value", "base64": "AP+A"]]]), bytes)
        XCTAssertNil(BLE.writePayload(["value": "not-valid"]))
        XCTAssertNil(BLE.writePayload(["value": "AP+A", "writeType": "unknown"]))
        XCTAssertNil(BLE.writePayload(["value": Data(count: 513).base64EncodedString()]))
        let hardware = MiniProgramHardwareBridge { _, _ in XCTFail("unexpected discovery") }
        XCTAssertNil(hardware.bluetoothPowered)
        XCTAssertEqual(hardware.getBluetoothAdapterState()["errCode"] as? Int, 10000)
        for event in [
            "createBLEConnection", "getConnectedBluetoothDevices", "getBLEDeviceServices",
            "getBLEDeviceCharacteristics", "notifyBLECharacteristicValueChanged",
            "readBLECharacteristicValue", "writeBLECharacteristicValue", "getBLEDeviceRSSI",
        ] {
            XCTAssertEqual(MiniProgramDualRuntimeCoordinator.requiredScope(event, params: [:]), "scope.bluetooth")
            let result = await hardware.performBLE(event, params: ["deviceId": UUID().uuidString]) { _, _ in
                XCTFail("no confirmation before opening the adapter")
                return false
            }
            XCTAssertEqual(result["errCode"] as? Int, 10000)
            XCTAssertEqual(result["errMsg"] as? String, "\(event):fail not initialized")
        }
        XCTAssertNil(MiniProgramDualRuntimeCoordinator.requiredScope("closeBLEConnection", params: [:]))
        hardware.suspendDiscovery()
        hardware.teardown()
        let closed = await hardware.openBluetoothAdapter()
        XCTAssertEqual(closed["errCode"] as? Int, 10000)
    }

    func testOfficialAddressAndInvoiceOnlyExposeConfirmedFields() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index"; __wxRouteBegin=true;
                Page({onLoad:function(){
                  wx.chooseAddress({complete:function(a) {
                    wx.setStorageSync("addr",[a.errMsg,a.userName,a.nationalCode,a.provinceName,a.cityName,a.countyName,a.streetName,
                                               a.detailInfo,a.detailInfoNew,a.postalCode].join("|"));
                    wx.chooseInvoiceTitle({complete:function(i){
                      wx.setStorageSync("invoice",[i.errMsg,i.type,i.title,i.taxNumber,i.bankAccount,i.invoiceTitleInfo].join("|"));
                      wx.chooseAddress({complete:function(r){wx.setStorageSync("cancel",r.errMsg)}});
                    }});
                  }});
                }});
                """
        ) { host in
            try await waitFor { host.state.addressPicker != nil || self.storage(host, "addr") != nil }
            let address = try XCTUnwrap(host.state.addressPicker, self.storage(host, "addr") ?? "-")
            XCTAssertEqual(address.event, "openAddress")
            let draft = [
                "provinceCode": "33", "cityCode": "3301", "nationalCode": "330106", "streetCode": "330106005",
                "userName": " 测试 ", "telNumber": "00000000000", "detailInfo": " 示例 ", "postalCode": "310012",
            ]
            host.resolveAddressPicker(callbackId: "stale", address: draft)
            XCTAssertEqual(host.state.addressPicker?.id, address.id)
            for (key, value) in [
                "provinceCode": "11", "cityCode": "3101", "nationalCode": "310115", "streetCode": "110101001",
                "postalCode": "notnum", "userName": "A\nB", "telNumber": "",
            ] {
                var bad = draft
                bad[key] = value
                XCTAssertNil(MiniProgramManualEntry.address(bad, regions: address.regions, event: address.event), key)
            }
            host.resolveAddressPicker(callbackId: address.callbackId, address: draft)
            try await waitFor { host.state.invoicePicker != nil || self.storage(host, "invoice") != nil }
            XCTAssertEqual(self.storage(host, "addr"), "chooseAddress:ok|测试|330106|浙江省|杭州市|西湖区|翠苑街道|翠苑街道示例|示例|310012")
            let invoice = try XCTUnwrap(host.state.invoicePicker)
            XCTAssertNil(MiniProgramManualEntry.invoice(["type": "0", "title": "Example"]))
            XCTAssertEqual(
                MiniProgramManualEntry.invoice(["type": "0", "title": "Example", "taxNumber": "demo"])?["taxNumber"],
                "demo")
            host.resolveInvoicePicker(
                callbackId: invoice.callbackId,
                invoice: ["type": "1", "title": " 个人 ", "taxNumber": "hidden", "bankAccount": "hidden"])
            try await waitFor { host.state.addressPicker != nil }
            XCTAssertEqual(self.storage(host, "invoice"), "chooseInvoiceTitle:ok|1|个人|||")
            let second = try XCTUnwrap(host.state.addressPicker)
            host.notifyAppBackground()
            XCTAssertNil(host.state.addressPicker)
            host.resolveAddressPicker(callbackId: second.callbackId, address: draft)
            try await waitFor { self.storage(host, "cancel") != nil }
            XCTAssertTrue(self.storage(host, "cancel")?.contains("cancel") == true)
        }
    }

    func testOfflineNetworkTaskNamesAndDenialCallbacks() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index"; __wxRouteBegin=true;
                Page({onLoad:function(){
                    const url='https://not-registered.invalid/file';
                    wx.request({url,complete:r=>wx.setStorageSync('req',r.errMsg)});
                    wx.downloadFile({url,complete:r=>wx.setStorageSync('down',r.errMsg)});
                    wx.uploadFile({url,filePath:'wxfile://usr/fixture.txt',name:'file',complete:r=>wx.setStorageSync('up',r.errMsg)});
                }})
                """
        ) { host in
            try await waitFor {
                host.state.webContentReady && self.storage(host, "req") != nil && self.storage(host, "up") != nil
                    && self.storage(host, "down") != nil
            }
            for (key, name) in ["req": "request", "down": "downloadFile", "up": "uploadFile"] {
                let message = try XCTUnwrap(self.storage(host, key))
                XCTAssertTrue(message.hasPrefix(name + ":fail"), message)
            }
            let page = try XCTUnwrap(host.currentPage)
            for method in [
                "createRequestTaskAsync", "createDownloadTaskAsync", "createUploadTaskAsync", "createSocketTask",
            ] {
                _ = try await page.webView.evaluateJavaScript(
                    """
                    window.answer=null;window.count=0;
                    WeixinJSBridge.invoke('\(method)', {url:'https://not-registered.invalid/file',filePath:'wxfile://usr/test'},
                        r=>{window.count++;window.answer=r.errMsg});true
                    """)
                let result = try await page.webView.callAsyncJavaScript(
                    """
                    for(let i=0;i<100&&!window.answer;i++) await new Promise(f=>setTimeout(f,10));
                    return [window.count,window.answer];
                    """, arguments: [:], in: nil, contentWorld: .page)
                let values = try XCTUnwrap(result as? [Any])
                XCTAssertEqual(values.first as? Int, 1)
                let message = try XCTUnwrap(values.last as? String)
                XCTAssertEqual(message, method + ":fail url not in domain list")
            }
        }
    }

    func testAtomicDownloadPreservesDirectoriesAndRejectsDuplicateTaskIDs() async throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        defer { try? fm.removeItem(at: root) }
        let source = root.appendingPathComponent("raw")
        try Data("partial".utf8).write(to: source)
        let path = "wxfile://usr/nested/file"
        let first = try fs.publishDownload(source, path: path, ext: "bin")
        XCTAssertEqual(first.size, 7)
        for invalid in [
            "wxfile://usr", "wxfile://usr/nested", "wxfile://usr/nested/", "wxfile://usr/../other", "/package",
        ] {
            XCTAssertThrowsError(try fs.publishDownload(source, path: invalid, ext: "bin"), invalid)
        }
        let url = try XCTUnwrap(fs.downloadDestination(path))
        XCTAssertEqual(try Data(contentsOf: url), Data("partial".utf8))
        try Data("updated".utf8).write(to: source)
        XCTAssertEqual(try fs.publishDownload(source, path: path, ext: "bin").path, path)
        XCTAssertEqual(try Data(contentsOf: url), Data("updated".utf8))
        let temp = try fs.publishDownload(source, path: nil, ext: "../bad")
        XCTAssertTrue(temp.path.hasPrefix("wxfile://tmp_"))
        XCTAssertTrue(temp.path.hasSuffix(".tmp"))

        var metadata = MiniProgramMetadata(appId: "wx_unit")
        metadata.requestDomains = ["fixture.invalid"]
        metadata.downloadDomains = metadata.requestDomains
        metadata.uploadDomains = metadata.requestDomains
        let net = MiniProgramNetworkManager(fileSystem: fs, appId: "wx_unit", appVersion: 1, metadata: metadata) {
            _, _ in
        }
        defer { net.cancelAll() }
        let params = ["url": "https://fixture.invalid/file", "requestTaskId": "3", "filePath": path]
        let one = net.createRequestTask(params: params, deferResume: true)
        XCTAssertEqual(one["requestTaskId"] as? String, "3")
        let another = net.createRequestTask(params: params, deferResume: true)
        XCTAssertNil(another["requestTaskId"])
        var auto = params
        auto["requestTaskId"] = nil
        XCTAssertNotEqual(net.createRequestTask(params: auto, deferResume: true)["requestTaskId"] as? String, "3")
        var bad = params
        bad["filePath"] = "wxfile://usr/nested"
        XCTAssertNil(net.createDownloadTask(params: bad, deferResume: true)["downloadTaskId"])
        var field = params
        field["name"] = "foo\r\nother"
        XCTAssertNil(net.createUploadTask(params: field, deferResume: true)["uploadTaskId"])
        net.cancelAll()
        XCTAssertNil(net.createRequestTask(params: params, deferResume: true)["requestTaskId"])
    }

    func testRealSensorAliasOrientationAndDebugSnapshot() async throws {
        for (label, time) in ["20": 0.02, "game": 0.02, "ui": 0.06, "60": 0.06, "200": 0.2, "0": 0.01, "normal": 0.2] {
            XCTAssertEqual(MiniProgramHardwareBridge.intervalSeconds(label), time, accuracy: 0.0001)
        }
        XCTAssertEqual(
            Host.requiredScope("enableDeviceMotionChangeListening", params: ["enable": true]), "scope.deviceMotion")
        XCTAssertNil(Host.requiredScope("enableDeviceMotionChangeListening", params: ["enable": false]))
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  wx.onWindowResize(d=>wx.setStorageSync('orientation',d.deviceOrientation+"."+d.size.windowWidth));
                  wx.stopDeviceMotionListening({complete:r=>wx.setStorageSync('motion',r.errMsg)});
                  wx.setEnableDebug({enableDebug:true,complete:r=>wx.setStorageSync('debug',r.errMsg)});
                }, onResize:function(d){wx.setStorageSync('resized',String(d.size.windowWidth))}});
                """
        ) { host in
            try await waitFor {
                host.state.webContentReady && self.storage(host, "motion") != nil && self.storage(host, "debug") != nil
            }
            XCTAssertEqual(self.storage(host, "motion"), "stopDeviceMotionListening:ok")
            XCTAssertEqual(self.storage(host, "debug"), "setEnableDebug:ok")
            XCTAssertTrue(host.state.enableDebug)
            for method in ["getSystemInfo", "getAppBaseInfo"] {
                XCTAssertEqual(host.handleSyncJSAPI(event: method, params: [:])?["enableDebug"] as? Bool, true)
            }
            host.updateWindowSize(CGSize(width: 844, height: 390))
            try await waitFor {
                self.storage(host, "orientation") == "landscape.844" && self.storage(host, "resized") == "844"
            }
            host.updateWindowSize(CGSize(width: 390, height: 844))
            try await waitFor {
                self.storage(host, "orientation") == "portrait.390" && self.storage(host, "resized") == "390"
            }
        }
    }

    private final class Segments: NSObject, AVAssetWriterDelegate, @unchecked Sendable {
        private let lock = NSLock()
        private var output: [Data] = []
        func assetWriter(_ writer: AVAssetWriter, didOutputSegmentData data: Data, segmentType: AVAssetSegmentType) {
            lock.withLock { output.append(data) }
        }
        var all: [Data] { lock.withLock { output } }
    }

    private func silentVideo(segments: Segments? = nil) async throws -> Data {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        defer { try? FileManager.default.removeItem(at: file) }
        let writer: AVAssetWriter
        if let segments {
            writer = AVAssetWriter(contentType: .mpeg4Movie)
            writer.delegate = segments
            writer.outputFileTypeProfile = .mpeg4AppleHLS
            writer.preferredOutputSegmentInterval = CMTime(value: 1, timescale: 2)
            writer.initialSegmentStartTime = .zero
        } else {
            writer = try AVAssetWriter(outputURL: file, fileType: .mp4)
        }
        let input = AVAssetWriterInput(
            mediaType: .video,
            outputSettings: [
                AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: 160, AVVideoHeightKey: 96,
                AVVideoCompressionPropertiesKey: [
                    AVVideoMaxKeyFrameIntervalKey: 6, AVVideoAllowFrameReorderingKey: false,
                ],
            ])
        let adaptor = AVAssetWriterInputPixelBufferAdaptor(
            assetWriterInput: input,
            sourcePixelBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: 160, kCVPixelBufferHeightKey as String: 96,
            ])
        writer.add(input)
        guard writer.startWriting() else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        writer.startSession(atSourceTime: .zero)
        let pool = try XCTUnwrap(adaptor.pixelBufferPool)
        for n in 0..<12 {
            for _ in 0..<100 where !input.isReadyForMoreMediaData { try await Task.sleep(for: .milliseconds(10)) }
            var pixel: CVPixelBuffer?
            XCTAssertEqual(CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixel), kCVReturnSuccess)
            let buffer = try XCTUnwrap(pixel)
            CVPixelBufferLockBaseAddress(buffer, [])
            if let base = CVPixelBufferGetBaseAddress(buffer) {
                memset(base, Int32(n * 4), CVPixelBufferGetBytesPerRow(buffer) * CVPixelBufferGetHeight(buffer))
            }
            CVPixelBufferUnlockBaseAddress(buffer, [])
            guard input.isReadyForMoreMediaData,
                adaptor.append(buffer, withPresentationTime: .init(value: Int64(n), timescale: 12))
            else {
                throw writer.error ?? CocoaError(.fileWriteUnknown)
            }
        }
        input.markAsFinished()
        await writer.finishWriting()
        guard writer.status == .completed else { throw writer.error ?? CocoaError(.fileWriteUnknown) }
        if let segments { return segments.all.reduce(into: Data()) { $0.append($1) } }
        return try Data(contentsOf: file)
    }

    func testPublicLibVideoInspectCompressAndReadBack() async throws {
        let video = try await silentVideo()
        XCTAssertNotNil(MiniProgramVideo.container(video))
        XCTAssertNil(MiniProgramVideo.container(Data("#EXTM3U\nstub".utf8)))
        for invalid in [["resolution": 0.0], ["fps": -1.0], ["bitrate": 0.0], ["resolution": 1.2]] {
            XCTAssertNil(MiniProgramVideo.Compression(invalid))
        }
        XCTAssertNil(MiniProgramVideo.Compression(["quality": "invalid"]))
        XCTAssertEqual(
            MiniProgramMediaRequest("chooseMultiMedia", ["mediaType": ["video"]])?.sources, [.album, .movie])
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  const src='/silent.mp4',fail=r=>wx.setStorageSync('videoError',r.errMsg);
                  wx.getVideoInfo({src,fail,success:a=>{
                    wx.setStorageSync('original',[a.width,a.height,a.orientation,a.type,a.size].join('|'));
                    wx.compressVideo({src,quality:'low',fps:6,resolution:0.5,bitrate:128,fail,success:b=>{
                      wx.getVideoInfo({src:b.tempFilePath,fail,success:c=>{
                        wx.setStorageSync('compressed',[c.width,c.height,c.type,Math.round(c.fps),c.size>0&&c.size===b.size,c.duration>0].join('|'))
                      }})
                    }})
                  }});
                  wx.getVideoInfo({src:'/bad.mp4',complete:a=>wx.setStorageSync('badVideo',a.errMsg)});
                }})
                """, assets: ["/silent.mp4": video, "/bad.mp4": Data("invalid".utf8)]
        ) { host in
            try await waitFor { self.storage(host, "videoError") != nil || self.storage(host, "compressed") != nil }
            XCTAssertNil(self.storage(host, "videoError"))
            let original = try XCTUnwrap(self.storage(host, "original"))
            XCTAssertTrue(original.hasPrefix("160|96|up|mp4|"), original)
            XCTAssertEqual(Double(original.split(separator: "|").last ?? "0"), Double(video.count) / 1024)
            XCTAssertEqual(self.storage(host, "compressed"), "80|48|mp4|6|true|true")
            XCTAssertTrue(self.storage(host, "badVideo")?.hasPrefix("getVideoInfo:fail") == true)
        }
    }

    func testLocalFileSelectionRestrictsProviderScopeAndContactDisclosure() async throws {
        typealias Request = MiniProgramDocumentRequest
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let files = MiniProgramFileSystem(rootDirectory: root.appendingPathComponent("actor"))
        defer { try? FileManager.default.removeItem(at: root) }
        let a = root.appendingPathComponent("A.txt")
        let b = root.appendingPathComponent("B.TXT")
        try Data("fixture".utf8).write(to: a)
        try Data("another".utf8).write(to: b)
        let alias = root.appendingPathComponent("link.txt")
        try FileManager.default.createSymbolicLink(at: alias, withDestinationURL: a)
        let request = try XCTUnwrap(Request(["type": "file", "count": 2, "extension": [".txt"]]))
        for input in [["count": 0], ["count": 101], ["type": "contacts"], ["extension": []], ["extension": ["../"]]]
            as [[String: Any]]
        {
            XCTAssertNil(Request(input))
        }
        for selection in [[a, b, a], [a, a], [alias], [root], [root.appendingPathComponent("bad.bin")]] {
            XCTAssertThrowsError(try request.read(selection))
        }
        let photo = try XCTUnwrap(Request(["type": "image", "count": 1]))
        XCTAssertThrowsError(try photo.read([a]))
        let selected = try request.read([b, a])
        let result = try request.publish(selected, to: files)
        XCTAssertEqual(result.count, 2)
        XCTAssertEqual(result.first?["name"] as? String, "B.TXT")
        for row in result {
            let path = try XCTUnwrap(row["path"] as? String)
            XCTAssertTrue(path.hasPrefix("wxfile://tmp_"))
            XCTAssertEqual(row["size"] as? Int, 7)
            XCTAssertFalse(String(describing: row).contains(root.path))
        }
        XCTAssertNil(MiniProgramContactSelection(name: "Example", number: ""))
        XCTAssertNil(MiniProgramContactSelection(name: "A\nB", number: "123"))
        let contact = try XCTUnwrap(MiniProgramContactSelection(name: "Test", number: "000 0000"))
        XCTAssertEqual(contact.values["phoneNumberList"] as? [String], ["000 0000"])
        XCTAssertEqual(contact.values.count, 3)
    }

    func testPublicLibDrawImageUsesDecodedSourceAndReportsBadBytes() async throws {
        try await runService(
            """
              const canvas=wx.createOffscreenCanvas({type:'2d',width:4,height:3});
              const g=canvas.getContext('2d');g.fillStyle='#22bb88';g.fillRect(0,0,4,3);
              const src=canvas.toDataURL('image/png');g.clearRect(0,0,4,3);
              const image=canvas.createImage();
              image.onload=function(){try{g.drawImage(image,0,0);
                put('pixel',[image.width,image.height,...g.getImageData(0,0,1,1).data].join(','))
              }catch(e){put('pixel',String(e))}};
              image.onerror=function(e){put('pixel','decode-error')};
              image.src=src;
              const bad=canvas.createImage();
              bad.onerror=function(){put('invalid','yes')};bad.onload=function(){put('invalid','no')};
              bad.src='data:image/png;base64,AA==';
            """, expected: ["pixel": "4,3,34,187,136,255", "invalid": "yes"])
    }

    func testDualImageResizeAndMixedPreviewContract() async throws {
        XCTAssertNil(MiniProgramImageCodec.Compression(["compressedWidth": -1]))
        XCTAssertNil(MiniProgramImageCodec.Compression(["quality": 130]))
        XCTAssertNil(MiniProgramImageCodec.mime(Data("bad".utf8)))
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){try{
                  const c=wx.createOffscreenCanvas({type:'2d',width:64,height:32}),g=c.getContext('2d');
                  g.fillStyle='#ff0033';g.fillRect(0,0,64,32);
                  const src=wx.env.USER_DATA_PATH+'/resize.png', fail=r=>wx.setStorageSync('imgFail',r.errMsg);
                  wx.getFileSystemManager().writeFileSync(src,c.toDataURL('image/png').split(',')[1],'base64');
                  wx.compressImage({src,quality:83,compressedWidth:40,fail,success:out=>{
                    wx.getImageInfo({src:out.tempFilePath,fail,success:r=>{
                      wx.setStorageSync('sized',[r.width,r.height,r.type].join('|'));
                      wx.previewMedia({sources:[{url:src,type:'image'},{url:'wxfile://usr/example.mp4',type:'video'}],current:1,
                        complete:m=>wx.setStorageSync('preview',m.errMsg)});
                    }})
                  }})
                }catch(e){wx.setStorageSync('imgFail',String(e))}}});
                """
        ) { host in
            try await self.waitFor { self.storage(host, "preview") != nil || self.storage(host, "imgFail") != nil }
            XCTAssertNil(self.storage(host, "imgFail"))
            XCTAssertEqual(self.storage(host, "sized"), "40|20|jpeg")
            XCTAssertEqual(self.storage(host, "preview"), "previewMedia:ok")
            let picker = try XCTUnwrap(host.state.imagePreview)
            XCTAssertEqual(picker.currentIndex, 1)
            XCTAssertEqual(picker.videoIndices, [1])
        }
    }

    func testSubpackageNeedsAnExecutedEntryNotJustBridgeSuccess() async throws {
        let config: [String: Any] = [
            "subPackages": [
                ["root": "broken/", "pages": ["item"]],
                ["root": "missing/", "pages": ["item"]], ["root": "valid/", "pages": ["item"]],
            ]
        ]
        let counter = Count()
        try await withDual(
            app: "App({})", config: config,
            files: [
                "/broken/app-service.js": "throw new Error('fixture');",
                "/valid/app-service.js":
                    "wx.setStorageSync('registered',String(Number(wx.getStorageSync('registered')||0)+1));",
            ],
            bridge: { _, event, raw in
                guard event == "loadSubPackage",
                    let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                    let root = obj["moduleName"] as? String
                else { return .init(ok: false, resultJSON: "{}") }
                counter.increment()
                return .init(
                    ok: true,
                    resultJSON: Self.json([
                        "moduleName": root, "errMsg": "loadSubPackage:ok",
                        "serviceScripts": ["." + root + "app-service.js"],
                    ]))
            }
        ) { host in
            try await waitFor { host.state.webContentReady }
            let first = try XCTUnwrap(host.currentPage)
            for path in ["/broken/item", "/missing/item", "/broken/item"] {
                let result = await host.navigateTo(url: path)
                XCTAssertFalse(result, path)
                XCTAssertTrue(host.currentPage === first)
                XCTAssertTrue(host.state.webContentReady)
            }
            let valid = await host.navigateTo(url: "/valid/item")
            XCTAssertTrue(valid)
            XCTAssertEqual(self.storage(host, "registered"), "1")
            XCTAssertTrue(host.navigateBack())
            XCTAssertEqual(counter.value, 3)
            XCTAssertTrue(host.currentPage === first)
        }
    }

    func testMediaCallbackSpellingUsesWebviewReceivers() async throws {
        let view = WKWebView(frame: CGRect(x: 0, y: 0, width: 360, height: 220))
        view.loadHTMLString("<html><body></body></html>", baseURL: nil)
        for _ in 0..<100 where view.isLoading { try await Task.sleep(for: .milliseconds(20)) }
        _ = try await view.evaluateJavaScript(
            """
              window.events={};
              window.WeixinJSBridge={subscribeHandler:function(event,p,id){window.events[event]=p}};
              true
            """)
        let ordinary = await MiniProgramPageMedia.run(
            webView: view, pageId: 9, event: "insertVideoPlayer", params: ["videoPlayerId": 7], data: nil)
        let live = await MiniProgramPageMedia.run(
            webView: view, pageId: 9, event: "insertLivePlayer", params: ["livePlayerId": 8], data: nil)
        XCTAssertTrue(ordinary && live)
        let received = try await view.evaluateJavaScript(
            """
              const items=document.querySelectorAll('video');
              for(let e of ['seeked','ended','webkitbeginfullscreen'])items[0].dispatchEvent(new Event(e));
              for(let e of ['play','playing','pause'])items[1].dispatchEvent(new Event(e));
              [events.onVideoSeekCompelete.videoPlayerId,JSON.parse(events.onVideoEnded.data).viewId,
               events.onVideoFullScreenChange.fullScreen,events.onLivePlayerPlay.livePlayerId,
               events.onLivePlayerEvent.errCode,events.onLivePlayerPause.viewId].join(',')
            """)
        XCTAssertEqual(received as? String, "7,7,true,8,2004,8")
    }

    func testHLSRejectsForeignOrEncryptedChildReferences() async throws {
        var metadata = MiniProgramMetadata(appId: "wx_unit")
        metadata.downloadDomains = ["media.invalid", "other.invalid"]
        let policy = MiniProgramNetworkPolicy(metadata)
        let url = try XCTUnwrap(URL(string: "https://media.invalid/live/index.m3u8"))
        let prefix = "#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:4,\n"
        for invalid in [
            "https://other.invalid/video.m4s", "https://unregistered.invalid/a", "file:///tmp/x",
            "http://media.invalid/a", "//another.invalid/a", "#EXT-X-KEY:METHOD=AES-128\nchunk.m4s",
            "#EXT-X-BYTERANGE:1@2\nchunk.m4s", "#EXT-X-DISCONTINUITY\nchunk.m4s",
        ] {
            XCTAssertThrowsError(try MiniProgramHLS.parse(Data((prefix + invalid).utf8), url: url, policy: policy))
        }
        let plan = try MiniProgramHLS.parse(Data((prefix + "video.m4s").utf8), url: url, policy: policy)
        guard case .media(let media) = plan else { return XCTFail("missing media playlist") }
        XCTAssertFalse(media.ended)
        XCTAssertEqual(media.segments.first?.absoluteString, "https://media.invalid/live/video.m4s")
        do {
            _ = try await MiniProgramHLS.open(url, policy: policy) { _ in
                (Data((prefix + "video.m4s").utf8), URL(string: "https://other.invalid/redirect")!)
            }
            XCTFail("different origin after redirect")
        } catch MiniProgramHLS.Failure.origin {}
    }

    func testFragmentedHLSInitialAppendAndOrderedSegmentsOffline() async throws {
        let capture = Segments()
        _ = try await silentVideo(segments: capture)
        let chunks = capture.all
        guard chunks.count == 3 else { return XCTFail("expected one map and two real fragments, got \(chunks.count)") }
        var metadata = MiniProgramMetadata(appId: "wx_unit")
        metadata.downloadDomains = ["media.invalid"]
        let master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=512000\nmedia.m3u8\n"
        let manifest =
            "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:5\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:0.5,\na.m4s\n#EXTINF:0.5,\nb.m4s\n#EXT-X-ENDLIST\n"
        let contents = [
            "index.m3u8": Data(master.utf8), "media.m3u8": Data(manifest.utf8),
            "init.mp4": chunks[0], "a.m4s": chunks[1], "b.m4s": chunks[2],
        ]
        let url = try XCTUnwrap(URL(string: "https://media.invalid/index.m3u8"))
        let stream = try await MiniProgramHLS.open(url, policy: MiniProgramNetworkPolicy(metadata)) { url in
            guard let bytes = contents[url.lastPathComponent] else { throw MiniProgramHLS.Failure.invalid }
            return (bytes, url)
        }
        XCTAssertTrue(stream.mime.hasPrefix("video/mp4; codecs=\"avc1."))
        let initial = stream.takeInitial()
        XCTAssertEqual(initial, chunks[0] + chunks[1])
        try await withDual(app: "App({})") { host in
            try await waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let view = page.webView
            page.mediaStreams["live:12"] = stream
            let installed = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "insertLivePlayer",
                params: ["livePlayerId": 12, "playUrl": url.absoluteString, "muteAudio": true], data: initial,
                stream: stream)
            guard installed else { return XCTFail("H.264 initial media fragment was not accepted by WKWebView") }
            let header = try await view.evaluateJavaScript(
                "!!document.querySelector('video')?.srcObject || !!document.querySelector('video')?.src.startsWith('blob:')"
            )
            XCTAssertEqual(header as? Bool, true)
            let started = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "operateLivePlayer",
                params: ["livePlayerId": 12, "type": "play"], data: nil)
            XCTAssertTrue(started, "muted local fixture should enter playback")
            try await waitFor { page.mediaStreams["live:12"] == nil }
            let final = try await view.evaluateJavaScript(
                "(()=>{const b=document.querySelector('video').buffered; return b.length ? b.end(b.length-1) : 0})()")
            XCTAssertGreaterThan(final as? Double ?? 0, 0.9)
            guard case .end = try await stream.next() else { return XCTFail("missing ENDLIST") }
            let removed = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "removeLivePlayer", params: ["livePlayerId": 12],
                data: nil)
            XCTAssertTrue(removed)
        }
    }

    func testOfficialAudioStateAliasesAndDeniedDeviceOperations() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  function mark(k){return r=>wx.setStorageSync(k,r.errMsg)}
                  wx.stopRecord({complete:mark('legacy')});
                  wx.startLocalServiceDiscovery({serviceType:'_demo._tcp.',complete:mark('local')});
                  wx.stopLocalServiceDiscovery({complete:mark('localStop')});
                  try {
                    const instance=wx.createInnerAudioContext();
                    instance.volume=0.25;instance.loop=true;
                    setTimeout(()=>{wx.setStorageSync('audio',[instance.volume,instance.loop,instance.paused].join('-'));instance.destroy()},200)
                  } catch(e){wx.setStorageSync('audio',String(e))}
                }})
                """
        ) { host in
            try await waitFor { self.storage(host, "audio") != nil && self.storage(host, "localStop") != nil }
            XCTAssertTrue(self.storage(host, "legacy")?.hasPrefix("stopRecord:fail") == true)
            XCTAssertTrue(self.storage(host, "local")?.hasPrefix("startLocalServiceDiscovery:fail") == true)
            XCTAssertEqual(self.storage(host, "localStop"), "stopLocalServiceDiscovery:ok")
            XCTAssertNil(host.state.hostConsent)
            XCTAssertEqual(self.storage(host, "audio"), "0.25-true-true")
        }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let files = MiniProgramFileSystem(rootDirectory: root)
        let manager = MiniProgramAudioManager(
            sessionId: "test", fileSystem: files, assetLoader: { _, _ in nil }, onServiceEvent: { _, _ in })
        defer {
            manager.teardown()
            try? FileManager.default.removeItem(at: root)
        }
        XCTAssertEqual(manager.getBackgroundAudioState()["downloadPercent"] as? Int, 0)
        for name in ["setTingAudioState", "setBackgroundAudioState"] {
            let result = await manager.background(name, params: ["src": "wxfile://usr/missing"])
            XCTAssertTrue((result["errMsg"] as? String)?.hasPrefix(name + ":fail") == true)
        }
        let invalid = manager.operateRecorder(params: ["operationType": "start", "audioSource": "unknown"])
        XCTAssertTrue((invalid["errMsg"] as? String)?.contains(":fail") == true)
        XCTAssertFalse(MiniProgramHardwareBridge.declaredService("_demo._tcp."))
    }

    func testPublicLibTransportConstructorsAndSingleCloseWithoutNetwork() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  function probe(protocolName){
                    try{
                      const socket=wx['create'+protocolName+'Socket']();
                      socket.onError(e=>wx.setStorageSync(protocolName+'err',String(e.errMsg)));
                      socket.onClose(()=>wx.setStorageSync(protocolName,String(1+Number(wx.getStorageSync(protocolName)||0))));
                      socket.close();
                    }catch(e){wx.setStorageSync(protocolName,String(e))}
                  }
                  probe("TCP");probe("UDP")
                }})
                """, transportFixture: true
        ) { host in
            try await waitFor { self.storage(host, "TCP") != nil && self.storage(host, "UDP") != nil }
            XCTAssertEqual(
                self.storage(host, "TCP"), "1",
                self.storage(host, "TCPerr") ?? host.state.diagnosticLogs.suffix(2).joined())
            XCTAssertEqual(self.storage(host, "UDP"), "1", self.storage(host, "UDPerr") ?? "-")
        }
    }

    func testLeaveConfirmationIsPageScopedAndCannotBeAcceptedByScript() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  wx.enableAlertBeforeUnload({message:'fixture unsaved',complete:r=>wx.setStorageSync("leave",r.errMsg)})
                }});
                """
        ) { host in
            try await waitFor { host.state.webContentReady && self.storage(host, "leave") != nil }
            XCTAssertEqual(self.storage(host, "leave"), "enableAlertBeforeUnload:ok")
            let first = try XCTUnwrap(host.currentPage)
            XCTAssertEqual(first.unloadConfirmation, "fixture unsaved")
            let denying = Task { await host.confirmHostLeave() }
            try await waitFor { host.state.hostConsent != nil }
            let prompt = try XCTUnwrap(host.state.hostConsent)
            XCTAssertTrue(prompt.message.contains("fixture unsaved"))
            host.permissions.resolve(id: prompt.id, allowed: false)
            let denied = await denying.value
            XCTAssertFalse(denied)
            XCTAssertTrue(host.currentPage === first)
            let pushed = await host.navigateTo(url: "/pages/detail/index")
            XCTAssertTrue(pushed)
            XCTAssertNil(host.currentPage?.unloadConfirmation)
            let free = await host.confirmHostLeave()
            XCTAssertTrue(free)
            XCTAssertTrue(host.navigateBack())
            let accepting = Task { await host.confirmHostLeave() }
            try await waitFor { host.state.hostConsent != nil }
            let second = try XCTUnwrap(host.state.hostConsent)
            host.permissions.resolve(id: prompt.id, allowed: true)
            XCTAssertEqual(host.state.hostConsent?.id, second.id)
            host.permissions.resolve(id: second.id, allowed: true)
            let accepted = await accepting.value
            XCTAssertTrue(accepted)
        }
    }

    func testPresentationOwnershipAndUpdatesSurviveRepeatedTitles() async throws {
        try await withDual(app: "App({})") { host in
            try await waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let view = page.webView
            _ = try await view.evaluateJavaScript(
                """
                  window.results=[];
                  WeixinJSBridge.invoke('showModal',{id:21,title:'initial',editable:true,content:'original'},r=>results.push(r));
                  true
                """)
            try await waitFor { host.state.modalAlert != nil }
            let modal = try XCTUnwrap(host.state.modalAlert)
            host.state.modalInputText = "typed by user"
            _ = try await view.evaluateJavaScript(
                """
                  WeixinJSBridge.invoke('updateModal',{id:22,title:'wrong'},r=>results.push(r));
                  WeixinJSBridge.invoke('updateModal',{id:21,title:'updated'},r=>results.push(r));
                  true
                """)
            try await waitFor { host.state.modalAlert?.title == "updated" }
            XCTAssertEqual(host.state.modalInputText, "typed by user")
            let updates = try await view.callAsyncJavaScript(
                """
                for(let i=0;i<100&&results.length<2;i++) await new Promise(f=>setTimeout(f,10));
                return results.map(r=>r.errMsg).sort()
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(updates as? [String], ["updateModal:fail inactive modal", "updateModal:ok"])
            host.resolveModal(callbackId: modal.callbackId, confirm: false, content: host.state.modalInputText)
            host.resolveModal(callbackId: modal.callbackId, confirm: true, content: "stale")
            let replies = try await view.evaluateJavaScript("window.results")
            let rows = try XCTUnwrap(replies as? [[String: Any]])
            XCTAssertEqual(rows.count, 3)
            XCTAssertEqual(rows.last?["cancel"] as? Bool, true)
            XCTAssertNil(rows.last?["content"])
            XCTAssertTrue(host.state.modalInputText.isEmpty)
            _ = try await view.evaluateJavaScript(
                """
                    WeixinJSBridge.invoke('showActionSheet',{id:23,itemList:['a','b']},r=>results.push(r));
                    true
                """)
            try await waitFor { host.state.actionSheet != nil }
            let sheet = try XCTUnwrap(host.state.actionSheet)
            _ = try await view.evaluateJavaScript(
                """
                    WeixinJSBridge.invoke('updateActionSheet',{id:23,itemList:['c','d']},r=>results.push(r));
                    true
                """)
            try await waitFor { host.state.actionSheet?.items.first == "c" }
            let updated = try await view.callAsyncJavaScript(
                """
                for(let i=0;i<100&&results.length<4;i++) await new Promise(f=>setTimeout(f,10));
                return results[3]?.errMsg
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(updated as? String, "updateActionSheet:ok")
            host.resolveActionSheet(callbackId: sheet.callbackId, tapIndex: 42)
            let result = try await view.evaluateJavaScript("results[results.length-1].errMsg")
            XCTAssertEqual(result as? String, "showActionSheet:fail cancel")
            _ = try await view.evaluateJavaScript(
                """
                  WeixinJSBridge.invoke('showToast',{id:1,title:'same',duration:50},()=>{});
                  WeixinJSBridge.invoke('showToast',{id:2,title:'same',icon:'loading',duration:100000000,mask:true},()=>{});
                  true
                """)
            try await waitFor { host.state.toastMask }
            try await Task.sleep(for: .milliseconds(130))
            XCTAssertEqual(host.state.toastText, "same")
            _ = try await view.evaluateJavaScript(
                """
                  WeixinJSBridge.invoke('updateToast',{id:2,title:'new'},()=>{});
                  true
                """)
            try await waitFor { host.state.toastText == "new" }
            _ = try await view.evaluateJavaScript("WeixinJSBridge.invoke('hideToast',{},()=>{});true")
            try await waitFor { host.state.toastText == nil && !host.state.toastMask }
        }
    }

    func testProgressiveVideoLocalBlobLoadsMetadataAndResets() async throws {
        let bytes = try await silentVideo()
        try await withDual(app: "App({})") { host in
            try await waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let view = page.webView
            let installed = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "insertVideoPlayer",
                params: ["videoPlayerId": 3, "filePath": "wxfile://usr/video.mp4", "muted": true], data: bytes)
            XCTAssertTrue(installed)
            let result = try await view.callAsyncJavaScript(
                """
                const v=document.querySelector('video');
                for(let n=0;n<150&&!v.videoWidth&&!v.error;n++) await new Promise(f=>setTimeout(f,20));
                return [v.videoWidth,v.videoHeight,v.error?.code||0]
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(result as? [Int], [160, 96, 0])
            let cleared = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "updateVideoPlayer",
                params: ["videoPlayerId": 3, "filePath": ""], data: nil)
            XCTAssertTrue(cleared)
            let noSrc = try await view.evaluateJavaScript(
                "!document.querySelector('video').srcObject && !document.querySelector('video').src")
            XCTAssertEqual(noSrc as? Bool, true)
        }
    }

    func testFailedWorkerBootReleasesCapacityAndConsoleErrorsAreNotFatal() async throws {
        let errors = expectation(description: "both unavailable entries reported once")
        errors.expectedFulfillmentCount = 2
        errors.assertForOverFulfill = true
        let working = expectation(description: "active worker still runs")
        let manager = MiniProgramWorkerManager(
            readPackageTextSync: { path in
                switch path {
                case "/broken.js": return "throw new Error('fixture');"
                case "/working.js": return "console.error('ordinary log');WeixinWorker.postMsgToAppService('alive');"
                default: return nil
                }
            }, readLibTextSync: { _ in nil },
            onWorkerToService: { _, message in
                if message.contains("workerUncaughtError") { errors.fulfill() }
                if message == "alive" { working.fulfill() }
            })
        defer { manager.teardown() }
        XCTAssertGreaterThan(manager.createWorker(scriptPath: "missing.js", wxConfigJSON: "{}"), 0)
        XCTAssertGreaterThan(manager.createWorker(scriptPath: "broken.js", wxConfigJSON: "{}"), 0)
        await fulfillment(of: [errors], timeout: 3)
        XCTAssertGreaterThan(manager.createWorker(scriptPath: "working.js", wxConfigJSON: "{}"), 0)
        await fulfillment(of: [working], timeout: 3)
    }

    func testServiceCanvasLinkedToWKComponentPublishesAndDisposesPixels() async throws {
        try await withDual(app: "App({})") { host in
            try await waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            @MainActor func invoke(_ name: String, transparent: Bool = true) async throws -> String {
                let response = try await page.webView.callAsyncJavaScript(
                    """
                    return await new Promise(resolve=>WeixinJSBridge.invoke(name,{
                      canvasId:407,position:{left:0,top:0,width:120,height:80},data:{canvasNumber:407},
                      transparentBackground:transparent,magicBrush:true
                    },result=>resolve(result.errMsg)))
                    """, arguments: ["name": name, "transparent": transparent], in: nil, contentWorld: .page)
                return try XCTUnwrap(response as? String)
            }
            let linkedGL = try await invoke("insertWebGLCanvas", transparent: false)
            XCTAssertEqual(linkedGL, "insertWebGLCanvas:ok")
            let glRuntime = try XCTUnwrap(page.canvasRuntime)
            glRuntime.evaluateOnMain(
                """
                (function(){
                  const c=NativeGlobal.findElementById(407);c.width=9;c.height=6;
                  const gl=c.getContext('webgl2',{alpha:false});
                  gl.clearColor(0,1,0,1);gl.clear(gl.COLOR_BUFFER_BIT)
                })()
                """)
            try await waitFor { page.canvasManager.snapshot("407")?.width == 9 }
            XCTAssertEqual(
                page.canvasManager.getImageData(id: "407", x: 4, y: 3, width: 1, height: 1), [0, 255, 0, 255])
            let removedGL = try await invoke("removeWebGLCanvas")
            XCTAssertEqual(removedGL, "removeWebGLCanvas:ok")
            let first = try await invoke("insertWebGLCanvas")
            XCTAssertEqual(first, "insertWebGLCanvas:ok")
            let token = try XCTUnwrap(page.canvasLinks["407"])
            let runtime = try XCTUnwrap(page.canvasRuntime)
            runtime.evaluateOnMain(
                """
                (function(){
                  const c=NativeGlobal.findElementById(407);c.width=4;c.height=3;
                  const g=c.getContext('2d');g.fillStyle='#224466';g.fillRect(0,0,2,1);
                  g.fillStyle='#ff0000';g.fillRect(1,2,1,1)
                })()
                """)
            try await waitFor { page.canvasManager.snapshot("407")?.width == 4 }
            XCTAssertEqual(
                page.canvasManager.getImageData(id: "407", x: 0, y: 0, width: 1, height: 1), [34, 68, 102, 255])
            XCTAssertEqual(
                page.canvasManager.getImageData(id: "407", x: 1, y: 2, width: 1, height: 1), [255, 0, 0, 255])
            let moved = try await invoke("updateWebGLCanvas")
            XCTAssertEqual(moved, "updateWebGLCanvas:ok")
            XCTAssertEqual(page.canvasManager.snapshot("407")?.width, 4)
            XCTAssertEqual(
                page.canvasManager.getImageData(id: "407", x: 1, y: 2, width: 1, height: 1), [255, 0, 0, 255])
            let oldFrame = try XCTUnwrap(page.canvasManager.snapshot("407"))
            let removed = try await invoke("removeWebGLCanvas")
            XCTAssertEqual(removed, "removeWebGLCanvas:ok")
            XCTAssertNil(page.canvasManager.instance("407"))
            let next = try await invoke("insertXWebWebGLCanvas")
            XCTAssertEqual(next, "insertXWebWebGLCanvas:ok")
            XCTAssertNotEqual(page.canvasLinks["407"], token)
            page.presentCanvas("407", token: token, image: oldFrame)
            XCTAssertEqual(page.canvasManager.snapshot("407")?.width, 120)
            let final = try await invoke("removeXWebWebGLCanvas")
            XCTAssertEqual(final, "removeXWebWebGLCanvas:ok")
            XCTAssertTrue(page.canvasLinks.isEmpty)
        }
    }

    func testPublicLibAdvancedCanvasPathsTextAndCompositing() async throws {
        try await runService(
            """
            const c=wx.createOffscreenCanvas({type:'2d',width:96,height:48}),g=c.getContext('2d');
            function pixel(x,y){return Array.from(g.getImageData(x,y,1,1).data).join(',')}
            const a=c.createPath2D(),b=c.createPath2D();
            a.ellipse(8,8,7,4,0,0,Math.PI*2);
            b.addPath(a,{e:16,f:0});
            g.fillStyle='#ff0000';g.fill(b);put('ellipse',pixel(24,8));put('empty',pixel(8,8));
            g.beginPath();g.save();g.translate(36,1);g.rect(0,0,10,10);g.restore();
            g.fillStyle='#00ffff';g.fill();put('matrix',pixel(38,5));
            g.save();g.globalCompositeOperation='destination-out';g.fillRect(38,4,5,5);g.restore();
            put('erased',pixel(38,5));put('kept',pixel(37,5));
            const mask=c.createPath2D();mask.rect(50,0,15,15);mask.rect(54,4,5,5);
            g.save();g.clip(mask,'evenodd');g.fillStyle='#22ab88';g.fillRect(45,0,30,20);g.restore();
            put('hole',pixel(55,6));put('ring',pixel(51,3));
            const grad=g.createLinearGradient(0,0,20,0);grad.addColorStop(0,'red');grad.addColorStop(1,'blue');
            g.lineWidth=2;g.strokeStyle=grad;g.beginPath();g.moveTo(0,17);g.arcTo(20,17,20,22,2);g.stroke();
            let d=g.getImageData(1,17,16,1).data;put('line',d[0]>d[2]&&d[62]>d[60]);
            const t=wx.createOffscreenCanvas({type:'2d',width:2,height:2}),p=t.getContext('2d');
            p.fillStyle='lime';p.fillRect(0,0,2,2);g.fillStyle=g.createPattern(t,'repeat-x');g.fillRect(70,0,24,5);
            put('pattern',pixel(74,1));put('limited',pixel(74,3));
            g.font='bold 18px sans-serif';g.strokeStyle='#ffffff';g.textAlign='center';g.textBaseline='middle';
            g.strokeText('Test',24,34,30);g.fillStyle=grad;g.fillText('2D',66,34);
            function ink(x){return g.getImageData(x,23,40,22).data.some((v,i)=>i%4===3&&v>0)}
            put('glyphs',ink(3)&&ink(46));
            """,
            expected: [
                "ellipse": "255,0,0,255", "empty": "0,0,0,0", "matrix": "0,255,255,255", "erased": "0,0,0,0",
                "kept": "0,255,255,255", "hole": "0,0,0,0", "ring": "34,171,136,255", "line": "true",
                "pattern": "0,255,0,255", "limited": "0,0,0,0", "glyphs": "true",
            ])
    }

    func testPublicLibLegacyCanvasActionsAndFailedBatchRollback() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){try {
                  const g=wx.createCanvasContext("legacy");
                  g.setFillStyle('#224466');g.fillRect(0,0,4,3);
                  g.setStrokeStyle('#ff0000');g.setLineWidth(2);g.beginPath();g.moveTo(0,5);g.lineTo(9,5);g.stroke();
                  g.save();g.setGlobalAlpha(0.5);g.setFillStyle('#00ff00');g.fillRect(6,0,3,3);g.restore();
                  wx.setStorageSync('actions',JSON.stringify(g.getActions()));
                  const c=wx.createOffscreenCanvas({type:'2d',width:8,height:6});
                  const ctx=c.getContext('2d');ctx.fillStyle='#224466';ctx.fillRect(0,0,8,6);
                  const fail=e=>wx.setStorageSync('export',e.errMsg);
                  wx.canvasToTempFilePath({canvas:c,fileType:'png',destWidth:16,destHeight:12,fail,
                    success:r=>wx.getImageInfo({src:r.tempFilePath,fail,success:t=>wx.setStorageSync('export',[t.width,t.height].join('x'))})})
                }catch(e){wx.setStorageSync('error',String(e))}}});
                """
        ) { host in
            try await self.waitFor { self.storage(host, "export") != nil || self.storage(host, "error") != nil }
            XCTAssertNil(self.storage(host, "error"))
            let actions = try XCTUnwrap(self.storage(host, "actions"))
            XCTAssertEqual(self.storage(host, "export"), "16x12")
            let page = try XCTUnwrap(host.currentPage)
            @MainActor func send(_ event: String, _ commands: String = "[]") async throws -> String? {
                try await page.webView.callAsyncJavaScript(
                    """
                    return await new Promise(resolve=>WeixinJSBridge.invoke(event,
                      {canvasId:718,position:{width:10,height:8},actions:JSON.parse(commands)},
                      result=>resolve(result.errMsg)))
                    """, arguments: ["event": event, "commands": commands], in: nil, contentWorld: .page) as? String
            }
            let start = try await send("insertCanvas")
            XCTAssertEqual(start, "insertCanvas:ok")
            let drawn = try await send("drawCanvas", actions)
            XCTAssertEqual(drawn, "drawCanvas:ok", actions)
            let manager = page.canvasManager
            XCTAssertEqual(manager.getImageData(id: "718", x: 1, y: 1, width: 1, height: 1), [34, 68, 102, 255])
            XCTAssertEqual(manager.getImageData(id: "718", x: 2, y: 5, width: 1, height: 1), [255, 0, 0, 255])
            XCTAssertEqual(manager.getImageData(id: "718", x: 7, y: 1, width: 1, height: 1), [0, 255, 0, 127])
            let bad = try await send("drawCanvas", #"[{"method":"clearRect","data":[0,0,10,8]},{"method":"bogus"}]"#)
            XCTAssertEqual(bad?.hasPrefix("drawCanvas:fail"), true)
            XCTAssertEqual(manager.getImageData(id: "718", x: 1, y: 1, width: 1, height: 1), [34, 68, 102, 255])
            let end = try await send("removeCanvas")
            XCTAssertEqual(end, "removeCanvas:ok")
            let crop = try XCTUnwrap(
                MiniProgramCanvasManager.legacyCommands([
                    ["method": "drawImage", "data": ["tile", 1, 2, 3, 4, 5, 6, 7, 8]]
                ]))
            XCTAssertEqual(
                (crop[0]["data"] as? [Any])?.dropFirst().compactMap { $0 as? Int }, [5, 6, 7, 8, 1, 2, 3, 4])
            XCTAssertNil(
                MiniProgramCanvasManager.legacyCommands([["method": "fillPath", "data": [["method": "drawImage"]]]]))
        }
    }

    func testPublicLibiOSTextWidthsUseTheRenderedFont() async throws {
        try await runService(
            """
            const g=wx.createCanvasContext('measure');g.setFontSize(20);
            const c=wx.createOffscreenCanvas({type:'2d',width:3,height:2}),ctx=c.getContext('2d');
            ctx.font='20px sans-serif';
            const legacy=g.measureText('Wi微信').width,offscreen=ctx.measureText('Wi微信').width;
            put('legacy',legacy>0&&Math.abs(offscreen-legacy)<0.1);
            put('proportional',ctx.measureText('WWW').width>ctx.measureText('iii').width);
            """, expected: ["legacy": "true", "proportional": "true"])
    }

    func testPublicLibBufferURLsAreReadableReadOnlyAndRevocable() async throws {
        try await withDual(
            app: """
                App({onLaunch:function(){try {
                  const fs=wx.getFileSystemManager(),b=new Uint8Array([0,15,128,255]);
                  const url=wx.createBufferURL(b.buffer);
                  b[0]=14;
                  const result=[Array.from(new Uint8Array(fs.readFileSync(url))).join(',')];
                  try{fs.writeFileSync(url,'blocked');result.push('wrote')}catch(e){result.push('readonly')}
                  result.push(wx.revokeBufferURL(url));
                  try{fs.readFileSync(url);result.push('leak')}catch(e){result.push('revoked')}
                  wx.setStorageSync('result',result.join('|'));
                }catch(e){wx.setStorageSync('result',String(e))}}});
                """
        ) { host in
            try await self.waitFor { self.storage(host, "result") != nil }
            XCTAssertEqual(self.storage(host, "result"), "0,15,128,255|readonly|true|revoked")
        }
        try await runService(
            """
            const b=new Uint8Array([0,255,127]).buffer,key=wx.createBufferURL(b);
            put('cap',typeof key==='string'&&key.length>0&&wx.revokeBufferURL(key));
            """, expected: ["cap": "true"])
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        let other = MiniProgramFileSystem(rootDirectory: root)
        defer {
            fs.closeHandles()
            other.closeHandles()
            try? FileManager.default.removeItem(at: root)
        }
        let text = "微信🙂"
        let data = fs.bufferOperation("encodeArrayBufferSync", ["data": text, "format": "utf-8"])
        let buffers = try XCTUnwrap(data["__nativeBuffers__"] as? [[String: String]])
        let encoded = try XCTUnwrap(buffers.first?["base64"])
        XCTAssertEqual(Data(base64Encoded: encoded), Data(text.utf8))
        let decoded = fs.bufferOperation(
            "decodeArrayBufferSync", ["__nativeBuffers__": [["key": "data", "base64": encoded]]])
        XCTAssertEqual(decoded["result"] as? String, text)
        let temp = fs.bufferOperation("createBufferURL", ["__nativeBuffers__": buffers])
        let key = try XCTUnwrap(temp["bufferURL"] as? String)
        XCTAssertNil(other.resolve(key))
        XCTAssertNil(fs.resolve(key + "/extra"))
        guard case .local(let url, false) = fs.resolve(key) else { return XCTFail("buffer was not read-only") }
        XCTAssertTrue(FileManager.default.fileExists(atPath: url.path))
        XCTAssertNil(fs.openFd(path: key, flag: "r+")["fd"])
        XCTAssertEqual(other.bufferOperation("revokeBufferURL", ["bufferId": key])["result"] as? Int, 1)
        XCTAssertEqual(fs.readFile(path: key, encoding: "utf8")["data"] as? String, text)
        fs.closeHandles()
        XCTAssertNil(fs.resolve(key))
        XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
    }

    func testOfficialLocationAliasesRespectForegroundAuthorizationAndStop() async throws {
        XCTAssertEqual(Host.requiredScope("enableLocationUpdate", params: ["enable": true]), "scope.userLocation")
        XCTAssertNil(Host.requiredScope("enableLocationUpdate", params: ["enable": false]))
        XCTAssertNil(Host.requiredScope("disableLocationUpdate", params: [:]))
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  const mark=k=>r=>wx.setStorageSync(k,r.errMsg);
                  wx.stopLocationUpdate({complete:mark('stop')});
                  wx.startLocationUpdateBackground({complete:mark('background')});
                  wx.startLocationUpdate({type:'gcj02',complete:mark('foreground')})
                }})
                """
        ) { host in
            try await self.waitFor { host.state.hostConsent != nil || self.storage(host, "foreground") != nil }
            let prompt = try XCTUnwrap(host.state.hostConsent)
            host.permissions.resolve(id: prompt.id, allowed: false)
            try await self.waitFor { self.storage(host, "foreground") != nil && self.storage(host, "stop") != nil }
            XCTAssertEqual(self.storage(host, "stop"), "stopLocationUpdate:ok")
            XCTAssertTrue(
                self.storage(host, "background")?.hasPrefix("startLocationUpdateBackground:fail") == true,
                self.storage(host, "background") ?? "no callback")
            XCTAssertTrue(self.storage(host, "foreground")?.hasPrefix("startLocationUpdate:fail") == true)
            XCTAssertEqual(host.state.localScopeOverrides["scope.userLocation"], false)
            XCTAssertNil(host.state.hostConsent)
        }
    }

    func testCodeRecognitionIsLocalFilteredAndReturnsOnlyDecodedData() async throws {
        let message = "local-offline-scan-42"
        let generator = try XCTUnwrap(CIFilter(name: "CIQRCodeGenerator"))
        generator.setValue(Data(message.utf8), forKey: "inputMessage")
        let image = try XCTUnwrap(generator.outputImage).transformed(by: .init(scaleX: 9, y: 9))
        let pixels = try XCTUnwrap(CIContext().createCGImage(image, from: image.extent.insetBy(dx: -40, dy: -40)))
        let png = try XCTUnwrap(NSBitmapImageRep(cgImage: pixels).representation(using: .png, properties: [:]))
        let request = try XCTUnwrap(MiniProgramScanRequest(["scanType": ["qrCode"]]))
        XCTAssertFalse(request.cameraOnly)
        let decoded = try XCTUnwrap(request.decode(png)?.first)
        XCTAssertEqual(decoded.result, message)
        XCTAssertEqual(decoded.scanType, "QR_CODE")
        XCTAssertEqual(decoded.fields["rawData"], Data(message.utf8).base64EncodedString())
        XCTAssertNil(request.decode(Data("invalid".utf8)))
        let other = try XCTUnwrap(
            MiniProgramScanRequest(["onlyFromCamera": true, "scanType": ["barCode", "pdf417", "datamatrix"]]))
        XCTAssertTrue(other.cameraOnly)
        XCTAssertEqual(other.decode(png)?.count, 0)
        XCTAssertNil(MiniProgramScanRequest(["scanType": ["wxCode"]]))
        XCTAssertNil(MiniProgramScanRequest(["scanType": "qrCode"]))
        XCTAssertEqual(Host.requiredScope("scanCode", params: ["onlyFromCamera": true]), "scope.camera")
        XCTAssertNil(Host.requiredScope("scanCode", params: ["onlyFromCamera": false]))
        try await withDual(app: "App({})", assets: ["/qr.png": png]) { host in
            try await self.waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let value = try await page.webView.callAsyncJavaScript(
                """
                const call=(name,p)=>new Promise(resolve=>WeixinJSBridge.invoke(name,p,resolve));
                const a=await call("detectImageCode",{imageUrl:"/qr.png",scanType:["qrCode"]});
                const b=await call("detectImageCode",{imageUrl:"https://fixture.invalid/qr.png"});
                const c=await call("scanCode",{onlyFromCamera:true,scanType:["wxCode"]});
                return [a.errMsg,a.results?.[0]?.result||"",Boolean(a.results?.[0]?.imageUrl),b.errMsg,c.errMsg].join('|')
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(
                value as? String,
                "detectImageCode:ok|\(message)|false|detectImageCode:fail invalid local image|scanCode:fail unsupported scan type or inactive page"
            )
            XCTAssertNil(host.state.scanCodeContext)
            XCTAssertNil(host.state.hostConsent)
        }
    }

    func testCanIUseNarrowsMissingServicesWithoutBreakingBaseLibraryLookups() async throws {
        var config = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(Self.config.utf8)) as? [String: Any])
        config["customCanIUse"] = true
        try await runService(
            """
            put("platform",["scanCode.object.scanType.qrCode","scanCode.object.scanType.wxCode",
              "live-pusher","createOffscreenCanvas.object.type.2d","startLocationUpdate","startLocationUpdateBackground",
              "requestVirtualPayment","getStorageSync","unknownApi","canvas.type","createOffscreenCanvas.object.type.webgl"
              ].map(n=>wx.canIUse(n)?1:0).join(''))
            """, expected: ["platform": "10011001011"], config: Self.json(config))
        try await withDual(
            app: """
                App({onLaunch:function(){
                  const cases=["getStorageSync","showModal.object.title","canvas","scanCode.object.scanType.qrCode",
                    "live-pusher","startLocationUpdateBackground","startSoterAuthentication","canvas.type.webgl",
                    "scanCode.object.scanType.wxCode","requestVirtualPayment","createRewardedVideoAd","notARealApi"];
                  wx.setStorageSync("caps",cases.map(name=>wx.canIUse(name)?1:0).join(''))
                }})
                """
        ) { host in
            try await self.waitFor { self.storage(host, "caps") != nil }
            // The macOS publicLib platform mask does not advertise camera scan types.
            XCTAssertEqual(self.storage(host, "caps"), "111000010000")
            XCTAssertNil(host.handleSyncJSAPI(event: "platformCanIUse", params: ["schema": "unknown.value"])?["result"])
            XCTAssertEqual(
                host.handleSyncJSAPI(event: "platformCanIUse", params: ["schema": "wx.createLivePusherContext"])?[
                    "result"] as? Bool, false)
        }
    }

    func testLegacyAudioFailsClosedAndDoesNotReportPhantomPlayback() async throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let fs = MiniProgramFileSystem(rootDirectory: root)
        var events = [String]()
        let audio = MiniProgramAudioManager(
            sessionId: "unit", fileSystem: fs, assetLoader: { _, _ in nil },
            onServiceEvent: { event, _ in events.append(event) })
        defer {
            audio.teardown()
            try? FileManager.default.removeItem(at: root)
        }
        XCTAssertEqual(audio.legacyPlayerState()["status"] as? Int, 2)
        XCTAssertNil(audio.legacyPlayerState()["dataUrl"])
        for op in ["play", "pause", "stop", "seek"] {
            let result = await audio.background("operateMusicPlayer", params: ["operationType": op, "position": -1])
            XCTAssertTrue((result["errMsg"] as? String)?.hasPrefix("operateMusicPlayer:fail") == true)
        }
        let local = fs.makeTempPath(ext: "wav")
        try Data("not a recording".utf8).write(to: local.fileURL)
        var replies = [String]()
        for (event, src) in [
            ("playVoice", "https://fixture.invalid/no.mp3"), ("playVoice", local.wxPath), ("pauseVoice", ""),
            ("stopVoice", ""),
        ] {
            await audio.localVoice(event, params: ["filePath": src]) { replies.append($0) }
        }
        XCTAssertEqual(replies.count, 4)
        XCTAssertTrue(replies.allSatisfy { $0.contains(":fail") })
        XCTAssertTrue(events.isEmpty)
        XCTAssertEqual(audio.legacyPlayerState()["status"] as? Int, 2)
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({onLoad:function(){
                  const record=k=>r=>wx.setStorageSync(k,r.errMsg);
                  wx.playVoice({filePath:"wxfile://usr/missing.mp3",complete:record('playVoice')});
                  wx.pauseVoice({complete:record('pauseVoice')});wx.stopVoice({complete:record('stopVoice')});
                  wx.seekBackgroundAudio({position:3,complete:record('seekBackgroundAudio')});
                  wx.pauseBackgroundAudio({complete:record('pauseBackgroundAudio')})
                }})
                """
        ) { host in
            let keys = ["playVoice", "pauseVoice", "stopVoice", "seekBackgroundAudio", "pauseBackgroundAudio"]
            try await self.waitFor { keys.allSatisfy { self.storage(host, $0) != nil } }
            for key in keys {
                XCTAssertTrue(self.storage(host, key)?.hasPrefix(key + ":fail") == true, self.storage(host, key) ?? key)
            }
        }
    }

    func testPublicLibraryWebGL1And2CompileShadersDrawAndReadBack() async throws {
        try await runService(
            """
            function verify(type) {
              const c=wx.createOffscreenCanvas({type,width:8,height:8});
              const gl=c.getContext(type,{alpha:true,antialias:false});
              if(!gl)throw new Error("missing "+type);
              const modern=type==="webgl2";
              const vertex=modern?"#version 300 es\\nin vec2 pos;void main(){gl_Position=vec4(pos,0.,1.);}":
                  "attribute vec2 pos;void main(){gl_Position=vec4(pos,0.,1.);}";
              const fragment=modern?"#version 300 es\\nprecision mediump float;uniform vec4 fill;out vec4 px;void main(){px=fill;}":
                  "precision mediump float;uniform vec4 fill;void main(){gl_FragColor=fill;}";
              function shader(kind,src){
                const sh=gl.createShader(kind);gl.shaderSource(sh,src);gl.compileShader(sh);
                if(!gl.getShaderParameter(sh,gl.COMPILE_STATUS))throw new Error(gl.getShaderInfoLog(sh));
                return sh
              }
              const program=gl.createProgram();
              gl.attachShader(program,shader(gl.VERTEX_SHADER,vertex));gl.attachShader(program,shader(gl.FRAGMENT_SHADER,fragment));
              gl.linkProgram(program);if(!gl.getProgramParameter(program,gl.LINK_STATUS))throw new Error("failed link");
              gl.useProgram(program);
              const idx=gl.getAttribLocation(program,"pos"),buffer=gl.createBuffer();
              gl.bindBuffer(gl.ARRAY_BUFFER,buffer);
              const vertices=new Float32Array([8192,-1,-1,3,-1,-1,3,8192]);
              gl.bufferData(gl.ARRAY_BUFFER,vertices.subarray(1,7),gl.STATIC_DRAW);
              vertices.fill(7);
              gl.vertexAttribPointer(idx,2,gl.FLOAT,false,0,0);gl.enableVertexAttribArray(idx);
              gl.uniform4fv(gl.getUniformLocation(program,"fill"),new Float32Array([1,0,1,1]));
              gl.clearColor(0,0,0,1);gl.clear(gl.COLOR_BUFFER_BIT);gl.drawArrays(gl.TRIANGLES,0,3);
              const test=new Uint8Array([2,0,0,0,0,3]);
              gl.readPixels(2,2,1,1,gl.RGBA,gl.UNSIGNED_BYTE,test.subarray(1,5));put(type,Array.from(test).join(','));
              put(type+"id",gl.getParameter(gl.CURRENT_PROGRAM)===program&&gl.getParameter(gl.ARRAY_BUFFER_BINDING)===buffer);
              if(modern){
                const b=new Float32Array(6);gl.getBufferSubData(gl.ARRAY_BUFFER,0,b);
                put("sub",b.join(','))
              }
              put(type+"version",gl.getParameter(gl.VERSION).startsWith(modern?"WebGL 2":"WebGL 1"));
              put(type+"export",c.toDataURL('image/png').startsWith('data:image/png;base64,iVBOR'));
              gl.deleteBuffer(buffer);
              put(type+"error",gl.getError()+":"+gl.isBuffer(buffer));
              const bad=gl.createShader(gl.VERTEX_SHADER);gl.shaderSource(bad,"this is not glsl");gl.compileShader(bad);
              put(type+"invalid",!gl.getShaderParameter(bad,gl.COMPILE_STATUS)&&gl.getShaderInfoLog(bad).length>0)
            }
            verify("webgl");verify("webgl2")
            """,
            expected: [
                "webgl": "2,255,0,255,255,3", "webgl2": "2,255,0,255,255,3",
                "webglid": "true", "webgl2id": "true", "webglversion": "true", "webgl2version": "true",
                "webglexport": "true", "webgl2export": "true", "webglerror": "0:false", "webgl2error": "0:false",
                "webglinvalid": "true", "webgl2invalid": "true", "sub": "-1,-1,3,-1,-1,3",
            ])
    }

    func testPublicLibraryWebGLTexturesResizeAndContextIsolation() async throws {
        try await runService(
            """
            const tex=wx.createOffscreenCanvas({type:"2d",width:4,height:4}),ctx=tex.getContext('2d');
            ctx.fillStyle='#133557';ctx.fillRect(0,0,4,4);
            const c=wx.createOffscreenCanvas({type:"webgl2",width:4,height:4}),gl=c.getContext("webgl2");
            const t=gl.createTexture();gl.bindTexture(gl.TEXTURE_2D,t);
            gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,tex);
            const frame=gl.createFramebuffer();gl.bindFramebuffer(gl.FRAMEBUFFER,frame);
            gl.framebufferTexture2D(gl.FRAMEBUFFER,gl.COLOR_ATTACHMENT0,gl.TEXTURE_2D,t,0);
            put('frame',gl.checkFramebufferStatus(gl.FRAMEBUFFER)===gl.FRAMEBUFFER_COMPLETE);
            const data=new Uint8Array(4);gl.readPixels(0,0,1,1,gl.RGBA,gl.UNSIGNED_BYTE,data);
            put('transferred',data.join(','));
            gl.bindFramebuffer(gl.FRAMEBUFFER,null);gl.clearColor(0,1,1,1);gl.clear(gl.COLOR_BUFFER_BIT);
            ctx.drawImage(c,0,0);put('back',Array.from(ctx.getImageData(1,1,1,1).data).join(','));
            c.width=7;c.height=8;
            put('resized',[gl.drawingBufferWidth,gl.drawingBufferHeight,c.getContext("webgl2")===gl,gl.getError()].join(','));
            const other=wx.createOffscreenCanvas({type:'webgl2',width:4,height:4}).getContext('webgl2');
            try {other.bindTexture(other.TEXTURE_2D,t);put('foreign','accepted')}catch(e){put('foreign','rejected')}
            put('extension',Array.isArray(gl.getSupportedExtensions())&&gl.getExtension('not-a-gl-extension')===null);
            const ext=gl.getExtension('EXT_color_buffer_float');
            put('cached',ext===gl.getExtension('EXT_color_buffer_float'))
            """,
            expected: [
                "frame": "true", "transferred": "19,53,87,255", "back": "0,255,255,255",
                "resized": "7,8,true,0", "foreign": "rejected", "extension": "true", "cached": "true",
            ])
        try await withDual(
            app: """
                App({onLaunch(){
                  try {
                    const c=wx.createOffscreenCanvas({type:"webgl",width:6,height:6}),gl=c.getContext('webgl');
                    gl.clearColor(0.2,0.4,0.6,1);gl.clear(gl.COLOR_BUFFER_BIT);
                    const px=new Uint8Array(4);gl.readPixels(0,0,1,1,gl.RGBA,gl.UNSIGNED_BYTE,px);
                    wx.setStorageSync('desktop',[px.join(','),c.toDataURL().startsWith("data:image/png;base64,iVBOR")].join("|"))
                  }catch(e){wx.setStorageSync('desktop',String(e))}
                }})
                """
        ) { host in
            try await self.waitFor { self.storage(host, "desktop") != nil }
            XCTAssertEqual(self.storage(host, "desktop"), "51,102,153,255|true")
        }
    }

    func testCompiledViewExercisesRealTemplateDataAndUpdates() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({data:{message:"First"},onLoad:function(){
                  wx.setStorageSync("loaded","yes");setTimeout(()=>this.setData({message:"Updated"}),175)
                }});
                """,
            view: """
                window.__wxAppCode__["pages/index/index.wxml"]=function(env){
                  return {tag:"wx-page",attr:{},children:[{tag:"wx-view",attr:{class:"main"},children:[String(env.message?.__value__??env.message)]}]}
                };
                window.__wxAppCode__["pages/index/index.wxss"]=function(){};
                """
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            try await self.waitFor { self.storage(host, "loaded") != nil }
            try await self.waitFor { host.state.webContentReady }
            var actual: String?
            for _ in 0..<50 {
                actual = try await page.webView.evaluateJavaScript("document.body.innerText.trim()") as? String
                if actual == "Updated" { break }
                try await Task.sleep(for: .milliseconds(35))
            }
            XCTAssertEqual(actual, "Updated")
            XCTAssertTrue(host.state.webContentReady)
        }
    }

    func testSkylineFallbackHandlesRawWXMLLoopsStylesAndLiveSetData() async throws {
        let wxml = """
            <view class="main" id="profile">
              <text>{{title}}</text>
              <block wx:for="{{rows}}" wx:for-item="entry"><view wx:if="{{entry.visible}}" class="row">{{index}}:{{entry.label}}</view></block>
              <button bindtap="change" id="action">Tap</button>
            </view>
            """
        XCTAssertNotNil(MiniProgramWebRenderer.parse(wxml))
        XCTAssertNil(MiniProgramWebRenderer.parse("<wxs module=\"test\">x</wxs>"))
        XCTAssertNil(MiniProgramWebRenderer.parse("<view>{{globalThis.read()}}</view>"))
        XCTAssertNil(MiniProgramWebRenderer.parse("<!DOCTYPE x><view>x</view>"))
        XCTAssertTrue(MiniProgramWebRenderer.safeStyle("@import 'x';").isEmpty)
        XCTAssertFalse(MiniProgramWebRenderer(route: "pages/../x", root: "", requested: "skyline", config: [:]).valid)
        let config: [String: Any] = [
            "rendererOptions": ["skyline": ["defaultDisplayBlock": true, "defaultContentBox": true]]
        ]
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({data:{title:"Initial",rows:[{visible:true,label:"Alpha"},{visible:false,label:"Hidden"}]},
                      onLoad(){setTimeout(()=>this.setData({title:"Rendered", "rows[0].label":"Omega"}),130)},
                      onReady(){wx.setStorageSync("readyCount",String(Number(wx.getStorageSync("readyCount")||0)+1))},
                      change(){this.setData({title:"Clicked"})}})
                """, config: config,
            files: [
                "/pages/index/index.wxml": wxml,
                "/pages/index/index.wxss": "view.row { color: #123456; padding-left: 15rpx; }",
            ],
            routePlan: #"{"requestedRenderer":"skyline","scripts":[]}"#
        ) { host in
            let page = try XCTUnwrap(host.currentPage, host.state.errorMessage ?? "no fallback")
            try await self.waitFor { host.state.webContentReady }
            var text = ""
            for _ in 0..<60 {
                text = try await page.webView.evaluateJavaScript("document.body.innerText") as? String ?? ""
                if text.contains("Omega") { break }
                try await Task.sleep(for: .milliseconds(35))
            }
            XCTAssertTrue(text.contains("Rendered") && text.contains("0:Omega") && !text.contains("Hidden"), text)
            let details = try await page.webView.evaluateJavaScript(
                """
                (()=>{let row=document.querySelector('.row');if(!row)return document.body.innerHTML.slice(0,160);
                 let cs=getComputedStyle(row);
                 return [cs.color,cs.display,cs.boxSizing,parseFloat(cs.paddingLeft)>0,
                   document.querySelectorAll('[data-lt-skyline]').length].join('|')})()
                """)
            XCTAssertEqual(details as? String, "rgb(18, 52, 86)|block|content-box|true|1")
            XCTAssertEqual(
                host.handleSyncJSAPI(event: "getSkylineInfo", params: [:])?["isSupportSkyline"] as? Bool, false)
            let click = try await page.webView.evaluateJavaScript(
                """
                (()=>{
                  const b=document.querySelector('#action');
                  if(!b)return 'no button';
                  if(!b.__wxElement?.triggerEvent)return 'no registered element';
                  b.__wxElement.triggerEvent('tap',{x:5,y:5},{bubbles:true,composed:true});
                  return b.outerHTML.slice(0,220)
                })()
                """)
            for _ in 0..<25 {
                text = try await page.webView.evaluateJavaScript("document.body.innerText") as? String ?? ""
                if text.contains("Clicked") { break }
                try await Task.sleep(for: .milliseconds(45))
            }
            XCTAssertTrue(text.contains("Clicked"), String(describing: click))
            XCTAssertEqual(self.storage(host, "readyCount"), "1")
        }
    }

    func testSkylineWithoutTemplateDoesNotSynthesizeAReadyPage() async throws {
        try await withDual(app: "App({})", routePlan: #"{"requestedRenderer":"skyline","scripts":[]}"#) { host in
            XCTAssertFalse(host.state.webContentReady)
            XCTAssertTrue(host.state.errorMessage?.contains("Skyline") == true)
            XCTAssertNil(host.currentPage)
        }
    }
    private func transportFixture(high: Bool = false) throws -> Data {
        // One second of generated solid-color video with silent AAC. The two
        // transport streams have different resolutions and a non-zero timebase.
        let sample =
            high
            ? "G4sJIMb///19+wzF9/6Iq0OIsEL7SNPIRkRW3v+9pVvnqTRbhnvfAszShBI8yRMoCgdE/yUYDqMaBoBBbdOzoSl4QlxKLAkxnKYHNUPwaQFaBxgx0G+zeqwqyUVHl1flF8rU7F50jjdXmJoYDscvIVT9aqBPOIlkxAzATC2lhPreI2rjPVN/JGW5R67OQfj1RZ0BkttGMEkC6AFobpa1hPLgBABS/ARAhYI1pSsFv7VIQBoy3lmFxM42Z9uiE/W9tSm/uz1IsxdSWiNrEJwEQMEtbn8sPU+vnz/LQwwPzxkN4P60EYx+STjVsPQd/KyF1nJuDE8etAbQGimX7WAjz75SOeml3zspJGY35Pp5uXkFuHl6eEHKg1NLvzc1/ZKBhXz0pDFEnmlgwnoNBcdwmpqfJDxXXfOa0QApr7c8827rcdoC6n1l5C+xivrCW5ilXXgRF+J7qPpa3VXnFQlnvMtxgwXN4slnkWOCvjC1ec3EJQ=="
            : "G4sJII7TJTQ3GT+L9vvNoqbvfURDFJMoron0BRIk1WyW8KqXQEFQf95e1+fzQZ0tw92zwIqjKMMU43BA9C7BcBjVqMspqG16Lq1PiIuKJSCG0/Sgegg+LUAbACMG+q1Xj1Uluejo4rLsXJmZXYvOydYC0xgD5RcQq3410CecJDLLDMC4kBLru/foje9U/Z6k5R65OgXpXTPPgZXrWjCJAegOqK+XtYRy7wgAUvwEQLmCdaULzVcZDpCGz1LW2x1Lye15p+r7AGW3NwdpdkIqQLIOfjEAukMahGsv54+tx/DwnNAAbs/Kx9M0oxqWvOAnLfQWxLTkQesTrZPyYHbW8uxr0nO/N1JITK/J9PNy8wpw8/TwgpQHp5Z+bqr7JQML+ehOY4g8k8CEtQ0Jx3Camp8kPFdV85rQAClvrDz1bqtxHM37zMh/xTrqM29Bmn7uRVyA77Xqc/lWHVfEnfIuxg0WFIsnn1mOCfbC0GY1E+cA"
        return try XCTUnwrap(MiniProgramFileSystem.decompressBrotli(try XCTUnwrap(Data(base64Encoded: sample))))
    }

    func testTransportStreamRemuxAndMalformedPackets() async throws {
        let input = try transportFixture()
        let initialization = try MiniProgramTransportStream.convert(input, duration: 1, sequence: 1, position: 0)
        XCTAssertTrue(try MiniProgramHLS.mime(for: initialization.header).contains("mp4a.40.2"))
        let second = try MiniProgramTransportStream.convert(input, duration: 1, sequence: 2, position: 1)
        XCTAssertEqual(second.header, initialization.header)
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mp4")
        defer { try? FileManager.default.removeItem(at: url) }
        try (initialization.header + initialization.body + second.body).write(to: url)
        let asset = MiniProgramVideo.asset(url)
        let video = try await asset.loadTracks(withMediaType: .video)
        let audio = try await asset.loadTracks(withMediaType: .audio)
        let duration = try await asset.load(.duration)
        let size = try await XCTUnwrap(video.first).load(.naturalSize)
        XCTAssertEqual(size, CGSize(width: 64, height: 48))
        XCTAssertEqual(audio.count, 1)
        XCTAssertEqual(duration.seconds, 2, accuracy: 0.07)
        for index in [0, 188, 376, 564, 752] {
            var corrupt = input
            corrupt[index] = 0
            XCTAssertThrowsError(try MiniProgramTransportStream.convert(corrupt, duration: 1, sequence: 1, position: 0))
        }
        var encrypted = input
        encrypted[188 + 3] |= 0x80
        XCTAssertThrowsError(try MiniProgramTransportStream.convert(encrypted, duration: 1, sequence: 1, position: 0))
        XCTAssertThrowsError(
            try MiniProgramTransportStream.convert(input.dropLast(), duration: 1, sequence: 1, position: 0))
        XCTAssertThrowsError(
            try MiniProgramTransportStream.convert(input, duration: .infinity, sequence: 1, position: 0))
    }

    func testHLSRangesAreExactAndOnlyReuseTheSameFile() async throws {
        var metadata = MiniProgramMetadata(appId: "wx_unit")
        metadata.downloadDomains = ["media.invalid"]
        let policy = MiniProgramNetworkPolicy(metadata)
        let root = try XCTUnwrap(URL(string: "https://media.invalid/asset.m3u8"))
        let transport = try transportFixture()
        let length = transport.count
        let manifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:1
            #EXTINF:1,
            #EXT-X-BYTERANGE:\(length)@0
            together.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:1,
            #EXT-X-BYTERANGE:\(length)
            together.ts
            #EXT-X-ENDLIST
            """
        let parsed = try MiniProgramHLS.parse(Data(manifest.utf8), url: root, policy: policy)
        guard case .media(let plan) = parsed else { return XCTFail("missing list") }
        XCTAssertEqual(plan.parts.map { $0.segment.range }, [0..<length, length..<(length * 2)])
        XCTAssertTrue(plan.parts[1].reset)
        let ranges = Count()
        let stream = try await MiniProgramHLS.open(
            root, policy: policy,
            transport: { url, range in
                if url == root { return (Data(manifest.utf8), url) }
                guard let range, (0..<(length * 2)).contains(range.lowerBound), range.count == length else {
                    throw MiniProgramHLS.Failure.invalid
                }
                ranges.increment()
                return (transport, url)
            })
        guard case .segment(let next) = try await stream.next() else { return XCTFail("second segment") }
        XCTAssertTrue(stream.restart)
        XCTAssertEqual(next.dropFirst(4).prefix(4), Data("ftyp".utf8))
        XCTAssertEqual(ranges.value, 2)
        let foreign = manifest.replacingOccurrences(
            of: "together.ts\n#EXT-X-ENDLIST", with: "elsewhere.ts\n#EXT-X-ENDLIST")
        XCTAssertThrowsError(try MiniProgramHLS.parse(Data(foreign.utf8), url: root, policy: policy))
        for bad in ["-1@0", "999999999999@0", "400@\(Int.max)", "30@-1", "100"] {
            let input = manifest.replacingOccurrences(of: "\(length)@0", with: bad)
            XCTAssertThrowsError(try MiniProgramHLS.parse(Data(input.utf8), url: root, policy: policy))
        }
        XCTAssertTrue(
            MiniProgramNetworkManager.validateMediaRange(10..<20, status: 206, header: "bytes 10-19/100", bytes: 10))
        XCTAssertFalse(
            MiniProgramNetworkManager.validateMediaRange(10..<20, status: 206, header: "bytes 0-9/100", bytes: 10))
        XCTAssertFalse(
            MiniProgramNetworkManager.validateMediaRange(10..<20, status: 200, header: "bytes 10-19/100", bytes: 10))
        XCTAssertFalse(
            MiniProgramNetworkManager.validateMediaRange(10..<20, status: 206, header: "bytes 10-19/100", bytes: 11))
    }

    func testHLSQualitySwitchAndSnapshotViaXWebPlayer() async throws {
        var metadata = MiniProgramMetadata(appId: "wx_unit")
        metadata.downloadDomains = ["media.invalid"]
        let policy = MiniProgramNetworkPolicy(metadata)
        let root = try XCTUnwrap(URL(string: "https://media.invalid/master.m3u8"))
        let top = """
            #EXTM3U
            #EXT-X-STREAM-INF:CODECS="avc1.42c01e,mp4a.40.2",RESOLUTION=128x96,BANDWIDTH=900000
            hi.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=600000
            bad.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=250000,RESOLUTION=64x48
            lo.m3u8
            """
        let list = "#EXTM3U\n#EXTINF:1,\na.ts\n#EXTINF:1,\nb.ts\n#EXT-X-ENDLIST\n"
        let files = [
            "master.m3u8": Data(top.utf8), "lo.m3u8": Data(list.utf8),
            "hi.m3u8": Data(list.replacingOccurrences(of: "b.ts", with: "hi.ts").utf8),
            "bad.m3u8": Data("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128\n#EXTINF:1,\na.ts".utf8),
            "a.ts": try transportFixture(), "b.ts": try transportFixture(), "hi.ts": try transportFixture(high: true),
        ]
        let stream = try await MiniProgramHLS.open(root, policy: policy) { url in
            guard let body = files[url.lastPathComponent] else { throw MiniProgramHLS.Failure.invalid }
            return (body, url)
        }
        XCTAssertEqual(stream.selected?.bandwidth, 250000)
        do {
            try await stream.select(bitrate: 600000)
            XCTFail("encrypted selection accepted")
        } catch {}
        XCTAssertEqual(stream.selected?.bandwidth, 250000)
        try await withDual(app: "App({})") { host in
            try await self.waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            page.mediaStreams["live:34"] = stream
            let view = page.webView
            let ready = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "insertXWebLivePlayer",
                params: ["viewId": 34, "playUrl": root.absoluteString, "muteAudio": true], data: stream.takeInitial(),
                stream: stream)
            guard ready else { return XCTFail("initial TS was not accepted") }
            @MainActor func control(_ name: String, _ extra: [String: Any] = [:]) async throws -> [String: Any] {
                let response = try await view.callAsyncJavaScript(
                    """
                    return await new Promise(resolve=>WeixinJSBridge.invoke("operateXWebLivePlayer",
                      Object.assign({viewId:34,type:op},p),resolve))
                    """, arguments: ["op": name, "p": extra], in: nil, contentWorld: .page)
                return try XCTUnwrap(response as? [String: Any])
            }
            let info = try await control("getAvailableQualities")
            XCTAssertEqual((info["qualities"] as? [[String: Any]])?.count, 3)
            let unknown = try await control("switchQuality", ["bitrate": 1])
            XCTAssertTrue((unknown["errMsg"] as? String)?.contains(":fail") == true)
            let choice = try await control("switchQuality", ["bitrate": 900000])
            XCTAssertEqual(choice["bitrate"] as? Int, 900000)
            let play = try await control("play")
            XCTAssertEqual(play["errMsg"] as? String, "operateXWebLivePlayer:ok")
            try await self.waitFor { page.mediaStreams["live:34"] == nil }
            let duration = try await view.evaluateJavaScript("document.querySelector('video').buffered.end(0)")
            XCTAssertGreaterThan(duration as? Double ?? 0, 1.9)
            var decoded = false
            for _ in 0..<60 {
                if try await view.evaluateJavaScript("document.querySelector('video').videoWidth") as? Int == 128 {
                    decoded = true
                    break
                }
                try await Task.sleep(for: .milliseconds(50))
            }
            XCTAssertTrue(decoded)
            let image = try await control("snapshot")
            XCTAssertTrue(
                (image["tempImagePath"] as? String)?.hasPrefix("wxfile://tmp_") == true,
                String(describing: image["errMsg"]))
            let ended = try await control("getAvailableQualities")
            XCTAssertEqual(ended["bitrate"] as? Int,900000)
            let rejected = try await control("switchQuality",["bitrate":600000])
            XCTAssertTrue((rejected["errMsg"] as? String)?.contains(":fail") == true)
            XCTAssertEqual(page.completedMedia["live:34"]?.selected?.bandwidth,900000)
            let downgrade = try await control("switchQuality",["bitrate":250000])
            XCTAssertEqual(downgrade["bitrate"] as? Int,250000)
            let removed = await MiniProgramPageMedia.run(
                webView: view, pageId: page.webviewId, event: "removeXWebLivePlayer", params: ["viewId": 34], data: nil)
            XCTAssertTrue(removed)
        }
    }

    func testRTMPSOriginHandshakePublishAndChunking() throws {
        typealias Wire = MiniProgramRTMP
        var m = MiniProgramMetadata()
        m.tcpDomains = ["tcp://fixture.invalid:443", "tcp://sub.fixture.invalid:9810"]
        m.uploadDomains = ["https://other.invalid"]
        let policy = MiniProgramNetworkPolicy(m)
        func target(_ value: String) -> MiniProgramPublishTarget? { .init(value, policy: policy) }
        for bad in [
            "rtmp://fixture.invalid/app/key", "rtmps://other.invalid/app/name", "rtmps://fixture.invalid:444/app/key",
            "rtmps://fixture.invalid/app", "rtmps://fixture.invalid/app/key#debug",
            "rtmps://sub.fixture.invalid/app/key",
            "rtmps://user@fixture.invalid/app/key", "rtmps://fixture.invalid:/app/key",
            "rtmps://fixture.invalid/../key",
            "rtmps://fixture.invalid/live//key", "rtmps://fixture.invalid/live/%2fkey",
            "rtmps://fixture.invalid/live/\nkey",
        ] { XCTAssertNil(target(bad), bad) }
        let destination = try XCTUnwrap(target("rtmps://sub.fixture.invalid:9810/live/one/key?token=placeholder"))
        XCTAssertEqual(destination.authority, "sub.fixture.invalid:9810")
        XCTAssertEqual(destination.tcURL, "rtmps://sub.fixture.invalid:9810/live/one")
        let client = Wire(destination)
        let hello = client.hello()
        XCTAssertEqual(hello.count, 1537)
        XCTAssertThrowsError(try client.media(video: true, ms: 0, body: Data([1])))
        var welcome = Data([3]) + Data(repeating: 7, count: 1536)
        welcome.append(hello.dropFirst())
        var output: [Data] = []
        for i in stride(from: 0, to: welcome.count, by: 37) {
            output += try client.receive(welcome.dropFirst(i).prefix(37))
        }
        XCTAssertEqual(output.count, 3)
        XCTAssertEqual(output[0].count, 1536)
        XCTAssertEqual(client.phase, .connect)
        XCTAssertNotNil(output[2].range(of: Data(destination.tcURL.utf8)))
        XCTAssertNil(output[2].range(of: Data(destination.stream.utf8)))
        let connect = Wire.command(
            "_result", 1,
            [
                .object(["version": .string(String(repeating: "x", count: 360))]),
                .object(["code": .string("NetConnection.Connect.Success")]),
            ], chunkSize: 128)
        var replies = [Data]()
        for byte in connect { replies += try client.receive(Data([byte])) }
        XCTAssertEqual(replies, [Wire.command("createStream", 2, [.null])])
        let status = Wire.command(
            "onStatus", 0, [.null, .object(["code": .string("NetStream.Publish.Start")])], id: 10)
        replies = try client.receive(Wire.command("_result", 2, [.null, .number(10)]))
        XCTAssertEqual(
            replies, [Wire.command("publish", 0, [.null, .string(destination.stream), .string("live")], id: 10)])
        XCTAssertEqual(client.phase, .publish)
        XCTAssertThrowsError(try client.media(video: true, ms: 0, body: Data([1])))
        _ = try client.receive(status)
        XCTAssertEqual(client.phase, .live)
        let video = try client.media(video: true, ms: 0x1234_abcd, body: Data(repeating: 5, count: 4123))
        XCTAssertEqual(Array(video.prefix(16)), [6, 255, 255, 255, 0, 16, 27, 9, 10, 0, 0, 0, 0x12, 0x34, 0xab, 0xcd])
        XCTAssertEqual(Array(video.dropFirst(4112).prefix(5)), [0xc6, 0x12, 0x34, 0xab, 0xcd])
        XCTAssertEqual(
            Array(try client.media(video: false, ms: 12, body: Data([0xaf, 1, 0]))),
            [4, 0, 0, 12, 0, 0, 3, 8, 10, 0, 0, 0, 0xaf, 1, 0])
        let ping = Wire.packet(4, body: Data([0, 6, 1, 2, 3, 4]))
        let pong = Wire.packet(4, body: Data([0, 7, 1, 2, 3, 4]))
        let repeatPing = Data([0xc2, 0, 6, 1, 2, 3, 4])
        XCTAssertEqual(try client.receive(ping + repeatPing), [pong, pong])
        XCTAssertThrowsError(
            try client.receive(
                Wire.command(
                    "onStatus", 0,
                    [
                        .null,
                        .object(["code": .string("NetStream.Unpublish.Success")]),
                    ], id: 10)))
    }

    func testRTMPSRejectsInvalidEchoCommandsAndServerLimits() throws {
        typealias Wire = MiniProgramRTMP
        var m = MiniProgramMetadata()
        m.tcpDomains = ["tcp://fixture.invalid:443"]
        let destination = try XCTUnwrap(MiniProgramPublishTarget("rtmps://fixture.invalid/live/key", policy: .init(m)))
        let rejected = Wire(destination)
        let greeting = rejected.hello()
        var invalid = greeting + greeting.dropFirst()
        invalid[invalid.count - 1] ^= 1
        XCTAssertThrowsError(try rejected.receive(invalid))
        for bad in [
            Wire.packet(1, body: Data(repeating: 0, count: 4)), Wire.packet(1, body: Data(repeating: 255, count: 4)),
            Wire.command("_error", 1, [.null, .null]),
            Wire.command("_result", 1, [.null, .object(["code": .string("denied")])]),
            Wire.command("onStatus", 0, [.null, .object(["code": .string("NetStream.Publish.Start")])], id: 1),
            Data([0xc6]), Data([3, 0, 0, 0, 9, 255, 255, 20, 0, 0, 0, 0]),
            Wire.packet(20, channel: 3, body: Data([2, 1, 0])),
        ] {
            let client = Wire(destination)
            let echo = client.hello()
            _ = try client.receive(echo + echo.dropFirst())
            XCTAssertThrowsError(try client.receive(bad))
            XCTAssertThrowsError(try client.media(video: true, ms: 0, body: Data([1])))
        }
    }

    func testLiveEncoderAVCSequenceAndSilentAudioPacketTimes() async throws {
        let encoder = try XCTUnwrap(MiniProgramLiveVideoEncoder(width: 160, height: 96, fps: 15, bitrate: 300_000))
        XCTAssertNil(MiniProgramLiveVideoEncoder(width: 8192, height: 96, fps: 15, bitrate: 300_000))
        var pixel: CVPixelBuffer?
        XCTAssertEqual(CVPixelBufferCreate(nil, 160, 96, kCVPixelFormatType_32BGRA, nil, &pixel), kCVReturnSuccess)
        let buffer = try XCTUnwrap(pixel)
        CVPixelBufferLockBaseAddress(buffer, [])
        if let base = CVPixelBufferGetBaseAddress(buffer) {
            memset(base, 85, CVPixelBufferGetBytesPerRow(buffer) * CVPixelBufferGetHeight(buffer))
        }
        CVPixelBufferUnlockBaseAddress(buffer, [])
        let encoded = expectation(description: "H.264 key frame")
        XCTAssertTrue(
            encoder.encode(buffer, at: 0) { frame in
                defer { encoded.fulfill() }
                guard let frame, let header = frame.header else {
                    XCTFail("missing AVC sequence")
                    return
                }
                XCTAssertTrue(header.starts(with: [0x17, 0, 0, 0, 0, 1]))
                XCTAssertTrue(frame.payload.starts(with: [0x17, 1, 0, 0, 0]))
                XCTAssertGreaterThan(frame.payload.count, 9)
            })
        await fulfillment(of: [encoded], timeout: 4)
        withExtendedLifetime(encoder) {}
        for rate in [44100, 48000] {
            let input = try XCTUnwrap(
                AVAudioFormat(
                    commonFormat: .pcmFormatInt16, sampleRate: Double(rate),
                    channels: 1, interleaved: true))
            let audio = try XCTUnwrap(MiniProgramLiveAudioEncoder(input: input, start: 42))
            XCTAssertEqual(audio.header, Data([0xaf, 0, rate == 44100 ? 0x12 : 0x11, rate == 44100 ? 8 : 0x88]))
            let pcm = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: input, frameCapacity: 512))
            pcm.frameLength = 512
            memset(try XCTUnwrap(pcm.int16ChannelData?[0]), 0, 1024)
            var frames = [(UInt32, Data)]()
            for _ in 0..<24 { frames += try audio.encode(pcm) }
            XCTAssertGreaterThan(frames.count, 5)
            for (n, frame) in frames.enumerated() {
                XCTAssertEqual(Int(frame.0), 42 + n * 1024 * 1000 / rate)
                XCTAssertTrue(frame.1.starts(with: [0xaf, 1]))
                XCTAssertGreaterThan(frame.1.count, 2)
            }
        }
    }

    func testLivePusherConsentBoundariesAndLifecycle() throws {
        typealias Options = MiniProgramLiveOptions
        let insert: [String: Any] = [
            "livePusherId": 42, "position": ["left": 12, "top": 61, "width": 320, "height": 150],
            "mode": 6, "fps": 15, "devicePosition": "front", "enableCamera": true, "autopush": true,
            "pushUrl": "rtmps://fixture.invalid/live/name", "enableMic": true,
        ]
        let initial = try XCTUnwrap(Options("insertLivePusher", insert))
        XCTAssertEqual(initial.identifier as? Int, 42)
        XCTAssertTrue(initial.microphone)
        XCTAssertEqual(initial.transition(from: nil, mode: .idle, operation: nil), .broadcasting)
        XCTAssertNil(Options("insertXWebLivePusher", insert))
        let xweb = try XCTUnwrap(
            Options("insertXWebLivePusher", ["viewId": 5, "position": ["width": 300, "height": 120]]))
        XCTAssertEqual(xweb.transition(from: nil, mode: .idle, operation: nil), .preview)
        XCTAssertEqual(xweb.key, "x:5")
        XCTAssertNil(Options("updateXWebLivePusher", ["viewId": 42], previous: initial))
        func update(_ params: [String: Any]) -> Options? {
            Options("updateLivePusher", params.merging(["livePusherId": 42]) { old, _ in old }, previous: initial)
        }
        let moved = try XCTUnwrap(update(["position": ["top": 80]]))
        XCTAssertEqual(moved.camera.frame, CGRect(x: 12, y: 80, width: 320, height: 150))
        XCTAssertTrue(moved.sameCapture(as: initial, mode: .broadcasting))
        for mode in [Options.Mode.paused, .idle, .broadcasting] {
            XCTAssertEqual(moved.transition(from: initial, mode: mode, operation: nil), mode)
        }
        let muted = try XCTUnwrap(update(["muted": true]))
        XCTAssertFalse(muted.microphone)
        XCTAssertFalse(muted.sameCapture(as: initial, mode: .broadcasting))
        let changed = try XCTUnwrap(update(["pushUrl": "rtmps://fixture.invalid/live/another"]))
        XCTAssertFalse(changed.sameCapture(as: initial, mode: .broadcasting))
        let disabled = try XCTUnwrap(update(["enableCamera": false]))
        XCTAssertNil(disabled.transition(from: initial, mode: .idle, operation: "start"))
        XCTAssertEqual(disabled.transition(from: initial, mode: .broadcasting, operation: nil), .idle)
        let hidden = try XCTUnwrap(update(["hide": true]))
        XCTAssertEqual(hidden.transition(from: initial, mode: .broadcasting, operation: nil), .idle)
        XCTAssertNil(hidden.transition(from: initial, mode: .paused, operation: "resume"))
        XCTAssertNil(initial.transition(from: initial, mode: .idle, operation: "resume"))
        XCTAssertNil(initial.transition(from: initial, mode: .broadcasting, operation: "start"))
        XCTAssertEqual(initial.transition(from: initial, mode: .broadcasting, operation: "pause"), .paused)
        XCTAssertEqual(initial.transition(from: initial, mode: .paused, operation: "resume"), .broadcasting)
        XCTAssertEqual(initial.transition(from: initial, mode: .paused, operation: "stop"), .idle)
        for bad: [String: Any] in [
            ["hide": 1], ["enableMic": "true"], ["livePusherId": 43], ["fps": true],
            ["fps": 100], ["pushUrl": NSNull()], ["position": ["width": -13]], ["position": ["top": Double.infinity]],
            ["isVoip": true], ["maxBitrate": Int.max], ["devicePosition": "side"],
        ] { XCTAssertNil(update(bad)) }
    }

    func testDocumentExportFreezesOnlyOwnedFilesAndRetainsExtension() async throws {
        let manager = FileManager.default
        let root = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let files = MiniProgramFileSystem(rootDirectory: root)
        defer { try? manager.removeItem(at: root) }
        let source = files.makeTempPath(ext: "txt")
        try Data("first".utf8).write(to: source.fileURL)
        let request = try XCTUnwrap(
            MiniProgramDocumentExport(["filePath": source.wxPath, "fileName": "示例.txt"], files: files))
        let staged = try request.snapshot()
        defer { try? manager.removeItem(at: staged.deletingLastPathComponent()) }
        try Data("second".utf8).write(to: source.fileURL)
        XCTAssertEqual(try Data(contentsOf: staged), Data("first".utf8))
        XCTAssertEqual(staged.lastPathComponent, "示例.txt")
        for name in [
            "", "../renamed.txt", "a/b.txt", "a\\b.txt", ".hidden.txt", "a\u{202e}.txt", "other.jpg", "other.txt ",
        ] {
            XCTAssertNil(MiniProgramDocumentExport(["filePath": source.wxPath, "fileName": name], files: files))
        }
        for path in [
            "file:///any.txt", "wxfile://sdk/foo.txt", "wxfile://usr/../foo.txt", "wxfile://buffer/key",
            "https://fixture.invalid/any.txt", "/package.txt", "wxfile://temp/",
        ] {
            XCTAssertNil(MiniProgramDocumentExport(["filePath": path], files: files))
        }
    }

    func testImageCropLibraryScaleAndOrientedLocalPixels() async throws {
        typealias Crop = MiniProgramImageCrop
        let context = try XCTUnwrap(
            CGContext(
                data: nil, width: 96, height: 64, bitsPerComponent: 8, bytesPerRow: 0,
                space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue))
        context.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
        context.fill(CGRect(x: 0, y: 0, width: 48, height: 64))
        context.setFillColor(red: 0, green: 0, blue: 1, alpha: 1)
        context.fill(CGRect(x: 48, y: 0, width: 48, height: 64))
        let original = try XCTUnwrap(context.makeImage())
        let bytes = NSMutableData()
        let destination = try XCTUnwrap(
            CGImageDestinationCreateWithData(bytes, UTType.jpeg.identifier as CFString, 1, nil))
        CGImageDestinationAddImage(destination, original, [kCGImagePropertyOrientation: 6] as CFDictionary)
        XCTAssertTrue(CGImageDestinationFinalize(destination))
        let input = try XCTUnwrap(Crop.decode(bytes as Data))
        XCTAssertEqual(input.width, 64)
        XCTAssertEqual(input.height, 96)
        XCTAssertNil(Crop.decode(Data([0, 0, 0])))
        let crop = try XCTUnwrap(Crop(["src": "wxfile://usr/photo.jpg", "cropScale": "4:3", "width": 4, "height": 3]))
        let result = try XCTUnwrap(crop.render(input, visible: CGRect(x: 2, y: 13, width: 60, height: 45)))
        let output = try XCTUnwrap(Crop.decode(result))
        XCTAssertEqual(output.width, 60)
        XCTAssertEqual(output.height, 45)
        XCTAssertNil(crop.render(input, visible: CGRect(x: 111, y: 0, width: 35, height: 12)))
        for scale in ["16:9", "9:16", "1:1", "5:4", "4:5", "3:4"] {
            XCTAssertNotNil(Crop(["src": "/icon.jpg", "cropScale": scale]))
        }
        for bad in [
            ["src": "https://fixture.invalid/image.png"], ["src": "../not-local"],
            ["src": "a.png", "cropScale": "5:0"], ["src": "a.png", "width": 1, "height": true],
            ["src": "a.png", "width": 1, "height": 1, "cropScale": "3:4"],
        ] as [[String: Any]] { XCTAssertNil(Crop(bad)) }
    }

    func testHostPreflightAndPageAPIsUseTheActualOwner() async throws {
        var metadata = MiniProgramMetadata()
        metadata.requestDomains = ["https://fixture.invalid"]
        metadata.wsRequestDomains = ["wss://ws.fixture.invalid:9443"]
        let policy = MiniProgramNetworkPolicy(metadata)
        for (api, url, allow) in [
            ("websocket", "wss://ws.fixture.invalid:9443/ws", true),
            ("websocket", "wss://ws.fixture.invalid/ws", false),
            ("request", "https://fixture.invalid/path?q=1", true),
            ("uploadFile", "https://fixture.invalid/path", false),
            ("download", "https://fixture.invalid/foo", false), ("request", "http://localhost/", false),
        ] {
            let row = policy.check(["api": api, "url": url])
            XCTAssertEqual(row["isInDomainList"] as? Bool, allow)
            XCTAssertEqual(row["isInLAN"] as? Bool, false)
            XCTAssertEqual(row["isLocalHost"] as? Bool, url.contains("localhost"))
        }
        XCTAssertNil(policy.check(["api": "invalid", "url": "wss://ws.fixture.invalid:9443"])["isInDomainList"])
        try await withDual(app: "App({});") { host in
            let page = try XCTUnwrap(host.currentPage)
            let info = host.handleSyncJSAPI(event: "getSystemInfoAsync", params: [:])
            XCTAssertEqual(info?["errMsg"] as? String, "getSystemInfoAsync:ok")
            XCTAssertNotNil(info?["windowWidth"])
            let results = try await page.webView.callAsyncJavaScript(
                """
                const call=(name,options)=>new Promise(resolve=>WeixinJSBridge.invoke(name,options,resolve));
                const network=await call("checkNetworkAPIURL",{api:"websocket",url:"wss://fixture.invalid/endpoint"});
                const disabled=await call("disableScrollBounce",{disable:true});
                const style=document.documentElement.style.overscrollBehaviorY;
                const enabled=await call("disableScrollBounce",{disable:false});
                const bad=await call("disableScrollBounce",{disable:"false"});
                const rotation=await call("setPageOrientation",{orientation:"unknown"});
                const hidden=await call("openSystemSetting",{type:"other"});
                return [network.errMsg,network.isInDomainList,disabled.errMsg,style,enabled.errMsg,
                    document.documentElement.style.overscrollBehaviorY==="none",
                    bad.errMsg.includes(":fail"),rotation.errMsg.includes(":fail"),hidden.errMsg.includes(":fail")].join("|");
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(
                results as? String,
                "checkNetworkAPIURL:ok|false|disableScrollBounce:ok|none|disableScrollBounce:ok|false|true|true|true")
        }
    }

    func testSkylineConditionalBranchesCommentsAndNamespacedTap() async throws {
        let template = """
            <!-- ordinary package comment -->
            <view wx:if="{{first}}">First</view>
            <view wx:elif="{{next}}">Second</view>
            <view wx:else>Last</view>
            <block wx:for="{{pairs}}" wx:for-index="name" wx:for-item="entry">
               <text>{{name}}={{entry}}</text>
            </block>
            <button bind:tap="change" id="next">Next</button>
            """
        XCTAssertNotNil(MiniProgramWebRenderer.parse(template))
        for bad in [
            "<view wx:else>orphan</view>", "<view wx:if=\"{{condition}}\" wx:else/>",
            "<view bind:tap=\"x\" bindtap=\"y\"/>", "<view wx:for-item=\"__proto__\"/>",
            "<!-- unfinished", "<!-- a --><!DOCTYPE x><text>test</text>", "<view onclick=\"bad\"/>",
        ] {
            XCTAssertNil(MiniProgramWebRenderer.parse(bad))
        }
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({data:{first:false,next:true,pairs:{key:"Value"}},change(){this.setData({next:false})}})
                """, files: ["/pages/index/index.wxml": template],
            routePlan: #"{"requestedRenderer":"skyline","scripts":[]}"#
        ) { host in
            try await self.waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            let initial = try await page.webView.evaluateJavaScript("document.body.innerText") as? String ?? ""
            XCTAssertTrue(initial.contains("Second") && initial.contains("key=Value"), initial)
            XCTAssertFalse(initial.contains("First") || initial.contains("Last"), initial)
            _ = try await page.webView.evaluateJavaScript(
                """
                document.querySelector('#next').__wxElement.triggerEvent('tap',{x:10,y:5},{bubbles:true,composed:true});void 0
                """)
            var updated = ""
            for _ in 0..<20 {
                updated = try await page.webView.evaluateJavaScript("document.body.innerText") as? String ?? ""
                if updated.contains("Last") { break }
                try await Task.sleep(for: .milliseconds(45))
            }
            XCTAssertTrue(updated.contains("Last") && !updated.contains("Second"), updated)
        }
    }

    func testSelectorQueryReturnsBoundWebGLNodeOnRenderedPage() async throws {
        try await exerciseCanvasBinding(phoneView: false)
    }

    func testPhoneViewCanvasBinding() async throws {
        try await exerciseCanvasBinding(phoneView: true)
    }

    private func exerciseCanvasBinding(phoneView: Bool) async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({data:{show:true},drop(){this.setData({show:false})},onReady(){setTimeout(()=>{
                  const log=s=>wx.setStorageSync("selectorGL",String(s));
                  try{
                    wx.createSelectorQuery().select('#surface').fields({node:true,size:true}).exec(result=>{
                      try{
                        const c=result[0]?.node;
                        if(!c)return log('missing node');
                        c.width=18;c.height=12;
                        const gl=c.getContext('webgl');
                        if(!gl)return log('missing gl');
                        gl.clearColor(1,0,1,1);gl.clear(gl.COLOR_BUFFER_BIT);
                        const data=new Uint8Array(4);gl.readPixels(1,1,1,1,gl.RGBA,gl.UNSIGNED_BYTE,data);
                        log([c.width,c.height,...data].join(','));
                        wx.createSelectorQuery().select('#flat').fields({node:true}).exec(nodes=>{
                          const c2=nodes[0].node;c2.width=15;c2.height=9;
                          const g=c2.getContext('2d');g.fillStyle='#33aa44';g.fillRect(0,0,15,9)
                        })
                      }catch(e){log(e)}
                    })
                  }catch(e){log(e)}
                },190)}})
                """,
            view: "void 0;",
            files: [
                "/pages/index/index.wxml": """
                <button id="drop" bindtap="drop">Remove</button>
                <block wx:if="{{show}}">
                  <canvas id="surface" type="webgl" style="width:120px;height:80px;"/>
                  <canvas id="flat" type="2d" style="width:120px;height:80px;"/>
                </block>
                """
            ], routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: phoneView
        ) { host in
            for _ in 0..<45 {
                if self.storage(host, "selectorGL") != nil { break }
                try await Task.sleep(for: .milliseconds(55))
            }
            let page = try XCTUnwrap(host.currentPage)
            XCTAssertEqual(self.storage(host, "selectorGL"), "18,12,255,0,255,255")
            var pixels = ""
            for _ in 0..<30 {
                if phoneView {
                    // iOS surfaces are painted through the canvas manager rather than DOM canvas tags.
                    pixels = page.canvasLinks.keys.compactMap { id -> String? in
                        guard let image = page.canvasManager.snapshot(id),
                            let pixel = page.canvasManager.getImageData(id: id, x: 1, y: 1, width: 1, height: 1)
                        else { return nil }
                        return "\(image.width),\(image.height)," + pixel.map(String.init).joined(separator: ",")
                    }.sorted(by: >).joined(separator: "|")
                } else {
                    pixels =
                        try await page.webView.evaluateJavaScript(
                            """
                            Array.from(document.querySelectorAll('wx-canvas canvas'), c=>{
                              const g=c.getContext('2d'),pixel=g?.getImageData(1,1,1,1).data||[];
                              return [c.width,c.height,...pixel].join(',')
                            }).join('|')
                            """) as? String ?? "-"
                }
                if pixels == "18,12,255,0,255,255|15,9,51,170,68,255" { break }
                try await Task.sleep(for: .milliseconds(45))
            }
            let ids = phoneView ? Array(page.canvasLinks.keys) : Array(page.domCanvases)
            XCTAssertEqual(ids.count, 2)
            XCTAssertEqual(
                pixels, "18,12,255,0,255,255|15,9,51,170,68,255",
                "canvas=\(ids), logs=\(host.state.diagnosticLogs.suffix(6))")
            _ = try await page.webView.evaluateJavaScript(
                """
                document.querySelector('#drop').__wxElement.triggerEvent('tap',{x:10,y:5},{bubbles:true,composed:true});void 0
                """)
            try await self.waitFor { page.domCanvases.isEmpty && page.canvasLinks.isEmpty }
            for id in ids {
                XCTAssertNil(page.canvasLinks[id])
                XCTAssertNil(page.canvasManager.instance(id))
            }
        }
    }

    func testRenderedLivePlayerContextPlaysAndSnapshotsLocalVideo() async throws {
        try await exerciseLivePlayer(phoneView: false)
    }

    func testPhoneViewLivePlayer() async throws {
        try await exerciseLivePlayer(phoneView: true)
    }

    private func exerciseLivePlayer(phoneView: Bool) async throws {
        let video = try await silentVideo()
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({data:{show:true},state(e){if(e.detail.code===2004) wx.setStorageSync("playing","yes")},
                  problem(e){wx.setStorageSync("lpWarn",JSON.stringify(e.detail))},
                  onReady(){setTimeout(()=>{
                    const store=v=>wx.setStorageSync('lpResult',String(v));
                    try {
                      const ctx=wx.createLivePlayerContext("live",this);
                      const fail=e=>store(e.errMsg);
                      ctx.play({fail,success:()=>ctx.snapshot({fail,success:r=>{
                        const p=r.tempImagePath||r.tempFilePath;
                        ctx.stop({fail,success:()=>{store(p);this.setData({show:false})}})
                      }})})
                    } catch(e){store(e)}
                  },240)}
                })
                """,
            view: "void 0;",
            files: [
                "/pages/index/index.wxml": """
                <view>Player</view>
                <live-player wx:if="{{show}}" id="live" src="/fixture.mp4" mode="live" muted="{{true}}"
                  bindstatechange="state" binderror="problem" style="width:160px;height:96px;"/>
                """
            ], assets: ["/fixture.mp4": video], routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: phoneView
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            for _ in 0..<55 {
                if self.storage(host, "lpResult") != nil { break }
                try await Task.sleep(for: .milliseconds(65))
            }
            let result = self.storage(host, "lpResult") ?? ""
            let layout = try await page.webView.evaluateJavaScript("document.body.innerHTML.slice(0,670)") as? String
            XCTAssertTrue(
                result.hasPrefix("wxfile://"),
                "result=\(result),warning=\(self.storage(host,"lpWarn") ?? "-"), layout=\(layout ?? "-"),logs=\(host.state.diagnosticLogs.suffix(5))"
            )
            if result.hasPrefix("wxfile://") {
                try await self.waitFor { self.storage(host, "playing") == "yes" }
                let bytes = await host.loadMediaData(result)
                XCTAssertEqual(bytes.flatMap(MiniProgramImageCodec.mime), "image/png")
                var count = 1
                for _ in 0..<20 {
                    count = try await page.webView.evaluateJavaScript("window.__ltPageVideos?.size||0") as? Int ?? -1
                    if count == 0 { break }
                    try await Task.sleep(for: .milliseconds(40))
                }
                XCTAssertEqual(count, 0)
            }
        }
    }

    func testLocalHLSChecksFolderTrackAndSegmentBoundaries() async throws {
        let sample = try transportFixture()
        let pair = try MiniProgramTransportStream.convert(sample, duration: 1, sequence: 1, position: 0)
        XCTAssertNoThrow(try MiniProgramHLS.validateFragment(pair.body))
        XCTAssertThrowsError(try MiniProgramHLS.validateFragment(Data(pair.body.dropLast())))
        XCTAssertThrowsError(try MiniProgramHLS.validateFragment(Data("junkmoofxxxxmdat0000".utf8)))
        XCTAssertThrowsError(try MiniProgramHLS.mime(for: Data("junkftypmoovavc1avcC\u{1}1234".utf8)))
        var damaged = pair.header
        let avc = try XCTUnwrap(damaged.range(of: Data("avcC".utf8)))
        damaged.replaceSubrange(avc.lowerBound - 4..<avc.lowerBound, with: [255, 255, 255, 255])
        XCTAssertThrowsError(try MiniProgramHLS.mime(for: damaged))
        for base in ["/assets/", "wxfile://usr/streams/"] {
            let manifest = "#EXTM3U\n#EXTINF:1,\nchunk.ts\n#EXT-X-ENDLIST"
            let stream = try await MiniProgramHLS.openLocal(base + "index.m3u8") { path in
                if path == base + "index.m3u8" { return Data(manifest.utf8) }
                return path == base + "chunk.ts" ? sample : nil
            }
            XCTAssertEqual(stream.takeInitial(), pair.header + pair.body)
            guard case .end = try await stream.next() else { return XCTFail("missing end") }
            for leak in [
                "../private/raw.ts", "wxfile://sdk/private", "https://fixture.invalid/chunk.ts",
                "file:///wrong", "//other.invalid/out.ts", "%2e%2e/secret", "chunk.ts?token=key",
            ] {
                do {
                    _ = try await MiniProgramHLS.openLocal(base + "index.m3u8") { path in
                        if path != base + "index.m3u8" {
                            XCTFail("unexpected asset read")
                            return sample
                        }
                        return Data(manifest.replacingOccurrences(of: "chunk.ts", with: leak).utf8)
                    }
                    XCTFail("accepted \(leak)")
                } catch MiniProgramHLS.Failure.origin {}
            }
        }
    }

    func testRenderedLivePlayerReadsLocalTSPlaylistThroughThePageBridge() async throws {
        let sample = try transportFixture()
        let manifest = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\na.ts\n#EXTINF:1,\nb.ts\n#EXT-X-ENDLIST"
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({state(e){if(e.detail.code===2004)wx.setStorageSync("tsPage","playing")},
                  onReady(){setTimeout(()=>{
                    wx.createLivePlayerContext('source',this).play({fail:e=>wx.setStorageSync("tsPage",e.errMsg)})
                  },260)}
                })
                """,
            files: [
                "/pages/index/index.wxml": """
                <view>Local HLS</view>
                <live-player id="source" src="/test/stream.m3u8" muted="{{true}}" mode="live"
                  bindstatechange="state" style="width:160px;height:96px;"/>
                """, "/test/stream.m3u8": manifest,
            ], assets: ["/test/a.ts": sample, "/test/b.ts": sample],
            routePlan: #"{"requestedRenderer":"skyline","scripts":[]}"#
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            var result = ""
            for _ in 0..<65 {
                result =
                    try await page.webView.evaluateJavaScript(
                        """
                        (()=>{const v=document.querySelector('video[data-lt-media]');
                          return v&&v.buffered.length?[v.videoWidth,v.videoHeight,v.buffered.end(0)>1.8].join(','):""})()
                        """) as? String ?? ""
                if result == "64,48,true", self.storage(host, "tsPage") == "playing" { break }
                try await Task.sleep(for: .milliseconds(70))
            }
            XCTAssertEqual(result, "64,48,true", String(describing: host.state.diagnosticLogs.suffix(5)))
            XCTAssertEqual(self.storage(host, "tsPage"), "playing")
        }
    }

    func testRenderedPusherForwardsTheNativeIdentifiersWithoutOpeningDevices() async throws {
        try await exercisePusherBinding(phoneView: false)
    }

    func testPhoneViewPusherBinding() async throws {
        try await exercisePusherBinding(phoneView: true)
    }

    private func exercisePusherBinding(phoneView: Bool) async throws {
        // Capture only the offline fixture's component request. No microphone,
        // camera or destination is configured, and macOS must reject capture.
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({failure(e){wx.setStorageSync("pusherError",String(e.detail.errMsg))}})
                """,
            view: """
                (()=>{
                  const bridge=window.WeixinJSBridge,invoke=bridge.invoke;
                  bridge.invoke=function(name,args,...rest){
                    if(/^insert(XWeb)?LivePusher$/.test(name)) {
                      const p=typeof args==="string"?JSON.parse(args):args;
                      window.__fixturePusher={event:name,body:JSON.parse(JSON.stringify(p))};
                    }
                    return invoke.call(this,name,args,...rest)
                  }
                })()
                """,
            files: [
                "/pages/index/index.wxml": """
                <view>Capture disabled</view>
                <live-pusher id="push" enable-camera="{{false}}" enable-mic="{{false}}"
                  autopush="{{false}}" binderror="failure" style="width:214px;height:136px;" />
                """
            ],
            routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: phoneView
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            var captured: [String: Any]?
            for _ in 0..<38 {
                captured = try await page.webView.evaluateJavaScript("window.__fixturePusher||null") as? [String: Any]
                if captured != nil { break }
                try await Task.sleep(for: .milliseconds(55))
            }
            let event = try XCTUnwrap(captured?["event"] as? String)
            let body = try XCTUnwrap(captured?["body"] as? [String: Any])
            let options = try XCTUnwrap(MiniProgramLiveOptions(event, body), String(describing: body))
            XCTAssertFalse(options.microphone)
            XCTAssertFalse(options.mic)
            XCTAssertTrue(options.muted)
            XCTAssertFalse(options.enabled)
            XCTAssertEqual(options.transition(from: nil, mode: .idle, operation: nil), .idle)
            XCTAssertNotNil(options.identifier as? Int)
            XCTAssertTrue(options.url.isEmpty)
            XCTAssertNil(host.state.hostConsent)
            try await self.waitFor { self.storage(host, "pusherError")?.contains("unavailable") == true }
        }
    }

    func testRawTemplateOnlySuppliesTrustedMediaOriginsAndComponentKeys() async throws {
        var metadata = MiniProgramMetadata()
        metadata.downloadDomains = ["https://assets.invalid:9443", "*.invalid"]
        let policy = MiniProgramNetworkPolicy(metadata)
        XCTAssertEqual(policy.pageDownloadOrigins, ["https://assets.invalid:9443"])
        let renderer = MiniProgramWebRenderer(
            route: "pages/start", root: "", requested: "skyline", config: [:], policy: policy)
        let template = """
            <scroll-view scroll-y data-id="example" aria-label="Item">
              <image src="{{photo}}" />
              <canvas canvas-id="sample" />
            </scroll-view>
            """
        let tree = try XCTUnwrap(MiniProgramWebRenderer.parse(template))
        XCTAssertNil(MiniProgramWebRenderer.parse("<button open-type=\"share\"/>"))
        XCTAssertNil(MiniProgramWebRenderer.parse("<button openType=\"share\"/>"))
        XCTAssertNil(MiniProgramWebRenderer.parse("<view hover-class=\"one\" hoverClass=\"two\"/>"))
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        let view = WKWebView(frame: CGRect(x: 0, y: 0, width: 64, height: 64), configuration: configuration)
        defer { view.stopLoading() }
        _ = try await view.evaluateJavaScript("window.__wxAppCode__=Object.create(null);void 0")
        let activated = try await renderer.activate(in: view, template: tree)
        XCTAssertTrue(activated)
        // Evaluate only the virtual tree. No <image> or network request is created.
        let result = try await view.callAsyncJavaScript(
            """
            const virtual=photo=>window.__wxAppCode__["pages/start.wxml"]({photo}).children[0];
            const root=virtual("wxfile://usr/local.png");
            const paths=["https://assets.invalid:9443/a.png","https://assets.invalid/a.png",
              "https://other.invalid/a.png","https://user@assets.invalid:9443/a.png","//assets.invalid:9443/a",
              "file:///private/a","wxfile://usr/local.png","/assets/local.png"];
            return [root.attr.scrollY,root.attr["data-id"],root.attr["aria-label"],root.children[1].attr.canvasId,
              ...paths.map(p=>virtual(p).children[0].attr.src||"-")].join("|")
            """, arguments: [:], in: nil, contentWorld: .page)
        XCTAssertEqual(
            result as? String,
            "true|example|Item|sample|https://assets.invalid:9443/a.png|-|-|-|-|-|wxfile://usr/local.png|/assets/local.png"
        )
    }

    func testHLSRandomSeekRollbackAndEOFReplayKeepTheRightCursor() async throws {
        let sample = try transportFixture()
        let list =
            "#EXTM3U\n#EXT-X-TARGETDURATION:1\n" + (0..<65).map { "#EXTINF:1,\n\($0).ts\n" }.joined() + "#EXT-X-ENDLIST"
        let media = Dictionary(uniqueKeysWithValues: (0..<65).map { ("/media/\($0).ts", sample) })
        let bytes = Data(list.utf8)
        let original = try await MiniProgramHLS.openLocal("/media/a.m3u8") { path in
            path.hasSuffix("m3u8") ? bytes : media[path]
        }
        XCTAssertEqual(original.duration, 65)
        for invalid in [-1.0, 66.0, .infinity, .nan] {
            do { _ = try await original.positioned(at: invalid); XCTFail("invalid seek") } catch MiniProgramHLS.Failure
                .invalid
            {}
        }
        let candidate = try await original.positioned(at: 62.5)
        XCTAssertEqual(candidate.startOffset, 62)
        XCTAssertEqual(candidate.initialTime, 62.5)
        guard case .segment = try await original.next() else { return XCTFail("original cursor was moved") }
        let damaged = Data([0, 0, 0, 16]) + Data("ftypisom0000".utf8)
        try await withDual(
            app: "App({})", files: ["/media/a.m3u8": list],
            assets: media.merging(["/media/fail.mp4": damaged]) { _, x in x }
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            @MainActor func call(_ event: String, _ p: [String: Any]) async throws -> String {
                let value = try await page.webView.callAsyncJavaScript(
                    """
                    return await new Promise(resolve=>WeixinJSBridge.invoke(name,{...parameters,videoPlayerId:78},r=>resolve(r.errMsg)))
                    """, arguments: ["name": event, "parameters": p], in: nil, contentWorld: .page)
                return try XCTUnwrap(value as? String)
            }
            let first = try await call("insertVideoPlayer", ["src": "/media/a.m3u8", "muted": true])
            XCTAssertEqual(first, "insertVideoPlayer:ok")
            let old = try XCTUnwrap(page.mediaStreams["video:78"])
            _ = try await page.webView.evaluateJavaScript("window.oldVideo=document.querySelector('video');void 0")
            let failed = try await call("updateVideoPlayer", ["src": "/media/fail.mp4"])
            XCTAssertTrue(failed.contains(":fail"))
            let survived = try await page.webView.evaluateJavaScript(
                """
                document.querySelectorAll('video').length===1 && oldVideo===document.querySelector('video') &&
                    !!oldVideo.buffered.length && window.__ltPageStages.size===0
                """)
            XCTAssertTrue(survived as? Bool == true)
            XCTAssertTrue(page.mediaStreams["video:78"] === old)
            let buffered = try await call("operateVideoPlayer", ["type": "seek", "data": [0.25, "accurate"]])
            XCTAssertEqual(buffered, "operateVideoPlayer:ok")
            XCTAssertTrue(page.mediaStreams["video:78"] === old)
            let reset = try await call("operateVideoPlayer", ["type": "stop"])
            XCTAssertEqual(reset, "operateVideoPlayer:ok")
            XCTAssertTrue(page.mediaStreams["video:78"] === old)
            let sought = try await call("operateVideoPlayer", ["type": "seek", "data": [63.35, "accurate"]])
            XCTAssertEqual(sought, "operateVideoPlayer:ok")
            let current = try XCTUnwrap(page.mediaStreams["video:78"])
            XCTAssertNotEqual(current.token, old.token)
            let observed = try await page.webView.evaluateJavaScript(
                """
                (()=>{const v=document.querySelector('video');return [v.currentTime,v.buffered.start(0),v.buffered.end(0),v.duration]})()
                """)
            let timings = try XCTUnwrap(observed as? [Double])
            XCTAssertEqual(timings[0], 63.35, accuracy: 0.08)
            XCTAssertEqual(timings[1], 63, accuracy: 0.1)
            XCTAssertEqual(timings[3], 65, accuracy: 0.12)
            let played = try await call("operateVideoPlayer", ["type": "play"])
            XCTAssertEqual(played, "operateVideoPlayer:ok")
            try await self.waitFor { page.completedMedia["video:78"] != nil }
            let replay = try await call("operateVideoPlayer", ["type": "seek", "data": [2.25]])
            XCTAssertEqual(replay, "operateVideoPlayer:ok")
            XCTAssertEqual(page.mediaStreams["video:78"]?.initialTime, 2.25)
            let removed = try await call("removeVideoPlayer", [:])
            XCTAssertEqual(removed, "removeVideoPlayer:ok")
            XCTAssertTrue(page.mediaStreams.isEmpty && page.completedMedia.isEmpty)
        }
    }

    func testLiveRecoveryAndVideoPressureAreBoundedAndDoNotChangeGrants() throws {
        typealias Options = MiniProgramLiveOptions
        let original = try XCTUnwrap(
            Options(
                "insertLivePusher",
                [
                    "livePusherId": 20,
                    "pushUrl": "rtmps://fixture.invalid/live/first", "position": ["width": 200, "height": 100],
                    "minBitrate": 500, "maxBitrate": 1000, "enableMic": true, "autopush": true,
                ]))
        func update(_ input: [String: Any]) -> Options? {
            Options("updateLivePusher", input.merging(["livePusherId": 20]) { v, _ in v }, previous: original)
        }
        let move = try XCTUnwrap(update(["position": ["top": 51], "needAudioVolume": true, "beauty": 3]))
        XCTAssertTrue(move.preservesRequest(original))
        XCTAssertTrue(move.needsVolume)
        XCTAssertEqual(move.minimumBitrate, 500_000)
        XCTAssertFalse(try XCTUnwrap(update(["muted": true])).preservesRequest(original))
        XCTAssertFalse(try XCTUnwrap(update(["hide": true])).preservesRequest(original))
        XCTAssertFalse(try XCTUnwrap(update(["devicePosition": "back"])).preservesRequest(original))
        XCTAssertFalse(
            try XCTUnwrap(update(["pushUrl": "rtmps://fixture.invalid/live/new"])).preservesRequest(original))
        XCTAssertNil(update(["maxBitrate": 400]))
        XCTAssertNil(update(["beauty": 10]))
        XCTAssertNil(update(["whiteness": true]))
        XCTAssertNil(Options.microphoneLevel(true))
        XCTAssertNil(Options.microphoneLevel(Double.nan))
        XCTAssertNil(Options.microphoneLevel(1.01))
        XCTAssertEqual(Options.microphoneLevel(0.5), 0.5)
        var rates = MiniProgramLiveBitrate(move)
        rates.update(backlog: 120_000, dropped: false, apply: { _ in false })
        XCTAssertEqual(rates.current, 1_000_000)
        for _ in 0..<10 { rates.update(backlog: 120_000, dropped: false, apply: { _ in true }) }
        XCTAssertEqual(rates.current, 500_000)
        rates.update(backlog: 0, dropped: false, apply: { _ in true })
        XCTAssertEqual(rates.current, 500_000)
        for _ in 0..<20 { rates.update(backlog: 0, dropped: false, apply: { _ in true }) }
        XCTAssertEqual(rates.current, 1_000_000)
        var recovery = MiniProgramLiveRecovery()
        XCTAssertNil(recovery.nextDelay())
        recovery.published()
        XCTAssertEqual(recovery.nextDelay(), 1)
        recovery.published()
        XCTAssertEqual(recovery.nextDelay(), 3)
        recovery.published()
        XCTAssertNil(recovery.nextDelay())
    }

    func testLiveEffectsPreviewAndMicrophoneSilenceWithoutDevice() throws {
        let options = try XCTUnwrap(
            MiniProgramLiveOptions(
                "insertLivePusher",
                [
                    "livePusherId": 12, "position": ["width": 240, "height": 160],
                    "beauty": 3, "whiteness": 4, "localMirror": "disable",
                ]))
        XCTAssertFalse(options.mirroredPreview)
        let effects = MiniProgramLiveEffects()
        var input: CVPixelBuffer?
        XCTAssertEqual(CVPixelBufferCreate(nil, 160, 96, kCVPixelFormatType_32BGRA, nil, &input), kCVReturnSuccess)
        let pixel = try XCTUnwrap(input)
        CVPixelBufferLockBaseAddress(pixel, [])
        memset(CVPixelBufferGetBaseAddress(pixel), 128, CVPixelBufferGetBytesPerRow(pixel) * 96)
        CVPixelBufferUnlockBaseAddress(pixel, [])
        let filtered = try XCTUnwrap(effects.process(pixel, options: options))
        XCTAssertFalse(pixel === filtered)
        let frame = try XCTUnwrap(MiniProgramLiveEffects.displaySample(for: filtered, timestamp: .zero))
        XCTAssertTrue(CMSampleBufferDataIsReady(frame))
        XCTAssertEqual(CVPixelBufferGetWidth(try XCTUnwrap(CMSampleBufferGetImageBuffer(frame))), 160)
        let encoder = try XCTUnwrap(MiniProgramLiveVideoEncoder(width: 160, height: 96, fps: 15, bitrate: 300_000))
        XCTAssertTrue(encoder.setBitrate(240_000))
        XCTAssertFalse(encoder.setBitrate(0))
        for common: AVAudioCommonFormat in [.pcmFormatInt16, .pcmFormatFloat32, .pcmFormatInt32] {
            for interleaved in [true, false] {
                let format = try XCTUnwrap(
                    AVAudioFormat(commonFormat: common, sampleRate: 44_100, channels: 2, interleaved: interleaved))
                let buffer = try XCTUnwrap(AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 20))
                buffer.frameLength = 20
                for channel in UnsafeMutableAudioBufferListPointer(buffer.mutableAudioBufferList) {
                    memset(channel.mData, 0, Int(channel.mDataByteSize))
                }
                XCTAssertEqual(MiniProgramLiveAudioEncoder.apply(gain: 0.5, to: buffer), 0)
                XCTAssertNil(MiniProgramLiveAudioEncoder.apply(gain: -1, to: buffer))
            }
        }
    }

    func testSkylinePackageLinksLocalImportsDataOnlyComponentsAndPureWXS() async throws {
        let source = """
            <wxs module="price" src="../../helpers/price.wxs"/>
            <wxs module="tag">module.exports.small=function(v){return v < 3 && v > 0 ? 'small' : 'big';};</wxs>
            <import src="../../shared/row.wxml" />
            <include src="./header.wxml" />
            <block wx:for="{{rows}}">
              <template is="cell" data="{{...item, n:index + 1, cost:price.double(item.qty)}}"/>
            </block>
            <tile-box main-text="{{rows[active].title + ':' + tag.small(rows[active].qty)}}">
              <text slot="badge">{{(active === 0 || active === 1) && ready ? 'ready' : 'wait'}}</text>
              <text>{{'slot-' + (active+1)}}</text>
            </tile-box>
            <text wx:if="{{active &lt; rows.length && !disabled}}">{{missing ?? 'none'}}</text>
            <button id="next" bind:tap="next">Next</button>
            """
        try await withDual(
            app: """
                  App({});
                  __wxRoute="pages/index/index";__wxRouteBegin=true;
                  Page({data:{active:0,ready:true,rows:[{title:"First",qty:2},{title:"Second",qty:5}]},
                    next(){this.setData({active:1,"rows[1].qty":6})}})
                """,
            files: [
                "/pages/index/index.wxml": source,
                "/pages/index/index.json": #"{"usingComponents":{"tile-box":"../../components/tile/index"}}"#,
                "/pages/index/header.wxml": "<text class=\"heading\">Total: {{rows.length}}</text>",
                "/helpers/price.wxs": "function twice(v){return 2*v;} module.exports={double:twice};",
                "/shared/row.wxml": #"<template name="cell"><view>{{n}}:{{title}}={{cost}}</view></template>"#,
                "/components/tile/index.wxml": #"<text class="tile">{{mainText}}</text><slot name="badge"/><slot/>"#,
                "/components/tile/index.wxss": ".tile { color:#765432; }",
                "/pages/index/index.wxss": "@import '../../shared/header.wxss';",
                "/shared/header.wxss": "text.heading { color:#123456; }",
            ], routePlan: #"{"requestedRenderer":"skyline","scripts":[]}"#
        ) { host in
            let page = try XCTUnwrap(host.currentPage, host.state.errorMessage ?? "missing page")
            try await self.waitFor { host.state.webContentReady }
            func contents(_ needle: String) async throws -> String {
                var value = ""
                for _ in 0..<32 {
                    value = try await page.webView.evaluateJavaScript("document.body.innerText") as? String ?? ""
                    if value.contains(needle) { break }
                    try await Task.sleep(for: .milliseconds(45))
                }
                return value
            }
            let first = try await contents("First:small")
            for label in ["Total: 2", "1:First=4", "2:Second=10", "First:small", "ready", "slot-1", "none"] {
                XCTAssertTrue(first.contains(label), first)
            }
            let colors =
                try await page.webView.evaluateJavaScript(
                    """
                      ['.heading','.tile'].map(s=>getComputedStyle(document.querySelector(s)).color).join('|')
                    """) as? String
            XCTAssertEqual(colors, "rgb(18, 52, 86)|rgb(118, 84, 50)")
            _ = try await page.webView.evaluateJavaScript(
                "document.getElementById('next').__wxElement.triggerEvent('tap',{x:7,y:8},{bubbles:true,composed:true});void 0"
            )
            let second = try await contents("Second:big")
            for label in ["Second:big", "slot-2", "2:Second=12"] { XCTAssertTrue(second.contains(label), second) }
        }
    }

    func testSkylineBindingAndPackageRejectionsAreBounded() async throws {
        for bad in [
            "window", "foo.constructor", "eval('x')", "data['__proto__']", "a=1", "missing.test(1)",
            "rows[0].prototype", "a ? b : ", String(repeating: "!", count: 100) + "x",
        ] {
            XCTAssertNil(MiniProgramWebRenderer.parse("<view>{{" + bad + "}}</view>"), bad)
        }
        for source in [
            "module.exports.x=function(v){return document.cookie}",
            "module.exports.f=function(v){while(true){}return v}",
            "var a = require('unknown'); module.exports={a:a};",
            "module.exports.f=function(v){return v.run()}",
        ] {
            XCTAssertThrowsError(try MiniProgramExpression.pureModule(source))
        }
        let config = ["subPackages": [["root": "isolated", "independent": true]]]
        let renderer = MiniProgramWebRenderer(
            route: "isolated/pages/demo", root: "isolated", requested: "skyline", config: config)
        for ref in [
            "../../secret", "/elsewhere/a", "/isolated/pages/demo", "https://unit.invalid/x", "//host/a", "%2e%2e/out",
            "./chain",
        ] {
            var requested = [String]()
            let package = MiniProgramTemplatePackage(renderer: renderer, config: config) { path in
                requested.append(path)
                return path.hasSuffix("chain.wxml") ? #"<include src="chain.wxml"/>"# : nil
            }
            do {
                _ = try await package.page("<include src=\"" + ref + "\"/>")
                XCTFail("unexpected template \(ref)")
            } catch {}
            XCTAssertTrue(
                requested.allSatisfy { $0.hasPrefix("/isolated/") && !$0.contains("..") && !$0.contains("%") })
        }
    }

    func testMapKeyframesFollowTheWholeRouteAndRejectMalformedTail() throws {
        var maps = [MiniProgramMapState]()
        func run(_ name: String, _ data: [String: Any]) -> [String: Any] {
            MiniProgramMapOperations.run(
                name, params: data.merging(["mapId": 4]) { old, _ in old }, page: 1, maps: &maps)
        }
        let point = ["latitude": 0.0, "longitude": 179.0]
        let end = ["latitude": 0.0, "longitude": -179.0]
        let marker: [String: Any] = [
            "latitude": 0, "longitude": 179, "id": 42, "joinCluster": true,
            "callout": ["content": "Here", "display": 1], "label": ["content": "Spot"],
        ]
        let second: [String: Any] = ["latitude": 0, "longitude": -179, "id": 43, "joinCluster": true]
        _ = run(
            "insertMap",
            [
                "centerLatitude": 0, "centerLongitude": 179, "scale": 14, "rotate": -10, "skew": 24,
                "enableRotate": true, "position": ["width": 300, "height": 200], "markers": [marker, second],
            ])
        XCTAssertEqual(run("getMapRotate", [:])["rotate"] as? Double, 350)
        XCTAssertEqual(run("getMapSkew", [:])["skew"] as? Double, 24)
        XCTAssertEqual(run("getMapMarker", ["markerId": 42])["pos"] as? [String: Double], point)
        _ = run("initMapMarkerCluster", ["gridSize": 48])
        let groups = MiniProgramMapCluster.groups(maps[0]) { _ in CGPoint(x: 32, y: 11) }
        XCTAssertEqual(groups.first?.ids, ["42", "43"])
        XCTAssertEqual(abs(try XCTUnwrap(groups.first?.center.longitude)), 180, accuracy: 0.001)
        let steps = [["rotate": 90, "duration": 500], ["latitude": 0, "longitude": -179, "duration": 1000]]
        let motion = try XCTUnwrap(
            MiniProgramMarkerMotion(
                event: "translateMapMarker",
                params: ["markerId": 42, "keyFrames": steps], map: maps[0]))
        XCTAssertEqual(motion.marker(at: 0.25).rotation, 45, accuracy: 0.01)
        XCTAssertEqual(motion.marker(at: 0.25).longitude, 179)
        XCTAssertEqual(abs(motion.marker(at: 1).longitude), 180, accuracy: 0.001)
        XCTAssertEqual(motion.marker(at: 1.5).longitude, -179)
        XCTAssertEqual(motion.marker(at: 1.5).label, "Spot")
        XCTAssertTrue(motion.marker(at: 1.5).alwaysShow)
        let before = maps
        _ = run("translateMapMarker", ["markerId": 42, "keyFrames": steps + [["latitude": 99, "longitude": 22]]])
        _ = run("moveMapMarkerAlong", ["markerId": 42, "path": [end], "duration": -1])
        _ = run("updateMap", ["rotate": true])
        _ = run("setMapCenterOffset", ["offset": [-1, 0.5]])
        _ = run("addMapMarkers", ["markers": [["id": 42, "latitude": false, "longitude": 11]]])
        XCTAssertEqual(maps, before)
        let path = try XCTUnwrap(
            MiniProgramMarkerMotion(
                event: "moveMapMarkerAlong",
                params: ["markerId": 42, "path": [point, end, ["latitude": 2, "longitude": -179]], "duration": 1000],
                map: maps[0]))
        XCTAssertEqual(path.marker(at: 0.25).rotation, 90, accuracy: 0.1)
        XCTAssertEqual(path.marker(at: 0.75).latitude, 1, accuracy: 0.01)
        XCTAssertEqual(path.marker(at: 0.75).rotation, 0, accuracy: 0.1)
        _ = run("addMapArc", ["id": 8, "start": point, "end": end])
        XCTAssertEqual(maps[0].arcs.first?.points.count, 49)
        _ = run("removeMapArc", ["id": 8])
        XCTAssertTrue(maps[0].arcs.isEmpty)
    }

    func testMapBridgeOverlayLoadsAndAnimationReplacementIsPageLocal() async throws {
        let source = CIImage(color: .blue).cropped(to: CGRect(x: 0, y: 0, width: 20, height: 12))
        let png = try XCTUnwrap(
            CIContext().pngRepresentation(of: source, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB()))
        try await withDual(app: "App({})", assets: ["/pin.png": png]) { host in
            let page = try XCTUnwrap(host.currentPage)
            func call(_ name: String, _ input: [String: Any] = [:]) async throws -> String {
                let response = try await page.webView.callAsyncJavaScript(
                    """
                      return await new Promise(resolve=>WeixinJSBridge.invoke(name,{mapId:78,...p},r=>resolve(r.errMsg)))
                    """, arguments: ["name": name, "p": input], in: nil, contentWorld: .page)
                return response as? String ?? "no response"
            }
            let inserted = try await call(
                "insertMap",
                [
                    "position": ["width": 240, "height": 200],
                    "centerLatitude": 31, "centerLongitude": 121,
                    "markers": [["id": 1, "latitude": 31, "longitude": 121]],
                ])
            XCTAssertEqual(inserted, "insertMap:ok")
            let noProjection = try await call("toScreenLocation", ["latitude": 31, "longitude": 121])
            XCTAssertTrue(noProjection.hasPrefix("toScreenLocation:fail"))
            let bounds = [
                "southwest": ["latitude": 30, "longitude": 120], "northeast": ["latitude": 33, "longitude": 122],
            ]
            let added = try await call(
                "addMapGroundOverlay", ["id": 7, "src": "/pin.png", "bounds": bounds, "opacity": 0.7])
            XCTAssertEqual(added, "addMapGroundOverlay:ok")
            let broken = try await call("updateMapGroundOverlay", ["id": 7, "src": "/bad.png", "bounds": bounds])
            XCTAssertTrue(broken.hasPrefix("updateMapGroundOverlay:fail"))
            XCTAssertEqual(host.state.nativeMaps.first?.ground.first?.opacity, 0.7)
            let controls = try await call(
                "addMapControls",
                [
                    "controls": [
                        [
                            "id": 9, "clickable": true, "iconPath": "/pin.png",
                            "position": ["left": 1, "top": 2, "width": 24, "height": 24],
                        ]
                    ]
                ])
            XCTAssertEqual(controls, "addMapControls:ok")
            XCTAssertEqual(host.state.nativeMaps.first?.images["/pin.png"]?.cg.width, 20)
            _ = try await page.webView.evaluateJavaScript(
                """
                    WeixinJSBridge.invoke('moveMapMarkerAlong',{mapId:78,markerId:1,path:[{latitude:35,longitude:121}],
                        duration:1000},r=>window.__motion=r.errMsg);void 0
                """)
            try await self.waitFor { (host.state.nativeMaps.first?.markers.first?.latitude ?? 0) > 31.01 }
            let moved = try await call("updateMapMarkers", ["markers": [["id": 1, "latitude": 37, "longitude": 119]]])
            XCTAssertEqual(moved, "updateMapMarkers:ok")
            var old = ""
            for _ in 0..<20 {
                old = try await page.webView.evaluateJavaScript("window.__motion||''") as? String ?? ""
                if !old.isEmpty { break }
                try await Task.sleep(for: .milliseconds(35))
            }
            XCTAssertTrue(old.hasPrefix("moveMapMarkerAlong:fail"), old)
            XCTAssertEqual(host.state.nativeMaps.first?.markers.first?.latitude, 37)
            let translated = try await call(
                "translateMapMarker",
                [
                    "markerId": 1,
                    "keyFrames": [
                        ["rotate": 30, "duration": 50], ["latitude": 23, "longitude": 105, "duration": 90],
                    ],
                ])
            XCTAssertEqual(translated, "translateMapMarker:ok")
            XCTAssertEqual(host.state.nativeMaps.first?.markers.first?.latitude, 23)
            _ = try await call("removeMapGroundOverlay", ["id": 7])
            _ = try await call("addMapControls", ["controls": []])
            XCTAssertEqual(host.state.nativeMaps.first?.images.count, 0)
            _ = try await call("removeMap")
            XCTAssertTrue(host.state.nativeMaps.isEmpty)
        }
    }

    func testWebGLContextLossRestoresOnlyAfterTheEngineAndDropsOldHandles() async throws {
        try await runService(
            """
            const surface=wx.createOffscreenCanvas({type:'webgl',width:8,height:8});
            const gl=surface.getContext('webgl'),ext=gl.getExtension('WEBGL_lose_context');
            const stale=gl.createBuffer(),log=[];
            gl.canvas.addEventListener('webglcontextlost',e=>{
              e.preventDefault();log.push(e.type);
              put('lost',[gl.isContextLost(),gl.getError()===gl.CONTEXT_LOST_WEBGL,gl.getError()].join(','));
              ext.restoreContext()
            },{once:true});
            gl.canvas.addEventListener('webglcontextrestored',e=>{
              try{
                log.push(e.type);
                try{gl.bindBuffer(gl.ARRAY_BUFFER,stale);put('old','accepted')}catch(_){put('old','refused')}
                gl.clearColor(0,1,0,1);gl.clear(gl.COLOR_BUFFER_BIT);
                const p=new Uint8Array(4);gl.readPixels(0,0,1,1,gl.RGBA,gl.UNSIGNED_BYTE,p);
                put('recovered',[gl.isContextLost(),gl.getError(),p.join(','),log.join(';')].join('|'))
              }catch(e){put('recovered',String(e))}
            });
            ext.loseContext();
            """,
            expected: [
                "lost": "true,true,0", "old": "refused",
                "recovered": "false|0|0,255,0,255|webglcontextlost;webglcontextrestored",
            ])
    }

    func testTrustedFetchReceiptsAreScopedExpireAndCanBeConsumedOnce() async throws {
        try await withDual(
            app: """
                  App({onLaunch(){
                    wx.onBackgroundFetchData(r=>wx.setStorageSync("receipt",r.fetchType+"|"+r.fetchedData));
                    wx.setBackgroundFetchToken({token:"test-grant",success(){wx.setStorageSync("registered","yes")}})
                  }})
                """
        ) { host in
            try await self.waitFor { self.storage(host, "registered") == "yes" }
            let session = host.session
            let now = MiniProgramBackgroundFetch.now
            func delivery(
                _ token: String = "test-grant", _ time: Int64? = nil, owner: String? = nil, data: String = "content"
            ) -> MiniProgramBackgroundFetch {
                MiniProgramBackgroundFetch(
                    sessionId: session.sessionId, appId: session.metadata.appId,
                    account: owner ?? session.launchInfo.accountUsername ?? "", token: token, kind: .pre,
                    fetchedData: data,
                    timeStamp: time ?? now, path: "pages/index/index", scene: 1001)
            }
            XCTAssertFalse(host.receiveBackgroundFetch(delivery("bad")))
            XCTAssertFalse(host.receiveBackgroundFetch(delivery(owner: "foreign")))
            XCTAssertFalse(host.receiveBackgroundFetch(delivery("test-grant", now - 600_000)))
            XCTAssertFalse(host.receiveBackgroundFetch(delivery(data: String(repeating: "A", count: 262145))))
            host.notifyAppBackground()
            XCTAssertTrue(host.receiveBackgroundFetch(delivery()))
            XCTAssertNil(self.storage(host, "receipt"))
            host.notifyAppForeground()
            try await self.waitFor { self.storage(host, "receipt") != nil }
            XCTAssertEqual(self.storage(host, "receipt"), "pre|content")
            let page = try XCTUnwrap(host.currentPage)
            let reply = try await page.webView.callAsyncJavaScript(
                """
                    const get=cleanCache=>new Promise(resolve=>WeixinJSBridge.invoke('getBackgroundFetchData',
                      {fetchType:'pre',cleanCache},r=>resolve(r.fetchedData||r.errMsg)));
                    return [await get(false),await get(true),await get(false)].join('|')
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(reply as? String, "content|content|getBackgroundFetchData:fail data not found")
            XCTAssertFalse(host.receiveBackgroundFetch(delivery()))
            XCTAssertTrue(host.receiveBackgroundFetch(delivery("test-grant", now + 1)))
            _ = host.permissions.fetchRegistration("setBackgroundFetchToken", params: ["token": "rotated"])
            XCTAssertTrue(
                host.permissions.fetchRegistration("getBackgroundFetchData", params: ["fetchType": "pre"]).contains(
                    ":fail"))
            XCTAssertFalse(host.receiveBackgroundFetch(delivery("test-grant", now + 2)))
        }
    }

    func testOptionalResourceAdmissionAndBonjourServiceScope() throws {
        let sdk = MiniProgramAssetPayload(
            mime: "application/javascript; charset=utf-8", bodyBase64: Data("/* offline */".utf8).base64EncodedString())
        XCTAssertNotNil(MiniProgramPublicLibStore.optionalText(sdk, name: "WACloud.js"))
        XCTAssertNil(MiniProgramPublicLibStore.optionalText(sdk, name: "../WACloud.js"))
        XCTAssertNil(
            MiniProgramPublicLibStore.optionalText(
                .init(mime: "text/html", bodyBase64: sdk.bodyBase64), name: "WAAppAd.js"))
        XCTAssertNil(
            MiniProgramPublicLibStore.optionalText(
                .init(mime: "application/javascript", bodyBase64: "AAAA"), name: "WACloud.js"))
        let scope = ["_ipp._tcp", "_ipps._tcp", "_other._tcp"]
        XCTAssertTrue(MiniProgramHardwareBridge.declaredService("_ipp._tcp.", services: scope))
        XCTAssertFalse(MiniProgramHardwareBridge.declaredService("_other._tcp", services: scope))
        XCTAssertFalse(MiniProgramHardwareBridge.declaredService("_ipps._tcp", services: []))
        XCTAssertFalse(MiniProgramHardwareBridge.declaredService("_ipp._tcp..", services: scope))
    }

    func testEditedImageAndSystemShareOnlyUseTheChosenInput() throws {
        let source = CIImage(color: .red).cropped(to: CGRect(x: 0, y: 0, width: 57, height: 32))
        let image = try XCTUnwrap(CIContext().createCGImage(source, from: source.extent))
        let turn = try XCTUnwrap(MiniProgramImageCrop.adjust(image, .turn))
        XCTAssertEqual(turn.width, 32)
        XCTAssertEqual(turn.height, 57)
        let mono = try XCTUnwrap(MiniProgramImageCrop.adjust(turn, .mono))
        let mirror = try XCTUnwrap(MiniProgramImageCrop.adjust(mono, .mirror))
        let crop = try XCTUnwrap(MiniProgramImageCrop(["src": "/asset.jpg"]))
        let free = try XCTUnwrap(crop.render(mirror, visible: CGRect(x: 2, y: 3, width: 19, height: 31), free: true))
        let pixels = try XCTUnwrap(MiniProgramImageCrop.decode(free))
        XCTAssertEqual(pixels.width, 19)
        XCTAssertEqual(pixels.height, 31)
        let temp = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let files = MiniProgramFileSystem(rootDirectory: temp)
        defer { try? FileManager.default.removeItem(at: temp) }
        let input = files.makeTempPath(ext: "jpg")
        try free.write(to: input.fileURL)
        let selected = try XCTUnwrap(
            MiniProgramDocumentExport.share(
                "shareFileMessage",
                params: ["filePath": input.wxPath, "fileName": "选择的图片.jpg"], files: files))
        let frozen = try selected.snapshot()
        defer { try? FileManager.default.removeItem(at: frozen.deletingLastPathComponent()) }
        XCTAssertEqual(try Data(contentsOf: frozen), free)
        XCTAssertNil(
            MiniProgramDocumentExport.share("shareVideoMessage", params: ["videoPath": input.wxPath], files: files))
        XCTAssertNil(
            MiniProgramDocumentExport.share(
                "shareFileMessage",
                params: [
                    "filePath": input.wxPath,
                    "toUserName": "not-a-picker",
                ], files: files))
        XCTAssertNil(
            MiniProgramDocumentExport.share(
                "shareFileMessage", params: ["filePath": input.fileURL.absoluteString], files: files))
        XCTAssertNil(
            MiniProgramDocumentExport.share(
                "shareFileMessage", params: ["filePath": "https://fixture.invalid/file"], files: files))
    }

    func testBLEPeripheralRejectsReservedProfilesAndUndeclaredAdvertisingWithoutOpeningRadio() async throws {
        typealias Service = MiniProgramPeripheralService
        let serviceId = "FADFE9DA-DF97-43AF-90FB-7FE7AC870E91"
        let fieldId = "4BBE5B14-9978-4108-BC72-CD056F1568B9"
        let char: [String: Any] = [
            "uuid": fieldId, "properties": ["read": true, "notify": true, "write": true],
            "permission": [
                "readable": true, "writeable": true, "readEncryptionRequired": true, "writeEncryptionRequired": true,
            ],
            "value": "AAE=", "descriptors": [["uuid": "2901", "value": "VGVzdA=="]],
        ]
        func service(_ fields: [[String: Any]], _ id: String = serviceId) -> Service? {
            Service(["uuid": id, "characteristics": fields])
        }
        let item = try XCTUnwrap(service([char]))
        XCTAssertEqual(item.fields.first?.description, "Test")
        XCTAssertTrue(item.fields[0].permissions.contains(.readEncryptionRequired))
        XCTAssertTrue(item.fields[0].permissions.contains(.writeEncryptionRequired))
        let shared = try XCTUnwrap(item.fields.first?.initial)
        XCTAssertEqual(shared, Data([0, 1]))
        XCTAssertEqual(Service.readSlice(shared, offset: 1), Data([1]))
        XCTAssertEqual(Service.readSlice(shared, offset: 2), Data())
        XCTAssertNil(Service.readSlice(shared, offset: 3))
        XCTAssertNil(Service.readSlice(shared, offset: -1))
        XCTAssertNil(Service.readSlice(Data(repeating: 0, count: 513), offset: 0))
        for invalid in ["180D", "0000180D-0000-1000-8000-00805F9B34FB", "00000000-0000-0000-0000-000000000000", "../x"]
        {
            XCTAssertNil(service([char], invalid))
        }
        XCTAssertNil(service([char, char]))
        XCTAssertNil(service([char.merging(["permission": ["readable": false]]) { _, v in v }]))
        XCTAssertNil(
            service([char.merging(["value": Data(repeating: 1, count: 513).base64EncodedString()]) { _, v in v }]))
        XCTAssertNil(service([char.merging(["properties": ["read": 1]]) { _, v in v }]))
        let ad: [String: Any] = [
            "serviceUuids": [serviceId], "deviceName": "Unit", "connectable": true, "manufacturerData": [],
        ]
        XCTAssertEqual(Service.Ad(ad, available: [serviceId])?.services, [serviceId])
        XCTAssertNil(Service.Ad(ad, available: [fieldId]))
        for bad: [String: Any] in [
            ["deviceName": "Temp\nOther"], ["beacon": ["uuid": serviceId]],
            ["manufacturerData": ["AA=="]], ["connectable": false], ["serviceUuids": [serviceId, serviceId]],
        ] {
            XCTAssertNil(Service.Ad(ad.merging(bad) { _, v in v }, available: [serviceId]))
        }
        let server = MiniProgramBLEPeripheral(
            valid: { false }, emit: { _, _ in XCTFail("unexpected event") }, indicator: { _ in })
        let denied = await server.run("createBLEPeripheralServer", params: [:]) { _, _ in
            XCTFail("unexpected prompt"); return true
        }
        XCTAssertTrue((denied["errMsg"] as? String)?.contains(":fail") == true)
        XCTAssertFalse(server.open)
        XCTAssertEqual(Host.requiredScope("createBLEPeripheralServer", params: [:]), "scope.bluetooth")
        XCTAssertNil(Host.requiredScope("stopBLEPeripheralAdvertising", params: [:]))
    }

    func testDeviceInputsRequireExplicitModesAndPublicRecords() throws {
        typealias Device = MiniProgramDeviceAccess
        let launch = makeSession().launchInfo
        let config = ["requiredBackgroundModes": ["location"]]
        XCTAssertTrue(Device.backgroundAllowed(config, launch: launch, declared: true))
        XCTAssertFalse(Device.backgroundAllowed(config, launch: launch, declared: false))
        XCTAssertFalse(Device.backgroundAllowed(["requiredBackgroundModes": ["audio"]], launch: launch, declared: true))
        var local = launch
        local.localWxapkgBase64 = "AA=="
        XCTAssertFalse(Device.backgroundAllowed(config, launch: local, declared: true))
        let valid: [String: Any] = ["SSID": "设备测试", "password": "test-only", "maunal": false]
        XCTAssertEqual(Device.Join(valid)?.ssid, "设备测试")
        XCTAssertTrue(try XCTUnwrap(Device.Join(valid)).secured)
        XCTAssertFalse(try XCTUnwrap(Device.Join(["SSID": "local", "password": ""])).secured)
        for override: [String: Any] in [
            ["SSID": ""], ["SSID": "hidden\u{202e}name"], ["SSID": String(repeating: "x", count: 33)],
            ["password": "short"], ["BSSID": "fixed"], ["maunal": true], ["manual": "false"],
        ] {
            XCTAssertNil(Device.Join(valid.merging(override) { _, v in v }))
        }
        XCTAssertFalse(Device.supportedFilters(["NFC-A"]))
        XCTAssertTrue(Device.supportedFilters(["ISO-DEP", "NDEF"]))
        XCTAssertNil(Device.PublicRecord(tnf: 3, type: Data([0x54]), payload: Data([0, 0])))
        XCTAssertNil(Device.PublicRecord(tnf: 1, type: Data([0x54]), payload: Data([9, 0])))
        let item = try XCTUnwrap(Device.PublicRecord(tnf: 1, type: Data([0x54]), payload: Data([2, 101, 110, 65])))
        let payload = try XCTUnwrap(Device.discovered([item]))
        XCTAssertNil(payload["id"])
        XCTAssertEqual((payload["__nativeBuffers__"] as? [[String: String]])?.first?["base64"], "AmVuQQ==")
        XCTAssertNil(Device.discovered(Array(repeating: item, count: 17)))
        XCTAssertTrue(Host.unsupportedCapability("wx.connectWifi"))
        XCTAssertTrue(Host.unsupportedCapability("wx.startWifi"))
        XCTAssertTrue(Host.unsupportedCapability("wx.getConnectedWifi"))
        XCTAssertTrue(Host.unsupportedCapability("wx.getNFCAdapter"))
        XCTAssertEqual(Host.requiredScope("enableLocationUpdateBackground", params: [:]), "scope.userLocation")
        XCTAssertNil(Host.requiredScope("enableLocationUpdateBackground", params: ["enable": false]))
    }

    func testNDEFEventCrossesPublicLibraryAsBytesWithoutDeviceOrTagIdentity() async throws {
        let text = try XCTUnwrap(
            MiniProgramDeviceAccess.PublicRecord(tnf: 1, type: Data([0x54]), payload: Data([2, 101, 110, 65])))
        let payload = try XCTUnwrap(MiniProgramDeviceAccess.discovered([text]))
        try await withDual(
            app: """
                    App({onLaunch(){
                      try {
                        const adapter=wx.getNFCAdapter();
                        adapter.onDiscovered(e=>{
                          const record=e.messages[0].records[0];
                          wx.setStorageSync('ndef',[e.techs.join('+'),record.tnf,Array.from(new Uint8Array(record.type)).join(','),
                             Array.from(new Uint8Array(record.payload)).join(','),!!e.id].join('|'))
                        });
                        wx.setStorageSync('ndefReady','yes')
                      } catch(e) {wx.setStorageSync('ndefReady',String(e))}
                    }})
                """
        ) { host in
            try await self.waitFor { self.storage(host, "ndefReady") != nil }
            XCTAssertEqual(self.storage(host, "ndefReady"), "yes")
            host.notifyServiceEvent(event: "onNFCDiscovered", paramsJSON: Self.json(payload))
            try await self.waitFor { self.storage(host, "ndef") != nil }
            XCTAssertEqual(self.storage(host, "ndef"), "ISO-DEP+NDEF|1|84|2,101,110,65|false")
        }
    }

    func testMessageFileOnlyPublishesTheNativeSelectionWithNoConversationIdentifiers() async throws {
        let request = try XCTUnwrap(MiniProgramDocumentRequest(["count": 2, "extension": ["txt"]]))
        let item = MiniProgramPickedAttachment(id: UUID(), name: "test.txt", data: Data("chosen".utf8))
        XCTAssertThrowsError(try request.confirmed([item, item]))
        for name in ["../x.txt", "image.png", "file\u{202e}.txt", ".secret.txt", "a\\b.txt"] {
            XCTAssertThrowsError(try request.confirmed([.init(id: UUID(), name: name, data: Data([1]))]))
        }
        var local = makeSession()
        local.launchInfo.localWxapkgBase64 = "AA=="
        XCTAssertNil(MiniProgramAttachmentRequest(session: local, pageId: 1, filter: request))
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({pick(){
                  wx.chooseMessageFile({count:1,extension:['txt'],type:'file',success:r=>{
                    const f=r.tempFiles[0],b=wx.getFileSystemManager().readFileSync(f.path,'utf8');
                    wx.setStorageSync('filePicked',[f.name,f.type,b,f.path.startsWith("wxfile://"),
                      Object.keys(f).sort().join(',')].join('|'))
                  },fail:e=>wx.setStorageSync('filePicked',e.errMsg)})
                }});
                """,
            view: """
                 window.__wxAppCode__["pages/index/index.wxml"]=()=>({tag:"wx-page",attr:{},children:[
                  {tag:"wx-button",attr:{id:"pick",bindtap:"pick"},children:["Choose"]}]});
                """
        ) { host in
            host.canChooseAttachments = true
            try await self.waitFor { host.state.webContentReady }
            let page = try XCTUnwrap(host.currentPage)
            _ = try await page.webView.evaluateJavaScript(
                """
                  document.querySelector('#pick').__wxElement.triggerEvent('tap',{x:1,y:2},{bubbles:true,composed:true});void 0
                """)
            try await self.waitFor { host.state.attachmentRequest != nil || self.storage(host, "filePicked") != nil }
            let chooser = try XCTUnwrap(host.state.attachmentRequest, self.storage(host, "filePicked") ?? "")
            XCTAssertEqual(chooser.count, 1)
            XCTAssertEqual(chooser.account, host.session.launchInfo.accountUsername)
            XCTAssertFalse(chooser.accepts("other.jpg"))
            host.finishAttachmentChoice(id: UUID(), result: .cancelled)
            XCTAssertNotNil(host.state.attachmentRequest)
            host.finishAttachmentChoice(id: chooser.id, result: .selected([item]))
            host.finishAttachmentChoice(id: chooser.id, result: .cancelled)
            try await self.waitFor { self.storage(host, "filePicked") != nil }
            XCTAssertEqual(self.storage(host, "filePicked"), "test.txt|file|chosen|true|name,path,size,type")
            XCTAssertNil(host.state.attachmentRequest)
        }
    }

    func testFrameLeaseIsBoundedAndClearsTheExistingBufferOnStop() async throws {
        let dataEvent = expectation(description: "frame visible to owning context")
        let closed = expectation(description: "buffer erased and inaccessible")
        dataEvent.assertForOverFulfill = true
        let service = MiniProgramServiceRuntime(
            onInvoke: { name, json, _, _ in
                if name == "testFrames" {
                    let body = try? JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any]
                    if body?["closed"] as? Bool == true {
                        XCTAssertEqual(body?["same"] as? Bool, false)
                        XCTAssertEqual(body?["sum"] as? Int, 0)
                        closed.fulfill()
                    } else {
                        XCTAssertEqual(body?["same"] as? Bool, true)
                        XCTAssertEqual(body?["bytes"] as? Int, 240 * 320 * 4)
                        XCTAssertEqual(body?["pixel"] as? String, "255,0,0,255")
                        dataEvent.fulfill()
                    }
                }
                return "{}"
            }, onPublishToView: { _, _, _ in }, readPackageTextSync: { _ in nil }, readLibTextSync: { _ in nil })
        defer { service.teardown() }
        let ready = await service.boot(
            wxConfigJSON: "{}",
            serviceLibJS: """
                var WeixinJSBridge={subscribeHandler(name){if(name==="onCameraFrame")readFrame(false)},invokeCallbackHandler(){}};
                """, subContextLibJS: "")
        XCTAssertTrue(ready)
        let options = try XCTUnwrap(
            MiniProgramCameraOptions(["cameraId": 4, "position": ["width": 260, "height": 180], "size": "small"]))
        XCTAssertTrue(options.permits("listenFrameChange"))
        XCTAssertNil(MiniProgramCameraFrames.Size("huge"))
        let size = try XCTUnwrap(options.frameSize)
        let grant = MiniProgramCameraFrames(size: size, pageId: 1, runtime: service)
        let second = MiniProgramCameraFrames(size: size, pageId: 2, runtime: service)
        let firstOK = await service.registerFrames(grant)
        let blocked = await service.registerFrames(second)
        XCTAssertTrue(firstOK)
        XCTAssertFalse(blocked)
        service.evaluateOnMain(
            """
              var slot=WeixinArrayBuffer.get(\(grant.id)),bytes=new Uint8Array(slot);
              function readFrame(closed){
                WeixinJSCore.invokeHandler("testFrames",JSON.stringify({closed,
                   same:WeixinArrayBuffer.get(\(grant.id))===slot,bytes:bytes.length,
                   sum:bytes[0]+bytes[bytes.length-1],pixel:Array.from(bytes.slice(0,4)).join(',')}),0)
              }
            """)
        let solid = CIImage(color: .red).cropped(to: CGRect(x: 0, y: 0, width: 960, height: 720))
        let pixels = try XCTUnwrap(MiniProgramCameraFrames.rgba(solid, size: size, context: CIContext()))
        grant.offer(Data([1]))
        grant.offer(pixels)
        await fulfillment(of: [dataEvent], timeout: 3)
        grant.invalidate()
        grant.offer(pixels)
        service.evaluateOnMain("readFrame(true)")
        await fulfillment(of: [closed], timeout: 3)
        let next = await service.registerFrames(second)
        XCTAssertTrue(next)
        second.invalidate()
    }

    func testFaceGeometryIsLocalBoundedAndDoesNotInitializeFromPageData() async throws {
        let raw = Data(repeating: 0, count: 64 * 64 * 4)
        let frame: [String: Any] = [
            "width": 64, "height": 64,
            "__nativeBuffers__": [["key": "frameBuffer", "base64": raw.base64EncodedString()]],
        ]
        let input = try XCTUnwrap(MiniProgramFaceGeometry(frame))
        XCTAssertEqual(input.bytes, raw)
        for bad: [String: Any] in [
            ["width": -1], ["height": 65], ["width": true], ["enableMultiFace": 1],
            ["frameBuffer": raw.base64EncodedString()], ["width": Int.max],
        ] {
            XCTAssertNil(MiniProgramFaceGeometry(frame.merging(bad) { _, v in v }))
        }
        try await withDual(app: "App({})") { host in
            let page = try XCTUnwrap(host.currentPage)
            func call(_ event: String, _ params: [String: Any] = [:]) async throws -> Int {
                let result = try await page.webView.callAsyncJavaScript(
                    """
                      return await new Promise(resolve=>WeixinJSBridge.invoke(name,p,r=>resolve(r.errCode)))
                    """, arguments: ["name": event, "p": params], in: nil, contentWorld: .page)
                return result as? Int ?? -1
            }
            let rejected = try await call("faceDetect", frame)
            XCTAssertEqual(rejected, 1)
            let initializing = Task { @MainActor in try await call("faceProcessInit") }
            try await self.waitFor { host.state.hostConsent != nil }
            let decision = try XCTUnwrap(host.state.hostConsent)
            host.permissions.resolve(id: decision.id, allowed: true)
            let accepted = try await initializing.value
            XCTAssertEqual(accepted, 0)
            let duplicated = try await call("faceProcessInit")
            XCTAssertEqual(duplicated, 2)
            let blank = try await call("faceDetect", frame)
            XCTAssertEqual(blank, 5)
            let stopped = try await call("faceProcessStop")
            XCTAssertEqual(stopped, 0)
            XCTAssertFalse(page.faceAuthorized)
        }
    }

    func testRenderedCameraRequestsNativeFramesNotBrowserCapture() async throws {
        try await withDual(
            app: """
                  App({});
                  __wxRoute="pages/index/index";__wxRouteBegin=true;
                  Page({denied(e){wx.setStorageSync("cameraError",e.detail.errMsg||"denied")}})
                """,
            view: """
                    (()=>{
                      const bridge=window.webkit.messageHandlers.invokeHandler,post=bridge.postMessage;
                      Object.defineProperty(navigator,"getUserMedia",{configurable:true,value:(opts,ok,fail)=>{
                        window.__browserCapture=true;fail({name:'NotAllowedError'})
                      }});
                      bridge.postMessage=function(message){
                        if(/^insert(XWeb)?Camera$/.test(message.event)){
                          window.__cameraRequest=JSON.parse(message.paramsString)
                        }
                        return post.call(bridge,message)
                      }
                    })()
                """,
            files: [
                "/pages/index/index.wxml": """
                  <view>Camera fixture</view>
                  <camera id="cam" frame-size="small" device-position="back" flash="off" binderror="denied" style="width:214px;height:154px;" />
                """
            ], routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: true
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            var values = [String: Any]()
            for _ in 0..<36 {
                values =
                    try await page.webView.evaluateJavaScript(
                        "window.__cameraRequest||{browser:!!window.__browserCapture}") as? [String: Any] ?? [:]
                if values["cameraId"] != nil || values["browser"] as? Bool == true { break }
                try await Task.sleep(for: .milliseconds(45))
            }
            XCTAssertFalse(values["browser"] as? Bool == true)
            let options = try XCTUnwrap(MiniProgramCameraOptions(values), String(describing: values))
            XCTAssertEqual(options.frameSize, MiniProgramCameraFrames.Size("small"))
            XCTAssertEqual(options.device, "back")
        }
    }

    func testPhoneViewDispatchesMapImageAndMediaThroughHost() async throws {
        let source = CIImage(color: .green).cropped(to: CGRect(x: 0, y: 0, width: 20, height: 12))
        let png = try XCTUnwrap(
            CIContext().pngRepresentation(of: source, format: .RGBA8, colorSpace: CGColorSpaceCreateDeviceRGB()))
        let video = try await silentVideo()
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({
                    loaded(e){wx.setStorageSync("imageSize",e.detail.width+"x"+e.detail.height)},
                    fail(e){wx.setStorageSync("renderError",JSON.stringify(e.detail))},
                    onReady(){wx.setStorageSync("stage","ready");
                        setTimeout(()=>wx.setStorageSync("stage","timer"),220)},
                    mapReady(){
                        if(this.ran)return;this.ran=true;
                        try{
                        const m=wx.createMapContext("fixture",this);
                        wx.setStorageSync("mLog",typeof m.getCenterLocation);
                        m.getScale({complete:r=>wx.setStorageSync("mLog",JSON.stringify(r))});
                        m.getCenterLocation({success:r=>wx.setStorageSync("mapCenter",Math.round(r.longitude)+","+Math.round(r.latitude)),
                        fail:e=>wx.setStorageSync("mapCenter",e.errMsg)});
                        }catch(e){wx.setStorageSync("mapCenter",String(e))}
                    }
                })
                """, view: "void 0;",
            files: [
                "/pages/index/index.wxml": """
                <view>Native</view>
                <image src="/pin.png" bindload="loaded" binderror="fail" style="width:20px;height:12px;"/>
                <map id="fixture" bindupdated="mapReady" latitude="{{31}}" longitude="{{121}}" scale="{{15}}" style="width:226px;height:172px;"/>
                <video id="v" src="/clip.mp4" muted="{{true}}" binderror="fail" style="width:120px;height:76px;" />
                """
            ], assets: ["/pin.png": png, "/clip.mp4": video],
            routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: true
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            var videoReady = false
            for _ in 0..<50 {
                videoReady =
                    try await page.webView.evaluateJavaScript(
                        "Array.from(window.__ltPageVideos?.values()||[]).some(v=>v.readyState>0)") as? Bool == true
                if videoReady && self.storage(host, "mapCenter") != nil && self.storage(host, "imageSize") != nil {
                    break
                }
                try await Task.sleep(for: .milliseconds(54))
            }
            XCTAssertEqual(self.storage(host, "imageSize"), "20x12")
            XCTAssertEqual(self.storage(host, "mapCenter"), "121,31", self.storage(host, "mLog") ?? "no callback")
            try await Task.sleep(for: .milliseconds(320))
            XCTAssertEqual(self.storage(host, "stage"), "timer")
            XCTAssertEqual(host.state.nativeMaps.count, 1)
            XCTAssertTrue(videoReady)
            XCTAssertNil(self.storage(host, "renderError"))
        }
    }

    func testPhoneViewTextFormsHandleValueChangeAndBlur() async throws {
        try await withDual(
            app: """
                App({});
                __wxRoute="pages/index/index";__wxRouteBegin=true;
                Page({
                   data:{text:"first",editing:true},
                   onReady(){wx.setStorageSync('fieldStage','ready')},
                   edit(e){wx.setStorageSync('edited',e.detail.value)},
                   finish(e){wx.setStorageSync('finished',e.detail.value)}
                })
                """, view: "void 0;",
            files: [
                "/pages/index/index.wxml": """
                <view>Input</view>
                <input id="line" value="{{text}}" focus="{{editing}}" bindinput="edit" bindblur="finish" style="width:144px;height:36px;"/>
                <textarea id="lines" value="multi" maxlength="80" bindinput="edit" bindblur="finish" style="width:155px;height:120px;"/>
                """
            ], routePlan: #"{"requestedRenderer":"skyline","scripts":["/first.js"]}"#, phoneView: true
        ) { host in
            let page = try XCTUnwrap(host.currentPage)
            try await self.waitFor { self.storage(host, "fieldStage") == "ready" }
            var inputReady = false
            for _ in 0..<50 {
                inputReady =
                    try await page.webView.evaluateJavaScript(
                        """
                        document.querySelectorAll("[data-lt-editor]").length===2&&
                          document.activeElement===document.querySelector("input[data-lt-editor]")
                        """) as? Bool == true
                if inputReady { break }
                try await Task.sleep(for: .milliseconds(35))
            }
            XCTAssertTrue(inputReady)
            let value = try await page.webView.evaluateJavaScript(
                """
                (()=>{
                  const f=document.querySelector("input[data-lt-editor]");
                  if(!f)return "unavailable";
                  const start=f.value;
                  f.value="第二次";f.dispatchEvent(new Event("input",{bubbles:true}));
                  return start
                })()
                """)
            XCTAssertEqual(value as? String, "first")
            try await self.waitFor { self.storage(host, "edited") == "第二次" }
            let range = try await page.webView.callAsyncJavaScript(
                """
                document.activeElement.setSelectionRange(1,3);
                return await new Promise(resolve=>WeixinJSBridge.invoke('getSelectedTextRange',{},
                   r=>resolve([r.start,r.end].join(':'))))
                """, arguments: [:], in: nil, contentWorld: .page)
            XCTAssertEqual(range as? String, "1:3")
            _ = try await page.webView.evaluateJavaScript("document.activeElement.blur();void 0;")
            try await self.waitFor { self.storage(host, "finished") == "第二次" }
            let lines = try await page.webView.evaluateJavaScript(
                """
                (()=>{
                  const f=document.querySelector("textarea[data-lt-editor]");
                  if(!f)return "unavailable";
                  const start=f.value;f.focus();
                  f.value="line";f.dispatchEvent(new Event("input",{bubbles:true}));
                  return start
                })()
                """)
            XCTAssertEqual(lines as? String, "multi")
            try await self.waitFor { self.storage(host, "edited") == "line" }
            page.suspendMedia()
            try await self.waitFor { self.storage(host, "finished") == "line" }
            let after = try await page.webView.evaluateJavaScript("!!document.activeElement?.dataset?.ltEditor")
            XCTAssertFalse(after as? Bool == true)
        }
    }
}
#endif
