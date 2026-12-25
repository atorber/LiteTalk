import CryptoKit
import Foundation
import os
#if canImport(ImageIO) && canImport(UniformTypeIdentifiers)
import ImageIO
import UniformTypeIdentifiers
#endif
#if canImport(AudioToolbox)
import AudioToolbox
#endif
#if os(iOS)
import CoreImage
#endif
#if canImport(AVFoundation)
import AVFoundation
#endif
#if canImport(AVKit)
import AVKit
#endif
#if canImport(Network)
import Network
#endif
#if canImport(Photos)
import Photos
#endif
#if canImport(SwiftUI) && canImport(WebKit)
import Observation
import SwiftUI
import WebKit
#endif
#if canImport(UIKit)
import Combine
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif
#if canImport(CoreLocation)
import CoreLocation
#endif
#if canImport(MapKit)
import MapKit
#endif

/// Official WeChat Mini Program scene codes.
public enum MiniProgramScene: UInt32, Codable, Sendable, Equatable {
    case discoveryRecent = 1001
    case topSearch = 1005
    case discoverySearch = 1006
    case singleChatCard = 1007
    case groupChatCard = 1008
    case qrScan = 1011
    case appShare = 1036
    case groupCardWithShareTicket = 1044
    case momentsCard = 1154
    case momentsFeed = 1155

    public var label: String {
        switch self {
        case .discoveryRecent: "发现/最近使用"
        case .topSearch: "顶部搜索"
        case .discoverySearch: "发现搜索"
        case .singleChatCard: "单聊卡片"
        case .groupChatCard: "群聊卡片"
        case .qrScan: "扫码"
        case .appShare: "应用分享"
        case .groupCardWithShareTicket: "群聊分享卡片"
        case .momentsCard: "朋友圈卡片"
        case .momentsFeed: "朋友圈"
        }
    }
}

public struct MiniProgramReferrerInfo: Codable, Equatable, Sendable {
    public var appId: String?
    public var extraData: [String: String]?

    public init(appId: String? = nil, extraData: [String: String]? = nil) {
        self.appId = appId
        self.extraData = extraData
    }
}

/// Complete launch context carried from WeChat chat/moments cards or manual launcher into the Mini Program runner.
public struct MiniProgramLaunchInfo: Codable, Equatable, Identifiable, Sendable {
    public var id: String {
        let base = appId.isEmpty ? (username ?? shortLink ?? "unknown") : appId
        return "\(base)::\(pagePath ?? "")::\(scene)"
    }

    public var appId: String
    public var username: String?
    public var pagePath: String?
    public var query: [String: String]
    public var scene: UInt32
    public var shareTicket: String?
    public var version: UInt32?
    public var versionType: UInt32
    public var title: String?
    public var sourceDisplayName: String?
    public var description: String?
    public var iconUrl: String?
    public var coverUrl: String?
    public var webUrl: String?
    public var referrerInfo: MiniProgramReferrerInfo?
    public var chatPeerId: String?
    public var accountUsername: String?
    public var accountDisplayName: String?
    public var localWxapkgBase64: String?
    public var isBuiltInDemo: Bool
    public var shortLink: String?

    public init(
        appId: String = "",
        username: String? = nil,
        pagePath: String? = nil,
        query: [String: String] = [:],
        scene: UInt32 = MiniProgramScene.discoveryRecent.rawValue,
        shareTicket: String? = nil,
        version: UInt32? = nil,
        versionType: UInt32 = 0,
        title: String? = nil,
        sourceDisplayName: String? = nil,
        description: String? = nil,
        iconUrl: String? = nil,
        coverUrl: String? = nil,
        webUrl: String? = nil,
        referrerInfo: MiniProgramReferrerInfo? = nil,
        chatPeerId: String? = nil,
        accountUsername: String? = nil,
        accountDisplayName: String? = nil,
        localWxapkgBase64: String? = nil,
        isBuiltInDemo: Bool = false,
        shortLink: String? = nil
    ) {
        self.appId = appId
        self.username = username
        self.pagePath = pagePath
        self.query = query
        self.scene = scene
        self.shareTicket = shareTicket
        self.version = version
        self.versionType = versionType
        self.title = title
        self.sourceDisplayName = sourceDisplayName
        self.description = description
        self.iconUrl = iconUrl
        self.coverUrl = coverUrl
        self.webUrl = webUrl
        self.referrerInfo = referrerInfo
        self.chatPeerId = chatPeerId
        self.accountUsername = accountUsername
        self.accountDisplayName = accountDisplayName
        self.localWxapkgBase64 = localWxapkgBase64
        self.isBuiltInDemo = isBuiltInDemo
        self.shortLink = shortLink
    }

    public var displayTitle: String {
        if let title, !title.isEmpty { return title }
        if let sourceDisplayName, !sourceDisplayName.isEmpty { return sourceDisplayName }
        if !appId.isEmpty { return appId }
        return username ?? "微信小程序"
    }

    public var sceneDescription: String {
        MiniProgramScene(rawValue: scene)?.label ?? "场景 \(scene)"
    }
}

public struct MiniProgramWindowConfig: Codable, Equatable, Sendable {
    public var navigationBarTitleText: String?
    public var navigationBarBackgroundColor: String?
    public var navigationBarTextStyle: String?
    public var navigationStyle: String?
    public var backgroundColor: String?
}

public struct MiniProgramTabBarItem: Codable, Equatable, Sendable, Identifiable {
    public var id: String { pagePath + ":" + text }
    public var pagePath: String
    public var text: String
    public var iconData: String?
    public var selectedIconData: String?
    public var iconPath: String?
    public var selectedIconPath: String?
}

public struct MiniProgramTabBarConfig: Codable, Equatable, Sendable {
    public var custom: Bool?
    public var color: String?
    public var selectedColor: String?
    public var backgroundColor: String?
    public var list: [MiniProgramTabBarItem]

    public init(custom: Bool? = nil, color: String? = nil, selectedColor: String? = nil, backgroundColor: String? = nil, list: [MiniProgramTabBarItem] = []) {
        self.custom = custom
        self.color = color
        self.selectedColor = selectedColor
        self.backgroundColor = backgroundColor
        self.list = list
    }
}

public struct MiniProgramAppConfig: Codable, Equatable, Sendable {
    public var entryPagePath: String?
    public var pages: [String]?
    public var tabBar: MiniProgramTabBarConfig?

    public init(entryPagePath: String? = nil, pages: [String]? = nil, tabBar: MiniProgramTabBarConfig? = nil) {
        self.entryPagePath = entryPagePath
        self.pages = pages
        self.tabBar = tabBar
    }
}

extension MiniProgramLaunchInfo {
    // Keep the real account ID for native session checks. Storage for a local
    // package, a demo or a trial must never read a public release's grants.
    var storageAccount: String? {
        let owner = accountUsername ?? "offline"
        if isBuiltInDemo { return "demo:\(owner)" }
        if let localWxapkgBase64 {
            let hash = SHA256.hash(data: Data(localWxapkgBase64.utf8))
            return "local:\(hash.map { String(format: "%02x", $0) }.joined()):\(owner)"
        }
        if versionType != 0 { return "trial:\(versionType):\(owner)" }
        return accountUsername
    }
}

public struct MiniProgramMetadata: Codable, Equatable, Sendable {
    public var appId: String
    public var username: String
    public var nickname: String
    public var iconUrl: String
    public var signature: String
    public var appVersion: UInt32
    // Optional for legacy cached metadata. Missing lists do not grant network access.
    public var requestDomains: [String]?
    public var wsRequestDomains: [String]?
    public var uploadDomains: [String]?
    public var downloadDomains: [String]?
    public var bizDomains: [String]?
    public var tcpDomains: [String]?
    public var udpDomains: [String]?
    public var openUrlDomains: [String]?
    public var stablePassThroughInfoJson: String?

    public init(appId: String = "", username: String = "", nickname: String = "", iconUrl: String = "", signature: String = "", appVersion: UInt32 = 0) {
        self.appId = appId
        self.username = username
        self.nickname = nickname
        self.iconUrl = iconUrl
        self.signature = signature
        self.appVersion = appVersion
    }
}

public struct MiniProgramSessionHandle: Codable, Equatable, Sendable {
    public var sessionId: String
    public var bootUrl: String
    public var launchInfo: MiniProgramLaunchInfo
    public var metadata: MiniProgramMetadata
    public var appConfig: MiniProgramAppConfig

    public init(sessionId: String, bootUrl: String, launchInfo: MiniProgramLaunchInfo, metadata: MiniProgramMetadata, appConfig: MiniProgramAppConfig) {
        self.sessionId = sessionId
        self.bootUrl = bootUrl
        self.launchInfo = launchInfo
        self.metadata = metadata
        self.appConfig = appConfig
    }
}

/// Only temporary interruptions of a local read may be retried. Never
/// replay a bridge operation or silently switch to another account session.
public enum MiniProgramAssetError: LocalizedError, Sendable {
    case interrupted, sessionEnded, invalidReply

    public var errorDescription: String? {
        switch self {
        case .interrupted: return "小程序资源暂不可用，请等微信会话恢复后重试。"
        case .sessionEnded: return "小程序会话已失效，请重试以重新打开。"
        case .invalidReply: return "小程序资源返回格式异常，请重新打开。"
        }
    }
}

public struct MiniProgramAssetPayload: Codable, Equatable, Sendable {
    public var mime: String
    public var bodyBase64: String

    public init(mime: String, bodyBase64: String) {
        self.mime = mime
        self.bodyBase64 = bodyBase64
    }
}

public struct MiniProgramBridgeResult: Codable, Equatable, Sendable {
    public var ok: Bool
    public var resultJSON: String
    public var error: String?

    public init(ok: Bool, resultJSON: String, error: String? = nil) {
        self.ok = ok
        self.resultJSON = resultJSON
        self.error = error
    }
}

/// A displayed or scanned QR code is not a payment confirmation. Only a
/// matching terminal reply from the host is forwarded to the app.
enum MiniProgramPaymentPoll: Equatable {
    case waiting, scanned, expired, cancelled, unavailable
    case confirmed(String?)

    init(_ response: MiniProgramBridgeResult) {
        guard response.ok, let obj = try? JSONSerialization.jsonObject(with: Data(response.resultJSON.utf8)) as? [String: Any],
              let number = obj["retCode"] as? NSNumber, let code = Int(number.stringValue), code >= 0,
              let status = obj["status"] as? String, obj["error"] == nil else {
            self = .unavailable
            return
        }
        switch (status, code) {
        case ("paid", 405): self = .confirmed((obj["transitiveData"] as? String).flatMap { $0.isEmpty ? nil : $0 })
        case ("scanned", 404): self = .scanned
        case ("expired", 402): self = .expired
        case ("cancelled", 403): self = .cancelled
        case ("waiting", _) where !(402...405).contains(code): self = .waiting
        default: self = .unavailable
        }
    }
}

public struct MiniProgramUsageItem: Codable, Equatable, Identifiable, Sendable {
    public var id: String { !username.isEmpty ? "\(username):\(versionType)" : "\(appId):\(versionType)" }
    public var username: String
    public var appId: String
    public var updateTime: UInt32
    public var versionType: UInt32
    public var appVersion: UInt32
    public var isStar: Bool
    public var nickname: String
    public var iconUrl: String

    public var displayName: String {
        if !nickname.isEmpty { return nickname }
        if !appId.isEmpty { return appId }
        return username
    }

    public init(
        username: String,
        appId: String,
        updateTime: UInt32,
        versionType: UInt32,
        appVersion: UInt32,
        isStar: Bool,
        nickname: String = "",
        iconUrl: String = ""
    ) {
        self.username = username
        self.appId = appId
        self.updateTime = updateTime
        self.versionType = versionType
        self.appVersion = appVersion
        self.isStar = isStar
        self.nickname = nickname
        self.iconUrl = iconUrl
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        username = try c.decodeIfPresent(String.self, forKey: .username) ?? ""
        appId = try c.decodeIfPresent(String.self, forKey: .appId) ?? ""
        updateTime = try c.decodeIfPresent(UInt32.self, forKey: .updateTime) ?? 0
        versionType = try c.decodeIfPresent(UInt32.self, forKey: .versionType) ?? 0
        appVersion = try c.decodeIfPresent(UInt32.self, forKey: .appVersion) ?? 0
        isStar = try c.decodeIfPresent(Bool.self, forKey: .isStar) ?? false
        nickname = try c.decodeIfPresent(String.self, forKey: .nickname) ?? ""
        iconUrl = try c.decodeIfPresent(String.self, forKey: .iconUrl) ?? ""
    }
}

public struct MiniProgramSearchItem: Codable, Equatable, Identifiable, Sendable {
    public var id: String {
        if !appId.isEmpty { return appId }
        if !username.isEmpty { return username }
        return "\(nickname):\(pagePath)"
    }

    public var appId: String
    public var username: String
    public var nickname: String
    public var iconUrl: String
    public var description: String
    public var pagePath: String
    public var category: String
    public var score: String
    public var appVersion: UInt32
    public var sourceTag: String

    public var displayName: String {
        if !nickname.isEmpty { return nickname }
        if !appId.isEmpty { return appId }
        return username
    }

    public init(
        appId: String = "",
        username: String = "",
        nickname: String = "",
        iconUrl: String = "",
        description: String = "",
        pagePath: String = "",
        category: String = "",
        score: String = "",
        appVersion: UInt32 = 0,
        sourceTag: String = ""
    ) {
        self.appId = appId
        self.username = username
        self.nickname = nickname
        self.iconUrl = iconUrl
        self.description = description
        self.pagePath = pagePath
        self.category = category
        self.score = score
        self.appVersion = appVersion
        self.sourceTag = sourceTag
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        appId = try c.decodeIfPresent(String.self, forKey: .appId) ?? ""
        username = try c.decodeIfPresent(String.self, forKey: .username) ?? ""
        nickname = try c.decodeIfPresent(String.self, forKey: .nickname) ?? ""
        iconUrl = try c.decodeIfPresent(String.self, forKey: .iconUrl) ?? ""
        description = try c.decodeIfPresent(String.self, forKey: .description) ?? ""
        pagePath = try c.decodeIfPresent(String.self, forKey: .pagePath) ?? ""
        category = try c.decodeIfPresent(String.self, forKey: .category) ?? ""
        score = try c.decodeIfPresent(String.self, forKey: .score) ?? ""
        appVersion = try c.decodeIfPresent(UInt32.self, forKey: .appVersion) ?? 0
        sourceTag = try c.decodeIfPresent(String.self, forKey: .sourceTag) ?? ""
    }
}

/// Circular Mini Program icon view with clean fallback monogram/glyph.
public struct MiniProgramAppIconView: View {
    public let iconUrl: String?
    public let fallbackName: String
    public let size: CGFloat

    public init(iconUrl: String?, fallbackName: String, size: CGFloat = 48) {
        self.iconUrl = iconUrl
        self.fallbackName = fallbackName
        self.size = size
    }

    private var validURL: URL? {
        guard let raw = iconUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty,
              let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            return nil
        }
        return url
    }

    public var body: some View {
        Group {
            if let validURL {
                AsyncImage(url: validURL) { phase in
                    switch phase {
                    case .success(let image):
                        image
                            .resizable()
                            .scaledToFill()
                    default:
                        fallbackView
                    }
                }
            } else {
                fallbackView
            }
        }
        .frame(width: size, height: size)
        .background(adaptiveIconBackdrop)
        .clipShape(Circle())
        .overlay(
            Circle()
                .stroke(Color.primary.opacity(0.08), lineWidth: 0.5)
        )
    }

    private var adaptiveIconBackdrop: Color {
        #if canImport(UIKit)
        Color(uiColor: .secondarySystemBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .controlBackgroundColor)
        #else
        Color.gray.opacity(0.15)
        #endif
    }

    private var fallbackView: some View {
        let trimmed = fallbackName.trimmingCharacters(in: .whitespacesAndNewlines)
        let first = trimmed.first.map(String.init) ?? ""
        return ZStack {
            Circle()
                .fill(Color(red: 0.92, green: 0.95, blue: 0.98))
            if !first.isEmpty && !trimmed.hasPrefix("wx") && !trimmed.hasPrefix("gh_") {
                Text(first)
                    .font(.system(size: max(10, size * 0.42), weight: .semibold))
                    .foregroundStyle(Color(red: 0.25, green: 0.45, blue: 0.72))
            } else {
                Image(systemName: "link.circle.fill")
                    .font(.system(size: max(12, size * 0.5)))
                    .foregroundStyle(Color(red: 0.35, green: 0.42, blue: 0.80))
            }
        }
    }
}

public enum MiniProgramPolicy {
    public static let urlScheme = "wxapp"

    /// Deterministic storage UUID isolating each WeChat account + Mini Program AppID.
    public static func dataStoreUUID(account: String?, appId: String) -> UUID {
        let seed = "xiaomei.miniprogram.account:\(account ?? "offline"):\(appId)"
        let digest = SHA256.hash(data: Data(seed.utf8))
        var bytes = Array(digest.prefix(16))
        bytes[6] = (bytes[6] & 0x0F) | 0x50
        bytes[8] = (bytes[8] & 0x3F) | 0x80
        return UUID(uuid: (
            bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7],
            bytes[8], bytes[9], bytes[10], bytes[11], bytes[12], bytes[13], bytes[14], bytes[15]
        ))
    }

    public static func serviceReferer(appId: String, version: UInt32 = 0) -> String {
        "https://servicewechat.com/\(appId)/\(version)/page-frame.html"
    }

    public static func normalizeRoute(_ raw: String) -> String {
        let base = raw.split(separator: "?").first.map(String.init) ?? raw
        var cleaned = base.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.hasPrefix("./") { cleaned.removeFirst(2) }
        if cleaned.hasPrefix("/") { cleaned.removeFirst(1) }
        if cleaned.hasSuffix(".html") { cleaned.removeLast(5) }
        return cleaned
    }

    /// Resolve relative (`./`, `../`) or absolute (`/`) Mini Program route URLs while preserving query strings.
    public static func resolveRouteURL(_ raw: String, relativeTo currentRoute: String?) -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return trimmed }
        let parts = trimmed.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        var pathPart = String(parts[0]).trimmingCharacters(in: .whitespacesAndNewlines)
        let queryPart = parts.count > 1 ? String(parts[1]) : nil

        var segments: [String]
        if pathPart.hasPrefix("/") {
            pathPart.removeFirst()
            segments = pathPart.split(separator: "/").map(String.init)
        } else if (pathPart.hasPrefix("./") || pathPart.hasPrefix("../")),
                  let currentRoute, !currentRoute.isEmpty {
            let curNorm = normalizeRoute(currentRoute)
            var baseSegments = curNorm.split(separator: "/").map(String.init)
            if !baseSegments.isEmpty {
                baseSegments.removeLast()
            }
            segments = baseSegments + pathPart.split(separator: "/").map(String.init)
        } else {
            if pathPart.hasPrefix("./") { pathPart.removeFirst(2) }
            segments = pathPart.split(separator: "/").map(String.init)
        }

        var resolved: [String] = []
        for seg in segments {
            if seg.isEmpty || seg == "." { continue }
            if seg == ".." {
                if !resolved.isEmpty { resolved.removeLast() }
            } else {
                resolved.append(seg)
            }
        }
        var joined = resolved.joined(separator: "/")
        if joined.hasSuffix(".html") {
            joined.removeLast(5)
        }
        if let queryPart {
            return "\(joined)?\(queryPart)"
        }
        return joined
    }

    /// Parse an embedded `<web-view>` URL, percent-encoding unescaped characters while preserving existing `%XX` escapes.
    public static func parseEmbeddedWebViewURL(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        if let url = URL(string: trimmed), let scheme = url.scheme, !scheme.isEmpty {
            return url
        }
        let allowedBytes = Set("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#[]@!$&'()*+,;=%".utf8)
        let bytes = Array(trimmed.utf8)
        var encoded = String()
        encoded.reserveCapacity(bytes.count)
        var i = 0
        while i < bytes.count {
            let b = bytes[i]
            if b == 0x25 /* % */ {
                if i + 2 < bytes.count,
                   isHexASCII(bytes[i + 1]),
                   isHexASCII(bytes[i + 2]) {
                    encoded.append("%")
                    encoded.append(Character(UnicodeScalar(bytes[i + 1])))
                    encoded.append(Character(UnicodeScalar(bytes[i + 2])))
                    i += 3
                    continue
                }
                encoded.append("%25")
                i += 1
                continue
            }
            if allowedBytes.contains(b) {
                encoded.append(Character(UnicodeScalar(b)))
            } else {
                encoded.append(String(format: "%%%02X", b))
            }
            i += 1
        }
        return URL(string: encoded)
    }

    private static func isHexASCII(_ b: UInt8) -> Bool {
        (b >= 0x30 && b <= 0x39) || (b >= 0x41 && b <= 0x46) || (b >= 0x61 && b <= 0x66)
    }
}

/// Self-contained offline demo assets so the Mini Program runner works even without an active WeChat connection.
public enum MiniProgramBuiltInDemo {
    public static let appConfig = MiniProgramAppConfig(
        entryPagePath: "pages/index/index.html",
        pages: ["pages/index/index", "pages/detail/index"],
        tabBar: MiniProgramTabBarConfig(
            color: "#666666",
            selectedColor: "#07c160",
            backgroundColor: "#ffffff",
            list: [
                MiniProgramTabBarItem(pagePath: "pages/index/index.html", text: "首页"),
                MiniProgramTabBarItem(pagePath: "pages/detail/index.html", text: "参数")
            ]
        )
    )

    public static func bootHTML(for launch: MiniProgramLaunchInfo) -> String {
        let route = MiniProgramPolicy.normalizeRoute(launch.pagePath ?? "pages/index/index")
        let effectiveRoute = route.isEmpty ? "pages/index/index" : route
        let launchDict: [String: Any] = [
            "appId": launch.appId.isEmpty ? "wx_litetalk_demo" : launch.appId,
            "username": launch.username ?? "",
            "resolvedRoute": effectiveRoute,
            "pagePath": launch.pagePath ?? "",
            "query": launch.query,
            "scene": launch.scene,
            "shareTicket": launch.shareTicket ?? "",
            "title": launch.displayTitle,
            "sourceDisplayName": launch.sourceDisplayName ?? "",
            "chatPeerId": launch.chatPeerId ?? ""
        ]
        let accountDict: [String: Any] = [
            "accountUsername": launch.accountUsername ?? "offline",
            "accountDisplayName": launch.accountDisplayName ?? "离线演示"
        ]
        let launchJsonData = (try? JSONSerialization.data(withJSONObject: launchDict)) ?? Data("{}".utf8)
        let accountJsonData = (try? JSONSerialization.data(withJSONObject: accountDict)) ?? Data("{}".utf8)
        let launchJson = (String(data: launchJsonData, encoding: .utf8) ?? "{}").replacingOccurrences(of: "<", with: #"\u003C"#)
        let accountJson = (String(data: accountJsonData, encoding: .utf8) ?? "{}").replacingOccurrences(of: "<", with: #"\u003C"#)

        return """
        <!DOCTYPE html>
        <html lang="zh-CN">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
        <style>
        *{box-sizing:border-box;-webkit-tap-highlight-color:transparent;}
        body{margin:0;padding:16px;font-family:-apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif;background:#f6f7f9;color:#191919;}
        .card{background:#fff;border-radius:14px;padding:16px;margin-bottom:12px;box-shadow:0 2px 10px rgba(0,0,0,0.05);}
        .badge{display:inline-block;background:#e8f8ef;color:#07c160;font-size:12px;font-weight:600;padding:4px 10px;border-radius:8px;margin-bottom:8px;}
        .title{font-size:19px;font-weight:700;margin-bottom:8px;}
        .meta{font-size:13px;color:#666;line-height:1.6;word-break:break-all;}
        .btn{display:block;width:100%;padding:12px 16px;border-radius:10px;border:none;background:#07c160;color:#fff;font-size:15px;font-weight:600;margin-top:10px;}
        .btn.sec{background:#edf0f2;color:#191919;}
        pre{font-size:12px;background:#f2f3f5;padding:12px;border-radius:10px;overflow:auto;white-space:pre-wrap;word-break:break-all;}
        </style>
        </head>
        <body>
        <div id="root"></div>
        <script>
        (function(){
          var launchInfo = \(launchJson);
          var accountInfo = \(accountJson);
          var count = Number(localStorage.getItem('lt_mp_demo_count') || '0');
          var currentRoute = launchInfo.resolvedRoute || 'pages/index/index';
          function post(method, params) {
            try { window.webkit.messageHandlers.wxMiniProgram.postMessage({ callbackId: 'demo_' + Date.now(), method: method, params: params || {} }); } catch (_) {}
          }
          function escaped(value) {
            var span = document.createElement('span');
            span.textContent = String(value);
            return span.innerHTML;
          }
          function render() {
            var root = document.getElementById('root');
            if (currentRoute === 'pages/detail/index') {
              root.innerHTML = '<div class="card"><div class="badge">WXAPKG 运行时上下文</div><div class="title">携带的微信启动参数</div><pre>' +
                escaped(JSON.stringify({ launchInfo: launchInfo, accountInfo: accountInfo }, null, 2)) +
                '</pre><button class="btn sec" id="backBtn">返回首页</button></div>';
              document.getElementById('backBtn').onclick = function(){ currentRoute = 'pages/index/index'; post('pageRouteChanged', { route: currentRoute, depth: 1 }); render(); };
            } else {
              root.innerHTML = '<div class="card"><div class="badge">REA + Rust 跨平台小程序运行器</div>' +
                '<div class="title">' + escaped((launchInfo.title || 'LiteTalk 小程序')) + '</div>' +
                '<div class="meta">AppID: ' + escaped(launchInfo.appId) + '<br>Scene: ' + launchInfo.scene +
                '<br>入口页: ' + escaped((launchInfo.resolvedRoute || 'pages/index/index')) +
                '<br>当前账号: ' + escaped((accountInfo.accountDisplayName || accountInfo.accountUsername)) +
                '<br>本地状态计数: <b id="cnt">' + count + '</b></div>' +
                '<button class="btn" id="incBtn">+1 测试本地存储与 Toast</button>' +
                '<button class="btn sec" id="detailBtn">查看完整微信启动信息</button></div>';
              document.getElementById('incBtn').onclick = function(){
                count += 1;
                localStorage.setItem('lt_mp_demo_count', String(count));
                document.getElementById('cnt').textContent = String(count);
                post('showToast', { title: '计数已保存: ' + count, icon: 'success' });
              };
              document.getElementById('detailBtn').onclick = function(){
                currentRoute = 'pages/detail/index';
                post('pageRouteChanged', { route: currentRoute, depth: 2, title: '启动上下文详情' });
                render();
              };
            }
          }
          window.__wxNativeNavigateBack = function(){ currentRoute = 'pages/index/index'; post('pageRouteChanged', { route: currentRoute, depth: 1 }); render(); };
          window.__wxNativeSwitchTab = function(url){ currentRoute = url.indexOf('detail') >= 0 ? 'pages/detail/index' : 'pages/index/index'; post('pageRouteChanged', { route: currentRoute, depth: 1 }); render(); };
          post('setNavigationBarTitle', { title: launchInfo.title || '小程序运行时演示' });
          post('setNavigationBarColor', { backgroundColor: '#07c160', frontColor: '#ffffff' });
          render();
          if (document.getElementById('root').childElementCount > 0) post('firstPaint', {});
        })();
        </script>
        </body>
        </html>
        """
    }

    public static func asset(for path: String, launch: MiniProgramLaunchInfo) -> MiniProgramAssetPayload? {
        let html = bootHTML(for: launch)
        let b64 = Data(html.utf8).base64EncodedString()
        if path == "/" || path == "/__boot__.html" || path == "/index.html" {
            return MiniProgramAssetPayload(mime: "text/html; charset=utf-8", bodyBase64: b64)
        }
        return nil
    }
}

#if canImport(SwiftUI) && canImport(WebKit)
public struct MiniProgramLaunchProgress: Codable, Equatable, Sendable {
    public var stage: String
    public var message: String
    public var fraction: Double?
    public var downloadedBytes: UInt64
    public var totalBytes: UInt64?
    public var packageLabel: String
    public var logs: [String]

    public init(
        stage: String = "",
        message: String = "",
        fraction: Double? = nil,
        downloadedBytes: UInt64 = 0,
        totalBytes: UInt64? = nil,
        packageLabel: String = "",
        logs: [String] = []
    ) {
        self.stage = stage
        self.message = message
        self.fraction = fraction
        self.downloadedBytes = downloadedBytes
        self.totalBytes = totalBytes
        self.packageLabel = packageLabel
        self.logs = logs
    }
}

public struct MiniProgramLaunchError: LocalizedError, Sendable {
    public let message: String
    public let logs: [String]

    public init(message: String, logs: [String] = []) {
        self.message = message
        self.logs = logs
    }

    public var errorDescription: String? { message }
}

public typealias MiniProgramLaunchHandler = @Sendable (MiniProgramLaunchInfo) async throws -> MiniProgramSessionHandle
public typealias MiniProgramProgressLaunchHandler = @Sendable (MiniProgramLaunchInfo, @escaping @Sendable (MiniProgramLaunchProgress) -> Void) async throws -> MiniProgramSessionHandle
public typealias MiniProgramAssetLoader = @Sendable (String, String) async throws -> MiniProgramAssetPayload?
public typealias MiniProgramBridgeHandler = @Sendable (String, String, String) async -> MiniProgramBridgeResult

@MainActor
@Observable
public final class MiniProgramRuntimeState {
    public var session: MiniProgramSessionHandle?
    public var loading: Bool = true
    public var webContentReady: Bool = false
    var viewRecoveryPendingRetry = false
    var gameReentryID: UUID?
    var gameSurfacePaused = false
    public var errorMessage: String?
    public var launchProgress: MiniProgramLaunchProgress?
    public var launchLogs: [String] = []
    var copiedErrorLogs: Bool = false

    public func formattedDiagnosticLog(launch: MiniProgramLaunchInfo, error: String?) -> String {
        var lines: [String] = []
        lines.append("LiteTalk 小程序诊断日志")
        lines.append("时间: \(ISO8601DateFormatter().string(from: Date()))")
        lines.append("名称: \(launch.displayTitle)")
        lines.append("AppID: \(launch.appId.isEmpty ? "<未解析>" : launch.appId)")
        if let user = launch.username, !user.isEmpty { lines.append("原始ID: \(user)") }
        lines.append("版本类型: \(launch.versionType) 预期版本: \(launch.version.map(String.init) ?? "自动")")
        lines.append("场景: \(launch.scene) 页面: \(launch.pagePath ?? "默认首页")")
        if !activeRoute.isEmpty {
            lines.append("当前路由: \(activeRoute) 页面就绪: \(webContentReady ? "是" : "否")")
        }
        if let p = launchProgress {
            let pct = p.fraction.map { String(format: "%.0f%%", $0 * 100) } ?? "-"
            let total = p.totalBytes.map(String.init) ?? "-"
            lines.append("最后阶段: \(p.stage) (\(p.message)) 包=\(p.packageLabel) 进度=\(pct) (\(p.downloadedBytes)/\(total) bytes)")
        }
        if let error, !error.isEmpty {
            lines.append("错误信息: \(error)")
        }
        lines.append("--- 详细日志 (\(launchLogs.count) 条) ---")
        lines.append(contentsOf: launchLogs)
        if !diagnosticLogs.isEmpty {
            lines.append("--- 运行时日志 (\(diagnosticLogs.count) 条) ---")
            lines.append(contentsOf: diagnosticLogs.suffix(40))
        }
        return lines.joined(separator: "\n")
    }
    public var navigationTitle: String
    public var navigationBackgroundHex: String = "#ffffff"
    public var navigationTextLight: Bool = false
    public var navigationStyleCustom: Bool = false
    public var navigationLoading: Bool = false
    public var tabBarHidden: Bool = false
    public var tabBarBadges: [Int: String] = [:]
    public var tabBarRedDots: Set<Int> = []
    public var tabBarItemOverrides: [Int: TabBarItemOverride] = [:]
    public var tabBarStyleOverride: TabBarStyleOverride?
    public var enableDebug: Bool = false
    public var pageDepth: Int = 1
    public var pageStackRevision: Int = 0
    public var activeRoute: String = ""
    public var activeRouteIsTabBar: Bool = true
    public var disableSwipeBack: Bool = false
    public var showHomeButton: Bool = false
    public var toastText: String?
    public var toastIcon: String = "none"
    public var toastMask: Bool = false
    public var loadingHUDText: String?
    public var loadingHUDMask: Bool = false
    public var modalAlert: ModalAlert?
    public var modalInputText: String = ""
    public var actionSheet: ActionSheetAlert?
    public var phoneAuthPrompt: PhoneAuthPromptState?
    public var paymentPrompt: PaymentPromptState?
    public var showLaunchInspector: Bool = false
    public var showAboutSheet: Bool = false
    public var showPermissionsSheet: Bool = false
    public var scanCodeContext: ScanCodeContext?
    public var pullDownRefreshEnabled: Bool = false
    public var diagnosticLogs: [String] = []
    public var imagePreview: ImagePreviewState?
    public var childLaunch: ChildLaunchItem?
    public var embeddedChildLaunch: ChildLaunchItem?
    public var locationPicker: LocationPickerState?
    public var pickerPrompt: PickerPromptState?
    public var nativeMaps: [MiniProgramMapState] = []
    var activePageId: Int?
    var advertisingPage: Int?
    var backgroundLocationPage: Int?
    var framePage: Int?
    public var privacyPrompt: PrivacyPromptState?
    public var addressPicker: AddressPickerState?
    public var invoicePicker: InvoicePickerState?
    public var shareRequest: MiniProgramShareRequest?
    var attachmentRequest: MiniProgramAttachmentRequest?
    public var showDebugConsole: Bool = false
    public var localScopeOverrides: [String: Bool] = [:]
    var pendingScopeChanges: Set<String> = []
    var permissionError: String?
    var subscriptionSnapshot: MiniProgramSubscriptionSnapshot?
    var rememberedSubscriptions: [String: MiniProgramSubscriptionChoice] = [:]
    var permissionsLoading = false
    var hostConsent: HostConsent?

    struct HostConsent: Identifiable {
        let id = UUID()
        let title: String
        let message: String
        let allow: String
        let deny: String
        var subscriptions: [MiniProgramSubscriptionChoice] = []
        var subscriptionSource = ""
        var canRemember = false
    }

    #if canImport(UIKit)
    @ObservationIgnored public weak var refreshControl: UIRefreshControl?
    #endif

    public struct PrivacyPromptState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let appName: String
        public let contractName: String
        public let url: URL
        let digest: String
    }

    public struct AddressPickerState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        let hostWebviewId: Int
        let event: String
        let regions: MiniProgramRegions
    }

