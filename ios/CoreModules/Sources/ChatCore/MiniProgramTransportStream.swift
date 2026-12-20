import CoreMedia
import Foundation

/// Single-program, clear MPEG-TS (188-byte packets, AVC and optional AAC-LC).
/// Repackage access units without decoding or generating media. Output is a
/// fragmented MP4 pair that can use the same bounded MSE pipe as native fMP4.
enum MiniProgramTransportStream {
    enum Failure: Error { case invalid, unsupported, continuity, timestamp, size }
    struct Fragment: Sendable {
        let header: Data
        let body: Data
    }
    private struct PES {
        let pts: Int
        let dts: Int
        let content: [UInt8]
    }
    private struct Sample {
        let data: Data
        let delta: Int
        let offset: Int
        let key: Bool
    }
    private struct Track {
        let timescale: Int
        let start: Int
        let samples: [Sample]
        let description: Data
        var byteCount: Int { samples.reduce(0) { $0 + $1.data.count } }
    }

    /// Timestamps are 33-bit unsigned counters at 90kHz.
    private static func delta(_ a: Int, _ b: Int) -> Int {
        ((a - b + 0x1_0000_0000) & 0x1_ffff_ffff) - 0x1_0000_0000
    }

    private static func pes(_ bytes: [UInt8]) throws -> PES {
        guard bytes.count >= 14, bytes.starts(with: [0, 0, 1]), bytes[6] & 0xc0 == 0x80,
            bytes[6] & 0x30 == 0
        else { throw Failure.invalid }
        let declared = Int(bytes[4]) * 256 + Int(bytes[5])
        let end = declared == 0 ? bytes.count : declared + 6
        let start = Int(bytes[8]) + 9
        guard start < end, end <= bytes.count else { throw Failure.invalid }
        let flags = bytes[7] >> 6
        func time(_ i: Int, _ indicator: UInt8) throws -> Int {
            guard i + 5 <= start, bytes[i] >> 4 == indicator,
                bytes[i] & 1 == 1, bytes[i + 2] & 1 == 1, bytes[i + 4] & 1 == 1
            else { throw Failure.timestamp }
            let high = Int(bytes[i] & 14) << 29
            let mid = (Int(bytes[i + 1]) << 22) | (Int(bytes[i + 2] >> 1) << 15)
            return high | mid | (Int(bytes[i + 3]) << 7) | Int(bytes[i + 4] >> 1)
        }
        guard flags == 2 || flags == 3 else { throw Failure.timestamp }
        let pts = try time(9, flags)
        let dts = flags == 3 ? try time(14, 1) : pts
        return PES(pts: pts, dts: dts, content: Array(bytes[start..<end]))
    }

    private struct Demux {
        var program: Int?
        var pmt: Int?
        var video: Int?
        var audio: Int?
        var continuity: [Int: Int] = [:]
        var sections: [Int: [UInt8]] = [:]
        var payload: [Int: [UInt8]] = [:]
        var pictures: [PES] = []
        var sound: [PES] = []

        mutating func finish(_ pid: Int) throws {
            guard let buf = payload.removeValue(forKey: pid), !buf.isEmpty else { return }
            guard pictures.count + sound.count < 8192 else { throw Failure.size }
            if pid == video { pictures.append(try pes(buf)) } else if pid == audio { sound.append(try pes(buf)) }
        }

        mutating func table(pid: Int, first: Bool, bytes: ArraySlice<UInt8>) throws {
            if first {
                guard let pointer = bytes.first, Int(pointer) + 1 < bytes.count else { throw Failure.invalid }
                sections[pid] = Array(bytes.dropFirst(1 + Int(pointer)))
            } else {
                guard sections[pid] != nil else { return }
                sections[pid]?.append(contentsOf: bytes)
            }
            guard let row = sections[pid], row.count >= 3 else { return }
            let total = 3 + ((Int(row[1]) & 15) << 8) + Int(row[2])
            guard (12...1024).contains(total), row[1] & 0x80 != 0 else { throw Failure.invalid }
            guard row.count >= total else { return }
            sections[pid] = nil
            guard row[5] & 1 == 1, row[6] == 0, row[7] == 0 else { throw Failure.unsupported }
            var crc = UInt32.max
            for byte in row.prefix(total) {
                crc ^= UInt32(byte) << 24
                for _ in 0..<8 { crc = (crc << 1) ^ (crc & 0x8000_0000 == 0 ? 0 : 0x04c1_1db7) }
            }
            guard crc == 0 else { throw Failure.invalid }
            let end = total - 4
            func field(_ i: Int, _ mask: Int = 0x1f) -> Int { (Int(row[i]) & mask) * 256 + Int(row[i + 1]) }
            if pid == 0 {
                guard row[0] == 0, (end - 8) % 4 == 0 else { throw Failure.invalid }
                for n in stride(from: 8, to: end, by: 4) {
                    let number = field(n, 0xff)
                    let stream = field(n + 2)
                    if number == 0 { continue }
                    guard (1...8190).contains(stream), program == nil || program == number && pmt == stream else {
                        throw Failure.unsupported
                    }
                    program = number
                    pmt = stream
                }
            } else {
                guard row[0] == 2, end >= 12, field(3, 0xff) == program else { throw Failure.invalid }
                var i = 12 + field(10, 15)
                while i < end {
                    guard i + 5 <= end else { throw Failure.invalid }
                    let stream = field(i + 1)
                    guard (1...8190).contains(stream), stream != pmt else { throw Failure.invalid }
                    switch row[i] {
                    case 0x1b:
                        guard video == nil || video == stream else { throw Failure.unsupported }
                        video = stream
                    case 0x0f:
                        guard audio == nil || audio == stream else { throw Failure.unsupported }
                        audio = stream
                    case 0x15, 0x06: break  // ID3 or private metadata: never forwarded
                    default: throw Failure.unsupported
                    }
                    i += 5 + field(i + 3, 15)
                }
                guard i == end, video != nil, video != audio else { throw Failure.invalid }
            }
        }

