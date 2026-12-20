import SwiftUI

// MARK: - WeChat Video Card Share Payload & Coordinator

struct PiliSharePayload: Identifiable, Hashable, Sendable {
    let id: String
    let title: String
    let author: String
    let coverURL: String
    let webURL: String
    let bvid: String
    let durationSeconds: Int
    let viewCount: Int
    let isLive: Bool

    static func video(_ item: PiliVideoItem) -> PiliSharePayload {
        PiliSharePayload(
            id: item.id,
            title: item.title,
            author: item.authorName,
            coverURL: item.coverURL,
            webURL: item.webURL,
            bvid: item.bvid.isEmpty ? "av\(item.aid)" : item.bvid,
            durationSeconds: item.durationSeconds,
            viewCount: item.viewCount,
            isLive: false
        )
    }

    static func live(_ room: PiliLiveRoomItem) -> PiliSharePayload {
        PiliSharePayload(
            id: "live_\(room.roomid)",
            title: room.title,
            author: room.uname,
            coverURL: room.coverURL.isEmpty ? room.face : room.coverURL,
            webURL: room.webURL,
            bvid: "live-\(room.roomid)",
            durationSeconds: 0,
            viewCount: room.online,
            isLive: true
        )
    }

    static func bangumi(_ item: PiliBangumiItem) -> PiliSharePayload {
        PiliSharePayload(
            id: "ss_\(item.seasonId)",
            title: item.title,
            author: item.newEpDesc.isEmpty ? "B站番剧" : item.newEpDesc,
            coverURL: item.coverURL,
            webURL: "https://www.bilibili.com/bangumi/play/ss\(item.seasonId)",
            bvid: "ss\(item.seasonId)",
            durationSeconds: 0,
            viewCount: item.viewCount,
            isLive: false
        )
    }

    static func article(cvID: Int, title: String, author: String, coverURL: String) -> PiliSharePayload {
        PiliSharePayload(
            id: "cv_\(cvID)",
            title: title,
            author: author,
            coverURL: coverURL,
            webURL: "https://www.bilibili.com/read/cv\(cvID)/",
            bvid: "cv\(cvID)",
            durationSeconds: 0,
            viewCount: 0,
            isLive: false
        )
    }

    static func dynamic(_ item: PiliDynamicItem) -> PiliSharePayload {
        let link = "https://t.bilibili.com/\(item.idStr)"
        let titleText = item.text.isEmpty ? (item.video?.title ?? "\(item.authorName) 的动态") : item.text
        return PiliSharePayload(
            id: "dyn_\(item.idStr)",
            title: PiliFormat.safeShareText(titleText, max: 120),
            author: item.authorName,
            coverURL: item.images.first ?? item.video?.coverURL ?? item.authorFace,
            webURL: link,
            bvid: "dyn-\(item.idStr)",
            durationSeconds: 0,
            viewCount: item.likeCount,
            isLive: false
        )
    }

    func makeWeChatLinkCard(note: String? = nil) -> LinkCard? {
        let baseTitle = PiliFormat.safeShareText(title, max: 300)
        let cardTitle = isLive ? "[B站直播] \(baseTitle)" : baseTitle
        var summaryParts: [String] = []
        if let note {
            let cleanNote = PiliFormat.safeShareText(note, max: 200)
            if !cleanNote.isEmpty { summaryParts.append(cleanNote) }
        }
        if !author.isEmpty {
            summaryParts.append(isLive ? "主播: \(PiliFormat.safeShareText(author, max: 80))" : "UP主: \(PiliFormat.safeShareText(author, max: 80))")
        }
        if !isLive && durationSeconds > 0 {
            summaryParts.append(PiliFormat.duration(durationSeconds))
        }
        if viewCount > 0 {
            summaryParts.append(isLive ? "\(PiliFormat.count(viewCount))人气" : "\(PiliFormat.count(viewCount))播放")
        }
        let summary = PiliFormat.safeShareText(summaryParts.joined(separator: " · "), max: 600)
        let thumb = PiliFormat.httpsURL(coverURL, stripResizeSuffix: true)

        if let card = LinkCard.draft(title: cardTitle, address: webURL, summary: summary, thumb: thumb) {
            return card
        }
        return LinkCard.draft(title: cardTitle, address: webURL, summary: summary, thumb: "")
    }
}

