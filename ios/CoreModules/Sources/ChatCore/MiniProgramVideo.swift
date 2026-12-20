import Foundation

#if canImport(AVFoundation)
import AVFoundation

/// Decode only self-contained local media. The router resolves package and
/// wxfile paths, or downloads an allowlisted HTTPS resource, before this point.
enum MiniProgramVideo {
    enum Failure: Error { case invalid, unsupported, export, cancelled }

    struct Compression: Sendable {
        let quality: String
        let fps: Int?
        let bitrate: Int?
        let resolution: Double?

        init?(_ params: [String: Any]) {
            quality = params["quality"] as? String ?? "medium"
            guard ["low", "medium", "high"].contains(quality) else { return nil }
            fps = params["fps"] as? Int
            bitrate = params["bitrate"] as? Int
            resolution = params["resolution"] as? Double
            guard params["quality"] == nil || params["quality"] is String,
                params["fps"] == nil || (1...120).contains(fps ?? 0),
                params["bitrate"] == nil || (1...100_000).contains(bitrate ?? 0),
                params["resolution"] == nil || ((resolution ?? 0) > 0 && (resolution ?? 2) <= 1)
            else { return nil }
        }

        func dimensions(width: Int, height: Int) throws -> (Int, Int) {
            let longest: Double = quality == "high" ? 1920 : quality == "low" ? 640 : 1280
            let ratio = resolution ?? min(1, longest / Double(max(width, height)))
            let w = Int(Double(width) * ratio) / 2 * 2
            let h = Int(Double(height) * ratio) / 2 * 2
            guard (16...4096).contains(w), (16...4096).contains(h), w * h <= 4096 * 2160
            else { throw Failure.invalid }
            return (w, h)
        }

        func bitsPerSecond(width: Int, height: Int, fps: Int) -> Int {
            if let bitrate { return bitrate * 1000 }
            let bitsPerPixel = quality == "high" ? 0.15 : quality == "low" ? 0.055 : 0.095
            return max(64_000, min(25_000_000, Int(Double(width * height * fps) * bitsPerPixel)))
        }
    }

    struct Info: Sendable {
        let width: Int
        let height: Int
        let orientation: String
        let type: String
        let duration: Double
        let size: Int
        let fps: Double
        let bitrate: Double
        var values: [String: Any] {
            [
                "width": width, "height": height, "orientation": orientation, "type": type, "duration": duration,
                "size": Double(size) / 1024, "fps": fps, "bitrate": bitrate,
            ]
        }
    }

    static func orientation(_ t: CGAffineTransform) -> String {
        let mirrored = t.a * t.d - t.b * t.c < 0
        let name: String
        if abs(t.b) > abs(t.a) {
            name = t.b > 0 ? "right" : "left"
        } else {
            name = (t.a < 0) != mirrored ? "down" : "up"
        }
        return mirrored ? name + "-mirrored" : name
    }

    static func container(_ data: Data) -> String? {
        guard (12...100 * 1024 * 1024).contains(data.count),
            data.dropFirst(4).prefix(4).elementsEqual("ftyp".utf8)
        else { return nil }
        let brand = String(decoding: data.dropFirst(8).prefix(4), as: UTF8.self)
        if brand == "qt  " { return "mov" }
        if brand == "M4V " { return "m4v" }
        if brand.hasPrefix("iso") || brand.hasPrefix("mp4") || ["avc1", "hvc1", "MSNV", "dash"].contains(brand) {
            return "mp4"
        }
        return nil
    }

    static func asset(_ url: URL) -> AVURLAsset {
        AVURLAsset(
            url: url,
            options: [
                AVURLAssetReferenceRestrictionsKey: NSNumber(value: AVAssetReferenceRestrictions.forbidAll.rawValue),
                AVURLAssetPreferPreciseDurationAndTimingKey: true,
            ])
    }

