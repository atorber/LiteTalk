import PhotosUI
import SwiftUI
import UIKit

// MARK: - Dynamic Detail View

@MainActor
struct PiliDynamicDetailView: View {
    let dynamic: PiliDynamicItem
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var liked = false
    @State private var likeCount: Int
    @State private var replies: [PiliReplyItem] = []
    @State private var loadingReplies = false
    @State private var replyText = ""
    @State private var showRepostSheet = false
    @State private var showEditSheet = false
    @State private var editText = ""
    @State private var showSaveCard = false
    @State private var showOpusDetail = false
    @State private var showReactionsSheet = false
    @State private var isPrivateOnly = false
    @State private var isReserved = false
    @State private var reserveInfoText: String?
    @State private var routedLiveRoom: PiliLiveRoomItem?
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var selectedVideo: PiliVideoItem?
    @State private var sharePayload: PiliSharePayload?
    @State private var toast: String?
    @Environment(\.dismiss) private var dismiss

    private var biliPink: Color { settings.accentColor }

    init(dynamic: PiliDynamicItem, store: DemoStore, workspace: NativeWorkspace?) {
        self.dynamic = dynamic
        self.store = store
        self.workspace = workspace
        _likeCount = State(initialValue: dynamic.likeCount)
        _isPrivateOnly = State(initialValue: dynamic.isPrivateOnly)
        _isReserved = State(initialValue: dynamic.isReserved)
    }

