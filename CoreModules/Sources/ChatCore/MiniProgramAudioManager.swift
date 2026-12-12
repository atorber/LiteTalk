import Foundation
#if canImport(AVFoundation)
import AVFoundation

/// Manages `InnerAudioContext`, `BackgroundAudioManager`, and `RecorderManager` for a Mini Program session.
@MainActor
public final class MiniProgramAudioManager: NSObject, AVAudioRecorderDelegate {
    @MainActor
    private final class AudioInstance {
        let id: String
        var player: AVPlayer?
        var playerItem: AVPlayerItem?
        var src: String = ""
        var startTime: Double = 0
        var autoplay: Bool = false
        var loop: Bool = false
        var obeyMuteSwitch: Bool = true
        var volume: Float = 1.0
        var playbackRate: Float = 1.0
        var paused: Bool = true
        var endObserver: NSObjectProtocol?
        var failObserver: NSObjectProtocol?

        init(id: String) {
            self.id = id
        }
    }

    private let fileSystem: MiniProgramFileSystem
    private let assetLoader: MiniProgramAssetLoader
    private let sessionId: String
    private let onServiceEvent: (_ event: String, _ payload: [String: Any]) -> Void

    private var instances: [String: AudioInstance] = [:]
    private var bgInstance = AudioInstance(id: "bg_audio")
    private var bgMetadata: [String: Any] = [:]
    private var recorder: AVAudioRecorder?
    private var recorderTempWxPath: String = ""
    private var recorderStartTime: Date?
    private var recorderState: String = "idle"
    private var isTornDown = false

    public init(
        sessionId: String,
        fileSystem: MiniProgramFileSystem,
        assetLoader: @escaping MiniProgramAssetLoader,
        onServiceEvent: @escaping (_ event: String, _ payload: [String: Any]) -> Void
    ) {
        self.sessionId = sessionId
        self.fileSystem = fileSystem
        self.assetLoader = assetLoader
        self.onServiceEvent = onServiceEvent
        super.init()
    }

    public func teardown() {
        isTornDown = true
        for (_, inst) in instances {
            cleanupInstance(inst)
        }
        instances.removeAll()
        cleanupInstance(bgInstance)
        recorder?.stop()
        recorder = nil
    }

    // MARK: - InnerAudioContext

    public func createAudioInstance() -> String {
        let id = "audio_\(UUID().uuidString.prefix(8))"
        instances[id] = AudioInstance(id: id)
        return id
    }

    public func destroyAudioInstance(audioId: String) {
        if let inst = instances.removeValue(forKey: audioId) {
            cleanupInstance(inst)
        }
    }

    public func setAudioState(audioId: String, params: [String: Any]) async {
        guard let inst = instances[audioId] else { return }
        if let v = params["startTime"] as? Double { inst.startTime = max(0, v) }
        if let v = params["autoplay"] as? Bool { inst.autoplay = v }
        if let v = params["loop"] as? Bool { inst.loop = v }
        if let v = params["obeyMuteSwitch"] as? Bool { inst.obeyMuteSwitch = v }
        if let v = params["volume"] as? Double {
            inst.volume = Float(max(0, min(1, v)))
            inst.player?.volume = inst.volume
        }
        if let v = params["playbackRate"] as? Double {
            inst.playbackRate = Float(max(0.5, min(2.0, v)))
            if !inst.paused {
                inst.player?.rate = inst.playbackRate
            }
        }
        if let src = params["src"] as? String, !src.isEmpty, src != inst.src {
            inst.src = src
            await preparePlayer(inst, src: src, isBackground: false)
            if inst.autoplay {
                playInstance(inst, isBackground: false)
            }
        }
    }

    public func operateAudio(audioId: String, operationType: String, currentTime: Double?) -> [String: Any] {
        guard let inst = instances[audioId] else {
            return ["errMsg": "operateAudio:fail audio instance not found"]
        }
        switch operationType.lowercased() {
        case "play":
            playInstance(inst, isBackground: false)
        case "pause":
            inst.player?.pause()
            inst.paused = true
            emitAudioState("pause", inst: inst, isBackground: false)
        case "stop":
            inst.player?.pause()
            inst.player?.seek(to: .zero)
            inst.paused = true
            emitAudioState("stop", inst: inst, isBackground: false)
        case "seek":
            let sec = max(0, currentTime ?? 0)
            let target = CMTime(seconds: sec, preferredTimescale: 600)
            inst.player?.seek(to: target) { [weak self] _ in
                Task { @MainActor [weak self] in
                    self?.emitAudioState("seeked", inst: inst, isBackground: false)
                }
            }
        default:
            break
        }
        return ["errMsg": "operateAudio:ok"]
    }

