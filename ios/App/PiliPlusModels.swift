import Foundation
import Observation

// MARK: - PiliPlus Data Models

struct PiliVideoPage: Identifiable, Hashable, Codable, Sendable {
    var id: Int { cid }
    let cid: Int
    let page: Int
    let part: String
    let duration: Int
}

struct PiliVideoItem: Identifiable, Hashable, Codable, Sendable {
    var id: String { bvid.isEmpty ? "av\(aid)" : bvid }
    let aid: Int
    let bvid: String
    let cid: Int
    let title: String
    let desc: String
    let coverURL: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let durationSeconds: Int
    let viewCount: Int
    let danmakuCount: Int
    let likeCount: Int
    let coinCount: Int
    let favCount: Int
    let shareCount: Int
    let pubDate: TimeInterval
    let tname: String
    let rcmdReason: String
    let pages: [PiliVideoPage]

    var webURL: String {
        let mobile = PiliRuntimeConfigCache.shared.useMobileVideoPage
        let host = mobile ? "https://m.bilibili.com" : "https://www.bilibili.com"
        if !bvid.isEmpty {
            return "\(host)/video/\(bvid)/"
        }
        return "\(host)/video/av\(aid)/"
    }

    init(
        aid: Int,
        bvid: String,
        cid: Int = 0,
        title: String,
        desc: String = "",
        coverURL: String,
        authorName: String,
        authorMid: Int = 0,
        authorFace: String = "",
        durationSeconds: Int = 0,
        viewCount: Int = 0,
        danmakuCount: Int = 0,
        likeCount: Int = 0,
        coinCount: Int = 0,
        favCount: Int = 0,
        shareCount: Int = 0,
        pubDate: TimeInterval = 0,
        tname: String = "",
        rcmdReason: String = "",
        pages: [PiliVideoPage] = []
    ) {
        self.aid = aid
        self.bvid = bvid
        self.cid = cid
        self.title = title
        self.desc = desc
        self.coverURL = coverURL
        self.authorName = authorName
        self.authorMid = authorMid
        self.authorFace = authorFace
        self.durationSeconds = durationSeconds
        self.viewCount = viewCount
        self.danmakuCount = danmakuCount
        self.likeCount = likeCount
        self.coinCount = coinCount
        self.favCount = favCount
        self.shareCount = shareCount
        self.pubDate = pubDate
        self.tname = tname
        self.rcmdReason = rcmdReason
        self.pages = pages
    }
}

struct PiliVideoDetail: Sendable {
    var video: PiliVideoItem
    var followerCount: Int
    var tags: [String]
    var related: [PiliVideoItem]
    var liked: Bool
    var coined: Bool
    var favored: Bool
    var following: Bool
    var argueMsg: String = ""
}

struct PiliQualityOption: Identifiable, Hashable, Sendable {
    var id: Int { qn }
    let qn: Int
    let label: String
}

struct PiliPlayStream: Sendable {
    let url: URL
    let quality: Int
    let qualityLabel: String
    let availableQualities: [PiliQualityOption]
    let headers: [String: String]
    let isLiveHLS: Bool
}

struct PiliDanmakuItem: Identifiable, Hashable, Sendable {
    enum Mode: Int, Sendable {
        case scroll = 1
        case bottom = 4
        case top = 5
        case advanced = 7
    }

    let id: String
    let timeSeconds: Double
    let mode: Mode
    let fontSize: CGFloat
    let colorRGB: UInt32
    let text: String
    let rawDmid: Int64
    let userHash: String
    let pool: Int
    let weight: Int
    let colorful: Bool
    let isMine: Bool

    init(
        id: String,
        timeSeconds: Double,
        mode: Mode,
        fontSize: CGFloat,
        colorRGB: UInt32,
        text: String,
        rawDmid: Int64 = 0,
        userHash: String = "",
        pool: Int = 0,
        weight: Int = 0,
        colorful: Bool = false,
        isMine: Bool = false
    ) {
        self.id = id
        self.timeSeconds = timeSeconds
        self.mode = mode
        self.fontSize = fontSize
        self.colorRGB = colorRGB
        self.text = text
        self.rawDmid = rawDmid
        self.userHash = userHash
        self.pool = pool
        self.weight = weight
        self.colorful = colorful
        self.isMine = isMine
    }
}