    private static func inspect(_ asset: AVURLAsset, size: Int, type: String) async throws -> (Info, AVAssetTrack) {
        guard let track = try await asset.loadTracks(withMediaType: .video).first else { throw Failure.invalid }
        let duration = try await asset.load(.duration).seconds
        let (natural, transform, fps, bps) = try await track.load(
            .naturalSize, .preferredTransform, .nominalFrameRate, .estimatedDataRate)
        let rect = CGRect(origin: .zero, size: natural).applying(transform).standardized
        guard duration.isFinite, duration > 0, fps.isFinite, bps.isFinite,
            (1...32768).contains(rect.width), (1...32768).contains(rect.height)
        else { throw Failure.invalid }
        let info = Info(
            width: Int(rect.width.rounded()), height: Int(rect.height.rounded()), orientation: orientation(transform),
            type: type, duration: duration, size: size, fps: Double(max(0, fps)), bitrate: Double(max(0, bps)) / 1000)
        return (info, track)
    }

    struct Result: Sendable {
        let info: Info
        let file: String?
    }

    static func process(_ data: Data, compression: Compression?, files: MiniProgramFileSystem) async throws -> Result {
        guard let type = container(data) else { throw Failure.invalid }
        try Task.checkCancellation()
        // Private staging keeps a partially written export out of the Mini Program's filesystem.
        let fm = FileManager.default
        let stage = fm.temporaryDirectory.appendingPathComponent("ltvideo-" + UUID().uuidString, isDirectory: true)
        try fm.createDirectory(at: stage, withIntermediateDirectories: false)
        defer { try? fm.removeItem(at: stage) }
        let src = stage.appendingPathComponent("video." + type)
        try data.write(to: src, options: .withoutOverwriting)
        let input = asset(src)
        let (info, video) = try await inspect(input, size: data.count, type: type)
        try Task.checkCancellation()
        guard let compression else { return Result(info: info, file: nil) }
        guard info.duration <= 1800, info.width <= 8192, info.height <= 8192 else { throw Failure.unsupported }
        let destination = stage.appendingPathComponent("output.mp4")
        let job = try await Transcoder(
            asset: input, video: video, info: info, options: compression, output: destination)
        try await job.run()
        try Task.checkCancellation()
        guard let size = try destination.resourceValues(forKeys: [.fileSizeKey]).fileSize,
            (1...MiniProgramFileSystem.maxFileSize).contains(size)
        else { throw Failure.export }
        let (result, _) = try await inspect(asset(destination), size: size, type: "mp4")
        guard abs(result.duration - info.duration) <= max(0.5, 2 / max(result.fps, 1)) else { throw Failure.export }
        try Task.checkCancellation()
        let path = try files.publishDownload(destination, path: nil, ext: "mp4").path
        return Result(info: result, file: path)
    }

    // Input/output callbacks, cancellation and completion are serialized. Never
    // publish an unfinished file; never retry an export after cancellation.
    private final class Transcoder: @unchecked Sendable {
        let queue = DispatchQueue(label: "dev.litetalk.miniprogram.video", qos: .userInitiated)
        let reader: AVAssetReader
        let writer: AVAssetWriter
        var streams: [(AVAssetReaderOutput, AVAssetWriterInput)] = []
        var remaining = Set<Int>()
        var pending: CheckedContinuation<Void, Error>?
        var cancelled = false

