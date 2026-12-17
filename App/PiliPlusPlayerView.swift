import AVFoundation
import AVKit
import Observation
import SwiftUI
import UIKit

// MARK: - Authenticated Image Loader (Referer + Cache)

@MainActor
final class PiliImageCache {
    static let shared = PiliImageCache()
    private let cache = NSCache<NSString, UIImage>()
    private var inFlight: [String: Task<UIImage?, Never>] = [:]

    private init() {
        cache.countLimit = 400
        cache.totalCostLimit = 100 * 1024 * 1024
    }

    func cached(_ rawURL: String) -> UIImage? {
        cache.object(forKey: rawURL as NSString)
    }

    func clearCache() {
        cache.removeAllObjects()
    }

    func load(_ rawURL: String) async -> UIImage? {
        let normalized = PiliFormat.httpsURL(rawURL)
        guard !normalized.isEmpty, let url = URL(string: normalized) else { return nil }
        if let hit = cache.object(forKey: normalized as NSString) {
            return hit
        }
        if let existing = inFlight[normalized] {
            return await existing.value
        }
        let task = Task<UIImage?, Never> {
            var req = URLRequest(url: url)
            req.timeoutInterval = 14
            req.setValue(PiliPlusAPIClient.referer, forHTTPHeaderField: "Referer")
            req.setValue(PiliPlusAPIClient.browserUserAgent, forHTTPHeaderField: "User-Agent")
            guard let (data, resp) = try? await URLSession.shared.data(for: req),
                  let http = resp as? HTTPURLResponse,
                  (200..<300).contains(http.statusCode),
                  let img = UIImage(data: data) else {
                return nil
            }
            return img
        }
        inFlight[normalized] = task
        let img = await task.value
        inFlight.removeValue(forKey: normalized)
        if let img {
            cache.setObject(img, forKey: normalized as NSString, cost: Int(img.size.width * img.size.height * 4))
        }
        return img
    }
}

struct PiliRemoteImage: View {
    let url: String
    var placeholderSymbol: String = "photo"
    var cornerRadius: CGFloat = 8

    @State private var image: UIImage?
    @State private var loadedKey: String = ""

    var body: some View {
        ZStack {
            Color(uiColor: .secondarySystemFill)
            if let image, loadedKey == url {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFill()
            } else {
                Image(systemName: placeholderSymbol)
                    .font(.callout)
                    .foregroundStyle(.tertiary)
            }
        }
        .clipped()
        .clipShape(RoundedRectangle(cornerRadius: cornerRadius, style: .continuous))
        .task(id: url) {
            let target = url
            guard !target.isEmpty else {
                image = nil
                loadedKey = ""
                return
            }
            if let cached = PiliImageCache.shared.cached(PiliFormat.httpsURL(target)) {
                image = cached
                loadedKey = target
                return
            }
            if let fetched = await PiliImageCache.shared.load(target), !Task.isCancelled {
                image = fetched
                loadedKey = target
            }
        }
    }
}

// MARK: - Player Controller (DASH / PiP / Subtitles / SponsorBlock / Danmaku)

@MainActor
@Observable
final class PiliPlusPlayerController {
    struct ActiveDanmaku: Identifiable {
        let id: String
        let item: PiliDanmakuItem
        let track: Int
        let spawnDate: Date
        let duration: Double
    }

    let player = AVPlayer()
    var isPlaying = false
    var isBuffering = true
    var currentSeconds: Double = 0
    var durationSeconds: Double = 0
    var playbackRate: Float = PiliPlusSettingsStore.shared.snapshot.defaultRate
    var volumeLevel: Float = 1.0
    var brightnessLevel: Double = 1.0
    var isMuted = false
    var audioOnlyMode = PiliPlusSettingsStore.shared.snapshot.audioOnlyDefault
    var danmakuEnabled = PiliPlusSettingsStore.shared.snapshot.danmakuEnabled
    var currentQualityLabel: String = "默认画质"
    var currentQuality: Int = PiliPlusSettingsStore.shared.snapshot.defaultQuality
    var availableQualities: [PiliQualityOption] = []
    var currentCodec: PiliVideoCodec = PiliPlusSettingsStore.shared.preferredCodec
    var errorMessage: String?

    var currentCID: Int = 0
    var currentBVID: String = ""
    var mediaTitle: String = ""
    var mediaArtist: String = ""
    var activeMediaURL: URL?
    var activeStreamHeaders: [String: String] = [:]
    var energyBuckets: [CGFloat] = []

    var availableSubtitles: [PiliSubtitleTrack] = []
    var selectedSubtitleID: String?
    var subtitleCues: [PiliSubtitleCue] = []
    var currentSubtitleText: String?

    var chapters: [PiliVideoChapter] = []
    var videoshot: PiliVideoshotData?

    var sponsorSegments: [PiliSponsorSegment] = []
    var activeSponsorPrompt: PiliSponsorSegment?
    private var skippedSponsorIDs: Set<String> = []

    var selectedDanmakuForAction: PiliDanmakuItem?
    var pipSupported: Bool = AVPictureInPictureController.isPictureInPictureSupported()
    weak var pipController: AVPictureInPictureController?

    var onPlaybackEnded: (() -> Void)?

    private(set) var activeDanmaku: [ActiveDanmaku] = []
    private var allDanmaku: [PiliDanmakuItem] = []
    private var nextDanmakuIndex = 0
    private var trackBusyUntil: [Date] = Array(repeating: .distantPast, count: 8)
    private var timeObserver: Any?
    private var statusObservation: NSKeyValueObservation?
    private var controlObservation: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var isScrubbing = false

    func configure(
        stream: PiliPlayStream,
        title: String = "",
        artist: String = "",
        resumeAt seconds: Double = 0
    ) {
        configurePlaybackURL(
            url: stream.url,
            quality: stream.quality,
            qualityLabel: stream.qualityLabel,
            qualities: stream.availableQualities,
            headers: stream.headers,
            title: title,
            artist: artist,
            resumeAt: seconds
        )
    }