struct PiliShareOutcome: Sendable {
    let successCount: Int
    let totalCount: Int
    let message: String

    var isAllSucceeded: Bool { totalCount > 0 && successCount == totalCount }
}

enum PiliShareRecipientSource: String, CaseIterable, Identifiable, Sendable {
    case recent = "最近会话"
    case all = "全部"
    case friends = "好友"
    case groups = "群聊"

    var id: String { rawValue }
    var title: String { rawValue }
}

@MainActor
enum PiliShareCoordinator {
    static func readiness(store: DemoStore, workspace: NativeWorkspace?) -> (ok: Bool, reason: String?) {
        guard let workspace else {
            return (false, "当前未配置微信账号连接")
        }
        guard workspace.phase == .connected else {
            return (false, "微信尚未连接，请先在「微信」或「设置」页面恢复连接")
        }
        guard !workspace.syncing else {
            return (false, "微信正在同步消息，请稍候再试")
        }
        guard store.hasOpenLiveInbox else {
            return (false, "微信会话尚未就绪")
        }
        return (true, nil)
    }

    private static func filterEligible(
        _ rawChats: [Chat],
        store: DemoStore,
        workspace: NativeWorkspace
    ) -> [Chat] {
        rawChats.filter { chat in
            chat.id != workspace.account
                && store.canMessageIdentity(chat.id)
                && workspace.permitsOrdinaryMessage(to: chat.id)
        }
    }

    static func eligibleChats(
        query: String,
        scope: ConversationPickerScope,
        store: DemoStore,
        workspace: NativeWorkspace?
    ) -> [Chat] {
        guard let workspace else { return [] }
        return filterEligible(
            store.pickableConversations(query, scope: scope, excluding: []),
            store: store,
            workspace: workspace
        )
    }

    static func recentChats(
        query: String,
        store: DemoStore,
        workspace: NativeWorkspace?
    ) -> [Chat] {
        guard let workspace, store.hasOpenLiveInbox else { return [] }
        return filterEligible(
            store.matchingChats(query),
            store: store,
            workspace: workspace
        )
    }

    static func chats(
        for source: PiliShareRecipientSource,
        query: String,
        store: DemoStore,
        workspace: NativeWorkspace?
    ) -> [Chat] {
        switch source {
        case .recent:
            return recentChats(query: query, store: store, workspace: workspace)
        case .all:
            return eligibleChats(query: query, scope: .all, store: store, workspace: workspace)
        case .friends:
            return eligibleChats(query: query, scope: .nonGroup, store: store, workspace: workspace)
        case .groups:
            return eligibleChats(query: query, scope: .groups, store: store, workspace: workspace)
        }
    }

    static func chatSymbol(for chat: Chat) -> String {
        if chat.group { return "person.2.fill" }
        if chat.isFileTransfer { return "folder.fill" }
        return "person.crop.circle.fill"
    }

    static func chatTint(for chat: Chat) -> Color {
        if chat.group { return Color.blue }
        if chat.isFileTransfer { return Color.orange }
        return Color.green
    }

    static func chatSubtitle(
        for chat: Chat,
        source: PiliShareRecipientSource,
        store: DemoStore
    ) -> String {
        var parts: [String] = []
        if store.isPinned(chat.id) {
            parts.append("置顶")
        }
        if chat.group {
            parts.append("群聊")
        } else if chat.isFileTransfer {
            parts.append("文件传输助手")
        } else {
            parts.append("联系人")
        }
        if source == .recent {
            parts.append("最近会话")
        }
        return parts.joined(separator: " · ")
    }

