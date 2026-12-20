import Foundation

/// The app's tcpDomains are supplied by the host, not the mini program. A grant
/// for HTTP uploads is NOT a grant to open a streaming socket. Never echo the
/// stream name (which may contain the publishing key) to JS, UI or diagnostics.
struct MiniProgramPublishTarget: Sendable, Equatable {
    let host: String
    let port: Int
    let app: String
    let stream: String
    var authority: String { "\(host):\(port)" }
    var tcURL: String { "rtmps://\(host)" + (port == 443 ? "" : ":\(port)") + "/" + app }

    init?(_ raw: String, policy: MiniProgramNetworkPolicy) {
        guard raw.utf8.count <= 4096, raw.utf8.allSatisfy({ (33...126).contains($0) && $0 != 92 }),
            let url = URLComponents(string: raw, encodingInvalidCharacters: false),
            url.scheme?.lowercased() == "rtmps", let host = url.host?.lowercased(),
            url.user == nil, url.password == nil, url.fragment == nil,
            url.percentEncodedHost?.lowercased() == host, !host.contains(".."),
            !host.hasPrefix("."), !host.hasSuffix("."),
            raw.dropFirst("rtmps://".count).prefix(while: { $0 != "/" }).lowercased()
                == host + (url.port.map { ":\($0)" } ?? ""),
            policy.permitsTransport(host: host, port: url.port ?? 443, udp: false)
        else { return nil }
        let path = url.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: false)
        guard path.count >= 3, path[0].isEmpty,
            path.dropFirst().allSatisfy({
                !$0.isEmpty && $0 != "." && $0 != ".." && !$0.contains("%")
            })
        else { return nil }
        self.host = host
        port = url.port ?? 443
        app = path.dropFirst().dropLast().joined(separator: "/")
        stream = String(path[path.count - 1]) + (url.percentEncodedQuery.map { "?" + $0 } ?? "")
    }
}

/// One RTMP v3 publishing session over an already authenticated TLS transport.
/// No playback, redirects, RPC dispatch, or server-provided scripts. All inbound
/// control, AMF and incomplete chunk state is bounded independently of video.
final class MiniProgramRTMP {
    enum Failure: Error { case protocolError, rejected, unavailable }
    enum Phase { case handshake, echo, connect, create, publish, live }
    private(set) var phase = Phase.handshake
    private let target: MiniProgramPublishTarget
    private var nonce: [UInt8] = []
    private var bytes = [UInt8]()
    private var streams = [Int: Chunk]()
    private var inboundChunk = 128
    private var streamID: UInt32 = 0
    private var received: UInt64 = 0, acknowledged: UInt64 = 0
    private var window: UInt64 = 0
    private static let limit = 256 * 1024

    init(_ target: MiniProgramPublishTarget) { self.target = target }

    func hello() -> Data {
        nonce = (0..<1528).map { _ in UInt8.random(in: .min ... .max) }
        return Data([3] + Array(repeating: 0, count: 8) + nonce)
    }

    private static func big<T: FixedWidthInteger>(_ value: T) -> Data {
        withUnsafeBytes(of: value.bigEndian) { Data($0) }
    }

    enum Value {
        case number(Double)
        case boolean(Bool)
        case string(String)
        case object([String: Value])
        case null

        fileprivate var amf: Data {
            func stringBytes(_ value: String) -> Data {
                let text = Data(value.utf8.prefix(65535))
                return big(UInt16(text.count)) + text
            }
            switch self {
            case .null: return Data([5])
            case .number(let n): return Data([0]) + big(n.bitPattern)
            case .boolean(let b): return Data([1, b ? 1 : 0])
            case .string(let s): return Data([2]) + stringBytes(s)
            case .object(let fields):
                var out = Data([3])
                for key in fields.keys.sorted() {
                    out.append(stringBytes(key))
                    if let v = fields[key] { out.append(v.amf) }
                }
                return out + Data([0, 0, 9])
            }
        }
    }

