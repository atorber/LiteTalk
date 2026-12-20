import Foundation
import zlib

/// A bounded ZIP32 reader for Mini Program resources. Only regular files and
/// directory entries, stored or raw DEFLATE, are supported.
struct MiniProgramArchive {
    enum Failure: String, Error {
        case notFound = "file not found"
        case invalidPath = "invalid archive path"
        case invalid = "invalid archive"
        case tooLarge = "archive exceeds limit"
        case unsupported = "unsupported archive format"
        case conflict = "destination exists"
    }

    static let limit = 32 * 1024 * 1024
    private struct Item {
        let name: String
        let directory: Bool
        let method: Int
        let expectedCRC: Int
        let expanded: Int
        let bytes: Range<Int>
    }
    private let source: Data
    private let files: [Item]

    init(_ data: Data) throws {
        guard data.count >= 22, data.count <= Self.limit else { throw Failure.invalid }
        func read(_ index: Int, _ width: Int = 2) -> Int {
            guard index >= 0, index <= data.count - width else { return -1 }
            var value = 0
            for i in 0..<width { value |= Int(data[index + i]) << (8 * i) }
            return value
        }
        guard
            let end = stride(from: data.count - 22, through: max(0, data.count - 65557), by: -1).first(where: {
                read($0, 4) == 0x0605_4b50 && $0 + 22 + read($0 + 20) == data.count
            }), read(end + 4, 4) == 0, read(end + 8) == read(end + 10)
        else { throw Failure.invalid }
        let total = read(end + 10)
        let directory = read(end + 16, 4)
        guard directory + read(end + 12, 4) == end, total <= 1024 else { throw Failure.unsupported }

        var records: [Item] = []
        var seen = Set<String>()
        var cursor = directory
        var expanded = 0
        for _ in 0..<total {
            guard cursor + 46 <= end, read(cursor, 4) == 0x0201_4b50, read(cursor + 34) == 0 else {
                throw Failure.invalid
            }
            let flags = read(cursor + 8)
            let method = read(cursor + 10)
            let kind = (read(cursor + 38, 4) >> 16) & 0xf000
            guard flags & ~0x80e == 0, method == 0 || method == 8, [0, 0x4000, 0x8000].contains(kind) else {
                throw Failure.unsupported
            }
            let crc = read(cursor + 16, 4)
            let packed = read(cursor + 20, 4)
            let size = read(cursor + 24, 4)
            let nameSize = read(cursor + 28)
            let local = read(cursor + 42, 4)
            let names = (cursor + 46)..<(cursor + 46 + nameSize)
            let next = names.upperBound + read(cursor + 30) + read(cursor + 32)
            guard next <= end, (1...1024).contains(nameSize),
                let raw = String(data: data[names], encoding: .utf8)
            else { throw Failure.invalid }
            let isDir = raw.hasSuffix("/")
            let name = isDir ? String(raw.dropLast()) : raw
            guard !name.isEmpty, !name.contains("\\"), !name.contains(":"),
                !name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }),
                name.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({
                    !$0.isEmpty && $0 != "." && $0 != ".." && $0.utf8.count <= 255
                }), seen.insert(name.precomposedStringWithCanonicalMapping.lowercased()).inserted,
                !isDir || size == 0, kind != 0x4000 || isDir
            else { throw Failure.invalidPath }
            guard local + 30 + nameSize <= directory, read(local, 4) == 0x0403_4b50,
                read(local + 6) == flags, read(local + 8) == method, read(local + 26) == nameSize,
                data[local + 30..<local + 30 + nameSize] == data[names]
            else { throw Failure.invalid }
            let offset = local + 30 + nameSize + read(local + 28)
            guard offset + packed <= directory, method != 0 || size == packed else { throw Failure.invalid }
            expanded += size
            guard expanded <= Self.limit else { throw Failure.tooLarge }
            records.append(
                .init(
                    name: name, directory: isDir, method: method, expectedCRC: crc,
                    expanded: size, bytes: offset..<(offset + packed)))
            cursor = next
        }
        guard cursor == end else { throw Failure.invalid }
        let sorted = records.sorted { $0.bytes.lowerBound < $1.bytes.lowerBound }
        for (a, b) in zip(sorted, sorted.dropFirst()) where a.bytes.upperBound > b.bytes.lowerBound {
            throw Failure.invalid
        }
        files = records
        source = data
    }

    private func contents(_ item: Item) throws -> Data {
        let bytes: Data
        if item.method == 0 {
            bytes = source.subdata(in: item.bytes)
        } else {
            var buffer = Data(count: item.expanded + 1)
            var stream = z_stream()
            guard inflateInit2_(&stream, -MAX_WBITS, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else {
                throw Failure.invalid
            }
            defer { inflateEnd(&stream) }
            let status: Int32 = source.withUnsafeBytes { input in
                buffer.withUnsafeMutableBytes { output in
                    let start = input.bindMemory(to: Bytef.self).baseAddress!.advanced(by: item.bytes.lowerBound)
                    stream.next_in = UnsafeMutablePointer(mutating: start)
                    stream.avail_in = uInt(item.bytes.count)
                    stream.next_out = output.bindMemory(to: Bytef.self).baseAddress
                    stream.avail_out = uInt(output.count)
                    return inflate(&stream, Z_FINISH)
                }
            }
            guard status == Z_STREAM_END, stream.total_out == item.expanded, stream.total_in == item.bytes.count else {
                throw Failure.invalid
            }
            buffer.count = item.expanded
            bytes = buffer
        }
        let checksum = bytes.withUnsafeBytes { crc32(0, $0.bindMemory(to: Bytef.self).baseAddress, uInt($0.count)) }
        guard checksum == item.expectedCRC else { throw Failure.invalid }
        return bytes
    }

    func entries(_ selection: Any?, encoding: String?) throws -> [String: Any] {
        let requested: [[String: Any]]
        if selection as? String == "all" {
            requested = files.filter { !$0.directory }.map { ["path": $0.name] }
        } else if let names = selection as? [String] {
            requested = names.map { ["path": $0] }
        } else if let rows = selection as? [[String: Any]] {
            requested = rows
        } else {
            throw Failure.invalidPath
        }
        guard requested.count <= 1024 else { throw Failure.tooLarge }
        let byName = Dictionary(uniqueKeysWithValues: files.map { ($0.name, $0) })
        var result: [String: Any] = ["errMsg": "readZipEntry:ok"]
        var entries: [String: Any] = [:]
        var buffers: [[String: String]] = []
        for row in requested {
            guard let name = row["path"] as? String, name.utf8.count <= 1024 else { throw Failure.invalidPath }
            let key = "file:" + name
            guard entries[key] == nil else { throw Failure.invalid }
            guard let item = byName[name], !item.directory else {
                entries[key] = ["errMsg": "file not found"]
                continue
            }
            let start = row["position"] as? Int ?? 0
            let length = row["length"] as? Int ?? item.expanded
            guard start >= 0, start <= item.expanded, length >= 0 else { throw Failure.invalid }
            let data = try contents(item).subdata(in: start..<(start + min(item.expanded - start, length)))
            if let enc = row["encoding"] as? String ?? encoding, !enc.isEmpty {
                guard let str = MiniProgramFileSystem.decodeData(data, encoding: enc.lowercased()) else {
                    entries[key] = ["errMsg": "invalid encoding"]
                    continue
                }
                entries[key] = ["data": str, "errMsg": "ok"]
            } else {
                entries[key] = ["errMsg": "ok"]
                buffers.append(["key": key, "base64": data.base64EncodedString()])
            }
        }
        result["entries"] = entries
        if !buffers.isEmpty { result["__nativeBuffers__"] = buffers }
        return result
    }

    func extract(into folder: URL, stagingRoot: URL) throws {
        let fm = FileManager.default
        let temp = stagingRoot.appendingPathComponent(".unpack-" + UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: temp, withIntermediateDirectories: false)
        defer { try? fm.removeItem(at: temp) }
        for entry in files {
            let dest = temp.appendingPathComponent(entry.name, isDirectory: entry.directory)
            let parent = entry.directory ? dest : dest.deletingLastPathComponent()
            try fm.createDirectory(at: parent, withIntermediateDirectories: true)
            if !entry.directory { try contents(entry).write(to: dest, options: .withoutOverwriting) }
        }
        try fm.createDirectory(at: folder.deletingLastPathComponent(), withIntermediateDirectories: true)
        if !fm.fileExists(atPath: folder.path) {
            try fm.moveItem(at: temp, to: folder)
            return
        }
        guard (try folder.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true else {
            throw Failure.invalidPath
        }
        // Existing unrelated files are never replaced. Publish only after every entry passed CRC.
        let items = try fm.contentsOfDirectory(at: temp, includingPropertiesForKeys: nil)
        var inserted: [URL] = []
        do {
            for url in items {
                let dest = folder.appendingPathComponent(url.lastPathComponent)
                guard !fm.fileExists(atPath: dest.path) else { throw Failure.conflict }
                try fm.moveItem(at: url, to: dest)
                inserted.append(dest)
            }
        } catch {
            for url in inserted { try? fm.removeItem(at: url) }
            throw error
        }
    }
}
