import PhotosUI
import SwiftUI
import UIKit
import WebKit

// MARK: - Cheese (Classroom / PUGV) Detail View

@MainActor
struct PiliCheeseDetailView: View {
    let seasonID: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var detail: PiliCheeseSeasonDetail?
    @State private var selectedEp: PiliPGCEpisode?
    @State private var isFavored = false
    @State private var toastMsg: String?
    @State private var playerController = PiliPlusPlayerController()
    @State private var loading = true
    @State private var error: String?

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)

    var body: some View {
        VStack(spacing: 0) {
            PiliPlusPlayerView(controller: playerController)
            if loading && detail == nil {
                Spacer(); ProgressView("加载课堂课程..."); Spacer()
            } else if let error, detail == nil {
                Spacer(); Text(error).foregroundStyle(.secondary).padding(); Spacer()
            } else if let detail {
                List {
                    Section {
                        HStack(spacing: 12) {
                            PiliRemoteImage(url: detail.coverURL, cornerRadius: 8).frame(width: 96, height: 64)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(detail.title).font(.headline).lineLimit(2)
                                Text(detail.upName + (detail.priceDesc.isEmpty ? "" : " · \(detail.priceDesc)"))
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        if !detail.subtitle.isEmpty {
                            Text(detail.subtitle).font(.caption).foregroundStyle(.secondary)
                        }
                    }

                    Section("课程目录（\(detail.episodes.count) 节）") {
                        ForEach(detail.episodes) { ep in
                            let selected = ep.epID == selectedEp?.epID
                            Button {
                                selectedEp = ep
                                Task { await playEpisode(ep) }
                            } label: {
                                HStack {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(ep.title).font(.subheadline.weight(selected ? .semibold : .regular))
                                            .foregroundStyle(selected ? biliPink : Color.primary)
                                        Text(PiliFormat.duration(ep.duration)).font(.caption2).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if !ep.badge.isEmpty {
                                        Text(ep.badge).font(.caption2).foregroundStyle(biliPink)
                                    }
                                }
                            }
                        }
                    }
                }
                .listStyle(.plain)
            }
        }
        .navigationTitle(detail?.title ?? "课堂")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    let next = !isFavored
                    Task {
                        do {
                            try await PiliPlusAPIClient.shared.toggleFavPugv(seasonID: seasonID, add: next)
                            isFavored = next
                            toastMsg = next ? "已收藏课程" : "已取消收藏"
                        } catch { toastMsg = error.localizedDescription }
                    }
                } label: {
                    Image(systemName: isFavored ? "star.fill" : "star")
                        .foregroundStyle(isFavored ? Color.orange : Color.primary)
                }
            }
        }
        .overlay(alignment: .bottom) {
            PiliToastBanner(message: toastMsg)
        }
        .task(id: seasonID) {
            do {
                let d = try await PiliPlusAPIClient.shared.fetchCheeseDetail(seasonID: seasonID)
                detail = d
                loading = false
                if let first = d.episodes.first {
                    selectedEp = first
                    await playEpisode(first)
                }
            } catch {
                self.error = error.localizedDescription
                loading = false
            }
        }
        .onDisappear { playerController.teardown() }
    }

    private func playEpisode(_ ep: PiliPGCEpisode) async {
        guard ep.cid > 0 else { return }
        do {
            let stream = try await PiliPlusAPIClient.shared.fetchCheesePlayStream(epID: ep.epID, cid: ep.cid)
            playerController.configure(stream: stream, title: ep.title, artist: detail?.upName ?? "")
        } catch {
            playerController.isBuffering = false
            playerController.errorMessage = error.localizedDescription
        }
    }
}

// MARK: - Opus Rich Reader (with Live Photo + Save Card)

@MainActor
struct PiliOpusDetailView: View {
    let opusID: String
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var detail: PiliOpusDetail?
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var showSaveCard = false
    @State private var loading = true
    @State private var toastMsg: String?