    public struct InvoicePickerState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        let hostWebviewId: Int
    }

    var menu = MiniProgramMenuState()
    var pageAppearance = MiniProgramPageAppearance()

    public struct MiniProgramShareRequest: Identifiable, Equatable, Sendable {
        public let id = UUID()
        public let sessionId: String
        public let account: String
        public let appId: String
        public let username: String
        public let name: String
        public let version: UInt32
        public let title: String
        public let desc: String
        public let path: String
        public let imageUrl: String
        public let method: String
        public let callbackId: String
        public var isTimeline: Bool { method == "shareTimeline" }
    }

    public struct TabBarItemOverride: Equatable, Sendable {
        public var text: String?
        public var iconBase64: String?
        public var selectedIconBase64: String?

        public init(text: String? = nil, iconBase64: String? = nil, selectedIconBase64: String? = nil) {
            self.text = text
            self.iconBase64 = iconBase64
            self.selectedIconBase64 = selectedIconBase64
        }
    }

    public struct TabBarStyleOverride: Equatable, Sendable {
        public var color: String?
        public var selectedColor: String?
        public var backgroundColor: String?
        public var borderStyle: String?

        public init(
            color: String? = nil,
            selectedColor: String? = nil,
            backgroundColor: String? = nil,
            borderStyle: String? = nil
        ) {
            self.color = color
            self.selectedColor = selectedColor
            self.backgroundColor = backgroundColor
            self.borderStyle = borderStyle
        }
    }

    public struct ScanCodeContext: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let onlyFromCamera: Bool
        var formats: Set<String> = MiniProgramScanRequest.standard
        var page: Int?
    }

    public struct LocationPickerState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public var name: String
        public var address: String
        public let latitude: Double
        public let longitude: Double
    }

    public struct ImagePreviewState: Identifiable {
        public let id = UUID()
        public let urls: [String]
        public let currentIndex: Int
        var videoIndices: Set<Int> = []
    }

    public struct ChildLaunchItem: Identifiable {
        public let id = UUID()
        public let launch: MiniProgramLaunchInfo
        public let isEmbedded: Bool
        public let onReturnExtraData: (@MainActor ([String: Any]) -> Void)?

        public init(
            launch: MiniProgramLaunchInfo,
            isEmbedded: Bool = false,
            onReturnExtraData: (@MainActor ([String: Any]) -> Void)? = nil
        ) {
            self.launch = launch
            self.isEmbedded = isEmbedded
            self.onReturnExtraData = onReturnExtraData
        }
    }

    public struct ModalAlert: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let title: String
        public let content: String
        public let showCancel: Bool
        public let confirmText: String
        public let cancelText: String
        public let editable: Bool
        public let placeholderText: String
        public let confirmColor: String?
        public let cancelColor: String?
    }

    public struct ActionSheetAlert: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let items: [String]
        public let alertText: String?
        public let itemColor: String?
    }

    public struct PhoneAuthPromptState: Identifiable {
        public let id = UUID()
        public let callbackId: String
        public let token: String
        public let appName: String
        public let appIconUrl: String
        public let maskedMobile: String
        public let subLabel: String
        public var method: String = "getPhoneNumber"
        public var submitting: Bool = false
    }

    public struct PaymentPromptState: Identifiable, Sendable {
        public let id = UUID()
        public let callbackId: String
        public let apiName: String
        public let uuid: String
        public let sessionId: String
        public let qrCodeBase64: String
        public let qrUrl: String
        public let appName: String
        public let appIconUrl: String
        public var scanned: Bool = false
        public var savedToAlbum: Bool = false
        public var handingOff: Bool = false
        public var handoffError: String?
    }

    public struct EmbeddedWebViewState: Equatable, Sendable {
        public var src: String
        public var route: String
        public var loading: Bool = true
        public var progress: Double = 0
        public var canGoBack: Bool = false
        public var pageTitle: String? = nil
        public var htmlId: Int = 1
        public var hostWebviewId: Int = 0
        public var finishedSuccessfully = false
        public var loadFailure: String?
        var processLost = false

        public init(
            src: String,
            route: String,
            loading: Bool = true,
            progress: Double = 0,
            canGoBack: Bool = false,
            pageTitle: String? = nil,
            htmlId: Int = 1,
            hostWebviewId: Int = 0
        ) {
            self.src = src
            self.route = route
            self.loading = loading
            self.progress = progress
            self.canGoBack = canGoBack
            self.pageTitle = pageTitle
            self.htmlId = htmlId
            self.hostWebviewId = hostWebviewId
        }
    }

    public var embeddedWebView: EmbeddedWebViewState?
    public weak var embeddedWebViewInstance: WKWebView?

    public init(launch: MiniProgramLaunchInfo) {
        self.navigationTitle = launch.displayTitle
    }
}

