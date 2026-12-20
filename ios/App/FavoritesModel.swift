import CryptoKit
import Foundation
import Observation

enum FavoriteKind: String, CaseIterable, Codable, Identifiable {
    case text, image, video, link, file, voice, location, chatRecord, note, channels

    static let offered: [Self] = [.text, .link]
    var isOffered: Bool { Self.offered.contains(self) }
    // The offline shelf is intentionally narrower than the authenticated cloud catalog.
    var isCloudOffered: Bool { [.text, .link, .image, .video, .file, .note, .channels, .location].contains(self) }

    var id: Self { self }
    var title: String {
        switch self {
        case .text: "文字"
        case .image: "图片"
        case .video: "视频"
        case .link: "链接"
        case .file: "文件"
        case .voice: "语音"
        case .location: "位置"
        case .chatRecord: "聊天记录"
        case .note: "笔记"
        case .channels: "视频号"
        }
    }
    var symbol: String {
        switch self {
        case .text: "text.alignleft"
        case .image: "photo"
        case .video: "film"
        case .link: "link"
        case .file: "doc"
        case .voice: "waveform"
        case .location: "mappin"
        case .chatRecord: "bubble.left.and.bubble.right"
        case .note: "note.text"
        case .channels: "play.rectangle"
        }
    }
}

struct FavoriteSource: Codable, Equatable, Hashable {
    let thread: String
    let message: String
}

struct FavoriteContent: Codable, Equatable {
    let kind: FavoriteKind
    let title: String
    let text: String
    let source: FavoriteSource?

    // Source entries never host-proxy, download, or contain attachment credentials.
    var referenceOnly: Bool {
        switch kind {
        case .image, .video, .file, .voice, .location, .chatRecord, .channels: true
        case .text, .link, .note: false
        }
    }

    var valid: Bool {
        if let source {
            guard Self.validIdentifier(source.thread), Self.validIdentifier(source.message),
                  kind != .note else { return false }
        } else {
            guard [.note, .text, .link].contains(kind) else { return false }
        }
        return Self.validText(title, max: 1024, empty: true) &&
            Self.validText(text, max: 32 * 1024, empty: referenceOnly) &&
            (kind != .link || Self.webAddress(text) != nil)
    }

    static func webAddress(_ text: String) -> URL? {
        guard text.utf8.count <= 8192,
              !text.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) }),
              let parts = URLComponents(string: text), let scheme = parts.scheme?.lowercased(),
              scheme == "http" || scheme == "https", let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, let url = parts.url else { return nil }
        return url
    }

    static func validIdentifier(_ value: String) -> Bool {
        !value.isEmpty && value.utf8.count <= 256 &&
            !value.unicodeScalars.contains { CharacterSet.controlCharacters.contains($0) ||
                CharacterSet.whitespacesAndNewlines.contains($0) }
    }

    static func validText(_ value: String, max: Int, empty: Bool) -> Bool {
        value.utf8.count <= max &&
            (empty || !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) &&
            !value.unicodeScalars.contains {
                CharacterSet.controlCharacters.contains($0) && ![9, 10, 13, 0x200C, 0x200D].contains($0.value)
            }
    }
}

struct FavoriteItem: Codable, Equatable, Identifiable {
    let id: UUID
    let created: Date
    var revision: UUID
    var content: FavoriteContent
    var tags: [String]
    var pinned: Bool

    var label: String { content.title.isEmpty ? content.kind.title : content.title }
}

@MainActor
@Observable
final class FavoritesLibrary {
    enum Issue: Error, Equatable { case unavailable, invalid, limit, stale }
    struct Target: Equatable, Hashable {
        let id: UUID
        let revision: UUID
        init(_ item: FavoriteItem) { id = item.id; revision = item.revision }
    }
    private struct Snapshot: Codable {
        let format: Int
        let account: String
        let items: [FavoriteItem]
    }

    private static let capacity = 1000
    private static let maxBytes = 4 * 1024 * 1024
    private let account: String
    private let testDirectory: URL?
    private(set) var revision = UUID()

    init(account: String, directory: URL? = nil) {
        self.account = account
        testDirectory = directory
    }

    func items() throws -> [FavoriteItem] {
        let url = try location()
        let data: Data
        do {
            let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize
            guard let size, size > 0, size <= Self.maxBytes else { throw Issue.unavailable }
            data = try Data(contentsOf: url)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return []
        }
        guard data.count <= Self.maxBytes else { throw Issue.unavailable }
        let snapshot = try JSONDecoder().decode(Snapshot.self, from: data)
        guard snapshot.format == 1, snapshot.account == account, snapshot.items.count <= Self.capacity,
              Set(snapshot.items.map(\.id)).count == snapshot.items.count,
              Set(snapshot.items.compactMap(\.content.source)).count == snapshot.items.compactMap(\.content.source).count,
              snapshot.items.allSatisfy({ item in
                item.content.valid && item.created.timeIntervalSince1970.isFinite &&
                    Self.cleanTags(item.tags) == item.tags
              }) else { throw Issue.unavailable }
        return snapshot.items
    }

    @discardableResult
    func add(_ content: FavoriteContent) throws -> Bool {
        guard content.kind.isOffered, content.valid else { throw Issue.invalid }
        var next = try items()
        if let source = content.source, next.contains(where: { $0.content.source == source }) { return false }
        guard next.count < Self.capacity else { throw Issue.limit }
        next.append(FavoriteItem(id: UUID(), created: .now, revision: UUID(), content: content, tags: [], pinned: false))
        try save(next)
        return true
    }

    func setTags(_ targets: Set<Target>, tags: [String], merging: Bool = false) throws {
        guard let normalized = Self.cleanTags(tags) else { throw Issue.invalid }
        try mutate(targets) { item in
            guard let result = Self.cleanTags(merging ? item.tags + normalized : normalized) else { throw Issue.limit }
            item.tags = result
        }
    }

    func renameTag(_ before: String, to after: String, targets: Set<Target>) throws {
        guard let replacement = Self.cleanTags([after])?.first else { throw Issue.invalid }
        try mutate(targets) { item in
            guard item.tags.contains(before),
                  let result = Self.cleanTags(item.tags.map { $0 == before ? replacement : $0 }) else { throw Issue.stale }
            item.tags = result
        }
    }

    func togglePinned(_ target: Target) throws {
        try mutate([target]) { $0.pinned.toggle() }
    }

    func remove(_ targets: Set<Target>) throws {
        let current = try items()
        let ids = try Self.checkedIDs(targets, items: current)
        try save(current.filter { !ids.contains($0.id) })
    }

    private func mutate(_ targets: Set<Target>, apply: (inout FavoriteItem) throws -> Void) throws {
        var next = try items()
        let ids = try Self.checkedIDs(targets, items: next)
        for index in next.indices where ids.contains(next[index].id) {
            try apply(&next[index])
            next[index].revision = UUID()
        }
        try save(next)
    }

    private static func checkedIDs(_ targets: Set<Target>, items: [FavoriteItem]) throws -> Set<UUID> {
        let ids = Set(targets.map(\.id))
        guard !ids.isEmpty, ids.count == targets.count,
              Set(items.filter { $0.content.kind.isOffered && ids.contains($0.id) }.map(Target.init)) == targets else { throw Issue.stale }
        return ids
    }

    static func filtered(_ items: [FavoriteItem], kind: FavoriteKind?, tag: String?, query: String) -> [FavoriteItem] {
        let query = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return items.filter {
            $0.content.kind.isOffered && (kind == nil || $0.content.kind == kind) && (tag.map($0.tags.contains) ?? true) &&
                (query.isEmpty || ([$0.content.title, $0.content.text] + $0.tags).contains {
                    $0.localizedStandardContains(query)
                })
        }.sorted {
            if $0.pinned != $1.pinned { return $0.pinned }
            if $0.created != $1.created { return $0.created > $1.created }
            return $0.id.uuidString < $1.id.uuidString
        }
    }

    static func cleanTags(_ inputs: [String]) -> [String]? {
        var seen = Set<String>(), tags = [String]()
        for input in inputs {
            let label = input.trimmingCharacters(in: .whitespacesAndNewlines).precomposedStringWithCanonicalMapping
            if label.isEmpty { continue }
            guard FavoriteContent.validText(label, max: 80, empty: false),
                  !label.contains(where: { ",，\n\r".contains($0) }) else { return nil }
            if seen.insert(label).inserted { tags.append(label) }
        }
        return tags.count <= 12 ? tags : nil
    }

    private func save(_ items: [FavoriteItem]) throws {
        let bytes = try JSONEncoder().encode(Snapshot(format: 1, account: account, items: items))
        guard bytes.count <= Self.maxBytes else { throw Issue.limit }
        let path = try location()
        #if os(iOS)
        try bytes.write(to: path, options: [.atomic, .completeFileProtection])
        #else
        try bytes.write(to: path, options: .atomic)
        #endif
        revision = UUID()
    }

    private func location() throws -> URL {
        guard FavoriteContent.validIdentifier(account) else { throw Issue.unavailable }
        let folder: URL
        if let testDirectory {
            folder = testDirectory
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        } else {
            let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                   appropriateFor: nil, create: true)
            let path = base.appendingPathComponent("LocalFavorites-v1", isDirectory: true)
            #if os(iOS)
            var scoped = path
            try FileManager.default.createDirectory(at: scoped, withIntermediateDirectories: true,
                                                     attributes: [.posixPermissions: 0o700,
                                                                  .protectionKey: FileProtectionType.complete])
            var properties = URLResourceValues()
            properties.isExcludedFromBackup = true
            try scoped.setResourceValues(properties)
            folder = scoped
            #else
            try FileManager.default.createDirectory(at: path, withIntermediateDirectories: true)
            folder = path
            #endif
        }
        let token = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return folder.appendingPathComponent(token + ".json", isDirectory: false)
    }
}

/// Bounded visible search rows from the authenticated synced Favorite
/// metadata, not its remote note body or attachments.
struct CloudFavoriteNoteSearchProjection: Codable, Equatable {
    static let maxRows = 12
    static let maxTextBytes = 512
    // Extra bytes for ,"noteSearch":{"rows":[],"complete":false}, plus
    // delimiters and UTF-8 content. The permitted JSON escapes add at
    // most one byte per input byte; true is one byte shorter than false.
    fileprivate static let cacheFieldBytes = 14 // ,"noteSearch":
    fileprivate static let maxCacheBytes = cacheFieldBytes + 28 + 3 * maxRows + 2 * maxTextBytes

    let rows: [String]
    let complete: Bool

    var valid: Bool {
        guard rows.count <= Self.maxRows else { return false }
        var remaining = Self.maxTextBytes
        for row in rows {
            let count = row.utf8.count
            guard count <= remaining, CloudFavoriteTagIndex.validMetadataText(row),
                  FavoriteContent.validText(row, max: remaining, empty: false),
                  !row.unicodeScalars.contains(where: { $0.value == 0xfffe || $0.value == 0xffff })
            else { return false }
            remaining -= count
        }
        return true
    }

    static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.complete == rhs.complete && lhs.rows.count == rhs.rows.count &&
            zip(lhs.rows, rhs.rows).allSatisfy { $0.0.utf8.elementsEqual($0.1.utf8) }
    }
}