        mutating func consume(_ data: Data) throws {
            guard data.count > 0, data.count <= 12 * 1024 * 1024, data.count % 188 == 0 else { throw Failure.size }
            let bytes = [UInt8](data)
            for offset in stride(from: 0, to: bytes.count, by: 188) {
                let end = offset + 188
                guard bytes[offset] == 0x47, bytes[offset + 1] & 0x80 == 0 else { throw Failure.invalid }
                let pid = Int(bytes[offset + 1] & 31) * 256 + Int(bytes[offset + 2])
                if pid != 0 && pid != pmt && pid != video && pid != audio { continue }
                let first = bytes[offset + 1] & 0x40 != 0
                let control = bytes[offset + 3]
                guard control & 0xc0 == 0, control & 0x30 != 0 else { throw Failure.unsupported }
                var pos = offset + 4
                if control & 0x20 != 0 {
                    let n = Int(bytes[pos])
                    guard pos + 1 + n <= end else { throw Failure.invalid }
                    if n > 0, bytes[pos + 1] & 0x80 != 0 { continuity[pid] = nil }
                    pos += n + 1
                }
                guard control & 0x10 != 0, pos < end else { continue }
                let counter = Int(control & 15)
                if let previous = continuity[pid], (previous + 1) % 16 != counter { throw Failure.continuity }
                continuity[pid] = counter
                if pid == 0 || pid == pmt {
                    try table(pid: pid, first: first, bytes: bytes[pos..<end])
                } else {
                    if first {
                        try finish(pid)
                        payload[pid] = []
                    }
                    guard payload[pid] != nil else { throw Failure.invalid }
                    payload[pid]!.append(contentsOf: bytes[pos..<end])
                }
            }
            guard let video else { throw Failure.unsupported }
            try finish(video)
            if let audio { try finish(audio) }
            guard !pictures.isEmpty, audio == nil || !sound.isEmpty else { throw Failure.invalid }
        }
    }

    /// Split Annex B NAL units, without treating emulation-prevention bytes as start codes.
    private static func units(_ bytes: [UInt8]) throws -> [ArraySlice<UInt8>] {
        var items = [ArraySlice<UInt8>]()
        var previous: Int?
        var i = 0
        while i + 2 < bytes.count {
            if bytes[i] == 0, bytes[i + 1] == 0, bytes[i + 2] == 1 {
                if let previous {
                    var end = i
                    while end > previous && bytes[end - 1] == 0 { end -= 1 }
                    if end > previous { items.append(bytes[previous..<end]) }
                }
                guard items.count <= 1024 else { throw Failure.size }
                previous = i + 3
                i += 3
            } else {
                i += 1
            }
        }
        guard let previous, previous < bytes.count else { throw Failure.invalid }
        items.append(bytes[previous...])
        return items
    }

    private static func dimensions(sps: [UInt8], pps: [UInt8]) throws -> (Int, Int) {
        var result: CMFormatDescription?
        let status = sps.withUnsafeBufferPointer { a in
            pps.withUnsafeBufferPointer { b in
                let pointers = [a.baseAddress!, b.baseAddress!]
                let sizes = [a.count, b.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault, parameterSetCount: 2, parameterSetPointers: pointers,
                    parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &result)
            }
        }
        guard status == noErr, let result else { throw Failure.invalid }
        let size = CMVideoFormatDescriptionGetDimensions(result)
        guard (1...4096).contains(size.width), (1...4096).contains(size.height) else { throw Failure.size }
        return (Int(size.width), Int(size.height))
    }

