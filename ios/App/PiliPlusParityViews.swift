import CoreImage
import PhotosUI
import SwiftUI
import UIKit
import WebKit

// MARK: - 1. Search Trending Rank View

@MainActor
struct PiliSearchTrendingView: View {
    var onSelectKeyword: (String) -> Void

    @State private var items: [PiliSearchHotItem] = []
    @State private var loading = true
    @State private var error: String?
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        List {
            if loading {
                ProgressView("加载热搜榜单...")
                    .frame(maxWidth: .infinity, alignment: .center)
            } else if let error {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(.red)
            } else {
                ForEach(Array(items.enumerated()), id: \.element.id) { idx, item in
                    Button {
                        onSelectKeyword(item.keyword)
                    } label: {
                        HStack(spacing: 10) {
                            Text("\(idx + 1)")
                                .font(.caption.weight(.bold).monospacedDigit())
                                .foregroundStyle(idx < 3 ? settings.accentColor : .secondary)
                                .frame(width: 24, alignment: .leading)
                            Text(item.showName)
                                .font(.subheadline)
                                .foregroundStyle(.primary)
                            Spacer()
                            if let icon = item.iconURL, !icon.isEmpty {
                                PiliRemoteImage(url: icon, placeholderSymbol: "flame.fill", cornerRadius: 4)
                                    .frame(width: 18, height: 18)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("全站热搜榜")
        .navigationBarTitleDisplayMode(.inline)
        .task { await reload() }
        .refreshable { await reload() }
    }

    private func reload() async {
        loading = true
        error = nil
        do {
            items = try await PiliPlusAPIClient.shared.fetchSearchTrending()
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }
}

// MARK: - 2. Bangumi / Guochuang Timeline View

@MainActor
struct PiliBangumiTimelineView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var selectedType = 1 // 1: 番剧, 4: 国创
    @State private var days: [PiliTimelineDay] = []
    @State private var loading = true
    @State private var error: String?
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        VStack(spacing: 0) {
            Picker("分区", selection: $selectedType) {
                Text("番剧时间表").tag(1)
                Text("国创时间表").tag(4)
            }
            .pickerStyle(.segmented)
            .padding()
            .onChange(of: selectedType) { _, _ in
                Task { await reload() }
            }

            if loading {
                Spacer()
                ProgressView("加载新番时间表...")
                Spacer()
            } else if let error {
                Spacer()
                Text(error).font(.caption).foregroundStyle(.red).padding()
                Spacer()
            } else {
                List {
                    ForEach(days) { day in
                        Section(header: HStack {
                            Text(day.date.isEmpty ? "周\(day.dayOfWeek)" : "\(day.date) · 周\(day.dayOfWeek)")
                                .fontWeight(.semibold)
                            if day.isToday {
                                Text("今天")
                                    .font(.caption2.weight(.bold))
                                    .foregroundStyle(.white)
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(settings.accentColor, in: Capsule())
                            }
                        }) {
                            if day.episodes.isEmpty {
                                Text("当日暂无更新")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            } else {
                                ForEach(day.episodes) { ep in
                                    NavigationLink {
                                        PiliPGCDetailView(seasonID: ep.seasonId, store: store, workspace: workspace)
                                    } label: {
                                        HStack(spacing: 10) {
                                            PiliRemoteImage(url: ep.coverURL, placeholderSymbol: "tv", cornerRadius: 8)
                                                .frame(width: 64, height: 84)
                                            VStack(alignment: .leading, spacing: 4) {
                                                Text(ep.title)
                                                    .font(.subheadline.weight(.medium))
                                                    .lineLimit(2)
                                                if !ep.newEpDesc.isEmpty {
                                                    Text(ep.newEpDesc)
                                                        .font(.caption)
                                                        .foregroundStyle(settings.accentColor)
                                                }
                                                if !ep.badge.isEmpty {
                                                    Text(ep.badge)
                                                        .font(.caption2)
                                                        .foregroundStyle(.secondary)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("追番时间表")
        .navigationBarTitleDisplayMode(.inline)
        .task { await reload() }
    }

    private func reload() async {
        loading = true
        error = nil
        do {
            days = try await PiliPlusAPIClient.shared.fetchPGCTimeline(types: selectedType)
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }
}

// MARK: - 3. Batch Multi-Page Download Sheet

@MainActor
struct PiliBatchDownloadSheet: View {
    let video: PiliVideoItem
    let pages: [PiliVideoPage]
    let quality: Int

    @State private var selectedCIDs: Set<Int> = []
    @State private var settings = PiliPlusSettingsStore.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("选择分P（共 \(pages.count) P） · 默认画质 \(quality)P") {
                    ForEach(pages) { page in
                        let checked = selectedCIDs.contains(page.cid)
                        Button {
                            if checked {
                                selectedCIDs.remove(page.cid)
                            } else {
                                selectedCIDs.insert(page.cid)
                            }
                        } label: {
                            HStack(spacing: 10) {
                                Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                                    .foregroundStyle(checked ? settings.accentColor : .secondary)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("P\(page.page) · \(page.part.isEmpty ? video.title : page.part)")
                                        .font(.subheadline)
                                        .foregroundStyle(.primary)
                                        .lineLimit(2)
                                    Text(PiliFormat.duration(page.duration))
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                            }
                        }
                    }
                }
            }
            .navigationTitle("批量离线缓存")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .topBarLeading) {
                    Button(selectedCIDs.count == pages.count ? "全不选" : "全选") {
                        if selectedCIDs.count == pages.count {
                            selectedCIDs.removeAll()
                        } else {
                            selectedCIDs = Set(pages.map(\.cid))
                        }
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("缓存(\(selectedCIDs.count))") {
                        for page in pages where selectedCIDs.contains(page.cid) {
                            PiliDownloadManager.shared.enqueue(video: video, cid: page.cid, quality: quality)
                        }
                        dismiss()
                    }
                    .disabled(selectedCIDs.isEmpty)
                }
            }
            .onAppear {
                if selectedCIDs.isEmpty {
                    selectedCIDs = Set(pages.map(\.cid))
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

// MARK: - 4. Public / External Favorite Folder Detail View

@MainActor
struct PiliPublicFavDetailView: View {
    let folder: PiliFavFolder
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var videos: [PiliVideoItem] = []
    @State private var isCollected = false
    @State private var loading = true
    @State private var message: String?

    var body: some View {
        List {
            Section {
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(folder.title).font(.headline)
                        Text("共 \(folder.mediaCount) 个内容")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    Spacer()
                    Button(isCollected ? "取消订阅收藏夹" : "订阅此收藏夹") {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.favOrUnfavExternalFolder(mediaID: folder.mediaId, fav: !isCollected)
                                isCollected.toggle()
                                message = isCollected ? "已订阅该收藏夹" : "已取消订阅"
                            } catch {
                                message = error.localizedDescription
                            }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                }
                if let message {
                    Text(message).font(.caption).foregroundStyle(.secondary)
                }
            }

            Section("收藏内容") {
                if loading {
                    ProgressView("加载中...")
                } else if videos.isEmpty {
                    Text("收藏夹暂无公开视频").font(.caption).foregroundStyle(.secondary)
                } else {
                    ForEach(videos) { v in
                        NavigationLink {
                            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: v.coverURL, placeholderSymbol: "play.rectangle", cornerRadius: 8)
                                    .frame(width: 112, height: 64)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(v.title).font(.subheadline).lineLimit(2)
                                    Text(v.authorName).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle(folder.title)
        .navigationBarTitleDisplayMode(.inline)
        .task { await reload() }
    }

    private func reload() async {
        loading = true
        videos = (try? await PiliPlusAPIClient.shared.fetchFavFolderVideos(mediaId: folder.mediaId, page: 1)) ?? []
        loading = false
    }
}

// MARK: - 5. Upower Charging Rank View

@MainActor
struct PiliUpowerRankView: View {
    let upMid: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var users: [PiliUpowerRankUser] = []
    @State private var loading = true
    @State private var error: String?
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        List {
            if loading {
                ProgressView("加载充电榜...")
            } else if let error {
                Text(error).font(.caption).foregroundStyle(.red)
            } else if users.isEmpty {
                Text("暂无本月充电成员数据").font(.caption).foregroundStyle(.secondary)
            } else {
                ForEach(users) { user in
                    NavigationLink {
                        PiliPlusFullUserSpaceView(mid: user.uid, store: store, workspace: workspace)
                    } label: {
                        HStack(spacing: 10) {
                            Text("#\(user.rank)")
                                .font(.caption.weight(.bold).monospacedDigit())
                                .foregroundStyle(user.rank <= 3 ? settings.accentColor : .secondary)
                                .frame(width: 30, alignment: .leading)
                            PiliRemoteImage(url: user.avatar, placeholderSymbol: "person.circle", cornerRadius: 18)
                                .frame(width: 36, height: 36)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(user.nickname).font(.subheadline.weight(.medium))
                                if !user.dayDesc.isEmpty {
                                    Text(user.dayDesc).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("TA 的充电榜")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            loading = true
            do {
                users = try await PiliPlusAPIClient.shared.fetchUpowerRank(upMid: upMid)
            } catch {
                self.error = error.localizedDescription
            }
            loading = false
        }
    }
}

// MARK: - 6. Common Following / Followed UP View

@MainActor
struct PiliCommonFollowsView: View {
    let targetMid: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var tab = 0 // 0: 共同关注, 1: 共同粉丝关注的UP/关注UP列表
    @State private var sameList: [PiliRelationUser] = []
    @State private var upList: [PiliRelationUser] = []
    @State private var loading = true

    var body: some View {
        VStack(spacing: 0) {
            Picker("类型", selection: $tab) {
                Text("共同关注 (\(sameList.count))").tag(0)
                Text("关注的 UP (\(upList.count))").tag(1)
            }
            .pickerStyle(.segmented)
            .padding()

            let shown = tab == 0 ? sameList : upList
            if loading {
                Spacer()
                ProgressView("加载关注列表...")
                Spacer()
            } else if shown.isEmpty {
                Spacer()
                Text("暂无数据（需登录或对方未公开）")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Spacer()
            } else {
                List(shown) { user in
                    NavigationLink {
                        PiliPlusFullUserSpaceView(mid: user.mid, store: store, workspace: workspace)
                    } label: {
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: user.face, placeholderSymbol: "person.circle", cornerRadius: 20)
                                .frame(width: 40, height: 40)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(user.uname).font(.subheadline.weight(.medium))
                                if !user.sign.isEmpty {
                                    Text(user.sign).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("共同关注与关注明细")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            loading = true
            sameList = (try? await PiliPlusAPIClient.shared.fetchSameFollowing(mid: targetMid)) ?? []
            upList = (try? await PiliPlusAPIClient.shared.fetchFollowedUp(mid: targetMid)) ?? []
            loading = false
        }
    }
}

// MARK: - 7. Dynamic Reactions (Likes / Reposts) Sheet

@MainActor
struct PiliDynamicReactionsSheet: View {
    let dynID: String
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var users: [PiliDynamicReactionUser] = []
    @State private var loading = true
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if loading {
                    ProgressView("加载点赞与转发详情...")
                } else if users.isEmpty {
                    Text("暂无公开互动明细").font(.caption).foregroundStyle(.secondary)
                } else {
                    ForEach(users) { u in
                        NavigationLink {
                            PiliPlusFullUserSpaceView(mid: u.mid, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: u.face, placeholderSymbol: "person.circle", cornerRadius: 18)
                                    .frame(width: 36, height: 36)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(u.name).font(.subheadline.weight(.medium))
                                    Text(u.actionDesc).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("动态互动列表")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
            }
            .task {
                loading = true
                users = (try? await PiliPlusAPIClient.shared.fetchDynamicReactions(dynID: dynID)) ?? []
                loading = false
            }
        }
        .presentationDetents([.medium, .large])
    }
}

// MARK: - 8. Message Like Detail Users View

@MainActor
struct PiliMsgLikeDetailView: View {
    let cardID: String
    let titleText: String
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var users: [PiliMsgLikeDetailUser] = []
    @State private var loading = true

    var body: some View {
        List {
            if !titleText.isEmpty {
                Section("原文内容") {
                    Text(titleText).font(.caption).foregroundStyle(.secondary)
                }
            }
            Section("点赞用户") {
                if loading {
                    ProgressView("加载中...")
                } else if users.isEmpty {
                    Text("暂无点赞用户详情").font(.caption).foregroundStyle(.secondary)
                } else {
                    ForEach(users) { user in
                        NavigationLink {
                            PiliPlusFullUserSpaceView(mid: user.mid, store: store, workspace: workspace)
                        } label: {
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: user.avatar, placeholderSymbol: "person.circle", cornerRadius: 18)
                                    .frame(width: 36, height: 36)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(user.nickname).font(.subheadline.weight(.medium))
                                    if user.likeTime > 0 {
                                        Text(Date(timeIntervalSince1970: user.likeTime), style: .relative)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("收到的赞详情")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            loading = true
            users = (try? await PiliPlusAPIClient.shared.fetchMsgLikeDetail(cardID: cardID)) ?? []
            loading = false
        }
    }
}

// MARK: - 9. Whisper Chat Settings View

@MainActor
struct PiliWhisperSettingsView: View {
    @State var session: PiliWhisperSession
    var onUpdated: ((PiliWhisperSession) -> Void)?

    @State private var loadingAction = false
    @State private var imPageTitle = "B 站全局私信权限（gRPC）"
    @State private var imEntries: [PiliImSettingEntry] = []
    @State private var statusMessage: String?

    var body: some View {
        Form {
            Section("会话设置") {
                Toggle("置顶聊天", isOn: Binding(
                    get: { session.isTop },
                    set: { val in
                        loadingAction = true
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.setWhisperTop(talkerID: session.talkerID, sessionType: session.sessionType, top: val)
                                session.isTop = val
                                onUpdated?(session)
                                statusMessage = val ? "已置顶该会话" : "已取消置顶"
                            } catch {
                                statusMessage = error.localizedDescription
                            }
                            loadingAction = false
                        }
                    }
                ))
                Toggle("消息免打扰", isOn: Binding(
                    get: { session.isDoNotDisturb },
                    set: { val in
                        loadingAction = true
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.setWhisperDND(uid: session.talkerID, dnd: val)
                                session.isDoNotDisturb = val
                                onUpdated?(session)
                                statusMessage = val ? "已开启免打扰" : "已关闭免打扰"
                            } catch {
                                statusMessage = error.localizedDescription
                            }
                            loadingAction = false
                        }
                    }
                ))
            }

            Section("屏蔽与安全") {
                NavigationLink("私信关键词屏蔽管理") {
                    PiliWhisperBlockKeywordsView()
                }
                Button("屏蔽并拉黑对方", role: .destructive) {
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.modifyBlacklist(mid: Int(session.talkerID), block: true)
                            statusMessage = "已将该用户加入黑名单"
                        } catch {
                            statusMessage = error.localizedDescription
                        }
                    }
                }
                Button("举报不良骚扰会话", role: .destructive) {
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.reportWhisperMessage(
                                accusedUID: session.talkerID,
                                msgContent: session.lastMessagePreview
                            )
                            statusMessage = "已提交私信举报"
                        } catch {
                            statusMessage = error.localizedDescription
                        }
                    }
                }
            }

            Section(imPageTitle) {
                if imEntries.isEmpty {
                    ProgressView("加载 gRPC 私信设置...")
                } else {
                    ForEach($imEntries) { $entry in
                        if entry.isReadOnlyText {
                            Text(entry.title)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        } else {
                            Toggle(isOn: Binding(
                                get: { entry.switchOn },
                                set: { next in
                                    entry.switchOn = next
                                    let key = entry.key
                                    Task {
                                        await PiliPlusAPIClient.shared.updateImSetting(key: key, switchOn: next)
                                    }
                                }
                            )) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(entry.title)
                                    if !entry.subtitle.isEmpty {
                                        Text(entry.subtitle)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if loadingAction {
                ProgressView("同步设置中...")
            }
            if let statusMessage {
                Text(statusMessage).font(.caption).foregroundStyle(.secondary)
            }
        }
        .navigationTitle("私信会话设置")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            let result = await PiliPlusAPIClient.shared.fetchImSettingEntries(type: 0)
            imPageTitle = result.pageTitle
            imEntries = result.entries
        }
    }
}

// MARK: - 10. Whisper Block Keywords View

@MainActor
struct PiliWhisperBlockKeywordsView: View {
    @State private var keywords: [String] = []
    @State private var listLimit = 20
    @State private var charLimit = 20
    @State private var limitText = ""
    @State private var newKeyword = ""
    @State private var loading = true

    var body: some View {
        List {
            Section("添加屏蔽关键词（单条最多 \(charLimit) 字）") {
                HStack {
                    TextField("输入私信屏蔽词", text: $newKeyword)
                    Button("添加") {
                        let kw = String(newKeyword.trimmingCharacters(in: .whitespacesAndNewlines).prefix(charLimit))
                        guard !kw.isEmpty else { return }
                        newKeyword = ""
                        Task {
                            await PiliPlusAPIClient.shared.addWhisperBlockKeyword(kw)
                            let res = await PiliPlusAPIClient.shared.fetchWhisperBlockDetails()
                            keywords = res.items
                            listLimit = res.listLimit
                            charLimit = res.charLimit
                            limitText = res.listLimitText
                        }
                    }
                }
                if !limitText.isEmpty {
                    Text(limitText).font(.caption2).foregroundStyle(.secondary)
                }
            }

            Section("已屏蔽词 (\(keywords.count)/\(listLimit))") {
                if loading {
                    ProgressView("读取屏蔽列表...")
                } else if keywords.isEmpty {
                    Text("暂无屏蔽词").font(.caption).foregroundStyle(.secondary)
                } else {
                    ForEach(keywords, id: \.self) { kw in
                        Text(kw)
                    }
                    .onDelete { offsets in
                        let targets = offsets.map { keywords[$0] }
                        Task {
                            for target in targets {
                                await PiliPlusAPIClient.shared.deleteWhisperBlockKeyword(target)
                            }
                            let res = await PiliPlusAPIClient.shared.fetchWhisperBlockDetails()
                            keywords = res.items
                        }
                    }
                }
            }
        }
        .navigationTitle("私信关键词屏蔽")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            loading = true
            let res = await PiliPlusAPIClient.shared.fetchWhisperBlockDetails()
            keywords = res.items
            listLimit = res.listLimit
            charLimit = res.charLimit
            limitText = res.listLimitText
            loading = false
        }
    }
}

// MARK: - 11. Reply Dialog Sheet (楼中楼对话串)

@MainActor
struct PiliReplyDialogSheet: View {
    let oid: Int64
    let replyType: Int
    let rootRPID: Int64
    let targetRPID: Int64

    @State private var items: [PiliReplyItem] = []
    @State private var loading = true
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if loading {
                    ProgressView("加载对话流...")
                } else if items.isEmpty {
                    Text("暂无对话记录").font(.caption).foregroundStyle(.secondary)
                } else {
                    ForEach(items) { reply in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(spacing: 8) {
                                PiliRemoteImage(url: reply.avatar, placeholderSymbol: "person.circle", cornerRadius: 14)
                                    .frame(width: 28, height: 28)
                                Text(reply.uname)
                                    .font(.caption.weight(.semibold))
                                Spacer()
                                if !reply.location.isEmpty {
                                    Text(reply.location).font(.caption2).foregroundStyle(.secondary)
                                }
                            }
                            Text(reply.message)
                                .font(.subheadline)
                            HStack(spacing: 12) {
                                Label("\(reply.likeCount)", systemImage: reply.liked ? "hand.thumbsup.fill" : "hand.thumbsup")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                if reply.ctime > 0 {
                                    Text(Date(timeIntervalSince1970: reply.ctime), style: .relative)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle("查看对话")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
            }
            .task {
                loading = true
                items = (try? await PiliPlusAPIClient.shared.fetchReplyDialog(oid: oid, type: replyType, root: rootRPID, rpid: targetRPID)) ?? []
                loading = false
            }
        }
        .presentationDetents([.medium, .large])
    }
}

// MARK: - 12. Comment Image Lightbox (Zoom & Share)

@MainActor
struct PiliCommentImageLightbox: View {
    let urls: [String]
    @State var currentIndex: Int = 0

    @State private var scale: CGFloat = 1.0
    @State private var loadedImages: [Int: UIImage] = [:]
    @State private var shareFileURL: URL?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ZStack {
                Color.black.ignoresSafeArea()
                TabView(selection: $currentIndex) {
                    ForEach(Array(urls.enumerated()), id: \.offset) { idx, rawURL in
                        ZStack {
                            if let img = loadedImages[idx] {
                                Image(uiImage: img)
                                    .resizable()
                                    .scaledToFit()
                                    .scaleEffect(scale)
                                    .gesture(
                                        MagnificationGesture()
                                            .onChanged { v in scale = max(1.0, min(4.0, v)) }
                                            .onEnded { _ in if scale < 1.05 { scale = 1.0 } }
                                    )
                                    .onTapGesture(count: 2) {
                                        withAnimation(.spring()) {
                                            scale = scale > 1.2 ? 1.0 : 2.2
                                        }
                                    }
                            } else {
                                ProgressView().tint(.white)
                            }
                        }
                        .tag(idx)
                        .task(id: rawURL) {
                            if loadedImages[idx] == nil, let fetched = await PiliImageCache.shared.load(rawURL) {
                                loadedImages[idx] = fetched
                            }
                        }
                    }
                }
                .tabViewStyle(.page(indexDisplayMode: urls.count > 1 ? .automatic : .never))
            }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { dismiss() }.foregroundStyle(.white)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    if let img = loadedImages[currentIndex] {
                        Button {
                            if let data = img.pngData() {
                                Self.cleanupCommentShareTempFile(shareFileURL)
                                let url = FileManager.default.temporaryDirectory
                                    .appendingPathComponent("pili_comment_\(currentIndex)_\(UUID().uuidString.prefix(6)).png")
                                try? data.write(to: url, options: .atomic)
                                shareFileURL = url
                            }
                        } label: {
                            Image(systemName: "square.and.arrow.up")
                                .foregroundStyle(.white)
                        }
                    }
                }
            }
            .sheet(item: Binding(
                get: { shareFileURL.map { PiliIdentifiedURL(url: $0) } },
                set: {
                    if $0 == nil {
                        let finishedURL = shareFileURL
                        shareFileURL = nil
                        Self.cleanupCommentShareTempFile(finishedURL)
                    }
                }
            )) { item in
                PiliActivityShareSheet(items: [item.url])
            }
            .onDisappear {
                if let remaining = shareFileURL {
                    shareFileURL = nil
                    Self.cleanupCommentShareTempFile(remaining)
                }
            }
        }
    }

    private static func cleanupCommentShareTempFile(_ url: URL?) {
        guard let url, url.isFileURL else { return }
        let fm = FileManager.default
        let tmpRoot = fm.temporaryDirectory.standardizedFileURL.resolvingSymlinksInPath().path
        let targetPath = url.standardizedFileURL.resolvingSymlinksInPath().path
        let prefix = tmpRoot.hasSuffix("/") ? tmpRoot : (tmpRoot + "/")
        guard targetPath.hasPrefix(prefix),
              url.lastPathComponent.hasPrefix("pili_comment_") else { return }
        try? fm.removeItem(atPath: targetPath)
    }
}

// MARK: - 13. CDN Speed Benchmark & Selector View

@MainActor
struct PiliCDNSpeedTestView: View {
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var testing = false
    @State private var results: [PiliCDNTestResult] = [
        PiliCDNTestResult(name: "默认官方线路", host: "", statusText: "不重写 CDN 域名"),
        PiliCDNTestResult(name: "腾讯云 upos-sz-mirrorcos", host: "upos-sz-mirrorcos.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "腾讯云国际 mirrorcosov", host: "upos-sz-mirrorcosov.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "阿里云 mirrorali", host: "upos-sz-mirrorali.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "阿里云国际 mirroralio1", host: "upos-sz-mirroralio1.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "华为云 mirrorhw", host: "upos-sz-mirrorhw.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "百度云 mirrorbos", host: "upos-sz-mirrorbos.bilivideo.com", statusText: "待测速"),
        PiliCDNTestResult(name: "Akamai 海外", host: "upos-hz-mirrorakam.akamaized.net", statusText: "待测速"),
    ]

    var body: some View {
        List {
            Section("当前生效视频 CDN") {
                HStack {
                    Text("点播视频 CDN")
                    Spacer()
                    Text(settings.snapshot.preferredCDN.isEmpty ? "自动默认" : settings.snapshot.preferredCDN)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                HStack {
                    Text("直播流 CDN 节点")
                    Spacer()
                    Text(settings.snapshot.livePreferredCDN.isEmpty ? "自动默认" : settings.snapshot.livePreferredCDN)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                Button {
                    Task { await runAllTests() }
                } label: {
                    HStack {
                        Text(testing ? "测速中..." : "一键测速所有节点")
                        Spacer()
                        if testing { ProgressView() }
                    }
                }
                .disabled(testing)
            }

            Section("点击节点设为优选 CDN") {
                ForEach(results) { item in
                    Button {
                        settings.snapshot.preferredCDN = item.host
                        if !item.host.isEmpty {
                            settings.snapshot.livePreferredCDN = item.host
                        }
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.name)
                                    .font(.subheadline)
                                    .foregroundStyle(.primary)
                                if !item.host.isEmpty {
                                    Text(item.host)
                                        .font(.caption2)
                                        .foregroundStyle(.secondary)
                                }
                            }
                            Spacer()
                            VStack(alignment: .trailing, spacing: 2) {
                                Text(item.statusText)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                if settings.snapshot.preferredCDN == item.host {
                                    Image(systemName: "checkmark.circle.fill")
                                        .foregroundStyle(settings.accentColor)
                                }
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("CDN 测速与切换")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func runAllTests() async {
        testing = true
        for idx in results.indices {
            let host = results[idx].host
            if host.isEmpty {
                results[idx].statusText = "使用官方下发地址"
                continue
            }
            results[idx].statusText = "测试中..."
            let res = await PiliPlusAPIClient.shared.measureCDNSpeed(host: host)
            results[idx].speedMBps = res.speedMBps
            results[idx].latencyMs = res.latencyMs
            if let ms = res.latencyMs, let mbps = res.speedMBps {
                results[idx].statusText = String(format: "%dms · %.2f MB/s", ms, mbps)
            } else {
                results[idx].statusText = "不可达 / 超时"
            }
        }
        testing = false
    }
}

// MARK: - 14. Custom Playback Speed Editor View

@MainActor
struct PiliPlaybackSpeedEditorView: View {
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var newRateText = ""

    var body: some View {
        Form {
            Section("长按倍速") {
                HStack {
                    Text("长按快进倍率")
                    Spacer()
                    Stepper(
                        String(format: "%.2gx", settings.snapshot.longPressRate),
                        value: $settings.snapshot.longPressRate,
                        in: 1.5...4.0,
                        step: 0.25
                    )
                }
            }

            Section("添加自定义倍速预设（0.25x - 4.0x）") {
                HStack {
                    TextField("例如 1.75 或 2.5", text: $newRateText)
                        .keyboardType(.decimalPad)
                    Button("添加") {
                        if let val = Float(newRateText), val >= 0.25, val <= 4.0 {
                            let rounded = (val * 100).rounded() / 100
                            if !settings.snapshot.customPlaybackRates.contains(where: { abs($0 - rounded) < 0.01 }) {
                                settings.snapshot.customPlaybackRates.append(rounded)
                                settings.snapshot.customPlaybackRates.sort()
                            }
                            newRateText = ""
                        }
                    }
                }
            }

            Section("当前倍速选项") {
                ForEach(settings.snapshot.customPlaybackRates.sorted(by: >), id: \.self) { rate in
                    Text(String(format: "%.2gx", rate))
                }
                .onDelete { offsets in
                    let sorted = settings.snapshot.customPlaybackRates.sorted(by: >)
                    let removeTargets = offsets.map { sorted[$0] }
                    settings.snapshot.customPlaybackRates.removeAll { r in
                        removeTargets.contains(where: { abs($0 - r) < 0.01 })
                    }
                }
                Button("恢复默认倍速列表") {
                    settings.snapshot.customPlaybackRates = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0]
                }
            }
        }
        .navigationTitle("播放倍速管理")
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - 15. Appearance, Theme, Font Scale & Tab Order View

@MainActor
struct PiliAppearanceThemeView: View {
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        Form {
            Section("主题强调色") {
                ForEach(PiliAccentTheme.allCases) { theme in
                    Button {
                        settings.snapshot.accentThemeRaw = theme.rawValue
                    } label: {
                        HStack(spacing: 12) {
                            Circle()
                                .fill(theme.color)
                                .frame(width: 22, height: 22)
                            Text(theme.title)
                                .foregroundStyle(.primary)
                            Spacer()
                            if settings.snapshot.accentThemeRaw == theme.rawValue {
                                Image(systemName: "checkmark")
                                    .foregroundStyle(theme.color)
                            }
                        }
                    }
                }
            }

            Section("暗黑与显示") {
                Picker("应用外观模式", selection: $settings.snapshot.themeModeRaw) {
                    Text("跟随系统").tag("system")
                    Text("浅色").tag("light")
                    Text("深色").tag("dark")
                }
                Toggle("AMOLED 纯黑深色背景", isOn: $settings.snapshot.pureBlackDarkMode)
                Toggle("降低高亮色饱和度 (Reduce Lux)", isOn: $settings.snapshot.reduceLuxColor)
                HStack {
                    Text("深色模式图片压暗")
                    Spacer()
                    Text("\(Int(settings.snapshot.darkImageDimOpacity * 100))%")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                Slider(value: $settings.snapshot.darkImageDimOpacity, in: 0...0.45, step: 0.05)

                HStack {
                    Text("全局字体缩放")
                    Spacer()
                    Text(String(format: "%.2fx", settings.snapshot.appFontScale))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                Slider(value: $settings.snapshot.appFontScale, in: 0.85...1.3, step: 0.05)

                Picker("全局字重", selection: $settings.snapshot.appFontWeightRaw) {
                    Text("常规").tag("regular")
                    Text("中等").tag("medium")
                    Text("半粗").tag("semibold")
                }
                TextField("自定义字体家族（留空使用系统字体）", text: $settings.snapshot.appFontFamily)
                    .textInputAutocapitalization(.never)
                Toggle("触感震动反馈", isOn: $settings.snapshot.hapticFeedbackEnabled)
                HStack {
                    Text("轻提示弹窗透明度：\(Int(settings.snapshot.toastOpacity * 100))%")
                        .font(.caption)
                    Slider(value: $settings.snapshot.toastOpacity, in: 0.35...1.0, step: 0.05)
                }
            }

            Section("导航栏与卡片布局") {
                Toggle("悬浮底部导航栏", isOn: $settings.snapshot.floatingNavBar)
                Toggle("滚动隐藏顶部导航栏", isOn: $settings.snapshot.hideTopBar)
                Toggle("滚动隐藏底部栏", isOn: $settings.snapshot.hideBottomBar)
                Picker("导航栏隐藏方式", selection: $settings.snapshot.barHideTypeRaw) {
                    Text("瞬时隐藏").tag("instant")
                    Text("随滑动渐隐").tag("sync")
                }
                Stepper("推荐双列卡片参考宽：\(Int(settings.snapshot.recommendCardWidth))pt", value: $settings.snapshot.recommendCardWidth, in: 140...280, step: 10)
                Stepper("列表小卡片参考宽：\(Int(settings.snapshot.smallCardWidth))pt", value: $settings.snapshot.smallCardWidth, in: 140...280, step: 10)
                TextField("首页 Tab 顺序（逗号分隔）", text: $settings.snapshot.tabBarOrderRaw)
                TextField("顶层分栏顺序（逗号分隔）", text: $settings.snapshot.navBarOrderRaw)
            }

            Section("首页顶部分栏排序") {
                let order = settings.snapshot.homeCategoryOrder
                ForEach(order, id: \.self) { raw in
                    HStack {
                        Text(raw)
                        Spacer()
                        Image(systemName: "line.3.horizontal")
                            .foregroundStyle(.secondary)
                    }
                }
                .onMove { from, to in
                    settings.snapshot.homeCategoryOrder.move(fromOffsets: from, toOffset: to)
                }
                Button("恢复默认分栏顺序") {
                    settings.snapshot.homeCategoryOrder = PiliFeedCategory.allCases.map(\.rawValue)
                }
            }
        }
        .navigationTitle("主题外观与首页排序")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { EditButton() }
    }
}

// MARK: - 16. Rich Text (Timestamps, BV Links, URLs, Inline Emotes)

@MainActor
struct PiliRichTextView: View {
    let text: String
    var emoteMap: [String: String] = [:]
    var lineLimit: Int? = nil
    var onSeekSeconds: ((Double) -> Void)? = nil
    var onOpenBVID: ((String) -> Void)? = nil
    var onOpenURL: ((URL) -> Void)? = nil

    var body: some View {
        let matchedEmotes = emoteMap.filter { text.contains($0.key) }
        VStack(alignment: .leading, spacing: 4) {
            Text(buildAttributedText())
                .lineLimit(lineLimit)
                .fixedSize(horizontal: false, vertical: true)
                .environment(\.openURL, OpenURLAction { url in
                    if url.scheme == "pilisec", let sec = Double(url.host ?? url.lastPathComponent) {
                        onSeekSeconds?(sec)
                        return .handled
                    }
                    if url.scheme == "pilibv", let bvid = url.host ?? url.lastPathComponent.nilIfEmpty {
                        onOpenBVID?(bvid)
                        return .handled
                    }
                    if let onOpenURL {
                        onOpenURL(url)
                        return .handled
                    }
                    return .systemAction
                })

            if !matchedEmotes.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(matchedEmotes.sorted(by: { $0.key < $1.key }), id: \.key) { key, url in
                            HStack(spacing: 3) {
                                PiliRemoteImage(url: url, cornerRadius: 4)
                                    .frame(width: 20, height: 20)
                                Text(key)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.horizontal, 5)
                            .padding(.vertical, 2)
                            .background(Color(uiColor: .secondarySystemFill), in: Capsule())
                        }
                    }
                }
            }
        }
    }

    private func buildAttributedText() -> AttributedString {
        var attr = AttributedString(text)
        // Highlight timestamps e.g. 02:35 or 1:02:35
        if let re = try? NSRegularExpression(pattern: #"\b(?:(\d{1,2}):)?(\d{1,2}):(\d{2})\b"#) {
            let ns = text as NSString
            for m in re.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
                guard let r = Range(m.range, in: text),
                      let lower = AttributedString.Index(r.lowerBound, within: attr),
                      let upper = AttributedString.Index(r.upperBound, within: attr) else { continue }
                let h = m.range(at: 1).location != NSNotFound ? (Int(ns.substring(with: m.range(at: 1))) ?? 0) : 0
                let minVal = Int(ns.substring(with: m.range(at: 2))) ?? 0
                let secVal = Int(ns.substring(with: m.range(at: 3))) ?? 0
                let total = h * 3600 + minVal * 60 + secVal
                if minVal < 60 && secVal < 60, let linkURL = URL(string: "pilisec://\(total)") {
                    attr[lower..<upper].link = linkURL
                    attr[lower..<upper].foregroundColor = .blue
                }
            }
        }
        // Highlight BV IDs
        if let re = try? NSRegularExpression(pattern: #"BV[0-9A-Za-z]{10}"#) {
            let ns = text as NSString
            for m in re.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
                guard let r = Range(m.range, in: text),
                      let lower = AttributedString.Index(r.lowerBound, within: attr),
                      let upper = AttributedString.Index(r.upperBound, within: attr) else { continue }
                let bv = ns.substring(with: m.range)
                if let linkURL = URL(string: "pilibv://\(bv)") {
                    attr[lower..<upper].link = linkURL
                    attr[lower..<upper].foregroundColor = .pink
                }
            }
        }
        // Highlight HTTP links
        if let re = try? NSRegularExpression(pattern: #"https?://[^\s]+"#) {
            let ns = text as NSString
            for m in re.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
                guard let r = Range(m.range, in: text),
                      let lower = AttributedString.Index(r.lowerBound, within: attr),
                      let upper = AttributedString.Index(r.upperBound, within: attr),
                      let linkURL = URL(string: ns.substring(with: m.range)) else { continue }
                attr[lower..<upper].link = linkURL
                attr[lower..<upper].foregroundColor = .blue
            }
        }
        return attr
    }
}

private extension String {
    var nilIfEmpty: String? { isEmpty ? nil : self }
}

// MARK: - 17. Pay Coins Sheet (1/2 Coins + Simultaneous Like)

@MainActor
struct PiliPayCoinsSheet: View {
    let aid: Int
    let videoTitle: String
    let onSubmitted: (_ coins: Int, _ likedToo: Bool) -> Void

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var count = 2
    @State private var alsoLike = PiliPlusSettingsStore.shared.snapshot.coinWithLike
    @State private var submitting = false
    @State private var error: String?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section(videoTitle) {
                    Picker("投币数量", selection: $count) {
                        Text("投 1 个硬币").tag(1)
                        Text("投 2 个硬币").tag(2)
                    }
                    .pickerStyle(.segmented)
                    Toggle("同时点赞支持 UP 主", isOn: $alsoLike)
                }
                if let error {
                    Text(error).font(.caption).foregroundStyle(.red)
                }
            }
            .navigationTitle("给视频投币")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(submitting ? "投币中..." : "确认投币") {
                        submitting = true
                        Task {
                            do {
                                settings.snapshot.coinWithLike = alsoLike
                                try await PiliPlusAPIClient.shared.coinVideo(aid: aid, count: count, alsoLike: alsoLike)
                                onSubmitted(count, alsoLike)
                                dismiss()
                            } catch {
                                self.error = error.localizedDescription
                            }
                            submitting = false
                        }
                    }
                    .disabled(submitting)
                }
            }
        }
        .presentationDetents([.medium])
    }
}

// MARK: - 18. MediaList Playback Queue Sheet

@MainActor
struct PiliMediaListQueueSheet: View {
    let currentBVID: String
    let onSelectVideo: (PiliVideoItem) -> Void

    @State private var queue = PiliMediaListQueue.shared
    @State private var settings = PiliPlusSettingsStore.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if queue.items.isEmpty {
                    Text("当前播放队列为空（可从稍后再看、收藏夹或 UP 投稿开启连播）")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    Section(queue.queueTitle.isEmpty ? "连播队列 (\(queue.items.count))" : "\(queue.queueTitle) (\(queue.items.count))") {
                        ForEach(queue.items) { v in
                            Button {
                                onSelectVideo(v)
                                dismiss()
                            } label: {
                                HStack(spacing: 10) {
                                    PiliRemoteImage(url: v.coverURL, cornerRadius: 6)
                                        .frame(width: 84, height: 50)
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(v.title)
                                            .font(.subheadline.weight(v.bvid == currentBVID ? .bold : .regular))
                                            .foregroundStyle(v.bvid == currentBVID ? settings.accentColor : .primary)
                                            .lineLimit(2)
                                        Text(v.authorName)
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if v.bvid == currentBVID {
                                        Image(systemName: "speaker.wave.2.fill")
                                            .foregroundStyle(settings.accentColor)
                                    }
                                }
                            }
                        }
                        .onDelete { offsets in
                            queue.items.remove(atOffsets: offsets)
                        }
                    }
                }
            }
            .navigationTitle("播放队列")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    if !queue.items.isEmpty {
                        Button("清空", role: .destructive) { queue.clear() }
                    }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("关闭") { dismiss() }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }
}

// MARK: - 19. Reply Search Reference Sheet (插入引用内容)

@MainActor
struct PiliReplySearchReferenceSheet: View {
    let oid: Int64
    let replyType: Int
    let onPicked: (PiliReplySearchReference) -> Void

    @State private var keyword = ""
    @State private var items: [PiliReplySearchReference] = []
    @State private var loading = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        TextField("搜索要引用的视频或内容...", text: $keyword)
                            .onSubmit { Task { await runSearch() } }
                        Button("搜索") { Task { await runSearch() } }
                    }
                }
                Section("搜索结果") {
                    if loading {
                        ProgressView("搜索中...")
                    } else if items.isEmpty {
                        Text("输入关键词搜索可引用视频/内容").font(.caption).foregroundStyle(.secondary)
                    } else {
                        ForEach(items) { ref in
                            Button {
                                onPicked(ref)
                                dismiss()
                            } label: {
                                HStack(spacing: 10) {
                                    if !ref.coverURL.isEmpty {
                                        PiliRemoteImage(url: ref.coverURL, cornerRadius: 6).frame(width: 80, height: 48)
                                    }
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(ref.title).font(.subheadline).foregroundStyle(.primary).lineLimit(2)
                                        Text(ref.subtitle).font(.caption2).foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("插入引用内容")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func runSearch() async {
        let q = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        loading = true
        items = (try? await PiliPlusAPIClient.shared.searchReplyReferenceItems(oid: oid, type: replyType, keyword: q)) ?? []
        loading = false
    }
}

// MARK: - 20. Interactive Dynamic Vote Card

@MainActor
struct PiliDynamicVoteCardView: View {
    let voteID: Int
    let dynID: String
    let fallbackTitle: String
    var onFeedback: ((String) -> Void)? = nil

    @State private var detail: PiliVoteDetail?
    @State private var loading = true
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var showFolloweeVotes = false
    @State private var followeeVotes: [PiliFolloweeVoteItem] = []
    @State private var showEditVote = false
    @State private var editVoteTitle = ""
    @State private var editVoteOptionsText = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Label(detail?.title ?? (fallbackTitle.isEmpty ? "动态投票" : fallbackTitle), systemImage: "chart.bar.fill")
                    .font(.caption.weight(.semibold))
                Spacer()
                if let detail {
                    Text("\(detail.totalCount) 人参与")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                Button("关注投票") {
                    showFolloweeVotes = true
                    Task {
                        followeeVotes = (try? await PiliPlusAPIClient.shared.fetchFolloweeVotes(voteID: voteID)) ?? []
                    }
                }
                .font(.caption2)
                Button("编辑") {
                    editVoteTitle = detail?.title ?? fallbackTitle
                    editVoteOptionsText = (detail?.options.map(\.desc) ?? []).joined(separator: "\n")
                    showEditVote = true
                }
                .font(.caption2)
            }

            if loading && detail == nil {
                ProgressView().scaleEffect(0.8)
            } else if let detail {
                let total = max(1, detail.totalCount)
                ForEach(detail.options) { opt in
                    let picked = detail.myVotes.contains(opt.idx)
                    let ratio = Double(opt.count) / Double(total)
                    Button {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.voteDynamic(voteID: voteID, optionIndices: [opt.idx], dynID: dynID)
                                self.detail = try? await PiliPlusAPIClient.shared.fetchVoteInfo(voteID: voteID)
                                onFeedback?("已投票：\(opt.desc)")
                            } catch {
                                onFeedback?(error.localizedDescription)
                            }
                        }
                    } label: {
                        ZStack(alignment: .leading) {
                            GeometryReader { geo in
                                RoundedRectangle(cornerRadius: 6)
                                    .fill((picked ? settings.accentColor : Color.secondary).opacity(0.18))
                                    .frame(width: geo.size.width * ratio)
                            }
                            HStack {
                                Text(opt.desc)
                                    .font(.caption)
                                    .foregroundStyle(.primary)
                                if picked {
                                    Image(systemName: "checkmark.circle.fill")
                                        .font(.caption2)
                                        .foregroundStyle(settings.accentColor)
                                }
                                Spacer()
                                Text("\(opt.count) (\(Int(round(ratio * 100)))%)")
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(.secondary)
                            }
                            .padding(.horizontal, 8)
                            .padding(.vertical, 6)
                        }
                        .frame(minHeight: 30)
                        .background(Color(uiColor: .secondarySystemFill), in: RoundedRectangle(cornerRadius: 6))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
        .padding(10)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 10))
        .task(id: voteID) {
            loading = true
            detail = try? await PiliPlusAPIClient.shared.fetchVoteInfo(voteID: voteID)
            loading = false
        }
        .sheet(isPresented: $showFolloweeVotes) {
            NavigationStack {
                List {
                    if followeeVotes.isEmpty {
                        Text("暂无已关注好友参与此投票").font(.caption).foregroundStyle(.secondary)
                    } else {
                        ForEach(followeeVotes) { item in
                            HStack(spacing: 10) {
                                PiliRemoteImage(url: item.face, placeholderSymbol: "person.circle", cornerRadius: 16)
                                    .frame(width: 32, height: 32)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(item.uname).font(.subheadline.weight(.medium))
                                    Text("投给了：\(item.optionDesc)").font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }
                .navigationTitle("关注的 TA 们怎么投")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("关闭") { showFolloweeVotes = false } }
                }
            }
            .presentationDetents([.medium])
        }
        .sheet(isPresented: $showEditVote) {
            NavigationStack {
                Form {
                    Section("投票标题") {
                        TextField("标题", text: $editVoteTitle)
                    }
                    Section("选项（每行一个）") {
                        TextEditor(text: $editVoteOptionsText)
                            .frame(minHeight: 120)
                    }
                }
                .navigationTitle("修改投票")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button("取消") { showEditVote = false } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("保存") {
                            let opts = editVoteOptionsText
                                .components(separatedBy: .newlines)
                                .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
                                .filter { !$0.isEmpty }
                            guard !editVoteTitle.isEmpty, opts.count >= 2 else { return }
                            Task {
                                do {
                                    _ = try await PiliPlusAPIClient.shared.updateDynamicVote(
                                        voteID: voteID,
                                        title: editVoteTitle,
                                        choiceCnt: max(1, detail?.choiceCount ?? 1),
                                        options: opts
                                    )
                                    self.detail = try? await PiliPlusAPIClient.shared.fetchVoteInfo(voteID: voteID)
                                    onFeedback?("投票已更新")
                                    showEditVote = false
                                } catch {
                                    onFeedback?(error.localizedDescription)
                                }
                            }
                        }
                    }
                }
            }
            .presentationDetents([.medium])
        }
    }
}

// MARK: - 21. Offline Audio Playlist Player (Listener Parity)

@MainActor
struct PiliOfflineAudioQueueView: View {
    let tasks: [PiliDownloadTask]

    @State private var currentIdx = 0
    @State private var controller = PiliPlusPlayerController()
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        VStack(spacing: 16) {
            let completed = tasks.filter { $0.status == .completed }
            if completed.isEmpty {
                ContentUnavailableView("暂无已完成缓存音频", systemImage: "headphones", description: Text("请先缓存视频后再使用离线听歌/听视频模式"))
            } else {
                let current = completed[min(currentIdx, completed.count - 1)]
                VStack(spacing: 10) {
                    PiliRemoteImage(url: current.coverURL, cornerRadius: 14)
                        .frame(width: 220, height: 138)
                    Text(current.title)
                        .font(.headline)
                        .multilineTextAlignment(.center)
                        .lineLimit(2)
                        .padding(.horizontal, 20)
                    Text(current.authorName)
                        .font(.caption)
                        .foregroundStyle(.secondary)

                    Slider(
                        value: Binding(
                            get: { controller.currentSeconds },
                            set: { controller.seek(to: $0) }
                        ),
                        in: 0...max(1, controller.durationSeconds)
                    )
                    .tint(settings.accentColor)
                    .padding(.horizontal, 24)

                    HStack(spacing: 34) {
                        Button {
                            currentIdx = (currentIdx - 1 + completed.count) % completed.count
                            Task { await playCurrent(completed) }
                        } label: {
                            Image(systemName: "backward.fill").font(.title2)
                        }
                        Button {
                            controller.togglePlayPause()
                        } label: {
                            Image(systemName: controller.isPlaying ? "pause.circle.fill" : "play.circle.fill")
                                .font(.system(size: 52))
                                .foregroundStyle(settings.accentColor)
                        }
                        Button {
                            currentIdx = (currentIdx + 1) % completed.count
                            Task { await playCurrent(completed) }
                        } label: {
                            Image(systemName: "forward.fill").font(.title2)
                        }
                    }
                    .padding(.vertical, 6)
                }
                .padding(.top, 16)

                List {
                    Section("离线音频播放列表 (\(completed.count))") {
                        ForEach(Array(completed.enumerated()), id: \.element.id) { idx, t in
                            Button {
                                currentIdx = idx
                                Task { await playCurrent(completed) }
                            } label: {
                                HStack {
                                    Text(t.title)
                                        .font(.subheadline)
                                        .foregroundStyle(idx == currentIdx ? settings.accentColor : .primary)
                                        .lineLimit(1)
                                    Spacer()
                                    if idx == currentIdx {
                                        Image(systemName: "waveform")
                                            .foregroundStyle(settings.accentColor)
                                    }
                                }
                            }
                        }
                    }
                }
                .task {
                    controller.audioOnlyMode = true
                    controller.onPlaybackEnded = {
                        currentIdx = (currentIdx + 1) % completed.count
                        Task { await playCurrent(completed) }
                    }
                    await playCurrent(completed)
                }
                .onDisappear { controller.teardown() }
            }
        }
        .navigationTitle("离线音频连播")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func playCurrent(_ list: [PiliDownloadTask]) async {
        guard currentIdx < list.count else { return }
        let t = list[currentIdx]
        guard let local = PiliDownloadManager.shared.localFiles(for: t.bvid, cid: t.cid) else { return }
        if let localURL = try? await PiliDashLocalProxy.shared.registerLocalOffline(
            videoFile: local.videoURL,
            audioFile: local.audioURL,
            audioOnly: true
        ) {
            controller.configurePlaybackURL(
                url: localURL, quality: 0, qualityLabel: "离线纯音频",
                qualities: [], headers: [:], title: t.title, artist: t.authorName
            )
        }
    }
}

// MARK: - 22. Local Imported Video Player

@MainActor
struct PiliLocalVideoPlayerView: View {
    let localURL: URL

    @Environment(\.dismiss) private var dismiss
    @State private var controller = PiliPlusPlayerController()
    @State private var hasSecurityScopedAccess = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                PiliPlusPlayerView(controller: controller)
                Text(localURL.lastPathComponent)
                    .font(.headline)
                    .padding(.horizontal)
                Text("支持手势亮度/音量、倍速、截屏、全屏默认横屏、定时关闭与画中画播放")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal)
                Spacer()
            }
            .navigationTitle("本地视频播放")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
        }
        .onAppear {
            if !hasSecurityScopedAccess {
                hasSecurityScopedAccess = localURL.startAccessingSecurityScopedResource()
            }
            controller.configurePlaybackURL(
                url: localURL, quality: 0, qualityLabel: "本地文件",
                qualities: [], headers: [:], title: localURL.lastPathComponent, artist: "本地视频"
            )
        }
        .onDisappear {
            controller.teardown()
            if hasSecurityScopedAccess {
                localURL.stopAccessingSecurityScopedResource()
                hasSecurityScopedAccess = false
            }
        }
    }
}

// MARK: - 23. About View, Gaia Vgate Risk Captcha & QR Confirm

@MainActor
struct PiliAboutView: View {
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var logStore = PiliLogStore.shared
    @State private var release: PiliUpstreamReleaseInfo?
    @State private var checking = false
    @State private var statusMessage: String?

    private var appVersionText: String {
        let info = Bundle.main.infoDictionary
        let ver = info?["CFBundleShortVersionString"] as? String ?? "1.0"
        let build = info?["CFBundleVersion"] as? String ?? "1"
        return "\(ver) (\(build))"
    }

    var body: some View {
        List {
            Section {
                HStack(spacing: 14) {
                    RoundedRectangle(cornerRadius: 14)
                        .fill(settings.accentColor.opacity(0.15))
                        .frame(width: 56, height: 56)
                        .overlay(
                            Image(systemName: "play.tv.fill")
                                .font(.title)
                                .foregroundStyle(settings.accentColor)
                        )
                    VStack(alignment: .leading, spacing: 4) {
                        Text("PiliPlus for LiteTalk")
                            .font(.headline)
                        Text("iOS 原生 SwiftUI 全量移植版 · 基线 b361d3e")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Text("宿主版本：\(appVersionText)")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(.vertical, 4)
            }

            Section("上游更新检查") {
                Toggle("启动时自动检查上游 Release", isOn: $settings.snapshot.autoCheckUpstreamUpdate)
                Button {
                    checking = true
                    statusMessage = nil
                    Task {
                        do {
                            release = try await PiliPlusAPIClient.shared.fetchUpstreamLatestRelease()
                        } catch {
                            statusMessage = error.localizedDescription
                        }
                        checking = false
                    }
                } label: {
                    HStack {
                        Text("检查上游 PiliPlus 最新版本")
                        Spacer()
                        if checking { ProgressView().scaleEffect(0.8) }
                    }
                }
                if let release {
                    VStack(alignment: .leading, spacing: 4) {
                        Text("最新上游：\(release.tagName) — \(release.name)")
                            .font(.subheadline.weight(.medium))
                        if !release.publishedAt.isEmpty {
                            Text("发布时间：\(release.publishedAt)")
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                        }
                        if !release.body.isEmpty {
                            Text(release.body)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .lineLimit(6)
                        }
                        if let url = URL(string: release.htmlURL) {
                            Link("在浏览器中打开 Release", destination: url)
                                .font(.caption)
                        }
                    }
                    .padding(.vertical, 4)
                }
                if let statusMessage {
                    Text(statusMessage).font(.caption).foregroundStyle(.red)
                }
            }

            Section("诊断与开源说明") {
                NavigationLink("运行时诊断日志（\(logStore.entries.count) 条）") {
                    PiliDiagnosticLogView()
                }
                if let repoURL = URL(string: "https://github.com/bggRGjQaUbCoE/PiliPlus") {
                    Link("上游开源仓库 (bggRGjQaUbCoE/PiliPlus)", destination: repoURL)
                }
                Text("基于 GPLv3 开源项目 PiliPlus 协议与交互设计进行 iOS 原生 SwiftUI + AVPlayer + gRPC 移植实现，仅用于学习与个人客户端体验。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
        .navigationTitle("关于 PiliPlus")
        .navigationBarTitleDisplayMode(.inline)
    }
}

@MainActor
struct PiliGaiaVgateSheet: View {
    let vVoucher: String
    @Environment(\.dismiss) private var dismiss

    @State private var loading = true
    @State private var challengeObj: PiliGaiaVgateChallenge?
    @State private var validateInput = ""
    @State private var seccodeInput = ""
    @State private var errorMsg: String?

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                if loading {
                    ProgressView("正在初始化风控极验...")
                        .frame(maxHeight: .infinity)
                } else if let c = challengeObj {
                    Text("触发风控保护（-352），请完成下方验证")
                        .font(.subheadline.weight(.medium))
                        .padding(.top, 8)
                    PiliGaiaGeeTestWebView(gt: c.gt, challenge: c.challenge) { validate, seccode in
                        Task {
                            do {
                                _ = try await PiliPlusAPIClient.shared.validateGaiaVgate(
                                    token: c.token,
                                    challenge: c.challenge,
                                    validate: validate,
                                    seccode: seccode
                                )
                                PiliGaiaVgateCoordinator.shared.pendingVVoucher = nil
                                PiliGaiaVgateCoordinator.shared.showToast("风控验证已通过")
                                dismiss()
                            } catch {
                                errorMsg = error.localizedDescription
                            }
                        }
                    }
                    .frame(height: 240)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                    .padding(.horizontal)

                    VStack(spacing: 6) {
                        TextField("备用：手动填写 validate", text: $validateInput)
                            .textFieldStyle(.roundedBorder)
                        TextField("备用：手动填写 seccode", text: $seccodeInput)
                            .textFieldStyle(.roundedBorder)
                        Button("提交备用校验") {
                            Task {
                                do {
                                    _ = try await PiliPlusAPIClient.shared.validateGaiaVgate(
                                        token: c.token,
                                        challenge: c.challenge,
                                        validate: validateInput,
                                        seccode: seccodeInput
                                    )
                                    PiliGaiaVgateCoordinator.shared.pendingVVoucher = nil
                                    dismiss()
                                } catch {
                                    errorMsg = error.localizedDescription
                                }
                            }
                        }
                        .disabled(validateInput.isEmpty || seccodeInput.isEmpty)
                    }
                    .font(.caption)
                    .padding(.horizontal)
                } else {
                    Text(errorMsg ?? "未能获取风控验证码")
                        .font(.caption)
                        .foregroundStyle(.red)
                }
                if let errorMsg {
                    Text(errorMsg).font(.caption).foregroundStyle(.red)
                }
                Spacer()
            }
            .navigationTitle("安全验证 (-352)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") {
                        PiliGaiaVgateCoordinator.shared.pendingVVoucher = nil
                        dismiss()
                    }
                }
            }
            .task {
                loading = true
                do {
                    challengeObj = try await PiliPlusAPIClient.shared.registerGaiaVgate(vVoucher: vVoucher)
                } catch {
                    errorMsg = error.localizedDescription
                }
                loading = false
            }
        }
        .presentationDetents([.large])
    }
}

private struct PiliGaiaGeeTestWebView: UIViewRepresentable {
    let gt: String
    let challenge: String
    let onValidated: (_ validate: String, _ seccode: String) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onValidated: onValidated) }

    private static func jsLiteral(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value]),
              let raw = String(data: data, encoding: .utf8),
              raw.count >= 2 else { return "\"\"" }
        return String(raw.dropFirst().dropLast())
            .replacingOccurrences(of: "<", with: "\\u003C")
    }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.userContentController.add(WeakScriptProxy(target: context.coordinator), name: "piliGaia")
        let webView = WKWebView(frame: .zero, configuration: cfg)
        let gtLit = Self.jsLiteral(gt)
        let challengeLit = Self.jsLiteral(challenge)
        let html = """
        <!DOCTYPE html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <script src="https://static.geetest.com/static/js/gt.0.4.9.js"></script>
        <style>body{font-family:-apple-system,sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;height:90vh;margin:0;}#cap{margin-top:12px;}</style>
        </head><body><div id="status">正在加载极验组件...</div><div id="cap"></div>
        <script>
        if (window.initGeetest) {
          initGeetest({gt:\(gtLit),challenge:\(challengeLit),product:'embed',offline:false,new_captcha:true}, function(c){
            c.appendTo('#cap');
            c.onReady(function(){ document.getElementById('status').innerText='请完成下方极验验证'; });
            c.onSuccess(function(){
              var res = c.getValidate();
              window.webkit.messageHandlers.piliGaia.postMessage({validate:res.geetest_validate,seccode:res.geetest_seccode});
            });
          });
        } else { document.getElementById('status').innerText='极验脚本加载失败，请使用下方备用提交'; }
        </script></body></html>
        """
        webView.loadHTMLString(html, baseURL: URL(string: "https://www.bilibili.com"))
        return webView
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        uiView.stopLoading()
        uiView.configuration.userContentController.removeScriptMessageHandler(forName: "piliGaia")
    }

    private final class WeakScriptProxy: NSObject, WKScriptMessageHandler {
        weak var target: WKScriptMessageHandler?
        init(target: WKScriptMessageHandler) { self.target = target }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            target?.userContentController(userContentController, didReceive: message)
        }
    }

    final class Coordinator: NSObject, WKScriptMessageHandler {
        let onValidated: (String, String) -> Void
        init(onValidated: @escaping (String, String) -> Void) { self.onValidated = onValidated }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard let dict = message.body as? [String: Any],
                  let v = dict["validate"] as? String,
                  let s = dict["seccode"] as? String else { return }
            onValidated(v, s)
        }
    }
}

@MainActor
struct PiliQRConfirmSheet: View {
    @Environment(\.dismiss) private var dismiss
    @State private var rawInput = ""
    @State private var pickedQRPhoto: PhotosPickerItem?
    @State private var submitting = false
    @State private var statusText: String?

    var body: some View {
        NavigationStack {
            Form {
                Section("扫码或粘贴登录二维码链接") {
                    TextField("粘贴二维码链接 / auth_code", text: $rawInput)
                        .textInputAutocapitalization(.never)
                    PhotosPicker(selection: $pickedQRPhoto, matching: .images) {
                        Label("从相册识别二维码截图", systemImage: "qrcode.viewfinder")
                    }
                    Button("从剪贴板读取") {
                        if let str = UIPasteboard.general.string {
                            rawInput = str
                        }
                    }
                }
                Section {
                    Button(submitting ? "正在确认登录..." : "确认授权该设备登录") {
                        guard let authCode = extractAuthCode(from: rawInput) else {
                            statusText = "未识别到有效的 auth_code，请确认是 B 站扫码登录链接"
                            return
                        }
                        submitting = true
                        statusText = nil
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.confirmScannedQRCode(authCode: authCode)
                                statusText = "已成功确认对端设备登录"
                            } catch {
                                statusText = error.localizedDescription
                            }
                            submitting = false
                        }
                    }
                    .disabled(rawInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || submitting)
                }
                if let statusText {
                    Text(statusText).font(.caption).foregroundStyle(statusText.contains("成功") ? .green : .red)
                }
            }
            .navigationTitle("扫码授权登录")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
            }
            .onChange(of: pickedQRPhoto) { _, item in
                guard let item else { return }
                Task {
                    if let data = try? await item.loadTransferable(type: Data.self),
                       let uiImg = UIImage(data: data),
                       let ciImg = CIImage(image: uiImg),
                       let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh]),
                       let first = detector.features(in: ciImg).first as? CIQRCodeFeature,
                       let msg = first.messageString {
                        rawInput = msg
                        statusText = "已识别二维码内容"
                    } else {
                        statusText = "未在所选图片中检测到二维码"
                    }
                }
            }
        }
        .presentationDetents([.medium, .large])
    }

    private func extractAuthCode(from raw: String) -> String? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if let comps = URLComponents(string: trimmed),
           let code = comps.queryItems?.first(where: { $0.name == "auth_code" })?.value,
           !code.isEmpty {
            return code
        }
        if let range = trimmed.range(of: #"auth_code=([A-Za-z0-9_-]+)"#, options: .regularExpression) {
            return String(trimmed[range]).replacingOccurrences(of: "auth_code=", with: "")
        }
        return trimmed.isEmpty ? nil : trimmed
    }
}
