import ChatCore
import CryptoKit
import WeChatTransport
import CoreGraphics
import Foundation
import Network
#if os(iOS)
import AVFoundation
import AVKit
import ImageIO
import UIKit
import UserNotifications
import WebKit
#endif

struct GroupActionError: Error, LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

enum ContactCardSendIssue: Error { case rejected, unconfirmed }

extension NativeWorkspace {
    #if os(iOS)
    func avatarRequest(peer: String, room: String?, store: DemoStore) -> ContactAvatarRequest? {
        let epoch = avatarEpoch
        guard avatarConfigured, !cleaningLocalStorage, phase == .connected, inbox === store, appInForeground, canAccessPairingData,
              receptionGeneration != 0, !peer.isEmpty, peer.utf8.count <= 128,
              store.contactRemovalAttempt(for: peer) == nil else { return nil }
        let isSelf = !account.isEmpty && peer.caseInsensitiveCompare(account) == .orderedSame
        let family = ConversationCategory.peerFamily(peer)
        let isServerBuiltin = room == nil && family == 1 && Chat.isServerAvatarBuiltinPeer(peer)
        guard family == 3 || family == 4 || isServerBuiltin ||
              (room == nil && ((family == 2 && peer.hasSuffix("@chatroom")) || (family == 5 && peer.hasSuffix("@app")))) else { return nil }
        if let room {
            guard !store.isContactRemoved(peer),
                  room.hasSuffix("@chatroom"), store.knownGroupChat(room) != nil,
                  let roster = store.roster(for: room), roster.complete,
                  roster.members.contains(where: { $0.id == account }),
                  roster.members.contains(where: { $0.id == peer }) else { return nil }
        } else if !isSelf {
            let alwaysAllowedBuiltin = peer == Chat.fileTransferID || peer == "weixin" ||
                peer == "brandsessionholder" || peer == "brandservicesessionholder" ||
                peer == "service_officialaccounts" || peer == "notifymessage"
            guard store.canMessageIdentity(peer) || store.canViewLocalThread(peer) ||
                  (isServerBuiltin && (store.isKnownIdentity(peer) || alwaysAllowedBuiltin)) else { return nil }
        }
        return .init(key: .init(peer: peer, room: room), epoch: epoch)
    }

    nonisolated private static func decodePreparedAvatar(_ pixels: Data) -> (image: UIImage, cost: Int)? {
        guard let image = UIImage(data: pixels), let bitmap = image.cgImage,
              let cost = ContactAvatarMemoryPolicy.cost(
                width: bitmap.width, height: bitmap.height, bytesPerRow: bitmap.bytesPerRow
              ) else { return nil }
        let prepared = image.preparingForDisplay() ?? image
        return (prepared, cost)
    }

    private func decodeAvatar(_ pixels: Data) -> (image: UIImage, cost: Int)? {
        guard let image = UIImage(data: pixels), let bitmap = image.cgImage,
              let cost = ContactAvatarMemoryPolicy.cost(
                width: bitmap.width, height: bitmap.height, bytesPerRow: bitmap.bytesPerRow
              ) else { return nil }
        return (image, cost)
    }

    func cachedAvatarInMemory(peer: String, room: String?, store: DemoStore) -> UIImage? {
        guard !cleaningLocalStorage, !account.isEmpty,
              (inbox === store || messageInboxForDisplay === store),
              !peer.isEmpty, peer.utf8.count <= 128 else { return nil }
        return avatarCache.get(ContactAvatarKey(peer: peer, room: room), at: .now)?.value
    }

    func loadDiskCachedAvatar(peer: String, room: String?, store: DemoStore) async -> UIImage? {
        guard !cleaningLocalStorage, !account.isEmpty,
              (inbox === store || messageInboxForDisplay === store),
              !peer.isEmpty, peer.utf8.count <= 128 else { return nil }
        let key = ContactAvatarKey(peer: peer, room: room)
        if let hit = avatarCache.get(key, at: .now)?.value { return hit }
        guard let diskCache = avatarDiskCache else { return nil }
        let loaded = await Task.detached(priority: .utility) { () -> (image: UIImage, cost: Int, refreshAfter: TimeInterval)? in
            guard let stored = diskCache.read(key),
                  let decoded = Self.decodePreparedAvatar(stored.pixels) else { return nil }
            diskCache.recordUse(key)
            return (decoded.image, decoded.cost, stored.refreshAfter)
        }.value
        guard let loaded else { return nil }
        avatarCache.put(loaded.image, for: key, at: .now, lifetime: .seconds(max(60, loaded.refreshAfter)), cost: loaded.cost)
        return loaded.image
    }

    func cachedAvatarForDisplay(peer: String, room: String?, store: DemoStore) -> UIImage? {
        guard !cleaningLocalStorage, !account.isEmpty,
              (inbox === store || messageInboxForDisplay === store),
              !peer.isEmpty, peer.utf8.count <= 128 else { return nil }
        let key = ContactAvatarKey(peer: peer, room: room)
        if let hit = avatarCache.get(key, at: .now) { return hit.value }
        guard let stored = avatarDiskCache?.read(key), let decoded = decodeAvatar(stored.pixels) else { return nil }
        avatarDiskCache?.recordUse(key)
        avatarCache.put(decoded.image, for: key, at: .now, lifetime: .seconds(max(60, stored.refreshAfter)), cost: decoded.cost)
        return decoded.image
    }

    func cachedAvatar(_ avatar: ContactAvatarRequest, store: DemoStore) -> UIImage? {
        let key = avatar.key
        guard avatarRequest(peer: key.peer, room: key.room, store: store) == avatar else { return nil }
        if let hit = avatarCache.get(key, at: .now) { return hit.value }
        guard let stored = avatarDiskCache?.read(key), let decoded = decodeAvatar(stored.pixels) else { return nil }
        avatarDiskCache?.recordUse(key)
        if stored.refreshAfter > 0 {
            avatarCache.put(decoded.image, for: key, at: .now, lifetime: .seconds(stored.refreshAfter), cost: decoded.cost)
        }
        return decoded.image
    }

    func loadAvatar(_ avatar: ContactAvatarRequest, store: DemoStore) async -> (image: UIImage?, refreshAfter: Duration) {
        let key = avatar.key
        let retry = ContactAvatarDiskCache.retryInterval
        func currentAvatar() -> Bool {
            !Task.isCancelled && avatarRequest(peer: key.peer, room: key.room, store: store) == avatar
        }
        let deadline = ContinuousClock.now + .seconds(16)
        while currentAvatar() {
            let now = ContinuousClock.now
            if let cached = avatarCache.get(key, at: now) {
                return (cached.value, max(.seconds(1), now.duration(to: cached.expires)))
            }
            if !avatarInFlight && !syncing && activeScopedSends == 0 &&
                store.directoryStatus != .loading && !updatingContactChanges &&
                !updatingDirectoryNames && !updatingConversationMetadata && voiceDisplay == nil { break }
            guard ContinuousClock.now < deadline else { return (nil, .seconds(30)) }
            try? await Task.sleep(for: .milliseconds(150))
        }
        guard currentAvatar(), let owner = link else { return (nil, retry) }
        avatarInFlight = true
        defer { avatarInFlight = false }
        let lease = self.lease, generation = receptionGeneration
        var command: [String: Any] = ["action": "avatar_preview", "generation": generation, "peer": key.peer]
        if let room = key.room { command["room"] = room }
        let reply = try? await owner.call(command)
        guard receiving(owner, lease, generation), currentAvatar() else { return (nil, retry) }
        if let reply, !acceptsRead(reply, owner: owner, request: lease) { return (nil, retry) }
        if reply?.kind == "avatar_preview", let verified = reply?.avatar, verified.matches(key) {
            let decoded = await Task.detached(priority: .utility) {
                Self.decodePreparedAvatar(verified.pixels)
            }.value
            guard receiving(owner, lease, generation), currentAvatar(), let decoded else { return (nil, retry) }
            try? avatarDiskCache?.write(verified.pixels, for: key)
            let refresh: Duration = .seconds(key.room == nil ? ContactAvatarDiskCache.refreshInterval : 900)
            avatarCache.put(decoded.image, for: key, at: .now, lifetime: refresh, cost: decoded.cost)
            return (decoded.image, refresh)
        }
        // Keep showing a cached thumbnail during transient failures.
        let temporary = reply == nil || reply?.error == "busy" || reply?.error == "transport_unavailable"
        let delay = temporary ? ContactAvatarDiskCache.temporaryRetryInterval : retry
        let diskCache = avatarDiskCache
        let stale = await Task.detached(priority: .utility) { () -> (image: UIImage, cost: Int)? in
            guard let stored = diskCache?.read(key),
                  let decoded = Self.decodePreparedAvatar(stored.pixels) else { return nil }
            diskCache?.recordUse(key)
            return decoded
        }.value
        guard currentAvatar() else { return (nil, delay) }
        avatarCache.put(stale?.image, for: key, at: .now, lifetime: delay, cost: stale?.cost ?? 0)
        return (stale?.image, delay)
    }

    func channelsCoverRequest(_ key: MessageKey, in store: DemoStore, cachedOnly: Bool = false) -> ChannelsCoverRequest? {
        let epoch = avatarEpoch
        guard channelsCoverConfigured, !cleaningLocalStorage, phase == .connected, inbox === store, appInForeground,
              receptionGeneration != 0, let evidence = store.channelsCoverEvidence(for: key, cachedOnly: cachedOnly) else { return nil }
        return .init(key: key, epoch: epoch, evidence: evidence)
    }

    func loadChannelsCover(_ cover: ChannelsCoverRequest, store: DemoStore, permits: () -> Bool) async -> ChannelsCoverRead<UIImage> {
        let key = cover.key
        func currentCover() -> Bool {
            !Task.isCancelled && permits() && channelsCoverRequest(key, in: store) == cover
        }
        let diskSlot = AccountMediaCache.Slot(account: account, key: key, variant: "channels-cover", packet: cover.evidence)
        if let cached = channelsCoverCache.get(cover, at: .now)?.value { return cached }
        if let diskBytes = await AccountMediaCache.shared.load(diskSlot, format: "channels-cover", maximum: 4 * 1024 * 1024),
           let decoded = UIImage(data: diskBytes),
           decoded.size.width > 0, decoded.size.height > 0,
           decoded.size.width <= 512, decoded.size.height <= 512 {
            guard currentCover() else { return .unavailable }
            let outcome: ChannelsCoverRead<UIImage> = .ready(decoded)
            channelsCoverCache.put(outcome, for: cover, at: .now, lifetime: .seconds(900))
            return outcome
        }
        let deadline = ContinuousClock.now + .seconds(8)
        while currentCover() {
            if let cached = channelsCoverCache.get(cover, at: .now)?.value { return cached }
            guard channelsCoverBudget > 0 else { return .unavailable }
            if !avatarInFlight, !syncing, activeScopedSends == 0, !updatingContactChanges,
               !updatingDirectoryNames, !updatingConversationMetadata, automaticMediaTask == nil,
               voiceDisplay == nil, incomingCallNotice == nil, incomingConference == nil { break }
            guard ContinuousClock.now < deadline else { return .retry(.now + ChannelsCoverRetryPolicy.delay) }
            try? await Task.sleep(for: .milliseconds(150))
        }
        guard currentCover(), let owner = link else { return .unavailable }
        avatarInFlight = true
        channelsCoverBudget -= 1
        defer { avatarInFlight = false }
        let lease = self.lease, generation = receptionGeneration
        let reply = try? await owner.call([
            "action": "channels_cover", "generation": generation, "media": pictureLookup(key, packet: cover.evidence)
        ])
        guard receiving(owner, lease, generation), currentCover() else { return .unavailable }
        if let reply, !acceptsRead(reply, owner: owner, request: lease) { return .unavailable }
        let now = ContinuousClock.now
        let outcome: ChannelsCoverRead<UIImage>
        let lifetime: Duration
        if reply?.kind == "channels_cover", let received = reply?.channelsCover, received.matches(key),
           let decoded = UIImage(data: received.pixels), decoded.size.width > 0, decoded.size.height > 0,
           decoded.size.width <= 512, decoded.size.height <= 512 {
            await AccountMediaCache.shared.save(diskSlot, data: received.pixels, format: "channels-cover")
            guard currentCover() else { return .unavailable }
            outcome = .ready(decoded)
            lifetime = .seconds(900)
        } else if ChannelsCoverRetryPolicy.isTemporary(error: reply?.error, missingReply: reply == nil) {
            outcome = .retry(now + ChannelsCoverRetryPolicy.delay)
            lifetime = ChannelsCoverRetryPolicy.delay
        } else {
            outcome = .unavailable
            lifetime = .seconds(90)
        }
        channelsCoverCache.put(outcome, for: cover, at: now, lifetime: lifetime)
        return outcome
    }
    #endif
    private func friendRequestJournal() throws -> FriendRequestJournal {
        if let friendJournal { return friendJournal }
        let path = try DiskInbox.appSupport(for: account).url.deletingPathExtension()
            .appendingPathExtension("friend-requests.json")
        let journal = try FriendRequestJournal(account: account, disk: DiskInbox(url: path),
                                               database: SQLiteInbox.appSupport(for: account))
        friendJournal = journal
        return journal
    }