    func configurePlaybackURL(
        url: URL,
        quality: Int,
        qualityLabel: String,
        qualities: [PiliQualityOption],
        headers: [String: String],
        title: String = "",
        artist: String = "",
        resumeAt seconds: Double = 0
    ) {
        cleanupObservers()
        errorMessage = nil
        isBuffering = true
        currentQuality = quality
        currentQualityLabel = audioOnlyMode ? "\(qualityLabel) · 纯音频" : qualityLabel
        availableQualities = qualities
        activeMediaURL = url
        activeStreamHeaders = headers
        if !title.isEmpty { mediaTitle = title }
        if !artist.isEmpty { mediaArtist = artist }

        let asset = AVURLAsset(url: url, options: headers.isEmpty ? nil : [
            "AVURLAssetHTTPHeaderFieldsKey": headers,
        ])
        let item = AVPlayerItem(asset: asset)
        let snap = PiliPlusSettingsStore.shared.snapshot
        if snap.enableSuperResolution || snap.enableLoudnorm {
            PiliVideoEnhancementProcessor.applyEnhancements(
                to: item,
                enableSuperRes: snap.enableSuperResolution,
                enableLoudnorm: snap.enableLoudnorm
            )
        }
        player.replaceCurrentItem(with: item)
        player.isMuted = isMuted
        player.volume = volumeLevel

        statusObservation = item.observe(\.status, options: [.new]) { [weak self] observedItem, _ in
            let status = observedItem.status
            let errMsg = observedItem.error?.localizedDescription
            let itemDur = observedItem.duration.seconds
            Task { @MainActor [weak self] in
                guard let self else { return }
                switch status {
                case .readyToPlay:
                    self.isBuffering = false
                    if itemDur.isFinite && itemDur > 0 {
                        self.durationSeconds = itemDur
                    }
                    if seconds > 1 {
                        self.seek(to: seconds)
                    }
                    if PiliPlusSettingsStore.shared.snapshot.autoPlay {
                        self.player.playImmediately(atRate: self.playbackRate)
                    }
                    PiliAudioSessionCoordinator.shared.activatePlayback(
                        title: self.mediaTitle,
                        artist: self.mediaArtist,
                        duration: self.durationSeconds,
                        currentTime: self.currentSeconds,
                        rate: self.playbackRate,
                        player: self.player
                    )
                case .failed:
                    self.isBuffering = false
                    self.errorMessage = errMsg ?? "视频流加载失败"
                    PiliLogStore.shared.log(.error, category: "Player", errMsg ?? "视频流加载失败")
                default:
                    break
                }
            }
        }

        controlObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] p, _ in
            let state = p.timeControlStatus
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.isPlaying = (state == .playing)
                if state == .playing { self.isBuffering = false }
                else if state == .waitingToPlayAtSpecifiedRate { self.isBuffering = true }
            }
        }

        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.onPlaybackEnded?()
            }
        }

        let interval = CMTime(seconds: 0.25, preferredTimescale: 600)
        timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { [weak self] cmTime in
            let sec = cmTime.seconds
            Task { @MainActor [weak self] in
                guard let self, !self.isScrubbing else { return }
                if sec.isFinite {
                    self.currentSeconds = max(0, sec)
                }
                if let itemDur = self.player.currentItem?.duration.seconds, itemDur.isFinite, itemDur > 0 {
                    self.durationSeconds = itemDur
                }
                self.advanceDanmaku(at: self.currentSeconds)
                self.updateSubtitle(at: self.currentSeconds)
                self.evaluateSponsorBlock(at: self.currentSeconds)
            }
        }
    }

    func setDanmakuItems(_ items: [PiliDanmakuItem]) {
        allDanmaku = items
        computeEnergyBuckets(from: items)
        resetDanmakuCursor(to: currentSeconds)
    }

    private func computeEnergyBuckets(from items: [PiliDanmakuItem]) {
        guard !items.isEmpty else { energyBuckets = []; return }
        let maxT = max(durationSeconds, items.map(\.timeSeconds).max() ?? 1, 1)
        let count = 32
        var counts = Array(repeating: 0, count: count)
        for dm in items {
            let idx = min(count - 1, max(0, Int((dm.timeSeconds / maxT) * Double(count))))
            counts[idx] += 1
        }
        let peak = CGFloat(max(1, counts.max() ?? 1))
        energyBuckets = counts.map { CGFloat($0) / peak }
    }

    func setSubtitles(_ tracks: [PiliSubtitleTrack]) {
        availableSubtitles = tracks
        subtitleCues = []
        currentSubtitleText = nil
        selectedSubtitleID = nil
        guard PiliPlusSettingsStore.shared.snapshot.subtitleEnabled,
              let preferred = tracks.first(where: { $0.lan.contains("zh") }) ?? tracks.first else {
            return
        }
        Task { await selectSubtitle(track: preferred) }
    }

    func selectSubtitle(track: PiliSubtitleTrack?) async {
        guard let track else {
            selectedSubtitleID = nil
            subtitleCues = []
            currentSubtitleText = nil
            return
        }
        selectedSubtitleID = track.id
        if let cues = try? await PiliPlusAPIClient.shared.fetchSubtitleCues(url: track.subtitleURL) {
            subtitleCues = cues
            updateSubtitle(at: currentSeconds)
        }
    }

    func appendSentDanmaku(text: String) {
        let mine = PiliDanmakuItem(
            id: "self_\(UUID().uuidString)",
            timeSeconds: currentSeconds,
            mode: .scroll,
            fontSize: 18,
            colorRGB: 0xFB7299,
            text: text
        )
        let now = Date()
        let speed = PiliPlusSettingsStore.shared.snapshot.danmakuSpeed
        activeDanmaku.append(ActiveDanmaku(id: mine.id, item: mine, track: 0, spawnDate: now, duration: speed))
    }

    func togglePlayPause() {
        if isPlaying {
            player.pause()
        } else {
            player.playImmediately(atRate: playbackRate)
        }
    }

    func setRate(_ rate: Float) {
        playbackRate = rate
        if isPlaying {
            player.rate = rate
        }
    }

    func setVolume(_ vol: Float) {
        volumeLevel = max(0, min(1, vol))
        player.volume = volumeLevel
    }

    func toggleMute() {
        isMuted.toggle()
        player.isMuted = isMuted
    }

    func toggleDanmaku() {
        danmakuEnabled.toggle()
        PiliPlusSettingsStore.shared.snapshot.danmakuEnabled = danmakuEnabled
        if !danmakuEnabled {
            activeDanmaku.removeAll()
        } else {
            resetDanmakuCursor(to: currentSeconds)
        }
    }

    func startPiP() {
        pipController?.startPictureInPicture()
    }

    func beginScrubbing() {
        isScrubbing = true
    }

    func endScrubbing(at seconds: Double) {
        isScrubbing = false
        seek(to: seconds)
    }

    func seek(to seconds: Double) {
        let clamped = max(0, durationSeconds > 0 ? min(durationSeconds, seconds) : seconds)
        currentSeconds = clamped
        player.seek(to: CMTime(seconds: clamped, preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
        resetDanmakuCursor(to: clamped)
        updateSubtitle(at: clamped)
    }

    func seekBy(delta: Double) {
        seek(to: currentSeconds + delta)
    }

    func skipSponsorSegment(_ seg: PiliSponsorSegment) {
        skippedSponsorIDs.insert(seg.uuid)
        activeSponsorPrompt = nil
        seek(to: seg.endTime)
    }

    func teardown() {
        cleanupObservers()
        player.pause()
        player.replaceCurrentItem(with: nil)
        activeDanmaku.removeAll()
        subtitleCues.removeAll()
        sponsorSegments.removeAll()
        activeSponsorPrompt = nil
    }

    private func cleanupObservers() {
        if let timeObserver {
            player.removeTimeObserver(timeObserver)
            self.timeObserver = nil
        }
        statusObservation?.invalidate()
        statusObservation = nil
        controlObservation?.invalidate()
        controlObservation = nil
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
    }

    private func updateSubtitle(at time: Double) {
        guard PiliPlusSettingsStore.shared.snapshot.subtitleEnabled,
              selectedSubtitleID != nil,
              !subtitleCues.isEmpty else {
            currentSubtitleText = nil
            return
        }
        if let hit = subtitleCues.first(where: { time >= $0.from && time <= $0.to }) {
            currentSubtitleText = hit.content
        } else {
            currentSubtitleText = nil
        }
    }

    private func evaluateSponsorBlock(at time: Double) {
        let settings = PiliPlusSettingsStore.shared
        guard settings.snapshot.sponsorBlockEnabled, !sponsorSegments.isEmpty else {
            activeSponsorPrompt = nil
            return
        }
        if let active = sponsorSegments.first(where: { time >= $0.startTime && time < $0.endTime - 0.3 && !skippedSponsorIDs.contains($0.uuid) }) {
            let action = settings.action(for: active.category)
            switch action {
            case .autoSkip:
                skipSponsorSegment(active)
            case .manualSkip:
                activeSponsorPrompt = active
            case .showOnly, .ignore:
                activeSponsorPrompt = nil
            }
        } else {
            activeSponsorPrompt = nil
        }
    }

    private func resetDanmakuCursor(to time: Double) {
        activeDanmaku.removeAll()
        trackBusyUntil = Array(repeating: .distantPast, count: 8)
        nextDanmakuIndex = allDanmaku.firstIndex(where: { $0.timeSeconds >= max(0, time - 0.5) }) ?? allDanmaku.count
    }

    private func advanceDanmaku(at time: Double) {
        guard danmakuEnabled, isPlaying else { return }
        let snap = PiliPlusSettingsStore.shared.snapshot
        let now = Date()
        activeDanmaku.removeAll { now.timeIntervalSince($0.spawnDate) > $0.duration }

        var recentTexts = Set<String>()
        if snap.danmakuMergeDuplicates {
            for active in activeDanmaku {
                recentTexts.insert(active.item.text)
            }
        }

        while nextDanmakuIndex < allDanmaku.count {
            let item = allDanmaku[nextDanmakuIndex]
            if item.timeSeconds > time + 0.25 { break }
            nextDanmakuIndex += 1
            if item.timeSeconds < time - 2.0 { continue }

            // Block filters
            if snap.danmakuBlockScroll && item.mode == .scroll { continue }
            if snap.danmakuBlockTop && item.mode == .top { continue }
            if snap.danmakuBlockBottom && item.mode == .bottom { continue }
            if snap.danmakuBlockColor && item.colorRGB != 0xFFFFFF { continue }
            if snap.danmakuBlockGuest && item.pool == 2 { continue }
            if snap.danmakuMergeDuplicates && recentTexts.contains(item.text) { continue }
            if matchesLocalBlockRule(item, rules: snap.localDanmakuRules) { continue }

            guard activeDanmaku.count < 28 else { continue }
            recentTexts.insert(item.text)
            let track = pickTrack(now: now, maxTracks: max(2, Int(round(8.0 * snap.danmakuDisplayArea))))
            let life = item.mode == .scroll ? max(3.5, snap.danmakuSpeed) : 3.2
            trackBusyUntil[track] = now.addingTimeInterval(item.mode == .scroll ? 1.2 : 3.2)
            activeDanmaku.append(ActiveDanmaku(
                id: item.id,
                item: item,
                track: track,
                spawnDate: now,
                duration: life
            ))
        }
    }

    private func matchesLocalBlockRule(_ item: PiliDanmakuItem, rules: [PiliDanmakuBlockRule]) -> Bool {
        for rule in rules where !rule.filter.isEmpty {
            switch rule.kind {
            case .keyword:
                if item.text.localizedCaseInsensitiveContains(rule.filter) { return true }
            case .regex:
                if let re = try? NSRegularExpression(pattern: rule.filter, options: .caseInsensitive),
                   re.firstMatch(in: item.text, range: NSRange(item.text.startIndex..., in: item.text)) != nil {
                    return true
                }
            case .userHash:
                if !item.userHash.isEmpty && item.userHash == rule.filter { return true }
            }
        }
        return false
    }

    private func pickTrack(now: Date, maxTracks: Int) -> Int {
        let count = min(trackBusyUntil.count, max(2, maxTracks))
        for idx in 0..<count where trackBusyUntil[idx] <= now {
            return idx
        }
        return Int.random(in: 0..<count)
    }
}

// MARK: - AVPlayerLayer Backing View with PiP Controller

struct PiliVideoSurfaceView: UIViewRepresentable {
    let player: AVPlayer
    var onPiPControllerReady: ((AVPictureInPictureController?) -> Void)? = nil

    final class PlayerContainerView: UIView {
        override static var layerClass: AnyClass { AVPlayerLayer.self }
        var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }
    }

    final class Coordinator: NSObject, AVPictureInPictureControllerDelegate {
        var pipController: AVPictureInPictureController?
    }

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIView(context: Context) -> PlayerContainerView {
        let view = PlayerContainerView()
        view.backgroundColor = .black
        view.playerLayer.videoGravity = .resizeAspect
        view.playerLayer.player = player
        if AVPictureInPictureController.isPictureInPictureSupported() {
            let pip = AVPictureInPictureController(playerLayer: view.playerLayer)
            pip?.delegate = context.coordinator
            pip?.canStartPictureInPictureAutomaticallyFromInline = PiliPlusSettingsStore.shared.snapshot.autoPiPEnabled
            context.coordinator.pipController = pip
            DispatchQueue.main.async {
                onPiPControllerReady?(pip)
            }
        }
        return view
    }

    func updateUIView(_ uiView: PlayerContainerView, context: Context) {
        if uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
        context.coordinator.pipController?.canStartPictureInPictureAutomaticallyFromInline = PiliPlusSettingsStore.shared.snapshot.autoPiPEnabled
    }
}