#if canImport(SwiftUI) && canImport(WebKit)
private actor MiniProgramMediaProxy {
    // A page owns its in-flight requests. Never share cookies or response bytes
    // across accounts, apps or launches, including after a domain-list change.
    private var inFlight: [URL: Task<(Data, String), Error>] = [:]

    private static func downsampleAnimatedGifIfNeeded(_ rawData: Data, maxPixelSize: Int = 360) -> Data {
        #if canImport(ImageIO) && canImport(UniformTypeIdentifiers)
        guard let src = CGImageSourceCreateWithData(rawData as CFData, nil) else {
            return rawData
        }
        let count = CGImageSourceGetCount(src)
        guard count > 1, count <= 240 else {
            return rawData
        }
        let p0 = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any]
        let w = (p0?[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue ?? 0
        let h = (p0?[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue ?? 0
        guard max(w, h) > maxPixelSize else {
            return rawData
        }
        let outData = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(outData, UTType.gif.identifier as CFString, count, nil) else {
            return rawData
        }
        if let fileProps = CGImageSourceCopyProperties(src, nil) as? [CFString: Any],
           let gifDict = fileProps[kCGImagePropertyGIFDictionary] {
            CGImageDestinationSetProperties(dest, [kCGImagePropertyGIFDictionary: gifDict] as CFDictionary)
        }
        let thumbOpts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
            kCGImageSourceCreateThumbnailWithTransform: true
        ]
        var added = 0
        for i in 0..<count {
            if let thumb = CGImageSourceCreateThumbnailAtIndex(src, i, thumbOpts as CFDictionary) {
                let frameProps = CGImageSourceCopyPropertiesAtIndex(src, i, nil) as? [CFString: Any]
                var destProps: [CFString: Any] = [:]
                if let gifFrame = frameProps?[kCGImagePropertyGIFDictionary] {
                    destProps[kCGImagePropertyGIFDictionary] = gifFrame
                }
                CGImageDestinationAddImage(dest, thumb, destProps as CFDictionary)
                added += 1
            }
        }
        guard added == count, CGImageDestinationFinalize(dest), outData.length > 0 else {
            return rawData
        }
        return outData as Data
        #else
        return rawData
        #endif
    }

    func fetchOptimizedGif(url: URL, network: MiniProgramNetworkManager) async throws -> (Data, String) {
        if let existing = inFlight[url] { return try await existing.value }
        let task = Task<(Data, String), Error> {
            let data = try await network.downloadData(url)
            guard data.starts(with: "GIF87a".utf8) || data.starts(with: "GIF89a".utf8) else {
                throw URLError(.cannotDecodeContentData)
            }
            try Task.checkCancellation()
            return (Self.downsampleAnimatedGifIfNeeded(data), "image/gif")
        }
        inFlight[url] = task
        defer { inFlight.removeValue(forKey: url) }
        return try await task.value
    }
}
#endif

@MainActor
final class MiniProgramURLSchemeHandler: NSObject, WKURLSchemeHandler {
    private let sessionId: String
    private let assetLoader: MiniProgramAssetLoader
    private weak var networkManager: MiniProgramNetworkManager?
    private let mediaProxy = MiniProgramMediaProxy()
    private var pending: [ObjectIdentifier: Task<Void, Never>] = [:]

    init(sessionId: String, assetLoader: @escaping MiniProgramAssetLoader, networkManager: MiniProgramNetworkManager? = nil) {
        self.sessionId = sessionId
        self.assetLoader = assetLoader
        self.networkManager = networkManager
    }

    nonisolated static func protocolRelativeHTTPSURL(from url: URL) -> URL? {
        guard url.scheme?.lowercased() == MiniProgramPolicy.urlScheme,
              let host = url.host,
              !host.isEmpty,
              host.contains("."),
              var comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else {
            return nil
        }
        comps.scheme = "https"
        return comps.url
    }

    nonisolated static func webpImageURL(from url: URL) -> URL? {
        guard url.scheme?.lowercased() == "webphttps",
              let host = url.host, !host.isEmpty, url.user == nil, url.password == nil,
              var parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        parts.scheme = "https"
        return parts.url
    }

    nonisolated static func resolvedContentType(upstream: String?, pathExtension: String) -> String {
        let trimmed = upstream?
            .split(separator: ";")
            .first?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased() ?? ""
        if !trimmed.isEmpty && trimmed != "application/octet-stream" {
            return upstream ?? trimmed
        }
        switch pathExtension.lowercased() {
        case "woff2": return "font/woff2"
        case "woff": return "font/woff"
        case "ttf": return "font/ttf"
        case "otf": return "font/otf"
        case "eot": return "application/vnd.ms-fontobject"
        case "svg": return "image/svg+xml"
        case "png": return "image/png"
        case "jpg", "jpeg": return "image/jpeg"
        case "webp": return "image/webp"
        case "gif": return "image/gif"
        case "css": return "text/css"
        case "js": return "application/javascript"
        case "wasm": return "application/wasm"
        default: return trimmed.isEmpty ? "application/octet-stream" : trimmed
        }
    }

    func webView(_ webView: WKWebView, start urlSchemeTask: any WKURLSchemeTask) {
        let taskID = ObjectIdentifier(urlSchemeTask)
        let path = urlSchemeTask.request.url?.path ?? "/__boot__.html"
        let normalizedPath = path.isEmpty ? "/__boot__.html" : path

        pending[taskID] = Task { @MainActor in
            defer { pending.removeValue(forKey: taskID) }
            do {
                try Task.checkCancellation()
                guard let url = urlSchemeTask.request.url else { throw URLError(.badURL) }
                let data: Data
                let type: String
                let status: Int
                let cache: String
                if url.scheme?.lowercased() == "webphttps" {
                    guard let networkManager, let remote = Self.webpImageURL(from: url),
                          urlSchemeTask.request.httpMethod == "GET" else { throw URLError(.unsupportedURL) }
                    data = try await networkManager.downloadData(remote)
                    guard let mime = MiniProgramImageCodec.mime(data) else { throw URLError(.cannotDecodeContentData) }
                    type = mime
                    status = 200
                    cache = "no-store"
                } else if normalizedPath == "/__wx_gif_proxy__" {
                    guard let networkManager, let parts = URLComponents(url: url, resolvingAgainstBaseURL: false),
                          let target = parts.queryItems?.first(where: { $0.name == "url" })?.value,
                          let remote = URL(string: target) else { throw URLError(.unsupportedURL) }
                    (data, type) = try await mediaProxy.fetchOptimizedGif(url: remote, network: networkManager)
                    status = 200
                    cache = "no-store"
                } else if let remote = Self.protocolRelativeHTTPSURL(from: url) {
                    guard let networkManager else { throw URLError(.unsupportedURL) }
                    let response: HTTPURLResponse
                    (data, response) = try await networkManager.downloadMedia(remote)
                    type = Self.resolvedContentType(upstream: response.mimeType, pathExtension: remote.pathExtension)
                    status = response.statusCode
                    cache = "no-store"
                } else {
                    let wantsWasm = urlSchemeTask.request.value(forHTTPHeaderField: "Accept") == "application/wasm"
                    let payload = try await assetLoader(sessionId, normalizedPath)
                    if wantsWasm {
                        let wasmBytes: Data? = await Task.detached(priority: .userInitiated) {
                            guard let b64 = payload?.bodyBase64, let raw = Data(base64Encoded: b64) else { return nil }
                            let decoded = normalizedPath.lowercased().hasSuffix(".br")
                                ? MiniProgramFileSystem.decompressBrotli(raw, maxBytes: 96 * 1024 * 1024)
                                : raw
                            guard let decoded, decoded.starts(with: [0x00, 0x61, 0x73, 0x6d]) else { return nil }
                            return decoded
                        }.value
                        data = wasmBytes ?? Data()
                        type = "application/wasm"
                        status = wasmBytes == nil ? 404 : 200
                        cache = "no-store"
                    } else {
                        data = payload.flatMap { Data(base64Encoded: $0.bodyBase64) } ?? Data()
                        type = payload?.mime ?? "application/octet-stream"
                        status = payload == nil ? 404 : 200
                        let boot = ["/", "/__boot__.html", "/index.html"].contains(normalizedPath)
                        cache = boot || status != 200 ? "no-store" : "private, max-age=300"
                    }
                }
                guard !Task.isCancelled else { return }
                guard let response = HTTPURLResponse(
                    url: url, statusCode: status, httpVersion: "HTTP/1.1",
                    headerFields: ["Content-Type": type, "Content-Length": "\(data.count)",
                                   "Access-Control-Allow-Origin": "*", "Cache-Control": cache]
                ) else { throw URLError(.badServerResponse) }
                urlSchemeTask.didReceive(response)
                guard !Task.isCancelled else { return }
                urlSchemeTask.didReceive(data)
                if !Task.isCancelled { urlSchemeTask.didFinish() }
            } catch {
                if !Task.isCancelled { urlSchemeTask.didFailWithError(error) }
            }
        }
    }

    func webView(_ webView: WKWebView, stop urlSchemeTask: any WKURLSchemeTask) {
        pending.removeValue(forKey: ObjectIdentifier(urlSchemeTask))?.cancel()
    }
}

private final class MiniProgramScriptBridge: NSObject, WKScriptMessageHandler {
    weak var webView: WKWebView?
    let sessionId: String
    let state: MiniProgramRuntimeState
    let bridgeHandler: MiniProgramBridgeHandler
    let onClose: () -> Void
    let onApplyUpdate: @MainActor () async -> Void
    var onExternalURL: ((URL) -> Void)?
    private lazy var socketManager = MiniProgramSocketManager()
    @MainActor private var inFlightRequests: [String: Task<Void, Never>] = [:]
    #if canImport(CoreLocation)
    private lazy var locationBridge = MiniProgramLocationBridge()
    #endif

    init(
        sessionId: String,
        state: MiniProgramRuntimeState,
        bridgeHandler: @escaping MiniProgramBridgeHandler,
        onClose: @escaping () -> Void,
        onApplyUpdate: @escaping @MainActor () async -> Void,
        onExternalURL: ((URL) -> Void)? = nil
    ) {
        self.sessionId = sessionId
        self.state = state
        self.bridgeHandler = bridgeHandler
        self.onClose = onClose
        self.onApplyUpdate = onApplyUpdate
        self.onExternalURL = onExternalURL
    }

    @MainActor
    func cleanup() {
        socketManager.closeAll()
        for (_, task) in inFlightRequests {
            task.cancel()
        }
        inFlightRequests.removeAll()
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.frameInfo.isMainFrame, message.webView === webView,
              let body = message.body as? [String: Any],
              let method = body["method"] as? String else { return }
        let callbackId = body["callbackId"] as? String ?? ""
        let params = body["params"] as? [String: Any] ?? [:]

        Task { @MainActor [weak self] in
            guard let self, state.session?.sessionId == sessionId else { return }
            // The static offline illustration is not the dual runtime. Only
            // let it drive its own chrome, navigation and local counter.
            if MiniProgramBuiltInCatalog.isBuiltInSessionId(sessionId),
               !["firstPaint", "pageRouteChanged", "setNavigationBarTitle",
                 "setNavigationBarColor", "showToast", "hideToast",
                 "setClipboardData", "closeMiniProgram"].contains(method) {
                reply(callbackId: callbackId, ok: false,
                      json: MiniProgramHostPermissions.json(["errMsg":"\(method):fail unavailable in demo"]))
                return
            }
            switch method {
            case "authorizeConfirm", "getPhoneNumberPrepare", "getPhoneNumberConfirm",
                 "requestPaymentPrepare", "requestPaymentPoll", "requestPaymentConfirm",
                 "checkUpdate", "clearCache", "updateUsageRecord", "closeSession":
                reply(callbackId: callbackId, ok: false, json: MiniProgramHostPermissions.json(["errMsg": "\(method):fail host only"]))
            case "operateWXData" where !MiniProgramHostPermissions.permitsOperation(params, profile: false):
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"operateWXData:fail use native authorization"}"#)
            case "firstPaint":
                if let navStyle = params["navigationStyle"] as? String {
                    state.navigationStyleCustom = (navStyle == "custom")
                }
                state.webContentReady = true
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"firstPaint:ok"}"#)

            case "setNavigationBarTitle":
                if let title = params["title"] as? String, !title.isEmpty {
                    state.navigationTitle = title
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setNavigationBarTitle:ok"}"#)

            case "setNavigationBarColor":
                if let bg = params["backgroundColor"] as? String, !bg.isEmpty {
                    state.navigationBackgroundHex = bg
                }
                if let front = params["frontColor"] as? String {
                    state.navigationTextLight = front.lowercased() == "#ffffff"
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setNavigationBarColor:ok"}"#)

            case "pageRouteChanged":
                if let route = params["route"] as? String { state.activeRoute = route }
                if let depth = params["depth"] as? Int { state.pageDepth = max(1, depth) }
                if let isTab = params["isTabBarPage"] as? Bool {
                    state.activeRouteIsTabBar = isTab
                } else {
                    let normActive = state.activeRoute
                        .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                        .replacingOccurrences(of: ".html", with: "")
                    let tabList = state.session?.appConfig.tabBar?.list ?? []
                    if tabList.isEmpty {
                        state.activeRouteIsTabBar = false
                    } else {
                        state.activeRouteIsTabBar = tabList.contains { item in
                            let normItem = item.pagePath
                                .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
                                .replacingOccurrences(of: ".html", with: "")
                            return normItem == normActive
                        }
                    }
                }
                if let title = params["title"] as? String, !title.isEmpty { state.navigationTitle = title }
                if let navStyle = params["navigationStyle"] as? String {
                    state.navigationStyleCustom = (navStyle == "custom")
                }
                if let pullEnabled = params["enablePullDownRefresh"] as? Bool {
                    state.pullDownRefreshEnabled = pullEnabled
                } else {
                    state.pullDownRefreshEnabled = false
                }
                state.disableSwipeBack = (params["disableSwipeBack"] as? Bool) ?? false
                state.showHomeButton = (params["homeButton"] as? Bool) ?? false

            case "startPullDownRefresh":
                #if canImport(UIKit)
                state.refreshControl?.beginRefreshing()
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"startPullDownRefresh:ok"}"#)

            case "stopPullDownRefresh":
                #if canImport(UIKit)
                state.refreshControl?.endRefreshing()
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"stopPullDownRefresh:ok"}"#)

            case "previewImage":
                let urls = (params["urls"] as? [String] ?? []).filter { !$0.isEmpty }
                let current = params["current"] as? String
                let idx = current.flatMap { urls.firstIndex(of: $0) } ?? 0
                if !urls.isEmpty {
                    state.imagePreview = .init(urls: urls, currentIndex: idx)
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"previewImage:ok"}"#)

            case "makePhoneCall":
                // The built-in offline demo has no trusted call review sheet.
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"makePhoneCall:fail unavailable in demo"}"#)

            case "saveImageToPhotosAlbum":
                #if canImport(UIKit) && canImport(Photos)
                let b64 = params["base64"] as? String ?? ""
                let fp = params["filePath"] as? String ?? ""
                Task {
                    var imgData: Data?
                    if !b64.isEmpty {
                        imgData = Data(base64Encoded: b64)
                    } else if fp.hasPrefix("http"), let url = URL(string: fp) {
                        imgData = try? await URLSession.shared.data(from: url).0
                    }
                    guard let data = imgData, let image = UIImage(data: data) else {
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveImageToPhotosAlbum:fail invalid image"}"#)
                        }
                        return
                    }
                    let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
                    guard status == .authorized || status == .limited else {
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveImageToPhotosAlbum:fail auth deny"}"#)
                        }
                        return
                    }
                    do {
                        try await PHPhotoLibrary.shared().performChanges {
                            PHAssetChangeRequest.creationRequestForAsset(from: image)
                        }
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"saveImageToPhotosAlbum:ok"}"#)
                        }
                    } catch {
                        let safe = error.localizedDescription.replacingOccurrences(of: "\"", with: "'")
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveImageToPhotosAlbum:fail \#(safe)"}"#)
                        }
                    }
                }
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveImageToPhotosAlbum:fail unsupported"}"#)
                #endif

            case "saveVideoToPhotosAlbum":
                #if canImport(UIKit) && canImport(Photos)
                let b64 = params["base64"] as? String ?? ""
                let fp = params["filePath"] as? String ?? ""
                Task {
                    let tmpUrl = FileManager.default.temporaryDirectory.appendingPathComponent("wx_save_vid_\(UUID().uuidString).mp4")
                    var ready = false
                    if !b64.isEmpty, let data = Data(base64Encoded: b64) {
                        try? data.write(to: tmpUrl)
                        ready = true
                    } else if fp.hasPrefix("http"), let url = URL(string: fp),
                              let (data, _) = try? await URLSession.shared.data(from: url) {
                        try? data.write(to: tmpUrl)
                        ready = true
                    } else if !fp.isEmpty, FileManager.default.fileExists(atPath: fp) {
                        try? FileManager.default.copyItem(at: URL(fileURLWithPath: fp), to: tmpUrl)
                        ready = true
                    }
                    guard ready else {
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveVideoToPhotosAlbum:fail invalid video"}"#)
                        }
                        return
                    }
                    defer { try? FileManager.default.removeItem(at: tmpUrl) }
                    let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
                    guard status == .authorized || status == .limited else {
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveVideoToPhotosAlbum:fail auth deny"}"#)
                        }
                        return
                    }
                    do {
                        try await PHPhotoLibrary.shared().performChanges {
                            PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: tmpUrl)
                        }
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"saveVideoToPhotosAlbum:ok"}"#)
                        }
                    } catch {
                        let safe = error.localizedDescription.replacingOccurrences(of: "\"", with: "'")
                        await MainActor.run {
                            self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveVideoToPhotosAlbum:fail \#(safe)"}"#)
                        }
                    }
                }
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"saveVideoToPhotosAlbum:fail unsupported"}"#)
                #endif

            case "chooseImage", "chooseMedia", "chooseVideo", "openDocument", "showShareImageMenu", "shareAppMessage":
                reply(callbackId: callbackId, ok: false,
                      json: MiniProgramHostPermissions.json(["errMsg":"\(method):fail requires native mini program session"]))

            case "navigateToMiniProgram", "openEmbeddedMiniProgram", "navigateToMiniProgramDirectly", "sdk_navigateToMiniProgram":
                let targetAppId = (params["appId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let rawUser = ((params["userName"] ?? params["username"]) as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let normUser = (!rawUser.isEmpty && !rawUser.hasSuffix("@app") && rawUser.hasPrefix("gh_")) ? "\(rawUser)@app" : rawUser
                if !targetAppId.isEmpty || normUser.hasPrefix("gh_") {
                    let extraRaw = params["extraData"] as? [String: Any] ?? [:]
                    let extraMap = extraRaw.reduce(into: [String: String]()) { acc, kv in
                        acc[kv.key] = String(describing: kv.value)
                    }
                    let child = MiniProgramLaunchInfo(
                        appId: targetAppId,
                        username: normUser.isEmpty ? nil : normUser,
                        pagePath: params["path"] as? String,
                        scene: 1037,
                        referrerInfo: MiniProgramReferrerInfo(
                            appId: state.session?.launchInfo.appId ?? "",
                            extraData: extraMap
                        ),
                        accountUsername: state.session?.launchInfo.accountUsername,
                        accountDisplayName: state.session?.launchInfo.accountDisplayName
                    )
                    state.childLaunch = .init(launch: child)
                    reply(callbackId: callbackId, ok: true, json: MiniProgramHostPermissions.json(["errMsg": "\(method):ok"]))
                } else {
                    reply(callbackId: callbackId, ok: false, json: MiniProgramHostPermissions.json(["errMsg": "\(method):fail missing appId"]))
                }
            case "openBusinessView", "openLiteApp", "openWCPaySpecificView", "openBizProfile", "openOfficialAccountProfile":
                let notice = "该功能为微信原生页面，请在微信官方客户端查看"
                state.toastIcon = "none"
                state.toastMask = false
                state.toastText = notice
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(2200))
                    if self.state.toastText == notice { self.state.toastText = nil }
                }
                reply(callbackId: callbackId, ok: false, json: MiniProgramHostPermissions.json(["errMsg": "\(method):fail unsupported"]))
            case "openUrl", "private_openUrl", "openWebViewUseFastLoad", "pushNativeWebView", "openOfficialAccountArticle", "openUrlByExtBrowser",
                 "openUrlByExtBrowser2", "openUrlByExtBrowser3", "saaaOpenUrl", "innerOpenPageLink":
                let raw = ((params["url"] ?? params["link"] ?? params["webUrl"] ?? params["fallbackUrl"]) as? String ?? "")
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                if let url = URL(string: raw), let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" {
                    onExternalURL?(url)
                    reply(callbackId: callbackId, ok: true, json: MiniProgramHostPermissions.json(["errMsg": "\(method):ok"]))
                } else {
                    reply(callbackId: callbackId, ok: false, json: MiniProgramHostPermissions.json(["errMsg": "\(method):fail invalid url"]))
                }

            case "getLocation", "getFuzzyLocation":
                #if canImport(CoreLocation)
                let reqType = (params["type"] as? String ?? "wgs84").lowercased()
                let isFuzzy = (method == "getFuzzyLocation")
                let result = await locationBridge.requestLocation(type: reqType, fuzzy: isFuzzy)
                switch result {
                case .success(let loc):
                    let payload: [String: Any] = isFuzzy
                        ? [
                            "latitude": loc.latitude,
                            "longitude": loc.longitude,
                            "errMsg": "getFuzzyLocation:ok"
                        ]
                        : [
                            "latitude": loc.latitude,
                            "longitude": loc.longitude,
                            "speed": loc.speed,
                            "accuracy": loc.accuracy,
                            "altitude": loc.altitude,
                            "verticalAccuracy": loc.verticalAccuracy,
                            "horizontalAccuracy": loc.horizontalAccuracy,
                            "errMsg": "getLocation:ok"
                        ]
                    if let data = try? JSONSerialization.data(withJSONObject: payload),
                       let json = String(data: data, encoding: .utf8) {
                        reply(callbackId: callbackId, ok: true, json: json)
                    } else {
                        reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail encode"}"#)
                    }
                case .failure(let msg):
                    let safeMsg = msg.replacingOccurrences(of: "\"", with: "'")
                    reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail \#(safeMsg)"}"#)
                }
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail unsupported"}"#)
                #endif

            case "startLocationUpdateBackground":
                // Only the dual runtime checks the package declaration and
                // holds a one-shot, user-revocable background location lease.
                reply(callbackId: callbackId, ok:false, json:#"{"errMsg":"startLocationUpdateBackground:fail unavailable"}"#)
            case "startLocationUpdate":
                #if canImport(CoreLocation)
                let reqType = (params["type"] as? String ?? "gcj02").lowercased()
                let okAuth = await locationBridge.requestAuthorization()
                if okAuth {
                    locationBridge.startUpdating(
                        type: reqType,
                        onChange: { [weak self] loc in
                            guard let self, let webView = self.webView else { return }
                            let payload: [String: Any] = [
                                "latitude": loc.latitude,
                                "longitude": loc.longitude,
                                "speed": loc.speed,
                                "accuracy": loc.accuracy,
                                "altitude": loc.altitude,
                                "verticalAccuracy": loc.verticalAccuracy,
                                "horizontalAccuracy": loc.horizontalAccuracy
                            ]
                            if let data = try? JSONSerialization.data(withJSONObject: payload),
                               let json = String(data: data, encoding: .utf8) {
                                webView.evaluateJavaScript("window.__wxNativeLocationChange && window.__wxNativeLocationChange(\(json));", completionHandler: nil)
                            }
                        },
                        onError: { [weak self] errMsg in
                            guard let self, let webView = self.webView else { return }
                            let safe = errMsg.replacingOccurrences(of: "'", with: "\\'")
                            webView.evaluateJavaScript("window.__wxNativeLocationChangeError && window.__wxNativeLocationChangeError({errMsg:'\(safe)'});", completionHandler: nil)
                        }
                    )
                    reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"\#(method):ok"}"#)
                } else {
                    reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail auth deny"}"#)
                }
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail unsupported"}"#)
                #endif

            case "stopLocationUpdate":
                #if canImport(CoreLocation)
                locationBridge.stopUpdating()
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"stopLocationUpdate:ok"}"#)

            case "openLocation":
                #if canImport(CoreLocation) && canImport(MapKit)
                let lat = params["latitude"] as? Double ?? 0
                let lon = params["longitude"] as? Double ?? 0
                let wgs = MiniProgramLocationBridge.gcj02ToWgs84(lat: lat, lon: lon)
                let coord = CLLocationCoordinate2D(latitude: wgs.latitude, longitude: wgs.longitude)
                let placemark = MKPlacemark(coordinate: coord)
                let item = MKMapItem(placemark: placemark)
                let name = params["name"] as? String ?? ""
                let address = params["address"] as? String ?? ""
                item.name = name.isEmpty ? (address.isEmpty ? "目标位置" : address) : name
                item.openInMaps(launchOptions: nil)
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"openLocation:ok"}"#)
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"openLocation:fail unsupported"}"#)
                #endif

            case "chooseLocation":
                #if canImport(CoreLocation)
                let res = await locationBridge.requestLocation(type: "gcj02", fuzzy: false)
                switch res {
                case .success(let loc):
                    let wgs = MiniProgramLocationBridge.gcj02ToWgs84(lat: loc.latitude, lon: loc.longitude)
                    let resolved = await MiniProgramLocationBridge.reverseGeocode(lat: wgs.latitude, lon: wgs.longitude)
                    state.locationPicker = .init(
                        callbackId: callbackId,
                        name: resolved.name.isEmpty ? "当前位置" : resolved.name,
                        address: resolved.address,
                        latitude: loc.latitude,
                        longitude: loc.longitude
                    )
                case .failure(let msg):
                    let safeMsg = msg.replacingOccurrences(of: "\"", with: "'")
                    reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"chooseLocation:fail \#(safeMsg)"}"#)
                }
                #else
                reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"chooseLocation:fail unsupported"}"#)
                #endif

            case "getSetting":
                let paramsData = (try? JSONSerialization.data(withJSONObject: params)) ?? Data("{}".utf8)
                let paramsJSON = String(data: paramsData, encoding: .utf8) ?? "{}"
                let res = await bridgeHandler(sessionId, method, paramsJSON)
                #if canImport(CoreLocation)
                if res.ok,
                   let data = res.resultJSON.data(using: .utf8),
                   var obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
                    var authSetting = obj["authSetting"] as? [String: Any] ?? [:]
                    if let locAuth = locationBridge.authorizationBool() {
                        authSetting["scope.userLocation"] = locAuth
                        authSetting["scope.userFuzzyLocation"] = locAuth
                    }
                    obj["authSetting"] = authSetting
                    if let outData = try? JSONSerialization.data(withJSONObject: obj),
                       let outJSON = String(data: outData, encoding: .utf8) {
                        reply(callbackId: callbackId, ok: true, json: outJSON)
                        return
                    }
                }
                #endif
                reply(callbackId: callbackId, ok: res.ok, json: res.resultJSON)

            case "authorize":
                let scope = MiniProgramHostPermissions.scope(params["scope"]) ?? ""
                #if canImport(CoreLocation)
                if scope == "scope.userLocation" || scope == "scope.userFuzzyLocation" {
                    let okAuth = await locationBridge.requestAuthorization()
                    if okAuth {
                        reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"authorize:ok"}"#)
                    } else {
                        reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"authorize:fail auth deny"}"#)
                    }
                    return
                }
                #endif
                let paramsData = (try? JSONSerialization.data(withJSONObject: params)) ?? Data("{}".utf8)
                let paramsJSON = String(data: paramsData, encoding: .utf8) ?? "{}"
                let res = await bridgeHandler(sessionId, method, paramsJSON)
                reply(callbackId: callbackId, ok: res.ok, json: res.resultJSON)

            case "showToast":
                let title = params["title"] as? String ?? ""
                let durationMs = (params["duration"] as? Int) ?? 1500
                let icon = params["icon"] as? String ?? "success"
                let mask = (params["mask"] as? Bool) ?? false
                state.toastIcon = icon
                state.toastMask = mask
                state.toastText = title
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(max(400, min(durationMs, 10_000))))
                    if self.state.toastText == title {
                        self.state.toastText = nil
                        self.state.toastMask = false
                    }
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"showToast:ok"}"#)

            case "hideToast":
                state.toastText = nil
                state.toastMask = false
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideToast:ok"}"#)

            case "showLoading":
                state.loadingHUDMask = (params["mask"] as? Bool) ?? false
                state.loadingHUDText = params["title"] as? String ?? "加载中"
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"showLoading:ok"}"#)

            case "hideLoading":
                state.loadingHUDText = nil
                state.loadingHUDMask = false
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideLoading:ok"}"#)

            case "hideKeyboard":
                #if canImport(UIKit)
                webView?.endEditing(true)
                UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideKeyboard:ok"}"#)

            case "showModal":
                let editable = (params["editable"] as? Bool) ?? false
                let content = params["content"] as? String ?? ""
                state.modalInputText = editable ? content : ""
                state.modalAlert = .init(
                    callbackId: callbackId,
                    title: params["title"] as? String ?? "",
                    content: content,
                    showCancel: (params["showCancel"] as? Bool) ?? true,
                    confirmText: params["confirmText"] as? String ?? "确定",
                    cancelText: params["cancelText"] as? String ?? "取消",
                    editable: editable,
                    placeholderText: params["placeholderText"] as? String ?? "",
                    confirmColor: params["confirmColor"] as? String,
                    cancelColor: params["cancelColor"] as? String
                )

            case "showActionSheet":
                let items = params["itemList"] as? [String] ?? []
                state.actionSheet = .init(
                    callbackId: callbackId,
                    items: items,
                    alertText: params["alertText"] as? String,
                    itemColor: params["itemColor"] as? String
                )

            case "setClipboardData":
                let data = params["data"] as? String ?? ""
                #if canImport(UIKit)
                UIPasteboard.general.string = data
                #elseif canImport(AppKit)
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(data, forType: .string)
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setClipboardData:ok"}"#)

            case "getClipboardData":
                var clipText = ""
                #if canImport(UIKit)
                clipText = UIPasteboard.general.string ?? ""
                #elseif canImport(AppKit)
                clipText = NSPasteboard.general.string(forType: .string) ?? ""
                #endif
                let payload = ["data": clipText, "errMsg": "getClipboardData:ok"]
                let payloadData = (try? JSONSerialization.data(withJSONObject: payload)) ?? Data(#"{"data":"","errMsg":"getClipboardData:ok"}"#.utf8)
                let payloadJSON = String(data: payloadData, encoding: .utf8) ?? #"{"data":"","errMsg":"getClipboardData:ok"}"#
                reply(callbackId: callbackId, ok: true, json: payloadJSON)

            case "showNavigationBarLoading":
                state.navigationLoading = true
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"showNavigationBarLoading:ok"}"#)

            case "hideNavigationBarLoading":
                state.navigationLoading = false
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideNavigationBarLoading:ok"}"#)

            case "setTabBarBadge":
                if let idx = params["index"] as? Int {
                    state.tabBarBadges[idx] = params["text"] as? String ?? ""
                    state.tabBarRedDots.remove(idx)
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setTabBarBadge:ok"}"#)

            case "removeTabBarBadge":
                if let idx = params["index"] as? Int {
                    state.tabBarBadges.removeValue(forKey: idx)
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"removeTabBarBadge:ok"}"#)

            case "showTabBarRedDot":
                if let idx = params["index"] as? Int {
                    state.tabBarRedDots.insert(idx)
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"showTabBarRedDot:ok"}"#)

            case "hideTabBarRedDot":
                if let idx = params["index"] as? Int {
                    state.tabBarRedDots.remove(idx)
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideTabBarRedDot:ok"}"#)

            case "showTabBar":
                state.tabBarHidden = false
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"showTabBar:ok"}"#)

            case "hideTabBar":
                state.tabBarHidden = true
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"hideTabBar:ok"}"#)

            case "closeMiniProgram":
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"closeMiniProgram:ok"}"#)
                cleanup()
                onClose()

            case "applyUpdate":
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"applyUpdate:ok"}"#)
                Task { @MainActor in
                    await self.onApplyUpdate()
                }

            case "vibrateShort":
                #if canImport(UIKit)
                let styleStr = (params["type"] as? String ?? "medium").lowercased()
                let style: UIImpactFeedbackGenerator.FeedbackStyle = switch styleStr {
                case "heavy": .heavy
                case "light": .light
                default: .medium
                }
                let gen = UIImpactFeedbackGenerator(style: style)
                gen.prepare()
                gen.impactOccurred()
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"vibrateShort:ok"}"#)

            case "vibrateLong":
                #if canImport(AudioToolbox)
                AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"vibrateLong:ok"}"#)

            case "setKeepScreenOn":
                let keep = (params["keepScreenOn"] as? Bool) ?? false
                #if canImport(UIKit)
                UIApplication.shared.isIdleTimerDisabled = keep
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setKeepScreenOn:ok"}"#)

            case "getScreenBrightness":
                #if canImport(UIKit)
                let val = Double(UIScreen.main.brightness)
                reply(callbackId: callbackId, ok: true, json: "{\"value\":\(val),\"errMsg\":\"getScreenBrightness:ok\"}")
                #else
                reply(callbackId: callbackId, ok: true, json: #"{"value":1.0,"errMsg":"getScreenBrightness:ok"}"#)
                #endif

            case "setScreenBrightness":
                let val = max(0.0, min(1.0, params["value"] as? Double ?? 0.5))
                #if canImport(UIKit)
                UIScreen.main.brightness = CGFloat(val)
                #endif
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"setScreenBrightness:ok"}"#)

            case "scanCode":
                guard let request = MiniProgramScanRequest(params), state.scanCodeContext == nil else {
                    reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"scanCode:fail busy or invalid type"}"#)
                    return
                }
                state.scanCodeContext = .init(callbackId: callbackId, onlyFromCamera: request.cameraOnly, formats: request.formats)

            case "connectSocket":
                let socketId = (params["socketId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let rawUrl = params["url"] as? String ?? ""
                let headers = params["header"] as? [String: Any] ?? [:]
                let protocols = params["protocols"] as? [String] ?? []
                let timeoutMs = params["timeout"] as? Double
                let referer = MiniProgramPolicy.serviceReferer(
                    appId: state.session?.launchInfo.appId ?? "",
                    version: state.session?.metadata.appVersion ?? 0
                )
                socketManager.connect(
                    socketId: socketId,
                    urlString: rawUrl,
                    headers: headers,
                    protocols: protocols,
                    referer: referer,
                    timeoutMs: timeoutMs,
                    onEvent: { [weak self] sid, eventType, payload in
                        guard let self, let webView = self.webView else { return }
                        let safeSid = Self.jsStringLiteral(sid)
                        let safeEvt = Self.jsStringLiteral(eventType)
                        let payloadJSON = Self.jsonString(payload)
                        webView.evaluateJavaScript(
                            "window.__wxNativeSocketEvent && window.__wxNativeSocketEvent(\(safeSid), \(safeEvt), \(payloadJSON));",
                            completionHandler: nil
                        )
                    }
                )
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"connectSocket:ok"}"#)

            case "sendSocketMessage":
                let socketId = (params["socketId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let data = params["data"] as? String ?? ""
                let isBase64 = (params["isBase64"] as? Bool) ?? false
                socketManager.send(socketId: socketId, data: data, isBase64: isBase64) { [weak self] ok, errMsg in
                    guard let self else { return }
                    let payload = ["errMsg": errMsg ?? (ok ? "sendSocketMessage:ok" : "sendSocketMessage:fail")]
                    self.reply(callbackId: callbackId, ok: ok, json: Self.jsonString(payload))
                }

            case "closeSocket":
                let socketId = (params["socketId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let code = params["code"] as? Int ?? 1000
                let reason = params["reason"] as? String ?? ""
                socketManager.close(socketId: socketId, code: code, reason: reason)
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"closeSocket:ok"}"#)

            case "abortRequest":
                let reqId = (params["requestId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                if let task = inFlightRequests.removeValue(forKey: reqId) {
                    task.cancel()
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"abortRequest:ok"}"#)

            case "diagnosticLog":
                let kind = (params["kind"] as? String ?? "log").trimmingCharacters(in: .whitespacesAndNewlines)
                let msg = (params["message"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                appendDiagnostic(kind: kind, message: msg)
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"diagnosticLog:ok"}"#)

            case "webViewSync":
                let active = params["active"] as? Bool ?? false
                let src = (params["src"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let route = params["route"] as? String ?? ""
                if active,
                   let url = URL(string: src),
                   let scheme = url.scheme?.lowercased(),
                   scheme == "http" || scheme == "https" {
                    if state.embeddedWebView?.src != src || state.embeddedWebView?.route != route {
                        state.embeddedWebView = MiniProgramRuntimeState.EmbeddedWebViewState(
                            src: src,
                            route: route,
                            loading: true,
                            progress: 0.1,
                            canGoBack: false,
                            pageTitle: nil
                        )
                    }
                } else {
                    state.embeddedWebView = nil
                    state.embeddedWebViewInstance = nil
                }
                reply(callbackId: callbackId, ok: true, json: #"{"errMsg":"webViewSync:ok"}"#)

            case "getPhoneNumber", "getPhoneNumberV2", "getRealtimePhoneNumber":
                let unavailable = MiniProgramHostPermissions.json(["errMsg":"\(method):fail authorization unavailable"])
                guard state.phoneAuthPrompt == nil, state.paymentPrompt == nil, state.session?.sessionId == sessionId,
                      state.session?.launchInfo.isBuiltInDemo == true else {
                    reply(callbackId: callbackId, ok: false, json: unavailable)
                    return
                }
                let request = MiniProgramHostPermissions.json(["openType": method])
                let prep = await bridgeHandler(sessionId, "getPhoneNumberPrepare", request)
                guard state.session?.sessionId == sessionId, state.phoneAuthPrompt == nil, prep.ok,
                      let obj = MiniProgramHostPermissions.object(prep.resultJSON),
                      obj["errMsg"] as? String == "getPhoneNumberPrepare:ok",
                      let token = obj["token"] as? String, !token.isEmpty else {
                    reply(callbackId: callbackId, ok: false, json: unavailable)
                    return
                }
                let appName = state.session?.launchInfo.displayTitle ?? "微信小程序"
                let masked = (obj["maskedMobile"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "微信绑定手机号"
                state.phoneAuthPrompt = MiniProgramRuntimeState.PhoneAuthPromptState(
                    callbackId: callbackId,
                    token: token,
                    appName: appName,
                    appIconUrl: obj["appIconUrl"] as? String ?? "",
                    maskedMobile: masked,
                    subLabel: (obj["subLabel"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "微信绑定号码",
                    method: method
                )

            default:
                let reqId = (params["requestId"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                let paramsData = (try? JSONSerialization.data(withJSONObject: params)) ?? Data("{}".utf8)
                let paramsJSON = String(data: paramsData, encoding: .utf8) ?? "{}"
                let reqTask = Task { @MainActor [weak self] in
                    guard let self else { return }
                    let res = await self.bridgeHandler(self.sessionId, method, paramsJSON)
                    if !reqId.isEmpty {
                        self.inFlightRequests.removeValue(forKey: reqId)
                    }
                    if Task.isCancelled {
                        self.reply(callbackId: callbackId, ok: false, json: #"{"errMsg":"\#(method):fail abort"}"#)
                        return
                    }
                    if !reqId.isEmpty,
                       res.ok,
                       let data = res.resultJSON.data(using: .utf8),
                       let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                       let hdr = obj["header"] as? [String: Any] {
                        let evtPayload = Self.jsonString(["header": hdr])
                        _ = try? await self.webView?.evaluateJavaScript(
                            "window.__wxNativeRequestEvent && window.__wxNativeRequestEvent(\(Self.jsStringLiteral(reqId)), 'headersReceived', \(evtPayload));"
                        )
                    }
                    self.reply(callbackId: callbackId, ok: res.ok, json: res.resultJSON)
                }
                if !reqId.isEmpty {
                    inFlightRequests[reqId] = reqTask
                }
            }
        }
    }

    @MainActor
    func reply(callbackId: String, ok: Bool, json: String) {
        guard !callbackId.isEmpty, let webView else { return }
        let safeCb = Self.jsStringLiteral(callbackId)
        let js = "window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), \(ok ? "true" : "false"), \(json));"
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    static func jsStringLiteral(_ str: String) -> String {
        (try? JSONSerialization.data(withJSONObject: [str]))
            .flatMap { String(data: $0, encoding: .utf8) }
            .map { String($0.dropFirst().dropLast()) } ?? "\"\""
    }

    @MainActor
    private func appendDiagnostic(kind: String, message: String) {
        let trimmed = message.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        let entry = "[\(df.string(from: Date()))] [\(kind)] \(trimmed)"
        state.diagnosticLogs.append(entry)
        if state.diagnosticLogs.count > 40 {
            state.diagnosticLogs.removeFirst(state.diagnosticLogs.count - 40)
        }
        let logger = Logger(subsystem: "dev.agentwechat.xiaomei", category: "MiniProgram")
        logger.notice("\(entry, privacy: .private)")
    }

    static func jsonString(_ obj: Any) -> String {
        (try? JSONSerialization.data(withJSONObject: obj))
            .flatMap { String(data: $0, encoding: .utf8) } ?? "{}"
    }

}

#if canImport(UIKit)
private typealias PlatformViewRepresentable = UIViewRepresentable
#elseif canImport(AppKit)
private typealias PlatformViewRepresentable = NSViewRepresentable
#endif

private struct MiniProgramWebViewHost: PlatformViewRepresentable {
    let session: MiniProgramSessionHandle
    let state: MiniProgramRuntimeState
    let assetLoader: MiniProgramAssetLoader
    let bridgeHandler: MiniProgramBridgeHandler
    let onClose: () -> Void
    let onApplyUpdate: @MainActor () async -> Void
    var onExternalURL: ((URL) -> Void)? = nil
    @Binding var webViewRef: WKWebView?

    private final class WeakScriptBridgeProxy: NSObject, WKScriptMessageHandler {
        weak var target: WKScriptMessageHandler?
        init(target: WKScriptMessageHandler) { self.target = target }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            target?.userContentController(userContentController, didReceive: message)
        }
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        var schemeHandler: MiniProgramURLSchemeHandler?
        var scriptBridge: MiniProgramScriptBridge?
        var bootUrl: URL?
        var onExternalURL: ((URL) -> Void)?
        #if canImport(UIKit)
        weak var edgePanGesture: UIScreenEdgePanGestureRecognizer?
        #endif

        @MainActor
        func teardown(_ webView: WKWebView) {
            webView.stopLoading()
            webView.configuration.userContentController.removeScriptMessageHandler(forName: "wxMiniProgram")
            webView.navigationDelegate = nil
            webView.uiDelegate = nil
            #if canImport(UIKit)
            webView.scrollView.refreshControl = nil
            #endif
            scriptBridge?.cleanup()
            scriptBridge = nil
            schemeHandler = nil
            onExternalURL = nil
        }

        deinit {
            let sb = scriptBridge
            if sb != nil {
                Task { @MainActor in
                    sb?.cleanup()
                }
            }
        }

        private func isSameOrigin(_ url: URL) -> Bool {
            guard let bootUrl,
                  let s1 = url.scheme?.lowercased(), let s2 = bootUrl.scheme?.lowercased(),
                  let h1 = url.host?.lowercased(), let h2 = bootUrl.host?.lowercased() else {
                return false
            }
            return s1 == s2 && h1 == h2
        }

        @MainActor
        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
        ) {
            if navigationAction.navigationType == .linkActivated,
               let url = navigationAction.request.url,
               let scheme = url.scheme?.lowercased(),
               scheme == "http" || scheme == "https" {
                onExternalURL?(url)
                decisionHandler(.cancel)
                return
            }
            guard navigationAction.targetFrame?.isMainFrame == true,
                  let url = navigationAction.request.url,
                  url.absoluteString == "about:blank" || isSameOrigin(url) else {
                decisionHandler(.cancel)
                return
            }
            decisionHandler(.allow)
        }

        @MainActor
        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            if let url = navigationAction.request.url,
               let scheme = url.scheme?.lowercased(),
               scheme == "http" || scheme == "https" {
                onExternalURL?(url)
            }
            return nil
        }

        @MainActor
        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard let url = webView.url, isSameOrigin(url), let bridge = scriptBridge else { return }
            webView.evaluateJavaScript("Boolean((document.getElementById('root')?.childElementCount || 0) > 0 || (document.body?.childElementCount || 0) > 0)") { [weak bridge] value, error in
                guard let bridge, bridge.state.session?.sessionId == bridge.sessionId else { return }
                if error != nil || value as? Bool != true { bridge.state.errorMessage = "演示页面未能显示" }
                else { bridge.state.webContentReady = true }
            }
        }

        @MainActor
        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            if (error as NSError).code != NSURLErrorCancelled { scriptBridge?.state.errorMessage = "演示页面加载失败" }
        }

        @MainActor
        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            self.webView(webView, didFail:navigation, withError:error)
        }

        @MainActor
        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            scriptBridge?.state.errorMessage = "演示页面进程已退出，请重试"
        }

        #if canImport(UIKit)
        @MainActor
        @objc func handlePullDownRefresh(_ sender: UIRefreshControl) {
            scriptBridge?.webView?.evaluateJavaScript("window.__wxNativePullDownRefresh && window.__wxNativePullDownRefresh();", completionHandler: nil)
        }

        @MainActor
        @objc func handleEdgeSwipeBack(_ gesture: UIScreenEdgePanGestureRecognizer) {
            if gesture.state == .recognized {
                scriptBridge?.webView?.evaluateJavaScript("window.__wxNativeNavigateBack && window.__wxNativeNavigateBack();", completionHandler: nil)
            }
        }
        #endif
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    private func buildWebView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        let uuid = MiniProgramPolicy.dataStoreUUID(
            account: session.launchInfo.storageAccount,
            appId: session.launchInfo.appId
        )
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: uuid)
        #if os(iOS)
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        #endif

        let schemeHandler = MiniProgramURLSchemeHandler(
            sessionId: session.sessionId,
            assetLoader: { [assetLoader] id, path in try await assetLoader(id, path) }
        )
        config.setURLSchemeHandler(schemeHandler, forURLScheme: MiniProgramPolicy.urlScheme)

        let bridge = MiniProgramScriptBridge(
            sessionId: session.sessionId,
            state: state,
            bridgeHandler: bridgeHandler,
            onClose: onClose,
            onApplyUpdate: onApplyUpdate,
            onExternalURL: onExternalURL
        )
        config.userContentController.add(WeakScriptBridgeProxy(target: bridge), name: "wxMiniProgram")

        #if canImport(UIKit)
        let windowInsets: UIEdgeInsets = {
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            let keyWin = scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first
            return keyWin?.safeAreaInsets ?? UIEdgeInsets(top: 44, left: 0, bottom: 34, right: 0)
        }()
        let topInset = Int(max(0, windowInsets.top.rounded()))
        let bottomInset = Int(max(0, windowInsets.bottom.rounded()))
        let sysTheme = UITraitCollection.current.userInterfaceStyle == .dark ? "dark" : "light"
        #else
        let topInset = 0
        let bottomInset = 0
        let sysTheme = NSApp.effectiveAppearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? "dark" : "light"
        #endif
        let insetScript = WKUserScript(
            source: "window.__wxSafeAreaInsets = { top: \(topInset), bottom: \(bottomInset) }; window.__wxSystemTheme = '\(sysTheme)';",
            injectionTime: .atDocumentStart,
            forMainFrameOnly: true
        )
        config.userContentController.addUserScript(insetScript)

        let webView = WKWebView(frame: .zero, configuration: config)
        webView.navigationDelegate = context.coordinator
        webView.uiDelegate = context.coordinator
        context.coordinator.onExternalURL = onExternalURL
        #if canImport(UIKit)
        webView.scrollView.contentInsetAdjustmentBehavior = .never
        let edgePan = UIScreenEdgePanGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.handleEdgeSwipeBack(_:)))
        edgePan.edges = .left
        edgePan.isEnabled = state.pageDepth > 1 && !state.disableSwipeBack
        webView.addGestureRecognizer(edgePan)
        context.coordinator.edgePanGesture = edgePan
        #endif
        bridge.webView = webView
        context.coordinator.schemeHandler = schemeHandler
        context.coordinator.scriptBridge = bridge
        DispatchQueue.main.async {
            self.webViewRef = webView
        }
        if let url = URL(string: session.bootUrl) {
            context.coordinator.bootUrl = url
            webView.load(URLRequest(url: url))
        }
        return webView
    }

    #if canImport(UIKit)
    func makeUIView(context: Context) -> WKWebView { buildWebView(context: context) }
    func updateUIView(_ uiView: WKWebView, context: Context) {
        if uiView.scrollView.contentInsetAdjustmentBehavior != .never {
            uiView.scrollView.contentInsetAdjustmentBehavior = .never
        }
        context.coordinator.edgePanGesture?.isEnabled = state.pageDepth > 1 && !state.disableSwipeBack
        if state.pullDownRefreshEnabled {
            if uiView.scrollView.refreshControl == nil {
                let rc = UIRefreshControl()
                rc.addTarget(context.coordinator, action: #selector(Coordinator.handlePullDownRefresh(_:)), for: .valueChanged)
                uiView.scrollView.refreshControl = rc
                state.refreshControl = rc
            }
        } else if uiView.scrollView.refreshControl != nil {
            uiView.scrollView.refreshControl = nil
            state.refreshControl = nil
        }
    }
    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        coordinator.teardown(uiView)
    }
    #elseif canImport(AppKit)
    func makeNSView(context: Context) -> WKWebView { buildWebView(context: context) }
    func updateNSView(_ nsView: WKWebView, context: Context) {}
    static func dismantleNSView(_ nsView: WKWebView, coordinator: Coordinator) {
        coordinator.teardown(nsView)
    }
    #endif
}

#if canImport(UIKit)
typealias EmbeddedPlatformViewRepresentable = UIViewRepresentable
#elseif canImport(AppKit)
typealias EmbeddedPlatformViewRepresentable = NSViewRepresentable
#endif

@MainActor
struct MiniProgramEmbeddedWebViewHost: EmbeddedPlatformViewRepresentable {
    let src: String
    let appId: String
    let accountUsername: String?
    let state: MiniProgramRuntimeState
    weak var parentWebView: WKWebView?
    weak var dualCoordinator: MiniProgramDualRuntimeCoordinator?

    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandlerWithReply {
        let state: MiniProgramRuntimeState
        weak var parentWebView: WKWebView?
        weak var dualCoordinator: MiniProgramDualRuntimeCoordinator?
        weak var webView: WKWebView?
        var loadedSrc: String = ""
        private var responseStatus: Int?
        private weak var activeNavigation: WKNavigation?

        private func owns(_ view: WKWebView) -> Bool {
            webView === view && state.embeddedWebView?.src == loadedSrc && state.embeddedWebView?.processLost != true
        }
        var observations: [NSKeyValueObservation] = []

        init(state: MiniProgramRuntimeState, parentWebView: WKWebView?, dualCoordinator: MiniProgramDualRuntimeCoordinator?) {
            self.state = state
            self.parentWebView = parentWebView
            self.dualCoordinator = dualCoordinator
        }

        func installBridge(in controller: WKUserContentController) {
            let bridgeJs = """
            (function () {
              window.__wxjs_environment = 'miniprogram';
              window.wx = window.wx || {};
              // SDKs may replace window.wx. Both entry points use the same narrow
              // transport; never send JS callbacks or SDK verification fields to Swift.
              const actions = ['navigateTo','navigateBack','redirectTo','switchTab','reLaunch','postMessage'];
              function send(name, arg) {
                if (!actions.includes(name)) return Promise.resolve(false);
                arg = arg || {};
                const params = name === 'navigateBack' ? {delta:arg.delta ?? 1} : {url:arg.url};
                const body = name === 'postMessage' ? {kind:'postMessage',data:arg}
                  : {kind:'action',action:name,params:params};
                try {
                  return window.webkit.messageHandlers.wxEmbeddedBridge.postMessage(body).catch(() => false);
                } catch (_) { return Promise.resolve(false); }
              }
              const api = {getEnv: cb => { if (typeof cb === 'function') cb({miniprogram:true}); }};
              actions.forEach(name => {
                api[name] = function(o) {
                  o = o || {};
                  send(name, name === 'postMessage' && o.data !== undefined ? o.data : o).then(ok => {
                    const result = {errMsg:name + (ok ? ':ok' : ':fail')};
                    const cb = ok ? o.success : o.fail;
                    try { if (typeof cb === 'function') cb(result); }
                    finally { if (typeof o.complete === 'function') o.complete(result); }
                  });
                };
              });
              window.wx.miniProgram = api;
              function invoke(method, payload, cb) {
                const request = method === 'invokeMiniProgramAPI' && payload
                  ? send(payload.name, payload.arg) : Promise.resolve(false);
                request.then(ok => {
                  if (typeof cb === 'function') cb({err_msg:method + (ok ? ':ok' : ':fail')});
                });
              }
              window.WeixinJSBridge = {invoke:invoke, call:invoke};
              document.addEventListener('DOMContentLoaded', () => {
                document.dispatchEvent(new Event('WeixinJSBridgeReady'));
              }, {once:true});
            })();
            """
            controller.addUserScript(
                WKUserScript(source: bridgeJs, injectionTime: .atDocumentStart, forMainFrameOnly: true)
            )
            controller.addScriptMessageHandler(self, contentWorld: .page, name: "wxEmbeddedBridge")
        }

        func teardown() {
            observations.forEach { $0.invalidate() }
            observations.removeAll()
            webView?.configuration.userContentController.removeScriptMessageHandler(forName: "wxEmbeddedBridge", contentWorld: .page)
            webView?.navigationDelegate = nil
            webView?.uiDelegate = nil
            webView?.stopLoading()
            webView = nil
        }

        func attachObservers(to wv: WKWebView) {
            observations.forEach { $0.invalidate() }
            observations = [
                wv.observe(\.title, options: [.new]) { [weak self] view, _ in
                    let t = (view.title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                    Task { @MainActor [weak self] in
                        guard let self, !t.isEmpty, self.owns(view) else { return }
                        self.state.embeddedWebView?.pageTitle = t
                        self.state.navigationTitle = t
                    }
                },
                wv.observe(\.estimatedProgress, options: [.new]) { [weak self] view, _ in
                    let p = view.estimatedProgress
                    Task { @MainActor [weak self] in
                        guard let self, self.owns(view) else { return }
                        self.state.embeddedWebView?.progress = p
                    }
                },
                wv.observe(\.isLoading, options: [.new]) { [weak self] view, _ in
                    let loading = view.isLoading
                    let back = view.canGoBack
                    Task { @MainActor [weak self] in
                        guard let self, self.owns(view) else { return }
                        self.state.embeddedWebView?.loading = loading
                        self.state.embeddedWebView?.canGoBack = back
                    }
                },
                wv.observe(\.canGoBack, options: [.new]) { [weak self] view, _ in
                    let back = view.canGoBack
                    Task { @MainActor [weak self] in
                        guard let self, self.owns(view) else { return }
                        self.state.embeddedWebView?.canGoBack = back
                    }
                }
            ]
        }

        private func dispatchToMiniProgram(_ eventType: String, detail: [String: Any]) {
            if let dualCoordinator {
                dualCoordinator.dispatchEmbeddedWebViewEvent(kind: eventType, detail: detail)
                return
            }
            let json = MiniProgramScriptBridge.jsonString(detail)
            let safeType = MiniProgramScriptBridge.jsStringLiteral(eventType)
            parentWebView?.evaluateJavaScript(
                "window.__wxNativeWebViewEvent && window.__wxNativeWebViewEvent(\(safeType), \(json));",
                completionHandler: nil
            )
        }

        @MainActor
        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction,
            decisionHandler: @escaping @MainActor @Sendable (WKNavigationActionPolicy) -> Void
        ) {
            guard let url = navigationAction.request.url else {
                decisionHandler(.cancel)
                return
            }
            let scheme = url.scheme?.lowercased() ?? ""
            if url.absoluteString == "about:blank" {
                decisionHandler(.allow)
            } else if let session = state.session, !MiniProgramBuiltInCatalog.isBuiltInSessionId(session.sessionId) {
                let policy = MiniProgramNetworkPolicy(session.metadata)
                decisionHandler(policy.allows(url, for: .business) ? .allow : .cancel)
            } else {
                decisionHandler(scheme == "https" ? .allow : .cancel)
            }
        }

        @MainActor
        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            if let url = navigationAction.request.url,
               let scheme = url.scheme?.lowercased(),
               scheme == "http" || scheme == "https" {
                webView.load(navigationAction.request)
            }
            return nil
        }

        @MainActor
        func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                     decisionHandler: @escaping @MainActor @Sendable (WKNavigationResponsePolicy) -> Void) {
            guard owns(webView) else { decisionHandler(.cancel); return }
            if navigationResponse.isForMainFrame, let response = navigationResponse.response as? HTTPURLResponse {
                responseStatus = response.statusCode
                if let session = state.session, !MiniProgramBuiltInCatalog.isBuiltInSessionId(session.sessionId),
                   let url = response.url, !MiniProgramNetworkPolicy(session.metadata).allows(url,for:.business) {
                    decisionHandler(.cancel)
                    reportError("网页域名未获允许", code:-1)
                    return
                }
                guard (200...299).contains(response.statusCode) || response.statusCode == 304 else {
                    decisionHandler(.cancel)
                    reportError("网页加载失败（HTTP \(response.statusCode)）", code:response.statusCode)
                    return
                }
            }
            decisionHandler(.allow)
        }

        @MainActor
        func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) {
            guard owns(webView) else { return }
            responseStatus = nil
            activeNavigation = navigation
            state.embeddedWebView?.loading = true
            dispatchToMiniProgram("startLoad",detail:["src":webView.url?.absoluteString ?? loadedSrc])
        }

        @MainActor
        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            guard owns(webView), activeNavigation === navigation else { return }
            guard let code = responseStatus, (200...299).contains(code) || code == 304 else {
                reportError("网页未返回有效响应",code:responseStatus ?? -1)
                return
            }
            activeNavigation = nil
            state.embeddedWebView?.loading = false
            state.embeddedWebView?.progress = 1
            state.embeddedWebView?.canGoBack = webView.canGoBack
            dispatchToMiniProgram("load",detail:["src":webView.url?.absoluteString ?? loadedSrc, "httpCode":code])
        }

        private func reportError(_ description: String, code: Int) {
            activeNavigation = nil
            state.embeddedWebView?.loading = false
            let src = webView?.url?.absoluteString ?? loadedSrc
            dispatchToMiniProgram("error",detail:["src":src,"url":src,"fullUrl":src,"httpCode":code,"description":description])
        }

        @MainActor
        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            guard owns(webView), activeNavigation === navigation else { return }
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled { return }
            reportError(error.localizedDescription,code:nsErr.code)
        }

        @MainActor
        func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
            self.webView(webView,didFail:navigation,withError:error)
        }

        @MainActor
        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            guard owns(webView), state.embeddedWebViewInstance === webView else { return }
            guard dualCoordinator != nil else { reportError("网页进程已停止，请重试", code: -1); return }
            activeNavigation = nil
            responseStatus = nil
            state.embeddedWebView?.loading = false
            state.embeddedWebView?.canGoBack = false
            state.embeddedWebView?.finishedSuccessfully = false
            state.embeddedWebView?.loadFailure = nil
            state.embeddedWebView?.processLost = true
        }

        @MainActor
        func userContentController(
            _ userContentController: WKUserContentController, didReceive message: WKScriptMessage,
            replyHandler: @escaping @MainActor @Sendable (Any?, String?) -> Void
        ) {
            guard message.frameInfo.isMainFrame, let view = message.webView, owns(view),
                  state.embeddedWebViewInstance === view,
                  let body = message.body as? [String: Any], let kind = body["kind"] as? String else {
                replyHandler(false, nil)
                return
            }
            if kind == "postMessage" {
                let dataVal = body["data"] ?? [:]
                dispatchToMiniProgram("message", detail: ["data": [dataVal], "rawData": dataVal])
                replyHandler(true, nil)
                return
            }
            guard kind == "action", let action = body["action"] as? String,
                  ["navigateTo", "navigateBack", "redirectTo", "switchTab", "reLaunch"].contains(action),
                  let params = body["params"] as? [String: Any] else {
                replyHandler(false, nil)
                return
            }
            if let dualCoordinator, let source = state.embeddedWebView {
                Task { @MainActor in
                    let ok = await dualCoordinator.performEmbeddedNavigation(action, params: params, source: source)
                    replyHandler(ok, nil)
                }
            } else if parentWebView != nil {
                dispatchToMiniProgram("miniProgramAction", detail: ["action": action, "params": params])
                replyHandler(true, nil)
            } else {
                replyHandler(false, nil)
            }
        }
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(state: state, parentWebView: parentWebView, dualCoordinator: dualCoordinator)
    }

    private func buildEmbeddedWebView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        let uuid = MiniProgramPolicy.dataStoreUUID(account: accountUsername, appId: appId)
        config.websiteDataStore = WKWebsiteDataStore(forIdentifier: uuid)
        #if os(iOS)
        config.allowsInlineMediaPlayback = true
        config.mediaTypesRequiringUserActionForPlayback = []
        #endif

        context.coordinator.installBridge(in: config.userContentController)

        let wv = WKWebView(frame: .zero, configuration: config)
        wv.navigationDelegate = context.coordinator
        wv.uiDelegate = context.coordinator
        let safeAppId = appId.isEmpty ? "miniprogram" : appId
        wv.customUserAgent = MiniProgramNetworkManager.hostUserAgent(safeAppId)
        context.coordinator.webView = wv
        context.coordinator.attachObservers(to: wv)
        DispatchQueue.main.async {
            state.embeddedWebViewInstance = wv
        }
        if let url = MiniProgramPolicy.parseEmbeddedWebViewURL(src) {
            context.coordinator.loadedSrc = src
            if state.embeddedWebView?.processLost != true { wv.load(URLRequest(url: url)) }
        }
        return wv
    }

    private func updateEmbeddedWebView(_ wv: WKWebView, context: Context) {
        context.coordinator.parentWebView = parentWebView
        context.coordinator.dualCoordinator = dualCoordinator
        if state.embeddedWebViewInstance !== wv {
            DispatchQueue.main.async {
                state.embeddedWebViewInstance = wv
            }
        }
        if context.coordinator.loadedSrc != src, let url = MiniProgramPolicy.parseEmbeddedWebViewURL(src) {
            context.coordinator.loadedSrc = src
            if state.embeddedWebView?.processLost != true { wv.load(URLRequest(url: url)) }
        }
    }

    #if canImport(UIKit)
    func makeUIView(context: Context) -> WKWebView { buildEmbeddedWebView(context: context) }
    func updateUIView(_ uiView: WKWebView, context: Context) { updateEmbeddedWebView(uiView, context: context) }
    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        coordinator.teardown()
    }
    #elseif canImport(AppKit)
    func makeNSView(context: Context) -> WKWebView { buildEmbeddedWebView(context: context) }
    func updateNSView(_ nsView: WKWebView, context: Context) { updateEmbeddedWebView(nsView, context: context) }
    static func dismantleNSView(_ nsView: WKWebView, coordinator: Coordinator) {
        coordinator.teardown()
    }
    #endif
}