    private static func pictureTrack(_ pictures: [PES], duration: Double, base: Int) throws -> (Track, Int, Int) {
        var sps = [UInt8]()
        var pps = [UInt8]()
        var samples = [Sample]()
        for (i, packet) in pictures.enumerated() {
            var content = Data()
            var key = false
            var slice = false
            for unit in try units(packet.content) {
                guard let byte = unit.first, byte & 0x80 == 0 else { throw Failure.invalid }
                let type = byte & 31
                switch type {
                case 7, 8:
                    guard unit.count <= 4096 else { throw Failure.size }
                    let previous = type == 7 ? sps : pps
                    guard previous.isEmpty || previous.elementsEqual(unit) else { throw Failure.unsupported }
                    if type == 7 { sps = Array(unit) } else { pps = Array(unit) }
                case 1, 5, 6:
                    slice = slice || type == 1 || type == 5
                    key = key || type == 5
                    content.append(u32(unit.count))
                    content.append(contentsOf: unit)
                case 9 where slice: throw Failure.unsupported  // more than one access unit per PES
                default: break
                }
            }
            guard slice, i > 0 || key, !content.isEmpty else { throw Failure.unsupported }
            let offset = delta(packet.pts, packet.dts)
            let elapsed = delta(packet.dts, pictures[0].dts)
            let length =
                i + 1 < pictures.count
                ? delta(pictures[i + 1].dts, packet.dts) : Int((duration * 90000).rounded()) - elapsed
            guard length > 0, length <= 120 * 90000, abs(offset) < 30 * 90000, elapsed >= 0 else {
                throw Failure.timestamp
            }
            samples.append(Sample(data: content, delta: length, offset: offset, key: key))
        }
        guard sps.count >= 4, pps.count >= 2 else { throw Failure.invalid }
        let (width, height) = try dimensions(sps: sps, pps: pps)
        var avc = Data([1, sps[1], sps[2], sps[3], 255, 225])
        avc.append(u16(sps.count))
        avc.append(contentsOf: sps)
        avc.append(1)
        avc.append(u16(pps.count))
        avc.append(contentsOf: pps)
        let sample = box(
            "avc1", zero(6), u16(1), zero(16), u16(width), u16(height), u32(0x480000), u32(0x480000),
            u32(0), u16(1), zero(32), u16(24), u16(65535), box("avcC", avc))
        return (Track(timescale: 90000, start: base, samples: samples, description: sample), width, height)
    }

    private static func soundTrack(_ sound: [PES], base: Double) throws -> Track {
        let rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
        var samples = [Sample]()
        var index = 0
        var channels = 0
        for packet in sound {
            let bytes = packet.content
            var pos = 0
            while pos < bytes.count {
                guard pos + 7 <= bytes.count, bytes[pos] == 0xff, bytes[pos + 1] & 0xf6 == 0xf0 else {
                    throw Failure.invalid
                }
                let header = bytes[pos + 1] & 1 == 0 ? 9 : 7
                let profile = (bytes[pos + 2] >> 6) + 1
                let rate = Int((bytes[pos + 2] >> 2) & 15)
                let count = Int(bytes[pos + 2] & 1) * 4 + Int(bytes[pos + 3] >> 6)
                let n = (Int(bytes[pos + 3] & 3) << 11) + (Int(bytes[pos + 4]) << 3) + Int(bytes[pos + 5] >> 5)
                guard (3..<rates.count).contains(rate), (1...2).contains(count), profile == 2,
                    bytes[pos + 6] & 3 == 0, n > header, pos + n <= bytes.count, samples.count < 8192,
                    samples.isEmpty || (index == rate && channels == count)
                else { throw Failure.unsupported }
                channels = count
                index = rate
                let data = Data(bytes[(pos + header)..<(pos + n)])
                samples.append(Sample(data: data, delta: 1024, offset: 0, key: true))
                pos += n
            }
        }
        guard !samples.isEmpty else { throw Failure.invalid }
        let rate = rates[index]
        let config = Data([0x05, 2, UInt8(0x10 | (index >> 1)), UInt8(((index & 1) << 7) | (channels << 3))])
        let decoder = Data([0x04, 17, 0x40, 0x15]) + zero(11) + config
        let es = Data([0x03, 25, 0, 2, 0]) + decoder + Data([0x06, 1, 2])
        let entry = box(
            "mp4a", zero(6), u16(1), zero(8), u16(channels), u16(16), zero(4), u32(rate << 16), box("esds", u32(0), es))
        return Track(timescale: rate, start: Int((base * Double(rate)).rounded()), samples: samples, description: entry)
    }

