import Foundation

#if canImport(CoreBluetooth)
import CoreBluetooth

/// Only app-defined 128-bit UUIDs can be published. The system owns pairing,
/// Bluetooth identity and transmit power; beacons, standard profiles and
/// arbitrary manufacturer records are not implemented by this host.
struct MiniProgramPeripheralService {
    typealias Input = [String: Any]
    struct Field {
        let uuid: String
        let properties: CBCharacteristicProperties
        let permissions: CBAttributePermissions
        let initial: Data?
        let description: String?
    }
    let uuid: String
    let fields: [Field]

    static func custom(_ raw: Any?) -> String? {
        guard let raw = raw as? String, raw.utf8.count == 36, let uuid = UUID(uuidString: raw)?.uuidString,
            !uuid.hasSuffix("-0000-1000-8000-00805F9B34FB"), uuid != "00000000-0000-0000-0000-000000000000"
        else { return nil }
        return uuid
    }
    static func bytes(_ raw: Any?) -> Data? {
        guard let raw = raw as? String, raw.utf8.count <= 684, let data = Data(base64Encoded: raw), data.count <= 512
        else { return nil }
        return data
    }
    static func readSlice(_ data: Data, offset: Int) -> Data? {
        guard data.count <= 512, (0...data.count).contains(offset) else { return nil }
        return Data(data.dropFirst(offset))
    }

    static func flag(_ value: Any?) -> Bool? {
        guard let n = value as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() else { return nil }
        return n.boolValue
    }

    init?(_ raw: Any?) {
        guard let input = raw as? Input, let id = Self.custom(input["uuid"]),
            let items = input["characteristics"] as? [Input], (1...16).contains(items.count)
        else { return nil }
        var result = [Field]()
        for item in items {
            guard let uuid = Self.custom(item["uuid"]), !result.contains(where: { $0.uuid == uuid }),
                let props = item["properties"] as? Input,
                let grants = (item["permission"] ?? item["permissions"] ?? Input()) as? Input,
                props.allSatisfy({
                    ["read", "write", "writeNoResponse", "notify", "indicate"].contains($0.key)
                        && Self.flag($0.value) != nil
                }),
                grants.allSatisfy({
                    ["readable", "writeable", "writable", "readEncryptionRequired", "writeEncryptionRequired"].contains(
                        $0.key) && Self.flag($0.value) != nil
                })
            else { return nil }
            var properties: CBCharacteristicProperties = []
            var permission: CBAttributePermissions = []
            let read = Self.flag(props["read"]) == true
            let write = Self.flag(props["write"]) == true
            let command = Self.flag(props["writeNoResponse"]) == true
            let encrypted = Self.flag(grants["readEncryptionRequired"]) == true
            if read {
                guard Self.flag(grants["readable"]) != false else { return nil }
                properties.insert(.read)
                permission.insert(encrypted ? .readEncryptionRequired : .readable)
            }
            if write || command {
                guard Self.flag(grants["writeable"]) != false, Self.flag(grants["writable"]) != false else {
                    return nil
                }
                if write { properties.insert(.write) }
                if command { properties.insert(.writeWithoutResponse) }
                permission.insert(
                    Self.flag(grants["writeEncryptionRequired"]) == true ? .writeEncryptionRequired : .writeable)
            }
            if Self.flag(props["notify"]) == true { properties.insert(encrypted ? .notifyEncryptionRequired : .notify) }
            if Self.flag(props["indicate"]) == true {
                properties.insert(encrypted ? .indicateEncryptionRequired : .indicate)
            }
            let initial = Self.bytes(item["value"])
            guard !properties.isEmpty, item["value"] == nil || initial != nil,
                let descriptors = (item["descriptors"] ?? [Input]()) as? [Input], descriptors.count <= 1
            else { return nil }
            var label: String?
            if let d = descriptors.first {
                guard let raw = d["uuid"] as? String,
                    ["2901", "00002901-0000-1000-8000-00805F9B34FB"].contains(raw.uppercased()),
                    let text = Self.bytes(d["value"]), (1...128).contains(text.count),
                    let value = String(data: text, encoding: .utf8),
                    value.rangeOfCharacter(from: .controlCharacters) == nil,
                    (d["permission"] as? Input)?["write"] as? Bool != true
                else { return nil }
                label = value
            }
            result.append(
                Field(uuid: uuid, properties: properties, permissions: permission, initial: initial, description: label)
            )
        }
        uuid = id
        fields = result
    }

