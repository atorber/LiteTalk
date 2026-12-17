import SwiftUI

@MainActor
struct GroupManagementPanel: View {
    let chat: Chat
    let store: DemoStore
    let workspace: NativeWorkspace

    @Environment(\.scenePhase) private var scene
    @State private var snapshot: GroupManagementSnapshot?
    @State private var editing: GroupChangeKind?
    @State private var showQRCode = false
    @State private var showAnnouncementEditor = false
    @State private var announcementDraft = ""
    @State private var confirmingPublication = false
    @State private var showRemarkEditor = false
    @State private var remarkDraft = ""
    @State private var savedToContacts = false
    @State private var savingPreference = false
    @State private var memberQuery = ""
    @State private var membersExpanded = false
    @State private var selectedMember: Chat?
    @State private var busy = false
    @State private var notice: String?

    private var available: Bool { workspace.phase == .connected && workspace.inbox === store }
    private var left: Bool { store.isGroupDeparted(chat.id) }
    private var pending: GroupEditAttempt? { store.pendingGroupEdit(chat.id) }
    private var canEdit: Bool { available && scene == .active && !busy && !left && pending == nil && snapshot != nil }
    private var announcementNeedsRefresh: Bool { store.groupAnnouncementNeedsRefresh(chat.id) }
    private var announcement: String? {
        guard scene == .active, !announcementNeedsRefresh else { return nil }
        if let detail = store.groupAnnouncement(chat.id) { return detail.text }
        return snapshot?.announcementDetail == nil ? snapshot?.announcement : nil
    }
    private var canPublish: Bool {
        guard canEdit, let snapshot, snapshot.canRemove, snapshot.announcement != nil else { return false }
        return store.canClearGroupAnnouncement(from: snapshot)
    }

    private var publication: GroupChange {
        GroupChange(.publishAnnouncement, room: chat.id, name: announcementDraft)
    }

    private var canClearAnnouncement: Bool {
        guard let snapshot else { return false }
        return snapshot.canRemove && snapshot.announcement?.isEmpty == false &&
            store.canClearGroupAnnouncement(from: snapshot)
    }

