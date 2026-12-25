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
    @State private var activeTab = PiliPlusSettingsStore.shared.snapshot.defaultShowComment ? 1 : 0
    @State private var expandDesc = PiliPlusSettingsStore.shared.snapshot.alwaysExpandIntroPanel

    // Extended Metadata
    @State private var aiSummary: PiliAISummary?
    @State private var expandAI = false
    @State private var season: PiliUGCSeason?
    @State private var staff: [PiliVideoStaff] = []
    @State private var graphVersion: Int = 0
    @State private var interactiveNode: PiliInteractiveNode?
    @State private var celebrateTriple = false
    @State private var continuousPlay = PiliPlusSettingsStore.shared.snapshot.enablePlayAll

    // Comments & Emotes
    @State private var replies: [PiliReplyItem] = []
    @State private var replySort = PiliPlusSettingsStore.shared.snapshot.replySortTypeRaw == "time" ? 1 : 2
    @State private var replyPage = 1
    @State private var loadingReplies = false
    @State private var commentInput = ""
    @State private var sendAsDanmaku = false
    @State private var showEmotePicker = false
    @State private var emotePackages: [PiliEmotePackage] = []
    @State private var tooltipEmoteName: String?
    @State private var pickedCommentPhoto: PhotosPickerItem?
    @State private var pickedCommentImageData: Data?
    @State private var selectedParentReply: PiliReplyItem?
    @State private var saveCardReply: PiliReplyItem?
    @State private var replySearchQuery = ""
    @State private var searchingReplies = false
    @State private var translatedReplies: [Int64: String] = [:]
    @State private var expandedReplyIDs: Set<Int64> = []
    @State private var dialogTargetReply: PiliReplyItem?
    @State private var lightboxURLs: [String] = []
    @State private var lightboxIndex = 0
    @State private var showLightbox = false
    @State private var isViewActive = false
    @State private var streamLoadToken = UUID()

    private struct CachedPlayStream {
        let stream: PiliPlayStream
        let cachedAt: Date
    }
    private static let playStreamCacheTTL: TimeInterval = 20 * 60
    private static let playStreamCacheMaxCount = 32
    private static var playStreamMemoryCache: [String: CachedPlayStream] = [:]

    private static func cachedPlayStream(for key: String) -> PiliPlayStream? {
        guard let entry = playStreamMemoryCache[key] else { return nil }
        if Date().timeIntervalSince(entry.cachedAt) > playStreamCacheTTL {
            playStreamMemoryCache.removeValue(forKey: key)
            return nil
        }
        return entry.stream
    }

    private static func storeCachedPlayStream(_ stream: PiliPlayStream, for key: String) {
        let now = Date()
        playStreamMemoryCache = playStreamMemoryCache.filter { now.timeIntervalSince($0.value.cachedAt) <= playStreamCacheTTL }
        if playStreamMemoryCache.count >= playStreamCacheMaxCount,
           let oldestKey = playStreamMemoryCache.min(by: { $0.value.cachedAt < $1.value.cachedAt })?.key {
            playStreamMemoryCache.removeValue(forKey: oldestKey)
        }
        playStreamMemoryCache[key] = CachedPlayStream(stream: stream, cachedAt: now)
    }

    // Sheets & Nav
    @State private var sharePayload: PiliSharePayload?
    @State private var showGroupManager = false
    @State private var showFavSheet = false
    @State private var showNotesSheet = false
    @State private var showBatchDownload = false
    @State private var showPayCoinsSheet = false
    @State private var showQueueSheet = false
    @State private var showReplyRefSheet = false
    @State private var webPreviewURL: URL?
    @State private var selectedAuthorMid: Int?
    @State private var selectedRelatedVideo: PiliVideoItem?
    @State private var toastText: String?
    @State private var oneTapSending = false

    private var biliPink: Color { settings.accentColor }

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
                    },
                    onToggleAudioOnly: { _ in
                        Task { await reloadStream(cid: currentCID, qn: playerController.currentQuality, resumeAt: playerController.currentSeconds) }
                    },
                    isLiked: detail?.liked == true,
                    isCoined: detail?.coined == true,
                    isFavored: detail?.favored == true,
                    onLike: { Task { await toggleLike() } },
                    onCoin: { showPayCoinsSheet = true },
                    onFavorite: { showFavSheet = true },
                    onNextEpisode: { handlePlaybackEnded() },
                    onSendDanmaku: { text in
                        Task {
                            let ms = Int(playerController.currentSeconds * 1000)
                            do {
                                try await PiliPlusAPIClient.shared.sendDanmaku(cid: currentCID, bvid: video.bvid, msg: text, progressMs: ms)
                                playerController.appendSentDanmaku(text: text)
                                showToast("弹幕已发送")
                            } catch { showToast(error.localizedDescription) }
                        }
                    }
                )
                if let node = interactiveNode, !node.choices.isEmpty {
                    interactiveOverlay(node)
                }
            }

            .frame(maxHeight: (settings.snapshot.enableShrinkVideoSize && activeTab == 1 && (!commentInput.isEmpty || showEmotePicker)) ? 165 : nil)

            subTabBar

            TabView(selection: $activeTab) {
                introScrollView.tag(0)
                if settings.snapshot.showVideoReplies {
                    commentsView.tag(1)
                }
                if settings.snapshot.showRelatedVideo {
                    relatedScrollView.tag(2)
                }
            }
            .tabViewStyle(.page(indexDisplayMode: .never))
        }
        .preferredColorScheme(settings.snapshot.darkVideoPage ? .dark : nil)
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
                        if PiliMediaListQueue.shared.hasQueue {
                            Button("播放队列 (\(PiliMediaListQueue.shared.items.count))") {
                                showQueueSheet = true
                            }
                        }
                        if video.pages.count > 1 {
                            Button("批量缓存选集分P") {
                                showBatchDownload = true
                            }
                        }
                        Button("点踩此视频", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.dislikeVideo(aid: video.aid, dislike: true)
                                showToast("已点踩该视频")
                            }
                        }
                        Button("在\(settings.snapshot.openLinksInExternalBrowser ? "浏览器" : "应用内")打开原网页") {
                            if let url = URL(string: video.webURL) {
                                if settings.snapshot.openLinksInExternalBrowser {
                                    UIApplication.shared.open(url)
                                } else {
                                    webPreviewURL = url
                                }
                            }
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
                aid: video.aid,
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
        .sheet(isPresented: $showBatchDownload) {
            PiliBatchDownloadSheet(
                video: video,
                pages: video.pages,
                quality: settings.activeQuality(isCellular: PiliNetworkMonitor.shared.isCellular)
            )
        }
        .sheet(isPresented: $showPayCoinsSheet) {
            PiliPayCoinsSheet(aid: video.aid, videoTitle: video.title) { _, likedToo in
                detail?.coined = true
                if likedToo { detail?.liked = true }
                showToast("投币成功！")
            }
        }
        .sheet(isPresented: $showQueueSheet) {
            PiliMediaListQueueSheet(currentBVID: video.bvid) { picked in
                selectedRelatedVideo = picked
            }
        }
        .sheet(isPresented: $showReplyRefSheet) {
            PiliReplySearchReferenceSheet(oid: Int64(video.aid), replyType: 1) { ref in
                commentInput.append(" \(ref.url) ")
            }
        }
        .sheet(item: $dialogTargetReply) { reply in
            PiliReplyDialogSheet(
                oid: reply.oid,
                replyType: 1,
                rootRPID: reply.rpid,
                targetRPID: reply.rpid
            )
        }
        .sheet(item: Binding(
            get: { webPreviewURL.map { PiliIdentifiedURL(url: $0) } },
            set: { if $0 == nil { webPreviewURL = nil } }
        )) { item in
            NavigationStack {
                PiliBuiltInWebView(url: item.url)
                    .navigationTitle(video.title)
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("关闭") { webPreviewURL = nil } }
                    }
            }
        }
        .fullScreenCover(isPresented: $showLightbox) {
            PiliCommentImageLightbox(urls: lightboxURLs, currentIndex: lightboxIndex)
        }
        .navigationDestination(item: $selectedAuthorMid) { mid in
            PiliPlusFullUserSpaceView(mid: mid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedRelatedVideo) { nextVideo in
            PiliPlusVideoDetailView(video: nextVideo, store: store, workspace: workspace, onSearchTag: onSearchTag)
        }
        .onAppear {
            isViewActive = true
        }
        .task(id: initialVideo.id) {
            isViewActive = true
            streamLoadToken = UUID()
            groupStore.switchAccount(workspace?.account)
            playerController.onPlaybackEnded = { handlePlaybackEnded() }
            if commentInput.isEmpty, initialVideo.aid > 0 {
                commentInput = PiliReplyDraftStore.shared.load(key: "video_\(initialVideo.aid)")
            }
            await loadAll()
            guard !Task.isCancelled, isViewActive else { return }
            if settings.snapshot.defaultShowComment, settings.snapshot.showVideoReplies, replies.isEmpty {
                await loadReplies(reset: true)
            }
        }
        .onChange(of: commentInput) { _, val in
            if video.aid > 0 {
                PiliReplyDraftStore.shared.save(key: "video_\(video.aid)", text: val)
            }
        }
        .onDisappear {
            isViewActive = false
            streamLoadToken = UUID()
            if settings.snapshot.directExitOnBack {
                selectedParentReply = nil
                showNotesSheet = false
                showFavSheet = false
            }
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
            if settings.snapshot.showVideoReplies {
                tabButton("评论", index: 1)
            }
            if settings.snapshot.showRelatedVideo {
                tabButton("相关推荐", index: 2)
            }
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
                if settings.snapshot.showVideoWarningBanner, let argue = detail?.argueMsg, !argue.isEmpty {
                    HStack(spacing: 8) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                        Text(argue)
                            .font(.caption)
                            .foregroundStyle(.orange)
                    }
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
                }
                if settings.snapshot.enableAISummary, let aiSummary { aiSummaryCard(aiSummary) }
                quickWeChatGroupBanner
                actionToolbar
                if settings.snapshot.showContinuePartPrompt, video.pages.count > 1,
                   let idx = video.pages.firstIndex(where: { $0.cid == currentCID }), idx + 1 < video.pages.count {
                    Button {
                        let nextPage = video.pages[idx + 1]
                        currentCID = nextPage.cid
                        Task { await reloadStream(cid: nextPage.cid, qn: settings.activeQuality(isCellular: PiliNetworkMonitor.shared.isCellular), resumeAt: 0) }
                    } label: {
                        Label("分P提示：当前 P\(idx + 1)，点击连播 P\(idx + 2) · \(video.pages[idx + 1].part)", systemImage: "play.square.stack")
                            .font(.caption)
                            .foregroundStyle(biliPink)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(biliPink.opacity(0.1), in: RoundedRectangle(cornerRadius: 8))
                    }
                    .buttonStyle(.plain)
                }
                if video.pages.count > 1 { pagesSection }
                if let season { ugcSeasonSection(season) }
                if settings.snapshot.showViewPoints, !playerController.chapters.isEmpty { chaptersSection }
                if let tags = detail?.tags, !tags.isEmpty { tagsSection(tags) }
                if settings.snapshot.showRelatedVideo, let related = detail?.related.filter({ !settings.shouldFilterVideo($0, isRelated: true) }), !related.isEmpty {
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
                    if video.pages.count > 1 {
                        Button("批量缓存") { showBatchDownload = true }
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(biliPink)
                    }
                    Button("默认收藏") {
                        Task {
                            let targetID = settings.snapshot.defaultQuickFavFolderID
                            do {
                                if targetID > 0 {
                                    try await PiliPlusAPIClient.shared.dealFavorite(aid: video.aid, addFolderIDs: [targetID], removeFolderIDs: [])
                                    detail?.favored = true
                                    showToast("已一键收藏到默认收藏夹")
                                } else {
                                    showFavSheet = true
                                }
                            } catch {
                                showToast(error.localizedDescription)
                            }
                        }
                    }
                    .font(.caption)
                    .foregroundStyle(.secondary)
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
                ) { showPayCoinsSheet = true }

                if PiliMediaListQueue.shared.hasQueue {
                    actionButton(icon: "list.bullet", label: "队列(\(PiliMediaListQueue.shared.items.count))", active: true) {
                        showQueueSheet = true
                    }
                }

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
                ForEach((detail?.related ?? []).filter { !settings.shouldFilterVideo($0, isRelated: true) }) { rel in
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
                    HStack(spacing: 8) {
                        TextField("搜索评论关键词...", text: $replySearchQuery)
                            .textFieldStyle(.roundedBorder)
                            .onSubmit {
                                Task { await searchCommentKeywords() }
                            }
                        if !replySearchQuery.isEmpty {
                            Button("搜索") {
                                Task { await searchCommentKeywords() }
                            }
                            .font(.caption.weight(.semibold))
                            Button("清除") {
                                replySearchQuery = ""
                                Task { await loadReplies(reset: true) }
                            }
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        }
                    }
                    Menu("评论区管理") {
                        Button("恢复正常评论") {
                            Task {
                                try? await PiliPlusAPIClient.shared.modifyReplySubject(oid: Int64(video.aid), state: 0)
                                showToast("已更新评论区状态")
                            }
                        }
                        Button("关闭评论区", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.modifyReplySubject(oid: Int64(video.aid), state: 1)
                                showToast("已请求关闭评论区")
                            }
                        }
                    }
                    .font(.caption)
                }

                if (loadingReplies || searchingReplies) && replies.isEmpty {
                    ProgressView("正在加载评论…")
                } else if replies.isEmpty {
                    Text("暂无评论").foregroundStyle(.secondary)
                } else {
                    let visibleReplies = replies.filter { !settings.shouldFilterReply($0, videoDesc: video.desc) }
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
                    Button {
                        showReplyRefSheet = true
                    } label: {
                        Image(systemName: "link.badge.plus")
                            .foregroundStyle(.secondary)
                    }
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
        VStack(spacing: 4) {
            if settings.snapshot.enableEmoteTooltip, let tip = tooltipEmoteName {
                Text(tip)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(.secondary)
                    .padding(.top, 4)
            }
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
                            .simultaneousGesture(
                                LongPressGesture(minimumDuration: 0.35).onEnded { _ in
                                    if settings.snapshot.enableEmoteTooltip {
                                        tooltipEmoteName = em.text
                                    }
                                }
                            )
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
            }
        }
        .background(Color(uiColor: .secondarySystemBackground))
    }

    private func replyCell(_ reply: PiliReplyItem) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 8) {
                PiliRemoteImage(url: reply.avatar, placeholderSymbol: "person.fill", cornerRadius: 15)
                    .frame(width: 30, height: 30)
                VStack(alignment: .leading, spacing: 1) {
                    HStack(spacing: 4) {
                        Text(reply.uname).font(.caption.weight(.semibold))
                        if settings.snapshot.showDecorate, reply.memberLevel > 0 {
                            Text("Lv\(reply.memberLevel)")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(.white)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(Color.orange, in: RoundedRectangle(cornerRadius: 3))
                        }
                        if settings.snapshot.showMedal, !reply.medalName.isEmpty {
                            Text("\(reply.medalName) \(reply.medalLevel)")
                                .font(.system(size: 9, weight: .medium))
                                .foregroundStyle(biliPink)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(biliPink.opacity(0.12), in: RoundedRectangle(cornerRadius: 3))
                        }
                        if reply.upLiked {
                            Text("UP觉得很赞")
                                .font(.system(size: 9, weight: .medium))
                                .foregroundStyle(.secondary)
                                .padding(.horizontal, 4)
                                .padding(.vertical, 1)
                                .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 3))
                        }
                    }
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
                            let grpcCheck = await PiliPlusAPIClient.shared.checkReplyVisibility(oid: reply.oid, rpid: reply.rpid)
                            showToast(grpcCheck.isEmpty ? res : grpcCheck)
                        }
                    }
                    Button("翻译此评论") {
                        Task {
                            if let trans = try? await PiliPlusAPIClient.shared.translateReply(oid: reply.oid, rpid: reply.rpid) {
                                translatedReplies[reply.rpid] = trans
                            } else {
                                showToast("翻译接口暂无返回")
                            }
                        }
                    }
                    Button("查看对话树") {
                        dialogTargetReply = reply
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
            let foldLimit = max(1, settings.snapshot.replyFoldLines)
            let isExpanded = expandedReplyIDs.contains(reply.rpid)
            PiliRichTextView(
                text: reply.message,
                emoteMap: reply.emoteMap,
                lineLimit: isExpanded ? nil : foldLimit,
                onSeekSeconds: { sec in
                    playerController.seek(to: sec)
                    showToast("已跳转到 \(PiliFormat.duration(Int(sec)))")
                },
                onOpenBVID: { bvid in
                    selectedRelatedVideo = PiliVideoItem(aid: 0, bvid: bvid, title: bvid, coverURL: "", authorName: "")
                },
                onOpenURL: { url in
                    if settings.snapshot.openLinksInExternalBrowser {
                        UIApplication.shared.open(url)
                    } else {
                        webPreviewURL = url
                    }
                }
            )
            .font(.subheadline)
            if reply.message.count > foldLimit * 18 {
                Button(isExpanded ? "收起" : "展开全文") {
                    if isExpanded { expandedReplyIDs.remove(reply.rpid) }
                    else { expandedReplyIDs.insert(reply.rpid) }
                }
                .font(.caption2)
                .foregroundStyle(.blue)
                .buttonStyle(.plain)
            }
            if let translated = translatedReplies[reply.rpid], !translated.isEmpty {
                Text("译文：\(translated)")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(6)
                    .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 6))
            }
            if !reply.pictures.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(Array(reply.pictures.enumerated()), id: \.element.id) { idx, pic in
                            Button {
                                lightboxURLs = reply.pictures.map(\.imgSrc)
                                lightboxIndex = idx
                                showLightbox = true
                            } label: {
                                PiliRemoteImage(url: pic.imgSrc, cornerRadius: 6)
                                    .frame(width: 78, height: 78)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
            if reply.subReplyCount > 0 || !reply.subReplies.isEmpty {
                let foldCap = max(1, settings.snapshot.replyFoldDepth)
                if !reply.subReplies.isEmpty {
                    VStack(alignment: .leading, spacing: 3) {
                        ForEach(reply.subReplies.prefix(foldCap)) { sub in
                            Text("\(sub.uname): \(sub.message)")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(2)
                        }
                    }
                    .padding(6)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 6))
                }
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
            guard !Task.isCancelled, isViewActive else { return }
            detail = fetched
            video = fetched.video
            let defaultCID: Int
            if settings.snapshot.reversePlayStartFirst, let lastPage = fetched.video.pages.last {
                defaultCID = lastPage.cid
            } else {
                defaultCID = fetched.video.cid > 0 ? fetched.video.cid : (fetched.video.pages.first?.cid ?? currentCID)
            }
            currentCID = defaultCID

            async let extraTask = PiliPlusAPIClient.shared.fetchVideoSeasonAndStaff(bvid: fetched.video.bvid)
            let activeQn = settings.activeQuality(isCellular: PiliNetworkMonitor.shared.isCellular)
            await reloadStream(cid: defaultCID, qn: activeQn, resumeAt: 0)
            let extra = await extraTask
            guard !Task.isCancelled, isViewActive else { return }
            season = extra.season
            staff = extra.staff
            graphVersion = extra.graphVersion
        } catch {
            guard !Task.isCancelled, !(error is CancellationError), isViewActive else { return }
            if currentCID > 0 {
                let activeQn = settings.activeQuality(isCellular: PiliNetworkMonitor.shared.isCellular)
                await reloadStream(cid: currentCID, qn: activeQn, resumeAt: 0)
            } else {
                playerController.isBuffering = false
                playerController.errorMessage = error.localizedDescription
            }
        }
    }

    private func reloadStream(cid: Int, qn: Int, resumeAt: Double) async {
        guard !Task.isCancelled, isViewActive else { return }
        guard cid > 0 else {
            playerController.isBuffering = false
            playerController.errorMessage = "缺少视频分P CID"
            return
        }
        let token = UUID()
        streamLoadToken = token
        playerController.currentCID = cid
        playerController.currentBVID = video.bvid
        playerController.mediaTitle = video.title
        playerController.mediaArtist = video.authorName

        let cellular = PiliNetworkMonitor.shared.isCellular
        let activeCodec = settings.activeCodec(isCellular: cellular)
        let activeAudioQn = settings.activeAudioQuality(isCellular: cellular)
        let sponsorCategories = PiliSponsorCategory.allCases.filter { settings.action(for: $0) != .ignore }
        let sponsorServer = settings.snapshot.sponsorBlockServer
        async let dmSegTask = PiliPlusAPIClient.shared.fetchDanmakuSegments(
            aid: video.aid,
            cid: cid,
            durationSeconds: max(video.durationSeconds, Int(playerController.durationSeconds))
        )
        async let dmXMLTask = PiliPlusAPIClient.shared.fetchDanmaku(cid: cid)
        async let onlineTask = PiliPlusAPIClient.shared.fetchOnlineTotal(aid: video.aid, bvid: video.bvid, cid: cid)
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
                guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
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
            } else if settings.snapshot.cachePlayInfo,
                      let cached = Self.cachedPlayStream(for: "\(video.bvid)_\(cid)_\(qn)") {
                guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
                playerController.configure(stream: cached, title: video.title, artist: video.authorName, resumeAt: resumeAt)
            } else if settings.snapshot.preferDASH,
                      let dash = try? await PiliPlusAPIClient.shared.fetchDashPlayStream(
                          bvid: video.bvid,
                          aid: video.aid,
                          cid: cid,
                          qn: qn,
                          preferredCodec: activeCodec,
                          preferredAudioQn: activeAudioQn
                      ),
                      let proxyURL = try? await PiliDashLocalProxy.shared.register(
                          bundle: dash,
                          audioOnly: playerController.audioOnlyMode,
                          preferredCDN: settings.snapshot.preferredCDN,
                          audioIgnoreCDN: settings.snapshot.audioIgnoreCDN
                      ) {
                guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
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
                guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
                if settings.snapshot.cachePlayInfo {
                    Self.storeCachedPlayStream(stream, for: "\(video.bvid)_\(cid)_\(qn)")
                }
                playerController.configure(stream: stream, title: video.title, artist: video.authorName, resumeAt: resumeAt)
            }
        } catch {
            guard !Task.isCancelled, !(error is CancellationError), isViewActive, streamLoadToken == token else { return }
            playerController.isBuffering = false
            playerController.errorMessage = error.localizedDescription
        }

        let segDm = await dmSegTask
        guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
        if !segDm.isEmpty {
            playerController.setDanmakuItems(segDm)
        } else {
            let xmlDm = await dmXMLTask
            guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
            if !xmlDm.isEmpty {
                playerController.setDanmakuItems(xmlDm)
            } else if let offlineDm = downloads.loadLocalDanmaku(for: video.bvid, cid: cid) {
                playerController.setDanmakuItems(offlineDm)
            }
        }
        let onlineCount = await onlineTask
        let v2 = await v2Task
        let shot = await shotTask
        let sponsor = await sponsorTask
        guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
        playerController.onlineCountText = onlineCount
        playerController.chapters = v2.chapters
        playerController.setSubtitles(v2.subtitles)
        playerController.videoshot = shot
        playerController.sponsorSegments = sponsor
        if settings.snapshot.enableAISummary, aiSummary == nil, video.authorMid > 0 {
            let fetchedSummary = await PiliPlusAPIClient.shared.fetchAISummary(bvid: video.bvid, cid: cid, upMid: video.authorMid)
            guard !Task.isCancelled, isViewActive, streamLoadToken == token else { return }
            aiSummary = fetchedSummary
        }
    }

    private func handlePlaybackEnded() {
        if graphVersion > 0 {
            Task { await loadInteractiveBranch() }
            return
        }
        let mode = playerController.playRepeatMode
        if mode == .pauseAtEnd || !continuousPlay { return }
        let activeQn = settings.activeQuality(isCellular: PiliNetworkMonitor.shared.isCellular)
        if let idx = video.pages.firstIndex(where: { $0.cid == currentCID }) {
            let nextIdx: Int?
            switch mode {
            case .reverseSequential:
                nextIdx = idx - 1 >= 0 ? idx - 1 : nil
            case .listLoop:
                nextIdx = (idx + 1) % max(1, video.pages.count)
            case .sequential:
                nextIdx = idx + 1 < video.pages.count ? idx + 1 : nil
            case .pauseAtEnd, .singleLoop:
                nextIdx = nil
            }
            if let nextIdx, nextIdx < video.pages.count {
                let nextPage = video.pages[nextIdx]
                currentCID = nextPage.cid
                Task { await reloadStream(cid: nextPage.cid, qn: activeQn, resumeAt: 0) }
                return
            }
        }
        if let season, let idx = season.episodes.firstIndex(where: { $0.bvid == video.bvid }) {
            let epIdx: Int?
            switch mode {
            case .reverseSequential:
                epIdx = idx - 1 >= 0 ? idx - 1 : nil
            case .listLoop:
                epIdx = (idx + 1) % max(1, season.episodes.count)
            case .sequential:
                epIdx = idx + 1 < season.episodes.count ? idx + 1 : nil
            case .pauseAtEnd, .singleLoop:
                epIdx = nil
            }
            if let epIdx, epIdx < season.episodes.count {
                let ep = season.episodes[epIdx]
                selectedRelatedVideo = PiliVideoItem(
                    aid: ep.aid, bvid: ep.bvid, cid: ep.cid, title: ep.title,
                    coverURL: ep.coverURL, authorName: video.authorName, authorMid: video.authorMid,
                    durationSeconds: ep.duration
                )
                return
            }
        }
        if let queuedNext = PiliMediaListQueue.shared.nextVideo(currentBVID: video.bvid, repeatMode: mode) {
            selectedRelatedVideo = queuedNext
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

    private func searchCommentKeywords() async {
        let q = replySearchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty, video.aid > 0 else {
            await loadReplies(reset: true)
            return
        }
        searchingReplies = true
        defer { searchingReplies = false }
        if let hits = try? await PiliPlusAPIClient.shared.searchReplies(oid: Int64(video.aid), keyword: q) {
            replies = hits
        } else {
            showToast("搜索评论暂无返回")
        }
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
                    if settings.snapshot.recordMyReplies {
                        PiliMyReplyRecordStore.shared.record(
                            oid: Int64(video.aid), rpid: rpid, targetTitle: video.title, message: text
                        )
                    }
                    if settings.snapshot.autoCheckReplyAntiFraud {
                        let status = await PiliPlusAPIClient.shared.checkReplyVisibility(oid: Int64(video.aid), rpid: rpid)
                        if !status.isEmpty { showToast("评论自检：\(status)") }
                    }
                }
                commentInput = ""
                if video.aid > 0 { PiliReplyDraftStore.shared.clear(key: "video_\(video.aid)") }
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

// MARK: - Video Study Notes Sheet (Local + Bilibili Cloud Sync)

private struct PiliVideoNotesSheet: View {
    let aid: Int
    let bvid: String
    let videoTitle: String
    let currentSeconds: () -> Double
    let onJumpTo: (Double) -> Void

    @State private var store = PiliVideoNoteStore.shared
    @State private var tab = 0 // 0: 本地时间戳, 1: 我的云笔记, 2: 视频公开笔记
    @State private var text = ""
    @State private var cloudTitle = ""
    @State private var publishToArchive = false
    @State private var myCloudNotes: [PiliCloudNoteItem] = []
    @State private var publicNotes: [PiliCloudNoteItem] = []
    @State private var loadingCloud = false
    @State private var statusText: String?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                Picker("笔记类型", selection: $tab) {
                    Text("本地时间戳").tag(0)
                    Text("我的云笔记").tag(1)
                    Text("公开笔记").tag(2)
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 12)
                .padding(.vertical, 8)

                List {
                    if tab == 0 {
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
                        Section("本视频本地笔记（\(list.count)）") {
                            if list.isEmpty {
                                Text("暂无本地笔记").foregroundStyle(.secondary)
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
                    } else if tab == 1 {
                        Section("同步新建 B 站云笔记") {
                            TextField("笔记标题（留空默认视频标题）", text: $cloudTitle)
                            TextField("输入云笔记正文...", text: $text, axis: .vertical)
                                .lineLimit(3...6)
                            Toggle("同时公开发布到视频下", isOn: $publishToArchive)
                            Button("保存到 B 站云端 (/x/note/add)") {
                                let content = text.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !content.isEmpty, aid > 0 else { return }
                                let t = cloudTitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? videoTitle : cloudTitle
                                Task {
                                    do {
                                        _ = try await PiliPlusAPIClient.shared.saveCloudNote(
                                            aid: aid, title: t, content: content, publish: publishToArchive
                                        )
                                        text = ""
                                        cloudTitle = ""
                                        statusText = "已同步到 B 站云端"
                                        myCloudNotes = (try? await PiliPlusAPIClient.shared.fetchMyCloudNotes()) ?? myCloudNotes
                                        if publishToArchive {
                                            publicNotes = (try? await PiliPlusAPIClient.shared.fetchArchivePublicNotes(aid: aid)) ?? publicNotes
                                        }
                                    } catch {
                                        statusText = error.localizedDescription
                                    }
                                }
                            }
                            .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || aid <= 0)
                            if let statusText {
                                Text(statusText).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        Section("我的 B 站云笔记（\(myCloudNotes.count)）") {
                            if loadingCloud && myCloudNotes.isEmpty {
                                ProgressView("读取云端笔记...")
                            } else if myCloudNotes.isEmpty {
                                Text("暂无云端笔记或未登录").font(.caption).foregroundStyle(.secondary)
                            } else {
                                ForEach(myCloudNotes) { n in
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text(n.title).font(.subheadline.weight(.medium))
                                        if !n.summary.isEmpty {
                                            Text(n.summary).font(.caption).foregroundStyle(.secondary).lineLimit(3)
                                        }
                                    }
                                    .swipeActions {
                                        Button("删除", role: .destructive) {
                                            Task {
                                                let id = n.isPublished && n.cvid > 0 ? n.cvid : n.noteID
                                                try? await PiliPlusAPIClient.shared.deleteCloudNote(noteIDs: [id], isPublish: n.isPublished && n.cvid > 0)
                                                myCloudNotes.removeAll { $0.id == n.id }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Section("视频下方公开云笔记（\(publicNotes.count)）") {
                            if loadingCloud && publicNotes.isEmpty {
                                ProgressView("加载公开笔记...")
                            } else if publicNotes.isEmpty {
                                Text("当前视频暂无公开笔记").font(.caption).foregroundStyle(.secondary)
                            } else {
                                ForEach(publicNotes) { n in
                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack(spacing: 6) {
                                            PiliRemoteImage(url: n.authorFace, cornerRadius: 10).frame(width: 20, height: 20)
                                            Text(n.authorName).font(.caption.weight(.semibold))
                                        }
                                        Text(n.title).font(.subheadline.weight(.medium))
                                        if !n.summary.isEmpty {
                                            Text(n.summary).font(.caption).foregroundStyle(.secondary).lineLimit(4)
                                        }
                                    }
                                    .padding(.vertical, 2)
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
            .task {
                loadingCloud = true
                async let mine = try? PiliPlusAPIClient.shared.fetchMyCloudNotes()
                async let pub = aid > 0 ? (try? PiliPlusAPIClient.shared.fetchArchivePublicNotes(aid: aid)) : []
                myCloudNotes = (await mine) ?? []
                publicNotes = (await pub) ?? []
                loadingCloud = false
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
    @State private var sortByTime = PiliPlusSettingsStore.shared.snapshot.reply2SortByTime
    @State private var foldedItems: [PiliReplyItem] = []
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
                    Section {
                        Picker("排序", selection: $sortByTime) {
                            Text("按时间顺序").tag(true)
                            Text("默认热度").tag(false)
                        }
                        .pickerStyle(.segmented)
                        .onChange(of: sortByTime) { _, newVal in
                            PiliPlusSettingsStore.shared.snapshot.reply2SortByTime = newVal
                            Task { await loadMore(reset: true) }
                        }
                    }
                    Section("全部回复") {
                        if loading && items.isEmpty {
                            ProgressView()
                        } else {
                            ForEach(items) { sub in
                                HStack(alignment: .top, spacing: 8) {
                                    RoundedRectangle(cornerRadius: 1.5)
                                        .fill(Color.secondary.opacity(0.35))
                                        .frame(width: 3)
                                    VStack(alignment: .leading, spacing: 4) {
                                        HStack {
                                            Text(sub.uname).font(.caption.weight(.semibold))
                                            Spacer()
                                            Text(PiliFormat.relativeDate(sub.ctime))
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                        PiliRichTextView(text: sub.message, emoteMap: sub.emoteMap)
                                            .font(.subheadline)
                                    }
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
                            if !foldedItems.isEmpty {
                                ForEach(foldedItems) { fsub in
                                    VStack(alignment: .leading, spacing: 4) {
                                        Text("\(fsub.uname)（已折叠）").font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                                        Text(fsub.message).font(.subheadline).foregroundStyle(.secondary)
                                    }
                                }
                            }
                            HStack {
                                Button("加载更多") {
                                    Task { await loadMore(reset: false) }
                                }
                                Spacer()
                                Button("加载折叠回复") {
                                    Task {
                                        foldedItems = (try? await PiliPlusAPIClient.shared.fetchFoldedReplies(oid: oid, root: rootReply.rpid)) ?? []
                                    }
                                }
                                .font(.caption)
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
        let fetched: [PiliReplyItem]?
        if sortByTime {
            fetched = try? await PiliPlusAPIClient.shared.fetchSubRepliesOrdered(oid: oid, root: rootReply.rpid, page: target)
        } else {
            fetched = try? await PiliPlusAPIClient.shared.fetchSubReplies(oid: oid, root: rootReply.rpid, page: target)
        }
        if let list = fetched {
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
    @State private var emoteGroups: [PiliLiveEmoteGroup] = []
    @State private var selectedEmotePkgIndex = 0
    @State private var contributionRank: [PiliLiveContributionUser] = []
    @State private var shieldKeywords: [String] = []
    @State private var newShieldKeyword = ""

    @State private var liveTab = 0 // 0: 互动弹幕, 1: SC醒目留言, 2: 高能榜
    @State private var dmText = ""
    @State private var showEmotes = false
    @State private var showShieldSheet = false
    @State private var showAnchorSpace = false
    @State private var masterInfoText = ""
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var liveHeartbeatTask: Task<Void, Never>?
    @State private var isViewActive = false
    @State private var liveSessionToken = UUID()
    @State private var sharePayload: PiliSharePayload?
    @State private var toastText: String?

    private var biliPink: Color { settings.accentColor }

    var body: some View {
        VStack(spacing: 0) {
            PiliPlusPlayerView(
                controller: playerController,
                onSelectQuality: { qn in
                    let token = liveSessionToken
                    Task {
                        await switchLiveQuality(qn: qn, token: token)
                    }
                },
                onQuickShare: { sharePayload = .live(room) },
                onSendDanmaku: { msg in
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.sendLiveDanmaku(roomID: room.roomid, message: msg)
                            toastText = "直播弹幕已发送"
                        } catch { toastText = error.localizedDescription }
                    }
                }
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
                    Menu {
                        Button("切回自动路线") {
                            settings.snapshot.livePreferredCDN = ""
                            Task { await switchLiveQuality(qn: playerController.currentQuality) }
                        }
                        ForEach(["upos-sz-mirrorcos.bilivideo.com", "upos-sz-mirrorali.bilivideo.com", "upos-sz-mirrorhw.bilivideo.com"], id: \.self) { host in
                            Button("线路: \(host)") {
                                settings.snapshot.livePreferredCDN = host
                                Task { await switchLiveQuality(qn: playerController.currentQuality) }
                            }
                        }
                        Divider()
                        Menu("仅看特定等级弹幕屏蔽") {
                            Button("等级 < 5") { Task { try? await PiliPlusAPIClient.shared.setLiveSilent(type: "level", level: 5) } }
                            Button("等级 < 10") { Task { try? await PiliPlusAPIClient.shared.setLiveSilent(type: "level", level: 10) } }
                            Button("关闭等级屏蔽") { Task { try? await PiliPlusAPIClient.shared.setLiveSilent(type: "level", level: 0) } }
                        }
                        Button("反馈直播卡顿/画面问题") {
                            Task {
                                await PiliPlusAPIClient.shared.submitLiveFeedback(roomID: room.roomid)
                                toastText = "已反馈直播流质量"
                            }
                        }
                    } label: {
                        Image(systemName: "antenna.radiowaves.left.and.right")
                    }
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
        .navigationDestination(isPresented: $showAnchorSpace) {
            PiliPlusFullUserSpaceView(mid: room.uid, store: store, workspace: workspace)
        }
        .onAppear {
            isViewActive = true
        }
        .task {
            isViewActive = true
            let token = UUID()
            liveSessionToken = token
            await startLiveSession(token: token)
        }
        .onDisappear {
            isViewActive = false
            liveSessionToken = UUID()
            liveHeartbeatTask?.cancel()
            liveHeartbeatTask = nil
            socket.disconnect()
            playerController.teardown()
        }
    }

    private var liveHeaderBar: some View {
        HStack(spacing: 10) {
            Button {
                showAnchorSpace = true
            } label: {
                HStack(spacing: 10) {
                    PiliRemoteImage(url: room.face, placeholderSymbol: "person.fill", cornerRadius: 18)
                        .frame(width: 36, height: 36)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(room.title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary).lineLimit(1)
                        let pop = socket.onlinePopularity > 0 ? socket.onlinePopularity : room.online
                        let infoSuffix = masterInfoText.isEmpty ? room.uname : masterInfoText
                        Text("\(infoSuffix) · \(room.areaName) · \(PiliFormat.count(pop)) 人气")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
            }
            .buttonStyle(.plain)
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
                                Button("举报该弹幕", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.reportLiveDanmaku(roomID: room.roomid, uid: evt.uid, msg: evt.text)
                                        toastText = "已提交直播弹幕举报"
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

            if showEmotes && !emoteGroups.isEmpty {
                let safeIdx = min(selectedEmotePkgIndex, max(0, emoteGroups.count - 1))
                VStack(spacing: 4) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(Array(emoteGroups.enumerated()), id: \.element.id) { idx, pkg in
                                Button {
                                    selectedEmotePkgIndex = idx
                                } label: {
                                    Text(pkg.pkgName)
                                        .font(.caption2.weight(idx == safeIdx ? .bold : .regular))
                                        .foregroundStyle(idx == safeIdx ? Color.white : Color.primary)
                                        .padding(.horizontal, 8)
                                        .padding(.vertical, 4)
                                        .background(idx == safeIdx ? biliPink : Color(uiColor: .secondarySystemFill), in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(.horizontal, 12)
                        .padding(.top, 6)
                    }
                    LazyVGrid(columns: [GridItem(.adaptive(minimum: 42), spacing: 8)], spacing: 8) {
                        ForEach(emoteGroups[safeIdx].emotes.prefix(36)) { em in
                            Button {
                                if em.isRoomEmote {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.sendLiveDanmaku(
                                            roomID: room.roomid,
                                            message: em.emoji,
                                            emoticonUnique: em.emoticonUnique
                                        )
                                        toastText = "已发送表情 \(em.emoji)"
                                    }
                                } else {
                                    dmText.append(em.emoji)
                                }
                            } label: {
                                if !em.url.isEmpty {
                                    PiliRemoteImage(url: em.url, cornerRadius: 4)
                                        .frame(width: 34, height: 34)
                                } else {
                                    Text(em.emoji).font(.caption)
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .frame(maxHeight: 150)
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
                    .contextMenu {
                        Button("举报该醒目留言", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.reportLiveSuperChat(roomID: room.roomid, scID: sc.id, uid: sc.uid, msg: sc.message)
                                toastText = "已举报该醒目留言"
                            }
                        }
                    }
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

    private func switchLiveQuality(qn: Int, token: UUID? = nil) async {
        let expectedToken = token ?? liveSessionToken
        guard !Task.isCancelled, isViewActive, liveSessionToken == expectedToken else { return }
        if let stream = try? await PiliPlusAPIClient.shared.fetchLivePlayURL(roomId: room.roomid, qn: qn) {
            guard !Task.isCancelled, isViewActive, liveSessionToken == expectedToken else { return }
            let rewrittenStr = PiliCDNHelper.rewrite(urlString: stream.url.absoluteString, preferredCDNName: settings.snapshot.livePreferredCDN)
            let rewritten = URL(string: rewrittenStr) ?? stream.url
            playerController.configurePlaybackURL(
                url: rewritten,
                quality: stream.quality,
                qualityLabel: stream.qualityLabel,
                qualities: stream.availableQualities,
                headers: stream.headers,
                title: room.title,
                artist: room.uname
            )
        }
    }

    private func startLiveSession(token: UUID) async {
        guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }
        playerController.danmakuEnabled = settings.snapshot.enableShowLiveDanmaku
        let initialQn = settings.activeLiveQuality(isCellular: PiliNetworkMonitor.shared.isCellular)
        await switchLiveQuality(qn: initialQn, token: token)
        guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }
        await PiliPlusAPIClient.shared.reportLiveRoomEntry(roomID: room.roomid)
        guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }

        async let history = PiliPlusAPIClient.shared.fetchLiveDanmakuHistory(roomID: room.roomid)
        async let scs = PiliPlusAPIClient.shared.fetchLiveSuperChats(roomID: room.roomid)
        async let emo = PiliPlusAPIClient.shared.fetchLiveEmoteGroups(roomID: room.roomid)
        async let rank = PiliPlusAPIClient.shared.fetchLiveContributionRank(roomID: room.roomid, ruid: room.uid)
        async let master = PiliPlusAPIClient.shared.fetchLiveMasterInfo(uid: room.uid)
        async let medalWall = PiliPlusAPIClient.shared.fetchLiveMedalWall(targetID: room.uid)
        _ = await PiliPlusAPIClient.shared.fetchLiveConfigPlugs()

        let fetchedHistory = await history
        let fetchedScs = await scs
        let fetchedEmo = await emo
        let fetchedRank = await rank
        let fetchedMaster = await master
        let fetchedMedals = await medalWall
        guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }

        for evt in fetchedHistory { socket.appendLocal(evt) }
        superChats = fetchedScs
        let scale = max(0.3, settings.snapshot.superChatDurationScale)
        let nowSec = Date().timeIntervalSince1970
        playerController.liveSuperChats = settings.snapshot.superChatDisplayModeRaw == "list" ? [] : superChats.filter { sc in
            sc.endTime <= 0 || (sc.startTime + (sc.endTime - sc.startTime) * scale) >= nowSec
        }
        emoteGroups = fetchedEmo
        contributionRank = fetchedRank
        masterInfoText = fetchedMaster
        let wallCount = fetchedMedals.count
        if wallCount > 0 && !masterInfoText.isEmpty {
            masterInfoText += " · \(wallCount)枚勋章"
        }

        if settings.snapshot.autoWearLiveMedal, room.uid > 0 {
            Task {
                if let medals = try? await PiliPlusAPIClient.shared.fetchFansMedals(),
                   isViewActive,
                   liveSessionToken == token,
                   let matched = medals.first(where: { $0.targetID == room.uid && !$0.isWearing }) {
                    try? await PiliPlusAPIClient.shared.wearFansMedal(medalID: matched.medalID, wear: true)
                    guard isViewActive, liveSessionToken == token else { return }
                    toastText = "已自动佩戴「\(matched.medalName)」粉丝牌"
                }
            }
        }

        guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }
        liveHeartbeatTask?.cancel()
        liveHeartbeatTask = Task {
            while !Task.isCancelled, isViewActive, liveSessionToken == token {
                await PiliPlusAPIClient.shared.sendLiveTraceHeartbeat(roomID: room.roomid)
                try? await Task.sleep(for: .seconds(60))
            }
        }

        if let dmInfo = try? await PiliPlusAPIClient.shared.fetchLiveDanmuToken(roomID: room.roomid) {
            let uid = Int(await PiliPlusAPIClient.shared.currentCredentials().dedeUserID) ?? 0
            guard !Task.isCancelled, isViewActive, liveSessionToken == token else { return }
            socket.connect(roomID: room.roomid, uid: uid, token: dmInfo.token, host: dmInfo.host, wssPort: dmInfo.wssPort)
        }
    }
}