struct PiliReplyPicture: Identifiable, Hashable, Sendable {
    var id: String { imgSrc }
    let imgSrc: String
    let imgWidth: Int
    let imgHeight: Int
}

struct PiliReplyItem: Identifiable, Hashable, Sendable {
    var id: Int64 { rpid }
    let rpid: Int64
    let oid: Int64
    let uname: String
    let mid: Int
    let avatar: String
    let message: String
    var likeCount: Int
    var liked: Bool
    let ctime: TimeInterval
    let location: String
    let subReplyCount: Int
    let subReplies: [PiliReplyItem]
    let pictures: [PiliReplyPicture]
    let isGoods: Bool
    var upLiked: Bool = false
    var memberLevel: Int = 0
    var medalName: String = ""
    var medalLevel: Int = 0
    var emoteMap: [String: String] = [:]

    init(
        rpid: Int64,
        oid: Int64,
        uname: String,
        mid: Int,
        avatar: String,
        message: String,
        likeCount: Int,
        liked: Bool,
        ctime: TimeInterval,
        location: String,
        subReplyCount: Int,
        subReplies: [PiliReplyItem],
        pictures: [PiliReplyPicture] = [],
        isGoods: Bool = false,
        upLiked: Bool = false,
        memberLevel: Int = 0,
        medalName: String = "",
        medalLevel: Int = 0,
        emoteMap: [String: String] = [:]
    ) {
        self.rpid = rpid
        self.oid = oid
        self.uname = uname
        self.mid = mid
        self.avatar = avatar
        self.message = message
        self.likeCount = likeCount
        self.liked = liked
        self.ctime = ctime
        self.location = location
        self.subReplyCount = subReplyCount
        self.subReplies = subReplies
        self.pictures = pictures
        self.isGoods = isGoods
        self.upLiked = upLiked
        self.memberLevel = memberLevel
        self.medalName = medalName
        self.medalLevel = medalLevel
        self.emoteMap = emoteMap
    }
}

struct PiliSearchHotItem: Identifiable, Hashable, Sendable {
    var id: String { keyword }
    let keyword: String
    let showName: String
    let iconURL: String?
}

struct PiliSearchUserItem: Identifiable, Hashable, Sendable {
    var id: Int { mid }
    let mid: Int
    let uname: String
    let sign: String
    let avatar: String
    let fans: Int
    let videos: Int
    var isFollowed: Bool
}

struct PiliUserProfile: Sendable {
    let mid: Int
    let name: String
    let face: String
    let sign: String
    let level: Int
    let vipLabel: String
    var followerCount: Int
    var followingCount: Int
    var isFollowing: Bool
}

struct PiliDynamicOrigSummary: Hashable, Sendable {
    let idStr: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let text: String
    let images: [String]
    let video: PiliVideoItem?
}

struct PiliDynamicItem: Identifiable, Hashable, Sendable {
    var id: String { idStr }
    let idStr: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let pubAction: String
    let pubTime: String
    let text: String
    let video: PiliVideoItem?
    let images: [String]
    let commentCount: Int
    let likeCount: Int
    let isGoods: Bool
    let opusID: String
    let hasLivePhoto: Bool
    var argueMsg: String = ""
    var voteID: Int = 0
    var voteTitle: String = ""
    var reserveSID: Int = 0
    var reserveTitle: String = ""
    var reserveCount: Int = 0
    var isReserved: Bool = false
    var liveRoomID: Int = 0
    var liveTitle: String = ""
    var origDynamic: PiliDynamicOrigSummary? = nil
    var isPrivateOnly: Bool = false

