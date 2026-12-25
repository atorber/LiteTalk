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
            onMinimize: {
                FloatingTaskHub.shared.minimize(
                    kind: .miniProgram,
                    title: enrichedLaunch.displayTitle,
                    subtitle: enrichedLaunch.sourceDisplayName ?? enrichedLaunch.pagePath ?? "",
                    urlString: enrichedLaunch.webUrl ?? enrichedLaunch.shortLink,
                    miniProgramAppID: enrichedLaunch.appId.isEmpty ? nil : enrichedLaunch.appId,
                    miniProgramUsername: enrichedLaunch.username,
                    miniProgramPath: enrichedLaunch.pagePath
                )
                dismiss()
            },
            onDismiss: { dismiss() }
        )
    }
}

@MainActor
struct HostOfficialAccountSheet: View {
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
    @discardableResult
    static func present<V: View>(
        _ view: V,
        onFailure: (@MainActor () -> Void)? = nil
    ) -> Bool {
        guard let scene = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .first(where: { $0.activationState == .foregroundActive })
                ?? UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
              let root = scene.windows.first(where: \.isKeyWindow)?.rootViewController
                ?? scene.windows.first?.rootViewController else {
            onFailure?()
            return false
        }
        var top = root
        while let next = top.presentedViewController, !next.isBeingDismissed { top = next }
        let host = UIHostingController(rootView: view)
        host.modalPresentationStyle = .pageSheet

        let performPresent: @MainActor (UIViewController) -> Bool = { presenter in
            guard (presenter.viewIfLoaded?.window != nil || presenter === root),
                  presenter.presentedViewController == nil else {
                onFailure?()
                return false
            }
            presenter.present(host, animated: true)
            if host.presentingViewController == nil {
                onFailure?()
                return false
            }
            return true
        }

        if let dismissing = top.presentedViewController, dismissing.isBeingDismissed {
            if let coordinator = dismissing.transitionCoordinator {
                coordinator.animate(alongsideTransition: nil) { _ in
                    Task { @MainActor in
                        var refreshedTop = root
                        while let next = refreshedTop.presentedViewController, !next.isBeingDismissed {
                            refreshedTop = next
                        }
                        _ = performPresent(refreshedTop)
                    }
                }
                return true
            }
            onFailure?()
            return false
        }
        return performPresent(top)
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
    var focusSearchOnAppear: Bool = false

    @State private var starred: [MiniProgramUsageItem] = []
    @State private var recent: [MiniProgramUsageItem] = []
    @State private var loading = false
    @State private var showAllRecent = false
    @State private var resumeHint: MiniProgramResumeHint?
    @State private var showAllStarred = false
    @State private var editingRecent = false
    @State private var editingStarred = false
    @State private var showDesktopDrawer = false
    @State private var actionNotice: String?
    @State private var showManualLauncher = false
    @State private var searchText = ""
    @FocusState private var searchFieldFocused: Bool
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
    private let starredStore = MiniProgramDesktopStarredStore.shared

    private let gridColumns = Array(repeating: GridItem(.flexible(), spacing: 12), count: 4)

    init(workspace: NativeWorkspace? = nil, focusSearchOnAppear: Bool = false) {
        self.workspace = workspace
        self.focusSearchOnAppear = focusSearchOnAppear
    }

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
        let mergedStarred = starredStore.mergedStarred(serverStarred: starred, recent: recent)
        let filteredRecent = filteredItems(recent)
        let filteredStarred = filteredItems(mergedStarred)
        ScrollView {
            VStack(spacing: 14) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField("搜索小程序名称或 AppID", text: $searchText)
                        .textFieldStyle(.plain)
                        .focused($searchFieldFocused)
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
                    Button {
                        showDesktopDrawer = true
                    } label: {
                        Image(systemName: "rectangle.stack.fill")
                            .font(.subheadline)
                            .foregroundStyle(.tint)
                            .padding(.leading, 4)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("打开小程序桌面抽屉")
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
                            title: "我的小程序（星标）",
                            items: showAllStarred ? filteredStarred : Array(filteredStarred.prefix(8)),
                            totalCount: filteredStarred.count,
                            expanded: $showAllStarred,
                            emptyLoading: false,
                            isStarredSection: true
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
            #if os(iOS)
            ToolbarItemGroup(placement: .topBarTrailing) {
                Button {
                    showDesktopDrawer = true
                } label: {
                    Label("桌面抽屉", systemImage: "square.grid.2x2")
                }
                if workspace?.phase == .connected {
                    Button {
                        Task { await refreshUsage() }
                    } label: {
                        if loading { ProgressView() } else { Image(systemName: "arrow.clockwise") }
                    }
                }
            }
            #else
            ToolbarItemGroup(placement: .automatic) {
                Button {
                    showDesktopDrawer = true
                } label: {
                    Label("桌面抽屉", systemImage: "square.grid.2x2")
                }
                if workspace?.phase == .connected {
                    Button {
                        Task { await refreshUsage() }
                    } label: {
                        if loading { ProgressView() } else { Image(systemName: "arrow.clockwise") }
                    }
                }
            }
            #endif
        }
        .onAppear {
            if focusSearchOnAppear {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.15) {
                    searchFieldFocused = true
                }
            }
        }
        .task {
            refreshResumeHint()
            if let cached = workspace?.cachedMiniProgramUsageList() {
                starred = cached.starred
                recent = cached.recent
                starredStore.syncFromServerStarred(cached.starred)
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
        .fullScreenCover(isPresented: $showDesktopDrawer) {
            MiniProgramDesktopDrawerView(workspace: workspace) {
                showDesktopDrawer = false
            }
        }
        #else
        .sheet(item: $activeLaunch) { launch in
            MiniProgramLaunchSheet(launch: launch, workspace: workspace)
        }
        .sheet(isPresented: $showDesktopDrawer) {
            MiniProgramDesktopDrawerView(workspace: workspace) {
                showDesktopDrawer = false
            }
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
        isRecent: Bool = false,
        isStarredSection: Bool = false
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
                if isStarredSection, !items.isEmpty {
                    Button(editingStarred ? "完成" : "管理") {
                        withAnimation(.easeInOut(duration: 0.2)) { editingStarred.toggle() }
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
                        usageGridItem(
                            item,
                            removable: isRecent && editingRecent,
                            unstarOnTap: isStarredSection && editingStarred,
                            isStarredSection: isStarredSection
                        )
                    }
                }
            }
        }
        .padding(16)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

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

    private func usageGridItem(
        _ item: MiniProgramUsageItem,
        removable: Bool = false,
        unstarOnTap: Bool = false,
        isStarredSection: Bool = false
    ) -> some View {
        let starredNow = starredStore.isStarred(item) || item.isStar
        return Button {
            if removable {
                Task { await removeRecent(item) }
            } else if unstarOnTap {
                Task { await toggleStar(item, forceUnstar: true) }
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
                if removable || unstarOnTap {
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
            if isStarredSection || starredNow {
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) {
                        starredStore.moveToFront(item)
                    }
                } label: {
                    Label("上移排前", systemImage: "arrow.up.to.line")
                }
            }
            if !item.username.isEmpty || !item.appId.isEmpty {
                Button {
                    Task { await toggleStar(item, forceUnstar: starredNow) }
                } label: {
                    Label(starredNow ? "取消星标" : "添加到我的小程序", systemImage: starredNow ? "star.slash" : "star")
                }
            }
            if !isStarredSection && (!item.username.isEmpty || !item.appId.isEmpty) {
                Button(role: .destructive) {
                    Task { await removeRecent(item) }
                } label: {
                    Label("从最近使用移除", systemImage: "trash")
                }
            }
        }
    }

    private func toggleStar(_ item: MiniProgramUsageItem, forceUnstar: Bool? = nil) async {
        let shouldUnstar = forceUnstar ?? (starredStore.isStarred(item) || item.isStar)
        if shouldUnstar {
            starredStore.unstar(item)
        } else {
            starredStore.star(item)
        }
        guard let workspace, workspace.phase == .connected, !item.username.isEmpty else { return }
        let payload = "{\"username\":\"\(item.username)\",\"versionType\":\(item.versionType),\"recordType\":2,\"isDelete\":\(shouldUnstar ? "true" : "false")}"
        let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
        if res.ok {
            await refreshUsage()
        } else {
            actionNotice = res.error ?? "已更新本地星标，云端同步暂未完成"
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
        starredStore.syncFromServerStarred(res.starred)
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

/// Persisted store for locally starred Mini Program AppIDs and their display order.
@MainActor
@Observable
final class MiniProgramDesktopStarredStore {
    static let shared = MiniProgramDesktopStarredStore()

    private static let orderKey = "litetalk.miniprogram.desktopStarredOrder"
    private static let metadataKey = "litetalk.miniprogram.desktopStarredItems"

    var orderedKeys: [String] = []
    var cachedItems: [String: MiniProgramUsageItem] = [:]

    init() {
        orderedKeys = UserDefaults.standard.stringArray(forKey: Self.orderKey) ?? []
        if let data = UserDefaults.standard.data(forKey: Self.metadataKey),
           let decoded = try? JSONDecoder().decode([String: MiniProgramUsageItem].self, from: data) {
            cachedItems = decoded
        }
    }

    func canonicalKey(for item: MiniProgramUsageItem) -> String {
        let appId = item.appId.trimmingCharacters(in: .whitespacesAndNewlines)
        if !appId.isEmpty { return appId }
        return item.id
    }

    func isStarred(_ item: MiniProgramUsageItem) -> Bool {
        let key = canonicalKey(for: item)
        if orderedKeys.contains(key) { return true }
        if !item.username.isEmpty {
            return cachedItems.values.contains { $0.username == item.username && orderedKeys.contains(canonicalKey(for: $0)) }
        }
        return false
    }

    func star(_ item: MiniProgramUsageItem) {
        let key = canonicalKey(for: item)
        var copy = item
        copy.isStar = true
        cachedItems[key] = copy
        if !orderedKeys.contains(key) {
            orderedKeys.insert(key, at: 0)
        }
        persist()
    }

    func unstar(_ item: MiniProgramUsageItem) {
        let key = canonicalKey(for: item)
        orderedKeys.removeAll { $0 == key || (!item.username.isEmpty && cachedItems[$0]?.username == item.username) }
        cachedItems.removeValue(forKey: key)
        persist()
    }

    func moveToFront(_ item: MiniProgramUsageItem) {
        let key = canonicalKey(for: item)
        if !orderedKeys.contains(key) {
            star(item)
            return
        }
        orderedKeys.removeAll { $0 == key }
        orderedKeys.insert(key, at: 0)
        persist()
    }

    func moveForward(_ item: MiniProgramUsageItem) {
        let key = canonicalKey(for: item)
        guard let idx = orderedKeys.firstIndex(of: key), idx > 0 else { return }
        orderedKeys.swapAt(idx, idx - 1)
        persist()
    }

    func reorder(draggingKey: String, onto targetKey: String) {
        guard draggingKey != targetKey,
              let from = orderedKeys.firstIndex(of: draggingKey),
              let to = orderedKeys.firstIndex(of: targetKey) else { return }
        let moved = orderedKeys.remove(at: from)
        orderedKeys.insert(moved, at: to)
        persist()
    }

    func syncFromServerStarred(_ serverStarred: [MiniProgramUsageItem]) {
        var changed = false
        for item in serverStarred {
            let key = canonicalKey(for: item)
            var copy = item
            copy.isStar = true
            cachedItems[key] = copy
            if !orderedKeys.contains(key) {
                orderedKeys.append(key)
                changed = true
            }
        }
        if changed || !serverStarred.isEmpty {
            persist()
        }
    }

    func mergedStarred(serverStarred: [MiniProgramUsageItem], recent: [MiniProgramUsageItem]) -> [MiniProgramUsageItem] {
        var lookup: [String: MiniProgramUsageItem] = cachedItems
        for item in recent + serverStarred {
            let key = canonicalKey(for: item)
            if let existing = lookup[key] {
                var merged = item
                if merged.nickname.isEmpty { merged.nickname = existing.nickname }
                if merged.iconUrl.isEmpty { merged.iconUrl = existing.iconUrl }
                if merged.appId.isEmpty { merged.appId = existing.appId }
                if merged.username.isEmpty { merged.username = existing.username }
                merged.isStar = true
                lookup[key] = merged
            } else {
                lookup[key] = item
            }
        }
        var result: [MiniProgramUsageItem] = []
        var seen = Set<String>()
        for key in orderedKeys {
            if let item = lookup[key], seen.insert(key).inserted {
                var copy = item
                copy.isStar = true
                result.append(copy)
            }
        }
        for item in serverStarred {
            let key = canonicalKey(for: item)
            if seen.insert(key).inserted {
                var copy = item
                copy.isStar = true
                result.append(copy)
            }
        }
        return result
    }

    private func persist() {
        UserDefaults.standard.set(orderedKeys, forKey: Self.orderKey)
        if let data = try? JSONEncoder().encode(cachedItems) {
            UserDefaults.standard.set(data, forKey: Self.metadataKey)
        }
    }
}

/// WeChat-style pull-down Mini Program desktop drawer with search entry, horizontal recent grid, and pinned starred grid.
@MainActor
struct MiniProgramDesktopDrawerView: View {
    let workspace: NativeWorkspace?
    var onClose: (() -> Void)?

    @Environment(\.dismiss) private var dismiss
    @State private var starred: [MiniProgramUsageItem] = []
    @State private var recent: [MiniProgramUsageItem] = []
    @State private var loading = false
    @State private var editingRecent = false
    @State private var draggingStarredKey: String?
    @State private var showDirectorySearch = false
    @State private var showMoreDirectory = false
    @State private var activeLaunch: MiniProgramLaunchInfo?
    @State private var actionNotice: String?

    private var starredStore = MiniProgramDesktopStarredStore.shared
    private let starredColumns = Array(repeating: GridItem(.flexible(), spacing: 14), count: 4)

    init(workspace: NativeWorkspace?, onClose: (() -> Void)? = nil) {
        self.workspace = workspace
        self.onClose = onClose
    }

    private var mergedStarred: [MiniProgramUsageItem] {
        starredStore.mergedStarred(serverStarred: starred, recent: recent)
    }

    private var recentRows: [GridItem] {
        let count = recent.count
        if count > 4 {
            return [GridItem(.fixed(88), spacing: 14), GridItem(.fixed(88), spacing: 14)]
        }
        return [GridItem(.fixed(88), spacing: 14)]
    }

    var body: some View {
        ZStack {
            LinearGradient(
                colors: [
                    Color(red: 0.09, green: 0.10, blue: 0.14),
                    Color(red: 0.12, green: 0.14, blue: 0.19),
                    Color(red: 0.07, green: 0.08, blue: 0.11),
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            .ignoresSafeArea()

            Rectangle()
                .fill(.ultraThinMaterial)
                .opacity(0.45)
                .ignoresSafeArea()

            VStack(spacing: 0) {
                drawerHeader

                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 22) {
                        topSearchBar
                        recentSection
                        starredSection
                        moreMiniProgramsFooter
                    }
                    .padding(.horizontal, 18)
                    .padding(.top, 10)
                    .padding(.bottom, 28)
                }

                bottomCollapseBar
            }
        }
        .preferredColorScheme(.dark)
        .task {
            if let cached = workspace?.cachedMiniProgramUsageList() {
                starred = cached.starred
                recent = cached.recent
                starredStore.syncFromServerStarred(cached.starred)
            }
            await refreshUsage()
        }
        .onChange(of: activeLaunch) { _, current in
            if current == nil {
                if let cached = workspace?.cachedMiniProgramUsageList() {
                    starred = cached.starred
                    recent = cached.recent
                }
                Task { await refreshUsage() }
            }
        }
        .alert("小程序", isPresented: Binding(get: { actionNotice != nil }, set: { if !$0 { actionNotice = nil } })) {
            Button("好", role: .cancel) { actionNotice = nil }
        } message: {
            Text(actionNotice ?? "")
        }
        .sheet(isPresented: $showDirectorySearch) {
            NavigationStack {
                MiniProgramDirectoryPanel(workspace: workspace, focusSearchOnAppear: true)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("关闭") { showDirectorySearch = false }
                        }
                    }
            }
        }
        .sheet(isPresented: $showMoreDirectory) {
            NavigationStack {
                MiniProgramDirectoryPanel(workspace: workspace)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("关闭") { showMoreDirectory = false }
                        }
                    }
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

    private var drawerHeader: some View {
        VStack(spacing: 10) {
            Capsule()
                .fill(Color.white.opacity(0.24))
                .frame(width: 38, height: 4)
                .padding(.top, 8)

            HStack {
                Text("小程序")
                    .font(.headline.weight(.semibold))
                    .foregroundStyle(.white)
                Spacer()
                if loading {
                    ProgressView()
                        .tint(.white.opacity(0.8))
                        .controlSize(.small)
                }
                Button {
                    closeDrawer()
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title3)
                        .foregroundStyle(.white.opacity(0.55))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("关闭小程序桌面")
            }
            .padding(.horizontal, 18)
            .padding(.bottom, 6)
        }
    }

    private var topSearchBar: some View {
        Button {
            showDirectorySearch = true
        } label: {
            HStack(spacing: 8) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.white.opacity(0.65))
                Text("搜索小程序")
                    .font(.subheadline)
                    .foregroundStyle(.white.opacity(0.65))
                Spacer()
                Image(systemName: "arrow.up.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.45))
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 11)
            .background(Color.white.opacity(0.11), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .strokeBorder(Color.white.opacity(0.10), lineWidth: 0.6)
            )
        }
        .buttonStyle(.plain)
    }

    private var recentSection: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("最近使用")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.88))
                Spacer()
                if !recent.isEmpty {
                    Button(editingRecent ? "完成" : "编辑") {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            editingRecent.toggle()
                        }
                    }
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.white.opacity(0.72))
                    .buttonStyle(.plain)
                }
            }

            if recent.isEmpty && loading {
                HStack {
                    Spacer()
                    ProgressView().tint(.white.opacity(0.8))
                    Spacer()
                }
                .padding(.vertical, 24)
            } else if recent.isEmpty {
                VStack(spacing: 8) {
                    Text("暂无最近使用记录")
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.55))
                    Button("去发现小程序") {
                        showMoreDirectory = true
                    }
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.green)
                    .buttonStyle(.plain)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 20)
                .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    LazyHGrid(rows: recentRows, spacing: 14) {
                        ForEach(recent) { item in
                            drawerRecentItem(item)
                        }
                    }
                    .padding(.vertical, 4)
                    .padding(.horizontal, 2)
                }
            }
        }
    }

    private func drawerRecentItem(_ item: MiniProgramUsageItem) -> some View {
        let isStar = starredStore.isStarred(item) || item.isStar
        return Button {
            if editingRecent {
                Task { await removeRecent(item) }
            } else {
                launchItem(item)
            }
        } label: {
            VStack(spacing: 7) {
                MiniProgramAppIconView(
                    iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                    fallbackName: item.displayName,
                    size: 52
                )
                .overlay(alignment: .topTrailing) {
                    if editingRecent {
                        Image(systemName: "minus.circle.fill")
                            .font(.subheadline)
                            .symbolRenderingMode(.palette)
                            .foregroundStyle(.white, .red)
                            .offset(x: 5, y: -5)
                    } else if isStar {
                        Image(systemName: "star.fill")
                            .font(.system(size: 10))
                            .foregroundStyle(.yellow)
                            .padding(3)
                            .background(Color.black.opacity(0.55), in: Circle())
                            .offset(x: 4, y: -4)
                    }
                }
                Text(item.displayName)
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.92))
                    .lineLimit(1)
                    .truncationMode(.tail)
                    .frame(width: 68)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .contextMenu {
            Button {
                Task { await toggleStar(item, forceUnstar: isStar) }
            } label: {
                Label(isStar ? "取消星标" : "添加到我的小程序", systemImage: isStar ? "star.slash" : "star")
            }
            Button(role: .destructive) {
                Task { await removeRecent(item) }
            } label: {
                Label("从最近移除", systemImage: "trash")
            }
        }
    }

    private var starredSection: some View {
        let items = mergedStarred
        return VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("我的小程序")
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.88))
                if !items.isEmpty {
                    Text("\(items.count)")
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.white.opacity(0.6))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(Color.white.opacity(0.10), in: Capsule())
                }
                Spacer()
                if !items.isEmpty {
                    Text("长按或拖拽排序")
                        .font(.caption2)
                        .foregroundStyle(.white.opacity(0.45))
                }
            }

            if items.isEmpty {
                VStack(spacing: 8) {
                    Image(systemName: "star.circle")
                        .font(.title2)
                        .foregroundStyle(.white.opacity(0.45))
                    Text("长按最近使用的小程序可添加到这里")
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.55))
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 22)
                .background(Color.white.opacity(0.06), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            } else {
                LazyVGrid(columns: starredColumns, spacing: 16) {
                    ForEach(items) { item in
                        let itemKey = starredStore.canonicalKey(for: item)
                        Button {
                            launchItem(item)
                        } label: {
                            VStack(spacing: 7) {
                                MiniProgramAppIconView(
                                    iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                                    fallbackName: item.displayName,
                                    size: 52
                                )
                                Text(item.displayName)
                                    .font(.caption)
                                    .foregroundStyle(.white.opacity(0.92))
                                    .lineLimit(1)
                                    .truncationMode(.tail)
                                    .frame(maxWidth: .infinity)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .draggable(itemKey) {
                            MiniProgramAppIconView(
                                iconUrl: item.iconUrl.isEmpty ? nil : item.iconUrl,
                                fallbackName: item.displayName,
                                size: 48
                            )
                            .onAppear { draggingStarredKey = itemKey }
                        }
                        .dropDestination(for: String.self) { droppedKeys, _ in
                            guard let source = droppedKeys.first ?? draggingStarredKey else { return false }
                            withAnimation(.easeInOut(duration: 0.2)) {
                                starredStore.reorder(draggingKey: source, onto: itemKey)
                            }
                            draggingStarredKey = nil
                            return true
                        }
                        .contextMenu {
                            Button {
                                withAnimation(.easeInOut(duration: 0.2)) {
                                    starredStore.moveForward(item)
                                }
                            } label: {
                                Label("上移一位", systemImage: "arrow.up")
                            }
                            Button {
                                withAnimation(.easeInOut(duration: 0.2)) {
                                    starredStore.moveToFront(item)
                                }
                            } label: {
                                Label("置顶排前", systemImage: "arrow.up.to.line")
                            }
                            Button(role: .destructive) {
                                Task { await toggleStar(item, forceUnstar: true) }
                            } label: {
                                Label("取消星标", systemImage: "star.slash")
                            }
                        }
                    }
                }
                .padding(14)
                .background(Color.white.opacity(0.07), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
            }
        }
    }

    private var moreMiniProgramsFooter: some View {
        Button {
            showMoreDirectory = true
        } label: {
            HStack(spacing: 10) {
                Image(systemName: "square.grid.2x2.fill")
                    .font(.subheadline)
                    .foregroundStyle(.green)
                Text("更多小程序")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.white)
                Spacer()
                Text("全部与内置体验")
                    .font(.caption)
                    .foregroundStyle(.white.opacity(0.55))
                Image(systemName: "chevron.right")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.white.opacity(0.45))
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 14)
            .background(Color.white.opacity(0.09), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private var bottomCollapseBar: some View {
        Button {
            closeDrawer()
        } label: {
            HStack(spacing: 6) {
                Image(systemName: "chevron.up")
                    .font(.caption.weight(.semibold))
                Text("收起小程序桌面")
                    .font(.caption.weight(.medium))
            }
            .foregroundStyle(.white.opacity(0.65))
            .frame(maxWidth: .infinity)
            .padding(.vertical, 12)
            .background(Color.black.opacity(0.22))
        }
        .buttonStyle(.plain)
    }

    private func closeDrawer() {
        if let onClose {
            onClose()
        } else {
            dismiss()
        }
    }

    private func launchItem(_ item: MiniProgramUsageItem) {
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

    private func refreshUsage() async {
        guard let workspace, workspace.phase == .connected, !loading else { return }
        loading = true
        let res = await workspace.fetchMiniProgramUsageList()
        starred = res.starred
        recent = res.recent
        starredStore.syncFromServerStarred(res.starred)
        loading = false
    }

    private func toggleStar(_ item: MiniProgramUsageItem, forceUnstar: Bool) async {
        if forceUnstar {
            starredStore.unstar(item)
            starred.removeAll { starredStore.canonicalKey(for: $0) == starredStore.canonicalKey(for: item) }
        } else {
            starredStore.star(item)
        }
        guard let workspace, workspace.phase == .connected, !item.username.isEmpty else { return }
        let escaped = item.username.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
        let payload = "{\"username\":\"\(escaped)\",\"versionType\":\(item.versionType),\"recordType\":2,\"isDelete\":\(forceUnstar ? "true" : "false")}"
        let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
        if res.ok {
            await refreshUsage()
        } else {
            actionNotice = res.error ?? "已更新本地星标，云端同步暂未完成"
        }
    }

    private func removeRecent(_ item: MiniProgramUsageItem) async {
        guard let workspace else {
            recent.removeAll { $0.id == item.id }
            return
        }
        let account = workspace.account
        var username = item.username
        if username.isEmpty, !item.appId.isEmpty {
            username = await workspace.lookupMiniProgramMetadata(appId: item.appId, username: nil)?.username ?? ""
        }
        if !username.isEmpty, workspace.phase == .connected {
            let escaped = username.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
            let payload = "{\"username\":\"\(escaped)\",\"versionType\":\(item.versionType),\"recordType\":1,\"isDelete\":true}"
            let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
            guard res.ok else {
                actionNotice = res.error ?? "未能从微信服务器移除，请重试"
                return
            }
        }
        guard workspace.account == account else { return }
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
}
