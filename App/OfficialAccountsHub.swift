import ChatCore
import SwiftUI

// MARK: - 服务号 / 订阅号 / 搜索关注

enum OfficialAccountHubMode: Int, CaseIterable, Identifiable {
    case service = 0, subscription = 1, search = 2
    var id: Int { rawValue }
    var title: String {
        switch self {
        case .service: AppLanguage.text("服务号")
        case .subscription: AppLanguage.text("订阅号")
        case .search: AppLanguage.text("搜索关注")
        }
    }
}

@MainActor
struct OfficialAccountsHubPanel: View {
    let store: DemoStore?
    let workspace: NativeWorkspace?
    var initialMode: OfficialAccountHubMode = .service

    @State private var mode: OfficialAccountHubMode = .service
    @State private var query = ""
    @State private var results: [GlobalSearchResultPayload] = []
    @State private var searching = false
    @State private var loadingMore = false
    @State private var hasMore = false
    @State private var nextOffset: UInt32 = 0
    @State private var submitted = false
    @State private var errorMessage: String?
    @State private var followed: Set<String> = []
    @State private var busy: Set<String> = []
    @State private var openURL: URL?
    @State private var initialized = false

    private var trimmed: String { query.trimmingCharacters(in: .whitespacesAndNewlines) }

    private var serviceAccounts: [Chat] {
        guard let store else { return [] }
        let service = store.categorizedDirectory(trimmed)[.service] ?? []
        let extra = store.chats.filter {
            $0.id.hasPrefix("gh_") && !store.isContactRemoved($0.id)
                && store.snapshot.directory?.contacts[$0.id]?.businessKind == .service
                && (trimmed.isEmpty || store.currentTitle($0).localizedStandardContains(trimmed))
        }
        return merge(service, extra)
    }

    private var subscriptionAccounts: [Chat] {
        guard let store else { return [] }
        let official = store.categorizedDirectory(trimmed)[.official] ?? []
        let serviceIDs = Set(serviceAccounts.map(\.id))
        let extra = store.chats.filter {
            $0.id.hasPrefix("gh_") && !store.isContactRemoved($0.id) && !serviceIDs.contains($0.id)
                && (trimmed.isEmpty || store.currentTitle($0).localizedStandardContains(trimmed))
        }
        return merge(official, extra).filter { !serviceIDs.contains($0.id) }
    }

    private func merge(_ a: [Chat], _ b: [Chat]) -> [Chat] {
        var seen = Set<String>()
        return (a + b).filter { seen.insert($0.id).inserted }
    }