// MARK: - Danmaku Overlay

struct PiliDanmakuOverlay: View {
    let items: [PiliPlusPlayerController.ActiveDanmaku]
    var fontScale: Double = PiliPlusSettingsStore.shared.snapshot.danmakuFontScale
    var opacity: Double = PiliPlusSettingsStore.shared.snapshot.danmakuOpacity
    var displayArea: Double = PiliPlusSettingsStore.shared.snapshot.danmakuDisplayArea
    var strokeEnabled: Bool = PiliPlusSettingsStore.shared.snapshot.danmakuStrokeEnabled
    var colorfulEnabled: Bool = PiliPlusSettingsStore.shared.snapshot.danmakuColorfulEnabled
    var allowInteractiveTap: Bool = false
    var onTapDanmaku: ((PiliDanmakuItem) -> Void)? = nil

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30.0)) { context in
            GeometryReader { geo in
                let trackHeight = max(20, (geo.size.height * max(0.25, displayArea)) / 8.0)
                ForEach(items) { active in
                    let elapsed = max(0, context.date.timeIntervalSince(active.spawnDate))
                    let progress = min(1.0, elapsed / active.duration)
                    let textColor: Color = colorfulEnabled
                        ? Color(
                            red: Double((active.item.colorRGB >> 16) & 0xFF) / 255.0,
                            green: Double((active.item.colorRGB >> 8) & 0xFF) / 255.0,
                            blue: Double(active.item.colorRGB & 0xFF) / 255.0
                        )
                        : .white
                    let scaledSize = active.item.fontSize * CGFloat(fontScale)
                    if active.item.mode == .scroll {
                        let startX = geo.size.width + 40
                        let endX = -max(180, CGFloat(active.item.text.count) * scaledSize)
                        let curX = startX + (endX - startX) * progress
                        danmakuLabel(active.item, color: textColor, size: scaledSize)
                            .position(x: curX, y: 16 + CGFloat(active.track) * trackHeight)
                    } else {
                        let yPos = active.item.mode == .top
                            ? (18 + CGFloat(active.track % 4) * trackHeight)
                            : (geo.size.height - 24 - CGFloat(active.track % 4) * trackHeight)
                        danmakuLabel(active.item, color: textColor, size: scaledSize)
                            .position(x: geo.size.width / 2, y: yPos)
                    }
                }
            }
        }
        .opacity(opacity)
        .allowsHitTesting(allowInteractiveTap)
        .clipped()
    }

    @ViewBuilder
    private func danmakuLabel(_ item: PiliDanmakuItem, color: Color, size: CGFloat) -> some View {
        if allowInteractiveTap {
            Button {
                onTapDanmaku?(item)
            } label: {
                Text(item.text)
                    .font(.system(size: size, weight: .semibold))
                    .foregroundStyle(color)
                    .shadow(color: strokeEnabled ? .black.opacity(0.95) : .clear, radius: strokeEnabled ? 1.5 : 0, x: strokeEnabled ? 1 : 0, y: strokeEnabled ? 1 : 0)
                    .shadow(color: strokeEnabled ? .black.opacity(0.85) : .clear, radius: strokeEnabled ? 0.5 : 0, x: strokeEnabled ? -0.5 : 0, y: strokeEnabled ? -0.5 : 0)
                    .lineLimit(1)
                    .fixedSize()
            }
            .buttonStyle(.plain)
        } else {
            Text(item.text)
                .font(.system(size: size, weight: .semibold))
                .foregroundStyle(color)
                .shadow(color: strokeEnabled ? .black.opacity(0.95) : .clear, radius: strokeEnabled ? 1.5 : 0, x: strokeEnabled ? 1 : 0, y: strokeEnabled ? 1 : 0)
                .shadow(color: strokeEnabled ? .black.opacity(0.85) : .clear, radius: strokeEnabled ? 0.5 : 0, x: strokeEnabled ? -0.5 : 0, y: strokeEnabled ? -0.5 : 0)
                .lineLimit(1)
                .fixedSize()
        }
    }
}

