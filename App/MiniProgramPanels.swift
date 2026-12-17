import ChatCore
import SwiftUI
import UIKit

/// Full-screen Mini Program runner sheet wired to `NativeWorkspace` (with built-in offline demo fallback).
@MainActor
struct MiniProgramLaunchSheet: View {
    let launch: MiniProgramLaunchInfo
    var workspace: NativeWorkspace? = nil
    var onFallbackWebURL: ((URL) -> Void)? = nil

    @Environment(\.dismiss) private var dismiss

    private var enrichedLaunch: MiniProgramLaunchInfo {
        var copy = launch
        if (copy.accountUsername ?? "").isEmpty, let acc = workspace?.account {
            copy.accountUsername = acc
        }
        if (copy.accountDisplayName ?? "").isEmpty, let name = workspace?.accountDisplayName {
            copy.accountDisplayName = name
        }
        return copy
    }

    var body: some View {
        let remoteAssetLoader = workspace?.makeMiniProgramAssetLoader()
        let enrichedLaunch = self.enrichedLaunch
        MiniProgramRunnerView(
            launch: enrichedLaunch,
            launcher: { info in
                if info.isBuiltInDemo || MiniProgramBuiltInCatalog.app(for: info) != nil {
                    return MiniProgramBuiltInCatalog.makeSessionHandle(for: info)
                }
                guard let workspace else {
                    throw NSError(
                        domain: "MiniProgram",
                        code: -10,
                        userInfo: [NSLocalizedDescriptionKey: "当前未连接微信，无法从微信 CDN 下载远程小程序；可点击下方备用网页或运行内置小程序。"]
                    )
                }
                return try await workspace.launchMiniProgram(info)
            },
            launchWithProgress: { info, onProgress in
                if info.isBuiltInDemo || MiniProgramBuiltInCatalog.app(for: info) != nil {
                    return MiniProgramBuiltInCatalog.makeSessionHandle(for: info)
                }
                guard let workspace else {
                    throw MiniProgramLaunchError(
                        message: "当前未连接微信，无法从微信 CDN 下载远程小程序；可点击下方备用网页或运行内置小程序。",
                        logs: ["[swift] workspace is nil (not connected)"]
                    )
                }
                return try await workspace.launchMiniProgram(info, onProgress: onProgress)
            },
            assetLoader: { sessionId, path in
                if MiniProgramBuiltInCatalog.isBuiltInSessionId(sessionId) {
                    return MiniProgramBuiltInCatalog.asset(forSessionId: sessionId, path: path, launch: enrichedLaunch)
                }
                guard let remoteAssetLoader else { throw MiniProgramAssetError.sessionEnded }
                return try await remoteAssetLoader(sessionId, path)
            },
            bridgeHandler: { sessionId, method, paramsJSON in
                if MiniProgramBuiltInCatalog.isBuiltInSessionId(sessionId) {
                    // Built-in packages only post UI/chrome events. Never return login,
                    // phone or payment credentials, even as mock success.
                    return MiniProgramBridgeResult(ok: false,
                        resultJSON: #"{"errMsg":"offlineDemo:fail unsupported"}"#,
                        error: "离线内置小程序不支持微信账号操作")
                }
                guard let workspace else {
                    return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"offline"}"#, error: "offline")
                }
                return await workspace.invokeMiniProgramBridge(sessionId: sessionId, method: method, paramsJSON: paramsJSON)
            },
            onFallbackWebURL: onFallbackWebURL,
            onShareCard: { request, finish in
                guard let workspace, let store = workspace.inbox,
                      let lease = workspace.foregroundInboxScope(store: store),
                      request.account == workspace.account else {
                    return AnyView(Text("微信会话已变更").onAppear { finish(.unavailable) })
                }
                return AnyView(MiniProgramSharePanel(workspace: workspace, store: store, lease: lease,
                                                     request: request, finish: finish).id(request.id))
            },
            onChooseAttachments: { request,finish in
                guard let workspace,let store = workspace.inbox,request.account == workspace.account,
                      let lease = workspace.foregroundInboxScope(store:store),workspace.canAccessPairingData else {
                    return AnyView(Text("微信会话已变更").onAppear { finish(.cancelled) })
                }
                return AnyView(MiniProgramAttachmentPanel(workspace:workspace,store:store,lease:lease,
                                                          request:request,finish:finish).id(request.id))
            },
            onCloudSessionIsCurrent: { [weak workspace, weak owner = workspace?.link,
                                        lease = workspace?.lease, generation = workspace?.receptionGeneration,
                                        revision = workspace?.miniProgramBindings.foregroundRevision] account in
                guard let workspace, let owner, let lease, let generation, generation != 0,
                      workspace.miniProgramBindings.foregroundRevision == revision,
                      workspace.account == account, workspace.canAccessPairingData else { return false }
                return workspace.receiving(owner, lease, generation)
            },
            foregroundStatus: { [weak workspace] id in
                workspace?.miniProgramForegroundStatus(id) ?? .ended
            },
            retryForeground: { [weak workspace] id in workspace?.retryMiniProgramReturn(id) },
            onOpenWebURL: { [weak workspace] url in
                // Present from the topmost controller: a child mini program may already be covering
                // this view, and a SwiftUI sheet on the covered parent would silently never show.
                TopSheetPresenter.present(WeChatWebViewerSheet(initialURL: url, workspace: workspace))
            },
            onOpenOfficialAccount: { [weak workspace] username in
                TopSheetPresenter.present(HostOfficialAccountSheet(username: username, workspace: workspace))
            },
            onDismiss: { dismiss() }
        )
    }
}

@MainActor
private struct HostOfficialAccountSheet: View {
    let username: String
    let workspace: NativeWorkspace?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            OfficialAccountProfileView(
                bizUsername: username,
                displayTitle: workspace?.inbox?.snapshot.directory?.contacts[username]?.displayName ?? username,
                workspace: workspace,
                store: workspace?.inbox
            )
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
        }
    }
}

