import Foundation
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import CryptoKit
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

/// Display-only resources, not grants for wx.request or wx.downloadFile.
@MainActor
enum MiniProgramMutongAssets {
    static func permitted(_ session: MiniProgramSessionHandle) -> Bool {
        let launch = session.launchInfo
        return session.metadata.appId == "wxc3615ba7c5ae2ea2" && launch.appId == session.metadata.appId
            && session.metadata.appVersion > 0 && launch.versionType == 0
            && launch.localWxapkgBase64 == nil && !launch.isBuiltInDemo
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    static func anonymousClient() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.httpMaximumConnectionsPerHost = 4
        config.timeoutIntervalForResource = 15
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }

    private static let fontPath = "//at.alicdn.com/t/c/font_1629844_i7tvipn4lfq.woff2?t=1732196845915"
    private static var fontLoad: Task<String?, Never>?

    // Accept only the original declaration and its associated CSS rules.
    // The application cannot supply a URL, request headers or executable JS.
    static func iconRules(in script: String) -> String? {
        let declaration = #"@font-face{font-family:iconfont;src:url(\x22"# +
            fontPath.replacingOccurrences(of: "=", with: #"\x3d"#) + #"\x22)"#
        guard let start = script.range(of: declaration)?.upperBound else { return nil }
        let suffix = script[start...].prefix(8192)
        guard let end = suffix.range(of: ");")?.lowerBound else { return nil }
        let rules = String(suffix[..<end])
        return rules.contains("icon-address:before") && rules.contains("icon-ej:before") ? rules : nil
    }

    static func iconFont() async -> String? {
        if let fontLoad { return await fontLoad.value }
        let task = Task<String?, Never> {
            guard let url = URL(string: "https:" + fontPath) else { return nil }
            let client = anonymousClient()
            defer { client.invalidateAndCancel() }
            var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
            request.httpShouldHandleCookies = false
            do {
                let (bytes, response) = try await client.bytes(for: request)
                guard let http = response as? HTTPURLResponse, http.statusCode == 200, http.url == url,
                      http.expectedContentLength <= 9212 else { return nil }
                var data = Data()
                for try await byte in bytes {
                    guard data.count < 9212 else { return nil }
                    data.append(byte)
                }
                guard data.count == 9212, data.starts(with: "wOF2".utf8),
                      SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined()
                        == "aedf1f07d47247598a2d2c43858bd9dadae452497e1b38eb39da3266576d1141"
                else { return nil }
                return data.base64EncodedString()
            } catch { return nil }
        }
        fontLoad = task
        let result = await task.value
        if result == nil { fontLoad = nil }
        return result
    }
}

/// A display-only source for public company logos, not a Mini Program
/// download grant. Only the isolated view script receives a resized raster.
@MainActor
final class MiniProgramCompanyLogo: NSObject, WKScriptMessageHandlerWithReply {
    nonisolated static func request(_ path: String) -> URLRequest? {
        guard path.utf8.count <= 160,
              path.range(of: #"^/data/logo/[A-Za-z0-9_-]{1,128}\.(?i:png|jpe?g|webp|gif)\z"#,
                         options: .regularExpression) != nil,
              let url = URL(string: "https://www.xumurc.com" + path) else { return nil }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.httpShouldHandleCookies = false
        return request
    }

    private let client: URLSession
    private weak var view: WKWebView?

    init(view: WKWebView) {
        self.view = view
        client = MiniProgramMutongAssets.anonymousClient()
    }

    deinit {
        client.invalidateAndCancel()
    }

    func stop() {
        view = nil
        client.invalidateAndCancel()
    }

    func userContentController(
        _ userContentController: WKUserContentController, didReceive message: WKScriptMessage,
        replyHandler: @escaping @MainActor @Sendable (Any?, String?) -> Void
    ) {
        guard message.frameInfo.isMainFrame, let view, message.webView === view,
              let path = message.body as? String, let request = Self.request(path) else {
            replyHandler(nil, nil)
            return
        }
        Task { [weak self, client] in
            let data = try? await Self.thumbnail(request, client: client)
            replyHandler(self?.view == nil ? nil : data, nil)
        }
    }

