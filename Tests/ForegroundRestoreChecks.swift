import Foundation

private final class RestoreFixtureDisk: InboxPersistence {
    var data: Data?
    var fail = false
    func load() throws -> Data? { data }
    func save(_ data: Data) throws {
        if fail { throw CocoaError(.fileWriteUnknown) }
        self.data = data
    }
}

@main @MainActor
private enum ForegroundRestoreChecks {
    static func main() {
        var renewal = SessionRenewalEvidence()
        precondition(renewal.claim("newSync"))
        renewal.accepted("heartbeat")
        precondition(!renewal.claim("newSync"))
        precondition(renewal.claim("heartbeat"))
        renewal.accepted("newSync")
        precondition(renewal.claim("newSync") && !renewal.claim("heartbeat"))
        var live = SessionRenewalEvidence()
        precondition(live.claim("sync"))
        precondition(live.resolve("accepted", source: "sync") == .reconnect)
        precondition(!live.claim("sync"))
        live.accepted("sync")
        for result in ["not_submitted", "stale"] {
            precondition(live.claim("sync"))
            precondition(live.resolve(result, source: "sync") == .stop)
        }
        for result in ["failed", "rejected", "unchanged"] {
            precondition(live.resolve(result, source: "sync") == .requireLogin)
        }
        var gate = ForegroundReturnRestore()
        precondition(!gate.claim(permitted: true, blockedByLocalWork: false), "never restore before foreground")
        gate.foreground()
        precondition(!gate.claim(permitted: false, blockedByLocalWork: true), "a closing owner does not consume the attempt")
        precondition(gate.claim(permitted: true, blockedByLocalWork: false), "cold foreground can restore")
        precondition(!gate.claim(permitted: true, blockedByLocalWork: false), "no second restore cycle")
        gate.clear()
        gate.foreground()
        precondition(!gate.claim(permitted: false, blockedByLocalWork: false), "logout fence or ineligible workspace")
        precondition(!gate.claim(permitted: true, blockedByLocalWork: false))
        gate.foreground()
        gate.clear() // Returning to the background cancels any queued attempt.
        precondition(!gate.claim(permitted: true, blockedByLocalWork: false))
        gate.foreground()
        gate.clear() // Explicit close, logout, forgetting or another workspace.
        precondition(!gate.claim(permitted: true, blockedByLocalWork: false))

        for unchanged in ["transport_unavailable", "rejected", "account_mismatch", "vault_unavailable", "cancelled", "expired", "approval_required"] {
            precondition(DirectRestorePolicy.recovery(for: unchanged, phoneDirect: true) == .keep)
        }
        precondition(DirectRestorePolicy.recovery(for: "saved_device_approval_required", phoneDirect: true) == .confirmOnAnotherDevice)
        precondition(DirectRestorePolicy.recovery(for: "approval_required", phoneDirect: false) == .scan)
        let confirmation = "saved_device_approval_required"
        typealias Policy = DirectRestorePolicy
        precondition(Policy.loginContinuation(error: confirmation, phoneDirect: true, userInitiated: true) == .confirmOnAnotherDevice)
        for error in ["vault_missing", "saved_device_trust_rejected"] {
            precondition(Policy.loginContinuation(error: error, phoneDirect: true, userInitiated: true) == .scan)
        }
        for error in [confirmation, "vault_missing", "saved_device_trust_rejected"] {
            precondition(Policy.loginContinuation(error: error, phoneDirect: true, userInitiated: false) == .keep)
            precondition(Policy.loginContinuation(error: error, phoneDirect: false, userInitiated: true) == .keep)
        }
        for error in ["transport_unavailable", "rejected", "account_mismatch", "vault_unavailable",
                      "vault_invalid", "cancelled", "expired", "approval_required"] {
            precondition(Policy.loginContinuation(error: error, phoneDirect: true, userInitiated: true) == .keep)
        }
        precondition(Policy.reuseQRContext(saved: true, discovering: false, blockedByLogout: false))
        precondition(!Policy.reuseQRContext(saved: true, discovering: true, blockedByLogout: false))
        precondition(!Policy.reuseQRContext(saved: true, discovering: false, blockedByLogout: true))
        precondition(!Policy.reuseQRContext(saved: false, discovering: false, blockedByLogout: false))
        precondition(DirectRestorePolicy.offersManualDeviceApproval(phoneDirect: true, discovering: false,
            hasSavedDevice: true, blockedByLogout: false))
        precondition(!DirectRestorePolicy.offersManualDeviceApproval(phoneDirect: true, discovering: false,
            hasSavedDevice: true, blockedByLogout: true))
        precondition(!DirectRestorePolicy.offersManualDeviceApproval(phoneDirect: true, discovering: true,
            hasSavedDevice: true, blockedByLogout: false))
        precondition(!DirectRestorePolicy.offersManualDeviceApproval(phoneDirect: true, discovering: false,
            hasSavedDevice: false, blockedByLogout: false))
        for invalid in ["saved_device_trust_rejected", "vault_missing", "vault_invalid"] {
            precondition(DirectRestorePolicy.recovery(for: invalid, phoneDirect: true) == .scan)
        }

        let disk = RestoreFixtureDisk()
        let account = "restore_fixture"
        let store = DemoStore(liveAccount: account, disk: disk)
        let current = String(repeating: "a", count: 64), replacement = String(repeating: "b", count: 64)
        precondition(!store.allowsForegroundRestore(for: current))
        precondition(!store.setForegroundRestore(true, for: "invalid"))
        disk.fail = true
        precondition(!store.setForegroundRestore(true, for: current) && !store.allowsForegroundRestore(for: current))
        disk.fail = false
        precondition(store.setForegroundRestore(true, for: current))
        let reopened = DemoStore(liveAccount: account, disk: disk)
        precondition(reopened.allowsForegroundRestore(for: current) && !reopened.allowsForegroundRestore(for: replacement))
        precondition(!reopened.setForegroundRestore(false, for: replacement))
        let foreign = DemoStore(liveAccount: "different_fixture", disk: disk)
        precondition(!foreign.allowsForegroundRestore(for: current))
        precondition(reopened.setForegroundRestore(false, for: current) && !reopened.allowsForegroundRestore(for: current))
        print("Foreground restore checks passed: authorization, recovery and cancellation fences.")
    }
}
