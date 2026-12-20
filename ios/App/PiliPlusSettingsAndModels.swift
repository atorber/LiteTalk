import AVFoundation
import Foundation
import Observation
import SwiftUI
import UIKit

// MARK: - Diagnostic Log Store (log_table)

struct PiliLogEntry: Identifiable, Hashable, Codable, Sendable {
    enum Level: String, Codable, CaseIterable, Sendable {
        case info = "INFO"
        case warn = "WARN"
        case error = "ERROR"
    }

    let id: UUID
    let timestamp: Date
    let level: Level
    let category: String
    let message: String

    init(level: Level = .info, category: String, message: String) {
        self.id = UUID()
        self.timestamp = Date()
        self.level = level
        self.category = category
        self.message = message
    }
}

@MainActor
@Observable
final class PiliLogStore {
    static let shared = PiliLogStore()

    private(set) var entries: [PiliLogEntry] = []
    private let maxEntries = 300

    private init() {}

    func log(_ level: PiliLogEntry.Level = .info, category: String, _ message: String) {
        entries.insert(PiliLogEntry(level: level, category: category, message: message), at: 0)
        if entries.count > maxEntries {
            entries.removeLast(entries.count - maxEntries)
        }
    }

    func clear() {
        entries.removeAll()
    }

    func exportText() -> String {
        let df = ISO8601DateFormatter()
        return entries.reversed().map { item in
            "[\(df.string(from: item.timestamp))] [\(item.level.rawValue)] [\(item.category)] \(item.message)"
        }.joined(separator: "\n")
    }
}

// MARK: - Danmaku Block Rules

struct PiliDanmakuBlockRule: Identifiable, Codable, Hashable, Sendable {
    enum Kind: Int, Codable, CaseIterable, Sendable {
        case keyword = 0
        case regex = 1
        case userHash = 2

        var title: String {
            switch self {
            case .keyword: "关键词"
            case .regex: "正则"
            case .userHash: "用户"
            }
        }
    }

    var id: String
    var kind: Kind
    var filter: String
    var comment: String

    init(id: String = UUID().uuidString, kind: Kind, filter: String, comment: String = "") {
        self.id = id
        self.kind = kind
        self.filter = filter
        self.comment = comment
    }
}

// MARK: - SponsorBlock Settings

enum PiliSponsorAction: String, Codable, CaseIterable, Sendable {
    case autoSkip = "autoSkip"
    case manualSkip = "manualSkip"
    case mute = "mute"
    case showOnly = "showOnly"
    case ignore = "ignore"

    var title: String {
        switch self {
        case .autoSkip: "自动跳过"
        case .manualSkip: "显示跳过按钮"
        case .mute: "仅静音片段"
        case .showOnly: "仅进度条标记"
        case .ignore: "忽略"
        }
    }
}

enum PiliSponsorCategory: String, Codable, CaseIterable, Identifiable, Sendable {
    case sponsor
    case selfpromo
    case interaction
    case intro
    case outro
    case preview
    case musicOfftopic = "music_offtopic"
    case poiHighlight = "poi_highlight"
    case filler

    var id: String { rawValue }

    var title: String {
        switch self {
        case .sponsor: "恰饭推广"
        case .selfpromo: "无偿自我推广"
        case .interaction: "三连/订阅提醒"
        case .intro: "片头/过场"
        case .outro: "片尾/鸣谢"
        case .preview: "预告/回顾"
        case .musicOfftopic: "非音乐片段"
        case .poiHighlight: "精彩时刻/跳转点"
        case .filler: "闲聊灌水"
        }
    }

    var colorHex: UInt32 {
        switch self {
        case .sponsor: 0x00D400
        case .selfpromo: 0xFFFF00
        case .interaction: 0xCC00FF
        case .intro: 0x00FFFF
        case .outro: 0x0202ED
        case .preview: 0x008FD6
        case .musicOfftopic: 0xFF9900
        case .poiHighlight: 0xFF1684
        case .filler: 0x7300FF
        }
    }
}

// MARK: - Video Codec & Audio Quality

enum PiliVideoCodec: Int, Codable, CaseIterable, Identifiable, Sendable {
    case avc = 7
    case hevc = 12
    case av1 = 13

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .avc: "AVC / H.264（兼容性最佳）"
        case .hevc: "HEVC / H.265（高画质省流）"
        case .av1: "AV1（硬件支持优先）"
        }
    }

    var shortTitle: String {
        switch self {
        case .avc: "AVC"
        case .hevc: "HEVC"
        case .av1: "AV1"
        }
    }
}

enum PiliAudioQualityOption: Int, Codable, CaseIterable, Identifiable, Sendable {
    case dolby = 30250
    case hiRes = 30251
    case k192 = 30280
    case k132 = 30232
    case k64 = 30216

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .dolby: "杜比全景声"
        case .hiRes: "Hi-Res 无损"
        case .k192: "192K 高品质"
        case .k132: "132K 标准"
        case .k64: "64K 省流"
        }
    }
}

// MARK: - Orientation, Playback Modes & Theme Enums

enum PiliFullscreenOrientationMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case landscapeAuto = "landscapeAuto"
    case landscapeLeft = "landscapeLeft"
    case landscapeRight = "landscapeRight"
    case autoByVideo = "autoByVideo"
    case portrait = "portrait"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .landscapeAuto: "默认横屏（跟随传感）"
        case .landscapeLeft: "固定左横屏"
        case .landscapeRight: "固定右横屏"
        case .autoByVideo: "竖屏视频竖屏/横屏视频横屏"
        case .portrait: "保持竖屏全屏"
        }
    }

    var shortTitle: String {
        switch self {
        case .landscapeAuto: "横屏"
        case .landscapeLeft: "左横屏"
        case .landscapeRight: "右横屏"
        case .autoByVideo: "自适应"
        case .portrait: "竖屏"
        }
    }
}

enum PiliVideoFitMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case contain = "contain"
    case cover = "cover"
    case fill = "fill"
    case ratio16x9 = "16:9"
    case ratio4x3 = "4:3"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .contain: "适应画面"
        case .cover: "等比裁剪铺满"
        case .fill: "拉伸填满"
        case .ratio16x9: "强制 16:9"
        case .ratio4x3: "强制 4:3"
        }
    }

    var videoGravity: AVLayerVideoGravity {
        switch self {
        case .contain, .ratio16x9, .ratio4x3: .resizeAspect
        case .cover: .resizeAspectFill
        case .fill: .resize
        }
    }
}

enum PiliPlayRepeatMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case pauseAtEnd = "pause"
    case sequential = "sequential"
    case singleLoop = "singleLoop"
    case listLoop = "listLoop"
    case reverseSequential = "reverse"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .pauseAtEnd: "播完暂停"
        case .sequential: "顺序连播"
        case .singleLoop: "单集循环"
        case .listLoop: "列表循环"
        case .reverseSequential: "倒序连播"
        }
    }
}

enum PiliAccentTheme: String, Codable, CaseIterable, Identifiable, Sendable {
    case biliPink = "pink"
    case bilibiliBlue = "blue"
    case emerald = "emerald"
    case purple = "purple"
    case orange = "orange"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .biliPink: "哔哩粉"
        case .bilibiliBlue: "小电视蓝"
        case .emerald: "清新绿"
        case .purple: "星空紫"
        case .orange: "活力橙"
        }
    }

    var color: Color {
        switch self {
        case .biliPink: Color(red: 0.984, green: 0.447, blue: 0.6)
        case .bilibiliBlue: Color(red: 0.0, green: 0.631, blue: 0.839)
        case .emerald: Color(red: 0.16, green: 0.72, blue: 0.48)
        case .purple: Color(red: 0.56, green: 0.36, blue: 0.88)
        case .orange: Color(red: 0.98, green: 0.52, blue: 0.16)
        }
    }
}

enum PiliRecommendSource: String, Codable, CaseIterable, Identifiable, Sendable {
    case web = "web"
    case app = "app"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .web: "Web 推荐源"
        case .app: "App 推荐源"
        }
    }
}

enum PiliSubtitleLangPref: String, Codable, CaseIterable, Identifiable, Sendable {
    case off = "off"
    case preferredZh = "zh"
    case allowAI = "ai"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .off: "不自动开启"
        case .preferredZh: "优先中文（非 AI）"
        case .allowAI: "自动匹配（含 AI 字幕）"
        }
    }
}

@MainActor
enum PiliOrientationManager {
    static var supportedMask: UIInterfaceOrientationMask = .allButUpsideDown
    static private(set) var isLandscapeFullscreen: Bool = false

    static func apply(mask: UIInterfaceOrientationMask, preferred: UIInterfaceOrientationMask? = nil) {
        supportedMask = mask
        let targetMask = preferred ?? mask
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene else { continue }
            for window in windowScene.windows {
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
            if #available(iOS 16.0, *) {
                windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: targetMask)) { _ in }
            }
        }
    }

    static func enterFullscreen(mode: PiliFullscreenOrientationMode, videoSize: CGSize) {
        let isVerticalVideo = videoSize.height > videoSize.width && videoSize.width > 0
        let chosenMask: UIInterfaceOrientationMask
        let preferred: UIInterfaceOrientationMask
        switch mode {
        case .landscapeAuto:
            chosenMask = .landscape
            preferred = .landscapeRight
            isLandscapeFullscreen = true
        case .landscapeLeft:
            chosenMask = .landscapeLeft
            preferred = .landscapeLeft
            isLandscapeFullscreen = true
        case .landscapeRight:
            chosenMask = .landscapeRight
            preferred = .landscapeRight
            isLandscapeFullscreen = true
        case .autoByVideo:
            if isVerticalVideo {
                chosenMask = .portrait
                preferred = .portrait
                isLandscapeFullscreen = false
            } else {
                chosenMask = .landscape
                preferred = .landscapeRight
                isLandscapeFullscreen = true
            }
        case .portrait:
            chosenMask = .portrait
            preferred = .portrait
            isLandscapeFullscreen = false
        }
        apply(mask: chosenMask, preferred: preferred)
    }

    static func toggleLandscapePortraitInFullscreen() -> Bool {
        if isLandscapeFullscreen {
            isLandscapeFullscreen = false
            apply(mask: .portrait, preferred: .portrait)
        } else {
            isLandscapeFullscreen = true
            apply(mask: .landscape, preferred: .landscapeRight)
        }
        return isLandscapeFullscreen
    }

    static func setOrientationInFullscreen(_ mask: UIInterfaceOrientationMask) {
        isLandscapeFullscreen = (mask == .landscape || mask == .landscapeLeft || mask == .landscapeRight)
        apply(mask: mask, preferred: mask)
    }

    static func exitFullscreen() {
        isLandscapeFullscreen = false
        apply(mask: .portrait, preferred: .portrait)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
            if !isLandscapeFullscreen {
                supportedMask = .allButUpsideDown
                for scene in UIApplication.shared.connectedScenes {
                    guard let windowScene = scene as? UIWindowScene else { continue }
                    for window in windowScene.windows {
                        window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                    }
                }
            }
        }
    }
}

struct PiliTimelineDay: Identifiable, Hashable, Sendable {
    var id: String { "\(dayOfWeek)_\(date)" }
    let dayOfWeek: Int
    let date: String
    let isToday: Bool
    let episodes: [PiliBangumiItem]
}

struct PiliUpowerRankUser: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let nickname: String
    let avatar: String
    let rank: Int
    let dayDesc: String
}

struct PiliDynamicReactionUser: Identifiable, Hashable, Sendable {
    var id: String { "\(mid)_\(actionDesc)" }
    let mid: Int
    let name: String
    let face: String
    let actionDesc: String
}

