import Foundation
import Observation

// MARK: - Diagnostic Log Store (log_table)

struct PiliLogEntry: Identifiable, Hashable, Codable, Sendable {
    enum Level: String, Codable, CaseIterable, Sendable {
        case info = "INFO"
        case warn = "WARN"
        case error = "ERROR"
    }

    let id: UUID
    let timestamp: Date
    let level: Level
    let category: String
    let message: String

    init(level: Level = .info, category: String, message: String) {
        self.id = UUID()
        self.timestamp = Date()
        self.level = level
        self.category = category
        self.message = message
    }
}

@MainActor
@Observable
final class PiliLogStore {
    static let shared = PiliLogStore()

    private(set) var entries: [PiliLogEntry] = []
    private let maxEntries = 300

    private init() {}

    func log(_ level: PiliLogEntry.Level = .info, category: String, _ message: String) {
        entries.insert(PiliLogEntry(level: level, category: category, message: message), at: 0)
        if entries.count > maxEntries {
            entries.removeLast(entries.count - maxEntries)
        }
    }

    func clear() {
        entries.removeAll()
    }

    func exportText() -> String {
        let df = ISO8601DateFormatter()
        return entries.reversed().map { item in
            "[\(df.string(from: item.timestamp))] [\(item.level.rawValue)] [\(item.category)] \(item.message)"
        }.joined(separator: "\n")
    }
}

// MARK: - Danmaku Block Rules

struct PiliDanmakuBlockRule: Identifiable, Codable, Hashable, Sendable {
    enum Kind: Int, Codable, CaseIterable, Sendable {
        case keyword = 0
        case regex = 1
        case userHash = 2

        var title: String {
            switch self {
            case .keyword: "关键词"
            case .regex: "正则"
            case .userHash: "用户"
            }
        }
    }

    var id: String
    var kind: Kind
    var filter: String
    var comment: String

    init(id: String = UUID().uuidString, kind: Kind, filter: String, comment: String = "") {
        self.id = id
        self.kind = kind
        self.filter = filter
        self.comment = comment
    }
}

// MARK: - SponsorBlock Settings

enum PiliSponsorAction: String, Codable, CaseIterable, Sendable {
    case autoSkip = "autoSkip"
    case manualSkip = "manualSkip"
    case showOnly = "showOnly"
    case ignore = "ignore"

    var title: String {
        switch self {
        case .autoSkip: "自动跳过"
        case .manualSkip: "显示跳过按钮"
        case .showOnly: "仅进度条标记"
        case .ignore: "忽略"
        }
    }
}

enum PiliSponsorCategory: String, Codable, CaseIterable, Identifiable, Sendable {
    case sponsor
    case selfpromo
    case interaction
    case intro
    case outro
    case preview
    case musicOfftopic = "music_offtopic"
    case poiHighlight = "poi_highlight"
    case filler

    var id: String { rawValue }

    var title: String {
        switch self {
        case .sponsor: "恰饭推广"
        case .selfpromo: "无偿自我推广"
        case .interaction: "三连/订阅提醒"
        case .intro: "片头/过场"
        case .outro: "片尾/鸣谢"
        case .preview: "预告/回顾"
        case .musicOfftopic: "非音乐片段"
        case .poiHighlight: "精彩时刻/跳转点"
        case .filler: "闲聊灌水"
        }
    }

    var colorHex: UInt32 {
        switch self {
        case .sponsor: 0x00D400
        case .selfpromo: 0xFFFF00
        case .interaction: 0xCC00FF
        case .intro: 0x00FFFF
        case .outro: 0x0202ED
        case .preview: 0x008FD6
        case .musicOfftopic: 0xFF9900
        case .poiHighlight: 0xFF1684
        case .filler: 0x7300FF
        }
    }
}

// MARK: - Video Codec & Audio Quality

