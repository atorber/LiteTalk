import Compression
import CryptoKit
import Foundation
import Security
import SwiftUI

// MARK: - Pure-Swift Protobuf Wire Codec & gRPC Client

struct PiliProtobufWriter {
    private(set) var data = Data()

    mutating func writeVarint(_ value: UInt64) {
        var v = value
        while v >= 0x80 {
            data.append(UInt8((v & 0x7F) | 0x80))
            v >>= 7
        }
        data.append(UInt8(v))
    }

    mutating func writeTag(field: Int, wireType: UInt64) {
        writeVarint(UInt64(field) << 3 | wireType)
    }

    mutating func writeInt64(field: Int, value: Int64) {
        writeTag(field: field, wireType: 0)
        writeVarint(UInt64(bitPattern: value))
    }

    mutating func writeUInt64(field: Int, value: UInt64) {
        writeTag(field: field, wireType: 0)
        writeVarint(value)
    }

    mutating func writeInt32(field: Int, value: Int32) {
        writeTag(field: field, wireType: 0)
        writeVarint(UInt64(bitPattern: Int64(value)))
    }

    mutating func writeBool(field: Int, value: Bool) {
        writeTag(field: field, wireType: 0)
        data.append(value ? 1 : 0)
    }

    mutating func writeString(field: Int, value: String) {
        writeBytes(field: field, value: Data(value.utf8))
    }

    mutating func writeBytes(field: Int, value: Data) {
        writeTag(field: field, wireType: 2)
        writeVarint(UInt64(value.count))
        data.append(value)
    }
}

struct PiliProtobufReader {
    let bytes: [UInt8]
    var offset: Int = 0

    init(data: Data) {
        self.bytes = Array(data)
    }

    var hasMore: Bool { offset < bytes.count }

    mutating func readVarint() -> UInt64? {
        var result: UInt64 = 0
        var shift: UInt64 = 0
        while offset < bytes.count && shift < 64 {
            let b = bytes[offset]
            offset += 1
            if shift == 63 && b > 0x01 {
                return nil
            }
            result |= UInt64(b & 0x7F) << shift
            if (b & 0x80) == 0 {
                return result
            }
            shift += 7
        }
        return nil
    }

    mutating func readTag() -> (field: Int, wireType: Int)? {
        guard let raw = readVarint(),
              raw <= UInt64(UInt32.max),
              let field = Int(exactly: raw >> 3),
              field > 0,
              field <= 0x1FFF_FFFF else { return nil }
        return (field, Int(raw & 0x7))
    }

    mutating func readLengthDelimited() -> Data? {
        guard let len = readVarint(),
              let count = Int(exactly: len),
              count >= 0,
              count <= bytes.count - offset else { return nil }
        let sub = Data(bytes[offset..<(offset + count)])
        offset += count
        return sub
    }

    mutating func skip(wireType: Int) -> Bool {
        switch wireType {
        case 0:
            return readVarint() != nil
        case 1:
            guard bytes.count - offset >= 8 else { return false }
            offset += 8
            return true
        case 2:
            return readLengthDelimited() != nil
        case 5:
            guard bytes.count - offset >= 4 else { return false }
            offset += 4
            return true
        default:
            return false
        }
    }
}

// MARK: - gRPC Transport & Danmaku Protobuf Decoder

extension PiliPlusAPIClient {
    private static let maxGRPCDecompressedBytes = 32 * 1024 * 1024

    func postGRPC(path: String, message: Data) async throws -> Data {
        await ensureBuvidIfNeeded()
        guard let url = URL(string: "https://grpc.biliapi.net" + path) else {
            throw PiliAPIError.invalidURL
        }
        var framed = Data(capacity: 5 + message.count)
        framed.append(0)
        var beLen = UInt32(message.count).bigEndian
        withUnsafeBytes(of: &beLen) { framed.append(contentsOf: $0) }
        framed.append(message)

        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.httpBody = framed
        req.setValue("application/grpc", forHTTPHeaderField: "Content-Type")
        req.setValue("identity", forHTTPHeaderField: "te")
        req.setValue("gzip", forHTTPHeaderField: "grpc-encoding")
        req.setValue("gzip,identity", forHTTPHeaderField: "grpc-accept-encoding")
        req.setValue("1", forHTTPHeaderField: "x-bili-aurora-eid")
        req.setValue("Dalvik/2.1.0 (Linux; U; Android 14; iPhone OS) 8.43.0 os/android model/iPhone mobi_app/android build/8430300 channel/bili innerVer/8430300 c_locale/zh_CN s_locale/zh_CN", forHTTPHeaderField: "User-Agent")

        let buvid = credentials.buvid3.isEmpty ? "XY0000000000000000000000000000000000" : credentials.buvid3
        req.setValue(buvid, forHTTPHeaderField: "buvid")
        if !credentials.accessKey.isEmpty {
            req.setValue("identify_v1 \(credentials.accessKey)", forHTTPHeaderField: "authorization")
        }
        if !PiliPlusCredentialStore.shared.guestMode && !credentials.sessdata.isEmpty {
            req.setValue("SESSDATA=\(credentials.sessdata); buvid3=\(buvid)", forHTTPHeaderField: "Cookie")
        }

        var meta = PiliProtobufWriter()
        if !credentials.accessKey.isEmpty { meta.writeString(field: 1, value: credentials.accessKey) }
        meta.writeString(field: 2, value: "android")
        meta.writeString(field: 3, value: "android")
        meta.writeString(field: 4, value: "bili")
        meta.writeInt32(field: 5, value: 8430300)
        meta.writeString(field: 6, value: buvid)
        meta.writeInt32(field: 7, value: 1)
        req.setValue(meta.data.base64EncodedString(), forHTTPHeaderField: "x-bili-metadata-bin")

        var device = PiliProtobufWriter()
        device.writeInt32(field: 1, value: 1)
        device.writeInt32(field: 2, value: 8430300)
        device.writeString(field: 3, value: buvid)
        device.writeString(field: 5, value: "android")
        device.writeString(field: 6, value: "android")
        device.writeString(field: 7, value: "bili")
        req.setValue(device.data.base64EncodedString(), forHTTPHeaderField: "x-bili-device-bin")

        var fawkes = PiliProtobufWriter()
        fawkes.writeString(field: 1, value: "android")
        fawkes.writeString(field: 2, value: "prod")
        req.setValue(fawkes.data.base64EncodedString(), forHTTPHeaderField: "x-bili-fawkes-req-bin")

        var network = PiliProtobufWriter()
        network.writeInt32(field: 1, value: 1)
        req.setValue(network.data.base64EncodedString(), forHTTPHeaderField: "x-bili-network-bin")

        var locale = PiliProtobufWriter()
        var cLoc = PiliProtobufWriter()
        cLoc.writeString(field: 1, value: "zh")
        cLoc.writeString(field: 3, value: "CN")
        locale.writeBytes(field: 1, value: cLoc.data)
        req.setValue(locale.data.base64EncodedString(), forHTTPHeaderField: "x-bili-locale-bin")

        let (rawData, response) = try await session.data(for: req)
        if let http = response as? HTTPURLResponse {
            if let grpcStatus = http.value(forHTTPHeaderField: "Grpc-Status"), grpcStatus != "0", !grpcStatus.isEmpty {
                let msg = http.value(forHTTPHeaderField: "Grpc-Message") ?? "gRPC error \(grpcStatus)"
                throw PiliAPIError.server(code: Int(grpcStatus) ?? -1, message: msg.removingPercentEncoding ?? msg)
            }
        }
        guard rawData.count >= 5 else { throw PiliAPIError.decodeFailed }
        let compressed = rawData[0] == 1
        let len = (UInt32(rawData[1]) << 24) | (UInt32(rawData[2]) << 16) | (UInt32(rawData[3]) << 8) | UInt32(rawData[4])
        let clampedLen = min(rawData.count - 5, Int(len))
        let payload = rawData.subdata(in: 5..<(5 + clampedLen))
        if compressed {
            guard let inflated = Self.gunzipOrZlibDecompress(payload) else {
                throw PiliAPIError.decodeFailed
            }
            return inflated
        }
        return payload
    }

