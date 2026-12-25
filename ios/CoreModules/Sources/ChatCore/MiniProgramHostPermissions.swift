import Foundation
import CryptoKit
#if canImport(SwiftUI) && canImport(WebKit)
#if canImport(UIKit)
import AVFoundation
import Photos
#endif

/// The public getSetting result and openSetting's native callback have
/// different encodings for the same subscription settings.
struct MiniProgramSubscriptionSnapshot: Equatable {
    struct Item: Identifiable, Equatable {
        let id: String
        let status: Int
        let audio: Bool
        let systemID: Int?
        var title: String {
            switch id {
            case "SYS_MSG_TYPE_INTERACTIVE": return "互动通知"
            case "SYS_MSG_TYPE_RANK": return "排行通知"
            case "SYS_MSG_TYPE_PRIVATE_CHAT": return "私聊通知"
            case "SYS_MSG_TYPE_WHATS_NEW": return "更新通知"
            default: return id
            }
        }
        var label: String {
            switch status {
            case -1: return "不可订阅"
            case 1: return audio ? "已允许（含声音）" : "已允许"
            default: return "已拒绝"
            }
        }
    }
    let enabled: Bool
    let items: [Item]

    init?(_ body: [String: Any]) {
        guard let value = body["sub_msg_switch"] as? Int, [0, 1].contains(value),
              body["sub_msg_list"] == nil || body["sub_msg_list"] is [[String: Any]] else { return nil }
        let names = [1:"SYS_MSG_TYPE_INTERACTIVE", 2:"SYS_MSG_TYPE_RANK",
                     3:"SYS_MSG_TYPE_PRIVATE_CHAT", 4:"SYS_MSG_TYPE_WHATS_NEW"]
        var seen = Set<String>()
        var rows = [Item]()
        for row in body["sub_msg_list"] as? [[String: Any]] ?? [] {
            let system = row["sys_msg_type"] as? Int ?? 0
            guard let id = system > 0 ? names[system] : row["template_id"] as? String,
                  !id.isEmpty, id.utf8.count <= 256, id.utf8.allSatisfy({ $0.isASCIIAlphaNumeric || $0 == 95 || $0 == 45 }),
                  !["__proto__", "constructor", "prototype", "mainSwitch", "itemSettings"].contains(id) else { continue }
            guard seen.insert(id).inserted else { return nil }
            let banned = row["ban_flag"] as? Int == 1
            let accepted = row["setting_status"] as? Int == 1 && !banned
            rows.append(Item(id:id, status:banned ? -1 : (accepted ? 1 : 0),
                             audio:accepted && row["is_accept_with_audio"] as? Int == 1,
                             systemID:[1:2116, 2:4668][system]))
        }
        enabled = value == 1
        items = rows
    }

    var native: [String: Any] {
        let info = items.map { item -> [String: Any] in
            var row: [String: Any] = ["templateId":item.id, "status":item.status, "acceptAudio":item.audio]
            row["tid"] = item.systemID
            return row
        }
        return ["mainSwitch":enabled, "templatesInfo":info]
    }
}

/// Local reminder preference, not a server grant. The containing store is
/// scoped to the account, app and release channel.
struct MiniProgramSubscriptionChoice: Identifiable, Codable, Equatable {
    let id: String
    let title: String
    let type: Int
    var allowed: Bool
    var frequency: String { type == 3 ? "长期" : "一次性" }
    var storageKey: String { "subscription." + id }
}

/// Decisions belong to the host, never to the app's JS-accessible storage.
@MainActor
final class MiniProgramHostPermissions {
    static let titles = [
        "scope.userInfo": "用户信息", "scope.camera": "摄像头", "scope.record": "麦克风",
        "scope.userLocationBackground": "短时后台定位", "scope.userLocation": "精确地理位置", "scope.userFuzzyLocation": "模糊地理位置",
        "scope.writePhotosAlbum": "保存到相册", "scope.bluetooth": "蓝牙设备",
        "scope.werun": "微信运动步数", "scope.address": "收货地址", "scope.invoiceTitle": "发票抬头", "scope.deviceMotion": "运动传感器"
    ]
    static let localScopes: Set<String> = [
        "scope.camera", "scope.record", "scope.userLocation", "scope.userFuzzyLocation",
        "scope.writePhotosAlbum", "scope.bluetooth", "scope.deviceMotion"
    ]

    private let state: MiniProgramRuntimeState
    private let session: MiniProgramSessionHandle
    private let bridge: MiniProgramBridgeHandler
    private let store: MiniProgramKVStore
    private struct Answer {
        let allowed: Bool
        let selected: Set<String>?
        let remember: Bool
    }
    private var decision: (id: UUID, reply: CheckedContinuation<Answer?, Never>, owner: UUID?)?
    private var subscriptionRevision = UUID()
    private var settings: CheckedContinuation<String, Never>?
    private var requesting: Set<String> = []
    private var active = true
    var foreground = true
    var presentingSystemPanel = false
    private var guide: PrivacyGuide?
    private var openedSettings: [String: Any] = [:]
    var requestLocation: (() async -> Bool)?
    var locationStatus: (() -> Bool?)?
    var onRevoke: ((String) -> Void)?

