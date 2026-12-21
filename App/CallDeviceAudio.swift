import AVFoundation
import Foundation

enum CallAudioIssue: Error {
    case unavailable, invalidRoute, permission
}

/// Retained by both device callbacks. This holds no long-lived media, account
/// bytes, or endpoint. Stop revokes the Rust pipe before the graph shuts down.
final class CallAudioPort: @unchecked Sendable {
    static let sampleRate = Double(XM_CALL_AUDIO_SAMPLE_RATE)
    static let frameSamples = Int(XM_CALL_AUDIO_FRAME_SAMPLES)

    private let handle: OpaquePointer

    init(owning handle: OpaquePointer) { self.handle = handle }
    deinit { xm_call_audio_free(handle) }

    static func preview() throws -> CallAudioPort {
        guard let handle = xm_call_audio_preview_new() else { throw CallAudioIssue.unavailable }
        return CallAudioPort(owning: handle)
    }

    var active: Bool { xm_call_audio_active(handle) == 1 }
    var microphoneGeneration: UInt32 { xm_call_audio_capture_generation(handle) }
    func stop() { xm_call_audio_stop(handle) }
    func mute(_ muted: Bool) -> Bool { xm_call_audio_set_muted(handle, muted ? 1 : 0) == 1 }

    func nextFrame(into samples: UnsafeMutablePointer<Int16>) -> Bool {
        xm_call_audio_render(handle, samples, Self.frameSamples) == 1
    }

    func capture(_ samples: UnsafePointer<Int16>, generation: UInt32) -> Bool {
        xm_call_audio_capture(handle, generation, samples, Self.frameSamples) == 1
    }
}

/// One fixed-size carry buffer even when the render quantum is not 20 ms.
/// AVAudioEngine calls a source node serially. Render never waits for a frame.
private final class CallAudioRenderer: @unchecked Sendable {
    private let port: CallAudioPort
    private let frame = UnsafeMutablePointer<Int16>.allocate(capacity: CallAudioPort.frameSamples)
    private var cursor = CallAudioPort.frameSamples

    init(port: CallAudioPort) { self.port = port }
    deinit { frame.deallocate() }

    func render(silent: UnsafeMutablePointer<ObjCBool>, count: UInt32,
                output: UnsafeMutablePointer<AudioBufferList>) -> OSStatus {
        let buffers = UnsafeMutableAudioBufferListPointer(output)
        let length = Int(count)
        guard buffers.count == 1, buffers[0].mNumberChannels == 1,
              let data = buffers[0].mData, Int(buffers[0].mDataByteSize) >= length * MemoryLayout<Float>.stride
        else { return kAudio_ParamError }
        let samples = data.assumingMemoryBound(to: Float.self)
        var written = 0
        var audible = false
        while written < length, port.active {
            if cursor == CallAudioPort.frameSamples {
                guard port.nextFrame(into: frame) else { break }
                cursor = 0
            }
            let available = min(length - written, CallAudioPort.frameSamples - cursor)
            for index in 0..<available {
                let sample = frame[cursor + index]
                samples[written + index] = Float(sample) / 32768
                audible = audible || sample != 0
            }
            cursor += available
            written += available
        }
        if !port.active {
            cursor = CallAudioPort.frameSamples
            audible = false
            written = 0
        }
        if written < length { samples.advanced(by: written).update(repeating: 0, count: length - written) }
        silent.pointee = ObjCBool(!audible)
        return noErr
    }
}

struct CallAudioGraph {
    static func format() throws -> AVAudioFormat {
        guard let format = AVAudioFormat(standardFormatWithSampleRate: CallAudioPort.sampleRate, channels: 1)
        else { throw CallAudioIssue.invalidRoute }
        return format
    }