    func friendRequestHistory() throws -> [FriendRequestJournal.Record] {
        guard phase == .connected else { throw FriendIssue.unavailable }
        return try friendRequestJournal().records
    }

    func forgetFriendDiscovery() {
        friendDiscovery = nil
        friendDiscoveryEpoch = UUID()
    }

    func discoverFriend(_ wxID: String) async throws -> FriendDiscovery {
        try await discoverFriend(wxID, permitted: { true })
    }

    func discoverFriend(_ wxID: String, permitted: () -> Bool) async throws -> FriendDiscovery {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !discoveringFriend, !submittingFriend, !workingContactEdit,
              FriendDiscovery.validQuery(wxID), permitted()
        else { throw FriendIssue.unavailable }
        forgetFriendDiscovery()
        let generation = friendDiscoveryEpoch
        let request = lease
        let start = ContinuousClock.now
        discoveringFriend = true
        activeScopedSends += 1
        defer { discoveringFriend = false; activeScopedSends -= 1 }
        let reply = try await owner.call(["action":"discover_friend", "query":wxID])
        guard acceptsRead(reply, owner: owner, request: request), generation == friendDiscoveryEpoch, permitted()
        else { throw FriendIssue.unavailable }
        if reply.error == "rejected" { throw FriendIssue.noUsableMatch }
        guard reply.kind == "discovery", let result = reply.discovery, result.query == wxID, result.isValid
        else { throw FriendIssue.unavailable }
        if result.allCandidates.contains(where: { $0.reference != nil }) {
            friendDiscovery = (result, start.advanced(by: .seconds(Int64(max(result.validForSeconds, result.allCandidates.map(\.validForSeconds).max() ?? 0)))))
        }
        return result
    }

    func prepareCardFriend(peer: String, messageID: String, packet: Data) async throws -> FriendDiscovery {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0, !discoveringFriend, !submittingFriend else {
            throw FriendIssue.unavailable
        }
        forgetFriendDiscovery()
        let generation = friendDiscoveryEpoch
        let request = lease
        let start = ContinuousClock.now
        discoveringFriend = true
        activeScopedSends += 1
        defer { discoveringFriend = false; activeScopedSends -= 1 }
        let reply = try await owner.call([
            "action": "prepare_card_friend",
            "generation": receptionGeneration,
            "peer": peer,
            "message_id": messageID,
            "packet": packet.base64EncodedString(),
        ])
        guard acceptsRead(reply, owner: owner, request: request), generation == friendDiscoveryEpoch else {
            throw FriendIssue.unavailable
        }
        if reply.error == "rejected" { throw FriendIssue.noUsableMatch }
        guard reply.kind == "discovery", let result = reply.discovery, result.isValid else {
            throw FriendIssue.unavailable
        }
        if result.reference != nil {
            friendDiscovery = (result, start.advanced(by: .seconds(Int64(result.validForSeconds))))
        }
        return result
    }

    func sendContactCard(to recipient: String, contactUsername: String, store: DemoStore, lease request: UUID) async throws -> String {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              connectedInboxLease(store: store) == request, store.canMessageIdentity(recipient),
              store.permitsContactCard(contactUsername), let owner = link, receptionGeneration != 0 else {
            throw NativeIssue.unavailable
        }
        let generation = receptionGeneration
        let operation = UUID().uuidString.lowercased()
        let clientID = TextDelivery.protocolID(for: operation)
        let createdAt = UInt32(max(1, Int(Date().timeIntervalSince1970)))
        var payload: [String: Any] = [
            "action": "send_contact_card",
            "generation": generation,
            "recipient": recipient,
            "contact_username": contactUsername == account ? "self" : contactUsername,
            "client_id": clientID,
            "created_at": createdAt,
        ]
        // A card may disclose the contact's nickname, never our private remark or alias.
        let target = contactUsername == "self" ? account : contactUsername
        if let inbox, inbox.snapshot.account == account, !inbox.isContactRemoved(target) {
            let row = inbox.snapshot.directory?.contacts[target]
            let stored = row?.id == target ? row?.nickname : nil
            if let nick = (stored ?? (target == account ? ownNickname : nil))?.trimmingCharacters(in: .whitespacesAndNewlines),
               DirectoryCache.validLabel(nick) {
                payload["nickname_hint"] = ["account": account, "username": target, "nickname": nick]
            }
        }
        let reply = try await owner.call(payload)
        guard acceptsRead(reply, owner: owner, request: request), receiving(owner, request, generation),
              connectedInboxLease(store: store) == request else {
            throw NativeIssue.unavailable
        }
        if reply.kind == "contact_card_rejected" { throw ContactCardSendIssue.rejected }
        guard reply.kind == "contact_card_sent", reply.accepted == true,
              let id = reply.serverID, let value = UInt64(id), value > 0, String(value) == id
        else { throw ContactCardSendIssue.unconfirmed }
        await refresh()
        guard acceptsRead(reply, owner: owner, request: request), receiving(owner, request, generation),
              connectedInboxLease(store: store) == request else {
            throw ContactCardSendIssue.unconfirmed
        }
        return id
    }

    func submitFriend(_ selected: FriendDiscovery, greeting: String, privacy: FriendPrivacy) async -> FriendRequestOutcome {
        await submitFriend(selected, greeting: greeting, privacy: privacy, reviewed: nil, permitted: { true })
    }

    func submitFriend(_ selected: FriendDiscovery, greeting: String, privacy: FriendPrivacy,
                      reviewed: ReviewedFriendSend?, permitted: () -> Bool) async -> FriendRequestOutcome {
        guard !Task.isCancelled, phase == .connected, let owner = link, !discoveringFriend, !submittingFriend, !workingContactEdit,
              selected.isValid, privacy.valid(for: selected.peer), let ref = selected.reference, let proof = friendDiscovery,
              (proof.match == selected || proof.match.allCandidates.contains(selected)),
              ContinuousClock.now < proof.until,
              FriendDiscovery.validGreeting(greeting), permitted(),
              let journal = try? friendRequestJournal()
        else { return .notSubmitted }
        if let reviewed {
            guard ReviewedFriendSend(operation: reviewed.operation, peer: selected.peer, greeting: greeting) == reviewed
            else { return .notSubmitted }
            if let receipt = journal.reviewedRecord(operation: reviewed.operation) {
                guard receipt.peer == selected.peer, receipt.reviewFingerprint == reviewed.fingerprint else { return .notSubmitted }
                return receipt.outcome == .submitting ? .needsReview : receipt.outcome
            }
        }
        guard let record = try? journal.begin(
            peer: selected.peer,
            reviewed: reviewed,
            nickname: selected.nickname,
            avatarURL: selected.avatarUrl,
            greeting: greeting
        ) else { return .notSubmitted }
        let request = lease
        forgetFriendDiscovery()
        submittingFriend = true
        activeScopedSends += 1
        defer { submittingFriend = false; activeScopedSends -= 1 }
        var intent: [String: Any] = [
            "operation":record.operation, "account":account, "peer":selected.peer,
            "reference":ref, "greeting":greeting
        ]
        if let fields = privacy.wire { intent["privacy"] = fields }
        let outcome: FriendRequestOutcome
        do {
            let reply = try await owner.call(["action":"send_friend_request", "intent":intent])
            switch reply.kind {
            case "friend_request_added": outcome = .added
            case "friend_request_accepted": outcome = .accepted
            case "rejected": outcome = .rejected
            case "not_submitted": outcome = .notSubmitted
            default: outcome = .needsReview
            }
            if current(owner, request), reply.error == "approval_required" {
                retire(as: .failed(issue(reply.error)))
            }
        } catch { outcome = .needsReview }
        do { try journal.finish(record, outcome: outcome); return outcome }
        catch { return .needsReview }
    }

    func submitFriendAcceptance(_ record: FriendAcceptanceRecord, request: IncomingFriendEvent,
                                privacy: FriendPrivacy) async -> FriendRequestOutcome {
        await submitFriendAcceptance(record, request: request, privacy: privacy, permitted: { true })
    }

    #if os(iOS)
    #endif

    private func submitFriendAcceptance(_ record: FriendAcceptanceRecord, request: IncomingFriendEvent,
                                        privacy: FriendPrivacy, permitted: () -> Bool) async -> FriendRequestOutcome {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !syncing, !discoveringFriend, !submittingFriend, !workingContactEdit, let packet = request.protectedPacket,
              privacy.valid(for: request.peer), inbox?.ownsPendingAcceptance(record, request: request) == true,
              permitted() else { return .notSubmitted }
        let leaseToken = lease
        submittingFriend = true
        activeScopedSends += 1
        defer { submittingFriend = false; activeScopedSends -= 1 }
        var contact: [String: Any] = [
            "account":account, "operation":record.operation, "peer":record.peer,
            "server_id":record.serverID, "packet":packet.base64EncodedString()
        ]
        if let fields = privacy.wire { contact["privacy"] = fields }
        do {
            let reply = try await owner.call(["action":"accept_incoming_friend", "intent":contact])
            if current(owner, leaseToken), reply.error == "approval_required" {
                retire(as: .failed(issue(reply.error)))
            }
            switch reply.kind {
            case "friend_request_accepted": return .accepted
            case "not_submitted": return .notSubmitted
            case "rejected": return .rejected
            default: return .needsReview
            }
        } catch { return .needsReview }
    }

    func submitFriendRejection(_ record: FriendAcceptanceRecord,
                               request: IncomingFriendEvent) async -> FriendRequestOutcome {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !syncing, !discoveringFriend, !submittingFriend, !workingContactEdit,
              let packet = request.protectedPacket,
              inbox?.ownsPendingAcceptance(record, request: request) == true else { return .notSubmitted }
        let leaseToken = lease
        submittingFriend = true
        activeScopedSends += 1
        defer { submittingFriend = false; activeScopedSends -= 1 }
        let intent: [String: Any] = [
            "account": account,
            "operation": record.operation,
            "peer": record.peer,
            "server_id": record.serverID,
            "packet": packet.base64EncodedString()
        ]
        do {
            let reply = try await owner.call(["action": "reject_incoming_friend", "intent": intent])
            if current(owner, leaseToken), reply.error == "approval_required" {
                retire(as: .failed(issue(reply.error)))
            }
            switch reply.kind {
            case "friend_request_accepted": return .declined
            case "not_submitted": return .notSubmitted
            case "rejected": return .declined
            default: return .needsReview
            }
        } catch { return .needsReview }
    }

