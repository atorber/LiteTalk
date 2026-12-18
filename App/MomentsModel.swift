import ChatCore
import CryptoKit
import Foundation

/// Only a live page supplies a continuation. Archived/deleted rows may have
/// older IDs than the server boundary and must not be used as cursors.
struct MomentsPaging {
    private(set) var lease: UUID?
    private(set) var cursor: UInt64?
    private(set) var retry = false
    private(set) var stopped = false
    private var requested = Set<UInt64>()

    mutating func update(lease: UUID, more: Bool, next: UInt64?, hasMore: Bool, count: Int) {
        if !more || self.lease != lease { self = Self() }
        self.lease = lease
        retry = false
        cursor = nil
        guard hasMore, count < 500 else { return }
        guard let next, next > 0, !requested.contains(next) else {
            stopped = true
            return
        }
        cursor = next
    }

    mutating func begin(_ id: UInt64, lease: UUID, manual: Bool) -> Bool {
        guard self.lease == lease, cursor == id, !stopped else { return false }
        if manual {
            guard retry else { return false }
        } else {
            guard !retry, requested.insert(id).inserted else { return false }
        }
        retry = false
        return true
    }

    mutating func failed(invalid: Bool) {
        stopped = invalid
        if invalid { cursor = nil }
        retry = cursor != nil
    }
}

struct MomentsSnapshot: Codable {
    let account: String
    let posts: [MomentPost]
    let canLoadMore: Bool
    let limited: Bool
    var nextMaxId: String? = nil
    var valid: Bool { posts.count <= 500 && Set(posts.map(\.id)).count == posts.count && posts.allSatisfy(\.valid)
        && posts.allSatisfy { $0.deleteAccepted != true || $0.publisher == account } }
}
struct MomentsUserPageReply: Decodable {
    let username: String
    let posts: [MomentPost]
    let canLoadMore: Bool
    let nextMaxId: String
    let md5: String
    let retTips: String?
    let unchanged: Bool
    var coverUrl: String? = nil
    var coverObjectId: String? = nil
    var coverPost: MomentPost? = nil
    var valid: Bool {
        posts.count <= 500 && Set(posts.map(\.id)).count == posts.count && posts.allSatisfy(\.valid)
    }
}

struct MomentInteraction: Codable, Identifiable, Equatable {
    let id: String
    let postId: String
    let fromUsername: String
    let fromNickname: String
    let toUsername: String
    let toNickname: String
    let kind: UInt32
    let content: String
    let createdAt: UInt32
    let commentId: Int32?
    let replyCommentId: Int32?
    let refContent: String?
    // Decimal strings preserve all 64 bits without changing signed write targets.
    var commentId2: String? = nil
    var replyCommentId2: String? = nil
    var category: String? = nil

    enum Action: String { case like, comment, mention }
    var action: Action? {
        if let category { return Action(rawValue: category) }
        // Locally synthesized interactions and caches written before category.
        switch kind {
        case 1: return .like
        case 2: return .comment
        case 4, 5: return .mention
        default: return nil
        }
    }

    enum CodingKeys: String, CodingKey {
        case id, kind, content, category
        case postId = "post_id"
        case fromUsername = "from_username"
        case fromNickname = "from_nickname"
        case toUsername = "to_username"
        case toNickname = "to_nickname"
        case createdAt = "created_at"
        case commentId = "comment_id"
        case replyCommentId = "reply_comment_id"
        case refContent = "ref_content"
        case commentId2 = "comment_id2"
        case replyCommentId2 = "reply_comment_id2"
    }

    var fallbackAuthor: String { fromNickname.isEmpty ? fromUsername : fromNickname }

    var actionSummary: String {
        switch action {
        case .like: return AppLanguage.text("赞了你的朋友圈")
        case .comment:
            if (replyCommentId != nil || replyCommentId2 != nil) && !toUsername.isEmpty {
                let target = toNickname.isEmpty ? toUsername : toNickname
                return AppLanguage.text("回复 \(target)：")
            }
            return AppLanguage.text("评论了你的朋友圈：")
        case .mention: return AppLanguage.text("在朋友圈提到了你")
        default: return AppLanguage.text("与你的朋友圈互动")
        }
    }
}

struct MomentsSyncReply: Decodable {
    let nextKey: String
    let hasMore: Bool
    let interactions: [MomentInteraction]
    let moments: MomentsSnapshot?

    enum CodingKeys: String, CodingKey {
        case interactions
        case moments
        case nextKey = "next_key"
        case hasMore = "has_more"
    }
}

struct MomentsInteractionsState: Codable, Equatable {
    var syncKey: String = ""
    var interactions: [MomentInteraction] = []
    var unreadIds: Set<String> = []
    var knownTimelineInteractionIds: Set<String> = []
    var timelineBaselineInitialized: Bool = false
    var readThrough: UInt32?
    var appliedReadReset: UUID?

    /// Timeline observation may precede the authenticated sync action.
    /// Upgrade that synthetic row in place without resurrecting a read badge
    /// or delivering a second notification. Never collapse two distinct
    /// server actions just because their time and text happen to match.
    mutating func mergeSync(_ incoming: [MomentInteraction], owner: String) -> [MomentInteraction] {
        var seen = Set(interactions.map(\.id))
        var added: [MomentInteraction] = []
        for item in incoming where item.action != nil && seen.insert(item.id).inserted {
            let replacement = interactions.firstIndex { old in
                guard old.postId == item.postId, old.fromUsername == item.fromUsername,
                      old.action == item.action else { return false }
                if old.action == .like { return old.id.hasPrefix("tl-like-") }
                guard old.action == .comment, old.id.hasPrefix("tl-cmt-") else { return false }
                if let wide = old.commentId2, let other = item.commentId2 { return wide == other }
                if let narrow = old.commentId, let other = item.commentId { return narrow == other }
                return old.createdAt == item.createdAt && old.content == item.content &&
                    old.replyCommentId == item.replyCommentId && old.replyCommentId2 == item.replyCommentId2
            }
            if let replacement {
                let old = interactions[replacement]
                if unreadIds.remove(old.id) != nil, item.fromUsername != owner { unreadIds.insert(item.id) }
                interactions[replacement] = item
            } else {
                if item.fromUsername != owner { unreadIds.insert(item.id) }
                added.append(item)
            }
        }
        interactions = Array((added + interactions).sorted { $0.createdAt > $1.createdAt }.prefix(300))
        unreadIds.formIntersection(interactions.map(\.id))
        return added
    }

    /// Explicit clear-all is a single event, not a permanent cutoff of UInt32.max.
    @discardableResult
    mutating func reconcileRead(through: UInt32?, reset: UUID?) -> Bool {
        let before = unreadIds
        let last = readThrough
        let clearing = reset != nil && reset != appliedReadReset
        if clearing {
            appliedReadReset = reset
            unreadIds.removeAll()
        }
        if let through, through > 0 { readThrough = max(last ?? 0, through) }
        if let cutoff = readThrough {
            unreadIds.subtract(interactions.lazy.filter { $0.createdAt <= cutoff }.map(\.id))
        }
        return clearing || last != readThrough || unreadIds != before
    }

    mutating func markAllRead() -> UInt32? {
        let high = interactions.filter { unreadIds.contains($0.id) }.map(\.createdAt).max()
        unreadIds.removeAll()
        guard let high, high > (readThrough ?? 0) else { return nil }
        readThrough = high
        return high
    }

    init() {}