    @discardableResult
    static func installPlayback(_ port: CallAudioPort, on engine: AVAudioEngine) throws -> CallPlaybackOutput {
        let format = try format()
        let renderer = CallAudioRenderer(port: port)
        let node = AVAudioSourceNode(format: format) { isSilence, _, count, buffers in
            renderer.render(silent: isSilence, count: count, output: buffers)
        }
        engine.attach(node)
        let callMixer = AVAudioMixerNode()
        engine.attach(callMixer)
        engine.connect(node, to: callMixer, format: format)
        engine.connect(callMixer, to: engine.mainMixerNode, format: format)
        return CallPlaybackOutput(mixer: callMixer)
    }
}

/// Only the call's receive bus changes. Neither capture nor system volume is touched.
struct CallPlaybackOutput {
    fileprivate let mixer: AVAudioMixerNode

    func setMuted(_ muted: Bool) {
        mixer.outputVolume = muted ? 0 : 1
    }
}

/// Converts hardware PCM off the audio tap. Conversion can produce any
/// number of samples; only complete 20 ms frames go to Rust.
final class CallCaptureConverter: @unchecked Sendable {
    static let inputCapacity: AVAudioFrameCount = 8192

    private final class Input: @unchecked Sendable {
        let pcm: AVAudioPCMBuffer
        var pending = true
        init(_ pcm: AVAudioPCMBuffer) { self.pcm = pcm }
    }

    private let converter: AVAudioConverter
    private let output: AVAudioPCMBuffer
    private let frame: UnsafeMutablePointer<Int16>
    private var generation: UInt32 = 0
    private var pending = 0

    init(input: AVAudioFormat) throws {
        guard input.commonFormat == .pcmFormatFloat32, !input.isInterleaved,
              (1...2).contains(input.channelCount), (8000...192_000).contains(input.sampleRate),
              let format = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: CallAudioPort.sampleRate,
                                         channels: 1, interleaved: false),
              let converter = AVAudioConverter(from: input, to: format),
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: 8192)
        else { throw CallAudioIssue.invalidRoute }
        converter.primeMethod = .none
        self.converter = converter
        output = buffer
        frame = UnsafeMutablePointer<Int16>.allocate(capacity: CallAudioPort.frameSamples)
    }

    deinit { frame.deallocate() }

    func convert(_ pcm: AVAudioPCMBuffer, generation: UInt32, frameReady: (UnsafePointer<Int16>) -> Void) {
        guard generation != 0, pcm.format == converter.inputFormat,
              pcm.frameLength > 0, pcm.frameLength <= Self.inputCapacity else { return }
        if generation != self.generation {
            converter.reset()
            pending = 0
            self.generation = generation
        }
        output.frameLength = 0
        let input = Input(pcm)
        var error: NSError?
        let status = converter.convert(to: output, error: &error) { _, inputStatus in
            if input.pending {
                input.pending = false
                inputStatus.pointee = .haveData
                return input.pcm
            }
            inputStatus.pointee = .noDataNow
            return nil
        }
        guard error == nil, status != .error, let samples = output.int16ChannelData?[0]
        else { converter.reset(); pending = 0; return }
        var position = 0
        let count = Int(output.frameLength)
        while position < count {
            let available = min(count - position, CallAudioPort.frameSamples - pending)
            frame.advanced(by: pending).update(from: samples.advanced(by: position), count: available)
            position += available
            pending += available
            if pending == CallAudioPort.frameSamples {
                frameReady(UnsafePointer(frame))
                pending = 0
            }
        }
    }
}

#if os(iOS)
/// Fixed capture staging. The tap makes a bounded copy or drops the quantum;
/// it does not wait for conversion, allocate PCM, or invoke the Rust codec.
private final class CallCaptureTap: @unchecked Sendable {
    private final class Slot: @unchecked Sendable {
        let lock = NSLock()
        let pcm: AVAudioPCMBuffer
        var occupied = false
        init(_ pcm: AVAudioPCMBuffer) { self.pcm = pcm }
    }

    private let port: CallAudioPort
    private let converter: CallCaptureConverter
    private let slots: [Slot]
    private let worker = DispatchQueue(label: "xiaomei.call.microphone", qos: .userInitiated)

