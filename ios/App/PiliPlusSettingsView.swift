import SwiftUI
import UIKit
import UniformTypeIdentifiers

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
    @State private var newBlockedZone = ""
    @State private var newBlockedUP = ""
    @State private var newBlockedReply = ""
    @State private var newBlockedDynamic = ""
    @State private var statusBanner: String?
    @State private var showJSONImporter = false
    @State private var exportedJSONURL: PiliIdentifiedURL?
    @State private var pendingCleanupConfigURL: URL?
    @State private var sessionReloadDebounceTask: Task<Void, Never>?

    var body: some View {
        Form {
            Section {
                TextField("搜索设置项（例如：横屏、DASH、CDN、弹幕、过滤、WebDAV）", text: $searchQuery)
            }

            if matches(["appearance", "外观", "主题", "字体", "首页", "我的", "暗黑", "深色", "布局", "卡片", "刷新", "关注", "空间"]) {
                appearanceAndHomeSection
            }
            if matches(["play", "播放", "横屏", "竖屏", "全屏", "dash", "pip", "画质", "音质", "编码", "音频", "后台", "番剧", "倍速", "手势", "cdn", "网络", "超分", "音量", "亮度", "简介", "高能", "连播"]) {
                playbackSection
            }
            if matches(["sponsor", "空降", "跳过", "推广", "track", "userid"]) {
                sponsorBlockSection
            }
            if matches(["弹幕", "danmaku", "屏蔽", "字幕", "live", "直播", "sc", "hls", "flv", "superchat"]) {
                danmakuAndSubtitleSection
            }
            if matches(["过滤", "屏蔽", "首页", "推荐", "动态", "评论", "搜索", "隐私", "无痕", "游客", "反诈", "角标", "未读", "草稿", "折叠", "实况", "表情"]) {
                feedAndFilterSection
            }
            if matches(["webdav", "备份", "恢复", "同步"]) {
                webdavSection
            }
            if matches(["分享", "联系人", "下载", "缓存", "日志", "代理", "网络", "log", "存储", "关于", "重试", "buvid", "更新"]) {
                toolsAndLogsSection
            }
        }
        .navigationTitle("PiliPlus 全部设置")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showGroupManager) {
            PiliQuickShareGroupManagerSheet(store: store, workspace: workspace)
        }
        .sheet(item: $exportedJSONURL, onDismiss: {
            Self.cleanupExportedConfigTempFile(pendingCleanupConfigURL)
            pendingCleanupConfigURL = nil
        }) { item in
            PiliActivityShareSheet(items: [item.url])
        }
        .onDisappear {
            if sessionReloadDebounceTask != nil {
                sessionReloadDebounceTask?.cancel()
                sessionReloadDebounceTask = nil
                Task { await PiliPlusAPIClient.shared.reloadNetworkSession() }
            }
            if exportedJSONURL == nil, let pendingCleanupConfigURL {
                Self.cleanupExportedConfigTempFile(pendingCleanupConfigURL)
                self.pendingCleanupConfigURL = nil
            }
        }
        .fileImporter(
            isPresented: $showJSONImporter,
            allowedContentTypes: [.json],
            allowsMultipleSelection: false
        ) { result in
            if case .success(let urls) = result, let url = urls.first {
                let accessed = url.startAccessingSecurityScopedResource()
                defer { if accessed { url.stopAccessingSecurityScopedResource() } }
                let maxConfigBytes = 4 * 1024 * 1024
                if let fileSize = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize,
                   fileSize > maxConfigBytes {
                    toast("配置文件过大（超过 4 MB 上限）")
                    return
                }
                if let data = try? Data(contentsOf: url, options: .mappedIfSafe),
                   data.count <= maxConfigBytes {
                    do {
                        try settings.importJSONData(data)
                        toast("已从本地 JSON 导入配置")
                    } catch {
                        toast(error.localizedDescription)
                    }
                }
            }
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

    private func scheduleNetworkSessionReload() {
        sessionReloadDebounceTask?.cancel()
        sessionReloadDebounceTask = Task {
            do {
                try await Task.sleep(for: .milliseconds(400))
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            sessionReloadDebounceTask = nil
            await PiliPlusAPIClient.shared.reloadNetworkSession()
        }
    }

    private func matches(_ keywords: [String]) -> Bool {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if q.isEmpty { return true }
        return keywords.contains { $0.contains(q) || q.contains($0) }
    }

    private var appearanceAndHomeSection: some View {
        Section("外观、主题与页面布局") {
            NavigationLink("主题配色、纯黑模式、字号与首页排序") {
                PiliAppearanceThemeView()
            }
            Picker("默认启动页签", selection: $settings.snapshot.defaultStartSectionRaw) {
                Text("首页").tag("首页")
                Text("动态").tag("动态")
                Text("我的").tag("我的")
            }
            Toggle("在「我的」展示微信快捷分享分组", isOn: $settings.snapshot.showMineQuickShareSection)
            Toggle("在「我的」展示片库与工具入口", isOn: $settings.snapshot.showMineToolsSection)
            Toggle("显示 AI 视频总结卡片", isOn: $settings.snapshot.enableAISummary)
            Toggle("番剧索引展示追番时间表入口", isOn: $settings.snapshot.showBangumiTimeline)
            Toggle("使用外置浏览器打开网页链接", isOn: $settings.snapshot.openLinksInExternalBrowser)
            Toggle("视频链接优先移动端 H5 页面", isOn: $settings.snapshot.useMobileVideoPage)
            Toggle("首页显示悬浮刷新按钮", isOn: $settings.snapshot.showRefreshFAB)
            Toggle("首页/搜索展示推荐热词入口", isOn: $settings.snapshot.showHotRcmd)
            Toggle("过滤无营养默认简介文案", isOn: $settings.snapshot.filterIntro)
            Picker("UP 主空间默认页签", selection: $settings.snapshot.defaultMemberTabRaw) {
                Text("主页概览").tag("home")
                Text("投稿").tag("contribute")
                Text("动态").tag("dynamics")
                Text("收藏").tag("favorite")
            }
            Toggle("UP 主空间展示「小店/商品」页签", isOn: $settings.snapshot.showMemberShop)
            Picker("关注列表默认排序", selection: $settings.snapshot.followOrderTypeRaw) {
                Text("按最近常看").tag("attention")
                Text("按关注时间").tag("time")
            }
        }
    }

    private var playbackSection: some View {
        Section("播放器、全屏横屏与音视频流") {
            Picker("全屏默认屏幕方向", selection: $settings.snapshot.fullscreenOrientationModeRaw) {
                ForEach(PiliFullscreenOrientationMode.allCases) { mode in
                    Text(mode.title).tag(mode.rawValue)
                }
            }
            Toggle("开播自动进入全屏", isOn: $settings.snapshot.autoFullscreen)
            Toggle("播完自动退出全屏", isOn: $settings.snapshot.autoExitFullscreen)
            Picker("默认画面填充比例", selection: $settings.snapshot.videoFitModeRaw) {
                ForEach(PiliVideoFitMode.allCases) { fit in
                    Text(fit.title).tag(fit.rawValue)
                }
            }
            Picker("默认连播与循环模式", selection: $settings.snapshot.playRepeatModeRaw) {
                ForEach(PiliPlayRepeatMode.allCases) { mode in
                    Text(mode.title).tag(mode.rawValue)
                }
            }
            Toggle("多P视频从最后一P倒序开播", isOn: $settings.snapshot.reversePlayStartFirst)
            Toggle("详情页显示续播/下一P提示", isOn: $settings.snapshot.showContinuePartPrompt)
            Toggle("双击左右侧快进/快退", isOn: $settings.snapshot.doubleTapSeekEnabled)
            if settings.snapshot.doubleTapSeekEnabled {
                Stepper("双击快进/退步长：\(Int(settings.snapshot.doubleTapSeekSeconds)) 秒", value: $settings.snapshot.doubleTapSeekSeconds, in: 3...30, step: 1)
            }
            Toggle("反转上下滑全屏手势方向", isOn: $settings.snapshot.reverseFullscreenGesture)
            NavigationLink("倍速预设与长按倍速 (\(String(format: "%.2gx", settings.snapshot.longPressRate)))") {
                PiliPlaybackSpeedEditorView()
            }
            Toggle("全屏显示锁屏按钮", isOn: $settings.snapshot.showFullscreenLockButton)
            Toggle("全屏显示截图按钮", isOn: $settings.snapshot.showFullscreenScreenshotButton)
            Toggle("全屏顶部显示电量与时间", isOn: $settings.snapshot.showFullscreenBatteryTime)
            Toggle("全屏显示点赞/投币/收藏快捷键", isOn: $settings.snapshot.showFullscreenActionButtons)
            Toggle("播放器顶部显示实时在看人数", isOn: $settings.snapshot.showOnlineWatchingCount)
            Toggle("显示视频争议/提醒横幅", isOn: $settings.snapshot.showVideoWarningBanner)

            Toggle("优先使用 DASH 音视频分离高清流", isOn: $settings.snapshot.preferDASH)
            Picker("Wi-Fi 默认视频画质", selection: $settings.snapshot.defaultQuality) {
                Text("1080P60").tag(116)
                Text("1080P+").tag(112)
                Text("1080P").tag(80)
                Text("720P").tag(64)
                Text("480P").tag(32)
            }
            Picker("移动网络默认画质", selection: $settings.snapshot.cellularQuality) {
                Text("1080P").tag(80)
                Text("720P").tag(64)
                Text("480P").tag(32)
                Text("360P").tag(16)
            }
            Picker("Wi-Fi 优先视频编码", selection: Binding(
                get: { settings.preferredCodec },
                set: { settings.preferredCodec = $0 }
            )) {
                ForEach(PiliVideoCodec.allCases) { c in
                    Text(c.title).tag(c)
                }
            }
            Picker("移动网络优先编码", selection: $settings.snapshot.cellularCodecRaw) {
                ForEach(PiliVideoCodec.allCases) { c in
                    Text(c.title).tag(c.rawValue)
                }
            }
            Picker("Wi-Fi 优先音质", selection: Binding(
                get: { settings.preferredAudioQuality },
                set: { settings.preferredAudioQuality = $0 }
            )) {
                ForEach(PiliAudioQualityOption.allCases) { a in
                    Text(a.title).tag(a)
                }
            }
            Picker("移动网络优先音质", selection: $settings.snapshot.cellularAudioQualityRaw) {
                ForEach(PiliAudioQualityOption.allCases) { a in
                    Text(a.title).tag(a.rawValue)
                }
            }
            NavigationLink("CDN 测速与优选节点（\(settings.snapshot.preferredCDN.isEmpty ? "自动" : settings.snapshot.preferredCDN)）") {
                PiliCDNSpeedTestView()
            }
            Toggle("音频流忽略自定义 CDN 域名", isOn: $settings.snapshot.audioIgnoreCDN)
            Toggle("免登录尝试请求 1080P", isOn: $settings.snapshot.noLogin1080P)
            Toggle("运营商免流/免广告专线兼容", isOn: $settings.snapshot.freeFlowSupport)
            Toggle("进入详情页自动播放", isOn: $settings.snapshot.autoPlay)
            Toggle("开启后台音频播放 & 锁屏控制", isOn: $settings.snapshot.backgroundAudioEnabled)
            Toggle("支持画中画 (PiP) 自动切换", isOn: $settings.snapshot.autoPiPEnabled)
            Toggle("默认纯音频模式", isOn: $settings.snapshot.audioOnlyDefault)
            Toggle("跳过番剧片头（约 85 秒）", isOn: $settings.snapshot.skipBangumiOPED)
            Toggle("超分辨率锐化增强 (UnsharpMask)", isOn: $settings.snapshot.enableSuperResolution)
            if settings.snapshot.enableSuperResolution {
                HStack {
                    Text("锐化强度：\(String(format: "%.2f", settings.snapshot.superResolutionStrength))")
                    Slider(value: $settings.snapshot.superResolutionStrength, in: 0.2...1.5, step: 0.05)
                }
            }
            Toggle("音频响度均衡 (Loudnorm)", isOn: $settings.snapshot.enableLoudnorm)
            Toggle("进度条高能弹幕热力曲线", isOn: $settings.snapshot.showHighEnergyCurve)
            Toggle("非全屏时常驻底部细进度条", isOn: $settings.snapshot.btmProgressAlwaysShow)
            HStack {
                Text("最大音量增益上限：\(Int(settings.snapshot.maxVolumeScale * 100))%")
                    .font(.caption)
                Slider(value: $settings.snapshot.maxVolumeScale, in: 1.0...3.0, step: 0.25)
            }
            Toggle("投币时默认同时点赞", isOn: $settings.snapshot.coinWithLike)
            Toggle("允许竖屏视频全屏垂直展开", isOn: $settings.snapshot.enableVerticalExpand)
            Toggle("长按显示播放器控制层", isOn: $settings.snapshot.enableLongShowControl)
            Toggle("长按视频自动进入预设倍速", isOn: $settings.snapshot.enableAutoLongPressSpeed)
            Toggle("横向拖动按相对进度滑动", isOn: $settings.snapshot.useRelativeSlide)
            Stepper("滑动全长对应时长：\(settings.snapshot.sliderDuration) 秒", value: $settings.snapshot.sliderDuration, in: 30...300, step: 15)
            Toggle("上下滑动调节音量与亮度", isOn: $settings.snapshot.enableSlideVolumeBrightness)
            Toggle("上下滑动快捷进退全屏", isOn: $settings.snapshot.enableSlideFS)
            Toggle("调节亮度时同步修改系统亮度", isOn: $settings.snapshot.setSystemBrightness)
            Toggle("展开评论回复时自动缩小播放器", isOn: $settings.snapshot.enableShrinkVideoSize)
            Toggle("视频详情页强制深色模式", isOn: $settings.snapshot.darkVideoPage)
            Toggle("进入视频详情页默认展示评论区", isOn: $settings.snapshot.defaultShowComment)
            Toggle("视频详情页默认展开完整简介", isOn: $settings.snapshot.alwaysExpandIntroPanel)
            Toggle("展示看点分段 / 章节标记", isOn: $settings.snapshot.showViewPoints)
            Toggle("详情页底部展示相关推荐视频", isOn: $settings.snapshot.showRelatedVideo)
            Toggle("开启详情页与合集/播单自动连播", isOn: $settings.snapshot.enablePlayAll)
            Toggle("切入后台或休眠继续播放音频", isOn: $settings.snapshot.continuePlayInBackground)
            Toggle("返回时直接退出（不二次折叠面板）", isOn: $settings.snapshot.directExitOnBack)
            Toggle("缓存单视频音视频流信息加速重进", isOn: $settings.snapshot.cachePlayInfo)
            Toggle("仅当前会话临时生效画质/倍速偏好", isOn: $settings.snapshot.tempPlayerConf)
            HStack {
                Text("默认播放器输出音量：\(Int(settings.snapshot.playerVolume * 100))%")
                    .font(.caption)
                Slider(value: $settings.snapshot.playerVolume, in: 0.1...1.0, step: 0.05)
            }
        }
    }

    private var sponsorBlockSection: some View {
        Section("空降助手（SponsorBlock）") {
            Toggle("启用空降助手", isOn: $settings.snapshot.sponsorBlockEnabled)
            TextField("服务端地址", text: $settings.snapshot.sponsorBlockServer)
                .keyboardType(.URL)
                .textInputAutocapitalization(.never)
            HStack {
                Text("最短生效片段阈值：\(String(format: "%.1fs", settings.snapshot.sponsorBlockMinDuration))")
                    .font(.caption)
                Slider(value: $settings.snapshot.sponsorBlockMinDuration, in: 0.0...5.0, step: 0.5)
            }
            Toggle("在进度条渲染空降段落配色条", isOn: $settings.snapshot.sponsorBlockBarColorsEnabled)
            Toggle("自动跳过时弹出提示条", isOn: $settings.snapshot.sponsorBlockToastEnabled)
            Toggle("上报跳过统计 (viewedVideoTime)", isOn: $settings.snapshot.sponsorBlockTrackEnabled)
            TextField("自定义提交 UserID（留空自动生成）", text: $settings.snapshot.sponsorBlockUserID)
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
        Section("弹幕、字幕与直播") {
            Toggle("默认开启弹幕", isOn: $settings.snapshot.danmakuEnabled)
            Toggle("合并重复弹幕", isOn: $settings.snapshot.danmakuMergeDuplicates)
            Toggle("彩色弹幕渲染", isOn: $settings.snapshot.danmakuColorfulEnabled)
            Toggle("屏蔽滚动弹幕", isOn: $settings.snapshot.danmakuBlockScroll)
            Toggle("屏蔽顶部弹幕", isOn: $settings.snapshot.danmakuBlockTop)
            Toggle("屏蔽底部弹幕", isOn: $settings.snapshot.danmakuBlockBottom)
            Toggle("屏蔽彩色弹幕", isOn: $settings.snapshot.danmakuBlockColor)
            Toggle("屏蔽游客弹幕", isOn: $settings.snapshot.danmakuBlockGuest)
            Toggle("屏蔽高级特效弹幕", isOn: $settings.snapshot.danmakuBlockAdvanced)
            Stepper("弹幕最低权重屏蔽：\(settings.snapshot.danmakuMinWeight)", value: $settings.snapshot.danmakuMinWeight, in: 0...10, step: 1)
            Toggle("开启弹幕描边/高对比阴影", isOn: $settings.snapshot.danmakuStrokeEnabled)
            VStack(alignment: .leading) {
                Text("竖屏弹幕字号：\(String(format: "%.2fx", settings.snapshot.danmakuFontScale)) · 行高：\(String(format: "%.1fx", settings.snapshot.danmakuLineHeight))")
                    .font(.caption)
                Slider(value: $settings.snapshot.danmakuFontScale, in: 0.7...1.6, step: 0.05)
                Slider(value: $settings.snapshot.danmakuLineHeight, in: 1.0...2.0, step: 0.1)
            }
            VStack(alignment: .leading) {
                Text("全屏独立弹幕缩放：\(String(format: "%.2fx", settings.snapshot.fullscreenDanmakuFontScale)) · 不透明度：\(Int(settings.snapshot.danmakuOpacity * 100))%")
                    .font(.caption)
                Slider(value: $settings.snapshot.fullscreenDanmakuFontScale, in: 0.8...1.8, step: 0.05)
                Slider(value: $settings.snapshot.danmakuOpacity, in: 0.2...1.0, step: 0.05)
            }
            Toggle("海量弹幕模式（开启后允许弹幕重叠）", isOn: $settings.snapshot.danmakuMassiveMode)
            Toggle("固定弹幕独立字号（否则跟随滚动缩放）", isOn: $settings.snapshot.danmakuFixedV)
            Toggle("静止弹幕防溢出自动转滚动", isOn: $settings.snapshot.danmakuStatic2Scroll)
            Toggle("画中画 (PiP) 模式隐藏弹幕", isOn: $settings.snapshot.pipNoDanmaku)
            Picker("弹幕字体粗细", selection: $settings.snapshot.danmakuFontWeightRaw) {
                Text("常规").tag(4)
                Text("中等").tag(5)
                Text("半粗").tag(6)
            }
            HStack {
                Text("弹幕描边宽度：\(String(format: "%.1f", settings.snapshot.danmakuStrokeWidth))pt")
                    .font(.caption)
                Slider(value: $settings.snapshot.danmakuStrokeWidth, in: 0.5...3.0, step: 0.25)
            }
            Stepper("静态弹幕停留时长：\(String(format: "%.1fs", settings.snapshot.danmakuStaticDuration))", value: $settings.snapshot.danmakuStaticDuration, in: 2.0...8.0, step: 0.5)
            VStack(alignment: .leading) {
                Text("显示区域：\(Int(settings.snapshot.danmakuDisplayArea * 100))% · 滚动耗时：\(String(format: "%.1fs", settings.snapshot.danmakuSpeed))")
                    .font(.caption)
                Slider(value: $settings.snapshot.danmakuDisplayArea, in: 0.25...1.0, step: 0.05)
                Slider(value: $settings.snapshot.danmakuSpeed, in: 3.5...12.0, step: 0.5)
            }
            NavigationLink("弹幕云端与本地屏蔽规则（\(settings.snapshot.localDanmakuRules.count)）") {
                PiliDanmakuBlockRulesView()
            }
            Toggle("默认加载 CC 字幕", isOn: $settings.snapshot.subtitleEnabled)
            Picker("默认字幕语言策略", selection: $settings.snapshot.subtitlePrefRaw) {
                ForEach(PiliSubtitleLangPref.allCases) { pref in
                    Text(pref.title).tag(pref.rawValue)
                }
            }
            Stepper("字幕字号：\(Int(settings.snapshot.subtitleFontSize))pt", value: $settings.snapshot.subtitleFontSize, in: 11...26, step: 1)
            HStack {
                Text("字幕底栏遮罩不透明度：\(Int(settings.snapshot.subtitleBgOpacity * 100))%")
                    .font(.caption)
                Slider(value: $settings.snapshot.subtitleBgOpacity, in: 0...0.9, step: 0.05)
            }
            Stepper("字幕距底部边距：\(Int(settings.snapshot.subtitleBottomMargin))pt", value: $settings.snapshot.subtitleBottomMargin, in: 0...180, step: 4)
            HStack {
                Text("直播 SC 展示时长倍率：\(String(format: "%.1fx", settings.snapshot.superChatDurationScale))")
                    .font(.caption)
                Slider(value: $settings.snapshot.superChatDurationScale, in: 0.5...2.0, step: 0.1)
            }
            Stepper("全屏 SC 面板宽度：\(Int(settings.snapshot.fullScreenSCWidth))pt", value: $settings.snapshot.fullScreenSCWidth, in: 180...360, step: 10)
            HStack {
                Text("全屏 SC 背景不透明度：\(Int(settings.snapshot.fullScreenSCOpacity * 100))%")
                    .font(.caption)
                Slider(value: $settings.snapshot.fullScreenSCOpacity, in: 0.3...1.0, step: 0.05)
            }
            HStack {
                Text("全屏 SC 缩放：\(String(format: "%.2fx", settings.snapshot.fullScreenSCScale))")
                    .font(.caption)
                Slider(value: $settings.snapshot.fullScreenSCScale, in: 0.75...1.3, step: 0.05)
            }
            Picker("Wi-Fi 直播默认画质", selection: $settings.snapshot.liveQuality) {
                Text("原画 (10000)").tag(10000)
                Text("蓝光 (400)").tag(400)
                Text("超清 (250)").tag(250)
                Text("高清 (150)").tag(150)
                Text("流畅 (80)").tag(80)
            }
            Picker("移动网络直播画质", selection: $settings.snapshot.liveQualityCellular) {
                Text("蓝光 (400)").tag(400)
                Text("超清 (250)").tag(250)
                Text("高清 (150)").tag(150)
                Text("流畅 (80)").tag(80)
            }
            Toggle("进入直播间自动佩戴对应主播粉丝牌", isOn: $settings.snapshot.autoWearLiveMedal)
            Toggle("直播间默认开启弹幕显示", isOn: $settings.snapshot.enableShowLiveDanmaku)
            Picker("直播默认流协议", selection: $settings.snapshot.liveStreamFormatRaw) {
                Text("HLS (m3u8)").tag("hls")
                Text("FLV 兼容").tag("flv")
            }
            Toggle("允许点击画面弹幕弹出操作菜单", isOn: $settings.snapshot.enableTapDm)
            Toggle("允许拖拽字幕调整显示高度", isOn: $settings.snapshot.enableDragSubtitle)
            Stepper("字幕水平安全边距：\(Int(settings.snapshot.subtitlePaddingH))pt", value: $settings.snapshot.subtitlePaddingH, in: 4...48, step: 2)
            HStack {
                Text("字幕描边宽度：\(String(format: "%.1fpt", settings.snapshot.subtitleStrokeWidth))")
                    .font(.caption)
                Slider(value: $settings.snapshot.subtitleStrokeWidth, in: 0...3.0, step: 0.25)
            }
            HStack {
                Text("全屏字幕独立缩放：\(String(format: "%.2fx", settings.snapshot.subtitleFontScaleFS))")
                    .font(.caption)
                Slider(value: $settings.snapshot.subtitleFontScaleFS, in: 0.8...1.8, step: 0.05)
            }
            Picker("字幕字重", selection: $settings.snapshot.subtitleFontWeightRaw) {
                Text("常规").tag("regular")
                Text("中等").tag("medium")
                Text("粗体").tag("bold")
            }
            Toggle("全屏播放显示醒目留言 (SC)", isOn: $settings.snapshot.enableFullScreenSC)
            Picker("醒目留言展示位置", selection: $settings.snapshot.superChatDisplayModeRaw) {
                Text("飘屏 + 列表").tag("both")
                Text("仅飘屏").tag("overlay")
                Text("仅列表").tag("list")
            }
        }
    }

    private var feedAndFilterSection: some View {
        Section("推荐源、内容过滤与搜索评论偏好") {
            Picker("首页推荐来源", selection: $settings.snapshot.recommendSourceRaw) {
                ForEach(PiliRecommendSource.allCases) { src in
                    Text(src.title).tag(src.rawValue)
                }
            }
            Toggle("刷新保留上一屏推荐并插入分割线", isOn: $settings.snapshot.keepPreviousRecommend)
            Toggle("显示「上次看到这里」分割线", isOn: $settings.snapshot.showLastReadDivider)
            Toggle("首页推荐对已关注 UP 主免过滤", isOn: $settings.snapshot.exemptFollowedUPs)
            Toggle("对视频相关推荐也应用过滤规则", isOn: $settings.snapshot.applyFilterToRelated)
            Stepper("最低点赞率过滤：\(String(format: "%.1f%%", settings.snapshot.minLikeRatioPercent))", value: $settings.snapshot.minLikeRatioPercent, in: 0...10, step: 0.5)
            Stepper("最低播放量过滤：\(settings.snapshot.minViewCount)", value: $settings.snapshot.minViewCount, in: 0...100000, step: 1000)

            Toggle("游客模式（不带凭证加载推荐）", isOn: Binding(
                get: { PiliPlusCredentialStore.shared.guestMode },
                set: { PiliPlusCredentialStore.shared.guestMode = $0 }
            ))
            Toggle("推荐请求匿名脱敏模式", isOn: $settings.snapshot.anonymousForRecommend)
            Toggle("无痕播放（播放不写入历史）", isOn: Binding(
                get: { PiliPlusCredentialStore.shared.incognitoPlay },
                set: { PiliPlusCredentialStore.shared.incognitoPlay = $0 }
            ))
            Toggle("自动过滤黑名单 UP 主视频", isOn: $settings.snapshot.filterBlacklistedUPs)
            Toggle("屏蔽带货动态", isOn: $settings.snapshot.hideGoodsDynamics)
            Toggle("屏蔽带货/导购评论", isOn: $settings.snapshot.hideGoodsComments)
            Toggle("展示视频评论区", isOn: $settings.snapshot.showVideoReplies)
            Toggle("展示番剧点评/评论区", isOn: $settings.snapshot.showBangumiReplies)
            Toggle("评论区展示头像框/装扮", isOn: $settings.snapshot.showDecorate)
            Toggle("评论区展示粉丝牌", isOn: $settings.snapshot.showMedal)
            Toggle("楼中楼二级评论默认按时间排序", isOn: $settings.snapshot.reply2SortByTime)
            Stepper("长评论默认折叠行数：\(settings.snapshot.replyFoldLines) 行", value: $settings.snapshot.replyFoldLines, in: 2...12, step: 1)
            Stepper("评论最大 @ 数量限制：\(settings.snapshot.replyMaxAtCount)", value: $settings.snapshot.replyMaxAtCount, in: 0...10, step: 1)
            Toggle("屏蔽纯 @ 他人的无意义评论", isOn: $settings.snapshot.replyBlockAtOnly)
            Toggle("屏蔽复制粘贴视频简介的评论", isOn: $settings.snapshot.replyBlockCopyDesc)
            Toggle("发布评论后自动自检阿瓦隆可见性", isOn: $settings.snapshot.autoCheckReplyAntiFraud)
            Toggle("记录我的历史评论便于自查", isOn: $settings.snapshot.recordMyReplies)

            Toggle("自动检查未读动态数", isOn: $settings.snapshot.checkDynamicUnread)
            Toggle("动态页使用双列瀑布流布局", isOn: $settings.snapshot.dynamicWaterfallEnabled)
            Toggle("动态页顶部显示正在直播 UP 栏", isOn: $settings.snapshot.showLiveDynamicsBar)
            Toggle("动态页显示全部 UP 筛选条", isOn: $settings.snapshot.showDynamicsAllUPBar)
            Toggle("动态详情展示争议提醒横幅", isOn: $settings.snapshot.showDynamicDisputeBanner)
            Toggle("发布动态后自动自检可见性", isOn: $settings.snapshot.autoCheckDynamicAntiFraud)
            Picker("评论区默认排序", selection: $settings.snapshot.replySortTypeRaw) {
                Text("按热度").tag("hot")
                Text("按时间").tag("time")
            }
            Toggle("自动保存未发送的评论草稿", isOn: $settings.snapshot.saveReplyDraft)
            Stepper("评论防误触折叠深度：\(settings.snapshot.replyFoldDepth) 层", value: $settings.snapshot.replyFoldDepth, in: 1...8, step: 1)
            Toggle("长按表情显示大表情预览提示", isOn: $settings.snapshot.enableEmoteTooltip)
            Picker("动态默认首屏分类", selection: $settings.snapshot.defaultDynamicTypeRaw) {
                ForEach(PiliDynamicCategory.allCases) { cat in
                    Text(cat.title).tag(cat.rawValue)
                }
            }
            Stepper("动态未读检查周期：\(settings.snapshot.dynamicPollMinutes) 分钟", value: $settings.snapshot.dynamicPollMinutes, in: 1...30, step: 1)
            Toggle("动态列表卡片展示最新热评/互动摘要", isOn: $settings.snapshot.showDynInteraction)
            Toggle("动态卡片底部显示一键转发/赞操作栏", isOn: $settings.snapshot.showDynActionBar)
            Picker("动态 UP 主筛选面板位置", selection: $settings.snapshot.upPanelPositionRaw) {
                Text("顶部横向").tag("top")
                Text("左侧边栏").tag("left")
            }
            Picker("动态未读角标样式", selection: $settings.snapshot.dynamicBadgeModeRaw) {
                Text("数字").tag("number")
                Text("红点").tag("dot")
                Text("隐藏").tag("hidden")
            }
            Picker("消息中心未读角标样式", selection: $settings.snapshot.msgBadgeModeRaw) {
                Text("数字").tag("number")
                Text("红点").tag("dot")
                Text("隐藏").tag("hidden")
            }
            TextField("消息未读统计类型（逗号分隔）", text: $settings.snapshot.msgUnreadTypesRaw)
                .textInputAutocapitalization(.never)
            Toggle("支持保存动态 LivePhoto 实况图", isOn: $settings.snapshot.enableLivePhotoSave)
            Toggle("静默保存图片（不弹窗二次确认）", isOn: $settings.snapshot.silentDownImg)
            Toggle("大图查看支持长按弹出菜单", isOn: $settings.snapshot.enableImgMenu)

            Toggle("搜索页显示全站热搜榜", isOn: $settings.snapshot.showHotSearchRank)
            Toggle("搜索页显示搜索发现", isOn: $settings.snapshot.showSearchDiscover)
            Toggle("搜索框加载默认热词", isOn: $settings.snapshot.showSearchDefaultWord)
            Toggle("输入时联想搜索建议", isOn: $settings.snapshot.showSearchSuggest)
            Toggle("记录本地搜索历史", isOn: $settings.snapshot.recordSearchHistory)
            Toggle("消息中心隐藏「收到的赞」页签", isOn: $settings.snapshot.disableLikeMeFeed)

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
                    Text("标题屏蔽：\(kw)").font(.caption)
                        .swipeActions { Button("删除", role: .destructive) { settings.snapshot.blockedTitleKeywords.removeAll { $0 == kw } } }
                }
            }

            HStack {
                TextField("添加分区名屏蔽词...", text: $newBlockedZone)
                Button("添加") {
                    let kw = newBlockedZone.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !kw.isEmpty else { return }
                    settings.snapshot.blockedZoneKeywords.append(kw)
                    newBlockedZone = ""
                }
            }
            if !settings.snapshot.blockedZoneKeywords.isEmpty {
                ForEach(settings.snapshot.blockedZoneKeywords, id: \.self) { kw in
                    Text("分区屏蔽：\(kw)").font(.caption)
                        .swipeActions { Button("删除", role: .destructive) { settings.snapshot.blockedZoneKeywords.removeAll { $0 == kw } } }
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
            if !settings.snapshot.blockedUPNames.isEmpty {
                ForEach(settings.snapshot.blockedUPNames, id: \.self) { up in
                    Text("UP主屏蔽：\(up)").font(.caption)
                        .swipeActions { Button("删除", role: .destructive) { settings.snapshot.blockedUPNames.removeAll { $0 == up } } }
                }
            }

            HStack {
                TextField("添加评论屏蔽关键词...", text: $newBlockedReply)
                Button("添加") {
                    let kw = newBlockedReply.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !kw.isEmpty else { return }
                    settings.snapshot.replyBlockedKeywords.append(kw)
                    newBlockedReply = ""
                }
            }
            HStack {
                TextField("添加动态屏蔽关键词...", text: $newBlockedDynamic)
                Button("添加") {
                    let kw = newBlockedDynamic.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !kw.isEmpty else { return }
                    settings.snapshot.blockedDynamicKeywords.append(kw)
                    newBlockedDynamic = ""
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
        Section("下载、网络代理与诊断日志") {
            Button("管理微信快速分享联系人组") {
                showGroupManager = true
            }
            Stepper("最大同时离线缓存任务数：\(settings.snapshot.maxConcurrentDownloads)", value: $settings.snapshot.maxConcurrentDownloads, in: 1...5, step: 1)
            Stepper("封面图请求质量：\(settings.snapshot.imageQualityPercent)%", value: $settings.snapshot.imageQualityPercent, in: 40...100, step: 10)
            Stepper("最大本地缓存上限：\(settings.snapshot.maxCacheSizeMB) MB", value: $settings.snapshot.maxCacheSizeMB, in: 256...8192, step: 256)
            Stepper("网络请求超时：\(settings.snapshot.networkTimeoutSeconds) 秒", value: $settings.snapshot.networkTimeoutSeconds, in: 5...60, step: 1)
                .onChange(of: settings.snapshot.networkTimeoutSeconds) { _, _ in
                    scheduleNetworkSessionReload()
                }
            TextField("HTTP 代理地址 (host:port，留空直连)", text: $settings.snapshot.customProxyHostPort)
                .textInputAutocapitalization(.never)
                .onChange(of: settings.snapshot.customProxyHostPort) { _, _ in
                    scheduleNetworkSessionReload()
                }
            Stepper("弱网自动重试次数：\(settings.snapshot.networkRetryCount) 次", value: $settings.snapshot.networkRetryCount, in: 0...5, step: 1)
            Stepper("弱网重试间隔：\(String(format: "%.1fs", settings.snapshot.networkRetryDelaySeconds))", value: $settings.snapshot.networkRetryDelaySeconds, in: 0.5...5.0, step: 0.5)
            TextField("自定义 BUVID（留空自动通过 SPI 获取）", text: $settings.snapshot.customBuvid)
                .textInputAutocapitalization(.never)
            Toggle("记录网络/接口运行诊断日志", isOn: $settings.snapshot.enableRuntimeLog)
            Toggle("启动时自动检查上游 Release 更新", isOn: $settings.snapshot.autoCheckUpstreamUpdate)
            Button("导出本地 JSON 配置备份") {
                if let data = try? settings.exportJSONData() {
                    Self.cleanupExportedConfigTempFile(pendingCleanupConfigURL)
                    let legacyURL = FileManager.default.temporaryDirectory.appendingPathComponent("PiliPlus_Config.json")
                    Self.cleanupExportedConfigTempFile(legacyURL)
                    let url = FileManager.default.temporaryDirectory
                        .appendingPathComponent("PiliPlus_Config_\(UUID().uuidString.prefix(8)).json")
                    try? data.write(to: url, options: [.atomic, .completeFileProtection])
                    pendingCleanupConfigURL = url
                    exportedJSONURL = PiliIdentifiedURL(url: url)
                }
            }
            Button("从本地 JSON 文件恢复配置") {
                showJSONImporter = true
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
            NavigationLink("关于 PiliPlus 与上游更新检查") {
                PiliAboutView()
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

    private static func cleanupExportedConfigTempFile(_ url: URL?) {
        guard let url, url.isFileURL else { return }
        let fm = FileManager.default
        let tmpRoot = fm.temporaryDirectory.standardizedFileURL.resolvingSymlinksInPath().path
        let targetPath = url.standardizedFileURL.resolvingSymlinksInPath().path
        let prefix = tmpRoot.hasSuffix("/") ? tmpRoot : (tmpRoot + "/")
        guard targetPath.hasPrefix(prefix),
              url.lastPathComponent.hasPrefix("PiliPlus_Config") else { return }
        try? fm.removeItem(atPath: targetPath)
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
struct PiliDiagnosticLogView: View {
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
