import Foundation

@main
private enum NativePairingWindowChecks {
    @MainActor
    static func main() throws {
        // No network or credential store: exercise duplicate admission, restart
        // and foreign receipt rejection using only the durable metadata bytes.
        var row: Data?
        func journal() -> NativeLoginJournal {
            NativeLoginJournal(slot: "synthetic", read: { row }, write: { row = $0 })
        }
        let firstID = UUID()
        var original: NativeLoginJournal? = journal()
        try original!.begin(firstID, stage: .restore)
        try original!.advance(.device)
        let other = journal()
        do {
            try other.begin(UUID(), stage: .qr)
            preconditionFailure("overlapping login")
        } catch NativeLoginJournal.Issue.busy {}
        original = nil
        let interruptedRecord = try other.recover()
        precondition(interruptedRecord?.operation == firstID && interruptedRecord?.outcome == .interrupted)
        do {
            try other.begin(firstID, stage: .restore)
            preconditionFailure("replayed login")
        } catch NativeLoginJournal.Issue.stale {}
        let next = UUID()
        try other.begin(next, stage: .qr)
        try other.advance(.waiting)
        try other.advance(.verifying)
        try other.finish(.connected)
        let final = try journal().recover()
        precondition(final?.operation == next && final?.outcome == .connected)
        let fields = try JSONSerialization.jsonObject(with: row!) as! [String: Any]
        precondition(Set(fields.keys) == ["operation", "stage", "outcome"])
        let finished = row
        try other.begin(UUID(), stage: .restore)
        row = finished
        do {
            try other.finish(.failed)
            preconditionFailure("stale result replaced a later operation")
        } catch NativeLoginJournal.Issue.stale {}
        precondition(row == finished)
        let unwritable = NativeLoginJournal(slot: "locked", read: { nil },
                                            write: { _ in throw CocoaError(.fileWriteUnknown) })
        do {
            try unwritable.begin(UUID(), stage: .device)
            preconditionFailure("unpersisted intent was admitted")
        } catch is CocoaError {}

        let start = ContinuousClock.now
        func at(_ seconds: Int) -> ContinuousClock.Instant { start + .seconds(seconds) }
        typealias Options = NativeLoginOptions
        var options = Options()
        precondition(options.strategy == .automatic && options.permitsQR && options.qrRenewals == 3)
        precondition(options.entry(hasSaved: true) == .restore && options.entry(hasSaved: false) == .qr)
        options.allowQR = false
        precondition(options.entry(hasSaved: false) == .needsLogin && options.entry(hasSaved: true) == .restore)
        options.strategy = .savedDevice
        options.allowQR = true
        precondition(!options.permitsQR && options.entry(hasSaved: true) == .savedDevice)
        precondition(options.entry(hasSaved: false) == .needsLogin)
        precondition(options.bridge["allow_qr"] as? Bool == false)
        precondition(options.bridge["strategy"] as? String == "saved-device")
        options.strategy = .qr
        precondition(options.entry(hasSaved: true) == .qr)
        options.allowQR = false
        precondition(NativeLoginBudget(options: options, now: start) == nil)
        options.allowQR = true
        for seconds in [9, 10, 300, 900, 901] {
            options.timeoutSeconds = seconds
            let budget = NativeLoginBudget(options: options, now: start)
            precondition((budget != nil) == (10...900).contains(seconds))
            if let budget { precondition(budget.deadline == at(seconds)) }
        }
        options.timeoutSeconds = 900
        options.computerName = String(repeating: "名", count: 34)
        precondition(!options.isValid)
        options.computerName = "Phone"
        options.qrRenewals = 0
        let manual = NativeLoginBudget(options: options, now: start)!
        options.timeoutSeconds = 10
        precondition(manual.options.timeoutSeconds == 900 && manual.options.qrRenewals == 0)
        precondition(manual.options.bridge["computer_name"] as? String == "Phone")
        let disabled = NativePairingWindow(scan: 240, approval: 900, renewals: manual.options.qrRenewals, budget: manual, now: start)!
        precondition(disabled.step(at: at(240), checking: false) == .expire)
        let extended = NativeLoginBudget(options: Options(timeoutSeconds: 900), now: start)!
        var multi = NativePairingWindow(scan: 240, approval: 900, renewals: 3, budget: extended, now: start)!
        for generation in 1...3 {
            multi = multi.renewed(scan: 240, approval: 900, remaining: 3 - generation, now: at(240 * generation))!
            precondition(multi.loginUntil == at(900))
        }
        precondition(multi.secondsLeft(at: at(720)) == 180 && !multi.canOfferRenewal)
        precondition(NativePairingWindow(scan: nil, approval: 800, now: start) == nil)
        precondition(NativePairingWindow(scan: 241, approval: 800, now: start) == nil)
        precondition(NativePairingWindow(scan: 240, approval: 220, now: start) == nil)
        var flow = NativePairingWindow(scan: 20, approval: 80, now: start)!
        let id = flow.id
        precondition(flow.secondsLeft(at: at(0)) == 20)
        precondition(flow.step(at: at(0), checking: false) == .poll)
        precondition(flow.step(at: at(2), checking: false) == .poll)
        var tick = 2
        for delay in [1, 2, 3, 4, 5] {
            flow.transportFailed(at: at(tick))
            precondition(flow.step(at: at(tick), checking: false) == .wait(at(tick + delay)))
            tick += delay
            precondition(flow.startPoll(at: at(tick)))
        }
        flow.transportFailed(at: at(tick))
        precondition(flow.transientFailures == 5 && flow.step(at: at(tick), checking: false) == .wait(at(20)))
        precondition(flow.step(at: at(20), checking: true) == .wait(at(20) + .milliseconds(200)))
        precondition(flow.step(at: at(20), checking: false) == .expire)
        precondition(flow.observe(.scanned, remaining: 56, at: at(21)))
        precondition(flow.id == id && flow.secondsLeft(at: at(21)) == 56 && flow.transientFailures == 0)
        precondition(!flow.observe(.waiting, remaining: 219, at: at(24)))
        precondition(flow.observe(.approved, remaining: 900, at: at(25)))
        precondition(flow.step(at: at(25), checking: false) == .wait(at(77)), "Approval must not auto-finish")
        precondition(flow.step(at: at(77), checking: false) == .expire)

        let suspended = NativePairingWindow(scan: 45, approval: 80, now: start)!
        precondition(suspended.canPauseForSceneSuspension(startedOnPhone: true, unlocked: true, allowsLAN: false))
        precondition(!suspended.canPauseForSceneSuspension(startedOnPhone: true, unlocked: false, allowsLAN: false))
        precondition(!suspended.canPauseForSceneSuspension(startedOnPhone: true, unlocked: true, allowsLAN: true))
        precondition(!suspended.canPauseForSceneSuspension(startedOnPhone: false, unlocked: true, allowsLAN: false))
        let beforeSwitch = suspended.pollingID(whileActive: true)
        precondition(beforeSwitch != nil && suspended.pollingID(whileActive: false) == nil)
        precondition(suspended.pollingID(whileActive: true) == beforeSwitch)
        precondition(suspended.secondsLeft(at: at(35)) == 10 && suspended.step(at: at(35), checking: false) == .poll)
        precondition(suspended.secondsLeft(at: at(46)) == 0 && suspended.step(at: at(46), checking: false) == .expire)

        var scannedTooLate = NativePairingWindow(scan: 5, approval: 10, now: start)!
        precondition(!scannedTooLate.observe(.scanned, remaining: 500, at: at(10)))
        precondition(NativePairingWindow(scan: 5, approval: 10, renewals: 4, now: start) == nil)
        var renewable = NativePairingWindow(scan: 5, approval: 45, renewals: 2, now: start)!
        precondition(renewable.observe(.waiting, remaining: 0, at: at(5)), "a pending response can arrive at deadline")
        precondition(renewable.secondsLeft(at: at(5)) == 0 && renewable.step(at: at(5), checking: false) == .poll)
        precondition(renewable.startPoll(at: at(5)))
        precondition(!renewable.startPoll(at: at(6)) && !renewable.observe(.waiting, remaining: 0, at: at(6)))
        precondition(renewable.renewed(scan: 20, approval: 80, remaining: 2, now: at(6)) == nil)
        var replacement = renewable.renewed(scan: 20, approval: 80, remaining: 1, now: at(6))!
        precondition(replacement.id != renewable.id && replacement.generation == 1 &&
                     replacement.renewalsRemaining == 1 && replacement.secondsLeft(at: at(6)) == 20)
        precondition(replacement.step(at: at(6), checking: false) == .wait(at(8)))
        precondition(replacement.observe(.scanned, remaining: 50, at: at(9)))
        precondition(replacement.renewed(scan: 20, approval: 80, remaining: 0, now: at(10)) == nil)
        precondition(replacement.step(at: at(59), checking: false) == .expire)
        // One user action: restore, device approval, then fallback to QR.
        let budget = NativeLoginBudget(now: start)
        precondition(budget.remainingMilliseconds(at: start) == 300_000)
        precondition(budget.remainingMilliseconds(at: at(35)) == 265_000)
        let confirmation = NativePairingWindow(deviceApproval: 900, budget: budget, now: at(75))!
        let fallback = NativePairingWindow(scan: 240, approval: 900, renewals: 3, budget: budget, now: at(90))!
        precondition(confirmation.loginUntil == fallback.loginUntil && fallback.loginUntil == at(300))
        precondition(fallback.secondsLeft(at: at(90)) == 210 && !fallback.canOfferRenewal)
        precondition(budget.remainingMilliseconds(at: at(300) - .milliseconds(1)) == 1)
        precondition(budget.remainingMilliseconds(at: at(300) - .microseconds(999)) == 0)
        precondition(budget.remainingMilliseconds(at: at(300)) == 0)
        precondition(NativePairingWindow(deviceApproval: 900, budget: budget, now: at(301)) == nil)
        precondition(NativeLoginBudget(now: at(301)).deadline == at(601))

        // Starting the request, not displaying its response, starts the budget.
        let first = NativePairingWindow(scan: 240, approval: 900, renewals: 3, budget: budget, now: at(5))!
        precondition(first.canOfferRenewal && first.loginUntil == at(300))
        var last = first.renewed(scan: 240, approval: 900, remaining: 2, now: at(246))!
        precondition(last.loginUntil == first.loginUntil && last.secondsLeft(at: at(246)) == 54)
        precondition(!last.canOfferRenewal && last.step(at: at(300), checking: true) == .expire)
        precondition(last.step(at: at(300), checking: false) == .expire && !last.startPoll(at: at(301)))
        precondition(last.renewed(scan: 240, approval: 900, remaining: 1, now: at(300)) == nil)
        precondition(!last.observe(.waiting, remaining: 0, at: at(300)))
        precondition(!last.observe(.scanned, remaining: 800, at: at(301)))
        precondition(!last.observe(.approved, remaining: 800, at: at(301)))
        precondition(NativePairingWindow(scan: 240, approval: 900, budget: budget, now: at(300)) == nil)
        var nearEnd = first.renewed(scan: 240, approval: 900, remaining: 2, now: at(246))!
        precondition(nearEnd.observe(.scanned, remaining: 800, at: at(298)))
        precondition(nearEnd.observe(.approved, remaining: 800, at: at(299)))
        precondition(nearEnd.secondsLeft(at: at(299)) == 1 && nearEnd.step(at: at(300), checking: false) == .expire)
        let device = NativePairingWindow(deviceApproval: 900, budget: budget, now: at(10))!
        precondition(device.secondsLeft(at: at(10)) == 290 && device.step(at: at(300), checking: true) == .expire)
        let retry = NativePairingWindow(scan: 240, approval: 900, now: at(301))!
        precondition(retry.loginUntil == at(601))

        var interrupted = NativePairingWindow(scan: 5, approval: 30, renewals: 3, now: start)!
        interrupted.transportFailed(at: at(3))
        interrupted.transportFailed(at: at(4))
        precondition(interrupted.step(at: at(5), checking: false) == .wait(at(6)))
        precondition(interrupted.startPoll(at: at(6)))
        interrupted.transportFailed(at: at(6))
        precondition(interrupted.step(at: at(6), checking: false) == .wait(at(9)))
        precondition(interrupted.startPoll(at: at(9)))
        precondition(interrupted.renewed(scan: 20, approval: 80, remaining: 2, now: at(9)) != nil)
        precondition(NativePairingWindow(deviceApproval: 0, now: start) == nil)
        precondition(NativePairingWindow(deviceApproval: 901, now: start) == nil)
        var approval = NativePairingWindow(deviceApproval: 300, now: start)!
        precondition(approval.stage == .scanned && approval.renewalsRemaining == 0)
        precondition(approval.secondsLeft(at: start) == 300)
        precondition(approval.startPoll(at: at(2)))
        approval.transportFailed(at: at(2))
        precondition(approval.observe(.scanned, remaining: 290, at: at(4)))
        precondition(approval.observe(.approved, remaining: 280, at: at(6)))
        precondition(approval.step(at: at(286), checking: false) == .expire)

        let lan: UInt32 = 0xffff_ff00
        precondition(NativePairingLAN(local: "192.168.1.10", scanner: "192.168.1.11", mask: lan) != nil)
        for invalid in ["192.168.1.10", "192.168.2.11", "192.168.1.0", "192.168.1.255", "192.168.01.11", "8.8.8.8"] {
            precondition(NativePairingLAN(local: "192.168.1.10", scanner: invalid, mask: lan) == nil)
        }
        precondition(NativePairingLAN(local: "192.168.1.10", scanner: "192.168.1.11", mask: 0) == nil)
        print("Native pairing checks passed: operation journal, duplicate admission, restart, deadlines, suspension and Wi-Fi scope.")
    }
}
