import AVFoundation
import SwiftUI
import UIKit

private enum TopStoryTab: String, CaseIterable, Identifiable {
    case friends
    case recommend
    case bizRecommend
    case video

    var id: String { rawValue }

    var title: String.LocalizationValue {
        switch self {
        case .friends: return "朋友"
        case .recommend: return "推荐"
        case .bizRecommend: return "精选公众号"
        case .video: return "视频"
        }
    }

    var rpcOp: String {
        switch self {
        case .friends: return "friends"
        case .recommend: return "recommend"
        case .bizRecommend: return "biz_recommend"
        case .video: return "video"
        }
    }

    var emptyTitle: String.LocalizationValue {
        switch self {
        case .friends: return "暂无朋友在看内容"
        case .recommend: return "暂无热点推荐"
        case .bizRecommend: return "暂无精选公众号推荐"
        case .video: return "暂无推荐视频"
        }
    }
}

private struct TopStoryWebSelection: Identifiable {
    let id: String
    let url: URL
    let title: String
}

private struct TopStoryVideoSelection: Identifiable {
    let id: String
    let itemId: String
    let feed: FinderFeedPayload
}

@MainActor
struct TopStoryHubPanel: View {
    let workspace: NativeWorkspace?
    var store: DemoStore? = nil

    private static let watchLaterKey = "xm.topstory.watchLater.v1"
    private static let myWowKey = "xm.topstory.myWow.v1"
    private let accentGold = Color(red: 0.94, green: 0.67, blue: 0.13)
    private let wechatGreen = Color(red: 0.03, green: 0.76, blue: 0.38)

    @State private var selectedTab: TopStoryTab = .friends
    @State private var videoImmersiveMode = true
    @State private var itemsByTab: [TopStoryTab: [TopStoryItemPayload]] = [:]
    @State private var offsetByTab: [TopStoryTab: UInt32] = [:]
    @State private var bufferByTab: [TopStoryTab: String] = [:]
    @State private var hasMoreByTab: [TopStoryTab: Bool] = [:]
    @State private var loadingTabs: Set<TopStoryTab> = []
    @State private var loadingMore = false
    @State private var errorByTab: [TopStoryTab: String] = [:]
    @State private var tabTask: Task<Void, Never>? = nil

    @State private var activeWeb: TopStoryWebSelection?
    @State private var activeVideo: TopStoryVideoSelection?
    @State private var commentTarget: TopStoryItemPayload?
    @State private var showSearchSheet = false
    @State private var showWatchLaterSheet = false
    @State private var showProfileCenter = false
    @State private var toastMessage: String?

    @State private var watchLaterItems: [TopStoryItemPayload] = Self.loadStoredItems(forKey: Self.watchLaterKey)
    @State private var myWowItems: [TopStoryItemPayload] = Self.loadStoredItems(forKey: Self.myWowKey)

    private var currentItems: [TopStoryItemPayload] {
        itemsByTab[selectedTab] ?? []
    }

