import Foundation

/// Both the legacy and XWeb bridges support one pusher per page, but they
/// address it by different ids. Do not let a legacy id impersonate a view id.
struct MiniProgramLiveOptions: Equatable, Sendable {
    enum Mode { case idle, preview, broadcasting, paused }
    let xweb: Bool
    let camera: MiniProgramCameraOptions
    let url: String
    let auto: Bool
    let enabled: Bool
    let mic: Bool
    let muted: Bool
    let portrait: Bool
    let mirrored: Bool
    let fps: Int
    let bitrate: Int
    let quality: Int
    let needsStats: Bool
    let needsVolume: Bool
    let minimumBitrate: Int
    let localMirror: String
    let beauty: Int
    let whiteness: Int
    var mirroredPreview: Bool { localMirror == "enable" || (localMirror == "auto" && camera.device == "front") }
    var microphone: Bool { mic && !muted }
    var visible: Bool { enabled && !camera.hidden }
    var key: String { (xweb ? "x:" : "p:") + camera.id }
    var identifier: Any { camera.identifier }

    static func component(_ event: String, _ params: [String: Any]) -> (String, Any)? {
        let xweb = event.contains("XWeb")
        guard let raw = params[xweb ? "viewId" : "livePusherId"],
            let id = MiniProgramCameraOptions.key(["cameraId": raw])
        else { return nil }
        return ((xweb ? "x:" : "p:") + id, raw)
    }

    init?(_ event: String, _ params: [String: Any], previous: Self? = nil) {
        guard let (key, id) = Self.component(event, params), previous == nil || previous?.key == key else { return nil }
        xweb = event.contains("XWeb")
        var input: [String: Any] = ["cameraId": id, "devicePosition": previous?.camera.device ?? "front"]
        for name in ["hide", "enableCamera", "enableMic", "muted", "autopush", "remoteMirror", "needNetStatus", "needAudioVolume"] {
            if let value = params[name] {
                guard let number = value as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() else { return nil }
            }
        }
        for name in ["pushUrl", "orientation", "devicePosition", "localMirror"] where params[name] != nil && !(params[name] is String)
        {
            return nil
        }
        for name in ["fps", "mode", "maxBitrate", "minBitrate", "beauty", "whiteness"] {
            if let value = params[name] {
                guard value is Int, let n = value as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() else {
                    return nil
                }
            }
        }
        if let raw = params["position"] {
            guard let coordinates = raw as? [String: Any] else { return nil }
            for name in ["left", "top", "width", "height"] {
                if let v = coordinates[name] {
                    guard let n = v as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(), n.doubleValue.isFinite else {
                        return nil
                    }
                }
            }
            input["position"] = coordinates
        }
        if let position = params["devicePosition"] { input["devicePosition"] = position }
        if let hidden = params["hide"] { input["hide"] = hidden }
        guard let camera = MiniProgramCameraOptions(input, previous: previous?.camera) else { return nil }
        self.camera = camera
        url = params["pushUrl"] as? String ?? previous?.url ?? ""
        auto = params["autopush"] as? Bool ?? previous?.auto ?? false
        enabled = params["enableCamera"] as? Bool ?? previous?.enabled ?? true
        mic = params["enableMic"] as? Bool ?? previous?.mic ?? true
        muted = params["muted"] as? Bool ?? previous?.muted ?? false
        mirrored = params["remoteMirror"] as? Bool ?? previous?.mirrored ?? false
        needsStats = params["needNetStatus"] as? Bool ?? previous?.needsStats ?? false
        needsVolume = params["needAudioVolume"] as? Bool ?? previous?.needsVolume ?? false
        localMirror = params["localMirror"] as? String ?? previous?.localMirror ?? "auto"
        beauty = params["beauty"] as? Int ?? previous?.beauty ?? 0
        whiteness = params["whiteness"] as? Int ?? previous?.whiteness ?? 0
        let orientation = params["orientation"] as? String ?? (previous?.portrait == false ? "horizontal" : "vertical")
        portrait = orientation == "vertical"
        fps = params["fps"] as? Int ?? previous?.fps ?? 15
        quality = params["mode"] as? Int ?? previous?.quality ?? 6
        let maximum = params["maxBitrate"] as? Int ?? previous.map { $0.bitrate / 1000 } ?? 1000
        let minimum = params["minBitrate"] as? Int ?? previous.map { $0.minimumBitrate / 1000 } ?? 0
        guard (100...5000).contains(maximum), (0...maximum).contains(minimum),
            (0...9).contains(beauty), (0...9).contains(whiteness),
            ["enable", "disable", "auto"].contains(localMirror),
            ["vertical", "horizontal"].contains(orientation), [1, 2, 3, 6, 8, 9].contains(quality),
            (1...30).contains(fps), url.utf8.count <= 4096, params["isVoip"] as? Bool != true
        else { return nil }
        minimumBitrate = minimum * 1000
        bitrate = maximum * 1000
    }

