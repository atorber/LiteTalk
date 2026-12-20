import Foundation

struct FriendDiscovery: Codable, Equatable, Hashable, Sendable {
    let query: String
    let peer: String
    let reference: String?
    let validForSeconds: UInt32
    var nickname: String? = nil
    var alias: String? = nil
    var avatarUrl: String? = nil
    var sex: Int? = nil
    var province: String? = nil
    var city: String? = nil
    var country: String? = nil
    var signature: String? = nil
    var verifyFlag: UInt32? = nil
    var verifyInfo: String? = nil
    var matchType: UInt32? = nil
    var scene: UInt32? = nil
    var isOpenIM: Bool? = nil
    var openIMAppId: String? = nil
    var popupInfoMsg: String? = nil
    var candidates: [FriendDiscovery]? = nil

    var allCandidates: [FriendDiscovery] {
        if let candidates, !candidates.isEmpty {
            return candidates
        }
        return [self]
    }

    var displayName: String {
        let trimmed = nickname?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !trimmed.isEmpty { return trimmed }
        if let alias = alias?.trimmingCharacters(in: .whitespacesAndNewlines), !alias.isEmpty {
            return alias
        }
        return peer
    }

    var regionText: String? {
        let parts = [country, province, city]
            .compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        guard !parts.isEmpty else { return nil }
        return parts.joined(separator: " ")
    }

    var isWeCom: Bool { isOpenIM == true || peer.hasSuffix("@openim") }

    var isOfficialAccount: Bool {
        peer.hasPrefix("gh_") || ((verifyFlag ?? 0) & 0x8) != 0
    }

    var sourceDescription: String {
        switch scene ?? (matchType == 2 ? 15 : matchType == 1 ? 1 : 3) {
        case 15: return AppLanguage.text("通过搜索手机号")
        case 1: return AppLanguage.text("通过搜索 QQ 号")
        case 17: return AppLanguage.text("通过名片分享")
        default: return AppLanguage.text("通过搜索微信号")
        }
    }

    var isValid: Bool {
        if let candidates, !candidates.isEmpty {
            return Self.validQuery(query) && candidates.allSatisfy { $0.isSingleValid }
        }
        return isSingleValid
    }

    private var isSingleValid: Bool {
        guard Self.validQuery(query), Self.validIdentity(peer) else { return false }
        guard let reference else { return validForSeconds == 0 }
        return validForSeconds == 600 && Self.targetKey(peer) != nil && reference.utf8.count == 32 &&
            reference.utf8.allSatisfy { Self.idByte($0) }
    }

    private static func idByte(_ byte: UInt8) -> Bool {
        (48...57).contains(byte) || (65...90).contains(byte) || (97...122).contains(byte) || byte == 45 || byte == 95
    }

    static func validQuery(_ value: String) -> Bool {
        guard validIdentity(value) else { return false }
        let body = value.hasPrefix("+") ? Substring(value.dropFirst()) : Substring(value)
        return !body.isEmpty && body.utf8.allSatisfy(idByte)
    }

    static func normalizeQuery(_ raw: String) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return "" }
        let strippedSpaces = trimmed.replacingOccurrences(of: " ", with: "")
        let plusCount = strippedSpaces.filter { $0 == "+" }.count
        let looksPhone = strippedSpaces.allSatisfy { $0.isASCII && ($0.isNumber || $0 == "+" || $0 == "-") }
            && plusCount <= 1 && (!strippedSpaces.contains("+") || strippedSpaces.hasPrefix("+"))
        if looksPhone {
            return strippedSpaces.replacingOccurrences(of: "-", with: "")
        }
        return trimmed
    }

    static func targetKey(_ peer: String) -> String? {
        guard validIdentity(peer) else { return nil }
        if peer.hasSuffix("@openim") {
            let stem = peer.dropLast("@openim".count)
            return !stem.isEmpty && !stem.contains("@") && peer.utf8.count <= 256 ? peer.lowercased() : nil
        }
        let inner = peer.hasSuffix("@stranger") ? String(peer.dropLast(9)) : peer
        return inner.isEmpty || inner.contains("@") ? nil : inner.lowercased()
    }

    private static func validIdentity(_ value: String) -> Bool {
        (1...512).contains(value.utf8.count) &&
            !value.unicodeScalars.contains { forbidden($0) || CharacterSet.whitespacesAndNewlines.contains($0) }
    }

    static func validGreeting(_ value: String) -> Bool {
        value.utf8.count <= 4096 && !value.unicodeScalars.contains(where: forbidden)
    }

    private static func forbidden(_ scalar: Unicode.Scalar) -> Bool {
        scalar.properties.generalCategory == .control || [0x061c, 0x200e, 0x200f].contains(scalar.value) ||
            (0x202a...0x202e).contains(scalar.value) || (0x2066...0x2069).contains(scalar.value)
    }
}

