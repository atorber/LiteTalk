import CWeChatProtocol
import Foundation

/// One foreground-only capability. Native code owns the selected representation;
/// this API cannot accept arbitrary locators, headers or credentials.
public final class RustVideoStream: @unchecked Sendable {
    public static let window = 512 * 1024
    public let length: Int64
    private let pointer: OpaquePointer
    private let queue = DispatchQueue(label: "dev.agentwechat.xiaomei.video-range", qos: .userInitiated)

    fileprivate init?(_ stream: OpaquePointer) {
        let size = xm_video_stream_length(stream)
        guard size > 0, let valid = Int64(exactly: size) else {
            xm_video_stream_free(stream)
            return nil
        }
        length = valid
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
                    let pointer = input.withUnsafeBytes { buffer in
                        xm_session_open_video_stream(handle, buffer.bindMemory(to: UInt8.self).baseAddress,
                                                     buffer.count, signal.pointer)
                    }
                    guard let pointer, let stream = RustVideoStream(pointer) else {
                        continuation.resume(throwing: OperationError.unavailable)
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
