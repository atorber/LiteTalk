import PhotosUI
import SwiftUI
import UIKit

@MainActor
struct PiliPlusVideoDetailView: View {
    let initialVideo: PiliVideoItem
    let store: DemoStore
    let workspace: NativeWorkspace?
    var onSearchTag: ((String) -> Void)? = nil

    @State private var groupStore = PiliQuickShareGroupStore.shared
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var downloads = PiliDownloadManager.shared
    @State private var notesStore = PiliVideoNoteStore.shared
    @State private var playerController = PiliPlusPlayerController()
    @State private var video: PiliVideoItem
    @State private var detail: PiliVideoDetail?
    @State private var currentCID: Int
    @State private var activeTab = 0
    @State private var expandDesc = false

    // Extended Metadata
    @State private var aiSummary: PiliAISummary?
    @State private var expandAI = false
    @State private var season: PiliUGCSeason?
    @State private var staff: [PiliVideoStaff] = []
    @State private var graphVersion: Int = 0
    @State private var interactiveNode: PiliInteractiveNode?
    @State private var celebrateTriple = false
    @State private var continuousPlay = true

    // Comments & Emotes
    @State private var replies: [PiliReplyItem] = []
    @State private var replySort = 2
    @State private var replyPage = 1
    @State private var loadingReplies = false
    @State private var commentInput = ""
    @State private var sendAsDanmaku = false
    @State private var showEmotePicker = false
    @State private var emotePackages: [PiliEmotePackage] = []
    @State private var pickedCommentPhoto: PhotosPickerItem?
    @State private var pickedCommentImageData: Data?
    @State private var selectedParentReply: PiliReplyItem?
    @State private var saveCardReply: PiliReplyItem?