// MARK: - Complete Video Player View

struct PiliPlusPlayerView: View {
    let controller: PiliPlusPlayerController
    var onSelectQuality: ((Int) -> Void)? = nil
    var onQuickShare: (() -> Void)? = nil

    @Environment(\.scenePhase) private var scenePhase
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var showControls = true
    @State private var hideWorkItem: DispatchWorkItem?
    @State private var showFullscreen = false
    @State private var showDanmakuSettings = false
    @State private var showCastSheet = false
    @State private var showSponsorSubmit = false
    @State private var scrubValue: Double = 0
    @State private var isDraggingSlider = false
    @State private var seekHint: String?
    @State private var gifExportURL: URL?

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)

    var body: some View {
        ZStack {
            Color.black
            PiliVideoSurfaceView(player: controller.player) { pip in
                controller.pipController = pip
            }

            if controller.audioOnlyMode {
                VStack(spacing: 8) {
                    Image(systemName: "headphones.circle.fill")
                        .font(.system(size: 46))
                        .foregroundStyle(biliPink)
                    Text("后台纯音频播放模式")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(Color.white)
                    if !controller.mediaTitle.isEmpty {
                        Text(controller.mediaTitle)
                            .font(.caption)
                            .foregroundStyle(Color.white.opacity(0.75))
                            .lineLimit(1)
                            .padding(.horizontal, 24)
                    }
                }
            }

            if controller.brightnessLevel < 0.99 {
                Color.black.opacity(max(0, min(0.75, 1.0 - controller.brightnessLevel)))
                    .allowsHitTesting(false)
            }

            PiliPlayerGestureOverlay(
                controller: controller,
                onToggleControls: toggleControlsVisibility,
                onHint: { text, autoClear in
                    if let text {
                        if autoClear {
                            flashSeekHint(text)
                        } else {
                            seekHint = text
                        }
                    } else {
                        seekHint = nil
                    }
                }
            )

            if controller.danmakuEnabled {
                PiliDanmakuOverlay(
                    items: controller.activeDanmaku,
                    fontScale: settings.snapshot.danmakuFontScale,
                    opacity: settings.snapshot.danmakuOpacity,
                    displayArea: settings.snapshot.danmakuDisplayArea,
                    strokeEnabled: settings.snapshot.danmakuStrokeEnabled,
                    colorfulEnabled: settings.snapshot.danmakuColorfulEnabled,
                    allowInteractiveTap: showControls
                ) { item in
                    controller.selectedDanmakuForAction = item
                }
            }

            if let subText = controller.currentSubtitleText, settings.snapshot.subtitleEnabled {
                VStack {
                    Spacer()
                    Text(subText)
                        .font(.system(size: settings.snapshot.subtitleFontSize, weight: .medium))
                        .foregroundStyle(Color.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(Color.black.opacity(settings.snapshot.subtitleBgOpacity), in: RoundedRectangle(cornerRadius: 6))
                        .padding(.horizontal, 16)
                        .padding(.bottom, showControls ? 54 : 12)
                }
                .allowsHitTesting(false)
            }

            if let seg = controller.activeSponsorPrompt {
                VStack {
                    Spacer()
                    HStack(spacing: 6) {
                        Spacer()
                        Button {
                            controller.skipSponsorSegment(seg)
                            flashSeekHint("已跳过「\(seg.category.title)」")
                        } label: {
                            Label("跳过 \(seg.category.title)", systemImage: "forward.end.fill")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color.white)
                                .padding(.horizontal, 10)
                                .padding(.vertical, 6)
                                .background(biliPink.opacity(0.92), in: Capsule())
                        }
                        Button {
                            Task {
                                try? await PiliPlusAPIClient.shared.voteSponsorSegment(uuid: seg.uuid, server: settings.snapshot.sponsorBlockServer, type: 1)
                                flashSeekHint("已赞该空降片段")
                            }
                        } label: {
                            Image(systemName: "hand.thumbsup.fill")
                                .font(.caption2)
                                .foregroundStyle(Color.white)
                                .padding(7)
                                .background(Color.green.opacity(0.85), in: Circle())
                        }
                        Button {
                            Task {
                                try? await PiliPlusAPIClient.shared.voteSponsorSegment(uuid: seg.uuid, server: settings.snapshot.sponsorBlockServer, type: 0)
                                flashSeekHint("已踩该空降片段")
                            }
                        } label: {
                            Image(systemName: "hand.thumbsdown.fill")
                                .font(.caption2)
                                .foregroundStyle(Color.white)
                                .padding(7)
                                .background(Color.black.opacity(0.7), in: Circle())
                        }
                    }
                    .padding(.trailing, 12)
                    .padding(.bottom, showControls ? 58 : 16)
                }
            }

            if controller.isBuffering && controller.errorMessage == nil {
                ProgressView()
                    .tint(.white)
                    .scaleEffect(1.1)
            }

            if let seekHint {
                Text(seekHint)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(.black.opacity(0.72), in: Capsule())
            }

            if let errorMessage = controller.errorMessage {
                VStack(spacing: 8) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.title2)
                        .foregroundStyle(Color.yellow)
                    Text(errorMessage)
                        .font(.caption)
                        .foregroundStyle(Color.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 16)
                }
            }

            if let picked = controller.selectedDanmakuForAction {
                PiliDanmakuActionPopover(
                    dm: picked,
                    controller: controller,
                    biliPink: biliPink,
                    onFeedback: flashSeekHint
                )
            }

            if showControls {
                controlsOverlay
            }
        }
        .aspectRatio(16.0 / 9.0, contentMode: .fit)
        .onAppear { scheduleHideControls() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background,
               !settings.snapshot.backgroundAudioEnabled,
               controller.pipController?.isPictureInPictureActive != true {
                controller.player.pause()
            }
        }
        .sheet(isPresented: $showDanmakuSettings) {
            PiliPlayerDanmakuAndSubtitleSheet(controller: controller)
                .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showCastSheet) {
            PiliPlayerCastSheet(
                streamURL: controller.activeMediaURL,
                title: controller.mediaTitle
            )
            .presentationDetents([.medium])
        }
        .sheet(isPresented: $showSponsorSubmit) {
            PiliSponsorSubmitSheet(
                bvid: controller.currentBVID,
                cid: controller.currentCID,
                currentSeconds: controller.currentSeconds,
                server: settings.snapshot.sponsorBlockServer
            ) {
                flashSeekHint("已提交空降片段")
            }
        }
        .sheet(item: Binding(
            get: { gifExportURL.map { PiliIdentifiedURL(url: $0) } },
            set: { if $0 == nil { gifExportURL = nil } }
        )) { item in
            PiliActivityShareSheet(items: [item.url])
        }
        .fullScreenCover(isPresented: $showFullscreen) {
            PiliPlusFullscreenPlayerView(
                controller: controller,
                onSelectQuality: onSelectQuality,
                onQuickShare: onQuickShare
            )
        }
    }

    private var controlsOverlay: some View {
        VStack(spacing: 0) {
            topControlsBar
            Spacer()
            bottomControlsBar
        }
    }

    private var topControlsBar: some View {
        HStack(spacing: 6) {
            if isDraggingSlider, let shot = controller.videoshot, let loc = shot.frameLocation(at: scrubValue) {
                Text("跳转到 \(PiliFormat.duration(Int(scrubValue)))")
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(.black.opacity(0.65), in: Capsule())
                    .id("\(loc.imageURL)_\(loc.row)_\(loc.col)")
            }
            Spacer()
            if controller.pipSupported {
                Button {
                    controller.startPiP()
                } label: {
                    Image(systemName: "pip.enter")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Color.white)
                        .padding(6)
                        .background(.black.opacity(0.5), in: Circle())
                }
            }
            Button {
                showCastSheet = true
            } label: {
                Image(systemName: "tv.and.mediabox")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(6)
                    .background(.black.opacity(0.5), in: Circle())
            }
            Menu {
                Button("截取 3 秒 GIF 动图") {
                    Task {
                        do {
                            flashSeekHint("正在生成 GIF...")
                            let url = try await PiliVideoGIFExporter.exportGIF(
                                from: controller.player.currentItem?.asset,
                                startSeconds: controller.currentSeconds
                            )
                            gifExportURL = url
                        } catch {
                            flashSeekHint("当前流暂不支持截取 GIF")
                        }
                    }
                }
                Button(controller.audioOnlyMode ? "切回音视频画面" : "切换纯音频省流/后台听") {
                    controller.audioOnlyMode.toggle()
                    flashSeekHint(controller.audioOnlyMode ? "已开启纯音频界面" : "已恢复视频画面")
                }
                Button("弹幕与字幕高级设置") {
                    showDanmakuSettings = true
                }
                if !controller.currentBVID.isEmpty {
                    Button("提交 SponsorBlock 空降片段") {
                        showSponsorSubmit = true
                    }
                }
            } label: {
                Image(systemName: "ellipsis.circle")
                    .font(.subheadline)
                    .foregroundStyle(Color.white)
                    .padding(6)
                    .background(.black.opacity(0.5), in: Circle())
            }
            if let onQuickShare {
                Button {
                    onQuickShare()
                } label: {
                    Label("分享卡片", systemImage: "paperplane.fill")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Color.white)
                        .padding(.horizontal, 9)
                        .padding(.vertical, 5)
                        .background(.black.opacity(0.55), in: Capsule())
                }
            }
            Button {
                controller.toggleDanmaku()
                scheduleHideControls()
            } label: {
                Image(systemName: controller.danmakuEnabled ? "captions.bubble.fill" : "captions.bubble")
                    .font(.subheadline)
                    .foregroundStyle(controller.danmakuEnabled ? biliPink : Color.white)
                    .padding(6)
                    .background(.black.opacity(0.5), in: Circle())
            }
        }
        .padding(.horizontal, 10)
        .padding(.top, 8)
    }

    private var bottomControlsBar: some View {
        VStack(spacing: 4) {
            if isDraggingSlider, let shot = controller.videoshot, let loc = shot.frameLocation(at: scrubValue) {
                VideoshotPreviewStrip(shot: shot, location: loc, seconds: scrubValue)
            }
            if settings.snapshot.showHighEnergyCurve && !controller.energyBuckets.isEmpty {
                PiliEnergyCurveBar(buckets: controller.energyBuckets)
                    .frame(height: 14)
                    .padding(.horizontal, 42)
            }
            HStack(spacing: 8) {
                Button {
                    controller.togglePlayPause()
                    scheduleHideControls()
                } label: {
                    Image(systemName: controller.isPlaying ? "pause.fill" : "play.fill")
                        .font(.subheadline.weight(.bold))
                        .foregroundStyle(Color.white)
                        .frame(width: 28, height: 28)
                }

                Text(PiliFormat.duration(Int(isDraggingSlider ? scrubValue : controller.currentSeconds)))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(Color.white)

                Slider(
                    value: Binding(
                        get: { isDraggingSlider ? scrubValue : controller.currentSeconds },
                        set: { val in
                            scrubValue = val
                            if !isDraggingSlider {
                                isDraggingSlider = true
                                controller.beginScrubbing()
                            }
                        }
                    ),
                    in: 0...max(1, controller.durationSeconds),
                    onEditingChanged: { editing in
                        isDraggingSlider = editing
                        if editing {
                            controller.beginScrubbing()
                            hideWorkItem?.cancel()
                        } else {
                            controller.endScrubbing(at: scrubValue)
                            scheduleHideControls()
                        }
                    }
                )
                .tint(biliPink)

                Text(PiliFormat.duration(Int(controller.durationSeconds)))
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(Color.white.opacity(0.85))

                rateMenu
                qualityMenu

                Button {
                    showFullscreen = true
                } label: {
                    Image(systemName: "arrow.up.left.and.arrow.down.right")
                        .font(.caption.weight(.bold))
                        .foregroundStyle(Color.white)
                        .frame(width: 28, height: 28)
                }
            }
        }
        .padding(.horizontal, 10)
        .padding(.bottom, 8)
        .background(
            LinearGradient(
                colors: [.clear, .black.opacity(0.75)],
                startPoint: .top,
                endPoint: .bottom
            )
        )
    }

    private var rateMenu: some View {
        Menu {
            ForEach([Float(3.0), 2.0, 1.5, 1.25, 1.0, 0.75, 0.5], id: \.self) { rate in
                Button {
                    controller.setRate(rate)
                } label: {
                    if abs(controller.playbackRate - rate) < 0.01 {
                        Label(String(format: "%.2gx", rate), systemImage: "checkmark")
                    } else {
                        Text(String(format: "%.2gx", rate))
                    }
                }
            }
        } label: {
            Text(String(format: "%.2gx", controller.playbackRate))
                .font(.caption2.weight(.semibold))
                .foregroundStyle(Color.white)
                .padding(.horizontal, 4)
        }
    }

    @ViewBuilder
    private var qualityMenu: some View {
        if !controller.availableQualities.isEmpty, let onSelectQuality {
            Menu {
                ForEach(controller.availableQualities) { opt in
                    Button {
                        onSelectQuality(opt.qn)
                    } label: {
                        if opt.qn == controller.currentQuality {
                            Label(opt.label, systemImage: "checkmark")
                        } else {
                            Text(opt.label)
                        }
                    }
                }
                if !controller.chapters.isEmpty {
                    Divider()
                    Section("视频分段") {
                        ForEach(controller.chapters) { ch in
                            Button("\(PiliFormat.duration(Int(ch.from))) · \(ch.title)") {
                                controller.seek(to: ch.from)
                            }
                        }
                    }
                }
            } label: {
                Text(controller.currentQualityLabel)
                    .font(.caption2.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 4)
            }
        }
    }

    private func toggleControlsVisibility() {
        withAnimation(.easeInOut(duration: 0.18)) {
            showControls.toggle()
        }
        if showControls { scheduleHideControls() }
    }

    private func scheduleHideControls() {
        hideWorkItem?.cancel()
        let item = DispatchWorkItem { [self] in
            if controller.isPlaying && !isDraggingSlider {
                withAnimation(.easeInOut(duration: 0.2)) {
                    showControls = false
                }
            }
        }
        hideWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.5, execute: item)
    }

    private func flashSeekHint(_ text: String) {
        seekHint = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.1) {
            if seekHint == text { seekHint = nil }
        }
    }
}