struct CloudFavorite: Codable, Equatable, Identifiable {
    let id: UInt32
    let sequence: UInt32
    let type: Int32
    let updated: UInt32
    let deleted: Bool
    let title: String
    let preview: String
    var mediaSummary: MediaSummary? = nil
    struct MediaSummary: Codable, Equatable {
        let revision: String
        let thumbnail: Int?
        let caption: String
        var valid: Bool {
            CloudFavoriteVersion.digest(revision) && thumbnail.map({ (0..<256).contains($0) }) != false &&
                caption.utf8.count <= 512 && (thumbnail != nil || !caption.isEmpty)
        }
    }
    var displayPreview: String { preview.isEmpty ? (mediaSummary?.caption ?? "") : preview }

    // Nil is unknown/unreadable, not the same as a verified empty tag list.
    var tags: [String]? = nil
    var tagIndexed: Bool? = nil
    // The date comes from the authenticated Favorite's source. Fallback is
    // admitted only when the same version has a recognized absent/zero
    // creation time; a pre-upgrade or ambiguous record remains undated.
    var createdAt: UInt32? = nil
    var creationIndexed: Bool? = nil
    var dateFallsBackToUpdate: Bool? = nil
    // Keep metadata from earlier snapshots, never the remote note body.
    var noteSearch: CloudFavoriteNoteSearchProjection? = nil
    /// True only for an explicit deletion in the authenticated sync delta;
    /// an empty or deleted detail response cannot set this marker.
    var syncDeletion: Bool? = nil

    var favoriteDate: UInt32? {
        guard creationIndexed == true else { return nil }
        if let createdAt, createdAt > 0 { return createdAt }
        return dateFallsBackToUpdate == true && updated > 0 ? updated : nil
    }

    var kind: FavoriteKind? {
        switch type {
        case 1: .text
        case 2: .image
        case 3: .voice
        case 4, 16: .video
        case 5: .link
        case 6: .location
        case 8: .file
        case 14: .chatRecord
        case 18: .note
        case 20: .channels
        default: nil
        }
    }

    var typeTitle: String {
        if let kind { return kind.title }
        switch type {
        case 7: return "音乐"
        case 9: return "图书"
        case 10, 11: return "商品"
        case 13: return "联系人"
        case 15: return "电视"
        case 17: return "名片"
        case 19: return "小程序"
        case 21: return "音乐视频"
        case 24: return "轻应用"
        case 32, 33: return "听一听"
        default: return "其他收藏"
        }
    }

    var valid: Bool {
        id > 0 && (deleted ? title.isEmpty && preview.isEmpty && tags == nil && tagIndexed == nil &&
                   createdAt == nil && creationIndexed == nil && dateFallsBackToUpdate == nil : type > 0) &&
            title.utf8.count <= 256 && preview.utf8.count <= 1024 && tagIndexed != false &&
            (sequence > 0 || creationIndexed == nil) &&
            (tags.map { tagIndexed == true && CloudFavoriteTagIndex.validTags($0) } ?? true) &&
            Self.validDateProjection(inspected: creationIndexed, createdAt: createdAt, fallback: dateFallsBackToUpdate) &&
            (noteSearch == nil || admittedNoteSearch != nil) &&
            (mediaSummary == nil || (!deleted && sequence > 0 && mediaSummary?.valid == true)) &&
            (syncDeletion.map { $0 && deleted && sequence > 0 } ?? true)
    }

    private var admittedNoteSearch: CloudFavoriteNoteSearchProjection? {
        guard !deleted, type == 18, sequence > 0, let noteSearch, noteSearch.valid else { return nil }
        return noteSearch
    }

    fileprivate static func validDateProjection(inspected: Bool?, createdAt: UInt32?, fallback: Bool?) -> Bool {
        inspected != false && fallback != false &&
            (createdAt.map { $0 > 0 && inspected == true && fallback == nil } ?? true) &&
            (fallback == nil || inspected == true)
    }

    fileprivate mutating func mergeDateProjection(inspected: Bool?, createdAt incoming: UInt32?,
                                                   fallback: Bool?) -> Bool {
        guard Self.validDateProjection(inspected: inspected, createdAt: incoming, fallback: fallback) else { return false }
        if let createdAt, let incoming, createdAt != incoming { return false }
        createdAt = createdAt ?? incoming
        creationIndexed = (creationIndexed == true || inspected == true) ? true : nil
        dateFallsBackToUpdate = createdAt == nil &&
            (dateFallsBackToUpdate == true || fallback == true) ? true : nil
        return true
    }

    fileprivate mutating func mergeNoteSearchProjection(_ incoming: CloudFavoriteNoteSearchProjection?) -> Bool {
        guard let incoming else { return true }
        guard !deleted, type == 18, sequence > 0, incoming.valid, noteSearch == nil || noteSearch == incoming
        else { return false }
        noteSearch = incoming
        return true
    }

    func matchesSearch(_ term: String, exactTag: String? = nil) -> Bool {
        guard exactTag.map({ tags?.contains($0) == true }) ?? true else { return false }
        return term.isEmpty || [title, preview, mediaSummary?.caption ?? "", typeTitle].contains { $0.localizedStandardContains(term) } ||
            tags?.contains { $0.localizedStandardContains(term) } == true ||
            admittedNoteSearch?.rows.contains { $0.localizedStandardContains(term) } == true
    }

    /// Keep a compact set of recent known labels. Search still sees every
    /// indexed label, not only this bounded picker.
    static func tagChoices(in favorites: [Self]) -> (labels: [String], more: Bool) {
        let limit = 24
        var labels = Set<String>()
        for item in favorites where !item.deleted {
            for tag in item.tags ?? [] where !labels.contains(tag) {
                if labels.count == limit { return (sortedTagLabels(labels), true) }
                labels.insert(tag)
            }
        }
        return (sortedTagLabels(labels), false)
    }

    private static func sortedTagLabels(_ labels: Set<String>) -> [String] {
        labels.sorted { a, b in
            let comparison = a.localizedStandardCompare(b)
            return comparison == .orderedSame ? a < b : comparison == .orderedAscending
        }
    }

    /// Accept same-version enrichment of old cache entries, but not a
    /// conflicting title, summary, tombstone or already authoritative metadata.
    func mergingTagProjection(from incoming: Self) -> Self? {
        guard id == incoming.id, sequence == incoming.sequence, type == incoming.type,
              updated == incoming.updated, deleted == incoming.deleted, title == incoming.title,
              preview == incoming.preview else { return nil }
        if let tags, let newTags = incoming.tags, tags != newTags { return nil }
        var merged = incoming
        merged.tags = incoming.tags ?? tags
        merged.mediaSummary = incoming.mediaSummary ?? mediaSummary
        merged.tagIndexed = (incoming.tagIndexed == true || tagIndexed == true) ? true : nil
        merged.syncDeletion = (incoming.syncDeletion == true || syncDeletion == true) ? true : nil
        guard merged.mergeDateProjection(inspected: creationIndexed, createdAt: createdAt, fallback: dateFallsBackToUpdate),
              merged.mergeNoteSearchProjection(noteSearch) else { return nil }
        return merged
    }
}

/// Inclusive selected civil days, expressed as a half-open date interval.
/// A single omitted endpoint leaves that direction unbounded.
struct CloudFavoriteDateRange: Equatable {
    let start: Date?
    let endExclusive: Date?

    init?(startDay: Date?, endDay: Date?, calendar: Calendar) {
        guard startDay != nil || endDay != nil else { return nil }
        func day(_ date: Date?) -> DateInterval? {
            guard let date, (-86_400...(Double(UInt32.max) + 86_400)).contains(date.timeIntervalSince1970)
            else { return nil }
            return calendar.dateInterval(of: .day, for: date)
        }
        let first = day(startDay)
        let last = day(endDay)
        guard (startDay == nil || first != nil), (endDay == nil || last != nil),
              (first.map { first in last.map { first.start <= $0.start } ?? true } ?? true)
        else { return nil }
        start = first?.start
        endExclusive = last?.end
    }

    func contains(_ timestamp: UInt32?) -> Bool {
        guard let timestamp, timestamp > 0 else { return false }
        let date = Date(timeIntervalSince1970: Double(timestamp))
        return (start.map { date >= $0 } ?? true) && (endExclusive.map { date < $0 } ?? true)
    }
}

/// All selected types are ORed, then intersected with date, keyword and tag.
/// Applies only to already synced records and cannot initiate a network read.
struct CloudFavoriteSearchFilter: Equatable {
    let query: String
    let types: Set<Int32>
    let exactTag: String?
    let dateRange: CloudFavoriteDateRange?

    init(query: String, types: Set<Int32>, exactTag: String?, dateRange: CloudFavoriteDateRange?) {
        self.query = query.trimmingCharacters(in: .whitespacesAndNewlines)
        self.types = types
        self.exactTag = exactTag
        self.dateRange = dateRange
    }

    var searchesTags: Bool { !query.isEmpty || exactTag != nil }
    var isFiltering: Bool { searchesTags || !types.isEmpty || dateRange != nil }

    func matchesType(_ item: CloudFavorite) -> Bool {
        !item.deleted && (types.isEmpty || types.contains(item.type))
    }

    func matchesScope(_ item: CloudFavorite) -> Bool {
        matchesType(item) && (dateRange.map { $0.contains(item.favoriteDate) } ?? true)
    }

    func matches(_ item: CloudFavorite) -> Bool {
        matchesScope(item) && item.matchesSearch(query, exactTag: exactTag)
    }

    func hasUnknownDate(_ item: CloudFavorite) -> Bool {
        dateRange != nil && matchesType(item) && item.favoriteDate == nil
    }
}

struct CloudFavoriteAsset: Decodable, Equatable, Identifiable, Sendable {
    enum Kind: String, Decodable, Sendable { case image, video, file, body, channels, cover }
    let index: Int
    let kind: Kind
    let title: String
    let format: String?
    let thumbnail: Bool
    let size: UInt64?
    let anchor: String?
    var id: Int { index }
    var valid: Bool {
        (0..<256).contains(index) && title.utf8.count <= 512 && size != 0 &&
        (format.map { $0.utf8.count <= 12 && $0.utf8.allSatisfy { (48...57).contains($0) || (97...122).contains($0) } } ?? true) &&
        (!thumbnail || kind != .file && kind != .body) && (anchor.map(CloudFavoriteVersion.digest) ?? true)
    }
    var limit: UInt64 {
        switch kind {
        case .body: 2 << 20
        case .image: 25 << 20
        case .file, .video: 200 << 20
        case .channels: 512 << 20
        case .cover: 0
        }
    }
    var downloadable: Bool { limit > 0 && (size ?? 1) <= limit }
}

struct CloudFavoriteVersion: Hashable, Sendable {
    let id: UInt32
    let sequence: UInt32
    let revision: String
    static func digest(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
    var valid: Bool { id > 0 && sequence > 0 && Self.digest(revision) }
    var wire: [String: Any] { ["id": id, "sequence": sequence, "revision": revision] }
    func selection(_ index: Int, thumbnail: Bool) -> [String: Any] {
        var object = wire
        object["index"] = index
        object["thumbnail"] = thumbnail
        return object
    }
}

struct CloudFavoriteRich: Decodable {
    struct Pin: Decodable {
        let latitude: Double
        let longitude: Double
        let name: String
        let address: String
        var valid: Bool {
            (-90...90).contains(latitude) && (-180...180).contains(longitude) &&
                name.utf8.count <= 256 && address.utf8.count <= 1024
        }
    }
    let location: Pin?
    let link: String?
    let assets: [CloudFavoriteAsset]?
    let revision: String?
    let editableNote: Bool?
    let shareableNote: Bool?
    let noteTitle: String?
    var media: [CloudFavoriteAsset] { (assets ?? []).filter { $0.kind != .body } }
    var body: CloudFavoriteAsset? { assets?.first { $0.kind == .body } }