    private enum CodingKeys: String, CodingKey {
        case syncKey, interactions, unreadIds, knownTimelineInteractionIds, timelineBaselineInitialized, readThrough, appliedReadReset
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        readThrough = try c.decodeIfPresent(UInt32.self, forKey: .readThrough)
        appliedReadReset = try c.decodeIfPresent(UUID.self, forKey: .appliedReadReset)
        syncKey = try c.decodeIfPresent(String.self, forKey: .syncKey) ?? ""
        interactions = try c.decodeIfPresent([MomentInteraction].self, forKey: .interactions) ?? []
        unreadIds = try c.decodeIfPresent(Set<String>.self, forKey: .unreadIds) ?? []
        interactions.removeAll { $0.action == nil }
        unreadIds.formIntersection(interactions.map(\.id))
        knownTimelineInteractionIds = try c.decodeIfPresent(Set<String>.self, forKey: .knownTimelineInteractionIds) ?? []
        timelineBaselineInitialized = try c.decodeIfPresent(Bool.self, forKey: .timelineBaselineInitialized) ?? false
    }
}

struct MomentsInteractionsLedger {
    private let url: URL
    private let account: String

    init(account: String) {
        let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        self.account = account
        let safe = account.utf8.map { String(format: "%02x", $0) }.joined()
        self.url = root.appendingPathComponent("MomentsInteractions.\(safe).v1.json")
    }

    func read() -> MomentsInteractionsState {
        do {
            let db = SQLiteInbox(legacy: try DiskInbox.appSupport(for: account))
            if try db.wasMigrated(), let data = try db.interactions(account) {
                return try JSONDecoder().decode(MomentsInteractionsState.self, from: data)
            }
            // Legacy file is authoritative only until the first successful SQLite write.
            guard FileManager.default.fileExists(atPath: url.path) else { return .init() }
            let data = try Data(contentsOf: url)
            guard data.count <= 2 * 1024 * 1024 else { return .init() }
            return try JSONDecoder().decode(MomentsInteractionsState.self, from: data)
        } catch { return .init() }
    }

    static func encoded(_ state: MomentsInteractionsState) -> Data? {
        var trimmed = state
        if trimmed.interactions.count > 300 {
            trimmed.interactions = Array(trimmed.interactions.prefix(300))
        }
        let validIds = Set(trimmed.interactions.map(\.id))
        trimmed.unreadIds = trimmed.unreadIds.intersection(validIds)
        guard let bytes = try? JSONEncoder().encode(trimmed), bytes.count <= 2 * 1024 * 1024 else { return nil }
        return bytes
    }

    @discardableResult
    func write(_ state: MomentsInteractionsState) -> Bool {
        guard let bytes = Self.encoded(state) else { return false }
        do {
            let db = SQLiteInbox(legacy: try DiskInbox.appSupport(for: account))
            if try db.wasMigrated() {
                try db.saveInteractions(account, data: bytes)
                return true
            }
            try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            #if os(iOS)
            try bytes.write(to: url, options: [.atomic, .completeFileProtection])
            #else
            try bytes.write(to: url, options: .atomic)
            #endif
            return true
        } catch { return false }
    }
}
struct MomentLocation: Codable, Equatable {
    let city: String
    let poiName: String
    let poiAddress: String
    let latitude: Double?
    let longitude: Double?
    enum CodingKeys: String, CodingKey {
        case city, latitude, longitude
        case poiName = "poi_name", poiAddress = "poi_address"
    }
    var valid: Bool {
        city.utf8.count <= 128 && poiName.utf8.count <= 256 && poiAddress.utf8.count <= 512 &&
        !(city.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && poiName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) &&
        (latitude.map { $0.isFinite && (-90.0...90.0).contains($0) } ?? true) &&
        (longitude.map { $0.isFinite && (-180.0...180.0).contains($0) } ?? true)
    }
    var displayLabel: String {
        let trimmedCity = city.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedPoi = poiName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedCity.isEmpty && !trimmedPoi.isEmpty && trimmedCity != trimmedPoi {
            return "\(trimmedCity) · \(trimmedPoi)"
        }
        return trimmedPoi.isEmpty ? trimmedCity : trimmedPoi
    }
}

struct MomentPost: Codable, Identifiable {
    let id: String
    let publisher: String
    let nickname: String
    let createdAt: UInt32
    let content: String
    var location: MomentLocation? = nil
    let mediaCount: Int
    let media: [MomentMedia]
    let mediaIssue: String?
    let share: MomentShare?
    let liked: Bool?
    let likeCount: UInt32?
    let commentCount: UInt32?
    let likes: [MomentPerson]
    let comments: [MomentComment]
    let version: String
    var deleteAccepted: Bool? = nil
    var remoteDeleted: Bool? = nil
    enum CodingKeys: String, CodingKey {
        case id, publisher, nickname, content, location, liked, likes, comments, version, media, share
        case deleteAccepted = "delete_accepted"
        case remoteDeleted = "remote_deleted"
        case createdAt = "created_at", mediaCount = "media_count", likeCount = "like_count", commentCount = "comment_count", mediaIssue = "media_issue"
    }
    var title: String { nickname.isEmpty ? publisher : nickname }
    var archiveVersion: String {
        var suffix = ""
        if deleteAccepted == true { suffix += ":delete_accepted" }
        if remoteDeleted == true { suffix += ":remote_deleted" }
        return version + suffix
    }
    var valid: Bool {
        guard let value = UInt64(id), value != 0, String(value) == id else { return false }
        return !publisher.isEmpty && publisher.utf8.count <= 256 && nickname.utf8.count <= 1024
            && version.utf8.count == 64 && version.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
            && content.utf8.count <= 65536 && (location?.valid ?? true) && (0...128).contains(mediaCount)
            && media.count <= 128 && Set(media.map(\.index)).count == media.count && media.allSatisfy(\.valid)
            && (mediaIssue?.utf8.count ?? 0) <= 256 && (share?.valid ?? true)
            && likes.count + comments.count <= 4096 && likes.allSatisfy(\.valid) && comments.allSatisfy(\.valid)
    }
}
struct MomentMedia: Codable, Identifiable {
    let index: UInt32
    let cacheKey: String?
    let mediaType: UInt32?
    let width: UInt32?
    let height: UInt32?
    let previewAvailable: Bool
    let originalAvailable: Bool
    let sourceHosts: [String]
    let unavailableReason: String?
    var id: UInt32 { index }
    var valid: Bool { (width.map { (1...32768).contains($0) } ?? true) && (height.map { (1...32768).contains($0) } ?? true) && (cacheKey == nil || cacheKey!.utf8.count == 64 && cacheKey!.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }) && index < 128 && sourceHosts.count <= 2 && sourceHosts.allSatisfy(Self.validHost) && (unavailableReason?.count ?? 0) <= 64 }
    static func validHost(_ host: String) -> Bool { host.utf8.count <= 253 && host.utf8.allSatisfy { (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) || [45,46,95].contains($0) } }
    var sourceIssue: String {
        let hosts = sourceHosts.joined(separator: ", ")
        if !hosts.isEmpty { return "[SRC] 域名/地址未获准：\(hosts)" }
        return unavailableReason == "invalid_address" ? "[SRC] 媒体地址格式无效" : "[SRC] 未找到媒体链接"
    }
    enum CodingKeys: String, CodingKey {
        case index, width, height
        case cacheKey = "cache_key"
        case mediaType = "media_type", previewAvailable = "preview_available", originalAvailable = "original_available"
        case sourceHosts = "source_hosts", unavailableReason = "unavailable_reason"
    }
}
/// Public share-card text is not a media source or playback credential.
struct MomentShare: Codable {
    let kind: String
    let title: String
    let source: String
    let publicURL: String?
    var subtitle: String? = nil
    var album: String? = nil
    var webURL: String? = nil
    var audioURL: String? = nil
    var lowAudioURL: String? = nil
    var coverURL: String? = nil
    var appName: String? = nil
    var appID: String? = nil
    var durationMS: UInt32? = nil
    var contentStyle: UInt32? = nil
    var itemID: String? = nil
    var miniProgramUsername: String? = nil
    var miniProgramPagePath: String? = nil
    var miniProgramVersion: UInt32? = nil

