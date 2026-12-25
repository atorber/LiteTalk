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

    func normalizedKey(for rawURL: String) -> String {
        let qPct = PiliRuntimeConfigCache.shared.imageQualityPercent
        var normalized = PiliFormat.httpsURL(rawURL)
        if qPct < 100,
           normalized.contains("hdslb.com"),
           !normalized.contains("@"),
           !normalized.hasSuffix(".gif") {
            normalized += "@\(max(30, qPct))q.webp"
        }
        return normalized
    }

    static func bitmapCost(for image: UIImage) -> Int {
        if let cg = image.cgImage {
            let bytes = cg.bytesPerRow * cg.height
            if bytes > 0 { return bytes }
        }
        let scale = max(1.0, image.scale)
        let pxW = image.size.width * scale
        let pxH = image.size.height * scale
        return max(1, Int(pxW * pxH * 4))
    }

    func cached(_ rawURL: String) -> UIImage? {
        let key = normalizedKey(for: rawURL)
        guard !key.isEmpty else { return nil }
        return cache.object(forKey: key as NSString)
    }

    func clearCache() {
        cache.removeAllObjects()
    }

    func load(_ rawURL: String) async -> UIImage? {
        cache.totalCostLimit = max(32, min(512, PiliRuntimeConfigCache.shared.maxCacheSizeMB)) * 1024 * 1024
        let normalized = normalizedKey(for: rawURL)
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
            cache.setObject(img, forKey: normalized as NSString, cost: Self.bitmapCost(for: img))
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
            if let cached = PiliImageCache.shared.cached(target) {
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

// MARK: - Sleep Shutdown Timer & Screenshot Exporter

@MainActor
@Observable
final class PiliShutdownTimer {
    static let shared = PiliShutdownTimer()

    enum Mode: Equatable {
        case off
        case afterCurrentEpisode
        case minutes(Int)
    }

    private(set) var mode: Mode = .off
    private(set) var remainingSeconds: Int = 0
    private var timerTask: Task<Void, Never>?
    private var generation: UInt64 = 0
    var onShouldStopPlayback: (() -> Void)?

    private init() {}

    var statusText: String? {
        switch mode {
        case .off:
            return nil
        case .afterCurrentEpisode:
            return "播完本集停止"
        case .minutes:
            let mins = remainingSeconds / 60
            let secs = remainingSeconds % 60
            return String(format: "%02d:%02d后停止", mins, secs)
        }
    }

    func setMode(_ newMode: Mode, stopAction: (() -> Void)? = nil) {
        generation &+= 1
        let token = generation
        timerTask?.cancel()
        timerTask = nil
        mode = newMode
        switch newMode {
        case .off:
            remainingSeconds = 0
            onShouldStopPlayback = nil
        case .afterCurrentEpisode:
            remainingSeconds = 0
            onShouldStopPlayback = stopAction
        case .minutes(let m):
            remainingSeconds = max(60, m * 60)
            onShouldStopPlayback = stopAction
            timerTask = Task { [weak self] in
                while !Task.isCancelled {
                    do {
                        try await Task.sleep(for: .seconds(1))
                    } catch {
                        return
                    }
                    guard let self, !Task.isCancelled, self.generation == token else { return }
                    if self.remainingSeconds > 1 {
                        self.remainingSeconds -= 1
                    } else {
                        self.remainingSeconds = 0
                        self.mode = .off
                        let action = self.onShouldStopPlayback
                        self.onShouldStopPlayback = nil
                        action?()
                        break
                    }
                }
            }
        }
    }

    func handlePlaybackEndedIfNeeded(controller: PiliPlusPlayerController) -> Bool {
        guard mode == .afterCurrentEpisode else { return false }
        generation &+= 1
        mode = .off
        let action = onShouldStopPlayback
        onShouldStopPlayback = nil
        controller.player.pause()
        action?()
        return true
    }

    func cancel() {
        generation &+= 1
        timerTask?.cancel()
        timerTask = nil
        mode = .off
        remainingSeconds = 0
        onShouldStopPlayback = nil
    }
}

enum PiliVideoScreenshotExporter {
    static func captureFramePNG(from asset: AVAsset?, at seconds: Double) async throws -> URL {
        guard let asset else {
            throw NSError(domain: "PiliScreenshot", code: -1, userInfo: [NSLocalizedDescriptionKey: "当前视频流不支持截图"])
        }
        final class FrameContinuationGate: @unchecked Sendable {
            private let lock = NSLock()
            private var cont: CheckedContinuation<CGImage, Error>?
            init(_ cont: CheckedContinuation<CGImage, Error>) { self.cont = cont }
            func resume(_ result: Result<CGImage, Error>) {
                lock.lock()
                let pending = cont
                cont = nil
                lock.unlock()
                pending?.resume(with: result)
            }
        }
        let gen = AVAssetImageGenerator(asset: asset)
        gen.appliesPreferredTrackTransform = true
        gen.requestedTimeToleranceBefore = CMTime(seconds: 0.5, preferredTimescale: 600)
        gen.requestedTimeToleranceAfter = CMTime(seconds: 0.5, preferredTimescale: 600)
        let target = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        let cgImage: CGImage = try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { cont in
                let gate = FrameContinuationGate(cont)
                gen.generateCGImageAsynchronously(for: target) { image, _, err in
                    if let image {
                        gate.resume(.success(image))
                    } else {
                        gate.resume(.failure(err ?? NSError(domain: "PiliScreenshot", code: -2, userInfo: [NSLocalizedDescriptionKey: "截取画面失败"])))
                    }
                }
            }
        } onCancel: {
            gen.cancelAllCGImageGeneration()
        }
        let uiImage = UIImage(cgImage: cgImage)
        guard let data = uiImage.pngData() else {
            throw NSError(domain: "PiliScreenshot", code: -3, userInfo: [NSLocalizedDescriptionKey: "图片编码失败"])
        }
        let outURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("pili_shot_\(Int(Date().timeIntervalSince1970))_\(UUID().uuidString.prefix(6)).png")
        try data.write(to: outURL, options: .atomic)
        return outURL
    }

    static func cleanupTempFile(_ url: URL?) {
        guard let url else { return }
        let fm = FileManager.default
        let tmpRoot = fm.temporaryDirectory.standardizedFileURL.path
        let target = url.standardizedFileURL
        let prefix = tmpRoot.hasSuffix("/") ? tmpRoot : tmpRoot + "/"
        guard target.path.hasPrefix(prefix), target.lastPathComponent.hasPrefix("pili_shot_") else { return }
        try? fm.removeItem(at: target)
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

    @ObservationIgnored nonisolated(unsafe) private var _player: AVPlayer?
    var player: AVPlayer {
        if let existing = _player { return existing }
        let created = AVPlayer()
        _player = created
        return created
    }
    var isPlaying = false
    var isBuffering = true
    var currentSeconds: Double = 0
    var durationSeconds: Double = 0
    var playbackRate: Float = PiliPlusSettingsStore.shared.snapshot.defaultRate
    var volumeLevel: Float = Float(min(1.0, max(0.1, PiliPlusSettingsStore.shared.snapshot.playerVolume)))
    var brightnessLevel: Double = 1.0
    var abLoopStart: Double?
    var abLoopEnd: Double?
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
    var activePOISegment: PiliSponsorSegment?
    private var skippedSponsorIDs: Set<String> = []
    private var sponsorMuted = false
    private var mutedBeforeSponsor = false

    var videoNaturalSize: CGSize = .zero
    var videoFitMode: PiliVideoFitMode = PiliPlusSettingsStore.shared.videoFitMode
    var playRepeatMode: PiliPlayRepeatMode = PiliPlusSettingsStore.shared.playRepeatMode
    var pinchScale: CGFloat = 1.0
    var isLocked = false
    var onlineCountText: String = ""
    var liveSuperChats: [PiliLiveSuperChat] = []

    var selectedDanmakuForAction: PiliDanmakuItem?
    var pipSupported: Bool = AVPictureInPictureController.isPictureInPictureSupported()
    weak var pipController: AVPictureInPictureController?

    var onPlaybackEnded: (() -> Void)?
    var onRequestAutoFullscreen: (() -> Void)?
    var onToggleAudioOnly: ((Bool) -> Void)?
    var onLikeAction: (() -> Void)?
    var onCoinAction: (() -> Void)?
    var onFavAction: (() -> Void)?
    var onNextEpisodeAction: (() -> Void)?

    private(set) var activeDanmaku: [ActiveDanmaku] = []
    private(set) var allDanmaku: [PiliDanmakuItem] = []
    private var nextDanmakuIndex = 0
    private var trackBusyUntil: [Date] = Array(repeating: .distantPast, count: 8)
    @ObservationIgnored nonisolated(unsafe) private var timeObserver: Any?
    @ObservationIgnored nonisolated(unsafe) private var statusObservation: NSKeyValueObservation?
    @ObservationIgnored nonisolated(unsafe) private var controlObservation: NSKeyValueObservation?
    @ObservationIgnored nonisolated(unsafe) private var endObserver: NSObjectProtocol?
    private var isScrubbing = false

    deinit {
        if let timeObserver, let existingPlayer = _player {
            existingPlayer.removeTimeObserver(timeObserver)
        }
        statusObservation?.invalidate()
        controlObservation?.invalidate()
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
    }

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
                    let presSize = observedItem.presentationSize
                    if presSize.width > 0 && presSize.height > 0 {
                        self.videoNaturalSize = presSize
                    } else {
                        Task { @MainActor [weak self] in
                            if let track = try? await observedItem.asset.loadTracks(withMediaType: .video).first,
                               let nat = try? await track.load(.naturalSize),
                               let tf = try? await track.load(.preferredTransform) {
                                let transformed = nat.applying(tf)
                                let size = CGSize(width: abs(transformed.width), height: abs(transformed.height))
                                if size.width > 0 && size.height > 0 {
                                    self?.videoNaturalSize = size
                                }
                            }
                        }
                    }
                    if seconds > 1 {
                        self.seek(to: seconds)
                    }
                    if PiliPlusSettingsStore.shared.snapshot.autoPlay {
                        self.player.playImmediately(atRate: self.playbackRate)
                    }
                    if PiliPlusSettingsStore.shared.snapshot.autoFullscreen {
                        self.onRequestAutoFullscreen?()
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
                guard let self else { return }
                if PiliShutdownTimer.shared.handlePlaybackEndedIfNeeded(controller: self) {
                    return
                }
                if self.playRepeatMode == .singleLoop {
                    self.seek(to: 0)
                    self.player.playImmediately(atRate: self.playbackRate)
                } else {
                    self.onPlaybackEnded?()
                }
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
                if let start = self.abLoopStart, let end = self.abLoopEnd,
                   self.isPlaying, self.currentSeconds >= end {
                    self.seek(to: start)
                }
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
        let settings = PiliPlusSettingsStore.shared
        guard settings.snapshot.subtitleEnabled else { return }
        let preferred: PiliSubtitleTrack?
        switch settings.subtitleLangPref {
        case .off:
            preferred = nil
        case .preferredZh:
            preferred = tracks.first(where: { !$0.isAI && $0.lan.contains("zh") })
                ?? tracks.first(where: { !$0.isAI })
                ?? tracks.first(where: { $0.lan.contains("zh") })
        case .allowAI:
            preferred = tracks.first(where: { $0.lan.contains("zh") }) ?? tracks.first
        }
        guard let preferred else { return }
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

    func appendSentDanmaku(
        text: String,
        mode: PiliDanmakuItem.Mode = .scroll,
        fontSize: CGFloat = 18,
        colorRGB: UInt32 = 0xFB7299,
        rawDmid: Int64 = 0
    ) {
        let mine = PiliDanmakuItem(
            id: "self_\(UUID().uuidString)",
            timeSeconds: currentSeconds,
            mode: mode,
            fontSize: fontSize,
            colorRGB: colorRGB,
            text: text,
            rawDmid: rawDmid,
            isMine: true
        )
        allDanmaku.append(mine)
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
        if !PiliPlusSettingsStore.shared.snapshot.tempPlayerConf {
            PiliPlusSettingsStore.shared.snapshot.defaultRate = rate
        }
        if isPlaying {
            player.rate = rate
        }
    }

    func toggleABLoop() -> String {
        if abLoopStart == nil {
            abLoopStart = currentSeconds
            return "已设 A 点 \(PiliFormat.duration(Int(currentSeconds)))（再点设 B 点）"
        } else if abLoopEnd == nil, let start = abLoopStart {
            let end = max(start + 1.0, currentSeconds)
            abLoopEnd = end
            seek(to: start)
            return "A-B 循环已开启：\(PiliFormat.duration(Int(start))) - \(PiliFormat.duration(Int(end)))"
        } else {
            abLoopStart = nil
            abLoopEnd = nil
            return "已关闭 A-B 区间循环"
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
        let snap = PiliPlusSettingsStore.shared.snapshot
        if snap.sponsorBlockToastEnabled {
            Task { @MainActor in
                PiliGaiaVgateCoordinator.shared.showToast("已跳过：\(seg.category.title)")
            }
        }
        if snap.sponsorBlockTrackEnabled {
            let server = snap.sponsorBlockServer
            let uuid = seg.uuid
            Task { await PiliPlusAPIClient.shared.reportSponsorSegmentViewed(uuid: uuid, server: server) }
        }
    }

    func teardown() {
        cleanupObservers()
        if sponsorMuted {
            isMuted = mutedBeforeSponsor
            _player?.isMuted = mutedBeforeSponsor
            sponsorMuted = false
        }
        if let existingPlayer = _player {
            existingPlayer.pause()
            existingPlayer.replaceCurrentItem(with: nil)
            PiliAudioSessionCoordinator.shared.deactivatePlayback(for: existingPlayer)
        }
        activeDanmaku.removeAll()
        allDanmaku.removeAll()
        nextDanmakuIndex = 0
        availableSubtitles.removeAll()
        subtitleCues.removeAll()
        chapters.removeAll()
        videoshot = nil
        energyBuckets.removeAll()
        liveSuperChats.removeAll()
        sponsorSegments.removeAll()
        activeSponsorPrompt = nil
        activePOISegment = nil
        onPlaybackEnded = nil
    }

    private func cleanupObservers() {
        if let timeObserver {
            _player?.removeTimeObserver(timeObserver)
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
            activePOISegment = nil
            if sponsorMuted {
                sponsorMuted = false
                isMuted = mutedBeforeSponsor
                player.isMuted = mutedBeforeSponsor
            }
            return
        }
        let minDur = max(0, settings.snapshot.sponsorBlockMinDuration)
        let matching = sponsorSegments.filter {
            time >= $0.startTime && time < $0.endTime - 0.3 &&
            ($0.endTime - $0.startTime) >= minDur &&
            !skippedSponsorIDs.contains($0.uuid)
        }
        if let poi = matching.first(where: { $0.category == .poiHighlight }) {
            activePOISegment = poi
        } else {
            activePOISegment = nil
        }

        if let active = matching.first {
            let action = settings.action(for: active.category)
            switch action {
            case .autoSkip:
                skipSponsorSegment(active)
            case .manualSkip:
                activeSponsorPrompt = active
            case .mute:
                activeSponsorPrompt = nil
                if !sponsorMuted {
                    mutedBeforeSponsor = isMuted
                    sponsorMuted = true
                    player.isMuted = true
                }
                return
            case .showOnly:
                activeSponsorPrompt = active
            case .ignore:
                activeSponsorPrompt = nil
            }
        } else {
            activeSponsorPrompt = nil
        }

        if sponsorMuted {
            sponsorMuted = false
            isMuted = mutedBeforeSponsor
            player.isMuted = mutedBeforeSponsor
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
            if snap.danmakuBlockAdvanced && item.mode == .advanced { continue }
            if snap.danmakuBlockColor && item.colorRGB != 0xFFFFFF { continue }
            if snap.danmakuBlockGuest && item.pool == 2 { continue }
            if snap.danmakuMinWeight > 0 && item.weight > 0 && item.weight < snap.danmakuMinWeight { continue }
            if snap.danmakuMergeDuplicates && recentTexts.contains(item.text) { continue }
            if matchesLocalBlockRule(item, rules: snap.localDanmakuRules) { continue }

            let maxActive = snap.danmakuMassiveMode ? 64 : 28
            guard activeDanmaku.count < maxActive else { continue }
            recentTexts.insert(item.text)
            let effectiveItem: PiliDanmakuItem
            if snap.danmakuStatic2Scroll && (item.mode == .top || item.mode == .bottom) {
                effectiveItem = PiliDanmakuItem(
                    id: item.id, timeSeconds: item.timeSeconds, mode: .scroll,
                    fontSize: item.fontSize, colorRGB: item.colorRGB, text: item.text,
                    rawDmid: item.rawDmid, userHash: item.userHash, pool: item.pool,
                    weight: item.weight, colorful: item.colorful, isMine: item.isMine
                )
            } else {
                effectiveItem = item
            }
            let track = pickTrack(now: now, maxTracks: max(2, Int(round(8.0 * snap.danmakuDisplayArea))))
            let scrollDuration = snap.danmakuFixedV
                ? max(3.5, snap.danmakuSpeed)
                : max(3.0, snap.danmakuSpeed - min(1.5, Double(effectiveItem.text.count) * 0.04))
            let life = effectiveItem.mode == .scroll ? scrollDuration : max(2.0, snap.danmakuStaticDuration)
            trackBusyUntil[track] = now.addingTimeInterval(effectiveItem.mode == .scroll ? (snap.danmakuMassiveMode ? 0.5 : 1.2) : life)
            activeDanmaku.append(ActiveDanmaku(
                id: effectiveItem.id,
                item: effectiveItem,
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
    var videoGravity: AVLayerVideoGravity = .resizeAspect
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
        view.playerLayer.videoGravity = videoGravity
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
        if uiView.playerLayer.videoGravity != videoGravity {
            uiView.playerLayer.videoGravity = videoGravity
        }
        context.coordinator.pipController?.canStartPictureInPictureAutomaticallyFromInline = PiliPlusSettingsStore.shared.snapshot.autoPiPEnabled
    }
}

// MARK: - Danmaku Overlay

struct PiliDanmakuOverlay: View {
    let items: [PiliPlusPlayerController.ActiveDanmaku]
    var fontScale: Double = PiliPlusSettingsStore.shared.snapshot.danmakuFontScale
    var lineHeightScale: Double = PiliPlusSettingsStore.shared.snapshot.danmakuLineHeight
    var opacity: Double = PiliPlusSettingsStore.shared.snapshot.danmakuOpacity
    var displayArea: Double = PiliPlusSettingsStore.shared.snapshot.danmakuDisplayArea
    var strokeEnabled: Bool = PiliPlusSettingsStore.shared.snapshot.danmakuStrokeEnabled
    var colorfulEnabled: Bool = PiliPlusSettingsStore.shared.snapshot.danmakuColorfulEnabled
    var allowInteractiveTap: Bool = false
    var onTapDanmaku: ((PiliDanmakuItem) -> Void)? = nil

    var body: some View {
        TimelineView(.animation(minimumInterval: 1.0 / 30.0)) { context in
            GeometryReader { geo in
                let trackHeight = max(18, (geo.size.height * max(0.25, displayArea)) / 8.0 * CGFloat(max(0.8, lineHeightScale)))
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
        let snap = PiliPlusSettingsStore.shared.snapshot
        let fontWeight: Font.Weight = switch snap.danmakuFontWeightRaw {
        case ...450: .regular
        case 451...550: .medium
        case 650...: .bold
        default: .semibold
        }
        let strokeR = strokeEnabled ? CGFloat(max(0.5, snap.danmakuStrokeWidth)) : 0
        if allowInteractiveTap {
            Button {
                onTapDanmaku?(item)
            } label: {
                Text(item.text)
                    .font(.system(size: size, weight: fontWeight))
                    .foregroundStyle(color)
                    .shadow(color: strokeEnabled ? .black.opacity(0.95) : .clear, radius: strokeR, x: strokeEnabled ? 1 : 0, y: strokeEnabled ? 1 : 0)
                    .shadow(color: strokeEnabled ? .black.opacity(0.85) : .clear, radius: strokeR * 0.4, x: strokeEnabled ? -0.5 : 0, y: strokeEnabled ? -0.5 : 0)
                    .lineLimit(1)
                    .fixedSize()
            }
            .buttonStyle(.plain)
        } else {
            Text(item.text)
                .font(.system(size: size, weight: fontWeight))
                .foregroundStyle(color)
                .shadow(color: strokeEnabled ? .black.opacity(0.95) : .clear, radius: strokeR, x: strokeEnabled ? 1 : 0, y: strokeEnabled ? 1 : 0)
                .shadow(color: strokeEnabled ? .black.opacity(0.85) : .clear, radius: strokeR * 0.4, x: strokeEnabled ? -0.5 : 0, y: strokeEnabled ? -0.5 : 0)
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
    var onToggleAudioOnly: ((Bool) -> Void)? = nil
    var isLiked: Bool = false
    var isCoined: Bool = false
    var isFavored: Bool = false
    var onLike: (() -> Void)? = nil
    var onCoin: (() -> Void)? = nil
    var onFavorite: (() -> Void)? = nil
    var onNextEpisode: (() -> Void)? = nil
    var onSendDanmaku: ((String) -> Void)? = nil

    @Environment(\.scenePhase) private var scenePhase
    @State private var settings = PiliPlusSettingsStore.shared
    @State private var showControls = true
    @State private var hideWorkItem: DispatchWorkItem?
    @State private var showFullscreen = false
    @State private var showDanmakuSettings = false
    @State private var showDanmakuList = false
    @State private var showCastSheet = false
    @State private var showSponsorSubmit = false
    @State private var scrubValue: Double = 0
    @State private var isDraggingSlider = false
    @State private var seekHint: String?
    @State private var gifExportURL: URL?

    private var biliPink: Color { settings.accentColor }

    var body: some View {
        ZStack {
            Color.black
            PiliVideoSurfaceView(
                player: controller.player,
                videoGravity: controller.videoFitMode.videoGravity
            ) { pip in
                controller.pipController = pip
            }
            .scaleEffect(controller.pinchScale)
            .aspectRatio(
                controller.videoFitMode == .ratio4x3 ? (4.0 / 3.0) : (settings.snapshot.enableVerticalExpand && controller.videoNaturalSize.height > controller.videoNaturalSize.width ? (9.0 / 16.0) : (16.0 / 9.0)),
                contentMode: .fit
            )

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
                },
                onToggleFullscreen: {
                    showFullscreen = true
                }
            )

            let pipActive = controller.pipController?.isPictureInPictureActive == true
            if controller.danmakuEnabled && !(settings.snapshot.pipNoDanmaku && pipActive) {
                PiliDanmakuOverlay(
                    items: controller.activeDanmaku,
                    fontScale: settings.snapshot.danmakuFontScale,
                    lineHeightScale: settings.snapshot.danmakuLineHeight,
                    opacity: settings.snapshot.danmakuOpacity,
                    displayArea: settings.snapshot.danmakuDisplayArea,
                    strokeEnabled: settings.snapshot.danmakuStrokeEnabled,
                    colorfulEnabled: settings.snapshot.danmakuColorfulEnabled,
                    allowInteractiveTap: showControls && settings.snapshot.enableTapDm
                ) { item in
                    controller.selectedDanmakuForAction = item
                }
            }

            if !controller.liveSuperChats.isEmpty, settings.snapshot.superChatDisplayModeRaw != "list" {
                PiliLiveSuperChatBanner(superChats: controller.liveSuperChats)
                    .padding(.top, 36)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }

            if let subText = controller.currentSubtitleText, settings.snapshot.subtitleEnabled {
                let subWeight: Font.Weight = settings.snapshot.subtitleFontWeightRaw == "bold" ? .bold : (settings.snapshot.subtitleFontWeightRaw == "regular" ? .regular : .medium)
                VStack {
                    Spacer()
                    Text(subText)
                        .font(.system(size: settings.snapshot.subtitleFontSize, weight: subWeight))
                        .foregroundStyle(Color.white)
                        .shadow(color: .black.opacity(settings.snapshot.subtitleStrokeWidth > 0 ? 0.9 : 0), radius: settings.snapshot.subtitleStrokeWidth)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(Color.black.opacity(settings.snapshot.subtitleBgOpacity), in: RoundedRectangle(cornerRadius: 6))
                        .padding(.horizontal, CGFloat(settings.snapshot.subtitlePaddingH))
                        .padding(.bottom, (showControls ? 54 : 12) + CGFloat(settings.snapshot.subtitleBottomMargin * 0.4))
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
            } else if settings.snapshot.btmProgressAlwaysShow, controller.durationSeconds > 0 {
                VStack {
                    Spacer()
                    ProgressView(value: min(1.0, max(0.0, controller.currentSeconds / max(1.0, controller.durationSeconds))))
                        .tint(biliPink)
                        .scaleEffect(x: 1, y: 0.55, anchor: .bottom)
                }
                .allowsHitTesting(false)
            }
        }
        .aspectRatio(16.0 / 9.0, contentMode: .fit)
        .onAppear {
            controller.onRequestAutoFullscreen = {
                if !showFullscreen { showFullscreen = true }
            }
            controller.onToggleAudioOnly = onToggleAudioOnly
            controller.onLikeAction = onLike
            controller.onCoinAction = onCoin
            controller.onFavAction = onFavorite
            controller.onNextEpisodeAction = onNextEpisode
            scheduleHideControls()
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background,
               !(settings.snapshot.backgroundAudioEnabled && settings.snapshot.continuePlayInBackground),
               controller.pipController?.isPictureInPictureActive != true {
                controller.player.pause()
            }
        }
        .sheet(isPresented: $showDanmakuSettings) {
            PiliPlayerDanmakuAndSubtitleSheet(controller: controller)
                .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showDanmakuList) {
            PiliVideoDanmakuListSheet(controller: controller) { msg in
                flashSeekHint(msg)
            }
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
            set: {
                if $0 == nil {
                    PiliVideoGIFExporter.cleanupTempFile(gifExportURL)
                    gifExportURL = nil
                }
            }
        )) { item in
            PiliActivityShareSheet(items: [item.url])
        }
        .fullScreenCover(isPresented: $showFullscreen) {
            PiliPlusFullscreenPlayerView(
                controller: controller,
                onSelectQuality: onSelectQuality,
                onQuickShare: onQuickShare,
                isLiked: isLiked,
                isCoined: isCoined,
                isFavored: isFavored,
                onLike: onLike,
                onCoin: onCoin,
                onFavorite: onFavorite,
                onNextEpisode: onNextEpisode,
                onSendDanmaku: onSendDanmaku
            )
        }
        .onDisappear {
            if !showFullscreen {
                PiliVideoGIFExporter.cleanupTempFile(gifExportURL)
                gifExportURL = nil
            }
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
            if settings.snapshot.showOnlineWatchingCount, !controller.onlineCountText.isEmpty {
                Text(controller.onlineCountText)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(Color.white.opacity(0.9))
                    .padding(.horizontal, 7)
                    .padding(.vertical, 3)
                    .background(.black.opacity(0.45), in: Capsule())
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
                            if let prev = gifExportURL, prev != url {
                                PiliVideoGIFExporter.cleanupTempFile(prev)
                            }
                            gifExportURL = url
                        } catch {
                            flashSeekHint("当前流暂不支持截取 GIF")
                        }
                    }
                }
                Button(controller.audioOnlyMode ? "切回音视频画面" : "切换纯音频省流/后台听") {
                    controller.audioOnlyMode.toggle()
                    controller.onToggleAudioOnly?(controller.audioOnlyMode)
                    flashSeekHint(controller.audioOnlyMode ? "已开启纯音频界面" : "已恢复视频画面")
                }
                Button("弹幕与字幕高级设置") {
                    showDanmakuSettings = true
                }
                Button("弹幕列表与搜索 (\(controller.allDanmaku.count))") {
                    showDanmakuList = true
                }
                Button(controller.abLoopEnd != nil ? "关闭 A-B 循环" : (controller.abLoopStart != nil ? "设为 B 点并开启循环" : "A-B 循环：设为 A 点")) {
                    flashSeekHint(controller.toggleABLoop())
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

                ZStack {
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
                    if settings.snapshot.sponsorBlockEnabled, settings.snapshot.sponsorBlockBarColorsEnabled, !controller.sponsorSegments.isEmpty, controller.durationSeconds > 0 {
                        PiliSponsorProgressBar(
                            segments: controller.sponsorSegments,
                            duration: controller.durationSeconds
                        )
                        .allowsHitTesting(false)
                    }
                }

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
        let rates = settings.snapshot.customPlaybackRates.isEmpty
            ? [Float(3.0), 2.0, 1.5, 1.25, 1.0, 0.75, 0.5]
            : settings.snapshot.customPlaybackRates.sorted(by: >)
        return Menu {
            ForEach(rates, id: \.self) { rate in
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
        let delay: Double = settings.snapshot.enableLongShowControl ? 6.5 : 3.5
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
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

struct PiliIdentifiedURL: Identifiable {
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
                    Button("举报") {
                        Task {
                            try? await PiliPlusAPIClient.shared.reportDanmaku(
                                cid: controller.currentCID,
                                dmid: dm.rawDmid,
                                reason: 11,
                                content: dm.text
                            )
                            onFeedback("已提交弹幕举报")
                        }
                        controller.selectedDanmakuForAction = nil
                    }
                    if dm.isMine {
                        Button("撤回", role: .destructive) {
                            Task {
                                try? await PiliPlusAPIClient.shared.recallDanmaku(cid: controller.currentCID, dmid: dm.rawDmid)
                                onFeedback("已申请撤回弹幕")
                            }
                            controller.selectedDanmakuForAction = nil
                        }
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
    var onToggleFullscreen: (() -> Void)? = nil

    @State private var dragStartBrightness: Double?
    @State private var dragStartVolume: Float?
    @State private var dragStartSeekSec: Double?
    @State private var draggedRateBoost = false
    @State private var savedRate: Float = 1.0
    @GestureState private var isLongPressBoostActive = false

    private var snap: PiliSettingsSnapshot { PiliPlusSettingsStore.shared.snapshot }

    var body: some View {
        GeometryReader { geo in
            HStack(spacing: 0) {
                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            guard !controller.isLocked else { onToggleControls(); return }
                            if snap.doubleTapSeekEnabled {
                                let sec = max(3, snap.doubleTapSeekSeconds)
                                controller.seekBy(delta: -sec)
                                onHint("快退 \(Int(sec)) 秒", true)
                            } else {
                                controller.togglePlayPause()
                            }
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 16)
                            .onChanged { val in
                                guard !controller.isLocked, snap.enableSlideVolumeBrightness, abs(val.translation.height) > abs(val.translation.width) else { return }
                                let base = dragStartBrightness ?? (snap.setSystemBrightness ? Double(UIScreen.main.brightness) : controller.brightnessLevel)
                                if dragStartBrightness == nil {
                                    dragStartBrightness = base
                                }
                                let delta = -val.translation.height / max(120, geo.size.height)
                                let updated = max(0.15, min(1.0, base + delta))
                                controller.brightnessLevel = snap.setSystemBrightness ? 1.0 : updated
                                if snap.setSystemBrightness {
                                    UIScreen.main.brightness = CGFloat(updated)
                                }
                                onHint("亮度 \(Int(updated * 100))%", true)
                            }
                            .onEnded { _ in
                                dragStartBrightness = nil
                            }
                    )

                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            guard !controller.isLocked else { onToggleControls(); return }
                            controller.togglePlayPause()
                            onHint(controller.isPlaying ? "暂停" : "播放", true)
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 28)
                            .onEnded { val in
                                guard !controller.isLocked,
                                      snap.enableSlideFS,
                                      let onToggleFullscreen,
                                      abs(val.translation.height) > abs(val.translation.width),
                                      abs(val.translation.height) > 36 else { return }
                                let swipedUp = val.translation.height < 0
                                if snap.reverseFullscreenGesture ? !swipedUp : swipedUp {
                                    onToggleFullscreen()
                                }
                            }
                    )

                Color.clear
                    .contentShape(Rectangle())
                    .gesture(
                        TapGesture(count: 2).onEnded {
                            guard !controller.isLocked else { onToggleControls(); return }
                            if snap.doubleTapSeekEnabled {
                                let sec = max(3, snap.doubleTapSeekSeconds)
                                controller.seekBy(delta: sec)
                                onHint("快进 \(Int(sec)) 秒", true)
                            } else {
                                controller.togglePlayPause()
                            }
                        }
                        .exclusively(before: TapGesture(count: 1).onEnded {
                            onToggleControls()
                        })
                    )
                    .simultaneousGesture(
                        DragGesture(minimumDistance: 16)
                            .onChanged { val in
                                guard !controller.isLocked, snap.enableSlideVolumeBrightness, abs(val.translation.height) > abs(val.translation.width) else { return }
                                let base = dragStartVolume ?? controller.volumeLevel
                                if dragStartVolume == nil {
                                    dragStartVolume = base
                                }
                                let delta = Float(-val.translation.height / max(120, geo.size.height))
                                let maxVol = Float(max(0.4, min(1.0, snap.maxVolumeScale)))
                                controller.setVolume(min(maxVol, base + delta))
                                onHint("音量 \(Int(controller.volumeLevel * 100))%", true)
                            }
                            .onEnded { _ in
                                dragStartVolume = nil
                            }
                    )
            }
            .frame(width: geo.size.width, height: geo.size.height)
            .simultaneousGesture(
                DragGesture(minimumDistance: 24)
                    .onChanged { val in
                        guard !controller.isLocked,
                              abs(val.translation.width) > abs(val.translation.height) * 1.4,
                              controller.durationSeconds > 2 else { return }
                        let base = dragStartSeekSec ?? controller.currentSeconds
                        if dragStartSeekSec == nil { dragStartSeekSec = base }
                        let ratio = val.translation.width / max(200, geo.size.width)
                        let span = snap.useRelativeSlide ? Double(max(20, snap.sliderDuration)) : controller.durationSeconds
                        let target = max(0, min(controller.durationSeconds, base + ratio * span))
                        onHint("松手跳转 \(PiliFormat.duration(Int(target)))", false)
                    }
                    .onEnded { val in
                        defer { dragStartSeekSec = nil }
                        guard let base = dragStartSeekSec else { return }
                        let ratio = val.translation.width / max(200, geo.size.width)
                        let span = snap.useRelativeSlide ? Double(max(20, snap.sliderDuration)) : controller.durationSeconds
                        let target = max(0, min(controller.durationSeconds, base + ratio * span))
                        controller.seek(to: target)
                        onHint(nil, false)
                    }
            )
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
                guard !controller.isLocked else { return }
                if active {
                    if !draggedRateBoost && controller.isPlaying {
                        savedRate = controller.playbackRate
                        draggedRateBoost = true
                        let boost = snap.enableAutoLongPressSpeed ? max(1.5, min(4.0, savedRate * 2.0)) : max(1.5, snap.longPressRate)
                        controller.setRate(boost)
                        onHint(String(format: "%.2gx 倍速播放中", boost), false)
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
                dragStartSeekSec = nil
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
    var isLiked: Bool = false
    var isCoined: Bool = false
    var isFavored: Bool = false
    var onLike: (() -> Void)?
    var onCoin: (() -> Void)?
    var onFavorite: (() -> Void)?
    var onNextEpisode: (() -> Void)?
    var onSendDanmaku: ((String) -> Void)?

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var shutdownTimer = PiliShutdownTimer.shared
    @State private var showControls = true
    @State private var hideWorkItem: DispatchWorkItem?
    @State private var scrubValue: Double = 0
    @State private var isDraggingSlider = false
    @State private var seekHint: String?
    @State private var showDanmakuSettings = false
    @State private var showDanmakuList = false
    @State private var showCastSheet = false
    @State private var showDanmakuInput = false
    @State private var fullscreenDanmakuDraft = ""
    @State private var screenshotURL: URL?
    @State private var isLandscapeNow = true
    @State private var subtitleDragOffset: CGFloat = 0
    @State private var basePinchScale: CGFloat = 1.0
    @State private var batteryPercent: Int = 100
    @State private var clockText: String = ""
    @Environment(\.dismiss) private var dismiss

    private var biliPink: Color { settings.accentColor }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            PiliVideoSurfaceView(
                player: controller.player,
                videoGravity: controller.videoFitMode.videoGravity
            ) { pip in
                controller.pipController = pip
            }
            .scaleEffect(controller.pinchScale)
            .ignoresSafeArea()

            if controller.audioOnlyMode {
                VStack(spacing: 10) {
                    Image(systemName: "headphones.circle.fill")
                        .font(.system(size: 56))
                        .foregroundStyle(biliPink)
                    Text("纯音频播放中 · \(controller.mediaTitle)")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(Color.white)
                        .lineLimit(1)
                        .padding(.horizontal, 28)
                }
            }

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
                },
                onToggleFullscreen: {
                    dismiss()
                }
            )
            .simultaneousGesture(
                MagnificationGesture()
                    .onChanged { val in
                        guard !controller.isLocked else { return }
                        controller.pinchScale = max(0.75, min(2.4, basePinchScale * val))
                    }
                    .onEnded { _ in
                        basePinchScale = controller.pinchScale
                    }
            )
            .ignoresSafeArea()

            let pipActive = controller.pipController?.isPictureInPictureActive == true
            if controller.danmakuEnabled && !(settings.snapshot.pipNoDanmaku && pipActive) {
                PiliDanmakuOverlay(
                    items: controller.activeDanmaku,
                    fontScale: settings.snapshot.fullscreenDanmakuFontScale,
                    lineHeightScale: settings.snapshot.danmakuLineHeight,
                    opacity: settings.snapshot.danmakuOpacity,
                    displayArea: settings.snapshot.danmakuDisplayArea,
                    strokeEnabled: settings.snapshot.danmakuStrokeEnabled,
                    colorfulEnabled: settings.snapshot.danmakuColorfulEnabled,
                    allowInteractiveTap: showControls && !controller.isLocked && settings.snapshot.enableTapDm
                ) { item in
                    controller.selectedDanmakuForAction = item
                }
                .ignoresSafeArea()
            }

            if !controller.liveSuperChats.isEmpty, settings.snapshot.enableFullScreenSC, settings.snapshot.superChatDisplayModeRaw != "list" {
                PiliLiveSuperChatBanner(superChats: controller.liveSuperChats)
                    .padding(.top, 54)
                    .padding(.leading, 16)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }

            if let subText = controller.currentSubtitleText, settings.snapshot.subtitleEnabled {
                let fsWeight: Font.Weight = settings.snapshot.subtitleFontWeightRaw == "bold" ? .bold : (settings.snapshot.subtitleFontWeightRaw == "regular" ? .regular : .medium)
                VStack {
                    Spacer()
                    Text(subText)
                        .font(.system(size: (settings.snapshot.subtitleFontSize + 2) * settings.snapshot.subtitleFontScaleFS, weight: fsWeight))
                        .foregroundStyle(Color.white)
                        .shadow(color: .black.opacity(settings.snapshot.subtitleStrokeWidth > 0 ? 0.9 : 0), radius: settings.snapshot.subtitleStrokeWidth)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(Color.black.opacity(settings.snapshot.subtitleBgOpacity), in: RoundedRectangle(cornerRadius: 6))
                        .padding(.horizontal, CGFloat(settings.snapshot.subtitlePaddingH))
                        .padding(.bottom, max(8, (showControls ? 66 : 16) + CGFloat(settings.snapshot.subtitleBottomMargin) - subtitleDragOffset))
                        .gesture(
                            DragGesture(minimumDistance: 6)
                                .onChanged { val in
                                    guard showControls, !controller.isLocked, settings.snapshot.enableDragSubtitle else { return }
                                    subtitleDragOffset = val.translation.height
                                }
                                .onEnded { val in
                                    guard settings.snapshot.enableDragSubtitle else { return }
                                    let updated = settings.snapshot.subtitleBottomMargin - Double(val.translation.height)
                                    settings.snapshot.subtitleBottomMargin = max(0, min(180, updated))
                                    subtitleDragOffset = 0
                                }
                        )
                }
                .allowsHitTesting(showControls && !controller.isLocked && settings.snapshot.enableDragSubtitle)
            }

            if let seg = controller.activeSponsorPrompt ?? controller.activePOISegment {
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        Button {
                            controller.skipSponsorSegment(seg)
                            flashSeekHint("已跳转「\(seg.category.title)」")
                        } label: {
                            Label(
                                seg.category == .poiHighlight ? "高能精彩点" : "跳过 \(seg.category.title)",
                                systemImage: seg.category == .poiHighlight ? "sparkles" : "forward.end.fill"
                            )
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 7)
                            .background(biliPink.opacity(0.92), in: Capsule())
                        }
                    }
                    .padding(.trailing, 18)
                    .padding(.bottom, showControls ? 76 : 24)
                }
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
                if controller.isLocked {
                    HStack {
                        Button {
                            controller.isLocked = false
                            flashSeekHint("已解锁屏幕")
                            scheduleHideControls()
                        } label: {
                            Image(systemName: "lock.fill")
                                .font(.title3)
                                .foregroundStyle(biliPink)
                                .padding(12)
                                .background(.black.opacity(0.6), in: Circle())
                        }
                        Spacer()
                    }
                    .padding(.horizontal, 20)
                } else {
                    fullscreenControlsOverlay
                }
            } else if settings.snapshot.btmProgressAlwaysShow, controller.durationSeconds > 0 {
                VStack {
                    Spacer()
                    ProgressView(value: min(1.0, max(0.0, controller.currentSeconds / max(1.0, controller.durationSeconds))))
                        .tint(biliPink)
                        .scaleEffect(x: 1, y: 0.55, anchor: .bottom)
                        .padding(.horizontal, 12)
                }
                .allowsHitTesting(false)
            }
        }
        .statusBarHidden(true)
        .onAppear {
            PiliOrientationManager.enterFullscreen(
                mode: settings.fullscreenOrientationMode,
                videoSize: controller.videoNaturalSize
            )
            isLandscapeNow = PiliOrientationManager.isLandscapeFullscreen
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) {
                PiliOrientationManager.enterFullscreen(
                    mode: settings.fullscreenOrientationMode,
                    videoSize: controller.videoNaturalSize
                )
                isLandscapeNow = PiliOrientationManager.isLandscapeFullscreen
            }
            refreshBatteryAndClock()
            scheduleHideControls()
        }
        .onDisappear {
            controller.isLocked = false
            PiliOrientationManager.exitFullscreen()
            PiliVideoScreenshotExporter.cleanupTempFile(screenshotURL)
            screenshotURL = nil
        }
        .onChange(of: controller.currentSeconds) { _, newSec in
            if settings.snapshot.autoExitFullscreen,
               controller.durationSeconds > 1,
               newSec >= controller.durationSeconds - 0.35,
               !controller.isPlaying,
               controller.playRepeatMode != .singleLoop {
                dismiss()
            }
        }
        .sheet(isPresented: $showDanmakuSettings) {
            PiliPlayerDanmakuAndSubtitleSheet(controller: controller)
                .presentationDetents([.medium, .large])
        }
        .sheet(isPresented: $showDanmakuList) {
            PiliVideoDanmakuListSheet(controller: controller) { msg in
                flashSeekHint(msg)
            }
        }
        .sheet(isPresented: $showCastSheet) {
            PiliPlayerCastSheet(
                streamURL: controller.activeMediaURL,
                title: controller.mediaTitle
            )
            .presentationDetents([.medium])
        }
        .sheet(item: Binding(
            get: { screenshotURL.map { PiliIdentifiedURL(url: $0) } },
            set: {
                if $0 == nil {
                    PiliVideoScreenshotExporter.cleanupTempFile(screenshotURL)
                    screenshotURL = nil
                }
            }
        )) { item in
            PiliActivityShareSheet(items: [item.url])
        }
    }

    private var fullscreenControlsOverlay: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Button {
                    dismiss()
                } label: {
                    Image(systemName: "chevron.down")
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(Color.white)
                        .padding(9)
                        .background(.black.opacity(0.55), in: Circle())
                }

                VStack(alignment: .leading, spacing: 2) {
                    if !controller.mediaTitle.isEmpty {
                        Text(controller.mediaTitle)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .lineLimit(1)
                    }
                    HStack(spacing: 8) {
                        if settings.snapshot.showFullscreenBatteryTime {
                            Text("\(clockText) · 电量 \(batteryPercent)%")
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(Color.white.opacity(0.8))
                        }
                        if settings.snapshot.showOnlineWatchingCount, !controller.onlineCountText.isEmpty {
                            Text(controller.onlineCountText)
                                .font(.caption2)
                                .foregroundStyle(Color.white.opacity(0.8))
                        }
                        if let status = shutdownTimer.statusText {
                            Text(status)
                                .font(.caption2)
                                .foregroundStyle(biliPink)
                        }
                    }
                }

                Spacer()

                HStack(spacing: 4) {
                    Button {
                        isLandscapeNow = PiliOrientationManager.toggleLandscapePortraitInFullscreen()
                        flashSeekHint(isLandscapeNow ? "已切换为横屏" : "已切换为竖屏")
                        scheduleHideControls()
                    } label: {
                        Image(systemName: isLandscapeNow ? "rectangle.portrait.rotate" : "rectangle.landscape.rotate")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(8)
                            .background(.black.opacity(0.55), in: Circle())
                    }

                    Menu {
                        Section("立即切换屏幕方向") {
                            Button("自动横屏（默认推荐）") {
                                PiliOrientationManager.setOrientationInFullscreen(.landscape)
                                isLandscapeNow = true
                            }
                            Button("固定左横屏") {
                                PiliOrientationManager.setOrientationInFullscreen(.landscapeLeft)
                                isLandscapeNow = true
                            }
                            Button("固定右横屏") {
                                PiliOrientationManager.setOrientationInFullscreen(.landscapeRight)
                                isLandscapeNow = true
                            }
                            Button("竖屏全屏") {
                                PiliOrientationManager.setOrientationInFullscreen(.portrait)
                                isLandscapeNow = false
                            }
                        }
                        Section("全屏默认方向偏好") {
                            ForEach(PiliFullscreenOrientationMode.allCases) { mode in
                                Button {
                                    settings.snapshot.fullscreenOrientationModeRaw = mode.rawValue
                                    PiliOrientationManager.enterFullscreen(mode: mode, videoSize: controller.videoNaturalSize)
                                    isLandscapeNow = PiliOrientationManager.isLandscapeFullscreen
                                    flashSeekHint("默认方向已设为：\(mode.shortTitle)")
                                } label: {
                                    if settings.fullscreenOrientationMode == mode {
                                        Label(mode.title, systemImage: "checkmark")
                                    } else {
                                        Text(mode.title)
                                    }
                                }
                            }
                        }
                    } label: {
                        Text(isLandscapeNow ? "横屏" : "竖屏")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(.horizontal, 9)
                            .padding(.vertical, 6)
                            .background(.black.opacity(0.55), in: Capsule())
                    }
                }

                if settings.snapshot.showFullscreenScreenshotButton {
                    Button {
                        Task {
                            do {
                                let url = try await PiliVideoScreenshotExporter.captureFramePNG(
                                    from: controller.player.currentItem?.asset,
                                    at: controller.currentSeconds
                                )
                                if let prev = screenshotURL, prev != url {
                                    PiliVideoScreenshotExporter.cleanupTempFile(prev)
                                }
                                screenshotURL = url
                            } catch {
                                flashSeekHint(error.localizedDescription)
                            }
                        }
                    } label: {
                        Image(systemName: "camera")
                            .font(.subheadline)
                            .foregroundStyle(Color.white)
                            .padding(8)
                            .background(.black.opacity(0.55), in: Circle())
                    }
                }

                if controller.pipSupported {
                    Button {
                        controller.startPiP()
                    } label: {
                        Image(systemName: "pip.enter")
                            .font(.subheadline)
                            .foregroundStyle(Color.white)
                            .padding(8)
                            .background(.black.opacity(0.55), in: Circle())
                    }
                }

                if let onQuickShare {
                    Button {
                        dismiss()
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                            onQuickShare()
                        }
                    } label: {
                        Label("分享", systemImage: "paperplane.fill")
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(.horizontal, 10)
                            .padding(.vertical, 7)
                            .background(.black.opacity(0.55), in: Capsule())
                    }
                }

                Menu {
                    Section("画面比例") {
                        ForEach(PiliVideoFitMode.allCases) { fit in
                            Button {
                                controller.videoFitMode = fit
                                if !settings.snapshot.tempPlayerConf {
                                    settings.snapshot.videoFitModeRaw = fit.rawValue
                                }
                                if fit == .contain { controller.pinchScale = 1.0; basePinchScale = 1.0 }
                            } label: {
                                if controller.videoFitMode == fit {
                                    Label(fit.title, systemImage: "checkmark")
                                } else {
                                    Text(fit.title)
                                }
                            }
                        }
                    }
                    Section("连播与循环") {
                        ForEach(PiliPlayRepeatMode.allCases) { mode in
                            Button {
                                controller.playRepeatMode = mode
                                if !settings.snapshot.tempPlayerConf {
                                    settings.snapshot.playRepeatModeRaw = mode.rawValue
                                }
                            } label: {
                                if controller.playRepeatMode == mode {
                                    Label(mode.title, systemImage: "checkmark")
                                } else {
                                    Text(mode.title)
                                }
                            }
                        }
                    }
                    Section("定时关闭") {
                        Button("关闭定时") { shutdownTimer.setMode(.off) }
                        Button("播完本集后停止") { shutdownTimer.setMode(.afterCurrentEpisode) { [weak controller] in controller?.player.pause() } }
                        ForEach([15, 30, 45, 60], id: \.self) { mins in
                            Button("\(mins) 分钟后停止") {
                                shutdownTimer.setMode(.minutes(mins)) { [weak controller] in controller?.player.pause() }
                            }
                        }
                    }
                    Section("更多工具") {
                        Button("弹幕列表与搜索 (\(controller.allDanmaku.count))") { showDanmakuList = true }
                        Button(controller.abLoopEnd != nil ? "关闭 A-B 循环" : (controller.abLoopStart != nil ? "设为 B 点并循环" : "A-B 循环：设为 A 点")) {
                            flashSeekHint(controller.toggleABLoop())
                        }
                        Button("弹幕与字幕设置") { showDanmakuSettings = true }
                        Button("投屏播放") { showCastSheet = true }
                        Button(controller.audioOnlyMode ? "恢复视频画面" : "纯音频省流模式") {
                            controller.audioOnlyMode.toggle()
                            controller.onToggleAudioOnly?(controller.audioOnlyMode)
                        }
                    }
                } label: {
                    Image(systemName: "ellipsis.circle")
                        .font(.title3)
                        .foregroundStyle(Color.white)
                        .padding(8)
                        .background(.black.opacity(0.55), in: Circle())
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 12)

            Spacer()

            if settings.snapshot.showFullscreenLockButton || (settings.snapshot.showFullscreenActionButtons && (onLike != nil || onCoin != nil || onFavorite != nil)) {
                HStack {
                    if settings.snapshot.showFullscreenLockButton {
                        Button {
                            controller.isLocked = true
                            flashSeekHint("屏幕已锁定")
                        } label: {
                            Image(systemName: "lock.open")
                                .font(.subheadline)
                                .foregroundStyle(Color.white)
                                .padding(10)
                                .background(.black.opacity(0.55), in: Circle())
                        }
                    }
                    Spacer()
                    if settings.snapshot.showFullscreenActionButtons {
                        HStack(spacing: 10) {
                            if let onLike {
                                Button { onLike() } label: {
                                    Image(systemName: isLiked ? "hand.thumbsup.fill" : "hand.thumbsup")
                                        .foregroundStyle(isLiked ? biliPink : Color.white)
                                        .padding(9)
                                        .background(.black.opacity(0.55), in: Circle())
                                }
                            }
                            if let onCoin {
                                Button { onCoin() } label: {
                                    Image(systemName: isCoined ? "centsign.circle.fill" : "centsign.circle")
                                        .foregroundStyle(isCoined ? biliPink : Color.white)
                                        .padding(9)
                                        .background(.black.opacity(0.55), in: Circle())
                                }
                            }
                            if let onFavorite {
                                Button { onFavorite() } label: {
                                    Image(systemName: isFavored ? "star.fill" : "star")
                                        .foregroundStyle(isFavored ? biliPink : Color.white)
                                        .padding(9)
                                        .background(.black.opacity(0.55), in: Circle())
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, 20)
                .padding(.bottom, 8)
            }

            VStack(spacing: 6) {
                if showDanmakuInput, let onSendDanmaku {
                    HStack(spacing: 8) {
                        TextField("发一条弹幕...", text: $fullscreenDanmakuDraft)
                            .textFieldStyle(.roundedBorder)
                            .submitLabel(.send)
                            .onSubmit {
                                let txt = fullscreenDanmakuDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !txt.isEmpty else { return }
                                onSendDanmaku(txt)
                                fullscreenDanmakuDraft = ""
                                showDanmakuInput = false
                            }
                        Button("发送") {
                            let txt = fullscreenDanmakuDraft.trimmingCharacters(in: .whitespacesAndNewlines)
                            guard !txt.isEmpty else { return }
                            onSendDanmaku(txt)
                            fullscreenDanmakuDraft = ""
                            showDanmakuInput = false
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(biliPink)
                        Button("取消") { showDanmakuInput = false }
                            .foregroundStyle(.white)
                    }
                }
                HStack(spacing: 10) {
                    Button {
                        controller.togglePlayPause()
                        scheduleHideControls()
                    } label: {
                        Image(systemName: controller.isPlaying ? "pause.fill" : "play.fill")
                            .font(.title3)
                            .foregroundStyle(Color.white)
                    }
                    if let onNextEpisode {
                        Button {
                            onNextEpisode()
                        } label: {
                            Image(systemName: "forward.end.fill")
                                .font(.subheadline)
                                .foregroundStyle(Color.white)
                        }
                    }
                    Text(PiliFormat.duration(Int(isDraggingSlider ? scrubValue : controller.currentSeconds)))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(Color.white)
                    ZStack {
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
                        if settings.snapshot.sponsorBlockEnabled, settings.snapshot.sponsorBlockBarColorsEnabled, !controller.sponsorSegments.isEmpty, controller.durationSeconds > 0 {
                            PiliSponsorProgressBar(
                                segments: controller.sponsorSegments,
                                duration: controller.durationSeconds
                            )
                            .allowsHitTesting(false)
                        }
                    }
                    Text(PiliFormat.duration(Int(controller.durationSeconds)))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(Color.white.opacity(0.85))

                    let rates = settings.snapshot.customPlaybackRates.isEmpty
                        ? [Float(3.0), 2.0, 1.5, 1.25, 1.0, 0.75, 0.5]
                        : settings.snapshot.customPlaybackRates.sorted(by: >)
                    Menu {
                        ForEach(rates, id: \.self) { r in
                            Button(String(format: "%.2gx", r)) {
                                controller.setRate(r)
                            }
                        }
                    } label: {
                        Text(String(format: "%.2gx", controller.playbackRate))
                            .font(.caption.weight(.semibold))
                            .foregroundStyle(Color.white)
                            .padding(.horizontal, 6)
                    }

                    if !controller.availableQualities.isEmpty, let onSelectQuality {
                        Menu {
                            ForEach(controller.availableQualities) { opt in
                                Button(opt.label) {
                                    onSelectQuality(opt.qn)
                                }
                            }
                            if !controller.chapters.isEmpty {
                                Divider()
                                ForEach(controller.chapters) { ch in
                                    Button("\(PiliFormat.duration(Int(ch.from))) · \(ch.title)") {
                                        controller.seek(to: ch.from)
                                    }
                                }
                            }
                        } label: {
                            Text(controller.currentQualityLabel)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color.white)
                                .padding(.horizontal, 6)
                        }
                    }

                    if onSendDanmaku != nil {
                        Button {
                            withAnimation { showDanmakuInput.toggle() }
                        } label: {
                            Image(systemName: "text.bubble")
                                .font(.subheadline)
                                .foregroundStyle(showDanmakuInput ? biliPink : Color.white)
                        }
                    }

                    Button {
                        controller.toggleDanmaku()
                        scheduleHideControls()
                    } label: {
                        Image(systemName: controller.danmakuEnabled ? "captions.bubble.fill" : "captions.bubble")
                            .font(.subheadline)
                            .foregroundStyle(controller.danmakuEnabled ? biliPink : Color.white)
                    }
                }
            }
            .padding(.horizontal, 18)
            .padding(.vertical, 12)
            .background(.black.opacity(0.68))
        }
    }

    private func refreshBatteryAndClock() {
        UIDevice.current.isBatteryMonitoringEnabled = true
        let level = UIDevice.current.batteryLevel
        batteryPercent = level >= 0 ? Int(round(level * 100)) : 100
        let f = DateFormatter()
        f.dateFormat = "HH:mm"
        clockText = f.string(from: Date())
    }

    private func toggleControlsVisibility() {
        withAnimation(.easeInOut(duration: 0.18)) {
            showControls.toggle()
        }
        if showControls {
            refreshBatteryAndClock()
            scheduleHideControls()
        }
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
        let delay: Double = settings.snapshot.enableLongShowControl ? 6.5 : 3.5
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: item)
    }

    private func flashSeekHint(_ text: String) {
        seekHint = text
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.1) {
            if seekHint == text { seekHint = nil }
        }
    }
}

private struct PiliSponsorProgressBar: View {
    let segments: [PiliSponsorSegment]
    let duration: Double

    var body: some View {
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                ForEach(segments) { seg in
                    let startRatio = max(0, min(1, seg.startTime / max(1, duration)))
                    let endRatio = max(startRatio, min(1, seg.endTime / max(1, duration)))
                    let width = max(2, (endRatio - startRatio) * geo.size.width)
                    let hex = seg.category.colorHex
                    Capsule()
                        .fill(Color(
                            red: Double((hex >> 16) & 0xFF) / 255.0,
                            green: Double((hex >> 8) & 0xFF) / 255.0,
                            blue: Double(hex & 0xFF) / 255.0
                        ))
                        .frame(width: width, height: 3.5)
                        .offset(x: startRatio * geo.size.width)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        }
        .frame(height: 6)
    }
}

private struct PiliLiveSuperChatBanner: View {
    let superChats: [PiliLiveSuperChat]
    @State private var settings = PiliPlusSettingsStore.shared

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(superChats.prefix(4)) { sc in
                    HStack(spacing: 6) {
                        PiliRemoteImage(url: sc.face, placeholderSymbol: "person.fill", cornerRadius: 11)
                            .frame(width: 22, height: 22)
                        VStack(alignment: .leading, spacing: 1) {
                            Text("\(sc.uname) · ¥\(sc.price)")
                                .font(.caption2.weight(.bold))
                            Text(sc.message)
                                .font(.caption2)
                                .lineLimit(1)
                        }
                        .foregroundStyle(Color.white)
                    }
                    .frame(maxWidth: max(180, settings.snapshot.fullScreenSCWidth))
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Color.pink.opacity(max(0.3, min(1.0, settings.snapshot.fullScreenSCOpacity))), in: Capsule())
                    .scaleEffect(max(0.75, min(1.3, settings.snapshot.fullScreenSCScale)))
                }
            }
            .padding(.horizontal, 10)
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
                                    bvid: bvid, cid: cid, startTime: startSec, endTime: endSec, category: category, server: server,
                                    customUserID: PiliPlusSettingsStore.shared.snapshot.sponsorBlockUserID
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

// MARK: - Video Danmaku List & Search Sheet

@MainActor
private struct PiliVideoDanmakuListSheet: View {
    let controller: PiliPlusPlayerController
    let onFeedback: (String) -> Void

    @State private var settings = PiliPlusSettingsStore.shared
    @State private var searchText = ""
    @Environment(\.dismiss) private var dismiss

    private var filteredDanmaku: [PiliDanmakuItem] {
        let sorted = controller.allDanmaku.sorted { $0.timeSeconds < $1.timeSeconds }
        let q = searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !q.isEmpty else { return Array(sorted.prefix(400)) }
        return sorted.filter { $0.text.lowercased().contains(q) }
    }

    var body: some View {
        NavigationStack {
            List {
                if filteredDanmaku.isEmpty {
                    Text(controller.allDanmaku.isEmpty ? "当前视频暂无加载弹幕" : "没有匹配的弹幕")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    ForEach(filteredDanmaku) { dm in
                        Button {
                            controller.seek(to: dm.timeSeconds)
                            onFeedback("跳转到 \(PiliFormat.duration(Int(dm.timeSeconds)))")
                            dismiss()
                        } label: {
                            HStack(spacing: 10) {
                                Text(PiliFormat.duration(Int(dm.timeSeconds)))
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(settings.accentColor)
                                    .frame(width: 48, alignment: .leading)
                                Text(dm.text)
                                    .font(.subheadline)
                                    .foregroundStyle(.primary)
                                    .lineLimit(2)
                                Spacer()
                            }
                        }
                        .swipeActions(edge: .trailing) {
                            Button("复制") {
                                UIPasteboard.general.string = dm.text
                                onFeedback("已复制弹幕")
                            }
                            Button("屏蔽", role: .destructive) {
                                settings.snapshot.localDanmakuRules.append(PiliDanmakuBlockRule(kind: .keyword, filter: dm.text))
                                onFeedback("已加入屏蔽词")
                            }
                        }
                    }
                }
            }
            .searchable(text: $searchText, prompt: "搜索弹幕关键词...")
            .navigationTitle("视频弹幕列表 (\(controller.allDanmaku.count))")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
            }
        }
        .presentationDetents([.medium, .large])
    }
}