struct FriendPrivacy: Codable, Equatable, Sendable {
    var chatsOnly = false
    var hideMyPosts = false
    var hideTheirPosts = false

    func valid(for peer: String) -> Bool {
        !peer.hasSuffix("@openim") || (!chatsOnly && !hideMyPosts)
    }

    var selectionWire: [String: Bool] {
        ["chatsOnly": chatsOnly, "hideMyPosts": hideMyPosts, "hideTheirPosts": hideTheirPosts]
    }

    var wire: [String: Bool]? {
        guard chatsOnly || hideMyPosts || hideTheirPosts else { return nil }
        return ["chats_only": chatsOnly, "hide_my_posts": hideMyPosts, "hide_their_posts": hideTheirPosts]
    }
}

enum FriendRequestOutcome: String, Codable, Equatable {
    case submitting, accepted, added, rejected, declined, notSubmitted, needsReview

    var blocksAnotherRequest: Bool {
        self == .submitting || self == .accepted || self == .added || self == .needsReview
    }

    var title: String {
        switch self {
        case .submitting, .needsReview: AppLanguage.text("申请结果待确认")
        case .accepted: AppLanguage.text("微信已接受申请，等待对方处理")
        case .added: AppLanguage.text("微信已确认添加，联系人资料以通讯录同步为准。")
        case .rejected: AppLanguage.text("微信未接受申请")
        case .declined: AppLanguage.text("已拒绝好友申请")
        case .notSubmitted: AppLanguage.text("申请未提交")
        }
    }
}

enum FriendIssue: Error { case unavailable, noUsableMatch }

struct ReviewedFriendSend: Equatable {
    let operation: String
    let fingerprint: String

    init?(operation: String, peer: String, greeting: String) {
        guard TextDelivery.protocolID(for: operation) != 0, FriendDiscovery.targetKey(peer) != nil,
              FriendDiscovery.validGreeting(greeting) else { return nil }
        self.operation = operation
        fingerprint = ForwardedRecord.hash(Data((peer + "\u{0}" + greeting).utf8))
    }
}

/// The verification ticket and greeting are never written here. The journal is
/// an account-scoped admission fence and local receipt history, not a claim of
/// current friendship or the complete account's friend-request list.
@MainActor
final class FriendRequestJournal {
    struct Record: Codable, Equatable, Identifiable {
        let operation: String
        let peer: String
        let submittedAt: UInt32
        var outcome: FriendRequestOutcome
        var reviewFingerprint: String? = nil
        var nickname: String? = nil
        var avatarURL: String? = nil
        var greeting: String? = nil

        var id: String { operation }
        var key: String? { FriendDiscovery.targetKey(peer) }
        var date: Date { Date(timeIntervalSince1970: Double(submittedAt)) }
    }

    private struct Document: Codable {
        let account: String
        let records: [Record]
    }

    private let account: String
    private let disk: any InboxPersistence
    private let database: SQLiteInbox?
    private var persistedRows: [SQLiteInbox.LocalRecord] = []
    private(set) var records: [Record] = []