    init(format: AVAudioFormat, port: CallAudioPort) throws {
        self.port = port
        converter = try CallCaptureConverter(input: format)
        slots = try (0..<3).map { _ in
            guard let copy = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: CallCaptureConverter.inputCapacity)
            else { throw CallAudioIssue.invalidRoute }
            return Slot(copy)
        }
    }

    func input(_ input: AVAudioPCMBuffer) {
        let generation = port.microphoneGeneration
        guard generation != 0, (1...CallCaptureConverter.inputCapacity).contains(input.frameLength),
              let source = input.floatChannelData else { return }
        for slot in slots {
            guard slot.lock.try() else { continue }
            guard !slot.occupied, slot.pcm.format == input.format, let destination = slot.pcm.floatChannelData
            else { slot.lock.unlock(); continue }
            slot.occupied = true
            slot.pcm.frameLength = input.frameLength
            for channel in 0..<Int(input.format.channelCount) {
                destination[channel].update(from: source[channel], count: Int(input.frameLength))
            }
            slot.lock.unlock()
            worker.async { [self, slot] in
                defer { slot.lock.lock(); slot.occupied = false; slot.lock.unlock() }
                guard port.microphoneGeneration == generation else { return }
                converter.convert(slot.pcm, generation: generation) { samples in
                    _ = port.capture(samples, generation: generation)
                }
            }
            return
        }
    }
}

/// The real call actor will give this owner a duplex port only after joining.
/// The diagnostics screen creates an output-only preview and requests no mic.
@MainActor
final class CallDeviceAudio {
    nonisolated(unsafe) private var engine: AVAudioEngine?
    nonisolated(unsafe) private var port: CallAudioPort?
    nonisolated(unsafe) private var hasTap = false
    nonisolated(unsafe) private var sessionActive = false
    private var capturingVoice = false
    private var lastPlaybackMuted = false
    nonisolated(unsafe) private var routeObserver: NSObjectProtocol?
    nonisolated(unsafe) private var configObserver: NSObjectProtocol?
    private(set) var interrupted = false
    private(set) var paused = false
    private(set) var speakerEnabled = false

