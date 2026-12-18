import CoreImage
import SwiftUI
import UIKit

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
    @State private var showWatchMembersPicker = false
    @State private var showUpgradeSheet = false
    @State private var showReportSheet = false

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
                                HStack(spacing: 6) {
                                    Text(snapshot?.title ?? store.currentTitle(chat)).font(.headline)
                                    if chat.id.hasSuffix("@im.chatroom") {
                                        Text(AppLanguage.text("企业微信外部群"))
                                            .font(.caption2.weight(.semibold))
                                            .foregroundStyle(.white)
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.orange, in: Capsule())
                                    }
                                }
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
                            if !chat.id.hasSuffix("@im.chatroom") {
                                let watchedCount = WatchMembersStore.shared.watchedMembers(in: chat.id).count
                                Button {
                                    showWatchMembersPicker = true
                                } label: {
                                    HStack {
                                        Label(AppLanguage.text("折叠群聊仍提醒的成员"), systemImage: "bell.and.waves.left.and.right")
                                            .foregroundStyle(.primary)
                                        Spacer()
                                        Text(watchedCount > 0 ? "\(watchedCount) 人" : AppLanguage.text("未设置"))
                                            .font(.subheadline)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                .disabled(!available || scene != .active)

                                Button {
                                    showUpgradeSheet = true
                                } label: {
                                    Label(AppLanguage.text("升级为企微外部群"), systemImage: "building.2.fill")
                                        .foregroundStyle(.primary)
                                }
                                .disabled(!available || scene != .active)
                            }
                            NavigationLink {
                                GroupAdvancedManagementView(
                                    room: chat.id,
                                    members: snapshot?.roster.members ?? [],
                                    isOwner: snapshot?.roster.members.first { $0.id == workspace.account }?.role == .owner,
                                    workspace: workspace,
                                    store: store
                                )
                            } label: {
                                Label(AppLanguage.text("群管理进阶（管理员 / 置顶 / 验证 / 转让）"), systemImage: "shield.lefthalf.filled")
                            }
                        }
                        Section {
                            Button {
                                showReportSheet = true
                            } label: {
                                Label(AppLanguage.text("投诉该群聊"), systemImage: "exclamationmark.bubble")
                                    .foregroundStyle(.red)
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
                .sheet(isPresented: $showReportSheet) {
                    ReportViolationSheet(
                        workspace: workspace,
                        targetTitle: snapshot?.title ?? store.currentTitle(chat),
                        targetID: chat.id
                    )
                }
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
        .sheet(isPresented: $showWatchMembersPicker) {
            WatchMembersPickerSheet(
                room: chat.id,
                members: snapshot?.roster.members ?? store.roster(for: chat.id)?.members ?? [],
                workspace: workspace,
                store: store
            ) { updated in
                notice = updated.isEmpty
                    ? AppLanguage.text("已清空关注的群成员")
                    : AppLanguage.text("已保存 \(updated.count) 位关注成员（折叠群聊仍提醒）")
            }
        }
        .sheet(isPresented: $showUpgradeSheet) {
            UpgradeToOpenImRoomSheet(room: chat.id, workspace: workspace) { message in
                notice = message
                Task { await load() }
            }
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

private struct GroupTodoItem: Identifiable, Codable, Equatable {
    let id: String
    let title: String
    let createdAt: Date
    var completed: Bool = false
}

@MainActor
private struct GroupAdvancedManagementView: View {
    let room: String
    let members: [GroupMember]
    let isOwner: Bool
    let workspace: NativeWorkspace
    var store: DemoStore? = nil

    @State private var requireVerify = false
    @State private var onlyAdminTopic = false
    @State private var syncedRequireVerify = false
    @State private var syncedOnlyAdminTopic = false
    @State private var isHydrating = false
    @State private var topMessages: [ChatRoomTopMsgItem] = []
    @State private var targetUser = ""
    @State private var todoTitle = ""
    @State private var todoIdInput = ""
    @State private var todos: [GroupTodoItem] = []
    @State private var showManualTodoInput = false
    @State private var inviteTicket = ""
    @State private var inviteInviter = ""
    @State private var qrToRevoke = ""
    @State private var qrImage: UIImage?
    @State private var qrFooterWording: String?
    @State private var qrLoading = false
    @State private var showManualQRInput = false
    @State private var watchUsers: Set<String> = []
    @State private var showWatchMembersPicker = false
    @State private var showUpgradeSheet = false
    @State private var showReportSheet = false
    @State private var confirmTransfer = false
    @State private var confirmRemoveMember = false
    @State private var busy = false
    @State private var statusMessage: String?

    @State private var openImDetail: OpenImChatRoomActionReplyPayload?
    @State private var openImMembers: [OpenImChatRoomMemberPayload] = []
    @State private var refreshingMembers = false
    @State private var inviteSelectedMembers: Set<String> = []
    @State private var inviteManualIds = ""
    @State private var inviteReason = ""
    @State private var showInvitePicker = false

    private var isOpenImRoom: Bool { room.hasSuffix("@im.chatroom") }

    private var effectiveIsOwner: Bool {
        isOwner || (isOpenImRoom && openImDetail?.owner == workspace.account)
    }

    private var effectiveMembers: [GroupMember] {
        if isOpenImRoom && !openImMembers.isEmpty {
            return openImMembers.map { m in
                let label = !m.displayName.isEmpty ? m.displayName : (!m.nickname.isEmpty ? m.nickname : m.username)
                let role: MemberRole? = (m.username == openImDetail?.owner) ? .owner : nil
                return GroupMember(
                    id: m.username,
                    displayName: label,
                    role: role,
                    nickname: m.nickname.isEmpty ? nil : m.nickname
                )
            }
        }
        return members
    }

    private var todosDefaultsKey: String { "xm.chatroom.todos.\(room)" }

    var body: some View {
        Form {
            if isOpenImRoom {
                Section {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 8) {
                            Label(AppLanguage.text("企业微信外部群"), systemImage: "building.2.fill")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Color.orange, in: Capsule())
                            if let count = openImMembers.isEmpty ? nil : openImMembers.count {
                                Text("\(count) \(AppLanguage.text("位成员"))")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                        }
                        if let topic = openImDetail?.topic, !topic.isEmpty {
                            Text(topic)
                                .font(.subheadline.weight(.medium))
                        }
                        Text(AppLanguage.text("已自动识别为 @im.chatroom 外部群。成员刷新、二维码获取与撤销、邀请/移除成员、管理员、转让群主与进群审批将通过企业微信外部群接口执行；普通群的群名权限、群待办、特别关注与群置顶消息不可用。"))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 2)
                }
            }

            Section {
                Toggle(AppLanguage.text("群聊邀请确认（需群主或管理员确认）"), isOn: $requireVerify)
                    .onChange(of: requireVerify) { _, next in
                        guard !isHydrating, next != syncedRequireVerify else { return }
                        Task { await toggleVerify(next) }
                    }
                    .disabled(busy || isOpenImRoom)
                Toggle(AppLanguage.text("仅群主和管理员可修改群聊名称"), isOn: $onlyAdminTopic)
                    .onChange(of: onlyAdminTopic) { _, next in
                        guard !isHydrating, next != syncedOnlyAdminTopic else { return }
                        Task { await toggleOnlyAdminTopic(next) }
                    }
                    .disabled(busy || isOpenImRoom)
            } header: {
                Text(AppLanguage.text("进群验证与群名权限"))
            } footer: {
                if isOpenImRoom {
                    Text(AppLanguage.text("企业微信外部群暂不支持修改普通群进群验证或群名权限（仅 @chatroom 支持）。"))
                }
            }

            Section {
                TextField(AppLanguage.text("待办内容（如：请填写接龙）"), text: $todoTitle)
                Button(AppLanguage.text("发起群待办")) {
                    Task { await createTodo() }
                }
                .disabled(busy || isOpenImRoom || todoTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                if !todos.isEmpty {
                    ForEach(todos) { item in
                        HStack(spacing: 10) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.title)
                                    .font(.subheadline)
                                    .strikethrough(item.completed, color: .secondary)
                                    .foregroundStyle(item.completed ? .secondary : .primary)
                                Text(item.id)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            if item.completed {
                                Label(AppLanguage.text("已完成"), systemImage: "checkmark.circle.fill")
                                    .font(.caption)
                                    .foregroundStyle(.green)
                            } else {
                                Button(AppLanguage.text("完成")) {
                                    Task { await replyTodo(todoId: item.id) }
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.small)
                                .disabled(busy || isOpenImRoom)

                                Button(AppLanguage.text("撤回"), role: .destructive) {
                                    Task { await withdrawTodo(item) }
                                }
                                .buttonStyle(.borderless)
                                .font(.caption)
                                .disabled(busy || isOpenImRoom)
                            }
                        }
                        .contentShape(Rectangle())
                        .onTapGesture {
                            guard !item.completed, !busy, !isOpenImRoom else { return }
                            Task { await replyTodo(todoId: item.id) }
                        }
                    }
                    .onDelete { indexSet in
                        todos.remove(atOffsets: indexSet)
                        persistTodos()
                    }
                }

                DisclosureGroup(AppLanguage.text("手动输入待办 ID"), isExpanded: $showManualTodoInput) {
                    TextField(AppLanguage.text("待办 ID（完成/撤回用）"), text: $todoIdInput)
                    Button(AppLanguage.text("标记群待办完成")) {
                        Task { await replyTodo(todoId: todoIdInput) }
                    }
                    .disabled(busy || isOpenImRoom || todoIdInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                if !isOpenImRoom {
                    Button {
                        showWatchMembersPicker = true
                    } label: {
                        HStack {
                            Label(AppLanguage.text("关注的群成员（折叠群聊仍提醒）"), systemImage: "bell.and.waves.left.and.right")
                                .foregroundStyle(.primary)
                            Spacer()
                            Text(watchUsers.isEmpty ? AppLanguage.text("未设置") : "\(watchUsers.count) 人")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .disabled(busy)
                }
            } header: {
                Text(AppLanguage.text("群待办与特别关注"))
            } footer: {
                if isOpenImRoom {
                    Text(AppLanguage.text("企业微信外部群不支持群待办（todo_alter）和群成员特别关注功能。"))
                } else if !todos.isEmpty {
                    Text(AppLanguage.text("点击列表中的待办或右侧「完成」按钮即可回复完成群待办。"))
                }
            }

            Section(AppLanguage.text("进群审批与二维码管理")) {
                if isOpenImRoom {
                    TextField(AppLanguage.text("邀请人账号 (inviter)"), text: $inviteInviter)
                        .textInputAutocapitalization(.never)
                }
                TextField(AppLanguage.text("入群审批 Ticket"), text: $inviteTicket)
                    .textInputAutocapitalization(.never)
                Button(AppLanguage.text("通过所选成员入群审批")) {
                    Task { await approveInvite() }
                }
                .disabled(
                    busy
                        || inviteTicket.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                        || targetUser.isEmpty
                        || (isOpenImRoom && inviteInviter.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                )

                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        if let qrImage {
                            Image(uiImage: qrImage)
                                .interpolation(.none)
                                .resizable()
                                .scaledToFit()
                                .frame(width: 56, height: 56)
                                .clipShape(RoundedRectangle(cornerRadius: 6))
                        }
                        VStack(alignment: .leading, spacing: 3) {
                            Text(qrLoading
                                 ? AppLanguage.text("正在获取当前群二维码…")
                                 : (qrToRevoke.isEmpty ? AppLanguage.text("未自动识别到二维码内容") : AppLanguage.text("已自动获取当前群二维码")))
                                .font(.subheadline)
                            if !qrToRevoke.isEmpty {
                                Text(qrToRevoke)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .lineLimit(2)
                            } else if let qrFooterWording, !qrFooterWording.isEmpty {
                                Text(qrFooterWording)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        Spacer()
                        Button {
                            Task { await loadQRCodeForRevoke() }
                        } label: {
                            Image(systemName: "arrow.clockwise")
                        }
                        .buttonStyle(.borderless)
                        .disabled(qrLoading || busy)
                    }

                    Button(AppLanguage.text("撤销当前群二维码"), role: .destructive) {
                        Task { await revokeQRCode() }
                    }
                    .disabled(busy || qrLoading || qrToRevoke.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    DisclosureGroup(AppLanguage.text("手动输入或粘贴二维码内容"), isExpanded: $showManualQRInput) {
                        TextField(AppLanguage.text("要撤销的群二维码内容 / URL"), text: $qrToRevoke)
                            .textInputAutocapitalization(.never)
                    }
                }
                .padding(.vertical, 4)
            }

            Section {
                if isOpenImRoom {
                    Text(AppLanguage.text("企业微信外部群暂不支持群置顶消息（chatroom_top_msg）。"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                } else if topMessages.isEmpty {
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
            } header: {
                Text(AppLanguage.text("群置顶消息"))
            }

            if isOpenImRoom {
                Section(AppLanguage.text("企业微信外部群成员管理")) {
                    Button {
                        Task { await refreshOpenImDetail() }
                    } label: {
                        HStack {
                            Label(AppLanguage.text("刷新外部群成员列表"), systemImage: "arrow.clockwise")
                            Spacer()
                            if refreshingMembers {
                                ProgressView().controlSize(.small)
                            } else if !openImMembers.isEmpty {
                                Text("\(openImMembers.count) \(AppLanguage.text("人"))")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                    .disabled(busy || refreshingMembers)

                    if store != nil {
                        Button {
                            showInvitePicker = true
                        } label: {
                            HStack {
                                Text(AppLanguage.text("选择要邀请的好友"))
                                Spacer()
                                Text(inviteSelectedMembers.isEmpty ? AppLanguage.text("未选择") : "\(inviteSelectedMembers.count) \(AppLanguage.text("人"))")
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .disabled(busy)
                    }

                    TextField(AppLanguage.text("手动补充成员账号（逗号或空格分隔）"), text: $inviteManualIds)
                        .textInputAutocapitalization(.never)
                    TextField(AppLanguage.text("邀请附言（可选）"), text: $inviteReason)

                    Button(AppLanguage.text("邀请成员加入外部群")) {
                        Task { await addOpenImMembers() }
                    }
                    .disabled(busy || pendingInviteMembers.isEmpty)

                    if !targetUser.isEmpty {
                        Button(AppLanguage.text("将所选成员移出外部群"), role: .destructive) {
                            confirmRemoveMember = true
                        }
                        .disabled(busy)
                    }
                }
            }

            Section(AppLanguage.text("群管理员与转让")) {
                if !effectiveMembers.isEmpty {
                    Picker(AppLanguage.text("选择群成员"), selection: $targetUser) {
                        Text(AppLanguage.text("请选择")).tag("")
                        ForEach(effectiveMembers, id: \.id) { m in
                            Text(m.displayName.isEmpty ? m.id : m.displayName).tag(m.id)
                        }
                    }
                    .onChange(of: targetUser) { _, next in
                        if isOpenImRoom,
                           inviteInviter.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                           let inv = openImMembers.first(where: { $0.username == next })?.inviterUsername,
                           !inv.isEmpty {
                            inviteInviter = inv
                        }
                    }
                } else {
                    TextField(AppLanguage.text("成员微信号 (wxid)"), text: $targetUser)
                        .textInputAutocapitalization(.never)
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
                if effectiveIsOwner {
                    Button(AppLanguage.text("转让群主给所选成员"), role: .destructive) {
                        confirmTransfer = true
                    }
                    .disabled(busy || targetUser.isEmpty)
                }
            }

            if !isOpenImRoom {
                Section {
                    Button {
                        showUpgradeSheet = true
                    } label: {
                        Label(AppLanguage.text("升级为企微外部群"), systemImage: "building.2.fill")
                    }
                    .disabled(busy)
                } header: {
                    Text(AppLanguage.text("群类型升级"))
                } footer: {
                    Text(AppLanguage.text("将当前普通微信群升级为企业微信外部群，升级前会先拉取微信端升级说明与确认票据。"))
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
        .task {
            watchUsers = WatchMembersStore.shared.watchedMembers(in: room)
            loadPersistedTodos()
            await loadInitialData()
        }
        .sheet(isPresented: $showInvitePicker) {
            openImInvitePickerSheet
        }
        .sheet(isPresented: $showWatchMembersPicker) {
            WatchMembersPickerSheet(
                room: room,
                members: effectiveMembers,
                workspace: workspace,
                store: store
            ) { updated in
                watchUsers = updated
                statusMessage = updated.isEmpty
                    ? AppLanguage.text("已清空群特别关注成员")
                    : AppLanguage.text("已更新 \(updated.count) 位关注成员")
            }
        }
        .sheet(isPresented: $showUpgradeSheet) {
            UpgradeToOpenImRoomSheet(room: room, workspace: workspace) { message in
                statusMessage = message
            }
        }
        .alert(AppLanguage.text("确认转让群主？"), isPresented: $confirmTransfer) {
            Button(AppLanguage.text("确认转让"), role: .destructive) {
                Task { await transferOwner() }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: {
            Text(AppLanguage.text("转让后你将失去群主权限，且无法撤销。"))
        }
        .alert(AppLanguage.text("确认移出该群成员？"), isPresented: $confirmRemoveMember) {
            Button(AppLanguage.text("确认移出"), role: .destructive) {
                Task { await removeOpenImMember() }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: {
            Text(AppLanguage.text("移出后，该成员将退出当前企业微信外部群。"))
        }
    }

    private var pendingInviteMembers: [String] {
        let manual = inviteManualIds
            .split { $0 == "," || $0 == "，" || $0.isWhitespace }
            .map { String($0).trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        var seen = Set<String>()
        var combined: [String] = []
        for id in Array(inviteSelectedMembers).sorted() + manual {
            if seen.insert(id).inserted {
                combined.append(id)
            }
        }
        return combined
    }

    @ViewBuilder
    private var openImInvitePickerSheet: some View {
        let existing = Set(effectiveMembers.map(\.id))
        let candidates = (store?.groupCreationCandidates() ?? []).filter { !existing.contains($0.id) }
        NavigationStack {
            List {
                if candidates.isEmpty {
                    ContentUnavailableView(AppLanguage.text("没有可选好友"), systemImage: "person.2")
                } else {
                    ForEach(candidates) { candidate in
                        let picked = inviteSelectedMembers.contains(candidate.id)
                        Button {
                            if picked { inviteSelectedMembers.remove(candidate.id) }
                            else { inviteSelectedMembers.insert(candidate.id) }
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: picked ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(picked ? Color.accentColor : .secondary)
                                if let store {
                                    Avatar(chat: candidate, size: 34, store: store, workspace: workspace)
                                    Text(store.currentTitle(candidate))
                                        .foregroundStyle(.primary)
                                } else {
                                    Text(candidate.title)
                                        .foregroundStyle(.primary)
                                }
                                Spacer()
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("选择邀请成员"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("完成")) { showInvitePicker = false }
                }
            }
        }
    }

    private func topSenderName(_ item: ChatRoomTopMsgItem) -> String {
        let id = item.sender.isEmpty ? (item.opUserName ?? "") : item.sender
        if id.isEmpty { return AppLanguage.text("群成员") }
        if let m = effectiveMembers.first(where: { $0.id == id }), !m.displayName.isEmpty { return m.displayName }
        return id.hasPrefix("wxid_") ? AppLanguage.text("群成员") : id
    }

    private func hydrateToggles(verify: Bool, onlyAdmin: Bool) {
        isHydrating = true
        syncedRequireVerify = verify
        syncedOnlyAdminTopic = onlyAdmin
        requireVerify = verify
        onlyAdminTopic = onlyAdmin
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
            isHydrating = false
        }
    }

    private func loadInitialData() async {
        if isOpenImRoom {
            await refreshOpenImDetail()
            await loadQRCodeForRevoke()
            return
        }
        await loadTop()
        await loadQRCodeForRevoke()
    }

    private func loadTop() async {
        guard !isOpenImRoom else { return }
        if case .success(let reply) = await workspace.callMobileFeature("chatroom_top_msg_detail", params: [
            "room": room,
            "top_ids": [Int](),
        ]) {
            topMessages = reply.topMessages ?? []
        }
        if case .success(let detailReply) = await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "detail",
            "room": room,
        ]), let extra = detailReply.chatRoomExtra {
            let nextVerify = extra.requireVerify ?? false
            let nextOnlyAdmin = extra.onlyAdminTopic ?? ((extra.chatroomStatus & 0x8000_0000) != 0)
            hydrateToggles(verify: nextVerify, onlyAdmin: nextOnlyAdmin)
            if let ann = extra.announcement, !ann.isEmpty {
                statusMessage = "\(AppLanguage.text("群公告"))：\(ann)"
            }
        }
    }

    private func refreshOpenImDetail() async {
        guard isOpenImRoom, !refreshingMembers else { return }
        refreshingMembers = true
        defer { refreshingMembers = false }
        switch await workspace.callMobileFeature("openim_chatroom_action", params: [
            "op": "detail",
            "room": room,
        ]) {
        case .success(let reply):
            if let detail = reply.openimChatroom {
                openImDetail = detail
                if let list = detail.members, !list.isEmpty {
                    openImMembers = list
                }
                if let ann = detail.announcement, !ann.isEmpty {
                    statusMessage = "\(AppLanguage.text("群公告"))：\(ann)"
                }
            }
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func loadQRCodeForRevoke() async {
        guard !qrLoading else { return }
        qrLoading = true
        defer { qrLoading = false }
        if isOpenImRoom {
            switch await workspace.callMobileFeature("openim_chatroom_action", params: [
                "op": "qrcode",
                "room": room,
            ]) {
            case .success(let reply):
                if let payload = reply.openimChatroom {
                    qrFooterWording = payload.footerWording
                    if let b64 = payload.qrcodeBase64,
                       let data = Data(base64Encoded: b64),
                       let image = UIImage(data: data) {
                        qrImage = image
                        if let decoded = decodeQRCodeString(from: image), !decoded.isEmpty {
                            qrToRevoke = decoded
                        }
                    }
                }
            case .failure(let err):
                statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
        } else {
            switch await workspace.loadGroupQRCode(room: room) {
            case .success(let payload):
                qrFooterWording = payload.footerWording
                if let data = Data(base64Encoded: payload.imageBase64),
                   let image = UIImage(data: data) {
                    qrImage = image
                    if let revokeId = payload.revokeId, !revokeId.isEmpty {
                        qrToRevoke = revokeId
                    } else if let decoded = decodeQRCodeString(from: image), !decoded.isEmpty {
                        qrToRevoke = decoded
                    }
                } else if let revokeId = payload.revokeId, !revokeId.isEmpty {
                    qrToRevoke = revokeId
                }
            case .failure(let err):
                statusMessage = err.message
            }
        }
    }

    private func decodeQRCodeString(from image: UIImage) -> String? {
        guard let ciImage = CIImage(image: image),
              let detector = CIDetector(
                ofType: CIDetectorTypeQRCode,
                context: nil,
                options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]
              ) else {
            return nil
        }
        for feature in detector.features(in: ciImage) {
            if let qrFeature = feature as? CIQRCodeFeature,
               let msg = qrFeature.messageString?.trimmingCharacters(in: .whitespacesAndNewlines),
               !msg.isEmpty {
                return msg
            }
        }
        return nil
    }

    private func loadPersistedTodos() {
        guard let data = UserDefaults.standard.data(forKey: todosDefaultsKey),
              let saved = try? JSONDecoder().decode([GroupTodoItem].self, from: data) else {
            todos = []
            return
        }
        todos = saved
    }

    private func persistTodos() {
        if let data = try? JSONEncoder().encode(todos) {
            UserDefaults.standard.set(data, forKey: todosDefaultsKey)
        }
    }

    private func toggleOnlyAdminTopic(_ on: Bool) async {
        guard !isOpenImRoom else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "only_admin_topic",
            "room": room,
            "enabled": on,
        ]) {
        case .success:
            syncedOnlyAdminTopic = on
            statusMessage = on ? AppLanguage.text("已设为仅群主和管理员可改群名") : AppLanguage.text("已允许所有成员修改群名")
        case .failure(let err):
            hydrateToggles(verify: syncedRequireVerify, onlyAdmin: syncedOnlyAdminTopic)
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func createTodo() async {
        guard !isOpenImRoom else { return }
        let t = todoTitle.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !t.isEmpty else { return }
        let generatedId = "todo_\(Int(Date().timeIntervalSince1970))_\(UUID().uuidString.prefix(4))"
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "todo_alter",
            "room": room,
            "todo_id": generatedId,
            "title": t,
            "enabled": true,
        ]) {
        case .success:
            todoTitle = ""
            todos.insert(GroupTodoItem(id: generatedId, title: t, createdAt: Date()), at: 0)
            persistTodos()
            statusMessage = AppLanguage.text("已发起群待办")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func withdrawTodo(_ item: GroupTodoItem) async {
        guard !isOpenImRoom else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "todo_alter",
            "room": room,
            "todo_id": item.id,
            "title": item.title,
            "enabled": false,
        ]) {
        case .success:
            todos.removeAll { $0.id == item.id }
            persistTodos()
            statusMessage = AppLanguage.text("已撤回群待办")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func replyTodo(todoId: String) async {
        guard !isOpenImRoom else { return }
        let tid = todoId.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !tid.isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "todo_reply",
            "room": room,
            "todo_id": tid,
        ]) {
        case .success:
            if tid == todoIdInput.trimmingCharacters(in: .whitespacesAndNewlines) {
                todoIdInput = ""
            }
            if let idx = todos.firstIndex(where: { $0.id == tid }) {
                todos[idx].completed = true
                persistTodos()
            }
            statusMessage = AppLanguage.text("已回复完成群待办")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func toggleWatchMember() async {
        guard !isOpenImRoom, !targetUser.isEmpty else { return }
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
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func approveInvite() async {
        let ticket = inviteTicket.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !targetUser.isEmpty, !ticket.isEmpty else { return }
        if isOpenImRoom {
            let inviter = inviteInviter.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !inviter.isEmpty else { return }
            busy = true
            defer { busy = false }
            switch await workspace.callMobileFeature("openim_chatroom_action", params: [
                "op": "approve_invite",
                "room": room,
                "members": [targetUser],
                "inviter": inviter,
                "ticket": ticket,
            ]) {
            case .success:
                inviteTicket = ""
                statusMessage = AppLanguage.text("已通过外部群进群审批")
                await refreshOpenImDetail()
            case .failure(let err):
                statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
            return
        }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "approve_invite",
            "room": room,
            "usernames": [targetUser],
            "ticket": ticket,
        ]) {
        case .success:
            inviteTicket = ""
            statusMessage = AppLanguage.text("已通过进群审批")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func revokeQRCode() async {
        let qr = qrToRevoke.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !qr.isEmpty else { return }
        busy = true
        defer { busy = false }
        if isOpenImRoom {
            switch await workspace.callMobileFeature("openim_chatroom_action", params: [
                "op": "revoke_qrcode",
                "room": room,
                "desc_or_qrcode": qr,
            ]) {
            case .success:
                qrToRevoke = ""
                qrImage = nil
                statusMessage = AppLanguage.text("已撤销外部群二维码")
                await loadQRCodeForRevoke()
            case .failure(let err):
                statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
            return
        }
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "revoke_qrcode",
            "room": room,
            "qrcode": qr,
        ]) {
        case .success:
            qrToRevoke = ""
            qrImage = nil
            statusMessage = AppLanguage.text("已撤销群二维码")
            await loadQRCodeForRevoke()
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func addOpenImMembers() async {
        guard isOpenImRoom else { return }
        let membersToAdd = pendingInviteMembers
        guard !membersToAdd.isEmpty else { return }
        busy = true
        defer { busy = false }
        var params: [String: Any] = [
            "op": "add_members",
            "room": room,
            "members": membersToAdd,
        ]
        let desc = inviteReason.trimmingCharacters(in: .whitespacesAndNewlines)
        if !desc.isEmpty {
            params["desc_or_qrcode"] = desc
        }
        switch await workspace.callMobileFeature("openim_chatroom_action", params: params) {
        case .success(let reply):
            inviteSelectedMembers = []
            inviteManualIds = ""
            inviteReason = ""
            let popup = reply.openimChatroom?.popupWording
            statusMessage = (popup?.isEmpty == false) ? popup : AppLanguage.text("已发送外部群邀请")
            await refreshOpenImDetail()
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func removeOpenImMember() async {
        guard isOpenImRoom, !targetUser.isEmpty else { return }
        let removedUser = targetUser
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("openim_chatroom_action", params: [
            "op": "del_members",
            "room": room,
            "members": [removedUser],
        ]) {
        case .success:
            if targetUser == removedUser { targetUser = "" }
            statusMessage = AppLanguage.text("已将成员移出外部群")
            await refreshOpenImDetail()
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func unpin(_ item: ChatRoomTopMsgItem) async {
        guard !isOpenImRoom else { return }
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
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func toggleVerify(_ on: Bool) async {
        guard !isOpenImRoom else { return }
        busy = true
        defer { busy = false }
        let res = await workspace.callMobileFeature("mod_chatroom_access_verify", params: [
            "room": room,
            "require_approval": on,
        ])
        switch res {
        case .success:
            syncedRequireVerify = on
            statusMessage = on ? AppLanguage.text("已开启进群验证") : AppLanguage.text("已关闭进群验证")
        case .failure(let err):
            hydrateToggles(verify: syncedRequireVerify, onlyAdmin: syncedOnlyAdminTopic)
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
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
        if isOpenImRoom {
            let res = await workspace.callMobileFeature("openim_chatroom_action", params: [
                "op": add ? "add_admin" : "del_admin",
                "room": room,
                "members": [targetUser],
            ])
            switch res {
            case .success:
                statusMessage = add ? AppLanguage.text("已添加外部群管理员") : AppLanguage.text("已移除外部群管理员")
                await refreshOpenImDetail()
            case .failure(let err):
                statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
            return
        }
        let res = await workspace.callMobileFeature("set_chatroom_admin", params: [
            "room": room,
            "usernames": [targetUser],
            "add": add,
        ])
        switch res {
        case .success:
            statusMessage = add ? AppLanguage.text("已添加群管理员") : AppLanguage.text("已移除群管理员")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func transferOwner() async {
        guard !targetUser.isEmpty else { return }
        busy = true
        defer { busy = false }
        if isOpenImRoom {
            let res = await workspace.callMobileFeature("openim_chatroom_action", params: [
                "op": "transfer_owner",
                "room": room,
                "members": [targetUser],
            ])
            switch res {
            case .success:
                statusMessage = AppLanguage.text("已转让外部群群主")
                await refreshOpenImDetail()
            case .failure(let err):
                statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
            }
            return
        }
        let res = await workspace.callMobileFeature("transfer_chatroom_owner", params: [
            "room": room,
            "new_owner": targetUser,
        ])
        switch res {
        case .success:
            statusMessage = AppLanguage.text("已转让群主")
        case .failure(let err):
            statusMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

// MARK: - 关注群成员持久化 & 可视化选择 / 普通群升级企微外部群

@MainActor
@Observable
final class WatchMembersStore {
    static let shared = WatchMembersStore()

    private let defaultsKey = "xm.chatroom.watch_members.v1"
    private var byRoom: [String: Set<String>] = [:]

    private init() {
        load()
    }

    func watchedMembers(in room: String) -> Set<String> {
        byRoom[room] ?? []
    }

    func isWatched(_ username: String, in room: String) -> Bool {
        byRoom[room]?.contains(username) ?? false
    }

    func setWatched(_ usernames: Set<String>, in room: String) {
        guard !room.isEmpty else { return }
        if usernames.isEmpty {
            byRoom.removeValue(forKey: room)
        } else {
            byRoom[room] = usernames
        }
        save()
    }

    private func load() {
        guard let data = UserDefaults.standard.data(forKey: defaultsKey),
              let decoded = try? JSONDecoder().decode([String: [String]].self, from: data) else {
            return
        }
        byRoom = decoded.mapValues { Set($0) }
    }

    private func save() {
        let serializable = byRoom.mapValues { Array($0).sorted() }
        if let data = try? JSONEncoder().encode(serializable) {
            UserDefaults.standard.set(data, forKey: defaultsKey)
        }
    }
}

@MainActor
struct WatchMembersPickerSheet: View {
    let room: String
    let members: [GroupMember]
    let workspace: NativeWorkspace
    var store: DemoStore? = nil
    var onSaved: ((Set<String>) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var selected: Set<String> = []
    @State private var saving = false
    @State private var errorMessage: String?

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 14), count: 4)

    private var selectableMembers: [GroupMember] {
        let own = workspace.account
        let base = members.filter { $0.id.caseInsensitiveCompare(own) != .orderedSame }
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return base }
        if let store {
            return store.matchingGroupMembers(base, query: trimmed)
        }
        return base.filter {
            $0.displayName.localizedStandardContains(trimmed) || $0.id.localizedStandardContains(trimmed)
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    Text(AppLanguage.text("设置群聊免打扰或折叠后，收到以下关注成员的消息仍会提醒你。"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 16)

                    if let errorMessage {
                        Label(errorMessage, systemImage: "exclamationmark.triangle")
                            .font(.footnote)
                            .foregroundStyle(.red)
                            .padding(.horizontal, 16)
                    }

                    HStack {
                        Text(AppLanguage.text("已选 \(selected.count) 位成员"))
                            .font(.subheadline.weight(.medium))
                        Spacer()
                        Button(AppLanguage.text("全选")) {
                            selected.formUnion(selectableMembers.map(\.id))
                        }
                        .font(.caption)
                        .disabled(saving || selectableMembers.isEmpty)
                        if !selected.isEmpty {
                            Button(AppLanguage.text("清空")) {
                                selected.removeAll()
                            }
                            .font(.caption)
                            .disabled(saving)
                        }
                    }
                    .padding(.horizontal, 16)

                    if selectableMembers.isEmpty {
                        ContentUnavailableView(
                            members.isEmpty ? AppLanguage.text("暂无群成员资料") : AppLanguage.text("没有匹配成员"),
                            systemImage: "person.2"
                        )
                        .padding(.top, 24)
                    } else {
                        LazyVGrid(columns: columns, spacing: 16) {
                            ForEach(selectableMembers) { member in
                                let picked = selected.contains(member.id)
                                let memberChat = store?.profileForMember(member.id, in: room)
                                    ?? Chat(id: member.id, title: member.displayName, symbol: "person.fill", tint: 0, group: false)
                                Button {
                                    if !selected.insert(member.id).inserted {
                                        selected.remove(member.id)
                                    }
                                } label: {
                                    VStack(spacing: 6) {
                                        ZStack(alignment: .topTrailing) {
                                            Avatar(chat: memberChat, size: 52, store: store, workspace: workspace, room: room)
                                                .overlay(
                                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                                        .stroke(picked ? Color.accentColor : Color.clear, lineWidth: 2.5)
                                                )
                                            Image(systemName: picked ? "checkmark.circle.fill" : "circle")
                                                .font(.system(size: 16, weight: .semibold))
                                                .foregroundStyle(picked ? Color.accentColor : Color.secondary)
                                                .background(Color(.systemBackground), in: Circle())
                                                .offset(x: 4, y: -4)
                                        }
                                        Text(member.displayName.isEmpty ? member.id : member.displayName)
                                            .font(.caption2)
                                            .foregroundStyle(picked ? .primary : .secondary)
                                            .lineLimit(1)
                                    }
                                    .frame(maxWidth: .infinity)
                                }
                                .buttonStyle(.plain)
                                .disabled(saving)
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                }
                .padding(.vertical, 12)
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索群成员"))
            .navigationTitle(AppLanguage.text("关注的群成员"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                        .disabled(saving)
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(saving ? AppLanguage.text("保存中…") : AppLanguage.text("保存")) {
                        Task { await saveWatchedMembers() }
                    }
                    .disabled(saving)
                }
            }
            .onAppear {
                selected = WatchMembersStore.shared.watchedMembers(in: room)
            }
        }
    }

    private func saveWatchedMembers() async {
        guard !saving else { return }
        saving = true
        errorMessage = nil
        defer { saving = false }

        let sorted = Array(selected).sorted()
        switch await workspace.callMobileFeature("chat_room_extra_action", params: [
            "op": "watch_members",
            "room": room,
            "usernames": sorted,
        ]) {
        case .success:
            WatchMembersStore.shared.setWatched(selected, in: room)
            onSaved?(selected)
            dismiss()
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}

@MainActor
struct UpgradeToOpenImRoomSheet: View {
    let room: String
    let workspace: NativeWorkspace
    var onUpgraded: ((String) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var loadingInfo = false
    @State private var upgrading = false
    @State private var upgradeTicket: String?
    @State private var infoWording: String?
    @State private var errorMessage: String?

    var body: some View {
        NavigationStack {
            List {
                Section(AppLanguage.text("升级说明与注意事项")) {
                    if loadingInfo {
                        HStack(spacing: 10) {
                            ProgressView().controlSize(.small)
                            Text(AppLanguage.text("正在向微信核对升级条件…"))
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                    } else {
                        if let infoWording, !infoWording.isEmpty {
                            Text(infoWording)
                                .font(.subheadline)
                        } else {
                            Text(AppLanguage.text("升级后，该群将转为企业微信外部群，支持企业微信联系人在群内协作，并受企业群管理规则约束。"))
                                .font(.subheadline)
                        }
                        VStack(alignment: .leading, spacing: 6) {
                            Label(AppLanguage.text("升级操作不可逆，无法降回普通微信群。"), systemImage: "exclamationmark.triangle.fill")
                                .font(.caption)
                                .foregroundStyle(.orange)
                            Label(AppLanguage.text("仅群主或满足条件的群聊可成功升级。"), systemImage: "info.circle")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        .padding(.vertical, 2)
                    }
                }

                if let upgradeTicket, !upgradeTicket.isEmpty {
                    Section(AppLanguage.text("升级凭证")) {
                        Text(upgradeTicket)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                }

                if let errorMessage {
                    Section {
                        Label(errorMessage, systemImage: "xmark.circle.fill")
                            .font(.footnote)
                            .foregroundStyle(.red)
                    }
                }

                Section {
                    Button {
                        Task { await confirmUpgrade() }
                    } label: {
                        HStack {
                            Spacer()
                            if upgrading {
                                ProgressView().padding(.trailing, 6)
                            }
                            Text(upgrading ? AppLanguage.text("正在升级…") : AppLanguage.text("确认升级为企微外部群"))
                                .fontWeight(.semibold)
                            Spacer()
                        }
                    }
                    .disabled(loadingInfo || upgrading || workspace.phase != .connected)
                }
            }
            .listStyle(.insetGrouped)
            .navigationTitle(AppLanguage.text("升级为企微外部群"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                        .disabled(upgrading)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        Task { await fetchUpgradeInfo() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(loadingInfo || upgrading)
                }
            }
            .task {
                await fetchUpgradeInfo()
            }
        }
    }

    private func fetchUpgradeInfo() async {
        guard !loadingInfo else { return }
        loadingInfo = true
        errorMessage = nil
        defer { loadingInfo = false }

        switch await workspace.callMobileFeature("openim_chatroom_action", params: [
            "op": "upgrade_info",
            "room": room,
        ]) {
        case .success(let reply):
            upgradeTicket = reply.openimChatroom?.upgradeTicket
            infoWording = reply.openimChatroom?.popupWording
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }

    private func confirmUpgrade() async {
        guard !upgrading else { return }
        upgrading = true
        errorMessage = nil
        defer { upgrading = false }

        var params: [String: Any] = [
            "op": "upgrade_openim",
            "room": room,
        ]
        if let upgradeTicket, !upgradeTicket.isEmpty {
            params["ticket"] = upgradeTicket
        }

        switch await workspace.callMobileFeature("openim_chatroom_action", params: params) {
        case .success(let reply):
            let msg = (reply.openimChatroom?.popupWording?.isEmpty == false)
                ? reply.openimChatroom!.popupWording!
                : AppLanguage.text("已提交升级为企微外部群")
            onUpgraded?(msg)
            dismiss()
        case .failure(let err):
            errorMessage = MobileFeatureError.friendly(err.message) ?? err.message
        }
    }
}
