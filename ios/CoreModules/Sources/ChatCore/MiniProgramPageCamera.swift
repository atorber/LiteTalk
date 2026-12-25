import Foundation

#if canImport(Vision) && canImport(WebKit)
import Vision
import ImageIO

/// Restrict the decoder at the source. A normal QR code is not a proprietary
/// mini-program code; a wxCode-only request cannot be fulfilled by Vision.
struct MiniProgramScanRequest: Sendable {
    let cameraOnly: Bool
    let formats: Set<String>
    static let linear: Set<String> = ["CODE_39", "CODE_93", "CODE_128", "CODABAR", "ITF", "EAN_8", "EAN_13", "UPC_E"]
    static let standard = linear.union(["QR_CODE"])

    init?(_ params: [String: Any]) {
        if let flag = params["onlyFromCamera"] {
            guard let value = flag as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID() else { return nil }
        }
        guard params["scanType"] == nil || params["scanType"] is [String] else { return nil }
        cameraOnly = params["onlyFromCamera"] as? Bool ?? false
        let choices = params["scanType"] as? [String] ?? ["qrCode", "barCode"]
        guard (1...16).contains(choices.count) else { return nil }
        var types: Set<String> = []
        for choice in choices {
            switch choice {
            case "qrCode": types.insert("QR_CODE")
            case "barCode": types.formUnion(Self.linear)
            case "datamatrix": types.insert("DATA_MATRIX")
            case "pdf417": types.insert("PDF_417")
            case "wxCode": continue
            default: return nil
            }
        }
        guard !types.isEmpty else { return nil }
        formats = types
    }

    /// Decode only one explicitly selected local image. No network, navigation,
    /// clipboard or automatic actions based on scanned data.
    func decode(_ bytes: Data) -> [MiniProgramScanResult]? {
        guard (1...20 * 1024 * 1024).contains(bytes.count),
              let source = CGImageSourceCreateWithData(bytes as CFData, nil),
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = info[kCGImagePropertyPixelWidth] as? Int, let h = info[kCGImagePropertyPixelHeight] as? Int,
              (1...32_768).contains(w), (1...32_768).contains(h), w * h <= 100_000_000,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: min(3072, max(w, h))
              ] as CFDictionary) else { return nil }
        let mapping: [VNBarcodeSymbology: String] = [
            .qr: "QR_CODE", .microQR: "QR_CODE", .dataMatrix: "DATA_MATRIX", .pdf417: "PDF_417",
            .microPDF417: "PDF_417", .ean8: "EAN_8", .ean13: "EAN_13", .upce: "UPC_E",
            .itf14: "ITF", .i2of5: "ITF", .i2of5Checksum: "ITF", .code39: "CODE_39", .code39Checksum: "CODE_39",
            .code39FullASCII: "CODE_39", .code39FullASCIIChecksum: "CODE_39", .code93: "CODE_93", .code93i: "CODE_93",
            .code128: "CODE_128", .codabar: "CODABAR",
        ]
        let request = VNDetectBarcodesRequest()
        guard let supported = try? request.supportedSymbologies() else { return nil }
        request.symbologies = supported.filter { mapping[$0].map(formats.contains) == true }
        guard !request.symbologies.isEmpty else { return nil }
        do { try VNImageRequestHandler(cgImage: image).perform([request]) } catch { return nil }
        var seen: Set<String> = []
        return (request.results ?? []).prefix(32).compactMap { hit in
            guard let type = mapping[hit.symbology], formats.contains(type), let value = hit.payloadStringValue,
                !value.isEmpty, value.utf8.count <= 16_384
            else { return nil }
            let payload = hit.payloadData ?? Data(value.utf8)
            guard (1...16_384).contains(payload.count), seen.insert(type + ":" + value).inserted else { return nil }
            return MiniProgramScanResult(result: value, scanType: type, payload: payload)
        }
    }
}
#endif

/// A camera belongs to one visible component on one page. Preserve numeric ids:
/// WAWebview compares cameraId and viewId with strict equality.
struct MiniProgramCameraOptions: Equatable {
    let id: String
    let numeric: Bool
    var frame: CGRect
    var hidden: Bool
    var device: String
    var flash: String
    var scan: Bool
    var scanArea: CGRect?
    var frameSize: MiniProgramCameraFrames.Size?