    var body: some View {
        ScrollView {
            if loading {
                ProgressView("加载图文动态...").padding(40)
            } else if let detail {
                VStack(alignment: .leading, spacing: 14) {
                    HStack(spacing: 10) {
                        PiliRemoteImage(url: detail.authorFace, cornerRadius: 18).frame(width: 36, height: 36)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(detail.authorName).font(.subheadline.weight(.semibold))
                            Text(detail.pubTime).font(.caption2).foregroundStyle(.secondary)
                        }
                        Spacer()
                        if detail.hasLivePhoto && settings.snapshot.enableLivePhotoSave {
                            Label("Live Photo", systemImage: "livephoto")
                                .font(.caption2.weight(.semibold))
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Color.pink.opacity(0.15), in: Capsule())
                                .foregroundStyle(.pink)
                        }
                    }

                    if !detail.title.isEmpty {
                        Text(detail.title).font(.title3.bold())
                    }
                    ForEach(detail.textParagraphs, id: \.self) { para in
                        Text(para).font(.body).lineSpacing(4).textSelection(.enabled)
                    }
                    ForEach(detail.imageURLs, id: \.self) { imgURL in
                        let card = PiliRemoteImage(url: imgURL, cornerRadius: 10)
                            .frame(maxWidth: .infinity)
                            .frame(height: 240)
                        if settings.snapshot.enableImgMenu {
                            card.contextMenu {
                                Button(settings.snapshot.silentDownImg ? "静默保存原图到相册" : "保存原图到相册") {
                                    Task {
                                        if let img = await PiliImageCache.shared.load(imgURL) {
                                            UIImageWriteToSavedPhotosAlbum(img, nil, nil, nil)
                                            toastMsg = "已保存到相册"
                                        }
                                    }
                                }
                            }
                        } else {
                            card
                        }
                    }
                }
                .padding(16)
            } else {
                Text("未能加载图文详情").foregroundStyle(.secondary).padding(40)
            }
        }
        .navigationTitle("图文详情")
        .navigationBarTitleDisplayMode(.inline)
        .overlay(alignment: .bottom) {
            PiliToastBanner(message: toastMsg)
        }
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                if detail != nil {
                    Button {
                        showSaveCard = true
                    } label: {
                        Image(systemName: "square.and.arrow.down")
                    }
                }
            }
        }
        .sheet(isPresented: $showSaveCard) {
            if let detail {
                PiliSaveCardSheet(
                    author: detail.authorName,
                    title: detail.title.isEmpty ? "动态图文" : detail.title,
                    bodyText: detail.textParagraphs.joined(separator: "\n"),
                    subtitle: detail.pubTime
                )
            }
        }
        .task {
            detail = try? await PiliPlusAPIClient.shared.fetchOpusDetail(opusID: opusID)
            loading = false
        }
    }
}

// MARK: - Article List View

@MainActor
struct PiliArticleListView: View {
    let rlID: Int
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var name = "专栏文集"
    @State private var articles: [PiliArticleListItem] = []
    @State private var selectedArticle: PiliArticleListItem?

    var body: some View {
        List(articles) { art in
            Button { selectedArticle = art } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(art.title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
                    Text(art.summary).font(.caption).foregroundStyle(.secondary).lineLimit(2)
                }
            }
        }
        .navigationTitle(name)
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedArticle) { art in
            PiliArticleReaderView(cvID: art.cvID, store: store, workspace: workspace)
        }
        .task {
            if let res = try? await PiliPlusAPIClient.shared.fetchArticleList(rlID: rlID) {
                name = res.name
                articles = res.articles
            }
        }
    }
}

// MARK: - BGM Detail View

@MainActor
struct PiliBGMDetailView: View {
    let musicID: String
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var detail: PiliBGMDetail?
    @State private var related: [PiliVideoItem] = []
    @State private var selectedVideo: PiliVideoItem?

