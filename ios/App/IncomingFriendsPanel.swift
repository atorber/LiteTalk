import SwiftUI

private extension FriendRequestDirection {
    var title: LocalizedStringKey {
        switch self {
        case .all: "全部"
        case .incoming: "收到"
        case .outgoing: "发出"
        }
    }
}

private enum FriendListItem: Identifiable {
    case event(IncomingFriendEvent)
    case journal(FriendRequestJournal.Record)

    var id: String {
        switch self {
        case .event(let e): "event:\(e.peerKey ?? e.id)"
        case .journal(let r): "journal:\(r.key ?? r.id)"
        }
    }

    var peer: String {
        switch self {
        case .event(let e): e.peer
        case .journal(let r): r.peer
        }
    }

    var timestamp: UInt32 {
        switch self {
        case .event(let e): e.timestamp
        case .journal(let r): r.submittedAt
        }
    }
}

@MainActor
struct IncomingFriendsPanel: View {
    let workspace: NativeWorkspace
    let store: DemoStore

    @Environment(\.scenePhase) private var scene
    @State private var direction: FriendRequestDirection = .all
    @State private var query = ""
    @State private var journalRecords: [FriendRequestJournal.Record] = []
    @State private var actionError: String?

    private var connected: Bool { workspace.phase == .connected && workspace.inbox === store }

    private func reloadJournal() {
        journalRecords = (try? workspace.friendRequestHistory()) ?? []
    }

    private func mergedItems() -> [FriendListItem] {
        let events = store.friendRequestRows(direction, query: query)
        var items = events.map(FriendListItem.event)
        if direction != .incoming {
            let allEvents = store.snapshot.friendRequests ?? []
            var existingKeys = Set(events.compactMap(\.peerKey))
            existingKeys.formUnion(allEvents.compactMap(\.peerKey))
            existingKeys.formUnion(allEvents.compactMap(\.encryptedPeerKey))
            let search = PeerSearchQuery(query)
            var seenJournal = Set<String>()
            for rec in journalRecords {
                guard let key = rec.key, !existingKeys.contains(key), seenJournal.insert(key).inserted else { continue }
                if !search.isEmpty {
                    let nick = rec.nickname ?? store.snapshot.directory?.contacts[rec.peer]?.nickname ?? ""
                    guard search.matches([rec.peer, nick, rec.greeting ?? ""]) else { continue }
                }
                items.append(.journal(rec))
            }
        }
        return items.sorted { $0.timestamp > $1.timestamp }
    }