    private nonisolated static func thumbnail(_ request: URLRequest, client: URLSession) async throws -> String? {
        let (bytes, response) = try await client.bytes(for: request)
        defer { bytes.task.cancel() }
        let limit = 2 * 1024 * 1024
        guard let http = response as? HTTPURLResponse, http.statusCode == 200, http.url == request.url,
              http.expectedContentLength <= limit,
              ["image/png","image/jpeg","image/webp","image/gif"].contains(http.mimeType ?? "") else { return nil }
        var data = Data()
        for try await byte in bytes {
            guard data.count < limit else { return nil }
            data.append(byte)
        }
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let type = CGImageSourceGetType(source) as String?,
              [UTType.png, .jpeg, .webP, .gif].contains(where: { $0.identifier == type }),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: 180,
                kCGImageSourceCreateThumbnailWithTransform: true
              ] as CFDictionary) else { return nil }
        let png = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(png, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, nil)
        guard CGImageDestinationFinalize(dest) else { return nil }
        return "data:image/png;base64," + (png as Data).base64EncodedString()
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

    // In memory only. Never capture a form, credentials, HTML or pixels.
    private(set) var awaitingRecoveredPaint = false
    private(set) var packageEnded = false
    private var savedScrollTop: Double = 0
    private var scrollToRestore: Double?

    func beginReattachment(from previous: MiniProgramPageViewInstance) {
        guard previous.documentLost, previous.webviewId == webviewId, previous.sessionId == sessionId else { return }
        awaitingRecoveredPaint = true
        savedScrollTop = previous.scrollToRestore ?? previous.savedScrollTop
        if savedScrollTop > 0 { scrollToRestore = savedScrollTop }
    }

    func abandonUnpaintedDocument() {
        guard awaitingRecoveredPaint, acceptsDocumentEvents else { return }
        documentLost = true
        teardown()
    }

    func restoreViewportAfterPaint() {
        awaitingRecoveredPaint = false
        guard let top = scrollToRestore, acceptsDocumentEvents, isLoaded else { return }
        scrollToRestore = nil
        // An explicit position chosen by the page or the user takes priority.
        webView.callAsyncJavaScript(
            "if (window.scrollY === 0) window.scrollTo(0, topOffset);",
            arguments: ["topOffset": top], in: nil, in: .defaultClient, completionHandler: nil)
    }

    private func rememberViewport() {
        guard acceptsDocumentEvents, isLoaded, scrollToRestore == nil, route != "game.js" else { return }
        #if os(iOS)
        let view = webView.scrollView
        let top = Double((view.contentOffset.y + view.adjustedContentInset.top) / max(0.1, view.zoomScale))
        if top.isFinite { savedScrollTop = max(0, min(10_000_000, top)) }
        #else
        webView.callAsyncJavaScript("return window.scrollY;", arguments: [:], in: nil,
                                    in: .defaultClient) { [weak self] result in
            guard let self, self.acceptsDocumentEvents, case .success(let raw) = result,
                  let top = raw as? Double, top.isFinite else { return }
            self.savedScrollTop = max(0, min(10_000_000, top))
        }
        #endif
    }