    var body: some View {
        List {
            if let detail {
                Section {
                    HStack(spacing: 12) {
                        PiliRemoteImage(url: detail.coverURL, cornerRadius: 8).frame(width: 68, height: 68)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(detail.title).font(.headline)
                            Text(detail.musicians).font(.caption).foregroundStyle(.secondary)
                            if !detail.musicRank.isEmpty {
                                Text(detail.musicRank).font(.caption2).foregroundStyle(.orange)
                            }
                        }
                        Spacer()
                        Button(detail.wished ? "已想用" : "+ 想用") {
                            Task {
                                try? await PiliPlusAPIClient.shared.updateBGMWish(musicID: musicID, wish: !detail.wished)
                                self.detail?.wished.toggle()
                            }
                        }
                        .font(.caption.weight(.semibold))
                    }
                }
            }
            Section("使用该音乐的视频") {
                ForEach(related) { v in
                    Button { selectedVideo = v } label: {
                        HStack(spacing: 10) {
                            PiliRemoteImage(url: v.coverURL, cornerRadius: 6).frame(width: 96, height: 58)
                            VStack(alignment: .leading, spacing: 3) {
                                Text(v.title).font(.subheadline).lineLimit(2).foregroundStyle(.primary)
                                Text(v.authorName).font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
        }
        .navigationTitle("BGM 详情")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedVideo) { v in
            PiliPlusVideoDetailView(video: v, store: store, workspace: workspace)
        }
        .task {
            detail = try? await PiliPlusAPIClient.shared.fetchBGMDetail(musicID: musicID)
            related = (try? await PiliPlusAPIClient.shared.fetchBGMRecommendVideos(musicID: musicID)) ?? []
        }
    }
}

// MARK: - Esports Match Center & Bubble Feed

@MainActor
struct PiliMatchCenterView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var matches: [PiliMatchItem] = []
    @State private var selectedRoom: PiliLiveRoomItem?

    var body: some View {
        List(matches) { m in
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("\(m.gameName) · \(m.seasonTitle)")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                    Spacer()
                    Text(m.statusText)
                        .font(.caption2.bold())
                        .foregroundStyle(m.statusText == "进行中" ? Color.pink : Color.secondary)
                }
                HStack {
                    HStack {
                        PiliRemoteImage(url: m.homeLogo, cornerRadius: 12).frame(width: 24, height: 24)
                        Text(m.homeTeam).font(.subheadline.weight(.medium))
                    }
                    Spacer()
                    Text("\(m.homeScore) : \(m.awayScore)")
                        .font(.headline.monospacedDigit())
                    Spacer()
                    HStack {
                        Text(m.awayTeam).font(.subheadline.weight(.medium))
                        PiliRemoteImage(url: m.awayLogo, cornerRadius: 12).frame(width: 24, height: 24)
                    }
                }
                if m.liveRoomID > 0 {
                    Button("进入直播间 #\(m.liveRoomID)") {
                        selectedRoom = PiliLiveRoomItem(
                            roomid: m.liveRoomID, uid: 0, title: m.seasonTitle,
                            uname: m.gameName, face: m.homeLogo, coverURL: m.homeLogo,
                            areaName: m.gameName, parentAreaName: "赛事", online: 0
                        )
                    }
                    .font(.caption.weight(.semibold))
                }
            }
            .padding(.vertical, 4)
        }
        .navigationTitle("赛事中心")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(item: $selectedRoom) { r in
            PiliPlusLivePlayerView(room: r, store: store, workspace: workspace)
        }
        .task {
            matches = (try? await PiliPlusAPIClient.shared.fetchEsportsMatches()) ?? []
        }
    }
}

@MainActor
struct PiliBubbleFeedView: View {
    @State private var items: [PiliBubbleItem] = []

    var body: some View {
        List {
            if items.isEmpty {
                Text("暂无圈子动态").foregroundStyle(.secondary)
            } else {
                ForEach(items) { item in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            PiliRemoteImage(url: item.authorFace, cornerRadius: 14).frame(width: 28, height: 28)
                            Text(item.authorName).font(.caption.weight(.semibold))
                            Spacer()
                            Text(item.tribeeName).font(.caption2).foregroundStyle(.pink)
                        }
                        if !item.title.isEmpty { Text(item.title).font(.subheadline.weight(.semibold)) }
                        if !item.content.isEmpty { Text(item.content).font(.caption).foregroundStyle(.secondary) }
                        if !item.images.isEmpty {
                            ScrollView(.horizontal, showsIndicators: false) {
                                HStack(spacing: 6) {
                                    ForEach(item.images, id: \.self) { url in
                                        PiliRemoteImage(url: url, cornerRadius: 6).frame(width: 84, height: 84)
                                    }
                                }
                            }
                        }
                    }
                    .padding(.vertical, 4)
                }
            }
        }
        .navigationTitle("兴趣圈子")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            items = (try? await PiliPlusAPIClient.shared.fetchBubbleFeed()) ?? []
        }
    }
}

// MARK: - Space Privacy & My Replies

@MainActor
struct PiliSpacePrivacyView: View {
    @State private var config = PiliSpacePrivacyConfig()
    @State private var msg: String?