private struct VideoshotPreviewStrip: View {
    let shot: PiliVideoshotData
    let location: (imageURL: String, row: Int, col: Int)
    let seconds: Double

    @State private var spriteImage: UIImage?

    var body: some View {
        HStack(spacing: 8) {
            if let spriteImage, let cropped = cropCell(spriteImage) {
                Image(uiImage: cropped)
                    .resizable()
                    .scaledToFit()
                    .frame(width: 96, height: 54)
                    .clipShape(RoundedRectangle(cornerRadius: 6))
                    .overlay(RoundedRectangle(cornerRadius: 6).stroke(.white.opacity(0.6), lineWidth: 1))
            }
            Text(PiliFormat.duration(Int(seconds)))
                .font(.caption.monospacedDigit().weight(.bold))
                .foregroundStyle(Color.white)
                .padding(.horizontal, 8)
                .padding(.vertical, 4)
                .background(.black.opacity(0.75), in: Capsule())
        }
        .task(id: location.imageURL) {
            spriteImage = await PiliImageCache.shared.load(location.imageURL)
        }
    }

    private func cropCell(_ full: UIImage) -> UIImage? {
        guard let cg = full.cgImage else { return nil }
        let w = cg.width / max(1, shot.imgXLen)
        let h = cg.height / max(1, shot.imgYLen)
        let rect = CGRect(x: location.col * w, y: location.row * h, width: w, height: h)
        guard let sub = cg.cropping(to: rect) else { return nil }
        return UIImage(cgImage: sub)
    }
}

