import Foundation

/// Pull-based HLS. Each playlist, map, segment and redirect passes the
/// mini program's download policy before bytes enter the page. No player
/// receives a network URL or an unverified key, track or transport endpoint.
@MainActor
final class MiniProgramHLS {
    typealias Fetch = @Sendable (URL) async throws -> (Data, URL)
    typealias Transport = @Sendable (URL, Range<Int>?) async throws -> (Data, URL)
    enum Failure: Error { case invalid, unsupported, origin, busy, expired }
    struct Resource: Sendable, Equatable {
        let url: URL
        var range: Range<Int>?
    }
    struct Part: Sendable {
        let segment: Resource
        let map: Resource?
        let duration: Double
        let start: Double
        let date: TimeInterval?
        let reset: Bool
    }
    struct Media: Sendable {
        let parts: [Part]
        let start: Int
        let ended: Bool
        let reload: Double
        var segments: [URL] { parts.map { $0.segment.url } }
        var end: Int { start + parts.count }
    }
    struct Variant: Sendable {
        let manifest: URL
        let bandwidth: Int
        let width: Int
        let height: Int
        var info: [String: Int] { ["bitrate": bandwidth, "width": width, "height": height] }
    }
    enum Playlist: Sendable {
        case variants([Variant])
        case media(Media)
    }
    enum Chunk: Sendable {
        case segment(Data)
        case wait, end
    }

    /// A bundled/offline playlist may use siblings in its own package or
    /// wxfile folder, never another scheme, account, provider or parent folder.
    /// Network playlists and redirects keep the existing exact-origin rule.
    private enum Origin: Sendable {
        case network(MiniProgramNetworkPolicy)
        case local(URL)

        func allows(_ url: URL) -> Bool {
            switch self {
            case .network(let policy): return policy.allows(url, for: .download)
            case .local(let root):
                guard url.scheme == root.scheme, url.host == root.host, url.port == nil,
                    url.user == nil, url.password == nil, url.query == nil, url.fragment == nil,
                    url.absoluteString.utf8.count <= 4096, !url.absoluteString.contains("%"),
                    !url.path.contains("\\"), !url.path.hasSuffix("/"),
                    url.path.hasPrefix(root.path.hasSuffix("/") ? root.path : root.path + "/"),
                    !url.path.hasPrefix("/__")
                else { return false }
                return url.path.dropFirst().split(separator: "/", omittingEmptySubsequences: false)
                    .allSatisfy { !$0.isEmpty && $0 != "." && $0 != ".." }
            }
        }

        func accepts(_ url: URL, from source: URL) -> Bool {
            switch self {
            case .network(let policy): return policy.permitsRedirect(from: source, to: url, kind: .download)
            case .local: return allows(source) && allows(url)
            }
        }
    }

    private nonisolated static func attributes(_ line: String) throws -> [String: String] {
        guard let colon = line.firstIndex(of: ":") else { throw Failure.invalid }
        var rest = line[line.index(after: colon)...]
        var result = [String: String]()
        while !rest.isEmpty {
            guard let eq = rest.firstIndex(of: "="), result.count < 64 else { throw Failure.invalid }
            let name = String(rest[..<eq]).trimmingCharacters(in: .whitespaces)
            guard !name.isEmpty, result[name] == nil,
                name.utf8.allSatisfy({ (65...90).contains($0) || (48...57).contains($0) || $0 == 45 })
            else { throw Failure.invalid }
            rest = rest[rest.index(after: eq)...]
            if rest.first == "\"" {
                rest = rest.dropFirst()
                guard let quote = rest.firstIndex(of: "\"") else { throw Failure.invalid }
                result[name] = String(rest[..<quote])
                rest = rest[rest.index(after: quote)...]
            } else {
                let value = rest.prefix(while: { $0 != "," })
                guard !value.isEmpty else { throw Failure.invalid }
                result[name] = String(value)
                rest = rest.dropFirst(value.count)
            }
            if !rest.isEmpty {
                guard rest.first == ",", rest.count > 1 else { throw Failure.invalid }
                rest = rest.dropFirst()
            }
        }
        return result
    }

