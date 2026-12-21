import Compression
import CryptoKit
import Foundation
import Security

// MARK: - Credentials & Settings

struct PiliCredentials: Codable, Equatable, Sendable {
    var sessdata: String = ""
    var biliJct: String = ""
    var dedeUserID: String = ""
    var buvid3: String = ""
    var buvid4: String = ""
    var accessKey: String = ""
    var refreshToken: String = ""

    var isLoggedIn: Bool {
        !sessdata.isEmpty && !biliJct.isEmpty
    }

    init() {}

    init(
        sessdata: String = "",
        biliJct: String = "",
        dedeUserID: String = "",
        buvid3: String = "",
        buvid4: String = "",
        accessKey: String = "",
        refreshToken: String = ""
    ) {
        self.sessdata = sessdata
        self.biliJct = biliJct
        self.dedeUserID = dedeUserID
        self.buvid3 = buvid3
        self.buvid4 = buvid4
        self.accessKey = accessKey
        self.refreshToken = refreshToken
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sessdata = try c.decodeIfPresent(String.self, forKey: .sessdata) ?? ""
        biliJct = try c.decodeIfPresent(String.self, forKey: .biliJct) ?? ""
        dedeUserID = try c.decodeIfPresent(String.self, forKey: .dedeUserID) ?? ""
        buvid3 = try c.decodeIfPresent(String.self, forKey: .buvid3) ?? ""
        buvid4 = try c.decodeIfPresent(String.self, forKey: .buvid4) ?? ""
        accessKey = try c.decodeIfPresent(String.self, forKey: .accessKey) ?? ""
        refreshToken = try c.decodeIfPresent(String.self, forKey: .refreshToken) ?? ""
    }

    func cookieHeader(includeAuth: Bool) -> String {
        var parts: [String] = []
        if !buvid3.isEmpty { parts.append("buvid3=\(buvid3)") }
        if !buvid4.isEmpty { parts.append("buvid4=\(buvid4)") }
        if includeAuth, isLoggedIn {
            parts.append("SESSDATA=\(sessdata)")
            parts.append("bili_jct=\(biliJct)")
            if !dedeUserID.isEmpty { parts.append("DedeUserID=\(dedeUserID)") }
        }
        return parts.joined(separator: "; ")
    }
}

final class PiliPlusCredentialStore: @unchecked Sendable {
    static let shared = PiliPlusCredentialStore()

    private let lock = NSLock()
    private let service = "dev.agentwechat.xiaomei.piliplus"
    private let account = "bilibili_credentials_v1"
    private let defaults = UserDefaults.standard
    private let guestKey = "litetalk.piliplus.guestMode"
    private let incognitoKey = "litetalk.piliplus.incognitoPlay"
    private let preferredQnKey = "litetalk.piliplus.preferredQn"
    private let danmakuEnabledKey = "litetalk.piliplus.danmakuEnabled"
    private let scopeBindingPrefix = "litetalk.piliplus.scopeBinding."
    private let savedAccountsKey = "litetalk.piliplus.accounts.v1"

    private init() {}

    func loadCredentials() -> PiliCredentials {
        lock.withLock {
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
                kSecAttrAccount as String: account,
                kSecReturnData as String: true,
                kSecMatchLimit as String: kSecMatchLimitOne,
            ]
            var item: CFTypeRef?
            let status = SecItemCopyMatching(query as CFDictionary, &item)
            if status == errSecSuccess, let data = item as? Data,
               let decoded = try? JSONDecoder().decode(PiliCredentials.self, from: data) {
                return decoded
            }
            return PiliCredentials()
        }
    }

    func saveCredentials(_ creds: PiliCredentials) {
        lock.withLock {
            guard let data = try? JSONEncoder().encode(creds) else { return }
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service,
                kSecAttrAccount as String: account,
            ]
            SecItemDelete(query as CFDictionary)
            var addQuery = query
            addQuery[kSecValueData as String] = data
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            SecItemAdd(addQuery as CFDictionary, nil)
        }
    }

    func clearAuth() {
        var creds = loadCredentials()
        creds.sessdata = ""
        creds.biliJct = ""
        creds.dedeUserID = ""
        creds.accessKey = ""
        creds.refreshToken = ""
        saveCredentials(creds)
    }

    var guestMode: Bool {
        get { defaults.bool(forKey: guestKey) }
        set { defaults.set(newValue, forKey: guestKey) }
    }

    var incognitoPlay: Bool {
        get { defaults.bool(forKey: incognitoKey) }
        set { defaults.set(newValue, forKey: incognitoKey) }
    }

    var preferredQuality: Int {
        get {
            let v = defaults.integer(forKey: preferredQnKey)
            return v > 0 ? v : 80
        }
        set { defaults.set(newValue, forKey: preferredQnKey) }
    }

    var danmakuEnabled: Bool {
        get {
            if defaults.object(forKey: danmakuEnabledKey) == nil { return true }
            return defaults.bool(forKey: danmakuEnabledKey)
        }
        set { defaults.set(newValue, forKey: danmakuEnabledKey) }
    }

    func scopeBindingRaw(for scope: PiliAccountScope) -> String {
        defaults.string(forKey: scopeBindingPrefix + scope.rawValue) ?? ""
    }

    func setScopeBindingRaw(_ value: String, for scope: PiliAccountScope) {
        if value.isEmpty {
            defaults.removeObject(forKey: scopeBindingPrefix + scope.rawValue)
        } else {
            defaults.set(value, forKey: scopeBindingPrefix + scope.rawValue)
        }
    }

    func scopedCredentials(for scope: PiliAccountScope, main: PiliCredentials) -> (creds: PiliCredentials, allowAuth: Bool) {
        guard scope != .main else { return (main, true) }
        let binding = scopeBindingRaw(for: scope)
        if binding == "anonymous" {
            var anon = main
            anon.sessdata = ""
            anon.biliJct = ""
            anon.dedeUserID = ""
            anon.accessKey = ""
            anon.refreshToken = ""
            return (anon, false)
        }
        if let mid = Int(binding),
           let data = defaults.data(forKey: savedAccountsKey),
           let saved = try? JSONDecoder().decode([PiliSavedAccount].self, from: data),
           let match = saved.first(where: { $0.mid == mid }) {
            return (match.credentials, true)
        }
        return (main, true)
    }
}

// MARK: - API Errors

enum PiliAPIError: LocalizedError {
    case invalidURL
    case network(String)
    case server(code: Int, message: String)
    case decodeFailed
    case loginRequired
    case noPlayableStream

    var errorDescription: String? {
        switch self {
        case .invalidURL: return "无效的请求地址"
        case .network(let msg): return "网络请求失败：\(msg)"
        case .server(let code, let msg): return msg.isEmpty ? "接口返回错误（\(code)）" : "\(msg)（\(code)）"
        case .decodeFailed: return "响应数据解析失败"
        case .loginRequired: return "请先登录 Bilibili 账号后再执行此操作"
        case .noPlayableStream: return "暂未获取到可播放的音视频流"
        }
    }
}

// MARK: - API Client & WBI Signer