    init(account: String, disk: any InboxPersistence, database: SQLiteInbox? = nil) throws {
        self.account = account
        self.disk = disk
        self.database = database
        let saved = try database?.localRecords(account, .friendRequests)
        let doc: Document
        if let saved {
            let decoded = try saved.map { row in
                let record = try JSONDecoder().decode(Record.self, from: row.value)
                guard record.operation == row.key else { throw FriendIssue.unavailable }
                return record
            }
            doc = .init(account: account, records: decoded)
        } else if let bytes = try disk.load() {
            doc = try JSONDecoder().decode(Document.self, from: bytes)
        } else {
            doc = .init(account: account, records: [])
        }
        let keys = doc.records.compactMap(\.key)
        guard doc.account == account, doc.records.count <= 512,
              keys.count == doc.records.count,
              !keys.contains(account.lowercased()),
              Set(doc.records.map(\.operation)).count == doc.records.count,
              doc.records.allSatisfy({
                  $0.submittedAt != 0 && TextDelivery.protocolID(for: $0.operation) != 0 &&
                    ($0.reviewFingerprint.map(AttachedFile.validDigest) ?? true)
              }),
              Dictionary(grouping: doc.records, by: \.key).values.allSatisfy({ records in
                  records.dropFirst().allSatisfy { $0.reviewFingerprint != nil && !$0.outcome.blocksAnotherRequest }
              }) else { throw FriendIssue.unavailable }
        if let database {
            if let saved {
                persistedRows = saved
            } else {
                let rows = try Self.sqlRows(doc.records)
                guard try database.importLocalRecords(account, .friendRequests, rows: rows)
                else { throw InboxError.conflictingReplay }
                persistedRows = rows
            }
        }
        records = doc.records
    }

    func record(for peer: String) -> Record? {
        guard let key = FriendDiscovery.targetKey(peer) else { return nil }
        return records.first { $0.key == key }
    }

    func reviewedRecord(operation: String) -> Record? {
        records.first { $0.operation == operation && $0.reviewFingerprint != nil }
    }

    func begin(peer: String, reviewed: ReviewedFriendSend? = nil,
               nickname: String? = nil, avatarURL: String? = nil, greeting: String? = nil,
               now: Date = Date()) throws -> Record {
        let stamp = now.timeIntervalSince1970.rounded(.down)
        guard let key = FriendDiscovery.targetKey(peer), key != account.lowercased(),
              record(for: peer)?.outcome.blocksAnotherRequest != true,
              stamp.isFinite, (1...Double(UInt32.max)).contains(stamp) else { throw FriendIssue.unavailable }
        let trimmedNick = nickname?.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedAvatar = avatarURL?.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedGreeting = greeting?.trimmingCharacters(in: .whitespacesAndNewlines)
        let record = Record(operation: reviewed?.operation ?? UUID().uuidString.lowercased(), peer: peer,
                            submittedAt: UInt32(stamp), outcome: .submitting, reviewFingerprint: reviewed?.fingerprint,
                            nickname: (trimmedNick?.isEmpty == false) ? trimmedNick : nil,
                            avatarURL: (trimmedAvatar?.isEmpty == false) ? trimmedAvatar : nil,
                            greeting: (trimmedGreeting?.isEmpty == false) ? trimmedGreeting : nil)
        let remainder = records.filter { $0.key != key || $0.reviewFingerprint != nil }
        guard remainder.count < 512, TextDelivery.protocolID(for: record.operation) != 0,
              !records.contains(where: { $0.operation == record.operation }) else { throw FriendIssue.unavailable }
        try commit([record] + remainder)
        return record
    }

    func finish(_ record: Record, outcome: FriendRequestOutcome) throws {
        guard outcome != .submitting, let index = records.firstIndex(of: record),
              records[index].outcome == .submitting else { throw FriendIssue.unavailable }
        var next = records
        next[index].outcome = outcome
        try commit(next)
    }

    private static func sqlRows(_ records: [Record]) throws -> [SQLiteInbox.LocalRecord] {
        try records.map { try .init(key: $0.operation, record: $0) }
    }

    private func commit(_ next: [Record]) throws {
        if let database {
            let rows = try Self.sqlRows(next)
            try database.changeLocalRecords(account, .friendRequests, from: persistedRows, to: rows)
            persistedRows = rows
        } else {
            try disk.save(JSONEncoder().encode(Document(account: account, records: next)))
        }
        records = next
    }
}

enum FriendRequestDirection: String, Codable, CaseIterable, Identifiable {
    case all, incoming, outgoing
    var id: Self { self }

    func includes(_ event: IncomingFriendEvent) -> Bool {
        self == .all || event.effectiveIncoming == (self == .incoming)
    }
}

/// The review queue freezes identity, not the private verification packet.
struct FriendAcceptanceSelection: Equatable {
    let peer: String
    let serverID: String
    let sourceHash: String