    enum CodingKeys: String, CodingKey {
        case kind, title, source, subtitle, album
        case publicURL = "public_url"
        case webURL = "web_url"
        case audioURL = "audio_url"
        case lowAudioURL = "low_audio_url"
        case coverURL = "cover_url"
        case appName = "app_name"
        case appID = "app_id"
        case durationMS = "duration_ms"
        case contentStyle = "content_style"
        case itemID = "item_id"
        case miniProgramUsername = "mini_program_username"
        case miniProgramPagePath = "mini_program_page_path"
        case miniProgramVersion = "mini_program_version"
    }

    var destination: URL? {
        guard let publicURL, publicURL.utf8.count <= 8192,
              !publicURL.contains("\\"), !publicURL.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }),
              let c = URLComponents(string: publicURL), c.scheme == "https", c.host == "mp.weixin.qq.com",
              c.user == nil, c.password == nil, c.fragment == nil, c.port == nil || c.port == 443,
              c.path == "/s" || c.path.hasPrefix("/s/"),
              (c.queryItems ?? []).allSatisfy({ ["__biz","mid","idx","sn","chksm","scene","subscene","srcid","from","isappinstalled","clicktime","enterid","ascene","wx_header","lang"].contains($0.name) && !($0.value ?? "").unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) }) else { return nil }
        return c.url
    }

    var openableURL: URL? {
        destination ?? webURL.flatMap(LinkCard.webAddress)
    }

    var playableAudioURL: URL? {
        audioURL.flatMap(LinkCard.webAddress) ?? lowAudioURL.flatMap(LinkCard.webAddress)
    }

    var coverImageURL: URL? {
        coverURL.flatMap(LinkCard.webAddress)
    }

    var isMusicStyle: Bool {
        kind == "music" || kind == "ting_listen"
    }

    func asMiniProgramLaunch(accountUsername: String?, accountDisplayName: String?) -> MiniProgramLaunchInfo? {
        guard kind == "mini_program" else { return nil }
        let user = miniProgramUsername ?? ((appID ?? "").hasPrefix("gh_") ? appID : nil)
        let resolvedAppId = (appID ?? "").hasPrefix("gh_") ? "" : (appID ?? "")
        return MiniProgramLaunchInfo(
            appId: resolvedAppId,
            username: user,
            pagePath: miniProgramPagePath,
            scene: MiniProgramScene.momentsCard.rawValue,
            version: miniProgramVersion,
            title: title.isEmpty ? fallbackTitle : title,
            sourceDisplayName: sourceLabel,
            description: subtitle,
            coverUrl: coverURL,
            webUrl: openableURL?.absoluteString,
            accountUsername: accountUsername,
            accountDisplayName: accountDisplayName
        )
    }

    var asMusicLinkCard: LinkCard {
        let subtype: UInt32 = (contentStyle == 42) ? 76 : 3
        let resolvedAppName = appName ?? (source.isEmpty ? nil : source)
        let payload = MusicCardPayload(
            subtype: subtype,
            singer: subtitle ?? (source.isEmpty ? nil : source),
            album: album,
            coverURL: coverImageURL?.absoluteString,
            dataURL: audioURL.flatMap(LinkCard.webAddress)?.absoluteString,
            lowDataURL: lowAudioURL.flatMap(LinkCard.webAddress)?.absoluteString,
            appID: appID,
            appName: resolvedAppName,
            mid: itemID,
            durationMS: durationMS.flatMap { $0 > 0 ? $0 : nil }
        )
        return LinkCard(
            kind: .music,
            title: title.isEmpty ? fallbackTitle : title,
            summary: subtitle ?? (source.isEmpty ? nil : source),
            url: openableURL?.absoluteString,
            source: resolvedAppName,
            durationSeconds: nil,
            music: payload
        )
    }

    var valid: Bool {
        [
            "article", "link", "channels", "channels_mega_video", "channels_live",
            "finder_card", "finder_topic", "finder_shop",
            "music", "ting_listen", "ting_category",
            "note", "chat_history", "stream_video",
            "mini_program", "lite_app",
            "sticker_pack", "coupon", "game", "app_share",
        ].contains(kind)
        && title.utf8.count <= 4096 && source.utf8.count <= 1024 &&
        (subtitle.map { $0.utf8.count <= 2048 && !$0.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) && $0 != "\n" && $0 != "\t" }) } ?? true) &&
        (album.map { $0.utf8.count <= 1024 && !$0.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) } ?? true) &&
        (webURL.map { LinkCard.webAddress($0) != nil } ?? true) &&
        (audioURL.map { LinkCard.webAddress($0) != nil } ?? true) &&
        (lowAudioURL.map { LinkCard.webAddress($0) != nil } ?? true) &&
        (coverURL.map { LinkCard.webAddress($0) != nil } ?? true) &&
        (appName.map { $0.utf8.count <= 256 } ?? true) &&
        (appID.map { $0.utf8.count <= 128 } ?? true) &&
        (itemID.map { $0.utf8.count <= 256 } ?? true) &&
        !title.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) &&
        !source.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) &&
        (publicURL == nil || kind == "article" && destination != nil)
    }

    var symbolName: String {
        switch kind {
        case "channels", "channels_mega_video": "play.square.stack"
        case "channels_live": "dot.radiowaves.left.and.right"
        case "finder_card": "person.crop.square"
        case "finder_topic": "number.square"
        case "finder_shop": "bag.fill"
        case "music": "music.note"
        case "ting_listen": "headphones"
        case "ting_category": "music.note.list"
        case "note": "note.text"
        case "chat_history": "bubble.left.and.bubble.right"
        case "stream_video": "play.rectangle.fill"
        case "mini_program": "app.dashed"
        case "lite_app": "bolt.square"
        case "sticker_pack": "face.smiling"
        case "coupon": "ticket"
        case "game": "gamecontroller"
        case "article": "doc.text.image"
        default: "link"
        }
    }

    var fallbackTitle: String {
        switch kind {
        case "channels": "视频号内容"
        case "channels_mega_video": "视频号长视频"
        case "channels_live": "视频号直播"
        case "finder_card": "视频号名片"
        case "finder_topic": "视频号话题"
        case "finder_shop": "视频号商品"
        case "music": "音乐分享"
        case "ting_listen": "听一听"
        case "ting_category": "听一听歌单"
        case "note": "微信笔记"
        case "chat_history": "聊天记录"
        case "stream_video": "视频分享"
        case "mini_program": "小程序"
        case "lite_app": "轻应用"
        case "sticker_pack": "表情专辑"
        case "coupon": "卡券"
        case "game": "游戏"
        case "article": "分享文章"
        case "app_share": "应用分享"
        default: "链接分享"
        }
    }

    var kindLabel: String {
        switch kind {
        case "channels": "视频号"
        case "channels_mega_video": "视频号长视频"
        case "channels_live": "视频号直播"
        case "finder_card": "视频号名片"
        case "finder_topic": "视频号话题"
        case "finder_shop": "视频号小店"
        case "article": "公众号"
        case "music": "音乐"
        case "ting_listen": "听一听"
        case "ting_category": "听一听歌单"
        case "note": "笔记"
        case "chat_history": "聊天记录"
        case "stream_video": "视频分享"
        case "mini_program": "小程序"
        case "lite_app": "轻应用"
        case "sticker_pack": "表情专辑"
        case "coupon": "卡券"
        case "game": "游戏"
        case "app_share": "应用分享"
        default: "链接分享"
        }
    }

    var sourceLabel: String {
        let prefix = kindLabel
        if source.isEmpty || source == prefix {
            return prefix
        }
        return "\(prefix) · \(source)"
    }
}

