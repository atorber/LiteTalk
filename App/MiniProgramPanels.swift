import ChatCore
import SwiftUI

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
        MiniProgramRunnerView(
            launch: enrichedLaunch,
            launcher: { info in
                if let workspace, workspace.phase == .connected, !info.isBuiltInDemo {
                    return try await workspace.launchMiniProgram(info)
                }
                if info.isBuiltInDemo || workspace == nil || workspace?.phase != .connected {
                    if info.isBuiltInDemo {
                        let appId = info.appId.isEmpty ? "wx_litetalk_demo" : info.appId
                        return MiniProgramSessionHandle(
                            sessionId: "offline_demo",
                            bootUrl: "wxapp://\(appId)/__boot__.html",
                            launchInfo: info,
                            metadata: MiniProgramMetadata(
                                appId: appId,
                                username: info.username ?? "gh_demo@app",
                                nickname: info.displayTitle,
                                iconUrl: "",
                                signature: "跨平台内置演示小程序",
                                appVersion: info.version ?? 1
                            ),
                            appConfig: MiniProgramBuiltInDemo.appConfig
                        )
                    }
                    throw NSError(
                        domain: "MiniProgram",
                        code: -10,
                        userInfo: [NSLocalizedDescriptionKey: "当前未连接微信，无法从微信 CDN 下载远程小程序；可点击下方备用网页或运行内置演示小程序。"]
                    )
                }
                return try await workspace!.launchMiniProgram(info)
            },
            assetLoader: { sessionId, path in
                if sessionId == "offline_demo" {
                    return MiniProgramBuiltInDemo.asset(for: path, launch: enrichedLaunch)
                }
                if let remoteAssetLoader {
                    return try await remoteAssetLoader(sessionId, path)
                }
                return try await workspace?.readMiniProgramAsset(sessionId: sessionId, path: path)
            },
            bridgeHandler: { sessionId, method, paramsJSON in
                if sessionId == "offline_demo" {
                    if method == "getPhoneNumberPrepare" {
                        return MiniProgramBridgeResult(
                            ok: true,
                            resultJSON: #"{"token":"demo_token","appName":"LiteTalk 演示","appIconUrl":"","maskedMobile":"138****0000","subLabel":"微信绑定号码","errMsg":"getPhoneNumberPrepare:ok"}"#
                        )
                    }
                    if method == "getPhoneNumberConfirm" {
                        let allow = (try? JSONSerialization.jsonObject(with: Data(paramsJSON.utf8)) as? [String: Any])?["allow"] as? Bool ?? false
                        if allow {
                            return MiniProgramBridgeResult(
                                ok: true,
                                resultJSON: #"{"errMsg":"getPhoneNumber:ok","code":"demo_phone_code","encryptedData":"demo_encrypted_phone_data","iv":"demo_phone_iv"}"#
                            )
                        }
                        return MiniProgramBridgeResult(
                            ok: false,
                            resultJSON: #"{"errMsg":"getPhoneNumber:fail user deny","errno":1400001}"#,
                            error: "user deny"
                        )
                    }
                    return MiniProgramBridgeResult(
                        ok: true,
                        resultJSON: #"{"errMsg":"\#(method):ok","code":"offline_demo_code"}"#
                    )
                }
                guard let workspace else {
                    return MiniProgramBridgeResult(ok: false, resultJSON: #"{"errMsg":"offline"}"#, error: "offline")
                }
                return await workspace.invokeMiniProgramBridge(sessionId: sessionId, method: method, paramsJSON: paramsJSON)
            },
            onFallbackWebURL: onFallbackWebURL,
            onShareCard: { req in
                #if canImport(UIKit)
                let summary = "\(req.title) (小程序: \(req.appId)\(req.path.isEmpty ? "" : " · \(req.path)"))"
                let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
                var topVC = (scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? scenes.first?.windows.first)?.rootViewController
                while let next = topVC?.presentedViewController {
                    topVC = next
                }
                if let topVC {
                    let ac = UIActivityViewController(activityItems: [summary], applicationActivities: nil)
                    if let pop = ac.popoverPresentationController {
                        pop.sourceView = topVC.view
                        pop.sourceRect = CGRect(x: topVC.view.bounds.midX, y: topVC.view.bounds.midY, width: 1, height: 1)
                    }
                    topVC.present(ac, animated: true)
                }
                #endif
            },
            onDismiss: { dismiss() }
        )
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
    @State private var showAllStarred = false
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
                    if !filteredRecent.isEmpty || loading {
                        usageGridCard(
                            title: "最近使用",
                            items: showAllRecent ? filteredRecent : Array(filteredRecent.prefix(8)),
                            totalCount: filteredRecent.count,
                            expanded: $showAllRecent,
                            emptyLoading: loading && recent.isEmpty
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

                Button {
                    activeLaunch = MiniProgramLaunchInfo(
                        appId: "wx_litetalk_demo",
                        username: "gh_litetalk_demo@app",
                        pagePath: "pages/index/index?from=settings",
                        query: ["from": "settings"],
                        scene: MiniProgramScene.discoveryRecent.rawValue,
                        version: 1,
                        title: "LiteTalk 小程序演示",
                        sourceDisplayName: "内置运行时",
                        accountUsername: workspace?.account,
                        accountDisplayName: workspace?.accountDisplayName,
                        isBuiltInDemo: true
                    )
                } label: {
                    HStack(spacing: 12) {
                        MiniProgramAppIconView(iconUrl: nil, fallbackName: "演", size: 40)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("内置跨平台演示小程序")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.primary)
                            Text("WXML / WXSS / JSBridge 本地运行时测试")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Image(systemName: "play.circle.fill")
                            .font(.title3)
                            .foregroundStyle(.tint)
                    }
                    .padding(14)
                    .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                }
                .buttonStyle(.plain)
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
        .onChange(of: activeLaunch) { _, current in
            if current == nil {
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
        emptyLoading: Bool
    ) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(title)
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
                Spacer()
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
                        usageGridItem(item)
                    }
                }
            }
        }
        .padding(16)
        .background(adaptiveCardBg, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    @ViewBuilder
    private func usageGridItem(_ item: MiniProgramUsageItem) -> some View {
        Button {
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
        }
        .buttonStyle(.plain)
        .contextMenu {
            if !item.username.isEmpty {
                Button {
                    Task { await toggleStar(item) }
                } label: {
                    Label(item.isStar ? "取消常用" : "添加到常用", systemImage: item.isStar ? "star.slash" : "star")
                }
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
        }
    }

    private func removeRecent(_ item: MiniProgramUsageItem) async {
        guard let workspace, !item.username.isEmpty else { return }
        let payload = "{\"username\":\"\(item.username)\",\"versionType\":\(item.versionType),\"recordType\":1,\"isDelete\":true}"
        let res = await workspace.invokeMiniProgramBridge(sessionId: "", method: "updateUsageRecord", paramsJSON: payload)
        if res.ok {
            recent.removeAll { $0.id == item.id }
            workspace.miniProgramLocalLaunchTimes.removeValue(forKey: "\(workspace.account)|\(item.id)")
            if var cached = workspace.miniProgramUsageCache, cached.account == workspace.account {
                cached.recent.removeAll { $0.id == item.id }
                workspace.miniProgramUsageCache = cached
            }
        }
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
            workspace.miniProgramUsageCache = (workspace.account, starred, recent)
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
