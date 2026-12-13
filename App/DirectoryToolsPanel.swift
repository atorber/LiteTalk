import SwiftUI

/// One surface for label catalog maintenance and one-contact settings. A tap
/// stages a proposal, never a network write. Only the confirmation can submit.
@MainActor
struct DirectoryToolsPanel: View {
    let peer: String
    let store: DemoStore
    let workspace: NativeWorkspace

    @Environment(\.scenePhase) private var scene
    @State private var read: DirectoryToolSnapshot?
    @State private var selected: Set<UInt32> = []
    @State private var editing: ContactLabel?
    @State private var input = ""
    @State private var search = ""
    @State private var issue: String?
    @State private var busy = false
    @State private var visible = true
    @State private var proposal: DirectoryToolChange?
    @State private var review = false
    @State private var release = false

    private var isEnterprise: Bool { DirectoryCache.validOpenIM(peer) }
    private var pending: DirectoryToolAttempt? { store.pendingDirectoryTool(peer) }
    private var active: Bool {
        visible && workspace.inbox === store && workspace.phase == .connected && workspace.appInForeground &&
            scene == .active && store.snapshot.account == workspace.account
    }
    private var editable: Bool { active && !busy && !workspace.syncing && pending == nil && read != nil }
    private var contactName: String {
        read?.profile?.preferredName ?? store.snapshot.directory?.contacts[peer]?.preferredName ?? peer
    }
    private var cleaned: String { input.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var list: [ContactLabel] {
        guard let rows = read?.labels else { return [] }
        return search.isEmpty ? rows : rows.filter { $0.name.localizedStandardContains(search) }
    }

    var body: some View {
        Form {
            if !active {
                ContentUnavailableView("请重新连接微信", systemImage: "lock")
            } else if !peer.isEmpty && store.isContactRemoved(peer) {
                ContentUnavailableView("已移出通讯录", systemImage: "person.crop.circle.badge.minus",
                                       description: Text("本机聊天记录已保留。"))
            } else {
                if !peer.isEmpty { profileHeader }
                if busy { ProgressView("正在核对微信端设置…") }
                if let issue { Text(verbatim: issue).font(.footnote).foregroundStyle(.secondary) }
                if pending != nil { pendingSection }
                if let read {
                    if peer.isEmpty { catalog(read) }
                    else { contactSettings(read) }
                } else if !busy {
                    Button { Task { await refresh() } } label: { Label("重新读取", systemImage: "arrow.clockwise") }
                }
            }
        }
        .navigationTitle(peer.isEmpty ? AppLanguage.text("管理标签") : AppLanguage.text("联系人设置"))
        .onAppear { visible = true }
        .onDisappear { visible = false; proposal = nil; review = false; release = false; read = nil }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button { Task { await refresh() } } label: { Label("刷新", systemImage: "arrow.clockwise") }
                    .disabled(!active || busy)
            }
        }
        .task(id: active) {
            if active { await refresh() }
            else { read = nil; proposal = nil; review = false; release = false; editing = nil; input = "" }
        }
        .confirmationDialog("确认更改微信端设置？", isPresented: $review, titleVisibility: .visible, presenting: proposal) { change in
            let destructive = change.kind == .delete || change.kind == .wecomRemove ||
                (change.kind == .block && change.enabled == true)
            Button("确认更改", role: destructive ? .destructive : nil) { commit(change) }
            Button("取消", role: .cancel) {}
        } message: { change in
            Text(verbatim: summary(change))
        }
        .alert("已在微信核对结果？", isPresented: $release, presenting: pending) { attempt in
            Button("仅解除本机锁定", role: .destructive) {
                guard active, !busy, store.releaseDirectoryReview(attempt) else { return }
                Task { await refresh() }
            }
            Button("取消", role: .cancel) {}
        } message: { _ in Text("不会重新提交，也不会把未确认的更改标成成功。") }
    }

    private var profileHeader: some View {
        Section {
            HStack(spacing: 12) {
                Image(systemName: isEnterprise ? "building.2.crop.circle.fill" : "person.crop.circle.fill")
                    .font(.system(size: 38)).foregroundStyle(.tint)
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: contactName).font(.headline).lineLimit(2)
                    Text(verbatim: peer).font(.footnote).foregroundStyle(.secondary).textSelection(.enabled)
                }
            }.padding(.vertical, 4)
        }
    }
    private var pendingSection: some View {
        Section {
            Label("更改结果待核对", systemImage: "clock.badge.questionmark").foregroundStyle(.orange)
            if let pending { Text(verbatim: summary(pending.change)).font(.footnote) }
            Button("重新核对") { Task { await refresh() } }
            Button("已在微信核对，解除锁定") { release = true }
        } footer: { Text("重新核对只读取微信端结果，不会再次提交。") }
        .disabled(busy)
    }

    @ViewBuilder
    private func catalog(_ baseline: DirectoryToolSnapshot) -> some View {
        Section {
            TextField("标签名称", text: $input)
                .autocorrectionDisabled().textInputAutocapitalization(.never)
            HStack {
                let change = DirectoryToolChange(kind: editing == nil ? .create : .rename, name: cleaned, id: editing?.id)
                Button(editing == nil ? AppLanguage.text("新建标签") : AppLanguage.text("保存新名称")) { propose(change) }
                    .disabled(!editable || !change.permitted(on: baseline))
                Spacer()
                if editing != nil { Button("取消重命名") { editing = nil; input = "" } }
            }.buttonStyle(.borderless)
        } header: {
            if let editing { Text("重命名「\(editing.name)」") } else { Text("新建标签") }
        } footer: {
            if cleaned.utf16.count > 36 {
                Text("标签名称过长，请缩短后重试。").foregroundStyle(.orange)
            } else if !cleaned.isEmpty && !DirectoryToolChange.labelName(cleaned) {
                Text("标签名称不能包含逗号、顿号、分号或换行。").foregroundStyle(.orange)
            } else if !cleaned.isEmpty && baseline.labels.contains(where: { $0.name == cleaned && $0.id != editing?.id }) {
                Text("已有同名标签。")
            }
        }
        Section {
            if baseline.labels.count > 10 { TextField("搜索标签名称", text: $search) }
            if baseline.labels.isEmpty { Text("还没有标签，可在上方新建。").foregroundStyle(.secondary) }
            else if list.isEmpty { Text("暂无匹配的标签").foregroundStyle(.secondary) }
            ForEach(list) { label in
                HStack {
                    Label(label.name, systemImage: "tag")
                    Spacer()
                    Menu {
                        Button("重命名", systemImage: "pencil") { editing = label; input = label.name }
                        Button("删除标签", systemImage: "trash", role: .destructive) {
                            propose(.init(kind: .delete, id: label.id))
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle").frame(minWidth: 44, minHeight: 44)
                    }.disabled(!editable).accessibilityLabel("管理标签 \(label.name)")
                }
            }
        } header: { Text("全部标签（\(baseline.labels.count)）") }
    }

    @ViewBuilder
    private func contactSettings(_ baseline: DirectoryToolSnapshot) -> some View {
        if isEnterprise {
            Section("企业微信备注") {
                TextField("备注名", text: $input)
                let change = DirectoryToolChange(kind: .wecomRemark, name: cleaned)
                Button(cleaned.isEmpty ? AppLanguage.text("清除备注") : AppLanguage.text("保存备注")) { propose(change) }
                    .disabled(!editable || !change.permitted(on: baseline))
            }
        }
        Section {
            if let star = baseline.profile?.starred {
                Toggle(isOn: Binding(get: { star }, set: { propose(.init(kind: .star, enabled: $0)) })) {
                    Label("星标朋友", systemImage: star ? "star.fill" : "star")
                }
            }
            if let block = baseline.profile?.blocked {
                Toggle(isOn: Binding(get: { block }, set: { propose(.init(kind: .block, enabled: $0)) })) {
                    Label("加入黑名单", systemImage: "nosign")
                }
            }
        } footer: { Text("确认后仅修改这位联系人，开关以微信端核对结果为准。") }
        .disabled(!editable)
        if !isEnterprise {
            Section {
                if baseline.assigned == nil {
                    Text("标签归属不完整，暂时不能覆盖。请刷新后重试。").foregroundStyle(.secondary)
                } else if baseline.labels.isEmpty {
                    Text("还没有标签，请先到通讯录的标签页新建。").foregroundStyle(.secondary)
                } else {
                    let change = DirectoryToolChange(kind: .assign, ids: selected.sorted())
                    Button("保存所选标签（\(selected.count)）") { propose(change) }
                        .disabled(!editable || !change.permitted(on: baseline))
                    if baseline.labels.count > 10 { TextField("搜索标签名称", text: $search) }
                    if list.isEmpty { Text("暂无匹配的标签").foregroundStyle(.secondary) }
                    ForEach(list) { label in
                        Button {
                            if !selected.insert(label.id).inserted { selected.remove(label.id) }
                        } label: {
                            HStack {
                                Text(verbatim: label.name).foregroundStyle(.primary)
                                Spacer()
                                Image(systemName: selected.contains(label.id) ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(selected.contains(label.id) ? Color.accentColor : .secondary)
                            }.contentShape(Rectangle())
                        }
                        .disabled(!editable || (selected.count >= 256 && !selected.contains(label.id)))
                        .accessibilityAddTraits(selected.contains(label.id) ? .isSelected : [])
                    }
                }
            } header: { Text("联系人标签") }
            footer: { Text("保存将替换这位联系人的全部标签，包括搜索未显示的选项。") }
        } else {
            Section {
                Button("移出企业微信通讯录", role: .destructive) { propose(.init(kind: .wecomRemove)) }
                    .disabled(!editable)
            } footer: { Text("不会删除本机聊天记录。只有收到联系人移除通知后才会更新列表。") }
        }
    }

    private func summary(_ change: DirectoryToolChange) -> String {
        let name = change.name ?? ""
        let old = read?.labels.first(where: { $0.id == change.id })?.name ?? "#\(change.id ?? 0)"
        let target = "\(contactName)（\(peer)）"
        switch change.kind {
        case .create: return AppLanguage.text("新建标签「\(name)」。")
        case .rename: return AppLanguage.text("将「\(old)」改名为「\(name)」。")
        case .delete: return AppLanguage.text("删除标签「\(old)」，这会影响使用该标签的所有联系人，不会删除联系人。")
        case .assign:
            let ids = change.ids ?? []
            let known = Dictionary(uniqueKeysWithValues: (read?.labels ?? []).map { ($0.id, $0.name) })
            let labels = ids.map { known[$0] ?? "#\($0)" }.joined(separator: "、")
            return ids.isEmpty ? AppLanguage.text("清空 \(target) 的标签。") :
                AppLanguage.text("将 \(target) 的标签替换为：\(labels)")
        case .star: return change.enabled == true ? AppLanguage.text("将 \(target) 设为星标朋友。") : AppLanguage.text("取消 \(target) 的星标。")
        case .block: return change.enabled == true ? AppLanguage.text("将 \(target) 加入微信黑名单。") : AppLanguage.text("将 \(target) 移出微信黑名单。")
        case .wecomRemark: return name.isEmpty ? AppLanguage.text("清除 \(target) 的备注。") : AppLanguage.text("将 \(target) 的备注修改为「\(name)」。")
        case .wecomRemove: return AppLanguage.text("将 \(target) 移出企业微信通讯录，保留本机记录。")
        }
    }

    private func display(_ value: DirectoryToolSnapshot?) {
        read = value
        selected = Set(value?.assigned ?? [])
        input = isEnterprise ? value?.profile?.remark ?? "" : ""
        editing = nil
    }

    private func propose(_ change: DirectoryToolChange) {
        guard editable, let read, change.permitted(on: read) else { return }
        proposal = change
        review = true
    }

    private func refresh() async {
        guard active, !busy else { return }
        busy = true
        issue = nil
        proposal = nil
        display(nil)
        defer { busy = false }
        if isEnterprise, pending != nil {
            await workspace.syncOpenIMContacts(force: true)
            if store.isContactRemoved(peer) { return }
        }
        do {
            let loaded = try await workspace.readDirectoryTools(peer, in: store)
            if active { display(loaded) }
        } catch {
            if active { issue = AppLanguage.text("暂时无法核对微信端资料，未提交更改。") }
        }
    }

    private func commit(_ change: DirectoryToolChange) {
        guard editable, let read, proposal == change, change.permitted(on: read) else { return }
        let generation = workspace.receptionGeneration
        busy = true
        issue = nil
        proposal = nil
        Task { @MainActor in
            defer { busy = false }
            guard active, workspace.receptionGeneration == generation, self.read == read else { return }
            let (status, observed) = await workspace.submitDirectoryTool(change, from: read, in: store)
            guard active, generation == workspace.receptionGeneration else { return }
            display(observed)
            switch status {
            case .confirmed: issue = AppLanguage.text("已核对，更改已生效。")
            case .stale: issue = AppLanguage.text("资料已在别处修改，请检查新内容后再操作。")
            case .needsReview: issue = nil
            case .rejected: issue = AppLanguage.text("微信未接受此次更改。")
            case .notSubmitted: issue = AppLanguage.text("没有提交，请重新读取当前设置。")
            }
        }
    }
}
