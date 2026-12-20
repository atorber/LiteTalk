import Foundation

#if canImport(CoreBluetooth)
import CoreBluetooth

/// A central is scoped to one Mini Program session. Only peripherals observed
/// during its own scan and explicitly approved by the host can be connected.
@MainActor
final class MiniProgramBluetooth: NSObject, @preconcurrency CBCentralManagerDelegate,
    @preconcurrency CBPeripheralDelegate
{
    typealias Result = [String: Any]
    typealias Review = @MainActor (_ title: String, _ message: String) async -> Bool
    private let emit: (String, Result) -> Void
    private var central: CBCentralManager?
    private var known: [UUID: CBPeripheral] = [:]
    private var descriptions: [UUID: Result] = [:]
    private var connected = Set<UUID>()
    private var closing = Set<UUID>()
    private var generation = 0
    private var reviewing = false

    private enum Action: Equatable {
        case connect, disconnect, services, rssi
        case characteristics(ObjectIdentifier)
        case read(ObjectIdentifier)
        case write(ObjectIdentifier)
        case notify(ObjectIdentifier, Bool)
    }
    private struct Pending {
        let event: String
        let action: Action
        let token: UUID
        let continuation: CheckedContinuation<Result, Never>
        let timer: Task<Void, Never>
    }
    private var operations: [UUID: Pending] = [:]
    init(emit: @escaping (String, Result) -> Void) { self.emit = emit }

    static func failure(_ event: String, _ message: String, _ code: Int = 10008) -> Result {
        ["errMsg": "\(event):fail \(message)", "errCode": code]
    }
    private static func ok(_ event: String, _ values: Result = [:]) -> Result {
        values.merging(["errMsg": "\(event):ok", "errCode": 0]) { _, new in new }
    }

    static func normalizedUUID(_ raw: Any?) -> String? {
        guard let raw = raw as? String, [4, 8, 36].contains(raw.utf8.count) else { return nil }
        if raw.count == 36 { return UUID(uuidString: raw)?.uuidString }
        guard raw.count == 4 || raw.count == 8,
            raw.utf8.allSatisfy({
                (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0)
            })
        else { return nil }
        return (raw.count == 4 ? "0000" : "") + raw.uppercased() + "-0000-1000-8000-00805F9B34FB"
    }

    static func serviceFilters(_ raw: Any?) -> [String]? {
        guard let raw else { return [] }
        guard let filters = raw as? [String], filters.count <= 64 else { return nil }
        let result = filters.compactMap { normalizedUUID($0) }
        return result.count == filters.count ? result : nil
    }

    // iOS exposes the per-mode maximum value length, not the negotiated ATT
    // packet size. Do not invent a header size or a fixed link MTU.
    static func writeMode(_ raw: Any?) -> CBCharacteristicWriteType? {
        switch (raw ?? "write") as? String {
        case "write": return .withResponse
        case "writeNoResponse": return .withoutResponse
        default: return nil
        }
    }

    static func writeLimit(_ raw: Any?, maximum: (CBCharacteristicWriteType) -> Int) -> Result {
        guard let type = writeMode(raw) else { return failure("getBLEMTU", "invalid write type", 10007) }
        let bytes = maximum(type)
        guard bytes > 0 else { return failure("getBLEMTU", "write limit unavailable", 10007) }
        return ok("getBLEMTU", ["mtu": bytes, "maximumWriteValueLength": bytes])
    }

    static func writePayload(_ params: Result) -> Data? {
        guard writeMode(params["writeType"]) != nil else { return nil }
        let buffers = params["__nativeBuffers__"] as? [[String: Any]]
        guard
            let text = params["value"] as? String ?? buffers?.first(where: { $0["key"] as? String == "value" })?[
                "base64"] as? String,
            text.utf8.count <= 1024, let value = Data(base64Encoded: text), !value.isEmpty, value.count <= 512
        else { return nil }
        return value
    }

    private static func full(_ uuid: CBUUID) -> String {
        normalizedUUID(uuid.uuidString) ?? uuid.uuidString.uppercased()
    }

    var powered: Bool? {
        guard let state = central?.state, state != .unknown, state != .resetting else { return nil }
        return state == .poweredOn
    }

    func open() async -> Result {
        if central == nil {
            central = CBCentralManager(
                delegate: self, queue: .main, options: [CBCentralManagerOptionShowPowerAlertKey: false])
        }
        let stamp = generation
        for _ in 0..<60 where powered == nil && central != nil && stamp == generation {
            if Task.isCancelled { break }
            try? await Task.sleep(for: .milliseconds(50))
        }
        guard !Task.isCancelled, stamp == generation, powered == true else {
            return Self.failure("openBluetoothAdapter", "not available", 10001)
        }
        return Self.ok("openBluetoothAdapter")
    }

    func close() -> Result {
        suspend()
        central?.delegate = nil
        central = nil
        return Self.ok("closeBluetoothAdapter")
    }

    func suspend() {
        generation &+= 1
        if central?.isScanning == true { central?.stopScan() }
        let disconnected = connected
        for (id, peripheral) in known {
            peripheral.delegate = nil
            if peripheral.state != .disconnected { central?.cancelPeripheralConnection(peripheral) }
            cancel(id, "session suspended", 10006)
        }
        known.removeAll()
        descriptions.removeAll()
        connected.removeAll()
        closing.removeAll()
        for id in disconnected {
            emit("onBLEConnectionStateChanged", ["deviceId": id.uuidString, "connected": false])
        }
    }

    func adapterState() -> Result {
        guard let central else { return Self.failure("getBluetoothAdapterState", "not initialized", 10000) }
        return Self.ok("getBluetoothAdapterState", ["available": powered == true, "discovering": central.isScanning])
    }

    func start(_ params: Result) -> Result {
        let event = "startBluetoothDevicesDiscovery"
        guard let central, powered == true else { return Self.failure(event, "not available", 10001) }
        guard let services = Self.serviceFilters(params["services"]) else {
            return Self.failure(event, "invalid service UUID")
        }
        let uuids = services.map { CBUUID(string: $0) }
        let duplicates = params["allowDuplicatesKey"] as? Bool == true
        central.scanForPeripherals(
            withServices: uuids.isEmpty ? nil : uuids,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: duplicates])
        return Self.ok(event)
    }

    func stop() -> Result {
        guard let central else { return Self.failure("stopBluetoothDevicesDiscovery", "not initialized", 10000) }
        central.stopScan()
        return Self.ok("stopBluetoothDevicesDiscovery")
    }

    func devices() -> Result {
        guard powered == true else { return Self.failure("getBluetoothDevices", "not available", 10001) }
        return Self.ok("getBluetoothDevices", ["devices": Array(descriptions.values)])
    }

    private func execute(
        _ event: String, peripheral: CBPeripheral, action: Action, timeout: Int = 10_000,
        start: () -> Void
    ) async -> Result {
        let id = peripheral.identifier
        guard operations[id] == nil, !Task.isCancelled else { return Self.failure(event, "device busy") }
        let token = UUID()
        return await withTaskCancellationHandler(
            operation: {
                await withCheckedContinuation { continuation in
                    let timer = Task { [weak self] in
                        do { try await Task.sleep(for: .milliseconds(min(60_000, max(500, timeout)))) } catch { return }
                        self?.timeout(id, token)
                    }
                    operations[id] = .init(
                        event: event, action: action, token: token, continuation: continuation, timer: timer)
                    start()
                }
            }, onCancel: { [weak self] in Task { @MainActor in self?.timeout(id, token) } })
    }

    private func timeout(_ id: UUID, _ token: UUID) {
        guard operations[id]?.token == token else { return }
        // Do not reuse a pending slot for a late callback or retry a write.
        closing.insert(id)
        cancel(id, "operation timed out or cancelled; check device state", 10012)
        if let peripheral = known[id] {
            if peripheral.state == .disconnected {
                disconnected(peripheral)
            } else {
                central?.cancelPeripheralConnection(peripheral)
            }
        }
    }

    private func cancel(_ id: UUID, _ reason: String, _ code: Int) {
        guard let pending = operations.removeValue(forKey: id) else { return }
        pending.timer.cancel()
        pending.continuation.resume(returning: Self.failure(pending.event, reason, code))
    }

    private func finish(_ peripheral: CBPeripheral, _ action: Action, _ error: Error?, _ values: Result = [:]) {
        let id = peripheral.identifier
        guard known[id] === peripheral, let op = operations[id], op.action == action else { return }
        operations.removeValue(forKey: id)
        op.timer.cancel()
        op.continuation.resume(
            returning: error == nil ? Self.ok(op.event, values) : Self.failure(op.event, "device operation failed"))
    }

    private func review(_ device: CBPeripheral, title: String, detail: String, ask: Review) async -> Bool {
        guard !reviewing, !Task.isCancelled else { return false }
        reviewing = true
        defer { reviewing = false }
        let stamp = generation
        let id = device.identifier
        let name = (descriptions[id]?["name"] as? String ?? "").unicodeScalars
            .filter { !CharacterSet.controlCharacters.contains($0) && !$0.properties.isBidiControl }.prefix(50)
        let display = String(String.UnicodeScalarView(name))
        let allowed = await ask(title, "\(display.isEmpty ? "蓝牙设备" : display)（\(id.uuidString.suffix(8))）\n\(detail)")
        return allowed && stamp == generation && powered == true && !Task.isCancelled && known[id] === device
            && !closing.contains(id) && operations[id] == nil
    }

    func request(_ event: String, params: Result, ask: Review) async -> Result {
        guard let central else { return Self.failure(event, "not initialized", 10000) }
        guard powered == true else { return Self.failure(event, "not available", 10001) }
        if event == "getConnectedBluetoothDevices" {
            guard let filters = Self.serviceFilters(params["services"]) else {
                return Self.failure(event, "invalid services")
            }
            let devices = connected.compactMap { id -> Result? in
                guard let p = known[id], p.state == .connected else { return nil }
                let available =
                    (p.services ?? []).map { Self.full($0.uuid) }
                    + (descriptions[id]?["advertisServiceUUIDs"] as? [String] ?? [])
                return filters.isEmpty || !Set(available).isDisjoint(with: filters) ? descriptions[id] : nil
            }
            return Self.ok(event, ["devices": devices])
        }
        guard let raw = params["deviceId"] as? String, let id = UUID(uuidString: raw), let p = known[id] else {
            return Self.failure(event, "device not found", 10002)
        }
        if event == "closeBLEConnection" {
            if p.state == .disconnected {
                disconnected(p)
                return Self.ok(event)
            }
            guard !closing.contains(id) else { return Self.failure(event, "device busy") }
            cancel(id, "connection closed", 10006)
            closing.insert(id)
            return await execute(event, peripheral: p, action: .disconnect) { central.cancelPeripheralConnection(p) }
        }
        guard !closing.contains(id), operations[id] == nil else { return Self.failure(event, "device busy") }
        if event == "createBLEConnection" {
            if connected.contains(id), p.state == .connected { return Self.ok(event) }
            guard connected.count < 8, p.state == .disconnected,
                await review(p, title: "连接蓝牙设备", detail: "只在此小程序前台运行时保持连接。", ask: ask),
                p.state == .disconnected
            else { return Self.failure(event, "cancel or unavailable", 10003) }
            p.delegate = self
            return await execute(event, peripheral: p, action: .connect, timeout: params["timeout"] as? Int ?? 10_000) {
                central.connect(p, options: nil)
            }
        }
        guard connected.contains(id), p.state == .connected else { return Self.failure(event, "not connected", 10006) }
        switch event {
        case "getBLEDeviceRSSI":
            return await execute(event, peripheral: p, action: .rssi) { p.readRSSI() }
        case "getBLEDeviceServices":
            return await execute(event, peripheral: p, action: .services) { p.discoverServices(nil) }
        case "getBLEMTU":
            return Self.writeLimit(params["writeType"]) { p.maximumWriteValueLength(for: $0) }
        default: break
        }
        guard let serviceId = Self.normalizedUUID(params["serviceId"]),
            let service = p.services?.first(where: { Self.full($0.uuid) == serviceId })
        else {
            return Self.failure(event, "no service", 10004)
        }
        if event == "getBLEDeviceCharacteristics" {
            return await execute(event, peripheral: p, action: .characteristics(ObjectIdentifier(service))) {
                p.discoverCharacteristics(nil, for: service)
            }
        }
        guard let cid = Self.normalizedUUID(params["characteristicId"]),
            let characteristic = service.characteristics?.first(where: { Self.full($0.uuid) == cid })
        else {
            return Self.failure(event, "no characteristic", 10005)
        }
        let key = ObjectIdentifier(characteristic)
        let properties = characteristic.properties
        switch event {
        case "readBLECharacteristicValue" where properties.contains(.read):
            return await execute(event, peripheral: p, action: .read(key)) { p.readValue(for: characteristic) }
        case "notifyBLECharacteristicValueChanged", "notifyBLECharacteristicValueChange":
            guard let enabled = params["state"] as? Bool,
                properties.contains(.notify) || properties.contains(.indicate)
            else {
                return Self.failure(event, "notify not supported", 10007)
            }
            return await execute(event, peripheral: p, action: .notify(key, enabled)) {
                p.setNotifyValue(enabled, for: characteristic)
            }
        case "writeBLECharacteristicValue":
            guard let value = Self.writePayload(params) else { return Self.failure(event, "invalid value") }
            let mode = params["writeType"] as? String ?? (properties.contains(.write) ? "write" : "writeNoResponse")
            guard let type = Self.writeMode(mode),
                properties.contains(type == .withResponse ? .write : .writeWithoutResponse),
                value.count <= p.maximumWriteValueLength(for: type)
            else {
                return Self.failure(event, "unsupported write or data too large", 10007)
            }
            let detail =
                "写入 \(value.count) 字节\n服务：\(serviceId)\n特征：\(cid)" + (type == .withoutResponse ? "\n此模式不提供设备签收回执。" : "")
            guard await review(p, title: "确认向蓝牙设备写入", detail: detail, ask: ask),
                p.state == .connected, connected.contains(id), characteristic.service === service,
                p.services?.contains(where: { $0 === service }) == true,
                value.count <= p.maximumWriteValueLength(for: type),
                service.characteristics?.contains(where: { $0 === characteristic }) == true
            else {
                return Self.failure(event, "cancel or disconnected")
            }
            if type == .withoutResponse {
                guard p.canSendWriteWithoutResponse else { return Self.failure(event, "device busy") }
                p.writeValue(value, for: characteristic, type: type)
                return Self.ok(event, ["queued": true, "confirmed": false])
            }
            return await execute(event, peripheral: p, action: .write(key)) {
                p.writeValue(value, for: characteristic, type: type)
            }
        default: return Self.failure(event, "operation not supported", 10007)
        }
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard self.central === central else { return }
        if central.state != .poweredOn { suspend() }
        emit(
            "onBluetoothAdapterStateChange",
            ["available": central.state == .poweredOn, "discovering": central.isScanning])
    }

    func centralManager(
        _ central: CBCentralManager, didDiscover p: CBPeripheral, advertisementData ad: Result, rssi RSSI: NSNumber
    ) {
        let id = p.identifier
        guard self.central === central, central.isScanning, central.state == .poweredOn,
            known.count < 256 || known[id] != nil, known[id] == nil || known[id] === p
        else { return }
        let name = ad[CBAdvertisementDataLocalNameKey] as? String ?? p.name ?? ""
        var values: Result = [
            "deviceId": id.uuidString, "name": p.name ?? name, "localName": name, "RSSI": RSSI.intValue,
            "advertisServiceUUIDs": (ad[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID] ?? []).map(Self.full),
        ]
        if let flag = ad[CBAdvertisementDataIsConnectable] as? Bool { values["connectable"] = flag }
        if let data = ad[CBAdvertisementDataManufacturerDataKey] as? Data {
            values["advertisData"] = data.base64EncodedString()
        }
        if let pairs = ad[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data] {
            var serviceData: [String: String] = [:]
            for (key, value) in pairs { serviceData[Self.full(key)] = value.base64EncodedString() }
            values["serviceData"] = serviceData
        }
        known[id] = p
        descriptions[id] = values
        emit("onBluetoothDeviceFound", ["devices": [values]])
    }

    func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        let id = p.identifier
        guard self.central === central, known[id] === p else { return }
        guard operations[id]?.action == .connect, !closing.contains(id) else {
            central.cancelPeripheralConnection(p)
            return
        }
        connected.insert(id)
        finish(p, .connect, nil)
        emit("onBLEConnectionStateChanged", ["deviceId": id.uuidString, "connected": true])
    }

    func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        guard self.central === central, known[p.identifier] === p else { return }
        if operations[p.identifier]?.action == .connect { cancel(p.identifier, "connection failed", 10003) }
        disconnected(p)
    }

    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        guard self.central === central, known[p.identifier] === p else { return }
        disconnected(p)
    }

    private func disconnected(_ p: CBPeripheral) {
        let id = p.identifier
        p.delegate = nil
        closing.remove(id)
        finish(p, .disconnect, nil)
        cancel(id, "connection lost", 10006)
        if connected.remove(id) != nil {
            emit("onBLEConnectionStateChanged", ["deviceId": id.uuidString, "connected": false])
        }
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        let services = (peripheral.services ?? []).map {
            ["uuid": Self.full($0.uuid), "isPrimary": $0.isPrimary] as Result
        }
        finish(peripheral, .services, error, ["services": services])
    }

    func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        let rows = (service.characteristics ?? []).map { item -> Result in
            let props = item.properties
            return [
                "uuid": Self.full(item.uuid),
                "properties": [
                    "read": props.contains(.read),
                    "write": props.contains(.write) || props.contains(.writeWithoutResponse),
                    "notify": props.contains(.notify), "indicate": props.contains(.indicate),
                    "writeNoResponse": props.contains(.writeWithoutResponse), "writeDefault": props.contains(.write),
                ],
            ]
        }
        finish(peripheral, .characteristics(ObjectIdentifier(service)), error, ["characteristics": rows])
    }

    func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: Error?) {
        finish(peripheral, .rssi, error, ["RSSI": RSSI.intValue])
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor c: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        guard case .notify(let key, let enabled) = operations[id]?.action, key == ObjectIdentifier(c) else { return }
        guard error == nil, c.isNotifying == enabled else {
            cancel(id, "notification state failed", 10008)
            return
        }
        finish(peripheral, .notify(key, enabled), nil)
    }

    func peripheral(_ peripheral: CBPeripheral, didWriteValueFor c: CBCharacteristic, error: Error?) {
        finish(peripheral, .write(ObjectIdentifier(c)), error, ["confirmed": error == nil])
    }

    func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
        let id = peripheral.identifier
        let key = ObjectIdentifier(c)
        guard known[id] === peripheral, connected.contains(id), !closing.contains(id),
            c.isNotifying || operations[id]?.action == .read(key)
        else { return }
        guard error == nil, let value = c.value, let service = c.service else {
            if operations[id]?.action == .read(key) { cancel(id, "read failed", 10008) }
            return
        }
        finish(peripheral, .read(key), nil)
        emit(
            "onBLECharacteristicValueChange",
            [
                "deviceId": id.uuidString, "serviceId": Self.full(service.uuid),
                "characteristicId": Self.full(c.uuid), "value": value.base64EncodedString(),
            ])
    }
}
#endif
