import AVFoundation
import AVKit
import Compression
import Foundation
import ImageIO
import MediaPlayer
import Network
import Observation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

// MARK: - DASH Local Proxy (Virtual HLS v7 for AVPlayer)

final class PiliDashLocalProxy: @unchecked Sendable {
    static let shared = PiliDashLocalProxy()

    struct RegisteredSession {
        let id: String
        let videoURLs: [URL]
        let audioURLs: [URL]
        let localVideoFile: URL?
        let localAudioFile: URL?
        let videoInitRange: String
        let videoIndexRange: String
        let audioInitRange: String
        let audioIndexRange: String
        let videoBandwidth: Int
        let audioBandwidth: Int
        let videoCodecs: String
        let audioCodecs: String
        let videoResolution: String
        let audioOnly: Bool
        let headers: [String: String]
    }

    private let queue = DispatchQueue(label: "dev.xiaomei.piliplus.dashproxy")
    private var listener: NWListener?
    private var port: UInt16 = 0
    private var sessions: [String: RegisteredSession] = [:]
    private let urlSession: URLSession = {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 20
        cfg.timeoutIntervalForResource = 120
        return URLSession(configuration: cfg)
    }()

    private init() {}

    func ensureStarted() async throws -> UInt16 {
        try await withCheckedThrowingContinuation { cont in
            queue.async { [self] in
                if let listener, listener.state == .ready, port > 0 {
                    cont.resume(returning: port)
                    return
                }
                listener?.cancel()
                do {
                    let params = NWParameters.tcp
                    let newListener = try NWListener(using: params, on: .any)
                    var resumed = false
                    newListener.stateUpdateHandler = { [weak self] state in
                        guard let self, !resumed else { return }
                        switch state {
                        case .ready:
                            if let p = newListener.port?.rawValue, p > 0 {
                                self.port = p
                                resumed = true
                                cont.resume(returning: p)
                            }
                        case .failed(let err):
                            resumed = true
                            cont.resume(throwing: err)
                        default:
                            break
                        }
                    }
                    newListener.newConnectionHandler = { [weak self] conn in
                        self?.handleConnection(conn)
                    }
                    self.listener = newListener
                    newListener.start(queue: self.queue)
                } catch {
                    cont.resume(throwing: error)
                }
            }
        }
    }

    func register(bundle: PiliDashBundle, audioOnly: Bool = false, preferredCDN: String = "默认", audioIgnoreCDN: Bool = false) async throws -> URL {
        let listenPort = try await ensureStarted()
        let sid = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let vRaw = [bundle.selectedVideo.baseURL] + bundle.selectedVideo.backupURLs
        let vURLs = vRaw.map { PiliCDNHelper.rewrite(urlString: $0, preferredCDNName: preferredCDN, isAudio: false, audioIgnoreCDN: audioIgnoreCDN) }.compactMap(URL.init(string:))
        var aURLs: [URL] = []
        if let a = bundle.selectedAudio {
            let aRaw = [a.baseURL] + a.backupURLs
            aURLs = aRaw.map { PiliCDNHelper.rewrite(urlString: $0, preferredCDNName: preferredCDN, isAudio: true, audioIgnoreCDN: audioIgnoreCDN) }.compactMap(URL.init(string:))
        }
        let session = RegisteredSession(
            id: sid,
            videoURLs: vURLs,
            audioURLs: aURLs,
            localVideoFile: nil,
            localAudioFile: nil,
            videoInitRange: bundle.selectedVideo.initRange,
            videoIndexRange: bundle.selectedVideo.indexRange,
            audioInitRange: bundle.selectedAudio?.initRange ?? "",
            audioIndexRange: bundle.selectedAudio?.indexRange ?? "",
            videoBandwidth: max(256_000, bundle.selectedVideo.bandwidth),
            audioBandwidth: max(64_000, bundle.selectedAudio?.bandwidth ?? 128_000),
            videoCodecs: bundle.selectedVideo.codecs.isEmpty ? "avc1.640028" : bundle.selectedVideo.codecs,
            audioCodecs: bundle.selectedAudio?.codecs.isEmpty == false ? (bundle.selectedAudio?.codecs ?? "mp4a.40.2") : "mp4a.40.2",
            videoResolution: bundle.selectedVideo.width > 0 && bundle.selectedVideo.height > 0
                ? "\(bundle.selectedVideo.width)x\(bundle.selectedVideo.height)"
                : "1920x1080",
            audioOnly: audioOnly,
            headers: bundle.headers
        )
        queue.sync {
            sessions[sid] = session
        }
        let path = (audioOnly || vURLs.isEmpty) && !aURLs.isEmpty ? "audio.m3u8" : "master.m3u8"
        guard let url = URL(string: "http://127.0.0.1:\(listenPort)/\(sid)/\(path)") else {
            throw PiliAPIError.invalidURL
        }
        return url
    }

    func registerLocalOffline(
        videoFile: URL,
        audioFile: URL?,
        audioOnly: Bool = false
    ) async throws -> URL {
        let listenPort = try await ensureStarted()
        let sid = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let session = RegisteredSession(
            id: sid,
            videoURLs: [],
            audioURLs: [],
            localVideoFile: videoFile,
            localAudioFile: audioFile,
            videoInitRange: "",
            videoIndexRange: "",
            audioInitRange: "",
            audioIndexRange: "",
            videoBandwidth: 2_500_000,
            audioBandwidth: 128_000,
            videoCodecs: "avc1.640028",
            audioCodecs: "mp4a.40.2",
            videoResolution: "1920x1080",
            audioOnly: audioOnly,
            headers: [:]
        )
        queue.sync {
            sessions[sid] = session
        }
        if audioOnly, audioFile != nil {
            return URL(string: "http://127.0.0.1:\(listenPort)/\(sid)/audio.m3u8")!
        }
        if audioFile == nil {
            return URL(string: "http://127.0.0.1:\(listenPort)/\(sid)/media/video.mp4")!
        }
        return URL(string: "http://127.0.0.1:\(listenPort)/\(sid)/master.m3u8")!
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        readHTTPRequest(conn: conn, buffer: Data())
    }