    private nonisolated static func interval(_ raw: String, previous: Resource?, url: URL, limit: Int) throws -> Range<
        Int
    > {
        let fields = raw.split(separator: "@", omittingEmptySubsequences: false)
        guard (1...2).contains(fields.count), let length = Int(fields[0]), (8...limit).contains(length) else {
            throw Failure.invalid
        }
        let start = fields.count == 2 ? Int(fields[1]) : (previous?.url == url ? previous?.range?.upperBound : nil)
        guard let start, (0...Int.max - length).contains(start) else { throw Failure.invalid }
        return start..<(start + length)
    }

    nonisolated static func parse(_ data: Data, url: URL, policy: MiniProgramNetworkPolicy) throws -> Playlist {
        try parse(data, url: url, origin: .network(policy))
    }

    private nonisolated static func parse(_ data: Data, url: URL, origin: Origin) throws -> Playlist {
        guard origin.allows(url), data.count <= 512 * 1024,
            let text = String(data: data, encoding: .utf8), !text.utf8.contains(0)
        else { throw Failure.invalid }
        let lines = text.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter {
            !$0.isEmpty
        }
        guard lines.first == "#EXTM3U", lines.count <= 8192 else { throw Failure.invalid }
        func child(_ raw: String) throws -> URL {
            guard !raw.isEmpty, raw.utf8.count <= 8192, !raw.contains("\\"), !raw.contains("{$"),
                let target = URL(string: raw, relativeTo: url)?.absoluteURL, target.fragment == nil,
                origin.accepts(target, from: url)
            else { throw Failure.origin }
            return target
        }

        var variants = [Variant]()
        var parts = [Part]()
        var variant: [String: String]?
        var map: Resource?
        var pendingRange: String?
        var length: Double?
        var date: Date?
        var master = false
        var ended = false
        var reset = false
        var numbered = false
        var sequence = 0
        var target = 6.0
        var elapsed = 0.0
        for line in lines.dropFirst() {
            guard line.utf8.count <= 16384 else { throw Failure.invalid }
            if line.hasPrefix("#EXT-X-STREAM-INF:") {
                guard map == nil, parts.isEmpty, length == nil, variant == nil, !ended else { throw Failure.invalid }
                master = true
                variant = try attributes(line)
            } else if line.hasPrefix("#EXT-X-MAP:") {
                guard !master, length == nil, !ended else { throw Failure.invalid }
                let attrs = try attributes(line)
                guard let path = attrs["URI"] else { throw Failure.invalid }
                let target = try child(path)
                let bytes = try attrs["BYTERANGE"].map {
                    try interval($0, previous: map, url: target, limit: 2 * 1024 * 1024)
                }
                let file = Resource(url: target, range: bytes)
                if let map, map != file { reset = true }
                map = file
            } else if line.hasPrefix("#EXT-X-MEDIA-SEQUENCE:") {
                guard !master, !numbered, parts.isEmpty,
                    let value = Int(line.dropFirst("#EXT-X-MEDIA-SEQUENCE:".count)),
                    value >= 0, value <= Int.max - 10000
                else { throw Failure.invalid }
                sequence = value
                numbered = true
            } else if line.hasPrefix("#EXT-X-TARGETDURATION:") {
                guard let value = Double(line.dropFirst("#EXT-X-TARGETDURATION:".count)), (0.1...120).contains(value)
                else { throw Failure.invalid }
                target = value
            } else if line.hasPrefix("#EXTINF:") {
                guard !master, !ended, length == nil, let n = line.dropFirst(8).split(separator: ",").first,
                    let value = Double(n), (0.001...120).contains(value)
                else { throw Failure.invalid }
                length = value
            } else if line.hasPrefix("#EXT-X-BYTERANGE:") {
                guard !master, !ended, pendingRange == nil, length != nil else { throw Failure.invalid }
                pendingRange = String(line.dropFirst("#EXT-X-BYTERANGE:".count))
            } else if line == "#EXT-X-DISCONTINUITY" {
                guard !master, !ended, length == nil else { throw Failure.invalid }
                reset = true
                date = nil
            } else if line.hasPrefix("#EXT-X-PROGRAM-DATE-TIME:") {
                let raw = String(line.dropFirst("#EXT-X-PROGRAM-DATE-TIME:".count))
                let format = ISO8601DateFormatter()
                format.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
                guard let parsed = format.date(from: raw) ?? ISO8601DateFormatter().date(from: raw) else {
                    throw Failure.invalid
                }
                date = parsed
            } else if line == "#EXT-X-ENDLIST" {
                guard !master, length == nil else { throw Failure.invalid }
                ended = true
            } else if line.hasPrefix("#EXT-X-KEY:") {
                guard try attributes(line) == ["METHOD": "NONE"] else { throw Failure.unsupported }
            } else if line.hasPrefix("#EXT-X-MEDIA:") {
                // In-band captions do not introduce an external media URL.
                let fields = try attributes(line)
                guard fields["TYPE"]=="CLOSED-CAPTIONS", fields["URI"]==nil,
                      parts.isEmpty, length==nil else {throw Failure.unsupported}
            } else if [
                "#EXT-X-SESSION-KEY:", "#EXT-X-PART:", "#EXT-X-GAP",
                "#EXT-X-I-FRAMES-ONLY", "#EXT-X-PRELOAD-HINT:", "#EXT-X-SKIP:",
            ].contains(where: line.hasPrefix) {
                throw Failure.unsupported
            } else if !line.hasPrefix("#") {
                let file = try child(line)
                if let attrs = variant {
                    variant = nil
                    guard let raw = attrs["BANDWIDTH"], let rate = Int(raw), (1...1_000_000_000).contains(rate),
                        variants.count < 32
                    else { throw Failure.invalid }
                    if attrs["AUDIO"] != nil || attrs["VIDEO"] != nil { continue }
                    if let codecs = attrs["CODECS"]?.lowercased(), !codecs.contains("avc1") && !codecs.contains("avc3") { continue }
                    let resolution = attrs["RESOLUTION"]?.split(separator: "x").compactMap { Int($0) } ?? []
                    if !resolution.isEmpty
                        && (resolution.count != 2 || !resolution.allSatisfy({ (1...8192).contains($0) }))
                    {
                        continue
                    }
                    variants.append(
                        .init(
                            manifest: file, bandwidth: rate, width: resolution.first ?? 0, height: resolution.last ?? 0)
                    )
                } else if let seconds = length, !ended, parts.count < 2048 {
                    let bytes = try pendingRange.map {
                        try interval($0, previous: parts.last?.segment, url: file, limit: 12 * 1024 * 1024)
                    }
                    parts.append(
                        Part(
                            segment: Resource(url: file, range: bytes), map: map, duration: seconds, start: elapsed,
                            date: date?.timeIntervalSince1970, reset: reset))
                    elapsed += seconds
                    date = date?.addingTimeInterval(seconds)
                    pendingRange = nil
                    length = nil
                    reset = false
                } else {
                    throw Failure.invalid
                }
            }
        }
        guard variant == nil, length == nil, pendingRange == nil else { throw Failure.invalid }
        if master {
            guard !variants.isEmpty else { throw Failure.unsupported }
            return .variants(variants.sorted { $0.bandwidth < $1.bandwidth })
        }
        guard !parts.isEmpty else { throw Failure.invalid }
        return .media(Media(parts: parts, start: sequence, ended: ended, reload: max(1, min(10, target / 2))))
    }
    /// Walk ISO BMFF boundaries. Looking for strings such as "moof" or
    /// "avcC" inside arbitrary payload bytes is not a valid segment check.
    private struct Box {
        let type: String
        let payload: Range<Int>
        func contents(_ data: Data, skip: Int = 0) throws -> [Box] {
            guard skip <= payload.count else { throw Failure.invalid }
            return try Self.read(data, range: (payload.lowerBound + skip)..<payload.upperBound)
        }
        static func read(_ data: Data, range: Range<Int>? = nil) throws -> [Box] {
            let limit = range?.upperBound ?? data.endIndex
            var offset = range?.lowerBound ?? data.startIndex
            var result = [Box]()
            while offset < limit {
                guard limit - offset >= 8, result.count < 512 else { throw Failure.invalid }
                let kind = String(decoding: data[offset + 4..<offset + 8], as: UTF8.self)
                var size = data[offset..<offset + 4].reduce(0) { ($0 << 8) | Int($1) }
                var header = 8
                if size == 1 {
                    guard limit - offset >= 16,
                        let length = Int(
                            exactly: data[offset + 8..<offset + 16].reduce(UInt64(0)) { ($0 << 8) | UInt64($1) })
                    else { throw Failure.invalid }
                    size = length
                    header = 16
                } else if size == 0 {
                    size = limit - offset
                }
                guard size >= header, size <= limit - offset else { throw Failure.invalid }
                if ["pssh", "senc", "encv", "enca", "sinf"].contains(kind) { throw Failure.unsupported }
                result.append(Box(type: kind, payload: offset + header..<offset + size))
                offset += size
            }
            return result
        }
    }