@MainActor
enum TopSheetPresenter {
    static func present<V: View>(_ view: V) {
        guard let scene = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .first(where: { $0.activationState == .foregroundActive })
                ?? UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
              let root = scene.windows.first(where: \.isKeyWindow)?.rootViewController
                ?? scene.windows.first?.rootViewController else { return }
        var top = root
        while let next = top.presentedViewController, !next.isBeingDismissed { top = next }
        let host = UIHostingController(rootView: view)
        host.modalPresentationStyle = .pageSheet
        top.present(host, animated: true)
    }
}

/// Native UI owns selection. It never accepts a thread, a message key, a URL
/// or a search term from a Mini Program. No automatic media download.
@MainActor
private struct MiniProgramAttachmentPanel: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    let lease: UUID
    let request: MiniProgramAttachmentRequest
    let finish: @MainActor (MiniProgramAttachmentOutcome) -> Void
    @State private var showingChats = false
    @State private var conversation: Chat?
    @State private var query = ""
    @State private var selected = Set<UUID>()
    @State private var completed = false
    @State private var copying = false
    @State private var error: String?

    private struct Choice: Identifiable, Sendable {
        let staging: AttachmentStaging
        let location: URL
        let name: String
        let count: UInt64
        let timestamp: TimeInterval
        var id: UUID { staging.id }
        func frozen(limit: Int) throws -> MiniProgramPickedAttachment {
            let bytes = try staging.readBoundedCopy(at: location, confirmedBytes: count, maximum: limit)
            return MiniProgramPickedAttachment(id: id, name: name, data: bytes)
        }
    }
    private var current: Bool {
        !completed && workspace.account == request.account && workspace.canAccessPairingData
            && workspace.inbox === store && workspace.foregroundInboxScope(store: store) == lease
    }

    private func choices(_ chat: Chat) -> [Choice] {
        guard current, store.canReadLocalThread(chat.id), workspace.permitsOrdinaryMessage(to: chat.id),
            store.localArchiveThreads().contains(where: { $0.id == chat.id })
        else { return [] }
        var choices = [Choice]()
        var used = Set<UUID>()
        for entry in workspace.automaticMediaCache.entries.reversed() where entry.item.key.threadID == chat.id {
            let key = entry.item.key
            guard let row = store.localReadMessage(key, thread: chat.id), !row.body.contains("XME1:"),
                !store.isRecalled(key), entry.copy.matches(entry.item.offer)
            else { continue }
            let item: Choice
            switch (entry.item.offer, entry.copy) {
            case (.file(let file), .file(let copy)):
                guard file.isValid, row.attachedFile == file, PrivateMessageCodec.id(for: file.name) == nil else {
                    continue
                }
                item = .init(
                    staging: copy, location: copy.url, name: file.name, count: copy.expectedBytes,
                    timestamp: row.timestamp)
            case (.original(let picture, _), .original(let copy)):
                guard row.attachedImage == picture, copy.format != .wxgf else { continue }
                item = .init(
                    staging: copy.staging, location: copy.url, name: "图片." + copy.format.rawValue,
                    count: copy.byteCount, timestamp: row.timestamp)
            case (.movie(let video, _), .movie(let copy)):
                guard row.attachedVideo == video else { continue }
                item = .init(
                    staging: copy.staging, location: copy.url, name: copy.url.lastPathComponent,
                    count: copy.byteCount, timestamp: row.timestamp)
            default: continue
            }
            if (1...UInt64(request.limit)).contains(item.count), item.timestamp.isFinite,
                request.accepts(item.name), used.insert(item.id).inserted
            {
                choices.append(item)
            }
        }
        return choices
    }

    private func end(_ result: MiniProgramAttachmentOutcome) {
        guard !completed else { return }
        completed = true
        finish(result)
    }

    private func confirm(_ chat: Chat) {
        guard current, !copying, !selected.isEmpty, selected.count <= request.count else { return }
        let authorized = choices(chat).filter { selected.contains($0.id) }
        guard authorized.count == selected.count, authorized.reduce(0, { $0 + $1.count }) <= UInt64(request.limit)
        else {
            error = "附件已失效或总大小超过 100 MB，请重新选择。"
            selected.removeAll()
            return
        }
        copying = true
        let maximum = request.limit
        Task { @MainActor in
            let result = await Task.detached(priority: .userInitiated) { () -> [MiniProgramPickedAttachment]? in
                try? authorized.map { try $0.frozen(limit: maximum) }
            }.value
            guard current, !Task.isCancelled, conversation?.id == chat.id else { end(.cancelled); return }
            let verified = choices(chat).filter { selected.contains($0.id) }
            guard let result, Set(verified.map(\.id)) == selected else {
                copying = false
                selected.removeAll()
                error = "无法确认附件，可能已被撤回或清理。"
                return
            }
            end(.selected(result))
        }
    }

    @ViewBuilder private func files(_ chat: Chat) -> some View {
        let available = choices(chat)
        Section(chat.title) {
            Button("重新选择会话") {
                conversation = nil; selected.removeAll(); error = nil
            }
            if available.isEmpty { Text("没有符合条件的本地附件").foregroundStyle(.secondary) }
            ForEach(available) { item in
                Button {
                    if !selected.insert(item.id).inserted { selected.remove(item.id) }
                } label: {
                    HStack {
                        Image(systemName: selected.contains(item.id) ? "checkmark.circle.fill" : "circle")
                        VStack(alignment: .leading, spacing: 3) {
                            Text(verbatim: item.name).lineLimit(2)
                            Text(
                                "\(Date(timeIntervalSince1970:item.timestamp).formatted(date:.abbreviated,time:.shortened)) · \(ByteCountFormatter.string(fromByteCount:Int64(item.count),countStyle:.file))"
                            )
                            .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }.disabled(!selected.contains(item.id) && selected.count >= request.count)
            }
        }
        Section {
            if let error { Text(error).foregroundStyle(.red) }
            Button("确认提供选中的 \(selected.count) 个附件") { confirm(chat) }
                .disabled(selected.isEmpty || !current || copying)
        }
    }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("「\(request.title)」只能收到你确认的附件名称和内容，最多 \(request.count) 个。不会提供会话列表或聊天记录。")
                    if !showingChats {
                        Button("从聊天中选择") { showingChats = true }
                    }
                    Button("从系统「文件」中选择") { end(.systemFiles) }
                } footer: {
                    Text("仅列出已下载的普通文件、图片原图和视频。不会自动下载。")
                }
                if showingChats, current {
                    if let chat = conversation {
                        files(chat)
                    } else {
                        Section("选择会话") {
                            TextField("搜索会话", text: $query)
                            ForEach(
                                store.pickableConversations(query, scope: .all, excluding: []).filter {
                                    $0.id != request.account && workspace.permitsOrdinaryMessage(to: $0.id)
                                }
                            ) { chat in
                                Button {
                                    conversation = chat
                                } label: {
                                    Label(chat.title, systemImage: chat.group ? "person.2" : "person")
                                }
                            }
                        }
                    }
                }
            }
            .disabled(copying || !current)
            .navigationTitle("选择聊天附件")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { end(.cancelled) } } }
        }
        .onChange(of: current) { _, isValid in if !isValid { end(.cancelled) } }
        .onDisappear { end(.cancelled) }
    }
}