private struct PiliIdentifiedURL: Identifiable {
    let id = UUID()
    let url: URL
}

struct PiliActivityShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

// MARK: - In-Player Danmaku & Subtitle Sheet

struct PiliPlayerDanmakuAndSubtitleSheet: View {
    let controller: PiliPlusPlayerController
    @State private var settings = PiliPlusSettingsStore.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Section("弹幕显示") {
                    Toggle("开启弹幕", isOn: Binding(
                        get: { controller.danmakuEnabled },
                        set: { _ in controller.toggleDanmaku() }
                    ))
                    VStack(alignment: .leading) {
                        Text("字体缩放：\(String(format: "%.1fx", settings.snapshot.danmakuFontScale))")
                        Slider(value: $settings.snapshot.danmakuFontScale, in: 0.7...1.5, step: 0.05)
                    }
                    VStack(alignment: .leading) {
                        Text("不透明度：\(Int(settings.snapshot.danmakuOpacity * 100))%")
                        Slider(value: $settings.snapshot.danmakuOpacity, in: 0.2...1.0, step: 0.05)
                    }
                    VStack(alignment: .leading) {
                        Text("显示区域：\(Int(settings.snapshot.danmakuDisplayArea * 100))%")
                        Slider(value: $settings.snapshot.danmakuDisplayArea, in: 0.25...1.0, step: 0.05)
                    }
                    Toggle("合并重复弹幕", isOn: $settings.snapshot.danmakuMergeDuplicates)
                }

                Section("弹幕类型屏蔽") {
                    Toggle("屏蔽滚动弹幕", isOn: $settings.snapshot.danmakuBlockScroll)
                    Toggle("屏蔽顶部弹幕", isOn: $settings.snapshot.danmakuBlockTop)
                    Toggle("屏蔽底部弹幕", isOn: $settings.snapshot.danmakuBlockBottom)
                    Toggle("屏蔽彩色弹幕", isOn: $settings.snapshot.danmakuBlockColor)
                }