    nonisolated static func mime(for data: Data) throws -> String {
        guard data.count <= 2 * 1024 * 1024 else { throw Failure.invalid }
        let top = try Box.read(data)
        guard top.first?.type == "ftyp", let moov = top.first(where: { $0.type == "moov" }),
            !top.contains(where: { $0.type == "mdat" || $0.type == "moof" })
        else { throw Failure.unsupported }
        let movie = try moov.contents(data)
        guard movie.contains(where: { $0.type == "mvex" }) else { throw Failure.unsupported }
        var codec: String?
        var audio = false
        let tracks = movie.filter { $0.type == "trak" }
        guard (1...2).contains(tracks.count) else { throw Failure.unsupported }
        for track in tracks {
            var current = track
            for item in ["mdia", "minf", "stbl", "stsd"] {
                guard let box = try current.contents(data).first(where: { $0.type == item }) else {
                    throw Failure.invalid
                }
                current = box
            }
            let entries = try current.contents(data, skip: 8)
            guard entries.count == 1, let entry = entries.first,
                data[current.payload.lowerBound + 4..<current.payload.lowerBound + 8].elementsEqual([0, 0, 0, 1])
            else { throw Failure.unsupported }
            switch entry.type {
            case "avc1", "avc3":
                guard codec == nil, let avc = try entry.contents(data, skip: 78).first(where: { $0.type == "avcC" }),
                    avc.payload.count >= 7, data[avc.payload.lowerBound] == 1
                else { throw Failure.unsupported }
                let profile = data[avc.payload].dropFirst().prefix(3).map { String(format: "%02X", $0) }.joined()
                codec = "\(entry.type).\(profile)"
            case "mp4a":
                guard !audio, entry.payload.count >= 28 else { throw Failure.unsupported }
                audio = true
            default: throw Failure.unsupported
            }
        }
        guard let codec else { throw Failure.unsupported }
        return "video/mp4; codecs=\"" + codec + (audio ? ",mp4a.40.2" : "") + "\""
    }