    var webAddress: URL? {
        guard let link, !link.unicodeScalars.contains(where: { $0.properties.generalCategory == .format })
        else { return nil }
        return FavoriteContent.webAddress(link)
    }

    var hasContent: Bool { webAddress != nil || assets?.isEmpty == false || location != nil }
    var valid: Bool {
        if let location, !location.valid || assets != nil || link != nil { return false }
        guard (link?.utf8.count ?? 0) <= 8192,
              (noteTitle?.utf8.count ?? 0) <= 128,
              shareableNote != true || (body != nil && noteTitle?.isEmpty == false) else { return false }
        guard let assets else { return revision == nil && editableNote != true && shareableNote != true }
        guard let revision, CloudFavoriteVersion.digest(revision), assets.count <= 256,
              assets.enumerated().allSatisfy({ $0.offset == $0.element.index && $0.element.valid }) else { return false }
        return editableNote != true || assets.filter { $0.kind == .body }.count == 1
    }
}

/// Treat the downloaded note as inert data. Never render it in a browser, follow
/// external references, or turn a lossy read-only projection into an edit.
struct CloudNoteDocument: Equatable, Sendable {
    enum Block: Equatable, Sendable {
        case text(String), heading(String), bullet(String), media(Int)
        case unknownAttachment, missingAttachment
    }
    let blocks: [Block]
    let editable: Bool

    static func read(_ data: Data, type: String?, media: [CloudFavoriteAsset]) -> Self? {
        guard (1...2_097_152).contains(data.count), let raw = String(data: data, encoding: .utf8),
              !raw.contains("\0") else { return nil }
        if type == "md" { return .init(blocks: [.text(raw)], editable: false) }
        guard !raw.contains("<!"), !raw.contains("<?") else { return nil }
        let fragment = raw.replacingOccurrences(of: "&nbsp;", with: "&#160;")
            .replacingOccurrences(of: "<br>", with: "<br/>")
        let reader = NoteReader(media: media)
        let parser = XMLParser(data: Data(("<note>" + fragment + "</note>").utf8))
        parser.shouldResolveExternalEntities = false
        parser.externalEntityResolvingPolicy = .never
        parser.delegate = reader
        guard parser.parse(), parser.parserError == nil, !reader.blocks.isEmpty else { return nil }
        return reader.finish(source: raw)
    }

    private final class NoteReader: NSObject, XMLParserDelegate {
        let media: [CloudFavoriteAsset]
        var blocks: [Block] = []
        var seen = Set<Int>()
        var anchors: [Int: (String, String)] = [:]
        var stack: [String] = []
        var hiddenDepth: Int?
        var text = ""
        var nodes = 0
        init(media: [CloudFavoriteAsset]) { self.media = media }

        func parser(_ parser: XMLParser, didStartElement name: String, namespaceURI: String?,
                    qualifiedName: String?, attributes fields: [String: String] = [:]) {
            nodes += 1
            guard nodes <= 32_768, stack.count < 48 else { parser.abortParsing(); return }
            let tag = name.lowercased()
            stack.append(tag)
            if hiddenDepth != nil { return }
            if ["script", "style", "iframe", "head", "svg", "template", "audio", "video", "embed"].contains(tag)
                || fields["hidden"] != nil || fields["aria-hidden"] == "true" {
                hiddenDepth = stack.count
                return
            }
            if tag == "br" {
                if text.isEmpty { blocks.append(.text("")) } else { flush() }
            } else if tag == "object" {
                flush()
                hiddenDepth = stack.count
                guard let id = fields["id"], (1...256).contains(id.utf8.count),
                      !id.contains(where: { !$0.isASCII || !($0.isLetter || $0.isNumber || "_-".contains($0)) }),
                      let rawType = fields["data-type"], ["2", "4", "8", "15"].contains(rawType)
                else { blocks.append(.unknownAttachment); return }
                let hash = SHA256.hash(data: Data(id.utf8)).map { String(format: "%02x", $0) }.joined()
                let matches = media.filter { $0.anchor == hash }
                guard matches.count == 1, let row = matches.first, seen.insert(row.index).inserted,
                      (row.kind == .image && rawType == "2") ||
                      (row.kind == .video && ["4", "15"].contains(rawType)) ||
                      (row.kind == .file && rawType == "8") else { blocks.append(.missingAttachment); return }
                anchors[row.index] = (id, rawType)
                blocks.append(.media(row.index))
            } else if ["div", "p", "li", "h1", "h2", "h3"].contains(tag) { flush() }
        }

        func parser(_ parser: XMLParser, foundCharacters string: String) {
            if hiddenDepth == nil { text.append(string) }
        }

        func parser(_ parser: XMLParser, didEndElement name: String, namespaceURI: String?, qualifiedName: String?) {
            guard let tag = stack.last else { parser.abortParsing(); return }
            defer { stack.removeLast() }
            if let hiddenDepth {
                if stack.count == hiddenDepth { self.hiddenDepth = nil }
                return
            }
            if ["div", "p", "li", "h1", "h2", "h3", "note", "tr"].contains(tag) { flush(tag) }
        }

        func flush(_ tag: String = "") {
            guard !text.isEmpty else { return }
            switch tag {
            case "h1", "h2", "h3": blocks.append(.heading(text))
            case "li": blocks.append(.bullet(text))
            default: blocks.append(.text(text))
            }
            text = ""
        }

        // Only the precise paragraph/object grammar emitted by the upstream
        // note writer is reversible. Other HTML is presented read-only.
        func finish(source: String) -> CloudNoteDocument {
            var expected = ""
            var merged: [Block] = []
            var lines: [String] = []
            if blocks.count > 1, blocks.last == .text(""), case .media = blocks[blocks.count - 2] {
                blocks.removeLast()
            }
            for block in blocks {
                if case let .text(value) = block {
                    lines.append(value)
                    let escaped = value.replacingOccurrences(of: "&", with: "&amp;")
                        .replacingOccurrences(of: "<", with: "&lt;").replacingOccurrences(of: ">", with: "&gt;")
                        .replacingOccurrences(of: "'", with: "&apos;").replacingOccurrences(of: "\"", with: "&quot;")
                    expected += value.isEmpty ? "<br/>" : "<p>" + escaped + "</p>"
                    continue
                }
                if !lines.isEmpty { merged.append(.text(lines.joined(separator: "\n"))); lines = [] }
                merged.append(block)
                if case let .media(index) = block, let (id, kind) = anchors[index] {
                    expected += "<div><object data-type=\"\(kind)\" id=\"\(id)\" name=\"\(id)\" class=\"item item-\"></object></div>"
                }
            }
            if !lines.isEmpty { merged.append(.text(lines.joined(separator: "\n"))) }
            if case .media = merged.last { expected += "<br/>" }
            return .init(blocks: merged, editable: seen.count == media.count && !merged.isEmpty &&
                         expected.utf8.elementsEqual(source.utf8) && merged.count <= 61)
        }
    }
}

struct CloudFavoriteRecord: Decodable, Identifiable {
    let id: UInt32
    let sequence: UInt32
    let deleted: Bool
    let title: String
    let body: String
    let tags: [String]?
    let editableText: Bool
    let editableLink: Bool
    let editableTags: Bool?
    let rich: CloudFavoriteRich
    let verifiedFavoriteSaveOperation: String?
    var version: CloudFavoriteVersion? {
        guard !deleted, let revision = rich.revision else { return nil }
        let value = CloudFavoriteVersion(id: id, sequence: sequence, revision: revision)
        return value.valid ? value : nil
    }



    var valid: Bool {
        id > 0 && title.utf8.count <= 256 && body.utf8.count <= 8192 && rich.valid && (rich.revision == nil || version != nil) &&
            (editableTags != true || (!deleted && tags != nil)) &&
            (!deleted || (title.isEmpty && body.isEmpty && tags == nil && !editableText && !editableLink &&
                          !rich.hasContent && verifiedFavoriteSaveOperation == nil)) &&
            (verifiedFavoriteSaveOperation.map { token in
                sequence > 0 &&
                    token.utf8.count == 32 && token.utf8.allSatisfy {
                        (48...57).contains($0) || (97...102).contains($0)
                    }
            } ?? true) &&
            (tags.map { $0.count <= 12 && $0.allSatisfy { $0.utf8.count <= 80 } } ?? true)
    }
}

enum CloudFavoriteOutcome: String, Codable {
    case accepted, rejected
    case notSubmitted = "not_submitted"
    case needsReview = "needs_review"
}

enum CloudFavoriteInlineSaveIssue: String, Decodable {
    case registrationRefused = "registration_refused"
    case registrationResourcesRefused = "registration_resources_refused"
    case registrationUnconfirmed = "registration_unconfirmed"
    case readbackUnconfirmed = "readback_unconfirmed"

    fileprivate func permits(outcome: CloudFavoriteOutcome, id: UInt32?) -> Bool {
        switch self {
        case .registrationRefused, .registrationResourcesRefused:
            outcome == .rejected && id == nil
        case .registrationUnconfirmed:
            outcome == .needsReview && id == nil
        case .readbackUnconfirmed:
            outcome == .needsReview && (id ?? 0) > 0
        }
    }
}

struct CloudFavoriteReceipt: Decodable {
    let outcome: CloudFavoriteOutcome
    let id: UInt32?
    let deleteResults: [CloudFavoriteDeleteBatch.DeletionResult]?
    let tagResults: [CloudFavoriteTagBatch.TagResult]?
    let inlineSaveIssue: CloudFavoriteInlineSaveIssue?
    let saveRejectionCode: Int32?
    private let noteSaveIssuePresent: Bool
    let noteConflict: Bool
    private let inlineSaveIssuePresent: Bool
    fileprivate let saveRejectionCodePresent: Bool
    private let singleDeleteResultHasExtras: Bool
    private let batchDeleteResultHasExtras: Bool

    private enum CodingKeys: String, CodingKey {
        case outcome, id, deleteResults, tagResults, noteSaveIssue, inlineSaveIssue, saveRejectionCode
    }
    private struct WireKey: CodingKey {
        let stringValue: String
        var intValue: Int? { nil }
        init(stringValue: String) { self.stringValue = stringValue }
        init?(intValue: Int) { nil }
    }

    init(outcome: CloudFavoriteOutcome, id: UInt32?, deleteResults: [CloudFavoriteDeleteBatch.DeletionResult]? = nil,
         tagResults: [CloudFavoriteTagBatch.TagResult]? = nil,
         inlineSaveIssue: CloudFavoriteInlineSaveIssue? = nil, saveRejectionCode: Int32? = nil) {
        self.outcome = outcome
        self.id = id
        self.deleteResults = deleteResults
        self.tagResults = tagResults
        self.inlineSaveIssue = inlineSaveIssue
        self.saveRejectionCode = saveRejectionCode
        noteSaveIssuePresent = false
        noteConflict = false
        inlineSaveIssuePresent = inlineSaveIssue != nil
        saveRejectionCodePresent = saveRejectionCode != nil
        batchDeleteResultHasExtras = tagResults != nil ||
            inlineSaveIssue != nil || saveRejectionCode != nil
        singleDeleteResultHasExtras = deleteResults != nil || batchDeleteResultHasExtras
    }