    var body: some View {
        Group {
            if available {
                List {
                    Section {
                        HStack(spacing: 14) {
                            Avatar(chat: chat, size: 50, store: store, workspace: workspace)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(snapshot?.title ?? store.currentTitle(chat)).font(.headline)
                                Text(left ? AppLanguage.text("已退出群聊") : (snapshot.map { AppLanguage.text("group.members.count", defaultValue: "\($0.roster.members.count) 位群成员") } ?? AppLanguage.text("尚未核对群资料")))
                                    .font(.subheadline).foregroundStyle(.secondary)
                            }
                        }
                        .padding(.vertical, 6)
                        Button {
                            Task { await load() }
                        } label: {
                            if busy { ProgressView("正在核对群资料…") }
                            else { Label(left ? AppLanguage.text("核对入群状态") : (pending == nil ? AppLanguage.text("更新群资料") : AppLanguage.text("核对更改结果")), systemImage: "arrow.clockwise") }
                        }
                        .disabled(busy || scene != .active)
                    }
                    if let pending {
                        Section(AppLanguage.text("group.change.pending", defaultValue: "待核对 · \(pending.change.kind.title)")) {
                            if let name = pending.change.name { LabeledContent(AppLanguage.text("新名称"), value: name.isEmpty ? AppLanguage.text("未设置") : name) }
                            ForEach(pending.change.members, id: \.self) { Text($0).font(.subheadline) }
                            Text("更新群资料只会读取实际状态，不会再次提交。").font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    if let notice {
                        Section {
                            Label(notice, systemImage: "info.circle").foregroundStyle(.secondary)
                        }
                    }
                    if !left {
                        if let snapshot {
                            membersSection(snapshot: snapshot)
                        }
                        Section {
                            settingValueRow(
                                title: AppLanguage.text("群聊名称"),
                                value: snapshot?.title.flatMap { $0.isEmpty ? nil : $0 } ?? AppLanguage.text("未命名")
                            ) {
                                editing = .rename
                            }
                            .disabled(!canEdit)

                            Button {
                                showQRCode = true
                            } label: {
                                HStack {
                                    Text(AppLanguage.text("群二维码"))
                                        .foregroundStyle(.primary)
                                    Spacer()
                                    Image(systemName: "qrcode")
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .disabled(!available || scene != .active)

                            settingValueRow(
                                title: AppLanguage.text("群公告"),
                                value: announcement.flatMap { $0.isEmpty ? nil : $0 }
                                    ?? (announcementNeedsRefresh ? AppLanguage.text("公告有更新，点击刷新") : AppLanguage.text("群主未设置"))
                            ) {
                                announcementDraft = announcement ?? ""
                                showAnnouncementEditor = true
                            }
                            .disabled(!available || scene != .active)

                            settingValueRow(
                                title: AppLanguage.text("备注"),
                                value: snapshot?.remark.flatMap { $0.isEmpty ? nil : $0 } ?? AppLanguage.text("群聊的备注仅自己可见")
                            ) {
                                remarkDraft = snapshot?.remark ?? ""
                                showRemarkEditor = true
                            }
                            .disabled(!canEdit)

                            settingValueRow(
                                title: AppLanguage.text("我在本群的昵称"),
                                value: snapshot?.myName.flatMap { $0.isEmpty ? nil : $0 } ?? AppLanguage.text("未设置")
                            ) {
                                editing = .myName
                            }
                            .disabled(!canEdit)
                        }
                        Section {
                            Toggle(AppLanguage.text("保存到通讯录"), isOn: Binding(
                                get: { savedToContacts },
                                set: { nextValue in
                                    Task { await updateSavedToContacts(nextValue) }
                                }
                            ))
                            .disabled(!canEdit || savingPreference)
                            NavigationLink {
                                ThreadPreferencesPanel(chat: chat, store: store, workspace: workspace)
                            } label: {
                                Label(AppLanguage.text("消息免打扰 / 置顶聊天"), systemImage: "bell.badge")
                            }
                            NavigationLink {
                                GroupAdvancedManagementView(
                                    room: chat.id,
                                    members: snapshot?.roster.members ?? [],
                                    isOwner: snapshot?.roster.members.first { $0.id == workspace.account }?.role == .owner,
                                    workspace: workspace
                                )
                            } label: {
                                Label(AppLanguage.text("群管理进阶（管理员 / 置顶 / 验证 / 转让）"), systemImage: "shield.lefthalf.filled")
                            }
                        }
                        Section {
                            editButton(.leave)
                        } footer: {
                            Text("退出后仍可查看本机已保存的聊天记录。")
                        }
                    }
                }
                .listStyle(.insetGrouped)
            } else {
                ContentUnavailableView("账户已断开", systemImage: "lock",
                                       description: Text("重新连接后可核对群资料。"))
            }
        }
        .navigationTitle("群管理")
        .navigationBarTitleDisplayMode(.inline)
        .task { await load() }
        .navigationDestination(item: $selectedMember) { memberChat in
            DirectoryDetail(chat: memberChat, store: store, workspace: workspace)
        }
        .sheet(item: $editing) { kind in
            if let snapshot, kind != .clearAnnouncement || canClearAnnouncement {
                GroupEditSheet(kind: kind, snapshot: snapshot, store: store, own: workspace.account) { change in
                    submit(change, from: snapshot)
                }
            }
        }
        .sheet(isPresented: $showQRCode) {
            GroupQRCodeSheet(
                chat: chat,
                title: snapshot?.title ?? store.currentTitle(chat),
                store: store,
                workspace: workspace
            )
        }
        .sheet(isPresented: $showAnnouncementEditor) {
            announcementEditorSheet
        }
        .sheet(isPresented: $showRemarkEditor) {
            remarkEditorSheet
        }
        .onChange(of: scene) { _, phase in
            if phase != .active { editing = nil; selectedMember = nil; snapshot = nil; workspace.forgetGroupManagementSelection() }
        }
        .onChange(of: canClearAnnouncement) { _, current in
            if !current && editing == .clearAnnouncement { editing = nil }
        }
        .onChange(of: available) { _, connected in
            if !connected { editing = nil; selectedMember = nil; snapshot = nil }
        }
        .onDisappear { workspace.forgetGroupManagementSelection() }
    }

    private func editButton(_ kind: GroupChangeKind) -> some View {
        Button(role: kind.destructive ? .destructive : nil) {
            editing = kind
        } label: {
            if kind == .myName {
                Label {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(kind.title)
                        Text(snapshot?.myName.flatMap { $0.isEmpty ? nil : $0 } ?? AppLanguage.text("可为本群单独设置"))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                } icon: { Image(systemName: kind.symbol) }
            } else { Label(kind.title, systemImage: kind.symbol) }
        }
            .disabled(!canEdit || (kind == .remove && snapshot?.canRemove != true))
    }

    private func load() async {
        guard !Task.isCancelled, available, scene == .active, !busy else { return }
        let wasPending = pending != nil
        busy = true
        defer { busy = false }
        snapshot = nil
        notice = nil
        do {
            let latest = try await workspace.loadGroupManagement(chat.id)
            guard available, scene == .active, !Task.isCancelled else { return }
            snapshot = latest
            savedToContacts = latest?.savedToContacts ?? (store.isGroupSavedToContacts(chat.id) ?? false)
            if let saved = latest?.savedToContacts {
                store.recordGroupSavedToContacts(chat.id, saved: saved)
            }
            if wasPending && pending == nil { notice = left ? AppLanguage.text("微信已确认退出群聊。") : GroupEditStatus.confirmed.title }
        } catch {
            if available && scene == .active && !Task.isCancelled { notice = AppLanguage.text("暂时无法核对完整群资料。") }
        }
    }

    @ViewBuilder
    private func membersSection(snapshot: GroupManagementSnapshot) -> some View {
        let filtered = store.matchingGroupMembers(snapshot.roster.members, query: memberQuery)
        let isSearching = !memberQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let visibleLimit = (membersExpanded || isSearching) ? filtered.count : 19
        let visibleMembers = Array(filtered.prefix(visibleLimit))
        let columns = Array(repeating: GridItem(.flexible(), spacing: 12), count: 4)

        Section {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                TextField(AppLanguage.text("搜索群成员"), text: $memberQuery)
                    .textInputAutocapitalization(.never)
                if !memberQuery.isEmpty {
                    Button {
                        memberQuery = ""
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.vertical, 4)

            LazyVGrid(columns: columns, spacing: 14) {
                ForEach(visibleMembers) { member in
                    let memberChat = store.profileForMember(member.id, in: chat.id)
                        ?? Chat(id: member.id, title: member.displayName, symbol: "person.fill", tint: 0, group: false)
                    Button {
                        selectedMember = memberChat
                    } label: {
                        VStack(spacing: 5) {
                            ZStack(alignment: .bottomTrailing) {
                                Avatar(chat: memberChat, size: 48, store: store, workspace: workspace, room: chat.id)
                                if member.id.hasSuffix("@openim") {
                                    Text("@企")
                                        .font(.system(size: 8, weight: .bold))
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 3)
                                        .padding(.vertical, 1)
                                        .background(Color.orange, in: Capsule())
                                }
                            }
                            Text(member.displayName)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                                .truncationMode(.tail)
                        }
                        .frame(maxWidth: .infinity)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }

                if !isSearching {
                    Button {
                        editing = .add
                    } label: {
                        VStack(spacing: 5) {
                            Image(systemName: "plus")
                                .font(.title3)
                                .foregroundStyle(.secondary)
                                .frame(width: 48, height: 48)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 12)
                                        .stroke(Color.secondary.opacity(0.45), style: StrokeStyle(lineWidth: 1.2, dash: [5, 4]))
                                )
                            Text(AppLanguage.text("添加"))
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.plain)
                    .disabled(!canEdit)

                    if snapshot.canRemove {
                        Button {
                            editing = .remove
                        } label: {
                            VStack(spacing: 5) {
                                Image(systemName: "minus")
                                    .font(.title3)
                                    .foregroundStyle(.secondary)
                                    .frame(width: 48, height: 48)
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 12)
                                            .stroke(Color.secondary.opacity(0.45), style: StrokeStyle(lineWidth: 1.2, dash: [5, 4]))
                                    )
                                Text(AppLanguage.text("移除"))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.plain)
                        .disabled(!canEdit)
                    }
                }
            }
            .padding(.vertical, 6)

            if !isSearching && filtered.count > 19 {
                Button {
                    membersExpanded.toggle()
                } label: {
                    HStack {
                        Spacer()
                        Text(membersExpanded
                             ? AppLanguage.text("收起群成员")
                             : AppLanguage.text("group.members.more", defaultValue: "查看更多群成员 (\(filtered.count)人)"))
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Image(systemName: membersExpanded ? "chevron.up" : "chevron.right")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                }
            }
        }
    }

    private func settingValueRow(title: String, value: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(alignment: .leading, spacing: 4) {
                Text(title)
                    .font(.body)
                    .foregroundStyle(.primary)
                Text(verbatim: value)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.vertical, 2)
        }
    }

    private var announcementEditorSheet: some View {
        NavigationStack {
            Form {
                Section(AppLanguage.text("群公告")) {
                    if canPublish {
                        TextEditor(text: $announcementDraft)
                            .frame(minHeight: 160)
                        let count = publication.name?.unicodeScalars.count ?? 0
                        Text("\(count) / 2000").monospacedDigit().font(.caption)
                            .foregroundStyle(count > 2000 ? Color.red : .secondary)
                    } else {
                        Text(announcement ?? AppLanguage.text("请先刷新群公告"))
                            .textSelection(.enabled)
                        Text(announcementNeedsRefresh ? AppLanguage.text("请刷新后再编辑") :
                             AppLanguage.text("仅群主和管理员可以发布群公告"))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }
                if canClearAnnouncement {
                    Section {
                        Button(AppLanguage.text("清空群公告"), role: .destructive) {
                            showAnnouncementEditor = false
                            editing = .clearAnnouncement
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("群公告"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { showAnnouncementEditor = false }
                }
                ToolbarItem(placement: .confirmationAction) {
                    if canPublish, let snapshot {
                        Button(AppLanguage.text("发布")) { confirmingPublication = true }
                            .disabled(!snapshot.permits(publication, own: workspace.account))
                    }
                }
            }
            .confirmationDialog(AppLanguage.text("确认向全体群成员发布公告？"),
                                isPresented: $confirmingPublication, titleVisibility: .visible) {
                Button(AppLanguage.text("确认发布")) {
                    guard canPublish, let snapshot, snapshot.permits(publication, own: workspace.account) else { return }
                    showAnnouncementEditor = false
                    submit(publication, from: snapshot)
                }
                Button(AppLanguage.text("取消"), role: .cancel) {}
            } message: {
                Text(verbatim: chat.title)
            }
        }
    }

    private var remarkEditorSheet: some View {
        NavigationStack {
            Form {
                Section {
                    TextField(AppLanguage.text("输入群聊备注"), text: $remarkDraft)
                        .textInputAutocapitalization(.never)
                    if !remarkDraft.isEmpty {
                        Button(AppLanguage.text("清除备注")) { remarkDraft = "" }
                    }
                } header: {
                    Text(AppLanguage.text("备注"))
                } footer: {
                    Text(AppLanguage.text("群聊的备注仅自己可见"))
                    Text("\(remarkDraft.trimmingCharacters(in: .whitespacesAndNewlines).utf8.count) / 256 字节")
                        .monospacedDigit()
                }
            }
            .navigationTitle(AppLanguage.text("备注"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { showRemarkEditor = false }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("保存")) {
                        Task { await saveRemark() }
                    }
                    .disabled(busy || !GroupChange.validRemark(remarkDraft.trimmingCharacters(in: .whitespacesAndNewlines)))
                }
            }
        }
    }

    private func saveRemark() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        switch await workspace.setGroupRemark(room: chat.id, remark: remarkDraft) {
        case .success:
            showRemarkEditor = false
            notice = AppLanguage.text("群聊备注已更新")
            await load()
        case .failure(let err):
            notice = err.message
        }
    }

    private func updateSavedToContacts(_ nextValue: Bool) async {
        guard !savingPreference else { return }
        let previous = savedToContacts
        savedToContacts = nextValue
        savingPreference = true
        defer { savingPreference = false }
        switch await workspace.setGroupSavedToContacts(room: chat.id, saved: nextValue) {
        case .success:
            notice = nextValue ? AppLanguage.text("已保存到通讯录") : AppLanguage.text("已从通讯录移除")
        case .failure(let err):
            savedToContacts = previous
            notice = err.message
        }
    }

    private func submit(_ change: GroupChange, from baseline: GroupManagementSnapshot) {
        guard canEdit, snapshot == baseline, baseline.permits(change, own: workspace.account),
              change.kind != .clearAnnouncement || canClearAnnouncement,
              change.kind != .publishAnnouncement || canPublish else { return }
        editing = nil
        busy = true
        notice = nil
        Task { @MainActor in
            defer { busy = false }
            guard available, scene == .active, snapshot == baseline else { return }
            let result = await store.editGroup(change, from: baseline, using: workspace)
            guard available, scene == .active else { return }
            snapshot = result.observed
            notice = left ? AppLanguage.text("微信已确认退出群聊。") : result.status.title
        }
    }
}

@MainActor
private struct GroupEditSheet: View {
    let kind: GroupChangeKind
    let snapshot: GroupManagementSnapshot
    let store: DemoStore
    let own: String
    let submit: (GroupChange) -> Void

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var name = ""
    @State private var search = ""
    @State private var checked: Set<String> = []
    @State private var reviewing = false

    private var change: GroupChange {
        .init(kind, room: snapshot.room, name: kind.editsText ? name : nil, members: Array(checked))
    }
    private var valid: Bool {
        scene == .active && snapshot.permits(change, own: own) &&
            (kind != .add || checked.allSatisfy(store.canMessageIdentity))
    }

    private var showingReview: Bool { reviewing || (!kind.editsText && !kind.picksMembers) }
    private var confirmTitle: String {
        switch kind {
        case .leave: AppLanguage.text("确认退出")
        case .clearAnnouncement: AppLanguage.text("确认清空")
        case .remove: AppLanguage.text("确认移除")
        default: AppLanguage.text("确认提交")
        }
    }

    var body: some View {
        NavigationStack {
            Group {
                if showingReview {
                    List {
                        Section {
                            LabeledContent(AppLanguage.text("群聊"), value: snapshot.title ?? snapshot.room)
                            if let title = change.name {
                                LabeledContent(kind == .myName ? AppLanguage.text("新群昵称") : AppLanguage.text("新群名称"), value: title.isEmpty ? AppLanguage.text("清除群昵称") : title)
                            }
                        }
                        if kind.picksMembers {
                            Section {
                                ForEach(reviewRows) { LabelledMember(row: $0, selected: nil) }
                            } header: {
                                Text(kind == .add
                                     ? AppLanguage.text("group.members.add", defaultValue: "即将添加 · \(checked.count) 位")
                                     : AppLanguage.text("group.members.remove", defaultValue: "即将移除 · \(checked.count) 位"))
                            } footer: {
                                Text(kind == .add ? AppLanguage.text("是否成功加入，以微信返回的群名单为准。") : AppLanguage.text("移除后，对方不能再参与这个群聊。"))
                            }
                        } else if kind == .clearAnnouncement, let current = snapshot.announcement {
                            Section {
                                Text(verbatim: current).textSelection(.enabled)
                            } header: {
                                Text("将清空以下公告")
                            } footer: {
                                Text("清空后，群成员将无法再从群资料中查看这条公告。")
                            }
                        } else if kind == .leave {
                            Section {
                                Label("退出后无法在该群发送消息", systemImage: "rectangle.portrait.and.arrow.right")
                                Text("这不会删除本机已保存的聊天记录。").foregroundStyle(.secondary)
                            }
                        }
                    }
                } else if kind.editsText {
                    Form {
                        Section {
                            TextField(kind == .rename ? AppLanguage.text("输入新群名称") : AppLanguage.text("输入我在本群的昵称"), text: $name)
                                .textInputAutocapitalization(.never)
                            if kind == .myName, !name.isEmpty {
                                Button(AppLanguage.text("清除群昵称")) { name = "" }
                            }
                        } header: {
                            Text(kind == .rename ? AppLanguage.text("群名称") : AppLanguage.text("群内昵称"))
                        } footer: {
                            if name.utf8.count > 512 { Text("名称过长。") }
                            else { Text(kind == .rename ? AppLanguage.text("群成员会看到更新后的群名称。") : AppLanguage.text("仅对此群生效，留空可清除自定义昵称。")) }
                        }
                    }
                } else {
                    List {
                        Section {
                            let query = PeerSearchQuery(search)
                            let visible = rows.filter { query.matches([$0.name, $0.id] + $0.details) }
                            if visible.isEmpty {
                                ContentUnavailableView("没有可选成员", systemImage: "person.2",
                                                       description: Text(kind == .add ? AppLanguage.text("可在通讯录同步更多联系人。") : AppLanguage.text("没有符合条件的成员。")))
                            }
                            ForEach(visible) { row in
                                Button {
                                    if !checked.insert(row.id).inserted { checked.remove(row.id) }
                                } label: { LabelledMember(row: row, selected: checked.contains(row.id)) }
                                    .buttonStyle(.plain)
                                    .disabled(!checked.contains(row.id) && checked.count >= 40)
                                    .accessibilityAddTraits(checked.contains(row.id) ? .isSelected : [])
                            }
                        } header: {
                            HStack {
                                Text(AppLanguage.text("group.members.picked", defaultValue: "已选 \(checked.count)/40"))
                                Spacer()
                                if !checked.isEmpty { Button("清空") { checked.removeAll() } }
                            }
                        }
                    }
                    .listStyle(.insetGrouped)
                    .searchable(text: $search, prompt: "搜索名称或账号")
                }
            }
            .navigationTitle(showingReview && (kind.editsText || kind.picksMembers) ? AppLanguage.text("核对更改") : kind.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(reviewing ? AppLanguage.text("返回") : AppLanguage.text("取消")) {
                        if reviewing { reviewing = false } else { dismiss() }
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    if showingReview {
                        Button(confirmTitle, role: kind.destructive ? .destructive : nil) {
                            guard valid else { return }
                            submit(change)
                        }
                        .disabled(!valid)
                    } else {
                        Button(AppLanguage.text("下一步")) { reviewing = true }.disabled(!valid)
                    }
                }
            }
        }
        .onAppear {
            if kind == .rename { name = snapshot.title ?? "" }
            if kind == .myName { name = snapshot.myName ?? "" }
        }
    }

    private struct Choice: Identifiable {
        let id: String
        let name: String
        var details: [String] = []
    }

    private struct LabelledMember: View {
        let row: Choice
        let selected: Bool?

        var body: some View {
            HStack(spacing: 12) {
                Image(systemName: "person.crop.circle.fill").font(.title2).foregroundStyle(.tint)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    Text(row.name).foregroundStyle(.primary)
                    if !row.details.isEmpty {
                        Text(verbatim: row.details.joined(separator: " · "))
                            .font(.caption).foregroundStyle(.secondary).lineLimit(2)
                    }
                    if row.id != row.name { Text(row.id).font(.caption).foregroundStyle(.secondary) }
                }
                Spacer(minLength: 8)
                if let selected {
                    Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(selected ? Color.accentColor : Color.secondary).accessibilityHidden(true)
                }
            }
            .contentShape(Rectangle())
        }
    }

    private var rows: [Choice] {
        if kind == .add {
            let current = Set(snapshot.roster.members.map(\.id))
            return store.groupCreationCandidates().filter { !current.contains($0.id) }
                .map { .init(id: $0.id, name: $0.title, details: store.pickerSecondaryNames(for: $0)) }
        }
        let owner = snapshot.roster.members.first { $0.id == own }?.role == .owner
        let presentation = snapshot.roster.projectingNames(onto: store.roster(for: snapshot.room))?.members ?? []
        let labels = Dictionary(uniqueKeysWithValues: presentation.map { ($0.id, $0) })
        return snapshot.roster.members.filter {
            snapshot.canRemove && (owner || $0.role == nil) &&
                GroupChange(.remove, room: snapshot.room, members: [$0.id]).isValid(own: own)
        }.map { labels[$0.id] ?? $0 }.sortedByDirectoryKey { store.memberSortKey($0) }.map { display in
            return Choice(id: display.id, name: display.displayName, details: store.memberSearchDetails(display))
        }
    }

    private var reviewRows: [Choice] {
        let byID = Dictionary(uniqueKeysWithValues: rows.map { ($0.id, $0) })
        return checked.sorted().map { byID[$0] ?? Choice(id: $0, name: $0) }
    }
}

@MainActor
private struct GroupAdvancedManagementView: View {
    let room: String
    let members: [GroupMember]
    let isOwner: Bool
    let workspace: NativeWorkspace

    @State private var requireVerify = false
    @State private var onlyAdminTopic = false
    @State private var topMessages: [ChatRoomTopMsgItem] = []
    @State private var targetUser = ""
    @State private var todoTitle = ""
    @State private var todoIdInput = ""
    @State private var inviteTicket = ""
    @State private var qrToRevoke = ""
    @State private var watchUsers: Set<String> = []
    @State private var confirmTransfer = false
    @State private var busy = false
    @State private var statusMessage: String?

    var body: some View {
        Form {
            Section(AppLanguage.text("进群验证与群名权限")) {
                Toggle(AppLanguage.text("群聊邀请确认（需群主或管理员确认）"), isOn: $requireVerify)
                    .onChange(of: requireVerify) { _, next in
                        Task { await toggleVerify(next) }
                    }
                    .disabled(busy)
                Toggle(AppLanguage.text("仅群主和管理员可修改群聊名称"), isOn: $onlyAdminTopic)
                    .onChange(of: onlyAdminTopic) { _, next in
                        Task { await toggleOnlyAdminTopic(next) }
                    }
                    .disabled(busy)
            }

            Section(AppLanguage.text("群待办与特别关注")) {
                TextField(AppLanguage.text("待办内容（如：请填写接龙）"), text: $todoTitle)
                Button(AppLanguage.text("发起群待办")) {
                    Task { await createTodo() }
                }
                .disabled(busy || todoTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                TextField(AppLanguage.text("待办 ID（完成/撤回用）"), text: $todoIdInput)
                Button(AppLanguage.text("标记群待办完成")) {
                    Task { await replyTodo() }
                }
                .disabled(busy || todoIdInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                if !targetUser.isEmpty {
                    let watched = watchUsers.contains(targetUser)
                    Button(AppLanguage.text(watched ? "取消特别关注所选成员" : "特别关注所选成员（消息强提醒）")) {
                        Task { await toggleWatchMember() }
                    }
                    .disabled(busy)
                }
            }

            Section(AppLanguage.text("进群审批与二维码管理")) {
                TextField(AppLanguage.text("入群审批 Ticket"), text: $inviteTicket)
                Button(AppLanguage.text("通过所选成员入群审批")) {
                    Task { await approveInvite() }
                }
                .disabled(busy || inviteTicket.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || targetUser.isEmpty)

                TextField(AppLanguage.text("要撤销的群二维码内容 / URL"), text: $qrToRevoke)
                Button(AppLanguage.text("撤销当前群二维码"), role: .destructive) {
                    Task { await revokeQRCode() }
                }
                .disabled(busy || qrToRevoke.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }

            Section(AppLanguage.text("群置顶消息")) {
                if topMessages.isEmpty {
                    Text(AppLanguage.text("暂无已读取的置顶消息（可在聊天内长按消息点击「群置顶」）"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(topMessages) { item in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.summary.isEmpty ? AppLanguage.text("置顶消息 #\(item.topId)") : item.summary)
                                    .font(.subheadline)
                                Text(topSenderName(item)).font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button(AppLanguage.text("解除"), role: .destructive) {
                                Task { await unpin(item) }
                            }
                            .buttonStyle(.borderless)
                        }
                    }
                }
            }

            Section(AppLanguage.text("群管理员与转让")) {
                if !members.isEmpty {
                    Picker(AppLanguage.text("选择群成员"), selection: $targetUser) {
                        Text(AppLanguage.text("请选择")).tag("")
                        ForEach(members, id: \.id) { m in
                            Text(m.displayName.isEmpty ? m.id : m.displayName).tag(m.id)
                        }
                    }
                } else {
                    TextField(AppLanguage.text("成员微信号 (wxid)"), text: $targetUser)
                }
                Button(AppLanguage.text("设为管理员")) {
                    guard !busy, !targetUser.isEmpty else { return }
                    busy = true
                    Task { await setAdmin(add: true) }
                }
                .disabled(busy || targetUser.isEmpty)

                Button(AppLanguage.text("移除管理员"), role: .destructive) {
                    guard !busy, !targetUser.isEmpty else { return }
                    busy = true
                    Task { await setAdmin(add: false) }
                }
                .disabled(busy || targetUser.isEmpty)
                if isOwner {
                    Button(AppLanguage.text("转让群主给所选成员"), role: .destructive) {
                        confirmTransfer = true
                    }
                    .disabled(busy || targetUser.isEmpty)
                }
            }

            if let statusMessage {
                Section {
                    Text(statusMessage).font(.footnote).foregroundStyle(.secondary)
                }
            }
        }
        .navigationTitle(AppLanguage.text("群管理进阶"))
        .navigationBarTitleDisplayMode(.inline)
        .task { await loadTop() }
        .alert(AppLanguage.text("确认转让群主？"), isPresented: $confirmTransfer) {
            Button(AppLanguage.text("确认转让"), role: .destructive) {
                Task { await transferOwner() }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: {
            Text(AppLanguage.text("转让后你将失去群主权限，且无法撤销。"))
        }
    }

    private func topSenderName(_ item: ChatRoomTopMsgItem) -> String {
        let id = item.sender.isEmpty ? (item.opUserName ?? "") : item.sender
        if id.isEmpty { return AppLanguage.text("群成员") }
        if let m = members.first(where: { $0.id == id }), !m.displayName.isEmpty { return m.displayName }
        return id.hasPrefix("wxid_") ? AppLanguage.text("群成员") : id
    }

    private func loadTop() async {
        if case .success(let reply) = await workspace.callMobileFeature("chatroom_top_msg_detail", params: [
            "room": room,
            "top_ids": [Int](),
        ]) {
            topMessages = reply.topMessages ?? []
        }
        if case .success(let detailReply) = await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "detail",
            "room": room,
        ]), let ann = detailReply.chatRoomExtra?.announcement, !ann.isEmpty {
            statusMessage = "\(AppLanguage.text("群公告"))：\(ann)"
        }
    }

    private func toggleOnlyAdminTopic(_ on: Bool) async {
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "only_admin_topic",
            "room": room,
            "enabled": on,
        ]) {
        case .success:
            statusMessage = on ? AppLanguage.text("已设为仅群主和管理员可改群名") : AppLanguage.text("已允许所有成员修改群名")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func createTodo() async {
        let t = todoTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "todo_alter",
            "room": room,
            "title": t,
            "enabled": true,
        ]) {
        case .success:
            todoTitle = ""
            statusMessage = AppLanguage.text("已发起群待办")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func replyTodo() async {
        let tid = todoIdInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !tid.isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "todo_reply",
            "room": room,
            "todo_id": tid,
        ]) {
        case .success:
            todoIdInput = ""
            statusMessage = AppLanguage.text("已回复完成群待办")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func toggleWatchMember() async {
        guard !targetUser.isEmpty else { return }
        var next = watchUsers
        if next.contains(targetUser) { next.remove(targetUser) } else { next.insert(targetUser) }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "watch_members",
            "room": room,
            "usernames": Array(next),
        ]) {
        case .success:
            watchUsers = next
            statusMessage = next.contains(targetUser) ? AppLanguage.text("已设为群特别关注成员") : AppLanguage.text("已取消特别关注")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func approveInvite() async {
        guard !targetUser.isEmpty, !inviteTicket.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "approve_invite",
            "room": room,
            "usernames": [targetUser],
            "ticket": inviteTicket.trimmingCharacters(in: .whitespacesAndNewlines),
        ]) {
        case .success:
            inviteTicket = ""
            statusMessage = AppLanguage.text("已通过进群审批")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func revokeQRCode() async {
        let qr = qrToRevoke.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !qr.isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "revoke_qrcode",
            "room": room,
            "qrcode": qr,
        ]) {
        case .success:
            qrToRevoke = ""
            statusMessage = AppLanguage.text("已撤销群二维码")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func unpin(_ item: ChatRoomTopMsgItem) async {
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("chatroom_top_msg", params: [
            "room": room,
            "pin": false,
            "new_msg_id": item.newMsgId,
            "msg_type": item.msgType,
            "summary": item.summary,
            "sender": item.sender,
            "create_time": item.createTime,
            "msg_str_id": "\(item.newMsgId)",
            "client_buf_base64": item.clientBufBase64 ?? "",
        ])
        switch res {
        case .success:
            topMessages.removeAll { $0.id == item.id }
            statusMessage = AppLanguage.text("已解除置顶")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func toggleVerify(_ on: Bool) async {
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("mod_chatroom_access_verify", params: [
            "room": room,
            "require_approval": on,
        ])
        switch res {
        case .success:
            statusMessage = on ? AppLanguage.text("已开启进群验证") : AppLanguage.text("已关闭进群验证")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func setAdmin(add: Bool) async {
        guard !targetUser.isEmpty else {
            busy = false
            return
        }
        busy = true
        statusMessage = nil
        defer { busy = false }
        let res = await workspace.callMobileFeature("set_chatroom_admin", params: [
            "room": room,
            "usernames": [targetUser],
            "add": add,
        ])
        switch res {
        case .success:
            statusMessage = add ? AppLanguage.text("已添加群管理员") : AppLanguage.text("已移除群管理员")
        case .failure(let err):
            statusMessage = err.message
        }
    }

    private func transferOwner() async {
        guard !targetUser.isEmpty else { return }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("transfer_chatroom_owner", params: [
            "room": room,
            "new_owner": targetUser,
        ])
        switch res {
        case .success:
            statusMessage = AppLanguage.text("已转让群主")
        case .failure(let err):
            statusMessage = err.message
        }
    }
}
