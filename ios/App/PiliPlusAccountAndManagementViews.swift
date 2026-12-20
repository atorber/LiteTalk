import PhotosUI
import SwiftUI

// MARK: - Complete UP User Space (Multi-Tab + Search + Relations + Blacklist)

@MainActor
struct PiliPlusFullUserSpaceView: View {
    let mid: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var profile: PiliUserProfile?
    @State private var activeTab: Int = {
        switch PiliPlusSettingsStore.shared.snapshot.defaultMemberTabRaw {
        case "contribute": return 0
        case "dynamics": return 1
        case "favorite": return 6
        default: return 13
        }
    }() // 13:主页 0:投稿 1:动态 14:图文 ...
    @State private var searchQuery = ""
    @State private var overview: PiliMemberSpaceOverview?
    @State private var spaceOpusItems: [PiliMemberOpusItem] = []
    @State private var selectedOpusID: String?
    @State private var spaceLiveRoom: PiliLiveRoomItem?
    @State private var videos: [PiliVideoItem] = []
    @State private var dynamics: [PiliDynamicItem] = []
    @State private var seasons: [PiliUGCSeason] = []
    @State private var articles: [PiliArticleListItem] = []
    @State private var bangumi: [PiliBangumiItem] = []
    @State private var likedOrCoined: [PiliVideoItem] = []
    @State private var publicFavs: [PiliFavFolder] = []
    @State private var audios: [PiliAudioTrack] = []
    @State private var cheeses: [PiliSubscriptionItem] = []
    @State private var comics: [PiliComicItem] = []
    @State private var guards: [PiliGuardMember] = []
    @State private var shops: [PiliShopItem] = []
    @State private var chargingVideos: [PiliVideoItem] = []
    @State private var followTags: [PiliFollowTag] = []
    @State private var assignedTagIDs: Set<Int> = []
    @State private var showTagAssignSheet = false
    @State private var isSpecialFollow = false
    @State private var videoPage = 1
    @State private var hasMoreVideos = true

    @State private var selectedVideo: PiliVideoItem?
    @State private var selectedDynamic: PiliDynamicItem?
    @State private var selectedArticle: PiliArticleListItem?
    @State private var selectedBangumi: PiliBangumiItem?
    @State private var selectedAudioID: Int?
    @State private var selectedCheeseID: Int?
    @State private var selectedFavFolder: PiliFavFolder?
    @State private var videoOrder = "pubdate"
    @State private var realName: String = ""
    @State private var shopURL: String?
    @State private var whisperSession: PiliWhisperSession?
    @State private var loading = false
    @State private var toast: String?

    private var biliPink: Color { PiliPlusSettingsStore.shared.accentColor }