    nonisolated static func validateFragment(_ data: Data) throws {
        guard data.count <= 14 * 1024 * 1024 else { throw Failure.invalid }
        var expectingData = false
        var completed = false
        for box in try Box.read(data) {
            switch box.type {
            case "moof":
                guard !expectingData else { throw Failure.invalid }
                let children = try box.contents(data)
                let tracks = children.filter { $0.type == "traf" }
                guard children.contains(where: { $0.type == "mfhd" }), (1...2).contains(tracks.count) else {
                    throw Failure.invalid
                }
                for track in tracks {
                    let entries = try track.contents(data)
                    guard
                        ["tfhd", "tfdt", "trun"].allSatisfy({ name in
                            entries.contains(where: { $0.type == name && $0.payload.count >= 8 })
                        })
                    else { throw Failure.invalid }
                }
                expectingData = true
            case "mdat":
                guard expectingData, !box.payload.isEmpty else { throw Failure.invalid }
                expectingData = false
                completed = true
            case "ftyp", "moov": throw Failure.invalid
            default: break
            }
        }
        guard completed, !expectingData else { throw Failure.invalid }
    }

    private struct Ready {
        let body: Data
        let header: Data
        let mime: String
        let restart: Bool
        let rate: Int?
    }

    private let transport: Transport
    private let origin: Origin
    let variants: [Variant]
    private(set) var selected: Variant?
    private var playlist: URL
    private var plan: Media
    private var cursor: Int
    private var busy = false
    private var refresh: ContinuousClock.Instant
    private var header = Data()
    private var currentMap: Resource?
    private var prepared: Ready?
    private var elapsed = 0.0
    private var sequence = 1
    private var averageRate: Double?
    private var lastSwitch = 0
    private var automatic = true
    let token = UUID().uuidString
    private(set) var mime = ""
    private(set) var restart = false
    private var first = Data()
    var duration: Double? {
        guard plan.ended, let last = plan.parts.last else { return nil }
        return last.start + last.duration
    }
    private(set) var startOffset: Double = 0
    private(set) var initialTime: Double = 0