#if canImport(MapKit)
@MainActor
private struct MiniProgramMapLayer: View {
    let coordinator: MiniProgramDualRuntimeCoordinator
    let page: MiniProgramPageViewInstance
    let maps: [MiniProgramMapState]
    @State private var offset = CGPoint.zero

    var body: some View {
        GeometryReader { geometry in
            ForEach(
                maps.filter {
                    $0.hostWebviewId == page.webviewId && !$0.hidden && $0.frame.width > 1 && $0.frame.height > 1
                }, id: \.instance
            ) { mapItem in
                let placement = mapItem.layout(offset: offset, viewport: geometry.size)
                let clip = placement.clip
                MiniProgramMapOverlayView(
                    mapState: mapItem,
                    onMarkerTap: { markerId in
                        coordinator.notifyMapMarkerTap(mapId: mapItem.id, markerId: markerId)
                    },
                    onViewport: { viewport, gesture in
                        coordinator.receiveMapViewport(mapItem, viewport, byUser: gesture)
                    },
                    onMapTap: { point in
                        coordinator.notifyMapTap(mapItem, point: point)
                    },
                    onPart: { kind, id in
                        coordinator.notifyMapPart(mapItem, kind: kind, id: id)
                    },
                    onClusters: { clusters, clicked in
                        coordinator.notifyClusters(mapItem, clusters: clusters, clicked: clicked)
                    },
                    onBegin: { gesture in
                        coordinator.beginMapChange(mapItem, byUser: gesture)
                    }
                )
                .frame(width: mapItem.frame.width, height: mapItem.frame.height)
                .offset(x: placement.origin.x, y: placement.origin.y)
                .frame(width: clip.width, height: clip.height, alignment: .topLeading)
                .clipped()
                .contentShape(Rectangle())
                .allowsHitTesting(!clip.isEmpty)
                .position(x: clip.midX, y: clip.midY)
            }
        }
        #if canImport(UIKit)
        .onReceive(
            page.webView.scrollView.publisher(for: \.contentOffset, options: [.initial, .new]).removeDuplicates()
        ) {
            if $0.x.isFinite && $0.y.isFinite { offset = $0 }
        }
        #endif
    }
}
#endif

@MainActor
private struct MiniProgramSubscriptionSheet: View {
    let prompt: MiniProgramRuntimeState.HostConsent
    let respond: (Bool, Set<String>, Bool) -> Void
    @State private var items: [MiniProgramSubscriptionChoice]
    @State private var remember = false

