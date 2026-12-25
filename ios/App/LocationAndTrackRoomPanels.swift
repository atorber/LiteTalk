import CoreLocation
import MapKit
import SwiftUI

@MainActor
final class OneShotLocationHelper: NSObject, ObservableObject, CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    @Published var currentCoordinate: CLLocationCoordinate2D?
    @Published var heading: Double = 0
    @Published var authorizationStatus: CLAuthorizationStatus = .notDetermined
    @Published var locationError: String?
    private var wantsOneShot = false
    private var wantsContinuous = false

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
        authorizationStatus = manager.authorizationStatus
    }

    func requestLocation() {
        wantsOneShot = true
        locationError = nil
        if manager.authorizationStatus == .notDetermined {
            manager.requestWhenInUseAuthorization()
            return
        }
        manager.requestLocation()
    }

    func startUpdating() {
        wantsContinuous = true
        locationError = nil
        if manager.authorizationStatus == .notDetermined {
            manager.requestWhenInUseAuthorization()
            return
        }
        manager.startUpdatingLocation()
        manager.startUpdatingHeading()
    }

    func stopUpdating() {
        wantsContinuous = false
        wantsOneShot = false
        manager.stopUpdatingLocation()
        manager.stopUpdatingHeading()
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor in
            self.authorizationStatus = status
            if status == .authorizedWhenInUse || status == .authorizedAlways {
                if self.wantsContinuous {
                    manager.startUpdatingLocation()
                    manager.startUpdatingHeading()
                } else if self.wantsOneShot {
                    manager.requestLocation()
                }
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        Task { @MainActor in
            self.currentCoordinate = loc.coordinate
            self.locationError = nil
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let deg = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        Task { @MainActor in
            self.heading = deg
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == kCLErrorDomain && nsErr.code == CLError.locationUnknown.rawValue {
            return
        }
        Task { @MainActor in
            self.locationError = error.localizedDescription
        }
    }
}

@MainActor
struct LocationPickerSheet: View {
    let recipient: String
    let workspace: NativeWorkspace?
    let onSent: ((LocationSendPayload, PoiItemPayload) -> Void)?
    @Environment(\.dismiss) private var dismiss

    @StateObject private var locationHelper = OneShotLocationHelper()
    @State private var position: MapCameraPosition = .region(MKCoordinateRegion(
        center: CLLocationCoordinate2D(latitude: 31.2304, longitude: 121.4737),
        span: MKCoordinateSpan(latitudeDelta: 0.015, longitudeDelta: 0.015)
    ))
    @State private var centerCoordinate = CLLocationCoordinate2D(latitude: 31.2304, longitude: 121.4737)
    @State private var query = ""
    @State private var pois: [PoiItemPayload] = []
    @State private var selectedPOI: PoiItemPayload?
    @State private var searching = false
    @State private var sending = false
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ZStack {
                    Map(position: $position) {
                        UserAnnotation()
                    }
                    .onMapCameraChange(frequency: .onEnd) { ctx in
                        centerCoordinate = ctx.region.center
                    }
                    .frame(height: 280)

                    Image(systemName: "mappin.circle.fill")
                        .font(.title)
                        .foregroundStyle(.red)
                        .shadow(radius: 2)

                    VStack {
                        Spacer()
                        HStack {
                            Spacer()
                            Button {
                                locationHelper.requestLocation()
                            } label: {
                                Image(systemName: "location.fill")
                                    .padding(10)
                                    .background(.regularMaterial, in: Circle())
                            }
                            .padding(12)
                        }
                    }
                }

                List {
                    if searching {
                        HStack { ProgressView(); Text(AppLanguage.text("正在搜索附近地点…")) }
                    }
                    Section(AppLanguage.text("附近地点")) {
                        Button {
                            selectedPOI = PoiItemPayload(
                                name: AppLanguage.text("当前地图中心位置"),
                                address: String(format: "%.5f, %.5f", centerCoordinate.latitude, centerCoordinate.longitude),
                                latitude: centerCoordinate.latitude,
                                longitude: centerCoordinate.longitude,
                                poiId: nil
                            )
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(AppLanguage.text("当前地图中心位置")).font(.headline)
                                    Text(String(format: "%.5f, %.5f", centerCoordinate.latitude, centerCoordinate.longitude))
                                        .font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                if selectedPOI?.poiId == nil && selectedPOI != nil {
                                    Image(systemName: "checkmark").foregroundStyle(.teal)
                                }
                            }
                        }

                        ForEach(pois) { poi in
                            Button {
                                selectedPOI = poi
                                position = .region(MKCoordinateRegion(
                                    center: CLLocationCoordinate2D(latitude: poi.latitude, longitude: poi.longitude),
                                    span: MKCoordinateSpan(latitudeDelta: 0.008, longitudeDelta: 0.008)
                                ))
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(poi.name).font(.headline).foregroundStyle(.primary)
                                        Text(poi.address).font(.caption).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if selectedPOI == poi {
                                        Image(systemName: "checkmark").foregroundStyle(.teal)
                                    }
                                }
                            }
                        }
                    }
                    if let errorMessage {
                        Section { Text(errorMessage).font(.footnote).foregroundStyle(.red) }
                    }
                }
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索地点、商圈或门牌"))
            .onSubmit(of: .search) {
                Task { await searchPOIs() }
            }
            .navigationTitle(AppLanguage.text("发送位置"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("发送")) {
                        Task { await sendSelected() }
                    }
                    .disabled(selectedPOI == nil || sending)
                }
            }
            .onChange(of: locationHelper.currentCoordinate?.latitude) { _, _ in
                if let coord = locationHelper.currentCoordinate {
                    centerCoordinate = coord
                    position = .region(MKCoordinateRegion(center: coord, span: MKCoordinateSpan(latitudeDelta: 0.01, longitudeDelta: 0.01)))
                    Task { await searchPOIs() }
                }
            }
            .task {
                locationHelper.requestLocation()
                await searchPOIs()
            }
            .onDisappear {
                locationHelper.stopUpdating()
            }
        }
    }

    private func searchPOIs() async {
        searching = true
        errorMessage = nil
        defer { searching = false }
        var merged: [PoiItemPayload] = []
        var poiErr: String?

        if let workspace, workspace.phase == .connected {
            switch await workspace.callMobileFeature("get_poi_list", params: [
                "latitude": centerCoordinate.latitude,
                "longitude": centerCoordinate.longitude,
                "keyword": query,
            ]) {
            case .success(let reply):
                if let items = reply.poiList?.items {
                    merged.append(contentsOf: items)
                }
            case .failure(let err):
                poiErr = err.message
            }
        }

        let request = MKLocalSearch.Request()
        request.naturalLanguageQuery = query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "餐厅 咖啡 公园 广场" : query
        request.region = MKCoordinateRegion(center: centerCoordinate, span: MKCoordinateSpan(latitudeDelta: 0.03, longitudeDelta: 0.03))
        if let response = try? await MKLocalSearch(request: request).start() {
            for item in response.mapItems.prefix(15) {
                let coord = item.placemark.coordinate
                merged.append(PoiItemPayload(
                    name: item.name ?? AppLanguage.text("附近地点"),
                    address: item.placemark.title ?? "",
                    latitude: coord.latitude,
                    longitude: coord.longitude,
                    poiId: item.placemark.name
                ))
            }
        }
        pois = merged
        if merged.isEmpty, let poiErr {
            errorMessage = poiErr
        }
        if selectedPOI == nil {
            selectedPOI = pois.first
        }
    }

    private func sendSelected() async {
        guard let poi = selectedPOI else { return }
        sending = true
        errorMessage = nil
        defer { sending = false }

        guard let workspace, workspace.phase == .connected else {
            let demo = LocationSendPayload(accepted: true, serverId: "demo-loc-\(Int(Date().timeIntervalSince1970))", xml: "")
            onSent?(demo, poi)
            dismiss()
            return
        }

        let res = await workspace.callMobileFeature("send_location", params: [
            "recipient": recipient,
            "latitude": poi.latitude,
            "longitude": poi.longitude,
            "scale": 16,
            "name": poi.name,
            "address": poi.address,
            "poi_id": poi.poiId ?? "",
            "operation_id": UUID().uuidString.lowercased(),
        ])
        switch res {
        case .success(let reply):
            if let send = reply.locationSend, send.accepted {
                onSent?(send, poi)
                dismiss()
            } else {
                errorMessage = AppLanguage.text("微信未接受该位置消息")
            }
        case .failure(let err):
            errorMessage = err.message
        }
    }
}