    var body: some View {
        VStack(spacing: 0) {
            List {
                Section {
                    dynamicHeaderSection
                }

                Section("评论（\(dynamic.commentCount)）") {
                    if loadingReplies && replies.isEmpty {
                        ProgressView("加载评论中...")
                    } else if replies.isEmpty {
                        Text("暂无评论").foregroundStyle(.secondary)
                    } else {
                        ForEach(replies) { reply in
                            VStack(alignment: .leading, spacing: 5) {
                                HStack {
                                    PiliRemoteImage(url: reply.avatar, cornerRadius: 12)
                                        .frame(width: 24, height: 24)
                                    Text(reply.uname).font(.caption.weight(.semibold))
                                    Spacer()
                                    Text(PiliFormat.relativeDate(reply.ctime))
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                PiliRichTextView(
                                    text: reply.message,
                                    emoteMap: reply.emoteMap,
                                    onOpenBVID: { bvid in
                                        selectedVideo = PiliVideoItem(aid: 0, bvid: bvid, title: bvid, coverURL: "", authorName: "")
                                    }
                                )
                                .font(.subheadline)
                            }
                            .padding(.vertical, 2)
                        }
                    }
                }
            }
            .listStyle(.plain)

            HStack(spacing: 8) {
                TextField("发表评论...", text: $replyText)
                    .textFieldStyle(.roundedBorder)
                Button("发送") {
                    Task { await sendComment() }
                }
                .buttonStyle(.borderedProminent)
                .tint(biliPink)
                .disabled(replyText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.ultraThinMaterial)
        }
        .navigationTitle("动态详情")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button("转发动态") { showRepostSheet = true }
                    Button("编辑动态内容") {
                        editText = dynamic.text
                        showEditSheet = true
                    }
                    Button("生成分享卡片图保存") { showSaveCard = true }
                    if !dynamic.opusID.isEmpty || !dynamic.images.isEmpty {
                        Button("以 Opus 图文阅读模式查看") { showOpusDetail = true }
                    }
                    Button("分享到微信") { sharePayload = .dynamic(dynamic) }
                    Button("置顶动态") {
                        Task {
                            try? await PiliPlusAPIClient.shared.togglePinDynamic(dynID: dynamic.idStr, pin: true)
                            toast = "已请求置顶"
                        }
                    }
                    Button(isPrivateOnly ? "恢复公开可见" : "设为仅自己可见") {
                        Task {
                            let target = !isPrivateOnly
                            do {
                                try await PiliPlusAPIClient.shared.setDynamicPrivateVisibility(dynID: dynamic.idStr, onlySelf: target)
                                isPrivateOnly = target
                                toast = target ? "已设为仅自己可见" : "已恢复公开"
                            } catch { toast = error.localizedDescription }
                        }
                    }
                    Button("检测动态可见性 / 反诈") {
                        Task {
                            let res = await PiliPlusAPIClient.shared.checkDynamicVisibility(dynID: dynamic.idStr)
                            toast = res.isEmpty ? "动态状态正常" : res
                        }
                    }
                    Button("复制正文") {
                        UIPasteboard.general.string = dynamic.text
                        toast = "已复制"
                    }
                    Button("删除动态", role: .destructive) {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.deleteDynamic(dynID: dynamic.idStr)
                                dismiss()
                            } catch { toast = error.localizedDescription }
                        }
                    }
                } label: {
                    Image(systemName: "ellipsis.circle")
                }
            }
        }
        .sheet(isPresented: $showRepostSheet) {
            PiliDynamicComposerView(repostDynID: dynamic.idStr, repostPreview: dynamic.text) {
                toast = "转发成功"
            }
        }
        .sheet(isPresented: $showEditSheet) {
            NavigationStack {
                Form {
                    TextEditor(text: $editText).frame(minHeight: 140)
                }
                .navigationTitle("编辑动态")
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("取消") { showEditSheet = false } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("保存") {
                            Task {
                                do {
                                    try await PiliPlusAPIClient.shared.editDynamic(dynID: dynamic.idStr, content: editText)
                                    showEditSheet = false
                                    toast = "动态已修改"
                                } catch { toast = error.localizedDescription }
                            }
                        }
                    }
                }
            }
            .presentationDetents([.medium])
        }
        .sheet(isPresented: $showSaveCard) {
            PiliSaveCardSheet(
                author: dynamic.authorName,
                title: dynamic.video?.title ?? "",
                bodyText: dynamic.text,
                subtitle: dynamic.pubTime
            )
        }
        .navigationDestination(isPresented: $showOpusDetail) {
            PiliOpusDetailView(opusID: dynamic.opusID.isEmpty ? dynamic.idStr : dynamic.opusID, store: store, workspace: workspace)
        }
        .sheet(item: $sharePayload) { payload in
            PiliQuickShareSheet(payload: payload, store: store, workspace: workspace) { outcome in
                toast = outcome.message
            }
        }
        .sheet(isPresented: $showReactionsSheet) {
            PiliDynamicReactionsSheet(dynID: dynamic.idStr, store: store, workspace: workspace)
        }
        .navigationDestination(item: $selectedVideo) { video in
            PiliPlusVideoDetailView(video: video, store: store, workspace: workspace)
        }
        .navigationDestination(item: $routedLiveRoom) { room in
            PiliPlusLivePlayerView(room: room, store: store, workspace: workspace)
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 56)
            }
        }
        .task {
            await loadComments()
            if settings.snapshot.autoCheckDynamicAntiFraud {
                let res = await PiliPlusAPIClient.shared.checkDynamicVisibility(dynID: dynamic.idStr)
                if !res.isEmpty { toast = res }
            }
        }
    }

    private var dynamicHeaderSection: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                PiliRemoteImage(url: dynamic.authorFace, cornerRadius: 18).frame(width: 36, height: 36)
                VStack(alignment: .leading, spacing: 2) {
                    Text(dynamic.authorName).font(.subheadline.weight(.semibold))
                    Text("\(dynamic.pubTime) \(dynamic.pubAction)")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Spacer()
            }
            if settings.snapshot.showDynamicDisputeBanner, !dynamic.argueMsg.isEmpty {
                HStack(spacing: 6) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .foregroundStyle(.orange)
                    Text(dynamic.argueMsg)
                        .font(.caption)
                        .foregroundStyle(.orange)
                }
                .padding(8)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
            }
            if dynamic.voteID > 0 {
                PiliDynamicVoteCardView(
                    voteID: dynamic.voteID,
                    dynID: dynamic.idStr,
                    fallbackTitle: dynamic.voteTitle
                ) { msg in
                    toast = msg
                }
            }
            if dynamic.reserveSID > 0 {
                HStack {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(dynamic.reserveTitle.isEmpty ? "直播/稿件预约" : dynamic.reserveTitle)
                            .font(.caption.weight(.semibold))
                        Text(reserveInfoText ?? "\(dynamic.reserveCount) 人已预约")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button("详情") {
                        Task {
                            if let info = try? await PiliPlusAPIClient.shared.fetchDynamicReserveInfo(sid: dynamic.reserveSID) {
                                isReserved = info.isFollow
                                reserveInfoText = "\(info.total) 人已预约 · \(info.desc)"
                            }
                        }
                    }
                    .font(.caption2)
                    Button(isReserved ? "已预约" : "预约") {
                        Task {
                            do {
                                let res = try await PiliPlusAPIClient.shared.doDynamicReserve(
                                    reserveID: dynamic.reserveSID,
                                    curBtnStatus: isReserved ? 1 : 0
                                )
                                isReserved = res
                                toast = res ? "预约成功" : "已取消预约"
                            } catch { toast = error.localizedDescription }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(isReserved ? Color.secondary : biliPink)
                    .controlSize(.small)
                }
                .padding(8)
                .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 8))
            }
            if dynamic.liveRoomID > 0 {
                Button {
                    routedLiveRoom = PiliLiveRoomItem(
                        roomid: dynamic.liveRoomID, uid: dynamic.authorMid,
                        title: dynamic.liveTitle.isEmpty ? "\(dynamic.authorName) 的直播间" : dynamic.liveTitle,
                        uname: dynamic.authorName, face: dynamic.authorFace, coverURL: "",
                        areaName: "直播", parentAreaName: "", online: 0
                    )
                } label: {
                    HStack(spacing: 8) {
                        Image(systemName: "dot.radiowaves.left.and.right")
                            .foregroundStyle(biliPink)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(dynamic.liveTitle.isEmpty ? "进入直播间 \(dynamic.liveRoomID)" : dynamic.liveTitle)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.primary)
                            Text("正在直播 · 房间 \(dynamic.liveRoomID)")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary)
                    }
                    .padding(10)
                    .background(biliPink.opacity(0.08), in: RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(.plain)
            }
            if !dynamic.text.isEmpty {
                PiliRichTextView(
                    text: dynamic.text,
                    onOpenBVID: { bvid in
                        selectedVideo = PiliVideoItem(aid: 0, bvid: bvid, title: bvid, coverURL: "", authorName: "")
                    }
                )
                .font(.body)
                .textSelection(.enabled)
            }
            if let orig = dynamic.origDynamic {
                VStack(alignment: .leading, spacing: 6) {
                    Text("@\(orig.authorName)")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(biliPink)
                    if !orig.text.isEmpty {
                        Text(orig.text)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(4)
                    }
                    if let ov = orig.video {
                        Button {
                            selectedVideo = ov
                        } label: {
                            HStack(spacing: 8) {
                                PiliRemoteImage(url: ov.coverURL, cornerRadius: 6).frame(width: 90, height: 54)
                                Text(ov.title).font(.caption.weight(.medium)).foregroundStyle(.primary).lineLimit(2)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(10)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 8))
            }
            if !dynamic.images.isEmpty {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 105), spacing: 6)], spacing: 6) {
                    ForEach(dynamic.images, id: \.self) { url in
                        PiliRemoteImage(url: url, cornerRadius: 8)
                            .frame(height: 110)
                    }
                }
            }
            if let video = dynamic.video {
                Button {
                    selectedVideo = video
                } label: {
                    HStack(spacing: 10) {
                        PiliRemoteImage(url: video.coverURL, cornerRadius: 6).frame(width: 112, height: 68)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(video.title).font(.subheadline.weight(.medium)).lineLimit(2).foregroundStyle(.primary)
                            Text("\(PiliFormat.count(video.viewCount))播放").font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                    }
                    .padding(8)
                    .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(.plain)
            }
            HStack(spacing: 24) {
                Button {
                    Task {
                        let next = !liked
                        do {
                            try await PiliPlusAPIClient.shared.thumbDynamic(dynID: dynamic.idStr, like: next)
                            liked = next
                            likeCount += next ? 1 : -1
                        } catch { toast = error.localizedDescription }
                    }
                } label: {
                    Label("\(likeCount)", systemImage: liked ? "hand.thumbsup.fill" : "hand.thumbsup")
                        .foregroundStyle(liked ? biliPink : Color.secondary)
                }
                .buttonStyle(.plain)

                Button {
                    showRepostSheet = true
                } label: {
                    Label("转发", systemImage: "arrowshape.turn.up.right")
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)

                Button {
                    showReactionsSheet = true
                } label: {
                    Label("赞转名单", systemImage: "person.2")
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)

                Button {
                    sharePayload = .dynamic(dynamic)
                } label: {
                    Label("分享微信", systemImage: "paperplane.fill")
                        .foregroundStyle(Color.green)
                }
                .buttonStyle(.plain)
            }
            .font(.subheadline)
            .padding(.top, 4)
        }
    }

    private func dynOID() -> Int64 {
        Int64(dynamic.idStr) ?? 0
    }

    private func loadComments() async {
        let oid = dynOID()
        guard oid > 0 else { return }
        loadingReplies = true
        defer { loadingReplies = false }
        replies = (try? await PiliPlusAPIClient.shared.fetchRepliesOrdered(oid: oid, type: 17, page: 1, sort: 2)) ?? []
    }

    private func sendComment() async {
        let oid = dynOID()
        let txt = replyText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard oid > 0, !txt.isEmpty else { return }
        do {
            try await PiliPlusAPIClient.shared.postReply(oid: oid, type: 17, message: txt)
            replyText = ""
            toast = "评论已发送"
            await loadComments()
        } catch { toast = error.localizedDescription }
    }
}

