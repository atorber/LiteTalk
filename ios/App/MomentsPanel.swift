import AVFoundation
import ChatCore
import PhotosUI
import SwiftUI
import UIKit
import Foundation
import Darwin

private func sysctlString(_ name: String) -> String {
    var size = 0
    guard Darwin.sysctlbyname(name, nil, &size, nil, 0) == 0, size > 0 else { return "" }
    var buf = [CChar](repeating: 0, count: size)
    guard Darwin.sysctlbyname(name, &buf, &size, nil, 0) == 0 else { return "" }
    return String(cString: buf)
}

private func unameTupleString<T>(_ value: T) -> String {
    withUnsafeBytes(of: value) { raw in
        String(decoding: raw.prefix(while: { $0 != 0 }), as: UTF8.self)
    }
}

private func collectMomentsPlatformContext() -> [String: Any] {
    let info = ProcessInfo.processInfo
    let ver = info.operatingSystemVersion
    let osVersion = "\(ver.majorVersion).\(ver.minorVersion).\(ver.patchVersion)"
    let hwNcpu = UInt32(max(1, info.processorCount))
    let hwModel = sysctlString("hw.model")
    let hwMachine = sysctlString("hw.machine")
    let osBuild = sysctlString("kern.osversion")

    var sysUname = utsname()
    let hasUname = Darwin.uname(&sysUname) == 0
    let kernelSysname = hasUname ? unameTupleString(sysUname.sysname) : "Darwin"
    let kernelNodename = hasUname ? unameTupleString(sysUname.nodename) : ""
    let kernelRelease = hasUname ? unameTupleString(sysUname.release) : ""
    let kernelVersion = hasUname ? unameTupleString(sysUname.version) : ""
    let kernelMachine = hasUname ? unameTupleString(sysUname.machine) : hwMachine

    var mib: [Int32] = [CTL_KERN, KERN_BOOTTIME]
    var bootTv = timeval()
    var bootSize = MemoryLayout<timeval>.stride
    let bootSec: UInt64 = (Darwin.sysctl(&mib, UInt32(mib.count), &bootTv, &bootSize, nil, 0) == 0 && bootTv.tv_sec > 0)
        ? UInt64(bootTv.tv_sec) : 0

    let installKey = "fp.firstinstalltime"
    var firstInstall = UserDefaults.standard.integer(forKey: installKey)
    if firstInstall <= 0 {
        firstInstall = max(1, Int(Date().timeIntervalSince1970))
        UserDefaults.standard.set(firstInstall, forKey: installKey)
    }

    let language = Locale.current.language.languageCode?.identifier ?? "zh"
    let country = Locale.current.region?.identifier ?? "CN"
    let bundleId = Bundle.main.bundleIdentifier ?? "dev.agentwechat.xiaomei"
    let bundleName = (Bundle.main.object(forInfoDictionaryKey: "CFBundleName") as? String) ?? "LiteTalk"
    let bundleVersion = (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? "0.1.0"
    let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first?.path ?? ""
    let hostName = kernelNodename.isEmpty ? info.hostName : kernelNodename

    return [
        "osVersion": osVersion,
        "osBuild": osBuild,
        "hwModel": hwModel,
        "hwMachine": hwMachine,
        "hwNcpu": hwNcpu,
        "hostName": hostName,
        "language": language,
        "country": country,
        "bundleId": bundleId,
        "bundleName": bundleName,
        "bundleVersion": bundleVersion,
        "appSupportPath": appSupport,
        "ethernetMac": "",
        "firstInstallTime": UInt64(firstInstall),
        "bootTimeSec": bootSec,
        "kernelSysname": kernelSysname,
        "kernelNodename": kernelNodename,
        "kernelRelease": kernelRelease,
        "kernelVersion": kernelVersion,
        "kernelMachine": kernelMachine,
    ]
}

extension NativeWorkspace {
    func loadMoments(mode: String, force: Bool = false) async throws -> MomentsSnapshot {
        if Task.isCancelled { throw CancellationError() }
        guard phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let wireMode = (mode == "refresh" && force) ? "force_refresh" : mode
        let reply = try await owner.call(["action":"moments_feed", "generation":receptionGeneration, "mode":wireMode])
        if Task.isCancelled { throw CancellationError() }
        guard acceptsRead(reply, owner: owner, request: request) else { throw NativeIssue.unavailable }
        if let error = reply.momentsReadError, reply.account == account { throw error }
        guard reply.kind == "moments_snapshot",
              let feed = reply.moments, feed.account == account,
              feed.valid else { throw MomentsReadFailure(reason: reply.error ?? "invalid_reply", code: nil) }
        return feed
    }

    func loadUserMoments(username: String, maxId: UInt64 = 0, md5: String = "") async throws -> (page: MomentsUserPageReply, moments: MomentsSnapshot?) {
        if Task.isCancelled { throw CancellationError() }
        guard phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call([
            "action": "moments_user_page",
            "generation": receptionGeneration,
            "username": username,
            "maxId": maxId,
            "md5": md5,
        ])
        if Task.isCancelled { throw CancellationError() }
        guard acceptsRead(reply, owner: owner, request: request) else { throw NativeIssue.unavailable }
        if let error = reply.momentsReadError, reply.account == account { throw error }
        guard reply.kind == "moments_user_page", reply.account == account,
              let page = reply.momentsUserPage, page.username == username, page.valid else {
            throw MomentsReadFailure(reason: reply.error ?? "invalid_reply", code: nil)
        }
        let feed = reply.moments.flatMap { $0.account == account && $0.valid ? $0 : nil }
        return (page, feed)
    }

    func publishMomentRead(through: UInt32, for expected: String, generation: UInt64) async -> Bool {
        guard let owner = link, generation != 0, expected == account, through > 0,
              momentsFeed.account == expected, momentsFeed.interactionsState.readThrough == through,
              canAccessPairingData, receiving(owner, lease, generation) else { return false }
        let request = lease
        guard let reply = try? await owner.call(["action": "moment_notices_read", "generation": generation,
                                                 "account": expected, "through": through]),
              receiving(owner, request, generation), acceptsRead(reply, owner: owner, request: request),
              reply.kind == "moment_notices_read", reply.account == expected else { return false }
        return reply.accepted == true
    }

    func syncMomentsInteractions(keyBase64: String) async throws -> MomentsSyncReply {
        guard !Task.isCancelled, phase == .connected, appInForeground || passivePhoneReceive, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call([
            "action": "moments_sync",
            "generation": receptionGeneration,
            "key": keyBase64,
        ])
        guard acceptsRead(reply, owner: owner, request: request), !Task.isCancelled else { throw NativeIssue.unavailable }
        if let error = reply.momentsReadError, reply.account == account { throw error }
        guard reply.kind == "moments_sync", reply.account == account,
              let sync = reply.momentsSync else {
            throw MomentsReadFailure(reason: reply.error ?? "invalid_reply", code: nil)
        }
        return sync
    }

    func loadMomentDetail(postId: String) async throws -> MomentPost {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call([
            "action": "moments_detail",
            "generation": receptionGeneration,
            "post": postId,
        ])
        guard acceptsRead(reply, owner: owner, request: request), !Task.isCancelled else { throw NativeIssue.unavailable }
        if let error = reply.momentsReadError, reply.account == account { throw error }
        guard reply.kind == "moments_detail", reply.account == account,
              let post = reply.momentPost, post.id == postId, post.valid else {
            throw MomentsReadFailure(reason: reply.error ?? "invalid_reply", code: nil)
        }
        return post
    }

    func probeMomentDetail(postId: String) async throws -> (post: MomentPost?, moments: MomentsSnapshot?, deleted: Bool) {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call([
            "action": "moments_detail",
            "generation": receptionGeneration,
            "post": postId,
        ])
        guard acceptsRead(reply, owner: owner, request: request), !Task.isCancelled else { throw NativeIssue.unavailable }
        if let failure = reply.momentsReadError, reply.account == account {
            // A refusal or a temporary read failure does not prove deletion.
            guard reply.momentDeleted == true || failure.reason == "post_deleted" else { throw failure }
            let feed = reply.moments.flatMap { $0.account == account && $0.valid ? $0 : nil }
            return (nil, feed, true)
        }
        guard reply.kind == "moments_detail", reply.account == account,
              let post = reply.momentPost, post.id == postId, post.valid else {
            throw MomentsReadFailure(reason: reply.error ?? "invalid_reply", code: nil)
        }
        let feed = reply.moments.flatMap { $0.account == account && $0.valid ? $0 : nil }
        let deleted = reply.momentDeleted == true || post.remoteDeleted == true
        return (post, feed, deleted)
    }

    func momentRecord(id: String, restoring: String? = nil) async throws -> String? {
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        var payload: [String: Any] = ["action":"moments_record", "generation":receptionGeneration, "id":id]
        if let restoring { payload["record"] = restoring }
        let reply = try await owner.call(payload)
        guard acceptsRead(reply, owner: owner, request: request), reply.account == account,
              reply.kind == (restoring == nil ? "moments_record" : "moments_restored") else { throw NativeIssue.invalidReply }
        if restoring == nil, reply.momentsRecord == nil { throw NativeIssue.invalidReply }
        return reply.momentsRecord
    }

    func restoreMomentRecord(id: String, sealed: String) async throws -> MomentPost? {
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call([
            "action": "moments_record",
            "generation": receptionGeneration,
            "id": id,
            "record": sealed,
        ])
        guard acceptsRead(reply, owner: owner, request: request), reply.account == account,
              reply.kind == "moments_restored" else { throw NativeIssue.invalidReply }
        return reply.momentPost.flatMap { $0.valid ? $0 : nil }
    }

    func momentRawXML(postId: String) async -> String? {
        guard !Task.isCancelled, phase == .connected, appInForeground, let owner = link,
              receptionGeneration != 0 else { return nil }
        let request = lease
        guard let reply = try? await owner.call([
            "action": "moment_raw_xml",
            "generation": receptionGeneration,
            "post": postId,
        ]),
        acceptsRead(reply, owner: owner, request: request),
        reply.account == account,
        reply.kind == "moment_raw_xml" else { return nil }
        return reply.rawXML
    }

    func setMomentPostPrivacy(postId: String, makePrivate: Bool) async -> Result<Void, MobileFeatureError> {
        guard let fid = UInt64(postId) else {
            return .failure(.init(message: AppLanguage.text("动态 ID 无效")))
        }
        switch await callMobileFeature("sns_extra_action", params: [
            "op": "object_op",
            "feed_id": fid,
            "op_type": UInt32(makePrivate ? 2 : 3),
        ]) {
        case .success:
            return .success(())
        case .failure(let err):
            return .failure(err)
        }
    }

    var momentsOwnDisplayName: String {
        if let nick = messageInboxForDisplay?.snapshot.directory?.contacts[account]?.nickname, !nick.isEmpty {
            return nick
        }
        if !accountDisplayName.isEmpty { return accountDisplayName }
        return account
    }

    func setMomentPostSticky(postId: String, sticky: Bool) async -> Result<Void, MobileFeatureError> {
        let feedId = UInt64(postId) ?? 0
        switch await callMobileFeature("sns_extra_action", params: [
            "op": sticky ? "sticky" : "unsticky",
            "feed_id": feedId,
        ]) {
        case .success:
            momentsFeed.setStickyFeed(postId, sticky: sticky)
            return .success(())
        case .failure(let err):
            return .failure(err)
        }
    }

    func submitMoment(
        post: MomentPost,
        kind: String,
        content: String,
        comment: Int32?,
        replyCommentId: Int32? = nil,
        replyCommentId2: String? = nil,
        replyUsername: String? = nil,
        operation: UUID
    ) async throws -> NativeReply {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData, post.valid,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        var intent: [String: Any] = ["account":account, "operation":operation.uuidString.lowercased(),
                                    "post":post.id, "version":post.version, "kind":kind, "content":content]
        if let comment { intent["comment"] = comment }
        if replyCommentId != nil || replyCommentId2 != nil || replyUsername != nil {
            guard kind == "comment", let replyUsername, !replyUsername.isEmpty,
                  replyCommentId != nil || replyCommentId2 != nil else { throw NativeIssue.unavailable }
            if let replyCommentId { intent["reply_comment_id"] = replyCommentId }
            if let replyCommentId2 { intent["reply_comment_id2"] = replyCommentId2 }
            intent["reply_username"] = replyUsername
        }
        let reply = try await owner.call(["action":"moments_submit", "generation":receptionGeneration, "intent":intent])
        guard acceptsRead(reply, owner: owner, request: request), reply.account == account,
              let result = reply.momentsOutcome, result.post == post.id,
              result.operation == operation.uuidString.lowercased() else { throw NativeIssue.invalidReply }
        return reply
    }

    func forgetMoment(id: String) async throws -> MomentsSnapshot {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        let request = lease
        let reply = try await owner.call(["action":"moments_forget", "generation":receptionGeneration, "id":id])
        guard acceptsRead(reply, owner: owner, request: request), !Task.isCancelled,
              reply.kind == "moments_snapshot", let feed = reply.moments,
              feed.account == account, feed.valid else { throw NativeIssue.invalidReply }
        return feed
    }

    func publishMoment(
        draft: MomentDraft,
        operation: UUID,
        createdAt: UInt32,
        signal: FileTransferSignal? = nil
    ) async throws -> NativeReply {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              let owner = link, receptionGeneration != 0 else { throw NativeIssue.unavailable }
        guard case .ready(let mediaKind) = draft.validation else { throw NativeIssue.unavailable }
        if case .favoriteNote(let note) = draft.shareCard {
            guard note.matches(account: account, lease: lease, generation: receptionGeneration),
                  displayedFavoritesInbox != nil else { throw NativeIssue.unavailable }
        }
        let request = lease
        var mediaBlobs: [Data] = []
        var videoDuration: UInt32 = 0
        if mediaKind == "images" || mediaKind == "photo_article" {
            for item in draft.media {
                if case .image(let picture, _) = item.payload {
                    mediaBlobs.append(picture.jpeg)
                }
            }
        } else if mediaKind == "video" {
            for item in draft.media {
                if case .video(let video) = item.payload {
                    mediaBlobs = [video.movie, video.poster]
                    videoDuration = video.seconds
                    break
                }
            }
        }
        let store = messageInboxForDisplay
        var intent: [String: Any] = [
            "account": account,
            "operation": operation.uuidString.lowercased(),
            "createdAt": createdAt,
            "visibility": draft.visibility.wireValue,
            "content": draft.text,
            "mediaKind": mediaKind,
            "videoDurationSeconds": videoDuration,
            "platformContext": collectMomentsPlatformContext(),
        ]
        if let shareCard = draft.shareCard, mediaKind == "share_card" || mediaKind == "photo_article" {
            intent["shareCard"] = shareCard.wireDictionary
        }
        switch draft.visibility {
        case .visibleTo:
            let expanded = draft.visibleUserIDs
                .union(store?.contactIDs(inLabels: draft.visibleTagIDs) ?? [])
                .subtracting([account])
            intent["visibleUsers"] = Array(expanded).sorted()
            intent["visibleTagIds"] = Array(draft.visibleTagIDs).sorted()
        case .hiddenFrom:
            let expanded = draft.hiddenUserIDs
                .union(store?.contactIDs(inLabels: draft.hiddenTagIDs) ?? [])
                .subtracting([account])
            intent["hiddenUsers"] = Array(expanded).sorted()
            intent["hiddenTagIds"] = Array(draft.hiddenTagIDs).sorted()
        case .friends, .onlyMe:
            break
        }
        if draft.visibility != .onlyMe && !draft.remindUserIDs.isEmpty {
            intent["remindUsers"] = Array(draft.remindUserIDs.subtracting([account])).sorted()
        }
        if let loc = draft.location {
            intent["location"] = [
                "city": loc.city,
                "poiName": loc.poiName,
                "poiAddress": loc.poiAddress,
                "country": loc.country,
                "poiAddressName": loc.city,
                "latitude": loc.latitude,
                "longitude": loc.longitude,
                "poiScale": 0.0,
                "poiInfoUrl": "",
                "poiClassifyId": loc.classifyID,
                "poiClassifyType": loc.classifyType,
                "poiClickableStatus": 0,
            ]
        }
        let reply = try await owner.publishMoment(
            ["generation": receptionGeneration, "intent": intent],
            media: mediaBlobs,
            signal: signal
        )
        guard acceptsRead(reply, owner: owner, request: request), reply.account == account,
              let result = reply.momentsPublishOutcome,
              result.operation == operation.uuidString.lowercased() else { throw NativeIssue.invalidReply }
        if result.status == "accepted" || result.status == "accepted_sync_pending" {
            guard let raw = result.postId, MomentsSubmissionLedger.isCanonicalPostId(raw),
                  reply.momentPost.map({ $0.id == raw && $0.publisher == account && $0.remoteDeleted != true }) ?? true
            else { throw NativeIssue.invalidReply }
        } else if result.postId != nil || reply.momentPost != nil {
            throw NativeIssue.invalidReply
        }
        return reply
    }

    enum MomentPendingReconcileResult {
        case resolved(message: String, publishedPost: MomentPost?, deletedPostID: String?, updatedFeed: MomentsSnapshot?)
        case stillUncertain
    }

    func reconcilePendingMoment(_ record: MomentsPending, ledger: MomentsSubmissionLedger) async -> MomentPendingReconcileResult {
        guard !Task.isCancelled, phase == .connected, appInForeground, canAccessPairingData,
              account == record.account else { return .stillUncertain }
        let owner = account
        let currentLease = lease

        switch record.kind {
        case "delete_post":
            guard let probed = try? await probeMomentDetail(postId: record.post),
                  account == owner, lease == currentLease else { return .stillUncertain }
            if probed.deleted {
                if momentsFeed.account == owner, let current = momentsFeed.snapshot {
                    momentsFeed.snapshot = momentsFeed.retainingHistory(current, removing: [record.post])
                    momentsFeed.archivedVersions.removeValue(forKey: record.post)
                }
                if let store = inbox {
                    try? await store.deleteMoments([record.post])
                }
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: "已向微信核对：该朋友圈已删除。", publishedPost: nil, deletedPostID: record.post, updatedFeed: probed.moments)
            }
            if let live = probed.post, live.remoteDeleted != true {
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: "已向微信核对：该朋友圈仍在服务端，未被删除（未自动重试）。", publishedPost: live, deletedPostID: nil, updatedFeed: probed.moments)
            }
            return .stillUncertain

        case "publish":
            // Similar captions, media counts and empty pages prove neither
            // success nor failure. Only consult the exact acknowledged ID.
            guard let expectedId = record.expectedPostId else { return .stillUncertain }
            let confirmed: MomentPost
            let updated: MomentsSnapshot?
            if let existing = momentsFeed.snapshot?.posts.first(where: { record.matchesPublishedPost($0, ownAccount: owner) }) {
                confirmed = existing
                updated = nil
            } else {
                guard let probed = try? await probeMomentDetail(postId: expectedId),
                      account == owner, lease == currentLease, !Task.isCancelled,
                      let post = probed.post, !probed.deleted, record.matchesPublishedPost(post, ownAccount: owner)
                else { return .stillUncertain }
                confirmed = post
                updated = probed.moments
            }
            do { try ledger.finish(record.id, account: owner) } catch { return .stillUncertain }
            return .resolved(message: "已向微信核对：新朋友圈已发布成功。", publishedPost: confirmed, deletedPostID: nil, updatedFeed: updated)

        case "like", "unlike", "comment", "delete_comment":
            guard let probed = try? await probeMomentDetail(postId: record.post),
                  account == owner, lease == currentLease else { return .stillUncertain }
            if probed.deleted {
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: "已向微信核对：目标动态已删除，已解除锁定。", publishedPost: nil, deletedPostID: nil, updatedFeed: probed.moments)
            }
            guard let post = probed.post else { return .stillUncertain }
            switch record.kind {
            case "like":
                guard let liked = post.liked else { return .stillUncertain }
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: liked ? "已向微信核对：点赞已生效。" : "已向微信核对：未点赞，已解除锁定。", publishedPost: post, deletedPostID: nil, updatedFeed: probed.moments)
            case "unlike":
                guard let liked = post.liked else { return .stillUncertain }
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: !liked ? "已向微信核对：已取消点赞。" : "已向微信核对：仍为已赞状态，已解除锁定。", publishedPost: post, deletedPostID: nil, updatedFeed: probed.moments)
            case "delete_comment":
                guard let cid = record.commentId else { return .stillUncertain }
                let stillThere = post.comments.contains { $0.id == cid }
                try? ledger.finish(record.id, account: owner)
                return .resolved(message: stillThere ? "已向微信核对：评论仍在服务端，已解除锁定。" : "已向微信核对：评论已删除。", publishedPost: post, deletedPostID: nil, updatedFeed: probed.moments)
            case "comment":
                if let digest = record.contentDigest {
                    let matched = post.comments.contains {
                        $0.username == owner
                            && MomentsPending.contentDigest(for: $0.content) == digest
                            && abs(Double($0.createdAt) - record.createdAt.timeIntervalSince1970) <= 300
                    }
                    if matched {
                        try? ledger.finish(record.id, account: owner)
                        return .resolved(message: "已向微信核对：评论已发布。", publishedPost: post, deletedPostID: nil, updatedFeed: probed.moments)
                    }
                }
                if Date().timeIntervalSince(record.createdAt) >= 15 {
                    try? ledger.finish(record.id, account: owner)
                    return .resolved(message: "已向微信核对：评论未发出，已解除锁定。", publishedPost: post, deletedPostID: nil, updatedFeed: probed.moments)
                }
                return .stillUncertain
            default:
                return .stillUncertain
            }

        default:
            return .stillUncertain
        }
    }
}

@MainActor
@Observable
final class MomentsFeedStore {
    var paging = MomentsPaging()
    var account = ""
    var snapshot: MomentsSnapshot?
    var archivedVersions: [String: String] = [:]
    var interactionsState = MomentsInteractionsState()
    var expandedMedia: Set<String> = []
    var draft = MomentDraft()
    var lastVisiblePostID: String?
    var lastSilentRefreshAt: Date?
    var restoredLease: UUID?
    var lastMomentsSyncError: String?
    var coverURLByUser: [String: String] = [:]
    var coverObjectIdByUser: [String: String] = [:]
    var coverPostByUser: [String: MomentPost] = [:]
    var ownCoverLocalImage: UIImage?
    var ownCoverLoadedLease: UUID?
    var stickyFeedIds: Set<String> = []
    var feedReadThrough: UInt32 = 0
    var latestFriendPostTime: UInt32 = 0
    var latestFriendAuthor: String? = nil
    var hasUnreadFriendFeed: Bool { latestFriendPostTime > feedReadThrough }
    var collapseMarketingMoments: Bool = UserDefaults.standard.object(forKey: "xm.moments.collapseMarketingMoments") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(collapseMarketingMoments, forKey: "xm.moments.collapseMarketingMoments")
        }
    }

    private static func coverDefaultsKey(for account: String) -> String {
        "xm.moments.covers.\(account)"
    }

    private static func stickyDefaultsKey(for account: String) -> String {
        "xm.moments.sticky.\(account)"
    }

    private static func feedReadThroughDefaultsKey(for account: String) -> String {
        "xm.moments.feedReadThrough.\(account)"
    }

    func loadFeedReadThrough(for account: String) {
        guard !account.isEmpty else {
            feedReadThrough = 0
            return
        }
        let raw = UserDefaults.standard.integer(forKey: Self.feedReadThroughDefaultsKey(for: account))
        feedReadThrough = raw > 0 ? UInt32(clamping: raw) : 0
    }

    func noteFriendFeedPost(createdAt: UInt32, author: String) {
        guard createdAt > 0, author != account else { return }
        if createdAt > latestFriendPostTime {
            latestFriendPostTime = createdAt
            latestFriendAuthor = author
        }
    }

    func markFeedRead(through: UInt32) {
        guard through > feedReadThrough else { return }
        feedReadThrough = through
        if !account.isEmpty {
            UserDefaults.standard.set(Int(through), forKey: Self.feedReadThroughDefaultsKey(for: account))
        }
    }

    func reconcileRemoteFeedRead(through: UInt32?) {
        guard let through, through > feedReadThrough else { return }
        markFeedRead(through: through)
    }

    func loadStickyFeeds(for account: String) {
        guard !account.isEmpty else {
            stickyFeedIds = []
            return
        }
        let saved = UserDefaults.standard.stringArray(forKey: Self.stickyDefaultsKey(for: account)) ?? []
        stickyFeedIds = Set(saved)
    }

    func isStickyFeed(_ postId: String) -> Bool {
        stickyFeedIds.contains(postId)
    }

    func setStickyFeed(_ postId: String, sticky: Bool) {
        guard !postId.isEmpty else { return }
        if sticky {
            stickyFeedIds.insert(postId)
        } else {
            stickyFeedIds.remove(postId)
        }
        if !account.isEmpty {
            UserDefaults.standard.set(Array(stickyFeedIds).sorted(), forKey: Self.stickyDefaultsKey(for: account))
        }
    }

    func loadPersistedCovers(for account: String) {
        guard !account.isEmpty else {
            coverURLByUser = [:]
            return
        }
        coverURLByUser = UserDefaults.standard.dictionary(forKey: Self.coverDefaultsKey(for: account)) as? [String: String] ?? [:]
    }

    func updateCover(for username: String, url: String?, objectId: String?, post: MomentPost?) {
        guard !username.isEmpty else { return }
        if let url, !url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            coverURLByUser[username] = url
            if !account.isEmpty {
                var persisted = UserDefaults.standard.dictionary(forKey: Self.coverDefaultsKey(for: account)) as? [String: String] ?? [:]
                persisted[username] = url
                if persisted.count > 200 {
                    for key in Array(persisted.keys).sorted().prefix(persisted.count - 200) {
                        persisted.removeValue(forKey: key)
                    }
                }
                UserDefaults.standard.set(persisted, forKey: Self.coverDefaultsKey(for: account))
            }
        }
        if let objectId, !objectId.isEmpty {
            coverObjectIdByUser[username] = objectId
        }
        if let post {
            coverPostByUser[username] = post
        }
    }

    static func relativeTimestamp(_ seconds: UInt32, now: Date = .now) -> String {
        guard seconds > 0 else { return "" }
        let postDate = Date(timeIntervalSince1970: TimeInterval(seconds))
        let diff = Int(now.timeIntervalSince(postDate))
        if diff < 60 { return AppLanguage.text("刚刚") }
        if diff < 3600 { return "\(diff / 60)\(AppLanguage.text("分钟前"))" }
        let calendar = Calendar.current
        if calendar.isDateInToday(postDate) { return "\(diff / 3600)\(AppLanguage.text("小时前"))" }
        if calendar.isDateInYesterday(postDate) { return AppLanguage.text("昨天") }
        let days = diff / 86400
        if (2...6).contains(days) { return "\(days)\(AppLanguage.text("天前"))" }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = calendar.component(.year, from: postDate) == calendar.component(.year, from: now) ? "M月d日" : "yyyy年M月d日"
        return formatter.string(from: postDate)
    }

    func reset(for newAccount: String) {
        guard account != newAccount else { return }
        account = newAccount
        snapshot = nil
        paging = MomentsPaging()
        archivedVersions = [:]
        interactionsState = newAccount.isEmpty ? MomentsInteractionsState() : MomentsInteractionsLedger(account: newAccount).read()
        expandedMedia = []
        draft = MomentDraft()
        lastVisiblePostID = nil
        lastSilentRefreshAt = nil
        restoredLease = nil
        lastMomentsSyncError = nil
        coverObjectIdByUser = [:]
        coverPostByUser = [:]
        ownCoverLocalImage = nil
        ownCoverLoadedLease = nil
        loadPersistedCovers(for: newAccount)
        loadStickyFeeds(for: newAccount)
        loadFeedReadThrough(for: newAccount)
        latestFriendPostTime = 0
        latestFriendAuthor = nil
    }

    func retainingHistory(_ feed: MomentsSnapshot, removing: Set<String> = []) -> MomentsSnapshot {
        var merged = Dictionary(uniqueKeysWithValues: (snapshot?.account == feed.account ? snapshot!.posts : [])
            .filter { !removing.contains($0.id) }
            .map { ($0.id, $0) })
        for post in feed.posts {
            if removing.contains(post.id) { continue }
            if post.publisher == feed.account && (post.remoteDeleted == true || post.deleteAccepted == true) {
                merged.removeValue(forKey: post.id)
                continue
            }
            merged[post.id] = post
        }
        let posts = merged.values
            .filter { !($0.publisher == feed.account && ($0.remoteDeleted == true || $0.deleteAccepted == true)) }
            .sorted(by: Self.isOrderedBefore)
        return .init(
            account: feed.account,
            posts: Array(posts.prefix(500)),
            canLoadMore: feed.canLoadMore,
            limited: feed.limited || posts.count > 500
        )
    }

    static func isOrderedBefore(_ lhs: MomentPost, _ rhs: MomentPost) -> Bool {
        switch (UInt64(lhs.id), UInt64(rhs.id)) {
        case let (l?, r?):
            return l != r ? (l > r) : (lhs.id > rhs.id)
        case (_?, nil):
            return true
        case (nil, _?):
            return false
        case (nil, nil):
            return lhs.id > rhs.id
        }
    }
}

