import ChatCore
import SwiftUI
import UIKit

// MARK: - 通讯录首页（复刻微信：功能入口、星标朋友、A–Z 分组与右侧快速索引）

private enum ContactsPalette {
    static let orange = Color(red: 0.98, green: 0.62, blue: 0.23)
    static let green = Color(red: 0.03, green: 0.76, blue: 0.38)
    static let blue = Color(red: 0.15, green: 0.51, blue: 0.84)
    static let cyan = Color(red: 0.06, green: 0.68, blue: 1.0)
    static let wecom = Color(red: 0.17, green: 0.49, blue: 0.91)
}

private struct ContactFunctionRow: View {
    let symbol: String
    let color: Color
    let title: String
    var badge: Int = 0

    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: symbol)
                .font(.system(size: 20, weight: .semibold))
                .foregroundStyle(.white)
                .frame(width: 40, height: 40)
                .background(color, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
            Text(verbatim: title).font(.body)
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
        .padding(.vertical, 2)
    }
}

private struct IndexRailItem: Identifiable {
    let id: String
    let title: String?
    let symbol: String?
    let target: String
}

private struct AlphabetIndexRail: View {
    let items: [IndexRailItem]
    let onSelect: (IndexRailItem) -> Void
    let onEnd: () -> Void
    @State private var lastID: String?

    var body: some View {
        GeometryReader { geo in
            VStack(spacing: 0) {
                ForEach(items) { item in
                    Group {
                        if let symbol = item.symbol {
                            Image(systemName: symbol).font(.system(size: 9, weight: .semibold))
                        } else {
                            Text(item.title ?? "").font(.system(size: 10, weight: .semibold))
                        }
                    }
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .contentShape(Rectangle())
            .highPriorityGesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        guard !items.isEmpty, geo.size.height > 0 else { return }
                        let ratio = max(0, min(0.9999, value.location.y / geo.size.height))
                        let item = items[Int(ratio * CGFloat(items.count))]
                        guard item.id != lastID else { return }
                        lastID = item.id
                        UISelectionFeedbackGenerator().selectionChanged()
                        onSelect(item)
                    }
                    .onEnded { _ in
                        lastID = nil
                        onEnd()
                    }
            )
        }
        .frame(width: 22)
    }
}

@MainActor
struct ContactsDirectory: View {
    let store: DemoStore
    var workspace: NativeWorkspace? = nil
    @State private var query = ""
    @State private var hudText: String?
    @State private var notice: String?
    @State private var showMobileContacts = false
    @State private var showRadarSearch = false