    static func displayNames(for memberIDs: [String], store: DemoStore) -> [String] {
        memberIDs.map { id in
            if let chat = store.chats.first(where: { $0.id == id }) {
                return store.currentTitle(chat)
            }
            return Chat.builtinFallback(for: id)?.title ?? id
        }
    }

    static func share(
        _ payload: PiliSharePayload,
        to recipientIDs: [String],
        targetLabel: String,
        note: String? = nil,
        store: DemoStore,
        workspace: NativeWorkspace?,
        groupStore: PiliQuickShareGroupStore
    ) async -> PiliShareOutcome {
        let ready = readiness(store: store, workspace: workspace)
        guard ready.ok, let workspace else {
            return PiliShareOutcome(successCount: 0, totalCount: recipientIDs.count, message: ready.reason ?? "微信未连接")
        }
        guard let card = payload.makeWeChatLinkCard(note: note) else {
            return PiliShareOutcome(successCount: 0, totalCount: recipientIDs.count, message: "无法生成有效的微信视频卡片")
        }
        let validRecipients = recipientIDs.filter { id in
            id != workspace.account
                && store.canMessageIdentity(id)
                && workspace.permitsOrdinaryMessage(to: id)
        }
        guard !validRecipients.isEmpty else {
            return PiliShareOutcome(successCount: 0, totalCount: 0, message: "所选联系人或群聊当前不可发送消息")
        }

        var sent = 0
        for recipient in validRecipients {
            if await store.sendLink(card, to: recipient, confirmedRecipient: recipient, using: workspace) {
                sent += 1
            }
        }
        groupStore.recordShare(
            videoTitle: payload.title,
            bvid: payload.bvid,
            targetLabel: targetLabel,
            successCount: sent,
            totalCount: validRecipients.count
        )
        let msg: String
        if sent == validRecipients.count {
            msg = validRecipients.count == 1
                ? "已发送视频卡片给「\(targetLabel)」"
                : "已一键发送给「\(targetLabel)」（\(sent)/\(validRecipients.count)）"
        } else if sent > 0 {
            msg = "部分发送成功（\(sent)/\(validRecipients.count)）"
        } else {
            msg = "发送失败，请检查微信连接或会话状态"
        }
        return PiliShareOutcome(successCount: sent, totalCount: validRecipients.count, message: msg)
    }
}

// MARK: - Quick Share Sheet