    func suspendMedia() {
        rememberViewport()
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
    var gameFileReply: (@MainActor (String) async -> String?)?
    var gameStorageReply: (@MainActor (String) -> Bool)?
    public var pageWindowConfig: [String: Any] = [:]

    private let sessionId: String
    private let appId: String
    private let assetLoader: MiniProgramAssetLoader
    private let fileSystem: MiniProgramFileSystem
    private let pageContentPolicy: String
    var displayPolicy: MiniProgramNetworkPolicy?
    private let onViewInvoke: (_ webviewId: Int, _ event: String, _ paramsJSON: String, _ callbackId: Int) -> Void
    private let onViewPublish: (_ webviewId: Int, _ event: String, _ paramsJSON: String) -> Void

    private var schemeHandler: MiniProgramURLSchemeHandler?
    private var wxFileHandler: MiniProgramWxFileSchemeHandler?
    private var cloudSchemeHandler: MiniProgramCloudSchemeHandler?
    private var isWebViewReady = false
    private(set) var loadError: String?
    var onProcessFailure: ((Int) -> Void)?
    var onCompanyImageStatus: ((String) -> Void)?
    var isMutongRelease = false
    private var iconTask: Task<Void, Never>?
    private var companyLogo: MiniProgramCompanyLogo?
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
        cloudResolver: (@MainActor (String) async -> URL?)? = nil,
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
        if let cloudResolver {
            let cloudHandler = MiniProgramCloudSchemeHandler(resolver: cloudResolver)
            config.setURLSchemeHandler(cloudHandler, forURLScheme: "cloud")
            self.cloudSchemeHandler = cloudHandler
        }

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

    // Keep display-only traffic inside WebKit. Don't attach browser cookies,
    // accept URL credentials, or contact literal IPs / local names via images.
    private static let imageRules = Task { @MainActor in
        try? await compileImageRules()
    }

    // On the two pages that use the anonymous logo bridge, suppress a
    // duplicate browser fetch of the original URL (which may have a query).
    private static let logoRules = Task { @MainActor in
        try? await WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "LiteTalk.AnonymousLogos.v1", encodedContentRuleList: #"""
            [{"trigger":{"url-filter":"^https://www\\.xumurc\\.com/data/logo/","resource-type":["image"]},"action":{"type":"block"}}]
            """#)
    }

    static func compileImageRules() async throws -> WKContentRuleList? {
        let blocked = [
            #"^https://[^/]*@"#, #"^https://\["#, #"^https://[0-9.]+[:/]"#,
            #"^https://[^./:]+[:/]"#, #"^https://[^/]*\.local\.?[:/]"#,
            #"^https://[^/]*\.localhost\.?[:/]"#, #"^https://[^/]*\.internal\.?[:/]"#,
            #"^https://[^/]*\.home\.arpa\.?[:/]"#
        ]
        func rule(_ filter: String, _ action: String) -> [String: Any] {
            ["trigger": ["url-filter": filter, "resource-type": ["image"]] as [String: Any], "action": ["type": action]]
        }
        let rules = [rule("^https://", "block-cookies")] + blocked.map { rule($0, "block") }
        let encoded = String(decoding: try JSONSerialization.data(withJSONObject: rules), as: UTF8.self)
        return try await WKContentRuleListStore.default().compileContentRuleList(
            forIdentifier: "LiteTalk.DisplayImages.v1", encodedContentRuleList: encoded)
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
        var contentPolicy = pageContentPolicy
        if let displayPolicy, displayPolicy.publicDisplayImages, let rules = await Self.imageRules.value {
            guard !isTornDownFlag, generation == bootGeneration, !Task.isCancelled else { return }
            webView.configuration.userContentController.add(rules)
            contentPolicy = displayPolicy.pageContentPolicy
        }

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
            let meta = "<meta http-equiv=\"Content-Security-Policy\" content=\"\(contentPolicy)\">"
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

    private(set) var loadedViewEntries = Set<String>()
    // Only the successful view plan belongs to this document. The service,
    // Page instance and session stay alive if WebKit reclaims the renderer.
    private(set) var routeScripts: [String] = []
    private(set) var documentLost = false
    private(set) var firstView = false
    private var waitedForLazyInject = false
    var acceptsDocumentEvents: Bool { !documentLost && !isTornDownFlag }

    public func loadRoute(
        route: String,
        rawPath: String,
        isTabBarPage: Bool,
        pageWindowConfig: [String: Any],
        wxConfigDict: [String: Any],
        isFirstPage: Bool,
        scripts: [String],
        fontFaceRecords: [String] = [],
        initialAssets: MiniProgramAssetLoader? = nil
    ) async {
        guard isPreloaded, !isTornDownFlag, !Task.isCancelled else { return }
        isLoaded = false
        waitedForLazyInject = false
        self.route = route
        loadedViewEntries.removeAll()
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
        if (!window.__ltErrorHooked) {
          window.__ltErrorHooked = true;
          window.__ltLastViewError = '';
          const rec = m => {
            if (!window.__ltLastViewError && m) {
              window.__ltLastViewError = String(m).replace(/https?:\\/\\/\\S+/gi, '<url>').slice(0, 120);
            }
          };
          window.addEventListener('error', e => rec(e?.error?.name ? (e.error.name + ': ' + (e.error.message || '')) : e?.message));
          window.addEventListener('unhandledrejection', e => rec(e?.reason?.name ? (e.reason.name + ': ' + (e.reason.message || '')) : e?.reason));
        }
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
        var waitsForComponentInjection = false
        var observesCompanyImages = false
        for scriptPath in scripts {
            guard loadError == nil, !isTornDownFlag, !Task.isCancelled else { return }
            guard let code = await loadAssetText(scriptPath, using: initialAssets) else {
                if loadError == nil { loadError = "页面资源缺失：\(scriptPath.prefix(140))" }
                return
            }
            guard acceptsDocumentEvents, !Task.isCancelled else { return }
            if !code.isEmpty {
                if scriptPath == "/__dual__/html_script/\(route).html", let renderer {
                    do {
                        waitsForComponentInjection = try await prepareInlineTemplate(
                            renderer, deferReady: !isFirstPage
                                && wxConfigDict["isLazyLoad"] as? Bool == true
                                && Self.isCompiledPageBootstrap(code, route: route, packageRoot: renderer.packageRoot))
                    } catch { loadError = "页面视图分块加载失败：\(route.prefix(120))"; return }
                    guard !isTornDownFlag, !Task.isCancelled else { return }
                    if waitsForComponentInjection { continue }
                }
                await evalJS(code + "\n;void 0;", source: scriptPath)
                if loadError == nil, scriptPath.hasSuffix("/page-frame.html") {
                    await renderer?.installServiceIconIfNeeded(in: webView, script: code)
                    if isMutongRelease, iconTask == nil, let rules = MiniProgramMutongAssets.iconRules(in: code) {
                        // A slow or unavailable font must not delay first paint.
                        iconTask = Task { @MainActor [weak self] in
                            guard let font = await MiniProgramMutongAssets.iconFont(),
                                  let self, !self.isTornDownFlag, !Task.isCancelled else { return }
                            try? await MiniProgramWebRenderer.installIconFont(font, rules: rules, in: self.webView)
                        }
                    }
                    if !observesCompanyImages, code.contains("l-avatar-image"), code.contains("companylogo") {
                        observesCompanyImages = true
                        webView.configuration.userContentController.add(WeakScriptMessageProxy(target: self),
                            contentWorld: .defaultClient, name: "companyImageStatus")
                        if isMutongRelease, ["pages/home/home", "pages/company/company"].contains(route) {
                            if let rules = await Self.logoRules.value {
                                guard !isTornDownFlag, !Task.isCancelled else { return }
                                webView.configuration.userContentController.add(rules)
                            }
                            let handler = MiniProgramCompanyLogo(view: webView)
                            companyLogo = handler
                            webView.configuration.userContentController.addScriptMessageHandler(
                                handler, contentWorld: .defaultClient, name: "publicCompanyLogo")
                        }
                        await renderer?.installCompanyImages(in: webView)
                    }
                }
                if loadError == nil, !code.allSatisfy(\.isWhitespace) {
                    recordLoadedViewEntry(scriptPath)
                }
            }
        }
        guard loadError == nil, !isTornDownFlag, !Task.isCancelled else { return }
        if let renderer, wxConfigDict["isLazyLoad"] as? Bool == true {
            if !renderer.packageRoot.isEmpty,
               !loadedViewEntries.contains("/\(renderer.packageRoot)/webview.app.js") {
                _ = try? await webView.callAsyncJavaScript("""
                    if (typeof window.__subPageFrameEndTime__ !== "number") {
                      window.__subPageFrameEndTime__ = Date.now();
                      if (typeof window.__subPageFrameReady__ === "function") window.__subPageFrameReady__(rootArg);
                    }
                    """, arguments: ["rootArg": "/\(renderer.packageRoot)/"], in: nil, contentWorld: .page)
            }
            let prefix = renderer.packageRoot.isEmpty ? "" : renderer.packageRoot + "/"
            if !isFirstPage, !waitsForComponentInjection,
               loadedViewEntries.contains("/" + prefix + "common.app.js"),
               loadedViewEntries.contains("/" + prefix + "webview.app.js"),
               await isLazyComponentInjectionReady(renderer) {
                waitsForComponentInjection = true
            }
        }
        waitedForLazyInject = waitsForComponentInjection
        // Non-initial lazy routes receive generateFuncReady from WAWebview
        // after its component definitions arrive. Never race it with a second signal.
        if let renderer, !waitsForComponentInjection {
            do {
                let compiled = try await renderer.activate(in:webView)
                if !compiled && renderer.skyline {
                    let raw = await loadAssetText("/\(route).wxml", using: initialAssets)
                    let package = MiniProgramTemplatePackage(renderer: renderer, config: wxConfigDict) { [weak self] path in
                        guard let self, !self.isTornDownFlag, !Task.isCancelled else { return nil }
                        return await self.loadAssetText(path, using: initialAssets)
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
        routeScripts = scripts
        firstView = isFirstPage
        isLoaded = true
        flushPendingEvents()
    }

    public func subscribeHandler(event: String, paramsJSON: String) {
        guard acceptsDocumentEvents else { return }
        if !isLoaded {
            pendingEvents.append((event, paramsJSON))
            return
        }
        let evLit = Self.jsStringLiteral(event)
        let body = paramsJSON.isEmpty ? "{}" : paramsJSON
        webView.evaluateJavaScript("WeixinJSBridge.subscribeHandler(\(evLit), \(body), \(webviewId));void 0;", completionHandler: nil)
    }

    public func invokeCallbackHandler(callbackId: Int, resultJSON: String) {
        guard acceptsDocumentEvents, callbackId > 0 else { return }
        let body = resultJSON.isEmpty ? "{}" : resultJSON
        webView.evaluateJavaScript("WeixinJSBridge.invokeCallbackHandler(\(callbackId), \(body));void 0;", completionHandler: nil)
    }

    public func evaluateJS(_ script: String) {
        guard acceptsDocumentEvents else { return }
        webView.evaluateJavaScript(script, completionHandler: nil)
    }

    public func teardown() {
        guard !isTornDownFlag else { return }
        isTornDownFlag = true
        gameFileReply = nil
        gameStorageReply = nil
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
        onCompanyImageStatus = nil
        iconTask?.cancel()
        iconTask = nil
        companyLogo?.stop()
        companyLogo = nil
        webView.configuration.userContentController.removeScriptMessageHandler(
            forName: "publicCompanyLogo", contentWorld: .defaultClient)
        webView.configuration.userContentController.removeScriptMessageHandler(
            forName: "companyImageStatus", contentWorld: .defaultClient)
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

    static func companyImageDiagnostic(_ code: String) -> String? {
        if ["relative", "invalid", "credentials", "download", "recovered"].contains(code) { return code }
        guard code.hasPrefix("domain ") else { return nil }
        let endpoint = String(code.dropFirst("domain ".count))
        guard endpoint.utf8.count <= 259,
              endpoint.range(of: #"^(?:[a-z0-9.-]+|\[[0-9a-f:]+\]):[0-9]{1,5}\z"#, options: .regularExpression) != nil,
              let port = Int(endpoint.split(separator: ":").last ?? ""), (1...65535).contains(port)
        else { return "domain" }
        return code
    }

    fileprivate func handleScriptMessage(name: String, body: Any) {
        guard acceptsDocumentEvents else { return }
        if name == "companyImageStatus" {
            if let code = body as? String, let safe = Self.companyImageDiagnostic(code) {
                onCompanyImageStatus?(safe)
            }
            return
        }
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
        guard webView === self.webView, acceptsDocumentEvents else { return }
        let wasLoaded = isLoaded
        documentLost = true
        loadError = "页面进程已停止，请重新加载"
        isLoaded = false
        isPreloaded = false
        pendingEvents.removeAll()
        resumeBootIfNeeded(loadError)
        if wasLoaded { onProcessFailure?(webviewId) }
        teardown()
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

    // A constrained synchronous return path for game files and storage. Other
    // prompts keep WKWebView’s default cancellation behavior. No JS prompt can
    // authorize a service call, a file picker or a system permission here.
    public func webView(
        _ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?,
        initiatedByFrame frame: WKFrameInfo,
        completionHandler: @escaping @MainActor @Sendable (String?) -> Void
    ) {
        guard !isTornDownFlag, isLoaded, self.webView === webView, frame.isMainFrame, frame.webView === webView,
            let body = defaultText, body.utf8.count <= 2 * MiniGameFiles.limit, let url = webView.url,
            url.scheme == MiniProgramPolicy.urlScheme, url.host?.lowercased() == appId.lowercased(),
            url.path == "/page-frame.html", url.user == nil, url.password == nil, url.port == nil
        else { completionHandler(nil); return }
        if prompt == MiniGameStorage.channel {
            completionHandler(gameStorageReply?(body) == true ? "ok" : nil)
            return
        }
        guard prompt == MiniGameFiles.channel, let gameFileReply else { completionHandler(nil); return }
        Task { @MainActor in completionHandler(await gameFileReply(body)) }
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

    private func loadAssetText(_ path: String, using loader: MiniProgramAssetLoader?) async -> String? {
        do {
            guard let payload = try await (loader ?? assetLoader)(sessionId, path),
                  let data = Data(base64Encoded: payload.bodyBase64) else { return nil }
            return String(data: data, encoding: .utf8)
        } catch MiniProgramAssetError.sessionEnded {
            packageEnded = true
            loadError = MiniProgramAssetError.sessionEnded.localizedDescription
            return nil
        } catch { return nil }
    }

    /// Only defer the compiler's CSS + generateFuncReady wrapper. Pages
    /// containing additional application scripts must still execute them.
    static func isCompiledPageBootstrap(_ code: String, route: String, packageRoot: String = "") -> Bool {
        let trimmed = code.trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = "var __setCssStartTime__=Date.now();if(typeof __insertRootCompCss__==='function')"
            + "__insertRootCompCss__('\(route)');else __wxAppCode__['\(route).wxss']();"
        let mid = "var __setCssEndTime__=Date.now();(function(){var gf=$gwx"
        let starts = [prefix + ";" + mid, prefix + "\n" + mid]
        guard let start = starts.first(where: { trimmed.hasPrefix($0) }) else { return false }
        var wxmlTargets = ["./\(route).wxml"]
        let normRoot = packageRoot.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        if !normRoot.isEmpty, route.hasPrefix(normRoot + "/") {
            wxmlTargets.append("./\(route.dropFirst(normRoot.count + 1)).wxml")
        }
        let tail = "');if(window.__wxAppCodeReadyCallback__)window.__wxAppCodeReadyCallback__(gf);"
            + "else document.dispatchEvent(new CustomEvent('generateFuncReady',{detail:{generateFunc:gf}}));})();"
        guard let end = wxmlTargets.map({ "('\($0)" + tail }).first(where: { trimmed.hasSuffix($0) }) else {
            return false
        }
        return trimmed.dropFirst(start.count).dropLast(end.count).utf8.allSatisfy {
            $0 == 95 || (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0)
        }
    }

    private func isLazyComponentInjectionReady(_ renderer: MiniProgramWebRenderer) async -> Bool {
        let prefix = renderer.packageRoot.isEmpty ? "" : renderer.packageRoot + "/"
        return (try? await webView.callAsyncJavaScript("""
            const sdkReady = typeof window.__pageFrameEndTime__ === "number" &&
                (!prefix || typeof window.__subPageFrameEndTime__ === "number");
            if (!sdkReady) return false;
            if (window.__wxAppCode__?.[route + ".wxml"] != null) return true;
            return typeof __LAZY_CODE_LOADING_CHUNK_MAP__ === "object" &&
                __LAZY_CODE_LOADING_CHUNK_MAP__ !== null &&
                Object.prototype.hasOwnProperty.call(__LAZY_CODE_LOADING_CHUNK_MAP__, route);
            """, arguments: ["route": renderer.route, "prefix": prefix], in: nil, contentWorld: .page) as? Bool) ?? false
    }

    /// A split package's HTML calls its WXSS and compiled $gwx immediately,
    /// before onAppRoute triggers normal component loading. Use publicLib's
    /// own loader so it serializes and deduplicates subsequent requests.
    private func prepareInlineTemplate(_ renderer: MiniProgramWebRenderer, deferReady: Bool) async throws -> Bool {
        let prefix = renderer.packageRoot.isEmpty ? "" : renderer.packageRoot + "/"
        guard renderer.valid, loadedViewEntries.contains("/" + prefix + "common.app.js"),
              loadedViewEntries.contains("/" + prefix + "webview.app.js") else { return false }
        return try await webView.callAsyncJavaScript(#"""
            const registered = () => window.__wxAppCode__?.[route + ".wxml"] != null;
            const sdkReady = deferReady && typeof window.__pageFrameEndTime__ === "number" &&
                (!prefix || typeof window.__subPageFrameEndTime__ === "number");
            if (registered()) return sdkReady;
            const map = typeof __LAZY_CODE_LOADING_CHUNK_MAP__ === "object" ? __LAZY_CODE_LOADING_CHUNK_MAP__ : null;
            const mapped = map && Object.prototype.hasOwnProperty.call(map, route) ? map[route] : null;
            const name = typeof mapped === "string" ? mapped : route;
            if (typeof name !== "string" || !name.startsWith(prefix)) return false;
            const rel = name.slice(prefix.length);
            if (!rel || rel.split("/").some(s => !s || s === "." || s === "..")) return false;
            await new Promise((resolve, reject) => {
                const timeout = setTimeout(() => reject(new Error("view chunk timeout")), 4000);
                wx.loadJsFileToWebview([name + ".common.js", name + ".webview.js"], () => {
                    clearTimeout(timeout);
                    if (registered()) resolve();
                    else reject(new Error("view chunk did not register template"));
                });
            });
            return sdkReady;
            """#, arguments: ["route": renderer.route, "prefix": prefix, "deferReady": deferReady],
            in: nil, contentWorld: .page) as? Bool == true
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

    func renderDiagnostics() async -> String {
        guard isLoaded, !isTornDownFlag else {
            return "route=\(route) loaded=\(isLoaded) tornDown=\(isTornDownFlag)"
        }
        let skyline = renderer?.skyline ?? false
        let deferred = waitedForLazyInject
        let raw = try? await webView.callAsyncJavaScript("""
            const genFunc = typeof window.__generateFunc__ === 'function';
            const wxml = !!(window.__wxAppCode__ && window.__wxAppCode__[route + '.wxml'] != null);
            const pf = typeof window.__pageFrameEndTime__ === 'number';
            const spf = typeof window.__subPageFrameEndTime__ === 'number';
            const fw = String(window.__componentFramework__ || 'exparser');
            const nodes = document.body ? document.body.querySelectorAll('*').length : -1;
            const err = String(window.__ltLastViewError || '');
            let s = `route=${route} skyline=${skyline} deferred=${deferred} genFunc=${genFunc} wxml=${wxml} pf=${pf} spf=${spf} fw=${fw} nodes=${nodes}`;
            if (err) s += ` err=${err}`;
            return s;
            """, arguments: ["route": route, "skyline": skyline, "deferred": deferred], in: nil, contentWorld: .page) as? String
        return raw ?? "route=\(route) skyline=\(skyline) deferred=\(deferred) eval=failed"
    }

    func recordLoadedViewEntry(_ rawPath: String) {
        var trimmed = rawPath.trimmingCharacters(in: .whitespacesAndNewlines)
        while trimmed.hasPrefix("./") { trimmed.removeFirst(2) }
        while trimmed.hasPrefix("/") { trimmed.removeFirst() }
        let normalized = "/" + trimmed
        if normalized.hasSuffix("/common.app.js") || normalized.hasSuffix("/webview.app.js") {
            loadedViewEntries.insert(normalized)
        }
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
        guard let page = coordinator?.currentPage, page.isLoaded,
              page.webView.scrollView.refreshControl === sender else { sender.endRefreshing(); return }
        coordinator?.triggerPullDownRefresh()
    }

    @objc func handleEdgeSwipeBack(_ gesture: UIScreenEdgePanGestureRecognizer) {
        guard gesture.state == .recognized, let page = coordinator?.currentPage,
              page.isLoaded, gesture.view === page.webView, activeWebView === page.webView else { return }
        Task { @MainActor [weak coordinator, weak page] in
            guard let coordinator, let page, coordinator.currentPage === page,
                  await coordinator.confirmHostLeave(), coordinator.currentPage === page, page.isLoaded else { return }
            await coordinator.backWhenReady()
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
        let allPages = coordinator.allLivePages.filter(\.acceptsDocumentEvents)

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

        if let activePage, activePage.acceptsDocumentEvents {
            let topWV = activePage.webView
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
            activePage.applyBackground(state.pageAppearance)
        } else {
            if let pan = host.edgePanGesture { pan.view?.removeGestureRecognizer(pan) }
            host.edgePanGesture = nil
            host.activeWebView = nil
            host.refreshControl?.endRefreshing()
            host.refreshControl = nil
            if state.refreshControl != nil { state.refreshControl = nil }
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
        let allPages = coordinator.allLivePages.filter(\.acceptsDocumentEvents)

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