    init(session: MiniProgramSessionHandle, state: MiniProgramRuntimeState,
         root: URL, bridge: @escaping MiniProgramBridgeHandler) {
        self.session = session
        self.state = state
        self.bridge = bridge
        self.store = MiniProgramKVStore(rootDirectory: root, fileName: "host_decisions.json")
        state.localScopeOverrides = [:]
        for key in store.info().keys where key.hasPrefix("scope.") {
            state.localScopeOverrides[key] = store.get(key: key)?.data == "1"
        }
        state.rememberedSubscriptions = [:]
        if canRememberSubscriptions {
            for key in store.info().keys where key.hasPrefix("subscription.") {
                guard let raw = store.get(key: key)?.data,
                      let item = try? JSONDecoder().decode(MiniProgramSubscriptionChoice.self, from: Data(raw.utf8)),
                      item.storageKey == key else { continue }
                state.rememberedSubscriptions[item.id] = item
            }
        }
    }

    static func scope(_ raw: Any?) -> String? {
        let single = raw as? String
        let array = raw as? [String]
        guard let name = (single ?? (array?.count == 1 ? array?.first : nil))?
            .trimmingCharacters(in: .whitespacesAndNewlines),
            name.hasPrefix("scope."), (7...106).contains(name.utf8.count),
            name.dropFirst(6).utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0)
                || (48...57).contains($0) || $0 == 95 }) else { return nil }
        return name
    }

    static func json(_ value: [String: Any]) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: value) else { return "{}" }
        return String(decoding: data, as: UTF8.self)
    }

    static func object(_ raw: String) -> [String: Any]? {
        (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) as? [String: Any]
    }

    private func remember(_ name: String, _ allowed: Bool) {
        guard active else { return }
        store.set(key: name, data: allowed ? "1" : "0", dataType: "Boolean")
        if name.hasPrefix("scope.") {
            state.localScopeOverrides[name] = allowed
            if !allowed { onRevoke?(name) }
        }
    }

    private var waitingFetch = Set<MiniProgramBackgroundFetch.Kind>()
    private func fetchKey(_ kind: MiniProgramBackgroundFetch.Kind) -> String { "backgroundFetch." + kind.rawValue }
    private func cachedFetch(_ kind: MiniProgramBackgroundFetch.Kind) -> [String: Any]? {
        let key = fetchKey(kind)
        guard let raw = store.get(key: key)?.data, let row = Self.object(raw),
            let time = row["timeStamp"] as? Int64, row["fetchType"] as? String == kind.rawValue,
            MiniProgramBackgroundFetch.isCurrent(time, kind: kind, now: MiniProgramBackgroundFetch.now)
        else { return nil }
        return row
    }

    func acceptFetch(_ delivery: MiniProgramBackgroundFetch) -> Bool {
        let kind = delivery.kind
        let key = fetchKey(kind)
        guard active,
            delivery.valid(
                for: session, registration: store.get(key: "backgroundFetch.token")?.data,
                now: MiniProgramBackgroundFetch.now),
            delivery.timeStamp > (store.get(key: key + ".last").flatMap { Int64($0.data) } ?? 0),
            store.setBatch(
                storageId: 0,
                values: [
                    (key, Self.json(delivery.payload), "Object"), (key + ".last", String(delivery.timeStamp), "Number"),
                ])
        else { return false }
        waitingFetch.insert(kind)
        return true
    }

    func pendingFetches() -> [[String: Any]] {
        guard active, foreground else { return [] }
        defer { waitingFetch.removeAll() }
        return waitingFetch.compactMap(cachedFetch).sorted {
            ($0["timeStamp"] as? Int64 ?? 0) < ($1["timeStamp"] as? Int64 ?? 0)
        }
    }

    // Background-fetch registration belongs to this app/account. Business KV
    // cannot create a trusted fetch result or overwrite the host registration.
    func fetchRegistration(_ event: String, params: [String: Any]) -> String {
        guard active else { return Self.json(["errMsg": "\(event):fail closed"]) }
        let key = "backgroundFetch.token"
        switch event {
        case "setBackgroundFetchToken":
            guard let token = params["token"] as? String, !token.isEmpty, token.utf8.count <= 1024 else {
                return #"{"errMsg":"setBackgroundFetchToken:fail invalid token"}"#
            }
            if store.get(key: key)?.data != token {
                var writes = [(key, token, "String")]
                for kind in [MiniProgramBackgroundFetch.Kind.pre, .periodic] {
                    writes.append((fetchKey(kind), "", "Object"))
                    writes.append((fetchKey(kind) + ".last", "0", "Number"))
                }
                guard store.setBatch(storageId: 0, values: writes) else {
                    return #"{"errMsg":"setBackgroundFetchToken:fail storage unavailable"}"#
                }
                waitingFetch.removeAll()
            }
            return #"{"errMsg":"setBackgroundFetchToken:ok"}"#
        case "getBackgroundFetchToken":
            guard let token = store.get(key: key)?.data else {
                return #"{"errMsg":"getBackgroundFetchToken:fail token not found"}"#
            }
            return Self.json(["errMsg": "getBackgroundFetchToken:ok", "token": token])
        default:
            guard event == "getBackgroundFetchData",
                let kind = MiniProgramBackgroundFetch.Kind(rawValue: params["fetchType"] as? String ?? "")
            else {
                return #"{"errMsg":"getBackgroundFetchData:fail invalid fetchType"}"#
            }
            guard var row = cachedFetch(kind) else {
                return #"{"errMsg":"getBackgroundFetchData:fail data not found"}"#
            }
            if let clean = params["cleanCache"] as? NSNumber, CFGetTypeID(clean) == CFBooleanGetTypeID(),
                clean.boolValue
            {
                store.remove(key: fetchKey(kind))
                waitingFetch.remove(kind)
            }
            row["errMsg"] = "getBackgroundFetchData:ok"
            return Self.json(row)
        }
    }

    struct PrivacyGuide {
        let title: String
        let url: URL
        let needsConsent: Bool
        let digest: String
    }

    var privacyAgreed: Bool {
        guard let guide else { return false }
        return !guide.needsConsent || store.get(key: "privacy")?.data == guide.digest
    }

    @discardableResult
    func recordPrivacy(_ agreed: Bool, digest: String) -> Bool {
        guard active, foreground, let guide, guide.digest == digest else { return false }
        if !agreed { store.remove(key: "privacy"); return false }
        return store.set(key: "privacy", data: digest, dataType: "String")
    }

    /// Use the guide in the account service's response, never a URL or consent
    /// flag supplied by the calling page. A changed agreement requires review.
    func acceptGuideResponse(_ receipt: MiniProgramBridgeResult) {
        guide = nil
        guard let data = Self.operationBody(receipt), let code = data["action_code"] as? Int,
              [0, 1].contains(code), let wording = data["wording"] as? [String: Any],
              let html = wording["privacy_protocol_desc"] as? String, html.utf8.count <= 8192,
              let pattern = try? NSRegularExpression(pattern: #"<a\b[^>]*?\bhref\s*=\s*['"]([^'"]+)['"][^>]*>([^<]+)</a>"#, options: .caseInsensitive),
              let match = pattern.firstMatch(in: html, range: NSRange(html.startIndex..., in: html)),
              let linkRange = Range(match.range(at: 1), in: html), let titleRange = Range(match.range(at: 2), in: html)
        else { return }
        let title = String(html[titleRange]).trimmingCharacters(in: .whitespacesAndNewlines)
        let raw = String(html[linkRange]).replacingOccurrences(of: "&amp;", with: "&")
        guard !title.isEmpty, title.count <= 160, let url = URL(string: raw),
              url.scheme?.lowercased() == "https", url.user == nil, url.password == nil, (url.port ?? 443) == 443,
              (url.host?.lowercased() == "mp.weixin.qq.com" && url.path.hasPrefix("/mp/")) ||
                MiniProgramNetworkPolicy(session.metadata).allows(url, for: .business) else { return }
        let scopes = data["need_popup_scope_list"] as? [String]
        guard code != 1 || scopes != nil else { return }
        let label = [session.launchInfo.appId, String(session.metadata.appVersion), title, url.absoluteString] + (scopes ?? []).sorted()
        let digest = SHA256.hash(data: Data(label.joined(separator: "\n").utf8)).map { String(format: "%02x", $0) }.joined()
        guide = PrivacyGuide(title: title, url: url, needsConsent: code == 1 && scopes?.isEmpty == false, digest: digest)
    }

    func privacyGuide() async -> PrivacyGuide? {
        guard active, foreground, !session.launchInfo.isBuiltInDemo, session.launchInfo.localWxapkgBase64 == nil else { return nil }
        if let guide { return guide }
        guard requesting.insert("privacyGuide").inserted else { return nil }
        defer { requesting.remove("privacyGuide") }
        let review: [String: Any] = ["popup_type":0, "version":3, "libVersion":"3.17.5",
                                     "use_privacy_check":true, "app_version":session.metadata.appVersion]
        let payload: [String: Any] = ["api_name":"webapi_getwxauserprivacyauthinfo", "data":review, "env":1, "operate_directly":false]
        let receipt = await bridge(session.sessionId, "operateWXData", Self.json(["data":payload]))
        guard active, foreground, !Task.isCancelled else { return nil }
        acceptGuideResponse(receipt)
        return guide
    }

    @discardableResult
    func reset() -> Bool {
        for (name, granted) in state.localScopeOverrides where granted { onRevoke?(name) }
        guide = nil
        waitingFetch.removeAll()
        subscriptionRevision = UUID()
        state.rememberedSubscriptions = [:]
        let removed = store.clearAll()
        state.localScopeOverrides = [:]
        return removed
    }

    func stop() {
        guard active else { return }
        active = false
        state.hostConsent = nil
        state.subscriptionSnapshot = nil
        state.permissionsLoading = false
        openedSettings = [:]
        state.showPermissionsSheet = false
        state.pendingScopeChanges.removeAll()
        let pending = decision
        decision = nil
        pending?.reply.resume(returning: nil)
        let waiter = settings
        settings = nil
        waiter?.resume(returning: #"{"errMsg":"openSetting:fail cancel"}"#)
        store.flushSync()
    }

    var canPrompt: Bool {
        active && foreground && !presentingSystemPanel && decision == nil && !state.showPermissionsSheet && state.privacyPrompt == nil &&
        state.pickerPrompt == nil && state.locationPicker == nil && state.addressPicker == nil && state.invoicePicker == nil &&
        state.scanCodeContext == nil && state.imagePreview == nil && state.actionSheet == nil &&
        state.childLaunch == nil && state.embeddedChildLaunch == nil &&
        state.phoneAuthPrompt == nil && state.paymentPrompt == nil && state.shareRequest == nil && state.attachmentRequest == nil &&
        state.modalAlert == nil && !Task.isCancelled
    }

    func ask(title: String, message: String, allow: String = "允许", deny: String = "拒绝",
             owner: UUID? = nil) async -> Bool {
        await decide(title: title, message: message, allow: allow, deny: deny, owner: owner) == true
    }

    /// A detached component cancels only its own pending sheet. Cancellation
    /// is not a user's denial and must not persist an authorization decision.
    func cancelDecision(owner: UUID) {
        guard let pending = decision, pending.owner == owner else { return }
        decision = nil
        state.hostConsent = nil
        pending.reply.resume(returning: nil)
    }

    private func decide(title: String, message: String, allow: String = "允许", deny: String = "拒绝",
                        owner: UUID?) async -> Bool? {
        let prompt = MiniProgramRuntimeState.HostConsent(
            title: title, message: message, allow: allow, deny: deny
        )
        return await present(prompt, owner: owner)?.allowed
    }

    private func present(_ prompt: MiniProgramRuntimeState.HostConsent, owner: UUID? = nil) async -> Answer? {
        guard canPrompt else { return nil }
        return await withCheckedContinuation { continuation in
            decision = (prompt.id, continuation, owner)
            state.hostConsent = prompt
        }
    }

    func resolve(id: UUID, allowed: Bool, selected: Set<String>? = nil, remember: Bool = false) {
        guard let pending = decision, pending.id == id else { return }
        decision = nil
        state.hostConsent = nil
        pending.reply.resume(returning: Answer(allowed: allowed, selected: selected, remember: remember))
    }

    func systemStatus(_ name: String) -> Bool? {
        if name == "scope.userLocation" || name == "scope.userFuzzyLocation" {
            return locationStatus?()
        }
        #if canImport(UIKit)
        switch name {
        case "scope.bluetooth": return MiniProgramDeviceState.bluetoothGrant()
        case "scope.record", "scope.camera":
            let status = AVCaptureDevice.authorizationStatus(for: name == "scope.record" ? .audio : .video)
            return status == .notDetermined ? nil : status == .authorized
        case "scope.writePhotosAlbum":
            let status = PHPhotoLibrary.authorizationStatus(for: .addOnly)
            return status == .notDetermined ? nil : status == .authorized || status == .limited
        default: break
        }
        #endif
        return nil
    }

    private func requestSystem(_ name: String) async -> Bool {
        if let status = systemStatus(name) { return status }
        switch name {
        case "scope.userLocation", "scope.userFuzzyLocation":
            return await requestLocation?() ?? false
        #if canImport(UIKit)
        case "scope.record", "scope.camera":
            return await AVCaptureDevice.requestAccess(for: name == "scope.record" ? .audio : .video)
        case "scope.writePhotosAlbum":
            let status = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
            return status == .authorized || status == .limited
        #endif
        default: return true
        }
    }

    func requireLocal(_ name: String, owner: UUID? = nil) async -> Bool {
        guard active, foreground, Self.localScopes.contains(name), requesting.insert(name).inserted else { return false }
        defer { requesting.remove(name) }
        if state.localScopeOverrides[name] == false { return false }
        if state.localScopeOverrides[name] == nil {
            guard canPrompt else { return false }
            let answer = await decide(title: "小程序权限申请",
                                     message: "「\(session.launchInfo.displayTitle)」申请使用\(Self.titles[name] ?? name)。",
                                     owner: owner)
            guard let allow = answer, active, foreground, !Task.isCancelled else { return false }
            guard allow else { remember(name, false); return false }
        }
        let granted = await requestSystem(name)
        guard active, foreground, state.localScopeOverrides[name] != false else { return false }
        remember(name, granted)
        return granted
    }

    func authorize(_ params: [String: Any]) async -> String {
        let denied = #"{"errMsg":"authorize:fail auth deny"}"#
        guard let name = Self.scope(params["scope"]) else {
            return #"{"errMsg":"authorize:fail invalid scope"}"#
        }
        if Self.localScopes.contains(name) {
            return await requireLocal(name) ? #"{"errMsg":"authorize:ok"}"# : denied
        }
        guard active, foreground, state.localScopeOverrides[name] != false,
              requesting.insert(name).inserted else { return denied }
        defer { requesting.remove(name) }
        let result = await bridge(session.sessionId, "authorize", Self.json(["scope": name]))
        guard active, foreground else { return denied }
        guard result.ok, let item = Self.object(result.resultJSON) else { return result.ok ? denied : result.resultJSON }
        guard item["needsConfirm"] as? Bool == true else {
            if item["errMsg"] as? String == "authorize:ok" { state.localScopeOverrides[name] = true }
            return result.resultJSON
        }
        guard Self.scope(item["scope"]) == name, canPrompt else {
            return #"{"errMsg":"authorize:fail authorization busy or mismatched scope"}"#
        }
        let detail = Self.titles[name] ?? (item["scopeDesc"] as? String) ?? name
        let allow = await ask(title: "小程序权限申请",
                              message: "「\(session.launchInfo.displayTitle)」申请使用\(detail.prefix(160))。\n\(name)")
        guard active, foreground, !Task.isCancelled else { return denied }
        let confirmation = await confirm(name, granted: allow)
        guard active else { return denied }
        if !allow || confirmation.ok { remember(name, allow) }
        guard allow, confirmation.ok else { return allow ? confirmation.resultJSON : denied }
        return #"{"errMsg":"authorize:ok","showedModal":true}"#
    }

    private func confirm(_ name: String, granted: Bool) async -> MiniProgramBridgeResult {
        await bridge(session.sessionId, "authorizeConfirm", Self.json(["scope": name, "allow": granted]))
    }

    func change(_ name: String, granted: Bool) async {
        guard active, state.showPermissionsSheet, !state.permissionsLoading,
              Self.scope(name) == name, !requesting.contains(name),
              state.pendingScopeChanges.insert(name).inserted else { return }
        defer { state.pendingScopeChanges.remove(name) }
        state.permissionError = nil
        if Self.localScopes.contains(name) {
            if granted, !(await requestSystem(name)) {
                state.permissionError = "系统未授权，请前往系统设置开启。"
                remember(name, false)
                return
            }
            remember(name, granted)
        } else {
            let result = await confirm(name, granted: granted)
            guard active else { return }
            if !granted { remember(name, false) }
            if granted && result.ok {
                remember(name, true)
            } else if !result.ok && (granted || result.error != "authorize:fail auth deny") {
                state.permissionError = granted ? "授权失败，请重试。" : "已在本机关闭，服务器同步失败。"
            }
        }
    }

    private func effective(_ remote: [String: Bool]) -> [String: Bool] {
        var scopes = remote
        for (name, local) in state.localScopeOverrides {
            if !local || Self.localScopes.contains(name) || remote[name] == nil { scopes[name] = local }
        }
        for name in Self.localScopes {
            // Device authorization for another application never grants this app access.
            if let local = state.localScopeOverrides[name] {
                scopes[name] = local && systemStatus(name) != false
            } else { scopes.removeValue(forKey: name) }
        }
        return scopes
    }

    // wx.getSetting in 3.17.5 bypasses the native getSetting method. Its
    // adapter reduces auth_item rows, while openSetting uses authSetting rows.
    // Keep the original wire envelope (including subscription data) intact.
    private func effectiveSettingsResponse(_ response: MiniProgramBridgeResult, body: [String: Any]) -> String {
        let invalid = #"{"errMsg":"operateWXData:fail invalid authorization response"}"#
        guard var envelope = Self.object(response.resultJSON),
              var result = (envelope["data"] as? String).flatMap(Self.object) ?? (envelope["data"] as? [String: Any]),
              body["auth_item"] == nil || body["auth_item"] is [[String: Any]] else { return invalid }
        var merged = body
        merged["auth_item"] = rows(effective(Self.remoteScopes(body)))
        // The 3.17.5 adapter parses only a string at the inner data key.
        if result["data"] == nil { result = [:] }
        result["data"] = Self.json(merged)
        if envelope["data"] is String { envelope["data"] = Self.json(result) }
        else { envelope["data"] = result }
        return Self.json(envelope)
    }

    private static func remoteScopes(_ body: [String: Any]) -> [String: Bool] {
        var remote: [String: Bool] = [:]
        for row in body["auth_item"] as? [[String: Any]] ?? [] {
            guard let name = scope(row["scope"]), let value = row["state"] as? Int else { continue }
            remote[name] = value == 1
        }
        return remote
    }

    private func rows(_ scopes: [String: Bool]) -> [[String: Any]] {
        scopes.keys.sorted().map { name in ["scope": name, "state": scopes[name] == true ? 1 : 2] }
    }

    func getSettings(_ params: String) async -> String {
        let result = await bridge(session.sessionId, "getSetting", params)
        guard result.ok, active, var body = Self.object(result.resultJSON) else { return result.resultJSON }
        body["authSetting"] = effective(body["authSetting"] as? [String: Bool] ?? [:])
        return Self.json(body)
    }

    func openSettings(_ params: String, fromJS: Bool) async -> String {
        guard canPrompt, settings == nil else {
            return #"{"errMsg":"openSetting:fail busy"}"#
        }
        state.permissionError = nil
        state.subscriptionSnapshot = nil
        state.permissionsLoading = true
        state.showPermissionsSheet = true
        openedSettings = [:]
        do {
            defer { state.permissionsLoading = false }
            let subscriptions = !fromJS || Self.object(params)?["withSubscriptions"] as? Bool == true
            if subscriptions, !session.launchInfo.isBuiltInDemo, session.launchInfo.localWxapkgBase64 == nil {
                let query: [String:Any] = ["with_sub_msg":true, "version":"3.17.5", "ext_flag":0]
                let request: [String:Any] = ["api_name":"webapi_getuserallappauth", "data":query, "env":1, "operate_directly":false]
                let receipt = await bridge(session.sessionId, "operateWXData", Self.json(["data":request]))
                guard active, state.showPermissionsSheet else {
                    openedSettings = [:]
                    return #"{"errMsg":"openSetting:fail cancel"}"#
                }
                if let body = Self.operationBody(receipt) {
                    if body["auth_item"] is [[String:Any]] { openedSettings["authSetting"] = Self.remoteScopes(body) }
                    if let snapshot = MiniProgramSubscriptionSnapshot(body) {
                        state.subscriptionSnapshot = snapshot
                        openedSettings["subscriptionsSetting"] = snapshot.native
                    }
                }
            }
            if openedSettings["authSetting"] == nil {
                let result = await bridge(session.sessionId, "getSetting", params)
                guard active, state.showPermissionsSheet else {
                    openedSettings = [:]
                    return #"{"errMsg":"openSetting:fail cancel"}"#
                }
                if result.ok, let auth = Self.object(result.resultJSON)?["authSetting"] as? [String: Bool] {
                    openedSettings["authSetting"] = auth
                } else { state.permissionError = "无法获取远端权限，当前仅显示本机记录。" }
            }
        }
        state.localScopeOverrides = effective(openedSettings["authSetting"] as? [String: Bool] ?? [:])
        if !fromJS { return "" }
        guard active, state.showPermissionsSheet else {
            openedSettings = [:]
            return #"{"errMsg":"openSetting:fail cancel"}"#
        }
        return await withCheckedContinuation { settings = $0 }
    }

    func closeSettings() {
        let forcedDismiss = !state.showPermissionsSheet
        if !forcedDismiss {
            guard !state.permissionsLoading, state.pendingScopeChanges.isEmpty else { return }
        }
        let wasLoading = state.permissionsLoading
        state.permissionsLoading = false
        if forcedDismiss {
            state.pendingScopeChanges.removeAll()
        }
        state.showPermissionsSheet = false
        state.subscriptionSnapshot = nil
        defer { openedSettings = [:] }
        guard let waiter = settings else { return }
        settings = nil
        if wasLoading || !active {
            waiter.resume(returning: #"{"errMsg":"openSetting:fail cancel"}"#)
            return
        }
        // WAServiceMainContext.beforeSuccess reduces the array into the public map.
        let scopes = effective([:])
        var payload: [String: Any] = ["errMsg": "openSetting:ok"]
        payload["authSetting"] = rows(scopes)
        if let subscriptions = openedSettings["subscriptionsSetting"] { payload["subscriptionsSetting"] = subscriptions }
        waiter.resume(returning: Self.json(payload))
    }

    func userProfile(_ method: String, params: [String: Any]) async -> String {
        let fail = Self.json(["errMsg": "\(method):fail auth deny"])
        guard active, state.localScopeOverrides["scope.userInfo"] != false else { return fail }
        if method == "getUserProfile" {
            let reason = (params["desc"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            guard !reason.isEmpty, reason.count <= 80,
                  await ask(title: "申请获取微信资料", message: "「\(session.launchInfo.displayTitle)」申请获取头像和昵称。\n用途：\(reason)") else { return fail }
        }
        if state.localScopeOverrides["scope.userInfo"] != true {
            let result = await authorize(["scope": "scope.userInfo"])
            guard Self.object(result)?["errMsg"] as? String == "authorize:ok" else { return fail }
        }
        guard active, !Task.isCancelled else { return fail }
        let result = await bridge(session.sessionId, method, Self.json(params))
        guard active, state.localScopeOverrides["scope.userInfo"] == true, !Task.isCancelled else { return fail }
        return result.resultJSON
    }

    /// Requests emitted by untrusted JS may not manufacture a native confirmation
    /// or use a batch to bypass the profile/phone/subscription UI.
    static func permitsOperation(_ params: [String: Any], profile: Bool, runData: Bool = false) -> Bool {
        func permitted(_ value: Any?, depth: Int) -> Bool {
            guard depth < 6 else { return false }
            if let text = value as? String {
                guard text.utf8.count <= 5_242_880, let item = object(text) else { return false }
                return permitted(item, depth: depth + 1)
            }
            guard let item = value as? [String: Any] else { return false }
            let name = (item["api_name"] as? String ?? "").lowercased()
            if name.hasPrefix("webapi_getuserwxphone") || name == "webapi_getwxauserallphone" ||
                name == "webapi_subscribe_msg" ||
                (name == "webapi_getuserinfo" && !profile) || (name == "webapi_getwerunstep_history" && !runData) { return false }
            if let list = item["data_list"] {
                guard let items = list as? [Any], !items.isEmpty, items.count <= 100,
                      items.allSatisfy({ permitted($0, depth: depth + 1) }) else { return false }
            }
            return true
        }
        return permitted(params["data"], depth: 0)
    }

    func operate(_ params: [String: Any], raw: String) async -> String {
        let denied = #"{"errMsg":"operateWXData:fail use native authorization"}"#
        let request = (params["data"] as? [String: Any]) ?? (params["data"] as? String).flatMap(Self.object)
        let name = request?["api_name"] as? String
        guard active, foreground, !session.launchInfo.isBuiltInDemo, session.launchInfo.localWxapkgBase64 == nil,
              Self.permitsOperation(params, profile: true, runData: true) else { return denied }
        let needsRunData = !Self.permitsOperation(params, profile: true)
        let needsProfile = !Self.permitsOperation(params, profile: false, runData: true)
        // Sensitive requests cannot be hidden inside a batch or combined with
        // a separate operation when the user is reviewing just one purpose.
        if needsRunData || needsProfile {
            let scope = needsRunData ? "scope.werun" : "scope.userInfo"
            guard request?["data_list"] == nil,
                  name == (needsRunData ? "webapi_getwerunstep_history" : "webapi_getuserinfo"),
                  state.localScopeOverrides[scope] != false else { return denied }
            if state.localScopeOverrides[scope] != true {
                guard Self.object(await authorize(["scope": scope]))?["errMsg"] as? String == "authorize:ok" else {
                    return denied
                }
            }
        }
        guard active, foreground, !Task.isCancelled else { return denied }
        let res = await bridge(session.sessionId, "operateWXData", raw)
        guard active, foreground, !Task.isCancelled, !needsRunData || state.localScopeOverrides["scope.werun"] == true,
              !needsProfile || state.localScopeOverrides["scope.userInfo"] == true else { return denied }
        if name == "webapi_getwxauserprivacyauthinfo" { acceptGuideResponse(res) }
        if name == "webapi_getuserallappauth", let body = Self.operationBody(res) {
            return effectiveSettingsResponse(res, body: body)
        }
        guard res.ok || Self.object(res.resultJSON)?["errMsg"] as? String != "operateWXData:ok" else {
            return #"{"errMsg":"operateWXData:fail unavailable"}"#
        }
        return res.resultJSON
    }

    func weRun() async -> String {
        let request: [String: Any] = ["data":["api_name":"webapi_getwerunstep_history", "data":[String:Any](),
                                             "operate_directly":false, "env":1]]
        let response = await operate(request, raw: Self.json(request))
        let receipt = MiniProgramBridgeResult(ok: true, resultJSON: response)
        guard let body = Self.operationBody(receipt),
              let encrypted = (body["encryptedData"] ?? body["encrypted_data"]) as? String, !encrypted.isEmpty,
              let iv = body["iv"] as? String, !iv.isEmpty else {
            return #"{"errMsg":"getWeRunData:fail encrypted data unavailable or not authorized"}"#
        }
        var result: [String: Any] = ["errMsg":"getWeRunData:ok","encryptedData":encrypted,"iv":iv]
        result["cloudID"] = body["cloudID"] ?? body["cloud_id"]
        return Self.json(result)
    }

    /// The webview adapter reads data.code from a JSON string, never the
    /// prepare token or the account's plaintext phone number.
    static func phoneReply(method: String, allowed: Bool, receipt: MiniProgramBridgeResult) -> MiniProgramBridgeResult {
        let name = ["getPhoneNumber", "getPhoneNumberV2", "getRealtimePhoneNumber"].contains(method)
            ? method : "getPhoneNumber"
        func failure() -> MiniProgramBridgeResult {
            var failure: [String: Any] = ["errMsg": "\(name):fail \(allowed ? "unavailable" : "user deny")"]
            if !allowed { failure["errno"] = 1400001 }
            return .init(ok: false, resultJSON: json(failure))
        }
        guard allowed, receipt.ok, let obj = object(receipt.resultJSON),
              let status = obj["errMsg"] as? String, ["getPhoneNumber:ok", "\(name):ok"].contains(status) else {
            return failure()
        }
        let nested = (obj["data"] as? String).flatMap(object) ?? (obj["data"] as? [String:Any]) ?? [:]
        for layer in [obj, nested] {
            for key in ["err_no","errno","err_code","errcode","ret"] where layer[key] != nil {
                guard let code = layer[key] as? NSNumber, code.stringValue == "0",
                      String(cString: code.objCType) != "c" else { return failure() }
            }
        }
        var data: [String: Any] = [:]
        if let code = (obj["code"] ?? nested["code"]) as? String,
           !code.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { data["code"] = code }
        if let encrypted = (obj["encryptedData"] ?? nested["encryptedData"]) as? String, !encrypted.isEmpty,
           let iv = (obj["iv"] ?? nested["iv"]) as? String, !iv.isEmpty {
            data["encryptedData"] = encrypted
            data["iv"] = iv
        }
        guard data["code"] != nil || (name == "getPhoneNumber" && data["encryptedData"] != nil) else {
            return failure()
        }
        if let cloud = (obj["cloud_id"] ?? obj["cloudID"] ?? nested["cloud_id"]) as? String, !cloud.isEmpty {
            data["cloud_id"] = cloud
            data["cloudID"] = cloud
        }
        var result = data
        result["data"] = json(data)
        result["errMsg"] = "\(name):ok"
        return .init(ok: true, resultJSON: json(result))
    }

    static func telephone(_ input: String) -> URL? {
        guard input.utf8.count <= 64 else { return nil }
        let number = input.filter { !" ()-".contains($0) }
        let digits = number.hasPrefix("+") ? number.dropFirst() : number[...]
        guard (1...20).contains(digits.utf8.count), digits.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
        return URL(string: "tel:\(number)")
    }

    static func customerServiceURL(_ params: [String: Any]) -> URL? {
        guard let corp = params["corpId"] as? String, !corp.isEmpty, corp.count <= 128,
              corp.utf8.allSatisfy({ $0.isASCIIAlphaNumeric || $0 == 95 || $0 == 45 }),
              let ext = (params["extInfo"] as? [String: Any]) ?? (params["extInfo"] as? String).flatMap(object),
              let raw = ext["url"] as? String, raw.utf8.count <= 2048,
              let parts = URLComponents(string: raw), parts.scheme?.lowercased() == "https",
              parts.percentEncodedHost?.lowercased() == "work.weixin.qq.com",
              parts.user == nil, parts.password == nil, parts.port == nil, parts.fragment == nil,
              parts.percentEncodedPath.range(of: "^/kf/[a-zA-Z0-9_-]+/?$", options: .regularExpression) != nil,
              parts.queryItems?.allSatisfy({ ["scene", "scene_param"].contains($0.name) }) != false else { return nil }
        return parts.url
    }

    private var canRememberSubscriptions: Bool {
        session.launchInfo.accountUsername?.isEmpty == false && !session.launchInfo.appId.isEmpty &&
            !session.launchInfo.isBuiltInDemo && session.launchInfo.localWxapkgBase64 == nil
    }

    func forgetSubscription(_ id: String) {
        guard let saved = state.rememberedSubscriptions.removeValue(forKey: id) else { return }
        subscriptionRevision = UUID()
        store.remove(key: saved.storageKey)
        store.flushSync()
    }

    private func saveSubscriptions(_ choices: [MiniProgramSubscriptionChoice]) {
        let writes = choices.compactMap { item -> (String, String, String)? in
            guard let bytes = try? JSONEncoder().encode(item) else { return nil }
            return (item.storageKey, String(decoding: bytes, as: UTF8.self), "Object")
        }
        guard writes.count == choices.count, store.setBatch(storageId: 0, values: writes) else {
            state.permissionError = "未能保存订阅选择，下次将重新询问。"
            return
        }
        store.flushSync()
        for item in choices { state.rememberedSubscriptions[item.id] = item }
    }

    private func subscriptionRPC(_ properties: [String: Any]) async -> [String: Any]? {
        var request = properties
        request["AppId"] = session.launchInfo.appId
        let payload: [String: Any] = ["api_name": "webapi_subscribe_msg", "data": request,
                                      "operate_directly": false, "env": 1]
        let reply = await bridge(session.sessionId, "operateWXData", Self.json(["data": payload]))
        guard active, foreground, !Task.isCancelled else { return nil }
        return Self.operationBody(reply, requireConfirmation: properties["ActionType"] as? Int == 2)
    }

    private static func operationBody(_ reply: MiniProgramBridgeResult, requireConfirmation: Bool = false) -> [String: Any]? {
        guard reply.ok, let envelope = Self.object(reply.resultJSON),
              envelope["errMsg"] as? String == "operateWXData:ok",
              let result = (envelope["data"] as? String).flatMap(Self.object) ?? (envelope["data"] as? [String: Any])
        else { return nil }
        let body = (result["data"] as? [String: Any]) ?? (result["data"] as? String).flatMap(Self.object) ?? result
        var confirmed = false
        for layer in [result, body] {
            for key in ["err_no", "errno", "err_code", "errcode", "errCode", "ret"] where layer[key] != nil {
                guard let code = layer[key] as? NSNumber, code.stringValue == "0",
                      String(cString: code.objCType) != "c" else { return nil }
                confirmed = true
            }
        }
        guard !requireConfirmation || confirmed else { return nil }
        var decoded = body
        // Encrypted fields are siblings of data on the actual operateWXData
        // envelope, rather than always being part of the decoded JSON.
        for key in ["encryptedData", "iv", "cloud_id"] where result[key] != nil { decoded[key] = result[key] }
        return decoded
    }

    /// Official 3.17.5: read template metadata before asking; an accepted UI
    /// decision alone is not a receipt. Never replay the commit after a timeout.
    func subscribe(_ params: [String: Any]) async -> String {
        let method = "requestSubscribeMessage"
        func fail(_ reason: String, _ code: Int) -> String {
            Self.json(["errMsg": "\(method):fail \(reason)", "errCode": code])
        }
        guard let ids = params["tmplIds"] as? [String], !ids.isEmpty else { return fail("empty template ids", 10001) }
        guard ids.count <= 5 else { return fail("too many templates", 20003) }
        guard Set(ids).count == ids.count, ids.allSatisfy({ id in
            !id.isEmpty && id.utf8.count <= 256 && !["errMsg", "errCode", "errno", "__proto__", "constructor"].contains(id)
            && id.utf8.allSatisfy({ $0.isASCIIAlphaNumeric || $0 == 95 || $0 == 45 })
        }) else { return fail("invalid template id", 10004) }
        guard !session.launchInfo.isBuiltInDemo, session.launchInfo.localWxapkgBase64 == nil,
              canPrompt, requesting.insert(method).inserted else { return fail("busy or unavailable", 10005) }
        defer { requesting.remove(method) }
        let read: [String: Any] = ["ActionType": 1, "ItemList": ids.map { ["TemplateId": $0] }]
        guard let response = await subscriptionRPC(read), let info = response["InfoList"] as? [[String: Any]] else {
            return fail("template lookup failed", 20001)
        }
        var result: [String: Any] = ["errMsg": "\(method):ok"]
        var reviewed = [MiniProgramSubscriptionChoice]()
        for id in ids {
            let matches = info.filter { ($0["TemplateId"] as? String) == id }
            if matches.isEmpty {
                forgetSubscription(id)
                result[id] = "ban"
                continue
            }
            guard matches.count == 1, let template = matches.first,
                  let title = (template["Title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  !title.isEmpty, title.count <= 100, !title.unicodeScalars.contains(where: {
                      CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
                  }), let type = template["TemplateType"] as? Int else { return fail("invalid template", 20001) }
            let saved = state.rememberedSubscriptions[id]
            if let saved, saved.title != title || saved.type != type { forgetSubscription(id) }
            reviewed.append(.init(id: id, title: title, type: type,
                                  allowed: state.rememberedSubscriptions[id]?.allowed ?? true))
        }
        guard !reviewed.isEmpty else { return Self.json(result) }
        guard canPrompt else { return fail("busy", 10005) }
        var revision = subscriptionRevision
        let allSaved = canRememberSubscriptions && reviewed.allSatisfy { state.rememberedSubscriptions[$0.id] == $0 }
        var remember = false
        if !allSaved {
            let titles = reviewed.map { "• \($0.frequency)：\($0.title)" }.joined(separator: "\n")
            let source = "「\(session.launchInfo.displayTitle)」\n\(session.launchInfo.appId)"
            let prompt = MiniProgramRuntimeState.HostConsent(
                title: "订阅小程序通知", message: source + "\n" + titles,
                allow: "允许", deny: reviewed.count > 1 ? "全部拒绝" : "拒绝",
                subscriptions: reviewed, subscriptionSource: source, canRemember: canRememberSubscriptions)
            guard let answer = await present(prompt), canPrompt, revision == subscriptionRevision else {
                return fail("cancel", 10005)
            }
            remember = answer.remember && canRememberSubscriptions
            for i in reviewed.indices {
                let id = reviewed[i].id
                reviewed[i].allowed = answer.allowed && (answer.selected?.contains(id) ?? true)
                // A changed decision invalidates the old preference even if
                // the new submission fails. Never reuse a withdrawn approval.
                if state.rememberedSubscriptions[id] != reviewed[i] { forgetSubscription(id) }
            }
            revision = subscriptionRevision
        }
        // Always submit exactly once, including remembered one-time templates.
        // Reject-all uses the SDK's OpType=2; selection is per item on confirm.
        let anyAllowed = reviewed.contains(where: \.allowed)
        let items: [[String: Any]] = reviewed.map {
            ["TemplateId": $0.id, "ChooseStatus": !anyAllowed || $0.allowed ? 1 : 0]
        }
        let decision: [String: Any] = ["OpType": anyAllowed ? 1 : 2, "UIItem": items]
        guard await subscriptionRPC(["ActionType": 2, "UIData": decision]) != nil else {
            return fail("subscription not confirmed", 10002)
        }
        if remember, revision == subscriptionRevision { saveSubscriptions(reviewed) }
        for item in reviewed { result[item.id] = item.allowed ? "accept" : "reject" }
        return Self.json(result)
    }

}

private extension UInt8 {
    var isASCIIAlphaNumeric: Bool {
        (48...57).contains(self) || (65...90).contains(self) || (97...122).contains(self)
    }
}
#endif