    func submitFriendReply(_ request: IncomingFriendEvent, text: String) async -> FriendRequestOutcome {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !syncing, !discoveringFriend, !submittingFriend, !workingContactEdit,
              !trimmed.isEmpty, !request.peer.hasSuffix("@openim"),
              let packet = request.protectedPacket else { return .notSubmitted }
        let leaseToken = lease
        submittingFriend = true
        activeScopedSends += 1
        defer { submittingFriend = false; activeScopedSends -= 1 }
        let intent: [String: Any] = [
            "account": account,
            "operation": UUID().uuidString.lowercased(),
            "peer": request.peer,
            "server_id": request.serverID,
            "packet": packet.base64EncodedString(),
            "reply_text": trimmed
        ]
        do {
            let reply = try await owner.call(["action": "reply_incoming_friend", "intent": intent])
            if current(owner, leaseToken), reply.error == "approval_required" {
                retire(as: .failed(issue(reply.error)))
            }
            switch reply.kind {
            case "friend_request_accepted": return .accepted
            case "not_submitted": return .notSubmitted
            case "rejected": return .rejected
            default: return .needsReview
            }
        } catch { return .needsReview }
    }

    func refreshAfterFriendAccepted(peer: String, remark: String? = nil) async {
        guard phase == .connected else { return }
        if peer.hasSuffix("@openim") {
            await syncOpenIMContacts(force: true)
        } else {
            _ = await refreshContact(peer)
        }
        if let trimmed = remark?.trimmingCharacters(in: .whitespacesAndNewlines),
           !trimmed.isEmpty,
           !peer.hasSuffix("@openim"),
           let inbox,
           ContactRemarkSnapshot.validRemark(trimmed),
           let baseline = try? await loadContactRemark(peer) {
            _ = await inbox.updateContactRemark(from: baseline, desired: trimmed, using: self)
        }
        await refresh()
    }

    #if os(iOS)
    @discardableResult
    func invalidateAvatarIfDigestChanged(
        peer: String,
        previousDigest: String?,
        newDigest: String?,
        bumpEpoch: Bool = true
    ) -> Bool {
        guard let newDigest, !newDigest.isEmpty,
              let previousDigest, !previousDigest.isEmpty,
              previousDigest != newDigest else { return false }
        avatarDiskCache?.invalidate(.init(peer: peer, room: nil))
        avatarCache.invalidate { $0.peer == peer }
        if bumpEpoch {
            avatarEpoch = UUID()
        }
        return true
    }
    #endif

    func refreshDirectory() async {
        guard let owner = link, let inbox, inbox.directoryStatus != .loading else { return }
        let request = lease, generation = receptionGeneration
        guard generation != 0, receiving(owner, request, generation) else { return }
        await syncDirectory(owner, inbox: inbox, request: request, generation: generation, pageLimit: 4)
        await syncOpenIMContacts(force: true)
        let labelsOk = await refreshContactLabels()
        if (labelsOk || !inbox.contactLabels().isEmpty), !inbox.pendingContactLabelPeers().isEmpty {
            await refreshMissingContactLabels(in: inbox)
        }
        // A stale inventory page alone cannot restore a removed relationship.
        // Resolve a few returning IDs with authenticated full contact reads.
        guard current(owner, request), self.inbox === inbox, !Task.isCancelled,
              inbox.directoryStatus == .updated || inbox.directoryStatus == .partial else { return }
        for peer in inbox.contactsReappearingInDirectory().prefix(4) {
            guard receiving(owner, request, generation), !workingContactEdit else { return }
            _ = try? await loadContactRemoval(peer)
        }
        await refreshPinnedStates(in: inbox)
        if inbox.directoryStatus == .updated {
            schedulePeerStatusCheck(inbox.activeStatusAuditPeers(limit: 48), minInterval: .seconds(120))
        }
        receptionWake?.signal()
        if inbox.snapshot.directory?.contacts[account] == nil, receiving(owner, request, generation) {
            _ = await refreshContact(account)
        }
    }

    func schedulePeerStatusCheck(_ peers: [String], minInterval: Duration = .seconds(300)) {
        guard phase == .connected, appInForeground, let inbox else { return }
        let now = ContinuousClock.now
        var seen: Set<String> = []
        var due: [String] = []
        for peer in peers where seen.insert(peer).inserted {
            if let last = peerStatusCheckedAt[peer], now < last + minInterval {
                continue
            }
            peerStatusCheckedAt[peer] = now
            due.append(peer)
        }
        guard !due.isEmpty else { return }
        if inbox.enqueueContactStatusChecks(due) > 0 {
            receptionWake?.signal()
        }
    }

    func wakeForegroundSync() {
        receptionWake?.signal()
    }

    func refreshPinnedStates(in store: DemoStore, force: Bool = false) async {
        guard phase == .connected, let owner = link, self.inbox === store,
              receptionGeneration != 0, store.hasOpenLiveInbox else { return }
        let now = ContinuousClock.now
        if !force, let last = lastPinStateRefreshAt, now < last + .seconds(30) {
            return
        }
        lastPinStateRefreshAt = now
        let request = lease, generation = receptionGeneration
        let candidates = store.pinSyncCandidateIDs(limit: force ? 24 : 12)
        guard !candidates.isEmpty else { return }
        let openIM = candidates.filter { DirectoryCache.validOpenIM($0) }
        let standard = candidates.filter { !DirectoryCache.validOpenIM($0) }
        if !openIM.isEmpty {
            await syncOpenIMContacts(force: true)
        }
        var index = 0
        while index < standard.count {
            let end = min(index + 2, standard.count)
            let batch = Array(standard[index..<end])
            index = end
            guard !Task.isCancelled, receiving(owner, request, generation), self.inbox === store else { return }
            if let reply = try? await owner.call(["action": "directory_names", "generation": generation, "peers": batch]),
               receiving(owner, request, generation), self.inbox === store,
               acceptsRead(reply, owner: owner, request: request),
               reply.kind == "directory_names", let rows = reply.directoryNames {
                _ = store.rememberRefreshedPinStates(rows, requested: batch)
            }
            if index < standard.count {
                try? await Task.sleep(for: .milliseconds(150))
            }
        }
    }

    func readDirectoryTools(_ peer: String, in store: DemoStore) async throws -> DirectoryToolSnapshot {
        let session = lease, generation = receptionGeneration
        guard let owner = link, inbox === store, store.snapshot.account == account,
              store.canOpenDirectoryTools(peer), !workingContactEdit, !updatingOpenIMContacts,
              generation != 0, receiving(owner, session, generation) else { throw NativeIssue.unavailable }
        workingContactEdit = true
        defer { workingContactEdit = false }
        let reply = try await owner.call(["action":"directory_tools", "generation":generation,
                                          "account":account, "peer":peer])
        guard receiving(owner, session, generation), acceptsRead(reply, owner: owner, request: session),
              inbox === store, reply.account == account, reply.kind == "directory_tools",
              let read = reply.directoryTools, store.applyDirectoryTools(read, for: peer)
        else { throw NativeIssue.invalidReply }
        return read
    }

    func submitDirectoryTool(_ change: DirectoryToolChange, from read: DirectoryToolSnapshot,
                             in store: DemoStore) async -> (GroupEditStatus, DirectoryToolSnapshot?) {
        let session = lease, generation = receptionGeneration
        guard let owner = link, inbox === store, store.snapshot.account == account,
              !workingContactEdit, !submittingFriend, !updatingOpenIMContacts, !syncing,
              activeScopedSends == 0, generation != 0, receiving(owner, session, generation),
              let data = try? JSONEncoder().encode(change),
              let wire = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let attempt = store.reserveDirectoryEdit(change, from: read)
        else { return (.notSubmitted, nil) }
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let intent: [String: Any] = [
            "account":account, "peer":read.peer, "operation":attempt.operation,
            "expected_version":read.version, "change":wire
        ]
        guard let reply = try? await owner.call(["action":"edit_directory", "generation":generation, "intent":intent]),
              receiving(owner, session, generation), inbox === store, acceptsRead(reply, owner: owner, request: session),
              reply.kind == "directory_outcome", reply.account == account, let result = reply.directoryOutcome,
              result.operation == attempt.operation, store.pendingDirectoryTool(read.peer) == attempt
        else { return (.needsReview,nil) }
        switch result.status {
        case .confirmed, .stale:
            guard let after = result.observed, result.status != .confirmed || change.matches(after),
                  store.applyDirectoryTools(after, for: read.peer, completed: attempt)
            else { return (.needsReview, nil) }
            return (result.status,after)
        case .notSubmitted, .rejected:
            guard result.observed == nil, store.releaseDirectoryReview(attempt) else { return (.needsReview,nil) }
            return (result.status,nil)
        case .needsReview:
            return (.needsReview,nil)
        }
    }

    @discardableResult
    func refreshContactLabels() async -> Bool {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              receptionGeneration != 0 else { return false }
        let request = lease, generation = receptionGeneration
        guard receiving(owner, request, generation),
              let reply = try? await owner.call(["action": "contact_labels", "generation": generation]),
              receiving(owner, request, generation), self.inbox === inbox,
              acceptsRead(reply, owner: owner, request: request),
              reply.kind == "contact_labels", let labels = reply.labels else { return false }
        return inbox.saveContactLabels(labels)
    }

    func refreshMissingContactLabels(in store: DemoStore) async {
        guard !Task.isCancelled, phase == .connected, appInForeground, inbox === store,
              let owner = link, receptionGeneration != 0 else { return }
        let request = lease, generation = receptionGeneration
        var attempted: Set<String> = []
        while !Task.isCancelled, receiving(owner, request, generation), appInForeground, inbox === store {
            let missing = store.pendingContactLabelPeers(excluding: attempted)
            guard !missing.isEmpty else { return }
            var index = 0
            while index < missing.count {
                guard receiving(owner, request, generation), appInForeground, inbox === store,
                      !Task.isCancelled else { return }
                let end = min(index + 2, missing.count)
                let batch = Array(missing[index..<end])
                index = end
                var returnedIDs: Set<String> = []
                if let reply = try? await owner.call(["action": "directory_names", "generation": generation, "peers": batch]),
                   receiving(owner, request, generation), self.inbox === store,
                   acceptsRead(reply, owner: owner, request: request),
                   reply.kind == "directory_names", let rows = reply.directoryNames {
                    store.rememberContactLabels(rows, requested: batch)
                    returnedIDs = Set(rows.map(\.id))
                }
                let unreturned = batch.filter { !returnedIDs.contains($0) }
                if !unreturned.isEmpty && batch.count > 1 {
                    for peer in unreturned {
                        guard receiving(owner, request, generation), appInForeground, inbox === store,
                              !Task.isCancelled else { return }
                        if let reply = try? await owner.call(["action": "directory_names", "generation": generation, "peers": [peer]]),
                           receiving(owner, request, generation), self.inbox === store,
                           acceptsRead(reply, owner: owner, request: request),
                           reply.kind == "directory_names", let rows = reply.directoryNames {
                            store.rememberContactLabels(rows, requested: [peer])
                            returnedIDs.formUnion(rows.map(\.id))
                        }
                    }
                }
                for peer in batch where !returnedIDs.contains(peer) {
                    attempted.insert(peer)
                }
            }
        }
    }

    private func contactProfileBackfillDefaultsKey(for account: String) -> String {
        let digest = SHA256.hash(data: Data(account.utf8)).map { String(format: "%02x", $0) }.joined()
        return "litetalk.contactProfileBackfillDone.v1.\(digest)"
    }

    func backfillMissingContactProfilesIfNeeded(in store: DemoStore) {
        guard !Task.isCancelled, phase == .connected, appInForeground, inbox === store,
              store.directoryStatus == .updated, !account.isEmpty,
              let owner = link, receptionGeneration != 0,
              contactProfileBackfillTask == nil else { return }
        let key = contactProfileBackfillDefaultsKey(for: account)
        guard !UserDefaults.standard.bool(forKey: key) else { return }
        let request = lease
        let generation = receptionGeneration
        let expectedAccount = account
        contactProfileBackfillTask = Task { @MainActor [weak self] in
            defer {
                if self?.account == expectedAccount {
                    self?.contactProfileBackfillTask = nil
                }
            }
            var attempted: Set<String> = []
            while let self, !Task.isCancelled, self.receiving(owner, request, generation),
                  self.appInForeground, self.inbox === store, self.account == expectedAccount {
                if self.syncing || self.activeScopedSends != 0 || self.updatingDirectoryNames {
                    try? await Task.sleep(for: .milliseconds(500))
                    continue
                }
                let missing = store.pendingContactProfileBackfillPeers(excluding: attempted)
                if missing.isEmpty {
                    UserDefaults.standard.set(true, forKey: key)
                    return
                }
                let batch = Array(missing.prefix(2))
                var returnedIDs: Set<String> = []
                if let reply = try? await owner.call(["action": "directory_names", "generation": generation, "peers": batch]),
                   self.receiving(owner, request, generation), self.inbox === store,
                   self.acceptsRead(reply, owner: owner, request: request),
                   reply.kind == "directory_names", let rows = reply.directoryNames {
                    _ = store.rememberDirectoryNames(rows, requested: batch)
                    returnedIDs = Set(rows.map(\.id))
                }
                for peer in batch where !returnedIDs.contains(peer) {
                    attempted.insert(peer)
                }
                try? await Task.sleep(for: .milliseconds(350))
            }
        }
    }

