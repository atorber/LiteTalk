#if canImport(VideoToolbox) && canImport(AVFoundation)
@preconcurrency import AVFoundation
import Foundation
import VideoToolbox
import CoreImage

/// A small reusable pool keeps the memory cost bounded even if the encoder
/// or preview stalls. Both surfaces and approved snapshots use the same image.
final class MiniProgramLiveEffects {
    private let context = CIContext(options: [.cacheIntermediates: false])
    private var pool: CVPixelBufferPool?
    private var size: (Int, Int)?
    private let color = CGColorSpaceCreateDeviceRGB()
    var filter: MiniProgramLiveFilter?

    func process(_ source: CVPixelBuffer, options: MiniProgramLiveOptions) -> CVPixelBuffer? {
        guard options.beauty != 0 || options.whiteness != 0 || filter != nil else { return source }
        let width = CVPixelBufferGetWidth(source), height = CVPixelBufferGetHeight(source)
        guard (16...1920).contains(width), (16...1920).contains(height) else { return nil }
        if pool == nil || size?.0 != width || size?.1 != height {
            let attributes: [String: Any] = [
                kCVPixelBufferWidthKey as String: width, kCVPixelBufferHeightKey as String: height,
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any],
            ]
            guard CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool) == kCVReturnSuccess
            else { return nil }
            size = (width, height)
        }
        let limit = [kCVPixelBufferPoolAllocationThresholdKey as String: 7]
        var target: CVPixelBuffer?
        guard let pool,
            CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(nil, pool, limit as CFDictionary, &target)
                == kCVReturnSuccess, let target
        else { return nil }
        var image = CIImage(cvPixelBuffer: source)
        let extent = image.extent
        if options.beauty > 0 {
            image = image.clampedToExtent().applyingFilter(
                "CINoiseReduction",
                parameters: [
                    "inputNoiseLevel": 0.01 * Double(options.beauty), "inputSharpness": 0.25,
                ]
            ).cropped(to: extent)
        }
        if options.whiteness > 0 {
            image = image.applyingFilter(
                "CIColorControls",
                parameters: [
                    kCIInputBrightnessKey: 0.018 * Double(options.whiteness)
                ])
        }
        if let filter {
            guard let cs = CGColorSpace(name: CGColorSpace.sRGB),
                let effect = CIFilter(
                    name: "CIColorCubeWithColorSpace",
                    parameters: [
                        kCIInputImageKey: image, "inputCubeDimension": filter.dimension, "inputCubeData": filter.cube,
                        "inputColorSpace": cs,
                    ]), let result = effect.outputImage
            else { return nil }
            image = result.cropped(to: extent)
        }
        context.render(image, to: target, bounds: extent, colorSpace: color)
        return target
    }

    static func displaySample(for pixel: CVPixelBuffer, timestamp: CMTime) -> CMSampleBuffer? {
        var description: CMVideoFormatDescription?
        guard
            CMVideoFormatDescriptionCreateForImageBuffer(
                allocator: nil, imageBuffer: pixel,
                formatDescriptionOut: &description) == noErr, let description
        else { return nil }
        var sample: CMSampleBuffer?
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: timestamp, decodeTimeStamp: .invalid)
        guard
            CMSampleBufferCreateReadyWithImageBuffer(
                allocator: nil, imageBuffer: pixel,
                formatDescription: description, sampleTiming: &timing, sampleBufferOut: &sample) == noErr,
            let sample,
            let fields = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true)
                as? [NSMutableDictionary],
            let first = fields.first
        else { return nil }
        first[kCMSampleAttachmentKey_DisplayImmediately] = true
        return sample
    }
}

/// H.264 in length-prefixed AVC format and AAC-LC access units. No intermediate
/// recordings, microphones or video devices are opened by the encoders.
final class MiniProgramLiveVideoEncoder {
    struct Frame: Sendable {
        let header: Data?
        let payload: Data
    }
    private let session: VTCompressionSession
    private let duration: CMTime
    let width: Int
    let height: Int

