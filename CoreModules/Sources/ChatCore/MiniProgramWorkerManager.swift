import Foundation
import JavaScriptCore

/// Manages real `JSContext` worker threads running official `WAWorker.js` + `WAWorkerSubContext.js`.
public final class MiniProgramWorkerManager: @unchecked Sendable {
    public typealias NetworkFactory = @Sendable (@escaping MiniProgramNetworkManager.EventEmitter) -> MiniProgramNetworkManager
    private final class WorkerSlot: @unchecked Sendable {
        let runtime: MiniProgramServiceRuntime
        let network: MiniProgramNetworkManager?
        init(runtime:MiniProgramServiceRuntime, network:MiniProgramNetworkManager?) {
            self.runtime = runtime
            self.network = network
        }
        func stop() {
            network?.cancelAll()
            runtime.teardown()
        }
    }

    private let lock = NSLock()
    private var nextId = 1
    private var stopped = false
    private var hidden = false
    private var slots: [Int:WorkerSlot] = [:]
    private let readPackageTextSync: MiniProgramServiceRuntime.ReadPackageTextSync
    private let readLibTextSync: MiniProgramServiceRuntime.ReadLibTextSync
    private let readPackageDataSync: MiniProgramServiceRuntime.ReadPackageDataSync?
    private let invoke: MiniProgramServiceRuntime.SyncOrAsyncInvokeHandler?
    private let networkFactory: NetworkFactory?
    private let onWorkerToService: @Sendable (_ workerId: Int, _ msgJSON: String) -> Void

    public init(
        readPackageTextSync: @escaping MiniProgramServiceRuntime.ReadPackageTextSync,
        readLibTextSync: @escaping MiniProgramServiceRuntime.ReadLibTextSync,
        readPackageDataSync: MiniProgramServiceRuntime.ReadPackageDataSync? = nil,
        invoke: MiniProgramServiceRuntime.SyncOrAsyncInvokeHandler? = nil,
        networkFactory: NetworkFactory? = nil,
        onWorkerToService: @escaping @Sendable (_ workerId: Int, _ msgJSON: String) -> Void
    ) {
        self.readPackageTextSync = readPackageTextSync
        self.readLibTextSync = readLibTextSync
        self.readPackageDataSync = readPackageDataSync
        self.invoke = invoke
        self.networkFactory = networkFactory
        self.onWorkerToService = onWorkerToService
    }

    private func get(_ id: Int) -> WorkerSlot? { lock.withLock { slots[id] } }

    private static func json(_ row:[String:Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject:row) else { return "{}" }
        return String(decoding:data,as:UTF8.self)
    }

    private func post(_ data:String, from id:Int) {
        guard get(id) != nil else { return }
        onWorkerToService(id,data)
    }

    private func handle(_ id:Int, event:String, json:String, callback:Int,
                        reply:@escaping @Sendable (String) -> Void) -> String? {
        guard let slot = get(id) else { return nil }
        if let net = slot.network, MiniProgramNetworkManager.handles(event) {
            let args = (try? JSONSerialization.jsonObject(with:Data(json.utf8))) as? [String:Any] ?? [:]
            switch net.dispatchTask(event: event, params: args, runtime: slot.runtime, reply: reply) {
            case .immediate(let result): return result
            case .pending: return nil
            }
        }
        guard let invoke else { return Self.json(["errMsg":"\(event):fail unavailable in worker"]) }
        return invoke(event,json,callback,reply)
    }

    public func createWorker(scriptPath: String, wxConfigJSON: String) -> Int {
        guard !scriptPath.isEmpty, scriptPath.utf8.count <= 1024, scriptPath.hasSuffix(".js"),
              !scriptPath.contains(":"), !scriptPath.contains("\\"), !scriptPath.contains("\0"),
              !scriptPath.split(separator:"/").contains("..") else { return -1 }
        let id = lock.withLock { () -> Int in
            guard !stopped, !hidden, slots.count < 2 else { return -1 }
            defer { nextId += 1 }
            return nextId
        }
        guard id > 0 else { return -1 }
        let runtime = MiniProgramServiceRuntime(
            onInvoke:{ [weak self] event,body,cb,reply in
                self?.handle(id,event:event,json:body,callback:cb,reply:reply)
            },onPublishToView:{_,_,_ in},readPackageTextSync:readPackageTextSync,readLibTextSync:readLibTextSync,
            readPackageDataSync:readPackageDataSync,
            readRemoteImage: { [weak self] url in try? await self?.get(id)?.network?.downloadData(url) })
        let network = networkFactory? { [weak self] event,payload in
            self?.get(id)?.runtime.subscribeHandler(event:event,paramsJSON:Self.json(payload))
        }
        let slot = WorkerSlot(runtime:runtime,network:network)
        let installed = lock.withLock { () -> Bool in
            guard !stopped, !hidden, slots.count < 2 else { return false }
            slots[id] = slot
            return true
        }
        guard installed else { slot.stop(); return -1 }
        let error = Self.json(["__cmd__":"workerUncaughtError","__contextId__":1,
            "__data__":["message":"Worker script error","stack":""],"__extra_data__":["type":"userError"]])
        runtime.bootWorker(id:id,scriptPath:scriptPath,configuration:wxConfigJSON,requiresLibrary:invoke != nil,
            failed:{ [weak self] in
                guard let self, let removed = self.lock.withLock({ self.slots.removeValue(forKey:id) }) else { return }
                removed.stop()
                self.onWorkerToService(id,error)
            }, runtimeError:{ [weak self] in self?.post(error,from:id) }) { [weak self] data in
            self?.post(data,from:id)
        }
        return id
    }

    public func postMessage(workerId: Int, msgJSON: String) {
        get(workerId)?.runtime.postToWorker(msgJSON)
    }

    public func terminate(workerId: Int) {
        lock.withLock { slots.removeValue(forKey:workerId) }?.stop()
    }

    func setApplicationHidden(_ value: Bool, paramsJSON: String) {
        let existing = lock.withLock { () -> [WorkerSlot] in
            guard !stopped, value != hidden else { return [] }
            hidden = value
            return Array(slots.values)
        }
        for slot in existing { slot.runtime.setApplicationHidden(value, paramsJSON: paramsJSON) }
    }

    func clearCookies() {
        lock.withLock { Array(slots.values) }.forEach { $0.network?.clearCookies() }
    }

    public func teardown() {
        let all = lock.withLock { () -> [WorkerSlot] in
            stopped = true
            defer { slots.removeAll() }
            return Array(slots.values)
        }
        all.forEach { $0.stop() }
    }

    deinit { teardown() }
}