    var identifier: Any {
        if numeric, let value = Int(id) { return value }
        return id
    }

    static func key(_ params: [String: Any]) -> String? {
        guard let value = params["cameraId"] ?? params["viewId"],
              value is String || value is Int, !(value is NSNull) else { return nil }
        if let n = value as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() { return nil }
        let key = "\(value)"
        return key.range(of: "^[a-zA-Z0-9_-]{1,80}$", options: .regularExpression) == nil ? nil : key
    }

    init?(_ params: [String: Any], previous: Self? = nil) {
        guard let id = Self.key(params), previous == nil || previous?.id == id else { return nil }
        self.id = id
        numeric = previous?.numeric ?? ((params["cameraId"] ?? params["viewId"]) is Int)
        device = params["devicePosition"] as? String ?? previous?.device ?? "back"
        flash = params["flash"] as? String ?? previous?.flash ?? "off"
        let mode = params["mode"] as? String ?? (previous?.scan == true ? "scanCode" : "normal")
        guard ["normal", "scanCode"].contains(mode), ["front", "back"].contains(device),
              ["off", "auto", "on", "torch"].contains(flash) else { return nil }
        scan = mode == "scanCode"
        if scan { device = "back" }
        hidden = params["hide"] as? Bool ?? previous?.hidden ?? false
        let p = params["position"] as? [String: Any] ?? [:]
        let old = previous?.frame ?? .zero
        let x = (p["left"] as? NSNumber)?.doubleValue ?? old.origin.x
        let y = (p["top"] as? NSNumber)?.doubleValue ?? old.origin.y
        let w = (p["width"] as? NSNumber)?.doubleValue ?? old.width
        let h = (p["height"] as? NSNumber)?.doubleValue ?? old.height
        guard abs(x) <= 100_000, abs(y) <= 100_000, (0...8192).contains(w), (0...8192).contains(h),
              hidden || (w > 0 && h > 0) else { return nil }
        frame = CGRect(x: x, y: y, width: w, height: h)
        frameSize = previous?.frameSize
        if let requested = params["size"] ?? params["frameSize"] {
            guard let name = requested as? String else { return nil }
            frameSize = MiniProgramCameraFrames.Size(name)
            if !name.isEmpty && frameSize == nil { return nil }
        }
        scanArea = previous?.scanArea
        if scan, let area = params["scanArea"] as? [NSNumber], !area.isEmpty {
            guard area.count == 4, area.allSatisfy({ (0...8192).contains($0.doubleValue) }) else { return nil }
            let rect = CGRect(x: area[0].doubleValue, y: area[1].doubleValue,
                              width: area[2].doubleValue, height: area[3].doubleValue)
            scanArea = rect.intersection(CGRect(origin: .zero, size: frame.size))
            if scanArea?.isEmpty == true && !hidden { return nil }
        }
    }

    func permits(_ action: String) -> Bool {
        guard !hidden else { return false }
        if action == "listenFrameChange" || action == "closeFrameChange" { return !scan && frameSize != nil }
        return action == "setZoom" || (!scan && ["takePhoto","startRecord","stopRecord"].contains(action))
    }
}

#if os(iOS) && canImport(WebKit)
@preconcurrency import AVFoundation
import UIKit
import WebKit

/// The blocking session start/stop and capture-device mutations are serialized.
/// Camera frames require a separate foreground grant, a visible stop control
/// and a bounded JS buffer. A capture result is committed only after the
/// user reviewed the operation and the same page is still foreground.
private final class CameraPipeline: @unchecked Sendable {
    private let queue = DispatchQueue(label: "litetalk.mini.camera", qos: .userInitiated)
    let session = AVCaptureSession()
    let photos = AVCapturePhotoOutput()
    let movies = AVCaptureMovieFileOutput()
    let codes = AVCaptureMetadataOutput()
    private var sink:MiniProgramCameraSampleSink?
    private var frames:AVCaptureVideoDataOutput?
    private var microphone: AVCaptureDeviceInput?
    private var device: AVCaptureDevice?

    private func perform<T: Sendable>(_ body: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { continuation in
            queue.async { continuation.resume(returning: body()) }
        }
    }