    init?(width: Int, height: Int, fps: Int, bitrate: Int) {
        guard (16...1920).contains(width), (16...1920).contains(height),
            width.isMultiple(of: 2), height.isMultiple(of: 2), (1...30).contains(fps),
            (100_000...5_000_000).contains(bitrate)
        else { return nil }
        var encoder: VTCompressionSession?
        guard
            VTCompressionSessionCreate(
                allocator: nil, width: Int32(width), height: Int32(height),
                codecType: kCMVideoCodecType_H264, encoderSpecification: nil, imageBufferAttributes: nil,
                compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &encoder)
                == noErr,
            let encoder
        else { return nil }
        let settings: [String: Any] = [
            kVTCompressionPropertyKey_RealTime as String: true,
            kVTCompressionPropertyKey_AllowFrameReordering as String: false,
            kVTCompressionPropertyKey_ProfileLevel as String: kVTProfileLevel_H264_Baseline_AutoLevel,
            kVTCompressionPropertyKey_AverageBitRate as String: bitrate,
            kVTCompressionPropertyKey_ExpectedFrameRate as String: fps,
            kVTCompressionPropertyKey_MaxKeyFrameInterval as String: fps * 2,
        ]
        guard VTSessionSetProperties(encoder, propertyDictionary: settings as CFDictionary) == noErr,
            VTCompressionSessionPrepareToEncodeFrames(encoder) == noErr
        else {
            VTCompressionSessionInvalidate(encoder)
            return nil
        }
        self.width = width
        self.height = height
        duration = CMTime(value: 1, timescale: Int32(fps))
        session = encoder
    }

    deinit { VTCompressionSessionInvalidate(session) }

    func setBitrate(_ bitrate: Int) -> Bool {
        guard (100_000...5_000_000).contains(bitrate) else { return false }
        return VTSessionSetProperty(
            session, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: bitrate)) == noErr
    }

    func encode(_ pixel: CVPixelBuffer, at ms: UInt32, output: @escaping @Sendable (Frame?) -> Void) -> Bool {
        guard CVPixelBufferGetWidth(pixel) == width, CVPixelBufferGetHeight(pixel) == height else { return false }
        return VTCompressionSessionEncodeFrame(
            session, imageBuffer: pixel,
            presentationTimeStamp: CMTime(value: Int64(ms), timescale: 1000), duration: duration,
            frameProperties: nil, infoFlagsOut: nil
        ) { status, flags, sample in
            guard status == noErr, !flags.contains(.frameDropped), let sample else {
                output(nil)
                return
            }
            output(Self.frame(sample))
        } == noErr
    }

    private static func frame(_ sample: CMSampleBuffer) -> Frame? {
        guard let format = CMSampleBufferGetFormatDescription(sample),
            CMFormatDescriptionGetMediaSubType(format) == kCMVideoCodecType_H264,
            let block = CMSampleBufferGetDataBuffer(sample)
        else { return nil }
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false) as? [[String: Any]]
        let key = attachments?.first?[kCMSampleAttachmentKey_NotSync as String] as? Bool != true
        var header: Data?
        if key {
            guard
                let atoms = CMFormatDescriptionGetExtension(
                    format,
                    extensionKey: kCMFormatDescriptionExtension_SampleDescriptionExtensionAtoms) as? [String: Any],
                let avc = atoms["avcC"] as? Data, (7...65535).contains(avc.count), avc.first == 1
            else { return nil }
            header = Data([0x17, 0, 0, 0, 0]) + avc
        }
        let size = CMBlockBufferGetDataLength(block)
        guard (1...2_000_000).contains(size) else { return nil }
        var payload = Data([key ? 0x17 : 0x27, 1, 0, 0, 0])
        payload.count += size
        let result = payload.withUnsafeMutableBytes { bytes -> OSStatus in
            guard let address = bytes.baseAddress else { return -1 }
            return CMBlockBufferCopyDataBytes(
                block, atOffset: 0, dataLength: size, destination: address.advanced(by: 5))
        }
        guard result == noErr else { return nil }
        return Frame(header: header, payload: payload)
    }
}

final class MiniProgramLiveAudioEncoder {
    private let converter: AVAudioConverter
    private let output: AVAudioCompressedBuffer
    private var sampleCount = 0
    private let rate: Int
    private let start: UInt32
    let header: Data

