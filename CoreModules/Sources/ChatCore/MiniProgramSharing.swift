import Foundation
#if canImport(SwiftUI) && canImport(WebKit)
import SwiftUI

public enum MiniProgramShareOutcome: String, Sendable {
    case accepted = "ok"
    case cancelled = "fail cancel"
    case unavailable = "fail not submitted"
    case rejected = "fail rejected"
    case uncertain = "fail delivery status unknown"
}

public typealias MiniProgramSharePresenter = @MainActor (
    MiniProgramRuntimeState.MiniProgramShareRequest,
    @escaping @MainActor (MiniProgramShareOutcome) -> Void
) -> AnyView

struct MiniProgramMenuState: Equatable {
    var options = true
    var conversation = true
    var timeline = false

    mutating func apply(_ event: String, ticket: Bool) -> Bool {
        switch event {
        case "showOptionMenu": options = true
        case "hideOptionMenu": options = false
        case "showShareMenu", "showShareMenuWithShareTicket":
            guard !ticket else { return false } // Only the upstream share service can issue a ticket.
            conversation = true
        case "hideShareMenu":
            conversation = false
            timeline = false
        case "showShareTimelineMenu": timeline = true
        case "hideShareTimelineMenu": timeline = false
        case "updateShareMenu", "updateShareMenuShareTicket": return !ticket
        default: return false
        }
        return true
    }
}

extension MiniProgramRuntimeState.MiniProgramShareRequest {
    // Do not send launch secrets, session tickets, or the original incoming message.
    // A URL query must be explicitly provided, reviewable, and limited to public fields.
    static func publicPath(_ input: String) -> String? {
        let path = input.hasPrefix("/") ? String(input.dropFirst()) : input
        let parts = path.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        guard let route = parts.first, !route.isEmpty, route.utf8.count <= 512, path.utf8.count <= 1024,
              route.split(separator: "/", omittingEmptySubsequences: false).allSatisfy({
                  !$0.isEmpty && $0 != "." && $0 != ".." && $0.utf8.allSatisfy(isPublicCharacter)
              }) else { return nil }
        if parts.count == 2 {
            var names = Set<String>()
            for field in parts[1].split(separator: "&", omittingEmptySubsequences: false) {
                let pair = field.split(separator: "=", omittingEmptySubsequences: false)
                guard pair.count == 2, ["id", "page", "lang", "v"].contains(String(pair[0])),
                      names.insert(String(pair[0])).inserted, !pair[1].isEmpty, pair[1].count <= 128,
                      pair[1].utf8.allSatisfy(isPublicCharacter) else { return nil }
            }
        }
        return path
    }

    private static func isPublicCharacter(_ b: UInt8) -> Bool {
        (48...57).contains(b) || (65...90).contains(b) || (97...122).contains(b) || b == 45 || b == 46 || b == 95
    }

    static func make(session: MiniProgramSessionHandle, event: String, params: [String: Any], route: String, token: String) -> Self? {
        let info = session.launchInfo, meta = session.metadata
        guard !info.isBuiltInDemo, info.localWxapkgBase64 == nil, info.versionType == 0,
              let account = info.accountUsername, !account.isEmpty, !session.sessionId.isEmpty,
              meta.appId == info.appId, meta.appId.range(of: "^wx[0-9a-fA-F]{16}$", options: .regularExpression) != nil,
              meta.username.range(of: "^[a-zA-Z0-9_-]+@app$", options: .regularExpression) != nil,
              ["shareTimeline", "shareAppMessage", "shareAppMessageDirectly"].contains(event) else { return nil }
        func clean(_ text: String, max: Int) -> Bool {
            text.utf8.count <= max && !text.contains("://") && !text.contains("XME1:") && !text.lowercased().contains(".xmepriv")
            && !text.unicodeScalars.contains { $0.properties.isBidiControl || CharacterSet.controlCharacters.contains($0) }
        }
        let name = meta.nickname.isEmpty ? info.appId : meta.nickname
        let supplied = (params["title"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let title = supplied.isEmpty ? name : supplied
        let desc = (params["desc"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let explicit = params["path"] as? String ?? ""
        var raw = explicit.isEmpty ? String(route.prefix(while: { $0 != "?" })) : explicit
        if event == "shareTimeline", let query = params["query"] as? String, !query.isEmpty {
            raw = String(raw.prefix(while: { $0 != "?" })) + "?" + query
        }
        guard let path = publicPath(raw), clean(title, max: 1024), clean(desc, max: 1024),
              clean(name, max: 1024) else { return nil }
        // Never pass through arbitrary remote thumbnails or temporary file URLs.
        let cover = URLComponents(string: meta.iconUrl)
        let icon = cover?.scheme?.lowercased() == "https" && cover?.host?.isEmpty == false
            && cover?.user == nil && cover?.password == nil && cover?.query == nil && cover?.fragment == nil
            && meta.iconUrl.utf8.count <= 2048 ? meta.iconUrl : ""
        return Self(sessionId: session.sessionId, account: account, appId: info.appId, username: meta.username,
                    name: name, version: meta.appVersion, title: title, desc: desc, path: path,
                    imageUrl: icon, method: event, callbackId: token)
    }
}
#endif