    private func readHTTPRequest(conn: NWConnection, buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
            guard let self else { return }
            if let error {
                conn.cancel()
                _ = error
                return
            }
            var accumulated = buffer
            if let data { accumulated.append(data) }
            if let range = accumulated.range(of: Data("\r\n\r\n".utf8)) {
                let headerData = accumulated[..<range.lowerBound]
                if let headerString = String(data: headerData, encoding: .utf8) {
                    Task.detached { [weak self] in
                        await self?.dispatchHTTP(headerString, conn: conn)
                    }
                    return
                }
            }
            if isComplete {
                conn.cancel()
            } else {
                self.readHTTPRequest(conn: conn, buffer: accumulated)
            }
        }
    }

    private func dispatchHTTP(_ rawHeader: String, conn: NWConnection) async {
        let lines = rawHeader.components(separatedBy: "\r\n")
        guard let firstLine = lines.first else {
            sendHTTP(conn: conn, status: "400 Bad Request", contentType: "text/plain", body: Data())
            return
        }
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2 else {
            sendHTTP(conn: conn, status: "400 Bad Request", contentType: "text/plain", body: Data())
            return
        }
        let method = String(parts[0])
        let fullPath = String(parts[1])
        let cleanPath = fullPath.split(separator: "?").first.map(String.init) ?? fullPath
        let comps = cleanPath.split(separator: "/").map(String.init)
        guard comps.count >= 2 else {
            sendHTTP(conn: conn, status: "404 Not Found", contentType: "text/plain", body: Data())
            return
        }
        let sid = comps[0]
        guard let sess = queue.sync(execute: { sessions[sid] }) else {
            sendHTTP(conn: conn, status: "404 Not Found", contentType: "text/plain", body: Data())
            return
        }

        var rangeHeader: String?
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let k = line[..<colon].trimmingCharacters(in: .whitespaces).lowercased()
                let v = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                if k == "range" { rangeHeader = v }
            }
        }

        let target = comps[1]
        switch target {
        case "master.m3u8":
            var m3u8 = "#EXTM3U\n#EXT-X-VERSION:7\n"
            let hasAudio = sess.localAudioFile != nil || !sess.audioURLs.isEmpty
            if hasAudio {
                m3u8 += "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Audio\",DEFAULT=YES,AUTOSELECT=YES,URI=\"audio.m3u8\"\n"
                m3u8 += "#EXT-X-STREAM-INF:BANDWIDTH=\(sess.videoBandwidth + sess.audioBandwidth),CODECS=\"\(sess.videoCodecs),\(sess.audioCodecs)\",RESOLUTION=\(sess.videoResolution),AUDIO=\"audio\"\n"
            } else {
                m3u8 += "#EXT-X-STREAM-INF:BANDWIDTH=\(sess.videoBandwidth),CODECS=\"\(sess.videoCodecs)\",RESOLUTION=\(sess.videoResolution)\n"
            }
            m3u8 += "video.m3u8\n"
            sendHTTP(conn: conn, status: "200 OK", contentType: "application/vnd.apple.mpegurl", body: Data(m3u8.utf8))

        case "video.m3u8":
            let m3u8 = await buildMediaPlaylist(sess: sess, isAudio: false)
            sendHTTP(conn: conn, status: "200 OK", contentType: "application/vnd.apple.mpegurl", body: Data(m3u8.utf8))

        case "audio.m3u8":
            let m3u8 = await buildMediaPlaylist(sess: sess, isAudio: true)
            sendHTTP(conn: conn, status: "200 OK", contentType: "application/vnd.apple.mpegurl", body: Data(m3u8.utf8))

        case "media":
            let kind = comps.count > 2 ? comps[2] : "video.mp4"
            let isAudio = kind.contains("audio")
            await proxyMediaBytes(conn: conn, sess: sess, isAudio: isAudio, method: method, rangeHeader: rangeHeader)

        default:
            sendHTTP(conn: conn, status: "404 Not Found", contentType: "text/plain", body: Data())
        }
    }

    private func buildMediaPlaylist(sess: RegisteredSession, isAudio: Bool) async -> String {
        let localFile = isAudio ? sess.localAudioFile : sess.localVideoFile
        let remoteURLs = isAudio ? sess.audioURLs : sess.videoURLs
        let initRange = isAudio ? sess.audioInitRange : sess.videoInitRange
        let indexRange = isAudio ? sess.audioIndexRange : sess.videoIndexRange
        let mediaURI = isAudio ? "media/audio.m4a" : "media/video.mp4"

        if let initParsed = Self.parseByteRange(initRange),
           let idxParsed = Self.parseByteRange(indexRange),
           let sidxData = await fetchBytes(localFile: localFile, remoteURLs: remoteURLs, headers: sess.headers, start: idxParsed.start, end: idxParsed.end),
           let segments = Self.parseSIDXSegments(sidxData: sidxData, firstSegmentOffset: idxParsed.end + 1),
           !segments.isEmpty {
            let maxDur = segments.map(\.duration).max() ?? 10
            var lines = [
                "#EXTM3U",
                "#EXT-X-VERSION:7",
                "#EXT-X-TARGETDURATION:\(max(1, Int(ceil(maxDur))))",
                "#EXT-X-PLAYLIST-TYPE:VOD",
                "#EXT-X-MAP:URI=\"\(mediaURI)\",BYTERANGE=\"\(initParsed.length)@\(initParsed.start)\"",
            ]
            for seg in segments {
                lines.append(String(format: "#EXTINF:%.3f,", seg.duration))
                lines.append("#EXT-X-BYTERANGE:\(seg.size)@\(seg.offset)")
                lines.append(mediaURI)
            }
            lines.append("#EXT-X-ENDLIST")
            return lines.joined(separator: "\n") + "\n"
        }

        // Single-segment fallback if SIDX unavailable (e.g. offline files)
        if let totalSize = await resolveContentLength(localFile: localFile, remoteURLs: remoteURLs, headers: sess.headers), totalSize > 0 {
            let chunkSize = 2_000_000
            let lines = [
                "#EXTM3U",
                "#EXT-X-VERSION:7",
                "#EXT-X-TARGETDURATION:6000",
                "#EXT-X-PLAYLIST-TYPE:VOD",
                "#EXTINF:3600.0,",
                "#EXT-X-BYTERANGE:\(min(totalSize, max(totalSize, chunkSize)))@0",
                mediaURI,
                "#EXT-X-ENDLIST",
            ]
            return lines.joined(separator: "\n") + "\n"
        }

        return "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:600\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:600.0,\n\(mediaURI)\n#EXT-X-ENDLIST\n"
    }

    private func proxyMediaBytes(
        conn: NWConnection,
        sess: RegisteredSession,
        isAudio: Bool,
        method: String,
        rangeHeader: String?
    ) async {
        let localFile = isAudio ? sess.localAudioFile : sess.localVideoFile
        let contentType = isAudio ? "audio/mp4" : "video/mp4"
        if let localFile {
            await serveLocalFile(conn: conn, url: localFile, contentType: contentType, method: method, rangeHeader: rangeHeader)
            return
        }
        let candidates = isAudio ? sess.audioURLs : sess.videoURLs
        for remote in candidates {
            var req = URLRequest(url: remote)
            req.httpMethod = method
            for (k, v) in sess.headers { req.setValue(v, forHTTPHeaderField: k) }
            if let rangeHeader { req.setValue(rangeHeader, forHTTPHeaderField: "Range") }
            if let (data, resp) = try? await urlSession.data(for: req),
               let http = resp as? HTTPURLResponse,
               (200..<400).contains(http.statusCode) {
                let status = http.statusCode == 206 ? "206 Partial Content" : "200 OK"
                var extra: [String: String] = ["Accept-Ranges": "bytes"]
                if let cr = http.value(forHTTPHeaderField: "Content-Range") {
                    extra["Content-Range"] = cr
                }
                sendHTTP(conn: conn, status: status, contentType: contentType, extraHeaders: extra, body: method == "HEAD" ? Data() : data)
                return
            }
        }
        sendHTTP(conn: conn, status: "502 Bad Gateway", contentType: "text/plain", body: Data())
    }

    private func serveLocalFile(
        conn: NWConnection,
        url: URL,
        contentType: String,
        method: String,
        rangeHeader: String?
    ) async {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let fileSize = (attrs[.size] as? NSNumber)?.intValue,
              let handle = try? FileHandle(forReadingFrom: url) else {
            sendHTTP(conn: conn, status: "404 Not Found", contentType: "text/plain", body: Data())
            return
        }
        defer { try? handle.close() }

        var start = 0
        var end = max(0, fileSize - 1)
        var isPartial = false
        if let rangeHeader, rangeHeader.hasPrefix("bytes=") {
            let spec = rangeHeader.dropFirst(6)
            let parts = spec.split(separator: "-", omittingEmptySubsequences: false)
            if let s = parts.first.flatMap({ Int($0) }) { start = max(0, s) }
            if parts.count > 1, let e = Int(parts[1]) { end = min(fileSize - 1, e) }
            isPartial = true
        }
        if start > end || fileSize == 0 {
            sendHTTP(conn: conn, status: "416 Range Not Satisfiable", contentType: "text/plain", body: Data())
            return
        }
        let len = end - start + 1
        var extra = ["Accept-Ranges": "bytes"]
        if isPartial {
            extra["Content-Range"] = "bytes \(start)-\(end)/\(fileSize)"
        }
        var data = Data()
        if method != "HEAD" {
            try? handle.seek(toOffset: UInt64(start))
            data = (try? handle.read(upToCount: len)) ?? Data()
        }
        sendHTTP(conn: conn, status: isPartial ? "206 Partial Content" : "200 OK", contentType: contentType, extraHeaders: extra, body: data)
    }

    private func fetchBytes(
        localFile: URL?,
        remoteURLs: [URL],
        headers: [String: String],
        start: Int,
        end: Int
    ) async -> Data? {
        if let localFile, let h = try? FileHandle(forReadingFrom: localFile) {
            defer { try? h.close() }
            try? h.seek(toOffset: UInt64(start))
            return try? h.read(upToCount: end - start + 1)
        }
        for remote in remoteURLs {
            var req = URLRequest(url: remote)
            for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
            req.setValue("bytes=\(start)-\(end)", forHTTPHeaderField: "Range")
            if let (data, resp) = try? await urlSession.data(for: req),
               let http = resp as? HTTPURLResponse,
               (200..<300).contains(http.statusCode), !data.isEmpty {
                return data
            }
        }
        return nil
    }

    private func resolveContentLength(
        localFile: URL?,
        remoteURLs: [URL],
        headers: [String: String]
    ) async -> Int? {
        if let localFile,
           let attrs = try? FileManager.default.attributesOfItem(atPath: localFile.path),
           let size = (attrs[.size] as? NSNumber)?.intValue {
            return size
        }
        for remote in remoteURLs {
            var req = URLRequest(url: remote)
            req.httpMethod = "HEAD"
            for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
            if let (_, resp) = try? await urlSession.data(for: req),
               let http = resp as? HTTPURLResponse,
               http.expectedContentLength > 0 {
                return Int(http.expectedContentLength)
            }
        }
        return nil
    }

    private func sendHTTP(
        conn: NWConnection,
        status: String,
        contentType: String,
        extraHeaders: [String: String] = [:],
        body: Data
    ) {
        var header = "HTTP/1.1 \(status)\r\n"
        header += "Content-Type: \(contentType)\r\n"
        header += "Content-Length: \(body.count)\r\n"
        header += "Connection: close\r\n"
        for (k, v) in extraHeaders {
            header += "\(k): \(v)\r\n"
        }
        header += "\r\n"
        var payload = Data(header.utf8)
        payload.append(body)
        conn.send(content: payload, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }

    private static func parseByteRange(_ raw: String) -> (start: Int, end: Int, length: Int)? {
        let parts = raw.split(separator: "-")
        guard parts.count == 2,
              let s = Int(parts[0].trimmingCharacters(in: .whitespaces)),
              let e = Int(parts[1].trimmingCharacters(in: .whitespaces)),
              e >= s else {
            return nil
        }
        return (s, e, e - s + 1)
    }

    private struct SIDXSegment {
        let offset: Int
        let size: Int
        let duration: Double
    }

    private static func parseSIDXSegments(sidxData: Data, firstSegmentOffset: Int) -> [SIDXSegment]? {
        let bytes = [UInt8](sidxData)
        guard bytes.count >= 32 else { return nil }
        func u16(_ at: Int) -> Int {
            Int(bytes[at]) << 8 | Int(bytes[at + 1])
        }
        func u32(_ at: Int) -> UInt32 {
            (UInt32(bytes[at]) << 24) | (UInt32(bytes[at + 1]) << 16) | (UInt32(bytes[at + 2]) << 8) | UInt32(bytes[at + 3])
        }
        func u64(_ at: Int) -> UInt64 {
            (UInt64(u32(at)) << 32) | UInt64(u32(at + 4))
        }
        guard bytes[4] == 0x73, bytes[5] == 0x69, bytes[6] == 0x64, bytes[7] == 0x78 else {
            return nil
        }
        let version = bytes[8]
        let timescale = max(1, Int(u32(16)))
        var cursor: Int
        var currentOffset = firstSegmentOffset
        if version == 0 {
            let firstOff = Int(u32(24))
            currentOffset += firstOff
            cursor = 28
        } else {
            let firstOff = Int(u64(28))
            currentOffset += firstOff
            cursor = 36
        }
        guard cursor + 4 <= bytes.count else { return nil }
        let refCount = u16(cursor + 2)
        cursor += 4
        var segments: [SIDXSegment] = []
        segments.reserveCapacity(refCount)
        for _ in 0..<refCount {
            guard cursor + 12 <= bytes.count else { break }
            let word0 = u32(cursor)
            let size = Int(word0 & 0x7FFF_FFFF)
            let subDur = u32(cursor + 4)
            let duration = Double(subDur) / Double(timescale)
            if size > 0 {
                segments.append(SIDXSegment(offset: currentOffset, size: size, duration: duration))
                currentOffset += size
            }
            cursor += 12
        }
        return segments
    }
}

