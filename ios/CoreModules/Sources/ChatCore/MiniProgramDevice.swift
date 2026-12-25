import Foundation
#if canImport(WebKit) && canImport(SwiftUI)
#if os(iOS)
import CoreLocation
import CoreBluetooth
import UIKit
import EventKit
import UserNotifications
import NetworkExtension
#endif

/// A snapshot readable synchronously from the JS thread. Unknown is not consent.
struct MiniProgramDeviceState: Sendable {
    var network = "unknown"
    var enableDebug = false
    var connected: Bool?
    var wifiAvailable: Bool?
    var bluetoothOn: Bool?
    var locationOn: Bool?
    var reducedAccuracy: Bool?
    var permissions: [String: String] = [:]
    var batteryLevel: Int?
    var charging: Bool?
    var plugins = Set<String>()

    static var osVersion: String {
        let v = ProcessInfo.processInfo.operatingSystemVersion
        return "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)"
    }

    static var architecture: String {
        #if arch(arm64)
        return "arm64"
        #elseif arch(x86_64)
        return "x86_64"
        #else
        return "unknown"
        #endif
    }

    func battery(_ event: String) -> [String: Any] {
        guard let batteryLevel, (0...100).contains(batteryLevel), let charging else {
            return ["errMsg": "\(event):fail battery information unavailable"]
        }
        return ["errMsg": "\(event):ok", "level": batteryLevel, "isCharging": charging]
    }

    // Dispatch indexes for the bundled 3.17.5 library. These are optional
    // host features, NOT grants of access to personal data or a server ticket.
    // Unknown, private, direct-launch and skip-check switches stay off.
    static func features(_ indexes: [Int], metadata: MiniProgramMetadata, release: Bool) -> [Int] {
        indexes.map { index in
            switch index {
            case 57: // requestPayment, with separate native review
                #if os(iOS)
                return release ? 1 : 0
                #else
                return 0
                #endif
            case 560, 632, 844, 1295, 1479: return release ? 1 : 0 // openBizProfile, navigateToMiniProgramDirectly, openUrlForPlugin, openBusinessView, openOfficialAccountProfile
            // Verified against WAServiceMainContext.js 3.17.5: without these bits the library rejects
            // the call with "no permission" before the host ever sees it (账单/客服等官方页面静默无响应).
            case 991, 1002, 1007, 1115, 1161, 1202, 1298, 1346, 1425, 1502, 1567: return release ? 1 : 0
            case 606: return metadata.udpDomains?.isEmpty == false ? 1 : 0
            case 1025: return metadata.tcpDomains?.isEmpty == false ? 1 : 0
            case 740, 909: return release ? 1 : 0 // share result, timeline menu
            case 775, 955, 1257: return 1 // worker, preloadWebview, local image preview
            case 805: return metadata.bizDomains?.isEmpty == false ? 1 : 0
            case 978:
                #if os(iOS)
                return 1
                #else
                return 0
                #endif
            default: return 0
            }
        }
    }

    func pluginFeatures(_ indexes: [Int], provider: String) -> [Int] {
        let loaded = plugins.contains(provider)
        return indexes.map { index in
            switch index {
            case 987, 1022, 1023, 1150: return loaded ? 1 : 0 // canvas, encode/decode, requirePlugin
            default: return 0
            }
        }
    }

    static func status(_ grant: Bool?) -> String {
        guard let grant else { return "not determined" }
        return grant ? "authorized" : "denied"
    }

    func authorization(_ event: String) -> [String: Any] {
        var body: [String: Any] = ["errMsg": "\(event):ok"]
        for key in ["album", "bluetooth", "camera", "location", "microphone", "notification",
                    "notificationAlert", "notificationBadge", "notificationSound", "phoneCalendar"] {
            body[key + "Authorized"] = permissions[key] ?? Self.status(nil)
        }
        if let reducedAccuracy { body["locationReducedAccuracy"] = reducedAccuracy }
        return body
    }

    func settings(_ event: String, viewport: CGSize) -> [String: Any] {
        var body: [String: Any] = ["errMsg": "\(event):ok",
                                  "deviceOrientation": viewport.width > viewport.height ? "landscape" : "portrait"]
        if let wifiAvailable { body["wifiEnabled"] = wifiAvailable }
        if let bluetoothOn { body["bluetoothEnabled"] = bluetoothOn }
        if let locationOn { body["locationEnabled"] = locationOn }
        return body
    }