@MainActor
struct PiliQuickShareSheet: View {
    let payload: PiliSharePayload
    let store: DemoStore
    let workspace: NativeWorkspace?
    var onCompleted: ((PiliShareOutcome) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss
    @State private var groupStore = PiliQuickShareGroupStore.shared
    @State private var query = ""
    @State private var source: PiliShareRecipientSource = .recent
    @State private var note = ""
    @State private var isMultiSelect = false
    @State private var selectedIDs = Set<String>()
    @State private var sending = false
    @State private var outcomeMessage: String?
    @State private var outcomeIsError = false
    @State private var showGroupManager = false
    @State private var prefilledDraftGroup = false
    @State private var whisperSessions: [PiliWhisperSession] = []
    @State private var loadingWhispers = false

    private var ready: (ok: Bool, reason: String?) {
        PiliShareCoordinator.readiness(store: store, workspace: workspace)
    }

    var body: some View {
        NavigationStack {
            List {
                previewSection

                if !ready.ok, let reason = ready.reason {
                    Section {
                        Label(reason, systemImage: "exclamationmark.triangle.fill")
                            .font(.subheadline)
                            .foregroundStyle(.orange)
                    }
                }

                if let outcomeMessage {
                    Section {
                        Label(
                            outcomeMessage,
                            systemImage: outcomeIsError ? "xmark.circle.fill" : "checkmark.circle.fill"
                        )
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(outcomeIsError ? .red : .green)
                    }
                }

                quickGroupsSection
                recipientsSection
                biliWhisperSection
            }
            .navigationTitle("分享视频卡片")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(isMultiSelect ? "单发模式" : "多选") {
                        isMultiSelect.toggle()
                        if !isMultiSelect { selectedIDs.removeAll() }
                    }
                }
            }
            .safeAreaInset(edge: .bottom) {
                if isMultiSelect && !selectedIDs.isEmpty {
                    multiSelectBottomBar
                }
            }
            .sheet(isPresented: $showGroupManager) {
                PiliQuickShareGroupManagerSheet(
                    store: store,
                    workspace: workspace,
                    initialMembersForNewGroup: prefilledDraftGroup ? Array(selectedIDs) : []
                )
            }
            .onAppear {
                groupStore.switchAccount(workspace?.account)
            }
            .task {
                if await PiliPlusAPIClient.shared.isLoggedIn() {
                    loadingWhispers = true
                    whisperSessions = (try? await PiliPlusAPIClient.shared.fetchWhisperSessions()) ?? []
                    loadingWhispers = false
                }
            }
            .disabled(sending)
        }
    }

    private var previewSection: some View {
        Section("视频卡片预览") {
            HStack(spacing: 12) {
                PiliRemoteImage(url: payload.coverURL, cornerRadius: 8)
                    .frame(width: 96, height: 60)
                VStack(alignment: .leading, spacing: 4) {
                    Text(payload.title)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(2)
                    HStack(spacing: 6) {
                        Text(payload.author)
                            .lineLimit(1)
                        if !payload.isLive && payload.durationSeconds > 0 {
                            Text("· \(PiliFormat.duration(payload.durationSeconds))")
                        }
                    }
                    .font(.caption)
                    .foregroundStyle(.secondary)
                }
            }
            TextField("可选附言（随卡片描述一并发送）", text: $note)
                .font(.subheadline)
        }
    }

    private var quickGroupsSection: some View {
        Section {
            if groupStore.groups.isEmpty {
                Button {
                    prefilledDraftGroup = false
                    showGroupManager = true
                } label: {
                    Label("新建快速分享联系人组（可一键群发）", systemImage: "plus.circle.fill")
                        .font(.subheadline.weight(.medium))
                }
            } else {
                ForEach(groupStore.groups) { group in
                    let memberNames = PiliShareCoordinator.displayNames(for: group.memberIDs, store: store)
                    HStack(spacing: 12) {
                        Image(systemName: group.symbol)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.white)
                            .frame(width: 34, height: 34)
                            .background(Color(red: 0.984, green: 0.447, blue: 0.6), in: RoundedRectangle(cornerRadius: 9, style: .continuous))

                        VStack(alignment: .leading, spacing: 3) {
                            HStack(spacing: 6) {
                                Text(group.name)
                                    .font(.subheadline.weight(.semibold))
                                if group.isDefault {
                                    Text("默认")
                                        .font(.caption2.weight(.semibold))
                                        .foregroundStyle(.white)
                                        .padding(.horizontal, 6)
                                        .padding(.vertical, 1)
                                        .background(Color.green, in: Capsule())
                                }
                                Text("\(group.memberIDs.count)人/群")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Text(memberNames.joined(separator: "、"))
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                        Spacer()
                        Button {
                            Task {
                                await performShare(to: group.memberIDs, label: group.name)
                            }
                        } label: {
                            Text("一键分享")
                                .font(.caption.weight(.semibold))
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(ready.ok ? Color.green : Color.gray.opacity(0.4), in: Capsule())
                                .foregroundStyle(.white)
                        }
                        .buttonStyle(.plain)
                        .disabled(!ready.ok || sending)
                    }
                    .padding(.vertical, 2)
                }
            }
        } header: {
            HStack {
                Text("快速分享联系人组")
                Spacer()
                Button("管理分组") {
                    prefilledDraftGroup = false
                    showGroupManager = true
                }
                .font(.caption.weight(.medium))
            }
        }
    }

    private var recipientsSection: some View {
        let chats = PiliShareCoordinator.chats(
            for: source,
            query: query,
            store: store,
            workspace: workspace
        )
        return Section("联系人与群聊") {
            Picker("范围", selection: $source) {
                ForEach(PiliShareRecipientSource.allCases) { item in
                    Text(item.title).tag(item)
                }
            }
            .pickerStyle(.segmented)

            HStack {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(Color.secondary)
                TextField("搜索最近会话、好友或群聊", text: $query)
                    .textInputAutocapitalization(.never)
                if !query.isEmpty {
                    Button { query = "" } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(Color.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }

            if chats.isEmpty {
                if !ready.ok {
                    Text("连接微信后可选择最近会话、好友与群聊")
                        .font(.subheadline)
                        .foregroundStyle(Color.secondary)
                } else if source == .recent && query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("暂无最近会话，可切换到「全部」从通讯录选择")
                            .font(.subheadline)
                            .foregroundStyle(Color.secondary)
                        Button("查看全部联系人") {
                            source = .all
                        }
                        .font(.caption.weight(.semibold))
                    }
                    .padding(.vertical, 4)
                } else {
                    Text("未找到匹配的联系人或群聊")
                        .font(.subheadline)
                        .foregroundStyle(Color.secondary)
                }
            } else {
                ForEach(chats) { chat in
                    let title = store.currentTitle(chat)
                    let isSelected = selectedIDs.contains(chat.id)
                    HStack(spacing: 10) {
                        Image(systemName: PiliShareCoordinator.chatSymbol(for: chat))
                            .font(.title3)
                            .foregroundStyle(PiliShareCoordinator.chatTint(for: chat))
                        VStack(alignment: .leading, spacing: 2) {
                            Text(title)
                                .font(.subheadline)
                            Text(PiliShareCoordinator.chatSubtitle(for: chat, source: source, store: store))
                                .font(.caption2)
                                .foregroundStyle(Color.secondary)
                        }
                        Spacer()
                        if isMultiSelect {
                            Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                                .font(.title3)
                                .foregroundStyle(isSelected ? Color.green : Color.secondary)
                        } else {
                            Button("发送") {
                                Task { await performShare(to: [chat.id], label: title) }
                            }
                            .font(.caption.weight(.semibold))
                            .buttonStyle(.borderedProminent)
                            .tint(.green)
                            .controlSize(.small)
                            .disabled(!ready.ok || sending)
                        }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture {
                        guard isMultiSelect else { return }
                        if selectedIDs.contains(chat.id) {
                            selectedIDs.remove(chat.id)
                        } else {
                            selectedIDs.insert(chat.id)
                        }
                    }
                }
            }
        }
    }

    private var multiSelectBottomBar: some View {
        HStack(spacing: 12) {
            Button {
                prefilledDraftGroup = true
                showGroupManager = true
            } label: {
                Label("存为分组", systemImage: "folder.badge.plus")
                    .font(.subheadline.weight(.medium))
            }
            .buttonStyle(.bordered)

            Spacer()

            Button {
                let ids = Array(selectedIDs)
                let label = "已选 \(ids.count) 个会话"
                Task { await performShare(to: ids, label: label) }
            } label: {
                HStack {
                    if sending { ProgressView().tint(.white) }
                    Text("一键发送 (\(selectedIDs.count))")
                        .font(.subheadline.weight(.semibold))
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(ready.ok ? Color.green : Color.gray, in: Capsule())
                .foregroundStyle(.white)
            }
            .disabled(!ready.ok || sending)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 10)
        .background(.ultraThinMaterial)
    }

    private var biliWhisperSection: some View {
        Section("同时支持：转发到 B 站私信好友") {
            if loadingWhispers {
                ProgressView("读取 B 站最近私信...")
            } else if whisperSessions.isEmpty {
                Text("暂无最近 B 站私信联系人（登录后可使用）")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(whisperSessions.prefix(8)) { sess in
                    Button {
                        Task { await forwardToWhisper(sess) }
                    } label: {
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: sess.talkerAvatar, placeholderSymbol: "person.fill", cornerRadius: 15)
                                .frame(width: 30, height: 30)
                            Text(sess.talkerName).font(.subheadline).foregroundStyle(.primary)
                            Spacer()
                            Image(systemName: "paperplane")
                                .font(.caption)
                                .foregroundStyle(.pink)
                        }
                    }
                }
            }
        }
    }

    private func forwardToWhisper(_ sess: PiliWhisperSession) async {
        sending = true
        defer { sending = false }
        if payload.bvid.hasPrefix("BV") {
            let cardObj: [String: Any] = [
                "source": 5,
                "bvid": payload.bvid,
                "title": payload.title,
                "thumb": PiliFormat.httpsURL(payload.coverURL, stripResizeSuffix: true),
                "author": payload.author,
            ]
            if let data = try? JSONSerialization.data(withJSONObject: cardObj),
               let jsonStr = String(data: data, encoding: .utf8) {
                if (try? await PiliPlusAPIClient.shared.sendWhisperMessage(receiverID: sess.talkerID, msgType: 7, contentJSONString: jsonStr)) != nil {
                    outcomeMessage = "已发送视频卡片至 B 站私信「\(sess.talkerName)」"
                    outcomeIsError = false
                    return
                }
            }
        }
        let msgText = note.isEmpty ? "【分享】\(payload.title)\n\(payload.webURL)" : "\(note)\n\(payload.title)\n\(payload.webURL)"
        guard let data = try? JSONSerialization.data(withJSONObject: ["content": msgText]),
              let jsonStr = String(data: data, encoding: .utf8) else { return }
        do {
            try await PiliPlusAPIClient.shared.sendWhisperMessage(receiverID: sess.talkerID, msgType: 1, contentJSONString: jsonStr)
            outcomeMessage = "已转发至 B 站私信「\(sess.talkerName)」"
            outcomeIsError = false
        } catch {
            outcomeMessage = error.localizedDescription
            outcomeIsError = true
        }
    }

    private func performShare(to ids: [String], label: String) async {
        sending = true
        let outcome = await PiliShareCoordinator.share(
            payload,
            to: ids,
            targetLabel: label,
            note: note,
            store: store,
            workspace: workspace,
            groupStore: groupStore
        )
        sending = false
        outcomeIsError = outcome.successCount == 0
        outcomeMessage = outcome.message
        onCompleted?(outcome)
    }
}