struct PiliMsgLikeDetailUser: Identifiable, Hashable, Sendable {
    var id: String { "\(mid)_\(likeTime)" }
    let mid: Int
    let nickname: String
    let avatar: String
    let likeTime: TimeInterval
}

struct PiliMoralLogItem: Identifiable, Hashable, Sendable {
    let id: String
    let timeText: String
    let reason: String
    let delta: Double
}

struct PiliCDNTestResult: Identifiable, Hashable, Sendable {
    var id: String { host }
    let name: String
    let host: String
    var speedMBps: Double?
    var latencyMs: Int?
    var statusText: String
}

// MARK: - Persistent Settings Store + WebDAV Backup Payload

struct PiliSettingsSnapshot: Codable, Equatable, Sendable {
    var preferDASH: Bool = true
    var defaultQuality: Int = 80
    var cellularQuality: Int = 64
    var preferredCodecRaw: Int = PiliVideoCodec.hevc.rawValue
    var cellularCodecRaw: Int = PiliVideoCodec.avc.rawValue
    var preferredAudioQualityRaw: Int = PiliAudioQualityOption.k192.rawValue
    var cellularAudioQualityRaw: Int = PiliAudioQualityOption.k132.rawValue
    var preferredCDN: String = "默认"
    var livePreferredCDN: String = "默认"
    var audioIgnoreCDN: Bool = false
    var noLogin1080P: Bool = false
    var freeFlowSupport: Bool = false
    var defaultRate: Float = 1.0
    var longPressRate: Float = 2.0
    var customPlaybackRates: [Float] = [0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0]
    var doubleTapSeekEnabled: Bool = true
    var doubleTapSeekSeconds: Double = 10.0
    var reverseFullscreenGesture: Bool = false
    var autoPlay: Bool = true
    var autoFullscreen: Bool = false
    var autoExitFullscreen: Bool = false
    var fullscreenOrientationModeRaw: String = PiliFullscreenOrientationMode.landscapeAuto.rawValue
    var videoFitModeRaw: String = PiliVideoFitMode.contain.rawValue
    var playRepeatModeRaw: String = PiliPlayRepeatMode.sequential.rawValue
    var reversePlayStartFirst: Bool = true
    var showContinuePartPrompt: Bool = true
    var showFullscreenLockButton: Bool = true
    var showFullscreenScreenshotButton: Bool = true
    var showFullscreenBatteryTime: Bool = true
    var showFullscreenActionButtons: Bool = true
    var showOnlineWatchingCount: Bool = true
    var showVideoWarningBanner: Bool = true
    var backgroundAudioEnabled: Bool = true
    var autoPiPEnabled: Bool = true
    var skipBangumiOPED: Bool = false
    var audioOnlyDefault: Bool = false
    var enableSuperResolution: Bool = false
    var enableLoudnorm: Bool = false
    var superResolutionStrength: Double = 0.65
    var fullscreenDanmakuFontScale: Double = 1.15
    var danmakuStrokeEnabled: Bool = true
    var showHighEnergyCurve: Bool = true

    var sponsorBlockEnabled: Bool = true
    var sponsorBlockServer: String = "https://bsb.prts.cc"
    var sponsorActions: [String: String] = [
        "sponsor": "autoSkip",
        "selfpromo": "manualSkip",
        "interaction": "manualSkip",
        "intro": "manualSkip",
        "outro": "manualSkip",
        "preview": "showOnly",
        "music_offtopic": "showOnly",
        "poi_highlight": "manualSkip",
        "filler": "ignore",
    ]

    var danmakuEnabled: Bool = true
    var danmakuFontScale: Double = 1.0
    var danmakuLineHeight: Double = 1.4
    var danmakuOpacity: Double = 0.9
    var danmakuDisplayArea: Double = 0.55
    var danmakuSpeed: Double = 6.5
    var danmakuMergeDuplicates: Bool = true
    var danmakuColorfulEnabled: Bool = true
    var danmakuBlockScroll: Bool = false
    var danmakuBlockTop: Bool = false
    var danmakuBlockBottom: Bool = false
    var danmakuBlockColor: Bool = false
    var danmakuBlockGuest: Bool = false
    var danmakuBlockAdvanced: Bool = false
    var danmakuMinWeight: Int = 0
    var localDanmakuRules: [PiliDanmakuBlockRule] = []

    var subtitleEnabled: Bool = true
    var subtitlePrefRaw: String = PiliSubtitleLangPref.preferredZh.rawValue
    var subtitleFontSize: Double = 15
    var subtitleBgOpacity: Double = 0.55
    var subtitleBottomMargin: Double = 24
    var superChatDurationScale: Double = 1.0
    var autoWearLiveMedal: Bool = false

    var recommendSourceRaw: String = PiliRecommendSource.web.rawValue
    var keepPreviousRecommend: Bool = false
    var showLastReadDivider: Bool = true
    var minLikeRatioPercent: Double = 0
    var exemptFollowedUPs: Bool = true
    var applyFilterToRelated: Bool = false
    var filterBlacklistedUPs: Bool = true
    var hideGoodsDynamics: Bool = false
    var hideGoodsComments: Bool = false
    var blockedTitleKeywords: [String] = []
    var blockedZoneKeywords: [String] = []
    var blockedUPNames: [String] = []
    var minVideoDuration: Int = 0
    var minViewCount: Int = 0
    var homeCategoryOrder: [String] = PiliFeedCategory.allCases.map(\.rawValue)

    var showVideoReplies: Bool = true
    var showBangumiReplies: Bool = true
    var replyFoldLines: Int = 5
    var replyMaxAtCount: Int = 0
    var replyBlockAtOnly: Bool = false
    var replyBlockCopyDesc: Bool = false
    var replyBlockedKeywords: [String] = []
    var autoCheckReplyAntiFraud: Bool = false
    var recordMyReplies: Bool = true

    var checkDynamicUnread: Bool = true
    var dynamicWaterfallEnabled: Bool = false
    var showLiveDynamicsBar: Bool = true
    var showDynamicsAllUPBar: Bool = true
    var showDynamicDisputeBanner: Bool = true
    var blockedDynamicKeywords: [String] = []
    var autoCheckDynamicAntiFraud: Bool = false

    var showHotSearchRank: Bool = true
    var showSearchDiscover: Bool = true
    var showSearchDefaultWord: Bool = true
    var showSearchSuggest: Bool = true
    var recordSearchHistory: Bool = true
    var disableLikeMeFeed: Bool = false

    var defaultQuickFavFolderID: Int64 = 0
    var maxConcurrentDownloads: Int = 2
    var enableAISummary: Bool = true
    var showBangumiTimeline: Bool = true
    var openLinksInExternalBrowser: Bool = false
    var useMobileVideoPage: Bool = false
    var accentThemeRaw: String = PiliAccentTheme.biliPink.rawValue
    var pureBlackDarkMode: Bool = false
    var appFontScale: Double = 1.0
    var darkImageDimOpacity: Double = 0.0
    var imageQualityPercent: Int = 90
    var defaultStartSectionRaw: String = "首页"
    var showMineQuickShareSection: Bool = true
    var showMineToolsSection: Bool = true
    var maxCacheSizeMB: Int = 1024
    var networkTimeoutSeconds: Int = 18
    var anonymousForRecommend: Bool = false
    var customProxyHostPort: String = ""

    var danmakuMassiveMode: Bool = false
    var danmakuFixedV: Bool = false
    var danmakuStatic2Scroll: Bool = false
    var danmakuStrokeWidth: Double = 1.5
    var danmakuFontWeightRaw: Int = 600
    var danmakuStaticDuration: Double = 4.0
    var pipNoDanmaku: Bool = true
    var btmProgressAlwaysShow: Bool = false
    var maxVolumeScale: Double = 1.0
    var fullScreenSCWidth: Double = 260
    var fullScreenSCOpacity: Double = 0.88
    var fullScreenSCScale: Double = 1.0
    var liveQuality: Int = 10000
    var liveQualityCellular: Int = 150
    var coinWithLike: Bool = true
    var showDecorate: Bool = true
    var showMedal: Bool = true
    var reply2SortByTime: Bool = true

    var webdavURL: String = ""
    var webdavUser: String = ""
    var webdavPassword: String = ""
    var webdavPath: String = "PiliPlus/piliplus_settings.json"

    // Remaining upstream iOS-applicable SettingBoxKey fields
    var enableVerticalExpand: Bool = true
    var enableLongShowControl: Bool = false
    var enableAutoLongPressSpeed: Bool = false
    var useRelativeSlide: Bool = true
    var sliderDuration: Int = 90
    var enableSlideVolumeBrightness: Bool = true
    var enableSlideFS: Bool = true
    var setSystemBrightness: Bool = false
    var enableShrinkVideoSize: Bool = true
    var darkVideoPage: Bool = false
    var defaultShowComment: Bool = false
    var alwaysExpandIntroPanel: Bool = false
    var showViewPoints: Bool = true
    var showRelatedVideo: Bool = true
    var enableTapDm: Bool = true
    var enablePlayAll: Bool = true
    var continuePlayInBackground: Bool = true
    var directExitOnBack: Bool = false
    var cachePlayInfo: Bool = true
    var playerVolume: Double = 1.0
    var liveStreamFormatRaw: String = "hls"
    var enableShowLiveDanmaku: Bool = true
    var tempPlayerConf: Bool = false

    var sponsorBlockMinDuration: Double = 0.5
    var sponsorBlockBarColorsEnabled: Bool = true
    var sponsorBlockUserID: String = ""
    var sponsorBlockToastEnabled: Bool = true
    var sponsorBlockTrackEnabled: Bool = false
    var subtitlePaddingH: Double = 16.0
    var subtitleStrokeWidth: Double = 1.5
    var subtitleFontScaleFS: Double = 1.15
    var subtitleFontWeightRaw: String = "medium"
    var enableDragSubtitle: Bool = true
    var superChatDisplayModeRaw: String = "both"
    var enableFullScreenSC: Bool = true

    var themeModeRaw: String = "system"
    var appFontWeightRaw: String = "regular"
    var appFontFamily: String = ""
    var reduceLuxColor: Bool = false
    var toastOpacity: Double = 0.9
    var hapticFeedbackEnabled: Bool = true
    var smallCardWidth: Double = 180
    var recommendCardWidth: Double = 180
    var hideTopBar: Bool = false
    var hideBottomBar: Bool = false
    var barHideTypeRaw: String = "sync"
    var floatingNavBar: Bool = false
    var tabBarOrderRaw: String = "全部,推荐,热门,排行榜,直播,番剧"
    var navBarOrderRaw: String = "首页,动态,我的"
    var dynamicBadgeModeRaw: String = "number"
    var msgBadgeModeRaw: String = "number"
    var msgUnreadTypesRaw: String = "reply,at,like,sys,whisper"
    var replySortTypeRaw: String = "hot"
    var defaultDynamicTypeRaw: String = "all"
    var dynamicPollMinutes: Int = 5
    var showDynInteraction: Bool = true
    var showDynActionBar: Bool = true
    var upPanelPositionRaw: String = "top"
    var defaultMemberTabRaw: String = "home"
    var showMemberShop: Bool = true
    var followOrderTypeRaw: String = "attention"
    var filterIntro: Bool = false
    var showHotRcmd: Bool = true
    var showRefreshFAB: Bool = true
    var silentDownImg: Bool = false
    var enableImgMenu: Bool = true
    var enableEmoteTooltip: Bool = true
    var networkRetryCount: Int = 2
    var networkRetryDelaySeconds: Double = 1.0
    var enableRuntimeLog: Bool = false
    var autoCheckUpstreamUpdate: Bool = false
    var customBuvid: String = ""
    var saveReplyDraft: Bool = true
    var replyFoldDepth: Int = 3
    var enableLivePhotoSave: Bool = true

