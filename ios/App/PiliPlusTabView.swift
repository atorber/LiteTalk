import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit
import UniformTypeIdentifiers

@MainActor
struct PiliPlusTabView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    private enum MainSection: String, CaseIterable, Identifiable {
        case home = "首页"
        case dynamic = "动态"
        case mine = "我的"
        var id: String { rawValue }
    }

    @State private var groupStore = PiliQuickShareGroupStore.shared
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var accountStore = PiliMultiAccountStore.shared
    @State private var mainSection: MainSection = .home
    @State private var feedCategory: PiliFeedCategory = .recommend
    @State private var rankingPartition: PiliRankingPartition = .all
    @State private var dynamicCategory: PiliDynamicCategory = PiliDynamicCategory(rawValue: PiliPlusSettingsStore.shared.snapshot.defaultDynamicTypeRaw) ?? .all
    @State private var gaiaCoordinator = PiliGaiaVgateCoordinator.shared

    @State private var recommendVideos: [PiliVideoItem] = []
    @State private var hotVideos: [PiliVideoItem] = []
    @State private var rankingVideos: [PiliVideoItem] = []
    @State private var liveRooms: [PiliLiveRoomItem] = []
    @State private var bangumiList: [PiliBangumiItem] = []
    @State private var dynamics: [PiliDynamicItem] = []
    @State private var dynamicOffset: String = ""

    @State private var recommendIdx = 1
    @State private var hotPage = 1
    @State private var livePage = 1
    @State private var loadingFeed = false
    @State private var refreshingFeed = false
    @State private var feedError: String?

    @State private var account: PiliAccountSession?
    @State private var unreadMsgCount = 0
    @State private var guestMode = PiliPlusCredentialStore.shared.guestMode
    @State private var incognitoPlay = PiliPlusCredentialStore.shared.incognitoPlay
    @State private var preferredQuality = PiliPlusCredentialStore.shared.preferredQuality
    @State private var danmakuEnabled = PiliPlusCredentialStore.shared.danmakuEnabled

    @State private var selectedVideo: PiliVideoItem?
    @State private var selectedLive: PiliLiveRoomItem?
    @State private var selectedBangumi: PiliBangumiItem?
    @State private var selectedDynamic: PiliDynamicItem?
    @State private var selectedArticleCV: Int?
    @State private var selectedAuthorMid: Int?
    @State private var showLocalVideoImporter = false
    @State private var localVideoItem: PiliIdentifiedURL?
    @State private var dynamicUnreadCount = 0
    @State private var selectedDynamicUpMid: Int?
    @State private var liveDynamicRooms: [PiliLiveRoomItem] = []
    @State private var lastReadVideoID: String?
    @State private var appliedStartSection = false
    @State private var showSearch = false
    @State private var initialSearchQuery = ""
    @State private var showLogin = false
    @State private var showMultiAccount = false
    @State private var showQRConfirm = false
    @State private var showDynamicComposer = false
    @State private var showGroupManager = false
    @State private var sharePayload: PiliSharePayload?
    @State private var toastText: String?

    private var biliPink: Color { settings.accentColor }

    private var dynamicTypeForScale: DynamicTypeSize {
        let s = settings.snapshot.appFontScale
        if s < 0.92 { return .small }
        if s < 0.98 { return .medium }
        if s < 1.06 { return .large }
        if s < 1.15 { return .xLarge }
        if s < 1.24 { return .xxLarge }
        return .xxxLarge
    }
    private var gridColumns: [GridItem] {
        let minWidth = CGFloat(max(130, feedCategory == .recommend ? settings.snapshot.recommendCardWidth : settings.snapshot.smallCardWidth))
        return [GridItem(.adaptive(minimum: minWidth, maximum: minWidth + 110), spacing: 10)]
    }

    private var orderedMainSections: [MainSection] {
        let names = settings.snapshot.navBarOrderRaw
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
        var out = names.compactMap(MainSection.init(rawValue:))
        for s in MainSection.allCases where !out.contains(s) {
            out.append(s)
        }
        return out
    }

    private var orderedTabCategories: [PiliFeedCategory] {
        let custom = settings.snapshot.tabBarOrderRaw
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .compactMap(PiliFeedCategory.init(rawValue:))
        if !custom.isEmpty {
            var out = custom
            for c in settings.orderedHomeCategories where !out.contains(c) {
                out.append(c)
            }
            return out
        }
        return settings.orderedHomeCategories
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if !settings.snapshot.hideTopBar {
                    topSectionBar
                        .transition(settings.snapshot.barHideTypeRaw == "sync" ? .opacity : .identity)
                }

                Group {
                    switch mainSection {
                    case .home:
                        homeContent
                    case .dynamic:
                        dynamicContent
                    case .mine:
                        mineContent
                    }
                }

                if settings.snapshot.floatingNavBar && !settings.snapshot.hideBottomBar {
                    HStack(spacing: 12) {
                        ForEach(orderedMainSections) { sec in
                            Button(sec.rawValue) {
                                PiliHaptics.impact(.light)
                                mainSection = sec
                            }
                            .font(.caption.weight(mainSection == sec ? .bold : .regular))
                            .foregroundStyle(mainSection == sec ? Color.white : Color.primary)
                            .padding(.horizontal, 14)
                            .padding(.vertical, 6)
                            .background(mainSection == sec ? biliPink : Color.clear, in: Capsule())
                        }
                    }
                    .padding(6)
                    .background(.ultraThinMaterial, in: Capsule())
                    .shadow(radius: 6)
                    .padding(.vertical, 6)
                }
            }
            .background(settings.snapshot.pureBlackDarkMode ? Color.black : Color(uiColor: .systemGroupedBackground))
            .preferredColorScheme(settings.snapshot.themeModeRaw == "dark" ? .dark : (settings.snapshot.themeModeRaw == "light" ? .light : nil))
            .fontWeight(settings.snapshot.appFontWeightRaw == "semibold" ? .semibold : (settings.snapshot.appFontWeightRaw == "medium" ? .medium : .regular))
            .font(settings.snapshot.appFontFamily.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : .custom(settings.snapshot.appFontFamily, size: 15 * settings.snapshot.appFontScale))
            .saturation(settings.snapshot.reduceLuxColor ? 0.72 : 1.0)
            .dynamicTypeSize(dynamicTypeForScale)
            .navigationTitle("PiliPlus")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        showGroupManager = true
                    } label: {
                        Image(systemName: "person.3.fill")
                            .foregroundStyle(groupStore.groups.isEmpty ? Color.secondary : Color.green)
                    }
                }
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button {
                        Task { await openClipboardDeepLink() }
                    } label: {
                        Image(systemName: "link")
                            .foregroundStyle(.secondary)
                    }
                    .accessibilityLabel("解析剪贴板 B 站链接")

                    Button {
                        initialSearchQuery = ""
                        showSearch = true
                    } label: {
                        Image(systemName: "magnifyingglass")
                            .foregroundStyle(biliPink)
                    }

                    Button {
                        showLogin = true
                    } label: {
                        if let account {
                            PiliRemoteImage(url: account.face, placeholderSymbol: "person.crop.circle", cornerRadius: 13)
                                .frame(width: 26, height: 26)
                        } else {
                            Image(systemName: "person.crop.circle")
                                .foregroundStyle(.primary)
                        }
                    }
                }
            }
            .navigationDestination(item: $selectedVideo) { video in
                PiliPlusVideoDetailView(
                    video: video,
                    store: store,
                    workspace: workspace,
                    onSearchTag: { tag in
                        selectedVideo = nil
                        initialSearchQuery = tag
                        showSearch = true
                    }
                )
            }
            .navigationDestination(item: $selectedLive) { room in
                PiliPlusLivePlayerView(room: room, store: store, workspace: workspace)
            }
            .navigationDestination(item: $selectedBangumi) { bgm in
                PiliPGCDetailView(seasonID: bgm.seasonId, initialEpID: bgm.firstCid, store: store, workspace: workspace)
            }
            .navigationDestination(item: $selectedDynamic) { dyn in
                PiliDynamicDetailView(dynamic: dyn, store: store, workspace: workspace)
            }
            .navigationDestination(item: $selectedAuthorMid) { mid in
                PiliPlusUserSpaceView(mid: mid, store: store, workspace: workspace)
            }
            .navigationDestination(item: $selectedArticleCV) { cvID in
                PiliArticleReaderView(cvID: cvID, store: store, workspace: workspace)
            }
            .onOpenURL { url in
                Task { await openDeepLink(url.absoluteString) }
            }
            .fileImporter(
                isPresented: $showLocalVideoImporter,
                allowedContentTypes: [.movie, .mpeg4Movie, .video],
                allowsMultipleSelection: false
            ) { result in
                if case .success(let urls) = result, let url = urls.first {
                    localVideoItem = PiliIdentifiedURL(url: url)
                }
            }
            .fullScreenCover(item: $localVideoItem) { item in
                PiliLocalVideoPlayerView(localURL: item.url)
            }
            .navigationDestination(isPresented: $showSearch) {
                PiliPlusSearchView(
                    initialQuery: initialSearchQuery,
                    store: store,
                    workspace: workspace
                )
            }
            .sheet(isPresented: $showLogin) {
                PiliPlusLoginSheet { signedIn in
                    account = signedIn
                    Task { await refreshAllOnLoginChange() }
                }
            }
            .sheet(isPresented: $showMultiAccount) {
                PiliMultiAccountSheet {
                    Task {
                        account = try? await PiliPlusAPIClient.shared.fetchAccountInfo()
                        await refreshAllOnLoginChange()
                    }
                }
            }
            .sheet(isPresented: $showDynamicComposer) {
                PiliDynamicComposerView {
                    showToast("动态发布成功")
                    Task { await loadDynamics(reset: true) }
                }
            }
            .sheet(isPresented: $showGroupManager) {
                PiliQuickShareGroupManagerSheet(store: store, workspace: workspace)
            }
            .sheet(item: $sharePayload) { payload in
                PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                    showToast(outcome.message)
                }
            }
            .sheet(isPresented: $showQRConfirm) {
                PiliQRConfirmSheet()
            }
            .sheet(item: Binding(
                get: { gaiaCoordinator.pendingVVoucher.map { PiliArticleListItem(cvID: $0.hashValue, title: $0, summary: "", coverURL: "", authorName: "", viewCount: 0, likeCount: 0) } },
                set: { if $0 == nil { gaiaCoordinator.pendingVVoucher = nil } }
            )) { item in
                PiliGaiaVgateSheet(vVoucher: item.title)
            }
            .overlay(alignment: .bottom) {
                PiliToastBanner(message: toastText ?? gaiaCoordinator.toastMessage, opacity: settings.snapshot.toastOpacity)
            }
            .task {
                if !appliedStartSection {
                    appliedStartSection = true
                    if let target = MainSection(rawValue: settings.snapshot.defaultStartSectionRaw) {
                        mainSection = target
                    }
                }
                groupStore.switchAccount(workspace?.account)
                if account == nil, await PiliPlusAPIClient.shared.isLoggedIn() {
                    if let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() {
                        account = acc
                        let creds = await PiliPlusAPIClient.shared.currentCredentials()
                        accountStore.saveCurrent(session: acc, credentials: creds)
                        if let follows = try? await PiliPlusAPIClient.shared.fetchFollowings(mid: acc.mid, page: 1) {
                            settings.followedUIDs = Set(follows.map(\.mid))
                        }
                    }
                    unreadMsgCount = await PiliPlusAPIClient.shared.fetchMessageUnread().total
                    if settings.snapshot.checkDynamicUnread {
                        dynamicUnreadCount = await PiliPlusAPIClient.shared.fetchDynamicUnreadCount()
                    }
                    settings.blacklistedUIDs = await PiliPlusAPIClient.shared.fetchAllBlacklistedUIDs()
                }
                if recommendVideos.isEmpty {
                    await loadCurrentHomeCategory(reset: true)
                }
                if settings.snapshot.autoCheckUpstreamUpdate,
                   let rel = try? await PiliPlusAPIClient.shared.fetchUpstreamLatestRelease() {
                    showToast("上游 PiliPlus 最新版：\(rel.tagName)")
                }
            }
            .task(id: settings.snapshot.dynamicPollMinutes) {
                while !Task.isCancelled {
                    let mins = max(1, settings.snapshot.dynamicPollMinutes)
                    do {
                        try await Task.sleep(for: .seconds(mins * 60))
                    } catch {
                        return
                    }
                    guard !Task.isCancelled else { return }
                    if settings.snapshot.checkDynamicUnread, await PiliPlusAPIClient.shared.isLoggedIn() {
                        dynamicUnreadCount = await PiliPlusAPIClient.shared.fetchDynamicUnreadCount()
                    }
                }
            }
            .onChange(of: workspace?.account) { _, newAccount in
                groupStore.switchAccount(newAccount)
            }
        }
    }

    // MARK: - Top Segment

    private var topSectionBar: some View {
        HStack(spacing: 12) {
            Picker("PiliPlus", selection: $mainSection) {
                ForEach(orderedMainSections) { sec in
                    if sec == .dynamic && dynamicUnreadCount > 0 && settings.snapshot.dynamicBadgeModeRaw != "hidden" {
                        let suffix = settings.snapshot.dynamicBadgeModeRaw == "dot" ? "•" : "(\(dynamicUnreadCount))"
                        Text("\(sec.rawValue)\(suffix)").tag(sec)
                    } else {
                        Text(sec.rawValue).tag(sec)
                    }
                }
            }
            .pickerStyle(.segmented)
            if feedCategory == .recommend && mainSection == .home {
                Button {
                    let next: PiliRecommendSource = settings.recommendSource == .web ? .app : .web
                    settings.snapshot.recommendSourceRaw = next.rawValue
                    Task { await loadCurrentHomeCategory(reset: true, isPullToRefresh: false) }
                    showToast("已切换为\(next.title)")
                } label: {
                    Text(settings.recommendSource == .web ? "Web" : "App")
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(biliPink)
                        .padding(.horizontal, 7)
                        .padding(.vertical, 4)
                        .background(biliPink.opacity(0.12), in: Capsule())
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(Color(uiColor: .secondarySystemGroupedBackground))
    }

    // MARK: - Home Feed

    private var homeContent: some View {
        VStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(orderedTabCategories) { cat in
                        let selected = feedCategory == cat
                        Button {
                            feedCategory = cat
                            Task { await loadCurrentHomeCategory(reset: false) }
                        } label: {
                            Text(cat.rawValue)
                                .font(.subheadline.weight(selected ? .semibold : .regular))
                                .foregroundStyle(selected ? Color.white : Color.primary)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 6)
                                .background(
                                    selected ? biliPink : Color(uiColor: .secondarySystemFill),
                                    in: Capsule()
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
            }
            .background(Color(uiColor: .secondarySystemGroupedBackground))

            homeShortcutsStrip

            if feedCategory == .ranking {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(PiliRankingPartition.allCases) { part in
                            let selected = rankingPartition == part
                            Button {
                                rankingPartition = part
                                Task { await loadCurrentHomeCategory(reset: true) }
                            } label: {
                                Text(part.title)
                                    .font(.caption.weight(selected ? .semibold : .regular))
                                    .foregroundStyle(selected ? biliPink : .secondary)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(
                                        selected ? biliPink.opacity(0.14) : Color.clear,
                                        in: Capsule()
                                    )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.bottom, 6)
                }
                .background(Color(uiColor: .secondarySystemGroupedBackground))
            }

            Divider()

            ScrollView {
                VStack(spacing: 12) {
                    if let defGroup = groupStore.defaultGroup {
                        HStack(spacing: 8) {
                            Image(systemName: defGroup.symbol)
                                .foregroundStyle(.green)
                            Text("长按或点卡片分享按钮，可一键群发至「\(defGroup.name)」（\(defGroup.memberIDs.count)）")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            Spacer()
                            Button("分组") { showGroupManager = true }
                                .font(.caption.weight(.semibold))
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    }

                    if let feedError {
                        VStack(spacing: 8) {
                            Text(feedError)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                                .multilineTextAlignment(.center)
                            Button("点击重试") {
                                Task { await loadCurrentHomeCategory(reset: true) }
                            }
                            .buttonStyle(.bordered)
                        }
                        .padding(.vertical, 32)
                    } else {
                        homeFeedBody
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
            }
            .refreshable {
                await Task { @MainActor in
                    await loadCurrentHomeCategory(reset: true, isPullToRefresh: true)
                }.value
            }
            .overlay(alignment: .bottomTrailing) {
                if settings.snapshot.showRefreshFAB {
                    Button {
                        PiliHaptics.impact(.medium)
                        Task { await loadCurrentHomeCategory(reset: true, isPullToRefresh: false) }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                            .font(.subheadline.weight(.bold))
                            .foregroundStyle(.white)
                            .frame(width: 42, height: 42)
                            .background(biliPink, in: Circle())
                            .shadow(radius: 4)
                    }
                    .padding(16)
                }
            }
        }
    }

    @ViewBuilder
    private var homeFeedBody: some View {
        switch feedCategory {
        case .recommend:
            videoGrid(recommendVideos.filter { !settings.shouldFilterVideo($0) }, showLoadMore: true)
        case .hot:
            videoGrid(hotVideos.filter { !settings.shouldFilterVideo($0) }, showLoadMore: true)
        case .ranking:
            videoGrid(rankingVideos.filter { !settings.shouldFilterVideo($0) }, showLoadMore: false)
        case .live:
            liveGrid
        case .bangumi:
            bangumiGrid
        }
    }

    private var homeShortcutsStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                NavigationLink {
                    PiliLiveDiscoveryView(store: store, workspace: workspace)
                } label: {
                    Label("直播分区/关注", systemImage: "dot.radiowaves.left.and.right")
                }
                NavigationLink {
                    PiliPGCIndexView(store: store, workspace: workspace)
                } label: {
                    Label("番剧索引", systemImage: "film")
                }
                NavigationLink {
                    PiliPopularExtraView(store: store, workspace: workspace)
                } label: {
                    Label("入站/每周必看", systemImage: "flame")
                }
                NavigationLink {
                    PiliMatchCenterView(store: store, workspace: workspace)
                } label: {
                    Label("赛事中心", systemImage: "trophy")
                }
                NavigationLink {
                    PiliBubbleFeedView()
                } label: {
                    Label("兴趣圈子", systemImage: "bubble.left.and.text.bubble.right")
                }
                NavigationLink {
                    PiliBuiltInBrowserView(urlString: "https://www.bilibili.com")
                } label: {
                    Label("网页", systemImage: "safari")
                }
                NavigationLink {
                    PiliMessagesHubView(store: store, workspace: workspace)
                } label: {
                    Label(unreadMsgCount > 0 ? "消息 (\(unreadMsgCount))" : "B站消息", systemImage: "envelope.badge")
                }
                NavigationLink {
                    PiliDownloadsView(store: store, workspace: workspace)
                } label: {
                    Label("离线缓存", systemImage: "arrow.down.circle")
                }
                NavigationLink {
                    PiliPlusSettingsView(store: store, workspace: workspace)
                } label: {
                    Label("全部设置", systemImage: "gearshape")
                }
            }
            .font(.caption.weight(.medium))
            .padding(.horizontal, 14)
            .padding(.bottom, 8)
            .buttonStyle(.bordered)
            .controlSize(.small)
        }
        .background(Color(uiColor: .secondarySystemGroupedBackground))
    }

    @ViewBuilder
    private func videoGrid(_ items: [PiliVideoItem], showLoadMore: Bool) -> some View {
        if items.isEmpty && loadingFeed {
            ProgressView("正在加载内容…")
                .padding(.vertical, 48)
        } else {
            LazyVGrid(columns: gridColumns, spacing: 10) {
                ForEach(items) { item in
                    PiliVideoCardView(
                        video: item,
                        quickGroups: groupStore.groups,
                        onOpen: { selectedVideo = item },
                        onOpenShareSheet: { sharePayload = .video(item) },
                        onOneTapGroup: { grp in
                            Task { await oneTapShare(.video(item), group: grp) }
                        },
                        onWatchLater: {
                            Task { await addWatchLater(aid: item.aid) }
                        },
                        onCopyLink: {
                            UIPasteboard.general.string = item.webURL
                            showToast("已复制链接 \(item.bvid)")
                        },
                        onDislike: {
                            Task {
                                try? await PiliPlusAPIClient.shared.dislikeFeedVideo(aid: item.aid)
                                recommendVideos.removeAll { $0.id == item.id }
                                showToast("已减少此类推荐")
                            }
                        }
                    )
                    if settings.snapshot.showLastReadDivider, feedCategory == .recommend, item.id == lastReadVideoID {
                        Button {
                            Task { await loadCurrentHomeCategory(reset: true, isPullToRefresh: true) }
                        } label: {
                            HStack(spacing: 4) {
                                Image(systemName: "arrow.clockwise")
                                Text("上次看到这里，点击刷新")
                            }
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(biliPink)
                            .frame(maxWidth: .infinity, minHeight: 54)
                            .background(biliPink.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            if showLoadMore {
                Button {
                    Task { await loadMoreCurrentHomeCategory() }
                } label: {
                    HStack {
                        Spacer()
                        if loadingFeed { ProgressView() } else { Text("加载更多") }
                        Spacer()
                    }
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(biliPink)
                    .padding(.vertical, 10)
                }
            }
        }
    }

    @ViewBuilder
    private var liveGrid: some View {
        if liveRooms.isEmpty && loadingFeed {
            ProgressView("正在加载直播…")
                .padding(.vertical, 48)
        } else {
            LazyVGrid(columns: gridColumns, spacing: 10) {
                ForEach(liveRooms) { room in
                    VStack(alignment: .leading, spacing: 6) {
                        ZStack(alignment: .bottomLeading) {
                            PiliRemoteImage(url: room.coverURL.isEmpty ? room.face : room.coverURL, cornerRadius: 8)
                                .aspectRatio(16.0 / 10.0, contentMode: .fit)
                            HStack {
                                Label(PiliFormat.count(room.online), systemImage: "flame.fill")
                                Spacer()
                                Text(room.areaName)
                            }
                            .font(.caption2)
                            .foregroundStyle(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 4)
                            .background(.black.opacity(0.58))
                        }
                        .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

                        Text(room.title)
                            .font(.caption.weight(.medium))
                            .lineLimit(2)
                            .frame(height: 34, alignment: .topLeading)

                        HStack {
                            Text(room.uname)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                            Spacer()
                            Button {
                                sharePayload = .live(room)
                            } label: {
                                Image(systemName: "paperplane.fill")
                                    .font(.caption)
                                    .foregroundStyle(biliPink)
                                    .padding(4)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(6)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    .contentShape(Rectangle())
                    .onTapGesture { selectedLive = room }
                }
            }
        }
    }

    @ViewBuilder
    private var bangumiGrid: some View {
        if bangumiList.isEmpty && loadingFeed {
            ProgressView("正在加载番剧…")
                .padding(.vertical, 48)
        } else {
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                ForEach(bangumiList) { bgm in
                    VStack(alignment: .leading, spacing: 5) {
                        ZStack(alignment: .topTrailing) {
                            PiliRemoteImage(url: bgm.coverURL, cornerRadius: 8)
                                .aspectRatio(3.0 / 4.0, contentMode: .fit)
                            if !bgm.badge.isEmpty {
                                Text(bgm.badge)
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(biliPink, in: RoundedRectangle(cornerRadius: 4))
                                    .padding(4)
                            }
                        }
                        Text(bgm.title)
                            .font(.caption.weight(.medium))
                            .lineLimit(2)
                        Text(bgm.newEpDesc)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    .contentShape(Rectangle())
                    .onTapGesture {
                        selectedBangumi = bgm
                    }
                    .contextMenu {
                        Button {
                            sharePayload = .bangumi(bgm)
                        } label: {
                            Label("分享番剧卡片到微信", systemImage: "paperplane.fill")
                        }
                        if !groupStore.groups.isEmpty {
                            ForEach(groupStore.groups) { grp in
                                Button {
                                    Task { await oneTapShare(.bangumi(bgm), group: grp) }
                                } label: {
                                    Label("一键分享到「\(grp.name)」", systemImage: grp.symbol)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // MARK: - Dynamics

    private var dynamicContent: some View {
        VStack(spacing: 0) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(PiliDynamicCategory.allCases) { cat in
                        let selected = dynamicCategory == cat
                        Button {
                            dynamicCategory = cat
                            Task { await loadDynamics(reset: true) }
                        } label: {
                            Text(cat.title)
                                .font(.subheadline.weight(selected ? .semibold : .regular))
                                .foregroundStyle(selected ? Color.white : Color.primary)
                                .padding(.horizontal, 14)
                                .padding(.vertical, 6)
                                .background(selected ? biliPink : Color(uiColor: .secondarySystemFill), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                    Spacer(minLength: 8)
                    Button {
                        showDynamicComposer = true
                    } label: {
                        Label("发动态", systemImage: "square.and.pencil")
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)

                    NavigationLink {
                        PiliDynamicTopicsView(store: store, workspace: workspace)
                    } label: {
                        Label("话题", systemImage: "number")
                            .font(.caption.weight(.semibold))
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
            }
            .background(Color(uiColor: .secondarySystemGroupedBackground))

            Divider()

            if account == nil {
                ContentUnavailableView {
                    Label("登录后查看关注动态", systemImage: "bell.badge")
                } description: {
                    Text("支持微信内 B 站扫码登录或导入 Cookie")
                } actions: {
                    Button("登录 B 站") { showLogin = true }
                        .buttonStyle(.borderedProminent)
                        .tint(biliPink)
                }
            } else {
                let visibleDynamics = dynamics.filter { item in
                    if settings.snapshot.hideGoodsDynamics && item.isGoods { return false }
                    if let selectedDynamicUpMid, item.authorMid != selectedDynamicUpMid { return false }
                    if !settings.snapshot.blockedDynamicKeywords.isEmpty {
                        let txt = item.text.lowercased()
                        if settings.snapshot.blockedDynamicKeywords.contains(where: { !$0.isEmpty && txt.contains($0.lowercased()) }) {
                            return false
                        }
                    }
                    return true
                }
                let uniqueUPs: [(mid: Int, name: String, face: String)] = {
                    var seen = Set<Int>()
                    var list: [(Int, String, String)] = []
                    for d in dynamics where d.authorMid > 0 {
                        if seen.insert(d.authorMid).inserted {
                            list.append((d.authorMid, d.authorName, d.authorFace))
                        }
                    }
                    return list
                }()

                if settings.snapshot.showLiveDynamicsBar, !liveDynamicRooms.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(liveDynamicRooms.prefix(15)) { room in
                                Button {
                                    selectedLive = room
                                } label: {
                                    VStack(spacing: 3) {
                                        ZStack(alignment: .bottom) {
                                            PiliRemoteImage(url: room.face, placeholderSymbol: "person.fill", cornerRadius: 18)
                                                .frame(width: 36, height: 36)
                                                .overlay(Circle().stroke(biliPink, lineWidth: 1.5))
                                            Text("LIVE")
                                                .font(.system(size: 7, weight: .bold))
                                                .foregroundStyle(.white)
                                                .padding(.horizontal, 3)
                                                .background(biliPink, in: Capsule())
                                        }
                                        Text(room.uname)
                                            .font(.caption2)
                                            .foregroundStyle(.primary)
                                            .lineLimit(1)
                                            .frame(width: 48)
                                    }
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                    }
                    .background(Color(uiColor: .secondarySystemGroupedBackground))
                }

                if settings.snapshot.showDynamicsAllUPBar, !uniqueUPs.isEmpty, settings.snapshot.upPanelPositionRaw != "left" {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            Button("全部") { selectedDynamicUpMid = nil }
                                .font(.caption2.weight(.semibold))
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(selectedDynamicUpMid == nil ? biliPink : Color(uiColor: .secondarySystemFill), in: Capsule())
                                .foregroundStyle(selectedDynamicUpMid == nil ? Color.white : Color.primary)
                            ForEach(uniqueUPs, id: \.mid) { up in
                                Button {
                                    selectedDynamicUpMid = (selectedDynamicUpMid == up.mid) ? nil : up.mid
                                } label: {
                                    HStack(spacing: 4) {
                                        PiliRemoteImage(url: up.face, cornerRadius: 9).frame(width: 18, height: 18)
                                        Text(up.name).font(.caption2).lineLimit(1)
                                    }
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(selectedDynamicUpMid == up.mid ? biliPink.opacity(0.2) : Color(uiColor: .secondarySystemFill), in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                    }
                }

                HStack(spacing: 0) {
                    if settings.snapshot.showDynamicsAllUPBar, !uniqueUPs.isEmpty, settings.snapshot.upPanelPositionRaw == "left" {
                        ScrollView(.vertical, showsIndicators: false) {
                            VStack(spacing: 10) {
                                Button("全部") { selectedDynamicUpMid = nil }
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(selectedDynamicUpMid == nil ? biliPink : .secondary)
                                ForEach(uniqueUPs, id: \.mid) { up in
                                    Button {
                                        selectedDynamicUpMid = (selectedDynamicUpMid == up.mid) ? nil : up.mid
                                    } label: {
                                        VStack(spacing: 2) {
                                            PiliRemoteImage(url: up.face, cornerRadius: 16).frame(width: 32, height: 32)
                                                .overlay(Circle().stroke(selectedDynamicUpMid == up.mid ? biliPink : Color.clear, lineWidth: 1.5))
                                            Text(up.name).font(.system(size: 9)).lineLimit(1)
                                        }
                                        .frame(width: 54)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(.vertical, 8)
                        }
                        .frame(width: 62)
                        .background(Color(uiColor: .secondarySystemGroupedBackground))
                    }

                    Group {
                        if settings.snapshot.dynamicWaterfallEnabled {
                        ScrollView {
                            LazyVGrid(columns: gridColumns, spacing: 10) {
                                ForEach(visibleDynamics) { item in
                                    dynamicWaterfallCard(item)
                                }
                            }
                            .padding(10)
                            if !dynamicOffset.isEmpty {
                                Button("加载更多动态") {
                                    Task { await loadDynamics(reset: false) }
                                }
                                .padding(.bottom, 12)
                            }
                        }
                    } else {
                        List {
                            ForEach(visibleDynamics) { item in
                                VStack(alignment: .leading, spacing: 8) {
                                    HStack(spacing: 10) {
                                        PiliRemoteImage(url: item.authorFace, placeholderSymbol: "person.fill", cornerRadius: 18)
                                            .frame(width: 36, height: 36)
                                            .onTapGesture {
                                                if item.authorMid > 0 { selectedAuthorMid = item.authorMid }
                                            }
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(item.authorName).font(.subheadline.weight(.semibold))
                                            Text("\(item.pubTime) \(item.pubAction)")
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                    }
                                    if !item.text.isEmpty {
                                        Text(item.text)
                                            .font(.subheadline)
                                    }
                                    if let vid = item.video {
                                        HStack(spacing: 10) {
                                            PiliRemoteImage(url: vid.coverURL, cornerRadius: 8)
                                                .frame(width: 112, height: 68)
                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(vid.title)
                                                    .font(.subheadline.weight(.medium))
                                                    .lineLimit(2)
                                                HStack {
                                                    Text("\(PiliFormat.count(vid.viewCount))播放")
                                                    Spacer()
                                                    Button {
                                                        sharePayload = .video(vid)
                                                    } label: {
                                                        Label("分享", systemImage: "paperplane.fill")
                                                            .font(.caption.weight(.semibold))
                                                            .foregroundStyle(.green)
                                                    }
                                                    .buttonStyle(.plain)
                                                }
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                            }
                                        }
                                        .padding(8)
                                        .background(Color(uiColor: .secondarySystemFill).opacity(0.5), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                                        .contentShape(Rectangle())
                                        .onTapGesture { selectedVideo = vid }
                                    } else if !item.images.isEmpty {
                                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 90), spacing: 6)], spacing: 6) {
                                            ForEach(item.images.prefix(9), id: \.self) { imgURL in
                                                PiliRemoteImage(url: imgURL, cornerRadius: 6)
                                                    .frame(height: 90)
                                            }
                                        }
                                    }
                                    if item.liveRoomID > 0 {
                                        Button {
                                            selectedLive = PiliLiveRoomItem(
                                                roomid: item.liveRoomID,
                                                uid: item.authorMid,
                                                title: item.liveTitle.isEmpty ? "\(item.authorName) 的直播" : item.liveTitle,
                                                uname: item.authorName,
                                                face: item.authorFace,
                                                coverURL: item.authorFace,
                                                areaName: "直播",
                                                parentAreaName: "直播",
                                                online: 0
                                            )
                                        } label: {
                                            HStack(spacing: 6) {
                                                Text("LIVE")
                                                    .font(.caption2.bold())
                                                    .foregroundStyle(.white)
                                                    .padding(.horizontal, 6)
                                                    .padding(.vertical, 2)
                                                    .background(biliPink, in: Capsule())
                                                Text(item.liveTitle.isEmpty ? "正在直播，点击进入" : item.liveTitle)
                                                    .font(.caption.weight(.medium))
                                                    .lineLimit(1)
                                                Spacer()
                                            }
                                            .padding(8)
                                            .background(biliPink.opacity(0.1), in: RoundedRectangle(cornerRadius: 8))
                                        }
                                        .buttonStyle(.plain)
                                    }
                                    if !item.reserveTitle.isEmpty {
                                        HStack(spacing: 6) {
                                            Image(systemName: item.isReserved ? "checkmark.circle.fill" : "calendar.badge.plus")
                                                .foregroundStyle(.orange)
                                            Text("\(item.reserveTitle)（\(PiliFormat.count(item.reserveCount))人预约）")
                                                .font(.caption)
                                                .lineLimit(1)
                                        }
                                        .padding(6)
                                        .background(Color.orange.opacity(0.1), in: RoundedRectangle(cornerRadius: 8))
                                    }
                                    if let orig = item.origDynamic {
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text("转发 @\(orig.authorName)")
                                                .font(.caption.weight(.semibold))
                                                .foregroundStyle(biliPink)
                                            if !orig.text.isEmpty {
                                                Text(orig.text)
                                                    .font(.caption)
                                                    .foregroundStyle(.secondary)
                                                    .lineLimit(3)
                                            }
                                            if let ov = orig.video {
                                                HStack(spacing: 8) {
                                                    PiliRemoteImage(url: ov.coverURL, cornerRadius: 6)
                                                        .frame(width: 80, height: 50)
                                                    Text(ov.title)
                                                        .font(.caption.weight(.medium))
                                                        .lineLimit(2)
                                                }
                                                .contentShape(Rectangle())
                                                .onTapGesture { selectedVideo = ov }
                                            }
                                        }
                                        .padding(8)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .background(Color(uiColor: .secondarySystemFill).opacity(0.55), in: RoundedRectangle(cornerRadius: 8))
                                    }
                                    if settings.snapshot.showDynInteraction, item.commentCount > 0 || item.likeCount > 0 {
                                        Text("互动摘要：\(PiliFormat.count(item.likeCount)) 赞 · \(item.commentCount) 评论")
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                    if settings.snapshot.showDynActionBar {
                                        HStack(spacing: 20) {
                                            Label("转发", systemImage: "arrowshape.turn.up.right")
                                            Label("评论 \(item.commentCount)", systemImage: "text.bubble")
                                            Label("赞 \(item.likeCount)", systemImage: "hand.thumbsup")
                                        }
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                        .padding(.top, 2)
                                    }
                                }
                                .padding(.vertical, 4)
                                .contentShape(Rectangle())
                                .onTapGesture { selectedDynamic = item }
                                .contextMenu {
                                    Button {
                                        sharePayload = .dynamic(item)
                                    } label: {
                                        Label("分享动态卡片到微信", systemImage: "paperplane.fill")
                                    }
                                    Button("查看详情与评论") {
                                        selectedDynamic = item
                                    }
                                }
                            }
                            if !dynamicOffset.isEmpty {
                                Button("加载更多动态") {
                                    Task { await loadDynamics(reset: false) }
                                }
                            }
                        }
                        .listStyle(.plain)
                    }
                }
                }
                .refreshable {
                    await Task { @MainActor in
                        await loadDynamics(reset: true, isPullToRefresh: true)
                    }.value
                }
                .task {
                    if dynamics.isEmpty {
                        await loadDynamics(reset: true)
                    }
                    if settings.snapshot.showLiveDynamicsBar && liveDynamicRooms.isEmpty {
                        liveDynamicRooms = (try? await PiliPlusAPIClient.shared.fetchLiveFollow(page: 1)) ?? []
                    }
                }
            }
        }
    }

    // MARK: - Mine & Quick Share Config

    private var mineContent: some View {
        List {
            Section {
                if let account {
                    HStack(spacing: 14) {
                        PiliRemoteImage(url: account.face, placeholderSymbol: "person.fill", cornerRadius: 28)
                            .frame(width: 56, height: 56)
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 6) {
                                Text(account.uname).font(.headline)
                                Text("LV\(account.level)")
                                    .font(.caption2.weight(.bold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(biliPink, in: RoundedRectangle(cornerRadius: 4))
                            }
                            Text("硬币：\(String(format: "%.1f", account.coinCount)) · UID \(account.mid)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("切号") {
                            showMultiAccount = true
                        }
                        .font(.caption)
                        .foregroundStyle(biliPink)
                        Button("退出") {
                            Task {
                                await PiliPlusAPIClient.shared.logoutRemoteAndClear()
                                self.account = nil
                            }
                        }
                        .font(.caption)
                        .foregroundStyle(.red)
                    }
                    .padding(.vertical, 4)
                } else {
                    Button {
                        showLogin = true
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "person.crop.circle.badge.plus")
                                .font(.title2)
                                .foregroundStyle(biliPink)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("登录 Bilibili 账号")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(.primary)
                                Text("支持扫码、短信与 Cookie 登录，解锁高画质与同步收藏")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }

            if settings.snapshot.showMineQuickShareSection {
                Section("微信快速分享联系人组") {
                    Button {
                        showGroupManager = true
                    } label: {
                        HStack {
                            Label("配置快速分享联系人组", systemImage: "person.3.fill")
                                .foregroundStyle(.primary)
                            Spacer()
                            Text(groupStore.groups.isEmpty ? "未配置" : "\(groupStore.groups.count) 个分组")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                            Image(systemName: "chevron.right")
                                .font(.caption)
                                .foregroundStyle(.tertiary)
                        }
                    }
                    if let defGroup = groupStore.defaultGroup {
                        HStack {
                            Text("默认一键分组")
                                .foregroundStyle(.secondary)
                            Spacer()
                            Text("\(defGroup.name)（\(defGroup.memberIDs.count)人/群）")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(.green)
                        }
                    }
                }
            }

            if settings.snapshot.showMineToolsSection {
                Section("个人片库与消息") {
                    NavigationLink {
                        PiliMessagesHubView(store: store, workspace: workspace)
                    } label: {
                        HStack {
                            Label("B 站私信与互动消息", systemImage: "envelope.fill")
                            Spacer()
                            if unreadMsgCount > 0 && settings.snapshot.msgBadgeModeRaw != "hidden" {
                                Text(settings.snapshot.msgBadgeModeRaw == "dot" ? " " : "\(unreadMsgCount)")
                                    .font(.caption2.bold())
                                    .foregroundStyle(Color.white)
                                    .padding(.horizontal, settings.snapshot.msgBadgeModeRaw == "dot" ? 4 : 6)
                                    .padding(.vertical, 2)
                                    .background(biliPink, in: Capsule())
                            }
                        }
                    }

                    NavigationLink {
                        PiliFavoritesManagerView(store: store, workspace: workspace)
                    } label: {
                        Label("我的收藏夹（新建/排序/批量管理）", systemImage: "star.fill")
                    }

                    NavigationLink {
                        PiliSubscriptionsView(store: store, workspace: workspace)
                    } label: {
                        Label("我的订阅合集", systemImage: "rectangle.stack.fill")
                    }

                    NavigationLink {
                        PiliWatchLaterManagerView(store: store, workspace: workspace)
                    } label: {
                        Label("稍后再看（筛选/搜索/批量）", systemImage: "clock.arrow.circlepath")
                    }

                    NavigationLink {
                        PiliHistoryManagerView(store: store, workspace: workspace)
                    } label: {
                        Label("观看历史（搜索/清理/暂停）", systemImage: "clock.fill")
                    }

                    NavigationLink {
                        PiliDownloadsView(store: store, workspace: workspace)
                    } label: {
                        Label("离线缓存视频", systemImage: "arrow.down.circle.fill")
                    }

                    Button {
                        showLocalVideoImporter = true
                    } label: {
                        Label("打开本地视频文件", systemImage: "folder.badge.plus")
                    }

                    NavigationLink {
                        PiliRelationsManagerView(store: store, workspace: workspace)
                    } label: {
                        Label("关注分组、粉丝、黑名单与粉丝牌", systemImage: "person.2.fill")
                    }

                    NavigationLink {
                        PiliProfileAndLogsView()
                    } label: {
                        Label("编辑资料、硬币/经验/登录日志与设备", systemImage: "person.text.rectangle")
                    }

                    Button {
                        showQRConfirm = true
                    } label: {
                        Label("扫码授权其他设备登录 (Web / TV)", systemImage: "qrcode.viewfinder")
                    }
                }
            }

            Section("PiliPlus 设置与快捷开关") {
                NavigationLink {
                    PiliPlusSettingsView(store: store, workspace: workspace)
                } label: {
                    Label("全部设置（DASH/空降助手/弹幕屏蔽/WebDAV/日志）", systemImage: "gearshape.2.fill")
                }
                Picker("默认播放画质", selection: $preferredQuality) {
                    Text("1080P 高清").tag(80)
                    Text("720P 清晰").tag(64)
                    Text("480P 流畅").tag(32)
                    Text("360P 省流").tag(16)
                }
                .onChange(of: preferredQuality) { _, val in
                    PiliPlusCredentialStore.shared.preferredQuality = val
                }

                Toggle("默认开启弹幕", isOn: $danmakuEnabled)
                    .onChange(of: danmakuEnabled) { _, val in
                        PiliPlusCredentialStore.shared.danmakuEnabled = val
                    }

                Toggle("游客推荐模式（请求不携带登录态）", isOn: $guestMode)
                    .onChange(of: guestMode) { _, val in
                        PiliPlusCredentialStore.shared.guestMode = val
                    }

                Toggle("无痕播放（不上报播放历史）", isOn: $incognitoPlay)
                    .onChange(of: incognitoPlay) { _, val in
                        PiliPlusCredentialStore.shared.incognitoPlay = val
                    }
            }
        }
    }

    // MARK: - Data Loading & Actions

    private func isCancellationError(_ error: Error) -> Bool {
        if error is CancellationError { return true }
        if let urlError = error as? URLError, urlError.code == .cancelled { return true }
        let nsError = error as NSError
        return nsError.domain == NSURLErrorDomain && nsError.code == NSURLErrorCancelled
    }

    private func hasCurrentItems(for category: PiliFeedCategory) -> Bool {
        switch category {
        case .recommend: return !recommendVideos.isEmpty
        case .hot: return !hotVideos.isEmpty
        case .ranking: return !rankingVideos.isEmpty
        case .live: return !liveRooms.isEmpty
        case .bangumi: return !bangumiList.isEmpty
        }
    }

    private func loadCurrentHomeCategory(reset: Bool, isPullToRefresh: Bool = false) async {
        let category = feedCategory
        switch category {
        case .recommend where !reset && !recommendVideos.isEmpty: return
        case .hot where !reset && !hotVideos.isEmpty: return
        case .ranking where !reset && !rankingVideos.isEmpty: return
        case .live where !reset && !liveRooms.isEmpty: return
        case .bangumi where !reset && !bangumiList.isEmpty: return
        default: break
        }
        if isPullToRefresh {
            guard !refreshingFeed else { return }
            refreshingFeed = true
        } else {
            loadingFeed = true
            feedError = nil
        }
        defer {
            if isPullToRefresh {
                refreshingFeed = false
            } else {
                loadingFeed = false
            }
        }
        do {
            switch category {
            case .recommend:
                let targetIdx = (isPullToRefresh && !recommendVideos.isEmpty) ? (recommendIdx + 1) : 1
                let fetched: [PiliVideoItem]
                if settings.recommendSource == .app {
                    fetched = try await PiliPlusAPIClient.shared.fetchRecommendFeedApp(freshIdx: targetIdx)
                } else {
                    fetched = try await PiliPlusAPIClient.shared.fetchRecommendFeed(freshIdx: targetIdx)
                }
                recommendIdx = targetIdx
                if isPullToRefresh && settings.snapshot.keepPreviousRecommend && !recommendVideos.isEmpty {
                    lastReadVideoID = fetched.last?.id
                    let existing = Set(fetched.map(\.id))
                    recommendVideos = fetched + recommendVideos.filter { !existing.contains($0.id) }
                } else {
                    lastReadVideoID = nil
                    recommendVideos = fetched
                }
            case .hot:
                let fetched = try await PiliPlusAPIClient.shared.fetchPopular(page: 1)
                hotPage = 1
                hotVideos = fetched
            case .ranking:
                rankingVideos = try await PiliPlusAPIClient.shared.fetchRanking(partition: rankingPartition)
            case .live:
                let fetched = try await PiliPlusAPIClient.shared.fetchLiveFeed(page: 1)
                livePage = 1
                liveRooms = fetched
            case .bangumi:
                bangumiList = try await PiliPlusAPIClient.shared.fetchBangumiRank(seasonType: 1)
            }
            feedError = nil
        } catch {
            if isCancellationError(error) { return }
            if hasCurrentItems(for: category) {
                showToast(error.localizedDescription)
            } else {
                feedError = error.localizedDescription
            }
        }
    }

    private func loadMoreCurrentHomeCategory() async {
        guard !loadingFeed else { return }
        loadingFeed = true
        defer { loadingFeed = false }
        do {
            switch feedCategory {
            case .recommend:
                recommendIdx += 1
                let more: [PiliVideoItem]
                if settings.recommendSource == .app {
                    more = try await PiliPlusAPIClient.shared.fetchRecommendFeedApp(freshIdx: recommendIdx)
                } else {
                    more = try await PiliPlusAPIClient.shared.fetchRecommendFeed(freshIdx: recommendIdx)
                }
                let seen = Set(recommendVideos.map(\.id))
                recommendVideos.append(contentsOf: more.filter { !seen.contains($0.id) })
            case .hot:
                hotPage += 1
                let more = try await PiliPlusAPIClient.shared.fetchPopular(page: hotPage)
                let seen = Set(hotVideos.map(\.id))
                hotVideos.append(contentsOf: more.filter { !seen.contains($0.id) })
            case .live:
                livePage += 1
                let more = try await PiliPlusAPIClient.shared.fetchLiveFeed(page: livePage)
                let seen = Set(liveRooms.map(\.id))
                liveRooms.append(contentsOf: more.filter { !seen.contains($0.id) })
            default:
                break
            }
        } catch {
            if isCancellationError(error) { return }
            showToast(error.localizedDescription)
        }
    }

    private func loadDynamics(reset: Bool, isPullToRefresh: Bool = false) async {
        let updateLoading = !isPullToRefresh || dynamics.isEmpty
        if updateLoading {
            loadingFeed = true
        }
        defer {
            if updateLoading {
                loadingFeed = false
            }
        }
        do {
            let offset = reset ? "" : dynamicOffset
            let res = try await PiliPlusAPIClient.shared.fetchDynamics(type: dynamicCategory, offset: offset)
            if reset {
                dynamics = res.items
                dynamicUnreadCount = 0
            } else {
                dynamics.append(contentsOf: res.items)
            }
            dynamicOffset = res.nextOffset
        } catch {
            if isCancellationError(error) { return }
            showToast(error.localizedDescription)
        }
    }

    private func oneTapShare(_ payload: PiliSharePayload, group: PiliQuickShareGroup) async {
        let outcome = await PiliShareCoordinator.share(
            payload,
            to: group.memberIDs,
            targetLabel: group.name,
            store: store,
            workspace: workspace,
            groupStore: groupStore
        )
        showToast(outcome.message)
    }

    private func addWatchLater(aid: Int) async {
        do {
            try await PiliPlusAPIClient.shared.addToWatchLater(aid: aid)
            showToast("已加入稍后再看")
        } catch {
            showToast(error.localizedDescription)
        }
    }

    private func refreshAllOnLoginChange() async {
        await loadCurrentHomeCategory(reset: true)
        if mainSection == .dynamic {
            await loadDynamics(reset: true)
        }
    }

    @ViewBuilder
    private func dynamicWaterfallCard(_ item: PiliDynamicItem) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            if let vid = item.video {
                PiliRemoteImage(url: vid.coverURL, cornerRadius: 8)
                    .aspectRatio(16.0 / 10.0, contentMode: .fit)
            } else if let firstImg = item.images.first {
                PiliRemoteImage(url: firstImg, cornerRadius: 8)
                    .aspectRatio(4.0 / 3.0, contentMode: .fit)
            }
            HStack(spacing: 6) {
                PiliRemoteImage(url: item.authorFace, cornerRadius: 10).frame(width: 20, height: 20)
                Text(item.authorName).font(.caption2.weight(.semibold)).lineLimit(1)
            }
            if !item.text.isEmpty {
                Text(item.text).font(.caption).lineLimit(3)
            }
            if item.liveRoomID > 0 {
                Text("直播中 · \(item.liveTitle.isEmpty ? "进入直播间" : item.liveTitle)")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(biliPink)
                    .lineLimit(1)
            }
            if let orig = item.origDynamic {
                Text("转发 @\(orig.authorName): \(orig.text)")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .lineLimit(2)
            }
            if !item.reserveTitle.isEmpty {
                Label(item.reserveTitle, systemImage: "calendar.badge.plus")
                    .font(.caption2)
                    .foregroundStyle(.orange)
                    .lineLimit(1)
            }
        }
        .padding(8)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
        .onTapGesture { selectedDynamic = item }
    }

    private func openClipboardDeepLink() async {
        let clip = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !clip.isEmpty else {
            showToast("剪贴板为空，请先复制 B 站链接或 BV/av/ss/cv/live 号")
            return
        }
        await openDeepLink(clip)
    }

    private func openDeepLink(_ raw: String) async {
        guard let target = await PiliPlusAPIClient.shared.resolveDeepLinkURL(raw) else {
            showToast("未识别到有效的 B 站链接")
            return
        }
        switch target {
        case .video(let bvid, let aid):
            selectedVideo = PiliVideoItem(aid: aid, bvid: bvid, title: bvid.isEmpty ? "av\(aid)" : bvid, coverURL: "", authorName: "")
        case .bangumi(let seasonID, let epID):
            selectedBangumi = PiliBangumiItem(
                seasonId: seasonID,
                title: seasonID > 0 ? "番剧 ss\(seasonID)" : "剧集 ep\(epID)",
                coverURL: "",
                badge: "",
                newEpDesc: "",
                score: "",
                viewCount: 0,
                firstAid: 0,
                firstBvid: "",
                firstCid: epID
            )
        case .live(let roomID):
            selectedLive = PiliLiveRoomItem(roomid: roomID, uid: 0, title: "直播间 \(roomID)", uname: "", face: "", coverURL: "", areaName: "", parentAreaName: "", online: 0)
        case .article(let cvID):
            selectedArticleCV = cvID
        case .userSpace(let mid):
            selectedAuthorMid = mid
        }
    }

    private func showToast(_ text: String) {
        withAnimation { toastText = text }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.4) {
            if toastText == text {
                withAnimation { toastText = nil }
            }
        }
    }
}

// MARK: - Feed Video Card

private struct PiliVideoCardView: View {
    let video: PiliVideoItem
    let quickGroups: [PiliQuickShareGroup]
    let onOpen: () -> Void
    let onOpenShareSheet: () -> Void
    let onOneTapGroup: (PiliQuickShareGroup) -> Void
    let onWatchLater: () -> Void
    let onCopyLink: () -> Void
    var onDislike: (() -> Void)? = nil

    private var biliPink: Color { PiliPlusSettingsStore.shared.accentColor }

    var body: some View {
        let darkDim = PiliPlusSettingsStore.shared.snapshot.darkImageDimOpacity
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .bottomLeading) {
                PiliRemoteImage(url: video.coverURL, cornerRadius: 8)
                    .aspectRatio(16.0 / 10.0, contentMode: .fit)
                    .overlay(darkDim > 0 ? Color.black.opacity(darkDim) : Color.clear)

                HStack(spacing: 6) {
                    Label(PiliFormat.count(video.viewCount), systemImage: "play.rectangle")
                    if video.danmakuCount > 0 {
                        Label(PiliFormat.count(video.danmakuCount), systemImage: "text.bubble")
                    }
                    Spacer(minLength: 2)
                    if video.durationSeconds > 0 {
                        Text(PiliFormat.duration(video.durationSeconds))
                            .monospacedDigit()
                    }
                }
                .font(.system(size: 10.5, weight: .medium))
                .foregroundStyle(.white)
                .padding(.horizontal, 6)
                .padding(.vertical, 4)
                .background(
                    LinearGradient(colors: [.clear, .black.opacity(0.75)], startPoint: .top, endPoint: .bottom)
                )
            }
            .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))

            Text(video.title)
                .font(.caption.weight(.medium))
                .foregroundStyle(.primary)
                .lineLimit(2)
                .frame(height: 34, alignment: .topLeading)

            let filterIntro = PiliPlusSettingsStore.shared.snapshot.filterIntro
            let cleanRcmd = filterIntro && (video.rcmdReason == "热门推荐" || video.rcmdReason == "猜你喜欢") ? "" : video.rcmdReason
            let displayAuthor = filterIntro && video.authorName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "UP 主" : video.authorName
            HStack(spacing: 4) {
                if !cleanRcmd.isEmpty {
                    Text(cleanRcmd)
                        .font(.system(size: 9.5, weight: .medium))
                        .foregroundStyle(.orange)
                        .padding(.horizontal, 4)
                        .padding(.vertical, 1)
                        .background(.orange.opacity(0.14), in: RoundedRectangle(cornerRadius: 3))
                        .lineLimit(1)
                } else {
                    Image(systemName: "person.crop.square")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Text(displayAuthor)
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer(minLength: 2)
                Button(action: onOpenShareSheet) {
                    Image(systemName: "paperplane.fill")
                        .font(.caption)
                        .foregroundStyle(biliPink)
                        .padding(4)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(6)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .contentShape(Rectangle())
        .onTapGesture(perform: onOpen)
        .contextMenu {
            if !quickGroups.isEmpty {
                Section("一键分享到快速分组") {
                    ForEach(quickGroups) { grp in
                        Button {
                            onOneTapGroup(grp)
                        } label: {
                            Label("一键分享到「\(grp.name)」(\(grp.memberIDs.count))", systemImage: grp.symbol)
                        }
                    }
                }
            }
            Button(action: onOpenShareSheet) {
                Label("选择联系人/群聊分享…", systemImage: "paperplane.fill")
            }
            Button(action: onWatchLater) {
                Label("添加到稍后再看", systemImage: "clock.arrow.circlepath")
            }
            Button(action: onCopyLink) {
                Label("复制视频链接", systemImage: "doc.on.doc")
            }
            if let onDislike {
                Button(role: .destructive, action: onDislike) {
                    Label("不感兴趣 / 减少推荐", systemImage: "hand.thumbsdown")
                }
            }
        }
    }
}

// MARK: - Search View

@MainActor
struct PiliPlusSearchView: View {
    let initialQuery: String
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var query: String
    @State private var activeTab: PiliSearchTab = .all
    @State private var sortOrder: PiliSearchOrder = .totalrank
    @State private var durationFilter: PiliSearchDuration = .all
    @State private var tidFilter: Int = 0
    @State private var defaultSearchWord: String = "搜索视频、UP主、BV/cv/rl/ss/au/MA号"
    @State private var settings = PiliPlusSettingsStore.shared

    @State private var hotWords: [PiliSearchHotItem] = []
    @State private var suggestions: [String] = []
    @State private var history: [String] = UserDefaults.standard.stringArray(forKey: "litetalk.piliplus.searchHistory") ?? []
    @State private var hasSearched = false
    @State private var loading = false

    @State private var videoResults: [PiliVideoItem] = []
    @State private var bangumiResults: [PiliBangumiItem] = []
    @State private var userResults: [PiliSearchUserItem] = []
    @State private var liveResults: [PiliLiveRoomItem] = []
    @State private var articleResults: [PiliArticleListItem] = []
    @State private var allResult: PiliSearchAllResult?
    @State private var page = 1

    @State private var selectedVideo: PiliVideoItem?
    @State private var selectedLive: PiliLiveRoomItem?
    @State private var selectedArticle: PiliArticleListItem?
    @State private var selectedBangumiID: Int?
    @State private var selectedAudioID: Int?
    @State private var selectedArticleListID: Int?
    @State private var selectedMusicID: String?
    @State private var selectedUserMid: Int?
    @State private var sharePayload: PiliSharePayload?
    @State private var toastText: String?

    private var biliPink: Color { settings.accentColor }

    init(initialQuery: String, store: DemoStore, workspace: NativeWorkspace?) {
        self.initialQuery = initialQuery
        self.store = store
        self.workspace = workspace
        _query = State(initialValue: initialQuery)
    }

    var body: some View {
        VStack(spacing: 0) {
            searchBar
            if hasSearched {
                searchResultsView
            } else {
                searchDiscoverView
            }
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("搜索 Bilibili")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedVideo) { video in
            PiliPlusVideoDetailView(video: video, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedLive) { room in
            PiliPlusLivePlayerView(room: room, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedArticle) { art in
            PiliArticleReaderView(cvID: art.cvID, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedBangumiID) { sid in
            PiliPGCDetailView(seasonID: sid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedAudioID) { sid in
            PiliAudioPlayerView(sid: sid)
        }
        .navigationDestination(item: $selectedArticleListID) { rlID in
            PiliArticleListView(rlID: rlID, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedMusicID) { musicID in
            PiliBGMDetailView(musicID: musicID, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedUserMid) { mid in
            PiliPlusUserSpaceView(mid: mid, store: store, workspace: workspace)
        }
        .sheet(item: $sharePayload) { payload in
            PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                toastText = outcome.message
            }
        }
        .overlay(alignment: .bottom) {
            if let toastText {
                Text(toastText)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.84), in: Capsule())
                    .padding(.bottom, 20)
            }
        }
        .task {
            if settings.snapshot.showSearchDefaultWord {
                let word = await PiliPlusAPIClient.shared.fetchSearchDefaultWord()
                if !word.isEmpty { defaultSearchWord = word }
            }
            if settings.snapshot.showHotSearchRank && hotWords.isEmpty {
                hotWords = (try? await PiliPlusAPIClient.shared.fetchHotSearch()) ?? []
            }
            if !initialQuery.isEmpty && !hasSearched {
                await submitSearch(initialQuery)
            }
        }
    }

    private var searchBar: some View {
        HStack(spacing: 8) {
            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .foregroundStyle(.secondary)
                TextField(defaultSearchWord, text: $query)
                    .textInputAutocapitalization(.never)
                    .submitLabel(.search)
                    .onSubmit {
                        let target = query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? defaultSearchWord : query
                        Task { await submitSearch(target) }
                    }
                    .onChange(of: query) { _, val in
                        if val.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                            hasSearched = false
                            suggestions = []
                        } else if !hasSearched && settings.snapshot.showSearchSuggest {
                            Task {
                                suggestions = await PiliPlusAPIClient.shared.fetchSearchSuggest(term: val)
                            }
                        }
                    }
                if !query.isEmpty {
                    Button {
                        query = ""
                        hasSearched = false
                        suggestions = []
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 8)
            .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 10, style: .continuous))

            Button("搜索") {
                Task { await submitSearch(query) }
            }
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(biliPink)
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .background(Color(uiColor: .secondarySystemGroupedBackground))
    }

    private var searchDiscoverView: some View {
        List {
            if !suggestions.isEmpty {
                Section("搜索建议") {
                    ForEach(suggestions, id: \.self) { term in
                        Button {
                            Task { await submitSearch(term) }
                        } label: {
                            Label(term, systemImage: "magnifyingglass")
                        }
                    }
                }
            }

            if !history.isEmpty {
                Section {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(history, id: \.self) { term in
                                Button {
                                    Task { await submitSearch(term) }
                                } label: {
                                    Text(term)
                                        .font(.caption)
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(Color(uiColor: .secondarySystemFill), in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                    }
                } header: {
                    HStack {
                        Text("搜索历史")
                        Spacer()
                        Button("清空") {
                            history = []
                            UserDefaults.standard.removeObject(forKey: "litetalk.piliplus.searchHistory")
                        }
                        .font(.caption)
                    }
                }
            }

            if settings.snapshot.showHotSearchRank {
                Section {
                    NavigationLink("查看完整 B 站热搜榜") {
                        PiliSearchTrendingView { kw in
                            Task { await submitSearch(kw) }
                        }
                    }
                }
            }

            if settings.snapshot.showSearchDiscover && settings.snapshot.showHotSearchRank && settings.snapshot.showHotRcmd && !hotWords.isEmpty {
                Section("热搜榜") {
                    ForEach(Array(hotWords.prefix(20).enumerated()), id: \.element.id) { idx, item in
                        Button {
                            Task { await submitSearch(item.keyword) }
                        } label: {
                            HStack(spacing: 10) {
                                Text("\(idx + 1)")
                                    .font(.caption.weight(.bold))
                                    .foregroundStyle(idx < 3 ? biliPink : .secondary)
                                    .frame(width: 20)
                                Text(item.showName)
                                    .font(.subheadline)
                                    .foregroundStyle(.primary)
                                Spacer()
                            }
                        }
                    }
                }
            }
        }
        .listStyle(.insetGrouped)
    }

    private var searchResultsView: some View {
        VStack(spacing: 0) {
            Picker("类型", selection: $activeTab) {
                ForEach(PiliSearchTab.allCases) { t in
                    Text(t.title).tag(t)
                }
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 14)
            .padding(.vertical, 6)
            .background(Color(uiColor: .secondarySystemGroupedBackground))
            .onChange(of: activeTab) { _, _ in
                Task { await executeSearch(reset: true) }
            }

            if activeTab == .video {
                HStack(spacing: 12) {
                    Menu {
                        ForEach(PiliSearchOrder.allCases) { o in
                            Button(o.title) { sortOrder = o; Task { await executeSearch(reset: true) } }
                        }
                    } label: {
                        Label(sortOrder.title, systemImage: "arrow.up.arrow.down")
                    }
                    Menu {
                        ForEach(PiliSearchDuration.allCases) { d in
                            Button(d.title) { durationFilter = d; Task { await executeSearch(reset: true) } }
                        }
                    } label: {
                        Label(durationFilter.title, systemImage: "clock")
                    }
                    Menu {
                        Button("全部分区") { tidFilter = 0; Task { await executeSearch(reset: true) } }
                        Button("动画 (1)") { tidFilter = 1; Task { await executeSearch(reset: true) } }
                        Button("音乐 (3)") { tidFilter = 3; Task { await executeSearch(reset: true) } }
                        Button("游戏 (4)") { tidFilter = 4; Task { await executeSearch(reset: true) } }
                        Button("知识 (36)") { tidFilter = 36; Task { await executeSearch(reset: true) } }
                        Button("科技 (188)") { tidFilter = 188; Task { await executeSearch(reset: true) } }
                    } label: {
                        Label(tidFilter == 0 ? "分区" : "TID \(tidFilter)", systemImage: "line.3.horizontal.decrease.circle")
                    }
                    Spacer()
                }
                .font(.caption.weight(.medium))
                .padding(.horizontal, 14)
                .padding(.vertical, 6)
                .background(Color(uiColor: .secondarySystemGroupedBackground))
            }

            List {
                if loading && currentResultsCount == 0 {
                    ProgressView("正在搜索…")
                } else if currentResultsCount == 0 {
                    Text("没有找到相关结果")
                        .foregroundStyle(.secondary)
                } else {
                    switch activeTab {
                    case .all:
                        if let all = allResult {
                            if !all.users.isEmpty {
                                Section("相关用户") {
                                    ForEach(all.users.prefix(3)) { user in
                                        HStack(spacing: 12) {
                                            PiliRemoteImage(url: user.avatar, placeholderSymbol: "person.fill", cornerRadius: 20)
                                                .frame(width: 40, height: 40)
                                            VStack(alignment: .leading, spacing: 2) {
                                                Text(user.uname).font(.subheadline.weight(.semibold))
                                                Text("\(PiliFormat.count(user.fans))粉丝 · \(user.videos)投稿")
                                                    .font(.caption2)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                        .contentShape(Rectangle())
                                        .onTapGesture { selectedUserMid = user.mid }
                                    }
                                }
                            }
                            if !all.bangumi.isEmpty {
                                Section("相关番剧") {
                                    ForEach(all.bangumi.prefix(3)) { bgm in
                                        HStack(spacing: 10) {
                                            PiliRemoteImage(url: bgm.coverURL, cornerRadius: 8)
                                                .frame(width: 54, height: 72)
                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(bgm.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                                if !bgm.newEpDesc.isEmpty {
                                                    Text(bgm.newEpDesc).font(.caption).foregroundStyle(biliPink)
                                                }
                                            }
                                        }
                                        .contentShape(Rectangle())
                                        .onTapGesture { selectedBangumiID = bgm.seasonId }
                                    }
                                }
                            }
                            if !all.liveRooms.isEmpty {
                                Section("相关直播") {
                                    ForEach(all.liveRooms.prefix(3)) { room in
                                        HStack(spacing: 10) {
                                            PiliRemoteImage(url: room.coverURL.isEmpty ? room.face : room.coverURL, cornerRadius: 8)
                                                .frame(width: 96, height: 58)
                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(room.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                                Text("\(room.uname) · \(PiliFormat.count(room.online))人气")
                                                    .font(.caption2)
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                        .contentShape(Rectangle())
                                        .onTapGesture { selectedLive = room }
                                    }
                                }
                            }
                            Section("相关视频") {
                                ForEach(all.videos) { item in
                                    HStack(spacing: 10) {
                                        PiliRemoteImage(url: item.coverURL, cornerRadius: 8)
                                            .frame(width: 124, height: 76)
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text(item.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                            Spacer(minLength: 2)
                                            HStack {
                                                Text("\(item.authorName) · \(PiliFormat.count(item.viewCount))播放")
                                                    .lineLimit(1)
                                                Spacer()
                                                Button {
                                                    sharePayload = .video(item)
                                                } label: {
                                                    Image(systemName: "paperplane.fill")
                                                        .foregroundStyle(biliPink)
                                                        .padding(4)
                                                }
                                                .buttonStyle(.plain)
                                            }
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                        }
                                    }
                                    .contentShape(Rectangle())
                                    .onTapGesture { selectedVideo = item }
                                }
                            }
                        }
                    case .bangumi:
                        ForEach(bangumiResults) { bgm in
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: bgm.coverURL, cornerRadius: 8)
                                    .frame(width: 72, height: 96)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(bgm.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                    if !bgm.newEpDesc.isEmpty {
                                        Text(bgm.newEpDesc).font(.caption).foregroundStyle(biliPink)
                                    }
                                    if !bgm.score.isEmpty {
                                        Text(bgm.score).font(.caption2).foregroundStyle(.orange)
                                    }
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { selectedBangumiID = bgm.seasonId }
                        }
                    case .video:
                        ForEach(videoResults) { item in
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: item.coverURL, cornerRadius: 8)
                                    .frame(width: 124, height: 76)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.title)
                                        .font(.subheadline.weight(.medium))
                                        .lineLimit(2)
                                    Spacer(minLength: 2)
                                    HStack {
                                        Text("\(item.authorName) · \(PiliFormat.count(item.viewCount))播放")
                                            .lineLimit(1)
                                        Spacer()
                                        Button {
                                            sharePayload = .video(item)
                                        } label: {
                                            Image(systemName: "paperplane.fill")
                                                .foregroundStyle(biliPink)
                                                .padding(4)
                                        }
                                        .buttonStyle(.plain)
                                    }
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { selectedVideo = item }
                        }
                    case .user:
                        ForEach(userResults) { user in
                            HStack(spacing: 12) {
                                PiliRemoteImage(url: user.avatar, placeholderSymbol: "person.fill", cornerRadius: 22)
                                    .frame(width: 44, height: 44)
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(user.uname).font(.subheadline.weight(.semibold))
                                    Text("\(PiliFormat.count(user.fans))粉丝 · \(user.videos)投稿")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { selectedUserMid = user.mid }
                        }
                    case .live:
                        ForEach(liveResults) { room in
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: room.coverURL.isEmpty ? room.face : room.coverURL, cornerRadius: 8)
                                    .frame(width: 112, height: 68)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(room.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                    Text("\(room.uname) · \(PiliFormat.count(room.online))人气")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { selectedLive = room }
                        }
                    case .article:
                        ForEach(articleResults) { art in
                            VStack(alignment: .leading, spacing: 4) {
                                Text(art.title).font(.subheadline.weight(.medium)).lineLimit(2)
                                Text("\(art.authorName) · \(PiliFormat.count(art.viewCount))阅读")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            .contentShape(Rectangle())
                            .onTapGesture { selectedArticle = art }
                        }
                    }

                    Button("加载更多") {
                        Task { await executeSearch(reset: false) }
                    }
                }
            }
            .listStyle(.plain)
        }
    }

    private var currentResultsCount: Int {
        switch activeTab {
        case .all:
            (allResult?.videos.count ?? 0) + (allResult?.bangumi.count ?? 0) + (allResult?.users.count ?? 0) + (allResult?.liveRooms.count ?? 0)
        case .video: videoResults.count
        case .bangumi: bangumiResults.count
        case .user: userResults.count
        case .live: liveResults.count
        case .article: articleResults.count
        }
    }

    private func submitSearch(_ raw: String) async {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        query = trimmed
        // Direct BV / cv / av match
        if let bvMatch = trimmed.range(of: "BV[0-9A-Za-z]{10}", options: .regularExpression) {
            let bvid = String(trimmed[bvMatch])
            selectedVideo = PiliVideoItem(aid: 0, bvid: bvid, title: bvid, coverURL: "", authorName: "")
            return
        }
        if trimmed.lowercased().hasPrefix("cv"), let cvID = Int(trimmed.dropFirst(2)) {
            selectedArticle = PiliArticleListItem(cvID: cvID, title: trimmed, summary: "", coverURL: "", authorName: "", viewCount: 0, likeCount: 0)
            return
        }
        if trimmed.lowercased().hasPrefix("av"), let aid = Int(trimmed.dropFirst(2)) {
            selectedVideo = PiliVideoItem(aid: aid, bvid: "", title: trimmed, coverURL: "", authorName: "")
            return
        }
        if trimmed.lowercased().hasPrefix("ss"), let sid = Int(trimmed.dropFirst(2)) {
            selectedBangumiID = sid
            return
        }
        if trimmed.lowercased().hasPrefix("au"), let sid = Int(trimmed.dropFirst(2)) {
            selectedAudioID = sid
            return
        }
        if trimmed.lowercased().hasPrefix("rl"), let rlID = Int(trimmed.dropFirst(2)) {
            selectedArticleListID = rlID
            return
        }
        if trimmed.uppercased().hasPrefix("MA"), trimmed.count > 2, trimmed.dropFirst(2).allSatisfy(\.isNumber) {
            selectedMusicID = "MA" + trimmed.dropFirst(2)
            return
        }
        if trimmed.lowercased().hasPrefix("bgm:") {
            let musicID = String(trimmed.dropFirst(4)).trimmingCharacters(in: .whitespacesAndNewlines)
            if !musicID.isEmpty {
                selectedMusicID = musicID
                return
            }
        }
        if settings.snapshot.recordSearchHistory {
            history.removeAll { $0 == trimmed }
            history.insert(trimmed, at: 0)
            if history.count > 15 { history = Array(history.prefix(15)) }
            UserDefaults.standard.set(history, forKey: "litetalk.piliplus.searchHistory")
        }
        hasSearched = true
        await executeSearch(reset: true)
    }

    private func executeSearch(reset: Bool) async {
        let targetPage = reset ? 1 : page + 1
        loading = true
        defer { loading = false }
        do {
            switch activeTab {
            case .all:
                let res = try await PiliPlusAPIClient.shared.searchAllMixed(keyword: query, page: targetPage)
                if reset || allResult == nil {
                    allResult = res
                } else {
                    allResult?.videos.append(contentsOf: res.videos)
                }
            case .video:
                let list = try await PiliPlusAPIClient.shared.searchVideosFiltered(
                    keyword: query,
                    order: sortOrder,
                    duration: durationFilter,
                    tids: tidFilter,
                    page: targetPage
                )
                if reset { videoResults = list } else { videoResults.append(contentsOf: list) }
            case .bangumi:
                let list = try await PiliPlusAPIClient.shared.searchBangumi(keyword: query, page: targetPage)
                if reset { bangumiResults = list } else { bangumiResults.append(contentsOf: list) }
            case .user:
                let list = try await PiliPlusAPIClient.shared.searchUsers(keyword: query, page: targetPage)
                if reset { userResults = list } else { userResults.append(contentsOf: list) }
            case .live:
                let list = try await PiliPlusAPIClient.shared.searchLiveRooms(keyword: query, page: targetPage)
                if reset { liveResults = list } else { liveResults.append(contentsOf: list) }
            case .article:
                let list = try await PiliPlusAPIClient.shared.searchArticles(keyword: query, page: targetPage)
                if reset { articleResults = list } else { articleResults.append(contentsOf: list) }
            }
            page = targetPage
        } catch {
            toastText = error.localizedDescription
        }
    }
}

// MARK: - User Space & Login Sheet

@MainActor
struct PiliPlusUserSpaceView: View {
    let mid: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    var body: some View {
        PiliPlusFullUserSpaceView(mid: mid, store: store, workspace: workspace)
    }
}

@MainActor
struct PiliPlusLoginSheet: View {
    let onSignedIn: (PiliAccountSession) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var mode = 0 // 0: Web扫码, 1: TV扫码, 2: 密码, 3: 短信, 4: Cookie
    @State private var qrURL = ""
    @State private var qrKey = ""
    @State private var statusText = "正在获取登录二维码…"
    @State private var cookieInput = ""
    @State private var pwdUsername = ""
    @State private var pwdPassword = ""
    @State private var pwdChallenge = ""
    @State private var pwdRecaptchaToken = ""
    @State private var safeCenterTmpCode = ""
    @State private var safeCenterPhoneHint = ""
    @State private var safeCenterCaptchaKey = ""
    @State private var safeCenterSMSCode = ""
    @State private var tel = ""
    @State private var smsCode = ""
    @State private var captchaKey = ""
    @State private var geetestValidate = ""
    @State private var geetestSeccode = ""
    @State private var geetestGT = ""
    @State private var showGeetestSheet = false
    @State private var geetestForPassword = false
    @State private var captchaToken = ""
    @State private var captchaChallenge = ""
    @State private var submitting = false
    @State private var pollTask: Task<Void, Never>?

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)
    private let loginModes: [(Int, String)] = [
        (0, "Web扫码"),
        (1, "TV扫码(App)"),
        (2, "密码登录"),
        (3, "短信(极验)"),
        (4, "Cookie"),
    ]

    var body: some View {
        NavigationStack {
            VStack(spacing: 14) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(loginModes, id: \.0) { item in
                            let selected = mode == item.0
                            Button(item.1) {
                                mode = item.0
                            }
                            .font(.caption.weight(selected ? .semibold : .regular))
                            .foregroundStyle(selected ? .white : .primary)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(selected ? biliPink : Color(uiColor: .secondarySystemFill), in: Capsule())
                        }
                    }
                    .padding(.horizontal)
                }
                .onChange(of: mode) { _, next in
                    pollTask?.cancel()
                    if next == 0 {
                        Task { await startQRLogin() }
                    } else if next == 1 {
                        Task { await startTVQRLogin() }
                    } else if next == 2 {
                        statusText = "输入账号密码进行 RSA 加密登录（支持风控短信安全验证）"
                    } else if next == 3 {
                        statusText = "请先申请极验风控参数，再发送短信验证码"
                    } else {
                        statusText = "粘贴包含 SESSDATA、bili_jct 的 Cookie"
                    }
                }

                if mode == 0 || mode == 1 {
                    Spacer()
                    if let qrImage = makeQRImage(from: qrURL) {
                        Image(uiImage: qrImage)
                            .interpolation(.none)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 220, height: 220)
                            .padding(14)
                            .background(.white, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                            .shadow(radius: 4)
                    } else {
                        ProgressView()
                            .frame(width: 220, height: 220)
                    }
                    Text(statusText)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal)
                    Button("刷新二维码") {
                        Task {
                            if mode == 0 {
                                await startQRLogin()
                            } else {
                                await startTVQRLogin()
                            }
                        }
                    }
                    .buttonStyle(.bordered)
                    Spacer()
                } else if mode == 2 {
                    Form {
                        Section("B 站账号密码登录（OAuth2 RSA）") {
                            TextField("手机号或邮箱", text: $pwdUsername)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                            SecureField("登录密码", text: $pwdPassword)
                            Button("登录并保存") {
                                Task { await loginWithPassword() }
                            }
                            .disabled(submitting || pwdUsername.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || pwdPassword.isEmpty)
                        }

                        if !safeCenterTmpCode.isEmpty {
                            Section("安全中心手机验证（\(safeCenterPhoneHint.isEmpty ? "已绑定手机" : safeCenterPhoneHint)）") {
                                Button("1. 发送风控验证短信") {
                                    Task {
                                        do {
                                            safeCenterCaptchaKey = try await PiliPlusAPIClient.shared.sendSafeCenterSMS(tmpCode: safeCenterTmpCode)
                                            statusText = "安全验证短信已发送，请查收并输入验证码"
                                        } catch {
                                            statusText = error.localizedDescription
                                        }
                                    }
                                }
                                TextField("6 位短信验证码", text: $safeCenterSMSCode)
                                    .keyboardType(.numberPad)
                                Button("2. 验证并完成登录") {
                                    Task { await completeSafeCenterLogin() }
                                }
                                .disabled(submitting || safeCenterCaptchaKey.isEmpty || safeCenterSMSCode.isEmpty)
                            }
                        }

                        Section {
                            Text(statusText).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                } else if mode == 3 {
                    Form {
                        Section("手机号与验证码") {
                            TextField("大陆手机号（+86）", text: $tel)
                                .keyboardType(.phonePad)
                            Button("1. 申请风控校验并完成极验") {
                                Task {
                                    do {
                                        let cap = try await PiliPlusAPIClient.shared.requestSMSLoginCaptcha()
                                        captchaToken = cap.recaptchaToken
                                        captchaChallenge = cap.geetestChallenge
                                        geetestGT = cap.geetestGT
                                        geetestForPassword = false
                                        if !cap.geetestGT.isEmpty && !cap.geetestChallenge.isEmpty {
                                            showGeetestSheet = true
                                        }
                                        statusText = "已获取极验参数（challenge: \(cap.geetestChallenge.prefix(8))...）"
                                    } catch { statusText = error.localizedDescription }
                                }
                            }
                            TextField("极验 validate（可选）", text: $geetestValidate)
                            TextField("极验 seccode（可选）", text: $geetestSeccode)
                            Button("2. 发送短信验证码") {
                                Task {
                                    do {
                                        captchaKey = try await PiliPlusAPIClient.shared.sendSMSLoginCode(
                                            tel: tel,
                                            token: captchaToken,
                                            challenge: captchaChallenge,
                                            validate: geetestValidate,
                                            seccode: geetestSeccode
                                        )
                                        statusText = "短信验证码已发送"
                                    } catch { statusText = error.localizedDescription }
                                }
                            }
                            .disabled(tel.isEmpty || captchaToken.isEmpty)
                            TextField("短信验证码", text: $smsCode)
                                .keyboardType(.numberPad)
                        }
                        Section {
                            Text(statusText).font(.caption).foregroundStyle(.secondary)
                            Button("登录并保存") {
                                Task { await loginWithSMS() }
                            }
                            .disabled(submitting || captchaKey.isEmpty || smsCode.isEmpty)
                        }
                    }
                } else {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("粘贴包含 SESSDATA、bili_jct 的完整 Cookie 字符串：")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        TextEditor(text: $cookieInput)
                            .frame(height: 150)
                            .padding(8)
                            .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 10))
                        Text(statusText)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Button {
                            Task { await loginWithCookie() }
                        } label: {
                            HStack {
                                Spacer()
                                if submitting { ProgressView().tint(.white) }
                                Text("验证并保存登录")
                                    .font(.subheadline.weight(.semibold))
                                Spacer()
                            }
                            .padding(.vertical, 10)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(biliPink)
                        .disabled(submitting || cookieInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    .padding(.horizontal)
                    Spacer()
                }
            }
            .padding(.top, 12)
            .navigationTitle("登录 Bilibili")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            .task { await startQRLogin() }
            .onDisappear { pollTask?.cancel() }
            .sheet(isPresented: $showGeetestSheet) {
                let targetChallenge = geetestForPassword ? pwdChallenge : captchaChallenge
                PiliGeetestCaptchaSheet(gt: geetestGT, challenge: targetChallenge) { val, sec in
                    if geetestForPassword {
                        Task { await loginWithPassword(validate: val, seccode: sec) }
                    } else {
                        geetestValidate = val
                        geetestSeccode = sec
                        statusText = "极验完成，可直接点击发送短信验证码"
                    }
                }
            }
        }
    }

    private func startQRLogin() async {
        pollTask?.cancel()
        statusText = "正在获取 Web 登录二维码…"
        do {
            let qr = try await PiliPlusAPIClient.shared.generateWebQRCode()
            qrURL = qr.url
            qrKey = qr.qrcodeKey
            statusText = "请使用哔哩哔哩 App 扫描 Web 二维码登录"
            pollTask = Task {
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(2))
                    guard !Task.isCancelled else { break }
                    do {
                        switch try await PiliPlusAPIClient.shared.pollWebQRCode(qrcodeKey: qr.qrcodeKey) {
                        case .waitingScan:
                            statusText = "等待扫描二维码…"
                        case .scannedNeedConfirm:
                            statusText = "已扫码，请在手机上点击确认登录"
                        case .expired:
                            statusText = "二维码已过期，请点击刷新"
                            return
                        case .succeeded(let session):
                            let creds = await PiliPlusAPIClient.shared.currentCredentials()
                            PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
                            onSignedIn(session)
                            dismiss()
                            return
                        }
                    } catch {
                        statusText = error.localizedDescription
                        return
                    }
                }
            }
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func startTVQRLogin() async {
        pollTask?.cancel()
        qrURL = ""
        statusText = "正在获取 TV / App 授权二维码（可获取 access_key）…"
        do {
            let qr = try await PiliPlusAPIClient.shared.generateTVQRCode()
            qrURL = qr.url
            statusText = "请使用哔哩哔哩 App 扫码确认（同时同步 Cookie 与 App Token）"
            pollTask = Task {
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(2))
                    guard !Task.isCancelled else { break }
                    do {
                        let res = try await PiliPlusAPIClient.shared.pollTVQRCode(authCode: qr.authCode)
                        if res.status == 0, let session = res.session {
                            let creds = await PiliPlusAPIClient.shared.currentCredentials()
                            PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
                            onSignedIn(session)
                            dismiss()
                            return
                        } else if res.status == 86038 {
                            statusText = "TV 二维码已过期，请点击刷新"
                            return
                        } else if res.status == 86090 {
                            statusText = "已扫码，请在手机上确认登录…"
                        } else if !res.message.isEmpty && res.status != 86039 {
                            statusText = res.message
                        }
                    } catch {
                        statusText = error.localizedDescription
                        return
                    }
                }
            }
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func loginWithPassword(validate: String = "", seccode: String = "") async {
        submitting = true
        defer { submitting = false }
        do {
            let outcome = try await PiliPlusAPIClient.shared.loginWithPassword(
                username: pwdUsername.trimmingCharacters(in: .whitespacesAndNewlines),
                password: pwdPassword,
                challenge: validate.isEmpty ? "" : pwdChallenge,
                validate: validate,
                seccode: seccode,
                recaptchaToken: validate.isEmpty ? "" : pwdRecaptchaToken
            )
            switch outcome {
            case .succeeded(let session):
                let creds = await PiliPlusAPIClient.shared.currentCredentials()
                PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
                onSignedIn(session)
                dismiss()
            case .needCaptcha(let gt, let ch, let tk):
                geetestGT = gt
                pwdChallenge = ch
                pwdRecaptchaToken = tk
                geetestForPassword = true
                showGeetestSheet = true
                statusText = "请完成极验安全校验"
            case .needSafeCenter(let tmpCode, _):
                safeCenterTmpCode = tmpCode
                safeCenterPhoneHint = (try? await PiliPlusAPIClient.shared.fetchSafeCenterUserInfo(tmpCode: tmpCode)) ?? ""
                statusText = "检测到新设备/风控验证，请通过下方手机验证码完成登录"
            }
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func completeSafeCenterLogin() async {
        submitting = true
        defer { submitting = false }
        do {
            let code = try await PiliPlusAPIClient.shared.verifySafeCenterSMS(
                tmpCode: safeCenterTmpCode,
                captchaKey: safeCenterCaptchaKey,
                code: safeCenterSMSCode.trimmingCharacters(in: .whitespacesAndNewlines)
            )
            let session = try await PiliPlusAPIClient.shared.exchangeSafeCenterOAuth2(code: code)
            let creds = await PiliPlusAPIClient.shared.currentCredentials()
            PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
            onSignedIn(session)
            dismiss()
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func loginWithSMS() async {
        submitting = true
        defer { submitting = false }
        do {
            let session = try await PiliPlusAPIClient.shared.loginWithSMSCode(tel: tel, code: smsCode, captchaKey: captchaKey)
            let creds = await PiliPlusAPIClient.shared.currentCredentials()
            PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
            onSignedIn(session)
            dismiss()
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func loginWithCookie() async {
        submitting = true
        defer { submitting = false }
        do {
            let session = try await PiliPlusAPIClient.shared.importCookieString(cookieInput)
            let creds = await PiliPlusAPIClient.shared.currentCredentials()
            PiliMultiAccountStore.shared.saveCurrent(session: session, credentials: creds)
            onSignedIn(session)
            dismiss()
        } catch {
            statusText = error.localizedDescription
        }
    }

    private func makeQRImage(from string: String) -> UIImage? {
        guard !string.isEmpty else { return nil }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(string.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        let ctx = CIContext()
        guard let cg = ctx.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cg)
    }
}
