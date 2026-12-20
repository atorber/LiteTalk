import Foundation

enum MiniProgramDeviceAccess {
    // Compile and sign advanced device capabilities only when a project owner
    // has explicitly selected a matching profile. The OS still authorizes each API.
    static var configured: Bool {
        #if os(iOS)
        (Bundle.main.object(forInfoDictionaryKey: "LTMiniProgramDeviceServices") as? String) == "YES"
        #else
        false
        #endif
    }
    static var locationDeclared: Bool {
        #if os(iOS)
        (Bundle.main.object(forInfoDictionaryKey: "UIBackgroundModes") as? [String])?.contains("location") == true
        #else
        false
        #endif
    }

    static func backgroundAllowed(_ config: [String: Any], launch: MiniProgramLaunchInfo, declared: Bool) -> Bool {
        guard declared, !launch.isBuiltInDemo, launch.localWxapkgBase64 == nil,
            launch.accountUsername?.isEmpty == false, !launch.appId.isEmpty
        else { return false }
        let global = config["global"] as? [String: Any]
        let modes = (config["requiredBackgroundModes"] ?? global?["requiredBackgroundModes"]) as? [String]
        return modes?.contains("location") == true
    }

    struct Join {
        let ssid: String
        fileprivate let passphrase: String
        var secured: Bool { !passphrase.isEmpty }
        init?(_ input: [String: Any]) {
            // NEHotspotConfiguration cannot pin a BSSID or perform a silent
            // scan. Do not silently join a different AP or present manual mode.
            guard let ssid = input["SSID"] as? String, (1...32).contains(ssid.utf8.count),
                ssid.trimmingCharacters(in: .whitespacesAndNewlines) == ssid,
                !ssid.unicodeScalars.contains(where: {
                    CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
                }),
                (input["BSSID"] ?? "") as? String == "",
                let pass = input["password"] as? String,
                pass.isEmpty
                    || ((8...63).contains(pass.utf8.count) && pass.utf8.allSatisfy({ (32...126).contains($0) }))
            else { return nil }
            for key in ["manual", "maunal", "isWEP", "hidden"] {
                if let value = input[key] {
                    guard let n = value as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID(), !n.boolValue else {
                        return nil
                    }
                }
            }
            self.ssid = ssid
            passphrase = pass
        }
    }

    struct PublicRecord: Sendable {
        let tnf: Int
        let type: Data
        let payload: Data

        init?(tnf: Int, type: Data, payload: Data) {
            guard (1...8192).contains(payload.count), let first = payload.first else { return nil }
            let text: String?
            if tnf == 2 && type == Data("text/plain".utf8) {
                text = String(data: payload, encoding: .utf8)
            } else if tnf == 1 && type == Data([0x54]) {
                let language = Int(first & 0x3f)
                guard language + 1 < payload.count, first & 0x40 == 0,
                    payload.dropFirst().prefix(language).allSatisfy({
                        (97...122).contains($0) || (65...90).contains($0) || (48...57).contains($0) || $0 == 45
                    })
                else { return nil }
                text = String(data: payload.dropFirst(1 + language), encoding: first & 0x80 == 0 ? .utf8 : .utf16)
            } else if tnf == 1 && type == Data([0x55]) {
                let prefixes = ["", "http://www.", "https://www.", "http://", "https://"]
                guard Int(first) < prefixes.count, payload.count > 1,
                    let suffix = String(data: payload.dropFirst(), encoding: .utf8),
                    let url = URL(string: prefixes[Int(first)] + suffix),
                    ["http", "https"].contains(url.scheme?.lowercased()),
                    url.host?.isEmpty == false, url.user == nil, url.password == nil
                else { return nil }
                text = suffix
            } else {
                return nil
            }
            guard let text, !text.isEmpty,
                !text.unicodeScalars.contains(where: { $0.value == 0 || $0.properties.isBidiControl })
            else { return nil }
            self.tnf = tnf
            self.type = type
            self.payload = payload
        }
    }

