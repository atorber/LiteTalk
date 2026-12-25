import AVFoundation
import SwiftUI
import WebKit

// MARK: - PGC / Bangumi / Guochuang Detail & Player

@MainActor
struct PiliPGCDetailView: View {
    let seasonID: Int
    var initialEpID: Int = 0
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var detail: PiliPGCSeasonDetail?
    @State private var selectedEp: PiliPGCEpisode?
    @State private var playerController = PiliPlusPlayerController()
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var reviews: [PiliPGCReviewItem] = []
    @State private var showReviewComposer = false
    @State private var editingReview: PiliPGCReviewItem?
    @State private var reviewScore = 10
    @State private var reviewText = ""
    @State private var sharePayload: PiliSharePayload?
    @State private var activeSection = 0 // 0: 选集与简介, 1: 评论/点评
    @State private var loading = true
    @State private var error: String?
    @State private var toast: String?

    private var biliPink: Color { settings.accentColor }

    var body: some View {
        VStack(spacing: 0) {
            PiliPlusPlayerView(
                controller: playerController,
                onSelectQuality: { qn in
                    settings.snapshot.defaultQuality = qn
                    if let ep = selectedEp {
                        Task { await playEpisode(ep, qn: qn, resumeAt: playerController.currentSeconds) }
                    }
                },
                onQuickShare: {
                    if let detail {
                        let item = PiliBangumiItem(
                            seasonId: detail.seasonID, title: detail.title, coverURL: detail.coverURL,
                            badge: "", newEpDesc: detail.newEpDesc, score: detail.score,
                            viewCount: 0, firstAid: 0, firstBvid: "", firstCid: 0
                        )
                        sharePayload = .bangumi(item)
                    }
                }
            )

            if settings.snapshot.showBangumiReplies {
                Picker("栏目", selection: $activeSection) {
                    Text("剧集与信息").tag(0)
                    Text("点评 (\(reviews.count))").tag(1)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
            }

            if loading && detail == nil {
                Spacer()
                ProgressView("加载番剧详情...")
                Spacer()
            } else if let error, detail == nil {
                Spacer()
                Text(error).foregroundStyle(.secondary).padding()
                Spacer()
            } else if let detail {
                if activeSection == 0 {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 14) {
                            pgcHeader(detail)
                            pgcActionsRow(detail)
                            if detail.seasons.count > 1 { seasonsStrip(detail) }
                            episodesStrip(detail)
                            if !detail.evaluate.isEmpty {
                                Text("简介")
                                    .font(.subheadline.weight(.semibold))
                                Text(detail.evaluate)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .padding(14)
                    }
                } else {
                    reviewsList(detail)
                }
            }
        }
        .navigationTitle(detail?.title ?? "番剧详情")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $sharePayload) { payload in
            PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                toast = outcome.message
            }
        }
        .sheet(isPresented: $showReviewComposer) {
            NavigationStack {
                Form {
                    Stepper("评分：\(reviewScore) 分", value: $reviewScore, in: 2...10, step: 2)
                    TextField("写下你的短评...", text: $reviewText, axis: .vertical).lineLimit(3...6)
                }
                .navigationTitle(editingReview == nil ? "发表点评" : "修改点评")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("取消") {
                            editingReview = nil
                            showReviewComposer = false
                        }
                    }
                    ToolbarItem(placement: .confirmationAction) {
                        Button(editingReview == nil ? "发布" : "保存") {
                            Task {
                                guard let mid = detail?.mediaID else { return }
                                do {
                                    if let editing = editingReview {
                                        try await PiliPlusAPIClient.shared.modifyPGCReview(mediaID: mid, reviewID: editing.reviewID, score: reviewScore, content: reviewText)
                                        toast = "点评已更新"
                                    } else {
                                        try await PiliPlusAPIClient.shared.postPGCShortReview(mediaID: mid, score: reviewScore, content: reviewText)
                                        toast = "点评已发布"
                                    }
                                    editingReview = nil
                                    showReviewComposer = false
                                    reviewText = ""
                                    reviews = (try? await PiliPlusAPIClient.shared.fetchPGCReviews(mediaID: mid)) ?? reviews
                                } catch { toast = error.localizedDescription }
                            }
                        }
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 20)
            }
        }
        .task(id: seasonID) {
            await loadSeason(targetSeasonID: seasonID, targetEpID: initialEpID)
        }
        .onDisappear { playerController.teardown() }
    }

    private func pgcHeader(_ detail: PiliPGCSeasonDetail) -> some View {
        HStack(alignment: .top, spacing: 12) {
            PiliRemoteImage(url: detail.coverURL, cornerRadius: 8)
                .frame(width: 84, height: 112)
            VStack(alignment: .leading, spacing: 5) {
                Text(detail.title).font(.headline).lineLimit(2)
                if !detail.score.isEmpty {
                    Text("\(detail.score)（\(detail.scoreCount)人评）")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.orange)
                }
                Text("\(detail.newEpDesc) · \(detail.viewsDesc)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                if !detail.styles.isEmpty {
                    Text(detail.styles.prefix(4).joined(separator: " / "))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
            }
            Spacer()
        }
    }

    private func pgcActionsRow(_ detail: PiliPGCSeasonDetail) -> some View {
        HStack(spacing: 10) {
            Button {
                Task {
                    let next = !detail.isFollowed
                    do {
                        try await PiliPlusAPIClient.shared.followPGCSeason(seasonID: detail.seasonID, follow: next)
                        self.detail?.isFollowed = next
                        toast = next ? "已追番" : "已取消追番"
                    } catch { toast = error.localizedDescription }
                }
            } label: {
                Label(detail.isFollowed ? "已追番" : "追番", systemImage: detail.isFollowed ? "heart.fill" : "heart")
                    .font(.subheadline.weight(.semibold))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 8)
                    .background(detail.isFollowed ? Color(uiColor: .secondarySystemFill) : biliPink, in: RoundedRectangle(cornerRadius: 10))
                    .foregroundStyle(detail.isFollowed ? Color.primary : Color.white)
            }
            .buttonStyle(.plain)

            Menu {
                Button("标为：想看") { Task { try? await PiliPlusAPIClient.shared.updatePGCWatchStatus(seasonID: detail.seasonID, status: 1); toast = "已更新为想看" } }
                Button("标为：在看") { Task { try? await PiliPlusAPIClient.shared.updatePGCWatchStatus(seasonID: detail.seasonID, status: 2); toast = "已更新为在看" } }
                Button("标为：看过") { Task { try? await PiliPlusAPIClient.shared.updatePGCWatchStatus(seasonID: detail.seasonID, status: 3); toast = "已更新为看过" } }
            } label: {
                Label("追番状态", systemImage: "bookmark")
                    .font(.subheadline)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
            }

            if let ep = selectedEp {
                Button {
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.triplePGCEpisode(epID: ep.epID)
                            toast = "本集三连成功"
                        } catch { toast = error.localizedDescription }
                    }
                } label: {
                    Label("三连", systemImage: "sparkles")
                        .font(.subheadline)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
                }
                .buttonStyle(.plain)
            }
        }
    }

    private func seasonsStrip(_ detail: PiliPGCSeasonDetail) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(detail.seasons) { s in
                    let active = s.seasonID == detail.seasonID
                    Button(s.title) {
                        Task { await loadSeason(targetSeasonID: s.seasonID, targetEpID: 0) }
                    }
                    .font(.caption.weight(active ? .semibold : .regular))
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(active ? biliPink.opacity(0.15) : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                    .foregroundStyle(active ? biliPink : Color.primary)
                }
            }
        }
    }

    private func episodesStrip(_ detail: PiliPGCSeasonDetail) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("选集（共 \(detail.episodes.count) 话）").font(.subheadline.weight(.semibold))
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 100), spacing: 8)], spacing: 8) {
                ForEach(detail.episodes) { ep in
                    let selected = ep.epID == selectedEp?.epID
                    Button {
                        selectedEp = ep
                        Task { await playEpisode(ep, qn: settings.snapshot.defaultQuality, resumeAt: 0) }
                    } label: {
                        VStack(alignment: .leading, spacing: 2) {
                            HStack {
                                Text(ep.title).font(.caption.weight(.semibold)).lineLimit(1)
                                Spacer()
                                if !ep.badge.isEmpty {
                                    Text(ep.badge).font(.caption2).foregroundStyle(biliPink)
                                }
                            }
                            if !ep.longTitle.isEmpty {
                                Text(ep.longTitle).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                        .padding(8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(selected ? biliPink.opacity(0.15) : Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 8))
                        .foregroundStyle(selected ? biliPink : Color.primary)
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private func reviewsList(_ detail: PiliPGCSeasonDetail) -> some View {
        List {
            Button {
                showReviewComposer = true
            } label: {
                Label("撰写短评", systemImage: "square.and.pencil")
                    .foregroundStyle(biliPink)
            }
            ForEach(reviews) { r in
                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        PiliRemoteImage(url: r.authorAvatar, cornerRadius: 14).frame(width: 28, height: 28)
                        Text(r.authorName).font(.caption.weight(.semibold))
                        Text("★ \(r.score)").font(.caption2).foregroundStyle(.orange)
                        Spacer()
                        Button {
                            Task {
                                try? await PiliPlusAPIClient.shared.likePGCReview(mediaID: detail.mediaID, reviewID: r.reviewID, isLong: r.isLong)
                                toast = "已赞该点评"
                            }
                        } label: {
                            Label("\(r.likes)", systemImage: r.liked ? "hand.thumbsup.fill" : "hand.thumbsup")
                                .font(.caption2)
                        }
                        Button {
                            Task {
                                try? await PiliPlusAPIClient.shared.dislikePGCReview(mediaID: detail.mediaID, reviewID: r.reviewID)
                                toast = "已点踩该点评"
                            }
                        } label: {
                            Image(systemName: "hand.thumbsdown")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Menu {
                            Button("修改点评") {
                                editingReview = r
                                reviewScore = max(2, min(10, r.score))
                                reviewText = r.content
                                showReviewComposer = true
                            }
                            Button("删除点评", role: .destructive) {
                                Task {
                                    do {
                                        try await PiliPlusAPIClient.shared.deletePGCReview(mediaID: detail.mediaID, reviewID: r.reviewID)
                                        reviews.removeAll { $0.id == r.id }
                                        toast = "点评已删除"
                                    } catch { toast = error.localizedDescription }
                                }
                            }
                        } label: {
                            Image(systemName: "ellipsis")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                    }
                    Text(r.content).font(.subheadline)
                }
                .padding(.vertical, 4)
            }
        }
        .listStyle(.plain)
    }

    private func loadSeason(targetSeasonID: Int, targetEpID: Int) async {
        loading = true
        error = nil
        do {
            let d = try await PiliPlusAPIClient.shared.fetchPGCSeasonDetail(seasonID: targetSeasonID, epID: targetEpID)
            detail = d
            loading = false
            let ep = d.episodes.first(where: { $0.epID == targetEpID }) ?? d.episodes.first
            selectedEp = ep
            if let ep {
                await playEpisode(ep, qn: settings.snapshot.defaultQuality, resumeAt: settings.snapshot.skipBangumiOPED ? 85 : 0)
            }
            if d.mediaID > 0 {
                reviews = (try? await PiliPlusAPIClient.shared.fetchPGCReviews(mediaID: d.mediaID)) ?? []
            }
        } catch {
            self.error = error.localizedDescription
            loading = false
        }
    }

    private func playEpisode(_ ep: PiliPGCEpisode, qn: Int, resumeAt: Double) async {
        guard ep.cid > 0 else { return }
        do {
            if settings.snapshot.preferDASH,
               let dash = try? await PiliPlusAPIClient.shared.fetchPGCDashPlayStream(
                   epID: ep.epID, cid: ep.cid, qn: qn,
                   preferredCodec: settings.preferredCodec, preferredAudioQn: settings.preferredAudioQuality
               ),
               let proxyURL = try? await PiliDashLocalProxy.shared.register(bundle: dash, audioOnly: playerController.audioOnlyMode) {
                playerController.configurePlaybackURL(
                    url: proxyURL, quality: dash.quality, qualityLabel: "\(dash.qualityLabel) DASH",
                    qualities: dash.availableQualities, headers: [:],
                    title: ep.title + " " + ep.longTitle, artist: detail?.title ?? "", resumeAt: resumeAt
                )
            } else {
                let stream = try await PiliPlusAPIClient.shared.fetchVideoPlayStream(bvid: ep.bvid, aid: ep.aid, cid: ep.cid, qn: qn)
                playerController.configure(stream: stream, title: ep.title, artist: detail?.title ?? "", resumeAt: resumeAt)
            }
            let dm = await PiliPlusAPIClient.shared.fetchDanmaku(cid: ep.cid)
            playerController.setDanmakuItems(dm)
        } catch {
            playerController.isBuffering = false
            playerController.errorMessage = error.localizedDescription
        }
    }
}

// MARK: - PGC Multi-Filter Index Browser

@MainActor
struct PiliPGCIndexView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var seasonType = 1 // 1: 番剧, 4: 国创, 2: 电影, 3: 纪录片, 5: 电视剧, 7: 综艺
    @State private var groups: [PiliPGCFilterGroup] = []
    @State private var selectedFilters: [String: String] = [:]
    @State private var items: [PiliBangumiItem] = []
    @State private var loading = false
    @State private var selectedSeason: PiliBangumiItem?

    var body: some View {
        VStack(spacing: 0) {
            Picker("类型", selection: $seasonType) {
                Text("番剧").tag(1)
                Text("国创").tag(4)
                Text("电影").tag(2)
                Text("纪录片").tag(3)
                Text("电视剧").tag(5)
                Text("综艺").tag(7)
            }
            .pickerStyle(.segmented)
            .padding(10)
            .onChange(of: seasonType) { _, _ in
                selectedFilters = [:]
                Task { await loadConditionsAndResults() }
            }

            if !groups.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(groups.prefix(5)) { grp in
                            Menu {
                                ForEach(grp.options) { opt in
                                    Button(opt.name) {
                                        selectedFilters[grp.field] = opt.value
                                        Task { await loadResults() }
                                    }
                                }
                            } label: {
                                let cur = grp.options.first { $0.value == selectedFilters[grp.field] }?.name ?? grp.title
                                Label(cur, systemImage: "chevron.down")
                                    .font(.caption)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 6)
                                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.bottom, 8)
                }
            }

            if loading && items.isEmpty {
                Spacer(); ProgressView("加载索引..."); Spacer()
            } else {
                ScrollView {
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 150), spacing: 10)], spacing: 12) {
                        ForEach(items) { item in
                            Button {
                                selectedSeason = item
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    PiliRemoteImage(url: item.coverURL, cornerRadius: 8)
                                        .aspectRatio(0.75, contentMode: .fill)
                                    Text(item.title).font(.caption.weight(.semibold)).lineLimit(2).foregroundStyle(.primary)
                                    Text(item.newEpDesc).font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(12)
                }
            }
        }
        .navigationTitle("影视番剧索引")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if PiliPlusSettingsStore.shared.snapshot.showBangumiTimeline {
                ToolbarItem(placement: .topBarTrailing) {
                    NavigationLink("追番时间表") {
                        PiliBangumiTimelineView(store: store, workspace: workspace)
                    }
                }
            }
        }
        .navigationDestination(item: $selectedSeason) { item in
            PiliPGCDetailView(seasonID: item.seasonId, store: store, workspace: workspace)
        }
        .task { await loadConditionsAndResults() }
    }

    private func loadConditionsAndResults() async {
        loading = true
        groups = (try? await PiliPlusAPIClient.shared.fetchPGCIndexConditions(seasonType: seasonType)) ?? []
        await loadResults()
    }

    private func loadResults() async {
        loading = true
        items = (try? await PiliPlusAPIClient.shared.fetchPGCIndexResults(seasonType: seasonType, filters: selectedFilters, page: 1)) ?? []
        loading = false
    }
}