enum PiliVideoCodec: Int, Codable, CaseIterable, Identifiable, Sendable {
    case avc = 7
    case hevc = 12
    case av1 = 13

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .avc: "AVC / H.264（兼容性最佳）"
        case .hevc: "HEVC / H.265（高画质省流）"
        case .av1: "AV1（硬件支持优先）"
        }
    }

    var shortTitle: String {
        switch self {
        case .avc: "AVC"
        case .hevc: "HEVC"
        case .av1: "AV1"
        }
    }
}

enum PiliAudioQualityOption: Int, Codable, CaseIterable, Identifiable, Sendable {
    case dolby = 30250
    case hiRes = 30251
    case k192 = 30280
    case k132 = 30232
    case k64 = 30216

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .dolby: "杜比全景声"
        case .hiRes: "Hi-Res 无损"
        case .k192: "192K 高品质"
        case .k132: "132K 标准"
        case .k64: "64K 省流"
        }
    }
}

// MARK: - Persistent Settings Store + WebDAV Backup Payload

struct PiliSettingsSnapshot: Codable, Equatable, Sendable {
    var preferDASH: Bool = true
    var defaultQuality: Int = 80
    var preferredCodecRaw: Int = PiliVideoCodec.hevc.rawValue
    var preferredAudioQualityRaw: Int = PiliAudioQualityOption.k192.rawValue
    var defaultRate: Float = 1.0
    var autoPlay: Bool = true
    var backgroundAudioEnabled: Bool = true
    var autoPiPEnabled: Bool = true
    var skipBangumiOPED: Bool = false
    var audioOnlyDefault: Bool = false
    var enableSuperResolution: Bool = false
    var enableLoudnorm: Bool = false
    var fullscreenDanmakuFontScale: Double = 1.15
    var danmakuStrokeEnabled: Bool = true
    var showHighEnergyCurve: Bool = true

    var sponsorBlockEnabled: Bool = true
    var sponsorBlockServer: String = "https://bsb.prts.cc"
    var sponsorActions: [String: String] = [
        "sponsor": "autoSkip",
        "selfpromo": "manualSkip",
        "interaction": "manualSkip",
        "intro": "manualSkip",
        "outro": "manualSkip",
        "preview": "showOnly",
        "music_offtopic": "showOnly",
        "poi_highlight": "manualSkip",
        "filler": "ignore",
    ]

    var danmakuEnabled: Bool = true
    var danmakuFontScale: Double = 1.0
    var danmakuOpacity: Double = 0.9
    var danmakuDisplayArea: Double = 0.55
    var danmakuSpeed: Double = 6.5
    var danmakuMergeDuplicates: Bool = true
    var danmakuColorfulEnabled: Bool = true
    var danmakuBlockScroll: Bool = false
    var danmakuBlockTop: Bool = false
    var danmakuBlockBottom: Bool = false
    var danmakuBlockColor: Bool = false
    var danmakuBlockGuest: Bool = false
    var localDanmakuRules: [PiliDanmakuBlockRule] = []

    var subtitleEnabled: Bool = true
    var subtitleFontSize: Double = 15
    var subtitleBgOpacity: Double = 0.55

    var filterBlacklistedUPs: Bool = true
    var hideGoodsDynamics: Bool = false
    var hideGoodsComments: Bool = false
    var blockedTitleKeywords: [String] = []
    var blockedUPNames: [String] = []
    var minVideoDuration: Int = 0
    var minViewCount: Int = 0
    var homeCategoryOrder: [String] = PiliFeedCategory.allCases.map(\.rawValue)

    var webdavURL: String = ""
    var webdavUser: String = ""
    var webdavPassword: String = ""
    var webdavPath: String = "PiliPlus/piliplus_settings.json"
}

@MainActor
@Observable
final class PiliPlusSettingsStore {
    static let shared = PiliPlusSettingsStore()