    /// No hidden capture and no implicit restart after stop, pause, background
    /// or an external interruption just because the page sent a layout update.
    func transition(from prior: Self?, mode: Mode, operation: String?) -> Mode? {
        if let op = operation {
            switch op {
            case "stop", "stopPreview": return .idle
            case "pause": return mode == .broadcasting ? .paused : nil
            case "resume": return visible && mode == .paused ? .broadcasting : nil
            case "start": return visible && mode != .broadcasting ? .broadcasting : nil
            case "startPreview": return visible && mode != .broadcasting ? .preview : nil
            case "switchCamera": return visible && (mode == .preview || mode == .broadcasting) ? mode : nil
            default: return nil
            }
        }
        guard visible else { return .idle }
        if auto, !url.isEmpty, prior?.auto != true || prior?.url != url { return .broadcasting }
        if prior == nil || prior?.visible == false { return .preview }
        if mode == .broadcasting, prior?.url != url { return .preview }
        return mode
    }

    // Geometry and event subscriptions do not change the scope of an in-flight grant.
    // Never let the same component ID alone authorize a new destination or source.
    func preservesRequest(_ prior: Self) -> Bool {
        key == prior.key && visible && prior.visible && auto == prior.auto && mic == prior.mic && muted == prior.muted
            && sameCapture(as: prior, mode: .broadcasting)
    }

    static func microphoneLevel(_ raw: Any?) -> Float? {
        guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
            (0...1).contains(number.doubleValue)
        else { return nil }
        return number.floatValue
    }

    func sameCapture(as prior: Self, mode: Mode) -> Bool {
        guard visible, prior.visible, camera.device == prior.camera.device, quality == prior.quality,
            portrait == prior.portrait, mirrored == prior.mirrored, fps == prior.fps
        else { return false }
        return mode == .preview
            || (url == prior.url && microphone == prior.microphone && bitrate == prior.bitrate
                && minimumBitrate == prior.minimumBitrate)
    }

    static func supports(_ name: String) -> Bool {
        [
            "start", "stop", "startPreview", "stopPreview", "pause", "resume", "switchCamera", "snapshot",
            "snapshotView",
            "toggleTorch", "setZoom", "getMaxZoom", "setMICVolume", "applyFilter", "clearFilters",
        ].contains(name)
    }
}

#if os(iOS) && canImport(WebKit)
@preconcurrency import AVFoundation
import CoreImage
import UIKit
import WebKit