private enum MomentsWeChatTheme {
    static let linkBlue = Color(red: 0.341, green: 0.420, blue: 0.584)
    static let commentCardBg = Color(UIColor { traits in
        traits.userInterfaceStyle == .dark
            ? UIColor(white: 0.16, alpha: 1)
            : UIColor(red: 0.969, green: 0.969, blue: 0.969, alpha: 1)
    })
    static let operatePillBg = Color(red: 0.298, green: 0.298, blue: 0.298)
    static let unreadBadgeBg = Color(red: 0.22, green: 0.22, blue: 0.22)
    static let separator = Color(UIColor.separator).opacity(0.45)
}

private func resizeMomentCoverJPEG(from data: Data, maxDimension: CGFloat = 2560, maxBytes: Int = 9 * 1024 * 1024) -> Data? {
    guard let image = UIImage(data: data) else { return nil }
    let isPNG = data.starts(with: [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])
    let isJPEG = data.starts(with: [0xFF, 0xD8, 0xFF])
    if (isPNG || isJPEG) && data.count <= 10 * 1024 * 1024 {
        return data
    }
    let size = image.size
    let maxSide = max(size.width, size.height)
    let target: UIImage
    if maxSide > maxDimension, maxSide > 0 {
        let scale = maxDimension / maxSide
        let newSize = CGSize(width: max(1, (size.width * scale).rounded()), height: max(1, (size.height * scale).rounded()))
        let renderer = UIGraphicsImageRenderer(size: newSize)
        target = renderer.image { _ in
            image.draw(in: CGRect(origin: .zero, size: newSize))
        }
    } else {
        target = image
    }
    for q in [0.90, 0.80, 0.68, 0.50] {
        if let jpeg = target.jpegData(compressionQuality: q), jpeg.count <= maxBytes {
            return jpeg
        }
    }
    return target.jpegData(compressionQuality: 0.4)
}

@MainActor
private struct MomentsCoverHeaderView: View {
    let workspace: NativeWorkspace
    let username: String
    let displayName: String
    let signature: String?
    let coverURL: String?
    let coverPost: MomentPost?
    let localImage: UIImage?
    let isOwn: Bool
    let uploadingCover: Bool
    let onTapCover: () -> Void
    var onTapAvatar: (() -> Void)? = nil

    @State private var postCoverImage: UIImage?

    private var coverPostKey: String {
        "\(workspace.lease)-\(username)-\(coverPost?.id ?? "")-\(coverURL ?? "")"
    }

    var body: some View {
        VStack(spacing: 0) {
            ZStack(alignment: .bottomTrailing) {
                Button(action: onTapCover) {
                    ZStack(alignment: .center) {
                        coverBackground
                        LinearGradient(
                            colors: [.clear, .black.opacity(0.32)],
                            startPoint: .center,
                            endPoint: .bottom
                        )
                        if isOwn && localImage == nil && coverURL == nil && postCoverImage == nil && !uploadingCover {
                            VStack(spacing: 6) {
                                Image(systemName: "photo.on.rectangle.angled")
                                    .font(.title2)
                                    .foregroundStyle(.white.opacity(0.85))
                                Text(AppLanguage.text("轻触设置相册封面"))
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.white.opacity(0.85))
                            }
                            .padding(.bottom, 12)
                        }
                        if uploadingCover {
                            VStack(spacing: 8) {
                                ProgressView()
                                    .tint(.white)
                                Text(AppLanguage.text("正在更换封面…"))
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.white)
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                            .background(.black.opacity(0.55), in: RoundedRectangle(cornerRadius: 10))
                        }
                    }
                    .frame(height: 272)
                    .frame(maxWidth: .infinity)
                    .clipped()
                }
                .buttonStyle(.plain)

                HStack(alignment: .center, spacing: 12) {
                    Text(verbatim: displayName)
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(.white)
                        .lineLimit(1)
                        .shadow(color: .black.opacity(0.55), radius: 3, x: 0, y: 1)
                        .padding(.bottom, 16)

                    Group {
                        if let onTapAvatar {
                            Button(action: onTapAvatar) {
                                avatarTile
                            }
                            .buttonStyle(.plain)
                        } else {
                            avatarTile
                        }
                    }
                }
                .padding(.trailing, 14)
                .offset(y: 18)
            }
            .padding(.bottom, 22)

            if let sig = signature?.trimmingCharacters(in: .whitespacesAndNewlines), !sig.isEmpty {
                HStack {
                    Spacer()
                    Text(verbatim: sig)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                        .multilineTextAlignment(.trailing)
                }
                .padding(.horizontal, 14)
                .padding(.top, 2)
                .padding(.bottom, 10)
            }
        }
        .background(Color(UIColor.systemBackground))
        .task(id: coverPostKey) {
            postCoverImage = nil
            guard localImage == nil,
                  (coverURL == nil || coverURL?.isEmpty == true),
                  let coverPost,
                  let media = coverPost.media.first else { return }
            if let file = try? await workspace.fetchMomentMedia(post: coverPost, media: media, preview: false),
               let img = UIImage(contentsOfFile: file.staging.url.path) {
                postCoverImage = img
            } else if let file = try? await workspace.fetchMomentMedia(post: coverPost, media: media, preview: true),
                      let img = UIImage(contentsOfFile: file.staging.url.path) {
                postCoverImage = img
            }
        }
    }

    private var avatarTile: some View {
        Avatar(
            chat: .init(id: username, title: displayName, symbol: "person.fill", tint: 0, group: false),
            size: 66,
            store: workspace.messageInboxForDisplay,
            workspace: workspace
        )
        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .stroke(Color(UIColor.systemBackground), lineWidth: 2)
        )
        .shadow(color: .black.opacity(0.18), radius: 3, x: 0, y: 1)
    }

    @ViewBuilder
    private var coverBackground: some View {
        if let localImage {
            Image(uiImage: localImage)
                .resizable()
                .scaledToFill()
        } else if let postCoverImage {
            Image(uiImage: postCoverImage)
                .resizable()
                .scaledToFill()
        } else if let coverURL, let url = URL(string: coverURL) {
            AsyncImage(url: url) { phase in
                switch phase {
                case .success(let img):
                    img.resizable().scaledToFill()
                case .failure:
                    coverPlaceholderGradient
                default:
                    ZStack {
                        coverPlaceholderGradient
                        ProgressView().tint(.white.opacity(0.75))
                    }
                }
            }
        } else {
            coverPlaceholderGradient
        }
    }

    private var coverPlaceholderGradient: some View {
        LinearGradient(
            colors: [
                Color(red: 0.21, green: 0.24, blue: 0.29),
                Color(red: 0.14, green: 0.16, blue: 0.20)
            ],
            startPoint: .topLeading,
            endPoint: .bottomTrailing
        )
    }
}

@MainActor
private struct MomentsCoverViewerSheet: View {
    let workspace: NativeWorkspace
    let coverURL: String?
    let coverPost: MomentPost?
    let localImage: UIImage?
    let isOwn: Bool
    let onChangeCover: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var fetchedPostCover: UIImage?

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let localImage {
                Image(uiImage: localImage).resizable().scaledToFit()
            } else if let fetchedPostCover {
                Image(uiImage: fetchedPostCover).resizable().scaledToFit()
            } else if let coverURL, let url = URL(string: coverURL) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let img):
                        img.resizable().scaledToFit()
                    case .failure:
                        Text(AppLanguage.text("封面加载失败")).foregroundStyle(.white.opacity(0.7))
                    default:
                        ProgressView().tint(.white)
                    }
                }
            } else {
                Text(AppLanguage.text("暂未设置相册封面")).foregroundStyle(.white.opacity(0.7))
            }

            VStack {
                HStack {
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.body.weight(.semibold))
                            .foregroundStyle(.white)
                            .padding(10)
                            .background(.black.opacity(0.45), in: Circle())
                    }
                    Spacer()
                }
                .padding(.horizontal, 16)
                .padding(.top, 12)
                Spacer()
                if isOwn {
                    HStack {
                        Spacer()
                        Button {
                            dismiss()
                            onChangeCover()
                        } label: {
                            Label(AppLanguage.text("换个封面"), systemImage: "photo")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 8)
                                .background(.white.opacity(0.18), in: Capsule())
                        }
                    }
                    .padding(20)
                }
            }
        }
        .task(id: coverPost?.id) {
            guard localImage == nil,
                  (coverURL == nil || coverURL?.isEmpty == true),
                  let coverPost,
                  let media = coverPost.media.first else { return }
            if let file = try? await workspace.fetchMomentMedia(post: coverPost, media: media, preview: false),
               let img = UIImage(contentsOfFile: file.staging.url.path) {
                fetchedPostCover = img
            }
        }
    }
}

@MainActor
private struct MomentsMediaGridView: View {
    let workspace: NativeWorkspace
    let post: MomentPost
    let isExpanded: Bool
    let onToggleExpand: () -> Void
    let onOpen: (MomentMedia, MomentDownloaded?) -> Void

    var body: some View {
        let count = post.media.count
        let visibleCount = MomentDisplayPolicy.visibleCount(total: count, expanded: isExpanded)
        let items = Array(post.media.prefix(visibleCount))

        VStack(alignment: .leading, spacing: 6) {
            if count == 1, let media = items.first {
                MomentMediaTile(workspace: workspace, post: post, media: media, presentation: .single) {
                    onOpen(media, $0)
                }
                .frame(maxWidth: 228, alignment: .leading)
                .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
            } else if !items.isEmpty {
                let columns = count == 4 ? 2 : 3
                let maxGridWidth: CGFloat = count == 4 ? 182 : 272
                LazyVGrid(
                    columns: Array(repeating: GridItem(.flexible(), spacing: 4), count: columns),
                    alignment: .leading,
                    spacing: 4
                ) {
                    ForEach(items) { media in
                        MomentMediaTile(workspace: workspace, post: post, media: media) {
                            onOpen(media, $0)
                        }
                    }
                }
                .frame(maxWidth: maxGridWidth, alignment: .leading)
            } else {
                Label("\(post.mediaCount) 项媒体的元数据未匹配", systemImage: "photo.on.rectangle")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                if let issue = post.mediaIssue {
                    Text(verbatim: issue).font(.caption2).textSelection(.enabled)
                }
            }

            if count > 9 {
                Button(isExpanded ? AppLanguage.text("收起媒体") : "显示全部 \(count) 项媒体", action: onToggleExpand)
                    .font(.footnote)
                    .foregroundStyle(MomentsWeChatTheme.linkBlue)
                    .buttonStyle(.plain)
            }
        }
    }
}

@MainActor
private struct MomentsWeChatOperateBar: View {
    let liked: Bool?
    let disabled: Bool
    let isExpanded: Bool
    let onToggleExpanded: () -> Void
    let onToggleLike: () -> Void
    let onComment: () -> Void

    var body: some View {
        HStack(spacing: 8) {
            if isExpanded {
                HStack(spacing: 0) {
                    Button {
                        onToggleExpanded()
                        onToggleLike()
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: liked == true ? "heart.fill" : "heart")
                                .font(.caption)
                                .foregroundStyle(liked == true ? .pink : .white)
                            Text(liked == true ? AppLanguage.text("取消") : AppLanguage.text("赞"))
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.white)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                    }
                    .buttonStyle(.plain)

                    Rectangle()
                        .fill(.white.opacity(0.18))
                        .frame(width: 0.5, height: 18)

                    Button {
                        onToggleExpanded()
                        onComment()
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "bubble.right")
                                .font(.caption)
                                .foregroundStyle(.white)
                            Text(AppLanguage.text("评论"))
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.white)
                        }
                        .padding(.horizontal, 14)
                        .padding(.vertical, 7)
                    }
                    .buttonStyle(.plain)
                }
                .background(MomentsWeChatTheme.operatePillBg, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                .transition(.scale(scale: 0.9, anchor: .trailing).combined(with: .opacity))
            }

            Button(action: onToggleExpanded) {
                Image(systemName: "ellipsis")
                    .font(.caption.weight(.bold))
                    .foregroundStyle(MomentsWeChatTheme.linkBlue)
                    .frame(width: 32, height: 20)
                    .background(Color(UIColor.secondarySystemFill), in: RoundedRectangle(cornerRadius: 4, style: .continuous))
            }
            .buttonStyle(.plain)
            .disabled(disabled)
            .accessibilityLabel(AppLanguage.text("点赞或评论"))
        }
        .animation(.easeOut(duration: 0.16), value: isExpanded)
    }
}

@MainActor
private struct MomentsWeChatLikeCommentBox: View {
    let workspace: NativeWorkspace
    let post: MomentPost
    let likesDisplay: String
    let canInteract: Bool
    let displayNameFor: (String, String) -> String
    let onTapComment: (MomentComment) -> Void
    let onDeleteComment: (MomentComment) -> Void
    let onOpenImage: (UInt32, MomentCommentImage) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            if !post.likes.isEmpty {
                HStack(alignment: .top, spacing: 5) {
                    Image(systemName: "heart")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(MomentsWeChatTheme.linkBlue)
                        .padding(.top, 3)
                    Text(verbatim: likesDisplay)
                        .font(.system(size: 13.5, weight: .medium))
                        .foregroundStyle(MomentsWeChatTheme.linkBlue)
                        .lineSpacing(2)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .padding(.horizontal, 9)
                .padding(.vertical, 6)
            }

            if !post.likes.isEmpty && !post.comments.isEmpty {
                Rectangle()
                    .fill(MomentsWeChatTheme.separator)
                    .frame(height: 0.5)
            }

            if !post.comments.isEmpty {
                VStack(alignment: .leading, spacing: 5) {
                    ForEach(Array(post.comments.enumerated()), id: \.offset) { idx, comment in
                        let canDelete = (comment.username == workspace.account || post.publisher == workspace.account) && (comment.id ?? 0) != 0
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(alignment: .top, spacing: 4) {
                                Button {
                                    onTapComment(comment)
                                } label: {
                                    commentAttributedText(comment)
                                        .font(.system(size: 14))
                                        .multilineTextAlignment(.leading)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                }
                                .buttonStyle(.plain)
                                .disabled(!canInteract || !comment.canReply)

                                if canDelete {
                                    Button(AppLanguage.text("删除")) {
                                        onDeleteComment(comment)
                                    }
                                    .font(.caption2)
                                    .foregroundStyle(.red)
                                    .buttonStyle(.plain)
                                    .disabled(!canInteract)
                                }
                            }

                            if !comment.images.isEmpty {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 6) {
                                        ForEach(comment.images) { img in
                                            MomentCommentImageTile(
                                                workspace: workspace,
                                                post: post,
                                                commentIndex: UInt32(idx),
                                                image: img
                                            ) {
                                                onOpenImage(UInt32(idx), img)
                                            }
                                        }
                                    }
                                }
                            }
                            if !comment.emojis.isEmpty {
                                ScrollView(.horizontal, showsIndicators: false) {
                                    HStack(spacing: 6) {
                                        ForEach(comment.emojis) { emoji in
                                            MomentCommentEmojiAttachmentView(
                                                workspace: workspace,
                                                post: post,
                                                commentIndex: UInt32(idx),
                                                emoji: emoji
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, 9)
                .padding(.vertical, 6)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(MomentsWeChatTheme.commentCardBg, in: RoundedRectangle(cornerRadius: 4, style: .continuous))
    }

    private func commentAttributedText(_ comment: MomentComment) -> Text {
        let authorName = displayNameFor(comment.username, comment.title)
        let contentRendered = WeChatEmojiDisplay.bundled.render(comment.content)
        var text = Text(authorName)
            .fontWeight(.medium)
            .foregroundStyle(MomentsWeChatTheme.linkBlue)
        if let replyUser = comment.replyUsername, !replyUser.isEmpty {
            let replyName = displayNameFor(replyUser, replyUser)
            text = text
                + Text(" 回复 ").foregroundStyle(.primary)
                + Text(replyName).fontWeight(.medium).foregroundStyle(MomentsWeChatTheme.linkBlue)
        }
        text = text + Text("：\(contentRendered)").foregroundStyle(.primary)
        return text
    }
}

@MainActor
private struct MomentCommentRow: View {
    let workspace: NativeWorkspace
    let post: MomentPost
    let commentIndex: UInt32
    let comment: MomentComment
    let displayText: String
    let canInteract: Bool
    let canDelete: Bool
    let onTapComment: () -> Void
    let onDelete: () -> Void
    let onOpenImage: (MomentCommentImage) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top) {
                Button(action: onTapComment) {
                    Text(verbatim: WeChatEmojiDisplay.bundled.render(displayText))
                        .font(.subheadline)
                        .foregroundStyle(.primary)
                        .multilineTextAlignment(.leading)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
                .disabled(!canInteract || !comment.canReply)
                Spacer(minLength: 8)
                if canDelete {
                    Button("删除", action: onDelete)
                        .font(.caption).buttonStyle(.borderless).tint(.red)
                        .disabled(!canInteract)
                }
            }
            if !comment.images.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(comment.images) { img in
                            MomentCommentImageTile(
                                workspace: workspace,
                                post: post,
                                commentIndex: commentIndex,
                                image: img
                            ) {
                                onOpenImage(img)
                            }
                        }
                    }
                }
            }
            if !comment.emojis.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(comment.emojis) { emoji in
                            MomentCommentEmojiAttachmentView(
                                workspace: workspace,
                                post: post,
                                commentIndex: commentIndex,
                                emoji: emoji
                            )
                        }
                    }
                }
            }
        }
    }
}

/// List creates this row near the bottom. Cancel the debounce when it scrolls
/// away, but let an admitted read finish even when new rows displace the footer.
@MainActor
private struct MomentsPageFooter: View {
    let paging: MomentsPaging
    let enabled: Bool
    let load: (UInt64, Bool) async -> Void

    var body: some View {
        if let cursor = paging.cursor {
            if paging.retry {
                Button("重试加载更多动态") { Task { await load(cursor, true) } }
                    .disabled(!enabled)
            } else {
                ProgressView("正在加载更多动态…")
                    .task(id: enabled ? cursor : nil) {
                        guard enabled else { return }
                        do { try await Task.sleep(for: .milliseconds(150)) } catch { return }
                        guard !Task.isCancelled else { return }
                        Task { await load(cursor, false) }
                    }
            }
        } else if paging.stopped {
            Text("分页未推进，请下拉刷新。").font(.footnote).foregroundStyle(.secondary)
        }
    }
}

@MainActor
private struct MomentsFeedBottomStatusView: View {
    let snapshot: MomentsSnapshot
    let feedStore: MomentsFeedStore
    let workspace: NativeWorkspace
    let connected: Bool
    let busy: Bool
    let onLoadMore: (UInt64, Bool) async -> Void