    private struct Decoder {
        var body: ArraySlice<UInt8>
        var budget = 1024
        mutating func take(_ n: Int) throws -> ArraySlice<UInt8> {
            guard n <= body.count else { throw Failure.protocolError }
            defer { body = body.dropFirst(n) }
            return body.prefix(n)
        }
        mutating func number(_ n: Int) throws -> UInt64 {
            try take(n).reduce(0) { ($0 << 8) | UInt64($1) }
        }
        mutating func string(_ n: Int = 2) throws -> String {
            let length = Int(try number(n))
            guard let value = String(bytes: try take(length), encoding: .utf8) else { throw Failure.protocolError }
            return value
        }
        mutating func next(_ depth: Int = 0) throws -> Value {
            guard depth <= 8, budget > 0 else { throw Failure.protocolError }
            budget -= 1
            let tag = try number(1)
            switch tag {
            case 0: return .number(Double(bitPattern: try number(8)))
            case 1: return .boolean(try number(1) != 0)
            case 2, 12: return .string(try string(tag == 2 ? 2 : 4))
            case 5, 6: return .null
            case 3, 8:
                if tag == 8 { _ = try take(4) }
                var fields = [String: Value]()
                while true {
                    let key = try string()
                    if key.isEmpty && body.first == 9 {
                        _ = try take(1)
                        return .object(fields)
                    }
                    guard fields[key] == nil else { throw Failure.protocolError }
                    fields[key] = try next(depth + 1)
                }
            case 10:
                let n = Int(try number(4))
                guard n <= budget else { throw Failure.protocolError }
                for _ in 0..<n { _ = try next(depth + 1) }
                return .null
            case 11:
                _ = try take(10)
                return .null
            default: throw Failure.protocolError
            }
        }
    }

    /// Type 0 first header (little-endian message stream id), then type 3
    /// continuations. Extended timestamps repeat on every continuation.
    static func packet(
        _ type: UInt8, channel: UInt8 = 2, id: UInt32 = 0, ms: UInt32 = 0,
        chunkSize: Int = 4096, body: Data
    ) -> Data {
        guard !body.isEmpty, body.count <= 0xffffff, chunkSize > 0, (2...63).contains(channel) else { return Data() }
        let extended = ms >= 0xffffff ? big(ms) : Data()
        var result = Data([channel])
        result.append(big(min(ms, 0xffffff)).suffix(3))
        result.append(big(UInt32(body.count)).suffix(3))
        result.append(type)
        result.append(big(id.byteSwapped))
        for offset in stride(from: 0, to: body.count, by: chunkSize) {
            if offset > 0 { result.append(0xc0 | channel) }
            result.append(extended)
            result.append(body.dropFirst(offset).prefix(chunkSize))
        }
        return result
    }

    static func command(
        _ name: String, _ transaction: Double, _ fields: [Value], id: UInt32 = 0,
        chunkSize: Int = 4096
    ) -> Data {
        let values: [Value] = [.string(name), .number(transaction)] + fields
        let data = values.reduce(into: Data()) { $0.append($1.amf) }
        return packet(20, channel: id == 0 ? 3 : 5, id: id, chunkSize: chunkSize, body: data)
    }

    func media(video: Bool, ms: UInt32, body: Data) throws -> Data {
        guard phase == .live, !body.isEmpty, body.count <= 2 * 1024 * 1024 else { throw Failure.unavailable }
        return Self.packet(video ? 9 : 8, channel: video ? 6 : 4, id: streamID, ms: ms, body: body)
    }

    private final class Chunk {
        var length = 0
        var type: UInt8 = 0
        var id: UInt32 = 0
        var extended = false
        var payload = [UInt8]()
    }

    func receive(_ data: Data) throws -> [Data] {
        guard !nonce.isEmpty, data.count <= Self.limit - bytes.count else { throw Failure.protocolError }
        bytes.append(contentsOf: data)
        var replies = [Data]()
        if phase == .handshake {
            guard bytes.count >= 1537 else { return [] }
            guard bytes[0] == 3 else { throw Failure.protocolError }
            var c2 = Data(bytes[1...1536])
            c2.replaceSubrange(4..<8, with: [0, 0, 0, 0])
            replies.append(c2)
            bytes.removeFirst(1537)
            phase = .echo
        }
        if phase == .echo {
            guard bytes.count >= 1536 else { return replies }
            guard bytes[8..<1536].elementsEqual(nonce) else { throw Failure.protocolError }
            bytes.removeFirst(1536)
            replies.append(Self.packet(1, body: Self.big(UInt32(4096))))
            replies.append(
                Self.command(
                    "connect", 1,
                    [
                        .object([
                            "app": .string(target.app), "tcUrl": .string(target.tcURL), "type": .string("nonprivate"),
                            "flashVer": .string("FMLE/3.0"), "fpad": .boolean(false), "capabilities": .number(15),
                            "audioCodecs": .number(1024), "videoCodecs": .number(128), "objectEncoding": .number(0),
                        ])
                    ]))
            phase = .connect
            received = UInt64(bytes.count)
        } else {
            received += UInt64(data.count)
        }

        var offset = 0
        while let next = try parseChunk(offset, &replies) { offset = next }
        if offset > 0 { bytes.removeFirst(offset) }
        if window > 0, received - acknowledged >= window {
            replies.append(Self.packet(3, body: Self.big(UInt32(truncatingIfNeeded: received))))
            acknowledged = received
        }
        return replies
    }

