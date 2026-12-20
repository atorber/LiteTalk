#if canImport(AVFoundation) && canImport(VideoToolbox) && canImport(Network)
@preconcurrency import AVFoundation
import Foundation
import Network

/// Estimate congestion in seconds of encoded video, not in camera frames.
/// Back off on pressure; wait for two clean reporting windows before raising.
struct MiniProgramLiveBitrate {
    let minimum: Int
    let maximum: Int
    private(set) var current: Int
    private var clearWindows = 0

    init(_ options: MiniProgramLiveOptions) {
        minimum = max(100_000, options.minimumBitrate)
        maximum = options.bitrate
        current = maximum
    }

    mutating func update(backlog: Int, dropped: Bool, apply: (Int) -> Bool) {
        let next: Int
        if dropped || backlog > current / 16 {
            clearWindows = 0
            next = max(minimum, current * 3 / 4)
        } else if backlog < current / 80 && current < maximum {
            clearWindows += 1
            guard clearWindows >= 2 else { return }
            clearWindows = 0
            next = min(maximum, current + max(32_000, current / 8))
        } else {
            clearWindows = 0
            return
        }
        if next != current && apply(next) { current = next }
    }
}

struct MiniProgramLiveRecovery {
    private var started = false
    private var remaining = 2
    mutating func published() { started = true }
    mutating func nextDelay() -> Int? {
        guard started, remaining > 0 else { return nil }
        remaining -= 1
        return remaining == 1 ? 1 : 3
    }
}

/// Serialized with the capture sample delegates. An explicit cancellation
/// closes the socket immediately; late encoder and network callbacks cannot
/// send another frame, resume a new generation or complete a second time.
final class MiniProgramLiveChannel: @unchecked Sendable {
    enum Event: Sendable {
        case connected, sending, failed, transportLost
        case volume(Int)
        case status([String: Int])
    }
    private let connection: NWConnection
    private let wire: MiniProgramRTMP
    private let options: MiniProgramLiveOptions
    private let queue: DispatchQueue
    private let notify: @Sendable (Event) -> Void
    private let lock = NSLock()
    private var cancelled = false
    private var active: Bool { lock.withLock { !cancelled } }
    private var video: MiniProgramLiveVideoEncoder?
    private var audio: MiniProgramLiveAudioEncoder?
    private var control: MiniProgramLiveBitrate
    private var dropped = false
    private var micGain: Float = 1
    private var volumeTime: TimeInterval = 0
    private var peak = 0
    private var pending = 0, queued = 0, encoding = 0
    private var videoHeader = false, audioHeader = false, sending = false
    private enum Delivery: Sendable { case control, video, audio }
    private var videoSent = false, audioSent = false
    private var origin: CMTime?
    private var lastFrame: UInt32?
    private var lastVideo: TimeInterval = 0, lastAudio: TimeInterval = 0
    private var started: TimeInterval = 0, lastReport: TimeInterval = 0, lastSent: TimeInterval = 0
    private var frames = 0, pictureBytes = 0, audioBytes = 0, sentBytes = 0
    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    init?(
        target: MiniProgramPublishTarget, options: MiniProgramLiveOptions, queue: DispatchQueue,
        notify: @escaping @Sendable (Event) -> Void
    ) {
        guard let port = NWEndpoint.Port(rawValue: UInt16(target.port)) else { return nil }
        connection = NWConnection(host: NWEndpoint.Host(target.host), port: port, using: .tls)
        wire = MiniProgramRTMP(target)
        self.options = options
        self.control = MiniProgramLiveBitrate(options)
        self.queue = queue
        self.notify = notify
    }

    deinit { connection.forceCancel() }

    func start() {
        guard active, started == 0 else { return }
        started = now
        connection.stateUpdateHandler = { [weak self] state in
            guard let self, self.active else { return }
            switch state {
            case .ready:
                self.write(self.wire.hello())
                self.read()
            case .failed(let error): self.transportError(error)
            case .cancelled: self.terminate(error: true)
            default: break
            }
        }
        connection.start(queue: queue)
        tick()
    }

    func cancel() { terminate(error: false) }

    // TLS, DNS, server rejection and clean close are not transient grants.
    private func transportError(_ error: NWError) {
        if case .posix(let reason) = error,
           [.ENETDOWN, .ENETUNREACH, .EHOSTUNREACH, .ETIMEDOUT, .ECONNRESET, .EPIPE].contains(reason) {
            terminate(error: true, transient: true)
        } else {
            terminate(error: true)
        }
    }

    func volume(_ gain: Float) -> Bool {
        guard options.microphone, active, (0...1).contains(gain) else { return false }
        micGain = gain
        peak = 0
        return true
    }

    private func terminate(error: Bool, transient: Bool = false) {
        let changed = lock.withLock {
            guard !cancelled else { return false }
            cancelled = true
            return true
        }
        if changed {
            connection.forceCancel()
            if error { notify(transient ? .transportLost : .failed) }
        }
    }