    init(_ event: IncomingFriendEvent) {
        peer = event.peer
        serverID = event.serverID
        sourceHash = event.sourceHash
    }

    var admissionKey: String { ForwardedRecord.hash(Data((peer + "\u{0}" + serverID + "\u{0}" + sourceHash).utf8)) }
}

struct FriendHistoryDeletion: Equatable {
    let account: String
    let peerKey: String
    let versions: [FriendAcceptanceSelection]

    var count: Int { versions.count }
}

enum FriendHistoryDeletionResult: Equatable {
    case deleted, changed, accepting, storageUnavailable, replayLimit

    var failureMessage: String? {
        switch self {
        case .deleted: nil
        case .changed: AppLanguage.text("申请记录已变化，请重新核对后再删除。")
        case .accepting: AppLanguage.text("正在接受这位用户的申请，请等提交结束后再删除。")
        case .storageUnavailable: AppLanguage.text("本机无法保存更改，申请记录未删除。")
        case .replayLimit: AppLanguage.text("本机防止旧记录重新出现的存储已达上限，申请记录未删除。")
        }
    }
}

enum FriendRequestDisplayStatus: Equatable {
    case pendingIncoming
    case added
    case waitingOutgoing
    case declined
    case expired
    case submitting
    case needsReview
    case unavailable
}

struct IncomingFriendEvent: Codable, Equatable, Identifiable {
    static let maxAge: TimeInterval = 259_200
    static let maxPacket = 32 * 1024

    let peer: String
    let serverID: String
    let timestamp: UInt32
    let greeting: String
    let incoming: Bool
    let eligible: Bool
    let sourceHash: String
    var protectedPacket: Data?
    var opcode: UInt32? = nil
    var scene: UInt32? = nil
    var msgFromMe: Bool? = nil
    var encryptedUsername: String? = nil
    var nickname: String? = nil
    var alias: String? = nil
    var avatarURL: String? = nil
    var bigAvatarURL: String? = nil
    var chatroomUsername: String? = nil
    var sourceUsername: String? = nil
    var sourceNickname: String? = nil
    var sex: UInt32? = nil
    var region: String? = nil
    var signature: String? = nil
    var suspiciousWarning: String? = nil
    var openIMAppId: String? = nil
    var openIMDescWordingId: String? = nil
    var corpName: String? = nil
    var openIMVerifyStatus: UInt32? = nil

    var id: String { peer + "\u{0}" + serverID }
    var peerKey: String? { FriendDiscovery.targetKey(peer) }
    var date: Date { Date(timeIntervalSince1970: Double(timestamp)) }
    // A local deletion survives overlapping sync without retaining the
    // greeting, verification material, or plaintext identity of the row.
    var replayIdentity: String? {
        peerKey.map { ForwardedRecord.hash(Data(($0 + "\u{0}" + serverID).utf8)) }
    }

    var isWeCom: Bool {
        peer.hasSuffix("@openim") || (openIMAppId?.isEmpty == false)
    }

    @MainActor
    func resolvedCorpName(in store: DemoStore) -> String? {
        let candidates = [
            store.snapshot.directory?.contacts[peer]?.corpName,
            corpName,
            extractPacketAttribute("openimdesc"),
        ]
        for candidate in candidates {
            if let trimmed = candidate?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty {
                return trimmed
            }
        }
        return nil
    }

    var effectiveNickname: String? {
        let trimmed = nickname?.trimmingCharacters(in: .whitespacesAndNewlines)
        return (trimmed?.isEmpty == false) ? trimmed : nil
    }

    var isMessageSentByMe: Bool {
        if let msgFromMe { return msgFromMe }
        return !incoming
    }

    var isVerifyRequestFromMe: Bool {
        switch opcode {
        case 6: return !isMessageSentByMe
        case 5, 1, 2: return isMessageSentByMe
        default: return !incoming
        }
    }

    var effectiveIncoming: Bool {
        !isVerifyRequestFromMe
    }