    struct Ad {
        let name: String
        let services: [String]
        init?(_ raw: Any?, available: Set<String>) {
            guard let args = raw as? Input, args["beacon"] == nil,
                let extra = (args["manufacturerData"] ?? []) as? [Any], extra.isEmpty,
                Self.allowed(args), let ids = (args["serviceUuids"] ?? available.sorted()) as? [String],
                (1...4).contains(ids.count)
            else { return nil }
            let requested = ids.compactMap(MiniProgramPeripheralService.custom)
            guard Set(requested).count == ids.count, Set(requested).isSubset(of: available),
                let name = (args["deviceName"] ?? "MiniApp") as? String, (1...20).contains(name.utf8.count),
                name.trimmingCharacters(in: .whitespacesAndNewlines) == name,
                !name.unicodeScalars.contains(where: {
                    CharacterSet.controlCharacters.contains($0) || $0.properties.isBidiControl
                })
            else { return nil }
            self.name = name
            services = requested
        }
        private static func allowed(_ input: Input) -> Bool {
            input["connectable"] == nil || MiniProgramPeripheralService.flag(input["connectable"]) == true
        }
    }
}

@MainActor
final class MiniProgramBLEPeripheral: NSObject, @preconcurrency CBPeripheralManagerDelegate {
    typealias Spec = MiniProgramPeripheralService
    typealias Input = Spec.Input
    typealias Review = @MainActor (String, String) async -> Bool
    private let id = UUID().uuidString
    private let valid: @MainActor () -> Bool
    private let emit: @MainActor (String, Input) -> Void
    private let indicator: @MainActor (Bool) -> Void
    private var manager: CBPeripheralManager?
    private var services = [String: CBMutableService]()
    private var values = [String: Data]()
    private var broadcasts = Set<String>()
    private var clients = [String: [UUID: CBCentral]]()
    private var advertising = false
    private var reviewToken: UUID?
    private var deadline: Task<Void, Never>?
    private struct Operation {
        let event: String
        let service: CBMutableService?
        let reply: CheckedContinuation<Bool, Never>
        let timer: Task<Void, Never>
    }
    private var operation: Operation?
    private struct Pending {
        let request: CBATTRequest
        let path: String
        let write: Bool
        let timer: Task<Void, Never>
    }
    private var requests = [Int: Pending]()
    private var next = 0

    init(
        valid: @escaping @MainActor () -> Bool, emit: @escaping @MainActor (String, Input) -> Void,
        indicator: @escaping @MainActor (Bool) -> Void
    ) {
        self.valid = valid
        self.emit = emit
        self.indicator = indicator
    }

    private func authorized(_ sender: CBPeripheralManager) -> Bool {
        sender === manager && sender.state == .poweredOn && valid()
    }

    private func finish(_ success: Bool) {
        guard let pending = operation else { return }
        operation = nil
        pending.timer.cancel()
        pending.reply.resume(returning: success)
    }