actor PiliPlusAPIClient {
    static let shared = PiliPlusAPIClient()

    static let browserUserAgent =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    static let referer = "https://www.bilibili.com/"

    private static let mixinKeyEncTab: [Int] = [
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
    ]

    var session: URLSession
    var credentials: PiliCredentials
    private var cachedMixinKey: String?
    private var mixinKeyDay: Int = -1
    private var buvidFetched = false

    private init() {
        self.session = Self.makeConfiguredSession()
        self.credentials = PiliPlusCredentialStore.shared.loadCredentials()
    }

    private static func makeConfiguredSession() -> URLSession {
        let cfg = URLSessionConfiguration.default
        let timeout = TimeInterval(max(5, PiliRuntimeConfigCache.shared.networkTimeoutSeconds))
        cfg.timeoutIntervalForRequest = timeout
        cfg.timeoutIntervalForResource = max(30, timeout * 2)
        cfg.httpShouldSetCookies = false
        let proxyRaw = PiliRuntimeConfigCache.shared.customProxyHostPort.trimmingCharacters(in: .whitespacesAndNewlines)
        if !proxyRaw.isEmpty {
            let parts = proxyRaw.split(separator: ":", maxSplits: 1)
            if parts.count == 2, let port = Int(parts[1]) {
                let host = String(parts[0])
                cfg.connectionProxyDictionary = [
                    "HTTPEnable": 1,
                    "HTTPProxy": host,
                    "HTTPPort": port,
                    "HTTPSEnable": 1,
                    "HTTPSProxy": host,
                    "HTTPSPort": port,
                ]
            }
        }
        return URLSession(configuration: cfg)
    }

    func reloadNetworkSession() {
        let previous = session
        session = Self.makeConfiguredSession()
        previous.finishTasksAndInvalidate()
    }

    func currentCredentials() -> PiliCredentials {
        credentials
    }

    func isLoggedIn() -> Bool {
        credentials.isLoggedIn
    }

    func logout() {
        let jct = credentials.biliJct
        let cookie = credentials.cookieHeader(includeAuth: true)
        if !jct.isEmpty && !cookie.isEmpty {
            Task {
                await Self.sendRemoteLogout(csrf: jct, cookie: cookie, session: session)
            }
        }
        PiliPlusCredentialStore.shared.clearAuth()
        credentials = PiliPlusCredentialStore.shared.loadCredentials()
        cachedMixinKey = nil
        mixinKeyDay = -1
    }

    func logoutRemoteAndClear() async {
        let jct = credentials.biliJct
        let cookie = credentials.cookieHeader(includeAuth: true)
        if !jct.isEmpty && !cookie.isEmpty {
            await Self.sendRemoteLogout(csrf: jct, cookie: cookie, session: session)
        }
        PiliPlusCredentialStore.shared.clearAuth()
        credentials = PiliPlusCredentialStore.shared.loadCredentials()
        cachedMixinKey = nil
        mixinKeyDay = -1
    }

    private static func sendRemoteLogout(csrf: String, cookie: String, session: URLSession) async {
        guard let url = URL(string: "https://passport.bilibili.com/login/exit/v2") else { return }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        req.setValue("application/x-www-form-urlencoded; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue(cookie, forHTTPHeaderField: "Cookie")
        req.httpBody = Data("biliCSRF=\(Self.wbiEncodeComponent(csrf))".utf8)
        _ = try? await session.data(for: req)
    }

    func switchCredentials(_ next: PiliCredentials) async throws -> PiliAccountSession {
        credentials = next
        PiliPlusCredentialStore.shared.saveCredentials(next)
        cachedMixinKey = nil
        mixinKeyDay = -1
        return try await fetchAccountInfo()
    }

    @discardableResult
    func importCookieString(_ rawCookie: String) async throws -> PiliAccountSession {
        var next = credentials
        for part in rawCookie.split(separator: ";") {
            let trimmed = part.trimmingCharacters(in: .whitespacesAndNewlines)
            guard let eq = trimmed.firstIndex(of: "=") else { continue }
            let k = String(trimmed[..<eq]).trimmingCharacters(in: .whitespacesAndNewlines)
            let v = String(trimmed[trimmed.index(after: eq)...]).trimmingCharacters(in: .whitespacesAndNewlines)
            switch k {
            case "SESSDATA": next.sessdata = v
            case "bili_jct": next.biliJct = v
            case "DedeUserID": next.dedeUserID = v
            case "buvid3": next.buvid3 = v
            case "buvid4": next.buvid4 = v
            default: break
            }
        }
        guard next.isLoggedIn else {
            throw PiliAPIError.server(code: -1, message: "Cookie 中缺少 SESSDATA 或 bili_jct")
        }
        credentials = next
        PiliPlusCredentialStore.shared.saveCredentials(next)
        cachedMixinKey = nil
        mixinKeyDay = -1
        return try await fetchAccountInfo()
    }

    // MARK: - SPI / WBI

    func ensureBuvidIfNeeded() async {
        let overrideBuvid = PiliRuntimeConfigCache.shared.customBuvid.trimmingCharacters(in: .whitespacesAndNewlines)
        if !overrideBuvid.isEmpty {
            if credentials.buvid3 != overrideBuvid {
                var updated = credentials
                updated.buvid3 = overrideBuvid
                credentials = updated
                PiliPlusCredentialStore.shared.saveCredentials(updated)
            }
            buvidFetched = true
            return
        }
        if buvidFetched, !credentials.buvid3.isEmpty { return }
        buvidFetched = true
        guard credentials.buvid3.isEmpty else { return }
        guard let url = URL(string: "https://api.bilibili.com/x/frontend/finger/spi") else { return }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        if let (data, _) = try? await session.data(for: req),
           let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let d = root["data"] as? [String: Any] {
            var updated = credentials
            updated.buvid3 = (d["b_3"] as? String) ?? updated.buvid3
            updated.buvid4 = (d["b_4"] as? String) ?? updated.buvid4
            credentials = updated
            PiliPlusCredentialStore.shared.saveCredentials(updated)
        }
    }

    private func getMixinKey(forceRefresh: Bool = false) async -> String {
        let day = Calendar.current.component(.day, from: Date())
        if !forceRefresh, let cachedMixinKey, mixinKeyDay == day, !cachedMixinKey.isEmpty {
            return cachedMixinKey
        }
        guard let root = try? await rawGetJSON("https://api.bilibili.com/x/web-interface/nav", includeAuth: true),
              let data = root["data"] as? [String: Any],
              let wbiImg = data["wbi_img"] as? [String: Any],
              let imgURL = wbiImg["img_url"] as? String,
              let subURL = wbiImg["sub_url"] as? String else {
            return cachedMixinKey ?? ""
        }
        let imgKey = Self.stem(of: imgURL)
        let subKey = Self.stem(of: subURL)
        let combined = Array(imgKey + subKey)
        guard !combined.isEmpty else { return "" }
        let mixed = String(Self.mixinKeyEncTab.compactMap { idx in
            idx < combined.count ? combined[idx] : nil
        })
        cachedMixinKey = mixed
        mixinKeyDay = day
        return mixed
    }

    private static func stem(of urlString: String) -> String {
        guard let last = urlString.split(separator: "/").last else { return "" }
        if let dot = last.firstIndex(of: ".") {
            return String(last[..<dot])
        }
        return String(last)
    }

    static func wbiEncodeComponent(_ s: String) -> String {
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-_.~")
        return s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s
    }

    func signWBI(_ params: [String: String]) async -> [String: String] {
        let mixinKey = await getMixinKey()
        var signed = params
        signed["wts"] = String(Int(Date().timeIntervalSince1970))
        let stripSet = CharacterSet(charactersIn: "!'()*")
        let sortedKeys = signed.keys.sorted()
        let query = sortedKeys.map { key -> String in
            let rawVal = signed[key] ?? ""
            let cleaned = String(rawVal.unicodeScalars.filter { !stripSet.contains($0) })
            return "\(Self.wbiEncodeComponent(key))=\(Self.wbiEncodeComponent(cleaned))"
        }.joined(separator: "&")
        let digest = Insecure.MD5.hash(data: Data((query + mixinKey).utf8))
        signed["w_rid"] = digest.map { String(format: "%02x", $0) }.joined()
        return signed
    }

    // MARK: - HTTP Core

    private func resolvedScope(for baseURL: String) -> PiliAccountScope {
        if baseURL.contains("/feed/rcmd") || baseURL.contains("/x/v2/feed/index") {
            return .recommend
        }
        if baseURL.contains("/x/player/wbi/playurl") || baseURL.contains("/x/player/playurl") || baseURL.contains("/x/web-interface/view/detail") {
            return .video
        }
        if baseURL.contains("/x/polymer/web-dynamic/") {
            return .dynamics
        }
        return .main
    }

    func rawGetJSON(
        _ baseURL: String,
        query: [String: String] = [:],
        includeAuth: Bool = true
    ) async throws -> [String: Any] {
        await ensureBuvidIfNeeded()
        guard var comps = URLComponents(string: baseURL) else { throw PiliAPIError.invalidURL }
        if !query.isEmpty {
            comps.queryItems = query.keys.sorted().map { URLQueryItem(name: $0, value: query[$0]) }
        }
        guard let url = comps.url else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        let scope = resolvedScope(for: baseURL)
        let scoped = PiliPlusCredentialStore.shared.scopedCredentials(for: scope, main: credentials)
        let anonRcmd = PiliRuntimeConfigCache.shared.anonymousForRecommend && scope == .recommend
        let effectiveAuth = includeAuth && scoped.allowAuth && !PiliPlusCredentialStore.shared.guestMode && !anonRcmd
        var activeCreds = scoped.creds
        let customBuvid = PiliRuntimeConfigCache.shared.customBuvid.trimmingCharacters(in: .whitespacesAndNewlines)
        if !customBuvid.isEmpty { activeCreds.buvid3 = customBuvid }
        let cookie = activeCreds.cookieHeader(includeAuth: effectiveAuth)
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        if PiliRuntimeConfigCache.shared.freeFlowSupport {
            req.setValue("1", forHTTPHeaderField: "X-Free-Flow")
        }

        let maxRetries = max(0, min(5, PiliRuntimeConfigCache.shared.networkRetryCount))
        let retryDelay = max(0.2, PiliRuntimeConfigCache.shared.networkRetryDelaySeconds)
        var lastError: Error?
        var responseData: Data?
        for attempt in 0...maxRetries {
            do {
                let (data, _) = try await session.data(for: req)
                responseData = data
                break
            } catch {
                lastError = error
                if error is CancellationError || (error as? URLError)?.code == .cancelled || attempt == maxRetries {
                    throw error
                }
                if PiliRuntimeConfigCache.shared.enableRuntimeLog {
                    let msg = "GET 重试(\(attempt + 1)/\(maxRetries)) \(url.path): \(error.localizedDescription)"
                    await MainActor.run { PiliLogStore.shared.log(.warn, category: "Network", msg) }
                }
                try? await Task.sleep(for: .seconds(retryDelay))
            }
        }
        guard let data = responseData else { throw lastError ?? PiliAPIError.decodeFailed }
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let code = obj["code"] as? Int ?? 0
        if code == -352, let voucher = (obj["data"] as? [String: Any])?["v_voucher"] as? String, !voucher.isEmpty {
            await MainActor.run { PiliGaiaVgateCoordinator.shared.present(vVoucher: voucher) }
        }
        if PiliRuntimeConfigCache.shared.enableRuntimeLog && code != 0 {
            let errText = (obj["message"] as? String) ?? ""
            let msg = "GET \(url.path) code=\(code) \(errText)"
            await MainActor.run { PiliLogStore.shared.log(.warn, category: "API", msg) }
        }
        return obj
    }

    func getData(
        _ baseURL: String,
        query: [String: String] = [:],
        wbi: Bool = false,
        includeAuth: Bool = true
    ) async throws -> Any {
        let params = wbi ? await signWBI(query) : query
        let root = try await rawGetJSON(baseURL, query: params, includeAuth: includeAuth)
        let code = (root["code"] as? Int) ?? -1
        if code != 0 {
            let msg = (root["message"] as? String) ?? ""
            throw PiliAPIError.server(code: code, message: msg)
        }
        return root["data"] ?? root["result"] ?? [String: Any]()
    }

    func postForm(
        _ baseURL: String,
        form: [String: String],
        requireLogin: Bool = true
    ) async throws -> [String: Any] {
        if requireLogin, !credentials.isLoggedIn {
            throw PiliAPIError.loginRequired
        }
        await ensureBuvidIfNeeded()
        guard let url = URL(string: baseURL) else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        req.setValue("application/x-www-form-urlencoded; charset=utf-8", forHTTPHeaderField: "Content-Type")
        let cookie = credentials.cookieHeader(includeAuth: true)
        if !cookie.isEmpty { req.setValue(cookie, forHTTPHeaderField: "Cookie") }
        var fullForm = form
        if requireLogin, fullForm["csrf"] == nil {
            fullForm["csrf"] = credentials.biliJct
        }
        let body = fullForm.keys.sorted().map { k in
            "\(Self.wbiEncodeComponent(k))=\(Self.wbiEncodeComponent(fullForm[k] ?? ""))"
        }.joined(separator: "&")
        req.httpBody = Data(body.utf8)
        let (data, _) = try await session.data(for: req)
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let code = (root["code"] as? Int) ?? -1
        if code != 0 {
            throw PiliAPIError.server(code: code, message: (root["message"] as? String) ?? "")
        }
        return root
    }

    // MARK: - Auth & Account

    func fetchAccountInfo() async throws -> PiliAccountSession {
        guard credentials.isLoggedIn else {
            throw PiliAPIError.loginRequired
        }
        let root = try await rawGetJSON("https://api.bilibili.com/x/web-interface/nav", includeAuth: true)
        let code = (root["code"] as? Int) ?? -1
        guard code == 0, let d = root["data"] as? [String: Any], (d["isLogin"] as? Bool) == true else {
            throw PiliAPIError.server(code: code, message: (root["message"] as? String) ?? "登录已失效")
        }
        let vip = d["vipStatus"] as? Int ?? 0
        let levelInfo = d["level_info"] as? [String: Any]
        let session = PiliAccountSession(
            mid: d["mid"] as? Int ?? 0,
            uname: (d["uname"] as? String) ?? "B站用户",
            face: PiliFormat.httpsURL((d["face"] as? String) ?? ""),
            level: levelInfo?["current_level"] as? Int ?? 0,
            vipStatus: vip,
            coinCount: d["money"] as? Double ?? 0,
            isLogin: true
        )
        return session
    }

    struct QRLoginSession: Sendable {
        let url: String
        let qrcodeKey: String
    }

    enum QRLoginPollState: Sendable {
        case waitingScan
        case scannedNeedConfirm
        case expired
        case succeeded(PiliAccountSession)
    }

    func generateWebQRCode() async throws -> QRLoginSession {
        let raw = try await getData("https://passport.bilibili.com/x/passport-login/web/qrcode/generate", includeAuth: false)
        guard let dict = raw as? [String: Any],
              let qrURL = dict["url"] as? String,
              let key = dict["qrcode_key"] as? String else {
            throw PiliAPIError.decodeFailed
        }
        return QRLoginSession(url: qrURL, qrcodeKey: key)
    }

    func pollWebQRCode(qrcodeKey: String) async throws -> QRLoginPollState {
        guard var comps = URLComponents(string: "https://passport.bilibili.com/x/passport-login/web/qrcode/poll") else {
            throw PiliAPIError.invalidURL
        }
        comps.queryItems = [URLQueryItem(name: "qrcode_key", value: qrcodeKey)]
        guard let url = comps.url else { throw PiliAPIError.invalidURL }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        let (data, response) = try await session.data(for: req)
        guard let root = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let d = root["data"] as? [String: Any] else {
            throw PiliAPIError.decodeFailed
        }
        let code = d["code"] as? Int ?? -1
        switch code {
        case 86101: return .waitingScan
        case 86090: return .scannedNeedConfirm
        case 86038: return .expired
        case 0:
            var next = credentials
            if let http = response as? HTTPURLResponse,
               let respURL = http.url {
                let headerDict = Dictionary(
                    uniqueKeysWithValues: http.allHeaderFields.compactMap { k, v -> (String, String)? in
                        guard let ks = k as? String, let vs = v as? String else { return nil }
                        return (ks, vs)
                    }
                )
                let cookies = HTTPCookie.cookies(withResponseHeaderFields: headerDict, for: respURL)
                for c in cookies {
                    switch c.name {
                    case "SESSDATA": next.sessdata = c.value
                    case "bili_jct": next.biliJct = c.value
                    case "DedeUserID": next.dedeUserID = c.value
                    case "buvid3": next.buvid3 = c.value
                    default: break
                    }
                }
            }
            if let redirectStr = d["url"] as? String,
               let comps = URLComponents(string: redirectStr) {
                for item in comps.queryItems ?? [] {
                    switch item.name {
                    case "SESSDATA": if next.sessdata.isEmpty { next.sessdata = item.value ?? "" }
                    case "bili_jct": if next.biliJct.isEmpty { next.biliJct = item.value ?? "" }
                    case "DedeUserID": if next.dedeUserID.isEmpty { next.dedeUserID = item.value ?? "" }
                    default: break
                    }
                }
            }
            guard next.isLoggedIn else { throw PiliAPIError.decodeFailed }
            credentials = next
            PiliPlusCredentialStore.shared.saveCredentials(next)
            cachedMixinKey = nil
            mixinKeyDay = -1
            let acc = try await fetchAccountInfo()
            return .succeeded(acc)
        default:
            let msg = (d["message"] as? String) ?? "扫码登录异常"
            throw PiliAPIError.server(code: code, message: msg)
        }
    }

    // MARK: - Home Feeds

    func fetchRecommendFeed(freshIdx: Int) async throws -> [PiliVideoItem] {
        do {
            let query: [String: String] = [
                "fresh_type": freshIdx <= 1 ? "3" : "4",
                "version": "1",
                "ps": "20",
                "fresh_idx": String(max(1, freshIdx)),
                "fresh_idx_1h": String(max(1, freshIdx)),
                "homepage_ver": "1",
                "feed_version": "V8",
            ]
            let data = try await getData(
                "https://api.bilibili.com/x/web-interface/wbi/index/top/feed/rcmd",
                query: query,
                wbi: true
            )
            if let dict = data as? [String: Any], let list = dict["item"] as? [[String: Any]] {
                let parsed = list.compactMap(Self.parseRecommendVideo)
                if !parsed.isEmpty { return parsed }
            }
        } catch {
            if error is CancellationError || (error as? URLError)?.code == .cancelled {
                throw error
            }
        }
        return try await fetchPopular(page: max(1, freshIdx))
    }

    func fetchPopular(page: Int) async throws -> [PiliVideoItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/popular",
            query: ["pn": String(max(1, page)), "ps": "20"]
        )
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func fetchRanking(partition: PiliRankingPartition) async throws -> [PiliVideoItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/ranking/v2",
            query: ["rid": String(partition.rawValue), "type": "all"]
        )
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap(Self.parseArchiveVideo)
    }

    func fetchLiveFeed(page: Int) async throws -> [PiliLiveRoomItem] {
        let data = try await getData(
            "https://api.live.bilibili.com/xlive/web-interface/v1/second/getListByArea",
            query: [
                "platform": "web",
                "sort_type": "online",
                "page": String(max(1, page)),
                "page_size": "24",
            ]
        )
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item in
            guard let roomid = item["roomid"] as? Int else { return nil }
            return PiliLiveRoomItem(
                roomid: roomid,
                uid: item["uid"] as? Int ?? 0,
                title: PiliFormat.stripHTMLTags((item["title"] as? String) ?? "直播中"),
                uname: (item["uname"] as? String) ?? "",
                face: PiliFormat.httpsURL((item["face"] as? String) ?? ""),
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? (item["user_cover"] as? String) ?? ""),
                areaName: (item["area_name"] as? String) ?? "",
                parentAreaName: (item["parent_area_name"] as? String) ?? "",
                online: item["online"] as? Int ?? 0
            )
        }
    }

    func fetchLivePlayURL(roomId: Int, qn: Int = 10000) async throws -> PiliPlayStream {
        let data = try await getData(
            "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo",
            query: [
                "room_id": String(roomId),
                "no_playurl": "0",
                "mask": "1",
                "qn": String(qn),
                "platform": "web",
                "protocol": "0,1",
                "format": "0,1,2",
                "codec": "0,1",
                "dolby": "5",
            ]
        )
        guard let dict = data as? [String: Any],
              let playurlInfo = dict["playurl_info"] as? [String: Any],
              let playurl = playurlInfo["playurl"] as? [String: Any],
              let streams = playurl["stream"] as? [[String: Any]] else {
            throw PiliAPIError.noPlayableStream
        }
        let preferFlv = PiliRuntimeConfigCache.shared.liveStreamFormatRaw == "flv"
        let ordered = streams.sorted { a, _ in
            let proto = (a["protocol_name"] as? String) ?? ""
            return preferFlv ? (proto == "http_stream") : (proto == "http_hls")
        }
        for s in ordered {
            guard let formats = s["format"] as? [[String: Any]] else { continue }
            for fmt in formats {
                guard let codecs = fmt["codec"] as? [[String: Any]] else { continue }
                for codec in codecs {
                    guard let base = codec["base_url"] as? String,
                          let urlInfos = codec["url_info"] as? [[String: Any]],
                          let first = urlInfos.first,
                          let host = first["host"] as? String,
                          let extra = first["extra"] as? String,
                          let url = URL(string: PiliFormat.httpsURL(host + base + extra)) else { continue }
                    return PiliPlayStream(
                        url: url,
                        quality: 10000,
                        qualityLabel: "原画直播",
                        availableQualities: [PiliQualityOption(qn: 10000, label: "原画")],
                        headers: ["Referer": "https://live.bilibili.com/", "User-Agent": Self.browserUserAgent],
                        isLiveHLS: (fmt["format_name"] as? String) == "ts" || (fmt["format_name"] as? String) == "fmp4"
                    )
                }
            }
        }
        throw PiliAPIError.noPlayableStream
    }

    func fetchBangumiRank(seasonType: Int = 1) async throws -> [PiliBangumiItem] {
        let data = try await getData(
            "https://api.bilibili.com/pgc/season/rank/web/list",
            query: ["day": "3", "season_type": String(seasonType)]
        )
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item in
            guard let seasonId = item["season_id"] as? Int else { return nil }
            let newEp = item["new_ep"] as? [String: Any]
            let stat = item["stat"] as? [String: Any]
            let rating = item["rating"] as? [String: Any]
            let firstEp = item["first_ep_info"] as? [String: Any]
            return PiliBangumiItem(
                seasonId: seasonId,
                title: (item["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                badge: (item["badge"] as? String) ?? "",
                newEpDesc: (newEp?["index_show"] as? String) ?? "",
                score: (rating?["score"] as? String) ?? "",
                viewCount: stat?["view"] as? Int ?? 0,
                firstAid: firstEp?["aid"] as? Int ?? 0,
                firstBvid: (firstEp?["bvid"] as? String) ?? "",
                firstCid: firstEp?["cid"] as? Int ?? 0
            )
        }
    }

    // MARK: - Search

    func fetchHotSearch() async throws -> [PiliSearchHotItem] {
        let root = try await rawGetJSON("https://s.search.bilibili.com/main/hotword", includeAuth: false)
        guard let list = root["list"] as? [[String: Any]] else { return [] }
        return list.compactMap { item in
            guard let kw = item["keyword"] as? String else { return nil }
            return PiliSearchHotItem(
                keyword: kw,
                showName: (item["show_name"] as? String) ?? kw,
                iconURL: (item["icon"] as? String).flatMap { $0.isEmpty ? nil : PiliFormat.httpsURL($0) }
            )
        }
    }

    func fetchSearchSuggest(term: String) async -> [String] {
        let trimmed = term.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let root = try? await rawGetJSON(
                  "https://s.search.bilibili.com/main/suggest",
                  query: ["term": trimmed, "main_ver": "v1"],
                  includeAuth: false
              ),
              let result = root["result"] as? [String: Any],
              let tags = result["tag"] as? [[String: Any]] else {
            return []
        }
        return tags.compactMap { $0["value"] as? String }
    }

    func searchVideos(
        keyword: String,
        page: Int,
        order: String = "totalrank",
        duration: Int = 0
    ) async throws -> [PiliVideoItem] {
        var query: [String: String] = [
            "search_type": "video",
            "keyword": keyword,
            "page": String(max(1, page)),
            "page_size": "20",
            "order": order,
        ]
        if duration > 0 { query["duration"] = String(duration) }
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/type",
            query: query,
            wbi: true
        )
        guard let dict = data as? [String: Any], let result = dict["result"] as? [[String: Any]] else {
            return []
        }
        return result.compactMap { item in
            let aid = item["aid"] as? Int ?? 0
            let bvid = (item["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: PiliFormat.stripHTMLTags((item["title"] as? String) ?? ""),
                desc: (item["description"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["pic"] as? String) ?? ""),
                authorName: (item["author"] as? String) ?? "",
                authorMid: item["mid"] as? Int ?? 0,
                authorFace: PiliFormat.httpsURL((item["upic"] as? String) ?? ""),
                durationSeconds: Self.parseDurationString((item["duration"] as? String) ?? ""),
                viewCount: item["play"] as? Int ?? 0,
                danmakuCount: item["video_review"] as? Int ?? 0,
                likeCount: item["like"] as? Int ?? 0,
                favCount: item["favorites"] as? Int ?? 0,
                pubDate: item["pubdate"] as? TimeInterval ?? 0,
                tname: (item["typename"] as? String) ?? ""
            )
        }
    }

    func searchUsers(keyword: String, page: Int) async throws -> [PiliSearchUserItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/type",
            query: ["search_type": "bili_user", "keyword": keyword, "page": String(max(1, page)), "page_size": "20"],
            wbi: true
        )
        guard let dict = data as? [String: Any], let result = dict["result"] as? [[String: Any]] else {
            return []
        }
        return result.compactMap { item in
            guard let mid = item["mid"] as? Int else { return nil }
            return PiliSearchUserItem(
                mid: mid,
                uname: (item["uname"] as? String) ?? "",
                sign: (item["usign"] as? String) ?? "",
                avatar: PiliFormat.httpsURL((item["upic"] as? String) ?? ""),
                fans: item["fans"] as? Int ?? 0,
                videos: item["videos"] as? Int ?? 0,
                isFollowed: (item["is_live"] as? Int ?? 0) == 999 ? true : false
            )
        }
    }

    func searchLiveRooms(keyword: String, page: Int) async throws -> [PiliLiveRoomItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/wbi/search/type",
            query: ["search_type": "live_room", "keyword": keyword, "page": String(max(1, page)), "page_size": "20"],
            wbi: true
        )
        guard let dict = data as? [String: Any], let result = dict["result"] as? [[String: Any]] else {
            return []
        }
        return result.compactMap { item in
            guard let roomid = item["roomid"] as? Int else { return nil }
            return PiliLiveRoomItem(
                roomid: roomid,
                uid: item["uid"] as? Int ?? 0,
                title: PiliFormat.stripHTMLTags((item["title"] as? String) ?? ""),
                uname: (item["uname"] as? String) ?? "",
                face: PiliFormat.httpsURL((item["uface"] as? String) ?? ""),
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                areaName: (item["cate_name"] as? String) ?? "",
                parentAreaName: "",
                online: item["online"] as? Int ?? 0
            )
        }
    }

    // MARK: - Video Detail, Play Stream, Danmaku & Comments

    func fetchVideoDetail(bvid: String, aid: Int = 0) async throws -> PiliVideoDetail {
        var query: [String: String] = [:]
        if !bvid.isEmpty { query["bvid"] = bvid }
        else if aid > 0 { query["aid"] = String(aid) }
        else { throw PiliAPIError.invalidURL }

        let data = try await getData("https://api.bilibili.com/x/web-interface/view/detail", query: query)
        guard let root = data as? [String: Any],
              let view = root["View"] as? [String: Any],
              let video = Self.parseArchiveVideo(view) else {
            throw PiliAPIError.decodeFailed
        }
        let card = root["Card"] as? [String: Any]
        let followerCount = card?["follower"] as? Int ?? 0
        let following = card?["following"] as? Bool ?? false
        let tagsRaw = (root["Tags"] as? [[String: Any]]) ?? []
        let tags = tagsRaw.compactMap { $0["tag_name"] as? String }
        let relatedRaw = (root["Related"] as? [[String: Any]]) ?? []
        let related = relatedRaw.compactMap(Self.parseArchiveVideo)
        let argueMsg = ((view["argue_info"] as? [String: Any])?["argue_msg"] as? String) ?? ""

        var liked = false
        var coined = false
        var favored = false
        if credentials.isLoggedIn && !PiliPlusCredentialStore.shared.incognitoPlay && video.aid > 0 {
            async let likeResp = try? getData("https://api.bilibili.com/x/web-interface/archive/has/like", query: ["aid": String(video.aid)])
            async let coinResp = try? getData("https://api.bilibili.com/x/web-interface/archive/coins", query: ["aid": String(video.aid)])
            async let favResp = try? getData("https://api.bilibili.com/x/v2/fav/video/favoured", query: ["aid": String(video.aid)])
            if let l = await likeResp as? Int { liked = (l == 1) }
            if let c = await coinResp as? [String: Any], let m = c["multiply"] as? Int { coined = (m > 0) }
            if let f = await favResp as? [String: Any], let fav = f["favoured"] as? Bool { favored = fav }
        }

        return PiliVideoDetail(
            video: video,
            followerCount: followerCount,
            tags: tags,
            related: related,
            liked: liked,
            coined: coined,
            favored: favored,
            following: following,
            argueMsg: argueMsg
        )
    }

    func fetchVideoPlayStream(bvid: String, aid: Int, cid: Int, qn: Int = 80) async throws -> PiliPlayStream {
        let incognito = PiliPlusCredentialStore.shared.incognitoPlay
        let noLogin1080 = !credentials.isLoggedIn && PiliRuntimeConfigCache.shared.noLogin1080P
        let effectiveQn = noLogin1080 ? max(qn, 80) : qn
        var query: [String: String] = [
            "cid": String(cid),
            "qn": String(effectiveQn),
            "fnval": "1",
            "fnver": "0",
            "fourk": "1",
        ]
        if noLogin1080 { query["try_look"] = "1" }
        if PiliRuntimeConfigCache.shared.freeFlowSupport { query["platform"] = "pc" }
        if !bvid.isEmpty { query["bvid"] = bvid }
        else { query["aid"] = String(aid) }

        if let data = try? await getData(
            "https://api.bilibili.com/x/player/wbi/playurl",
            query: query,
            wbi: true,
            includeAuth: !incognito
        ),
           let parsed = parsePlayURLResponse(data, requestedQn: effectiveQn) {
            return parsed
        }

        var fallbackQuery = query
        fallbackQuery["platform"] = "html5"
        fallbackQuery["high_quality"] = "1"
        let fallbackData = try await getData(
            "https://api.bilibili.com/x/player/playurl",
            query: fallbackQuery,
            wbi: false,
            includeAuth: !incognito
        )
        guard let parsed = parsePlayURLResponse(fallbackData, requestedQn: qn) else {
            throw PiliAPIError.noPlayableStream
        }
        return parsed
    }

    private func parsePlayURLResponse(_ data: Any, requestedQn: Int) -> PiliPlayStream? {
        guard let dict = data as? [String: Any],
              let durl = dict["durl"] as? [[String: Any]],
              let first = durl.first,
              let urlStr = (first["url"] as? String) ?? (first["backup_url"] as? [String])?.first,
              let url = URL(string: PiliFormat.httpsURL(urlStr)) else {
            return nil
        }
        let currentQn = dict["quality"] as? Int ?? requestedQn
        let acceptQn = (dict["accept_quality"] as? [Int]) ?? [currentQn]
        let acceptDesc = (dict["accept_description"] as? [String]) ?? []
        var options: [PiliQualityOption] = []
        for (idx, q) in acceptQn.enumerated() {
            let label = idx < acceptDesc.count ? acceptDesc[idx] : Self.qualityName(q)
            options.append(PiliQualityOption(qn: q, label: label))
        }
        if options.isEmpty {
            options = [PiliQualityOption(qn: currentQn, label: Self.qualityName(currentQn))]
        }
        let currentLabel = options.first(where: { $0.qn == currentQn })?.label ?? Self.qualityName(currentQn)
        return PiliPlayStream(
            url: url,
            quality: currentQn,
            qualityLabel: currentLabel,
            availableQualities: options,
            headers: [
                "Referer": Self.referer,
                "User-Agent": Self.browserUserAgent,
            ],
            isLiveHLS: false
        )
    }

    private static func qualityName(_ qn: Int) -> String {
        switch qn {
        case 120: "4K 超清"
        case 116: "1080P60"
        case 112: "1080P+"
        case 80: "1080P"
        case 64: "720P"
        case 32: "480P"
        case 16: "360P"
        default: "\(qn)P"
        }
    }

    func fetchDanmaku(cid: Int) async -> [PiliDanmakuItem] {
        guard cid > 0, let url = URL(string: "https://api.bilibili.com/x/v1/dm/list.so?oid=\(cid)") else {
            return []
        }
        var req = URLRequest(url: url)
        req.setValue(Self.browserUserAgent, forHTTPHeaderField: "User-Agent")
        req.setValue(Self.referer, forHTTPHeaderField: "Referer")
        guard let (rawData, _) = try? await session.data(for: req), !rawData.isEmpty else {
            return []
        }
        let xmlData: Data
        if rawData.starts(with: Data("<?xml".utf8)) || rawData.starts(with: Data("<i".utf8)) {
            xmlData = rawData
        } else if let decompressed = Self.decompressRawDeflate(rawData) {
            xmlData = decompressed
        } else {
            return []
        }
        return PiliDanmakuXMLParser.parse(xmlData)
    }

    private static func decompressRawDeflate(_ data: Data) -> Data? {
        data.withUnsafeBytes { rawBuf -> Data? in
            guard let srcPtr = rawBuf.bindMemory(to: UInt8.self).baseAddress else { return nil }
            let maxCapacity = 16 * 1024 * 1024
            var cap = max(65_536, data.count * 6)
            while cap <= maxCapacity {
                var out = Data(count: cap)
                let decoded = out.withUnsafeMutableBytes { dstBuf -> Int in
                    guard let dstPtr = dstBuf.bindMemory(to: UInt8.self).baseAddress else { return 0 }
                    return compression_decode_buffer(dstPtr, cap, srcPtr, data.count, nil, COMPRESSION_ZLIB)
                }
                if decoded > 0 && decoded < cap {
                    out.count = decoded
                    return out
                }
                if decoded == 0 || cap == maxCapacity { break }
                cap = min(maxCapacity, cap * 2)
            }
            return nil
        }
    }

    func sendDanmaku(cid: Int, bvid: String, msg: String, progressMs: Int) async throws {
        let trimmed = msg.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/dm/post",
            form: [
                "type": "1",
                "oid": String(cid),
                "bvid": bvid,
                "msg": trimmed,
                "mode": "1",
                "fontsize": "25",
                "color": "16777215",
                "pool": "0",
                "progress": String(max(0, progressMs)),
                "rnd": String(Int(Date().timeIntervalSince1970 * 1_000_000)),
            ]
        )
    }

    func fetchSubReplies(oid: Int64, root: Int64, page: Int = 1) async throws -> [PiliReplyItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/v2/reply/reply",
            query: ["type": "1", "oid": String(oid), "root": String(root), "pn": String(max(1, page)), "ps": "20"]
        )
        guard let dict = data as? [String: Any], let replies = dict["replies"] as? [[String: Any]] else {
            return []
        }
        return replies.compactMap(Self.parseReply)
    }

    func likeReply(oid: Int64, rpid: Int64, like: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/v2/reply/action",
            form: ["type": "1", "oid": String(oid), "rpid": String(rpid), "action": like ? "1" : "0"]
        )
    }

    func postReply(oid: Int64, type: Int = 1, message: String, root: Int64? = nil, parent: Int64? = nil) async throws {
        var form: [String: String] = ["type": String(type), "oid": String(oid), "message": message]
        if let root { form["root"] = String(root) }
        if let parent { form["parent"] = String(parent) }
        _ = try await postForm("https://api.bilibili.com/x/v2/reply/add", form: form)
    }

    // MARK: - Video Actions & User Library

    func likeVideo(aid: Int, like: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/web-interface/archive/like",
            form: ["aid": String(aid), "like": like ? "1" : "2"]
        )
    }

    func coinVideo(aid: Int, count: Int = 1, alsoLike: Bool = false) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/web-interface/coin/add",
            form: [
                "aid": String(aid),
                "multiply": String(min(2, max(1, count))),
                "select_like": alsoLike ? "1" : "0",
            ]
        )
    }

    func tripleVideo(aid: Int) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/web-interface/archive/like/triple",
            form: ["aid": String(aid)]
        )
    }

    func modifyRelation(mid: Int, follow: Bool) async throws {
        _ = try await postForm(
            "https://api.bilibili.com/x/relation/modify",
            form: ["fid": String(mid), "act": follow ? "1" : "2", "re_src": "11"]
        )
    }

    func fetchFavFolders(mid: Int, ridAid: Int? = nil) async throws -> [PiliFavFolder] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        var query: [String: String] = ["up_mid": String(mid), "type": "2"]
        if let ridAid { query["rid"] = String(ridAid) }
        let data = try await getData("https://api.bilibili.com/x/v3/fav/folder/created/list-all", query: query)
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item in
            guard let id = item["id"] as? Int64 ?? (item["id"] as? Int).map(Int64.init) else { return nil }
            return PiliFavFolder(
                mediaId: id,
                title: (item["title"] as? String) ?? "默认收藏夹",
                mediaCount: item["media_count"] as? Int ?? 0,
                hasVideo: (item["fav_state"] as? Int ?? 0) == 1
            )
        }
    }

    func dealFavorite(aid: Int, addFolderIDs: [Int64], removeFolderIDs: [Int64]) async throws {
        var form: [String: String] = ["rid": String(aid), "type": "2"]
        if !addFolderIDs.isEmpty {
            form["add_media_ids"] = addFolderIDs.map(String.init).joined(separator: ",")
        }
        if !removeFolderIDs.isEmpty {
            form["del_media_ids"] = removeFolderIDs.map(String.init).joined(separator: ",")
        }
        _ = try await postForm("https://api.bilibili.com/x/v3/fav/resource/deal", form: form)
    }

    func fetchFavFolderVideos(mediaId: Int64, page: Int = 1) async throws -> [PiliVideoItem] {
        let data = try await getData(
            "https://api.bilibili.com/x/v3/fav/resource/list",
            query: ["media_id": String(mediaId), "pn": String(max(1, page)), "ps": "20", "platform": "web"]
        )
        guard let dict = data as? [String: Any], let medias = dict["medias"] as? [[String: Any]] else {
            return []
        }
        return medias.compactMap { item in
            let aid = item["id"] as? Int ?? 0
            let bvid = (item["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            let upper = item["upper"] as? [String: Any]
            let cnt = item["cnt_info"] as? [String: Any]
            return PiliVideoItem(
                aid: aid,
                bvid: bvid,
                title: (item["title"] as? String) ?? "",
                desc: (item["intro"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                authorName: (upper?["name"] as? String) ?? "",
                authorMid: upper?["mid"] as? Int ?? 0,
                authorFace: PiliFormat.httpsURL((upper?["face"] as? String) ?? ""),
                durationSeconds: item["duration"] as? Int ?? 0,
                viewCount: cnt?["play"] as? Int ?? 0,
                danmakuCount: cnt?["danmaku"] as? Int ?? 0
            )
        }
    }

    func addToWatchLater(aid: Int) async throws {
        _ = try await postForm("https://api.bilibili.com/x/v2/history/toview/add", form: ["aid": String(aid)])
    }

    func fetchHistory() async throws -> [PiliHistoryItem] {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        let data = try await getData(
            "https://api.bilibili.com/x/web-interface/history/cursor",
            query: ["ps": "30", "type": "archive"]
        )
        guard let dict = data as? [String: Any], let list = dict["list"] as? [[String: Any]] else {
            return []
        }
        return list.compactMap { item in
            let hist = item["history"] as? [String: Any]
            let aid = hist?["oid"] as? Int ?? 0
            let bvid = (hist?["bvid"] as? String) ?? ""
            guard aid > 0 || !bvid.isEmpty else { return nil }
            let video = PiliVideoItem(
                aid: aid,
                bvid: bvid,
                cid: hist?["cid"] as? Int ?? 0,
                title: (item["title"] as? String) ?? "",
                coverURL: PiliFormat.httpsURL((item["cover"] as? String) ?? ""),
                authorName: (item["author_name"] as? String) ?? "",
                authorMid: item["author_mid"] as? Int ?? 0,
                authorFace: PiliFormat.httpsURL((item["author_face"] as? String) ?? ""),
                durationSeconds: item["duration"] as? Int ?? 0
            )
            return PiliHistoryItem(
                video: video,
                progressSeconds: item["progress"] as? Int ?? 0,
                viewAt: item["view_at"] as? TimeInterval ?? 0,
                deviceType: hist?["dt"] as? Int ?? 2
            )
        }
    }

    func reportHistory(aid: Int, cid: Int, progressSeconds: Int) async {
        guard credentials.isLoggedIn, !PiliPlusCredentialStore.shared.incognitoPlay, aid > 0, cid > 0 else { return }
        _ = try? await postForm(
            "https://api.bilibili.com/x/v2/history/report",
            form: ["aid": String(aid), "cid": String(cid), "progress": String(max(0, progressSeconds)), "platform": "web"]
        )
    }

    // MARK: - Dynamics & Space

    func fetchDynamics(type: PiliDynamicCategory, offset: String = "") async throws -> (items: [PiliDynamicItem], nextOffset: String) {
        guard credentials.isLoggedIn else { throw PiliAPIError.loginRequired }
        var query: [String: String] = ["type": type.rawValue, "timezone_offset": "-480", "features": "itemOpusStyle"]
        if !offset.isEmpty { query["offset"] = offset }
        let data = try await getData("https://api.bilibili.com/x/polymer/web-dynamic/v1/feed/all", query: query)
        guard let dict = data as? [String: Any], let rawItems = dict["items"] as? [[String: Any]] else {
            return ([], "")
        }
        let nextOffset = (dict["offset"] as? String) ?? ""
        let parsed = rawItems.compactMap { parseDynamicObject($0) }
        return (parsed, nextOffset)
    }

    func fetchUserProfile(mid: Int) async throws -> PiliUserProfile {
        async let infoData = getData("https://api.bilibili.com/x/space/wbi/acc/info", query: ["mid": String(mid)], wbi: true)
        async let statData = try? getData("https://api.bilibili.com/x/relation/stat", query: ["vmid": String(mid)])
        let info = (try await infoData as? [String: Any]) ?? [:]
        let stat = (await statData as? [String: Any]) ?? [:]
        let vip = info["vip"] as? [String: Any]
        let vipLabel = (vip?["label"] as? [String: Any])?["text"] as? String ?? ""
        return PiliUserProfile(
            mid: mid,
            name: (info["name"] as? String) ?? "UP主",
            face: PiliFormat.httpsURL((info["face"] as? String) ?? ""),
            sign: (info["sign"] as? String) ?? "",
            level: info["level"] as? Int ?? 0,
            vipLabel: vipLabel,
            followerCount: stat["follower"] as? Int ?? 0,
            followingCount: stat["following"] as? Int ?? 0,
            isFollowing: info["is_followed"] as? Bool ?? false
        )
    }

    // MARK: - Parsers

    static func parseRecommendVideo(_ item: [String: Any]) -> PiliVideoItem? {
        let bvid = (item["bvid"] as? String) ?? ""
        let aid = item["id"] as? Int ?? item["aid"] as? Int ?? 0
        guard !bvid.isEmpty || aid > 0 else { return nil }
        let owner = item["owner"] as? [String: Any]
        let stat = item["stat"] as? [String: Any]
        let reason = (item["rcmd_reason"] as? [String: Any])?["content"] as? String ?? ""
        return PiliVideoItem(
            aid: aid,
            bvid: bvid,
            cid: item["cid"] as? Int ?? 0,
            title: (item["title"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((item["pic"] as? String) ?? ""),
            authorName: (owner?["name"] as? String) ?? "",
            authorMid: owner?["mid"] as? Int ?? 0,
            authorFace: PiliFormat.httpsURL((owner?["face"] as? String) ?? ""),
            durationSeconds: item["duration"] as? Int ?? 0,
            viewCount: stat?["view"] as? Int ?? 0,
            danmakuCount: stat?["danmaku"] as? Int ?? 0,
            likeCount: stat?["like"] as? Int ?? 0,
            pubDate: item["pubdate"] as? TimeInterval ?? 0,
            rcmdReason: reason
        )
    }

    static func parseArchiveVideo(_ item: [String: Any]) -> PiliVideoItem? {
        let bvid = (item["bvid"] as? String) ?? ""
        let aid = item["aid"] as? Int ?? 0
        guard !bvid.isEmpty || aid > 0 else { return nil }
        let owner = item["owner"] as? [String: Any]
        let stat = item["stat"] as? [String: Any]
        let pagesRaw = (item["pages"] as? [[String: Any]]) ?? []
        let pages = pagesRaw.compactMap { row -> PiliVideoPage? in
            guard let cid = row["cid"] as? Int else { return nil }
            return PiliVideoPage(
                cid: cid,
                page: row["page"] as? Int ?? 1,
                part: (row["part"] as? String) ?? "",
                duration: row["duration"] as? Int ?? 0
            )
        }
        return PiliVideoItem(
            aid: aid,
            bvid: bvid,
            cid: item["cid"] as? Int ?? pages.first?.cid ?? 0,
            title: (item["title"] as? String) ?? "",
            desc: (item["desc"] as? String) ?? "",
            coverURL: PiliFormat.httpsURL((item["pic"] as? String) ?? ""),
            authorName: (owner?["name"] as? String) ?? "",
            authorMid: owner?["mid"] as? Int ?? 0,
            authorFace: PiliFormat.httpsURL((owner?["face"] as? String) ?? ""),
            durationSeconds: item["duration"] as? Int ?? 0,
            viewCount: stat?["view"] as? Int ?? 0,
            danmakuCount: stat?["danmaku"] as? Int ?? 0,
            likeCount: stat?["like"] as? Int ?? 0,
            coinCount: stat?["coin"] as? Int ?? 0,
            favCount: stat?["favorite"] as? Int ?? 0,
            shareCount: stat?["share"] as? Int ?? 0,
            pubDate: item["pubdate"] as? TimeInterval ?? 0,
            tname: (item["tname"] as? String) ?? "",
            pages: pages
        )
    }

    static func parseReply(_ item: [String: Any]) -> PiliReplyItem? {
        guard let rpid = item["rpid"] as? Int64 ?? (item["rpid"] as? Int).map(Int64.init),
              let oid = item["oid"] as? Int64 ?? (item["oid"] as? Int).map(Int64.init) else {
            return nil
        }
        let member = item["member"] as? [String: Any]
        let content = item["content"] as? [String: Any]
        let replyControl = item["reply_control"] as? [String: Any]
        let subs = (item["replies"] as? [[String: Any]] ?? []).compactMap(parseReply)
        let rawPics = content?["pictures"] as? [[String: Any]] ?? []
        let pics = rawPics.compactMap { p -> PiliReplyPicture? in
            let src = PiliFormat.httpsURL((p["img_src"] as? String) ?? "")
            guard !src.isEmpty else { return nil }
            return PiliReplyPicture(
                imgSrc: src,
                imgWidth: p["img_width"] as? Int ?? 0,
                imgHeight: p["img_height"] as? Int ?? 0
            )
        }
        let jumpURL = content?["jump_url"] as? [String: Any] ?? [:]
        let isGoods = jumpURL.keys.contains { $0.contains("mall.bilibili") || $0.contains("taobao") || $0.contains("jd.com") }
        let upLiked = (item["up_action"] as? [String: Any])?["like"] as? Bool ?? false
        let memberLevel = ((member?["level_info"] as? [String: Any])?["current_level"] as? Int) ?? 0
        let fansDetail = member?["fans_detail"] as? [String: Any]
        let medalName = (fansDetail?["medal_name"] as? String) ?? ""
        let medalLevel = (fansDetail?["level"] as? Int) ?? 0
        var emoteMap: [String: String] = [:]
        if let rawEmotes = content?["emote"] as? [String: [String: Any]] {
            for (k, v) in rawEmotes {
                if let url = v["url"] as? String, !url.isEmpty {
                    emoteMap[k] = PiliFormat.httpsURL(url)
                }
            }
        }
        return PiliReplyItem(
            rpid: rpid,
            oid: oid,
            uname: (member?["uname"] as? String) ?? "用户",
            mid: Int((member?["mid"] as? String) ?? "") ?? (member?["mid"] as? Int ?? 0),
            avatar: PiliFormat.httpsURL((member?["avatar"] as? String) ?? ""),
            message: (content?["message"] as? String) ?? "",
            likeCount: item["like"] as? Int ?? 0,
            liked: (item["action"] as? Int ?? 0) == 1,
            ctime: item["ctime"] as? TimeInterval ?? 0,
            location: (replyControl?["location"] as? String) ?? "",
            subReplyCount: item["rcount"] as? Int ?? subs.count,
            subReplies: subs,
            pictures: pics,
            isGoods: isGoods,
            upLiked: upLiked,
            memberLevel: memberLevel,
            medalName: medalName,
            medalLevel: medalLevel,
            emoteMap: emoteMap
        )
    }

    static func parseDurationString(_ raw: String) -> Int {
        let parts = raw.split(separator: ":").compactMap { Int($0) }
        switch parts.count {
        case 2: return parts[0] * 60 + parts[1]
        case 3: return parts[0] * 3600 + parts[1] * 60 + parts[2]
        default: return 0
        }
    }

    static func parsePlayText(_ raw: String) -> Int {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasSuffix("万"), let val = Double(trimmed.dropLast()) {
            return Int(val * 10_000)
        }
        if trimmed.hasSuffix("亿"), let val = Double(trimmed.dropLast()) {
            return Int(val * 100_000_000)
        }
        return Int(trimmed) ?? 0
    }
}

// MARK: - Danmaku XML Parser

private final class PiliDanmakuXMLParser: NSObject, XMLParserDelegate {
    private var items: [PiliDanmakuItem] = []
    private var currentAttrs: [String] = []
    private var currentText: String = ""
    private var collecting = false

    static func parse(_ data: Data) -> [PiliDanmakuItem] {
        let delegate = PiliDanmakuXMLParser()
        let parser = XMLParser(data: data)
        parser.delegate = delegate
        parser.parse()
        return delegate.items.sorted { $0.timeSeconds < $1.timeSeconds }
    }

    func parser(
        _ parser: XMLParser,
        didStartElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?,
        attributes attributeDict: [String: String]
    ) {
        if elementName == "d", let p = attributeDict["p"] {
            currentAttrs = p.split(separator: ",").map(String.init)
            currentText = ""
            collecting = true
        }
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        if collecting {
            currentText.append(string)
        }
    }

    func parser(
        _ parser: XMLParser,
        didEndElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?
    ) {
        if elementName == "d", collecting {
            collecting = false
            let trimmed = currentText.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty, currentAttrs.count >= 4,
                  let time = Double(currentAttrs[0]) else { return }
            let rawMode = Int(currentAttrs[1]) ?? 1
            let mode = PiliDanmakuItem.Mode(rawValue: rawMode) ?? .scroll
            let fontSize = CGFloat(Double(currentAttrs[2]) ?? 25)
            let rgb = UInt32(currentAttrs[3]) ?? 0xFFFFFF
            let pool = currentAttrs.count > 5 ? (Int(currentAttrs[5]) ?? 0) : 0
            let userHash = currentAttrs.count > 6 ? currentAttrs[6] : ""
            let dmidStr = currentAttrs.count > 7 ? currentAttrs[7] : "\(items.count)"
            let rawDmid = Int64(dmidStr) ?? 0
            items.append(PiliDanmakuItem(
                id: "\(dmidStr)_\(items.count)",
                timeSeconds: time,
                mode: mode,
                fontSize: max(14, min(28, fontSize * 0.72)),
                colorRGB: rgb,
                text: trimmed,
                rawDmid: rawDmid,
                userHash: userHash,
                pool: pool
            ))
        }
    }
}
