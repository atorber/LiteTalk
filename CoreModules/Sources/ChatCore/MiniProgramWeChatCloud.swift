import Foundation

/// Native WeChat Cloud Development (`qbase_commapi` / `tcbapi_*`) adapter.
/// Routes MiniProgram `wx.cloud.*` calls through the authenticated WeChat
/// `operateWXData` (CGI 1133) transport without requiring manual CloudBase secrets.
@MainActor
final class MiniProgramWeChatCloud {
    typealias Object = [String: Any]

    private let session: MiniProgramSessionHandle
    private let files: MiniProgramFileSystem
    private let transport: MiniProgramCloudHTTP
    private let bridge: MiniProgramBridgeHandler
    private let publishTransfer: (Object) -> Void
    private let onDiagnostic: (String) -> Void
    private(set) var envCache: String
    private var cloudURLCache: [String: URL] = [:]
    private let sdkSessionID: String = String(Int(Date().timeIntervalSince1970 * 1000))
    private var cancelled = false
    private var lastProgressPercent: [String: Int] = [:]

    init(
        env: String = "",
        session: MiniProgramSessionHandle,
        files: MiniProgramFileSystem,
        transport: MiniProgramCloudHTTP = .live,
        bridge: @escaping MiniProgramBridgeHandler,
        publishTransfer: @escaping (Object) -> Void = { _ in },
        onDiagnostic: @escaping (String) -> Void = { _ in }
    ) {
        self.envCache = Self.normalizedEnv(env)
        self.session = session
        self.files = files
        self.transport = transport
        self.bridge = bridge
        self.publishTransfer = publishTransfer
        self.onDiagnostic = onDiagnostic
    }

    func teardown() {
        cancelled = true
        cloudURLCache.removeAll()
        lastProgressPercent.removeAll()
    }

    func call(_ raw: String, callback: Int) async -> String {
        guard !cancelled else { return Self.errorJSON(.interrupted) }
        guard let body = Self.object(raw) else {
            return Self.errorJSON(.invalid)
        }
        let method = (body["method"] as? String) ?? (body["op"] as? String) ?? ""
        let args = (body["arguments"] as? Object) ?? body
        let topEnv = body["env"] as? String
        let transfer = body["transfer"] as? String

        do {
            let result: Object
            switch method {
            case "init", "cloud.init":
                result = try await opInit(args, env: topEnv)
            case "callFunction", "function":
                result = try await opFunction(args, env: topEnv)
            case "database.get", "dbGet":
                result = try await opDBQuery(args, env: topEnv)
            case "database.add", "dbAdd":
                result = try await opDBAdd(args, env: topEnv)
            case "database.set", "dbSet":
                result = try await opDBSet(args, env: topEnv)
            case "database.update", "dbUpdate":
                result = try await opDBUpdate(args, env: topEnv)
            case "database.remove", "dbRemove":
                result = try await opDBDelete(args, env: topEnv)
            case "database.count", "dbCount":
                result = try await opDBCount(args, env: topEnv)
            case "database.aggregate", "dbAggregate":
                result = try await opDBAggregate(args, env: topEnv)
            case "uploadFile", "upload":
                result = try await opUpload(args, env: topEnv, transfer: transfer)
            case "downloadFile", "download":
                result = try await opDownload(args, env: topEnv, transfer: transfer)
            case "getTempFileURL", "tempURL":
                result = try await opTempURL(args, env: topEnv)
            case "deleteFile":
                result = try await opDeleteFile(args, env: topEnv)
            case "callContainer", "container":
                result = try await opContainer(args, env: topEnv)
            case "database.watch", "watch":
                throw MiniProgramCloudError("实时数据库监听暂不支持")
            case "abortTransfer":
                result = [:]
            default:
                return Self.errorJSON(.invalid)
            }
            guard !cancelled else { return Self.errorJSON(.interrupted) }
            var out = result
            out["ltOk"] = true
            out["errMsg"] = "ltCloudOperation:ok"
            return Self.jsonString(out)
        } catch let error as MiniProgramCloudError {
            onDiagnostic("[cloud] \(method) fail: \(error.reason)")
            return Self.errorJSON(error)
        } catch is CancellationError {
            return Self.errorJSON(.interrupted)
        } catch {
            onDiagnostic("[cloud] \(method) fail: \(error.localizedDescription)")
            return Self.errorJSON(MiniProgramCloudError(error.localizedDescription))
        }
    }