enum MomentMediaPresentation: Equatable { case grid, single, cardCover }
enum MomentMediaLayout {
    static func ratio(width: UInt32?, height: UInt32?, fallback: Double) -> Double {
        guard let width, let height, (1...32768).contains(width), (1...32768).contains(height) else { return fallback }
        return Double(width) / Double(height)
    }
    static func singleSize(availableWidth: Double, ratio: Double) -> (width: Double, height: Double) {
        guard availableWidth.isFinite, availableWidth > 0, ratio.isFinite, ratio > 0 else { return (0, 0) }
        let width = min(300, availableWidth, 360 * ratio)
        return (width, width / ratio)
    }
}

struct MomentMediaDiagnostic: Decodable {
    let code: String
    let stage: String
    let host: String?
    let httpStatus: UInt16?
    let cdnErrno: Int32?
    enum CodingKeys: String, CodingKey { case code, stage, host; case httpStatus = "http_status", cdnErrno = "cdn_errno" }
    var label: String {
        let stages = ["url","dns","route","connect","tls","headers","http","body","limit","resolve","decode","format","storage","cancelled","local"]
        let stage = stages.contains(stage) ? stage.uppercased() : "UNKNOWN"
        var result = "[M-\(stage)]"
        if let httpStatus { result += " HTTP \(httpStatus)" }
        if let cdnErrno { result += " · CDN \(cdnErrno)" }
        if let host, MomentMedia.validHost(host) { result += " · \(host)" }
        return result
    }
}
struct MomentPerson: Codable {
    let username: String
    let nickname: String
    var title: String { nickname.isEmpty ? username : nickname }
    var valid: Bool { !username.isEmpty && username.utf8.count <= 256 && nickname.utf8.count <= 1024 }
}
struct MomentCommentImage: Codable, Identifiable {
    let index: UInt32
    let cacheKey: String?
    let width: UInt32?
    let height: UInt32?
    let previewAvailable: Bool
    let originalAvailable: Bool
    let sourceHosts: [String]
    let unavailableReason: String?
    var id: UInt32 { index }
    var valid: Bool {
        (width.map { (1...32768).contains($0) } ?? true)
            && (height.map { (1...32768).contains($0) } ?? true)
            && (cacheKey == nil || (cacheKey!.utf8.count == 64 && cacheKey!.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }))
            && index < 16
            && sourceHosts.count <= 2
            && sourceHosts.allSatisfy(MomentMedia.validHost)
            && (unavailableReason?.count ?? 0) <= 64
    }
    enum CodingKeys: String, CodingKey {
        case index, width, height
        case cacheKey = "cache_key"
        case previewAvailable = "preview_available"
        case originalAvailable = "original_available"
        case sourceHosts = "source_hosts"
        case unavailableReason = "unavailable_reason"
    }
}

struct MomentCommentEmoji: Codable, Identifiable {
    let index: UInt32
    let md5: String
    let width: UInt32?
    let height: UInt32?
    let size: UInt32?
    let desc: String
    let available: Bool
    var id: UInt32 { index }
    var valid: Bool {
        index < 16
            && md5.utf8.count <= 128
            && desc.utf8.count <= 512
            && (width.map { (1...32768).contains($0) } ?? true)
            && (height.map { (1...32768).contains($0) } ?? true)
    }
}

struct MomentComment: Codable {
    let id: Int32?
    let id2: String?
    let replyCommentId2: String?

    var canReply: Bool {
        guard !username.isEmpty, id != 0 else { return false }
        guard let id2 else { return id != nil }
        return UInt64(id2).map { $0 > 0 && String($0) == id2 } ?? false
    }
    let username: String
    let nickname: String
    let content: String
    let createdAt: UInt32
    let replyUsername: String?
    let replyCommentId: Int32?
    var images: [MomentCommentImage] = []
    var emojis: [MomentCommentEmoji] = []
    enum CodingKeys: String, CodingKey {
        case id, id2, username, nickname, content, images, emojis
        case replyCommentId2 = "reply_comment_id2"
        case createdAt = "created_at"
        case replyUsername = "reply_username"
        case replyCommentId = "reply_comment_id"
    }
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(Int32.self, forKey: .id)
        id2 = try c.decodeIfPresent(String.self, forKey: .id2)
        replyCommentId2 = try c.decodeIfPresent(String.self, forKey: .replyCommentId2)
        username = try c.decode(String.self, forKey: .username)
        nickname = try c.decode(String.self, forKey: .nickname)
        content = try c.decode(String.self, forKey: .content)
        createdAt = try c.decode(UInt32.self, forKey: .createdAt)
        replyUsername = try c.decodeIfPresent(String.self, forKey: .replyUsername)
        replyCommentId = try c.decodeIfPresent(Int32.self, forKey: .replyCommentId)
        images = try c.decodeIfPresent([MomentCommentImage].self, forKey: .images) ?? []
        emojis = try c.decodeIfPresent([MomentCommentEmoji].self, forKey: .emojis) ?? []
    }
    var title: String { nickname.isEmpty ? username : nickname }
    var valid: Bool {
        id != 0
            && !username.isEmpty
            && username.utf8.count <= 256
            && nickname.utf8.count <= 1024
            && content.utf8.count <= 16384
            && images.count <= 16
            && images.allSatisfy(\.valid)
            && emojis.count <= 16
            && emojis.allSatisfy(\.valid)
    }
}
struct MomentsReadFailure: Decodable, Error {
    let reason: String
    let code: Int32?
    var message: String {
        if reason == "service_rejected", let code {
            return "朋友圈服务返回 \(code)，未取得新列表。请反馈此编号，不要重复点赞或评论。"
        }
        switch reason {
        case "transport_unavailable": return "朋友圈连接失败，已有动态保留。请稍后手动刷新。"
        case "invalid_page": return "分页游标未推进或已失效，已停止加载。请刷新列表。"
        default: return "朋友圈读取失败，已有动态保留。请稍后刷新并反馈当时操作。"
        }
    }
}
struct MomentsOutcome: Decodable {
    let operation: String
    let post: String
    let status: String
    let reason: String

    func canFinishSubmission(kind: String, archivePersisted: Bool) -> Bool {
        switch status {
        case "accepted", "not_submitted", "rejected": return true
        default: return false
        }
    }
}

struct MomentsPublishOutcome: Decodable {
    let operation: String
    let status: String
    let reason: String
    let postId: String?
    let code: Int32?

    func canFinishSubmission(archivePersisted: Bool) -> Bool {
        switch status {
        case "accepted": return postId.map(MomentsSubmissionLedger.isCanonicalPostId) == true
        case "not_submitted", "rejected": return postId == nil
        default: return false
        }
    }