    private func extractPacketAttribute(_ name: String) -> String? {
        guard let packet = protectedPacket, !packet.isEmpty,
              let text = String(data: packet, encoding: .utf8) ?? String(data: packet, encoding: .isoLatin1) else {
            return nil
        }
        let pattern = "\\b\(NSRegularExpression.escapedPattern(for: name))=\"([^\"]*)\""
        guard let regex = try? NSRegularExpression(pattern: pattern),
              let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..<text.endIndex, in: text)),
              match.numberOfRanges > 1,
              let range = Range(match.range(at: 1), in: text) else {
            return nil
        }
        let raw = String(text[range])
            .replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&apos;", with: "'")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return raw.isEmpty ? nil : raw
    }

    var resolvedEncryptedUsername: String? {
        if let existing = encryptedUsername?.trimmingCharacters(in: .whitespacesAndNewlines), !existing.isEmpty {
            return existing
        }
        return extractPacketAttribute("encryptusername")
    }

    var encryptedPeerKey: String? {
        resolvedEncryptedUsername.flatMap(FriendDiscovery.targetKey)
    }

    var resolvedAvatarURL: String? {
        if let existing = avatarURL?.trimmingCharacters(in: .whitespacesAndNewlines), !existing.isEmpty {
            return existing
        }
        for attr in ["smallheadimgurl", "bigheadimgurl"] {
            if let url = extractPacketAttribute(attr),
               url.hasPrefix("https://") || url.hasPrefix("http://") {
                return url
            }
        }
        return nil
    }

    var sexLabel: String? {
        switch sex {
        case 1: return AppLanguage.text("男")
        case 2: return AppLanguage.text("女")
        default: return nil
        }
    }

    @MainActor
    func displayName(in store: DemoStore) -> String {
        if let profile = store.snapshot.directory?.contacts[peer] {
            if let remark = profile.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !remark.isEmpty {
                return remark
            }
            if let nick = profile.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nick.isEmpty {
                return nick
            }
        }
        if let effectiveNickname { return effectiveNickname }
        if let alias = alias?.trimmingCharacters(in: .whitespacesAndNewlines), !alias.isEmpty { return alias }
        return peer
    }

    @MainActor
    func sourceDescription(in store: DemoStore) -> String? {
        guard let scene else { return nil }
        let isIn = effectiveIncoming
        switch scene {
        case 3:
            return isIn ? AppLanguage.text("对方通过搜索微信号添加") : AppLanguage.text("通过搜索微信号添加")
        case 6:
            return AppLanguage.text("对方添加你为朋友")
        case 8, 14:
            if let roomID = chatroomUsername?.trimmingCharacters(in: .whitespacesAndNewlines), !roomID.isEmpty {
                let roomName = store.snapshot.directory?.contacts[roomID]?.nickname?
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if let roomName, !roomName.isEmpty {
                    return isIn ? "对方通过群聊“\(roomName)”添加" : "通过群聊“\(roomName)”添加"
                }
            }
            return isIn ? AppLanguage.text("对方通过群聊添加") : AppLanguage.text("通过群聊添加")
        case 10, 11, 13:
            return isIn ? AppLanguage.text("对方通过手机通讯录添加") : AppLanguage.text("通过手机通讯录添加")
        case 15:
            return isIn ? AppLanguage.text("对方通过搜索手机号添加") : AppLanguage.text("通过搜索手机号添加")
        case 17:
            let sharer = sourceNickname?.trimmingCharacters(in: .whitespacesAndNewlines)
                ?? sourceUsername?.trimmingCharacters(in: .whitespacesAndNewlines)
            if let sharer, !sharer.isEmpty {
                return isIn ? "对方通过\(sharer)分享的名片添加" : "通过\(sharer)分享的名片添加"
            }
            return isIn ? AppLanguage.text("对方通过名片分享添加") : AppLanguage.text("通过名片分享添加")
        case 18:
            return isIn ? AppLanguage.text("对方通过附近的人添加") : AppLanguage.text("通过附近的人添加")
        case 25:
            return isIn ? AppLanguage.text("对方通过漂流瓶添加") : AppLanguage.text("通过漂流瓶添加")
        case 30:
            return isIn ? AppLanguage.text("对方通过扫一扫添加") : AppLanguage.text("通过扫一扫添加")
        default:
            return nil
        }
    }

    var isValid: Bool {
        guard peerKey != nil, TextDelivery.validServerID(serverID), timestamp != 0,
              FriendDiscovery.validGreeting(greeting), Self.validFingerprint(sourceHash),
              !eligible || incoming else { return false }
        if let protectedPacket {
            return eligible && !protectedPacket.isEmpty && protectedPacket.count <= Self.maxPacket &&
                ForwardedRecord.hash(protectedPacket) == sourceHash
        }
        return true
    }

    func fresh(at now: Date) -> Bool {
        let age = now.timeIntervalSince1970 - Double(timestamp)
        return age.isFinite && (0...Self.maxAge).contains(age)
    }

    func sameEvent(as other: Self) -> Bool {
        peer == other.peer &&
            serverID == other.serverID &&
            timestamp == other.timestamp &&
            greeting == other.greeting &&
            effectiveIncoming == other.effectiveIncoming &&
            (eligible == other.eligible || (!effectiveIncoming && opcode == 6)) &&
            sourceHash == other.sourceHash
    }

    func mergingMetadata(from newer: Self) -> Self {
        var copy = self
        if copy.opcode == nil { copy.opcode = newer.opcode }
        if copy.scene == nil { copy.scene = newer.scene }
        if copy.msgFromMe == nil { copy.msgFromMe = newer.msgFromMe }
        if copy.encryptedUsername == nil { copy.encryptedUsername = newer.encryptedUsername }
        if copy.nickname == nil { copy.nickname = newer.nickname }
        if copy.alias == nil { copy.alias = newer.alias }
        if copy.avatarURL == nil { copy.avatarURL = newer.avatarURL }
        if copy.bigAvatarURL == nil { copy.bigAvatarURL = newer.bigAvatarURL }
        if copy.chatroomUsername == nil { copy.chatroomUsername = newer.chatroomUsername }
        if copy.sourceUsername == nil { copy.sourceUsername = newer.sourceUsername }
        if copy.sourceNickname == nil { copy.sourceNickname = newer.sourceNickname }
        if copy.sex == nil { copy.sex = newer.sex }
        if copy.region == nil { copy.region = newer.region }
        if copy.signature == nil { copy.signature = newer.signature }
        if copy.suspiciousWarning == nil { copy.suspiciousWarning = newer.suspiciousWarning }
        if copy.openIMAppId == nil { copy.openIMAppId = newer.openIMAppId }
        if copy.openIMDescWordingId == nil { copy.openIMDescWordingId = newer.openIMDescWordingId }
        if copy.corpName == nil { copy.corpName = newer.corpName }
        if copy.openIMVerifyStatus == nil { copy.openIMVerifyStatus = newer.openIMVerifyStatus }
        return copy
    }

    static func ordered(_ left: Self, _ right: Self) -> Bool {
        if left.timestamp != right.timestamp { return left.timestamp > right.timestamp }
        if let a = UInt64(left.serverID), let b = UInt64(right.serverID), a != b { return a > b }
        return left.peer < right.peer
    }

    static func validFingerprint(_ value: String) -> Bool {
        value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
}