// MARK: - Live Danmaku WebSocket Client

@MainActor
@Observable
final class PiliLiveDanmakuSocket {
    private(set) var events: [PiliLiveDanmakuEvent] = []
    private(set) var onlinePopularity: Int = 0
    private(set) var isConnected = false

    private var webSocketTask: URLSessionWebSocketTask?
    private var heartbeatTask: Task<Void, Never>?
    private var receiveTask: Task<Void, Never>?

    func connect(roomID: Int, uid: Int, token: String, host: String, wssPort: Int) {
        disconnect()
        guard let url = URL(string: "wss://\(host):\(wssPort)/sub") else { return }
        var req = URLRequest(url: url)
        req.setValue("https://live.bilibili.com", forHTTPHeaderField: "Origin")
        req.setValue(PiliPlusAPIClient.browserUserAgent, forHTTPHeaderField: "User-Agent")

        let task = URLSession.shared.webSocketTask(with: req)
        webSocketTask = task
        task.resume()
        isConnected = true

        let authPayload: [String: Any] = [
            "uid": uid,
            "roomid": roomID,
            "protover": 3,
            "platform": "web",
            "type": 2,
            "key": token,
        ]
        if let jsonData = try? JSONSerialization.data(withJSONObject: authPayload) {
            let packet = Self.encodePacket(op: 7, payload: jsonData)
            task.send(.data(packet)) { _ in }
        }

        heartbeatTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                guard !Task.isCancelled, let ws = self?.webSocketTask else { break }
                let hb = Self.encodePacket(op: 2, payload: Data("[object Object]".utf8))
                try? await ws.send(.data(hb))
            }
        }

        receiveTask = Task { [weak self] in
            while !Task.isCancelled, let ws = self?.webSocketTask {
                do {
                    let msg = try await ws.receive()
                    if case .data(let data) = msg {
                        self?.handleFrame(data)
                    }
                } catch {
                    self?.isConnected = false
                    break
                }
            }
        }
    }

    func disconnect() {
        heartbeatTask?.cancel()
        heartbeatTask = nil
        receiveTask?.cancel()
        receiveTask = nil
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        isConnected = false
    }

    func appendLocal(_ event: PiliLiveDanmakuEvent) {
        events.append(event)
        if events.count > 250 {
            events.removeFirst(events.count - 250)
        }
    }

    private func handleFrame(_ data: Data) {
        let parsed = Self.decodePackets(data)
        for packet in parsed {
            switch packet.op {
            case 3:
                if packet.body.count >= 4 {
                    let pop = packet.body.prefix(4).reduce(0) { ($0 << 8) | Int($1) }
                    onlinePopularity = pop
                }
            case 5:
                if let json = try? JSONSerialization.jsonObject(with: packet.body) as? [String: Any],
                   let event = Self.parseCommand(json) {
                    appendLocal(event)
                }
            default:
                break
            }
        }
    }

    private static func encodePacket(op: UInt32, payload: Data) -> Data {
        let total = UInt32(16 + payload.count)
        var header = Data(count: 16)
        header[0] = UInt8((total >> 24) & 0xFF)
        header[1] = UInt8((total >> 16) & 0xFF)
        header[2] = UInt8((total >> 8) & 0xFF)
        header[3] = UInt8(total & 0xFF)
        header[4] = 0
        header[5] = 16
        header[6] = 0
        header[7] = 1
        header[8] = UInt8((op >> 24) & 0xFF)
        header[9] = UInt8((op >> 16) & 0xFF)
        header[10] = UInt8((op >> 8) & 0xFF)
        header[11] = UInt8(op & 0xFF)
        header[12] = 0
        header[13] = 0
        header[14] = 0
        header[15] = 1
        header.append(payload)
        return header
    }

    private struct Packet {
        let op: Int
        let body: Data
    }

    private static func decodePackets(_ data: Data) -> [Packet] {
        var result: [Packet] = []
        let bytes = [UInt8](data)
        var offset = 0
        func u32(_ at: Int) -> Int {
            (Int(bytes[at]) << 24) | (Int(bytes[at + 1]) << 16) | (Int(bytes[at + 2]) << 8) | Int(bytes[at + 3])
        }
        func u16(_ at: Int) -> Int {
            (Int(bytes[at]) << 8) | Int(bytes[at + 1])
        }
        while offset + 16 <= bytes.count {
            let packetLen = u32(offset)
            let headerLen = u16(offset + 4)
            let ver = u16(offset + 6)
            let op = u32(offset + 8)
            guard packetLen >= headerLen, offset + packetLen <= bytes.count else { break }
            let body = Data(bytes[(offset + headerLen)..<(offset + packetLen)])
            if ver == 2, let decompressed = decompress(body, algorithm: COMPRESSION_ZLIB) {
                result.append(contentsOf: decodePackets(decompressed))
            } else if ver == 3, let decompressed = decompress(body, algorithm: COMPRESSION_BROTLI) {
                result.append(contentsOf: decodePackets(decompressed))
            } else {
                result.append(Packet(op: op, body: body))
            }
            offset += packetLen
        }
        return result
    }

    private static func decompress(_ input: Data, algorithm: compression_algorithm) -> Data? {
        let trimmed: Data
        if algorithm == COMPRESSION_ZLIB, input.count > 2, input[input.startIndex] == 0x78 {
            trimmed = input.dropFirst(2)
        } else {
            trimmed = input
        }
        return trimmed.withUnsafeBytes { rawBuf -> Data? in
            guard let base = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return nil }
            var dstCapacity = max(65_536, trimmed.count * 12)
            for _ in 0..<4 {
                var out = Data(count: dstCapacity)
                let decodedCount = out.withUnsafeMutableBytes { outRaw -> Int in
                    guard let outPtr = outRaw.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                    return compression_decode_buffer(outPtr, dstCapacity, base, trimmed.count, nil, algorithm)
                }
                if decodedCount > 0 && decodedCount < dstCapacity {
                    out.count = decodedCount
                    return out
                }
                dstCapacity *= 4
            }
            return nil
        }
    }

    private static func parseCommand(_ json: [String: Any]) -> PiliLiveDanmakuEvent? {
        let cmd = (json["cmd"] as? String) ?? ""
        if cmd.hasPrefix("DANMU_MSG"), let info = json["info"] as? [Any], info.count >= 3 {
            let text = (info[1] as? String) ?? ""
            let userInfo = info[2] as? [Any]
            let uid = (userInfo?.first as? Int) ?? 0
            let uname = (userInfo?.count ?? 0) > 1 ? ((userInfo?[1] as? String) ?? "观众") : "观众"
            let meta = info.first as? [Any]
            let color = (meta?.count ?? 0) > 3 ? UInt32((meta?[3] as? Int) ?? 0xFFFFFF) : 0xFFFFFF
            let medalArr = info.count > 3 ? (info[3] as? [Any]) : nil
            let medalLevel = (medalArr?.first as? Int) ?? 0
            let medalName = (medalArr?.count ?? 0) > 1 ? ((medalArr?[1] as? String) ?? "") : ""
            return PiliLiveDanmakuEvent(
                id: UUID().uuidString,
                kind: .danmaku,
                uid: uid,
                senderName: uname,
                text: text,
                colorHex: color,
                medalName: medalName,
                medalLevel: medalLevel,
                price: 0,
                timestamp: Date()
            )
        }
        if cmd == "SUPER_CHAT_MESSAGE", let d = json["data"] as? [String: Any] {
            let user = d["user_info"] as? [String: Any]
            let price = Double(d["price"] as? Int ?? 0)
            return PiliLiveDanmakuEvent(
                id: UUID().uuidString,
                kind: .superChat,
                uid: d["uid"] as? Int ?? 0,
                senderName: (user?["uname"] as? String) ?? "SC",
                text: (d["message"] as? String) ?? "",
                colorHex: 0xFFD54F,
                medalName: "SC",
                medalLevel: Int(price),
                price: price,
                timestamp: Date()
            )
        }
        if cmd == "SEND_GIFT", let d = json["data"] as? [String: Any] {
            let uname = (d["uname"] as? String) ?? "用户"
            let gift = (d["giftName"] as? String) ?? "礼物"
            let num = d["num"] as? Int ?? 1
            return PiliLiveDanmakuEvent(
                id: UUID().uuidString,
                kind: .gift,
                uid: d["uid"] as? Int ?? 0,
                senderName: uname,
                text: "\(d["action"] as? String ?? "投喂") \(gift) ×\(num)",
                colorHex: 0xFF80AB,
                medalName: "",
                medalLevel: 0,
                price: 0,
                timestamp: Date()
            )
        }
        return nil
    }
}