                Section("CC 字幕") {
                    Toggle("开启字幕", isOn: $settings.snapshot.subtitleEnabled)
                    if controller.availableSubtitles.isEmpty {
                        Text("当前视频暂无外挂 CC 字幕")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(controller.availableSubtitles) { track in
                            Button {
                                Task { await controller.selectSubtitle(track: track) }
                            } label: {
                                HStack {
                                    Text(track.lanDoc + (track.isAI ? " (AI)" : ""))
                                    Spacer()
                                    if controller.selectedSubtitleID == track.id {
                                        Image(systemName: "checkmark").foregroundStyle(.pink)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("播放器与弹幕设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }
}

// MARK: - DLNA & AirPlay Cast Sheet

struct PiliPlayerCastSheet: View {
    let streamURL: URL?
    let title: String

    @State private var caster = PiliDLNACaster.shared
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("AirPlay 隔空播放") {
                    HStack {
                        Text("选择系统 AirPlay 音频/视频接收设备")
                            .font(.subheadline)
                        Spacer()
                        PiliAirPlayRoutePicker()
                            .frame(width: 36, height: 36)
                            .background(Color(uiColor: .secondarySystemFill), in: Circle())
                    }
                }

                Section {
                    if caster.isScanning {
                        HStack {
                            ProgressView()
                            Text("正在扫描局域网 DLNA 设备...")
                        }
                    } else if caster.devices.isEmpty {
                        Text(caster.statusMessage.isEmpty ? "点击右上角刷新开始发现设备" : caster.statusMessage)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(caster.devices) { dev in
                            Button {
                                guard let streamURL else { return }
                                Task { await caster.cast(streamURL: streamURL, title: title, to: dev) }
                            } label: {
                                Label(dev.friendlyName, systemImage: "tv")
                            }
                        }
                    }
                } header: {
                    Text("DLNA 局域网投屏")
                } footer: {
                    if !caster.statusMessage.isEmpty {
                        Text(caster.statusMessage)
                    }
                }
            }
            .navigationTitle("投屏")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button("关闭") { dismiss() }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        caster.discover()
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
            .onAppear {
                caster.discover()
            }
        }
    }
}

// MARK: - Shared Gesture Overlay & Danmaku Popover

private struct PiliDanmakuActionPopover: View {
    let dm: PiliDanmakuItem
    let controller: PiliPlusPlayerController
    let biliPink: Color
    let onFeedback: (String) -> Void
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        VStack(spacing: 8) {
            Text(dm.text)
                .font(.caption.weight(.semibold))
                .foregroundStyle(Color.white)
                .lineLimit(2)
            HStack(spacing: 12) {
                if dm.rawDmid > 0 && controller.currentCID > 0 {
                    Button("点赞") {
                        Task {
                            try? await PiliPlusAPIClient.shared.likeDanmaku(cid: controller.currentCID, dmid: dm.rawDmid)
                            onFeedback("已赞该弹幕")
                        }
                        controller.selectedDanmakuForAction = nil
                    }
                }
                Button("复制") {
                    UIPasteboard.general.string = dm.text
                    onFeedback("已复制弹幕")
                    controller.selectedDanmakuForAction = nil
                }
                Button("屏蔽关键词") {
                    settings.snapshot.localDanmakuRules.append(PiliDanmakuBlockRule(kind: .keyword, filter: dm.text))
                    onFeedback("已屏蔽该弹幕")
                    controller.selectedDanmakuForAction = nil
                }
                if !dm.userHash.isEmpty {
                    Button("屏蔽发送者") {
                        settings.snapshot.localDanmakuRules.append(PiliDanmakuBlockRule(kind: .userHash, filter: dm.userHash))
                        onFeedback("已屏蔽该用户弹幕")
                        controller.selectedDanmakuForAction = nil
                    }
                }
                Button("关闭", role: .cancel) {
                    controller.selectedDanmakuForAction = nil
                }
            }
            .font(.caption2.weight(.semibold))
            .foregroundStyle(biliPink)
        }
        .padding(12)
        .background(.black.opacity(0.85), in: RoundedRectangle(cornerRadius: 12))
    }
}

private struct PiliPlayerGestureOverlay: View {
    let controller: PiliPlusPlayerController
    let onToggleControls: () -> Void
    let onHint: (String?, Bool) -> Void

    @State private var dragStartBrightness: Double?
    @State private var dragStartVolume: Float?
    @State private var draggedRateBoost = false
    @State private var savedRate: Float = 1.0
    @GestureState private var isLongPressBoostActive = false

    var body: some View {
        GeometryReader { geo in
            HStack(spacing: 0) {
                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            controller.seekBy(delta: -10)
                            onHint("快退 10 秒", true)
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 16)
                            .onChanged { val in
                                guard abs(val.translation.height) > abs(val.translation.width) else { return }
                                let base = dragStartBrightness ?? controller.brightnessLevel
                                if dragStartBrightness == nil {
                                    dragStartBrightness = base
                                }
                                let delta = -val.translation.height / max(120, geo.size.height)
                                controller.brightnessLevel = max(0.3, min(1.0, base + delta))
                                onHint("亮度 \(Int(controller.brightnessLevel * 100))%", true)
                            }
                            .onEnded { _ in
                                dragStartBrightness = nil
                            }
                    )

                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            controller.togglePlayPause()
                            onHint(controller.isPlaying ? "暂停" : "播放", true)
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )

                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            controller.seekBy(delta: 10)
                            onHint("快进 10 秒", true)
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 16)
                            .onChanged { val in
                                guard abs(val.translation.height) > abs(val.translation.width) else { return }
                                let base = dragStartVolume ?? controller.volumeLevel
                                if dragStartVolume == nil {
                                    dragStartVolume = base
                                }
                                let delta = Float(-val.translation.height / max(120, geo.size.height))
                                controller.setVolume(base + delta)
                                onHint("音量 \(Int(controller.volumeLevel * 100))%", true)
                            }
                            .onEnded { _ in
                                dragStartVolume = nil
                            }
                    )
            }
            .frame(width: geo.size.width, height: geo.size.height)
            .simultaneousGesture(
                LongPressGesture(minimumDuration: 0.45)
                    .sequenced(before: DragGesture(minimumDistance: 0))
                    .updating($isLongPressBoostActive) { value, state, _ in
                        if case .second(true, _) = value {
                            state = true
                        }
                    }
            )
            .onChange(of: isLongPressBoostActive) { _, active in
                if active {
                    if !draggedRateBoost && controller.isPlaying {
                        savedRate = controller.playbackRate
                        draggedRateBoost = true
                        controller.setRate(2.0)
                        onHint("2.0x 倍速播放中", false)
                    }
                } else if draggedRateBoost {
                    draggedRateBoost = false
                    controller.setRate(savedRate)
                    onHint(nil, false)
                }
            }
            .onDisappear {
                dragStartBrightness = nil
                dragStartVolume = nil
                if draggedRateBoost {
                    draggedRateBoost = false
                    controller.setRate(savedRate)
                    onHint(nil, false)
                }
            }
        }
    }
}

// MARK: - Fullscreen Player

private struct PiliPlusFullscreenPlayerView: View {
    let controller: PiliPlusPlayerController
    var onSelectQuality: ((Int) -> Void)?
    var onQuickShare: (() -> Void)?
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var showControls = true
    @State private var hideWorkItem: DispatchWorkItem?
    @State private var scrubValue: Double = 0
    @State private var isDraggingSlider = false
    @State private var seekHint: String?
    @Environment(\.dismiss) private var dismiss

    private let biliPink = Color(red: 0.984, green: 0.447, blue: 0.6)

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            PiliVideoSurfaceView(player: controller.player) { pip in
                controller.pipController = pip
            }
            .ignoresSafeArea()

            if controller.brightnessLevel < 0.99 {
                Color.black.opacity(max(0, min(0.75, 1.0 - controller.brightnessLevel)))
                    .ignoresSafeArea()
                    .allowsHitTesting(false)
            }

            PiliPlayerGestureOverlay(
                controller: controller,
                onToggleControls: toggleControlsVisibility,
                onHint: { text, autoClear in
                    if let text {
                        if autoClear {
                            flashSeekHint(text)
                        } else {
                            seekHint = text
                        }
                    } else {
                        seekHint = nil
                    }
                }
            )
            .ignoresSafeArea()

            if controller.danmakuEnabled {
                PiliDanmakuOverlay(
                    items: controller.activeDanmaku,
                    fontScale: settings.snapshot.fullscreenDanmakuFontScale,
                    opacity: settings.snapshot.danmakuOpacity,
                    displayArea: settings.snapshot.danmakuDisplayArea,
                    strokeEnabled: settings.snapshot.danmakuStrokeEnabled,
                    colorfulEnabled: settings.snapshot.danmakuColorfulEnabled,
                    allowInteractiveTap: showControls
                ) { item in
                    controller.selectedDanmakuForAction = item
                }
                .ignoresSafeArea()
            }