    #if os(iOS)
    static func bluetoothGrant() -> Bool? {
        switch CBManager.authorization {
        case .notDetermined: return nil
        case .allowedAlways: return true
        default: return false
        }
    }

    static func calendarGrant() -> Bool? {
        switch EKEventStore.authorizationStatus(for: .event) {
        case .notDetermined: return nil
        case .fullAccess, .writeOnly: return true
        default: return false
        }
    }

    static func notifications() async -> [String: String] {
        let s = await UNUserNotificationCenter.current().notificationSettings()
        let allowed: Bool?
        switch s.authorizationStatus {
        case .notDetermined: allowed = nil
        case .authorized, .provisional, .ephemeral: allowed = true
        default: allowed = false
        }
        func option(_ value: UNNotificationSetting) -> String {
            guard let allowed, value != .notSupported else { return status(nil) }
            return status(allowed && value == .enabled)
        }
        return ["notification": status(allowed), "notificationAlert": option(s.alertSetting),
                "notificationBadge": option(s.badgeSetting), "notificationSound": option(s.soundSetting)]
    }
    #endif
}

@MainActor
final class MiniProgramNearby: NSObject {
    private(set) var wifiGeneration = 0
    var joining: UUID?
    private(set) var wifiStarted = false
    private(set) var scanning = false
    private var visible: [UUID: [[String: Any]]] = [:]
    var notify: ((String, [String: Any]) -> Void)?
    #if os(iOS)
    private var manager: CLLocationManager?
    private var constraints: [CLBeaconIdentityConstraint] = []
    #endif

    static func identifiers(_ value: Any?) -> [UUID]? {
        guard let strings = value as? [String], (1...20).contains(strings.count) else { return nil }
        let ids = strings.compactMap(UUID.init(uuidString:))
        return ids.count == strings.count && Set(ids).count == ids.count ? ids : nil
    }

    func startWifi() -> [String: Any] {
        #if os(iOS)
        guard MiniProgramDeviceAccess.configured else {
            return ["errMsg": "startWifi:fail Wi-Fi capability not configured", "errCode": 12001]
        }
        wifiStarted = true
        return ["errMsg": "startWifi:ok"]
        #else
        return ["errMsg": "startWifi:fail unavailable", "errCode": 12001]
        #endif
    }

    func stopWifi() {
        wifiGeneration &+= 1
        joining = nil
        wifiStarted = false
    }

    func currentWifi(partial: Bool) async -> [String: Any] {
        guard wifiStarted else { return ["errMsg": "getConnectedWifi:fail not initialized", "errCode": 12000] }
        #if os(iOS)
        let stamp = wifiGeneration
        guard let network = await NEHotspotNetwork.fetchCurrent(), !network.ssid.isEmpty,
              stamp == wifiGeneration, wifiStarted, !Task.isCancelled else {
            return ["errMsg": "getConnectedWifi:fail Wi-Fi information unavailable", "errCode": 12010]
        }
        var info: [String: Any] = ["SSID": network.ssid]
        if !partial {
            info["BSSID"] = network.bssid
            info["secure"] = network.isSecure
            info["signalStrength"] = Int((min(1, max(0, network.signalStrength)) * 100).rounded())
        }
        return ["errMsg": "getConnectedWifi:ok", "wifi": info]
        #else
        return ["errMsg": "getConnectedWifi:fail unavailable", "errCode": 12001]
        #endif
    }

    func startBeacons(_ ids: [UUID]) -> [String: Any] {
        guard !scanning else { return ["errMsg": "startBeaconDiscovery:fail already started", "errCode": 11001] }
        #if os(iOS)
        let source = CLLocationManager()
        guard !ids.isEmpty, CLLocationManager.isRangingAvailable(),
              [.authorizedWhenInUse, .authorizedAlways].contains(source.authorizationStatus) else {
            return ["errMsg": "startBeaconDiscovery:fail unavailable", "errCode": 11003]
        }
        source.delegate = self
        manager = source
        constraints = ids.map { CLBeaconIdentityConstraint(uuid: $0) }
        scanning = true
        for constraint in constraints { source.startRangingBeacons(satisfying: constraint) }
        notify?("onBeaconServiceChanged", ["available": true, "discovering": true])
        return ["errMsg": "startBeaconDiscovery:ok"]
        #else
        return ["errMsg": "startBeaconDiscovery:fail unavailable", "errCode": 11003]
        #endif
    }

