import Foundation

/// An explicit sign-in has the same choices as wechat-core's LoginRequest.
/// Selecting QR is the equivalent of forceQr. Zero renewals is manual mode.
struct NativeLoginOptions: Equatable {
    enum Strategy: String { case automatic = "auto", savedDevice = "saved-device", qr }
    enum Entry: Equatable { case restore, savedDevice, qr, needsLogin }

    var strategy: Strategy = .automatic
    var allowQR = true
    var qrRenewals = NativePairingWindow.maxRenewals
    var timeoutSeconds = 300
    var computerName = ""

    var permitsQR: Bool { strategy != .savedDevice && allowQR }
    var validName: Bool {
        computerName.isEmpty || (computerName.utf8.count <= 100 &&
            !computerName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            computerName.rangeOfCharacter(from: .controlCharacters) == nil)
    }
    var isValid: Bool {
        (10...900).contains(timeoutSeconds) && (0...NativePairingWindow.maxRenewals).contains(qrRenewals)
            && (strategy != .qr || allowQR) && validName
    }

    func entry(hasSaved: Bool) -> Entry {
        if strategy == .qr { return permitsQR ? .qr : .needsLogin }
        if !hasSaved { return permitsQR ? .qr : .needsLogin }
        return strategy == .savedDevice ? .savedDevice : .restore
    }

    var bridge: [String: Any] {
        var result: [String: Any] = ["strategy": strategy.rawValue, "allow_qr": permitsQR,
                                     "timeout_seconds": timeoutSeconds]
        if !computerName.isEmpty { result["computer_name"] = computerName }
        return result
    }
}

/// Created once before route preparation, never reset by a fallback.
struct NativeLoginBudget {
    let operation = UUID()
    let options: NativeLoginOptions
    let lan: NativePairingLAN?
    let deadline: ContinuousClock.Instant

    init(now: ContinuousClock.Instant = .now) {
        options = NativeLoginOptions()
        lan = nil
        deadline = now + .seconds(options.timeoutSeconds)
    }

    init?(options: NativeLoginOptions, lan: NativePairingLAN? = nil, now: ContinuousClock.Instant = .now) {
        guard options.isValid, lan == nil || options.permitsQR else { return nil }
        self.options = options
        self.lan = lan
        deadline = now + .seconds(options.timeoutSeconds)
    }

    func remainingMilliseconds(at now: ContinuousClock.Instant = .now) -> Int {
        guard now < deadline else { return 0 }
        let span = now.duration(to: deadline).components
        return Int(span.seconds) * 1_000 + Int(span.attoseconds / 1_000_000_000_000_000)
    }
}

/// One active operation per account slot, with one durable last result.
/// The slot is already installation-local. No QR, account ID, QR context,
/// server response or credential is part of the record. Recovery never sends.
@MainActor
final class NativeLoginJournal {
    enum Stage: String, Codable { case restore, device, qr, waiting, scanned, verifying, renewal }
    enum Outcome: String, Codable {
        case connected, failed, cancelled, expired, interrupted, needsLogin
        case renewed, unchanged, rejected, notSubmitted, stale
    }
    struct Record: Codable, Equatable {
        let operation: UUID
        var stage: Stage
        var outcome: Outcome?
    }
    enum Issue: Error { case busy, stale, invalid }
    private final class Owner {
        weak var journal: NativeLoginJournal?
        init(_ journal: NativeLoginJournal) { self.journal = journal }
    }
    private static var owners: [String: Owner] = [:]
    private let slot: String
    private let read: () throws -> Data?
    private let write: (Data) throws -> Void
    private(set) var record: Record?

    init(slot: String, read: @escaping () throws -> Data?, write: @escaping (Data) throws -> Void) {
        self.slot = slot
        self.read = read
        self.write = write
    }

    private func load() throws -> Record? {
        guard let data = try read() else { return nil }
        guard data.count <= 1024 else { throw Issue.invalid }
        return try JSONDecoder().decode(Record.self, from: data)
    }

    private func save(_ value: Record) throws {
        try write(JSONEncoder().encode(value))
        record = value
    }

    func recover() throws -> Record? {
        guard Self.owners[slot]?.journal == nil else { throw Issue.busy }
        guard var prior = try load() else { return nil }
        if prior.outcome == nil {
            prior.outcome = .interrupted
            try save(prior)
        }
        return prior
    }