    var body: some View {
        VStack(spacing: 0) {
            if let profile {
                headerCard(profile)
            }
            tabPicker
            if activeTab <= 1 {
                HStack(spacing: 8) {
                    TextField(activeTab == 0 ? "搜索 TA 的投稿..." : "搜索 TA 的动态...", text: $searchQuery)
                        .textFieldStyle(.roundedBorder)
                        .onSubmit { Task { await loadCurrentTab() } }
                    Button("搜索") { Task { await loadCurrentTab() } }
                        .font(.caption.weight(.semibold))
                    if activeTab == 0 {
                        Menu {
                            Button("最新发布") { videoOrder = "pubdate"; Task { await loadCurrentTab() } }
                            Button("最多播放") { videoOrder = "click"; Task { await loadCurrentTab() } }
                            Button("最多收藏") { videoOrder = "stow"; Task { await loadCurrentTab() } }
                        } label: {
                            Image(systemName: "arrow.up.arrow.down")
                                .padding(6)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
            }
            contentList
        }
        .navigationTitle(profile?.name ?? "UP 主空间")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button("设置关注分组") {
                        Task {
                            followTags = (try? await PiliPlusAPIClient.shared.fetchFollowTags()) ?? []
                            showTagAssignSheet = true
                        }
                    }
                    NavigationLink("共同关注与 TA 关注的 UP") {
                        PiliCommonFollowsView(targetMid: mid, store: store, workspace: workspace)
                    }
                    NavigationLink("TA 的充电榜") {
                        PiliUpowerRankView(upMid: mid, store: store, workspace: workspace)
                    }
                    Button("查看官方认证实名") {
                        Task {
                            let name = await PiliPlusAPIClient.shared.fetchUserRealName(mid: mid)
                            realName = name
                            toast = name.isEmpty ? "该账号未公开实名认证信息" : "认证主体：\(name)"
                        }
                    }
                    Button("发起 B 站私信") {
                        whisperSession = PiliWhisperSession(
                            talkerID: Int64(mid), sessionType: 1,
                            talkerName: profile?.name ?? "UID \(mid)",
                            talkerAvatar: profile?.face ?? "",
                            lastMessagePreview: "", lastTimeSeconds: 0,
                            unreadCount: 0, isTop: false, isDoNotDisturb: false
                        )
                    }
                    Button("加入黑名单", role: .destructive) {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.modifyBlacklist(mid: mid, block: true)
                                toast = "已加入黑名单"
                            } catch { toast = error.localizedDescription }
                        }
                    }
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
            }
        }
        .sheet(isPresented: $showTagAssignSheet) {
            followTagAssignSheet
        }
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedDynamic) { d in
            PiliDynamicDetailView(dynamic: d, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedArticle) { a in
            PiliArticleReaderView(cvID: a.cvID, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedBangumi) { b in
            PiliPGCDetailView(seasonID: b.seasonId, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedAudioID) { sid in
            PiliAudioPlayerView(sid: sid)
        }
        .navigationDestination(item: $selectedCheeseID) { sid in
            PiliCheeseDetailView(seasonID: sid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedFavFolder) { fav in
            PiliPublicFavDetailView(folder: fav, store: store, workspace: workspace)
        }
        .navigationDestination(item: $shopURL) { url in
            PiliBuiltInBrowserView(urlString: url)
        }
        .navigationDestination(item: $whisperSession) { s in
            PiliWhisperChatView(session: s)
        }
        .navigationDestination(item: $selectedOpusID) { oid in
            PiliOpusDetailView(opusID: oid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $spaceLiveRoom) { rm in
            PiliPlusLivePlayerView(room: rm, store: store, workspace: workspace)
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast).font(.caption).foregroundStyle(Color.white).padding(10).background(.black.opacity(0.82), in: Capsule()).padding(.bottom, 16)
            }
        }
        .task {
            profile = try? await PiliPlusAPIClient.shared.fetchUserProfile(mid: mid)
            await loadCurrentTab()
        }
    }

    private func headerCard(_ profile: PiliUserProfile) -> some View {
        HStack(spacing: 12) {
            PiliRemoteImage(url: profile.face, placeholderSymbol: "person.fill", cornerRadius: 28)
                .frame(width: 56, height: 56)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Text(profile.name).font(.headline)
                    if !profile.vipLabel.isEmpty {
                        Text(profile.vipLabel)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(biliPink)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(biliPink.opacity(0.14), in: Capsule())
                    }
                }
                Text("Lv\(profile.level) · \(PiliFormat.count(profile.followerCount))粉丝 · \(profile.followingCount)关注")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if !profile.sign.isEmpty {
                    Text(profile.sign).font(.caption2).foregroundStyle(.secondary).lineLimit(2)
                }
                if !realName.isEmpty {
                    Text("实名认证：\(realName)").font(.caption2).foregroundStyle(.orange)
                }
            }
            Spacer()
            VStack(alignment: .trailing, spacing: 6) {
                Button {
                    Task {
                        let next = !profile.isFollowing
                        do {
                            try await PiliPlusAPIClient.shared.modifyRelation(mid: mid, follow: next)
                            self.profile?.isFollowing = next
                            if !next { isSpecialFollow = false }
                            toast = next ? "已关注" : "已取消关注"
                        } catch { toast = error.localizedDescription }
                    }
                } label: {
                    Text(profile.isFollowing ? "已关注" : "+ 关注")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(profile.isFollowing ? Color(uiColor: .secondarySystemFill) : biliPink, in: Capsule())
                        .foregroundStyle(profile.isFollowing ? Color.primary : Color.white)
                }
                .buttonStyle(.plain)

                if profile.isFollowing {
                    Button(isSpecialFollow ? "已特别关注" : "设特别关注") {
                        Task {
                            let next = !isSpecialFollow
                            do {
                                try await PiliPlusAPIClient.shared.modifySpecialFollow(mid: mid, add: next)
                                isSpecialFollow = next
                                toast = next ? "已设为特别关注" : "已取消特别关注"
                            } catch { toast = error.localizedDescription }
                        }
                    }
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(isSpecialFollow ? biliPink : .secondary)
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(12)
        .background(Color(uiColor: .secondarySystemGroupedBackground))
    }

    private var tabPicker: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                let rawTabs: [(Int, String)] = [
                    (13, "主页"),
                    (0, "投稿"),
                    (1, "动态"),
                    (14, "图文"),
                    (2, "合集"),
                    (3, "专栏"),
                    (4, "追番"),
                    (5, "赞/币"),
                    (6, "收藏"),
                    (7, "音频"),
                    (8, "课堂"),
                    (9, "漫画"),
                    (10, "大航海"),
                    (11, "小店"),
                    (12, "充电专属"),
                ]
                let tabs = rawTabs.filter { settings.snapshot.showMemberShop || $0.0 != 11 }
                ForEach(tabs, id: \.0) { idx, title in
                    let active = activeTab == idx
                    Button(title) {
                        activeTab = idx
                        Task { await loadCurrentTab() }
                    }
                    .font(.caption.weight(active ? .semibold : .regular))
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(active ? biliPink : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                    .foregroundStyle(active ? Color.white : Color.primary)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
    }

    private var contentList: some View {
        List {
            if loading {
                ProgressView("加载中...")
            } else {
                switch activeTab {
                case 0:
                    if !videos.isEmpty {
                        Button {
                            guard let first = videos.first else { return }
                            PiliMediaListQueue.shared.setQueue(title: "\(profile?.name ?? "UP") 的投稿", videos: videos, currentBVID: first.bvid)
                            selectedVideo = first
                        } label: {
                            Label("全部连播（\(videos.count) 个投稿）", systemImage: "play.square.stack.fill")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(biliPink)
                        }
                    }
                    ForEach(videos) { item in
                        Button { selectedVideo = item } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: item.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                                    Text("\(PiliFormat.count(item.viewCount))播放 · \(PiliFormat.duration(item.durationSeconds))")
                                        .font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                    if hasMoreVideos && !videos.isEmpty {
                        Button("加载更多投稿") {
                            Task { await loadMoreUserVideos() }
                        }
                    }
                case 1:
                    ForEach(dynamics) { dyn in
                        Button { selectedDynamic = dyn } label: {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(dyn.pubTime + " " + dyn.pubAction).font(.caption2).foregroundStyle(.secondary)
                                Text(dyn.text.isEmpty ? (dyn.video?.title ?? "动态") : dyn.text)
                                    .font(.subheadline).foregroundStyle(.primary).lineLimit(3)
                            }
                        }
                    }
                case 2:
                    ForEach(seasons) { s in
                        DisclosureGroup("\(s.title)（\(s.epCount)）") {
                            ForEach(s.episodes) { ep in
                                Button(ep.title) {
                                    selectedVideo = PiliVideoItem(
                                        aid: ep.aid, bvid: ep.bvid, cid: ep.cid, title: ep.title,
                                        coverURL: ep.coverURL, authorName: profile?.name ?? "", authorMid: mid, durationSeconds: ep.duration
                                    )
                                }
                            }
                        }
                    }
                case 3:
                    ForEach(articles) { art in
                        Button { selectedArticle = art } label: {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(art.title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                Text(art.summary).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                            }
                        }
                    }
                case 4:
                    ForEach(bangumi) { bg in
                        Button { selectedBangumi = bg } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: bg.coverURL, cornerRadius: 6).frame(width: 56, height: 74)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(bg.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary)
                                    Text(bg.newEpDesc).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                case 5:
                    ForEach(likedOrCoined) { v in
                        Button { selectedVideo = v } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(v.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                Text("\(PiliFormat.count(v.viewCount))播放").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                case 6:
                    ForEach(publicFavs) { fav in
                        Button {
                            selectedFavFolder = fav
                        } label: {
                            HStack {
                                Text(fav.title).font(.subheadline).foregroundStyle(.primary)
                                Spacer()
                                Text("\(fav.mediaCount)").font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                case 7:
                    ForEach(audios) { au in
                        Button { selectedAudioID = au.sid } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: au.coverURL, cornerRadius: 6).frame(width: 44, height: 44)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(au.title).font(.subheadline).foregroundStyle(.primary)
                                    Text(au.author).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                case 8:
                    ForEach(cheeses) { ch in
                        Button { selectedCheeseID = ch.seasonID } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: ch.coverURL, cornerRadius: 6).frame(width: 84, height: 52)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(ch.title).font(.subheadline).foregroundStyle(.primary)
                                    Text("\(ch.mediaCount) 节").font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                case 9:
                    ForEach(comics) { c in
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: c.coverURL, cornerRadius: 6).frame(width: 52, height: 70)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(c.title).font(.subheadline)
                                Text("\(c.styles) · \(c.lastShortTitle)").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                case 10:
                    ForEach(guards) { g in
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: g.face, cornerRadius: 16).frame(width: 32, height: 32)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(g.username).font(.subheadline)
                                if !g.medalName.isEmpty {
                                    Text("[\(g.medalName) Lv\(g.medalLevel)]").font(.caption2).foregroundStyle(.orange)
                                }
                            }
                        }
                    }
                case 11:
                    ForEach(shops) { sp in
                        Button {
                            if !sp.jumpURL.isEmpty { shopURL = sp.jumpURL }
                        } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: sp.coverURL, cornerRadius: 6).frame(width: 56, height: 56)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(sp.title).font(.subheadline).foregroundStyle(.primary)
                                    Text(sp.priceDesc).font(.caption).foregroundStyle(.pink)
                                }
                            }
                        }
                    }
                case 12:
                    ForEach(chargingVideos) { item in
                        Button { selectedVideo = item } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: item.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                                    Text("充电专属 · \(PiliFormat.count(item.viewCount))播放")
                                        .font(.caption2).foregroundStyle(.orange)
                                }
                            }
                        }
                    }
                case 13:
                    if let overview {
                        if overview.liveRoomID > 0 {
                            Button {
                                spaceLiveRoom = PiliLiveRoomItem(
                                    roomid: overview.liveRoomID, uid: mid, title: overview.liveTitle,
                                    uname: profile?.name ?? "", face: profile?.face ?? "", coverURL: "",
                                    areaName: "直播", parentAreaName: "", online: 0
                                )
                            } label: {
                                Label("正在直播：\(overview.liveTitle)", systemImage: "dot.radiowaves.left.and.right")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(biliPink)
                            }
                        }
                        if !overview.reserves.isEmpty {
                            Section("Ta 的预约活动") {
                                ForEach(overview.reserves) { r in
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(r.title).font(.subheadline.weight(.medium))
                                            Text("\(r.startText) · \(r.total) 人预约").font(.caption2).foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                        Button(r.isFollow ? "已预约" : "预约") {
                                            Task {
                                                try? await PiliPlusAPIClient.shared.toggleSpaceReserve(sid: r.sid, isFollow: r.isFollow)
                                                await loadCurrentTab()
                                            }
                                        }
                                        .buttonStyle(.bordered)
                                        .tint(r.isFollow ? .secondary : biliPink)
                                    }
                                }
                            }
                        }
                        if let top = overview.topVideo {
                            Section("置顶代表作") {
                                Button { selectedVideo = top } label: {
                                    HStack(spacing: 10) {
                                        PiliRemoteImage(url: top.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text(top.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                            Text("\(PiliFormat.count(top.viewCount))播放").font(.caption2).foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                        }
                        Section("主页精选视频（含 \(overview.storyCount) 个竖屏短片）") {
                            ForEach(overview.featuredVideos) { item in
                                Button { selectedVideo = item } label: {
                                    HStack(spacing: 10) {
                                        PiliRemoteImage(url: item.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text(item.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                            Text("\(PiliFormat.count(item.viewCount))播放 · \(PiliFormat.duration(item.durationSeconds))").font(.caption2).foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text("暂无空间主页数据").font(.caption).foregroundStyle(.secondary)
                    }
                default:
                    if spaceOpusItems.isEmpty {
                        Text("暂无图文 Opus 内容").font(.caption).foregroundStyle(.secondary)
                    } else {
                        ForEach(spaceOpusItems) { op in
                            Button { selectedOpusID = op.opusID } label: {
                                HStack(spacing: 10) {
                                    if !op.coverURL.isEmpty {
                                        PiliRemoteImage(url: op.coverURL, cornerRadius: 8).frame(width: 84, height: 64)
                                    }
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(op.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                                        Text("\(op.pubTimeText) · \(op.statText)").font(.caption2).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        .listStyle(.plain)
    }

    private var followTagAssignSheet: some View {
        NavigationStack {
            List(followTags) { tag in
                let checked = assignedTagIDs.contains(tag.tagID)
                HStack {
                    Text("\(tag.name) (\(tag.count))")
                    Spacer()
                    Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(checked ? biliPink : Color.secondary)
                }
                .contentShape(Rectangle())
                .onTapGesture {
                    if checked { assignedTagIDs.remove(tag.tagID) } else { assignedTagIDs.insert(tag.tagID) }
                }
            }
            .navigationTitle("分配关注分组")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { showTagAssignSheet = false } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        Task {
                            try? await PiliPlusAPIClient.shared.assignFollowTags(mid: mid, tagIDs: Array(assignedTagIDs))
                            showTagAssignSheet = false
                            toast = "已更新关注分组"
                        }
                    }
                }
            }
        }
        .presentationDetents([.medium])
    }

    private func loadCurrentTab() async {
        loading = true
        defer { loading = false }
        let kw = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        switch activeTab {
        case 0:
            videoPage = 1
            let fetched = (try? await PiliPlusAPIClient.shared.fetchUserVideosSorted(mid: mid, order: videoOrder, page: 1)) ?? []
            hasMoreVideos = fetched.count >= 20
            if kw.isEmpty {
                videos = fetched
            } else {
                videos = fetched.filter { $0.title.localizedCaseInsensitiveContains(kw) }
            }
        case 1:
            if kw.isEmpty {
                dynamics = ((try? await PiliPlusAPIClient.shared.fetchUserSpaceDynamics(mid: mid)) ?? [])
            } else {
                dynamics = (try? await PiliPlusAPIClient.shared.searchUserDynamics(mid: mid, keyword: kw)) ?? []
            }
        case 2:
            seasons = (try? await PiliPlusAPIClient.shared.fetchUserSpaceSeasonsSeries(mid: mid)) ?? []
        case 3:
            articles = (try? await PiliPlusAPIClient.shared.fetchUserSpaceArticles(mid: mid)) ?? []
        case 4:
            bangumi = (try? await PiliPlusAPIClient.shared.fetchUserSpaceBangumi(mid: mid)) ?? []
        case 5:
            let coins = (try? await PiliPlusAPIClient.shared.fetchUserSpaceCoinOrLikeVideos(mid: mid, liked: false)) ?? []
            let likes = (try? await PiliPlusAPIClient.shared.fetchUserSpaceCoinOrLikeVideos(mid: mid, liked: true)) ?? []
            likedOrCoined = coins + likes
        case 6:
            publicFavs = (try? await PiliPlusAPIClient.shared.fetchFavFolders(mid: mid)) ?? []
        case 7:
            audios = (try? await PiliPlusAPIClient.shared.fetchUserSpaceAudio(mid: mid)) ?? []
        case 8:
            cheeses = (try? await PiliPlusAPIClient.shared.fetchUserSpaceCheese(mid: mid)) ?? []
        case 9:
            comics = (try? await PiliPlusAPIClient.shared.fetchUserSpaceComic(mid: mid)) ?? []
        case 10:
            guards = (try? await PiliPlusAPIClient.shared.fetchUserSpaceGuard(mid: mid)) ?? []
        case 11:
            shops = (try? await PiliPlusAPIClient.shared.fetchUserSpaceShop(mid: mid)) ?? []
        case 12:
            chargingVideos = (try? await PiliPlusAPIClient.shared.fetchUserChargingVideos(mid: mid)) ?? []
        case 13:
            overview = await PiliPlusAPIClient.shared.fetchMemberSpaceOverview(mid: mid)
        default:
            spaceOpusItems = (try? await PiliPlusAPIClient.shared.fetchMemberOpus(mid: mid).items) ?? []
        }
    }

    private func loadMoreUserVideos() async {
        let nextPage = videoPage + 1
        let more = (try? await PiliPlusAPIClient.shared.fetchUserVideosSorted(mid: mid, order: videoOrder, page: nextPage)) ?? []
        if more.isEmpty {
            hasMoreVideos = false
            return
        }
        videoPage = nextPage
        hasMoreVideos = more.count >= 20
        let kw = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        let filtered = kw.isEmpty ? more : more.filter { $0.title.localizedCaseInsensitiveContains(kw) }
        videos.append(contentsOf: filtered)
    }
}

// MARK: - Favorites Manager (CRUD / Sort / Search / Batch Delete / Copy / Move)

@MainActor
struct PiliFavoritesManagerView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var favCategory = 0 // 0:视频收藏夹 1:追番剧 2:专栏 3:课堂 4:话题 5:笔记
    @State private var folders: [PiliFavFolder] = []
    @State private var selectedFolder: PiliFavFolder?
    @State private var videos: [PiliVideoItem] = []
    @State private var favPgc: [PiliBangumiItem] = []
    @State private var favArticles: [PiliArticleListItem] = []
    @State private var favCheeses: [PiliSubscriptionItem] = []
    @State private var favTopics: [PiliDynamicTopic] = []
    @State private var favNotes: [PiliArticleListItem] = []
    @State private var searchKeyword = ""
    @State private var selectedAIDs: Set<Int> = []
    @State private var isEditing = false
    @State private var showCreateFolder = false
    @State private var editingFolder: PiliFavFolder?
    @State private var showSortFoldersSheet = false
    @State private var newFolderTitle = ""
    @State private var newFolderIntro = ""
    @State private var newFolderPrivate = false
    @State private var selectedVideo: PiliVideoItem?
    @State private var toast: String?

    var body: some View {
        VStack(spacing: 0) {
            Picker("收藏分类", selection: $favCategory) {
                Text("视频").tag(0)
                Text("追番").tag(1)
                Text("专栏").tag(2)
                Text("课程").tag(3)
                Text("话题").tag(4)
                Text("笔记").tag(5)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 10)
            .padding(.top, 8)
            .onChange(of: favCategory) { _, _ in
                Task { await loadOtherFavTab() }
            }

            if favCategory == 0, !folders.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(folders) { f in
                            let active = selectedFolder?.id == f.id
                            Button("\(f.title) (\(f.mediaCount))") {
                                selectedFolder = f
                                selectedAIDs.removeAll()
                                Task { await loadFolder(f) }
                            }
                            .font(.caption.weight(active ? .semibold : .regular))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(active ? Color(red: 0.984, green: 0.447, blue: 0.6) : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                            .foregroundStyle(active ? Color.white : Color.primary)
                            .contextMenu {
                                Button("设为一键默认收藏夹") {
                                    PiliPlusSettingsStore.shared.snapshot.defaultQuickFavFolderID = f.mediaId
                                    toast = "已设「\(f.title)」为默认收藏夹"
                                }
                                Button("清理已失效内容") {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.cleanFavFolder(mediaID: f.mediaId)
                                        await loadFolder(f)
                                        toast = "已清理失效收藏"
                                    }
                                }
                                Button("按逆序重排内容") {
                                    Task {
                                        let reversed = Array(videos.reversed())
                                        var entries: [(aid: Int, insertAfterAID: Int?)] = []
                                        for idx in reversed.indices {
                                            let prevAID: Int? = idx > 0 ? reversed[idx - 1].aid : nil
                                            entries.append((aid: reversed[idx].aid, insertAfterAID: prevAID))
                                        }
                                        try? await PiliPlusAPIClient.shared.sortFavResources(mediaID: f.mediaId, sortedEntries: entries)
                                        await loadFolder(f)
                                    }
                                }
                                Button("编辑收藏夹") {
                                    editingFolder = f
                                    newFolderTitle = f.title
                                    newFolderIntro = ""
                                    newFolderPrivate = false
                                    showCreateFolder = true
                                }
                                Button("删除此收藏夹", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.deleteFavFolder(mediaID: f.mediaId)
                                        await reloadFolders()
                                    }
                                }
                            }
                        }
                    }
                    .padding(10)
                }
            }

            if favCategory == 0 {
                HStack(spacing: 8) {
                    TextField("搜索收藏夹内视频...", text: $searchKeyword)
                        .textFieldStyle(.roundedBorder)
                        .onSubmit {
                            if let f = selectedFolder { Task { await loadFolder(f) } }
                        }
                    Button("搜索") {
                        if let f = selectedFolder { Task { await loadFolder(f) } }
                    }
                    .font(.caption.weight(.semibold))
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
            }

            if isEditing && !selectedAIDs.isEmpty, let src = selectedFolder {
                HStack(spacing: 12) {
                    Text("已选 \(selectedAIDs.count) 项").font(.caption)
                    Spacer()
                    Menu("复制到") {
                        ForEach(folders.filter { $0.id != src.id }) { target in
                            Button(target.title) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.copyOrMoveFavResources(srcMediaID: src.mediaId, tarMediaID: target.mediaId, aids: Array(selectedAIDs), move: false)
                                    selectedAIDs.removeAll()
                                }
                            }
                        }
                    }
                    Menu("移动到") {
                        ForEach(folders.filter { $0.id != src.id }) { target in
                            Button(target.title) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.copyOrMoveFavResources(srcMediaID: src.mediaId, tarMediaID: target.mediaId, aids: Array(selectedAIDs), move: true)
                                    selectedAIDs.removeAll()
                                    await loadFolder(src)
                                }
                            }
                        }
                    }
                    Button("删除", role: .destructive) {
                        Task {
                            try? await PiliPlusAPIClient.shared.batchDeleteFavResources(mediaID: src.mediaId, aids: Array(selectedAIDs))
                            selectedAIDs.removeAll()
                            await loadFolder(src)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(Color(uiColor: .secondarySystemBackground))
            }

            if favCategory == 0 {
                List(videos) { item in
                    HStack(spacing: 10) {
                        if isEditing {
                            Image(systemName: selectedAIDs.contains(item.aid) ? "checkmark.circle.fill" : "circle")
                                .foregroundStyle(.pink)
                        }
                        PiliRemoteImage(url: item.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(item.title).font(.subheadline.weight(.medium)).lineLimit(2)
                            Text(item.authorName).font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                    .contentShape(Rectangle())
                    .onTapGesture {
                        if isEditing {
                            if selectedAIDs.contains(item.aid) { selectedAIDs.remove(item.aid) }
                            else { selectedAIDs.insert(item.aid) }
                        } else {
                            selectedVideo = item
                        }
                    }
                    .swipeActions {
                        Button("取消全夹收藏", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.unfavAllResources(rid: Int64(item.aid))
                                if let f = selectedFolder { await loadFolder(f) }
                            }
                        }
                    }
                }
                .listStyle(.plain)
            } else {
                List {
                    switch favCategory {
                    case 1:
                        ForEach(favPgc) { bg in
                            NavigationLink {
                                PiliPGCDetailView(seasonID: bg.seasonId, store: store, workspace: workspace)
                            } label: {
                                HStack(spacing: 10) {
                                    PiliRemoteImage(url: bg.coverURL, cornerRadius: 6).frame(width: 56, height: 74)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(bg.title).font(.subheadline.weight(.medium))
                                        Text(bg.newEpDesc).font(.caption2).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    case 2:
                        ForEach(favArticles) { art in
                            NavigationLink {
                                PiliArticleReaderView(cvID: art.cvID, store: store, workspace: workspace)
                            } label: {
                                Text(art.title).font(.subheadline)
                            }
                        }
                    case 3:
                        ForEach(favCheeses) { ch in
                            NavigationLink {
                                PiliCheeseDetailView(seasonID: ch.seasonID, store: store, workspace: workspace)
                            } label: {
                                Text(ch.title).font(.subheadline)
                            }
                        }
                    case 4:
                        ForEach(favTopics) { tp in
                            VStack(alignment: .leading) {
                                Text(tp.name).font(.subheadline.weight(.medium))
                                Text("\(tp.viewCount) 浏览").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    default:
                        ForEach(favNotes) { note in
                            Text(note.title).font(.subheadline)
                        }
                    }
                }
                .listStyle(.plain)
            }
        }
        .navigationTitle("我的收藏管理")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack {
                    if favCategory == 0, let first = videos.first {
                        Button("连播") {
                            PiliMediaListQueue.shared.setQueue(title: selectedFolder?.title ?? "收藏夹", videos: videos, currentBVID: first.bvid)
                            selectedVideo = first
                        }
                    }
                    Button(isEditing ? "完成" : "多选") {
                        isEditing.toggle()
                        selectedAIDs.removeAll()
                    }
                    Button {
                        showSortFoldersSheet = true
                    } label: {
                        Image(systemName: "arrow.up.arrow.down")
                    }
                    Button {
                        editingFolder = nil
                        newFolderTitle = ""
                        newFolderIntro = ""
                        showCreateFolder = true
                    } label: {
                        Image(systemName: "folder.badge.plus")
                    }
                }
            }
        }
        .sheet(isPresented: $showSortFoldersSheet) {
            NavigationStack {
                List {
                    ForEach(folders) { f in
                        Text(f.title)
                    }
                    .onMove { from, to in
                        folders.move(fromOffsets: from, toOffset: to)
                        Task { try? await PiliPlusAPIClient.shared.sortFavFolders(sortedMediaIDs: folders.map(\.mediaId)) }
                    }
                }
                .environment(\.editMode, .constant(.active))
                .navigationTitle("拖动排序收藏夹")
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) { Button("完成") { showSortFoldersSheet = false } }
                }
            }
        }
        .sheet(isPresented: $showCreateFolder) {
            NavigationStack {
                Form {
                    TextField("收藏夹名称", text: $newFolderTitle)
                    TextField("简介（可选）", text: $newFolderIntro)
                    Toggle("私密收藏夹", isOn: $newFolderPrivate)
                }
                .navigationTitle(editingFolder == nil ? "新建收藏夹" : "编辑收藏夹")
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("取消") { showCreateFolder = false } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button(editingFolder == nil ? "创建" : "保存") {
                            Task {
                                if let editingFolder {
                                    try? await PiliPlusAPIClient.shared.editFavFolder(mediaID: editingFolder.mediaId, title: newFolderTitle, intro: newFolderIntro, privacy: newFolderPrivate)
                                } else {
                                    try? await PiliPlusAPIClient.shared.createFavFolder(title: newFolderTitle, intro: newFolderIntro, privacy: newFolderPrivate)
                                }
                                newFolderTitle = ""
                                editingFolder = nil
                                showCreateFolder = false
                                await reloadFolders()
                            }
                        }
                        .disabled(newFolderTitle.trimmingCharacters(in: .whitespaces).isEmpty)
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task { await reloadFolders() }
    }

    private func reloadFolders() async {
        guard let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() else { return }
        folders = (try? await PiliPlusAPIClient.shared.fetchFavFolders(mid: acc.mid)) ?? []
        if let first = selectedFolder.flatMap({ cur in folders.first { $0.id == cur.id } }) ?? folders.first {
            selectedFolder = first
            await loadFolder(first)
        }
    }

    private func loadFolder(_ folder: PiliFavFolder) async {
        videos = (try? await PiliPlusAPIClient.shared.searchFavResources(mediaID: folder.mediaId, keyword: searchKeyword)) ?? []
    }

    private func loadOtherFavTab() async {
        switch favCategory {
        case 1: favPgc = (try? await PiliPlusAPIClient.shared.fetchFavPgc()) ?? []
        case 2: favArticles = (try? await PiliPlusAPIClient.shared.fetchFavArticles()) ?? []
        case 3: favCheeses = (try? await PiliPlusAPIClient.shared.fetchFavCheeses()) ?? []
        case 4: favTopics = (try? await PiliPlusAPIClient.shared.fetchFavTopics()) ?? []
        case 5: favNotes = (try? await PiliPlusAPIClient.shared.fetchFavNotes()) ?? []
        default: break
        }
    }
}

// MARK: - Watch Later Manager (Filters / Search / Batch Delete / Clear)

@MainActor
struct PiliWatchLaterManagerView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var filter: PiliWatchLaterFilter = .all
    @State private var keyword = ""
    @State private var items: [PiliVideoItem] = []
    @State private var loading = true
    @State private var reverseOrder = false
    @State private var favFolders: [PiliFavFolder] = []
    @State private var selectedVideo: PiliVideoItem?

    var body: some View {
        VStack(spacing: 0) {
            Picker("状态", selection: $filter) {
                ForEach(PiliWatchLaterFilter.allCases) { f in
                    Text(f.title).tag(f)
                }
            }
            .pickerStyle(.segmented)
            .padding(10)
            .onChange(of: filter) { _, _ in Task { await reload() } }

            HStack(spacing: 8) {
                TextField("搜索稍后再看...", text: $keyword)
                    .textFieldStyle(.roundedBorder)
                    .onSubmit { Task { await reload() } }
                Button("搜索") { Task { await reload() } }
                    .font(.caption.weight(.semibold))
            }
            .padding(.horizontal, 12)
            .padding(.bottom, 6)

            List {
                if loading && items.isEmpty {
                    ProgressView("加载中...")
                } else if items.isEmpty {
                    Text("稍后再看列表为空").foregroundStyle(.secondary)
                } else {
                    let list = reverseOrder ? Array(items.reversed()) : items
                    ForEach(list) { item in
                        Button { selectedVideo = item } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: item.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                                    Text(item.authorName).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                        .swipeActions {
                            Button("移出", role: .destructive) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.deleteWatchLater(aids: [item.aid])
                                    items.removeAll { $0.id == item.id }
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
        }
        .navigationTitle("稍后再看")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack {
                    let playList = reverseOrder ? Array(items.reversed()) : items
                    if let first = playList.first {
                        Button("连播") {
                            PiliMediaListQueue.shared.setQueue(title: "稍后再看", videos: playList, currentBVID: first.bvid)
                            selectedVideo = first
                        }
                    }
                    if !favFolders.isEmpty && !items.isEmpty {
                        Menu("转存收藏夹") {
                            ForEach(favFolders) { f in
                                Button("复制到「\(f.title)」") {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.copyOrMoveWatchLaterToFav(
                                            targetMediaID: f.mediaId,
                                            aids: items.map(\.aid),
                                            move: false
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Button(reverseOrder ? "正序" : "倒序") {
                        reverseOrder.toggle()
                    }
                    Button("清空", role: .destructive) {
                        Task {
                            try? await PiliPlusAPIClient.shared.clearWatchLater()
                            items = []
                        }
                    }
                }
            }
        }
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task { await reload() }
    }

    private func reload() async {
        loading = true
        items = (try? await PiliPlusAPIClient.shared.fetchWatchLaterFiltered(filter: filter, keyword: keyword)) ?? []
        if favFolders.isEmpty, let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() {
            favFolders = (try? await PiliPlusAPIClient.shared.fetchFavFolders(mid: acc.mid)) ?? []
        }
        loading = false
    }
}

// MARK: - History Manager (Search / Delete / Clear / Pause)

@MainActor
struct PiliHistoryManagerView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var items: [PiliHistoryItem] = []
    @State private var keyword = ""
    @State private var paused = false
    @State private var loading = true
    @State private var reverseOrder = false
    @State private var favFolders: [PiliFavFolder] = []
    @State private var selectedVideo: PiliVideoItem?
    @State private var deviceFilter = 0 // 0:全部 1:手机 2:PC 3:TV
    @State private var isEditing = false
    @State private var selectedAIDs: Set<Int> = []

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                TextField("搜索历史记录...", text: $keyword)
                    .textFieldStyle(.roundedBorder)
                    .onSubmit { Task { await reload() } }
                Button("搜索") { Task { await reload() } }
                    .font(.caption.weight(.semibold))
            }
            .padding(.horizontal, 10)
            .padding(.top, 8)

            Picker("设备筛选", selection: $deviceFilter) {
                Text("全部设备").tag(0)
                Text("手机").tag(1)
                Text("PC/网页").tag(2)
                Text("TV/Pad").tag(3)
            }
            .pickerStyle(.segmented)
            .padding(10)

            if isEditing && !selectedAIDs.isEmpty {
                HStack {
                    Text("已选 \(selectedAIDs.count) 条")
                        .font(.caption)
                    Spacer()
                    Button("批量删除", role: .destructive) {
                        Task {
                            for aid in selectedAIDs {
                                try? await PiliPlusAPIClient.shared.deleteHistory(aid: aid)
                            }
                            items.removeAll { selectedAIDs.contains($0.video.aid) }
                            selectedAIDs.removeAll()
                            isEditing = false
                        }
                    }
                    .font(.caption.weight(.semibold))
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
            }

            List {
                Toggle("暂停记录播放历史", isOn: $paused)
                    .onChange(of: paused) { _, val in
                        Task { try? await PiliPlusAPIClient.shared.setHistoryPause(val) }
                    }

                if loading && items.isEmpty {
                    ProgressView("加载中...")
                } else {
                    let ordered = reverseOrder ? Array(items.reversed()) : items
                    let list = ordered.filter { item in
                        switch deviceFilter {
                        case 1: return [1, 3, 5, 7].contains(item.deviceType)
                        case 2: return item.deviceType == 2
                        case 3: return item.deviceType == 4 || item.deviceType == 33
                        default: return true
                        }
                    }
                    ForEach(list) { item in
                        Button {
                            if isEditing {
                                if selectedAIDs.contains(item.video.aid) { selectedAIDs.remove(item.video.aid) }
                                else { selectedAIDs.insert(item.video.aid) }
                            } else {
                                selectedVideo = item.video
                            }
                        } label: {
                            HStack(spacing: 10) {
                                if isEditing {
                                    Image(systemName: selectedAIDs.contains(item.video.aid) ? "checkmark.circle.fill" : "circle")
                                        .foregroundStyle(.pink)
                                }
                                PiliRemoteImage(url: item.video.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(item.video.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                                    Text("\(item.video.authorName) · 看到 \(PiliFormat.duration(max(0, item.progressSeconds)))")
                                        .font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                        .swipeActions {
                            Button("删除", role: .destructive) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.deleteHistory(aid: item.video.aid)
                                    items.removeAll { $0.id == item.id }
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
        }
        .navigationTitle("历史记录")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack {
                    Button(isEditing ? "完成" : "多选") {
                        isEditing.toggle()
                        selectedAIDs.removeAll()
                    }
                    Button(reverseOrder ? "正序" : "倒序") {
                        reverseOrder.toggle()
                    }
                    Button("清空", role: .destructive) {
                        Task {
                            try? await PiliPlusAPIClient.shared.clearHistory()
                            items = []
                        }
                    }
                }
            }
        }
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task {
            paused = await PiliPlusAPIClient.shared.fetchHistoryPauseStatus()
            await reload()
        }
    }

    private func reload() async {
        loading = true
        let kw = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        if kw.isEmpty {
            items = (try? await PiliPlusAPIClient.shared.fetchHistory()) ?? []
        } else {
            items = (try? await PiliPlusAPIClient.shared.searchHistory(keyword: kw)) ?? []
        }
        loading = false
    }
}

// MARK: - Subscriptions, Relations (Follow Tags/Fans/Blacklist/Medals), Profile, Downloads

@MainActor
struct PiliSubscriptionsView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var subs: [PiliSubscriptionItem] = []
    @State private var selectedSeason: PiliSubscriptionItem?
    @State private var detailVideos: [PiliVideoItem] = []
    @State private var selectedVideo: PiliVideoItem?

    var body: some View {
        List {
            if let s = selectedSeason {
                Section {
                    Button("← 返回订阅合集列表（\(s.title)）") {
                        selectedSeason = nil
                        detailVideos = []
                    }
                }
                ForEach(detailVideos) { v in
                    Button(v.title) { selectedVideo = v }
                }
            } else {
                ForEach(subs) { s in
                    Button {
                        selectedSeason = s
                        Task { detailVideos = (try? await PiliPlusAPIClient.shared.fetchSubscriptionDetail(seasonID: s.seasonID)) ?? [] }
                    } label: {
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: s.coverURL, cornerRadius: 8).frame(width: 96, height: 60)
                            VStack(alignment: .leading, spacing: 3) {
                                Text(s.title).font(.subheadline.weight(.medium)).foregroundStyle(.primary)
                                Text("\(s.upperName) · \(s.mediaCount) 个视频").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("我的订阅合集")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task {
            if let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() {
                subs = (try? await PiliPlusAPIClient.shared.fetchSubscriptions(mid: acc.mid)) ?? []
            }
        }
    }
}

@MainActor
struct PiliRelationsManagerView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var tab = 0 // 0:关注 1:粉丝 2:黑名单 3:粉丝牌
    @State private var users: [PiliRelationUser] = []
    @State private var followTags: [PiliFollowTag] = []
    @State private var selectedTagID: Int?
    @State private var searchText = ""
    @State private var medals: [PiliFansMedalItem] = []
    @State private var showNewTag = false
    @State private var showTagManager = false
    @State private var newTagName = ""
    @State private var renameTargetTag: PiliFollowTag?
    @State private var renameTagText = ""
    @State private var selectedMid: Int?

    var body: some View {
        VStack(spacing: 0) {
            Picker("关系", selection: $tab) {
                Text("关注").tag(0)
                Text("粉丝").tag(1)
                Text("黑名单").tag(2)
                Text("粉丝牌").tag(3)
            }
            .pickerStyle(.segmented)
            .padding(10)
            .onChange(of: tab) { _, _ in Task { await reload() } }

            if tab == 0 {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        Button("全部") {
                            selectedTagID = nil
                            Task { await reload() }
                        }
                        .font(.caption)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(selectedTagID == nil ? Color.pink.opacity(0.2) : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())

                        ForEach(followTags) { tag in
                            Button("\(tag.name)(\(tag.count))") {
                                selectedTagID = tag.tagID
                                Task { users = (try? await PiliPlusAPIClient.shared.fetchTagFollowings(tagID: tag.tagID)) ?? [] }
                            }
                            .font(.caption)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(selectedTagID == tag.tagID ? Color.pink.opacity(0.2) : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.bottom, 6)
                }

                HStack {
                    TextField("搜索关注用户...", text: $searchText)
                        .textFieldStyle(.roundedBorder)
                        .onSubmit { Task { await searchFollow() } }
                    Button("搜") { Task { await searchFollow() } }
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
            }

            if tab == 3 {
                List(medals) { m in
                    HStack {
                        PiliRemoteImage(url: m.targetFace, cornerRadius: 16).frame(width: 32, height: 32)
                        VStack(alignment: .leading) {
                            Text("[\(m.medalName) Lv\(m.level)] \(m.targetName)").font(.subheadline)
                            Text(m.isWearing ? "正在佩戴" : (m.isLighted ? "已点亮" : "未点亮")).font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button(m.isWearing ? "卸下" : "佩戴") {
                            Task {
                                try? await PiliPlusAPIClient.shared.wearFansMedal(medalID: m.medalID, wear: !m.isWearing)
                                await reload()
                            }
                        }
                        .font(.caption)
                    }
                    .swipeActions {
                        Button("删除勋章", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.deleteFansMedal(medalID: m.medalID)
                                await reload()
                            }
                        }
                    }
                }
                .listStyle(.plain)
            } else {
                List(users) { u in
                    HStack(spacing: 10) {
                        PiliRemoteImage(url: u.face, cornerRadius: 18).frame(width: 36, height: 36)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(u.uname).font(.subheadline.weight(.medium))
                            Text(u.sign).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                        }
                        Spacer()
                    }
                    .contentShape(Rectangle())
                    .onTapGesture { selectedMid = u.mid }
                    .swipeActions {
                        if tab == 1 {
                            Button("移除粉丝", role: .destructive) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.removeFan(mid: u.mid)
                                    users.removeAll { $0.id == u.id }
                                }
                            }
                        } else if tab == 2 {
                            Button("移出黑名单") {
                                Task {
                                    try? await PiliPlusAPIClient.shared.modifyBlacklist(mid: u.mid, block: false)
                                    users.removeAll { $0.id == u.id }
                                }
                            }
                        } else {
                            Button("取关", role: .destructive) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.modifyRelation(mid: u.mid, follow: false)
                                    users.removeAll { $0.id == u.id }
                                }
                            }
                        }
                    }
                }
                .listStyle(.plain)
            }
        }
        .navigationTitle("关系与勋章管理")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if tab == 0 {
                    HStack {
                        Button { showTagManager = true } label: { Image(systemName: "slider.horizontal.3") }
                        Button { showNewTag = true } label: { Image(systemName: "plus") }
                    }
                }
            }
        }
        .sheet(isPresented: $showTagManager) {
            NavigationStack {
                List {
                    ForEach(followTags) { tag in
                        HStack {
                            Text(tag.name)
                            Spacer()
                            Button("重命名") {
                                renameTargetTag = tag
                                renameTagText = tag.name
                            }
                            .font(.caption)
                        }
                        .swipeActions {
                            Button("删除", role: .destructive) {
                                Task {
                                    try? await PiliPlusAPIClient.shared.deleteFollowTag(tagID: tag.tagID)
                                    followTags.removeAll { $0.id == tag.id }
                                }
                            }
                        }
                    }
                    .onMove { from, to in
                        followTags.move(fromOffsets: from, toOffset: to)
                        Task { try? await PiliPlusAPIClient.shared.sortFollowTags(tagIDs: followTags.map(\.tagID)) }
                    }
                }
                .environment(\.editMode, .constant(.active))
                .navigationTitle("管理关注分组")
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) { Button("完成") { showTagManager = false } }
                }
                .alert("重命名分组", isPresented: Binding(
                    get: { renameTargetTag != nil },
                    set: { if !$0 { renameTargetTag = nil } }
                )) {
                    TextField("新名称", text: $renameTagText)
                    Button("保存") {
                        if let t = renameTargetTag {
                            Task {
                                try? await PiliPlusAPIClient.shared.renameFollowTag(tagID: t.tagID, name: renameTagText)
                                followTags = (try? await PiliPlusAPIClient.shared.fetchFollowTags()) ?? followTags
                            }
                        }
                    }
                    Button("取消", role: .cancel) {}
                }
            }
        }
        .alert("新建关注分组", isPresented: $showNewTag) {
            TextField("分组名", text: $newTagName)
            Button("创建") {
                Task {
                    try? await PiliPlusAPIClient.shared.createFollowTag(name: newTagName)
                    newTagName = ""
                    followTags = (try? await PiliPlusAPIClient.shared.fetchFollowTags()) ?? []
                }
            }
            Button("取消", role: .cancel) {}
        }
        .navigationDestination(item: $selectedMid) { mid in
            PiliPlusFullUserSpaceView(mid: mid, store: store, workspace: workspace)
        }
        .task { await reload() }
    }

    private func searchFollow() async {
        guard let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() else { return }
        users = (try? await PiliPlusAPIClient.shared.searchFollowings(mid: acc.mid, keyword: searchText)) ?? []
    }

    private func reload() async {
        guard let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() else { return }
        switch tab {
        case 0:
            followTags = (try? await PiliPlusAPIClient.shared.fetchFollowTags()) ?? []
            let orderType = PiliPlusSettingsStore.shared.snapshot.followOrderTypeRaw == "attention" ? "attention" : ""
            users = (try? await PiliPlusAPIClient.shared.fetchFollowings(mid: acc.mid, orderType: orderType)) ?? []
        case 1:
            users = (try? await PiliPlusAPIClient.shared.fetchFans(mid: acc.mid)) ?? []
        case 2:
            users = (try? await PiliPlusAPIClient.shared.fetchBlacklist()) ?? []
        default:
            medals = (try? await PiliPlusAPIClient.shared.fetchFansMedals()) ?? []
        }
    }
}

@MainActor
struct PiliDownloadsView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var manager = PiliDownloadManager.shared
    @State private var searchText = ""
    @State private var groupedByBVID = false
    @State private var selectedVideo: PiliVideoItem?
    @State private var exportingMP4 = false
    @State private var exportedShareURL: PiliIdentifiedURL?
    @State private var toast: String?

    var body: some View {
        List {
            Section {
                HStack {
                    Text("已占用存储")
                    Spacer()
                    Text(manager.totalDiskUsageString()).foregroundStyle(.secondary)
                }
                Toggle("按合集/BV号分组显示", isOn: $groupedByBVID)
                TextField("搜索已缓存视频...", text: $searchText)
                NavigationLink {
                    PiliOfflineAudioQueueView(tasks: manager.tasks.filter { $0.status == .completed })
                } label: {
                    Label("离线听视频 / 音频连播队列", systemImage: "headphones")
                }
            }

            let visibleTasks = manager.tasks.filter {
                searchText.isEmpty || $0.title.localizedCaseInsensitiveContains(searchText) || $0.authorName.localizedCaseInsensitiveContains(searchText)
            }

            if visibleTasks.isEmpty {
                Section("离线缓存任务（0）") {
                    Text("暂无匹配缓存视频").foregroundStyle(.secondary)
                }
            } else if groupedByBVID {
                let groups = Dictionary(grouping: visibleTasks, by: { $0.bvid.isEmpty ? $0.title : $0.bvid })
                ForEach(groups.keys.sorted(), id: \.self) { key in
                    let items = groups[key] ?? []
                    Section("\(key) · \(items.count) 个分P") {
                        ForEach(items) { task in
                            downloadTaskRow(task)
                        }
                    }
                }
            } else {
                Section("离线缓存任务（\(visibleTasks.count)）") {
                    ForEach(visibleTasks) { task in
                        downloadTaskRow(task)
                    }
                }
            }
        }
        .navigationTitle("离线缓存管理")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack {
                    if exportingMP4 { ProgressView() }
                    Button("清空", role: .destructive) { manager.clearAll() }
                }
            }
        }
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .sheet(item: $exportedShareURL) { item in
            PiliActivityShareSheet(items: [item.url])
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast).font(.caption).foregroundStyle(.white).padding(10).background(.black.opacity(0.84), in: Capsule()).padding(.bottom, 16)
            }
        }
    }

    private func downloadTaskRow(_ task: PiliDownloadTask) -> some View {
        HStack(spacing: 10) {
            PiliRemoteImage(url: task.coverURL, cornerRadius: 6).frame(width: 96, height: 58)
            VStack(alignment: .leading, spacing: 4) {
                Text(task.title).font(.subheadline.weight(.medium)).lineLimit(2)
                HStack {
                    Text(task.status.title)
                    Text("· \(task.qualityLabel)")
                    if task.status == .downloading {
                        Text("· \(Int(task.progress * 100))%")
                    }
                }
                .font(.caption2)
                .foregroundStyle(.secondary)
                if task.status == .downloading {
                    ProgressView(value: task.progress)
                }
            }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            if task.status == .completed {
                selectedVideo = PiliVideoItem(
                    aid: task.aid, bvid: task.bvid, cid: task.cid, title: task.title,
                    coverURL: task.coverURL, authorName: task.authorName
                )
            } else if task.status == .failed || task.status == .paused {
                manager.resumeOrRetry(task: task)
            }
        }
        .swipeActions {
            Button("删除", role: .destructive) { manager.deleteTask(id: task.id) }
            if task.status == .completed {
                Button("导出MP4") {
                    Task { await exportTaskMP4(task) }
                }
                .tint(.green)
            } else if task.status == .downloading {
                Button("暂停") { manager.pauseOrCancel(id: task.id) }.tint(.orange)
            } else {
                Button("重试/继续") { manager.resumeOrRetry(task: task) }.tint(.blue)
            }
        }
    }

    private func exportTaskMP4(_ task: PiliDownloadTask) async {
        guard let local = manager.localFiles(for: task.bvid, cid: task.cid) else {
            toast = "未找到本地缓存文件"
            return
        }
        exportingMP4 = true
        defer { exportingMP4 = false }
        do {
            let outURL = try await PiliOfflineMP4Exporter.exportMP4(videoFile: local.videoURL, audioFile: local.audioURL, title: task.title)
            exportedShareURL = PiliIdentifiedURL(url: outURL)
        } catch {
            toast = "导出 MP4 失败：\(error.localizedDescription)"
        }
    }
}

@MainActor
struct PiliProfileAndLogsView: View {
    @State private var uname = ""
    @State private var sign = ""
    @State private var sex = "保密"
    @State private var birthday = "2000-01-01"
    @State private var pickedAvatar: PhotosPickerItem?
    @State private var logKind = 0 // 0: 硬币, 1: 经验, 2: 登录记录, 3: 登录设备, 4: 节操
    @State private var logs: [PiliAccountLogEntry] = []
    @State private var devices: [PiliLoginDeviceItem] = []
    @State private var moralLogs: [PiliMoralLogItem] = []
    @State private var statusMsg: String?

    var body: some View {
        List {
            Section("编辑个人资料与头像") {
                PhotosPicker(selection: $pickedAvatar, matching: .images) {
                    Label("上传修改 B 站头像", systemImage: "person.crop.circle.badge.plus")
                }
                .onChange(of: pickedAvatar) { _, item in
                    Task {
                        guard let raw = try? await item?.loadTransferable(type: Data.self),
                              let ui = UIImage(data: raw),
                              let jpg = ui.jpegData(compressionQuality: 0.85) else { return }
                        do {
                            try await PiliPlusAPIClient.shared.uploadUserAvatar(data: jpg)
                            statusMsg = "头像已提交更新"
                        } catch { statusMsg = error.localizedDescription }
                    }
                }
                NavigationLink("空间隐私设置") {
                    PiliSpacePrivacyView()
                }
                NavigationLink("我的评论记录与反诈检测") {
                    PiliMyRepliesView()
                }
                Button("领取大会员每日经验") {
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.claimVipDailyExp()
                            statusMsg = "大会员每日经验领取请求已提交"
                        } catch { statusMsg = error.localizedDescription }
                    }
                }
                TextField("昵称", text: $uname)
                TextField("个性签名", text: $sign)
                Picker("性别", selection: $sex) {
                    Text("男").tag("男")
                    Text("女").tag("女")
                    Text("保密").tag("保密")
                }
                TextField("生日 (YYYY-MM-DD)", text: $birthday)
                Button("保存资料修改") {
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.updateUserProfile(uname: uname, sign: sign, sex: sex, birthday: birthday)
                            statusMsg = "资料已更新"
                        } catch { statusMsg = error.localizedDescription }
                    }
                }
                if let statusMsg { Text(statusMsg).font(.caption).foregroundStyle(.secondary) }
            }

            Section("账号审计日志") {
                Picker("类型", selection: $logKind) {
                    Text("硬币").tag(0)
                    Text("经验").tag(1)
                    Text("登录").tag(2)
                    Text("设备").tag(3)
                    Text("节操").tag(4)
                }
                .pickerStyle(.segmented)
                .onChange(of: logKind) { _, _ in Task { await loadLogs() } }

                if logKind == 3 {
                    ForEach(devices) { dev in
                        VStack(alignment: .leading, spacing: 2) {
                            Text(dev.deviceName + (dev.isCurrent ? "（当前设备）" : "")).font(.subheadline)
                            Text("\(dev.loginTime) · \(dev.location)").font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                } else if logKind == 4 {
                    ForEach(moralLogs) { m in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(m.reason).font(.subheadline)
                                Text(m.timeText).font(.caption2).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text(String(format: "%+.1f", m.delta)).font(.caption.monospacedDigit())
                        }
                    }
                } else {
                    ForEach(logs) { log in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(log.action).font(.subheadline)
                                Text(log.timeText + (log.detail.isEmpty ? "" : " · \(log.detail)")).font(.caption2).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text(log.deltaText).font(.caption.monospacedDigit().weight(.semibold))
                        }
                    }
                }
            }
        }
        .navigationTitle("资料与账号记录")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            if let acc = try? await PiliPlusAPIClient.shared.fetchAccountInfo() {
                uname = acc.uname
            }
            await loadLogs()
        }
    }

    private func loadLogs() async {
        switch logKind {
        case 0: logs = (try? await PiliPlusAPIClient.shared.fetchCoinLogs()) ?? []
        case 1: logs = (try? await PiliPlusAPIClient.shared.fetchExpLogs()) ?? []
        case 2: logs = (try? await PiliPlusAPIClient.shared.fetchLoginLogs()) ?? []
        case 3: devices = (try? await PiliPlusAPIClient.shared.fetchLoginDevices()) ?? []
        default: moralLogs = (try? await PiliPlusAPIClient.shared.fetchMoralLog()) ?? []
        }
    }
}

@MainActor
struct PiliPopularExtraView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var mode = 0 // 0: 入站必刷, 1: 每周必看
    @State private var seriesList: [PiliPopularSeriesItem] = []
    @State private var selectedNumber: Int = 0
    @State private var videos: [PiliVideoItem] = []
    @State private var selectedVideo: PiliVideoItem?

    var body: some View {
        VStack(spacing: 0) {
            Picker("榜单", selection: $mode) {
                Text("入站必刷").tag(0)
                Text("每周必看").tag(1)
            }
            .pickerStyle(.segmented)
            .padding(10)
            .onChange(of: mode) { _, _ in Task { await reload() } }

            if mode == 1 && !seriesList.isEmpty {
                Picker("期数", selection: $selectedNumber) {
                    ForEach(seriesList.prefix(30)) { s in
                        Text("\(s.name) \(s.subject)").tag(s.number)
                    }
                }
                .onChange(of: selectedNumber) { _, num in
                    if num > 0 {
                        Task { videos = (try? await PiliPlusAPIClient.shared.fetchPopularSeriesOne(number: num)) ?? [] }
                    }
                }
            }

            List(videos) { v in
                Button { selectedVideo = v } label: {
                    HStack(spacing: 10) {
                        PiliRemoteImage(url: v.coverURL, cornerRadius: 8).frame(width: 112, height: 68)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(v.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                            Text("\(v.authorName) · \(PiliFormat.count(v.viewCount))播放").font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .listStyle(.plain)
        }
        .navigationTitle("精选榜单")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task { await reload() }
    }

    private func reload() async {
        if mode == 0 {
            videos = (try? await PiliPlusAPIClient.shared.fetchPopularPrecious()) ?? []
        } else {
            seriesList = (try? await PiliPlusAPIClient.shared.fetchPopularSeriesList()) ?? []
            if let first = seriesList.first {
                selectedNumber = first.number
                videos = (try? await PiliPlusAPIClient.shared.fetchPopularSeriesOne(number: first.number)) ?? []
            }
        }
    }
}

@MainActor
struct PiliMultiAccountSheet: View {
    let onSwitched: () -> Void

    @State private var accountStore = PiliMultiAccountStore.shared
    @State private var scopeTick = 0
    @State private var toast: String?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("按业务作用域绑定账号（推荐 / 视频 / 动态独立分号）") {
                    let _ = scopeTick
                    ForEach(PiliAccountScope.allCases.filter { $0 != .main }) { scope in
                        Picker(scope.title, selection: Binding(
                            get: { PiliPlusCredentialStore.shared.scopeBindingRaw(for: scope) },
                            set: { val in
                                PiliPlusCredentialStore.shared.setScopeBindingRaw(val, for: scope)
                                scopeTick += 1
                            }
                        )) {
                            Text("跟随主账号").tag("")
                            Text("匿名（不携带登录态）").tag("anonymous")
                            ForEach(accountStore.accounts) { acc in
                                Text("\(acc.uname) (\(acc.mid))").tag("\(acc.mid)")
                            }
                        }
                    }
                }
                if accountStore.accounts.isEmpty {
                    Text("登录后账号将自动记录在此，方便多账号一键切换").foregroundStyle(.secondary)
                } else {
                    Section("已保存账号（点击切换主账号）") {
                        ForEach(accountStore.accounts) { acc in
                            Button {
                                Task {
                                    do {
                                        let session = try await PiliPlusAPIClient.shared.switchCredentials(acc.credentials)
                                        accountStore.saveCurrent(session: session, credentials: acc.credentials)
                                        onSwitched()
                                        dismiss()
                                    } catch { toast = error.localizedDescription }
                                }
                            } label: {
                                HStack(spacing: 10) {
                                    PiliRemoteImage(url: acc.face, cornerRadius: 20).frame(width: 40, height: 40)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(acc.uname).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                        Text("UID \(acc.mid) · Lv\(acc.level)").font(.caption2).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                }
                            }
                            .swipeActions {
                                Button("移除", role: .destructive) { accountStore.remove(mid: acc.mid) }
                            }
                        }
                    }
                }
                if let toast { Text(toast).foregroundStyle(.red).font(.caption) }
            }
            .navigationTitle("多账号与分作用域绑定")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("退出登录", role: .destructive) {
                        Task {
                            await PiliPlusAPIClient.shared.logoutRemoteAndClear()
                            onSwitched()
                            dismiss()
                        }
                    }
                    .foregroundStyle(.red)
                }
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
        }
    }
}