    init(prompt: MiniProgramRuntimeState.HostConsent, respond: @escaping (Bool, Set<String>, Bool) -> Void) {
        self.prompt = prompt
        self.respond = respond
        _items = State(initialValue: prompt.subscriptions)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(prompt.title).font(.headline)
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(verbatim: prompt.subscriptionSource)
                        .font(.subheadline).foregroundStyle(.secondary)
                    ForEach($items) { $item in
                        Divider()
                        Toggle(isOn: $item.allowed) {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(verbatim: item.title).font(.body)
                                Text(item.frequency + "通知").font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        .toggleStyle(.switch).tint(.green)
                    }
                    if prompt.canRemember {
                        Divider()
                        Button { remember.toggle() } label: {
                            HStack(spacing: 8) {
                                Image(systemName: remember ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(remember ? Color.green : Color.secondary)
                                Text("总是保持以上选择")
                            }
                            .frame(minHeight: 44).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityValue(remember ? "已勾选" : "未勾选")
                        Text("仅在本机记住选择。一次性通知仍需按次申请，可在权限设置中恢复询问。")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }
            HStack(spacing: 16) {
                Button(role: .cancel) { respond(false, [], remember) } label: {
                    Text(prompt.deny).frame(maxWidth: .infinity)
                }.buttonStyle(.bordered)
                Button {
                    respond(true, Set(items.filter(\.allowed).map(\.id)), remember)
                } label: {
                    Text(items.count > 1 ? "确认选择" : prompt.allow).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent).tint(.green)
                .disabled(!items.contains(where: \.allowed))
            }.controlSize(.large)
        }
        .padding(24)
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .interactiveDismissDisabled()
    }
}

/// Complete WeChat-style Mini Program container view (NavigationBar + Capsule + WKWebView + TabBar + Overlays).
@MainActor
public struct MiniProgramRunnerView: View {
    public let launch: MiniProgramLaunchInfo
    public let launcher: MiniProgramLaunchHandler
    public let launchWithProgress: MiniProgramProgressLaunchHandler?
    public let assetLoader: MiniProgramAssetLoader
    public let bridgeHandler: MiniProgramBridgeHandler
    public var onFallbackWebURL: ((URL) -> Void)?
    public var onShareCard: MiniProgramSharePresenter?
    public var onChooseAttachments: MiniProgramAttachmentPresenter?
    public var onCloudSessionIsCurrent: (@MainActor (String) -> Bool)?
    private let foregroundStatus: (@MainActor (String) -> MiniProgramForegroundStatus)?
    private let retryForeground: (@MainActor (String) -> Void)?
    public var onOpenChannels: ((String, [String: Any]) -> Void)?
    public var onOpenWebURL: ((URL) -> Void)?
    public var onOpenOfficialAccount: ((String) -> Void)?
    public var onReturnExtraData: (@MainActor ([String: Any]) -> Void)?
    public var onMinimize: (() -> Void)?
    public var onDismiss: () -> Void

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @State private var state: MiniProgramRuntimeState
    @State private var webView: WKWebView?
    @State private var dualCoordinator: MiniProgramDualRuntimeCoordinator?
    @State private var observer = MiniProgramObserverCoordinator()
    @State private var runtimeGeneration = UUID()
    @State private var retainedLaunchID: String?
    @State private var resumeMarker: MiniProgramResumeHint?
    @State private var cloudReview: MiniProgramCloudReview?
    @State private var showingCloudReview = false
    @State private var foregroundStamp = UUID()

    public init(
        launch: MiniProgramLaunchInfo,
        launcher: @escaping MiniProgramLaunchHandler,
        launchWithProgress: MiniProgramProgressLaunchHandler? = nil,
        assetLoader: @escaping MiniProgramAssetLoader,
        bridgeHandler: @escaping MiniProgramBridgeHandler,
        onFallbackWebURL: ((URL) -> Void)? = nil,
        onShareCard: MiniProgramSharePresenter? = nil,
        onChooseAttachments: MiniProgramAttachmentPresenter? = nil,
        onCloudSessionIsCurrent: (@MainActor (String) -> Bool)? = nil,
        foregroundStatus: (@MainActor (String) -> MiniProgramForegroundStatus)? = nil,
        retryForeground: (@MainActor (String) -> Void)? = nil,
        onOpenChannels: ((String, [String: Any]) -> Void)? = nil,
        onOpenWebURL: ((URL) -> Void)? = nil,
        onOpenOfficialAccount: ((String) -> Void)? = nil,
        onReturnExtraData: (@MainActor ([String: Any]) -> Void)? = nil,
        onMinimize: (() -> Void)? = nil,
        onDismiss: @escaping () -> Void
    ) {
        self.launch = launch
        self.launcher = launcher
        self.launchWithProgress = launchWithProgress
        self.assetLoader = assetLoader
        self.bridgeHandler = bridgeHandler
        self.onFallbackWebURL = onFallbackWebURL
        self.onShareCard = onShareCard
        self.onChooseAttachments = onChooseAttachments
        self.onCloudSessionIsCurrent = onCloudSessionIsCurrent
        self.foregroundStatus = foregroundStatus
        self.retryForeground = retryForeground
        self.onOpenChannels = onOpenChannels
        self.onOpenWebURL = onOpenWebURL
        self.onOpenOfficialAccount = onOpenOfficialAccount
        self.onReturnExtraData = onReturnExtraData
        self.onMinimize = onMinimize
        self.onDismiss = onDismiss
        self._state = State(initialValue: MiniProgramRuntimeState(launch: launch))
    }

    private var packageStatus: MiniProgramForegroundStatus {
        guard let id = state.session?.sessionId, !MiniProgramBuiltInCatalog.isBuiltInSessionId(id) else { return .ready }
        return foregroundStatus?(id) ?? .ready
    }

    private func rememberVisibleMiniProgram() {
        guard resumeMarker == nil, scenePhase == .active, state.webContentReady,
              state.errorMessage == nil, state.childLaunch == nil, state.embeddedChildLaunch == nil,
              let handle = state.session, foregroundStatus?(handle.sessionId) == .ready,
              dualCoordinator?.session == handle else { return }
        resumeMarker = MiniProgramResumeHint.remember(handle)
    }

    private func resumeVisibleMiniProgram() {
        let status = packageStatus
        if status == .ended { resumeMarker?.dismiss() }
        guard scenePhase == .active else { return }
        dualCoordinator?.notifyAppForeground(when: status)
        if status == .ready { rememberVisibleMiniProgram() }
    }

    public var body: some View {
        let isCustomNav = state.navigationStyleCustom && state.session != nil
        let showNativeTabBar = state.errorMessage == nil && !state.tabBarHidden
            && state.activeRouteIsTabBar
            && state.session?.appConfig.tabBar?.custom != true
            && !(state.session?.appConfig.tabBar?.list.isEmpty ?? true)
        var webSafeAreaEdges: Edge.Set = []
        if isCustomNav { webSafeAreaEdges.insert(.top) }
        if !showNativeTabBar { webSafeAreaEdges.insert(.bottom) }
        return VStack(spacing: 0) {
            if !isCustomNav {
                navigationHeader
            }
            #if os(iOS)
            if let owner = state.framePage, owner == state.activePageId {
                Button {
                    dualCoordinator?.currentPage?.stopFrames()
                } label: {
                    Label("小程序正在读取相机画面 · 点此停止", systemImage: "video.fill")
                        .font(.subheadline.bold()).frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(.white).background(.red)
                }.buttonStyle(.plain).zIndex(80)
            }
            #endif
            if let owner = state.backgroundLocationPage, owner == state.activePageId {
                Button {
                    dualCoordinator?.stopBackgroundLocation(pageId: owner)
                } label: {
                    Label("已允许临时后台定位 · 点此停止", systemImage: "location.fill")
                        .font(.subheadline.bold()).frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(.white).background(.blue)
                }.buttonStyle(.plain).zIndex(80)
            }
            if let owner = state.advertisingPage, owner == state.activePageId {
                Button {
                    dualCoordinator?.stopPeripheral(pageId: owner)
                } label: {
                    Label("正在广播蓝牙服务 · 点此停止", systemImage: "antenna.radiowaves.left.and.right")
                        .font(.subheadline.bold()).frame(maxWidth: .infinity, minHeight: 44)
                        .foregroundStyle(.white).background(.indigo)
                }.buttonStyle(.plain).zIndex(80)
            }
            if let text = state.pageAppearance.topText, state.errorMessage == nil {
                Text(verbatim: text)
                    .font(.footnote).lineLimit(1).padding(.horizontal, 16).padding(.vertical, 5)
                    .frame(maxWidth: .infinity).background(.thinMaterial)
            }
            ZStack {
                if let failure = state.errorMessage {
                    errorView(message: failure)
                } else if let session = state.session {
                    if let dualCoordinator {
                        MiniProgramPageStackContainerView(coordinator: dualCoordinator, state: state)
                            .ignoresSafeArea(edges: webSafeAreaEdges)
                    } else {
                        MiniProgramWebViewHost(
                            session: session,
                            state: state,
                            assetLoader: assetLoader,
                            bridgeHandler: bridgeHandler,
                            onClose: onDismiss,
                            onApplyUpdate: { await loadMiniProgram() },
                            onExternalURL: { externalURL in
                                if let onOpenWebURL {
                                    onOpenWebURL(externalURL)
                                } else if let onFallbackWebURL {
                                    onFallbackWebURL(externalURL)
                                } else {
                                    #if canImport(UIKit)
                                    UIApplication.shared.open(externalURL)
                                    #elseif canImport(AppKit)
                                    NSWorkspace.shared.open(externalURL)
                                    #endif
                                }
                            },
                            webViewRef: $webView
                        )
                        .ignoresSafeArea(edges: webSafeAreaEdges)
                    }

                    if let ticket = state.gameReentryID, let dualCoordinator {
                        VStack(spacing: 12) {
                            Text(state.gameSurfacePaused ? "小游戏画面暂未恢复" : "小游戏运行环境已退出").font(.headline)
                            Text("重新进入后，游戏可以读取已保存的进度。未保存的操作无法恢复。")
                                .font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
                            Button("重新进入游戏") {
                                Task { @MainActor in await reenterGame(dualCoordinator, ticket: ticket) }
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(scenePhase != .active || packageStatus != .ready)
                        }
                        .padding(.horizontal, 36)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(defaultSystemBackground)
                    } else if state.gameSurfacePaused {
                        ProgressView("正在恢复小游戏画面…")
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .background(defaultSystemBackground)
                    } else if state.viewRecoveryPendingRetry, let dualCoordinator {
                        VStack(spacing: 12) {
                            Text("页面已暂停，小程序会话仍在。").foregroundStyle(.secondary)
                            Button("恢复当前页") { dualCoordinator.retryVisiblePage() }
                                .buttonStyle(.borderedProminent)
                                .disabled(scenePhase != .active || packageStatus != .ready)
                        }
                    } else if !state.webContentReady {
                        splashView
                            .transition(.opacity)
                    }

                    #if canImport(MapKit)
                    if let dualCoordinator, let page = dualCoordinator.currentPage, !state.nativeMaps.isEmpty {
                        MiniProgramMapLayer(
                            coordinator: dualCoordinator, page: page, maps: state.nativeMaps
                        )
                        .id(page.webviewId)
                        .ignoresSafeArea(edges: webSafeAreaEdges)
                        .zIndex(25)
                    }
                    #endif

                    if let embedded = state.embeddedWebView {
                        ZStack(alignment: .top) {
                            MiniProgramEmbeddedWebViewHost(
                                src: embedded.src,
                                appId: session.launchInfo.appId,
                                accountUsername: session.launchInfo.storageAccount,
                                state: state,
                                parentWebView: webView,
                                dualCoordinator: dualCoordinator
                            )
                            .ignoresSafeArea(edges: webSafeAreaEdges)
                            if embedded.processLost, let dualCoordinator {
                                VStack(spacing: 12) {
                                    Text("内嵌网页已暂停，小程序会话仍在。").foregroundStyle(.secondary)
                                    Button("重新打开网页") {
                                        if !dualCoordinator.retryEmbeddedPage(embedded) {
                                            state.embeddedWebView?.loadFailure = "当前无法打开此网页，请返回后重试。"
                                        }
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .disabled(scenePhase != .active || packageStatus != .ready || state.viewRecoveryPendingRetry)
                                    if let error = embedded.loadFailure { Text(error).font(.footnote) }
                                }
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                                .background(defaultSystemBackground)
                            } else if embedded.loading && embedded.progress < 0.99 {
                                GeometryReader { geo in
                                    Rectangle()
                                        .fill(Color(red: 0.027, green: 0.757, blue: 0.376))
                                        .frame(width: max(20, geo.size.width * embedded.progress), height: 2.5)
                                }
                                .frame(height: 2.5)
                                .allowsHitTesting(false)
                            }
                        }
                        .opacity(state.viewRecoveryPendingRetry ? 0 : 1)
                        .allowsHitTesting(!state.viewRecoveryPendingRetry)
                        .zIndex(50)
                    }
                } else if state.loading {
                    splashView
                }

                if let toast = state.toastText {
                    ZStack {
                        if state.toastMask {
                            Color.clear
                                .contentShape(Rectangle())
                                .ignoresSafeArea()
                        }
                        VStack {
                            Spacer()
                            HStack(spacing: 8) {
                                if state.toastIcon == "success" {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(.white)
                                } else if state.toastIcon == "error" {
                                    Image(systemName: "xmark.circle.fill")
                                        .foregroundStyle(.white)
                                } else if state.toastIcon == "loading" {
                                    ProgressView()
                                        .tint(.white)
                                        .controlSize(.small)
                                }
                                Text(toast)
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.white)
                            }
                            .padding(.horizontal, 18)
                            .padding(.vertical, 10)
                            .background(.black.opacity(0.78), in: RoundedRectangle(cornerRadius: 10))
                            .padding(.bottom, 60)
                        }
                        .allowsHitTesting(false)
                    }
                }

                if let hud = state.loadingHUDText {
                    ZStack {
                        if state.loadingHUDMask {
                            Color.black.opacity(0.15)
                                .contentShape(Rectangle())
                                .ignoresSafeArea()
                        }
                        ProgressView(hud)
                            .padding(20)
                            .background(.ultraThickMaterial, in: RoundedRectangle(cornerRadius: 14))
                    }
                }

                if state.enableDebug {
                    VStack {
                        Spacer()
                        HStack {
                            Spacer()
                            Button {
                                state.showDebugConsole = true
                            } label: {
                                Text("vConsole")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 6)
                                    .background(Color.green.opacity(0.9), in: Capsule())
                                    .shadow(radius: 3)
                            }
                            .padding(14)
                        }
                    }
                    .zIndex(90)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .animation(.easeOut(duration: 0.18), value: state.webContentReady)

            if showNativeTabBar, let tabBar = state.session?.appConfig.tabBar {
                tabBarView(tabBar)
            }
        }
        .background {
            GeometryReader { geo in
                Color.clear
                    .onAppear {
                        dualCoordinator?.updateWindowSize(geo.size)
                    }
                    .onChange(of: geo.size) { _, newSize in
                        dualCoordinator?.updateWindowSize(newSize)
                    }
            }
        }
        .overlay(alignment: .topTrailing) {
            if isCustomNav {
                capsuleControl(fg: navFgColor, customBackdrop: true)
                    .padding(.top, 6)
                    .padding(.trailing, 10)
            }
        }
        .overlay {
            if let prompt = state.phoneAuthPrompt {
                phoneAuthOverlay(prompt)
                    .zIndex(1000)
            }
            #if os(iOS)
            if let payPrompt = state.paymentPrompt {
                paymentOverlay(payPrompt)
                    .zIndex(1001)
            }
            #endif
        }
        .overlay(alignment: .bottom) {
            if scenePhase == .active, state.errorMessage == nil, let id = state.session?.sessionId {
                if packageStatus == .retryable, let retryForeground {
                    Button("继续恢复小程序") { retryForeground(id) }
                        .buttonStyle(.borderedProminent).padding(.bottom, 24)
                } else if packageStatus == .waiting {
                    Text("正在恢复微信连接…")
                        .font(.footnote)
                        .padding(.vertical, 8).padding(.horizontal, 14)
                        .background(.regularMaterial, in: Capsule())
                        .padding(.bottom, 24)
                        .allowsHitTesting(false)
                }
            }
        }
        .onChange(of: packageStatus) { _, _ in resumeVisibleMiniProgram() }
        .onChange(of: state.webContentReady) { _, ready in
            if ready { rememberVisibleMiniProgram() }
        }
        .task(id: launch.id) {
            observer.start(webView: webView)
            if retainedLaunchID == launch.id, state.session != nil {
                resumeVisibleMiniProgram()
                return
            }
            await loadMiniProgram()
        }
        .onChange(of: webView) { _, newWebView in
            observer.updateWebView(newWebView)
        }
        .onDisappear {
            // Full-screen children and previews cover rather than close the parent.
            guard state.childLaunch == nil, state.embeddedChildLaunch == nil, state.imagePreview == nil,
                  dualCoordinator?.permissions.presentingSystemPanel != true else { return }
            observer.stop()
            releaseMiniProgram()
        }
        .onChange(of: colorScheme) { _, newScheme in
            let theme = newScheme == .dark ? "dark" : "light"
            if let dualCoordinator {
                dualCoordinator.notifyThemeChange(theme)
            } else {
                webView?.evaluateJavaScript("window.__wxNativeThemeChange && window.__wxNativeThemeChange('\(theme)');", completionHandler: nil)
            }
        }
        .onChange(of: scenePhase) { _, newPhase in
            switch newPhase {
            case .active:
                if dualCoordinator != nil {
                    resumeVisibleMiniProgram()
                } else {
                    webView?.evaluateJavaScript("window.__wxNativeAppShow && window.__wxNativeAppShow();", completionHandler: nil)
                }
            case .inactive:
                dualCoordinator?.notifySceneInactive()
            case .background:
                foregroundStamp = UUID()
                cloudReview?.approval = nil
                showingCloudReview = false
                if let dualCoordinator {
                    dualCoordinator.notifyAppBackground()
                } else {
                    webView?.evaluateJavaScript("window.__wxNativeAppHide && window.__wxNativeAppHide();", completionHandler: nil)
                }
            default:
                break
            }
        }
        .alert(
            state.modalAlert?.title ?? "",
            isPresented: Binding(
                get: { state.modalAlert != nil },
                set: { presented in
                    if !presented, let modal = state.modalAlert {
                        state.modalAlert = nil
                        evalModalReply(callbackId: modal.callbackId, confirm: false)
                    }
                }
            ),
            presenting: state.modalAlert
        ) { modal in
            if modal.editable {
                TextField(modal.placeholderText, text: $state.modalInputText)
            }
            if modal.showCancel {
                Button(modal.cancelText, role: .cancel) {
                    let cbId = modal.callbackId
                    state.modalAlert = nil
                    evalModalReply(callbackId: cbId, confirm: false)
                }
                Button(modal.confirmText) {
                    let cbId = modal.callbackId
                    let inputVal = modal.editable ? state.modalInputText : nil
                    state.modalAlert = nil
                    evalModalReply(callbackId: cbId, confirm: true, content: inputVal)
                }
            } else {
                Button(modal.confirmText) {
                    let cbId = modal.callbackId
                    let inputVal = modal.editable ? state.modalInputText : nil
                    state.modalAlert = nil
                    evalModalReply(callbackId: cbId, confirm: true, content: inputVal)
                }
            }
        } message: { modal in
            if !modal.editable && !modal.content.isEmpty {
                Text(modal.content)
            }
        }
        .confirmationDialog(
            state.actionSheet?.alertText ?? "操作菜单",
            isPresented: Binding(
                get: { state.actionSheet != nil },
                set: { presented in
                    if !presented, let sheet = state.actionSheet {
                        state.actionSheet = nil
                        if let dualCoordinator {
                            dualCoordinator.resolveActionSheet(callbackId: sheet.callbackId, tapIndex: nil)
                            return
                        }
                        let js = "window.__wxBridgeCallback && window.__wxBridgeCallback('\(sheet.callbackId)', false, {\"errMsg\":\"showActionSheet:fail cancel\"});"
                        webView?.evaluateJavaScript(js, completionHandler: nil)
                    }
                }
            ),
            titleVisibility: (state.actionSheet?.alertText?.isEmpty == false) ? .visible : .hidden
        ) {
            if let sheet = state.actionSheet {
                ForEach(Array(sheet.items.enumerated()), id: \.offset) { idx, title in
                    Button(title) {
                        state.actionSheet = nil
                        if let dualCoordinator {
                            dualCoordinator.resolveActionSheet(callbackId: sheet.callbackId, tapIndex: idx)
                        } else {
                            let js = "window.__wxBridgeCallback && window.__wxBridgeCallback('\(sheet.callbackId)', true, {\"tapIndex\":\(idx),\"errMsg\":\"showActionSheet:ok\"});"
                            webView?.evaluateJavaScript(js, completionHandler: nil)
                        }
                    }
                }
                Button("取消", role: .cancel) {
                    state.actionSheet = nil
                    if let dualCoordinator {
                        dualCoordinator.resolveActionSheet(callbackId: sheet.callbackId, tapIndex: nil)
                    } else {
                        let js = "window.__wxBridgeCallback && window.__wxBridgeCallback('\(sheet.callbackId)', false, {\"errMsg\":\"showActionSheet:fail cancel\"});"
                        webView?.evaluateJavaScript(js, completionHandler: nil)
                    }
                }
            }
        }
        .sheet(isPresented: $showingCloudReview, onDismiss: finishCloudReview) {
            if let review = cloudReview, let coord = dualCoordinator {
                MiniProgramCloudPanel(
                    review: review,
                    activeEnvironment: coord.cloudEnvironment,
                    wechatCloudActive: coord.isWeChatCloudActive
                ) {
                    guard review.runtime == runtimeGeneration, dualCoordinator === coord else { return }
                    coord.revokeCloud()
                }
            }
        }
        .sheet(isPresented: $state.showLaunchInspector) {
            launchInspectorSheet
        }
        .sheet(isPresented: $state.showAboutSheet) {
            aboutSheet
        }
        .sheet(isPresented: $state.showPermissionsSheet, onDismiss: {
            dualCoordinator?.permissions.closeSettings()
        }) {
            permissionsSheet
                .interactiveDismissDisabled(state.permissionsLoading || !state.pendingScopeChanges.isEmpty)
        }
        .sheet(item: $state.hostConsent) { prompt in
            if !prompt.subscriptions.isEmpty {
                MiniProgramSubscriptionSheet(prompt: prompt) { allowed, selected, remember in
                    dualCoordinator?.permissions.resolve(id: prompt.id, allowed: allowed,
                                                          selected: selected, remember: remember)
                }.id(prompt.id)
            } else {
                VStack(alignment: .leading, spacing: 20) {
                    Text(prompt.title).font(.headline)
                    ScrollView { Text(prompt.message).frame(maxWidth: .infinity, alignment: .leading) }
                    HStack {
                        Button(prompt.deny, role: .cancel) {
                            dualCoordinator?.permissions.resolve(id: prompt.id, allowed: false)
                        }.buttonStyle(.bordered)
                        Spacer()
                        Button(prompt.allow) {
                            dualCoordinator?.permissions.resolve(id: prompt.id, allowed: true)
                        }.buttonStyle(.borderedProminent).tint(.green)
                    }
                }
                .padding(24)
                .presentationDetents([.medium, .large])
                .interactiveDismissDisabled()
            }
        }
        .sheet(item: $state.pickerPrompt) { picker in
            MiniProgramPickerSheet(picker: picker, onSelect: { column,index in
                dualCoordinator?.selectPicker(id:picker.id,column:column,index:index)
            }, onFinish: { selected in
                dualCoordinator?.resolvePicker(callbackId:picker.callbackId,value:selected)
            })
            .interactiveDismissDisabled()
        }
        .sheet(item: $state.scanCodeContext) { ctx in
            MiniProgramScanCodeSheet(formats: ctx.formats) { result in
                guard state.scanCodeContext?.id == ctx.id else { return }
                if let dualCoordinator {
                    dualCoordinator.resolveScanCode(callbackId: ctx.callbackId, result: result)
                } else {
                    state.scanCodeContext = nil
                    let safeCb = MiniProgramScriptBridge.jsStringLiteral(ctx.callbackId)
                    if let result {
                        let payload: [String: Any] = [
                            "result": result.result,
                            "scanType": result.scanType,
                            "charSet": "utf8",
                            "errMsg": "scanCode:ok"
                        ]
                        let json = MiniProgramScriptBridge.jsonString(payload)
                        webView?.evaluateJavaScript("window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), true, \(json));", completionHandler: nil)
                    } else {
                        webView?.evaluateJavaScript("window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), false, {\"errMsg\":\"scanCode:fail cancel\"});", completionHandler: nil)
                    }
                }
            }
            .interactiveDismissDisabled()
        }
        .sheet(item: $state.locationPicker) { picker in
            MiniProgramLocationPickerSheet(picker: picker) { confirmed in
                guard state.locationPicker?.id == picker.id else { return }
                if dualCoordinator == nil { state.locationPicker = nil }
                if let dualCoordinator {
                    dualCoordinator.resolveLocationPicker(callbackId: picker.callbackId, confirmed: confirmed)
                } else if let confirmed {
                    let payload: [String: Any] = [
                        "name": confirmed.name,
                        "address": confirmed.address,
                        "latitude": confirmed.latitude,
                        "longitude": confirmed.longitude,
                        "errMsg": "chooseLocation:ok"
                    ]
                    if let data = try? JSONSerialization.data(withJSONObject: payload),
                       let json = String(data: data, encoding: .utf8) {
                        webView?.evaluateJavaScript("window.__wxBridgeCallback && window.__wxBridgeCallback('\(picker.callbackId)', true, \(json));", completionHandler: nil)
                    }
                } else {
                    webView?.evaluateJavaScript("window.__wxBridgeCallback && window.__wxBridgeCallback('\(picker.callbackId)', false, {\"errMsg\":\"chooseLocation:fail cancel\"});", completionHandler: nil)
                }
            }
            .interactiveDismissDisabled()
        }
        #if os(iOS)
        .fullScreenCover(item: $state.imagePreview) { preview in
            MiniProgramImagePreviewOverlay(preview: preview, coordinator: dualCoordinator) {
                state.imagePreview = nil
            }
        }
        .fullScreenCover(item: $state.childLaunch, onDismiss: { resumeVisibleMiniProgram() }) { child in
            MiniProgramRunnerView(
                launch: child.launch,
                launcher: launcher,
                assetLoader: assetLoader,
                bridgeHandler: bridgeHandler,
                onFallbackWebURL: onFallbackWebURL,
                onShareCard: onShareCard,
                onChooseAttachments: onChooseAttachments,
                onCloudSessionIsCurrent: onCloudSessionIsCurrent,
                foregroundStatus: foregroundStatus,
                retryForeground: retryForeground,
                onOpenChannels: onOpenChannels,
                onOpenWebURL: onOpenWebURL,
                onOpenOfficialAccount: onOpenOfficialAccount,
                onReturnExtraData: child.onReturnExtraData,
                onDismiss: { state.childLaunch = nil }
            )
        }
        .sheet(item: $state.embeddedChildLaunch, onDismiss: { resumeVisibleMiniProgram() }) { child in
            MiniProgramRunnerView(
                launch: child.launch,
                launcher: launcher,
                assetLoader: assetLoader,
                bridgeHandler: bridgeHandler,
                onFallbackWebURL: onFallbackWebURL,
                onShareCard: onShareCard,
                onChooseAttachments: onChooseAttachments,
                onCloudSessionIsCurrent: onCloudSessionIsCurrent,
                foregroundStatus: foregroundStatus,
                retryForeground: retryForeground,
                onOpenChannels: onOpenChannels,
                onOpenWebURL: onOpenWebURL,
                onOpenOfficialAccount: onOpenOfficialAccount,
                onReturnExtraData: child.onReturnExtraData,
                onDismiss: { state.embeddedChildLaunch = nil }
            )
            .presentationDetents([.fraction(0.72), .large])
            .presentationDragIndicator(.visible)
        }
        #else
        .sheet(item: $state.imagePreview) { preview in
            MiniProgramImagePreviewOverlay(preview: preview, coordinator: dualCoordinator) {
                state.imagePreview = nil
            }
        }
        .sheet(item: $state.childLaunch, onDismiss: { resumeVisibleMiniProgram() }) { child in
            MiniProgramRunnerView(
                launch: child.launch,
                launcher: launcher,
                assetLoader: assetLoader,
                bridgeHandler: bridgeHandler,
                onFallbackWebURL: onFallbackWebURL,
                onShareCard: onShareCard,
                onChooseAttachments: onChooseAttachments,
                onCloudSessionIsCurrent: onCloudSessionIsCurrent,
                foregroundStatus: foregroundStatus,
                retryForeground: retryForeground,
                onOpenChannels: onOpenChannels,
                onOpenWebURL: onOpenWebURL,
                onOpenOfficialAccount: onOpenOfficialAccount,
                onReturnExtraData: child.onReturnExtraData,
                onDismiss: { state.childLaunch = nil }
            )
        }
        .sheet(item: $state.embeddedChildLaunch, onDismiss: { resumeVisibleMiniProgram() }) { child in
            MiniProgramRunnerView(
                launch: child.launch,
                launcher: launcher,
                assetLoader: assetLoader,
                bridgeHandler: bridgeHandler,
                onFallbackWebURL: onFallbackWebURL,
                onShareCard: onShareCard,
                onChooseAttachments: onChooseAttachments,
                onCloudSessionIsCurrent: onCloudSessionIsCurrent,
                foregroundStatus: foregroundStatus,
                retryForeground: retryForeground,
                onOpenChannels: onOpenChannels,
                onOpenWebURL: onOpenWebURL,
                onOpenOfficialAccount: onOpenOfficialAccount,
                onReturnExtraData: child.onReturnExtraData,
                onDismiss: { state.embeddedChildLaunch = nil }
            )
        }
        #endif
        .sheet(item: $state.privacyPrompt) { prompt in
            MiniProgramPrivacySheet(prompt: prompt) { agreed in
                guard state.privacyPrompt?.id == prompt.id else { return }
                dualCoordinator?.resolvePrivacyPrompt(callbackId: prompt.callbackId, agreed: agreed)
            }
            .presentationDetents([.medium])
            .interactiveDismissDisabled()
        }
        .sheet(item: $state.addressPicker) { picker in
            MiniProgramAddressPickerSheet(regions: picker.regions, appName: launch.displayTitle) { selected in
                guard state.addressPicker?.id == picker.id else { return }
                dualCoordinator?.resolveAddressPicker(callbackId: picker.callbackId, address: selected)
            }
            .interactiveDismissDisabled()
        }
        .sheet(item: $state.invoicePicker) { picker in
            MiniProgramInvoicePickerSheet(appName: launch.displayTitle) { selected in
                guard state.invoicePicker?.id == picker.id else { return }
                dualCoordinator?.resolveInvoicePicker(callbackId: picker.callbackId, invoice: selected)
            }
            .interactiveDismissDisabled()
        }
        .sheet(item: $state.attachmentRequest) { req in
            if let onChooseAttachments {
                onChooseAttachments(req) { selection in
                    dualCoordinator?.finishAttachmentChoice(id:req.id,result:selection)
                }.interactiveDismissDisabled()
            } else {
                Text("当前会话不可用").onAppear {
                    dualCoordinator?.finishAttachmentChoice(id:req.id,result:.cancelled)
                }
            }
        }
        .sheet(item: $state.shareRequest) { req in
            if let onShareCard {
                onShareCard(req) { outcome in
                    dualCoordinator?.resolveShareRequest(id: req.id, outcome: outcome)
                }
                .interactiveDismissDisabled()
            } else {
                Text("当前会话无法分享").onAppear {
                    dualCoordinator?.resolveShareRequest(id: req.id, outcome: .unavailable)
                }
            }
        }
        .sheet(isPresented: $state.showDebugConsole) {
            NavigationStack {
                List(state.diagnosticLogs, id: \.self) { log in
                    Text(log)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                }
                .navigationTitle("调试控制台")
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("关闭") { state.showDebugConsole = false }
                    }
                }
            }
        }
    }

    private func navFgColorOrDefault(_ fg: Color) -> Color { fg }

    @ViewBuilder
    private func phoneAuthOverlay(_ prompt: MiniProgramRuntimeState.PhoneAuthPromptState) -> some View {
        let wechatGreen = Color(red: 0.027, green: 0.757, blue: 0.376)
        let cancelTextColor = colorScheme == .dark ? Color.primary : wechatGreen
        ZStack {
            Color.black.opacity(colorScheme == .dark ? 0.62 : 0.45)
                .ignoresSafeArea()
                .onTapGesture {
                    if !prompt.submitting {
                        respondToPhoneAuth(prompt, allow: false)
                    }
                }

            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 8) {
                    MiniProgramAppIconView(
                        iconUrl: prompt.appIconUrl.isEmpty ? nil : prompt.appIconUrl,
                        fallbackName: prompt.appName,
                        size: 22
                    )
                    Text("\(prompt.appName) 申请")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(.primary)
                        .lineLimit(1)
                    Spacer()
                    Button {
                        respondToPhoneAuth(prompt, allow: false)
                    } label: {
                        Image(systemName: "xmark")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(.secondary)
                            .padding(6)
                    }
                    .disabled(prompt.submitting)
                }

                Text("你的手机号码")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(.primary)

                Divider()

                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(prompt.maskedMobile)
                            .font(.system(size: 18, weight: .medium))
                            .foregroundStyle(.primary)
                        Text(prompt.subLabel)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Image(systemName: "checkmark")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(wechatGreen)
                }
                .padding(.vertical, 2)

                Divider()

                HStack(spacing: 12) {
                    Button {
                        respondToPhoneAuth(prompt, allow: false)
                    } label: {
                        Text("取消")
                            .font(.body.weight(.medium))
                            .foregroundStyle(cancelTextColor)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(adaptiveSecondaryButtonFill, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    }
                    .disabled(prompt.submitting)

                    Button {
                        respondToPhoneAuth(prompt, allow: true)
                    } label: {
                        Group {
                            if prompt.submitting {
                                ProgressView()
                                    .tint(.white)
                            } else {
                                Text("允许")
                                    .font(.body.weight(.semibold))
                                    .foregroundStyle(.white)
                            }
                        }
                        .frame(maxWidth: .infinity)
                        .frame(height: 44)
                        .background(wechatGreen, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    }
                    .disabled(prompt.submitting)
                }
            }
            .padding(20)
            .background(adaptiveDialogSurface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(Color.primary.opacity(colorScheme == .dark ? 0.14 : 0.04), lineWidth: 0.5)
            )
            .shadow(color: .black.opacity(colorScheme == .dark ? 0.45 : 0.18), radius: 18, y: 6)
            .padding(.horizontal, 26)
        }
    }

    private func respondToPhoneAuth(_ prompt: MiniProgramRuntimeState.PhoneAuthPromptState, allow: Bool) {
        guard state.phoneAuthPrompt?.id == prompt.id, state.phoneAuthPrompt?.submitting == false else { return }
        guard let session = state.session else {
            state.phoneAuthPrompt = nil
            return
        }
        state.phoneAuthPrompt?.submitting = true
        Task { @MainActor in
            let confirmed = allow && scenePhase == .active && state.session?.sessionId == session.sessionId
                && state.phoneAuthPrompt?.id == prompt.id && !Task.isCancelled
            let payloadObj: [String: Any] = ["token": prompt.token, "allow": confirmed]
            let data = (try? JSONSerialization.data(withJSONObject: payloadObj)) ?? Data("{}".utf8)
            let json = String(data: data, encoding: .utf8) ?? "{}"
            let response = await bridgeHandler(session.sessionId, "getPhoneNumberConfirm", json)
            guard state.session?.sessionId == session.sessionId, state.phoneAuthPrompt?.id == prompt.id else { return }
            let res = MiniProgramHostPermissions.phoneReply(method: prompt.method,
                allowed: confirmed && scenePhase == .active, receipt: response)
            state.phoneAuthPrompt = nil
            if allow && !res.ok {
                let displayMsg = "获取手机号授权失败"
                state.toastIcon = "none"
                state.toastMask = false
                state.toastText = displayMsg
                Task { @MainActor in
                    try? await Task.sleep(for: .milliseconds(2500))
                    if state.toastText == displayMsg {
                        state.toastText = nil
                    }
                }
            }
            if let dualCoordinator {
                dualCoordinator.finishPhoneAuth(callbackId: prompt.callbackId, result: res)
            } else {
                let safeCb = (try? JSONSerialization.data(withJSONObject: [prompt.callbackId]))
                    .flatMap { String(data: $0, encoding: .utf8) }
                    .map { String($0.dropFirst().dropLast()) } ?? "\"\""
                let js = "window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), \(res.ok ? "true" : "false"), \(res.resultJSON));"
                _ = try? await webView?.evaluateJavaScript(js)
            }
        }
    }

    #if os(iOS)
    @ViewBuilder
    private func paymentOverlay(_ prompt: MiniProgramRuntimeState.PaymentPromptState) -> some View {
        let wechatGreen = Color(red: 0.027, green: 0.757, blue: 0.376)
        ZStack {
            Color.black.opacity(colorScheme == .dark ? 0.62 : 0.45)
                .ignoresSafeArea()
            VStack(spacing: 16) {
                HStack(spacing: 10) {
                    if let url = URL(string: prompt.appIconUrl), !prompt.appIconUrl.isEmpty {
                        AsyncImage(url: url) { phase in
                            if case .success(let image) = phase {
                                image.resizable().scaledToFill()
                            } else {
                                Circle().fill(wechatGreen.opacity(0.2))
                            }
                        }
                        .frame(width: 28, height: 28)
                        .clipShape(Circle())
                    }
                    Text(prompt.appName.isEmpty ? "小程序支付" : prompt.appName)
                        .font(.system(size: 16, weight: .semibold))
                        .lineLimit(1)
                    Spacer()
                    Text("微信支付")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(wechatGreen)
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(wechatGreen.opacity(0.12), in: Capsule())
                }

                if let qrImage = Self.paymentQRImage(qrCodeBase64: prompt.qrCodeBase64, qrUrl: prompt.qrUrl) {
                    Image(uiImage: qrImage)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                        .frame(width: 200, height: 200)
                        .padding(10)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                } else {
                    ProgressView()
                        .frame(width: 200, height: 200)
                }

                VStack(spacing: 4) {
                    Text(prompt.scanned ? "已扫码，请在微信内确认支付" : "请使用微信扫一扫完成支付")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundStyle(prompt.scanned ? wechatGreen : .primary)
                    if let error = prompt.handoffError {
                        Text(error).font(.footnote).foregroundStyle(.red)
                    }
                    if prompt.savedToAlbum {
                        Text("支付二维码已保存到相册，可在微信扫一扫中从相册选取")
                            .font(.system(size: 12))
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                    }
                }

                VStack(spacing: 10) {
                    Button {
                        openWeChatForPayment(prompt)
                    } label: {
                        Text(prompt.handingOff ? "处理中…" : (prompt.savedToAlbum ? "打开微信" : "保存二维码并打开微信"))
                            .font(.system(size: 16, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(maxWidth: .infinity)
                            .frame(height: 44)
                            .background(wechatGreen, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }

                    .disabled(prompt.handingOff)
                    Button {
                        finishPaymentPrompt(
                            prompt,
                            ok: false,
                            resultJSON: "{\"errMsg\":\"\(prompt.apiName):fail cancel\"}"
                        )
                    } label: {
                        Text("取消支付")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(.primary)
                            .frame(maxWidth: .infinity)
                            .frame(height: 42)
                            .background(adaptiveSecondaryButtonFill, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                }
            }
            .padding(20)
            .background(adaptiveDialogSurface, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .stroke(Color.primary.opacity(colorScheme == .dark ? 0.14 : 0.05), lineWidth: 0.5)
            )
            .shadow(color: .black.opacity(colorScheme == .dark ? 0.45 : 0.18), radius: 18, y: 6)
            .padding(.horizontal, 26)
            .task(id: prompt.id) {
                await pollPaymentStatus(prompt)
            }
        }
    }

    private func pollPaymentStatus(_ prompt: MiniProgramRuntimeState.PaymentPromptState) async {
        guard let session = state.session, session.sessionId == prompt.sessionId else { return }
        func fail(_ reason: String) {
            finishPaymentPrompt(prompt, ok: false, resultJSON:
                MiniProgramHostPermissions.json(["errMsg":"\(prompt.apiName):fail \(reason)"]))
        }
        guard Self.paymentQRImage(qrCodeBase64: prompt.qrCodeBase64, qrUrl: prompt.qrUrl) != nil else {
            fail("invalid qr")
            return
        }
        let deadline = ContinuousClock.now.advanced(by: .seconds(180))
        var failures = 0
        while !Task.isCancelled, state.paymentPrompt?.id == prompt.id, state.session?.sessionId == prompt.sessionId {
            guard scenePhase == .active, packageStatus == .ready else {
                try? await Task.sleep(for: .seconds(1))
                continue
            }
            guard ContinuousClock.now < deadline, failures < 3 else {
                fail("status unknown, check order before retry")
                return
            }
            var params: [String: Any] = ["uuid": prompt.uuid]
            if state.paymentPrompt?.scanned == true { params["last"] = 404 }
            let response = await bridgeHandler(session.sessionId, "requestPaymentPoll", MiniProgramHostPermissions.json(params))
            guard !Task.isCancelled, state.paymentPrompt?.id == prompt.id, state.session?.sessionId == prompt.sessionId else { return }
            switch MiniProgramPaymentPoll(response) {
            case .confirmed(let data):
                var obj: [String: Any] = ["errMsg":"\(prompt.apiName):ok"]
                obj["transitiveData"] = data
                finishPaymentPrompt(prompt, ok: true, resultJSON: MiniProgramHostPermissions.json(obj))
                return
            case .expired: fail("qr expired"); return
            case .cancelled: fail("cancel"); return
            case .scanned:
                state.paymentPrompt?.scanned = true
                failures = 0
            case .waiting: failures = 0
            case .unavailable: failures += 1
            }
            try? await Task.sleep(for: .seconds(1 + failures))
        }
    }

    private func openWeChatForPayment(_ prompt: MiniProgramRuntimeState.PaymentPromptState) {
        guard scenePhase == .active, state.paymentPrompt?.id == prompt.id,
              state.paymentPrompt?.handingOff == false, state.session?.sessionId == prompt.sessionId else { return }
        state.paymentPrompt?.handingOff = true
        state.paymentPrompt?.handoffError = nil
        Task { @MainActor in
            @MainActor func current() -> Bool {
                !Task.isCancelled && state.paymentPrompt?.id == prompt.id && state.session?.sessionId == prompt.sessionId
            }
            defer { if current() { state.paymentPrompt?.handingOff = false } }
            guard current() else { return }
            if !prompt.savedToAlbum {
                guard let image = Self.paymentQRImage(qrCodeBase64: prompt.qrCodeBase64, qrUrl: prompt.qrUrl) else {
                    state.paymentPrompt?.handoffError = "二维码暂不可用。"
                    return
                }
                let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
                guard current() else { return }
                guard status == .authorized || status == .limited else {
                    state.paymentPrompt?.handoffError = "未授权保存到相册，未打开微信。"
                    return
                }
                do {
                    try await PHPhotoLibrary.shared().performChanges {
                        PHAssetChangeRequest.creationRequestForAsset(from: image)
                    }
                } catch {
                    if current() { state.paymentPrompt?.handoffError = "二维码保存失败，未打开微信。" }
                    return
                }
                guard current() else { return }
                state.paymentPrompt?.savedToAlbum = true
            }
            guard current(), scenePhase == .active else { return }
            let scan = URL(string: "weixin://scanqrcode").flatMap { UIApplication.shared.canOpenURL($0) ? $0 : nil }
            if let url = scan ?? URL(string: "weixin://"), await UIApplication.shared.open(url) { return }
            if current() { state.paymentPrompt?.handoffError = "未能打开微信，请手动打开。" }
        }
    }

    private func finishPaymentPrompt(
        _ prompt: MiniProgramRuntimeState.PaymentPromptState,
        ok: Bool,
        resultJSON: String
    ) {
        guard state.paymentPrompt?.id == prompt.id, state.session?.sessionId == prompt.sessionId else { return }
        state.paymentPrompt = nil
        if let dualCoordinator {
            dualCoordinator.resolvePayment(callbackId: prompt.callbackId, ok: ok, resultJSON: resultJSON)
        } else {
            let safeCb = (try? JSONSerialization.data(withJSONObject: [prompt.callbackId]))
                .flatMap { String(data: $0, encoding: .utf8) }
                .map { String($0.dropFirst().dropLast()) } ?? "\"\""
            let js = "window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), \(ok ? "true" : "false"), \(resultJSON));"
            webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    private static func paymentQRImage(qrCodeBase64: String, qrUrl: String) -> UIImage? {
        if !qrCodeBase64.isEmpty {
            let stripped: String
            if let comma = qrCodeBase64.range(of: "base64,") {
                stripped = String(qrCodeBase64[comma.upperBound...])
            } else {
                stripped = qrCodeBase64
            }
            if let data = Data(base64Encoded: stripped, options: .ignoreUnknownCharacters),
               let img = UIImage(data: data) {
                return img
            }
        }
        guard !qrUrl.isEmpty, qrUrl.utf8.count <= 2048, let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(Data(qrUrl.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 10, y: 10))
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImage)
    }
    #endif

    private var defaultSystemBackground: Color {
        #if canImport(UIKit)
        Color(uiColor: .systemBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .windowBackgroundColor)
        #else
        .white
        #endif
    }

    private var adaptiveDialogSurface: Color {
        #if canImport(UIKit)
        Color(uiColor: .secondarySystemGroupedBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .windowBackgroundColor)
        #else
        .white
        #endif
    }

    private var adaptiveSecondaryButtonFill: Color {
        #if canImport(UIKit)
        Color(uiColor: .secondarySystemFill)
        #elseif canImport(AppKit)
        Color(nsColor: .controlBackgroundColor)
        #else
        Color(white: 0.94)
        #endif
    }

    private var navBgColor: Color {
        Color(hexString: state.navigationBackgroundHex) ?? defaultSystemBackground
    }

    private var navFgColor: Color {
        state.navigationTextLight ? .white : .black
    }

    private var navigationHeader: some View {
        HStack(spacing: 10) {
            if state.pageDepth > 1 || state.embeddedWebView?.canGoBack == true {
                Button {
                    if state.embeddedWebView?.processLost == false, let emb = state.embeddedWebViewInstance, emb.canGoBack {
                        emb.goBack()
                    } else if let dualCoordinator {
                        Task { @MainActor in
                            if await dualCoordinator.confirmHostLeave() { await dualCoordinator.backWhenReady() }
                        }
                    } else {
                        webView?.evaluateJavaScript("window.__wxNativeNavigateBack && window.__wxNativeNavigateBack();", completionHandler: nil)
                    }
                } label: {
                    Image(systemName: "chevron.left")
                        .font(.body.weight(.semibold))
                        .foregroundStyle(navFgColor)
                        .frame(width: 32, height: 32)
                }
            } else if state.showHomeButton {
                Button {
                    if let dualCoordinator {
                        let homePath = state.session?.appConfig.entryPagePath ?? "pages/index/index"
                        Task { @MainActor in
                            if await dualCoordinator.confirmHostLeave() { await dualCoordinator.reLaunch(url: homePath) }
                        }
                    } else {
                        webView?.evaluateJavaScript("window.__wxBootEntryPage__ && window.__wxBootEntryPage__();", completionHandler: nil)
                    }
                } label: {
                    Image(systemName: "house")
                        .font(.body.weight(.semibold))
                        .foregroundStyle(navFgColor)
                        .frame(width: 32, height: 32)
                }
            } else {
                Spacer().frame(width: 12)
            }

            HStack(spacing: 6) {
                if state.navigationLoading {
                    ProgressView()
                        .controlSize(.small)
                        .tint(navFgColor)
                }
                Text(state.navigationTitle)
                    .font(.headline)
                    .foregroundStyle(navFgColor)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            capsuleControl(fg: navFgColor, customBackdrop: false)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(navBgColor)
    }

    @ViewBuilder
    private func capsuleControl(fg: Color, customBackdrop: Bool) -> some View {
        let fgColor = customBackdrop ? Color.primary : fg
        HStack(spacing: 0) {
            Menu {
                if state.menu.options, let dualCoordinator, onShareCard != nil, state.menu.conversation {
                    Button {
                        dualCoordinator.triggerShareAppMessage()
                    } label: {
                        Label("转发给朋友", systemImage: "square.and.arrow.up")
                    }
                    if state.menu.timeline {
                        Button {
                            dualCoordinator.triggerShareAppMessage(timeline: true)
                        } label: {
                            Label("分享到朋友圈", systemImage: "circle.hexagongrid")
                        }
                    }
                }
                if let onMinimize {
                    Button {
                        onMinimize()
                    } label: {
                        Label("浮窗", systemImage: "rectangle.stack.badge.plus")
                    }
                }
                Button {
                    let routeText = state.activeRoute.isEmpty ? (launch.pagePath ?? "pages/index/index") : state.activeRoute
                    #if canImport(UIKit)
                    UIPasteboard.general.string = routeText
                    #elseif canImport(AppKit)
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(routeText, forType: .string)
                    #endif
                    state.toastIcon = "success"
                    state.toastText = "已复制页面路径"
                    Task { @MainActor in
                        try? await Task.sleep(for: .milliseconds(1400))
                        if state.toastText == "已复制页面路径" { state.toastText = nil }
                    }
                } label: {
                    Label("复制页面路径", systemImage: "doc.on.doc")
                }
                Button {
                    if let dualCoordinator {
                        Task { _ = await dualCoordinator.permissions.openSettings("{}", fromJS: false) }
                    } else {
                        state.showPermissionsSheet = true
                    }
                } label: {
                    Label("权限设置", systemImage: "lock.shield")
                }
                if let coord = dualCoordinator, onCloudSessionIsCurrent != nil {
                    Button(action: openCloudReview) {
                        Label("云开发", systemImage: "cloud")
                    }
                    .disabled(!coord.canReviewCloud || scenePhase != .active)
                }
                Button {
                    Task { @MainActor in
                        guard let handle = state.session else { return }
                        if let dualCoordinator {
                            guard await dualCoordinator.permissions.ask(
                                title: "清理这个小程序的数据？",
                                message: "将删除「\(handle.launchInfo.displayTitle)」的缓存、已保存文件、本机授权记录和网页数据。此操作不可撤销。",
                                allow: "清理", deny: "取消"
                            ), state.session?.sessionId == handle.sessionId else { return }
                        }
                        resumeMarker?.dismiss()
                        let local = dualCoordinator?.clearAllCaches() ?? true
                        var package = true
                        if !handle.launchInfo.isBuiltInDemo && handle.launchInfo.localWxapkgBase64 == nil {
                            let reply = await bridgeHandler(handle.sessionId, "clearCache", "{}")
                            package = reply.ok
                        }
                        let uuid = MiniProgramPolicy.dataStoreUUID(account: handle.launchInfo.storageAccount,
                                                                   appId: handle.launchInfo.appId)
                        let store = WKWebsiteDataStore(forIdentifier: uuid)
                        await store.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
                        guard state.session?.sessionId == handle.sessionId else { return }
                        let message = local && package ? "缓存已清理" : "部分数据未清理，请重试"
                        state.toastIcon = local && package ? "success" : "none"
                        state.toastText = message
                        try? await Task.sleep(for: .milliseconds(1400))
                        if state.toastText == message { state.toastText = nil }
                    }
                } label: {
                    Label("清理小程序缓存", systemImage: "trash")
                }
                Button {
                    state.showLaunchInspector = true
                } label: {
                    Label("查看启动参数", systemImage: "info.circle")
                }
                Button {
                    state.showAboutSheet = true
                } label: {
                    Label("关于小程序", systemImage: "app.badge")
                }
                Button {
                    if dualCoordinator != nil {
                        Task { @MainActor in
                            await loadMiniProgram()
                        }
                    } else {
                        webView?.reload()
                    }
                } label: {
                    Label("重新加载", systemImage: "arrow.clockwise")
                }
                if let rawWeb = launch.webUrl, let url = URL(string: rawWeb), let onFallbackWebURL {
                    Button {
                        onDismiss()
                        onFallbackWebURL(url)
                    } label: {
                        Label("用微信网页打开", systemImage: "safari")
                    }
                }
            } label: {
                Image(systemName: "ellipsis")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(fgColor)
                    .frame(width: 38, height: 28)
            }

            Divider()
                .frame(height: 16)
                .overlay(fgColor.opacity(0.25))

            Button {
                Task { @MainActor in
                    guard let dualCoordinator else { onDismiss();return }
                    if await dualCoordinator.confirmHostLeave(), self.dualCoordinator === dualCoordinator {
                        dualCoordinator.closeAfterSaving()
                    }
                }
            } label: {
                Image(systemName: "xmark.circle")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(fgColor)
                    .frame(width: 38, height: 28)
            }
        }
        .background {
            if customBackdrop {
                Capsule().fill(.ultraThinMaterial)
            } else {
                Capsule().fill(fgColor.opacity(0.10))
            }
        }
        .overlay(Capsule().stroke(fgColor.opacity(0.18), lineWidth: 0.5))
    }

    private var splashView: some View {
        let iconUrlStr = (state.session?.metadata.iconUrl ?? launch.iconUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return VStack(spacing: 14) {
            if let iconUrl = URL(string: iconUrlStr), !iconUrlStr.isEmpty {
                AsyncImage(url: iconUrl) { phase in
                    switch phase {
                    case .success(let image):
                        image
                            .resizable()
                            .scaledToFill()
                            .frame(width: 56, height: 56)
                            .clipShape(Circle())
                    default:
                        Image(systemName: "app.dashed")
                            .font(.system(size: 46))
                            .foregroundStyle(.green)
                            .frame(width: 56, height: 56)
                    }
                }
            } else {
                Image(systemName: "app.dashed")
                    .font(.system(size: 46))
                    .foregroundStyle(.green)
                    .frame(width: 56, height: 56)
            }
            Text(launch.displayTitle)
                .font(.title3.weight(.semibold))
            Text("\(launch.sceneDescription) · \(launch.appId.isEmpty ? (launch.username ?? "") : launch.appId)")
                .font(.caption)
                .foregroundStyle(.secondary)
            if state.session == nil {
                let stageMessage = (state.launchProgress?.message).flatMap { $0.isEmpty ? nil : $0 }
                    ?? "正在拉取并解包小程序…"
                if let fraction = state.launchProgress?.fraction {
                    VStack(spacing: 8) {
                        ProgressView(value: min(max(fraction, 0), 1))
                            .progressViewStyle(.linear)
                            .frame(maxWidth: 240)
                        Text(stageMessage)
                            .font(.subheadline)
                        let downloaded = Int64(state.launchProgress?.downloadedBytes ?? 0)
                        let pctText = "\(Int((min(max(fraction, 0), 1) * 100).rounded()))%"
                        if let total = state.launchProgress?.totalBytes, total > 0 {
                            let dStr = ByteCountFormatter.string(fromByteCount: downloaded, countStyle: .file)
                            let tStr = ByteCountFormatter.string(fromByteCount: Int64(total), countStyle: .file)
                            Text("\(dStr) / \(tStr) · \(pctText)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        } else {
                            Text(pctText)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.top, 8)
                } else {
                    VStack(spacing: 6) {
                        ProgressView(stageMessage)
                        if let downloaded = state.launchProgress?.downloadedBytes, downloaded > 0 {
                            let dStr = ByteCountFormatter.string(fromByteCount: Int64(downloaded), countStyle: .file)
                            Text("已下载 \(dStr)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.top, 8)
                }
                if let pkgLabel = state.launchProgress?.packageLabel, !pkgLabel.isEmpty {
                    Text(pkgLabel)
                        .font(.caption2)
                        .foregroundStyle(.tertiary)
                }
            } else {
                ProgressView("正在加载页面…")
                    .padding(.top, 8)
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(defaultSystemBackground)
    }

    private func errorView(message: String) -> some View {
        let logText = state.formattedDiagnosticLog(launch: launch, error: message)
        return ScrollView {
            VStack(spacing: 14) {
                Image(systemName: "exclamationmark.triangle")
                    .font(.system(size: 40))
                    .foregroundStyle(.orange)
                Text("小程序加载失败")
                    .font(.headline)
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 24)
                HStack(spacing: 12) {
                    Button("重试") {
                        Task { await loadMiniProgram() }
                    }
                    .buttonStyle(.borderedProminent)
                    Button {
                        #if canImport(UIKit)
                        UIPasteboard.general.string = logText
                        #elseif canImport(AppKit)
                        NSPasteboard.general.clearContents()
                        NSPasteboard.general.setString(logText, forType: .string)
                        #endif
                        state.copiedErrorLogs = true
                        Task { @MainActor in
                            try? await Task.sleep(for: .milliseconds(1500))
                            state.copiedErrorLogs = false
                        }
                    } label: {
                        Label(
                            state.copiedErrorLogs ? "已复制日志" : "复制日志",
                            systemImage: state.copiedErrorLogs ? "checkmark" : "doc.on.doc"
                        )
                    }
                    .buttonStyle(.bordered)
                    if let rawWeb = launch.webUrl, let url = URL(string: rawWeb), let onFallbackWebURL {
                        Button("打开备用网页") {
                            onDismiss()
                            onFallbackWebURL(url)
                        }
                        .buttonStyle(.bordered)
                    }
                }
                DisclosureGroup("查看错误日志") {
                    ScrollView {
                        Text(logText)
                            .font(.caption2.monospaced())
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .textSelection(.enabled)
                            .padding(10)
                    }
                    .frame(maxHeight: 220)
                    .background(Color.secondary.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                }
                .padding(.horizontal, 20)
                .padding(.top, 6)
            }
            .padding(24)
            .frame(maxWidth: .infinity)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(defaultSystemBackground)
    }

    private func tabBarView(_ tabBar: MiniProgramTabBarConfig) -> some View {
        let style = state.tabBarStyleOverride
        let normalHex = style?.color ?? tabBar.color
        let selectedHex = style?.selectedColor ?? tabBar.selectedColor ?? "#07c160"
        let bgHex = style?.backgroundColor ?? tabBar.backgroundColor ?? "#ffffff"
        let borderHex = style?.borderStyle == "white" ? Color.white.opacity(0.22) : Color.primary.opacity(0.12)
        return HStack(spacing: 0) {
            ForEach(Array(tabBar.list.enumerated()), id: \.element.id) { idx, item in
                let route = MiniProgramPolicy.normalizeRoute(item.pagePath)
                let selected = state.activeRoute == route || (state.activeRoute.isEmpty && item == tabBar.list.first)
                let override = state.tabBarItemOverrides[idx]
                let itemText = override?.text ?? item.text
                let iconB64 = selected
                    ? (override?.selectedIconBase64 ?? item.selectedIconData ?? override?.iconBase64 ?? item.iconData)
                    : (override?.iconBase64 ?? item.iconData)
                Button {
                    let safePath = item.pagePath.replacingOccurrences(of: "'", with: "")
                    if let dualCoordinator {
                        Task { @MainActor in
                            await dualCoordinator.tapTab(at: idx)
                        }
                    } else {
                        webView?.evaluateJavaScript("window.__wxNativeSwitchTab && window.__wxNativeSwitchTab('\(safePath)');", completionHandler: nil)
                    }
                } label: {
                    VStack(spacing: 3) {
                        ZStack(alignment: .topTrailing) {
                            if let iconB64, let iconImage = decodeBase64TabIcon(iconB64) {
                                iconImage
                                    .resizable()
                                    .scaledToFit()
                                    .frame(width: 22, height: 22)
                            }
                            if let badge = state.tabBarBadges[idx], !badge.isEmpty {
                                Text(badge)
                                    .font(.system(size: 10, weight: .semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(Color.red, in: Capsule())
                                    .offset(x: 10, y: -4)
                            } else if state.tabBarRedDots.contains(idx) {
                                Circle()
                                    .fill(Color.red)
                                    .frame(width: 8, height: 8)
                                    .offset(x: 4, y: -2)
                            }
                        }
                        Text(itemText)
                            .font(.caption.weight(selected ? .semibold : .regular))
                            .foregroundStyle(
                                selected
                                    ? (Color(hexString: selectedHex) ?? .green)
                                    : (normalHex.flatMap { Color(hexString: $0) } ?? .secondary)
                            )
                    }
                    .frame(maxWidth: .infinity, minHeight: 44)
                }
            }
        }
        .background(Color(hexString: bgHex) ?? defaultSystemBackground)
        .overlay(alignment: .top) { Rectangle().fill(borderHex).frame(height: 0.5) }
    }

    private var launchInspectorSheet: some View {
        NavigationStack {
            List {
                Section("小程序标识") {
                    LabeledContent("名称", value: launch.displayTitle)
                    LabeledContent("AppID", value: launch.appId.isEmpty ? "待解析" : launch.appId)
                    if let user = launch.username, !user.isEmpty {
                        LabeledContent("原始 ID", value: user)
                    }
                    if let ver = state.session?.metadata.appVersion ?? launch.version {
                        LabeledContent("版本", value: "v\(ver)")
                    }
                    LabeledContent("版本类型", value: "\(launch.versionType)")
                }
                Section("微信携带的启动信息") {
                    LabeledContent("场景值", value: "\(launch.scene) (\(launch.sceneDescription))")
                    LabeledContent("目标页面", value: launch.pagePath ?? "默认首页")
                    if let ticket = launch.shareTicket, !ticket.isEmpty {
                        LabeledContent("ShareTicket", value: ticket)
                    }
                    if let peer = launch.chatPeerId, !peer.isEmpty {
                        LabeledContent("来源会话", value: peer)
                    }
                    if let acc = launch.accountUsername, !acc.isEmpty {
                        LabeledContent("登录账号", value: acc)
                    }
                }
                if !launch.query.isEmpty {
                    Section("页面参数 (Query)") {
                        ForEach(launch.query.keys.sorted(), id: \.self) { k in
                            LabeledContent(k, value: launch.query[k] ?? "")
                        }
                    }
                }
                if !state.diagnosticLogs.isEmpty {
                    Section {
                        ForEach(Array(state.diagnosticLogs.enumerated()), id: \.offset) { _, line in
                            Text(line)
                                .font(.caption2.monospaced())
                                .textSelection(.enabled)
                        }
                    } header: {
                        HStack {
                            Text("运行诊断日志")
                            Spacer()
                            #if canImport(UIKit)
                            Button("复制") {
                                UIPasteboard.general.string = state.diagnosticLogs.joined(separator: "\n")
                            }
                            .font(.caption)
                            #elseif canImport(AppKit)
                            Button("复制") {
                                NSPasteboard.general.clearContents()
                                NSPasteboard.general.setString(state.diagnosticLogs.joined(separator: "\n"), forType: .string)
                            }
                            .font(.caption)
                            #endif
                        }
                    }
                }
            }
            .navigationTitle("启动上下文")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("关闭") { state.showLaunchInspector = false }
                }
            }
        }
    }

    private func decodeBase64TabIcon(_ raw: String) -> Image? {
        let b64 = raw.components(separatedBy: ",").last ?? raw
        guard let data = Data(base64Encoded: b64, options: .ignoreUnknownCharacters) else { return nil }
        #if canImport(UIKit)
        guard let img = UIImage(data: data) else { return nil }
        return Image(uiImage: img)
        #elseif canImport(AppKit)
        guard let img = NSImage(data: data) else { return nil }
        return Image(nsImage: img)
        #else
        return nil
        #endif
    }

    private func evalModalReply(callbackId: String, confirm: Bool, content: String? = nil) {
        if let dualCoordinator {
            dualCoordinator.resolveModal(callbackId: callbackId, confirm: confirm, content: content)
            return
        }
        var obj: [String: Any] = [
            "confirm": confirm,
            "cancel": !confirm,
            "errMsg": "showModal:ok"
        ]
        if let content {
            obj["content"] = content
        }
        let json = MiniProgramScriptBridge.jsonString(obj)
        let safeCb = MiniProgramScriptBridge.jsStringLiteral(callbackId)
        let js = "window.__wxBridgeCallback && window.__wxBridgeCallback(\(safeCb), true, \(json));"
        guard let webView else {
            let entry = "[showModal] webView nil for callback \(callbackId)"
            let logger = Logger(subsystem: "dev.agentwechat.xiaomei", category: "MiniProgram")
            logger.error("\(entry, privacy: .public)")
            state.diagnosticLogs.append(entry)
            if state.diagnosticLogs.count > 80 {
                state.diagnosticLogs.removeFirst(state.diagnosticLogs.count - 80)
            }
            return
        }
        webView.evaluateJavaScript(js, completionHandler: nil)
    }

    private var aboutSheet: some View {
        NavigationStack {
            List {
                Section("基本信息") {
                    LabeledContent("名称", value: state.session?.metadata.nickname.isEmpty == false ? (state.session?.metadata.nickname ?? launch.displayTitle) : launch.displayTitle)
                    LabeledContent("AppID", value: state.session?.launchInfo.appId ?? launch.appId)
                    if let ver = state.session?.metadata.appVersion ?? launch.version {
                        LabeledContent("版本号", value: "v\(ver)")
                    }
                    if let sig = state.session?.metadata.signature, !sig.isEmpty {
                        LabeledContent("简介", value: sig)
                    }
                }
            }
            .navigationTitle("关于小程序")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { state.showAboutSheet = false }
                }
            }
        }
    }

    private var permissionsSheet: some View {
        let scopes = Set(MiniProgramHostPermissions.titles.keys).union(state.localScopeOverrides.keys).sorted()
        return NavigationStack {
            List {
                if state.permissionsLoading { ProgressView("正在获取授权状态") }
                if let error = state.permissionError { Text(error).foregroundStyle(.secondary) }
                Section("小程序授权开关") {
                    ForEach(scopes, id: \.self) { key in
                        Toggle(MiniProgramHostPermissions.titles[key] ?? key, isOn: Binding(
                            get: { state.localScopeOverrides[key] ?? false },
                            set: { newVal in
                                if let dualCoordinator {
                                    Task { await dualCoordinator.permissions.change(key, granted: newVal) }
                                } else { state.localScopeOverrides[key] = newVal }
                            }
                        ))
                        .disabled(state.permissionsLoading || state.pendingScopeChanges.contains(key))
                    }
                }
                if !state.rememberedSubscriptions.isEmpty {
                    Section {
                        ForEach(state.rememberedSubscriptions.values.sorted { $0.id < $1.id }) { item in
                            HStack {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(verbatim: item.title)
                                    Text(item.frequency + (item.allowed ? " · 允许" : " · 拒绝"))
                                        .font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                Button("恢复询问") { dualCoordinator?.permissions.forgetSubscription(item.id) }
                                    .buttonStyle(.borderless)
                            }
                        }
                    } header: {
                        Text("已记住的订阅选择")
                    } footer: {
                        Text("恢复询问只清除本机选择，不会取消已订阅的通知。")
                    }
                }
                if let snapshot = state.subscriptionSnapshot {
                    Section("订阅消息（当前状态）") {
                        LabeledContent("消息总开关", value: snapshot.enabled ? "开启" : "关闭")
                        ForEach(snapshot.items) { item in
                            LabeledContent(item.title, value: item.label)
                        }
                    }
                }
                Section("说明") {
                    Text("可在上方或系统设置中调整位置、相册、相机及用户信息权限。")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                #if canImport(UIKit)
                Section {
                    Button("前往系统设置") {
                        if let url = URL(string: UIApplication.openSettingsURLString) {
                            UIApplication.shared.open(url)
                        }
                    }
                }
                #endif
            }
            .navigationTitle("权限设置")
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") {
                        if let dualCoordinator { dualCoordinator.permissions.closeSettings() }
                        else { state.showPermissionsSheet = false }
                    }
                    .disabled(state.permissionsLoading || !state.pendingScopeChanges.isEmpty)
                }
            }
        }
    }

    private func openCloudReview() {
        guard let coord = dualCoordinator, let handle = state.session, let account = handle.launchInfo.accountUsername,
              let check = onCloudSessionIsCurrent, check(account), scenePhase == .active,
              coord.canReviewCloud, cloudReview == nil else { return }
        coord.permissions.presentingSystemPanel = true
        cloudReview = MiniProgramCloudReview(
            session: handle, runtime: runtimeGeneration, game: coord.isMiniGame, current: { check(account) })
        showingCloudReview = true
    }

    private func finishCloudReview() {
        guard let review = cloudReview else { return }
        cloudReview = nil
        guard let coord = dualCoordinator, review.runtime == runtimeGeneration,
            review.session.sessionId == state.session?.sessionId, review.game == coord.isMiniGame
        else { return }
        coord.permissions.presentingSystemPanel = false
        guard review.approval != nil, scenePhase == .active, review.current() else { return }
        let phase = foregroundStamp
        Task { @MainActor in
            @MainActor func current() -> Bool {
                phase == foregroundStamp && review.runtime == runtimeGeneration && coord.canReviewCloud &&
                    scenePhase == .active && review.current()
            }
            guard current(), await coord.confirmHostLeave(), current() else { return }
            await loadMiniProgram(cloud: review)
        }
    }

    private func reenterGame(_ old: MiniProgramDualRuntimeCoordinator, ticket: UUID) async {
        guard scenePhase == .active, packageStatus == .ready, dualCoordinator === old, state === old.state,
              let next = old.replacementGame(for: ticket, readiness: foregroundStatus) else { return }
        // Keep the same session binding. Closing it here would invalidate
        // the next asset read. Only final dismissal calls closeSession.
        runtimeGeneration = UUID()
        showingCloudReview = false
        cloudReview = nil
        state = next.state
        dualCoordinator = next
        observer.updateDualCoordinator(next)
        await next.launch()
    }

    private func releaseMiniProgram() {
        showingCloudReview = false
        cloudReview = nil
        runtimeGeneration = UUID()
        retainedLaunchID = nil
        resumeMarker?.dismiss()
        resumeMarker = nil
        observer.updateDualCoordinator(nil)
        state.gameReentryID = nil
        dualCoordinator?.teardown()
        dualCoordinator = nil
        if let sid = state.session?.sessionId, !MiniProgramBuiltInCatalog.isBuiltInSessionId(sid) {
            let handler = bridgeHandler
            Task { _ = await handler(sid, "closeSession", "{}") }
        }
        state.session = nil
    }

    private func loadMiniProgram(cloud review: MiniProgramCloudReview? = nil) async {
        let phase = foregroundStamp
        releaseMiniProgram()
        let stamp = runtimeGeneration
        retainedLaunchID = launch.id
        state.menu = .init()
        state.pageAppearance = .init()
        state.tabBarHidden = false
        state.tabBarBadges.removeAll()
        state.tabBarRedDots.removeAll()
        state.tabBarItemOverrides.removeAll()
        state.tabBarStyleOverride = nil
        state.navigationTitle = launch.displayTitle
        state.loading = true
        state.webContentReady = false
        state.viewRecoveryPendingRetry = false
        state.errorMessage = nil
        state.launchProgress = nil
        state.launchLogs = []
        state.copiedErrorLogs = false
        state.embeddedWebView = nil
        state.embeddedWebViewInstance = nil
        do {
            let handle: MiniProgramSessionHandle
            if let launchWithProgress {
                let targetState = state
                handle = try await launchWithProgress(launch) { [weak targetState] progress in
                    Task { @MainActor in
                        guard let targetState, stamp == runtimeGeneration else { return }
                        targetState.launchProgress = progress
                        if !progress.logs.isEmpty {
                            targetState.launchLogs = progress.logs
                        }
                    }
                }
            } else {
                handle = try await launcher(launch)
            }
            guard !Task.isCancelled, stamp == runtimeGeneration else {
                if !MiniProgramBuiltInCatalog.isBuiltInSessionId(handle.sessionId) {
                    let handler = bridgeHandler
                    Task { _ = await handler(handle.sessionId, "closeSession", "{}") }
                }
                return
            }
            if !MiniProgramBuiltInCatalog.isBuiltInSessionId(handle.sessionId) {
                let coord = MiniProgramDualRuntimeCoordinator(
                    session: handle,
                    state: state,
                    assetLoader: assetLoader,
                    bridgeHandler: bridgeHandler,
                    onClose: onDismiss,
                    onApplyUpdate: { await loadMiniProgram() }
                )
                coord.packageReadiness = foregroundStatus
                coord.onChildReturnExtraData = onReturnExtraData
                coord.onOpenChannels = onOpenChannels
                coord.onOpenWebURL = onOpenWebURL ?? onFallbackWebURL
                coord.onOpenOfficialAccount = onOpenOfficialAccount
                coord.canChooseAttachments = onChooseAttachments != nil
                self.dualCoordinator = coord
                observer.updateDualCoordinator(coord)
                state.session = handle
                if let review {
                    guard let grant = review.approval, phase == foregroundStamp, scenePhase == .active,
                          coord.configureCloud(grant, owner: review.current) else {
                        releaseMiniProgram()
                        state.errorMessage = "账号、小程序版本或环境已变化，请重新打开并确认云开发授权。"
                        state.loading = false
                        return
                    }
                    review.approval = nil
                } else {
                    coord.configureWeChatCloud()
                }
                if !handle.metadata.nickname.isEmpty && (launch.title ?? "").isEmpty {
                    state.navigationTitle = handle.metadata.nickname
                }
                if scenePhase == .background { coord.notifyAppBackground() }
                else if scenePhase != .active { coord.notifySceneInactive() }
                else { coord.notifyAppForeground(when: packageStatus) }
                if var p = state.launchProgress {
                    p.stage = "booting"
                    p.message = "正在启动并渲染小程序页面…"
                    p.fraction = 1.0
                    if let total = p.totalBytes { p.downloadedBytes = total }
                    state.launchProgress = p
                }
                state.launchLogs.append("[boot] download_done -> booting")
                await coord.launch()
            } else {
                state.session = handle
                if let builtIn = MiniProgramBuiltInCatalog.app(forSessionId: handle.sessionId) {
                    state.navigationBackgroundHex = builtIn.navigationBackgroundHex
                    state.navigationTextLight = builtIn.navigationTextLight
                    let entryRoute = MiniProgramPolicy.normalizeRoute(handle.appConfig.entryPagePath ?? "pages/index/index")
                    if state.activeRoute.isEmpty { state.activeRoute = entryRoute }
                    if let tabList = handle.appConfig.tabBar?.list, !tabList.isEmpty {
                        state.activeRouteIsTabBar = tabList.contains {
                            MiniProgramPolicy.normalizeRoute($0.pagePath) == state.activeRoute
                        }
                    } else {
                        state.activeRouteIsTabBar = false
                    }
                }
                if !handle.metadata.nickname.isEmpty && (launch.title ?? "").isEmpty {
                    state.navigationTitle = handle.metadata.nickname
                }
                state.loading = false
            }
        } catch {
            guard stamp == runtimeGeneration, !Task.isCancelled else { return }
            if let launchError = error as? MiniProgramLaunchError {
                if !launchError.logs.isEmpty {
                    state.launchLogs = launchError.logs
                }
                state.errorMessage = launchError.message
            } else {
                let message = error is CancellationError
                    ? "打开小程序时连接已切换，请重试。" : error.localizedDescription
                state.launchLogs.append("[swift] \(message)")
                state.errorMessage = message
            }
            state.loading = false
        }
    }
}

extension Color {
    init?(hexString: String) {
        var hex = hexString.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "#", with: "")
        if hex.count == 3 {
            hex = hex.map { "\($0)\($0)" }.joined()
        }
        if hex.count == 8, let val = UInt64(hex, radix: 16) {
            let a = Double((val >> 24) & 0xff) / 255.0
            let r = Double((val >> 16) & 0xff) / 255.0
            let g = Double((val >> 8) & 0xff) / 255.0
            let b = Double(val & 0xff) / 255.0
            self.init(red: r, green: g, blue: b, opacity: a)
            return
        }
        guard hex.count == 6, let val = UInt64(hex, radix: 16) else { return nil }
        let r = Double((val >> 16) & 0xff) / 255.0
        let g = Double((val >> 8) & 0xff) / 255.0
        let b = Double(val & 0xff) / 255.0
        self.init(red: r, green: g, blue: b)
    }
}

private struct MiniProgramImagePreviewOverlay: View {
    let preview: MiniProgramRuntimeState.ImagePreviewState
    let onDismiss: () -> Void
    @State private var selection: Int

    let coordinator: MiniProgramDualRuntimeCoordinator?

    init(preview: MiniProgramRuntimeState.ImagePreviewState, coordinator: MiniProgramDualRuntimeCoordinator?,
         onDismiss: @escaping () -> Void) {
        self.coordinator = coordinator
        self.preview = preview
        self.onDismiss = onDismiss
        self._selection = State(initialValue: preview.currentIndex)
    }

    var body: some View {
        ZStack(alignment: .topTrailing) {
            Color.black.ignoresSafeArea()
            TabView(selection: $selection) {
                ForEach(Array(preview.urls.enumerated()), id: \.offset) { idx, rawUrl in
                    Group {
                        #if canImport(AVKit)
                        if preview.videoIndices.contains(idx), let coordinator {
                            if selection == idx { MiniProgramPreviewVideo(coordinator:coordinator, source:rawUrl) }
                            else { Color.black }
                        } else {
                            imageItem(rawUrl).onTapGesture(perform:onDismiss)
                        }
                        #else
                        imageItem(rawUrl).onTapGesture(perform:onDismiss)
                        #endif
                    }.tag(idx)
                }
            }
            #if os(iOS)
            .tabViewStyle(.page(indexDisplayMode: .automatic))
            #endif
            Button(action: onDismiss) {
                Image(systemName: "xmark.circle.fill")
                    .font(.title)
                    .foregroundStyle(.white.opacity(0.9))
                    .padding(16)
            }
        }
    }

    @ViewBuilder
    private func imageItem(_ rawUrl: String) -> some View {
        if rawUrl.hasPrefix("data:"),
           let comma = rawUrl.firstIndex(of: ","),
           let data = Data(base64Encoded: String(rawUrl[rawUrl.index(after: comma)...])) {
            #if canImport(UIKit)
            if let uiImg = UIImage(data: data) {
                Image(uiImage: uiImg).resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                Image(systemName: "photo").foregroundStyle(.white.opacity(0.5))
            }
            #elseif canImport(AppKit)
            if let nsImg = NSImage(data: data) {
                Image(nsImage: nsImg).resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                Image(systemName: "photo").foregroundStyle(.white.opacity(0.5))
            }
            #endif
        } else if let coordinator {
            MiniProgramPreviewImage(coordinator: coordinator, source: rawUrl)
        } else if let url = URL(string: rawUrl), url.scheme == "https" {
            AsyncImage(url: url) { phase in
                switch phase {
                case .success(let image):
                    image.resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: .infinity)
                case .failure:
                    Image(systemName: "photo").font(.largeTitle).foregroundStyle(.white.opacity(0.5))
                default:
                    ProgressView().tint(.white)
                }
            }
        }
    }
}

#if canImport(AVKit)
private struct MiniProgramPreviewVideo: View {
    let coordinator: MiniProgramDualRuntimeCoordinator
    let source: String
    @Environment(\.scenePhase) private var phase
    @State private var player: AVPlayer?
    @State private var file: URL?
    @State private var failed = false

    private func stop() {
        player?.pause()
        player?.replaceCurrentItem(with:nil)
        player = nil
        if let file { try? FileManager.default.removeItem(at:file) }
        file = nil
    }

    var body: some View {
        Group {
            if let player { VideoPlayer(player:player) }
            else if failed { Text("视频不可用").foregroundStyle(.white) }
            else { ProgressView().tint(.white) }
        }
        .task(id:source) {
            stop()
            failed = false
            guard let bytes = await coordinator.loadMediaData(source,limit:100 * 1024 * 1024),
                  !Task.isCancelled, let ext = MiniProgramVideo.container(bytes) else {
                if !Task.isCancelled { failed = true }
                return
            }
            let url = FileManager.default.temporaryDirectory.appendingPathComponent("lt-preview-\(UUID().uuidString).\(ext)")
            do {
                try bytes.write(to:url,options:.withoutOverwriting)
                let asset = MiniProgramVideo.asset(url)
                guard try await asset.load(.isPlayable), !(try await asset.loadTracks(withMediaType:.video)).isEmpty,
                      !Task.isCancelled else { throw MiniProgramVideo.Failure.unsupported }
                file = url
                player = AVPlayer(playerItem:AVPlayerItem(asset:asset))
            } catch {
                try? FileManager.default.removeItem(at:url)
                if !Task.isCancelled { failed = true }
            }
        }
        .onChange(of: phase) { _, newPhase in if newPhase != .active { player?.pause() } }
        .onDisappear { stop() }
    }
}
#endif

private struct MiniProgramPreviewImage: View {
    let coordinator: MiniProgramDualRuntimeCoordinator
    let source: String
    @State private var image: Image?
    @State private var failed = false

    var body: some View {
        Group {
            if let image { image.resizable().scaledToFit() }
            else if failed { Text("图片不可用").foregroundStyle(.white) }
            else { ProgressView().tint(.white) }
        }
        .task(id: source) {
            image = nil
            failed = false
            if let data = await coordinator.loadMediaData(source), !Task.isCancelled {
                #if canImport(UIKit)
                if let value = UIImage(data: data) { image = Image(uiImage: value) }
                #elseif canImport(AppKit)
                if let value = NSImage(data: data) { image = Image(nsImage: value) }
                #endif
            }
            if !Task.isCancelled { failed = image == nil }
        }
    }
}

private struct MiniProgramLocationPickerSheet: View {
    @State private var name: String
    @State private var address: String
    let picker: MiniProgramRuntimeState.LocationPickerState
    let onFinish: (MiniProgramRuntimeState.LocationPickerState?) -> Void

    init(
        picker: MiniProgramRuntimeState.LocationPickerState,
        onFinish: @escaping (MiniProgramRuntimeState.LocationPickerState?) -> Void
    ) {
        self.picker = picker
        self.onFinish = onFinish
        self._name = State(initialValue: picker.name)
        self._address = State(initialValue: picker.address)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("当前位置") {
                    TextField("位置名称", text: $name)
                    TextField("详细地址", text: $address)
                }
                Section("坐标 (GCJ-02)") {
                    LabeledContent("纬度", value: String(format: "%.6f", picker.latitude))
                    LabeledContent("经度", value: String(format: "%.6f", picker.longitude))
                }
            }
            .navigationTitle("选择位置")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { onFinish(nil) }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("确定") {
                        var updated = picker
                        updated.name = name.trimmingCharacters(in: .whitespacesAndNewlines)
                        updated.address = address.trimmingCharacters(in: .whitespacesAndNewlines)
                        onFinish(updated)
                    }
                }
            }
        }
    }
}

#if canImport(CoreLocation)
@MainActor
final class MiniProgramLocationBridge: NSObject, CLLocationManagerDelegate {
    struct LocationPayload: Sendable {
        let latitude: Double
        let longitude: Double
        let speed: Double
        let accuracy: Double
        let altitude: Double
        let verticalAccuracy: Double
        let horizontalAccuracy: Double
    }

    enum LocationResult: Sendable {
        case success(LocationPayload)
        case failure(String)
    }

    private let manager = CLLocationManager()
    var reducedAccuracy: Bool { manager.accuracyAuthorization == .reducedAccuracy }
    private var authContinuations: [UUID: CheckedContinuation<Bool, Never>] = [:]
    private var locContinuations: [UUID: (type: String, fuzzy: Bool, cont: CheckedContinuation<LocationResult, Never>)] = [:]
    private var lastLocation: CLLocation?
    private var authTimeoutTask: Task<Void, Never>?
    private var requestTimeoutTask: Task<Void, Never>?
    private var updateType: String = "gcj02"
    private var onContinuousChange: ((LocationPayload) -> Void)?
    private var onContinuousError: ((String) -> Void)?

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyNearestTenMeters
    }

    private nonisolated static func rawTuple(from loc: CLLocation) -> (lat: Double, lon: Double, speed: Double, acc: Double, alt: Double, vAcc: Double, hAcc: Double) {
        (
            lat: loc.coordinate.latitude,
            lon: loc.coordinate.longitude,
            speed: max(0, loc.speed),
            acc: max(0, loc.horizontalAccuracy),
            alt: loc.altitude,
            vAcc: max(0, loc.verticalAccuracy),
            hAcc: max(0, loc.horizontalAccuracy)
        )
    }

    func authorizationBool() -> Bool? {
        #if os(iOS)
        let okStatuses: [CLAuthorizationStatus] = [.authorizedWhenInUse, .authorizedAlways]
        #else
        let okStatuses: [CLAuthorizationStatus] = [.authorizedAlways, .authorized]
        #endif
        let status = manager.authorizationStatus
        if okStatuses.contains(status) { return true }
        if status == .denied || status == .restricted { return false }
        return nil
    }

    func requestAuthorization() async -> Bool {
        if let determined = authorizationBool() {
            return determined
        }
        guard !Task.isCancelled else { return false }
        let waiterId = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { cont in
                if Task.isCancelled {
                    cont.resume(returning: false)
                    return
                }
                let shouldPrompt = authContinuations.isEmpty
                authContinuations[waiterId] = cont
                if shouldPrompt {
                    manager.requestWhenInUseAuthorization()
                    authTimeoutTask?.cancel()
                    authTimeoutTask = Task { @MainActor [weak self] in
                        try? await Task.sleep(for: .seconds(15))
                        guard let self, !Task.isCancelled, !self.authContinuations.isEmpty else { return }
                        let resolved = self.authorizationBool() ?? false
                        let pending = Array(self.authContinuations.values)
                        self.authContinuations.removeAll()
                        self.authTimeoutTask = nil
                        for waiter in pending {
                            waiter.resume(returning: resolved)
                        }
                    }
                }
            }
        } onCancel: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, let waiter = self.authContinuations.removeValue(forKey: waiterId) else { return }
                if self.authContinuations.isEmpty {
                    self.authTimeoutTask?.cancel()
                    self.authTimeoutTask = nil
                }
                waiter.resume(returning: false)
            }
        }
    }

    func requestLocation(type: String, fuzzy: Bool) async -> LocationResult {
        let authorized = await requestAuthorization()
        guard authorized else {
            return .failure("auth deny")
        }
        guard !Task.isCancelled else {
            return .failure("cancelled")
        }
        if let cached = lastLocation ?? manager.location,
           cached.horizontalAccuracy >= 0,
           abs(cached.timestamp.timeIntervalSinceNow) < 60 {
            return .success(formatPayload(raw: Self.rawTuple(from: cached), type: type, fuzzy: fuzzy))
        }
        manager.desiredAccuracy = fuzzy ? kCLLocationAccuracyHundredMeters : kCLLocationAccuracyNearestTenMeters
        let waiterId = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { cont in
                if Task.isCancelled {
                    cont.resume(returning: .failure("cancelled"))
                    return
                }
                let shouldTrigger = locContinuations.isEmpty
                locContinuations[waiterId] = (type: type, fuzzy: fuzzy, cont: cont)
                if shouldTrigger {
                    manager.requestLocation()
                    requestTimeoutTask?.cancel()
                    requestTimeoutTask = Task { @MainActor [weak self] in
                        try? await Task.sleep(for: .seconds(8))
                        guard let self, !Task.isCancelled, !self.locContinuations.isEmpty else { return }
                        let pending = Array(self.locContinuations.values)
                        self.locContinuations.removeAll()
                        self.requestTimeoutTask = nil
                        if let fallback = self.lastLocation ?? self.manager.location,
                           fallback.horizontalAccuracy >= 0 {
                            let raw = Self.rawTuple(from: fallback)
                            for req in pending {
                                req.cont.resume(returning: .success(self.formatPayload(raw: raw, type: req.type, fuzzy: req.fuzzy)))
                            }
                        } else {
                            for req in pending {
                                req.cont.resume(returning: .failure("timeout"))
                            }
                        }
                    }
                }
            }
        } onCancel: { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, let req = self.locContinuations.removeValue(forKey: waiterId) else { return }
                if self.locContinuations.isEmpty {
                    self.requestTimeoutTask?.cancel()
                    self.requestTimeoutTask = nil
                }
                req.cont.resume(returning: .failure("cancelled"))
            }
        }
    }

    func startUpdating(
        type: String, background:Bool = false,
        onChange: @escaping (LocationPayload) -> Void,
        onError: @escaping (String) -> Void
    ) {
        updateType = type
        onContinuousChange = onChange
        onContinuousError = onError
        #if os(iOS)
        let allowed = background && MiniProgramDeviceAccess.locationDeclared
        manager.showsBackgroundLocationIndicator = allowed
        if MiniProgramDeviceAccess.locationDeclared { manager.allowsBackgroundLocationUpdates = allowed }
        #endif
        manager.startUpdatingLocation()
    }

    func stopUpdating() {
        onContinuousChange = nil
        onContinuousError = nil
        manager.stopUpdatingLocation()
        #if os(iOS)
        if MiniProgramDeviceAccess.locationDeclared { manager.allowsBackgroundLocationUpdates = false }
        manager.showsBackgroundLocationIndicator = false
        #endif
    }

    func cancelAll() {
        stopUpdating()
        authTimeoutTask?.cancel()
        authTimeoutTask = nil
        requestTimeoutTask?.cancel()
        requestTimeoutTask = nil
        if !authContinuations.isEmpty {
            let pendingAuth = Array(authContinuations.values)
            authContinuations.removeAll()
            for waiter in pendingAuth {
                waiter.resume(returning: false)
            }
        }
        if !locContinuations.isEmpty {
            let pendingLoc = Array(locContinuations.values)
            locContinuations.removeAll()
            for req in pendingLoc {
                req.cont.resume(returning: .failure("cancelled"))
            }
        }
    }

    private func formatPayload(
        raw: (lat: Double, lon: Double, speed: Double, acc: Double, alt: Double, vAcc: Double, hAcc: Double),
        type: String,
        fuzzy: Bool
    ) -> LocationPayload {
        let coord = (type == "wgs84")
            ? (latitude: raw.lat, longitude: raw.lon)
            : Self.wgs84ToGcj02(lat: raw.lat, lon: raw.lon)
        let lat = fuzzy ? (coord.latitude * 200.0).rounded() / 200.0 : coord.latitude
        let lon = fuzzy ? (coord.longitude * 200.0).rounded() / 200.0 : coord.longitude
        return LocationPayload(
            latitude: lat,
            longitude: lon,
            speed: raw.speed,
            accuracy: raw.acc,
            altitude: raw.alt,
            verticalAccuracy: raw.vAcc,
            horizontalAccuracy: raw.hAcc
        )
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor [weak self] in
            guard let self else { return }
            #if os(iOS)
            let okStatuses: [CLAuthorizationStatus] = [.authorizedWhenInUse, .authorizedAlways]
            #else
            let okStatuses: [CLAuthorizationStatus] = [.authorizedAlways, .authorized]
            #endif
            guard status != .notDetermined else { return }
            let granted = okStatuses.contains(status)
            if !granted,let report = self.onContinuousError {
                self.stopUpdating()
                report("location authorization revoked")
            }
            self.authTimeoutTask?.cancel()
            self.authTimeoutTask = nil
            let pending = Array(authContinuations.values)
            authContinuations.removeAll()
            for cont in pending { cont.resume(returning: granted) }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let last = locations.last else { return }
        let raw = Self.rawTuple(from: last)
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.lastLocation = last
            self.requestTimeoutTask?.cancel()
            self.requestTimeoutTask = nil
            let pending = Array(locContinuations.values)
            locContinuations.removeAll()
            for req in pending {
                req.cont.resume(returning: .success(formatPayload(raw: raw, type: req.type, fuzzy: req.fuzzy)))
            }
            if let onContinuousChange {
                onContinuousChange(formatPayload(raw: raw, type: updateType, fuzzy: false))
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: any Error) {
        let msg = error.localizedDescription
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.requestTimeoutTask?.cancel()
            self.requestTimeoutTask = nil
            let pending = Array(locContinuations.values)
            locContinuations.removeAll()
            if let fallback = self.lastLocation ?? self.manager.location,
               fallback.horizontalAccuracy >= 0 {
                let raw = Self.rawTuple(from: fallback)
                for req in pending {
                    req.cont.resume(returning: .success(formatPayload(raw: raw, type: req.type, fuzzy: req.fuzzy)))
                }
            } else {
                for req in pending {
                    req.cont.resume(returning: .failure(msg))
                }
            }
            onContinuousError?(msg)
        }
    }

    static func reverseGeocode(lat: Double, lon: Double) async -> (name: String, address: String) {
        let geocoder = CLGeocoder()
        let location = CLLocation(latitude: lat, longitude: lon)
        guard let placemarks = try? await geocoder.reverseGeocodeLocation(location),
              let pm = placemarks.first else {
            return ("", "")
        }
        let name = pm.name ?? pm.thoroughfare ?? pm.locality ?? ""
        let parts = [pm.administrativeArea, pm.locality, pm.subLocality, pm.thoroughfare, pm.subThoroughfare]
            .compactMap { $0 }
            .filter { !$0.isEmpty }
        var dedup: [String] = []
        for p in parts where dedup.last != p { dedup.append(p) }
        return (name, dedup.joined())
    }

    private static func outOfChina(lat: Double, lon: Double) -> Bool {
        lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271
    }

    private static func transformDelta(lat: Double, lon: Double) -> (dLat: Double, dLon: Double) {
        let a = 6378245.0
        let ee = 0.00669342162296594323
        let x = lon - 105.0
        let y = lat - 35.0
        var dLat = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        dLat += (20.0 * sin(6.0 * x * .pi) + 20.0 * sin(2.0 * x * .pi)) * 2.0 / 3.0
        dLat += (20.0 * sin(y * .pi) + 40.0 * sin(y / 3.0 * .pi)) * 2.0 / 3.0
        dLat += (160.0 * sin(y / 12.0 * .pi) + 320.0 * sin(y * .pi / 30.0)) * 2.0 / 3.0

        var dLon = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        dLon += (20.0 * sin(6.0 * x * .pi) + 20.0 * sin(2.0 * x * .pi)) * 2.0 / 3.0
        dLon += (20.0 * sin(x * .pi) + 40.0 * sin(x / 3.0 * .pi)) * 2.0 / 3.0
        dLon += (150.0 * sin(x / 12.0 * .pi) + 300.0 * sin(x / 30.0 * .pi)) * 2.0 / 3.0

        let radLat = lat / 180.0 * .pi
        var magic = sin(radLat)
        magic = 1 - ee * magic * magic
        let sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * .pi)
        dLon = (dLon * 180.0) / (a / sqrtMagic * cos(radLat) * .pi)
        return (dLat, dLon)
    }

    static func wgs84ToGcj02(lat: Double, lon: Double) -> (latitude: Double, longitude: Double) {
        if outOfChina(lat: lat, lon: lon) { return (lat, lon) }
        let d = transformDelta(lat: lat, lon: lon)
        return (lat + d.dLat, lon + d.dLon)
    }

    static func gcj02ToWgs84(lat: Double, lon: Double) -> (latitude: Double, longitude: Double) {
        if outOfChina(lat: lat, lon: lon) { return (lat, lon) }
        let d = transformDelta(lat: lat, lon: lon)
        return (lat - d.dLat, lon - d.dLon)
    }
}
#endif

private final class SocketSessionTracker: @unchecked Sendable {
    private let lock = NSLock()
    private var active: [String: (task: URLSessionWebSocketTask, session: URLSession)] = [:]