// MARK: - Dynamic Composer (Create / Repost / Images / @Mention / Topic / Vote)

@MainActor
struct PiliDynamicComposerView: View {
    var repostDynID: String? = nil
    var repostPreview: String? = nil
    let onPublished: () -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var text = ""
    @State private var selectedPhotos: [PhotosPickerItem] = []
    @State private var previewImages: [(data: Data, image: UIImage)] = []
    @State private var topics: [PiliDynamicTopic] = []
    @State private var selectedTopic: PiliDynamicTopic?
    @State private var mentionQuery = ""
    @State private var mentionResults: [PiliMentionUser] = []
    @State private var showMentionSheet = false
    @State private var showVoteSheet = false
    @State private var showReserveSheet = false
    @State private var reserveTitle = ""
    @State private var reserveHoursLater = 24
    @State private var createdReserveSID: Int?
    @State private var publishing = false
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                if let repostPreview {
                    Section("转发原动态") {
                        Text(repostPreview)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(3)
                    }
                }

                Section("动态内容") {
                    TextEditor(text: $text)
                        .frame(minHeight: 130)
                    HStack(spacing: 14) {
                        Button("@提醒") { showMentionSheet = true }
                        Button("发投票") { showVoteSheet = true }
                        Button("发预约") { showReserveSheet = true }
                        if repostDynID == nil {
                            PhotosPicker(selection: $selectedPhotos, maxSelectionCount: 9, matching: .images) {
                                Label("选图", systemImage: "photo.on.rectangle")
                            }
                        }
                    }
                    .font(.caption.weight(.semibold))
                }