    private func perform(_ event: String, service: CBMutableService? = nil, start: () -> Void) async -> Bool {
        guard operation == nil, !Task.isCancelled else { return false }
        return await withCheckedContinuation { completion in
            let timer = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(8)) } catch { return }
                // No callback identifier is supplied by Core Bluetooth. On a
                // timeout discard the manager, so late replies cannot cross jobs.
                self?.close()
            }
            operation = Operation(event: event, service: service, reply: completion, timer: timer)
            start()
        }
    }

    private func stop() {
        deadline?.cancel()
        deadline = nil
        reviewToken = nil
        if manager?.state == .poweredOn {
            manager?.stopAdvertising()
            for job in requests.values { manager?.respond(to: job.request, withResult: .unlikelyError) }
        }
        for job in requests.values { job.timer.cancel() }
        requests.removeAll()
        clients.removeAll()
        broadcasts.removeAll()
        advertising = false
        indicator(false)
    }

    func close() {
        stop()
        if manager?.state == .poweredOn { manager?.removeAllServices() }
        manager?.delegate = nil
        manager = nil
        services.removeAll()
        values.removeAll()
        finish(false)
    }

    func owns(_ params: Input) -> Bool { params["serverId"] as? String == id }
    var open: Bool { manager != nil }

    func run(_ event: String, params: Input, review: Review) async -> Input {
        func fail(_ text: String) -> Input { MiniProgramBluetooth.failure(event, text) }
        func ok(_ data: Input = [:]) -> Input { data.merging(["errMsg": "\(event):ok", "errCode": 0]) { _, v in v } }
        if event == "createBLEPeripheralServer" {
            guard self.manager == nil, valid(), !Task.isCancelled else { return fail("adapter unavailable") }
            let started = await perform(event) {
                self.manager = CBPeripheralManager(
                    delegate: self, queue: .main, options: [CBPeripheralManagerOptionShowPowerAlertKey: false])
            }
            guard started, let current = self.manager, authorized(current) else {
                close()
                return fail("adapter unavailable")
            }
            return ok(["serverId": id])
        }
        guard owns(params), let manager else { return fail("unknown server") }
        if event == "closeBLEPeripheralServer" {
            close()
            return ok()
        }
        if event == "stopBLEPeripheralAdvertising" {
            if operation?.event == "startBLEPeripheralAdvertising" { close() } else { stop() }
            return ok()
        }
        guard authorized(manager), reviewToken == nil, operation == nil else { return fail("busy or inactive") }
        if event == "writeBLEPeripheralCharacteristicValue" {
            return write(params, manager: manager) ? ok() : fail("invalid request or no eligible subscriber")
        }
        guard !advertising else { return fail("stop advertising before changing services") }
        switch event {
        case "addBLEPeripheralService":
            guard services.count < 6, let spec = Spec(params["service"]), services[spec.uuid] == nil else {
                return fail("invalid or unsupported custom service")
            }
            let grant = UUID()
            reviewToken = grant
            defer { if reviewToken == grant { reviewToken = nil } }
            guard await review("", spec.uuid), reviewToken == grant, authorized(manager) else { return fail("cancel") }
            let service = CBMutableService(type: CBUUID(string: spec.uuid), primary: true)
            service.characteristics = spec.fields.map { item in
                let characteristic = CBMutableCharacteristic(
                    type: CBUUID(string: item.uuid), properties: item.properties,
                    value: nil, permissions: item.permissions)
                if let label = item.description {
                    characteristic.descriptors = [CBMutableDescriptor(type: CBUUID(string: "2901"), value: label)]
                }
                return characteristic
            }
            let accepted = await perform(event, service: service) { manager.add(service) }
            guard accepted, authorized(manager), services[spec.uuid] === service else {
                return fail("cannot add service")
            }
            for field in spec.fields {
                if field.properties.contains(.read), let data = field.initial, !data.isEmpty {
                    values[spec.uuid + "/" + field.uuid] = data
                }
            }
            return ok()
        case "removeBLEPeripheralService":
            guard let uuid = Spec.custom(params["serviceId"]), let service = services.removeValue(forKey: uuid) else {
                return fail("unknown service")
            }
            manager.remove(service)
            values = values.filter { !$0.key.hasPrefix(uuid + "/") }
            return ok()
        case "startBLEPeripheralAdvertising":
            guard let ad = Spec.Ad(params["advertiseRequest"], available: Set(services.keys)) else {
                return fail("invalid or unsupported advertising data")
            }
            let grant = UUID()
            reviewToken = grant
            defer { if reviewToken == grant { reviewToken = nil } }
            guard await review(ad.name, ad.services.joined(separator: "\n")), reviewToken == grant, authorized(manager)
            else {
                return fail("cancel")
            }
            broadcasts = Set(ad.services)
            let started = await perform(event) {
                manager.startAdvertising([
                    CBAdvertisementDataLocalNameKey: ad.name,
                    CBAdvertisementDataServiceUUIDsKey: ad.services.map { CBUUID(string: $0) },
                ])
            }
            guard started, authorized(manager), advertising, reviewToken == grant else {
                stop()
                return fail("cannot advertise")
            }
            deadline = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(300)) } catch { return }
                self?.close()
            }
            return ok()
        default: return fail("unavailable")
        }
    }

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        guard manager === peripheral else { return }
        switch peripheral.state {
        case .poweredOn:
            if operation?.event == "createBLEPeripheralServer" { finish(valid()) }
        case .unknown, .resetting:
            if operation?.event != "createBLEPeripheralServer" { close() }
        default: close()
        }
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard manager === peripheral, let active = operation?.service, active === service else { return }
        guard authorized(peripheral), error == nil else {
            finish(false)
            return
        }
        services[active.uuid.uuidString] = active
        finish(true)
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        guard manager === peripheral, operation?.event == "startBLEPeripheralAdvertising" else { return }
        guard authorized(peripheral), error == nil, !broadcasts.isEmpty else {
            finish(false)
            return
        }
        advertising = true
        indicator(true)
        finish(true)
    }

    private func path(_ characteristic: CBCharacteristic) -> String? {
        guard advertising, let service = characteristic.service, services[service.uuid.uuidString] === service,
            broadcasts.contains(service.uuid.uuidString)
        else { return nil }
        return service.uuid.uuidString + "/" + characteristic.uuid.uuidString
    }

    private func identifiers(_ field: CBCharacteristic) -> Input {
        ["serverId": id, "serviceId": field.service?.uuid.uuidString ?? "", "characteristicId": field.uuid.uuidString]
    }

    private func accept(_ request: CBATTRequest, manager: CBPeripheralManager, write: Bool) {
        let characteristic = request.characteristic
        guard authorized(manager), let key = path(characteristic), requests.count < 24,
            (0...512).contains(request.offset)
        else {
            manager.respond(to: request, withResult: .insufficientAuthorization)
            return
        }
        if write {
            guard request.offset == 0, let value = request.value, value.count <= 512,
                !characteristic.properties.intersection([.write, .writeWithoutResponse]).isEmpty
            else {
                manager.respond(to: request, withResult: .writeNotPermitted)
                return
            }
        } else if !characteristic.properties.contains(.read) {
            manager.respond(to: request, withResult: .readNotPermitted)
            return
        } else if let published = values[key] {
            // Only a value explicitly published as shared is reusable. A reply
            // scoped to a single central below must never become the next read.
            guard let data = Spec.readSlice(published, offset: request.offset) else {
                manager.respond(to: request, withResult: .invalidOffset)
                return
            }
            request.value = data
            manager.respond(to: request, withResult: .success)
            return
        }
        next += 1
        let callback = next
        let timer = Task { @MainActor [weak self] in
            do { try await Task.sleep(for: .seconds(5)) } catch { return }
            guard let self, let pending = self.requests.removeValue(forKey: callback),
                let current = self.manager, current.state == .poweredOn
            else { return }
            current.respond(to: pending.request, withResult: .unlikelyError)
        }
        requests[callback] = Pending(request: request, path: key, write: write, timer: timer)
        var body = identifiers(characteristic)
        body["callbackId"] = callback
        body["offset"] = request.offset
        if write { body["value"] = request.value?.base64EncodedString() }
        emit(write ? "onCharacteristicWriteRequest" : "onCharacteristicReadRequest", body)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard manager === peripheral else { return }
        accept(request, manager: peripheral, write: false)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        guard manager === peripheral, let first = requests.first else { return }
        // Core Bluetooth requires a single atomic reply for a batch. Do not
        // acknowledge some fragments while a JS handler is still deciding.
        guard requests.count == 1 else {
            peripheral.respond(to: first, withResult: .requestNotSupported)
            return
        }
        accept(first, manager: peripheral, write: true)
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic
    ) {
        guard authorized(peripheral), let key = path(characteristic), clients[key]?[central.identifier] == nil,
            (clients[key]?.count ?? 0) < 8
        else { return }
        clients[key, default: [:]][central.identifier] = central
        emit("onCharacteristicSubscribed", identifiers(characteristic))
    }

    func peripheralManager(
        _ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic
    ) {
        guard manager === peripheral, let key = path(characteristic),
            clients[key]?.removeValue(forKey: central.identifier) != nil
        else { return }
        if valid() { emit("onCharacteristicUnsubscribed", identifiers(characteristic)) }
    }

    private func write(_ input: Input, manager: CBPeripheralManager) -> Bool {
        guard let uuid = Spec.custom(input["serviceId"]), let field = Spec.custom(input["characteristicId"]),
            let characteristic = services[uuid]?.characteristics?.first(where: { $0.uuid.uuidString == field })
                as? CBMutableCharacteristic,
            let data = Spec.bytes(input["value"]), let notify = Spec.flag(input["needNotify"] ?? false)
        else { return false }
        let key = uuid + "/" + field
        let callback = input["callbackId"] as? Int
        if input["callbackId"] != nil {
            guard let callback, Spec.flag(input["callbackId"]) == nil, let pending = requests[callback],
                pending.path == key, pending.request.characteristic === characteristic,
                pending.write || pending.request.offset <= data.count
            else { return false }
        }
        if notify {
            guard advertising, broadcasts.contains(uuid), let connections = clients[key], !connections.isEmpty,
                connections.values.allSatisfy({ data.count <= $0.maximumUpdateValueLength }),
                manager.updateValue(data, for: characteristic, onSubscribedCentrals: Array(connections.values))
            else { return false }
        }
        if let callback, let pending = requests.removeValue(forKey: callback) {
            pending.timer.cancel()
            if !pending.write { pending.request.value = Data(data.dropFirst(pending.request.offset)) }
            manager.respond(to: pending.request, withResult: .success)
        }
        if callback == nil && !notify {
            guard characteristic.properties.contains(.read) else { return false }
            values[key] = data
        }
        return true
    }
}
#endif