@MainActor
struct LiveLocationSessionSheet: View {
    let chatID: String
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil
    @Environment(\.dismiss) private var dismiss

    @StateObject private var locationHelper = OneShotLocationHelper()
    @State private var trackRoomID: String?
    @State private var roomState: TrackRoomStatePayload?
    @State private var position: MapCameraPosition = .automatic
    @State private var errorMessage: String?
    @State private var active = true
    @State private var centeredOnUser = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                ZStack(alignment: .bottomTrailing) {
                    Map(position: $position) {
                        UserAnnotation()
                        if let participants = roomState?.participants {
                            ForEach(participants) { person in
                                Annotation(displayName(for: person.username), coordinate: CLLocationCoordinate2D(latitude: person.latitude, longitude: person.longitude)) {
                                    VStack(spacing: 2) {
                                        Image(systemName: "person.circle.fill")
                                            .font(.title2)
                                            .foregroundStyle(.teal)
                                            .background(Circle().fill(.white))
                                    }
                                }
                            }
                        }
                    }

                    Button {
                        if let coord = locationHelper.currentCoordinate {
                            position = .region(MKCoordinateRegion(
                                center: coord,
                                span: MKCoordinateSpan(latitudeDelta: 0.01, longitudeDelta: 0.01)
                            ))
                        } else {
                            locationHelper.requestLocation()
                        }
                    } label: {
                        Image(systemName: "location.fill")
                            .padding(10)
                            .background(.regularMaterial, in: Circle())
                    }
                    .padding(12)
                }

