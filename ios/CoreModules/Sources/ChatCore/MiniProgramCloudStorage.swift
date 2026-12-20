import Foundation

#if canImport(WebKit) && canImport(SwiftUI)
extension MiniProgramCloud {
    private nonisolated static let fileLimit = 16 * 1024 * 1024
    private static func objectPath(_ raw: Any?) throws -> String {
        guard let path = raw as? String, (1...1024).contains(path.utf8.count),
            !path.contains("?"), !path.contains("#"), !path.contains("%"), !path.contains("\\"), !path.contains(":"),
            !path.unicodeScalars.contains(where: {
                CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
            }),
            path.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({
                !$0.isEmpty && $0 != "." && $0 != ".." && $0.utf8.count <= 255
            })
        else { throw Failure.invalid }
        return path
    }

    private func objectID(_ raw: Any?) throws -> (id: String, path: String) {
        guard let bucket = binding.bucket, let id = raw as? String else { throw Failure.denied }
        let prefix = "cloud://" + binding.endpoint.env + "." + bucket + "/"
        guard id.hasPrefix(prefix) else { throw Failure.denied }
        return (id, try Self.objectPath(String(id.dropFirst(prefix.count))))
    }

    /// The signed object URL is untrusted until the original object, bucket
    /// and upload/download registration all agree. Never follow redirects.
    func objectURL(_ raw: Any?, path: String, upload: Bool) throws -> URL {
        guard let bucket = binding.bucket, let name = raw as? String, name.utf8.count <= 8192,
            let url = URL(string: name), let host = url.host?.lowercased(), url.scheme == "https",
            url.user == nil, url.password == nil, url.fragment == nil, (url.port ?? 443) == 443,
            let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
            let decoded = parts.percentEncodedPath.removingPercentEncoding,
            decoded.utf8.elementsEqual(("/" + path).utf8),
            !parts.percentEncodedPath.lowercased().contains("%2f"),
            policy.allows(url, for: upload ? .upload : .download)
        else { throw Failure.denied }
        guard Binding.objectHost(host, bucket: bucket, upload: upload) else { throw Failure.denied }
        return url
    }

    func storage(_ method: String, _ p: Object, transfer: String?) async throws -> Object {
        guard binding.supported.contains("cloud." + method) else { throw Failure.denied }
        if method == "uploadFile" { return try await upload(p, transfer: transfer) }
        let deleting = method == "deleteFile"
        guard !deleting || binding.allowWrites else { throw Failure.denied }
        let list: [Any]
        if method == "downloadFile" {
            guard let id = p["fileID"] as? String else { throw Failure.invalid }
            list = [id]
        } else {
            guard let entries = p["fileList"] as? [Any], (1...10).contains(entries.count) else { throw Failure.invalid }
            list = entries
        }
        var ids = [String]()
        var body = [Object]()
        for raw in list {
            var record = Object()
            let id: String
            if let input = raw as? Object {
                guard method == "getTempFileURL", input.count == 2, let age = input["maxAge"] as? NSNumber,
                    CFGetTypeID(age) != CFBooleanGetTypeID(), let seconds = age as? Int, (1...3600).contains(seconds)
                else { throw Failure.invalid }
                id = try objectID(input["fileID"]).id
                record["maxAge"] = seconds
            } else {
                id = try objectID(raw).id
            }
            guard !ids.contains(id) else { throw Failure.invalid }
            ids.append(id)
            record["cloudObjectId"] = id
            body.append(record)
        }
        let path = "/v1/storages/" + (deleting ? "delete-objects" : "get-objects-download-info")
        let op = Operation(
            method: "POST", path: path, body: body,
            confirmation: deleting ? "删除以下云存储文件：\n" + ids.joined(separator: "\n") : nil)
        let reply = try await send(op)
        guard let rows = try reply.json() as? [Object], rows.count == ids.count else { throw Failure.malformed }
        var results = [Object]()
        var completed = 0
        for (index, row) in rows.enumerated() {
            let item = try objectID(ids[index])
            if row["code"] != nil && row["code"] as? String != "SUCCESS" {
                results.append(["fileID": item.id, "status": -1, "errMsg": "cloud storage:fail request declined"])
                continue
            }
            guard let returned = row["cloudObjectId"] as? String, returned.utf8.elementsEqual(item.id.utf8) else {
                throw Failure.malformed
            }
            var entry: Object = ["fileID": item.id, "status": 0, "errMsg": "ok"]
            if !deleting {
                let url = try objectURL(row["downloadUrl"] ?? row["downloadUrlEncoded"], path: item.path, upload: false)
                if method == "downloadFile" {
                    // No authorization header on the data leg. Only the URL
                    // supplied for this one object may authorize the download.
                    let result = try await exchange(URLRequest(url: url), limit: Self.fileLimit, transfer: transfer)
                    try result.require([200])
                    try check()
                    let dest = files.makeTempPath(ext: (item.path as NSString).pathExtension)
                    do {
                        try await Self.write(result.bytes, to: dest.fileURL)
                        try check()
                    } catch {
                        try? FileManager.default.removeItem(at: dest.fileURL)
                        throw error
                    }
                    finishTransfer(transfer, size: result.bytes.count)
                    return Self.withID(["tempFilePath": dest.wxPath, "statusCode": result.status], reply.requestID)
                }
                entry["tempFileURL"] = url.absoluteString
                if let age = row["maxAge"] as? Int, age > 0 { entry["maxAge"] = age }
            }
            completed += 1
            results.append(entry)
        }
        guard completed > 0 else { throw Failure("cloud storage rejected all objects", requestID: reply.requestID) }
        return Self.withID(["fileList": results], reply.requestID)
    }

