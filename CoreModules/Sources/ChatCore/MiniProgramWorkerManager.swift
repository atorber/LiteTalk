import Foundation
import JavaScriptCore

/// Manages real `JSContext` worker threads running official `WAWorker.js` + `WAWorkerSubContext.js`.
public final class MiniProgramWorkerManager: @unchecked Sendable {
    private final class WorkerSlot {
        let id: Int
        let queue: DispatchQueue
        var context: JSContext?
        var isTerminated = false

        init(id: Int) {
            self.id = id
            self.queue = DispatchQueue(label: "dev.agentwechat.miniprogram.worker.\(id)")
        }
    }

    private let lock = NSLock()
    private var nextId = 1
    private var slots: [Int: WorkerSlot] = [:]
    private let readPackageTextSync: @Sendable (String) -> String?
    private let readLibTextSync: @Sendable (String) -> String?
    private let onWorkerToService: @Sendable (_ workerId: Int, _ msgJSON: String) -> Void

    public init(
        readPackageTextSync: @escaping @Sendable (String) -> String?,
        readLibTextSync: @escaping @Sendable (String) -> String?,
        onWorkerToService: @escaping @Sendable (_ workerId: Int, _ msgJSON: String) -> Void
    ) {
        self.readPackageTextSync = readPackageTextSync
        self.readLibTextSync = readLibTextSync
        self.onWorkerToService = onWorkerToService
    }

    public func createWorker(scriptPath: String, wxConfigJSON: String) -> Int {
        lock.lock()
        if slots.count >= 2, let oldestId = slots.keys.sorted().first {
            let old = slots.removeValue(forKey: oldestId)
            old?.isTerminated = true
            old?.context = nil
        }
        let id = nextId
        nextId += 1
        let slot = WorkerSlot(id: id)
        slots[id] = slot
        lock.unlock()

        let readPkg = readPackageTextSync
        let readLib = readLibTextSync
        let onMsg = onWorkerToService
        slot.queue.async {
            guard !slot.isTerminated, let vm = JSVirtualMachine(), let ctx = JSContext(virtualMachine: vm) else { return }
            slot.context = ctx
            ctx.exceptionHandler = { _, _ in }

            let postBack: @convention(block) (String) -> Void = { msg in
                onMsg(id, msg)
            }
            ctx.setObject(postBack, forKeyedSubscript: "__nativeWorkerPostToAppService" as NSString)
            ctx.evaluateScript("""
            globalThis.__wxConfig = \(wxConfigJSON);
            globalThis.console = { log: function(){}, info: function(){}, warn: function(){}, error: function(){}, debug: function(){} };
            globalThis.WeixinWorker = {
              postMsgToAppService: function(msg) {
                var s = typeof msg === 'string' ? msg : JSON.stringify(msg || {});
                __nativeWorkerPostToAppService(s);
              },
              appServiceMsgHandler: function() {}
            };
            """)

            if let waWorker = readLib("WAWorker.js"), !waWorker.isEmpty {
                ctx.evaluateScript(waWorker)
            }
            if let subWorker = readLib("WAWorkerSubContext.js"), !subWorker.isEmpty {
                ctx.evaluateScript(subWorker)
            }
            let norm = scriptPath.hasPrefix("/") ? scriptPath : "/\(scriptPath)"
            if let userCode = readPkg(norm) ?? readPkg(scriptPath), !userCode.isEmpty {
                ctx.evaluateScript(userCode)
            }
        }
        return id
    }

    public func postMessage(workerId: Int, msgJSON: String) {
        lock.lock()
        let slot = slots[workerId]
        lock.unlock()
        guard let slot, !slot.isTerminated else { return }
        let safeLit = (try? JSONSerialization.data(withJSONObject: [msgJSON]))
            .flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"{}\""
        slot.queue.async {
            guard !slot.isTerminated else { return }
            slot.context?.evaluateScript("""
            (function() {
              var msg = \(safeLit);
              try { msg = JSON.parse(msg); } catch (_) {}
              if (globalThis.WeixinWorker && typeof globalThis.WeixinWorker.appServiceMsgHandler === 'function') {
                globalThis.WeixinWorker.appServiceMsgHandler(msg);
              }
              if (typeof globalThis.onmessage === 'function') {
                globalThis.onmessage({ data: msg });
              }
            })();
            """)
        }
    }

    public func terminate(workerId: Int) {
        lock.lock()
        let slot = slots.removeValue(forKey: workerId)
        lock.unlock()
        guard let slot else { return }
        slot.isTerminated = true
        slot.queue.async {
            slot.context = nil
        }
    }

    public func teardown() {
        lock.lock()
        let all = Array(slots.values)
        slots.removeAll()
        lock.unlock()
        for slot in all {
            slot.isTerminated = true
            slot.queue.async {
                slot.context = nil
            }
        }
    }
}