            if let subText = controller.currentSubtitleText, settings.snapshot.subtitleEnabled {
                VStack {
                    Spacer()
                    Text(subText)
                        .font(.system(size: settings.snapshot.subtitleFontSize + 2, weight: .medium))
                        .foregroundStyle(Color.white)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(Color.black.opacity(settings.snapshot.subtitleBgOpacity), in: RoundedRectangle(cornerRadius: 6))
                        .padding(.bottom, showControls ? 64 : 18)
                }
                .allowsHitTesting(false)
            }

            if let seekHint {
                Text(seekHint)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(Color.white)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(.black.opacity(0.72), in: Capsule())
                    .allowsHitTesting(false)
            }

            if let picked = controller.selectedDanmakuForAction {
                PiliDanmakuActionPopover(
                    dm: picked,
                    controller: controller,
                    biliPink: biliPink,
                    onFeedback: flashSeekHint
                )
            }

            if showControls {
                VStack {
                    HStack(spacing: 12) {
                        Button {
                            dismiss()
                        } label: {
                            Image(systemName: "chevron.down")
                                .font(.title3.weight(.semibold))
                                .foregroundStyle(Color.white)
                                .padding(10)
                                .background(.black.opacity(0.55), in: Circle())
                        }
                        Spacer()
                        if controller.pipSupported {
                            Button {
                                controller.startPiP()
                            } label: {
                                Image(systemName: "pip.enter")
                                    .font(.title3)
                                    .foregroundStyle(Color.white)
                                    .padding(10)
                                    .background(.black.opacity(0.55), in: Circle())
                            }
                        }
                        if let onQuickShare {
                            Button {
                                dismiss()
                                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) {
                                    onQuickShare()
                                }
                            } label: {
                                Label("分享到微信", systemImage: "paperplane.fill")
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(Color.white)
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(.black.opacity(0.55), in: Capsule())
                            }
                        }
                        Button {
                            controller.toggleDanmaku()
                            scheduleHideControls()
                        } label: {
                            Image(systemName: controller.danmakuEnabled ? "captions.bubble.fill" : "captions.bubble")
                                .font(.title3)
                                .foregroundStyle(controller.danmakuEnabled ? biliPink : Color.white)
                                .padding(10)
                                .background(.black.opacity(0.55), in: Circle())
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.top, 12)

                    Spacer()

                    HStack(spacing: 12) {
                        Button {
                            controller.togglePlayPause()
                            scheduleHideControls()
                        } label: {
                            Image(systemName: controller.isPlaying ? "pause.fill" : "play.fill")
                                .font(.title3)
                                .foregroundStyle(Color.white)
                        }
                        Text(PiliFormat.duration(Int(isDraggingSlider ? scrubValue : controller.currentSeconds)))
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(Color.white)
                        Slider(
                            value: Binding(
                                get: { isDraggingSlider ? scrubValue : controller.currentSeconds },
                                set: { val in
                                    scrubValue = val
                                    if !isDraggingSlider {
                                        isDraggingSlider = true
                                        controller.beginScrubbing()
                                    }
                                }
                            ),
                            in: 0...max(1, controller.durationSeconds),
                            onEditingChanged: { editing in
                                isDraggingSlider = editing
                                if editing {
                                    controller.beginScrubbing()
                                    hideWorkItem?.cancel()
                                } else {
                                    controller.endScrubbing(at: scrubValue)
                                    scheduleHideControls()
                                }
                            }
                        )
                        .tint(biliPink)
                        Text(PiliFormat.duration(Int(controller.durationSeconds)))
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(Color.white.opacity(0.85))
                    }
                    .padding(.horizontal, 18)
                    .padding(.vertical, 14)
                    .background(.black.opacity(0.65))
                }
            }
        }
        .onAppear { scheduleHideControls() }
    }

    private func toggleControlsVisibility() {
        withAnimation(.easeInOut(duration: 0.18)) {
            showControls.toggle()
        }
        if showControls { scheduleHideControls() }
    }

    private func scheduleHideControls() {
        hideWorkItem?.cancel()
        let item = DispatchWorkItem { [self] in
            if controller.isPlaying && !isDraggingSlider {
                withAnimation(.easeInOut(duration: 0.2)) {
                    showControls = false
                }
            }
        }
        hideWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.5, execute: item)
    }

    private func flashSeekHint(_ text: String) {
        seekHint = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.1) {
            if seekHint == text { seekHint = nil }
        }
    }
}

private struct PiliEnergyCurveBar: View {
    let buckets: [CGFloat]

    var body: some View {
        HStack(alignment: .bottom, spacing: 1.5) {
            ForEach(buckets.indices, id: \.self) { idx in
                RoundedRectangle(cornerRadius: 1)
                    .fill(Color.white.opacity(0.45))
                    .frame(maxWidth: .infinity, maxHeight: max(2, buckets[idx] * 14))
            }
        }
    }
}

private struct PiliSponsorSubmitSheet: View {
    let bvid: String
    let cid: Int
    let currentSeconds: Double
    let server: String
    let onSubmitted: () -> Void

    @State private var startSec: Double
    @State private var endSec: Double
    @State private var category: PiliSponsorCategory = .sponsor
    @State private var error: String?
    @Environment(\.dismiss) private var dismiss

    init(bvid: String, cid: Int, currentSeconds: Double, server: String, onSubmitted: @escaping () -> Void) {
        self.bvid = bvid
        self.cid = cid
        self.currentSeconds = currentSeconds
        self.server = server
        self.onSubmitted = onSubmitted
        _startSec = State(initialValue: max(0, currentSeconds - 10))
        _endSec = State(initialValue: max(currentSeconds, 5))
    }

    var body: some View {
        NavigationStack {
            Form {
                Picker("片段类别", selection: $category) {
                    ForEach(PiliSponsorCategory.allCases) { c in
                        Text(c.title).tag(c)
                    }
                }
                HStack {
                    Text("开始时间 (秒)")
                    Spacer()
                    TextField("开始", value: $startSec, format: .number)
                        .keyboardType(.decimalPad)
                        .multilineTextAlignment(.trailing)
                }
                HStack {
                    Text("结束时间 (秒)")
                    Spacer()
                    TextField("结束", value: $endSec, format: .number)
                        .keyboardType(.decimalPad)
                        .multilineTextAlignment(.trailing)
                }
                if let error { Text(error).foregroundStyle(.red).font(.caption) }
            }
            .navigationTitle("提交空降片段")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("取消") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("提交") {
                        Task {
                            do {
                                try await PiliPlusAPIClient.shared.submitSponsorSegment(
                                    bvid: bvid, cid: cid, startTime: startSec, endTime: endSec, category: category, server: server
                                )
                                onSubmitted()
                                dismiss()
                            } catch { self.error = error.localizedDescription }
                        }
                    }
                    .disabled(endSec <= startSec)
                }
            }
        }
        .presentationDetents([.medium])
    }
}