    init(
        idStr: String,
        authorName: String,
        authorMid: Int,
        authorFace: String,
        pubAction: String,
        pubTime: String,
        text: String,
        video: PiliVideoItem?,
        images: [String],
        commentCount: Int,
        likeCount: Int,
        isGoods: Bool = false,
        opusID: String = "",
        hasLivePhoto: Bool = false,
        argueMsg: String = "",
        voteID: Int = 0,
        voteTitle: String = "",
        reserveSID: Int = 0,
        reserveTitle: String = "",
        reserveCount: Int = 0,
        isReserved: Bool = false,
        liveRoomID: Int = 0,
        liveTitle: String = "",
        origDynamic: PiliDynamicOrigSummary? = nil,
        isPrivateOnly: Bool = false
    ) {
        self.idStr = idStr
        self.authorName = authorName
        self.authorMid = authorMid
        self.authorFace = authorFace
        self.pubAction = pubAction
        self.pubTime = pubTime
        self.text = text
        self.video = video
        self.images = images
        self.commentCount = commentCount
        self.likeCount = likeCount
        self.isGoods = isGoods
        self.opusID = opusID
        self.hasLivePhoto = hasLivePhoto
        self.argueMsg = argueMsg
        self.voteID = voteID
        self.voteTitle = voteTitle
        self.reserveSID = reserveSID
        self.reserveTitle = reserveTitle
        self.reserveCount = reserveCount
        self.isReserved = isReserved
        self.liveRoomID = liveRoomID
        self.liveTitle = liveTitle
        self.origDynamic = origDynamic
        self.isPrivateOnly = isPrivateOnly
    }
}

struct PiliLiveRoomItem: Identifiable, Hashable, Sendable {
    var id: Int { roomid }
    let roomid: Int
    let uid: Int
    let title: String
    let uname: String
    let face: String
    let coverURL: String
    let areaName: String
    let parentAreaName: String
    let online: Int

    var webURL: String {
        "https://live.bilibili.com/\(roomid)"
    }
}

struct PiliBangumiItem: Identifiable, Hashable, Sendable {
    var id: Int { seasonId }
    let seasonId: Int
    let title: String
    let coverURL: String
    let badge: String
    let newEpDesc: String
    let score: String
    let viewCount: Int
    let firstAid: Int
    let firstBvid: String
    let firstCid: Int
}

struct PiliFavFolder: Identifiable, Hashable, Sendable {
    var id: Int64 { mediaId }
    let mediaId: Int64
    let title: String
    let mediaCount: Int
    var hasVideo: Bool
}

struct PiliHistoryItem: Identifiable, Hashable, Sendable {
    var id: String { "\(video.id)_\(Int(viewAt))" }
    let video: PiliVideoItem
    let progressSeconds: Int
    let viewAt: TimeInterval
    let deviceType: Int

    init(video: PiliVideoItem, progressSeconds: Int, viewAt: TimeInterval, deviceType: Int = 2) {
        self.video = video
        self.progressSeconds = progressSeconds
        self.viewAt = viewAt
        self.deviceType = deviceType
    }
}

struct PiliAccountSession: Codable, Equatable, Sendable {
    let mid: Int
    let uname: String
    let face: String
    let level: Int
    let vipStatus: Int
    let coinCount: Double
    let isLogin: Bool
}

enum PiliFeedCategory: String, CaseIterable, Identifiable {
    case recommend = "推荐"
    case hot = "热门"
    case ranking = "排行"
    case live = "直播"
    case bangumi = "番剧"

    var id: String { rawValue }
}

enum PiliRankingPartition: Int, CaseIterable, Identifiable {
    case all = 0
    case douga = 1
    case music = 3
    case game = 4
    case knowledge = 36
    case tech = 188
    case life = 160
    case food = 211
    case kichiku = 119
    case cinephile = 181

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .all: "全站"
        case .douga: "动画"
        case .music: "音乐"
        case .game: "游戏"
        case .knowledge: "知识"
        case .tech: "科技"
        case .life: "生活"
        case .food: "美食"
        case .kichiku: "鬼畜"
        case .cinephile: "影视"
        }
    }
}

enum PiliDynamicCategory: String, CaseIterable, Identifiable {
    case all = "all"
    case video = "video"
    case pgc = "pgc"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .all: "全部"
        case .video: "投稿"
        case .pgc: "番剧"
        }
    }
}

enum PiliSearchTab: String, CaseIterable, Identifiable {
    case all = "all"
    case video = "video"
    case user = "bili_user"
    case live = "live_room"
    case bangumi = "media_bangumi"
    case article = "article"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .all: "综合"
        case .video: "视频"
        case .user: "UP主"
        case .live: "直播"
        case .bangumi: "番剧"
        case .article: "专栏"
        }
    }
}

