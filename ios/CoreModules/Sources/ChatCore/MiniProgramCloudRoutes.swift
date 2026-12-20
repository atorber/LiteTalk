import Foundation

#if canImport(WebKit) && canImport(SwiftUI)

protocol MiniProgramCloudSocket: AnyObject {
    func createSocketTask(params: [String: Any], deferResume: Bool) -> [String: Any]
    func operateSocketTask(params: [String: Any], completion: @escaping ([String: Any]) -> Void)
    func cancelAll()
}

extension MiniProgramNetworkManager: MiniProgramCloudSocket {}

extension MiniProgramCloud {
    /// These are public Internet routes, not WeChat's authenticated forwarding
    /// protocol. The host supplies the origin, never a page or a header.
    func publicRoute(_ options: Object, socket: Bool) throws -> URLRequest {
        guard let host = socket ? binding.socketHost : binding.gatewayHost,
            let origin = URL(string: (socket ? "wss://" : "https://") + host),
            let path = options["path"] as? String
        else { throw Failure.denied }
        var args = options
        if socket {
            guard let service = options["service"] as? String, service == binding.socketService,
                binding.services.contains(service),
                Set(options.keys).isSubset(of: ["id", "service", "path", "timeout", "protocols"])
            else { throw Failure.denied }
        } else {
            guard options["domain"] as? String == host,
                Set(options.keys).isSubset(of: ["domain", "path", "verb", "data", "dataType", "timeout"])
            else { throw Failure.denied }
            if path.hasPrefix(origin.absoluteString + "/") {
                args["path"] = String(path.dropFirst(origin.absoluteString.count))
            }
        }
        let op = try container(args)
        var request = try routedRequest(op, origin: origin, socket: socket)
        request.httpShouldHandleCookies = false
        return request
    }

    func connect(_ p: Object) throws -> Object {
        let request = try publicRoute(p, socket: true)
        guard let id = p["id"] as? String, Binding.resource(id), channels.count < 4,
            !channels.contains(id), let url = request.url
        else { throw Failure.invalid }
        var setup: Object = ["url": url.absoluteString, "socketTaskId": id, "timeout": request.timeoutInterval * 1000]
        if let raw = p["protocols"] {
            guard let values = raw as? [String], values.count <= 8, Set(values).count == values.count,
                values.allSatisfy({ Binding.resource($0) })
            else { throw Failure.invalid }
            setup["protocols"] = values
        }
        if socketTransport == nil {
            socketTransport = MiniProgramNetworkManager(
                fileSystem: files, appId: binding.appID, appVersion: socketMetadata.appVersion,
                metadata: socketMetadata, isolatedSockets: true
            ) { [weak self] name, frame in
                guard name == "onSocketTaskStateChange", let bytes = try? JSONSerialization.data(withJSONObject: frame)
                else { return }
                Task { @MainActor in
                    guard let event = try? JSONSerialization.jsonObject(with: bytes) as? Object else { return }
                    self?.receiveSocket(event)
                }
            }
        }
        let result = socketTransport?.createSocketTask(params: setup, deferResume: false)
        guard result?["errMsg"] as? String == "createSocketTask:ok", result?["socketTaskId"] as? String == id else {
            throw Failure("cannot create public socket")
        }
        channels.insert(id)
        // Creation is not an open event. Only the transport can report a handshake.
        return ["mode": "public"]
    }

    func receiveSocket(_ raw: Object) {
        guard let id = raw["socketTaskId"] as? String, channels.contains(id),
            let state = raw["state"] as? String, (try? check()) != nil
        else { return }
        var frame: Object = ["id": id, "state": state]
        switch state {
        case "open": break
        case "error":
            channels.remove(id)
            frame["errMsg"] = "cloud.connectContainer:fail socket error"
        case "close":
            channels.remove(id)
            frame["code"] = raw["code"] as? Int ?? 1006
            frame["reason"] = raw["reason"] as? String ?? ""
        case "message":
            if let text = raw["data"] as? String {
                frame["data"] = text
            } else if let binary = (raw["__nativeBuffers__"] as? [Object])?.first?["base64"] as? String {
                frame["binary"] = binary
            } else {
                return
            }
        default: return
        }
        publishSocket(frame)
    }

    func operateChannel(_ method: String, _ p: Object) async throws -> Object {
        guard let id = p["id"] as? String, channels.contains(id), let socketTransport else { throw Failure.denied }
        var args: Object = ["socketTaskId": id]
        if method == "socket.close" {
            guard let code = (p["code"] ?? 1000) as? Int, code == 1000 || (3000...4999).contains(code),
                let reason = (p["reason"] ?? "") as? String, reason.utf8.count <= 123
            else { throw Failure.invalid }
            args["operationType"] = "close"
            args["code"] = code
            args["reason"] = reason
        } else {
            args["operationType"] = "send"
            if let data = p["data"] as? String, p["binary"] == nil, data.utf8.count <= 512 * 1024 {
                args["data"] = data
            } else if let binary = p["binary"] as? String, p["data"] == nil,
                let bytes = Data(base64Encoded: binary), bytes.count <= 512 * 1024
            {
                args["__nativeBuffers__"] = [["key": "data", "base64": binary]]
            } else {
                throw Failure.invalid
            }
        }
        let ok: Bool = await withCheckedContinuation { continuation in
            socketTransport.operateSocketTask(params: args) { result in
                continuation.resume(returning: result["errMsg"] as? String == "operateSocketTask:ok")
            }
        }
        try check()
        guard ok else { throw Failure("socket operation failed") }
        return [:]
    }
}
#endif