// MARK: - Offline Download Manager

@MainActor
@Observable
final class PiliDownloadManager {
    static let shared = PiliDownloadManager()

    private(set) var tasks: [PiliDownloadTask] = []
    private var activeJobs: [String: Task<Void, Never>] = [:]
    private let baseDir: URL
    private let indexURL: URL

    private init() {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        baseDir = appSupport.appendingPathComponent("PiliPlus/Downloads", isDirectory: true)
        indexURL = baseDir.appendingPathComponent("index.json")
        try? FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
        loadIndex()
    }

    func task(for bvid: String, cid: Int) -> PiliDownloadTask? {
        tasks.first { $0.bvid == bvid && $0.cid == cid }
    }

    func localFiles(for bvid: String, cid: Int) -> (videoURL: URL, audioURL: URL?)? {
        guard let item = task(for: bvid, cid: cid),
              item.status == .completed,
              let vRel = item.localVideoRelativePath else {
            return nil
        }
        let vURL = baseDir.appendingPathComponent(vRel)
        guard FileManager.default.fileExists(atPath: vURL.path) else { return nil }
        let aURL = item.localAudioRelativePath.map { baseDir.appendingPathComponent($0) }
        return (vURL, aURL.flatMap { FileManager.default.fileExists(atPath: $0.path) ? $0 : nil })
    }