    init() {}

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = PiliSettingsSnapshot()
        preferDASH = try c.decodeIfPresent(Bool.self, forKey: .preferDASH) ?? d.preferDASH
        defaultQuality = try c.decodeIfPresent(Int.self, forKey: .defaultQuality) ?? d.defaultQuality
        cellularQuality = try c.decodeIfPresent(Int.self, forKey: .cellularQuality) ?? d.cellularQuality
        preferredCodecRaw = try c.decodeIfPresent(Int.self, forKey: .preferredCodecRaw) ?? d.preferredCodecRaw
        cellularCodecRaw = try c.decodeIfPresent(Int.self, forKey: .cellularCodecRaw) ?? d.cellularCodecRaw
        preferredAudioQualityRaw = try c.decodeIfPresent(Int.self, forKey: .preferredAudioQualityRaw) ?? d.preferredAudioQualityRaw
        cellularAudioQualityRaw = try c.decodeIfPresent(Int.self, forKey: .cellularAudioQualityRaw) ?? d.cellularAudioQualityRaw
        preferredCDN = try c.decodeIfPresent(String.self, forKey: .preferredCDN) ?? d.preferredCDN
        livePreferredCDN = try c.decodeIfPresent(String.self, forKey: .livePreferredCDN) ?? d.livePreferredCDN
        audioIgnoreCDN = try c.decodeIfPresent(Bool.self, forKey: .audioIgnoreCDN) ?? d.audioIgnoreCDN
        noLogin1080P = try c.decodeIfPresent(Bool.self, forKey: .noLogin1080P) ?? d.noLogin1080P
        freeFlowSupport = try c.decodeIfPresent(Bool.self, forKey: .freeFlowSupport) ?? d.freeFlowSupport
        defaultRate = try c.decodeIfPresent(Float.self, forKey: .defaultRate) ?? d.defaultRate
        longPressRate = try c.decodeIfPresent(Float.self, forKey: .longPressRate) ?? d.longPressRate
        customPlaybackRates = try c.decodeIfPresent([Float].self, forKey: .customPlaybackRates) ?? d.customPlaybackRates
        doubleTapSeekEnabled = try c.decodeIfPresent(Bool.self, forKey: .doubleTapSeekEnabled) ?? d.doubleTapSeekEnabled
        doubleTapSeekSeconds = try c.decodeIfPresent(Double.self, forKey: .doubleTapSeekSeconds) ?? d.doubleTapSeekSeconds
        reverseFullscreenGesture = try c.decodeIfPresent(Bool.self, forKey: .reverseFullscreenGesture) ?? d.reverseFullscreenGesture
        autoPlay = try c.decodeIfPresent(Bool.self, forKey: .autoPlay) ?? d.autoPlay
        autoFullscreen = try c.decodeIfPresent(Bool.self, forKey: .autoFullscreen) ?? d.autoFullscreen
        autoExitFullscreen = try c.decodeIfPresent(Bool.self, forKey: .autoExitFullscreen) ?? d.autoExitFullscreen
        fullscreenOrientationModeRaw = try c.decodeIfPresent(String.self, forKey: .fullscreenOrientationModeRaw) ?? d.fullscreenOrientationModeRaw
        videoFitModeRaw = try c.decodeIfPresent(String.self, forKey: .videoFitModeRaw) ?? d.videoFitModeRaw
        playRepeatModeRaw = try c.decodeIfPresent(String.self, forKey: .playRepeatModeRaw) ?? d.playRepeatModeRaw
        reversePlayStartFirst = try c.decodeIfPresent(Bool.self, forKey: .reversePlayStartFirst) ?? d.reversePlayStartFirst
        showContinuePartPrompt = try c.decodeIfPresent(Bool.self, forKey: .showContinuePartPrompt) ?? d.showContinuePartPrompt
        showFullscreenLockButton = try c.decodeIfPresent(Bool.self, forKey: .showFullscreenLockButton) ?? d.showFullscreenLockButton
        showFullscreenScreenshotButton = try c.decodeIfPresent(Bool.self, forKey: .showFullscreenScreenshotButton) ?? d.showFullscreenScreenshotButton
        showFullscreenBatteryTime = try c.decodeIfPresent(Bool.self, forKey: .showFullscreenBatteryTime) ?? d.showFullscreenBatteryTime
        showFullscreenActionButtons = try c.decodeIfPresent(Bool.self, forKey: .showFullscreenActionButtons) ?? d.showFullscreenActionButtons
        showOnlineWatchingCount = try c.decodeIfPresent(Bool.self, forKey: .showOnlineWatchingCount) ?? d.showOnlineWatchingCount
        showVideoWarningBanner = try c.decodeIfPresent(Bool.self, forKey: .showVideoWarningBanner) ?? d.showVideoWarningBanner
        backgroundAudioEnabled = try c.decodeIfPresent(Bool.self, forKey: .backgroundAudioEnabled) ?? d.backgroundAudioEnabled
        autoPiPEnabled = try c.decodeIfPresent(Bool.self, forKey: .autoPiPEnabled) ?? d.autoPiPEnabled
        skipBangumiOPED = try c.decodeIfPresent(Bool.self, forKey: .skipBangumiOPED) ?? d.skipBangumiOPED
        audioOnlyDefault = try c.decodeIfPresent(Bool.self, forKey: .audioOnlyDefault) ?? d.audioOnlyDefault
        enableSuperResolution = try c.decodeIfPresent(Bool.self, forKey: .enableSuperResolution) ?? d.enableSuperResolution
        enableLoudnorm = try c.decodeIfPresent(Bool.self, forKey: .enableLoudnorm) ?? d.enableLoudnorm
        superResolutionStrength = try c.decodeIfPresent(Double.self, forKey: .superResolutionStrength) ?? d.superResolutionStrength
        fullscreenDanmakuFontScale = try c.decodeIfPresent(Double.self, forKey: .fullscreenDanmakuFontScale) ?? d.fullscreenDanmakuFontScale
        danmakuStrokeEnabled = try c.decodeIfPresent(Bool.self, forKey: .danmakuStrokeEnabled) ?? d.danmakuStrokeEnabled
        showHighEnergyCurve = try c.decodeIfPresent(Bool.self, forKey: .showHighEnergyCurve) ?? d.showHighEnergyCurve
        sponsorBlockEnabled = try c.decodeIfPresent(Bool.self, forKey: .sponsorBlockEnabled) ?? d.sponsorBlockEnabled
        sponsorBlockServer = try c.decodeIfPresent(String.self, forKey: .sponsorBlockServer) ?? d.sponsorBlockServer
        sponsorActions = try c.decodeIfPresent([String: String].self, forKey: .sponsorActions) ?? d.sponsorActions
        danmakuEnabled = try c.decodeIfPresent(Bool.self, forKey: .danmakuEnabled) ?? d.danmakuEnabled
        danmakuFontScale = try c.decodeIfPresent(Double.self, forKey: .danmakuFontScale) ?? d.danmakuFontScale
        danmakuLineHeight = try c.decodeIfPresent(Double.self, forKey: .danmakuLineHeight) ?? d.danmakuLineHeight
        danmakuOpacity = try c.decodeIfPresent(Double.self, forKey: .danmakuOpacity) ?? d.danmakuOpacity
        danmakuDisplayArea = try c.decodeIfPresent(Double.self, forKey: .danmakuDisplayArea) ?? d.danmakuDisplayArea
        danmakuSpeed = try c.decodeIfPresent(Double.self, forKey: .danmakuSpeed) ?? d.danmakuSpeed
        danmakuMergeDuplicates = try c.decodeIfPresent(Bool.self, forKey: .danmakuMergeDuplicates) ?? d.danmakuMergeDuplicates
        danmakuColorfulEnabled = try c.decodeIfPresent(Bool.self, forKey: .danmakuColorfulEnabled) ?? d.danmakuColorfulEnabled
        danmakuBlockScroll = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockScroll) ?? d.danmakuBlockScroll
        danmakuBlockTop = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockTop) ?? d.danmakuBlockTop
        danmakuBlockBottom = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockBottom) ?? d.danmakuBlockBottom
        danmakuBlockColor = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockColor) ?? d.danmakuBlockColor
        danmakuBlockGuest = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockGuest) ?? d.danmakuBlockGuest
        danmakuBlockAdvanced = try c.decodeIfPresent(Bool.self, forKey: .danmakuBlockAdvanced) ?? d.danmakuBlockAdvanced
        danmakuMinWeight = try c.decodeIfPresent(Int.self, forKey: .danmakuMinWeight) ?? d.danmakuMinWeight
        localDanmakuRules = try c.decodeIfPresent([PiliDanmakuBlockRule].self, forKey: .localDanmakuRules) ?? d.localDanmakuRules
        subtitleEnabled = try c.decodeIfPresent(Bool.self, forKey: .subtitleEnabled) ?? d.subtitleEnabled
        subtitlePrefRaw = try c.decodeIfPresent(String.self, forKey: .subtitlePrefRaw) ?? d.subtitlePrefRaw
        subtitleFontSize = try c.decodeIfPresent(Double.self, forKey: .subtitleFontSize) ?? d.subtitleFontSize
        subtitleBgOpacity = try c.decodeIfPresent(Double.self, forKey: .subtitleBgOpacity) ?? d.subtitleBgOpacity
        subtitleBottomMargin = try c.decodeIfPresent(Double.self, forKey: .subtitleBottomMargin) ?? d.subtitleBottomMargin
        superChatDurationScale = try c.decodeIfPresent(Double.self, forKey: .superChatDurationScale) ?? d.superChatDurationScale
        autoWearLiveMedal = try c.decodeIfPresent(Bool.self, forKey: .autoWearLiveMedal) ?? d.autoWearLiveMedal
        recommendSourceRaw = try c.decodeIfPresent(String.self, forKey: .recommendSourceRaw) ?? d.recommendSourceRaw
        keepPreviousRecommend = try c.decodeIfPresent(Bool.self, forKey: .keepPreviousRecommend) ?? d.keepPreviousRecommend
        showLastReadDivider = try c.decodeIfPresent(Bool.self, forKey: .showLastReadDivider) ?? d.showLastReadDivider
        minLikeRatioPercent = try c.decodeIfPresent(Double.self, forKey: .minLikeRatioPercent) ?? d.minLikeRatioPercent
        exemptFollowedUPs = try c.decodeIfPresent(Bool.self, forKey: .exemptFollowedUPs) ?? d.exemptFollowedUPs
        applyFilterToRelated = try c.decodeIfPresent(Bool.self, forKey: .applyFilterToRelated) ?? d.applyFilterToRelated
        filterBlacklistedUPs = try c.decodeIfPresent(Bool.self, forKey: .filterBlacklistedUPs) ?? d.filterBlacklistedUPs
        hideGoodsDynamics = try c.decodeIfPresent(Bool.self, forKey: .hideGoodsDynamics) ?? d.hideGoodsDynamics
        hideGoodsComments = try c.decodeIfPresent(Bool.self, forKey: .hideGoodsComments) ?? d.hideGoodsComments
        blockedTitleKeywords = try c.decodeIfPresent([String].self, forKey: .blockedTitleKeywords) ?? d.blockedTitleKeywords
        blockedZoneKeywords = try c.decodeIfPresent([String].self, forKey: .blockedZoneKeywords) ?? d.blockedZoneKeywords
        blockedUPNames = try c.decodeIfPresent([String].self, forKey: .blockedUPNames) ?? d.blockedUPNames
        minVideoDuration = try c.decodeIfPresent(Int.self, forKey: .minVideoDuration) ?? d.minVideoDuration
        minViewCount = try c.decodeIfPresent(Int.self, forKey: .minViewCount) ?? d.minViewCount
        homeCategoryOrder = try c.decodeIfPresent([String].self, forKey: .homeCategoryOrder) ?? d.homeCategoryOrder
        showVideoReplies = try c.decodeIfPresent(Bool.self, forKey: .showVideoReplies) ?? d.showVideoReplies
        showBangumiReplies = try c.decodeIfPresent(Bool.self, forKey: .showBangumiReplies) ?? d.showBangumiReplies
        replyFoldLines = try c.decodeIfPresent(Int.self, forKey: .replyFoldLines) ?? d.replyFoldLines
        replyMaxAtCount = try c.decodeIfPresent(Int.self, forKey: .replyMaxAtCount) ?? d.replyMaxAtCount
        replyBlockAtOnly = try c.decodeIfPresent(Bool.self, forKey: .replyBlockAtOnly) ?? d.replyBlockAtOnly
        replyBlockCopyDesc = try c.decodeIfPresent(Bool.self, forKey: .replyBlockCopyDesc) ?? d.replyBlockCopyDesc
        replyBlockedKeywords = try c.decodeIfPresent([String].self, forKey: .replyBlockedKeywords) ?? d.replyBlockedKeywords
        autoCheckReplyAntiFraud = try c.decodeIfPresent(Bool.self, forKey: .autoCheckReplyAntiFraud) ?? d.autoCheckReplyAntiFraud
        recordMyReplies = try c.decodeIfPresent(Bool.self, forKey: .recordMyReplies) ?? d.recordMyReplies
        checkDynamicUnread = try c.decodeIfPresent(Bool.self, forKey: .checkDynamicUnread) ?? d.checkDynamicUnread
        dynamicWaterfallEnabled = try c.decodeIfPresent(Bool.self, forKey: .dynamicWaterfallEnabled) ?? d.dynamicWaterfallEnabled
        showLiveDynamicsBar = try c.decodeIfPresent(Bool.self, forKey: .showLiveDynamicsBar) ?? d.showLiveDynamicsBar
        showDynamicsAllUPBar = try c.decodeIfPresent(Bool.self, forKey: .showDynamicsAllUPBar) ?? d.showDynamicsAllUPBar
        showDynamicDisputeBanner = try c.decodeIfPresent(Bool.self, forKey: .showDynamicDisputeBanner) ?? d.showDynamicDisputeBanner
        blockedDynamicKeywords = try c.decodeIfPresent([String].self, forKey: .blockedDynamicKeywords) ?? d.blockedDynamicKeywords
        autoCheckDynamicAntiFraud = try c.decodeIfPresent(Bool.self, forKey: .autoCheckDynamicAntiFraud) ?? d.autoCheckDynamicAntiFraud
        showHotSearchRank = try c.decodeIfPresent(Bool.self, forKey: .showHotSearchRank) ?? d.showHotSearchRank
        showSearchDiscover = try c.decodeIfPresent(Bool.self, forKey: .showSearchDiscover) ?? d.showSearchDiscover
        showSearchDefaultWord = try c.decodeIfPresent(Bool.self, forKey: .showSearchDefaultWord) ?? d.showSearchDefaultWord
        showSearchSuggest = try c.decodeIfPresent(Bool.self, forKey: .showSearchSuggest) ?? d.showSearchSuggest
        recordSearchHistory = try c.decodeIfPresent(Bool.self, forKey: .recordSearchHistory) ?? d.recordSearchHistory
        disableLikeMeFeed = try c.decodeIfPresent(Bool.self, forKey: .disableLikeMeFeed) ?? d.disableLikeMeFeed
        defaultQuickFavFolderID = try c.decodeIfPresent(Int64.self, forKey: .defaultQuickFavFolderID) ?? d.defaultQuickFavFolderID
        maxConcurrentDownloads = try c.decodeIfPresent(Int.self, forKey: .maxConcurrentDownloads) ?? d.maxConcurrentDownloads
        enableAISummary = try c.decodeIfPresent(Bool.self, forKey: .enableAISummary) ?? d.enableAISummary
        showBangumiTimeline = try c.decodeIfPresent(Bool.self, forKey: .showBangumiTimeline) ?? d.showBangumiTimeline
        openLinksInExternalBrowser = try c.decodeIfPresent(Bool.self, forKey: .openLinksInExternalBrowser) ?? d.openLinksInExternalBrowser
        useMobileVideoPage = try c.decodeIfPresent(Bool.self, forKey: .useMobileVideoPage) ?? d.useMobileVideoPage
        accentThemeRaw = try c.decodeIfPresent(String.self, forKey: .accentThemeRaw) ?? d.accentThemeRaw
        pureBlackDarkMode = try c.decodeIfPresent(Bool.self, forKey: .pureBlackDarkMode) ?? d.pureBlackDarkMode
        appFontScale = try c.decodeIfPresent(Double.self, forKey: .appFontScale) ?? d.appFontScale
        darkImageDimOpacity = try c.decodeIfPresent(Double.self, forKey: .darkImageDimOpacity) ?? d.darkImageDimOpacity
        imageQualityPercent = try c.decodeIfPresent(Int.self, forKey: .imageQualityPercent) ?? d.imageQualityPercent
        defaultStartSectionRaw = try c.decodeIfPresent(String.self, forKey: .defaultStartSectionRaw) ?? d.defaultStartSectionRaw
        showMineQuickShareSection = try c.decodeIfPresent(Bool.self, forKey: .showMineQuickShareSection) ?? d.showMineQuickShareSection
        showMineToolsSection = try c.decodeIfPresent(Bool.self, forKey: .showMineToolsSection) ?? d.showMineToolsSection
        maxCacheSizeMB = try c.decodeIfPresent(Int.self, forKey: .maxCacheSizeMB) ?? d.maxCacheSizeMB
        networkTimeoutSeconds = try c.decodeIfPresent(Int.self, forKey: .networkTimeoutSeconds) ?? d.networkTimeoutSeconds
        anonymousForRecommend = try c.decodeIfPresent(Bool.self, forKey: .anonymousForRecommend) ?? d.anonymousForRecommend
        customProxyHostPort = try c.decodeIfPresent(String.self, forKey: .customProxyHostPort) ?? d.customProxyHostPort
        danmakuMassiveMode = try c.decodeIfPresent(Bool.self, forKey: .danmakuMassiveMode) ?? d.danmakuMassiveMode
        danmakuFixedV = try c.decodeIfPresent(Bool.self, forKey: .danmakuFixedV) ?? d.danmakuFixedV
        danmakuStatic2Scroll = try c.decodeIfPresent(Bool.self, forKey: .danmakuStatic2Scroll) ?? d.danmakuStatic2Scroll
        danmakuStrokeWidth = try c.decodeIfPresent(Double.self, forKey: .danmakuStrokeWidth) ?? d.danmakuStrokeWidth
        danmakuFontWeightRaw = try c.decodeIfPresent(Int.self, forKey: .danmakuFontWeightRaw) ?? d.danmakuFontWeightRaw
        danmakuStaticDuration = try c.decodeIfPresent(Double.self, forKey: .danmakuStaticDuration) ?? d.danmakuStaticDuration
        pipNoDanmaku = try c.decodeIfPresent(Bool.self, forKey: .pipNoDanmaku) ?? d.pipNoDanmaku
        btmProgressAlwaysShow = try c.decodeIfPresent(Bool.self, forKey: .btmProgressAlwaysShow) ?? d.btmProgressAlwaysShow
        maxVolumeScale = try c.decodeIfPresent(Double.self, forKey: .maxVolumeScale) ?? d.maxVolumeScale
        fullScreenSCWidth = try c.decodeIfPresent(Double.self, forKey: .fullScreenSCWidth) ?? d.fullScreenSCWidth
        fullScreenSCOpacity = try c.decodeIfPresent(Double.self, forKey: .fullScreenSCOpacity) ?? d.fullScreenSCOpacity
        fullScreenSCScale = try c.decodeIfPresent(Double.self, forKey: .fullScreenSCScale) ?? d.fullScreenSCScale
        liveQuality = try c.decodeIfPresent(Int.self, forKey: .liveQuality) ?? d.liveQuality
        liveQualityCellular = try c.decodeIfPresent(Int.self, forKey: .liveQualityCellular) ?? d.liveQualityCellular
        coinWithLike = try c.decodeIfPresent(Bool.self, forKey: .coinWithLike) ?? d.coinWithLike
        showDecorate = try c.decodeIfPresent(Bool.self, forKey: .showDecorate) ?? d.showDecorate
        showMedal = try c.decodeIfPresent(Bool.self, forKey: .showMedal) ?? d.showMedal
        reply2SortByTime = try c.decodeIfPresent(Bool.self, forKey: .reply2SortByTime) ?? d.reply2SortByTime
        webdavURL = try c.decodeIfPresent(String.self, forKey: .webdavURL) ?? d.webdavURL
        webdavUser = try c.decodeIfPresent(String.self, forKey: .webdavUser) ?? d.webdavUser
        webdavPassword = try c.decodeIfPresent(String.self, forKey: .webdavPassword) ?? d.webdavPassword
        webdavPath = try c.decodeIfPresent(String.self, forKey: .webdavPath) ?? d.webdavPath
        enableVerticalExpand = try c.decodeIfPresent(Bool.self, forKey: .enableVerticalExpand) ?? d.enableVerticalExpand
        enableLongShowControl = try c.decodeIfPresent(Bool.self, forKey: .enableLongShowControl) ?? d.enableLongShowControl
        enableAutoLongPressSpeed = try c.decodeIfPresent(Bool.self, forKey: .enableAutoLongPressSpeed) ?? d.enableAutoLongPressSpeed
        useRelativeSlide = try c.decodeIfPresent(Bool.self, forKey: .useRelativeSlide) ?? d.useRelativeSlide
        sliderDuration = try c.decodeIfPresent(Int.self, forKey: .sliderDuration) ?? d.sliderDuration
        enableSlideVolumeBrightness = try c.decodeIfPresent(Bool.self, forKey: .enableSlideVolumeBrightness) ?? d.enableSlideVolumeBrightness
        enableSlideFS = try c.decodeIfPresent(Bool.self, forKey: .enableSlideFS) ?? d.enableSlideFS
        setSystemBrightness = try c.decodeIfPresent(Bool.self, forKey: .setSystemBrightness) ?? d.setSystemBrightness
        enableShrinkVideoSize = try c.decodeIfPresent(Bool.self, forKey: .enableShrinkVideoSize) ?? d.enableShrinkVideoSize
        darkVideoPage = try c.decodeIfPresent(Bool.self, forKey: .darkVideoPage) ?? d.darkVideoPage
        defaultShowComment = try c.decodeIfPresent(Bool.self, forKey: .defaultShowComment) ?? d.defaultShowComment
        alwaysExpandIntroPanel = try c.decodeIfPresent(Bool.self, forKey: .alwaysExpandIntroPanel) ?? d.alwaysExpandIntroPanel
        showViewPoints = try c.decodeIfPresent(Bool.self, forKey: .showViewPoints) ?? d.showViewPoints
        showRelatedVideo = try c.decodeIfPresent(Bool.self, forKey: .showRelatedVideo) ?? d.showRelatedVideo
        enableTapDm = try c.decodeIfPresent(Bool.self, forKey: .enableTapDm) ?? d.enableTapDm
        enablePlayAll = try c.decodeIfPresent(Bool.self, forKey: .enablePlayAll) ?? d.enablePlayAll
        continuePlayInBackground = try c.decodeIfPresent(Bool.self, forKey: .continuePlayInBackground) ?? d.continuePlayInBackground
        directExitOnBack = try c.decodeIfPresent(Bool.self, forKey: .directExitOnBack) ?? d.directExitOnBack
        cachePlayInfo = try c.decodeIfPresent(Bool.self, forKey: .cachePlayInfo) ?? d.cachePlayInfo
        playerVolume = try c.decodeIfPresent(Double.self, forKey: .playerVolume) ?? d.playerVolume
        liveStreamFormatRaw = try c.decodeIfPresent(String.self, forKey: .liveStreamFormatRaw) ?? d.liveStreamFormatRaw
        enableShowLiveDanmaku = try c.decodeIfPresent(Bool.self, forKey: .enableShowLiveDanmaku) ?? d.enableShowLiveDanmaku
        tempPlayerConf = try c.decodeIfPresent(Bool.self, forKey: .tempPlayerConf) ?? d.tempPlayerConf
        sponsorBlockMinDuration = try c.decodeIfPresent(Double.self, forKey: .sponsorBlockMinDuration) ?? d.sponsorBlockMinDuration
        sponsorBlockBarColorsEnabled = try c.decodeIfPresent(Bool.self, forKey: .sponsorBlockBarColorsEnabled) ?? d.sponsorBlockBarColorsEnabled
        sponsorBlockUserID = try c.decodeIfPresent(String.self, forKey: .sponsorBlockUserID) ?? d.sponsorBlockUserID
        sponsorBlockToastEnabled = try c.decodeIfPresent(Bool.self, forKey: .sponsorBlockToastEnabled) ?? d.sponsorBlockToastEnabled
        sponsorBlockTrackEnabled = try c.decodeIfPresent(Bool.self, forKey: .sponsorBlockTrackEnabled) ?? d.sponsorBlockTrackEnabled
        subtitlePaddingH = try c.decodeIfPresent(Double.self, forKey: .subtitlePaddingH) ?? d.subtitlePaddingH
        subtitleStrokeWidth = try c.decodeIfPresent(Double.self, forKey: .subtitleStrokeWidth) ?? d.subtitleStrokeWidth
        subtitleFontScaleFS = try c.decodeIfPresent(Double.self, forKey: .subtitleFontScaleFS) ?? d.subtitleFontScaleFS
        subtitleFontWeightRaw = try c.decodeIfPresent(String.self, forKey: .subtitleFontWeightRaw) ?? d.subtitleFontWeightRaw
        enableDragSubtitle = try c.decodeIfPresent(Bool.self, forKey: .enableDragSubtitle) ?? d.enableDragSubtitle
        superChatDisplayModeRaw = try c.decodeIfPresent(String.self, forKey: .superChatDisplayModeRaw) ?? d.superChatDisplayModeRaw
        enableFullScreenSC = try c.decodeIfPresent(Bool.self, forKey: .enableFullScreenSC) ?? d.enableFullScreenSC
        themeModeRaw = try c.decodeIfPresent(String.self, forKey: .themeModeRaw) ?? d.themeModeRaw
        appFontWeightRaw = try c.decodeIfPresent(String.self, forKey: .appFontWeightRaw) ?? d.appFontWeightRaw
        appFontFamily = try c.decodeIfPresent(String.self, forKey: .appFontFamily) ?? d.appFontFamily
        reduceLuxColor = try c.decodeIfPresent(Bool.self, forKey: .reduceLuxColor) ?? d.reduceLuxColor
        toastOpacity = try c.decodeIfPresent(Double.self, forKey: .toastOpacity) ?? d.toastOpacity
        hapticFeedbackEnabled = try c.decodeIfPresent(Bool.self, forKey: .hapticFeedbackEnabled) ?? d.hapticFeedbackEnabled
        smallCardWidth = try c.decodeIfPresent(Double.self, forKey: .smallCardWidth) ?? d.smallCardWidth
        recommendCardWidth = try c.decodeIfPresent(Double.self, forKey: .recommendCardWidth) ?? d.recommendCardWidth
        hideTopBar = try c.decodeIfPresent(Bool.self, forKey: .hideTopBar) ?? d.hideTopBar
        hideBottomBar = try c.decodeIfPresent(Bool.self, forKey: .hideBottomBar) ?? d.hideBottomBar
        barHideTypeRaw = try c.decodeIfPresent(String.self, forKey: .barHideTypeRaw) ?? d.barHideTypeRaw
        floatingNavBar = try c.decodeIfPresent(Bool.self, forKey: .floatingNavBar) ?? d.floatingNavBar
        tabBarOrderRaw = try c.decodeIfPresent(String.self, forKey: .tabBarOrderRaw) ?? d.tabBarOrderRaw
        navBarOrderRaw = try c.decodeIfPresent(String.self, forKey: .navBarOrderRaw) ?? d.navBarOrderRaw
        dynamicBadgeModeRaw = try c.decodeIfPresent(String.self, forKey: .dynamicBadgeModeRaw) ?? d.dynamicBadgeModeRaw
        msgBadgeModeRaw = try c.decodeIfPresent(String.self, forKey: .msgBadgeModeRaw) ?? d.msgBadgeModeRaw
        msgUnreadTypesRaw = try c.decodeIfPresent(String.self, forKey: .msgUnreadTypesRaw) ?? d.msgUnreadTypesRaw
        replySortTypeRaw = try c.decodeIfPresent(String.self, forKey: .replySortTypeRaw) ?? d.replySortTypeRaw
        defaultDynamicTypeRaw = try c.decodeIfPresent(String.self, forKey: .defaultDynamicTypeRaw) ?? d.defaultDynamicTypeRaw
        dynamicPollMinutes = try c.decodeIfPresent(Int.self, forKey: .dynamicPollMinutes) ?? d.dynamicPollMinutes
        showDynInteraction = try c.decodeIfPresent(Bool.self, forKey: .showDynInteraction) ?? d.showDynInteraction
        showDynActionBar = try c.decodeIfPresent(Bool.self, forKey: .showDynActionBar) ?? d.showDynActionBar
        upPanelPositionRaw = try c.decodeIfPresent(String.self, forKey: .upPanelPositionRaw) ?? d.upPanelPositionRaw
        defaultMemberTabRaw = try c.decodeIfPresent(String.self, forKey: .defaultMemberTabRaw) ?? d.defaultMemberTabRaw
        showMemberShop = try c.decodeIfPresent(Bool.self, forKey: .showMemberShop) ?? d.showMemberShop
        followOrderTypeRaw = try c.decodeIfPresent(String.self, forKey: .followOrderTypeRaw) ?? d.followOrderTypeRaw
        filterIntro = try c.decodeIfPresent(Bool.self, forKey: .filterIntro) ?? d.filterIntro
        showHotRcmd = try c.decodeIfPresent(Bool.self, forKey: .showHotRcmd) ?? d.showHotRcmd
        showRefreshFAB = try c.decodeIfPresent(Bool.self, forKey: .showRefreshFAB) ?? d.showRefreshFAB
        silentDownImg = try c.decodeIfPresent(Bool.self, forKey: .silentDownImg) ?? d.silentDownImg
        enableImgMenu = try c.decodeIfPresent(Bool.self, forKey: .enableImgMenu) ?? d.enableImgMenu
        enableEmoteTooltip = try c.decodeIfPresent(Bool.self, forKey: .enableEmoteTooltip) ?? d.enableEmoteTooltip
        networkRetryCount = try c.decodeIfPresent(Int.self, forKey: .networkRetryCount) ?? d.networkRetryCount
        networkRetryDelaySeconds = try c.decodeIfPresent(Double.self, forKey: .networkRetryDelaySeconds) ?? d.networkRetryDelaySeconds
        enableRuntimeLog = try c.decodeIfPresent(Bool.self, forKey: .enableRuntimeLog) ?? d.enableRuntimeLog
        autoCheckUpstreamUpdate = try c.decodeIfPresent(Bool.self, forKey: .autoCheckUpstreamUpdate) ?? d.autoCheckUpstreamUpdate
        customBuvid = try c.decodeIfPresent(String.self, forKey: .customBuvid) ?? d.customBuvid
        saveReplyDraft = try c.decodeIfPresent(Bool.self, forKey: .saveReplyDraft) ?? d.saveReplyDraft
        replyFoldDepth = try c.decodeIfPresent(Int.self, forKey: .replyFoldDepth) ?? d.replyFoldDepth
        enableLivePhotoSave = try c.decodeIfPresent(Bool.self, forKey: .enableLivePhotoSave) ?? d.enableLivePhotoSave
    }
}

