import PhotosUI
import SwiftUI
import UIKit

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
    @State private var showInactiveCleanup = false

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
                if peer.isEmpty {
                    Section(AppLanguage.text("通讯录效率工具")) {
                        NavigationLink {
                            MassSendAssistantView(workspace: workspace, store: store)
                        } label: {
                            Label(AppLanguage.text("群发助手"), systemImage: "megaphone.fill")
                        }
                        Button {
                            showInactiveCleanup = true
                        } label: {
                            Label(AppLanguage.text("清理不常联系好友"), systemImage: "person.crop.circle.badge.minus")
                        }
                    }
                }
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
        .sheet(isPresented: $showInactiveCleanup) {
            InactiveContactsCleanupSheet(workspace: workspace, store: store)
        }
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

// MARK: - 群发助手

struct MassSendHistoryItem: Codable, Identifiable, Equatable {
    let id: UUID
    let date: Date
    let recipientUsernames: [String]
    let recipientCount: Int
    let summary: String
    let text: String
    let isImage: Bool
    let modeLabel: String
}

@MainActor
@Observable
final class MassSendHistoryStore {
    static let shared = MassSendHistoryStore()

    private let defaultsKey = "xm.mass_send.history.v1"
    private var recordsByAccount: [String: [MassSendHistoryItem]] = [:]

    private init() {
        load()
    }

    func items(for account: String) -> [MassSendHistoryItem] {
        recordsByAccount[account] ?? []
    }

    func append(_ item: MassSendHistoryItem, account: String) {
        guard !account.isEmpty else { return }
        var list = recordsByAccount[account] ?? []
        list.insert(item, at: 0)
        if list.count > 40 {
            list = Array(list.prefix(40))
        }
        recordsByAccount[account] = list
        save()
    }

    func clear(account: String) {
        recordsByAccount.removeValue(forKey: account)
        save()
    }

    private func load() {
        guard let data = UserDefaults.standard.data(forKey: defaultsKey),
              let decoded = try? JSONDecoder().decode([String: [MassSendHistoryItem]].self, from: data) else {
            return
        }
        recordsByAccount = decoded
    }

    private func save() {
        if let encoded = try? JSONEncoder().encode(recordsByAccount) {
            UserDefaults.standard.set(encoded, forKey: defaultsKey)
        }
    }
}