    var body: some View {
        VStack(spacing: 0) {
            topStoryTabHeader
            Divider().opacity(0.6)

            if let toastMessage {
                HStack(spacing: 6) {
                    Image(systemName: "checkmark.circle.fill")
                        .foregroundStyle(wechatGreen)
                    Text(toastMessage)
                        .font(.caption.weight(.medium))
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(Color(.secondarySystemGroupedBackground), in: Capsule())
                .padding(.top, 8)
                .transition(.opacity)
            }

            if let err = errorByTab[selectedTab], currentItems.isEmpty {
                VStack(spacing: 14) {
                    ContentUnavailableView(
                        AppLanguage.text(selectedTab.emptyTitle),
                        systemImage: "sparkles",
                        description: Text(err)
                    )
                    Button(AppLanguage.text("重新加载")) {
                        Task { await loadTab(selectedTab, reset: true) }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(wechatGreen)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if loadingTabs.contains(selectedTab) && currentItems.isEmpty {
                VStack(spacing: 12) {
                    ProgressView()
                    Text(AppLanguage.text("正在加载看一看…"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if currentItems.isEmpty {
                VStack(spacing: 14) {
                    ContentUnavailableView(
                        AppLanguage.text(selectedTab.emptyTitle),
                        systemImage: selectedTab == .video ? "play.rectangle" : "sparkles",
                        description: Text(AppLanguage.text("下拉刷新或切换频道查看朋友在看与热点推荐。"))
                    )
                    Button(AppLanguage.text("刷新内容")) {
                        Task { await loadTab(selectedTab, reset: true) }
                    }
                    .buttonStyle(.bordered)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if selectedTab == .video && videoImmersiveMode {
                TopStoryImmersiveVideoFeedView(
                    items: currentItems,
                    workspace: workspace,
                    accentGold: accentGold,
                    wechatGreen: wechatGreen,
                    isWatchLater: { isWatchLater($0) },
                    onToggleWow: { item in Task { await toggleWow(item) } },
                    onOpenComment: { item in commentTarget = item },
                    onToggleWatchLater: { toggleWatchLater($0) },
                    onOpenDetail: { openItem($0) },
                    onLoadMore: {
                        if hasMoreByTab[.video] == true && !loadingMore {
                            Task { await loadTab(.video, reset: false) }
                        }
                    }
                )
            } else {
                ScrollView {
                    LazyVStack(spacing: 10) {
                        if let err = errorByTab[selectedTab] {
                            Text(err)
                                .font(.caption)
                                .foregroundStyle(.orange)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.horizontal)
                        }

                        ForEach(currentItems) { item in
                            TopStoryCardView(
                                item: item,
                                isWatchLater: isWatchLater(item),
                                accentGold: accentGold,
                                wechatGreen: wechatGreen,
                                onOpen: { openItem(item) },
                                onToggleWow: { Task { await toggleWow(item) } },
                                onOpenComment: { commentTarget = item },
                                onToggleWatchLater: { toggleWatchLater(item) },
                                onDislike: { Task { await dislikeItem(item) } }
                            )
                            .padding(.horizontal, 12)
                        }

                        if hasMoreByTab[selectedTab] == true {
                            Button {
                                Task { await loadTab(selectedTab, reset: false) }
                            } label: {
                                HStack(spacing: 8) {
                                    if loadingMore {
                                        ProgressView().controlSize(.small)
                                    }
                                    Text(AppLanguage.text(loadingMore ? "加载中…" : "加载更多"))
                                        .font(.subheadline.weight(.medium))
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                                .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
                            }
                            .buttonStyle(.plain)
                            .disabled(loadingMore)
                            .padding(.horizontal, 12)
                            .padding(.bottom, 12)
                        }
                    }
                    .padding(.vertical, 10)
                }
                .background(Color(.systemGroupedBackground))
                .refreshable {
                    await loadTab(selectedTab, reset: true)
                }
            }
        }
        .navigationTitle(AppLanguage.text("看一看"))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                if selectedTab == .video {
                    Button {
                        withAnimation(.easeInOut(duration: 0.2)) {
                            videoImmersiveMode.toggle()
                        }
                    } label: {
                        Image(systemName: videoImmersiveMode ? "list.bullet.rectangle" : "rectangle.portrait.on.rectangle.portrait.angled")
                    }
                    .accessibilityLabel(AppLanguage.text(videoImmersiveMode ? "切换列表视图" : "切换沉浸播放"))
                }

                Button {
                    showProfileCenter = true
                } label: {
                    Image(systemName: "person.crop.circle")
                }
                .accessibilityLabel(AppLanguage.text("看一看个人中心"))

                Button {
                    showWatchLaterSheet = true
                } label: {
                    ZStack(alignment: .topTrailing) {
                        Image(systemName: watchLaterItems.isEmpty ? "bookmark" : "bookmark.fill")
                            .foregroundStyle(watchLaterItems.isEmpty ? Color.primary : accentGold)
                        if !watchLaterItems.isEmpty {
                            Text("\(min(watchLaterItems.count, 99))")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(accentGold, in: Capsule())
                                .offset(x: 7, y: -5)
                        }
                    }
                }
                .accessibilityLabel(AppLanguage.text("稍后看"))

                Button {
                    showSearchSheet = true
                } label: {
                    Image(systemName: "magnifyingglass")
                }
                .accessibilityLabel(AppLanguage.text("搜索"))
            }
        }
        .task {
            if currentItems.isEmpty {
                await loadTab(selectedTab, reset: true)
            }
        }
        .onChange(of: selectedTab) { _, next in
            tabTask?.cancel()
            tabTask = Task {
                if (itemsByTab[next] ?? []).isEmpty {
                    await loadTab(next, reset: true)
                }
            }
        }
        .onDisappear {
            tabTask?.cancel()
        }
        .sheet(item: $activeWeb) { sel in
            WeChatWebViewerSheet(
                initialURL: sel.url,
                workspace: workspace,
                initialTitle: sel.title,
                prefersReader: true
            )
        }
        .sheet(item: $activeVideo) { sel in
            FinderVideoDetailSheet(
                feed: sel.feed,
                workspace: workspace,
                initialLiked: sel.feed.likedByMe ?? false,
                initialFaved: sel.feed.favByMe ?? false,
                onLikeChanged: { liked in
                    updateVideoFlags(itemId: sel.itemId, liked: liked, faved: nil)
                },
                onFavChanged: { faved in
                    updateVideoFlags(itemId: sel.itemId, liked: nil, faved: faved)
                }
            )
        }
        .sheet(item: $commentTarget) { item in
            TopStoryCommentSheet(
                item: item,
                workspace: workspace,
                wechatGreen: wechatGreen,
                onCommentCountChanged: { delta in
                    mutateItem(item.id) { cur in
                        if delta >= 0 {
                            cur.commentCount += UInt32(delta)
                        } else if cur.commentCount > 0 {
                            cur.commentCount -= 1
                        }
                    }
                }
            )
            .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showSearchSheet) {
            NavigationStack {
                GlobalWebSearchPanel(workspace: workspace, store: store)
            }
        }
        .sheet(isPresented: $showWatchLaterSheet) {
            TopStoryWatchLaterSheet(
                items: $watchLaterItems,
                onOpen: { item in
                    showWatchLaterSheet = false
                    openItem(item)
                },
                onDelete: { id in
                    watchLaterItems.removeAll { $0.id == id }
                    Self.saveStoredItems(watchLaterItems, forKey: Self.watchLaterKey)
                }
            )
        }
        .sheet(isPresented: $showProfileCenter) {
            TopStoryProfileCenterSheet(
                myWowItems: $myWowItems,
                watchLaterItems: $watchLaterItems,
                workspace: workspace,
                store: store,
                accentGold: accentGold,
                wechatGreen: wechatGreen,
                onOpen: { item in
                    showProfileCenter = false
                    openItem(item)
                },
                onDeleteWow: { id in
                    myWowItems.removeAll { $0.id == id }
                    Self.saveStoredItems(myWowItems, forKey: Self.myWowKey)
                },
                onDeleteWatchLater: { id in
                    watchLaterItems.removeAll { $0.id == id }
                    Self.saveStoredItems(watchLaterItems, forKey: Self.watchLaterKey)
                }
            )
        }
    }

    private var topStoryTabHeader: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 4) {
                ForEach(TopStoryTab.allCases) { tab in
                    let active = selectedTab == tab
                    Button {
                        selectedTab = tab
                    } label: {
                        VStack(spacing: 5) {
                            HStack(spacing: 4) {
                                Text(AppLanguage.text(tab.title))
                                    .font(active ? .body.weight(.semibold) : .subheadline)
                                    .foregroundStyle(active ? .primary : .secondary)
                                if tab == .friends {
                                    Image(systemName: "heart.fill")
                                        .font(.caption2)
                                        .foregroundStyle(active ? accentGold : .secondary.opacity(0.6))
                                }
                            }
                            Capsule()
                                .fill(active ? accentGold : .clear)
                                .frame(width: 24, height: 3)
                        }
                        .padding(.horizontal, 12)
                        .frame(minHeight: 42)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
        }
        .background(Color(.systemBackground))
    }

    private func loadTab(_ tab: TopStoryTab, reset: Bool) async {
        guard let workspace, workspace.phase == .connected else {
            errorByTab[tab] = String(localized: "连接微信账号后可浏览看一看内容。")
            return
        }
        if reset {
            loadingTabs.insert(tab)
            errorByTab.removeValue(forKey: tab)
        } else {
            guard !loadingMore else { return }
            loadingMore = true
        }
        defer {
            if reset {
                loadingTabs.remove(tab)
            } else {
                loadingMore = false
            }
        }

        var params: [String: Any] = [
            "op": tab.rpcOp,
            "offset": reset ? 0 : (offsetByTab[tab] ?? 0),
        ]
        if !reset, let buf = bufferByTab[tab], !buf.isEmpty {
            params["last_buffer_base64"] = buf
        }

        switch await workspace.callMobileFeature("topstory_action", params: params) {
        case .success(let reply):
            guard let top = reply.topStory else { return }
            if reset {
                itemsByTab[tab] = top.items
            } else {
                var existing = itemsByTab[tab] ?? []
                let seen = Set(existing.map(\.id))
                for item in top.items where !seen.contains(item.id) {
                    existing.append(item)
                }
                itemsByTab[tab] = existing
            }
            offsetByTab[tab] = top.nextOffset
            if let buf = top.lastBufferBase64, !buf.isEmpty {
                bufferByTab[tab] = buf
            } else if reset {
                bufferByTab.removeValue(forKey: tab)
            }
            hasMoreByTab[tab] = top.hasMore
        case .failure(let err):
            errorByTab[tab] = err.message
        }
    }

    private func openItem(_ item: TopStoryItemPayload) {
        if let feed = item.finderFeed {
            activeVideo = TopStoryVideoSelection(id: feed.id, itemId: item.id, feed: feed)
            return
        }
        let rawURL = item.url.trimmingCharacters(in: .whitespacesAndNewlines)
        if let url = URL(string: rawURL),
           let scheme = url.scheme?.lowercased(),
           scheme == "http" || scheme == "https" {
            activeWeb = TopStoryWebSelection(
                id: item.id,
                url: url,
                title: item.title.isEmpty ? item.source : item.title
            )
        } else {
            showToast(String(localized: "暂无可打开的链接"))
        }
    }

    private func toggleWow(_ item: TopStoryItemPayload) async {
        guard let workspace, workspace.phase == .connected else {
            showToast(String(localized: "未连接微信账号"))
            return
        }
        let docId = item.docId.isEmpty ? item.url : item.docId
        var params: [String: Any] = [
            "op": "wow",
            "doc_id": docId,
            "doc_url": item.url,
            "title": item.title,
        ]
        if let buf = item.objectBuffer, !buf.isEmpty {
            params["object_buffer"] = buf
        }
        switch await workspace.callMobileFeature("topstory_action", params: params) {
        case .success(let reply):
            var becameWow = false
            var snapshotCopy = item
            mutateItem(item.id) { cur in
                let nextWow = !cur.isWow
                cur.isWow = nextWow
                becameWow = nextWow
                if nextWow {
                    cur.wowCount += 1
                } else if cur.wowCount > 0 {
                    cur.wowCount -= 1
                }
                snapshotCopy = cur
            }
            if becameWow {
                myWowItems.removeAll { $0.id == item.id }
                myWowItems.insert(snapshotCopy, at: 0)
                if myWowItems.count > 100 {
                    myWowItems = Array(myWowItems.prefix(100))
                }
            } else {
                myWowItems.removeAll { $0.id == item.id }
            }
            Self.saveStoredItems(myWowItems, forKey: Self.myWowKey)
            showToast(reply.topStory?.message ?? String(localized: "已更新「在看」"))
        case .failure(let err):
            showToast(err.message)
        }
    }

    private func dislikeItem(_ item: TopStoryItemPayload) async {
        for tab in TopStoryTab.allCases {
            itemsByTab[tab]?.removeAll { $0.id == item.id }
        }
        guard let workspace, workspace.phase == .connected else { return }
        let docId = item.docId.isEmpty ? item.url : item.docId
        _ = await workspace.callMobileFeature("topstory_action", params: [
            "op": "dislike",
            "doc_id": docId,
        ])
        showToast(String(localized: "已减少此类推荐"))
    }

    private func mutateItem(_ id: String, _ transform: (inout TopStoryItemPayload) -> Void) {
        for tab in TopStoryTab.allCases {
            guard var list = itemsByTab[tab],
                  let idx = list.firstIndex(where: { $0.id == id }) else { continue }
            var copy = list[idx]
            transform(&copy)
            list[idx] = copy
            itemsByTab[tab] = list
        }
    }

    private func updateVideoFlags(itemId: String, liked: Bool?, faved: Bool?) {
        mutateItem(itemId) { cur in
            if var f = cur.finderFeed {
                if let liked { f.likedByMe = liked }
                if let faved { f.favByMe = faved }
                cur.finderFeed = f
            }
        }
    }

    private func isWatchLater(_ item: TopStoryItemPayload) -> Bool {
        watchLaterItems.contains { $0.id == item.id }
    }

    private func toggleWatchLater(_ item: TopStoryItemPayload) {
        if isWatchLater(item) {
            watchLaterItems.removeAll { $0.id == item.id }
            showToast(String(localized: "已移出稍后看"))
        } else {
            watchLaterItems.insert(item, at: 0)
            showToast(String(localized: "已加入稍后看"))
        }
        Self.saveStoredItems(watchLaterItems, forKey: Self.watchLaterKey)
    }

    private func showToast(_ msg: String) {
        withAnimation { toastMessage = msg }
        Task {
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            if toastMessage == msg {
                withAnimation { toastMessage = nil }
            }
        }
    }

    private static func loadStoredItems(forKey key: String) -> [TopStoryItemPayload] {
        guard let data = UserDefaults.standard.data(forKey: key),
              let items = try? JSONDecoder().decode([TopStoryItemPayload].self, from: data) else {
            return []
        }
        return items
    }

    private static func saveStoredItems(_ items: [TopStoryItemPayload], forKey key: String) {
        if let data = try? JSONEncoder().encode(items) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: - 「视频」Tab 沉浸式上下滑全屏播放流

@MainActor
private struct TopStoryImmersiveVideoFeedView: View {
    let items: [TopStoryItemPayload]
    let workspace: NativeWorkspace?
    let accentGold: Color
    let wechatGreen: Color
    let isWatchLater: (TopStoryItemPayload) -> Bool
    let onToggleWow: (TopStoryItemPayload) -> Void
    let onOpenComment: (TopStoryItemPayload) -> Void
    let onToggleWatchLater: (TopStoryItemPayload) -> Void
    let onOpenDetail: (TopStoryItemPayload) -> Void
    let onLoadMore: () -> Void

    @State private var activeItemID: String?

    var body: some View {
        GeometryReader { geo in
            ScrollView(.vertical) {
                LazyVStack(spacing: 0) {
                    ForEach(items) { item in
                        TopStoryImmersiveVideoPage(
                            item: item,
                            isActive: activeItemID == item.id || (activeItemID == nil && items.first?.id == item.id),
                            workspace: workspace,
                            accentGold: accentGold,
                            wechatGreen: wechatGreen,
                            watchLater: isWatchLater(item),
                            onToggleWow: { onToggleWow(item) },
                            onOpenComment: { onOpenComment(item) },
                            onToggleWatchLater: { onToggleWatchLater(item) },
                            onOpenDetail: { onOpenDetail(item) }
                        )
                        .frame(width: geo.size.width, height: geo.size.height)
                        .id(item.id)
                        .onAppear {
                            if item.id == items.last?.id {
                                onLoadMore()
                            }
                        }
                    }
                }
                .scrollTargetLayout()
            }
            .scrollTargetBehavior(.paging)
            .scrollIndicators(.hidden)
            .scrollPosition(id: $activeItemID)
            .background(Color.black)
        }
        .onAppear {
            if activeItemID == nil {
                activeItemID = items.first?.id
            }
        }
        .onChange(of: items.count) { _, _ in
            if activeItemID == nil {
                activeItemID = items.first?.id
            }
        }
    }
}

@MainActor
private struct TopStoryImmersiveVideoPage: View {
    let item: TopStoryItemPayload
    let isActive: Bool
    let workspace: NativeWorkspace?
    let accentGold: Color
    let wechatGreen: Color
    let watchLater: Bool
    let onToggleWow: () -> Void
    let onOpenComment: () -> Void
    let onToggleWatchLater: () -> Void
    let onOpenDetail: () -> Void

    @State private var player: AVPlayer?
    @State private var streamLoader: FinderVideoStreamLoader?
    @State private var isViewVisible = false
    @State private var prepareGeneration = UUID()
    @State private var isPlaying = false
    @State private var loading = false
    @State private var errorText: String?

    private var coverURL: String? {
        item.finderFeed?.coverUrl ?? item.thumbUrls?.first
    }

    var body: some View {
        ZStack {
            Color.black

            if let player {
                TopStoryPlayerLayerView(player: player)
                    .contentShape(Rectangle())
                    .onTapGesture {
                        if isPlaying {
                            player.pause()
                            isPlaying = false
                        } else {
                            player.play()
                            isPlaying = true
                        }
                    }
            } else if let coverURL, let url = URL(string: coverURL) {
                AsyncImage(url: url) { phase in
                    if let img = phase.image {
                        img.resizable().scaledToFit()
                    }
                }
                .contentShape(Rectangle())
                .onTapGesture {
                    Task { await prepareAndPlayIfNeeded() }
                }
            }

            if loading {
                ProgressView()
                    .tint(.white)
                    .scaleEffect(1.2)
            } else if player != nil && !isPlaying {
                Image(systemName: "play.circle.fill")
                    .font(.system(size: 54))
                    .foregroundStyle(.white.opacity(0.88))
                    .allowsHitTesting(false)
            } else if let errorText, player == nil {
                VStack(spacing: 10) {
                    Text(errorText)
                        .font(.caption)
                        .foregroundStyle(.white.opacity(0.9))
                        .multilineTextAlignment(.center)
                    HStack(spacing: 10) {
                        Button(AppLanguage.text("重试")) {
                            Task { await prepareAndPlayIfNeeded() }
                        }
                        .buttonStyle(.bordered)
                        .tint(.white)

                        Button(AppLanguage.text("打开详情页播放")) {
                            onOpenDetail()
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(wechatGreen)
                    }
                }
                .padding()
                .background(.black.opacity(0.65), in: RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal, 24)
            }

            VStack {
                Spacer()
                HStack(alignment: .bottom, spacing: 12) {
                    VStack(alignment: .leading, spacing: 6) {
                        HStack(spacing: 8) {
                            if let avatar = item.sourceAvatar, let u = URL(string: avatar) {
                                AsyncImage(url: u) { phase in
                                    if let img = phase.image {
                                        img.resizable().scaledToFill()
                                    } else {
                                        Circle().fill(.white.opacity(0.25))
                                    }
                                }
                                .frame(width: 28, height: 28)
                                .clipShape(Circle())
                            }
                            Text("@\(item.source)")
                                .font(.subheadline.weight(.semibold))
                                .foregroundStyle(.white)
                        }
                        if !item.title.isEmpty {
                            Text(item.title)
                                .font(.subheadline)
                                .foregroundStyle(.white.opacity(0.94))
                                .lineLimit(3)
                        }
                    }

                    Spacer()

                    VStack(spacing: 18) {
                        Button(action: onToggleWow) {
                            VStack(spacing: 3) {
                                Image(systemName: item.isWow ? "sparkles.rectangle.stack.fill" : "sparkles")
                                    .font(.title2)
                                    .foregroundStyle(item.isWow ? accentGold : .white)
                                Text(item.wowCount > 0 ? "\(item.wowCount)" : AppLanguage.text("在看"))
                                    .font(.caption2)
                                    .foregroundStyle(.white)
                            }
                        }

                        Button(action: onOpenComment) {
                            VStack(spacing: 3) {
                                Image(systemName: "bubble.right.fill")
                                    .font(.title2)
                                    .foregroundStyle(.white)
                                Text(item.commentCount > 0 ? "\(item.commentCount)" : AppLanguage.text("评论"))
                                    .font(.caption2)
                                    .foregroundStyle(.white)
                            }
                        }

                        Button(action: onToggleWatchLater) {
                            VStack(spacing: 3) {
                                Image(systemName: watchLater ? "bookmark.fill" : "bookmark")
                                    .font(.title2)
                                    .foregroundStyle(watchLater ? wechatGreen : .white)
                                Text(AppLanguage.text("稍后看"))
                                    .font(.caption2)
                                    .foregroundStyle(.white)
                            }
                        }

                        Button(action: onOpenDetail) {
                            VStack(spacing: 3) {
                                Image(systemName: "arrow.up.left.and.arrow.down.right")
                                    .font(.title3)
                                    .foregroundStyle(.white)
                                Text(AppLanguage.text("详情"))
                                    .font(.caption2)
                                    .foregroundStyle(.white)
                            }
                        }
                    }
                    .padding(.bottom, 6)
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 22)
                .background(
                    LinearGradient(
                        colors: [.clear, .black.opacity(0.65)],
                        startPoint: .top,
                        endPoint: .bottom
                    )
                )
            }
        }
        .onAppear {
            isViewVisible = true
        }
        .task(id: isActive) {
            isViewVisible = true
            if isActive {
                await prepareAndPlayIfNeeded()
            } else {
                prepareGeneration = UUID()
                player?.pause()
                isPlaying = false
            }
        }
        .onDisappear {
            isViewVisible = false
            prepareGeneration = UUID()
            player?.pause()
            player = nil
            streamLoader?.invalidate()
            streamLoader = nil
            isPlaying = false
        }
    }

    private func prepareAndPlayIfNeeded() async {
        guard isViewVisible else { return }
        if let player {
            if isActive {
                player.play()
                isPlaying = true
            }
            return
        }
        let generation = UUID()
        prepareGeneration = generation
        loading = true
        errorText = nil
        streamLoader?.invalidate()
        streamLoader = nil
        defer {
            if prepareGeneration == generation {
                loading = false
            }
        }

        if let feed = item.finderFeed {
            guard let workspace, workspace.phase == .connected else {
                errorText = String(localized: "未连接微信账号")
                return
            }
            var firstErr: String?
            if let mediaUrl = feed.mediaUrl, !mediaUrl.isEmpty {
                switch await FinderVideoStreamLoader.prepare(
                    workspace: workspace,
                    mediaUrl: mediaUrl,
                    decodeKey: feed.decodeKey ?? ""
                ) {
                case .success(let (p, loader)):
                    guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else {
                        p.pause()
                        loader.invalidate()
                        return
                    }
                    startPlayer(p, loader: loader)
                    return
                case .failure(let err):
                    guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
                    firstErr = err.message
                }
            }
            guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
            if let oid = UInt64(feed.objectId), oid != 0 {
                var detailParams: [String: Any] = [
                    "op": "detail",
                    "object_id": oid,
                    "nonce_id": feed.nonceId,
                ]
                if !feed.username.isEmpty {
                    detailParams["username"] = feed.username
                }
                let detailOutcome = await workspace.callMobileFeature("finder_action", params: detailParams)
                guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
                if case .success(let detailReply) = detailOutcome,
                   let refreshed = detailReply.finder?.feeds.first,
                   let freshUrl = refreshed.mediaUrl, !freshUrl.isEmpty {
                    switch await FinderVideoStreamLoader.prepare(
                        workspace: workspace,
                        mediaUrl: freshUrl,
                        decodeKey: refreshed.decodeKey ?? ""
                    ) {
                    case .success(let (p, loader)):
                        guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else {
                            p.pause()
                            loader.invalidate()
                            return
                        }
                        startPlayer(p, loader: loader)
                        return
                    case .failure(let err):
                        guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
                        errorText = err.message
                        return
                    }
                }
            }
            guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
            if feed.mediaUrl?.isEmpty != false {
                let raw = item.url.trimmingCharacters(in: .whitespacesAndNewlines)
                if let url = URL(string: raw),
                   (raw.lowercased().contains(".mp4") || raw.lowercased().contains(".m3u8")) {
                    startPlayer(with: url)
                    return
                }
            }
            errorText = firstErr ?? String(localized: "视频解密或下载失败")
            return
        }

        guard !Task.isCancelled, isViewVisible, isActive, prepareGeneration == generation else { return }
        let raw = item.url.trimmingCharacters(in: .whitespacesAndNewlines)
        if let url = URL(string: raw),
           (raw.lowercased().contains(".mp4") || raw.lowercased().contains(".m3u8")) {
            startPlayer(with: url)
            return
        }
        errorText = String(localized: "点击打开原视频页面")
    }

    private func startPlayer(_ p: AVPlayer, loader: FinderVideoStreamLoader?) {
        guard isViewVisible else {
            p.pause()
            loader?.invalidate()
            return
        }
        streamLoader?.invalidate()
        streamLoader = loader
        player = p
        if isActive {
            p.play()
            isPlaying = true
        }
    }

    private func startPlayer(with url: URL) {
        startPlayer(AVPlayer(url: url), loader: nil)
    }
}


private struct TopStoryPlayerLayerView: UIViewRepresentable {
    let player: AVPlayer

    func makeUIView(context: Context) -> PlayerContainerView {
        let view = PlayerContainerView()
        view.playerLayer.player = player
        view.playerLayer.videoGravity = .resizeAspect
        return view
    }

    func updateUIView(_ uiView: PlayerContainerView, context: Context) {
        if uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
    }

    final class PlayerContainerView: UIView {
        override static var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
    }
}

// MARK: - 看一看卡片视图

private struct TopStoryCardView: View {
    let item: TopStoryItemPayload
    let isWatchLater: Bool
    let accentGold: Color
    let wechatGreen: Color
    let onOpen: () -> Void
    let onToggleWow: () -> Void
    let onOpenComment: () -> Void
    let onToggleWatchLater: () -> Void
    let onDislike: () -> Void

    private var hasFriendSocial: Bool {
        !(item.friendNames ?? []).isEmpty ||
        !(item.friendAvatars ?? []).isEmpty ||
        !(item.friendComment?.isEmpty ?? true)
    }

    private var isVideoCard: Bool {
        item.finderFeed != nil || item.itemType == "video"
    }

    private var videoCoverURL: String? {
        item.finderFeed?.coverUrl ?? item.thumbUrls?.first
    }

    private var friendHeaderText: String {
        let names = item.friendNames ?? []
        if names.count > 1 {
            return "\(names[0]) 等 \(names.count) 位朋友在看"
        } else if let first = names.first, !first.isEmpty {
            return "\(first) 在看"
        } else {
            return "朋友在看"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            if hasFriendSocial {
                VStack(alignment: .leading, spacing: 6) {
                    HStack(spacing: 8) {
                        if let avatars = item.friendAvatars, !avatars.isEmpty {
                            HStack(spacing: -6) {
                                ForEach(Array(avatars.prefix(3).enumerated()), id: \.offset) { _, urlStr in
                                    AsyncImage(url: URL(string: urlStr)) { phase in
                                        if let img = phase.image {
                                            img.resizable().scaledToFill()
                                        } else {
                                            Circle().fill(accentGold.opacity(0.25))
                                        }
                                    }
                                    .frame(width: 22, height: 22)
                                    .clipShape(Circle())
                                    .overlay(Circle().stroke(Color(.secondarySystemGroupedBackground), lineWidth: 1.5))
                                }
                            }
                        } else {
                            Image(systemName: "person.2.fill")
                                .font(.caption)
                                .foregroundStyle(accentGold)
                        }
                        Text(friendHeaderText)
                            .font(.caption.weight(.medium))
                            .foregroundStyle(.secondary)
                        Spacer()
                    }
                    if let quote = item.friendComment, !quote.isEmpty {
                        Text("“\(quote)”")
                            .font(.caption)
                            .foregroundStyle(.primary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Color(.tertiarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 8))
                    }
                }
            }

            Button(action: onOpen) {
                contentBody
            }
            .buttonStyle(.plain)

            HStack(spacing: 8) {
                if let avatar = item.sourceAvatar, !avatar.isEmpty, let url = URL(string: avatar) {
                    AsyncImage(url: url) { phase in
                        if let img = phase.image {
                            img.resizable().scaledToFill()
                        } else {
                            Circle().fill(Color.secondary.opacity(0.2))
                        }
                    }
                    .frame(width: 16, height: 16)
                    .clipShape(Circle())
                }
                if !item.source.isEmpty {
                    Text(item.source)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                if let tag = item.tagLabel, !tag.isEmpty {
                    Text(tag)
                        .font(.caption2.weight(.medium))
                        .foregroundStyle(accentGold)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(accentGold.opacity(0.12), in: Capsule())
                }
                if let time = item.publishTime, !time.isEmpty {
                    Text(time)
                        .font(.caption2)
                        .foregroundStyle(.tertiary)
                }
                Spacer()
            }

            Divider().opacity(0.45)

            HStack(spacing: 16) {
                Button(action: onToggleWow) {
                    HStack(spacing: 4) {
                        Image(systemName: item.isWow ? "sparkles.rectangle.stack.fill" : "sparkles")
                            .foregroundStyle(item.isWow ? accentGold : .secondary)
                        Text(item.wowCount > 0 ? "\(AppLanguage.text("在看")) \(item.wowCount)" : AppLanguage.text("在看"))
                            .foregroundStyle(item.isWow ? accentGold : .secondary)
                    }
                    .font(.caption.weight(.medium))
                }
                .buttonStyle(.plain)

                Button(action: onOpenComment) {
                    HStack(spacing: 4) {
                        Image(systemName: "bubble.right")
                        Text(item.commentCount > 0 ? "\(item.commentCount)" : AppLanguage.text("评论"))
                    }
                    .font(.caption)
                    .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)

                Button(action: onToggleWatchLater) {
                    HStack(spacing: 4) {
                        Image(systemName: isWatchLater ? "bookmark.fill" : "bookmark")
                            .foregroundStyle(isWatchLater ? wechatGreen : .secondary)
                        Text(AppLanguage.text(isWatchLater ? "已加稍后看" : "稍后看"))
                            .foregroundStyle(isWatchLater ? wechatGreen : .secondary)
                    }
                    .font(.caption)
                }
                .buttonStyle(.plain)

                Spacer()

                Menu {
                    Button(AppLanguage.text("不感兴趣 / 减少推荐"), role: .destructive, action: onDislike)
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.caption)
                        .foregroundStyle(.tertiary)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 4)
                }
            }
        }
        .padding(14)
        .background(Color(.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    @ViewBuilder
    private var contentBody: some View {
        let thumbs = item.thumbUrls ?? []
        if isVideoCard {
            VStack(alignment: .leading, spacing: 8) {
                if !item.title.isEmpty {
                    Text(item.title)
                        .font(.headline)
                        .foregroundStyle(.primary)
                        .multilineTextAlignment(.leading)
                        .lineLimit(2)
                }
                ZStack {
                    if let cover = videoCoverURL, let url = URL(string: cover) {
                        AsyncImage(url: url) { phase in
                            if let img = phase.image {
                                img.resizable().scaledToFill()
                            } else {
                                Color(.tertiarySystemFill)
                            }
                        }
                    } else {
                        Color(.tertiarySystemFill)
                    }
                    Image(systemName: "play.circle.fill")
                        .font(.system(size: 44))
                        .foregroundStyle(.white.opacity(0.92))
                        .shadow(radius: 4)
                    if let secs = item.finderFeed?.durationSecs, secs > 0 {
                        VStack {
                            Spacer()
                            HStack {
                                Spacer()
                                Text(String(format: "%d:%02d", secs / 60, secs % 60))
                                    .font(.caption2.monospacedDigit().weight(.semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 7)
                                    .padding(.vertical, 3)
                                    .background(Color.black.opacity(0.6), in: Capsule())
                                    .padding(8)
                            }
                        }
                    }
                }
                .frame(height: 190)
                .frame(maxWidth: .infinity)
                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
            }
        } else if thumbs.count >= 3 {
            VStack(alignment: .leading, spacing: 8) {
                Text(item.title)
                    .font(.headline)
                    .foregroundStyle(.primary)
                    .multilineTextAlignment(.leading)
                    .lineLimit(2)
                HStack(spacing: 6) {
                    ForEach(Array(thumbs.prefix(3).enumerated()), id: \.offset) { _, tUrl in
                        AsyncImage(url: URL(string: tUrl)) { phase in
                            if let img = phase.image {
                                img.resizable().scaledToFill()
                            } else {
                                Color(.tertiarySystemFill)
                            }
                        }
                        .frame(maxWidth: .infinity)
                        .frame(height: 82)
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                    }
                }
            }
        } else if let firstThumb = thumbs.first, !firstThumb.isEmpty, let thumbURL = URL(string: firstThumb) {
            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 5) {
                    Text(item.title)
                        .font(.headline)
                        .foregroundStyle(.primary)
                        .multilineTextAlignment(.leading)
                        .lineLimit(3)
                    if !item.summary.isEmpty && item.summary != item.title {
                        Text(item.summary)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(2)
                    }
                }
                Spacer(minLength: 4)
                AsyncImage(url: thumbURL) { phase in
                    if let img = phase.image {
                        img.resizable().scaledToFill()
                    } else {
                        Color(.tertiarySystemFill)
                    }
                }
                .frame(width: 108, height: 76)
                .clipShape(RoundedRectangle(cornerRadius: 8))
            }
        } else {
            VStack(alignment: .leading, spacing: 6) {
                Text(item.title)
                    .font(.headline)
                    .foregroundStyle(.primary)
                    .multilineTextAlignment(.leading)
                    .lineLimit(3)
                if !item.summary.isEmpty && item.summary != item.title {
                    Text(item.summary)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

// MARK: - 完整评论列表、点赞、回复、删除

@MainActor
private struct TopStoryCommentSheet: View {
    let item: TopStoryItemPayload
    let workspace: NativeWorkspace?
    let wechatGreen: Color
    let onCommentCountChanged: (Int) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var comments: [TopStoryCommentPayload] = []
    @State private var draft = ""
    @State private var replyTarget: TopStoryCommentPayload?
    @State private var loading = false
    @State private var posting = false
    @State private var errorNotice: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(item.title)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(2)
                    if !item.source.isEmpty {
                        Text(item.source)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal)
                .padding(.vertical, 8)
                Divider()

                List {
                    if loading && comments.isEmpty {
                        ProgressView(AppLanguage.text("正在加载评论…"))
                    } else if comments.isEmpty {
                        ContentUnavailableView(
                            AppLanguage.text("暂无评论"),
                            systemImage: "bubble.left.and.bubble.right",
                            description: Text(AppLanguage.text("抢先发表对这篇文章或朋友在看的看法。"))
                        )
                    } else {
                        ForEach(Array(comments.enumerated()), id: \.element.id) { idx, c in
                            VStack(alignment: .leading, spacing: 6) {
                                HStack(spacing: 8) {
                                    if let avatar = c.avatarUrl, let u = URL(string: avatar) {
                                        AsyncImage(url: u) { phase in
                                            if let img = phase.image {
                                                img.resizable().scaledToFill()
                                            } else {
                                                Circle().fill(Color(.tertiarySystemFill))
                                            }
                                        }
                                        .frame(width: 24, height: 24)
                                        .clipShape(Circle())
                                    }
                                    Text(c.nickname)
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(.secondary)
                                    if let replyTo = c.replyTo, !replyTo.isEmpty {
                                        Text("回复 @\(replyTo)")
                                            .font(.caption2)
                                            .foregroundStyle(wechatGreen)
                                    }
                                    Spacer()
                                }

                                Text(c.content)
                                    .font(.subheadline)

                                HStack(spacing: 16) {
                                    Button {
                                        Task { await toggleLikeComment(index: idx) }
                                    } label: {
                                        HStack(spacing: 3) {
                                            Image(systemName: c.isLiked ? "hand.thumbsup.fill" : "hand.thumbsup")
                                                .foregroundStyle(c.isLiked ? wechatGreen : .secondary)
                                            if c.likeCount > 0 {
                                                Text("\(c.likeCount)").foregroundStyle(.secondary)
                                            }
                                        }
                                        .font(.caption)
                                    }
                                    .buttonStyle(.plain)

                                    Button {
                                        replyTarget = c
                                    } label: {
                                        Label(AppLanguage.text("回复"), systemImage: "arrowshape.turn.up.left")
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                    }
                                    .buttonStyle(.plain)

                                    if c.isMine {
                                        Button(role: .destructive) {
                                            Task { await deleteComment(comment: c) }
                                        } label: {
                                            Text(AppLanguage.text("删除"))
                                                .font(.caption)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }

                    if let errorNotice {
                        Text(errorNotice)
                            .font(.caption)
                            .foregroundStyle(.orange)
                    }
                }

                if let replyTarget {
                    HStack {
                        Text("回复 @\(replyTarget.nickname)")
                            .font(.caption)
                            .foregroundStyle(wechatGreen)
                        Spacer()
                        Button {
                            self.replyTarget = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.horizontal)
                    .padding(.top, 6)
                    .background(.bar)
                }

                HStack(spacing: 8) {
                    TextField(
                        replyTarget != nil ? AppLanguage.text("写下回复…") : AppLanguage.text("写下我的评论…"),
                        text: $draft
                    )
                    .textFieldStyle(.roundedBorder)

                    Button {
                        Task { await submitComment() }
                    } label: {
                        if posting {
                            ProgressView().controlSize(.small)
                        } else {
                            Text(AppLanguage.text("发送"))
                                .fontWeight(.semibold)
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(wechatGreen)
                    .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || posting)
                }
                .padding()
                .background(.bar)
            }
            .navigationTitle(AppLanguage.text("评论"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("关闭")) { dismiss() }
                }
            }
            .task {
                await loadComments()
            }
        }
    }

    private func loadComments() async {
        var initial = item.comments ?? []
        if let friendQuote = item.friendComment, !friendQuote.isEmpty,
           !initial.contains(where: { $0.content == friendQuote }) {
            initial.insert(
                TopStoryCommentPayload(
                    commentId: "friend_quote_\(item.id)",
                    nickname: item.friendNames?.first ?? String(localized: "朋友"),
                    avatarUrl: item.friendAvatars?.first,
                    content: friendQuote
                ),
                at: 0
            )
        }
        comments = initial
        guard let workspace, workspace.phase == .connected else { return }
        loading = true
        defer { loading = false }
        let docId = item.docId.isEmpty ? item.url : item.docId
        if case .success(let reply) = await workspace.callMobileFeature("topstory_action", params: [
            "op": "comment_list",
            "doc_id": docId,
            "doc_url": item.url,
        ]), let fetched = reply.topStory?.comments, !fetched.isEmpty {
            for c in fetched where !comments.contains(where: { $0.commentId == c.commentId && $0.content == c.content }) {
                comments.append(c)
            }
        }
    }

    private func submitComment() async {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, let workspace, workspace.phase == .connected else { return }
        posting = true
        defer { posting = false }
        errorNotice = nil
        let docId = item.docId.isEmpty ? item.url : item.docId
        var params: [String: Any] = [
            "op": "comment",
            "doc_id": docId,
            "doc_url": item.url,
            "title": item.title,
            "content": text,
            "scene": 21,
        ]
        if let target = replyTarget {
            params["reply_id"] = target.commentId
        }
        switch await workspace.callMobileFeature("topstory_action", params: params) {
        case .success(let reply):
            let newId = reply.topStory?.message ?? "local_\(Int(Date().timeIntervalSince1970))"
            comments.insert(
                TopStoryCommentPayload(
                    commentId: newId,
                    nickname: String(localized: "我"),
                    content: text,
                    replyTo: replyTarget?.nickname,
                    likeCount: 0,
                    isLiked: false,
                    isMine: true,
                    createTime: UInt32(Date().timeIntervalSince1970)
                ),
                at: 0
            )
            draft = ""
            replyTarget = nil
            onCommentCountChanged(1)
        case .failure(let err):
            errorNotice = err.message
        }
    }

    private func toggleLikeComment(index: Int) async {
        guard index < comments.count, let workspace, workspace.phase == .connected else { return }
        let next = !comments[index].isLiked
        comments[index].isLiked = next
        if next {
            comments[index].likeCount += 1
        } else if comments[index].likeCount > 0 {
            comments[index].likeCount -= 1
        }
        let docId = item.docId.isEmpty ? item.url : item.docId
        _ = await workspace.callMobileFeature("topstory_action", params: [
            "op": "set_comment",
            "doc_id": docId,
            "comment_id": comments[index].commentId,
            "op_type": next ? 1 : 2,
        ])
    }

    private func deleteComment(comment: TopStoryCommentPayload) async {
        comments.removeAll { $0.id == comment.id }
        onCommentCountChanged(-1)
        guard let workspace, workspace.phase == .connected else { return }
        let docId = item.docId.isEmpty ? item.url : item.docId
        _ = await workspace.callMobileFeature("topstory_action", params: [
            "op": "set_comment",
            "doc_id": docId,
            "comment_id": comment.commentId,
            "op_type": 3,
        ])
    }
}

// MARK: - 看一看个人中心（我的在看 / 稍后看 / 不看他 / 不让他看）

@MainActor
private struct TopStoryProfileCenterSheet: View {
    @Binding var myWowItems: [TopStoryItemPayload]
    @Binding var watchLaterItems: [TopStoryItemPayload]
    let workspace: NativeWorkspace?
    let store: DemoStore?
    let accentGold: Color
    let wechatGreen: Color
    let onOpen: (TopStoryItemPayload) -> Void
    let onDeleteWow: (String) -> Void
    let onDeleteWatchLater: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    @State private var section = 0 // 0=我的在看, 1=稍后看, 2=不看他, 3=不让他看
    @State private var hideUsernames: [String] = []
    @State private var blockUsernames: [String] = []
    @State private var loadingBlock = false
    @State private var showFriendPicker = false
    @State private var pickerForBlockType: UInt32 = 1 // 1=不看他, 3=不让他看
    @State private var errorNotice: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker(AppLanguage.text("看一看中心"), selection: $section) {
                    Text(AppLanguage.text("我的在看")).tag(0)
                    Text(AppLanguage.text("稍后看")).tag(1)
                    Text(AppLanguage.text("不看他")).tag(2)
                    Text(AppLanguage.text("不让他看")).tag(3)
                }
                .pickerStyle(.segmented)
                .padding()

                if let errorNotice {
                    Text(errorNotice)
                        .font(.caption)
                        .foregroundStyle(.orange)
                        .padding(.horizontal)
                }

                List {
                    switch section {
                    case 0:
                        if myWowItems.isEmpty {
                            ContentUnavailableView(
                                AppLanguage.text("暂无我的在看"),
                                systemImage: "sparkles",
                                description: Text(AppLanguage.text("在文章或视频底部点击「在看」后会记录在此处。"))
                            )
                        } else {
                            ForEach(myWowItems) { item in
                                Button {
                                    onOpen(item)
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(item.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                        Text(item.source).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                .buttonStyle(.plain)
                                .swipeActions(edge: .trailing) {
                                    Button(AppLanguage.text("移除"), role: .destructive) {
                                        onDeleteWow(item.id)
                                    }
                                }
                            }
                        }
                    case 1:
                        if watchLaterItems.isEmpty {
                            ContentUnavailableView(
                                AppLanguage.text("暂无稍后看"),
                                systemImage: "bookmark"
                            )
                        } else {
                            ForEach(watchLaterItems) { item in
                                Button {
                                    onOpen(item)
                                } label: {
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(item.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                        Text(item.source).font(.caption).foregroundStyle(.secondary)
                                    }
                                }
                                .buttonStyle(.plain)
                                .swipeActions(edge: .trailing) {
                                    Button(AppLanguage.text("移除"), role: .destructive) {
                                        onDeleteWatchLater(item.id)
                                    }
                                }
                            }
                        }
                    case 2, 3:
                        let blockType: UInt32 = section == 2 ? 1 : 3
                        let list = section == 2 ? hideUsernames : blockUsernames
                        Section {
                            if store != nil {
                                Button {
                                    pickerForBlockType = blockType
                                    showFriendPicker = true
                                } label: {
                                    Label(
                                        AppLanguage.text(section == 2 ? "添加不看他的看一看" : "添加不让他看我的看一看"),
                                        systemImage: "plus.circle.fill"
                                    )
                                    .foregroundStyle(wechatGreen)
                                }
                            }
                        }
                        Section {
                            if loadingBlock && list.isEmpty {
                                ProgressView(AppLanguage.text("正在同步名单…"))
                            } else if list.isEmpty {
                                Text(AppLanguage.text("暂未设置名单"))
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(list, id: \.self) { username in
                                    let resolvedName = displayName(for: username)
                                    let subtitle = contactSubtitle(for: username, resolvedName: resolvedName)
                                    HStack(spacing: 10) {
                                        if let store {
                                            let peerChat = store.chats.first(where: { $0.id == username })
                                                ?? Chat(id: username, title: resolvedName, symbol: "person.fill", tint: 0, group: false)
                                            Avatar(chat: peerChat, size: 34, store: store, workspace: workspace)
                                        }
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(resolvedName)
                                                .font(.subheadline.weight(.medium))
                                                .lineLimit(1)
                                            if let subtitle {
                                                Text(subtitle)
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(1)
                                            }
                                        }
                                        Spacer()
                                    }
                                    .swipeActions(edge: .trailing) {
                                        Button(AppLanguage.text("移出"), role: .destructive) {
                                            Task {
                                                await setColikeBlock(
                                                    action: section == 2 ? 2 : 4,
                                                    username: username,
                                                    blockType: blockType
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    default:
                        EmptyView()
                    }
                }
            }
            .navigationTitle(AppLanguage.text("看一看个人中心"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(AppLanguage.text("完成")) { dismiss() }
                }
            }
            .task {
                await loadBlockList(type: 1)
                await loadBlockList(type: 3)
            }
            .sheet(isPresented: $showFriendPicker) {
                if let store {
                    TopStoryFriendPickerSheet(
                        store: store,
                        workspace: workspace,
                        title: pickerForBlockType == 1 ? AppLanguage.text("选择不看谁的看一看") : AppLanguage.text("选择不让谁看我的看一看"),
                        excluded: Set(pickerForBlockType == 1 ? hideUsernames : blockUsernames)
                    ) { username in
                        showFriendPicker = false
                        Task {
                            await setColikeBlock(
                                action: pickerForBlockType == 1 ? 1 : 3,
                                username: username,
                                blockType: pickerForBlockType
                            )
                        }
                    }
                }
            }
        }
    }

    private func displayName(for username: String) -> String {
        if let profile = store?.snapshot.directory?.contacts[username] {
            if let remark = profile.remark?.trimmingCharacters(in: .whitespacesAndNewlines), !remark.isEmpty {
                return remark
            }
            if let nickname = profile.nickname?.trimmingCharacters(in: .whitespacesAndNewlines), !nickname.isEmpty {
                return nickname
            }
            let pref = profile.preferredName.trimmingCharacters(in: .whitespacesAndNewlines)
            if !pref.isEmpty && pref != username {
                return pref
            }
            let disp = profile.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
            if !disp.isEmpty && disp != username {
                return disp
            }
        }
        if let chat = store?.chats.first(where: { $0.id == username }), let store {
            let title = store.currentTitle(chat).trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty && title != username {
                return title
            }
        }
        return username
    }

    private func contactSubtitle(for username: String, resolvedName: String) -> String? {
        if let profile = store?.snapshot.directory?.contacts[username] {
            let remark = profile.remark?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let nick = profile.nickname?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            if !remark.isEmpty && !nick.isEmpty && nick != remark {
                return "\(AppLanguage.text("昵称"))：\(nick)"
            }
            if let alias = profile.alias?.trimmingCharacters(in: .whitespacesAndNewlines),
               !alias.isEmpty, !alias.hasPrefix("wxid_"), alias != resolvedName {
                return "\(AppLanguage.text("微信号"))：\(alias)"
            }
        }
        return resolvedName == username ? nil : (username.hasPrefix("wxid_") ? nil : username)
    }

    private func loadBlockList(type: UInt32) async {
        guard let workspace, workspace.phase == .connected else { return }
        loadingBlock = true
        defer { loadingBlock = false }
        switch await workspace.callMobileFeature("topstory_action", params: [
            "op": "get_colike_block_list",
            "block_type": type,
            "offset": 0,
            "version": 0,
        ]) {
        case .success(let reply):
            let users = reply.topStory?.blockUsernames ?? []
            if type == 1 {
                hideUsernames = users
            } else {
                blockUsernames = users
            }
            for u in users where displayName(for: u) == u {
                _ = await workspace.refreshContact(u)
            }
        case .failure(let err):
            errorNotice = err.message
        }
    }

    private func setColikeBlock(action: UInt32, username: String, blockType: UInt32) async {
        guard let workspace, workspace.phase == .connected else { return }
        switch await workspace.callMobileFeature("topstory_action", params: [
            "op": "set_colike_block",
            "action": action,
            "usernames": [username],
        ]) {
        case .success:
            if blockType == 1 {
                if action == 1 && !hideUsernames.contains(username) {
                    hideUsernames.append(username)
                } else if action == 2 {
                    hideUsernames.removeAll { $0 == username }
                }
            } else {
                if action == 3 && !blockUsernames.contains(username) {
                    blockUsernames.append(username)
                } else if action == 4 {
                    blockUsernames.removeAll { $0 == username }
                }
            }
        case .failure(let err):
            errorNotice = err.message
        }
    }
}

@MainActor
private struct TopStoryFriendPickerSheet: View {
    let store: DemoStore
    let workspace: NativeWorkspace?
    let title: String
    let excluded: Set<String>
    let onSelect: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""

    var body: some View {
        NavigationStack {
            let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
            let friends = store.directoryMatches(trimmed).filter {
                !$0.group && !$0.id.hasPrefix("gh_") && !$0.isFileTransfer && !excluded.contains($0.id)
            }
            List(friends) { friend in
                Button {
                    onSelect(friend.id)
                } label: {
                    HStack(spacing: 10) {
                        Avatar(chat: friend, size: 34, store: store, workspace: workspace)
                        Text(store.currentTitle(friend)).foregroundStyle(.primary)
                    }
                }
            }
            .searchable(text: $query, prompt: AppLanguage.text("搜索好友"))
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AppLanguage.text("取消")) { dismiss() }
                }
            }
        }
    }
}

private struct TopStoryWatchLaterSheet: View {
    @Binding var items: [TopStoryItemPayload]
    let onOpen: (TopStoryItemPayload) -> Void
    let onDelete: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Group {
                if items.isEmpty {
                    ContentUnavailableView(
                        AppLanguage.text("暂无稍后看内容"),
                        systemImage: "bookmark",
                        description: Text(AppLanguage.text("在看一看卡片底部点击「稍后看」可收藏到此处。"))
                    )
                } else {
                    List {
                        ForEach(items) { item in
                            Button {
                                onOpen(item)
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.title)
                                        .font(.subheadline.weight(.medium))
                                        .foregroundStyle(.primary)
                                        .lineLimit(2)
                                    HStack {
                                        if !item.source.isEmpty {
                                            Text(item.source)
                                        }
                                        if let time = item.publishTime, !time.isEmpty {
                                            Text("· \(time)")
                                        }
                                    }
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                }
                                .padding(.vertical, 2)
                            }
                            .buttonStyle(.plain)
                            .swipeActions(edge: .trailing) {
                                Button(AppLanguage.text("移除"), role: .destructive) {
                                    onDelete(item.id)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle(AppLanguage.text("稍后看"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(AppLanguage.text("完成")) { dismiss() }
                }
            }
        }
    }
}
