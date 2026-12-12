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
#if canImport(ImageIO)
import ImageIO
#endif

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
        var systemVersion: String = "18.0"
        var cameraAuthorized: Bool = true
        var microphoneAuthorized: Bool = true
        var albumAuthorized: Bool = true
        var locationAuthorized: Bool = true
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
                cameraAuthorized,
                microphoneAuthorized,
                albumAuthorized,
                locationAuthorized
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
            sysVer: String? = nil,
            camAuth: Bool? = nil,
            micAuth: Bool? = nil,
            albumAuth: Bool? = nil,
            locAuth: Bool? = nil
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
            if let camAuth { self.cameraAuthorized = camAuth }
            if let micAuth { self.microphoneAuthorized = micAuth }
            if let albumAuth { self.albumAuthorized = albumAuth }
            if let locAuth { self.locationAuthorized = locAuth }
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
    private let kvStore: MiniProgramKVStore
    private let globalKVStore: MiniProgramKVStore
    private let fileSystem: MiniProgramFileSystem
    private let snapshot = SharedSnapshot()
    #if canImport(CoreLocation)
    private let locationBridge = MiniProgramLocationBridge()
    #endif

    private var networkManager: MiniProgramNetworkManager?
    private var serviceRuntime: MiniProgramServiceRuntime?
    private var wxConfigDict: [String: Any] = [:]
    private var packageFileCache: [String: Data] = [:]
    private var loadedSubPackages: Set<String> = ["__APP__"]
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
    private var pendingRouteTail: Task<Void, Never>?
    private var pendingHTMLWebViewIdByPage: [Int: Int] = [:]
    private var themeVariables: [String: [String: String]] = [:]
    private var inFlightSubPackages: Set<String> = []
    #if canImport(AVFoundation)
    private var audioManager: MiniProgramAudioManager?
    #endif
    private let canvasManager = MiniProgramCanvasManager()
    private var workerManager: MiniProgramWorkerManager?
    private var hardwareBridge: MiniProgramHardwareBridge?

    public var onChildReturnExtraData: (@MainActor ([String: Any]) -> Void)?
    public var onOpenChannels: ((String, [String: Any]) -> Void)?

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
            accountUsername: session.launchInfo.accountUsername,
            appId: session.launchInfo.appId
        )
        self.kvStore = MiniProgramKVStore(rootDirectory: dataRoot, fileName: "kv_storage.json")
        let globalRoot = MiniProgramKVStore.defaultRootDirectory(
            accountUsername: session.launchInfo.accountUsername,
            appId: "__global__"
        )
        self.globalKVStore = MiniProgramKVStore(rootDirectory: globalRoot, fileName: "global_storage.json")

        let sid = session.sessionId
        let loader = assetLoader
        self.fileSystem = MiniProgramFileSystem(rootDirectory: dataRoot) { pkgPath in
            Self.loadAssetDataBlocking(sessionId: sid, path: pkgPath, assetLoader: loader)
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
            let w = Int(vp.width.rounded())
            let h = Int(vp.height.rounded())
            let statusH = 47
            #if os(iOS)
            cfgObj["platform"] = "ios"
            cfgObj["system"] = "iOS 18.0"
            cfgObj["brand"] = "iPhone"
            cfgObj["model"] = "iPhone"
            #else
            cfgObj["platform"] = "mac"
            cfgObj["system"] = "macOS 15.0"
            cfgObj["brand"] = "Apple"
            cfgObj["model"] = "Mac"
            #endif
            cfgObj["devicePixelRatio"] = dpr
            cfgObj["windowWidth"] = w
            cfgObj["windowHeight"] = max(320, h - statusH - 44)
            cfgObj["screenWidth"] = w
            cfgObj["screenHeight"] = h
            cfgObj["statusBarHeight"] = statusH
            cfgObj["theme"] = theme
            cfgObj["env"] = ["USER_DATA_PATH": "wxfile://usr"]

            let spList = (cfgObj["subPackages"] as? [[String: Any]]) ?? (cfgObj["subpackages"] as? [[String: Any]]) ?? []
            let spRoots = spList.compactMap { ($0["root"] as? String)?.trimmingCharacters(in: CharacterSet(charactersIn: "/")) }.filter { !$0.isEmpty }
            snapshot.setSubPackageRoots(spRoots)

            self.wxConfigDict = cfgObj
            let wxCfgJSON = Self.jsonString(cfgObj)
            await loadThemeConfig(from: cfgObj)
            refreshWindowMetrics()

            let sid = session.sessionId
            let loader = assetLoader
            let pkgDataSync: MiniProgramServiceRuntime.ReadPackageDataSync = { path in
                Self.loadAssetDataBlocking(sessionId: sid, path: path, assetLoader: loader)
            }
            let wm = MiniProgramWorkerManager(
                readPackageTextSync: { [weak self] path in
                    self?.readPackageTextBlocking(path: path)
                },
                readLibTextSync: { [weak self] name in
                    self?.readLibTextBlocking(name: name)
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
                    self?.serviceRuntime?.subscribeHandler(
                        event: ev,
                        paramsJSON: Self.jsonString(payload),
                        webviewId: 0
                    )
                }
            )
            #endif
            self.hardwareBridge = MiniProgramHardwareBridge { [weak self] ev, payload in
                self?.serviceRuntime?.subscribeHandler(
                    event: ev,
                    paramsJSON: Self.jsonString(payload),
                    webviewId: 0
                )
            }

            let netMgr = MiniProgramNetworkManager(
                fileSystem: fileSystem,
                appId: session.launchInfo.appId,
                appVersion: session.metadata.appVersion
            ) { [weak service] eventName, payload in
                let json = Self.jsonString(payload)
                service?.subscribeHandler(event: eventName, paramsJSON: json, webviewId: 0)
            }
            self.networkManager = netMgr
            snapshot.setNetworkManager(netMgr)
            snapshot.setServiceRuntime(service)

            await service.boot(
                wxConfigJSON: wxCfgJSON,
                serviceLibJS: serviceJS,
                subContextLibJS: subContextJS
            )
            guard !isTornDown else { return }

            let appLaunch = cfgObj["appLaunchInfo"] as? [String: Any] ?? [:]
            let rawLaunchPath = (appLaunch["path"] as? String) ?? session.appConfig.entryPagePath ?? "pages/index/index"
            let launchQuery = appLaunch["query"] as? [String: Any] ?? [:]
            var fullLaunchURL = normalizeRoute(rawLaunchPath)
            if !launchQuery.isEmpty {
                let qs = launchQuery.map { "\($0.key)=\(Self.urlEncode("\($0.value)"))" }.joined(separator: "&")
                if !qs.isEmpty { fullLaunchURL += "?\(qs)" }
            }

            let entryRoute = normalizeRoute(rawLaunchPath)
            let scriptPlan = await fetchPageScriptPlan(route: entryRoute)
            let page = await allocatePageInstance(isFirstPage: true)
            let normRoute = entryRoute
            let isTab = isTabBarRoute(normRoute)
            pageStack = [page]
            if isTab {
                tabBarPages[normRoute] = page
            }
            updateNavigationUIState(route: normRoute, rawPath: fullLaunchURL, depth: 1)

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
                loadedSubPackages.insert(scriptPlan.subpackageRoot)
                snapshot.markSubPackageLoaded(scriptPlan.subpackageRoot)
                service.subscribeHandler(
                    event: "onSubPackageReady",
                    paramsJSON: Self.jsonString([
                        "moduleName": scriptPlan.subpackageRoot,
                        "separatedPlugins": []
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

            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .seconds(4))
                guard let self, !self.isTornDown, !self.state.webContentReady else { return }
                self.state.webContentReady = true
                self.state.loading = false
            }

            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(1500))
                guard let self, !self.isTornDown else { return }
                await self.warmPreloadPage()
                await self.triggerPreloadRuleIfNeeded(for: normRoute)
                await self.checkForBackgroundUpdate()
            }
        } catch {
            state.errorMessage = error.localizedDescription
            state.loading = false
        }
    }

    public func teardown() {
        isTornDown = true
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
        pendingRouteTail = nil
        pendingHTMLWebViewIdByPage.removeAll()
        themeVariables.removeAll()
        inFlightSubPackages.removeAll()
        #if canImport(AVFoundation)
        audioManager?.teardown()
        audioManager = nil
        #endif
        canvasManager.teardown()
        workerManager?.teardown()
        workerManager = nil
        hardwareBridge?.teardown()
        hardwareBridge = nil
        state.nativeMaps.removeAll()
    }

    private func enqueueRouteTransition(_ operation: @escaping @MainActor () async -> Void) async {
        let previous = pendingRouteTail
        let current = Task { @MainActor in
            await previous?.value
            guard !self.isTornDown else { return }
            await operation()
        }
        pendingRouteTail = current
        await current.value
    }

    public func clearAllCaches() {
        kvStore.clearAll()
        fileSystem.clearAll()
    }

    // MARK: - Host-Driven Actions

    public func navigateBack(delta: Int = 1, routeId: Any? = nil) {
        guard pageStack.count > 1 else { return }
        let removeCount = min(max(1, delta), pageStack.count - 1)
        var popped: [MiniProgramPageViewInstance] = []
        for _ in 0..<removeCount {
            if let last = pageStack.popLast() {
                popped.append(last)
            }
        }
        guard let top = pageStack.last else { return }
        updateNavigationUIState(route: top.route, rawPath: top.rawPath, depth: pageStack.count)
        let routeJSON = Self.jsonString(formatAppRouteData(
            rawPath: top.rawPath,
            openType: "navigateBack",
            webviewId: top.webviewId,
            routeId: routeId
        ))
        serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: top.webviewId)
        serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: top.webviewId)

        let tabSet = Set(tabBarPages.values.map { ObjectIdentifier($0) })
        for p in popped where !tabSet.contains(ObjectIdentifier(p)) {
            p.teardown()
        }
    }

    public func switchTab(url: String, routeId: Any? = nil) async {
        await enqueueRouteTransition { [weak self] in
            guard let self else { return }
            let resolvedURL = MiniProgramPolicy.resolveRouteURL(url, relativeTo: self.currentPage?.route)
            let normRoute = self.normalizeRoute(resolvedURL)
            let page: MiniProgramPageViewInstance
            if let existing = self.tabBarPages[normRoute] {
                page = existing
            } else {
                await self.ensureSubpackageReadyIfNeeded(for: normRoute)
                let plan = await self.fetchPageScriptPlan(route: normRoute)
                let newPage = await self.allocatePageInstance(isFirstPage: false)
                self.tabBarPages[normRoute] = newPage
                await newPage.loadRoute(
                    route: normRoute,
                    rawPath: resolvedURL,
                    isTabBarPage: true,
                    pageWindowConfig: self.pageWindowDict(for: normRoute),
                    wxConfigDict: self.wxConfigDict,
                    isFirstPage: false,
                    scripts: plan.scripts,
                    fontFaceRecords: self.globalFontFaceRecords
                )
                page = newPage
            }
            let previousNonTabs = self.pageStack.filter { p in
                !self.tabBarPages.values.contains(where: { $0 === p })
            }
            self.pageStack = [page]
            self.updateNavigationUIState(route: normRoute, rawPath: resolvedURL, depth: 1)
            let routeJSON = Self.jsonString(self.formatAppRouteData(
                rawPath: resolvedURL,
                openType: "switchTab",
                webviewId: page.webviewId,
                routeId: routeId
            ))
            self.serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: page.webviewId)
            self.serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: page.webviewId)
            for p in previousNonTabs {
                p.teardown()
            }
        }
    }

    public func navigateTo(url: String, routeId: Any? = nil) async {
        await enqueueRouteTransition { [weak self] in
            guard let self else { return }
            let resolvedURL = MiniProgramPolicy.resolveRouteURL(url, relativeTo: self.currentPage?.route)
            let normRoute = self.normalizeRoute(resolvedURL)
            await self.ensureSubpackageReadyIfNeeded(for: normRoute)
            let plan = await self.fetchPageScriptPlan(route: normRoute)
            let page = await self.allocatePageInstance(isFirstPage: false)
            self.pageStack.append(page)
            self.updateNavigationUIState(route: normRoute, rawPath: resolvedURL, depth: self.pageStack.count)
            await page.loadRoute(
                route: normRoute,
                rawPath: resolvedURL,
                isTabBarPage: false,
                pageWindowConfig: self.pageWindowDict(for: normRoute),
                wxConfigDict: self.wxConfigDict,
                isFirstPage: false,
                scripts: plan.scripts,
                fontFaceRecords: self.globalFontFaceRecords
            )
            let routeJSON = Self.jsonString(self.formatAppRouteData(
                rawPath: resolvedURL,
                openType: "navigateTo",
                webviewId: page.webviewId,
                routeId: routeId
            ))
            self.serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: page.webviewId)
            self.serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: page.webviewId)
            Task { @MainActor [weak self] in
                await self?.warmPreloadPage()
                await self?.triggerPreloadRuleIfNeeded(for: normRoute)
            }
        }
    }

    public func redirectTo(url: String, routeId: Any? = nil) async {
        await enqueueRouteTransition { [weak self] in
            guard let self else { return }
            let resolvedURL = MiniProgramPolicy.resolveRouteURL(url, relativeTo: self.currentPage?.route)
            let normRoute = self.normalizeRoute(resolvedURL)
            await self.ensureSubpackageReadyIfNeeded(for: normRoute)
            let plan = await self.fetchPageScriptPlan(route: normRoute)
            let oldTop = self.pageStack.popLast()
            let page = await self.allocatePageInstance(isFirstPage: false)
            self.pageStack.append(page)
            self.updateNavigationUIState(route: normRoute, rawPath: resolvedURL, depth: self.pageStack.count)
            await page.loadRoute(
                route: normRoute,
                rawPath: resolvedURL,
                isTabBarPage: false,
                pageWindowConfig: self.pageWindowDict(for: normRoute),
                wxConfigDict: self.wxConfigDict,
                isFirstPage: false,
                scripts: plan.scripts,
                fontFaceRecords: self.globalFontFaceRecords
            )
            let routeJSON = Self.jsonString(self.formatAppRouteData(
                rawPath: resolvedURL,
                openType: "redirectTo",
                webviewId: page.webviewId,
                routeId: routeId
            ))
            self.serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: page.webviewId)
            self.serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: page.webviewId)
            if let oldTop, !self.tabBarPages.values.contains(where: { $0 === oldTop }) {
                oldTop.teardown()
            }
            Task { @MainActor [weak self] in
                await self?.warmPreloadPage()
                await self?.triggerPreloadRuleIfNeeded(for: normRoute)
            }
        }
    }

    public func reLaunch(url: String, routeId: Any? = nil) async {
        await enqueueRouteTransition { [weak self] in
            guard let self else { return }
            let resolvedURL = MiniProgramPolicy.resolveRouteURL(url, relativeTo: self.currentPage?.route)
            let normRoute = self.normalizeRoute(resolvedURL)
            await self.ensureSubpackageReadyIfNeeded(for: normRoute)
            let plan = await self.fetchPageScriptPlan(route: normRoute)
            let oldPages = self.allLivePages
            let isTab = self.isTabBarRoute(normRoute)
            let page = await self.allocatePageInstance(isFirstPage: false)
            self.tabBarPages.removeAll()
            self.pageStack = [page]
            if isTab { self.tabBarPages[normRoute] = page }
            self.updateNavigationUIState(route: normRoute, rawPath: resolvedURL, depth: 1)
            await page.loadRoute(
                route: normRoute,
                rawPath: resolvedURL,
                isTabBarPage: isTab,
                pageWindowConfig: self.pageWindowDict(for: normRoute),
                wxConfigDict: self.wxConfigDict,
                isFirstPage: false,
                scripts: plan.scripts,
                fontFaceRecords: self.globalFontFaceRecords
            )
            let routeJSON = Self.jsonString(self.formatAppRouteData(
                rawPath: resolvedURL,
                openType: "reLaunch",
                webviewId: page.webviewId,
                routeId: routeId
            ))
            self.serviceRuntime?.subscribeHandler(event: "onAppRoute", paramsJSON: routeJSON, webviewId: page.webviewId)
            self.serviceRuntime?.subscribeHandler(event: "onAppRouteDone", paramsJSON: routeJSON, webviewId: page.webviewId)
            for p in oldPages { p.teardown() }
            Task { @MainActor [weak self] in
                await self?.warmPreloadPage()
                await self?.triggerPreloadRuleIfNeeded(for: normRoute)
            }
        }
    }

    public func triggerPullDownRefresh() {
        guard let page = currentPage else { return }
        serviceRuntime?.subscribeHandler(event: "onPullDownRefresh", paramsJSON: "{}", webviewId: page.webviewId)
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

    public func updateWindowSize(_ size: CGSize) {
        guard size.width > 100, size.height > 100 else { return }
        let prev = snapshot.readMetrics().viewport
        refreshWindowMetrics(overrideViewport: size)
        let cur = snapshot.readMetrics().viewport
        if abs(prev.width - cur.width) >= 1 || abs(prev.height - cur.height) >= 1 {
            let payload = Self.jsonString([
                "size": [
                    "windowWidth": Int(cur.width.rounded()),
                    "windowHeight": Int(cur.height.rounded())
                ]
            ])
            serviceRuntime?.subscribeHandler(event: "onWindowResize", paramsJSON: payload, webviewId: 0)
            currentPage?.subscribeHandler(event: "onWindowResize", paramsJSON: payload)
        }
    }

    public func notifyServiceEvent(event: String, paramsJSON: String) {
        serviceRuntime?.subscribeHandler(
            event: event,
            paramsJSON: paramsJSON.isEmpty ? "{}" : paramsJSON,
            webviewId: 0
        )
    }

    public func notifyAppForeground() {
        let page = currentPage
        serviceRuntime?.subscribeHandler(
            event: "onAppEnterForeground",
            paramsJSON: Self.jsonString([
                "path": page?.route ?? "",
                "query": [:],
                "scene": session.launchInfo.scene
            ]),
            webviewId: 0
        )
    }

    public func notifyAppBackground() {
        serviceRuntime?.subscribeHandler(
            event: "onAppEnterBackground",
            paramsJSON: Self.jsonString(["mode": "hide"]),
            webviewId: 0
        )
    }

    public func triggerShareAppMessage() {
        guard let page = currentPage else { return }
        let title = state.navigationTitle.isEmpty ? session.launchInfo.displayTitle : state.navigationTitle
        serviceRuntime?.subscribeHandler(
            event: "onShareAppMessage",
            paramsJSON: Self.jsonString([
                "title": title,
                "desc": "",
                "path": page.rawPath,
                "mode": "common",
                "from": "menu"
            ]),
            webviewId: page.webviewId
        )
    }

    public func resolveModal(callbackId: String, confirm: Bool, content: String?) {
        var payload: [String: Any] = [
            "confirm": confirm,
            "cancel": !confirm,
            "errMsg": "showModal:ok"
        ]
        if let content { payload["content"] = content }
        replyCallbackToken(callbackId, json: Self.jsonString(payload))
    }

    public func notifyMapMarkerTap(mapId: String, markerId: String) {
        guard let page = currentPage else { return }
        let payload = Self.jsonString(["mapId": mapId, "markerId": markerId])
        page.subscribeHandler(event: "onMapMarkerClick", paramsJSON: payload)
        serviceRuntime?.subscribeHandler(event: "onMapMarkerClick", paramsJSON: payload, webviewId: page.webviewId)
    }

    public func resolvePrivacyPrompt(callbackId: String, agreed: Bool) {
        let key = "__privacy_agreed__"
        kvStore.set(storageId: 0, key: key, data: agreed ? "1" : "0", dataType: "String")
        if agreed {
            replyCallbackToken(callbackId, json: #"{"errMsg":"requirePrivacyAuthorize:ok"}"#)
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"requirePrivacyAuthorize:fail privacy permission is not authorized","errno":104}"#)
        }
    }

    public func resolveAddressPicker(callbackId: String, address: [String: String]?) {
        if let address {
            var payload: [String: Any] = address
            payload["errMsg"] = "chooseAddress:ok"
            replyCallbackToken(callbackId, json: Self.jsonString(payload))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"chooseAddress:fail cancel"}"#)
        }
    }

    public func resolveInvoicePicker(callbackId: String, invoice: [String: String]?) {
        if let invoice {
            var payload: [String: Any] = invoice
            payload["errMsg"] = "chooseInvoiceTitle:ok"
            replyCallbackToken(callbackId, json: Self.jsonString(payload))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"chooseInvoiceTitle:fail cancel"}"#)
        }
    }

    public func resolveShareRequest(callbackId: String, ok: Bool) {
        if ok {
            replyCallbackToken(callbackId, json: #"{"errMsg":"shareAppMessage:ok"}"#)
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"shareAppMessage:fail cancel"}"#)
        }
    }

    public func updateScopePermission(scope: String, granted: Bool) {
        let appId = session.launchInfo.appId
        Task { @MainActor [weak self] in
            guard let self else { return }
            _ = await self.bridgeHandler(
                self.session.sessionId,
                "authorizeConfirm",
                Self.jsonString(["appId": appId, "scope": scope, "allow": granted])
            )
        }
    }

    public func resolveActionSheet(callbackId: String, tapIndex: Int?) {
        if let tapIndex {
            replyCallbackToken(callbackId, json: Self.jsonString(["tapIndex": tapIndex, "errMsg": "showActionSheet:ok"]))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"showActionSheet:fail cancel"}"#)
        }
    }

    public func resolveScanCode(callbackId: String, result: MiniProgramScanResult?) {
        if let result {
            replyCallbackToken(callbackId, json: Self.jsonString([
                "result": result.result,
                "scanType": result.scanType,
                "charSet": "utf8",
                "errMsg": "scanCode:ok"
            ]))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"scanCode:fail cancel"}"#)
        }
    }

    public func resolveLocationPicker(callbackId: String, confirmed: MiniProgramRuntimeState.LocationPickerState?) {
        if let confirmed {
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

    public func resolvePicker(callbackId: String, value: Any?) {
        if let value {
            replyCallbackToken(callbackId, json: Self.jsonString(["value": value, "errMsg": "showPickerView:ok"]))
        } else {
            replyCallbackToken(callbackId, json: #"{"errMsg":"showPickerView:fail cancel"}"#)
        }
    }

    public func resolvePhoneAuth(callbackId: String, ok: Bool, resultJSON: String) {
        guard ok else {
            replyCallbackToken(callbackId, json: resultJSON)
            return
        }
        if let data = resultJSON.data(using: .utf8),
           var obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            let cloudId = (obj["cloud_id"] as? String) ?? (obj["cloudID"] as? String) ?? ""
            if !cloudId.isEmpty {
                obj["cloud_id"] = cloudId
                obj["cloudID"] = cloudId
            }
            let code = obj["code"] as? String ?? ""
            let encryptedData = obj["encryptedData"] as? String ?? ""
            let iv = obj["iv"] as? String ?? ""
            var needsDataString = true
            if let existingData = obj["data"] as? String,
               let parsed = (try? JSONSerialization.jsonObject(with: Data(existingData.utf8))) as? [String: Any],
               let existingCode = parsed["code"] as? String, !existingCode.isEmpty {
                needsDataString = false
            }
            if needsDataString && (!code.isEmpty || !encryptedData.isEmpty) {
                var inner: [String: Any] = [:]
                if !code.isEmpty { inner["code"] = code }
                if !encryptedData.isEmpty { inner["encryptedData"] = encryptedData }
                if !iv.isEmpty { inner["iv"] = iv }
                if !cloudId.isEmpty { inner["cloud_id"] = cloudId }
                obj["data"] = Self.jsonString(inner)
            }
            replyCallbackToken(callbackId, json: Self.jsonString(obj))
            return
        }
        replyCallbackToken(callbackId, json: resultJSON)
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
            targetPage.subscribeHandler(
                event: "onWebviewStartLoad",
                paramsJSON: Self.jsonString([
                    "htmlId": htmlId,
                    "src": src,
                    "isMainFrame": true
                ])
            )
        case "load":
            let payload = Self.jsonString([
                "htmlId": htmlId,
                "src": src,
                "httpCode": 200
            ])
            targetPage.subscribeHandler(event: "onWebviewFinishLoad", paramsJSON: payload)
            serviceRuntime?.subscribeHandler(event: "onWebviewFinishLoad", paramsJSON: payload, webviewId: targetPage.webviewId)
        case "error":
            let httpCode = detail["httpCode"] as? Int ?? -1
            let desc = detail["description"] as? String ?? "load failed"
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
        if !state.webContentReady && (event == "vdSync" || event == "vdSyncBatch" || event == "appDataChange") {
            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(120))
                guard let self, !self.isTornDown, !self.state.webContentReady else { return }
                self.state.webContentReady = true
                self.state.loading = false
            }
        }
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
        serviceRuntime?.subscribeHandler(event: event, paramsJSON: paramsJSON, webviewId: webviewId)
    }

    // MARK: - Unified JSAPI Router (Service + View)

    private nonisolated func handleServiceInvokeSyncOrAsync(
        event: String,
        paramsJSON: String,
        callbackId: Int,
        reply: @escaping @Sendable (String) -> Void
    ) -> String? {
        let params = (try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8))) as? [String: Any] ?? [:]

        if let syncResult = handleSyncJSAPI(event: event, params: params) {
            return Self.jsonString(syncResult)
        }

        if let netResult = handleNetworkSyncJSAPI(event: event, params: params) {
            return Self.jsonString(netResult)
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
        case "getSystemInfo", "getSystemInfoSync":
            return buildSystemInfoDict(event: event)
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
                "permissionBytes": Array(repeating: 1, count: indexes.count)
            ]

        case "getPluginPermissionBytes":
            let list = params["pluginList"] as? [[String: Any]] ?? []
            var map: [String: [Int]] = [:]
            for item in list {
                if let pid = item["pluginId"] as? String {
                    let idxs = item["indexes"] as? [Int] ?? []
                    map[pid] = Array(repeating: 1, count: idxs.count)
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
            return ["errMsg": "getNetworkType:ok", "networkType": "wifi", "signalStrength": 4]

        case "getBatteryInfo", "getBatteryInfoSync":
            return ["errMsg": "\(event):ok", "level": 100, "isCharging": true]

        case "getRandomValues":
            let len = max(0, min(params["length"] as? Int ?? 16, 65_536))
            var bytes = [UInt8](repeating: 0, count: len)
            _ = SecRandomCopyBytes(kSecRandomDefault, len, &bytes)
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
            kvStore.set(storageId: sid, key: key, data: data, dataType: dataType)
            return ["errMsg": "\(event):ok"]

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

        case "batchGetStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            let keyList = params["keyList"] as? [String] ?? []
            let list: [Any] = keyList.map { k in
                if let e = kvStore.get(storageId: sid, key: k) {
                    return ["data": e.data, "dataType": e.dataType]
                }
                return NSNull()
            }
            return ["errMsg": "batchGetStorageSync:ok", "dataList": list]

        case "batchSetStorageSync":
            let sid = params["storageId"] as? Int ?? 0
            let kvList = params["kvList"] as? [[String: Any]] ?? []
            for item in kvList {
                if let k = item["key"] as? String {
                    kvStore.set(
                        storageId: sid,
                        key: k,
                        data: item["data"] as? String ?? "",
                        dataType: item["dataType"] as? String ?? "String"
                    )
                }
            }
            return ["errMsg": "batchSetStorageSync:ok"]

        // FileSystem Sync
        case "accessSync":
            return fileSystem.access(path: params["path"] as? String ?? "")
        case "statSync":
            return fileSystem.stat(path: params["path"] as? String ?? "", recursive: (params["recursive"] as? Bool) ?? false)
        case "readFileSync":
            return fileSystem.readFile(
                path: params["filePath"] as? String ?? "",
                encoding: params["encoding"] as? String,
                position: params["position"] as? Int,
                length: params["length"] as? Int
            )
        case "writeFileSync":
            return fileSystem.writeFile(
                path: params["filePath"] as? String ?? "",
                dataString: params["data"] as? String,
                nativeBuffers: params["__nativeBuffers__"] as? [[String: Any]],
                encoding: params["encoding"] as? String,
                append: false
            )
        case "appendFileSync", "fs_appendFileSync":
            return fileSystem.writeFile(
                path: params["filePath"] as? String ?? "",
                dataString: params["data"] as? String,
                nativeBuffers: params["__nativeBuffers__"] as? [[String: Any]],
                encoding: params["encoding"] as? String,
                append: true
            )
        case "mkdirSync":
            return fileSystem.mkdir(path: params["dirPath"] as? String ?? "", recursive: (params["recursive"] as? Bool) ?? false)
        case "rmdirSync":
            return fileSystem.rmdir(path: params["dirPath"] as? String ?? "", recursive: (params["recursive"] as? Bool) ?? false)
        case "readdirSync":
            return fileSystem.readdir(path: params["dirPath"] as? String ?? "")
        case "unlinkSync":
            return fileSystem.unlink(path: params["filePath"] as? String ?? "")
        case "copyFileSync", "fs_copyFileSync":
            return fileSystem.copyFile(srcPath: params["srcPath"] as? String ?? "", destPath: params["destPath"] as? String ?? "")
        case "renameSync", "fs_renameSync":
            return fileSystem.rename(oldPath: params["oldPath"] as? String ?? "", newPath: params["newPath"] as? String ?? "")
        case "saveFileSync":
            return fileSystem.saveFile(tempFilePath: params["tempFilePath"] as? String ?? "", filePath: params["filePath"] as? String)
        case "truncateSync":
            return fileSystem.truncate(path: params["filePath"] as? String ?? "", length: params["length"] as? Int ?? 0)
        case "openSync":
            return fileSystem.openFd(path: params["filePath"] as? String ?? "", flag: params["flag"] as? String ?? "r")
        case "closeSync":
            return fileSystem.closeFd(fd: params["fd"] as? String ?? "")
        case "readSync":
            return fileSystem.readFd(fd: params["fd"] as? String ?? "", length: params["length"] as? Int ?? 0, position: params["position"] as? Int)
        case "writeSync":
            return fileSystem.writeFd(
                fd: params["fd"] as? String ?? "",
                dataString: params["data"] as? String,
                nativeBuffers: params["__nativeBuffers__"] as? [[String: Any]],
                encoding: params["encoding"] as? String,
                position: params["position"] as? Int
            )
        case "fstatSync":
            return fileSystem.fstatFd(fd: params["fd"] as? String ?? "")
        case "ftruncateSync":
            return fileSystem.ftruncateFd(fd: params["fd"] as? String ?? "", length: params["length"] as? Int ?? 0)
        case "readCompressedFileSync":
            return fileSystem.readCompressedFile(path: params["filePath"] as? String ?? "", compressionAlgorithm: params["compressionAlgorithm"] as? String ?? "br")

        // Telemetry no-ops
        case "systemLog", "reportIDKey", "reportKeyValue", "reportRealtimeAction", "traceEvent", "initRenderDone", "reportUIStable", "stopCollectInvokeCost":
            return ["errMsg": "\(event):ok"]

        default:
            return nil
        }
    }

    private nonisolated func handleNetworkSyncJSAPI(event: String, params: [String: Any]) -> [String: Any]? {
        guard let net = snapshot.getNetworkManager() else { return nil }
        switch event {
        case "createRequestTask":
            let res = net.createRequestTask(params: params, deferResume: true)
            if let taskId = res["requestTaskId"] as? String, !taskId.isEmpty {
                if let sr = snapshot.getServiceRuntime() {
                    sr.performAfterCurrentTurn { net.resumeRequestTask(taskId: taskId) }
                } else {
                    net.resumeRequestTask(taskId: taskId)
                }
            }
            return res
        case "listenRequestTaskStateChange", "listenDownloadTaskStateChange", "listenUploadTaskStateChange":
            return ["errMsg": "\(event):ok"]
        case "operateRequestTask":
            return net.operateRequestTask(params: params)
        case "createDownloadTask":
            return net.createDownloadTask(params: params)
        case "operateDownloadTask":
            return net.operateDownloadTask(params: params)
        case "createUploadTask":
            return net.createUploadTask(params: params)
        case "operateUploadTask":
            return net.operateUploadTask(params: params)
        case "createSocketTask":
            return net.createSocketTask(params: params)
        default:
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
        switch event {
        // Lifecycle & Code Loading
        case "initReady", "initReadyForPrerender":
            state.webContentReady = true
            state.loading = false
            reply(#"{"errMsg":"initReady:ok"}"#)

        case "preloadWebview":
            await warmPreloadPage()
            reply(#"{"errMsg":"preloadWebview:ok"}"#)

        case "getCurrentRoute":
            let r = currentPage?.route ?? ""
            reply(Self.jsonString(["errMsg": "getCurrentRoute:ok", "route": r, "currentRoute": r]))

        case "loadJsFiles":
            let paths = params["paths"] as? [String] ?? []
            if let page = findPage(webviewId: webviewId) ?? currentPage {
                var combined = ""
                for p in paths {
                    if let text = await loadAssetText(path: p), !text.isEmpty {
                        combined += "\n" + text
                    }
                }
                if !combined.isEmpty {
                    await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                        page.webView.evaluateJavaScript(combined + "\n;void 0;") { _, _ in cont.resume() }
                    }
                }
            }
            reply(#"{"errMsg":"loadJsFiles:ok"}"#)

        case "loadLibFiles":
            let paths = params["paths"] as? [String] ?? []
            if let page = findPage(webviewId: webviewId) ?? currentPage {
                var combined = ""
                for p in paths {
                    if let text = MiniProgramPublicLibStore.shared.text(for: p) {
                        combined += "\n" + text
                    }
                }
                if !combined.isEmpty {
                    await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                        page.webView.evaluateJavaScript(combined + "\n;void 0;") { _, _ in cont.resume() }
                    }
                }
            }
            reply(#"{"errMsg":"loadLibFiles:ok"}"#)

        case "createLoadSubPackageTask", "createLoadSubPackageTaskForWaiter":
            let rawMod = (params["moduleName"] as? String) ?? (params["name"] as? String) ?? (params["root"] as? String) ?? ""
            let taskId = Int.random(in: 1000...999_999)
            let resolvedMod = resolveSubPackageModuleName(rawMod)
            reply(Self.jsonString(["errMsg": "\(event):ok", "taskId": taskId, "loadTaskId": taskId]))
            if resolvedMod == "__APP__" || loadedSubPackages.contains(resolvedMod) {
                let separatedPlugins = resolvedMod == "__APP__" ? (wxConfigDict["separatedPlugins"] as? [[String: Any]] ?? []) : []
                serviceRuntime?.subscribeHandler(
                    event: "onSubPackageReady",
                    paramsJSON: Self.jsonString(["moduleName": resolvedMod, "separatedPlugins": separatedPlugins]),
                    webviewId: 0
                )
                serviceRuntime?.subscribeHandler(
                    event: "onLoadSubPackageTaskStateChange",
                    paramsJSON: Self.jsonString(["taskId": taskId, "loadTaskId": taskId, "state": "success", "moduleName": resolvedMod]),
                    webviewId: 0
                )
                return
            }
            let res = await bridgeHandler(session.sessionId, "loadSubPackage", Self.jsonString(["moduleName": resolvedMod]))
            if res.ok {
                let parsed = applySubPackageBridgeResult(res.resultJSON, fallbackModuleName: resolvedMod)
                loadedSubPackages.insert(parsed.moduleName)
                snapshot.markSubPackageLoaded(parsed.moduleName)
                serviceRuntime?.subscribeHandler(
                    event: "onSubPackageReady",
                    paramsJSON: Self.jsonString([
                        "moduleName": parsed.moduleName,
                        "separatedPlugins": parsed.separatedPlugins
                    ]),
                    webviewId: 0
                )
                serviceRuntime?.subscribeHandler(
                    event: "onLoadSubPackageTaskStateChange",
                    paramsJSON: Self.jsonString(["taskId": taskId, "loadTaskId": taskId, "state": "success", "moduleName": parsed.moduleName]),
                    webviewId: 0
                )
            } else {
                serviceRuntime?.subscribeHandler(
                    event: "onLoadSubPackageTaskStateChange",
                    paramsJSON: Self.jsonString(["taskId": taskId, "loadTaskId": taskId, "state": "fail", "moduleName": resolvedMod, "errMsg": res.error ?? "fail"]),
                    webviewId: 0
                )
            }

        // Navigation
        case "navigateTo":
            let url = params["url"] as? String ?? ""
            await navigateTo(url: url, routeId: params["routeId"])
            reply(#"{"errMsg":"navigateTo:ok"}"#)
        case "redirectTo":
            let url = params["url"] as? String ?? ""
            await redirectTo(url: url, routeId: params["routeId"])
            reply(#"{"errMsg":"redirectTo:ok"}"#)
        case "navigateBack":
            let delta = params["delta"] as? Int ?? 1
            let routeId = params["routeId"]
            await enqueueRouteTransition {
                self.navigateBack(delta: delta, routeId: routeId)
            }
            reply(#"{"errMsg":"navigateBack:ok"}"#)
        case "switchTab":
            let url = params["url"] as? String ?? ""
            await switchTab(url: url, routeId: params["routeId"])
            reply(#"{"errMsg":"switchTab:ok"}"#)
        case "reLaunch":
            let url = params["url"] as? String ?? ""
            await reLaunch(url: url, routeId: params["routeId"])
            reply(#"{"errMsg":"reLaunch:ok"}"#)
        case "navigateToMiniProgram", "openEmbeddedMiniProgram":
            let targetAppId = (params["appId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !targetAppId.isEmpty {
                let extraRaw = params["extraData"] as? [String: Any] ?? [:]
                let extraMap = extraRaw.reduce(into: [String: String]()) { $0[$1.key] = "\($1.value)" }
                let isEmbedded = (event == "openEmbeddedMiniProgram")
                let childItem = MiniProgramRuntimeState.ChildLaunchItem(
                    launch: MiniProgramLaunchInfo(
                        appId: targetAppId,
                        pagePath: params["path"] as? String,
                        scene: isEmbedded ? 1037 : 1037,
                        referrerInfo: MiniProgramReferrerInfo(appId: session.launchInfo.appId, extraData: extraMap),
                        accountUsername: session.launchInfo.accountUsername,
                        accountDisplayName: session.launchInfo.accountDisplayName
                    ),
                    isEmbedded: isEmbedded,
                    onReturnExtraData: { [weak self] returnedExtra in
                        guard let self, !self.isTornDown else { return }
                        let page = self.currentPage
                        self.serviceRuntime?.subscribeHandler(
                            event: "onAppEnterForeground",
                            paramsJSON: Self.jsonString([
                                "path": page?.route ?? "",
                                "query": [:],
                                "scene": 1038,
                                "referrerInfo": [
                                    "appId": targetAppId,
                                    "extraData": returnedExtra
                                ]
                            ]),
                            webviewId: 0
                        )
                    }
                )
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
            onChildReturnExtraData?(extra)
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
            #if canImport(UIKit)
            state.refreshControl?.beginRefreshing()
            #endif
            reply(#"{"errMsg":"startPullDownRefresh:ok"}"#)
        case "stopPullDownRefresh":
            #if canImport(UIKit)
            state.refreshControl?.endRefreshing()
            #endif
            reply(#"{"errMsg":"stopPullDownRefresh:ok"}"#)

        // UI Overlays & Pickers
        case "showToast":
            let title = params["title"] as? String ?? ""
            let durationMs = params["duration"] as? Int ?? 1500
            state.toastIcon = params["icon"] as? String ?? "success"
            state.toastMask = (params["mask"] as? Bool) ?? false
            state.toastText = title
            Task { @MainActor [weak self] in
                try? await Task.sleep(for: .milliseconds(max(400, min(durationMs, 10_000))))
                if self?.state.toastText == title {
                    self?.state.toastText = nil
                    self?.state.toastMask = false
                }
            }
            reply(#"{"errMsg":"showToast:ok"}"#)
        case "hideToast":
            state.toastText = nil
            state.toastMask = false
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
            #if canImport(UIKit)
            currentPage?.webView.endEditing(true)
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            #endif
            reply(#"{"errMsg":"hideKeyboard:ok"}"#)
        case "showModal":
            let editable = (params["editable"] as? Bool) ?? false
            let content = params["content"] as? String ?? ""
            state.modalInputText = editable ? content : ""
            state.modalAlert = .init(
                callbackId: token,
                title: params["title"] as? String ?? "",
                content: content,
                showCancel: (params["showCancel"] as? Bool) ?? true,
                confirmText: params["confirmText"] as? String ?? "确定",
                cancelText: params["cancelText"] as? String ?? "取消",
                editable: editable,
                placeholderText: params["placeholderText"] as? String ?? "",
                confirmColor: params["confirmColor"] as? String,
                cancelColor: params["cancelColor"] as? String
            )
        case "showActionSheet":
            state.actionSheet = .init(
                callbackId: token,
                items: params["itemList"] as? [String] ?? [],
                alertText: params["alertText"] as? String,
                itemColor: params["itemColor"] as? String
            )
        case "showPickerView", "showDatePickerView", "showMultiPickerView", "showAddressPickerView":
            let mode: String = switch event {
            case "showDatePickerView": (params["mode"] as? String) ?? "date"
            case "showMultiPickerView": "multiSelector"
            case "showAddressPickerView": "region"
            default: "selector"
            }
            let array = (params["array"] as? [Any])?.map { "\($0)" } ?? []
            let multiArray = (params["array"] as? [[Any]])?.map { col in col.map { "\($0)" } } ?? []
            state.pickerPrompt = MiniProgramRuntimeState.PickerPromptState(
                callbackId: token,
                mode: mode,
                array: array,
                multiArray: multiArray,
                current: params["current"],
                headerText: params["headerText"] as? String ?? ""
            )

        // Network Async
        case "createRequestTaskAsync":
            if let net = networkManager {
                var res = net.createRequestTask(params: params, deferResume: true)
                if let msg = res["errMsg"] as? String {
                    res["errMsg"] = msg.replacingOccurrences(of: "createRequestTask:", with: "createRequestTaskAsync:")
                }
                let taskId = res["requestTaskId"] as? String ?? ""
                reply(Self.jsonString(res))
                if !taskId.isEmpty {
                    if let sr = serviceRuntime {
                        sr.performAfterCurrentTurn { net.resumeRequestTask(taskId: taskId) }
                    } else {
                        net.resumeRequestTask(taskId: taskId)
                    }
                }
            } else {
                reply(Self.jsonString(["errMsg": "createRequestTaskAsync:fail"]))
            }
        case "createDownloadTaskAsync":
            reply(Self.jsonString(networkManager?.createDownloadTask(params: params) ?? ["errMsg": "createDownloadTaskAsync:fail"]))
        case "createUploadTaskAsync":
            reply(Self.jsonString(networkManager?.createUploadTask(params: params) ?? ["errMsg": "createUploadTaskAsync:fail"]))
        case "operateSocketTask":
            networkManager?.operateSocketTask(params: params) { res in
                reply(Self.jsonString(res))
            }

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
            kvStore.set(
                storageId: sid,
                key: params["key"] as? String ?? "",
                data: params["data"] as? String ?? "",
                dataType: params["dataType"] as? String ?? "String"
            )
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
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
            globalKVStore.set(storageId: 0, key: params["key"] as? String ?? "", data: "\(params["data"] ?? "")", dataType: "String")
            reply(#"{"errMsg":"setGlobalStorage:ok"}"#)
        case "removeGlobalStorage":
            globalKVStore.remove(storageId: 0, key: params["key"] as? String ?? "")
            reply(#"{"errMsg":"removeGlobalStorage:ok"}"#)
        case "getGlobalStorageInfo":
            let info = globalKVStore.info(storageId: 0)
            reply(Self.jsonString(["errMsg": "getGlobalStorageInfo:ok", "keys": info.keys, "currentSize": info.currentSizeKB, "limitSize": info.limitSizeKB]))

        // FileSystem Async (dispatched off @MainActor so package asset fallbacks never deadlock Main Thread)
        case "access", "stat", "readFile", "writeFile", "fs_appendFile", "appendFile",
             "mkdir", "rmdir", "readdir", "unlink", "copyFile", "fs_copyFile",
             "fs_rename", "rename", "saveFile", "getSavedFileList", "getSavedFileInfo",
             "removeSavedFile", "getFileInfo", "truncate", "open", "close",
             "read", "write", "fstat", "ftruncate", "readCompressedFile":
            let fs = self.fileSystem
            let pathArg = params["path"] as? String ?? ""
            let filePathArg = params["filePath"] as? String ?? ""
            let dirPathArg = params["dirPath"] as? String ?? ""
            let recursiveArg = (params["recursive"] as? Bool) ?? false
            let encodingArg = params["encoding"] as? String
            let positionArg = params["position"] as? Int
            let lengthArg = params["length"] as? Int
            let dataArg = params["data"] as? String
            let nativeBuffersArg = params["__nativeBuffers__"] as? [[String: Any]]
            let srcPathArg = params["srcPath"] as? String ?? ""
            let destPathArg = params["destPath"] as? String ?? ""
            let oldPathArg = params["oldPath"] as? String ?? ""
            let newPathArg = params["newPath"] as? String ?? ""
            let tempFilePathArg = params["tempFilePath"] as? String ?? ""
            let optFilePathArg = params["filePath"] as? String
            let digestArg = params["digestAlgorithm"] as? String ?? "md5"
            let flagArg = params["flag"] as? String ?? "r"
            let fdArg = params["fd"] as? String ?? ""
            let compArg = params["compressionAlgorithm"] as? String ?? "br"
            Task.detached(priority: .userInitiated) {
                let out: [String: Any]
                switch event {
                case "access": out = fs.access(path: pathArg)
                case "stat": out = fs.stat(path: pathArg, recursive: recursiveArg)
                case "readFile": out = fs.readFile(path: filePathArg, encoding: encodingArg, position: positionArg, length: lengthArg)
                case "writeFile": out = fs.writeFile(path: filePathArg, dataString: dataArg, nativeBuffers: nativeBuffersArg, encoding: encodingArg, append: false)
                case "fs_appendFile", "appendFile": out = fs.writeFile(path: filePathArg, dataString: dataArg, nativeBuffers: nativeBuffersArg, encoding: encodingArg, append: true)
                case "mkdir": out = fs.mkdir(path: dirPathArg, recursive: recursiveArg)
                case "rmdir": out = fs.rmdir(path: dirPathArg, recursive: recursiveArg)
                case "readdir": out = fs.readdir(path: dirPathArg)
                case "unlink": out = fs.unlink(path: filePathArg)
                case "copyFile", "fs_copyFile": out = fs.copyFile(srcPath: srcPathArg, destPath: destPathArg)
                case "fs_rename", "rename": out = fs.rename(oldPath: oldPathArg, newPath: newPathArg)
                case "saveFile": out = fs.saveFile(tempFilePath: tempFilePathArg, filePath: optFilePathArg)
                case "getSavedFileList": out = fs.getSavedFileList()
                case "getSavedFileInfo": out = fs.getSavedFileInfo(filePath: filePathArg)
                case "removeSavedFile": out = fs.removeSavedFile(filePath: filePathArg)
                case "getFileInfo": out = fs.getFileInfo(path: filePathArg, digestAlgorithm: digestArg)
                case "truncate": out = fs.truncate(path: filePathArg, length: lengthArg ?? 0)
                case "open": out = fs.openFd(path: filePathArg, flag: flagArg)
                case "close": out = fs.closeFd(fd: fdArg)
                case "read": out = fs.readFd(fd: fdArg, length: lengthArg ?? 0, position: positionArg)
                case "write": out = fs.writeFd(fd: fdArg, dataString: dataArg, nativeBuffers: nativeBuffersArg, encoding: encodingArg, position: positionArg)
                case "fstat": out = fs.fstatFd(fd: fdArg)
                case "ftruncate": out = fs.ftruncateFd(fd: fdArg, length: lengthArg ?? 0)
                case "readCompressedFile": out = fs.readCompressedFile(path: filePathArg, compressionAlgorithm: compArg)
                default: out = ["errMsg": "\(event):fail unsupported"]
                }
                let json = Self.jsonString(out)
                await MainActor.run {
                    reply(json)
                }
            }

        // Embedded <web-view>
        case "insertHTMLWebView":
            let htmlId = (params["htmlId"] as? Int) ?? (params["htmlId"] as? NSNumber)?.intValue ?? 1
            let hostWvId = webviewId > 0 ? webviewId : (currentPage?.webviewId ?? 0)
            if hostWvId > 0 {
                pendingHTMLWebViewIdByPage[hostWvId] = htmlId
            }
            let src = (params["src"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !src.isEmpty {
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
            guard prep.ok,
                  let prepData = prep.resultJSON.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: prepData)) as? [String: Any],
                  let authToken = obj["token"] as? String, !authToken.isEmpty else {
                reply(prep.resultJSON)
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
                subLabel: (obj["subLabel"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "微信绑定号码"
            )

        case "getSetting":
            let res = await bridgeHandler(session.sessionId, "getSetting", rawParamsJSON)
            #if canImport(CoreLocation)
            if res.ok,
               let data = res.resultJSON.data(using: .utf8),
               var obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
                var authSetting = obj["authSetting"] as? [String: Any] ?? [:]
                if let locAuth = locationBridge.authorizationBool() {
                    authSetting["scope.userLocation"] = locAuth
                    authSetting["scope.userFuzzyLocation"] = locAuth
                }
                obj["authSetting"] = authSetting
                reply(Self.jsonString(obj))
                return
            }
            #endif
            reply(res.resultJSON)

        case "authorize":
            let scope = (params["scope"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            #if canImport(CoreLocation)
            if scope == "scope.userLocation" || scope == "scope.userFuzzyLocation" {
                let okAuth = await locationBridge.requestAuthorization()
                if okAuth {
                    reply(#"{"errMsg":"authorize:ok"}"#)
                } else {
                    reply(#"{"errMsg":"authorize:fail auth deny"}"#)
                }
                return
            }
            #endif
            let res = await bridgeHandler(session.sessionId, "authorize", rawParamsJSON)
            reply(res.resultJSON)

        case "openSetting":
            state.showPermissionsSheet = true
            let res = await bridgeHandler(session.sessionId, "getSetting", rawParamsJSON)
            reply(res.resultJSON.replacingOccurrences(of: "getSetting:", with: "openSetting:"))

        // Location
        case "getLocation", "getFuzzyLocation":
            #if canImport(CoreLocation)
            let reqType = (params["type"] as? String ?? "wgs84").lowercased()
            let isFuzzy = (event == "getFuzzyLocation")
            let result = await locationBridge.requestLocation(type: reqType, fuzzy: isFuzzy)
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
            switch res {
            case .success(let loc):
                let wgs = MiniProgramLocationBridge.gcj02ToWgs84(lat: loc.latitude, lon: loc.longitude)
                let resolved = await MiniProgramLocationBridge.reverseGeocode(lat: wgs.latitude, lon: wgs.longitude)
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

        case "startLocationUpdate", "startLocationUpdateBackground":
            #if canImport(CoreLocation)
            let reqType = (params["type"] as? String ?? "gcj02").lowercased()
            let okAuth = await locationBridge.requestAuthorization()
            if okAuth {
                locationBridge.startUpdating(
                    type: reqType,
                    onChange: { [weak self] loc in
                        let payload: [String: Any] = [
                            "latitude": loc.latitude, "longitude": loc.longitude,
                            "speed": loc.speed, "accuracy": loc.accuracy, "altitude": loc.altitude,
                            "verticalAccuracy": loc.verticalAccuracy, "horizontalAccuracy": loc.horizontalAccuracy
                        ]
                        self?.serviceRuntime?.subscribeHandler(event: "onLocationChange", paramsJSON: Self.jsonString(payload), webviewId: 0)
                    },
                    onError: { [weak self] errMsg in
                        self?.serviceRuntime?.subscribeHandler(event: "onLocationChangeError", paramsJSON: Self.jsonString(["errMsg": errMsg]), webviewId: 0)
                    }
                )
                reply(Self.jsonString(["errMsg": "\(event):ok"]))
            } else {
                reply(Self.jsonString(["errMsg": "\(event):fail auth deny"]))
            }
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        case "stopLocationUpdate":
            #if canImport(CoreLocation)
            locationBridge.stopUpdating()
            #endif
            reply(#"{"errMsg":"stopLocationUpdate:ok"}"#)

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
        case "setKeepScreenOn":
            #if canImport(UIKit)
            UIApplication.shared.isIdleTimerDisabled = (params["keepScreenOn"] as? Bool) ?? false
            #endif
            reply(#"{"errMsg":"setKeepScreenOn:ok"}"#)
        case "getScreenBrightness":
            #if canImport(UIKit)
            reply(Self.jsonString(["value": Double(UIScreen.main.brightness), "errMsg": "getScreenBrightness:ok"]))
            #else
            reply(#"{"value":1.0,"errMsg":"getScreenBrightness:ok"}"#)
            #endif
        case "setScreenBrightness":
            #if canImport(UIKit)
            UIScreen.main.brightness = CGFloat(max(0.0, min(1.0, params["value"] as? Double ?? 0.5)))
            #endif
            reply(#"{"errMsg":"setScreenBrightness:ok"}"#)
        case "makePhoneCall":
            let cleaned = (params["phoneNumber"] as? String ?? "").filter { $0.isNumber || $0 == "+" }
            #if canImport(UIKit)
            if !cleaned.isEmpty, let url = URL(string: "tel://\(cleaned)") {
                _ = await UIApplication.shared.open(url)
                reply(#"{"errMsg":"makePhoneCall:ok"}"#)
            } else {
                reply(#"{"errMsg":"makePhoneCall:fail invalid phoneNumber"}"#)
            }
            #else
            reply(#"{"errMsg":"makePhoneCall:fail unsupported"}"#)
            #endif
        case "scanCode":
            state.scanCodeContext = .init(callbackId: token, onlyFromCamera: (params["onlyFromCamera"] as? Bool) ?? false)

        // Images & Media
        case "previewImage":
            let urls = (params["urls"] as? [String] ?? []).filter { !$0.isEmpty }
            let current = params["current"] as? String
            if !urls.isEmpty {
                state.imagePreview = .init(urls: urls, currentIndex: current.flatMap { urls.firstIndex(of: $0) } ?? 0)
            }
            reply(#"{"errMsg":"previewImage:ok"}"#)

        case "getImageInfo":
            let src = params["src"] as? String ?? ""
            let info = await resolveImageInfo(src: src)
            reply(Self.jsonString(info))

        case "getLocalImgData":
            let rawPath = (params["filePath"] as? String) ?? (params["path"] as? String) ?? ""
            if let data = readAnyPathData(rawPath) {
                reply(Self.jsonString(["errMsg": "getLocalImgData:ok", "localData": "data:image/png;base64,\(data.base64EncodedString())"]))
            } else {
                reply(#"{"errMsg":"getLocalImgData:fail file not found"}"#)
            }

        case "saveImageToPhotosAlbum":
            #if canImport(UIKit) && canImport(Photos)
            let fp = params["filePath"] as? String ?? ""
            if let data = readAnyPathData(fp), let img = UIImage(data: data) {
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
            var ready = false
            if !b64.isEmpty, let data = Data(base64Encoded: b64) {
                try? data.write(to: tmpUrl)
                ready = true
            } else if fp.hasPrefix("http://") || fp.hasPrefix("https://"),
                      let url = URL(string: fp),
                      let (data, _) = try? await URLSession.shared.data(from: url) {
                try? data.write(to: tmpUrl)
                ready = true
            } else if !fp.isEmpty, let data = readAnyPathData(fp) {
                try? data.write(to: tmpUrl)
                ready = true
            }
            guard ready else {
                reply(#"{"errMsg":"saveVideoToPhotosAlbum:fail invalid video"}"#)
                return
            }
            let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            guard status == .authorized || status == .limited else {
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

        case "chooseImage", "chooseMedia", "chooseVideo":
            #if canImport(PhotosUI) && canImport(UIKit)
            let limit = event == "chooseVideo" ? 1 : max(1, min((params["count"] as? Int) ?? 9, 9))
            let mediaTypes = params["mediaType"] as? [String] ?? (event == "chooseVideo" ? ["video"] : ["image"])
            let wantsVideo = event == "chooseVideo" || mediaTypes.contains("video") || mediaTypes.contains("mix")
            let wantsImage = event != "chooseVideo" && (mediaTypes.contains("image") || mediaTypes.contains("mix") || mediaTypes.isEmpty)
            let sourceTypes = params["sourceType"] as? [String] ?? ["album", "camera"]
            let cameraOnly = sourceTypes == ["camera"]
            let fs = self.fileSystem
            let mapPickerPayload: ([String: Any]) -> [String: Any] = { raw in
                var out: [String: Any] = ["errMsg": "\(event):ok"]
                var wxPaths: [String] = []
                var outFiles: [[String: Any]] = []
                if let imgs = raw["base64Images"] as? [String] {
                    for b64 in imgs {
                        if let data = Data(base64Encoded: b64) {
                            let (wxPath, fileURL) = fs.makeTempPath(ext: "jpg")
                            try? data.write(to: fileURL)
                            wxPaths.append(wxPath)
                            outFiles.append([
                                "path": wxPath,
                                "tempFilePath": wxPath,
                                "size": data.count,
                                "fileType": "image"
                            ])
                        }
                    }
                }
                if let vidB64 = raw["base64Video"] as? String, !vidB64.isEmpty,
                   let data = Data(base64Encoded: vidB64) {
                    let (wxPath, fileURL) = fs.makeTempPath(ext: "mp4")
                    try? data.write(to: fileURL)
                    out["tempFilePath"] = wxPath
                    out["size"] = data.count
                    outFiles.append([
                        "path": wxPath,
                        "tempFilePath": wxPath,
                        "size": data.count,
                        "fileType": "video"
                    ])
                }
                if !wxPaths.isEmpty { out["tempFilePaths"] = wxPaths }
                if !outFiles.isEmpty { out["tempFiles"] = outFiles }
                if event == "chooseMedia" { out["type"] = wantsVideo && !wantsImage ? "video" : "image" }
                return out
            }
            if cameraOnly && UIImagePickerController.isSourceTypeAvailable(.camera), let topVC = Self.topViewController() {
                let picker = UIImagePickerController()
                picker.sourceType = .camera
                picker.mediaTypes = wantsVideo && !wantsImage ? ["public.movie"] : ["public.image"]
                let delegate = MiniProgramCameraCoordinator { payload in
                    if let payload {
                        reply(Self.jsonString(mapPickerPayload(payload)))
                    } else {
                        reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                    }
                }
                picker.delegate = delegate
                objc_setAssociatedObject(picker, &MiniProgramCameraCoordinator.assocKey, delegate, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
                topVC.present(picker, animated: true)
            } else if let topVC = Self.topViewController() {
                var cfg = PHPickerConfiguration()
                cfg.selectionLimit = limit
                if wantsImage && wantsVideo {
                    cfg.filter = .any(of: [.images, .videos])
                } else if wantsVideo {
                    cfg.filter = .videos
                } else {
                    cfg.filter = .images
                }
                let picker = PHPickerViewController(configuration: cfg)
                let delegate = MiniProgramPhotoPickerCoordinator(allowVideo: wantsVideo) { resultObj in
                    if resultObj.isEmpty {
                        reply(Self.jsonString(["errMsg": "\(event):fail cancel"]))
                    } else {
                        reply(Self.jsonString(mapPickerPayload(resultObj)))
                    }
                }
                picker.delegate = delegate
                objc_setAssociatedObject(picker, &MiniProgramPhotoPickerCoordinator.assocKey, delegate, .OBJC_ASSOCIATION_RETAIN_NONATOMIC)
                topVC.present(picker, animated: true)
            } else {
                reply(Self.jsonString(["errMsg": "\(event):fail no presenter"]))
            }
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        case "compressImage":
            #if canImport(UIKit)
            let src = params["src"] as? String ?? ""
            let q = max(1, min(100, params["quality"] as? Int ?? 80))
            if let data = readAnyPathData(src),
               let img = UIImage(data: data),
               let jpeg = img.jpegData(compressionQuality: CGFloat(q) / 100.0) {
                let (wxPath, fileURL) = fileSystem.makeTempPath(ext: "jpg")
                do {
                    try jpeg.write(to: fileURL)
                    reply(Self.jsonString(["errMsg": "compressImage:ok", "tempFilePath": wxPath]))
                } catch {
                    reply(Self.jsonString(["errMsg": "compressImage:fail \(error.localizedDescription)"]))
                }
            } else {
                reply(#"{"errMsg":"compressImage:fail invalid image"}"#)
            }
            #else
            reply(#"{"errMsg":"compressImage:fail unsupported"}"#)
            #endif

        case "openDocument", "showShareImageMenu":
            #if canImport(UIKit)
            if let topVC = Self.topViewController() {
                var items: [Any] = []
                let fp = (params["filePath"] as? String) ?? (params["path"] as? String) ?? ""
                let b64 = params["base64"] as? String ?? ""
                let extFromPath = (fp as NSString).pathExtension
                let rawExt = (params["fileType"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                    ?? (extFromPath.isEmpty ? nil : extFromPath)
                    ?? (event == "showShareImageMenu" ? "png" : "dat")
                if !b64.isEmpty, let data = Data(base64Encoded: b64) {
                    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("wx_doc_\(UUID().uuidString).\(rawExt)")
                    try? data.write(to: tmp)
                    items.append(tmp)
                } else if !fp.isEmpty, let data = readAnyPathData(fp) {
                    let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("wx_doc_\(UUID().uuidString).\(rawExt)")
                    try? data.write(to: tmp)
                    items.append(tmp)
                }
                if !items.isEmpty {
                    let ac = UIActivityViewController(activityItems: items, applicationActivities: nil)
                    if let pop = ac.popoverPresentationController {
                        pop.sourceView = topVC.view
                        pop.sourceRect = CGRect(x: topVC.view.bounds.midX, y: topVC.view.bounds.midY, width: 1, height: 1)
                    }
                    topVC.present(ac, animated: true)
                    reply(Self.jsonString(["errMsg": "\(event):ok"]))
                } else {
                    reply(Self.jsonString(["errMsg": "\(event):fail file not found"]))
                }
            } else {
                reply(Self.jsonString(["errMsg": "\(event):fail no presenter"]))
            }
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        case "showShareMenu", "hideShareMenu", "updateShareMenu", "hideOptionMenu", "showOptionMenu", "requestSubscribeMessage",
             "setBackgroundColor", "setBackgroundTextStyle", "setTopBarText", "setInnerAudioOption",
             "startBeaconDiscovery", "stopBeaconDiscovery", "startWifi", "stopWifi":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))

        case "getBeacons":
            reply(#"{"errMsg":"getBeacons:ok","beacons":[]}"#)

        case "getConnectedWifi":
            reply(#"{"errMsg":"getConnectedWifi:ok","wifi":{"SSID":"","BSSID":"","secure":true,"signalStrength":99,"frequency":5180}}"#)

        case "setBackgroundFetchToken":
            let tokenStr = params["token"] as? String ?? ""
            kvStore.set(storageId: 0, key: "__bgfetch_token__", data: tokenStr, dataType: "String")
            reply(#"{"errMsg":"setBackgroundFetchToken:ok"}"#)

        case "getBackgroundFetchData":
            let fetchType = params["fetchType"] as? String ?? "periodic"
            if let entry = kvStore.get(storageId: 0, key: "__bgfetch_data_\(fetchType)__") {
                reply(Self.jsonString([
                    "errMsg": "getBackgroundFetchData:ok",
                    "fetchedData": entry.data,
                    "timeStamp": Int(Date().timeIntervalSince1970 * 1000)
                ]))
            } else {
                reply(#"{"errMsg":"getBackgroundFetchData:fail data not found"}"#)
            }

        case "applyUpdate":
            reply(#"{"errMsg":"applyUpdate:ok"}"#)
            await onApplyUpdate()

        case "setEnableDebug":
            state.enableDebug = (params["enableDebug"] as? Bool) ?? false
            reply(#"{"errMsg":"setEnableDebug:ok"}"#)

        // Audio & Recorder
        case "createAudioInstance":
            #if canImport(AVFoundation)
            let aid = audioManager?.createAudioInstance() ?? "audio_0"
            reply(Self.jsonString(["errMsg": "createAudioInstance:ok", "audioId": aid]))
            #else
            reply(#"{"errMsg":"createAudioInstance:fail unsupported"}"#)
            #endif
        case "setAudioState":
            #if canImport(AVFoundation)
            let aid = params["audioId"] as? String ?? ""
            await audioManager?.setAudioState(audioId: aid, params: params)
            reply(#"{"errMsg":"setAudioState:ok"}"#)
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
        case "operateBackgroundAudio":
            #if canImport(AVFoundation)
            let out = await audioManager?.operateBackgroundAudio(params: params) ?? ["errMsg": "operateBackgroundAudio:fail"]
            reply(Self.jsonString(out))
            #else
            reply(#"{"errMsg":"operateBackgroundAudio:fail unsupported"}"#)
            #endif
        case "getBackgroundAudioState":
            #if canImport(AVFoundation)
            reply(Self.jsonString(audioManager?.getBackgroundAudioState() ?? ["errMsg": "getBackgroundAudioState:fail"]))
            #else
            reply(#"{"errMsg":"getBackgroundAudioState:fail unsupported"}"#)
            #endif
        case "operateRecorder", "startRecord", "stopRecord":
            #if canImport(AVFoundation)
            var recParams = params
            if event == "startRecord" { recParams["operationType"] = "start" }
            if event == "stopRecord" { recParams["operationType"] = "stop" }
            reply(Self.jsonString(audioManager?.operateRecorder(params: recParams) ?? ["errMsg": "\(event):fail"]))
            #else
            reply(Self.jsonString(["errMsg": "\(event):fail unsupported"]))
            #endif

        // Native <map>
        case "insertMap":
            let mapId = "\(params["mapId"] ?? params["id"] ?? "map_\(webviewId)")"
            let pos = params["position"] as? [String: Any] ?? [:]
            let frame = CGRect(
                x: (pos["left"] as? NSNumber)?.doubleValue ?? 0,
                y: (pos["top"] as? NSNumber)?.doubleValue ?? 0,
                width: (pos["width"] as? NSNumber)?.doubleValue ?? 300,
                height: (pos["height"] as? NSNumber)?.doubleValue ?? 200
            )
            let lat = (params["centerLatitude"] as? NSNumber)?.doubleValue ?? 39.9042
            let lon = (params["centerLongitude"] as? NSNumber)?.doubleValue ?? 116.4074
            let scale = (params["scale"] as? NSNumber)?.doubleValue ?? 16
            let showLoc = (params["showLocation"] as? Bool) ?? false
            let hidden = (params["hide"] as? Bool) ?? false
            let mapState = MiniProgramMapState(
                id: mapId,
                hostWebviewId: webviewId,
                frame: frame,
                centerLatitude: lat,
                centerLongitude: lon,
                scale: scale,
                showLocation: showLoc,
                markers: Self.parseMapMarkers(params["markers"]),
                hidden: hidden
            )
            state.nativeMaps.removeAll { $0.id == mapId }
            state.nativeMaps.append(mapState)
            reply(#"{"errMsg":"insertMap:ok"}"#)
        case "updateMap":
            let mapId = "\(params["mapId"] ?? params["id"] ?? "map_\(webviewId)")"
            if let idx = state.nativeMaps.firstIndex(where: { $0.id == mapId }) {
                if let pos = params["position"] as? [String: Any] {
                    state.nativeMaps[idx].frame = CGRect(
                        x: (pos["left"] as? NSNumber)?.doubleValue ?? Double(state.nativeMaps[idx].frame.minX),
                        y: (pos["top"] as? NSNumber)?.doubleValue ?? Double(state.nativeMaps[idx].frame.minY),
                        width: (pos["width"] as? NSNumber)?.doubleValue ?? Double(state.nativeMaps[idx].frame.width),
                        height: (pos["height"] as? NSNumber)?.doubleValue ?? Double(state.nativeMaps[idx].frame.height)
                    )
                }
                if let lat = (params["centerLatitude"] as? NSNumber)?.doubleValue { state.nativeMaps[idx].centerLatitude = lat }
                if let lon = (params["centerLongitude"] as? NSNumber)?.doubleValue { state.nativeMaps[idx].centerLongitude = lon }
                if let sc = (params["scale"] as? NSNumber)?.doubleValue { state.nativeMaps[idx].scale = sc }
                if let sl = params["showLocation"] as? Bool { state.nativeMaps[idx].showLocation = sl }
                if let hide = params["hide"] as? Bool { state.nativeMaps[idx].hidden = hide }
                if params["markers"] != nil { state.nativeMaps[idx].markers = Self.parseMapMarkers(params["markers"]) }
            }
            reply(#"{"errMsg":"updateMap:ok"}"#)
        case "removeMap":
            let mapId = "\(params["mapId"] ?? params["id"] ?? "map_\(webviewId)")"
            state.nativeMaps.removeAll { $0.id == mapId }
            reply(#"{"errMsg":"removeMap:ok"}"#)
        case "updateMapMarkers", "addMapMarkers":
            let mapId = "\(params["mapId"] ?? "map_\(webviewId)")"
            if let idx = state.nativeMaps.firstIndex(where: { $0.id == mapId }) {
                let parsed = Self.parseMapMarkers(params["markers"])
                if event == "updateMapMarkers" || (params["clear"] as? Bool == true) {
                    state.nativeMaps[idx].markers = parsed
                } else {
                    state.nativeMaps[idx].markers.append(contentsOf: parsed)
                }
            }
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "removeMapMarkers":
            let mapId = "\(params["mapId"] ?? "map_\(webviewId)")"
            let ids = Set((params["markerIds"] as? [Any] ?? []).map { "\($0)" })
            if let idx = state.nativeMaps.firstIndex(where: { $0.id == mapId }) {
                state.nativeMaps[idx].markers.removeAll { ids.contains($0.id) }
            }
            reply(#"{"errMsg":"removeMapMarkers:ok"}"#)
        case "addMapLines", "addMapCircles", "addMapPolygons", "includeMapPoints", "moveToMapLocation", "translateMapMarker":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "getMapCenterLocation":
            let mapId = "\(params["mapId"] ?? "")"
            let m = state.nativeMaps.first(where: { $0.id == mapId }) ?? state.nativeMaps.first
            reply(Self.jsonString([
                "errMsg": "getMapCenterLocation:ok",
                "latitude": m?.centerLatitude ?? 39.9042,
                "longitude": m?.centerLongitude ?? 116.4074
            ]))
        case "getMapRegion":
            let mapId = "\(params["mapId"] ?? "")"
            let m = state.nativeMaps.first(where: { $0.id == mapId }) ?? state.nativeMaps.first
            let lat = m?.centerLatitude ?? 39.9042
            let lon = m?.centerLongitude ?? 116.4074
            reply(Self.jsonString([
                "errMsg": "getMapRegion:ok",
                "southwest": ["latitude": lat - 0.01, "longitude": lon - 0.01],
                "northeast": ["latitude": lat + 0.01, "longitude": lon + 0.01]
            ]))
        case "getMapScale":
            let mapId = "\(params["mapId"] ?? "")"
            let m = state.nativeMaps.first(where: { $0.id == mapId }) ?? state.nativeMaps.first
            reply(Self.jsonString(["errMsg": "getMapScale:ok", "scale": m?.scale ?? 16]))

        // Native <canvas> 2D
        case "insertCanvas", "insertXWebCanvas":
            let cid = "\(params["canvasId"] ?? params["id"] ?? "canvas_0")"
            let pos = params["position"] as? [String: Any] ?? [:]
            let w = Int((pos["width"] as? NSNumber)?.doubleValue ?? (params["width"] as? NSNumber)?.doubleValue ?? 300)
            let h = Int((pos["height"] as? NSNumber)?.doubleValue ?? (params["height"] as? NSNumber)?.doubleValue ?? 150)
            canvasManager.insertCanvas(id: cid, width: w, height: h, scale: CGFloat(snapshot.readMetrics().pixelRatio))
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "updateCanvas", "updateXWebCanvas":
            let cid = "\(params["canvasId"] ?? params["id"] ?? "canvas_0")"
            let pos = params["position"] as? [String: Any] ?? [:]
            let w = (pos["width"] as? NSNumber).map { Int($0.doubleValue) }
            let h = (pos["height"] as? NSNumber).map { Int($0.doubleValue) }
            canvasManager.updateCanvas(id: cid, width: w, height: h)
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "removeCanvas", "removeXWebCanvas":
            let cid = "\(params["canvasId"] ?? params["id"] ?? "canvas_0")"
            canvasManager.removeCanvas(id: cid)
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "drawCanvas":
            let cid = "\(params["canvasId"] ?? params["id"] ?? "canvas_0")"
            let actions = params["actions"] as? [[String: Any]] ?? []
            let reserve = (params["reserve"] as? Bool) ?? false
            _ = canvasManager.drawCanvas(id: cid, actions: actions, reserve: reserve) { src in
                #if canImport(ImageIO)
                if let res = fileSystem.resolve(src) {
                    let data: Data? = switch res {
                    case .local(let u, _): try? Data(contentsOf: u)
                    case .package(let p): Self.loadAssetDataBlocking(sessionId: session.sessionId, path: p, assetLoader: assetLoader)
                    }
                    if let data, let imgSrc = CGImageSourceCreateWithData(data as CFData, nil) {
                        return CGImageSourceCreateImageAtIndex(imgSrc, 0, nil)
                    }
                }
                #endif
                return nil
            }
            reply(#"{"errMsg":"drawCanvas:ok"}"#)
        case "canvasToTempFilePath":
            let cid = "\(params["canvasId"] ?? params["id"] ?? "canvas_0")"
            let fileType = (params["fileType"] as? String ?? "png").lowercased()
            let quality = params["quality"] as? Double ?? 0.92
            if let data = canvasManager.exportToImageData(id: cid, fileType: fileType, quality: quality) {
                let (wxPath, url) = fileSystem.makeTempPath(ext: fileType == "jpg" || fileType == "jpeg" ? "jpg" : "png")
                if (try? data.write(to: url)) != nil {
                    reply(Self.jsonString(["errMsg": "canvasToTempFilePath:ok", "tempFilePath": wxPath]))
                    return
                }
            }
            reply(#"{"errMsg":"canvasToTempFilePath:fail export error"}"#)
        case "canvasGetImageData":
            let cid = "\(params["canvasId"] ?? "canvas_0")"
            let x = params["x"] as? Int ?? 0
            let y = params["y"] as? Int ?? 0
            let w = params["width"] as? Int ?? 1
            let h = params["height"] as? Int ?? 1
            if let bytes = canvasManager.getImageData(id: cid, x: x, y: y, width: w, height: h) {
                reply(Self.jsonString(["errMsg": "canvasGetImageData:ok", "width": w, "height": h, "data": bytes.map(Int.init)]))
            } else {
                reply(#"{"errMsg":"canvasGetImageData:fail"}"#)
            }
        case "canvasPutImageData":
            let cid = "\(params["canvasId"] ?? "canvas_0")"
            let x = params["x"] as? Int ?? 0
            let y = params["y"] as? Int ?? 0
            let w = params["width"] as? Int ?? 1
            let h = params["height"] as? Int ?? 1
            let bytes = (params["data"] as? [NSNumber] ?? []).map { $0.uint8Value }
            if canvasManager.putImageData(id: cid, x: x, y: y, width: w, height: h, data: bytes) {
                reply(#"{"errMsg":"canvasPutImageData:ok"}"#)
            } else {
                reply(#"{"errMsg":"canvasPutImageData:fail"}"#)
            }

        // Video / Camera / LivePlayer / LivePusher
        case "insertVideoPlayer", "updateVideoPlayer", "removeVideoPlayer",
             "insertCamera", "updateCamera", "removeCamera",
             "insertLivePlayer", "updateLivePlayer", "removeLivePlayer",
             "insertLivePusher", "updateLivePusher", "removeLivePusher":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "operateVideoPlayer":
            let op = (params["type"] as? String ?? "").lowercased()
            let curTime = params["data"] as? Double ?? 0
            let js: String = switch op {
            case "play": "document.querySelectorAll('video').forEach(v => v.play && v.play());"
            case "pause": "document.querySelectorAll('video').forEach(v => v.pause && v.pause());"
            case "stop": "document.querySelectorAll('video').forEach(v => { if (v.pause) v.pause(); v.currentTime = 0; });"
            case "seek": "document.querySelectorAll('video').forEach(v => { v.currentTime = \(curTime); });"
            default: ""
            }
            if !js.isEmpty { currentPage?.evaluateJS(js) }
            reply(#"{"errMsg":"operateVideoPlayer:ok"}"#)
        case "operateCamera", "operateLivePlayer", "operateLivePusher":
            reply(Self.jsonString(["errMsg": "\(event):ok"]))

        // Sensors, Biometrics (SOTER), BLE, Contacts, Calendar & Sockets
        case "enableAccelerometer":
            let enable = (params["enable"] as? Bool) ?? true
            let interval = params["interval"] as? String ?? "normal"
            reply(Self.jsonString(hardwareBridge?.setAccelerometer(enable: enable, interval: interval) ?? ["errMsg": "enableAccelerometer:ok"]))
        case "enableCompass":
            let enable = (params["enable"] as? Bool) ?? true
            reply(Self.jsonString(hardwareBridge?.setCompass(enable: enable) ?? ["errMsg": "enableCompass:ok"]))
        case "enableGyroscope":
            let enable = (params["enable"] as? Bool) ?? true
            let interval = params["interval"] as? String ?? "normal"
            reply(Self.jsonString(hardwareBridge?.setGyroscope(enable: enable, interval: interval) ?? ["errMsg": "enableGyroscope:ok"]))
        case "enableDeviceMotionChange":
            let enable = (params["enable"] as? Bool) ?? true
            let interval = params["interval"] as? String ?? "normal"
            reply(Self.jsonString(hardwareBridge?.setDeviceMotion(enable: enable, interval: interval) ?? ["errMsg": "enableDeviceMotionChange:ok"]))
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
            reply(Self.jsonString(hardwareBridge?.openBluetoothAdapter() ?? ["errMsg": "openBluetoothAdapter:ok"]))
        case "closeBluetoothAdapter":
            reply(Self.jsonString(hardwareBridge?.closeBluetoothAdapter() ?? ["errMsg": "closeBluetoothAdapter:ok"]))
        case "getBluetoothAdapterState":
            reply(Self.jsonString(hardwareBridge?.getBluetoothAdapterState() ?? ["errMsg": "getBluetoothAdapterState:ok", "available": false, "discovering": false]))
        case "startBluetoothDevicesDiscovery":
            reply(Self.jsonString(hardwareBridge?.startBluetoothDevicesDiscovery() ?? ["errMsg": "startBluetoothDevicesDiscovery:ok"]))
        case "stopBluetoothDevicesDiscovery":
            reply(Self.jsonString(hardwareBridge?.stopBluetoothDevicesDiscovery() ?? ["errMsg": "stopBluetoothDevicesDiscovery:ok"]))
        case "getBluetoothDevices":
            reply(Self.jsonString(hardwareBridge?.getBluetoothDevices() ?? ["errMsg": "getBluetoothDevices:ok", "devices": []]))
        case "addPhoneContact":
            let out = await hardwareBridge?.addPhoneContact(params: params) ?? ["errMsg": "addPhoneContact:fail unsupported"]
            reply(Self.jsonString(out))
        case "addPhoneCalendar":
            let out = await hardwareBridge?.addPhoneCalendar(params: params) ?? ["errMsg": "addPhoneCalendar:fail unsupported"]
            reply(Self.jsonString(out))
        case "createUDPSocket":
            let sid = hardwareBridge?.createSocket(isUDP: true) ?? 1
            reply(Self.jsonString(["errMsg": "createUDPSocket:ok", "socketId": sid]))
        case "operateUDPSocket":
            let sid = params["socketId"] as? Int ?? 1
            let op = params["operationType"] as? String ?? ""
            reply(Self.jsonString(hardwareBridge?.operateUDPSocket(socketId: sid, operation: op, params: params) ?? ["errMsg": "operateUDPSocket:ok"]))
        case "createTCPSocket":
            let sid = hardwareBridge?.createSocket(isUDP: false) ?? 1
            reply(Self.jsonString(["errMsg": "createTCPSocket:ok", "socketId": sid]))
        case "operateTCPSocket":
            let sid = params["socketId"] as? Int ?? 1
            let op = params["operationType"] as? String ?? ""
            reply(Self.jsonString(hardwareBridge?.operateTCPSocket(socketId: sid, operation: op, params: params) ?? ["errMsg": "operateTCPSocket:ok"]))
        case "startLocalServiceDiscovery":
            let svcType = params["serviceType"] as? String ?? "_http._tcp"
            reply(Self.jsonString(hardwareBridge?.startLocalServiceDiscovery(serviceType: svcType) ?? ["errMsg": "startLocalServiceDiscovery:ok"]))
        case "stopLocalServiceDiscovery":
            reply(Self.jsonString(hardwareBridge?.stopLocalServiceDiscovery() ?? ["errMsg": "stopLocalServiceDiscovery:ok"]))

        // WeChat Ecosystem Flows
        case "shareAppMessage", "shareTimeline":
            let title = (params["title"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? session.launchInfo.displayTitle
            let desc = params["desc"] as? String ?? ""
            let path = (params["path"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? currentPage?.rawPath ?? ""
            let imgUrl = params["imageUrl"] as? String ?? ""
            state.shareRequest = MiniProgramRuntimeState.MiniProgramShareRequest(
                appId: session.launchInfo.appId,
                title: title,
                desc: desc,
                path: path,
                imageUrl: imgUrl,
                callbackId: token
            )
        case "getPrivacySetting":
            let agreed = kvStore.get(storageId: 0, key: "__privacy_agreed__")?.data == "1"
            reply(Self.jsonString([
                "errMsg": "getPrivacySetting:ok",
                "needAuthorization": !agreed,
                "privacyContractName": "《\(session.launchInfo.displayTitle)小程序隐私保护指引》"
            ]))
        case "requirePrivacyAuthorize":
            if kvStore.get(storageId: 0, key: "__privacy_agreed__")?.data == "1" {
                reply(#"{"errMsg":"requirePrivacyAuthorize:ok"}"#)
            } else {
                serviceRuntime?.subscribeHandler(event: "onNeedPrivacyAuthorization", paramsJSON: "{}", webviewId: 0)
                state.privacyPrompt = MiniProgramRuntimeState.PrivacyPromptState(
                    callbackId: token,
                    appName: session.launchInfo.displayTitle,
                    contractName: "《\(session.launchInfo.displayTitle)小程序隐私保护指引》"
                )
            }
        case "openPrivacyContract":
            state.privacyPrompt = MiniProgramRuntimeState.PrivacyPromptState(
                callbackId: token,
                appName: session.launchInfo.displayTitle,
                contractName: "《\(session.launchInfo.displayTitle)小程序隐私保护指引》"
            )
        case "chooseAddress":
            state.addressPicker = MiniProgramRuntimeState.AddressPickerState(callbackId: token)
        case "chooseInvoiceTitle":
            state.invoicePicker = MiniProgramRuntimeState.InvoicePickerState(callbackId: token)
        case "openChannelsActivity", "openChannelsUserProfile", "openChannelsLive":
            onOpenChannels?(event, params)
            reply(Self.jsonString(["errMsg": "\(event):ok"]))
        case "openCustomerServiceChat":
            reply(#"{"errMsg":"openCustomerServiceChat:ok"}"#)
        case "getWeRunData":
            reply(#"{"errMsg":"getWeRunData:fail unsupported"}"#)

        case "requestPayment", "requestOrderPayment", "requestCommonPayment":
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
            guard prep.ok,
                  let resData = prep.resultJSON.data(using: .utf8),
                  let obj = (try? JSONSerialization.jsonObject(with: resData)) as? [String: Any],
                  let uuid = obj["uuid"] as? String, !uuid.isEmpty else {
                reply(prep.resultJSON)
                return
            }
            state.paymentPrompt = MiniProgramRuntimeState.PaymentPromptState(
                callbackId: token,
                apiName: event,
                uuid: uuid,
                sessionId: (obj["sessionId"] as? String) ?? "",
                qrCodeBase64: (obj["qrCodeBase64"] as? String) ?? "",
                qrUrl: (obj["qrUrl"] as? String) ?? "",
                appName: session.launchInfo.displayTitle,
                appIconUrl: session.launchInfo.iconUrl ?? ""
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
            } else {
                // Returning fail for BizDomain sets isFetchBizDomainListError=true in WAWebview.js so bindload preserves src.
                reply(#"{"errMsg":"getAppContact:fail unsupported"}"#)
            }

        // Default: forward to Rust MMTLS bridge (login, checkSession, refreshSession, authorize, authorizeConfirm, getSetting, getUserInfo, getUserProfile, operateWXData, etc.)
        default:
            let res = await bridgeHandler(session.sessionId, event, rawParamsJSON)
            reply(res.resultJSON)
        }
    }

    // MARK: - Helpers

    private func allocatePageInstance(isFirstPage: Bool) async -> MiniProgramPageViewInstance {
        if let spare = preloadedPage {
            preloadedPage = nil
            return spare
        }
        let pageId = nextWebViewId
        nextWebViewId += 1
        let page = MiniProgramPageViewInstance(
            webviewId: pageId,
            sessionId: session.sessionId,
            appId: session.launchInfo.appId,
            accountUsername: session.launchInfo.accountUsername,
            assetLoader: assetLoader,
            fileSystem: fileSystem,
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
        guard !isTornDown, preloadedPage == nil else { return }
        let pageId = nextWebViewId
        nextWebViewId += 1
        let page = MiniProgramPageViewInstance(
            webviewId: pageId,
            sessionId: session.sessionId,
            appId: session.launchInfo.appId,
            accountUsername: session.launchInfo.accountUsername,
            assetLoader: assetLoader,
            fileSystem: fileSystem,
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
        let (vp, dpr) = currentViewportAndDPR()
        await page.preload(
            pageFrameHTML: pageFrameHTML,
            waWebviewJS: waWebviewJS,
            wxConfigDict: wxConfigDict,
            isFirstPage: false,
            viewportSize: vp,
            pixelRatio: dpr
        )
        if !isTornDown && preloadedPage == nil {
            preloadedPage = page
        } else {
            page.teardown()
        }
    }

    private func findPage(webviewId: Int) -> MiniProgramPageViewInstance? {
        allLivePages.first { $0.webviewId == webviewId }
    }

    private func fetchPageScriptPlan(route: String) async -> (subpackageRoot: String, scripts: [String]) {
        let encoded = Self.urlEncode(route)
        guard let payload = try? await assetLoader(session.sessionId, "/__dual__/page_scripts.json?path=\(encoded)"),
              let data = Data(base64Encoded: payload.bodyBase64),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return ("", [])
        }
        let sp = obj["subpackageRoot"] as? String ?? ""
        let scripts = obj["scripts"] as? [String] ?? []
        return (sp, scripts)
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
        return (mod, sepPlugins)
    }

    private func ensureSubpackageReadyIfNeeded(for route: String) async {
        let subPackages = (wxConfigDict["subPackages"] as? [[String: Any]]) ?? (wxConfigDict["subpackages"] as? [[String: Any]]) ?? []
        var matchedRoot: String?
        for sp in subPackages {
            guard let rawRoot = sp["root"] as? String else { continue }
            let clean = rawRoot.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            guard !clean.isEmpty else { continue }
            if route == clean || route.hasPrefix(clean + "/") {
                if matchedRoot == nil || clean.count > matchedRoot!.count {
                    matchedRoot = clean
                }
            }
        }
        guard let root = matchedRoot else { return }
        let modName = "/\(root)/"
        guard !loadedSubPackages.contains(modName) else { return }
        let res = await bridgeHandler(session.sessionId, "loadSubPackage", Self.jsonString(["moduleName": modName]))
        if res.ok {
            let parsed = applySubPackageBridgeResult(res.resultJSON, fallbackModuleName: modName)
            loadedSubPackages.insert(parsed.moduleName)
            snapshot.markSubPackageLoaded(parsed.moduleName)
            serviceRuntime?.subscribeHandler(
                event: "onSubPackageReady",
                paramsJSON: Self.jsonString(["moduleName": parsed.moduleName, "separatedPlugins": parsed.separatedPlugins]),
                webviewId: 0
            )
        }
    }

    private func updateNavigationUIState(route: String, rawPath: String, depth: Int) {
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
        for rawMod in packages {
            let resolvedMod = resolveSubPackageModuleName(rawMod)
            guard resolvedMod != "__APP__",
                  !loadedSubPackages.contains(resolvedMod),
                  !inFlightSubPackages.contains(resolvedMod) else { continue }
            inFlightSubPackages.insert(resolvedMod)
            let res = await bridgeHandler(session.sessionId, "loadSubPackage", Self.jsonString(["moduleName": resolvedMod]))
            inFlightSubPackages.remove(resolvedMod)
            guard !isTornDown else { return }
            if res.ok {
                let parsed = applySubPackageBridgeResult(res.resultJSON, fallbackModuleName: resolvedMod)
                loadedSubPackages.insert(parsed.moduleName)
                snapshot.markSubPackageLoaded(parsed.moduleName)
                serviceRuntime?.subscribeHandler(
                    event: "onSubPackageReady",
                    paramsJSON: Self.jsonString(["moduleName": parsed.moduleName, "separatedPlugins": parsed.separatedPlugins]),
                    webviewId: 0
                )
            }
        }
    }

    private func checkForBackgroundUpdate() async {
        guard !isTornDown else { return }
        let res = await bridgeHandler(session.sessionId, "checkUpdate", "{}")
        guard !isTornDown,
              res.ok,
              let data = res.resultJSON.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return
        }
        let hasUpdate = (obj["hasUpdate"] as? Bool) ?? false
        serviceRuntime?.subscribeHandler(
            event: "onCheckForUpdate",
            paramsJSON: Self.jsonString(["hasUpdate": hasUpdate]),
            webviewId: 0
        )
        if hasUpdate {
            serviceRuntime?.subscribeHandler(event: "onUpdateReady", paramsJSON: "{}", webviewId: 0)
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
                let kv = pair.split(separator: "=", maxSplits: 1)
                let k = String(kv[0]).removingPercentEncoding ?? String(kv[0])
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
            let sid = session.sessionId
            let bridge = bridgeHandler
            var ok = false
            Task.detached(priority: .userInitiated) {
                let res = await bridge(sid, "loadSubPackage", Self.jsonString(["moduleName": modName]))
                ok = res.ok
                sem.signal()
            }
            guard sem.wait(timeout: .now() + .seconds(15)) == .success else { return nil }
            if ok {
                snapshot.markSubPackageLoaded(modName)
                if let data = Self.loadAssetDataBlocking(sessionId: session.sessionId, path: path, assetLoader: assetLoader) {
                    return String(data: data, encoding: .utf8)
                }
            }
        }
        return nil
    }

    private nonisolated func readLibTextBlocking(name: String) -> String? {
        if let cached = MiniProgramPublicLibStore.shared.text(for: name) {
            return cached
        }
        if let data = Self.loadAssetDataBlocking(sessionId: session.sessionId, path: "/__publiclib__/\(name)", assetLoader: assetLoader),
           let text = String(data: data, encoding: .utf8), !text.isEmpty {
            return text
        }
        return Self.lazyLibShim(for: name)
    }

    private nonisolated static func lazyLibShim(for name: String) -> String {
        switch name {
        case "WACloud.js":
            return """
            var __cloudStub = {
              inited: false,
              services: {
                Gateway: function() {
                  return {
                    call: function() { return Promise.reject({ errMsg: 'cloud.Gateway:fail unsupported' }); },
                    request: function() { return Promise.reject({ errMsg: 'cloud.Gateway:fail unsupported' }); }
                  };
                }
              },
              CDN: function(url) { return url || ''; },
              CloudID: function(id) { return id || ''; },
              getCloudAPI: function() {
                var api = {
                  inited: false,
                  services: __cloudStub.services,
                  CDN: __cloudStub.CDN,
                  CloudID: __cloudStub.CloudID,
                  init: function() { api.inited = true; },
                  callFunction: function(o) { if (o && typeof o.fail === 'function') o.fail({ errMsg: 'cloud.callFunction:fail unsupported' }); return Promise.reject({ errMsg: 'cloud.callFunction:fail unsupported' }); },
                  callContainer: function(o) { if (o && typeof o.fail === 'function') o.fail({ errMsg: 'cloud.callContainer:fail unsupported' }); return Promise.reject({ errMsg: 'cloud.callContainer:fail unsupported' }); },
                  database: function() { return { collection: function() { return { get: function() { return Promise.resolve({ data: [] }); } }; } }; },
                  uploadFile: function(o) { if (o && typeof o.fail === 'function') o.fail({ errMsg: 'cloud.uploadFile:fail unsupported' }); },
                  downloadFile: function(o) { if (o && typeof o.fail === 'function') o.fail({ errMsg: 'cloud.downloadFile:fail unsupported' }); },
                  getTempFileURL: function(o) { if (o && typeof o.fail === 'function') o.fail({ errMsg: 'cloud.getTempFileURL:fail unsupported' }); },
                  Cloud: function() { return api; }
                };
                return api;
              }
            };
            globalThis.__cloudSDK__ = globalThis.__cloudSDK__ || __cloudStub;
            globalThis.__cloudSDKMain__ = globalThis.__cloudSDKMain__ || __cloudStub;
            """
        case "WARccEngineBaseFrontend.js":
            return "globalThis.__rccEngineBaseFrontend__ = globalThis.__rccEngineBaseFrontend__ || { React: {}, ReactReconciler: {} }; if (typeof module !== 'undefined') module.exports = globalThis.__rccEngineBaseFrontend__;"
        case "WAAppRccEngine.js":
            return "globalThis.__rccEngine__ = globalThis.__rccEngine__ || { initSDK: function() {} }; if (typeof module !== 'undefined') module.exports = globalThis.__rccEngine__;"
        case "WAAppAd.js":
            return """
            globalThis.AD = globalThis.AD || {
              createRewardedVideoAd: function() {
                return {
                  load: function() { return Promise.reject({ errMsg: 'ad:fail unsupported' }); },
                  show: function() { return Promise.reject({ errMsg: 'ad:fail unsupported' }); },
                  onLoad: function() {}, offLoad: function() {},
                  onError: function() {}, offError: function() {},
                  onClose: function() {}, offClose: function() {},
                  destroy: function() {}
                };
              },
              createInterstitialAd: function() {
                return {
                  load: function() { return Promise.reject({ errMsg: 'ad:fail unsupported' }); },
                  show: function() { return Promise.reject({ errMsg: 'ad:fail unsupported' }); },
                  onLoad: function() {}, offLoad: function() {},
                  onError: function() {}, offError: function() {},
                  onClose: function() {}, offClose: function() {},
                  destroy: function() {}
                };
              }
            };
            """
        case "WAMidasSDK.js":
            return "globalThis.__MidasSDK__ = globalThis.__MidasSDK__ || {}; if (typeof module !== 'undefined') module.exports = globalThis.__MidasSDK__;"
        case "WAOrderMidasSDK.js":
            return "globalThis.__OrderMidasSDK__ = globalThis.__OrderMidasSDK__ || {}; if (typeof module !== 'undefined') module.exports = globalThis.__OrderMidasSDK__;"
        case "WAIdaas.js":
            return "globalThis.__idaasSDK__ = globalThis.__idaasSDK__ || {}; if (typeof module !== 'undefined') module.exports = globalThis.__idaasSDK__;"
        case "WAProgneService.js":
            return "globalThis.__progneSDK__ = globalThis.__progneSDK__ || { startup: function() {} }; if (typeof module !== 'undefined') module.exports = globalThis.__progneSDK__;"
        case "WASplashAdFloatWindow.js":
            return "globalThis.__splashAdFloatWindowSDK__ = globalThis.__splashAdFloatWindowSDK__ || {}; if (typeof module !== 'undefined') module.exports = globalThis.__splashAdFloatWindowSDK__;"
        case "WASubAppSclEngine.js":
            return "globalThis.__sclEngine__ = globalThis.__sclEngine__ || { initScl: function() {}, registerComponent: function() {}, triggerRender: function() {}, appendStyleSheet: function() {}, getExparserElementByViewId: function() {}, setCurrentFrameView: function() {} }; if (typeof module !== 'undefined') module.exports = globalThis.__sclEngine__;"
        default:
            return "if (typeof module !== 'undefined') module.exports = module.exports || {};"
        }
    }

    private nonisolated static func loadAssetDataBlocking(
        sessionId: String,
        path: String,
        assetLoader: @escaping MiniProgramAssetLoader
    ) -> Data? {
        if Thread.isMainThread { return nil }
        let sem = DispatchSemaphore(value: 0)
        var outData: Data?
        Task.detached(priority: .userInitiated) {
            if let payload = try? await assetLoader(sessionId, path),
               let data = Data(base64Encoded: payload.bodyBase64) {
                outData = data
            }
            sem.signal()
        }
        guard sem.wait(timeout: .now() + .seconds(8)) == .success else { return nil }
        return outData
    }

    private nonisolated func buildSystemInfoDict(event: String) -> [String: Any] {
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
        let sysName = "macOS 15.0"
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
            "enableDebug": false,
            "host": ["env": "WeChat"],
            "benchmarkLevel": 1,
            "albumAuthorized": m.albumAuth,
            "cameraAuthorized": m.camAuth,
            "locationAuthorized": m.locAuth,
            "microphoneAuthorized": m.micAuth,
            "notificationAuthorized": true,
            "bluetoothEnabled": true,
            "locationEnabled": true,
            "wifiEnabled": true,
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
        let sysName = "macOS 15.0"
        let brandName = "Apple"
        let modelName = "Mac"
        #endif
        return [
            "errMsg": "\(event):ok",
            "abi": "arm64-v8a",
            "deviceAbi": "arm64-v8a",
            "benchmarkLevel": 50,
            "brand": brandName,
            "model": modelName,
            "system": sysName,
            "platform": platformName,
            "cpuType": "Apple",
            "memorySize": 6144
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
        let m = snapshot.readMetrics()
        return [
            "errMsg": "\(event):ok",
            "SDKVersion": "3.17.5",
            "enableDebug": false,
            "host": ["env": "WeChat"],
            "language": "zh_CN",
            "version": "8.0.50",
            "theme": m.theme,
            "fontSizeSetting": 16
        ]
    }

    private nonisolated func buildSystemSettingDict(event: String) -> [String: Any] {
        [
            "errMsg": "\(event):ok",
            "bluetoothEnabled": true,
            "locationEnabled": true,
            "wifiEnabled": true,
            "deviceOrientation": "portrait"
        ]
    }

    private nonisolated func buildAppAuthorizeSettingDict(event: String) -> [String: Any] {
        let m = snapshot.readMetrics()
        return [
            "errMsg": "\(event):ok",
            "albumAuthorized": m.albumAuth ? "authorized" : "denied",
            "bluetoothAuthorized": "authorized",
            "cameraAuthorized": m.camAuth ? "authorized" : "denied",
            "locationAuthorized": m.locAuth ? "authorized" : "denied",
            "locationReducedAccuracy": false,
            "microphoneAuthorized": m.micAuth ? "authorized" : "denied",
            "notificationAuthorized": "authorized",
            "notificationAlertAuthorized": "authorized",
            "notificationBadgeAuthorized": "authorized",
            "notificationSoundAuthorized": "authorized",
            "phoneCalendarAuthorized": "authorized"
        ]
    }

    private func refreshWindowMetrics(overrideViewport: CGSize? = nil) {
        let (vp, dpr) = currentViewportAndDPR()
        let effectiveVP = overrideViewport ?? vp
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
        #if canImport(AVFoundation)
        let camStatus = AVCaptureDevice.authorizationStatus(for: .video)
        let camAuth = (camStatus == .authorized || camStatus == .notDetermined)
        let micStatus = AVCaptureDevice.authorizationStatus(for: .audio)
        let micAuth = (micStatus == .authorized || micStatus == .notDetermined)
        #else
        let camAuth = true
        let micAuth = true
        #endif
        let albumStatus = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        let albumAuth = (albumStatus == .authorized || albumStatus == .limited || albumStatus == .notDetermined)
        let locAuth = locationBridge.authorizationBool() ?? true
        snapshot.setMetrics(
            viewport: effectiveVP,
            pixelRatio: dpr,
            safeTop: max(20, insets.top),
            safeBottom: insets.bottom,
            safeLeft: insets.left,
            safeRight: insets.right,
            customNav: state.navigationStyleCustom,
            tabVisible: isTabBarVisible,
            model: model,
            sysVer: sysVer,
            camAuth: camAuth,
            micAuth: micAuth,
            albumAuth: albumAuth,
            locAuth: locAuth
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

    private func readAnyPathData(_ rawPath: String) -> Data? {
        if let res = fileSystem.resolve(rawPath) {
            switch res {
            case .local(let url, _): return try? Data(contentsOf: url)
            case .package(let pkgPath):
                return Self.loadAssetDataBlocking(sessionId: session.sessionId, path: pkgPath, assetLoader: assetLoader)
            }
        }
        return nil
    }

    private func readAnyPathDataAsync(_ rawPath: String) async -> Data? {
        if let res = fileSystem.resolve(rawPath) {
            switch res {
            case .local(let url, _):
                return try? Data(contentsOf: url)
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
        var imgData: Data?
        var outPath = src
        if src.hasPrefix("http://") || src.hasPrefix("https://"), let url = URL(string: src) {
            var req = URLRequest(url: url)
            req.timeoutInterval = 15
            req.setValue(
                MiniProgramPolicy.serviceReferer(appId: session.launchInfo.appId, version: session.metadata.appVersion),
                forHTTPHeaderField: "Referer"
            )
            if let (data, _) = try? await URLSession.shared.data(for: req), !data.isEmpty {
                imgData = data
            }
        } else {
            imgData = await readAnyPathDataAsync(src)
        }
        #if canImport(ImageIO)
        if let imgData,
           let source = CGImageSourceCreateWithData(imgData as CFData, nil),
           let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
           let width = props[kCGImagePropertyPixelWidth] as? Int,
           let height = props[kCGImagePropertyPixelHeight] as? Int {
            let uti = (CGImageSourceGetType(source) as String?)?.lowercased() ?? ""
            let imgType: String
            if uti.contains("jpeg") || uti.contains("jpg") { imgType = "jpeg" }
            else if uti.contains("gif") { imgType = "gif" }
            else if uti.contains("webp") { imgType = "webp" }
            else if uti.contains("heic") { imgType = "heic" }
            else { imgType = "png" }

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
                if (try? imgData.write(to: fileURL)) != nil {
                    outPath = wxPath
                }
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

    private nonisolated static func parseMapMarkers(_ raw: Any?) -> [MiniProgramMapMarker] {
        guard let list = raw as? [[String: Any]] else { return [] }
        return list.enumerated().map { idx, item in
            let id = "\(item["id"] ?? idx)"
            let lat = (item["latitude"] as? NSNumber)?.doubleValue ?? 0
            let lon = (item["longitude"] as? NSNumber)?.doubleValue ?? 0
            let title = (item["title"] as? String) ?? ((item["callout"] as? [String: Any])?["content"] as? String) ?? ""
            return MiniProgramMapMarker(id: id, latitude: lat, longitude: lon, title: title)
        }
    }

    #if canImport(UIKit)
    private static func topViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        var cur = (scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first)?.rootViewController
        while let next = cur?.presentedViewController {
            cur = next
        }
        return cur
    }
    #endif
}
#endif