    func syncDirectory(_ owner: NativeLink, inbox: DemoStore, request: UUID, generation: UInt64, pageLimit: Int) async {
        func allowed() -> Bool { receiving(owner, request, generation) && self.inbox === inbox }
        guard allowed(), inbox.directoryStatus != .loading else { return }
        await inbox.refreshDirectory(pageLimit: pageLimit, authorized: allowed) { cursor in
            guard allowed() else { throw NativeIssue.unavailable }
            let reply = try await owner.call(["action": "directory", "generation": generation,
                                               "contacts": cursor.contacts, "rooms": cursor.rooms])
            guard allowed(), self.acceptsRead(reply, owner: owner, request: request),
                  reply.kind == "directory", let directory = reply.directory else { throw NativeIssue.invalidReply }
            return directory
        }
        guard allowed() else { return }
        directoryInventory.completed(inbox.directoryStatus, at: .now)
        if inbox.directoryStatus == .updated || (pageLimit > 1 && inbox.directoryStatus == .partial) {
            directoryNameRound = UUID()
        }
        if inbox.directoryStatus == .updated {
            backfillMissingContactProfilesIfNeeded(in: inbox)
        }
        if pageLimit > 1 { await syncOpenIMContacts(force: true) }
    }

    func syncOpenIMContacts(force: Bool = false, notify: UInt32? = nil, legacy: Bool = false,
                            refreshOnly: Bool = false) async {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              receptionGeneration != 0, inbox.hasOpenLiveInbox, !inbox.moreMessagesPending,
              !syncing, !syncingMomentsInteractions, !updatingOpenIMContacts else { return }
        let request = lease, generation = receptionGeneration
        let login = !legacy && !refreshOnly && notify == nil
        if !force && login && openIMContactsSyncedLease == request { return }
        updatingOpenIMContacts = true
        openIMSyncError = nil
        defer { updatingOpenIMContacts = false }
        // Sign-in: 810, then 15031. Separate durable commits, so failure of
        // the second read does not discard an already applied message key.
        let streams = login ? [true, false] : [legacy]
        do {
            for useShared in streams {
                guard receiving(owner, request, generation), self.inbox === inbox,
                      !inbox.moreMessagesPending else { return }
                let prior = inbox.snapshot.cursor
                var options: [String: Any] = [
                    "account": account, "legacy": useShared, "refresh_only": refreshOnly,
                    "contact_cursor": inbox.snapshot.directory?.openIMContactCursor ?? [],
                    "refresh": inbox.snapshot.directory?.openIMRefresh ?? []
                ]
                if let notify { options["notify"] = notify }
                let reply = try await owner.call([
                    "action": "sync_openim_contacts", "options": options,
                    "generation": generation, "message_cursor": prior
                ])
                guard receiving(owner, request, generation), self.inbox === inbox else { return }
                guard acceptsRead(reply, owner: owner, request: request, source: useShared ? "openIM" : "openIMContacts"),
                      reply.kind == "openim_contacts", reply.account == account,
                      let contacts = reply.openIMContactCursor, let shared = reply.sharedCursor,
                      useShared || shared == prior, let deleted = reply.openIMDeleted,
                      let rows = reply.directoryNames, let refresh = reply.openIMRefresh else {
                    openIMSyncError = reply.error ?? AppLanguage.text("企业微信同步返回异常")
                    return
                }
                var priorDigests: [String: String] = [:]
                for row in rows {
                    if let digest = inbox.snapshot.directory?.contacts[row.id]?.avatarDigest {
                        priorDigests[row.id] = digest
                    }
                }
                let remembered = inbox.rememberOpenIMContacts(rows, deleted: deleted,
                                                               contactCursor: contacts,
                                                               checkpoint: (prior, shared, useShared), refresh: refresh)
                guard remembered else {
                    openIMSyncError = AppLanguage.text("企业微信联系人未能保存，请稍后刷新。")
                    return
                }
                owner.updatePushCursor(shared, generation: generation)
                #if os(iOS)
                do {
                    var invalidated = false
                    for row in rows {
                        if invalidateAvatarIfDigestChanged(
                            peer: row.id,
                            previousDigest: priorDigests[row.id],
                            newDigest: row.avatarDigest,
                            bumpEpoch: false
                        ) {
                            invalidated = true
                        }
                    }
                    if invalidated {
                        avatarEpoch = UUID()
                    }
                }
                #endif
            }
            if login { openIMContactsSyncedLease = request }
        } catch {
            guard receiving(owner, request, generation), self.inbox === inbox else { return }
            openIMSyncError = error.localizedDescription
        }
    }

    func forgetRemarkSelection() {
        remarkSnapshot = nil
        remarkEpoch = UUID()
    }

    func loadContactRemark(_ peer: String, permitted: () -> Bool = { true }) async throws -> ContactRemarkSnapshot {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              ContactRemarkSnapshot.validPeer(peer), peer != account, inbox.isKnownIdentity(peer),
              !workingContactEdit, !syncing, !submittingFriend, permitted() else { throw NativeIssue.unavailable }
        forgetRemarkSelection()
        let generation = remarkEpoch
        let scope = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let reply = try await owner.call(["action":"open_remark", "peer":peer])
        guard acceptsRead(reply, owner: owner, request: scope), generation == remarkEpoch, permitted(),
              reply.kind == "remark", let observation = reply.remark,
              observation.profile.id == peer, observation.isValid,
              inbox.observeContactRemark(observation, requested: peer)
        else { throw NativeIssue.unavailable }
        remarkSnapshot = observation
        return observation
    }

    func submitContactRemark(_ claim: ContactRemarkAttempt) async -> ContactRemarkResult {
        await submitContactRemark(claim, permitted: { true })
    }