private final class LiveCapture: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate,
    AVCaptureAudioDataOutputSampleBufferDelegate, @unchecked Sendable
{
    let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "litetalk.mini.live", qos: .userInitiated)
    private let picture = AVCaptureVideoDataOutput()
    private let sound = AVCaptureAudioDataOutput()
    private var device: AVCaptureDevice?
    private var lastPixel: CVPixelBuffer?
    private let target: MiniProgramPublishTarget?
    private let settings: MiniProgramLiveOptions
    private let notify: @Sendable (MiniProgramLiveChannel.Event) -> Void
    private let display: AVSampleBufferVideoRenderer
    private let effects = MiniProgramLiveEffects()
    private var rendering: MiniProgramLiveOptions
    private var lastDisplayed: CMTime?
    private var channel: MiniProgramLiveChannel?
    private var gain: Float = 1
    private let lock = NSLock()
    private var stopped = false
    private var active: Bool { lock.withLock { !stopped } }

    init?(
        options: MiniProgramLiveOptions, target: MiniProgramPublishTarget?, display: AVSampleBufferVideoRenderer,
        notify: @escaping @Sendable (MiniProgramLiveChannel.Event) -> Void
    ) {
        self.target = target
        self.display = display
        self.notify = notify
        self.settings = options
        self.rendering = options
        if let target {
            guard let network = MiniProgramLiveChannel(target: target, options: options, queue: queue, notify: notify)
            else { return nil }
            channel = network
        } else {
            channel = nil
        }
        super.init()
    }

    private func perform<T: Sendable>(_ block: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { reply in queue.async { reply.resume(returning: block()) } }
    }

    func open(_ options: MiniProgramLiveOptions) async -> CGFloat? {
        await perform { [self] in
            guard active, AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
                let device = AVCaptureDevice.default(
                    .builtInWideAngleCamera, for: .video,
                    position: options.camera.device == "front" ? .front : .back),
                let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input)
            else { return nil }
            self.device = device
            session.addInput(input)
            let quality: AVCaptureSession.Preset
            switch options.quality {
            case 1, 9: quality = .vga640x480
            case 3: quality = .hd1920x1080
            case 8: quality = .cif352x288
            default: quality = .hd1280x720
            }
            guard session.canSetSessionPreset(quality) else { return nil }
            session.sessionPreset = quality
            picture.alwaysDiscardsLateVideoFrames = true
            picture.videoSettings = [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
            ]
            guard session.canAddOutput(picture) else { return nil }
            session.addOutput(picture)
            picture.setSampleBufferDelegate(self, queue: queue)
            guard let connection = picture.connection(with: .video) else { return nil }
            let angle: CGFloat = options.portrait ? 90 : 0
            guard connection.isVideoRotationAngleSupported(angle) else { return nil }
            connection.videoRotationAngle = angle
            if connection.isVideoMirroringSupported {
                connection.automaticallyAdjustsVideoMirroring = false
                connection.isVideoMirrored = options.mirrored
            }
            // Never attach a microphone during preview, including while a user
            // is considering a later publish request.
            if channel != nil, options.microphone {
                guard active, AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
                    let mic = AVCaptureDevice.default(for: .audio), let input = try? AVCaptureDeviceInput(device: mic),
                    session.canAddInput(input)
                else { return nil }
                session.addInput(input)
                guard session.canAddOutput(sound) else { return nil }
                session.addOutput(sound)
                sound.setSampleBufferDelegate(self, queue: queue)
            }
            guard active else { return nil }
            session.startRunning()
            guard session.isRunning, active else { return nil }
            return min(12, device.maxAvailableVideoZoomFactor)
        }
    }

    func publish() {
        queue.async { [weak self] in
            guard let self, self.active else { return }
            self.channel?.start()
        }
    }

    func update(_ options: MiniProgramLiveOptions) {
        queue.async { [weak self] in self?.rendering = options }
    }

    func setFilter(_ filter: MiniProgramLiveFilter?) async -> Bool {
        await perform { [self] in
            guard active, session.isRunning else { return false }
            effects.filter = filter
            // A snapshot taken immediately after the change must not reuse an old frame.
            lastPixel = nil
            return true
        }
    }

    func reconnect() async -> Bool {
        await perform { [self] in
            guard active, session.isRunning, let target,
                let network = MiniProgramLiveChannel(
                    target: target, options: settings, queue: queue, notify: notify)
            else { return false }
            guard
                lock.withLock({
                    guard !stopped else { return false }
                    channel?.cancel()
                    channel = network
                    return true
                })
            else { return false }
            // New handshake/encoder clocks. Never replay a buffered frame.
            if settings.microphone { _ = network.volume(gain) }
            network.start()
            return active
        }
    }

    func volume(_ value: Float) async -> Bool {
        await perform { [self] in
            guard active, session.isRunning, settings.microphone, (0...1).contains(value),
                channel?.volume(value) == true
            else { return false }
            gain = value
            return true
        }
    }

    func captureOutput(
        _ output: AVCaptureOutput, didOutput sample: CMSampleBuffer, from connection: AVCaptureConnection
    ) {
        guard active else { return }
        if output === picture, let source = CMSampleBufferGetImageBuffer(sample) {
            let time = CMSampleBufferGetPresentationTimeStamp(sample)
            guard time.isNumeric else { return }
            if let previous = lastDisplayed, time >= previous,
               (time - previous).seconds < 1 / Double(max(15, settings.fps)) - 0.001 { return }
            guard let pixel = effects.process(source, options: rendering), active else { return }
            if display.requiresFlushToResumeDecoding { display.flush() }
            guard display.status != .failed else { notify(.failed); return }
            if display.isReadyForMoreMediaData {
                guard let frame = MiniProgramLiveEffects.displaySample(for: pixel, timestamp: time) else {
                    notify(.failed)
                    return
                }
                display.enqueue(frame)
                lastDisplayed = time
            } else if lastDisplayed == nil || (time - (lastDisplayed ?? time)).seconds > 1.5 {
                notify(.failed)
                return
            }
            lastPixel = pixel
            channel?.append(sample, image: pixel)
        } else if output === sound {
            channel?.append(sample, image: nil)
        }
    }

    func snapshot(compressed: Bool) async -> Data? {
        await perform { [self] in
            guard active, session.isRunning, let lastPixel else { return nil }
            let image = CIImage(cvPixelBuffer: lastPixel)
            guard let cg = CIContext().createCGImage(image, from: image.extent) else { return nil }
            return UIImage(cgImage: cg).jpegData(compressionQuality: compressed ? 0.62 : 0.95)
        }
    }

    func control(zoom: CGFloat?) async -> Bool {
        await perform { [self] in
            guard active, session.isRunning, let device else { return false }
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                if let zoom {
                    guard zoom.isFinite, (1...min(12, device.maxAvailableVideoZoomFactor)).contains(zoom) else {
                        return false
                    }
                    device.videoZoomFactor = zoom
                } else {
                    guard device.hasTorch, device.isTorchAvailable else { return false }
                    if device.torchMode == .on {
                        device.torchMode = .off
                    } else {
                        try device.setTorchModeOn(level: 0.5)
                    }
                }
                return true
            } catch { return false }
        }
    }

    func stop() {
        let current = lock.withLock { stopped = true; return channel }
        current?.cancel()
        queue.async { [self] in
            picture.setSampleBufferDelegate(nil, queue: nil)
            sound.setSampleBufferDelegate(nil, queue: nil)
            if let device, device.torchMode == .on, (try? device.lockForConfiguration()) != nil {
                device.torchMode = .off
                device.unlockForConfiguration()
            }
            if session.isRunning { session.stopRunning() }
            display.flush()
            lastPixel = nil
            device = nil
        }
    }
}

