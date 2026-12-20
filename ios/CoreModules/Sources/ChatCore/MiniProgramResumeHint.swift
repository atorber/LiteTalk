#if canImport(SwiftUI) && canImport(WebKit)
import CryptoKit
import Foundation

/// Not a launch request or a resumable session. A previous process can only
/// suggest one item that the *current* account already lists in Recents.
/// The user must select it; the normal launcher obtains a fresh session.
public struct MiniProgramResumeHint: Equatable, Sendable {
    private struct Record: Codable, Equatable, Sendable {
        let process: UUID
        let owner: UUID
        let saved: Date
        let match: Data
    }

    private static let process = UUID()
    private let file: URL
    private let record: Record

    private static func url(_ account: String) -> URL {
        MiniProgramKVStore.accountRootDirectory(accountUsername: account)
            .appendingPathComponent(".unfinished-mini-program")
    }

    private static func digest(_ account: String, _ app: String, _ version: UInt32) -> Data {
        Data(SHA256.hash(data: Data("\(account.utf8.count):\(account):\(app):\(version)".utf8)))
    }

    private static func read(_ file: URL) -> Record? {
        guard let info = try? file.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey]),
              info.isRegularFile == true, info.isSymbolicLink != true, let count = info.fileSize, count <= 1024,
              let data = try? Data(contentsOf: file) else { return nil }
        return try? JSONDecoder().decode(Record.self, from: data)
    }

    @MainActor
    static func remember(_ session: MiniProgramSessionHandle, now: Date = .now,
                         processID: UUID = process) -> Self? {
        let launch = session.launchInfo, version = session.metadata.appVersion
        guard let account = launch.accountUsername, !account.isEmpty,
              !session.sessionId.isEmpty, session.sessionId != "offline_demo",
              !launch.isBuiltInDemo, launch.localWxapkgBase64 == nil, launch.versionType == 0,
              launch.scene == MiniProgramScene.discoveryRecent.rawValue,
              launch.appId == session.metadata.appId, version > 0,
              launch.appId.range(of: #"^wx[0-9a-fA-F]{16}$"#, options: .regularExpression) != nil,
              launch.pagePath?.isEmpty != false, launch.query.isEmpty, launch.referrerInfo == nil,
              launch.shareTicket?.isEmpty != false, launch.chatPeerId == nil, launch.webUrl == nil
        else { return nil }
        let file = url(account)
        let record = Record(process: processID, owner: UUID(), saved: now, match: digest(account, launch.appId, version))
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(record).write(to: file, options: .atomic)
            return Self(file: file, record: record)
        } catch { return nil }
    }

    @MainActor
    public static func pending(account: String, now: Date = .now) -> Self? {
        guard !account.isEmpty else { return nil }
        let file = url(account)
        guard let record = read(file), record.process != process else { return nil }
        let hint = Self(file: file, record: record)
        guard (0..<86_400).contains(now.timeIntervalSince(record.saved)) else {
            hint.dismiss()
            return nil
        }
        return hint
    }

    public func matches(_ item: MiniProgramUsageItem, account: String) -> Bool {
        !account.isEmpty && item.versionType == 0 && item.appVersion > 0
            && record.match == Self.digest(account, item.appId, item.appVersion)
    }

    @MainActor
    public func dismiss() {
        guard let current = Self.read(file), current.owner == record.owner else { return }
        try? FileManager.default.removeItem(at: file)
    }
}
#endif