    private func submitContactRemark(_ claim: ContactRemarkAttempt, permitted: () -> Bool) async -> ContactRemarkResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              remarkSnapshot?.profile.id == claim.peer, remarkSnapshot?.version == claim.expectedVersion,
              inbox?.ownsPendingRemark(claim) == true, permitted() else { return .init(.notSubmitted) }
        let request = lease
        let generation = remarkEpoch
        remarkSnapshot = nil
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action":"submit_remark", "intent":[
                "account":account, "peer":claim.peer, "operation":claim.operation,
                "expected_version":claim.expectedVersion, "desired":claim.desired
            ]])
            guard reply.kind == "remark_outcome", let result = reply.remarkOutcome
            else { return .init(.needsReview) }
            let checked = result.checked(for: claim)
            if current(owner, request), result.approvalRequired {
                endRejectedConnection("approval_required")
            } else if current(owner, request), generation == remarkEpoch,
                      checked.status == .stale || checked.status == .confirmed {
                remarkSnapshot = checked.observed
            }
            return checked
        } catch { return .init(.needsReview) }
    }

    func forgetPrivacySelection() {
        privacySnapshot = nil
        privacyEpoch = UUID()
    }

    func loadContactPrivacy(_ peer: String, permitted: () -> Bool = { true }) async throws -> ContactPrivacySnapshot {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              ContactRemarkSnapshot.validPeer(peer), peer != account, inbox.isKnownIdentity(peer),
              !workingContactEdit, !syncing, !submittingFriend, permitted() else { throw NativeIssue.unavailable }
        forgetPrivacySelection()
        let generation = privacyEpoch
        let scope = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let reply = try await owner.call(["action":"open_contact_privacy", "peer":peer])
        guard acceptsRead(reply, owner: owner, request: scope), generation == privacyEpoch, permitted(),
              reply.kind == "contactPrivacy", let observation = reply.contactPrivacy,
              observation.peer == peer, observation.isValid,
              inbox.observeContactPrivacy(observation, requested: peer) else { throw NativeIssue.unavailable }
        privacySnapshot = observation
        return observation
    }

    func submitContactPrivacy(_ claim: ContactPrivacyAttempt) async -> ContactPrivacyResult {
        await submitContactPrivacy(claim, permitted: { true })
    }

    private func submitContactPrivacy(_ claim: ContactPrivacyAttempt, permitted: () -> Bool) async -> ContactPrivacyResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              privacySnapshot?.peer == claim.peer, privacySnapshot?.version == claim.expectedVersion,
              inbox?.ownsPendingPrivacy(claim) == true, permitted() else { return .init(.notSubmitted) }
        let request = lease
        let generation = privacyEpoch
        privacySnapshot = nil
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action":"submit_contact_privacy", "intent":[
                "account":account, "peer":claim.peer, "operation":claim.operation,
                "expected_version":claim.expectedVersion, "desired":claim.desired.selectionWire
            ]])
            guard reply.kind == "privacy_outcome", let result = reply.privacyOutcome else { return .init(.needsReview) }
            let checked = result.checked(for: claim)
            if current(owner, request), result.approvalRequired {
                endRejectedConnection("approval_required")
            } else if current(owner, request), generation == privacyEpoch,
                      checked.status == .stale || checked.status == .confirmed || checked.status == .partial {
                privacySnapshot = checked.observed
            }
            return checked
        } catch { return .init(.needsReview) }
    }

    func forgetRemovalSelection() {
        removalSnapshot = nil
        removalEpoch = UUID()
    }

    func loadContactRemoval(_ peer: String) async throws -> ContactRemovalSnapshot {
        try await loadContactRemoval(peer, permitted: { true })
    }

    func loadContactRemoval(_ peer: String, permitted: () -> Bool) async throws -> ContactRemovalSnapshot {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              ContactRemarkSnapshot.validPeer(peer), peer != account, inbox.isKnownIdentity(peer),
              !workingContactEdit, !syncing, !submittingFriend, permitted() else { throw NativeIssue.unavailable }
        forgetRemovalSelection()
        let generation = removalEpoch
        let scope = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let reply = try await owner.call(["action":"open_contact_removal", "peer":peer])
        guard acceptsRead(reply, owner: owner, request: scope), generation == removalEpoch, permitted(),
              reply.kind == "contactRemoval", let observation = reply.contactRemoval,
              observation.peer == peer, observation.isValid,
              inbox.observeContactRemoval(observation, requested: peer) else { throw NativeIssue.unavailable }
        removalSnapshot = observation
        return observation
    }

    func submitContactRemoval(_ attempt: ContactRemovalAttempt) async -> ContactRemovalResult {
        await submitContactRemoval(attempt, permitted: { true })
    }

    func submitContactRemoval(_ attempt: ContactRemovalAttempt, permitted: () -> Bool) async -> ContactRemovalResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              removalSnapshot?.peer == attempt.peer, removalSnapshot?.version == attempt.expectedVersion,
              removalSnapshot?.member == true, inbox?.ownsPendingRemoval(attempt) == true, permitted()
        else { return .init(.notSubmitted) }
        let request = lease
        let generation = removalEpoch
        removalSnapshot = nil
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action":"submit_contact_removal", "intent":[
                "account":account, "peer":attempt.peer, "operation":attempt.operation,
                "expected_version":attempt.expectedVersion
            ]])
            guard reply.kind == "removal_outcome", let result = reply.removalOutcome
            else { return .init(.needsReview) }
            let checked = result.checked(for: attempt)
            if current(owner, request), result.approvalRequired {
                endRejectedConnection("approval_required")
            } else if current(owner, request), generation == removalEpoch, checked.status == .stale {
                removalSnapshot = checked.observed
            }
            return checked
        } catch { return .init(.needsReview) }
    }

    func submitGroupCreation(_ attempt: GroupCreationAttempt) async -> GroupCreationResult {
        await submitGroupCreation(attempt, permitted: { true })
    }

    private func submitGroupCreation(_ attempt: GroupCreationAttempt, permitted: () -> Bool) async -> GroupCreationResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              let inbox, inbox.ownsPendingGroupCreation(attempt),
              attempt.draft.members.allSatisfy(inbox.isSavedGroupCandidate), permitted()
        else { return .init(.notSubmitted, operation: attempt.operation) }
        let request = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        var intent: [String: Any] = ["account":account, "operation":attempt.operation, "members":attempt.draft.members]
        if let name = attempt.draft.name { intent["name"] = name }
        do {
            let reply = try await owner.call(["action":"create_chatroom", "intent":intent])
            guard reply.kind == "group_creation", let result = reply.groupCreation
            else { return .init(.needsReview) }
            let checked = result.checked(for: attempt)
            if current(owner, request), checked.approvalRequired {
                endRejectedConnection("approval_required")
            }
            return checked
        } catch { return .init(.needsReview) }
    }

    func forgetGroupManagementSelection() {
        groupManagementSnapshot = nil
        groupManagementEpoch = UUID()
    }

    func loadGroupManagement(_ room: String, permitted: () -> Bool = { true }) async throws -> GroupManagementSnapshot? {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              GroupCreationDraft.validRoom(room), inbox.isKnownIdentity(room),
              !workingContactEdit, !syncing, !submittingFriend, permitted() else { throw NativeIssue.unavailable }
        forgetGroupManagementSelection()
        let generation = groupManagementEpoch
        let request = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let checkingDeparture = inbox.isGroupDeparturePending(room) || inbox.isGroupDeparted(room)
        let reply = try await owner.call(["action": "open_group_management", "room": room,
                                          "check_departure": checkingDeparture])
        guard acceptsRead(reply, owner: owner, request: request), generation == groupManagementEpoch, permitted(),
              reply.kind == "groupManagement", let read = reply.groupManagement
        else { throw NativeIssue.unavailable }
        if let departed = read.departedRoom {
            guard checkingDeparture, departed == room, read.snapshot == nil,
                  inbox.rememberGroupDeparture(requested: room) else { throw NativeIssue.unavailable }
            return nil
        }
        guard let observed = read.snapshot, inbox.rememberGroupManagement(observed, requested: room) else {
            throw NativeIssue.unavailable
        }
        groupManagementSnapshot = observed
        return observed
    }

    func submitGroupEdit(_ attempt: GroupEditAttempt) async -> GroupEditResult {
        await submitGroupEdit(attempt, permitted: { true })
    }

    private func submitGroupEdit(_ attempt: GroupEditAttempt, permitted: () -> Bool) async -> GroupEditResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              (attempt.change.kind != .leave || activeScopedSends == 0),
              groupManagementSnapshot?.version == attempt.expectedVersion,
              groupManagementSnapshot?.room == attempt.change.room,
              groupManagementSnapshot?.permits(attempt.change, own: account) == true,
              let inbox, inbox.ownsPendingGroupEdit(attempt),
              (attempt.change.kind != .add || attempt.change.members.allSatisfy(inbox.isSavedGroupCandidate)), permitted()
        else { return .init(.notSubmitted, operation: attempt.operation) }
        let generation = groupManagementEpoch
        let request = lease
        groupManagementSnapshot = nil
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action": "edit_group", "intent": [
                "account": account, "operation": attempt.operation, "expected_version": attempt.expectedVersion,
                "change": attempt.change.wire
            ]])
            guard reply.kind == "group_edit", let outcome = reply.groupEdit else { return .init(.needsReview) }
            let result = outcome.checked(for: attempt, own: account)
            if current(owner, request), result.approvalRequired { endRejectedConnection("approval_required") }
            else if current(owner, request), generation == groupManagementEpoch,
                    result.status == .confirmed || result.status == .stale {
                groupManagementSnapshot = result.observed
            }
            return result
        } catch { return .init(.needsReview) }
    }

    func forgetThreadPreferenceSelection() {
        threadPreferenceSnapshot = nil
        threadPreferenceEpoch = UUID()
    }

    func loadThreadPreferences(_ id: String, permitted: () -> Bool = { true }) async throws -> ThreadPreferences {
        guard !Task.isCancelled, phase == .connected, let owner = link, let inbox,
              ThreadPreferences.validThread(id), inbox.canMessageIdentity(id),
              !workingContactEdit, !syncing, !submittingFriend, permitted() else { throw NativeIssue.unavailable }
        forgetThreadPreferenceSelection()
        let generation = threadPreferenceEpoch
        let request = lease
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        let reply = try await owner.call(["action": "open_thread_preferences", "thread": id])
        guard acceptsRead(reply, owner: owner, request: request), generation == threadPreferenceEpoch, permitted(),
              reply.kind == "threadPreferences", let read = reply.threadPreferences,
              inbox.rememberThreadPreferences(read, requested: id) else { throw NativeIssue.unavailable }
        threadPreferenceSnapshot = read
        return read
    }

    func submitThreadPreference(_ attempt: ThreadPreferenceAttempt) async -> ThreadPreferenceResult {
        await submitThreadPreference(attempt, permitted: { true })
    }

    private func submitThreadPreference(_ attempt: ThreadPreferenceAttempt,
                                        permitted: () -> Bool) async -> ThreadPreferenceResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !workingContactEdit, !syncing, !submittingFriend,
              let selected = threadPreferenceSnapshot, selected.version == attempt.expectedVersion,
              selected.thread == attempt.thread, selected.supports(attempt.kind),
              selected.value(attempt.kind) == !attempt.value,
              selected.unfolds(attempt.kind, to: attempt.value) == attempt.requireUnfold,
              inbox?.ownsThreadPreference(attempt) == true, permitted()
        else { return .init(.notSubmitted, operation: attempt.operation) }
        let generation = threadPreferenceEpoch
        let request = lease
        threadPreferenceSnapshot = nil
        workingContactEdit = true
        activeScopedSends += 1
        defer { workingContactEdit = false; activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action":"edit_thread_preference", "intent":[
                "account":account, "thread":attempt.thread, "operation":attempt.operation,
                "expected_version":attempt.expectedVersion, "kind":attempt.kind.rawValue,
                "value":attempt.value, "require_unfold":attempt.requireUnfold
            ]])
            guard reply.kind == "thread_preference_outcome", let result = reply.threadPreferenceOutcome
            else { return .init(.needsReview) }
            let checked = result.checked(for: attempt, own: account)
            if current(owner, request), checked.approvalRequired { endRejectedConnection("approval_required") }
            else if current(owner, request), generation == threadPreferenceEpoch,
                    checked.status == .confirmed || checked.status == .stale {
                threadPreferenceSnapshot = checked.observed
            }
            return checked
        } catch { return .init(.needsReview) }
    }

    func submitConversationRead(_ attempt: ConversationReadAttempt) async -> ConversationReadResult {
        await submitConversationRead(attempt, permitted: { true })
    }

    private func submitConversationRead(_ attempt: ConversationReadAttempt,
                                        permitted: () -> Bool) async -> ConversationReadResult {
        guard !Task.isCancelled, phase == .connected, let owner = link,
              !syncing, !workingContactEdit, !submittingFriend,
              inbox?.ownsConversationRead(attempt) == true, permitted()
        else { return .init(.notSubmitted, operation: attempt.operation, boundary: attempt.boundary) }
        let request = lease
        activeScopedSends += 1
        defer { activeScopedSends -= 1 }
        do {
            let reply = try await owner.call(["action":"notify_conversation_read","intent":[
                "account":account, "confirmed_thread":attempt.boundary.thread, "operation":attempt.operation,
                "boundary":attempt.boundary.wire
            ]])
            guard reply.kind == "conversation_read", let outcome = reply.readOutcome else { return .init(.needsReview) }
            let checked = outcome.checked(for: attempt)
            if current(owner, request), checked.approvalRequired { endRejectedConnection("approval_required") }
            return checked
        } catch { return .init(.needsReview) }
    }

    func refreshConversationMetadata(_ peers: [String], for inbox: DemoStore) async -> Set<String> {
        let batches = ConversationMetadataPass.batches(peers)
        guard !batches.isEmpty, !updatingConversationMetadata, let owner = link else { return [] }
        let request = lease, generation = receptionGeneration
        func ready() -> Bool {
            guard receiving(owner, request, generation), self.inbox === inbox,
                  !syncing, activeScopedSends == 0, !workingContactEdit, !updatingContactChanges,
                  !updatingDirectoryNames, incomingCallNotice == nil, incomingConference == nil else { return false }
            #if os(iOS)
            guard voiceDisplay == nil, !avatarInFlight else { return false }
            #endif
            return true
        }
        guard ready() else { return [] }
        updatingConversationMetadata = true
        defer {
            if current(owner, request), receptionGeneration == generation { updatingConversationMetadata = false }
        }
        var attempted = Set<String>()
        for batch in batches {
            guard ready() else { break }
            let active = batch.filter { inbox.isKnownIdentity($0) && inbox.needsConversationMetadata($0) }
            if active.isEmpty { continue }
            var baseline: [String: ContactProfile] = [:]
            for peer in active { baseline[peer] = inbox.snapshot.directory?.contacts[peer] }
            guard let reply = try? await owner.call(["action":"conversation_contacts", "generation":generation, "peers":active]),
                  receiving(owner, request, generation), self.inbox === inbox,
                  acceptsRead(reply, owner: owner, request: request) else { break }
            if reply.error == "rejected" || reply.error == "invalid_page" {
                attempted.formUnion(active)
                continue
            }
            guard reply.kind == "conversation_contacts", let contacts = reply.conversationContacts else { break }
            if inbox.rememberConversationContacts(contacts, requested: Set(active), baseline: baseline) {
                attempted.formUnion(active)
            }
        }
        return attempted
    }

    func refreshContact(_ peer: String) async -> Bool {
        let isSelf = !account.isEmpty && peer.caseInsensitiveCompare(account) == .orderedSame
        guard phase == .connected, peer != Chat.fileTransferID, let owner = link,
              let inbox, (inbox.isKnownIdentity(peer) || isSelf) else { return false }
        let request = lease
        do {
            let reply = try await owner.call(["action": "contact", "peer": peer])
            guard acceptsRead(reply, owner: owner, request: request), reply.kind == "contact", let card = reply.contact else {
                return false
            }
            guard inbox.rememberContact(card, requested: peer) else { return false }
            #if os(iOS)
            avatarDiskCache?.invalidate(.init(peer: peer, room: nil))
            avatarCache.invalidate { $0.peer == peer }
            avatarEpoch = UUID()
            #endif
            return true
        } catch { return false }
    }

    func refreshGroupAnnouncement(_ room: String, owner: NativeLink, inbox: DemoStore,
                                          lease request: UUID, generation: UInt64) async {
        guard receiving(owner, request, generation), self.inbox === inbox, inbox.groupAnnouncementNeedsRefresh(room),
              inbox.canReadLocalThread(room) else { return }
        guard let reply = try? await owner.call(["action": "group_announcement", "room": room, "generation": generation]),
              receiving(owner, request, generation), self.inbox === inbox,
              acceptsRead(reply, owner: owner, request: request),
              reply.kind == "group_announcement", let detail = reply.groupAnnouncement
        else { return }
        _ = inbox.rememberGroupAnnouncement(detail, requested: room)
    }

    func refreshRoster(_ room: String, foreground: UInt64? = nil) async -> Bool {
        guard phase == .connected, let owner = link, let inbox,
              room.hasSuffix("@chatroom"), inbox.isKnownIdentity(room) else { return false }
        let request = lease
        guard foreground.map({ receiving(owner, request, $0) }) ?? true else { return false }
        do {
            var input: [String: Any] = ["action": "roster", "room": room]
            if let foreground { input["generation"] = foreground }
            let reply = try await owner.call(input)
            guard !Task.isCancelled, foreground.map({ receiving(owner, request, $0) }) ?? true,
                  self.inbox === inbox, acceptsRead(reply, owner: owner, request: request),
                  reply.kind == "roster", let roster = reply.roster else {
                return false
            }
            let previousMembers = Set(inbox.roster(for: room)?.members.map(\.id) ?? [])
            guard inbox.rememberRoster(roster, requested: room) else { return false }
            #if os(iOS)
            let nextMembers = Set(roster.members.map(\.id))
            let removed = previousMembers.subtracting(nextMembers)
            if previousMembers != nextMembers {
                avatarDiskCache?.invalidate(.init(peer: room, room: nil))
                avatarCache.invalidate { $0.peer == room || ($0.room == room && removed.contains($0.peer)) }
                avatarEpoch = UUID()
            }
            #endif
            return true
        } catch { return false }
    }

    func loadGroupQRCode(room: String) async -> Result<GroupQRCodePayload, GroupActionError> {
        guard phase == .connected, let owner = link, let inbox,
              GroupCreationDraft.validRoom(room), inbox.isKnownIdentity(room) else {
            return .failure(.init(message: AppLanguage.text("当前未连接账号")))
        }
        let request = lease
        let generation = receptionGeneration
        guard generation != 0 else { return .failure(.init(message: AppLanguage.text("会话未就绪"))) }
        do {
            let reply = try await owner.call([
                "action": "group_qrcode",
                "generation": generation,
                "room": room,
            ])
            guard acceptsRead(reply, owner: owner, request: request),
                  reply.kind == "groupQRCode", let payload = reply.groupQRCode else {
                return .failure(.init(message: reply.error ?? AppLanguage.text("获取群二维码失败")))
            }
            return .success(payload)
        } catch {
            return .failure(.init(message: error.localizedDescription))
        }
    }

    func setGroupRemark(room: String, remark: String) async -> Result<Void, GroupActionError> {
        let trimmed = remark.trimmingCharacters(in: .whitespacesAndNewlines)
        guard GroupChange.validRemark(trimmed) else {
            return .failure(.init(message: AppLanguage.text("群备注最多 256 字节，不能包含换行或控制字符。")))
        }
        guard phase == .connected, let owner = link, let inbox,
              GroupCreationDraft.validRoom(room), inbox.isKnownIdentity(room) else {
            return .failure(.init(message: AppLanguage.text("当前未连接账号")))
        }
        let request = lease
        let generation = receptionGeneration
        guard generation != 0 else { return .failure(.init(message: AppLanguage.text("会话未就绪"))) }
        do {
            let reply = try await owner.call([
                "action": "set_group_remark",
                "generation": generation,
                "room": room,
                "remark": trimmed,
            ])
            guard current(owner, request),
                  reply.kind == "group_remark_set", reply.accepted == true else {
                return .failure(.init(message: reply.error ?? AppLanguage.text("修改群备注失败")))
            }
            _ = await refreshContact(room)
            return .success(())
        } catch {
            return .failure(.init(message: error.localizedDescription))
        }
    }

    func setGroupSavedToContacts(room: String, saved: Bool) async -> Result<Void, GroupActionError> {
        guard phase == .connected, let owner = link, let inbox,
              GroupCreationDraft.validRoom(room), inbox.isKnownIdentity(room) else {
            return .failure(.init(message: AppLanguage.text("当前未连接账号")))
        }
        let request = lease
        let generation = receptionGeneration
        guard generation != 0 else { return .failure(.init(message: AppLanguage.text("会话未就绪"))) }
        do {
            let reply = try await owner.call([
                "action": "set_group_saved_to_contacts",
                "generation": generation,
                "room": room,
                "saved": saved,
            ])
            guard current(owner, request),
                  reply.kind == "group_saved_set", reply.accepted == true else {
                return .failure(.init(message: reply.error ?? AppLanguage.text("更新通讯录保存状态失败")))
            }
            inbox.recordGroupSavedToContacts(room, saved: saved)
            return .success(())
        } catch {
            return .failure(.init(message: error.localizedDescription))
        }
    }
}

