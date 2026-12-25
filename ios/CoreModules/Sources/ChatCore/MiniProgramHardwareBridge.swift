import Foundation
import Network
#if canImport(CoreMotion)
import CoreMotion
#endif
#if canImport(CoreLocation)
import CoreLocation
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
    private var listeningCompass = false
    #endif
    private lazy var bluetooth = MiniProgramBluetooth { [weak self] event, payload in
        guard let self, !self.isTornDown else { return }
        self.onServiceEvent(event, payload)
    }

    private var udpSockets: [Int: NWConnection] = [:]
    private var tcpSockets: [Int: NWConnection] = [:]
    private var nextSocketId = 1
    private var allocatedTCP = Set<Int>()
    private var allocatedUDP = Set<Int>()
    private var readyTCP = Set<Int>()
    private let network: MiniProgramNetworkPolicy
    private var mdnsBrowser: NWBrowser?
    private var discoveryDeadline: Task<Void,Never>?
    private var announcedServices: Set<NWEndpoint> = []

    public init(metadata: MiniProgramMetadata = .init(),
                onServiceEvent: @escaping (_ event: String, _ payload: [String: Any]) -> Void) {
        self.network = MiniProgramNetworkPolicy(metadata)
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
        listeningCompass = false
        compassManager?.stopUpdatingHeading()
        compassManager = nil
        #endif
        _ = bluetooth.close()
        for (_, conn) in udpSockets { conn.cancel() }
        udpSockets.removeAll()
        for (_, conn) in tcpSockets { conn.cancel() }
        tcpSockets.removeAll()
        readyTCP.removeAll()
        allocatedTCP.removeAll()
        allocatedUDP.removeAll()
        discoveryDeadline?.cancel()
        discoveryDeadline = nil
        mdnsBrowser?.cancel()
        mdnsBrowser = nil
        announcedServices.removeAll()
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
                guard let self, let d = data, !self.isTornDown, self.motionManager.isAccelerometerActive else { return }
                self.onServiceEvent("onAccelerometerChange", [
                    "x": d.acceleration.x,
                    "y": d.acceleration.y,
                    "z": d.acceleration.z
                ])
            }
        } else {
            motionManager.stopAccelerometerUpdates()
        }
        #else
        if enable { return ["errMsg": "enableAccelerometer:fail unavailable"] }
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
                guard let self, let d = data, !self.isTornDown, self.motionManager.isGyroActive else { return }
                self.onServiceEvent("onGyroscopeChange", [
                    "x": d.rotationRate.x,
                    "y": d.rotationRate.y,
                    "z": d.rotationRate.z
                ])
            }
        } else {
            motionManager.stopGyroUpdates()
        }
        #else
        if enable { return ["errMsg": "enableGyroscope:fail unavailable"] }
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
                guard let self, let d = data, !self.isTornDown, self.motionManager.isDeviceMotionActive else { return }
                self.onServiceEvent("onDeviceMotionChange", [
                    "alpha": d.attitude.yaw * 180.0 / .pi,
                    "beta": d.attitude.pitch * 180.0 / .pi,
                    "gamma": d.attitude.roll * 180.0 / .pi
                ])
            }
        } else {
            motionManager.stopDeviceMotionUpdates()
        }
        #else
        if enable { return ["errMsg": "enableDeviceMotionChange:fail unavailable"] }
        #endif
        return ["errMsg": "enableDeviceMotionChange:ok"]
    }

    public func setCompass(enable: Bool) -> [String: Any] {
        #if canImport(CoreLocation) && os(iOS)
        if enable {
            guard CLLocationManager.headingAvailable() else { return ["errMsg": "enableCompass:fail unavailable"] }
            if compassManager == nil {
                let mgr = CLLocationManager()
                mgr.delegate = self
                compassManager = mgr
            }
            listeningCompass = true
            compassManager?.startUpdatingHeading()
        } else {
            listeningCompass = false
            compassManager?.stopUpdatingHeading()
        }
        #else
        if enable { return ["errMsg": "enableCompass:fail unavailable"] }
        #endif
        return ["errMsg": "enableCompass:ok"]
    }

    // The public API accepts a label; 3.17.5 sends milliseconds over the bridge.
    static func intervalSeconds(_ name: String) -> TimeInterval {
        switch name.lowercased() {
        case "fast", "0": return 0.01
        case "game": return 0.02
        case "ui": return 0.06
        default:
            guard let ms = Int(name), ms > 0 else { return 0.2 }
            return Double(min(1000, max(10, ms))) / 1000
        }
    }

    // MARK: - Biometrics / SOTER

    // LocalAuthentication alone is not a SOTER key or server-verifiable
    // signature. Never prompt for biometrics and then return an empty signature.
    public func supportSoterModes() -> [String] { [] }

    public func startSoterAuth(challenge: String, authContent: String) async -> [String: Any] {
        ["errMsg": "startSoterAuthentication:fail signing service unavailable", "errCode": 90001]
    }

    var bluetoothPowered: Bool? { bluetooth.powered }

    func suspendDiscovery() {
        bluetooth.suspend()
        suspendMotion()
        _ = stopLocalServiceDiscovery()
    }

    func suspendMotion() {
        #if canImport(CoreMotion) && os(iOS)
        motionManager.stopAccelerometerUpdates()
        motionManager.stopGyroUpdates()
        motionManager.stopDeviceMotionUpdates()
        motionManager.stopMagnetometerUpdates()
        #endif
        #if canImport(CoreLocation) && os(iOS)
        listeningCompass = false
        compassManager?.stopUpdatingHeading()
        #endif
    }

    // MARK: - BLE Bluetooth

    public func openBluetoothAdapter() async -> [String: Any] {
        guard !isTornDown else { return MiniProgramBluetooth.failure("openBluetoothAdapter", "session closed", 10000) }
        return await bluetooth.open()
    }

    public func closeBluetoothAdapter() -> [String: Any] { bluetooth.close() }
    public func getBluetoothAdapterState() -> [String: Any] { bluetooth.adapterState() }
    public func startBluetoothDevicesDiscovery(_ params: [String: Any] = [:]) -> [String: Any] {
        bluetooth.start(params)
    }
    public func stopBluetoothDevicesDiscovery() -> [String: Any] { bluetooth.stop() }
    public func getBluetoothDevices() -> [String: Any] { bluetooth.devices() }

    func performBLE(_ event: String, params: [String: Any], ask: MiniProgramBluetooth.Review) async -> [String: Any] {
        guard !isTornDown else { return MiniProgramBluetooth.failure(event, "session closed", 10000) }
        return await bluetooth.request(event, params: params, ask: ask)
    }

    // MARK: - Contacts & Calendar

    public func addPhoneContact(params: [String: Any]) async -> [String: Any] {
        #if canImport(Contacts)
        let store = CNContactStore()
        do {
            let granted = try await store.requestAccess(for: .contacts)
            guard granted, !Task.isCancelled, !isTornDown else { return ["errMsg": "addPhoneContact:fail auth deny"] }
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
            guard granted, !Task.isCancelled, !isTornDown else { return ["errMsg": "addPhoneCalendar:fail auth deny"] }
            let ev = EKEvent(eventStore: store)
            ev.title = params["title"] as? String ?? "日程"
            let startTs = params["startTime"] as? Double ?? Date().timeIntervalSince1970
            let start = startTs > 1e12 ? startTs / 1000.0 : startTs
            let endTs = params["endTime"] as? Double ?? (start + 3600)
            ev.startDate = Date(timeIntervalSince1970: start)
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

    /// Both JS constructors have independent id spaces in WAServiceMainContext.
    public func createSocket(isUDP: Bool, requested: Int? = nil) -> Int {
        let id = requested ?? nextSocketId
        guard !isTornDown, id > 0, id < Int(Int32.max), allocatedTCP.count + allocatedUDP.count < 20 else { return 0 }
        if isUDP {
            guard allocatedUDP.insert(id).inserted else { return 0 }
        } else {
            guard allocatedTCP.insert(id).inserted else { return 0 }
        }
        nextSocketId = max(id + 1, nextSocketId)
        return id
    }

    private func sendData(_ params: [String: Any], udp: Bool) -> Data? {
        let encoded = (params["__nativeBuffers__"] as? [[String: Any]])?.first(where: { ($0["key"] as? String) == "message" })?["base64"] as? String
        let data: Data?
        if let b64 = encoded ?? params["base64"] as? String { data = Data(base64Encoded: b64) }
        else { data = (params["message"] as? String).map { Data($0.utf8) } }
        guard let data, !data.isEmpty, data.count <= 1_048_576 else { return nil }
        let offset = params["offset"] as? Int ?? 0
        guard (0..<data.count).contains(offset) else { return nil }
        let count = params["length"] as? Int ?? (data.count - offset)
        guard count > 0, count <= data.count - offset, count <= (udp ? 65507 : 1_048_576) else { return nil }
        return data.subdata(in:offset..<(offset+count))
    }

    private func live(_ connection: NWConnection, id: Int, udp: Bool) -> Bool {
        !isTornDown && (udp ? udpSockets[id] : tcpSockets[id]) === connection
    }

    private func socketEvent(_ name: String, id: Int, udp: Bool, detail: [String: Any] = [:]) {
        var data = detail
        data[udp ? "socketId" : "id"] = id
        onServiceEvent("on\(udp ? "UDP" : "TCP")Socket\(name)", data)
    }

    private func close(_ id: Int, udp: Bool) {
        if udp {
            allocatedUDP.remove(id)
            udpSockets.removeValue(forKey: id)?.cancel()
        } else {
            allocatedTCP.remove(id)
            readyTCP.remove(id)
            tcpSockets.removeValue(forKey: id)?.cancel()
        }
        socketEvent("Close", id: id, udp: udp)
    }

    private func endpoints(_ connection: NWConnection, udp: Bool, size:Int? = nil) -> [String:Any] {
        func address(_ endpoint:NWEndpoint?) -> [String:Any] {
            guard case .hostPort(let host,let port) = endpoint else { return [:] }
            var values:[String:Any] = ["address":String(describing:host),"port":Int(port.rawValue)]
            switch host {
            case .ipv4: values["family"] = "IPv4"
            case .ipv6: values["family"] = "IPv6"
            default: break
            }
            return values
        }
        let path = connection.currentPath
        var remote = address(path?.remoteEndpoint ?? connection.endpoint)
        let local = address(path?.localEndpoint)
        if let size { remote["size"] = size }
        if !udp {
            for (k,v) in local { remote["local"+k] = v }
        }
        return ["remoteInfo":remote,"localInfo":local]
    }

    private func receive(_ connection: NWConnection, id: Int, udp: Bool) {
        guard live(connection, id: id, udp: udp) else { return }
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self, weak connection] data, _, done, error in
            Task { @MainActor in
                guard let self, let connection, self.live(connection, id: id, udp: udp) else { return }
                if let data, !data.isEmpty {
                    var message = self.endpoints(connection,udp:udp,size:data.count)
                    message["__nativeBuffers__"] = [["key":"message","base64":data.base64EncodedString()]]
                    self.socketEvent("Message", id: id, udp: udp, detail: message)
                }
                if error != nil || (done && !udp) {
                    if error != nil { self.socketEvent("Error", id: id, udp: udp, detail: ["errMsg": "receive failed"]) }
                    self.close(id, udp: udp)
                } else {
                    self.receive(connection, id: id, udp: udp)
                }
            }
        }
    }

    public func operateUDPSocket(socketId: Int, operation: String, params: [String: Any]) -> [String: Any] {
        socket(event: "operateUDPSocket", udp: true, id: socketId, operation: operation, params: params)
    }

    public func operateTCPSocket(socketId: Int, operation: String, params: [String: Any]) -> [String: Any] {
        socket(event: "operateTCPSocket", udp: false, id: socketId, operation: operation, params: params)
    }

    func socket(event: String, udp: Bool, id: Int, operation: String, params: [String: Any]) -> [String: Any] {
        let ok = ["errMsg": "\(event):ok"]
        func failure(_ reason: String) -> [String: Any] { ["errMsg": "\(event):fail \(reason)"] }
        guard !isTornDown, (udp ? allocatedUDP : allocatedTCP).contains(id) else { return failure("invalid socket") }
        let op = operation.lowercased()
        if op == "close" { close(id, udp: udp); return ok }
        var active = udp ? udpSockets[id] : tcpSockets[id]
        if op == (udp ? "send" : "connect") {
            guard params["setBroadcast"] as? Bool != true,
                  let host = params["address"] as? String, let number = params["port"] as? Int,
                  network.permitsTransport(host: host, port: number, udp: udp),
                  let port = NWEndpoint.Port(rawValue: UInt16(number)) else { return failure("endpoint not allowed") }
            if udp && sendData(params, udp: true) == nil { return failure("invalid message") }
            let target: NWEndpoint = .hostPort(host: NWEndpoint.Host(host), port: port)
            if let active {
                guard udp && active.endpoint == target else { return failure("already connected to another endpoint") }
            } else {
                let options = NWProtocolTCP.Options()
                options.noDelay = params["tcpNoDelay"] as? Bool == true
                let transport = udp ? NWParameters.udp : NWParameters(tls:nil,tcp:options)
                let connection = NWConnection(to:target,using:transport)
                if udp { udpSockets[id] = connection } else { tcpSockets[id] = connection }
                connection.stateUpdateHandler = { [weak self, weak connection] state in
                    Task { @MainActor in
                        guard let self, let connection, self.live(connection, id: id, udp: udp) else { return }
                        switch state {
                        case .ready:
                            if !udp { self.readyTCP.insert(id) }
                            self.socketEvent(udp ? "Listening" : "Connect",id:id,udp:udp,
                                             detail:self.endpoints(connection,udp:udp))
                            self.receive(connection, id: id, udp: udp)
                        case .failed, .cancelled:
                            self.socketEvent("Error", id: id, udp: udp, detail: ["errMsg": "connection failed"])
                            self.close(id, udp: udp)
                        default: break
                        }
                    }
                }
                connection.start(queue: .global())
                if !udp {
                    let timeout = max(500,min(60_000,params["timeout"] as? Int ?? 15_000))
                    Task { @MainActor [weak self,weak connection] in
                        do {
                            try await Task.sleep(for:.milliseconds(timeout))
                        } catch {
                            return
                        }
                        guard !Task.isCancelled,let self,let connection,self.live(connection,id:id,udp:false),!self.readyTCP.contains(id) else { return }
                        self.socketEvent("Error",id:id,udp:false,detail:["errMsg":"connection timeout"])
                        self.close(id,udp:false)
                    }
                }
                active = connection
            }
            if !udp { return ok }
        }
        guard op == (udp ? "send" : "write"), let active, udp || readyTCP.contains(id),
              let data = sendData(params, udp: udp) else { return failure("not connected or invalid message") }
        active.send(content: data, completion: .contentProcessed { [weak self, weak active] error in
            guard error != nil else { return }
            Task { @MainActor in
                guard let self, let active, self.live(active, id: id, udp: udp) else { return }
                self.socketEvent("Error", id: id, udp: udp, detail: ["errMsg": "send failed"])
            }
        })
        return ok
    }

    static func declaredService(
        _ type: String, services: [String]? = Bundle.main.object(forInfoDictionaryKey: "NSBonjourServices") as? [String]
    ) -> Bool {
        let name = type.hasSuffix(".") ? String(type.dropLast()) : type
        guard name.range(of: #"^_[a-zA-Z0-9-]{1,63}\._(udp|tcp)$"#, options: .regularExpression) != nil else {
            return false
        }
        guard ["_ipp._tcp", "_ipps._tcp"].contains(name) else { return false }
        return services?.contains(where: {
            $0 == name || $0 == name + "."
        }) == true
    }

    public func startLocalServiceDiscovery(serviceType: String) -> [String: Any] {
        guard !isTornDown, Self.declaredService(serviceType) else {
            return ["errMsg": "startLocalServiceDiscovery:fail service not declared"]
        }
        guard mdnsBrowser == nil else { return ["errMsg": "startLocalServiceDiscovery:fail already scanning"] }
        let type = serviceType.hasSuffix(".") ? String(serviceType.dropLast()) : serviceType
        let desc = NWBrowser.Descriptor.bonjour(type: type, domain: nil)
        let browser = NWBrowser(for: desc, using: type.hasSuffix("._udp") ? .udp : .tcp)
        mdnsBrowser = browser
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            let endpoints = Set(results.map(\.endpoint))
            Task { @MainActor [weak self, weak browser] in
                guard let self, let browser, !self.isTornDown, self.mdnsBrowser === browser else { return }
                let removed = self.announcedServices.subtracting(endpoints)
                let added = endpoints.subtracting(self.announcedServices)
                self.announcedServices = endpoints
                for (event, services) in [("found", added), ("lost", removed)] {
                    for case .service(let name, let type, _, _) in services {
                        self.onServiceEvent(
                            "onLocalServiceEvent", ["event": event, "serviceName": name, "serviceType": type])
                    }
                }
            }
        }
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            guard case .failed = state else { return }
            Task { @MainActor [weak self, weak browser] in
                guard let self, let browser, self.mdnsBrowser === browser else { return }
                _ = self.stopLocalServiceDiscovery()
            }
        }
        discoveryDeadline = Task { @MainActor [weak self, weak browser] in
            do { try await Task.sleep(for: .seconds(30)) } catch { return }
            guard let self, let browser, self.mdnsBrowser === browser else { return }
            _ = self.stopLocalServiceDiscovery()
        }
        browser.start(queue: .global())
        return ["errMsg": "startLocalServiceDiscovery:ok"]
    }

    public func stopLocalServiceDiscovery() -> [String: Any] {
        let scanning = mdnsBrowser != nil
        discoveryDeadline?.cancel()
        discoveryDeadline = nil
        mdnsBrowser?.cancel()
        mdnsBrowser = nil
        announcedServices.removeAll()
        if scanning, !isTornDown { onServiceEvent("onLocalServiceEvent", ["event": "stopScan"]) }
        return ["errMsg": "stopLocalServiceDiscovery:ok"]
    }
}

#if canImport(CoreLocation) && os(iOS)
extension MiniProgramHardwareBridge: CLLocationManagerDelegate {
    nonisolated public func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let deg = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        let acc = newHeading.headingAccuracy
        Task { @MainActor [weak self] in
            guard let self, !self.isTornDown, self.listeningCompass, acc >= 0 else { return }
            self.onServiceEvent("onCompassChange", [
                "direction": deg,
                "accuracy": acc
            ])
        }
    }
}
#endif