    // Sheets & Nav
    @State private var sharePayload: PiliSharePayload?
    @State private var showGroupManager = false
    @State private var showFavSheet = false
    @State private var showNotesSheet = false
    @State private var selectedAuthorMid: Int?
    @State private var selectedRelatedVideo: PiliVideoItem?
    @State private var toastText: String?
    @State private var oneTapSending = false

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)

    init(
        video: PiliVideoItem,
        store: DemoStore,
        workspace: NativeWorkspace?,
        onSearchTag: ((String) -> Void)? = nil
    ) {
        self.initialVideo = video
        self.store = store
        self.workspace = workspace
        self.onSearchTag = onSearchTag
        _video = State(initialValue: video)
        _currentCID = State(initialValue: video.cid)
    }

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                PiliPlusPlayerView(
                    controller: playerController,
                    onSelectQuality: { qn in
                        settings.snapshot.defaultQuality = qn
                        Task { await reloadStream(cid: currentCID, qn: qn, resumeAt: playerController.currentSeconds) }
                    },
                    onQuickShare: {
                        sharePayload = .video(video)
                    }
                )
                if let node = interactiveNode, !node.choices.isEmpty {
                    interactiveOverlay(node)
                }
            }

            subTabBar

            TabView(selection: $activeTab) {
                introScrollView.tag(0)
                commentsView.tag(1)
                relatedScrollView.tag(2)
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
        }
        .navigationTitle(video.bvid.isEmpty ? "视频详情" : video.bvid)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack(spacing: 12) {
                    Menu {
                        if graphVersion > 0 {
                            Button("加载互动视频选项") {
                                Task { await loadInteractiveBranch() }
                            }
                        }
                        Button("学习笔记（\(notesStore.notes(for: video.bvid).count)）") {
                            showNotesSheet = true
                        }
                        Button("不感兴趣 / 减少此类推荐", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.dislikeFeedVideo(aid: video.aid)
                                showToast("已反馈减少推荐")
                            }
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                    Button {
                        sharePayload = .video(video)
                    } label: {
                        Image(systemName: "paperplane.fill")
                            .foregroundStyle(biliPink)
                    }
                }
            }
        }
        .overlay {
            if celebrateTriple {
                Image(systemName: "sparkles")
                    .font(.system(size: 64))
                    .foregroundStyle(biliPink)
                    .transition(.scale.combined(with: .opacity))
            }
        }
        .overlay(alignment: .bottom) {
            if let toastText {
                Text(toastText)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 24)
                    .transition(.opacity.combined(with: .move(edge: .bottom)))
            }
        }
        .sheet(item: $sharePayload) { payload in
            PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                showToast(outcome.message)
            }
        }
        .sheet(isPresented: $showGroupManager) {
            PiliQuickShareGroupManagerSheet(store: store, workspace: workspace)
        }
        .sheet(isPresented: $showFavSheet) {
            PiliPlusFavoritePickerSheet(aid: video.aid) { updatedFav in
                detail?.favored = updatedFav
                showToast(updatedFav ? "已更新收藏" : "已取消收藏")
            }
        }
        .sheet(isPresented: $showNotesSheet) {
            PiliVideoNotesSheet(
                bvid: video.bvid,
                videoTitle: video.title,
                currentSeconds: { playerController.currentSeconds },
                onJumpTo: { sec in playerController.seek(to: sec) }
            )
        }
        .sheet(item: $selectedParentReply) { parent in
            PiliPlusSubReplySheet(
                oid: Int64(video.aid),
                rootReply: parent,
                onToast: showToast
            )
        }
        .sheet(item: $saveCardReply) { reply in
            PiliSaveCardSheet(
                author: reply.uname,
                title: video.title,
                bodyText: reply.message,
                subtitle: "评论于 \(PiliFormat.relativeDate(reply.ctime)) \(reply.location)"
            )
        }
        .navigationDestination(item: $selectedAuthorMid) { mid in
            PiliPlusUserSpaceView(mid: mid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedRelatedVideo) { nextVideo in
            PiliPlusVideoDetailView(video: nextVideo, store: store, workspace: workspace, onSearchTag: onSearchTag)
        }
        .task(id: initialVideo.id) {
            groupStore.switchAccount(workspace?.account)
            playerController.onPlaybackEnded = { handlePlaybackEnded() }
            await loadAll()
        }
        .onDisappear {
            let aid = video.aid
            let cid = currentCID
            let progress = Int(playerController.currentSeconds)
            playerController.teardown()
            Task {
                await PiliPlusAPIClient.shared.reportHeartbeat(aid: aid, cid: cid, playedSeconds: progress)
                await PiliPlusAPIClient.shared.reportHistory(aid: aid, cid: cid, progressSeconds: progress)
            }
        }
    }

    private func interactiveOverlay(_ node: PiliInteractiveNode) -> some View {
        VStack(spacing: 8) {
            Text(node.title)
                .font(.caption.weight(.semibold))
                .foregroundStyle(Color.white)
            HStack(spacing: 8) {
                ForEach(node.choices) { ch in
                    Button {
                        interactiveNode = nil
                        currentCID = ch.cid
                        Task { await reloadStream(cid: ch.cid, qn: settings.snapshot.defaultQuality, resumeAt: 0) }
                    } label: {
                        Text(ch.option)
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(biliPink.opacity(0.9), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(12)
        .background(.black.opacity(0.78), in: RoundedRectangle(cornerRadius: 12))
    }

    private var subTabBar: some View {
        HStack(spacing: 0) {
            tabButton("简介", index: 0)
            tabButton("评论", index: 1)
            tabButton("相关推荐", index: 2)
        }
        .frame(height: 40)
        .background(Color(uiColor: .secondarySystemGroupedBackground))
        .overlay(alignment: .bottom) { Divider() }
    }

    private func tabButton(_ title: String, index: Int) -> some View {
        Button {
            withAnimation(.easeInOut(duration: 0.18)) {
                activeTab = index
            }
            if index == 1 && replies.isEmpty && !loadingReplies {
                Task { await loadReplies(reset: true) }
            }
        } label: {
            VStack(spacing: 4) {
                Text(title)
                    .font(.subheadline.weight(activeTab == index ? .semibold : .regular))
                    .foregroundStyle(activeTab == index ? biliPink : Color.secondary)
                Rectangle()
                    .fill(activeTab == index ? biliPink : .clear)
                    .frame(width: 24, height: 2.5)
                    .clipShape(Capsule())
            }
            .frame(maxWidth: .infinity)
        }
        .buttonStyle(.plain)
    }

    // MARK: - Intro View

    private var introScrollView: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                authorRow
                if !staff.isEmpty { staffRow }
                titleAndMetaBlock
                if let aiSummary { aiSummaryCard(aiSummary) }
                quickWeChatGroupBanner
                actionToolbar
                if video.pages.count > 1 { pagesSection }
                if let season { ugcSeasonSection(season) }
                if !playerController.chapters.isEmpty { chaptersSection }
                if let tags = detail?.tags, !tags.isEmpty { tagsSection(tags) }
                if let related = detail?.related, !related.isEmpty {
                    Divider()
                    HStack {
                        Text("接下来播放")
                            .font(.subheadline.weight(.semibold))
                        Spacer()
                        Toggle("自动连播", isOn: $continuousPlay)
                            .labelsHidden()
                            .scaleEffect(0.8)
                    }
                    ForEach(related.prefix(8)) { rel in
                        relatedRow(rel)
                    }
                }
            }
            .padding(14)
        }
        .background(Color(uiColor: .systemGroupedBackground))
    }

    private var authorRow: some View {
        HStack(spacing: 10) {
            Button {
                if video.authorMid > 0 { selectedAuthorMid = video.authorMid }
            } label: {
                HStack(spacing: 10) {
                    PiliRemoteImage(url: video.authorFace, placeholderSymbol: "person.fill", cornerRadius: 20)
                        .frame(width: 38, height: 38)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(video.authorName.isEmpty ? "UP主" : video.authorName)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(.primary)
                        if let fans = detail?.followerCount, fans > 0 {
                            Text("\(PiliFormat.count(fans)) 粉丝")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .buttonStyle(.plain)

            Spacer()

            if video.authorMid > 0 {
                let isFollowed = detail?.following == true
                Button {
                    Task { await toggleFollow() }
                } label: {
                    Text(isFollowed ? "已关注" : "+ 关注")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(isFollowed ? Color.secondary : Color.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(isFollowed ? Color(uiColor: .secondarySystemFill) : biliPink, in: Capsule())
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var staffRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                ForEach(staff) { member in
                    Button {
                        selectedAuthorMid = member.mid
                    } label: {
                        HStack(spacing: 6) {
                            PiliRemoteImage(url: member.face, placeholderSymbol: "person.fill", cornerRadius: 12)
                                .frame(width: 24, height: 24)
                            VStack(alignment: .leading, spacing: 0) {
                                Text(member.name).font(.caption2.weight(.semibold)).foregroundStyle(.primary)
                                Text(member.title).font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                        .padding(.horizontal, 8)
                        .padding(.vertical, 5)
                        .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private var titleAndMetaBlock: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 6) {
                Text(video.title)
                    .font(.headline)
                    .lineLimit(expandDesc ? nil : 2)
                Spacer(minLength: 4)
                Image(systemName: expandDesc ? "chevron.up" : "chevron.down")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.top, 4)
            }
            .contentShape(Rectangle())
            .onTapGesture {
                withAnimation(.easeInOut(duration: 0.18)) { expandDesc.toggle() }
            }

            HStack(spacing: 12) {
                Label(PiliFormat.count(video.viewCount), systemImage: "play.rectangle")
                Label(PiliFormat.count(video.danmakuCount), systemImage: "text.bubble")
                if video.pubDate > 0 {
                    Text(PiliFormat.relativeDate(video.pubDate))
                }
                if !video.bvid.isEmpty {
                    Button {
                        UIPasteboard.general.string = video.webURL
                        showToast("已复制视频链接")
                    } label: {
                        Text(video.bvid).underline()
                    }
                    .buttonStyle(.plain)
                }
            }
            .font(.caption)
            .foregroundStyle(.secondary)

            if expandDesc, !video.desc.isEmpty {
                Text(video.desc)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.top, 2)
                    .textSelection(.enabled)
            }
        }
    }

    private func aiSummaryCard(_ ai: PiliAISummary) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Label("AI 视频总结", systemImage: "sparkles")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(biliPink)
                Spacer()
                Button(expandAI ? "收起" : "展开") {
                    withAnimation { expandAI.toggle() }
                }
                .font(.caption)
            }
            if !ai.summary.isEmpty {
                Text(ai.summary)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(expandAI ? nil : 2)
            }
            if expandAI {
                ForEach(ai.outlines) { section in
                    VStack(alignment: .leading, spacing: 4) {
                        Button {
                            playerController.seek(to: section.timestamp)
                        } label: {
                            Text("\(PiliFormat.duration(Int(section.timestamp))) \(section.title)")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.blue)
                        }
                        ForEach(section.partOutline) { part in
                            Button {
                                playerController.seek(to: part.timestamp)
                            } label: {
                                Text("• \(PiliFormat.duration(Int(part.timestamp))) \(part.content)")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                    .multilineTextAlignment(.leading)
                            }
                        }
                    }
                }
            }
        }
        .padding(10)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    @ViewBuilder
    private var quickWeChatGroupBanner: some View {
        VStack(alignment: .leading, spacing: 8) {
            if let defGroup = groupStore.defaultGroup {
                HStack(spacing: 10) {
                    Image(systemName: defGroup.symbol)
                        .foregroundStyle(Color.white)
                        .frame(width: 30, height: 30)
                        .background(Color.green, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                    VStack(alignment: .leading, spacing: 2) {
                        Text("一键分享到「\(defGroup.name)」")
                            .font(.subheadline.weight(.semibold))
                        Text("\(defGroup.memberIDs.count) 位微信联系人/群聊")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    if groupStore.groups.count > 1 {
                        Menu {
                            ForEach(groupStore.groups) { grp in
                                Button {
                                    Task { await oneTapShare(group: grp) }
                                } label: {
                                    Label("\(grp.name) (\(grp.memberIDs.count))", systemImage: grp.symbol)
                                }
                            }
                            Divider()
                            Button("管理快速分享分组") { showGroupManager = true }
                        } label: {
                            Image(systemName: "chevron.down.circle")
                                .font(.title3)
                                .foregroundStyle(.secondary)
                        }
                    }
                    Button {
                        Task { await oneTapShare(group: defGroup) }
                    } label: {
                        HStack(spacing: 4) {
                            if oneTapSending { ProgressView().controlSize(.mini).tint(.white) }
                            Text(oneTapSending ? "发送中" : "一键发送")
                                .font(.caption.weight(.semibold))
                        }
                        .foregroundStyle(Color.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 7)
                        .background(Color.green, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .disabled(oneTapSending)
                }
            } else {
                HStack {
                    Label("配置快速分享联系人组，可在此一键群发视频卡片", systemImage: "person.3.fill")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Spacer()
                    Button("去配置") { showGroupManager = true }
                        .font(.caption.weight(.semibold))
                }
            }
        }
        .padding(12)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private var actionToolbar: some View {
        let dlTask = downloads.task(for: video.bvid, cid: currentCID)
        return ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 14) {
                actionButton(
                    icon: (detail?.liked == true) ? "hand.thumbsup.fill" : "hand.thumbsup",
                    label: video.likeCount > 0 ? PiliFormat.count(video.likeCount) : "点赞",
                    active: detail?.liked == true
                ) { Task { await toggleLike() } }

                actionButton(
                    icon: "dollarsign.circle" + ((detail?.coined == true) ? ".fill" : ""),
                    label: video.coinCount > 0 ? PiliFormat.count(video.coinCount) : "投币",
                    active: detail?.coined == true
                ) { Task { await giveCoin() } }

                actionButton(
                    icon: (detail?.favored == true) ? "star.fill" : "star",
                    label: video.favCount > 0 ? PiliFormat.count(video.favCount) : "收藏",
                    active: detail?.favored == true
                ) { showFavSheet = true }

                actionButton(icon: "sparkles", label: "三连", active: celebrateTriple) {
                    Task { await doTriple() }
                }

                actionButton(icon: "clock.arrow.circlepath", label: "稍后再看", active: false) {
                    Task { await addWatchLater() }
                }

                actionButton(
                    icon: dlTask?.status == .completed ? "arrow.down.circle.fill" : "arrow.down.circle",
                    label: dlTask == nil ? "缓存" : (dlTask?.status == .downloading ? "\(Int((dlTask?.progress ?? 0) * 100))%" : dlTask?.status.title ?? "缓存"),
                    active: dlTask?.status == .completed
                ) {
                    if let dlTask, dlTask.status == .downloading {
                        downloads.pauseOrCancel(id: dlTask.id)
                        showToast("已暂停缓存")
                    } else {
                        downloads.enqueue(video: video, cid: currentCID, quality: settings.snapshot.defaultQuality)
                        showToast("已加入离线缓存队列")
                    }
                }

                actionButton(icon: "note.text", label: "记笔记", active: false) {
                    showNotesSheet = true
                }

                actionButton(icon: "paperplane.fill", label: "分享", active: true) {
                    sharePayload = .video(video)
                }
            }
            .padding(.horizontal, 12)
        }
        .padding(.vertical, 10)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func actionButton(icon: String, label: String, active: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            VStack(spacing: 4) {
                Image(systemName: icon)
                    .font(.title3)
                    .foregroundStyle(active ? biliPink : Color.primary)
                Text(label)
                    .font(.caption2)
                    .foregroundStyle(active ? biliPink : Color.secondary)
                    .lineLimit(1)
            }
            .frame(minWidth: 50)
        }
        .buttonStyle(.plain)
    }

    private var pagesSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("选集（共 \(video.pages.count) P）")
                .font(.subheadline.weight(.semibold))
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(video.pages) { page in
                        let selected = page.cid == currentCID
                        Button {
                            currentCID = page.cid
                            Task { await reloadStream(cid: page.cid, qn: settings.snapshot.defaultQuality, resumeAt: 0) }
                        } label: {
                            Text("P\(page.page) \(page.part)")
                                .font(.caption.weight(selected ? .semibold : .regular))
                                .lineLimit(1)
                                .foregroundStyle(selected ? biliPink : Color.primary)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 8)
                                .frame(maxWidth: 180)
                                .background(
                                    selected ? biliPink.opacity(0.14) : Color(uiColor: .secondarySystemGroupedBackground),
                                    in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
    }

    private func ugcSeasonSection(_ season: PiliUGCSeason) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("合集 · \(season.title)")
                    .font(.subheadline.weight(.semibold))
                    .lineLimit(1)
                Spacer()
                Text("共 \(season.episodes.count) 集")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(season.episodes) { ep in
                        let selected = ep.bvid == video.bvid
                        Button {
                            let next = PiliVideoItem(
                                aid: ep.aid,
                                bvid: ep.bvid,
                                cid: ep.cid,
                                title: ep.title,
                                coverURL: ep.coverURL,
                                authorName: video.authorName,
                                authorMid: video.authorMid,
                                durationSeconds: ep.duration
                            )
                            selectedRelatedVideo = next
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(ep.title)
                                    .font(.caption.weight(selected ? .semibold : .regular))
                                    .foregroundStyle(selected ? biliPink : Color.primary)
                                    .lineLimit(1)
                                Text(PiliFormat.duration(ep.duration))
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.horizontal, 10)
                            .padding(.vertical, 7)
                            .frame(width: 150, alignment: .leading)
                            .background(
                                selected ? biliPink.opacity(0.14) : Color(uiColor: .secondarySystemGroupedBackground),
                                in: RoundedRectangle(cornerRadius: 8, style: .continuous)
                            )
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
    }

    private var chaptersSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("视频分段")
                .font(.subheadline.weight(.semibold))
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    ForEach(playerController.chapters) { ch in
                        Button {
                            playerController.seek(to: ch.from)
                        } label: {
                            Text("\(PiliFormat.duration(Int(ch.from))) \(ch.title)")
                                .font(.caption)
                                .foregroundStyle(.primary)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
        }
    }

    private func tagsSection(_ tags: [String]) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(tags.prefix(12), id: \.self) { tag in
                    Button {
                        onSearchTag?(tag)
                    } label: {
                        Text("# \(tag)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 5)
                            .background(Color(uiColor: .secondarySystemFill), in: Capsule())
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private var relatedScrollView: some View {
        ScrollView {
            LazyVStack(spacing: 10) {
                ForEach(detail?.related ?? []) { rel in
                    relatedRow(rel)
                }
            }
            .padding(14)
        }
        .background(Color(uiColor: .systemGroupedBackground))
    }

    private func relatedRow(_ item: PiliVideoItem) -> some View {
        HStack(spacing: 10) {
            ZStack(alignment: .bottomTrailing) {
                PiliRemoteImage(url: item.coverURL, cornerRadius: 8)
                    .frame(width: 128, height: 78)
                if item.durationSeconds > 0 {
                    Text(PiliFormat.duration(item.durationSeconds))
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(Color.white)
                        .padding(.horizontal, 5)
                        .padding(.vertical, 2)
                        .background(.black.opacity(0.72), in: RoundedRectangle(cornerRadius: 4))
                        .padding(4)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { selectedRelatedVideo = item }

            VStack(alignment: .leading, spacing: 4) {
                Text(item.title)
                    .font(.subheadline.weight(.medium))
                    .lineLimit(2)
                Spacer(minLength: 2)
                HStack {
                    Text(item.authorName).lineLimit(1)
                    Spacer()
                    Text("\(PiliFormat.count(item.viewCount))播放")
                    Button {
                        sharePayload = .video(item)
                    } label: {
                        Image(systemName: "paperplane.fill")
                            .font(.caption)
                            .foregroundStyle(biliPink)
                            .padding(5)
                    }
                    .buttonStyle(.plain)
                }
                .font(.caption2)
                .foregroundStyle(.secondary)
            }
            .contentShape(Rectangle())
            .onTapGesture { selectedRelatedVideo = item }
        }
        .padding(8)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
    }

    // MARK: - Comments View

    private var commentsView: some View {
        VStack(spacing: 0) {
            List {
                Section {
                    HStack {
                        Text(replySort == 2 ? "热门评论" : "最新评论")
                            .font(.subheadline.weight(.semibold))
                        Spacer()
                        Picker("排序", selection: $replySort) {
                            Text("按热度").tag(2)
                            Text("按时间").tag(1)
                        }
                        .pickerStyle(.segmented)
                        .frame(width: 140)
                        .onChange(of: replySort) { _, _ in
                            Task { await loadReplies(reset: true) }
                        }
                    }
                }

                if loadingReplies && replies.isEmpty {
                    ProgressView("正在加载评论…")
                } else if replies.isEmpty {
                    Text("暂无评论").foregroundStyle(.secondary)
                } else {
                    let visibleReplies = replies.filter { !(settings.snapshot.hideGoodsComments && $0.isGoods) }
                    ForEach(visibleReplies) { reply in
                        replyCell(reply)
                    }
                    Button {
                        Task { await loadReplies(reset: false) }
                    } label: {
                        HStack {
                            Spacer()
                            if loadingReplies { ProgressView() } else { Text("加载更多评论") }
                            Spacer()
                        }
                    }
                }
            }
            .listStyle(.plain)

            if showEmotePicker {
                emotePickerBar
            }

            HStack(spacing: 8) {
                Button {
                    sendAsDanmaku.toggle()
                } label: {
                    Text(sendAsDanmaku ? "弹幕" : "评论")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(sendAsDanmaku ? Color.white : biliPink)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 7)
                        .background(sendAsDanmaku ? biliPink : biliPink.opacity(0.14), in: Capsule())
                }
                Button {
                    withAnimation { showEmotePicker.toggle() }
                    if emotePackages.isEmpty {
                        Task { emotePackages = await PiliPlusAPIClient.shared.fetchEmotePanel(business: "reply") }
                    }
                } label: {
                    Image(systemName: "face.smiling")
                        .foregroundStyle(showEmotePicker ? biliPink : Color.secondary)
                }
                if !sendAsDanmaku {
                    let hasPickedImage = pickedCommentImageData != nil
                    let pickerTint = biliPink
                    PhotosPicker(selection: $pickedCommentPhoto, matching: .images) {
                        Image(systemName: hasPickedImage ? "photo.fill" : "photo")
                            .foregroundStyle(hasPickedImage ? pickerTint : Color.secondary)
                    }
                    .onChange(of: pickedCommentPhoto) { _, item in
                        Task {
                            if let raw = try? await item?.loadTransferable(type: Data.self),
                               let ui = UIImage(data: raw) {
                                pickedCommentImageData = ui.jpegData(compressionQuality: 0.85)
                            } else {
                                pickedCommentImageData = nil
                            }
                        }
                    }
                }
                TextField(sendAsDanmaku ? "发一条友善的弹幕" : "发一条友善的评论", text: $commentInput)
                    .textFieldStyle(.roundedBorder)
                Button("发送") {
                    Task { await submitCommentOrDanmaku() }
                }
                .buttonStyle(.borderedProminent)
                .tint(biliPink)
                .disabled(commentInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && pickedCommentImageData == nil)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.ultraThinMaterial)
        }
    }

    private var emotePickerBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(emotePackages.prefix(4)) { pkg in
                    ForEach(pkg.emotes.prefix(20)) { em in
                        Button {
                            commentInput.append(em.text)
                        } label: {
                            PiliRemoteImage(url: em.url, cornerRadius: 4)
                                .frame(width: 28, height: 28)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
        }
        .background(Color(uiColor: .secondarySystemBackground))
    }

    private func replyCell(_ reply: PiliReplyItem) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                PiliRemoteImage(url: reply.avatar, placeholderSymbol: "person.fill", cornerRadius: 15)
                    .frame(width: 30, height: 30)
                VStack(alignment: .leading, spacing: 1) {
                    Text(reply.uname).font(.caption.weight(.semibold))
                    HStack(spacing: 6) {
                        Text(PiliFormat.relativeDate(reply.ctime))
                        if !reply.location.isEmpty { Text(reply.location) }
                    }
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                }
                Spacer()
                Menu {
                    Button(reply.liked ? "取消点赞" : "点赞") {
                        Task { await toggleReplyLike(reply) }
                    }
                    Button("点踩") {
                        Task {
                            try? await PiliPlusAPIClient.shared.hateReply(oid: reply.oid, rpid: reply.rpid, hate: true)
                            showToast("已点踩")
                        }
                    }
                    Button("复制评论内容") {
                        UIPasteboard.general.string = reply.message
                        showToast("已复制评论")
                    }
                    Button("生成卡片图保存") {
                        saveCardReply = reply
                    }
                    Button("检测评论是否被阿瓦隆屏蔽") {
                        Task {
                            let res = await PiliPlusAPIClient.shared.checkReplyShadowBan(oid: reply.oid, rpid: reply.rpid)
                            showToast(res)
                        }
                    }
                    Button("置顶评论") {
                        Task {
                            try? await PiliPlusAPIClient.shared.topReply(oid: reply.oid, rpid: reply.rpid, top: true)
                            showToast("已请求置顶")
                        }
                    }
                    Button("删除评论", role: .destructive) {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.deleteReply(oid: reply.oid, rpid: reply.rpid)
                                replies.removeAll { $0.id == reply.id }
                                showToast("已删除评论")
                            } catch {
                                showToast(error.localizedDescription)
                            }
                        }
                    }
                    Button("举报评论", role: .destructive) {
                        Task {
                            try? await PiliPlusAPIClient.shared.reportReply(oid: reply.oid, rpid: reply.rpid, reason: 0)
                            showToast("已举报该评论")
                        }
                    }
                } label: {
                    Image(systemName: "ellipsis")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .padding(6)
                }
                Button {
                    Task { await toggleReplyLike(reply) }
                } label: {
                    HStack(spacing: 3) {
                        Image(systemName: reply.liked ? "hand.thumbsup.fill" : "hand.thumbsup")
                        if reply.likeCount > 0 { Text("\(reply.likeCount)") }
                    }
                    .font(.caption)
                    .foregroundStyle(reply.liked ? biliPink : Color.secondary)
                }
                .buttonStyle(.plain)
            }
            Text(reply.message)
                .font(.subheadline)
                .fixedSize(horizontal: false, vertical: true)
            if !reply.pictures.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(reply.pictures) { pic in
                            PiliRemoteImage(url: pic.imgSrc, cornerRadius: 6)
                                .frame(width: 78, height: 78)
                        }
                    }
                }
            }
            if reply.subReplyCount > 0 || !reply.subReplies.isEmpty {
                Button {
                    selectedParentReply = reply
                } label: {
                    Text("查看共 \(max(reply.subReplyCount, reply.subReplies.count)) 条回复 ›")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.blue)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.vertical, 4)
    }

    // MARK: - Actions

    private func loadAll() async {
        do {
            let fetched = try await PiliPlusAPIClient.shared.fetchVideoDetail(
                bvid: initialVideo.bvid,
                aid: initialVideo.aid
            )
            detail = fetched
            video = fetched.video
            let cid = fetched.video.cid > 0 ? fetched.video.cid : (fetched.video.pages.first?.cid ?? currentCID)
            currentCID = cid

            async let extraTask = PiliPlusAPIClient.shared.fetchVideoSeasonAndStaff(bvid: fetched.video.bvid)
            await reloadStream(cid: cid, qn: settings.snapshot.defaultQuality, resumeAt: 0)
            let extra = await extraTask
            season = extra.season
            staff = extra.staff
            graphVersion = extra.graphVersion
        } catch {
            if currentCID > 0 {
                await reloadStream(cid: currentCID, qn: settings.snapshot.defaultQuality, resumeAt: 0)
            } else {
                playerController.isBuffering = false
                playerController.errorMessage = error.localizedDescription
            }
        }
    }

    private func reloadStream(cid: Int, qn: Int, resumeAt: Double) async {
        guard cid > 0 else {
            playerController.isBuffering = false
            playerController.errorMessage = "缺少视频分P CID"
            return
        }
        playerController.currentCID = cid
        playerController.currentBVID = video.bvid
        playerController.mediaTitle = video.title
        playerController.mediaArtist = video.authorName

        let sponsorCategories = PiliSponsorCategory.allCases.filter { settings.action(for: $0) != .ignore }
        let sponsorServer = settings.snapshot.sponsorBlockServer
        async let dmTask = PiliPlusAPIClient.shared.fetchDanmaku(cid: cid)
        async let v2Task = PiliPlusAPIClient.shared.fetchPlayerV2Info(aid: video.aid, bvid: video.bvid, cid: cid)
        async let shotTask = PiliPlusAPIClient.shared.fetchVideoshot(aid: video.aid, bvid: video.bvid, cid: cid)
        async let sponsorTask = PiliPlusAPIClient.shared.fetchSponsorSegments(
            bvid: video.bvid,
            cid: cid,
            server: sponsorServer,
            categories: sponsorCategories
        )

        do {
            if let local = downloads.localFiles(for: video.bvid, cid: cid) {
                let localURL = try await PiliDashLocalProxy.shared.registerLocalOffline(
                    videoFile: local.videoURL,
                    audioFile: local.audioURL,
                    audioOnly: playerController.audioOnlyMode
                )
                playerController.configurePlaybackURL(
                    url: localURL,
                    quality: qn,
                    qualityLabel: "离线缓存",
                    qualities: [PiliQualityOption(qn: qn, label: "离线缓存")],
                    headers: [:],
                    title: video.title,
                    artist: video.authorName,
                    resumeAt: resumeAt
                )
            } else if settings.snapshot.preferDASH,
                      let dash = try? await PiliPlusAPIClient.shared.fetchDashPlayStream(
                          bvid: video.bvid,
                          aid: video.aid,
                          cid: cid,
                          qn: qn,
                          preferredCodec: settings.preferredCodec,
                          preferredAudioQn: settings.preferredAudioQuality
                      ),
                      let proxyURL = try? await PiliDashLocalProxy.shared.register(
                          bundle: dash,
                          audioOnly: playerController.audioOnlyMode
                      ) {
                playerController.configurePlaybackURL(
                    url: proxyURL,
                    quality: dash.quality,
                    qualityLabel: "\(dash.qualityLabel) DASH",
                    qualities: dash.availableQualities,
                    headers: [:],
                    title: video.title,
                    artist: video.authorName,
                    resumeAt: resumeAt
                )
            } else {
                let stream = try await PiliPlusAPIClient.shared.fetchVideoPlayStream(
                    bvid: video.bvid,
                    aid: video.aid,
                    cid: cid,
                    qn: qn
                )
                playerController.configure(stream: stream, title: video.title, artist: video.authorName, resumeAt: resumeAt)
            }
        } catch {
            playerController.isBuffering = false
            playerController.errorMessage = error.localizedDescription
        }

        let dm = await dmTask
        playerController.setDanmakuItems(dm)
        let v2 = await v2Task
        playerController.chapters = v2.chapters
        playerController.setSubtitles(v2.subtitles)
        playerController.videoshot = await shotTask
        playerController.sponsorSegments = await sponsorTask
        if aiSummary == nil && video.authorMid > 0 {
            aiSummary = await PiliPlusAPIClient.shared.fetchAISummary(bvid: video.bvid, cid: cid, upMid: video.authorMid)
        }
    }

    private func handlePlaybackEnded() {
        if graphVersion > 0 {
            Task { await loadInteractiveBranch() }
            return
        }
        guard continuousPlay else { return }
        if let idx = video.pages.firstIndex(where: { $0.cid == currentCID }), idx + 1 < video.pages.count {
            let nextPage = video.pages[idx + 1]
            currentCID = nextPage.cid
            Task { await reloadStream(cid: nextPage.cid, qn: settings.snapshot.defaultQuality, resumeAt: 0) }
        } else if let season,
                  let idx = season.episodes.firstIndex(where: { $0.bvid == video.bvid }),
                  idx + 1 < season.episodes.count {
            let ep = season.episodes[idx + 1]
            selectedRelatedVideo = PiliVideoItem(
                aid: ep.aid, bvid: ep.bvid, cid: ep.cid, title: ep.title,
                coverURL: ep.coverURL, authorName: video.authorName, authorMid: video.authorMid,
                durationSeconds: ep.duration
            )
        }
    }

    private func loadInteractiveBranch() async {
        guard graphVersion > 0 else { return }
        if let node = try? await PiliPlusAPIClient.shared.fetchInteractiveNode(aid: video.aid, graphVersion: graphVersion) {
            interactiveNode = node
        }
    }

    private func oneTapShare(group: PiliQuickShareGroup) async {
        guard !oneTapSending else { return }
        oneTapSending = true
        let outcome = await PiliShareCoordinator.share(
            .video(video),
            to: group.memberIDs,
            targetLabel: group.name,
            store: store,
            workspace: workspace,
            groupStore: groupStore
        )
        oneTapSending = false
        showToast(outcome.message)
    }

    private func toggleLike() async {
        let next = !(detail?.liked == true)
        do {
            try await PiliPlusAPIClient.shared.likeVideo(aid: video.aid, like: next)
            detail?.liked = next
            showToast(next ? "已点赞" : "已取消点赞")
        } catch { showToast(error.localizedDescription) }
    }

    private func giveCoin() async {
        do {
            try await PiliPlusAPIClient.shared.coinVideo(aid: video.aid, count: 1)
            detail?.coined = true
            showToast("投币成功")
        } catch { showToast(error.localizedDescription) }
    }

    private func doTriple() async {
        do {
            try await PiliPlusAPIClient.shared.tripleVideo(aid: video.aid)
            detail?.liked = true
            detail?.coined = true
            detail?.favored = true
            withAnimation(.spring(duration: 0.4)) { celebrateTriple = true }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) {
                withAnimation { celebrateTriple = false }
            }
            showToast("三连成功！")
        } catch { showToast(error.localizedDescription) }
    }

    private func addWatchLater() async {
        do {
            try await PiliPlusAPIClient.shared.addToWatchLater(aid: video.aid)
            showToast("已添加到稍后再看")
        } catch { showToast(error.localizedDescription) }
    }

    private func toggleFollow() async {
        let next = !(detail?.following == true)
        do {
            try await PiliPlusAPIClient.shared.modifyRelation(mid: video.authorMid, follow: next)
            detail?.following = next
            showToast(next ? "已关注 UP 主" : "已取消关注")
        } catch { showToast(error.localizedDescription) }
    }

    private func loadReplies(reset: Bool) async {
        guard video.aid > 0, !loadingReplies else { return }
        loadingReplies = true
        let targetPage = reset ? 1 : replyPage + 1
        defer { loadingReplies = false }
        do {
            let list = try await PiliPlusAPIClient.shared.fetchRepliesOrdered(
                oid: Int64(video.aid),
                page: targetPage,
                sort: replySort
            )
            if reset {
                replies = list
                replyPage = 1
            } else {
                replies.append(contentsOf: list)
                replyPage = targetPage
            }
        } catch { showToast(error.localizedDescription) }
    }

    private func toggleReplyLike(_ reply: PiliReplyItem) async {
        let next = !reply.liked
        do {
            try await PiliPlusAPIClient.shared.likeReply(oid: reply.oid, rpid: reply.rpid, like: next)
            if let idx = replies.firstIndex(where: { $0.id == reply.id }) {
                replies[idx].liked = next
                replies[idx].likeCount += next ? 1 : -1
            }
        } catch { showToast(error.localizedDescription) }
    }

    private func submitCommentOrDanmaku() async {
        let text = commentInput.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty || pickedCommentImageData != nil else { return }
        do {
            if sendAsDanmaku {
                let ms = Int(playerController.currentSeconds * 1000)
                try await PiliPlusAPIClient.shared.sendDanmaku(cid: currentCID, bvid: video.bvid, msg: text, progressMs: ms)
                playerController.appendSentDanmaku(text: text)
                commentInput = ""
                showToast("弹幕已发送")
            } else {
                var pics: [PiliReplyPicture] = []
                if let imgData = pickedCommentImageData {
                    let uploaded = try await PiliPlusAPIClient.shared.uploadReplyImage(data: imgData)
                    pics.append(uploaded)
                }
                let rpid = try await PiliPlusAPIClient.shared.postReplyWithPictures(
                    oid: Int64(video.aid),
                    message: text.isEmpty ? "[图片]" : text,
                    pictures: pics
                )
                if rpid > 0 {
                    PiliMyReplyRecordStore.shared.record(
                        oid: Int64(video.aid), rpid: rpid, targetTitle: video.title, message: text
                    )
                }
                commentInput = ""
                pickedCommentPhoto = nil
                pickedCommentImageData = nil
                showEmotePicker = false
                showToast("评论已发送")
                await loadReplies(reset: true)
            }
        } catch { showToast(error.localizedDescription) }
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

// MARK: - Video Study Notes Sheet

private struct PiliVideoNotesSheet: View {
    let bvid: String
    let videoTitle: String
    let currentSeconds: () -> Double
    let onJumpTo: (Double) -> Void

    @State private var store = PiliVideoNoteStore.shared
    @State private var text = ""
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("新建时间戳笔记") {
                    TextField("输入笔记内容...", text: $text, axis: .vertical)
                        .lineLimit(2...5)
                    Button("记录当前时间点 (\(PiliFormat.duration(Int(currentSeconds()))))") {
                        store.addNote(bvid: bvid, title: videoTitle, timestamp: currentSeconds(), content: text)
                        text = ""
                    }
                    .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                let list = store.notes(for: bvid)
                Section("本视频笔记（\(list.count)）") {
                    if list.isEmpty {
                        Text("暂无笔记").foregroundStyle(.secondary)
                    } else {
                        ForEach(list) { note in
                            VStack(alignment: .leading, spacing: 4) {
                                Button {
                                    onJumpTo(note.timestampSeconds)
                                    dismiss()
                                } label: {
                                    Text(PiliFormat.duration(Int(note.timestampSeconds)))
                                        .font(.caption.monospacedDigit().weight(.semibold))
                                        .foregroundStyle(.blue)
                                }
                                Text(note.content).font(.subheadline)
                            }
                            .swipeActions {
                                Button("删除", role: .destructive) {
                                    store.deleteNote(id: note.id)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("视频笔记")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("关闭") { dismiss() }
                }
            }
        }
    }
}

// MARK: - Sub Replies & Favorites Pickers

@MainActor
private struct PiliPlusSubReplySheet: View {
    let oid: Int64
    let rootReply: PiliReplyItem
    let onToast: (String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var items: [PiliReplyItem] = []
    @State private var page = 1
    @State private var loading = false
    @State private var replyText = ""
    @State private var dialogItems: [PiliReplyItem] = []
    @State private var showDialogSheet = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                List {
                    Section("原评论") {
                        VStack(alignment: .leading, spacing: 6) {
                            Text(rootReply.uname).font(.caption.weight(.semibold))
                            Text(rootReply.message).font(.subheadline)
                        }
                    }
                    Section("全部回复") {
                        if loading && items.isEmpty {
                            ProgressView()
                        } else {
                            ForEach(items) { sub in
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack {
                                        Text(sub.uname).font(.caption.weight(.semibold))
                                        Spacer()
                                        Text(PiliFormat.relativeDate(sub.ctime))
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                    Text(sub.message).font(.subheadline)
                                }
                                .padding(.vertical, 2)
                                .contextMenu {
                                    Button("查看对话记录") {
                                        Task {
                                            dialogItems = (try? await PiliPlusAPIClient.shared.fetchReplyDialog(oid: oid, root: rootReply.rpid, dialog: sub.rpid)) ?? []
                                            showDialogSheet = true
                                        }
                                    }
                                    Button("复制内容") { UIPasteboard.general.string = sub.message }
                                    Button("举报", role: .destructive) {
                                        Task {
                                            try? await PiliPlusAPIClient.shared.reportReply(oid: oid, rpid: sub.rpid)
                                            onToast("已举报该回复")
                                        }
                                    }
                                }
                            }
                            Button("加载更多") {
                                Task { await loadMore(reset: false) }
                            }
                        }
                    }
                }
                HStack(spacing: 8) {
                    TextField("回复 \(rootReply.uname)", text: $replyText)
                        .textFieldStyle(.roundedBorder)
                    Button("发送") {
                        Task { await send() }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(Color(red: 0.984, green: 0.447, blue: 0.6))
                    .disabled(replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .background(.ultraThinMaterial)
            }
            .navigationTitle("评论详情")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            .task { await loadMore(reset: true) }
            .sheet(isPresented: $showDialogSheet) {
                NavigationStack {
                    List(dialogItems) { d in
                        VStack(alignment: .leading, spacing: 4) {
                            Text(d.uname).font(.caption.weight(.semibold))
                            Text(d.message).font(.subheadline)
                        }
                    }
                    .navigationTitle("对话详情")
                    .toolbar {
                        ToolbarItem(placement: .topBarTrailing) { Button("关闭") { showDialogSheet = false } }
                    }
                }
            }
        }
    }

    private func loadMore(reset: Bool) async {
        loading = true
        let target = reset ? 1 : page + 1
        defer { loading = false }
        if let list = try? await PiliPlusAPIClient.shared.fetchSubReplies(oid: oid, root: rootReply.rpid, page: target) {
            if reset {
                items = list
                page = 1
            } else {
                items.append(contentsOf: list)
                page = target
            }
        }
    }

    private func send() async {
        let text = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        do {
            try await PiliPlusAPIClient.shared.postReply(
                oid: oid,
                message: text,
                root: rootReply.rpid,
                parent: rootReply.rpid
            )
            replyText = ""
            onToast("回复成功")
            await loadMore(reset: true)
        } catch { onToast(error.localizedDescription) }
    }
}

@MainActor
private struct PiliPlusFavoritePickerSheet: View {
    let aid: Int
    let onSaved: (Bool) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var folders: [PiliFavFolder] = []
    @State private var originalSelected = Set<Int64>()
    @State private var selected = Set<Int64>()
    @State private var loading = true
    @State private var error: String?

    var body: some View {
        NavigationStack {
            List {
                if loading {
                    ProgressView("正在读取收藏夹…")
                } else if let error {
                    Text(error).foregroundStyle(.red)
                } else {
                    ForEach(folders) { folder in
                        let checked = selected.contains(folder.id)
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(folder.title).font(.subheadline.weight(.medium))
                                Text("\(folder.mediaCount) 个内容").font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                                .foregroundStyle(checked ? Color(red: 0.984, green: 0.447, blue: 0.6) : Color.secondary)
                        }
                        .contentShape(Rectangle())
                        .onTapGesture {
                            if checked { selected.remove(folder.id) }
                            else { selected.insert(folder.id) }
                        }
                    }
                }
            }
            .navigationTitle("选择收藏夹")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("确定") { Task { await save() } }
                        .disabled(loading || error != nil)
                }
            }
            .task {
                do {
                    let acc = try await PiliPlusAPIClient.shared.fetchAccountInfo()
                    let list = try await PiliPlusAPIClient.shared.fetchFavFolders(mid: acc.mid, ridAid: aid)
                    folders = list
                    let orig = Set(list.filter(\.hasVideo).map(\.id))
                    originalSelected = orig
                    selected = orig
                } catch { self.error = error.localizedDescription }
                loading = false
            }
        }
    }

    private func save() async {
        let add = Array(selected.subtracting(originalSelected))
        let del = Array(originalSelected.subtracting(selected))
        if add.isEmpty && del.isEmpty { dismiss(); return }
        do {
            try await PiliPlusAPIClient.shared.dealFavorite(aid: aid, addFolderIDs: add, removeFolderIDs: del)
            onSaved(!selected.isEmpty)
            dismiss()
        } catch { self.error = error.localizedDescription }
    }
}

// MARK: - Live Player View (WebSocket Danmaku + SuperChat + Emotes + Rank + Shield)

@MainActor
struct PiliPlusLivePlayerView: View {
    let room: PiliLiveRoomItem
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var playerController = PiliPlusPlayerController()
    @State private var socket = PiliLiveDanmakuSocket()
    @State private var superChats: [PiliLiveSuperChat] = []
    @State private var emotes: [PiliLiveEmoticon] = []
    @State private var contributionRank: [PiliLiveContributionUser] = []
    @State private var shieldKeywords: [String] = []
    @State private var newShieldKeyword = ""

    @State private var liveTab = 0 // 0: 互动弹幕, 1: SC醒目留言, 2: 高能榜
    @State private var dmText = ""
    @State private var showEmotes = false
    @State private var showShieldSheet = false
    @State private var sharePayload: PiliSharePayload?
    @State private var toastText: String?

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)

    var body: some View {
        VStack(spacing: 0) {
            PiliPlusPlayerView(
                controller: playerController,
                onSelectQuality: { qn in
                    Task {
                        if let stream = try? await PiliPlusAPIClient.shared.fetchLivePlayURL(roomId: room.roomid, qn: qn) {
                            playerController.configure(stream: stream, title: room.title, artist: room.uname)
                        }
                    }
                },
                onQuickShare: { sharePayload = .live(room) }
            )

            liveHeaderBar

            Picker("直播页签", selection: $liveTab) {
                Text("实时弹幕").tag(0)
                Text("SC (\(superChats.count))").tag(1)
                Text("高能榜").tag(2)
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 12)
            .padding(.vertical, 8)

            Group {
                if liveTab == 0 {
                    liveDanmakuListView
                } else if liveTab == 1 {
                    superChatListView
                } else {
                    contributionRankListView
                }
            }
        }
        .navigationTitle("直播间 \(room.roomid)")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack(spacing: 10) {
                    Button {
                        showShieldSheet = true
                    } label: {
                        Image(systemName: "shield.lefthalf.filled")
                    }
                    Button {
                        Task {
                            await PiliPlusAPIClient.shared.reportLiveLike(roomID: room.roomid, anchorID: room.uid)
                            toastText = "已为「\(room.uname)」点赞"
                        }
                    } label: {
                        Image(systemName: "hand.thumbsup.fill")
                            .foregroundStyle(biliPink)
                    }
                    Button {
                        sharePayload = .live(room)
                    } label: {
                        Image(systemName: "paperplane.fill")
                            .foregroundStyle(Color.green)
                    }
                }
            }
        }
        .sheet(isPresented: $showShieldSheet) {
            liveShieldSheet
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
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 56)
            }
        }
        .task {
            await startLiveSession()
        }
        .onDisappear {
            socket.disconnect()
            playerController.teardown()
        }
    }

    private var liveHeaderBar: some View {
        HStack(spacing: 10) {
            PiliRemoteImage(url: room.face, placeholderSymbol: "person.fill", cornerRadius: 18)
                .frame(width: 36, height: 36)
            VStack(alignment: .leading, spacing: 2) {
                Text(room.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                let pop = socket.onlinePopularity > 0 ? socket.onlinePopularity : room.online
                Text("\(room.uname) · \(room.areaName) · \(PiliFormat.count(pop)) 人气")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Circle()
                .fill(socket.isConnected ? Color.green : Color.orange)
                .frame(width: 8, height: 8)
            Text(socket.isConnected ? "弹幕已连" : "重连中")
                .font(.caption2)
                .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .background(Color(uiColor: .secondarySystemGroupedBackground))
    }

    private var liveDanmakuListView: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                List {
                    let filtered = socket.events.filter { evt in
                        !shieldKeywords.contains { kw in !kw.isEmpty && evt.text.localizedCaseInsensitiveContains(kw) }
                    }
                    ForEach(filtered) { evt in
                        HStack(alignment: .top, spacing: 6) {
                            if !evt.medalName.isEmpty {
                                Text("\(evt.medalName) \(evt.medalLevel)")
                                    .font(.caption2.weight(.semibold))
                                    .foregroundStyle(Color.white)
                                    .padding(.horizontal, 5)
                                    .padding(.vertical, 1)
                                    .background(evt.kind == .superChat ? Color.orange : biliPink, in: RoundedRectangle(cornerRadius: 4))
                            }
                            Text(evt.senderName + "：")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.secondary)
                            + Text(evt.text)
                                .font(.caption)
                                .foregroundStyle(.primary)
                        }
                        .id(evt.id)
                        .contextMenu {
                            if evt.uid > 0 {
                                Button("屏蔽该用户", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.shieldLiveUser(roomID: room.roomid, uid: evt.uid)
                                        toastText = "已屏蔽用户 \(evt.senderName)"
                                    }
                                }
                            }
                        }
                    }
                }
                .listStyle(.plain)
                .onChange(of: socket.events.count) { _, _ in
                    if let last = socket.events.last {
                        proxy.scrollTo(last.id, anchor: .bottom)
                    }
                }
            }

            if showEmotes && !emotes.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 10) {
                        ForEach(emotes.prefix(30)) { em in
                            Button {
                                Task {
                                    try? await PiliPlusAPIClient.shared.sendLiveDanmaku(
                                        roomID: room.roomid,
                                        message: em.emoji,
                                        emoticonUnique: em.emoticonUnique
                                    )
                                    toastText = "已发送表情 \(em.emoji)"
                                }
                            } label: {
                                PiliRemoteImage(url: em.url, cornerRadius: 4)
                                    .frame(width: 30, height: 30)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                }
                .background(Color(uiColor: .secondarySystemBackground))
            }

            HStack(spacing: 8) {
                Button {
                    withAnimation { showEmotes.toggle() }
                } label: {
                    Image(systemName: "face.smiling")
                        .foregroundStyle(showEmotes ? biliPink : Color.secondary)
                }
                TextField("发送直播弹幕...", text: $dmText)
                    .textFieldStyle(.roundedBorder)
                Button("发送") {
                    let msg = dmText.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !msg.isEmpty else { return }
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.sendLiveDanmaku(roomID: room.roomid, message: msg)
                            dmText = ""
                        } catch {
                            toastText = error.localizedDescription
                        }
                    }
                }
                .buttonStyle(.borderedProminent)
                .tint(biliPink)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.ultraThinMaterial)
        }
    }

    private var superChatListView: some View {
        List {
            if superChats.isEmpty {
                Text("当前直播间暂无醒目留言").foregroundStyle(.secondary)
            } else {
                ForEach(superChats) { sc in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            PiliRemoteImage(url: sc.face, cornerRadius: 14).frame(width: 28, height: 28)
                            Text(sc.uname).font(.subheadline.weight(.semibold))
                            Spacer()
                            Text("￥\(sc.price)")
                                .font(.caption.weight(.bold))
                                .foregroundStyle(Color.white)
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Color.orange, in: Capsule())
                        }
                        Text(sc.message).font(.subheadline)
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .listStyle(.plain)
    }

    private var contributionRankListView: some View {
        List(contributionRank) { user in
            HStack(spacing: 10) {
                Text("\(user.rank)")
                    .font(.headline.monospacedDigit())
                    .foregroundStyle(user.rank <= 3 ? biliPink : Color.secondary)
                    .frame(width: 26)
                PiliRemoteImage(url: user.face, cornerRadius: 18).frame(width: 36, height: 36)
                Text(user.name).font(.subheadline)
                Spacer()
                Text("贡献 \(user.score)").font(.caption).foregroundStyle(.secondary)
            }
        }
        .listStyle(.plain)
    }

    private var liveShieldSheet: some View {
        NavigationStack {
            List {
                Section("添加屏蔽词") {
                    HStack {
                        TextField("关键词", text: $newShieldKeyword)
                        Button("添加") {
                            let kw = newShieldKeyword.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !kw.isEmpty else { return }
                            shieldKeywords.append(kw)
                            newShieldKeyword = ""
                            Task { try? await PiliPlusAPIClient.shared.addLiveShieldKeyword(roomID: room.roomid, keyword: kw) }
                        }
                    }
                }
                Section("已屏蔽词（\(shieldKeywords.count)）") {
                    ForEach(shieldKeywords, id: \.self) { kw in
                        Text(kw)
                            .swipeActions {
                                Button("移除", role: .destructive) {
                                    shieldKeywords.removeAll { $0 == kw }
                                    Task { try? await PiliPlusAPIClient.shared.delLiveShieldKeyword(roomID: room.roomid, keyword: kw) }
                                }
                            }
                    }
                }
            }
            .navigationTitle("直播弹幕屏蔽")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { showShieldSheet = false }
                }
            }
        }
    }

    private func startLiveSession() async {
        do {
            let stream = try await PiliPlusAPIClient.shared.fetchLivePlayURL(roomId: room.roomid)
            playerController.configure(stream: stream, title: room.title, artist: room.uname)
        } catch {
            playerController.isBuffering = false
            playerController.errorMessage = error.localizedDescription
        }

        async let history = PiliPlusAPIClient.shared.fetchLiveDanmakuHistory(roomID: room.roomid)
        async let scs = PiliPlusAPIClient.shared.fetchLiveSuperChats(roomID: room.roomid)
        async let emo = PiliPlusAPIClient.shared.fetchLiveEmoticons(roomID: room.roomid)
        async let rank = PiliPlusAPIClient.shared.fetchLiveContributionRank(roomID: room.roomid, ruid: room.uid)

        for evt in await history { socket.appendLocal(evt) }
        superChats = await scs
        emotes = await emo
        contributionRank = await rank

        if let dmInfo = try? await PiliPlusAPIClient.shared.fetchLiveDanmuToken(roomID: room.roomid) {
            let uid = Int(await PiliPlusAPIClient.shared.currentCredentials().dedeUserID) ?? 0
            socket.connect(roomID: room.roomid, uid: uid, token: dmInfo.token, host: dmInfo.host, wssPort: dmInfo.wssPort)
        }
    }
}