    enum PublicTag: CaseIterable {
        case type4, vicinity, ultralight

        var technologies: [String] {
            switch self {
            case .type4: return ["ISO-DEP", "NDEF"]
            case .vicinity: return ["NFC-V", "NDEF"]
            case .ultralight: return ["MIFARE Ultralight", "NDEF"]
            }
        }
        func matches(_ filters: Set<String>) -> Bool { filters.isSubset(of: technologies) }
    }

    static func supportedFilters(_ raw: Any?) -> Bool {
        if raw == nil { return true }
        guard let list = raw as? [String], list.count <= 2, Set(list).count == list.count else { return false }
        return PublicTag.allCases.contains { $0.matches(Set(list)) }
    }

    static func discovered(_ records: [PublicRecord], tag: PublicTag = .type4) -> [String: Any]? {
        guard (1...16).contains(records.count), records.reduce(0, { $0 + $1.payload.count }) <= 32_768 else {
            return nil
        }
        let rows: [[String: Any]] = records.map { ["tnf": $0.tnf, "type": $0.type.base64EncodedString(), "id": ""] }
        let buffers = records.enumerated().map {
            ["key": "payload-0-\($0.offset)", "base64": $0.element.payload.base64EncodedString()]
        }
        // No physical tag serial, card command, write, or automatic URL open.
        return ["techs": tag.technologies, "messages": [rows], "__nativeBuffers__": buffers]
    }
}

#if os(iOS)
import NetworkExtension
import UIKit
import CoreNFC

extension MiniProgramDeviceAccess.Join {
    @MainActor func apply(while valid: () -> Bool) async -> [String: Any] {
        func fail(_ reason: String, _ code: Int) -> [String: Any] {
            ["errMsg": "connectWifi:fail " + reason, "errCode": code]
        }
        guard MiniProgramDeviceAccess.configured, valid(), UIApplication.shared.applicationState == .active else {
            return fail("unavailable", 12001)
        }
        let config =
            secured
            ? NEHotspotConfiguration(ssid: ssid, passphrase: passphrase, isWEP: false)
            : NEHotspotConfiguration(ssid: ssid)
        config.joinOnce = true
        do { try await NEHotspotConfigurationManager.shared.apply(config) } catch let error as NSError {
            guard error.domain == NEHotspotConfigurationErrorDomain else {
                return fail("configuration unavailable", 12001)
            }
            if error.code == NEHotspotConfigurationError.userDenied.rawValue { return fail("cancel", 12007) }
            if error.code != NEHotspotConfigurationError.alreadyAssociated.rawValue {
                return fail("cannot join", 12003)
            }
        }
        for _ in 0..<12 {
            guard valid(), !Task.isCancelled else { return fail("cancel", 12007) }
            if let network = await NEHotspotNetwork.fetchCurrent(), network.ssid.utf8.elementsEqual(ssid.utf8),
                network.isSecure == secured, valid(), !Task.isCancelled
            {
                return ["errMsg": "connectWifi:ok", "errCode": 0, "wifi": ["SSID": ssid]]
            }
            do { try await Task.sleep(for: .milliseconds(300)) } catch { return fail("cancel", 12007) }
        }
        return fail("association not verified", 12010)
    }
}

/// One user-initiated public NDEF read. Other tag
/// applications, non-NDEF cards and raw transceive are outside this adapter.
@MainActor
final class MiniProgramNDEFReader: NSObject, @preconcurrency NFCTagReaderSessionDelegate {
    static let application = "D2760000850101"
    nonisolated static var available: Bool {
        MiniProgramDeviceAccess.configured && NFCTagReaderSession.readingAvailable
    }
    private var session: NFCTagReaderSession?
    private var completion: CheckedContinuation<Bool, Never>?
    private var reading = false
    private let deliver: ([String: Any]) -> Void
    private let finished: () -> Void
    private let current: () -> Bool
    private let filters: Set<String>