@MainActor
struct MassSendAssistantView: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    init(workspace: NativeWorkspace, store: DemoStore) {
        self.workspace = workspace
        self.store = store
    }

    private struct FallbackSendResult: Identifiable, Equatable {
        let id: String
        let displayName: String
        let success: Bool
        let detail: String
    }

    @State private var query = ""
    @State private var selectedUsernames: Set<String> = []
    @State private var text = ""
    @State private var pickedPhoto: PhotosPickerItem?
    @State private var imageData: Data?
    @State private var previewImage: UIImage?

    @State private var showConfirmSend = false
    @State private var sending = false
    @State private var fallbackAvailable = false
    @State private var fallbackProgress = 0
    @State private var fallbackTotal = 0
    @State private var fallbackResults: [FallbackSendResult] = []
    @State private var statusMessage: String?
    @State private var errorMessage: String?

    private let historyStore = MassSendHistoryStore.shared

    private var allFriends: [Chat] {
        store.directContactsForPicker().filter { chat in
            let profile = store.snapshot.directory?.contacts[chat.id]
            return !chat.isFileTransfer
                && !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && profile?.isWeComContact != true
                && profile?.blocked != true
                && !store.isSelfAccount(chat.id)
                && store.canMessageIdentity(chat.id)
        }
    }

    private var filteredFriends: [Chat] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return allFriends }
        return store.directContactsForPicker(trimmed).filter { chat in
            let profile = store.snapshot.directory?.contacts[chat.id]
            return !chat.isFileTransfer
                && !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && profile?.isWeComContact != true
                && profile?.blocked != true
                && !store.isSelfAccount(chat.id)
                && store.canMessageIdentity(chat.id)
        }
    }

    private var selectedTargets: [String] {
        let validSet = Set(allFriends.map(\.id))
        return allFriends.map(\.id).filter { selectedUsernames.contains($0) && validSet.contains($0) }
    }

    private var cleanText: String {
        text.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var canPrepareSend: Bool {
        workspace.phase == .connected
            && !sending
            && !selectedTargets.isEmpty
            && (!cleanText.isEmpty || (imageData != nil && !(imageData?.isEmpty ?? true)))
    }

    private var contentSummary: String {
        if let imageData, !imageData.isEmpty {
            let kb = max(1, imageData.count / 1024)
            if cleanText.isEmpty {
                return AppLanguage.text("[图片] (\(kb) KB)")
            }
            return AppLanguage.text("[图片 \(kb) KB] \(cleanText)")
        }
        return cleanText
    }

    var body: some View {
        List {
            composerSection
            if statusMessage != nil || errorMessage != nil || fallbackTotal > 0 || !fallbackResults.isEmpty {
                resultSection
            }
            labelQuickSelectSection
            recipientsSection
            historySection
        }
        .listStyle(.insetGrouped)
        .navigationTitle(AppLanguage.text("群发助手"))
        .navigationBarTitleDisplayMode(.inline)
        .searchable(text: $query, prompt: AppLanguage.text("搜索好友姓名、备注或微信号"))
        .safeAreaInset(edge: .bottom) {
            bottomBar
        }
        .onChange(of: pickedPhoto) { _, item in
            guard let item else { return }
            Task { await loadPickedPhoto(item) }
        }
        .alert(AppLanguage.text("确认群发消息？"), isPresented: $showConfirmSend) {
            Button(AppLanguage.text("确认发送")) {
                Task { await performMassSend() }
            }
            Button(AppLanguage.text("取消"), role: .cancel) {}
        } message: {
            Text(AppLanguage.text("将向 \(selectedTargets.count) 位好友发送：\n\(String(contentSummary.prefix(80)))"))
        }
    }

    @ViewBuilder
    private var composerSection: some View {
        Section {
            TextEditor(text: $text)
                .frame(minHeight: 96)
                .disabled(sending)
                .overlay(alignment: .topLeading) {
                    if text.isEmpty {
                        Text(AppLanguage.text("输入要群发的文字内容…"))
                            .foregroundStyle(.tertiary)
                            .padding(.top, 8)
                            .padding(.leading, 5)
                            .allowsHitTesting(false)
                    }
                }

            HStack(spacing: 12) {
                PhotosPicker(selection: $pickedPhoto, matching: .images) {
                    Label(imageData == nil ? AppLanguage.text("选择图片") : AppLanguage.text("更换图片"),
                          systemImage: "photo.on.rectangle.angled")
                }
                .disabled(sending)

                Spacer()

                if previewImage != nil || imageData != nil {
                    Button(AppLanguage.text("移除图片"), role: .destructive) {
                        pickedPhoto = nil
                        imageData = nil
                        previewImage = nil
                    }
                    .font(.footnote)
                    .disabled(sending)
                }
            }

            if let previewImage {
                HStack(spacing: 12) {
                    Image(uiImage: previewImage)
                        .resizable()
                        .scaledToFill()
                        .frame(width: 68, height: 68)
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
                    VStack(alignment: .leading, spacing: 4) {
                        Text(AppLanguage.text("已附带图片"))
                            .font(.subheadline.weight(.medium))
                        if let imageData {
                            Text(AppLanguage.text("大小：\(max(1, imageData.count / 1024)) KB（群发优先发送图片）"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .padding(.vertical, 4)
            }
        } header: {
            Text(AppLanguage.text("群发内容"))
        } footer: {
            Text(AppLanguage.text("优先通过微信群发接口（CGI 193）提交；若服务端限制图片或拒绝，可一键转为 600ms 间隔安全逐条发送。"))
        }
    }

    @ViewBuilder
    private var resultSection: some View {
        Section(AppLanguage.text("发送状态")) {
            if let statusMessage {
                Label(statusMessage, systemImage: "checkmark.circle.fill")
                    .foregroundStyle(.green)
                    .font(.subheadline)
            }
            if let errorMessage {
                VStack(alignment: .leading, spacing: 8) {
                    Label(errorMessage, systemImage: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                        .font(.subheadline)
                    if fallbackAvailable && !sending {
                        Button {
                            Task { await performThrottledFallbackSend() }
                        } label: {
                            Label(AppLanguage.text("转为逐条限流发送（间隔 600ms）"), systemImage: "arrow.triangle.2.circlepath")
                                .font(.subheadline.weight(.semibold))
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(cleanText.isEmpty)

                        if cleanText.isEmpty {
                            Text(AppLanguage.text("逐条限流发送仅支持文本内容，请先输入文字后再试。"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .padding(.vertical, 2)
            }
            if sending && fallbackTotal > 0 {
                VStack(alignment: .leading, spacing: 6) {
                    ProgressView(value: Double(fallbackProgress), total: Double(max(1, fallbackTotal)))
                    Text(AppLanguage.text("正在限流发送：\(fallbackProgress) / \(fallbackTotal)"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
            if !fallbackResults.isEmpty {
                let okCount = fallbackResults.filter(\.success).count
                let failCount = fallbackResults.count - okCount
                DisclosureGroup(AppLanguage.text("逐条结果：成功 \(okCount) · 失败 \(failCount)")) {
                    ForEach(fallbackResults) { item in
                        HStack {
                            Image(systemName: item.success ? "checkmark.circle.fill" : "xmark.circle.fill")
                                .foregroundStyle(item.success ? .green : .red)
                            Text(item.displayName)
                                .font(.subheadline)
                            Spacer()
                            Text(item.detail)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var labelQuickSelectSection: some View {
        let labels = store.contactLabels()
        if !labels.isEmpty {
            Section(AppLanguage.text("按标签快捷勾选")) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(labels) { label in
                            let peers = store.contacts(inLabel: label.id).map(\.id)
                            let validPeers = peers.filter { id in allFriends.contains(where: { $0.id == id }) }
                            let allPicked = !validPeers.isEmpty && validPeers.allSatisfy { selectedUsernames.contains($0) }
                            Button {
                                toggleLabel(validPeers, currentlySelected: allPicked)
                            } label: {
                                HStack(spacing: 4) {
                                    Image(systemName: allPicked ? "checkmark.circle.fill" : "tag")
                                        .font(.caption)
                                    Text("\(label.name) (\(validPeers.count))")
                                        .font(.caption.weight(.medium))
                                }
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(allPicked ? Color.accentColor.opacity(0.18) : Color.secondary.opacity(0.12), in: Capsule())
                                .foregroundStyle(allPicked ? Color.accentColor : Color.primary)
                            }
                            .buttonStyle(.plain)
                            .disabled(validPeers.isEmpty || sending)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
    }

    @ViewBuilder
    private var recipientsSection: some View {
        Section {
            if filteredFriends.isEmpty {
                ContentUnavailableView(
                    query.isEmpty ? AppLanguage.text("暂无可选好友") : AppLanguage.text("没有匹配好友"),
                    systemImage: "person.2"
                )
            } else {
                ForEach(filteredFriends) { chat in
                    let isPicked = selectedUsernames.contains(chat.id)
                    Button {
                        if !selectedUsernames.insert(chat.id).inserted {
                            selectedUsernames.remove(chat.id)
                        }
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: isPicked ? "checkmark.circle.fill" : "circle")
                                .font(.title3)
                                .foregroundStyle(isPicked ? Color.accentColor : .secondary)
                            Avatar(chat: chat, size: 36, store: store, workspace: workspace)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(store.currentTitle(chat))
                                    .foregroundStyle(.primary)
                                    .lineLimit(1)
                                let tags = store.labels(forContact: chat.id).map(\.name)
                                if !tags.isEmpty {
                                    Text(tags.joined(separator: "、"))
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                            }
                            Spacer()
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .disabled(sending)
                }
            }
        } header: {
            HStack {
                Text(AppLanguage.text("收件人（已选 \(selectedTargets.count)/\(allFriends.count)）"))
                Spacer()
                HStack(spacing: 12) {
                    Button(AppLanguage.text("全选")) {
                        selectedUsernames.formUnion(filteredFriends.map(\.id))
                    }
                    Button(AppLanguage.text("反选")) {
                        for chat in filteredFriends {
                            if !selectedUsernames.insert(chat.id).inserted {
                                selectedUsernames.remove(chat.id)
                            }
                        }
                    }
                    if !selectedUsernames.isEmpty {
                        Button(AppLanguage.text("清空")) {
                            selectedUsernames.removeAll()
                        }
                    }
                }
                .font(.caption)
                .disabled(sending)
            }
        }
    }

    @ViewBuilder
    private var historySection: some View {
        let items = historyStore.items(for: workspace.account)
        if !items.isEmpty {
            Section {
                ForEach(items) { item in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(item.date, format: .dateTime.month().day().hour().minute())
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Text("· \(item.recipientCount) 人 · \(item.modeLabel)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Button(AppLanguage.text("再发一条")) {
                                refill(from: item)
                            }
                            .font(.caption.weight(.semibold))
                            .buttonStyle(.bordered)
                            .controlSize(.mini)
                            .disabled(sending)
                        }
                        Text(item.summary)
                            .font(.subheadline)
                            .lineLimit(2)
                    }
                    .padding(.vertical, 2)
                }
            } header: {
                HStack {
                    Text(AppLanguage.text("群发历史"))
                    Spacer()
                    Button(AppLanguage.text("清空历史")) {
                        historyStore.clear(account: workspace.account)
                    }
                    .font(.caption)
                    .disabled(sending)
                }
            }
        }
    }

    private var bottomBar: some View {
        VStack(spacing: 8) {
            Button {
                showConfirmSend = true
            } label: {
                HStack {
                    if sending {
                        ProgressView().tint(.white)
                    }
                    Text(sending
                         ? AppLanguage.text("正在发送…")
                         : AppLanguage.text("群发（已选 \(selectedTargets.count) 人）"))
                        .fontWeight(.semibold)
                }
                .frame(maxWidth: .infinity)
            }
            .controlSize(.large)
            .buttonStyle(.borderedProminent)
            .disabled(!canPrepareSend)
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 10)
        .background(.regularMaterial)
    }

    private func toggleLabel(_ peers: [String], currentlySelected: Bool) {
        if currentlySelected {
            selectedUsernames.subtract(peers)
        } else {
            selectedUsernames.formUnion(peers)
        }
    }

    private func refill(from item: MassSendHistoryItem) {
        text = item.text
        let valid = Set(allFriends.map(\.id))
        selectedUsernames = Set(item.recipientUsernames).intersection(valid)
        statusMessage = AppLanguage.text("已回填历史内容与收件人（\(selectedUsernames.count) 人）")
        errorMessage = nil
        fallbackAvailable = false
    }

    private func loadPickedPhoto(_ item: PhotosPickerItem) async {
        guard let raw = try? await item.loadTransferable(type: Data.self), !raw.isEmpty else {
            errorMessage = AppLanguage.text("无法读取所选图片")
            return
        }
        if let ui = UIImage(data: raw) {
            previewImage = ui
            var quality: CGFloat = 0.85
            var jpeg = ui.jpegData(compressionQuality: quality) ?? raw
            while jpeg.count > 4_800_000 && quality > 0.25 {
                quality -= 0.15
                if let compressed = ui.jpegData(compressionQuality: quality) {
                    jpeg = compressed
                } else {
                    break
                }
            }
            imageData = jpeg
        } else {
            imageData = raw
        }
        errorMessage = nil
    }

    private func performMassSend() async {
        let targets = selectedTargets
        let body = cleanText
        let img = imageData
        guard !targets.isEmpty, (!body.isEmpty || (img != nil && !(img?.isEmpty ?? true))) else { return }

        sending = true
        statusMessage = nil
        errorMessage = nil
        fallbackAvailable = false
        fallbackResults = []
        fallbackProgress = 0
        fallbackTotal = 0
        defer { sending = false }

        let result = await workspace.sendMassMessage(toUsernames: targets, text: body, imageData: img)
        switch result {
        case .success(let payload) where payload.ok:
            let msgIdNote = payload.newMsgId.map { "（ID: \($0)）" } ?? ""
            statusMessage = AppLanguage.text("群发成功：已发送给 \(payload.sentCount) 位好友\(msgIdNote)")
            historyStore.append(
                MassSendHistoryItem(
                    id: UUID(),
                    date: Date(),
                    recipientUsernames: targets,
                    recipientCount: targets.count,
                    summary: contentSummary,
                    text: body,
                    isImage: img != nil,
                    modeLabel: AppLanguage.text("群发接口")
                ),
                account: workspace.account
            )
        case .success(let payload):
            errorMessage = MobileFeatureError.friendly(payload.detail) ?? AppLanguage.text("服务端未确认群发结果，可转为逐条限流发送。")
            fallbackAvailable = true
        case .failure(let err):
            let base = MobileFeatureError.friendly(err.message) ?? err.message
            if img != nil {
                errorMessage = AppLanguage.text("群发图片被服务端拒绝（常见于桌面态限制）：\(base)")
            } else {
                errorMessage = AppLanguage.text("群发失败：\(base)")
            }
            fallbackAvailable = true
        }
    }

    private func performThrottledFallbackSend() async {
        let targets = selectedTargets
        let body = cleanText
        guard !targets.isEmpty, !body.isEmpty else { return }

        sending = true
        statusMessage = nil
        errorMessage = nil
        fallbackAvailable = false
        fallbackResults = []
        fallbackProgress = 0
        fallbackTotal = targets.count
        defer { sending = false }

        let titleByID = Dictionary(uniqueKeysWithValues: allFriends.map { ($0.id, store.currentTitle($0)) })
        var results: [FallbackSendResult] = []

        for (idx, peer) in targets.enumerated() {
            if Task.isCancelled { break }
            let name = titleByID[peer] ?? peer
            if PrivateThread(account: workspace.account, peer: peer).enabled {
                results.append(.init(id: peer, displayName: name, success: false, detail: AppLanguage.text("隐私会话未启用普通发送")))
            } else if let key = store.enqueueText(body, to: peer) {
                let submitted = await store.submitText(key, confirmedRecipient: peer, using: workspace)
                let settledPhase: DeliveryPhase? = {
                    if store.usesIndexedHistory {
                        return (try? store.timelinePage(peer).rows.first(where: { $0.key == key }))?.delivery?.phase
                    }
                    return store.history(peer).first(where: { $0.key == key })?.delivery?.phase
                }()
                if submitted && settledPhase == .accepted {
                    results.append(.init(id: peer, displayName: name, success: true, detail: AppLanguage.text("已发送")))
                } else if settledPhase == .rejected {
                    results.append(.init(id: peer, displayName: name, success: false, detail: AppLanguage.text("被拒绝")))
                } else if settledPhase == .needsReview {
                    results.append(.init(id: peer, displayName: name, success: false, detail: AppLanguage.text("待核对")))
                } else if submitted {
                    results.append(.init(id: peer, displayName: name, success: true, detail: AppLanguage.text("已提交")))
                } else {
                    results.append(.init(id: peer, displayName: name, success: false, detail: AppLanguage.text("发送失败")))
                }
            } else {
                results.append(.init(id: peer, displayName: name, success: false, detail: AppLanguage.text("无法入队发送")))
            }
            fallbackProgress = idx + 1
            fallbackResults = results
            if idx + 1 < targets.count {
                try? await Task.sleep(for: .milliseconds(600))
            }
        }

        let successTargets = results.filter(\.success).map(\.id)
        let okCount = successTargets.count
        statusMessage = AppLanguage.text("逐条限流发送完成：成功 \(okCount) / \(targets.count)")
        if okCount > 0 {
            historyStore.append(
                MassSendHistoryItem(
                    id: UUID(),
                    date: Date(),
                    recipientUsernames: targets,
                    recipientCount: okCount,
                    summary: body,
                    text: body,
                    isImage: false,
                    modeLabel: AppLanguage.text("逐条限流")
                ),
                account: workspace.account
            )
        }
    }
}

// MARK: - 清理不常联系的好友

@MainActor
struct InactiveContactsCleanupSheet: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    init(workspace: NativeWorkspace, store: DemoStore) {
        self.workspace = workspace
        self.store = store
    }

    private enum FilterTab: String, CaseIterable, Identifiable {
        case noChatSixMonths
        case neverMessaged
        case groupOnly

        var id: Self { self }
        var title: String {
            switch self {
            case .noChatSixMonths: AppLanguage.text("半年内无单聊")
            case .neverMessaged: AppLanguage.text("从未发过消息")
            case .groupOnly: AppLanguage.text("仅在群里聊过")
            }
        }
    }

    private struct FriendStat: Identifiable, Sendable {
        let id: String
        let chat: Chat
        let displayName: String
        let lastDirectTimestamp: TimeInterval?
        let directMessageCount: Int
        let hasMoreThanSample: Bool
        let mutualGroupCount: Int
        let isChatsOnly: Bool
        let labelNames: [String]
    }

    @Environment(\.dismiss) private var dismiss
    @State private var tab: FilterTab = .noChatSixMonths
    @State private var query = ""
    @State private var stats: [FriendStat] = []
    @State private var analyzing = false
    @State private var selected: Set<String> = []
    @State private var batchBusy = false
    @State private var batchProgress = 0
    @State private var batchTotal = 0
    @State private var confirmDelete = false
    @State private var statusMessage: String?

    private var filteredStats: [FriendStat] {
        let sixMonthsAgo = Date().addingTimeInterval(-180 * 24 * 3600).timeIntervalSince1970
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        return stats.filter { item in
            let matchesTab: Bool = switch tab {
            case .noChatSixMonths:
                item.lastDirectTimestamp == nil || (item.lastDirectTimestamp ?? 0) < sixMonthsAgo
            case .neverMessaged:
                item.directMessageCount == 0
            case .groupOnly:
                item.directMessageCount == 0 && item.mutualGroupCount > 0
            }
            guard matchesTab else { return false }
            if trimmed.isEmpty { return true }
            return item.displayName.localizedStandardContains(trimmed)
                || item.id.localizedStandardContains(trimmed)
                || item.labelNames.contains(where: { $0.localizedStandardContains(trimmed) })
        }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker(AppLanguage.text("筛选条件"), selection: $tab) {
                    ForEach(FilterTab.allCases) { item in
                        Text(item.title).tag(item)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)

                List {
                    if let statusMessage {
                        Section {
                            Text(statusMessage)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }

                    if batchBusy {
                        Section {
                            VStack(alignment: .leading, spacing: 6) {
                                ProgressView(value: Double(batchProgress), total: Double(max(1, batchTotal)))
                                Text(AppLanguage.text("正在批量处理：\(batchProgress) / \(batchTotal)"))
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }

                    if analyzing {
                        Section {
                            HStack(spacing: 10) {
                                ProgressView()
                                Text(AppLanguage.text("正在统计本机单聊记录与共同群聊…"))
                                    .font(.subheadline)
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.vertical, 8)
                        }
                    } else if filteredStats.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("暂无符合条件的好友"),
                            systemImage: "person.2.slash",
                            description: Text(AppLanguage.text("可切换上方筛选标签，或先同步更多聊天记录。"))
                        )
                    } else {
                        Section {
                            ForEach(filteredStats) { item in
                                let picked = selected.contains(item.id)
                                Button {
                                    if !selected.insert(item.id).inserted {
                                        selected.remove(item.id)
                                    }
                                } label: {
                                    HStack(spacing: 12) {
                                        Image(systemName: picked ? "checkmark.circle.fill" : "circle")
                                            .font(.title3)
                                            .foregroundStyle(picked ? Color.accentColor : .secondary)
                                        Avatar(chat: item.chat, size: 38, store: store, workspace: workspace)
                                        VStack(alignment: .leading, spacing: 3) {
                                            HStack(spacing: 6) {
                                                Text(item.displayName)
                                                    .foregroundStyle(.primary)
                                                    .lineLimit(1)
                                                if item.isChatsOnly {
                                                    Text(AppLanguage.text("仅聊天"))
                                                        .font(.caption2)
                                                        .foregroundStyle(.orange)
                                                        .padding(.horizontal, 5)
                                                        .padding(.vertical, 1)
                                                        .background(Color.orange.opacity(0.12), in: Capsule())
                                                }
                                            }
                                            Text(statSubtitle(item))
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                                .lineLimit(1)
                                        }
                                        Spacer()
                                    }
                                    .contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .disabled(batchBusy)
                            }
                        } header: {
                            HStack {
                                Text(AppLanguage.text("共 \(filteredStats.count) 位 · 已选 \(selected.count) 位"))
                                Spacer()
                                Button(AppLanguage.text("全选当前")) {
                                    selected.formUnion(filteredStats.map(\.id))
                                }
                                .font(.caption)
                                .disabled(batchBusy)
                                if !selected.isEmpty {
                                    Button(AppLanguage.text("清空")) {
                                        selected.removeAll()
                                    }
                                    .font(.caption)
                                    .disabled(batchBusy)
                                }
                            }
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .searchable(text: $query, prompt: AppLanguage.text("搜索好友名称、账号或标签"))
            }
            .navigationTitle(AppLanguage.text("清理不常联系好友"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                        .disabled(batchBusy)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        Task { await analyzeContacts() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(analyzing || batchBusy)
                }
            }
            .safeAreaInset(edge: .bottom) {
                if !selected.isEmpty {
                    actionToolbar
                }
            }
            .task {
                await analyzeContacts()
            }
            .alert(AppLanguage.text("确认批量删除好友？"), isPresented: $confirmDelete) {
                Button(AppLanguage.text("确认删除 \(selected.count) 人"), role: .destructive) {
                    Task { await batchDeleteSelected() }
                }
                Button(AppLanguage.text("取消"), role: .cancel) {}
            } message: {
                Text(AppLanguage.text("将逐个解除与所选 \(selected.count) 位联系人的好友关系。本机已同步的聊天记录仍会保留，但对方将从通讯录移除。"))
            }
        }
    }

    private var actionToolbar: some View {
        HStack(spacing: 8) {
            Button {
                Task { await batchSetChatsOnly() }
            } label: {
                Text(AppLanguage.text("设为仅聊天"))
                    .font(.caption.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .disabled(batchBusy || workspace.phase != .connected)

            Button {
                Task { await batchTagPendingCleanup() }
            } label: {
                Text(AppLanguage.text("打待清理标签"))
                    .font(.caption.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .disabled(batchBusy || workspace.phase != .connected)

            Button(role: .destructive) {
                confirmDelete = true
            } label: {
                Text(AppLanguage.text("删除(\(selected.count))"))
                    .font(.caption.weight(.semibold))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(.red)
            .disabled(batchBusy || workspace.phase != .connected)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(.regularMaterial)
    }

    private func statSubtitle(_ item: FriendStat) -> String {
        var parts: [String] = []
        if let ts = item.lastDirectTimestamp, ts > 0 {
            let dateText = Date(timeIntervalSince1970: ts).formatted(date: .abbreviated, time: .omitted)
            let countText = item.hasMoreThanSample ? "\(item.directMessageCount)+" : "\(item.directMessageCount)"
            parts.append(AppLanguage.text("最近单聊 \(dateText) · \(countText) 条"))
        } else {
            parts.append(AppLanguage.text("无单聊记录"))
        }
        if item.mutualGroupCount > 0 {
            parts.append(AppLanguage.text("共同群聊 \(item.mutualGroupCount) 个"))
        }
        if !item.labelNames.isEmpty {
            parts.append(item.labelNames.joined(separator: "、"))
        }
        return parts.joined(separator: " · ")
    }

    private func analyzeContacts() async {
        guard !analyzing else { return }
        analyzing = true
        defer { analyzing = false }

        let friends = store.directContactsForPicker().filter { chat in
            let profile = store.snapshot.directory?.contacts[chat.id]
            return !chat.isFileTransfer
                && !chat.isKefuContact
                && !chat.id.hasSuffix("@openim")
                && profile?.isWeComContact != true
                && profile?.blocked != true
                && !store.isSelfAccount(chat.id)
        }

        let indexed = store.usesIndexedHistory
        let account = store.snapshot.account
        let generation = store.historyStorageRevision
        let snapshotMessages = indexed ? [] : store.snapshot.messages

        struct Seed: Sendable {
            let chat: Chat
            let displayName: String
            let mutualGroupCount: Int
            let isChatsOnly: Bool
            let labelNames: [String]
        }

        let seeds: [Seed] = friends.map { chat in
            let profile = store.snapshot.directory?.contacts[chat.id]
            return Seed(
                chat: chat,
                displayName: store.currentTitle(chat),
                mutualGroupCount: store.mutualGroups(with: chat.id).count,
                isChatsOnly: profile?.friendPrivacy?.chatsOnly == true,
                labelNames: store.labels(forContact: chat.id).map(\.name)
            )
        }

        let computed: [FriendStat] = await Task.detached(priority: .userInitiated) {
            if indexed, let generation, let db = try? SQLiteInbox.appSupport(for: account) {
                let summary = try? db.summaries(account: account, generation: generation)
                return seeds.map { seed in
                    let hasThread = summary?.threads.contains(seed.chat.id) == true
                    var count = 0
                    var hasMore = false
                    var latestTs: TimeInterval? = summary?.latest[seed.chat.id]?.timestamp
                    if hasThread, let page = try? db.page(thread: seed.chat.id, limit: 120, account: account, generation: generation) {
                        count = page.rows.count
                        hasMore = page.hasOlder
                        if let pageLatest = page.rows.map(\.timestamp).max() {
                            latestTs = max(latestTs ?? 0, pageLatest)
                        }
                    }
                    return FriendStat(
                        id: seed.chat.id,
                        chat: seed.chat,
                        displayName: seed.displayName,
                        lastDirectTimestamp: latestTs,
                        directMessageCount: count,
                        hasMoreThanSample: hasMore,
                        mutualGroupCount: seed.mutualGroupCount,
                        isChatsOnly: seed.isChatsOnly,
                        labelNames: seed.labelNames
                    )
                }
            } else {
                let grouped = Dictionary(grouping: snapshotMessages, by: \.threadID)
                return seeds.map { seed in
                    let rows = grouped[seed.chat.id] ?? []
                    let latestTs = rows.map(\.timestamp).max()
                    return FriendStat(
                        id: seed.chat.id,
                        chat: seed.chat,
                        displayName: seed.displayName,
                        lastDirectTimestamp: latestTs,
                        directMessageCount: rows.count,
                        hasMoreThanSample: false,
                        mutualGroupCount: seed.mutualGroupCount,
                        isChatsOnly: seed.isChatsOnly,
                        labelNames: seed.labelNames
                    )
                }
            }
        }.value

        stats = computed.sorted { a, b in
            let ta = a.lastDirectTimestamp ?? 0
            let tb = b.lastDirectTimestamp ?? 0
            if ta != tb { return ta < tb }
            return a.displayName < b.displayName
        }
    }

    private func batchSetChatsOnly() async {
        let targets = Array(selected).sorted()
        guard !targets.isEmpty, !batchBusy else { return }
        batchBusy = true
        batchProgress = 0
        batchTotal = targets.count
        statusMessage = nil
        defer { batchBusy = false }

        var okCount = 0
        var failCount = 0
        for (idx, peer) in targets.enumerated() {
            if Task.isCancelled { break }
            let profile = store.snapshot.directory?.contacts[peer]?.friendPrivacy
            let hideMy = profile?.hideMyPosts ?? false
            let hideTheir = profile?.hideTheirPosts ?? false
            let res = await workspace.callMobileFeature("contact_privacy_set", params: [
                "username": peer,
                "chats_only": true,
                "hide_my_posts": hideMy,
                "hide_their_posts": hideTheir,
            ])
            switch res {
            case .success(let reply):
                let state = reply.contactPrivacy
                store.updateCachedFriendPrivacy(
                    chatsOnly: state?.chatsOnly ?? true,
                    hideMyPosts: state?.hideMyPosts ?? hideMy,
                    hideTheirPosts: state?.hideTheirPosts ?? hideTheir,
                    for: peer
                )
                okCount += 1
            case .failure:
                failCount += 1
            }
            batchProgress = idx + 1
        }
        statusMessage = AppLanguage.text("批量设为「仅聊天」完成：成功 \(okCount)，失败 \(failCount)")
        await analyzeContacts()
    }

    private func batchTagPendingCleanup() async {
        let targets = Array(selected).sorted()
        guard !targets.isEmpty, !batchBusy else { return }
        batchBusy = true
        batchProgress = 0
        batchTotal = targets.count
        statusMessage = nil
        defer { batchBusy = false }

        let targetLabelName = AppLanguage.text("待清理")
        var label = store.contactLabels().first(where: { $0.name == targetLabelName })
        if label == nil {
            _ = await workspace.callMobileFeature("contact_label_manage", params: [
                "op": "create",
                "name": targetLabelName,
                "usernames": [String](),
            ])
            _ = await workspace.refreshContactLabels()
            label = store.contactLabels().first(where: { $0.name == targetLabelName })
        }

        guard let label else {
            statusMessage = AppLanguage.text("无法创建或获取「待清理」标签，请稍后重试")
            return
        }

        var okCount = 0
        var failCount = 0
        var offset = 0
        while offset < targets.count {
            if Task.isCancelled { break }
            let end = min(offset + 50, targets.count)
            let batch = Array(targets[offset..<end])
            let res = await workspace.callMobileFeature("contact_label_manage", params: [
                "op": "set_members",
                "label_id": label.id,
                "usernames": batch,
                "add_to_label": true,
            ])
            switch res {
            case .success:
                store.applyLabelMembership(label: label.id, peers: batch, add: true)
                okCount += batch.count
            case .failure:
                failCount += batch.count
            }
            batchProgress = end
            offset = end
        }
        statusMessage = AppLanguage.text("批量打「\(label.name)」标签完成：成功 \(okCount)，失败 \(failCount)")
        await analyzeContacts()
    }

    private func batchDeleteSelected() async {
        let targets = Array(selected).sorted()
        guard !targets.isEmpty, !batchBusy else { return }
        batchBusy = true
        batchProgress = 0
        batchTotal = targets.count
        statusMessage = nil
        defer { batchBusy = false }

        var okCount = 0
        var failCount = 0
        for (idx, peer) in targets.enumerated() {
            if Task.isCancelled { break }
            do {
                let snapshot = try await workspace.loadContactRemoval(peer)
                if snapshot.member {
                    let result = await store.removeContact(from: snapshot, using: workspace)
                    if result.status == .confirmed {
                        okCount += 1
                        selected.remove(peer)
                    } else {
                        failCount += 1
                    }
                } else {
                    failCount += 1
                }
            } catch {
                failCount += 1
            }
            batchProgress = idx + 1
            if idx + 1 < targets.count {
                try? await Task.sleep(for: .milliseconds(350))
            }
        }
        statusMessage = AppLanguage.text("批量删除完成：已删除 \(okCount)，未确认/失败 \(failCount)")
        await analyzeContacts()
    }
}