// MARK: - Live Areas, Follow, Search Discovery

@MainActor
struct PiliLiveDiscoveryView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var tab = 0 // 0: 分区, 1: 关注主播, 2: 搜索直播
    @State private var areas: [PiliLiveArea] = []
    @State private var favTags: [PiliLiveSubArea] = []
    @State private var showFavTagEditor = false
    @State private var selectedFavIDs: Set<Int> = []
    @State private var selectedSubArea: PiliLiveSubArea?
    @State private var areaRooms: [PiliLiveRoomItem] = []
    @State private var followRooms: [PiliLiveRoomItem] = []
    @State private var searchText = ""
    @State private var searchResults: [PiliLiveRoomItem] = []
    @State private var selectedRoom: PiliLiveRoomItem?

    var body: some View {
        VStack(spacing: 0) {
            Picker("直播发现", selection: $tab) {
                Text("直播分区").tag(0)
                Text("关注主播").tag(1)
                Text("搜索直播").tag(2)
            }
            .pickerStyle(.segmented)
            .padding(10)

            if tab == 0 {
                liveAreasContent
            } else if tab == 1 {
                roomsGrid(followRooms, emptyText: "暂无关注的主播正在开播")
            } else {
                VStack(spacing: 0) {
                    HStack {
                        TextField("搜索直播间或主播...", text: $searchText)
                            .textFieldStyle(.roundedBorder)
                            .onSubmit { Task { searchResults = (try? await PiliPlusAPIClient.shared.searchLiveRooms(keyword: searchText, page: 1)) ?? [] } }
                        Button("搜索") {
                            Task { searchResults = (try? await PiliPlusAPIClient.shared.searchLiveRooms(keyword: searchText, page: 1)) ?? [] }
                        }
                    }
                    .padding(.horizontal, 12)
                    roomsGrid(searchResults, emptyText: "输入关键词搜索直播")
                }
            }
        }
        .navigationTitle("直播分区与关注")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedRoom) { room in
            PiliPlusLivePlayerView(room: room, store: store, workspace: workspace)
        }
        .task {
            areas = (try? await PiliPlusAPIClient.shared.fetchLiveAreas()) ?? []
            favTags = (try? await PiliPlusAPIClient.shared.fetchLiveFavTags()) ?? []
            selectedFavIDs = Set(favTags.map(\.areaID))
            followRooms = (try? await PiliPlusAPIClient.shared.fetchLiveFollow(page: 1)) ?? []
        }
        .sheet(isPresented: $showFavTagEditor) {
            NavigationStack {
                List(areas) { parent in
                    Section(parent.name) {
                        ForEach(parent.list) { sub in
                            Button {
                                if selectedFavIDs.contains(sub.areaID) {
                                    selectedFavIDs.remove(sub.areaID)
                                } else {
                                    selectedFavIDs.insert(sub.areaID)
                                }
                            } label: {
                                HStack {
                                    Text(sub.name).foregroundStyle(.primary)
                                    Spacer()
                                    if selectedFavIDs.contains(sub.areaID) {
                                        Image(systemName: "checkmark").foregroundStyle(.pink)
                                    }
                                }
                            }
                        }
                    }
                }
                .navigationTitle("编辑收藏直播分区")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("取消") { showFavTagEditor = false } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("保存") {
                            let ids = Array(selectedFavIDs)
                            Task {
                                try? await PiliPlusAPIClient.shared.setLiveFavTags(ids: ids)
                                favTags = (try? await PiliPlusAPIClient.shared.fetchLiveFavTags()) ?? []
                                showFavTagEditor = false
                            }
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private var liveAreasContent: some View {
        if let sub = selectedSubArea {
            VStack(spacing: 0) {
                HStack {
                    Button {
                        selectedSubArea = nil
                        areaRooms = []
                    } label: {
                        Label("返回全部分区 · \(sub.name)", systemImage: "chevron.left")
                            .font(.subheadline.weight(.semibold))
                    }
                    Spacer()
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
                roomsGrid(areaRooms, emptyText: "加载分区直播间中...")
            }
        } else {
            List {
                Section {
                    if !favTags.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(favTags) { tag in
                                    Button(tag.name) {
                                        selectedSubArea = tag
                                        Task {
                                            areaRooms = (try? await PiliPlusAPIClient.shared.fetchLiveAreaRooms(parentAreaID: tag.parentID, areaID: tag.areaID)) ?? []
                                        }
                                    }
                                    .font(.caption)
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 5)
                                    .background(Color.pink.opacity(0.14), in: Capsule())
                                }
                            }
                        }
                    } else {
                        Text("暂未设置常用直播分区").font(.caption).foregroundStyle(.secondary)
                    }
                } header: {
                    HStack {
                        Text("我的常用分区")
                        Spacer()
                        Button("编辑收藏") { showFavTagEditor = true }
                            .font(.caption)
                    }
                }
                ForEach(areas) { parent in
                    Section(parent.name) {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 10) {
                                ForEach(parent.list.prefix(20)) { sub in
                                    Button {
                                        selectedSubArea = sub
                                        Task {
                                            areaRooms = (try? await PiliPlusAPIClient.shared.fetchLiveAreaRooms(parentAreaID: sub.parentID, areaID: sub.areaID)) ?? []
                                        }
                                    } label: {
                                        VStack(spacing: 4) {
                                            PiliRemoteImage(url: sub.pic, cornerRadius: 8).frame(width: 44, height: 44)
                                            Text(sub.name).font(.caption2).foregroundStyle(.primary).lineLimit(1)
                                        }
                                        .frame(width: 66)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                }
            }
            .listStyle(.insetGrouped)
        }
    }

    private func roomsGrid(_ rooms: [PiliLiveRoomItem], emptyText: String) -> some View {
        ScrollView {
            if rooms.isEmpty {
                Text(emptyText).foregroundStyle(.secondary).padding(32)
            } else {
                LazyVGrid(columns: [GridItem(.flexible(), spacing: 10), GridItem(.flexible(), spacing: 10)], spacing: 10) {
                    ForEach(rooms) { room in
                        Button {
                            selectedRoom = room
                        } label: {
                            VStack(alignment: .leading, spacing: 4) {
                                PiliRemoteImage(url: room.coverURL.isEmpty ? room.face : room.coverURL, cornerRadius: 8)
                                    .aspectRatio(16.0 / 9.0, contentMode: .fill)
                                Text(room.title).font(.caption.weight(.medium)).lineLimit(1).foregroundStyle(.primary)
                                Text("\(room.uname) · \(PiliFormat.count(room.online))").font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(12)
            }
        }
    }
}

// MARK: - Article / Opus Reader, Audio Player, Built-in WebView

@MainActor
struct PiliArticleReaderView: View {
    let cvID: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var detail: PiliArticleDetail?
    @State private var isFavored = false
    @State private var sharePayload: PiliSharePayload?
    @State private var loading = true
    @State private var toast: String?

    var body: some View {
        ScrollView {
            if loading {
                ProgressView("加载专栏文章...").padding(40)
            } else if let detail {
                VStack(alignment: .leading, spacing: 14) {
                    if !detail.bannerURL.isEmpty {
                        PiliRemoteImage(url: detail.bannerURL, cornerRadius: 10)
                            .aspectRatio(16.0 / 9.0, contentMode: .fill)
                    }
                    Text(detail.title).font(.title3.bold())
                    HStack(spacing: 8) {
                        PiliRemoteImage(url: detail.authorFace, cornerRadius: 15).frame(width: 30, height: 30)
                        Text(detail.authorName).font(.subheadline.weight(.medium))
                        Spacer()
                        Text("\(PiliFormat.count(detail.viewCount))阅读 · \(PiliFormat.count(detail.likeCount))赞")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Divider()
                    ForEach(detail.paragraphs, id: \.self) { para in
                        Text(para)
                            .font(.body)
                            .lineSpacing(5)
                            .textSelection(.enabled)
                    }
                    ForEach(detail.imageURLs.prefix(12), id: \.self) { imgURL in
                        PiliRemoteImage(url: imgURL, cornerRadius: 8)
                            .frame(maxWidth: .infinity)
                            .frame(height: 220)
                    }
                }
                .padding(16)
            } else {
                Text("未能加载专栏内容").foregroundStyle(.secondary).padding(40)
            }
        }
        .navigationTitle("专栏 cv\(cvID)")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if let detail {
                    HStack(spacing: 12) {
                        Button {
                            let next = !isFavored
                            Task {
                                do {
                                    try await PiliPlusAPIClient.shared.toggleFavArticle(id: detail.cvID, add: next)
                                    isFavored = next
                                    toast = next ? "已收藏专栏" : "已取消专栏收藏"
                                } catch { toast = error.localizedDescription }
                            }
                        } label: {
                            Image(systemName: isFavored ? "star.fill" : "star")
                                .foregroundStyle(isFavored ? Color.orange : Color.primary)
                        }
                        Button {
                            sharePayload = .article(cvID: detail.cvID, title: detail.title, author: detail.authorName, coverURL: detail.bannerURL)
                        } label: {
                            Image(systemName: "paperplane.fill").foregroundStyle(Color.green)
                        }
                    }
                }
            }
        }
        .sheet(item: $sharePayload) { payload in
            PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                toast = outcome.message
            }
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast)
                    .font(.caption)
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 16)
            }
        }
        .task {
            detail = try? await PiliPlusAPIClient.shared.fetchArticleDetail(cvID: cvID)
            loading = false
        }
    }
}

@MainActor
struct PiliAudioPlayerView: View {
    let sid: Int
    @State private var track: PiliAudioTrack?
    @State private var player: AVPlayer?
    @State private var isPlaying = false
    @State private var isViewVisible = false

    var body: some View {
        VStack(spacing: 20) {
            Spacer()
            PiliRemoteImage(url: track?.coverURL ?? "", placeholderSymbol: "music.note", cornerRadius: 16)
                .frame(width: 220, height: 220)
            Text(track?.title ?? "正在加载音频...")
                .font(.headline)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 24)
            if let author = track?.author, !author.isEmpty {
                Text(author).font(.subheadline).foregroundStyle(.secondary)
            }
            Button {
                guard let player else { return }
                if isPlaying { player.pause(); isPlaying = false }
                else {
                    if let fetched = track {
                        let sec = player.currentTime().seconds
                        PiliAudioSessionCoordinator.shared.activatePlayback(
                            title: fetched.title,
                            artist: fetched.author,
                            duration: Double(fetched.duration),
                            currentTime: sec.isFinite ? max(0, sec) : 0,
                            rate: 1.0,
                            player: player
                        )
                    }
                    player.play()
                    isPlaying = true
                }
            } label: {
                Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                    .font(.system(size: 56))
                    .foregroundStyle(Color(red: 0.984, green: 0.447, blue: 0.6))
            }
            .disabled(player == nil)
            Spacer()
        }
        .navigationTitle("音频 au\(sid)")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            isViewVisible = true
        }
        .task {
            isViewVisible = true
            guard let fetched = try? await PiliPlusAPIClient.shared.fetchAudioTrack(sid: sid),
                  !Task.isCancelled, isViewVisible else {
                return
            }
            track = fetched
            if let url = URL(string: fetched.streamURL) {
                let asset = AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": ["Referer": PiliPlusAPIClient.referer]])
                let avPlayer = AVPlayer(playerItem: AVPlayerItem(asset: asset))
                player = avPlayer
                PiliAudioSessionCoordinator.shared.activatePlayback(
                    title: fetched.title,
                    artist: fetched.author,
                    duration: Double(fetched.duration),
                    currentTime: 0,
                    rate: 1.0,
                    player: avPlayer
                )
                avPlayer.play()
                isPlaying = true
            }
        }
        .onDisappear {
            isViewVisible = false
            let active = player
            active?.pause()
            active?.replaceCurrentItem(with: nil)
            player = nil
            isPlaying = false
            PiliAudioSessionCoordinator.shared.deactivatePlayback(for: active)
        }
    }
}

struct PiliBuiltInWebView: UIViewRepresentable {
    let url: URL

    func makeUIView(context: Context) -> WKWebView {
        let web = WKWebView()
        web.load(URLRequest(url: url))
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    static func dismantleUIView(_ uiView: WKWebView, coordinator: ()) {
        uiView.stopLoading()
        uiView.pauseAllMediaPlayback()
        uiView.loadHTMLString("", baseURL: nil)
    }
}