    private func read() {
        guard active else { return }
        connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, done, error in
            guard let self, self.active else { return }
            if let error { self.transportError(error); return }
            guard !done, let data, !data.isEmpty else {
                self.terminate(error: true)
                return
            }
            let prior = self.wire.phase
            do {
                for message in try self.wire.receive(data) { self.write(message) }
                if prior != .live, self.wire.phase == .live, self.active { self.notify(.connected) }
                self.read()
            } catch { self.terminate(error: true) }
        }
    }

    private func write(_ bytes: Data, delivery: Delivery = .control) {
        guard active else { return }
        guard !bytes.isEmpty, pending < 256, queued + bytes.count <= 2 * 1024 * 1024 else {
            terminate(error: true)
            return
        }
        let count = bytes.count
        queued += count
        pending += 1
        connection.send(
            content: bytes,
            completion: .contentProcessed { [weak self] error in
                guard let self, self.active else { return }
                self.pending -= 1
                self.queued -= count
                if let error {
                    self.transportError(error)
                    return
                }
                self.lastSent = self.now
                self.sentBytes += count
                switch delivery {
                case .control: return
                case .video: self.videoSent = true
                case .audio: self.audioSent = true
                }
                self.ready()
            })
    }

    private func tick() {
        guard active else { return }
        let time = now
        if sending {
            guard time - lastSent < 6 else { terminate(error: true, transient: true); return }
            guard time - lastVideo < 6, !options.microphone || time - lastAudio < 6 else {
                terminate(error: true)
                return
            }
            let delta = time - lastReport
            if delta >= 2, let video {
                control.update(backlog: queued, dropped: dropped, apply: video.setBitrate)
                dropped = false
                func speed(_ count: Int) -> Int { Int(Double(count) * 8 / (1000 * delta)) }
                notify(
                    .status([
                        "VIDEO_WIDTH": video.width, "VIDEO_HEIGHT": video.height,
                        "VIDEO_FPS": Int(Double(frames) / delta),
                        "VIDEO_BITRATE": speed(pictureBytes), "AUDIO_BITRATE": speed(audioBytes),
                        "NET_SPEED": speed(sentBytes), "VIDEO_CACHE": queued, "VIDEO_TARGET_BITRATE": control.current / 1000,
                    ]))
                frames = 0
                pictureBytes = 0
                audioBytes = 0
                sentBytes = 0
                lastReport = time
            }
        } else if time - started >= 12 {
            terminate(error: true)
            return
        }
        queue.asyncAfter(deadline: .now() + 1) { [weak self] in self?.tick() }
    }

    private func ready() {
        // NetStream.Publish.Start alone is not enough: wait for transport
        // completion of an encoded frame from every source the user selected.
        guard active, !sending, videoSent, !options.microphone || audioSent else { return }
        sending = true
        lastReport = now
        notify(.sending)
    }

    private func packet(_ video: Bool, _ stamp: UInt32, _ body: Data, frame: Bool = false) throws {
        try write(
            wire.media(video: video, ms: stamp, body: body), delivery: frame ? (video ? .video : .audio) : .control)
        if video { pictureBytes += body.count } else { audioBytes += body.count }
    }

    /// The camera and microphone share AVCaptureSession's presentation clock.
    /// Start the stream on a keyframe, never on preview samples collected before
    /// the server confirms this particular NetStream.Publish request.
    func append(_ sample: CMSampleBuffer, image: CVImageBuffer?) {
        guard active, wire.phase == .live, CMSampleBufferDataIsReady(sample) else { return }
        let pts = CMSampleBufferGetPresentationTimeStamp(sample)
        guard pts.isNumeric else { return }
        if image != nil, origin == nil { origin = pts }
        guard let origin else { return }
        let delta = CMTimeConvertScale(pts - origin, timescale: 1000, method: .roundHalfAwayFromZero)
        guard delta.isNumeric, delta.value >= 0 else { return }
        guard let ms = UInt32(exactly: delta.value) else {
            terminate(error: true)
            return
        }
        if let image {
            if let lastFrame, Int(ms) - Int(lastFrame) < 1000 / options.fps - 1 { return }
            // Skip *before* H.264 encoding to preserve reference chains.
            guard encoding < 3, queued < max(192 * 1024, control.current / 5) else { dropped = true; return }
            if video == nil {
                video = MiniProgramLiveVideoEncoder(
                    width: CVPixelBufferGetWidth(image), height: CVPixelBufferGetHeight(image),
                    fps: options.fps, bitrate: options.bitrate)
            }
            encoding += 1
            lastFrame = ms
            guard let video,
                video.encode(
                    image, at: ms,
                    output: { [weak self] frame in
                        self?.queue.async { [weak self] in self?.encoded(frame, at: ms) }
                    })
            else {
                terminate(error: true)
                return
            }
        } else if options.microphone, videoHeader {
            guard let pcm = MiniProgramLiveAudioEncoder.pcm(sample),
                  let level = MiniProgramLiveAudioEncoder.apply(gain: micGain, to: pcm) else {
                terminate(error: true)
                return
            }
            peak = max(peak, level)
            if sending && now - volumeTime >= 0.2 {
                volumeTime = now
                notify(.volume(peak))
                peak = 0
            }
            if audio == nil { audio = MiniProgramLiveAudioEncoder(input: pcm.format, start: ms) }
            guard let audio else {
                terminate(error: true)
                return
            }
            do {
                for (stamp, bytes) in try audio.encode(pcm) {
                    guard abs(Int(stamp) - Int(ms)) < 1500 else {
                        terminate(error: true)
                        return
                    }
                    if !audioHeader {
                        try packet(false, stamp, audio.header)
                        audioHeader = true
                    }
                    try packet(false, stamp, bytes, frame: true)
                    lastAudio = now
                }
            } catch { terminate(error: true) }
        }
    }

    private func encoded(_ frame: MiniProgramLiveVideoEncoder.Frame?, at stamp: UInt32) {
        encoding -= 1
        guard active, let frame else { return }
        do {
            if let header = frame.header {
                try packet(true, stamp, header)
                videoHeader = true
            }
            guard videoHeader else { return }
            try packet(true, stamp, frame.payload, frame: true)
            lastVideo = now
            frames += 1
        } catch { terminate(error: true) }
    }
}
#endif