    var body: some View {
        Form {
            privacyToggle("公开我的关注列表", field: "groups_privacy", val: Binding(
                get: { !config.disableShowFollowList },
                set: { config.disableShowFollowList = !$0 }
            ))
            privacyToggle("公开我的收藏夹", field: "fav_video", val: Binding(
                get: { !config.disableShowFavInfo },
                set: { config.disableShowFavInfo = !$0 }
            ))
            privacyToggle("公开我的追番追剧", field: "bangumi", val: Binding(
                get: { !config.disableShowBangumi },
                set: { config.disableShowBangumi = !$0 }
            ))
            privacyToggle("公开最近投币视频", field: "coins_video", val: Binding(
                get: { !config.disableShowRecentCoins },
                set: { config.disableShowRecentCoins = !$0 }
            ))
            privacyToggle("公开最近点赞视频", field: "likes_video", val: Binding(
                get: { !config.disableShowRecentThumbs },
                set: { config.disableShowRecentThumbs = !$0 }
            ))
            if let msg { Text(msg).font(.caption).foregroundStyle(.secondary) }
        }
        .navigationTitle("空间隐私设置")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            if let cfg = try? await PiliPlusAPIClient.shared.fetchSpacePrivacySettings() {
                config = cfg
            }
        }
    }

    private func privacyToggle(_ title: String, field: String, val: Binding<Bool>) -> some View {
        Toggle(title, isOn: val)
            .onChange(of: val.wrappedValue) { _, newVal in
                Task {
                    do {
                        try await PiliPlusAPIClient.shared.updateSpacePrivacySetting(field: field, visible: newVal)
                        msg = "已保存：\(title)"
                    } catch { msg = error.localizedDescription }
                }
            }
    }
}

@MainActor
struct PiliMyRepliesView: View {
    @State private var store = PiliMyReplyRecordStore.shared

    var body: some View {
        List {
            if store.items.isEmpty {
                Text("你在 PiliPlus 内发送的评论会记录在此，支持一键检测是否被反诈/阿瓦隆吞评")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(store.items) { entry in
                    VStack(alignment: .leading, spacing: 6) {
                        HStack {
                            Text(entry.targetTitle).font(.caption.weight(.semibold)).lineLimit(1)
                            Spacer()
                            Text(entry.visibilityStatus).font(.caption2).foregroundStyle(.pink)
                        }
                        Text(entry.message).font(.subheadline)
                        HStack {
                            Text(entry.createdAt, style: .relative).font(.caption2).foregroundStyle(.secondary)
                            Spacer()
                            Button("检测可见性") {
                                Task {
                                    let status = await PiliPlusAPIClient.shared.checkReplyShadowBan(
                                        oid: entry.oid, type: entry.type, rpid: entry.rpid
                                    )
                                    store.updateVisibility(id: entry.id, status: status)
                                }
                            }
                            .font(.caption.weight(.semibold))
                        }
                    }
                    .padding(.vertical, 4)
                    .swipeActions {
                        Button("删除记录", role: .destructive) { store.delete(id: entry.id) }
                    }
                }
            }
        }
        .navigationTitle("我的评论与反诈检测")
        .navigationBarTitleDisplayMode(.inline)
    }
}

// MARK: - Save Comment / Dynamic as Image Card (save_panel)

@MainActor
struct PiliSaveCardSheet: View {
    let author: String
    let title: String
    let bodyText: String
    let subtitle: String

    @State private var renderedImage: UIImage?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                cardPreview
                    .padding()
                if let renderedImage {
                    ShareLink(item: Image(uiImage: renderedImage), preview: SharePreview(title)) {
                        Label("分享或保存高清卡片图", systemImage: "square.and.arrow.up")
                            .font(.subheadline.weight(.semibold))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 12)
                            .background(Color(red: 0.984, green: 0.447, blue: 0.6), in: RoundedRectangle(cornerRadius: 12))
                            .foregroundStyle(Color.white)
                    }
                    .padding(.horizontal)
                }
                Spacer()
            }
            .navigationTitle("生成分享长图")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) { Button("关闭") { dismiss() } }
            }
            .onAppear {
                let renderer = ImageRenderer(content: cardPreview.frame(width: 340).background(Color.white))
                renderer.scale = 3.0
                renderedImage = renderer.uiImage
            }
        }
    }

    private var cardPreview: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(author).font(.subheadline.bold())
                Spacer()
                Text("PiliPlus 分享卡片").font(.caption2).foregroundStyle(.pink)
            }
            if !title.isEmpty {
                Text(title).font(.headline)
            }
            Text(bodyText)
                .font(.subheadline)
                .foregroundStyle(.primary)
                .lineLimit(12)
            Text(subtitle).font(.caption2).foregroundStyle(.secondary)
        }
        .padding(16)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.pink.opacity(0.25), lineWidth: 1))
    }
}