    private let key = "litetalk.piliplus.settings.v2"
    var blacklistedUIDs: Set<Int> = []
    var snapshot: PiliSettingsSnapshot {
        didSet { save() }
    }

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode(PiliSettingsSnapshot.self, from: data) {
            self.snapshot = decoded
        } else {
            var initial = PiliSettingsSnapshot()
            initial.defaultQuality = PiliPlusCredentialStore.shared.preferredQuality
            initial.danmakuEnabled = PiliPlusCredentialStore.shared.danmakuEnabled
            self.snapshot = initial
        }
    }

    private func save() {
        PiliPlusCredentialStore.shared.preferredQuality = snapshot.defaultQuality
        PiliPlusCredentialStore.shared.danmakuEnabled = snapshot.danmakuEnabled
        if let data = try? JSONEncoder().encode(snapshot) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }

    var preferredCodec: PiliVideoCodec {
        get { PiliVideoCodec(rawValue: snapshot.preferredCodecRaw) ?? .hevc }
        set { snapshot.preferredCodecRaw = newValue.rawValue }
    }

    var preferredAudioQuality: PiliAudioQualityOption {
        get { PiliAudioQualityOption(rawValue: snapshot.preferredAudioQualityRaw) ?? .k192 }
        set { snapshot.preferredAudioQualityRaw = newValue.rawValue }
    }

    var orderedHomeCategories: [PiliFeedCategory] {
        var list = snapshot.homeCategoryOrder.compactMap(PiliFeedCategory.init(rawValue:))
        for cat in PiliFeedCategory.allCases where !list.contains(cat) {
            list.append(cat)
        }
        return list
    }

    func action(for category: PiliSponsorCategory) -> PiliSponsorAction {
        guard let raw = snapshot.sponsorActions[category.rawValue],
              let act = PiliSponsorAction(rawValue: raw) else {
            return .manualSkip
        }
        return act
    }

    func setAction(_ action: PiliSponsorAction, for category: PiliSponsorCategory) {
        snapshot.sponsorActions[category.rawValue] = action.rawValue
    }

    func shouldFilterVideo(_ item: PiliVideoItem) -> Bool {
        if snapshot.filterBlacklistedUPs, item.authorMid > 0, blacklistedUIDs.contains(item.authorMid) {
            return true
        }
        if snapshot.minVideoDuration > 0, item.durationSeconds > 0, item.durationSeconds < snapshot.minVideoDuration {
            return true
        }
        if snapshot.minViewCount > 0, item.viewCount > 0, item.viewCount < snapshot.minViewCount {
            return true
        }
        if !snapshot.blockedUPNames.isEmpty {
            let name = item.authorName.lowercased()
            if snapshot.blockedUPNames.contains(where: { !$0.isEmpty && name.contains($0.lowercased()) }) {
                return true
            }
        }
        if !snapshot.blockedTitleKeywords.isEmpty {
            let title = item.title.lowercased()
            if snapshot.blockedTitleKeywords.contains(where: { !$0.isEmpty && title.contains($0.lowercased()) }) {
                return true
            }
        }
        return false
    }

    func exportJSONData() throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(snapshot)
    }

    func importJSONData(_ data: Data) throws {
        let decoded = try JSONDecoder().decode(PiliSettingsSnapshot.self, from: data)
        snapshot = decoded
    }

    func resetDefaults() {
        snapshot = PiliSettingsSnapshot()
    }
}

// MARK: - Multi-Account Store

struct PiliSavedAccount: Identifiable, Codable, Equatable, Sendable {
    var id: Int { mid }
    let mid: Int
    var uname: String
    var face: String
    var level: Int
    var vipStatus: Int
    var credentials: PiliCredentials
    var updatedAt: Date
}

@MainActor
@Observable
final class PiliMultiAccountStore {
    static let shared = PiliMultiAccountStore()