    /// Stage a VOD seek on a separate cursor. The active decoder, playback
    /// position, variant choice and outstanding reads remain untouched until
    /// the page accepts the first frame of the new source.
    func positioned(at time: Double, bitrate: Int? = nil) async throws -> MiniProgramHLS {
        guard let duration, time.isFinite, time >= 0, time <= duration else { throw Failure.invalid }
        var media = plan
        var location = playlist
        var rendition = selected
        if let bitrate, bitrate != 0 {
            guard let choice = variants.first(where: { $0.bandwidth == bitrate }) else { throw Failure.invalid }
            if choice.manifest != selected?.manifest {
                (media, location) = try await playlistAt(choice.manifest)
                guard media.ended, let last = media.parts.last, abs(last.start + last.duration - duration) <= 0.15
                else {
                    throw Failure.unsupported
                }
                rendition = choice
            }
        }
        guard let index = media.parts.lastIndex(where: { $0.start <= time }) else { throw Failure.invalid }
        let copy = MiniProgramHLS(
            plan: media, url: location, origin: origin, variants: variants,
            selected: rendition, transport: transport)
        copy.cursor = media.start + index
        copy.sequence = index + 1
        copy.lastSwitch = copy.sequence
        copy.elapsed = media.parts[index].start
        copy.startOffset = copy.elapsed
        copy.initialTime = time
        copy.averageRate = averageRate
        copy.automatic = bitrate.map { $0 == 0 } ?? automatic
        guard case .segment(let data) = try await copy.next(), !Task.isCancelled,
            copy.mime.contains("mp4a") == mime.contains("mp4a")
        else { throw Failure.expired }
        copy.first = data
        return copy
    }

    private init(
        plan: Media, url: URL, origin: Origin, variants: [Variant], selected: Variant?, transport: @escaping Transport
    ) {
        self.transport = transport
        self.origin = origin
        playlist = url
        self.plan = plan
        self.variants = variants
        self.selected = selected
        cursor = plan.start + (plan.ended ? 0 : max(0, plan.parts.count - 3))
        refresh = .now.advanced(by: .seconds(plan.reload))
    }

    static func open(_ source: URL, policy: MiniProgramNetworkPolicy, fetch: @escaping Fetch) async throws
        -> MiniProgramHLS
    {
        try await open(
            source, policy: policy,
            transport: { url, range in
                let (bytes, final) = try await fetch(url)
                guard let range else { return (bytes, final) }
                guard range.upperBound <= bytes.count else { throw Failure.invalid }
                return (Data(bytes.dropFirst(range.lowerBound).prefix(range.count)), final)
            })
    }

    static func open(
        _ source: URL, policy: MiniProgramNetworkPolicy, preferredRate: Int? = nil,
        transport: @escaping Transport
    ) async throws -> MiniProgramHLS {
        try await open(source, origin: .network(policy), preferredRate: preferredRate, transport: transport)
    }