    func userMessage(archivePersisted: Bool) -> String {
        if status == "needs_review", reason == "media_upload_uncertain" {
            return AppLanguage.text("媒体上传结果未知，未发送动态发布请求。请先核对，避免重复上传。")
        }
        if status == "rejected", reason == "media_upload_rejected" {
            return AppLanguage.text("微信拒绝了媒体上传，未发送动态发布请求。")
        }
        switch status {
        case "accepted":
            return archivePersisted ? "朋友圈已发布。" : "朋友圈已发布（本机缓存稍后将自动同步）。"
        case "accepted_sync_pending":
            return "微信已接受发布，正在同步状态…"
        case "not_submitted":
            switch reason {
            case "platform_report_unavailable":
                return "未提交：当前构建尚无新鲜平台报告提供者（wc_report），已阻止发送。"
            case "upload_config_unavailable":
                return "未提交：当前构建尚无 SNS 媒体上传公钥配置，已阻止发送。"
            case "video_config_unavailable":
                return "未提交：当前构建尚无视频多规格实验配置，已阻止发送。"
            case "unsupported_mixed_media":
                return "未提交：不支持同一条动态同时混发图片和视频。"
            case "favorite_changed", "favorite_unavailable":
                return AppLanguage.text("未提交：收藏笔记已变更或暂不可读。请重新选择并核对正文及附件。")
            case "invalid_share_card":
                return "未提交：分享卡片信息不完整或链接格式无效，请检查后再试。"
            case "cdn_config_unavailable":
                return "未提交：未能取得当前账号的朋友圈上传路由配置。"
            case "media_upload_failed":
                if let code { return "未提交：媒体上传未完成（错误码 \(code)），未发送动态请求。" }
                return "未提交：媒体上传未完成，未发送动态请求。"
            case "scope_ended", "cancelled":
                return "未提交：前台会话或操作已取消。"
            default:
                return "未提交：\(reason)。草稿已保留。"
            }
        case "rejected":
            if let code { return "服务端拒绝本次发布（错误码 \(code)）；不会自动重发。" }
            return "服务端拒绝本次发布；不会自动重发。"
        default:
            return AppLanguage.text("未取得明确发布回执，请在官方微信核对。不会自动重发。")
        }
    }
}

enum MomentDraftShareCardKind: String, CaseIterable, Identifiable {
    case link, article, photoArticle, liteApp, channelsVideo, channelsLive, music, musicShare, tingListen, tingCategory, miniProgram, favoriteNote

    var id: String { rawValue }
    var title: String {
        switch self {
        case .link: AppLanguage.text("网页链接")
        case .article: AppLanguage.text("公众号文章")
        case .photoArticle: AppLanguage.text("公众号图集")
        case .liteApp: AppLanguage.text("轻应用")
        case .channelsVideo: AppLanguage.text("视频号视频")
        case .channelsLive: AppLanguage.text("视频号直播")
        case .music: AppLanguage.text("音乐")
        case .musicShare: AppLanguage.text("音乐分享")
        case .tingListen: AppLanguage.text("听一听音频")
        case .tingCategory: AppLanguage.text("听一听歌单")
        case .miniProgram: AppLanguage.text("小程序")
        case .favoriteNote: AppLanguage.text("收藏笔记")
        }
    }
    var symbolName: String {
        switch self {
        case .link: "link"
        case .article: "doc.text.image"
        case .photoArticle: "photo.stack"
        case .liteApp: "bolt.square"
        case .channelsVideo: "play.square.stack"
        case .channelsLive: "dot.radiowaves.left.and.right"
        case .music, .musicShare: "music.note"
        case .tingListen, .tingCategory: "headphones"
        case .miniProgram: "square.grid.2x2"
        case .favoriteNote: "note.text"
        }
    }
}

struct MomentFavoriteNote: Equatable {
    let account: String
    let lease: UUID
    let generation: UInt64
    let version: CloudFavoriteVersion
    let title: String
    let attachments: Int

    func matches(account other: String, lease current: UUID, generation live: UInt64) -> Bool {
        !account.isEmpty && account == other && lease == current && generation != 0 && generation == live &&
            version.valid && !title.isEmpty && title.utf8.count <= 128 && (0...30).contains(attachments)
    }
}

enum MomentDraftShareCard: Equatable {
    case miniProgram(MiniProgramRuntimeState.MiniProgramShareRequest)
    case favoriteNote(MomentFavoriteNote)
    case photoArticle(title: String, url: String, account: String, name: String, count: UInt32)
    case liteApp(title: String, description: String, appID: String, path: String, query: String, url: String, thumbURL: String)
    case link(title: String, description: String, url: String, thumbURL: String, sourceName: String)
    case article(title: String, digest: String, url: String, coverURL: String, sourceUsername: String, sourceName: String)
    case channelsVideo(objectID: String, objectNonceID: String, nickname: String, username: String, avatar: String, desc: String, coverURL: String, mediaURL: String)
    case channelsLive(liveID: String, objectID: String, nonceID: String, finderUsername: String, nickname: String, headURL: String, desc: String, coverURL: String, asInvite: Bool)
    case music(title: String, singer: String, webURL: String, dataURL: String, lowBandURL: String, coverURL: String, appID: String)
    case musicShare(title: String, singer: String, album: String, webURL: String, dataURL: String, coverURL: String, mid: String, mvObjectID: String, mvNonceID: String, duration: UInt32, appID: String)
    case tingListen(listenID: String, listenItem: String, itemType: UInt32, title: String, url: String)
    case tingCategory(categoryID: String, categoryItem: String, itemType: UInt32, title: String, url: String)

    var kind: MomentDraftShareCardKind {
        switch self {
        case .link: .link
        case .article: .article
        case .photoArticle: .photoArticle
        case .liteApp: .liteApp
        case .channelsVideo: .channelsVideo
        case .channelsLive: .channelsLive
        case .music: .music
        case .musicShare: .musicShare
        case .tingListen: .tingListen
        case .tingCategory: .tingCategory
        case .miniProgram: .miniProgram
        case .favoriteNote: .favoriteNote
        }
    }

    var symbolName: String { kind.symbolName }

    var displayTitle: String {
        switch self {
        case .link(let title, _, let url, _, _): title.isEmpty ? url : title
        case .article(let title, _, let url, _, _, _): title.isEmpty ? url : title
        case .channelsVideo(let id, _, _, _, _, let desc, _, _): desc.isEmpty ? "视频号 \(id)" : desc
        case .channelsLive(let id, _, _, _, _, _, let desc, _, _): desc.isEmpty ? "视频号直播 \(id)" : desc
        case .music(let title, _, _, _, _, _, _), .musicShare(let title, _, _, _, _, _, _, _, _, _, _): title
        case .tingListen(let id, _, _, let title, _): title.isEmpty ? "听一听 \(id)" : title
        case .miniProgram(let request): request.title
        case .favoriteNote(let note): note.title
        case .photoArticle(let title, _, _, _, _), .liteApp(let title, _, _, _, _, _, _): title
        case .tingCategory(let id, _, _, let title, _): title.isEmpty ? "听一听歌单 \(id)" : title
        }
    }

    var displaySubtitle: String {
        switch self {
        case .link(_, _, let url, _, let source): source.isEmpty ? url : "\(source) · \(url)"
        case .article(_, _, _, _, _, let source): source.isEmpty ? "公众号文章" : "公众号 · \(source)"
        case .channelsVideo(_, _, let nickname, let username, _, _, _, _):
            nickname.isEmpty ? (username.isEmpty ? "视频号视频" : username) : "视频号 · \(nickname)"
        case .channelsLive(_, _, _, let finderUsername, let nickname, _, _, _, _):
            nickname.isEmpty ? (finderUsername.isEmpty ? "视频号直播" : finderUsername) : "视频号直播 · \(nickname)"
        case .music(_, let singer, _, _, _, _, _): singer.isEmpty ? "音乐卡片" : singer
        case .musicShare(_, let singer, let album, _, _, _, _, _, _, _, _):
            [singer, album].filter { !$0.isEmpty }.joined(separator: " · ")
        case .tingListen: "听一听音频"
        case .tingCategory: "听一听歌单"
        case .miniProgram(let request): "\(request.name) · \(request.path)"
        case .favoriteNote(let note): AppLanguage.text("收藏笔记 · 正文及 \(note.attachments) 个附件")
        case .photoArticle(_, _, _, let name, let count):
            AppLanguage.text("\(name.isEmpty ? AppLanguage.text("公众号图集") : name) · \(Int(count)) 张")
        case .liteApp(_, _, let app, let path, _, _, _): AppLanguage.text("轻应用 · \(app) \(path)")
        }
    }