    private var visible: Bool { workspace.map { $0.phase == .connected && $0.inbox === store } ?? true }
    private var isSearching: Bool { !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    private var friends: [Chat] {
        let own = workspace?.account ?? ""
        return (store.categorizedDirectory(query)[.direct] ?? []).filter { row in
            let profile = store.snapshot.directory?.contacts[row.id]
            return !row.isKefuContact && !row.id.hasSuffix("@openim")
                && profile?.isWeComContact != true && profile?.blocked != true
                && (own.isEmpty || row.id.caseInsensitiveCompare(own) != .orderedSame)
        }
    }

    private func isStarred(_ chat: Chat) -> Bool {
        store.snapshot.directory?.contacts[chat.id]?.starred == true
    }

    private func letterGroups(_ rows: [Chat]) -> [(letter: String, rows: [Chat])] {
        let grouped = Dictionary(grouping: rows) { store.directorySortKey($0).sectionLetter }
        let letters = grouped.keys.sorted { a, b in
            if a == "#" { return false }
            if b == "#" { return true }
            return a < b
        }
        return letters.map { ($0, grouped[$0] ?? []) }
    }

    var body: some View {
        Group {
            if !visible {
                ContentUnavailableView(AppLanguage.text("账户已断开"), systemImage: "lock",
                                       description: Text(AppLanguage.text("重新连接后可查看通讯录。")))
            } else {
                content
            }
        }
        .navigationTitle(AppLanguage.text("通讯录"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let workspace {
                ToolbarItem(placement: .topBarTrailing) {
                    NavigationLink {
                        FriendRequestPanel(workspace: workspace, store: store)
                    } label: {
                        Image(systemName: "person.badge.plus")
                    }
                    .accessibilityLabel(AppLanguage.text("添加朋友"))
                }
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        Task { await workspace.refreshDirectory() }
                    } label: {
                        if store.directoryStatus == .loading { ProgressView() }
                        else { Image(systemName: "arrow.clockwise") }
                    }
                    .disabled(store.directoryStatus == .loading)
                    .accessibilityLabel(AppLanguage.text("同步通讯录"))
                }
            }
        }
        .alert(AppLanguage.text("通讯录"), isPresented: Binding(get: { notice != nil }, set: { if !$0 { notice = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { notice = nil }
        } message: { Text(notice ?? "") }
        .onAppear {
            Task { await workspace?.syncOpenIMContacts() }
        }
        .sheet(isPresented: $showMobileContacts) {
            if let workspace {
                MobileContactsMatchSheet(workspace: workspace, store: store)
            }
        }
        .sheet(isPresented: $showRadarSearch) {
            if let workspace {
                RadarSearchFriendsSheet(workspace: workspace, store: store)
            }
        }
    }

    @ViewBuilder
    private var content: some View {
        let all = friends
        let starredRows = all.filter(isStarred)
        let starredIDs = Set(starredRows.map(\.id))
        let groups = letterGroups(all.filter { !starredIDs.contains($0.id) })
        ScrollViewReader { proxy in
            List {
                if !isSearching, let workspace {
                    functionSection(workspace)
                }
                if !starredRows.isEmpty {
                    Section {
                        ForEach(starredRows) { chat in
                            friendRow(chat)
                        }
                    } header: {
                        Label(AppLanguage.text("星标朋友"), systemImage: "star").font(.subheadline)
                    }
                }
                ForEach(groups, id: \.letter) { group in
                    Section {
                        ForEach(group.rows) { chat in
                            friendRow(chat)
                        }
                    } header: {
                        Text(verbatim: group.letter)
                    }
                }
                if all.isEmpty {
                    ContentUnavailableView(
                        isSearching ? AppLanguage.text("没有匹配结果") : AppLanguage.text("暂无联系人"),
                        systemImage: isSearching ? "magnifyingglass" : "person.2",
                        description: Text(isSearching ? "" : AppLanguage.text("点击左上角同步通讯录。"))
                    )
                    .listRowSeparator(.hidden)
                } else {
                    Section {
                        Text("\(all.count) \(AppLanguage.text("位朋友"))")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity)
                            .listRowSeparator(.hidden)
                    } footer: {
                        if let workspace, workspace.updatingContactChanges {
                            Text(AppLanguage.text("正在同步联系人变更。"))
                        } else if store.directoryStatus == .partial {
                            Text(AppLanguage.text("已保存当前页，可以继续同步。"))
                        }
                    }
                }
            }
            .listStyle(.plain)
            .refreshable {
                await workspace?.refreshDirectory()
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索"))
            .overlay(alignment: .trailing) {
                if !isSearching, !all.isEmpty {
                    AlphabetIndexRail(
                        items: railItems(groups: groups, starredRows: starredRows),
                        onSelect: { item in
                            hudText = item.title ?? (item.symbol == "star" ? "★" : "⌕")
                            proxy.scrollTo(item.target, anchor: .top)
                        },
                        onEnd: {
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) { hudText = nil }
                        }
                    )
                    .padding(.vertical, 48)
                    .padding(.trailing, 2)
                }
            }
            .overlay {
                if let hudText {
                    Text(verbatim: hudText)
                        .font(.system(size: 40, weight: .bold))
                        .frame(width: 80, height: 80)
                        .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .allowsHitTesting(false)
                }
            }
        }
    }

    private func railItems(groups: [(letter: String, rows: [Chat])], starredRows: [Chat]) -> [IndexRailItem] {
        var items = [IndexRailItem(id: "top", title: nil, symbol: "magnifyingglass", target: "idx_top")]
        if let first = starredRows.first { items.append(IndexRailItem(id: "star", title: nil, symbol: "star", target: first.id)) }
        for group in groups {
            guard let first = group.rows.first else { continue }
            items.append(IndexRailItem(id: group.letter, title: group.letter, symbol: nil, target: first.id))
        }
        return items
    }

    @ViewBuilder
    private func functionSection(_ workspace: NativeWorkspace) -> some View {
        let chatsOnlyCount = (store.snapshot.directory?.contacts.values.filter {
            $0.blocked != true && $0.friendPrivacy?.chatsOnly == true
        }.count) ?? 0
        Section {
            NavigationLink {
                IncomingFriendsPanel(workspace: workspace, store: store)
            } label: {
                ContactFunctionRow(symbol: "person.badge.plus", color: ContactsPalette.orange,
                                   title: AppLanguage.text("新的朋友"), badge: store.unreadFriendRequestCount)
            }
            .id("idx_top")
            Button {
                showMobileContacts = true
            } label: {
                ContactFunctionRow(symbol: "phone.badge.plus", color: ContactsPalette.green,
                                   title: AppLanguage.text("手机联系人"))
            }
            .buttonStyle(.plain)
            Button {
                showRadarSearch = true
            } label: {
                ContactFunctionRow(symbol: "dot.radiowaves.left.and.right", color: ContactsPalette.blue,
                                   title: AppLanguage.text("雷达加朋友"))
            }
            .buttonStyle(.plain)
            NavigationLink {
                DirectoryToolsPanel(peer: "", store: store, workspace: workspace)
            } label: {
                ContactFunctionRow(symbol: "megaphone.fill", color: ContactsPalette.orange,
                                   title: AppLanguage.text("群发助手与清理工具"))
            }
            NavigationLink {
                FriendPermissionDirectoryPanel(store: store, workspace: workspace, initialFilter: .chatsOnly)
            } label: {
                ContactFunctionRow(symbol: "message.circle.fill", color: ContactsPalette.orange,
                                   title: AppLanguage.text("仅聊天的朋友"), badge: 0)
                    .overlay(alignment: .trailing) {
                        if chatsOnlyCount > 0 {
                            Text("\(chatsOnlyCount)").font(.footnote).foregroundStyle(.secondary)
                        }
                    }
            }
            NavigationLink {
                GroupChatsDirectoryPanel(store: store, workspace: workspace)
            } label: {
                ContactFunctionRow(symbol: "person.2.fill", color: ContactsPalette.green, title: AppLanguage.text("群聊"))
            }
            NavigationLink {
                ContactLabelsPanel(store: store, workspace: workspace)
            } label: {
                ContactFunctionRow(symbol: "tag.fill", color: ContactsPalette.blue, title: AppLanguage.text("标签"))
            }
            NavigationLink {
                OfficialAccountsHubPanel(store: store, workspace: workspace, initialMode: .service)
            } label: {
                ContactFunctionRow(symbol: "diamond.fill", color: ContactsPalette.cyan, title: AppLanguage.text("服务号"))
            }
            NavigationLink {
                WeComContactsDirectoryPanel(store: store, workspace: workspace)
            } label: {
                ContactFunctionRow(symbol: "bubble.left.and.text.bubble.right.fill", color: ContactsPalette.wecom,
                                   title: AppLanguage.text("企业微信联系人"))
            }
        }
    }

    private func friendRow(_ chat: Chat) -> some View {
        let starred = isStarred(chat)
        return NavigationLink {
            DirectoryDetail(chat: chat, store: store, workspace: workspace)
        } label: {
            HStack(spacing: 12) {
                Avatar(chat: chat, size: 40, store: store, workspace: workspace)
                Text(store.currentTitle(chat)).lineLimit(1)
                if let ts = store.snapshot.directory?.contacts[chat.id]?.textStatus, ts.isActive {
                    Spacer(minLength: 6)
                    Text(ts.label)
                        .font(.caption2)
                        .foregroundStyle(.teal)
                        .padding(.horizontal, 7).padding(.vertical, 2)
                        .background(Color.teal.opacity(0.12), in: Capsule())
                        .lineLimit(1)
                }
            }
        }
        .id(chat.id)
        .onAppear { workspace?.prioritizeContactName(chat, in: store) }
        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
            if let workspace, workspace.phase == .connected {
                Button(starred ? AppLanguage.text("取消星标") : AppLanguage.text("设为星标")) {
                    Task { await setStar(chat.id, !starred) }
                }
                .tint(.orange)
            }
        }
    }

    private func setStar(_ id: String, _ value: Bool) async {
        guard let workspace else { return }
        switch await workspace.callMobileFeature("contact_star_set", params: ["username": id, "starred": value]) {
        case .success(let reply):
            store.updateCachedStarred(reply.contactStar?.starred ?? value, for: id)
        case .failure(let error):
            notice = error.message
        }
    }
}

// MARK: - 群聊

@MainActor
struct GroupChatsDirectoryPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    @State private var query = ""
    @State private var togglingRoomID: String?
    @State private var toggleError: String?