final class PiliRuntimeConfigCache: @unchecked Sendable {
    static let shared = PiliRuntimeConfigCache()
    private let lock = NSLock()
    private var _noLogin1080P: Bool = false
    private var _freeFlowSupport: Bool = false
    private var _useMobileVideoPage: Bool = false
    private var _imageQualityPercent: Int = 90
    private var _maxCacheSizeMB: Int = 1024
    private var _networkTimeoutSeconds: Int = 18
    private var _anonymousForRecommend: Bool = false
    private var _customProxyHostPort: String = ""
    private var _networkRetryCount: Int = 2
    private var _networkRetryDelaySeconds: Double = 1.0
    private var _enableRuntimeLog: Bool = false
    private var _customBuvid: String = ""
    private var _liveStreamFormatRaw: String = "hls"

    private init() {}

    func update(from snap: PiliSettingsSnapshot) {
        lock.withLock {
            _noLogin1080P = snap.noLogin1080P
            _freeFlowSupport = snap.freeFlowSupport
            _useMobileVideoPage = snap.useMobileVideoPage
            _imageQualityPercent = snap.imageQualityPercent
            _maxCacheSizeMB = snap.maxCacheSizeMB
            _networkTimeoutSeconds = snap.networkTimeoutSeconds
            _anonymousForRecommend = snap.anonymousForRecommend
            _customProxyHostPort = snap.customProxyHostPort
            _networkRetryCount = snap.networkRetryCount
            _networkRetryDelaySeconds = snap.networkRetryDelaySeconds
            _enableRuntimeLog = snap.enableRuntimeLog
            _customBuvid = snap.customBuvid
            _liveStreamFormatRaw = snap.liveStreamFormatRaw
        }
    }

