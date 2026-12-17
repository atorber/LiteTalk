import ChatCore
import SwiftUI

// MARK: - 通讯录标签（复刻微信：未设置标签的朋友、标签列表、底部「新建 / 管理」）

private let labelLinkBlue = Color(red: 0.34, green: 0.42, blue: 0.58)

@MainActor
struct ContactLabelsPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @Environment(\.scenePhase) private var scene
    @State private var query = ""
    @State private var refreshing = false
    @State private var editing = false
    @State private var selected: Set<UInt32> = []
    @State private var showCreate = false
    @State private var confirmDelete = false
    @State private var notice: String?

    private var visible: Bool { workspace.phase == .connected && workspace.appInForeground && workspace.inbox === store }

    private var filteredLabels: [ContactLabel] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let all = store.contactLabels()
        return trimmed.isEmpty ? all : all.filter { $0.name.localizedStandardContains(trimmed) }
    }

    private func names(_ rows: [Chat], limit: Int) -> String {
        rows.prefix(limit).map { store.currentTitle($0) }.joined(separator: ", ")
    }

    var body: some View {
        Group {
            if !visible {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock",
                                       description: Text(AppLanguage.text("重新连接后可查看联系人标签。")))
            } else {
                list
            }
        }
        .navigationTitle(AppLanguage.text("通讯录标签"))
        .navigationBarTitleDisplayMode(.inline)
        .alert(AppLanguage.text("标签"), isPresented: Binding(get: { notice != nil }, set: { if !$0 { notice = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { notice = nil }
        } message: { Text(notice ?? "") }
        .alert(AppLanguage.text("删除所选标签？"), isPresented: $confirmDelete) {
            Button(AppLanguage.text("删除"), role: .destructive) {
                let ids = Array(selected)
                Task { await delete(ids) }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: { Text(AppLanguage.text("删除标签不会删除联系人。")) }
        .sheet(isPresented: $showCreate) {
            CreateLabelSheet(store: store, workspace: workspace) { name, users in
                Task { await create(name: name, users: users) }
            }
        }
    }

    private var list: some View {
        let untagged = store.untaggedRegularFriends(excluding: workspace.account)
        return List {
            if refreshing {
                HStack(spacing: 10) {
                    ProgressView()
                    Text(AppLanguage.text("正在同步标签…")).font(.footnote).foregroundStyle(.secondary)
                }
            }
            if !editing, query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                Section {
                    NavigationLink {
                        UntaggedFriendsPanel(store: store, workspace: workspace)
                    } label: {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 4) {
                                Text(AppLanguage.text("未设置标签的朋友"))
                                Text("(\(untagged.count))").foregroundStyle(.secondary)
                            }
                            if !untagged.isEmpty {
                                Text(verbatim: names(untagged, limit: 12))
                                    .font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                        .padding(.vertical, 2)
                    }
                }
            }
            Section {
                if filteredLabels.isEmpty {
                    ContentUnavailableView(AppLanguage.text("暂无联系人标签"), systemImage: "tag",
                                           description: Text(AppLanguage.text("点击左下角「新建」创建标签。")))
                } else {
                    ForEach(filteredLabels) { label in
                        labelRow(label)
                    }
                }
            }
        }
        .listStyle(.plain)
        .searchable(text: $query, prompt: AppLanguage.text("搜索"))
        .safeAreaInset(edge: .bottom, spacing: 0) { bottomBar }
        .refreshable { await reload() }
        .task(id: workspace.lease) {
            if store.contactLabels().isEmpty || !store.pendingContactLabelPeers().isEmpty { await reload() }
        }
    }

    @ViewBuilder
    private func labelRow(_ label: ContactLabel) -> some View {
        let members = store.contacts(inLabel: label.id)
        let content = VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 4) {
                Text(verbatim: label.name)
                Text("(\(members.count))").foregroundStyle(.secondary)
            }
            if !members.isEmpty {
                Text(verbatim: names(members, limit: 15))
                    .font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
            }
        }
        .padding(.vertical, 2)
        if editing {
            Button {
                if !selected.insert(label.id).inserted { selected.remove(label.id) }
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: selected.contains(label.id) ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(selected.contains(label.id) ? Color.red : .secondary)
                    content
                    Spacer()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        } else {
            NavigationLink {
                LabelMembersPanel(label: label, store: store, workspace: workspace)
            } label: { content }
            .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                Button(AppLanguage.text("删除"), role: .destructive) {
                    selected = [label.id]
                    confirmDelete = true
                }
            }
        }
    }

    private var bottomBar: some View {
        HStack {
            if editing {
                Button(role: .destructive) {
                    confirmDelete = true
                } label: {
                    Text("\(AppLanguage.text("删除"))（\(selected.count)）")
                }
                .disabled(selected.isEmpty)
                Spacer()
                Button(AppLanguage.text("完成")) {
                    editing = false
                    selected = []
                }
                .foregroundStyle(labelLinkBlue)
            } else {
                Button(AppLanguage.text("新建")) { showCreate = true }
                    .foregroundStyle(labelLinkBlue)
                    .disabled(refreshing || scene != .active)
                Spacer()
                Button(AppLanguage.text("管理")) { editing = true }
                    .foregroundStyle(labelLinkBlue)
                    .disabled(store.contactLabels().isEmpty)
            }
        }
        .font(.body)
        .padding(.horizontal, 20)
        .frame(height: 50)
        .background(.bar)
    }

    private func reload() async {
        guard !refreshing, visible else { return }
        refreshing = true
        defer { refreshing = false }
        if !(await workspace.refreshContactLabels()) {
            notice = AppLanguage.text("暂时未能刷新标签列表，已保留本机缓存。")
        }
        await workspace.refreshMissingContactLabels(in: store)
    }

    private func create(name: String, users: [String]) async {
        refreshing = true
        defer { refreshing = false }
        switch await workspace.callMobileFeature("contact_label_manage", params: [
            "op": "create", "name": name, "usernames": users,
        ]) {
        case .success:
            _ = await workspace.refreshContactLabels()
            if !users.isEmpty, let created = store.contactLabels().first(where: { $0.name == name }) {
                store.applyLabelMembership(label: created.id, peers: users, add: true)
            }
        case .failure(let error):
            notice = error.message
        }
    }

    private func delete(_ ids: [UInt32]) async {
        guard !ids.isEmpty else { return }
        refreshing = true
        defer { refreshing = false }
        switch await workspace.callMobileFeature("contact_label_manage", params: [
            "op": "delete", "label_ids": ids,
        ]) {
        case .success:
            store.removeLabelsFromAllContacts(Set(ids))
            _ = await workspace.refreshContactLabels()
            selected = []
            if store.contactLabels().isEmpty { editing = false }
        case .failure(let error):
            notice = error.message
        }
    }
}