    deinit {
        if let routeObserver {
            NotificationCenter.default.removeObserver(routeObserver)
        }
        if let configObserver {
            NotificationCenter.default.removeObserver(configObserver)
        }
        port?.stop()
        if hasTap {
            engine?.inputNode.removeTap(onBus: 0)
        }
        engine?.stop()
        if sessionActive {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }

    // Keep the room and its audio port; drop the old format, tap and converter.
    func pauseForRecovery(interruption: Bool) -> Bool {
        guard let port, port.active, port.mute(true) else { return false }
        interrupted = interrupted || interruption
        paused = true
        detachGraph()
        return true
    }

    func interruptionEnded() { interrupted = false }

    func recover(playbackMuted: Bool) throws {
        guard paused, !interrupted, let port, port.active else { throw CallAudioIssue.unavailable }
        try startDuplex(using: port, playbackMuted: playbackMuted)
        paused = false
        reapplySpeakerRouteIfActive()
    }
    private var playback: CallPlaybackOutput?

    func setSpeakerEnabled(_ enabled: Bool) {
        speakerEnabled = enabled
        reapplySpeakerRouteIfActive(forceReset: !enabled)
    }

    private func reapplySpeakerRouteIfActive(forceReset: Bool = false) {
        guard sessionActive, capturingVoice, !paused, !interrupted else { return }
        if speakerEnabled {
            try? AVAudioSession.sharedInstance().overrideOutputAudioPort(.speaker)
        } else if forceReset {
            try? AVAudioSession.sharedInstance().overrideOutputAudioPort(.none)
        }
    }

    func handleCallKitAudioActivated(playbackMuted: Bool) {
        lastPlaybackMuted = playbackMuted
        guard let activePort = port, activePort.active, !paused, !interrupted else { return }
        if engine?.isRunning == true {
            reapplySpeakerRouteIfActive()
            return
        }
        detachGraph()
        try? startDuplex(using: activePort, playbackMuted: playbackMuted)
    }

    func startPreview() throws {
        let port = try CallAudioPort.preview()
        try start(port, capture: false)
    }

    func startDuplex(using port: CallAudioPort, playbackMuted: Bool = false) throws {
        guard AVAudioApplication.shared.recordPermission == .granted else { throw CallAudioIssue.permission }
        try start(port, capture: true, playbackMuted: playbackMuted)
    }

    func mute(_ muted: Bool) -> Bool { port?.mute(muted) ?? false }

    func mutePlayback(_ muted: Bool) -> Bool {
        guard hasTap, port?.active == true, engine?.isRunning == true, let playback else { return false }
        playback.setMuted(muted)
        return true
    }

    private func start(_ audio: CallAudioPort, capture: Bool, playbackMuted: Bool = false) throws {
        guard engine == nil, audio.active else { throw CallAudioIssue.unavailable }
        lastPlaybackMuted = playbackMuted
        let engine = AVAudioEngine()
        self.engine = engine
        port = audio
        do {
            let session = AVAudioSession.sharedInstance()
            var options: AVAudioSession.CategoryOptions = capture ? [.allowBluetooth, .allowBluetoothA2DP] : []
            if capture && speakerEnabled {
                options.insert(.defaultToSpeaker)
            }
            try session.setCategory(capture ? .playAndRecord : .ambient,
                                    mode: capture ? .voiceChat : .default, options: options)
            try session.setActive(true)
            sessionActive = true
            capturingVoice = capture
            if capture {
                if speakerEnabled {
                    try? session.overrideOutputAudioPort(.speaker)
                }
                if routeObserver == nil {
                    routeObserver = NotificationCenter.default.addObserver(
                        forName: AVAudioSession.routeChangeNotification,
                        object: session,
                        queue: .main
                    ) { [weak self] notification in
                        let raw = notification.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
                        let reason = raw.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:))
                        Task { @MainActor [weak self] in
                            guard let self, reason != .override else { return }
                            self.reapplySpeakerRouteIfActive()
                        }
                    }
                }
                configObserver = NotificationCenter.default.addObserver(
                    forName: .AVAudioEngineConfigurationChange,
                    object: engine,
                    queue: .main
                ) { [weak self, weak engine] _ in
                    Task { @MainActor [weak self, weak engine] in
                        guard let self, let engine, self.engine === engine,
                              self.capturingVoice, !self.paused, !self.interrupted,
                              let activePort = self.port, activePort.active,
                              !engine.isRunning else { return }
                        self.detachGraph()
                        try? self.startDuplex(using: activePort, playbackMuted: self.lastPlaybackMuted)
                    }
                }
            }
            if capture {
                let node = engine.inputNode
                try node.setVoiceProcessingEnabled(true)
                node.isVoiceProcessingInputMuted = false
                let format = node.outputFormat(forBus: 0)
                let tap = try CallCaptureTap(format: format, port: audio)
                node.installTap(onBus: 0, bufferSize: 960, format: format) { buffer, _ in tap.input(buffer) }
                hasTap = true
            }
            playback = try CallAudioGraph.installPlayback(audio, on: engine)
            playback?.setMuted(playbackMuted)
            engine.prepare()
            try engine.start()
            if capture && speakerEnabled {
                try? session.overrideOutputAudioPort(.speaker)
            }
        } catch {
            stop()
            throw error
        }
    }

    func stop() {
        if let routeObserver {
            NotificationCenter.default.removeObserver(routeObserver)
            self.routeObserver = nil
        }
        port?.stop()
        detachGraph()
        port = nil
        interrupted = false
        paused = false
        speakerEnabled = false
        if sessionActive { try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation) }
        sessionActive = false
    }

    private func detachGraph() {
        if let configObserver {
            NotificationCenter.default.removeObserver(configObserver)
            self.configObserver = nil
        }
        if hasTap { engine?.inputNode.removeTap(onBus: 0) }
        engine?.stop()
        engine = nil
        playback = nil
        hasTap = false
        capturingVoice = false
    }
}
#endif