/// A JS callback cannot supply a recipient, an account, a raw app message or a publish audience.
@MainActor
private struct MiniProgramSharePanel: View {
    let workspace: NativeWorkspace
    let store: DemoStore
    @State var lease: UUID
    let request: MiniProgramRuntimeState.MiniProgramShareRequest
    let finish: @MainActor (MiniProgramShareOutcome) -> Void
    @State private var query = ""
    @State private var recipient: Chat?
    @State private var submitting = false
    @State private var completed = false
    @State private var draft = MomentDraft(visibility: .onlyMe)
    @State private var pending: [MomentsPending]?
    private let ledger = MomentsSubmissionLedger.device

    private var current: Bool {
        workspace.account == request.account && workspace.foregroundInboxScope(store: store) == lease
            && workspace.canAccessPairingData
    }

    private func complete(_ result: MiniProgramShareOutcome) {
        guard !completed else { return }
        completed = true
        finish(result)
    }

    private func eligible(_ chat: Chat) -> Bool {
        chat.id != request.account && store.canMessageIdentity(chat.id) && workspace.permitsOrdinaryMessage(to: chat.id)
    }

    private func refreshLedger() {
        pending = try? ledger.read().filter { $0.account == request.account && $0.kind == "publish" }
    }

    private func merge(_ feed: MomentsSnapshot?, post: MomentPost?) {
        let target = workspace.momentsFeed
        guard current, target.account == request.account else { return }
        if let feed, feed.account == request.account, feed.valid {
            target.snapshot = target.retainingHistory(feed)
        }
        if let post, post.valid, post.publisher == request.account {
            let one = MomentsSnapshot(account: request.account, posts: [post],
                                      canLoadMore: target.snapshot?.canLoadMore ?? false,
                                      limited: target.snapshot?.limited ?? false)
            target.snapshot = target.retainingHistory(one)
        }
    }

    var body: some View {
        Group {
            if request.isTimeline {
                MomentComposer(
                    workspace: workspace, draft: $draft, ledger: ledger, ledgerAvailable: pending != nil,
                    hasPendingPublish: pending?.isEmpty != true,
                    onPublished: { feed, post in
                        merge(feed, post: post)
                        return false // The local feed is refreshed, not a durable archive receipt.
                    },
                    onPendingChanged: refreshLedger,
                    onReconcilePending: {
                        guard current, let record = pending?.first, record.id == activePublication else { return }
                        let result = await workspace.reconcilePendingMoment(record, ledger: ledger)
                        if case .resolved(_, let post, _, let feed) = result { merge(feed, post: post) }
                        refreshLedger()
                    },
                    onNotice: { _ in },
                    miniProgramLease: lease, finishMiniProgram: complete,
                    onMiniProgramSubmission: { activePublication = $0 }
                )
                .onAppear {
                    if draft.shareCard == nil { draft.shareCard = .miniProgram(request) }
                    refreshLedger()
                }
            } else {
                NavigationStack {
                    List {
                        Section("小程序 · \(request.name)") {
                            Text(verbatim: request.title).font(.headline)
                            if !request.desc.isEmpty { Text(verbatim: request.desc) }
                            Text(verbatim: request.username).font(.caption.monospaced())
                            Text(verbatim: request.path).font(.caption.monospaced())
                        }
                        if let recipient {
                            Section("确认接收方") {
                                Text(verbatim: recipient.title)
                                Text(verbatim: recipient.id).font(.caption.monospaced())
                                Button("重新选择") { self.recipient = nil }
                                Button(recipient.group ? "确认发送给该群聊" : "确认发送给该朋友") {
                                    guard current, !submitting, !completed, eligible(recipient) else { return }
                                    submitting = true
                                    Task { @MainActor in
                                        complete(await submit(recipient))
                                    }
                                }
                                .disabled(!current || !eligible(recipient))
                                if submitting { ProgressView("正在提交，请勿重复发送") }
                            }
                        } else if current {
                            Section("选择一个朋友或群聊") {
                                TextField("搜索", text: $query)
                                let chats = store.pickableConversations(query, scope: .all, excluding: []).filter(eligible)
                                if chats.isEmpty { Text("没有可选的会话").foregroundStyle(.secondary) }
                                ForEach(chats) { chat in
                                    Button {
                                        recipient = chat
                                    } label: {
                                        Label(chat.title, systemImage: chat.group ? "person.2" : "person")
                                    }
                                }
                            }
                        } else {
                            Text("微信会话不可用")
                        }
                    }
                    .navigationTitle("转发小程序")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("取消") { complete(.cancelled) }
                        }
                    }
                    .disabled(submitting || completed)
                }
            }
        }
        .onChange(of: workspace.lease) { _, newLease in
            if newLease != lease { complete(submitting || activePublication != nil ? .uncertain : .unavailable) }
        }
    }

    @State private var activePublication: UUID?

    private func submit(_ chat: Chat) async -> MiniProgramShareOutcome {
        guard current, !Task.isCancelled, !completed, !request.isTimeline,
              let owner = workspace.link, !workspace.syncing, workspace.receptionGeneration != 0,
              self.recipient?.id == chat.id, eligible(chat),
              store.pickableConversations(query, scope: .all, excluding: []).contains(where: {
                  $0.id == chat.id && $0.title == chat.title && $0.group == chat.group
              }) else { return .unavailable }
        let operation = request.id.uuidString.lowercased()
        let generation = workspace.receptionGeneration
        let card: [String: Any] = [
            "session_id": request.sessionId, "app_id": request.appId, "username": request.username,
            "version": request.version, "title": request.title, "description": request.desc,
            "path": request.path, "thumb_url": request.imageUrl
        ]
        workspace.activeScopedSends += 1
        defer { workspace.activeScopedSends -= 1 }
        do {
            let receipt = try await owner.call([
                "action": "send_mini_program_card", "generation": generation, "operation": operation,
                "client_id": TextDelivery.protocolID(for: operation),
                "created_at": UInt32(clamping: Int(Date().timeIntervalSince1970)),
                "account": request.account, "recipient": chat.id, "confirmed_recipient": chat.id, "card": card
            ])
            guard current, workspace.receiving(owner, lease, generation),
                  workspace.acceptsRead(receipt, owner: owner, request: lease) else { return .uncertain }
            switch receipt.kind {
            case "accepted" where TextDelivery.validServerID(receipt.serverID): return .accepted
            case "not_submitted": return .unavailable
            case "rejected": return .rejected
            default: return .uncertain
            }
        } catch { return .uncertain }
    }
}