// MARK: - 新建标签

@MainActor
private struct CreateLabelSheet: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    let onSave: (String, [String]) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var members: [String] = []
    @State private var picking = false

    private var clean: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField(AppLanguage.text("标签名称"), text: $name)
                        .autocorrectionDisabled().textInputAutocapitalization(.never)
                } footer: {
                    if clean.utf16.count > 36 {
                        Text(AppLanguage.text("标签名称过长，请缩短后重试。")).foregroundStyle(.orange)
                    } else if !clean.isEmpty && !DirectoryToolChange.labelName(clean) {
                        Text(AppLanguage.text("标签名称不能包含逗号、顿号、分号或换行。")).foregroundStyle(.orange)
                    } else if store.contactLabels().contains(where: { $0.name == clean }) {
                        Text(AppLanguage.text("已有同名标签。")).foregroundStyle(.orange)
                    }
                }
                Section {
                    Button {
                        picking = true
                    } label: {
                        HStack {
                            Text(AppLanguage.text("添加成员"))
                            Spacer()
                            Text("\(members.count)").foregroundStyle(.secondary)
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.tertiary)
                        }
                    }
                    .foregroundStyle(.primary)
                }
            }
            .navigationTitle(AppLanguage.text("新建标签"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(AppLanguage.text("取消")) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(AppLanguage.text("保存")) {
                        onSave(clean, members)
                        dismiss()
                    }
                    .disabled(clean.isEmpty || clean.utf16.count > 36 || !DirectoryToolChange.labelName(clean)
                              || store.contactLabels().contains(where: { $0.name == clean }))
                }
            }
            .sheet(isPresented: $picking) {
                FriendMultiPickerSheet(
                    title: AppLanguage.text("添加成员"),
                    confirmTitle: AppLanguage.text("完成"),
                    candidates: store.untaggedRegularFriends(excluding: workspace.account)
                        + store.directContactsForPicker().filter { chat in
                            !chat.id.contains("@") && !(store.snapshot.directory?.contacts[chat.id]?.labelIds ?? []).isEmpty
                        },
                    store: store,
                    workspace: workspace
                ) { ids in members = ids }
            }
        }
    }
}

