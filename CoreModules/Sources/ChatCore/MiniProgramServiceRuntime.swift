import Foundation
import JavaScriptCore
import CoreGraphics
import Security
import os
#if canImport(Compression)
import Compression
#endif

/// The base library requests numbered chunks in pairs. Some packages put
/// all shared declarations in common.app.js and omit the per-chunk common
/// file. The matching executable must still exist in the same package.
enum MiniProgramScriptBatch {
    enum Layer: String { case service = ".appservice.js", view = ".webview.js" }

    private static func isSafeComponentStem(_ stem: String) -> Bool {
        guard !stem.isEmpty, stem.utf8.count <= 500,
              !stem.contains(":"), !stem.contains("\\"),
              !stem.utf8.contains(where: { $0 < 0x20 || $0 == 0x7f }) else {
            return false
        }
        let normalized: Substring
        if stem.hasPrefix("./") {
            normalized = stem.dropFirst(2)
        } else if stem.hasPrefix("/") {
            normalized = stem.dropFirst(1)
        } else {
            normalized = stem[...]
        }
        let segments = normalized.split(separator: "/", omittingEmptySubsequences: false)
        guard !segments.isEmpty else { return false }
        return segments.allSatisfy { seg in
            !seg.isEmpty && seg != "." && seg != ".."
                && seg.range(of: #"^[A-Za-z0-9_.@$~+-]+\z"#, options: .regularExpression) != nil
        }
    }

    private static func isOptionalPluginServiceEntry(_ path: String) -> Bool {
        guard !path.isEmpty, path.utf8.count <= 512,
              !path.contains(":"), !path.contains("\\"),
              !path.utf8.contains(where: { $0 < 0x20 || $0 == 0x7f }) else {
            return false
        }
        var trimmed = path[...]
        if trimmed.hasPrefix("./") {
            trimmed = trimmed.dropFirst(2)
        } else if trimmed.hasPrefix("/") {
            trimmed = trimmed.dropFirst(1)
        }
        let segments = trimmed.split(separator: "/", omittingEmptySubsequences: false)
        guard segments.count >= 3 else { return false }
        guard segments.allSatisfy({ seg in
            !seg.isEmpty && seg != "." && seg != ".."
                && seg.range(of: #"^[A-Za-z0-9_.@-]+\z"#, options: .regularExpression) != nil
        }) else {
            return false
        }
        let prefixTag = segments[segments.count - 3]
        let provider = segments[segments.count - 2]
        let filename = segments[segments.count - 1]
        guard prefixTag == "__plugin__" || prefixTag == "__plugins__" || prefixTag == "__extended__" else {
            return false
        }
        guard filename == "appservice.js" || filename == "app-service.js" else {
            return false
        }
        return provider.range(of: #"^[A-Za-z0-9_]{4,64}\z"#, options: .regularExpression) != nil
    }

    private static func isOptionalPluginViewFrame(_ path: String) -> Bool {
        guard !path.isEmpty, path.utf8.count <= 512,
              !path.contains(":"), !path.contains("\\"),
              !path.utf8.contains(where: { $0 < 0x20 || $0 == 0x7f }) else {
            return false
        }
        var trimmed = path[...]
        if trimmed.hasPrefix("./") {
            trimmed = trimmed.dropFirst(2)
        } else if trimmed.hasPrefix("/") {
            trimmed = trimmed.dropFirst(1)
        }
        let segments = trimmed.split(separator: "/", omittingEmptySubsequences: false)
        guard segments.count >= 3 else { return false }
        guard segments.allSatisfy({ seg in
            !seg.isEmpty && seg != "." && seg != ".."
                && seg.range(of: #"^[A-Za-z0-9_.@-]+\z"#, options: .regularExpression) != nil
        }) else {
            return false
        }
        let prefixTag = segments[segments.count - 3]
        let provider = segments[segments.count - 2]
        let filename = segments[segments.count - 1]
        guard prefixTag == "__plugin__" || prefixTag == "__plugins__" || prefixTag == "__extended__" else {
            return false
        }
        guard filename == "pageframe.js" || filename == "page-frame.js" else {
            return false
        }
        return provider.range(of: #"^[A-Za-z0-9_]{4,64}\z"#, options: .regularExpression) != nil
    }

    static func isComponentPairBatch(_ paths: [String], layer: Layer) -> Bool {
        guard (2...2048).contains(paths.count), paths.count.isMultiple(of: 2) else { return false }
        var i = 0
        while i < paths.count {
            let commonPath = paths[i]
            let execPath = paths[i + 1]
            guard commonPath.utf8.count <= 512, commonPath.hasSuffix(".common.js") else { return false }
            let stem = String(commonPath.dropLast(".common.js".count))
            guard isSafeComponentStem(stem), execPath == stem + layer.rawValue else { return false }
            i += 2
        }
        return true
    }

    static func isExpectedMissingComponentPair(_ execPath: String) -> Bool {
        var norm = execPath.trimmingCharacters(in: .whitespacesAndNewlines)
        while norm.hasPrefix("./") { norm.removeFirst(2) }
        while norm.hasPrefix("/") { norm.removeFirst() }
        if norm.hasSuffix("__COMMON__.appservice.js") || norm.hasSuffix("__COMMON__.webview.js") {
            return true
        }
        return norm.contains("__plugin__/") || norm.contains("__plugins__/")
            || norm.contains("__extended__/") || norm.contains("__wx__/")
    }

    static func resolveComponentPairs(_ paths: [String], sources: [String?], layer: Layer,
                                      loadedEntries: Set<String> = []) -> (scripts: [(String, String)], missingPairs: [String]) {
        guard isComponentPairBatch(paths, layer: layer), paths.count == sources.count else {
            return ([], paths)
        }
        var scripts: [(String, String)] = []
        var missingPairs: [String] = []
        var i = 0
        while i < paths.count {
            let commonPath = paths[i]
            let execPath = paths[i + 1]
            let commonSrc = sources[i].flatMap { $0.contains(where: { !$0.isWhitespace }) ? $0 : nil }
            let execSrc = sources[i + 1].flatMap { $0.contains(where: { !$0.isWhitespace }) ? $0 : nil }

            if let commonSrc {
                scripts.append((commonPath, commonSrc))
            }
            if let execSrc {
                scripts.append((execPath, execSrc))
            }
            if commonSrc == nil && execSrc == nil {
                if commonPath.hasSuffix("__COMMON__.common.js") {
                    let prefix = commonPath.dropLast("__COMMON__.common.js".count)
                    let root = "/" + prefix.split(separator: "/").filter { $0 != "." }.map { $0 + "/" }.joined()
                    let entry = layer == .service ? "appservice.app.js" : "webview.app.js"
                    if !(loadedEntries.contains(root + "common.app.js") && loadedEntries.contains(root + entry)) {
                        missingPairs.append(execPath)
                    }
                } else {
                    missingPairs.append(execPath)
                }
            }
            i += 2
        }
        return (scripts, missingPairs)
    }

    static func resolve(_ paths: [String], sources: [String?], layer: Layer,
                        loadedEntries: Set<String> = []) -> [(String, String)]? {
        guard (1...2048).contains(paths.count), paths.count == sources.count else { return nil }
        var result: [(String, String)] = []
        var i = 0
        while i < paths.count {
            let path = paths[i]
            if let source = sources[i], source.contains(where: { !$0.isWhitespace }) {
                result.append((path, source))
                i += 1
                continue
            }
            if layer == .view && isOptionalPluginViewFrame(path) {
                i += 1
                continue
            }
            if layer == .service && isOptionalPluginServiceEntry(path) {
                i += 1
                continue
            }
            guard sources[i] == nil, i + 1 < paths.count, path.utf8.count <= 512,
                  path.hasSuffix(".common.js") else { return nil }
            let stem = String(path.dropLast(".common.js".count))
            guard isSafeComponentStem(stem), paths[i + 1] == stem + layer.rawValue else { return nil }

            if path.hasSuffix("__COMMON__.common.js") {
                // A virtual pair represents code already registered by this package's
                // split entry. Never skip a partial pair or borrow another context's entry.
                let prefix = path.dropLast("__COMMON__.common.js".count)
                let root = "/" + prefix.split(separator: "/").filter { $0 != "." }.map { $0 + "/" }.joined()
                let entry = layer == .service ? "appservice.app.js" : "webview.app.js"
                guard sources[i + 1] == nil, loadedEntries.contains(root + "common.app.js"),
                      loadedEntries.contains(root + entry) else { return nil }
            } else {
                guard let executable = sources[i + 1], executable.contains(where: { !$0.isWhitespace })
                else { return nil }
                result.append((paths[i + 1], executable))
            }
            i += 2
        }
        return result
    }
}

/// Logic Layer host running official `WAServiceMainContext.js` + `WASubContext.js`
/// inside a shared `JavaScriptCore` `JSVirtualMachine` on a dedicated serial queue.
public final class MiniProgramServiceRuntime: @unchecked Sendable {
    public typealias SyncOrAsyncInvokeHandler = @Sendable (
        _ event: String,
        _ paramsJSON: String,
        _ callbackId: Int,
        _ reply: @escaping @Sendable (String) -> Void
    ) -> String?

    public typealias PublishToViewHandler = @Sendable (
        _ event: String,
        _ paramsJSON: String,
        _ webviewIdsJSON: String
    ) -> Void

    public typealias ReadPackageTextSync = @Sendable (_ path: String) -> String?
    public typealias ReadPackageDataSync = @Sendable (_ path: String) -> Data?
    public typealias ReadRemoteImage = @Sendable (_ url: URL) async -> Data?
    public typealias ReadLibTextSync = @Sendable (_ name: String) -> String?
    public typealias LogHandler = @Sendable (_ level: String, _ message: String) -> Void

    private let queue = DispatchQueue(label: "dev.agentwechat.miniprogram.service", qos: .userInitiated)
    private let logger = Logger(subsystem: "dev.agentwechat.xiaomei", category: "MiniProgramService")

    private struct TimerEntry {
        let callback: JSValue
        let deadline: DispatchTime
        let interval: TimeInterval?
        var timer: DispatchSourceTimer?
    }

    private var vm: JSVirtualMachine?
    private var mainContext: JSContext?
    private var subContexts: [Int: JSContext] = [:]
    private var nextContextId: Int = 2
    private var wxConfigJSON: String = "{}"
    private var subContextLibJS: String = ""
    private var timers: [Int: TimerEntry] = [:]
    private var nextTimerId: Int = 1
    private var timersPaused = false
    private var exitCheckpoint: MiniProgramExitState.Checkpoint?
    private var timerGeneration: UInt64 = 0
    private var imageLoads: [UUID:(task:Task<Void,Never>, callback:JSValue)] = [:]
    private var tornDown = false
    private var scriptFaults: UInt64 = 0
    private var reportWorkerFault: (@Sendable () -> Void)?
    private var evaluatedServiceEntries = Set<String>()
    private var contextEntries: [Int: Set<String>] = [:]
    private var failedServiceEntries = Set<String>()
    private var loadedLibraries: [Int: Set<String>] = [:]
    private var subPackageRoots: [String] = []

    private let bufferLock = NSLock()
    private var nativeBuffers: [Int: Data] = [:]
    private var nextNativeBufferId: Int = 1
    // This closure and its JS objects never leave the service queue.
    private var transferReadBuffer: JSValue?
    private var cameraBuffer: JSValue?
    private var activeFrameID: Int?
    private let graphics = MiniProgramWebGL()
    private var subContextGraphics: [Int: MiniProgramWebGL] = [:]
    private var canvasControl: JSValue?
    private var canvasSinks: [String: @Sendable (MiniProgramCanvasFrame) -> Void] = [:]
    private var deliverTCP: JSValue?
    private var transportCallbacks: [UUID: JSValue] = [:]
    private struct ReadBuffer: Sendable {
        let event: String
        let id: Int
        let offset: Int
    }

    private let onInvoke: SyncOrAsyncInvokeHandler
    private let onPublishToView: PublishToViewHandler
    private let readPackageTextSync: ReadPackageTextSync
    private let readPackageDataSync: ReadPackageDataSync?
    private let readLibTextSync: ReadLibTextSync
    private let readRemoteImage: ReadRemoteImage?
    private let workerManager: MiniProgramWorkerManager?
    private let onLog: LogHandler?

    public init(
        onInvoke: @escaping SyncOrAsyncInvokeHandler,
        onPublishToView: @escaping PublishToViewHandler,
        readPackageTextSync: @escaping ReadPackageTextSync,
        readLibTextSync: @escaping ReadLibTextSync,
        readPackageDataSync: ReadPackageDataSync? = nil,
        readRemoteImage: ReadRemoteImage? = nil,
        workerManager: MiniProgramWorkerManager? = nil,
        onLog: LogHandler? = nil
    ) {
        self.onInvoke = onInvoke
        self.onPublishToView = onPublishToView
        self.readPackageTextSync = readPackageTextSync
        self.readPackageDataSync = readPackageDataSync
        self.readRemoteImage = readRemoteImage
        self.readLibTextSync = readLibTextSync
        self.workerManager = workerManager
        self.onLog = onLog
    }

    private func bindCanvas(_ id: String, token: String, glOnly: Bool,
                            present: @escaping @Sendable (MiniProgramCanvasFrame) -> Void) -> Bool {
        guard !tornDown, canvasSinks[token] == nil,
              !glOnly || graphics.supports("webgl") || graphics.supports("webgl2"),
              canvasControl?.call(withArguments: [id, token, true, glOnly])?.toBool() == true else { return false }
        canvasSinks[token] = present
        return true
    }

    func attachCanvas(_ id: String, token: String, glOnly: Bool = false,
                      present: @escaping @Sendable (MiniProgramCanvasFrame) -> Void) async -> Bool {
        await withCheckedContinuation { continuation in
            queue.async { [weak self] in
                continuation.resume(returning: self?.bindCanvas(id, token: token, glOnly: glOnly, present: present) == true)
            }
        }
    }

    /// Desktop-mode WAWebview publishes canvasInserted without an insert*
    /// invoke. Register the backing before delivering that event, on the same
    /// queue as selector queries, so getOffScreenCanvas cannot race the link.
    func subscribeCanvas(_ id: String, token: String, glOnly: Bool, event: String, webviewId: Int,
                         paramsJSON: String, fallbackJSON: String,
                         present: @escaping @Sendable (MiniProgramCanvasFrame) -> Void, failed: @escaping @Sendable () -> Void) {
        queue.async { [weak self] in
            guard let self, !self.tornDown else { failed(); return }
            let ok = self.bindCanvas(id, token: token, glOnly: glOnly, present: present)
            if !ok { failed() }
            self.deliverEvent(event, paramsJSON: ok ? paramsJSON : fallbackJSON, webviewId: webviewId)
        }
    }

    func detachCanvas(_ id:String, token:String) {
        queue.async { [weak self] in
            guard let self, self.canvasSinks.removeValue(forKey:token) != nil else { return }
            self.canvasControl?.call(withArguments:[id,token,false])
        }
    }

    public func dispatchWorkerMessage(workerId: Int, msgJSON: String) {
        let safeLit = Self.jsStringLiteral(msgJSON)
        queue.async { [weak self] in
            guard let self, !self.tornDown else { return }
            self.mainContext?.evaluateScript("""
            (function() {
              var msg = \(safeLit);
              try { msg = JSON.parse(msg); } catch (_) {}
              if (globalThis.WeixinWorker && typeof globalThis.WeixinWorker.workerMsgHandler === 'function') {
                globalThis.WeixinWorker.workerMsgHandler(\(workerId), msg);
              }
            })();
            """)
        }
    }

    /// A worker has its own VM and serial queue. It uses the same bounded
    /// timers, buffers, WASM loader and JSAPI reply machinery, but not the UI.
    func bootWorker(id: Int, scriptPath: String, configuration: String, requiresLibrary: Bool,
                    failed: @escaping @Sendable () -> Void, runtimeError: @escaping @Sendable () -> Void,
                    post: @escaping @Sendable (String) -> Void) {
        queue.async { [weak self] in
            guard let self, !self.tornDown else { return }
            var ready = false
            defer { if !ready { failed() } }
            guard let vm = JSVirtualMachine(), let ctx = JSContext(virtualMachine:vm) else { return }
            self.vm = vm
            self.mainContext = ctx
            self.wxConfigJSON = configuration
            ctx.name = "MiniProgram:Worker#\(id)"
            self.installPolyfills(on:ctx, tag:"WORKER")
            self.installWeixinJSCore(on:ctx)
            let send: @convention(block) (String) -> Void = { data in
                if data.utf8.count <= 16 * 1024 * 1024 { post(data) }
            }
            ctx.setObject(send, forKeyedSubscript:"__nativeWorkerPostToAppService" as NSString)
            ctx.evaluateScript("""
            globalThis.__wxConfig = JSON.parse(\(Self.jsStringLiteral(configuration)));
            globalThis.workerInvokeJsApi = WeixinJSCore.invokeHandler;
            globalThis.WeixinWorker = {
              __workerId__: \(id),
              postMsgToAppService: function(msg) {
                __nativeWorkerPostToAppService(typeof msg === "string" ? msg : JSON.stringify(msg));
              }
            };
            """)
            let libs = ["WAWorker.js","WAWorkerSubContext.js"]
            let loaded = libs.compactMap { self.readLibTextSync($0) }.filter { !$0.isEmpty }
            guard loaded.count == libs.count || (!requiresLibrary && loaded.isEmpty), self.scriptFaults == 0 else { return }
            for (name,script) in zip(libs,loaded) {
                guard self.installScript(script,named:name,in:ctx) else { return }
            }
            let path = scriptPath.hasPrefix("/") ? scriptPath : "/" + scriptPath
            guard let script = self.readPackageTextSync(path) ?? self.readPackageTextSync(String(path.dropFirst())),
                  !script.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty,
                  self.installScript(script,named:path,in:ctx) else { return }
            ready = true
            self.reportWorkerFault = runtimeError
        }
    }

    func postToWorker(_ message: String) {
        guard message.utf8.count <= 16 * 1024 * 1024 else { return }
        evaluateOnMain("""
        (function(msg){
          try { msg = JSON.parse(msg); } catch (_) {}
          if (typeof WeixinWorker.appServiceMsgHandler === 'function') WeixinWorker.appServiceMsgHandler(msg);
          else if (typeof globalThis.onmessage === 'function') globalThis.onmessage({data:msg});
        })(\(Self.jsStringLiteral(message)));
        """)
    }

    @discardableResult
    public func boot(wxConfigJSON: String, serviceLibJS: String, subContextLibJS: String) async -> Bool {
        await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            queue.async { [weak self] in
                guard let self, !self.tornDown else {
                    cont.resume(returning: false)
                    return
                }
                self.wxConfigJSON = wxConfigJSON
                self.subContextLibJS = subContextLibJS
                self.subPackageRoots = Self.parseSubPackageRoots(from: wxConfigJSON)

                let vm = JSVirtualMachine()!
                self.vm = vm
                let main = JSContext(virtualMachine: vm)!
                main.name = "MiniProgram:MainContext"
                self.mainContext = main
                self.installPolyfills(on: main, tag: "MAIN")
                self.installWeixinJSCore(on: main)
                self.installTCP(in:main)
                let jsContextBridge = self.makeWeixinJSContextBridge()
                main.setObject(jsContextBridge, forKeyedSubscript: "WeixinJSContext" as NSString)

                main.evaluateScript("globalThis.__wxConfig = \(wxConfigJSON);")
                guard self.installScript(serviceLibJS, named: "WAServiceMainContext.js", in: main) else {
                    cont.resume(returning: false)
                    return
                }
                let bridgeReady = main.evaluateScript("""
                    typeof WeixinJSBridge === 'object' &&
                    typeof WeixinJSBridge.subscribeHandler === 'function' &&
                    typeof WeixinJSBridge.invokeCallbackHandler === 'function'
                    """)?.toBool() == true
                cont.resume(returning: bridgeReady)
            }
        }
    }

    /// publicLib can catch a failed evaluateScriptFile and still emit a route.
    /// Check the underlying script result on the JS queue, not console text.
    func packageState(root: String, lazy: Bool) async -> Bool? {
        await withCheckedContinuation { continuation in
            queue.async { [weak self] in
                guard let self, !self.tornDown else { continuation.resume(returning:false); return }
                let root = root.trimmingCharacters(in:CharacterSet(charactersIn:"/"))
                let prefix = root.isEmpty || root == "__APP__" ? "/" : "/\(root)/"
                let classic = prefix + "app-service.js"
                let modular = [prefix + "common.app.js",prefix + "appservice.app.js"]
                let paths = lazy ? modular : [classic]
                if !self.failedServiceEntries.isDisjoint(with:paths) { continuation.resume(returning:false) }
                else if self.evaluatedServiceEntries.isSuperset(of:paths) { continuation.resume(returning:true) }
                else { continuation.resume(returning:nil) }
            }
        }
    }

    private static func parseSubPackageRoots(from wxConfigJSON: String) -> [String] {
        guard let data = wxConfigJSON.data(using: .utf8),
              let cfg = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return []
        }
        let spList = (cfg["subPackages"] as? [[String: Any]]) ?? (cfg["subpackages"] as? [[String: Any]]) ?? []
        var seen = Set<String>()
        var roots: [String] = []
        for item in spList {
            guard let raw = item["root"] as? String else { continue }
            let trimmed = raw.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            if !trimmed.isEmpty, seen.insert(trimmed).inserted {
                roots.append(trimmed)
            }
        }
        return roots.sorted { $0.count > $1.count }
    }

    private static func canonicalEntryPath(_ name: String) -> String? {
        guard ["app-service.js", "common.app.js", "appservice.app.js"].contains((name as NSString).lastPathComponent) else {
            return nil
        }
        return "/" + name.split(separator: "/").filter { $0 != "." }.joined(separator: "/")
    }

    private func ensureSubPackageEntriesLoaded(for paths: [String], context ctxId: Int, target: JSContext) {
        guard !subPackageRoots.isEmpty else { return }
        var matchedRoots: [String] = []
        var seen = Set<String>()
        for rawPath in paths {
            var trimmed = rawPath.trimmingCharacters(in: .whitespacesAndNewlines)
            while trimmed.hasPrefix("./") { trimmed.removeFirst(2) }
            while trimmed.hasPrefix("/") { trimmed.removeFirst() }
            if let root = subPackageRoots.first(where: { trimmed == $0 || trimmed.hasPrefix($0 + "/") }),
               seen.insert(root).inserted {
                matchedRoots.append(root)
            }
        }
        for root in matchedRoots {
            let prefix = "/\(root)/"
            let loaded = contextEntries[ctxId] ?? []
            let classic = prefix + "app-service.js"
            let splitCommon = prefix + "common.app.js"
            let splitApp = prefix + "appservice.app.js"
            if loaded.contains(classic) || (loaded.contains(splitCommon) && loaded.contains(splitApp)) {
                continue
            }
            if let commonCode = readPackageTextSync(splitCommon),
               commonCode.contains(where: { !$0.isWhitespace }),
               let appCode = readPackageTextSync(splitApp),
               appCode.contains(where: { !$0.isWhitespace }) {
                if !loaded.contains(splitCommon) {
                    let ok = installScript(commonCode, named: splitCommon, in: target)
                    recordEntry(splitCommon, context: ctxId, success: ok)
                }
                if !(contextEntries[ctxId]?.contains(splitApp) ?? false) {
                    let ok = installScript(appCode, named: splitApp, in: target)
                    recordEntry(splitApp, context: ctxId, success: ok)
                }
            } else if let classicCode = readPackageTextSync(classic),
                      classicCode.contains(where: { !$0.isWhitespace }) {
                let ok = installScript(classicCode, named: classic, in: target)
                recordEntry(classic, context: ctxId, success: ok)
            }
        }
    }

    private func recordEntry(_ name: String, context: Int, success: Bool) {
        guard ["app-service.js","common.app.js","appservice.app.js"].contains((name as NSString).lastPathComponent) else { return }
        let path = "/" + name.split(separator:"/").filter { $0 != "." }.joined(separator:"/")
        if success {
            evaluatedServiceEntries.insert(path)
            contextEntries[context, default: []].insert(path)
        } else {
            failedServiceEntries.insert(path)
            contextEntries[context]?.remove(path)
        }
    }

    /// Serialize lifecycle messages and timer changes on the owning JS queue.
    /// No timer fires between hide and the next show. A missed interval does
    /// not generate a burst of catch-up callbacks on a new foreground lease.
    func setApplicationHidden(_ hidden: Bool, paramsJSON: String,
                              checkpoint: MiniProgramExitState.Checkpoint? = nil,
                              afterHide: (@Sendable () -> Void)? = nil) {
        queue.async { [weak self] in
            guard let self, !self.tornDown, hidden != self.timersPaused else { return }
            if hidden {
                self.timersPaused = true
                self.timerGeneration &+= 1
                for id in Array(self.timers.keys) {
                    self.timers[id]?.timer?.cancel()
                    self.timers[id]?.timer = nil
                }
            }
            // Update the worker admission gate before user callbacks: a
            // worker created directly in onShow belongs to this foreground.
            self.workerManager?.setApplicationHidden(hidden, paramsJSON: paramsJSON)
            self.exitCheckpoint = hidden ? checkpoint : nil
            defer { self.exitCheckpoint = nil }
            if let ctx = self.mainContext,
               ctx.evaluateScript("typeof WeixinJSBridge !== 'undefined' && typeof WeixinJSBridge.subscribeHandler === 'function'")?.toBool() == true {
                self.deliverEvent(hidden ? "onAppEnterBackground" : "onAppEnterForeground",
                                  paramsJSON: paramsJSON, webviewId: 0)
            }
            if hidden {
                checkpoint?.discardObsoleteRecord()
                afterHide?()
            } else {
                self.timersPaused = false
                let pending = self.timers.sorted {
                    if $0.value.deadline == $1.value.deadline { return $0.key < $1.key }
                    return $0.value.deadline < $1.value.deadline
                }
                for (id, _) in pending { self.armTimer(id) }
            }
        }
    }

    private func armTimer(_ id: Int) {
        guard !timersPaused, !tornDown, var entry = timers[id], entry.timer == nil else { return }
        let source = DispatchSource.makeTimerSource(queue: queue)
        let generation = timerGeneration
        if let interval = entry.interval {
            source.schedule(deadline: .now() + interval, repeating: interval)
        } else {
            source.schedule(deadline: max(.now(), entry.deadline))
        }
        source.setEventHandler { [weak self] in
            guard let self, !self.tornDown, !self.timersPaused, self.timerGeneration == generation,
                  let active = self.timers[id] else { return }
            if active.interval == nil { self.timers.removeValue(forKey: id)?.timer?.cancel() }
            active.callback.call(withArguments: [])
        }
        entry.timer = source
        timers[id] = entry
        source.resume()
    }

    public func subscribeHandler(event: String, paramsJSON: String, webviewId: Int = 0) {
        queue.async { [weak self] in
            self?.deliverEvent(event, paramsJSON: paramsJSON, webviewId: webviewId)
        }
    }

    private func deliverEvent(_ event: String, paramsJSON: String, webviewId: Int) {
        guard !tornDown, let main = mainContext else { return }
        if event.hasPrefix("onTCPSocket"),
           deliverTCP?.call(withArguments: [event, paramsJSON])?.toBool() == true { return }
        let evLit = Self.jsStringLiteral(event)
        let body = paramsJSON.isEmpty ? "{}" : paramsJSON
        main.evaluateScript("WeixinJSBridge.subscribeHandler(\(evLit), \(body), \(webviewId));")
    }

    public func invokeCallbackHandler(callbackId: Int, resultJSON: String) {
        invokeCallbackHandler(callbackId: callbackId, resultJSON: resultJSON, target: nil)
    }

    private func invokeCallbackHandler(callbackId: Int, resultJSON: String, target: ReadBuffer?) {
        guard callbackId > 0 else { return }
        queue.async { [weak self] in
            guard let self, !self.tornDown, let main = self.mainContext else { return }
            let value = self.finishRead(resultJSON, target)
            let body = value.isEmpty ? "{}" : value
            main.evaluateScript("WeixinJSBridge.invokeCallbackHandler(\(callbackId), \(body));")
        }
    }

    public func evaluateOnMain(_ script: String) {
        queue.async { [weak self] in
            guard let self, !self.tornDown, let main = self.mainContext else { return }
            main.evaluateScript(script)
        }
    }

    public func performAfterCurrentTurn(_ work: @escaping @Sendable () -> Void) {
        queue.async { [weak self] in
            guard let self, !self.tornDown else { return }
            work()
        }
    }

    public func teardown() {
        queue.async { [weak self] in
            guard let self else { return }
            self.tornDown = true
            self.reportWorkerFault = nil
            for (_, entry) in self.timers {
                entry.timer?.cancel()
            }
            self.timers.removeAll()
            self.imageLoads.values.forEach { $0.task.cancel() }
            self.imageLoads.removeAll()
            self.loadedLibraries.removeAll()
            self.contextEntries.removeAll()
            if let id = self.activeFrameID { self.clearFrames(id) }
            self.cameraBuffer = nil
            self.transferReadBuffer = nil
            self.canvasSinks.removeAll()
            self.canvasControl = nil
            self.graphics.shutdown()
            self.subContextGraphics.values.forEach { $0.shutdown() }
            self.subContextGraphics.removeAll()
            self.deliverTCP = nil
            self.transportCallbacks.removeAll()
            self.bufferLock.withLock { self.nativeBuffers.removeAll() }
            for (_, sub) in self.subContexts {
                sub.exceptionHandler = nil
                sub.globalObject.deleteProperty("WeixinJSContext")
                sub.globalObject.deleteProperty("WeixinJSCore")
            }
            self.subContexts.removeAll()
            self.mainContext?.exceptionHandler = nil
            self.mainContext?.globalObject.deleteProperty("WeixinJSContext")
            self.mainContext?.globalObject.deleteProperty("WeixinJSCore")
            self.mainContext = nil
            self.vm = nil
        }
    }

    // On iOS createTCPSocket constructs NativeGlobal.TCP rather than the JSAPI
    // driver. Route it through the same scoped, domain-checked host operations.
    // It never opens an additional listener or grants HTTP hosts raw access.
    private func installTCP(in context:JSContext) {
        let call: @convention(block) (String,String,JSValue) -> Bool = { [weak self] event, body, callback in
            guard let self, !self.tornDown, self.transportCallbacks.count < 128,
                  ["createTCPSocket","connectTCPSocket","sendTCPSocketMessage","closeTCPSocket"].contains(event),
                  body.utf8.count <= 2*1024*1024 else { return false }
            let token = UUID()
            self.transportCallbacks[token] = callback
            let complete: @Sendable (String)->Void = { [weak self] json in
                self?.queue.async { [weak self] in
                    guard let self, !self.tornDown, let reply = self.transportCallbacks.removeValue(forKey:token) else { return }
                    reply.call(withArguments:[json])
                }
            }
            if let raw = self.onInvoke(event,body,0,complete) { complete(raw) }
            return true
        }
        context.setObject(call,forKeyedSubscript:"__ltTCP" as NSString)
        deliverTCP = context.evaluateScript(Self.tcpBinding)
        context.globalObject.deleteProperty("__ltTCP")
    }

    private static let tcpBinding = #"""
    (function(call,host,decode,encode){
      const active=new Map();
      let next=0x30000000;
      function emit(sock,event,body){
        const fn=sock["on"+event];if(typeof fn==="function")fn.call(sock,body)
      }
      function invoke(sock,event,args,done){
        const ok=call(event,JSON.stringify(Object.assign({id:sock._id},args)),json=>{
          const r=JSON.parse(json);
          if(!active.has(sock._id))return;
          if(r.errMsg!==event+":ok"){
            if(event==="createTCPSocket"||event==="closeTCPSocket")active.delete(sock._id);
            emit(sock,"error",{errMsg:r.errMsg,errCode:-1});return
          }
          if(done)done(r)
        });
        if(!ok){
          if(event==="createTCPSocket")active.delete(sock._id);
          throw new Error("socket queue unavailable")
        }
      }
      host.TCP=class TCP {
        constructor(){
          if(active.size>=20)throw new Error("socket limit reached");
          this._id=++next;active.set(this._id,this);this._pending=[];
          invoke(this,"createTCPSocket",{},()=>{
            const work=this._pending;this._pending=null;for(const fn of work)fn()
          })
        }
        _run(fn){
          if(!active.has(this._id)||this._closed)throw new Error("socket closed");
          if(!this._pending)return fn();
          if(this._pending.length>=8)throw new Error("socket pending");
          this._pending.push(fn)
        }
        connect({address,port,timeout,tcpNoDelay}){
          this._run(()=>invoke(this,"connectTCPSocket",{address,port,timeout,tcpNoDelay}))
        }
        send({message}){
          let args;
          if(typeof message==="string"){if(message.length>1048576)throw new RangeError("message too large");args={message}}
          else {
            if(Object.prototype.toString.call(message)!=="[object ArrayBuffer]"||message.byteLength>1048576)
              throw new TypeError("invalid message");
            const b=new Uint8Array(message),parts=[];
            for(let i=0;i<b.length;i+=16384)parts.push(String.fromCharCode(...b.subarray(i,i+16384)));
            args={base64:encode(parts.join(""))}
          }
          this._run(()=>invoke(this,"sendTCPSocketMessage",args))
        }
        close(){
          if(this._closed)return;
          this._run(()=>invoke(this,"closeTCPSocket",{}));this._closed=true
        }
      };
      return function(name,json){
        const payload=JSON.parse(json), id=payload.id, sock=active.get(id);
        if(!sock)return false;
        const event=name.slice("onTCPSocket".length).toLowerCase();
        if(event==="close")active.delete(id);
        if(event==="message"){
          const text=payload.__nativeBuffers__?.find(item=>item.key==="message")?.base64;
          if(!text)return true;
          const raw=decode(text), data=new Uint8Array(raw.length);
          for(let i=0;i<data.length;i++)data[i]=raw.charCodeAt(i);
          delete payload.__nativeBuffers__;payload.message=data.buffer;payload.size=raw.length
        }
        emit(sock,event,payload);
        return true
      }
    })(__ltTCP,NativeGlobal,atob,btoa)
    """#

    // MARK: - Context Setup

    private func finishRead(_ result: String, _ target: ReadBuffer?) -> String {
        guard let target, var object = try? JSONSerialization.jsonObject(with: Data(result.utf8)) as? [String:Any],
              object["errMsg"] as? String == target.event + ":ok" else { return result }
        guard let rows = object.removeValue(forKey:"__nativeBuffers__") as? [[String:Any]],
              let bytes = rows.first(where: { $0["key"] as? String == "arrayBuffer" })?["base64"] as? String,
              transferReadBuffer?.call(withArguments:[target.id,target.offset,bytes])?.toBool() == true,
              let data = try? JSONSerialization.data(withJSONObject:object) else {
            return #"{"errMsg":"\#(target.event):fail invalid arrayBuffer"}"#
        }
        return String(decoding:data, as:UTF8.self)
    }

    func registerFrames(_ frames: MiniProgramCameraFrames) async -> Bool {
        await withCheckedContinuation { reply in
            queue.async { [weak self] in
                guard let self, !self.tornDown, self.activeFrameID == nil, frames.active,
                    let value = self.cameraBuffer?.call(withArguments: ["open", frames.id, frames.size.count]),
                    value.toBool()
                else { reply.resume(returning: false); return }
                self.activeFrameID = frames.id
                reply.resume(returning: true)
            }
        }
    }

    func deliverFrame(_ frames: MiniProgramCameraFrames, pixels: Data, completion: @escaping @Sendable () -> Void) {
        queue.async { [weak self] in
            defer { completion() }
            guard let self, !self.tornDown, frames.active, self.activeFrameID == frames.id,
                let ctx = self.mainContext, let view = self.cameraBuffer?.call(withArguments: ["read", frames.id]),
                let buffer = view.jsValueRef,
                JSObjectGetArrayBufferByteLength(ctx.jsGlobalContextRef, buffer, nil) == pixels.count,
                let ptr = JSObjectGetArrayBufferBytesPtr(ctx.jsGlobalContextRef, buffer, nil)
            else { return }
            // The only write is on the owning JS queue, with no intervening
            // calls into the VM while the borrowed pointer is in use.
            pixels.copyBytes(to: ptr.assumingMemoryBound(to: UInt8.self), count: pixels.count)
            if frames.active { self.deliverEvent("onCameraFrame", paramsJSON: "{}", webviewId: frames.pageId) }
        }
    }

    private func clearFrames(_ id: Int) {
        guard activeFrameID == id else { return }
        activeFrameID = nil
        _ = cameraBuffer?.call(withArguments: ["close", id])
    }

    func releaseFrames(_ id: Int) { queue.async { [weak self] in self?.clearFrames(id) } }

    private func installWeixinJSCore(on ctx: JSContext) {
        // iOS publicLib returns the original ArrayBuffer to the caller. It is
        // registered via trace() and must be filled BEFORE success/untrace.
        transferReadBuffer = ctx.evaluateScript("""
        (function(decode, Bytes) {
          const slots = new Map(); let next = 1;
          globalThis.WeixinArrayBuffer = {
            trace(buffer) {
              if (slots.size >= 128 || !buffer || !Number.isInteger(buffer.byteLength)) return -1;
              const id = next++; slots.set(id,buffer); return id;
            },
            getTraceBuffer(id) { return slots.get(id); },
            untrace(id) { slots.delete(id); }
          };
          return function(id,offset,base64) {
            const buf=slots.get(id);
            if (arguments.length===1) return buf ? buf.byteLength : -1;
            if (!buf) return false;
            try {
              const source=decode(base64);
              const bytes=new Bytes(buf,offset,source.length);
              for (let i=0;i<source.length;++i) bytes[i]=source.charCodeAt(i);
              return true;
            } catch (_) { return false; }
          };
        })(atob,Uint8Array)
        """)
        cameraBuffer = ctx.evaluateScript("""
        (function(host,Buffer,Bytes){
          let id,slot;
          host.get=key=>id===key?slot:undefined;
          return function(op,key,size){
            if(op==="open"){
              if(slot||!Number.isInteger(size)||size<4||size>1228800)return false;
              slot=new Buffer(size);id=key;return true
            }
            if(key!==id||!slot)return null;
            if(op==="read")return slot;
            if(op==="close"){
              try{new Bytes(slot).fill(0)}finally{slot=undefined;id=undefined}
            }
          }
        })(WeixinArrayBuffer,ArrayBuffer,Uint8Array)
        """)
        let jsCore = JSValue(newObjectIn: ctx)!
        let invokeFn: @convention(block) (JSValue, JSValue, JSValue) -> Any? = { [weak self] evVal, paramsVal, cbVal in
            guard let self, !self.tornDown else { return nil }
            let event = evVal.isString ? (evVal.toString() ?? "") : ""
            let paramsStr: String = {
                if paramsVal.isString { return paramsVal.toString() ?? "{}" }
                if paramsVal.isObject,
                   let obj = paramsVal.toObject(),
                   JSONSerialization.isValidJSONObject(obj),
                   let data = try? JSONSerialization.data(withJSONObject: obj),
                   let s = String(data: data, encoding: .utf8) {
                    return s
                }
                return "{}"
            }()
            let cbId = cbVal.isNumber ? Int(cbVal.toInt32()) : 0
            if event == "platformCanIUse",
               let obj = try? JSONSerialization.jsonObject(with: Data(paramsStr.utf8)) as? [String:Any],
               let schema = obj["schema"] as? String,
               let type = ["webgl","webgl2"].first(where: {
                   schema == "canvas.type.\($0)" || schema == "createOffscreenCanvas.object.type.\($0)"
               }) {
                return #"{"errMsg":"platformCanIUse:ok","result":\#(self.graphics.supports(type))}"#
            }
            var arguments = paramsStr
            var target: ReadBuffer?
            if event == "read" || event == "readSync",
               var object = try? JSONSerialization.jsonObject(with:Data(paramsStr.utf8)) as? [String:Any],
               let id = object["arrayBufferId"] as? Int {
                object["bufferCapacity"] = Int(self.transferReadBuffer?.call(withArguments:[id])?.toInt32() ?? -1)
                target = ReadBuffer(event:event, id:id, offset:object["offset"] as? Int ?? 0)
                if let data = try? JSONSerialization.data(withJSONObject:object) { arguments = String(decoding:data,as:UTF8.self) }
            }
            let sync = self.onInvoke(event, arguments, cbId) { [weak self, target] replyJSON in
                self?.invokeCallbackHandler(callbackId: cbId, resultJSON: replyJSON, target:target)
            }
            return sync.map { self.finishRead($0, target) }
        }
        let publishFn: @convention(block) (JSValue, JSValue, JSValue) -> Void = { [weak self] evVal, paramsVal, wvVal in
            guard let self, !self.tornDown else { return }
            let event = evVal.isString ? (evVal.toString() ?? "") : ""
            let paramsStr = paramsVal.isString ? (paramsVal.toString() ?? "{}") : "{}"
            let wvStr = wvVal.isString ? (wvVal.toString() ?? "[]") : "[]"
            if let checkpoint = self.exitCheckpoint,
               let ack = checkpoint.capture(event: event, body: paramsStr, targets: wvStr) {
                self.subscribeHandler(event: "custom_event_callbackWebviewMethod",
                                      paramsJSON: ack, webviewId: checkpoint.page)
                return
            }
            self.onPublishToView(event, paramsStr, wvStr)
        }
        jsCore.setObject(invokeFn, forKeyedSubscript: "invokeHandler" as NSString)
        jsCore.setObject(publishFn, forKeyedSubscript: "publishHandler" as NSString)
        let getBufIdFn: @convention(block) () -> Int = { [weak self] in
            guard let self else { return 0 }
            self.bufferLock.lock()
            let bid = self.nextNativeBufferId
            self.nextNativeBufferId += 1
            self.bufferLock.unlock()
            return bid
        }
        let setBufFn: @convention(block) (Int, JSValue) -> Void = { [weak self] bid, val in
            guard let self else { return }
            let data: Data
            if val.isString, let d = Data(base64Encoded: val.toString() ?? "") {
                data = d
            } else if let arr = val.toArray() as? [NSNumber] {
                data = Data(arr.map { $0.uint8Value })
            } else {
                data = Data()
            }
            self.bufferLock.lock()
            self.nativeBuffers[bid] = data
            self.bufferLock.unlock()
        }
        let getBufFn: @convention(block) (Int) -> [UInt8] = { [weak self] bid in
            guard let self else { return [] }
            self.bufferLock.lock()
            let d = self.nativeBuffers.removeValue(forKey:bid) ?? Data()
            self.bufferLock.unlock()
            return Array(d)
        }
        jsCore.setObject(getBufIdFn, forKeyedSubscript: "getNativeBufferId" as NSString)
        jsCore.setObject(setBufFn, forKeyedSubscript: "setNativeBuffer" as NSString)
        jsCore.setObject(getBufFn, forKeyedSubscript: "getNativeBuffer" as NSString)
        ctx.setObject(jsCore, forKeyedSubscript: "WeixinJSCore" as NSString)
    }

    // publicLib 3.17.5 can call the RCC factory directly, without loading
    // WAAppAd or checking canIUse. Keep the error API usable in either path.
    static let unavailableAdFactory = #"""
        function create() {
            var listeners = new Set(), closed = false;
            function fail() {
                var err = {errMsg:'ad:fail advertising SDK unavailable'};
                if (!closed) listeners.forEach(function(fn){ try { fn(err); } catch (_) {} });
                var pending=Promise.reject(err);
                // Some callers register only onError and ignore the promise.
                pending.catch(function(){});
                return pending;
            }
            return {load:fail, show:fail, hide:function(){},
                onError:function(f){ if (typeof f === 'function') listeners.add(f); },
                offError:function(f){ if(f)listeners.delete(f);else listeners.clear(); },
                onLoad:function(){}, offLoad:function(){}, onClose:function(){}, offClose:function(){},
                destroy:function(){closed=true;listeners.clear();}};
        }
        """#

    private func makeWeixinJSContextBridge() -> JSValue {
        let ctx = mainContext!
        let bridge = JSValue(newObjectIn: ctx)!
        bridge.setObject(false, forKeyedSubscript: "async" as NSString)
        bridge.setObject(1, forKeyedSubscript: "mainContextId" as NSString)
        // Never strongly capture JSValue inside Objective-C blocks attached to that JSValue,
        // or ARC <-> JSC forms an uncollectable cycle retaining the entire JSVirtualMachine.
        let weakBridge = JSManagedValue(value: bridge)

        let allocFn: @convention(block) (JSValue) -> Int = { [weak self] nameVal in
            guard let self, !self.tornDown, let vm = self.vm,
                  let liveBridge = weakBridge?.value ?? self.mainContext?.objectForKeyedSubscript("WeixinJSContext"),
                  !liveBridge.isUndefined else { return -1 }
            let id = self.nextContextId
            self.nextContextId += 1
            let sub = JSContext(virtualMachine: vm)!
            let name = nameVal.isString ? (nameVal.toString() ?? "subContext") : "subContext"
            sub.name = "MiniProgram:\(name)#\(id)"
            self.subContexts[id] = sub
            self.installPolyfills(on: sub, tag: "SUB-\(id)", subContextId: id)
            sub.setObject(liveBridge, forKeyedSubscript: "WeixinJSContext" as NSString)
            sub.setObject(id, forKeyedSubscript: "WeixinJSContextId" as NSString)
            sub.evaluateScript("globalThis.__wxConfig = \(self.wxConfigJSON);")
            if !self.subContextLibJS.isEmpty {
                guard self.installScript(self.subContextLibJS, named: "WASubContext.js", in: sub) else {
                    self.subContexts.removeValue(forKey: id)
                    self.subContextGraphics.removeValue(forKey: id)?.shutdown()
                    return -1
                }
            }
            if self.wxConfigJSON.contains(#""restartStrategy""#) {
                sub.evaluateScript(MiniProgramExitState.legacyPageAdapter)
            }
            if !MiniProgramPublicLibStore.shared.supportsRewardedVideo {
                sub.evaluateScript(#"""
                (function(wx) {
                    if (!wx) return;
                    var api = Object.getOwnPropertyDescriptor(wx, 'createRewardedVideoAd');
                    if (!api || !api.configurable) return;
                    \#(Self.unavailableAdFactory)
                    Object.defineProperty(wx, 'createRewardedVideoAd', {
                        value: create, configurable: true, enumerable: api.enumerable, writable: true
                    });
                })(globalThis.wx);
                """#)
            }
            return id
        }

        let allocEmptyFn: @convention(block) (JSValue) -> Int = { [weak self] nameVal in
            guard let self, !self.tornDown, let vm = self.vm,
                  let liveBridge = weakBridge?.value ?? self.mainContext?.objectForKeyedSubscript("WeixinJSContext"),
                  !liveBridge.isUndefined else { return -1 }
            let id = self.nextContextId
            self.nextContextId += 1
            let sub = JSContext(virtualMachine: vm)!
            let name = nameVal.isString ? (nameVal.toString() ?? "empty") : "empty"
            sub.name = "MiniProgram:\(name)#\(id)"
            self.subContexts[id] = sub
            self.installPolyfills(on: sub, tag: "SUB-\(id)", subContextId: id)
            sub.setObject(liveBridge, forKeyedSubscript: "WeixinJSContext" as NSString)
            sub.setObject(id, forKeyedSubscript: "WeixinJSContextId" as NSString)
            sub.evaluateScript("globalThis.__wxConfig = \(self.wxConfigJSON);")
            return id
        }

        let evalFileFn: @convention(block) (Int, JSValue) -> Int = { [weak self] ctxId, pathVal in
            guard let self, !self.tornDown,
                  let target = self.contextFor(id: ctxId),
                  let path = pathVal.toString() else { return 0 }
            if let canonical = Self.canonicalEntryPath(path),
               self.contextEntries[ctxId]?.contains(canonical) == true {
                return 1
            }
            guard let code = self.readPackageTextSync(path), code.contains(where: { !$0.isWhitespace }) else {
                self.onLog?("warn", "[evalFile] missing script: \(path.prefix(160))")
                self.recordEntry(path, context: ctxId, success: false)
                return 0
            }
            let success = self.installScript(code, named: path, in: target)
            self.recordEntry(path, context: ctxId, success: success)
            return success ? 1 : 0
        }

        let loadJsFilesFn: @convention(block) (Int, JSValue, JSValue) -> Int = { [weak self] ctxId, pathsVal, _ in
            guard let self, !self.tornDown,
                  let target = self.contextFor(id: ctxId),
                  let json = pathsVal.toString(),
                  let data = json.data(using: .utf8),
                  let paths = (try? JSONSerialization.jsonObject(with: data)) as? [String] else {
                return 0
            }
            guard !paths.isEmpty, paths.count <= 2048 else { return 0 }
            let sources = paths.map { self.readPackageTextSync($0) }
            if MiniProgramScriptBatch.isComponentPairBatch(paths, layer: .service) {
                self.ensureSubPackageEntriesLoaded(for: paths, context: ctxId, target: target)
                let resolved = MiniProgramScriptBatch.resolveComponentPairs(
                    paths, sources: sources, layer: .service, loadedEntries: self.contextEntries[ctxId] ?? []
                )
                let unexpectedMissing = resolved.missingPairs.filter {
                    !MiniProgramScriptBatch.isExpectedMissingComponentPair($0)
                }
                if !unexpectedMissing.isEmpty {
                    self.onLog?("warn", "[loadJsFiles] skipped missing components: \(unexpectedMissing.prefix(6).joined(separator: ", "))")
                }
                if resolved.scripts.isEmpty && !resolved.missingPairs.isEmpty {
                    return 0
                }
                for (path, code) in resolved.scripts {
                    if let canonical = Self.canonicalEntryPath(path),
                       self.contextEntries[ctxId]?.contains(canonical) == true {
                        continue
                    }
                    let success = self.installScript(code, named: path, in: target)
                    self.recordEntry(path, context: ctxId, success: success)
                    guard success else { return 0 }
                }
                return 1
            }

            let loadedSet = self.contextEntries[ctxId] ?? []
            if paths.allSatisfy({ p in
                if let canonical = Self.canonicalEntryPath(p) {
                    return loadedSet.contains(canonical)
                }
                return false
            }) {
                return 1
            }

            // Resolve the complete batch before executing any script.
            guard let scripts = MiniProgramScriptBatch.resolve(
                paths, sources: sources, layer: .service, loadedEntries: loadedSet
            ) else {
                self.onLog?("warn", "[loadJsFiles] batch resolve failed: \(paths.prefix(6).joined(separator: ", "))")
                paths.forEach { self.recordEntry($0, context: ctxId, success: false) }
                return 0
            }
            for (path, code) in scripts {
                if let canonical = Self.canonicalEntryPath(path),
                   self.contextEntries[ctxId]?.contains(canonical) == true {
                    continue
                }
                let success = self.installScript(code, named: path, in: target)
                self.recordEntry(path, context: ctxId, success: success)
                guard success else { return 0 }
            }
            return 1
        }

        let loadLibFilesFn: @convention(block) (Int, JSValue) -> Int = { [weak self] ctxId, pathsVal in
            guard let self, !self.tornDown,
                  let target = self.contextFor(id: ctxId),
                  let json = pathsVal.toString(),
                  let data = json.data(using: .utf8),
                  let paths = (try? JSONSerialization.jsonObject(with: data)) as? [String] else {
                return 0
            }
            guard !paths.isEmpty, paths.count <= 64 else { return 0 }
            var scripts: [(String, String)] = []
            for item in paths {
                guard let name = MiniProgramPublicLibStore.normalizedName(item) else { return 0 }
                if self.loadedLibraries[ctxId]?.contains(name) == true { continue }
                guard let code = self.readLibTextSync(name), !code.isEmpty else { return 0 }
                scripts.append((name, code))
            }
            for (name, code) in scripts {
                if ctxId != 1 && name == "WACloud.js", let main = self.mainContext {
                    if self.loadedLibraries[1]?.contains(name) != true {
                        guard self.installScript(code, named: name, in: main) else { return 0 }
                        self.loadedLibraries[1, default: []].insert(name)
                    }
                    if let sdk = main.objectForKeyedSubscript("__cloudSDKMain__"), !sdk.isUndefined, !sdk.isNull {
                        target.setObject(sdk, forKeyedSubscript: "__cloudSDKMain__" as NSString)
                        let subSDK = main.objectForKeyedSubscript("__cloudSDK__")
                        target.setObject(
                            (subSDK != nil && !subSDK!.isUndefined && !subSDK!.isNull) ? subSDK! : sdk,
                            forKeyedSubscript: "__cloudSDK__" as NSString
                        )
                        self.loadedLibraries[ctxId, default: []].insert(name)
                        continue
                    }
                    if let getter = main.objectForKeyedSubscript("getCloudSDKGlobalVar"), !getter.isUndefined, !getter.isNull {
                        target.setObject(getter, forKeyedSubscript: "getCloudSDKGlobalVar" as NSString)
                    }
                }
                if self.loadedLibraries[ctxId]?.contains(name) != true {
                    guard self.installScript(code, named: name, in: target) else { return 0 }
                    self.loadedLibraries[ctxId, default: []].insert(name)
                }
            }
            return 1
        }

        let destroyFn: @convention(block) (Int) -> Int = { [weak self] ctxId in
            guard let self, ctxId != 1, let removed = self.subContexts.removeValue(forKey: ctxId) else { return 0 }
            removed.exceptionHandler = nil
            removed.globalObject.deleteProperty("WeixinJSContext")
            removed.globalObject.deleteProperty("WeixinJSCore")
            self.subContextGraphics.removeValue(forKey: ctxId)?.shutdown()
            self.loadedLibraries.removeValue(forKey: ctxId)
            self.contextEntries.removeValue(forKey: ctxId)
            return 1
        }

        bridge.setObject(allocFn, forKeyedSubscript: "alloc" as NSString)
        bridge.setObject(allocEmptyFn, forKeyedSubscript: "allocEmpty" as NSString)
        bridge.setObject(evalFileFn, forKeyedSubscript: "evaluateScriptFile" as NSString)
        bridge.setObject(loadJsFilesFn, forKeyedSubscript: "loadJsFiles" as NSString)
        bridge.setObject(loadLibFilesFn, forKeyedSubscript: "loadLibFiles" as NSString)
        bridge.setObject(destroyFn, forKeyedSubscript: "destroy" as NSString)
        return bridge
    }

    private func contextFor(id ctxId: Int) -> JSContext? {
        ctxId == 1 ? self.mainContext : self.subContexts[ctxId]
    }

    // Some classic bundles eagerly require a second copy of the conversation
    // page under chat/. Its relative emoji import still expects a local file.
    // Repair just this import, never resolve arbitrary modules by basename.
    static func classicConversationImports(_ code: String) -> String {
        let missing = #"require("../RongIMEmoji-2.2.6.js")"#
        guard code.contains(missing), !code.contains("chat/pages/RongIMEmoji-2.2.6.js"),
              let utility = code.range(of: #"define("util/RongIMEmoji-2.2.6.js","#),
              let page = code.range(of: #"define("chat/pages/conversation/conversation.js","#),
              utility.upperBound < page.lowerBound,
              let load = code.range(of: #"require("chat/pages/conversation/conversation.js")"#,
                                    range: page.upperBound..<code.endIndex),
              let ref = code.range(of: missing, range: page.upperBound..<load.lowerBound),
              !code[page.upperBound..<load.lowerBound].contains("define(") else { return code }
        return code.replacingCharacters(in: ref, with: #"require("../../../util/RongIMEmoji-2.2.6.js")"#)
    }

    /// JSContext.exception is cleared by a custom exceptionHandler. A separate
    /// queue-local sequence distinguishes a throw from a legitimate undefined.
    private func installScript(_ code: String, named name: String, in context: JSContext) -> Bool {
        guard !tornDown, !code.isEmpty else { return false }
        let before = scriptFaults
        let source = ["app-service.js", "/app-service.js", "./app-service.js"].contains(name)
            ? Self.classicConversationImports(code) : code
        context.evaluateScript(source, withSourceURL: URL(string: name))
        return before == scriptFaults
    }

    private func installPolyfills(on ctx: JSContext, tag: String, subContextId: Int? = nil) {
        ctx.exceptionHandler = { [weak self] _, exc in
            self?.scriptFaults &+= 1
            self?.reportWorkerFault?()
            let msg = exc?.toString() ?? "unknown exception"
            let stack = exc?.objectForKeyedSubscript("stack")?.toString() ?? ""
            let full = stack.isEmpty ? msg : "\(msg)\n\(stack.prefix(500))"
            self?.logger.error("[\(tag, privacy: .public)] \(full, privacy: .private)")
            self?.onLog?("error", "[\(tag)] \(full)")
        }

        let logFn: @convention(block) (String, JSValue) -> Void = { [weak self] level, msgVal in
            let msg = msgVal.toString() ?? ""
            if level == "error" || level == "warn" {
                self?.logger.notice("[\(tag, privacy: .public):\(level, privacy: .public)] \(msg.prefix(400), privacy: .private)")
            }
            self?.onLog?(level, "[\(tag)] \(msg)")
        }
        ctx.setObject(logFn, forKeyedSubscript: "__nativeConsoleLog" as NSString)

        let setTimerFn: @convention(block) (JSValue, Double, Bool) -> Int = { [weak self] fnVal, delayMs, repeats in
            guard let self, !self.tornDown else { return 0 }
            self.nextTimerId += 1
            let tid = self.nextTimerId
            let delay = max(0, min(delayMs.isFinite ? delayMs : 0, Double(Int32.max))) / 1000
            self.timers[tid] = TimerEntry(callback: fnVal, deadline: .now() + delay,
                                         interval: repeats ? max(0.016, delay) : nil)
            self.armTimer(tid)
            return tid
        }
        let clearTimerFn: @convention(block) (Int) -> Void = { [weak self] tid in
            guard let self else { return }
            if let removed = self.timers.removeValue(forKey: tid) {
                removed.timer?.cancel()
            }
        }
        ctx.setObject(setTimerFn, forKeyedSubscript: "__nativeSetTimer" as NSString)
        ctx.setObject(clearTimerFn, forKeyedSubscript: "__nativeClearTimer" as NSString)

        let randomBytesFn: @convention(block) (Int) -> [UInt8] = { count in
            let n = max(0, min(count, 65_536))
            var bytes = [UInt8](repeating: 0, count: n)
            _ = SecRandomCopyBytes(kSecRandomDefault, n, &bytes)
            return bytes
        }
        ctx.setObject(randomBytesFn, forKeyedSubscript: "__nativeRandomBytes" as NSString)

        let btoaFn: @convention(block) (String) -> String = { str in
            if let latin1 = str.data(using: .isoLatin1) {
                return latin1.base64EncodedString()
            }
            var bytes = [UInt8]()
            bytes.reserveCapacity(str.utf16.count)
            for unit in str.utf16 {
                bytes.append(UInt8(truncatingIfNeeded: unit))
            }
            return Data(bytes).base64EncodedString()
        }
        let atobFn: @convention(block) (String) -> String = { b64 in
            var cleaned = b64.components(separatedBy: .whitespacesAndNewlines).joined()
            let rem = cleaned.count % 4
            if rem != 0 {
                cleaned.append(String(repeating: "=", count: 4 - rem))
            }
            guard let data = Data(base64Encoded: cleaned) else { return "" }
            return String(data: data, encoding: .isoLatin1) ?? ""
        }
        ctx.setObject(btoaFn, forKeyedSubscript: "btoa" as NSString)
        ctx.setObject(atobFn, forKeyedSubscript: "atob" as NSString)

        let t0 = ProcessInfo.processInfo.systemUptime
        let perfNowFn: @convention(block) () -> Double = {
            (ProcessInfo.processInfo.systemUptime - t0) * 1000.0
        }
        ctx.setObject(perfNowFn, forKeyedSubscript: "__nativePerfNow" as NSString)

        let workerCreateFn: @convention(block) (String) -> Int = { [weak self] scriptPath in
            guard let self, let wm = self.workerManager else { return 0 }
            return wm.createWorker(scriptPath: scriptPath, wxConfigJSON: self.wxConfigJSON)
        }
        let workerPostFn: @convention(block) (Int, String) -> Void = { [weak self] wid, msg in
            self?.workerManager?.postMessage(workerId: wid, msgJSON: msg)
        }
        let workerTermFn: @convention(block) (Int) -> Void = { [weak self] wid in
            self?.workerManager?.terminate(workerId: wid)
        }
        ctx.setObject(workerCreateFn, forKeyedSubscript: "__nativeWorkerCreate" as NSString)
        ctx.setObject(workerPostFn, forKeyedSubscript: "__nativeWorkerPost" as NSString)
        ctx.setObject(workerTermFn, forKeyedSubscript: "__nativeWorkerTerminate" as NSString)

        let readWasmBase64Fn: @convention(block) (String) -> String = { [weak self] rawPath in
            let clean = rawPath.hasPrefix("/") ? rawPath : "/\(rawPath)"
            guard rawPath.utf8.count <= 1024, !clean.contains(":"), !clean.contains("\\"),
                  !clean.split(separator:"/").contains(".."), !clean.contains("\0"),
                  let bytes = self?.readPackageDataSync?(clean), bytes.count <= 32 * 1024 * 1024 else { return "" }
            let data = clean.lowercased().hasSuffix(".br") ? MiniProgramFileSystem.decompressBrotli(bytes) : bytes
            guard let data, data.starts(with:[0,97,115,109]) else { return "" }
            return data.base64EncodedString()
        }
        ctx.setObject(readWasmBase64Fn, forKeyedSubscript: "__nativeReadWasmBase64" as NSString)

        let measureTextFn: @convention(block) (String, String) -> Double = { text, font in
            MiniProgramCanvasManager.measure(text, font: font)
        }
        ctx.setObject(measureTextFn, forKeyedSubscript: "__nativeMeasureText" as NSString)
        let binary: @convention(block) (String, String) -> String? = { [weak self] method, arguments in
            guard let self, !self.tornDown, arguments.utf8.count <= 24 * 1024 * 1024,
                  ["createBufferURL", "revokeBufferURL", "encodeArrayBufferSync", "decodeArrayBufferSync"].contains(method)
            else { return nil }
            return self.onInvoke(method, arguments, -1, { _ in })
        }
        ctx.setObject(binary, forKeyedSubscript: "__ltBufferBridge" as NSString)

        ctx.evaluateScript("""
        globalThis.console = {
          log: function() { __nativeConsoleLog('log', Array.prototype.map.call(arguments, String).join(' ')); },
          info: function() { __nativeConsoleLog('info', Array.prototype.map.call(arguments, String).join(' ')); },
          debug: function() {},
          warn: function() { __nativeConsoleLog('warn', Array.prototype.map.call(arguments, String).join(' ')); },
          error: function() { __nativeConsoleLog('error', Array.prototype.map.call(arguments, String).join(' ')); },
          group: function() {},
          groupEnd: function() {},
          time: function() {},
          timeEnd: function() {}
        };
        globalThis.setTimeout = function(fn, ms) {
          if (typeof fn !== 'function') return 0;
          var args = Array.prototype.slice.call(arguments, 2);
          return __nativeSetTimer(function() { fn.apply(globalThis, args); }, Number(ms) || 0, false);
        };
        globalThis.clearTimeout = function(id) { __nativeClearTimer(Number(id) || 0); };
        globalThis.setInterval = function(fn, ms) {
          if (typeof fn !== 'function') return 0;
          var args = Array.prototype.slice.call(arguments, 2);
          return __nativeSetTimer(function() { fn.apply(globalThis, args); }, Math.max(16, Number(ms) || 16), true);
        };
        globalThis.clearInterval = function(id) { __nativeClearTimer(Number(id) || 0); };
        if (typeof Promise.withResolvers !== 'function') {
          Promise.withResolvers = function() {
            var resolve, reject;
            var promise = new Promise(function(res, rej) { resolve = res; reject = rej; });
            return { promise: promise, resolve: resolve, reject: reject };
          };
        }
        globalThis.performance = globalThis.performance || { now: __nativePerfNow };
        globalThis.crypto = globalThis.crypto || {
          getRandomValues: function(arr) {
            if (!arr || typeof arr.length !== 'number') return arr;
            var bytes = __nativeRandomBytes(arr.length);
            for (var i = 0; i < arr.length; i++) arr[i] = bytes[i];
            return arr;
          }
        };
        if (typeof globalThis.TextEncoder !== 'function') {
          globalThis.TextEncoder = function() {};
          globalThis.TextEncoder.prototype.encode = function(str) {
            var s = unescape(encodeURIComponent(String(str || '')));
            var u = new Uint8Array(s.length);
            for (var i = 0; i < s.length; i++) u[i] = s.charCodeAt(i);
            return u;
          };
        }
        if (typeof globalThis.TextDecoder !== 'function') {
          globalThis.TextDecoder = function(label, options) {
            this.encoding = String(label || 'utf-8').toLowerCase();
            this.fatal = Boolean(options && options.fatal);
            this.ignoreBOM = Boolean(options && options.ignoreBOM);
            this._pending = [];
          };
          globalThis.TextDecoder.prototype.decode = function(buf, options) {
            var stream = Boolean(options && options.stream);
            var bytes = [];
            if (this._pending && this._pending.length) {
              for (var p = 0; p < this._pending.length; p++) bytes.push(this._pending[p]);
              this._pending = [];
            }
            if (buf !== undefined && buf !== null) {
              var view = null;
              if (ArrayBuffer.isView(buf)) {
                view = new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
              } else if (buf instanceof ArrayBuffer || Object.prototype.toString.call(buf) === '[object ArrayBuffer]') {
                view = new Uint8Array(buf);
              } else if (typeof buf.byteLength === 'number') {
                view = new Uint8Array(buf);
              }
              if (view) {
                for (var k = 0; k < view.length; k++) bytes.push(view[k]);
              }
            }
            var out = '';
            var i = 0;
            var n = bytes.length;
            while (i < n) {
              var b0 = bytes[i];
              if (b0 < 0x80) {
                out += String.fromCharCode(b0);
                i += 1;
              } else if ((b0 & 0xE0) === 0xC0) {
                if (i + 1 >= n) {
                  if (stream) { this._pending = bytes.slice(i); break; }
                  out += '\\uFFFD'; i += 1; continue;
                }
                var b1 = bytes[i + 1];
                if ((b1 & 0xC0) !== 0x80 || b0 < 0xC2) {
                  out += '\\uFFFD'; i += 1; continue;
                }
                out += String.fromCharCode(((b0 & 0x1F) << 6) | (b1 & 0x3F));
                i += 2;
              } else if ((b0 & 0xF0) === 0xE0) {
                if (i + 2 >= n) {
                  if (stream) { this._pending = bytes.slice(i); break; }
                  out += '\\uFFFD'; i += 1; continue;
                }
                var c1 = bytes[i + 1], c2 = bytes[i + 2];
                if ((c1 & 0xC0) !== 0x80 || (c2 & 0xC0) !== 0x80 || (b0 === 0xE0 && c1 < 0xA0) || (b0 === 0xED && c1 >= 0xA0)) {
                  out += '\\uFFFD'; i += 1; continue;
                }
                out += String.fromCharCode(((b0 & 0x0F) << 12) | ((c1 & 0x3F) << 6) | (c2 & 0x3F));
                i += 3;
              } else if ((b0 & 0xF8) === 0xF0) {
                if (i + 3 >= n) {
                  if (stream) { this._pending = bytes.slice(i); break; }
                  out += '\\uFFFD'; i += 1; continue;
                }
                var d1 = bytes[i + 1], d2 = bytes[i + 2], d3 = bytes[i + 3];
                if ((d1 & 0xC0) !== 0x80 || (d2 & 0xC0) !== 0x80 || (d3 & 0xC0) !== 0x80 || (b0 === 0xF0 && d1 < 0x90) || (b0 === 0xF4 && d1 > 0x8F) || b0 > 0xF4) {
                  out += '\\uFFFD'; i += 1; continue;
                }
                var cp = (((b0 & 0x07) << 18) | ((d1 & 0x3F) << 12) | ((d2 & 0x3F) << 6) | (d3 & 0x3F)) - 0x10000;
                out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
                i += 4;
              } else {
                out += '\\uFFFD';
                i += 1;
              }
            }
            return out;
          };
        }
        globalThis.WeixinWorker = globalThis.WeixinWorker || {
          create: function(scriptPath) { return __nativeWorkerCreate(String(scriptPath || '')); },
          postMsgToWorker: function(workerId, msg) {
            var s = typeof msg === 'string' ? msg : JSON.stringify(msg || {});
            __nativeWorkerPost(Number(workerId) || 0, s);
          },
          terminate: function(workerId) { __nativeWorkerTerminate(Number(workerId) || 0); },
          appServiceMsgHandler: function() {}
        };
        // 3.17.5 selects NativeGlobal.WebAssembly before deleting the global
        // engine. iOS passes paths, desktop passes bytes. JSCore's standalone
        // dispatch queue has no browser run loop for streaming compilation.
        globalThis.NativeGlobal = globalThis.NativeGlobal || {};
        (function(host,call,encode,decode){
          function request(name,args){
            const result=JSON.parse(call(name,JSON.stringify(args))||"null");
            if(!result||result.errMsg!==name+":ok")throw new Error(result&&result.errMsg||name+":fail unavailable");
            return result
          }
          function bufferArg(key,input){
            const view=ArrayBuffer.isView(input);
            if(!view&&Object.prototype.toString.call(input)!=="[object ArrayBuffer]")throw new TypeError("expected ArrayBuffer");
            const bytes=view?new Uint8Array(input.buffer,input.byteOffset,input.byteLength):new Uint8Array(input);
            if(bytes.length>10485760)throw new RangeError("buffer too large");
            const parts=[];
            for(let i=0;i<bytes.length;i+=8192)parts.push(String.fromCharCode(...bytes.subarray(i,i+8192)));
            return [{key:key,base64:encode(parts.join(""))}]
          }
          host.encodeArrayBuffer=function(data,format){
            const out=request("encodeArrayBufferSync",{data:data,format:format});
            const raw=decode(out.__nativeBuffers__[0].base64),bytes=new Uint8Array(raw.length);
            for(let i=0;i<raw.length;i++)bytes[i]=raw.charCodeAt(i);
            return bytes.buffer
          };
          host.decodeArrayBuffer=(data,format)=>request("decodeArrayBufferSync",{format:format,__nativeBuffers__:bufferArg("data",data)}).result;
          host.createBufferURL=buffer=>request("createBufferURL",{__nativeBuffers__:bufferArg("buffer",buffer)}).bufferURL;
          host.revokeBufferURL=key=>request("revokeBufferURL",{bufferId:key}).result===0;
        })(globalThis.NativeGlobal,__ltBufferBridge,btoa,atob);
        delete globalThis.__ltBufferBridge;
        (function(engine,read,decode) {
          if (!engine || typeof engine.Module !== "function" || typeof engine.Instance !== "function") return;
          function input(source) {
            if (typeof source !== "string") return source;
            const b64 = read(source);
            if (!b64) throw new Error("WXWebAssembly: missing or invalid module");
            const raw = decode(b64);
            const bytes = new Uint8Array(raw.length);
            for (let i=0;i<raw.length;i++) bytes[i]=raw.charCodeAt(i);
            return bytes;
          }
          function Module(source,opts) { return new engine.Module(input(source),opts); }
          Module.prototype = engine.Module.prototype;
          Object.setPrototypeOf(Module,engine.Module);
          const api = Object.create(engine);
          Object.defineProperties(api,{
            Module:{value:Module},
            compile:{value:function(source,opts) {
              return new Promise(function(resolve) { resolve(new Module(source,opts)); });
            }},
            instantiate:{value:function(source,imports,opts) {
              return new Promise(function(resolve) {
                if (source instanceof engine.Module) resolve(new engine.Instance(source,imports||{}));
                else {
                  const module = new Module(source,opts);
                  resolve({module:module,instance:new engine.Instance(module,imports||{})});
                }
              });
            }}
          });
          globalThis.NativeGlobal.WebAssembly = api;
          globalThis.WXWebAssembly = api;
        })(globalThis.WebAssembly,__nativeReadWasmBase64,atob);
        """)
        // JS callbacks are retained and invoked only on this VM's serial queue.
        let fetchImage: @convention(block) (String,JSValue) -> Bool = { [weak self] value, callback in
            guard let self, !self.tornDown, let read = self.readRemoteImage, self.imageLoads.count < 8,
                  value.utf8.count <= 8192, let url = URL(string:value), url.scheme?.lowercased() == "https" else { return false }
            let id = UUID()
            let task = Task.detached(priority:.userInitiated) { [weak self] in
                let data = await read(url)
                guard !Task.isCancelled else { return }
                let base64 = data.flatMap { $0.count <= 20*1024*1024 ? $0.base64EncodedString() : nil } ?? ""
                self?.queue.async { [weak self] in
                    guard let self, !self.tornDown, let entry = self.imageLoads.removeValue(forKey:id) else { return }
                    entry.callback.call(withArguments:[base64])
                }
            }
            self.imageLoads[id] = (task,callback)
            return true
        }
        ctx.setObject(fetchImage,forKeyedSubscript:"__ltFetchImage" as NSString)
        let ctxGraphics: MiniProgramWebGL
        if tag == "MAIN" || tag == "WORKER" {
            ctxGraphics = graphics
        } else {
            let subGL = MiniProgramWebGL()
            if let subContextId {
                subContextGraphics[subContextId] = subGL
            }
            ctxGraphics = subGL
        }
        let control = MiniProgramOffscreenCanvas.install(in:ctx,read:readPackageDataSync,
            graphics: ctxGraphics) { [weak self] token,image in
            self?.canvasSinks[token]?(image)
        }
        if tag == "MAIN" { canvasControl = control }
        ctx.globalObject.deleteProperty("__ltFetchImage")
    }

    private static func jsStringLiteral(_ str: String) -> String {
        (try? JSONSerialization.data(withJSONObject: [str]))
            .flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"\""
    }
}