    static func isHTTPURL(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed.utf8.count <= 2048,
              !trimmed.unicodeScalars.contains(where: { CharacterSet.whitespacesAndNewlines.contains($0) || CharacterSet.controlCharacters.contains($0) }),
              let comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              (scheme == "http" || scheme == "https"),
              let host = comps.host, !host.isEmpty else { return false }
        return true
    }

    static func isOptionalHTTPURL(_ raw: String) -> Bool {
        raw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || isHTTPURL(raw)
    }

    var validationError: String? {
        switch self {
        case .link(let title, _, let url, let thumb, _):
            if title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写链接标题。" }
            if !Self.isHTTPURL(url) { return "请填写有效的 http:// 或 https:// 链接地址。" }
            if !Self.isOptionalHTTPURL(thumb) { return "缩略图地址须为有效的 http/https 链接。" }
        case .article(let title, _, let url, let cover, _, _):
            if title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写文章标题。" }
            if !Self.isHTTPURL(url) { return "请填写有效的文章 http:// 或 https:// 链接。" }
            if !Self.isOptionalHTTPURL(cover) { return "封面图地址须为有效的 http/https 链接。" }
        case .channelsVideo(let oid, let nonce, _, _, let avatar, _, let cover, let media):
            if oid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写视频号 objectId。" }
            if nonce.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写视频号 objectNonceId。" }
            if !Self.isOptionalHTTPURL(avatar) || !Self.isOptionalHTTPURL(cover) || !Self.isOptionalHTTPURL(media) {
                return "视频号头像、封面或媒体链接须为有效 http/https 地址。"
            }
        case .channelsLive(let liveId, let oid, _, _, _, let head, _, let cover, _):
            if liveId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写直播 liveId。" }
            if oid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写直播 objectId。" }
            if !Self.isOptionalHTTPURL(head) || !Self.isOptionalHTTPURL(cover) {
                return "直播头像或封面链接须为有效 http/https 地址。"
            }
        case .music(let title, _, let web, let data, let low, let cover, _):
            if title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写歌曲名称。" }
            if web.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && data.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return "请至少填写播放页链接（webUrl）或音频流链接（dataUrl）。"
            }
            if !Self.isOptionalHTTPURL(web) || !Self.isOptionalHTTPURL(data) || !Self.isOptionalHTTPURL(low) || !Self.isOptionalHTTPURL(cover) {
                return "音乐链接须为有效的 http/https 地址。"
            }
        case .musicShare(let title, _, _, let web, let data, let cover, let mid, let mvOid, _, _, _):
            if title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return "请填写歌曲名称。" }
            if mid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                && mvOid.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                && web.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return "请至少填写 mid、mvObjectId 或播放页链接。"
            }
            if !Self.isOptionalHTTPURL(web) || !Self.isOptionalHTTPURL(data) || !Self.isOptionalHTTPURL(cover) {
                return "音乐分享链接须为有效的 http/https 地址。"
            }
        case .tingListen(let id, let item, _, _, let url):
            if id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && item.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return "请填写 listenId 或 listenItem。"
            }
            if !Self.isOptionalHTTPURL(url) { return "链接须为有效的 http/https 地址。" }
        case .photoArticle(let title, let url, let account, let name, let count):
            guard count > 0, !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  account.utf8.count <= 256, name.utf8.count <= 256,
                  MomentShare(kind: "article", title: title, source: name, publicURL: url).valid,
                  let article = URL(string: url), article.scheme == "https", article.host == "mp.weixin.qq.com",
                  article.port == nil, Self.isHTTPURL(url)
            else { return AppLanguage.text("请填写图集标题、图片数量和不含凭据的公众号文章链接。") }
        case .liteApp(let title, let description, let app, let path, let query, let url, let thumb):
            guard !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  !app.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  title.utf8.count <= 4096, description.utf8.count <= 4096, app.utf8.count <= 256,
                  path.utf8.count <= 2048, query.utf8.count <= 2048,
                  [app, path, query].allSatisfy({ $0.rangeOfCharacter(from: .controlCharacters) == nil }),
                  Self.isOptionalHTTPURL(url), Self.isOptionalHTTPURL(thumb)
            else { return AppLanguage.text("请检查轻应用标题、ID、页面路径和链接。") }
        case .favoriteNote(let note):
            guard note.matches(account: note.account, lease: note.lease, generation: note.generation)
            else { return AppLanguage.text("笔记信息无效，请从微信收藏重新选择。") }
        case .miniProgram(let request):
            guard request.isTimeline, !request.title.isEmpty, !request.path.isEmpty,
                  request.username.hasSuffix("@app"), Self.isOptionalHTTPURL(request.imageUrl) else {
                return AppLanguage.text("小程序卡片无效，请重新打开小程序后分享。")
            }
        case .tingCategory(let id, let item, _, _, let url):
            if id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && item.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                return "请填写 categoryId 或 categoryItem。"
            }
            if !Self.isOptionalHTTPURL(url) { return "链接须为有效的 http/https 地址。" }
        }
        return nil
    }

    var wireDictionary: [String: Any] {
        switch self {
        case .link(let title, let description, let url, let thumbURL, let sourceName):
            return [
                "kind": "link",
                "title": title,
                "description": description,
                "url": url.trimmingCharacters(in: .whitespacesAndNewlines),
                "thumbUrl": thumbURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "sourceName": sourceName,
            ]
        case .article(let title, let digest, let url, let coverURL, let sourceUsername, let sourceName):
            return [
                "kind": "article",
                "title": title,
                "digest": digest,
                "url": url.trimmingCharacters(in: .whitespacesAndNewlines),
                "coverUrl": coverURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "sourceUsername": sourceUsername.trimmingCharacters(in: .whitespacesAndNewlines),
                "sourceName": sourceName,
            ]
        case .channelsVideo(let oid, let nonce, let nickname, let username, let avatar, let desc, let coverURL, let mediaURL):
            return [
                "kind": "channels_video",
                "objectId": oid.trimmingCharacters(in: .whitespacesAndNewlines),
                "objectNonceId": nonce.trimmingCharacters(in: .whitespacesAndNewlines),
                "nickname": nickname,
                "username": username.trimmingCharacters(in: .whitespacesAndNewlines),
                "avatar": avatar.trimmingCharacters(in: .whitespacesAndNewlines),
                "desc": desc,
                "coverUrl": coverURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "mediaUrl": mediaURL.trimmingCharacters(in: .whitespacesAndNewlines),
            ]
        case .channelsLive(let liveID, let oid, let nonce, let finderUsername, let nickname, let headURL, let desc, let coverURL, let asInvite):
            return [
                "kind": "channels_live",
                "liveId": liveID.trimmingCharacters(in: .whitespacesAndNewlines),
                "objectId": oid.trimmingCharacters(in: .whitespacesAndNewlines),
                "nonceId": nonce.trimmingCharacters(in: .whitespacesAndNewlines),
                "finderUsername": finderUsername.trimmingCharacters(in: .whitespacesAndNewlines),
                "nickname": nickname,
                "headUrl": headURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "desc": desc,
                "coverUrl": coverURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "asInvite": asInvite,
            ]
        case .music(let title, let singer, let webURL, let dataURL, let lowBandURL, let coverURL, let appID):
            return [
                "kind": "music",
                "title": title,
                "singer": singer,
                "webUrl": webURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "dataUrl": dataURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "lowBandUrl": lowBandURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "coverUrl": coverURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "appId": appID.trimmingCharacters(in: .whitespacesAndNewlines),
            ]
        case .musicShare(let title, let singer, let album, let webURL, let dataURL, let coverURL, let mid, let mvOid, let mvNonce, let duration, let appID):
            return [
                "kind": "music_share",
                "title": title,
                "singer": singer,
                "album": album,
                "webUrl": webURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "dataUrl": dataURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "coverUrl": coverURL.trimmingCharacters(in: .whitespacesAndNewlines),
                "mid": mid.trimmingCharacters(in: .whitespacesAndNewlines),
                "mvObjectId": mvOid.trimmingCharacters(in: .whitespacesAndNewlines),
                "mvNonceId": mvNonce.trimmingCharacters(in: .whitespacesAndNewlines),
                "duration": duration,
                "appId": appID.trimmingCharacters(in: .whitespacesAndNewlines),
            ]
        case .tingListen(let listenID, let listenItem, let itemType, let title, let url):
            return [
                "kind": "ting_listen",
                "listenId": listenID.trimmingCharacters(in: .whitespacesAndNewlines),
                "listenItem": listenItem.trimmingCharacters(in: .whitespacesAndNewlines),
                "itemType": itemType,
                "title": title,
                "url": url.trimmingCharacters(in: .whitespacesAndNewlines),
            ]
        case .photoArticle(let title, let url, let account, let name, let count):
            return ["kind": "photo_article", "title": title, "url": url, "photoCount": count,
                    "sourceUsername": account, "sourceName": name]
        case .liteApp(let title, let description, let app, let path, let query, let url, let thumb):
            return ["kind": "lite_app", "title": title, "description": description, "appId": app,
                    "path": path, "query": query, "url": url, "thumbUrl": thumb]
        case .favoriteNote(let note):
            var reference = note.version.wire
            reference["kind"] = "favorite_note"
            return reference
        case .miniProgram(let request):
            return [
                "kind": "mini_program", "title": request.title, "description": request.desc,
                "appUsername": request.username, "pagePath": request.path,
                "version": request.version, "thumbUrl": request.imageUrl,
            ]
        case .tingCategory(let categoryID, let categoryItem, let itemType, let title, let url):
            return [
                "kind": "ting_category",
                "categoryId": categoryID.trimmingCharacters(in: .whitespacesAndNewlines),
                "categoryItem": categoryItem.trimmingCharacters(in: .whitespacesAndNewlines),
                "itemType": itemType,
                "title": title,
                "url": url.trimmingCharacters(in: .whitespacesAndNewlines),
            ]
        }
    }
}

