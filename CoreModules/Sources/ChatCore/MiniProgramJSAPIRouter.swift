import Foundation
import os
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI
import WebKit
#if canImport(UIKit)
import Photos
import PhotosUI
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif
#if canImport(CoreLocation)
import CoreLocation
#endif
#if canImport(MapKit)
import MapKit
#endif
#if canImport(AudioToolbox)
import AudioToolbox
#endif
#if canImport(AVFoundation)
import AVFoundation
#endif
#if canImport(VideoToolbox)
import VideoToolbox
#endif
#if canImport(ImageIO)
import ImageIO
#endif

/// Used only when JavaScriptCore requires a synchronous read on its worker queue.
private final class MiniProgramBlockingValue<Value: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var current: Value?
    var value: Value? { lock.withLock { current } }
    func set(_ value: Value) { lock.withLock { current = value } }
}

/// Native dual-thread coordinator bridging official `WAServiceMainContext.js` / `WASubContext.js`
/// (in `JavaScriptCore`) with multi-`WKWebView` `WAWebview.js` pages.
@MainActor
public final class MiniProgramDualRuntimeCoordinator {
    public let session: MiniProgramSessionHandle
    public let state: MiniProgramRuntimeState
    public let assetLoader: MiniProgramAssetLoader
    public let bridgeHandler: MiniProgramBridgeHandler
    public let onClose: () -> Void
    public let onApplyUpdate: @MainActor () async -> Void

    private final class SharedSnapshot: @unchecked Sendable {
        private let lock = NSLock()
        var viewportSize: CGSize = CGSize(width: 390, height: 844)
        var pixelRatio: Double = 2.0
        var theme: String = "light"
        var safeAreaTop: CGFloat = 47
        var safeAreaBottom: CGFloat = 34
        var safeAreaLeft: CGFloat = 0
        var safeAreaRight: CGFloat = 0
        var navigationStyleCustom: Bool = false
        var nativeTabBarVisible: Bool = false
        var deviceModel: String = "iPhone"
        var systemVersion: String = MiniProgramDeviceState.osVersion
        private var audio: [String:[String:Any]] = [:]
        func updateAudio(_ key: String, _ values:[String:Any]?) {
            lock.withLock { audio[key] = values }
        }
        func audioState(_ key: String, event: String) -> [String:Any] {
            lock.withLock {
                guard var value = audio[key] else { return ["errMsg":"\(event):fail audio instance not found"] }
                value["errMsg"] = "\(event):ok"
                return value
            }
        }
        private var device = MiniProgramDeviceState()
        func deviceState() -> MiniProgramDeviceState { lock.withLock { device } }
        func updateDevice(_ update: (inout MiniProgramDeviceState) -> Void) {
            lock.withLock { update(&device) }
        }
        weak var networkManager: MiniProgramNetworkManager?
        weak var serviceRuntime: MiniProgramServiceRuntime?
        var loadedSubPackages: Set<String> = ["__APP__"]
        var subPackageRoots: [String] = []

        func readMetrics() -> (
            viewport: CGSize,
            pixelRatio: Double,
            theme: String,
            safeTop: CGFloat,
            safeBottom: CGFloat,
            safeLeft: CGFloat,
            safeRight: CGFloat,
            customNav: Bool,
            tabVisible: Bool,
            model: String,
            sysVer: String,
            camAuth: Bool,
            micAuth: Bool,
            albumAuth: Bool,
            locAuth: Bool
        ) {
            lock.lock()
            defer { lock.unlock() }
            return (
                viewportSize,
                pixelRatio,
                theme,
                safeAreaTop,
                safeAreaBottom,
                safeAreaLeft,
                safeAreaRight,
                navigationStyleCustom,
                nativeTabBarVisible,
                deviceModel,
                systemVersion,
                device.permissions["camera"] == "authorized",
                device.permissions["microphone"] == "authorized",
                device.permissions["album"] == "authorized",
                device.permissions["location"] == "authorized"
            )
        }

        func setMetrics(
            viewport: CGSize,
            pixelRatio: Double,
            theme: String? = nil,
            safeTop: CGFloat? = nil,
            safeBottom: CGFloat? = nil,
            safeLeft: CGFloat? = nil,
            safeRight: CGFloat? = nil,
            customNav: Bool? = nil,
            tabVisible: Bool? = nil,
            model: String? = nil,
            sysVer: String? = nil
        ) {
            lock.lock()
            self.viewportSize = viewport
            self.pixelRatio = pixelRatio
            if let theme { self.theme = theme }
            if let safeTop { self.safeAreaTop = safeTop }
            if let safeBottom { self.safeAreaBottom = safeBottom }
            if let safeLeft { self.safeAreaLeft = safeLeft }
            if let safeRight { self.safeAreaRight = safeRight }
            if let customNav { self.navigationStyleCustom = customNav }
            if let tabVisible { self.nativeTabBarVisible = tabVisible }
            if let model { self.deviceModel = model }
            if let sysVer { self.systemVersion = sysVer }
            lock.unlock()
        }

        func setTheme(_ theme: String) {
            lock.lock()
            self.theme = theme
            lock.unlock()
        }

        func getNetworkManager() -> MiniProgramNetworkManager? {
            lock.lock()
            defer { lock.unlock() }
            return networkManager
        }

        func setNetworkManager(_ nm: MiniProgramNetworkManager?) {
            lock.lock()
            self.networkManager = nm
            lock.unlock()
        }

        func getServiceRuntime() -> MiniProgramServiceRuntime? {
            lock.lock()
            defer { lock.unlock() }
            return serviceRuntime
        }

        func setServiceRuntime(_ sr: MiniProgramServiceRuntime?) {
            lock.lock()
            self.serviceRuntime = sr
            lock.unlock()
        }

        func setSubPackageRoots(_ roots: [String]) {
            lock.lock()
            self.subPackageRoots = roots
            lock.unlock()
        }

        func markSubPackageLoaded(_ normMod: String) {
            lock.lock()
            self.loadedSubPackages.insert(normMod)
            lock.unlock()
        }

        func matchUnloadedSubPackage(for path: String) -> String? {
            let trimmed = path.hasPrefix("/") ? String(path.dropFirst()) : path
            lock.lock()
            defer { lock.unlock() }
            var best: String?
            for root in subPackageRoots {
                if trimmed == root || trimmed.hasPrefix(root + "/") {
                    if best == nil || root.count > best!.count {
                        best = root
                    }
                }
            }
            guard let root = best else { return nil }
            let norm = "/\(root)/"
            return loadedSubPackages.contains(norm) ? nil : norm
        }
    }

    private let logger = Logger(subsystem: "dev.agentwechat.xiaomei", category: "MiniProgramDual")
    let permissions: MiniProgramHostPermissions
    private let nearby = MiniProgramNearby()
    private var systemStatusTask: Task<Void, Never>?
    private var updateTask: Task<Void, Never>?
    private var updateReady = false
    private var applyingUpdate = false
    private let kvStore: MiniProgramKVStore
    private let globalKVStore: MiniProgramKVStore
    private let fileSystem: MiniProgramFileSystem
    private let snapshot = SharedSnapshot()
    #if os(iOS)
    private let batteryMonitor = MiniProgramBatteryMonitor()
    #endif
    #if canImport(CoreLocation)
    private let locationBridge = MiniProgramLocationBridge()
    private var locationExpiry: Task<Void, Never>?
    private var locationUntil: ContinuousClock.Instant?
    private func cancelLocationUpdates() {
        locationGeneration &+= 1
        locationExpiry?.cancel()
        locationExpiry = nil
        locationUntil = nil
        state.backgroundLocationPage = nil
        locationBridge.stopUpdating()
    }
    private func activeLocationLease() -> Bool {
        guard !isTornDown, let owner = state.backgroundLocationPage, currentPage?.webviewId == owner,
            state.childLaunch == nil, state.embeddedChildLaunch == nil, childReturn == nil,
            state.embeddedWebView == nil,
            state.localScopeOverrides["scope.userLocationBackground"] == true,
            state.localScopeOverrides["scope.userLocation"] == true,
            let locationUntil, ContinuousClock.now < locationUntil,
            locationBridge.authorizationBool() == true
        else { return false }
        return true
    }
    func stopBackgroundLocation(pageId: Int) {
        if state.backgroundLocationPage == pageId { cancelLocationUpdates() }
    }
    private func canReturnLocation(fuzzy: Bool = false) -> Bool {
        !enteredBackground && !isTornDown && locationBridge.authorizationBool() == true &&
            state.localScopeOverrides[fuzzy ? "scope.userFuzzyLocation" : "scope.userLocation"] == true
    }
    #endif

    private var locationGeneration: UInt64 = 0
    private var networkManager: MiniProgramNetworkManager?
    private var serviceRuntime: MiniProgramServiceRuntime?
    private var wxConfigDict: [String: Any] = [:]
    #if os(macOS)
    // Exercise the phone view layer in the offline WebKit fixture without changing OS permissions.
    var usesPhoneViewForTesting = false
    #endif
    private var packageFileCache: [String: Data] = [:]
    /// Files are available before the corresponding JS entry finishes. The
    /// blocking JS loader may wait only for the former, never for its own queue.
    private var deliveredSubPackages: Set<String> = ["__APP__"]
    private var moduleUsesLazyScripts: [String:Bool] = [:]
    private var nextWebViewId: Int = 1
    private var pageStack: [MiniProgramPageViewInstance] = []
    private var tabBarPages: [String: MiniProgramPageViewInstance] = [:]
    private var preloadedPage: MiniProgramPageViewInstance?
    private var pageFrameHTML: String = ""
    private var waWebviewJS: String = ""
    private var globalFontFaceRecords: [String] = []
    private var globalFontFaceKeys: Set<String> = []
    private var isBooted = false
    private var isTornDown = false
    private var preparingHostPrompt = false
    private struct Presentation {
        let token: String
        let page: Int
        let origin: Int
        let key: String?
        let count: Int
        let editable: Bool
        init(_ token:String, _ page:Int, _ origin:Int, _ params:[String:Any], count:Int = 0, editable:Bool = false) {
            self.token = token
            self.page = page
            self.origin = origin
            self.key = params["id"].map { String(describing:$0) }
            self.count = count
            self.editable = editable
        }
        func matches(_ params:[String:Any], origin:Int, page:Int?) -> Bool {
            self.page == page && self.origin == origin && key == params["id"].map { String(describing:$0) }
        }
    }
    private var modalOwner: Presentation?
    private var actionOwner: Presentation?
    private var toastOwner: Presentation?
    private var toastTimer: Task<Void,Never>?
    #if os(iOS)
    private var mediaChoice: (String, CheckedContinuation<Int?, Never>)?
    private var mediaPicker: MiniProgramMediaPicker?
    private var systemSelection: MiniProgramSystemSelection?
    private var documentPanel: MiniProgramDocumentPanel?
    private var cropPanel: MiniProgramCropPanel?
    #endif
    private var enteredBackground = false
    private var lastOrientation: String?
    private var observedViewport: CGSize?
    #if canImport(UIKit)
    private var previousIdleTimer: Bool?
    private var previousBrightness: CGFloat?
    private var appliedBrightness: CGFloat?

    private func restoreDisplayOverrides() {
        if let previousIdleTimer { UIApplication.shared.isIdleTimerDisabled = previousIdleTimer }
        previousIdleTimer = nil
        if let previousBrightness, let appliedBrightness, abs(UIScreen.main.brightness - appliedBrightness) < 0.005 {
            UIScreen.main.brightness = previousBrightness
        }
        previousBrightness = nil
        appliedBrightness = nil
    }
    #endif
    private var childReturn: (appId: String, extra: [String: Any])?
    private var pendingRouteTail: Task<Bool, Never>?
    private var renderCheck: Task<Void, Never>?
    private var stagingPage: MiniProgramPageViewInstance?
    private var transitionPending = false
    private var refreshingPage: Int?
    private var serviceEntries = Set<String>()
    private var warmingPage = false
    private var nextModuleTaskId = 0
    private var pendingHTMLWebViewIdByPage: [Int: Int] = [:]
    private var themeVariables: [String: [String: String]] = [:]
    private var inFlightSubPackages: [String: Task<Bool, Never>] = [:]
    #if canImport(AVFoundation)
    private var audioManager: MiniProgramAudioManager?
    private var legacyRecord: (token:String, page:Int)?
    #endif
    private var workerManager: MiniProgramWorkerManager?
    private var hardwareBridge: MiniProgramHardwareBridge?

    public var onChildReturnExtraData: (@MainActor ([String: Any]) -> Void)?
    public var onOpenChannels: ((String, [String: Any]) -> Void)?
    var canChooseAttachments = false
    private var attachmentChoice: CheckedContinuation<String?, Never>?

