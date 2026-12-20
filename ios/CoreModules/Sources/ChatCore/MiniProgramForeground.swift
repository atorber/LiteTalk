import Foundation
import Observation

public enum MiniProgramForegroundStatus: Equatable, Sendable {
    case ready, waiting, retryable, ended
}

public enum MiniProgramRebindResult: Sendable {
    case attached, interrupted, rejected
}

/// One registry per workspace. A surviving UI (including a covered parent)
/// owns only its own session ID. A different link cannot inherit it by name.
@MainActor
@Observable
public final class MiniProgramSessionBindings<Owner: AnyObject, Package: AnyObject> {
    private struct Entry {
        let account: String
        weak var owner: Owner?
        var package: Package?
        weak var restoring: Owner?
        var retryable = false
    }

    private var entries: [String: Entry] = [:]
    private weak var foregroundOwner: Owner?
    public private(set) var foregroundRevision = UUID()

    public init() {}

    public func register(_ id: String, account: String, owner: Owner) -> Bool {
        guard !id.isEmpty, !account.isEmpty, entries[id] == nil, owner === foregroundOwner else { return false }
        entries[id] = Entry(account: account, owner: owner)
        return true
    }

    public func foreground(_ owner: Owner?) {
        foregroundRevision = UUID()
        foregroundOwner = owner
    }

    public func status(_ id: String, account: String, owner: Owner?, active: Bool) -> MiniProgramForegroundStatus {
        guard let entry = entries[id], entry.account == account else { return .ended }
        guard let foregroundOwner, active, let owner, owner === foregroundOwner else { return .waiting }
        if entry.package != nil { return entry.retryable ? .retryable : .waiting }
        return entry.owner === owner ? .ready : .ended
    }

    public func remove(_ id: String) -> Owner? {
        entries.removeValue(forKey: id)?.owner
    }

    public func invalidate() {
        foregroundRevision = UUID()
        entries.removeAll()
    }

    /// Called after revocation and queue drain, before a reconnect can start.
    public func suspend(_ owner: Owner, take: (String) async -> Package?) async {
        for (id, original) in entries where original.owner === owner || original.restoring === owner {
            // Native attachment can have committed on the session queue while
            // finish() is still pending on the main actor. After drain it is
            // safe to take that package from the retiring owner as well.
            let package = await take(id)
            guard let current = entries[id], current.account == original.account else { continue }
            if current.owner === owner {
                entries[id] = package.map { Entry(account: original.account, owner: nil, package: $0) }
            } else if let package, current.restoring === owner, current.package === original.package {
                entries[id] = Entry(account: original.account, owner: nil, package: package)
            }
            // If no move committed, the original ticket remains one-use.
            // Its outstanding completion still decides interrupted/rejected.
        }
    }

    public var suspended: [String: Package] {
        entries.compactMapValues(\.package)
    }

    public func beginRestore(_ id: String, package: Package, owner: Owner) -> Bool {
        guard foregroundOwner === owner, var entry = entries[id],
              entry.package === package, entry.restoring == nil else { return false }
        entry.restoring = owner
        entry.retryable = false
        entries[id] = entry
        return true
    }

    /// A completion from a previous foreground must not reinsert a closed ID
    /// or displace a later package. Actual reads still need a fresh permit.
    @discardableResult
    public func finish(_ id: String, package: Package, owner: Owner, result: MiniProgramRebindResult) -> Bool {
        guard var original = entries[id], original.package === package, original.restoring === owner else { return false }
        switch result {
        case .attached: entries[id] = Entry(account: original.account, owner: owner)
        case .rejected: entries.removeValue(forKey: id)
        case .interrupted:
            original.retryable = true
            original.restoring = nil
            entries[id] = original
        }
        return true
    }
}