    func enqueue(video: PiliVideoItem, cid: Int, quality: Int) {
        let targetCid = cid > 0 ? cid : (video.pages.first?.cid ?? video.cid)
        let id = "\(video.bvid)_\(targetCid)"
        if activeJobs[id] != nil { return }
        if let existing = tasks.first(where: { $0.id == id }), existing.status == .completed {
            return
        }

        let taskItem = PiliDownloadTask(
            bvid: video.bvid,
            aid: video.aid,
            cid: targetCid,
            title: video.title,
            authorName: video.authorName,
            coverURL: video.coverURL,
            qualityLabel: "\(quality)P",
            status: .queued,
            progress: 0,
            downloadedBytes: 0,
            totalBytes: 0,
            createdAt: Date()
        )
        upsert(taskItem)
        enforceMaxCacheSize()
        scheduleNextQueuedDownload()
    }

    func enforceMaxCacheSize() {
        let limitBytes = Int64(max(64, PiliRuntimeConfigCache.shared.maxCacheSizeMB)) * 1024 * 1024
        var total = tasks.reduce(Int64(0)) { $0 + $1.downloadedBytes }
        guard total > limitBytes else { return }
        let completedOldest = tasks.filter { $0.status == .completed }.sorted { $0.createdAt < $1.createdAt }
        for item in completedOldest where total > limitBytes {
            total -= item.downloadedBytes
            deleteTask(id: item.id)
        }
    }

    private func scheduleNextQueuedDownload() {
        let limit = max(1, min(5, PiliPlusSettingsStore.shared.snapshot.maxConcurrentDownloads))
        while activeJobs.count < limit,
              let next = tasks.first(where: { $0.status == .queued && activeJobs[$0.id] == nil }) {
            startDownloadJob(for: next)
        }
    }

    private func startDownloadJob(for initialItem: PiliDownloadTask) {
        var taskItem = initialItem
        let id = taskItem.id
        let quality = Int(taskItem.qualityLabel.replacingOccurrences(of: "P", with: "").replacingOccurrences(of: " DASH", with: "")) ?? 80
        let targetCid = taskItem.cid
        let preferredCDN = PiliPlusSettingsStore.shared.snapshot.preferredCDN
        let audioIgnoreCDN = PiliPlusSettingsStore.shared.snapshot.audioIgnoreCDN

        activeJobs[id] = Task { [weak self] in
            guard let self else { return }
            let bgID = UIApplication.shared.beginBackgroundTask(withName: "PiliDownload_\(id)")
            defer {
                if bgID != .invalid { UIApplication.shared.endBackgroundTask(bgID) }
            }
            taskItem.status = .downloading
            self.upsert(taskItem)
            do {
                let dirName = id
                let itemDir = self.baseDir.appendingPathComponent(dirName, isDirectory: true)
                try FileManager.default.createDirectory(at: itemDir, withIntermediateDirectories: true)

                if let dash = try? await PiliPlusAPIClient.shared.fetchDashPlayStream(
                    bvid: taskItem.bvid,
                    aid: taskItem.aid,
                    cid: targetCid,
                    qn: quality
                ) {
                    taskItem.qualityLabel = dash.qualityLabel
                    self.upsert(taskItem)
                    let vPath = itemDir.appendingPathComponent("video.m4s")
                    let vURL = PiliCDNHelper.rewrite(urlString: dash.selectedVideo.baseURL, preferredCDNName: preferredCDN, isAudio: false, audioIgnoreCDN: audioIgnoreCDN)
                    try await self.downloadFile(from: vURL, to: vPath, taskItem: &taskItem, weight: 0.75, baseProgress: 0)
                    taskItem.localVideoRelativePath = "\(dirName)/video.m4s"
                    if let audio = dash.selectedAudio {
                        let aPath = itemDir.appendingPathComponent("audio.m4s")
                        let aURL = PiliCDNHelper.rewrite(urlString: audio.baseURL, preferredCDNName: preferredCDN, isAudio: true, audioIgnoreCDN: audioIgnoreCDN)
                        try await self.downloadFile(from: aURL, to: aPath, taskItem: &taskItem, weight: 0.25, baseProgress: 0.75)
                        taskItem.localAudioRelativePath = "\(dirName)/audio.m4s"
                    }
                } else {
                    let single = try await PiliPlusAPIClient.shared.fetchVideoPlayStream(bvid: taskItem.bvid, aid: taskItem.aid, cid: targetCid, qn: quality)
                    taskItem.qualityLabel = single.qualityLabel
                    let vPath = itemDir.appendingPathComponent("video.mp4")
                    try await self.downloadFile(from: single.url.absoluteString, to: vPath, taskItem: &taskItem, weight: 1.0, baseProgress: 0)
                    taskItem.localVideoRelativePath = "\(dirName)/video.mp4"
                }

                let dm = await PiliPlusAPIClient.shared.fetchDanmakuSegments(aid: taskItem.aid, cid: targetCid, durationSeconds: 3600)
                if !dm.isEmpty,
                   let json = try? JSONSerialization.data(withJSONObject: dm.map { ["t": $0.timeSeconds, "m": $0.mode.rawValue, "c": $0.colorRGB, "s": $0.text] }) {
                    try? json.write(to: itemDir.appendingPathComponent("danmaku.json"))
                    taskItem.localDanmakuRelativePath = "\(dirName)/danmaku.json"
                }

                taskItem.status = .completed
                taskItem.progress = 1.0
                self.upsert(taskItem)
                PiliLogStore.shared.log(.info, category: "Download", "缓存完成: \(taskItem.title)")
            } catch {
                if Task.isCancelled {
                    taskItem.status = .paused
                } else {
                    taskItem.status = .failed
                    taskItem.errorMessage = error.localizedDescription
                    PiliLogStore.shared.log(.error, category: "Download", "缓存失败: \(error.localizedDescription)")
                }
                self.upsert(taskItem)
            }
            self.activeJobs.removeValue(forKey: id)
            self.scheduleNextQueuedDownload()
        }
    }

    func pauseOrCancel(id: String) {
        activeJobs[id]?.cancel()
        activeJobs.removeValue(forKey: id)
        if var item = tasks.first(where: { $0.id == id }) {
            item.status = .paused
            upsert(item)
        }
    }

    func resumeOrRetry(task: PiliDownloadTask) {
        guard task.status != .completed && task.status != .downloading else { return }
        let limit = max(1, min(5, PiliPlusSettingsStore.shared.snapshot.maxConcurrentDownloads))
        if activeJobs.count >= limit {
            var queued = task
            queued.status = .queued
            upsert(queued)
            return
        }
        let video = PiliVideoItem(
            aid: task.aid,
            bvid: task.bvid,
            cid: task.cid,
            title: task.title,
            coverURL: task.coverURL,
            authorName: task.authorName
        )
        let qn = Int(task.qualityLabel.replacingOccurrences(of: "P", with: "").replacingOccurrences(of: " DASH", with: "")) ?? 80
        var updated = task
        updated.status = .queued
        updated.errorMessage = nil
        upsert(updated)
        let _ = (video, qn)
        scheduleNextQueuedDownload()
    }