/// Directory & manual launcher for WeChat Mini Programs (recent, starred, manual AppID/gh_id, and built-in demo).
@MainActor
struct MiniProgramDirectoryPanel: View {
    var workspace: NativeWorkspace?

    @State private var starred: [MiniProgramUsageItem] = []
    @State private var recent: [MiniProgramUsageItem] = []
    @State private var loading = false
    @State private var showAllRecent = false
    @State private var resumeHint: MiniProgramResumeHint?
    @State private var showAllStarred = false
    @State private var editingRecent = false
    @State private var actionNotice: String?
    @State private var showManualLauncher = false
    @State private var searchText = ""
    @State private var searchResults: [MiniProgramSearchItem] = []
    @State private var searchLoading = false
    @State private var searchLoadingMore = false
    @State private var searchError: String?
    @State private var searchId = ""
    @State private var searchSessionId = UUID().uuidString
    @State private var searchNextOffset: UInt32 = 0
    @State private var searchHasMore = false
    @State private var searchDebounceTask: Task<Void, Never>?
    @State private var searchHistory: [String] = UserDefaults.standard.stringArray(forKey: "litetalk.miniprogram.searchHistory") ?? []
    @State private var appIdInput = ""
    @State private var usernameInput = ""
    @State private var pagePathInput = ""
    @State private var activeLaunch: MiniProgramLaunchInfo?

    private let gridColumns = Array(repeating: GridItem(.flexible(), spacing: 12), count: 4)

    private var adaptiveGroupBg: Color {
        #if canImport(UIKit)
        Color(uiColor: .systemGroupedBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .windowBackgroundColor)
        #else
        Color.gray.opacity(0.08)
        #endif
    }

    private var adaptiveCardBg: Color {
        #if canImport(UIKit)
        Color(uiColor: .secondarySystemGroupedBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .controlBackgroundColor)
        #else
        Color.white
        #endif
    }

