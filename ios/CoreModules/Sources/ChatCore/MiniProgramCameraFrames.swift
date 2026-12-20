import CoreImage
import Foundation

/// An explicitly requested, foreground-only stream. At most one frame can be
/// waiting on the service queue. The underlying ArrayBuffer belongs to the
/// single JSContext and is cleared when the page or its grant goes away.
final class MiniProgramCameraFrames: @unchecked Sendable {
    struct Size: Equatable, Sendable {
        let width: Int
        let height: Int
        var count: Int { width * height * 4 }
        init?(_ name: String) {
            switch name {
            case "small":
                width = 240
                height = 320
            case "medium":
                width = 360
                height = 480
            case "large":
                width = 480
                height = 640
            default: return nil
            }
        }
    }
    let size: Size
    let id: Int
    let pageId: Int
    private let lock = NSLock()
    private var stopped = false
    private var enqueued = false
    private weak var runtime: MiniProgramServiceRuntime?
    private let deadline: TimeInterval
    var active: Bool { lock.withLock { !stopped && ProcessInfo.processInfo.systemUptime < deadline } }

    init(size: Size, pageId: Int, runtime: MiniProgramServiceRuntime) {
        self.size = size
        self.pageId = pageId
        self.id = Int.random(in: 100_000_000...2_000_000_000)
        self.runtime = runtime
        deadline = ProcessInfo.processInfo.systemUptime + 60
    }

    func offer(_ pixels: Data) {
        guard pixels.count == size.count, let runtime, active,
            lock.withLock({
                guard !stopped, !enqueued else { return false }
                enqueued = true
                return true
            })
        else { return }
        runtime.deliverFrame(self, pixels: pixels) { [weak self] in
            guard let self else { return }
            self.lock.withLock { self.enqueued = false }
        }
    }

    func invalidate() {
        let changed = lock.withLock {
            guard !stopped else { return false }
            stopped = true
            return true
        }
        if changed { runtime?.releaseFrames(id) }
    }

    deinit { invalidate() }

    static func rgba(_ image: CIImage, size: Size, context: CIContext) -> Data? {
        let rect = image.extent
        guard !rect.isEmpty, !rect.isInfinite, rect.width <= 8192, rect.height <= 8192 else { return nil }
        let target = CGRect(x: 0, y: 0, width: size.width, height: size.height)
        let factor = max(target.width / rect.width, target.height / rect.height)
        let fit = image.transformed(by: CGAffineTransform(translationX: -rect.midX, y: -rect.midY))
            .transformed(by: CGAffineTransform(scaleX: factor, y: -factor))
            .transformed(by: CGAffineTransform(translationX: target.midX, y: target.midY))
        var bytes = Data(count: size.count)
        bytes.withUnsafeMutableBytes { raw in
            if let base = raw.baseAddress {
                context.render(
                    fit, toBitmap: base, rowBytes: size.width * 4, bounds: target, format: .RGBA8,
                    colorSpace: CGColorSpaceCreateDeviceRGB())
            }
        }
        return bytes
    }
}

#if os(iOS)
@preconcurrency import AVFoundation

final class MiniProgramCameraSampleSink: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate, @unchecked Sendable {
    private let context = CIContext(options: [.cacheIntermediates: false])
    private let frames: MiniProgramCameraFrames
    private let received: @MainActor @Sendable (Data) -> Void
    private var last: TimeInterval = 0
    private let slot = DispatchSemaphore(value: 1)

    init(_ frames: MiniProgramCameraFrames, received: @escaping @MainActor @Sendable (Data) -> Void) {
        self.frames = frames
        self.received = received
    }

    func captureOutput(
        _ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection
    ) {
        let now = ProcessInfo.processInfo.systemUptime
        guard frames.active, now - last >= 1.0 / 8, let pixel = CMSampleBufferGetImageBuffer(sampleBuffer),
            slot.wait(timeout: .now()) == .success
        else { return }
        last = now
        guard
            let bytes = MiniProgramCameraFrames.rgba(CIImage(cvPixelBuffer: pixel), size: frames.size, context: context)
        else {
            slot.signal()
            return
        }
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer { self.slot.signal() }
            if self.frames.active { self.received(bytes) }
        }
    }
}
#endif