    var noLogin1080P: Bool { lock.withLock { _noLogin1080P } }
    var freeFlowSupport: Bool { lock.withLock { _freeFlowSupport } }
    var useMobileVideoPage: Bool { lock.withLock { _useMobileVideoPage } }
    var imageQualityPercent: Int { lock.withLock { _imageQualityPercent } }
    var maxCacheSizeMB: Int { lock.withLock { _maxCacheSizeMB } }
    var networkTimeoutSeconds: Int { lock.withLock { _networkTimeoutSeconds } }
    var anonymousForRecommend: Bool { lock.withLock { _anonymousForRecommend } }
    var customProxyHostPort: String { lock.withLock { _customProxyHostPort } }
    var networkRetryCount: Int { lock.withLock { _networkRetryCount } }
    var networkRetryDelaySeconds: Double { lock.withLock { _networkRetryDelaySeconds } }
    var enableRuntimeLog: Bool { lock.withLock { _enableRuntimeLog } }
    var customBuvid: String { lock.withLock { _customBuvid } }
    var liveStreamFormatRaw: String { lock.withLock { _liveStreamFormatRaw } }
}

struct PiliVoteOption: Identifiable, Hashable, Sendable {
    var id: Int { idx }
    let idx: Int
    let desc: String
    let count: Int
}

struct PiliVoteDetail: Identifiable, Hashable, Sendable {
    var id: Int { voteID }
    let voteID: Int
    let title: String
    let totalCount: Int
    let choiceCount: Int
    let options: [PiliVoteOption]
    let myVotes: [Int]
}