    /// Resolves a `cloud://<env>.<bucket>/<path>` file ID to an HTTPS download URL.
    func resolveCloudURL(_ cloudID: String) async -> URL? {
        guard !cancelled, cloudID.hasPrefix("cloud://") else { return nil }
        if let cached = cloudURLCache[cloudID] { return cached }
        let env = Self.extractEnv(fromCloudID: cloudID) ?? envCache
        let req: Object = [
            "file_list": [["fileid": cloudID, "max_age": 7200]]
        ]
        guard let resp = try? await qbaseCall("tcbapi_gettempfileurl", req: req, env: env),
              !cancelled,
              let list = (resp["download_list"] as? [[String: Any]]) ?? (resp["file_list"] as? [[String: Any]]),
              let first = list.first,
              let rawURL = (first["download_url"] as? String) ?? (first["temp_file_url"] as? String),
              let url = URL(string: rawURL),
              url.scheme?.lowercased() == "https"
        else { return nil }
        cloudURLCache[cloudID] = url
        return url
    }

    // MARK: - Operations

    private func opInit(_ body: Object, env topEnv: String?) async throws -> Object {
        let requested = Self.normalizedEnv((body["env"] as? String) ?? topEnv)
        if !requested.isEmpty {
            envCache = requested
        }
        var req: Object = [
            "trace_user": (body["traceUser"] as? Bool) ?? true
        ]
        if !requested.isEmpty { req["env"] = requested }
        let resp = try await qbaseCall("tcbapi_init", req: req, env: requested)
        let resolved = Self.normalizedEnv(resp["env"] as? String)
        if !resolved.isEmpty {
            envCache = resolved
        }
        return [
            "env": envCache,
            "cloudErrMsg": "cloud.init:ok",
        ]
    }

    private func opFunction(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let name = body["name"] as? String, !name.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let (dataJSON, cloudIDList) = Self.prepareFunctionPayload(body["data"])
        let callID = "\(Int(Date().timeIntervalSince1970 * 1000))-\(Double.random(in: 0..<1))"

        let req: Object = [
            "function_name": name,
            "data": dataJSON,
            "action": 1,
            "scene": 1,
            "call_id": callID,
            "cloudid_list": cloudIDList,
        ]
        var resp = try await qbaseCall("tcbapi_slowcallfunction_v2", req: req, env: env)

        var attempts = 0
        while (resp["status"] as? NSNumber)?.intValue == 0, attempts < 40 {
            guard !cancelled else { throw MiniProgramCloudError.interrupted }
            attempts += 1
            try await Task.sleep(nanoseconds: 500_000_000)
            guard !cancelled else { throw MiniProgramCloudError.interrupted }
            resp = try await qbaseCall(
                "tcbapi_slowcallfunction_v2",
                req: [
                    "function_name": name,
                    "action": 2,
                    "scene": 2,
                    "call_id": callID,
                    "cloudid_list": [] as [Any],
                ],
                env: env
            )
        }

        let status = (resp["status"] as? NSNumber)?.intValue ?? -1
        if status == 0 {
            throw MiniProgramCloudError("云函数调用超时")
        }
        if status != 1 {
            onDiagnostic("[cloud] callFunction unexpected status=\(status) keys=\(resp.keys.sorted().joined(separator: ","))")
            throw MiniProgramCloudError("云函数轮询结果已过期")
        }
        if let svcCode = (resp["service_errcode"] as? NSNumber)?.intValue, svcCode != 0 {
            let msg = resp["service_errmsg"] as? String ?? "云函数执行失败(\(svcCode))"
            throw MiniProgramCloudError(msg, status: svcCode, requestID: resp["func_request_id"] as? String)
        }

        let rawPayload = resp["data"] ?? resp["response_data"]
        let parsedResult: Any
        if let rawData = rawPayload as? String {
            if let data = rawData.data(using: .utf8),
               let obj = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) {
                parsedResult = obj
            } else {
                parsedResult = rawData
            }
        } else {
            parsedResult = rawPayload ?? NSNull()
        }