    func start(_ options: MiniProgramCameraOptions, delegate: MiniProgramPageCamera) async -> CGFloat? {
        await perform { [self] in
            guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
                  let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video,
                                                       position: options.device == "front" ? .front : .back),
                  let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else { return nil }
            self.device = device
            session.addInput(input)
            if session.canSetSessionPreset(.high) { session.sessionPreset = .high }
            if options.scan {
                guard session.canAddOutput(codes) else { return nil }
                session.addOutput(codes)
                let supported: [AVMetadataObject.ObjectType] = [
                    .qr, .microQR, .aztec, .ean8, .ean13, .code39, .code39Mod43, .code93, .code128, .pdf417,
                    .microPDF417, .dataMatrix, .upce, .codabar, .itf14, .interleaved2of5,
                ]
                codes.metadataObjectTypes = supported.filter(codes.availableMetadataObjectTypes.contains)
                guard !codes.metadataObjectTypes.isEmpty else { return nil }
                codes.setMetadataObjectsDelegate(delegate, queue: .main)
            } else {
                guard session.canAddOutput(photos) else { return nil }
                session.addOutput(photos)
                if session.canAddOutput(movies) { session.addOutput(movies) }
            }
            session.startRunning()
            guard session.isRunning else { return nil }
            return min(12, device.maxAvailableVideoZoomFactor)
        }
    }

    func beginFrames(_ receiver: MiniProgramCameraSampleSink, mirror: Bool) async -> Bool {
        await perform { [self] in
            guard session.isRunning, !movies.isRecording, frames == nil,
                AVCaptureDevice.authorizationStatus(for: .video) == .authorized
            else { return false }
            session.beginConfiguration()
            defer { session.commitConfiguration() }
            // Some devices cannot vend movie and sample outputs simultaneously.
            let replaced = session.outputs.contains(where: { $0 === movies })
            if replaced { session.removeOutput(movies) }
            let output = AVCaptureVideoDataOutput()
            output.alwaysDiscardsLateVideoFrames = true
            guard session.canAddOutput(output) else {
                if replaced, session.canAddOutput(movies) { session.addOutput(movies) }
                return false
            }
            session.addOutput(output)
            guard let c = output.connection(with: .video), c.isVideoRotationAngleSupported(90) else {
                session.removeOutput(output)
                if replaced, session.canAddOutput(movies) { session.addOutput(movies) }
                return false
            }
            c.videoRotationAngle = 90
            if c.isVideoMirroringSupported {
                c.automaticallyAdjustsVideoMirroring = false
                c.isVideoMirrored = mirror
            }
            sink = receiver
            frames = output
            output.setSampleBufferDelegate(receiver, queue: queue)
            return true
        }
    }

    func endFrames() {
        queue.async { [self] in
            guard let frames else { return }
            frames.setSampleBufferDelegate(nil, queue:nil)
            session.beginConfiguration()
            session.removeOutput(frames)
            if session.canAddOutput(movies) { session.addOutput(movies) }
            session.commitConfiguration()
            sink = nil
            self.frames = nil
        }
    }

    func torch(_ enabled: Bool) async -> Bool {
        await perform { [self] in
            guard let device, device.hasTorch else { return !enabled }
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                if enabled { try device.setTorchModeOn(level: 0.5) }
                else { device.torchMode = .off }
                return true
            } catch { return false }
        }
    }

    func zoom(_ value: CGFloat) async -> CGFloat? {
        await perform { [self] in
            guard let device, session.isRunning, value.isFinite else { return nil }
            do {
                try device.lockForConfiguration()
                defer { device.unlockForConfiguration() }
                device.videoZoomFactor = max(1, min(value, 12, device.maxAvailableVideoZoomFactor))
                return device.videoZoomFactor
            } catch { return nil }
        }
    }

    func take(_ flash: String, mirror: Bool, delegate: MiniProgramPageCamera) {
        queue.async { [self] in
            guard session.isRunning, let connection = photos.connection(with: .video) else {
                Task { @MainActor in delegate.didTake(nil) }
                return
            }
            let settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.jpeg])
            let mode: AVCaptureDevice.FlashMode = flash == "on" ? .on : (flash == "auto" ? .auto : .off)
            if photos.supportedFlashModes.contains(mode) { settings.flashMode = mode }
            if connection.isVideoMirroringSupported {
                connection.automaticallyAdjustsVideoMirroring = false
                connection.isVideoMirrored = mirror
            }
            if connection.isVideoRotationAngleSupported(90) { connection.videoRotationAngle = 90 }
            photos.capturePhoto(with: settings, delegate: delegate)
        }
    }

    func startMovie(at url: URL, delegate: MiniProgramPageCamera) {
        queue.async { [self] in
            guard session.isRunning, !movies.isRecording, let video = movies.connection(with: .video),
                  AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
                  let mic = AVCaptureDevice.default(for: .audio),
                  let audio = try? AVCaptureDeviceInput(device: mic), session.canAddInput(audio) else {
                Task { @MainActor in delegate.movieFinished(at: url, success: false) }
                return
            }
            microphone = audio
            session.addInput(audio)
            if video.isVideoRotationAngleSupported(90) { video.videoRotationAngle = 90 }
            movies.maxRecordedDuration = CMTime(seconds: 300, preferredTimescale: 600)
            movies.maxRecordedFileSize = 100 * 1024 * 1024
            movies.startRecording(to: url, recordingDelegate: delegate)
        }
    }

    func endMovie() {
        queue.async { [self] in if movies.isRecording { movies.stopRecording() } }
    }

    func detachMicrophone() {
        queue.async { [self] in
            if let microphone { session.removeInput(microphone); self.microphone = nil }
        }
    }

    func close() {
        queue.async { [self] in
            if movies.isRecording { movies.stopRecording() }
            frames?.setSampleBufferDelegate(nil,queue:nil)
            frames = nil
            sink = nil
            codes.setMetadataObjectsDelegate(nil, queue: nil)
            if session.isRunning { session.stopRunning() }
            for input in session.inputs { session.removeInput(input) }
            for output in session.outputs { session.removeOutput(output) }
            device = nil
            microphone = nil
        }
    }
}

