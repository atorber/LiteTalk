import SwiftUI
import UIKit

@MainActor
struct PiliPlusSettingsView: View {
    let store: DemoStore
    let workspace: NativeWorkspace?

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var logStore = PiliLogStore.shared
    @State private var downloads = PiliDownloadManager.shared
    @State private var searchQuery = ""
    @State private var showGroupManager = false
    @State private var newBlockedTitle = ""
    @State private var newBlockedUP = ""
    @State private var statusBanner: String?

    var body: some View {
        Form {
            Section {
                TextField("搜索设置项（例如：DASH、弹幕、WebDAV、空降）", text: $searchQuery)
            }

            if matches(["play", "播放", "dash", "pip", "画质", "音质", "编码", "音频", "后台", "番剧"]) {
                playbackSection
            }
            if matches(["sponsor", "空降", "跳过", "推广"]) {
                sponsorBlockSection
            }
            if matches(["弹幕", "danmaku", "屏蔽", "字幕"]) {
                danmakuAndSubtitleSection
            }
            if matches(["过滤", "屏蔽", "首页", "推荐", "隐私", "无痕", "游客"]) {
                feedAndFilterSection
            }
            if matches(["webdav", "备份", "恢复", "同步"]) {
                webdavSection
            }
            if matches(["分享", "联系人", "日志", "缓存", "log", "存储", "关于"]) {
                toolsAndLogsSection
            }
        }
        .navigationTitle("PiliPlus 全部设置")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showGroupManager) {
            PiliQuickShareGroupManagerSheet(store: store, workspace: workspace)
        }
        .overlay(alignment: .bottom) {
            if let statusBanner {
                Text(statusBanner)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(.black.opacity(0.82), in: Capsule())
                    .padding(.bottom, 16)
            }
        }
    }

    private func matches(_ keywords: [String]) -> Bool {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return true }
        return keywords.contains { $0.contains(q) || q.contains($0) }
    }

    private var playbackSection: some View {
        Section("播放器与音视频流（DASH / PiP / 后台）") {
            Toggle("优先使用 DASH 音视频分离高清流", isOn: $settings.snapshot.preferDASH)
            Picker("默认视频画质", selection: $settings.snapshot.defaultQuality) {
                Text("1080P60").tag(116)
                Text("1080P+").tag(112)
                Text("1080P").tag(80)
                Text("720P").tag(64)
                Text("480P").tag(32)
            }
            Picker("优先视频编码", selection: Binding(
                get: { settings.preferredCodec },
                set: { settings.preferredCodec = $0 }
            )) {
                ForEach(PiliVideoCodec.allCases) { c in
                    Text(c.title).tag(c)
                }
            }
            Picker("优先音质", selection: Binding(
                get: { settings.preferredAudioQuality },
                set: { settings.preferredAudioQuality = $0 }
            )) {
                ForEach(PiliAudioQualityOption.allCases) { a in
                    Text(a.title).tag(a)
                }
            }
            Toggle("进入详情页自动播放", isOn: $settings.snapshot.autoPlay)
            Toggle("开启后台音频播放 & 锁屏控制", isOn: $settings.snapshot.backgroundAudioEnabled)
            Toggle("默认纯音频模式", isOn: $settings.snapshot.audioOnlyDefault)
            Toggle("跳过番剧片头（约 85 秒）", isOn: $settings.snapshot.skipBangumiOPED)
            Toggle("超分辨率锐化增强 (UnsharpMask)", isOn: $settings.snapshot.enableSuperResolution)
            Toggle("音频响度均衡 (Loudnorm)", isOn: $settings.snapshot.enableLoudnorm)
            Toggle("进度条高能弹幕热力曲线", isOn: $settings.snapshot.showHighEnergyCurve)
        }
    }

    private var sponsorBlockSection: some View {
        Section("空降助手（SponsorBlock）") {
            Toggle("启用空降助手", isOn: $settings.snapshot.sponsorBlockEnabled)
            TextField("服务端地址", text: $settings.snapshot.sponsorBlockServer)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
            ForEach(PiliSponsorCategory.allCases) { cat in
                Picker(cat.title, selection: Binding(
                    get: { settings.action(for: cat) },
                    set: { settings.setAction($0, for: cat) }
                )) {
                    ForEach(PiliSponsorAction.allCases, id: \.self) { act in
                        Text(act.title).tag(act)
                    }
                }
            }
        }
    }

    private var danmakuAndSubtitleSection: some View {
        Section("弹幕、字幕与屏蔽") {
            Toggle("默认开启弹幕", isOn: $settings.snapshot.danmakuEnabled)
            Toggle("合并重复弹幕", isOn: $settings.snapshot.danmakuMergeDuplicates)
            Toggle("屏蔽滚动弹幕", isOn: $settings.snapshot.danmakuBlockScroll)
            Toggle("屏蔽顶部弹幕", isOn: $settings.snapshot.danmakuBlockTop)
            Toggle("屏蔽底部弹幕", isOn: $settings.snapshot.danmakuBlockBottom)
            Toggle("屏蔽彩色弹幕", isOn: $settings.snapshot.danmakuBlockColor)
            Toggle("开启弹幕描边/高对比阴影", isOn: $settings.snapshot.danmakuStrokeEnabled)
            VStack(alignment: .leading) {
                Text("全屏独立弹幕缩放：\(String(format: "%.2fx", settings.snapshot.fullscreenDanmakuFontScale))")
                Slider(value: $settings.snapshot.fullscreenDanmakuFontScale, in: 0.8...1.8, step: 0.05)
            }
            NavigationLink("弹幕云端与本地屏蔽规则（\(settings.snapshot.localDanmakuRules.count)）") {
                PiliDanmakuBlockRulesView()
            }
            Toggle("默认加载 CC 字幕", isOn: $settings.snapshot.subtitleEnabled)
            Stepper("字幕字号：\(Int(settings.snapshot.subtitleFontSize))pt", value: $settings.snapshot.subtitleFontSize, in: 11...26, step: 1)
        }
    }

    private var feedAndFilterSection: some View {
        Section("内容过滤与隐私模式") {
            Toggle("游客模式（不带凭证加载推荐）", isOn: Binding(
                get: { PiliPlusCredentialStore.shared.guestMode },
                set: { PiliPlusCredentialStore.shared.guestMode = $0 }
            ))
            Toggle("无痕播放（播放不写入历史）", isOn: Binding(
                get: { PiliPlusCredentialStore.shared.incognitoPlay },
                set: { PiliPlusCredentialStore.shared.incognitoPlay = $0 }
            ))
            Toggle("自动过滤黑名单 UP 主视频", isOn: $settings.snapshot.filterBlacklistedUPs)
            Toggle("屏蔽带货动态", isOn: $settings.snapshot.hideGoodsDynamics)
            Toggle("屏蔽带货/导购评论", isOn: $settings.snapshot.hideGoodsComments)
            NavigationLink("自定义首页分类排序") {
                PiliHomeOrderEditorView()
            }
            NavigationLink("B 站空间隐私设置") {
                PiliSpacePrivacyView()
            }
            Stepper("最低视频时长过滤：\(settings.snapshot.minVideoDuration) 秒", value: $settings.snapshot.minVideoDuration, in: 0...600, step: 15)

            HStack {
                TextField("添加标题屏蔽词...", text: $newBlockedTitle)
                Button("添加") {
                    let kw = newBlockedTitle.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !kw.isEmpty else { return }
                    settings.snapshot.blockedTitleKeywords.append(kw)
                    newBlockedTitle = ""
                }
            }
            if !settings.snapshot.blockedTitleKeywords.isEmpty {
                ForEach(settings.snapshot.blockedTitleKeywords, id: \.self) { kw in
                    Text("关键词屏蔽：\(kw)")
                        .font(.caption)
                        .swipeActions {
                            Button("删除", role: .destructive) {
                                settings.snapshot.blockedTitleKeywords.removeAll { $0 == kw }
                            }
                        }
                }
            }

            HStack {
                TextField("添加屏蔽 UP 主名称...", text: $newBlockedUP)
                Button("添加") {
                    let up = newBlockedUP.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !up.isEmpty else { return }
                    settings.snapshot.blockedUPNames.append(up)
                    newBlockedUP = ""
                }
            }
        }
    }

    private var webdavSection: some View {
        Section("WebDAV 备份与恢复设置") {
            TextField("服务器地址 (如 https://dav.example.com)", text: $settings.snapshot.webdavURL)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
            TextField("用户名", text: $settings.snapshot.webdavUser)
                .textInputAutocapitalization(.never)
            SecureField("密码", text: $settings.snapshot.webdavPassword)
            TextField("备份路径", text: $settings.snapshot.webdavPath)
                .textInputAutocapitalization(.never)

            Button("上传当前配置到 WebDAV") {
                Task {
                    do {
                        let data = try settings.exportJSONData()
                        try await PiliWebDAVService.uploadBackup(data: data, settings: settings.snapshot)
                        toast("WebDAV 备份上传成功")
                    } catch { toast(error.localizedDescription) }
                }
            }
            Button("从 WebDAV 恢复配置") {
                Task {
                    do {
                        let data = try await PiliWebDAVService.downloadBackup(settings: settings.snapshot)
                        try settings.importJSONData(data)
                        toast("已从 WebDAV 恢复配置")
                    } catch { toast(error.localizedDescription) }
                }
            }
        }
    }

    private var toolsAndLogsSection: some View {
        Section("快速分享、存储与诊断日志") {
            Button("管理微信快速分享联系人组") {
                showGroupManager = true
            }
            NavigationLink("离线缓存管理（\(downloads.tasks.count)）") {
                PiliDownloadsView(store: store, workspace: workspace)
            }
            NavigationLink("内置浏览器（自动同步网页）") {
                PiliBuiltInBrowserView(urlString: "https://www.bilibili.com")
            }
            NavigationLink("我的评论历史与反诈检测") {
                PiliMyRepliesView()
            }
            NavigationLink("运行时诊断日志（\(logStore.entries.count) 条）") {
                PiliDiagnosticLogView()
            }
            Button("清理图片内存缓存") {
                PiliImageCache.shared.clearCache()
                toast("已清理图片缓存")
            }
            Button("恢复 PiliPlus 默认设置", role: .destructive) {
                settings.resetDefaults()
                toast("已恢复默认设置")
            }
        }
    }

    private func toast(_ msg: String) {
        statusBanner = msg
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.4) {
            if statusBanner == msg { statusBanner = nil }
        }
    }
}