    var body: some View {
        Group {
            if connected {
                let items = mergedItems()
                let searching = !PeerSearchQuery(query).isEmpty
                List {
                    Section {
                        Picker("申请方向", selection: $direction) {
                            ForEach(FriendRequestDirection.allCases) { item in
                                Text(item.title).tag(item)
                            }
                        }
                        .pickerStyle(.segmented)
                        .listRowBackground(Color.clear)
                    }
                    if let actionError {
                        Section {
                            Text(verbatim: actionError)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if items.isEmpty {
                        Section {
                            if searching {
                                ContentUnavailableView.search
                            } else {
                                ContentUnavailableView("暂无新的朋友", systemImage: "person.crop.circle.badge.plus",
                                                       description: Text("下拉同步微信返回的记录。"))
                            }
                        } footer: {
                            Text("仅显示同步到这台 iPhone 或本机发出的记录。发出不代表对方已接受。")
                        }
                    } else {
                        let now = Date().timeIntervalSince1970
                        let recentItems = items.filter { now - TimeInterval($0.timestamp) <= IncomingFriendEvent.maxAge }
                        let olderItems = items.filter { now - TimeInterval($0.timestamp) > IncomingFriendEvent.maxAge }
                        if !recentItems.isEmpty {
                            Section {
                                ForEach(recentItems) { item in
                                    friendListRow(item)
                                }
                            } header: {
                                Text("近三天")
                            } footer: {
                                if olderItems.isEmpty {
                                    Text("仅显示同步到这台 iPhone 或本机发出的记录。发出不代表对方已接受。")
                                }
                            }
                        }
                        if !olderItems.isEmpty {
                            Section {
                                ForEach(olderItems) { item in
                                    friendListRow(item)
                                }
                            } header: {
                                Text("三天前")
                            } footer: {
                                Text("仅显示同步到这台 iPhone 或本机发出的记录。发出不代表对方已接受。")
                            }
                        }
                    }
                }
                .listStyle(.insetGrouped)
                .searchable(text: $query, prompt: "搜索账号、昵称或验证消息")
                .scrollDismissesKeyboard(.interactively)
                .refreshable {
                    await workspace.refresh()
                    reloadJournal()
                    store.markFriendRequestsRead()
                }
                .onAppear {
                    reloadJournal()
                    store.markFriendRequestsRead()
                }
                .task {
                    let hasMissingCorp = (store.snapshot.friendRequests ?? []).contains { ev in
                        ev.isWeCom && ev.resolvedCorpName(in: store) == nil
                    } || journalRecords.contains { rec in
                        DirectoryCache.validOpenIM(rec.peer) && store.snapshot.directory?.contacts[rec.peer]?.corpName == nil
                    }
                    if hasMissingCorp {
                        await workspace.syncOpenIMContacts(force: false)
                    }
                }
                .onChange(of: store.snapshot.friendRequests?.count ?? 0) { _, _ in
                    store.markFriendRequestsRead()
                }
            } else {
                ContentUnavailableView("账户已断开", systemImage: "lock")
            }
        }
        .navigationTitle("新的朋友")
        .navigationBarTitleDisplayMode(.inline)
        .onChange(of: scene) { _, phase in
            if phase == .background { query = "" }
            else if phase == .active {
                reloadJournal()
                store.markFriendRequestsRead()
            }
        }
    }

    @ViewBuilder
    private func friendListRow(_ item: FriendListItem) -> some View {
        switch item {
        case .event(let event):
            eventRow(event)
        case .journal(let record):
            journalRow(record)
        }
    }

    @ViewBuilder
    private func eventRow(_ event: IncomingFriendEvent) -> some View {
        let outgoingRec = journalRecords.first {
            $0.key == event.peerKey || (event.encryptedPeerKey != nil && $0.key == event.encryptedPeerKey)
        }
        let status = store.friendRequestStatus(for: event.peer, latest: event, outgoingJournal: outgoingRec)
        NavigationLink {
            IncomingFriendDetail(peer: event.peer, workspace: workspace, store: store,
                                 mayReviewIncoming: event.effectiveIncoming)
        } label: {
            HStack(spacing: 12) {
                FriendRequestAvatar(peer: event.peer, displayName: event.displayName(in: store),
                                    avatarURL: event.resolvedAvatarURL, size: 44, store: store, workspace: workspace)
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 5) {
                        Text(verbatim: event.displayName(in: store))
                            .font(.headline)
                            .lineLimit(1)
                        if event.isWeCom {
                            WeComBadge(corpName: event.resolvedCorpName(in: store))
                        }
                    }
                    if event.effectiveIncoming, let source = event.sourceDescription(in: store) {
                        Text(verbatim: source)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    let subtitleText: String = {
                        if event.greeting.isEmpty {
                            return event.effectiveIncoming
                                ? AppLanguage.text("请求添加你为朋友")
                                : AppLanguage.text("等待对方通过验证")
                        }
                        return event.isMessageSentByMe ? "我: \(event.greeting)" : event.greeting
                    }()
                    Text(verbatim: subtitleText)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                }
                Spacer(minLength: 8)
                FriendStatusBadge(status: status, isOutgoing: event.isVerifyRequestFromMe)
            }
            .padding(.vertical, 4)
            .accessibilityElement(children: .combine)
        }
        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
            if status == .pendingIncoming {
                Button("拒绝", role: .destructive) {
                    Task {
                        let outcome = await store.rejectFriend(event, using: workspace)
                        if outcome == .notSubmitted {
                            actionError = AppLanguage.text("未能提交拒绝操作，请进入详情页重试。")
                        }
                    }
                }
                Button("接受") {
                    Task {
                        let outcome = await store.acceptFriend(event, privacy: FriendPrivacy(), using: workspace)
                        if outcome == .accepted || outcome == .added {
                            await workspace.refreshAfterFriendAccepted(peer: event.peer)
                        } else if outcome == .notSubmitted || outcome == .needsReview {
                            actionError = outcome.title
                        }
                    }
                }
                .tint(.green)
            }
            if let deletion = store.friendHistoryDeletion(for: event.peer) {
                Button("删除", role: .destructive) {
                    let result = store.deleteFriendHistory(deletion)
                    actionError = result.failureMessage
                }
            }
        }
    }