    private let key = "litetalk.piliplus.accounts.v1"
    private(set) var accounts: [PiliSavedAccount] = []

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([PiliSavedAccount].self, from: data) {
            self.accounts = decoded
        }
    }

    func saveCurrent(session: PiliAccountSession, credentials: PiliCredentials) {
        guard session.mid > 0, credentials.isLoggedIn else { return }
        let entry = PiliSavedAccount(
            mid: session.mid,
            uname: session.uname,
            face: session.face,
            level: session.level,
            vipStatus: session.vipStatus,
            credentials: credentials,
            updatedAt: Date()
        )
        if let idx = accounts.firstIndex(where: { $0.mid == session.mid }) {
            accounts[idx] = entry
        } else {
            accounts.insert(entry, at: 0)
        }
        persist()
    }

    func remove(mid: Int) {
        accounts.removeAll { $0.mid == mid }
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(accounts) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: - Extended Playback, DASH, Subtitle, SponsorBlock Models

struct PiliDashTrack: Identifiable, Hashable, Sendable {
    var id: String { "\(trackID)_\(codecID)_\(bandwidth)" }
    let trackID: Int
    let baseURL: String
    let backupURLs: [String]
    let bandwidth: Int
    let codecs: String
    let codecID: Int
    let mimeType: String
    let width: Int
    let height: Int
    let frameRate: String
    let initRange: String
    let indexRange: String
}

struct PiliDashBundle: Sendable {
    let quality: Int
    var qualityLabel: String
    let availableQualities: [PiliQualityOption]
    let videoTracks: [PiliDashTrack]
    let audioTracks: [PiliDashTrack]
    let dolbyAudioTrack: PiliDashTrack?
    let flacAudioTrack: PiliDashTrack?
    let selectedVideo: PiliDashTrack
    let selectedAudio: PiliDashTrack?
    let headers: [String: String]
}

struct PiliSubtitleTrack: Identifiable, Hashable, Sendable {
    let id: String
    let lan: String
    let lanDoc: String
    let subtitleURL: String
    let isAI: Bool
}

struct PiliSubtitleCue: Identifiable, Hashable, Sendable {
    var id: String { "\(from)_\(to)" }
    let from: Double
    let to: Double
    let content: String
}

struct PiliVideoChapter: Identifiable, Hashable, Sendable {
    var id: String { "\(from)_\(title)" }
    let title: String
    let from: Double
    let to: Double
    let imgURL: String
}

struct PiliVideoshotData: Sendable {
    let pvDataURL: String
    let imgXLen: Int
    let imgYLen: Int
    let imgXSize: Int
    let imgYSize: Int
    let images: [String]
    let indices: [Int]

    func frameLocation(at seconds: Double) -> (imageURL: String, row: Int, col: Int)? {
        guard !images.isEmpty else { return nil }
        let idx: Int
        if indices.isEmpty {
            idx = max(0, Int(seconds / 5))
        } else {
            idx = max(0, (indices.lastIndex(where: { Double($0) <= seconds }) ?? 0))
        }
        let perImage = max(1, imgXLen * imgYLen)
        let imageIdx = min(images.count - 1, idx / perImage)
        let local = idx % perImage
        let row = local / max(1, imgXLen)
        let col = local % max(1, imgXLen)
        return (images[imageIdx], row, col)
    }
}

struct PiliAISummarySection: Identifiable, Hashable, Sendable {
    var id: String { "\(timestamp)_\(content)" }
    let timestamp: Double
    let content: String
}

struct PiliAISummaryOutline: Identifiable, Hashable, Sendable {
    var id: String { "\(timestamp)_\(title)" }
    let title: String
    let timestamp: Double
    let partOutline: [PiliAISummarySection]
}

struct PiliAISummary: Sendable {
    let summary: String
    let outlines: [PiliAISummaryOutline]
}

struct PiliVideoStaff: Identifiable, Hashable, Sendable {
    var id: Int { mid }
    let mid: Int
    let title: String
    let name: String
    let face: String
    let follower: Int
}

struct PiliUGCSeasonEpisode: Identifiable, Hashable, Sendable {
    var id: Int { aid }
    let aid: Int
    let cid: Int
    let bvid: String
    let title: String
    let duration: Int
    let coverURL: String
}

struct PiliUGCSeason: Identifiable, Hashable, Sendable {
    let id: Int
    let title: String
    let mid: Int
    let coverURL: String
    let intro: String
    let epCount: Int
    var isSubscribed: Bool
    let episodes: [PiliUGCSeasonEpisode]
}

struct PiliInteractiveChoice: Identifiable, Hashable, Sendable {
    let id: Int64
    let cid: Int
    let option: String
    let isDefault: Bool
}

struct PiliInteractiveNode: Sendable {
    let nodeID: Int64
    let title: String
    let cid: Int
    let choices: [PiliInteractiveChoice]
}

struct PiliSponsorSegment: Identifiable, Hashable, Sendable {
    var id: String { uuid }
    let uuid: String
    let category: PiliSponsorCategory
    let startTime: Double
    let endTime: Double
    let actionType: String
    let description: String
}

struct PiliEmoteItem: Identifiable, Hashable, Sendable {
    var id: String { text }
    let text: String
    let url: String
}

struct PiliEmotePackage: Identifiable, Hashable, Sendable {
    var id: Int { packageID }
    let packageID: Int
    let text: String
    let url: String
    let emotes: [PiliEmoteItem]
}

struct PiliVideoNote: Identifiable, Codable, Hashable, Sendable {
    let id: UUID
    let bvid: String
    let videoTitle: String
    let timestampSeconds: Double
    var content: String
    var updatedAt: Date
}

// MARK: - Live Extended Models

struct PiliLiveSubArea: Identifiable, Hashable, Sendable {
    var id: Int { areaID }
    let areaID: Int
    let parentID: Int
    let name: String
    let parentName: String
    let pic: String
}

struct PiliLiveArea: Identifiable, Hashable, Sendable {
    var id: Int { parentID }
    let parentID: Int
    let name: String
    let list: [PiliLiveSubArea]
}

struct PiliLiveDanmakuEvent: Identifiable, Hashable, Sendable {
    enum Kind: Sendable {
        case danmaku
        case superChat
        case gift
        case enter
        case system
    }

    let id: String
    let kind: Kind
    let uid: Int
    let senderName: String
    let text: String
    let colorHex: UInt32
    let medalName: String
    let medalLevel: Int
    let price: Double
    let timestamp: Date
}

struct PiliLiveSuperChat: Identifiable, Hashable, Sendable {
    let id: Int64
    let uid: Int
    let uname: String
    let face: String
    let message: String
    let price: Int
    let backgroundColor: String
    let startTime: TimeInterval
    let endTime: TimeInterval
}

struct PiliLiveEmoticon: Identifiable, Hashable, Sendable {
    var id: String { emoticonUnique }
    let emoticonUnique: String
    let emoji: String
    let url: String
    let isDynamic: Bool
}

struct PiliLiveQualityLine: Identifiable, Hashable, Sendable {
    var id: Int { qn }
    let qn: Int
    let desc: String
}

struct PiliLiveContributionUser: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let rank: Int
    let name: String
    let face: String
    let score: Int
    let guardLevel: Int
}