                if !previewImages.isEmpty {
                    Section("待上传图片（\(previewImages.count)）") {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(previewImages.indices, id: \.self) { idx in
                                    Image(uiImage: previewImages[idx].image)
                                        .resizable()
                                        .scaledToFill()
                                        .frame(width: 72, height: 72)
                                        .clipShape(RoundedRectangle(cornerRadius: 8))
                                }
                            }
                        }
                    }
                }

                if !topics.isEmpty {
                    Section("关联话题") {
                        Picker("选择话题", selection: $selectedTopic) {
                            Text("不关联话题").tag(Optional<PiliDynamicTopic>.none)
                            ForEach(topics) { t in
                                Text("#\(t.name)").tag(Optional(t))
                            }
                        }
                    }
                }

                if let error {
                    Section { Text(error).foregroundStyle(.red).font(.caption) }
                }
            }
            .navigationTitle(repostDynID == nil ? "发布动态" : "转发动态")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(publishing ? "发布中..." : "发布") {
                        Task { await publish() }
                    }
                    .disabled(publishing || (text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && previewImages.isEmpty && repostDynID == nil))
                }
            }
            .onChange(of: selectedPhotos) { _, items in
                Task { await loadPickedPhotos(items) }
            }
            .sheet(isPresented: $showMentionSheet) {
                mentionPickerSheet
            }
            .sheet(isPresented: $showVoteSheet) {
                PiliDynamicVoteCreatorSheet { voteID, title in
                    text += " [投票:\(title) #\(voteID)] "
                }
            }
            .sheet(isPresented: $showReserveSheet) {
                NavigationStack {
                    Form {
                        TextField("预约主题（例如：周末直播）", text: $reserveTitle)
                        Stepper("开始时间：\(reserveHoursLater) 小时后", value: $reserveHoursLater, in: 1...720)
                        if let createdReserveSID {
                            Text("当前预约 SID：\(createdReserveSID)（可直接修改更新）")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .navigationTitle(createdReserveSID == nil ? "创建直播/内容预约" : "修改预约")
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("取消") { showReserveSheet = false } }
                        ToolbarItem(placement: .confirmationAction) {
                            Button(createdReserveSID == nil ? "创建" : "更新") {
                                Task {
                                    let ts = Int(Date().timeIntervalSince1970) + reserveHoursLater * 3600
                                    if let sid = createdReserveSID {
                                        createdReserveSID = try? await PiliPlusAPIClient.shared.updateDynamicReserve(
                                            sid: sid, title: reserveTitle, livePlanStartTime: ts
                                        )
                                        text += " [已更新预约:\(reserveTitle)] "
                                    } else {
                                        try? await PiliPlusAPIClient.shared.createDynamicReserve(title: reserveTitle, livePlanStartSeconds: ts)
                                        text += " [预约:\(reserveTitle)] "
                                    }
                                    showReserveSheet = false
                                }
                            }
                            .disabled(reserveTitle.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                    }
                }
                .presentationDetents([.medium])
            }
            .task {
                topics = (try? await PiliPlusAPIClient.shared.fetchDynamicTopics()) ?? []
            }
        }
    }

    private var mentionPickerSheet: some View {
        NavigationStack {
            List {
                HStack {
                    TextField("搜索要 @ 的 UP 主...", text: $mentionQuery)
                    Button("搜索") {
                        Task {
                            mentionResults = (try? await PiliPlusAPIClient.shared.searchDynamicMention(keyword: mentionQuery)) ?? []
                        }
                    }
                }
                ForEach(mentionResults) { u in
                    Button {
                        text += "@\(u.name) "
                        showMentionSheet = false
                    } label: {
                        HStack {
                            PiliRemoteImage(url: u.face, cornerRadius: 16).frame(width: 32, height: 32)
                            VStack(alignment: .leading) {
                                Text(u.name).font(.subheadline)
                                Text("\(PiliFormat.count(u.fans)) 粉丝").font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("@用户")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { showMentionSheet = false } }
            }
        }
    }

    private func loadPickedPhotos(_ items: [PhotosPickerItem]) async {
        var loaded: [(Data, UIImage)] = []
        for item in items {
            if let raw = try? await item.loadTransferable(type: Data.self),
               let img = UIImage(data: raw),
               let jpg = img.jpegData(compressionQuality: 0.85) {
                loaded.append((jpg, img))
            }
        }
        previewImages = loaded
    }

    private func publish() async {
        publishing = true
        error = nil
        defer { publishing = false }
        do {
            var uploaded: [(imageURL: String, width: Int, height: Int, sizeKB: Int)] = []
            for img in previewImages {
                let info = try await PiliPlusAPIClient.shared.uploadDynamicImage(data: img.data)
                uploaded.append(info)
            }
            try await PiliPlusAPIClient.shared.publishDynamic(
                content: text,
                uploadedImages: uploaded,
                topicID: selectedTopic?.topicID,
                repostDynID: repostDynID
            )
            onPublished()
            dismiss()
        } catch {
            self.error = error.localizedDescription
        }
    }
}

private struct PiliDynamicVoteCreatorSheet: View {
    let onCreated: (Int, String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var title = ""
    @State private var opt1 = ""
    @State private var opt2 = ""
    @State private var error: String?

    var body: some View {
        NavigationStack {
            Form {
                TextField("投票标题", text: $title)
                TextField("选项 A", text: $opt1)
                TextField("选项 B", text: $opt2)
                if let error { Text(error).foregroundStyle(.red).font(.caption) }
            }
            .navigationTitle("创建动态投票")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("创建") {
                        Task {
                            do {
                                let id = try await PiliPlusAPIClient.shared.createDynamicVote(
                                    title: title,
                                    options: [opt1, opt2].filter { !$0.isEmpty }
                                )
                                onCreated(id, title)
                                dismiss()
                            } catch { self.error = error.localizedDescription }
                        }
                    }
                    .disabled(title.isEmpty || opt1.isEmpty || opt2.isEmpty)
                }
            }
        }
        .presentationDetents([.medium])
    }
}

// MARK: - Dynamic Topics Browser

@MainActor
struct PiliDynamicTopicsView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var topics: [PiliDynamicTopic] = []
    @State private var selectedTopic: PiliDynamicTopic?
    @State private var topicDynamics: [PiliDynamicItem] = []
    @State private var loading = true
    @State private var selectedDynamic: PiliDynamicItem?
    @State private var favoredTopicIDs: Set<Int> = []
    @State private var likedTopicIDs: Set<Int> = []
    @State private var toastMsg: String?

    var body: some View {
        VStack(spacing: 0) {
            if !topics.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(topics) { topic in
                            let active = selectedTopic?.id == topic.id
                            Button("# \(topic.name)") {
                                selectedTopic = topic
                                Task { await loadTopic(topic.topicID) }
                            }
                            .font(.caption.weight(active ? .semibold : .regular))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(active ? Color(red: 0.984, green: 0.447, blue: 0.6).opacity(0.15) : Color(uiColor: .secondarySystemGroupedBackground), in: Capsule())
                        }
                    }
                    .padding(10)
                }
            }

            if let cur = selectedTopic {
                let isFav = favoredTopicIDs.contains(cur.topicID)
                let isLike = likedTopicIDs.contains(cur.topicID)
                HStack(spacing: 12) {
                    Text("# \(cur.name)")
                        .font(.caption.weight(.semibold))
                        .lineLimit(1)
                    Spacer()
                    Button {
                        let next = !isFav
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.toggleFavTopic(topicID: cur.topicID, add: next)
                                if next { favoredTopicIDs.insert(cur.topicID) } else { favoredTopicIDs.remove(cur.topicID) }
                                toastMsg = next ? "已收藏话题" : "已取消收藏话题"
                            } catch { toastMsg = error.localizedDescription }
                        }
                    } label: {
                        Label(isFav ? "已收藏" : "收藏", systemImage: isFav ? "star.fill" : "star")
                            .font(.caption2)
                            .foregroundStyle(isFav ? Color.orange : Color.secondary)
                    }
                    Button {
                        let next = !isLike
                        let upMid = topicDynamics.first?.authorMid ?? 0
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.toggleLikeTopic(topicID: cur.topicID, upMid: upMid, like: next)
                                if next { likedTopicIDs.insert(cur.topicID) } else { likedTopicIDs.remove(cur.topicID) }
                                toastMsg = next ? "已点赞话题" : "已取消点赞"
                            } catch { toastMsg = error.localizedDescription }
                        }
                    } label: {
                        Label(isLike ? "已赞" : "点赞", systemImage: isLike ? "hand.thumbsup.fill" : "hand.thumbsup")
                            .font(.caption2)
                            .foregroundStyle(isLike ? Color.pink : Color.secondary)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 6)
                .overlay(alignment: .bottom) { PiliToastBanner(message: toastMsg) }
            }

            List {
                if loading && topicDynamics.isEmpty {
                    ProgressView("加载话题动态...")
                } else {
                    ForEach(topicDynamics) { item in
                        Button {
                            selectedDynamic = item
                        } label: {
                            VStack(alignment: .leading, spacing: 6) {
                                HStack {
                                    PiliRemoteImage(url: item.authorFace, cornerRadius: 12).frame(width: 24, height: 24)
                                    Text(item.authorName).font(.caption.weight(.semibold)).foregroundStyle(.primary)
                                    Spacer()
                                    Text(item.pubTime).font(.caption2).foregroundStyle(.secondary)
                                }
                                Text(item.text.isEmpty ? (item.video?.title ?? "") : item.text)
                                    .font(.subheadline)
                                    .foregroundStyle(.primary)
                                    .lineLimit(3)
                            }
                        }
                    }
                }
            }
            .listStyle(.plain)
        }
        .navigationTitle("动态话题广场")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedDynamic) { dyn in
            PiliDynamicDetailView(dynamic: dyn, store: store, workspace: workspace)
        }
        .task {
            topics = (try? await PiliPlusAPIClient.shared.fetchDynamicTopics()) ?? []
            if let first = topics.first {
                selectedTopic = first
                await loadTopic(first.topicID)
            } else {
                loading = false
            }
        }
    }

    private func loadTopic(_ id: Int) async {
        loading = true
        topicDynamics = (try? await PiliPlusAPIClient.shared.fetchTopicDynamics(topicID: id).items) ?? []
        loading = false
    }
}

