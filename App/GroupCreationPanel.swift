import CoreLocation
import SwiftUI
import UIKit

struct GroupCreationPanel<Destination: View>: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @ViewBuilder let openRoom: (Chat) -> Destination

    @Environment(\.scenePhase) private var scene
    @State private var search = ""
    @State private var name = ""
    @State private var picked: Set<String> = []
    @State private var review = false
    @State private var result: GroupCreationResult?
    @State private var showFacingSheet = false
    @State private var joinedFacingChat: Chat?

    private var available: Bool { workspace.phase == .connected && workspace.inbox === store }
    private var draft: GroupCreationDraft { .init(members: Array(picked), name: name) }
    private var selected: [Chat] { store.groupCreationCandidates().filter { picked.contains($0.id) } }
    private var canReview: Bool {
        available && scene == .active && !store.creatingGroup && draft.isValid(own: workspace.account) &&
            picked.allSatisfy(store.canMessageIdentity) && !store.isGroupCreationHeld(draft) && result?.status != .created
    }

    var body: some View {
        Group {
            if available {
                List {
                    if let result { outcome(result) }
                    if !store.creatingGroup, !store.unresolvedGroupCreations.isEmpty {
                        Section {
                            ForEach(store.unresolvedGroupCreations) { pending in
                                DisclosureGroup {
                                    ForEach(pending.draft.members, id: \.self) { member in
                                        Text(member).font(.caption).foregroundStyle(.secondary)
                                    }
                                } label: {
                                    LabeledContent(pending.draft.name ?? AppLanguage.text("未命名群聊"),
                                                   value: AppLanguage.text("group.contacts.pending", defaultValue: "\(pending.draft.members.count) 位联系人"))
                                }
                            }
                        } header: {
                            Text("待确认的创建")
                        } footer: {
                            Text("请在微信或同步后的通讯录中核对。相同名单不会再次提交。")
                        }
                    }
                    if store.creatingGroup {
                        Section {
                            ProgressView("正在核对成员和创建群聊…")
                        }
                    } else if result?.status != .created {
                        Section {
                            Button {
                                showFacingSheet = true
                            } label: {
                                HStack(spacing: 14) {
                                    Image(systemName: "person.2.wave.2.fill")
                                        .font(.system(size: 20, weight: .semibold))
                                        .foregroundStyle(.white)
                                        .frame(width: 42, height: 42)
                                        .background(Color(red: 0.03, green: 0.76, blue: 0.38), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(AppLanguage.text("面对面建群"))
                                            .font(.body.weight(.semibold))
                                            .foregroundStyle(.primary)
                                        Text(AppLanguage.text("输入相同 4 位数字，与身边朋友进入同一个群聊"))
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Image(systemName: "chevron.right")
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(.tertiary)
                                }
                                .padding(.vertical, 4)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                        Section {
                            TextField("群名称（可选）", text: $name)
                                .textInputAutocapitalization(.never)
                        } footer: {
                            if name.utf8.count > 512 { Text("群名称过长。").foregroundStyle(.red) }
                        }
                        Section {
                            let candidates = store.groupCreationCandidates(search)
                            if candidates.isEmpty {
                                ContentUnavailableView(search.isEmpty ? AppLanguage.text("暂无可选联系人") : AppLanguage.text("没有匹配结果"),
                                                       systemImage: "person.2",
                                                       description: Text(search.isEmpty ? AppLanguage.text("请先在通讯录中同步联系人。") : AppLanguage.text("试试其他名称或账号。")))
                            }
                            ForEach(candidates) { chat in
                                Button {
                                    if !picked.insert(chat.id).inserted { picked.remove(chat.id) }
                                } label: {
                                    HStack(spacing: 12) {
                                        Image(systemName: "person.crop.circle.fill")
                                            .font(.title2).foregroundStyle(.tint)
                                        VStack(alignment: .leading, spacing: 3) {
                                            Text(chat.title).foregroundStyle(.primary)
                                            if chat.title != chat.id {
                                                Text(chat.id).font(.caption).foregroundStyle(.secondary)
                                            }
                                        }
                                        Spacer()
                                        Image(systemName: picked.contains(chat.id) ? "checkmark.circle.fill" : "circle")
                                            .font(.title3).foregroundStyle(picked.contains(chat.id) ? Color.accentColor : Color.secondary)
                                            .accessibilityHidden(true)
                                    }
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .accessibilityAddTraits(picked.contains(chat.id) ? .isSelected : [])
                                .disabled(!picked.contains(chat.id) && picked.count >= 40)
                            }
                        } header: {
                            HStack {
                                Text(AppLanguage.text("group.contacts.picking", defaultValue: "选择联系人 · \(picked.count)/40"))
                                Spacer()
                                if !picked.isEmpty { Button("清空") { picked.removeAll() } }
                            }
                        } footer: {
                            Text("至少选 2 位。提交前会向微信核对当前好友关系；不会跳过任何人单独建群。")
                        }
                    }
                }
                .searchable(text: $search, prompt: "搜索联系人")
                .listStyle(.insetGrouped)
                .safeAreaInset(edge: .bottom) {
                    if result?.status != .created && !store.creatingGroup {
                        VStack(spacing: 7) {
                            if store.isGroupCreationHeld(draft) {
                                Text("这份名单的创建结果待确认").font(.caption).foregroundStyle(.secondary)
                            }
                            Button {
                                review = true
                            } label: {
                                Text(AppLanguage.text("group.contacts.review", defaultValue: "核对名单（\(picked.count)）")).fontWeight(.semibold)
                                    .frame(maxWidth: .infinity)
                            }
                            .controlSize(.large)
                            .buttonStyle(.borderedProminent)
                            .disabled(!canReview)
                        }
                        .padding(.horizontal, 20).padding(.vertical, 10)
                        .background(.regularMaterial)
                    }
                }
            } else {
                ContentUnavailableView("账户已断开", systemImage: "lock",
                                       description: Text("重新连接后可创建群聊或核对待确认的记录。"))
            }
        }
        .navigationTitle("新建群聊")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $review) {
            NavigationStack {
                List {
                    Section(AppLanguage.text("群名称")) { Text(draft.name ?? AppLanguage.text("不指定")) }
                    Section {
                        ForEach(selected) { person in
                            VStack(alignment: .leading, spacing: 3) {
                                Text(person.title)
                                if person.title != person.id {
                                    Text(person.id).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    } header: {
                        Text(AppLanguage.text("group.contacts.selected", defaultValue: "选中的联系人 · \(selected.count) 位"))
                    } footer: {
                        Text("创建会向微信提交这份名单。实际成员以群资料为准。")
                    }
                }
                .navigationTitle("确认创建")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(AppLanguage.text("取消")) { review = false }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("创建群聊") { submit() }.disabled(!canReview)
                    }
                }
            }
        }
        .onChange(of: scene) { _, phase in
            if phase != .active { review = false }
        }
        .onChange(of: available) { _, active in
            if !active { review = false; showFacingSheet = false; picked.removeAll(); name = ""; search = ""; result = nil }
        }
        .sheet(isPresented: $showFacingSheet) {
            FacingCreateRoomSheet(workspace: workspace, store: store) { roomID in
                guard !roomID.isEmpty else { return }
                let room = store.knownGroupChat(roomID)
                    ?? store.chats.first(where: { $0.id == roomID })
                    ?? Chat(id: roomID, title: AppLanguage.text("面对面群聊"), symbol: "person.2.fill", tint: 0, group: true)
                joinedFacingChat = room
            }
        }
        .navigationDestination(item: $joinedFacingChat) { room in
            openRoom(room)
        }
    }

    @ViewBuilder private func outcome(_ receipt: GroupCreationResult) -> some View {
        Section {
            switch receipt.status {
            case .created:
                Label("群聊已创建", systemImage: "checkmark.circle.fill").foregroundStyle(.tint)
                Text("实际入群成员以群资料为准。").font(.footnote).foregroundStyle(.secondary)
                if let room = store.chats.first(where: { $0.id == receipt.roomID }) {
                    NavigationLink { openRoom(room) } label: { Label("打开群聊", systemImage: "bubble.left.and.bubble.right") }
                }
                Button(AppLanguage.text("再建一个群聊")) { result = nil; picked.removeAll(); name = ""; search = "" }
            case .notSubmitted:
                Label("未提交创建。请同步通讯录并核对所选好友。", systemImage: "exclamationmark.circle")
            case .rejected:
                Label("微信未接受此次创建。", systemImage: "exclamationmark.circle")
            case .needsReview:
                Label("结果待确认，不会自动重试。", systemImage: "clock")
            }
        }
    }

    private func submit() {
        guard canReview else { return }
        let confirmed = draft
        review = false
        result = nil
        Task { @MainActor in
            guard available, scene == .active, confirmed == draft else { return }
            let response = await store.createGroup(confirmed, using: workspace)
            if available { result = response }
        }
    }
}

// MARK: - 面对面建群

@MainActor
@Observable
final class FacingLocationProvider: NSObject, CLLocationManagerDelegate {
    @ObservationIgnored private var manager: CLLocationManager?
    @ObservationIgnored private var isActive = false

    var coordinate: CLLocationCoordinate2D?
    var authorizationStatus: CLAuthorizationStatus = .notDetermined
    var usingDefaultFallback = false
    var locationMessage: String?

    @ObservationIgnored private var timeoutTask: Task<Void, Never>?
    static let defaultCoordinate = CLLocationCoordinate2D(latitude: 31.2304, longitude: 121.4737)

    override init() {
        super.init()
    }

    private func ensureManager() -> CLLocationManager {
        if let manager {
            if manager.delegate == nil {
                manager.delegate = self
            }
            return manager
        }
        let created = CLLocationManager()
        created.desiredAccuracy = kCLLocationAccuracyHundredMeters
        created.delegate = self
        manager = created
        return created
    }

    var effectiveCoordinate: (longitude: Float, latitude: Float) {
        let coord = coordinate ?? Self.defaultCoordinate
        return (Float(coord.longitude), Float(coord.latitude))
    }

    var isPermissionDenied: Bool {
        authorizationStatus == .denied || authorizationStatus == .restricted
    }

    func start() {
        isActive = true
        timeoutTask?.cancel()
        let mgr = ensureManager()
        authorizationStatus = mgr.authorizationStatus
        if isPermissionDenied {
            usingDefaultFallback = true
            locationMessage = AppLanguage.text("未获得定位权限，可前往系统设置开启，或直接使用默认位置匹配。")
            return
        }
        if authorizationStatus == .notDetermined {
            mgr.requestWhenInUseAuthorization()
        } else {
            mgr.requestLocation()
        }
        timeoutTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            guard let self, self.isActive, !Task.isCancelled else { return }
            if self.coordinate == nil {
                self.usingDefaultFallback = true
                if self.locationMessage == nil {
                    self.locationMessage = AppLanguage.text("定位超时，已自动启用默认位置坐标，可随时重试定位。")
                }
            }
        }
    }

    func useDefaultCoordinateNow() {
        usingDefaultFallback = true
        if coordinate == nil {
            coordinate = Self.defaultCoordinate
        }
        locationMessage = AppLanguage.text("已使用默认参考坐标。")
    }

    func stop() {
        isActive = false
        timeoutTask?.cancel()
        timeoutTask = nil
        manager?.stopUpdatingLocation()
        manager?.delegate = nil
    }

    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        let status = manager.authorizationStatus
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            self.authorizationStatus = status
            switch status {
            case .authorizedWhenInUse, .authorizedAlways:
                self.locationMessage = nil
                manager.requestLocation()
            case .denied, .restricted:
                self.usingDefaultFallback = true
                self.locationMessage = AppLanguage.text("定位权限被拒绝，可前往设置开启或使用默认坐标。")
            default:
                break
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            self.coordinate = loc.coordinate
            self.usingDefaultFallback = false
            self.locationMessage = nil
            self.timeoutTask?.cancel()
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        let nsErr = error as NSError
        if nsErr.domain == kCLErrorDomain && nsErr.code == CLError.locationUnknown.rawValue {
            return
        }
        Task { @MainActor [weak self] in
            guard let self, self.isActive, self.manager === manager else { return }
            if self.coordinate == nil {
                self.usingDefaultFallback = true
                self.locationMessage = AppLanguage.text("无法获取实时定位（\(error.localizedDescription)），已回退默认坐标。")
            }
        }
    }
}

@MainActor
struct FacingCreateRoomSheet: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    let onJoinedRoom: ((String) -> Void)?

    init(workspace: NativeWorkspace, store: DemoStore, onJoinedRoom: ((String) -> Void)? = nil) {
        self.workspace = workspace
        self.store = store
        self.onJoinedRoom = onJoinedRoom
    }

    @Environment(\.dismiss) private var dismiss
    @State private var locationProvider = FacingLocationProvider()
    @State private var digits: [String] = []
    @State private var members: [FacingMemberPayload] = []
    @State private var ticket: String?
    @State private var querying = false
    @State private var joining = false
    @State private var didJoinRoom = false
    @State private var didQuerySession = false
    @State private var statusMessage: String?
    @State private var errorMessage: String?
    @State private var pollingTask: Task<Void, Never>?

    private var password: String { digits.joined() }
    private var isCompletePIN: Bool { digits.count == 4 }

    private let green = Color(red: 0.03, green: 0.76, blue: 0.38)
    private let memberColumns = Array(repeating: GridItem(.flexible(), spacing: 14), count: 4)
    private let keypadRows: [[String]] = [
        ["1", "2", "3"],
        ["4", "5", "6"],
        ["7", "8", "9"],
        ["清空", "0", "退格"]
    ]

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                locationBanner

                VStack(spacing: 8) {
                    Text(AppLanguage.text("和身边的朋友输入同样的四个数字，进入同一个群聊"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 24)

                    pinBoxes
                        .padding(.top, 6)
                }

                if let errorMessage {
                    Text(errorMessage)
                        .font(.caption)
                        .foregroundStyle(.red)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 20)
                } else if let statusMessage {
                    Text(statusMessage)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 20)
                }

                if isCompletePIN {
                    membersGridArea
                        .frame(maxHeight: .infinity)
                } else {
                    Spacer(minLength: 8)
                    keypadView
                        .padding(.horizontal, 24)
                        .padding(.bottom, 8)
                }
            }
            .padding(.top, 12)
            .navigationTitle(AppLanguage.text("面对面建群"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) {
                        cancelAndDismiss()
                    }
                    .disabled(joining)
                }
                if isCompletePIN {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button(AppLanguage.text("重输密码")) {
                            resetPin()
                        }
                        .disabled(joining)
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if isCompletePIN {
                    VStack(spacing: 8) {
                        Button {
                            Task { await joinRoom() }
                        } label: {
                            HStack(spacing: 8) {
                                if joining { ProgressView().tint(.white) }
                                Text(joining ? AppLanguage.text("正在进入群聊…") : AppLanguage.text("进入该群"))
                                    .fontWeight(.semibold)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .controlSize(.large)
                        .buttonStyle(.borderedProminent)
                        .tint(green)
                        .disabled(joining || workspace.phase != .connected)
                    }
                    .padding(.horizontal, 20)
                    .padding(.vertical, 12)
                    .background(.regularMaterial)
                }
            }
            .onAppear {
                locationProvider.start()
            }
            .onDisappear {
                pollingTask?.cancel()
                pollingTask = nil
                locationProvider.stop()
                if didQuerySession && !didJoinRoom && digits.count == 4 {
                    let pw = password
                    let coord = locationProvider.effectiveCoordinate
                    let tkt = ticket
                    Task {
                        _ = await workspace.callFacingChatroom(
                            opCode: 2,
                            password: pw,
                            longitude: coord.longitude,
                            latitude: coord.latitude,
                            ticket: tkt
                        )
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var locationBanner: some View {
        if locationProvider.coordinate != nil && !locationProvider.usingDefaultFallback {
            HStack(spacing: 6) {
                Image(systemName: "location.fill")
                    .font(.caption)
                    .foregroundStyle(green)
                Text(AppLanguage.text("已获取当前位置"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        } else {
            VStack(spacing: 6) {
                HStack(spacing: 6) {
                    if locationProvider.isPermissionDenied || locationProvider.usingDefaultFallback {
                        Image(systemName: "location.slash")
                            .font(.caption)
                            .foregroundStyle(.orange)
                    } else {
                        ProgressView().controlSize(.mini)
                    }
                    Text(locationProvider.locationMessage ?? AppLanguage.text("正在获取定位…"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
                HStack(spacing: 12) {
                    if locationProvider.isPermissionDenied {
                        Button(AppLanguage.text("前往设置授权")) {
                            if let url = URL(string: UIApplication.openSettingsURLString) {
                                UIApplication.shared.open(url)
                            }
                        }
                        .font(.caption.weight(.semibold))
                    }
                    if locationProvider.coordinate == nil {
                        Button(AppLanguage.text("使用默认位置")) {
                            locationProvider.useDefaultCoordinateNow()
                        }
                        .font(.caption)
                    } else {
                        Button(AppLanguage.text("重新定位")) {
                            locationProvider.start()
                        }
                        .font(.caption)
                    }
                }
            }
            .padding(.horizontal, 16)
        }
    }

    private var pinBoxes: some View {
        HStack(spacing: 14) {
            ForEach(0..<4, id: \.self) { index in
                let char = index < digits.count ? digits[index] : ""
                ZStack {
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .stroke(index == digits.count ? green : Color.secondary.opacity(0.35), lineWidth: index == digits.count ? 2 : 1.2)
                        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                    Text(char)
                        .font(.system(size: 28, weight: .bold, design: .rounded))
                        .foregroundStyle(.primary)
                }
                .frame(width: 56, height: 64)
            }
        }
    }

    private var keypadView: some View {
        VStack(spacing: 12) {
            ForEach(keypadRows, id: \.self) { row in
                HStack(spacing: 12) {
                    ForEach(row, id: \.self) { key in
                        Button {
                            handleKeyTap(key)
                        } label: {
                            Group {
                                if key == "退格" {
                                    Image(systemName: "delete.left.fill")
                                        .font(.title3)
                                } else if key == "清空" {
                                    Text(AppLanguage.text("清空"))
                                        .font(.subheadline.weight(.medium))
                                } else {
                                    Text(key)
                                        .font(.system(size: 26, weight: .medium, design: .rounded))
                                }
                            }
                            .frame(maxWidth: .infinity)
                            .frame(height: 58)
                            .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                            .foregroundStyle(.primary)
                        }
                        .buttonStyle(.plain)
                        .disabled(joining)
                    }
                }
            }
        }
    }

    private var membersGridArea: some View {
        ScrollView {
            VStack(spacing: 14) {
                HStack(spacing: 8) {
                    if querying {
                        ProgressView().controlSize(.small)
                    }
                    Text(members.isEmpty
                         ? AppLanguage.text("正在等待身边输入相同密码的朋友…")
                         : AppLanguage.text("已匹配 \(members.count) 位身边朋友"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .padding(.top, 6)

                LazyVGrid(columns: memberColumns, spacing: 16) {
                    ForEach(members) { member in
                        VStack(spacing: 6) {
                            facingAvatar(member)
                            Text(member.nickname.isEmpty ? member.username : member.nickname)
                                .font(.caption)
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                        }
                    }
                }
                .padding(.horizontal, 20)
            }
        }
    }

    @ViewBuilder
    private func facingAvatar(_ member: FacingMemberPayload) -> some View {
        let fallback = ZStack {
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .fill(green.opacity(0.18))
            Text(String((member.nickname.isEmpty ? member.username : member.nickname).prefix(1)))
                .font(.headline)
                .foregroundStyle(green)
        }
        if let url = URL(string: member.smallImgUrl), !member.smallImgUrl.isEmpty {
            AsyncImage(url: url) { phase in
                if case .success(let image) = phase {
                    image.resizable().scaledToFill()
                } else {
                    fallback
                }
            }
            .frame(width: 52, height: 52)
            .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        } else {
            fallback
                .frame(width: 52, height: 52)
        }
    }

    private func handleKeyTap(_ key: String) {
        errorMessage = nil
        if key == "清空" {
            digits.removeAll()
        } else if key == "退格" {
            if !digits.isEmpty { digits.removeLast() }
        } else if digits.count < 4 {
            digits.append(key)
            if digits.count == 4 {
                startPollingSession()
            }
        }
    }

    private func resetPin() {
        pollingTask?.cancel()
        pollingTask = nil
        let oldPin = password
        let oldTicket = ticket
        let coord = locationProvider.effectiveCoordinate
        if didQuerySession && !didJoinRoom && oldPin.count == 4 {
            Task {
                _ = await workspace.callFacingChatroom(
                    opCode: 2,
                    password: oldPin,
                    longitude: coord.longitude,
                    latitude: coord.latitude,
                    ticket: oldTicket
                )
            }
        }
        digits.removeAll()
        members = []
        ticket = nil
        didQuerySession = false
        statusMessage = nil
        errorMessage = nil
    }

    private func startPollingSession() {
        pollingTask?.cancel()
        let pw = password
        guard pw.count == 4 else { return }
        pollingTask = Task {
            while !Task.isCancelled && digits.joined() == pw && !didJoinRoom {
                await queryFacingRoom(password: pw)
                try? await Task.sleep(for: .seconds(2.5))
            }
        }
    }

    private func queryFacingRoom(password pw: String) async {
        guard !joining else { return }
        querying = true
        defer { querying = false }
        let coord = locationProvider.effectiveCoordinate
        let res = await workspace.callFacingChatroom(
            opCode: 0,
            password: pw,
            longitude: coord.longitude,
            latitude: coord.latitude,
            ticket: ticket
        )
        switch res {
        case .success(let reply):
            didQuerySession = true
            if let t = reply.ticket, !t.isEmpty {
                ticket = t
            }
            members = reply.members
            errorMessage = nil
            statusMessage = reply.detail
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func joinRoom() async {
        guard isCompletePIN, !joining else { return }
        joining = true
        errorMessage = nil
        pollingTask?.cancel()
        pollingTask = nil
        defer { joining = false }

        let pw = password
        let coord = locationProvider.effectiveCoordinate
        let res = await workspace.callFacingChatroom(
            opCode: 1,
            password: pw,
            longitude: coord.longitude,
            latitude: coord.latitude,
            ticket: ticket
        )
        switch res {
        case .success(let reply) where reply.ok:
            didJoinRoom = true
            let roomID = reply.chatroomName?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !roomID.isEmpty {
                _ = await workspace.refreshRoster(roomID)
            }
            await workspace.refreshDirectory()
            dismiss()
            onJoinedRoom?(roomID)
        case .success(let reply):
            errorMessage = MobileFeatureError.friendly(reply.detail) ?? AppLanguage.text("进入群聊失败，请重试")
            startPollingSession()
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
            startPollingSession()
        }
    }

    private func cancelAndDismiss() {
        pollingTask?.cancel()
        pollingTask = nil
        let pw = password
        let tkt = ticket
        let coord = locationProvider.effectiveCoordinate
        if didQuerySession && !didJoinRoom && pw.count == 4 {
            Task {
                _ = await workspace.callFacingChatroom(
                    opCode: 2,
                    password: pw,
                    longitude: coord.longitude,
                    latitude: coord.latitude,
                    ticket: tkt
                )
            }
        }
        dismiss()
    }
}