struct PiliFansMedalItem: Identifiable, Hashable, Sendable {
    var id: Int { medalID }
    let medalID: Int
    let medalName: String
    let level: Int
    let targetID: Int
    let targetName: String
    let targetFace: String
    let isLighted: Bool
    let isWearing: Bool
}

struct PiliLiveShieldConfig: Sendable {
    var keywords: [String]
    var blockedUsers: [(uid: Int, uname: String)]
}

// MARK: - PGC / Bangumi / Cheese / Article / Audio Models

struct PiliPGCEpisode: Identifiable, Hashable, Sendable {
    var id: Int { epID }
    let epID: Int
    let aid: Int
    let cid: Int
    let bvid: String
    let title: String
    let longTitle: String
    let coverURL: String
    let badge: String
    let duration: Int
}

struct PiliPGCSeasonBrief: Identifiable, Hashable, Sendable {
    var id: Int { seasonID }
    let seasonID: Int
    let title: String
}

struct PiliPGCSeasonDetail: Sendable {
    let seasonID: Int
    let mediaID: Int
    let title: String
    let subtitle: String
    let coverURL: String
    let evaluate: String
    let score: String
    let scoreCount: Int
    let viewsDesc: String
    let newEpDesc: String
    let styles: [String]
    var isFollowed: Bool
    var followStatus: Int
    let episodes: [PiliPGCEpisode]
    let seasons: [PiliPGCSeasonBrief]
    let sections: [(title: String, episodes: [PiliPGCEpisode])]
}