struct FriendAcceptanceRecord: Codable, Equatable {
    let peer: String
    let serverID: String
    let sourceHash: String
    let operation: String
    var outcome: FriendRequestOutcome

    var peerKey: String? { FriendDiscovery.targetKey(peer) }

    func matches(_ event: IncomingFriendEvent) -> Bool {
        peer == event.peer && serverID == event.serverID && sourceHash == event.sourceHash
    }

    var isValid: Bool {
        peerKey != nil && TextDelivery.validServerID(serverID) && IncomingFriendEvent.validFingerprint(sourceHash) &&
            TextDelivery.protocolID(for: operation) != 0
    }
}

@MainActor
protocol FriendAcceptanceDriver {
    var account: String { get }
    func submitFriendAcceptance(_ record: FriendAcceptanceRecord,
                                request: IncomingFriendEvent, privacy: FriendPrivacy) async -> FriendRequestOutcome
    func submitFriendRejection(_ record: FriendAcceptanceRecord,
                               request: IncomingFriendEvent) async -> FriendRequestOutcome
    func submitFriendReply(_ request: IncomingFriendEvent, text: String) async -> FriendRequestOutcome
}

extension FriendAcceptanceDriver {
    func submitFriendRejection(_ record: FriendAcceptanceRecord,
                               request: IncomingFriendEvent) async -> FriendRequestOutcome {
        .notSubmitted
    }

    func submitFriendReply(_ request: IncomingFriendEvent, text: String) async -> FriendRequestOutcome {
        .notSubmitted
    }
}
