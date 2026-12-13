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
        var statusObserver: NSKeyValueObservation?
        var endObserver: NSObjectProtocol?
        var failObserver: NSObjectProtocol?
        var timeObserver: Any?
        var loadVersion = UUID()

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
    private var backgroundStopped = true
    private var voice: (id: String, finish: ((String) -> Void)?)?
    private var recorder: AVAudioRecorder?
    var hasRecorder: Bool { recorder != nil }
    private var recorderTempWxPath: String = ""
    private var backgroundChannel = "onBackgroundAudioStateChange"
    var snapshotChanged: ((String,[String:Any]?) -> Void)?
    private func updateSnapshot(_ inst: AudioInstance) {
        guard !isTornDown else { return }
        if inst === bgInstance { snapshotChanged?(inst.id,getBackgroundAudioState()) }
        else if instances[inst.id] === inst { snapshotChanged?(inst.id,getAudioState(audioId:inst.id)) }
    }
    private var recorderState: String = "idle"
    private var isTornDown = false
    weak var networkManager: MiniProgramNetworkManager?
    private var mixWithOther = true
    private var obeyMute = true
    private var recorderLimit: TimeInterval = 60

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
        voice = nil
        for (_, inst) in instances {
            cleanupInstance(inst)
        }
        instances.removeAll()
        cleanupInstance(bgInstance)
        #if os(iOS)
        restoreRecorderInput()
        #endif
        recorder?.delegate = nil
        recorder?.stop()
        recorder = nil
        snapshotChanged = nil
    }

    func suspendCapture() {
        if let recorder, recorderState != "stopping" {
            recorderState = "stopping"
            recorder.stop()
        }
    }

    func configure(_ params: [String: Any]) -> [String: Any] {
        guard !isTornDown, params["speakerOn"] as? Bool != false,
              params["mixWithOther"] == nil || params["mixWithOther"] is Bool,
              params["obeyMuteSwitch"] == nil || params["obeyMuteSwitch"] is Bool else {
            return ["errMsg": "setInnerAudioOption:fail invalid or unsupported option"]
        }
        mixWithOther = params["mixWithOther"] as? Bool ?? true
        obeyMute = params["obeyMuteSwitch"] as? Bool ?? true
        for instance in instances.values { instance.obeyMuteSwitch = obeyMute }
        return ["errMsg": "setInnerAudioOption:ok"]
    }

    // MARK: - InnerAudioContext

    public func createAudioInstance() -> String {
        guard !isTornDown, instances.count < 64 else { return "" }
        let id = "audio_\(UUID().uuidString)"
        instances[id] = AudioInstance(id: id)
        instances[id]?.obeyMuteSwitch = obeyMute
        if let item = instances[id] { updateSnapshot(item) }
        return id
    }

    public func destroyAudioInstance(audioId: String) {
        if let inst = instances.removeValue(forKey: audioId) {
            snapshotChanged?(audioId,nil)
            cleanupInstance(inst)
        }
    }

    @discardableResult
    public func setAudioState(audioId: String, params: [String: Any]) async -> Bool {
        guard !isTornDown, let inst = instances[audioId] else { return false }
        defer { updateSnapshot(inst) }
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
        if let src = params["src"] as? String, src != inst.src {
            inst.src = src
            if src.isEmpty { cleanupInstance(inst);return true }
            await preparePlayer(inst, src: src, isBackground: false)
            guard inst.src == src, inst.player != nil, instances[audioId] === inst, !isTornDown else { return false }
            if inst.autoplay { return playInstance(inst, isBackground: false) }
        }
        return true
    }

    public func operateAudio(audioId: String, operationType: String, currentTime: Double?) -> [String: Any] {
        guard let inst = instances[audioId] else {
            return ["errMsg": "operateAudio:fail audio instance not found"]
        }
        guard inst.player != nil else { return ["errMsg": "operateAudio:fail no source"] }
        switch operationType.lowercased() {
        case "play":
            guard playInstance(inst, isBackground: false) else { return ["errMsg": "operateAudio:fail unable to play"] }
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
            let version = inst.loadVersion
            emitAudioState("seeking",inst:inst,isBackground:false)
            inst.player?.seek(to: target) { [weak self, weak inst] completed in
                Task { @MainActor [weak self, weak inst] in
                    guard completed, let self, let inst, inst.loadVersion == version, self.instances[inst.id] === inst else { return }
                    self.emitAudioState("seeked", inst: inst, isBackground: false)
                }
            }
        default:
            return ["errMsg": "operateAudio:fail invalid operation"]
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
            "paused": inst.paused, "obeyMuteSwitch": inst.obeyMuteSwitch,
            "autoplay": inst.autoplay, "loop": inst.loop,
            "buffered": buffered.isFinite ? buffered : 0,
            "volume": Double(inst.volume),
            "playbackRate": Double(inst.playbackRate)
        ]
    }

    // MARK: - Legacy local voice
    // Reuse the same AVPlayer validations and observers without publishing a
    // fictitious InnerAudioContext id. Only the natural end completes playVoice.
    func cancelVoice(_ message: String = "playVoice:fail cancel") {
        guard let active = voice else { return }
        voice = nil
        destroyAudioInstance(audioId: active.id)
        active.finish?(message)
    }

    func localVoice(_ event: String, params: [String: Any], reply: @escaping (String) -> Void) async {
        guard !isTornDown else { reply("\(event):fail session closed"); return }
        if event == "stopVoice" || event == "pauseVoice" {
            guard let active = voice, let inst = instances[active.id] else {
                reply("\(event):fail no active voice"); return
            }
            if event == "stopVoice" {
                cancelVoice()
            } else {
                guard !inst.paused, let player = inst.player else { reply("pauseVoice:fail not playing"); return }
                player.pause()
                inst.paused = true
                voice?.finish = nil
                active.finish?("playVoice:fail paused")
            }
            reply("\(event):ok")
            return
        }
        guard event == "playVoice", let path = params["filePath"] as? String, path.hasPrefix("wxfile://"),
              case .local(let url, _) = fileSystem.resolve(path),
              let info = try? url.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey]),
              info.isRegularFile == true, let size = info.fileSize, (1...20 * 1024 * 1024).contains(size),
              params["duration"] == nil || params["duration"] is NSNumber else {
            reply("\(event):fail invalid local file or duration"); return
        }
        let limit = (params["duration"] as? NSNumber)?.doubleValue
        if let limit, !(limit > 0 && limit <= 3600) { reply("playVoice:fail invalid duration"); return }
        let id: String
        if let current = voice, current.finish == nil, let paused = instances[current.id],
           paused.src == path, paused.player != nil, paused.paused {
            id = current.id
            voice?.finish = reply
        } else {
            cancelVoice("playVoice:fail replaced")
            id = createAudioInstance()
            guard !id.isEmpty else { reply("playVoice:fail busy"); return }
            voice = (id, reply)
            let ready = await setAudioState(audioId: id, params: ["src": path])
            guard voice?.id == id, !isTornDown else { return }
            guard ready else { cancelVoice("playVoice:fail invalid local audio"); return }
        }
        guard let inst = instances[id], let item = inst.playerItem else { cancelVoice("playVoice:fail no source"); return }
        let position = inst.player?.currentTime().seconds ?? 0
        if let limit {
            let end = (position.isFinite ? max(0, position) : 0) + limit
            item.forwardPlaybackEndTime = CMTime(seconds: end, preferredTimescale: 600)
        } else {
            item.forwardPlaybackEndTime = .invalid
        }
        if !playInstance(inst, isBackground: false) { cancelVoice("playVoice:fail unable to play") }
    }

    // MARK: - BackgroundAudioManager

    func legacyPlayerState() -> [String: Any] {
        guard !isTornDown else { return ["errMsg": "getMusicPlayerState:fail session closed"] }
        guard !backgroundStopped, !bgInstance.src.isEmpty, bgInstance.player != nil else {
            return ["errMsg": "getMusicPlayerState:ok", "status": 2]
        }
        let state = getBackgroundAudioState()
        return ["errMsg": "getMusicPlayerState:ok", "status": bgInstance.paused ? 0 : 1,
                "currentPosition": state["currentTime"] ?? 0, "duration": state["duration"] ?? 0,
                "dataUrl": bgInstance.src, "downloadPercent": state["downloadPercent"] ?? 0]
    }

    func background(_ event:String, params:[String:Any]) async -> [String:Any] {
        if event == "operateMusicPlayer" {
            guard let op = params["operationType"] as? String, ["play", "pause", "seek", "stop"].contains(op) else {
                return ["errMsg": "\(event):fail invalid operation"]
            }
            var mapped: [String: Any] = ["operationType": op]
            if op == "play" {
                guard let url = params["dataUrl"] as? String, !url.isEmpty else {
                    return ["errMsg":"\(event):fail missing dataUrl"]
                }
                mapped["dataUrl"] = url
                if bgInstance.src != url {
                    bgMetadata.removeAll()
                    bgInstance.startTime = 0
                    bgInstance.playbackRate = 1
                    backgroundStopped = true
                }
                for key in ["coverImgUrl", "title"] { mapped[key] = params[key] as? String }
            } else if op == "seek" {
                guard let position = (params["position"] as? NSNumber)?.doubleValue, position.isFinite,
                      position >= 0, position <= 86_400 else { return ["errMsg":"\(event):fail invalid position"] }
                mapped["currentTime"] = position
            }
            let response = await operateBackgroundAudio(params: mapped)
            updateSnapshot(bgInstance)
            let message = response["errMsg"] as? String ?? "operateBackgroundAudio:fail unavailable"
            return ["errMsg": message.replacingOccurrences(of:"operateBackgroundAudio:", with:"\(event):")]
        }
        let set = event.hasPrefix("set")
        let src = (params["src"] ?? params["dataUrl"]) as? String
        guard !set || src?.isEmpty == false else { return ["errMsg":"\(event):fail no source"] }
        let channel = event.contains("Ting") ? "onTingAudioStateChange" : "onBackgroundAudioStateChange"
        var args = params
        if let src { args["dataUrl"] = src }
        if set {
            let replacing = src != bgInstance.src
            args["operationType"] = replacing ? "play" : "configure"
            if replacing {
                bgMetadata.removeAll()
                bgInstance.startTime = 0
                bgInstance.playbackRate = 1
            }
            if let time = params["startTime"] as? Double { bgInstance.startTime = max(0,time) }
            if let speed = params["playbackRate"] as? Double {
                bgInstance.playbackRate = Float(max(0.5,min(2,speed)))
                if !replacing, !bgInstance.paused { bgInstance.player?.rate = bgInstance.playbackRate }
            }
        }
        backgroundChannel = channel
        let result = await operateBackgroundAudio(params:args)
        updateSnapshot(bgInstance)
        let message = result["errMsg"] as? String ?? "operateBackgroundAudio:fail unavailable"
        return ["errMsg":message.replacingOccurrences(of:"operateBackgroundAudio:",with:"\(event):")]
    }

    public func operateBackgroundAudio(params: [String: Any]) async -> [String: Any] {
        let op = (params["operationType"] as? String ?? "play").lowercased()
        if let title = params["title"] as? String { bgMetadata["title"] = title }
        if let epname = params["epname"] as? String { bgMetadata["epname"] = epname }
        if let singer = params["singer"] as? String { bgMetadata["singer"] = singer }
        if let cover = params["coverImgUrl"] as? String { bgMetadata["coverImgUrl"] = cover }
        if let dataUrl = params["dataUrl"] as? String, !dataUrl.isEmpty, dataUrl != bgInstance.src {
            bgInstance.src = dataUrl
            await preparePlayer(bgInstance, src: dataUrl, isBackground: true)
            guard bgInstance.src == dataUrl else { return ["errMsg": "operateBackgroundAudio:fail invalid or replaced source"] }
        }
        guard !isTornDown, bgInstance.player != nil else { return ["errMsg": "operateBackgroundAudio:fail no source"] }
        switch op {
        case "configure": break
        case "play":
            guard playInstance(bgInstance, isBackground: true) else {
                return ["errMsg": "operateBackgroundAudio:fail unable to play"]
            }
        case "pause":
            bgInstance.player?.pause()
            bgInstance.paused = true
            emitAudioState("pause", inst: bgInstance, isBackground: true)
        case "stop":
            let ticket = bgInstance.loadVersion
            bgInstance.player?.pause()
            bgInstance.paused = true
            guard await bgInstance.player?.seek(to: .zero) == true, ticket == bgInstance.loadVersion,
                  bgInstance.paused, !isTornDown else { return ["errMsg":"operateBackgroundAudio:fail interrupted"] }
            emitAudioState("stop", inst: bgInstance, isBackground: true)
        case "seek":
            let ticket = bgInstance.loadVersion
            guard let sec = (params["currentTime"] as? NSNumber)?.doubleValue, sec.isFinite, sec >= 0,
                  sec <= 86_400 else { return ["errMsg":"operateBackgroundAudio:fail invalid position"] }
            emitAudioState("seeking", inst: bgInstance, isBackground: true)
            guard await bgInstance.player?.seek(to: CMTime(seconds: sec, preferredTimescale: 600)) == true,
                  ticket == bgInstance.loadVersion, !isTornDown else { return ["errMsg":"operateBackgroundAudio:fail interrupted"] }
            emitAudioState("seeked", inst: bgInstance, isBackground: true)
        default:
            return ["errMsg": "operateBackgroundAudio:fail invalid operation"]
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
            "paused":bgInstance.paused, "src":bgInstance.src, "startTime":bgInstance.startTime,
            "playbackRate":Double(bgInstance.playbackRate),
            "buffered":bgInstance.playerItem?.status == .readyToPlay && dur.isFinite ? dur : 0,
            "downloadPercent":bgInstance.playerItem?.status == .readyToPlay ? 100 : 0
        ]
        for (k, v) in bgMetadata { out[k] = v }
        return out
    }

    // MARK: - RecorderManager

    public func operateRecorder(params: [String: Any]) -> [String: Any] {
        guard !isTornDown else { return ["errMsg": "operateRecorder:fail closed"] }
        let op = (params["operationType"] as? String ?? params["operation"] as? String ?? "").lowercased()
        switch op {
        case "start":
            let format = (params["format"] as? String ?? "aac").lowercased()
            guard recorder == nil, ["aac", "m4a", "wav", "pcm"].contains(format) else {
                return ["errMsg": "operateRecorder:fail busy or unsupported format"]
            }
            let ext = (format == "wav" || format == "pcm") ? "wav" : "m4a"
            let sampleRate = params["sampleRate"] as? Double ?? 16_000
            let channels = max(1, min(2, params["numberOfChannels"] as? Int ?? 1))
            let bitRate = params["encodeBitRate"] as? Int ?? 48_000
            let maxDurMs = params["duration"] as? Double ?? 60_000
            #if os(iOS)
            defer { if recorder == nil { restoreRecorderInput() } }
            #endif
            let source = params["audioSource"] as? String ?? "auto"
            guard [8000,11025,12000,16000,22050,24000,32000,44100,48000].contains(sampleRate),
                  (8000...320000).contains(bitRate), (params["frameSize"] as? Int ?? 0) == 0,
                  ["auto","buildInMic","headsetMic"].contains(source) else {
                return ["errMsg":"operateRecorder:fail unsupported input, rate or frame mode"]
            }
            let (wxPath, fileURL) = fileSystem.makeTempPath(ext: ext)
            #if os(iOS)
            do {
                let session = AVAudioSession.sharedInstance()
                let mode: AVAudioSession.Mode
                switch params["audioSessionMode"] as? String {
                case "voiceChat": mode = .voiceChat
                case "measurement": mode = .measurement
                case "recording": mode = .videoRecording
                default: mode = .default
                }
                try session.setCategory(.playAndRecord,mode:mode,options:[.defaultToSpeaker])
                try session.setActive(true)
                if source != "auto" {
                    let port: AVAudioSession.Port = source == "buildInMic" ? .builtInMic : .headsetMic
                    guard let input = session.availableInputs?.first(where: { $0.portType == port }) else {
                        throw CocoaError(.featureUnsupported)
                    }
                    previousInput = session.preferredInput
                    try session.setPreferredInput(input)
                    selectedInput = input
                }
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
                recorderLimit = max(1, min(600, maxDurMs / 1000.0))
                guard rec.record(forDuration: recorderLimit) else {
                    return ["errMsg": "operateRecorder:fail unable to start"]
                }
                self.recorder = rec
                self.recorderTempWxPath = wxPath
                self.recorderState = "start"
                onServiceEvent("onRecorderStateChange", ["state": "start"])
                return ["errMsg": "operateRecorder:ok"]
            } catch {
                return ["errMsg": "operateRecorder:fail \(error.localizedDescription)"]
            }
        case "pause":
            guard let recorder, recorder.isRecording else { return ["errMsg": "operateRecorder:fail not recording"] }
            recorder.pause()
            recorderState = "pause"
            onServiceEvent("onRecorderStateChange", ["state": "pause"])
            return ["errMsg": "operateRecorder:ok"]
        case "resume":
            guard let recorder, recorderState == "pause", recorderLimit > recorder.currentTime,
                  recorder.record(forDuration: recorderLimit - recorder.currentTime) else {
                return ["errMsg": "operateRecorder:fail not paused"]
            }
            recorderState = "resume"
            // 3.17.5 emits its own resume event on this reply.
            return ["errMsg": "operateRecorder:ok"]
        case "stop":
            guard recorder != nil, recorderState != "stopping" else {
                return ["errMsg": "operateRecorder:fail not recording"]
            }
            suspendCapture()
            return ["errMsg": "operateRecorder:ok"]
        default:
            return ["errMsg": "operateRecorder:fail invalid operation"]
        }
    }

    nonisolated public func audioRecorderDidFinishRecording(_ recorder: AVAudioRecorder, successfully flag: Bool) {
        let url = recorder.url
        Task { @MainActor [weak self] in
            guard let self, !self.isTornDown, self.recorder?.url == url else { return }
            self.recorder = nil
            self.recorderState = "stop"
            // The encoded frame count excludes time spent paused.
            let audio = try? AVAudioFile(forReading:url)
            let seconds = audio.map { Double($0.length)/$0.processingFormat.sampleRate } ?? 0
            let durMs = seconds.isFinite ? Int(min(601, max(0,seconds))*1000) : 0
            #if os(iOS)
            self.restoreRecorderInput()
            #endif
            let fileSize = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int) ?? 0
            if flag && fileSize > 0 && durMs > 0 {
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

    #if os(iOS)
    static func availableSources() -> [String] {
        let inputs = AVAudioSession.sharedInstance().availableInputs ?? []
        var sources = ["auto"]
        if inputs.contains(where: { $0.portType == .builtInMic }) { sources.append("buildInMic") }
        if inputs.contains(where: { $0.portType == .headsetMic }) { sources.append("headsetMic") }
        return sources
    }
    private func restoreRecorderInput() {
        guard let input = selectedInput else { return }
        let audio = AVAudioSession.sharedInstance()
        if audio.preferredInput?.uid == input.uid { try? audio.setPreferredInput(previousInput) }
        selectedInput = nil
        previousInput = nil
    }
    private var selectedInput: AVAudioSessionPortDescription?
    private var previousInput: AVAudioSessionPortDescription?
    #endif

    // MARK: - Internals

    private func preparePlayer(_ inst: AudioInstance, src: String, isBackground: Bool) async {
        cleanupInstance(inst)
        let version = inst.loadVersion
        let resolved = await resolvePlayableURL(src)
        guard !isTornDown, inst.loadVersion == version, inst.src == src, isBackground || instances[inst.id] === inst else { return }
        guard let url = resolved else {
            inst.src = ""
            emitAudioState("error", inst: inst, isBackground: isBackground, extra: ["errMsg": "invalid audio src"])
            return
        }
        let asset = MiniProgramVideo.asset(url)
        let readable = (try? await asset.loadTracks(withMediaType:.audio).isEmpty) == false
        guard !isTornDown, inst.loadVersion == version, inst.src == src, isBackground || instances[inst.id] === inst else { return }
        guard readable else {
            inst.src = ""
            emitAudioState("error",inst:inst,isBackground:isBackground,extra:["errMsg":"unsupported audio"])
            return
        }
        let item = AVPlayerItem(asset:asset)
        let player = AVPlayer(playerItem: item)
        player.volume = inst.volume
        inst.playerItem = item
        inst.player = player
        inst.timeObserver = player.addPeriodicTimeObserver(forInterval:CMTime(value:1,timescale:4),queue:.main) { [weak self,weak inst] _ in
            Task { @MainActor [weak self,weak inst] in
                guard let self,let inst,inst.loadVersion == version else { return }
                self.updateSnapshot(inst)
            }
        }
        inst.endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self, weak inst] _ in
            Task { @MainActor [weak self, weak inst] in
                guard let self, let inst, !self.isTornDown, inst.loadVersion == version else { return }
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
                guard let self, let inst, !self.isTornDown, inst.loadVersion == version else { return }
                inst.paused = true
                self.emitAudioState("error", inst: inst, isBackground: isBackground, extra: ["errMsg": "playback failed"])
            }
        }
        inst.statusObserver = item.observe(\.status, options: [.initial, .new]) { [weak self, weak inst] item, _ in
            Task { @MainActor in
                guard let self, let inst, !self.isTornDown, inst.playerItem === item else { return }
                if item.status == .readyToPlay {
                    self.emitAudioState("canplay", inst: inst, isBackground: isBackground)
                } else if item.status == .failed {
                    inst.paused = true
                    self.emitAudioState("error", inst: inst, isBackground: isBackground, extra: ["errMsg": "cannot play audio"])
                }
            }
        }
    }

    private func playInstance(_ inst: AudioInstance, isBackground: Bool) -> Bool {
        guard !isTornDown, inst.player != nil, inst.playerItem?.status != .failed else { return false }
        #if os(iOS)
        if recorder == nil {
            let cat: AVAudioSession.Category = isBackground || !inst.obeyMuteSwitch ? .playback : (mixWithOther ? .ambient : .soloAmbient)
            let options: AVAudioSession.CategoryOptions = !isBackground && mixWithOther && cat == .playback ? [.mixWithOthers] : []
            do {
                try AVAudioSession.sharedInstance().setCategory(cat, mode: .default, options: options)
                try AVAudioSession.sharedInstance().setActive(true)
            } catch { return false }
        }
        #endif
        if inst.startTime > 0, (inst.player?.currentTime().seconds ?? 0) < 0.05 {
            inst.player?.seek(to: CMTime(seconds: inst.startTime, preferredTimescale: 600))
        }
        inst.player?.play()
        inst.player?.rate = inst.playbackRate
        inst.paused = false
        emitAudioState("play", inst: inst, isBackground: isBackground)
        return true
    }

    private func emitAudioState(_ stateName: String, inst: AudioInstance, isBackground: Bool, extra: [String: Any] = [:]) {
        if !isBackground, voice?.id == inst.id {
            if stateName == "ended" { cancelVoice("playVoice:ok") }
            else if stateName == "error" { cancelVoice("playVoice:fail playback failed") }
            return
        }
        let cur = inst.player?.currentTime().seconds ?? 0
        let dur = inst.playerItem?.duration.seconds ?? 0
        var payload: [String: Any] = [
            "state": stateName,
            "currentTime": cur.isFinite ? cur : 0,
            "duration": dur.isFinite ? dur : 0
        ]
        updateSnapshot(inst)
        if isBackground {
            payload["src"] = inst.src
            payload["dataUrl"] = inst.src
            for (k, v) in extra { payload[k] = v }
            let legacy: String?
            switch stateName {
            case "play": backgroundStopped = false; legacy = "onMusicPlay"
            case "pause": legacy = "onMusicPause"
            case "ended", "stop": backgroundStopped = true; legacy = "onMusicEnd"
            case "error": backgroundStopped = true; legacy = nil
            default: legacy = nil
            }
            onServiceEvent(backgroundChannel, payload)
            if let legacy { onServiceEvent(legacy, [:]) }
        } else {
            payload["audioId"] = inst.id
            for (k, v) in extra { payload[k] = v }
            onServiceEvent("onAudioStateChange", payload)
        }
    }

    private func cleanupInstance(_ inst: AudioInstance) {
        inst.loadVersion = UUID()
        if let observer = inst.timeObserver { inst.player?.removeTimeObserver(observer) }
        inst.timeObserver = nil
        inst.player?.pause()
        if let obs = inst.endObserver { NotificationCenter.default.removeObserver(obs) }
        if let obs = inst.failObserver { NotificationCenter.default.removeObserver(obs) }
        inst.statusObserver?.invalidate()
        inst.statusObserver = nil
        inst.endObserver = nil
        inst.failObserver = nil
        inst.player = nil
        inst.playerItem = nil
        inst.paused = true
    }

    private func resolvePlayableURL(_ raw: String) async -> URL? {
        if let url = URL(string: raw), ["http", "https"].contains(url.scheme?.lowercased() ?? "") {
            guard let data = try? await networkManager?.downloadData(url), !data.isEmpty, !isTornDown else { return nil }
            let ext = url.pathExtension.lowercased()
            let (_, file) = fileSystem.makeTempPath(ext: ["mp3", "aac", "wav", "m4a", "caf", "mp4"].contains(ext) ? ext : "mp3")
            guard (try? data.write(to: file, options: .atomic)) != nil else { return nil }
            return file
        }
        if let res = fileSystem.resolve(raw) {
            switch res {
            case .local(let url, _):
                guard let info = try? url.resourceValues(forKeys:[.isRegularFileKey,.fileSizeKey]),
                      info.isRegularFile == true,let size = info.fileSize,(1...100*1024*1024).contains(size) else { return nil }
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