    static func openLocal(
        _ path: String, preferredRate: Int? = nil,
        load: @escaping @Sendable (String) async -> Data?
    ) async throws -> MiniProgramHLS {
        guard path.utf8.count <= 4096, !path.isEmpty, !path.contains("\\"), !path.hasPrefix("//"),
            !path.contains("%"), !path.split(separator: "/").contains("..")
        else { throw Failure.origin }
        let raw: String
        if path.hasPrefix("wxfile://usr/") || path.hasPrefix("wxfile://temp/") || path.hasPrefix("wxfile://store/") {
            raw = path
        } else {
            guard !path.contains(":") else { throw Failure.origin }
            raw = "wxapp://bundle/" + (path.hasPrefix("/") ? String(path.dropFirst()) : path)
        }
        guard let source = URL(string: raw, encodingInvalidCharacters: false),
            source.pathExtension.lowercased() == "m3u8"
        else { throw Failure.invalid }
        let origin = Origin.local(source.deletingLastPathComponent())
        return try await open(
            source, origin: origin, preferredRate: preferredRate,
            transport: { url, range in
                guard origin.allows(url) else { throw Failure.origin }
                try Task.checkCancellation()
                let file = url.scheme == "wxfile" ? url.absoluteString : url.path
                guard let bytes = await load(file), bytes.count <= 32 * 1024 * 1024 else { throw Failure.invalid }
                if let range {
                    guard range.upperBound <= bytes.count else { throw Failure.invalid }
                    return (Data(bytes.dropFirst(range.lowerBound).prefix(range.count)), url)
                }
                return (bytes, url)
            })
    }

    private static func open(
        _ source: URL, origin: Origin, preferredRate: Int?,
        transport: @escaping Transport
    ) async throws -> MiniProgramHLS {
        guard origin.allows(source) else { throw Failure.origin }
        if let preferredRate, !(0...1_000_000_000).contains(preferredRate) { throw Failure.invalid }
        var url = source
        var variants = [Variant]()
        var choice: Variant?
        for depth in 0..<2 {
            try Task.checkCancellation()
            let (data, final) = try await transport(url, nil)
            guard origin.accepts(final, from: url) else { throw Failure.origin }
            switch try parse(data, url: final, origin: origin) {
            case .variants(let streams):
                guard depth == 0,
                    let next = streams.last(where: { $0.bandwidth <= (preferredRate ?? 0) }) ?? streams.first,
                    next.manifest != final
                else { throw Failure.invalid }
                choice = next
                variants = streams
                url = next.manifest
            case .media(let plan):
                let stream = MiniProgramHLS(
                    plan: plan, url: final, origin: origin, variants: variants, selected: choice, transport: transport)
                stream.automatic = preferredRate == nil || preferredRate == 0
                guard case .segment(let chunk) = try await stream.next() else { throw Failure.invalid }
                stream.first = chunk
                return stream
            }
        }
        throw Failure.invalid
    }

    func takeInitial() -> Data {
        defer { first = Data() }
        return first
    }

    private func read(_ asset: Resource, limit: Int) async throws -> Data {
        try Task.checkCancellation()
        guard origin.allows(asset.url) else { throw Failure.origin }
        let (data, final) = try await transport(asset.url, asset.range)
        guard origin.accepts(final, from: asset.url) else { throw Failure.origin }
        guard !data.isEmpty, data.count <= limit, asset.range == nil || asset.range?.count == data.count else {
            throw Failure.invalid
        }
        return data
    }

    private func prepare(_ part: Part, force: Bool) async throws -> Ready {
        var initialization = header
        if let map = part.map, force || part.reset || currentMap != map || header.isEmpty {
            initialization = try await read(map, limit: 2 * 1024 * 1024)
        }
        let start = ContinuousClock.now
        var data = try await read(part.segment, limit: 12 * 1024 * 1024)
        let timing = start.duration(to: .now).components
        let seconds = Double(timing.seconds) + Double(timing.attoseconds) / 1e18
        let rate = seconds >= 0.005 ? Int(min(1_000_000_000, Double(data.count) * 8 / seconds)) : nil
        if part.map == nil {
            let payload = data
            let position = elapsed
            let serial = sequence
            let parsed = try await Task.detached(priority: .userInitiated) {
                try MiniProgramTransportStream.convert(
                    payload, duration: part.duration, sequence: serial, position: position)
            }.value
            initialization = parsed.header
            data = parsed.body
        }
        let type = try Self.mime(for: initialization)
        try Self.validateFragment(data)
        try Task.checkCancellation()
        let reset = force || part.reset || initialization != header
        return Ready(
            body: reset ? initialization + data : data, header: initialization, mime: type,
            restart: reset && !header.isEmpty, rate: rate)
    }