enum MomentPublishValidation: Equatable {
    case ready(mediaKind: String)
    case empty
    case textTooLong
    case mediaTooLarge
    case mixedMediaUnsupported
    case shareCardWithMediaUnsupported
    case invalidShareCard(String)
    case tooManyImages
    case tooManyVideos

    var isReady: Bool {
        if case .ready = self { return true }
        return false
    }

    var message: String? {
        switch self {
        case .ready: nil
        case .empty: "请输入正文，或添加图片、视频或分享卡片。"
        case .textTooLong: "正文超出 16384 字节上限，请精简后再发表。"
        case .mediaTooLarge: "媒体总大小超出 64 MB 上限，请移除部分素材。"
        case .mixedMediaUnsupported: "当前支持纯文字、1–9 张图片（可配文字）或单个视频（可配文字）；不支持同一条动态混发图片和视频。"
        case .shareCardWithMediaUnsupported: "分享卡片与图片/视频不可同时发布，请先移除媒体或卡片。"
        case .invalidShareCard(let detail): detail
        case .tooManyImages: "单条朋友圈最多支持 9 张图片。"
        case .tooManyVideos: "单条朋友圈仅支持 1 个视频。"
        }
    }

    static func evaluate(text: String, images: Int, videos: Int, totalMediaBytes: Int, shareCard: MomentDraftShareCard? = nil) -> Self {
        if text.utf8.count > 16384 { return .textTooLong }
        if totalMediaBytes > 64 * 1024 * 1024 { return .mediaTooLarge }
        if let shareCard, shareCard.kind == .photoArticle {
            if let error = shareCard.validationError { return .invalidShareCard(error) }
            guard images == 1, videos == 0 else { return .invalidShareCard(AppLanguage.text("请选择一张图集封面。")) }
            return .ready(mediaKind: "photo_article")
        }
        if shareCard != nil && (images > 0 || videos > 0) { return .shareCardWithMediaUnsupported }
        if let shareCard {
            if let error = shareCard.validationError { return .invalidShareCard(error) }
            return .ready(mediaKind: "share_card")
        }
        if images > 0 && videos > 0 { return .mixedMediaUnsupported }
        if images > 9 { return .tooManyImages }
        if videos > 1 { return .tooManyVideos }
        let hasText = !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        if images > 0 { return .ready(mediaKind: "images") }
        if videos == 1 { return .ready(mediaKind: "video") }
        if hasText { return .ready(mediaKind: "none") }
        return .empty
    }
}

/// Only unresolved user submissions, never settled feed data or comment bodies.
struct MomentsPending: Codable, Identifiable {
    let id: UUID
    let account: String
    let post: String
    let kind: String
    let createdAt: Date
    var expectedPostId: String? = nil
    var contentDigest: String? = nil
    var mediaCount: Int? = nil
    var hasShareCard: Bool? = nil
    var commentId: Int32? = nil

    static func contentDigest(for text: String) -> String {
        let normalized = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let digest = SHA256.hash(data: Data(normalized.utf8))
        return digest.map { String(format: "%02x", $0) }.joined()
    }

    func matchesPublishedPost(_ candidate: MomentPost, ownAccount: String) -> Bool {
        guard kind == "publish", account == ownAccount, let expectedPostId,
              candidate.publisher == ownAccount, candidate.remoteDeleted != true,
              candidate.deleteAccepted != true else { return false }
        return candidate.id == expectedPostId
    }
}
struct MomentsSubmissionLedger {
    private let url: URL
    init(url: URL) { self.url = url }
    static var device: Self {
        let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        return .init(url: root.appendingPathComponent("MomentsSubmissions.v1.json"))
    }
    func read() throws -> [MomentsPending] {
        guard FileManager.default.fileExists(atPath: url.path) else { return [] }
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? Int.max
        guard size <= 128 * 1024 else { throw CocoaError(.fileReadCorruptFile) }
        let bytes = try Data(contentsOf: url)
        guard bytes.count <= 128 * 1024 else { throw CocoaError(.fileReadCorruptFile) }
        let records = try JSONDecoder().decode([MomentsPending].self, from: bytes)
        guard records.count <= 128, Set(records.map(\.id)).count == records.count,
              records.allSatisfy(Self.valid) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return records
    }
    private func write(_ records: [MomentsPending]) throws {
        let bytes = try JSONEncoder().encode(records)
        guard records.count <= 128, bytes.count <= 128 * 1024 else { throw CocoaError(.fileWriteOutOfSpace) }
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        #if os(iOS)
        try bytes.write(to: url, options: [.atomic, .completeFileProtection])
        #else
        try bytes.write(to: url, options: .atomic)
        #endif
        let file = try FileHandle(forWritingTo: url)
        defer { try? file.close() }
        try file.synchronize()
    }
    /// Reserve a unique input to upstream post_client_id across restarts.
    /// A crash can waste a second, never reuse a previously issued timestamp.
    func reservePublishTime(account: String, now: Date = .now) throws -> UInt32 {
        let seconds = now.timeIntervalSince1970.rounded(.down)
        guard !account.isEmpty, let current = UInt32(exactly: seconds), current > 0,
              !((try read()).contains { $0.account == account && $0.kind == "publish" })
        else { throw CocoaError(.fileWriteUnknown) }
        let key = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        let clock = url.appendingPathExtension(key + ".clock")
        var previous: UInt32 = 0
        if FileManager.default.fileExists(atPath: clock.path) {
            guard try clock.resourceValues(forKeys: [.fileSizeKey]).fileSize == 4 else { throw CocoaError(.fileReadCorruptFile) }
            let bytes = try Data(contentsOf: clock)
            guard bytes.count == 4 else { throw CocoaError(.fileReadCorruptFile) }
            previous = bytes.reduce(0) { ($0 << 8) | UInt32($1) }
        }
        guard previous < UInt32.max, Int64(previous) - Int64(current) < 60 else { throw CocoaError(.fileWriteUnknown) }
        let stamp = max(current, previous + 1)
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        let bytes = withUnsafeBytes(of: stamp.bigEndian) { Data($0) }
        #if os(iOS)
        try bytes.write(to: clock, options: [.atomic, .completeFileProtection])
        #else
        try bytes.write(to: clock, options: .atomic)
        #endif
        let handle = try FileHandle(forWritingTo: clock)
        defer { try? handle.close() }
        try handle.synchronize()
        return stamp
    }