    private func parseChunk(_ offset: Int, _ replies: inout [Data]) throws -> Int? {
        guard offset < bytes.count else { return nil }
        let fmt = Int(bytes[offset] >> 6)
        var channel = Int(bytes[offset] & 63)
        var start = offset + 1
        if channel < 2 {
            guard start + channel < bytes.count else { return nil }
            let high = channel == 1 ? Int(bytes[start + 1]) << 8 : 0
            start += channel
            channel = 64 + high + Int(bytes[offset + 1])
            start += 1
        }
        let header = [11, 7, 3, 0][fmt]
        guard start + header <= bytes.count else { return nil }
        let known = streams[channel]
        guard known != nil || (fmt == 0 && streams.count < 32) else { throw Failure.protocolError }
        let chunk = known ?? Chunk()
        guard fmt == 3 || chunk.payload.isEmpty else { throw Failure.protocolError }
        func u24(_ pos: Int) -> Int {
            Int(bytes[pos]) << 16 | Int(bytes[pos + 1]) << 8 | Int(bytes[pos + 2])
        }
        let extended = fmt == 3 ? chunk.extended : u24(start) == 0xffffff
        let length = fmt <= 1 ? u24(start + 3) : chunk.length
        let body = start + header + (extended ? 4 : 0)
        guard length > 0, length <= 65536, chunk.payload.count < length else { throw Failure.protocolError }
        let end = body + min(inboundChunk, length - chunk.payload.count)
        guard end <= bytes.count else { return nil }
        if fmt == 0 { chunk.id = bytes[start + 7..<start + 11].reversed().reduce(0) { $0 << 8 | UInt32($1) } }
        if fmt <= 1 { chunk.type = bytes[start + 6] }
        chunk.extended = extended
        chunk.length = length
        chunk.payload.append(contentsOf: bytes[body..<end])
        streams[channel] = chunk
        if chunk.payload.count == length {
            try handle(chunk, &replies)
            chunk.payload.removeAll(keepingCapacity: true)
        }
        return end
    }

    private func handle(_ chunk: Chunk, _ replies: inout [Data]) throws {
        let body = chunk.payload
        func u32() throws -> UInt32 {
            guard body.count == 4 || (chunk.type == 6 && body.count == 5) else { throw Failure.protocolError }
            return body.prefix(4).reduce(0) { ($0 << 8) | UInt32($1) }
        }
        switch chunk.type {
        case 1:
            let size = Int(try u32())
            guard (1...16 * 1024 * 1024).contains(size) else { throw Failure.protocolError }
            inboundChunk = size
        case 2:
            streams[Int(try u32())]?.payload.removeAll()
        case 3: _ = try u32()
        case 4:
            if body.starts(with: [0, 6]) {
                guard body.count == 6 else { throw Failure.protocolError }
                replies.append(Self.packet(4, body: Data([0, 7]) + Data(body.suffix(4))))
            }
        case 5: window = UInt64(try u32())
        case 6:
            replies.append(Self.packet(5, body: Self.big(try u32())))
        case 17, 20:
            guard chunk.type == 20 || body.first == 0 else { throw Failure.protocolError }
            var d = Decoder(body: body.dropFirst(chunk.type == 17 ? 1 : 0))
            guard case .string(let command) = try d.next() else { throw Failure.protocolError }
            if command == "_error" || command == "close" { throw Failure.rejected }
            guard command == "_result" || command == "onStatus" else { return }
            guard case .number(let tx) = try d.next() else { throw Failure.protocolError }
            _ = try d.next()
            let info = try d.next()
            if command == "_result", tx == 1, phase == .connect, chunk.id == 0 {
                guard case .object(let fields) = info, case .string("NetConnection.Connect.Success") = fields["code"]
                else { throw Failure.rejected }
                replies.append(Self.command("createStream", 2, [.null]))
                phase = .create
            } else if command == "_result", tx == 2, phase == .create, chunk.id == 0 {
                guard case .number(let number) = info, let id = UInt32(exactly: number), id > 0
                else { throw Failure.protocolError }
                streamID = id
                replies.append(Self.command("publish", 0, [.null, .string(target.stream), .string("live")], id: id))
                phase = .publish
            } else if command == "onStatus" {
                guard case .object(let fields) = info, case .string(let code) = fields["code"] else {
                    throw Failure.protocolError
                }
                if case .string("error") = fields["level"] { throw Failure.rejected }
                if code == "NetStream.Publish.Start" {
                    guard phase == .publish, chunk.id == streamID else { throw Failure.protocolError }
                    phase = .live
                } else if code.hasPrefix("NetStream.Publish.") || code.hasPrefix("NetStream.Unpublish.")
                    || code.hasPrefix("NetConnection.Connect.") || code == "NetStream.Failed"
                {
                    throw Failure.rejected
                }
            }
        default: break
        }
    }
}