struct PiliSearchAllResult: Sendable {
    var videos: [PiliVideoItem]
    let users: [PiliSearchUserItem]
    let bangumi: [PiliBangumiItem]
    let liveRooms: [PiliLiveRoomItem]
}

struct PiliReplySearchReference: Identifiable, Hashable, Sendable {
    var id: String { "\(itemType)_\(oid)_\(url)" }
    let itemType: Int // 1: video, 2: pgc
    let oid: String
    let title: String
    let subtitle: String
    let coverURL: String
    let url: String
}

enum PiliDeepLinkTarget: Identifiable, Hashable, Sendable {
    case video(bvid: String, aid: Int)
    case bangumi(seasonID: Int, epID: Int)
    case live(roomID: Int)
    case article(cvID: Int)
    case userSpace(mid: Int)

    var id: String {
        switch self {
        case .video(let bvid, let aid): "v_\(bvid)_\(aid)"
        case .bangumi(let s, let e): "p_\(s)_\(e)"
        case .live(let r): "l_\(r)"
        case .article(let c): "a_\(c)"
        case .userSpace(let m): "u_\(m)"
        }
    }
}

@MainActor
@Observable
final class PiliPlusSettingsStore {
    static let shared = PiliPlusSettingsStore()

    private let key = "litetalk.piliplus.settings.v2"
    var blacklistedUIDs: Set<Int> = []
    var followedUIDs: Set<Int> = []
    var snapshot: PiliSettingsSnapshot {
        didSet { save() }
    }

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode(PiliSettingsSnapshot.self, from: data) {
            self.snapshot = decoded
        } else {
            var initial = PiliSettingsSnapshot()
            initial.defaultQuality = PiliPlusCredentialStore.shared.preferredQuality
            initial.danmakuEnabled = PiliPlusCredentialStore.shared.danmakuEnabled
            self.snapshot = initial
        }
        PiliRuntimeConfigCache.shared.update(from: self.snapshot)
    }

    private func save() {
        PiliRuntimeConfigCache.shared.update(from: snapshot)
        PiliPlusCredentialStore.shared.preferredQuality = snapshot.defaultQuality
        PiliPlusCredentialStore.shared.danmakuEnabled = snapshot.danmakuEnabled
        if let data = try? JSONEncoder().encode(snapshot) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }

    var accentColor: Color {
        (PiliAccentTheme(rawValue: snapshot.accentThemeRaw) ?? .biliPink).color
    }

    var fullscreenOrientationMode: PiliFullscreenOrientationMode {
        get { PiliFullscreenOrientationMode(rawValue: snapshot.fullscreenOrientationModeRaw) ?? .landscapeAuto }
        set { snapshot.fullscreenOrientationModeRaw = newValue.rawValue }
    }

    var videoFitMode: PiliVideoFitMode {
        get { PiliVideoFitMode(rawValue: snapshot.videoFitModeRaw) ?? .contain }
        set { snapshot.videoFitModeRaw = newValue.rawValue }
    }

    var playRepeatMode: PiliPlayRepeatMode {
        get { PiliPlayRepeatMode(rawValue: snapshot.playRepeatModeRaw) ?? .sequential }
        set { snapshot.playRepeatModeRaw = newValue.rawValue }
    }

    var recommendSource: PiliRecommendSource {
        get { PiliRecommendSource(rawValue: snapshot.recommendSourceRaw) ?? .web }
        set { snapshot.recommendSourceRaw = newValue.rawValue }
    }

    var subtitleLangPref: PiliSubtitleLangPref {
        get { PiliSubtitleLangPref(rawValue: snapshot.subtitlePrefRaw) ?? .preferredZh }
        set { snapshot.subtitlePrefRaw = newValue.rawValue }
    }

    var preferredCodec: PiliVideoCodec {
        get { PiliVideoCodec(rawValue: snapshot.preferredCodecRaw) ?? .hevc }
        set { snapshot.preferredCodecRaw = newValue.rawValue }
    }

    var preferredAudioQuality: PiliAudioQualityOption {
        get { PiliAudioQualityOption(rawValue: snapshot.preferredAudioQualityRaw) ?? .k192 }
        set { snapshot.preferredAudioQualityRaw = newValue.rawValue }
    }

    func activeQuality(isCellular: Bool) -> Int {
        isCellular ? snapshot.cellularQuality : snapshot.defaultQuality
    }

    func activeCodec(isCellular: Bool) -> PiliVideoCodec {
        let raw = isCellular ? snapshot.cellularCodecRaw : snapshot.preferredCodecRaw
        return PiliVideoCodec(rawValue: raw) ?? .hevc
    }

    func activeAudioQuality(isCellular: Bool) -> PiliAudioQualityOption {
        let raw = isCellular ? snapshot.cellularAudioQualityRaw : snapshot.preferredAudioQualityRaw
        return PiliAudioQualityOption(rawValue: raw) ?? .k192
    }

    func activeLiveQuality(isCellular: Bool) -> Int {
        isCellular ? snapshot.liveQualityCellular : snapshot.liveQuality
    }

    var orderedHomeCategories: [PiliFeedCategory] {
        var list = snapshot.homeCategoryOrder.compactMap(PiliFeedCategory.init(rawValue:))
        for cat in PiliFeedCategory.allCases where !list.contains(cat) {
            list.append(cat)
        }
        return list
    }

    func action(for category: PiliSponsorCategory) -> PiliSponsorAction {
        guard let raw = snapshot.sponsorActions[category.rawValue],
              let act = PiliSponsorAction(rawValue: raw) else {
            return .manualSkip
        }
        return act
    }

    func setAction(_ action: PiliSponsorAction, for category: PiliSponsorCategory) {
        snapshot.sponsorActions[category.rawValue] = action.rawValue
    }

    func shouldFilterVideo(_ item: PiliVideoItem, isRelated: Bool = false) -> Bool {
        if snapshot.filterBlacklistedUPs, item.authorMid > 0, blacklistedUIDs.contains(item.authorMid) {
            return true
        }
        if isRelated && !snapshot.applyFilterToRelated {
            return false
        }
        if !isRelated && snapshot.exemptFollowedUPs && item.authorMid > 0 && followedUIDs.contains(item.authorMid) {
            return false
        }
        if snapshot.minVideoDuration > 0, item.durationSeconds > 0, item.durationSeconds < snapshot.minVideoDuration {
            return true
        }
        if snapshot.minViewCount > 0, item.viewCount > 0, item.viewCount < snapshot.minViewCount {
            return true
        }
        if snapshot.minLikeRatioPercent > 0, item.viewCount > 0, item.likeCount >= 0 {
            let ratio = Double(item.likeCount) * 100.0 / Double(item.viewCount)
            if ratio < snapshot.minLikeRatioPercent { return true }
        }
        if !snapshot.blockedUPNames.isEmpty {
            let name = item.authorName.lowercased()
            if snapshot.blockedUPNames.contains(where: { !$0.isEmpty && name.contains($0.lowercased()) }) {
                return true
            }
        }
        if !snapshot.blockedTitleKeywords.isEmpty {
            let title = item.title.lowercased()
            if snapshot.blockedTitleKeywords.contains(where: { !$0.isEmpty && title.contains($0.lowercased()) }) {
                return true
            }
        }
        if !snapshot.blockedZoneKeywords.isEmpty, !item.tname.isEmpty {
            let zone = item.tname.lowercased()
            if snapshot.blockedZoneKeywords.contains(where: { !$0.isEmpty && zone.contains($0.lowercased()) }) {
                return true
            }
        }
        return false
    }

    func shouldFilterReply(_ reply: PiliReplyItem, videoDesc: String = "") -> Bool {
        if snapshot.filterBlacklistedUPs, reply.mid > 0, blacklistedUIDs.contains(reply.mid) {
            return true
        }
        if snapshot.hideGoodsComments && reply.isGoods {
            return true
        }
        if snapshot.replyMaxAtCount > 0 {
            let atCount = reply.message.filter { $0 == "@" }.count
            if atCount >= snapshot.replyMaxAtCount { return true }
        }
        if snapshot.replyBlockAtOnly {
            let stripped = reply.message.trimmingCharacters(in: .whitespacesAndNewlines)
            if !stripped.isEmpty {
                let tokens = stripped.split(whereSeparator: \.isWhitespace)
                if !tokens.isEmpty && tokens.allSatisfy({ $0.hasPrefix("@") }) {
                    return true
                }
            }
        }
        if snapshot.replyBlockCopyDesc, !videoDesc.isEmpty {
            let d = videoDesc.trimmingCharacters(in: .whitespacesAndNewlines)
            let m = reply.message.trimmingCharacters(in: .whitespacesAndNewlines)
            if d.count >= 12 && m.count >= 12 && d.contains(m) {
                return true
            }
        }
        if !snapshot.replyBlockedKeywords.isEmpty {
            let msg = reply.message.lowercased()
            if snapshot.replyBlockedKeywords.contains(where: { !$0.isEmpty && msg.contains($0.lowercased()) }) {
                return true
            }
        }
        return false
    }

    func exportJSONData() throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(snapshot)
    }

    func importJSONData(_ data: Data) throws {
        let decoded = try JSONDecoder().decode(PiliSettingsSnapshot.self, from: data)
        snapshot = decoded
    }

    func resetDefaults() {
        snapshot = PiliSettingsSnapshot()
    }
}

// MARK: - Multi-Account Store

struct PiliSavedAccount: Identifiable, Codable, Equatable, Sendable {
    var id: Int { mid }
    let mid: Int
    var uname: String
    var face: String
    var level: Int
    var vipStatus: Int
    var credentials: PiliCredentials
    var updatedAt: Date
}

@MainActor
@Observable
final class PiliMultiAccountStore {
    static let shared = PiliMultiAccountStore()