    init(from decoder: Decoder) throws {
        let input = try decoder.container(keyedBy: CodingKeys.self)
        outcome = try input.decode(CloudFavoriteOutcome.self, forKey: .outcome)
        id = try input.decodeIfPresent(UInt32.self, forKey: .id)
        deleteResults = try input.decodeIfPresent([CloudFavoriteDeleteBatch.DeletionResult].self, forKey: .deleteResults)
        tagResults = try input.decodeIfPresent([CloudFavoriteTagBatch.TagResult].self, forKey: .tagResults)
        // Diagnostics are optional evidence, never a reason to promote a
        // receipt or to expose raw, unknown native error text.
        noteSaveIssuePresent = input.contains(.noteSaveIssue) && (try? input.decodeNil(forKey: .noteSaveIssue)) != true
        noteConflict = outcome == .rejected && id == nil && tagResults == nil && deleteResults == nil &&
            (try? input.decode(String.self, forKey: .noteSaveIssue)) == "version_conflict"
        inlineSaveIssuePresent = input.contains(.inlineSaveIssue)
        inlineSaveIssue = try? input.decode(CloudFavoriteInlineSaveIssue.self, forKey: .inlineSaveIssue)
        saveRejectionCodePresent = input.contains(.saveRejectionCode)
        saveRejectionCode = try? input.decode(Int32.self, forKey: .saveRejectionCode)
        let raw = try decoder.container(keyedBy: WireKey.self)
        singleDeleteResultHasExtras = raw.allKeys.contains { $0.stringValue != "outcome" && $0.stringValue != "id" }
        batchDeleteResultHasExtras = raw.allKeys.contains {
            $0.stringValue != "outcome" && $0.stringValue != "id" && $0.stringValue != "deleteResults"
        }
    }

    fileprivate var onlyOutcomeAndID: Bool { !singleDeleteResultHasExtras }

    fileprivate func acknowledgesSingleDeletion(of target: UInt32) -> Bool {
        target > 0 && outcome == .accepted && id == target && !singleDeleteResultHasExtras
    }

    fileprivate func orderedBatchDeletionResults(for targets: [CloudFavoriteDeleteBatch.Target])
        -> [CloudFavoriteDeleteBatch.DeletionResult]? {
        guard outcome == .accepted, id == nil, !batchDeleteResultHasExtras, let deleteResults,
              CloudFavoriteDeleteBatch.valid(targets), deleteResults.map(\.id) == targets.map(\.id) else { return nil }
        return deleteResults
    }

    private func isInlineSaveReceipt(for kind: String) -> Bool {
        (kind == "save_text" || kind == "save_link") && deleteResults == nil && tagResults == nil && !noteSaveIssuePresent
    }

    func admittedInlineSaveIssue(for kind: String) -> CloudFavoriteInlineSaveIssue? {
        guard isInlineSaveReceipt(for: kind), let inlineSaveIssue, inlineSaveIssue.permits(outcome: outcome, id: id)
        else { return nil }
        return inlineSaveIssue
    }

    func retainableInlineSaveAcknowledgement(for kind: String) -> UInt32? {
        guard isInlineSaveReceipt(for: kind), outcome == .needsReview, !saveRejectionCodePresent,
              let id, id > 0 else { return nil }
        // A legacy omitted field can preserve a verified ID, but an invalid
        // modern diagnostic cannot be interpreted as a legacy receipt.
        guard !inlineSaveIssuePresent || admittedInlineSaveIssue(for: kind) == .readbackUnconfirmed
        else { return nil }
        return id
    }

    func admittedSaveRejectionCode(for kind: String) -> Int32? {
        guard id == nil, let code = saveRejectionCode, code != 0 else { return nil }
        let resourceRefusal = code == -399
        guard admittedInlineSaveIssue(for: kind) == (resourceRefusal ? .registrationResourcesRefused : .registrationRefused) else { return nil }
        return code
    }
}

struct CloudFavoriteDeleteBatch {
    static let countRange = 2...10

    struct Target: Codable, Hashable, Identifiable {
        let id: UInt32
        let sequence: UInt32

        init(id: UInt32, sequence: UInt32) {
            self.id = id
            self.sequence = sequence
        }

        init(_ item: CloudFavorite) {
            self.init(id: item.id, sequence: item.sequence)
        }
    }

    struct DeletionResult: Decodable, Equatable, Identifiable {
        let id: UInt32
        let deleted: Bool
    }

    let account: String
    let targets: [Target]

    init?(account: String, targets: [Target]) {
        guard FavoriteContent.validIdentifier(account), Self.countRange.contains(targets.count) else { return nil }
        let ordered = targets.sorted { $0.id < $1.id }
        guard Self.valid(ordered) else { return nil }
        self.account = account
        self.targets = ordered
    }

    static func valid(_ targets: [Target]) -> Bool {
        countRange.contains(targets.count) && targets.allSatisfy { $0.id > 0 && $0.sequence > 0 } &&
            zip(targets, targets.dropFirst()).allSatisfy { $0.0.id < $0.1.id }
    }

    static func matches(_ results: [DeletionResult], targets: [Target]) -> Bool {
        valid(targets) && targets.count == results.count &&
            results.map(\.id).sorted() == targets.map(\.id)
    }
}

struct CloudFavoriteTagBatch {
    typealias Target = CloudFavoriteDeleteBatch.Target

    struct TagResult: Decodable, Equatable, Identifiable {
        enum Status: String, Decodable {
            case confirmed, unchanged, rejected
            case notSubmitted = "not_submitted"
            case needsReview = "needs_review"
        }

        let id: UInt32
        let status: Status
    }

    let account: String
    let targets: [Target]
    let tags: [String]

    @MainActor init?(account: String, targets: [Target], tags: [String]) {
        guard let batch = CloudFavoriteDeleteBatch(account: account, targets: targets),
              let normalized = Self.normalizedTags(tags) else { return nil }
        self.account = account
        self.targets = batch.targets
        self.tags = normalized
    }

    @MainActor static func normalizedTags(_ input: [String]) -> [String]? {
        guard input.count <= 256, let tags = FavoritesLibrary.cleanTags(input), !tags.isEmpty,
              CloudFavoriteTagIndex.validTags(tags), tags.allSatisfy({ tag in
                  !tag.unicodeScalars.contains { scalar in
                      scalar.properties.generalCategory == .control ||
                          [0x2c, 0xfeff, 0xff0c, 0xfffe, 0xffff].contains(scalar.value) ||
                          (0x2066...0x206f).contains(scalar.value)
                  }
              }) else { return nil }
        return tags
    }

    static func matches(_ results: [TagResult], targets: [Target]) -> Bool {
        CloudFavoriteDeleteBatch.valid(targets) && targets.count == results.count &&
            results.map(\.id).sorted() == targets.map(\.id)
    }

    static func validUncertainty(_ receipt: CloudFavoriteReceipt, targets: [Target]) -> Bool {
        guard receipt.outcome == .needsReview, receipt.id == nil, receipt.deleteResults == nil else { return false }
        guard let results = receipt.tagResults else { return true }
        return matches(results, targets: targets) && results.contains { $0.status == .needsReview }
    }
}

/// The exact reviewed text-only revision. Draft identifiers remain local.
/// Deduplicates automatic reads in the current view, including after a stop
/// or a failed request. A new connection or account may initiate its own read.
struct CloudFavoriteEntryReads<Scope: Equatable> {
    private var started: Scope?

    mutating func claim(_ scope: Scope?) -> Bool {
        guard let scope, started != scope else { return false }
        started = scope
        return true
    }
}

/// Refreshing a known message's time never falls back to another upload.
struct CloudFavoriteChatTouch {
    let account: String
    let version: CloudFavoriteVersion
    let serverID: UInt64
    let type: Int32
    let peer: String
    let sender: String?
    let outgoing: Bool
}

enum CloudFavoriteCommand {
    case saveText(String)
    case saveLink(title: String, address: String)
    case touchChat(CloudFavoriteChatTouch)
    case editLink(id: UInt32, sequence: UInt32, title: String, address: String)
    case tags(id: UInt32, sequence: UInt32, values: [String])
    case editText(id: UInt32, sequence: UInt32, text: String)
    case delete(id: UInt32, sequence: UInt32)
    case deleteBatch(CloudFavoriteDeleteBatch)
    case addTagsBatch(CloudFavoriteTagBatch)

    var kind: String {
        switch self {
        case .saveText: "save_text"
        case .saveLink: "save_link"
        case .touchChat: "touch_chat"
        case .editLink: "edit_link"
        case .tags: "tags"
        case .editText: "edit_text"
        case .delete: "delete"
        case .deleteBatch: "delete_batch"
        case .addTagsBatch: "add_tags_batch"
        }
    }

    var expectedID: UInt32? {
        switch self {
        case .saveText, .saveLink, .deleteBatch, .addTagsBatch: nil
        case .touchChat(let chat): chat.version.id
        case .editLink(let id, _, _, _): id
        case .tags(let id, _, _), .editText(let id, _, _), .delete(let id, _): id
        }
    }

    var batchDelete: CloudFavoriteDeleteBatch? {
        if case .deleteBatch(let batch) = self { return batch }
        return nil
    }

    var batchTags: CloudFavoriteTagBatch? {
        if case .addTagsBatch(let batch) = self { return batch }
        return nil
    }

    var scopedAccount: String? {
        if case .touchChat(let chat) = self { return chat.account }
        return batchTags?.account ?? batchDelete?.account
    }

    static func operationToken(_ operation: UUID) -> String {
        operation.uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    func payload(operation: UUID) -> [String: Any] {
        let token = Self.operationToken(operation)
        var value: [String: Any] = ["kind": kind, "operation": token]
        switch self {
        case .touchChat(let chat):
            value["id"] = chat.version.id; value["sequence"] = chat.version.sequence
            var source: [String: Any] = ["server_id": chat.serverID, "item_type": chat.type, "revision": chat.version.revision,
                                         "peer": chat.peer, "outgoing": chat.outgoing]
            if let sender = chat.sender { source["sender"] = sender }
            value["touch"] = source
        case .saveText(let text): value["text"] = text
        case .saveLink(let title, let address):
            value["title"] = title; value["address"] = address
        case .editLink(let id, let sequence, let title, let address):
            value["id"] = id; value["sequence"] = sequence; value["title"] = title; value["address"] = address
        case .tags(let id, let sequence, let tags):
            value["id"] = id; value["sequence"] = sequence; value["tags"] = tags
        case .editText(let id, let sequence, let text):
            value["id"] = id; value["sequence"] = sequence; value["text"] = text
        case .delete(let id, let sequence):
            value["id"] = id; value["sequence"] = sequence
        case .deleteBatch(let batch):
            value["targets"] = batch.targets.map { ["id": $0.id, "sequence": $0.sequence] }
        case .addTagsBatch(let batch):
            value["targets"] = batch.targets.map { ["id": $0.id, "sequence": $0.sequence] }
            value["tags"] = batch.tags
        }
        return value
    }
}

struct CloudFavoritesPage: Decodable {
    let key: String
    let more: Bool
    let changes: [CloudFavorite]
    struct Quota: Decodable {
        let used: Int64
        let total: Int64
        var valid: Bool { used >= 0 && total > 0 }
        var fraction: Double { valid ? min(1, Double(used) / Double(total)) : 0 }
    }
    var quota: Quota? = nil
}

/// Read-only per-record metadata receipt. Its target is an exact copy of the
/// requested version; an uninspected row supplies no usable information.
struct CloudFavoriteTagIndex: Decodable {
    static let batchLimit = 20