    @ViewBuilder
    private func journalRow(_ record: FriendRequestJournal.Record) -> some View {
        let isFriend = store.isExistingFriend(record.peer)
        let isExpired = Date().timeIntervalSince1970 - Double(record.submittedAt) > IncomingFriendEvent.maxAge
        let status: FriendRequestDisplayStatus = isFriend || record.outcome == .added
            ? .added
            : (record.outcome == .submitting ? .submitting
               : (record.outcome == .needsReview ? .needsReview
                  : (isExpired ? .expired : .waitingOutgoing)))
        let chat = store.chatForFriend(record.peer)
        let displayTitle = [
            record.nickname,
            store.snapshot.directory?.contacts[record.peer]?.remark,
            store.snapshot.directory?.contacts[record.peer]?.nickname,
            chat.title,
        ].compactMap { $0?.trimmingCharacters(in: .whitespacesAndNewlines) }.first(where: { !$0.isEmpty }) ?? record.peer
        let subtitle = (record.greeting?.isEmpty == false) ? "我: \(record.greeting!)" : record.outcome.title
        NavigationLink {
            if status == .added {
                Conversation(chat: chat, store: store, native: workspace)
            } else {
                FriendRequestPanel(workspace: workspace, store: store, initialQuery: record.peer)
            }
        } label: {
            HStack(spacing: 12) {
                FriendRequestAvatar(peer: record.peer, displayName: displayTitle,
                                    avatarURL: record.avatarURL, size: 44, store: store, workspace: workspace)
                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 5) {
                        Text(verbatim: displayTitle)
                            .font(.headline)
                            .lineLimit(1)
                        if DirectoryCache.validOpenIM(record.peer) {
                            WeComBadge(corpName: store.snapshot.directory?.contacts[record.peer]?.corpName)
                        }
                    }
                    Text(verbatim: subtitle)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 8)
                FriendStatusBadge(status: status, isOutgoing: true)
            }
            .padding(.vertical, 4)
            .accessibilityElement(children: .combine)
        }
    }
}

private struct FriendStatusBadge: View {
    let status: FriendRequestDisplayStatus
    var isOutgoing: Bool = false

    var body: some View {
        switch status {
        case .pendingIncoming:
            Text("接受")
                .font(.caption.weight(.semibold))
                .foregroundStyle(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(Color.green, in: Capsule())
        case .added:
            HStack(spacing: 3) {
                if isOutgoing { Image(systemName: "arrow.up.right").font(.caption2) }
                Text("已添加")
            }
            .font(.caption.weight(.medium))
            .foregroundStyle(.secondary)
        case .waitingOutgoing:
            HStack(spacing: 3) {
                if isOutgoing { Image(systemName: "arrow.up.right").font(.caption2) }
                Text("等待验证")
            }
            .font(.caption.weight(.medium))
            .foregroundStyle(.secondary)
        case .declined:
            Text("已拒绝")
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
        case .expired:
            HStack(spacing: 3) {
                if isOutgoing { Image(systemName: "arrow.up.right").font(.caption2) }
                Text("已过期")
            }
            .font(.caption.weight(.medium))
            .foregroundStyle(.secondary)
        case .submitting:
            Text("处理中…")
                .font(.caption.weight(.medium))
                .foregroundStyle(.orange)
        case .needsReview:
            Text("待确认")
                .font(.caption.weight(.medium))
                .foregroundStyle(.orange)
        case .unavailable:
            Text("不可用")
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
        }
    }
}

@MainActor
private struct FriendRequestAvatar: View {
    let peer: String
    let displayName: String
    let avatarURL: String?
    let size: CGFloat
    let store: DemoStore
    let workspace: NativeWorkspace

    @State private var remoteImage: UIImage?