// MARK: - Formatting Helpers

enum PiliFormat {
    static func count(_ value: Int) -> String {
        if value >= 100_000_000 {
            return String(format: "%.1f亿", Double(value) / 100_000_000.0)
        }
        if value >= 10_000 {
            return String(format: "%.1f万", Double(value) / 10_000.0)
        }
        return "\(max(0, value))"
    }

    static func duration(_ seconds: Int) -> String {
        let clamped = max(0, seconds)
        let h = clamped / 3600
        let m = (clamped % 3600) / 60
        let s = clamped % 60
        if h > 0 {
            return String(format: "%d:%02d:%02d", h, m, s)
        }
        return String(format: "%02d:%02d", m, s)
    }

    static func relativeDate(_ timestamp: TimeInterval) -> String {
        guard timestamp > 0 else { return "" }
        let date = Date(timeIntervalSince1970: timestamp)
        let diff = Date().timeIntervalSince(date)
        if diff < 60 { return "刚刚" }
        if diff < 3600 { return "\(Int(diff / 60))分钟前" }
        if diff < 86400 { return "\(Int(diff / 3600))小时前" }
        if diff < 86400 * 7 { return "\(Int(diff / 86400))天前" }
        let cal = Calendar.current
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "zh_CN")
        fmt.dateFormat = cal.component(.year, from: date) == cal.component(.year, from: Date())
            ? "M-d"
            : "yyyy-M-d"
        return fmt.string(from: date)
    }

    static func httpsURL(_ raw: String, stripResizeSuffix: Bool = false) -> String {
        var value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if value.hasPrefix("//") {
            value = "https:" + value
        } else if value.hasPrefix("http://") {
            value = "https://" + value.dropFirst("http://".count)
        }
        if stripResizeSuffix, let atRange = value.range(of: "@") {
            let tail = value[atRange.lowerBound...]
            if tail.contains(".webp") || tail.contains(".avif") || tail.contains("w_") || tail.contains("h_") {
                value = String(value[..<atRange.lowerBound])
            }
        }
        return value
    }

    static func stripHTMLTags(_ raw: String) -> String {
        guard raw.contains("<") || raw.contains("&") else { return raw }
        var out = raw.replacingOccurrences(of: "<[^>]+>", with: "", options: .regularExpression)
        out = out.replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
        return out
    }

    static func safeShareText(_ raw: String, max: Int = 900) -> String {
        let stripped = stripHTMLTags(raw)
        let filteredScalars = stripped.unicodeScalars.filter { scalar in
            if scalar.properties.generalCategory == .control && scalar != "\n" && scalar != "\t" {
                return false
            }
            if [0x061c, 0x200e, 0x200f].contains(scalar.value) { return false }
            if (0x202a...0x202e).contains(scalar.value) || (0x2066...0x2069).contains(scalar.value) {
                return false
            }
            return true
        }
        var result = String(String.UnicodeScalarView(filteredScalars))
            .trimmingCharacters(in: .whitespacesAndNewlines)
        while result.utf8.count > max, !result.isEmpty {
            result.removeLast()
        }
        return result
    }
}

// MARK: - WeChat Quick Share Contact Groups

struct PiliQuickShareGroup: Identifiable, Codable, Equatable, Sendable {
    let id: UUID
    var name: String
    var symbol: String
    var memberIDs: [String]
    var isDefault: Bool
    let createdAt: Date
    var updatedAt: Date

    static let symbolChoices = [
        "paperplane.fill",
        "person.3.fill",
        "star.fill",
        "flame.fill",
        "tv.fill",
        "gamecontroller.fill",
        "heart.fill",
        "bookmark.fill",
    ]
}

struct PiliQuickShareRecord: Identifiable, Codable, Equatable, Sendable {
    let id: UUID
    let videoTitle: String
    let bvid: String
    let targetLabel: String
    let successCount: Int
    let totalCount: Int
    let sentAt: Date
}

@MainActor
@Observable
final class PiliQuickShareGroupStore {
    static let shared = PiliQuickShareGroupStore()

    private(set) var groups: [PiliQuickShareGroup] = []
    private(set) var recentRecords: [PiliQuickShareRecord] = []
    private(set) var activeAccountKey: String = "default"