// MARK: - Geetest WebView Sheet & Built-In Browser

struct PiliGeetestCaptchaSheet: View {
    let gt: String
    let challenge: String
    let onVerified: (String, String) -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            PiliGeetestWebView(gt: gt, challenge: challenge) { validate, seccode in
                onVerified(validate, seccode)
                dismiss()
            }
            .navigationTitle("完成极验安全验证")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
            }
        }
    }
}

private struct PiliGeetestWebView: UIViewRepresentable {
    let gt: String
    let challenge: String
    let onVerified: (String, String) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onVerified: onVerified)
    }

    private static func jsLiteral(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value]),
              let raw = String(data: data, encoding: .utf8),
              raw.count >= 2 else { return "\"\"" }
        return String(raw.dropFirst().dropLast())
            .replacingOccurrences(of: "<", with: "\\u003C")
    }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.userContentController.add(WeakScriptProxy(target: context.coordinator), name: "geetestBridge")
        let web = WKWebView(frame: .zero, configuration: cfg)
        let gtLit = Self.jsLiteral(gt)
        let challengeLit = Self.jsLiteral(challenge)
        let html = """
        <!DOCTYPE html>
        <html>
        <head><meta name="viewport" content="width=device-width,initial-scale=1"/></head>
        <body style="font-family:-apple-system;padding:24px;text-align:center;">
        <h3>人机安全验证</h3>
        <div id="captcha">正在加载极验组件...</div>
        <script src="https://static.geetest.com/static/tools/gt.js"></script>
        <script>
        if (window.initGeetest) {
          initGeetest({ gt: \(gtLit), challenge: \(challengeLit), offline: false, new_captcha: true, product: "bind" }, function(captchaObj) {
            document.getElementById("captcha").innerText = "请点击或滑动完成验证";
            captchaObj.onReady(function() { captchaObj.verify(); });
            captchaObj.onSuccess(function() {
              var res = captchaObj.getValidate();
              if (res) {
                window.webkit.messageHandlers.geetestBridge.postMessage({
                  validate: res.geetest_validate || "",
                  seccode: res.geetest_seccode || ""
                });
              }
            });
          });
        }
        </script>
        </body></html>
        """
        web.loadHTMLString(html, baseURL: URL(string: "https://www.bilibili.com"))
        return web
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {}

    static func dismantleUIView(_ uiView: WKWebView, coordinator: Coordinator) {
        uiView.stopLoading()
        uiView.configuration.userContentController.removeScriptMessageHandler(forName: "geetestBridge")
    }

    private final class WeakScriptProxy: NSObject, WKScriptMessageHandler {
        weak var target: WKScriptMessageHandler?
        init(target: WKScriptMessageHandler) { self.target = target }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            target?.userContentController(userContentController, didReceive: message)
        }
    }

    final class Coordinator: NSObject, WKScriptMessageHandler {
        let onVerified: (String, String) -> Void
        init(onVerified: @escaping (String, String) -> Void) { self.onVerified = onVerified }
        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard let body = message.body as? [String: Any],
                  let validate = body["validate"] as? String,
                  let seccode = body["seccode"] as? String else { return }
            DispatchQueue.main.async { self.onVerified(validate, seccode) }
        }
    }
}

@MainActor
struct PiliBuiltInBrowserView: View {
    @State var urlString: String
    @State private var reloadTrigger = 0

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                TextField("输入网址...", text: $urlString)
                    .textFieldStyle(.roundedBorder)
                    .textInputAutocapitalization(.never)
                    .keyboardType(.URL)
                    .onSubmit { reloadTrigger += 1 }
                Button("前往") { reloadTrigger += 1 }
                    .font(.caption.weight(.semibold))
            }
            .padding(8)
            .background(Color(uiColor: .secondarySystemGroupedBackground))

            if let url = URL(string: urlString) {
                PiliBuiltInWebView(url: url)
                    .id("\(urlString)_\(reloadTrigger)")
            } else {
                ContentUnavailableView("无效网址", systemImage: "safari")
            }
        }
        .navigationTitle("内置浏览器")
        .navigationBarTitleDisplayMode(.inline)
    }
}