    private func playlistAt(_ url: URL) async throws -> (Media, URL) {
        guard origin.allows(url) else { throw Failure.origin }
        let (data, final) = try await transport(url, nil)
        guard origin.accepts(final, from: url),
            case .media(let media) = try Self.parse(data, url: final, origin: origin)
        else { throw Failure.expired }
        return (media, final)
    }

    // Never align live renditions by sequence number alone. For VOD align by
    // playback position, and for a live stream require a matching absolute time.
    // Stage and check the new source before replacing the working stream.
    private func switchTo(_ variant: Variant) async throws {
        guard selected?.manifest != variant.manifest else { return }
        guard cursor >= plan.start, cursor < plan.end else { throw Failure.expired }
        let next = plan.parts[cursor - plan.start]
        let (other, url) = try await playlistAt(variant.manifest)
        guard plan.ended == other.ended,
            let index = other.parts.firstIndex(where: { part in
                if plan.ended { return abs(part.start - next.start) < 0.05 }
                guard let a = part.date, let b = next.date else { return false }
                return abs(a - b) < 0.05
            })
        else { throw Failure.unsupported }
        let staged = try await prepare(other.parts[index], force: true)
        guard staged.mime.contains("mp4a") == mime.contains("mp4a") else { throw Failure.unsupported }
        try Task.checkCancellation()
        prepared = staged
        cursor = other.start + index
        selected = variant
        playlist = url
        plan = other
        lastSwitch = sequence
        refresh = .now.advanced(by: .seconds(plan.reload))
    }

    func select(bitrate: Int) async throws {
        guard !busy else { throw Failure.busy }
        guard bitrate >= 0, !variants.isEmpty else { throw Failure.invalid }
        if bitrate == 0 {
            automatic = true
            return
        }
        guard let target = variants.first(where: { $0.bandwidth == bitrate }) else { throw Failure.invalid }
        busy = true
        defer { busy = false }
        try await switchTo(target)
        automatic = false
    }

    func next() async throws -> Chunk {
        if busy { return .wait }
        busy = true
        defer { busy = false }
        try Task.checkCancellation()
        var gap = false
        if cursor >= plan.end {
            if plan.ended { return .end }
            if ContinuousClock.now < refresh { return .wait }
            let (newer, url) = try await playlistAt(playlist)
            guard newer.start >= plan.start, newer.end >= plan.end else { throw Failure.expired }
            if newer.start > cursor {
                cursor = max(newer.start, newer.end - 3)
                gap = true
            }
            plan = newer
            playlist = url
            refresh = .now.advanced(by: .seconds(plan.reload))
            if cursor >= newer.end { return plan.ended ? .end : .wait }
        }
        if prepared == nil, automatic, variants.count > 1, let rate = averageRate, sequence - lastSwitch >= 3,
            let pick = variants.last(where: { Double($0.bandwidth) < rate * 0.72 }) ?? variants.first,
            pick.manifest != selected?.manifest
        {
            do { try await switchTo(pick) } catch is CancellationError { throw CancellationError() } catch {
                lastSwitch = sequence
            }  // Continue with the validated current rendition.
        }
        let part = plan.parts[cursor - plan.start]
        let ready: Ready
        if let prepared {
            ready = prepared
            self.prepared = nil
        } else {
            ready = try await prepare(part, force: gap)
        }
        header = ready.header
        currentMap = part.map
        restart = ready.restart
        mime = ready.mime
        if let rate = ready.rate {
            averageRate = averageRate.map { $0 * 0.65 + Double(rate) * 0.35 } ?? Double(rate)
        }
        cursor += 1
        sequence += 1
        elapsed += part.duration
        return .segment(ready.body)
    }
}