    private func filteredBuiltIns() -> [MiniProgramBuiltInApp] {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return MiniProgramBuiltInCatalog.allApps }
        return MiniProgramBuiltInCatalog.allApps.filter {
            $0.title.lowercased().contains(q)
                || $0.subtitle.lowercased().contains(q)
                || $0.appId.lowercased().contains(q)
                || $0.username.lowercased().contains(q)
                || ($0.fallbackWebURL?.lowercased().contains(q) ?? false)
        }
    }

    private func builtInAppsCard(title: String, apps: [MiniProgramBuiltInApp]) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.secondary)
            ForEach(Array(apps.enumerated()), id: \.element.id) { index, app in
                if index > 0 {
                    Divider()
                }
                Button {
                    activeLaunch = MiniProgramBuiltInCatalog.makeLaunchInfo(
                        for: app,
                        accountUsername: workspace?.account,
                        accountDisplayName: workspace?.accountDisplayName
                    )
                } label: {
                    HStack(spacing: 12) {
                        MiniProgramAppIconView(iconUrl: nil, fallbackName: app.iconFallback, size: 40)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(app.title)
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.primary)
                                .lineLimit(1)
                            Text(app.subtitle)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                        Spacer()
                        Image(systemName: "play.circle.fill")
                            .font(.title3)
                            .foregroundStyle(.tint)
                    }
                    .contentShape(Rectangle())
                    .padding(.vertical, 4)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(14)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func filteredItems(_ items: [MiniProgramUsageItem]) -> [MiniProgramUsageItem] {
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return items }
        return items.filter {
            $0.displayName.lowercased().contains(q)
                || $0.appId.lowercased().contains(q)
                || $0.username.lowercased().contains(q)
        }
    }

    var body: some View {
        let filteredRecent = filteredItems(recent)
        let filteredStarred = filteredItems(starred)
        ScrollView {
            VStack(spacing: 14) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField("搜索小程序名称或 AppID", text: $searchText)
                        .textFieldStyle(.plain)
                        #if os(iOS)
                        .submitLabel(.search)
                        #endif
                        .onSubmit {
                            searchDebounceTask?.cancel()
                            Task { await triggerOnlineSearch(reset: true) }
                        }
                    if !searchText.isEmpty {
                        Button {
                            searchText = ""
                            clearSearchState()
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                let trimmedQuery = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmedQuery.isEmpty && !searchHistory.isEmpty {
                    searchHistoryCard
                }

                if !trimmedQuery.isEmpty {
                    let matchedBuiltIns = filteredBuiltIns()
                    if !matchedBuiltIns.isEmpty {
                        builtInAppsCard(title: "内置小程序（匹配）", apps: matchedBuiltIns)
                    }

                    onlineSearchResultsCard

                    let localMatches: [MiniProgramUsageItem] = {
                        var seen = Set<String>()
                        var merged: [MiniProgramUsageItem] = []
                        for item in filteredRecent + filteredStarred {
                            if seen.insert(item.id).inserted {
                                merged.append(item)
                            }
                        }
                        return merged
                    }()
                    if !localMatches.isEmpty {
                        usageGridCard(
                            title: "本地已使用（匹配）",
                            items: localMatches,
                            totalCount: localMatches.count,
                            expanded: $showAllRecent,
                            emptyLoading: false
                        )
                    }
                } else {
                    resumeCard
                    if !filteredRecent.isEmpty || loading {
                        usageGridCard(
                            title: "最近使用",
                            items: showAllRecent ? filteredRecent : Array(filteredRecent.prefix(8)),
                            totalCount: filteredRecent.count,
                            expanded: $showAllRecent,
                            emptyLoading: loading && recent.isEmpty,
                            isRecent: true
                        )
                    }

                    if !filteredStarred.isEmpty {
                        usageGridCard(
                            title: "我的常用",
                            items: showAllStarred ? filteredStarred : Array(filteredStarred.prefix(8)),
                            totalCount: filteredStarred.count,
                            expanded: $showAllStarred,
                            emptyLoading: false
                        )
                    }
                }

                VStack(alignment: .leading, spacing: 10) {
                    Button {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            showManualLauncher.toggle()
                        }
                    } label: {
                        HStack {
                            Text("手动打开指定小程序")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.secondary)
                            Spacer()
                            Image(systemName: showManualLauncher ? "chevron.up" : "chevron.right")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.tertiary)
                        }
                    }
                    .buttonStyle(.plain)

                    if showManualLauncher {
                        Divider()
                        TextField("AppID（如 wx...，可选）", text: $appIdInput)
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            #endif
                            .autocorrectionDisabled()
                            .textFieldStyle(.roundedBorder)
                        TextField("原始 ID（如 gh_xxx@app，可选）", text: $usernameInput)
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            #endif
                            .autocorrectionDisabled()
                            .textFieldStyle(.roundedBorder)
                        TextField("页面路径（可选，如 pages/index/index?id=1）", text: $pagePathInput)
                            #if os(iOS)
                            .textInputAutocapitalization(.never)
                            #endif
                            .autocorrectionDisabled()
                            .textFieldStyle(.roundedBorder)
                        Button {
                            let appId = appIdInput.trimmingCharacters(in: .whitespacesAndNewlines)
                            let user = usernameInput.trimmingCharacters(in: .whitespacesAndNewlines)
                            let page = pagePathInput.trimmingCharacters(in: .whitespacesAndNewlines)
                            activeLaunch = MiniProgramLaunchInfo(
                                appId: appId,
                                username: user.isEmpty ? nil : user,
                                pagePath: page.isEmpty ? nil : page,
                                scene: MiniProgramScene.discoveryRecent.rawValue,
                                accountUsername: workspace?.account,
                                accountDisplayName: workspace?.accountDisplayName
                            )
                        } label: {
                            Text("携带当前账号信息启动")
                                .font(.subheadline.weight(.semibold))
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 10)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(appIdInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
                                  usernameInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
                .padding(16)
                .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))

                builtInAppsCard(title: "内置小程序（离线可用）", apps: MiniProgramBuiltInCatalog.allApps)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
        }
        .background(adaptiveGroupBg)
        .navigationTitle("小程序")
        .toolbar {
            if workspace?.phase == .connected {
                #if os(iOS)
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        Task { await refreshUsage() }
                    } label: {
                        if loading { ProgressView() } else { Image(systemName: "arrow.clockwise") }
                    }
                }
                #else
                ToolbarItem(placement: .automatic) {
                    Button {
                        Task { await refreshUsage() }
                    } label: {
                        if loading { ProgressView() } else { Image(systemName: "arrow.clockwise") }
                    }
                }
                #endif
            }
        }
        .task {
            refreshResumeHint()
            if let cached = workspace?.cachedMiniProgramUsageList() {
                starred = cached.starred
                recent = cached.recent
            }
            await refreshUsage()
        }
        .onChange(of: searchText) { _, newValue in
            searchDebounceTask?.cancel()
            let trimmed = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else {
                clearSearchState()
                return
            }
            guard workspace?.phase == .connected else { return }
            searchLoading = true
            searchError = nil
            searchDebounceTask = Task {
                try? await Task.sleep(for: .milliseconds(350))
                guard !Task.isCancelled else { return }
                await triggerOnlineSearch(reset: true)
            }
        }
        .alert("小程序", isPresented: Binding(get: { actionNotice != nil }, set: { if !$0 { actionNotice = nil } })) {
            Button("好", role: .cancel) { actionNotice = nil }
        } message: { Text(actionNotice ?? "") }
        .onChange(of: workspace?.account) { _, _ in refreshResumeHint() }
        .onChange(of: activeLaunch) { _, current in
            if current == nil {
                refreshResumeHint()
                if let cached = workspace?.cachedMiniProgramUsageList() {
                    starred = cached.starred
                    recent = cached.recent
                }
                Task { await refreshUsage() }
            }
        }
        #if os(iOS)
        .fullScreenCover(item: $activeLaunch) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace)
        }
        #else
        .sheet(item: $activeLaunch) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace)
        }
        #endif
    }

    @ViewBuilder
    private func usageGridCard(
        title: String,
        items: [MiniProgramUsageItem],
        totalCount: Int,
        expanded: Binding<Bool>,
        emptyLoading: Bool,
        isRecent: Bool = false
    ) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(title)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                if isRecent, !items.isEmpty {
                    Button(editingRecent ? "完成" : "编辑") {
                        withAnimation(.easeInOut(duration: 0.2)) { editingRecent.toggle() }
                    }
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.tint)
                    .buttonStyle(.plain)
                }
                if totalCount > 8 {
                    Button {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            expanded.wrappedValue.toggle()
                        }
                    } label: {
                        HStack(spacing: 2) {
                            Text(expanded.wrappedValue ? "收起" : "更多")
                            Image(systemName: expanded.wrappedValue ? "chevron.up" : "chevron.right")
                                .font(.caption2)
                        }
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }

            if emptyLoading {
                HStack {
                    Spacer()
                    ProgressView()
                        .padding(.vertical, 20)
                    Spacer()
                }
            } else {
                LazyVGrid(columns: gridColumns, spacing: 16) {
                    ForEach(items) { item in
                        usageGridItem(item, removable: isRecent && editingRecent)
                    }
                }
            }
        }
        .padding(16)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    @ViewBuilder
    private func refreshResumeHint() {
        resumeHint = workspace.flatMap { MiniProgramResumeHint.pending(account: $0.account) }
    }

    /// The marker cannot supply launch parameters. Resolve the display item
    /// again against this account's usage list, including on a delayed tap.
    private func unfinishedItem(_ hint: MiniProgramResumeHint) -> MiniProgramUsageItem? {
        guard let workspace, workspace.phase == .connected, workspace.appInForeground,
              workspace.canAccessPairingData, workspace.logoutRecord == nil,
              let current = workspace.cachedMiniProgramUsageList() else { return nil }
        return current.recent.first { hint.matches($0, account: workspace.account) }
    }

    @ViewBuilder
    private var resumeCard: some View {
        if let hint = resumeHint, let item = unfinishedItem(hint) {
            HStack(spacing: 14) {
                Button {
                    guard let workspace, activeLaunch == nil,
                          MiniProgramResumeHint.pending(account: workspace.account) == hint,
                          let current = unfinishedItem(hint), current.id == item.id else {
                        refreshResumeHint()
                        return
                    }
                    openRecent(current)
                } label: {
                    HStack(spacing: 10) {
                        MiniProgramAppIconView(iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                                               fallbackName: item.displayName, size: 38)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(item.displayName).lineLimit(1)
                            Text("上次未关闭").font(.caption).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Text("重新打开").font(.subheadline.weight(.medium)).foregroundStyle(.tint)
                    }
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                Button {
                    hint.dismiss()
                    refreshResumeHint()
                } label: {
                    Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                        .frame(minWidth: 32, minHeight: 44)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("不再提示重新打开")
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
            .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        }
    }

    private func openRecent(_ item: MiniProgramUsageItem) {
        activeLaunch = MiniProgramLaunchInfo(
            appId: item.appId,
            username: item.username.isEmpty ? nil : item.username,
            scene: MiniProgramScene.discoveryRecent.rawValue,
            version: item.appVersion == 0 ? nil : item.appVersion,
            versionType: item.versionType,
            title: item.displayName,
            sourceDisplayName: item.displayName,
            iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
            accountUsername: workspace?.account,
            accountDisplayName: workspace?.accountDisplayName
        )
    }

    private func usageGridItem(_ item: MiniProgramUsageItem, removable: Bool = false) -> some View {
        Button {
            if removable {
                Task { await removeRecent(item) }
            } else {
                openRecent(item)
            }
        } label: {
            VStack(spacing: 7) {
                MiniProgramAppIconView(
                    iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                    fallbackName: item.displayName,
                    size: 52
                )
                Text(item.displayName)
                    .font(.caption)
                    .foregroundStyle(.primary)
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .frame(maxWidth: .infinity)
            }
            .contentShape(Rectangle())
            .overlay(alignment: .topTrailing) {
                if removable {
                    Image(systemName: "minus.circle.fill")
                        .font(.title3)
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, .red)
                        .offset(x: 4, y: -4)
                }
            }
        }
        .buttonStyle(.plain)
        .contextMenu {
            if !item.username.isEmpty {
                Button {
                    Task { await toggleStar(item) }
                } label: {
                    Label(item.isStar ? "取消常用" : "添加到常用", systemImage: item.isStar ? "star.slash" : "star")
                }
            }
            if !item.username.isEmpty || !item.appId.isEmpty {
                Button(role: .destructive) {
                    Task { await removeRecent(item) }
                } label: {
                    Label("从最近使用移除", systemImage: "trash")
                }
            }
        }
    }

    private func toggleStar(_ item: MiniProgramUsageItem) async {
        guard let workspace, !item.username.isEmpty else { return }
        let payload = "{\"username\":\"\(item.username)\",\"versionType\":\(item.versionType),\"recordType\":2,\"isDelete\":\(item.isStar ? "true" : "false")}"
        let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
        if res.ok {
            await refreshUsage()
        } else {
            actionNotice = res.error ?? "未能更新常用小程序，请重试"
        }
    }

    private func removeRecent(_ item: MiniProgramUsageItem) async {
        guard let workspace else { return }
        let account = workspace.account
        var username = item.username
        if username.isEmpty, !item.appId.isEmpty {
            username = await workspace.lookupMiniProgramMetadata(appId: item.appId, username: nil)?.username ?? ""
        }
        if !username.isEmpty {
            let escaped = username.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
            let payload = "{\"username\":\"\(escaped)\",\"versionType\":\(item.versionType),\"recordType\":1,\"isDelete\":true}"
            let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
            guard res.ok else {
                actionNotice = res.error ?? "未能从微信服务器移除，请重试"
                return
            }
        }
        guard workspace.account == account else { return }
        if let hint = resumeHint, hint.matches(item, account: account) {
            hint.dismiss()
            refreshResumeHint()
        }
        let removed = recent.filter { other in
            other.id == item.id
                || (other.versionType == item.versionType
                    && ((!username.isEmpty && other.username == username)
                        || (!item.appId.isEmpty && other.appId == item.appId)))
        }
        recent.removeAll { other in removed.contains(where: { $0.id == other.id }) }
        for r in removed {
            workspace.miniProgramLocalLaunchTimes.removeValue(forKey: "\(account)|\(r.id)")
        }
        workspace.persistMiniProgramUsageCache(starred: starred, recent: recent)
    }

    private func refreshUsage() async {
        guard let workspace, workspace.phase == .connected, !loading else { return }
        loading = true
        let res = await workspace.fetchMiniProgramUsageList()
        starred = res.starred
        recent = res.recent
        loading = false
        await backfillMissingMetadata()
    }

    private func backfillMissingMetadata() async {
        guard let workspace, workspace.phase == .connected else { return }
        var seen = Set<String>()
        var queue: [(appId: String, username: String)] = []
        let prioritized = Array(recent.prefix(8))
            + Array(starred.prefix(8))
            + Array(recent.dropFirst(8))
            + Array(starred.dropFirst(8))
        for item in prioritized {
            guard item.nickname.isEmpty || item.iconUrl.isEmpty || item.appId.isEmpty else { continue }
            let key = !item.username.isEmpty ? item.username : item.appId
            guard !key.isEmpty, seen.insert(key).inserted else { continue }
            queue.append((item.appId, item.username))
        }
        guard !queue.isEmpty else { return }

        var idx = 0
        while idx < queue.count && !Task.isCancelled && workspace.phase == .connected {
            let end = min(idx + 8, queue.count)
            let batch = Array(queue[idx..<end])
            idx = end
            let resolved = await workspace.fetchMiniProgramMetadataBatch(batch)
            guard !Task.isCancelled, !resolved.isEmpty else { continue }
            applyMetadataBatch(resolved, to: &recent)
            applyMetadataBatch(resolved, to: &starred)
            workspace.persistMiniProgramUsageCache(starred: starred, recent: recent)
        }
    }

    private func applyMetadataBatch(_ metas: [MiniProgramMetadata], to items: inout [MiniProgramUsageItem]) {
        for i in items.indices {
            guard let meta = metas.first(where: { m in
                (!items[i].appId.isEmpty && m.appId == items[i].appId)
                    || (!items[i].username.isEmpty && m.username == items[i].username)
            }) else { continue }
            if items[i].appId.isEmpty && !meta.appId.isEmpty { items[i].appId = meta.appId }
            if items[i].nickname.isEmpty && !meta.nickname.isEmpty { items[i].nickname = meta.nickname }
            if items[i].iconUrl.isEmpty && !meta.iconUrl.isEmpty { items[i].iconUrl = meta.iconUrl }
        }
    }

    @ViewBuilder
    private var searchHistoryCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("搜索历史")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                Button("清除") {
                    searchHistory = []
                    UserDefaults.standard.removeObject(forKey: "litetalk.miniprogram.searchHistory")
                }
                .font(.caption)
                .foregroundStyle(.secondary)
                .buttonStyle(.plain)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(searchHistory, id: \.self) { term in
                        Button {
                            searchText = term
                        } label: {
                            Text(term)
                                .font(.caption)
                                .foregroundStyle(.primary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 5)
                                .background(adaptiveGroupBg, in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
        .padding(14)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    @ViewBuilder
    private var onlineSearchResultsCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("在线搜索结果")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
                if searchLoading {
                    ProgressView()
                        .controlSize(.small)
                } else {
                    Text("微信实时搜索")
                        .font(.caption2)
                        .foregroundStyle(.tertiary)
                }
            }

            if let error = searchError, searchResults.isEmpty {
                HStack(spacing: 8) {
                    Text(error)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                    Button("重试") {
                        Task { await triggerOnlineSearch(reset: true) }
                    }
                    .font(.caption.weight(.medium))
                }
                .padding(.vertical, 6)
            } else if searchLoading && searchResults.isEmpty {
                HStack(spacing: 8) {
                    Spacer()
                    ProgressView()
                        .controlSize(.small)
                    Text("正在联网搜索小程序...")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                }
                .padding(.vertical, 16)
            } else if searchResults.isEmpty {
                HStack(spacing: 8) {
                    Text(workspace?.phase == .connected ? "未在微信搜索中找到相关小程序" : "连接微信后可在线搜索小程序")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                    if workspace?.phase == .connected {
                        Button("重试") {
                            Task { await triggerOnlineSearch(reset: true) }
                        }
                        .font(.caption.weight(.medium))
                    }
                }
                .padding(.vertical, 8)
            } else {
                VStack(spacing: 0) {
                    ForEach(Array(searchResults.enumerated()), id: \.element.id) { index, item in
                        if index > 0 {
                            Divider()
                                .padding(.leading, 58)
                        }
                        Button {
                            recordSearchHistory(searchText)
                            activeLaunch = MiniProgramLaunchInfo(
                                appId: item.appId,
                                username: item.username.isEmpty ? nil : item.username,
                                pagePath: item.pagePath.isEmpty ? nil : item.pagePath,
                                scene: MiniProgramScene.discoverySearch.rawValue,
                                version: item.appVersion == 0 ? nil : item.appVersion,
                                title: item.displayName,
                                sourceDisplayName: item.displayName,
                                iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                                accountUsername: workspace?.account,
                                accountDisplayName: workspace?.accountDisplayName
                            )
                        } label: {
                            HStack(spacing: 12) {
                                MiniProgramAppIconView(
                                    iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                                    fallbackName: item.displayName,
                                    size: 46
                                )
                                VStack(alignment: .leading, spacing: 3) {
                                    HStack(spacing: 6) {
                                        Text(item.displayName)
                                            .font(.subheadline.weight(.medium))
                                            .foregroundStyle(.primary)
                                            .lineLimit(1)
                                        let badge = !item.category.isEmpty ? item.category : item.sourceTag
                                        if !badge.isEmpty {
                                            Text(badge)
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                                .padding(.horizontal, 6)
                                                .padding(.vertical, 1)
                                                .background(adaptiveGroupBg, in: Capsule())
                                        }
                                    }
                                    if !item.description.isEmpty {
                                        Text(item.description)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(2)
                                    } else if !item.appId.isEmpty {
                                        Text(item.appId)
                                            .font(.caption2)
                                            .foregroundStyle(.tertiary)
                                            .lineLimit(1)
                                    }
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.tertiary)
                            }
                            .padding(.vertical, 8)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }

                if searchHasMore {
                    Button {
                        Task { await triggerOnlineSearch(reset: false) }
                    } label: {
                        HStack {
                            Spacer()
                            if searchLoadingMore {
                                ProgressView()
                                    .controlSize(.small)
                            } else {
                                Text("加载更多")
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                        }
                        .padding(.top, 6)
                    }
                    .buttonStyle(.plain)
                    .disabled(searchLoadingMore)
                }
            }
        }
        .padding(16)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func clearSearchState() {
        searchLoading = false
        searchLoadingMore = false
        searchError = nil
        searchResults = []
        searchId = ""
        searchNextOffset = 0
        searchHasMore = false
    }

    private func recordSearchHistory(_ raw: String) {
        let term = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !term.isEmpty else { return }
        var updated = searchHistory.filter { $0 != term }
        updated.insert(term, at: 0)
        if updated.count > 10 {
            updated = Array(updated.prefix(10))
        }
        searchHistory = updated
        UserDefaults.standard.set(updated, forKey: "litetalk.miniprogram.searchHistory")
    }

    private func triggerOnlineSearch(reset: Bool) async {
        let query = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else {
            clearSearchState()
            return
        }
        guard let workspace, workspace.phase == .connected else { return }
        if reset {
            searchLoading = true
            searchError = nil
            searchId = ""
            searchNextOffset = 0
            searchSessionId = UUID().uuidString
        } else {
            guard !searchLoadingMore, searchHasMore else { return }
            searchLoadingMore = true
        }
        let offset = reset ? 0 : searchNextOffset
        let res = await workspace.searchMiniPrograms(
            query: query,
            offset: offset,
            searchId: reset ? "" : searchId,
            sessionId: searchSessionId
        )
        guard !Task.isCancelled,
              searchText.trimmingCharacters(in: .whitespacesAndNewlines) == query else {
            return
        }
        if reset {
            searchLoading = false
            searchResults = res.items
        } else {
            searchLoadingMore = false
            let existing = Set(searchResults.map(\.id))
            searchResults.append(contentsOf: res.items.filter { !existing.contains($0.id) })
        }
        searchId = res.searchId
        searchNextOffset = res.nextOffset
        searchHasMore = res.hasMore
        searchError = res.error
        if !res.items.isEmpty && reset {
            recordSearchHistory(query)
        }
    }
}

/// Official WeChat-style Mini Program chat message card (app icon + source name + title + cover preview + footer).
@MainActor
struct MiniProgramChatCardView: View {
    let message: ChatMessage
    let launch: MiniProgramLaunchInfo
    var workspace: NativeWorkspace?
    let onTap: () -> Void

    @State private var resolvedMeta: MiniProgramMetadata?
    @State private var coverData: Data?

    private var effectiveIconUrl: String? {
        if let direct = launch.iconUrl?.trimmingCharacters(in: .whitespacesAndNewlines), !direct.isEmpty {
            return direct
        }
        if let metaIcon = resolvedMeta?.iconUrl.trimmingCharacters(in: .whitespacesAndNewlines), !metaIcon.isEmpty {
            return metaIcon
        }
        return nil
    }

    private var effectiveSourceName: String {
        if let name = launch.sourceDisplayName?.trimmingCharacters(in: .whitespacesAndNewlines), !name.isEmpty {
            return name
        }
        if let metaName = resolvedMeta?.nickname.trimmingCharacters(in: .whitespacesAndNewlines), !metaName.isEmpty {
            return metaName
        }
        return "微信小程序"
    }

    private var validCoverURL: URL? {
        guard let raw = launch.coverUrl?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty,
              let url = URL(string: raw),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            return nil
        }
        return url
    }

    var body: some View {
        Button(action: onTap) {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 6) {
                    MiniProgramAppIconView(
                        iconUrl: effectiveIconUrl,
                        fallbackName: effectiveSourceName,
                        size: 20
                    )
                    Text(effectiveSourceName)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }

                Text(launch.displayTitle)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.primary)
                    .lineLimit(2)
                    .multilineTextAlignment(.leading)

                coverPreview

                Divider()
                    .opacity(0.45)

                HStack(spacing: 4) {
                    Image(systemName: "link")
                        .font(.system(size: 10, weight: .semibold))
                    Text("小程序")
                        .font(.caption2)
                }
                .foregroundStyle(.secondary)
            }
            .padding(11)
            .frame(width: 244, alignment: .leading)
            .background(cardSurfaceColor, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .stroke(Color.primary.opacity(0.08), lineWidth: 0.5)
            )
        }
        .buttonStyle(.plain)
        .task(id: "\(launch.appId):\(launch.username ?? ""):\(message.id)") {
            if (launch.iconUrl ?? "").isEmpty || (launch.sourceDisplayName ?? "").isEmpty {
                if let meta = await workspace?.lookupMiniProgramMetadata(appId: launch.appId, username: launch.username) {
                    resolvedMeta = meta
                }
            }
            if validCoverURL == nil,
               let packet = message.applicationMessage?.miniProgramCoverPacket,
               coverData == nil {
                coverData = await workspace?.loadMiniProgramCoverImage(key: message.key, packet: packet)
            }
        }
    }

    @ViewBuilder
    private var coverPreview: some View {
        if let validCoverURL {
            AsyncImage(url: validCoverURL) { phase in
                switch phase {
                case .success(let image):
                    image
                        .resizable()
                        .scaledToFill()
                        .frame(maxWidth: .infinity)
                        .frame(height: 152)
                        .clipped()
                        .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                default:
                    EmptyView()
                }
            }
        } else if let coverData, let coverImg = decodePlatformImage(coverData) {
            coverImg
                .resizable()
                .scaledToFill()
                .frame(maxWidth: .infinity)
                .frame(height: 152)
                .clipped()
                .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
    }

    private var cardSurfaceColor: Color {
        #if canImport(UIKit)
        Color(uiColor: .systemBackground)
        #elseif canImport(AppKit)
        Color(nsColor: .windowBackgroundColor)
        #else
        Color.white
        #endif
    }

    private func decodePlatformImage(_ data: Data) -> Image? {
        #if canImport(UIKit)
        UIImage(data: data).map(Image.init(uiImage:))
        #elseif canImport(AppKit)
        NSImage(data: data).map(Image.init(nsImage:))
        #else
        nil
        #endif
    }
}