    private func toggleSavedToContacts(_ chat: Chat, saved: Bool) async {
        guard let workspace, togglingRoomID == nil else { return }
        togglingRoomID = chat.id
        defer { togglingRoomID = nil }
        if case .failure(let err) = await workspace.setGroupSavedToContacts(room: chat.id, saved: saved) {
            toggleError = err.message
        }
    }

    var body: some View {
        let rows = store.categorizedDirectory(query)[.group] ?? []
        let unsavedCount = rows.filter { store.isGroupSavedToContacts($0.id) == false }.count
        List {
            if rows.isEmpty {
                ContentUnavailableView(AppLanguage.text("暂无群聊"), systemImage: "person.2")
            } else {
                Section {
                    ForEach(rows) { chat in
                        let isSaved = store.isGroupSavedToContacts(chat.id)
                        NavigationLink {
                            DirectoryDetail(chat: chat, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 12) {
                                Avatar(chat: chat, size: 40, store: store, workspace: workspace)
                                Text(store.currentTitle(chat)).lineLimit(2)
                                Spacer(minLength: 8)
                                if isSaved == false {
                                    Text(AppLanguage.text("未保存到通讯录"))
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(.orange)
                                        .padding(.horizontal, 7)
                                        .padding(.vertical, 3)
                                        .background(Color.orange.opacity(0.12), in: Capsule())
                                }
                            }
                        }
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            if workspace != nil, GroupCreationDraft.validRoom(chat.id), let isSaved {
                                if !isSaved {
                                    Button {
                                        Task { await toggleSavedToContacts(chat, saved: true) }
                                    } label: {
                                        Label(AppLanguage.text("保存到通讯录"), systemImage: "bookmark.fill")
                                    }
                                    .tint(.green)
                                    .disabled(togglingRoomID == chat.id)
                                } else {
                                    Button {
                                        Task { await toggleSavedToContacts(chat, saved: false) }
                                    } label: {
                                        Label(AppLanguage.text("移出通讯录"), systemImage: "bookmark.slash")
                                    }
                                    .tint(.orange)
                                    .disabled(togglingRoomID == chat.id)
                                }
                            }
                        }
                        .onAppear { workspace?.prioritizeContactName(chat, in: store) }
                    }
                } header: {
                    if unsavedCount > 0 {
                        Text(AppLanguage.text("共 \(rows.count) 个群聊，其中 \(unsavedCount) 个未保存到通讯录"))
                    }
                }
            }
        }
        .listStyle(.plain)
        .refreshable {
            await workspace?.refreshDirectory()
            workspace?.schedulePeerStatusCheck(Array(rows.prefix(64).map(\.id)), minInterval: .zero)
        }
        .onAppear {
            workspace?.schedulePeerStatusCheck(Array(rows.prefix(64).map(\.id)), minInterval: .seconds(30))
        }
        .alert(AppLanguage.text("群聊"), isPresented: Binding(get: { toggleError != nil }, set: { if !$0 { toggleError = nil } })) {
            Button(AppLanguage.text("好"), role: .cancel) { toggleError = nil }
        } message: {
            Text(toggleError ?? "")
        }
        .searchable(text: $query, prompt: AppLanguage.text("搜索"))
        .navigationTitle(AppLanguage.text("群聊"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let workspace {
                ToolbarItem(placement: .topBarTrailing) {
                    NavigationLink {
                        GroupCreationPanel(store: store, workspace: workspace) { room in
                            Conversation(chat: room, store: store, native: workspace)
                        }
                    } label: {
                        Image(systemName: "person.2.badge.plus")
                    }
                    .accessibilityLabel(AppLanguage.text("新建群聊"))
                }
            }
        }
    }
}