@MainActor
private final class LivePreview: UIView {
    var detached: (() -> Void)?
    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window == nil { detached?() }
    }
}

@MainActor
final class MiniProgramLivePusher {
    private let preview = LivePreview()
    private let stopButton = UIButton(type: .system)
    private let layer = AVSampleBufferDisplayLayer()
    private var recovery = MiniProgramLiveRecovery()
    private var retry: Task<Void, Never>?
    private let canReconnect: () -> Bool
    private var pipeline: LiveCapture?
    private var ready: CheckedContinuation<Bool, Never>?
    private var scrollObserver: NSKeyValueObservation?
    private var notifications = [NSObjectProtocol]()
    private(set) var maxZoom: CGFloat = 1
    private var closed = false
    private var options: MiniProgramLiveOptions
    private let emit: (String, [String: Any]) -> Void
    private let interrupted: () -> Void
    private let publishing: Bool

    init(
        options: MiniProgramLiveOptions, publishing: Bool, canReconnect: @escaping () -> Bool, emit: @escaping (String, [String: Any]) -> Void,
        interrupted: @escaping () -> Void
    ) {
        self.options = options
        self.publishing = publishing
        self.canReconnect = canReconnect
        self.emit = emit
        self.interrupted = interrupted
    }

    var visible: Bool {
        guard !closed, let scroll = preview.superview as? UIScrollView, let window = preview.window,
            !preview.isHidden, !scroll.isHidden, !window.isHidden,
            window.windowScene?.activationState == .foregroundActive,
            UIApplication.shared.applicationState == .active
        else { return false }
        let safe = window.bounds.inset(by: window.safeAreaInsets)
        let shown = scroll.bounds.intersection(preview.frame).intersection(scroll.convert(safe, from: window))
        guard shown.width >= 100, shown.height >= 48 else { return false }
        // This control belongs to the host, not JS. Keep it reachable when the
        // page is scrolled or resized; shut down if the visible area is lost.
        stopButton.frame = CGRect(
            x: shown.minX - preview.frame.minX + 4, y: shown.minY - preview.frame.minY + 2, width: 92, height: 44)
        return true
    }