    private static func zero(_ n: Int) -> Data { Data(repeating: 0, count: n) }
    private static func u16(_ value: Int) -> Data {
        var v = UInt16(truncatingIfNeeded: value).bigEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }
    private static func u32(_ value: Int) -> Data {
        var v = UInt32(truncatingIfNeeded: value).bigEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }
    private static func u64(_ value: Int) -> Data {
        var v = UInt64(truncatingIfNeeded: value).bigEndian
        return withUnsafeBytes(of: &v) { Data($0) }
    }
    private static func box(_ type: String, _ fields: Data...) -> Data {
        let size = fields.reduce(8) { $0 + $1.count }
        var data = u32(size)
        data.reserveCapacity(size)
        data.append(contentsOf: type.utf8)
        for field in fields { data.append(field) }
        return data
    }
    private static var matrix: Data {
        [0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x4000_0000].reduce(into: Data()) { $0.append(u32($1)) }
    }
    private static func movie(_ tracks: [Track], _ width: Int, _ height: Int) -> Data {
        let ftyp = box("ftyp", Data("iso6".utf8), u32(1), Data("iso6mp41avc1".utf8))
        var moov = box(
            "mvhd", zero(12), u32(1000), u32(0), u32(65536), u16(256), zero(10), matrix, zero(24), u32(tracks.count + 1)
        )
        var extra = Data()
        for (i, t) in tracks.enumerated() {
            let video = i == 0
            let id = i + 1
            let tkhd = box(
                "tkhd", u32(7), zero(8), u32(id), zero(20), u16(video ? 0 : 256), u16(0), matrix,
                u32(video ? width << 16 : 0), u32(video ? height << 16 : 0))
            let mdhd = box("mdhd", zero(12), u32(t.timescale), u32(0), u16(0x55c4), u16(0))
            let hdlr = box("hdlr", zero(8), Data((video ? "vide" : "soun").utf8), zero(13))
            let header = video ? box("vmhd", u32(1), zero(8)) : box("smhd", zero(8))
            let dinf = box("dinf", box("dref", u32(0), u32(1), box("url ", u32(1))))
            let stbl = box(
                "stbl", box("stsd", u32(0), u32(1), t.description),
                box("stts", zero(8)), box("stsc", zero(8)), box("stsz", zero(12)), box("stco", zero(8)))
            let minf = box("minf", header, dinf, stbl)
            moov.append(box("trak", tkhd, box("mdia", mdhd, hdlr, minf)))
            extra.append(box("trex", u32(0), u32(id), u32(1), zero(12)))
        }
        moov.append(box("mvex", extra))
        return ftyp + box("moov", moov)
    }
    private static func fragment(_ tracks: [Track], _ sequence: Int) -> Data {
        func makeMoof(_ base: Int) -> Data {
            var offset = base
            var moof = box("mfhd", u32(0), u32(sequence))
            for (i, t) in tracks.enumerated() {
                var entries = Data()
                for sample in t.samples {
                    entries.append(u32(sample.delta))
                    entries.append(u32(sample.data.count))
                    entries.append(u32(sample.key ? 0x0200_0000 : 0x0101_0000))
                    entries.append(u32(sample.offset))
                }
                let tfhd = box("tfhd", u32(0x020000), u32(i + 1))
                let tfdt = box("tfdt", u32(0x0100_0000), u64(t.start))
                let trun = box("trun", u32(0x0100_0f01), u32(t.samples.count), u32(offset), entries)
                moof.append(box("traf", tfhd, tfdt, trun))
                offset += t.byteCount
            }
            return box("moof", moof)
        }
        let moof = makeMoof(makeMoof(0).count + 8)
        var mdat = Data()
        for track in tracks { for sample in track.samples { mdat.append(sample.data) } }
        return moof + box("mdat", mdat)
    }

    static func convert(_ bytes: Data, duration: Double, sequence: Int, position: Double) throws -> Fragment {
        guard (0.001...120).contains(duration), (0...31_536_000).contains(position), sequence >= 0 else {
            throw Failure.timestamp
        }
        var demux = Demux()
        try demux.consume(bytes)
        let shift = demux.sound.first.map { delta($0.pts, demux.pictures[0].dts) } ?? 0
        guard abs(shift) < 2 * 90000 else { throw Failure.timestamp }
        let videoStart = Int((position * 90000).rounded()) + max(0, -shift)
        let (video, w, h) = try pictureTrack(demux.pictures, duration: duration, base: videoStart)
        var tracks = [video]
        if !demux.sound.isEmpty {
            tracks.append(try soundTrack(demux.sound, base: position + Double(max(0, shift)) / 90000))
        }
        return Fragment(header: movie(tracks, w, h), body: fragment(tracks, sequence))
    }
}