    func store(socketId: String, task: URLSessionWebSocketTask, session: URLSession) {
        lock.lock()
        active[socketId] = (task, session)
        lock.unlock()
    }

    func remove(socketId: String) {
        lock.lock()
        active.removeValue(forKey: socketId)
        lock.unlock()
    }

    func invalidateAll() {
        lock.lock()
        let items = Array(active.values)
        active.removeAll()
        lock.unlock()
        for item in items {
            item.task.cancel(with: .goingAway, reason: nil)
            item.session.invalidateAndCancel()
        }
    }
}

private final class SocketSessionDelegateProxy: NSObject, URLSessionWebSocketDelegate, @unchecked Sendable {
    private weak var owner: MiniProgramSocketManager?

    init(owner: MiniProgramSocketManager) {
        self.owner = owner
    }

    func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didOpenWithProtocol protocol: String?
    ) {
        owner?.urlSession(session, webSocketTask: webSocketTask, didOpenWithProtocol: `protocol`)
    }

    func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        owner?.urlSession(session, webSocketTask: webSocketTask, didCloseWith: closeCode, reason: reason)
    }
}

@MainActor
private final class MiniProgramSocketManager: NSObject, URLSessionWebSocketDelegate {
    private struct SocketEntry {
        let task: URLSessionWebSocketTask
        let session: URLSession
        let onEvent: (String, String, [String: Any]) -> Void
    }

