import SwiftUI

struct FriendPrivacyOptions: View {
    let peer: String
    @Binding var privacy: FriendPrivacy
    var body: some View {
        DisclosureGroup("朋友圈权限（可选）") {
            if peer.hasSuffix("@openim") {
                Toggle("不看对方的朋友圈", isOn: $privacy.hideTheirPosts)
            } else {
                Toggle("仅聊天", isOn: $privacy.chatsOnly)
                if !privacy.chatsOnly {
                    Toggle("不让对方看我的朋友圈", isOn: $privacy.hideMyPosts)
                    Toggle("不看对方的朋友圈", isOn: $privacy.hideTheirPosts)
                }
            }
        }
        .onChange(of: peer, initial: true) { _, next in
            if !privacy.valid(for: next) { privacy = FriendPrivacy() }
        }
        .onChange(of: privacy.chatsOnly) { _, value in
            if value { privacy.hideMyPosts = false; privacy.hideTheirPosts = false }
        }
    }
}

private enum AddFriendPalette {
    static let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)
    static let linkBlue = Color(red: 0.34, green: 0.42, blue: 0.58)
    static let orange = Color(red: 0.98, green: 0.62, blue: 0.23)
    static let blue = Color(red: 0.15, green: 0.51, blue: 0.84)
    static let cyan = Color(red: 0.06, green: 0.68, blue: 1.0)
    static let wecom = Color(red: 0.17, green: 0.49, blue: 0.91)
}

private struct DiscoveryAvatarView: View {
    let match: FriendDiscovery
    var size: CGFloat = 60

    var body: some View {
        Group {
            if let raw = match.avatarUrl, let url = URL(string: raw) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let image):
                        image
                            .resizable()
                            .scaledToFill()
                    default:
                        fallbackView
                    }
                }
            } else {
                fallbackView
            }
        }
        .frame(width: size, height: size)
        .clipShape(RoundedRectangle(cornerRadius: size * 0.15, style: .continuous))
    }

    private var fallbackView: some View {
        let initial = String(match.displayName.prefix(1))
        return ZStack {
            LinearGradient(
                colors: [
                    match.isWeCom ? AddFriendPalette.wecom : AddFriendPalette.wechatGreen,
                    AddFriendPalette.blue
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            Text(initial.isEmpty ? "?" : initial)
                .font(.system(size: size * 0.42, weight: .semibold))
                .foregroundStyle(.white)
        }
    }
}

private struct GenderBadgeView: View {
    let sex: Int?

    var body: some View {
        if sex == 1 {
            Image(systemName: "person.fill")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.blue)
                .accessibilityLabel(AppLanguage.text("男"))
        } else if sex == 2 {
            Image(systemName: "person.fill")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.pink)
                .accessibilityLabel(AppLanguage.text("女"))
        }
    }
}

private struct AddFriendEntryIconRow: View {
    let symbol: String
    let color: Color
    let title: String
    let subtitle: String
    var badge: Int = 0