    struct Target: Hashable {
        let id: UInt32
        let sequence: UInt32
    }

    struct Entry: Decodable {
        let id: UInt32
        let sequence: UInt32
        let inspected: Bool
        let tags: [String]?
        let createdAt: UInt32?
        let creationIndexed: Bool?
        let dateFallsBackToUpdate: Bool?

        init(id: UInt32, sequence: UInt32, inspected: Bool, tags: [String]?, createdAt: UInt32? = nil,
             creationIndexed: Bool? = nil, dateFallsBackToUpdate: Bool? = nil) {
            self.id = id
            self.sequence = sequence
            self.inspected = inspected
            self.tags = tags
            self.createdAt = createdAt
            self.creationIndexed = creationIndexed
            self.dateFallsBackToUpdate = dateFallsBackToUpdate
        }

        var target: Target { .init(id: id, sequence: sequence) }
        var valid: Bool {
            guard id > 0 else { return false }
            if !inspected {
                return tags == nil && createdAt == nil && creationIndexed == nil && dateFallsBackToUpdate == nil
            }
            return sequence > 0 && (tags.map(CloudFavoriteTagIndex.validTags) ?? true) &&
                CloudFavorite.validDateProjection(inspected: creationIndexed, createdAt: createdAt,
                                                  fallback: dateFallsBackToUpdate)
        }
    }

    let entries: [Entry]

    static func validTargets(_ targets: [Target]) -> Bool {
        (1...batchLimit).contains(targets.count) && targets.allSatisfy { $0.id > 0 } &&
            Set(targets.map(\.id)).count == targets.count
    }

    static func validTags(_ tags: [String]) -> Bool {
        tags.count <= 12 && tags.allSatisfy { (1...80).contains($0.utf8.count) && validMetadataText($0) }
    }

    fileprivate static func validMetadataText(_ text: String) -> Bool {
        guard let first = text.unicodeScalars.first, let last = text.unicodeScalars.last,
              !first.properties.isWhitespace, !last.properties.isWhitespace else { return false }
        // Match the native parser's control and bidi exclusions without
        // treating all Unicode formatting characters as invalid text.
        return !text.unicodeScalars.contains { scalar in
            let value = scalar.value
            return (scalar.properties.generalCategory == .control && ![9, 10, 13].contains(value)) ||
                [0x061c, 0x200e, 0x200f].contains(value) ||
                (0x202a...0x202e).contains(value) || (0x2066...0x2069).contains(value)
        }
    }

    func matches(_ targets: [Target]) -> Bool {
        Self.validTargets(targets) && entries.count == targets.count && entries.allSatisfy(\.valid) &&
            Set(entries.map(\.target)) == Set(targets)
    }
}

/// Selector 4 is independent of the item cursor. Names alone are never
/// sufficient to authorize a tag edit, even when a name appears unique.
struct CloudFavoriteCatalog: Decodable {
    struct Row: Decodable, Identifiable {
        let id: UInt32
        let name: String
        let bound: Bool?
    }

    struct Change {
        enum Kind: String {
            case rename, delete, bind, unbind, create
            var global: Bool { self == .rename || self == .delete }
        }
        let kind: Kind
        let id: UInt32?
        let name: String?
        init(_ kind: Kind, id: UInt32? = nil, name: String? = nil) {
            self.kind = kind; self.id = id; self.name = name
        }
        var wire: [String: Any] {
            var value: [String: Any] = ["kind": kind.rawValue]
            if let id { value["id"] = id }
            if let name { value["name"] = name }
            return value
        }
    }

    let item: UInt32?
    let revision: String
    let rows: [Row]

    private static func validName(_ name: String) -> Bool {
        name.utf8.count <= 80 && CloudFavoriteTagIndex.validMetadataText(name) &&
            !name.unicodeScalars.contains { $0.properties.generalCategory == .control }
    }

    func valid(for expected: UInt32?) -> Bool {
        item == expected && item != 0 && CloudFavoriteVersion.digest(revision) && rows.count <= 512 &&
            Set(rows.map(\.id)).count == rows.count && Set(rows.map(\.name)).count == rows.count &&
            rows.allSatisfy { $0.id > 0 && Self.validName($0.name) && ($0.bound == nil) == (item == nil) } &&
            rows.filter { $0.bound == true }.count <= 12
    }

    func target(for change: Change) -> UInt32? {
        guard valid(for: item), change.kind.global == (item == nil) else { return nil }
        if change.kind == .create || change.kind == .rename {
            guard let name = change.name, Self.validName(name), name.unicodeScalars.count <= 28,
                  !rows.contains(where: { $0.name == name }) else { return nil }
        } else if change.name != nil { return nil }
        let room = rows.filter { $0.bound == true }.count < 12
        if change.kind == .create { return change.id == nil && room && rows.count < 512 ? item : nil }
        guard let row = rows.first(where: { $0.id == change.id }) else { return nil }
        switch change.kind {
        case .rename, .delete: return row.id
        case .bind: return row.bound == false && room ? item : nil
        case .unbind: return row.bound == true ? item : nil
        case .create: return nil
        }
    }
}

@MainActor
struct CloudFavoritesCache {
    enum Issue: Error {
        case damaged, invalidPage, changed, full, cursorLoop, continuationLimit
        case pendingWrite
    }

    struct NoteSubject: Codable, Equatable {
        let draftID: UUID
        let revision: UUID
    }
    struct NoteDisposition: Codable, Equatable {
        let revision: UUID
        // A nil ID records an acknowledged, unresolved attempt, not a success.
        let favoriteID: UInt32?
        let acknowledgedID: UInt32?
        var valid: Bool { favoriteID != 0 && acknowledgedID != 0 && (favoriteID == nil || acknowledgedID == nil) }
    }
    struct ChatVisualDisposition: Codable, Equatable {
        let favoriteID: UInt32?
        let acknowledgedID: UInt32?
        var valid: Bool { favoriteID != 0 && acknowledgedID != 0 && (favoriteID == nil || acknowledgedID == nil) }
    }
    struct Review: Codable, Equatable {
        let operation: UUID
        let kind: String
        let target: UInt32?
        var note: NoteSubject? = nil
        var acknowledgedID: UInt32? = nil
        var expectedSequence: UInt32? = nil
        var deleteTargets: [CloudFavoriteDeleteBatch.Target]? = nil
        var tagTargets: [CloudFavoriteTagBatch.Target]? = nil
        var chatVisualSourceID: UInt64? = nil
        var expectedDeleteSequence: UInt32? = nil
        var deleteAcknowledged: Bool? = nil
        var verifiesBatchDeletion: Bool? = nil
        var batchDeleteAcknowledgedIDs: [UInt32]? = nil
        var catalogAction: CloudFavoriteCatalog.Change.Kind? {
            guard kind.hasPrefix("catalog_") else { return nil }
            return .init(rawValue: String(kind.dropFirst("catalog_".count)))
        }
        var isInlineSave: Bool { kind == "save_text" || kind == "save_link" || kind == "save_chat_visual" || kind == "save_chat_location" }
        var acknowledgedSaveID: UInt32? {
            guard valid, note != nil || isInlineSave, let acknowledgedID, acknowledgedID > 0 else { return nil }
            return acknowledgedID
        }
        var singleDeleteTarget: CloudFavoriteDeleteBatch.Target? {
            guard kind == "delete", valid, let target, let expectedDeleteSequence else { return nil }
            return .init(id: target, sequence: expectedDeleteSequence)
        }
        var batchDeleteSyncTargets: [CloudFavoriteDeleteBatch.Target]? {
            guard verifiesBatchDeletion == true, valid, let deleteTargets else { return nil }
            guard let batchDeleteAcknowledgedIDs else { return deleteTargets }
            return deleteTargets.filter { batchDeleteAcknowledgedIDs.contains($0.id) }
        }
        var valid: Bool {
            guard kind == "delete_batch" || (verifiesBatchDeletion == nil && batchDeleteAcknowledgedIDs == nil) else { return false }
            if kind == "delete" {
                return (target ?? 0) > 0 && note == nil && acknowledgedID == nil &&
                    expectedSequence == nil && deleteTargets == nil && tagTargets == nil && chatVisualSourceID == nil &&
                    expectedDeleteSequence != 0 &&
                    (deleteAcknowledged == nil || (deleteAcknowledged == true && expectedDeleteSequence != nil))
            }
            guard expectedDeleteSequence == nil, deleteAcknowledged == nil else { return false }
            if kind == "save_chat_visual" || kind == "save_chat_location" {
                return (chatVisualSourceID ?? 0) > 0 && target == nil && note == nil && acknowledgedID != 0 &&
                    expectedSequence == nil && deleteTargets == nil && tagTargets == nil
            }
            guard chatVisualSourceID == nil else { return false }
            if kind == "delete_batch" {
                guard target == nil, note == nil, acknowledgedID == nil, expectedSequence == nil, tagTargets == nil,
                      verifiesBatchDeletion != false, let deleteTargets, CloudFavoriteDeleteBatch.valid(deleteTargets)
                else { return false }
                guard let batchDeleteAcknowledgedIDs else { return true }
                return verifiesBatchDeletion == true && !batchDeleteAcknowledgedIDs.isEmpty &&
                    batchDeleteAcknowledgedIDs.count <= deleteTargets.count &&
                    zip(batchDeleteAcknowledgedIDs, batchDeleteAcknowledgedIDs.dropFirst()).allSatisfy { $0.0 < $0.1 } &&
                    Set(batchDeleteAcknowledgedIDs).isSubset(of: Set(deleteTargets.map(\.id)))
            }
            if kind == "add_tags_batch" {
                return target == nil && note == nil && acknowledgedID == nil && expectedSequence == nil && deleteTargets == nil &&
                    tagTargets.map(CloudFavoriteDeleteBatch.valid) == true
            }
            guard deleteTargets == nil, tagTargets == nil else { return false }
            if ["edit_note", "edit_note_assets", "edit_note_todos", "edit_note_links", "edit_note_link_structure",
                "edit_note_paragraphs", "edit_note_blocks"].contains(kind) {
                return (target ?? 0) > 0 && (expectedSequence ?? 0) > 0 && note == nil && acknowledgedID == nil
            }
            guard expectedSequence == nil else { return false }
            if catalogAction != nil {
                return note == nil && acknowledgedID == nil && (target ?? 0) > 0
            }
            return switch kind {
            case "save_note", "save_mixed_note": target == nil && note != nil && acknowledgedID != 0
            case "save_text", "save_link": target == nil && note == nil && acknowledgedID != 0
            case "edit_text", "edit_link", "tags", "touch_chat":
                note == nil && acknowledgedID == nil && (target.map { $0 > 0 } ?? false)
            default: false
            }
        }
    }
    struct Snapshot: Codable, Equatable {
        var format = 1
        let account: String
        var key = ""
        var more = false
        var updated: Date?
        // Optional for caches written before durable cycle detection. The
        // live cursor remains the existing key; the active chain stores
        // fingerprints only and is cleared on a verified end-of-list page.
        var continuationDigests: [String]?
        var pending: Review?
        // Optional for compatibility with existing snapshots. Do not evict a
        // disposition when deleting a local draft or seeing a cloud tombstone.
        var noteDispositions: [UUID: NoteDisposition]?
        // Per-account source server IDs only. No chat packet, peer, or media.
        var chatVisualDispositions: [UInt64: ChatVisualDisposition]?
        // A confirmed or manually reviewed edit consumes that item version. Do
        // not evict on sync/tombstones; a newer live sequence remains eligible.
        var noteEditWatermarks: [UInt32: UInt32]?
        // A confirmed deletion or explicitly reviewed unknown batch consumes
        // these exact cached versions, but does not alter any synced record.
        var batchDeleteWatermarks: [UInt32: UInt32]?
        // Separate from delete/edit: an acknowledged tag write should not
        // block other deliberate write kinds, or tags on a newer version.
        var batchTagWatermarks: [UInt32: UInt32]?
        // Tombstones retain sequence ordering but are never shown.
        var records: [UInt32: CloudFavorite] = [:]