    func begin(_ id: UUID, stage: Stage) throws {
        guard try recover()?.operation != id else { throw Issue.stale }
        try save(.init(operation: id, stage: stage))
        Self.owners[slot] = Owner(self)
    }

    func advance(_ stage: Stage) throws {
        guard Self.owners[slot]?.journal === self, var active = record, active.outcome == nil,
              try load() == active else { throw Issue.stale }
        if active.stage == stage { return }
        active.stage = stage
        try save(active)
    }

    func finish(_ outcome: Outcome) throws {
        guard Self.owners[slot]?.journal === self else { throw Issue.stale }
        defer { Self.owners[slot] = nil }
        guard var active = record, active.outcome == nil, try load() == active else { throw Issue.stale }
        active.outcome = outcome
        try save(active)
    }
}

/// Rust determines validity; this mirrors its remaining time with a monotonic
/// clock so a wall-clock change cannot prolong a displayed QR or approval.
struct NativePairingWindow {
    enum Stage: Int { case waiting, scanned, approved }
    enum Step: Equatable { case wait(ContinuousClock.Instant), poll, expire }

    static let maxRenewals = 3
    let id = UUID()
    let generation: Int
    let renewalsRemaining: Int
    let loginUntil: ContinuousClock.Instant
    private var expiryPollStarted = false
    private var scanUntil: ContinuousClock.Instant
    private var approvalUntil: ContinuousClock.Instant
    private(set) var stage: Stage = .waiting
    private(set) var transientFailures = 0
    private var nextPoll: ContinuousClock.Instant

    init?(scan: Int?, approval: Int?, renewals: Int = 0,
          budget: NativeLoginBudget? = nil, now: ContinuousClock.Instant = .now) {
        self.init(scan: scan, approval: approval, renewals: renewals, generation: 0,
                  loginUntil: (budget ?? NativeLoginBudget(now: now)).deadline, now: now)
    }

    init?(deviceApproval: Int?, budget: NativeLoginBudget? = nil, now: ContinuousClock.Instant = .now) {
        guard let deviceApproval, (1...900).contains(deviceApproval) else { return nil }
        self.init(scan: min(240, deviceApproval), approval: deviceApproval, budget: budget, now: now)
        self.stage = .scanned
    }

    private init?(scan: Int?, approval: Int?, renewals: Int, generation: Int,
                  loginUntil: ContinuousClock.Instant, now: ContinuousClock.Instant) {
        guard now < loginUntil, let scan, let approval, (1...240).contains(scan), (scan...900).contains(approval),
              (0...Self.maxRenewals).contains(generation), (0...(Self.maxRenewals - generation)).contains(renewals)
        else { return nil }
        self.generation = generation
        self.renewalsRemaining = renewals
        self.loginUntil = loginUntil
        scanUntil = min(loginUntil, now + .seconds(scan))
        approvalUntil = min(loginUntil, now + .seconds(approval))
        nextPoll = generation == 0 ? now : now + .seconds(2)
    }

    var deadline: ContinuousClock.Instant { stage == .waiting ? scanUntil : approvalUntil }

    func pollingID(whileActive active: Bool) -> UUID? { active ? id : nil }

    /// Retain the in-memory challenge across scene suspension, without
    /// extending its deadlines. Do not retain a LAN responder this way.
    func canPauseForSceneSuspension(startedOnPhone: Bool, unlocked: Bool, allowsLAN: Bool) -> Bool {
        startedOnPhone && unlocked && !allowsLAN
    }

    var canOfferRenewal: Bool {
        stage == .waiting && renewalsRemaining > 0 && scanUntil < loginUntil
    }

    private var canCheckExpiry: Bool {
        canOfferRenewal && !expiryPollStarted
    }

    /// Only a newly issued challenge can reset the scan deadline. A late
    /// observation may never rotate a scanned or approved challenge.
    func renewed(scan: Int?, approval: Int?, remaining: Int?, now: ContinuousClock.Instant = .now) -> Self? {
        guard stage == .waiting, renewalsRemaining > 0,
              let remaining, remaining == renewalsRemaining - 1 else { return nil }
        return .init(scan: scan, approval: approval, renewals: remaining, generation: generation + 1,
                     loginUntil: loginUntil, now: now)
    }

    func secondsLeft(at now: ContinuousClock.Instant = .now) -> Int {
        guard deadline > now else { return 0 }
        let span = now.duration(to: deadline).components
        return Int(span.seconds) + (span.attoseconds == 0 ? 0 : 1)
    }