    func beacons() -> [String: Any] {
        guard scanning else { return ["errMsg": "getBeacons:fail not started", "errCode": 11000] }
        return ["errMsg": "getBeacons:ok", "beacons": visible.values.flatMap { $0 }]
    }

    func stopBeacons(available: Bool = true) {
        guard scanning else { return }
        scanning = false
        #if os(iOS)
        for constraint in constraints { manager?.stopRangingBeacons(satisfying: constraint) }
        manager?.delegate = nil
        manager = nil
        constraints.removeAll()
        #endif
        visible.removeAll()
        notify?("onBeaconServiceChanged", ["available": available, "discovering": false])
    }

    func stop() {
        stopWifi()
        stopBeacons()
    }
}

#if os(iOS)
// This manager is created on the main run loop, which is also its delegate queue.
extension MiniProgramNearby: @preconcurrency CLLocationManagerDelegate {
    func locationManager(_ manager: CLLocationManager, didRange beacons: [CLBeacon],
                         satisfying beaconConstraint: CLBeaconIdentityConstraint) {
        guard self.manager === manager, scanning else { return }
        visible[beaconConstraint.uuid] = beacons.prefix(100).map { beacon -> [String: Any] in
            ["uuid": beacon.uuid.uuidString, "major": beacon.major.intValue, "minor": beacon.minor.intValue,
             "proximity": beacon.proximity.rawValue, "accuracy": beacon.accuracy, "rssi": beacon.rssi]
        }
        notify?("onBeaconUpdated", ["beacons": visible.values.flatMap { $0 }])
    }

    func locationManager(_ manager: CLLocationManager, didFailRangingFor beaconConstraint: CLBeaconIdentityConstraint,
                         error: Error) {
        guard self.manager === manager else { return }
        stopBeacons(available: false)
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard self.manager === manager else { return }
        if ![.authorizedAlways, .authorizedWhenInUse].contains(manager.authorizationStatus) {
            stopBeacons(available: false)
        }
    }
}
#endif

#if os(iOS)
@MainActor
final class MiniProgramBatteryMonitor {
    // Nested Mini Programs must not disable monitoring while a parent is alive.
    private static var clients = 0
    private static var original = false
    nonisolated(unsafe) private var observers: [NSObjectProtocol] = []
    private var changed: ((Int?, Bool?) -> Void)?

    private static func releaseClientSlot() {
        guard clients > 0 else { return }
        clients -= 1
        if clients == 0 {
            UIDevice.current.isBatteryMonitoringEnabled = original
        }
    }

    deinit {
        guard !observers.isEmpty else { return }
        let activeObservers = observers
        observers.removeAll()
        activeObservers.forEach(NotificationCenter.default.removeObserver)
        if Thread.isMainThread {
            MainActor.assumeIsolated {
                Self.releaseClientSlot()
            }
        } else {
            Task { @MainActor in
                Self.releaseClientSlot()
            }
        }
    }

    func start(_ changed: @escaping (Int?, Bool?) -> Void) {
        guard observers.isEmpty else { refresh(); return }
        self.changed = changed
        let device = UIDevice.current
        if Self.clients == 0 {
            Self.original = device.isBatteryMonitoringEnabled
            device.isBatteryMonitoringEnabled = true
        }
        Self.clients += 1
        for event in [UIDevice.batteryLevelDidChangeNotification, UIDevice.batteryStateDidChangeNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: event, object: device, queue: .main) { [weak self] _ in
                Task { @MainActor in self?.refresh() }
            })
        }
        refresh()
    }

    private func refresh() {
        let device = UIDevice.current
        let level = device.batteryLevel
        let charging: Bool? = switch device.batteryState {
        case .charging, .full: true
        case .unplugged: false
        default: nil
        }
        changed?((0...1).contains(level) ? Int((level * 100).rounded()) : nil, charging)
    }

    func stop() {
        guard !observers.isEmpty else { return }
        observers.forEach(NotificationCenter.default.removeObserver)
        observers.removeAll()
        changed = nil
        Self.releaseClientSlot()
    }
}
#endif
#endif