// MARK: - Danmaku Cloud + Local Block Rules Editor

@MainActor
private struct PiliDanmakuBlockRulesView: View {
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var cloudRules: [PiliDanmakuBlockRule] = []
    @State private var kind: PiliDanmakuBlockRule.Kind = .keyword
    @State private var text = ""
    @State private var addToCloud = true
    @State private var message: String?

    var body: some View {
        List {
            Section("添加屏蔽规则") {
                Picker("规则类型", selection: $kind) {
                    ForEach(PiliDanmakuBlockRule.Kind.allCases, id: \.self) { k in
                        Text(k.title).tag(k)
                    }
                }
                TextField("输入屏蔽关键词 / 正则 / 用户Hash", text: $text)
                Toggle("同步保存到 B 站云端屏蔽词", isOn: $addToCloud)
                Button("添加规则") {
                    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !trimmed.isEmpty else { return }
                    settings.snapshot.localDanmakuRules.append(PiliDanmakuBlockRule(kind: kind, filter: trimmed))
                    text = ""
                    if addToCloud {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.addCloudDanmakuFilter(kind: kind, filter: trimmed)
                                cloudRules = (try? await PiliPlusAPIClient.shared.fetchCloudDanmakuFilters()) ?? cloudRules
                            } catch { message = error.localizedDescription }
                        }
                    }
                }
            }