// MARK: - Bilibili Messages Hub & Whisper Private Chat

@MainActor
struct PiliMessagesHubView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var unread = PiliMsgUnreadSummary()
    @State private var activeTab = 0 // 0: 私信, 1: 折叠陌生人, 2: 互动消息
    @State private var selectedKind: PiliMsgFeedKind = .reply
    @State private var feedItems: [PiliMsgFeedItem] = []
    @State private var sessions: [PiliWhisperSession] = []
    @State private var foldedSessions: [PiliWhisperSession] = []
    @State private var selectedSession: PiliWhisperSession?
    @State private var selectedLikeDetail: PiliMsgFeedItem?
    @State private var routedVideo: PiliVideoItem?
    @State private var browserURL: String?
    @State private var loading = false
    @State private var toast: String?

    var body: some View {
        VStack(spacing: 0) {
            let enabledTypes = Set(settings.snapshot.msgUnreadTypesRaw.split(separator: ",").map { $0.trimmingCharacters(in: .whitespacesAndNewlines) })
            let interactUnread = (enabledTypes.isEmpty || enabledTypes.contains("reply") ? unread.reply : 0)
                + (enabledTypes.isEmpty || enabledTypes.contains("at") ? unread.at : 0)
                + (enabledTypes.isEmpty || enabledTypes.contains("like") ? unread.like : 0)
                + (enabledTypes.isEmpty || enabledTypes.contains("sys") ? unread.sysMsg : 0)
            Picker("消息", selection: $activeTab) {
                Text("私信（\(unread.followWhisper)）").tag(0)
                Text("折叠消息（\(unread.unfollowWhisper)）").tag(1)
                Text("互动（\(interactUnread)）").tag(2)
            }
            .pickerStyle(.segmented)
            .padding(10)

            if activeTab == 0 || activeTab == 1 {
                let targetList = activeTab == 0 ? sessions : foldedSessions
                List {
                    if loading && targetList.isEmpty {
                        ProgressView("加载私信会话...")
                    } else if targetList.isEmpty {
                        Text("暂无此类私信会话").foregroundStyle(.secondary)
                    } else {
                        ForEach(targetList) { sess in
                            Button {
                                selectedSession = sess
                            } label: {
                                HStack(spacing: 10) {
                                    PiliRemoteImage(url: sess.talkerAvatar, placeholderSymbol: "person.fill", cornerRadius: 22)
                                        .frame(width: 44, height: 44)
                                    VStack(alignment: .leading, spacing: 3) {
                                        HStack {
                                            Text(sess.talkerName).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                                            if sess.isTop {
                                                Image(systemName: "pin.fill").font(.caption2).foregroundStyle(.orange)
                                            }
                                            Spacer()
                                            if sess.unreadCount > 0 {
                                                Text("\(sess.unreadCount)")
                                                    .font(.caption2.bold())
                                                    .foregroundStyle(Color.white)
                                                    .padding(.horizontal, 6)
                                                    .padding(.vertical, 2)
                                                    .background(.pink, in: Capsule())
                                            }
                                        }
                                        Text(sess.lastMessagePreview)
                                            .font(.caption)
                                            .foregroundStyle(.secondary)
                                            .lineLimit(1)
                                    }
                                }
                            }
                            .swipeActions(edge: .trailing) {
                                Button("删除", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.removeWhisperSession(talkerID: sess.talkerID, sessionType: sess.sessionType)
                                        sessions.removeAll { $0.id == sess.id }
                                    }
                                }
                                Button(sess.isTop ? "取消置顶" : "置顶") {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.setWhisperTop(talkerID: sess.talkerID, sessionType: sess.sessionType, top: !sess.isTop)
                                        await reload()
                                    }
                                }
                                .tint(.orange)
                            }
                        }
                    }
                }
                .listStyle(.plain)
            } else {
                VStack(spacing: 0) {
                    let kinds = PiliMsgFeedKind.allCases.filter { !(settings.snapshot.disableLikeMeFeed && $0 == .like) }
                    Picker("通知分类", selection: $selectedKind) {
                        ForEach(kinds) { k in
                            Text(k.rawValue).tag(k)
                        }
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal, 12)
                    .padding(.bottom, 6)
                    .onChange(of: selectedKind) { _, _ in
                        Task { await loadFeed() }
                    }

                    List(feedItems) { item in
                        feedItemRow(item)
                    }
                    .listStyle(.plain)
                }
            }
        }
        .navigationTitle("B 站消息中心")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedSession) { sess in
            PiliWhisperChatView(session: sess)
        }
        .navigationDestination(item: $selectedLikeDetail) { item in
            PiliMsgLikeDetailView(cardID: item.id, titleText: item.detailText.isEmpty ? item.title : item.detailText, store: store, workspace: workspace)
        }
        .navigationDestination(item: $routedVideo) { vid in
            PiliPlusVideoDetailView(video: vid, store: store, workspace: workspace)
        }
        .navigationDestination(item: $browserURL) { uri in
            PiliBuiltInBrowserView(urlString: uri)
        }
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack(spacing: 10) {
                    Button("清空未读") {
                        Task {
                            await PiliPlusAPIClient.shared.clearAllMessageUnread()
                            toast = "已同步清除未读数"
                            await reload()
                        }
                    }
                    .font(.caption)
                    NavigationLink("关键词屏蔽") {
                        PiliWhisperBlockKeywordsView()
                    }
                    .font(.caption)
                }
            }
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast).font(.caption).foregroundStyle(Color.white).padding(10).background(.black.opacity(0.8), in: Capsule()).padding(.bottom, 16)
            }
        }
        .task { await reload() }
    }

    private func reload() async {
        loading = true
        unread = await PiliPlusAPIClient.shared.fetchMessageUnread()
        sessions = (try? await PiliPlusAPIClient.shared.fetchWhisperSessions()) ?? []
        foldedSessions = (try? await PiliPlusAPIClient.shared.fetchUnfollowedWhisperSessions()) ?? []
        await loadFeed()
        loading = false
    }

    private func loadFeed() async {
        feedItems = (try? await PiliPlusAPIClient.shared.fetchMsgFeed(kind: selectedKind)) ?? []
    }

    @ViewBuilder
    private func feedItemRow(_ item: PiliMsgFeedItem) -> some View {
        Button {
            if item.kind == .like {
                selectedLikeDetail = item
            } else if let bvRange = item.targetURI.range(of: "BV[0-9A-Za-z]{10}", options: .regularExpression) {
                let bvid = String(item.targetURI[bvRange])
                routedVideo = PiliVideoItem(aid: 0, bvid: bvid, title: item.title, coverURL: "", authorName: "")
            } else if !item.targetURI.isEmpty {
                browserURL = item.targetURI
            }
        } label: {
            HStack(alignment: .top, spacing: 10) {
                if !item.avatarURL.isEmpty {
                    PiliRemoteImage(url: item.avatarURL, cornerRadius: 18).frame(width: 36, height: 36)
                }
                VStack(alignment: .leading, spacing: 3) {
                    Text(item.title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                    if !item.subtitle.isEmpty {
                        Text(item.subtitle).font(.caption).foregroundStyle(.secondary)
                    }
                    if !item.detailText.isEmpty {
                        Text(item.detailText).font(.caption).foregroundStyle(.primary).lineLimit(3)
                    }
                }
            }
        }
        .padding(.vertical, 2)
        .swipeActions(edge: .trailing) {
            Button("删除", role: .destructive) {
                Task {
                    guard let numID = Int64(item.id) else { return }
                    do {
                        if item.kind == .system {
                            try await PiliPlusAPIClient.shared.deleteSystemMessage(id: numID)
                        } else {
                            let tp = item.kind == .reply ? 1 : (item.kind == .at ? 2 : 0)
                            try await PiliPlusAPIClient.shared.deleteMsgFeedItem(tp: tp, id: numID)
                        }
                        feedItems.removeAll { $0.id == item.id }
                        toast = "已删除该条通知"
                    } catch { toast = error.localizedDescription }
                }
            }
            if item.kind != .system {
                Button("不再提醒") {
                    Task {
                        guard let numID = Int64(item.id) else { return }
                        do {
                            try await PiliPlusAPIClient.shared.setMsgFeedNotice(id: numID, noticeState: 1)
                            toast = "已关闭该条内容后续提醒"
                        } catch { toast = error.localizedDescription }
                    }
                }
                .tint(.orange)
            }
        }
    }
}