    static func gunzipOrZlibDecompress(_ data: Data) -> Data? {
        guard !data.isEmpty else { return Data() }
        var deflateSlice = data
        // RFC 1952 GZIP header check (1f 8b 08)
        if data.count >= 10, data[0] == 0x1F, data[1] == 0x8B, data[2] == 0x08 {
            let flg = data[3]
            var idx = 10
            if (flg & 0x04) != 0 {
                guard idx + 2 <= data.count else { return nil }
                let xlen = Int(data[idx]) | (Int(data[idx + 1]) << 8)
                guard xlen >= 0, idx + 2 <= data.count - xlen else { return nil }
                idx += 2 + xlen
            }
            if (flg & 0x08) != 0 {
                while idx < data.count && data[idx] != 0 { idx += 1 }
                guard idx < data.count else { return nil }
                idx += 1
            }
            if (flg & 0x10) != 0 {
                while idx < data.count && data[idx] != 0 { idx += 1 }
                guard idx < data.count else { return nil }
                idx += 1
            }
            if (flg & 0x02) != 0 {
                guard idx + 2 <= data.count else { return nil }
                idx += 2
            }
            guard idx <= data.count else { return nil }
            if data.count - idx > 8 {
                deflateSlice = data.subdata(in: idx..<(data.count - 8))
            } else if idx < data.count {
                deflateSlice = data.subdata(in: idx..<data.count)
            } else {
                return Data()
            }
        } else if data.count > 2, data[0] == 0x78 {
            // zlib wrapper
            deflateSlice = data.subdata(in: 2..<data.count)
        }

        guard !deflateSlice.isEmpty else { return Data() }
        guard deflateSlice.count <= maxGRPCDecompressedBytes else { return nil }

        var dstCap = min(
            maxGRPCDecompressedBytes,
            max(65_536, min(deflateSlice.count, 2 * 1024 * 1024) * 8)
        )
        while true {
            var out = Data(count: dstCap)
            let decoded = deflateSlice.withUnsafeBytes { srcBuf -> Int in
                guard let srcPtr = srcBuf.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                return out.withUnsafeMutableBytes { dstBuf -> Int in
                    guard let dstPtr = dstBuf.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                    return compression_decode_buffer(dstPtr, dstCap, srcPtr, deflateSlice.count, nil, COMPRESSION_ZLIB)
                }
            }
            guard decoded > 0 else { return nil }
            if decoded < dstCap {
                out.count = decoded
                return out
            }
            if dstCap >= maxGRPCDecompressedBytes {
                return nil
            }
            dstCap = min(maxGRPCDecompressedBytes, dstCap * 2)
        }
    }

    // MARK: - Multi-Segment Protobuf Danmaku (/x/v2/dm/web/seg.so)

    func fetchDanmakuSegments(aid: Int, cid: Int, durationSeconds: Int) async -> [PiliDanmakuItem] {
        guard cid > 0 else { return [] }
        let totalSegments = max(1, min(12, Int(ceil(Double(max(1, durationSeconds)) / 360.0))))
        var collected: [PiliDanmakuItem] = []

        await withTaskGroup(of: [PiliDanmakuItem].self) { group in
            for segIdx in 1...totalSegments {
                group.addTask {
                    await self.fetchSingleDanmakuSegment(aid: aid, cid: cid, segmentIndex: segIdx)
                }
            }
            for await batch in group {
                collected.append(contentsOf: batch)
            }
        }

        if collected.isEmpty {
            return await fetchDanmaku(cid: cid)
        }
        return collected.sorted { $0.timeSeconds < $1.timeSeconds }
    }

    private func fetchSingleDanmakuSegment(aid: Int, cid: Int, segmentIndex: Int) async -> [PiliDanmakuItem] {
        var comps = URLComponents(string: "https://api.bilibili.com/x/v2/dm/web/seg.so")!
        comps.queryItems = [
            URLQueryItem(name: "type", value: "1"),
            URLQueryItem(name: "oid", value: "\(cid)"),
            URLQueryItem(name: "pid", value: "\(max(0, aid))"),
            URLQueryItem(name: "segment_index", value: "\(segmentIndex)")
        ]
        guard let url = comps.url else { return [] }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        if !PiliPlusCredentialStore.shared.guestMode {
            let cookie = credentials.cookieHeader(includeAuth: true)
            if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        }
        guard let (data, resp) = try? await session.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200,
              !data.isEmpty else {
            return []
        }
        return Self.parseDmSegMobileReply(data: data)
    }

    static func parseDmSegMobileReply(data: Data) -> [PiliDanmakuItem] {
        var items: [PiliDanmakuItem] = []
        var reader = PiliProtobufReader(data: data)
        while let (field, wireType) = reader.readTag() {
            if field == 1 && wireType == 2, let elemData = reader.readLengthDelimited() {
                if let item = parseDanmakuElem(data: elemData) {
                    items.append(item)
                }
            } else if !reader.skip(wireType: wireType) {
                break
            }
        }
        return items
    }

    private static func parseDanmakuElem(data: Data) -> PiliDanmakuItem? {
        var reader = PiliProtobufReader(data: data)
        var id: Int64 = 0
        var progressMs: Int32 = 0
        var modeRaw: Int32 = 1
        var fontSize: Int32 = 25
        var color: UInt32 = 0xFFFFFF
        var midHash = ""
        var content = ""
        var weight = 0
        var pool = 0
        var colorful = false

        while let (field, wireType) = reader.readTag() {
            switch (field, wireType) {
            case (1, 0): id = Int64(bitPattern: reader.readVarint() ?? 0)
            case (2, 0): progressMs = Int32(truncatingIfNeeded: reader.readVarint() ?? 0)
            case (3, 0): modeRaw = Int32(truncatingIfNeeded: reader.readVarint() ?? 1)
            case (4, 0): fontSize = Int32(truncatingIfNeeded: reader.readVarint() ?? 25)
            case (5, 0): color = UInt32(truncatingIfNeeded: reader.readVarint() ?? 0xFFFFFF)
            case (6, 2):
                if let d = reader.readLengthDelimited() { midHash = String(decoding: d, as: UTF8.self) }
            case (7, 2):
                if let d = reader.readLengthDelimited() { content = String(decoding: d, as: UTF8.self) }
            case (9, 0): weight = Int(truncatingIfNeeded: reader.readVarint() ?? 0)
            case (11, 0): pool = Int(truncatingIfNeeded: reader.readVarint() ?? 0)
            case (14, 0): colorful = (reader.readVarint() ?? 0) > 0
            default:
                if !reader.skip(wireType: wireType) { break }
            }
        }

        let trimmed = content.trimmingCharacters(in: .newlines)
        guard !trimmed.isEmpty else { return nil }
        let mode = PiliDanmakuItem.Mode(rawValue: Int(modeRaw)) ?? .scroll
        let size = max(13, min(28, CGFloat(fontSize) * 0.72))
        return PiliDanmakuItem(
            id: id > 0 ? "\(id)" : "\(progressMs)_\(trimmed.hashValue)",
            timeSeconds: Double(max(0, progressMs)) / 1000.0,
            mode: mode,
            fontSize: size,
            colorRGB: color == 0 ? 0xFFFFFF : color,
            text: trimmed,
            rawDmid: id,
            userHash: midHash,
            pool: pool,
            weight: weight,
            colorful: colorful,
            isMine: false
        )
    }

