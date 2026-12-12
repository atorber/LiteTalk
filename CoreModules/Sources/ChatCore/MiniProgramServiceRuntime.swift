import Foundation
import JavaScriptCore
import Security
import os
#if canImport(Compression)
import Compression
#endif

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
    public typealias ReadLibTextSync = @Sendable (_ name: String) -> String?
    public typealias LogHandler = @Sendable (_ level: String, _ message: String) -> Void

    private let queue = DispatchQueue(label: "dev.agentwechat.miniprogram.service", qos: .userInitiated)
    private let logger = Logger(subsystem: "dev.agentwechat.xiaomei", category: "MiniProgramService")

    private struct TimerEntry {
        let timer: DispatchSourceTimer
        let callback: JSValue
    }

    private var vm: JSVirtualMachine?
    private var mainContext: JSContext?
    private var subContexts: [Int: JSContext] = [:]
    private var nextContextId: Int = 2
    private var wxConfigJSON: String = "{}"
    private var subContextLibJS: String = ""
    private var timers: [Int: TimerEntry] = [:]
    private var nextTimerId: Int = 1
    private var tornDown = false

    private let bufferLock = NSLock()
    private var nativeBuffers: [Int: Data] = [:]
    private var nextNativeBufferId: Int = 1

    private let onInvoke: SyncOrAsyncInvokeHandler
    private let onPublishToView: PublishToViewHandler
    private let readPackageTextSync: ReadPackageTextSync
    private let readPackageDataSync: ReadPackageDataSync?
    private let readLibTextSync: ReadLibTextSync
    private let workerManager: MiniProgramWorkerManager?
    private let onLog: LogHandler?

    public init(
        onInvoke: @escaping SyncOrAsyncInvokeHandler,
        onPublishToView: @escaping PublishToViewHandler,
        readPackageTextSync: @escaping ReadPackageTextSync,
        readLibTextSync: @escaping ReadLibTextSync,
        readPackageDataSync: ReadPackageDataSync? = nil,
        workerManager: MiniProgramWorkerManager? = nil,
        onLog: LogHandler? = nil
    ) {
        self.onInvoke = onInvoke
        self.onPublishToView = onPublishToView
        self.readPackageTextSync = readPackageTextSync
        self.readPackageDataSync = readPackageDataSync
        self.readLibTextSync = readLibTextSync
        self.workerManager = workerManager
        self.onLog = onLog
    }

    public func dispatchWorkerMessage(workerId: Int, msgJSON: String) {
        let safeLit = Self.jsStringLiteral(msgJSON)
        queue.async { [weak self] in
            guard let self, !self.tornDown else { return }
            self.mainContext?.evaluateScript("""
            (function() {
              var msg = \(safeLit);
              try { msg = JSON.parse(msg); } catch (_) {}
              if (globalThis.WeixinWorker && typeof globalThis.WeixinWorker.appServiceMsgHandler === 'function') {
                globalThis.WeixinWorker.appServiceMsgHandler(\(workerId), msg);
              }
            })();
            """)
        }
    }

    public func boot(wxConfigJSON: String, serviceLibJS: String, subContextLibJS: String) async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            queue.async { [weak self] in
                guard let self, !self.tornDown else {
                    cont.resume()
                    return
                }
                self.wxConfigJSON = wxConfigJSON
                self.subContextLibJS = subContextLibJS

                let vm = JSVirtualMachine()!
                self.vm = vm
                let main = JSContext(virtualMachine: vm)!
                main.name = "MiniProgram:MainContext"
                self.mainContext = main
                self.installPolyfills(on: main, tag: "MAIN")
                self.installWeixinJSCore(on: main)
                let jsContextBridge = self.makeWeixinJSContextBridge()
                main.setObject(jsContextBridge, forKeyedSubscript: "WeixinJSContext" as NSString)

                main.evaluateScript("globalThis.__wxConfig = \(wxConfigJSON);")
                main.evaluateScript(serviceLibJS, withSourceURL: URL(string: "WAServiceMainContext.js"))
                cont.resume()
            }
        }
    }

    public func subscribeHandler(event: String, paramsJSON: String, webviewId: Int = 0) {
        queue.async { [weak self] in
            guard let self, !self.tornDown, let main = self.mainContext else { return }
            let evLit = Self.jsStringLiteral(event)
            let body = paramsJSON.isEmpty ? "{}" : paramsJSON
            main.evaluateScript("WeixinJSBridge.subscribeHandler(\(evLit), \(body), \(webviewId));")
        }
    }

    public func invokeCallbackHandler(callbackId: Int, resultJSON: String) {
        guard callbackId > 0 else { return }
        queue.async { [weak self] in
            guard let self, !self.tornDown, let main = self.mainContext else { return }
            let body = resultJSON.isEmpty ? "{}" : resultJSON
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
            for (_, entry) in self.timers {
                entry.timer.cancel()
            }
            self.timers.removeAll()
            self.subContexts.removeAll()
            self.mainContext = nil
            self.vm = nil
        }
    }

    // MARK: - Context Setup

    private func installWeixinJSCore(on ctx: JSContext) {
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
            return self.onInvoke(event, paramsStr, cbId) { [weak self] replyJSON in
                self?.invokeCallbackHandler(callbackId: cbId, resultJSON: replyJSON)
            }
        }
        let publishFn: @convention(block) (JSValue, JSValue, JSValue) -> Void = { [weak self] evVal, paramsVal, wvVal in
            guard let self, !self.tornDown else { return }
            let event = evVal.isString ? (evVal.toString() ?? "") : ""
            let paramsStr = paramsVal.isString ? (paramsVal.toString() ?? "{}") : "{}"
            let wvStr = wvVal.isString ? (wvVal.toString() ?? "[]") : "[]"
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
            let d = self.nativeBuffers[bid] ?? Data()
            self.bufferLock.unlock()
            return Array(d)
        }
        jsCore.setObject(getBufIdFn, forKeyedSubscript: "getNativeBufferId" as NSString)
        jsCore.setObject(setBufFn, forKeyedSubscript: "setNativeBuffer" as NSString)
        jsCore.setObject(getBufFn, forKeyedSubscript: "getNativeBuffer" as NSString)
        ctx.setObject(jsCore, forKeyedSubscript: "WeixinJSCore" as NSString)
    }

    private func makeWeixinJSContextBridge() -> JSValue {
        let ctx = mainContext!
        let bridge = JSValue(newObjectIn: ctx)!
        bridge.setObject(false, forKeyedSubscript: "async" as NSString)
        bridge.setObject(1, forKeyedSubscript: "mainContextId" as NSString)

        let allocFn: @convention(block) (JSValue) -> Int = { [weak self] nameVal in
            guard let self, !self.tornDown, let vm = self.vm else { return -1 }
            let id = self.nextContextId
            self.nextContextId += 1
            let sub = JSContext(virtualMachine: vm)!
            let name = nameVal.isString ? (nameVal.toString() ?? "subContext") : "subContext"
            sub.name = "MiniProgram:\(name)#\(id)"
            self.subContexts[id] = sub
            self.installPolyfills(on: sub, tag: "SUB-\(id)")
            sub.setObject(bridge, forKeyedSubscript: "WeixinJSContext" as NSString)
            sub.setObject(id, forKeyedSubscript: "WeixinJSContextId" as NSString)
            sub.evaluateScript("globalThis.__wxConfig = \(self.wxConfigJSON);")
            if !self.subContextLibJS.isEmpty {
                sub.evaluateScript(self.subContextLibJS, withSourceURL: URL(string: "WASubContext.js"))
            }
            return id
        }

        let allocEmptyFn: @convention(block) (JSValue) -> Int = { [weak self] nameVal in
            guard let self, !self.tornDown, let vm = self.vm else { return -1 }
            let id = self.nextContextId
            self.nextContextId += 1
            let sub = JSContext(virtualMachine: vm)!
            let name = nameVal.isString ? (nameVal.toString() ?? "empty") : "empty"
            sub.name = "MiniProgram:\(name)#\(id)"
            self.subContexts[id] = sub
            self.installPolyfills(on: sub, tag: "SUB-\(id)")
            sub.setObject(bridge, forKeyedSubscript: "WeixinJSContext" as NSString)
            sub.setObject(id, forKeyedSubscript: "WeixinJSContextId" as NSString)
            sub.evaluateScript("globalThis.__wxConfig = \(self.wxConfigJSON);")
            return id
        }

        let evalFileFn: @convention(block) (Int, JSValue) -> Int = { [weak self] ctxId, pathVal in
            guard let self, !self.tornDown,
                  let target = self.contextFor(id: ctxId),
                  let path = pathVal.toString(),
                  let code = self.readPackageTextSync(path) else {
                return 0
            }
            target.evaluateScript(code, withSourceURL: URL(string: path))
            return 1
        }

        let loadJsFilesFn: @convention(block) (Int, JSValue, JSValue) -> Int = { [weak self] ctxId, pathsVal, _ in
            guard let self, !self.tornDown,
                  let target = self.contextFor(id: ctxId),
                  let json = pathsVal.toString(),
                  let data = json.data(using: .utf8),
                  let paths = (try? JSONSerialization.jsonObject(with: data)) as? [String] else {
                return 0
            }
            for path in paths {
                if let code = self.readPackageTextSync(path) {
                    target.evaluateScript(code, withSourceURL: URL(string: path))
                }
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
            var loaded = 0
            for name in paths {
                if let code = self.readLibTextSync(name), !code.isEmpty {
                    target.evaluateScript(code, withSourceURL: URL(string: name))
                    if ctxId != 1 && name == "WACloud.js" {
                        self.mainContext?.evaluateScript(code, withSourceURL: URL(string: name))
                    }
                    loaded += 1
                }
            }
            return loaded > 0 ? 1 : 0
        }

        let destroyFn: @convention(block) (Int) -> Int = { [weak self] ctxId in
            self?.subContexts.removeValue(forKey: ctxId)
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

    private func installPolyfills(on ctx: JSContext, tag: String) {
        ctx.exceptionHandler = { [weak self] _, exc in
            let msg = exc?.toString() ?? "unknown exception"
            let stack = exc?.objectForKeyedSubscript("stack")?.toString() ?? ""
            let full = stack.isEmpty ? msg : "\(msg)\n\(stack.prefix(500))"
            self?.logger.error("[\(tag, privacy: .public)] \(full, privacy: .public)")
            self?.onLog?("error", "[\(tag)] \(full)")
        }

        let logFn: @convention(block) (String, JSValue) -> Void = { [weak self] level, msgVal in
            let msg = msgVal.toString() ?? ""
            if level == "error" || level == "warn" {
                self?.logger.notice("[\(tag, privacy: .public):\(level, privacy: .public)] \(msg.prefix(400), privacy: .public)")
            }
            self?.onLog?(level, "[\(tag)] \(msg)")
        }
        ctx.setObject(logFn, forKeyedSubscript: "__nativeConsoleLog" as NSString)

        let setTimerFn: @convention(block) (JSValue, Double, Bool) -> Int = { [weak self] fnVal, delayMs, repeats in
            guard let self, !self.tornDown else { return 0 }
            self.nextTimerId += 1
            let tid = self.nextTimerId
            let clampedSec = max(0.0, (delayMs.isNaN ? 0.0 : delayMs) / 1000.0)
            let timer = DispatchSource.makeTimerSource(queue: self.queue)
            if repeats {
                let interval = max(0.016, clampedSec)
                timer.schedule(deadline: .now() + interval, repeating: interval)
            } else {
                timer.schedule(deadline: .now() + clampedSec)
            }
            timer.setEventHandler { [weak self] in
                guard let self, !self.tornDown else { return }
                let callback: JSValue?
                if !repeats {
                    if let removed = self.timers.removeValue(forKey: tid) {
                        removed.timer.cancel()
                        callback = removed.callback
                    } else {
                        callback = nil
                    }
                } else {
                    callback = self.timers[tid]?.callback
                }
                callback?.call(withArguments: [])
            }
            self.timers[tid] = TimerEntry(timer: timer, callback: fnVal)
            timer.resume()
            return tid
        }
        let clearTimerFn: @convention(block) (Int) -> Void = { [weak self] tid in
            guard let self else { return }
            if let removed = self.timers.removeValue(forKey: tid) {
                removed.timer.cancel()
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
            guard let self else { return "" }
            let clean = rawPath.hasPrefix("/") ? rawPath : "/\(rawPath)"
            guard var data = self.readPackageDataSync?(clean) else { return "" }
            #if canImport(Compression)
            if clean.lowercased().hasSuffix(".br"), !data.isEmpty {
                let dstCap = max(data.count * 6, 262_144)
                var dst = Data(count: dstCap)
                let decodedCount = data.withUnsafeBytes { srcBuf in
                    dst.withUnsafeMutableBytes { dstBuf -> Int in
                        guard let sp = srcBuf.bindMemory(to: UInt8.self).baseAddress,
                              let dp = dstBuf.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                        return compression_decode_buffer(dp, dstCap, sp, data.count, nil, COMPRESSION_BROTLI)
                    }
                }
                if decodedCount > 0 {
                    data = dst.prefix(decodedCount)
                }
            }
            #endif
            return data.base64EncodedString()
        }
        ctx.setObject(readWasmBase64Fn, forKeyedSubscript: "__nativeReadWasmBase64" as NSString)

        let measureTextFn: @convention(block) (String, Double) -> Double = { text, fontSize in
            var total = 0.0
            let scale = max(8.0, fontSize)
            for scalar in text.unicodeScalars {
                total += scalar.isASCII ? scale * 0.55 : scale * 1.0
            }
            return total
        }
        ctx.setObject(measureTextFn, forKeyedSubscript: "__nativeMeasureText" as NSString)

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
        if (typeof globalThis.WXWebAssembly !== 'object') {
          globalThis.WXWebAssembly = {
            instantiate: function(path, imports) {
              var b64 = __nativeReadWasmBase64(String(path || ''));
              if (!b64) return Promise.reject(new Error('WXWebAssembly: wasm not found: ' + path));
              var raw = atob(b64);
              var bytes = new Uint8Array(raw.length);
              for (var i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
              return WebAssembly.instantiate(bytes, imports || {});
            }
          };
        }
        if (typeof globalThis.OffscreenCanvas !== 'function') {
          globalThis.OffscreenCanvas = function(w, h) {
            this.width = w || 0;
            this.height = h || 0;
            this.__id = Math.floor(Math.random() * 1000000);
          };
          globalThis.OffscreenCanvas.prototype.toDataURL = function() {
            return 'data:image/png;base64,';
          };
          globalThis.OffscreenCanvas.prototype.getContext = function() {
            return {
              font: '14px sans-serif',
              measureText: function(t) {
                var m = /([0-9]+(?:\\.[0-9]+)?)px/.exec(String(this.font || '14px'));
                var fs = m ? Number(m[1]) : 14;
                return { width: __nativeMeasureText(String(t || ''), fs) };
              },
              save: function() {}, restore: function() {},
              beginPath: function() {}, closePath: function() {},
              moveTo: function() {}, lineTo: function() {}, arc: function() {}, rect: function() {}, clip: function() {},
              fill: function() {}, stroke: function() {},
              fillRect: function() {}, strokeRect: function() {}, clearRect: function() {},
              fillText: function() {}, strokeText: function() {}, drawImage: function() {},
              scale: function() {}, translate: function() {}, rotate: function() {}, setTransform: function() {},
              createLinearGradient: function() { return { addColorStop: function() {} }; }
            };
          };
        }
        globalThis.NativeGlobal = globalThis.NativeGlobal || {};
        if (typeof globalThis.NativeGlobal.OffscreenCanvas !== 'function') {
          globalThis.NativeGlobal.OffscreenCanvas = globalThis.OffscreenCanvas;
        }
        """)
    }

    private static func jsStringLiteral(_ str: String) -> String {
        (try? JSONSerialization.data(withJSONObject: [str]))
            .flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"\""
    }
}