    public func getAudioState(audioId: String) -> [String: Any] {
        guard let inst = instances[audioId] else {
            return ["errMsg": "getAudioState:fail audio instance not found"]
        }
        let cur = inst.player?.currentTime().seconds ?? 0
        let dur = inst.playerItem?.duration.seconds ?? 0
        let buffered = inst.playerItem?.loadedTimeRanges.first?.timeRangeValue.end.seconds ?? 0
        return [
            "errMsg": "getAudioState:ok",
            "src": inst.src,
            "startTime": inst.startTime,
            "currentTime": cur.isFinite ? cur : 0,
            "duration": dur.isFinite ? dur : 0,
            "paused": inst.paused,
            "buffered": buffered.isFinite ? buffered : 0,
            "volume": Double(inst.volume),
            "playbackRate": Double(inst.playbackRate)
        ]
    }

    // MARK: - BackgroundAudioManager

    public func operateBackgroundAudio(params: [String: Any]) async -> [String: Any] {
        let op = (params["operationType"] as? String ?? "play").lowercased()
        if let title = params["title"] as? String { bgMetadata["title"] = title }
        if let epname = params["epname"] as? String { bgMetadata["epname"] = epname }
        if let singer = params["singer"] as? String { bgMetadata["singer"] = singer }
        if let cover = params["coverImgUrl"] as? String { bgMetadata["coverImgUrl"] = cover }
        if let dataUrl = params["dataUrl"] as? String, !dataUrl.isEmpty, dataUrl != bgInstance.src {
            bgInstance.src = dataUrl
            await preparePlayer(bgInstance, src: dataUrl, isBackground: true)
        }
        switch op {
        case "play":
            playInstance(bgInstance, isBackground: true)
        case "pause":
            bgInstance.player?.pause()
            bgInstance.paused = true
            emitAudioState("pause", inst: bgInstance, isBackground: true)
        case "stop":
            bgInstance.player?.pause()
            await bgInstance.player?.seek(to: .zero)
            bgInstance.paused = true
            emitAudioState("stop", inst: bgInstance, isBackground: true)
        case "seek":
            let sec = max(0, params["currentTime"] as? Double ?? 0)
            await bgInstance.player?.seek(to: CMTime(seconds: sec, preferredTimescale: 600))
        default:
            break
        }
        return ["errMsg": "operateBackgroundAudio:ok"]
    }

    public func getBackgroundAudioState() -> [String: Any] {
        let cur = bgInstance.player?.currentTime().seconds ?? 0
        let dur = bgInstance.playerItem?.duration.seconds ?? 0
        var out: [String: Any] = [
            "errMsg": "getBackgroundAudioState:ok",
            "status": bgInstance.paused ? 0 : 1,
            "dataUrl": bgInstance.src,
            "currentTime": cur.isFinite ? cur : 0,
            "duration": dur.isFinite ? dur : 0,
            "downloadPercent": 100
        ]
        for (k, v) in bgMetadata { out[k] = v }
        return out
    }

    // MARK: - RecorderManager

    public func operateRecorder(params: [String: Any]) -> [String: Any] {
        let op = (params["operationType"] as? String ?? "").lowercased()
        switch op {
        case "start":
            let format = (params["format"] as? String ?? "aac").lowercased()
            let ext = (format == "wav" || format == "pcm") ? "wav" : "m4a"
            let sampleRate = params["sampleRate"] as? Double ?? 16_000
            let channels = max(1, min(2, params["numberOfChannels"] as? Int ?? 1))
            let bitRate = params["encodeBitRate"] as? Int ?? 48_000
            let maxDurMs = params["duration"] as? Double ?? 60_000
            let (wxPath, fileURL) = fileSystem.makeTempPath(ext: ext)
            #if os(iOS)
            do {
                let session = AVAudioSession.sharedInstance()
                try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
                try session.setActive(true)
            } catch {
                return ["errMsg": "operateRecorder:fail \(error.localizedDescription)"]
            }
            #endif
            let settings: [String: Any] = ext == "wav"
                ? [
                    AVFormatIDKey: kAudioFormatLinearPCM,
                    AVSampleRateKey: sampleRate,
                    AVNumberOfChannelsKey: channels,
                    AVLinearPCMBitDepthKey: 16
                ]
                : [
                    AVFormatIDKey: kAudioFormatMPEG4AAC,
                    AVSampleRateKey: sampleRate,
                    AVNumberOfChannelsKey: channels,
                    AVEncoderBitRateKey: bitRate
                ]
            do {
                let rec = try AVAudioRecorder(url: fileURL, settings: settings)
                rec.delegate = self
                rec.record(forDuration: max(1, min(600, maxDurMs / 1000.0)))
                self.recorder = rec
                self.recorderTempWxPath = wxPath
                self.recorderStartTime = Date()
                self.recorderState = "start"
                onServiceEvent("onRecorderStateChange", ["state": "start"])
                return ["errMsg": "operateRecorder:ok"]
            } catch {
                return ["errMsg": "operateRecorder:fail \(error.localizedDescription)"]
            }
        case "pause":
            recorder?.pause()
            recorderState = "pause"
            onServiceEvent("onRecorderStateChange", ["state": "pause"])
            return ["errMsg": "operateRecorder:ok"]
        case "resume":
            recorder?.record()
            recorderState = "resume"
            onServiceEvent("onRecorderStateChange", ["state": "resume"])
            return ["errMsg": "operateRecorder:ok"]
        case "stop":
            recorder?.stop()
            return ["errMsg": "operateRecorder:ok"]
        default:
            return ["errMsg": "operateRecorder:ok"]
        }
    }