            Section("本地屏蔽规则（\(settings.snapshot.localDanmakuRules.count)）") {
                ForEach(settings.snapshot.localDanmakuRules) { rule in
                    HStack {
                        Text(rule.kind.title).font(.caption).foregroundStyle(.secondary)
                        Text(rule.filter).font(.subheadline)
                    }
                    .swipeActions {
                        Button("删除", role: .destructive) {
                            settings.snapshot.localDanmakuRules.removeAll { $0.id == rule.id }
                        }
                    }
                }
            }

            Section("B 站云端屏蔽规则（\(cloudRules.count)）") {
                ForEach(cloudRules) { rule in
                    HStack {
                        Text(rule.kind.title).font(.caption).foregroundStyle(.secondary)
                        Text(rule.filter).font(.subheadline)
                    }
                    .swipeActions {
                        Button("删除", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.deleteCloudDanmakuFilter(ids: [rule.id])
                                cloudRules.removeAll { $0.id == rule.id }
                            }
                        }
                    }
                }
            }
            if let message { Text(message).font(.caption).foregroundStyle(.secondary) }
        }
        .navigationTitle("弹幕屏蔽管理")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            cloudRules = (try? await PiliPlusAPIClient.shared.fetchCloudDanmakuFilters()) ?? []
        }
    }
}

// MARK: - Diagnostic Log Viewer

@MainActor
private struct PiliDiagnosticLogView: View {
    @State private var logStore = PiliLogStore.shared

    var body: some View {
        List(logStore.entries) { entry in
            VStack(alignment: .leading, spacing: 3) {
                HStack {
                    Text(entry.level.rawValue)
                        .font(.caption2.bold())
                        .foregroundStyle(entry.level == .error ? Color.red : (entry.level == .warn ? Color.orange : Color.secondary))
                    Text("[\(entry.category)]").font(.caption2).foregroundStyle(.secondary)
                    Spacer()
                    Text(entry.timestamp, style: .time).font(.caption2).foregroundStyle(.secondary)
                }
                Text(entry.message).font(.caption)
            }
        }
        .navigationTitle("诊断日志")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                HStack {
                    Button("复制") {
                        UIPasteboard.general.string = logStore.exportText()
                    }
                    Button("清空", role: .destructive) {
                        logStore.clear()
                    }
                }
            }
        }
    }
}

@MainActor
private struct PiliHomeOrderEditorView: View {
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        List {
            ForEach(settings.orderedHomeCategories) { cat in
                Text(cat.rawValue)
            }
            .onMove { from, to in
                var cur = settings.orderedHomeCategories
                cur.move(fromOffsets: from, toOffset: to)
                settings.snapshot.homeCategoryOrder = cur.map(\.rawValue)
            }
        }
        .environment(\.editMode, .constant(.active))
        .navigationTitle("首页分类顺序")
        .navigationBarTitleDisplayMode(.inline)
    }
}