    private var sockets: [String: SocketEntry] = [:]
    private let sessionTracker = SocketSessionTracker()

    deinit {
        sessionTracker.invalidateAll()
    }

    func connect(
        socketId: String,
        urlString: String,
        headers: [String: Any],
        protocols: [String],
        referer: String,
        timeoutMs: Double?,
        onEvent: @escaping (String, String, [String: Any]) -> Void
    ) {
        guard !socketId.isEmpty, let url = URL(string: urlString),
              let scheme = url.scheme?.lowercased(), scheme == "wss" || scheme == "ws" else {
            onEvent(socketId, "error", ["errMsg": "connectSocket:fail invalid url"])
            return
        }
        close(socketId: socketId, code: 1000, reason: "replaced")
        var req = URLRequest(url: url)
        if let timeoutMs {
            req.timeoutInterval = max(1.0, min(timeoutMs / 1000.0, 120.0))
        }
        req.setValue(referer, forHTTPHeaderField: "Referer")
        req.setValue(MiniProgramNetworkManager.hostUserAgent("offline_demo"), forHTTPHeaderField: "User-Agent")
        for (k, v) in headers {
            if k.caseInsensitiveCompare("referer") == .orderedSame { continue }
            req.setValue(String(describing: v), forHTTPHeaderField: k)
        }
        if !protocols.isEmpty {
            req.setValue(protocols.joined(separator: ", "), forHTTPHeaderField: "Sec-WebSocket-Protocol")
        }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieStorage = nil
        cfg.httpShouldSetCookies = false
        cfg.urlCache = nil
        cfg.urlCredentialStorage = nil
        let proxy = SocketSessionDelegateProxy(owner: self)
        let session = URLSession(configuration: cfg, delegate: proxy, delegateQueue: nil)
        let task = session.webSocketTask(with: req)
        sockets[socketId] = SocketEntry(task: task, session: session, onEvent: onEvent)
        sessionTracker.store(socketId: socketId, task: task, session: session)
        task.resume()
        receiveLoop(socketId: socketId, task: task)
    }