    private let key = "litetalk.piliplus.accounts.v1"
    private(set) var accounts: [PiliSavedAccount] = []

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([PiliSavedAccount].self, from: data) {
            self.accounts = decoded
        }
    }

    func saveCurrent(session: PiliAccountSession, credentials: PiliCredentials) {
        guard session.mid > 0, credentials.isLoggedIn else { return }
        let entry = PiliSavedAccount(
            mid: session.mid,
            uname: session.uname,
            face: session.face,
            level: session.level,
            vipStatus: session.vipStatus,
            credentials: credentials,
            updatedAt: Date()
        )
        if let idx = accounts.firstIndex(where: { $0.mid == session.mid }) {
            accounts[idx] = entry
        } else {
            accounts.insert(entry, at: 0)
        }
        persist()
    }

    func remove(mid: Int) {
        accounts.removeAll { $0.mid == mid }
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(accounts) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: - Extended Playback, DASH, Subtitle, SponsorBlock Models

struct PiliDashTrack: Identifiable, Hashable, Sendable {
    var id: String { "\(trackID)_\(codecID)_\(bandwidth)" }
    let trackID: Int
    let baseURL: String
    let backupURLs: [String]
    let bandwidth: Int
    let codecs: String
    let codecID: Int
    let mimeType: String
    let width: Int
    let height: Int
    let frameRate: String
    let initRange: String
    let indexRange: String
}

struct PiliDashBundle: Sendable {
    let quality: Int
    var qualityLabel: String
    let availableQualities: [PiliQualityOption]
    let videoTracks: [PiliDashTrack]
    let audioTracks: [PiliDashTrack]
    let dolbyAudioTrack: PiliDashTrack?
    let flacAudioTrack: PiliDashTrack?
    let selectedVideo: PiliDashTrack
    let selectedAudio: PiliDashTrack?
    let headers: [String: String]
}

struct PiliSubtitleTrack: Identifiable, Hashable, Sendable {
    let id: String
    let lan: String
    let lanDoc: String
    let subtitleURL: String
    let isAI: Bool
}

struct PiliSubtitleCue: Identifiable, Hashable, Sendable {
    var id: String { "\(from)_\(to)" }
    let from: Double
    let to: Double
    let content: String
}

struct PiliVideoChapter: Identifiable, Hashable, Sendable {
    var id: String { "\(from)_\(title)" }
    let title: String
    let from: Double
    let to: Double
    let imgURL: String
}

struct PiliVideoshotData: Sendable {
    let pvDataURL: String
    let imgXLen: Int
    let imgYLen: Int
    let imgXSize: Int
    let imgYSize: Int
    let images: [String]
    let indices: [Int]

    func frameLocation(at seconds: Double) -> (imageURL: String, row: Int, col: Int)? {
        guard !images.isEmpty else { return nil }
        let idx: Int
        if indices.isEmpty {
            idx = max(0, Int(seconds / 5))
        } else {
            idx = max(0, (indices.lastIndex(where: { Double($0) <= seconds }) ?? 0))
        }
        let perImage = max(1, imgXLen * imgYLen)
        let imageIdx = min(images.count - 1, idx / perImage)
        let local = idx % perImage
        let row = local / max(1, imgXLen)
        let col = local % max(1, imgXLen)
        return (images[imageIdx], row, col)
    }
}

struct PiliAISummarySection: Identifiable, Hashable, Sendable {
    var id: String { "\(timestamp)_\(content)" }
    let timestamp: Double
    let content: String
}

struct PiliAISummaryOutline: Identifiable, Hashable, Sendable {
    var id: String { "\(timestamp)_\(title)" }
    let title: String
    let timestamp: Double
    let partOutline: [PiliAISummarySection]
}

struct PiliAISummary: Sendable {
    let summary: String
    let outlines: [PiliAISummaryOutline]
}

struct PiliVideoStaff: Identifiable, Hashable, Sendable {
    var id: Int { mid }
    let mid: Int
    let title: String
    let name: String
    let face: String
    let follower: Int
}

struct PiliUGCSeasonEpisode: Identifiable, Hashable, Sendable {
    var id: Int { aid }
    let aid: Int
    let cid: Int
    let bvid: String
    let title: String
    let duration: Int
    let coverURL: String
}

struct PiliUGCSeason: Identifiable, Hashable, Sendable {
    let id: Int
    let title: String
    let mid: Int
    let coverURL: String
    let intro: String
    let epCount: Int
    var isSubscribed: Bool
    let episodes: [PiliUGCSeasonEpisode]
}

struct PiliInteractiveChoice: Identifiable, Hashable, Sendable {
    let id: Int64
    let cid: Int
    let option: String
    let isDefault: Bool
}

struct PiliInteractiveNode: Sendable {
    let nodeID: Int64
    let title: String
    let cid: Int
    let choices: [PiliInteractiveChoice]
}

struct PiliSponsorSegment: Identifiable, Hashable, Sendable {
    var id: String { uuid }
    let uuid: String
    let category: PiliSponsorCategory
    let startTime: Double
    let endTime: Double
    let actionType: String
    let description: String
}

struct PiliEmoteItem: Identifiable, Hashable, Sendable {
    var id: String { text }
    let text: String
    let url: String
}

struct PiliEmotePackage: Identifiable, Hashable, Sendable {
    var id: Int { packageID }
    let packageID: Int
    let text: String
    let url: String
    let emotes: [PiliEmoteItem]
}

struct PiliVideoNote: Identifiable, Codable, Hashable, Sendable {
    let id: UUID
    let bvid: String
    let videoTitle: String
    let timestampSeconds: Double
    var content: String
    var updatedAt: Date
}

// MARK: - Live Extended Models

struct PiliLiveSubArea: Identifiable, Hashable, Sendable {
    var id: Int { areaID }
    let areaID: Int
    let parentID: Int
    let name: String
    let parentName: String
    let pic: String
}

struct PiliLiveArea: Identifiable, Hashable, Sendable {
    var id: Int { parentID }
    let parentID: Int
    let name: String
    let list: [PiliLiveSubArea]
}

struct PiliLiveDanmakuEvent: Identifiable, Hashable, Sendable {
    enum Kind: Sendable {
        case danmaku
        case superChat
        case gift
        case enter
        case system
    }

    let id: String
    let kind: Kind
    let uid: Int
    let senderName: String
    let text: String
    let colorHex: UInt32
    let medalName: String
    let medalLevel: Int
    let price: Double
    let timestamp: Date
}

struct PiliLiveSuperChat: Identifiable, Hashable, Sendable {
    let id: Int64
    let uid: Int
    let uname: String
    let face: String
    let message: String
    let price: Int
    let backgroundColor: String
    let startTime: TimeInterval
    let endTime: TimeInterval
}

struct PiliLiveEmoticon: Identifiable, Hashable, Sendable {
    var id: String { emoticonUnique }
    let emoticonUnique: String
    let emoji: String
    let url: String
    let isDynamic: Bool
}

struct PiliLiveQualityLine: Identifiable, Hashable, Sendable {
    var id: Int { qn }
    let qn: Int
    let desc: String
}

struct PiliLiveContributionUser: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let rank: Int
    let name: String
    let face: String
    let score: Int
    let guardLevel: Int
}

struct PiliFansMedalItem: Identifiable, Hashable, Sendable {
    var id: Int { medalID }
    let medalID: Int
    let medalName: String
    let level: Int
    let targetID: Int
    let targetName: String
    let targetFace: String
    let isLighted: Bool
    let isWearing: Bool
}

struct PiliLiveShieldConfig: Sendable {
    var keywords: [String]
    var blockedUsers: [(uid: Int, uname: String)]
}

// MARK: - PGC / Bangumi / Cheese / Article / Audio Models

struct PiliPGCEpisode: Identifiable, Hashable, Sendable {
    var id: Int { epID }
    let epID: Int
    let aid: Int
    let cid: Int
    let bvid: String
    let title: String
    let longTitle: String
    let coverURL: String
    let badge: String
    let duration: Int
}

struct PiliPGCSeasonBrief: Identifiable, Hashable, Sendable {
    var id: Int { seasonID }
    let seasonID: Int
    let title: String
}

struct PiliPGCSeasonDetail: Sendable {
    let seasonID: Int
    let mediaID: Int
    let title: String
    let subtitle: String
    let coverURL: String
    let evaluate: String
    let score: String
    let scoreCount: Int
    let viewsDesc: String
    let newEpDesc: String
    let styles: [String]
    var isFollowed: Bool
    var followStatus: Int
    let episodes: [PiliPGCEpisode]
    let seasons: [PiliPGCSeasonBrief]
    let sections: [(title: String, episodes: [PiliPGCEpisode])]
}

struct PiliPGCFilterOption: Identifiable, Hashable, Sendable {
    var id: String { value }
    let name: String
    let value: String
}

struct PiliPGCFilterGroup: Identifiable, Hashable, Sendable {
    var id: String { field }
    let field: String
    let title: String
    let options: [PiliPGCFilterOption]
}

struct PiliPGCReviewItem: Identifiable, Hashable, Sendable {
    var id: Int { reviewID }
    let reviewID: Int
    let authorName: String
    let authorAvatar: String
    let score: Int
    let content: String
    let ctime: TimeInterval
    var likes: Int
    var liked: Bool
    let isLong: Bool
}

struct PiliCheeseSeasonDetail: Sendable {
    let seasonID: Int
    let title: String
    let subtitle: String
    let coverURL: String
    let upName: String
    let upMid: Int
    let priceDesc: String
    let episodes: [PiliPGCEpisode]
}

struct PiliArticleDetail: Sendable {
    let cvID: Int
    let title: String
    let summary: String
    let bannerURL: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let publishTime: TimeInterval
    let viewCount: Int
    let likeCount: Int
    let replyCount: Int
    let paragraphs: [String]
    let imageURLs: [String]
}

struct PiliOpusDetail: Sendable {
    let opusID: String
    let title: String
    let authorName: String
    let authorMid: Int
    let authorFace: String
    let pubTime: String
    let textParagraphs: [String]
    let imageURLs: [String]
    let hasLivePhoto: Bool
    let likeCount: Int
    let commentCount: Int
}

struct PiliArticleListItem: Identifiable, Hashable, Sendable {
    var id: Int { cvID }
    let cvID: Int
    let title: String
    let summary: String
    let coverURL: String
    let authorName: String
    let viewCount: Int
    let likeCount: Int
}

struct PiliAudioTrack: Identifiable, Hashable, Sendable {
    var id: Int { sid }
    let sid: Int
    let title: String
    let author: String
    let coverURL: String
    let streamURL: String
    let duration: Int
    let intro: String
}

struct PiliPopularSeriesItem: Identifiable, Hashable, Sendable {
    var id: Int { number }
    let number: Int
    let name: String
    let subject: String
}

// MARK: - Dynamics / Whisper / Messages Models

struct PiliDynamicTopic: Identifiable, Hashable, Sendable {
    var id: Int { topicID }
    let topicID: Int
    let name: String
    let viewCount: Int
    let discussCount: Int
}

struct PiliMentionUser: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let name: String
    let face: String
    let fans: Int
}

struct PiliMsgUnreadSummary: Sendable {
    var reply: Int = 0
    var at: Int = 0
    var like: Int = 0
    var sysMsg: Int = 0
    var unfollowWhisper: Int = 0
    var followWhisper: Int = 0

    var total: Int {
        reply + at + like + sysMsg + unfollowWhisper + followWhisper
    }
}

enum PiliMsgFeedKind: String, CaseIterable, Identifiable, Sendable {
    case reply = "回复我的"
    case at = "@我的"
    case like = "收到的赞"
    case system = "系统通知"

    var id: String { rawValue }
}

struct PiliMsgFeedItem: Identifiable, Hashable, Sendable {
    let id: String
    let kind: PiliMsgFeedKind
    let title: String
    let subtitle: String
    let detailText: String
    let avatarURL: String
    let timeSeconds: TimeInterval
    let targetURI: String
}

struct PiliWhisperSession: Identifiable, Hashable, Sendable {
    var id: String { "\(talkerID)_\(sessionType)" }
    let talkerID: Int64
    let sessionType: Int
    var talkerName: String
    var talkerAvatar: String
    var lastMessagePreview: String
    var lastTimeSeconds: TimeInterval
    var unreadCount: Int
    var isTop: Bool
    var isDoNotDisturb: Bool
}

struct PiliWhisperMessage: Identifiable, Hashable, Sendable {
    let id: Int64
    let senderUID: Int64
    let receiverUID: Int64
    let msgType: Int
    let contentText: String
    let imageURL: String
    let cardTitle: String
    let cardURL: String
    let cardCover: String
    let timestamp: TimeInterval
    let isRecalled: Bool
}

struct PiliWhisperSettings: Sendable {
    var showUnfollowedFold: Bool = true
    var blockStrangerFollow: Bool = false
    var pushEnabled: Bool = true
}

// MARK: - Management / Logs / Downloads Models

struct PiliFollowTag: Identifiable, Hashable, Sendable {
    var id: Int { tagID }
    let tagID: Int
    var name: String
    var count: Int
}

struct PiliRelationUser: Identifiable, Hashable, Sendable {
    var id: Int { mid }
    let mid: Int
    let uname: String
    let face: String
    let sign: String
    var isFollowing: Bool
    var tagIDs: [Int]
}