    private nonisolated static func write(_ data: Data, to url: URL) async throws {
        try Task.checkCancellation()
        try data.write(to: url, options: .withoutOverwriting)
    }

    private nonisolated static func read(_ url: URL) async throws -> Data {
        try Task.checkCancellation()
        let meta = try url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey])
        guard meta.isRegularFile == true, meta.isSymbolicLink != true, let size = meta.fileSize,
            (1...fileLimit).contains(size)
        else { throw Failure.invalid }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        guard let bytes = try file.read(upToCount: size + 1), bytes.count == size else { throw Failure.invalid }
        return bytes
    }

    private func upload(_ params: Object, transfer: String?) async throws -> Object {
        guard binding.allowWrites, let file = params["filePath"] as? String,
            ["usr/", "tmp_", "temp/", "store/", "store_"].contains(where: { file.hasPrefix("wxfile://" + $0) }),
            !file.contains("?"), !file.contains("#"), !file.contains("\\"),
            case .local(let url, true) = files.resolve(file)
        else { throw Failure.denied }
        let path = try Self.objectPath(params["cloudPath"])
        var object: Object = ["objectId": path]
        let contentType = params["contentType"] as? String
        if params["contentType"] != nil {
            guard let type = contentType, type.utf8.count <= 120,
                type.split(separator: "/", omittingEmptySubsequences: false).count == 2,
                !type.hasPrefix("/"), !type.hasSuffix("/"),
                type.utf8.allSatisfy({
                    (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0)
                        || [43, 45, 46, 47, 95].contains($0)
                })
            else { throw Failure.invalid }
            object["signedHeader"] = ["content-type": [type]]
        }
        let bytes = try await Self.read(url)
        try check()
        let reply = try await send(
            .init(
                method: "POST", path: "/v1/storages/get-objects-upload-info",
                body: [object], confirmation: "将当前小程序中的文件（\(bytes.count) 字节）上传到 \(path)，可能覆盖已有内容。"))
        guard let rows = try reply.json() as? [Object], rows.count == 1, let row = rows.first,
            row["code"] == nil || row["code"] as? String == "SUCCESS",
            let destination = (row["objectId"] ?? path) as? String, destination.utf8.elementsEqual(path.utf8),
            let signature = Self.token(row["authorization"]), let ticket = Self.token(row["token"]),
            let metadata = Self.token(row["cloudObjectMeta"])
        else { throw Failure.malformed }
        let item = try objectID(row["cloudObjectId"])
        guard item.path.utf8.elementsEqual(path.utf8) else { throw Failure.denied }
        let target = try objectURL(row["uploadUrl"], path: path, upload: true)
        var request = URLRequest(url: target)
        request.httpMethod = "PUT"
        if let contentType { request.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        request.setValue(signature, forHTTPHeaderField: "Authorization")
        request.setValue(ticket, forHTTPHeaderField: "X-Cos-Security-Token")
        request.setValue(metadata, forHTTPHeaderField: "X-Cos-Meta-Fileid")
        request.httpBody = bytes
        let result = try await exchange(request, limit: 65536, transfer: transfer)
        try result.require([200, 201, 204])
        finishTransfer(transfer, size: bytes.count)
        return Self.withID(["fileID": item.id, "statusCode": result.status], reply.requestID)
    }
}
#endif