struct PiliPGCFilterOption: Identifiable, Hashable, Sendable {
    var id: String { value }
    let name: String
    let value: String
}

struct PiliPGCFilterGroup: Identifiable, Hashable, Sendable {
    var id: String { field }
    let field: String
    let title: String
    let options: [PiliPGCFilterOption]
}

struct PiliPGCReviewItem: Identifiable, Hashable, Sendable {
    var id: Int { reviewID }
    let reviewID: Int
    let authorName: String
    let authorAvatar: String
    let score: Int
    let content: String
    let ctime: TimeInterval
    var likes: Int
    var liked: Bool
    let isLong: Bool
}

struct PiliCheeseSeasonDetail: Sendable {
    let seasonID: Int
    let title: String
    let subtitle: String
    let coverURL: String
    let upName: String
    let upMid: Int
    let priceDesc: String
    let episodes: [PiliPGCEpisode]
}

struct PiliArticleDetail: Sendable {
    let cvID: Int
    let title: String
    let summary: String
    let bannerURL: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let publishTime: TimeInterval
    let viewCount: Int
    let likeCount: Int
    let replyCount: Int
    let paragraphs: [String]
    let imageURLs: [String]
}

struct PiliOpusDetail: Sendable {
    let opusID: String
    let title: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let pubTime: String
    let textParagraphs: [String]
    let imageURLs: [String]
    let hasLivePhoto: Bool
    let likeCount: Int
    let commentCount: Int
}

struct PiliArticleListItem: Identifiable, Hashable, Sendable {
    var id: Int { cvID }
    let cvID: Int
    let title: String
    let summary: String
    let coverURL: String
    let authorName: String
    let viewCount: Int
    let likeCount: Int
}

struct PiliAudioTrack: Identifiable, Hashable, Sendable {
    var id: Int { sid }
    let sid: Int
    let title: String
    let author: String
    let coverURL: String
    let streamURL: String
    let duration: Int
    let intro: String
}

struct PiliPopularSeriesItem: Identifiable, Hashable, Sendable {
    var id: Int { number }
    let number: Int
    let name: String
    let subject: String
}

// MARK: - Dynamics / Whisper / Messages Models

struct PiliDynamicTopic: Identifiable, Hashable, Sendable {
    var id: Int { topicID }
    let topicID: Int
    let name: String
    let viewCount: Int
    let discussCount: Int
}

struct PiliMentionUser: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let name: String
    let face: String
    let fans: Int
}

struct PiliMsgUnreadSummary: Sendable {
    var reply: Int = 0
    var at: Int = 0
    var like: Int = 0
    var sysMsg: Int = 0
    var unfollowWhisper: Int = 0
    var followWhisper: Int = 0

    var total: Int {
        reply + at + like + sysMsg + unfollowWhisper + followWhisper
    }
}