// MARK: - Quick Share Group Manager & Editor

@MainActor
struct PiliQuickShareGroupManagerSheet: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    var initialMembersForNewGroup: [String] = []

    @Environment(\.dismiss) private var dismiss
    @State private var groupStore = PiliQuickShareGroupStore.shared
    @State private var editingGroup: PiliQuickShareGroup?
    @State private var showCreateEditor = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    if groupStore.groups.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            Text("还没有配置快速分享联系人组")
                                .font(.subheadline.weight(.medium))
                            Text("创建一个联系人组（可混选微信好友与群聊），后续浏览 B 站视频时可直接在视频卡片或详情页一键分享。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        .padding(.vertical, 4)
                    } else {
                        ForEach(groupStore.groups) { group in
                            let names = PiliShareCoordinator.displayNames(for: group.memberIDs, store: store)
                            HStack(spacing: 12) {
                                Image(systemName: group.symbol)
                                    .font(.headline)
                                    .foregroundStyle(.white)
                                    .frame(width: 38, height: 38)
                                    .background(Color(red: 0.984, green: 0.447, blue: 0.6), in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                                VStack(alignment: .leading, spacing: 3) {
                                    HStack(spacing: 6) {
                                        Text(group.name)
                                            .font(.subheadline.weight(.semibold))
                                        if group.isDefault {
                                            Text("默认一键分组")
                                                .font(.caption2.weight(.semibold))
                                                .foregroundStyle(.white)
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 1)
                                                .background(Color.green, in: Capsule())
                                        }
                                    }
                                    Text("\(group.memberIDs.count) 位成员：\(names.joined(separator: "、"))")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(2)
                                }
                                Spacer()
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { editingGroup = group }
                            .swipeActions(edge: .leading) {
                                if !group.isDefault {
                                    Button("设为默认") {
                                        groupStore.setDefault(id: group.id)
                                    }
                                    .tint(.green)
                                }
                            }
                            .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                                Button("删除", role: .destructive) {
                                    groupStore.deleteGroup(id: group.id)
                                }
                            }
                        }
                    }
                } header: {
                    Text("已配置分组（左滑删除，右滑设为默认）")
                }

                if !groupStore.recentRecords.isEmpty {
                    Section("最近分享记录") {
                        ForEach(groupStore.recentRecords.prefix(10)) { rec in
                            VStack(alignment: .leading, spacing: 3) {
                                Text(rec.videoTitle)
                                    .font(.subheadline)
                                    .lineLimit(1)
                                HStack {
                                    Text("\(rec.targetLabel) · 成功 \(rec.successCount)/\(rec.totalCount)")
                                    Spacer()
                                    Text(PiliFormat.relativeDate(rec.sentAt.timeIntervalSince1970))
                                }
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("快速分享联系人组")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") { dismiss() }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        showCreateEditor = true
                    } label: {
                        Label("新建分组", systemImage: "plus")
                    }
                }
            }
            .sheet(isPresented: $showCreateEditor) {
                PiliQuickShareGroupEditorView(
                    store: store,
                    workspace: workspace,
                    existingGroup: nil,
                    initialMemberIDs: initialMembersForNewGroup
                )
            }
            .sheet(item: $editingGroup) { group in
                PiliQuickShareGroupEditorView(
                    store: store,
                    workspace: workspace,
                    existingGroup: group,
                    initialMemberIDs: group.memberIDs
                )
            }
            .onAppear {
                groupStore.switchAccount(workspace?.account)
                if !initialMembersForNewGroup.isEmpty {
                    showCreateEditor = true
                }
            }
        }
    }
}

