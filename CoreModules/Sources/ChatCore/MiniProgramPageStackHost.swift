import Foundation
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import WebKit
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// Weak proxy preventing `WKUserContentController` retain cycles on `MiniProgramPageViewInstance`.
private final class WeakScriptMessageProxy: NSObject, WKScriptMessageHandler {
    weak var target: MiniProgramPageViewInstance?

    init(target: MiniProgramPageViewInstance) {
        self.target = target
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        target?.handleScriptMessage(name: message.name, body: message.body)
    }
}

/// Single View-layer `WKWebView` hosting official `WAPageFrame.html` + `WAWebview.js`
/// plus page-specific WXML/WXSS scripts (`page-frame.js`, `app-wxss.js`, `webview.app.js`, etc.).
@MainActor
public final class MiniProgramPageViewInstance: NSObject, WKNavigationDelegate {
    public let webviewId: Int
    public let webView: WKWebView
    public var route: String = ""
    public var rawPath: String = ""
    public var isTabBarPage: Bool = false
    public var isPreloaded: Bool = false
    public var isLoaded: Bool = false
    public var pageWindowConfig: [String: Any] = [:]

    private let sessionId: String
    private let appId: String
    private let assetLoader: MiniProgramAssetLoader
    private let fileSystem: MiniProgramFileSystem
    private let onViewInvoke: (_ webviewId: Int, _ event: String, _ paramsJSON: String, _ callbackId: Int) -> Void
    private let onViewPublish: (_ webviewId: Int, _ event: String, _ paramsJSON: String) -> Void

    private var schemeHandler: MiniProgramURLSchemeHandler?
    private var wxFileHandler: MiniProgramWxFileSchemeHandler?
    private var isWebViewReady = false
    private var bootContinuation: CheckedContinuation<Void, Never>?
    private var pendingEvents: [(String, String)] = []
    private var waWebviewLibJS: String = ""
    private var lastPageFrameHTML: String = ""
    private var lastWxConfigDict: [String: Any] = [:]
    private var lastIsFirstPage: Bool = false
    private var lastScripts: [String] = []
    private var lastFontFaceRecords: [String] = []
    private var isTornDownFlag: Bool = false
    private var baseWxConfigJSON: String = "{}"
    private var deviceWidth: Int = 390
    private var deviceHeight: Int = 844
    private var pixelRatio: Double = 2.0

    public init(
        webviewId: Int,
        sessionId: String,
        appId: String,
        accountUsername: String?,
        assetLoader: @escaping MiniProgramAssetLoader,
        fileSystem: MiniProgramFileSystem,
        onViewInvoke: @escaping (_ webviewId: Int, _ event: String, _ paramsJSON: String, _ callbackId: Int) -> Void,
        onViewPublish: @escaping (_ webviewId: Int, _ event: String, _ paramsJSON: String) -> Void
    ) {
        self.webviewId = webviewId
        self.sessionId = sessionId
        self.appId = appId
        self.assetLoader = assetLoader
        self.fileSystem = fileSystem
        self.onViewInvoke = onViewInvoke
        self.onViewPublish = onViewPublish

        let config = WKWebViewConfiguration()
        let uuid = MiniProgramPolicy.dataStoreUUID(account: accountUsername, appId: appId)
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: uuid)
        #if os(iOS)
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        #endif

        let wxAppHandler = MiniProgramURLSchemeHandler(sessionId: sessionId, assetLoader: assetLoader)
        let wxFileHandler = MiniProgramWxFileSchemeHandler(fileSystem: fileSystem)
        config.setURLSchemeHandler(wxAppHandler, forURLScheme: MiniProgramPolicy.urlScheme)
        config.setURLSchemeHandler(wxFileHandler, forURLScheme: "wxfile")

        self.webView = WKWebView(frame: .zero, configuration: config)
        self.schemeHandler = wxAppHandler
        self.wxFileHandler = wxFileHandler
        super.init()