enum PiliMsgFeedKind: String, CaseIterable, Identifiable, Sendable {
    case reply = "回复我的"
    case at = "@我的"
    case like = "收到的赞"
    case system = "系统通知"

    var id: String { rawValue }
}

struct PiliMsgFeedItem: Identifiable, Hashable, Sendable {
    let id: String
    let kind: PiliMsgFeedKind
    let title: String
    let subtitle: String
    let detailText: String
    let avatarURL: String
    let timeSeconds: TimeInterval
    let targetURI: String
}

struct PiliWhisperSession: Identifiable, Hashable, Sendable {
    var id: String { "\(talkerID)_\(sessionType)" }
    let talkerID: Int64
    let sessionType: Int
    var talkerName: String
    var talkerAvatar: String
    var lastMessagePreview: String
    var lastTimeSeconds: TimeInterval
    var unreadCount: Int
    var isTop: Bool
    var isDoNotDisturb: Bool
}

struct PiliWhisperMessage: Identifiable, Hashable, Sendable {
    let id: Int64
    let senderUID: Int64
    let receiverUID: Int64
    let msgType: Int
    let contentText: String
    let imageURL: String
    let cardTitle: String
    let cardURL: String
    let cardCover: String
    let timestamp: TimeInterval
    let isRecalled: Bool
}

struct PiliWhisperSettings: Sendable {
    var showUnfollowedFold: Bool = true
    var blockStrangerFollow: Bool = false
    var pushEnabled: Bool = true
}

// MARK: - Management / Logs / Downloads Models

struct PiliFollowTag: Identifiable, Hashable, Sendable {
    var id: Int { tagID }
    let tagID: Int
    var name: String
    var count: Int
}

struct PiliRelationUser: Identifiable, Hashable, Sendable {
    var id: Int { mid }
    let mid: Int
    let uname: String
    let face: String
    let sign: String
    var isFollowing: Bool
    var tagIDs: [Int]
}

struct PiliSubscriptionItem: Identifiable, Hashable, Sendable {
    var id: Int { seasonID }
    let seasonID: Int
    let title: String
    let coverURL: String
    let upperName: String
    let upperMid: Int
    let mediaCount: Int
}

struct PiliAccountLogEntry: Identifiable, Hashable, Sendable {
    let id: String
    let timeText: String
    let action: String
    let deltaText: String
    let detail: String
}

struct PiliLoginDeviceItem: Identifiable, Hashable, Sendable {
    let id: String
    let deviceName: String
    let loginTime: String
    let location: String
    let isCurrent: Bool
}

struct PiliDownloadTask: Identifiable, Codable, Hashable, Sendable {
    enum Status: String, Codable, Sendable {
        case queued
        case downloading
        case paused
        case completed
        case failed

        var title: String {
            switch self {
            case .queued: "排队中"
            case .downloading: "缓存中"
            case .paused: "已暂停"
            case .completed: "已缓存"
            case .failed: "失败"
            }
        }
    }

    var id: String { "\(bvid)_\(cid)" }
    let bvid: String
    let aid: Int
    let cid: Int
    let title: String
    let authorName: String
    let coverURL: String
    var qualityLabel: String
    var status: Status
    var progress: Double
    var downloadedBytes: Int64
    var totalBytes: Int64
    var localVideoRelativePath: String?
    var localAudioRelativePath: String?
    var localDanmakuRelativePath: String?
    var errorMessage: String?
    var createdAt: Date
}

// MARK: - Search Filters & Extended Tabs

enum PiliSearchOrder: String, CaseIterable, Identifiable, Sendable {
    case totalrank = "totalrank"
    case click = "click"
    case pubdate = "pubdate"
    case dm = "dm"
    case stow = "stow"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .totalrank: "综合排序"
        case .click: "最多播放"
        case .pubdate: "最新发布"
        case .dm: "最多弹幕"
        case .stow: "最多收藏"
        }
    }
}