    func loadLocalDanmaku(for bvid: String, cid: Int) -> [PiliDanmakuItem]? {
        guard let item = task(for: bvid, cid: cid),
              let rel = item.localDanmakuRelativePath else { return nil }
        let url = baseDir.appendingPathComponent(rel)
        guard let data = try? Data(contentsOf: url),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return nil
        }
        return arr.enumerated().compactMap { idx, obj in
            guard let text = obj["s"] as? String else { return nil }
            let t = obj["t"] as? Double ?? 0
            let m = obj["m"] as? Int ?? 1
            let c = UInt32(obj["c"] as? Int ?? 0xFFFFFF)
            return PiliDanmakuItem(
                id: "offline_\(cid)_\(idx)",
                timeSeconds: t,
                mode: PiliDanmakuItem.Mode(rawValue: m) ?? .scroll,
                fontSize: 18,
                colorRGB: c,
                text: text
            )
        }
    }

    func deleteTask(id: String) {
        activeJobs[id]?.cancel()
        activeJobs.removeValue(forKey: id)
        tasks.removeAll { $0.id == id }
        let dir = baseDir.appendingPathComponent(id, isDirectory: true)
        try? FileManager.default.removeItem(at: dir)
        saveIndex()
    }

    func clearAll() {
        for job in activeJobs.values { job.cancel() }
        activeJobs.removeAll()
        tasks.removeAll()
        try? FileManager.default.removeItem(at: baseDir)
        try? FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
        saveIndex()
    }

    func totalDiskUsageString() -> String {
        let total = tasks.reduce(Int64(0)) { $0 + $1.downloadedBytes }
        return ByteCountFormatter.string(fromByteCount: total, countStyle: .file)
    }

    private func downloadFile(
        from rawURL: String,
        to dest: URL,
        taskItem: inout PiliDownloadTask,
        weight: Double,
        baseProgress: Double
    ) async throws {
        guard let url = URL(string: PiliFormat.httpsURL(rawURL)) else { throw PiliAPIError.invalidURL }
        let existingSize = ((try? FileManager.default.attributesOfItem(atPath: dest.path))?[.size] as? NSNumber)?.int64Value ?? 0
        var req = URLRequest(url: url)
        req.setValue(PiliPlusAPIClient.referer, forHTTPHeaderField: "Referer")
        req.setValue(PiliPlusAPIClient.browserUserAgent, forHTTPHeaderField: "User-Agent")
        if existingSize > 0 {
            req.setValue("bytes=\(existingSize)-", forHTTPHeaderField: "Range")
        }
        let (bytes, resp) = try await URLSession.shared.bytes(for: req)
        let http = resp as? HTTPURLResponse
        let isPartial = http?.statusCode == 206 && existingSize > 0
        if http?.statusCode == 416 { return }
        let remaining = max(1, resp.expectedContentLength)
        let expectedTotal = isPartial ? existingSize + remaining : remaining
        taskItem.totalBytes = max(taskItem.totalBytes, expectedTotal)

        if !isPartial {
            FileManager.default.createFile(atPath: dest.path, contents: nil)
        }
        let handle = try FileHandle(forWritingTo: dest)
        defer { try? handle.close() }
        if isPartial {
            try handle.seekToEnd()
        }

        var chunk = Data()
        var received: Int64 = isPartial ? existingSize : 0
        for try await byte in bytes {
            if Task.isCancelled { throw CancellationError() }
            chunk.append(byte)
            received += 1
            if chunk.count >= 65536 {
                try handle.write(contentsOf: chunk)
                chunk.removeAll(keepingCapacity: true)
                taskItem.downloadedBytes = received
                taskItem.progress = min(0.99, baseProgress + (Double(received) / Double(expectedTotal)) * weight)
                upsert(taskItem)
            }
        }
        if !chunk.isEmpty {
            try handle.write(contentsOf: chunk)
            taskItem.downloadedBytes = received
        }
    }

    private func upsert(_ item: PiliDownloadTask) {
        if let idx = tasks.firstIndex(where: { $0.id == item.id }) {
            tasks[idx] = item
        } else {
            tasks.insert(item, at: 0)
        }
        saveIndex()
    }

    private func loadIndex() {
        guard let data = try? Data(contentsOf: indexURL),
              let decoded = try? JSONDecoder().decode([PiliDownloadTask].self, from: data) else {
            return
        }
        tasks = decoded.map { item in
            var copy = item
            if copy.status == .downloading || copy.status == .queued {
                copy.status = .paused
            }
            return copy
        }
    }

    private func saveIndex() {
        if let data = try? JSONEncoder().encode(tasks) {
            try? data.write(to: indexURL)
        }
    }
}

// MARK: - DLNA & AirPlay Casting

struct PiliDLNADevice: Identifiable, Hashable, Sendable {
    var id: String { locationURL }
    let locationURL: String
    let friendlyName: String
    let controlURL: String
}

@MainActor
@Observable
final class PiliDLNACaster {
    static let shared = PiliDLNACaster()

    private(set) var devices: [PiliDLNADevice] = []
    private(set) var isScanning = false
    private(set) var statusMessage: String = ""

    private init() {}

    func discover() {
        isScanning = true
        statusMessage = "正在搜索局域网投屏设备..."
        devices = []

        Task.detached { [weak self] in
            let foundURLs = await Self.sendSSDPProbe()
            var resolved: [PiliDLNADevice] = []
            for loc in foundURLs {
                if let dev = await Self.fetchDeviceDescription(location: loc) {
                    resolved.append(dev)
                }
            }
            let foundDevices = resolved
            await MainActor.run { [weak self] in
                self?.devices = foundDevices
                self?.isScanning = false
                self?.statusMessage = foundDevices.isEmpty ? "未发现 DLNA 设备，建议使用 AirPlay 或检查局域网权限" : "发现 \(foundDevices.count) 台设备"
            }
        }
    }