        let proxy = WeakScriptMessageProxy(target: self)
        config.userContentController.add(proxy, name: "invokeHandler")
        config.userContentController.add(proxy, name: "publishHandler")
        webView.navigationDelegate = self
        #if canImport(UIKit)
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        #endif
    }

    public func preload(
        pageFrameHTML: String,
        waWebviewJS: String,
        wxConfigDict: [String: Any],
        isFirstPage: Bool,
        viewportSize: CGSize,
        pixelRatio: Double
    ) async {
        self.waWebviewLibJS = waWebviewJS
        self.lastPageFrameHTML = pageFrameHTML
        self.lastWxConfigDict = wxConfigDict
        self.lastIsFirstPage = isFirstPage
        self.deviceWidth = max(320, Int(viewportSize.width.rounded()))
        self.deviceHeight = max(480, Int(viewportSize.height.rounded()))
        self.pixelRatio = max(1.0, pixelRatio)

        var cfg = wxConfigDict
        // Keep View-layer platform as "mac" even on iOS so WAWebview.js renders WebP images,
        // wxapp:///wxfile:// URLs, and HTML5 <video> natively instead of rewriting to webphttps://
        // or detouring to native-only handlers. Service-layer getSystemInfoSync() still reports "ios".
        cfg["platform"] = "mac"
        cfg["isFirstPage"] = isFirstPage
        cfg["preload"] = true
        cfg["isReady"] = false
        cfg["nativeBufferEnabled"] = false
        if let data = try? JSONSerialization.data(withJSONObject: cfg),
           let json = String(data: data, encoding: .utf8) {
            self.baseWxConfigJSON = json
        }

        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            self.bootContinuation = cont
            self.applyAppearancePolicy(wxConfigDict: wxConfigDict)
            self.webView.frame = CGRect(origin: .zero, size: viewportSize)
            let baseURL = URL(string: "\(MiniProgramPolicy.urlScheme)://\(appId.isEmpty ? "app" : appId)/page-frame.html")!
            self.webView.loadHTMLString(pageFrameHTML, baseURL: baseURL)
            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(10))
                self?.resumeBootIfNeeded()
            }
        }
        isPreloaded = true
    }

    private func resumeBootIfNeeded() {
        guard let cont = bootContinuation else { return }
        bootContinuation = nil
        cont.resume()
    }

    public func loadRoute(
        route: String,
        rawPath: String,
        isTabBarPage: Bool,
        pageWindowConfig: [String: Any],
        wxConfigDict: [String: Any],
        isFirstPage: Bool,
        scripts: [String],
        fontFaceRecords: [String] = []
    ) async {
        self.route = route
        self.rawPath = rawPath
        self.isTabBarPage = isTabBarPage
        self.pageWindowConfig = pageWindowConfig
        self.lastWxConfigDict = wxConfigDict
        self.lastIsFirstPage = isFirstPage
        self.lastScripts = scripts
        self.lastFontFaceRecords = fontFaceRecords
        applyAppearancePolicy(wxConfigDict: wxConfigDict)

        var cfg = wxConfigDict
        // Keep View-layer platform as "mac" even on iOS so WAWebview.js renders WebP images,
        // wxapp:///wxfile:// URLs, and HTML5 <video> natively instead of rewriting to webphttps://
        // or detouring to native-only handlers. Service-layer getSystemInfoSync() still reports "ios".
        cfg["platform"] = "mac"
        cfg["isFirstPage"] = isFirstPage
        cfg["path"] = "\(route).html"
        cfg["preload"] = false
        cfg["isReady"] = true
        cfg["nativeBufferEnabled"] = false
        let cfgJSON = Self.jsonString(cfg)
        let devJSON = Self.jsonString([
            "pixelRatio": pixelRatio,
            "width": deviceWidth,
            "height": deviceHeight
        ])
        let fontRecordsJSON = fontFaceRecords.isEmpty ? "[]" : Self.jsonString(fontFaceRecords)
        let preamble = """
        window.__deviceInfo__ = \(devJSON);
        window.__wxConfig = \(cfgJSON);
        window.__fontFaceRecords__ = \(fontRecordsJSON);
        void 0;
        """
        await evalJS(preamble)
        await evalJS("WeixinJSBridge.subscribeHandler('onWxConfigReady', {}, \(webviewId));void 0;")
        if !fontFaceRecords.isEmpty {
            await evalJS("""
            if (Array.isArray(window.__fontFaceRecords__) && window.__fontFaceRecords__.length && window.wx && typeof window.wx.loadFontFaceRecords === 'function') {
              window.wx.loadFontFaceRecords();
              window.__fontFaceRecords__ = [];
            }
            void 0;
            """)
        }

        for scriptPath in scripts {
            if let code = await loadAssetText(scriptPath), !code.isEmpty {
                await evalJS(code + "\n;void 0;")
            }
        }

        isLoaded = true
        flushPendingEvents()
    }

    public func subscribeHandler(event: String, paramsJSON: String) {
        if !isLoaded {
            pendingEvents.append((event, paramsJSON))
            return
        }
        let evLit = Self.jsStringLiteral(event)
        let body = paramsJSON.isEmpty ? "{}" : paramsJSON
        webView.evaluateJavaScript("WeixinJSBridge.subscribeHandler(\(evLit), \(body), \(webviewId));void 0;", completionHandler: nil)
    }

    public func invokeCallbackHandler(callbackId: Int, resultJSON: String) {
        guard callbackId > 0 else { return }
        let body = resultJSON.isEmpty ? "{}" : resultJSON
        webView.evaluateJavaScript("WeixinJSBridge.invokeCallbackHandler(\(callbackId), \(body));void 0;", completionHandler: nil)
    }

    public func evaluateJS(_ script: String) {
        webView.evaluateJavaScript(script, completionHandler: nil)
    }

    public func teardown() {
        isTornDownFlag = true
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "invokeHandler")
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "publishHandler")
        webView.navigationDelegate = nil
        pendingEvents.removeAll()
        bootContinuation?.resume()
        bootContinuation = nil
    }

    // MARK: - Internal

    fileprivate func handleScriptMessage(name: String, body: Any) {
        guard let dict = body as? [String: Any] else { return }
        if name == "invokeHandler" {
            let event = dict["event"] as? String ?? ""
            let paramsStr = dict["paramsString"] as? String ?? "{}"
            let cbId = (dict["callbackId"] as? Int)
                ?? (dict["callbackId"] as? NSNumber)?.intValue
                ?? Int(dict["callbackId"] as? String ?? "")
                ?? 0
            onViewInvoke(webviewId, event, paramsStr, cbId)
        } else if name == "publishHandler" {
            let event = dict["event"] as? String ?? ""
            let paramsStr = dict["paramsString"] as? String ?? "{}"
            onViewPublish(webviewId, event, paramsStr)
        }
    }

    public func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard !isWebViewReady else { return }
        isWebViewReady = true
        let bootJS = """
        window.__wxConfig = \(baseWxConfigJSON);
        window.__deviceInfo__ = { pixelRatio: \(pixelRatio), width: \(deviceWidth), height: \(deviceHeight) };
        window.__fontFaceRecords__ = window.__fontFaceRecords__ || [];
        void 0;
        """
        Task { @MainActor [weak self] in
            guard let self else { return }
            await self.evalJS(bootJS)
            if !self.waWebviewLibJS.isEmpty {
                await self.evalJS(self.waWebviewLibJS + "\n;void 0;")
            }
            self.resumeBootIfNeeded()
        }
    }

    public func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        resumeBootIfNeeded()
    }

    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        resumeBootIfNeeded()
    }

    public func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        resumeBootIfNeeded()
        guard !isTornDownFlag, isLoaded, !lastPageFrameHTML.isEmpty, !route.isEmpty else { return }
        isWebViewReady = false
        isLoaded = false
        let html = lastPageFrameHTML
        let libJS = waWebviewLibJS
        let cfg = lastWxConfigDict
        let first = lastIsFirstPage
        let vp = webView.bounds.size.width > 0 ? webView.bounds.size : CGSize(width: deviceWidth, height: deviceHeight)
        let dpr = pixelRatio
        let savedRoute = route
        let savedRaw = rawPath
        let savedTab = isTabBarPage
        let savedWin = pageWindowConfig
        let savedScripts = lastScripts
        let savedFonts = lastFontFaceRecords
        Task { @MainActor [weak self] in
            guard let self, !self.isTornDownFlag else { return }
            await self.preload(
                pageFrameHTML: html,
                waWebviewJS: libJS,
                wxConfigDict: cfg,
                isFirstPage: first,
                viewportSize: vp,
                pixelRatio: dpr
            )
            guard !self.isTornDownFlag else { return }
            await self.loadRoute(
                route: savedRoute,
                rawPath: savedRaw,
                isTabBarPage: savedTab,
                pageWindowConfig: savedWin,
                wxConfigDict: cfg,
                isFirstPage: first,
                scripts: savedScripts,
                fontFaceRecords: savedFonts
            )
        }
    }

    public func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
    ) {
        if let frame = navigationAction.targetFrame, !frame.isMainFrame {
            decisionHandler(.allow)
            return
        }
        if let url = navigationAction.request.url {
            let scheme = url.scheme?.lowercased()
            if scheme == MiniProgramPolicy.urlScheme || scheme == "wxfile" || url.absoluteString == "about:blank" {
                decisionHandler(.allow)
                return
            }
        }
        decisionHandler(.cancel)
    }

    private func applyAppearancePolicy(wxConfigDict: [String: Any]) {
        #if canImport(UIKit)
        let supportsDarkMode = (wxConfigDict["darkmode"] as? Bool) ?? false
        webView.overrideUserInterfaceStyle = supportsDarkMode ? .unspecified : .light
        if !supportsDarkMode {
            webView.backgroundColor = .white
            webView.scrollView.backgroundColor = .white
        }
        #endif
    }

    private func flushPendingEvents() {
        guard !pendingEvents.isEmpty else { return }
        let items = pendingEvents
        pendingEvents.removeAll()
        for (ev, params) in items {
            subscribeHandler(event: ev, paramsJSON: params)
        }
    }

    private func loadAssetText(_ path: String) async -> String? {
        guard let payload = try? await assetLoader(sessionId, path),
              let data = Data(base64Encoded: payload.bodyBase64) else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    private func evalJS(_ script: String) async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            webView.evaluateJavaScript(script) { _, _ in
                cont.resume()
            }
        }
    }

    private static func jsonString(_ obj: Any) -> String {
        guard JSONSerialization.isValidJSONObject(obj),
              let data = try? JSONSerialization.data(withJSONObject: obj),
              let s = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return s
    }

    private static func jsStringLiteral(_ str: String) -> String {
        (try? JSONSerialization.data(withJSONObject: [str]))
            .flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"\""
    }
}