        return [
            "result": parsedResult,
            "requestID": (resp["func_request_id"] as? String) ?? "",
            "cloudErrMsg": "cloud.callFunction:ok",
        ]
    }

    private func opDBQuery(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let docID = (body["doc"] as? String) ?? (body["id"] as? String)
        let single = (docID != nil && !(docID?.isEmpty ?? true)) || ((body["single"] as? Bool) == true)

        var req: Object = [
            "collection_name": collection,
            "query_type": single ? 1 : 0,
            "query": single ? Self.jsonString(["_id": docID ?? ""]) : Self.jsonStringAny(body["query"] ?? [:]),
        ]
        if !single {
            if let limit = body["limit"] as? NSNumber { req["limit"] = limit.intValue }
            if let offset = body["offset"] as? NSNumber { req["offset"] = offset.intValue }
        }
        if let projection = body["projection"] ?? body["fields"] {
            req["projection"] = Self.jsonStringAny(projection)
        }
        if let orders = body["order"] as? [[String: Any]], !orders.isEmpty {
            req["order"] = orders.map { item -> Object in
                let dir = (item["direction"] as? String)?.lowercased() == "desc" ? 1 : 0
                return [
                    "field": item["field"] as? String ?? "",
                    "direction": dir,
                ]
            }
        }

        let resp = try await qbaseCall("tcbapi_db_querydocument", req: req, env: env)
        let docs = Self.decodeDocList(resp["data_list"])
        if single && docs.isEmpty {
            throw MiniProgramCloudError("cannot find document with _id \(docID ?? "")")
        }
        return [
            "data": single ? (docs.first as Any? ?? NSNull()) : docs,
            "total": (resp["total"] as? NSNumber)?.intValue
                ?? (resp["total_count"] as? NSNumber)?.intValue
                ?? docs.count,
            "cloudErrMsg": single ? "document.get:ok" : "collection.get:ok",
        ]
    }

    private func opDBAdd(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let req: Object = [
            "collection_name": collection,
            "data": Self.jsonStringAny(body["data"] ?? [:]),
        ]
        let resp = try await qbaseCall("tcbapi_db_adddocument", req: req, env: env)
        let id = (resp["_id"] as? String) ?? (resp["id"] as? String) ?? ""
        return [
            "_id": id,
            "cloudErrMsg": "collection.add:ok",
        ]
    }

    private func opDBSet(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let rawID = body["doc"] ?? body["id"]
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        var req: Object = [
            "collection_name": collection,
            "data": Self.jsonStringAny(body["data"] ?? [:]),
        ]
        let returnedID: Any
        if let numID = rawID as? NSNumber, CFGetTypeID(numID) != CFBooleanGetTypeID() {
            req["_id_type"] = 2
            req["_id_number"] = numID
            returnedID = numID
        } else if let strID = rawID as? String, !strID.isEmpty {
            req["_id_type"] = 1
            req["_id"] = strID
            returnedID = strID
        } else {
            throw MiniProgramCloudError.invalid
        }
        let resp = try await qbaseCall("tcbapi_db_setdocument", req: req, env: env)
        return [
            "_id": returnedID,
            "stats": [
                "updated": (resp["updated"] as? NSNumber)?.intValue ?? 1,
                "created": (resp["created"] as? NSNumber)?.intValue ?? 0,
            ],
            "cloudErrMsg": "document.set:ok",
        ]
    }

    private func opDBUpdate(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let docID = (body["doc"] as? String) ?? (body["id"] as? String)
        let hasDocID = docID != nil && !(docID?.isEmpty ?? true)
        let queryJSON = hasDocID ? Self.jsonString(["_id": docID ?? ""]) : Self.jsonStringAny(body["query"] ?? [:])
        let multi = !hasDocID
        let req: Object = [
            "collection_name": collection,
            "query": queryJSON,
            "data": Self.jsonStringAny(body["data"] ?? [:]),
            "query_type": multi ? 0 : 1,
            "multi": multi,
            "merge": true,
        ]
        let resp = try await qbaseCall("tcbapi_db_updatedocument", req: req, env: env)
        return [
            "stats": [
                "updated": (resp["updated"] as? NSNumber)?.intValue ?? 0,
            ],
            "cloudErrMsg": hasDocID ? "document.update:ok" : "collection.update:ok",
        ]
    }

    private func opDBDelete(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let docID = (body["doc"] as? String) ?? (body["id"] as? String)
        let hasDocID = docID != nil && !(docID?.isEmpty ?? true)
        let queryJSON = hasDocID ? Self.jsonString(["_id": docID ?? ""]) : Self.jsonStringAny(body["query"] ?? [:])
        let multi = !hasDocID
        let req: Object = [
            "collection_name": collection,
            "query": queryJSON,
            "multi": multi,
            "query_type": multi ? 0 : 1,
        ]
        let resp = try await qbaseCall("tcbapi_db_deletedocument", req: req, env: env)
        return [
            "stats": [
                "removed": (resp["deleted"] as? NSNumber)?.intValue ?? 0,
            ],
            "cloudErrMsg": hasDocID ? "document.remove:ok" : "collection.remove:ok",
        ]
    }

    private func opDBCount(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let req: Object = [
            "collection_name": collection,
            "query": Self.jsonStringAny(body["query"] ?? [:]),
            "query_type": 0,
        ]
        let resp = try await qbaseCall("tcbapi_db_countdocument", req: req, env: env)
        let total = (resp["total"] as? NSNumber)?.intValue
            ?? (resp["count"] as? NSNumber)?.intValue
            ?? 0
        return [
            "total": total,
            "cloudErrMsg": "collection.count:ok",
        ]
    }

    private func opDBAggregate(_ body: Object, env topEnv: String?) async throws -> Object {
        guard let collection = body["collection"] as? String, !collection.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let rawPipeline = body["pipeline"] as? [[String: Any]] ?? []
        let stages: [Object] = rawPipeline.compactMap { stage in
            guard let (key, value) = stage.first else { return nil }
            return [
                "stage_key": key,
                "stage_value": Self.jsonStringAny(value),
            ]
        }
        let req: Object = [
            "collection_name": collection,
            "stages": stages,
        ]
        let resp = try await qbaseCall("tcbapi_db_aggregate", req: req, env: env)
        let docs = Self.decodeDocList(resp["list"] ?? resp["data_list"])
        return [
            "list": docs,
            "cloudErrMsg": "collection.aggregate:ok",
        ]
    }

    private func opUpload(_ body: Object, env topEnv: String?, transfer: String?) async throws -> Object {
        guard let cloudPath = body["cloudPath"] as? String, !cloudPath.isEmpty,
              let filePath = body["filePath"] as? String, !filePath.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        guard case .local(let localURL, _) = files.resolve(filePath) else {
            throw MiniProgramCloudError("无法读取本地文件")
        }
        let fileData = try Data(contentsOf: localURL)
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let resp = try await qbaseCall("tcbapi_cos_uploadfile", req: ["path": cloudPath], env: env)

        guard let rawURL = resp["url"] as? String,
              let uploadURL = URL(string: rawURL),
              Self.isTrustedCOSURL(uploadURL) else {
            throw MiniProgramCloudError("无效的云存储上传地址")
        }

        let boundary = "Boundary-\(UUID().uuidString)"
        var payload = Data()
        let formFields: [(String, String?)] = [
            ("key", cloudPath),
            ("signature", resp["authorization"] as? String),
            ("x-cos-security-token", resp["token"] as? String),
            ("x-cos-meta-fileid", resp["cos_file_id"] as? String),
        ]
        for (name, value) in formFields {
            guard let value, !value.isEmpty else { continue }
            payload.append(Data("--\(boundary)\r\n".utf8))
            payload.append(Data("Content-Disposition: form-data; name=\"\(name)\"\r\n\r\n".utf8))
            payload.append(Data("\(value)\r\n".utf8))
        }
        let filename = localURL.lastPathComponent.isEmpty ? "upload.bin" : localURL.lastPathComponent
        payload.append(Data("--\(boundary)\r\n".utf8))
        payload.append(Data("Content-Disposition: form-data; name=\"file\"; filename=\"\(filename)\"\r\n".utf8))
        payload.append(Data("Content-Type: application/octet-stream\r\n\r\n".utf8))
        payload.append(fileData)
        payload.append(Data("\r\n--\(boundary)--\r\n".utf8))

        var request = URLRequest(url: uploadURL)
        request.httpMethod = "POST"
        request.setValue("multipart/form-data; boundary=\(boundary)", forHTTPHeaderField: "Content-Type")
        request.httpBody = payload

        let transferID = transfer ?? (body["transfer"] as? String)
        let httpResp = try await transport.exchange(request, 64 * 1024 * 1024) { [weak self] event in
            guard let self, let transferID else { return }
            Task { @MainActor in self.reportTransfer(event, id: transferID) }
        }
        try httpResp.require([200, 201, 204])
        if let transferID { lastProgressPercent.removeValue(forKey: transferID) }

        return [
            "fileID": (resp["file_id"] as? String) ?? "",
            "statusCode": httpResp.status,
            "cloudErrMsg": "cloud.uploadFile:ok",
        ]
    }

    private func opDownload(_ body: Object, env topEnv: String?, transfer: String?) async throws -> Object {
        guard let fileID = body["fileID"] as? String, !fileID.isEmpty else {
            throw MiniProgramCloudError.invalid
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let resp = try await qbaseCall(
            "tcbapi_downloadfile",
            req: ["fileid": fileID],
            env: env
        )

        let rawURL: String? = (resp["download_url"] as? String)
            ?? (resp["download_list"] as? [[String: Any]])?.first?["download_url"] as? String
            ?? (resp["file_list"] as? [[String: Any]])?.first?["download_url"] as? String
        guard let rawURL, let downloadURL = URL(string: rawURL),
              downloadURL.scheme?.lowercased() == "https" else {
            throw MiniProgramCloudError("无效的云存储下载地址")
        }

        let transferID = transfer ?? (body["transfer"] as? String)
        var request = URLRequest(url: downloadURL)
        request.httpMethod = "GET"
        let httpResp = try await transport.exchange(request, 64 * 1024 * 1024) { [weak self] event in
            guard let self, let transferID else { return }
            Task { @MainActor in self.reportTransfer(event, id: transferID) }
        }
        try httpResp.require([200])
        if let transferID { lastProgressPercent.removeValue(forKey: transferID) }

        let (wxPath, tempURL) = files.makeTempPath(ext: downloadURL.pathExtension)
        try httpResp.bytes.write(to: tempURL, options: .atomic)

        return [
            "tempFilePath": wxPath,
            "statusCode": httpResp.status,
            "cloudErrMsg": "cloud.downloadFile:ok",
        ]
    }

    private func opTempURL(_ body: Object, env topEnv: String?) async throws -> Object {
        let rawList = body["fileList"] as? [Any] ?? []
        var normalized: [[String: Any]] = []
        for item in rawList {
            if let fileID = item as? String, !fileID.isEmpty {
                normalized.append(["fileid": fileID])
            } else if let dict = item as? [String: Any], let fileID = dict["fileID"] as? String, !fileID.isEmpty {
                var entry: [String: Any] = ["fileid": fileID]
                if let maxAge = (dict["maxAge"] as? NSNumber)?.intValue {
                    entry["max_age"] = maxAge
                }
                normalized.append(entry)
            }
        }
        if normalized.isEmpty {
            return ["fileList": [], "cloudErrMsg": "cloud.getTempFileURL:ok"]
        }

        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let resp = try await qbaseCall(
            "tcbapi_gettempfileurl",
            req: ["file_list": normalized],
            env: env
        )

        let rawItems = (resp["download_list"] as? [[String: Any]]) ?? (resp["file_list"] as? [[String: Any]]) ?? []
        let mapped: [[String: Any]] = rawItems.map { item in
            let fileID = (item["fileid"] as? String) ?? (item["fileID"] as? String) ?? ""
            let tempURL = (item["download_url"] as? String) ?? (item["temp_file_url"] as? String) ?? ""
            if !fileID.isEmpty, let parsed = URL(string: tempURL), parsed.scheme?.lowercased() == "https" {
                cloudURLCache[fileID] = parsed
            }
            let status = (item["status"] as? NSNumber)?.intValue ?? 0
            return [
                "fileID": fileID,
                "tempFileURL": tempURL,
                "maxAge": (item["max_age"] as? NSNumber)?.intValue ?? 7200,
                "status": status,
                "errMsg": (item["errmsg"] as? String) ?? (status == 0 ? "ok" : "error"),
            ]
        }
        return [
            "fileList": mapped,
            "cloudErrMsg": "cloud.getTempFileURL:ok",
        ]
    }

    private func opDeleteFile(_ body: Object, env topEnv: String?) async throws -> Object {
        let fileList = body["fileList"] as? [String] ?? []
        if fileList.isEmpty {
            return ["fileList": [], "cloudErrMsg": "cloud.deleteFile:ok"]
        }
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let resp = try await qbaseCall(
            "tcbapi_deletefile",
            req: ["fileid_list": fileList],
            env: env
        )
        let rawDeleted = (resp["delete_list"] as? [[String: Any]]) ?? (resp["file_list"] as? [[String: Any]]) ?? []
        let mapped: [[String: Any]] = rawDeleted.map { item in
            let fileID = (item["fileid"] as? String) ?? (item["fileID"] as? String) ?? ""
            let status = (item["status"] as? NSNumber)?.intValue ?? 0
            return [
                "fileID": fileID,
                "status": status,
                "errMsg": (item["errmsg"] as? String) ?? (status == 0 ? "ok" : "error"),
            ]
        }
        return [
            "fileList": mapped,
            "cloudErrMsg": "cloud.deleteFile:ok",
        ]
    }

    private func opContainer(_ body: Object, env topEnv: String?) async throws -> Object {
        let env = resolveEnv((body["env"] as? String) ?? topEnv)
        let path = (body["path"] as? String) ?? "/"
        let method = ((body["verb"] as? String) ?? (body["method"] as? String) ?? "GET").uppercased()
        let service = (body["service"] as? String) ?? ""
        let callID = "\(Int(Date().timeIntervalSince1970 * 1000))-\(Double.random(in: 0..<1))"

        let headerDict = body["header"] as? [String: Any] ?? [:]
        var headers: [[String: String]] = headerDict.map { ["k": $0.key, "v": "\($0.value)"] }
        if !service.isEmpty && !headerDict.keys.contains(where: { $0.lowercased() == "x-wx-service" }) {
            headers.append(["k": "X-WX-SERVICE", "v": service])
        }

        var req: Object = [
            "method": method,
            "path": path,
            "headers": headers,
            "data": Self.jsonStringAny(body["data"] ?? ""),
            "action": 1,
            "retryType": 0,
            "call_id": callID,
        ]
        if let dataType = body["dataType"] as? String { req["data_type"] = dataType }
        if let timeout = body["timeout"] as? NSNumber { req["user_timeout"] = timeout.intValue }

        var resp = try await qbaseCall("tcbapi_call_container", req: req, env: env)

        var attempts = 0
        while (resp["status"] as? NSNumber)?.intValue == 0, attempts < 40 {
            guard !cancelled else { throw MiniProgramCloudError.interrupted }
            attempts += 1
            try await Task.sleep(nanoseconds: 500_000_000)
            guard !cancelled else { throw MiniProgramCloudError.interrupted }
            resp = try await qbaseCall(
                "tcbapi_call_container",
                req: [
                    "call_id": callID,
                    "action": 2,
                    "retryType": 0,
                ],
                env: env
            )
        }

        let parsedData: Any
        if let rawData = resp["data"] as? String,
           let data = rawData.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) {
            parsedData = obj
        } else {
            parsedData = resp["data"] ?? NSNull()
        }

        return [
            "data": parsedData,
            "statusCode": (resp["status_code"] as? NSNumber)?.intValue ?? 200,
            "header": resp["header"] ?? [:],
            "cloudErrMsg": "cloud.callContainer:ok",
        ]
    }

    // MARK: - Transport (`qbase_commapi` over `operateWXData`)

    private func qbaseCall(
        _ apiName: String,
        req: Object,
        env: String = "",
        options: Object = [:]
    ) async throws -> Object {
        guard !cancelled else { throw MiniProgramCloudError.interrupted }
        let reqJSON = Self.jsonString(req)
        var qbaseOptions = options
        let targetEnv = Self.normalizedEnv(env)
        if !targetEnv.isEmpty {
            qbaseOptions["env"] = targetEnv
        }
        if !session.launchInfo.appId.isEmpty {
            qbaseOptions["appid"] = session.launchInfo.appId
        }
        let cliReqID = "\(Int(Date().timeIntervalSince1970 * 1000))_\(Double.random(in: 0..<1))"
        let qbaseData: Object = [
            "qbase_api_name": apiName,
            "qbase_req": reqJSON,
            "qbase_options": qbaseOptions,
            "qbase_meta": [
                "sdk_version": "wx-miniprogram-sdk/3.17.5 (1757922934215 platform/ios)",
                "session_id": sdkSessionID,
            ],
            "cli_req_id": cliReqID,
        ]
        let envelope: Object = [
            "api_name": "qbase_commapi",
            "data": qbaseData,
            "operate_directly": false,
            "env": 1,
        ]
        let params: Object = [
            "data": envelope,
        ]

        let reply = await bridge(session.sessionId, "operateWXData", Self.jsonString(params))
        guard !cancelled else { throw MiniProgramCloudError.interrupted }
        guard reply.ok else {
            let reason = reply.error ?? "operateWXData 调用失败"
            onDiagnostic("[cloud] \(apiName) bridge fail: \(reason)")
            throw MiniProgramCloudError(reason)
        }
        guard let outer = Self.object(reply.resultJSON) else {
            onDiagnostic("[cloud] \(apiName) malformed response")
            throw MiniProgramCloudError.malformed
        }
        if let errCode = (outer["errCode"] as? NSNumber)?.intValue, errCode != 0 {
            let reason = (outer["errMsg"] as? String) ?? "operateWXData 错误(\(errCode))"
            onDiagnostic("[cloud] \(apiName) errCode=\(errCode): \(reason)")
            throw MiniProgramCloudError(reason, status: errCode)
        }

        var layer1: Object
        if let dataStr = outer["data"] as? String, let parsed = Self.object(dataStr) {
            layer1 = parsed
        } else if let dataObj = outer["data"] as? Object {
            layer1 = dataObj
        } else {
            layer1 = outer
        }

        if let errNo = (layer1["err_no"] as? NSNumber)?.intValue, errNo != 0 {
            let errmsg = (layer1["errmsg"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? "operateWXData 错误(\(errNo))"
            onDiagnostic("[cloud] \(apiName) err_no=\(errNo): \(errmsg)")
            throw MiniProgramCloudError(errmsg, status: errNo)
        }

        var inner: Object = layer1
        if layer1["baseresponse"] == nil, layer1["qbase_resp"] == nil, layer1["status"] == nil {
            if let nestedStr = layer1["data"] as? String, let nestedObj = Self.object(nestedStr) {
                inner = nestedObj
            } else if let nestedObj = layer1["data"] as? Object {
                inner = nestedObj
            }
        }

        if let base = inner["baseresponse"] as? Object {
            let errcode = (base["errcode"] as? NSNumber)?.intValue ?? 0
            if errcode != 0 {
                let errmsg = (base["errmsg"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                    ?? "云开发接口错误(\(errcode))"
                onDiagnostic("[cloud] \(apiName) baseresponse=\(errcode): \(errmsg)")
                throw MiniProgramCloudError(errmsg, status: errcode)
            }
        } else if let errcode = (inner["errcode"] as? NSNumber)?.intValue, errcode != 0 {
            let errmsg = (inner["errmsg"] as? String).flatMap { $0.isEmpty ? nil : $0 }
                ?? "云开发接口错误(\(errcode))"
            onDiagnostic("[cloud] \(apiName) errcode=\(errcode): \(errmsg)")
            throw MiniProgramCloudError(errmsg, status: errcode)
        }

        if let qbaseRespStr = inner["qbase_resp"] as? String, let parsed = Self.object(qbaseRespStr) {
            for (k, v) in parsed { inner[k] = v }
        } else if let qbaseRespObj = inner["qbase_resp"] as? Object {
            for (k, v) in qbaseRespObj { inner[k] = v }
        }

        return inner
    }

    // MARK: - Helpers

    private func resolveEnv(_ explicit: String?) -> String {
        let candidate = Self.normalizedEnv(explicit)
        if !candidate.isEmpty { return candidate }
        return envCache
    }

    private func reportTransfer(_ event: MiniProgramCloudHTTP.TransferEvent, id: String) {
        guard case .bytes(let written, let total) = event else { return }
        let percent = total > 0 ? min(100, max(0, Int((Double(written) / Double(total)) * 100))) : 0
        if lastProgressPercent[id] == percent { return }
        lastProgressPercent[id] = percent
        publishTransfer([
            "id": id,
            "progress": percent,
            "totalBytesWritten": written,
            "totalBytesExpectedToWrite": total,
            "totalBytesSent": written,
            "totalBytesExpectedToSend": total,
        ])
    }

    private static func normalizedEnv(_ raw: String?) -> String {
        let trimmed = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed == "DYNAMIC_CURRENT_ENV" { return "" }
        return trimmed
    }

    private static func extractEnv(fromCloudID cloudID: String) -> String? {
        guard cloudID.hasPrefix("cloud://") else { return nil }
        let rest = cloudID.dropFirst("cloud://".count)
        guard let slash = rest.firstIndex(of: "/") else { return nil }
        let authority = rest[..<slash]
        guard let dot = authority.firstIndex(of: ".") else { return nil }
        let env = String(authority[..<dot]).trimmingCharacters(in: .whitespacesAndNewlines)
        return env.isEmpty ? nil : env
    }

    private static func isTrustedCOSURL(_ url: URL) -> Bool {
        guard url.scheme?.lowercased() == "https",
              let host = url.host?.lowercased(), !host.isEmpty else { return false }
        return host.hasSuffix(".myqcloud.com")
            || host.hasSuffix(".tcloudbase.com")
            || host.contains(".cos.")
    }

    private static func decodeDocList(_ raw: Any?) -> [Object] {
        var array: [Any] = []
        if let list = raw as? [Any] {
            array = list
        } else if let str = raw as? String,
                  let data = str.data(using: .utf8),
                  let parsed = try? JSONSerialization.jsonObject(with: data) as? [Any] {
            array = parsed
        }
        return array.compactMap { item in
            if let dict = item as? Object { return dict }
            if let str = item as? String { return object(str) }
            return nil
        }
    }

    private static func prepareFunctionPayload(_ value: Any?) -> (String, [[String: String]]) {
        guard let dict = value as? [String: Any] else {
            return (jsonStringAny(value ?? [:]), [])
        }
        var mutable = dict
        var cloudIDList: [[String: String]] = []
        for (key, val) in dict {
            if let marker = val as? [String: Any], let id = marker["__ltCloudID"] as? String, !id.isEmpty {
                cloudIDList.append(["key_name": key, "cloud_id": id])
                mutable.removeValue(forKey: key)
            }
        }
        return (jsonString(mutable), cloudIDList)
    }

    private static func object(_ raw: String) -> Object? {
        guard let data = raw.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data, options: [.fragmentsAllowed]) as? Object else {
            return nil
        }
        return parsed
    }

    private static func jsonString(_ object: Any) -> String {
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object) else {
            return "{}"
        }
        return String(decoding: data, as: UTF8.self)
    }

    private static func jsonStringAny(_ value: Any) -> String {
        if let str = value as? String { return str }
        if JSONSerialization.isValidJSONObject(value),
           let data = try? JSONSerialization.data(withJSONObject: value) {
            return String(decoding: data, as: UTF8.self)
        }
        return "{}"
    }

    private static func errorJSON(_ error: MiniProgramCloudError) -> String {
        var out: Object = [
            "ltOk": false,
            "errMsg": "ltCloudOperation:fail \(error.reason)",
            "errCode": error.status ?? -1,
        ]
        if let reqID = error.requestID { out["requestID"] = reqID }
        return jsonString(out)
    }
}