    nonisolated public func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        let url = recorder.url
        Task { @MainActor [weak self] in
            guard let self else { return }
            self.recorder = nil
            self.recorderState = "stop"
            let durMs = Int(((Date().timeIntervalSince(self.recorderStartTime ?? Date())) * 1000).rounded())
            let fileSize = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int) ?? 0
            if flag {
                self.onServiceEvent("onRecorderStateChange", [
                    "state": "stop",
                    "tempFilePath": self.recorderTempWxPath,
                    "duration": max(0, durMs),
                    "fileSize": fileSize
                ])
            } else {
                self.onServiceEvent("onRecorderStateChange", [
                    "state": "error",
                    "errMsg": "record failed"
                ])
            }
        }
    }

    // MARK: - Internals

    private func preparePlayer(_ inst: AudioInstance, src: String, isBackground: Bool) async {
        cleanupInstance(inst)
        guard let url = await resolvePlayableURL(src) else {
            emitAudioState("error", inst: inst, isBackground: isBackground, extra: ["errMsg": "invalid audio src"])
            return
        }
        let item = AVPlayerItem(url: url)
        let player = AVPlayer(playerItem: item)
        player.volume = inst.volume
        inst.playerItem = item
        inst.player = player
        inst.endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self, weak inst] _ in
            Task { @MainActor [weak self, weak inst] in
                guard let self, let inst, !self.isTornDown else { return }
                if inst.loop {
                    await inst.player?.seek(to: .zero)
                    inst.player?.play()
                    inst.player?.rate = inst.playbackRate
                } else {
                    inst.paused = true
                    self.emitAudioState("ended", inst: inst, isBackground: isBackground)
                }
            }
        }
        inst.failObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self, weak inst] _ in
            Task { @MainActor [weak self, weak inst] in
                guard let self, let inst, !self.isTornDown else { return }
                inst.paused = true
                self.emitAudioState("error", inst: inst, isBackground: isBackground, extra: ["errMsg": "playback failed"])
            }
        }
        emitAudioState("canplay", inst: inst, isBackground: isBackground)
    }

    private func playInstance(_ inst: AudioInstance, isBackground: Bool) {
        #if os(iOS)
        let cat: AVAudioSession.Category = isBackground ? .playback : (inst.obeyMuteSwitch ? .soloAmbient : .playback)
        try? AVAudioSession.sharedInstance().setCategory(cat, mode: .default)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
        if inst.startTime > 0, (inst.player?.currentTime().seconds ?? 0) < 0.05 {
            inst.player?.seek(to: CMTime(seconds: inst.startTime, preferredTimescale: 600))
        }
        inst.player?.play()
        inst.player?.rate = inst.playbackRate
        inst.paused = false
        emitAudioState("play", inst: inst, isBackground: isBackground)
    }

    private func emitAudioState(_ stateName: String, inst: AudioInstance, isBackground: Bool, extra: [String: Any] = [:]) {
        let cur = inst.player?.currentTime().seconds ?? 0
        let dur = inst.playerItem?.duration.seconds ?? 0
        var payload: [String: Any] = [
            "state": stateName,
            "currentTime": cur.isFinite ? cur : 0,
            "duration": dur.isFinite ? dur : 0
        ]
        if isBackground {
            payload["dataUrl"] = inst.src
            for (k, v) in extra { payload[k] = v }
            onServiceEvent("onBackgroundAudioStateChange", payload)
        } else {
            payload["audioId"] = inst.id
            for (k, v) in extra { payload[k] = v }
            onServiceEvent("onAudioStateChange", payload)
        }
    }

    private func cleanupInstance(_ inst: AudioInstance) {
        inst.player?.pause()
        if let obs = inst.endObserver { NotificationCenter.default.removeObserver(obs) }
        if let obs = inst.failObserver { NotificationCenter.default.removeObserver(obs) }
        inst.endObserver = nil
        inst.failObserver = nil
        inst.player = nil
        inst.playerItem = nil
        inst.paused = true
    }

    private func resolvePlayableURL(_ raw: String) async -> URL? {
        if raw.hasPrefix("http://") || raw.hasPrefix("https://") {
            return URL(string: raw)
        }
        if let res = fileSystem.resolve(raw) {
            switch res {
            case .local(let url, _):
                return url
            case .package(let pkgPath):
                if let payload = try? await assetLoader(sessionId, pkgPath),
                   let data = Data(base64Encoded: payload.bodyBase64), !data.isEmpty {
                    let ext = (pkgPath as NSString).pathExtension
                    let (_, fileURL) = fileSystem.makeTempPath(ext: ext.isEmpty ? "mp3" : ext)
                    if (try? data.write(to: fileURL)) != nil {
                        return fileURL
                    }
                }
            }
        }
        return nil
    }
}
#endif