// MARK: - 企业微信联系人

@MainActor
struct WeComContactsDirectoryPanel: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    @State private var query = ""

    var body: some View {
        let rows = store.wecomDirectory(query)
        List {
            if let workspace, workspace.updatingOpenIMContacts {
                HStack(spacing: 10) {
                    ProgressView()
                    Text(AppLanguage.text("正在同步企业微信联系人。")).font(.footnote).foregroundStyle(.secondary)
                }
            } else if let err = workspace?.openIMSyncError {
                Text(AppLanguage.text("企业微信同步失败：") + err).font(.footnote).foregroundStyle(.red)
            }
            if rows.isEmpty {
                ContentUnavailableView(AppLanguage.text("暂无企业微信联系人"), systemImage: "building.2",
                                       description: Text(AppLanguage.text("这里显示已添加的企业微信联系人（@openim）。")))
            } else {
                ForEach(rows) { chat in
                    NavigationLink {
                        DirectoryDetail(chat: chat, store: store, workspace: workspace)
                    } label: {
                        HStack(spacing: 12) {
                            Avatar(chat: chat, size: 40, store: store, workspace: workspace)
                            Text(store.currentTitle(chat)).lineLimit(1)
                            WeComBadge(corpName: store.snapshot.directory?.contacts[chat.id]?.corpName)
                        }
                    }
                    .onAppear { workspace?.prioritizeContactName(chat, in: store) }
                }
            }
        }
        .listStyle(.plain)
        .refreshable {
            await workspace?.refreshDirectory()
        }
        .onAppear {
            workspace?.schedulePeerStatusCheck(Array(rows.prefix(32).map(\.id)))
        }
        .searchable(text: $query, prompt: AppLanguage.text("搜索"))
        .navigationTitle(AppLanguage.text("企业微信联系人"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let workspace {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        Task { await workspace.syncOpenIMContacts(force: true) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .disabled(workspace.updatingOpenIMContacts)
                }
            }
        }
        .task { await workspace?.syncOpenIMContacts() }
    }
}