@MainActor
final class MiniProgramPageCamera: NSObject, AVCapturePhotoCaptureDelegate,
    AVCaptureMetadataOutputObjectsDelegate, AVCaptureFileOutputRecordingDelegate {
    private let pipeline = CameraPipeline()
    private let preview = UIView()
    private let files: MiniProgramFileSystem
    private let emit: (String, [String: Any]) -> Void
    private var layer: AVCaptureVideoPreviewLayer?
    private(set) var options: MiniProgramCameraOptions
    private var pendingPhoto: CheckedContinuation<Data?, Never>?
    private var pendingStart: CheckedContinuation<Bool, Never>?
    private var pendingStop: CheckedContinuation<[String: Any]?, Never>?
    private var movieURL: URL?
    private var timeout: Task<Void, Never>?
    private var lastScan: (String, Date)?
    private var observation: NSKeyValueObservation?
    private var running = false
    private var closed = false
    private var maximumZoom: CGFloat = 1
    private var frames: MiniProgramCameraFrames?
    private var frameDeadline: Task<Void,Never>?
    private var stopIndicator: (@MainActor () -> Void)?

    init(options: MiniProgramCameraOptions, files: MiniProgramFileSystem,
         emit: @escaping (String, [String: Any]) -> Void) {
        self.options = options
        self.files = files
        self.emit = emit
    }

    var visible: Bool {
        guard !closed, !options.hidden, let scroll = preview.superview as? UIScrollView,
              preview.window != nil, !preview.isHidden,
              UIApplication.shared.applicationState == .active else { return false }
        let shown = scroll.bounds.intersection(preview.frame)
        return shown.width >= 20 && shown.height >= 20
    }

    func install(_ scroll: UIScrollView) async -> Bool {
        preview.frame = options.frame
        preview.backgroundColor = .black
        preview.clipsToBounds = true
        preview.isUserInteractionEnabled = false
        scroll.addSubview(preview)
        guard visible, let zoom = await pipeline.start(options, delegate: self), visible else {
            close()
            return false
        }
        let layer = AVCaptureVideoPreviewLayer(session: pipeline.session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = preview.bounds
        preview.layer.addSublayer(layer)
        self.layer = layer
        maximumZoom = zoom
        running = true
        guard await update(options), visible else {
            close()
            return false
        }
        observation = scroll.observe(\.contentOffset, options: [.new]) { [weak self] _, _ in
            Task { @MainActor in
                if let self, self.running, !self.visible { self.close() }
            }
        }
        return true
    }

    func initialized() {
        guard running, visible else { return }
        emit("onCameraInitDone", ["cameraId": options.identifier, "maxZoom": maximumZoom])
    }

    func update(_ next: MiniProgramCameraOptions) async -> Bool {
        guard running, !closed, next.device == options.device, next.scan == options.scan else { return false }
        if options.frameSize != next.frameSize { stopFrames() }
        options = next
        preview.frame = next.frame
        layer?.frame = preview.bounds
        if options.scan, let layer {
            let rect = options.scanArea ?? preview.bounds
            pipeline.codes.rectOfInterest = layer.metadataOutputRectConverted(fromLayerRect: rect)
        }
        guard visible else { close(); return false }
        return await pipeline.torch(next.flash == "torch")
    }

    var available: Bool { !closed && running && visible && pipeline.session.isRunning }
    var busy: Bool { movieURL != nil || pendingPhoto != nil || pendingStop != nil || frames != nil }

    var frameVisible: Bool {
        guard available, let scroll = preview.superview as? UIScrollView, let window = preview.window,
            !window.isHidden, !scroll.isHidden, window.windowScene?.activationState == .foregroundActive
        else { return false }
        let usable = scroll.convert(window.bounds.inset(by: window.safeAreaInsets), from: window)
        let rect = scroll.bounds.intersection(usable).intersection(preview.frame)
        return rect.width >= 100 && rect.height >= 64
    }

    func stream(
        _ grant: MiniProgramCameraFrames, valid: @escaping @MainActor () -> Bool,
        stopped: @escaping @MainActor () -> Void
    ) async -> Bool {
        guard !busy, frameVisible, options.frameSize == grant.size, valid() else { return false }
        frames = grant
        stopIndicator = stopped
        let receiver = MiniProgramCameraSampleSink(grant) { [weak self, weak grant] bytes in
            guard let self, let grant, self.frames === grant else { return }
            guard self.frameVisible, grant.active, valid() else { self.stopFrames(); return }
            grant.offer(bytes)
        }
        guard await pipeline.beginFrames(receiver, mirror: options.device == "front"),
            frames === grant, frameVisible, grant.active, valid()
        else {
            if frames === grant { stopFrames() }
            return false
        }
        frameDeadline = Task { @MainActor [weak self] in
            do { try await Task.sleep(for: .seconds(60)) } catch { return }
            self?.stopFrames()
        }
        return true
    }

    func stopFrames() {
        frameDeadline?.cancel()
        frameDeadline = nil
        frames?.invalidate()
        frames = nil
        pipeline.endFrames()
        stopIndicator?()
        stopIndicator = nil
    }

    func close() {
        guard !closed else { return }
        closed = true
        stopFrames()
        timeout?.cancel()
        observation = nil
        preview.removeFromSuperview()
        layer?.removeFromSuperlayer()
        layer = nil
        pipeline.close()
        pendingPhoto?.resume(returning: nil); pendingPhoto = nil
        pendingStart?.resume(returning: false); pendingStart = nil
        pendingStop?.resume(returning: nil); pendingStop = nil
        if let movieURL { try? FileManager.default.removeItem(at: movieURL); self.movieURL = nil }
        if running { emit("onCameraStop", ["cameraId": options.identifier]) }
        running = false
    }

    func operate(_ action: String, params: [String: Any]) async -> [String: Any]? {
        guard available, options.permits(action) else { return nil }
        switch action {
        case "setZoom":
            guard let requested = (params["zoom"] as? NSNumber)?.doubleValue,
                  let zoom = await pipeline.zoom(requested), available else { return nil }
            return ["zoom": zoom]
        case "takePhoto":
            guard !busy else { return nil }
            let mirror = options.device == "front" && (params["selfieMirror"] as? Bool ?? true)
            let bytes: Data? = await withCheckedContinuation { pending in
                pendingPhoto = pending
                armTimeout()
                pipeline.take(options.flash, mirror: mirror, delegate: self)
            }
            guard let bytes, available else { return nil }
            let output = files.makeTempPath(ext: "jpg")
            do { try bytes.write(to: output.fileURL, options: .atomic) } catch { return nil }
            return ["tempImagePath": output.wxPath]
        case "startRecord":
            guard !busy else { return nil }
            let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".mov")
            movieURL = url
            let started = await withCheckedContinuation { pending in
                pendingStart = pending
                armTimeout()
                pipeline.startMovie(at: url, delegate: self)
            }
            return started && available ? [:] : nil
        case "stopRecord":
            guard movieURL != nil, pendingStart == nil, pendingStop == nil else { return nil }
            return await withCheckedContinuation { pending in
                pendingStop = pending
                armTimeout()
                pipeline.endMovie()
            }
        default: return nil
        }
    }

    private func armTimeout() {
        timeout?.cancel()
        timeout = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(12)) } catch { return }
            self?.close()
        }
    }

    fileprivate func didTake(_ data: Data?) {
        guard let pendingPhoto else { return }
        timeout?.cancel()
        self.pendingPhoto = nil
        pendingPhoto.resume(returning: data)
    }

    nonisolated func photoOutput(_ output: AVCapturePhotoOutput,
                                 didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        let image = error == nil ? photo.fileDataRepresentation() : nil
        Task { @MainActor in self.didTake(image) }
    }

    nonisolated func fileOutput(_ output: AVCaptureFileOutput, didStartRecordingTo fileURL: URL,
                                from connections: [AVCaptureConnection]) {
        Task { @MainActor in
            guard self.movieURL == fileURL, let waiter = self.pendingStart else { return }
            self.timeout?.cancel()
            self.pendingStart = nil
            waiter.resume(returning: self.available)
            if !self.available { self.close() }
        }
    }

    nonisolated func fileOutput(_ output: AVCaptureFileOutput, didFinishRecordingTo outputFileURL: URL,
                                from connections: [AVCaptureConnection], error: Error?) {
        let ok = error == nil || (error as NSError?)?.userInfo[AVErrorRecordingSuccessfullyFinishedKey] as? Bool == true
        Task { @MainActor in self.movieFinished(at: outputFileURL, success: ok) }
    }

    fileprivate func movieFinished(at url: URL, success: Bool) {
        guard movieURL == url else { try? FileManager.default.removeItem(at: url); return }
        pipeline.detachMicrophone()
        pendingStart?.resume(returning: false); pendingStart = nil
        timeout?.cancel()
        Task { @MainActor in
            defer { try? FileManager.default.removeItem(at: url) }
            var payload: [String: Any]?
            if success, available {
                let generator = AVAssetImageGenerator(asset: AVURLAsset(url: url))
                generator.appliesPreferredTrackTransform = true
                generator.maximumSize = CGSize(width: 720, height: 720)
                let frame = try? await generator.image(at: .zero).image
                guard available, movieURL == url else { close(); return }
                let movie = files.makeTempPath(ext: "mov")
                if (try? FileManager.default.moveItem(at: url, to: movie.fileURL)) != nil {
                    payload = ["tempVideoPath": movie.wxPath]
                    let thumb = files.makeTempPath(ext: "jpg")
                    if let frame, let bytes = UIImage(cgImage: frame).jpegData(compressionQuality: 0.82),
                       (try? bytes.write(to: thumb.fileURL, options: .atomic)) != nil {
                        payload?["tempThumbPath"] = thumb.wxPath
                    }
                }
            }
            movieURL = nil
            if let waiter = pendingStop {
                pendingStop = nil
                waiter.resume(returning: payload)
            } else if var payload {
                payload["cameraId"] = options.identifier
                emit("onCameraVideoTaken", payload)
            }
        }
    }

    nonisolated func metadataOutput(_ output: AVCaptureMetadataOutput,
                                    didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        guard let code = objects.first as? AVMetadataMachineReadableCodeObject,
            let text = code.stringValue, !text.isEmpty, text.utf8.count <= 16_384
        else { return }
        let format = code.type == .qr || code.type == .microQR ? "qrcode" : "barcode"
        Task { @MainActor in
            guard self.available, self.options.scan else { return }
            if let last = self.lastScan, last.0 == text, Date().timeIntervalSince(last.1) < 1 { return }
            self.lastScan = (text, Date())
            let area = self.options.scanArea ?? self.preview.bounds
            self.emit("onCameraScanCode", ["cameraId": self.options.identifier, "type": format, "result": text,
                  "scanArea": [area.minX, area.minY, area.width, area.height], "charSet": "utf-8",
                  "rawData": Data(text.utf8).base64EncodedString()])
        }
    }
}
#endif
