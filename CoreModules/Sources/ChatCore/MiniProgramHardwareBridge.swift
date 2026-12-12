import Foundation
import Network
#if canImport(CoreMotion)
import CoreMotion
#endif
#if canImport(CoreLocation)
import CoreLocation
#endif
#if canImport(LocalAuthentication)
import LocalAuthentication
#endif
#if canImport(CoreBluetooth)
import CoreBluetooth
#endif
#if canImport(Contacts)
import Contacts
#endif
#if canImport(EventKit)
import EventKit
#endif

/// Bridges Mini Program sensors (CoreMotion), biometrics (SOTER), BLE, contacts/calendar, and UDP/TCP/mDNS sockets.
@MainActor
public final class MiniProgramHardwareBridge: NSObject {
    private let onServiceEvent: (_ event: String, _ payload: [String: Any]) -> Void
    private var isTornDown = false

    #if canImport(CoreMotion) && os(iOS)
    private let motionManager = CMMotionManager()
    #endif
    #if canImport(CoreLocation) && os(iOS)
    private var compassManager: CLLocationManager?
    #endif
    #if canImport(CoreBluetooth)
    private var bleCentral: CBCentralManager?
    private var bleDelegate: BLEDelegateProxy?
    private var discoveredPeripherals: [String: [String: Any]] = [:]
    #endif

    private var udpSockets: [Int: NWConnection] = [:]
    private var tcpSockets: [Int: NWConnection] = [:]
    private var nextSocketId = 1
    private var mdnsBrowser: NWBrowser?

    public init(onServiceEvent: @escaping (_ event: String, _ payload: [String: Any]) -> Void) {
        self.onServiceEvent = onServiceEvent
        super.init()
    }

    public func teardown() {
        isTornDown = true
        #if canImport(CoreMotion) && os(iOS)
        motionManager.stopAccelerometerUpdates()
        motionManager.stopGyroUpdates()
        motionManager.stopDeviceMotionUpdates()
        motionManager.stopMagnetometerUpdates()
        #endif
        #if canImport(CoreLocation) && os(iOS)
        compassManager?.stopUpdatingHeading()
        compassManager = nil
        #endif
        #if canImport(CoreBluetooth)
        bleCentral?.stopScan()
        bleCentral = nil
        bleDelegate = nil
        discoveredPeripherals.removeAll()
        #endif
        for (_, conn) in udpSockets { conn.cancel() }
        udpSockets.removeAll()
        for (_, conn) in tcpSockets { conn.cancel() }
        tcpSockets.removeAll()
        mdnsBrowser?.cancel()
        mdnsBrowser = nil
    }

    // MARK: - CoreMotion Sensors

    public func setAccelerometer(enable: Bool, interval: String) -> [String: Any] {
        #if canImport(CoreMotion) && os(iOS)
        guard motionManager.isAccelerometerAvailable else {
            return ["errMsg": "enableAccelerometer:fail unavailable"]
        }
        if enable {
            motionManager.accelerometerUpdateInterval = Self.intervalSeconds(interval)
            motionManager.startAccelerometerUpdates(to: .main) { [weak self] data, _ in
                guard let self, let d = data, !self.isTornDown else { return }
                self.onServiceEvent("onAccelerometerChange", [
                    "x": d.acceleration.x,
                    "y": d.acceleration.y,
                    "z": d.acceleration.z
                ])
            }
        } else {
            motionManager.stopAccelerometerUpdates()
        }
        #endif
        return ["errMsg": "enableAccelerometer:ok"]
    }

    public func setGyroscope(enable: Bool, interval: String) -> [String: Any] {
        #if canImport(CoreMotion) && os(iOS)
        guard motionManager.isGyroAvailable else {
            return ["errMsg": "enableGyroscope:fail unavailable"]
        }
        if enable {
            motionManager.gyroUpdateInterval = Self.intervalSeconds(interval)
            motionManager.startGyroUpdates(to: .main) { [weak self] data, _ in
                guard let self, let d = data, !self.isTornDown else { return }
                self.onServiceEvent("onGyroscopeChange", [
                    "x": d.rotationRate.x,
                    "y": d.rotationRate.y,
                    "z": d.rotationRate.z
                ])
            }
        } else {
            motionManager.stopGyroUpdates()
        }
        #endif
        return ["errMsg": "enableGyroscope:ok"]
    }