    func step(at now: ContinuousClock.Instant, checking: Bool) -> Step {
        // An in-flight check can still report a valid scan just as the QR
        // image stops being usable. Wait for that bounded request to settle.
        if now >= loginUntil { return .expire }
        if checking { return .wait(min(loginUntil, now + .milliseconds(200))) }
        if now >= deadline {
            guard canCheckExpiry else { return .expire }
            if transientFailures > 0, now < nextPoll { return .wait(min(loginUntil, nextPoll)) }
            return .poll
        }
        if stage == .approved { return .wait(deadline) }
        return now < nextPoll ? .wait(min(nextPoll, deadline)) : .poll
    }

    mutating func startPoll(at now: ContinuousClock.Instant) -> Bool {
        guard step(at: now, checking: false) == .poll else { return false }
        if now >= deadline { expiryPollStarted = true }
        return true
    }

    mutating func observe(_ state: Stage, remaining: Int?, at now: ContinuousClock.Instant) -> Bool {
        let minimum = state == .waiting && renewalsRemaining > 0 && !expiryPollStarted ? 0 : 1
        guard now < loginUntil, let remaining, (minimum...(state == .waiting ? 240 : 900)).contains(remaining),
              state.rawValue >= stage.rawValue else { return false }
        let estimate = now + .seconds(remaining)
        if state == .waiting { scanUntil = min(scanUntil, estimate) }
        else { approvalUntil = min(approvalUntil, estimate) }
        stage = state
        transientFailures = 0
        nextPoll = now + .seconds(2)
        return now < deadline || canCheckExpiry
    }

    mutating func transportFailed(at now: ContinuousClock.Instant) {
        // An interrupted final poll has not established expiry. Back off and
        // let the protocol decide whether the current QR can be replaced.
        expiryPollStarted = false
        transientFailures = min(transientFailures + 1, 5)
        nextPoll = now + .seconds(transientFailures)
    }
}

struct NativePairingLAN: Equatable {
    let local: String
    let scanner: String
    private let mask: UInt32

    init?(local: String, scanner: String, mask: UInt32) {
        guard let a = Self.privateAddress(local), let b = Self.privateAddress(scanner), a != b,
              mask != 0 else { return nil }
        let hosts = ~mask
        guard hosts >= 3, hosts & (hosts &+ 1) == 0, a & mask == b & mask,
              (a & hosts) != 0, (a & hosts) != hosts, (b & hosts) != 0, (b & hosts) != hosts
        else { return nil }
        self.local = local
        self.scanner = scanner
        self.mask = mask
    }

    private static func privateAddress(_ raw: String) -> UInt32? {
        let items = raw.split(separator: ".", omittingEmptySubsequences: false)
        let octets = items.compactMap { UInt8($0) }
        guard items.count == 4, octets.count == 4,
              octets.map(String.init).joined(separator: ".") == raw else { return nil }
        guard octets[0] == 10 || (octets[0] == 172 && (16...31).contains(octets[1])) ||
            (octets[0] == 192 && octets[1] == 168) else { return nil }
        return octets.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
    }

    #if os(iOS)
    static func current(scanner: String) -> Self? {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let head else { return nil }
        defer { freeifaddrs(head) }
        var cursor: UnsafeMutablePointer<ifaddrs>? = head
        while let item = cursor {
            let entry = item.pointee
            cursor = entry.ifa_next
            guard let name = entry.ifa_name, String(cString: name) == "en0",
                  entry.ifa_flags & UInt32(IFF_UP | IFF_RUNNING) == UInt32(IFF_UP | IFF_RUNNING),
                  let address = entry.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
                  let netmask = entry.ifa_netmask, netmask.pointee.sa_family == UInt8(AF_INET) else { continue }
            let raw = UnsafeRawPointer(address).assumingMemoryBound(to: sockaddr_in.self).pointee.sin_addr.s_addr
            let bits = UnsafeRawPointer(netmask).assumingMemoryBound(to: sockaddr_in.self).pointee.sin_addr.s_addr
            let local = UInt32(bigEndian: raw)
            let text = [24, 16, 8, 0].map { String((local >> $0) & 255) }.joined(separator: ".")
            if let approved = Self(local: text, scanner: scanner, mask: UInt32(bigEndian: bits)) { return approved }
        }
        return nil
    }

    var isOnCurrentWiFi: Bool { Self.current(scanner: scanner) == self }
    #endif
}

#if os(iOS)
import Darwin
#endif