                VStack(alignment: .leading, spacing: 8) {
                    HStack {
                        Label(
                            roomState.map { AppLanguage.text("在线共享人数：\($0.onlineUserCount)") } ?? AppLanguage.text("正在加入实时位置共享…"),
                            systemImage: "location.circle.fill"
                        )
                        .font(.headline)
                        Spacer()
                    }
                    if let participants = roomState?.participants, !participants.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(participants) { person in
                                    Text(displayName(for: person.username))
                                        .font(.caption)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 4)
                                        .background(Color(.tertiarySystemFill), in: Capsule())
                                }
                            }
                        }
                    }
                    if locationHelper.authorizationStatus == .denied || locationHelper.authorizationStatus == .restricted {
                        HStack {
                            Text(AppLanguage.text("未获得定位权限，请在系统设置中开启位置权限。"))
                                .font(.footnote)
                                .foregroundStyle(.red)
                            Spacer()
                            if let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                                Button(AppLanguage.text("去设置")) {
                                    UIApplication.shared.open(settingsURL)
                                }
                                .font(.footnote.weight(.medium))
                            }
                        }
                    } else if let errorMessage = errorMessage ?? locationHelper.locationError {
                        Text(errorMessage).font(.footnote).foregroundStyle(.red)
                    } else {
                        Text(AppLanguage.text("保持此页面打开将每 5 秒同步一次位置，关闭后自动退出共享。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding()
                .background(Color(.systemBackground))
            }
            .navigationTitle(AppLanguage.text("实时位置共享"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("退出共享"), role: .destructive) {
                        Task {
                            await exitRoom()
                            dismiss()
                        }
                    }
                }
            }
            .onChange(of: locationHelper.currentCoordinate?.latitude) { _, _ in
                if !centeredOnUser, let coord = locationHelper.currentCoordinate {
                    centeredOnUser = true
                    position = .region(MKCoordinateRegion(
                        center: coord,
                        span: MKCoordinateSpan(latitudeDelta: 0.01, longitudeDelta: 0.01)
                    ))
                }
            }
            .task {
                locationHelper.startUpdating()
                await runSessionLoop()
            }
            .onDisappear {
                active = false
                locationHelper.stopUpdating()
                Task { await exitRoom() }
            }
        }
    }

    private func displayName(for username: String) -> String {
        if username == workspace?.account {
            return AppLanguage.text("我")
        }
        if let profile = store?.snapshot.directory?.contacts[username] {
            if let remark = profile.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !remark.isEmpty {
                return remark
            }
            if let nick = profile.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nick.isEmpty {
                return nick
            }
        }
        return username
    }

    private func runSessionLoop() async {
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("离线演示模式下仅展示地图界面；连接微信账号后可开启实时共享。")
            return
        }
        let enterRes = await workspace.callMobileFeature("track_room_enter", params: ["chat_name": chatID])
        switch enterRes {
        case .success(let reply):
            guard let id = reply.trackRoomId, !id.isEmpty else {
                errorMessage = AppLanguage.text("未能获取共享房间 ID")
                return
            }
            trackRoomID = id
        case .failure(let err):
            errorMessage = err.message
            return
        }

        // Wait up to 3 seconds for initial GPS fix before first TrackRoom refresh.
        for _ in 0..<12 where active && !Task.isCancelled && locationHelper.currentCoordinate == nil {
            try? await Task.sleep(for: .milliseconds(250))
        }

        var isFirstRefresh = true
        while active, !Task.isCancelled, let id = trackRoomID {
            let coord = locationHelper.currentCoordinate ?? CLLocationCoordinate2D(latitude: 31.2304, longitude: 121.4737)
            let refreshRes = await workspace.callMobileFeature("track_room_refresh", params: [
                "track_room_id": id,
                "latitude": coord.latitude,
                "longitude": coord.longitude,
                "heading": locationHelper.heading,
                "refresh_type": isFirstRefresh ? 1 : 0,
            ])
            isFirstRefresh = false
            switch refreshRes {
            case .success(let reply):
                if let state = reply.trackRoomState {
                    roomState = state
                    errorMessage = nil
                    let interval = max(3, min(15, Int(state.refreshIntervalSecs)))
                    try? await Task.sleep(for: .seconds(interval))
                    continue
                }
            case .failure(let err):
                errorMessage = err.message
            }
            try? await Task.sleep(for: .seconds(5))
        }
    }

    private func exitRoom() async {
        guard let id = trackRoomID, let workspace, workspace.phase == .connected else { return }
        trackRoomID = nil
        _ = await workspace.callMobileFeature("track_room_exit", params: ["track_room_id": id])
    }
}