    func reserve(_ pending: MomentsPending) throws {
        var records = try read()
        guard Self.valid(pending), !records.contains(where: {
            $0.id == pending.id
                || ($0.account == pending.account && $0.post == pending.post)
                || (pending.kind == "publish" && $0.account == pending.account && $0.kind == "publish")
        }) else {
            throw CocoaError(.fileWriteFileExists)
        }
        records.append(pending)
        try write(records)
    }
    func updateExpectedPostId(_ id: UUID, account: String, postId: String) throws {
        guard Self.isCanonicalPostId(postId) else { throw CocoaError(.fileWriteUnknown) }
        var records = try read()
        guard let idx = records.firstIndex(where: { $0.id == id && $0.account == account }) else { return }
        guard records[idx].kind == "publish", records[idx].expectedPostId.map({ $0 == postId }) ?? true
        else { throw CocoaError(.fileWriteUnknown) }
        records[idx].expectedPostId = postId
        guard Self.valid(records[idx]) else { throw CocoaError(.fileWriteUnknown) }
        try write(records)
    }
    func finish(_ id: UUID, account: String) throws {
        try write(read().filter { $0.id != id || $0.account != account })
    }
    static func isCanonicalPostId(_ raw: String) -> Bool {
        guard let value = UInt64(raw), value != 0, String(value) == raw else { return false }
        return true
    }
    private static func isHexSha256(_ raw: String) -> Bool {
        raw.utf8.count == 64 && raw.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
    private static func valid(_ record: MomentsPending) -> Bool {
        guard !record.account.isEmpty && record.account.utf8.count <= 256 && !record.account.contains("\0") else {
            return false
        }
        if let expected = record.expectedPostId, !isCanonicalPostId(expected) {
            return false
        }
        if let digest = record.contentDigest, !isHexSha256(digest) {
            return false
        }
        if let mediaCount = record.mediaCount, !(0...128).contains(mediaCount) {
            return false
        }
        if record.commentId == 0 {
            return false
        }
        if record.kind == "publish" {
            guard let suffix = record.post.split(separator: ":", maxSplits: 1).last,
                  record.post.hasPrefix("publish:"),
                  suffix.utf8.count == 32,
                  suffix.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
                return false
            }
            return true
        }
        guard isCanonicalPostId(record.post) else { return false }
        return ["like", "unlike", "comment", "delete_comment", "delete_post"].contains(record.kind)
    }
}

/// Display metadata contains no download tokens. The native source is AEAD sealed
/// with an account/profile-scoped Keychain key and never decoded by Swift.
struct MomentArchiveRecord: Codable {
    let account: String
    let post: MomentPost?
    let sealed: String
    let schema: Int
    var valid: Bool { (1...9).contains(schema) && !account.isEmpty && sealed.utf8.count <= 1_500_000 &&
        !sealed.isEmpty && (post?.valid ?? true) && (post?.deleteAccepted != true || post?.publisher == account) }
}

/// UI limits, not server publishing limits. Hidden media do not create tiles.
enum MomentDisplayPolicy {
    static func visibleCount(total: Int, expanded: Bool) -> Int {
        max(0, min(total, expanded ? 128 : 9))
    }
    static func timestamp(_ seconds: UInt32, timeZone: TimeZone = .current) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = timeZone
        formatter.dateFormat = "yyyy-MM-dd HH:mm:ss"
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(seconds)))
    }
}

enum MomentCompositionKind: String {
    case empty = "空白", text = "文字", images = "图片", videos = "视频", shareCard = "分享卡片"
    case textImages = "图文", textVideos = "视频与文字", imagesVideos = "图片与视频", all = "图文视频"
    static func classify(text: String, images: Int, videos: Int, shareCard: MomentDraftShareCard? = nil) -> Self {
        if shareCard != nil { return .shareCard }
        return switch (!text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, images > 0, videos > 0) {
        case (false, false, false): .empty
        case (true, false, false): .text
        case (false, true, false): .images
        case (false, false, true): .videos
        case (true, true, false): .textImages
        case (true, false, true): .textVideos
        case (false, true, true): .imagesVideos
        case (true, true, true): .all
        }
    }
}

enum MomentsTimelineItem: Identifiable {
    case post(MomentPost)
    case collapsed(id: String, publisher: String, authorFallback: String, posts: [MomentPost])

    var id: String {
        switch self {
        case .post(let post): return post.id
        case .collapsed(let id, _, _, _): return id
        }
    }
}

enum MomentsFeedGrouping {
    static let marketingKeywords: [String] = [
        "代理", "招代理", "现货秒发", "清仓", "下单链接", "包邮", "V信咨询", "全网最低",
        "微商", "团购", "秒杀", "正品代购", "私信下单", "加V", "微信咨询"
    ]

    static func isMarketingPost(_ post: MomentPost) -> Bool {
        let text = post.content
        guard !text.isEmpty else { return false }
        let lowered = text.lowercased()
        return marketingKeywords.contains { lowered.contains($0.lowercased()) }
    }

    static func buildTimelineItems(
        posts: [MomentPost],
        ownAccount: String,
        collapseEnabled: Bool
    ) -> [MomentsTimelineItem] {
        guard collapseEnabled, !posts.isEmpty else {
            return posts.map { .post($0) }
        }
        var items: [MomentsTimelineItem] = []
        var idx = 0
        while idx < posts.count {
            let current = posts[idx]
            let publisher = current.publisher
            let isOwn = !ownAccount.isEmpty && publisher.caseInsensitiveCompare(ownAccount) == .orderedSame
            var end = idx + 1
            while end < posts.count && posts[end].publisher == publisher {
                end += 1
            }
            let run = Array(posts[idx..<end])
            if isOwn {
                items.append(contentsOf: run.map { .post($0) })
            } else if run.count >= 3 || (run.count == 2 && run.allSatisfy(isMarketingPost)) {
                let foldID = "fold-\(publisher)-\(run.first!.id)"
                items.append(.collapsed(id: foldID, publisher: publisher, authorFallback: current.title, posts: run))
            } else {
                items.append(contentsOf: run.map { .post($0) })
            }
            idx = end
        }
        return items
    }
}
