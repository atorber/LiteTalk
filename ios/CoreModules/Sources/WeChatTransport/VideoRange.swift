import CWeChatProtocol
import Foundation

public enum VideoStreamFormat: UInt8, Sendable {
    case mp4 = 0
    case mov = 1
}

public struct VideoStreamOpenError: Error, Sendable {
    public let detail: String
    public init(detail: String) { self.detail = detail }
}

/// One foreground-only capability. Native code owns the selected representation;
/// this API cannot accept arbitrary locators, headers or credentials.
public final class RustVideoStream: @unchecked Sendable {
    public static let window = 512 * 1024
    public let length: Int64
    public let format: VideoStreamFormat
    private let pointer: OpaquePointer
    private let queue = DispatchQueue(label: "dev.agentwechat.xiaomei.video-range", qos: .userInitiated)

    fileprivate init?(_ stream: OpaquePointer) {
        let size = xm_video_stream_length(stream)
        guard size > 0, let valid = Int64(exactly: size) else {
            xm_video_stream_free(stream)
            return nil
        }
        length = valid
        format = VideoStreamFormat(rawValue: xm_video_stream_format(stream)) ?? .mp4
        pointer = stream
    }

    deinit { xm_video_stream_free(pointer) }

    public var isCurrent: Bool { xm_video_stream_length(pointer) == UInt64(length) }

    public func read(offset: Int64, count: Int) async throws -> Data {
        guard offset >= 0, (1...Self.window).contains(count), offset <= length - Int64(count) else {
            throw RustSession.OperationError.unavailable
        }
        let signal = try RustTransferSignal()
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            let bytes: Data = try await withCheckedThrowingContinuation { continuation in
                queue.async { [self] in
                    var data = Data(count: count)
                    let received = data.withUnsafeMutableBytes { buffer in
                        xm_video_stream_read(pointer, UInt64(offset),
                            buffer.bindMemory(to: UInt8.self).baseAddress, count, signal.pointer)
                    }
                    guard received == count, isCurrent else {
                        continuation.resume(throwing: RustSession.OperationError.unavailable)
                        return
                    }
                    continuation.resume(returning: data)
                }
            }
            try Task.checkCancellation()
            return bytes
        } onCancel: { signal.cancel() }
    }
}

extension RustSession {
    public func openVideoStream(_ input: Data) async throws -> RustVideoStream {
        let signal = try RustTransferSignal()
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            let stream: RustVideoStream = try await withCheckedThrowingContinuation { continuation in
                mediaQueue.async { [self] in
                    var errBytes = [UInt8](repeating: 0, count: 160)
                    var errLen: Int = 0
                    let pointer = input.withUnsafeBytes { buffer in
                        errBytes.withUnsafeMutableBufferPointer { errBuf in
                            xm_session_open_video_stream_detail(
                                handle,
                                buffer.bindMemory(to: UInt8.self).baseAddress,
                                buffer.count,
                                signal.pointer,
                                errBuf.baseAddress,
                                errBuf.count,
                                &errLen
                            )
                        }
                    }
                    guard let pointer, let stream = RustVideoStream(pointer) else {
                        let detail = errLen > 0
                            ? String(decoding: errBytes.prefix(min(errLen, errBytes.count)), as: UTF8.self)
                            : "unavailable"
                        continuation.resume(throwing: VideoStreamOpenError(detail: detail))
                        return
                    }
                    continuation.resume(returning: stream)
                }
            }
            try Task.checkCancellation()
            return stream
        } onCancel: { signal.cancel() }
    }
}
