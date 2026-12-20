#if canImport(SwiftUI) && canImport(WebKit)
import Foundation
#if os(iOS)
import UIKit
#endif

/// The SDK owns the resume scene, route and data. The old non-component
/// Page caller in 3.17.5 receives __exitState__ before attachment but lacks
/// the public accessor that its component counterpart already supplies.
enum MiniProgramExitState {
    // WAServiceMainContext normally asks WAWebview to store this single
    // record. A suspended or reclaimed web process cannot acknowledge it.
    // Bind the already selected route to one SDK hide event instead.
    final class Checkpoint: @unchecked Sendable {
        let appId: String
        let version: UInt32
        let page: Int
        let route: String
        let strategy: String?
        let storage: MiniProgramKVStore
        private let lock = NSLock()
        private var valid = true
        private var key: String { "exitState:\(appId)::data" }

        init(appId: String, version: UInt32, page: Int, route: String,
             strategy: String?, storage: MiniProgramKVStore) {
            self.appId = appId
            self.version = version
            self.page = page
            self.route = route
            self.strategy = strategy
            self.storage = storage
        }

        func cancel() { lock.withLock { valid = false } }

        func discardObsoleteRecord() {
            lock.withLock {
                // A hide with no usable new record must not reactivate an
                // earlier page. A canceled or committed checkpoint is final.
                guard valid else { return }
                valid = false
                if storage.get(key: key) != nil { storage.remove(key: key) }
            }
        }

        /// Accept only the SDK's app-scoped exit record. No object graph,
        /// file path, credential, UI snapshot or generic JS method is replayed.
        func capture(event: String, body: String, targets: String) -> String? {
            guard event == "custom_event_invokeWebviewMethod", body.utf8.count <= 2_097_152,
                  targets.utf8.count <= 64,
                  let ids = try? JSONDecoder().decode([Int].self, from: Data(targets.utf8)), ids == [page],
                  let root = try? JSONSerialization.jsonObject(with: Data(body.utf8)) as? [String: Any],
                  let message = root["data"] as? [String: Any],
                  message["name"] as? String == "saveExitState",
                  let id = message["callbackId"] as? Int, id >= 0,
                  let args = message["args"] as? [String: Any], args["appId"] as? String == appId
            else { return nil }
            // Even a discarded record releases the SDK's completion slot.
            let ack = #"{"data":{"callbackId":\#(id)},"options":{"timestamp":\#(Int(Date.now.timeIntervalSince1970 * 1000))}}"#
            let now = Date.now.timeIntervalSince1970 * 1000
            guard let strategy, ["latestPage","homePageAndLatestPage"].contains(strategy),
                  let value = args["data"] as? [String: Any], value["type"] as? String == strategy,
                  let path = value["path"] as? String, !path.contains("#"),
                  path.split(separator: "?", maxSplits: 1).first.map(String.init) == "/" + route,
                  let expiry = value["expireTimeStamp"] as? Double, expiry.isFinite
            else { return ack }
            var record: [String: Any] = ["type": strategy, "path": path, "expireTimeStamp": expiry,
                                         "_ltAppVersion": version]
            record["extraData"] = value["extraData"]
            let metadata = #"{"expireUnixTimestamp":\#(Int(ceil(min(now+604800000, max(now, expiry)) / 1000)))}"#
            lock.withLock {
                guard valid else { return }
                valid = false
                if expiry > now, let bytes = try? JSONSerialization.data(withJSONObject: record),
                   storage.setBatch(storageId: 0, values: [
                    ("exitState:\(appId):~", metadata, "String"),
                    (key, String(decoding: bytes, as: UTF8.self), "String")
                   ], durable: true) { return }
                // Never resurrect an older page after an expired or oversized save.
                if storage.get(key: key) != nil { storage.remove(key: key) }
            }
            return ack
        }
    }

    /// Only buys time for local writes, never for networking or keeping
    /// JavaScript alive. An old completion cannot end a newer background task.
    @MainActor
    final class WriteWindow {
        #if os(iOS)
        private var task = UIBackgroundTaskIdentifier.invalid
        #endif
        private var deadline: Task<Void, Never>?
        private var token: UUID?
        private var completion: (@MainActor () -> Void)?

        func begin() -> UUID {
            end()
            let stamp = UUID()
            token = stamp
            #if os(iOS)
            if UIApplication.shared.applicationState != .active {
                task = UIApplication.shared.beginBackgroundTask(withName: "MiniProgram.LocalSave") { [weak self] in
                    Task { @MainActor in self?.end(stamp) }
                }
                deadline = Task { @MainActor [weak self] in
                    do { try await Task.sleep(for: .seconds(2)) } catch { return }
                    self?.end(stamp)
                }
            }
            #endif
            return stamp
        }

        // A confirmed close must never wait indefinitely on a stuck script.
        func finishForClose(_ then: @escaping @MainActor () -> Void) {
            guard let stamp = token else { then(); return }
            completion = then
            deadline?.cancel()
            deadline = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .milliseconds(600)) } catch { return }
                self?.end(stamp)
            }
        }

        func cancel() {
            completion = nil
            end()
        }

        func end(_ expected: UUID? = nil) {
            guard expected == nil || token == expected else { return }
            token = nil
            deadline?.cancel()
            deadline = nil
            #if os(iOS)
            if task != .invalid {
                let old = task
                task = .invalid
                UIApplication.shared.endBackgroundTask(old)
            }
            #endif
            let done = completion
            completion = nil
            done?()
        }
    }

    static let legacyPageAdapter = #"""
        (() => {
          const descriptor = Object.getOwnPropertyDescriptor;
          const registration = descriptor(globalThis, "Page");
          if (typeof registration?.value !== "function" || !registration.writable) return;
          const apply = Reflect.apply, define = Object.defineProperty;
          function expose(page) {
            if (!page || "exitState" in page || !descriptor(page, "__wxWebviewId__")) return;
            const slot = descriptor(page, "__exitState__");
            if (!slot || slot.value === undefined || !Object.isExtensible(page)) return;
            define(page, "exitState", {
              value:slot.value, writable:true, configurable:true, enumerable:false
            });
          }
          const page = new Proxy(registration.value, {
            apply(register, receiver, args) {
              const options = args[0];
              if (options && typeof options === "object" && !("exitState" in options) &&
                  typeof descriptor(options,"onSaveExitState")?.value === "function") {
                const hooks = Object.getOwnPropertyDescriptors(options);
                const name = ["onLoad","onShow","onReady"].find(k => typeof hooks[k]?.value === "function");
                if (name) {
                  hooks[name].value = new Proxy(hooks[name].value, {
                    apply(hook, instance, values) {
                      expose(instance);
                      return apply(hook, instance, values);
                    }
                  });
                } else if (!("onLoad" in options)) {
                  // Some legacy pages first inspect the state from a button
                  // handler and have no author-supplied startup lifecycle.
                  hooks.onLoad = {value:function(){expose(this)}, configurable:true,
                                  writable:true, enumerable:true};
                }
                if (hooks.onLoad || name) args[0] = Object.create(Object.getPrototypeOf(options), hooks);
              }
              return apply(register, receiver, args);
            }
          });
          define(globalThis, "Page", {...registration, value:page});
        })();
        """#
}
#endif