    private var hasKnownProfile: Bool {
        store.snapshot.directory?.contacts[peer] != nil || store.isKnownIdentity(peer)
    }

    var body: some View {
        Group {
            if let remoteImage {
                Image(uiImage: remoteImage)
                    .resizable()
                    .scaledToFill()
                    .frame(width: size, height: size)
                    .clipShape(RoundedRectangle(cornerRadius: size * 0.22, style: .continuous))
            } else if hasKnownProfile {
                Avatar(chat: store.chatForFriend(peer, fallbackTitle: displayName),
                       size: size, store: store, workspace: workspace)
            } else {
                ZStack {
                    RoundedRectangle(cornerRadius: size * 0.22, style: .continuous)
                        .fill(Color.teal.opacity(0.14))
                    Text(String(displayName.prefix(1)).uppercased())
                        .font(.system(size: size * 0.42, weight: .semibold))
                        .foregroundStyle(.teal)
                }
                .frame(width: size, height: size)
            }
        }
        .task(id: avatarURL) {
            guard !store.isExistingFriend(peer),
                  let url = avatarURL,
                  !url.isEmpty,
                  remoteImage == nil else { return }
            if let img = try? await workspace.loadForwardedAvatar(url: url) {
                remoteImage = img
            }
        }
    }
}

private struct FriendDirectionLabel: View {
    let incoming: Bool

    var body: some View {
        Label {
            Text(incoming ? FriendRequestDirection.incoming.title : FriendRequestDirection.outgoing.title)
        } icon: {
            Image(systemName: incoming ? "arrow.down.left" : "arrow.up.right")
        }
        .font(.caption)
        .foregroundStyle(.secondary)
    }
}

@MainActor
struct IncomingFriendDetail: View {
    let peer: String
    let workspace: NativeWorkspace
    let store: DemoStore
    var mayReviewIncoming = true

    @Environment(\.scenePhase) private var scene
    @State private var privacy = FriendPrivacy()
    @State private var remark = ""
    @State private var selection: PendingAcceptance?
    @State private var confirm = false
    @State private var pendingRejection: IncomingFriendEvent?
    @State private var confirmReject = false
    @State private var replyText = ""
    @State private var showReplySheet = false
    @State private var localReplies: [(text: String, date: Date)] = []
    @State private var historyDeletion: PendingHistoryDeletion?
    @State private var confirmDeletion = false
    @State private var deletedHistory = false
    @State private var working = false
    @State private var note: String?
    @State private var generation = UUID()

    private struct PendingAcceptance {
        let event: IncomingFriendEvent
        let privacy: FriendPrivacy
        let remark: String
    }

    private struct PendingHistoryDeletion {
        let target: FriendHistoryDeletion
        let accountLease: UUID
        let displayPeer: String
    }

    private var connected: Bool { workspace.phase == .connected && workspace.inbox === store }