extension NativeWorkspace {
    /// Ask WeChat to authorize a web address for this account. Returns nil when the account is not
    /// connected or the request failed; the caller then loads the address without account identity.
    func resolveWeChatWebPage(url: URL, scene: WeChatWebScene, reason: UInt32 = 0, peerID: String? = nil,
                              referer: URL? = nil, cookieBase64: String? = nil) async -> WeChatWebResolution? {
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { return nil }
        let request = lease, generation = receptionGeneration
        guard receiving(owner, request, generation) else { return nil }
        #if os(iOS)
        let platform = "ios"
        #else
        let platform = "macos"
        #endif
        var payload: [String: Any] = [
            "action": "web_a8key", "generation": generation, "url": url.absoluteString,
            "scene": scene.rawValue, "reason": reason, "platform": platform, "language": "zh_CN",
        ]
        if let peerID, !peerID.isEmpty { payload["friend_username"] = peerID }
        if let referer { payload["referer"] = referer.absoluteString }
        if let cookieBase64, !cookieBase64.isEmpty { payload["cookie_base64"] = cookieBase64 }
        guard let reply = try? await owner.call(payload), receiving(owner, request, generation),
              acceptsRead(reply, owner: owner, request: request),
              reply.kind == "web_a8key" else { return nil }
        return reply.webA8Key
    }

    func miniProgramCacheDirectoryURL(create: Bool = false) -> URL? {
        guard let caches = try? FileManager.default.url(
            for: .cachesDirectory,
            in: .userDomainMask,
            appropriateFor: nil,
            create: create
        ) else { return nil }
        let digest = SHA256.hash(data: Data(account.utf8))
        let accountFolder = digest.prefix(12).map { String(format: "%02x", $0) }.joined()
        let dir = caches.appendingPathComponent("MiniProgramCache", isDirectory: true)
            .appendingPathComponent(accountFolder, isDirectory: true)
        if create {
            do {
                try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            } catch {
                return nil
            }
        }
        return dir
    }

    func miniProgramCacheDirectoryPath() -> String? {
        miniProgramCacheDirectoryURL(create: true)?.path
    }