    private func receiveLoop(socketId: String, task: URLSessionWebSocketTask) {
        task.receive { [weak self] result in
            Task { @MainActor [weak self] in
                guard let self, let entry = self.sockets[socketId], entry.task === task else { return }
                switch result {
                case .success(let msg):
                    switch msg {
                    case .string(let text):
                        entry.onEvent(socketId, "message", ["data": text, "isBase64": false])
                    case .data(let data):
                        entry.onEvent(socketId, "message", ["data": data.base64EncodedString(), "isBase64": true])
                    @unknown default:
                        break
                    }
                    self.receiveLoop(socketId: socketId, task: task)
                case .failure(let err):
                    self.sockets.removeValue(forKey: socketId)
                    self.sessionTracker.remove(socketId: socketId)
                    entry.session.invalidateAndCancel()
                    entry.onEvent(socketId, "error", ["errMsg": err.localizedDescription])
                    entry.onEvent(socketId, "close", ["code": 1006, "reason": err.localizedDescription])
                }
            }
        }
    }

    func send(socketId: String, data: String, isBase64: Bool, completion: @escaping (Bool, String?) -> Void) {
        guard let entry = sockets[socketId] else {
            completion(false, "sendSocketMessage:fail socket not connected")
            return
        }
        let message: URLSessionWebSocketTask.Message
        if isBase64, let raw = Data(base64Encoded: data) {
            message = .data(raw)
        } else {
            message = .string(data)
        }
        entry.task.send(message) { err in
            Task { @MainActor in
                if let err {
                    completion(false, "sendSocketMessage:fail \(err.localizedDescription)")
                } else {
                    completion(true, "sendSocketMessage:ok")
                }
            }
        }
    }

    func close(socketId: String, code: Int, reason: String) {
        guard let entry = sockets.removeValue(forKey: socketId) else { return }
        sessionTracker.remove(socketId: socketId)
        let closeCode = URLSessionWebSocketTask.CloseCode(rawValue: code) ?? .normalClosure
        entry.task.cancel(with: closeCode, reason: reason.data(using: .utf8))
        entry.session.finishTasksAndInvalidate()
        entry.onEvent(socketId, "close", ["code": code, "reason": reason])
    }

    func closeAll() {
        let allIds = Array(sockets.keys)
        for sid in allIds {
            close(socketId: sid, code: 1000, reason: "session closed")
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didOpenWithProtocol protocol: String?
    ) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let (sid, entry) = self.sockets.first(where: { $0.value.task === webSocketTask }) else { return }
            var hdrs: [String: String] = [:]
            if let httpResp = webSocketTask.response as? HTTPURLResponse {
                for (k, v) in httpResp.allHeaderFields {
                    hdrs[String(describing: k)] = String(describing: v)
                }
            }
            entry.onEvent(sid, "open", ["header": hdrs])
        }
    }

    nonisolated func urlSession(
        _ session: URLSession,
        webSocketTask: URLSessionWebSocketTask,
        didCloseWith closeCode: URLSessionWebSocketTask.CloseCode,
        reason: Data?
    ) {
        let reasonStr = reason.flatMap { String(data: $0, encoding: .utf8) } ?? ""
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let (sid, entry) = self.sockets.first(where: { $0.value.task === webSocketTask }) else { return }
            self.sockets.removeValue(forKey: sid)
            self.sessionTracker.remove(socketId: sid)
            entry.session.invalidateAndCancel()
            entry.onEvent(sid, "close", ["code": closeCode.rawValue, "reason": reasonStr])
        }
    }
}

@MainActor
private final class MiniProgramObserverCoordinator {
    private weak var webView: WKWebView?
    private weak var dualCoordinator: MiniProgramDualRuntimeCoordinator?
    #if canImport(Network)
    private var pathMonitor: NWPathMonitor?
    private var lastPath: (Bool, String, Bool)?
    #endif
    private var tokens: [NSObjectProtocol] = []
    private var keyboardHeight: Int?
    private var started = false

    func updateWebView(_ webView: WKWebView?) {
        self.webView = webView
    }

    func updateDualCoordinator(_ coordinator: MiniProgramDualRuntimeCoordinator?) {
        self.dualCoordinator = coordinator
        #if canImport(Network)
        if let lastPath { coordinator?.updateNetwork(connected: lastPath.0, type: lastPath.1, wifiAvailable: lastPath.2) }
        #endif
    }

    func start(webView: WKWebView?) {
        self.webView = webView
        guard !started else { return }
        started = true

        #if canImport(Network)
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let isConnected = path.status == .satisfied
            let netType: String
            if !isConnected {
                netType = "none"
            } else if path.usesInterfaceType(.wifi) {
                netType = "wifi"
            } else if path.usesInterfaceType(.wiredEthernet) {
                netType = "ethernet"
            } else {
                netType = "unknown"
            }
            let wifi = path.availableInterfaces.contains { $0.type == .wifi }
            Task { @MainActor [weak self] in
                guard self?.started == true else { return }
                self?.lastPath = (isConnected, netType, wifi)
                self?.dualCoordinator?.updateNetwork(connected: isConnected, type: netType, wifiAvailable: wifi)
                let json = MiniProgramScriptBridge.jsonString(["isConnected": isConnected, "networkType": netType])
                self?.dualCoordinator?.notifyServiceEvent(event: "onNetworkStatusChange", paramsJSON: json)
                _ = try? await self?.webView?.evaluateJavaScript(
                    "window.__wxNativeNetworkStatusChange && window.__wxNativeNetworkStatusChange(\(json));"
                )
            }
        }
        monitor.start(queue: DispatchQueue(label: "dev.agentwechat.miniprogram.netmon"))
        self.pathMonitor = monitor
        #endif

        #if canImport(UIKit)
        let nc = NotificationCenter.default
        // The observer owns the notification exactly once. SwiftUI and
        // NotificationCenter used to forward the same event independently.
        for name in [UIResponder.keyboardWillChangeFrameNotification, UIResponder.keyboardWillHideNotification] {
            tokens.append(nc.addObserver(forName: name, object: nil, queue: .main) { [weak self] note in
                let frame = note.userInfo?[UIResponder.keyboardFrameEndUserInfoKey] as? CGRect
                let hidden = note.name == UIResponder.keyboardWillHideNotification
                let duration = note.userInfo?[UIResponder.keyboardAnimationDurationUserInfoKey] as? Double ?? 0.25
                Task { @MainActor [weak self] in
                    guard let self, self.started, let frame = hidden ? CGRect.zero : frame else { return }
                    let height = hidden ? 0 : Int(max(0, UIScreen.main.bounds.height - frame.minY).rounded())
                    guard height != self.keyboardHeight else { return }
                    self.keyboardHeight = height
                    let json = MiniProgramScriptBridge.jsonString(["height":height,"duration":duration])
                    self.dualCoordinator?.notifyServiceEvent(event:"onKeyboardHeightChange",paramsJSON:json)
                    _ = try? await self.webView?.evaluateJavaScript(
                        "window.__wxNativeKeyboardHeightChange && window.__wxNativeKeyboardHeightChange(\(json));"
                    )
                }
            })
        }
        tokens.append(nc.addObserver(forName: UIApplication.didReceiveMemoryWarningNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.dualCoordinator?.handleMemoryWarning()
                _ = try? await self?.webView?.evaluateJavaScript(
                    "window.__wxNativeMemoryWarning && window.__wxNativeMemoryWarning({\"level\":10});"
                )
            }
        })
        tokens.append(nc.addObserver(forName: UIApplication.userDidTakeScreenshotNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if self.dualCoordinator?.userCaptureScreenExplicitSetting == nil {
                    self.dualCoordinator?.notifyServiceEvent(event: "onUserCaptureScreen", paramsJSON: "{}")
                }
                if self.dualCoordinator?.userCaptureScreenExplicitSetting != false {
                    _ = try? await self.webView?.evaluateJavaScript(
                        "window.__wxNativeUserCaptureScreen && window.__wxNativeUserCaptureScreen({});"
                    )
                }
            }
        })
        #endif
    }

    func stop() {
        #if canImport(Network)
        pathMonitor?.cancel()
        pathMonitor = nil
        lastPath = nil
        #endif
        for tok in tokens {
            NotificationCenter.default.removeObserver(tok)
        }
        tokens.removeAll()
        keyboardHeight = nil
        webView = nil
        started = false
    }
}

public struct MiniProgramScanResult: Sendable {
    public let result: String
    public let scanType: String
    private let payload: Data

    var fields: [String: String] {
        // Vision may supply QR codewords including framing and padding.
        // Return only bytes that decode to the displayed text.
        let charset: String
        let bytes: Data
        if !payload.elementsEqual(result.utf8), String(data: payload, encoding: .isoLatin1) == result {
            charset = "iso-8859-1"
            bytes = payload
        } else if !payload.elementsEqual(result.utf8), String(data: payload, encoding: .shiftJIS) == result {
            charset = "shift_jis"
            bytes = payload
        } else {
            charset = "utf-8"
            bytes = Data(result.utf8)
        }
        return ["result": result, "scanType": scanType, "charSet": charset, "rawData": bytes.base64EncodedString()]
    }

    public init(result: String, scanType: String) {
        self.init(result: result, scanType: scanType, payload: Data(result.utf8))
    }

    init(result: String, scanType: String, payload: Data) {
        self.result = result
        self.scanType = scanType
        self.payload = payload
    }
}

private struct MiniProgramPickerSheet: View {
    let picker: MiniProgramRuntimeState.PickerPromptState
    let onSelect: (Int,Int) -> Void
    let onFinish: (Any?) -> Void

    private func binding(_ col:Int) -> Binding<Int> {
        Binding(get:{ picker.selected.indices.contains(col) ? picker.selected[col] : 0 },
                set:{ onSelect(col,$0) })
    }

    @ViewBuilder private func wheel(_ col:Int) -> some View {
        let items = picker.columns[col]
        if items.isEmpty {
            Text("暂无选项").font(.footnote).foregroundStyle(.secondary)
                .frame(maxWidth:.infinity)
        } else {
            Picker("第 \(col + 1) 列",selection:binding(col)) {
                ForEach(items.indices,id:\.self) { index in
                    Text(items[index]).font(.body).lineLimit(1).minimumScaleFactor(0.6).tag(index)
                }
            }
            #if os(iOS)
            .pickerStyle(.wheel)
            #else
            .pickerStyle(.menu)
            #endif
            .labelsHidden().frame(maxWidth:.infinity).clipped()
        }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing:12) {
                if !picker.headerText.isEmpty { Text(picker.headerText).font(.subheadline).foregroundStyle(.secondary) }
                if picker.mode == "region" || picker.columns.count > 4 {
                    ScrollView {
                        ForEach(picker.columns.indices,id:\.self) { col in
                            HStack {
                                Text(picker.mode == "region" ? ["省份","城市","区县","街道"][col] : "第 \(col+1) 列")
                                    .foregroundStyle(.secondary)
                                Spacer()
                                let items = picker.columns[col]
                                Picker("选择",selection:binding(col)) {
                                    ForEach(items.indices,id:\.self) { i in Text(items[i]).tag(i) }
                                }.pickerStyle(.menu).labelsHidden()
                            }
                            Divider()
                        }
                    }
                } else {
                    HStack(spacing:0) { ForEach(picker.columns.indices,id:\.self) { col in wheel(col) } }
                }
            }
            .padding()
            .navigationTitle(picker.mode == "region" ? "选择地区" : "选择")
            .toolbar {
                ToolbarItem(placement:.cancellationAction) { Button("取消") { onFinish(nil) } }
                ToolbarItem(placement:.confirmationAction) {
                    Button("确定") { onFinish(picker.selection) }.disabled(!picker.canConfirm)
                }
            }
        }
    }
}

private struct MiniProgramScanCodeSheet: View {
    let formats: Set<String>
    let onFinish: (MiniProgramScanResult?) -> Void
    @State private var failed = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                #if canImport(AVFoundation) && canImport(UIKit)
                if !failed && AVCaptureDevice.authorizationStatus(for: .video) == .authorized {
                    MiniProgramCameraScannerView(formats: formats, onDetected: onFinish, failed: { failed = true })
                        .frame(maxWidth: .infinity, maxHeight: 420)
                        .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                        .padding(.horizontal)
                    Text("将要识别的码放入取景框").foregroundStyle(.secondary)
                } else {
                    Text("相机不可用或未获授权").foregroundStyle(.secondary)
                }
                #else
                Text("此设备无法使用相机扫码").foregroundStyle(.secondary)
                #endif
            }
            .navigationTitle("扫一扫")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { onFinish(nil) }
                }
            }
        }
    }
}

#if canImport(AVFoundation) && canImport(UIKit)
private struct MiniProgramCameraScannerView: UIViewRepresentable {
    let formats: Set<String>
    let onDetected: (MiniProgramScanResult?) -> Void
    let failed: () -> Void

    final class Preview: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var camera: AVCaptureVideoPreviewLayer? { layer as? AVCaptureVideoPreviewLayer }
    }

    final class Coordinator: NSObject, AVCaptureMetadataOutputObjectsDelegate, @unchecked Sendable {
        let session = AVCaptureSession()
        let queue = DispatchQueue(label: "litetalk.mini.scan")
        @MainActor let onDetected: (MiniProgramScanResult?) -> Void
        @MainActor let onFailed: () -> Void
        let formats: Set<String>
        @MainActor var delivered = false
        private static let mapping: [AVMetadataObject.ObjectType: String] = [
            .qr: "QR_CODE", .microQR: "QR_CODE", .ean13: "EAN_13", .ean8: "EAN_8",
            .code39: "CODE_39", .code39Mod43: "CODE_39", .code93: "CODE_93", .code128: "CODE_128", .codabar: "CODABAR",
            .itf14: "ITF", .interleaved2of5: "ITF", .upce: "UPC_E", .dataMatrix: "DATA_MATRIX",
            .pdf417: "PDF_417", .microPDF417: "PDF_417"
        ]

        @MainActor init(_ parent: MiniProgramCameraScannerView) {
            onDetected = parent.onDetected
            onFailed = parent.failed
            formats = parent.formats
        }

        func start() {
            queue.async { [self] in
                func unavailable() {
                    Task { @MainActor [weak self] in
                        guard let self, !self.delivered else { return }
                        self.onFailed()
                    }
                }
                guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
                      let camera = AVCaptureDevice.default(for: .video),
                      let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input) else {
                    unavailable(); return
                }
                session.addInput(input)
                let output = AVCaptureMetadataOutput()
                guard session.canAddOutput(output) else { unavailable(); return }
                session.addOutput(output)
                let types = output.availableMetadataObjectTypes.filter { Self.mapping[$0].map(formats.contains) == true }
                guard !types.isEmpty else { unavailable(); return }
                output.metadataObjectTypes = types
                output.setMetadataObjectsDelegate(self, queue: .main)
                session.startRunning()
                if !session.isRunning { unavailable() }
            }
        }

        @MainActor func stop() {
            delivered = true
            queue.async { [self] in if session.isRunning { session.stopRunning() } }
        }

        nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject],
                                        from connection: AVCaptureConnection) {
            for case let item as AVMetadataMachineReadableCodeObject in objects {
                guard let kind = Self.mapping[item.type], formats.contains(kind), let text = item.stringValue,
                      !text.isEmpty, text.utf8.count <= 16_384 else { continue }
                let result = MiniProgramScanResult(result: text, scanType: kind)
                Task { @MainActor [weak self] in
                    guard let self, !self.delivered else { return }
                    self.stop()
                    self.onDetected(result)
                }
                return
            }
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator(self) }
    func makeUIView(context: Context) -> Preview {
        let preview = Preview()
        preview.camera?.session = context.coordinator.session
        preview.camera?.videoGravity = .resizeAspectFill
        context.coordinator.start()
        return preview
    }
    func updateUIView(_ uiView: Preview, context: Context) {}
    static func dismantleUIView(_ uiView: Preview, coordinator: Coordinator) {
        coordinator.stop()
        uiView.camera?.session = nil
    }
}
#endif

@MainActor
private struct MiniProgramPrivacySheet: View {
    let prompt: MiniProgramRuntimeState.PrivacyPromptState
    let onFinish: (Bool) -> Void

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                Text("\(prompt.appName) 隐私保护指引")
                    .font(.headline)
                Link(prompt.contractName, destination: prompt.url)
                Text("点击上方链接阅读指引。打开链接不代表同意。设备或个人信息权限仍会单独询问，可在设置中管理。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                Spacer()
                HStack(spacing: 12) {
                    Button("拒绝", role: .cancel) { onFinish(false) }
                        .buttonStyle(.bordered)
                        .frame(maxWidth: .infinity)
                    Button("同意") { onFinish(true) }
                        .buttonStyle(.borderedProminent)
                        .tint(.green)
                        .frame(maxWidth: .infinity)
                }
            }
            .padding(20)
            .navigationTitle("隐私授权")
        }
    }
}

@MainActor
private struct MiniProgramAddressPickerSheet: View {
    let regions: MiniProgramRegions
    let appName: String
    let onFinish: ([String: String]?) -> Void
    @State private var userName = ""
    @State private var telNumber = ""
    @State private var path: [String] = []
    @State private var detailInfo = ""
    @State private var postalCode = ""

    private var draft: [String: String] {
        var input = ["userName": userName, "telNumber": telNumber, "detailInfo": detailInfo, "postalCode": postalCode]
        for (key, code) in zip(["provinceCode","cityCode","nationalCode","streetCode"], path) { input[key] = code }
        return input
    }

    private func regionPicker(_ title: String, level: Int) -> some View {
        let rows = regions.children(level == 0 ? "0" : path[level - 1])
        let choice = Binding<String>(
            get: { path.indices.contains(level) ? path[level] : "" },
            set: { next in
                guard path.count >= level else { return }
                path = Array(path.prefix(level))
                if let row = rows.first(where: { $0.code == next }) {
                    path.append(row.code)
                    if level == 2 { postalCode = row.postcode ?? "" }
                }
                if path.count < 3 { postalCode = "" }
            }
        )
        return Picker(title, selection: choice) {
            Text(level == 3 ? "不选择" : "请选择").tag("")
            ForEach(rows, id: \.code) { row in Text(row.name).tag(row.code) }
        }.disabled(rows.isEmpty)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section("收货人信息") {
                    TextField("姓名", text: $userName)
                    TextField("联系电话", text: $telNumber)
                }
                Section("地区与详细地址") {
                    regionPicker("省 / 直辖市", level: 0)
                    if path.count >= 1 { regionPicker("市", level: 1) }
                    if path.count >= 2 { regionPicker("区 / 县", level: 2) }
                    if path.count >= 3, !regions.children(path[2]).isEmpty { regionPicker("街道（可选）", level: 3) }
                    TextField("详细地址", text: $detailInfo)
                    TextField("六位邮编（可选）", text: $postalCode)
                }
                Text("确认后仅将本次填写的地址提供给「\(appName)」。请核对地区和邮编。")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .navigationTitle("填写收货地址")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { onFinish(nil) } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("确认提供") { onFinish(draft) }
                        .disabled(MiniProgramManualEntry.address(draft, regions: regions, event: "openAddress") == nil)
                }
            }
        }
    }
}

@MainActor
private struct MiniProgramInvoicePickerSheet: View {
    let appName: String
    let onFinish: ([String: String]?) -> Void
    @State private var type = "0"
    @State private var title = ""
    @State private var taxNumber = ""
    @State private var companyAddress = ""
    @State private var telephone = ""
    @State private var bankName = ""
    @State private var bankAccount = ""

    private var draft: [String: String] {
        ["type":type, "title":title, "taxNumber":taxNumber, "companyAddress":companyAddress,
         "telephone":telephone, "bankName":bankName, "bankAccount":bankAccount]
    }

    var body: some View {
        NavigationStack {
            Form {
                Picker("抬头类型", selection: $type) {
                    Text("企业单位").tag("0")
                    Text("个人").tag("1")
                }
                TextField("抬头名称", text: $title)
                if type == "0" {
                    TextField("税号（必填）", text: $taxNumber)
                    TextField("单位地址", text: $companyAddress)
                    TextField("电话号码", text: $telephone)
                    TextField("开户银行", text: $bankName)
                    TextField("银行账号", text: $bankAccount)
                }
                Text("确认后将当前显示的信息提供给「\(appName)」，不会开具发票。")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .navigationTitle("填写发票抬头")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { onFinish(nil) }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("确认提供") { onFinish(draft) }
                        .disabled(MiniProgramManualEntry.invoice(draft) == nil)
                }
            }
        }
    }
}


#endif