    func finishAttachmentChoice(id: UUID, result: MiniProgramAttachmentOutcome) {
        guard let request = state.attachmentRequest, request.id == id, let wait = attachmentChoice else { return }
        attachmentChoice = nil
        state.attachmentRequest = nil
        let cancel = #"{"errMsg":"chooseMessageFile:fail cancel"}"#
        guard !isTornDown, !enteredBackground, request.pageId == currentPage?.webviewId,
            request.account == session.launchInfo.accountUsername, !Task.isCancelled
        else {
            wait.resume(returning: cancel)
            return
        }
        switch result {
        case .cancelled: wait.resume(returning: cancel)
        case .systemFiles: wait.resume(returning: nil)
        case .selected(let selected):
            do {
                let allowed = try request.filter.confirmed(selected)
                let files = try request.filter.publish(allowed, to: fileSystem)
                wait.resume(returning: Self.jsonString(["errMsg": "chooseMessageFile:ok", "tempFiles": files]))
            } catch { wait.resume(returning: #"{"errMsg":"chooseMessageFile:fail invalid file, count or size"}"#) }
        }
    }

    private func chooseAttachments(params: [String: Any], webviewId: Int) async -> String? {
        guard canChooseAttachments, let page = currentPage, let filter = MiniProgramDocumentRequest(params),
            let choice = MiniProgramAttachmentRequest(session: session, pageId: page.webviewId, filter: filter)
        else { return nil }
        guard !isTornDown, !enteredBackground, !Task.isCancelled, !preparingHostPrompt, attachmentChoice == nil,
            webviewId == 0 || webviewId == page.webviewId, permissions.canPrompt
        else {
            return #"{"errMsg":"chooseMessageFile:fail inactive or busy"}"#
        }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        return await withCheckedContinuation { result in
            attachmentChoice = result
            state.attachmentRequest = choice
        }
    }

    private func cancelAttachmentChoice() {
        if let request = state.attachmentRequest { finishAttachmentChoice(id: request.id, result: .cancelled) }
    }

    public var currentPage: MiniProgramPageViewInstance? {
        pageStack.last
    }

    public var allLivePages: [MiniProgramPageViewInstance] {
        var seen = Set<ObjectIdentifier>()
        var out: [MiniProgramPageViewInstance] = []
        for p in pageStack where seen.insert(ObjectIdentifier(p)).inserted {
            out.append(p)
        }
        for p in tabBarPages.values where seen.insert(ObjectIdentifier(p)).inserted {
            out.append(p)
        }
        return out
    }

    public init(
        session: MiniProgramSessionHandle,
        state: MiniProgramRuntimeState,
        assetLoader: @escaping MiniProgramAssetLoader,
        bridgeHandler: @escaping MiniProgramBridgeHandler,
        onClose: @escaping () -> Void,
        onApplyUpdate: @escaping @MainActor () async -> Void
    ) {
        self.session = session
        self.state = state
        self.assetLoader = assetLoader
        self.bridgeHandler = bridgeHandler
        self.onClose = onClose
        self.onApplyUpdate = onApplyUpdate

        let dataRoot = MiniProgramKVStore.defaultRootDirectory(
            accountUsername: session.launchInfo.storageAccount,
            appId: session.launchInfo.appId
        )
        self.permissions = MiniProgramHostPermissions(session: session, state: state, root: dataRoot, bridge: bridgeHandler)
        self.kvStore = MiniProgramKVStore(rootDirectory: dataRoot, fileName: "kv_storage.json")
        self.globalKVStore = MiniProgramKVStore(rootDirectory: dataRoot, fileName: "global_storage.json")

        let sid = session.sessionId
        let loader = assetLoader
        self.fileSystem = MiniProgramFileSystem(rootDirectory: dataRoot) { pkgPath in
            Self.loadAssetDataBlocking(sessionId: sid, path: pkgPath, assetLoader: loader)
        }
        #if canImport(CoreLocation)
        permissions.locationStatus = { [weak self] in self?.locationBridge.authorizationBool() }
        permissions.requestLocation = { [weak self] in await self?.locationBridge.requestAuthorization() ?? false }
        #endif
        nearby.notify = { [weak self] event, payload in
            self?.notifyServiceEvent(event: event, paramsJSON: Self.jsonString(payload))
        }
        permissions.onRevoke = { [weak self] name in
            guard let self else { return }
            #if canImport(CoreLocation)
            if name == "scope.userLocationBackground" { self.cancelLocationUpdates() }
            if name == "scope.userLocation" {
                self.cancelLocationUpdates()
                if let picker = self.state.locationPicker {
                    self.resolveLocationPicker(callbackId: picker.callbackId, confirmed: nil)
                }
                self.nearby.stop()
                for index in self.state.nativeMaps.indices { self.state.nativeMaps[index].showLocation = false }
            }
            #endif
            #if canImport(AVFoundation)
            if name == "scope.record" { _ = self.audioManager?.operateRecorder(params: ["operationType": "stop"]) }
            #endif
            #if os(iOS)
            if name == "scope.camera" || name == "scope.record" {
                for page in self.allLivePages {
                    page.stopCamera()
                    page.stopFaceDetection()
                    page.stopPusher()
                }
                if name == "scope.camera", let scan = self.state.scanCodeContext {
                    self.resolveScanCode(callbackId: scan.callbackId, result: nil)
                }
            }
            #endif
            if name == "scope.deviceMotion" { self.hardwareBridge?.suspendMotion() }
            if name == "scope.bluetooth" {
                for page in self.allLivePages { page.closePeripheral() }
                _ = self.hardwareBridge?.closeBluetoothAdapter()
                self.nearby.stopBeacons(available: false)
            }
            self.refreshWindowMetrics()
        }
    }

    public func launch() async {
        guard !isBooted, !isTornDown else { return }
        isBooted = true
        do {
            try await MiniProgramPublicLibStore.shared.preloadEssential(
                sessionId: session.sessionId,
                assetLoader: assetLoader
            )
            guard !isTornDown else { return }
            let store = MiniProgramPublicLibStore.shared
            await store.loadCapabilities(sessionId:session.sessionId,assetLoader:assetLoader)
            guard !isTornDown,!Task.isCancelled else { return }
            let serviceJS = store.text(for: "WAServiceMainContext.js") ?? ""
            let subContextJS = store.text(for: "WASubContext.js") ?? ""
            self.waWebviewJS = store.text(for: "WAWebview.js") ?? ""
            self.pageFrameHTML = store.text(for: "WAPageFrame.html") ?? "<!DOCTYPE html><html><head><meta charset=\"utf-8\"></head><body><div></div></body></html>"

            guard let cfgPayload = try await assetLoader(session.sessionId, "/__dual__/wx_config.json"),
                  let cfgData = Data(base64Encoded: cfgPayload.bodyBase64),
                  var cfgObj = (try? JSONSerialization.jsonObject(with: cfgData)) as? [String: Any] else {
                throw NSError(domain: "MiniProgramDual", code: -1, userInfo: [NSLocalizedDescriptionKey: "Failed to load __wxConfig"])
            }
            let (vp, dpr) = currentViewportAndDPR()
            let supportsDarkMode = (cfgObj["darkmode"] as? Bool) ?? false
            let theme = currentTheme(supportsDarkMode: supportsDarkMode)
            snapshot.setMetrics(viewport: vp, pixelRatio: dpr, theme: theme)
            refreshWindowMetrics()
            refreshSystemStatus()
            let w = Int(vp.width.rounded())
            let h = Int(vp.height.rounded())
            let metrics = snapshot.readMetrics()
            let statusH = Int(metrics.safeTop.rounded())
            let deviceInfo = buildDeviceInfoDict(event: "getDeviceInfo")
            for key in ["platform", "system", "brand", "model"] { cfgObj[key] = deviceInfo[key] }
            let included = cfgObj["separatedPlugins"] as? [[String: Any]] ?? []
            snapshot.updateDevice { $0.plugins = Set(included.compactMap { $0["plugin_id"] as? String }) }
            // Let the host narrow publicLib's cross-platform feature table.
            // Unknown schemas still go through the original version checks.
            cfgObj["customCanIUse"] = true
            cfgObj["devicePixelRatio"] = dpr
            cfgObj["windowWidth"] = w
            cfgObj["windowHeight"] = buildWindowInfoDict(event: "getWindowInfo")["windowHeight"]
            cfgObj["screenWidth"] = w
            cfgObj["screenHeight"] = h
            cfgObj["statusBarHeight"] = statusH
            cfgObj["theme"] = theme
            cfgObj["env"] = ["USER_DATA_PATH": "wxfile://usr"]

            let spList = (cfgObj["subPackages"] as? [[String: Any]]) ?? (cfgObj["subpackages"] as? [[String: Any]]) ?? []
            let spRoots = spList.compactMap { ($0["root"] as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "/")) }.filter { !$0.isEmpty }
            snapshot.setSubPackageRoots(spRoots)

            #if os(macOS)
            if usesPhoneViewForTesting {
                cfgObj["platform"] = "ios"
                cfgObj["system"] = "iOS 17.0"
            }
            #endif
            cfgObj = MiniProgramPageViewInstance.viewConfiguration(cfgObj)
            self.wxConfigDict = cfgObj
            let wxCfgJSON = Self.jsonString(cfgObj)
            await loadThemeConfig(from: cfgObj)
            refreshWindowMetrics()

            let sid = session.sessionId
            let loader = assetLoader
            let pkgDataSync: MiniProgramServiceRuntime.ReadPackageDataSync = { [fileSystem] path in
                if path.hasPrefix("wxfile://") {
                    guard case .local(let url,_) = fileSystem.resolve(path),
                          let size = try? url.resourceValues(forKeys:[.fileSizeKey]).fileSize, size <= 32*1024*1024 else { return nil }
                    return try? Data(contentsOf:url, options:.mappedIfSafe)
                }
                return Self.loadAssetDataBlocking(sessionId: sid, path: path, assetLoader: loader)
            }
            let wm = MiniProgramWorkerManager(
                readPackageTextSync: { [weak self] path in
                    self?.readPackageTextBlocking(path: path)
                },
                readLibTextSync: { [weak self] name in
                    self?.readLibTextBlocking(name: name)
                },
                readPackageDataSync: pkgDataSync,
                invoke: { [weak self] event,body,_,reply in
                    guard let self else { return nil }
                    if MiniProgramFileSystem.handles(event), !event.hasSuffix("Sync") {
                        self.fileSystem.dispatch(event,json:body,reply:reply)
                        return nil
                    }
                    let args = (try? JSONSerialization.jsonObject(with:Data(body.utf8))) as? [String:Any] ?? [:]
                    // Never promote a background worker request to a UI, account
                    // or payment RPC. Only local synchronous APIs are shared.
                    return Self.jsonString(self.handleSyncJSAPI(event:event,params:args)
                        ?? ["errMsg":"\(event):fail unsupported in worker"])
                },
                networkFactory: { [fileSystem, session] emit in
                    MiniProgramNetworkManager(fileSystem:fileSystem,appId:session.launchInfo.appId,
                        appVersion:session.metadata.appVersion,metadata:session.metadata,emitEvent:emit)
                },
                onWorkerToService: { [weak self] wid, msgJSON in
                    Task { @MainActor [weak self] in
                        self?.serviceRuntime?.dispatchWorkerMessage(workerId: wid, msgJSON: msgJSON)
                    }
                }
            )
            self.workerManager = wm

            let service = MiniProgramServiceRuntime(
                onInvoke: { [weak self] event, paramsJSON, cbId, reply in
                    self?.handleServiceInvokeSyncOrAsync(event: event, paramsJSON: paramsJSON, callbackId: cbId, reply: reply)
                },
                onPublishToView: { [weak self] event, paramsJSON, webviewIdsJSON in
                    Task { @MainActor [weak self] in
                        self?.routePublishFromService(event: event, paramsJSON: paramsJSON, webviewIdsJSON: webviewIdsJSON)
                    }
                },
                readPackageTextSync: { [weak self] path in
                    self?.readPackageTextBlocking(path: path)
                },
                readLibTextSync: { [weak self] name in
                    self?.readLibTextBlocking(name: name)
                },
                readPackageDataSync: pkgDataSync,
                readRemoteImage: { [snapshot] url in try? await snapshot.getNetworkManager()?.downloadData(url) },
                workerManager: wm,
                onLog: { [weak self] level, message in
                    if level == "error" || level == "warn" {
                        Task { @MainActor [weak self] in
                            self?.appendDiagnostic(kind: level, message: message)
                        }
                    }
                }
            )
            self.serviceRuntime = service

            #if canImport(AVFoundation)
            self.audioManager = MiniProgramAudioManager(
                sessionId: session.sessionId,
                fileSystem: fileSystem,
                assetLoader: assetLoader,
                onServiceEvent: { [weak self] ev, payload in
                    if ev == "onRecorderStateChange", let self, let request = self.legacyRecord {
                        if let mode = payload["state"] as? String, mode == "stop" || mode == "error" {
                            self.legacyRecord = nil
                            let valid = mode == "stop" && self.currentPage?.webviewId == request.page &&
                                !self.enteredBackground && !self.isTornDown && self.state.localScopeOverrides["scope.record"] == true
                            var result: [String:Any] = valid ? payload : [:]
                            result.removeValue(forKey:"state")
                            result["errMsg"] = valid ? "startRecord:ok" : "startRecord:fail cancelled or recording failed"
                            if !valid, let path = payload["tempFilePath"] as? String { _ = self.fileSystem.unlink(path:path) }
                            self.replyCallbackToken(request.token,json:Self.jsonString(result))
                        }
                        return
                    }
                    self?.serviceRuntime?.subscribeHandler(
                        event: ev,
                        paramsJSON: Self.jsonString(payload),
                        webviewId: 0
                    )
                }
            )
            audioManager?.snapshotChanged = { [snapshot] id, values in snapshot.updateAudio(id,values) }
            snapshot.updateAudio("bg_audio",audioManager?.getBackgroundAudioState())
            #endif
            self.hardwareBridge = MiniProgramHardwareBridge(metadata: session.metadata) { [weak self] ev, payload in
                if ev == "onBluetoothAdapterStateChange" { self?.refreshWindowMetrics() }
                self?.serviceRuntime?.subscribeHandler(
                    event: ev,
                    paramsJSON: Self.jsonString(payload),
                    webviewId: 0
                )
            }

            let netMgr = MiniProgramNetworkManager(
                fileSystem: fileSystem,
                appId: session.launchInfo.appId,
                appVersion: session.metadata.appVersion,
                metadata: session.metadata
            ) { [weak service] eventName, payload in
                let json = Self.jsonString(payload)
                service?.subscribeHandler(event: eventName, paramsJSON: json, webviewId: 0)
            }
            self.networkManager = netMgr
            #if canImport(AVFoundation)
            audioManager?.networkManager = netMgr
            #endif
            snapshot.setNetworkManager(netMgr)
            snapshot.setServiceRuntime(service)

            let booted = await service.boot(
                wxConfigJSON: wxCfgJSON,
                serviceLibJS: serviceJS,
                subContextLibJS: subContextJS
            )
            guard !isTornDown else { return }

            guard booted else { throw HostLoadError("小程序服务基础库未能启动") }
            let appLaunch = cfgObj["appLaunchInfo"] as? [String: Any] ?? [:]
            let rawLaunchPath = (appLaunch["path"] as? String) ?? session.appConfig.entryPagePath ?? "pages/index/index"
            let launchQuery = appLaunch["query"] as? [String: Any] ?? [:]
            var fullLaunchURL = normalizeRoute(rawLaunchPath)
            if !launchQuery.isEmpty {
                let qs = launchQuery.keys.sorted().map { key in
                    "\(Self.urlEncode(key))=\(Self.urlEncode(String(describing: launchQuery[key] ?? "")))"
                }.joined(separator: "&")
                if !qs.isEmpty { fullLaunchURL += "?\(qs)" }
            }

            let entryRoute = normalizeRoute(rawLaunchPath)
            let scriptPlan = try await fetchPageScriptPlan(route: entryRoute)
            let page = await allocatePageInstance(isFirstPage: true)
            guard !isTornDown, !Task.isCancelled else { page.teardown(); return }
            guard page.isPreloaded else {
                page.teardown()
                throw HostLoadError(page.loadError ?? "小程序页面预加载失败")
            }
            let normRoute = entryRoute
            let isTab = isTabBarRoute(normRoute)
            pageStack = [page]
            if isTab {
                tabBarPages[normRoute] = page
            }
            updateNavigationUIState(route: normRoute, rawPath: fullLaunchURL, depth: 1)

            page.renderer = scriptPlan.renderer
            await page.loadRoute(
                route: normRoute,
                rawPath: fullLaunchURL,
                isTabBarPage: isTab,
                pageWindowConfig: pageWindowDict(for: normRoute),
                wxConfigDict: wxConfigDict,
                isFirstPage: true,
                scripts: scriptPlan.scripts,
                fontFaceRecords: globalFontFaceRecords
            )
            guard !isTornDown else { return }

            guard page.isLoaded else { throw HostLoadError(page.loadError ?? "小程序入口加载失败") }
            let separatedPlugins = wxConfigDict["separatedPlugins"] as? [[String: Any]] ?? []
            service.subscribeHandler(
                event: "onSubPackageReady",
                paramsJSON: Self.jsonString([
                    "moduleName": "__APP__",
                    "separatedPlugins": separatedPlugins
                ]),
                webviewId: 0
            )
            if !scriptPlan.subpackageRoot.isEmpty {
                deliveredSubPackages.insert(scriptPlan.subpackageRoot)
                snapshot.markSubPackageLoaded(scriptPlan.subpackageRoot)
                service.subscribeHandler(
                    event: "onSubPackageReady",
                    paramsJSON: Self.jsonString([
                        "moduleName": scriptPlan.subpackageRoot,
                        "separatedPlugins": separatedPlugins.filter { $0["subpackage"] as? String == scriptPlan.subpackageRoot }
                    ]),
                    webviewId: 0
                )
            }

            let routePayload = formatAppRouteData(
                rawPath: fullLaunchURL,
                openType: "appLaunch",
                webviewId: page.webviewId,
                routeId: nil
            )
            let routeJSON = Self.jsonString(routePayload)
            service.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: page.webviewId)
            service.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: page.webviewId)
            deliverFetchEvents()

            monitorRender(page)

            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(1500))
                guard let self, !self.isTornDown else { return }
                await self.warmPreloadPage()
                await self.triggerPreloadRuleIfNeeded(for: normRoute)
            }
            updateTask = Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(1500))
                guard !Task.isCancelled else { return }
                await self?.checkForBackgroundUpdate()
            }
        } catch {
            guard !isTornDown, !Task.isCancelled else { return }
            failLaunch(error.localizedDescription)
        }
    }

    private struct HostLoadError: LocalizedError {
        let detail: String
        init(_ detail: String) { self.detail = detail }
        var errorDescription: String? { detail }
    }

    private func failLaunch(_ message: String) {
        guard !isTornDown else { return }
        state.errorMessage = message
        state.webContentReady = false
        state.loading = false
        appendDiagnostic(kind: "error", message: message)
        teardown()
    }

    /// A successful script evaluation is not sufficient: wait for a real
    /// service entry and a rendered view (or a positively completed web-view).
    private func renderProblem(_ page: MiniProgramPageViewInstance) async -> String? {
        let root = subpackages.compactMap { item -> String? in
            guard let name = (item["root"] as? String)?.trimmingCharacters(in:CharacterSet(charactersIn:"/")),
                  !name.isEmpty, page.route.hasPrefix(name + "/") else { return nil }
            return name
        }.max { $0.count < $1.count }
        let independent = root.map { name in
            subpackages.contains { ($0["root"] as? String)?.trimmingCharacters(in:CharacterSet(charactersIn:"/")) == name
                && $0["independent"] as? Bool == true }
        } ?? false
        let entry = independent ? root ?? "__APP__" : "__APP__"
        let lazy = wxConfigDict["isLazyLoad"] as? Bool == true
        var attempts = 0
        while attempts < 60 {
            guard currentPage === page, !isTornDown, !Task.isCancelled else { return "页面切换已取消" }
            guard page.isLoaded, page.loadError == nil else { return page.loadError ?? "页面进程已停止" }
            if !enteredBackground {
                attempts += 1
                if !serviceEntries.contains(entry) {
                    let status = await serviceRuntime?.packageState(root:entry, lazy:lazy)
                    if status == false { return "小程序服务入口脚本缺失或执行失败，请重试。" }
                    if status == true { serviceEntries.insert(entry) }
                }
                if let root, !independent, !serviceEntries.contains(root) {
                    let status = await serviceRuntime?.packageState(root:root, lazy:moduleUsesLazyScripts["/\(root)/"] ?? lazy)
                    if status == false { return "分包服务脚本执行失败：\(root.prefix(100))" }
                    if status == true { serviceEntries.insert(root) }
                }
                if serviceEntries.contains(entry) {
                    let rendered = await page.hasRenderedContent()
                    if let embedded = state.embeddedWebView, embedded.hostWebviewId == page.webviewId {
                        if let error = embedded.loadFailure { return error }
                        if embedded.finishedSuccessfully && !embedded.loading { return nil }
                    } else if rendered { return nil }
                }
            }
            do { try await Task.sleep(for:.milliseconds(200)) } catch { return "页面切换已取消" }
        }
        return serviceEntries.contains(entry) ? "页面未能完成渲染，请重试或打开备用网页。" : "小程序服务入口未能启动，请重试。"
    }

    private func monitorRender(_ page: MiniProgramPageViewInstance) {
        renderCheck?.cancel()
        renderCheck = Task { @MainActor [weak self, weak page] in
            guard let self, let page else { return }
            let failure = await self.renderProblem(page)
            guard !self.isTornDown, self.currentPage === page, !Task.isCancelled else { return }
            if let failure { self.failLaunch(failure) }
            else {
                self.state.webContentReady = true
                self.state.loading = false
            }
        }
    }

    public func teardown() {
        guard !isTornDown else { return }
        isTornDown = true
        cancelAttachmentChoice()
        updateTask?.cancel()
        updateTask = nil
        permissions.stop()
        kvStore.flushSync()
        globalKVStore.flushSync()
        fileSystem.closeHandles()
        #if os(iOS)
        cancelMediaPanels()
        batteryMonitor.stop()
        #endif
        systemStatusTask?.cancel()
        systemStatusTask = nil
        nearby.notify = nil
        nearby.stop()
        #if canImport(CoreLocation)
        cancelLocationUpdates()
        #endif
        snapshot.setServiceRuntime(nil)
        snapshot.setNetworkManager(nil)
        networkManager?.cancelAll()
        networkManager = nil
        serviceRuntime?.teardown()
        serviceRuntime = nil
        for p in allLivePages {
            p.teardown()
        }
        preloadedPage?.teardown()
        preloadedPage = nil
        pageStack.removeAll()
        tabBarPages.removeAll()
        packageFileCache.removeAll()
        globalFontFaceRecords.removeAll()
        globalFontFaceKeys.removeAll()
        pendingRouteTail?.cancel()
        pendingRouteTail = nil
        renderCheck?.cancel()
        renderCheck = nil
        stagingPage?.teardown()
        stagingPage = nil
        pendingHTMLWebViewIdByPage.removeAll()
        themeVariables.removeAll()
        for work in inFlightSubPackages.values { work.cancel() }
        inFlightSubPackages.removeAll()
        #if canImport(AVFoundation)
        legacyRecord = nil
        audioManager?.teardown()
        audioManager = nil
        #endif
        workerManager?.teardown()
        workerManager = nil
        hardwareBridge?.teardown()
        hardwareBridge = nil
        state.nativeMaps.removeAll()
        state.shareRequest = nil
        state.phoneAuthPrompt = nil
        state.paymentPrompt = nil
        state.privacyPrompt = nil
        state.pickerPrompt = nil
        state.scanCodeContext = nil
        state.addressPicker = nil
        state.invoicePicker = nil
        state.locationPicker = nil
        state.imagePreview = nil
        state.actionSheet = nil
        state.modalAlert = nil
        modalOwner = nil
        actionOwner = nil
        state.modalInputText = ""
        clearToast()
        state.loadingHUDText = nil
        state.loadingHUDMask = false
        childReturn = nil
        #if canImport(UIKit)
        restoreDisplayOverrides()
        #endif
    }

    @discardableResult
    private func enqueueRouteTransition(_ operation: @escaping @MainActor () async -> Bool) async -> Bool {
        let previous = pendingRouteTail
        let current = Task { @MainActor in
            _ = await previous?.value
            guard !self.isTornDown, !Task.isCancelled else { return false }
            return await operation()
        }
        pendingRouteTail = current
        return await current.value
    }

    @discardableResult
    public func clearAllCaches() -> Bool {
        networkManager?.clearCookies()
        for page in allLivePages { page.pageNetwork?.clearCookies() }
        workerManager?.clearCookies()
        #if os(iOS)
        for page in allLivePages {
            page.stopPusher()
            page.stopCamera()
        }
        #endif
        let grants = permissions.reset()
        let data = kvStore.clearAll()
        let sdk = globalKVStore.clearAll()
        let files = fileSystem.clearAll()
        return grants && data && sdk && files
    }

    // MARK: - Host-Driven Actions

    @discardableResult
    public func navigateBack(delta: Int = 1, routeId: Any? = nil) -> Bool {
        guard !isTornDown, !transitionPending, delta > 0, pageStack.count > 1 else { return false }
        let count = min(delta, pageStack.count - 1)
        let destination = pageStack[pageStack.count - 1 - count]
        guard destination.isLoaded else { return false }
        cancelPicker()
        let removed = Array(pageStack.suffix(count))
        pageStack.removeLast(count)
        currentRefreshEnded()
        publishRoute(destination, raw: destination.rawPath, type: "navigateBack", id: routeId)
        state.webContentReady = true
        state.loading = false
        for page in removed where !tabBarPages.values.contains(where: { $0 === page }) { releasePage(page) }
        return true
    }

    @discardableResult
    public func switchTab(url: String, routeId: Any? = nil) async -> Bool {
        await transition(type: "switchTab", url: url, routeId: routeId)
    }

    @discardableResult
    public func navigateTo(url: String, routeId: Any? = nil) async -> Bool {
        await transition(type: "navigateTo", url: url, routeId: routeId)
    }

    @discardableResult
    public func redirectTo(url: String, routeId: Any? = nil) async -> Bool {
        await transition(type: "redirectTo", url: url, routeId: routeId)
    }

    @discardableResult
    public func reLaunch(url: String, routeId: Any? = nil) async -> Bool {
        await transition(type: "reLaunch", url: url, routeId: routeId)
    }

    private func releasePage(_ page: MiniProgramPageViewInstance) {
        state.nativeMaps.removeAll { $0.hostWebviewId == page.webviewId }
        pendingHTMLWebViewIdByPage.removeValue(forKey: page.webviewId)
        page.teardown()
    }

    private func publishRoute(_ page: MiniProgramPageViewInstance, raw: String, type: String, id: Any?) {
        updateNavigationUIState(route: page.route, rawPath: raw, depth: pageStack.count)
        sendRoute(page,raw:raw,type:type,id:id)
    }

    private func sendRoute(_ page: MiniProgramPageViewInstance, raw: String, type: String, id: Any?) {
        let body = Self.jsonString(formatAppRouteData(rawPath: raw, openType: type, webviewId: page.webviewId, routeId: id))
        serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: body, webviewId: page.webviewId)
        serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: body, webviewId: page.webviewId)
    }

    static func validDestination(type: String, route: String, isTab: Bool, depth: Int) -> Bool {
        guard !route.isEmpty, !route.contains(":"), !route.contains("\\"),
              !route.contains("#"), !route.contains("?"), !route.split(separator: "/").contains("..") else { return false }
        switch type {
        case "navigateTo": return depth < 10 && !isTab
        case "redirectTo": return !isTab
        case "switchTab": return isTab
        case "reLaunch": return true
        default: return false
        }
    }

    private func isDeclaredRoute(_ route: String) -> Bool {
        let pages = (wxConfigDict["pages"] as? [String]) ?? session.appConfig.pages ?? []
        let configs = wxConfigDict["page"] as? [String: Any] ?? [:]
        if pages.contains(where: { normalizeRoute($0) == route }) || configs[route] != nil
            || configs["\(route).html"] != nil || isTabBarRoute(route) { return true }
        for sub in subpackages {
            let root = (sub["root"] as? String ?? "").trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            guard !root.isEmpty, route.hasPrefix(root + "/") else { continue }
            let entries = sub["pages"] as? [String] ?? []
            return entries.isEmpty || entries.contains { normalizeRoute($0) == route || root + "/" + normalizeRoute($0) == route }
        }
        return pages.isEmpty && configs.isEmpty
    }

    /// Prepare off-stack. On failure the previous page, cached tabs and depth are untouched.
    private func transition(type: String, url: String, routeId: Any?) async -> Bool {
        await enqueueRouteTransition { [weak self] in
            guard let self, !url.trimmingCharacters(in: .whitespacesAndNewlines).hasPrefix("?") else { return false }
            let prior = self.currentPage
            let resolved = MiniProgramPolicy.resolveRouteURL(url, relativeTo: prior?.route)
            let route = self.normalizeRoute(resolved)
            let isTab = self.isTabBarRoute(route)
            guard Self.validDestination(type: type, route: route, isTab: isTab, depth: self.pageStack.count),
                  self.isDeclaredRoute(route) else {
                self.appendDiagnostic(kind: "warn", message: "\(type): 无效页面、层级或标签页")
                return false
            }
            let raw = type == "switchTab" ? route : resolved
            let page: MiniProgramPageViewInstance
            if type == "switchTab", let cached = self.tabBarPages[route], cached.isLoaded {
                page = cached
            } else {
                do {
                    try await self.ensureSubpackageReadyIfNeeded(for: route)
                    let plan = try await self.fetchPageScriptPlan(route: route)
                    guard !self.isTornDown, !Task.isCancelled else { return false }
                    let candidate = await self.allocatePageInstance(isFirstPage: false)
                    guard candidate.isPreloaded, !self.isTornDown else {
                        candidate.teardown()
                        throw HostLoadError(candidate.loadError ?? "页面预加载失败")
                    }
                    self.stagingPage = candidate
                    defer { self.stagingPage = nil }
                    candidate.renderer = plan.renderer
                    await candidate.loadRoute(
                        route: route, rawPath: raw, isTabBarPage: isTab,
                        pageWindowConfig: self.pageWindowDict(for: route), wxConfigDict: self.wxConfigDict,
                        isFirstPage: false, scripts: plan.scripts, fontFaceRecords: self.globalFontFaceRecords
                    )
                    guard candidate.isLoaded, !self.isTornDown, self.currentPage === prior, !Task.isCancelled else {
                        candidate.teardown()
                        throw HostLoadError(candidate.loadError ?? "页面切换已取消")
                    }
                    page = candidate
                } catch {
                    if !self.isTornDown { self.appendDiagnostic(kind: "error", message: error.localizedDescription) }
                    return false
                }
            }
            let old = self.allLivePages
            let previousStack = self.pageStack
            let previousTabs = self.tabBarPages
            let previousEmbed = self.state.embeddedWebView
            let previousTitle = self.state.navigationTitle
            let wasReady = self.state.webContentReady
            self.renderCheck?.cancel()
            self.transitionPending = true
            defer { self.transitionPending = false }
            if prior !== page {
                self.cancelPicker()
                prior?.suspendMedia()
                self.currentRefreshEnded()
                self.state.webContentReady = false
                self.state.loading = true
            }
            switch type {
            case "switchTab":
                self.tabBarPages[route] = page
                self.pageStack = [page]
            case "reLaunch":
                self.tabBarPages = isTab ? [route: page] : [:]
                self.pageStack = [page]
            case "redirectTo":
                _ = self.pageStack.popLast()
                self.pageStack.append(page)
            default:
                self.pageStack.append(page)
            }
            self.publishRoute(page, raw: raw, type: type, id: routeId)
            // Keep the previous stack, including the replaced page on redirect,
            // alive until the destination actually paints. Do not announce JS
            // success or retire the prior web views on an empty document.
            let failure = await self.renderProblem(page)
            guard !self.isTornDown else {
                for item in old { self.releasePage(item) }
                return false
            }
            if let failure {
                self.appendDiagnostic(kind:"error", message:failure)
                guard let prior, prior !== page, prior.isLoaded else {
                    self.failLaunch(failure)
                    for item in old where item !== page { self.releasePage(item) }
                    return false
                }
                self.pageStack = previousStack
                self.tabBarPages = previousTabs
                if !old.contains(where:{ $0 === page }) { self.releasePage(page) }
                self.state.embeddedWebView = previousEmbed
                // Restore the SDK route as well as the native stack. A push can
                // be popped; a replaced route needs a matching replacement.
                if type == "reLaunch" || type == "switchTab" {
                    self.updateNavigationUIState(route: prior.route, rawPath: prior.rawPath, depth: previousStack.count)
                    for (i, item) in previousStack.enumerated() {
                        self.sendRoute(item, raw:item.rawPath, type:i == 0 ? "reLaunch" : "navigateTo", id:nil)
                    }
                } else {
                    self.publishRoute(prior, raw:prior.rawPath, type:type == "navigateTo" ? "navigateBack" : "redirectTo", id:nil)
                }
                self.state.navigationTitle = previousTitle
                self.state.loading = !wasReady
                self.state.webContentReady = wasReady
                if !wasReady { self.monitorRender(prior) }
                return false
            }
            self.state.webContentReady = true
            self.state.loading = false
            let live = Set(self.allLivePages.map(ObjectIdentifier.init))
            for item in old where !live.contains(ObjectIdentifier(item)) { self.releasePage(item) }
            Task { @MainActor [weak self] in
                await self?.warmPreloadPage()
                await self?.triggerPreloadRuleIfNeeded(for: route)
            }
            return true
        }
    }

    /// Only a native tab tap (including a re-tap), not wx.switchTab, produces onTabItemTap.
    @discardableResult
    public func tapTab(at index: Int) async -> Bool {
        guard !isTornDown, !enteredBackground, !transitionPending, let tab = session.appConfig.tabBar,
              tab.custom != true, tab.list.indices.contains(index) else { return false }
        let route = normalizeRoute(tab.list[index].pagePath)
        if currentPage?.route != route {
            guard await switchTab(url:"/" + route) else { return false }
        }
        guard let page = currentPage, page.route == route, !isTornDown else { return false }
        serviceRuntime?.subscribeHandler(event:"onTabItemTap", paramsJSON:Self.jsonString(["index":index]), webviewId:page.webviewId)
        return true
    }

    private func currentRefreshEnded() {
        refreshingPage = nil
        #if canImport(UIKit)
        state.refreshControl?.endRefreshing()
        #endif
    }

    public func triggerPullDownRefresh() {
        guard let page = currentPage, !enteredBackground, state.pullDownRefreshEnabled,
              refreshingPage != page.webviewId else { return }
        refreshingPage = page.webviewId
        serviceRuntime?.subscribeHandler(event:"onPullDownRefresh", paramsJSON:"{}", webviewId:page.webviewId)
    }

    public func notifyThemeChange(_ theme: String) {
        let supportsDarkMode = (wxConfigDict["darkmode"] as? Bool) ?? false
        let effective = supportsDarkMode ? theme : "light"
        snapshot.setTheme(effective)
        if let active = currentPage?.route, !active.isEmpty {
            updateNavigationUIState(route: active, rawPath: currentPage?.rawPath ?? active, depth: pageStack.count)
        }
        applyThemeTabBarDefaults()
        serviceRuntime?.subscribeHandler(
            event: "onThemeChange",
            paramsJSON: Self.jsonString(["theme": effective]),
            webviewId: 0
        )
    }

    private func orientation(for size: CGSize) -> String {
        guard size.width > size.height else { return "portrait" }
        #if os(iOS)
        if currentPage?.webView.window?.windowScene?.interfaceOrientation == .landscapeLeft { return "landscapeReverse" }
        #endif
        return "landscape"
    }

    private func updateOrientation(_ size: CGSize) {
        guard let last = lastOrientation, !enteredBackground, !isTornDown else { return }
        let value = orientation(for: size)
        guard last != value else { return }
        lastOrientation = value
        notifyServiceEvent(event: "onDeviceOrientationChange", paramsJSON: Self.jsonString(["value":value]))
    }

    public func updateWindowSize(_ size: CGSize) {
        guard !isTornDown, size.width.isFinite, size.height.isFinite, size.width > 100, size.height > 100,
              size.width <= 32768, size.height <= 32768 else { return }
        observedViewport = size
        let prev = snapshot.readMetrics().viewport
        refreshWindowMetrics(overrideViewport: size)
        let cur = snapshot.readMetrics().viewport
        updateOrientation(cur)
        if abs(prev.width - cur.width) >= 1 || abs(prev.height - cur.height) >= 1 {
            let window = buildWindowInfoDict(event: "getWindowInfo")
            var resize: [String: Any] = [
                "deviceOrientation": orientation(for: cur),
                "changedWebviewIds": currentPage.map { [$0.webviewId] } ?? [],
                "size": ["windowWidth": window["windowWidth"] as? Int ?? Int(cur.width),
                         "windowHeight": window["windowHeight"] as? Int ?? Int(cur.height)]
            ]
            #if os(iOS)
            if let page = currentPage, page.requestedOrientation != nil {
                let original = pageWindowDict(for: page.route)["pageOrientation"] as? String ?? "portrait"
                resize["pageOrientation"] = ["setPageOrientation": true, "originalPageOrientation": original]
            }
            #endif
            let payload = Self.jsonString(resize)
            serviceRuntime?.subscribeHandler(event: "onViewDidResize", paramsJSON: payload, webviewId: 0)
            currentPage?.subscribeHandler(event: "onViewDidResize", paramsJSON: payload)
        }
    }

    public func notifyServiceEvent(event: String, paramsJSON: String) {
        guard !isTornDown, !enteredBackground || !["onUserCaptureScreen", "onKeyboardHeightChange"].contains(event) else { return }
        if event == "onKeyboardHeightChange", let page = currentPage {
            MiniProgramPageText.keyboardFrame(paramsJSON, page: page)
        }
        serviceRuntime?.subscribeHandler(
            event: event,
            paramsJSON: paramsJSON.isEmpty ? "{}" : paramsJSON,
            webviewId: 0
        )
    }

    func updateNetwork(connected: Bool, type: String, wifiAvailable: Bool) {
        guard !isTornDown else { return }
        let prior = snapshot.deviceState()
        snapshot.updateDevice {
            $0.connected = connected
            $0.network = connected ? type : "none"
            $0.wifiAvailable = wifiAvailable
        }
        if connected, prior.connected != true || prior.network != type, let route = currentPage?.route {
            Task { [weak self] in await self?.triggerPreloadRuleIfNeeded(for:route) }
        }
    }

    private func refreshSystemStatus() {
        #if os(iOS)
        batteryMonitor.start { [weak self] level, charging in
            self?.snapshot.updateDevice {
                $0.batteryLevel = level
                $0.charging = charging
            }
        }
        systemStatusTask?.cancel()
        systemStatusTask = Task { [weak self] in
            let settings = await MiniProgramDeviceState.notifications()
            let locationOn = await Task.detached { CLLocationManager.locationServicesEnabled() }.value
            guard let self, !isTornDown, !Task.isCancelled else { return }
            snapshot.updateDevice {
                $0.locationOn = locationOn
                $0.permissions.merge(settings) { _, new in new }
            }
        }
        #endif
    }

    /// Trusted native delivery only. Do not expose this entry point through
    /// WeixinJSBridge or a page publish event.
    @discardableResult public func receiveBackgroundFetch(_ delivery: MiniProgramBackgroundFetch) -> Bool {
        guard !isTornDown, isBooted, permissions.acceptFetch(delivery) else { return false }
        deliverFetchEvents()
        return true
    }

    private func deliverFetchEvents() {
        guard !isTornDown, !enteredBackground, let serviceRuntime, currentPage != nil else { return }
        for row in permissions.pendingFetches() {
            serviceRuntime.subscribeHandler(
                event: "onBackgroundFetchData", paramsJSON: Self.jsonString(row), webviewId: 0)
        }
    }

    private func faceGeometry(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        func fail(_ code: Int, _ reason: String) -> String {
            Self.jsonString(["errMsg": "\(event):fail \(reason)", "errCode": code])
        }
        #if canImport(Vision)
        guard let page = currentPage, webviewId == 0 || page.webviewId == webviewId else {
            return fail(1, "inactive page")
        }
        let success = Self.jsonString(["errMsg": "\(event):ok", "errCode": 0])
        if event == "faceProcessStop" || event == "stopFaceDetect" {
            page.stopFaceDetection()
            return success
        }
        func current() -> Bool {
            !isTornDown && !enteredBackground && !Task.isCancelled && currentPage === page && state.childLaunch == nil
                && state.embeddedChildLaunch == nil && state.embeddedWebView == nil
        }
        guard current() else { return fail(1, "inactive page") }
        if event != "faceDetect" {
            guard page.facePermission == nil else { return fail(2, "already initialized") }
            guard permissions.canPrompt, !preparingHostPrompt else { return fail(1, "busy") }
            let owner = UUID()
            page.facePermission = owner
            guard
                await permissions.ask(
                    title: "在本机检测人脸位置",
                    message:
                        "「\(session.launchInfo.displayTitle)」希望对它提供的图片检测人脸位置和特征点。不会因此打开相机，不用于身份验证。仅本页有效。",
                    allow: "允许检测", deny: "取消", owner: owner), current(), page.facePermission == owner
            else {
                if page.facePermission == owner { page.stopFaceDetection() }
                return fail(1, "cancel")
            }
            page.faceAuthorized = true
            return success
        }
        guard page.faceAuthorized, let owner = page.facePermission else { return fail(1, "not initialized") }
        guard page.faceJob == nil, let input = MiniProgramFaceGeometry(params) else {
            return fail(4, "busy or invalid frame")
        }
        let task = Task.detached(priority: .userInitiated) { input.detect() }
        page.faceJob = task
        let result = await task.value
        guard page.facePermission == owner else { return fail(1, "cancelled") }
        page.faceJob = nil
        guard current(), page.faceAuthorized else { return fail(1, "cancelled") }
        return result ?? fail(5, "no face detected")
        #else
        return fail(1, "unavailable")
        #endif
    }

    private func joinWifi(_ params: [String: Any], webviewId: Int) async -> [String: Any] {
        let unsupported: [String: Any] = ["errMsg": "connectWifi:fail unavailable", "errCode": 12001]
        guard nearby.wifiStarted else { return ["errMsg": "connectWifi:fail not initialized", "errCode": 12000] }
        #if os(iOS)
        guard MiniProgramDeviceAccess.configured, let join = MiniProgramDeviceAccess.Join(params),
            let page = currentPage, webviewId == 0 || webviewId == page.webviewId, !enteredBackground, !isTornDown,
            permissions.canPrompt, nearby.joining == nil, !preparingHostPrompt
        else { return unsupported }
        let ticket = UUID()
        let stamp = nearby.wifiGeneration
        nearby.joining = ticket
        defer { if nearby.joining == ticket { nearby.joining = nil } }
        func valid() -> Bool {
            nearby.joining == ticket && stamp == nearby.wifiGeneration && page === currentPage && !enteredBackground
                && !isTornDown && !Task.isCancelled && nearby.wifiStarted && state.embeddedWebView == nil
        }
        let warning = join.secured ? "仅本次加入，密码交由系统处理。" : "这是未加密的开放网络，请确认你信任该网络。"
        guard
            await permissions.ask(
                title: "临时加入 Wi-Fi",
                message:
                    "「\(session.launchInfo.displayTitle)」希望切换到「\(join.ssid)」。\(warning) 可能中断现有连接。",
                allow: "交给系统确认", deny: "取消"), valid()
        else { return ["errMsg": "connectWifi:fail cancel", "errCode": 12007] }
        permissions.presentingSystemPanel = true
        defer { permissions.presentingSystemPanel = false }
        let result = await join.apply(while: valid)
        guard valid() else { return ["errMsg": "connectWifi:fail cancelled", "errCode": 12007] }
        if let wifi = result["wifi"] as? [String: Any] {
            notifyServiceEvent(event: "onWifiConnected", paramsJSON: Self.jsonString(["wifi": wifi]))
        }
        return result
        #else
        return unsupported
        #endif
    }

    private func readPublicTag(_ event: String, params: [String: Any], webviewId: Int) async -> [String: Any] {
        func fail(_ reason: String) -> [String: Any] { ["errMsg": "\(event):fail \(reason)", "errCode": 13000] }
        #if os(iOS)
        let ok: [String: Any] = ["errMsg": "\(event):ok", "errCode": 0]
        guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId else { return fail("inactive") }
        if event == "stopNFCDiscovery" { page.stopTagReader(); return ok }
        guard MiniProgramNDEFReader.available, !isTornDown, !enteredBackground else { return fail("unavailable") }
        if event == "isSupportNFC" { return ok }
        guard MiniProgramDeviceAccess.supportedFilters(params["filters"]), page.tagTicket == nil,
            page.tagReader == nil, permissions.canPrompt, !preparingHostPrompt,
            page.livePusher == nil, page.livePusherRequest == nil
        else { return fail("unsupported filters or busy") }
        let ticket = UUID()
        page.tagTicket = ticket
        let allowed = await permissions.ask(
            title: "读取公开 NFC 标签",
            message: "「\(session.launchInfo.displayTitle)」将收到你本次碰触的公开文字或网址记录。不会写入标签或自动打开网址。",
            allow: "开始读取", deny: "取消", owner: ticket)
        guard page.tagTicket == ticket else { return fail("cancelled") }
        guard allowed, currentPage === page, !isTornDown, !enteredBackground, !Task.isCancelled, permissions.canPrompt
        else {
            page.tagTicket = nil
            return fail("cancelled")
        }
        let reader = MiniProgramNDEFReader(
            current: { [weak self, weak page] in
                guard let self, let page else { return false }
                return !self.isTornDown && !self.enteredBackground && self.currentPage === page
                    && page.tagTicket == ticket
            },
            deliver: { [weak self, weak page] data in
                guard let self, let page, self.currentPage === page, page.tagTicket == ticket else { return }
                for name in ["onNFCDiscovered", "onNdefMessageRead"] {
                    self.serviceRuntime?.subscribeHandler(
                        event: name, paramsJSON: Self.jsonString(data), webviewId: page.webviewId)
                }
            },
            finished: { [weak self, weak page] in
                self?.permissions.presentingSystemPanel = false
                if page?.tagTicket == ticket { page?.tagTicket = nil; page?.tagReader = nil }
            })
        page.tagReader = reader
        permissions.presentingSystemPanel = true
        guard await reader.open() else {
            if page.tagTicket == ticket { page.stopTagReader(); permissions.presentingSystemPanel = false }
            return fail("reader unavailable")
        }
        return ok
        #else
        return fail("unavailable")
        #endif
    }

    func stopPeripheral(pageId: Int) {
        guard let page = currentPage, page.webviewId == pageId else { return }
        page.closePeripheral()
    }

    private func peripheralCommand(_ event: String, params: [String: Any], webviewId: Int) async -> [String: Any] {
        #if os(iOS)
        let unavailable = MiniProgramBluetooth.failure(event, "inactive or unavailable adapter", 10001)
        guard let page = currentPage, webviewId == 0 || page.webviewId == webviewId else { return unavailable }
        if event == "createBLEPeripheralServer" {
            guard page.blePeripheral?.open != true, state.localScopeOverrides["scope.bluetooth"] == true,
                !enteredBackground, !isTornDown, UIApplication.shared.applicationState == .active
            else { return unavailable }
            let owner = page.webviewId
            page.blePeripheral = MiniProgramBLEPeripheral(
                valid: { [weak self, weak page] in
                    guard let self, let page, page === self.currentPage, !self.enteredBackground, !self.isTornDown,
                        self.state.localScopeOverrides["scope.bluetooth"] == true, page.webView.window != nil,
                        self.state.childLaunch == nil, self.state.embeddedChildLaunch == nil,
                        self.state.embeddedWebView == nil,
                        UIApplication.shared.applicationState == .active
                    else { return false }
                    return true
                },
                emit: { [weak self, weak page] name, payload in
                    guard let self, let page, page === self.currentPage, !self.enteredBackground, !self.isTornDown
                    else { return }
                    self.serviceRuntime?.subscribeHandler(
                        event: name, paramsJSON: Self.jsonString(payload), webviewId: owner)
                },
                indicator: { [weak self] running in
                    guard let self else { return }
                    if running {
                        self.state.advertisingPage = owner
                    } else if self.state.advertisingPage == owner {
                        self.state.advertisingPage = nil
                    }
                })
        }
        guard let server = page.blePeripheral else { return unavailable }
        let result = await server.run(event, params: params) { [weak self, weak page, weak server] name, services in
            guard let self, let page, let server, self.currentPage === page, page.blePeripheral === server,
                self.permissions.canPrompt, !self.preparingHostPrompt, !self.enteredBackground,
                page.livePusher == nil, page.livePusherRequest == nil
            else { return false }
            self.preparingHostPrompt = true
            defer { self.preparingHostPrompt = false }
            let introducing = name.isEmpty
            let prompt =
                introducing ? "将注册自定义蓝牙服务，设备可能看到服务标识。广播需另行确认。" : "将以「\(name)」广播。附近订阅设备可能收发该小程序提供的数据。最长 5 分钟，离开页面即停止。"
            let accepted = await self.permissions.ask(
                title: introducing ? "注册蓝牙服务" : "允许蓝牙广播？",
                message: "「\(self.session.launchInfo.displayTitle)」\n\(prompt)\n\(services)",
                allow: introducing ? "注册" : "开始广播", deny: "取消")
            return accepted && self.currentPage === page && page.blePeripheral === server && !self.isTornDown
                && !self.enteredBackground && self.state.localScopeOverrides["scope.bluetooth"] == true
        }
        if !server.open, page.blePeripheral === server { page.blePeripheral = nil }
        return result
        #else
        return MiniProgramBluetooth.failure(event, "peripheral role unavailable", 10001)
        #endif
    }

    public func notifyAppForeground() {
        guard !isTornDown, state.childLaunch == nil, state.embeddedChildLaunch == nil else { return }
        refreshWindowMetrics()
        refreshSystemStatus()
        guard enteredBackground || childReturn != nil else { return }
        enteredBackground = false
        permissions.foreground = true
        updateOrientation(snapshot.readMetrics().viewport)
        let page = currentPage
        let info = formatAppRouteData(rawPath: page?.rawPath ?? "", openType: "appLaunch",
                                      webviewId: page?.webviewId ?? 0, routeId: nil)
        var event: [String: Any] = ["path": page?.route ?? "", "query": info["query"] ?? [:],
                                    "scene": session.launchInfo.scene]
        if let child = childReturn {
            event["scene"] = 1038
            event["referrerInfo"] = ["appId": child.appId, "extraData": child.extra] as [String: Any]
            childReturn = nil
        }
        serviceRuntime?.subscribeHandler(event: "onAppEnterForeground", paramsJSON: Self.jsonString(event), webviewId: 0)
        deliverFetchEvents()
    }

    public func notifyAppBackground() {
        guard !isTornDown, !enteredBackground else { return }
        cancelPicker()
        enteredBackground = true
        cancelAttachmentChoice()
        permissions.foreground = false
        #if canImport(UIKit)
        restoreDisplayOverrides()
        #endif
        nearby.stopBeacons()
        currentPage?.suspendMedia()
        nearby.joining = nil
        #if canImport(CoreLocation)
        if !activeLocationLease() { cancelLocationUpdates() }
        #endif
        #if canImport(AVFoundation)
        audioManager?.suspendCapture()
        #endif
        hardwareBridge?.suspendDiscovery()
        serviceRuntime?.subscribeHandler(
            event: "onAppEnterBackground",
            paramsJSON: Self.jsonString(["mode": "hide"]),
            webviewId: 0
        )
    }

    public func triggerShareAppMessage(timeline: Bool = false) {
        guard let page = currentPage, state.shareRequest == nil, page.menu.options,
              page.menu.conversation, !timeline || page.menu.timeline else { return }
        let title = state.navigationTitle.isEmpty ? session.launchInfo.displayTitle : state.navigationTitle
        serviceRuntime?.subscribeHandler(
            event: timeline ? "onShareTimeline" : "onShareAppMessage",
            paramsJSON: Self.jsonString([
                "title": title,
                "desc": "",
                "path": page.route,
                "mode": "common",
                "from": "menu"
            ]),
            webviewId: page.webviewId
        )
    }

    /// Only host controls consult the unload prompt. Scripted navigation is
    /// still driven by the framework and must not prompt a second time.
    func confirmHostLeave() async -> Bool {
        guard !isTornDown, !enteredBackground, let owner = currentPage else { return true }
        guard let message = owner.unloadConfirmation else { return true }
        guard !preparingHostPrompt, permissions.canPrompt else { return false }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        let leave = await permissions.ask(title:"离开当前页面？", message:"「\(session.launchInfo.displayTitle)」提示：\n\(message)",
                                          allow:"离开", deny:"留下")
        return leave && !isTornDown && !enteredBackground && currentPage === owner && !Task.isCancelled
    }

    private func clearToast() {
        toastTimer?.cancel()
        toastTimer = nil
        toastOwner = nil
        state.toastText = nil
        state.toastMask = false
    }

    private func displayToast(_ text:String,icon:String,mask:Bool,duration:Int,owner:Presentation? = nil) {
        clearToast()
        state.toastText = text
        state.toastIcon = icon
        state.toastMask = mask
        toastOwner = owner
        // showLoading is a showToast call with a long-lived 100000000ms marker.
        if icon == "loading", duration >= 100_000_000 { return }
        toastTimer = Task { @MainActor [weak self] in
            do { try await Task.sleep(for:.milliseconds(max(1,min(duration,60_000)))) } catch { return }
            guard let self, !self.isTornDown, !Task.isCancelled else { return }
            self.clearToast()
        }
    }

    public func resolveModal(callbackId: String, confirm: Bool, content: String?) {
        guard let owner = modalOwner, owner.token == callbackId else { return }
        modalOwner = nil
        state.modalAlert = nil
        state.modalInputText = ""
        let accepted = confirm && !enteredBackground && !isTornDown && owner.page == currentPage?.webviewId
        var payload: [String:Any] = ["confirm":accepted, "cancel":!accepted, "errMsg":"showModal:ok"]
        if accepted, owner.editable { payload["content"] = content ?? "" }
        replyCallbackToken(callbackId, json:Self.jsonString(payload))
    }

    public func notifyMapMarkerTap(mapId: String, markerId: String) {
        guard let page = currentPage, !enteredBackground,
              let map = state.nativeMaps.first(where: { $0.hostWebviewId == page.webviewId && $0.id == mapId }),
              let marker = map.markers.first(where: { $0.id == markerId }) else { return }
        let payload = Self.jsonString(["mapId": map.identifier, "markerId": marker.identifier,
                                       "data": Self.jsonString(["markerId": marker.identifier])])
        page.subscribeHandler(event: "onMapMarkerClick", paramsJSON: payload)
    }

    func notifyMapPart(_ map: MiniProgramMapState, kind: String, id: String) {
        guard let page = currentPage, !enteredBackground, page.webviewId == map.hostWebviewId,
            let current = state.nativeMaps.first(where: { $0.instance == map.instance && !$0.hidden })
        else { return }
        let fields: [String: Any]
        if kind == "Control", let control = current.controls.first(where: { $0.id == id && $0.clickable }) {
            fields = ["controlId": control.identifier]
        } else if ["Label", "Callout"].contains(kind), let marker = current.markers.first(where: { $0.id == id }) {
            fields = ["markerId": marker.identifier]
        } else {
            return
        }
        page.subscribeHandler(
            event: "onMap\(kind)Click",
            paramsJSON: Self.jsonString([
                "mapId": current.identifier, "data": Self.jsonString(fields),
            ]))
    }

    func notifyClusters(_ map: MiniProgramMapState, clusters: [MiniProgramMapCluster], clicked: Bool) {
        guard let page = currentPage, !enteredBackground, page.webviewId == map.hostWebviewId,
            let index = state.nativeMaps.firstIndex(where: { $0.instance == map.instance && !$0.hidden }),
            let options = state.nativeMaps[index].clusterOptions, state.nativeMaps[index].markers == map.markers
        else { return }
        var data: [String: Any] = ["mapId": map.identifier]
        if clicked, let cluster = clusters.first {
            data["cluster"] = cluster.payload(map)
            if options.zoom {
                state.nativeMaps[index].centerLatitude = cluster.center.latitude
                state.nativeMaps[index].centerLongitude = cluster.center.longitude
                state.nativeMaps[index].scale = min(map.maxScale, map.scale + 2)
                state.nativeMaps[index].revision += 1
                state.nativeMaps[index].viewport = nil
            }
        } else {
            data["clusters"] = clusters.map { $0.payload(map) }
        }
        serviceRuntime?.subscribeHandler(
            event: clicked ? "onMapMarkerClusterClick" : "onMapMarkerClusterCreate",
            paramsJSON: Self.jsonString(data), webviewId: page.webviewId)
    }

    func beginMapChange(_ map: MiniProgramMapState, byUser: Bool) {
        guard let page = currentPage, !enteredBackground, !map.hidden, page.webviewId == map.hostWebviewId,
            state.nativeMaps.contains(where: { $0.instance == map.instance && $0.revision == map.revision })
        else { return }
        page.subscribeHandler(
            event: "onMapRegionChange",
            paramsJSON: Self.jsonString([
                "mapId": map.identifier, "type": "begin", "causedBy": byUser ? "gesture" : "update", "gesture": byUser,
            ]))
    }

    func notifyMapTap(_ map: MiniProgramMapState, point: MiniProgramMapPoint) {
        guard let page = currentPage, !enteredBackground, page.webviewId == map.hostWebviewId,
            state.nativeMaps.contains(where: { $0.instance == map.instance })
        else { return }
        page.subscribeHandler(
            event: "onMapClick",
            paramsJSON: Self.jsonString([
                "mapId": map.identifier, "latitude": point.latitude, "longitude": point.longitude,
            ]))
    }

    func receiveMapViewport(_ map: MiniProgramMapState, _ viewport: MiniProgramMapViewport, byUser: Bool) {
        guard let page = currentPage, page.webviewId == map.hostWebviewId,
            let i = state.nativeMaps.firstIndex(where: { $0.instance == map.instance && $0.revision == map.revision }),
            state.nativeMaps[i].viewport != viewport
        else { return }
        state.nativeMaps[i].viewport = viewport
        state.nativeMaps[i].centerLatitude = viewport.center.latitude
        state.nativeMaps[i].centerLongitude = viewport.center.longitude
        state.nativeMaps[i].scale = viewport.scale
        state.nativeMaps[i].heading = viewport.heading
        state.nativeMaps[i].pitch = viewport.pitch
        page.subscribeHandler(
            event: "onMapRegionChange",
            paramsJSON: Self.jsonString([
                "mapId": map.identifier, "type": "end", "causedBy": byUser ? "gesture" : "update",
                "gesture": byUser, "scale": viewport.scale, "centerLocation": viewport.center.payload,
                "region": viewport.region, "rotate": viewport.heading, "skew": viewport.pitch,
            ]))
    }

    private func mapCommand(
        _ event: String, _ params: [String: Any], page: MiniProgramPageViewInstance,
        key: String
    ) async -> [String: Any] {
        typealias Operations = MiniProgramMapOperations
        let failure = ["errMsg": "\(event):fail invalid or inactive map"]
        let ok = "\(event):ok"
        func active() -> Bool { !Task.isCancelled && !enteredBackground && !isTornDown && page === currentPage }
        let current = state.nativeMaps.first { $0.hostWebviewId == page.webviewId && $0.id == key }
        if event == "toScreenLocation" || event == "fromScreenLocation" {
            guard let map = current, active(), !map.hidden, map.viewport != nil else { return failure }
            if event == "toScreenLocation" {
                guard let point = MiniProgramMapPoint(params), let pos = map.projection.screen?(point),
                    pos.x.isFinite, pos.y.isFinite
                else { return failure }
                return ["errMsg": ok, "x": pos.x, "y": pos.y]
            }
            guard let x = Operations.number(params["x"]), let y = Operations.number(params["y"]),
                abs(x) < 100_000, abs(y) < 100_000, let coordinate = map.projection.coordinate?(CGPoint(x: x, y: y))
            else { return failure }
            return ["errMsg": ok, "latitude": coordinate.latitude, "longitude": coordinate.longitude]
        }
        if event == "moveMapMarkerAlong" || event == "translateMapMarker" {
            guard let map = current, active(), !map.hidden,
                let motion = MiniProgramMarkerMotion(event: event, params: params, map: map),
                map.markers.filter({ $0.animation != nil && $0.id != motion.original.id }).count < 12
            else { return failure }
            let ticket = UUID()
            let start = ProcessInfo.processInfo.systemUptime
            var first = true
            defer {
                if let i = state.nativeMaps.firstIndex(where: { $0.instance == map.instance }),
                    let j = state.nativeMaps[i].markers.firstIndex(where: { $0.animation == ticket })
                {
                    state.nativeMaps[i].markers[j].animation = nil
                }
            }
            while active() {
                guard let i = state.nativeMaps.firstIndex(where: { $0.instance == map.instance && !$0.hidden }),
                    let j = state.nativeMaps[i].markers.firstIndex(where: { $0.id == motion.original.id }),
                    first || state.nativeMaps[i].markers[j].animation == ticket
                else { break }
                let time = ProcessInfo.processInfo.systemUptime - start
                var next = motion.marker(at: time)
                if time < motion.duration { next.animation = ticket }
                state.nativeMaps[i].markers[j] = next
                if time >= motion.duration { return ["errMsg": ok] }
                first = false
                do { try await Task.sleep(for: .seconds(min(1.0 / 30, motion.duration - time))) } catch { break }
            }
            return ["errMsg": "\(event):fail animation cancelled"]
        }

        var staged = state.nativeMaps
        let result = Operations.run(event, params: params, page: page.webviewId, maps: &staged)
        guard result["errMsg"] as? String == ok else { return result }
        if event.hasPrefix("get") || event == "hasUseShowLocation" { return result }
        let changingArt =
            params["markers"] != nil || event.contains("GroundOverlay") || event == "addMapControls"
            || event == "removeMap" || event == "removeXWebMap"
        if changingArt { page.mapLoads[key] = nil }
        guard let i = staged.firstIndex(where: { $0.hostWebviewId == page.webviewId && $0.id == key }) else {
            current?.projection.clear()
            state.nativeMaps = staged
            return result
        }
        let next = staged[i]
        let paths = next.imagePaths.subtracting(next.images.keys)
        if changingArt && !paths.isEmpty {
            guard active(), page.mapLoads.count < 16 else { return failure }
            let ticket = UUID()
            page.mapLoads[key] = ticket
            defer { if page.mapLoads[key] == ticket { page.mapLoads[key] = nil } }
            func valid() -> Bool {
                active() && page.mapLoads[key] == ticket
                    && current?.instance
                        == state.nativeMaps.first(where: {
                            $0.hostWebviewId == page.webviewId && $0.id == key
                        })?.instance
            }
            var images = next.images
            var total = staged.reduce(0) { $0 + $1.images.values.reduce(0) { $0 + $1.cost } }
            for path in paths.sorted() {
                let large = next.ground.contains { $0.icon == path }
                guard valid() else { return failure }
                if let bytes = await loadMediaData(path, limit: (large ? 5 : 1) * 1024 * 1024), valid(),
                    let image = await Task.detached(
                        priority: .userInitiated,
                        operation: {
                            MiniProgramMapImage(data: bytes, large: large)
                        }
                    ).value
                {
                    total += image.cost
                    guard total <= 32 * 1024 * 1024 else { return failure }
                    images[path] = image
                } else if large || next.controls.contains(where: { $0.icon == path }) {
                    return ["errMsg": "\(event):fail missing image"]
                }
            }
            guard valid() else { return failure }
            // Apply to the latest viewport, not a snapshot taken before IO.
            staged = state.nativeMaps
            let reply = Operations.run(event, params: params, page: page.webviewId, maps: &staged)
            guard reply["errMsg"] as? String == ok,
                let index = staged.firstIndex(where: { $0.hostWebviewId == page.webviewId && $0.id == key })
            else { return failure }
            staged[index].images = images
            guard staged.reduce(0, { $0 + $1.images.values.reduce(0) { $0 + $1.cost } }) <= 32 * 1024 * 1024 else {
                return failure
            }
        }
        if params["animated"] as? Bool == true {
            withAnimation(.easeInOut(duration: 0.25)) { state.nativeMaps = staged }
        } else {
            state.nativeMaps = staged
        }
        return result
    }

    public func resolvePrivacyPrompt(callbackId: String, agreed: Bool) {
        guard let prompt = state.privacyPrompt, prompt.callbackId == callbackId else { return }
        state.privacyPrompt = nil
        if permissions.recordPrivacy(agreed, digest: prompt.digest) {
            replyCallbackToken(callbackId, json: #"{"errMsg":"requirePrivacyAuthorize:ok"}"#)
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"requirePrivacyAuthorize:fail privacy permission is not authorized","errno":104}"#)
        }
    }

    public func resolveAddressPicker(callbackId: String, address: [String: String]?) {
        guard let picker = state.addressPicker, picker.callbackId == callbackId else { return }
        state.addressPicker = nil
        let event = picker.event
        guard let address, !isTornDown, !enteredBackground, currentPage?.webviewId == picker.hostWebviewId,
              var payload = MiniProgramManualEntry.address(address, regions: picker.regions, event: event) else {
            replyCallbackToken(callbackId, json: Self.jsonString(["errMsg": "\(event):fail cancel"]))
            return
        }
        payload["errMsg"] = "\(event):ok"
        replyCallbackToken(callbackId, json: Self.jsonString(payload))
    }

    public func resolveInvoicePicker(callbackId: String, invoice: [String: String]?) {
        guard let picker = state.invoicePicker, picker.callbackId == callbackId else { return }
        state.invoicePicker = nil
        guard let invoice, !isTornDown, !enteredBackground, currentPage?.webviewId == picker.hostWebviewId,
              let payload = MiniProgramManualEntry.invoice(invoice) else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"chooseInvoiceTitle:fail cancel"}"#)
            return
        }
        replyCallbackToken(callbackId, json: Self.jsonString(["errMsg": "chooseInvoiceTitle:ok",
                                                             "invoiceTitleInfo": Self.jsonString(payload)]))
    }

    public func resolveShareRequest(id: UUID, outcome: MiniProgramShareOutcome) {
        guard let request = state.shareRequest, request.id == id, request.sessionId == session.sessionId else { return }
        state.shareRequest = nil
        let notice: String?
        switch outcome {
        case .accepted: notice = request.isTimeline ? "已发表" : "已发送"
        case .uncertain: notice = "结果待核对，请勿重复提交"
        case .rejected: notice = "微信未接受本次分享"
        case .unavailable: notice = "当前无法分享，未提交"
        case .cancelled: notice = nil
        }
        if let notice { displayToast(notice,icon:outcome == .accepted ? "success" : "none",mask:false,duration:3000) }
        replyCallbackToken(request.callbackId, json: Self.jsonString(["errMsg": "\(request.method):\(outcome.rawValue)"]))
    }

    public func resolveActionSheet(callbackId: String, tapIndex: Int?) {
        #if os(iOS)
        if let choice = mediaChoice, choice.0 == callbackId {
            mediaChoice = nil
            choice.1.resume(returning: tapIndex)
            return
        }
        #endif
        guard let owner = actionOwner, owner.token == callbackId else { return }
        actionOwner = nil
        state.actionSheet = nil
        if let tapIndex, (0..<owner.count).contains(tapIndex), !enteredBackground, !isTornDown,
           owner.page == currentPage?.webviewId {
            replyCallbackToken(callbackId, json: Self.jsonString(["tapIndex": tapIndex, "errMsg": "showActionSheet:ok"]))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"showActionSheet:fail cancel"}"#)
        }
    }

    public func resolveScanCode(callbackId: String, result: MiniProgramScanResult?) {
        guard let scan = state.scanCodeContext, scan.callbackId == callbackId else { return }
        state.scanCodeContext = nil
        guard !isTornDown else { return }
        guard let result, !enteredBackground, currentPage?.webviewId == scan.page,
              state.localScopeOverrides["scope.camera"] == true, permissions.systemStatus("scope.camera") == true,
              scan.formats.contains(result.scanType), !result.result.isEmpty, result.result.utf8.count <= 16_384 else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"scanCode:fail cancel"}"#)
            return
        }
        var fields = result.fields
        fields["errMsg"] = "scanCode:ok"
        replyCallbackToken(callbackId, json: Self.jsonString(fields))
    }

    public func resolveLocationPicker(callbackId: String, confirmed: MiniProgramRuntimeState.LocationPickerState?) {
        guard state.locationPicker?.callbackId == callbackId else { return }
        state.locationPicker = nil
        #if canImport(CoreLocation)
        guard canReturnLocation() else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"chooseLocation:fail cancel"}"#)
            return
        }
        #endif
        if let confirmed, confirmed.callbackId == callbackId {
            replyCallbackToken(callbackId, json: Self.jsonString([
                "name": confirmed.name,
                "address": confirmed.address,
                "latitude": confirmed.latitude,
                "longitude": confirmed.longitude,
                "errMsg": "chooseLocation:ok"
            ]))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"chooseLocation:fail cancel"}"#)
        }
    }

    public func selectPicker(id:UUID, column:Int, index:Int) {
        guard let picker = state.pickerPrompt, picker.id == id, !enteredBackground,
              picker.hostWebviewId == currentPage?.webviewId,
              picker.select(column:column,index:index), picker.mode == "multiSelector" else { return }
        let json = Self.jsonString(["column":column,"current":index])
        if picker.callbackId.hasPrefix("svc:") {
            serviceRuntime?.subscribeHandler(event:"onMultiPickerViewChange",paramsJSON:json, webviewId:picker.hostWebviewId)
        } else {
            findPage(webviewId:picker.hostWebviewId)?.subscribeHandler(event:"onMultiPickerViewChange",paramsJSON:json)
        }
    }

    public func resolvePicker(callbackId:String, value:Any?) {
        guard let picker = state.pickerPrompt, picker.callbackId == callbackId else { return }
        state.pickerPrompt = nil
        let current = !enteredBackground && currentPage?.webviewId == picker.hostWebviewId
        replyCallbackToken(callbackId,json:Self.jsonString(picker.response(current ? value : nil)))
    }

    private func cancelPicker() {
        if let scan = state.scanCodeContext { resolveScanCode(callbackId: scan.callbackId, result: nil) }
        if let location = state.locationPicker { resolveLocationPicker(callbackId: location.callbackId, confirmed: nil) }
        if let owner = modalOwner { resolveModal(callbackId:owner.token,confirm:false,content:nil) }
        if let owner = actionOwner { resolveActionSheet(callbackId:owner.token,tapIndex:nil) }
        if toastOwner != nil { clearToast() }
        if let picker = state.pickerPrompt { resolvePicker(callbackId:picker.callbackId,value:nil) }
        if let picker = state.addressPicker { resolveAddressPicker(callbackId: picker.callbackId, address: nil) }
        if let picker = state.invoicePicker { resolveInvoicePicker(callbackId: picker.callbackId, invoice: nil) }
        #if os(iOS)
        cancelMediaPanels()
        #endif
        #if canImport(AVFoundation)
        audioManager?.cancelVoice()
        if legacyRecord != nil { audioManager?.suspendCapture() }
        #endif
    }

    public func resolvePhoneAuth(callbackId: String, ok: Bool, resultJSON: String) {
        let receipt = MiniProgramBridgeResult(ok: ok, resultJSON: resultJSON)
        let result = MiniProgramHostPermissions.phoneReply(method: "getPhoneNumber", allowed: ok, receipt: receipt)
        finishPhoneAuth(callbackId: callbackId, result: result)
    }

    func finishPhoneAuth(callbackId: String, result: MiniProgramBridgeResult) {
        guard !isTornDown else { return }
        replyCallbackToken(callbackId, json: result.resultJSON)
    }

    public func resolvePayment(callbackId: String, ok: Bool, resultJSON: String) {
        replyCallbackToken(callbackId, json: resultJSON)
    }

    public func dispatchEmbeddedWebViewEvent(kind: String, detail: [String: Any]) {
        if kind == "miniProgramAction",
           let action = detail["action"] as? String {
            let params = detail["params"] as? [String: Any] ?? [:]
            let url = params["url"] as? String ?? ""
            Task { @MainActor [weak self] in
                guard let self else { return }
                switch action {
                case "navigateTo": if !url.isEmpty { await self.navigateTo(url: url) }
                case "redirectTo": if !url.isEmpty { await self.redirectTo(url: url) }
                case "switchTab": if !url.isEmpty { await self.switchTab(url: url) }
                case "reLaunch": if !url.isEmpty { await self.reLaunch(url: url) }
                case "navigateBack": self.navigateBack(delta: params["delta"] as? Int ?? 1)
                default: break
                }
            }
            return
        }
        let embedded = state.embeddedWebView
        let targetPage = (embedded.flatMap { $0.hostWebviewId > 0 ? findPage(webviewId: $0.hostWebviewId) : nil }) ?? currentPage
        guard let targetPage else { return }
        let htmlId = embedded?.htmlId ?? pendingHTMLWebViewIdByPage[targetPage.webviewId] ?? 1
        let src = detail["src"] as? String ?? ""
        switch kind {
        case "startLoad":
            state.embeddedWebView?.finishedSuccessfully = false
            state.embeddedWebView?.loadFailure = nil
            state.embeddedWebView?.loading = true
            targetPage.subscribeHandler(
                event: "onWebviewStartLoad",
                paramsJSON: Self.jsonString([
                    "htmlId": htmlId,
                    "src": src,
                    "isMainFrame": true
                ])
            )
        case "load":
            guard let code = detail["httpCode"] as? Int, (200...299).contains(code) || code == 304 else {
                dispatchEmbeddedWebViewEvent(kind:"error",detail:detail)
                return
            }
            state.embeddedWebView?.finishedSuccessfully = true
            state.embeddedWebView?.loadFailure = nil
            state.embeddedWebView?.loading = false
            let payload = Self.jsonString([
                "htmlId": htmlId,
                "src": src,
                "httpCode": code
            ])
            targetPage.subscribeHandler(event: "onWebviewFinishLoad", paramsJSON: payload)
            serviceRuntime?.subscribeHandler(event: "onWebviewFinishLoad", paramsJSON: payload, webviewId: targetPage.webviewId)
        case "error":
            let httpCode = detail["httpCode"] as? Int ?? -1
            let desc = detail["description"] as? String ?? "网页加载失败"
            state.embeddedWebView?.loading = false
            state.embeddedWebView?.finishedSuccessfully = false
            state.embeddedWebView?.loadFailure = "网页加载失败（\(httpCode)），请重试。"
            targetPage.subscribeHandler(
                event: "onWebviewError",
                paramsJSON: Self.jsonString([
                    "htmlId": htmlId,
                    "src": src,
                    "httpCode": httpCode,
                    "description": desc
                ])
            )
            targetPage.subscribeHandler(
                event: "onWebviewFinishLoad",
                paramsJSON: Self.jsonString([
                    "htmlId": htmlId,
                    "src": src,
                    "httpCode": httpCode
                ])
            )
        case "message":
            let argVal = detail["rawData"] ?? detail["data"] ?? [:]
            serviceRuntime?.subscribeHandler(
                event: "onWebInvokeAppService",
                paramsJSON: Self.jsonString([
                    "name": "postMessage",
                    "arg": argVal,
                    "webviewId": htmlId
                ]),
                webviewId: targetPage.webviewId
            )
        default:
            return
        }
    }

    private func replyCallbackToken(_ token: String, json: String) {
        let parts = token.split(separator: ":", maxSplits: 1).map(String.init)
        guard parts.count == 2, let cbId = Int(parts[1]) else { return }
        if parts[0] == "svc" {
            serviceRuntime?.invokeCallbackHandler(callbackId: cbId, resultJSON: json)
        } else if let wvId = Int(parts[0]), let page = findPage(webviewId: wvId) {
            page.invokeCallbackHandler(callbackId: cbId, resultJSON: json)
        }
    }

    // MARK: - Service <-> View Routing

    private func recordGlobalFontFaceIfNeeded(event: String, paramsJSON: String, targetWebviewIds: [Int]) {
        guard event == "custom_event_invokeWebviewMethod" || event == "invokeWebviewMethod",
              let data = paramsJSON.data(using: .utf8),
              let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        let payload = (raw["data"] as? [String: Any]) ?? raw
        guard payload["name"] as? String == "loadFontFace",
              let args = payload["args"] as? [String: Any] else { return }
        let isGlobal = (args["global"] as? Bool) ?? false
        guard isGlobal || targetWebviewIds.isEmpty else { return }
        let family = args["family"] as? String ?? ""
        let source = args["source"] as? String ?? ""
        guard !family.isEmpty, !source.isEmpty else { return }
        let key = "\(family)|\(source)"
        guard !globalFontFaceKeys.contains(key),
              globalFontFaceRecords.count < 64,
              JSONSerialization.isValidJSONObject(args),
              let jsonData = try? JSONSerialization.data(withJSONObject: args),
              let jsonStr = String(data: jsonData, encoding: .utf8) else { return }
        let jsUnreserved = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_.!~*'()"))
        guard let encoded = jsonStr.addingPercentEncoding(withAllowedCharacters: jsUnreserved) else { return }
        globalFontFaceKeys.insert(key)
        globalFontFaceRecords.append(encoded)
    }

    private func routePublishFromService(event: String, paramsJSON: String, webviewIdsJSON: String) {
        let ids = (try? JSONSerialization.jsonObject(with: Data(webviewIdsJSON.utf8))) as? [Int] ?? []
        recordGlobalFontFaceIfNeeded(event: event, paramsJSON: paramsJSON, targetWebviewIds: ids)
        if ids.isEmpty {
            for p in allLivePages {
                p.subscribeHandler(event: event, paramsJSON: paramsJSON)
            }
        } else {
            for id in ids {
                if let p = findPage(webviewId: id) {
                    p.subscribeHandler(event: event, paramsJSON: paramsJSON)
                }
            }
        }
    }

    private func routePublishFromView(webviewId: Int, event: String, paramsJSON: String) {
        guard let runtime = serviceRuntime, !isTornDown else { return }
        let name = event.hasPrefix("custom_event_") ? String(event.dropFirst("custom_event_".count)) : event
        if ["onBackgroundFetchData","onNFCDiscovered","onNdefMessageRead","onCameraFrame"].contains(name) { return }
        if ["canvasInserted", "canvasRemoved", "canvasUpdated"].contains(name) {
            guard let page = findPage(webviewId: webviewId),
                  let json = try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8)) as? [String: Any]
            else { return }
            var body = json["data"] as? [String: Any] ?? json
            guard let raw = body["canvasNumber"] as? NSNumber, CFGetTypeID(raw) != CFBooleanGetTypeID(),
                  let number = raw as? Int, (0...Int(Int32.max)).contains(number) else { return }
            let id = String(number)
            guard !allLivePages.contains(where: { $0 !== page && $0.canvasLinks[id] != nil }) else { return }
            if name == "canvasRemoved", let token = page.canvasLinks[id] {
                page.removeDOMCanvas(id, token: token)
            }
            if name == "canvasInserted", body["isMagicBrushCanvas"] as? Bool != true,
               let type = body["type"] as? String, ["2d", "webgl", "webgl2"].contains(type),
               page.canvasLinks[id] == nil {
                func encoded(_ payload: [String: Any]) -> String {
                    var result = json
                    if json["data"] != nil { result["data"] = payload } else { result = payload }
                    return Self.jsonString(result)
                }
                body["isBindingCanvas"] = false
                body["isFallbackLegacy"] = false
                let fallback = encoded(body)
                guard page.canvasManager.instance(id) == nil,
                      page.canvasManager.insertCanvas(id: id, width: 1, height: 1, scale: 1) else {
                    runtime.subscribeHandler(event: event, paramsJSON: fallback, webviewId: webviewId)
                    return
                }
                // The view is intentionally on the HTML path on both platforms.
                // Let the service resolve a real NativeGlobal backing, not a
                // non-existent transferred OffscreenCanvas or a legacy proxy.
                body["isBindingCanvas"] = true
                body["isMagicBrushCanvas"] = true
                let token = UUID().uuidString
                page.canvasRuntime = runtime
                page.canvasLinks[id] = token
                page.domCanvases.insert(id)
                runtime.subscribeCanvas(id, token: token, glOnly: type != "2d", event: event, webviewId: webviewId,
                                        paramsJSON: encoded(body), fallbackJSON: fallback) { [weak page] image in
                    Task { @MainActor in page?.presentCanvas(id, token: token, image: image.image, png: image.png) }
                } failed: { [weak page] in
                    Task { @MainActor in page?.removeDOMCanvas(id, token: token) }
                }
                return
            }
        }
        runtime.subscribeHandler(event: event, paramsJSON: paramsJSON, webviewId: webviewId)
    }

    // MARK: - Unified JSAPI Router (Service + View)

    private nonisolated func handleServiceInvokeSyncOrAsync(
        event: String,
        paramsJSON: String,
        callbackId: Int,
        reply: @escaping @Sendable (String) -> Void
    ) -> String? {
        let params = (try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8))) as? [String: Any] ?? [:]

        if event == "getAudioState", let id = params["audioId"] as? String, id.hasPrefix("audio_") {
            return Self.jsonString(snapshot.audioState(id,event:event))
        }
        if event == "getBackgroundAudioState" || event == "getTingAudioState" {
            return Self.jsonString(snapshot.audioState("bg_audio",event:event))
        }
        if !event.hasSuffix("Sync"), MiniProgramFileSystem.handles(event) {
            fileSystem.dispatch(event, json: paramsJSON, reply: reply)
            return nil
        }
        if let syncResult = handleSyncJSAPI(event: event, params: params) {
            return Self.jsonString(syncResult)
        }

        if MiniProgramNetworkManager.handles(event) {
            guard let net = snapshot.getNetworkManager(), let runtime = snapshot.getServiceRuntime() else {
                return Self.jsonString(["errMsg": "\(event):fail session closed"])
            }
            switch net.dispatchTask(event: event, params: params, runtime: runtime, reply: reply) {
            case .immediate(let result): return result
            case .pending: return nil
            }
        }

        Task { @MainActor [weak self] in
            guard let self, !self.isTornDown else { return }
            await self.handleAsyncJSAPI(
                token: "svc:\(callbackId)",
                webviewId: 0,
                event: event,
                params: params,
                rawParamsJSON: paramsJSON,
                reply: reply
            )
        }
        return nil
    }

    private func handleViewInvoke(webviewId: Int, event: String, paramsJSON: String, callbackId: Int) {
        let params = (try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8))) as? [String: Any] ?? [:]
        let reply: @Sendable (String) -> Void = { [weak self] resJSON in
            Task { @MainActor [weak self] in
                self?.findPage(webviewId: webviewId)?.invokeCallbackHandler(callbackId: callbackId, resultJSON: resJSON)
            }
        }
        if MiniProgramPageText.methods.contains(event) {
            guard let page = currentPage, page.webviewId == webviewId, !enteredBackground, !isTornDown else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive page"]))
                return
            }
            Task { @MainActor [weak self, weak page] in
                guard let self, let page, self.currentPage === page, !self.enteredBackground, !self.isTornDown else { return }
                let fields = await MiniProgramPageText.perform(event, page: page, params: params)
                guard self.currentPage === page, !self.enteredBackground, !self.isTornDown else { return }
                var response = fields ?? [:]
                response["errMsg"] = fields == nil ? "\(event):fail unavailable input" : "\(event):ok"
                page.invokeCallbackHandler(callbackId: callbackId, resultJSON: Self.jsonString(response))
                if event == "showKeyboard", let id = fields?["inputId"] as? Int {
                    MiniProgramPageText.activate(id, page: page)
                }
            }
            return
        }
        // View calls always have a callback: never block the main actor waiting for a package asset.
        if MiniProgramFileSystem.handles(event) {
            fileSystem.dispatch(event, json: paramsJSON, reply: reply)
            return
        }
        if MiniProgramNetworkManager.handles(event) {
            guard let page = currentPage, page.webviewId == webviewId, !isTornDown else {
                reply(Self.jsonString(["errMsg": "\(event):fail inactive page"]))
                return
            }
            // Page and service may reuse an id. Do not expose one runtime's
            // request bodies or permit cancellation from a different runtime.
            if page.pageNetwork == nil {
                page.pageNetwork = MiniProgramNetworkManager(fileSystem: fileSystem, appId: session.launchInfo.appId,
                    appVersion: session.metadata.appVersion, metadata: session.metadata) { [weak page] name, payload in
                    let data = Self.jsonString(payload)
                    Task { @MainActor [weak page] in
                        guard page?.pageNetwork != nil else { return }
                        page?.subscribeHandler(event: name, paramsJSON: data)
                    }
                }
            }
            _ = page.pageNetwork?.dispatchTask(event: event, params: params, runtime: nil, reply: reply)
            return
        }
        if let syncResult = handleSyncJSAPI(event: event, params: params) {
            reply(Self.jsonString(syncResult))
            return
        }
        Task { @MainActor [weak self] in
            guard let self, !self.isTornDown else { return }
            await self.handleAsyncJSAPI(
                token: "\(webviewId):\(callbackId)",
                webviewId: webviewId,
                event: event,
                params: params,
                rawParamsJSON: paramsJSON,
                reply: reply
            )
        }
    }

    internal nonisolated func handleSyncJSAPI(event: String, params: [String: Any]) -> [String: Any]? {
        switch event {
        case "checkNetworkAPIURL":
            return MiniProgramNetworkPolicy(session.metadata).check(params)
        case "checkDeviceSupportHevc":
            #if canImport(VideoToolbox)
            let supported = VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC)
            #else
            let supported = false
            #endif
            return ["errMsg": supported ? "checkDeviceSupportHevc:ok" : "checkDeviceSupportHevc:fail not support",
                    "supportHevc": supported]
        case "getSystemInfo", "getSystemInfoSync", "getSystemInfoAsync":
            switch params["type"] as? String {
            case "windowInfo": return buildWindowInfoDict(event: event)
            case "deviceInfo": return buildDeviceInfoDict(event: event)
            case "appBaseInfo": return buildAppBaseInfoDict(event: event)
            case "systemSetting": return buildSystemSettingDict(event: event)
            case "appAuthorizeSetting": return buildAppAuthorizeSettingDict(event: event)
            default: return buildSystemInfoDict(event: event)
            }
        case "getDeviceInfo":
            return buildDeviceInfoDict(event: event)
        case "getWindowInfo":
            return buildWindowInfoDict(event: event)
        case "getAppBaseInfo":
            return buildAppBaseInfoDict(event: event)
        case "getSystemSetting":
            return buildSystemSettingDict(event: event)
        case "getAppAuthorizeSetting":
            return buildAppAuthorizeSettingDict(event: event)

        case "getPermissionBytes":
            let indexes = params["indexes"] as? [Int] ?? []
            return [
                "errMsg": "getPermissionBytes:ok",
                "permissionBytes": MiniProgramDeviceState.features(indexes, metadata: session.metadata,
                    release: !session.launchInfo.isBuiltInDemo && session.launchInfo.localWxapkgBase64 == nil &&
                             session.launchInfo.versionType == 0 && session.metadata.appVersion > 0)
            ]

        case "getPluginPermissionBytes":
            let list = params["pluginList"] as? [[String: Any]] ?? []
            var map: [String: [Int]] = [:]
            for item in list {
                if let pid = item["pluginId"] as? String {
                    let idxs = item["indexes"] as? [Int] ?? []
                    map[pid] = snapshot.deviceState().pluginFeatures(idxs, provider: pid)
                }
            }
            return ["errMsg": "getPluginPermissionBytes:ok", "pluginPermissionMap": map]

        case "getABTestConfig":
            return ["errMsg": "getABTestConfig:ok", "result": ""]

        case "getSkylineInfo", "getSkylineInfoSync":
            return [
                "errMsg": "\(event):ok",
                "userAgent": "unknown",
                "isSupportSkyline": false,
                "isLibSupportSkyline": false,
                "enableSkyline": false,
                "switchRenderMode": 1
            ]

        case "getMenuButtonBoundingClientRect":
            let m = snapshot.readMetrics()
            let w = Int(m.viewport.width.rounded())
            let top = Int(m.safeTop.rounded()) + 6
            let height = 32
            let width = 87
            let right = max(width + 8, w - 10)
            let left = right - width
            return [
                "errMsg": "getMenuButtonBoundingClientRect:ok",
                "width": width, "height": height, "top": top, "right": right, "bottom": top + height, "left": left
            ]

        case "getNetworkType":
            return ["errMsg": "getNetworkType:ok", "networkType": snapshot.deviceState().network]

        case "getBatteryInfo", "getBatteryInfoSync":
            return snapshot.deviceState().battery(event)

        case "platformCanIUse":
            guard let schema = params["schema"] as? String, !schema.isEmpty, schema.utf8.count <= 512 else {
                return ["errMsg":"platformCanIUse:fail invalid schema"]
            }
            if Self.unsupportedCapability(schema) { return ["errMsg":"platformCanIUse:ok", "result":false] }
            // Returning no override is intentional: a boolean here would bypass
            // the library's own component/field and version-specific checks.
            return ["errMsg":"platformCanIUse:ok"]
        case "encodeArrayBufferSync", "decodeArrayBufferSync", "createBufferURL", "revokeBufferURL":
            return fileSystem.bufferOperation(event, params)

        case "measureText":
            guard let text = params["text"] as? String, text.utf8.count <= 65_536 else {
                return ["errMsg": "measureText:fail invalid text"]
            }
            let size = (params["fontSize"] as? NSNumber)?.doubleValue ?? 10
            let family = params["fontFamily"] as? String ?? "sans-serif"
            let weight = (params["fontWeight"] as? String) ?? (params["fontWeight"] as? NSNumber)?.stringValue ?? "normal"
            let fontStyle = params["fontStyle"] as? String ?? "normal"
            let font = "\(fontStyle) \(weight) \(size)px \(family)"
            guard size > 0, size <= 4096, font.utf8.count <= 512 else { return ["errMsg": "measureText:fail invalid font"] }
            return ["errMsg": "measureText:ok", "width": MiniProgramCanvasManager.measure(text, font: font)]

        case "getRandomValues":
            guard let len = params["length"] as? Int, (1...1_048_576).contains(len) else {
                return ["errMsg":"getRandomValues:fail invalid length"]
            }
            var bytes = [UInt8](repeating: 0, count: len)
            guard SecRandomCopyBytes(kSecRandomDefault, len, &bytes) == errSecSuccess else {
                return ["errMsg":"getRandomValues:fail unavailable"]
            }
            return [
                "errMsg": "getRandomValues:ok",
                "__nativeBuffers__": [["key": "randomValues", "base64": Data(bytes).base64EncodedString()]]
            ]

        // Storage Sync (on iOS WAServiceMainContext invokes getStorage/setStorage/removeStorage/clearStorage/getStorageInfo synchronously)
        case "getStorage", "getStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            let key = params["key"] as? String ?? ""
            if let entry = kvStore.get(storageId: sid, key: key) {
                return ["errMsg": "\(event):ok", "data": entry.data, "dataType": entry.dataType]
            }
            return ["errMsg": "\(event):fail data not found"]

        case "setStorage", "setStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            let key = params["key"] as? String ?? ""
            let data = params["data"] as? String ?? ""
            let dataType = params["dataType"] as? String ?? "String"
            let ok = kvStore.set(storageId: sid, key: key, data: data, dataType: dataType)
            return ["errMsg": ok ? "\(event):ok" : "\(event):fail invalid key or storage limit exceeded"]

        case "removeStorage", "removeStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            let key = params["key"] as? String ?? ""
            kvStore.remove(storageId: sid, key: key)
            return ["errMsg": "\(event):ok"]

        case "clearStorage", "clearStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            kvStore.clear(storageId: sid)
            return ["errMsg": "\(event):ok"]

        case "getStorageInfo", "getStorageInfoSync":
            let sid = params["storageId"] as? Int ?? 0
            let info = kvStore.info(storageId: sid)
            return ["errMsg": "\(event):ok", "keys": info.keys, "currentSize": info.currentSizeKB, "limitSize": info.limitSizeKB]

        case "batchGetStorage", "batchGetStorageSync":
            guard let keys = params["keyList"] as? [String],
                  let list = kvStore.getBatch(storageId:params["storageId"] as? Int ?? 0, keys:keys) else {
                return ["errMsg":"\(event):fail invalid keys or storage limit exceeded"]
            }
            // Async publicLib destructures each entry, so missing keys must be {} rather than null.
            return ["errMsg":"\(event):ok", "dataList":list]

        case "batchSetStorage", "batchSetStorageSync":
            let list = params["kvList"] as? [[String:Any]] ?? []
            let values = list.compactMap { item -> (String,String,String)? in
                guard let key = item["key"] as? String, let data = item["data"] as? String else { return nil }
                return (key, data, item["dataType"] as? String ?? "String")
            }
            let ok = values.count == list.count && kvStore.setBatch(storageId:params["storageId"] as? Int ?? 0, values:values)
            return ["errMsg":ok ? "\(event):ok" : "\(event):fail invalid data or storage limit exceeded"]

        // Telemetry no-ops
        case "systemLog", "reportIDKey", "reportKeyValue", "reportRealtimeAction", "traceEvent", "initRenderDone", "reportUIStable", "stopCollectInvokeCost":
            return ["errMsg": "\(event):ok"]

        default:
            if event.hasSuffix("Sync"), MiniProgramFileSystem.handles(event) {
                return fileSystem.perform(event, params)
            }
            return nil
        }
    }

    private func handleAsyncJSAPI(
        token: String,
        webviewId: Int,
        event: String,
        params: [String: Any],
        rawParamsJSON: String,
        reply: @escaping @Sendable (String) -> Void
    ) async {
        guard !isTornDown else { return }
        if ["setTabBarBadge","removeTabBarBadge","showTabBarRedDot","hideTabBarRedDot","setTabBarItem",
            "showTabBar","hideTabBar","setTabBarStyle"].contains(event) {
            guard let tab = session.appConfig.tabBar, !tab.list.isEmpty, tab.custom != true else {
                reply(Self.jsonString(["errMsg":"\(event):fail no native tab bar"]))
                return
            }
            if !["showTabBar","hideTabBar","setTabBarStyle"].contains(event) {
                guard let index = params["index"] as? Int, tab.list.indices.contains(index) else {
                    reply(Self.jsonString(["errMsg":"\(event):fail invalid tab index"]))
                    return
                }
            }
        }
        let sheetMethods: Set<String> = [
            "showModal","showActionSheet","showPickerView","showDatePickerView","showMultiPickerView",
            "showAddressPickerView","scanCode","chooseLocation","openAddress","chooseAddress","chooseInvoiceTitle",
            "chooseContact","chooseFile","chooseMessageFile","previewMedia",
            "chooseImage","chooseMedia","chooseMultiMedia","chooseVideo","previewImage","openDocument","showShareImageMenu",
            "requirePrivacyAuthorize","openPrivacyContract","private_openUrl","openSystemSetting","saveFileToDisk","cropImage",
            "shareImageMessage","shareFileMessage","shareVideoMessage","editImage"
        ]
        #if os(iOS)
        // A full-screen picker, page or preview must not cover the host stop
        // control while video or microphone data is being transmitted.
        if sheetMethods.contains(event), let page = currentPage,
           page.livePusher != nil || page.livePusherRequest != nil || page.frameRequest != nil {
            reply(Self.jsonString(["errMsg": "\(event):fail stop live preview first"]))
            return
        }
        #endif
        guard !sheetMethods.contains(event) || permissions.canPrompt else {
            reply(Self.jsonString(["errMsg":"\(event):fail busy or in background"]))
            return
        }
        if enteredBackground, ["login", "authorize", "getUserInfo", "getUserProfile", "requestSubscribeMessage",
            "requestPayment", "requestOrderPayment", "requestCommonPayment", "getPhoneNumber", "getPhoneNumberV2",
            "getRealtimePhoneNumber", "setClipboardData", "getClipboardData", "makePhoneCall", "getWeRunData",
            "startBeaconDiscovery", "startWifi", "getConnectedWifi", "openLocation"].contains(event) {
            reply(Self.jsonString(["errMsg":"\(event):fail app in background"]))
            return
        }
        // Host-only confirmations must originate in native UI, not a raw JS invoke.
        switch event {
        case "authorizeConfirm", "getPhoneNumberPrepare", "getPhoneNumberConfirm",
             "requestPaymentPrepare", "requestPaymentPoll", "requestPaymentConfirm",
             "checkUpdate", "clearCache", "updateUsageRecord", "closeSession":
            reply(Self.jsonString(["errMsg": "\(event):fail host only"]))
            return
        case "startLocationUpdateBackground", "enableLocationUpdateBackground":
            if params["enable"] as? Bool != false,
               !MiniProgramDeviceAccess.backgroundAllowed(wxConfigDict,launch:session.launchInfo,
                   declared:MiniProgramDeviceAccess.locationDeclared) {
                reply(Self.jsonString(["errMsg":"\(event):fail background location not declared"]))
                return
            }
        default: break
        }
        if event == "insertHTMLWebView" || event == "updateHTMLWebView",
           let src = params["src"] as? String, !src.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            guard let url = MiniProgramPolicy.parseEmbeddedWebViewURL(src),
                  MiniProgramNetworkPolicy(session.metadata).allows(url, for: .business) else {
                reply(Self.jsonString(["errMsg": "\(event):fail url not in business domain list"]))
                return
            }
        }
        // A stop, permission revocation or background transition may arrive while
        // the system location prompt is up. Never restart a cancelled watch.
        let locationTicket = locationGeneration
        if let required = Self.requiredScope(event, params: params) {
            guard !enteredBackground else {
                reply(Self.jsonString(["errMsg": "\(event):fail app in background"]))
                return
            }
            let allowed = await permissions.requireLocal(required)
            guard !isTornDown else { return }
            refreshWindowMetrics()
            guard allowed, !enteredBackground else {
                reply(Self.jsonString(["errMsg": "\(event):fail auth deny"]))
                return
            }
        }
        switch event {
        // Lifecycle & Code Loading
        case "initReady", "initReadyForPrerender":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))

        case "preloadWebview":
            await warmPreloadPage()
            reply(#"{"errMsg":"preloadWebview:ok"}"#)

        case "getCurrentRoute":
            let r = currentPage?.route ?? ""
            reply(Self.jsonString(["errMsg": "getCurrentRoute:ok", "route": r, "currentRoute": r]))

        case "loadJsFiles", "loadLibFiles":
            guard let paths = params["paths"] as? [String], !paths.isEmpty,
                  let page = findPage(webviewId: webviewId) ?? (webviewId == 0 ? currentPage : nil) else {
                reply(Self.jsonString(["errMsg": "\(event):fail invalid page or script list"]))
                return
            }
            for path in paths {
                let script: String?
                if event == "loadLibFiles" {
                    script = try? await MiniProgramPublicLibStore.shared.loadText(
                        name: path, sessionId: session.sessionId, assetLoader: assetLoader)
                } else { script = await loadAssetText(path: path) }
                guard let script, !isTornDown, await page.inject(script) else {
                    reply(Self.jsonString(["errMsg": "\(event):fail cannot load script"]))
                    return
                }
            }
            reply(Self.jsonString(["errMsg": "\(event):ok"]))

        case "listenLoadSubPackageTaskStateChange":
            guard let id = params["taskId"] as? Int, id > 0, id <= nextModuleTaskId else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid task"]))
                return
            }
            reply(Self.jsonString(["errMsg":"\(event):ok"]))

        case "createLoadSubPackageTask", "createLoadSubPackageTaskForWaiter", "batchCreateLoadSubPackageTask":
            let batch = event == "batchCreateLoadSubPackageTask"
            let names = batch ? (params["moduleNameList"] as? [String] ?? []) :
                [(params["moduleName"] ?? params["name"] ?? params["root"]) as? String ?? ""]
            guard (1...64).contains(names.count), names.allSatisfy({ name in
                !name.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty && name.utf8.count <= 512 &&
                    !name.contains(":") && !name.contains("\\") && !name.split(separator:"/").contains("..")
            }) else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid modules"]))
                return
            }
            let tasks = names.map { name -> (Int,String) in
                nextModuleTaskId += 1
                return (nextModuleTaskId, resolveSubPackageModuleName(name))
            }
            var ack: [String:Any] = ["errMsg":"\(event):ok"]
            if batch { ack["loadTaskIdList"] = tasks.map { $0.0 } }
            else { ack["taskId"] = tasks[0].0; ack["loadTaskId"] = tasks[0].0 }
            reply(Self.jsonString(ack))
            for (id,module) in tasks {
                let success = await loadModule(module)
                guard !isTornDown else { return }
                var result: [String:Any] = ["taskId":id, "loadTaskId":id, "moduleName":module]
                if success {
                    var progress = result
                    progress["state"] = "progressUpdate"
                    progress["progress"] = 100
                    notifyServiceEvent(event:"onLoadSubPackageTaskStateChange", paramsJSON:Self.jsonString(progress))
                } else { result["errMsg"] = "loadSubPackage:fail unavailable module or service entry" }
                result["state"] = success ? "success" : "fail"
                notifyServiceEvent(event:"onLoadSubPackageTaskStateChange", paramsJSON:Self.jsonString(result))
            }

        // Navigation
        case "navigateTo", "redirectTo", "switchTab", "reLaunch", "navigateBack":
            let id = params["routeId"]
            let success: Bool
            if event == "navigateBack" {
                let delta = params["delta"] as? Int ?? 1
                success = await enqueueRouteTransition { self.navigateBack(delta: delta, routeId: id) }
            } else {
                success = await transition(type: event, url: params["url"] as? String ?? "", routeId: id)
            }
            reply(Self.jsonString(["errMsg": success ? "\(event):ok" : "\(event):fail page unavailable"]))
        case "navigateToMiniProgram", "openEmbeddedMiniProgram":
            let targetAppId = (params["appId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if targetAppId.range(of: "^wx[0-9a-fA-F]{16}$", options: .regularExpression) != nil,
               targetAppId != session.launchInfo.appId, state.childLaunch == nil,
               state.embeddedChildLaunch == nil, permissions.canPrompt, !enteredBackground {
                guard await permissions.ask(title: "打开其他小程序",
                    message: "「\(session.launchInfo.displayTitle)」将跳转至 \(targetAppId)。",
                    allow: "打开", deny: "取消"), !isTornDown, !enteredBackground else {
                    reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                    return
                }
                let extraRaw = params["extraData"] as? [String: Any] ?? [:]
                let extraMap = extraRaw.reduce(into: [String: String]()) { $0[$1.key] = "\($1.value)" }
                let isEmbedded = (event == "openEmbeddedMiniProgram")
                let childItem = MiniProgramRuntimeState.ChildLaunchItem(
                    launch: MiniProgramLaunchInfo(
                        appId: targetAppId,
                        pagePath: params["path"] as? String,
                        scene: 1037,
                        referrerInfo: MiniProgramReferrerInfo(appId: session.launchInfo.appId, extraData: extraMap),
                        accountUsername: session.launchInfo.accountUsername,
                        accountDisplayName: session.launchInfo.accountDisplayName
                    ),
                    isEmbedded: isEmbedded,
                    onReturnExtraData: { [weak self] returnedExtra in
                        guard let self, !self.isTornDown else { return }
                        guard self.childReturn?.appId == targetAppId else { return }
                        self.childReturn = (targetAppId, returnedExtra)
                    }
                )
                childReturn = (targetAppId, [:])
                notifyAppBackground()
                if isEmbedded {
                    state.embeddedChildLaunch = childItem
                } else {
                    state.childLaunch = childItem
                }
                reply(Self.jsonString(["errMsg": "\(event):ok"]))
            } else {
                reply(Self.jsonString(["errMsg": "\(event):fail missing appId"]))
            }
        case "navigateBackMiniProgram":
            let extra = params["extraData"] as? [String: Any] ?? [:]
            guard let onChildReturnExtraData else {
                reply(#"{"errMsg":"navigateBackMiniProgram:fail no parent"}"#)
                return
            }
            onChildReturnExtraData(extra)
            reply(#"{"errMsg":"navigateBackMiniProgram:ok"}"#)
            onClose()
        case "exitMiniProgram", "closeMiniProgram":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
            onClose()

        // NavBar, TabBar, PullDown
        case "setNavigationBarTitle":
            if let t = params["title"] as? String, !t.isEmpty { state.navigationTitle = t }
            reply(#"{"errMsg":"setNavigationBarTitle:ok"}"#)
        case "setNavigationBarColor":
            if let bg = params["backgroundColor"] as? String, !bg.isEmpty { state.navigationBackgroundHex = bg }
            if let front = params["frontColor"] as? String { state.navigationTextLight = front.lowercased() == "#ffffff" }
            reply(#"{"errMsg":"setNavigationBarColor:ok"}"#)
        case "showNavigationBarLoading":
            state.navigationLoading = true
            reply(#"{"errMsg":"showNavigationBarLoading:ok"}"#)
        case "hideNavigationBarLoading":
            state.navigationLoading = false
            reply(#"{"errMsg":"hideNavigationBarLoading:ok"}"#)
        case "hideHomeButton":
            state.showHomeButton = false
            reply(#"{"errMsg":"hideHomeButton:ok"}"#)
        case "setTabBarBadge":
            if let idx = params["index"] as? Int {
                state.tabBarBadges[idx] = params["text"] as? String ?? ""
                state.tabBarRedDots.remove(idx)
            }
            reply(#"{"errMsg":"setTabBarBadge:ok"}"#)
        case "removeTabBarBadge":
            if let idx = params["index"] as? Int { state.tabBarBadges.removeValue(forKey: idx) }
            reply(#"{"errMsg":"removeTabBarBadge:ok"}"#)
        case "showTabBarRedDot":
            if let idx = params["index"] as? Int { state.tabBarRedDots.insert(idx) }
            reply(#"{"errMsg":"showTabBarRedDot:ok"}"#)
        case "hideTabBarRedDot":
            if let idx = params["index"] as? Int { state.tabBarRedDots.remove(idx) }
            reply(#"{"errMsg":"hideTabBarRedDot:ok"}"#)
        case "showTabBar":
            state.tabBarHidden = false
            reply(#"{"errMsg":"showTabBar:ok"}"#)
        case "hideTabBar":
            state.tabBarHidden = true
            reply(#"{"errMsg":"hideTabBar:ok"}"#)
        case "setTabBarItem":
            if let idx = params["index"] as? Int {
                var cur = state.tabBarItemOverrides[idx] ?? .init()
                if let text = params["text"] as? String {
                    cur.text = text
                }
                if let iconPath = params["iconPath"] as? String, !iconPath.isEmpty {
                    cur.iconBase64 = await readAnyPathDataAsync(iconPath)?.base64EncodedString()
                }
                if let selectedPath = params["selectedIconPath"] as? String, !selectedPath.isEmpty {
                    cur.selectedIconBase64 = await readAnyPathDataAsync(selectedPath)?.base64EncodedString()
                }
                state.tabBarItemOverrides[idx] = cur
            }
            reply(#"{"errMsg":"setTabBarItem:ok"}"#)
        case "setTabBarStyle":
            var cur = state.tabBarStyleOverride ?? .init()
            if let color = resolveThemeValue(params["color"] as? String) { cur.color = color }
            if let selected = resolveThemeValue(params["selectedColor"] as? String) { cur.selectedColor = selected }
            if let bg = resolveThemeValue(params["backgroundColor"] as? String) { cur.backgroundColor = bg }
            if let border = params["borderStyle"] as? String { cur.borderStyle = border }
            state.tabBarStyleOverride = cur
            reply(#"{"errMsg":"setTabBarStyle:ok"}"#)
        case "startPullDownRefresh":
            guard !enteredBackground, state.pullDownRefreshEnabled, let page = currentPage,
                  webviewId == 0 || webviewId == page.webviewId else {
                reply(#"{"errMsg":"startPullDownRefresh:fail refresh disabled"}"#)
                return
            }
            #if canImport(UIKit)
            state.refreshControl?.beginRefreshing()
            #endif
            triggerPullDownRefresh()
            reply(#"{"errMsg":"startPullDownRefresh:ok"}"#)
        case "stopPullDownRefresh":
            currentRefreshEnded()
            reply(#"{"errMsg":"stopPullDownRefresh:ok"}"#)

        // UI Overlays & Pickers
        case "setNavigateBackConfirmDialog", "enableAlertBeforeUnload", "disableAlertBeforeUnload":
            guard let page = currentPage, !enteredBackground, webviewId == 0 || webviewId == page.webviewId else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive page"]))
                return
            }
            let enable = event == "enableAlertBeforeUnload" ||
                event == "setNavigateBackConfirmDialog" && params["enable"] as? Bool == true
            let text = ((params["content"] ?? params["message"]) as? String ?? "").trimmingCharacters(in:.whitespacesAndNewlines)
            page.unloadConfirmation = enable ? (text.isEmpty ? "当前内容可能尚未保存。" : String(text.prefix(500))) : nil
            reply(Self.jsonString(["errMsg":"\(event):ok"]))

        case "showToast":
            guard !enteredBackground, let page = currentPage, webviewId == 0 || webviewId == page.webviewId else {
                reply(#"{"errMsg":"showToast:fail inactive page"}"#)
                return
            }
            displayToast(params["title"] as? String ?? "",icon:params["icon"] as? String ?? "success",
                         mask:params["mask"] as? Bool == true,duration:params["duration"] as? Int ?? 1500,
                         owner:.init(token,page.webviewId,webviewId,params))
            reply(#"{"errMsg":"showToast:ok"}"#)
        case "updateToast":
            guard let owner = toastOwner,owner.matches(params,origin:webviewId,page:currentPage?.webviewId),
                  let text = params["title"] as? String else {
                reply(#"{"errMsg":"updateToast:fail inactive toast"}"#)
                return
            }
            state.toastText = text
            reply(#"{"errMsg":"updateToast:ok"}"#)
        case "hideToast":
            if let owner = toastOwner,owner.origin == webviewId,owner.page == currentPage?.webviewId { clearToast() }
            reply(#"{"errMsg":"hideToast:ok"}"#)
        case "showLoading":
            state.loadingHUDMask = (params["mask"] as? Bool) ?? false
            state.loadingHUDText = params["title"] as? String ?? "加载中"
            reply(#"{"errMsg":"showLoading:ok"}"#)
        case "hideLoading":
            state.loadingHUDText = nil
            state.loadingHUDMask = false
            reply(#"{"errMsg":"hideLoading:ok"}"#)
        case "hideKeyboard":
            guard let page = currentPage, !enteredBackground, !isTornDown,
                  webviewId == 0 || webviewId == page.webviewId else {
                reply(#"{"errMsg":"hideKeyboard:fail inactive page"}"#)
                return
            }
            page.evaluateJS("window.__ltEditor?.suspend();document.activeElement?.blur?.();void 0;")
            #if canImport(UIKit)
            page.webView.endEditing(true)
            #endif
            reply(#"{"errMsg":"hideKeyboard:ok"}"#)
        case "showModal", "updateModal":
            let existing = event == "updateModal" ? state.modalAlert : nil
            guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId, !enteredBackground,
                  event == "showModal" || (existing != nil &&
                    modalOwner?.matches(params,origin:webviewId,page:page.webviewId) == true) else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive modal"]))
                return
            }
            let editable = existing?.editable ?? (params["editable"] as? Bool == true)
            let content = params["content"] as? String ?? existing?.content ?? ""
            if existing == nil {
                state.modalInputText = editable ? content : ""
                modalOwner = .init(token,page.webviewId,webviewId,params,editable:editable)
            }
            state.modalAlert = .init(
                callbackId:existing?.callbackId ?? token,
                title:params["title"] as? String ?? existing?.title ?? "",
                content:content,
                showCancel:existing?.showCancel ?? params["showCancel"] as? Bool ?? true,
                confirmText:params["confirmText"] as? String ?? existing?.confirmText ?? "确定",
                cancelText:params["cancelText"] as? String ?? existing?.cancelText ?? "取消",
                editable:editable,
                placeholderText:params["placeholderText"] as? String ?? existing?.placeholderText ?? "",
                confirmColor:params["confirmColor"] as? String ?? existing?.confirmColor,
                cancelColor:params["cancelColor"] as? String ?? existing?.cancelColor)
            if existing != nil { reply(#"{"errMsg":"updateModal:ok"}"#) }

        case "showActionSheet", "updateActionSheet":
            let existing = event == "updateActionSheet" ? state.actionSheet : nil
            guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId, !enteredBackground,
                  let choices = params["itemList"] as? [String] ?? existing?.items, (1...6).contains(choices.count),
                  event == "showActionSheet" || (existing?.items.count == choices.count &&
                    actionOwner?.matches(params,origin:webviewId,page:page.webviewId) == true) else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid items or inactive sheet"]))
                return
            }
            if existing == nil { actionOwner = .init(token,page.webviewId,webviewId,params,count:choices.count) }
            state.actionSheet = .init(callbackId:existing?.callbackId ?? token, items:choices,
                                     alertText:params["alertText"] as? String ?? existing?.alertText,
                                     itemColor:params["itemColor"] as? String ?? existing?.itemColor)
            if existing != nil { reply(#"{"errMsg":"updateActionSheet:ok"}"#) }
        case "getRegionData":
            guard let table = await MiniProgramRegions.load() else {
                reply(#"{"errMsg":"getRegionData:fail region data unavailable"}"#)
                return
            }
            reply(Self.jsonString(["errMsg":"getRegionData:ok","data":table.legacyData]))
        case "updateMultiPickerView":
            let picker = state.pickerPrompt
            let owner = webviewId == 0 ? currentPage?.webviewId : webviewId
            let updated = picker != nil && owner == currentPage?.webviewId && picker?.hostWebviewId == owner &&
                (picker?.callbackId.hasPrefix("svc:") == (webviewId == 0)) && picker?.update(params) == true
            reply(Self.jsonString(["errMsg":updated ? "\(event):ok" : "\(event):fail invalid picker or column"]))
        case "showPickerView", "showDatePickerView", "showMultiPickerView", "showAddressPickerView":
            let owner = webviewId == 0 ? currentPage?.webviewId : webviewId
            let table = event == "showAddressPickerView" ? await MiniProgramRegions.load() : nil
            guard let owner, owner == currentPage?.webviewId, !isTornDown, !enteredBackground, permissions.canPrompt,
                  let picker = MiniProgramRuntimeState.PickerPromptState(event:event,token:token,page:owner,
                                                                        params:params,regions:table) else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid options or inactive page"]))
                return
            }
            state.pickerPrompt = picker

        // Storage Async & GlobalStorage
        case "getStorageAsync":
            let sid = params["storageId"] as? Int ?? 0
            let key = params["key"] as? String ?? ""
            if let entry = kvStore.get(storageId: sid, key: key) {
                reply(Self.jsonString(["errMsg": "\(event):ok", "data": entry.data, "dataType": entry.dataType]))
            } else {
                reply(Self.jsonString(["errMsg": "\(event):fail data not found"]))
            }
        case "setStorageAsync":
            let sid = params["storageId"] as? Int ?? 0
            let ok = kvStore.set(
                storageId: sid,
                key: params["key"] as? String ?? "",
                data: params["data"] as? String ?? "",
                dataType: params["dataType"] as? String ?? "String"
            )
            reply(Self.jsonString(["errMsg": ok ? "\(event):ok" : "\(event):fail invalid data or storage limit exceeded"]))
        case "removeStorageAsync":
            let sid = params["storageId"] as? Int ?? 0
            kvStore.remove(storageId: sid, key: params["key"] as? String ?? "")
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "clearStorageAsync":
            kvStore.clear(storageId: params["storageId"] as? Int ?? 0)
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "getStorageInfoAsync":
            let info = kvStore.info(storageId: params["storageId"] as? Int ?? 0)
            reply(Self.jsonString(["errMsg": "\(event):ok", "keys": info.keys, "currentSize": info.currentSizeKB, "limitSize": info.limitSizeKB]))
        case "getGlobalStorage":
            let key = params["key"] as? String ?? ""
            if let entry = globalKVStore.get(storageId: 0, key: key) {
                reply(Self.jsonString(["errMsg": "getGlobalStorage:ok", "data": entry.data]))
            } else {
                reply(#"{"errMsg":"getGlobalStorage:fail data not found"}"#)
            }
        case "setGlobalStorage":
            let ok = globalKVStore.set(storageId: 0, key: params["key"] as? String ?? "", data: "\(params["data"] ?? "")", dataType: "String")
            reply(Self.jsonString(["errMsg": ok ? "\(event):ok" : "\(event):fail invalid data or storage limit exceeded"]))
        case "removeGlobalStorage":
            globalKVStore.remove(storageId: 0, key: params["key"] as? String ?? "")
            reply(#"{"errMsg":"removeGlobalStorage:ok"}"#)
        case "getGlobalStorageInfo":
            let info = globalKVStore.info(storageId: 0)
            reply(Self.jsonString(["errMsg": "getGlobalStorageInfo:ok", "keys": info.keys, "currentSize": info.currentSizeKB, "limitSize": info.limitSizeKB]))

        // Embedded <web-view>
        case "insertHTMLWebView":
            let htmlId = (params["htmlId"] as? Int) ?? (params["htmlId"] as? NSNumber)?.intValue ?? 1
            let hostWvId = webviewId > 0 ? webviewId : (currentPage?.webviewId ?? 0)
            if hostWvId > 0 {
                pendingHTMLWebViewIdByPage[hostWvId] = htmlId
            }
            let src = (params["src"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !src.isEmpty {
                #if os(iOS)
                if let page = currentPage, page.webviewId == hostWvId {
                    page.stopCamera()
                    page.stopFaceDetection()
                    page.stopPusher()
                }
                #endif
                let hostRoute = findPage(webviewId: hostWvId)?.route ?? currentPage?.route ?? ""
                state.embeddedWebView = MiniProgramRuntimeState.EmbeddedWebViewState(
                    src: src,
                    route: hostRoute,
                    loading: true,
                    progress: 0.1,
                    canGoBack: false,
                    pageTitle: nil,
                    htmlId: htmlId,
                    hostWebviewId: hostWvId
                )
            }
            reply(Self.jsonString(["errMsg": "insertHTMLWebView:ok", "webviewId": htmlId]))
        case "updateHTMLWebView":
            let hostWvId = webviewId > 0 ? webviewId : (currentPage?.webviewId ?? 0)
            let htmlId = (params["htmlId"] as? Int)
                ?? (params["htmlId"] as? NSNumber)?.intValue
                ?? pendingHTMLWebViewIdByPage[hostWvId]
                ?? state.embeddedWebView?.htmlId
                ?? 1
            if hostWvId > 0 {
                pendingHTMLWebViewIdByPage[hostWvId] = htmlId
            }
            let src = (params["src"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !src.isEmpty {
                #if os(iOS)
                if let page = currentPage, page.webviewId == hostWvId {
                    page.stopCamera()
                    page.stopFaceDetection()
                    page.stopPusher()
                }
                #endif
                let hostRoute = findPage(webviewId: hostWvId)?.route ?? currentPage?.route ?? ""
                if state.embeddedWebView == nil {
                    state.embeddedWebView = MiniProgramRuntimeState.EmbeddedWebViewState(
                        src: src,
                        route: hostRoute,
                        loading: true,
                        progress: 0.1,
                        canGoBack: false,
                        pageTitle: nil,
                        htmlId: htmlId,
                        hostWebviewId: hostWvId
                    )
                } else {
                    if state.embeddedWebView?.src != src {
                        state.embeddedWebView?.src = src
                        state.embeddedWebView?.loading = true
                        state.embeddedWebView?.finishedSuccessfully = false
                        state.embeddedWebView?.loadFailure = nil
                        state.embeddedWebView?.progress = 0.1
                    }
                    state.embeddedWebView?.htmlId = htmlId
                    if hostWvId > 0 {
                        state.embeddedWebView?.hostWebviewId = hostWvId
                    }
                    if !hostRoute.isEmpty {
                        state.embeddedWebView?.route = hostRoute
                    }
                }
            }
            reply(#"{"errMsg":"updateHTMLWebView:ok"}"#)
        case "removeHTMLWebView":
            let hostWvId = webviewId > 0 ? webviewId : (currentPage?.webviewId ?? 0)
            let htmlId = (params["htmlId"] as? Int) ?? (params["htmlId"] as? NSNumber)?.intValue
            if htmlId == nil || state.embeddedWebView?.htmlId == htmlId {
                state.embeddedWebView = nil
                state.embeddedWebViewInstance = nil
            }
            if hostWvId > 0 {
                pendingHTMLWebViewIdByPage.removeValue(forKey: hostWvId)
            }
            reply(#"{"errMsg":"removeHTMLWebView:ok"}"#)

        // Auth & Phone Number
        case "getPhoneNumber", "getPhoneNumberV2", "getRealtimePhoneNumber":
            guard permissions.canPrompt, !preparingHostPrompt else {
                reply(Self.jsonString(["errMsg": "\(event):fail busy"]))
                return
            }
            preparingHostPrompt = true
            defer { preparingHostPrompt = false }
            let nestedData = params["data"] as? [String: Any]
            let isRealtime = (event == "getRealtimePhoneNumber")
                || ((params["api_name"] as? String) == "webapi_getuserwxphone_realtime")
                || ((nestedData?["api_name"] as? String) == "webapi_getuserwxphone_realtime")
                || ((nestedData?["isrealtime"] as? Bool) == true)
                || ((params["isrealtime"] as? Bool) == true)
            let prepPayload = Self.jsonString(["openType": isRealtime ? "getRealtimePhoneNumber" : "getPhoneNumber"])
            state.loadingHUDText = "请求中"
            let prep = await bridgeHandler(session.sessionId, "getPhoneNumberPrepare", prepPayload)
            state.loadingHUDText = nil
            guard !isTornDown, permissions.canPrompt, !Task.isCancelled else {
                reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                return
            }
            guard prep.ok,
                  let prepData = prep.resultJSON.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: prepData)) as? [String: Any],
                  obj["errMsg"] as? String == "getPhoneNumberPrepare:ok",
                  let authToken = obj["token"] as? String, !authToken.isEmpty else {
                reply(Self.jsonString(["errMsg": "\(event):fail authorization unavailable"]))
                return
            }
            let appName = (obj["appName"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? session.launchInfo.displayTitle
            let masked = (obj["maskedMobile"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "微信绑定手机号"
            state.phoneAuthPrompt = MiniProgramRuntimeState.PhoneAuthPromptState(
                callbackId: token,
                token: authToken,
                appName: appName,
                appIconUrl: obj["appIconUrl"] as? String ?? "",
                maskedMobile: masked,
                subLabel: (obj["subLabel"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "微信绑定号码",
                method: event
            )

        case "getSetting":
            reply(await permissions.getSettings(rawParamsJSON))
        case "authorize":
            reply(await permissions.authorize(params))
            refreshWindowMetrics()
        case "openSystemSetting":
            #if os(iOS)
            guard params["type"] as? String == "appAuthorize",
                  let page = currentPage, webviewId == 0 || page.webviewId == webviewId,
                  let url = URL(string: UIApplication.openSettingsURLString) else {
                reply(#"{"errMsg":"openSystemSetting:fail unsupported setting"}"#)
                return
            }
            guard await permissions.ask(title: "打开系统设置", message: "前往此应用的 iOS 设置页？系统权限由你自行修改。",
                                        allow: "打开", deny: "取消"),
                  !isTornDown, !enteredBackground, !Task.isCancelled, currentPage === page,
                  UIApplication.shared.applicationState == .active else {
                reply(#"{"errMsg":"openSystemSetting:fail cancel"}"#)
                return
            }
            let opened = await UIApplication.shared.open(url)
            reply(Self.jsonString(["errMsg": opened ? "openSystemSetting:ok" : "openSystemSetting:fail unavailable"]))
            #else
            reply(#"{"errMsg":"openSystemSetting:fail unsupported setting"}"#)
            #endif
        case "openSetting":
            reply(await permissions.openSettings(rawParamsJSON, fromJS: true))
            refreshWindowMetrics()

        // Location
        case "getLocation", "getFuzzyLocation":
            #if canImport(CoreLocation)
            let reqType = (params["type"] as? String ?? "wgs84").lowercased()
            let isFuzzy = (event == "getFuzzyLocation")
            let result = await locationBridge.requestLocation(type: reqType, fuzzy: isFuzzy)
            guard canReturnLocation(fuzzy: isFuzzy) else {
                reply(Self.jsonString(["errMsg": "\(event):fail auth deny"]))
                return
            }
            switch result {
            case .success(let loc):
                let payload: [String: Any] = isFuzzy
                    ? ["latitude": loc.latitude, "longitude": loc.longitude, "errMsg": "getFuzzyLocation:ok"]
                    : ["latitude": loc.latitude, "longitude": loc.longitude, "speed": loc.speed, "accuracy": loc.accuracy, "altitude": loc.altitude, "verticalAccuracy": loc.verticalAccuracy, "horizontalAccuracy": loc.horizontalAccuracy, "errMsg": "getLocation:ok"]
                reply(Self.jsonString(payload))
            case .failure(let msg):
                reply(Self.jsonString(["errMsg": "\(event):fail \(msg)"]))
            }
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        case "chooseLocation":
            #if canImport(CoreLocation)
            let res = await locationBridge.requestLocation(type: "gcj02", fuzzy: false)
            guard canReturnLocation() else {
                reply(#"{"errMsg":"chooseLocation:fail auth deny"}"#)
                return
            }
            switch res {
            case .success(let loc):
                let wgs = MiniProgramLocationBridge.gcj02ToWgs84(lat: loc.latitude, lon: loc.longitude)
                let resolved = await MiniProgramLocationBridge.reverseGeocode(lat: wgs.latitude, lon: wgs.longitude)
                guard canReturnLocation(), permissions.canPrompt else {
                    reply(#"{"errMsg":"chooseLocation:fail cancel"}"#)
                    return
                }
                state.locationPicker = .init(
                    callbackId: token,
                    name: resolved.name.isEmpty ? "当前位置" : resolved.name,
                    address: resolved.address,
                    latitude: loc.latitude,
                    longitude: loc.longitude
                )
            case .failure(let msg):
                reply(Self.jsonString(["errMsg": "chooseLocation:fail \(msg)"]))
            }
            #else
            reply(#"{"errMsg":"chooseLocation:fail unsupported"}"#)
            #endif

        case "openLocation":
            #if canImport(CoreLocation) && canImport(MapKit)
            let lat = params["latitude"] as? Double ?? 0
            let lon = params["longitude"] as? Double ?? 0
            let wgs = MiniProgramLocationBridge.gcj02ToWgs84(lat: lat, lon: lon)
            let item = MKMapItem(placemark: MKPlacemark(coordinate: CLLocationCoordinate2D(latitude: wgs.latitude, longitude: wgs.longitude)))
            let name = params["name"] as? String ?? ""
            let address = params["address"] as? String ?? ""
            item.name = name.isEmpty ? (address.isEmpty ? "目标位置" : address) : name
            item.openInMaps(launchOptions: nil)
            reply(#"{"errMsg":"openLocation:ok"}"#)
            #else
            reply(#"{"errMsg":"openLocation:fail unsupported"}"#)
            #endif

        case "startLocationUpdate", "enableLocationUpdate", "stopLocationUpdate", "disableLocationUpdate",
             "startLocationUpdateBackground", "enableLocationUpdateBackground":
            #if canImport(CoreLocation)
            if event == "disableLocationUpdate" || event == "stopLocationUpdate" || params["enable"] as? Bool == false {
                cancelLocationUpdates()
                reply(Self.jsonString(["errMsg": "\(event):ok"]))
                return
            }
            let reqType = (params["type"] as? String ?? "gcj02").lowercased()
            guard locationTicket == locationGeneration, canReturnLocation(), !Task.isCancelled,
                  ["wgs84", "gcj02"].contains(reqType) else {
                reply(Self.jsonString(["errMsg": "\(event):fail cancelled or invalid location request"]))
                return
            }
            let background = event.hasSuffix("Background")
            if background {
                #if os(iOS)
                guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                    state.childLaunch == nil, state.embeddedWebView == nil, state.embeddedChildLaunch == nil,
                    UIApplication.shared.applicationState == .active
                else {
                    reply(Self.jsonString(["errMsg": "\(event):fail inactive page"]))
                    return
                }
                let scope = "scope.userLocationBackground"
                let auth = await permissions.authorize(["scope": scope])
                guard MiniProgramHostPermissions.object(auth)?["errMsg"] as? String == "authorize:ok",
                    state.localScopeOverrides[scope] == true, canReturnLocation(), locationTicket == locationGeneration,
                    currentPage === page, permissions.canPrompt,
                    await permissions.ask(
                        title: "允许本次后台定位？",
                        message:
                            "「\(session.launchInfo.displayTitle)」在你切到其他 App 或锁屏后仍可收到位置，最长 15 分钟。返回后可点顶部提示立即停止。离开本页或撤销权限也会停止。",
                        allow: "本次允许", deny: "取消"), currentPage === page, !Task.isCancelled,
                    UIApplication.shared.applicationState == .active, state.localScopeOverrides[scope] == true,
                    locationTicket == locationGeneration, canReturnLocation()
                else {
                    reply(Self.jsonString(["errMsg": "\(event):fail background authorization denied"]))
                    return
                }
                cancelLocationUpdates()
                state.backgroundLocationPage = page.webviewId
                locationUntil = ContinuousClock.now.advanced(by: .seconds(900))
                locationExpiry = Task { @MainActor [weak self] in
                    do { try await Task.sleep(for: .seconds(900)) } catch { return }
                    self?.cancelLocationUpdates()
                }
                #else
                reply(Self.jsonString(["errMsg": "\(event):fail unavailable"]))
                return
                #endif
            } else { cancelLocationUpdates() }
            let watch = locationGeneration
            locationBridge.startUpdating(
                type: reqType,background:background,
                onChange: { [weak self] loc in
                    guard let self, self.locationGeneration == watch else { return }
                    guard background ? self.activeLocationLease() : self.canReturnLocation() else {
                        self.cancelLocationUpdates()
                        return
                    }
                    let payload: [String: Any] = [
                        "latitude": loc.latitude, "longitude": loc.longitude, "speed": loc.speed,
                        "accuracy": loc.accuracy, "altitude": loc.altitude,
                        "verticalAccuracy": loc.verticalAccuracy, "horizontalAccuracy": loc.horizontalAccuracy
                    ]
                    self.serviceRuntime?.subscribeHandler(event: "onLocationChange", paramsJSON: Self.jsonString(payload), webviewId: 0)
                },
                onError: { [weak self] errMsg in
                    guard let self,self.locationGeneration == watch,!self.isTornDown else { return }
                    if self.locationBridge.authorizationBool() != true { self.cancelLocationUpdates() }
                    guard !self.enteredBackground else { return }
                    self.serviceRuntime?.subscribeHandler(event: "onLocationChangeError",
                        paramsJSON: Self.jsonString(["errMsg": errMsg]), webviewId: 0)
                }
            )
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        // Clipboard, Haptics, Screen, Phone, ScanCode
        case "setClipboardData":
            let data = params["data"] as? String ?? ""
            #if canImport(UIKit)
            UIPasteboard.general.string = data
            #elseif canImport(AppKit)
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(data, forType: .string)
            #endif
            reply(#"{"errMsg":"setClipboardData:ok"}"#)
        case "getClipboardData":
            var clip = ""
            #if canImport(UIKit)
            clip = UIPasteboard.general.string ?? ""
            #elseif canImport(AppKit)
            clip = NSPasteboard.general.string(forType: .string) ?? ""
            #endif
            reply(Self.jsonString(["data": clip, "errMsg": "getClipboardData:ok"]))
        case "vibrateShort":
            #if canImport(UIKit)
            let styleStr = (params["type"] as? String ?? "medium").lowercased()
            let style: UIImpactFeedbackGenerator.FeedbackStyle = styleStr == "heavy" ? .heavy : (styleStr == "light" ? .light : .medium)
            let gen = UIImpactFeedbackGenerator(style: style)
            gen.prepare(); gen.impactOccurred()
            #endif
            reply(#"{"errMsg":"vibrateShort:ok"}"#)
        case "vibrateLong":
            #if canImport(AudioToolbox)
            AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
            #endif
            reply(#"{"errMsg":"vibrateLong:ok"}"#)
        case "getScreenRecordingState", "checkIsOpenAccessibility":
            #if os(iOS)
            guard !enteredBackground else { reply(Self.jsonString(["errMsg":"\(event):fail in background"])); return }
            if event == "checkIsOpenAccessibility" {
                reply(Self.jsonString(["errMsg":"\(event):ok", "open":UIAccessibility.isVoiceOverRunning]))
            } else if let active = currentPage?.isScreenCaptured {
                reply(Self.jsonString(["errMsg":"\(event):ok","state":active ? "on" : "off"]))
            } else { reply(Self.jsonString(["errMsg":"\(event):fail unavailable"])) }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]))
            #endif
        case "disableScrollBounce":
            guard let page = currentPage, !enteredBackground, webviewId == 0 || webviewId == page.webviewId,
                  let value = params["disable"] as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID() else {
                reply(#"{"errMsg":"disableScrollBounce:fail invalid page or value"}"#)
                return
            }
            #if os(iOS)
            page.webView.scrollView.bounces = !value.boolValue
            reply(#"{"errMsg":"disableScrollBounce:ok"}"#)
            #else
            let ok = try? await page.webView.callAsyncJavaScript("""
                const style = document.documentElement.style;
                if (disable) {
                    if (globalThis.ltBounce === undefined) globalThis.ltBounce = style.overscrollBehaviorY;
                    style.overscrollBehaviorY = "none";
                } else if (globalThis.ltBounce !== undefined) {
                    style.overscrollBehaviorY = globalThis.ltBounce;
                    delete globalThis.ltBounce;
                }
                return true;
                """, arguments: ["disable": value.boolValue], in: nil, contentWorld: .defaultClient)
            let success = ok as? Bool == true && currentPage === page && !enteredBackground
            reply(Self.jsonString(["errMsg": success ? "disableScrollBounce:ok" : "disableScrollBounce:fail unavailable"]))
            #endif
        case "setPageOrientation":
            guard !enteredBackground, let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                  let requested = params["orientation"] as? String, ["auto", "portrait", "landscape"].contains(requested)
            else { reply(#"{"errMsg":"setPageOrientation:fail invalid page or orientation"}"#); return }
            #if os(iOS)
            let changed = await page.requestOrientation(requested)
            let success = changed && page === currentPage && !isTornDown && !enteredBackground
            #else
            let success = requested == "auto" || orientation(for: snapshot.readMetrics().viewport) == requested
            #endif
            reply(Self.jsonString(["errMsg": success ? "setPageOrientation:ok" : "setPageOrientation:fail unavailable"]))
        case "enableDeviceOrientationChangeListening":
            lastOrientation = params["enable"] as? Bool == true ? orientation(for: snapshot.readMetrics().viewport) : nil
            reply(Self.jsonString(["errMsg":"\(event):ok"]))
        case "setKeepScreenOn", "getScreenBrightness", "setScreenBrightness":
            #if canImport(UIKit)
            guard !enteredBackground, UIApplication.shared.applicationState == .active else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive"]))
                return
            }
            if event == "getScreenBrightness" {
                reply(Self.jsonString(["value":Double(UIScreen.main.brightness),"errMsg":"getScreenBrightness:ok"]))
            } else if event == "setKeepScreenOn", let keep = params["keepScreenOn"] as? Bool {
                if previousIdleTimer == nil { previousIdleTimer = UIApplication.shared.isIdleTimerDisabled }
                UIApplication.shared.isIdleTimerDisabled = keep || (previousIdleTimer ?? false)
                reply(#"{"errMsg":"setKeepScreenOn:ok"}"#)
            } else if event == "setScreenBrightness", let value = params["value"] as? Double, (0...1).contains(value) {
                let screen = UIScreen.main
                if previousBrightness == nil || abs(screen.brightness - (appliedBrightness ?? -1)) >= 0.005 {
                    previousBrightness = screen.brightness
                }
                screen.brightness = CGFloat(value)
                appliedBrightness = screen.brightness
                reply(#"{"errMsg":"setScreenBrightness:ok"}"#)
            } else { reply(Self.jsonString(["errMsg":"\(event):fail invalid parameter"])) }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]))
            #endif
        case "makePhoneCall":
            #if canImport(UIKit)
            guard let url = MiniProgramHostPermissions.telephone(params["phoneNumber"] as? String ?? "") else {
                reply(#"{"errMsg":"makePhoneCall:fail invalid phoneNumber"}"#)
                return
            }
            guard await permissions.ask(title: "拨打电话", message: "「\(session.launchInfo.displayTitle)」请求拨打 \(url.absoluteString.dropFirst(4))。",
                                        allow: "继续", deny: "取消"),
                  !isTornDown, !enteredBackground, UIApplication.shared.applicationState == .active else {
                reply(#"{"errMsg":"makePhoneCall:fail cancel"}"#)
                return
            }
            let opened = await UIApplication.shared.open(url)
            reply(opened ? #"{"errMsg":"makePhoneCall:ok"}"# : #"{"errMsg":"makePhoneCall:fail phone unavailable"}"#)
            #else
            reply(#"{"errMsg":"makePhoneCall:fail unsupported"}"#)
            #endif
        case "scanCode":
            guard let scan = MiniProgramScanRequest(params), let page = currentPage,
                  webviewId == 0 || webviewId == page.webviewId else {
                reply(#"{"errMsg":"scanCode:fail unsupported scan type or inactive page"}"#)
                return
            }
            #if os(iOS)
            if let response = await beginScan(scan, token: token, page: page) { reply(response) }
            #else
            reply(#"{"errMsg":"scanCode:fail scanner unavailable"}"#)
            #endif

        case "detectImageCode":
            // This path is limited to the caller's own package or wxfile.
            // No remote requests, scan history, device photos or URL actions.
            guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                  !enteredBackground, let request = MiniProgramScanRequest(params), !request.cameraOnly,
                  let source = params["imageUrl"] as? String, !source.isEmpty, source.utf8.count <= 4096,
                  !source.hasPrefix("//"), !source.contains("\\"), !source.split(separator: "/").contains(".."),
                  source.hasPrefix("wxfile://") || !source.contains(":"),
                  let data = await loadMediaData(source), data.count <= 20 * 1024 * 1024 else {
                reply(#"{"errMsg":"detectImageCode:fail invalid local image"}"#)
                return
            }
            let hits = await Task.detached(priority: .userInitiated) { request.decode(data) }.value
            guard !isTornDown, !enteredBackground, currentPage === page, let hits else {
                reply(#"{"errMsg":"detectImageCode:fail cancelled or unavailable"}"#)
                return
            }
            reply(Self.jsonString(["errMsg":"detectImageCode:ok", "results":hits.map(\.fields)]))

        case "saveFileToDisk", "shareFileMessage", "shareVideoMessage":
            #if os(iOS)
            reply(await exportFile(event,params: params, webviewId: webviewId))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]))
            #endif
        case "chooseContact", "chooseFile", "chooseMessageFile":
            if event == "chooseMessageFile", let result = await chooseAttachments(params:params,webviewId:webviewId) {
                reply(result)
                return
            }
            #if os(iOS)
            reply(await selectLocalData(event, params: params, webviewId: webviewId))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]))
            #endif

        // Images & Media
        case "previewImage", "previewMedia":
            let urls: [String]
            let current: Int
            var videos = Set<Int>()
            if event == "previewMedia" {
                guard let sources = params["sources"] as? [[String:Any]], (1...50).contains(sources.count),
                      sources.allSatisfy({ $0["url"] is String && ["image","video"].contains($0["type"] as? String ?? "image") }) else {
                    reply(#"{"errMsg":"previewMedia:fail invalid sources"}"#)
                    return
                }
                urls = sources.compactMap { $0["url"] as? String }
                for i in sources.indices where sources[i]["type"] as? String == "video" { videos.insert(i) }
                current = params["current"] as? Int ?? 0
            } else {
                urls = params["urls"] as? [String] ?? []
                current = (params["current"] as? String).flatMap { urls.firstIndex(of:$0) } ?? 0
            }
            let policy = MiniProgramNetworkPolicy(session.metadata)
            guard let page = currentPage, webviewId == 0 || page.webviewId == webviewId, state.imagePreview == nil,
                  urls.count <= 100, urls.indices.contains(current), urls.indices.allSatisfy({ i in
                      let src = urls[i]
                      if src.hasPrefix("data:image/") { return !videos.contains(i) && src.utf8.count <= 28_000_000 }
                      guard !src.isEmpty, src.utf8.count <= 8192, !src.hasPrefix("//") else { return false }
                      if let url = URL(string:src), let scheme = url.scheme, scheme != "wxfile" {
                          return policy.allows(url,for:.download)
                      }
                      return fileSystem.resolve(src) != nil
                  }) else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid preview or busy"]))
                return
            }
            state.imagePreview = .init(urls:urls,currentIndex:current,videoIndices:videos)
            reply(Self.jsonString(["errMsg":"\(event):ok"]))

        case "getVideoInfo", "compressVideo":
            #if canImport(AVFoundation)
            guard !enteredBackground, let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                  page.videoJobs.count < 2, let src = params["src"] as? String, !src.isEmpty else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid source, inactive or busy"]))
                return
            }
            let compression = event == "compressVideo" ? MiniProgramVideo.Compression(params) : nil
            guard event != "compressVideo" || compression != nil else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid compression options"]))
                return
            }
            let id = UUID()
            let job = Task { [weak self, fileSystem] () throws -> MiniProgramVideo.Result in
                guard let data = await self?.loadMediaData(src, limit: 100 * 1024 * 1024) else {
                    throw MiniProgramVideo.Failure.invalid
                }
                return try await MiniProgramVideo.process(data, compression:compression, files:fileSystem)
            }
            page.videoJobs[id] = job
            defer { page.videoJobs[id] = nil }
            do {
                let result = try await job.value
                guard !isTornDown, !enteredBackground, currentPage === page, page.videoJobs[id] != nil, !Task.isCancelled else {
                    if let path = result.file { _ = fileSystem.unlink(path:path) }
                    throw CancellationError()
                }
                var payload = result.info.values
                if let path = result.file { payload = ["tempFilePath":path, "size":Double(result.info.size)/1024] }
                payload["errMsg"] = "\(event):ok"
                reply(Self.jsonString(payload))
            } catch {
                let reason = job.isCancelled || error is CancellationError ? "cancel" : "unavailable or invalid video"
                reply(Self.jsonString(["errMsg":"\(event):fail \(reason)"]))
            }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif

        case "getImageInfo":
            let src = params["src"] as? String ?? ""
            let info = await resolveImageInfo(src: src)
            reply(Self.jsonString(info))

        case "getLocalImgData":
            let rawPath = (params["filePath"] as? String) ?? (params["path"] as? String) ?? ""
            if let data = await loadMediaData(rawPath), let mime = MiniProgramImageCodec.mime(data) {
                reply(Self.jsonString(["errMsg": "getLocalImgData:ok", "localData": "data:\(mime);base64,\(data.base64EncodedString())"]))
            } else {
                reply(#"{"errMsg":"getLocalImgData:fail file not found"}"#)
            }

        case "saveImageToPhotosAlbum":
            #if canImport(UIKit) && canImport(Photos)
            let fp = params["filePath"] as? String ?? ""
            if let data = await loadMediaData(fp), let img = UIImage(data: data) {
                let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
                if status == .authorized || status == .limited {
                    do {
                        try await PHPhotoLibrary.shared().performChanges { PHAssetChangeRequest.creationRequestForAsset(from: img) }
                        reply(#"{"errMsg":"saveImageToPhotosAlbum:ok"}"#)
                    } catch {
                        reply(Self.jsonString(["errMsg": "saveImageToPhotosAlbum:fail \(error.localizedDescription)"]))
                    }
                } else {
                    reply(#"{"errMsg":"saveImageToPhotosAlbum:fail auth deny"}"#)
                }
            } else {
                reply(#"{"errMsg":"saveImageToPhotosAlbum:fail invalid image"}"#)
            }
            #else
            reply(#"{"errMsg":"saveImageToPhotosAlbum:fail unsupported"}"#)
            #endif

        case "saveVideoToPhotosAlbum":
            #if canImport(UIKit) && canImport(Photos)
            let b64 = params["base64"] as? String ?? ""
            let fp = params["filePath"] as? String ?? ""
            let tmpUrl = FileManager.default.temporaryDirectory.appendingPathComponent("wx_save_vid_\(UUID().uuidString).mp4")
            defer { try? FileManager.default.removeItem(at: tmpUrl) }
            let data: Data?
            if !b64.isEmpty {
                data = b64.utf8.count <= 28_000_000 ? Data(base64Encoded:b64) : nil
            } else {
                data = await loadMediaData(fp, limit: 100 * 1024 * 1024)
            }
            guard let data, MiniProgramVideo.container(data) != nil, !isTornDown, !enteredBackground,
                  state.localScopeOverrides["scope.writePhotosAlbum"] == true,
                  (try? data.write(to:tmpUrl, options:.withoutOverwriting)) != nil else {
                reply(#"{"errMsg":"saveVideoToPhotosAlbum:fail invalid video"}"#)
                return
            }
            let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard !isTornDown, !enteredBackground, state.localScopeOverrides["scope.writePhotosAlbum"] == true,
                  status == .authorized || status == .limited else {
                reply(#"{"errMsg":"saveVideoToPhotosAlbum:fail auth deny"}"#)
                return
            }
            do {
                try await PHPhotoLibrary.shared().performChanges {
                    PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: tmpUrl)
                }
                reply(#"{"errMsg":"saveVideoToPhotosAlbum:ok"}"#)
            } catch {
                reply(Self.jsonString(["errMsg": "saveVideoToPhotosAlbum:fail \(error.localizedDescription)"]))
            }
            #else
            reply(#"{"errMsg":"saveVideoToPhotosAlbum:fail unsupported"}"#)
            #endif

        case "chooseImage", "chooseMedia", "chooseMultiMedia", "chooseVideo":
            #if os(iOS)
            reply(await pickMedia(event, params: params, webviewId: webviewId))
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        case "cropImage", "editImage":
            #if os(iOS)
            reply(await cropImage(event,params:params,webviewId:webviewId))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]))
            #endif
        case "compressImage":
            guard let options = MiniProgramImageCodec.Compression(params),
                  let src = params["src"] as? String, let data = await loadMediaData(src) else {
                reply(#"{"errMsg":"compressImage:fail invalid parameters or source"}"#)
                return
            }
            let bytes = await Task.detached(priority:.userInitiated) { options.compress(data) }.value
            let output = fileSystem.makeTempPath(ext:"jpg")
            guard !isTornDown, !Task.isCancelled, let bytes,
                  (try? bytes.write(to:output.fileURL,options:.atomic)) != nil else {
                reply(#"{"errMsg":"compressImage:fail invalid image or output"}"#)
                return
            }
            reply(Self.jsonString(["errMsg":"compressImage:ok", "tempFilePath":output.wxPath]))

        case "openDocument", "showShareImageMenu", "shareImageMessage":
            #if os(iOS)
            guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive page"]))
                return
            }
            let path = event == "shareImageMessage" ? (params["imagePath"] as? String ?? "")
                : ((params["filePath"] ?? params["path"] ?? params["imageUrl"]) as? String ?? "")
            if event == "shareImageMessage", path.isEmpty || params["recipient"] != nil || params["toUserName"] != nil {
                reply(Self.jsonString(["errMsg":"shareImageMessage:fail invalid image or target"]))
                return
            }
            let fileType = (params["fileType"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? URL(string: path)?.pathExtension ?? ""
            let data: Data?
            if event != "shareImageMessage", let raw = params["base64"] as? String, !raw.isEmpty, raw.utf8.count <= 28 * 1024 * 1024 {
                data = Data(base64Encoded: raw)
            } else { data = await loadMediaData(path) }
            guard let data, let presenter = await MiniProgramMediaPicker.readyPresenter(for:page.webView),
                  permissions.canPrompt, currentPage === page, documentPanel == nil else {
                reply(Self.jsonString(["errMsg":"\(event):fail no document or presenter"]))
                return
            }
            let panel = MiniProgramDocumentPanel()
            documentPanel = panel
            permissions.presentingSystemPanel = true
            panel.present(data:data,type:fileType,sharing:event != "openDocument",from:presenter) { [weak self] in
                self?.documentPanel = nil
                self?.permissions.presentingSystemPanel = false
            } result: { success in
                reply(Self.jsonString(["errMsg": success ? "\(event):ok" : "\(event):fail cancel or unavailable"]))
            }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif

        case "showShareMenu", "showShareMenuWithShareTicket", "hideShareMenu", "updateShareMenu",
             "updateShareMenuShareTicket", "showShareTimelineMenu", "hideShareTimelineMenu", "hideOptionMenu", "showOptionMenu":
            guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId),
                  page.menu.apply(event, ticket: params["withShareTicket"] as? Bool ?? (event == "showShareMenuWithShareTicket")) else {
                reply(Self.jsonString(["errMsg": "\(event):fail unavailable page or share ticket"]))
                return
            }
            if currentPage === page { state.menu = page.menu }
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "requestSubscribeMessage":
            reply(await permissions.subscribe(params))
        case "getUserInfo", "getUserProfile":
            reply(await permissions.userProfile(event, params: params))
        case "operateWXData":
            reply(await permissions.operate(params, raw: rawParamsJSON))
        case "startWifi":
            reply(Self.jsonString(nearby.startWifi()))
        case "stopWifi":
            nearby.stopWifi()
            reply(#"{"errMsg":"stopWifi:ok"}"#)
        case "getConnectedWifi":
            guard nearby.wifiStarted else {
                reply(#"{"errMsg":"getConnectedWifi:fail not initialized","errCode":12000}"#)
                return
            }
            guard MiniProgramDeviceAccess.configured, let owner = currentPage,
                webviewId == 0 || webviewId == owner.webviewId, !enteredBackground, !isTornDown
            else {
                reply(#"{"errMsg":"getConnectedWifi:fail unavailable","errCode":12001}"#)
                return
            }
            let stamp = nearby.wifiGeneration
            func valid() -> Bool {
                !enteredBackground && !isTornDown && !Task.isCancelled && owner === currentPage
                    && nearby.wifiGeneration == stamp && nearby.wifiStarted && state.embeddedWebView == nil
                    && state.localScopeOverrides["scope.userLocation"] == true
            }
            guard await permissions.requireLocal("scope.userLocation"), valid() else {
                reply(#"{"errMsg":"getConnectedWifi:fail auth deny","errCode":12007}"#)
                return
            }
            let status = await nearby.currentWifi(partial: params["acceptIncompleteWiFiInfo"] as? Bool == true)
            reply(valid() ? Self.jsonString(status) : #"{"errMsg":"getConnectedWifi:fail cancelled","errCode":12007}"#)
        case "connectWifi":
            reply(Self.jsonString(await joinWifi(params, webviewId: webviewId)))
        case "isSupportNFC","startNFCDiscovery","stopNFCDiscovery":
            reply(Self.jsonString(await readPublicTag(event,params:params,webviewId:webviewId)))
        case "getWifiList", "setWifiList":
            reply(Self.jsonString(["errMsg": "\(event):fail unavailable", "errCode": nearby.wifiStarted ? 12001 : 12000]))
        case "startBeaconDiscovery":
            guard let ids = MiniProgramNearby.identifiers(params["uuids"]) else {
                reply(#"{"errMsg":"startBeaconDiscovery:fail invalid service uuid","errCode":11006}"#)
                return
            }
            guard await permissions.requireLocal("scope.userLocation"), !isTornDown,
                  await permissions.requireLocal("scope.bluetooth"), !isTornDown else {
                reply(#"{"errMsg":"startBeaconDiscovery:fail auth deny","errCode":11003}"#)
                return
            }
            reply(Self.jsonString(nearby.startBeacons(ids)))
        case "stopBeaconDiscovery":
            nearby.stopBeacons()
            reply(#"{"errMsg":"stopBeaconDiscovery:ok"}"#)
        case "getBeacons":
            reply(Self.jsonString(nearby.beacons()))
        case "setInnerAudioOption":
            #if canImport(AVFoundation)
            reply(Self.jsonString(audioManager?.configure(params) ?? ["errMsg": "setInnerAudioOption:fail unavailable"]))
            #else
            reply(#"{"errMsg":"setInnerAudioOption:fail unavailable"}"#)
            #endif
        case "setBackgroundColor", "setBackgroundTextStyle", "setTopBarText":
            guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId),
                  page.appearance.apply(event, params: params) else {
                reply(Self.jsonString(["errMsg": "\(event):fail invalid page or parameters"]))
                return
            }
            if page === currentPage { state.pageAppearance = page.appearance }
            reply(Self.jsonString(["errMsg": "\(event):ok"]))

        case "setBackgroundFetchToken", "getBackgroundFetchToken", "getBackgroundFetchData":
            reply(permissions.fetchRegistration(event, params: params))

        case "applyUpdate", "updateApp":
            guard updateReady, !applyingUpdate else {
                reply(Self.jsonString(["errMsg": "\(event):fail update is not ready"]))
                return
            }
            applyingUpdate = true
            updateReady = false
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
            await onApplyUpdate()

        case "setEnableDebug":
            guard let debug = params["enableDebug"] as? Bool else {
                reply(#"{"errMsg":"setEnableDebug:fail invalid state"}"#)
                return
            }
            state.enableDebug = debug
            snapshot.updateDevice { $0.enableDebug = debug }
            reply(#"{"errMsg":"setEnableDebug:ok"}"#)

        // Audio & Recorder
        case "getAvailableAudioSources":
            #if os(iOS)
            reply(Self.jsonString(["errMsg":"getAvailableAudioSources:ok","audioSources":MiniProgramAudioManager.availableSources()]))
            #else
            reply(Self.jsonString(["errMsg":"getAvailableAudioSources:fail unavailable"]))
            #endif
        case "createAudioInstance", "createAudioInstanceAsync":
            #if canImport(AVFoundation)
            guard let aid = audioManager?.createAudioInstance(), !aid.isEmpty else {
                reply(Self.jsonString(["errMsg":"\(event):fail audio unavailable or busy"]))
                return
            }
            reply(Self.jsonString(["errMsg":"\(event):ok","audioId":aid]))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif
        case "setAudioState":
            #if canImport(AVFoundation)
            let aid = params["audioId"] as? String ?? ""
            let success = await audioManager?.setAudioState(audioId: aid, params: params) == true
            reply(Self.jsonString(["errMsg": success ? "setAudioState:ok" : "setAudioState:fail unavailable source or instance"]))
            #else
            reply(#"{"errMsg":"setAudioState:fail unsupported"}"#)
            #endif
        case "operateAudio":
            #if canImport(AVFoundation)
            let aid = params["audioId"] as? String ?? ""
            let op = params["operationType"] as? String ?? ""
            let cur = params["currentTime"] as? Double
            reply(Self.jsonString(audioManager?.operateAudio(audioId: aid, operationType: op, currentTime: cur) ?? ["errMsg": "operateAudio:fail"]))
            #else
            reply(#"{"errMsg":"operateAudio:fail unsupported"}"#)
            #endif
        case "getAudioState":
            #if canImport(AVFoundation)
            let aid = params["audioId"] as? String ?? ""
            reply(Self.jsonString(audioManager?.getAudioState(audioId: aid) ?? ["errMsg": "getAudioState:fail"]))
            #else
            reply(#"{"errMsg":"getAudioState:fail unsupported"}"#)
            #endif
        case "destroyAudioInstance":
            #if canImport(AVFoundation)
            let aid = params["audioId"] as? String ?? ""
            audioManager?.destroyAudioInstance(audioId: aid)
            reply(#"{"errMsg":"destroyAudioInstance:ok"}"#)
            #else
            reply(#"{"errMsg":"destroyAudioInstance:fail unsupported"}"#)
            #endif
        case "playVoice", "pauseVoice", "stopVoice":
            #if canImport(AVFoundation)
            guard let audioManager, !enteredBackground, let page = currentPage,
                  webviewId == 0 || webviewId == page.webviewId else {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive page"]))
                return
            }
            await audioManager.localVoice(event, params: params) { message in
                reply(Self.jsonString(["errMsg": message]))
            }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif
        case "getMusicPlayerState":
            #if canImport(AVFoundation)
            reply(Self.jsonString(audioManager?.legacyPlayerState() ?? ["errMsg":"\(event):fail unavailable"]))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif
        case "operateMusicPlayer", "operateBackgroundAudio", "setBackgroundAudioState", "operateTingAudio", "setTingAudioState":
            #if canImport(AVFoundation)
            let out = await audioManager?.background(event,params:params) ?? ["errMsg":"\(event):fail unavailable"]
            reply(Self.jsonString(out))
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif
        case "getBackgroundAudioState", "getTingAudioState":
            reply(Self.jsonString(snapshot.audioState("bg_audio",event:event)))
        case "operateRecorder", "startRecord", "stopRecord":
            #if os(iOS)
            let stopping = event == "stopRecord" || (event == "operateRecorder" &&
                (params["operationType"] ?? params["operation"]) as? String == "stop")
            if !stopping, let page = currentPage, page.livePusherRequest != nil || page.livePusher != nil {
                reply(Self.jsonString(["errMsg": "\(event):fail capture busy"]))
                return
            }
            #endif
            #if canImport(AVFoundation)
            guard let audioManager else { reply(Self.jsonString(["errMsg":"\(event):fail unavailable"])); return }
            if event == "operateRecorder" {
                guard legacyRecord == nil else { reply(#"{"errMsg":"operateRecorder:fail recorder busy"}"#);return }
                reply(Self.jsonString(audioManager.operateRecorder(params:params)))
            } else {
                guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                      event == "startRecord" ? legacyRecord == nil : legacyRecord?.page == page.webviewId else {
                    reply(Self.jsonString(["errMsg":"\(event):fail busy or no active recording"]))
                    return
                }
                var rec = params
                rec["operationType"] = event == "startRecord" ? "start" : "stop"
                let output = audioManager.operateRecorder(params:rec)
                let message = output["errMsg"] as? String ?? "operateRecorder:fail unavailable"
                if event == "startRecord", message == "operateRecorder:ok" {
                    // Unlike RecorderManager, wx.startRecord finishes with a file, not a start acknowledgement.
                    legacyRecord = (token,page.webviewId)
                } else {
                    reply(Self.jsonString(["errMsg":message.replacingOccurrences(of:"operateRecorder:",with:"\(event):")]))
                }
            }
            #else
            reply(Self.jsonString(["errMsg":"\(event):fail unsupported"]))
            #endif

        // Native <map>
        case "insertMap", "insertXWebMap", "updateMap", "updateXWebMap", "removeMap", "removeXWebMap",
             "updateMapMarkers", "addMapMarkers", "removeMapMarkers", "addMapLines", "removeMapLines",
             "addMapCircles", "addMapPolygons", "includeMapPoints", "moveToMapLocation", "translateMapMarker",
             "getMapCenterLocation", "getMapRegion", "getMapScale", "getMapRotate","getMapSkew","getMapMarker",
             "moveMapMarkerAlong","hasUseShowLocation","setMapBoundary","setMapCenterOffset","initMapMarkerCluster",
             "toScreenLocation","fromScreenLocation","addMapControls","addMapGroundOverlay","updateMapGroundOverlay",
             "removeMapGroundOverlay","addMapArc","removeMapArc":
            guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId),
                  let key = MiniProgramMapOperations.id(params) else {
                reply(Self.jsonString(["errMsg": "\(event):fail missing map or page"]))
                return
            }
            var data = params
            let needsLocation = event == "moveToMapLocation" && params["latitude"] == nil && params["longitude"] == nil
            if needsLocation || params["showLocation"] as? Bool == true {
                guard page === currentPage, !enteredBackground, !isTornDown else {
                    reply(Self.jsonString(["errMsg": "\(event):fail inactive page"]))
                    return
                }
                let granted = await permissions.requireLocal("scope.userLocation")
                guard !isTornDown, !enteredBackground, currentPage === page else {
                    reply(Self.jsonString(["errMsg": "\(event):fail inactive page"]))
                    return
                }
                if needsLocation {
                    #if canImport(CoreLocation)
                    guard granted, case .success(let location) = await locationBridge.requestLocation(type: "gcj02", fuzzy: false),
                          state.localScopeOverrides["scope.userLocation"] == true, !isTornDown,
                          !enteredBackground, currentPage === page else {
                        reply(Self.jsonString(["errMsg": "\(event):fail location unavailable"]))
                        return
                    }
                    data["latitude"] = location.latitude; data["longitude"] = location.longitude
                    #else
                    reply(Self.jsonString(["errMsg": "\(event):fail location unavailable"]))
                    return
                    #endif
                } else {
                    // A denied location dot must not make a static map unusable.
                    data["showLocation"] = granted
                }
            }
            reply(Self.jsonString(await mapCommand(event, data, page:page, key:key)))

        // WAWebview also uses the *WebGLCanvas transport for type="2d".
        // Opaque GL nodes use a separately probed WebKit graphics context.
        case "insertWebGLCanvas", "insertXWebWebGLCanvas", "updateWebGLCanvas", "updateXWebWebGLCanvas",
             "removeWebGLCanvas", "removeXWebWebGLCanvas":
            guard webviewId > 0, let page = findPage(webviewId:webviewId), let serviceRuntime,
                  let raw = params["canvasId"] ?? (params["data"] as? [String:Any])?["canvasNumber"] ?? params["viewId"],
                  raw is Int || raw is String else {
                reply(Self.jsonString(["errMsg":"\(event):fail missing page or component"]))
                return
            }
            let id = String(describing:raw)
            let insert = event.hasPrefix("insert"), remove = event.hasPrefix("remove")
            guard !id.isEmpty, id.utf8.count <= 128,
                  insert ? (params["transparentBackground"] is Bool && page.canvasLinks[id] == nil)
                         : page.canvasLinks[id] != nil else {
                reply(Self.jsonString(["errMsg":"\(event):fail missing component or unsupported WebGL"]))
                return
            }
            let method = insert ? "insertCanvas" : remove ? "removeCanvas" : "updateCanvas"
            var options = params
            options["canvasId"] = raw
            var result = await page.canvasEvent(method,params:options,scale:1,files:fileSystem,load:{_ in nil})
            var ok = result["errMsg"] as? String == method + ":ok"
            if ok, insert {
                let link = UUID().uuidString
                page.canvasLinks[id] = link
                page.canvasRuntime = serviceRuntime
                let attached = await serviceRuntime.attachCanvas(id, token:link,
                    glOnly:params["transparentBackground"] as? Bool == false) { [weak page] frame in
                    Task { @MainActor [weak page] in page?.presentCanvas(id,token:link,image:frame.image,png:frame.png) }
                }
                if !attached || page.canvasLinks[id] != link || isTornDown {
                    if attached { serviceRuntime.detachCanvas(id,token:link) }
                    if page.canvasLinks[id] == link {
                        page.canvasLinks[id] = nil
                        _ = await page.canvasEvent("removeCanvas",params:options,scale:1,files:fileSystem,load:{_ in nil})
                    }
                    ok = false
                    result = [:]
                }
            } else if ok,remove,let link = page.canvasLinks.removeValue(forKey:id) {
                serviceRuntime.detachCanvas(id,token:link)
            }
            result["errMsg"] = ok ? "\(event):ok" : "\(event):fail unavailable canvas surface"
            reply(Self.jsonString(result))

        // Native <canvas> 2D
        case "insertCanvas", "insertXWebCanvas", "updateCanvas", "updateXWebCanvas",
             "removeCanvas", "removeXWebCanvas", "drawCanvas", "canvasToTempFilePath",
             "canvasGetImageData", "canvasPutImageData":
            guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId) else {
                reply(Self.jsonString(["errMsg": "\(event):fail missing page"]))
                return
            }
            if event.hasPrefix("remove") || event.hasPrefix("update") {
                let raw = params["canvasId"] ?? params["canvasNumber"] ?? params["viewId"] ?? params["id"]
                if let raw, page.canvasLinks[String(describing:raw)] != nil {
                    reply(Self.jsonString(["errMsg":"\(event):fail mismatched canvas type"]))
                    return
                }
            }
            let result = await page.canvasEvent(event, params: params, scale: CGFloat(snapshot.readMetrics().pixelRatio),
                                                files: fileSystem, load: { await self.loadMediaData($0) })
            reply(Self.jsonString(result))

        case "base64ToTempFilePath":
            let encoded = params["base64Data"] as? String ?? ""
            let raw = encoded.hasPrefix("data:") ? String(encoded.split(separator: ",", maxSplits: 1).last ?? "") : encoded
            guard !raw.isEmpty, raw.utf8.count < 28_000_000, let bytes = Data(base64Encoded: raw) else {
                reply(#"{"errMsg":"base64ToTempFilePath:fail invalid data"}"#); return
            }
            let output = fileSystem.makeTempPath(ext: params["fileType"] as? String ?? "png")
            do {
                try bytes.write(to: output.fileURL, options: .atomic)
                reply(Self.jsonString(["errMsg":"base64ToTempFilePath:ok","tempFilePath":output.wxPath]))
            } catch { reply(#"{"errMsg":"base64ToTempFilePath:fail write error"}"#) }

        // HLS pulls are scoped to a live component. JS cannot specify the next URL.
        case "readMediaFragment":
            guard let page = currentPage, webviewId == page.webviewId, let key = params["key"] as? String,
                  let stream = page.mediaStreams[key], stream.token == params["stream"] as? String else {
                reply(#"{"errMsg":"readMediaFragment:fail inactive component"}"#)
                return
            }
            guard !enteredBackground else { reply(#"{"errMsg":"readMediaFragment:ok","wait":true}"#); return }
            do {
                let fragment = try await stream.next()
                guard !isTornDown, page === currentPage, page.mediaStreams[key] === stream else { throw CancellationError() }
                switch fragment {
                case .segment(let bytes):
                    var packet: [String:Any] = ["errMsg":"readMediaFragment:ok","bytes":bytes.base64EncodedString(),
                                              "restart":stream.restart,"mime":stream.mime]
                    if let variant=stream.selected { packet["quality"] = variant.info }
                    reply(Self.jsonString(packet))
                case .wait: reply(#"{"errMsg":"readMediaFragment:ok","wait":true}"#)
                case .end:
                    page.completedMedia[key] = stream.duration != nil ? stream : nil
                    page.mediaStreams[key] = nil
                    reply(#"{"errMsg":"readMediaFragment:ok","ended":true}"#)
                }
            } catch { reply(#"{"errMsg":"readMediaFragment:fail expired or unsupported stream"}"#) }

        // Video / Camera / LivePlayer / LivePusher
        case "insertVideoPlayer", "updateVideoPlayer", "removeVideoPlayer", "operateVideoPlayer",
             "insertLivePlayer", "updateLivePlayer", "removeLivePlayer", "operateLivePlayer",
             "insertXWebVideo", "updateXWebVideo", "removeXWebVideo", "operateXWebVideo",
             "insertXWebLivePlayer", "updateXWebLivePlayer", "removeXWebLivePlayer", "operateXWebLivePlayer":
            guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId), page === currentPage,
                  let key = MiniProgramPageMedia.key(event: event, params: params) else {
                reply(Self.jsonString(["errMsg": "\(event):fail missing component or page"]))
                return
            }
            let operation = (params["type"] ?? params["operationType"]) as? String ?? ""
            if enteredBackground, !event.hasPrefix("remove"), !["stop", "pause"].contains(operation) {
                reply(Self.jsonString(["errMsg":"\(event):fail inactive page"]))
                return
            }
            if event.hasPrefix("operate"), ["seek","stop","switchQuality"].contains(operation),
               let plan = page.mediaStreams[key] ?? page.completedMedia[key], let duration = plan.duration {
                let arg = (params["data"] as? [Any])?.first ?? params["data"] ?? params["currentTime"]
                let target = (arg as? [String:Any])?["position"] ?? arg
                let stop = operation == "stop"
                let quality = operation == "switchQuality"
                let rate = params["bitrate"] ?? (arg as? [String:Any])?["bitrate"] ?? arg
                let bitrate = quality ? rate as? Int : nil
                let requested = stop ? 0.0 : (target as? NSNumber)?.doubleValue ?? -1
                if quality {
                    guard let bitrate,let n = rate as? NSNumber,CFGetTypeID(n) != CFBooleanGetTypeID(),!plan.variants.isEmpty,
                          bitrate == 0 || plan.variants.contains(where: {$0.bandwidth == bitrate}) else {
                        reply(Self.jsonString(["errMsg":"\(event):fail invalid bitrate"]))
                        return
                    }
                }
                guard stop || !enteredBackground, quality || (0...duration).contains(requested),
                      stop || quality || (target as? NSNumber).map({ CFGetTypeID($0) != CFBooleanGetTypeID() }) == true,
                      params["fromStream"] == nil || params["fromStream"] as? String == plan.token,
                      page.mediaLoads[key] == nil || stop else {
                    reply(Self.jsonString(["errMsg":"\(event):fail invalid or busy seek"]))
                    return
                }
                let ticket = UUID()
                page.mediaLoads[key] = ticket
                defer { if page.mediaLoads[key] == ticket { page.mediaLoads[key] = nil } }
                func valid() -> Bool {
                    !isTornDown && !enteredBackground && currentPage === page && page.mediaLoads[key] == ticket
                      && (page.mediaStreams[key] ?? page.completedMedia[key]) === plan
                }
                guard let state = await MiniProgramPageMedia.transport(page.webView,key:key,token:plan.token,
                        target:quality ? nil : requested,stop:stop),page.mediaLoads[key] == ticket else {
                    reply(Self.jsonString(["errMsg":"\(event):fail player unavailable"]))
                    return
                }
                if state.handled {
                    reply(Self.jsonString(["errMsg":"\(event):ok"]))
                    return
                }
                let time = quality ? min(state.position,duration) : requested
                guard valid(),let positioned = try? await plan.positioned(at:time,bitrate:bitrate), valid() else {
                    reply(Self.jsonString(["errMsg":"\(event):fail seek unavailable"]))
                    return
                }
                var options: [String:Any] = [:]
                for field in ["viewId","id","videoPlayerId","livePlayerId"] { options[field] = params[field] }
                let update = key.hasPrefix("live:") ? "updateLivePlayer" : "updateVideoPlayer"
                var wasComplete = false
                let ok = await MiniProgramPageMedia.run(webView:page.webView,pageId:page.webviewId,event:update,
                    params:options,data:positioned.takeInitial(),stream:positioned,seek:time,stopAfterSeek:stop) {
                    guard valid() else {return false}
                    wasComplete = page.completedMedia[key] != nil
                    page.completedMedia[key] = nil
                    page.mediaStreams[key] = positioned
                    return true
                }
                if !ok, page.mediaStreams[key] === positioned {
                    page.mediaStreams[key] = wasComplete ? nil : plan
                    page.completedMedia[key] = wasComplete ? plan : nil
                }
                if ok && quality {
                    reply(Self.jsonString(["errMsg":"\(event):ok","qualities":positioned.variants.map(\.info),
                                           "bitrate":positioned.selected?.bandwidth ?? 0]))
                } else { reply(Self.jsonString(["errMsg": ok ? "\(event):ok" : "\(event):fail seek interrupted"])) }
                return
            }
            if event.hasPrefix("operate"), operation=="switchQuality" || operation=="getAvailableQualities" {
                guard !enteredBackground,let stream=page.mediaStreams[key] ?? page.completedMedia[key],!stream.variants.isEmpty else {
                    reply(Self.jsonString(["errMsg":"\(event):fail no adjustable stream"]));return
                }
                if operation=="switchQuality" {
                    let first = (params["data"] as? [Any])?.first
                    guard let bitrate=(params["bitrate"] ?? (first as? [String:Any])?["bitrate"] ?? first) as? Int else {
                        reply(Self.jsonString(["errMsg":"\(event):fail invalid bitrate"]));return
                    }
                    do {
                        try await stream.select(bitrate:bitrate)
                        guard !enteredBackground,!isTornDown,currentPage === page,page.mediaStreams[key] === stream else {throw CancellationError()}
                    } catch {reply(Self.jsonString(["errMsg":"\(event):fail quality unavailable"]));return}
                }
                reply(Self.jsonString(["errMsg":"\(event):ok","qualities":stream.variants.map(\.info),
                                       "bitrate":stream.selected?.bandwidth ?? 0]))
                return
            }
            if event.hasPrefix("operate"), operation=="snapshot" || operation=="snapshotView" {
                guard !enteredBackground,let image=await MiniProgramPageMedia.snapshot(webView:page.webView,key:key,
                    compressed:params["quality"] as? String == "compressed"), !enteredBackground,!isTornDown,currentPage === page else {
                    reply(Self.jsonString(["errMsg":"\(event):fail no video frame"]));return
                }
                let temp=fileSystem.makeTempPath(ext:image.starts(with:[0xff,0xd8,0xff]) ? "jpg":"png")
                do {
                    try image.write(to:temp.fileURL,options:.atomic)
                    reply(Self.jsonString(["errMsg":"\(event):ok","tempImagePath":temp.wxPath,"tempFilePath":temp.wxPath]))
                } catch {reply(Self.jsonString(["errMsg":"\(event):fail cannot save frame"]))}
                return
            }
            let src = MiniProgramPageMedia.source(params)
            let replacing = event.hasPrefix("insert") || event.hasPrefix("update") && src != nil
            let stamp = UUID()
            if event.hasPrefix("remove") {
                page.mediaLoads[key] = nil
                page.mediaStreams[key] = nil
                page.completedMedia[key] = nil
            }
            func hasCapacity() -> Bool {
                page.mediaStreams[key] != nil || page.completedMedia[key] != nil ||
                    page.mediaStreams.count + page.completedMedia.count < 4
            }
            if replacing { page.mediaLoads[key] = stamp }
            defer { if page.mediaLoads[key] == stamp { page.mediaLoads[key] = nil } }
            var bytes: Data?
            var stream: MiniProgramHLS?
            if replacing, let src, !src.isEmpty {
                if let url = URL(string: src), url.pathExtension.lowercased() == "m3u8" {
                    let rate = params["preferredPeakBitRate"] as? Int
                    guard !enteredBackground, hasCapacity() else {
                        reply(Self.jsonString(["errMsg":"\(event):fail unavailable stream"]))
                        return
                    }
                    do {
                        let session: MiniProgramHLS
                        if url.scheme?.lowercased() == "https", let networkManager {
                            let policy = MiniProgramNetworkPolicy(self.session.metadata)
                            session = try await MiniProgramHLS.open(url, policy: policy, preferredRate: rate,
                                transport: { target, range in
                                    let (data,http) = try await networkManager.downloadMedia(target, byteRange: range)
                                    guard let final = http.url else { throw MiniProgramHLS.Failure.origin }
                                    return (data,final)
                                })
                        } else {
                            session = try await MiniProgramHLS.openLocal(src, preferredRate: rate) { [weak self] file in
                                await self?.readAnyPathDataAsync(file, limit: 32 * 1024 * 1024)
                            }
                        }
                        if let start = (params["initialTime"] as? NSNumber)?.doubleValue, start > 0,
                           session.duration != nil {
                            stream = try await session.positioned(at: start)
                        } else { stream = session }
                        bytes = stream?.takeInitial()
                    } catch {
                        reply(Self.jsonString(["errMsg":"\(event):fail unsupported or untrusted stream"]))
                        return
                    }
                } else { bytes = await loadMediaData(src) }
                guard !isTornDown, !enteredBackground, page === currentPage, page.mediaLoads[key] == stamp,
                      stream == nil || hasCapacity() else {
                    reply(Self.jsonString(["errMsg": "\(event):fail cancelled"]))
                    return
                }
            }
            var previous: MiniProgramHLS?
            var complete: MiniProgramHLS?
            var committed = false
            let ok = await MiniProgramPageMedia.run(webView:page.webView, pageId:page.webviewId,
                                                     event:event, params:params, data:bytes, stream:stream) {
                guard !isTornDown,!enteredBackground,currentPage === page,page.mediaLoads[key] == stamp,
                      stream == nil || hasCapacity() else {return false}
                previous = page.mediaStreams[key]
                complete = page.completedMedia[key]
                page.completedMedia[key] = nil
                page.mediaStreams[key] = stream
                committed = true
                return true
            }
            if replacing, page.mediaLoads[key] == stamp {
                if !ok, committed {page.mediaStreams[key] = previous;page.completedMedia[key] = complete}
                if ok, !committed {page.mediaStreams[key] = nil;page.completedMedia[key] = nil}
            }
            var result: [String: Any] = ["errMsg": ok ? "\(event):ok" : "\(event):fail unavailable source or operation"]
            if ok, event.hasPrefix("insert") {
                result["containerId"] = params["videoPlayerId"] ?? params["livePlayerId"] ?? params["viewId"]
            }
            reply(Self.jsonString(result))
        case "faceProcessInit","faceDetect","faceProcessStop","initFaceDetect","stopFaceDetect":
            reply(await faceGeometry(event,params:params,webviewId:webviewId))
        case "insertCamera", "updateCamera", "removeCamera", "operateCamera",
             "insertXWebCamera", "updateXWebCamera", "removeXWebCamera":
            #if os(iOS)
            reply(await cameraEvent(event, params: params, webviewId: webviewId))
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail camera unavailable"]))
            #endif
        case "insertLivePusher", "updateLivePusher", "removeLivePusher", "operateLivePusher",
             "insertXWebLivePusher", "updateXWebLivePusher", "removeXWebLivePusher", "operateXWebLivePusher":
            #if os(iOS)
            reply(await pusherEvent(event, params: params, webviewId: webviewId))
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail capture service unavailable"]))
            #endif

        // Sensors, Biometrics (SOTER), BLE, Contacts, Calendar & Sockets
        case "enableAccelerometer", "enableCompass", "enableGyroscope", "enableDeviceMotionChange",
             "enableDeviceMotionChangeListening":
            let enable = params["enable"] as? Bool ?? true
            let interval = (params["interval"] as? NSNumber)?.stringValue ?? params["interval"] as? String ?? "normal"
            guard let hardwareBridge else { reply(Self.jsonString(["errMsg":"\(event):fail unavailable"])); return }
            var result: [String:Any]
            switch event {
            case "enableAccelerometer": result = hardwareBridge.setAccelerometer(enable: enable, interval: interval)
            case "enableCompass": result = hardwareBridge.setCompass(enable: enable)
            case "enableGyroscope": result = hardwareBridge.setGyroscope(enable: enable, interval: interval)
            default:
                result = hardwareBridge.setDeviceMotion(enable: enable, interval: interval)
                if let msg = result["errMsg"] as? String {
                    result["errMsg"] = msg.replacingOccurrences(of: "enableDeviceMotionChange:", with: "\(event):")
                }
            }
            reply(Self.jsonString(result))
        case "checkIsSupportSoterAuthentication":
            let modes = hardwareBridge?.supportSoterModes() ?? []
            reply(Self.jsonString(["errMsg": "checkIsSupportSoterAuthentication:ok", "supportMode": modes]))
        case "checkIsSoterEnrolledInDevice":
            let mode = params["checkAuthMode"] as? String ?? ""
            let enrolled = (hardwareBridge?.supportSoterModes() ?? []).contains(mode)
            reply(Self.jsonString(["errMsg": "checkIsSoterEnrolledInDevice:ok", "isEnrolled": enrolled]))
        case "startSoterAuthentication":
            let challenge = params["challenge"] as? String ?? ""
            let authContent = params["authContent"] as? String ?? ""
            let out = await hardwareBridge?.startSoterAuth(challenge: challenge, authContent: authContent) ?? ["errMsg": "startSoterAuthentication:fail unsupported"]
            reply(Self.jsonString(out))
        case "openBluetoothAdapter":
            reply(Self.jsonString(await hardwareBridge?.openBluetoothAdapter() ?? ["errMsg": "openBluetoothAdapter:fail unavailable"]))
            refreshWindowMetrics()
        case "createBLEPeripheralServer","closeBLEPeripheralServer","addBLEPeripheralService","removeBLEPeripheralService",
             "startBLEPeripheralAdvertising","stopBLEPeripheralAdvertising","writeBLEPeripheralCharacteristicValue":
            reply(Self.jsonString(await peripheralCommand(event,params:params,webviewId:webviewId)))
        case "closeBluetoothAdapter":
            for page in allLivePages { page.closePeripheral() }
            reply(Self.jsonString(hardwareBridge?.closeBluetoothAdapter() ?? ["errMsg": "closeBluetoothAdapter:fail unavailable"]))
        case "getBluetoothAdapterState":
            reply(Self.jsonString(hardwareBridge?.getBluetoothAdapterState() ?? ["errMsg": "getBluetoothAdapterState:fail unavailable", "errCode": 10000]))
        case "startBluetoothDevicesDiscovery":
            reply(Self.jsonString(hardwareBridge?.startBluetoothDevicesDiscovery(params) ?? ["errMsg": "startBluetoothDevicesDiscovery:fail unavailable"]))
        case "stopBluetoothDevicesDiscovery":
            reply(Self.jsonString(hardwareBridge?.stopBluetoothDevicesDiscovery() ?? ["errMsg": "stopBluetoothDevicesDiscovery:fail unavailable"]))
        case "getBluetoothDevices":
            reply(Self.jsonString(hardwareBridge?.getBluetoothDevices() ?? ["errMsg": "getBluetoothDevices:fail unavailable"]))
        case "closeBLEConnection", "getConnectedBluetoothDevices", "createBLEConnection", "getBLEDeviceServices",
             "getBLEDeviceCharacteristics", "notifyBLECharacteristicValueChange", "notifyBLECharacteristicValueChanged",
             "readBLECharacteristicValue", "writeBLECharacteristicValue", "getBLEDeviceRSSI", "getBLEMTU":
            guard let hardwareBridge, let owner = currentPage, !enteredBackground,
                  webviewId == 0 || owner.webviewId == webviewId else {
                reply(Self.jsonString(MiniProgramBluetooth.failure(event, "inactive page", 10006)))
                return
            }
            let result = await hardwareBridge.performBLE(event, params: params) { [weak self, weak owner] title, detail in
                guard let self, let owner, self.currentPage === owner, !self.enteredBackground,
                      !self.isTornDown, !self.preparingHostPrompt, self.permissions.canPrompt else { return false }
                self.preparingHostPrompt = true
                defer { self.preparingHostPrompt = false }
                let accepted = await self.permissions.ask(title: title,
                    message: "「\(self.session.launchInfo.displayTitle)」\n" + detail, allow: "确认", deny: "取消")
                return accepted && !self.enteredBackground && !self.isTornDown &&
                    self.currentPage === owner && self.state.localScopeOverrides["scope.bluetooth"] == true
            }
            reply(Self.jsonString(result))
        case "addPhoneContact", "addPhoneCalendar":
            guard !preparingHostPrompt, let review = Self.deviceWriteReview(event, params: params) else {
                reply(Self.jsonString(["errMsg": "\(event):fail invalid parameters or busy"]))
                return
            }
            preparingHostPrompt = true
            defer { preparingHostPrompt = false }
            let contact = event == "addPhoneContact"
            guard await permissions.ask(title: contact ? "添加到通讯录" : "添加到系统日历",
                                        message: "「\(session.launchInfo.displayTitle)」请求添加以下内容：\n" + review,
                                        allow: "确认添加", deny: "取消"), !isTornDown else {
                reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                return
            }
            let result = contact ? await hardwareBridge?.addPhoneContact(params: params)
                                 : await hardwareBridge?.addPhoneCalendar(params: params)
            refreshWindowMetrics()
            reply(Self.jsonString(result ?? ["errMsg": "\(event):fail unavailable"]))
        case "createUDPSocket", "createTCPSocket":
            let udp = event == "createUDPSocket"
            let key = udp ? "socketId" : "id"
            guard let sid = hardwareBridge?.createSocket(isUDP: udp, requested: params[key] as? Int), sid != 0 else {
                reply(Self.jsonString(["errMsg": "\(event):fail invalid or exhausted socket id"]))
                return
            }
            var payload: [String: Any] = ["errMsg": "\(event):ok", "socketId": sid]
            payload[key] = sid
            reply(Self.jsonString(payload))
        case "operateUDPSocket", "sendUDPSocketMessage", "closeUDPSocket", "operateTCPSocket",
             "connectTCPSocket", "sendTCPSocketMessage", "closeTCPSocket", "closeTCP", "writeTCPSocket":
            let udp = event.contains("UDP")
            let id = (udp ? nil : params["id"] as? Int) ?? params["socketId"] as? Int ?? 0
            let op: String
            switch event {
            case "connectTCPSocket": op = "connect"
            case "sendTCPSocketMessage", "writeTCPSocket": op = "write"
            case "sendUDPSocketMessage": op = "send"
            case "closeUDPSocket", "closeTCPSocket", "closeTCP": op = "close"
            default: op = params["operationType"] as? String ?? ""
            }
            reply(Self.jsonString(hardwareBridge?.socket(event: event, udp: udp, id: id, operation: op, params: params)
                                    ?? ["errMsg": "\(event):fail unavailable"]))
        case "startLocalServiceDiscovery", "stopLocalServiceDiscovery", "operateLocalServicesScan":
            let action = event == "operateLocalServicesScan" ? params["action"] as? String :
                (event == "stopLocalServiceDiscovery" ? "stop" : "start")
            guard let hardwareBridge else { reply(Self.jsonString(["errMsg":"\(event):fail unavailable"]));return }
            if action == "stop" {
                _ = hardwareBridge.stopLocalServiceDiscovery()
                reply(Self.jsonString(["errMsg":"\(event):ok"]))
                return
            }
            guard action == "start", let type = params["serviceType"] as? String,
                  MiniProgramHardwareBridge.declaredService(type) else {
                reply(Self.jsonString(["errMsg":"\(event):fail invalid action or undeclared service"]))
                return
            }
            guard let page = currentPage, webviewId == 0 || webviewId == page.webviewId,
                  await permissions.ask(title:"查找局域网设备",message:"「\(session.launchInfo.displayTitle)」要搜索 \(type) 服务。"),
                  !isTornDown, !enteredBackground, currentPage === page else {
                reply(Self.jsonString(["errMsg":"\(event):fail auth deny"]))
                return
            }
            let result = hardwareBridge.startLocalServiceDiscovery(serviceType:type)
            let message = result["errMsg"] as? String ?? "startLocalServiceDiscovery:fail unavailable"
            reply(Self.jsonString(["errMsg":message.replacingOccurrences(of:"startLocalServiceDiscovery:",with:"\(event):")]))

        // WeChat Ecosystem Flows
        case "shareAppMessage", "shareAppMessageDirectly", "shareTimeline":
            guard permissions.canPrompt, !preparingHostPrompt, let page = currentPage,
                  webviewId == 0 || page.webviewId == webviewId,
                  let request = MiniProgramRuntimeState.MiniProgramShareRequest.make(
                    session: session, event: event, params: params, route: page.route, token: token
                  ) else {
                reply(Self.jsonString(["errMsg": "\(event):fail invalid or busy share"]))
                return
            }
            state.shareRequest = request
        case "getPrivacySetting", "requirePrivacyAuthorize", "openPrivacyContract", "private_openUrl":
            guard let guide = await permissions.privacyGuide(), !isTornDown, !enteredBackground else {
                reply(Self.jsonString(["errMsg":"\(event):fail verified privacy guide unavailable"]))
                return
            }
            if event == "getPrivacySetting" {
                reply(Self.jsonString(["errMsg":"getPrivacySetting:ok", "needAuthorization": !permissions.privacyAgreed,
                                       "privacyContractName":guide.title]))
                return
            }
            guard permissions.canPrompt else { reply(Self.jsonString(["errMsg":"\(event):fail busy"])); return }
            if event == "requirePrivacyAuthorize" {
                if permissions.privacyAgreed {
                    reply(#"{"errMsg":"requirePrivacyAuthorize:ok"}"#)
                } else {
                    state.privacyPrompt = .init(callbackId: token, appName: session.launchInfo.displayTitle,
                                                contractName: guide.title, url: guide.url, digest: guide.digest)
                }
                return
            }
            guard event == "openPrivacyContract" || params["url"] as? String == guide.url.absoluteString,
                  await permissions.ask(title: "查看隐私保护指引",
                      message: "将在浏览器中打开\(guide.title)（\(guide.url.host ?? "")）。打开不代表同意。",
                      allow: "查看", deny: "取消"), !isTornDown, !enteredBackground else {
                reply(Self.jsonString(["errMsg":"\(event):fail cancel or unverified URL"])); return
            }
            #if canImport(UIKit)
            let opened = await UIApplication.shared.open(guide.url)
            #elseif canImport(AppKit)
            let opened = NSWorkspace.shared.open(guide.url)
            #else
            let opened = false
            #endif
            reply(Self.jsonString(["errMsg":opened ? "\(event):ok" : "\(event):fail cannot open guide"]))
        case "openAddress", "chooseAddress":
            let owner = webviewId == 0 ? currentPage?.webviewId : webviewId
            guard let owner, let table = await MiniProgramRegions.load(), owner == currentPage?.webviewId,
                  !isTornDown, !enteredBackground, permissions.canPrompt else {
                reply(Self.jsonString(["errMsg": "\(event):fail inactive page or missing regions"]))
                return
            }
            state.addressPicker = .init(callbackId: token, hostWebviewId: owner, event: event, regions: table)
        case "chooseInvoiceTitle":
            guard let owner = currentPage?.webviewId, webviewId == 0 || webviewId == owner else {
                reply(Self.jsonString(["errMsg": "\(event):fail inactive page"]))
                return
            }
            state.invoicePicker = .init(callbackId: token, hostWebviewId: owner)
        case "openChannelsActivity", "openChannelsUserProfile", "openChannelsLive":
            guard let onOpenChannels, permissions.canPrompt else {
                reply(Self.jsonString(["errMsg": "\(event):fail channels unavailable"]))
                return
            }
            onOpenChannels(event, params)
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "openCustomerServiceChat":
            guard let url = MiniProgramHostPermissions.customerServiceURL(params) else {
                reply(#"{"errMsg":"openCustomerServiceChat:fail invalid customer service URL"}"#)
                return
            }
            #if canImport(UIKit)
            guard await permissions.ask(title: "打开微信客服",
                                        message: "「\(session.launchInfo.displayTitle)」请求打开 work.weixin.qq.com 的客服页面。不会自动发送消息或卡片。",
                                        allow: "打开", deny: "取消"), !isTornDown, !Task.isCancelled else {
                reply(#"{"errMsg":"openCustomerServiceChat:fail cancel"}"#)
                return
            }
            let opened = await UIApplication.shared.open(url)
            reply(Self.jsonString(["errMsg": opened ? "openCustomerServiceChat:ok" : "openCustomerServiceChat:fail cannot open"]))
            #else
            reply(#"{"errMsg":"openCustomerServiceChat:fail platform unavailable"}"#)
            #endif
        case "getWeRunData":
            reply(await permissions.weRun())

        case "requestPayment", "requestOrderPayment", "requestCommonPayment":
            guard permissions.canPrompt, !preparingHostPrompt else {
                reply(Self.jsonString(["errMsg": "\(event):fail busy"]))
                return
            }
            preparingHostPrompt = true
            defer { preparingHostPrompt = false }
            #if os(iOS)
            var prepObj: [String: Any] = ["apiName": event]
            if !rawParamsJSON.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                prepObj["args"] = rawParamsJSON
            } else {
                prepObj["args"] = params
            }
            let prepData = (try? JSONSerialization.data(withJSONObject: prepObj)) ?? Data("{}".utf8)
            let prepPayload = String(data: prepData, encoding: .utf8) ?? "{}"
            state.loadingHUDText = "正在拉起支付"
            let prep = await bridgeHandler(session.sessionId, "requestPaymentPrepare", prepPayload)
            state.loadingHUDText = nil
            guard !isTornDown, permissions.canPrompt, !Task.isCancelled else {
                reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                return
            }
            guard prep.ok,
                  let resData = prep.resultJSON.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: resData)) as? [String: Any],
                  let uuid = obj["uuid"] as? String, !uuid.isEmpty, uuid.utf8.count <= 512,
                  (obj["qrCodeBase64"] as? String)?.isEmpty == false || (obj["qrUrl"] as? String)?.isEmpty == false else {
                reply(Self.jsonString(["errMsg":"\(event):fail payment unavailable"]))
                return
            }
            state.paymentPrompt = MiniProgramRuntimeState.PaymentPromptState(
                callbackId: token,
                apiName: event,
                uuid: uuid,
                sessionId: session.sessionId,
                qrCodeBase64: (obj["qrCodeBase64"] as? String) ?? "",
                qrUrl: (obj["qrUrl"] as? String) ?? "",
                appName: session.metadata.nickname.isEmpty ? session.launchInfo.appId : session.metadata.nickname,
                appIconUrl: session.metadata.iconUrl
            )
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported (payment disabled on non-mobile platform)"]))
            #endif
        case "requestPaymentToBank", "requestVirtualPayment":
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported (payment disabled)"]))

        case "getAppContact":
            let keyPath = (params["keyPath"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if keyPath == "base.nickName" {
                reply(Self.jsonString([
                    "errMsg": "getAppContact:ok",
                    "base": ["nickName": session.metadata.nickname],
                    "data": session.metadata.nickname
                ]))
            } else if keyPath == "WxaAppInfo.RoundedSquareIconUrl" {
                reply(Self.jsonString([
                    "errMsg": "getAppContact:ok",
                    "base": ["iconUrl": session.metadata.iconUrl],
                    "data": session.metadata.iconUrl
                ]))
            } else if keyPath == "WxaAppInfo.Network.BizDomain" {
                reply(Self.jsonString(["errMsg": "getAppContact:ok", "data": session.metadata.bizDomains ?? []]))
            } else {
                reply(#"{"errMsg":"getAppContact:fail unsupported"}"#)
            }

        // Remaining methods are handled by the session-bound Rust bridge.
        default:
            let res = await bridgeHandler(session.sessionId, event, rawParamsJSON)
            reply(res.resultJSON)
        }
    }

    // MARK: - Helpers

    #if os(iOS)
    private func pusherEvent(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        typealias Options = MiniProgramLiveOptions
        func fail(_ reason: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(reason)"]) }
        func ok(_ fields: [String: Any] = [:]) -> String {
            Self.jsonString(fields.merging(["errMsg": "\(event):ok"]) { _, new in new })
        }
        guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId),
              let (key, _) = Options.component(event, params) else { return fail("invalid component") }
        let old = page.livePusherOptions
        let insert = event.hasPrefix("insert")
        guard insert ? old == nil : old?.key == key else { return fail("unknown or duplicate pusher") }
        let operating = event.hasPrefix("operate")
        let action = operating ? params["type"] as? String : nil
        if operating, !Options.supports(action ?? "") { return fail("unsupported operation") }
        // Stop/removal is always possible, including while consent is pending.
        if event.hasPrefix("remove") || action == "stop" || action == "stopPreview" {
            page.stopPusher(removing: event.hasPrefix("remove"))
            return ok()
        }
        func current() -> Bool {
            page === currentPage && !isTornDown && !enteredBackground && !Task.isCancelled &&
            UIApplication.shared.applicationState == .active && page.webView.window != nil &&
            state.embeddedWebView == nil && state.childLaunch == nil && state.embeddedChildLaunch == nil &&
            state.scanCodeContext == nil && page.camera == nil && page.cameraRequest == nil &&
            audioManager?.hasRecorder != true
        }
        guard current() else { return fail("inactive page or capture busy") }
        if let action, ["toggleTorch", "setZoom", "getMaxZoom", "snapshot", "snapshotView", "setMICVolume"].contains(action) {
            guard page.livePusherRequest == nil, let pusher = page.livePusher, pusher.visible,
                  state.localScopeOverrides["scope.camera"] == true else { return fail("preview unavailable") }
            if action == "getMaxZoom" { return ok(["maxZoom": pusher.maxZoom]) }
            if action == "setMICVolume" {
                guard page.livePusherMode == .broadcasting, old?.microphone == true,
                      state.localScopeOverrides["scope.record"] == true,
                      let gain = Options.microphoneLevel(params["volume"]),
                      await pusher.volume(gain), current(), page.livePusher === pusher else {
                    return fail("invalid gain or microphone unavailable")
                }
                return ok()
            }
            if action.hasPrefix("snapshot") {
                let snapshot = UUID()
                page.livePusherRequest = snapshot
                defer { if page.livePusherRequest == snapshot { page.livePusherRequest = nil } }
                guard await permissions.ask(title: "直播截图", message: "将当前镜头中的一帧交给此小程序？", owner: snapshot),
                      current(), page.livePusher === pusher,
                      let data = await pusher.snapshot(compressed: params["quality"] as? String == "compressed"),
                      current(), page.livePusher === pusher else { return fail("cancelled or no frame") }
                let file = fileSystem.makeTempPath(ext: "jpg")
                do {
                    try data.write(to: file.fileURL, options: .atomic)
                    return ok(["tempImagePath": file.wxPath, "tempFilePath": file.wxPath])
                } catch { return fail("cannot save frame") }
            }
            var zoom: CGFloat?
            if action == "setZoom" {
                guard let number = params["zoom"] as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
                      (1...pusher.maxZoom).contains(CGFloat(number.doubleValue)) else { return fail("invalid zoom") }
                zoom = CGFloat(number.doubleValue)
            }
            guard await pusher.control(zoom: zoom), current(), page.livePusher === pusher else {
                return fail("camera control unavailable")
            }
            return ok()
        }
        // An operate call can choose an action, never inject a new endpoint
        // or enable a previously muted microphone.
        var values = params
        if let old, operating {
            values = [old.xweb ? "viewId" : "livePusherId": old.identifier]
            if action == "switchCamera" { values["devicePosition"] = old.camera.device == "front" ? "back" : "front" }
        }
        guard let next = Options(event, values, previous: old),
              let mode = next.transition(from: old, mode: page.livePusherMode, operation: action) else {
            if !operating && !insert { page.stopPusher() }
            return fail("invalid pusher options or transition")
        }
        let fields: [String: Any] = insert ? ["containerId": next.identifier] : [:]
        if page.livePusherRequest != nil, mode != .paused && next.visible {
            // A layout notification can arrive before the user answers.
            // Do not publish under an earlier URL, camera or mic grant.
            if !operating, let old, next.preservesRequest(old) {
                if let pusher = page.livePusher, !pusher.update(next) {
                    page.stopPusher()
                    return fail("preview not visible")
                }
                page.livePusherOptions = next
                return ok(fields)
            }
            if !operating { page.stopPusher() }
            return fail("start pending")
        }
        if mode == .idle || mode == .paused {
            page.stopPusher()
            page.livePusherOptions = next
            page.livePusherMode = mode
            return ok(fields)
        }
        if let old, let pusher = page.livePusher, page.livePusherMode == mode, next.sameCapture(as: old, mode: mode) {
            guard pusher.update(next) else { page.stopPusher(); return fail("preview not visible") }
            page.livePusherOptions = next
            return ok(fields)
        }
        page.stopPusher()
        let ticket = UUID()
        page.livePusherRequest = ticket
        page.livePusherInserting = insert
        page.livePusherOptions = next
        var installed = false
        defer {
            if page.livePusherRequest == ticket {
                page.livePusherRequest = nil
                if !installed { page.stopPusher(removing: insert) }
                page.livePusherInserting = false
            }
        }
        func valid() -> Bool { current() && page.livePusherRequest == ticket }
        let publishing = mode == .broadcasting
        let target: MiniProgramPublishTarget?
        if publishing {
            guard let approved = MiniProgramPublishTarget(next.url, policy: MiniProgramNetworkPolicy(session.metadata))
            else { return fail("requires a registered RTMPS destination") }
            target = approved
            let device = next.camera.device == "front" ? "前置" : "后置"
            let sources = next.microphone ? "摄像头画面和麦克风声音" : "摄像头画面（不含声音）"
            let message = "接收端：\(approved.authority)\n小程序：\(session.launchInfo.appId.prefix(64))\n"
                + "本次将发送\(device)\(sources)。直播间观众可能看到或录制内容。前台短暂断网时仅对原接收端重连，最多两次。可点「停止直播」随时结束。"
            guard await permissions.ask(title: "允许本次直播？", message: message, allow: "开始直播", deny: "取消", owner: ticket),
                  valid() else { return fail("cancel") }
        } else { target = nil }
        guard await permissions.requireLocal("scope.camera", owner: ticket), valid() else { return fail("camera access denied") }
        if publishing && next.microphone {
            guard await permissions.requireLocal("scope.record", owner: ticket), valid() else { return fail("microphone access denied") }
        }
        guard valid(), state.localScopeOverrides["scope.camera"] == true,
              !publishing || !next.microphone || state.localScopeOverrides["scope.record"] == true else {
            return fail("authorization changed")
        }
        guard let accepted = page.livePusherOptions, accepted.preservesRequest(next) else {
            return fail("pusher configuration changed")
        }
        let pusher = MiniProgramLivePusher(options: accepted, publishing: publishing, canReconnect: { [weak self, weak page] in
            guard let self, let page, page === self.currentPage, !self.enteredBackground, !self.isTornDown,
                  self.state.localScopeOverrides["scope.camera"] == true,
                  !accepted.microphone || self.state.localScopeOverrides["scope.record"] == true,
                  self.state.embeddedWebView == nil, self.state.childLaunch == nil, self.state.embeddedChildLaunch == nil,
                  page.livePusherOptions?.preservesRequest(accepted) == true else { return false }
            return true
        }) { [weak self, weak page] name, info in
            guard let self, let page, self.currentPage === page, !self.isTornDown, !self.enteredBackground,
                  page.livePusherOptions?.key == key else { return }
            var payload = info
            payload[next.xweb ? "viewId" : "livePusherId"] = next.identifier
            let json = Self.jsonString(payload)
            page.subscribeHandler(event: name, paramsJSON: json)
            self.serviceRuntime?.subscribeHandler(event: name, paramsJSON: json, webviewId: page.webviewId)
        } interrupted: { [weak page] in
            guard let page, page.livePusherOptions?.key == key else { return }
            page.stopPusher(removing: insert && page.livePusherRequest == ticket)
        }
        page.livePusher = pusher
        guard await pusher.install(page.webView.scrollView, target: target), valid(), page.livePusher === pusher,
              pusher.visible else { return fail("capture or stream unavailable") }
        page.livePusherMode = mode
        installed = true
        return ok(fields)
    }

    private func cameraEvent(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        func fail(_ reason: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(reason)"]) }
        func success(_ extra: [String: Any] = [:]) -> String {
            Self.jsonString(extra.merging(["errMsg": "\(event):ok"]) { _, new in new })
        }
        guard let page = webviewId == 0 ? currentPage : findPage(webviewId: webviewId),
              let id = MiniProgramCameraOptions.key(params) else { return fail("invalid component") }
        let old = page.cameraOptions
        guard event.hasPrefix("insert") ? old == nil : old?.id == id else { return fail("unknown or duplicate camera") }
        if event == "operateCamera",params["type"] as? String == "closeFrameChange" {
            page.stopFrames()
            return success()
        }
        if event.hasPrefix("remove") {
            page.stopCamera(removing: true)
            return success()
        }
        func current() -> Bool {
            page === currentPage && !enteredBackground && !isTornDown && !Task.isCancelled &&
                state.embeddedWebView == nil && state.childLaunch == nil && state.embeddedChildLaunch == nil &&
                UIApplication.shared.applicationState == .active && page.webView.window != nil
        }
        guard current() else { return fail("inactive page") }
        guard page.livePusher == nil, page.livePusherRequest == nil else { return fail("capture busy") }
        if event == "operateCamera" {
            guard let camera = page.camera, camera.available, let action = params["type"] as? String,
                  camera.options.permits(action), state.localScopeOverrides["scope.camera"] == true else {
                return fail("camera unavailable or unsupported operation")
            }
            if action == "listenFrameChange" {
                guard !camera.busy, camera.frameVisible, page.frameRequest == nil, params["workerId"] == nil,
                    let size = camera.options.frameSize, let serviceRuntime
                else { return fail("frame listener unavailable") }
                let ticket = UUID()
                page.frameRequest = ticket
                let owner = page.webviewId
                func valid() -> Bool {
                    current() && page.camera === camera && camera.frameVisible && page.frameRequest == ticket
                        && state.localScopeOverrides["scope.camera"] == true && camera.options.frameSize == size
                }
                var installed = false
                defer { if !installed, page.frameRequest == ticket { page.stopFrames() } }
                guard
                    await permissions.ask(
                        title: "允许读取相机画面？",
                        message:
                            "「\(session.launchInfo.displayTitle)」将连续收到相机画面，可能处理或上传。仅限前台当前页面，最长 60 秒，不含声音。你可以随时点顶部提示停止。",
                        allow: "本次允许", deny: "取消", owner: ticket), valid()
                else { return fail("cancel") }
                let grant = MiniProgramCameraFrames(size: size, pageId: owner, runtime: serviceRuntime)
                guard await serviceRuntime.registerFrames(grant), valid() else {
                    grant.invalidate()
                    return fail("frame buffer unavailable")
                }
                state.framePage = owner
                let started = await camera.stream(
                    grant,
                    valid: { [weak self, weak page, weak camera] in
                        guard let self, let page, let camera else { return false }
                        return !self.isTornDown && !self.enteredBackground && self.currentPage === page
                            && page.camera === camera && self.state.localScopeOverrides["scope.camera"] == true
                            && page.frameRequest == ticket && self.state.framePage == owner
                            && self.state.activePageId == owner && self.state.embeddedWebView == nil
                            && self.state.childLaunch == nil && self.state.embeddedChildLaunch == nil
                            && self.permissions.canPrompt
                    },
                    stopped: { [weak self, weak page] in
                        if page?.frameRequest == ticket { page?.frameRequest = nil }
                        if self?.state.framePage == owner { self?.state.framePage = nil }
                    })
                guard started, valid() else {
                    grant.invalidate()
                    if state.framePage == owner { state.framePage = nil }
                    return fail("frame capture unavailable")
                }
                installed = true
                return success(["bufferId":grant.id,"width":size.width,"height":size.height])
            }
            if action == "takePhoto" || action == "startRecord" {
                let movie = action == "startRecord"
                guard !camera.busy, await permissions.ask(
                    title: movie ? "录制视频和声音" : "拍摄照片",
                    message: "将这次\(movie ? "录制的视频和声音" : "拍摄的照片")提供给「\(session.launchInfo.displayTitle)」？",
                    allow: movie ? "录制" : "拍摄", deny: "取消"
                ), current(), page.camera === camera else { return fail("cancel") }
                if movie {
                    guard await permissions.requireLocal("scope.record"), current(), page.camera === camera else {
                        return fail("microphone denied")
                    }
                }
            }
            guard let result = await camera.operate(action, params: params), current(), page.camera === camera else {
                return fail("capture interrupted or unavailable")
            }
            return success(result)
        }
        guard let next = MiniProgramCameraOptions(params, previous: old) else { return fail("invalid camera options") }
        if next.hidden {
            page.stopCamera()
            page.cameraOptions = next
            return success(["containerId": next.identifier])
        }
        guard page.cameraRequest == nil else { return fail("camera busy") }
        if let camera = page.camera, camera.available, camera.options.device == next.device,
           camera.options.scan == next.scan {
            guard await camera.update(next), page.camera === camera, current() else { return fail("update interrupted") }
            page.cameraOptions = next
            return success()
        }
        page.stopCamera()
        let ticket = UUID()
        // Keep the component addressable while iOS is asking for permission.
        // A matching remove/hide during the await must cancel the installation.
        page.cameraOptions = next
        page.cameraRequest = ticket
        var installed = false
        defer {
            if page.cameraRequest == ticket {
                page.cameraRequest = nil
                if !installed { page.cameraOptions = old }
            }
        }
        let previouslyApproved = state.localScopeOverrides["scope.camera"] == true
        guard await permissions.requireLocal("scope.camera", owner: ticket), current(), page.cameraRequest == ticket else {
            return fail("camera access denied")
        }
        if next.scan && previouslyApproved {
            guard await permissions.ask(title: "扫码", message: "允许「\(session.launchInfo.displayTitle)」读取镜头内的条码和二维码？", owner: ticket),
                  current(), page.cameraRequest == ticket else { return fail("cancel") }
        }
        let camera = MiniProgramPageCamera(options: next, files: fileSystem) { [weak self, weak page] name, payload in
            guard let self, let page, !self.isTornDown, self.currentPage === page else { return }
            let json = Self.jsonString(payload)
            page.subscribeHandler(event: name, paramsJSON: json)
            self.serviceRuntime?.subscribeHandler(event: name, paramsJSON: json, webviewId: page.webviewId)
        }
        page.camera = camera
        guard await camera.install(page.webView.scrollView), current(), page.camera === camera,
              page.cameraRequest == ticket else {
            if page.camera === camera {
                page.stopCamera()
                page.cameraOptions = old
            }
            return fail("camera not visible or unavailable")
        }
        installed = true
        Task { @MainActor [weak camera] in camera?.initialized() }
        return success(["containerId": next.identifier])
    }
    #endif

    private func allocatePageInstance(isFirstPage: Bool) async -> MiniProgramPageViewInstance {
        if let spare = preloadedPage {
            preloadedPage = nil
            if spare.isPreloaded, spare.loadError == nil { return spare }
            spare.teardown()
        }
        let pageId = nextWebViewId
        nextWebViewId += 1
        let page = MiniProgramPageViewInstance(
            webviewId: pageId,
            sessionId: session.sessionId,
            appId: session.launchInfo.appId,
            accountUsername: session.launchInfo.storageAccount,
            assetLoader: assetLoader,
            fileSystem: fileSystem,
            networkManager: networkManager,
            onViewInvoke: { [weak self] wvId, event, paramsJSON, cbId in
                Task { @MainActor [weak self] in
                    self?.handleViewInvoke(webviewId: wvId, event: event, paramsJSON: paramsJSON, callbackId: cbId)
                }
            },
            onViewPublish: { [weak self] wvId, event, paramsJSON in
                Task { @MainActor [weak self] in
                    self?.routePublishFromView(webviewId: wvId, event: event, paramsJSON: paramsJSON)
                }
            }
        )
        #if os(iOS)
        page.capturePermissions = permissions
        page.onCaptureChanged = { [weak self, weak page] active in
            guard let self, let page, self.currentPage === page, !self.enteredBackground else { return }
            self.notifyServiceEvent(event: "onScreenRecordingStateChanged",
                                    paramsJSON: Self.jsonString(["state":active ? "on" : "off"]))
        }
        #endif
        page.onProcessFailure = { [weak self] id in
            guard let self, self.currentPage?.webviewId == id, !self.transitionPending else { return }
            if !self.navigateBack() { self.failLaunch("页面进程已停止，请重新加载。") }
        }
        let (vp, dpr) = currentViewportAndDPR()
        await page.preload(
            pageFrameHTML: pageFrameHTML,
            waWebviewJS: waWebviewJS,
            wxConfigDict: wxConfigDict,
            isFirstPage: isFirstPage,
            viewportSize: vp,
            pixelRatio: dpr
        )
        return page
    }

    private func warmPreloadPage() async {
        guard !isTornDown, !warmingPage, preloadedPage == nil else { return }
        warmingPage = true
        defer { warmingPage = false }
        let page = await allocatePageInstance(isFirstPage: false)
        if !isTornDown, page.isPreloaded, preloadedPage == nil { preloadedPage = page }
        else { page.teardown() }
    }

    private func findPage(webviewId: Int) -> MiniProgramPageViewInstance? {
        if stagingPage?.webviewId == webviewId { return stagingPage }
        return allLivePages.first { $0.webviewId == webviewId }
    }

    private func fetchPageScriptPlan(route: String) async throws -> (subpackageRoot: String, scripts: [String], renderer: MiniProgramWebRenderer) {
        guard !route.isEmpty else { throw HostLoadError("小程序入口路径为空") }
        let encoded = Self.urlEncode(route)
        guard let payload = try await assetLoader(session.sessionId, "/__dual__/page_scripts.json?path=\(encoded)"),
              let data = Data(base64Encoded: payload.bodyBase64),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              (obj["route"] as? String ?? route) == route,
              let scripts = obj["scripts"] as? [String] else {
            throw HostLoadError("无法读取页面脚本清单：\(route.prefix(120))")
        }
        let sp = obj["subpackageRoot"] as? String ?? ""
        let renderer = MiniProgramWebRenderer(route: route, root: sp, requested: obj["requestedRenderer"] as? String,
                                              config: wxConfigDict, policy: MiniProgramNetworkPolicy(session.metadata))
        guard renderer.valid, scripts.count <= 2048 else { throw HostLoadError("页面路径或资源清单无效") }
        if scripts.isEmpty && !renderer.skyline {
            throw HostLoadError("页面没有可用的视图脚本：\(route.prefix(120))")
        }
        if renderer.skyline { appendDiagnostic(kind: "info", message: "Skyline 页面使用 WebView 兼容渲染") }
        return (sp, scripts, renderer)
    }

    private var subpackages: [[String: Any]] {
        (wxConfigDict["subPackages"] as? [[String: Any]]) ?? (wxConfigDict["subpackages"] as? [[String: Any]]) ?? []
    }

    private func resolveSubPackageModuleName(_ rawMod: String) -> String {
        let trimmed = rawMod.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty || trimmed == "__APP__" || trimmed == "__COMMON__" {
            return "__APP__"
        }
        let clean = trimmed.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let subPackages = (wxConfigDict["subPackages"] as? [[String: Any]]) ?? (wxConfigDict["subpackages"] as? [[String: Any]]) ?? []
        for sp in subPackages {
            let spName = (sp["name"] as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            if let spName, !spName.isEmpty, spName == clean, let spRoot = sp["root"] as? String {
                let normRoot = spRoot.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                if !normRoot.isEmpty {
                    return "/\(normRoot)/"
                }
            }
        }
        return "/\(clean)/"
    }

    private func applySubPackageBridgeResult(
        _ resultJSON: String,
        fallbackModuleName: String
    ) -> (moduleName: String, separatedPlugins: [[String: Any]]) {
        guard let data = resultJSON.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return (fallbackModuleName, [])
        }
        let mod = (obj["moduleName"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? fallbackModuleName
        if let pageConfigs = obj["pageConfigs"] as? [String: Any], !pageConfigs.isEmpty {
            var existingPages = wxConfigDict["page"] as? [String: Any] ?? [:]
            for (k, v) in pageConfigs {
                existingPages[k] = v
            }
            wxConfigDict["page"] = existingPages
        }
        let sepPlugins = obj["separatedPlugins"] as? [[String: Any]] ?? []
        snapshot.updateDevice { $0.plugins.formUnion(sepPlugins.compactMap { $0["plugin_id"] as? String }) }
        return (mod, sepPlugins)
    }

    private func loadModule(_ module: String) async -> Bool {
        guard await deliverModule(module), !isTornDown, !Task.isCancelled else { return false }
        let root = module.trimmingCharacters(in:CharacterSet(charactersIn:"/"))
        if serviceEntries.contains(root) { return true }
        let lazy = moduleUsesLazyScripts[module] ?? (wxConfigDict["isLazyLoad"] as? Bool == true)
        // subscribeHandler has been enqueued. This queue barrier observes an
        // exception even if the SDK swallows it and resolves its own Promise.
        guard let serviceRuntime else { return false }
        for _ in 0..<20 {
            if let installed = await serviceRuntime.packageState(root:root,lazy:lazy) {
                if installed { serviceEntries.insert(root) }
                return installed && !isTornDown
            }
            guard !isTornDown, !Task.isCancelled else { return false }
            try? await Task.sleep(for:.milliseconds(50))
        }
        return false
    }

    private func deliverModule(_ module: String) async -> Bool {
        guard !isTornDown else { return false }
        if deliveredSubPackages.contains(module) { return true }
        guard subpackages.contains(where: { item in
            guard let root = item["root"] as? String else { return false }
            return "/" + root.trimmingCharacters(in:CharacterSet(charactersIn:"/")) + "/" == module
        }) else { return false }
        if let task = inFlightSubPackages[module] { return await task.value }
        let task = Task { @MainActor [weak self] in
            guard let self, !self.isTornDown, !Task.isCancelled else { return false }
            var scripts:[String] = []
            var plugins:[[String:Any]] = []
            let launch = self.session.launchInfo
            if launch.localWxapkgBase64 != nil || launch.isBuiltInDemo {
                // Local packages are strictly offline. Only accept code already in
                // this session's declared root, without contacting the RPC bridge.
                for name in ["app-service.js","common.app.js","appservice.app.js"] {
                    let path = module + name
                    if let text = await self.loadAssetText(path:path), !text.isEmpty { scripts.append(path) }
                }
                guard scripts.contains(module+"app-service.js") ||
                        (scripts.contains(module+"common.app.js") && scripts.contains(module+"appservice.app.js")) else { return false }
            } else {
                let res = await self.bridgeHandler(self.session.sessionId,"loadSubPackage",Self.jsonString(["moduleName":module]))
                guard !self.isTornDown, !Task.isCancelled, res.ok, let obj = MiniProgramHostPermissions.object(res.resultJSON),
                      obj["moduleName"] as? String == module, obj["errMsg"] as? String == "loadSubPackage:ok" else { return false }
                scripts = (obj["serviceScripts"] as? [String] ?? []).map { $0.hasPrefix("./") ? String($0.dropFirst()) : $0 }
                plugins = self.applySubPackageBridgeResult(res.resultJSON,fallbackModuleName:module).separatedPlugins
            }
            guard !self.isTornDown, !Task.isCancelled else { return false }
            let lazy = scripts.contains(module+"app-service.js") ? false :
                (scripts.contains(module+"appservice.app.js") || self.wxConfigDict["isLazyLoad"] as? Bool == true)
            self.moduleUsesLazyScripts[module] = lazy
            self.deliveredSubPackages.insert(module)
            self.snapshot.markSubPackageLoaded(module)
            self.notifyServiceEvent(event:"onSubPackageReady",paramsJSON:Self.jsonString([
                "moduleName":module, "separatedPlugins":plugins, "isLazyLoad":lazy
            ]))
            return true
        }
        inFlightSubPackages[module] = task
        let success = await task.value
        inFlightSubPackages.removeValue(forKey:module)
        return success
    }

    private func ensureSubpackageReadyIfNeeded(for route: String) async throws {
        let roots = subpackages.compactMap { ($0["root"] as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "/")) }
        guard let root = roots.filter({ !$0.isEmpty && (route == $0 || route.hasPrefix($0 + "/")) })
                .max(by: { $0.count < $1.count }) else { return }
        guard await loadModule("/\(root)/") else { throw HostLoadError("分包加载失败：\(root.prefix(120))") }
    }

    private func updateNavigationUIState(route: String, rawPath: String, depth: Int) {
        if let owner = state.backgroundLocationPage, owner != currentPage?.webviewId { stopBackgroundLocation(pageId:owner) }
        if let request = state.attachmentRequest, request.pageId != currentPage?.webviewId { cancelAttachmentChoice() }
        state.activePageId = currentPage?.webviewId
        state.menu = currentPage?.menu ?? .init()
        let globalWin = ((wxConfigDict["global"] as? [String: Any])?["window"] as? [String: Any])
            ?? (wxConfigDict["window"] as? [String: Any])
            ?? [:]
        let pageWin = pageWindowDict(for: route)
        let title = (pageWin["navigationBarTitleText"] as? String)
            ?? (globalWin["navigationBarTitleText"] as? String)
            ?? session.launchInfo.displayTitle
        let rawBgHex = (pageWin["navigationBarBackgroundColor"] as? String)
            ?? (globalWin["navigationBarBackgroundColor"] as? String)
            ?? "#ffffff"
        let bgHex = resolveThemeValue(rawBgHex) ?? rawBgHex
        let rawTextStyle = (pageWin["navigationBarTextStyle"] as? String)
            ?? (globalWin["navigationBarTextStyle"] as? String)
            ?? "black"
        let textStyle = (resolveThemeValue(rawTextStyle) ?? rawTextStyle).lowercased()
        let navStyle = ((pageWin["navigationStyle"] as? String)
            ?? (globalWin["navigationStyle"] as? String)
            ?? "default").lowercased()
        let pullRefresh = (pageWin["enablePullDownRefresh"] as? Bool)
            ?? (globalWin["enablePullDownRefresh"] as? Bool)
            ?? false
        let disableSwipe = (pageWin["disableSwipeBack"] as? Bool)
            ?? (globalWin["disableSwipeBack"] as? Bool)
            ?? false

        let isTab = isTabBarRoute(route)
        state.activeRoute = route
        state.pageDepth = max(1, depth)
        state.pageStackRevision &+= 1
        state.activeRouteIsTabBar = isTab
        if !title.isEmpty { state.navigationTitle = title }
        if let page = currentPage {
            func configured(_ key: String) -> String? {
                let raw = (pageWin[key] as? String) ?? (globalWin[key] as? String)
                return resolveThemeValue(raw) ?? raw
            }
            if page.appearance.background == nil { page.appearance.background = configured("backgroundColor") }
            if page.appearance.top == nil { page.appearance.top = configured("backgroundColorTop") }
            if page.appearance.bottom == nil { page.appearance.bottom = configured("backgroundColorBottom") }
            if page.appearance.light == nil { page.appearance.light = configured("backgroundTextStyle") == "light" }
            state.pageAppearance = page.appearance
        }
        state.navigationBackgroundHex = bgHex
        state.navigationTextLight = (textStyle == "white")
        state.navigationStyleCustom = (navStyle == "custom")
        state.pullDownRefreshEnabled = pullRefresh
        state.disableSwipeBack = disableSwipe
        state.showHomeButton = (depth == 1 && !isTab && route != normalizeRoute(session.appConfig.entryPagePath ?? ""))
        refreshWindowMetrics()
        if state.embeddedWebView?.route != route {
            state.embeddedWebView = nil
            state.embeddedWebViewInstance = nil
        }
        _ = rawPath
    }

    private func loadThemeConfig(from cfgObj: [String: Any]) async {
        let supportsDarkMode = (cfgObj["darkmode"] as? Bool) ?? false
        guard supportsDarkMode else {
            themeVariables = [:]
            return
        }
        let loc = ((cfgObj["themeLocation"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 } ?? "theme.json"
        let cleanLoc = loc.hasPrefix("/") ? loc : "/\(loc)"
        guard let text = await loadAssetText(path: cleanLoc),
              let data = text.data(using: .utf8),
              let raw = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            themeVariables = [:]
            return
        }
        var parsed: [String: [String: String]] = [:]
        for mode in ["light", "dark"] {
            if let dict = raw[mode] as? [String: Any] {
                var map: [String: String] = [:]
                for (k, v) in dict {
                    if let s = v as? String { map[k] = s }
                }
                parsed[mode] = map
            }
        }
        themeVariables = parsed
        applyThemeTabBarDefaults()
    }

    private func resolveThemeValue(_ raw: String?) -> String? {
        guard let raw, !raw.isEmpty else { return raw }
        guard raw.hasPrefix("@") else { return raw }
        let key = String(raw.dropFirst())
        let theme = snapshot.readMetrics().theme
        return themeVariables[theme]?[key] ?? themeVariables["light"]?[key] ?? raw
    }

    private func applyThemeTabBarDefaults() {
        guard !themeVariables.isEmpty, let tb = session.appConfig.tabBar else { return }
        let c = resolveThemeValue(tb.color)
        let sc = resolveThemeValue(tb.selectedColor)
        let bg = resolveThemeValue(tb.backgroundColor)
        let rawBorder = (wxConfigDict["tabBar"] as? [String: Any])?["borderStyle"] as? String
        let bs = resolveThemeValue(rawBorder)
        if c != tb.color || sc != tb.selectedColor || bg != tb.backgroundColor || bs != rawBorder {
            state.tabBarStyleOverride = .init(color: c, selectedColor: sc, backgroundColor: bg, borderStyle: bs)
        }
    }

    private func triggerPreloadRuleIfNeeded(for route: String) async {
        guard let rules = wxConfigDict["preloadRule"] as? [String: Any] else { return }
        let rule = (rules[route] as? [String: Any]) ?? (rules["\(route).html"] as? [String: Any])
        guard let packages = rule?["packages"] as? [String], !packages.isEmpty else { return }
        let network = rule?["network"] as? String ?? "wifi"
        for rawMod in packages {
            let device = snapshot.deviceState()
            guard !isTornDown, !Task.isCancelled, !enteredBackground, currentPage?.route == route,
                  device.connected == true, device.network != "none",
                  network == "all" || (network == "wifi" && device.network == "wifi") else { return }
            let module = resolveSubPackageModuleName(rawMod)
            if !(await loadModule(module)) { appendDiagnostic(kind: "warn", message: "预加载分包失败：\(module.prefix(120))") }
        }
    }

    static func deviceWriteReview(_ event: String, params: [String: Any]) -> String? {
        var lines = [String]()
        if event == "addPhoneContact" {
            for key in ["lastName", "middleName", "firstName", "organization", "title", "mobilePhoneNumber", "email"] {
                if let value = params[key] as? String, !value.isEmpty { lines.append(value) }
            }
        } else if event == "addPhoneCalendar" {
            guard let title = params["title"] as? String, !title.isEmpty,
                  let raw = params["startTime"] as? Double else { return nil }
            let start = raw > 1e12 ? raw / 1000 : raw
            let value = params["endTime"] as? Double ?? start + 3600
            let end = value > 1e12 ? value / 1000 : value
            guard start > 0, end > start, end < 253402300800 else { return nil }
            lines = [title, Date(timeIntervalSince1970: start).formatted() + " – " + Date(timeIntervalSince1970: end).formatted()]
            for key in ["location", "description"] {
                if let value = params[key] as? String, !value.isEmpty { lines.append(value) }
            }
        }
        guard !lines.isEmpty, lines.allSatisfy({ value in
            !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && value.count <= 512 &&
            !value.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl }
        }) else { return nil }
        return lines.joined(separator: "\n")
    }

    nonisolated static func unsupportedCapability(_ raw: String) -> Bool {
        let schema = raw.hasPrefix("wx.") ? String(raw.dropFirst(3)) : raw
        switch schema {
        case "scanCode.object.scanType.wxCode",
             "scanCode.success.scanType.WX_CODE", "scanCode.success.path": return true
        default: break
        }
        let root = String(schema.prefix(while: { $0 != "." }))
        switch root {
        case "CameraContext","CameraFrameListener","listenFrameChangeInWorker":
            if root == "listenFrameChangeInWorker" { return true }
            #if os(iOS)
            return false
            #else
            return root == "CameraFrameListener" || schema.contains("onCameraFrame")
            #endif
        case "live-pusher", "createLivePusherContext", "LivePusherContext":
            #if os(iOS)
            let parts = schema.split(separator: ".")
            if root == "LivePusherContext", parts.count > 1 {
                return !MiniProgramLiveOptions.supports(String(parts[1]))
            }
            if root == "live-pusher", parts.count > 1 {
                return !["url", "mode", "autopush", "muted", "enable-camera", "enable-mic", "orientation", "fps",
                         "min-bitrate", "max-bitrate", "device-position", "remote-mirror", "local-mirror",
                         "beauty", "whiteness", "bindaudiovolumenotify", "bindstatechange",
                         "bindnetstatus", "binderror"].contains(String(parts[1]))
            }
            return false
            #else
            return true
            #endif
        case "startLocationUpdateBackground": return !MiniProgramDeviceAccess.locationDeclared
        case "connectWifi", "getConnectedWifi", "startWifi", "onWifiConnected", "offWifiConnected":
            return !MiniProgramDeviceAccess.configured
        case "isSupportNFC","getNFCAdapter","startNFCDiscovery","NFCAdapter","Ndef":
            #if os(iOS)
            guard MiniProgramNDEFReader.available else { return true }
            let parts = schema.split(separator:".")
            if root == "NFCAdapter",parts.count > 1 {
                return !["startDiscovery","stopDiscovery","onDiscovered","offDiscovered","getNdef"].contains(parts[1])
            }
            if root == "Ndef",parts.count > 1 { return !["onNdefMessage","offNdefMessage"].contains(parts[1]) }
            return false
            #else
            return true
            #endif
        case "startSoterAuthentication", "getWifiList", "setWifiList",
             "requestVirtualPayment", "requestPaymentToBank", "startHCE", "sendHCEMessage", "stopHCE",
             "setVisualEffectOnCapture", "setBLEMTU":
            return true
        case "initFaceDetect","faceDetect","stopFaceDetect":
            #if canImport(Vision)
            return false
            #else
            return true
            #endif
        case "openSystemBluetoothSetting", "getHCEState", "captureScreen":
            return true
        #if !os(iOS)
        case "createBLEPeripheralServer", "BLEPeripheralServer","openAppAuthorizeSetting", "saveFileToDisk", "cropImage", "editImage", "shareFileMessage",
             "shareVideoMessage","shareImageMessage": return true
        #endif
        case "cloud", "Cloud": return MiniProgramPublicLibStore.shared.text(for:"WACloud.js") == nil
        case "ad", "ad-custom", "createRewardedVideoAd", "createInterstitialAd", "createBannerAd",
             "createCustomAd", "createGridAd", "createNativeAd":
            return MiniProgramPublicLibStore.shared.text(for:"WAAppAd.js") == nil
        default: return false
        }
    }

    static func requiredScope(_ event: String, params: [String: Any]) -> String? {
        switch event {
        case "getLocation", "chooseLocation": return "scope.userLocation"
        case "startLocationUpdate","enableLocationUpdate","enableLocationUpdateBackground","startLocationUpdateBackground":
            return params["enable"] as? Bool == false ? nil : "scope.userLocation"
        case "getFuzzyLocation": return "scope.userFuzzyLocation"
        // A mixed scanner must let the user choose an album image without
        // granting camera access. Camera consent is checked after that choice.
        case "scanCode": return MiniProgramScanRequest(params)?.cameraOnly == true ? "scope.camera" : nil
        case "chooseImage", "chooseMedia", "chooseMultiMedia", "chooseVideo":
            return params["sourceType"] as? [String] == ["camera"] ? "scope.camera" : nil
        case "saveImageToPhotosAlbum", "saveVideoToPhotosAlbum": return "scope.writePhotosAlbum"
        case "enableAccelerometer", "enableGyroscope", "enableCompass", "enableDeviceMotionChange", "enableDeviceMotionChangeListening":
            return params["enable"] as? Bool == false ? nil : "scope.deviceMotion"
        case "startRecord": return "scope.record"
        case "operateRecorder":
            let op = params["operationType"] as? String ?? params["operation"] as? String ?? "start"
            return ["stop", "pause"].contains(op) ? nil : "scope.record"
        case "createBLEPeripheralServer", "openBluetoothAdapter", "startBluetoothDevicesDiscovery", "getBluetoothDevices",
             "getConnectedBluetoothDevices", "createBLEConnection", "getBLEDeviceServices",
             "getBLEDeviceCharacteristics", "notifyBLECharacteristicValueChange", "notifyBLECharacteristicValueChanged",
             "readBLECharacteristicValue", "writeBLECharacteristicValue", "getBLEDeviceRSSI", "getBLEMTU":
            return "scope.bluetooth"
        default: return nil
        }
    }

    static func updateEvents(_ result: MiniProgramBridgeResult, running: UInt32) -> [[String: Any]] {
        guard result.ok, let payload = MiniProgramHostPermissions.object(result.resultJSON),
              let found = payload["hasUpdate"] as? Bool else { return [["state": "updateFailed"]] }
        if !found { return [["state": "noUpdate"]] }
        guard let number = payload["version"] as? NSNumber, number.int64Value > Int64(running),
              number.int64Value <= Int64(UInt32.max) else { return [["state": "updateFailed"]] }
        let version = number.uint32Value
        return ["updating", "updateReady"].map { ["state": $0, "appVersion": version, "customVersion": String(version)] }
    }

    private func checkForBackgroundUpdate() async {
        guard !isTornDown, !Task.isCancelled else { return }
        let result = await bridgeHandler(session.sessionId, "checkUpdate", "{}")
        guard !isTornDown, !Task.isCancelled else { return }
        for item in Self.updateEvents(result, running: session.launchInfo.version ?? session.metadata.appVersion) {
            updateReady = item["state"] as? String == "updateReady"
            serviceRuntime?.subscribeHandler(event: "onUpdateStatusChange", paramsJSON: Self.jsonString(item), webviewId: 0)
        }
    }

    private func pageWindowDict(for route: String) -> [String: Any] {
        let pages = wxConfigDict["page"] as? [String: Any] ?? [:]
        let entry = (pages["\(route).html"] as? [String: Any]) ?? (pages[route] as? [String: Any]) ?? [:]
        return (entry["window"] as? [String: Any]) ?? entry
    }

    private func isTabBarRoute(_ route: String) -> Bool {
        let norm = normalizeRoute(route)
        return session.appConfig.tabBar?.list.contains { normalizeRoute($0.pagePath) == norm } ?? false
    }

    private func formatAppRouteData(rawPath: String, openType: String, webviewId: Int, routeId: Any?) -> [String: Any] {
        let clean = normalizeRoute(rawPath)
        var query: [String: String] = [:]
        if let qIdx = rawPath.firstIndex(of: "?") {
            let qStr = String(rawPath[rawPath.index(after: qIdx)...])
            for pair in qStr.split(separator: "&") {
                let kv = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
                guard let first = kv.first, !first.isEmpty else { continue }
                let k = String(first).removingPercentEncoding ?? String(kv[0])
                let v = kv.count > 1 ? (String(kv[1]).removingPercentEncoding ?? String(kv[1])) : ""
                query[k] = v
            }
        }
        var out: [String: Any] = [
            "path": "\(clean).html",
            "rawPath": rawPath,
            "query": query,
            "openType": openType,
            "webviewId": webviewId,
            "notFound": false,
            "renderer": "webview",
            "page": pageWindowDict(for: clean)
        ]
        if let routeId { out["routeId"] = routeId }
        return out
    }

    private func normalizeRoute(_ raw: String) -> String {
        MiniProgramPolicy.normalizeRoute(raw)
    }

    private func loadAssetText(path: String) async -> String? {
        guard let payload = try? await assetLoader(session.sessionId, path),
              let data = Data(base64Encoded: payload.bodyBase64) else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    private nonisolated func readPackageTextBlocking(path: String) -> String? {
        if let data = Self.loadAssetDataBlocking(sessionId: session.sessionId, path: path, assetLoader: assetLoader) {
            return String(data: data, encoding: .utf8)
        }
        if let modName = snapshot.matchUnloadedSubPackage(for: path) {
            if Thread.isMainThread { return nil }
            let sem = DispatchSemaphore(value: 0)
            let success = MiniProgramBlockingValue<Bool>()
            Task { @MainActor [weak self] in
                success.set(await self?.deliverModule(modName) ?? false)
                sem.signal()
            }
            guard sem.wait(timeout: .now() + .seconds(15)) == .success else { return nil }
            if success.value == true {
                if let data = Self.loadAssetDataBlocking(sessionId: session.sessionId, path: path, assetLoader: assetLoader) {
                    return String(data: data, encoding: .utf8)
                }
            }
        }
        return nil
    }

    private nonisolated func readLibTextBlocking(name: String) -> String? {
        guard let name = MiniProgramPublicLibStore.normalizedName(name) else { return nil }
        if let cached = MiniProgramPublicLibStore.shared.text(for: name) {
            return cached
        }
        if MiniProgramPublicLibStore.capabilityLibraries.contains(name) { return Self.lazyLibShim(for:name) }
        if let data = Self.loadAssetDataBlocking(sessionId: session.sessionId, path: "/__publiclib__/\(name)", assetLoader: assetLoader),
           let text = String(data: data, encoding: .utf8), !text.isEmpty {
            return text
        }
        return Self.lazyLibShim(for: name)
    }

    nonisolated static func lazyLibShim(for name: String) -> String? {
        // Never claim a successful database read, rewarded ad, or payment if
        // the matching optional SDK is not present in the signed base library.
        switch name {
        case "WACloud.js":
            return #"""
            (function(g) {
                if (g.__cloudSDKMain__ && g.__cloudSDKMain__.getCloudAPI) return;
                function failed(method, options) {
                    var error = {errMsg:'cloud.'+method+':fail WACloud SDK unavailable'};
                    if (options && ['success','fail','complete'].some(function(key){return typeof options[key] === 'function';})) {
                        Promise.resolve().then(function(){
                            try { if (typeof options.fail === 'function') options.fail(error); }
                            finally { if (typeof options.complete === 'function') options.complete(error); }
                        });
                        return;
                    }
                    return Promise.reject(error);
                }
                function database() {
                    var chain = {};
                    ['collection','doc','where','limit','skip','orderBy','field','aggregate','match','group','sort'].forEach(function(key){
                        chain[key] = function(){ return chain; };
                    });
                    ['get','add','set','update','remove','count','end','runTransaction'].forEach(function(key){
                        chain[key] = function(o){return failed('database.'+key, o);};
                    });
                    return chain;
                }
                function Gateway() {
                    return {call:function(o){return failed('Gateway.call',o);},request:function(o){return failed('Gateway.request',o);}};
                }
                function cloud() {
                    var api = {inited:false, services:{Gateway:Gateway}, Cloud:cloud, database:database,
                        init:function(o){if(o && (o.fail || o.complete)) failed('init',o);},
                        CloudID:function(id){return {cloudID:id};}, CDN:function(url){return url;}};
                    ['callFunction','callContainer','uploadFile','downloadFile','getTempFileURL','deleteFile','connectContainer'].forEach(function(key){
                        api[key] = function(o){return failed(key,o);};
                    });
                    return api;
                }
                var sdk = {getCloudAPI:cloud, services:{Gateway:Gateway}, getRequestMiddleware:function(){return function(){};}};
                g.__cloudSDK__ = g.__cloudSDKMain__ = sdk;
            })(globalThis);
            """#
        case "WAAppAd.js":
            return #"""
            (function(g) {
                if (g.AD) return;
                function create() {
                    var listeners = new Set(), closed = false;
                    function fail() {
                        var err = {errMsg:'ad:fail WAAppAd SDK unavailable'};
                        if (!closed) listeners.forEach(function(fn){ try { fn(err); } catch (_) {} });
                        return Promise.reject(err);
                    }
                    return {load:fail, show:fail, hide:function(){},
                        onError:function(f){ if (typeof f === 'function') listeners.add(f); },
                        offError:function(f){ if(f)listeners.delete(f);else listeners.clear(); },
                        onLoad:function(){}, offLoad:function(){}, onClose:function(){}, offClose:function(){},
                        destroy:function(){closed=true;listeners.clear();}};
                }
                g.AD = {createRewardedVideoAd:create,createInterstitialAd:create,createCustomAd:create};
            })(globalThis);
            """#
        default: return nil
        }
    }

    private nonisolated static func loadAssetDataBlocking(
        sessionId: String,
        path: String,
        assetLoader: @escaping MiniProgramAssetLoader
    ) -> Data? {
        if Thread.isMainThread { return nil }
        let sem = DispatchSemaphore(value: 0)
        let result = MiniProgramBlockingValue<Data>()
        Task.detached(priority: .userInitiated) {
            if let payload = try? await assetLoader(sessionId, path),
               let data = Data(base64Encoded: payload.bodyBase64) {
                result.set(data)
            }
            sem.signal()
        }
        guard sem.wait(timeout: .now() + .seconds(8)) == .success else { return nil }
        return result.value
    }

    private nonisolated func buildSystemInfoDict(event: String) -> [String: Any] {
        let device = snapshot.deviceState()
        let m = snapshot.readMetrics()
        let w = Int(m.viewport.width.rounded())
        let h = Int(m.viewport.height.rounded())
        let safeTop = Int(m.safeTop.rounded())
        let safeBottom = Int(m.safeBottom.rounded())
        let safeLeft = Int(m.safeLeft.rounded())
        let safeRight = Int(m.safeRight.rounded())
        let navReserve = m.customNav ? safeTop : (safeTop + 44)
        let tabReserve = m.tabVisible ? (44 + safeBottom) : 0
        let winH = max(320, h - navReserve - tabReserve)
        let safeAreaBottom = max(safeTop + 100, h - safeBottom)
        #if os(iOS)
        let platformName = "ios"
        let sysName = "iOS \(m.sysVer)"
        let brandName = "iPhone"
        let modelName = m.model
        #else
        let platformName = "mac"
        let sysName = "macOS \(m.sysVer)"
        let brandName = "Apple"
        let modelName = "Mac"
        #endif
        return [
            "errMsg": "\(event):ok",
            "brand": brandName,
            "model": modelName,
            "pixelRatio": m.pixelRatio,
            "screenWidth": w,
            "screenHeight": h,
            "windowWidth": w,
            "windowHeight": winH,
            "statusBarHeight": safeTop,
            "language": "zh_CN",
            "version": "8.0.50",
            "system": sysName,
            "platform": platformName,
            "fontSizeSetting": 16,
            "SDKVersion": "3.17.5",
            "enableDebug": device.enableDebug,
            "host": ["env": "WeChat"],
            "albumAuthorized": m.albumAuth,
            "cameraAuthorized": m.camAuth,
            "locationAuthorized": m.locAuth,
            "microphoneAuthorized": m.micAuth,
            "notificationAuthorized": device.permissions["notification"] == "authorized",
            "bluetoothEnabled": device.bluetoothOn == true,
            "locationEnabled": device.locationOn == true,
            "wifiEnabled": device.wifiAvailable == true,
            "theme": m.theme,
            "safeArea": [
                "top": safeTop,
                "bottom": safeAreaBottom,
                "left": safeLeft,
                "right": max(safeLeft + 100, w - safeRight),
                "width": max(100, w - safeLeft - safeRight),
                "height": max(100, safeAreaBottom - safeTop)
            ]
        ]
    }

    private nonisolated func buildDeviceInfoDict(event: String) -> [String: Any] {
        let m = snapshot.readMetrics()
        #if os(iOS)
        let platformName = "ios"
        let sysName = "iOS \(m.sysVer)"
        let brandName = "iPhone"
        let modelName = m.model
        #else
        let platformName = "mac"
        let sysName = "macOS \(m.sysVer)"
        let brandName = "Apple"
        let modelName = "Mac"
        #endif
        return [
            "errMsg": "\(event):ok",
            "abi": MiniProgramDeviceState.architecture,
            "deviceAbi": MiniProgramDeviceState.architecture,
            "brand": brandName,
            "model": modelName,
            "system": sysName,
            "platform": platformName,
            "cpuType": "Apple",
            "memorySize": Int(ProcessInfo.processInfo.physicalMemory / 1_048_576)
        ]
    }

    private nonisolated func buildWindowInfoDict(event: String) -> [String: Any] {
        let m = snapshot.readMetrics()
        let w = Int(m.viewport.width.rounded())
        let h = Int(m.viewport.height.rounded())
        let safeTop = Int(m.safeTop.rounded())
        let safeBottom = Int(m.safeBottom.rounded())
        let safeLeft = Int(m.safeLeft.rounded())
        let safeRight = Int(m.safeRight.rounded())
        let navReserve = m.customNav ? safeTop : (safeTop + 44)
        let tabReserve = m.tabVisible ? (44 + safeBottom) : 0
        let winH = max(320, h - navReserve - tabReserve)
        let safeAreaBottom = max(safeTop + 100, h - safeBottom)
        return [
            "errMsg": "\(event):ok",
            "pixelRatio": m.pixelRatio,
            "screenWidth": w,
            "screenHeight": h,
            "windowWidth": w,
            "windowHeight": winH,
            "statusBarHeight": safeTop,
            "screenTop": 0,
            "safeArea": [
                "top": safeTop,
                "bottom": safeAreaBottom,
                "left": safeLeft,
                "right": max(safeLeft + 100, w - safeRight),
                "width": max(100, w - safeLeft - safeRight),
                "height": max(100, safeAreaBottom - safeTop)
            ]
        ]
    }

    private nonisolated func buildAppBaseInfoDict(event: String) -> [String: Any] {
        let device = snapshot.deviceState()
        let m = snapshot.readMetrics()
        return [
            "errMsg": "\(event):ok",
            "SDKVersion": "3.17.5",
            "enableDebug": device.enableDebug,
            "host": ["env": "WeChat"],
            "language": "zh_CN",
            "version": "8.0.50",
            "theme": m.theme,
            "fontSizeSetting": 16
        ]
    }

    private nonisolated func buildSystemSettingDict(event: String) -> [String: Any] {
        snapshot.deviceState().settings(event, viewport: snapshot.readMetrics().viewport)
    }

    private nonisolated func buildAppAuthorizeSettingDict(event: String) -> [String: Any] {
        snapshot.deviceState().authorization(event)
    }

    private func refreshWindowMetrics(overrideViewport: CGSize? = nil) {
        let (vp, dpr) = currentViewportAndDPR()
        let effectiveVP = overrideViewport ?? observedViewport ?? vp
        let isTabBarVisible = !state.tabBarHidden
            && state.activeRouteIsTabBar
            && session.appConfig.tabBar?.custom != true
            && !(session.appConfig.tabBar?.list.isEmpty ?? true)
        #if canImport(UIKit)
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let win = scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first
        let insets = win?.safeAreaInsets ?? UIEdgeInsets(top: 47, left: 0, bottom: 34, right: 0)
        let model = UIDevice.current.model
        let sysVer = UIDevice.current.systemVersion
        #if os(iOS)
        let status = MiniProgramDeviceState.status
        let camera = permissions.systemStatus("scope.camera")
        let microphone = permissions.systemStatus("scope.record")
        let location = locationBridge.authorizationBool()
        let album = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        snapshot.updateDevice {
            $0.permissions["camera"] = status(camera)
            $0.permissions["microphone"] = status(microphone)
            $0.permissions["location"] = status(location)
            $0.permissions["album"] = status(album == .notDetermined ? nil : album == .authorized || album == .limited)
            $0.permissions["phoneCalendar"] = status(MiniProgramDeviceState.calendarGrant())
            $0.permissions["bluetooth"] = status(MiniProgramDeviceState.bluetoothGrant())
            $0.reducedAccuracy = location == true ? locationBridge.reducedAccuracy : nil
            $0.bluetoothOn = hardwareBridge?.bluetoothPowered
        }
        #endif
        snapshot.setMetrics(
            viewport: effectiveVP,
            pixelRatio: dpr,
            safeTop: max(0, insets.top),
            safeBottom: insets.bottom,
            safeLeft: insets.left,
            safeRight: insets.right,
            customNav: state.navigationStyleCustom,
            tabVisible: isTabBarVisible,
            model: model,
            sysVer: sysVer
        )
        #else
        snapshot.setMetrics(
            viewport: effectiveVP,
            pixelRatio: dpr,
            safeTop: 0,
            safeBottom: 0,
            safeLeft: 0,
            safeRight: 0,
            customNav: state.navigationStyleCustom,
            tabVisible: isTabBarVisible
        )
        #endif
    }

    private func currentTheme(supportsDarkMode: Bool) -> String {
        guard supportsDarkMode else { return "light" }
        #if canImport(UIKit)
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let win = scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first
        return win?.traitCollection.userInterfaceStyle == .dark ? "dark" : "light"
        #else
        return "light"
        #endif
    }

    private func currentViewportAndDPR() -> (CGSize, Double) {
        #if canImport(UIKit)
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let win = scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first
        let bounds = win?.bounds.size ?? CGSize(width: 390, height: 844)
        let scale = Double(win?.screen.scale ?? UIScreen.main.scale)
        return (bounds, scale)
        #else
        return (CGSize(width: 390, height: 844), 2.0)
        #endif
    }

    func loadMediaData(_ source: String, limit: Int = 20 * 1024 * 1024) async -> Data? {
        guard !isTornDown, !source.isEmpty, source.utf8.count <= 8192, !Task.isCancelled else { return nil }
        let data: Data?
        if let url = URL(string: source), let scheme = url.scheme?.lowercased(), scheme != "wxfile" {
            guard scheme == "https" else { return nil }
            data = try? await networkManager?.downloadData(url)
        } else {
            data = await readAnyPathDataAsync(source,limit:limit)
        }
        guard !isTornDown, !Task.isCancelled, let data, !data.isEmpty, data.count <= limit else { return nil }
        return data
    }

    private func readAnyPathDataAsync(_ rawPath: String, limit: Int = 20 * 1024 * 1024) async -> Data? {
        if let res = fileSystem.resolve(rawPath) {
            switch res {
            case .local(let url, _):
                return await Task.detached(priority: .userInitiated) { () -> Data? in
                    guard let props = try? url.resourceValues(forKeys:[.isRegularFileKey,.fileSizeKey]),
                          props.isRegularFile == true, let size = props.fileSize, size <= limit,
                          let bytes = try? Data(contentsOf:url), bytes.count == size else { return nil }
                    return bytes
                }.value
            case .package(let pkgPath):
                if let payload = try? await assetLoader(session.sessionId, pkgPath),
                   let data = Data(base64Encoded: payload.bodyBase64), !data.isEmpty {
                    return data
                }
                if !rawPath.hasPrefix("/"), let route = currentPage?.route, !route.isEmpty {
                    let resolved = MiniProgramPolicy.resolveRouteURL(rawPath, relativeTo: route)
                    let relPkg = resolved.hasPrefix("/") ? resolved : "/\(resolved)"
                    if let payload = try? await assetLoader(session.sessionId, relPkg),
                       let data = Data(base64Encoded: payload.bodyBase64), !data.isEmpty {
                        return data
                    }
                }
            }
        }
        return nil
    }

    private func resolveImageInfo(src: String) async -> [String: Any] {
        let imgData = await loadMediaData(src)
        var outPath = src
        #if canImport(ImageIO)
        if let imgData,
           let source = CGImageSourceCreateWithData(imgData as CFData, nil),
           let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let width = props[kCGImagePropertyPixelWidth] as? Int,
           let height = props[kCGImagePropertyPixelHeight] as? Int {
            guard let mime = MiniProgramImageCodec.mime(imgData) else { return ["errMsg":"getImageInfo:fail invalid format"] }
            let imgType = String(mime.dropFirst("image/".count))

            let rawOrient = props[kCGImagePropertyOrientation] as? UInt32 ?? 1
            let orientStr: String = switch rawOrient {
            case 2: "up-mirrored"
            case 3: "down"
            case 4: "down-mirrored"
            case 5: "left-mirrored"
            case 6: "right"
            case 7: "right-mirrored"
            case 8: "left"
            default: "up"
            }

            if src.hasPrefix("http://") || src.hasPrefix("https://") {
                let (wxPath, fileURL) = fileSystem.makeTempPath(ext: imgType == "jpeg" ? "jpg" : imgType)
                guard (try? imgData.write(to: fileURL, options:.atomic)) != nil else {
                    return ["errMsg":"getImageInfo:fail cannot cache file"]
                }
                outPath = wxPath
            }
            return [
                "errMsg": "getImageInfo:ok",
                "width": width,
                "height": height,
                "path": outPath,
                "orientation": orientStr,
                "type": imgType
            ]
        }
        #endif
        return ["errMsg": "getImageInfo:fail image not found"]
    }

    private func appendDiagnostic(kind: String, message: String) {
        let trimmed = message.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        let entry = "[\(df.string(from: Date()))] [\(kind)] \(trimmed)"
        state.diagnosticLogs.append(entry)
        if state.diagnosticLogs.count > 40 {
            state.diagnosticLogs.removeFirst(state.diagnosticLogs.count - 40)
        }
    }

    private nonisolated static func jsonString(_ obj: Any) -> String {
        guard JSONSerialization.isValidJSONObject(obj),
              let data = try? JSONSerialization.data(withJSONObject: obj),
              let s = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return s
    }

    private nonisolated static func urlEncode(_ str: String) -> String {
        str.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? str
    }

    #if os(iOS)
    private func cancelMediaPanels() {
        if let (callback, waiter) = mediaChoice {
            mediaChoice = nil
            if state.actionSheet?.callbackId == callback { state.actionSheet = nil }
            waiter.resume(returning: nil)
        }
        mediaPicker?.cancel()
        systemSelection?.cancel()
        documentPanel?.cancel()
        cropPanel?.cancel()
    }

    private func cropImage(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        let editing = event == "editImage"
        func fail(_ reason: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(reason)"]) }
        guard let page = currentPage, webviewId == 0 || page.webviewId == webviewId,
            !preparingHostPrompt, cropPanel == nil, permissions.canPrompt,
            let crop = MiniProgramImageCrop(params)
        else { return fail("invalid input or busy") }
        func current() -> Bool { currentPage === page && !enteredBackground && !isTornDown && !Task.isCancelled }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        guard let bytes = await loadMediaData(crop.source), current(),
            let image = await Task.detached(
                priority: .userInitiated,
                operation: {
                    MiniProgramImageCrop.decode(bytes)
                }
            ).value, current(), let host = await MiniProgramMediaPicker.readyPresenter(for: page.webView),
            current(), permissions.canPrompt
        else { return fail("invalid image or unavailable") }
        let panel = MiniProgramCropPanel(image: image, crop: crop, editing: editing)
        cropPanel = panel
        permissions.presentingSystemPanel = true
        let rect = await panel.choose(from: host)
        permissions.presentingSystemPanel = false
        cropPanel = nil
        guard let rect, let selected = panel.output, current() else { return fail("cancel") }
        guard
            let data = await Task.detached(
                priority: .userInitiated,
                operation: {
                    crop.render(selected, visible: rect, free: editing)
                }
            ).value, current()
        else { return fail("invalid crop") }
        let path = fileSystem.makeTempPath(ext: "jpg")
        do {
            try data.write(to: path.fileURL, options: .withoutOverwriting)
            return Self.jsonString(["errMsg": "\(event):ok", "tempFilePath": path.wxPath])
        } catch { return fail("cannot save image") }
    }

    private func exportFile(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        func fail(_ reason: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(reason)"]) }
        let save = event == "saveFileToDisk"
        guard let page = currentPage, webviewId == 0 || page.webviewId == webviewId,
            !preparingHostPrompt, systemSelection == nil, permissions.canPrompt,
            let request = save
                ? MiniProgramDocumentExport(params, files: fileSystem)
                : MiniProgramDocumentExport.share(event, params: params, files: fileSystem)
        else { return fail("busy or invalid file") }
        func current() -> Bool { currentPage === page && !enteredBackground && !isTornDown && !Task.isCancelled }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        guard let file = await Task.detached(priority: .userInitiated, operation: { try? request.snapshot() }).value
        else { return fail("cannot read file") }
        defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
        if event == "shareVideoMessage" {
            let asset = AVURLAsset(url: file)
            guard let tracks = try? await asset.loadTracks(withMediaType: .video), !tracks.isEmpty,
                let duration = try? await asset.load(.duration), duration.isNumeric, duration.seconds > 0
            else {
                return fail("invalid video")
            }
        }
        let prompt =
            save
            ? "将「\(request.name)」的副本保存到你选择的位置？"
            : "「\(session.launchInfo.displayTitle)」想分享「\(request.name)」。请在系统分享面板选择应用和接收人。"
        guard current(),
            await permissions.ask(
                title: save ? "存储到文件" : "分享文件", message: prompt,
                allow: save ? "选择位置" : "选择分享方式", deny: "取消"),
            current(), let presenter = await MiniProgramMediaPicker.readyPresenter(for: page.webView),
            current(), permissions.canPrompt
        else { return fail("cancel") }
        let picker = MiniProgramSystemSelection()
        systemSelection = picker
        permissions.presentingSystemPanel = true
        defer { systemSelection = nil; permissions.presentingSystemPanel = false }
        let completed = save ? await picker.export(file, from: presenter) : await picker.share(file, from: presenter)
        guard completed, current() else { return fail("cancel") }
        return Self.jsonString(["errMsg": "\(event):ok"])
    }

    private func selectLocalData(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        func fail(_ message: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(message)"]) }
        let request = event == "chooseContact" ? nil : MiniProgramDocumentRequest(params)
        guard event == "chooseContact" || request != nil, let page = currentPage,
              webviewId == 0 || webviewId == page.webviewId, permissions.canPrompt, !preparingHostPrompt,
              systemSelection == nil else { return fail("busy or invalid request") }
        func current() -> Bool { currentPage === page && !enteredBackground && !isTornDown && !Task.isCancelled }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        let app = session.launchInfo.displayTitle
        if let request {
            let note = event == "chooseMessageFile" ? "请从「文件」选择已保存的聊天附件，不会读取聊天记录。" : ""
            guard await permissions.ask(title:"选择文件",
                message:"「\(app)」会收到你接下来选择的文件内容和名称，最多 \(request.count) 个。\(note)",
                allow:"选择文件",deny:"取消"), current() else { return fail("cancel") }
        }
        guard let presenter = await MiniProgramMediaPicker.readyPresenter(for:page.webView), current(),
              permissions.canPrompt else { return fail("no presenter") }
        let picker = MiniProgramSystemSelection()
        systemSelection = picker
        permissions.presentingSystemPanel = true
        let selection = await picker.choose(request,from:presenter)
        permissions.presentingSystemPanel = false
        systemSelection = nil
        guard current(), let selection else { return fail("cancel") }
        switch selection {
        case .contact(let contact):
            guard request == nil, await permissions.ask(title:"提供选中的电话号码",
                  message:"仅向「\(app)」提供：\n\(contact.name)\n\(contact.number)",allow:"确认提供",deny:"取消"),
                  current() else { return fail("cancel") }
            var payload = contact.values
            payload["errMsg"] = "\(event):ok"
            return Self.jsonString(payload)
        case .files(let urls):
            guard let request else { return fail("invalid selection") }
            do {
                let items = try await Task.detached(priority:.userInitiated) { try request.read(urls) }.value
                guard current() else { return fail("cancel") }
                let files = try request.publish(items,to:fileSystem)
                return Self.jsonString(["errMsg":"\(event):ok","tempFiles":files])
            } catch { return fail("invalid file, count or size") }
        }
    }

    /// A nil return transfers ownership of the callback to the visible scanner.
    private func beginScan(_ request: MiniProgramScanRequest, token: String, page: MiniProgramPageViewInstance) async -> String? {
        let cancelled = #"{"errMsg":"scanCode:fail cancel"}"#
        func current() -> Bool { !isTornDown && !enteredBackground && currentPage === page && !Task.isCancelled }
        guard current(), !preparingHostPrompt, permissions.canPrompt, mediaChoice == nil, mediaPicker == nil else {
            return #"{"errMsg":"scanCode:fail busy"}"#
        }
        preparingHostPrompt = true
        defer { preparingHostPrompt = false }
        let hasCamera = UIImagePickerController.isSourceTypeAvailable(.camera)
        var useCamera = request.cameraOnly
        if !request.cameraOnly && hasCamera {
            let key = "scan-\(UUID().uuidString)"
            let choice: Int? = await withCheckedContinuation { waiter in
                mediaChoice = (key, waiter)
                state.actionSheet = .init(callbackId: key, items: ["相机扫码", "从相册选择一张图片"],
                    alertText: "仅向小程序提供识别结果", itemColor: nil)
            }
            guard let choice, (0...1).contains(choice), current(), permissions.canPrompt else { return cancelled }
            useCamera = choice == 0
        }
        if useCamera {
            guard hasCamera else { return #"{"errMsg":"scanCode:fail camera unavailable"}"# }
            if !request.cameraOnly {
                guard await permissions.requireLocal("scope.camera") else { return #"{"errMsg":"scanCode:fail auth deny"}"# }
            }
            guard current(), permissions.canPrompt, permissions.systemStatus("scope.camera") == true,
                  state.localScopeOverrides["scope.camera"] == true else { return cancelled }
            state.scanCodeContext = .init(callbackId: token, onlyFromCamera: true,
                                          formats: request.formats, page: page.webviewId)
            return nil
        }
        guard !request.cameraOnly, let presenter = await MiniProgramMediaPicker.readyPresenter(for: page.webView),
              current(), permissions.canPrompt, mediaPicker == nil,
              let selection = MiniProgramMediaRequest("chooseImage", ["sourceType":["album"], "count":1]) else {
            return cancelled
        }
        // Use private staging: the selected photo must not be visible in the
        // mini program's temp directory, even during the asynchronous decode.
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("mp-scan-" + UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let picker = MiniProgramMediaPicker(request: selection, files: MiniProgramFileSystem(rootDirectory: root))
        mediaPicker = picker
        permissions.presentingSystemPanel = true
        defer {
            mediaPicker = nil
            permissions.presentingSystemPanel = false
        }
        guard let items = await picker.present(.album, from: presenter), items.count == 1, current() else { return cancelled }
        let file = items[0].path.fileURL
        let results = await Task.detached(priority: .userInitiated) {
            (try? Data(contentsOf: file, options: .mappedIfSafe)).flatMap(request.decode)
        }.value
        guard current() else { return cancelled }
        guard let hit = results?.first else { return #"{"errMsg":"scanCode:fail no matching code"}"# }
        var fields = hit.fields
        fields["errMsg"] = "scanCode:ok"
        return Self.jsonString(fields)
    }

    private func pickMedia(_ event: String, params: [String: Any], webviewId: Int) async -> String {
        func fail(_ message: String) -> String { Self.jsonString(["errMsg": "\(event):fail \(message)"]) }
        guard let request = MiniProgramMediaRequest(event, params), let page = currentPage,
              webviewId == 0 || webviewId == page.webviewId, mediaPicker == nil,
              mediaChoice == nil, permissions.canPrompt else { return fail("busy or invalid request") }
        let sources = request.sources.filter { $0 == .album || UIImagePickerController.isSourceTypeAvailable(.camera) }
        guard var source = sources.first else { return fail("camera unavailable") }
        if sources.count > 1 {
            let key = "picker-\(UUID().uuidString)"
            let selection: Int? = await withCheckedContinuation { waiter in
                mediaChoice = (key, waiter)
                state.actionSheet = .init(callbackId:key,items:sources.map(\.rawValue),alertText:"选择来源",itemColor:nil)
            }
            guard let selection, sources.indices.contains(selection), currentPage === page, permissions.canPrompt else { return fail("cancel") }
            source = sources[selection]
        }
        if source != .album {
            guard await permissions.requireLocal("scope.camera"), currentPage === page else { return fail("camera denied") }
            if source == .movie {
                guard await permissions.requireLocal("scope.record"), currentPage === page else { return fail("microphone denied") }
            }
        }
        guard let presenter = await MiniProgramMediaPicker.readyPresenter(for:page.webView),
              permissions.canPrompt, currentPage === page, mediaPicker == nil else { return fail("no presenter") }
        let picker = MiniProgramMediaPicker(request:request,files:fileSystem)
        mediaPicker = picker
        permissions.presentingSystemPanel = true
        defer {
            mediaPicker = nil
            permissions.presentingSystemPanel = false
        }
        guard let items = await picker.present(source,from:presenter) else { return fail("cancel") }
        guard !isTornDown, !Task.isCancelled, !enteredBackground, currentPage === page,
              source == .album || state.localScopeOverrides["scope.camera"] == true,
              source != .movie || state.localScopeOverrides["scope.record"] == true,
              let result = MiniProgramSelectedMedia.payload(items, request:request) else {
            items.forEach { $0.remove() }
            return fail("selection unavailable, invalid or too large")
        }
        return Self.jsonString(result)
    }
    #endif
}
#endif