    func cast(streamURL: URL, title: String, to device: PiliDLNADevice) async {
        statusMessage = "正在投屏到 \(device.friendlyName)..."
        guard let url = URL(string: device.controlURL) else {
            statusMessage = "设备控制地址无效"
            return
        }
        let escapedURL = Self.xmlEscape(streamURL.absoluteString)
        let escapedTitle = Self.xmlEscape(title)
        let soapBody = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <InstanceID>0</InstanceID>
              <CurrentURI>\(escapedURL)</CurrentURI>
              <CurrentURIMetaData>&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"&gt;&lt;item&gt;&lt;dc:title xmlns:dc="http://purl.org/dc/elements/1.1/"&gt;\(escapedTitle)&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
            </u:SetAVTransportURI>
          </s:Body>
        </s:Envelope>
        """
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("text/xml; charset=\"utf-8\"", forHTTPHeaderField: "Content-Type")
        req.setValue("\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"", forHTTPHeaderField: "SOAPACTION")
        req.httpBody = Data(soapBody.utf8)
        do {
            let (_, _) = try await URLSession.shared.data(for: req)
            try await sendPlay(to: url)
            statusMessage = "已投屏至「\(device.friendlyName)」"
        } catch {
            statusMessage = "投屏失败：\(error.localizedDescription)"
        }
    }

    private func sendPlay(to controlURL: URL) async throws {
        let playSOAP = """
        <?xml version="1.0" encoding="utf-8"?>
        <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
          <s:Body>
            <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
              <InstanceID>0</InstanceID>
              <Speed>1</Speed>
            </u:Play>
          </s:Body>
        </s:Envelope>
        """
        var req = URLRequest(url: controlURL)
        req.httpMethod = "POST"
        req.setValue("text/xml; charset=\"utf-8\"", forHTTPHeaderField: "Content-Type")
        req.setValue("\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", forHTTPHeaderField: "SOAPACTION")
        req.httpBody = Data(playSOAP.utf8)
        let (_, _) = try await URLSession.shared.data(for: req)
    }

    private static func sendSSDPProbe() async -> [String] {
        await withCheckedContinuation { cont in
            let endpoint = NWEndpoint.hostPort(host: "239.255.255.250", port: 1900)
            let conn = NWConnection(to: endpoint, using: .udp)
            let q = DispatchQueue(label: "dev.xiaomei.piliplus.ssdp")
            var locations = Set<String>()
            var finished = false
            let ssdpMsg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:service:AVTransport:1\r\n\r\n"

            func finish() {
                guard !finished else { return }
                finished = true
                conn.cancel()
                cont.resume(returning: Array(locations))
            }

            func receiveNext() {
                conn.receiveMessage { data, _, _, _ in
                    if let data, let text = String(data: data, encoding: .utf8) {
                        for line in text.components(separatedBy: "\r\n") {
                            if line.lowercased().hasPrefix("location:") {
                                let loc = line.dropFirst(9).trimmingCharacters(in: .whitespaces)
                                if !loc.isEmpty { locations.insert(loc) }
                            }
                        }
                    }
                    if !finished { receiveNext() }
                }
            }

            conn.stateUpdateHandler = { state in
                if case .ready = state {
                    conn.send(content: Data(ssdpMsg.utf8), completion: .contentProcessed { _ in })
                    receiveNext()
                }
            }
            conn.start(queue: q)
            q.asyncAfter(deadline: .now() + 2.5) { finish() }
        }
    }

    private static func fetchDeviceDescription(location: String) async -> PiliDLNADevice? {
        guard let url = URL(string: location),
              let (data, _) = try? await URLSession.shared.data(from: url),
              let xml = String(data: data, encoding: .utf8) else {
            return nil
        }
        let name = extractTag("friendlyName", from: xml) ?? url.host ?? "DLNA 设备"
        let base = "\(url.scheme ?? "http")://\(url.host ?? ""):\(url.port ?? 80)"
        guard let range = xml.range(of: "urn:schemas-upnp-org:service:AVTransport:1") else { return nil }
        let slice = String(xml[range.upperBound...])
        let rawControl = extractTag("controlURL", from: slice) ?? "/AVTransport/control"
        let controlURL = rawControl.hasPrefix("http") ? rawControl : (base + (rawControl.hasPrefix("/") ? rawControl : "/\(rawControl)"))
        return PiliDLNADevice(locationURL: location, friendlyName: name, controlURL: controlURL)
    }

    private static func extractTag(_ tag: String, from xml: String) -> String? {
        guard let start = xml.range(of: "<\(tag)>"),
              let end = xml[start.upperBound...].range(of: "</\(tag)>") else {
            return nil
        }
        return String(xml[start.upperBound..<end.lowerBound]).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func xmlEscape(_ s: String) -> String {
        s.replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
    }
}

struct PiliAirPlayRoutePicker: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.activeTintColor = UIColor(red: 0.984, green: 0.447, blue: 0.6, alpha: 1)
        picker.tintColor = .white
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
}

// MARK: - Background Audio Session & Now Playing Coordinator

@MainActor
final class PiliAudioSessionCoordinator {
    static let shared = PiliAudioSessionCoordinator()
    private var commandsConfigured = false
    private weak var activePlayer: AVPlayer?

    private init() {}

    func activatePlayback(title: String, artist: String, duration: Double, currentTime: Double, rate: Float, player: AVPlayer) {
        activePlayer = player
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)

        guard PiliPlusSettingsStore.shared.snapshot.backgroundAudioEnabled else {
            MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            return
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = [
            MPMediaItemPropertyTitle: title,
            MPMediaItemPropertyArtist: artist,
            MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: currentTime,
            MPNowPlayingInfoPropertyPlaybackRate: rate,
        ]
        if !commandsConfigured {
            commandsConfigured = true
            let center = MPRemoteCommandCenter.shared()
            center.playCommand.addTarget { [weak self] _ in
                Task { @MainActor in
                    self?.activePlayer?.play()
                }
                return .success
            }
            center.pauseCommand.addTarget { [weak self] _ in
                Task { @MainActor in
                    self?.activePlayer?.pause()
                }
                return .success
            }
        }
    }
}

// MARK: - Video GIF Exporter & Study Notes

enum PiliVideoGIFExporter {
    static func exportGIF(from asset: AVAsset?, startSeconds: Double, duration: Double = 3.0) async throws -> URL {
        guard let asset else { throw PiliAPIError.noPlayableStream }
        let generator = AVAssetImageGenerator(asset: asset)
        generator.appliesPreferredTrackTransform = true
        generator.maximumSize = CGSize(width: 480, height: 270)
        generator.requestedTimeToleranceBefore = .init(seconds: 0.1, preferredTimescale: 600)
        generator.requestedTimeToleranceAfter = .init(seconds: 0.1, preferredTimescale: 600)

        let fps = 8.0
        let count = max(6, Int(duration * fps))
        let outURL = FileManager.default.temporaryDirectory.appendingPathComponent("pili_clip_\(Int(Date().timeIntervalSince1970)).gif")
        guard let dest = CGImageDestinationCreateWithURL(outURL as CFURL, UTType.gif.identifier as CFString, count, nil) else {
            throw PiliAPIError.decodeFailed
        }
        let fileProps = [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFLoopCount: 0]] as CFDictionary
        CGImageDestinationSetProperties(dest, fileProps)
        let frameProps = [kCGImagePropertyGIFDictionary: [kCGImagePropertyGIFDelayTime: 1.0 / fps]] as CFDictionary

        for i in 0..<count {
            let t = CMTime(seconds: max(0, startSeconds) + Double(i) / fps, preferredTimescale: 600)
            if let cg = try? generator.copyCGImage(at: t, actualTime: nil) {
                CGImageDestinationAddImage(dest, cg, frameProps)
            }
        }
        guard CGImageDestinationFinalize(dest) else {
            throw PiliAPIError.decodeFailed
        }
        return outURL
    }
}

@MainActor
@Observable
final class PiliVideoNoteStore {
    static let shared = PiliVideoNoteStore()
    private let key = "litetalk.piliplus.videonotes.v1"
    private(set) var notes: [PiliVideoNote] = []

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([PiliVideoNote].self, from: data) {
            notes = decoded
        }
    }

    func notes(for bvid: String) -> [PiliVideoNote] {
        notes.filter { $0.bvid == bvid }.sorted { $0.timestampSeconds < $1.timestampSeconds }
    }

    func addNote(bvid: String, title: String, timestamp: Double, content: String) {
        let trimmed = content.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let note = PiliVideoNote(id: UUID(), bvid: bvid, videoTitle: title, timestampSeconds: timestamp, content: trimmed, updatedAt: Date())
        notes.insert(note, at: 0)
        persist()
    }

    func deleteNote(id: UUID) {
        notes.removeAll { $0.id == id }
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(notes) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: - Super-Resolution Sharpening, Loudness Normalization, Network Monitor & CDN

@MainActor
@Observable
final class PiliNetworkMonitor {
    static let shared = PiliNetworkMonitor()
    private(set) var isCellular: Bool = false
    private let monitor = NWPathMonitor()

    private init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let cellular = path.usesInterfaceType(.cellular) && !path.usesInterfaceType(.wifi) && !path.usesInterfaceType(.wiredEthernet)
            Task { @MainActor in
                self?.isCellular = cellular
            }
        }
        monitor.start(queue: DispatchQueue(label: "dev.xiaomei.piliplus.netmonitor"))
    }
}

enum PiliCDNHelper {
    static let knownCDNs: [(name: String, host: String)] = [
        ("默认", ""),
        ("ali 阿里云", "upos-sz-mirrorali.bilivideo.com"),
        ("cos 腾讯云", "upos-sz-mirrorcos.bilivideo.com"),
        ("hw 华为云", "upos-sz-mirrorhw.bilivideo.com"),
        ("bda2 百度云", "upos-sz-mirrorbda2.bilivideo.com"),
        ("ks3 金山云", "upos-sz-mirrorks3.bilivideo.com"),
        ("mcdn 节点", "upos-sz-mirroralib.bilivideo.com"),
    ]

    static func rewrite(urlString: String, preferredCDNName: String, isAudio: Bool = false, audioIgnoreCDN: Bool = false) -> String {
        if isAudio && audioIgnoreCDN {
            return urlString
        }
        let targetHost = knownCDNs.first(where: { $0.name == preferredCDNName || $0.host == preferredCDNName })?.host
            ?? (preferredCDNName.contains(".") ? preferredCDNName : "")
        guard preferredCDNName != "默认",
              !targetHost.isEmpty,
              var comps = URLComponents(string: PiliFormat.httpsURL(urlString)),
              let host = comps.host,
              !(PiliRuntimeConfigCache.shared.freeFlowSupport && (host.contains("mcdn") || host.contains("szbdyd"))),
              host.contains("bilivideo.") || host.contains("akamaized.") else {
            return urlString
        }
        comps.host = targetHost
        return comps.string ?? urlString
    }
}

enum PiliVideoEnhancementProcessor {
    @MainActor
    static func applyEnhancements(
        to item: AVPlayerItem,
        enableSuperRes: Bool,
        enableLoudnorm: Bool
    ) {
        let asset = item.asset
        let strength = PiliPlusSettingsStore.shared.snapshot.superResolutionStrength
        if enableSuperRes {
            Task { @MainActor in
                if let tracks = try? await asset.loadTracks(withMediaType: .video), !tracks.isEmpty,
                   let comp = try? await AVVideoComposition.videoComposition(with: asset, applyingCIFiltersWithHandler: { request in
                       var output = request.sourceImage.clampedToExtent()
                       if let filter = CIFilter(name: "CIUnsharpMask") {
                           filter.setValue(output, forKey: kCIInputImageKey)
                           filter.setValue(1.4, forKey: kCIInputRadiusKey)
                           filter.setValue(max(0.2, min(1.5, strength)), forKey: kCIInputIntensityKey)
                           if let filtered = filter.outputImage {
                               output = filtered.cropped(to: request.sourceImage.extent)
                           }
                       }
                       request.finish(with: output, context: nil)
                   }) {
                    item.videoComposition = comp
                }
            }
        }
        if enableLoudnorm {
            Task { @MainActor in
                if let audioTracks = try? await asset.loadTracks(withMediaType: .audio), !audioTracks.isEmpty {
                    let mix = AVMutableAudioMix()
                    mix.inputParameters = audioTracks.map { track in
                        let params = AVMutableAudioMixInputParameters(track: track)
                        params.setVolume(0.82, at: .zero)
                        return params
                    }
                    item.audioMix = mix
                }
            }
        }
    }
}

// MARK: - MediaList Queue & Offline MP4 Muxer

@MainActor
@Observable
final class PiliMediaListQueue {
    static let shared = PiliMediaListQueue()

    var queueTitle: String = ""
    var items: [PiliVideoItem] = []
    var currentIndex: Int = 0

    private init() {}

    var hasQueue: Bool { items.count > 1 }

    func setQueue(title: String, videos: [PiliVideoItem], currentBVID: String) {
        queueTitle = title
        items = videos
        currentIndex = videos.firstIndex(where: { $0.bvid == currentBVID }) ?? 0
    }

    func nextVideo(currentBVID: String, repeatMode: PiliPlayRepeatMode) -> PiliVideoItem? {
        guard items.count > 1 else { return nil }
        let idx = items.firstIndex(where: { $0.bvid == currentBVID }) ?? currentIndex
        let nextIdx: Int?
        switch repeatMode {
        case .reverseSequential:
            nextIdx = idx - 1 >= 0 ? idx - 1 : nil
        case .listLoop:
            nextIdx = (idx + 1) % items.count
        case .sequential:
            nextIdx = idx + 1 < items.count ? idx + 1 : nil
        case .pauseAtEnd, .singleLoop:
            nextIdx = nil
        }
        guard let nextIdx, nextIdx < items.count else { return nil }
        currentIndex = nextIdx
        return items[nextIdx]
    }

    func clear() {
        queueTitle = ""
        items = []
        currentIndex = 0
    }
}

enum PiliOfflineMP4Exporter {
    static func exportMP4(videoFile: URL, audioFile: URL?, title: String) async throws -> URL {
        let comp = AVMutableComposition()
        let vAsset = AVURLAsset(url: videoFile)
        if let vTrack = try? await vAsset.loadTracks(withMediaType: .video).first,
           let compV = comp.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid) {
            let vDur = (try? await vAsset.load(.duration)) ?? .zero
            try? compV.insertTimeRange(CMTimeRange(start: .zero, duration: vDur), of: vTrack, at: .zero)
        }
        if let audioFile {
            let aAsset = AVURLAsset(url: audioFile)
            if let aTrack = try? await aAsset.loadTracks(withMediaType: .audio).first,
               let compA = comp.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) {
                let aDur = (try? await aAsset.load(.duration)) ?? .zero
                try? compA.insertTimeRange(CMTimeRange(start: .zero, duration: aDur), of: aTrack, at: .zero)
            }
        } else if let aTrack = try? await vAsset.loadTracks(withMediaType: .audio).first,
                  let compA = comp.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) {
            let vDur = (try? await vAsset.load(.duration)) ?? .zero
            try? compA.insertTimeRange(CMTimeRange(start: .zero, duration: vDur), of: aTrack, at: .zero)
        }

        let safeTitle = title.replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: ":", with: "_")
            .prefix(40)
        let outURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("PiliPlus_\(safeTitle)_\(Int(Date().timeIntervalSince1970)).mp4")
        try? FileManager.default.removeItem(at: outURL)

        guard let session = AVAssetExportSession(asset: comp, presetName: AVAssetExportPresetPassthrough)
            ?? AVAssetExportSession(asset: comp, presetName: AVAssetExportPresetHighestQuality) else {
            throw NSError(domain: "PiliMP4Export", code: -1, userInfo: [NSLocalizedDescriptionKey: "无法创建 MP4 导出器"])
        }
        session.outputURL = outURL
        session.outputFileType = .mp4
        await session.export()
        if session.status == .completed {
            return outURL
        }
        throw session.error ?? NSError(domain: "PiliMP4Export", code: -2, userInfo: [NSLocalizedDescriptionKey: "MP4 合并导出失败"])
    }
}