    public func setDeviceMotion(enable: Bool, interval: String) -> [String: Any] {
        #if canImport(CoreMotion) && os(iOS)
        guard motionManager.isDeviceMotionAvailable else {
            return ["errMsg": "enableDeviceMotionChange:fail unavailable"]
        }
        if enable {
            motionManager.deviceMotionUpdateInterval = Self.intervalSeconds(interval)
            motionManager.startDeviceMotionUpdates(to: .main) { [weak self] data, _ in
                guard let self, let d = data, !self.isTornDown else { return }
                self.onServiceEvent("onDeviceMotionChange", [
                    "alpha": d.attitude.yaw * 180.0 / .pi,
                    "beta": d.attitude.pitch * 180.0 / .pi,
                    "gamma": d.attitude.roll * 180.0 / .pi
                ])
            }
        } else {
            motionManager.stopDeviceMotionUpdates()
        }
        #endif
        return ["errMsg": "enableDeviceMotionChange:ok"]
    }

    public func setCompass(enable: Bool) -> [String: Any] {
        #if canImport(CoreLocation) && os(iOS)
        if enable {
            if compassManager == nil {
                let mgr = CLLocationManager()
                mgr.delegate = self
                compassManager = mgr
            }
            compassManager?.startUpdatingHeading()
        } else {
            compassManager?.stopUpdatingHeading()
        }
        #endif
        return ["errMsg": "enableCompass:ok"]
    }

    private static func intervalSeconds(_ name: String) -> TimeInterval {
        switch name.lowercased() {
        case "game": return 0.02
        case "ui": return 0.06
        default: return 0.2
        }
    }

    // MARK: - Biometrics / SOTER