// MARK: - 未设置标签的朋友

@MainActor
struct UntaggedFriendsPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace
    @State private var query = ""

    var body: some View {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        let rows = store.untaggedRegularFriends(excluding: workspace.account).filter {
            q.isEmpty || store.currentTitle($0).localizedStandardContains(q) || $0.id.localizedStandardContains(q)
        }
        List {
            if rows.isEmpty {
                ContentUnavailableView(AppLanguage.text("所有朋友都已设置标签"), systemImage: "tag")
            } else {
                ForEach(rows) { chat in
                    NavigationLink {
                        DirectoryToolsPanel(peer: chat.id, store: store, workspace: workspace)
                    } label: {
                        HStack(spacing: 12) {
                            Avatar(chat: chat, size: 40, store: store, workspace: workspace)
                            Text(store.currentTitle(chat)).lineLimit(1)
                        }
                    }
                }
            }
        }
        .listStyle(.plain)
        .searchable(text: $query, prompt: AppLanguage.text("搜索"))
        .navigationTitle(AppLanguage.text("未设置标签的朋友"))
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - 标签成员

@MainActor
struct LabelMembersPanel: View {
    let label: ContactLabel
    let store: DemoStore
    let workspace: NativeWorkspace
    @State private var query = ""
    @State private var picking = false
    @State private var renaming = false
    @State private var newName = ""
    @State private var busy = false
    @State private var notice: String?

    private var currentName: String {
        store.contactLabels().first(where: { $0.id == label.id })?.name ?? label.name
    }

    var body: some View {
        let members = store.contacts(inLabel: label.id, query: query)
        List {
            if busy { ProgressView() }
            if members.isEmpty {
                ContentUnavailableView(
                    query.isEmpty ? AppLanguage.text("此标签下暂无联系人") : AppLanguage.text("没有匹配联系人"),
                    systemImage: "person.2"
                )
            } else {
                Section("\(currentName) · \(members.count) \(AppLanguage.text("人"))") {
                    ForEach(members) { chat in
                        NavigationLink {
                            DirectoryDetail(chat: chat, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 12) {
                                Avatar(chat: chat, size: 40, store: store, workspace: workspace)
                                Text(store.currentTitle(chat)).lineLimit(1)
                            }
                        }
                        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                            Button(AppLanguage.text("移出标签"), role: .destructive) {
                                Task { await setMembers([chat.id], add: false) }
                            }
                        }
                    }
                }
            }
        }
        .listStyle(.plain)
        .searchable(text: $query, prompt: AppLanguage.text("搜索"))
        .navigationTitle(currentName)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button {
                    newName = currentName
                    renaming = true
                } label: { Image(systemName: "pencil") }
                Button {
                    picking = true
                } label: { Image(systemName: "plus") }
            }
        }
        .sheet(isPresented: $picking) {
            let inLabel = Set(store.contacts(inLabel: label.id).map(\.id))
            FriendMultiPickerSheet(
                title: AppLanguage.text("添加成员"),
                confirmTitle: AppLanguage.text("完成"),
                candidates: store.directContactsForPicker().filter {
                    !$0.id.contains("@") && !inLabel.contains($0.id) && !$0.isKefuContact
                },
                store: store,
                workspace: workspace
            ) { ids in
                Task { await setMembers(ids, add: true) }
            }
        }
        .alert(AppLanguage.text("重命名标签"), isPresented: $renaming) {
            TextField(AppLanguage.text("标签名称"), text: $newName)
            Button(AppLanguage.text("保存")) { Task { await rename() } }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        }
        .alert(AppLanguage.text("标签"), isPresented: Binding(get: { notice != nil }, set: { if !$0 { notice = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { notice = nil }
        } message: { Text(notice ?? "") }
    }

    private func setMembers(_ ids: [String], add: Bool) async {
        guard !ids.isEmpty else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("contact_label_manage", params: [
            "op": "set_members", "label_id": label.id, "usernames": ids, "add_to_label": add,
        ]) {
        case .success: store.applyLabelMembership(label: label.id, peers: ids, add: add)
        case .failure(let error): notice = error.message
        }
    }

    private func rename() async {
        let clean = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, clean != currentName else { return }
        busy = true
        defer { busy = false }
        switch await workspace.callMobileFeature("contact_label_manage", params: [
            "op": "rename", "label_id": label.id, "name": clean,
        ]) {
        case .success: _ = await workspace.refreshContactLabels()
        case .failure(let error): notice = error.message
        }
    }
}
