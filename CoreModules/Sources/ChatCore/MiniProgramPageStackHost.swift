import Foundation
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import WebKit
import ImageIO
import UniformTypeIdentifiers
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
        guard message.frameInfo.isMainFrame else { return }
        target?.handleScriptMessage(name: message.name, body: message.body)
    }
}

/// Runtime overrides are scoped to a webview, including inactive tabs.
struct MiniProgramPageAppearance: Equatable {
    var background: String?
    var top: String?
    var bottom: String?
    var light: Bool?
    var topText: String?

    mutating func apply(_ method: String, params: [String: Any]) -> Bool {
        switch method {
        case "setTopBarText":
            guard let value = (params["text"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !value.isEmpty, value.count <= 128 else { return false }
            topText = value
        case "setBackgroundTextStyle":
            guard let style = params["textStyle"] as? String, ["light","dark"].contains(style) else { return false }
            light = style == "light"
        case "setBackgroundColor":
            let keys = ["backgroundColor", "backgroundColorTop", "backgroundColorBottom"]
            let supplied = keys.filter { params[$0] != nil }
            guard !supplied.isEmpty, supplied.allSatisfy({
                (params[$0] as? String)?.range(of: "^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$", options: .regularExpression) != nil
            }) else { return false }
            background = params[keys[0]] as? String ?? background
            top = params[keys[1]] as? String ?? top
            bottom = params[keys[2]] as? String ?? bottom
        default: return false
        }
        return true
    }
}

/// Single View-layer `WKWebView` hosting official `WAPageFrame.html` + `WAWebview.js`
/// plus page-specific WXML/WXSS scripts (`page-frame.js`, `app-wxss.js`, `webview.app.js`, etc.).
@MainActor
public final class MiniProgramPageViewInstance: NSObject, WKNavigationDelegate, WKUIDelegate {
    public let webviewId: Int
    public let webView: WKWebView
    public var route: String = ""
    public var rawPath: String = ""
    public var isTabBarPage: Bool = false
    public var isPreloaded: Bool = false
    var menu = MiniProgramMenuState()
    var unloadConfirmation: String?
    var appearance = MiniProgramPageAppearance()
    var mediaLoads: [String: UUID] = [:]
    var mapLoads: [String: UUID] = [:]
    var facePermission: UUID?
    var faceAuthorized = false
    var faceJob: Task<String?, Never>?
    func stopFaceDetection() {
        #if os(iOS)
        if let facePermission { capturePermissions?.cancelDecision(owner: facePermission) }
        #endif
        facePermission = nil
        faceAuthorized = false
        faceJob?.cancel()
        faceJob = nil
    }
    var blePeripheral: MiniProgramBLEPeripheral?
    #if os(iOS)
    var tagReader: MiniProgramNDEFReader?
    var tagTicket: UUID?
    func stopTagReader() {
        if let owner = tagTicket { capturePermissions?.cancelDecision(owner: owner) }
        tagTicket = nil
        tagReader?.stop()
        tagReader = nil
    }
    #endif
    func closePeripheral() {
        blePeripheral?.close()
        blePeripheral = nil
    }
    var renderer: MiniProgramWebRenderer?
    var mediaStreams: [String: MiniProgramHLS] = [:]
    // VOD plans survive ENDLIST so scrubbing back into evicted media can reopen it.
    var completedMedia: [String: MiniProgramHLS] = [:]
    var pageNetwork: MiniProgramNetworkManager?
    #if canImport(AVFoundation)
    var videoJobs: [UUID: Task<MiniProgramVideo.Result, Error>] = [:]
    private func cancelVideoJobs() {
        videoJobs.values.forEach { $0.cancel() }
        videoJobs.removeAll()
    }
    #endif
    let canvasManager = MiniProgramCanvasManager()
    var canvasLinks: [String:String] = [:]
    weak var canvasRuntime: MiniProgramServiceRuntime?
    var domCanvases = Set<String>()
    private var pendingFrames = [String: MiniProgramCanvasFrame]()
    private var painting = Set<String>()

    func removeDOMCanvas(_ id: String, token: String) {
        guard canvasLinks[id] == token, domCanvases.remove(id) != nil else { return }
        canvasRuntime?.detachCanvas(id, token: token)
        canvasLinks[id] = nil
        pendingFrames[token] = nil
        canvasManager.removeCanvas(id: id)
    }

    /// Keep the actual wx-canvas in the DOM for transforms, clipping, scroll
    /// and hit testing. Only the latest pending frame survives a slow WebView.
    private func paintDOMCanvas(_ id: String, token: String, frame: MiniProgramCanvasFrame) {
        pendingFrames[token] = frame
        guard painting.insert(token).inserted else { return }
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { painting.remove(token); pendingFrames[token] = nil }
            while let frame = pendingFrames.removeValue(forKey: token), canvasLinks[id] == token, !isTornDownFlag {
                let png = await Task.detached(priority: .userInitiated) { () -> String? in
                    if let encoded = frame.png { return encoded.base64EncodedString() }
                    let bytes = NSMutableData()
                    guard let dest = CGImageDestinationCreateWithData(bytes, UTType.png.identifier as CFString, 1, nil)
                    else { return nil }
                    CGImageDestinationAddImage(dest, frame.image, nil)
                    guard CGImageDestinationFinalize(dest), bytes.length <= 36 * 1024 * 1024 else { return nil }
                    return (bytes as Data).base64EncodedString()
                }.value
                guard !isTornDownFlag, canvasLinks[id] == token, let png else { return }
                _ = try? await webView.callAsyncJavaScript("""
                    const root = Array.from(document.querySelectorAll("wx-canvas")).find(
                        n => String(n.__wxElement?._canvasNumber) === key);
                    const surface = root?.querySelector("canvas");
                    if (!surface) return;
                    const image = new Image();
                    image.src = "data:image/png;base64," + pixels;
                    await image.decode();
                    if (!surface.isConnected || String(root.__wxElement?._canvasNumber) !== key) return;
                    const ctx = surface.getContext("2d");
                    if (!ctx) return;
                    if (surface.width !== image.width) surface.width = image.width;
                    if (surface.height !== image.height) surface.height = image.height;
                    ctx.save();
                    ctx.setTransform(1,0,0,1,0,0);
                    ctx.globalCompositeOperation = "copy";
                    ctx.drawImage(image,0,0);
                    ctx.restore();
                    """, arguments: ["key": id, "pixels": png], in: nil, contentWorld: .page)
            }
        }
    }

    func presentCanvas(_ id:String, token:String, image:CGImage, png:Data? = nil) {
        guard !isTornDownFlag, canvasLinks[id] == token, canvasManager.instance(id) != nil,
              canvasManager.replacePixels(id:id, image:image) else { return }
        if domCanvases.contains(id) { paintDOMCanvas(id, token: token, frame:MiniProgramCanvasFrame(image:image,png:png)); return }
        #if canImport(UIKit)
        canvasViews[id]?.image = UIImage(cgImage:image)
        #endif
    }
    #if canImport(UIKit)
    var canvasViews: [String: UIImageView] = [:]
    #endif
    #if os(iOS)
    private weak var orientationScene: UIWindowScene?
    private var initialOrientation: UIInterfaceOrientationMask?
    private var orientationRequest: UUID?
    private(set) var requestedOrientation: String?

    /// Ask only the window containing this page. Do not force UIDevice state
    /// or acknowledge a rotation that the host's scene policy refused.
    func requestOrientation(_ value: String) async -> Bool {
        guard let scene = webView.window?.windowScene, scene.activationState == .foregroundActive,
              orientationRequest == nil, !isTornDownFlag else { return false }
        let mask: UIInterfaceOrientationMask
        switch value {
        case "portrait": mask = .portrait
        case "landscape": mask = .landscape
        case "auto": mask = .allButUpsideDown
        default: return false
        }
        if initialOrientation == nil {
            orientationScene = scene
            initialOrientation = scene.interfaceOrientation.isLandscape ? .landscape : .portrait
        }
        let prior = requestedOrientation
        let ticket = UUID()
        orientationRequest = ticket
        requestedOrientation = value
        var success = false
        defer {
            if orientationRequest == ticket {
                orientationRequest = nil
                if !success { requestedOrientation = prior }
            }
        }
        scene.requestGeometryUpdate(.iOS(interfaceOrientations: mask)) { [weak self] _ in
            guard let self, self.orientationRequest == ticket else { return }
            self.orientationRequest = nil
            self.requestedOrientation = prior
        }
        for _ in 0..<30 {
            do { try await Task.sleep(for: .milliseconds(40)) } catch { return false }
            guard orientationRequest == ticket, !isTornDownFlag, scene.activationState == .foregroundActive,
                  webView.window?.windowScene === scene else { return false }
            let orientation = scene.interfaceOrientation
            if value == "auto" || (value == "landscape" ? orientation.isLandscape : orientation == .portrait) {
                success = true
                return true
            }
        }
        return false
    }

    private func restoreOrientation() {
        orientationRequest = nil
        if requestedOrientation != nil, let scene = orientationScene, let initialOrientation,
           scene.activationState == .foregroundActive {
            scene.requestGeometryUpdate(.iOS(interfaceOrientations: initialOrientation)) { _ in }
        }
        initialOrientation = nil
        requestedOrientation = nil
        orientationScene = nil
    }

    weak var capturePermissions: MiniProgramHostPermissions?
    var camera: MiniProgramPageCamera?
    var cameraOptions: MiniProgramCameraOptions?
    var cameraRequest: UUID?
    var frameRequest: UUID?
    func stopFrames() {
        if let frameRequest { capturePermissions?.cancelDecision(owner: frameRequest) }
        frameRequest = nil
        camera?.stopFrames()
    }
    var livePusher: MiniProgramLivePusher?
    var livePusherOptions: MiniProgramLiveOptions?
    var livePusherRequest: UUID?
    var livePusherInserting = false
    var livePusherMode: MiniProgramLiveOptions.Mode = .idle

    func stopPusher(removing: Bool = false) {
        if let livePusherRequest { capturePermissions?.cancelDecision(owner: livePusherRequest) }
        livePusherRequest = nil
        livePusher?.close()
        livePusher = nil
        livePusherMode = .idle
        if removing || livePusherInserting { livePusherOptions = nil }
        livePusherInserting = false
    }

    func stopCamera(removing: Bool = false) {
        stopFrames()
        if let cameraRequest { capturePermissions?.cancelDecision(owner: cameraRequest) }
        cameraRequest = nil
        camera?.close()
        camera = nil
        if removing { cameraOptions = nil }
    }
    #endif

    func suspendMedia() {
        mapLoads.removeAll()
        closePeripheral()
        stopFaceDetection()
        #if os(iOS)
        restoreOrientation()
        stopTagReader()
        stopCamera()
        stopPusher()
        #endif
        #if canImport(AVFoundation)
        cancelVideoJobs()
        #endif
        mediaLoads.removeAll()
        evaluateJS("window.__ltEditor?.suspend();window.__ltPageStages?.forEach(s => s.cancel());window.__ltPageVideos?.forEach(v => v.pause());void 0;")
    }
    #if canImport(UIKit)
    private var overscroll: (UIView, UIView)?

    func applyBackground(_ appearance: MiniProgramPageAppearance) {
        let scroll = webView.scrollView
        func color(_ raw: String?) -> UIColor? {
            raw.flatMap { Color(hexString: $0) }.map { UIColor($0) }
        }
        let base = color(appearance.background) ?? .systemBackground
        scroll.backgroundColor = base
        webView.underPageBackgroundColor = base
        webView.backgroundColor = base
        scroll.refreshControl?.tintColor = appearance.light == true ? .white : .darkGray
        guard appearance.top != nil || appearance.bottom != nil || overscroll != nil else { return }
        if overscroll == nil {
            let upper = UIView(), lower = UIView()
            for view in [upper, lower] {
                view.isUserInteractionEnabled = false
                view.translatesAutoresizingMaskIntoConstraints = false
                scroll.insertSubview(view, at: 0)
                NSLayoutConstraint.activate([
                    view.widthAnchor.constraint(equalTo: scroll.frameLayoutGuide.widthAnchor),
                    view.heightAnchor.constraint(equalTo: scroll.frameLayoutGuide.heightAnchor),
                    view.leftAnchor.constraint(equalTo: scroll.contentLayoutGuide.leftAnchor)
                ])
            }
            upper.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor).isActive = true
            lower.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor).isActive = true
            overscroll = (upper, lower)
        }
        overscroll?.0.backgroundColor = color(appearance.top) ?? base
        overscroll?.1.backgroundColor = color(appearance.bottom) ?? base
    }
    #endif
    public var isLoaded: Bool = false
    public var pageWindowConfig: [String: Any] = [:]

    private let sessionId: String
    private let appId: String
    private let assetLoader: MiniProgramAssetLoader
    private let fileSystem: MiniProgramFileSystem
    private let pageContentPolicy: String
    private let onViewInvoke: (_ webviewId: Int, _ event: String, _ paramsJSON: String, _ callbackId: Int) -> Void
    private let onViewPublish: (_ webviewId: Int, _ event: String, _ paramsJSON: String) -> Void

    private var schemeHandler: MiniProgramURLSchemeHandler?
    private var wxFileHandler: MiniProgramWxFileSchemeHandler?
    private var isWebViewReady = false
    private(set) var loadError: String?
    var onProcessFailure: ((Int) -> Void)?
    #if os(iOS)
    var onCaptureChanged: ((Bool) -> Void)?
    var isScreenCaptured: Bool? {
        guard webView.window != nil else { return nil }
        switch webView.traitCollection.sceneCaptureState {
        case .active: return true
        case .inactive: return false
        default: return nil
        }
    }
    #endif
    private var bootTimeout: Task<Void, Never>?
    private var bootGeneration = 0
    private var bootContinuation: CheckedContinuation<Void, Never>?
    private var pendingEvents: [(String, String)] = []
    private var waWebviewLibJS: String = ""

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
        networkManager: MiniProgramNetworkManager? = nil,
        onViewInvoke: @escaping (_ webviewId: Int, _ event: String, _ paramsJSON: String, _ callbackId: Int) -> Void,
        onViewPublish: @escaping (_ webviewId: Int, _ event: String, _ paramsJSON: String) -> Void
    ) {
        self.webviewId = webviewId
        self.sessionId = sessionId
        self.appId = appId
        self.assetLoader = assetLoader
        self.fileSystem = fileSystem
        self.pageContentPolicy = networkManager?.pageContentPolicy ?? MiniProgramNetworkPolicy(.init()).pageContentPolicy
        self.onViewInvoke = onViewInvoke
        self.onViewPublish = onViewPublish

        let config = WKWebViewConfiguration()
        let uuid = MiniProgramPolicy.dataStoreUUID(account: accountUsername, appId: appId)
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: uuid)
        #if os(iOS)
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        #endif

        let wxAppHandler = MiniProgramURLSchemeHandler(sessionId: sessionId, assetLoader: assetLoader, networkManager: networkManager)
        let wxFileHandler = MiniProgramWxFileSchemeHandler(fileSystem: fileSystem)
        config.setURLSchemeHandler(wxAppHandler, forURLScheme: MiniProgramPolicy.urlScheme)
        config.setURLSchemeHandler(wxAppHandler, forURLScheme: "webphttps")
        config.setURLSchemeHandler(wxFileHandler, forURLScheme: "wxfile")

        self.webView = WKWebView(frame: .zero, configuration: config)
        self.schemeHandler = wxAppHandler
        self.wxFileHandler = wxFileHandler
        super.init()

        let proxy = WeakScriptMessageProxy(target: self)
        config.userContentController.add(proxy, name: "invokeHandler")
        config.userContentController.add(proxy, name: "publishHandler")
        webView.navigationDelegate = self
        webView.uiDelegate = self
        #if canImport(UIKit)
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        #if os(iOS)
        webView.registerForTraitChanges([UITraitSceneCaptureState.self]) { [weak self] (_: WKWebView, _: UITraitCollection) in
            guard let self, !self.isTornDownFlag, let active = self.isScreenCaptured else { return }
            self.onCaptureChanged?(active)
        }
        #endif
        #endif
    }

    static func viewConfiguration(_ source: [String: Any]) -> [String: Any] {
        guard source["platform"] as? String == "ios" else { return source }
        // Our overlays use page coordinates, not private WKWebView subviews.
        // The public library spells its non-mixed rendering mode "seperated".
        var result = source
        func separated(_ layer: Any?) -> [String: Any] {
            var window = layer as? [String: Any] ?? [:]
            window["renderingMode"] = "seperated"
            window["mixedRenderComponents"] = [String]()
            return window
        }
        var global = source["global"] as? [String: Any] ?? [:]
        global["window"] = separated(global["window"])
        result["global"] = global
        if source["window"] != nil { result["window"] = separated(source["window"]) }
        return result
    }

    public func preload(
        pageFrameHTML: String,
        waWebviewJS: String,
        wxConfigDict: [String: Any],
        isFirstPage: Bool,
        viewportSize: CGSize,
        pixelRatio: Double
    ) async {
        guard !isTornDownFlag, bootContinuation == nil else { return }
        guard !waWebviewJS.isEmpty, let head = pageFrameHTML.range(of:"<head>",options:.caseInsensitive) else {
            loadError = "缺少小程序视图基础库"
            return
        }
        isPreloaded = false
        loadError = nil
        bootGeneration += 1
        let generation = bootGeneration
        self.waWebviewLibJS = waWebviewJS

        self.deviceWidth = max(320, Int(viewportSize.width.rounded()))
        self.deviceHeight = max(480, Int(viewportSize.height.rounded()))
        self.pixelRatio = max(1.0, pixelRatio)

        var cfg = wxConfigDict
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
            guard let baseURL = URL(string: "\(MiniProgramPolicy.urlScheme)://\(appId.isEmpty ? "app" : appId)/page-frame.html") else {
                self.resumeBootIfNeeded("小程序页面地址无效")
                return
            }
            let meta = "<meta http-equiv=\"Content-Security-Policy\" content=\"\(self.pageContentPolicy)\">"
            var html = pageFrameHTML
            html.insert(contentsOf: meta, at: head.upperBound)
            self.webView.loadHTMLString(html, baseURL: baseURL)
            bootTimeout = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(10)) } catch { return }
                guard let self, generation == self.bootGeneration else { return }
                self.resumeBootIfNeeded("视图基础库加载超时")
            }
        }
        isPreloaded = loadError == nil && !isTornDownFlag && !Task.isCancelled
    }

    private func resumeBootIfNeeded(_ failure: String? = nil) {
        guard let cont = bootContinuation else { return }
        bootTimeout?.cancel()
        bootTimeout = nil
        bootContinuation = nil
        if let failure { loadError = failure }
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
        guard isPreloaded, !isTornDownFlag, !Task.isCancelled else { return }
        isLoaded = false
        self.route = route
        self.rawPath = rawPath
        self.isTabBarPage = isTabBarPage
        self.pageWindowConfig = pageWindowConfig

        applyAppearancePolicy(wxConfigDict: wxConfigDict)

        var cfg = wxConfigDict
        cfg["isFirstPage"] = isFirstPage
        cfg["path"] = "\(route).html"
        cfg["renderer"] = "webview"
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

        do { try await renderer?.prepare(in:webView) }
        catch { loadError = "页面布局初始化失败"; return }
        for scriptPath in scripts {
            guard loadError == nil, !isTornDownFlag, !Task.isCancelled else { return }
            guard let code = await loadAssetText(scriptPath) else {
                loadError = "页面资源缺失：\(scriptPath.prefix(140))"
                return
            }
            if !code.isEmpty { await evalJS(code + "\n;void 0;", source: scriptPath) }
        }
        guard loadError == nil, !isTornDownFlag, !Task.isCancelled else { return }
        if let renderer {
            do {
                let compiled = try await renderer.activate(in:webView)
                if !compiled && renderer.skyline {
                    let raw = await loadAssetText("/\(route).wxml")
                    let package = MiniProgramTemplatePackage(renderer: renderer, config: wxConfigDict) { [weak self] path in
                        guard let self, !self.isTornDownFlag, !Task.isCancelled else { return nil }
                        return await self.loadAssetText(path)
                    }
                    if let raw, !raw.isEmpty, let page = try? await package.page(raw) {
                        guard !isTornDownFlag, !Task.isCancelled,
                              try await renderer.activate(in: webView, template: page.tree, style: page.style, units: page.units)
                        else { loadError = "页面模板注册失败"; return }
                    } else if scripts.isEmpty {
                        loadError = raw?.isEmpty == false
                            ? "此页缺少 WebView 资源，所提供的 WXML 无法兼容渲染。"
                            : "此页仅提供 Skyline 渲染，未找到兼容的 WebView 资源。"
                        return
                    }
                }
            } catch { loadError = "页面模板初始化失败"; return }
        }
        guard !isTornDownFlag, !Task.isCancelled, loadError == nil else { return }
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
        guard !isTornDownFlag else { return }
        isTornDownFlag = true
        closePeripheral()
        stopFaceDetection()
        pageNetwork?.cancelAll()
        pageNetwork = nil
        for (id,token) in canvasLinks { canvasRuntime?.detachCanvas(id,token:token) }
        canvasLinks.removeAll()
        pendingFrames.removeAll()
        domCanvases.removeAll()
        canvasRuntime = nil
        canvasManager.teardown()
        #if canImport(UIKit)
        canvasViews.values.forEach { $0.removeFromSuperview() }
        canvasViews.removeAll()
        #endif
        #if os(iOS)
        restoreOrientation()
        stopTagReader()
        stopCamera(removing: true)
        stopPusher(removing: true)
        #endif
        #if canImport(AVFoundation)
        cancelVideoJobs()
        #endif
        mediaLoads.removeAll()
        mediaStreams.removeAll()
        completedMedia.removeAll()
        isLoaded = false
        isPreloaded = false
        webView.stopLoading()
        bootTimeout?.cancel()
        bootTimeout = nil
        onProcessFailure = nil
        #if os(iOS)
        onCaptureChanged = nil
        #endif
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "invokeHandler")
        webView.configuration.userContentController.removeScriptMessageHandler(forName: "publishHandler")
        webView.navigationDelegate = nil
        webView.uiDelegate = nil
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
        guard !isWebViewReady, !isTornDownFlag, bootContinuation != nil else { return }
        isWebViewReady = true
        let bootJS = """
        window.__wxConfig = \(baseWxConfigJSON);
        window.__deviceInfo__ = { pixelRatio: \(pixelRatio), width: \(deviceWidth), height: \(deviceHeight) };
        window.__fontFaceRecords__ = window.__fontFaceRecords__ || [];
        void 0;
        """
        Task { @MainActor [weak self] in
            guard let self else { return }
            await self.evalJS(bootJS, source: "wxConfig")
            if !self.waWebviewLibJS.isEmpty {
                await self.evalJS(self.waWebviewLibJS + "\n;void 0;", source: "WAWebview.js")
            }
            self.resumeBootIfNeeded()
        }
    }

    public func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        resumeBootIfNeeded("小程序页面加载失败：\(error.localizedDescription)")
    }

    public func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        resumeBootIfNeeded("小程序页面无法打开：\(error.localizedDescription)")
    }

    public func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        guard !isTornDownFlag else { return }
        #if os(iOS)
        stopCamera(removing: true)
        stopPusher(removing: true)
        #endif
        // Do not automatically replay app actions into a fresh document.
        loadError = "页面进程已停止，请重新加载"
        isLoaded = false
        isPreloaded = false
        resumeBootIfNeeded(loadError)
        onProcessFailure?(webviewId)
    }

    public func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
    ) {
        guard let frame = navigationAction.targetFrame, let url = navigationAction.request.url else {
            decisionHandler(.cancel)
            return
        }
        if !frame.isMainFrame {
            // Internal rendering helpers use blank iframes. A business web-view
            // is a separate host with its own domain policy, not a child here.
            decisionHandler(["about:blank", "about:srcdoc"].contains(url.absoluteString) ? .allow : .cancel)
            return
        }
        let host = appId.isEmpty ? "app" : appId.lowercased()
        let trusted = url.scheme?.lowercased() == MiniProgramPolicy.urlScheme && url.host?.lowercased() == host
            && url.path == "/page-frame.html" && url.user == nil && url.password == nil && url.port == nil
        decisionHandler(bootContinuation != nil && (trusted || url.absoluteString == "about:blank") ? .allow : .cancel)
    }

    // Device access is brokered by the per-app permission and component host.
    public func webView(_ webView: WKWebView, decideMediaCapturePermissionsFor origin: WKSecurityOrigin,
                        initiatedBy frame: WKFrameInfo, type: WKMediaCaptureType) async -> WKPermissionDecision { .deny }

    #if os(iOS)
    public func webView(_ webView: WKWebView, requestDeviceOrientationAndMotionPermissionFor origin: WKSecurityOrigin,
                        initiatedByFrame frame: WKFrameInfo,
                        decisionHandler: @escaping @MainActor @Sendable (WKPermissionDecision) -> Void) {
        decisionHandler(.deny)
    }
    #endif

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

    private func evalJS(_ script: String, source: String = "页面初始化") async {
        guard loadError == nil, !isTornDownFlag else { return }
        do { _ = try await webView.evaluateJavaScript(script) }
        catch { loadError = "\(source.prefix(140)) 执行失败（\((error as NSError).code)）" }
    }

    func hasRenderedContent() async -> Bool {
        guard isLoaded, !isTornDownFlag, loadError == nil else { return false }
        let script = """
        (() => {
          const body = document.body;
          if (!body) return false;
          if ((body.innerText || '').trim().length) return true;
          const nodes = body.querySelectorAll('*');
          for (let i = 0; i < Math.min(nodes.length, 1024); ++i) {
            const n = nodes[i], tag = n.localName;
            if (['script','style','link','template','wx-page','wx-page-body','wx-page-container'].includes(tag)) continue;
            if (tag === 'div' && !n.childElementCount && !n.getAttribute('style') && !n.className) continue;
            const rect = n.getBoundingClientRect();
            if (rect.width > 0 && rect.height > 0 && getComputedStyle(n).visibility !== 'hidden') return true;
          }
          return false;
        })()
        """
        return (try? await webView.evaluateJavaScript(script) as? Bool) ?? false
    }

    func inject(_ script: String) async -> Bool {
        guard !script.isEmpty, !isTornDownFlag, loadError == nil else { return false }
        do {
            _ = try await webView.evaluateJavaScript(script + "\n;void 0;")
            return !isTornDownFlag
        } catch { return false }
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
            activePage?.applyBackground(state.pageAppearance)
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