    var body: some View {
        HStack(spacing: 14) {
            Image(systemName: symbol)
                .font(.system(size: 18, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 40, height: 40)
                .background(color, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            VStack(alignment: .leading, spacing: 2) {
                Text(verbatim: title)
                    .font(.body)
                    .foregroundStyle(.primary)
                Text(verbatim: subtitle)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            if badge > 0 {
                Text("\(badge)")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 7)
                    .padding(.vertical, 2)
                    .background(Color.red, in: Capsule())
            }
        }
        .padding(.vertical, 3)
    }
}

@MainActor
struct FriendRequestPanel: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    @Environment(\.scenePhase) private var scene
    @FocusState private var searchFocused: Bool
    @State private var wxID = ""
    @State private var phoneSearchMode = false
    @State private var discoveryResult: FriendDiscovery?
    @State private var selectedProfile: FriendDiscovery?
    @State private var recent: [FriendRequestJournal.Record] = []
    @State private var notFoundQuery: String?
    @State private var errorNote: String?
    @State private var searching = false
    @State private var searchTask: Task<Void, Never>?
    @State private var generation = UUID()
    @State private var showMyQR = false
    @State private var showQRScanner = false
    @State private var didAutoSearchInitial = false

    init(workspace: NativeWorkspace, store: DemoStore, initialQuery: String = "") {
        self.workspace = workspace
        self.store = store
        let normalized = FriendDiscovery.normalizeQuery(initialQuery)
        _wxID = State(initialValue: FriendDiscovery.validQuery(normalized) ? normalized : "")
    }

    private var allowed: Bool { workspace.phase == .connected && workspace.inbox === store }
    private var query: String { FriendDiscovery.normalizeQuery(wxID) }
    private var ownAlias: String {
        let alias = store.snapshot.directory?.contacts[workspace.account]?.alias?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return alias.isEmpty ? workspace.account : alias
    }

    var body: some View {
        Group {
            if allowed {
                List {
                    searchBarSection
                    if !query.isEmpty {
                        searchTriggerSection
                    }
                    if searching {
                        Section {
                            HStack(spacing: 10) {
                                ProgressView()
                                Text(AppLanguage.text("正在查找账号…"))
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            }
                            .frame(maxWidth: .infinity, alignment: .center)
                            .padding(.vertical, 8)
                        }
                    } else if let notFoundQuery {
                        Section {
                            VStack(spacing: 8) {
                                Text(AppLanguage.text("该用户不存在"))
                                    .font(.subheadline.weight(.medium))
                                    .foregroundStyle(.primary)
                                Text(AppLanguage.text("未找到「\(notFoundQuery)」，请检查你填写的微信号或手机号是否正确。"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .multilineTextAlignment(.center)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 16)
                        }
                    } else if let discoveryResult {
                        searchResultsSection(discoveryResult)
                    } else if let errorNote {
                        Section {
                            Text(verbatim: errorNote)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } else if query.isEmpty {
                        entriesSection
                        if !recent.isEmpty {
                            recentHistorySection
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .scrollDismissesKeyboard(.interactively)
            } else {
                ContentUnavailableView(
                    AppLanguage.text("账户已断开"),
                    systemImage: "lock",
                    description: Text(AppLanguage.text("重新连接后可查找好友。"))
                )
            }
        }
        .navigationTitle(AppLanguage.text("添加朋友"))
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedProfile) { candidate in
            FriendSearchResultProfileView(
                match: candidate,
                workspace: workspace,
                store: store,
                recentRecord: recent.first(where: { $0.key == FriendDiscovery.targetKey(candidate.peer) }),
                onSentOrAdded: {
                    updateHistory()
                }
            )
        }
        .sheet(isPresented: $showMyQR) {
            PersonalQRCodeSheet(workspace: workspace)
        }
        .sheet(isPresented: $showQRScanner) {
            UniversalQRScannerSheet(workspace: workspace, store: store)
        }
        .onAppear {
            updateHistory()
            if !didAutoSearchInitial && !query.isEmpty && FriendDiscovery.validQuery(query) && discoveryResult == nil {
                didAutoSearchInitial = true
                search()
            }
        }
        .onDisappear {
            if selectedProfile == nil {
                searchTask?.cancel()
                searchTask = nil
                searching = false
            }
        }
        .onChange(of: scene) { _, phase in
            if phase == .background {
                searchTask?.cancel()
                searchTask = nil
                searching = false
                recent = []
            } else if phase == .active {
                updateHistory()
            }
        }
        .onChange(of: wxID) { _, newValue in
            if FriendDiscovery.normalizeQuery(newValue) != discoveryResult?.query {
                discoveryResult = nil
            }
            notFoundQuery = nil
            errorNote = nil
        }
    }

    // MARK: - 搜索栏与我的微信号（复刻 AddFriendEntryViewController）

    private var searchBarSection: some View {
        Section {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                TextField(
                    phoneSearchMode
                        ? AppLanguage.text("输入手机号搜索微信或企业微信")
                        : AppLanguage.text("微信号/手机号"),
                    text: $wxID
                )
                .focused($searchFocused)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(phoneSearchMode ? .phonePad : .asciiCapable)
                .submitLabel(.search)
                .onSubmit(search)
                if !wxID.isEmpty {
                    Button {
                        wxID = ""
                        phoneSearchMode = false
                        clearSelection()
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.vertical, 2)
        } footer: {
            Button {
                showMyQR = true
            } label: {
                HStack(spacing: 6) {
                    Spacer()
                    Text(AppLanguage.text("我的微信号：\(ownAlias)"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Image(systemName: "qrcode")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    Spacer()
                }
                .padding(.top, 4)
            }
            .buttonStyle(.plain)
        }
    }

    private var searchTriggerSection: some View {
        Section {
            Button(action: search) {
                HStack(spacing: 12) {
                    Image(systemName: "person.badge.plus")
                        .font(.system(size: 18, weight: .semibold))
                        .foregroundStyle(.white)
                        .frame(width: 40, height: 40)
                        .background(AddFriendPalette.wechatGreen, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    HStack(spacing: 4) {
                        Text(AppLanguage.text("搜索："))
                            .foregroundStyle(.primary)
                        Text(verbatim: query)
                            .foregroundStyle(AddFriendPalette.wechatGreen)
                            .fontWeight(.semibold)
                            .lineLimit(1)
                    }
                    Spacer()
                }
                .padding(.vertical, 2)
            }
            .disabled(!FriendDiscovery.validQuery(query) || searching)
        }
    }

    // MARK: - 微信原生入口列表

    private var entriesSection: some View {
        Section {
            Button {
                showQRScanner = true
            } label: {
                AddFriendEntryIconRow(
                    symbol: "qrcode.viewfinder",
                    color: AddFriendPalette.blue,
                    title: AppLanguage.text("扫一扫"),
                    subtitle: AppLanguage.text("扫描二维码名片")
                )
            }
            .buttonStyle(.plain)

            NavigationLink {
                GroupCreationPanel(store: store, workspace: workspace) { room in
                    Conversation(chat: room, store: store, native: workspace)
                }
            } label: {
                AddFriendEntryIconRow(
                    symbol: "person.2.fill",
                    color: AddFriendPalette.wechatGreen,
                    title: AppLanguage.text("面对面建群"),
                    subtitle: AppLanguage.text("与身边的朋友进入同一个群聊")
                )
            }

            NavigationLink {
                IncomingFriendsPanel(workspace: workspace, store: store)
            } label: {
                AddFriendEntryIconRow(
                    symbol: "person.crop.circle.badge.plus",
                    color: AddFriendPalette.orange,
                    title: AppLanguage.text("新的朋友"),
                    subtitle: AppLanguage.text("查看好友验证与申请记录"),
                    badge: store.unreadFriendRequestCount
                )
            }

            NavigationLink {
                OfficialAccountsHubPanel(store: store, workspace: workspace, initialMode: .subscription)
            } label: {
                AddFriendEntryIconRow(
                    symbol: "newspaper.fill",
                    color: AddFriendPalette.cyan,
                    title: AppLanguage.text("公众号"),
                    subtitle: AppLanguage.text("获取更多资讯")
                )
            }

            NavigationLink {
                OfficialAccountsHubPanel(store: store, workspace: workspace, initialMode: .service)
            } label: {
                AddFriendEntryIconRow(
                    symbol: "sparkles.rectangle.stack.fill",
                    color: AddFriendPalette.blue,
                    title: AppLanguage.text("服务号"),
                    subtitle: AppLanguage.text("获取更多购物信息和服务")
                )
            }

            Button {
                phoneSearchMode = true
                searchFocused = true
            } label: {
                AddFriendEntryIconRow(
                    symbol: "building.2.fill",
                    color: AddFriendPalette.wecom,
                    title: AppLanguage.text("企业微信联系人"),
                    subtitle: AppLanguage.text("通过手机号搜索企业微信用户")
                )
            }
            .buttonStyle(.plain)
        }
    }

    // MARK: - 多结果候选列表

    @ViewBuilder
    private func searchResultsSection(_ result: FriendDiscovery) -> some View {
        let items = result.allCandidates
        Section(AppLanguage.text("查找结果")) {
            ForEach(items, id: \.peer) { item in
                NavigationLink {
                    FriendSearchResultProfileView(
                        match: item,
                        workspace: workspace,
                        store: store,
                        recentRecord: recent.first(where: { $0.key == FriendDiscovery.targetKey(item.peer) }),
                        onSentOrAdded: {
                            updateHistory()
                        }
                    )
                } label: {
                    HStack(spacing: 12) {
                        DiscoveryAvatarView(match: item, size: 48)
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 6) {
                                Text(verbatim: item.displayName)
                                    .font(.body.weight(.semibold))
                                    .lineLimit(1)
                                GenderBadgeView(sex: item.sex)
                                if item.isWeCom {
                                    Text(AppLanguage.text("@企业微信"))
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(AddFriendPalette.orange)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(AddFriendPalette.orange.opacity(0.12), in: Capsule())
                                } else if item.isOfficialAccount {
                                    Text(AppLanguage.text("公众号"))
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(AddFriendPalette.blue)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(AddFriendPalette.blue.opacity(0.12), in: Capsule())
                                }
                            }
                            if let sig = item.signature, !sig.isEmpty {
                                Text(verbatim: sig)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            } else if let region = item.regionText {
                                Text(verbatim: region)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            } else {
                                Text(verbatim: item.alias ?? item.peer)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(1)
                            }
                        }
                    }
                    .padding(.vertical, 3)
                }
            }
        }
    }

    // MARK: - 本机发送记录

    private var recentHistorySection: some View {
        Section(AppLanguage.text("最近添加记录")) {
            ForEach(recent.prefix(12)) { record in
                let isFriend = store.isExistingFriend(record.peer)
                let chat = store.chatForFriend(record.peer)
                HStack(spacing: 12) {
                    Avatar(chat: chat, size: 38, store: store, workspace: workspace)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(verbatim: chat.title)
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(1)
                        Text(isFriend ? AppLanguage.text("已添加") : record.outcome.title)
                            .font(.caption)
                            .foregroundStyle(isFriend ? .green : (record.outcome == .needsReview || record.outcome == .submitting ? .orange : .secondary))
                    }
                    Spacer()
                    if isFriend || record.outcome == .added {
                        NavigationLink {
                            Conversation(chat: chat, store: store, native: workspace)
                        } label: {
                            Text(AppLanguage.text("发消息"))
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(AddFriendPalette.wechatGreen)
                        }
                    } else {
                        Text(record.date, format: .dateTime.month().day())
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(.vertical, 2)
            }
        }
    }

    // MARK: - Actions

    private func search() {
        let input = query
        guard allowed, scene == .active, FriendDiscovery.validQuery(input), !searching else { return }
        searchFocused = false
        clearSelection()
        let request = generation
        notFoundQuery = nil
        errorNote = nil
        searching = true
        searchTask = Task {
            defer {
                if request == generation { searching = false; searchTask = nil }
            }
            do {
                let found = try await workspace.discoverFriend(input)
                guard request == generation, allowed, !Task.isCancelled, input == query else { return }
                updateHistory()
                discoveryResult = found
                let items = found.allCandidates
                if items.count == 1, let only = items.first {
                    selectedProfile = only
                }
            } catch FriendIssue.noUsableMatch {
                if request == generation, !Task.isCancelled {
                    notFoundQuery = input
                }
            } catch {
                if request == generation, !Task.isCancelled {
                    errorNote = AppLanguage.text("暂时无法查找，请稍后再试。")
                }
            }
        }
    }

    private func updateHistory() {
        guard allowed, scene == .active else { return }
        do { recent = try workspace.friendRequestHistory() }
        catch {
            recent = []
            errorNote = AppLanguage.text("无法读取本机申请记录。")
        }
    }

    private func clearSelection() {
        generation = UUID()
        searchTask?.cancel()
        searchTask = nil
        searching = false
        discoveryResult = nil
        selectedProfile = nil
        notFoundQuery = nil
        errorNote = nil
    }
}

// MARK: - 复刻微信搜索结果「详细资料」页

@MainActor
struct FriendSearchResultProfileView: View {
    let match: FriendDiscovery
    let workspace: NativeWorkspace
    let store: DemoStore
    let recentRecord: FriendRequestJournal.Record?
    var onSentOrAdded: () -> Void = {}

    @State private var addedSuccessfully = false

    private var isFriend: Bool {
        addedSuccessfully || store.isExistingFriend(match.peer) || recentRecord?.outcome == .added
    }

    var body: some View {
        List {
            Section {
                HStack(alignment: .top, spacing: 14) {
                    DiscoveryAvatarView(match: match, size: 64)
                    VStack(alignment: .leading, spacing: 5) {
                        HStack(spacing: 6) {
                            Text(verbatim: match.displayName)
                                .font(.title3.weight(.semibold))
                                .textSelection(.enabled)
                            GenderBadgeView(sex: match.sex)
                            if match.isWeCom {
                                Text(AppLanguage.text("@企业微信"))
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(AddFriendPalette.orange)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(AddFriendPalette.orange.opacity(0.12), in: Capsule())
                            }
                        }
                        if let alias = match.alias, !alias.isEmpty {
                            Text(AppLanguage.text("微信号：\(alias)"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                        } else if !match.peer.contains("@stranger") {
                            Text(verbatim: match.peer)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .textSelection(.enabled)
                        }
                        if let region = match.regionText {
                            Text(AppLanguage.text("地区：\(region)"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .padding(.vertical, 6)
            }

            if (match.signature?.isEmpty == false) || (match.verifyInfo?.isEmpty == false) || (match.popupInfoMsg?.isEmpty == false) {
                Section {
                    if let signature = match.signature, !signature.isEmpty {
                        LabeledContent(AppLanguage.text("个性签名")) {
                            Text(verbatim: signature)
                                .multilineTextAlignment(.trailing)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if let verifyInfo = match.verifyInfo, !verifyInfo.isEmpty {
                        LabeledContent(AppLanguage.text("认证信息")) {
                            Text(verbatim: verifyInfo)
                                .multilineTextAlignment(.trailing)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if let popup = match.popupInfoMsg, !popup.isEmpty {
                        Text(verbatim: popup)
                            .font(.footnote)
                            .foregroundStyle(.orange)
                    }
                }
            }

            Section {
                LabeledContent(AppLanguage.text("来源"), value: match.sourceDescription)
            }

            Section {
                if match.isOfficialAccount {
                    NavigationLink {
                        OfficialAccountProfileView(
                            bizUsername: match.peer,
                            displayTitle: match.displayName,
                            workspace: workspace,
                            store: store
                        )
                    } label: {
                        actionRowLabel(AppLanguage.text("进入公众号 / 服务号"), color: AddFriendPalette.linkBlue)
                    }
                } else if isFriend {
                    NavigationLink {
                        Conversation(chat: store.chatForFriend(match.peer), store: store, native: workspace)
                    } label: {
                        actionRowLabel(AppLanguage.text("发消息"), color: AddFriendPalette.linkBlue)
                    }
                } else if let recentRecord, recentRecord.outcome.blocksAnotherRequest {
                    HStack {
                        Spacer()
                        Text(recentRecord.outcome.title)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                } else if match.reference == nil {
                    HStack {
                        Spacer()
                        Text(AppLanguage.text("对方隐私设置暂不支持当前方式添加"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                } else {
                    NavigationLink {
                        SendFriendVerifyView(
                            match: match,
                            workspace: workspace,
                            store: store,
                            onCompleted: { outcome in
                                if outcome == .added {
                                    addedSuccessfully = true
                                }
                                onSentOrAdded()
                            }
                        )
                    } label: {
                        actionRowLabel(AppLanguage.text("添加到通讯录"), color: AddFriendPalette.linkBlue)
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
        .navigationTitle(AppLanguage.text("详细资料"))
        .navigationBarTitleDisplayMode(.inline)
    }

    private func actionRowLabel(_ title: String, color: Color) -> some View {
        HStack {
            Spacer()
            Text(verbatim: title)
                .font(.body.weight(.semibold))
                .foregroundStyle(color)
            Spacer()
        }
        .padding(.vertical, 4)
    }
}

// MARK: - 复刻微信 SendVerifyMsgViewController（申请添加朋友）

@MainActor
struct SendFriendVerifyView: View {
    let match: FriendDiscovery
    let workspace: NativeWorkspace
    let store: DemoStore
    var onCompleted: (FriendRequestOutcome) -> Void = { _ in }

    @Environment(\.dismiss) private var dismiss
    @State private var greeting = ""
    @State private var remark = ""
    @State private var privacy = FriendPrivacy()
    @State private var submitting = false
    @State private var outcome: FriendRequestOutcome?
    @State private var initializedDefaults = false

    private var defaultGreeting: String {
        let nick = workspace.ownNickname?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return nick.isEmpty ? AppLanguage.text("你好，请求添加你为朋友") : AppLanguage.text("我是\(nick)")
    }

    var body: some View {
        Form {
            Section {
                VStack(alignment: .trailing, spacing: 6) {
                    TextEditor(text: $greeting)
                        .frame(minHeight: 88)
                        .disabled(submitting || outcome != nil)
                    if !greeting.isEmpty && !submitting && outcome == nil {
                        Button(AppLanguage.text("清空")) {
                            greeting = ""
                        }
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    }
                }
            } header: {
                Text(AppLanguage.text("发送添加朋友申请"))
            } footer: {
                if match.isWeCom {
                    Text(AppLanguage.text("企业微信联系人会优先尝试直接添加，若对方开启了验证则附带此申请消息。"))
                }
            }

            Section(AppLanguage.text("设置备注")) {
                TextField(AppLanguage.text("输入备注名"), text: $remark)
                    .disabled(submitting || outcome != nil)
            }

            Section(AppLanguage.text("设置朋友权限")) {
                if match.isWeCom {
                    Toggle(AppLanguage.text("不看对方的朋友圈"), isOn: $privacy.hideTheirPosts)
                        .disabled(submitting || outcome != nil)
                } else {
                    Button {
                        privacy.chatsOnly = false
                    } label: {
                        HStack {
                            Text(AppLanguage.text("聊天、朋友圈、微信运动等"))
                                .foregroundStyle(.primary)
                            Spacer()
                            if !privacy.chatsOnly {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(AddFriendPalette.wechatGreen)
                                    .fontWeight(.semibold)
                            }
                        }
                    }
                    .disabled(submitting || outcome != nil)

                    if !privacy.chatsOnly {
                        Toggle(AppLanguage.text("不让他(她)看"), isOn: $privacy.hideMyPosts)
                            .disabled(submitting || outcome != nil)
                        Toggle(AppLanguage.text("不看他(她)"), isOn: $privacy.hideTheirPosts)
                            .disabled(submitting || outcome != nil)
                    }

                    Button {
                        privacy.chatsOnly = true
                        privacy.hideMyPosts = false
                        privacy.hideTheirPosts = false
                    } label: {
                        HStack {
                            Text(AppLanguage.text("仅聊天"))
                                .foregroundStyle(.primary)
                            Spacer()
                            if privacy.chatsOnly {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(AddFriendPalette.wechatGreen)
                                    .fontWeight(.semibold)
                            }
                        }
                    }
                    .disabled(submitting || outcome != nil)
                }
            }

            if let outcome {
                Section {
                    HStack {
                        Image(systemName: outcome == .rejected || outcome == .notSubmitted ? "exclamationmark.circle.fill" : "checkmark.circle.fill")
                            .foregroundStyle(outcome == .rejected || outcome == .notSubmitted ? .red : AddFriendPalette.wechatGreen)
                        Text(outcome.title)
                            .font(.subheadline)
                    }
                    if outcome == .added {
                        NavigationLink {
                            Conversation(chat: store.chatForFriend(match.peer), store: store, native: workspace)
                        } label: {
                            Text(AppLanguage.text("发消息"))
                                .fontWeight(.semibold)
                                .foregroundStyle(AddFriendPalette.wechatGreen)
                        }
                    }
                }
            } else {
                Section {
                    Button {
                        submit()
                    } label: {
                        HStack {
                            Spacer()
                            if submitting {
                                ProgressView()
                                    .tint(.white)
                                    .padding(.trailing, 6)
                            }
                            Text(AppLanguage.text(submitting ? "正在发送…" : "发送"))
                                .font(.body.weight(.semibold))
                                .foregroundStyle(.white)
                            Spacer()
                        }
                        .padding(.vertical, 8)
                        .background(AddFriendPalette.wechatGreen, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }
                    .listRowInsets(EdgeInsets(top: 6, leading: 16, bottom: 6, trailing: 16))
                    .listRowBackground(Color.clear)
                    .disabled(submitting || !FriendDiscovery.validGreeting(greeting))
                }
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(AppLanguage.text("申请添加朋友"))
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            guard !initializedDefaults else { return }
            initializedDefaults = true
            greeting = defaultGreeting
            remark = match.nickname ?? ""
        }
    }

    private func submit() {
        guard !submitting, outcome == nil, FriendDiscovery.validGreeting(greeting) else { return }
        submitting = true
        let trimmedRemark = remark.trimmingCharacters(in: .whitespacesAndNewlines)
        let customRemark = (trimmedRemark.isEmpty || trimmedRemark == match.nickname) ? nil : trimmedRemark
        Task {
            let result = await workspace.submitFriend(match, greeting: greeting, privacy: privacy)
            if result == .added {
                store.materializeFriendGreetingConversation(for: match.peer, acceptedByMe: false)
                await workspace.refreshAfterFriendAccepted(peer: match.peer, remark: customRemark)
            }
            submitting = false
            outcome = result
            onCompleted(result)
            if result == .accepted {
                do {
                    try await Task.sleep(for: .milliseconds(700))
                } catch {
                    return
                }
                guard !Task.isCancelled else { return }
                dismiss()
            }
        }
    }
}