        init(asset: AVURLAsset, video: AVAssetTrack, info: Info, options: Compression, output: URL) async throws {
            reader = try AVAssetReader(asset: asset)
            writer = try AVAssetWriter(outputURL: output, fileType: .mp4)
            writer.shouldOptimizeForNetworkUse = true
            let (w, h) = try options.dimensions(width: info.width, height: info.height)
            let fps = options.fps ?? max(1, Int(min(60, info.fps > 0 ? info.fps : 30).rounded()))
            let rate = options.bitsPerSecond(width: w, height: h, fps: fps)
            guard (Double(rate) + 128_000) * info.duration / 8 <= Double(MiniProgramFileSystem.maxFileSize)
            else { throw Failure.unsupported }
            let settings: [String: Any] = [
                AVVideoCodecKey: AVVideoCodecType.h264, AVVideoWidthKey: w, AVVideoHeightKey: h,
                AVVideoCompressionPropertiesKey: [
                    AVVideoAverageBitRateKey: rate,
                    AVVideoExpectedSourceFrameRateKey: fps,
                ],
            ]
            let duration = try await asset.load(.duration)
            let (natural, t) = try await video.load(.naturalSize, .preferredTransform)
            let rect = CGRect(origin: .zero, size: natural).applying(t).standardized
            let transform = t.concatenating(.init(translationX: -rect.minX, y: -rect.minY))
                .concatenating(.init(scaleX: CGFloat(w) / rect.width, y: CGFloat(h) / rect.height))
            let layer = AVMutableVideoCompositionLayerInstruction(assetTrack: video)
            layer.setTransform(transform, at: .zero)
            let instruction = AVMutableVideoCompositionInstruction()
            instruction.timeRange = CMTimeRange(start: .zero, duration: duration)
            instruction.layerInstructions = [layer]
            let composition = AVMutableVideoComposition()
            composition.instructions = [instruction]
            composition.renderSize = CGSize(width: w, height: h)
            composition.frameDuration = CMTime(value: 1, timescale: CMTimeScale(fps))
            let source = AVAssetReaderVideoCompositionOutput(
                videoTracks: [video],
                videoSettings: [
                    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
                ])
            source.videoComposition = composition
            try add(source, AVAssetWriterInput(mediaType: .video, outputSettings: settings))

            if let track = try await asset.loadTracks(withMediaType: .audio).first {
                let pcm = AVAssetReaderTrackOutput(track: track, outputSettings: [AVFormatIDKey: kAudioFormatLinearPCM])
                let audio = AVAssetWriterInput(
                    mediaType: .audio,
                    outputSettings: [
                        AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44100, AVNumberOfChannelsKey: 2,
                        AVEncoderBitRateKey: 128000,
                    ])
                try add(pcm, audio)
            }
        }

        private func add(_ source: AVAssetReaderOutput, _ input: AVAssetWriterInput) throws {
            guard reader.canAdd(source), writer.canAdd(input) else { throw Failure.unsupported }
            reader.add(source)
            writer.add(input)
            remaining.insert(streams.count)
            streams.append((source, input))
        }

        func run() async throws {
            try await withTaskCancellationHandler(
                operation: {
                    try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                        queue.async { [self] in
                            self.pending = continuation
                            guard !self.cancelled, self.writer.startWriting(), self.reader.startReading() else {
                                self.finish(.export)
                                return
                            }
                            self.writer.startSession(atSourceTime: .zero)
                            for i in self.streams.indices {
                                self.streams[i].1.requestMediaDataWhenReady(on: self.queue) { [weak self] in
                                    self?.copy(i)
                                }
                            }
                            self.queue.asyncAfter(deadline: .now() + 300) { [weak self] in self?.finish(.export) }
                        }
                    }
                },
                onCancel: {
                    self.queue.async {
                        self.cancelled = true
                        self.finish(.cancelled)
                    }
                })
        }

        private func copy(_ i: Int) {
            guard pending != nil, remaining.contains(i) else { return }
            let (source, input) = streams[i]
            while input.isReadyForMoreMediaData {
                guard let sample = source.copyNextSampleBuffer() else {
                    if reader.status == .failed || reader.status == .cancelled {
                        finish(.export)
                        return
                    }
                    input.markAsFinished()
                    remaining.remove(i)
                    if remaining.isEmpty {
                        writer.finishWriting { [weak self] in
                            self?.queue.async { [weak self] in
                                guard let self else { return }
                                self.finish(
                                    self.writer.status == .completed && self.reader.status == .completed ? nil : .export
                                )
                            }
                        }
                    }
                    return
                }
                guard input.append(sample) else {
                    finish(.export)
                    return
                }
            }
            if writer.status == .failed { finish(.export) }
        }

        private func finish(_ error: Failure?) {
            guard let continuation = pending else { return }
            pending = nil
            if let error {
                if reader.status == .reading { reader.cancelReading() }
                if writer.status == .writing { writer.cancelWriting() }
                continuation.resume(throwing: error)
            } else {
                continuation.resume()
            }
        }
    }
}
#endif