    func miniProgramMediaCacheDirectoryURL() -> URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?
            .appendingPathComponent("MiniProgramCache", isDirectory: true)
            .appendingPathComponent("media", isDirectory: true)
    }

    func miniProgramDataDirectoryURL() -> URL? {
        MiniProgramKVStore.accountRootDirectory(accountUsername: account)
    }

    func clearMiniProgramCache() async -> Bool {
        let fm = FileManager.default
        var discoveredAppIds = Set<String>()
        var ok = true
        if let root = miniProgramCacheDirectoryURL(create: false), fm.fileExists(atPath: root.path) {
            let packagesDir = root.appendingPathComponent("packages", isDirectory: true)
            if let pkgNames = try? fm.contentsOfDirectory(atPath: packagesDir.path) {
                for name in pkgNames where name.hasPrefix("wx") {
                    discoveredAppIds.insert(name)
                }
            }
            let attrsDir = root.appendingPathComponent("attrs", isDirectory: true)
            if let attrFiles = try? fm.contentsOfDirectory(atPath: attrsDir.path) {
                for file in attrFiles where file.hasPrefix("wx") && file.hasSuffix(".json") {
                    discoveredAppIds.insert(String(file.dropLast(".json".count)))
                }
            }
            do {
                try fm.removeItem(at: root)
            } catch let error as CocoaError where error.code == .fileNoSuchFile {
            } catch {
                ok = false
            }
        }
        if let dataRoot = miniProgramDataDirectoryURL(), fm.fileExists(atPath: dataRoot.path) {
            if let appDirs = try? fm.contentsOfDirectory(atPath: dataRoot.path) {
                for name in appDirs where name.hasPrefix("wx") {
                    discoveredAppIds.insert(name)
                }
            }
            do {
                try fm.removeItem(at: dataRoot)
            } catch let error as CocoaError where error.code == .fileNoSuchFile {
            } catch {
                ok = false
            }
        }
        if let mediaDir = miniProgramMediaCacheDirectoryURL(), fm.fileExists(atPath: mediaDir.path) {
            do {
                try fm.removeItem(at: mediaDir)
            } catch let error as CocoaError where error.code == .fileNoSuchFile {
            } catch {
                ok = false
            }
        }
        miniProgramMetadataCache.removeAll()
        miniProgramMetadataInFlight.removeAll()
        miniProgramCoverCache.removeAll()
        miniProgramCoverInFlight.removeAll()
        if miniProgramUsageCache?.account == account {
            miniProgramUsageCache = nil
        }
        #if canImport(SwiftUI) && canImport(WebKit)
        MiniProgramPublicLibStore.shared.clear()
        #endif
        #if os(iOS)
        if #available(iOS 17.0, *) {
            for appId in discoveredAppIds {
                let uuid = MiniProgramPolicy.dataStoreUUID(account: account, appId: appId)
                try? await WKWebsiteDataStore.remove(forIdentifier: uuid)
            }
        }
        #endif
        return ok
    }

    func launchMiniProgram(_ launch: MiniProgramLaunchInfo) async throws -> MiniProgramSessionHandle {
        try await launchMiniProgram(launch, onProgress: nil)
    }

    func launchMiniProgram(
        _ launch: MiniProgramLaunchInfo,
        onProgress: (@Sendable (MiniProgramLaunchProgress) -> Void)?
    ) async throws -> MiniProgramSessionHandle {
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else {
            throw NSError(domain: "MiniProgram", code: -1, userInfo: [NSLocalizedDescriptionKey: "当前未连接微信会话"])
        }
        let request = lease, generation = receptionGeneration, scene = receptionSceneEpoch
        guard canAccessPairingData, logoutRecord == nil, receiving(owner, request, generation) else {
            throw NSError(domain: "MiniProgram", code: -2, userInfo: [NSLocalizedDescriptionKey: "会话状态已变更"])
        }
        var enriched = launch
        guard enriched.accountUsername?.isEmpty != false || enriched.accountUsername == account else {
            throw NSError(domain: "MiniProgram", code: -2, userInfo: [NSLocalizedDescriptionKey: "小程序所属账号已变更"])
        }
        enriched.accountUsername = account
        if enriched.accountDisplayName == nil || enriched.accountDisplayName?.isEmpty == true {
            enriched.accountDisplayName = accountDisplayName
        }
        let launchData = try JSONEncoder().encode(enriched)
        let launchObj = try JSONSerialization.jsonObject(with: launchData)
        let launchId = UUID().uuidString
        var payload: [String: Any] = [
            "action": "miniprogram_launch",
            "generation": generation,
            "launch": launchObj,
            "launch_id": launchId
        ]
        if let cacheDir = miniProgramCacheDirectoryPath() {
            payload["cache_dir"] = cacheDir
        }

        final class LogBox: @unchecked Sendable {
            private let lock = NSLock()
            var logs: [String] = []
            func update(_ newLogs: [String]) {
                lock.lock()
                if newLogs.count >= logs.count { logs = newLogs }
                lock.unlock()
            }
            func snapshot() -> [String] {
                lock.lock(); defer { lock.unlock() }; return logs
            }
        }
        let logBox = LogBox()
        let pollTask: Task<Void, Never>? = onProgress.map { progressCallback in
            Task {
                while !Task.isCancelled {
                    try? await Task.sleep(for: .milliseconds(200))
                    guard !Task.isCancelled else { break }
                    if let pReply = try? await owner.callForwarded([
                        "action": "miniprogram_launch_progress",
                        "generation": generation,
                        "launch_id": launchId
                    ]), let progress = pReply.progress {
                        logBox.update(progress.logs)
                        progressCallback(progress)
                    }
                }
            }
        }
        defer { pollTask?.cancel() }

        let reply: NativeReply
        do {
            reply = try await owner.callForwarded(payload)
        } catch {
            var logs = logBox.snapshot()
            logs.append("[swift] callForwarded error: \(error.localizedDescription)")
            throw MiniProgramLaunchError(message: error.localizedDescription, logs: logs)
        }
        pollTask?.cancel()
        if let replyLogs = reply.logs, !replyLogs.isEmpty {
            logBox.update(replyLogs)
        }
        guard scene == receptionSceneEpoch, receiving(owner, request, generation),
              canAccessPairingData, logoutRecord == nil else {
            var logs = logBox.snapshot()
            logs.append("[swift] session/epoch changed during launch")
            throw MiniProgramLaunchError(message: "打开小程序时连接已切换，请重试。", logs: logs)
        }
        if reply.kind == "miniprogram_launch_error" {
            throw MiniProgramLaunchError(
                message: reply.error ?? "小程序启动失败",
                logs: logBox.snapshot()
            )
        }
        guard receiving(owner, request, generation),
              acceptsRead(reply, owner: owner, request: request),
              reply.kind == "miniprogram_launch",
              let sessionId = reply.sessionId,
              let bootUrl = reply.bootUrl,
              let launchInfo = reply.launchInfo,
              let metadata = reply.metadata,
              let appConfig = reply.appConfig,
              reply.account == account, launchInfo.accountUsername == account,
              miniProgramBindings.register(sessionId, account: account, owner: owner) else {
            throw MiniProgramLaunchError(
                message: reply.error ?? "小程序启动失败",
                logs: logBox.snapshot()
            )
        }
        recordMiniProgramLaunch(launch: launchInfo, metadata: metadata)
        return MiniProgramSessionHandle(
            sessionId: sessionId,
            bootUrl: bootUrl,
            launchInfo: launchInfo,
            metadata: metadata,
            appConfig: appConfig
        )
    }

    func miniProgramForegroundStatus(_ id: String) -> MiniProgramForegroundStatus {
        guard logoutRecord == nil, phase != .loggingOut else { return .ended }
        return miniProgramBindings.status(
            id, account: account, owner: link,
            active: appInForeground && phase == .connected && canAccessPairingData && receptionGeneration != 0
        )
    }

    /// Only packages explicitly moved out of our drained connection are eligible.
    /// This local move does not call launch, JS, login, usage reporting or a business API.
    func restoreMiniProgramPackages(_ owner: NativeLink, request: UUID, generation: UInt64, only id: String? = nil) {
        guard generation != 0, receiving(owner, request, generation) else { return }
        let scene = receptionSceneEpoch
        for (key, package) in miniProgramBindings.suspended where id == nil || key == id {
            guard miniProgramForegroundStatus(key) != .ended,
                  miniProgramBindings.beginRestore(key, package: package, owner: owner) else { continue }
            Task { [weak self] in
                guard let self else { return }
                var result = MiniProgramRebindResult.interrupted
                for attempt in 0...4 {
                    guard self.receptionSceneEpoch == scene, self.canAccessPairingData,
                          self.logoutRecord == nil, self.receiving(owner, request, generation),
                          self.miniProgramForegroundStatus(key) == .waiting,
                          self.miniProgramBindings.suspended[key] === package else { break }
                    result = await owner.restoreMiniProgram(package, generation: generation)
                    guard case .interrupted = result, attempt < 4 else { break }
                    do { try await Task.sleep(for: .milliseconds(50 << attempt)) } catch { break }
                }
                // A busy native queue isn't expiry. Keep its one-use package,
                // offering another local move instead of a relaunch.
                let accepted = self.miniProgramBindings.finish(key, package: package, owner: owner, result: result)
                if !accepted, case .attached = result, self.receiving(owner, request, generation) {
                    await self.closeMiniProgramPackage(key, owner: owner)
                } else if accepted, case .interrupted = result,
                          scene != self.receptionSceneEpoch || !self.receiving(owner, request, generation) {
                    // A newer foreground may already have skipped this package
                    // while the previous attempt owned it. Only the new live
                    // lease can move it. A busy queue in the same scene stays
                    // bounded and offers manual recovery instead of spinning.
                    self.retryMiniProgramReturn(key)
                }
            }
        }
    }

    func retryMiniProgramReturn(_ id: String) {
        guard miniProgramForegroundStatus(id) == .retryable, let owner = link else { return }
        restoreMiniProgramPackages(owner, request: lease, generation: receptionGeneration, only: id)
    }

    @discardableResult
    private func closeMiniProgramPackage(_ id: String, owner: NativeLink?) async -> MiniProgramBridgeResult {
        let generation = receptionGeneration, request = lease, scene = receptionSceneEpoch
        guard let owner, !id.isEmpty, generation != 0, receiving(owner, request, generation),
              let reply = try? await owner.call([
                  "action": "miniprogram_bridge", "generation": generation,
                  "session_id": id, "method": "closeSession", "params": [String: String]()
              ]), scene == receptionSceneEpoch, receiving(owner, request, generation),
              reply.kind == "miniprogram_bridge", reply.account == nil || reply.account == account else {
            return .init(ok: false, resultJSON: #"{"errMsg":"closeSession:fail detached"}"#)
        }
        return .init(ok: reply.ok ?? false, resultJSON: reply.result?.jsonString ?? "{}", error: reply.error)
    }

    func makeMiniProgramAssetLoader() -> MiniProgramAssetLoader {
        // Bind at successful native launch, never at SwiftUI body evaluation.
        { [weak self] sessionId, path in
            guard let self else { throw MiniProgramAssetError.sessionEnded }
            return try await self.readMiniProgramAsset(sessionId: sessionId, path: path)
        }
    }

    func readMiniProgramAsset(sessionId: String, path: String) async throws -> MiniProgramAssetPayload? {
        try Task.checkCancellation()
        switch miniProgramForegroundStatus(sessionId) {
        case .waiting, .retryable: throw MiniProgramAssetError.interrupted
        case .ended: throw MiniProgramAssetError.sessionEnded
        case .ready: break
        }
        let generation = receptionGeneration, request = lease, scene = receptionSceneEpoch
        guard let requiredOwner = link, generation != 0, receiving(requiredOwner, request, generation) else {
            throw MiniProgramAssetError.interrupted
        }
        // The bundled view runtime can exceed the ordinary 32 MiB forwarded
        // reply cap after base64 encoding (美团外卖 v1076 is ~36.6 MB).
        // Rust allows only the `miniprogram_asset` action a larger envelope.
        let reply = try await requiredOwner.callForwarded([
            "action": "miniprogram_asset",
            "generation": generation,
            "session_id": sessionId,
            "path": path
        ], maximum: 96 * 1024 * 1024)
        try Task.checkCancellation()
        // Passive push can retain both lease and generation across a scene change.
        guard scene == receptionSceneEpoch, receiving(requiredOwner, request, generation),
              miniProgramForegroundStatus(sessionId) == .ready else { throw CancellationError() }
        guard acceptsRead(reply, owner: requiredOwner, request: request),
              reply.account == nil || reply.account == account else { throw MiniProgramAssetError.sessionEnded }
        switch reply.error {
        case "not_found": return nil
        case "cancelled", "timeout": throw MiniProgramAssetError.interrupted
        case "invalid_page", "invalid_state": throw MiniProgramAssetError.sessionEnded
        case nil: break
        default: throw MiniProgramAssetError.invalidReply
        }
        guard reply.kind == "miniprogram_asset", let mime = reply.mime, let body = reply.bodyBase64 else {
            throw MiniProgramAssetError.invalidReply
        }
        return MiniProgramAssetPayload(mime: mime, bodyBase64: body)
    }

    func invokeMiniProgramBridge(sessionId: String, method: String, paramsJSON: String) async -> MiniProgramBridgeResult {
        if method == "closeSession" {
            return await closeMiniProgramPackage(sessionId, owner: miniProgramBindings.remove(sessionId))
        }
        guard !Task.isCancelled, phase == .connected, let owner = link, canAccessPairingData,
              logoutRecord == nil, receptionGeneration != 0 else {
            return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"bridge:fail offline"}"#, error: "offline")
        }
        let generation = receptionGeneration, request = lease, scene = receptionSceneEpoch
        let directoryAction = sessionId.isEmpty && (method == "updateUsageRecord" || method == "clearCache")
        guard receiving(owner, request, generation), directoryAction || miniProgramForegroundStatus(sessionId) == .ready,
              let paramsObj = try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8)) as? [String: Any] else {
            return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"bridge:fail invalid session or input"}"#)
        }
        do {
            let reply = try await owner.call([
                "action": "miniprogram_bridge",
                "generation": generation,
                "session_id": sessionId,
                "method": method,
                "params": paramsObj
            ])
            guard !Task.isCancelled, scene == receptionSceneEpoch, receiving(owner, request, generation),
                  directoryAction || miniProgramForegroundStatus(sessionId) == .ready,
                  acceptsRead(reply, owner: owner, request: request), reply.account == nil || reply.account == account else {
                return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"bridge:fail stale session"}"#)
            }
            if reply.kind == "miniprogram_bridge" {
                return MiniProgramBridgeResult(
                    ok: reply.ok ?? false,
                    resultJSON: reply.result?.jsonString ?? "{}",
                    error: reply.error
                )
            }
            return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"bridge:fail"}"#, error: reply.error)
        } catch {
            return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"bridge:fail"}"#, error: error.localizedDescription)
        }
    }

    static func sortRecentMiniPrograms(_ items: [MiniProgramUsageItem]) -> [MiniProgramUsageItem] {
        var deduped: [MiniProgramUsageItem] = []
        for item in items {
            if let idx = deduped.firstIndex(where: {
                $0.versionType == item.versionType && (
                    (!item.username.isEmpty && $0.username == item.username)
                        || (!item.appId.isEmpty && $0.appId == item.appId)
                )
            }) {
                var existing = deduped[idx]
                if item.updateTime > existing.updateTime { existing.updateTime = item.updateTime }
                if existing.appId.isEmpty && !item.appId.isEmpty { existing.appId = item.appId }
                if existing.username.isEmpty && !item.username.isEmpty { existing.username = item.username }
                if existing.nickname.isEmpty && !item.nickname.isEmpty { existing.nickname = item.nickname }
                if existing.iconUrl.isEmpty && !item.iconUrl.isEmpty { existing.iconUrl = item.iconUrl }
                if item.appVersion > existing.appVersion { existing.appVersion = item.appVersion }
                existing.isStar = existing.isStar || item.isStar
                deduped[idx] = existing
            } else {
                deduped.append(item)
            }
        }
        return deduped.sorted { a, b in
            if a.updateTime != b.updateTime {
                return a.updateTime > b.updateTime
            }
            return false
        }
    }

    private struct PersistedMiniProgramUsage: Codable {
        let account: String
        let starred: [MiniProgramUsageItem]
        let recent: [MiniProgramUsageItem]
        let localLaunchTimes: [String: UInt32]
    }

    private func miniProgramUsageFileURL() -> URL? {
        miniProgramDataDirectoryURL()?.appendingPathComponent("usage-history.json", isDirectory: false)
    }

    private func loadPersistedMiniProgramUsageIfNeeded() {
        guard !account.isEmpty,
              miniProgramUsageCache?.account != account,
              let url = miniProgramUsageFileURL(),
              let data = try? Data(contentsOf: url),
              let saved = try? JSONDecoder().decode(PersistedMiniProgramUsage.self, from: data),
              saved.account == account else { return }
        let sortedRecent = Self.sortRecentMiniPrograms(saved.recent)
        miniProgramUsageCache = (account, saved.starred, sortedRecent)
        for (k, v) in saved.localLaunchTimes where k.hasPrefix("\(account)|") {
            miniProgramLocalLaunchTimes[k] = max(miniProgramLocalLaunchTimes[k] ?? 0, v)
        }
        for item in saved.starred + sortedRecent where !item.nickname.isEmpty || !item.iconUrl.isEmpty {
            let meta = MiniProgramMetadata(
                appId: item.appId,
                username: item.username,
                nickname: item.nickname,
                iconUrl: item.iconUrl,
                appVersion: item.appVersion
            )
            if !item.appId.isEmpty { miniProgramMetadataCache[item.appId] = meta }
            if !item.username.isEmpty { miniProgramMetadataCache[item.username] = meta }
        }
    }

    func persistMiniProgramUsageCache(starred: [MiniProgramUsageItem], recent: [MiniProgramUsageItem]) {
        guard !account.isEmpty else { return }
        let sortedRecent = Array(Self.sortRecentMiniPrograms(recent).prefix(60))
        let trimmedStarred = Array(starred.prefix(60))
        miniProgramUsageCache = (account, trimmedStarred, sortedRecent)
        guard let url = miniProgramUsageFileURL() else { return }
        let dir = url.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let scopedTimes = miniProgramLocalLaunchTimes.filter { $0.key.hasPrefix("\(account)|") }
        let doc = PersistedMiniProgramUsage(
            account: account,
            starred: trimmedStarred,
            recent: sortedRecent,
            localLaunchTimes: scopedTimes
        )
        if let data = try? JSONEncoder().encode(doc) {
            try? data.write(to: url, options: [.atomic, .completeFileProtection])
        }
    }

    func recordMiniProgramLaunch(launch: MiniProgramLaunchInfo, metadata: MiniProgramMetadata) {
        guard !launch.isBuiltInDemo, !account.isEmpty else { return }
        loadPersistedMiniProgramUsageIfNeeded()
        let username = metadata.username.isEmpty ? (launch.username ?? "") : metadata.username
        let appId = metadata.appId.isEmpty ? launch.appId : metadata.appId
        guard !username.isEmpty || !appId.isEmpty else { return }

        if !appId.isEmpty { miniProgramMetadataCache[appId] = metadata }
        if !username.isEmpty { miniProgramMetadataCache[username] = metadata }

        let now = UInt32(max(0, Date().timeIntervalSince1970))
        let existingStar = (miniProgramUsageCache?.account == account)
            ? (miniProgramUsageCache?.starred.contains {
                $0.versionType == launch.versionType && (
                    (!username.isEmpty && $0.username == username)
                        || (!appId.isEmpty && $0.appId == appId)
                )
            } ?? false)
            : false
        let item = MiniProgramUsageItem(
            username: username,
            appId: appId,
            updateTime: now,
            versionType: launch.versionType,
            appVersion: metadata.appVersion == 0 ? (launch.version ?? 0) : metadata.appVersion,
            isStar: existingStar,
            nickname: metadata.nickname.isEmpty ? (launch.title ?? "") : metadata.nickname,
            iconUrl: metadata.iconUrl.isEmpty ? (launch.iconUrl ?? "") : metadata.iconUrl
        )
        miniProgramLocalLaunchTimes["\(account)|\(item.id)"] = now

        let currentStarred = (miniProgramUsageCache?.account == account) ? (miniProgramUsageCache?.starred ?? []) : []
        var currentRecent = (miniProgramUsageCache?.account == account) ? (miniProgramUsageCache?.recent ?? []) : []
        currentRecent.insert(item, at: 0)
        persistMiniProgramUsageCache(starred: currentStarred, recent: currentRecent)

        if !username.isEmpty, phase == .connected {
            let escapedUser = username.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
            let paramsJSON = "{\"username\":\"\(escapedUser)\",\"versionType\":\(launch.versionType),\"recordType\":1,\"isDelete\":false}"
            Task { [weak self] in
                _ = await self?.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: paramsJSON)
            }
        }
    }

    func cachedMiniProgramUsageList() -> (starred: [MiniProgramUsageItem], recent: [MiniProgramUsageItem])? {
        loadPersistedMiniProgramUsageIfNeeded()
        guard let cached = miniProgramUsageCache, cached.account == account else { return nil }
        return (cached.starred, Self.sortRecentMiniPrograms(cached.recent))
    }

    func fetchMiniProgramUsageList(historyCount: UInt32 = 30) async -> (starred: [MiniProgramUsageItem], recent: [MiniProgramUsageItem]) {
        loadPersistedMiniProgramUsageIfNeeded()
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { return cachedMiniProgramUsageList() ?? ([], []) }
        let generation = receptionGeneration
        var payload: [String: Any] = [
            "action": "miniprogram_usage_list",
            "generation": generation,
            "history_count": historyCount
        ]
        if let cacheDir = miniProgramCacheDirectoryPath() {
            payload["cache_dir"] = cacheDir
        }
        guard let reply = try? await owner.call(payload),
              reply.kind == "miniprogram_usage_list" else { return cachedMiniProgramUsageList() ?? ([], []) }
        let mergeInMemory: (MiniProgramUsageItem) -> MiniProgramUsageItem = { item in
            var copy = item
            let cached = (!copy.appId.isEmpty ? self.miniProgramMetadataCache[copy.appId] : nil)
                ?? (!copy.username.isEmpty ? self.miniProgramMetadataCache[copy.username] : nil)
            if let cached {
                if copy.appId.isEmpty && !cached.appId.isEmpty { copy.appId = cached.appId }
                if copy.nickname.isEmpty && !cached.nickname.isEmpty { copy.nickname = cached.nickname }
                if copy.iconUrl.isEmpty && !cached.iconUrl.isEmpty { copy.iconUrl = cached.iconUrl }
            }
            if let localTs = self.miniProgramLocalLaunchTimes["\(self.account)|\(copy.id)"] {
                copy.updateTime = max(copy.updateTime, localTs)
            }
            return copy
        }
        let starred = (reply.starred ?? []).map(mergeInMemory)
        var recent = (reply.recent ?? []).map(mergeInMemory)
        if let prev = miniProgramUsageCache, prev.account == account {
            for cachedItem in prev.recent {
                if miniProgramLocalLaunchTimes["\(account)|\(cachedItem.id)"] != nil,
                   !recent.contains(where: {
                       $0.versionType == cachedItem.versionType && (
                           (!cachedItem.username.isEmpty && $0.username == cachedItem.username)
                               || (!cachedItem.appId.isEmpty && $0.appId == cachedItem.appId)
                       )
                   }) {
                    recent.append(mergeInMemory(cachedItem))
                }
            }
        }
        recent = Self.sortRecentMiniPrograms(recent)
        for item in starred + recent where !item.nickname.isEmpty || !item.iconUrl.isEmpty {
            let meta = MiniProgramMetadata(
                appId: item.appId,
                username: item.username,
                nickname: item.nickname,
                iconUrl: item.iconUrl,
                appVersion: item.appVersion
            )
            if !item.appId.isEmpty { miniProgramMetadataCache[item.appId] = meta }
            if !item.username.isEmpty { miniProgramMetadataCache[item.username] = meta }
        }
        persistMiniProgramUsageCache(starred: starred, recent: recent)
        return (starred, recent)
    }

    func fetchMiniProgramMetadataBatch(_ keys: [(appId: String, username: String)]) async -> [MiniProgramMetadata] {
        guard !keys.isEmpty, !Task.isCancelled, phase == .connected, appInForeground,
              let owner = link, receptionGeneration != 0 else { return [] }
        let generation = receptionGeneration
        let reqItems: [[String: String]] = keys.prefix(24).compactMap { pair in
            let aid = pair.appId.trimmingCharacters(in: .whitespacesAndNewlines)
            let user = pair.username.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !aid.isEmpty || !user.isEmpty else { return nil }
            var obj: [String: String] = [:]
            if !aid.isEmpty { obj["app_id"] = aid }
            if !user.isEmpty { obj["username"] = user }
            return obj
        }
        guard !reqItems.isEmpty else { return [] }
        var payload: [String: Any] = [
            "action": "miniprogram_attr_batch",
            "generation": generation,
            "items": reqItems
        ]
        if let cacheDir = miniProgramCacheDirectoryPath() {
            payload["cache_dir"] = cacheDir
        }
        guard let reply = try? await owner.call(payload),
              reply.kind == "miniprogram_attr_batch",
              let resolved = reply.items else { return [] }
        for meta in resolved {
            if !meta.appId.isEmpty { miniProgramMetadataCache[meta.appId] = meta }
            if !meta.username.isEmpty { miniProgramMetadataCache[meta.username] = meta }
        }
        return resolved
    }

    func lookupMiniProgramMetadata(appId: String?, username: String?) async -> MiniProgramMetadata? {
        let aid = appId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let user = username?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let key = !aid.isEmpty ? aid : user
        guard !key.isEmpty else { return nil }
        if let cached = miniProgramMetadataCache[key] {
            return cached
        }
        if !user.isEmpty, let cached = miniProgramMetadataCache[user] {
            return cached
        }
        guard !miniProgramMetadataInFlight.contains(key),
              !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { return nil }
        let generation = receptionGeneration
        miniProgramMetadataInFlight.insert(key)
        defer { miniProgramMetadataInFlight.remove(key) }
        var payload: [String: Any] = [
            "action": "miniprogram_attr_lookup",
            "generation": generation
        ]
        if !aid.isEmpty { payload["app_id"] = aid }
        if !user.isEmpty { payload["username"] = user }
        if let cacheDir = miniProgramCacheDirectoryPath() {
            payload["cache_dir"] = cacheDir
        }
        guard let reply = try? await owner.call(payload),
              reply.kind == "miniprogram_attr",
              let meta = reply.metadata else { return nil }
        if !meta.appId.isEmpty { miniProgramMetadataCache[meta.appId] = meta }
        if !meta.username.isEmpty { miniProgramMetadataCache[meta.username] = meta }
        miniProgramMetadataCache[key] = meta
        return meta
    }

    func searchMiniPrograms(
        query: String,
        offset: UInt32 = 0,
        searchId: String = "",
        sessionId: String = ""
    ) async -> (items: [MiniProgramSearchItem], searchId: String, nextOffset: UInt32, hasMore: Bool, error: String?) {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            return ([], "", 0, false, nil)
        }
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else {
            return ([], searchId, offset, false, "当前未连接微信")
        }
        let generation = receptionGeneration
        var payload: [String: Any] = [
            "action": "miniprogram_search",
            "generation": generation,
            "query": trimmed,
            "offset": offset,
            "search_id": searchId,
            "session_id": sessionId
        ]
        if let cacheDir = miniProgramCacheDirectoryPath() {
            payload["cache_dir"] = cacheDir
        }
        do {
            let reply = try await owner.call(payload)
            guard reply.kind == "miniprogram_search" else {
                return ([], searchId, offset, false, reply.error ?? "搜索失败")
            }
            let results = reply.searchResults ?? []
            for item in results where !item.nickname.isEmpty || !item.iconUrl.isEmpty {
                let meta = MiniProgramMetadata(
                    appId: item.appId,
                    username: item.username,
                    nickname: item.nickname,
                    iconUrl: item.iconUrl,
                    signature: item.description,
                    appVersion: item.appVersion
                )
                if !item.appId.isEmpty { miniProgramMetadataCache[item.appId] = meta }
                if !item.username.isEmpty { miniProgramMetadataCache[item.username] = meta }
            }
            return (
                results,
                reply.searchId ?? searchId,
                reply.nextOffset ?? (offset + UInt32(results.count)),
                reply.hasMore ?? false,
                nil
            )
        } catch {
            return ([], searchId, offset, false, error.localizedDescription)
        }
    }

    func loadMiniProgramCoverImage(key: MessageKey, packet: Data) async -> Data? {
        let cacheKey = "\(key.threadID):\(key.serverOrLocalID)"
        if let cached = miniProgramCoverCache[cacheKey] {
            return cached
        }
        guard !miniProgramCoverInFlight.contains(cacheKey),
              !Task.isCancelled, phase == .connected, appInForeground, let owner = link else {
            return nil
        }
        miniProgramCoverInFlight.insert(cacheKey)
        defer { miniProgramCoverInFlight.remove(cacheKey) }
        let media: [String: Any] = [
            "thread": key.threadID,
            "id": key.serverOrLocalID,
            "packet": packet.base64EncodedString()
        ]
        guard let reply = try? await owner.picturePreview([
            "media": media,
            "variant": "thumbnail"
        ]), reply.kind == "image", let data = reply.imagePreview else {
            return nil
        }
        miniProgramCoverCache[cacheKey] = data
        return data
    }
}