    private let defaults = UserDefaults.standard
    private let keyPrefix = "litetalk.piliplus.quickshare."

    var defaultGroup: PiliQuickShareGroup? {
        groups.first(where: \.isDefault) ?? groups.first
    }

    private init() {
        load(for: activeAccountKey)
    }

    func switchAccount(_ account: String?) {
        let normalized = (account ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let key = normalized.isEmpty ? "default" : normalized
        guard key != activeAccountKey else { return }
        activeAccountKey = key
        load(for: key)
    }

    @discardableResult
    func addGroup(name: String, symbol: String, memberIDs: [String], isDefault: Bool) -> PiliQuickShareGroup? {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanMembers = deduplicatedMembers(memberIDs)
        guard !cleanName.isEmpty, !cleanMembers.isEmpty else { return nil }
        let now = Date()
        let makeDefault = isDefault || groups.isEmpty
        if makeDefault {
            for idx in groups.indices {
                groups[idx].isDefault = false
            }
        }
        let created = PiliQuickShareGroup(
            id: UUID(),
            name: cleanName,
            symbol: symbol.isEmpty ? "paperplane.fill" : symbol,
            memberIDs: cleanMembers,
            isDefault: makeDefault,
            createdAt: now,
            updatedAt: now
        )
        groups.insert(created, at: 0)
        save()
        return created
    }

    func updateGroup(_ updated: PiliQuickShareGroup) {
        guard let idx = groups.firstIndex(where: { $0.id == updated.id }) else { return }
        let cleanName = updated.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanMembers = deduplicatedMembers(updated.memberIDs)
        guard !cleanName.isEmpty, !cleanMembers.isEmpty else { return }
        var copy = updated
        copy.name = cleanName
        copy.memberIDs = cleanMembers
        copy.updatedAt = Date()
        if copy.isDefault {
            for i in groups.indices { groups[i].isDefault = false }
        }
        groups[idx] = copy
        ensureDefaultIfNeeded()
        save()
    }

    func deleteGroup(id: UUID) {
        groups.removeAll { $0.id == id }
        ensureDefaultIfNeeded()
        save()
    }

    func setDefault(id: UUID) {
        guard groups.contains(where: { $0.id == id }) else { return }
        for idx in groups.indices {
            groups[idx].isDefault = (groups[idx].id == id)
            groups[idx].updatedAt = Date()
        }
        save()
    }

    func recordShare(videoTitle: String, bvid: String, targetLabel: String, successCount: Int, totalCount: Int) {
        let rec = PiliQuickShareRecord(
            id: UUID(),
            videoTitle: videoTitle,
            bvid: bvid,
            targetLabel: targetLabel,
            successCount: successCount,
            totalCount: totalCount,
            sentAt: Date()
        )
        recentRecords.insert(rec, at: 0)
        if recentRecords.count > 30 {
            recentRecords = Array(recentRecords.prefix(30))
        }
        save()
    }

    private func deduplicatedMembers(_ ids: [String]) -> [String] {
        var seen = Set<String>()
        var result: [String] = []
        for raw in ids {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty, seen.insert(trimmed).inserted {
                result.append(trimmed)
            }
        }
        return result
    }

    private func ensureDefaultIfNeeded() {
        if !groups.isEmpty && !groups.contains(where: \.isDefault) {
            groups[0].isDefault = true
        }
    }

    private struct StorageEnvelope: Codable {
        let groups: [PiliQuickShareGroup]
        let records: [PiliQuickShareRecord]
    }

    private func load(for accountKey: String) {
        let key = keyPrefix + accountKey
        guard let data = defaults.data(forKey: key),
              let envelope = try? JSONDecoder().decode(StorageEnvelope.self, from: data) else {
            groups = []
            recentRecords = []
            return
        }
        groups = envelope.groups
        recentRecords = envelope.records
        ensureDefaultIfNeeded()
    }

    private func save() {
        let key = keyPrefix + activeAccountKey
        let envelope = StorageEnvelope(groups: groups, records: recentRecords)
        if let data = try? JSONEncoder().encode(envelope) {
            defaults.set(data, forKey: key)
        }
    }
}