#if canImport(UIKit)
@MainActor
public final class MiniProgramPageStackHostView: UIView {
    weak var coordinator: MiniProgramDualRuntimeCoordinator?
    weak var activeWebView: WKWebView?
    weak var refreshControl: UIRefreshControl?
    weak var edgePanGesture: UIScreenEdgePanGestureRecognizer?

    @objc func handlePullDownRefresh(_ sender: UIRefreshControl) {
        coordinator?.triggerPullDownRefresh()
    }

    @objc func handleEdgeSwipeBack(_ gesture: UIScreenEdgePanGestureRecognizer) {
        if gesture.state == .recognized {
            coordinator?.navigateBack(delta: 1)
        }
    }
}

public struct MiniProgramPageStackContainerView: UIViewRepresentable {
    public let coordinator: MiniProgramDualRuntimeCoordinator
    public let state: MiniProgramRuntimeState

    public init(coordinator: MiniProgramDualRuntimeCoordinator, state: MiniProgramRuntimeState) {
        self.coordinator = coordinator
        self.state = state
    }

    public func makeUIView(context: Context) -> MiniProgramPageStackHostView {
        let host = MiniProgramPageStackHostView(frame: .zero)
        host.coordinator = coordinator
        host.clipsToBounds = true
        return host
    }