    func recallDanmaku(cid: Int, dmid: Int64) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/dm/recall",
            form: ["cid": "\(cid)", "dmid": "\(dmid)", "type": "1"],
            requireLogin: true
        )
    }

    func fetchOnlineTotal(aid: Int, bvid: String, cid: Int) async -> String {
        guard cid > 0 else { return "" }
        var q: [String: String] = ["cid": "\(cid)"]
        if !bvid.isEmpty { q["bvid"] = bvid } else if aid > 0 { q["aid"] = "\(aid)" }
        guard let d = try? await getData("https://api.bilibili.com/x/player/online/total", query: q, includeAuth: true) as? [String: Any] else {
            return ""
        }
        return (d["total"] as? String) ?? ""
    }

    // MARK: - Reply Dialog / Folded / Translate / Search / Anti-Fraud / Subject

    func translateReply(oid: Int64, type: Int = 1, rpid: Int64) async throws -> String {
        var writer = PiliProtobufWriter()
        writer.writeInt64(field: 1, value: oid)
        writer.writeInt64(field: 2, value: Int64(type))
        writer.writeInt64(field: 3, value: rpid)
        if let resp = try? await postGRPC(path: "/bilibili.main.community.reply.v1.Reply/TranslateReply", message: writer.data) {
            var reader = PiliProtobufReader(data: resp)
            while let (field, wireType) = reader.readTag() {
                if field == 1 && wireType == 2, let bytes = reader.readLengthDelimited() {
                    let translated = String(decoding: bytes, as: UTF8.self)
                    if !translated.isEmpty { return translated }
                } else if !reader.skip(wireType: wireType) {
                    break
                }
            }
        }
        throw PiliAPIError.server(code: -1, message: "暂无法翻译该评论")
    }

    func fetchReplyDialog(oid: Int64, type: Int = 1, root: Int64, rpid: Int64) async throws -> [PiliReplyItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v2/reply/dialog/cursor",
            query: ["oid": "\(oid)", "type": "\(type)", "root": "\(root)", "dialog": "\(rpid)", "size": "30"],
            includeAuth: true
        )
        let d = raw as? [String: Any] ?? [:]
        return (d["replies"] as? [[String: Any]] ?? []).compactMap(Self.parseReply)
    }

    func fetchFoldedReplies(oid: Int64, type: Int = 1, root: Int64) async throws -> [PiliReplyItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/v2/reply/reply",
            query: ["oid": "\(oid)", "type": "\(type)", "root": "\(root)", "ps": "30", "pn": "1"],
            includeAuth: true
        )
        let d = raw as? [String: Any] ?? [:]
        return (d["replies"] as? [[String: Any]] ?? []).compactMap(Self.parseReply)
    }

    func searchReplies(oid: Int64, type: Int = 1, keyword: String, page: Int = 1) async throws -> [PiliReplyItem] {
        let all = try await fetchRepliesOrdered(oid: oid, type: type, page: page, sort: 2)
        let trimmed = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return all }
        return all.filter { $0.message.localizedCaseInsensitiveContains(trimmed) || $0.uname.localizedCaseInsensitiveContains(trimmed) }
    }

    func modifyReplySubject(oid: Int64, type: Int = 1, state: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/subject/modify",
            form: ["oid": "\(oid)", "type": "\(type)", "action": "\(state)"],
            requireLogin: true
        )
    }

    func checkReplyVisibility(oid: Int64, rpid: Int64, type: Int = 1) async -> String {
        let guestClient = session
        guard let url = URL(string: "https://api.bilibili.com/x/v2/reply/reply?oid=\(oid)&type=\(type)&root=\(rpid)&pn=1&ps=1") else {
            return "检测失败"
        }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        if let (data, _) = try? await guestClient.data(for: req),
           let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let code = root["code"] as? Int ?? -1
            if code == 0 { return "正常可见" }
            if code == 12022 || code == 12002 { return "已被屏蔽/删除" }
            return "仅自己可见 (\(code))"
        }
        return "待确认"
    }

    // MARK: - Feed / Search / PGC Parity

    func fetchRecommendFeedApp(freshIdx: Int) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://app.bilibili.com/x/v2/feed/index",
            query: ["idx": "\(freshIdx)", "pull": "true", "mobi_app": "iphone"],
            includeAuth: !PiliPlusSettingsStore.shared.snapshot.anonymousForRecommend
        )
        guard let d = raw as? [String: Any], let items = d["items"] as? [[String: Any]] else {
            return try await fetchRecommendFeed(freshIdx: freshIdx)
        }
        let parsed = items.compactMap { row -> PiliVideoItem? in
            let cardType = (row["card_type"] as? String) ?? ""
            guard cardType.contains("small_cover") || row["player_args"] != nil else { return nil }
            let param = Int((row["param"] as? String) ?? "0") ?? 0
            let playerArgs = row["player_args"] as? [String: Any]
            let aid = (playerArgs?["aid"] as? Int) ?? param
            let cid = (playerArgs?["cid"] as? Int) ?? 0
            let duration = (playerArgs?["duration"] as? Int) ?? 0
            let args = row["args"] as? [String: Any]
            let title = (row["title"] as? String) ?? ""
            let cover = (row["cover"] as? String) ?? ""
            let upName = (args?["up_name"] as? String) ?? ""
            let upID = (args?["up_id"] as? Int) ?? 0
            let tname = (args?["rname"] as? String) ?? ""
            guard aid > 0, !title.isEmpty else { return nil }
            return PiliVideoItem(
                aid: aid,
                bvid: (row["bvid"] as? String) ?? "",
                cid: cid,
                title: title,
                coverURL: PiliFormat.httpsURL(cover),
                authorName: upName,
                authorMid: upID,
                durationSeconds: duration,
                viewCount: Self.parsePlayText((row["cover_left_text_1"] as? String) ?? "0"),
                danmakuCount: Self.parsePlayText((row["cover_left_text_2"] as? String) ?? "0"),
                tname: tname
            )
        }
        return parsed.isEmpty ? (try await fetchRecommendFeed(freshIdx: freshIdx)) : parsed
    }

    func fetchSearchDefaultWord() async -> String {
        guard let d = try? await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/default",
            wbi: true,
            includeAuth: true
        ) as? [String: Any] else { return "" }
        return (d["show_name"] as? String) ?? ""
    }

    func searchBangumi(keyword: String, type: String = "media_bangumi", page: Int = 1) async throws -> [PiliBangumiItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/type",
            query: ["search_type": type, "keyword": keyword, "page": "\(page)"],
            wbi: true,
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["result"] as? [[String: Any]] else { return [] }
        return list.compactMap { row -> PiliBangumiItem? in
            let sid = (row["season_id"] as? Int) ?? 0
            guard sid > 0 else { return nil }
            let rawTitle = (row["title"] as? String) ?? ""
            let cleanTitle = rawTitle.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
            let mediaScore = row["media_score"] as? [String: Any]
            let score = mediaScore?["score"].map { "\($0)" } ?? ""
            return PiliBangumiItem(
                seasonId: sid,
                title: cleanTitle,
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                badge: (row["season_type_name"] as? String) ?? "",
                newEpDesc: (row["index_show"] as? String) ?? "",
                score: score,
                viewCount: 0,
                firstAid: 0,
                firstBvid: "",
                firstCid: 0
            )
        }
    }

    func fetchPGCTimeline(types: Int = 1, before: Int = 6, after: Int = 6) async throws -> [PiliTimelineDay] {
        let raw = try await getData(
            "https://api.bilibili.com/pgc/web/timeline",
            query: ["types": "\(types)", "before": "\(before)", "after": "\(after)"],
            includeAuth: true
        )
        guard let list = raw as? [[String: Any]] else { return [] }
        return list.map { day in
            let eps = (day["episodes"] as? [[String: Any]] ?? []).compactMap { ep -> PiliBangumiItem? in
                let sid = ep["season_id"] as? Int ?? 0
                guard sid > 0 else { return nil }
                return PiliBangumiItem(
                    seasonId: sid,
                    title: (ep["title"] as? String) ?? "",
                    coverURL: PiliFormat.httpsURL((ep["cover"] as? String) ?? ""),
                    badge: (ep["pub_time"] as? String) ?? "",
                    newEpDesc: (ep["pub_index"] as? String) ?? "",
                    score: "",
                    viewCount: 0,
                    firstAid: 0,
                    firstBvid: "",
                    firstCid: 0
                )
            }
            return PiliTimelineDay(
                dayOfWeek: day["day_of_week"] as? Int ?? 1,
                date: (day["date"] as? String) ?? "",
                isToday: (day["is_today"] as? Int ?? 0) == 1,
                episodes: eps
            )
        }
    }

    // MARK: - Favorites Full Tabs & WatchLater

    func fetchFavPgc(type: Int = 1, page: Int = 1, followStatus: Int = 0, mid: Int? = nil) async throws -> [PiliBangumiItem] {
        var uid = mid ?? 0
        if uid == 0, let acc = try? await fetchAccountInfo() { uid = acc.mid }
        guard uid > 0 else { return [] }
        var q: [String: String] = ["type": "\(type)", "pn": "\(page)", "ps": "20", "vmid": "\(uid)"]
        if followStatus > 0 { q["follow_status"] = "\(followStatus)" }
        let raw = try await getData("https://api.bilibili.com/x/space/bangumi/follow/list", query: q, includeAuth: true)
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { row -> PiliBangumiItem? in
            let sid = row["season_id"] as? Int ?? 0
            guard sid > 0 else { return nil }
            let newEp = row["new_ep"] as? [String: Any]
            return PiliBangumiItem(
                seasonId: sid,
                title: (row["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                badge: (row["badge"] as? String) ?? "",
                newEpDesc: (newEp?["index_show"] as? String) ?? (row["progress"] as? String) ?? "",
                score: "",
                viewCount: 0,
                firstAid: 0,
                firstBvid: "",
                firstCid: 0
            )
        }
    }

    func fetchFavArticles(page: Int = 1) async throws -> [PiliArticleListItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/opus/feed/fav",
            query: ["page": "\(page)", "page_size": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let items = d["items"] as? [[String: Any]] else { return [] }
        return items.compactMap { item -> PiliArticleListItem? in
            let opusID = (item["opus_id"] as? String) ?? ""
            let cvID = Int(opusID) ?? abs(opusID.hashValue)
            return PiliArticleListItem(
                cvID: cvID,
                title: (item["content"] as? String) ?? "专栏/图文",
                summary: (item["pub_time"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                authorName: (item["author_name"] as? String) ?? "",
                viewCount: 0,
                likeCount: 0
            )
        }
    }

    func fetchFavCheeses(page: Int = 1) async throws -> [PiliSubscriptionItem] {
        let raw = try await getData(
            "https://api.bilibili.com/pugv/app/web/favorite/page",
            query: ["pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let items = d["items"] as? [[String: Any]] else { return [] }
        return items.compactMap { row -> PiliSubscriptionItem? in
            let sid = row["season_id"] as? Int ?? 0
            guard sid > 0 else { return nil }
            return PiliSubscriptionItem(
                seasonID: sid,
                title: (row["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                upperName: (row["up_name"] as? String) ?? "",
                upperMid: row["up_mid"] as? Int ?? 0,
                mediaCount: row["ep_count"] as? Int ?? 0
            )
        }
    }

    func fetchFavTopics(page: Int = 1) async throws -> [PiliDynamicTopic] {
        let raw = try await getData(
            "https://api.bilibili.com/x/topic/web/fav/list",
            query: ["page_num": "\(page)", "page_size": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = (d["topic_list"] as? [String: Any])?["topic_items"] as? [[String: Any]] else { return [] }
        return list.compactMap { row -> PiliDynamicTopic? in
            guard let id = row["id"] as? Int else { return nil }
            return PiliDynamicTopic(
                topicID: id,
                name: (row["name"] as? String) ?? "",
                viewCount: row["view"] as? Int ?? 0,
                discussCount: row["discuss"] as? Int ?? 0
            )
        }
    }

    func fetchFavNotes(page: Int = 1) async throws -> [PiliArticleListItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/note/publish/list/user",
            query: ["pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.enumerated().map { idx, row in
            PiliArticleListItem(
                cvID: row["cvid"] as? Int ?? idx,
                title: (row["title"] as? String) ?? "视频笔记",
                summary: (row["summary"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["arc_cover"] as? String) ?? ""),
                authorName: "",
                viewCount: 0,
                likeCount: 0
            )
        }
    }

    func cleanFavFolder(mediaID: Int64) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/resource/clean",
            form: ["media_id": "\(mediaID)"],
            requireLogin: true
        )
    }

    func unfavAllResources(rid: Int64, type: Int = 2) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/resource/unfav-all",
            form: ["rid": "\(rid)", "type": "\(type)"],
            requireLogin: true
        )
    }

    func favOrUnfavExternalFolder(mediaID: Int64, fav: Bool) async throws {
        let endpoint = fav ? "https://api.bilibili.com/x/v3/fav/folder/fav" : "https://api.bilibili.com/x/v3/fav/folder/unfav"
        _ = try await postForm(endpoint, form: ["media_id": "\(mediaID)"], requireLogin: true)
    }

    func sortFavResources(mediaID: Int64, sortedEntries: [(aid: Int, insertAfterAID: Int?)]) async throws {
        let pairs = sortedEntries.map { "\($0.insertAfterAID ?? 0):0,\($0.aid):2" }.joined(separator: ";")
        _ = try await postForm(
            "https://api.bilibili.com/x/v3/fav/resource/sort",
            form: ["media_id": "\(mediaID)", "sort": pairs],
            requireLogin: true
        )
    }

    func copyOrMoveWatchLaterToFav(targetMediaID: Int64, aids: [Int], move: Bool) async throws {
        let url = move ? "https://api.bilibili.com/x/v2/history/toview/move" : "https://api.bilibili.com/x/v2/history/toview/copy"
        guard let acc = try? await fetchAccountInfo() else { throw PiliAPIError.loginRequired }
        _ = try await postForm(
            url,
            form: [
                "src_media_id": "\(acc.mid)",
                "tar_media_id": "\(targetMediaID)",
                "resources": aids.map { "\($0):2" }.joined(separator: ",")
            ],
            requireLogin: true
        )
    }

    // MARK: - User Space Extended / Account Security

    func fetchUserVideosSorted(mid: Int, order: String = "pubdate", page: Int = 1) async throws -> [PiliVideoItem] {
        let raw = try await getData(
            "https://api.bilibili.com/x/space/wbi/arc/search",
            query: ["mid": "\(mid)", "ps": "30", "pn": "\(page)", "order": order],
            wbi: true,
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = (d["list"] as? [String: Any])?["vlist"] as? [[String: Any]] else { return [] }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func fetchUpowerRank(upMid: Int, page: Int = 1) async throws -> [PiliUpowerRankUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/upower/up/member/rank/v2",
            query: ["up_mid": "\(upMid)", "pn": "\(page)", "ps": "30"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any],
              let list = d["rank_info"] as? [[String: Any]] else { return [] }
        return list.enumerated().compactMap { idx, row in
            guard let uid = row["mid"] as? Int else { return nil }
            return PiliUpowerRankUser(
                uid: uid,
                nickname: (row["nickname"] as? String) ?? "UID \(uid)",
                avatar: PiliFormat.httpsURL((row["avatar"] as? String) ?? ""),
                rank: row["rank"] as? Int ?? (idx + 1),
                dayDesc: (row["day"] as? String) ?? ""
            )
        }
    }

    func fetchSameFollowing(mid: Int, page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/same/followings",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "30"],
            includeAuth: true
        )
        return Self.parseRelationUsersList(raw)
    }

    func fetchFollowedUp(mid: Int, page: Int = 1) async throws -> [PiliRelationUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/relation/followings/followed_upper",
            query: ["vmid": "\(mid)", "pn": "\(page)", "ps": "30"],
            includeAuth: true
        )
        return Self.parseRelationUsersList(raw)
    }

    private static func parseRelationUsersList(_ raw: Any) -> [PiliRelationUser] {
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { row in
            guard let mid = row["mid"] as? Int else { return nil }
            return PiliRelationUser(
                mid: mid,
                uname: (row["uname"] as? String) ?? "",
                face: PiliFormat.httpsURL((row["face"] as? String) ?? ""),
                sign: (row["sign"] as? String) ?? "",
                isFollowing: true,
                tagIDs: []
            )
        }
    }

    func fetchUserRealName(mid: Int) async -> String {
        guard let d = try? await getData("https://api.bilibili.com/x/member/app/up/realname", query: ["up_mid": "\(mid)"], includeAuth: true) as? [String: Any] else {
            return ""
        }
        return (d["name"] as? String) ?? ""
    }

    func fetchMoralLog() async throws -> [PiliMoralLogItem] {
        let raw = try await getData("https://api.bilibili.com/x/member/web/moral/log", includeAuth: true)
        guard let d = raw as? [String: Any], let list = d["list"] as? [[String: Any]] else { return [] }
        return list.enumerated().map { idx, row in
            PiliMoralLogItem(
                id: "\(idx)_\(row["time"] as? String ?? "")",
                timeText: (row["time"] as? String) ?? "",
                reason: (row["reason"] as? String) ?? "节操变动",
                delta: (row["delta"] as? Double) ?? Double(row["delta"] as? Int ?? 0)
            )
        }
    }

    func claimVipDailyExp() async throws {
        guard let acc = try? await fetchAccountInfo() else { throw PiliAPIError.loginRequired }
        _ = try await postForm(
            "https://api.bilibili.com/x/vip/experience/add",
            form: ["mid": "\(acc.mid)"],
            requireLogin: true
        )
    }

    // MARK: - Live Report / Silent / Trace & Dynamics / Messages Parity

    func reportLiveDanmaku(roomID: Int, uid: Int, msg: String, reason: String = "违法违规", reasonID: Int = 1) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/xlive/web-ucenter/v1/dMReport/Report",
            form: [
                "id": "0",
                "roomid": "\(roomID)",
                "tuid": "\(uid)",
                "msg": msg,
                "reason": reason,
                "reason_id": "\(reasonID)",
                "ts": "\(Int(Date().timeIntervalSince1970))"
            ],
            requireLogin: true
        )
    }

    func reportLiveSuperChat(roomID: Int, scID: Int64, uid: Int, msg: String, reason: String = "违法违规") async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/av/v1/SuperChat/report",
            form: [
                "id": "\(scID)",
                "roomid": "\(roomID)",
                "uid": "\(uid)",
                "msg": msg,
                "reason": reason,
                "ts": "\(Int(Date().timeIntervalSince1970))"
            ],
            requireLogin: true
        )
    }

    func setLiveSilent(type: String, level: Int) async throws {
        _ = try await postForm(
            "https://api.live.bilibili.com/liveact/user_silent",
            form: ["type": type, "level": "\(level)"],
            requireLogin: true
        )
    }

    func fetchLiveConfigPlugs() async -> [String: Any] {
        (try? await getData("https://api.live.bilibili.com/xlive/web-ucenter/v1/labs/ConfigPlugs", includeAuth: true) as? [String: Any]) ?? [:]
    }

    func sendLiveTraceHeartbeat(roomID: Int, parentAreaID: Int = 0, areaID: Int = 0) async {
        _ = try? await postForm(
            "https://live-trace.bilibili.com/xlive/data-interface/v1/x25Kn/E",
            form: [
                "id": "[\(parentAreaID),\(areaID),0,\(roomID)]",
                "device": "[\"AUTO8817\",\"iphone\"]",
                "ts": "\(Int(Date().timeIntervalSince1970 * 1000))",
                "is_patch": "0",
                "heart_beat": "[]"
            ],
            requireLogin: false
        )
    }

    func fetchDynamicReactions(dynID: String, offset: String = "") async throws -> [PiliDynamicReactionUser] {
        var q: [String: String] = ["id": dynID]
        if !offset.isEmpty { q["offset"] = offset }
        let raw = try await getData("https://api.bilibili.com/x/polymer/web-dynamic/v1/detail/reaction", query: q, includeAuth: true)
        guard let d = raw as? [String: Any], let items = d["items"] as? [[String: Any]] else { return [] }
        return items.compactMap { row -> PiliDynamicReactionUser? in
            let mid = row["mid"] as? Int ?? 0
            guard mid > 0 else { return nil }
            return PiliDynamicReactionUser(
                mid: mid,
                name: (row["name"] as? String) ?? "UID \(mid)",
                face: PiliFormat.httpsURL((row["face"] as? String) ?? ""),
                actionDesc: (row["action"] as? String) ?? "点赞了"
            )
        }
    }

    func setDynamicPrivateVisibility(dynID: String, onlySelf: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/dynamic/feed/dyn/private_pub_setting",
            form: ["dyn_id": dynID, "action": onlySelf ? "private" : "public"],
            requireLogin: true
        )
    }

    func voteDynamic(voteID: Int, optionIndices: [Int], dynID: String = "") async throws {
        var body: [String: Any] = ["vote_id": voteID, "votes": optionIndices]
        if !dynID.isEmpty, let id = Int(dynID) { body["dynamic_id"] = id }
        _ = try await postJSON("https://api.bilibili.com/x/vote/do_vote", body: body, requireLogin: true)
    }

    func fetchDynamicUnreadCount() async -> Int {
        if let raw = try? await getData(
            "https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/all/update",
            query: ["type": "all"],
            includeAuth: true
        ) as? [String: Any] {
            return raw["update_num"] as? Int ?? 0
        }
        return 0
    }

    func checkDynamicVisibility(dynID: String) async -> String {
        guard let url = URL(string: "https://api.bilibili.com/x/polymer/web-dynamic/v1/detail?id=\(dynID)") else {
            return "检测失败"
        }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        if let (data, _) = try? await session.data(for: req),
           let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            let code = root["code"] as? Int ?? -1
            return code == 0 ? "动态正常公开可见" : "状态异常或不可见 (\(code))"
        }
        return "待确认"
    }

    func fetchMsgLikeDetail(cardID: String, page: Int = 1) async throws -> [PiliMsgLikeDetailUser] {
        let raw = try await getData(
            "https://api.bilibili.com/x/msgfeed/like_detail",
            query: ["card_id": cardID, "pn": "\(page)", "ps": "20"],
            includeAuth: true
        )
        guard let d = raw as? [String: Any], let items = d["items"] as? [[String: Any]] else { return [] }
        return items.compactMap { row -> PiliMsgLikeDetailUser? in
            let user = row["user"] as? [String: Any]
            let mid = user?["mid"] as? Int ?? 0
            guard mid > 0 else { return nil }
            return PiliMsgLikeDetailUser(
                mid: mid,
                nickname: (user?["nickname"] as? String) ?? "UID \(mid)",
                avatar: PiliFormat.httpsURL((user?["avatar"] as? String) ?? ""),
                likeTime: TimeInterval(row["like_time"] as? Int ?? 0)
            )
        }
    }

    func reportWhisperMessage(accusedUID: Int64, reasonType: Int = 1, reasonDesc: String = "违规内容", msgContent: String) async throws {
        _ = try await postForm(
            "https://api.vc.bilibili.com/x/bplus/im/report/add",
            form: [
                "accused_uid": "\(accusedUID)",
                "reason_type": "\(reasonType)",
                "reason_desc": reasonDesc,
                "comment": "{\"content\":\"\(msgContent.replacingOccurrences(of: "\"", with: ""))\"}",
                "extra": "{}"
            ],
            requireLogin: true
        )
    }

    func fetchWhisperBlockDetails() async -> PiliWhisperBlockListResult {
        if let raw = try? await postGRPC(path: "/bilibili.app.im.v1.im/KeywordBlockingList", message: Data()) {
            var reader = PiliProtobufReader(data: raw)
            var words: [String] = []
            var listLimit = 20
            var charLimit = 20
            var limitText = ""
            while let (field, wireType) = reader.readTag() {
                if field == 1 && wireType == 2, let bytes = reader.readLengthDelimited() {
                    var itemReader = PiliProtobufReader(data: bytes)
                    var extracted = ""
                    while let (subF, subW) = itemReader.readTag() {
                        if subF == 1 && subW == 2, let strBytes = itemReader.readLengthDelimited() {
                            extracted = String(decoding: strBytes, as: UTF8.self)
                        } else if !itemReader.skip(wireType: subW) {
                            break
                        }
                    }
                    if extracted.isEmpty {
                        extracted = String(decoding: bytes, as: UTF8.self)
                    }
                    if !extracted.isEmpty { words.append(extracted) }
                } else if field == 2 && wireType == 0, let v = reader.readVarint() {
                    listLimit = Int(v)
                } else if field == 3 && wireType == 0, let v = reader.readVarint() {
                    charLimit = Int(v)
                } else if field == 4 && wireType == 2, let b = reader.readLengthDelimited() {
                    limitText = String(decoding: b, as: UTF8.self)
                } else if !reader.skip(wireType: wireType) {
                    break
                }
            }
            if !words.isEmpty {
                UserDefaults.standard.set(words, forKey: "litetalk.piliplus.whisperBlockWords")
            }
            return PiliWhisperBlockListResult(
                items: words.isEmpty ? (UserDefaults.standard.stringArray(forKey: "litetalk.piliplus.whisperBlockWords") ?? []) : words,
                listLimit: listLimit,
                charLimit: charLimit,
                listLimitText: limitText
            )
        }
        let local = UserDefaults.standard.stringArray(forKey: "litetalk.piliplus.whisperBlockWords") ?? []
        return PiliWhisperBlockListResult(items: local, listLimit: 20, charLimit: 20, listLimitText: "")
    }

    func fetchWhisperBlockKeywords() async -> [String] {
        await fetchWhisperBlockDetails().items
    }

    func addWhisperBlockKeyword(_ keyword: String) async {
        var words = UserDefaults.standard.stringArray(forKey: "litetalk.piliplus.whisperBlockWords") ?? []
        if !words.contains(keyword) {
            words.append(keyword)
            UserDefaults.standard.set(words, forKey: "litetalk.piliplus.whisperBlockWords")
        }
        var writer = PiliProtobufWriter()
        writer.writeString(field: 1, value: keyword)
        _ = try? await postGRPC(path: "/bilibili.app.im.v1.im/KeywordBlockingAdd", message: writer.data)
    }

    func deleteWhisperBlockKeyword(_ keyword: String) async {
        var words = UserDefaults.standard.stringArray(forKey: "litetalk.piliplus.whisperBlockWords") ?? []
        words.removeAll { $0 == keyword }
        UserDefaults.standard.set(words, forKey: "litetalk.piliplus.whisperBlockWords")
        var writer = PiliProtobufWriter()
        writer.writeString(field: 1, value: keyword)
        _ = try? await postGRPC(path: "/bilibili.app.im.v1.im/KeywordBlockingDelete", message: writer.data)
    }

    // MARK: - CDN Speed Benchmark

    func measureCDNSpeed(host: String) async -> (speedMBps: Double?, latencyMs: Int?) {
        guard let url = URL(string: "https://\(host)/crossdomain.xml") else { return (nil, nil) }
        var req = URLRequest(url: url)
        req.timeoutInterval = 5
        let start = CFAbsoluteTimeGetCurrent()
        do {
            let (data, resp) = try await session.data(for: req)
            let elapsed = max(0.001, CFAbsoluteTimeGetCurrent() - start)
            let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
            guard (200..<500).contains(status) else { return (nil, nil) }
            let ms = Int(elapsed * 1000)
            let mbps = (Double(max(1024, data.count)) / (1024.0 * 1024.0)) / elapsed
            return (mbps, ms)
        } catch {
            return (nil, nil)
        }
    }

    // MARK: - App TV OAuth2 QR, SafeCenter & Remaining Full-Parity APIs

    private static let tvAppKey = "4409e2ce8ffd12b8"
    private static let tvAppSec = "59b43e04ad6965f34319062b478f83dd"

    static func appSign(_ params: [String: String]) -> [String: String] {
        var signed = params
        signed["appkey"] = tvAppKey
        signed["ts"] = "\(Int(Date().timeIntervalSince1970))"
        let query = signed.keys.sorted().map { k in
            "\(Self.wbiEncodeComponent(k))=\(Self.wbiEncodeComponent(signed[k] ?? ""))"
        }.joined(separator: "&")
        let digest = Insecure.MD5.hash(data: Data((query + tvAppSec).utf8))
        signed["sign"] = digest.map { String(format: "%02x", $0) }.joined()
        return signed
    }

    func generateTVQRCode() async throws -> (url: String, authCode: String) {
        let signed = Self.appSign(["local_id": credentials.buvid3.isEmpty ? "0" : credentials.buvid3])
        let root = try await postForm(
            "https://passport.bilibili.com/x/passport-tv-login/qrcode/auth_code",
            form: signed,
            requireLogin: false
        )
        guard (root["code"] as? Int ?? -1) == 0,
              let d = root["data"] as? [String: Any],
              let url = d["url"] as? String,
              let authCode = d["auth_code"] as? String else {
            throw PiliAPIError.server(code: root["code"] as? Int ?? -1, message: (root["message"] as? String) ?? "生成 TV 二维码失败")
        }
        return (url, authCode)
    }

    func pollTVQRCode(authCode: String) async throws -> (status: Int, message: String, session: PiliAccountSession?) {
        let signed = Self.appSign(["auth_code": authCode, "local_id": credentials.buvid3.isEmpty ? "0" : credentials.buvid3])
        let root = try await postForm(
            "https://passport.bilibili.com/x/passport-tv-login/qrcode/poll",
            form: signed,
            requireLogin: false
        )
        let code = root["code"] as? Int ?? -1
        let msg = (root["message"] as? String) ?? ""
        guard code == 0, let d = root["data"] as? [String: Any] else {
            return (code, msg, nil)
        }
        var next = credentials
        next.accessKey = (d["access_token"] as? String) ?? ""
        next.refreshToken = (d["refresh_token"] as? String) ?? ""
        if let mid = d["mid"] as? Int {
            next.dedeUserID = "\(mid)"
        }
        if let cookieInfo = d["cookie_info"] as? [String: Any],
           let cookies = cookieInfo["cookies"] as? [[String: Any]] {
            for c in cookies {
                let name = (c["name"] as? String) ?? ""
                let value = (c["value"] as? String) ?? ""
                switch name {
                case "SESSDATA": next.sessdata = value
                case "bili_jct": next.biliJct = value
                case "DedeUserID": next.dedeUserID = value
                default: break
                }
            }
        }
        credentials = next
        PiliPlusCredentialStore.shared.saveCredentials(next)
        let acc = try await fetchAccountInfo()
        return (0, "登录成功", acc)
    }

    func fetchSafeCenterUserInfo(tmpCode: String) async throws -> String {
        let raw = try await getData(
            "https://passport.bilibili.com/x/safecenter/user/info",
            query: ["tmp_code": tmpCode],
            includeAuth: false
        )
        let d = raw as? [String: Any]
        return ((d?["account_info"] as? [String: Any])?["hide_tel"] as? String) ?? ""
    }

    func sendSafeCenterSMS(tmpCode: String) async throws -> String {
        let root = try await postForm(
            "https://passport.bilibili.com/x/safecenter/common/sms/send",
            form: ["tmp_code": tmpCode, "sms_type": "loginTelCheck"],
            requireLogin: false
        )
        guard (root["code"] as? Int ?? -1) == 0,
              let d = root["data"] as? [String: Any],
              let captchaKey = d["captcha_key"] as? String else {
            throw PiliAPIError.server(code: root["code"] as? Int ?? -1, message: (root["message"] as? String) ?? "发送验证短信失败")
        }
        return captchaKey
    }

    func verifySafeCenterSMS(tmpCode: String, captchaKey: String, code: String) async throws -> String {
        let root = try await postForm(
            "https://passport.bilibili.com/x/safecenter/login/tel/verify",
            form: ["tmp_code": tmpCode, "captcha_key": captchaKey, "code": code, "type": "loginTelCheck"],
            requireLogin: false
        )
        guard (root["code"] as? Int ?? -1) == 0,
              let d = root["data"] as? [String: Any] else {
            throw PiliAPIError.server(code: root["code"] as? Int ?? -1, message: (root["message"] as? String) ?? "安全验证失败")
        }
        return (d["code"] as? String) ?? ""
    }

    func dislikeVideo(aid: Int, dislike: Bool) async throws {
        if !credentials.accessKey.isEmpty {
            let signed = Self.appSign([
                "access_key": credentials.accessKey,
                "aid": "\(aid)",
                "dislike": dislike ? "0" : "1",
            ])
            _ = try await postForm("https://app.bilibili.com/x/v2/view/dislike", form: signed, requireLogin: false)
        } else {
            try await dislikeFeedVideo(aid: aid, cancel: !dislike)
        }
    }

    func fetchVoteInfo(voteID: Int) async throws -> PiliVoteDetail {
        let raw = try await getData(
            "https://api.bilibili.com/x/vote/info",
            query: ["vote_id": "\(voteID)"],
            includeAuth: true
        )
        let d = raw as? [String: Any] ?? [:]
        let info = (d["info"] as? [String: Any]) ?? d
        let optsRaw = (info["options"] as? [[String: Any]]) ?? []
        let opts = optsRaw.enumerated().map { idx, row in
            PiliVoteOption(
                idx: row["idx"] as? Int ?? (idx + 1),
                desc: (row["desc"] as? String) ?? "选项 \(idx + 1)",
                count: row["cnt"] as? Int ?? 0
            )
        }
        return PiliVoteDetail(
            voteID: voteID,
            title: (info["title"] as? String) ?? "投票",
            totalCount: info["cnt"] as? Int ?? opts.reduce(0) { $0 + $1.count },
            choiceCount: max(1, info["choice_cnt"] as? Int ?? 1),
            options: opts,
            myVotes: (info["my_votes"] as? [Int]) ?? []
        )
    }

    func doDynamicReserve(reserveID: Int, curBtnStatus: Int) async throws -> Bool {
        let root = try await postForm(
            "https://api.bilibili.com/x/dynamic/feed/reserve/click",
            form: ["reserve_id": "\(reserveID)", "cur_btn_status": "\(curBtnStatus)", "reserve_total": "0"],
            requireLogin: true
        )
        let data = root["data"] as? [String: Any]
        return (data?["final_btn_status"] as? Int) == 1 || curBtnStatus != 1
    }

    func searchReplyReferenceItems(oid: Int64, type: Int = 1, keyword: String) async throws -> [PiliReplySearchReference] {
        var writer = PiliProtobufWriter()
        writer.writeInt64(field: 1, value: oid)
        writer.writeInt32(field: 2, value: Int32(type))
        writer.writeString(field: 4, value: keyword)
        if let raw = try? await postGRPC(path: "/bilibili.main.community.reply.v1.Reply/SearchItem", message: writer.data) {
            var refs: [PiliReplySearchReference] = []
            var reader = PiliProtobufReader(data: raw)
            while let (field, wireType) = reader.readTag() {
                if field == 3 && wireType == 2, let itemBytes = reader.readLengthDelimited() {
                    var ir = PiliProtobufReader(data: itemBytes)
                    var title = "", url = ""
                    while let (f, w) = ir.readTag() {
                        if f == 1 && w == 2, let b = ir.readLengthDelimited() { url = String(decoding: b, as: UTF8.self) }
                        else if f == 3 && w == 2, let sub = ir.readLengthDelimited() {
                            var sr = PiliProtobufReader(data: sub)
                            while let (sf, sw) = sr.readTag() {
                                if sf == 2 && sw == 2, let tb = sr.readLengthDelimited() { title = String(decoding: tb, as: UTF8.self) }
                                else if !sr.skip(wireType: sw) { break }
                            }
                        } else if !ir.skip(wireType: w) { break }
                    }
                    if !title.isEmpty && !url.isEmpty {
                        refs.append(PiliReplySearchReference(itemType: 1, oid: url, title: title, subtitle: "视频引用", coverURL: "", url: url))
                    }
                } else if !reader.skip(wireType: wireType) { break }
            }
            if !refs.isEmpty { return refs }
        }
        let videos = try await searchVideos(keyword: keyword, page: 1)
        return videos.prefix(12).map {
            PiliReplySearchReference(itemType: 1, oid: $0.bvid, title: $0.title, subtitle: $0.authorName, coverURL: $0.coverURL, url: $0.webURL)
        }
    }

    func modifySpecialFollow(mid: Int, add: Bool) async throws {
        let url = add
            ? "https://api.bilibili.com/x/relation/tag/special/add"
            : "https://api.bilibili.com/x/relation/tag/special/del"
        _ = try await postForm(url, form: ["fid": "\(mid)"], requireLogin: true)
    }

    func fetchUserChargingVideos(mid: Int, page: Int = 1) async throws -> [PiliVideoItem] {
        let signed = Self.appSign([
            "vmid": "\(mid)",
            "pn": "\(max(1, page))",
            "ps": "20",
        ])
        let raw = try await getData("https://app.bilibili.com/x/v2/space/archive/charging", query: signed, includeAuth: true)
        let d = raw as? [String: Any]
        let list = ((d?["item"] as? [[String: Any]]) ?? ((d?["list"] as? [[String: Any]]) ?? []))
        return list.compactMap { row in
            let aid = Int((row["param"] as? String) ?? "") ?? (row["aid"] as? Int ?? 0)
            let bvid = (row["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: (row["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                authorName: (row["author"] as? String) ?? "",
                authorMid: mid,
                durationSeconds: row["duration"] as? Int ?? 0,
                viewCount: row["view_count"] as? Int ?? 0
            )
        }
    }

    func searchAllMixed(keyword: String, page: Int = 1) async throws -> PiliSearchAllResult {
        let raw = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/all/v2",
            query: ["keyword": keyword, "page": "\(max(1, page))"],
            wbi: true,
            includeAuth: true
        )
        let d = raw as? [String: Any] ?? [:]
        let blocks = (d["result"] as? [[String: Any]]) ?? []
        var videos: [PiliVideoItem] = []
        var users: [PiliSearchUserItem] = []
        var bangumi: [PiliBangumiItem] = []
        var liveRooms: [PiliLiveRoomItem] = []

        for block in blocks {
            let rType = (block["result_type"] as? String) ?? ""
            let data = (block["data"] as? [[String: Any]]) ?? []
            switch rType {
            case "video":
                for row in data {
                    let bvid = (row["bvid"] as? String) ?? ""
                    let aid = row["aid"] as? Int ?? 0
                    guard !bvid.isEmpty || aid > 0 else { continue }
                    let rawTitle = ((row["title"] as? String) ?? "")
                        .replacingOccurrences(of: "<em class=\"keyword\">", with: "")
                        .replacingOccurrences(of: "</em>", with: "")
                    videos.append(PiliVideoItem(
                        aid: aid, bvid: bvid, title: rawTitle,
                        coverURL: PiliFormat.httpsURL((row["pic"] as? String) ?? ""),
                        authorName: (row["author"] as? String) ?? "",
                        authorMid: row["mid"] as? Int ?? 0,
                        durationSeconds: Self.parseDurationString((row["duration"] as? String) ?? ""),
                        viewCount: row["play"] as? Int ?? 0
                    ))
                }
            case "bili_user":
                for row in data {
                    let mid = row["mid"] as? Int ?? 0
                    guard mid > 0 else { continue }
                    users.append(PiliSearchUserItem(
                        mid: mid,
                        uname: (row["uname"] as? String) ?? "",
                        sign: (row["usign"] as? String) ?? "",
                        avatar: PiliFormat.httpsURL((row["upic"] as? String) ?? ""),
                        fans: row["fans"] as? Int ?? 0,
                        videos: row["videos"] as? Int ?? 0,
                        isFollowed: (row["is_follow"] as? Int ?? 0) == 1
                    ))
                }
            case "media_bangumi", "media_ft":
                for row in data {
                    let sid = row["season_id"] as? Int ?? 0
                    guard sid > 0 else { continue }
                    let rawTitle = ((row["title"] as? String) ?? "")
                        .replacingOccurrences(of: "<em class=\"keyword\">", with: "")
                        .replacingOccurrences(of: "</em>", with: "")
                    bangumi.append(PiliBangumiItem(
                        seasonId: sid, title: rawTitle,
                        coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                        badge: (row["season_type_name"] as? String) ?? "",
                        newEpDesc: (row["index_show"] as? String) ?? "",
                        score: "\(((row["media_score"] as? [String: Any])?["score"] as? Double) ?? 0)分",
                        viewCount: 0, firstAid: 0, firstBvid: "", firstCid: 0
                    ))
                }
            case "live_room":
                for row in data {
                    let rid = row["roomid"] as? Int ?? 0
                    guard rid > 0 else { continue }
                    let rawTitle = ((row["title"] as? String) ?? "")
                        .replacingOccurrences(of: "<em class=\"keyword\">", with: "")
                        .replacingOccurrences(of: "</em>", with: "")
                    liveRooms.append(PiliLiveRoomItem(
                        roomid: rid, uid: row["uid"] as? Int ?? 0, title: rawTitle,
                        uname: (row["uname"] as? String) ?? "",
                        face: PiliFormat.httpsURL((row["uface"] as? String) ?? ""),
                        coverURL: PiliFormat.httpsURL((row["cover"] as? String) ?? ""),
                        areaName: (row["cate_name"] as? String) ?? "", parentAreaName: "",
                        online: row["online"] as? Int ?? 0
                    ))
                }
            default: break
            }
        }
        return PiliSearchAllResult(videos: videos, users: users, bangumi: bangumi, liveRooms: liveRooms)
    }

    func reportLiveRoomEntry(roomID: Int) async {
        _ = try? await postForm("https://api.live.bilibili.com/xlive/web-room/v1/index/roomEntryAction", form: ["room_id": "\(roomID)", "platform": "pc"], requireLogin: true)
    }

    func fetchLiveMasterInfo(uid: Int) async -> String {
        guard let raw = try? await getData("https://api.live.bilibili.com/live_user/v1/Master/info", query: ["uid": "\(uid)"], includeAuth: true),
              let d = raw as? [String: Any],
              let info = d["info"] as? [String: Any] else {
            return ""
        }
        let followers = d["follower_num"] as? Int ?? 0
        let uname = (info["uname"] as? String) ?? ""
        return followers > 0 ? "\(uname) · \(PiliFormat.count(followers))粉丝" : uname
    }

    func fetchLiveMedalWall(targetID: Int) async -> [PiliFansMedalItem] {
        guard let raw = try? await getData("https://api.live.bilibili.com/xlive/web-ucenter/user/MedalWall", query: ["target_id": "\(targetID)"], includeAuth: true),
              let d = raw as? [String: Any],
              let list = d["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { row in
            let medal = row["medal_info"] as? [String: Any] ?? [:]
            guard let mid = medal["medal_id"] as? Int else { return nil }
            return PiliFansMedalItem(
                medalID: mid,
                medalName: (medal["medal_name"] as? String) ?? "",
                level: medal["level"] as? Int ?? 0,
                targetID: medal["target_id"] as? Int ?? 0,
                targetName: (row["target_name"] as? String) ?? "",
                targetFace: PiliFormat.httpsURL((row["target_icon"] as? String) ?? ""),
                isLighted: (medal["is_lighted"] as? Int ?? 0) == 1,
                isWearing: (medal["wearing_status"] as? Int ?? 0) == 1
            )
        }
    }

    func submitLiveFeedback(roomID: Int, reason: String = "卡顿/画面异常") async {
        _ = try? await postForm("https://api.live.bilibili.com/xlive/app-interface/v2/index/feedback", form: ["room_id": "\(roomID)", "content": reason], requireLogin: true)
    }

    func fetchImSettingEntries(type: Int = 0) async -> (pageTitle: String, entries: [PiliImSettingEntry]) {
        var reqWriter = PiliProtobufWriter()
        if type != 0 {
            reqWriter.writeInt32(field: 1, value: Int32(type))
        }
        guard let raw = try? await postGRPC(path: "/bilibili.app.im.v1.im/GetImSettings", message: reqWriter.data) else {
            return ("私信设置", Self.defaultImSettingEntries())
        }
        var pageTitle = "私信设置"
        var entries: [PiliImSettingEntry] = []
        var r = PiliProtobufReader(data: raw)
        while let (f, w) = r.readTag() {
            if f == 1 && w == 2, let b = r.readLengthDelimited() {
                let s = String(decoding: b, as: UTF8.self)
                if !s.isEmpty { pageTitle = s }
            } else if f == 2 && w == 2, let entryData = r.readLengthDelimited() {
                var er = PiliProtobufReader(data: entryData)
                var settingKey = 0
                var settingBytes = Data()
                while let (ef, ew) = er.readTag() {
                    if ef == 1 && ew == 0, let v = er.readVarint() { settingKey = Int(v) }
                    else if ef == 2 && ew == 2, let b = er.readLengthDelimited() { settingBytes = b }
                    else if !er.skip(wireType: ew) { break }
                }
                if settingKey > 0, !settingBytes.isEmpty,
                   let parsed = Self.decodeImSettingMessage(key: settingKey, data: settingBytes) {
                    entries.append(parsed)
                }
            } else if !r.skip(wireType: w) {
                break
            }
        }
        if entries.isEmpty {
            return (pageTitle, Self.defaultImSettingEntries())
        }
        return (pageTitle, entries.sorted { $0.key < $1.key })
    }

    private static func decodeImSettingMessage(key: Int, data: Data) -> PiliImSettingEntry? {
        var sr = PiliProtobufReader(data: data)
        var switchOn = false
        var title = ""
        var subtitle = ""
        var isText = false
        while let (f, w) = sr.readTag() {
            if f == 1 && w == 2, let swData = sr.readLengthDelimited() {
                var sw = PiliProtobufReader(data: swData)
                while let (sf, swt) = sw.readTag() {
                    if sf == 1 && swt == 0, let v = sw.readVarint() { switchOn = (v != 0) }
                    else if sf == 2 && swt == 2, let b = sw.readLengthDelimited() { title = String(decoding: b, as: UTF8.self) }
                    else if sf == 3 && swt == 2, let b = sw.readLengthDelimited() { subtitle = String(decoding: b, as: UTF8.self) }
                    else if !sw.skip(wireType: swt) { break }
                }
            } else if f == 4 && w == 2, let txData = sr.readLengthDelimited() {
                isText = true
                var tr = PiliProtobufReader(data: txData)
                while let (tf, tw) = tr.readTag() {
                    if tf == 1 && tw == 2, let b = tr.readLengthDelimited() { title = String(decoding: b, as: UTF8.self) }
                    else if !tr.skip(wireType: tw) { break }
                }
            } else if !sr.skip(wireType: w) {
                break
            }
        }
        guard !title.isEmpty else { return nil }
        return PiliImSettingEntry(key: key, title: title, subtitle: subtitle, switchOn: switchOn, isReadOnlyText: isText)
    }

    private static func defaultImSettingEntries() -> [PiliImSettingEntry] {
        [
            PiliImSettingEntry(key: 11, title: "折叠未关注人消息", subtitle: "将未关注用户的私信收起至独立分组", switchOn: true),
            PiliImSettingEntry(key: 5, title: "拦截疑似骚扰/垃圾消息", subtitle: "开启 AI 与规则双重拦截", switchOn: true),
            PiliImSettingEntry(key: 4, title: "接收消息提醒", subtitle: "开启新私信通知提醒", switchOn: true),
            PiliImSettingEntry(key: 14, title: "防骚扰总开关", subtitle: "对陌生人私信和互动启用限制", switchOn: false),
            PiliImSettingEntry(key: 16, title: "关闭粉丝团私信", subtitle: "不再接收应援团群聊提醒", switchOn: false),
        ]
    }

    func updateImSetting(key: Int, switchOn: Bool) async {
        var sw = PiliProtobufWriter()
        sw.writeBool(field: 1, value: switchOn)
        var setting = PiliProtobufWriter()
        setting.writeBytes(field: 1, value: sw.data)
        var mapEntry = PiliProtobufWriter()
        mapEntry.writeInt32(field: 1, value: Int32(key))
        mapEntry.writeBytes(field: 2, value: setting.data)
        var req = PiliProtobufWriter()
        req.writeBytes(field: 1, value: mapEntry.data)
        _ = try? await postGRPC(path: "/bilibili.app.im.v1.im/SetImSettings", message: req.data)
    }

    func clearAllMessageUnread() async {
        _ = try? await postGRPC(path: "/bilibili.app.im.v1.im/ClearUnread", message: Data())
        _ = try? await postForm("https://api.vc.bilibili.com/session_svr/v1/session_svr/update_ack", form: ["talker_id": "0", "session_type": "1", "ack_seqno": "0"], requireLogin: true)
        _ = try? await getData("https://message.bilibili.com/x/sys-msg/update_cursor", query: ["cursor": "\(Int(Date().timeIntervalSince1970 * 1000))"], includeAuth: true)
    }

    func exchangeSafeCenterOAuth2(code: String) async throws -> PiliAccountSession {
        let signed = Self.appSign([
            "code": code,
            "grant_type": "authorization_code",
        ])
        let root = try await postForm(
            "https://passport.bilibili.com/x/passport-login/oauth2/access_token",
            form: signed,
            requireLogin: false
        )
        guard (root["code"] as? Int ?? -1) == 0,
              let d = root["data"] as? [String: Any] else {
            throw PiliAPIError.server(code: root["code"] as? Int ?? -1, message: (root["message"] as? String) ?? "换取登录态失败")
        }
        return try await applyOAuth2TokenPayload(d)
    }

    enum PiliPasswordLoginOutcome {
        case succeeded(PiliAccountSession)
        case needSafeCenter(tmpCode: String, url: String)
        case needCaptcha(gt: String, challenge: String, token: String)
    }

    func loginWithPassword(
        username: String,
        password: String,
        challenge: String = "",
        validate: String = "",
        seccode: String = "",
        recaptchaToken: String = ""
    ) async throws -> PiliPasswordLoginOutcome {
        let keyRaw = try await getData("https://passport.bilibili.com/x/passport-login/web/key", includeAuth: false)
        guard let keyDict = keyRaw as? [String: Any],
              let pem = keyDict["key"] as? String,
              let salt = keyDict["hash"] as? String else {
            throw PiliAPIError.server(code: -1, message: "获取登录公钥失败")
        }
        let b64Key = pem
            .replacingOccurrences(of: "-----BEGIN PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "-----END PUBLIC KEY-----", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: "\r", with: "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard let derData = Data(base64Encoded: b64Key) else {
            throw PiliAPIError.server(code: -1, message: "解析登录公钥失败")
        }
        let keyAttrs: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeRSA,
            kSecAttrKeyClass as String: kSecAttrKeyClassPublic,
            kSecAttrKeySizeInBits as String: 2048,
        ]
        var cfErr: Unmanaged<CFError>?
        guard let secKey = SecKeyCreateWithData(derData as CFData, keyAttrs as CFDictionary, &cfErr) else {
            throw PiliAPIError.server(code: -1, message: cfErr?.takeRetainedValue().localizedDescription ?? "创建 RSA 公钥失败")
        }
        guard let plainData = (salt + password).data(using: .utf8),
              let cipherData = SecKeyCreateEncryptedData(secKey, .rsaEncryptionPKCS1, plainData as CFData, &cfErr) as Data? else {
            throw PiliAPIError.server(code: -1, message: cfErr?.takeRetainedValue().localizedDescription ?? "密码加密失败")
        }
        var form: [String: String] = [
            "bili_local_id": credentials.buvid3.isEmpty ? "0" : credentials.buvid3,
            "build": "2001100",
            "buvid": credentials.buvid3,
            "c_locale": "zh_CN",
            "channel": "master",
            "device": "phone",
            "device_id": credentials.buvid3.isEmpty ? "0" : credentials.buvid3,
            "disable_rcmd": "0",
            "local_id": credentials.buvid3,
            "mobi_app": "android_hd",
            "password": cipherData.base64EncodedString(),
            "permission": "ALL",
            "platform": "android",
            "s_locale": "zh_CN",
            "username": username,
        ]
        if !challenge.isEmpty { form["gee_challenge"] = challenge }
        if !validate.isEmpty { form["gee_validate"] = validate }
        if !seccode.isEmpty { form["gee_seccode"] = seccode }
        if !recaptchaToken.isEmpty { form["recaptcha_token"] = recaptchaToken }
        let signed = Self.appSign(form)
        let root = try await postForm(
            "https://passport.bilibili.com/x/passport-login/oauth2/login",
            form: signed,
            requireLogin: false
        )
        let code = root["code"] as? Int ?? -1
        if code == 0, let d = root["data"] as? [String: Any] {
            let status = d["status"] as? Int ?? 0
            if status == 2, let urlStr = d["url"] as? String,
               let comps = URLComponents(string: urlStr),
               let tmp = comps.queryItems?.first(where: { $0.name == "tmp_token" })?.value {
                return .needSafeCenter(tmpCode: tmp, url: urlStr)
            }
            if status == 0 || d["token_info"] != nil {
                let acc = try await applyOAuth2TokenPayload(d)
                return .succeeded(acc)
            }
            throw PiliAPIError.server(code: status, message: (d["message"] as? String) ?? "密码登录需安全验证")
        }
        if let d = root["data"] as? [String: Any],
           let recaptchaURL = d["recaptcha_url"] as? String,
           let comps = URLComponents(string: recaptchaURL) {
            let gt = comps.queryItems?.first(where: { $0.name == "gee_gt" })?.value ?? ""
            let ch = comps.queryItems?.first(where: { $0.name == "gee_challenge" })?.value ?? ""
            let tk = comps.queryItems?.first(where: { $0.name == "recaptcha_token" })?.value ?? ""
            if !gt.isEmpty && !ch.isEmpty {
                return .needCaptcha(gt: gt, challenge: ch, token: tk)
            }
        }
        throw PiliAPIError.server(code: code, message: (root["message"] as? String) ?? "账号或密码错误")
    }

    private func applyOAuth2TokenPayload(_ d: [String: Any]) async throws -> PiliAccountSession {
        var next = credentials
        if let tokenInfo = d["token_info"] as? [String: Any] {
            next.accessKey = (tokenInfo["access_token"] as? String) ?? next.accessKey
            next.refreshToken = (tokenInfo["refresh_token"] as? String) ?? next.refreshToken
            if let mid = tokenInfo["mid"] as? Int {
                next.dedeUserID = "\(mid)"
            }
        }
        if let cookieInfo = d["cookie_info"] as? [String: Any],
           let cookies = cookieInfo["cookies"] as? [[String: Any]] {
            for c in cookies {
                let name = (c["name"] as? String) ?? ""
                let value = (c["value"] as? String) ?? ""
                switch name {
                case "SESSDATA": next.sessdata = value
                case "bili_jct": next.biliJct = value
                case "DedeUserID": next.dedeUserID = value
                default: break
                }
            }
        }
        credentials = next
        PiliPlusCredentialStore.shared.saveCredentials(next)
        return try await fetchAccountInfo()
    }

    func resolveDeepLinkURL(_ rawURL: String) async -> PiliDeepLinkTarget? {
        var target = rawURL.trimmingCharacters(in: .whitespacesAndNewlines)
        if target.contains("b23.tv"), let url = URL(string: PiliFormat.httpsURL(target)) {
            var req = URLRequest(url: url)
            req.httpMethod = "HEAD"
            if let (_, resp) = try? await session.data(for: req), let finalURL = resp.url?.absoluteString {
                target = finalURL
            }
        }
        if let bvRange = target.range(of: "BV[0-9A-Za-z]{10}", options: .regularExpression) {
            return .video(bvid: String(target[bvRange]), aid: 0)
        }
        if let range = target.range(of: #"(?i)\bav(\d+)"#, options: .regularExpression) {
            let digits = target[range].dropFirst(2)
            if let aid = Int(digits) { return .video(bvid: "", aid: aid) }
        }
        if let range = target.range(of: #"(?i)\bss(\d+)"#, options: .regularExpression),
           let sid = Int(target[range].dropFirst(2)) {
            return .bangumi(seasonID: sid, epID: 0)
        }
        if let range = target.range(of: #"(?i)\bep(\d+)"#, options: .regularExpression),
           let eid = Int(target[range].dropFirst(2)) {
            return .bangumi(seasonID: 0, epID: eid)
        }
        if let range = target.range(of: #"(?i)live\.bilibili\.com/(\d+)"#, options: .regularExpression) {
            let sub = String(target[range]).split(separator: "/").last ?? ""
            if let rid = Int(sub) { return .live(roomID: rid) }
        }
        if let range = target.range(of: #"(?i)\bcv(\d+)"#, options: .regularExpression),
           let cid = Int(target[range].dropFirst(2)) {
            return .article(cvID: cid)
        }
        if let range = target.range(of: #"(?i)space\.bilibili\.com/(\d+)"#, options: .regularExpression) {
            let sub = String(target[range]).split(separator: "/").last ?? ""
            if let mid = Int(sub) { return .userSpace(mid: mid) }
        }
        return nil
    }
}