    var body: some View {
        Group {
            if snapshot.limited || snapshot.posts.count >= 500 {
                Text("已达本机显示上限，保留已读动态；可刷新重新读取。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else if snapshot.canLoadMore, feedStore.paging.lease == workspace.lease,
                      !snapshot.posts.isEmpty, connected {
                MomentsPageFooter(paging: feedStore.paging, enabled: !busy, load: onLoadMore)
            } else if !snapshot.posts.isEmpty {
                Text("—— 已显示全部动态 ——")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            } else {
                ContentUnavailableView(
                    "暂未返回动态",
                    systemImage: "photo.on.rectangle.angled",
                    description: Text("可下拉刷新；空结果不代表朋友圈为空。")
                )
            }
        }
        .frame(maxWidth: .infinity)
    }
}

@MainActor
struct MomentsPanel: View {
    let workspace: NativeWorkspace
    @Environment(\.scenePhase) private var scene
    @State private var busy = false
    @State private var silentRefreshing = false
    @State private var reconcilingPending = false
    @State private var archiveNotice: String?
    @State private var notice: String?
    @State private var proposal: MomentProposal?
    @State private var pending: [MomentsPending] = []
    @State private var clearPending: MomentsPending?
    @State private var ledgerAvailable = true
    @State private var mediaViewer: MomentGallery?
    @State private var commentImageViewer: MomentCommentImageTarget?
    @State private var showingComposer = false
    @State private var sharedLink: ChatWebLink?
    @State private var miniProgramToOpen: MiniProgramLaunchInfo?
    @State private var inspectingMusicTarget: InspectingMusicTarget?
    @State private var reportingPost: MomentPost?
    @State private var confirmLocalDelete: MomentPost?
    @State private var showingInteractions = false
    @State private var showingSnsAdvancedTools = false
    @State private var jumpDetailPostID: String?
    @State private var highlightedPostID: String?
    @State private var commentMenuTarget: (post: MomentPost, comment: MomentComment)?
    @State private var showingCommentMenu = false
    @State private var expandedTextIDs: Set<String> = []
    @State private var activeOperatePostID: String?
    @State private var showingCoverActions = false
    @State private var showingCoverPicker = false
    @State private var showingCoverViewer = false
    @State private var coverPickerItem: PhotosPickerItem?
    @State private var uploadingCover = false
    @State private var navigateToOwnAlbum = false
    @State private var expandedFoldIDs: Set<String> = []
    @Environment(\.openURL) private var openURL
    private let ledger = MomentsSubmissionLedger.device

    private var ownProfile: ContactProfile? {
        workspace.messageInboxForDisplay?.snapshot.directory?.contacts[workspace.account]
    }
    private var ownDisplayName: String {
        if let nick = ownProfile?.nickname, !nick.isEmpty { return nick }
        if !workspace.accountDisplayName.isEmpty { return workspace.accountDisplayName }
        return workspace.account
    }

    private var feedStore: MomentsFeedStore { workspace.momentsFeed }
    private var snapshot: MomentsSnapshot? {
        get { feedStore.snapshot }
        nonmutating set { feedStore.snapshot = newValue }
    }
    private var archivedVersions: [String: String] {
        get { feedStore.archivedVersions }
        nonmutating set { feedStore.archivedVersions = newValue }
    }
    private var interactionsState: MomentsInteractionsState {
        get { feedStore.interactionsState }
        nonmutating set { feedStore.interactionsState = newValue }
    }
    private var expandedMedia: Set<String> {
        get { feedStore.expandedMedia }
        nonmutating set { feedStore.expandedMedia = newValue }
    }
    private var draft: MomentDraft {
        get { feedStore.draft }
        nonmutating set { feedStore.draft = newValue }
    }
    private var connected: Bool { workspace.phase == .connected && workspace.appInForeground && scene == .active }

    var body: some View {
        ScrollViewReader { scrollProxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    MomentsCoverHeaderView(
                        workspace: workspace,
                        username: workspace.account,
                        displayName: ownDisplayName,
                        signature: ownProfile?.signature,
                        coverURL: feedStore.coverURLByUser[workspace.account],
                        coverPost: feedStore.coverPostByUser[workspace.account],
                        localImage: feedStore.ownCoverLocalImage,
                        isOwn: true,
                        uploadingCover: uploadingCover,
                        onTapCover: {
                            activeOperatePostID = nil
                            showingCoverActions = true
                        },
                        onTapAvatar: {
                            activeOperatePostID = nil
                            navigateToOwnAlbum = true
                        }
                    )

                    if !interactionsState.unreadIds.isEmpty {
                        unreadInteractionsBanner
                            .padding(.top, 4)
                            .padding(.bottom, 16)
                    }

                    if !pending.isEmpty {
                        pendingBanner
                            .padding(.horizontal, 14)
                            .padding(.bottom, 12)
                    }

                    if let notice {
                        Text(verbatim: notice)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                            .padding(.horizontal, 14)
                            .padding(.bottom, 8)
                    }
                    if let archiveNotice {
                        Text(verbatim: archiveNotice)
                            .font(.caption)
                            .foregroundStyle(.orange)
                            .padding(.horizontal, 14)
                            .padding(.bottom, 8)
                    }
                    if !ledgerAvailable {
                        Text("操作记录不可用，已停用发送操作。请勿重复提交，先检查本机存储。")
                            .font(.caption)
                            .foregroundStyle(.red)
                            .padding(.horizontal, 14)
                            .padding(.bottom, 8)
                    }

                    if let snapshot, snapshot.account == workspace.account {
                        timelineCollapseToggleBar
                        let timelineItems = MomentsFeedGrouping.buildTimelineItems(
                            posts: snapshot.posts,
                            ownAccount: workspace.account,
                            collapseEnabled: feedStore.collapseMarketingMoments
                        )
                        ForEach(timelineItems) { item in
                            switch item {
                            case .post(let post):
                                VStack(spacing: 0) {
                                    postRow(post)
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 14)
                                        .background(highlightedPostID == post.id ? Color.accentColor.opacity(0.10) : Color.clear)
                                    Rectangle()
                                        .fill(MomentsWeChatTheme.separator)
                                        .frame(height: 0.5)
                                }
                                .id(post.id)
                            case .collapsed(let foldID, let publisher, let authorFallback, let groupPosts):
                                let authorTitle = displayName(for: publisher, fallback: authorFallback)
                                let isExpanded = expandedFoldIDs.contains(foldID)
                                VStack(spacing: 0) {
                                    collapsedGroupCard(
                                        foldID: foldID,
                                        authorTitle: authorTitle,
                                        count: groupPosts.count,
                                        expanded: isExpanded
                                    )
                                    if isExpanded {
                                        ForEach(groupPosts) { post in
                                            VStack(spacing: 0) {
                                                postRow(post)
                                                    .padding(.horizontal, 14)
                                                    .padding(.vertical, 14)
                                                    .background(highlightedPostID == post.id ? Color.accentColor.opacity(0.10) : Color.clear)
                                                Rectangle()
                                                    .fill(MomentsWeChatTheme.separator)
                                                    .frame(height: 0.5)
                                            }
                                            .id(post.id)
                                        }
                                    } else {
                                        Rectangle()
                                            .fill(MomentsWeChatTheme.separator)
                                            .frame(height: 0.5)
                                    }
                                }
                            }
                        }

                        MomentsFeedBottomStatusView(
                            snapshot: snapshot,
                            feedStore: feedStore,
                            workspace: workspace,
                            connected: connected,
                            busy: busy || silentRefreshing || reconcilingPending,
                            onLoadMore: { cursor, manual in
                                await load("more", cursor: cursor, manual: manual)
                            }
                        )
                        .padding(.horizontal, 16)
                        .padding(.vertical, 22)
                    } else if !busy {
                        ContentUnavailableView(
                            AppLanguage.text("朋友圈"),
                            systemImage: "photo.on.rectangle.angled",
                            description: Text(AppLanguage.text("从当前授权账号读取朋友圈，下拉即可刷新。"))
                        )
                        .padding(.vertical, 40)
                    }

                    if busy {
                        ProgressView(AppLanguage.text("正在加载朋友圈…"))
                            .padding(.vertical, 16)
                    }
                }
            }
            .background(Color(UIColor.systemBackground))
            .navigationTitle(AppLanguage.text("朋友圈"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button {
                        activeOperatePostID = nil
                        showingComposer = true
                    } label: {
                        Image(systemName: "camera")
                    }
                    .disabled(!connected)
                    .accessibilityLabel(AppLanguage.text("发表朋友圈"))

                    Menu {
                        Button {
                            showingInteractions = true
                        } label: {
                            Label(
                                interactionsState.unreadIds.isEmpty
                                    ? AppLanguage.text("消息列表")
                                    : "\(AppLanguage.text("新消息")) (\(interactionsState.unreadIds.count))",
                                systemImage: interactionsState.unreadIds.isEmpty ? "bell" : "bell.badge"
                            )
                        }
                        Button {
                            navigateToOwnAlbum = true
                        } label: {
                            Label(AppLanguage.text("我的相册"), systemImage: "person.crop.rectangle.stack")
                        }
                        .disabled(!connected)
                        Button {
                            showingCoverPicker = true
                        } label: {
                            Label(AppLanguage.text("更换相册封面"), systemImage: "photo")
                        }
                        .disabled(!connected || uploadingCover)
                        Button {
                            showingSnsAdvancedTools = true
                        } label: {
                            Label(AppLanguage.text("分组标签、回忆与配乐"), systemImage: "tag")
                        }
                        .disabled(!connected)
                        Button {
                            Task {
                                await load("refresh", force: true)
                                await fetchOwnCover(force: true)
                            }
                        } label: {
                            Label(AppLanguage.text("刷新朋友圈"), systemImage: "arrow.clockwise")
                        }
                        .disabled(busy || !connected)
                        Button {
                            Task { await verifyArchivedMoments() }
                        } label: {
                            Label(AppLanguage.text("核验已删除动态"), systemImage: "checkmark.arrow.trianglehead.counterclockwise")
                        }
                        .disabled(busy || !connected || (snapshot?.posts.isEmpty ?? true))
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                    .accessibilityLabel(AppLanguage.text("更多操作"))
                }
            }
            .navigationDestination(isPresented: $navigateToOwnAlbum) {
                UserMomentsPanel(workspace: workspace, username: workspace.account, displayTitle: AppLanguage.text("我的朋友圈"))
            }
            .navigationDestination(item: $jumpDetailPostID) { postId in
                MomentDetailView(workspace: workspace, postId: postId)
            }
            .sheet(isPresented: $showingSnsAdvancedTools) {
                MomentsAdvancedToolsSheet(workspace: workspace) { url, objectId in
                    feedStore.updateCover(for: workspace.account, url: url, objectId: objectId, post: nil)
                    Task { await fetchOwnCover(force: true) }
                }
            }
            .refreshable {
                let task = Task { @MainActor in
                    await load("refresh", force: true)
                    await fetchOwnCover(force: true)
                }
                await task.value
            }
            .task(id: workspace.lease) {
                let owner = workspace.account
                if feedStore.account != owner {
                    feedStore.reset(for: owner)
                    showingComposer = false
                    showingInteractions = false
                    jumpDetailPostID = nil
                    highlightedPostID = nil
                    activeOperatePostID = nil
                    proposal = nil
                    clearPending = nil
                }
                reloadPending()
                if feedStore.snapshot == nil {
                    await restoreArchive(preserveDisplay: false)
                    await load("refresh", force: false, silent: false)
                } else {
                    if feedStore.restoredLease != workspace.lease {
                        await restoreArchive(preserveDisplay: true)
                    }
                    let shouldRefresh = feedStore.lastSilentRefreshAt.map { Date().timeIntervalSince($0) > 15 } ?? true
                    if connected && (shouldRefresh || feedStore.paging.lease != workspace.lease) {
                        await load("refresh", force: false, silent: true)
                    }
                }
                if connected {
                    await fetchOwnCover(force: false)
                }
                if connected && !pending.isEmpty {
                    await reconcilePendingSubmissions(showNotice: false)
                }
            }
            .sheet(isPresented: $showingInteractions) {
                MomentsInteractionsPanel(
                    workspace: workspace,
                    state: Binding(get: { feedStore.interactionsState }, set: { feedStore.interactionsState = $0 }),
                    onJump: { item in
                        showingInteractions = false
                        if snapshot?.posts.contains(where: { $0.id == item.postId }) == true {
                            if let snapshot {
                                let timelineItems = MomentsFeedGrouping.buildTimelineItems(
                                    posts: snapshot.posts,
                                    ownAccount: workspace.account,
                                    collapseEnabled: feedStore.collapseMarketingMoments
                                )
                                for entry in timelineItems {
                                    if case .collapsed(let foldID, _, _, let groupPosts) = entry,
                                       groupPosts.contains(where: { $0.id == item.postId }) {
                                        expandedFoldIDs.insert(foldID)
                                    }
                                }
                            }
                            highlightedPostID = item.postId
                            Task {
                                try? await Task.sleep(for: .milliseconds(150))
                                withAnimation {
                                    scrollProxy.scrollTo(item.postId, anchor: .top)
                                }
                                try? await Task.sleep(for: .seconds(2))
                                if highlightedPostID == item.postId {
                                    highlightedPostID = nil
                                }
                            }
                        } else {
                            jumpDetailPostID = item.postId
                        }
                    }
                )
            }
        }
        .confirmationDialog(AppLanguage.text("相册封面"), isPresented: $showingCoverActions, titleVisibility: .visible) {
            Button(AppLanguage.text("从手机相册选择")) {
                showingCoverPicker = true
            }
            .disabled(!connected || uploadingCover)
            if feedStore.ownCoverLocalImage != nil || feedStore.coverURLByUser[workspace.account] != nil || feedStore.coverPostByUser[workspace.account] != nil {
                Button(AppLanguage.text("查看封面大图")) {
                    showingCoverViewer = true
                }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        }
        .photosPicker(isPresented: $showingCoverPicker, selection: $coverPickerItem, matching: .images)
        .onChange(of: coverPickerItem) { _, item in
            guard let item else { return }
            coverPickerItem = nil
            Task { await uploadSelectedCover(item) }
        }
        .fullScreenCover(isPresented: $showingCoverViewer) {
            MomentsCoverViewerSheet(
                workspace: workspace,
                coverURL: feedStore.coverURLByUser[workspace.account],
                coverPost: feedStore.coverPostByUser[workspace.account],
                localImage: feedStore.ownCoverLocalImage,
                isOwn: true,
                onChangeCover: {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                        showingCoverPicker = true
                    }
                }
            )
        }
        .sheet(item: $proposal) { item in
            MomentsActionSheet(
                workspace: workspace,
                proposal: item,
                submit: { content in
                    proposal = nil
                    Task { await submit(item, content: content) }
                },
                onSendEmojiComment: { content, md5, desc in
                    await sendEmojiComment(for: item.post, content: content, md5: md5, desc: desc)
                }
            )
        }
        .confirmationDialog(
            commentMenuTarget.map { displayName(for: $0.comment.username, fallback: $0.comment.title) } ?? "评论操作",
            isPresented: $showingCommentMenu,
            titleVisibility: .visible
        ) {
            if let target = commentMenuTarget {
                if target.comment.canReply {
                    Button("回复 \(displayName(for: target.comment.username, fallback: target.comment.title))") {
                        propose(target.post, kind: "comment", replyTo: target.comment)
                    }
                    if (target.comment.id ?? 0) != 0 && (target.comment.username == workspace.account || target.post.publisher == workspace.account) {
                        Button("删除评论", role: .destructive) {
                            propose(target.post, kind: "delete_comment", comment: target.comment)
                        }
                    }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .sheet(item: $mediaViewer) { item in MomentMediaViewer(workspace: workspace, gallery: item) }
        .sheet(item: $commentImageViewer) { item in MomentCommentImageViewer(workspace: workspace, target: item) }
        .sheet(isPresented: $showingComposer) {
            MomentComposer(
                workspace: workspace,
                draft: Binding(get: { feedStore.draft }, set: { feedStore.draft = $0 }),
                ledger: ledger,
                ledgerAvailable: ledgerAvailable,
                hasPendingPublish: pending.contains { $0.kind == "publish" },
                onPublished: { feed, publishedPost in
                    let account = workspace.account
                    var base = feed.flatMap { $0.account == account && $0.valid ? $0 : nil }
                        ?? snapshot
                        ?? MomentsSnapshot(account: account, posts: [], canLoadMore: false, limited: false)
                    if let publishedPost, publishedPost.valid,
                       !base.posts.contains(where: { $0.id == publishedPost.id }) {
                        base = MomentsSnapshot(
                            account: base.account,
                            posts: [publishedPost] + base.posts,
                            canLoadMore: base.canLoadMore,
                            limited: base.limited
                        )
                    }
                    let retained = retainingHistory(base)
                    snapshot = retained
                    return await persist(retained, requiredPostIDs: publishedPost.map { [$0.id] } ?? [])
                },
                onPendingChanged: {
                    reloadPending()
                },
                onReconcilePending: {
                    await reconcilePendingSubmissions(showNotice: true)
                },
                onNotice: { message in
                    notice = message
                }
            ).id(workspace.lease)
        }
        .fullScreenCover(item: $sharedLink) { item in
            LinkOpenPanel(link: item, workspace: workspace, scene: .moments)
        }
        .fullScreenCover(item: $miniProgramToOpen) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace) { url in
                let card = LinkCard(kind: .link, title: launch.displayTitle, summary: launch.description, url: url.absoluteString, source: launch.sourceDisplayName, durationSeconds: nil)
                sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: launch.id), source: .card(card), address: url)
            }
        }
        .sheet(item: $inspectingMusicTarget) { target in
            MusicCardRawInspectorPanel(
                card: target.card,
                rawXMLLoader: target.momentPostID.map { postID in
                    { await workspace.momentRawXML(postId: postID) }
                }
            )
        }
        .sheet(item: $reportingPost) { post in
            ReportViolationSheet(
                workspace: workspace,
                targetTitle: "朋友圈动态 · \(post.publisher)",
                targetID: post.id
            )
        }
        .onChange(of: workspace.lease) { _, _ in
            mediaViewer = nil
            sharedLink = nil
            inspectingMusicTarget = nil
            showingComposer = false
            activeOperatePostID = nil
        }
        .onChange(of: scene) { _, value in
            if value != .active {
                mediaViewer = nil
                sharedLink = nil
                inspectingMusicTarget = nil
                activeOperatePostID = nil
            }
        }
        .alert("已在微信确认此操作的结果？", isPresented: Binding(get: { clearPending != nil }, set: { if !$0 { clearPending = nil } })) {
            Button("已核对，只解除锁定", role: .destructive) {
                guard let record = clearPending, record.account == workspace.account,
                      !busy, !reconcilingPending, scene == .active else { return }
                do { try ledger.finish(record.id, account: workspace.account); reloadPending(); notice = "锁定已解除；不会重发之前的操作。" }
                catch { ledgerAvailable = false }
                clearPending = nil
            }
            Button("取消", role: .cancel) { clearPending = nil }
        } message: {
            Text("结果不明时不能自动重发。请先在官方微信检查，再确认。此按钮不会点赞、评论或删除。")
        }
        .confirmationDialog("从本机删除这条朋友圈记录？", isPresented: Binding(get: { confirmLocalDelete != nil }, set: { if !$0 { confirmLocalDelete = nil } }), titleVisibility: .visible) {
            Button("删除本机记录", role: .destructive) {
                guard let target = confirmLocalDelete else { return }
                confirmLocalDelete = nil
                Task { await deleteLocalMoment(target) }
            }
            Button("取消", role: .cancel) { confirmLocalDelete = nil }
        } message: {
            Text("仅移除本机保留的这条已删除朋友圈记录，不会向微信发送请求。")
        }
    }

    private var unreadInteractionsBanner: some View {
        let latest = interactionsState.interactions.first(where: { interactionsState.unreadIds.contains($0.id) }) ?? interactionsState.interactions.first
        return Button {
            showingInteractions = true
        } label: {
            HStack(spacing: 10) {
                if let latest {
                    Avatar(
                        chat: .init(id: latest.fromUsername, title: latest.fromNickname, symbol: "person.fill", tint: 0, group: false),
                        size: 28,
                        store: workspace.messageInboxForDisplay,
                        workspace: workspace
                    )
                    .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                } else {
                    Image(systemName: "bell.badge.fill")
                        .foregroundStyle(.white)
                }
                Text("\(interactionsState.unreadIds.count) 条新消息")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.white)
                Image(systemName: "chevron.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.65))
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 7)
            .background(MomentsWeChatTheme.unreadBadgeBg, in: RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private var pendingBanner: some View {
        VStack(alignment: .leading, spacing: 6) {
            if reconcilingPending {
                HStack(spacing: 8) {
                    ProgressView()
                    Text("正在向微信自动核对状态…")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            ForEach(pending) { record in
                VStack(alignment: .leading, spacing: 6) {
                    Text(record.kind == "publish"
                         ? "请在官方微信核对本次发布或上传的结果，确认后再解除锁定。不会自动重发。"
                         : "动态 \(record.post) 的一次操作尚待向微信核对，不会自动重发。")
                        .font(.caption)
                        .foregroundStyle(.orange)
                    HStack(spacing: 14) {
                        if record.kind != "publish" || record.expectedPostId != nil {
                            Button("立即向微信核对状态") {
                                Task { await reconcilePendingSubmissions(showNotice: true) }
                            }
                            .font(.caption)
                            .disabled(busy || reconcilingPending || !connected)
                        }
                        Button("仅解除锁定…") { clearPending = record }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .disabled(busy || reconcilingPending)
                    }
                }
                .padding(10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(MomentsWeChatTheme.commentCardBg, in: RoundedRectangle(cornerRadius: 8))
            }
        }
    }

    private var timelineCollapseToggleBar: some View {
        HStack(spacing: 8) {
            Image(systemName: "line.3.horizontal.decrease.circle")
                .font(.caption)
                .foregroundStyle(.secondary)
            Text(AppLanguage.text("折叠微商/刷屏动态"))
                .font(.caption)
                .foregroundStyle(.secondary)
            Spacer()
            Toggle(
                AppLanguage.text("折叠微商/刷屏动态"),
                isOn: Binding(
                    get: { feedStore.collapseMarketingMoments },
                    set: { feedStore.collapseMarketingMoments = $0 }
                )
            )
            .labelsHidden()
            .controlSize(.mini)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(MomentsWeChatTheme.commentCardBg.opacity(0.6))
    }

    @ViewBuilder
    private func collapsedGroupCard(foldID: String, authorTitle: String, count: Int, expanded: Bool) -> some View {
        Button {
            withAnimation(.easeInOut(duration: 0.2)) {
                if expanded {
                    expandedFoldIDs.remove(foldID)
                } else {
                    expandedFoldIDs.insert(foldID)
                }
            }
        } label: {
            HStack(spacing: 8) {
                Image(systemName: expanded ? "chevron.down.circle.fill" : "rectangle.stack.fill")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Text(
                    expanded
                        ? AppLanguage.text("已展开 \(count) 条来自「\(authorTitle)」的动态 · 点击收起")
                        : AppLanguage.text("已折叠 \(count) 条来自「\(authorTitle)」的动态 · 点击查看")
                )
                .font(.footnote)
                .foregroundStyle(.secondary)
                .lineLimit(2)
                .multilineTextAlignment(.leading)
                Spacer()
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(MomentsWeChatTheme.commentCardBg, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder private func postRow(_ post: MomentPost) -> some View {
        let isRemoteDeleted = post.remoteDeleted == true
        let canInteract = !busy && connected && ledgerAvailable && !isRemoteDeleted && post.deleteAccepted != true && !pending.contains { $0.post == post.id }
        let authorTitle = displayName(for: post.publisher, fallback: post.title)
        let isLongText = post.content.count > 140 || post.content.components(separatedBy: "\n").count > 6
        let textExpanded = expandedTextIDs.contains(post.id)

        HStack(alignment: .top, spacing: 11) {
            NavigationLink {
                UserMomentsPanel(
                    workspace: workspace,
                    username: post.publisher,
                    displayTitle: post.publisher == workspace.account ? AppLanguage.text("我的朋友圈") : authorTitle
                )
            } label: {
                Avatar(
                    chat: .init(id: post.publisher, title: post.title, symbol: "person.fill", tint: 0, group: false),
                    size: 42,
                    store: workspace.messageInboxForDisplay,
                    workspace: workspace
                )
                .clipShape(RoundedRectangle(cornerRadius: 5, style: .continuous))
            }
            .buttonStyle(.plain)

            VStack(alignment: .leading, spacing: 8) {
                HStack(alignment: .center, spacing: 8) {
                    NavigationLink {
                        UserMomentsPanel(
                            workspace: workspace,
                            username: post.publisher,
                            displayTitle: post.publisher == workspace.account ? AppLanguage.text("我的朋友圈") : authorTitle
                        )
                    } label: {
                        Text(verbatim: authorTitle)
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                    }
                    .buttonStyle(.plain)
                    Spacer()
                    if post.publisher.caseInsensitiveCompare(workspace.account) == .orderedSame,
                       feedStore.isStickyFeed(post.id) {
                        MomentsStickyBadge()
                    }
                }

                if isRemoteDeleted {
                    Label("该朋友圈已被删除，已保留原内容", systemImage: "exclamationmark.triangle.fill")
                        .font(.caption)
                        .foregroundStyle(.orange)
                }

                if !post.content.isEmpty {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(verbatim: WeChatEmojiDisplay.bundled.render(post.content))
                            .font(.system(size: 15.5))
                            .lineSpacing(2)
                            .lineLimit(isLongText && !textExpanded ? 6 : nil)
                            .textSelection(.enabled)
                        if isLongText {
                            Button(textExpanded ? AppLanguage.text("收起") : AppLanguage.text("全文")) {
                                if textExpanded {
                                    expandedTextIDs.remove(post.id)
                                } else {
                                    expandedTextIDs.insert(post.id)
                                }
                            }
                            .font(.system(size: 14.5))
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .buttonStyle(.plain)
                        }
                    }
                }

                if let share = post.share, share.kind != "channels" {
                    MomentShareCardView(
                        workspace: workspace,
                        post: post,
                        share: share,
                        connected: connected,
                        onOpenLink: { showArticle(post, share: share) },
                        onInspectMusic: { inspectingMusicTarget = InspectingMusicTarget(card: $0, momentPostID: post.id) }
                    )
                } else if post.mediaCount > 0 {
                    MomentsMediaGridView(
                        workspace: workspace,
                        post: post,
                        isExpanded: expandedMedia.contains(post.id),
                        onToggleExpand: {
                            if expandedMedia.contains(post.id) { expandedMedia.remove(post.id) }
                            else { expandedMedia.insert(post.id) }
                        },
                        onOpen: { media, initial in
                            openGallery(post, media: media, initial: initial)
                        }
                    )
                    if let share = post.share {
                        Text(verbatim: share.sourceLabel)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }

                if let loc = post.location, !loc.displayLabel.isEmpty {
                    Text(verbatim: loc.displayLabel)
                        .font(.system(size: 12.5))
                        .foregroundStyle(MomentsWeChatTheme.linkBlue)
                }

                HStack(spacing: 12) {
                    if post.createdAt > 0 {
                        Text(verbatim: MomentsFeedStore.relativeTimestamp(post.createdAt))
                            .font(.system(size: 12.5))
                            .foregroundStyle(.secondary)
                    }
                    if isRemoteDeleted {
                        Button(AppLanguage.text("删除")) { confirmLocalDelete = post }
                            .font(.system(size: 12.5))
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .buttonStyle(.plain)
                            .disabled(busy || !connected)
                    } else if post.publisher == workspace.account {
                        Button(AppLanguage.text("删除")) { propose(post, kind: "delete_post") }
                            .font(.system(size: 12.5))
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .buttonStyle(.plain)
                            .disabled(busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id })
                        ownPostMoreMenu(post)
                    }
                    Spacer()
                    MomentsWeChatOperateBar(
                        liked: post.liked,
                        disabled: !canInteract,
                        isExpanded: activeOperatePostID == post.id,
                        onToggleExpanded: {
                            activeOperatePostID = activeOperatePostID == post.id ? nil : post.id
                        },
                        onToggleLike: {
                            propose(post, kind: post.liked == true ? "unlike" : "like")
                        },
                        onComment: {
                            propose(post, kind: "comment")
                        }
                    )
                }
                .padding(.top, 2)

                if !post.likes.isEmpty || !post.comments.isEmpty {
                    let likesDisplay = post.likes.map { displayName(for: $0.username, fallback: $0.title) }.joined(separator: "，")
                    MomentsWeChatLikeCommentBox(
                        workspace: workspace,
                        post: post,
                        likesDisplay: likesDisplay,
                        canInteract: canInteract,
                        displayNameFor: displayName(for:fallback:),
                        onTapComment: { comment in
                            guard canInteract, comment.canReply else { return }
                            let canDelete = (comment.username == workspace.account || post.publisher == workspace.account) && (comment.id ?? 0) != 0
                            if canDelete {
                                commentMenuTarget = (post, comment)
                                showingCommentMenu = true
                            } else {
                                propose(post, kind: "comment", replyTo: comment)
                            }
                        },
                        onDeleteComment: { comment in
                            propose(post, kind: "delete_comment", comment: comment)
                        },
                        onOpenImage: { commentIdx, img in
                            guard connected else { return }
                            commentImageViewer = .init(account: workspace.account, lease: workspace.lease, post: post, commentIndex: commentIdx, image: img)
                        }
                    )
                    .padding(.top, 2)
                }

                if let record = pending.first(where: { $0.post == post.id }) {
                    HStack(spacing: 6) {
                        Text("此动态有一次结果尚待核对的操作。已锁定，避免重复提交。")
                            .font(.caption2)
                            .foregroundStyle(.orange)
                        Text(record.createdAt, style: .time)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .contextMenu {
            postMenuContent(post)
        }
    }

    @ViewBuilder
    private func ownPostMoreMenu(_ post: MomentPost) -> some View {
        let locked = busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id }
        Menu {
            postMenuContent(post)
        } label: {
            Image(systemName: "ellipsis")
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(MomentsWeChatTheme.linkBlue)
                .padding(.horizontal, 4)
                .padding(.vertical, 2)
        }
        .disabled(locked)
        .accessibilityLabel(AppLanguage.text("更多操作"))
    }

    @ViewBuilder
    private func postMenuContent(_ post: MomentPost) -> some View {
        MomentPostActionsMenuContent(
            post: post,
            account: workspace.account,
            connected: connected,
            busy: busy,
            deleteLocked: busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id },
            isSticky: feedStore.isStickyFeed(post.id),
            onToggleSticky: {
                Task { await togglePostSticky(post) }
            },
            onSetPrivacy: { makePrivate in
                Task { await updatePostPrivacy(post, makePrivate: makePrivate) }
            },
            onCopyContent: {
                ChatClipboard.copy(post.content)
                notice = AppLanguage.text("已复制动态文案")
            },
            onDelete: {
                if post.remoteDeleted == true { confirmLocalDelete = post }
                else { propose(post, kind: "delete_post") }
            },
            onReport: {
                reportingPost = post
            }
        )
    }

    private func togglePostSticky(_ post: MomentPost) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        let nextSticky = !feedStore.isStickyFeed(post.id)
        switch await workspace.setMomentPostSticky(postId: post.id, sticky: nextSticky) {
        case .success:
            notice = nextSticky ? AppLanguage.text("已置顶该动态") : AppLanguage.text("已取消置顶")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func sendEmojiComment(for post: MomentPost, content: String, md5: String, desc: String) async -> String? {
        guard connected, !busy else { return AppLanguage.text("当前不可发送评论") }
        guard let objectId = UInt64(post.id), objectId != 0 else {
            return AppLanguage.text("动态 ID 无效")
        }
        busy = true
        defer { busy = false }
        switch await workspace.sendMomentsEmojiComment(
            objectId: objectId,
            publisher: post.publisher,
            ownDisplayName: ownDisplayName,
            content: content,
            emojiMd5: md5,
            emojiDesc: desc
        ) {
        case .success:
            notice = AppLanguage.text("表情评论已发送")
            await load("refresh", force: true, silent: true)
            return nil
        case .failure(let err):
            let msg = MobileFeatureError.friendly(err.message) ?? err.message
            notice = msg
            return msg
        }
    }

    private func updatePostPrivacy(_ post: MomentPost, makePrivate: Bool) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        switch await workspace.setMomentPostPrivacy(postId: post.id, makePrivate: makePrivate) {
        case .success:
            notice = makePrivate ? AppLanguage.text("已将该动态设为仅自己可见（私密）") : AppLanguage.text("已将该动态恢复公开可见")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func fetchOwnCover(force: Bool) async {
        guard connected, !workspace.account.isEmpty else { return }
        if !force && feedStore.ownCoverLoadedLease == workspace.lease { return }
        let owner = workspace.account
        let lease = workspace.lease
        guard let reply = try? await workspace.loadUserMoments(username: owner, maxId: 0, md5: "") else { return }
        guard owner == workspace.account, lease == workspace.lease else { return }
        feedStore.ownCoverLoadedLease = lease
        feedStore.updateCover(
            for: owner,
            url: reply.page.coverUrl,
            objectId: reply.page.coverObjectId,
            post: reply.page.coverPost
        )
    }

    private func uploadSelectedCover(_ item: PhotosPickerItem) async {
        guard connected, !uploadingCover else { return }
        uploadingCover = true
        notice = nil
        defer { uploadingCover = false }
        guard let raw = try? await item.loadTransferable(type: Data.self),
              let jpeg = resizeMomentCoverJPEG(from: raw),
              let previewImage = UIImage(data: jpeg) else {
            notice = AppLanguage.text("无法读取选中的图片，请重试。")
            return
        }
        switch await workspace.callMobileFeature("sns_extra_action", params: [
            "op": "update_cover",
            "cover_base64": jpeg.base64EncodedString(),
        ]) {
        case .success(let reply):
            feedStore.ownCoverLocalImage = previewImage
            feedStore.updateCover(
                for: workspace.account,
                url: reply.snsExtra?.coverUrl,
                objectId: reply.snsExtra?.coverObjectId,
                post: nil
            )
            notice = AppLanguage.text("相册封面已更换")
            await fetchOwnCover(force: true)
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
    private func displayName(for username: String, fallback: String) -> String {
        let name = fallback.isEmpty ? username : fallback
        return workspace.messageInboxForDisplay?.currentTitle(
            .init(id: username, title: name, symbol: "person.fill", tint: 0, group: false)
        ) ?? name
    }
    private func openGallery(_ post: MomentPost, media: MomentMedia, initial: MomentDownloaded?) {
        guard connected else { return }
        let visible = Array(post.media.prefix(MomentDisplayPolicy.visibleCount(total: post.media.count, expanded: expandedMedia.contains(post.id))))
        guard visible.contains(where: { $0.index == media.index }) else { return }
        mediaViewer = .init(account: workspace.account, lease: workspace.lease, post: post, media: visible, selected: media.index, initial: initial)
    }
    private func showArticle(_ post: MomentPost, share: MomentShare) {
        if let mp = share.asMiniProgramLaunch(accountUsername: workspace.account, accountDisplayName: workspace.accountDisplayName) {
            miniProgramToOpen = mp
            return
        }
        guard connected, let destination = share.openableURL else { return }
        let card = LinkCard(kind: .link, title: share.title.isEmpty ? share.fallbackTitle : share.title,
                            summary: share.subtitle, url: destination.absoluteString, source: share.sourceLabel, durationSeconds: nil)
        sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: post.id), source: .card(card), address: destination)
    }
    private func commentDisplayText(_ comment: MomentComment) -> String {
        let author = displayName(for: comment.username, fallback: comment.title)
        if let replyUser = comment.replyUsername, !replyUser.isEmpty {
            let target = displayName(for: replyUser, fallback: replyUser)
            return "\(author) 回复 \(target)：\(comment.content)"
        }
        return "\(author)：\(comment.content)"
    }
    private func propose(_ post: MomentPost, kind: String, comment: MomentComment? = nil, replyTo: MomentComment? = nil) {
        guard connected, !busy, ledgerAvailable, post.remoteDeleted != true, post.deleteAccepted != true,
              snapshot?.account == workspace.account,
              snapshot?.posts.contains(where: { $0.id == post.id && $0.version == post.version }) == true,
              kind != "delete_post" || post.publisher == workspace.account else { return }
        proposal = .init(account: workspace.account, lease: workspace.lease, post: post,
                         authorTitle: displayName(for: post.publisher, fallback: post.title),
                         kind: kind, comment: comment, replyTo: replyTo,
                         replyAuthorTitle: replyTo.map { displayName(for: $0.username, fallback: $0.title) })
    }
    private func reloadPending() {
        do { pending = try ledger.read().filter { $0.account == workspace.account }; ledgerAvailable = true }
        catch { ledgerAvailable = false }
    }
    private func retainingHistory(_ feed: MomentsSnapshot, removing: Set<String> = []) -> MomentsSnapshot {
        feedStore.retainingHistory(feed, removing: removing)
    }
    private func restoreArchive(preserveDisplay: Bool = false) async {
        guard let store = workspace.messageInboxForDisplay else { return }
        let account = workspace.account, request = workspace.lease
        do {
            let rows = try await store.retainedMoments()
            var posts: [MomentPost] = [], cursor: String?
            var legacyOwnDeletedIDs: [String] = []
            for row in rows {
                let record = try JSONDecoder().decode(MomentArchiveRecord.self, from: row.value)
                guard record.valid, record.account == account,
                      row.key == (record.post?.id ?? "cursor") else { throw NativeIssue.invalidReply }
                if var post = record.post {
                    if record.schema < 3 {
                        post.remoteDeleted = false
                    }
                    if post.publisher == account && (post.deleteAccepted == true || post.remoteDeleted == true) {
                        legacyOwnDeletedIDs.append(post.id)
                    } else {
                        posts.append(post)
                    }
                } else {
                    cursor = record.sealed
                }
            }
            posts.sort(by: MomentsFeedStore.isOrderedBefore)
            guard workspace.lease == request else { return }
            if !preserveDisplay || snapshot == nil {
                snapshot = .init(account: account, posts: posts, canLoadMore: false, limited: posts.count == 500)
            }
            if !legacyOwnDeletedIDs.isEmpty, let liveStore = workspace.inbox {
                try? await liveStore.deleteMoments(legacyOwnDeletedIDs)
            }
            guard connected else { return }
            let activeIDs = Set(posts.map(\.id))
            // Restore each native source only after authentication by the current
            // account's Keychain key. On failure keep display history, disable writes.
            var redecodedByID: [String: MomentPost] = [:]
            var needsArchiveUpgrade = false
            for row in rows where row.key != "cursor" && activeIDs.contains(row.key) {
                guard connected, workspace.lease == request else { return }
                let record = try JSONDecoder().decode(MomentArchiveRecord.self, from: row.value)
                if let redecoded = try await workspace.restoreMomentRecord(id: row.key, sealed: record.sealed) {
                    redecodedByID[redecoded.id] = redecoded
                }
                if let post = record.post, record.schema == 9 {
                    archivedVersions[post.id] = post.archiveVersion
                } else {
                    needsArchiveUpgrade = true
                }
            }
            if let cursor { _ = try await workspace.momentRecord(id: "cursor", restoring: cursor) }
            if !redecodedByID.isEmpty, workspace.lease == request {
                let basePosts = snapshot?.posts ?? posts
                let mergedPosts = basePosts.map { redecodedByID[$0.id] ?? $0 }
                let upgraded = MomentsSnapshot(
                    account: account,
                    posts: mergedPosts,
                    canLoadMore: snapshot?.canLoadMore ?? false,
                    limited: snapshot?.limited ?? (mergedPosts.count == 500)
                )
                snapshot = upgraded
                if needsArchiveUpgrade {
                    await persist(upgraded)
                }
            }
            feedStore.restoredLease = request
            archiveNotice = nil
        } catch {
            if error is CancellationError || Task.isCancelled { return }
            if workspace.lease == request { archiveNotice = "部分本机历史未能恢复；原记录保留，不会据此判定删除。" }
        }
    }
    @discardableResult
    private func persist(_ feed: MomentsSnapshot, requiredPostIDs: Set<String> = []) async -> Bool {
        guard let store = workspace.inbox, feed.account == workspace.account else { return false }
        let request = workspace.lease
        do {
            var changes: [(SQLiteInbox.LocalRecord, Int64)] = []
            var versions = archivedVersions
            var requiredFailed = false
            for post in feed.posts where versions[post.id] != post.archiveVersion {
                guard workspace.lease == request, connected else { return false }
                do {
                    guard let sealed = try await workspace.momentRecord(id: post.id) else {
                        if requiredPostIDs.contains(post.id) { requiredFailed = true }
                        continue
                    }
                    let record = MomentArchiveRecord(account: feed.account, post: post, sealed: sealed, schema: 9)
                    changes.append((try .init(key: post.id, record: record), Int64(post.createdAt)))
                    versions[post.id] = post.archiveVersion
                } catch {
                    if requiredPostIDs.contains(post.id) { requiredFailed = true }
                }
            }
            if let cursor = try? await workspace.momentRecord(id: "cursor"), workspace.lease == request {
                changes.append((try .init(key: "cursor", record: MomentArchiveRecord(account: feed.account, post: nil, sealed: cursor, schema: 3)), Int64.max))
            }
            if !changes.isEmpty {
                try await store.persistMoments(changes)
            }
            guard workspace.lease == request, feed.account == workspace.account else { return false }
            archivedVersions = versions
            archiveNotice = requiredFailed ? "部分新增内容未能全部保存，请检查存储空间；已有历史保留。" : nil
            return !requiredFailed
        } catch {
            if workspace.lease == request { archiveNotice = "本次新增内容未能全部保存，请检查存储空间；已有历史保留。" }
            return false
        }
    }
    private func load(_ mode: String, force: Bool = false, silent: Bool = false,
                      cursor: UInt64? = nil, manual: Bool = false) async {
        guard connected, !busy, !silentRefreshing, !Task.isCancelled else { return }
        let lease = workspace.lease
        if mode == "more" {
            guard let cursor, !reconcilingPending, let snapshot, snapshot.account == workspace.account,
                  snapshot.canLoadMore, !snapshot.limited, snapshot.posts.count < 500,
                  feedStore.paging.begin(cursor, lease: lease, manual: manual) else { return }
        }
        if silent {
            silentRefreshing = true
        } else {
            busy = true
        }
        defer {
            if silent { silentRefreshing = false } else { busy = false }
        }
        let owner = workspace.account
        do {
            let previousOwnIDs = Set((snapshot?.posts ?? []).filter { $0.publisher == owner }.map(\.id))
            let feed = try await workspace.loadMoments(mode: mode, force: force)
            guard owner == workspace.account, lease == workspace.lease else { return }
            guard connected else {
                if mode == "more" { feedStore.paging.failed(invalid: false) }
                return
            }
            let retained = retainingHistory(feed)
            feedStore.paging.update(lease: lease, more: mode == "more", next: feed.nextMaxId.flatMap { UInt64($0) },
                                    hasMore: feed.canLoadMore, count: retained.posts.count)
            snapshot = retained
            if !silent { notice = nil }
            if mode == "refresh" {
                feedStore.lastSilentRefreshAt = .now
                let maxFriendTime = retained.posts.filter { $0.publisher != owner }.map(\.createdAt).max() ?? 0
                let nowSec = UInt32(max(0, Date().timeIntervalSince1970))
                feedStore.markFeedRead(through: max(maxFriendTime, nowSec))
            }
            let currentIDs = Set(retained.posts.map(\.id))
            let vanishedOwnIDs = previousOwnIDs.subtracting(currentIDs)
            if !vanishedOwnIDs.isEmpty, let store = workspace.inbox {
                for id in vanishedOwnIDs { archivedVersions.removeValue(forKey: id) }
                try? await store.deleteMoments(Array(vanishedOwnIDs))
            }
            await persist(retained)
            workspace.reconcileMomentsFeedInteractions(retained.posts, notify: false)
            if mode == "refresh" {
                await syncInteractions()
                if force {
                    let freshIDs = Set(feed.posts.map(\.id))
                    let olderTargets = retained.posts.filter {
                        $0.remoteDeleted != true && $0.deleteAccepted != true && !freshIDs.contains($0.id)
                    }.prefix(15)
                    if !olderTargets.isEmpty {
                        await probeTargetsSilently(Array(olderTargets), owner: owner)
                    }
                }
            }
            if mode == "refresh", !pending.isEmpty {
                await reconcilePendingSubmissions(showNotice: false)
            }
        } catch {
            if error is CancellationError || Task.isCancelled { return }
            guard owner == workspace.account, lease == workspace.lease else { return }
            feedStore.paging.failed(invalid: (error as? MomentsReadFailure)?.reason == "invalid_page")
            if !silent, connected {
                notice = (error as? MomentsReadFailure)?.message ?? "读取失败，已有动态保留。请稍后刷新；若持续失败，请报告当时操作。"
            }
        }
    }
    private func probeTargetsSilently(_ targets: [MomentPost], owner: String) async {
        var latestFeed: MomentsSnapshot?
        let priorOwn = Set((snapshot?.posts ?? []).filter { $0.publisher == owner }.map(\.id))
        for item in targets {
            guard connected, owner == workspace.account, !Task.isCancelled else { break }
            if let probed = try? await workspace.probeMomentDetail(postId: item.id),
               let feed = probed.moments {
                latestFeed = feed
            }
        }
        guard connected, owner == workspace.account, let latestFeed else { return }
        let retained = retainingHistory(latestFeed)
        snapshot = retained
        let currentIDs = Set(retained.posts.map(\.id))
        let vanishedOwnIDs = priorOwn.subtracting(currentIDs)
        if !vanishedOwnIDs.isEmpty, let store = workspace.inbox {
            for id in vanishedOwnIDs { archivedVersions.removeValue(forKey: id) }
            try? await store.deleteMoments(Array(vanishedOwnIDs))
        }
        await persist(retained)
    }
    private func verifyArchivedMoments() async {
        guard !busy, connected, let currentPosts = snapshot?.posts else { return }
        let owner = workspace.account
        let targets = currentPosts.filter { $0.remoteDeleted != true && $0.deleteAccepted != true }.prefix(100)
        guard !targets.isEmpty else {
            notice = "当前没有需要核验的动态。"
            return
        }
        busy = true; defer { busy = false }
        var checked = 0
        var latestFeed: MomentsSnapshot?
        let priorDeleted = Set(currentPosts.filter { $0.remoteDeleted == true }.map(\.id))
        let priorOwn = Set(currentPosts.filter { $0.publisher == owner }.map(\.id))
        for item in targets {
            guard connected, owner == workspace.account, !Task.isCancelled else { break }
            checked += 1
            if let probed = try? await workspace.probeMomentDetail(postId: item.id),
               let feed = probed.moments {
                latestFeed = feed
            }
        }
        guard connected, owner == workspace.account else { return }
        if let latestFeed {
            let retained = retainingHistory(latestFeed)
            snapshot = retained
            let currentIDs = Set(retained.posts.map(\.id))
            let vanishedOwnIDs = priorOwn.subtracting(currentIDs)
            if !vanishedOwnIDs.isEmpty, let store = workspace.inbox {
                for id in vanishedOwnIDs { archivedVersions.removeValue(forKey: id) }
                try? await store.deleteMoments(Array(vanishedOwnIDs))
            }
            await persist(retained)
            let newlyDeleted = retained.posts.filter { $0.remoteDeleted == true && !priorDeleted.contains($0.id) }.count + vanishedOwnIDs.count
            notice = newlyDeleted > 0
                ? "已核验 \(checked) 条动态，发现并标记 \(newlyDeleted) 条已删除动态。"
                : "已核验 \(checked) 条动态，未发现新增已删除动态。"
        } else {
            notice = "已核验 \(checked) 条动态。"
        }
    }
    private func syncInteractions() async {
        guard connected else { return }
        await workspace.syncMomentsInteractionsInBackground(notify: false)
    }
    private func deleteLocalMoment(_ post: MomentPost) async {
        guard !busy, connected else { return }
        busy = true; defer { busy = false }
        let owner = workspace.account
        do {
            let feed = try await workspace.forgetMoment(id: post.id)
            guard connected, owner == workspace.account else { return }
            let retained = retainingHistory(feed, removing: [post.id])
            snapshot = retained
            archivedVersions.removeValue(forKey: post.id)
            if let store = workspace.inbox {
                try await store.deleteMoments([post.id])
            }
            notice = "已从本机删除该朋友圈记录。"
        } catch {
            if connected, owner == workspace.account {
                notice = "暂时无法从本机删除该记录，请重试。"
            }
        }
    }
    private func reconcilePendingSubmissions(showNotice: Bool = false) async {
        guard !reconcilingPending, connected, ledgerAvailable else { return }
        reloadPending()
        let records = pending
        guard !records.isEmpty else { return }
        let owner = workspace.account
        let currentLease = workspace.lease
        reconcilingPending = true
        defer { reconcilingPending = false }
        var resolvedMessages: [String] = []
        var latestFeed: MomentsSnapshot?
        var publishedPosts: [MomentPost] = []
        var deletedIDs: Set<String> = []
        for record in records {
            guard connected, workspace.account == owner, workspace.lease == currentLease, !Task.isCancelled else { break }
            switch await workspace.reconcilePendingMoment(record, ledger: ledger) {
            case .resolved(let message, let publishedPost, let deletedPostID, let updatedFeed):
                resolvedMessages.append(message)
                if let publishedPost { publishedPosts.append(publishedPost) }
                if let deletedPostID { deletedIDs.insert(deletedPostID) }
                if let updatedFeed { latestFeed = updatedFeed }
            case .stillUncertain:
                break
            }
        }
        guard workspace.account == owner, workspace.lease == currentLease else { return }
        if !deletedIDs.isEmpty || !publishedPosts.isEmpty || latestFeed != nil {
            var base = latestFeed.flatMap { $0.account == owner && $0.valid ? $0 : nil }
                ?? snapshot
                ?? MomentsSnapshot(account: owner, posts: [], canLoadMore: false, limited: false)
            for post in publishedPosts where post.valid && !deletedIDs.contains(post.id) {
                if !base.posts.contains(where: { $0.id == post.id }) {
                    base = MomentsSnapshot(
                        account: base.account,
                        posts: [post] + base.posts,
                        canLoadMore: base.canLoadMore,
                        limited: base.limited
                    )
                }
            }
            let retained = retainingHistory(base, removing: deletedIDs)
            snapshot = retained
            for id in deletedIDs { archivedVersions.removeValue(forKey: id) }
            await persist(retained)
        }
        reloadPending()
        if let lastMessage = resolvedMessages.last, (showNotice || !resolvedMessages.isEmpty) {
            notice = lastMessage
        } else if showNotice && !pending.isEmpty {
            notice = "暂未能确认操作状态，请稍后再试或保持联网。"
        }
    }

    private func submit(_ item: MomentProposal, content: String) async {
        guard !busy, connected, ledgerAvailable, snapshot?.account == workspace.account,
              item.account == workspace.account, item.lease == workspace.lease else { return }
        busy = true; defer { busy = false }
        let account = workspace.account
        let record = MomentsPending(
            id: UUID(),
            account: account,
            post: item.post.id,
            kind: item.kind,
            createdAt: .now,
            contentDigest: item.kind == "comment" ? MomentsPending.contentDigest(for: content) : nil,
            commentId: item.kind == "delete_comment" ? item.comment?.id : nil
        )
        do { try ledger.reserve(record); reloadPending() }
        catch { ledgerAvailable = false; notice = "无法保存操作记录，未提交。"; return }
        do {
            let reply = try await workspace.submitMoment(
                post: item.post,
                kind: item.kind,
                content: content,
                comment: item.comment?.id,
                replyCommentId: item.replyTo?.id,
                replyCommentId2: item.replyTo?.id2,
                replyUsername: item.replyTo?.username,
                operation: record.id
            )
            guard let outcome = reply.momentsOutcome else { throw NativeIssue.invalidReply }
            if outcome.canFinishSubmission(kind: item.kind, archivePersisted: true) {
                try ledger.finish(record.id, account: account)
            }
            if account == workspace.account {
                reloadPending()
                if item.kind == "delete_post" && outcome.status == "accepted" {
                    let removedSet: Set<String> = [item.post.id]
                    let updated = reply.moments.flatMap { $0.account == account && $0.valid ? retainingHistory($0, removing: removedSet) : nil }
                        ?? snapshot.map { .init(account: account, posts: $0.posts.filter { $0.id != item.post.id }, canLoadMore: $0.canLoadMore, limited: $0.limited) }
                    if let updated { snapshot = updated }
                    archivedVersions.removeValue(forKey: item.post.id)
                    if let store = workspace.inbox {
                        try? await store.deleteMoments([item.post.id])
                    }
                    if let updated {
                        _ = await persist(updated)
                    }
                    guard account == workspace.account, item.lease == workspace.lease else { return }
                    notice = "动态已删除。"
                    return
                }
                if let feed = reply.moments, feed.account == account, feed.valid {
                    let removing: Set<String> = outcome.reason == "own_post_deleted" ? [item.post.id] : []
                    let retained = retainingHistory(feed, removing: removing)
                    snapshot = retained
                    if outcome.reason == "own_post_deleted", let store = workspace.inbox {
                        archivedVersions.removeValue(forKey: item.post.id)
                        try? await store.deleteMoments([item.post.id])
                    }
                    _ = await persist(retained)
                }
                guard account == workspace.account, item.lease == workspace.lease else { return }
                switch outcome.status {
                case "accepted":
                    notice = "微信已返回成功；已更新当前动态。"
                case "accepted_sync_pending", "needs_review":
                    await reconcilePendingSubmissions(showNotice: true)
                case "not_submitted":
                    switch outcome.reason {
                    case "service_rejected":
                        notice = AppLanguage.text("微信拒绝读取该动态，操作未提交。")
                    case "post_deleted":
                        notice = "该朋友圈已被删除，已保留原内容并禁止操作。"
                    case "own_post_deleted":
                        notice = "该本人动态已被删除，已从本机移除。"
                    default:
                        notice = "未提交：\(outcome.reason)。请刷新后检查目标。"
                    }
                case "rejected": notice = "服务端拒绝本次操作；请刷新后检查，不会自动重发。"
                default:
                    await reconcilePendingSubmissions(showNotice: true)
                }
            }
        } catch {
            if account == workspace.account {
                await reconcilePendingSubmissions(showNotice: true)
                if pending.contains(where: { $0.id == record.id }) {
                    notice = "连接或结果读取失败，暂未能向微信核对；已锁定该动态，不会自动重发。"
                }
            }
        }
    }
}

private struct MomentProposal: Identifiable {
    let id = UUID()
    let account: String
    let lease: UUID
    let post: MomentPost
    let authorTitle: String
    let kind: String
    let comment: MomentComment?
    let replyTo: MomentComment?
    let replyAuthorTitle: String?
    var title: String {
        switch kind {
        case "like": "点赞"
        case "unlike": "取消点赞"
        case "delete_comment": "删除评论"
        case "delete_post": "删除本人动态"
        default: replyTo == nil ? "发表评论" : "回复评论"
        }
    }
    var destructive: Bool { kind == "delete_post" || kind == "delete_comment" }
}
private struct MomentsStickyBadge: View {
    var body: some View {
        Label(AppLanguage.text("置顶"), systemImage: "pin.fill")
            .font(.caption2.weight(.semibold))
            .foregroundStyle(.white)
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(Color.green, in: Capsule())
    }
}

@MainActor
private struct MomentCommentEmojiAttachmentView: View {
    let workspace: NativeWorkspace
    let post: MomentPost
    let commentIndex: UInt32
    let emoji: MomentCommentEmoji

    @State private var cachedFrames: StickerFrames?

    private var badgeLabel: String {
        let trimmed = emoji.desc.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "[\(AppLanguage.text("表情"))]" : "[\(trimmed)]"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            if let cachedFrames {
                AnimatedSticker(frames: cachedFrames)
                    .frame(width: 68, height: 68)
                    .background(.teal.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
            } else if emoji.available {
                MomentCommentEmojiTile(
                    workspace: workspace,
                    post: post,
                    commentIndex: commentIndex,
                    emoji: emoji
                )
            } else {
                HStack(spacing: 4) {
                    Image(systemName: "face.smiling")
                        .font(.caption)
                        .foregroundStyle(.teal)
                    Text(verbatim: badgeLabel)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 5)
                .background(.teal.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
            }
            if !emoji.desc.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && (cachedFrames != nil || emoji.available) {
                Text(verbatim: badgeLabel)
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
        }
        .task(id: emoji.md5) {
            guard !emoji.md5.isEmpty else { return }
            if let hit = InlineStickerFramesCache.shared.get(digest: emoji.md5, maxEdge: 160) {
                cachedFrames = hit
                return
            }
            if let bytes = StickerTileLoader.shared.cachedBytes(id: emoji.md5),
               let decoded = try? await StickerFrames.presentation(bytes, maxDisplayEdge: 160),
               !Task.isCancelled {
                InlineStickerFramesCache.shared.put(decoded, digest: emoji.md5, maxEdge: 160)
                cachedFrames = decoded
            }
        }
    }
}

@MainActor
struct MomentsCommentEmojiPicker: View {
    struct BuiltInEmoji: Identifiable {
        let id: String
        let emoji: String
        let label: String
    }

    struct StickerCandidate: Identifiable, Hashable {
        let md5: String
        let packId: String?
        let caption: String
        var id: String { md5 }
    }

    static let builtInEmojis: [BuiltInEmoji] = [
        .init(id: "[微笑]", emoji: "🙂", label: "微笑"),
        .init(id: "[撇嘴]", emoji: "😬", label: "撇嘴"),
        .init(id: "[色]", emoji: "😍", label: "色"),
        .init(id: "[得意]", emoji: "😎", label: "得意"),
        .init(id: "[流泪]", emoji: "😢", label: "流泪"),
        .init(id: "[害羞]", emoji: "😊", label: "害羞"),
        .init(id: "[闭嘴]", emoji: "🤐", label: "闭嘴"),
        .init(id: "[睡]", emoji: "😴", label: "睡"),
        .init(id: "[大哭]", emoji: "😭", label: "大哭"),
        .init(id: "[尴尬]", emoji: "😅", label: "尴尬"),
        .init(id: "[发怒]", emoji: "😡", label: "发怒"),
        .init(id: "[调皮]", emoji: "😛", label: "调皮"),
        .init(id: "[呲牙]", emoji: "😁", label: "呲牙"),
        .init(id: "[惊讶]", emoji: "😮", label: "惊讶"),
        .init(id: "[难过]", emoji: "🙁", label: "难过"),
        .init(id: "[囧]", emoji: "😳", label: "囧"),
        .init(id: "[抓狂]", emoji: "😱", label: "抓狂"),
        .init(id: "[偷笑]", emoji: "🤭", label: "偷笑"),
        .init(id: "[愉快]", emoji: "😃", label: "愉快"),
        .init(id: "[白眼]", emoji: "🙄", label: "白眼"),
        .init(id: "[破涕为笑]", emoji: "😂", label: "破涕为笑"),
        .init(id: "[握手]", emoji: "🤝", label: "握手"),
        .init(id: "[抱拳]", emoji: "🙏", label: "抱拳"),
        .init(id: "[玫瑰]", emoji: "🌹", label: "玫瑰"),
        .init(id: "[爱心]", emoji: "❤️", label: "爱心"),
        .init(id: "[赞]", emoji: "👍", label: "赞"),
        .init(id: "[弱]", emoji: "👎", label: "弱"),
        .init(id: "[胜利]", emoji: "✌️", label: "胜利"),
        .init(id: "[OK]", emoji: "👌", label: "OK"),
        .init(id: "[加油]", emoji: "💪", label: "加油"),
    ]

    let workspace: NativeWorkspace
    var isSending: Bool = false
    let onSelectBuiltInEmoji: (String) -> Void
    let onSelectSticker: (_ md5: String, _ desc: String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var stickers: [StickerCandidate] = []
    @State private var loading = false

    var body: some View {
        NavigationStack {
            List {
                Section(AppLanguage.text("微信常用表情（点击直接追加发送）")) {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 8), count: 5), spacing: 10) {
                        ForEach(Self.builtInEmojis) { item in
                            Button {
                                onSelectBuiltInEmoji(item.emoji)
                                dismiss()
                            } label: {
                                VStack(spacing: 3) {
                                    Text(item.emoji)
                                        .font(.title2)
                                    Text(item.label)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 6)
                                .background(MomentsWeChatTheme.commentCardBg, in: RoundedRectangle(cornerRadius: 8))
                            }
                            .buttonStyle(.plain)
                            .disabled(isSending)
                        }
                    }
                    .padding(.vertical, 4)
                }

                Section(AppLanguage.text("收藏与已缓存表情包（点击发送表情评论）")) {
                    if loading && stickers.isEmpty {
                        HStack {
                            Spacer()
                            ProgressView(AppLanguage.text("正在加载表情包…"))
                            Spacer()
                        }
                    } else if stickers.isEmpty {
                        Text(AppLanguage.text("暂无已缓存的表情包，可在聊天表情库收藏或添加表情包后使用。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 4), spacing: 10) {
                            ForEach(stickers) { item in
                                Button {
                                    onSelectSticker(item.md5, item.caption)
                                    dismiss()
                                } label: {
                                    StickerGridTile(
                                        workspace: workspace,
                                        id: item.md5,
                                        pack: item.packId,
                                        restoreAdded: false
                                    )
                                }
                                .buttonStyle(.plain)
                                .disabled(isSending)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle(AppLanguage.text("选择表情"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                await loadStickers()
            }
        }
    }

    private func loadStickers() async {
        var seen = Set<String>()
        var collected: [StickerCandidate] = []
        if let saved = workspace.refreshedStickerLibrary?.saved {
            for md5 in saved where seen.insert(md5).inserted {
                collected.append(.init(md5: md5, packId: nil, caption: AppLanguage.text("表情")))
            }
        }
        if !collected.isEmpty {
            stickers = collected
        }
        guard workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        if let savedResult = try? await workspace.stickerLibrary(["tab": "saved"]),
           let saved = savedResult.saved {
            for md5 in saved where seen.insert(md5).inserted {
                collected.append(.init(md5: md5, packId: nil, caption: AppLanguage.text("表情")))
            }
        }
        if let addedResult = try? await workspace.stickerLibrary(["tab": "added"]),
           let packs = addedResult.packs {
            for pack in packs.prefix(6) {
                if let detail = try? await workspace.stickerLibrary(["pack": pack.id]),
                   let entries = detail.entries {
                    for entry in entries.prefix(16) where seen.insert(entry.id).inserted {
                        let caption = (entry.caption?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 } ?? pack.displayTitle
                        collected.append(.init(md5: entry.id, packId: pack.id, caption: caption))
                    }
                }
            }
        }
        if !Task.isCancelled {
            stickers = collected
        }
    }
}

private struct MomentsActionSheet: View {
    let workspace: NativeWorkspace
    let proposal: MomentProposal
    let submit: (String) -> Void
    var onSendEmojiComment: ((_ content: String, _ md5: String, _ desc: String) async -> String?)? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var confirm = false
    @State private var showingEmojiPicker = false
    @State private var sendingEmoji = false
    @State private var emojiError: String?
    var body: some View {
        NavigationStack {
            Form {
                Section("目标动态") { Text(verbatim: proposal.authorTitle).font(.headline); Text(verbatim: proposal.post.content).lineLimit(5) }
                if proposal.kind == "comment" {
                    if let replyTitle = proposal.replyAuthorTitle, let replyTo = proposal.replyTo {
                        Section("回复 \(replyTitle)") {
                            Text(verbatim: replyTo.content)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .lineLimit(3)
                        }
                    }
                    Section(proposal.replyTo == nil ? "普通评论" : "回复内容") {
                        HStack(alignment: .bottom, spacing: 8) {
                            TextEditor(text: $text).frame(minHeight: 120)
                            Button {
                                showingEmojiPicker = true
                            } label: {
                                Image(systemName: "face.smiling")
                                    .font(.title2)
                                    .foregroundStyle(MomentsWeChatTheme.linkBlue)
                                    .padding(6)
                            }
                            .buttonStyle(.borderless)
                            .disabled(sendingEmoji)
                            .accessibilityLabel(AppLanguage.text("笑脸/表情"))
                        }
                        if sendingEmoji {
                            HStack(spacing: 8) {
                                ProgressView().controlSize(.small)
                                Text(AppLanguage.text("正在发送表情评论…")).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        if let emojiError {
                            Text(verbatim: emojiError).font(.caption).foregroundStyle(.red)
                        }
                        Text("\(text.utf8.count)/2000 字节").font(.caption).foregroundStyle(.secondary)
                    }
                }
                if let comment = proposal.comment { Section("确认删除这条评论") { Text(verbatim: comment.content) } }
                Button("确认\(proposal.title)…", role: proposal.destructive ? .destructive : nil) { confirm = true }
                    .disabled(sendingEmoji || (proposal.kind == "comment" && (text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || text.utf8.count > 2000)))
            }
            .navigationTitle(proposal.title)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } } }
            .sheet(isPresented: $showingEmojiPicker) {
                MomentsCommentEmojiPicker(
                    workspace: workspace,
                    isSending: sendingEmoji,
                    onSelectBuiltInEmoji: { emoji in
                        let combined = text + emoji
                        text = combined
                        guard combined.utf8.count <= 2000 else {
                            emojiError = AppLanguage.text("评论内容超出长度限制")
                            return
                        }
                        submit(combined)
                    },
                    onSelectSticker: { md5, desc in
                        guard let onSendEmojiComment else { return }
                        sendingEmoji = true
                        emojiError = nil
                        Task {
                            let err = await onSendEmojiComment(text, md5, desc)
                            sendingEmoji = false
                            if let err {
                                emojiError = err
                            } else {
                                dismiss()
                            }
                        }
                    }
                )
            }
            .confirmationDialog("只提交一次\(proposal.title)？", isPresented: $confirm, titleVisibility: .visible) {
                Button("提交一次", role: proposal.destructive ? .destructive : nil) { submit(text) }
                Button("取消", role: .cancel) {}
            } message: { Text(proposal.kind == "delete_post" ? "删除这条本人动态？服务端接受后将从本机列表中移除；结果不明时不会重发。" : "确认提交此次操作？结果不明时不会重发。") }
        }
    }
}

@MainActor
struct UserMomentsPanel: View {
    let workspace: NativeWorkspace
    let username: String
    let displayTitle: String
    @Environment(\.scenePhase) private var scene
    @Environment(\.openURL) private var openURL
    @State private var posts: [MomentPost] = []
    @State private var paging = MomentsPaging()
    @State private var md5 = ""
    @State private var retTips: String?
    @State private var busy = false
    @State private var silentRefreshing = false
    @State private var loadedUsername = ""
    @State private var loadedAccount = ""
    @State private var notice: String?
    @State private var proposal: MomentProposal?
    @State private var pending: [MomentsPending] = []
    @State private var ledgerAvailable = true
    @State private var mediaViewer: MomentGallery?
    @State private var commentImageViewer: MomentCommentImageTarget?
    @State private var expandedMedia: Set<String> = []
    @State private var sharedLink: ChatWebLink?
    @State private var miniProgramToOpen: MiniProgramLaunchInfo?
    @State private var inspectingMusicTarget: InspectingMusicTarget?
    @State private var reportingPost: MomentPost?
    @State private var confirmLocalDelete: MomentPost?
    @State private var commentMenuTarget: (post: MomentPost, comment: MomentComment)?
    @State private var showingCommentMenu = false
    @State private var activeOperatePostID: String?
    @State private var showingCoverActions = false
    @State private var showingCoverPicker = false
    @State private var showingCoverViewer = false
    @State private var coverPickerItem: PhotosPickerItem?
    @State private var uploadingCover = false
    @State private var showingComposer = false
    @State private var selectedDetailPostID: String?
    private let ledger = MomentsSubmissionLedger.device

    private var connected: Bool { workspace.phase == .connected && workspace.appInForeground && scene == .active }
    private var isOwnAlbum: Bool { !workspace.account.isEmpty && username.caseInsensitiveCompare(workspace.account) == .orderedSame }
    private var userContact: ContactProfile? { workspace.messageInboxForDisplay?.snapshot.directory?.contacts[username] }
    private var effectiveCoverURL: String? { workspace.momentsFeed.coverURLByUser[username] }
    private var effectiveCoverPost: MomentPost? { workspace.momentsFeed.coverPostByUser[username] }
    private var effectiveLocalCover: UIImage? { isOwnAlbum ? workspace.momentsFeed.ownCoverLocalImage : nil }
    private var displayedPosts: [MomentPost] {
        guard isOwnAlbum else { return posts }
        let sticky = workspace.momentsFeed.stickyFeedIds
        guard !sticky.isEmpty else { return posts }
        let top = posts.filter { sticky.contains($0.id) }
        let rest = posts.filter { !sticky.contains($0.id) }
        return top + rest
    }

    var body: some View {
        ScrollView {
            LazyVStack(spacing: 0) {
                MomentsCoverHeaderView(
                    workspace: workspace,
                    username: username,
                    displayName: displayTitle,
                    signature: userContact?.signature,
                    coverURL: effectiveCoverURL,
                    coverPost: effectiveCoverPost,
                    localImage: effectiveLocalCover,
                    isOwn: isOwnAlbum,
                    uploadingCover: uploadingCover,
                    onTapCover: {
                        activeOperatePostID = nil
                        if isOwnAlbum {
                            showingCoverActions = true
                        } else if effectiveCoverURL != nil || effectiveCoverPost != nil {
                            showingCoverViewer = true
                        }
                    }
                )

                if isOwnAlbum {
                    ownTodayQuickPostRow
                        .padding(.horizontal, 14)
                        .padding(.top, 8)
                        .padding(.bottom, 14)
                }

                if let notice {
                    Text(verbatim: notice)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .textSelection(.enabled)
                        .padding(.horizontal, 14)
                        .padding(.bottom, 8)
                }

                if !displayedPosts.isEmpty {
                    let currentYear = Calendar.current.component(.year, from: .now)
                    ForEach(Array(displayedPosts.enumerated()), id: \.element.id) { index, post in
                        let previous = index > 0 ? displayedPosts[index - 1] : nil
                        let year = albumYear(for: post.createdAt)
                        let prevYear = previous.map { albumYear(for: $0.createdAt) }
                        if year > 0 && year != currentYear && prevYear != year {
                            HStack {
                                Text("\(year)年")
                                    .font(.system(size: 24, weight: .bold))
                                    .foregroundStyle(.primary)
                                Spacer()
                            }
                            .padding(.horizontal, 14)
                            .padding(.top, index == 0 ? 4 : 18)
                            .padding(.bottom, 10)
                        }

                        let showDayLabel = !isSameAlbumDay(post.createdAt, previous?.createdAt)
                        albumPostRow(post, showDate: showDayLabel)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                    }

                    VStack(spacing: 8) {
                        if let retTips, !retTips.isEmpty {
                            Text("—— \(retTips) ——")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else if posts.count >= 500 {
                            Text("已达本机显示上限，保留已读动态；可刷新重新读取。")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else if paging.lease != workspace.lease {
                            Text("请刷新后继续查看动态。")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else if paging.cursor != nil || paging.stopped {
                            if connected {
                                MomentsPageFooter(paging: paging, enabled: !busy && !silentRefreshing) { cursor, manual in
                                    await loadPage(more: true, cursor: cursor, manual: manual)
                                }
                            }
                        } else {
                            Text("—— 已显示当前可读取的全部动态 ——")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 22)
                } else if !busy {
                    if let retTips, !retTips.isEmpty {
                        Text("—— \(retTips) ——")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .padding(.vertical, 36)
                    } else {
                        ContentUnavailableView(
                            "暂无朋友圈动态",
                            systemImage: "photo.on.rectangle.angled",
                            description: Text("对方可能未公开动态或暂未发布内容，可下拉刷新。")
                        )
                        .padding(.vertical, 36)
                    }
                }

                if busy {
                    ProgressView("正在读取…")
                        .padding(.vertical, 16)
                }
            }
        }
        .background(Color(UIColor.systemBackground))
        .navigationTitle(displayTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if isOwnAlbum {
                    Menu {
                        Button {
                            showingCoverPicker = true
                        } label: {
                            Label(AppLanguage.text("更换相册封面"), systemImage: "photo")
                        }
                        .disabled(!connected || uploadingCover)
                        Button {
                            showingComposer = true
                        } label: {
                            Label(AppLanguage.text("发表朋友圈"), systemImage: "camera")
                        }
                        .disabled(!connected)
                        Button {
                            Task { await verifyUserPosts(silent: false) }
                        } label: {
                            Label(AppLanguage.text("核验动态状态"), systemImage: "checkmark.arrow.trianglehead.counterclockwise")
                        }
                        .disabled(busy || !connected || posts.isEmpty)
                        Button {
                            Task { await loadPage(more: false) }
                        } label: {
                            Label(AppLanguage.text("刷新"), systemImage: "arrow.clockwise")
                        }
                        .disabled(busy || !connected)
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                } else {
                    Button { Task { await verifyUserPosts(silent: false) } } label: { Image(systemName: "checkmark.arrow.trianglehead.counterclockwise") }
                        .disabled(busy || !connected || posts.isEmpty)
                        .accessibilityLabel("核验动态状态")
                    Button { Task { await loadPage(more: false) } } label: { Image(systemName: "arrow.clockwise") }
                        .disabled(busy || !connected)
                        .accessibilityLabel("刷新")
                }
            }
        }
        .navigationDestination(item: $selectedDetailPostID) { postId in
            MomentDetailView(workspace: workspace, postId: postId)
        }
        .refreshable {
            let task = Task { @MainActor in
                await loadPage(more: false)
            }
            await task.value
        }
        .task(id: "\(workspace.lease)-\(username)") {
            reloadPending()
            if loadedUsername != username || loadedAccount != workspace.account || posts.isEmpty {
                posts = []
                paging = MomentsPaging()
                md5 = ""
                retTips = nil
                loadedUsername = username
                loadedAccount = workspace.account
                await loadPage(more: false)
            } else if connected {
                await loadPage(more: false, silent: true)
            }
        }
        .confirmationDialog(AppLanguage.text("相册封面"), isPresented: $showingCoverActions, titleVisibility: .visible) {
            if isOwnAlbum {
                Button(AppLanguage.text("从手机相册选择")) {
                    showingCoverPicker = true
                }
                .disabled(!connected || uploadingCover)
            }
            if effectiveLocalCover != nil || effectiveCoverURL != nil || effectiveCoverPost != nil {
                Button(AppLanguage.text("查看封面大图")) {
                    showingCoverViewer = true
                }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        }
        .photosPicker(isPresented: $showingCoverPicker, selection: $coverPickerItem, matching: .images)
        .onChange(of: coverPickerItem) { _, item in
            guard let item else { return }
            coverPickerItem = nil
            Task { await uploadAlbumCover(item) }
        }
        .fullScreenCover(isPresented: $showingCoverViewer) {
            MomentsCoverViewerSheet(
                workspace: workspace,
                coverURL: effectiveCoverURL,
                coverPost: effectiveCoverPost,
                localImage: effectiveLocalCover,
                isOwn: isOwnAlbum,
                onChangeCover: {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                        showingCoverPicker = true
                    }
                }
            )
        }
        .sheet(isPresented: $showingComposer) {
            MomentComposer(
                workspace: workspace,
                draft: Binding(get: { workspace.momentsFeed.draft }, set: { workspace.momentsFeed.draft = $0 }),
                ledger: ledger,
                ledgerAvailable: ledgerAvailable,
                hasPendingPublish: pending.contains { $0.kind == "publish" },
                onPublished: { _, publishedPost in
                    if let publishedPost, publishedPost.valid,
                       !posts.contains(where: { $0.id == publishedPost.id }) {
                        posts.insert(publishedPost, at: 0)
                    }
                    return true
                },
                onPendingChanged: {
                    reloadPending()
                },
                onReconcilePending: {
                    await loadPage(more: false, silent: true)
                },
                onNotice: { msg in
                    notice = msg
                }
            ).id(workspace.lease)
        }
        .sheet(item: $proposal) { item in
            MomentsActionSheet(
                workspace: workspace,
                proposal: item,
                submit: { content in
                    proposal = nil
                    Task { await submit(item, content: content) }
                },
                onSendEmojiComment: { content, md5, desc in
                    await sendEmojiComment(for: item.post, content: content, md5: md5, desc: desc)
                }
            )
        }
        .confirmationDialog(
            commentMenuTarget.map { displayName(for: $0.comment.username, fallback: $0.comment.title) } ?? "评论操作",
            isPresented: $showingCommentMenu,
            titleVisibility: .visible
        ) {
            if let target = commentMenuTarget {
                if target.comment.canReply {
                    Button("回复 \(displayName(for: target.comment.username, fallback: target.comment.title))") {
                        propose(target.post, kind: "comment", replyTo: target.comment)
                    }
                    if (target.comment.id ?? 0) != 0 && (target.comment.username == workspace.account || target.post.publisher == workspace.account) {
                        Button("删除评论", role: .destructive) {
                            propose(target.post, kind: "delete_comment", comment: target.comment)
                        }
                    }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .sheet(item: $mediaViewer) { item in MomentMediaViewer(workspace: workspace, gallery: item) }
        .sheet(item: $commentImageViewer) { item in MomentCommentImageViewer(workspace: workspace, target: item) }
        .confirmationDialog("从本机删除这条朋友圈记录？", isPresented: Binding(get: { confirmLocalDelete != nil }, set: { if !$0 { confirmLocalDelete = nil } }), titleVisibility: .visible) {
            Button("删除本机记录", role: .destructive) {
                guard let target = confirmLocalDelete else { return }
                confirmLocalDelete = nil
                Task { await deleteLocalMoment(target) }
            }
            Button("取消", role: .cancel) { confirmLocalDelete = nil }
        } message: {
            Text("仅移除本机保留的这条已删除朋友圈记录，不会向微信发送请求。")
        }
        .fullScreenCover(item: $sharedLink) { item in
            LinkOpenPanel(link: item, workspace: workspace, scene: .moments)
        }
        .fullScreenCover(item: $miniProgramToOpen) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace) { url in
                let card = LinkCard(kind: .link, title: launch.displayTitle, summary: launch.description, url: url.absoluteString, source: launch.sourceDisplayName, durationSeconds: nil)
                sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: launch.id), source: .card(card), address: url)
            }
        }
        .sheet(item: $inspectingMusicTarget) { target in
            MusicCardRawInspectorPanel(
                card: target.card,
                rawXMLLoader: target.momentPostID.map { postID in
                    { await workspace.momentRawXML(postId: postID) }
                }
            )
        }
        .sheet(item: $reportingPost) { post in
            ReportViolationSheet(
                workspace: workspace,
                targetTitle: "朋友圈动态 · \(post.publisher)",
                targetID: post.id
            )
        }
    }

    private var ownTodayQuickPostRow: some View {
        HStack(alignment: .center, spacing: 12) {
            Text(AppLanguage.text("今天"))
                .font(.system(size: 24, weight: .bold))
                .frame(width: 60, alignment: .leading)

            Button {
                showingComposer = true
            } label: {
                ZStack {
                    RoundedRectangle(cornerRadius: 6, style: .continuous)
                        .fill(MomentsWeChatTheme.commentCardBg)
                        .frame(width: 74, height: 74)
                    Image(systemName: "camera.fill")
                        .font(.title2)
                        .foregroundStyle(.secondary)
                }
            }
            .buttonStyle(.plain)
            .disabled(!connected)

            Text(AppLanguage.text("记录此刻生活…"))
                .font(.subheadline)
                .foregroundStyle(.secondary)
            Spacer()
        }
    }

    @ViewBuilder
    private func albumPostRow(_ post: MomentPost, showDate: Bool) -> some View {
        let isRemoteDeleted = post.remoteDeleted == true
        let canInteract = !busy && connected && ledgerAvailable && !isRemoteDeleted && post.deleteAccepted != true && !pending.contains { $0.post == post.id }

        HStack(alignment: .top, spacing: 12) {
            albumDateColumn(seconds: post.createdAt, visible: showDate)
                .frame(width: 60, alignment: .leading)

            VStack(alignment: .leading, spacing: 8) {
                if isOwnAlbum && workspace.momentsFeed.isStickyFeed(post.id) {
                    HStack {
                        Spacer()
                        MomentsStickyBadge()
                    }
                }
                if isRemoteDeleted {
                    Label("该朋友圈已被删除，已保留原内容", systemImage: "exclamationmark.triangle.fill")
                        .font(.caption)
                        .foregroundStyle(.orange)
                }

                if let share = post.share, share.kind != "channels" {
                    MomentShareCardView(
                        workspace: workspace,
                        post: post,
                        share: share,
                        connected: connected,
                        onOpenLink: { showArticle(post, share: share) },
                        onInspectMusic: { inspectingMusicTarget = InspectingMusicTarget(card: $0, momentPostID: post.id) }
                    )
                    if !post.content.isEmpty {
                        Button {
                            selectedDetailPostID = post.id
                        } label: {
                            Text(verbatim: WeChatEmojiDisplay.bundled.render(post.content))
                                .font(.subheadline)
                                .foregroundStyle(.primary)
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                        }
                        .buttonStyle(.plain)
                    }
                } else if !post.media.isEmpty {
                    Button {
                        selectedDetailPostID = post.id
                    } label: {
                        HStack(alignment: .top, spacing: 10) {
                            MomentMediaTile(workspace: workspace, post: post, media: post.media[0], coverOnly: true) { mediaDownload in
                                openGallery(post, media: post.media[0], initial: mediaDownload)
                            }
                            .frame(width: 78, height: 78)
                            .clipShape(RoundedRectangle(cornerRadius: 4, style: .continuous))
                            .overlay(alignment: .bottomTrailing) {
                                if post.media.count > 1 {
                                    Text("共\(post.media.count)张")
                                        .font(.system(size: 10, weight: .semibold))
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 2)
                                        .background(.black.opacity(0.6), in: RoundedRectangle(cornerRadius: 3))
                                        .padding(4)
                                } else if post.media[0].mediaType == 6 {
                                    Image(systemName: "play.fill")
                                        .font(.caption2)
                                        .foregroundStyle(.white)
                                        .padding(4)
                                        .background(.black.opacity(0.6), in: Circle())
                                        .padding(4)
                                }
                            }

                            VStack(alignment: .leading, spacing: 4) {
                                if !post.content.isEmpty {
                                    Text(verbatim: WeChatEmojiDisplay.bundled.render(post.content))
                                        .font(.system(size: 15))
                                        .foregroundStyle(.primary)
                                        .lineLimit(3)
                                        .multilineTextAlignment(.leading)
                                } else {
                                    Text(post.media[0].mediaType == 6 ? AppLanguage.text("视频动态") : AppLanguage.text("图片动态"))
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                }
                                if let loc = post.location, !loc.displayLabel.isEmpty {
                                    Text(verbatim: loc.displayLabel)
                                        .font(.caption2)
                                        .foregroundStyle(MomentsWeChatTheme.linkBlue)
                                }
                            }
                            Spacer(minLength: 0)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .buttonStyle(.plain)
                } else {
                    Button {
                        selectedDetailPostID = post.id
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            if !post.content.isEmpty {
                                Text(verbatim: WeChatEmojiDisplay.bundled.render(post.content))
                                    .font(.system(size: 15))
                                    .foregroundStyle(.primary)
                                    .lineLimit(4)
                                    .multilineTextAlignment(.leading)
                            }
                            if let loc = post.location, !loc.displayLabel.isEmpty {
                                Text(verbatim: loc.displayLabel)
                                    .font(.caption2)
                                    .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            }
                        }
                        .padding(10)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(MomentsWeChatTheme.commentCardBg, in: RoundedRectangle(cornerRadius: 4, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }

                HStack(spacing: 10) {
                    if let loc = post.location, !loc.displayLabel.isEmpty, !post.media.isEmpty {
                        Text(verbatim: loc.displayLabel)
                            .font(.caption2)
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .lineLimit(1)
                    }
                    if isRemoteDeleted {
                        Button(AppLanguage.text("删除")) { confirmLocalDelete = post }
                            .font(.caption)
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .buttonStyle(.plain)
                            .disabled(busy || !connected)
                    } else if post.publisher == workspace.account {
                        Button(AppLanguage.text("删除")) { propose(post, kind: "delete_post") }
                            .font(.caption)
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .buttonStyle(.plain)
                            .disabled(busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id })
                        albumOwnPostMoreMenu(post)
                    }
                    Spacer()
                    MomentsWeChatOperateBar(
                        liked: post.liked,
                        disabled: !canInteract,
                        isExpanded: activeOperatePostID == post.id,
                        onToggleExpanded: {
                            activeOperatePostID = activeOperatePostID == post.id ? nil : post.id
                        },
                        onToggleLike: {
                            propose(post, kind: post.liked == true ? "unlike" : "like")
                        },
                        onComment: {
                            propose(post, kind: "comment")
                        }
                    )
                }

                if !post.likes.isEmpty || !post.comments.isEmpty {
                    let likesDisplay = post.likes.map { displayName(for: $0.username, fallback: $0.title) }.joined(separator: "，")
                    MomentsWeChatLikeCommentBox(
                        workspace: workspace,
                        post: post,
                        likesDisplay: likesDisplay,
                        canInteract: canInteract,
                        displayNameFor: displayName(for:fallback:),
                        onTapComment: { comment in
                            guard canInteract, comment.canReply else { return }
                            let canDelete = (comment.username == workspace.account || post.publisher == workspace.account) && (comment.id ?? 0) != 0
                            if canDelete {
                                commentMenuTarget = (post, comment)
                                showingCommentMenu = true
                            } else {
                                propose(post, kind: "comment", replyTo: comment)
                            }
                        },
                        onDeleteComment: { comment in
                            propose(post, kind: "delete_comment", comment: comment)
                        },
                        onOpenImage: { commentIdx, img in
                            guard connected else { return }
                            commentImageViewer = .init(account: workspace.account, lease: workspace.lease, post: post, commentIndex: commentIdx, image: img)
                        }
                    )
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .contextMenu {
            albumPostMenuContent(post)
        }
    }

    @ViewBuilder
    private func albumOwnPostMoreMenu(_ post: MomentPost) -> some View {
        let locked = busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id }
        Menu {
            albumPostMenuContent(post)
        } label: {
            Image(systemName: "ellipsis")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(MomentsWeChatTheme.linkBlue)
                .padding(.horizontal, 4)
                .padding(.vertical, 2)
        }
        .disabled(locked)
        .accessibilityLabel(AppLanguage.text("更多操作"))
    }

    @ViewBuilder
    private func albumPostMenuContent(_ post: MomentPost) -> some View {
        MomentPostActionsMenuContent(
            post: post,
            account: workspace.account,
            connected: connected,
            busy: busy,
            deleteLocked: busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id },
            isSticky: workspace.momentsFeed.isStickyFeed(post.id),
            onToggleSticky: {
                Task { await toggleAlbumPostSticky(post) }
            },
            onSetPrivacy: { makePrivate in
                Task { await updateAlbumPostPrivacy(post, makePrivate: makePrivate) }
            },
            onCopyContent: {
                ChatClipboard.copy(post.content)
                notice = AppLanguage.text("已复制动态文案")
            },
            onDelete: {
                if post.remoteDeleted == true { confirmLocalDelete = post }
                else { propose(post, kind: "delete_post") }
            },
            onReport: {
                reportingPost = post
            }
        )
    }

    private func toggleAlbumPostSticky(_ post: MomentPost) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        let nextSticky = !workspace.momentsFeed.isStickyFeed(post.id)
        switch await workspace.setMomentPostSticky(postId: post.id, sticky: nextSticky) {
        case .success:
            notice = nextSticky ? AppLanguage.text("已置顶该动态") : AppLanguage.text("已取消置顶")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func sendEmojiComment(for post: MomentPost, content: String, md5: String, desc: String) async -> String? {
        guard connected, !busy else { return AppLanguage.text("当前不可发送评论") }
        guard let objectId = UInt64(post.id), objectId != 0 else {
            return AppLanguage.text("动态 ID 无效")
        }
        busy = true
        defer { busy = false }
        switch await workspace.sendMomentsEmojiComment(
            objectId: objectId,
            publisher: post.publisher,
            ownDisplayName: workspace.momentsOwnDisplayName,
            content: content,
            emojiMd5: md5,
            emojiDesc: desc
        ) {
        case .success:
            notice = AppLanguage.text("表情评论已发送")
            await loadPage(more: false, silent: true)
            return nil
        case .failure(let err):
            let msg = MobileFeatureError.friendly(err.message) ?? err.message
            notice = msg
            return msg
        }
    }

    private func updateAlbumPostPrivacy(_ post: MomentPost, makePrivate: Bool) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        switch await workspace.setMomentPostPrivacy(postId: post.id, makePrivate: makePrivate) {
        case .success:
            notice = makePrivate ? AppLanguage.text("已将该动态设为仅自己可见（私密）") : AppLanguage.text("已将该动态恢复公开可见")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    @ViewBuilder
    private func albumDateColumn(seconds: UInt32, visible: Bool) -> some View {
        if !visible || seconds == 0 {
            Color.clear.frame(height: 1)
        } else {
            let date = Date(timeIntervalSince1970: TimeInterval(seconds))
            let calendar = Calendar.current
            if calendar.isDateInToday(date) {
                Text(AppLanguage.text("今天"))
                    .font(.system(size: 22, weight: .bold))
            } else if calendar.isDateInYesterday(date) {
                Text(AppLanguage.text("昨天"))
                    .font(.system(size: 22, weight: .bold))
            } else {
                let day = calendar.component(.day, from: date)
                let month = calendar.component(.month, from: date)
                HStack(alignment: .lastTextBaseline, spacing: 2) {
                    Text(String(format: "%02d", day))
                        .font(.system(size: 24, weight: .bold))
                    Text("\(month)月")
                        .font(.system(size: 11, weight: .semibold))
                }
            }
        }
    }

    private func albumYear(for seconds: UInt32) -> Int {
        guard seconds > 0 else { return 0 }
        return Calendar.current.component(.year, from: Date(timeIntervalSince1970: TimeInterval(seconds)))
    }

    private func isSameAlbumDay(_ lhs: UInt32, _ rhs: UInt32?) -> Bool {
        guard let rhs, lhs > 0, rhs > 0 else { return false }
        return Calendar.current.isDate(
            Date(timeIntervalSince1970: TimeInterval(lhs)),
            inSameDayAs: Date(timeIntervalSince1970: TimeInterval(rhs))
        )
    }

    private func uploadAlbumCover(_ item: PhotosPickerItem) async {
        guard connected, !uploadingCover else { return }
        uploadingCover = true
        notice = nil
        defer { uploadingCover = false }
        guard let raw = try? await item.loadTransferable(type: Data.self),
              let jpeg = resizeMomentCoverJPEG(from: raw),
              let previewImage = UIImage(data: jpeg) else {
            notice = AppLanguage.text("无法读取选中的图片，请重试。")
            return
        }
        switch await workspace.callMobileFeature("sns_extra_action", params: [
            "op": "update_cover",
            "cover_base64": jpeg.base64EncodedString(),
        ]) {
        case .success(let reply):
            workspace.momentsFeed.ownCoverLocalImage = previewImage
            workspace.momentsFeed.updateCover(
                for: workspace.account,
                url: reply.snsExtra?.coverUrl,
                objectId: reply.snsExtra?.coverObjectId,
                post: nil
            )
            notice = AppLanguage.text("相册封面已更换")
            await loadPage(more: false, silent: true)
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func displayName(for user: String, fallback: String) -> String {
        let name = fallback.isEmpty ? user : fallback
        return workspace.messageInboxForDisplay?.currentTitle(
            .init(id: user, title: name, symbol: "person.fill", tint: 0, group: false)
        ) ?? name
    }

    private func reloadPending() {
        do { pending = try ledger.read().filter { $0.account == workspace.account }; ledgerAvailable = true }
        catch { ledgerAvailable = false }
    }

    private func openGallery(_ post: MomentPost, media: MomentMedia, initial: MomentDownloaded?) {
        guard connected else { return }
        let visible = Array(post.media.prefix(MomentDisplayPolicy.visibleCount(total: post.media.count, expanded: expandedMedia.contains(post.id))))
        guard visible.contains(where: { $0.index == media.index }) else { return }
        mediaViewer = .init(account: workspace.account, lease: workspace.lease, post: post, media: visible, selected: media.index, initial: initial)
    }

    private func showArticle(_ post: MomentPost, share: MomentShare) {
        if let mp = share.asMiniProgramLaunch(accountUsername: workspace.account, accountDisplayName: workspace.accountDisplayName) {
            miniProgramToOpen = mp
            return
        }
        guard connected, let destination = share.openableURL else { return }
        let card = LinkCard(kind: .link, title: share.title.isEmpty ? share.fallbackTitle : share.title,
                            summary: share.subtitle, url: destination.absoluteString, source: share.sourceLabel, durationSeconds: nil)
        sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: post.id), source: .card(card), address: destination)
    }

    private func commentDisplayText(_ comment: MomentComment) -> String {
        let author = displayName(for: comment.username, fallback: comment.title)
        if let replyUser = comment.replyUsername, !replyUser.isEmpty {
            let target = displayName(for: replyUser, fallback: replyUser)
            return "\(author) 回复 \(target)：\(comment.content)"
        }
        return "\(author)：\(comment.content)"
    }

    private func propose(_ post: MomentPost, kind: String, comment: MomentComment? = nil, replyTo: MomentComment? = nil) {
        guard connected, !busy, ledgerAvailable, kind != "delete_post" || post.publisher == workspace.account else { return }
        proposal = .init(account: workspace.account, lease: workspace.lease, post: post,
                         authorTitle: displayName(for: post.publisher, fallback: post.title),
                         kind: kind, comment: comment, replyTo: replyTo,
                         replyAuthorTitle: replyTo.map { displayName(for: $0.username, fallback: $0.title) })
    }

    private func loadPage(more: Bool, silent: Bool = false, cursor: UInt64? = nil, manual: Bool = false) async {
        guard connected, !busy, !silentRefreshing, !Task.isCancelled else { return }
        let lease = workspace.lease
        if more {
            guard let cursor, loadedUsername == username, loadedAccount == workspace.account, posts.count < 500,
                  paging.begin(cursor, lease: lease, manual: manual) else { return }
        }
        if silent {
            silentRefreshing = true
        } else {
            busy = true
        }
        defer {
            if silent { silentRefreshing = false } else { busy = false }
        }
        let owner = workspace.account
        do {
            let reply = try await workspace.loadUserMoments(
                username: username,
                maxId: cursor ?? 0,
                md5: more || paging.stopped || paging.lease != lease ? "" : md5
            )
            let page = reply.page
            guard owner == workspace.account, lease == workspace.lease, loadedUsername == username else { return }
            guard connected else {
                if more { paging.failed(invalid: false) }
                return
            }
            if let tips = page.retTips, !tips.isEmpty { retTips = tips }
            if !page.md5.isEmpty { md5 = page.md5 }
            if !more {
                workspace.momentsFeed.updateCover(
                    for: username,
                    url: page.coverUrl,
                    objectId: page.coverObjectId,
                    post: page.coverPost
                )
                if isOwnAlbum && page.coverUrl != nil {
                    workspace.momentsFeed.ownCoverLocalImage = nil
                }
            }
            if !page.unchanged {
                var byId = Dictionary(uniqueKeysWithValues: (more ? posts : []).map { ($0.id, $0) })
                for post in page.posts { byId[post.id] = post }
                if !more, username != owner, let feedPosts = workspace.momentsFeed.snapshot?.posts {
                    for cached in feedPosts where cached.publisher == username && cached.remoteDeleted == true && byId[cached.id] == nil {
                        byId[cached.id] = cached
                    }
                }
                posts = Array(byId.values.sorted { (UInt64($0.id) ?? 0) > (UInt64($1.id) ?? 0) }.prefix(500))
            }
            if let updatedFeed = reply.moments, workspace.momentsFeed.account == owner {
                workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(updatedFeed)
            }
            if !page.unchanged {
                paging.update(lease: lease, more: more, next: UInt64(page.nextMaxId),
                              hasMore: page.canLoadMore && !page.posts.isEmpty, count: posts.count)
            } else if more {
                paging.failed(invalid: true)
            }
            if !silent { notice = nil }
            if !more && !posts.isEmpty {
                await verifyUserPosts(silent: true)
            }
        } catch {
            if error is CancellationError || Task.isCancelled { return }
            guard owner == workspace.account, lease == workspace.lease, loadedUsername == username else { return }
            paging.failed(invalid: (error as? MomentsReadFailure)?.reason == "invalid_page")
            if !silent, connected {
                notice = (error as? MomentsReadFailure)?.message ?? "读取个人朋友圈失败，请稍后重试。"
            }
        }
    }

    private func verifyUserPosts(silent: Bool) async {
        guard connected else { return }
        if !silent {
            guard !busy else { return }
            busy = true
        }
        defer {
            if !silent { busy = false }
        }
        let owner = workspace.account
        let targets = posts.filter { $0.remoteDeleted != true && $0.deleteAccepted != true }.prefix(silent ? 10 : 50)
        var checked = 0
        var newlyDeleted = 0
        for item in targets {
            guard connected, owner == workspace.account, !Task.isCancelled else { break }
            checked += 1
            if let probed = try? await workspace.probeMomentDetail(postId: item.id) {
                if let feed = probed.moments, workspace.momentsFeed.account == owner {
                    workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(feed)
                }
                if probed.deleted {
                    if item.publisher == owner {
                        posts.removeAll { $0.id == item.id }
                        if let store = workspace.inbox {
                            try? await store.deleteMoments([item.id])
                        }
                    } else if let idx = posts.firstIndex(where: { $0.id == item.id }) {
                        if let updated = probed.post {
                            posts[idx] = updated
                        } else {
                            var copy = posts[idx]
                            copy.remoteDeleted = true
                            posts[idx] = copy
                        }
                    }
                    newlyDeleted += 1
                } else if let updated = probed.post,
                          let idx = posts.firstIndex(where: { $0.id == updated.id }) {
                    posts[idx] = updated
                }
            }
        }
        if !silent, connected, owner == workspace.account {
            notice = newlyDeleted > 0
                ? "已核验 \(checked) 条动态，发现并标记 \(newlyDeleted) 条已删除动态。"
                : "已核验 \(checked) 条动态，未发现新增已删除动态。"
        }
    }

    private func deleteLocalMoment(_ post: MomentPost) async {
        guard !busy, connected else { return }
        busy = true; defer { busy = false }
        let owner = workspace.account
        do {
            let feed = try await workspace.forgetMoment(id: post.id)
            guard connected, owner == workspace.account else { return }
            posts.removeAll { $0.id == post.id }
            if workspace.momentsFeed.account == owner {
                workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(feed, removing: [post.id])
                workspace.momentsFeed.archivedVersions.removeValue(forKey: post.id)
            }
            if let store = workspace.inbox {
                try await store.deleteMoments([post.id])
            }
            notice = "已从本机删除该朋友圈记录。"
        } catch {
            if connected, owner == workspace.account {
                notice = "暂时无法从本机删除该记录，请重试。"
            }
        }
    }

    private func submit(_ item: MomentProposal, content: String) async {
        guard !busy, connected, ledgerAvailable, item.account == workspace.account, item.lease == workspace.lease else { return }
        busy = true; defer { busy = false }
        let account = workspace.account
        let record = MomentsPending(
            id: UUID(),
            account: account,
            post: item.post.id,
            kind: item.kind,
            createdAt: .now,
            contentDigest: item.kind == "comment" ? MomentsPending.contentDigest(for: content) : nil,
            commentId: item.kind == "delete_comment" ? item.comment?.id : nil
        )
        do { try ledger.reserve(record); reloadPending() }
        catch { ledgerAvailable = false; notice = "无法保存操作记录，未提交。"; return }
        do {
            let reply = try await workspace.submitMoment(
                post: item.post,
                kind: item.kind,
                content: content,
                comment: item.comment?.id,
                replyCommentId: item.replyTo?.id,
                replyCommentId2: item.replyTo?.id2,
                replyUsername: item.replyTo?.username,
                operation: record.id
            )
            guard let outcome = reply.momentsOutcome else { throw NativeIssue.invalidReply }
            if outcome.canFinishSubmission(kind: item.kind, archivePersisted: true) {
                try ledger.finish(record.id, account: account)
            }
            guard account == workspace.account, item.lease == workspace.lease else { return }
            reloadPending()
            if item.kind == "delete_post" && outcome.status == "accepted" {
                posts.removeAll { $0.id == item.post.id }
                if workspace.momentsFeed.account == account, let current = workspace.momentsFeed.snapshot {
                    workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(current, removing: [item.post.id])
                    workspace.momentsFeed.archivedVersions.removeValue(forKey: item.post.id)
                }
                if let store = workspace.inbox {
                    try? await store.deleteMoments([item.post.id])
                }
                notice = "动态已删除。"
            } else if outcome.status == "accepted_sync_pending" || outcome.status == "needs_review" {
                if case .resolved(let message, let updatedPost, let deletedID, _) = await workspace.reconcilePendingMoment(record, ledger: ledger) {
                    reloadPending()
                    if let deletedID { posts.removeAll { $0.id == deletedID } }
                    else if let updatedPost, let idx = posts.firstIndex(where: { $0.id == updatedPost.id }) { posts[idx] = updatedPost }
                    notice = message
                } else {
                    notice = "暂未能向微信确认状态；已锁定该动态，不会自动重发。"
                }
            } else if let updatedPost = reply.momentPost {
                if let idx = posts.firstIndex(where: { $0.id == updatedPost.id }) {
                    posts[idx] = updatedPost
                }
                notice = outcome.status == "accepted" ? "已更新当前动态。" : "操作已提交。"
            } else {
                notice = outcome.status == "accepted" ? "操作已成功。" : "未提交：\(outcome.reason)"
            }
        } catch {
            if account == workspace.account {
                if case .resolved(let message, let updatedPost, let deletedID, _) = await workspace.reconcilePendingMoment(record, ledger: ledger) {
                    reloadPending()
                    if let deletedID { posts.removeAll { $0.id == deletedID } }
                    else if let updatedPost, let idx = posts.firstIndex(where: { $0.id == updatedPost.id }) { posts[idx] = updatedPost }
                    notice = message
                } else {
                    reloadPending()
                    notice = "操作失败，暂未能向微信核对状态；不会自动重发。"
                }
            }
        }
    }
}

@MainActor
private struct MomentsInteractionsPanel: View {
    let workspace: NativeWorkspace
    @Binding var state: MomentsInteractionsState
    let onJump: (MomentInteraction) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var markingRead = false
    @State private var readFeedback: String?

    private func markAllRead() {
        let account = workspace.account, generation = workspace.receptionGeneration, request = workspace.lease
        guard !markingRead, !state.unreadIds.isEmpty, !account.isEmpty,
              workspace.momentsFeed.account == account else { return }
        var updated = state
        let through = updated.markAllRead()
        guard MomentsInteractionsLedger(account: account).write(updated) else {
            readFeedback = AppLanguage.text("未能保存已读状态，请稍后再试。")
            return
        }
        state = updated
        guard let through else { return }
        markingRead = true
        readFeedback = nil
        Task { @MainActor in
            defer { markingRead = false }
            guard request == workspace.lease else { return }
            let ok = await workspace.publishMomentRead(through: through, for: account, generation: generation)
            guard workspace.account == account, request == workspace.lease else { return }
            readFeedback = ok ? AppLanguage.text("已读状态已同步") : AppLanguage.text("已在本机标为已读，其他设备尚未确认。")
        }
    }

    var body: some View {
        NavigationStack {
            List {
                if markingRead { ProgressView("正在同步已读状态…") }
                else if let readFeedback { Text(readFeedback).font(.footnote).foregroundStyle(.secondary) }
                if let err = workspace.momentsFeed.lastMomentsSyncError, !err.isEmpty {
                    Section {
                        Text(verbatim: "同步提示：\(err)")
                            .font(.caption)
                            .foregroundStyle(.orange)
                    }
                }
                if state.interactions.isEmpty {
                    ContentUnavailableView(
                        "暂无互动消息",
                        systemImage: "bell",
                        description: Text("好友点赞、评论或回复你的朋友圈时，会同步显示在这里。")
                    )
                } else {
                    ForEach(state.interactions) { item in
                        Button {
                            var updated = state
                            updated.unreadIds.remove(item.id)
                            guard !workspace.account.isEmpty, workspace.momentsFeed.account == workspace.account,
                                  MomentsInteractionsLedger(account: workspace.account).write(updated) else {
                                readFeedback = AppLanguage.text("未能保存互动记录，请稍后再试。")
                                return
                            }
                            state = updated
                            onJump(item)
                        } label: {
                            HStack(alignment: .top, spacing: 10) {
                                Avatar(
                                    chat: .init(id: item.fromUsername, title: item.fallbackAuthor, symbol: "person.fill", tint: 0, group: false),
                                    size: 38,
                                    store: workspace.messageInboxForDisplay,
                                    workspace: workspace
                                )
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Text(verbatim: displayName(for: item.fromUsername, fallback: item.fallbackAuthor))
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundStyle(.primary)
                                        Spacer()
                                        if state.unreadIds.contains(item.id) {
                                            Circle()
                                                .fill(Color.accentColor)
                                                .frame(width: 8, height: 8)
                                        }
                                        if item.createdAt > 0 {
                                            Text(verbatim: MomentDisplayPolicy.timestamp(item.createdAt))
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                    Text(verbatim: WeChatEmojiDisplay.bundled.render(item.action == .comment ? "\(item.actionSummary)\(item.content)" : item.actionSummary))
                                        .font(.subheadline)
                                        .foregroundStyle(.primary)
                                        .lineLimit(3)
                                    if let ref = item.refContent, !ref.isEmpty {
                                        Text(verbatim: WeChatEmojiDisplay.bundled.render("原内容：\(ref)"))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                            }
                            .padding(.vertical, 2)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .navigationTitle("互动消息")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button {
                        Task { await workspace.syncMomentsInteractionsInBackground(notify: false) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    if !state.unreadIds.isEmpty {
                        Button("全部已读", action: markAllRead)
                            .disabled(markingRead)
                            .accessibilityHint("同时同步到其他设备，不删除互动记录")
                    }
                    if !state.interactions.isEmpty {
                        Button("清空", role: .destructive) {
                            var updated = state
                            updated.interactions = []
                            updated.unreadIds = []
                            guard !workspace.account.isEmpty, workspace.momentsFeed.account == workspace.account,
                                  MomentsInteractionsLedger(account: workspace.account).write(updated) else {
                                readFeedback = AppLanguage.text("未能保存互动记录，请稍后再试。")
                                return
                            }
                            state = updated
                        }
                    }
                }
            }
        }
    }

    private func displayName(for username: String, fallback: String) -> String {
        let name = fallback.isEmpty ? username : fallback
        return workspace.messageInboxForDisplay?.currentTitle(
            .init(id: username, title: name, symbol: "person.fill", tint: 0, group: false)
        ) ?? name
    }
}

@MainActor
struct MomentDetailView: View {
    let workspace: NativeWorkspace
    let postId: String
    @Environment(\.scenePhase) private var scene
    @Environment(\.openURL) private var openURL
    @State private var post: MomentPost?
    @State private var busy = false
    @State private var notice: String?
    @State private var proposal: MomentProposal?
    @State private var pending: [MomentsPending] = []
    @State private var ledgerAvailable = true
    @State private var mediaViewer: MomentGallery?
    @State private var commentImageViewer: MomentCommentImageTarget?
    @State private var expandedMedia = false
    @State private var sharedLink: ChatWebLink?
    @State private var miniProgramToOpen: MiniProgramLaunchInfo?
    @State private var inspectingMusicTarget: InspectingMusicTarget?
    @State private var reportingPost: MomentPost?
    @State private var confirmLocalDelete: MomentPost?
    @State private var commentMenuTarget: (post: MomentPost, comment: MomentComment)?
    @State private var showingCommentMenu = false
    @State private var inlineCommentDraft = ""
    @State private var showingInlineEmojiPicker = false
    private let ledger = MomentsSubmissionLedger.device

    private var connected: Bool { workspace.phase == .connected && workspace.appInForeground && scene == .active }

    var body: some View {
        List {
            if let post {
                Section {
                    HStack {
                        NavigationLink {
                            UserMomentsPanel(
                                workspace: workspace,
                                username: post.publisher,
                                displayTitle: post.publisher == workspace.account
                                    ? "我的朋友圈"
                                    : displayName(for: post.publisher, fallback: post.title)
                            )
                        } label: {
                            HStack {
                                Avatar(chat: .init(id: post.publisher, title: post.title, symbol: "person.fill", tint: 0, group: false),
                                       size: 40, store: workspace.messageInboxForDisplay, workspace: workspace)
                                VStack(alignment: .leading) {
                                    Text(verbatim: displayName(for: post.publisher, fallback: post.title))
                                        .font(.headline)
                                        .foregroundStyle(.primary)
                                    if post.createdAt > 0 {
                                        Text(verbatim: MomentDisplayPolicy.timestamp(post.createdAt))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                        .buttonStyle(.plain)
                        Spacer()
                        if post.publisher.caseInsensitiveCompare(workspace.account) == .orderedSame,
                           workspace.momentsFeed.isStickyFeed(post.id) {
                            MomentsStickyBadge()
                        }
                        if post.remoteDeleted == true {
                            Button("删除", role: .destructive) { confirmLocalDelete = post }
                                .font(.caption).buttonStyle(.borderless)
                                .disabled(busy || !connected)
                        } else if post.publisher == workspace.account {
                            Button("删除", role: .destructive) { propose(post, kind: "delete_post") }
                                .font(.caption).buttonStyle(.borderless)
                                .disabled(busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id })
                            detailOwnPostMoreMenu(post)
                        }
                    }
                    .contextMenu {
                        detailPostMenuContent(post)
                    }
                    if post.remoteDeleted == true {
                        Label("该朋友圈已被删除，已保留原内容", systemImage: "exclamationmark.triangle.fill")
                            .font(.caption).foregroundStyle(.orange)
                    }
                    if !post.content.isEmpty { Text(verbatim: WeChatEmojiDisplay.bundled.render(post.content)).textSelection(.enabled) }
                    if let share = post.share, share.kind != "channels" {
                        MomentShareCardView(
                            workspace: workspace,
                            post: post,
                            share: share,
                            connected: connected,
                            onOpenLink: { showArticle(post, share: share) },
                            onInspectMusic: { inspectingMusicTarget = InspectingMusicTarget(card: $0, momentPostID: post.id) }
                        )
                    } else if post.mediaCount > 0 {
                        if post.media.count == 1, let media = post.media.first {
                            MomentMediaTile(workspace: workspace, post: post, media: media, presentation: .single) { openGallery(post, media: media, initial: $0) }
                                .frame(maxWidth: .infinity, alignment: .leading)
                        } else if !post.media.isEmpty {
                            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 4), count: 3), alignment: .leading, spacing: 4) {
                                ForEach(Array(post.media.prefix(MomentDisplayPolicy.visibleCount(total: post.media.count, expanded: expandedMedia)))) { media in
                                    MomentMediaTile(workspace: workspace, post: post, media: media) { openGallery(post, media: media, initial: $0) }
                                }
                            }
                        }
                        if post.media.count > 9 {
                            Button(expandedMedia ? "收起媒体" : "显示全部 \(post.media.count) 项媒体") { expandedMedia.toggle() }
                                .font(.footnote).buttonStyle(.borderless)
                        }
                        if let share = post.share { Text(verbatim: share.sourceLabel).font(.caption).foregroundStyle(.secondary) }
                    }
                    if let loc = post.location, !loc.displayLabel.isEmpty {
                        Label(loc.displayLabel, systemImage: "mappin.and.ellipse")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    HStack {
                        if let liked = post.liked {
                            Button { propose(post, kind: liked ? "unlike" : "like") } label: {
                                Label(liked ? "取消点赞" : "点赞", systemImage: liked ? "heart.fill" : "heart")
                            }.tint(post.liked == true ? .pink : .accentColor)
                        } else { Text("点赞状态未知").font(.caption).foregroundStyle(.secondary) }
                        if let count = post.likeCount { Text("\(count)").foregroundStyle(.secondary) }
                        Spacer()
                        Button { propose(post, kind: "comment") } label: { Label("评论", systemImage: "text.bubble") }
                    }
                    .buttonStyle(.borderless)
                    .disabled(busy || !connected || !ledgerAvailable || post.remoteDeleted == true || pending.contains { $0.post == post.id })
                    if !post.likes.isEmpty {
                        Text(post.likes.map { displayName(for: $0.username, fallback: $0.title) }.joined(separator: "、"))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    ForEach(Array(post.comments.enumerated()), id: \.offset) { idx, comment in
                        let canInteract = !busy && connected && ledgerAvailable && post.remoteDeleted != true && !pending.contains { $0.post == post.id }
                        let canDelete = (comment.username == workspace.account || post.publisher == workspace.account) && (comment.id ?? 0) != 0
                        MomentCommentRow(
                            workspace: workspace,
                            post: post,
                            commentIndex: UInt32(idx),
                            comment: comment,
                            displayText: commentDisplayText(comment),
                            canInteract: canInteract,
                            canDelete: canDelete,
                            onTapComment: {
                                guard canInteract, comment.canReply else { return }
                                if canDelete {
                                    commentMenuTarget = (post, comment)
                                    showingCommentMenu = true
                                } else {
                                    propose(post, kind: "comment", replyTo: comment)
                                }
                            },
                            onDelete: {
                                propose(post, kind: "delete_comment", comment: comment)
                            },
                            onOpenImage: { img in
                                guard connected else { return }
                                commentImageViewer = .init(account: workspace.account, lease: workspace.lease, post: post, commentIndex: UInt32(idx), image: img)
                            }
                        )
                    }
                }
            } else if !busy {
                ContentUnavailableView(
                    "无法加载该动态",
                    systemImage: "exclamationmark.triangle",
                    description: Text(notice ?? "该动态可能已被删除或暂不可见。")
                )
            }
            if busy { ProgressView("正在加载…") }
            if let notice, post != nil { Text(notice).font(.footnote).foregroundStyle(.secondary).textSelection(.enabled) }
        }
        .navigationTitle("动态详情")
        .navigationBarTitleDisplayMode(.inline)
        .safeAreaInset(edge: .bottom) {
            if let post, post.remoteDeleted != true, post.deleteAccepted != true {
                let canInteract = !busy && connected && ledgerAvailable && !pending.contains { $0.post == post.id }
                HStack(spacing: 8) {
                    TextField(AppLanguage.text("写评论…"), text: $inlineCommentDraft)
                        .textFieldStyle(.roundedBorder)
                        .disabled(!canInteract)
                    Button {
                        showingInlineEmojiPicker = true
                    } label: {
                        Image(systemName: "face.smiling")
                            .font(.title3)
                            .foregroundStyle(MomentsWeChatTheme.linkBlue)
                            .frame(width: 34, height: 34)
                    }
                    .buttonStyle(.plain)
                    .disabled(!canInteract)
                    .accessibilityLabel(AppLanguage.text("笑脸/表情"))

                    Button(AppLanguage.text("发送")) {
                        let text = inlineCommentDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !text.isEmpty, text.utf8.count <= 2000 else { return }
                        inlineCommentDraft = ""
                        let item = MomentProposal(
                            account: workspace.account,
                            lease: workspace.lease,
                            post: post,
                            authorTitle: displayName(for: post.publisher, fallback: post.title),
                            kind: "comment",
                            comment: nil,
                            replyTo: nil,
                            replyAuthorTitle: nil
                        )
                        Task { await submit(item, content: text) }
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.small)
                    .disabled(!canInteract || inlineCommentDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || inlineCommentDraft.utf8.count > 2000)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(.bar)
            }
        }
        .sheet(isPresented: $showingInlineEmojiPicker) {
            if let post {
                MomentsCommentEmojiPicker(
                    workspace: workspace,
                    isSending: busy,
                    onSelectBuiltInEmoji: { emoji in
                        let combined = (inlineCommentDraft + emoji).trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !combined.isEmpty, combined.utf8.count <= 2000 else {
                            notice = AppLanguage.text("评论内容超出长度限制")
                            return
                        }
                        inlineCommentDraft = ""
                        let item = MomentProposal(
                            account: workspace.account,
                            lease: workspace.lease,
                            post: post,
                            authorTitle: displayName(for: post.publisher, fallback: post.title),
                            kind: "comment",
                            comment: nil,
                            replyTo: nil,
                            replyAuthorTitle: nil
                        )
                        Task { await submit(item, content: combined) }
                    },
                    onSelectSticker: { md5, desc in
                        let draft = inlineCommentDraft
                        Task {
                            let err = await sendEmojiComment(for: post, content: draft, md5: md5, desc: desc)
                            if err == nil {
                                inlineCommentDraft = ""
                            }
                        }
                    }
                )
            }
        }
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button { Task { await load() } } label: { Image(systemName: "arrow.clockwise") }
                    .disabled(busy || !connected)
            }
        }
        .task(id: "\(workspace.lease)-\(postId)") {
            reloadPending()
            await load()
        }
        .sheet(item: $proposal) { item in
            MomentsActionSheet(
                workspace: workspace,
                proposal: item,
                submit: { content in
                    proposal = nil
                    Task { await submit(item, content: content) }
                },
                onSendEmojiComment: { content, md5, desc in
                    await sendEmojiComment(for: item.post, content: content, md5: md5, desc: desc)
                }
            )
        }
        .confirmationDialog(
            commentMenuTarget.map { displayName(for: $0.comment.username, fallback: $0.comment.title) } ?? "评论操作",
            isPresented: $showingCommentMenu,
            titleVisibility: .visible
        ) {
            if let target = commentMenuTarget {
                if target.comment.canReply {
                    Button("回复 \(displayName(for: target.comment.username, fallback: target.comment.title))") {
                        propose(target.post, kind: "comment", replyTo: target.comment)
                    }
                    if (target.comment.id ?? 0) != 0 && (target.comment.username == workspace.account || target.post.publisher == workspace.account) {
                        Button("删除评论", role: .destructive) {
                            propose(target.post, kind: "delete_comment", comment: target.comment)
                        }
                    }
                }
            }
            Button("取消", role: .cancel) {}
        }
        .sheet(item: $mediaViewer) { item in MomentMediaViewer(workspace: workspace, gallery: item) }
        .sheet(item: $commentImageViewer) { item in MomentCommentImageViewer(workspace: workspace, target: item) }
        .confirmationDialog("从本机删除这条朋友圈记录？", isPresented: Binding(get: { confirmLocalDelete != nil }, set: { if !$0 { confirmLocalDelete = nil } }), titleVisibility: .visible) {
            Button("删除本机记录", role: .destructive) {
                guard let target = confirmLocalDelete else { return }
                confirmLocalDelete = nil
                Task { await deleteLocalMoment(target) }
            }
            Button("取消", role: .cancel) { confirmLocalDelete = nil }
        } message: {
            Text("仅移除本机保留的这条已删除朋友圈记录，不会向微信发送请求。")
        }
        .fullScreenCover(item: $sharedLink) { item in
            LinkOpenPanel(link: item, workspace: workspace, scene: .moments)
        }
        .fullScreenCover(item: $miniProgramToOpen) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace) { url in
                let card = LinkCard(kind: .link, title: launch.displayTitle, summary: launch.description, url: url.absoluteString, source: launch.sourceDisplayName, durationSeconds: nil)
                sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: launch.id), source: .card(card), address: url)
            }
        }
        .sheet(item: $inspectingMusicTarget) { target in
            MusicCardRawInspectorPanel(
                card: target.card,
                rawXMLLoader: target.momentPostID.map { postID in
                    { await workspace.momentRawXML(postId: postID) }
                }
            )
        }
        .sheet(item: $reportingPost) { post in
            ReportViolationSheet(
                workspace: workspace,
                targetTitle: "朋友圈动态 · \(post.publisher)",
                targetID: post.id
            )
        }
    }

    private func displayName(for username: String, fallback: String) -> String {
        let name = fallback.isEmpty ? username : fallback
        return workspace.messageInboxForDisplay?.currentTitle(
            .init(id: username, title: name, symbol: "person.fill", tint: 0, group: false)
        ) ?? name
    }

    private func reloadPending() {
        do { pending = try ledger.read().filter { $0.account == workspace.account }; ledgerAvailable = true }
        catch { ledgerAvailable = false }
    }

    private func openGallery(_ post: MomentPost, media: MomentMedia, initial: MomentDownloaded?) {
        guard connected else { return }
        let visible = Array(post.media.prefix(MomentDisplayPolicy.visibleCount(total: post.media.count, expanded: expandedMedia)))
        guard visible.contains(where: { $0.index == media.index }) else { return }
        mediaViewer = .init(account: workspace.account, lease: workspace.lease, post: post, media: visible, selected: media.index, initial: initial)
    }

    private func showArticle(_ post: MomentPost, share: MomentShare) {
        if let mp = share.asMiniProgramLaunch(accountUsername: workspace.account, accountDisplayName: workspace.accountDisplayName) {
            miniProgramToOpen = mp
            return
        }
        guard connected, let destination = share.openableURL else { return }
        let card = LinkCard(kind: .link, title: share.title.isEmpty ? share.fallbackTitle : share.title,
                            summary: share.subtitle, url: destination.absoluteString, source: share.sourceLabel, durationSeconds: nil)
        sharedLink = .init(id: .init(threadID: "moments", serverOrLocalID: post.id), source: .card(card), address: destination)
    }

    private func commentDisplayText(_ comment: MomentComment) -> String {
        let author = displayName(for: comment.username, fallback: comment.title)
        if let replyUser = comment.replyUsername, !replyUser.isEmpty {
            let target = displayName(for: replyUser, fallback: replyUser)
            return "\(author) 回复 \(target)：\(comment.content)"
        }
        return "\(author)：\(comment.content)"
    }

    private func propose(_ post: MomentPost, kind: String, comment: MomentComment? = nil, replyTo: MomentComment? = nil) {
        guard connected, !busy, ledgerAvailable, kind != "delete_post" || post.publisher == workspace.account else { return }
        proposal = .init(account: workspace.account, lease: workspace.lease, post: post,
                         authorTitle: displayName(for: post.publisher, fallback: post.title),
                         kind: kind, comment: comment, replyTo: replyTo,
                         replyAuthorTitle: replyTo.map { displayName(for: $0.username, fallback: $0.title) })
    }

    @ViewBuilder
    private func detailOwnPostMoreMenu(_ post: MomentPost) -> some View {
        let locked = busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id }
        Menu {
            detailPostMenuContent(post)
        } label: {
            Image(systemName: "ellipsis.circle")
                .font(.body)
                .foregroundStyle(.secondary)
        }
        .buttonStyle(.borderless)
        .disabled(locked)
        .accessibilityLabel(AppLanguage.text("更多操作"))
    }

    @ViewBuilder
    private func detailPostMenuContent(_ post: MomentPost) -> some View {
        MomentPostActionsMenuContent(
            post: post,
            account: workspace.account,
            connected: connected,
            busy: busy,
            deleteLocked: busy || !connected || !ledgerAvailable || pending.contains { $0.post == post.id },
            isSticky: workspace.momentsFeed.isStickyFeed(post.id),
            onToggleSticky: {
                Task { await toggleDetailPostSticky(post) }
            },
            onSetPrivacy: { makePrivate in
                Task { await updateDetailPostPrivacy(post, makePrivate: makePrivate) }
            },
            onCopyContent: {
                ChatClipboard.copy(post.content)
                notice = AppLanguage.text("已复制动态文案")
            },
            onDelete: {
                if post.remoteDeleted == true { confirmLocalDelete = post }
                else { propose(post, kind: "delete_post") }
            },
            onReport: {
                reportingPost = post
            }
        )
    }

    private func toggleDetailPostSticky(_ post: MomentPost) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        let nextSticky = !workspace.momentsFeed.isStickyFeed(post.id)
        switch await workspace.setMomentPostSticky(postId: post.id, sticky: nextSticky) {
        case .success:
            notice = nextSticky ? AppLanguage.text("已置顶该动态") : AppLanguage.text("已取消置顶")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func sendEmojiComment(for post: MomentPost, content: String, md5: String, desc: String) async -> String? {
        guard connected, !busy else { return AppLanguage.text("当前不可发送评论") }
        guard let objectId = UInt64(post.id), objectId != 0 else {
            return AppLanguage.text("动态 ID 无效")
        }
        busy = true
        defer { busy = false }
        switch await workspace.sendMomentsEmojiComment(
            objectId: objectId,
            publisher: post.publisher,
            ownDisplayName: workspace.momentsOwnDisplayName,
            content: content,
            emojiMd5: md5,
            emojiDesc: desc
        ) {
        case .success:
            notice = AppLanguage.text("表情评论已发送")
            await load()
            return nil
        case .failure(let err):
            let msg = MobileFeatureError.friendly(err.message) ?? err.message
            notice = msg
            return msg
        }
    }

    private func updateDetailPostPrivacy(_ post: MomentPost, makePrivate: Bool) async {
        guard connected, !busy else { return }
        busy = true
        defer { busy = false }
        switch await workspace.setMomentPostPrivacy(postId: post.id, makePrivate: makePrivate) {
        case .success:
            notice = makePrivate ? AppLanguage.text("已将该动态设为仅自己可见（私密）") : AppLanguage.text("已将该动态恢复公开可见")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func load() async {
        guard !busy, connected else { return }
        busy = true; defer { busy = false }
        let owner = workspace.account
        do {
            let probed = try await workspace.probeMomentDetail(postId: postId)
            if let feed = probed.moments, workspace.momentsFeed.account == owner {
                workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(feed)
            }
            if let loaded = probed.post {
                post = loaded
                notice = nil
            } else if probed.deleted,
                      var cached = workspace.momentsFeed.snapshot?.posts.first(where: { $0.id == postId }) {
                cached.remoteDeleted = true
                post = cached
                notice = nil
            } else {
                notice = "该动态可能已被删除或无法读取。"
            }
        } catch {
            notice = (error as? MomentsReadFailure)?.message ?? "该动态可能已被删除或无法读取。"
        }
    }

    private func deleteLocalMoment(_ post: MomentPost) async {
        guard !busy, connected else { return }
        busy = true; defer { busy = false }
        let owner = workspace.account
        do {
            let feed = try await workspace.forgetMoment(id: post.id)
            guard connected, owner == workspace.account else { return }
            if workspace.momentsFeed.account == owner {
                workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(feed, removing: [post.id])
                workspace.momentsFeed.archivedVersions.removeValue(forKey: post.id)
            }
            if let store = workspace.inbox {
                try await store.deleteMoments([post.id])
            }
            self.post = nil
            notice = "已从本机删除该朋友圈记录。"
        } catch {
            if connected, owner == workspace.account {
                notice = "暂时无法从本机删除该记录，请重试。"
            }
        }
    }

    private func submit(_ item: MomentProposal, content: String) async {
        guard !busy, connected, ledgerAvailable, item.account == workspace.account, item.lease == workspace.lease else { return }
        busy = true; defer { busy = false }
        let account = workspace.account
        let record = MomentsPending(
            id: UUID(),
            account: account,
            post: item.post.id,
            kind: item.kind,
            createdAt: .now,
            contentDigest: item.kind == "comment" ? MomentsPending.contentDigest(for: content) : nil,
            commentId: item.kind == "delete_comment" ? item.comment?.id : nil
        )
        do { try ledger.reserve(record); reloadPending() }
        catch { ledgerAvailable = false; notice = "无法保存操作记录，未提交。"; return }
        do {
            let reply = try await workspace.submitMoment(
                post: item.post,
                kind: item.kind,
                content: content,
                comment: item.comment?.id,
                replyCommentId: item.replyTo?.id,
                replyCommentId2: item.replyTo?.id2,
                replyUsername: item.replyTo?.username,
                operation: record.id
            )
            guard let outcome = reply.momentsOutcome else { throw NativeIssue.invalidReply }
            if outcome.canFinishSubmission(kind: item.kind, archivePersisted: true) {
                try ledger.finish(record.id, account: account)
            }
            guard account == workspace.account, item.lease == workspace.lease else { return }
            reloadPending()
            if item.kind == "delete_post" && outcome.status == "accepted" {
                post = nil
                if workspace.momentsFeed.account == account, let current = workspace.momentsFeed.snapshot {
                    workspace.momentsFeed.snapshot = workspace.momentsFeed.retainingHistory(current, removing: [item.post.id])
                    workspace.momentsFeed.archivedVersions.removeValue(forKey: item.post.id)
                }
                if let store = workspace.inbox {
                    try? await store.deleteMoments([item.post.id])
                }
                notice = "动态已删除。"
            } else if outcome.status == "accepted_sync_pending" || outcome.status == "needs_review" {
                if case .resolved(let message, let updatedPost, let deletedID, _) = await workspace.reconcilePendingMoment(record, ledger: ledger) {
                    reloadPending()
                    if deletedID != nil { post = nil }
                    else if let updatedPost { post = updatedPost }
                    notice = message
                } else {
                    notice = "暂未能向微信确认状态；已锁定该动态，不会自动重发。"
                }
            } else if let updatedPost = reply.momentPost {
                post = updatedPost
                notice = outcome.status == "accepted" ? "已更新当前动态。" : "操作已提交。"
            } else {
                notice = outcome.status == "accepted" ? "操作已成功。" : "未提交：\(outcome.reason)"
            }
        } catch {
            if account == workspace.account {
                if case .resolved(let message, let updatedPost, let deletedID, _) = await workspace.reconcilePendingMoment(record, ledger: ledger) {
                    reloadPending()
                    if deletedID != nil { post = nil }
                    else if let updatedPost { post = updatedPost }
                    notice = message
                } else {
                    reloadPending()
                    notice = "操作失败，暂未能向微信核对状态；不会自动重发。"
                }
            }
        }
    }
}

@MainActor
private struct MomentShareCardView: View {
    let workspace: NativeWorkspace
    let post: MomentPost
    let share: MomentShare
    let connected: Bool
    let onOpenLink: () -> Void
    let onInspectMusic: (LinkCard) -> Void

    private var accentColor: Color {
        switch share.kind {
        case "channels_live": .pink
        case "channels_mega_video", "stream_video": .orange
        case "ting_listen", "ting_category": .indigo
        case "note": Color(red: 0.72, green: 0.52, blue: 0.24)
        case "chat_history": .blue
        case "finder_card", "finder_topic", "finder_shop": .orange
        case "mini_program", "lite_app": .purple
        case "sticker_pack": .mint
        case "coupon": .red
        case "game": .green
        default: .accentColor
        }
    }

    private var badgeText: String? {
        switch share.kind {
        case "channels_live": share.subtitle == "直播邀请" ? "直播邀请" : "视频号直播"
        case "channels_mega_video": "视频号长视频"
        case "stream_video": "视频分享"
        case "ting_listen": "听一听"
        case "ting_category": "听一听歌单"
        case "note": "微信笔记"
        case "chat_history": "聊天记录"
        case "finder_card": "视频号名片"
        case "finder_topic": "视频号话题"
        case "finder_shop": "视频号小店"
        case "mini_program": "小程序"
        case "lite_app": "轻应用"
        case "sticker_pack": "表情专辑"
        case "coupon": "卡券"
        case "game": "游戏"
        case "app_share": "应用分享"
        default: nil
        }
    }

    var body: some View {
        if share.isMusicStyle {
            let musicCard = share.asMusicLinkCard
            let cdnFallback: (() -> AnyView)? = post.media.first.map { cover in
                {
                    AnyView(
                        MomentMediaTile(
                            workspace: workspace,
                            post: post,
                            media: cover,
                            presentation: .cardCover,
                            coverOnly: true
                        ) { _ in }
                    )
                }
            }
            MusicCardView(
                card: musicCard,
                interactive: true,
                fallbackCover: cdnFallback,
                onOpenLink: (connected && share.openableURL != nil) ? onOpenLink : nil
            )
            .contextMenu {
                Button {
                    onInspectMusic(musicCard)
                } label: {
                    Label("查看原始内容", systemImage: "doc.text.magnifyingglass")
                }
                Button {
                    ChatClipboard.copy(musicCard.music?.formattedRawContent(card: musicCard) ?? musicCard.headline)
                } label: {
                    Label("复制原始内容", systemImage: "doc.on.doc")
                }
                if let audio = share.playableAudioURL?.absoluteString {
                    Button {
                        ChatClipboard.copy(audio)
                    } label: {
                        Label("复制音频直链", systemImage: "waveform")
                    }
                }
                if let cover = share.coverImageURL?.absoluteString {
                    Button {
                        ChatClipboard.copy(cover)
                    } label: {
                        Label("复制封面链接", systemImage: "photo")
                    }
                }
                if let web = share.openableURL?.absoluteString {
                    Button {
                        ChatClipboard.copy(web)
                    } label: {
                        Label("复制网页链接", systemImage: "link")
                    }
                }
            }
        } else {
            VStack(alignment: .leading, spacing: 5) {
                Button {
                    onOpenLink()
                } label: {
                    HStack(spacing: 10) {
                        cardCoverView
                        VStack(alignment: .leading, spacing: 4) {
                            if let badgeText {
                                HStack(spacing: 4) {
                                    Image(systemName: share.symbolName)
                                        .font(.caption2.weight(.semibold))
                                    Text(badgeText)
                                        .font(.caption2.weight(.semibold))
                                }
                                .foregroundStyle(accentColor)
                            }
                            Text(verbatim: WeChatEmojiDisplay.bundled.render(share.title.isEmpty ? share.fallbackTitle : share.title))
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.primary)
                                .lineLimit(2)
                                .multilineTextAlignment(.leading)
                            if let subtitle = share.subtitle, !subtitle.isEmpty, subtitle != badgeText {
                                Text(verbatim: WeChatEmojiDisplay.bundled.render(subtitle))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(2)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        if share.openableURL != nil {
                            Image(systemName: "arrow.up.right")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(10)
                    .background(accentColor.opacity(0.08), in: RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(.plain)
                .disabled(!connected || share.openableURL == nil)
                .contextMenu {
                    if share.kind == "ting_listen" || share.kind == "ting_category" {
                        Button {
                            onInspectMusic(share.asMusicLinkCard)
                        } label: {
                            Label("查看原始内容", systemImage: "doc.text.magnifyingglass")
                        }
                    }
                    Button {
                        let summary = [share.title, share.subtitle, share.sourceLabel, share.openableURL?.absoluteString]
                            .compactMap { $0 }
                            .filter { !$0.isEmpty }
                            .joined(separator: "\n")
                        ChatClipboard.copy(summary)
                    } label: {
                        Label("复制卡片内容", systemImage: "doc.on.doc")
                    }
                    if let web = share.openableURL?.absoluteString {
                        Button {
                            ChatClipboard.copy(web)
                        } label: {
                            Label("复制链接", systemImage: "link")
                        }
                    }
                    if let cover = share.coverImageURL?.absoluteString {
                        Button {
                            ChatClipboard.copy(cover)
                        } label: {
                            Label("复制封面链接", systemImage: "photo")
                        }
                    }
                }
                Text(verbatim: share.sourceLabel)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private var cardCoverView: some View {
        let corner: CGFloat = share.kind == "finder_card" ? 28 : 8
        if let cover = post.media.first {
            ZStack {
                MomentMediaTile(
                    workspace: workspace,
                    post: post,
                    media: cover,
                    presentation: .cardCover,
                    coverOnly: true
                ) { _ in }
                if share.kind == "channels_mega_video" || share.kind == "stream_video" {
                    Image(systemName: "play.circle.fill")
                        .font(.title3)
                        .foregroundStyle(.white.opacity(0.92))
                        .shadow(radius: 2)
                }
            }
            .frame(width: 58, height: 58)
            .clipShape(RoundedRectangle(cornerRadius: corner))
        } else if let coverURL = share.coverImageURL {
            ZStack {
                MusicArtworkImage(
                    url: coverURL,
                    cornerRadius: corner,
                    size: 58,
                    fallbackSymbol: share.symbolName
                )
                if share.kind == "channels_mega_video" || share.kind == "stream_video" {
                    Image(systemName: "play.circle.fill")
                        .font(.title3)
                        .foregroundStyle(.white.opacity(0.92))
                        .shadow(radius: 2)
                }
            }
        } else {
            Image(systemName: share.symbolName)
                .font(.title3)
                .foregroundStyle(accentColor)
                .frame(width: 58, height: 58)
                .background(accentColor.opacity(0.12), in: RoundedRectangle(cornerRadius: corner))
        }
    }
}

@MainActor
private struct MomentPostActionsMenuContent: View {
    let post: MomentPost
    let account: String
    let connected: Bool
    let busy: Bool
    let deleteLocked: Bool
    var isSticky: Bool = false
    var onToggleSticky: (() -> Void)? = nil
    let onSetPrivacy: (Bool) -> Void
    let onCopyContent: () -> Void
    let onDelete: () -> Void
    var onReport: (() -> Void)? = nil

    private var isOwn: Bool {
        !account.isEmpty && post.publisher.caseInsensitiveCompare(account) == .orderedSame
    }

    private var isRemoteDeleted: Bool { post.remoteDeleted == true }

    var body: some View {
        if isOwn && !isRemoteDeleted && post.deleteAccepted != true {
            if let onToggleSticky {
                Button(action: onToggleSticky) {
                    Label(AppLanguage.text(isSticky ? "取消置顶" : "置顶"), systemImage: isSticky ? "pin.slash" : "pin")
                }
                .disabled(busy || !connected)
            }
            Button {
                onSetPrivacy(true)
            } label: {
                Label(AppLanguage.text("设为私密"), systemImage: "lock")
            }
            .disabled(busy || !connected)
            Button {
                onSetPrivacy(false)
            } label: {
                Label(AppLanguage.text("设为公开"), systemImage: "globe")
            }
            .disabled(busy || !connected)
        }
        if !post.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            Button(action: onCopyContent) {
                Label(AppLanguage.text("复制文案"), systemImage: "doc.on.doc")
            }
        }
        if !isOwn, let onReport {
            Button(role: .destructive, action: onReport) {
                Label(AppLanguage.text("投诉该动态"), systemImage: "exclamationmark.bubble")
            }
        }
        if isRemoteDeleted {
            Button(role: .destructive, action: onDelete) {
                Label(AppLanguage.text("删除"), systemImage: "trash")
            }
            .disabled(busy || !connected)
        } else if isOwn {
            Button(role: .destructive, action: onDelete) {
                Label(AppLanguage.text("删除"), systemImage: "trash")
            }
            .disabled(deleteLocked)
        }
    }
}

@MainActor
@Observable
private final class SnsBgmPreviewPlayer {
    private(set) var playingMusicId: String?
    @ObservationIgnored nonisolated(unsafe) private var player: AVPlayer?
    @ObservationIgnored nonisolated(unsafe) private var endObserver: NSObjectProtocol?

    deinit {
        player?.pause()
        if let observer = endObserver {
            NotificationCenter.default.removeObserver(observer)
        }
    }

    func toggle(musicId: String, url: URL) {
        if playingMusicId == musicId {
            stop()
            return
        }
        stop()
        let playerItem = AVPlayerItem(url: url)
        let avPlayer = AVPlayer(playerItem: playerItem)
        player = avPlayer
        playingMusicId = musicId
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: playerItem,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self, self.playingMusicId == musicId else { return }
                self.stop()
            }
        }
        avPlayer.play()
    }

    func stop() {
        player?.pause()
        player = nil
        playingMusicId = nil
        if let observer = endObserver {
            NotificationCenter.default.removeObserver(observer)
            endObserver = nil
        }
    }
}

@MainActor
private struct MomentsAdvancedToolsSheet: View {
    let workspace: NativeWorkspace
    var onCoverUpdated: ((String?, String?) -> Void)? = nil
    @Environment(\.dismiss) private var dismiss

    @State private var tags: [SnsTagEntryPayload] = []
    @State private var newTagName = ""
    @State private var renamingTag: SnsTagEntryPayload?
    @State private var renameTagDraft = ""
    @State private var deletingTag: SnsTagEntryPayload?
    @State private var editingMembersTag: SnsTagEntryPayload?
    @State private var tagBusy = false

    @State private var withTaUsername = ""
    @State private var withTaSelectedDisplayName = ""
    @State private var showingWithTaPicker = false
    @State private var showWithTaManualInput = false
    @State private var withTaResult: UInt32?
    @State private var withTaItems: [SnsWithTaItemPayload] = []
    @State private var withTaHasMore = false
    @State private var withTaMinFeedId: String?
    @State private var withTaLoading = false

    @State private var bgmQuery = ""
    @State private var bgmItems: [SnsBgmItemPayload] = []
    @State private var bgmTitles: [String] = []
    @State private var bgmLoading = false
    @State private var bgmPreview = SnsBgmPreviewPlayer()

    @State private var objectFeedId = ""
    @State private var coverPhoto: PhotosPickerItem?
    @State private var notice: String?

    var body: some View {
        NavigationStack {
            Form {
                if let notice {
                    Section { Text(notice).font(.footnote).foregroundStyle(.secondary) }
                }

                Section {
                    Toggle(
                        AppLanguage.text("折叠微商/刷屏动态"),
                        isOn: Binding(
                            get: { workspace.momentsFeed.collapseMarketingMoments },
                            set: { workspace.momentsFeed.collapseMarketingMoments = $0 }
                        )
                    )
                } header: {
                    Text(AppLanguage.text("时间线智能整理"))
                } footer: {
                    Text(AppLanguage.text("自动折叠同一好友连续 3 条及以上刷屏，或包含营销关键词的连续 2 条及以上动态。"))
                }

                Section(AppLanguage.text("朋友圈分组标签")) {
                    HStack {
                        TextField(AppLanguage.text("新建分组名称"), text: $newTagName)
                        Button(AppLanguage.text("创建")) {
                            let name = newTagName.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !name.isEmpty else { return }
                            Task {
                                tagBusy = true
                                defer { tagBusy = false }
                                switch await workspace.callMobileFeature("sns_extra_action", params: [
                                    "op": "tag_option",
                                    "op_type": 1,
                                    "tag_name": name,
                                ]) {
                                case .success:
                                    newTagName = ""
                                    await loadTags()
                                    notice = AppLanguage.text("已创建分组标签")
                                case .failure(let err):
                                    notice = MobileFeatureError.friendly(err.message) ?? err.message
                                }
                            }
                        }
                        .buttonStyle(.bordered)
                        .disabled(tagBusy || newTagName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    ForEach(tags) { tag in
                        HStack(spacing: 10) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(tag.tagName)
                                Text("\(tag.members.count) \(AppLanguage.text("人"))")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Menu {
                                Button {
                                    editingMembersTag = tag
                                } label: {
                                    Label(AppLanguage.text("编辑标签成员"), systemImage: "person.2")
                                }
                                Button {
                                    renameTagDraft = tag.tagName
                                    renamingTag = tag
                                } label: {
                                    Label(AppLanguage.text("重命名"), systemImage: "pencil")
                                }
                                Button(role: .destructive) {
                                    deletingTag = tag
                                } label: {
                                    Label(AppLanguage.text("删除"), systemImage: "trash")
                                }
                            } label: {
                                Image(systemName: "ellipsis.circle")
                                    .foregroundStyle(.secondary)
                            }
                            .disabled(tagBusy)
                        }
                    }
                }

                Section(AppLanguage.text("更换朋友圈相册封面")) {
                    PhotosPicker(selection: $coverPhoto, matching: .images) {
                        Label(AppLanguage.text("从相册选择新封面"), systemImage: "photo")
                    }
                }

                Section(AppLanguage.text("与 TA 共同的朋友圈")) {
                    HStack {
                        Button {
                            showingWithTaPicker = true
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: "person.crop.circle")
                                Text(withTaSelectedLabel)
                                    .foregroundStyle(withTaUsername.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? .secondary : .primary)
                                    .lineLimit(1)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .buttonStyle(.plain)

                        Button(AppLanguage.text("查询")) {
                            Task { await loadWithTa(loadMore: false) }
                        }
                        .buttonStyle(.bordered)
                        .disabled(withTaLoading || withTaUsername.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }

                    DisclosureGroup(AppLanguage.text("手动输入好友微信号"), isExpanded: $showWithTaManualInput) {
                        TextField(AppLanguage.text("好友微信号"), text: $withTaUsername)
                            .textInputAutocapitalization(.never)
                            .onChange(of: withTaUsername) { _, _ in
                                withTaSelectedDisplayName = ""
                            }
                    }

                    if withTaLoading && withTaItems.isEmpty {
                        ProgressView(AppLanguage.text("正在查询共同回忆…"))
                    }

                    if let withTaResult {
                        Text("\(AppLanguage.text("共找到共同回忆动态"))：\(withTaResult) \(AppLanguage.text("条"))")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }

                    ForEach(withTaItems) { item in
                        HStack(alignment: .top, spacing: 10) {
                            if let thumbStr = item.thumbUrl, let thumbURL = URL(string: thumbStr) {
                                AsyncImage(url: thumbURL) { phase in
                                    switch phase {
                                    case .success(let image):
                                        image.resizable().scaledToFill()
                                    case .failure:
                                        Color.secondary.opacity(0.15)
                                    default:
                                        ProgressView().controlSize(.small)
                                    }
                                }
                                .frame(width: 52, height: 52)
                                .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                            }
                            VStack(alignment: .leading, spacing: 3) {
                                HStack {
                                    Text(verbatim: item.nickname.isEmpty ? item.username : item.nickname)
                                        .font(.subheadline.weight(.semibold))
                                    Spacer()
                                    if item.createTime > 0 {
                                        Text(verbatim: MomentDisplayPolicy.timestamp(item.createTime))
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                if !item.contentDesc.isEmpty {
                                    Text(verbatim: WeChatEmojiDisplay.bundled.render(item.contentDesc))
                                        .font(.caption)
                                        .foregroundStyle(.primary)
                                        .lineLimit(3)
                                } else {
                                    Text(AppLanguage.text("图片/视频动态"))
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .padding(.vertical, 2)
                    }

                    if withTaHasMore, let minFeedId = withTaMinFeedId, UInt64(minFeedId) != nil {
                        Button {
                            Task { await loadWithTa(loadMore: true) }
                        } label: {
                            HStack {
                                Spacer()
                                if withTaLoading {
                                    ProgressView().controlSize(.small)
                                } else {
                                    Text(AppLanguage.text("加载更多"))
                                }
                                Spacer()
                            }
                        }
                        .disabled(withTaLoading)
                    }
                }

                Section(AppLanguage.text("发圈 BGM 配乐搜索")) {
                    HStack {
                        TextField(AppLanguage.text("输入歌曲名或关键字"), text: $bgmQuery)
                        Button(AppLanguage.text("搜索")) {
                            Task { await searchBgm() }
                        }
                        .buttonStyle(.bordered)
                        .disabled(bgmLoading || bgmQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    if bgmLoading {
                        ProgressView(AppLanguage.text("正在搜索配乐…"))
                    } else if !bgmItems.isEmpty {
                        ForEach(bgmItems) { item in
                            let isPlaying = bgmPreview.playingMusicId == item.id
                            HStack(spacing: 10) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(item.songName.isEmpty ? item.musicId : item.songName)
                                        .font(.subheadline.weight(.medium))
                                        .lineLimit(1)
                                    if !item.singerName.isEmpty {
                                        Text(item.singerName)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                                Spacer()
                                if let musicUrl = item.musicUrl, let audioURL = URL(string: musicUrl) {
                                    Button {
                                        bgmPreview.toggle(musicId: item.id, url: audioURL)
                                    } label: {
                                        Image(systemName: isPlaying ? "stop.circle.fill" : "play.circle.fill")
                                            .font(.title3)
                                            .foregroundStyle(isPlaying ? Color.red : Color.accentColor)
                                    }
                                    .buttonStyle(.borderless)
                                    .accessibilityLabel(AppLanguage.text(isPlaying ? "停止试听" : "试听"))

                                    Button {
                                        ChatClipboard.copy(musicUrl)
                                        notice = AppLanguage.text("已复制配乐链接")
                                    } label: {
                                        Image(systemName: "doc.on.doc")
                                            .font(.subheadline)
                                            .foregroundStyle(.secondary)
                                    }
                                    .buttonStyle(.borderless)
                                    .accessibilityLabel(AppLanguage.text("复制链接"))
                                }
                            }
                            .padding(.vertical, 2)
                        }
                    } else {
                        ForEach(Array(bgmTitles.enumerated()), id: \.offset) { _, t in
                            Text(t).font(.subheadline)
                        }
                    }
                }

                Section(AppLanguage.text("单条动态权限")) {
                    TextField(AppLanguage.text("动态 Feed ID（十进制数字）"), text: $objectFeedId)
                        .keyboardType(.numberPad)
                    Button(AppLanguage.text("设为仅自己可见（私密）")) {
                        setObjectOp(2)
                    }
                    .disabled(UInt64(objectFeedId) == nil)
                    Button(AppLanguage.text("恢复公开可见")) {
                        setObjectOp(3)
                    }
                    .disabled(UInt64(objectFeedId) == nil)
                }
            }
            .navigationTitle(AppLanguage.text("朋友圈扩展工具"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) {
                        bgmPreview.stop()
                        dismiss()
                    }
                }
            }
            .sheet(item: $editingMembersTag) { tag in
                SnsTagMembersPickerSheet(workspace: workspace, tag: tag) { nextMembers in
                    await saveTagMembers(tag: tag, nextMembers: nextMembers)
                }
            }
            .sheet(isPresented: $showingWithTaPicker) {
                SnsWithTaFriendPickerSheet(workspace: workspace) { chosenId, chosenName in
                    withTaUsername = chosenId
                    withTaSelectedDisplayName = chosenName
                    Task { await loadWithTa(loadMore: false) }
                }
            }
            .alert(
                AppLanguage.text("重命名分组标签"),
                isPresented: Binding(get: { renamingTag != nil }, set: { if !$0 { renamingTag = nil } })
            ) {
                TextField(AppLanguage.text("分组名称"), text: $renameTagDraft)
                Button(AppLanguage.text("保存")) {
                    guard let tag = renamingTag else { return }
                    let trimmed = renameTagDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                    renamingTag = nil
                    guard !trimmed.isEmpty else { return }
                    Task { await renameTag(tag, to: trimmed) }
                }
                Button(AppLanguage.text("取消"), role: .cancel) { renamingTag = nil }
            }
            .confirmationDialog(
                AppLanguage.text("确认删除该分组标签？"),
                isPresented: Binding(get: { deletingTag != nil }, set: { if !$0 { deletingTag = nil } }),
                titleVisibility: .visible
            ) {
                Button(AppLanguage.text("删除标签"), role: .destructive) {
                    guard let tag = deletingTag else { return }
                    deletingTag = nil
                    Task { await deleteTag(tag) }
                }
                Button(AppLanguage.text("取消"), role: .cancel) { deletingTag = nil }
            } message: {
                if let tag = deletingTag {
                    Text(tag.tagName)
                }
            }
            .onChange(of: coverPhoto) { _, item in
                guard let item else { return }
                coverPhoto = nil
                Task {
                    guard let data = try? await item.loadTransferable(type: Data.self),
                          let jpeg = resizeMomentCoverJPEG(from: data),
                          let previewImage = UIImage(data: jpeg) else { return }
                    switch await workspace.callMobileFeature("sns_extra_action", params: [
                        "op": "update_cover",
                        "cover_base64": jpeg.base64EncodedString(),
                    ]) {
                    case .success(let reply):
                        workspace.momentsFeed.ownCoverLocalImage = previewImage
                        onCoverUpdated?(reply.snsExtra?.coverUrl, reply.snsExtra?.coverObjectId)
                        notice = AppLanguage.text("已更换朋友圈相册封面")
                    case .failure(let err):
                        notice = MobileFeatureError.friendly(err.message) ?? err.message
                    }
                }
            }
            .onDisappear { bgmPreview.stop() }
            .task { await loadTags() }
        }
    }

    private var withTaSelectedLabel: String {
        let trimmed = withTaUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return AppLanguage.text("选择好友…") }
        if !withTaSelectedDisplayName.isEmpty { return withTaSelectedDisplayName }
        return workspace.messageInboxForDisplay?.currentTitle(
            .init(id: trimmed, title: trimmed, symbol: "person.fill", tint: 0, group: false)
        ) ?? trimmed
    }

    private func loadTags() async {
        if case .success(let r) = await workspace.callMobileFeature("sns_extra_action", params: ["op": "tag_list"]) {
            tags = r.snsExtra?.tags ?? []
        }
    }

    private func renameTag(_ tag: SnsTagEntryPayload, to newName: String) async {
        tagBusy = true
        defer { tagBusy = false }
        switch await workspace.callMobileFeature("sns_extra_action", params: [
            "op": "tag_option",
            "op_type": 4,
            "tag_id": tag.tagId,
            "tag_name": newName,
        ]) {
        case .success:
            await loadTags()
            notice = AppLanguage.text("已重命名分组标签")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func deleteTag(_ tag: SnsTagEntryPayload) async {
        tagBusy = true
        defer { tagBusy = false }
        switch await workspace.callMobileFeature("sns_extra_action", params: [
            "op": "tag_option",
            "op_type": 2,
            "tag_id": tag.tagId,
            "tag_name": tag.tagName,
        ]) {
        case .success:
            await loadTags()
            notice = AppLanguage.text("已删除分组标签")
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func saveTagMembers(tag: SnsTagEntryPayload, nextMembers: Set<String>) async {
        let original = Set(tag.members)
        let added = Array(nextMembers.subtracting(original)).sorted()
        let removed = Array(original.subtracting(nextMembers)).sorted()
        guard !added.isEmpty || !removed.isEmpty else { return }
        tagBusy = true
        defer { tagBusy = false }
        if !added.isEmpty {
            if case .failure(let err) = await workspace.callMobileFeature("sns_extra_action", params: [
                "op": "tag_members",
                "op_type": 1,
                "tag_id": tag.tagId,
                "tag_name": tag.tagName,
                "members": added,
            ]) {
                notice = MobileFeatureError.friendly(err.message) ?? err.message
                return
            }
        }
        if !removed.isEmpty {
            if case .failure(let err) = await workspace.callMobileFeature("sns_extra_action", params: [
                "op": "tag_members",
                "op_type": 2,
                "tag_id": tag.tagId,
                "tag_name": tag.tagName,
                "members": removed,
            ]) {
                notice = MobileFeatureError.friendly(err.message) ?? err.message
                await loadTags()
                return
            }
        }
        await loadTags()
        notice = AppLanguage.text("已更新标签成员")
    }

    private func loadWithTa(loadMore: Bool) async {
        let u = withTaUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !u.isEmpty, !withTaLoading else { return }
        var params: [String: Any] = [
            "op": "with_ta",
            "username": u,
        ]
        if loadMore {
            guard let minStr = withTaMinFeedId, let cursor = UInt64(minStr), cursor > 0 else { return }
            params["max_feed_id"] = cursor
        }
        withTaLoading = true
        defer { withTaLoading = false }
        switch await workspace.callMobileFeature("sns_extra_action", params: params) {
        case .success(let r):
            let extra = r.snsExtra
            let fetched = extra?.withTaItems ?? []
            if loadMore {
                let existingIDs = Set(withTaItems.map(\.id))
                withTaItems.append(contentsOf: fetched.filter { !existingIDs.contains($0.id) })
                withTaResult = UInt32(withTaItems.count)
            } else {
                withTaItems = fetched
                withTaResult = extra?.withTaCount ?? UInt32(fetched.count)
            }
            withTaHasMore = extra?.withTaHasMore ?? false
            withTaMinFeedId = extra?.withTaMinFeedId
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func searchBgm() async {
        let q = bgmQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, !bgmLoading else { return }
        bgmLoading = true
        defer { bgmLoading = false }
        bgmPreview.stop()
        switch await workspace.callMobileFeature("sns_extra_action", params: [
            "op": "bgm_search",
            "query": q,
        ]) {
        case .success(let r):
            bgmItems = r.snsExtra?.bgmItems ?? []
            bgmTitles = r.snsExtra?.bgmTitles ?? []
        case .failure(let err):
            notice = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }



    private func setObjectOp(_ opType: UInt32) {
        guard let fid = UInt64(objectFeedId) else { return }
        Task {
            switch await workspace.callMobileFeature("sns_extra_action", params: [
                "op": "object_op",
                "feed_id": fid,
                "op_type": opType,
            ]) {
            case .success: notice = AppLanguage.text("已更新动态可见权限")
            case .failure(let err): notice = MobileFeatureError.friendly(err.message) ?? err.message
            }
        }
    }
}

@MainActor
private struct SnsTagMembersPickerSheet: View {
    let workspace: NativeWorkspace
    let tag: SnsTagEntryPayload
    let onSave: (Set<String>) async -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var selected: Set<String>
    @State private var saving = false

    init(workspace: NativeWorkspace, tag: SnsTagEntryPayload, onSave: @escaping (Set<String>) async -> Void) {
        self.workspace = workspace
        self.tag = tag
        self.onSave = onSave
        _selected = State(initialValue: Set(tag.members))
    }

    private var store: DemoStore? { workspace.messageInboxForDisplay }

    private var candidates: [Chat] {
        var list = store?.directContactsForPicker(query) ?? []
        let known = Set(list.map(\.id))
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        for memberId in tag.members where !known.contains(memberId) {
            let label = store?.currentTitle(.init(id: memberId, title: memberId, symbol: "person.fill", tint: 0, group: false)) ?? memberId
            if q.isEmpty || label.localizedStandardContains(q) || memberId.localizedStandardContains(q) {
                list.append(.init(id: memberId, title: label, symbol: "person.fill", tint: 0, group: false))
            }
        }
        return list
    }

    var body: some View {
        NavigationStack {
            List {
                if candidates.isEmpty {
                    ContentUnavailableView(AppLanguage.text("没有可选好友"), systemImage: "person.2")
                } else {
                    ForEach(candidates) { chat in
                        let isSelected = selected.contains(chat.id)
                        Button {
                            if isSelected { selected.remove(chat.id) } else { selected.insert(chat.id) }
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(isSelected ? Color.accentColor : .secondary)
                                Avatar(chat: chat, size: 34, store: store, workspace: workspace)
                                Text(store?.currentTitle(chat) ?? chat.title)
                                    .foregroundStyle(.primary)
                                    .lineLimit(1)
                                Spacer()
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .searchable(text: $query, prompt: AppLanguage.text("搜索好友"))
            .navigationTitle("\(tag.tagName) · \(AppLanguage.text("标签成员"))")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                        .disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("保存")) {
                        saving = true
                        Task {
                            await onSave(selected)
                            saving = false
                            dismiss()
                        }
                    }
                    .disabled(saving)
                }
            }
        }
    }
}

@MainActor
private struct SnsWithTaFriendPickerSheet: View {
    let workspace: NativeWorkspace
    let onSelect: (String, String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    private var store: DemoStore? { workspace.messageInboxForDisplay }

    var body: some View {
        let contacts = store?.directContactsForPicker(query) ?? []
        NavigationStack {
            List {
                if contacts.isEmpty {
                    ContentUnavailableView(AppLanguage.text("没有可选好友"), systemImage: "person.2")
                } else {
                    ForEach(contacts) { chat in
                        let title = store?.currentTitle(chat) ?? chat.title
                        Button {
                            dismiss()
                            onSelect(chat.id, title)
                        } label: {
                            HStack(spacing: 10) {
                                Avatar(chat: chat, size: 34, store: store, workspace: workspace)
                                Text(title)
                                    .foregroundStyle(.primary)
                                    .lineLimit(1)
                                Spacer()
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .searchable(text: $query, prompt: AppLanguage.text("搜索好友"))
            .navigationTitle(AppLanguage.text("选择好友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }
}