    public func updateUIView(_ host: MiniProgramPageStackHostView, context: Context) {
        let _ = state.pageStackRevision
        host.coordinator = coordinator
        let activePage = coordinator.currentPage
        let allPages = coordinator.allLivePages

        let activeSet = Set(allPages.map { ObjectIdentifier($0.webView) })
        for sub in host.subviews where sub is WKWebView {
            if !activeSet.contains(ObjectIdentifier(sub)) {
                sub.removeFromSuperview()
            }
        }

        for page in allPages {
            let wv = page.webView
            if wv.superview !== host {
                wv.frame = host.bounds
                wv.autoresizingMask = [.flexibleWidth, .flexibleHeight]
                host.addSubview(wv)
            } else if !host.bounds.isEmpty && wv.frame != host.bounds {
                wv.frame = host.bounds
            }
            let isTop = (page === activePage)
            wv.isHidden = !isTop
            if isTop {
                host.bringSubviewToFront(wv)
            }
        }

        if let topWV = activePage?.webView {
            if host.activeWebView !== topWV {
                host.activeWebView = topWV
                if let oldPan = host.edgePanGesture {
                    oldPan.view?.removeGestureRecognizer(oldPan)
                }
                let pan = UIScreenEdgePanGestureRecognizer(target: host, action: #selector(MiniProgramPageStackHostView.handleEdgeSwipeBack(_:)))
                pan.edges = .left
                topWV.addGestureRecognizer(pan)
                host.edgePanGesture = pan
            }
            host.edgePanGesture?.isEnabled = state.pageDepth > 1 && !state.disableSwipeBack

            if state.pullDownRefreshEnabled {
                if topWV.scrollView.refreshControl == nil {
                    let rc = UIRefreshControl()
                    rc.addTarget(host, action: #selector(MiniProgramPageStackHostView.handlePullDownRefresh(_:)), for: .valueChanged)
                    topWV.scrollView.refreshControl = rc
                    host.refreshControl = rc
                    if state.refreshControl !== rc { state.refreshControl = rc }
                } else {
                    let rc = topWV.scrollView.refreshControl
                    host.refreshControl = rc
                    if state.refreshControl !== rc { state.refreshControl = rc }
                }
            } else if topWV.scrollView.refreshControl != nil {
                topWV.scrollView.refreshControl = nil
                host.refreshControl = nil
                if state.refreshControl != nil { state.refreshControl = nil }
            }
        }
    }
}
#elseif canImport(AppKit)
public struct MiniProgramPageStackContainerView: NSViewRepresentable {
    public let coordinator: MiniProgramDualRuntimeCoordinator
    public let state: MiniProgramRuntimeState

    public init(coordinator: MiniProgramDualRuntimeCoordinator, state: MiniProgramRuntimeState) {
        self.coordinator = coordinator
        self.state = state
    }

    public func makeNSView(context: Context) -> NSView {
        let view = NSView(frame: .zero)
        view.wantsLayer = true
        return view
    }

    public func updateNSView(_ host: NSView, context: Context) {
        let _ = state.pageStackRevision
        let activePage = coordinator.currentPage
        let allPages = coordinator.allLivePages

        let activeSet = Set(allPages.map { ObjectIdentifier($0.webView) })
        for sub in host.subviews where sub is WKWebView {
            if !activeSet.contains(ObjectIdentifier(sub)) {
                sub.removeFromSuperview()
            }
        }

        for page in allPages {
            let wv = page.webView
            if wv.superview !== host {
                wv.frame = host.bounds
                wv.autoresizingMask = [.width, .height]
                host.addSubview(wv)
            } else if !host.bounds.isEmpty && wv.frame != host.bounds {
                wv.frame = host.bounds
            }
            wv.isHidden = (page !== activePage)
        }
    }
}
#endif
#endif