    var body: some View {
        VStack(spacing: 0) {
            Picker(AppLanguage.text("视图"), selection: $mode) {
                ForEach(OfficialAccountHubMode.allCases) { Text($0.title).tag($0) }
            }
            .pickerStyle(.segmented)
            .padding(.horizontal)
            .padding(.vertical, 8)

            List {
                switch mode {
                case .service: accountRows(serviceAccounts, emptyTitle: AppLanguage.text("暂无服务号"))
                case .subscription: accountRows(subscriptionAccounts, emptyTitle: AppLanguage.text("暂无订阅号"))
                case .search: searchRows
                }
            }
            .listStyle(.plain)
            .refreshable {
                await workspace?.refreshDirectory()
            }
        }
        .searchable(text: $query, prompt: AppLanguage.text("搜索服务号、公众号或微信号"))
        .onSubmit(of: .search) {
            mode = .search
            Task { await search(offset: 0) }
        }
        .navigationTitle(mode == .service ? AppLanguage.text("服务号") : AppLanguage.text("服务号与公众号"))
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $openURL) { WeChatWebViewerSheet(initialURL: $0, workspace: workspace) }
        .onAppear {
            if !initialized {
                initialized = true
                mode = initialMode
            }
            workspace?.schedulePeerStatusCheck((serviceAccounts + subscriptionAccounts).map(\.id))
        }
        .onChange(of: mode) { _, newMode in
            if newMode != .search {
                workspace?.schedulePeerStatusCheck((serviceAccounts + subscriptionAccounts).map(\.id))
            }
        }
        .onChange(of: query) { _, _ in
            if mode == .search { submitted = false }
        }
    }

    @ViewBuilder
    private func accountRows(_ accounts: [Chat], emptyTitle: String) -> some View {
        if accounts.isEmpty {
            ContentUnavailableView(emptyTitle, systemImage: "newspaper",
                                   description: Text(AppLanguage.text("可在「搜索关注」中查找并关注。")))
                .listRowSeparator(.hidden)
        } else {
            let listing = store?.conversationListing("", categories: [])
            ForEach(accounts, id: \.id) { chat in
                let latest = listing?.latest[chat.id]
                NavigationLink {
                    OfficialAccountProfileView(bizUsername: chat.id,
                                               displayTitle: store?.currentTitle(chat) ?? chat.title,
                                               workspace: workspace, store: store)
                } label: {
                    HStack(spacing: 12) {
                        if let store { Avatar(chat: chat, size: 44, store: store, workspace: workspace) }
                        VStack(alignment: .leading, spacing: 3) {
                            HStack {
                                Text(store?.currentTitle(chat) ?? chat.title).font(.body)
                                Spacer()
                                if let latest {
                                    Text(latest.date, format: .dateTime.month().day())
                                        .font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            if let body = latest?.body, !body.isEmpty {
                                Text(body).font(.subheadline).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
        }
    }

    @ViewBuilder
    private var searchRows: some View {
        if searching {
            HStack(spacing: 10) {
                ProgressView()
                Text(AppLanguage.text("正在搜索…")).foregroundStyle(.secondary)
            }
        }
        if results.isEmpty, !searching {
            ContentUnavailableView(
                submitted ? AppLanguage.text("未找到相关账号") : AppLanguage.text("搜索服务号与公众号"),
                systemImage: "magnifyingglass",
                description: Text(errorMessage ?? AppLanguage.text("输入名称或微信号，点击键盘上的搜索。"))
            )
            .listRowSeparator(.hidden)
        }
        ForEach(results) { item in
            searchRow(item)
        }
        if hasMore {
            Button {
                Task { await search(offset: nextOffset) }
            } label: {
                HStack {
                    Spacer()
                    if loadingMore { ProgressView() }
                    else { Text(AppLanguage.text("加载更多")).font(.subheadline.weight(.medium)).foregroundStyle(.green) }
                    Spacer()
                }
            }
            .disabled(loadingMore)
        }
    }

    @ViewBuilder
    private func searchRow(_ item: GlobalSearchResultPayload) -> some View {
        let biz = item.bizUsername ?? ""
        let isFollowed = followed.contains(biz)
            || (store?.snapshot.directory?.contacts[biz] != nil && !biz.isEmpty
                && !(store?.isContactRemoved(biz) ?? false))
        HStack(spacing: 12) {
            if !biz.isEmpty {
                NavigationLink {
                    OfficialAccountProfileView(bizUsername: biz, displayTitle: item.title,
                                               workspace: workspace, store: store)
                } label: {
                    resultLabel(item)
                }
            } else {
                Button {
                    if let url = URL(string: item.url), item.url.hasPrefix("http") { openURL = url }
                } label: { resultLabel(item) }
                .buttonStyle(.plain)
            }
            if !biz.isEmpty {
                if busy.contains(biz) {
                    ProgressView()
                } else if isFollowed {
                    Text(AppLanguage.text("已关注")).font(.footnote).foregroundStyle(.secondary)
                } else {
                    Button(AppLanguage.text("关注")) { Task { await follow(biz) } }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.small)
                        .tint(Color(red: 0.03, green: 0.76, blue: 0.38))
                }
            }
        }
    }

    private func resultLabel(_ item: GlobalSearchResultPayload) -> some View {
        HStack(spacing: 12) {
            AsyncImage(url: item.iconUrl.flatMap(URL.init(string:))) { phase in
                if let image = phase.image { image.resizable().scaledToFill() }
                else { Image(systemName: "newspaper.fill").foregroundStyle(.secondary) }
            }
            .frame(width: 44, height: 44)
            .background(Color(.tertiarySystemFill))
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
            VStack(alignment: .leading, spacing: 3) {
                Text(verbatim: item.title).font(.body).lineLimit(1)
                if !item.summary.isEmpty {
                    Text(verbatim: item.summary).font(.footnote).foregroundStyle(.secondary).lineLimit(2)
                }
                if !item.source.isEmpty {
                    Text(verbatim: item.source).font(.caption).foregroundStyle(.teal).lineLimit(1)
                }
            }
        }
    }

    private func search(offset: UInt32) async {
        guard !trimmed.isEmpty else { return }
        guard let workspace, workspace.phase == .connected else {
            errorMessage = AppLanguage.text("连接微信账号后可搜索。")
            return
        }
        submitted = true
        errorMessage = nil
        if offset == 0 { searching = true } else { loadingMore = true }
        defer { searching = false; loadingMore = false }
        switch await workspace.callMobileFeature("biz_search", params: ["query": trimmed, "offset": offset]) {
        case .success(let reply):
            let items = reply.webSearch?.items ?? []
            if offset == 0 { results = items }
            else { for item in items where !results.contains(where: { $0.id == item.id }) { results.append(item) } }
            hasMore = reply.webSearch?.hasMore ?? false
            nextOffset = reply.webSearch?.nextOffset ?? offset + 10
        case .failure(let error):
            if offset == 0 { results = [] }
            errorMessage = error.message
        }
    }

    private func follow(_ biz: String) async {
        guard let workspace, workspace.phase == .connected else { return }
        busy.insert(biz)
        defer { busy.remove(biz) }
        switch await workspace.callMobileFeature("biz_follow", params: ["biz_username": biz, "follow": true]) {
        case .success(let reply):
            if reply.bizFollow?.isSubscribed ?? true { followed.insert(biz) }
            await workspace.refreshDirectory()
        case .failure(let error):
            errorMessage = error.message
        }
    }
}