    func install(_ scroll: UIScrollView, target: MiniProgramPublishTarget?) async -> Bool {
        guard !closed, pipeline == nil, publishing == (target != nil) else { return false }
        preview.frame = options.camera.frame
        preview.backgroundColor = .black
        preview.clipsToBounds = true
        scroll.addSubview(preview)
        preview.detached = { [weak self] in self?.interrupt(error: false) }
        stopButton.setTitle(publishing ? "停止直播" : "关闭预览", for: .normal)
        stopButton.backgroundColor = publishing ? .systemRed : UIColor.black.withAlphaComponent(0.72)
        stopButton.titleLabel?.font = .boldSystemFont(ofSize: 15)
        stopButton.setTitleColor(.white, for: .normal)
        stopButton.layer.cornerRadius = 10
        stopButton.addAction(UIAction { [weak self] _ in self?.interrupt(error: false) }, for: .touchUpInside)
        layer.videoGravity = .resizeAspectFill
        preview.layer.insertSublayer(layer, at: 0)
        layoutPreview()
        preview.addSubview(stopButton)
        guard visible,
            let capture = LiveCapture(
                options: options, target: target, display: layer.sampleBufferRenderer,
                notify: { [weak self] event in
                    Task { @MainActor in self?.process(event) }
                })
        else {
            close()
            return false
        }
        pipeline = capture
        for name in [
            UIApplication.willResignActiveNotification, AVCaptureSession.wasInterruptedNotification,
            AVCaptureSession.runtimeErrorNotification,
        ] {
            notifications.append(
                NotificationCenter.default.addObserver(
                    forName: name,
                    object: name == UIApplication.willResignActiveNotification ? nil : capture.session, queue: .main
                ) { [weak self] _ in
                    Task { @MainActor in self?.interrupt(error: true) }
                })
        }
        scrollObserver = scroll.observe(\.bounds, options: [.new]) { [weak self] _, _ in
            Task { @MainActor in if let self, !self.visible { self.interrupt(error: false) } }
        }
        guard let zoom = await capture.open(options), visible else {
            close()
            return false
        }
        maxZoom = zoom
        guard publishing else { return true }
        return await withCheckedContinuation { reply in
            ready = reply
            capture.publish()
        }
    }

    private func layoutPreview() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        layer.bounds = preview.bounds
        layer.position = CGPoint(x: preview.bounds.midX, y: preview.bounds.midY)
        layer.setAffineTransform(
            options.mirroredPreview == options.mirrored ? .identity : CGAffineTransform(scaleX: -1, y: 1))
        CATransaction.commit()
    }

    func volume(_ value: Float) async -> Bool {
        guard visible, publishing, let pipeline else { return false }
        return await pipeline.volume(value) && visible
    }

    func setFilter(_ filter: MiniProgramLiveFilter?) async -> Bool {
        guard visible, let pipeline else { return false }
        return await pipeline.setFilter(filter) && visible
    }

    func update(_ value: MiniProgramLiveOptions) -> Bool {
        options = value
        preview.frame = value.camera.frame
        layoutPreview()
        pipeline?.update(value)
        return visible
    }

    func control(zoom: CGFloat?) async -> Bool {
        guard visible, let pipeline else { return false }
        return await pipeline.control(zoom: zoom) && visible
    }

    func snapshot(compressed: Bool) async -> Data? {
        guard visible, let pipeline else { return nil }
        let bytes = await pipeline.snapshot(compressed: compressed)
        return visible ? bytes : nil
    }

    private func process(_ event: MiniProgramLiveChannel.Event) {
        guard visible else {
            interrupt(error: false)
            return
        }
        switch event {
        case .connected: emit("onLivePusherEvent", ["errCode": 1001, "errMsg": "server connected"])
        case .sending:
            recovery.published()
            ready?.resume(returning: true)
            ready = nil
            emit("onLivePusherEvent", ["errCode": 1002, "errMsg": "publishing"])
        case .transportLost:
            guard retry == nil, publishing, ready == nil, canReconnect(), let delay = recovery.nextDelay() else {
                interrupt(error: true)
                return
            }
            emit("onLivePusherEvent", ["errCode": 1101, "errMsg": "reconnecting"])
            retry = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(delay)) } catch { return }
                guard let self, !self.closed else { return }
                self.retry = nil
                guard self.visible, self.canReconnect(), let capture = self.pipeline,
                      await capture.reconnect() else { self.interrupt(error: true); return }
            }
        case .volume(let level):
            if options.needsVolume && options.microphone { emit("onLivePusherAudioVolume", ["volume": level]) }
        case .failed: interrupt(error: true)
        case .status(let info):
            if options.needsStats { emit("onLivePusherNetStatus", ["info": info]) }
        }
    }

    private func interrupt(error: Bool) {
        guard !closed else { return }
        close()
        if error {
            emit("onLivePusherError", ["errCode": -1307, "errMsg": "capture or stream interrupted"])
        }
        interrupted()
    }

    func close() {
        guard !closed else { return }
        closed = true
        pipeline?.stop()
        pipeline = nil
        for token in notifications { NotificationCenter.default.removeObserver(token) }
        notifications.removeAll()
        scrollObserver?.invalidate()
        scrollObserver = nil
        retry?.cancel()
        retry = nil
        layer.removeFromSuperlayer()
        preview.detached = nil
        preview.removeFromSuperview()
        ready?.resume(returning: false)
        ready = nil
    }
}
#endif