@MainActor
struct PiliQuickShareGroupEditorView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    let existingGroup: PiliQuickShareGroup?
    let initialMemberIDs: [String]

    @Environment(\.dismiss) private var dismiss
    @State private var groupStore = PiliQuickShareGroupStore.shared
    @State private var name: String = ""
    @State private var symbol: String = "paperplane.fill"
    @State private var isDefault: Bool = true
    @State private var selectedIDs: [String] = []
    @State private var query = ""
    @State private var source: PiliShareRecipientSource = .recent

    private var canSave: Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !selectedIDs.isEmpty
    }

    var body: some View {
        NavigationStack {
            List {
                Section("分组信息") {
                    TextField("分组名称（例如：看番搭子 / 工作群）", text: $name)
                    Toggle("设为默认一键分享分组", isOn: $isDefault)

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 12) {
                            ForEach(PiliQuickShareGroup.symbolChoices, id: \.self) { icon in
                                Button {
                                    symbol = icon
                                } label: {
                                    Image(systemName: icon)
                                        .font(.headline)
                                        .foregroundStyle(symbol == icon ? .white : .primary)
                                        .frame(width: 36, height: 36)
                                        .background(
                                            symbol == icon
                                                ? Color(red: 0.984, green: 0.447, blue: 0.6)
                                                : Color(uiColor: .secondarySystemFill),
                                            in: RoundedRectangle(cornerRadius: 9, style: .continuous)
                                        )
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }

                if !selectedIDs.isEmpty {
                    Section("已选成员（\(selectedIDs.count)）") {
                        let names = PiliShareCoordinator.displayNames(for: selectedIDs, store: store)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(Array(zip(selectedIDs, names)), id: \.0) { id, display in
                                    Button {
                                        selectedIDs.removeAll { $0 == id }
                                    } label: {
                                        HStack(spacing: 4) {
                                            Text(display)
                                                .font(.caption.weight(.medium))
                                            Image(systemName: "xmark.circle.fill")
                                                .font(.caption2)
                                        }
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 5)
                                        .background(Color.green.opacity(0.16), in: Capsule())
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                }

                Section("选择成员（支持最近会话与通讯录）") {
                    Picker("来源", selection: $source) {
                        ForEach(PiliShareRecipientSource.allCases) { item in
                            Text(item.title).tag(item)
                        }
                    }
                    .pickerStyle(.segmented)

                    HStack {
                        Image(systemName: "magnifyingglass")
                            .foregroundStyle(Color.secondary)
                        TextField("搜索最近会话、好友或群聊名称", text: $query)
                            .textInputAutocapitalization(.never)
                        if !query.isEmpty {
                            Button { query = "" } label: {
                                Image(systemName: "xmark.circle.fill")
                                    .foregroundStyle(Color.secondary)
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    let chats = PiliShareCoordinator.chats(
                        for: source,
                        query: query,
                        store: store,
                        workspace: workspace
                    )
                    if chats.isEmpty {
                        if source == .recent && query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            VStack(alignment: .leading, spacing: 8) {
                                Text("暂无最近会话，可切换到「全部」从通讯录选择")
                                    .font(.subheadline)
                                    .foregroundStyle(Color.secondary)
                                Button("查看全部联系人") {
                                    source = .all
                                }
                                .font(.caption.weight(.semibold))
                            }
                            .padding(.vertical, 4)
                        } else {
                            Text("暂无可选联系人或群聊（请先确认已连接微信）")
                                .font(.subheadline)
                                .foregroundStyle(Color.secondary)
                        }
                    } else {
                        ForEach(chats) { chat in
                            let selected = selectedIDs.contains(chat.id)
                            HStack(spacing: 10) {
                                Image(systemName: PiliShareCoordinator.chatSymbol(for: chat))
                                    .foregroundStyle(PiliShareCoordinator.chatTint(for: chat))
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(store.currentTitle(chat))
                                        .font(.subheadline)
                                    Text(PiliShareCoordinator.chatSubtitle(for: chat, source: source, store: store))
                                        .font(.caption2)
                                        .foregroundStyle(Color.secondary)
                                }
                                Spacer()
                                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                                    .font(.title3)
                                    .foregroundStyle(selected ? Color.green : Color.secondary)
                            }
                            .contentShape(Rectangle())
                            .onTapGesture {
                                if let idx = selectedIDs.firstIndex(of: chat.id) {
                                    selectedIDs.remove(at: idx)
                                } else {
                                    selectedIDs.append(chat.id)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(existingGroup == nil ? "新建快速分享分组" : "编辑分组")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        if var updated = existingGroup {
                            updated.name = name
                            updated.symbol = symbol
                            updated.isDefault = isDefault
                            updated.memberIDs = selectedIDs
                            groupStore.updateGroup(updated)
                        } else {
                            groupStore.addGroup(
                                name: name,
                                symbol: symbol,
                                memberIDs: selectedIDs,
                                isDefault: isDefault
                            )
                        }
                        dismiss()
                    }
                    .disabled(!canSave)
                }
            }
            .onAppear {
                if let existingGroup {
                    name = existingGroup.name
                    symbol = existingGroup.symbol
                    isDefault = existingGroup.isDefault
                    selectedIDs = existingGroup.memberIDs
                } else {
                    selectedIDs = initialMemberIDs
                    isDefault = groupStore.groups.isEmpty
                }
            }
        }
    }
}