        func canBatchDelete(_ target: CloudFavoriteDeleteBatch.Target) -> Bool {
            target.sequence < UInt32.max && canBatchChange(target, watermarks: batchDeleteWatermarks)
        }

        func confirmedBatchDeletionIDs(_ targets: [CloudFavoriteDeleteBatch.Target]) -> Set<UInt32> {
            Set(targets.compactMap { target in
                guard target.id > 0, target.sequence > 0, let row = records[target.id], row.id == target.id,
                      row.deleted, row.syncDeletion == true, row.sequence > target.sequence else { return nil }
                return target.id
            })
        }

        func canBatchTag(_ target: CloudFavoriteTagBatch.Target) -> Bool {
            canBatchChange(target, watermarks: batchTagWatermarks)
        }

        private func canBatchChange(_ target: CloudFavoriteDeleteBatch.Target, watermarks: [UInt32: UInt32]?) -> Bool {
            guard target.id > 0, target.sequence > (watermarks?[target.id] ?? 0),
                  let item = records[target.id], !item.deleted, item.sequence == target.sequence
            else { return false }
            return true
        }

        var missingTagIndexCount: Int {
            records.values.lazy.filter { !$0.deleted && $0.sequence > 0 && $0.tagIndexed != true }.count
        }

        var missingMetadataIndexCount: Int {
            records.values.lazy.filter { Self.indexIncomplete($0, includeCreation: true) }.count
        }

        /// A successfully checked empty label list is known. Rows with no
        /// trustworthy labels, including ID-only or unversioned records,
        /// still make a search by label incomplete.
        func unknownTagCount(for type: Int32?) -> Int {
            records.values.lazy.filter { !$0.deleted && (type == nil || $0.type == type) && $0.tags == nil }.count
        }

        func tagIndexTargets(excluding deferred: Set<CloudFavoriteTagIndex.Target>,
                             only ids: Set<UInt32>? = nil, includeCreation: Bool = false) -> [CloudFavoriteTagIndex.Target] {
            Array(indexTargets(only: ids, excluding: deferred, includeCreation: includeCreation).prefix(CloudFavoriteTagIndex.batchLimit))
        }

        /// Freeze a deterministic inventory of the current scoped versions.
        /// The caller retains the wire batch size and rechecks before each read.
        func metadataIndexTargets(only ids: Set<UInt32>? = nil) -> [CloudFavoriteTagIndex.Target] {
            Array(indexTargets(only: ids, excluding: [], includeCreation: true).prefix(CloudFavoritesCache.capacity))
        }

        func needsMetadataIndex(_ target: CloudFavoriteTagIndex.Target) -> Bool {
            guard let row = records[target.id], row.id == target.id, row.sequence == target.sequence else { return false }
            return Self.indexIncomplete(row, includeCreation: true)
        }

        private static func indexIncomplete(_ item: CloudFavorite, includeCreation: Bool) -> Bool {
            item.kind?.isCloudOffered == true && item.id > 0 && !item.deleted && item.sequence > 0 &&
                (item.tagIndexed != true || (includeCreation && item.creationIndexed != true))
        }

        private func indexTargets(only ids: Set<UInt32>?, excluding deferred: Set<CloudFavoriteTagIndex.Target>,
                                  includeCreation: Bool) -> [CloudFavoriteTagIndex.Target] {
            records.values.lazy
                .filter { (ids?.contains($0.id) ?? true) &&
                    Self.indexIncomplete($0, includeCreation: includeCreation) }
                .map { CloudFavoriteTagIndex.Target(id: $0.id, sequence: $0.sequence) }
                .filter { !deferred.contains($0) }
                .sorted { $0.id < $1.id }
        }

        var offeredFavorites: [CloudFavorite] {
            favorites.filter { $0.kind?.isCloudOffered == true }
        }

        var offeredMetadataTargets: [CloudFavoriteTagIndex.Target] {
            metadataIndexTargets(only: Set(records.values.lazy.filter { $0.kind?.isCloudOffered == true }.map(\.id)))
        }

        /// Restrict user-initiated mutations without changing the sync cursor,
        /// tombstones, or old pending receipts for types no longer offered.
        func permitsOfferedWrite(_ command: CloudFavoriteCommand) -> Bool {
            func matches(_ id: UInt32, _ sequence: UInt32, _ kind: FavoriteKind? = nil) -> Bool {
                guard let row = records[id], !row.deleted, row.sequence == sequence,
                      let actual = row.kind, actual.isCloudOffered else { return false }
                return kind == nil || actual == kind
            }
            switch command {
            case .saveText, .saveLink: return true
            case .touchChat(let chat):
                let version = chat.version
                guard chat.account == account, version.valid, version.sequence < UInt32.max,
                      chat.serverID > 0, !chat.peer.isEmpty, chat.peer != account, [2, 4, 6].contains(chat.type),
                      chatVisualDispositions?[chat.serverID]?.favoriteID == version.id,
                      matches(version.id, version.sequence), let record = records[version.id] else { return false }
                return record.type == chat.type && record.mediaSummary?.revision == version.revision
            case .editText(let id, let sequence, _): return matches(id, sequence, .text)
            case .editLink(let id, let sequence, _, _): return matches(id, sequence, .link)
            case .tags(let id, let sequence, _), .delete(let id, let sequence): return matches(id, sequence)
            case .deleteBatch(let batch): return batch.targets.allSatisfy { matches($0.id, $0.sequence) }
            case .addTagsBatch(let batch): return batch.targets.allSatisfy { matches($0.id, $0.sequence) }
            }
        }

        var favorites: [CloudFavorite] {
            records.values.filter { !$0.deleted }.sorted {
                $0.updated == $1.updated ? $0.id > $1.id : $0.updated > $1.updated
            }
        }
    }
    private nonisolated static let capacity = 12_000
    private static let continuationCapacity = capacity + 1
    private static let noteCapacity = 512
    private static let baseMaxBytes = 12 * 1024 * 1024
    private static let maxBytes = baseMaxBytes + capacity * CloudFavoriteNoteSearchProjection.maxCacheBytes
    let account: String
    var directory: URL? = nil

    func load() throws -> Snapshot {
        let path = try path()
        let data: Data
        do {
            guard let size = try path.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                  size > 0, size <= Self.maxBytes else { throw Issue.damaged }
            data = try Data(contentsOf: path)
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile || error.code == .fileNoSuchFile {
            return Snapshot(account: account)
        }
        guard data.count <= Self.maxBytes else { throw Issue.damaged }
        let saved = try JSONDecoder().decode(Snapshot.self, from: data)
        guard saved.format == 1, saved.account == account, Self.validKey(saved.key),
              (!saved.more || !saved.key.isEmpty), saved.records.count <= Self.capacity,
              Self.cacheSizeAllowed(data.count, snapshot: saved),
              Self.validContinuation(saved),
              saved.updated?.timeIntervalSince1970.isFinite != false,
              saved.pending?.valid != false,
              (saved.chatVisualDispositions?.count ?? 0) <= Self.capacity,
              saved.chatVisualDispositions?.allSatisfy({ $0.key > 0 && $0.value.valid }) != false,
              saved.pending?.chatVisualSourceID.map({ saved.chatVisualDispositions?[$0] == nil &&
                  (saved.chatVisualDispositions?.count ?? 0) < Self.capacity }) != false,
              (saved.noteEditWatermarks?.count ?? 0) <= Self.capacity,
              saved.noteEditWatermarks?.allSatisfy({ $0.key > 0 && $0.value > 0 }) != false,
              (saved.batchDeleteWatermarks?.count ?? 0) <= Self.capacity,
              saved.batchDeleteWatermarks?.allSatisfy({ $0.key > 0 && $0.value > 0 }) != false,
              saved.pending?.deleteTargets?.allSatisfy({ target in
                  target.sequence > (saved.batchDeleteWatermarks?[target.id] ?? 0)
              }) != false,
              (saved.batchTagWatermarks?.count ?? 0) <= Self.capacity,
              saved.batchTagWatermarks?.allSatisfy({ $0.key > 0 && $0.value > 0 }) != false,
              saved.pending?.tagTargets?.allSatisfy({ target in
                  target.sequence > (saved.batchTagWatermarks?[target.id] ?? 0)
              }) != false,
              saved.pending?.expectedSequence.map({ sequence in
                  guard let id = saved.pending?.target else { return false }
                  return (saved.noteEditWatermarks?[id] ?? 0) < sequence &&
                      (saved.noteEditWatermarks?[id] != nil || (saved.noteEditWatermarks?.count ?? 0) < Self.capacity)
              }) != false,
              (saved.noteDispositions?.count ?? 0) <= Self.noteCapacity,
              saved.noteDispositions?.values.allSatisfy(\.valid) != false,
              saved.pending?.note.map({ saved.noteDispositions?[$0.draftID] == nil &&
                  (saved.noteDispositions?.count ?? 0) < Self.noteCapacity }) != false,
              saved.records.allSatisfy({ $0.key == $0.value.id && $0.value.valid }) else { throw Issue.damaged }
        return saved
    }

    func apply(_ page: CloudFavoritesPage, against before: Snapshot) throws -> Snapshot {
        try apply(page, against: before, startingFresh: false)
    }

    /// Commit the first response to an explicitly requested initial cursor.
    /// The stored checkpoint is not replaced until a valid page arrives.
    func restartSync(with page: CloudFavoritesPage, against before: Snapshot) throws -> Snapshot {
        guard !before.key.isEmpty else { throw Issue.invalidPage }
        return try apply(page, against: before, startingFresh: true)
    }

    private func apply(_ page: CloudFavoritesPage, against before: Snapshot, startingFresh: Bool) throws -> Snapshot {
        guard before.account == account, try load() == before else { throw Issue.changed }
        let requestedKey = startingFresh ? "" : before.key
        guard Self.validKey(page.key), page.changes.count <= 1024,
              page.changes.allSatisfy(\.valid),
              Set(page.changes.map(\.id)).count == page.changes.count,
              !page.more && page.changes.isEmpty || (!page.key.isEmpty && page.key != requestedKey),
              before.key.isEmpty || !page.key.isEmpty else { throw Issue.invalidPage }
        var next = before
        let trail = startingFresh ? [Self.cursorDigest("")] :
            (before.continuationDigests ?? [Self.cursorDigest(before.key)])
        let candidate = Self.cursorDigest(page.key)
        if page.key != requestedKey, trail.contains(candidate) {
            throw Issue.cursorLoop
        }
        if page.more {
            guard trail.count < Self.continuationCapacity else { throw Issue.continuationLimit }
            next.continuationDigests = trail + [candidate]
        } else {
            next.continuationDigests = nil
        }
        for incoming in page.changes {
            if let prior = next.records[incoming.id] {
                if prior.sequence > incoming.sequence { continue }
                if prior.sequence == incoming.sequence {
                    // An explicit tombstone wins a same-sequence late hydration.
                    if prior.deleted && !incoming.deleted { continue }
                    // Detail hydration may have recorded this version with
                    // a different type or timestamp. The explicit sync
                    // event is authoritative over that unproved tombstone.
                    if prior.deleted && incoming.deleted && incoming.syncDeletion == true && prior.syncDeletion != true {
                        next.records[incoming.id] = incoming
                        continue
                    }
                    if prior.deleted == incoming.deleted {
                        guard let merged = prior.mergingTagProjection(from: incoming) else { throw Issue.invalidPage }
                        next.records[incoming.id] = merged
                        continue
                    }
                }
            }
            next.records[incoming.id] = incoming
        }
        // Only an explicit tombstone from this page, merged at its own
        // newer sequence rather than ignored as stale, proves the goal.
        // This does not attribute the deletion to the submitted request.
        func hasIncomingDeletionProof(for target: CloudFavoriteDeleteBatch.Target) -> Bool {
            guard let incoming = page.changes.first(where: {
               $0.id == target.id && $0.deleted && $0.syncDeletion == true && $0.sequence > target.sequence
            }), let merged = next.records[target.id] else { return false }
            return merged.deleted && merged.syncDeletion == true && merged.sequence == incoming.sequence
        }
        if let target = before.pending?.singleDeleteTarget, hasIncomingDeletionProof(for: target) {
            next.pending = nil
        } else if let targets = before.pending?.batchDeleteSyncTargets,
                  targets.contains(where: hasIncomingDeletionProof(for:)),
                  next.confirmedBatchDeletionIDs(targets).count == targets.count {
            next.batchDeleteWatermarks = try Self.consuming(targets, from: next.batchDeleteWatermarks)
            next.pending = nil
        }
        guard next.records.count <= Self.capacity else { throw Issue.full }
        next.key = page.key
        next.more = page.more
        next.updated = .now
        try persist(next)
        return next
    }

    private static func cursorDigest(_ key: String) -> String {
        SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    private static func validContinuation(_ snapshot: Snapshot) -> Bool {
        guard let trail = snapshot.continuationDigests else { return true }
        return snapshot.more && (2...continuationCapacity).contains(trail.count) &&
            trail.last == cursorDigest(snapshot.key) &&
            trail.allSatisfy { digest in digest.utf8.count == 64 && digest.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) } } &&
            Set(trail).count == trail.count
    }