    init(
        filters: Set<String>, current: @escaping () -> Bool, deliver: @escaping ([String: Any]) -> Void,
        finished: @escaping () -> Void
    ) {
        self.filters = filters
        self.current = current
        self.deliver = deliver
        self.finished = finished
    }

    func open() async -> Bool {
        typealias Kind = MiniProgramDeviceAccess.PublicTag
        var polling: NFCTagReaderSession.PollingOption = []
        if Kind.type4.matches(filters) || Kind.ultralight.matches(filters) { polling.insert(.iso14443) }
        if Kind.vicinity.matches(filters) { polling.insert(.iso15693) }
        guard Self.available, session == nil, current(), !polling.isEmpty,
            let reader = NFCTagReaderSession(pollingOption: polling, delegate: self, queue: .main)
        else { return false }
        reader.alertMessage = "靠近公开的 NDEF 文字或网址标签。只读取本次标签，不写入。"
        session = reader
        return await withCheckedContinuation { reply in
            completion = reply
            reader.begin()
        }
    }
    func stop(_ message: String? = nil) {
        let active = session
        session = nil
        reading = false
        if let message { active?.invalidate(errorMessage: message) } else { active?.invalidate() }
        completion?.resume(returning: false)
        completion = nil
        if active != nil { finished() }
    }
    func tagReaderSessionDidBecomeActive(_ session: NFCTagReaderSession) {
        guard self.session === session else { return }
        guard current() else {
            stop()
            return
        }
        completion?.resume(returning: true)
        completion = nil
    }
    func tagReaderSession(_ session: NFCTagReaderSession, didInvalidateWithError error: Error) {
        guard self.session === session else { return }
        self.session = nil
        reading = false
        completion?.resume(returning: false)
        completion = nil
        finished()
    }
    func tagReaderSession(_ reader: NFCTagReaderSession, didDetect tags: [NFCTag]) {
        guard reader === session, !reading, current() else { return }
        guard tags.count == 1, let tag = tags.first else {
            stop("请使用单个公开的 NDEF 标签。")
            return
        }
        let item: any NFCNDEFTag
        let kind: MiniProgramDeviceAccess.PublicTag
        switch tag {
        case .iso7816(let card) where card.initialSelectedAID.uppercased() == Self.application:
            item = card
            kind = .type4
        case .iso15693(let card):
            item = card
            kind = .vicinity
        case .miFare(let card) where card.mifareFamily == .ultralight:
            item = card
            kind = .ultralight
        default:
            stop("仅支持公开的 NDEF 标签。")
            return
        }
        guard kind.matches(filters) else { stop("标签类型不匹配"); return }
        reading = true
        Task { @MainActor [weak self, weak reader] in
            guard let self, let reader, self.session === reader, self.current() else { return }
            do {
                try await reader.connect(to: tag)
                guard self.session === reader, self.current() else { return }
                let (status, capacity) = try await item.queryNDEFStatus()
                guard self.session === reader, self.current() else { return }
                guard status != .notSupported, (1...65536).contains(capacity) else {
                    self.stop("标签不支持读取")
                    return
                }
                let message = try await item.readNDEF()
                guard self.session === reader, self.current() else { return }
                let records = message.records.compactMap {
                    MiniProgramDeviceAccess.PublicRecord(
                        tnf: Int($0.typeNameFormat.rawValue), type: $0.type, payload: $0.payload)
                }
                guard records.count == message.records.count,
                    let payload = MiniProgramDeviceAccess.discovered(records, tag: kind)
                else {
                    self.stop("仅支持公开的文字或网址记录")
                    return
                }
                self.deliver(payload)
                reader.alertMessage = "已读取本次标签"
                self.stop()
            } catch {
                if self.session === reader { self.stop("未能读取标签") }
            }
        }
    }
}
#endif