    init?(input: AVAudioFormat, start: UInt32) {
        let rates = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000]
        guard (1...2).contains(input.channelCount),
            let rate = Int(exactly: input.sampleRate), let index = rates.firstIndex(of: rate),
            (8000...48000).contains(rate), input.streamDescription.pointee.mFormatID == kAudioFormatLinearPCM,
            let format = AVAudioFormat(settings: [
                AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: rate, AVNumberOfChannelsKey: 1,
                AVEncoderBitRateKey: min(64000, rate * 2),
            ]), let encoder = AVAudioConverter(from: input, to: format),
            (1...16384).contains(encoder.maximumOutputPacketSize)
        else { return nil }
        self.rate = rate
        self.start = start
        converter = encoder
        output = AVAudioCompressedBuffer(
            format: format, packetCapacity: 16, maximumPacketSize: encoder.maximumOutputPacketSize)
        let asc = (2 << 11) | (index << 7) | (1 << 3)
        header = Data([0xaf, 0, UInt8(asc >> 8), UInt8(asc & 255)])
    }

    private final class Input: @unchecked Sendable {
        let pcm: AVAudioPCMBuffer
        var pending = true
        init(_ pcm: AVAudioPCMBuffer) { self.pcm = pcm }
    }

    static func pcm(_ sample: CMSampleBuffer) -> AVAudioPCMBuffer? {
        let count = CMSampleBufferGetNumSamples(sample)
        guard (1...8192).contains(count), let desc = CMSampleBufferGetFormatDescription(sample),
            CMFormatDescriptionGetMediaType(desc) == kCMMediaType_Audio,
            CMFormatDescriptionGetMediaSubType(desc) == kAudioFormatLinearPCM
        else { return nil }
        let format = AVAudioFormat(cmAudioFormatDescription: desc)
        guard (1...2).contains(format.channelCount),
            let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(count))
        else { return nil }
        buffer.frameLength = buffer.frameCapacity
        guard
            CMSampleBufferCopyPCMDataIntoAudioBufferList(
                sample, at: 0, frameCount: Int32(count),
                into: buffer.mutableAudioBufferList) == noErr
        else { return nil }
        return buffer
    }

    // Only the copy made by pcm(_:) is writable. Report post-gain peak; never
    // expose raw samples, retain a microphone buffer or change system volume.
    static func apply(gain: Float, to pcm: AVAudioPCMBuffer) -> Int? {
        guard (0...1).contains(gain), (1...8192).contains(pcm.frameLength),
            (1...2).contains(pcm.format.channelCount)
        else { return nil }
        var peak: Double = 0
        for buffer in UnsafeMutableAudioBufferListPointer(pcm.mutableAudioBufferList) {
            guard let data = buffer.mData else { return nil }
            let count = Int(pcm.frameLength) * Int(buffer.mNumberChannels)
            switch pcm.format.commonFormat {
            case .pcmFormatFloat32:
                guard Int(buffer.mDataByteSize) >= count * MemoryLayout<Float>.size else { return nil }
                let samples = data.assumingMemoryBound(to: Float.self)
                for i in 0..<count {
                    guard samples[i].isFinite else { return nil }
                    samples[i] *= gain
                    peak = max(peak, abs(Double(samples[i])))
                }
            case .pcmFormatInt16:
                guard Int(buffer.mDataByteSize) >= count * MemoryLayout<Int16>.size else { return nil }
                let samples = data.assumingMemoryBound(to: Int16.self)
                for i in 0..<count {
                    samples[i] = Int16(Double(samples[i]) * Double(gain))
                    peak = max(peak, abs(Double(samples[i])) / 32768)
                }
            case .pcmFormatInt32:
                guard Int(buffer.mDataByteSize) >= count * MemoryLayout<Int32>.size else { return nil }
                let samples = data.assumingMemoryBound(to: Int32.self)
                for i in 0..<count {
                    samples[i] = Int32(Double(samples[i]) * Double(gain))
                    peak = max(peak, abs(Double(samples[i])) / 2147483648)
                }
            default: return nil
            }
        }
        return Int((min(1, peak) * 100).rounded())
    }

    /// One AAC-LC access unit is 1024 samples, not one hardware input callback.
    func encode(_ pcm: AVAudioPCMBuffer) throws -> [(UInt32, Data)] {
        guard pcm.format == converter.inputFormat, (1...8192).contains(pcm.frameLength) else {
            throw MiniProgramRTMP.Failure.unavailable
        }
        let input = Input(pcm)
        var error: NSError?
        output.packetCount = 0
        output.byteLength = 0
        let status = converter.convert(to: output, error: &error) { _, disposition in
            if input.pending {
                input.pending = false
                disposition.pointee = .haveData
                return input.pcm
            }
            disposition.pointee = .noDataNow
            return nil
        }
        guard !input.pending, error == nil, status != .error, output.packetCount <= output.packetCapacity else {
            throw MiniProgramRTMP.Failure.unavailable
        }
        guard output.packetCount > 0 else { return [] }
        guard let descriptions = output.packetDescriptions else { throw MiniProgramRTMP.Failure.unavailable }
        var packets = [(UInt32, Data)]()
        for i in 0..<Int(output.packetCount) {
            let info = descriptions[i]
            let length = Int(info.mDataByteSize)
            guard length > 0, info.mStartOffset >= 0, Int(info.mStartOffset) <= Int(output.byteLength) - length,
                let stamp = UInt32(exactly: Int(start) + sampleCount * 1000 / rate)
            else { throw MiniProgramRTMP.Failure.unavailable }
            let bytes = Data(bytes: output.data.advanced(by: Int(info.mStartOffset)), count: length)
            packets.append((stamp, Data([0xaf, 1]) + bytes))
            sampleCount += 1024
        }
        return packets
    }
}
#endif
