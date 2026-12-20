import Foundation

/// A delivery is a host input, not an API the Mini Program can invoke. There
/// is no polling of a URL supplied by JS, and no fallback to business KV.
public struct MiniProgramBackgroundFetch: Sendable {
    public enum Kind: String, Sendable { case pre, periodic }
    let sessionId: String
    let appId: String
    let account: String
    let token: String?
    let kind: Kind
    let data: String
    let timeStamp: Int64
    let path: String
    let query: String
    let scene: Int

    public init(
        sessionId: String, appId: String, account: String, token: String?, kind: Kind, fetchedData: String,
        timeStamp: Int64, path: String = "", query: String = "", scene: Int = 0
    ) {
        self.sessionId = sessionId
        self.appId = appId
        self.account = account
        self.token = token
        self.kind = kind
        self.data = fetchedData
        self.timeStamp = timeStamp
        self.path = path
        self.query = query
        self.scene = scene
    }

    var payload: [String: Any] {
        [
            "fetchType": kind.rawValue, "fetchedData": data, "timeStamp": timeStamp, "path": path, "query": query,
            "scene": scene,
        ]
    }

    static var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    static func isCurrent(_ time: Int64, kind: Kind, now: Int64) -> Bool {
        let validity: Int64 = kind == .pre ? 5 * 60_000 : 24 * 60 * 60_000
        return time > 0 && time <= now + 30_000 && time >= now - validity
    }

    func valid(for session: MiniProgramSessionHandle, registration: String?, now: Int64) -> Bool {
        let launch = session.launchInfo
        guard !sessionId.isEmpty, sessionId == session.sessionId, appId == launch.appId,
            !appId.isEmpty, appId == session.metadata.appId, !account.isEmpty, account == launch.accountUsername,
            !launch.isBuiltInDemo, launch.localWxapkgBase64 == nil,
            token == registration, kind != .periodic || registration != nil,
            Self.isCurrent(timeStamp, kind: kind, now: now), data.utf8.count <= 256 * 1024,
            path.utf8.count <= 1024, query.utf8.count <= 8192, (0...100_000).contains(scene),
            !path.contains(":"), !path.contains("\\"), !path.hasPrefix("//"), !path.contains("\0"),
            !path.split(separator: "/").contains("..")
        else { return false }
        return true
    }
}