    func applyTagIndex(_ page: CloudFavoriteTagIndex, targets: [CloudFavoriteTagIndex.Target],
                       against before: Snapshot) throws -> Snapshot {
        guard before.account == account, try load() == before else { throw Issue.changed }
        guard page.matches(targets) else { throw Issue.invalidPage }
        var next = before
        for entry in page.entries {
            guard var item = next.records[entry.id], !item.deleted, item.sequence == entry.sequence
            else { throw Issue.changed }
            guard entry.inspected else { continue }
            if item.tagIndexed == true {
                // An older reread never erases or contradicts known tags.
                if let known = item.tags, let refreshed = entry.tags, known != refreshed { throw Issue.invalidPage }
            }
            item.tagIndexed = true
            item.tags = item.tags ?? entry.tags
            guard item.mergeDateProjection(inspected: entry.creationIndexed, createdAt: entry.createdAt,
                                           fallback: entry.dateFallsBackToUpdate),
                  item.valid else { throw Issue.invalidPage }
            next.records[entry.id] = item
        }
        if next != before { try persist(next) }
        return next
    }

    func knownChatFavorite(serverID: UInt64, type: Int32, peer: String, sender: String?,
                           outgoing: Bool) throws -> CloudFavoriteChatTouch? {
        let snapshot = try load()
        guard snapshot.pending == nil else { throw Issue.pendingWrite }
        guard let previous = snapshot.chatVisualDispositions?[serverID] else { return nil }
        // An unknown or merely acknowledged result must never turn into
        // permission to refresh or create a second copy.
        guard let id = previous.favoriteID, let row = snapshot.records[id],
              let revision = row.mediaSummary?.revision else { throw Issue.changed }
        let version = CloudFavoriteVersion(id: id, sequence: row.sequence, revision: revision)
        let chat = CloudFavoriteChatTouch(account: account, version: version, serverID: serverID, type: type,
                                          peer: peer, sender: sender, outgoing: outgoing)
        guard snapshot.permitsOfferedWrite(.touchChat(chat)) else { throw Issue.changed }
        return chat
    }

    func ensureChatEligible(_ serverID: UInt64) throws {
        let snapshot = try load()
        guard snapshot.pending == nil else { throw Issue.pendingWrite }
        guard serverID > 0, snapshot.chatVisualDispositions?[serverID] == nil else { throw Issue.changed }
        guard (snapshot.chatVisualDispositions?.count ?? 0) < Self.capacity else { throw Issue.full }
    }

    func beginCatalog(_ catalog: CloudFavoriteCatalog, item: CloudFavoriteTagIndex.Target?,
                      change: CloudFavoriteCatalog.Change) throws -> Review {
        var next = try load()
        guard next.pending == nil else { throw Issue.pendingWrite }
        guard catalog.item == item?.id, let target = catalog.target(for: change) else { throw Issue.invalidPage }
        if let item {
            guard let row = next.records[item.id], !row.deleted, row.sequence == item.sequence, item.sequence > 0,
                  row.kind?.isCloudOffered == true else { throw Issue.changed }
        }
        let review = Review(operation: UUID(), kind: "catalog_" + change.kind.rawValue, target: target)
        guard review.valid else { throw Issue.invalidPage }
        next.pending = review
        try persist(next)
        return review
    }

    func beginChatFavorite(_ serverID: UInt64, location: Bool, operation: UUID) throws -> Review {
        try ensureChatEligible(serverID)
        var next = try load()
        guard next.pending == nil, next.chatVisualDispositions?[serverID] == nil else { throw Issue.changed }
        let review = Review(operation: operation, kind: location ? "save_chat_location" : "save_chat_visual",
                            target: nil, chatVisualSourceID: serverID)
        guard review.valid else { throw Issue.invalidPage }
        next.pending = review
        try persist(next)
        return review
    }

    func beginNote(_ subject: NoteSubject, editing version: CloudFavoriteVersion?, media: Bool, operation: UUID = UUID()) throws -> Review {
        var next = try load()
        guard next.pending == nil else { throw Issue.pendingWrite }
        let review: Review
        if let version {
            guard version.valid, version.sequence < UInt32.max, let row = next.records[version.id],
                  row.kind == .note, !row.deleted, row.sequence == version.sequence,
                  (next.noteEditWatermarks?[version.id] ?? 0) < version.sequence,
                  next.noteEditWatermarks?[version.id] != nil || (next.noteEditWatermarks?.count ?? 0) < Self.capacity
            else { throw Issue.changed }
            review = Review(operation: operation, kind: media ? "edit_note_assets" : "edit_note",
                            target: version.id, expectedSequence: version.sequence)
        } else {
            guard next.noteDispositions?[subject.draftID] == nil else { throw Issue.changed }
            guard (next.noteDispositions?.count ?? 0) < Self.noteCapacity else { throw Issue.full }
            review = Review(operation: operation, kind: media ? "save_mixed_note" : "save_note",
                            target: nil, note: subject)
        }
        guard review.valid else { throw Issue.invalidPage }
        next.pending = review
        try persist(next)
        return review
    }

    func begin(_ command: CloudFavoriteCommand) throws -> Review {
        var next = try load()
        guard next.pending == nil else { throw Issue.pendingWrite }
        guard command.scopedAccount.map({ $0 == account }) ?? true else { throw Issue.changed }
        if case .touchChat = command, !next.permitsOfferedWrite(command) { throw Issue.changed }
        if let batch = command.batchDelete {
            guard batch.targets.allSatisfy({ $0.sequence < UInt32.max }) else { throw Issue.invalidPage }
            guard batch.targets.allSatisfy(next.canBatchDelete) else { throw Issue.changed }
            let marks = next.batchDeleteWatermarks ?? [:]
            let additions = batch.targets.lazy.filter { marks[$0.id] == nil }.count
            guard marks.count + additions <= Self.capacity else { throw Issue.full }
        }
        if let batch = command.batchTags {
            guard batch.targets.allSatisfy(next.canBatchTag) else { throw Issue.changed }
            let marks = next.batchTagWatermarks ?? [:]
            let additions = batch.targets.lazy.filter { marks[$0.id] == nil }.count
            guard marks.count + additions <= Self.capacity else { throw Issue.full }
        }
        let deleteSequence: UInt32?
        if case .delete(let id, let sequence) = command {
            // No UInt32 sequence can prove a newer deletion for this review.
            guard sequence < UInt32.max else { throw Issue.invalidPage }
            if let consumed = next.batchDeleteWatermarks?[id], sequence <= consumed { throw Issue.changed }
            deleteSequence = sequence
        }
        else { deleteSequence = nil }
        let review = Review(operation: UUID(), kind: command.kind, target: command.expectedID, note: nil,
                            expectedSequence: nil, deleteTargets: command.batchDelete?.targets,
                            tagTargets: command.batchTags?.targets, chatVisualSourceID: nil,
                            expectedDeleteSequence: deleteSequence,
                            verifiesBatchDeletion: command.batchDelete == nil ? nil : true)
        guard review.valid else { throw Issue.invalidPage }
        next.pending = review
        try persist(next)
        return review
    }

    func finish(_ review: Review) throws {
        guard review.catalogAction == nil, review.kind != "touch_chat", review.note == nil, review.expectedSequence == nil, review.deleteTargets == nil,
              review.tagTargets == nil, review.chatVisualSourceID == nil, review.expectedDeleteSequence == nil
        else { throw Issue.changed }
        try resolve(review, disposition: nil)
    }