    public func supportSoterModes() -> [String] {
        #if canImport(LocalAuthentication)
        let ctx = LAContext()
        var err: NSError?
        if ctx.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &err) {
            switch ctx.biometryType {
            case .faceID: return ["facial"]
            case .touchID: return ["fingerPrint"]
            default: return ["fingerPrint"]
            }
        }
        #endif
        return []
    }

    public func startSoterAuth(challenge: String, authContent: String) async -> [String: Any] {
        #if canImport(LocalAuthentication)
        let ctx = LAContext()
        var err: NSError?
        guard ctx.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &err) else {
            return ["errMsg": "startSoterAuthentication:fail not supported", "errCode": 90001]
        }
        let reason = authContent.isEmpty ? "请验证身份以继续" : authContent
        do {
            let ok = try await ctx.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason)
            if ok {
                let mode = ctx.biometryType == .faceID ? "facial" : "fingerPrint"
                return [
                    "errMsg": "startSoterAuthentication:ok",
                    "authMode": mode,
                    "resultJSON": #"{"challenge":"\#(challenge)","authMode":"\#(mode)"}"#,
                    "resultJSONSignature": ""
                ]
            }
            return ["errMsg": "startSoterAuthentication:fail cancel", "errCode": 90008]
        } catch {
            return ["errMsg": "startSoterAuthentication:fail \(error.localizedDescription)", "errCode": 90009]
        }
        #else
        return ["errMsg": "startSoterAuthentication:fail unsupported", "errCode": 90001]
        #endif
    }

    // MARK: - BLE Bluetooth

    #if canImport(CoreBluetooth)
    private final class BLEDelegateProxy: NSObject, CBCentralManagerDelegate {
        weak var owner: MiniProgramHardwareBridge?
        init(owner: MiniProgramHardwareBridge) { self.owner = owner }

        func centralManagerDidUpdateState(_ central: CBCentralManager) {
            let available = central.state == .poweredOn
            Task { @MainActor [weak owner] in
                guard let owner, !owner.isTornDown else { return }
                owner.onServiceEvent("onBluetoothAdapterStateChange", [
                    "available": available,
                    "discovering": central.isScanning
                ])
            }
        }

        func centralManager(
            _ central: CBCentralManager,
            didDiscover peripheral: CBPeripheral,
            advertisementData: [String: Any],
            rssi RSSI: NSNumber
        ) {
            let devId = peripheral.identifier.uuidString
            let name = peripheral.name ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String) ?? ""
            let dev: [String: Any] = [
                "deviceId": devId,
                "name": name,
                "localName": name,
                "RSSI": RSSI.intValue
            ]
            Task { @MainActor [weak owner] in
                guard let owner, !owner.isTornDown else { return }
                owner.discoveredPeripherals[devId] = dev
                owner.onServiceEvent("onBluetoothDeviceFound", ["devices": [dev]])
            }
        }
    }
    #endif

    public func openBluetoothAdapter() -> [String: Any] {
        #if canImport(CoreBluetooth)
        if bleCentral == nil {
            let proxy = BLEDelegateProxy(owner: self)
            bleDelegate = proxy
            bleCentral = CBCentralManager(delegate: proxy, queue: nil)
        }
        #endif
        return ["errMsg": "openBluetoothAdapter:ok"]
    }

    public func closeBluetoothAdapter() -> [String: Any] {
        #if canImport(CoreBluetooth)
        bleCentral?.stopScan()
        bleCentral = nil
        bleDelegate = nil
        discoveredPeripherals.removeAll()
        #endif
        return ["errMsg": "closeBluetoothAdapter:ok"]
    }

    public func getBluetoothAdapterState() -> [String: Any] {
        #if canImport(CoreBluetooth)
        let available = bleCentral?.state == .poweredOn
        let discovering = bleCentral?.isScanning ?? false
        return ["errMsg": "getBluetoothAdapterState:ok", "available": available, "discovering": discovering]
        #else
        return ["errMsg": "getBluetoothAdapterState:ok", "available": false, "discovering": false]
        #endif
    }

    public func startBluetoothDevicesDiscovery() -> [String: Any] {
        #if canImport(CoreBluetooth)
        guard let bleCentral, bleCentral.state == .poweredOn else {
            return ["errMsg": "startBluetoothDevicesDiscovery:fail not available", "errCode": 10001]
        }
        bleCentral.scanForPeripherals(withServices: nil, options: [CBCentralManagerScanOptionAllowDuplicatesKey: false])
        #endif
        return ["errMsg": "startBluetoothDevicesDiscovery:ok"]
    }

    public func stopBluetoothDevicesDiscovery() -> [String: Any] {
        #if canImport(CoreBluetooth)
        bleCentral?.stopScan()
        #endif
        return ["errMsg": "stopBluetoothDevicesDiscovery:ok"]
    }

    public func getBluetoothDevices() -> [String: Any] {
        #if canImport(CoreBluetooth)
        return ["errMsg": "getBluetoothDevices:ok", "devices": Array(discoveredPeripherals.values)]
        #else
        return ["errMsg": "getBluetoothDevices:ok", "devices": []]
        #endif
    }

    // MARK: - Contacts & Calendar

    public func addPhoneContact(params: [String: Any]) async -> [String: Any] {
        #if canImport(Contacts)
        let store = CNContactStore()
        do {
            let granted = try await store.requestAccess(for: .contacts)
            guard granted else { return ["errMsg": "addPhoneContact:fail auth deny"] }
            let contact = CNMutableContact()
            contact.givenName = params["firstName"] as? String ?? ""
            contact.familyName = params["lastName"] as? String ?? ""
            contact.middleName = params["middleName"] as? String ?? ""
            contact.organizationName = params["organization"] as? String ?? ""
            contact.jobTitle = params["title"] as? String ?? ""
            if let mobile = params["mobilePhoneNumber"] as? String, !mobile.isEmpty {
                contact.phoneNumbers.append(CNLabeledValue(label: CNLabelPhoneNumberMobile, value: CNPhoneNumber(stringValue: mobile)))
            }
            if let email = params["email"] as? String, !email.isEmpty {
                contact.emailAddresses.append(CNLabeledValue(label: CNLabelWork, value: email as NSString))
            }
            let req = CNSaveRequest()
            req.add(contact, toContainerWithIdentifier: nil)
            try store.execute(req)
            return ["errMsg": "addPhoneContact:ok"]
        } catch {
            return ["errMsg": "addPhoneContact:fail \(error.localizedDescription)"]
        }
        #else
        return ["errMsg": "addPhoneContact:fail unsupported"]
        #endif
    }

    public func addPhoneCalendar(params: [String: Any]) async -> [String: Any] {
        #if canImport(EventKit)
        let store = EKEventStore()
        do {
            let granted = try await store.requestWriteOnlyAccessToEvents()
            guard granted else { return ["errMsg": "addPhoneCalendar:fail auth deny"] }
            let ev = EKEvent(eventStore: store)
            ev.title = params["title"] as? String ?? "日程"
            let startTs = params["startTime"] as? Double ?? Date().timeIntervalSince1970
            let endTs = params["endTime"] as? Double ?? (startTs + 3600)
            ev.startDate = Date(timeIntervalSince1970: startTs > 1e12 ? startTs / 1000.0 : startTs)
            ev.endDate = Date(timeIntervalSince1970: endTs > 1e12 ? endTs / 1000.0 : endTs)
            ev.notes = params["description"] as? String
            ev.location = params["location"] as? String
            ev.calendar = store.defaultCalendarForNewEvents
            try store.save(ev, span: .thisEvent)
            return ["errMsg": "addPhoneCalendar:ok"]
        } catch {
            return ["errMsg": "addPhoneCalendar:fail \(error.localizedDescription)"]
        }
        #else
        return ["errMsg": "addPhoneCalendar:fail unsupported"]
        #endif
    }

    // MARK: - UDP / TCP / mDNS Sockets

    public func createSocket(isUDP: Bool) -> Int {
        let id = nextSocketId
        nextSocketId += 1
        _ = isUDP
        return id
    }

    public func operateUDPSocket(socketId: Int, operation: String, params: [String: Any]) -> [String: Any] {
        switch operation.lowercased() {
        case "send":
            guard let host = params["address"] as? String,
                  let portVal = params["port"] as? Int,
                  let port = NWEndpoint.Port(rawValue: UInt16(max(1, min(65535, portVal)))) else {
                return ["errMsg": "operateUDPSocket:fail invalid endpoint"]
            }
            let conn = udpSockets[socketId] ?? {
                let c = NWConnection(host: NWEndpoint.Host(host), port: port, using: .udp)
                c.start(queue: .global())
                udpSockets[socketId] = c
                return c
            }()
            let msgData: Data
            if let str = params["message"] as? String {
                msgData = Data(str.utf8)
            } else if let b64 = params["base64"] as? String, let d = Data(base64Encoded: b64) {
                msgData = d
            } else {
                msgData = Data()
            }
            conn.send(content: msgData, completion: .contentProcessed { _ in })
            return ["errMsg": "operateUDPSocket:ok"]
        case "close":
            udpSockets.removeValue(forKey: socketId)?.cancel()
            return ["errMsg": "operateUDPSocket:ok"]
        default:
            return ["errMsg": "operateUDPSocket:ok"]
        }
    }

    public func operateTCPSocket(socketId: Int, operation: String, params: [String: Any]) -> [String: Any] {
        switch operation.lowercased() {
        case "connect":
            guard let host = params["address"] as? String,
                  let portVal = params["port"] as? Int,
                  let port = NWEndpoint.Port(rawValue: UInt16(max(1, min(65535, portVal)))) else {
                return ["errMsg": "operateTCPSocket:fail invalid endpoint"]
            }
            let conn = NWConnection(host: NWEndpoint.Host(host), port: port, using: .tcp)
            tcpSockets[socketId] = conn
            conn.stateUpdateHandler = { [weak self] state in
                Task { @MainActor [weak self] in
                    guard let self, !self.isTornDown else { return }
                    if case .ready = state {
                        self.onServiceEvent("onTCPSocketConnect", ["socketId": socketId])
                    } else if case .failed(let err) = state {
                        self.onServiceEvent("onTCPSocketError", ["socketId": socketId, "errMsg": err.localizedDescription])
                    }
                }
            }
            conn.start(queue: .global())
            return ["errMsg": "operateTCPSocket:ok"]
        case "write":
            if let conn = tcpSockets[socketId], let str = params["message"] as? String {
                conn.send(content: Data(str.utf8), completion: .contentProcessed { _ in })
            }
            return ["errMsg": "operateTCPSocket:ok"]
        case "close":
            tcpSockets.removeValue(forKey: socketId)?.cancel()
            return ["errMsg": "operateTCPSocket:ok"]
        default:
            return ["errMsg": "operateTCPSocket:ok"]
        }
    }

    public func startLocalServiceDiscovery(serviceType: String) -> [String: Any] {
        mdnsBrowser?.cancel()
        let desc = NWBrowser.Descriptor.bonjour(type: serviceType, domain: nil)
        let browser = NWBrowser(for: desc, using: .tcp)
        mdnsBrowser = browser
        browser.browseResultsChangedHandler = { [weak self] results, _ in
            Task { @MainActor [weak self] in
                guard let self, !self.isTornDown else { return }
                for r in results {
                    if case .service(let name, let type, _, _) = r.endpoint {
                        self.onServiceEvent("onLocalServiceFound", [
                            "serviceName": name,
                            "serviceType": type
                        ])
                    }
                }
            }
        }
        browser.start(queue: .global())
        return ["errMsg": "startLocalServiceDiscovery:ok"]
    }

    public func stopLocalServiceDiscovery() -> [String: Any] {
        mdnsBrowser?.cancel()
        mdnsBrowser = nil
        return ["errMsg": "stopLocalServiceDiscovery:ok"]
    }
}

#if canImport(CoreLocation) && os(iOS)
extension MiniProgramHardwareBridge: CLLocationManagerDelegate {
    nonisolated public func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let deg = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        let acc = newHeading.headingAccuracy
        Task { @MainActor [weak self] in
            guard let self, !self.isTornDown else { return }
            self.onServiceEvent("onCompassChange", [
                "direction": deg,
                "accuracy": acc
            ])
        }
    }
}
#endif