@MainActor
struct PiliWhisperChatView: View {
    let session: PiliWhisperSession

    @State private var messages: [PiliWhisperMessage] = []
    @State private var input = ""
    @State private var pickedPhoto: PhotosPickerItem?
    @State private var myUID: Int64 = 0
    @State private var dndEnabled: Bool
    @State private var showEmotes = false
    @State private var emotes: [PiliEmotePackage] = []
    @State private var blockKeywords: [String] = []
    @State private var toast: String?

    init(session: PiliWhisperSession) {
        self.session = session
        _dndEnabled = State(initialValue: session.isDoNotDisturb)
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollViewReader { proxy in
                let visibleMessages = messages.filter { msg in
                    !blockKeywords.contains { kw in !kw.isEmpty && msg.contentText.localizedCaseInsensitiveContains(kw) }
                }
                List(visibleMessages) { msg in
                    let isMine = msg.senderUID == myUID
                    HStack {
                        if isMine { Spacer(minLength: 48) }
                        VStack(alignment: isMine ? .trailing : .leading, spacing: 4) {
                            if !msg.cardTitle.isEmpty {
                                VStack(alignment: .leading, spacing: 4) {
                                    Text("分享内容").font(.caption2).foregroundStyle(.secondary)
                                    Text(msg.cardTitle).font(.caption.weight(.semibold))
                                }
                                .padding(10)
                                .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
                            } else if !msg.imageURL.isEmpty {
                                let imgView = PiliRemoteImage(url: msg.imageURL, cornerRadius: 10)
                                    .frame(width: 150, height: 150)
                                if PiliPlusSettingsStore.shared.snapshot.enableImgMenu {
                                    imgView.contextMenu {
                                        Button(PiliPlusSettingsStore.shared.snapshot.silentDownImg ? "静默保存图片" : "保存到相册") {
                                            Task {
                                                if let img = await PiliImageCache.shared.load(msg.imageURL) {
                                                    UIImageWriteToSavedPhotosAlbum(img, nil, nil, nil)
                                                    toast = "图片已保存到相册"
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    imgView
                                }
                            } else {
                                Text(msg.contentText)
                                    .font(.subheadline)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(isMine ? PiliPlusSettingsStore.shared.accentColor : Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12))
                                    .foregroundStyle(isMine ? Color.white : Color.primary)
                            }
                        }
                        .id(msg.id)
                        .contextMenu {
                            Button("复制文字") { UIPasteboard.general.string = msg.contentText }
                            if isMine && !msg.isRecalled {
                                Button("撤回消息", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.recallWhisperMessage(receiverID: session.talkerID, msgKey: msg.id)
                                        await reload()
                                    }
                                }
                            } else if !isMine {
                                Button("举报此消息", role: .destructive) {
                                    Task {
                                        try? await PiliPlusAPIClient.shared.reportWhisperMessage(accusedUID: session.talkerID, msgContent: msg.contentText)
                                        toast = "已提交举报"
                                    }
                                }
                            }
                        }
                        if !isMine { Spacer(minLength: 48) }
                    }
                    .listRowSeparator(.hidden)
                }
                .listStyle(.plain)
                .onChange(of: messages.count) { _, _ in
                    if let last = messages.last {
                        proxy.scrollTo(last.id, anchor: .bottom)
                    }
                }
            }

            if showEmotes && !emotes.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(emotes.prefix(3)) { pkg in
                            ForEach(pkg.emotes.prefix(16)) { em in
                                Button {
                                    input.append(em.text)
                                } label: {
                                    PiliRemoteImage(url: em.url, cornerRadius: 4).frame(width: 26, height: 26)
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

            HStack(spacing: 8) {
                Button {
                    withAnimation { showEmotes.toggle() }
                    if emotes.isEmpty {
                        Task { emotes = await PiliPlusAPIClient.shared.fetchEmotePanel(business: "reply") }
                    }
                } label: {
                    Image(systemName: "face.smiling")
                        .font(.title3)
                        .foregroundStyle(showEmotes ? PiliPlusSettingsStore.shared.accentColor : .secondary)
                }
                PhotosPicker(selection: $pickedPhoto, matching: .images) {
                    Image(systemName: "photo")
                        .font(.title3)
                        .foregroundStyle(.secondary)
                }
                .onChange(of: pickedPhoto) { _, item in
                    Task {
                        guard let raw = try? await item?.loadTransferable(type: Data.self),
                              let ui = UIImage(data: raw),
                              let jpg = ui.jpegData(compressionQuality: 0.85) else { return }
                        do {
                            try await PiliPlusAPIClient.shared.uploadAndSendWhisperImage(receiverID: session.talkerID, imageData: jpg)
                            pickedPhoto = nil
                            await reload()
                        } catch { toast = error.localizedDescription }
                    }
                }
                TextField("发送私信...", text: $input)
                    .textFieldStyle(.roundedBorder)
                Button("发送") {
                    Task { await send() }
                }
                .buttonStyle(.borderedProminent)
                .tint(Color(red: 0.984, green: 0.447, blue: 0.6))
                .disabled(input.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(.ultraThinMaterial)
        }
        .navigationTitle(session.talkerName)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                Toggle("免打扰", isOn: $dndEnabled)
                    .toggleStyle(.button)
                    .font(.caption)
                    .onChange(of: dndEnabled) { _, val in
                        Task {
                            try? await PiliPlusAPIClient.shared.setWhisperDND(uid: session.talkerID, dnd: val)
                            toast = val ? "已开启免打扰" : "已关闭免打扰"
                        }
                    }
                NavigationLink {
                    PiliWhisperSettingsView(session: session)
                } label: {
                    Image(systemName: "gearshape")
                }
            }
        }
        .overlay(alignment: .bottom) {
            if let toast {
                Text(toast).font(.caption).foregroundStyle(Color.white).padding(8).background(.black.opacity(0.8), in: Capsule()).padding(.bottom, 54)
            }
        }
        .task {
            blockKeywords = await PiliPlusAPIClient.shared.fetchWhisperBlockKeywords()
            await reload()
        }
    }

    private func reload() async {
        myUID = Int64(await PiliPlusAPIClient.shared.currentCredentials().dedeUserID) ?? 0
        messages = (try? await PiliPlusAPIClient.shared.fetchWhisperMessages(talkerID: session.talkerID, sessionType: session.sessionType)) ?? []
        if let lastID = messages.last?.id {
            await PiliPlusAPIClient.shared.ackWhisperSession(talkerID: session.talkerID, sessionType: session.sessionType, ackSeq: lastID)
        }
    }

    private func send() async {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        guard let data = try? JSONSerialization.data(withJSONObject: ["content": text]),
              let jsonStr = String(data: data, encoding: .utf8) else { return }
        do {
            try await PiliPlusAPIClient.shared.sendWhisperMessage(receiverID: session.talkerID, msgType: 1, contentJSONString: jsonStr)
            input = ""
            await reload()
        } catch {
            toast = error.localizedDescription
        }
    }
}