    var body: some View {
        Group {
            let history = store.friendHistory(for: peer, direction: .all)
            let latestIncoming = mayReviewIncoming ? history.first(where: \.effectiveIncoming) : nil
            if connected, let head = history.first {
                let latest = latestIncoming ?? head
                let status = store.friendRequestStatus(for: peer, latest: latest)
                let displayName = head.displayName(in: store)
                Form {
                    profileHeaderSection(head: head, displayName: displayName, status: status)

                    if let warning = history.compactMap(\.suspiciousWarning).first, !warning.isEmpty {
                        Section {
                            Label {
                                Text(verbatim: warning)
                                    .font(.footnote)
                                    .foregroundStyle(.orange)
                            } icon: {
                                Image(systemName: "exclamationmark.triangle.fill")
                                    .foregroundStyle(.orange)
                            }
                        }
                    }

                    actionSection(head: head, latestIncoming: latestIncoming, displayName: displayName, status: status)

                    if working || note != nil {
                        Section {
                            if working { ProgressView("正在提交…") }
                            if let note { Text(verbatim: note).font(.footnote).foregroundStyle(.secondary) }
                        }
                    }

                    historySection(history: history, latestIncoming: latestIncoming, status: status)

                    deletionSection(for: head, displayName: displayName)
                }
            } else if connected, deletedHistory {
                ContentUnavailableView("已删除本机申请记录", systemImage: "checkmark.circle",
                                       description: Text("微信上的申请和好友关系没有改变。"))
            } else {
                ContentUnavailableView("申请已不可查看", systemImage: "person.crop.circle.badge.exclamationmark")
            }
        }
        .navigationTitle("朋友验证")
        .navigationBarTitleDisplayMode(.inline)
        .alert("通过好友验证？", isPresented: $confirm, presenting: selection) { frozen in
            Button("确认接受") { accept(frozen) }
            Button(AppLanguage.text("取消"), role: .cancel) { selection = nil }
        } message: { frozen in
            Text(AppLanguage.text("friends.request.accept", defaultValue: "准备接受「\(frozen.event.displayName(in: store))」的申请。"))
        }
        .confirmationDialog("拒绝好友申请？", isPresented: $confirmReject, titleVisibility: .visible,
                            presenting: pendingRejection) { frozen in
            Button("确认拒绝", role: .destructive) { reject(frozen) }
            Button(AppLanguage.text("取消"), role: .cancel) { pendingRejection = nil }
        } message: { frozen in
            Text("将拒绝「\(frozen.displayName(in: store))」的当前好友申请。")
        }
        .sheet(isPresented: $showReplySheet) {
            NavigationStack {
                Form {
                    Section("回复验证消息") {
                        TextField("输入回复内容", text: $replyText, axis: .vertical)
                            .lineLimit(2...5)
                    }
                }
                .navigationTitle("回复")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") { showReplySheet = false }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("发送") {
                            let text = replyText
                            showReplySheet = false
                            if let latest = store.friendHistory(for: peer, direction: .incoming).first {
                                sendReply(latest, text: text)
                            }
                        }
                        .disabled(replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || working)
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .onChange(of: scene) { _, phase in
            if phase == .background { resetSelection() }
        }
        .onChange(of: connected) { _, available in
            if !available { resetSelection() }
        }
        .onDisappear(perform: resetSelection)
    }

    @ViewBuilder
    private func profileHeaderSection(head: IncomingFriendEvent, displayName: String,
                                      status: FriendRequestDisplayStatus) -> some View {
        Section {
            HStack(spacing: 14) {
                FriendRequestAvatar(peer: head.peer, displayName: displayName,
                                    avatarURL: head.bigAvatarURL ?? head.resolvedAvatarURL,
                                    size: 58, store: store, workspace: workspace)
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 6) {
                        Text(verbatim: displayName)
                            .font(.title3.weight(.semibold))
                            .textSelection(.enabled)
                        if head.isWeCom {
                            WeComBadge(corpName: head.resolvedCorpName(in: store))
                        }
                        if let sex = head.sexLabel {
                            Text(verbatim: sex)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    if let alias = head.alias, !alias.isEmpty {
                        Text("微信号：\(alias)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    } else {
                        Text("账号：\(head.peer)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                    }
                    if let region = head.region, !region.isEmpty {
                        Text("地区：\(region)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer()
                FriendStatusBadge(status: status, isOutgoing: head.isVerifyRequestFromMe)
            }
            .padding(.vertical, 4)

            if let source = head.sourceDescription(in: store) {
                LabeledContent("来源", value: source)
            }
            if let sig = head.signature, !sig.isEmpty {
                LabeledContent("个性签名", value: sig)
            }
        }
    }

    @ViewBuilder
    private func actionSection(head: IncomingFriendEvent, latestIncoming: IncomingFriendEvent?,
                               displayName: String, status: FriendRequestDisplayStatus) -> some View {
        switch status {
        case .pendingIncoming:
            if let latest = latestIncoming {
                Section("验证处理") {
                    if !latest.peer.hasSuffix("@openim") {
                        TextField("设置备注名（可选）", text: $remark)
                    }
                    FriendPrivacyOptions(peer: latest.peer, privacy: $privacy)
                    Button {
                        selection = .init(event: latest, privacy: privacy, remark: remark)
                        confirm = true
                    } label: {
                        Label("通过验证", systemImage: "person.badge.plus")
                            .frame(maxWidth: .infinity, minHeight: 40)
                            .fontWeight(.semibold)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.green)
                    .disabled(working)

                    Button(role: .destructive) {
                        pendingRejection = latest
                        confirmReject = true
                    } label: {
                        Label("拒绝申请", systemImage: "xmark.circle")
                            .frame(maxWidth: .infinity, minHeight: 38)
                    }
                    .disabled(working)
                }
            }
        case .added:
            Section {
                NavigationLink {
                    Conversation(chat: store.chatForFriend(peer, fallbackTitle: displayName),
                                 store: store, native: workspace)
                } label: {
                    Label("发消息", systemImage: "bubble.left.and.bubble.right.fill")
                        .font(.headline)
                        .foregroundStyle(.green)
                        .frame(minHeight: 44)
                }
                if store.isExistingFriend(peer) {
                    NavigationLink {
                        DirectoryDetail(chat: store.chatForFriend(peer, fallbackTitle: displayName),
                                        store: store, workspace: workspace)
                    } label: {
                        Label("查看联系人资料", systemImage: "person.text.rectangle")
                    }
                }
            } footer: {
                Text("已通过验证并生成打招呼记录，可直接进入聊天。")
            }
        case .declined:
            Section {
                Text("已拒绝该好友申请。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        case .waitingOutgoing:
            Section {
                Text("已发送好友验证申请，等待对方通过。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        case .expired:
            Section {
                Text("朋友请求已过期，请主动添加对方。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                NavigationLink {
                    FriendRequestPanel(workspace: workspace, store: store, initialQuery: head.alias ?? head.peer)
                } label: {
                    Label("前往添加好友", systemImage: "person.badge.plus")
                }
            }
        case .submitting, .needsReview:
            Section {
                Text("处理结果待确认，不会自动重试。")
                    .font(.footnote)
                    .foregroundStyle(.orange)
            }
        case .unavailable:
            Section {
                Text("这条申请目前不可操作。")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private func historySection(history: [IncomingFriendEvent], latestIncoming: IncomingFriendEvent?,
                                status: FriendRequestDisplayStatus) -> some View {
        let chronological = Array(history.reversed())
        Section {
            ForEach(chronological) { event in
                VStack(alignment: .leading, spacing: 5) {
                    HStack {
                        FriendDirectionLabel(incoming: !event.isMessageSentByMe)
                        Spacer()
                        Text(event.date, format: .dateTime.month().day().hour().minute())
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Text(verbatim: event.greeting.isEmpty ? AppLanguage.text("没有填写验证消息") : event.greeting)
                        .font(.body)
                        .textSelection(.enabled)
                }
                .padding(.vertical, 3)
            }
            ForEach(localReplies.indices, id: \.self) { idx in
                let item = localReplies[idx]
                VStack(alignment: .leading, spacing: 5) {
                    HStack {
                        FriendDirectionLabel(incoming: false)
                        Spacer()
                        Text(item.date, format: .dateTime.month().day().hour().minute())
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Text(verbatim: item.text)
                        .font(.body)
                }
                .padding(.vertical, 3)
            }
            if status == .pendingIncoming, let latest = latestIncoming, !latest.peer.hasSuffix("@openim") {
                Button {
                    replyText = ""
                    showReplySheet = true
                } label: {
                    Label("回复验证消息", systemImage: "arrowshape.turn.up.left")
                }
                .disabled(working)
            }
        } header: {
            Text("验证对话")
        }
    }

    private func deletionSection(for head: IncomingFriendEvent, displayName: String) -> some View {
        Section {
            Button(role: .destructive) {
                guard scene == .active, !working,
                      let lease = workspace.foregroundInboxScope(store: store),
                      let target = store.friendHistoryDeletion(for: head.peer) else { return }
                historyDeletion = .init(target: target, accountLease: lease, displayPeer: displayName)
                confirmDeletion = true
            } label: {
                Label("删除本机申请记录", systemImage: "trash")
                    .frame(minHeight: 44)
            }
            .disabled(working)
            .confirmationDialog("删除本机申请记录？", isPresented: $confirmDeletion, titleVisibility: .visible,
                                presenting: historyDeletion) { frozen in
                Button("删除本机记录", role: .destructive) { deleteHistory(frozen) }
                Button(AppLanguage.text("取消"), role: .cancel) { historyDeletion = nil }
            } message: { frozen in
                Text(AppLanguage.text("friends.request.deleteLocal", defaultValue: "将删除这台 iPhone 与「\(frozen.displayPeer)」的 \(frozen.target.count) 条申请记录。不会拒绝或撤回申请，也不会删除联系人。"))
            }
        } footer: {
            Text("仅删除这台 iPhone 上的申请记录，不影响聊天记录或好友关系。")
        }
    }

    private func deleteHistory(_ frozen: PendingHistoryDeletion) {
        defer { historyDeletion = nil }
        guard scene == .active, !working, let current = historyDeletion,
              current.target == frozen.target, current.accountLease == frozen.accountLease,
              workspace.foregroundInboxScope(store: store) == frozen.accountLease else { return }
        let result = store.deleteFriendHistory(frozen.target)
        note = result.failureMessage
        if result == .deleted {
            deletedHistory = true
            selection = nil
            confirm = false
            privacy = .init()
        }
    }

    private func accept(_ frozen: PendingAcceptance) {
        guard mayReviewIncoming, connected, scene == .active, selection?.event == frozen.event,
              store.canAcceptFriend(frozen.event), !working else {
            note = AppLanguage.text("申请已经变化，请刷新后重新查看。")
            return
        }
        let request = generation
        selection = nil
        working = true
        note = nil
        Task {
            guard request == generation, connected, scene == .active else { working = false; return }
            let result = await store.acceptFriend(frozen.event, privacy: frozen.privacy, using: workspace)
            if result == .accepted || result == .added {
                await workspace.refreshAfterFriendAccepted(peer: frozen.event.peer, remark: frozen.remark)
            }
            working = false
            guard request == generation, connected, scene == .active else { return }
            if result == .notSubmitted && store.friendAcceptance(for: peer)?.matches(frozen.event) != true {
                note = AppLanguage.text("未提交，可能是申请已变化或本机无法保存。")
            } else if result == .needsReview {
                note = AppLanguage.text("接受结果待确认，不会自动重试。")
            } else if result == .rejected {
                note = AppLanguage.text("微信未接受此次操作。")
            }
        }
    }

    private func reject(_ frozen: IncomingFriendEvent) {
        pendingRejection = nil
        guard mayReviewIncoming, connected, scene == .active,
              store.canAcceptFriend(frozen), !working else {
            note = AppLanguage.text("申请已经变化，请刷新后重新查看。")
            return
        }
        let request = generation
        working = true
        note = nil
        Task {
            guard request == generation, connected, scene == .active else { working = false; return }
            let result = await store.rejectFriend(frozen, using: workspace)
            working = false
            guard request == generation, connected, scene == .active else { return }
            if result == .notSubmitted {
                note = AppLanguage.text("未提交拒绝操作，请稍后重试。")
            } else if result == .needsReview {
                note = AppLanguage.text("拒绝结果待确认，不会自动重试。")
            } else if result == .declined {
                note = AppLanguage.text("已拒绝该好友申请。")
            }
        }
    }

    private func sendReply(_ frozen: IncomingFriendEvent, text: String) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, connected, scene == .active, !working else { return }
        let request = generation
        working = true
        note = nil
        Task {
            guard request == generation, connected, scene == .active else { working = false; return }
            let result = await workspace.submitFriendReply(frozen, text: trimmed)
            if result == .accepted {
                localReplies.append((trimmed, Date()))
                await workspace.refresh()
                note = AppLanguage.text("已发送验证回复。")
            } else if result == .rejected {
                note = AppLanguage.text("回复失败，微信未接受该回复。")
            } else if result == .notSubmitted {
                note = AppLanguage.text("未能提交回复，请检查申请状态。")
            } else {
                note = AppLanguage.text("回复结果待确认。")
            }
            working = false
        }
    }

    private func resetSelection() {
        generation = UUID()
        confirm = false
        selection = nil
        confirmReject = false
        pendingRejection = nil
        showReplySheet = false
        historyDeletion = nil
        confirmDeletion = false
        privacy = .init()
    }
}