enum PiliSearchDuration: Int, CaseIterable, Identifiable, Sendable {
    case all = 0
    case under10 = 1
    case m10to30 = 2
    case m30to60 = 3
    case over60 = 4

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .all: "全部时长"
        case .under10: "10分钟以下"
        case .m10to30: "10-30分钟"
        case .m30to60: "30-60分钟"
        case .over60: "60分钟以上"
        }
    }
}

enum PiliWatchLaterFilter: Int, CaseIterable, Identifiable, Sendable {
    case all = 0
    case unwatched = 2
    case watched = 1

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .all: "全部"
        case .unwatched: "未看完"
        case .watched: "已看完"
        }
    }
}

// MARK: - Complete Port Additional Models & My Replies Store

struct PiliBGMDetail: Sendable {
    let musicID: String
    let title: String
    let musicians: String
    let coverURL: String
    let musicRank: String
    let jumpURL: String
    var wishCount: Int
    var wished: Bool
}

struct PiliMatchItem: Identifiable, Hashable, Sendable {
    var id: Int { contestID }
    let contestID: Int
    let gameName: String
    let seasonTitle: String
    let homeTeam: String
    let homeLogo: String
    let homeScore: Int
    let awayTeam: String
    let awayLogo: String
    let awayScore: Int
    let statusText: String
    let liveRoomID: Int
    let startTime: TimeInterval
}

struct PiliBubbleItem: Identifiable, Hashable, Sendable {
    let id: String
    let tribeeName: String
    let authorName: String
    let authorFace: String
    let title: String
    let content: String
    let images: [String]
    let likeCount: Int
    let commentCount: Int
}

struct PiliSpacePrivacyConfig: Sendable {
    var disableShowSchool: Bool = false
    var disableShowFollowList: Bool = false
    var disableShowFavInfo: Bool = false
    var disableShowBangumi: Bool = false
    var disableShowRecentCoins: Bool = false
    var disableShowRecentThumbs: Bool = false
    var disableShowPlayedGame: Bool = false
}

struct PiliComicItem: Identifiable, Hashable, Sendable {
    var id: Int { comicID }
    let comicID: Int
    let title: String
    let coverURL: String
    let styles: String
    let lastShortTitle: String
}

struct PiliShopItem: Identifiable, Hashable, Sendable {
    var id: Int { itemID }
    let itemID: Int
    let title: String
    let priceDesc: String
    let coverURL: String
    let jumpURL: String
}

struct PiliGuardMember: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let username: String
    let face: String
    let guardLevel: Int
    let medalName: String
    let medalLevel: Int
}

struct PiliMyReplyEntry: Identifiable, Codable, Hashable, Sendable {
    let id: UUID
    let oid: Int64
    let rpid: Int64
    let type: Int
    let targetTitle: String
    let message: String
    let createdAt: Date
    var visibilityStatus: String
}

@MainActor
@Observable
final class PiliMyReplyRecordStore {
    static let shared = PiliMyReplyRecordStore()
    private let key = "litetalk.piliplus.myreplies.v1"
    private(set) var items: [PiliMyReplyEntry] = []

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([PiliMyReplyEntry].self, from: data) {
            items = decoded
        }
    }

    func record(oid: Int64, rpid: Int64, type: Int = 1, targetTitle: String, message: String) {
        let entry = PiliMyReplyEntry(
            id: UUID(), oid: oid, rpid: rpid, type: type,
            targetTitle: targetTitle, message: message,
            createdAt: Date(), visibilityStatus: "未检测"
        )
        items.insert(entry, at: 0)
        if items.count > 100 { items = Array(items.prefix(100)) }
        persist()
    }

    func updateVisibility(id: UUID, status: String) {
        if let idx = items.firstIndex(where: { $0.id == id }) {
            items[idx].visibilityStatus = status
            persist()
        }
    }

    func delete(id: UUID) {
        items.removeAll { $0.id == id }
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(items) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}