    func finish(_ review: Review, receipt: CloudFavoriteReceipt, catalog: CloudFavoriteCatalog? = nil) throws {
        if review.kind == "touch_chat" && !receipt.onlyOutcomeAndID { throw Issue.invalidPage }
        if let action = review.catalogAction {
            guard let catalog, let id = review.target, review.valid,
                  catalog.valid(for: action.global ? nil : id), receipt.onlyOutcomeAndID else { throw Issue.invalidPage }
            let oldName = action.global ? catalog.rows.first(where: { $0.id == id })?.name : nil
            guard !action.global || oldName != nil else { throw Issue.invalidPage }
            switch receipt.outcome {
            case .needsReview: throw Issue.changed
            case .rejected, .notSubmitted:
                guard receipt.id == nil else { throw Issue.invalidPage }
                try resolve(review, disposition: nil)
            case .accepted:
                guard receipt.id == id else { throw Issue.invalidPage }
                try resolve(review, disposition: nil, invalidateCatalog: true, oldTagName: oldName)
            }
            return
        }
        guard receipt.outcome != .accepted || !receipt.saveRejectionCodePresent else { throw Issue.invalidPage }
        if let targets = review.tagTargets {
            guard review.valid, receipt.id == nil, receipt.deleteResults == nil else { throw Issue.invalidPage }
            switch receipt.outcome {
            case .needsReview:
                guard CloudFavoriteTagBatch.validUncertainty(receipt, targets: targets) else { throw Issue.invalidPage }
                throw Issue.changed
            case .rejected, .notSubmitted:
                guard receipt.tagResults == nil else { throw Issue.invalidPage }
                try resolve(review, disposition: nil)
            case .accepted:
                guard let results = receipt.tagResults, CloudFavoriteTagBatch.matches(results, targets: targets),
                      !results.contains(where: { $0.status == .needsReview }) else { throw Issue.invalidPage }
                let confirmed = Set(results.lazy.filter { $0.status == .confirmed }.map(\.id))
                try resolve(review, disposition: nil, consumedTags: targets.filter { confirmed.contains($0.id) })
            }
            return
        }
        guard receipt.tagResults == nil else { throw Issue.invalidPage }
        if let targets = review.deleteTargets {
            guard review.valid, receipt.id == nil else { throw Issue.invalidPage }
            switch receipt.outcome {
            case .needsReview:
                throw Issue.changed
            case .rejected, .notSubmitted:
                guard receipt.deleteResults == nil, review.batchDeleteAcknowledgedIDs == nil else { throw Issue.invalidPage }
                try resolve(review, disposition: nil)
            case .accepted:
                if review.verifiesBatchDeletion == true {
                    guard let results = receipt.orderedBatchDeletionResults(for: targets),
                          review.batchDeleteAcknowledgedIDs == nil else { throw Issue.invalidPage }
                    guard !results.contains(where: \.deleted) else { throw Issue.changed }
                    try resolve(review, disposition: nil)
                    return
                }
                guard let results = receipt.deleteResults,
                      CloudFavoriteDeleteBatch.matches(results, targets: targets)
                else { throw Issue.invalidPage }
                let deleted = Set(results.lazy.filter(\.deleted).map(\.id))
                try resolve(review, disposition: nil, consumedDeletes: targets.filter { deleted.contains($0.id) })
            }
            return
        }
        guard receipt.deleteResults == nil else { throw Issue.invalidPage }
        switch receipt.outcome {
        case .needsReview:
            throw Issue.changed
        case .rejected, .notSubmitted:
            guard receipt.id == nil, review.acknowledgedID == nil, review.deleteAcknowledged != true
            else { throw Issue.invalidPage }
            try resolve(review, disposition: nil)
        case .accepted:
            guard let id = receipt.id, id > 0,
                  review.target.map({ $0 == id }) ?? true,
                  review.acknowledgedID.map({ $0 == id }) ?? true else { throw Issue.invalidPage }
            guard review.singleDeleteTarget == nil else { throw Issue.changed }
            try resolve(review, disposition: review.note.map {
                .init(revision: $0.revision, favoriteID: id, acknowledgedID: nil)
            }, consumeNoteEdit: review.expectedSequence != nil,
                chatVisual: review.chatVisualSourceID.map { _ in .init(favoriteID: id, acknowledgedID: nil) })
        }
    }

    func recordBatchDeleteAcknowledgement(_ review: Review, receipt: CloudFavoriteReceipt) throws {
        guard review.valid, review.verifiesBatchDeletion == true, let targets = review.deleteTargets,
              let results = receipt.orderedBatchDeletionResults(for: targets) else { throw Issue.invalidPage }
        let accepted = results.filter(\.deleted).map(\.id)
        guard !accepted.isEmpty else { throw Issue.invalidPage }
        var next = try load()
        guard next.pending == review else { throw Issue.changed }
        if let existing = review.batchDeleteAcknowledgedIDs {
            guard existing == accepted else { throw Issue.invalidPage }
            return
        }
        next.pending?.batchDeleteAcknowledgedIDs = accepted
        try persist(next)
        guard try load().pending == next.pending else { throw Issue.changed }
    }

    func recordSingleDeleteAcknowledgement(_ review: Review, receipt: CloudFavoriteReceipt) throws {
        guard let target = review.singleDeleteTarget, receipt.acknowledgesSingleDeletion(of: target.id)
        else { throw Issue.invalidPage }
        var next = try load()
        guard next.pending == review else { throw Issue.changed }
        if review.deleteAcknowledged == true { return }
        next.pending?.deleteAcknowledged = true
        try persist(next)
        guard try load().pending == next.pending else { throw Issue.changed }
    }

    func retainAcknowledgedSaveID(_ review: Review, id: UInt32) throws {
        guard (review.note != nil || review.isInlineSave), id > 0,
              review.acknowledgedID.map({ $0 == id }) ?? true else {
            throw Issue.invalidPage
        }
        var next = try load()
        guard next.pending == review else { throw Issue.changed }
        next.pending?.acknowledgedID = id
        try persist(next)
    }

    /// Finish only the exact acknowledged save. Merely finding an item
    /// with the acknowledged ID is not a confirmation.
    func confirmFavoriteSaveReadback(_ review: Review, record: CloudFavoriteRecord) throws -> Bool {
        guard review.valid, review.note != nil || review.isInlineSave,
              let id = review.acknowledgedSaveID, record.id == id, record.valid, !record.deleted,
              record.verifiedFavoriteSaveOperation == CloudFavoriteCommand.operationToken(review.operation)
        else { return false }
        try finish(review, receipt: .init(outcome: .accepted, id: id))
        return true
    }

    func recordInlineSaveAcknowledgement(_ review: Review, receipt: CloudFavoriteReceipt) throws -> UInt32? {
        guard review.valid, let id = receipt.retainableInlineSaveAcknowledgement(for: review.kind) else { return nil }
        if let priorID = review.acknowledgedID {
            guard priorID == id else { throw Issue.invalidPage }
        } else {
            try retainAcknowledgedSaveID(review, id: id)
        }
        var expected = review
        expected.acknowledgedID = id
        guard try load().pending == expected else { throw Issue.changed }
        return id
    }

    func acknowledgeUncertainty(_ review: Review) throws {
        try resolve(review, disposition: review.note.map {
            .init(revision: $0.revision, favoriteID: nil, acknowledgedID: review.acknowledgedID)
        }, consumeNoteEdit: review.expectedSequence != nil,
                    consumedDeletes: review.batchDeleteSyncTargets ?? review.deleteTargets ?? [],
                    consumedTags: review.tagTargets ?? [],
                    invalidateCatalog: review.catalogAction != nil,
                    chatVisual: review.chatVisualSourceID.map { _ in .init(favoriteID: nil, acknowledgedID: review.acknowledgedID) })
    }

    private func resolve(_ review: Review, disposition: NoteDisposition?, consumeNoteEdit: Bool = false,
                         consumedDeletes: [CloudFavoriteDeleteBatch.Target] = [],
                         consumedTags: [CloudFavoriteTagBatch.Target] = [],
                         invalidateCatalog: Bool = false, oldTagName: String? = nil,
                         chatVisual: ChatVisualDisposition? = nil) throws {
        var next = try load()
        guard next.pending == review else { throw Issue.changed }
        if invalidateCatalog, let action = review.catalogAction {
            // Clear only derived tag data. On manual resolution do not assume
            // the old name survived a restart or that a write actually landed.
            for (id, var row) in next.records where !row.deleted && row.tagIndexed == true {
                if action.global {
                    if let oldTagName, row.tags?.contains(oldTagName) == false { continue }
                } else if id != review.target { continue }
                row.tags = nil
                row.tagIndexed = nil
                next.records[id] = row
            }
        }
        if let disposition, let draftID = review.note?.draftID {
            var notes = next.noteDispositions ?? [:]
            guard notes[draftID] == nil, notes.count < Self.noteCapacity else { throw Issue.changed }
            notes[draftID] = disposition
            next.noteDispositions = notes
        }
        if let chatVisual, let messageID = review.chatVisualSourceID {
            var dispositions = next.chatVisualDispositions ?? [:]
            guard chatVisual.valid, dispositions[messageID] == nil, dispositions.count < Self.capacity else { throw Issue.changed }
            dispositions[messageID] = chatVisual
            next.chatVisualDispositions = dispositions
        }
        if consumeNoteEdit {
            guard let id = review.target, let sequence = review.expectedSequence else { throw Issue.changed }
            var edits = next.noteEditWatermarks ?? [:]
            guard sequence > (edits[id] ?? 0), edits[id] != nil || edits.count < Self.capacity
            else { throw Issue.changed }
            edits[id] = sequence
            next.noteEditWatermarks = edits
        }
        if !consumedDeletes.isEmpty {
            next.batchDeleteWatermarks = try Self.consuming(consumedDeletes, from: next.batchDeleteWatermarks)
        }
        if !consumedTags.isEmpty {
            next.batchTagWatermarks = try Self.consuming(consumedTags, from: next.batchTagWatermarks)
        }
        next.pending = nil
        try persist(next)
    }

    private static func consuming(_ targets: [CloudFavoriteDeleteBatch.Target], from watermarks: [UInt32: UInt32]?) throws -> [UInt32: UInt32] {
        var marks = watermarks ?? [:]
        for target in targets {
            guard target.sequence > (marks[target.id] ?? 0),
                  marks[target.id] != nil || marks.count < Self.capacity else { throw Issue.changed }
            marks[target.id] = target.sequence
        }
        return marks
    }

    static func cacheSizeAllowed(_ bytes: Int, snapshot: Snapshot, encoder: JSONEncoder? = nil) -> Bool {
        guard bytes > 0, bytes <= maxBytes else { return false }
        var excess = bytes - baseMaxBytes
        if excess <= 0 { return true }
        let encoder = encoder ?? JSONEncoder()
        // Exempt only the added projection field itself. Extra title/tag/
        // other data cannot borrow unused capacity from a short projection.
        for record in snapshot.records.values {
            guard let projection = record.noteSearch else { continue }
            guard let encoded = try? encoder.encode(projection) else { return false }
            excess -= CloudFavoriteNoteSearchProjection.cacheFieldBytes + encoded.count
            if excess <= 0 { return true }
        }
        return false
    }

    private func persist(_ snapshot: Snapshot) throws {
        let encoder = JSONEncoder()
        let data = try encoder.encode(snapshot)
        guard Self.cacheSizeAllowed(data.count, snapshot: snapshot, encoder: encoder) else { throw Issue.full }
        let destination = try path()
        #if os(iOS)
        try data.write(to: destination, options: [.atomic, .completeFileProtection])
        #else
        try data.write(to: destination, options: .atomic)
        #endif
    }

    static func validKey(_ key: String) -> Bool {
        guard key.utf8.count <= 10_924, let bytes = Data(base64Encoded: key),
              bytes.count <= 8192 else { return false }
        return bytes.base64EncodedString() == key
    }

    private func path() throws -> URL {
        guard FavoriteContent.validIdentifier(account) else { throw Issue.damaged }
        let folder: URL
        if let directory {
            folder = directory
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        } else {
            let base = try FileManager.default.url(for: .applicationSupportDirectory, in: .userDomainMask,
                                                   appropriateFor: nil, create: true)
            let root = base.appendingPathComponent("CloudFavorites-v1", isDirectory: true)
            #if os(iOS)
            var protected = root
            try FileManager.default.createDirectory(at: protected, withIntermediateDirectories: true,
                                                     attributes: [.posixPermissions: 0o700,
                                                                  .protectionKey: FileProtectionType.complete])
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try protected.setResourceValues(values)
            folder = protected
            #else
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
            folder = root
            #endif
        }
        let token = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return folder.appendingPathComponent("cloud-" + token + ".json")
    }
}