struct PiliSubscriptionItem: Identifiable, Hashable, Sendable {
    var id: Int { seasonID }
    let seasonID: Int
    let title: String
    let coverURL: String
    let upperName: String
    let upperMid: Int
    let mediaCount: Int
}

struct PiliAccountLogEntry: Identifiable, Hashable, Sendable {
    let id: String
    let timeText: String
    let action: String
    let deltaText: String
    let detail: String
}

struct PiliLoginDeviceItem: Identifiable, Hashable, Sendable {
    let id: String
    let deviceName: String
    let loginTime: String
    let location: String
    let isCurrent: Bool
}

struct PiliDownloadTask: Identifiable, Codable, Hashable, Sendable {
    enum Status: String, Codable, Sendable {
        case queued
        case downloading
        case paused
        case completed
        case failed

        var title: String {
            switch self {
            case .queued: "排队中"
            case .downloading: "缓存中"
            case .paused: "已暂停"
            case .completed: "已缓存"
            case .failed: "失败"
            }
        }
    }

    var id: String { "\(bvid)_\(cid)" }
    let bvid: String
    let aid: Int
    let cid: Int
    let title: String
    let authorName: String
    let coverURL: String
    var qualityLabel: String
    var status: Status
    var progress: Double
    var downloadedBytes: Int64
    var totalBytes: Int64
    var localVideoRelativePath: String?
    var localAudioRelativePath: String?
    var localDanmakuRelativePath: String?
    var errorMessage: String?
    var createdAt: Date
}

// MARK: - Search Filters & Extended Tabs

enum PiliSearchOrder: String, CaseIterable, Identifiable, Sendable {
    case totalrank = "totalrank"
    case click = "click"
    case pubdate = "pubdate"
    case dm = "dm"
    case stow = "stow"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .totalrank: "综合排序"
        case .click: "最多播放"
        case .pubdate: "最新发布"
        case .dm: "最多弹幕"
        case .stow: "最多收藏"
        }
    }
}

enum PiliSearchDuration: Int, CaseIterable, Identifiable, Sendable {
    case all = 0
    case under10 = 1
    case m10to30 = 2
    case m30to60 = 3
    case over60 = 4

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .all: "全部时长"
        case .under10: "10分钟以下"
        case .m10to30: "10-30分钟"
        case .m30to60: "30-60分钟"
        case .over60: "60分钟以上"
        }
    }
}

enum PiliWatchLaterFilter: Int, CaseIterable, Identifiable, Sendable {
    case all = 0
    case unwatched = 2
    case watched = 1

    var id: Int { rawValue }
    var title: String {
        switch self {
        case .all: "全部"
        case .unwatched: "未看完"
        case .watched: "已看完"
        }
    }
}

// MARK: - Complete Port Additional Models & My Replies Store

struct PiliBGMDetail: Sendable {
    let musicID: String
    let title: String
    let musicians: String
    let coverURL: String
    let musicRank: String
    let jumpURL: String
    var wishCount: Int
    var wished: Bool
}

struct PiliMatchItem: Identifiable, Hashable, Sendable {
    var id: Int { contestID }
    let contestID: Int
    let gameName: String
    let seasonTitle: String
    let homeTeam: String
    let homeLogo: String
    let homeScore: Int
    let awayTeam: String
    let awayLogo: String
    let awayScore: Int
    let statusText: String
    let liveRoomID: Int
    let startTime: TimeInterval
}

struct PiliBubbleItem: Identifiable, Hashable, Sendable {
    let id: String
    let tribeeName: String
    let authorName: String
    let authorFace: String
    let title: String
    let content: String
    let images: [String]
    let likeCount: Int
    let commentCount: Int
}

struct PiliSpacePrivacyConfig: Sendable {
    var disableShowSchool: Bool = false
    var disableShowFollowList: Bool = false
    var disableShowFavInfo: Bool = false
    var disableShowBangumi: Bool = false
    var disableShowRecentCoins: Bool = false
    var disableShowRecentThumbs: Bool = false
    var disableShowPlayedGame: Bool = false
}

struct PiliComicItem: Identifiable, Hashable, Sendable {
    var id: Int { comicID }
    let comicID: Int
    let title: String
    let coverURL: String
    let styles: String
    let lastShortTitle: String
}

struct PiliShopItem: Identifiable, Hashable, Sendable {
    var id: Int { itemID }
    let itemID: Int
    let title: String
    let priceDesc: String
    let coverURL: String
    let jumpURL: String
}

struct PiliGuardMember: Identifiable, Hashable, Sendable {
    var id: Int { uid }
    let uid: Int
    let username: String
    let face: String
    let guardLevel: Int
    let medalName: String
    let medalLevel: Int
}

struct PiliMyReplyEntry: Identifiable, Codable, Hashable, Sendable {
    let id: UUID
    let oid: Int64
    let rpid: Int64
    let type: Int
    let targetTitle: String
    let message: String
    let createdAt: Date
    var visibilityStatus: String
}

@MainActor
@Observable
final class PiliMyReplyRecordStore {
    static let shared = PiliMyReplyRecordStore()
    private let key = "litetalk.piliplus.myreplies.v1"
    private(set) var items: [PiliMyReplyEntry] = []

    private init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([PiliMyReplyEntry].self, from: data) {
            items = decoded
        }
    }

    func record(oid: Int64, rpid: Int64, type: Int = 1, targetTitle: String, message: String) {
        let entry = PiliMyReplyEntry(
            id: UUID(), oid: oid, rpid: rpid, type: type,
            targetTitle: targetTitle, message: message,
            createdAt: Date(), visibilityStatus: "未检测"
        )
        items.insert(entry, at: 0)
        if items.count > 100 { items = Array(items.prefix(100)) }
        persist()
    }

    func updateVisibility(id: UUID, status: String) {
        if let idx = items.firstIndex(where: { $0.id == id }) {
            items[idx].visibilityStatus = status
            persist()
        }
    }

    func delete(id: UUID) {
        items.removeAll { $0.id == id }
        persist()
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(items) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: - Parity Extensions: Account Scope, Reply Drafts, Haptics, Toast, Gaia & Cloud Models

enum PiliAccountScope: String, CaseIterable, Codable, Identifiable, Sendable {
    case main = "main"
    case recommend = "recommend"
    case video = "video"
    case dynamics = "dynamics"

    var id: String { rawValue }
    var title: String {
        switch self {
        case .main: "主账号"
        case .recommend: "首页推荐"
        case .video: "视频播放"
        case .dynamics: "动态信息流"
        }
    }
}

struct PiliImSettingEntry: Identifiable, Hashable, Sendable {
    var id: Int { key }
    let key: Int
    var title: String
    var subtitle: String
    var switchOn: Bool
    var isReadOnlyText: Bool = false
}

struct PiliWhisperBlockListResult: Sendable {
    let items: [String]
    let listLimit: Int
    let charLimit: Int
    let listLimitText: String
}

struct PiliLiveEmoteGroup: Identifiable, Hashable, Sendable {
    var id: Int { pkgID }
    let pkgID: Int
    let pkgName: String
    let pkgPic: String
    let emotes: [PiliLiveEmoteEntry]
}

struct PiliLiveEmoteEntry: Identifiable, Hashable, Sendable {
    var id: String { "\(emoticonUnique)_\(emoji)" }
    let emoji: String
    let emoticonUnique: String
    let url: String
    let isRoomEmote: Bool
}

struct PiliDynamicReserveInfo: Identifiable, Hashable, Sendable {
    var id: Int { sid }
    let sid: Int
    let title: String
    let desc: String
    let total: Int
    let livePlanStartTime: TimeInterval
    let isFollow: Bool
}

struct PiliFolloweeVoteItem: Identifiable, Hashable, Sendable {
    var id: String { "\(uid)_\(voteIndex)" }
    let uid: Int
    let uname: String
    let face: String
    let optionDesc: String
    let voteIndex: Int
}

struct PiliCloudNoteItem: Identifiable, Hashable, Sendable {
    var id: String { "\(noteID)_\(cvid)" }
    let noteID: Int
    let cvid: Int
    let aid: Int
    let title: String
    let summary: String
    let contentText: String
    let authorName: String
    let authorFace: String
    let pubTime: TimeInterval
    let isPublished: Bool
}

struct PiliUploadedImageInfo: Hashable, Sendable {
    let imageURL: String
    let imageWidth: Int
    let imageHeight: Int
    let imageType: String
    let sizeKB: Double
}

struct PiliMemberOpusItem: Identifiable, Hashable, Sendable {
    var id: String { opusID }
    let opusID: String
    let title: String
    let summary: String
    let coverURL: String
    let statText: String
    let pubTimeText: String
}

struct PiliSpaceReserveCard: Identifiable, Hashable, Sendable {
    var id: Int { sid }
    let sid: Int
    let title: String
    let startText: String
    var total: Int
    var isFollow: Bool
}

struct PiliMemberSpaceOverview: Sendable {
    let topVideo: PiliVideoItem?
    let liveRoomID: Int
    let liveTitle: String
    let reserves: [PiliSpaceReserveCard]
    let featuredVideos: [PiliVideoItem]
    let storyCount: Int
}

struct PiliGaiaVgateChallenge: Sendable {
    let type: String
    let token: String
    let gt: String
    let challenge: String
    let vVoucher: String
}

struct PiliUpstreamReleaseInfo: Sendable {
    let tagName: String
    let name: String
    let publishedAt: String
    let htmlURL: String
    let body: String
}

@MainActor
final class PiliReplyDraftStore {
    static let shared = PiliReplyDraftStore()
    private let key = "litetalk.piliplus.replyDrafts.v1"
    private var cache: [String: String] = [:]

    private init() {
        cache = UserDefaults.standard.dictionary(forKey: key) as? [String: String] ?? [:]
    }

    func load(key draftKey: String) -> String {
        guard PiliPlusSettingsStore.shared.snapshot.saveReplyDraft else { return "" }
        return cache[draftKey] ?? ""
    }

    func save(key draftKey: String, text: String) {
        guard PiliPlusSettingsStore.shared.snapshot.saveReplyDraft else { return }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
            cache.removeValue(forKey: draftKey)
        } else {
            cache[draftKey] = text
        }
        UserDefaults.standard.set(cache, forKey: key)
    }

    func clear(key draftKey: String) {
        cache.removeValue(forKey: draftKey)
        UserDefaults.standard.set(cache, forKey: key)
    }
}

@MainActor
enum PiliHaptics {
    static func impact(_ style: UIImpactFeedbackGenerator.FeedbackStyle = .light) {
        guard PiliPlusSettingsStore.shared.snapshot.hapticFeedbackEnabled else { return }
        UIImpactFeedbackGenerator(style: style).impactOccurred()
    }
}

@MainActor
@Observable
final class PiliGaiaVgateCoordinator {
    static let shared = PiliGaiaVgateCoordinator()
    var pendingVVoucher: String?
    var toastMessage: String?

    private init() {}

    func present(vVoucher: String) {
        let trimmed = vVoucher.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if pendingVVoucher == nil {
            pendingVVoucher = trimmed
        }
    }

    func showToast(_ message: String) {
        toastMessage = message
        Task {
            try? await Task.sleep(for: .seconds(2.2))
            if toastMessage == message {
                toastMessage = nil
            }
        }
    }
}

struct PiliToastBanner: View {
    let message: String?
    var opacity: Double = PiliPlusSettingsStore.shared.snapshot.toastOpacity

    var body: some View {
        if let message, !message.isEmpty {
            Text(message)
                .font(.caption.weight(.medium))
                .foregroundStyle(.white)
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(Color.black.opacity(min(1, max(0.3, opacity))), in: Capsule())
                .shadow(radius: 4)
                .padding(.bottom, 18)
                .transition(.opacity)
        }
    }
}
