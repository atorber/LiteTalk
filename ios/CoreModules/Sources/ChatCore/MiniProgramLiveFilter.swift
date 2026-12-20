#if canImport(VideoToolbox) && canImport(AVFoundation)
import CryptoKit
import Foundation
import CoreGraphics
import ImageIO

/// The public PNG color-table subset (4x4 or 8x8 grid of blue slices).
/// No remote fetch, plug-in archive, script or third-party effect engine.
struct MiniProgramLiveFilter: Sendable {
    static let byteLimit = 2 * 1024 * 1024
    let dimension: Int
    let cube: Data

    struct Request: Sendable {
        let path: String
        let alpha: Float
        let digest: String?

        init?(_ options: [String: Any]) {
            guard let path = options["path"] as? String, (1...1024).contains(path.utf8.count),
                !path.hasPrefix("//"), !path.contains("\\"), !path.contains("\0"),
                !path.contains(":") || path.hasPrefix("wxfile://"),
                let n = options["alpha"] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
                (0...1).contains(n.doubleValue)
            else { return nil }
            if let value = options["md5"] {
                guard let hash = value as? String, hash.utf8.count == 32, hash.allSatisfy(\.isHexDigit) else {
                    return nil
                }
                digest = hash.lowercased()
            } else {
                digest = nil
            }
            self.path = path
            alpha = n.floatValue
        }
    }

    init?(_ bytes: Data, request: Request) {
        guard (1...Self.byteLimit).contains(bytes.count) else { return nil }
        if let digest = request.digest {
            guard Insecure.MD5.hash(data: bytes).map({ String(format: "%02x", $0) }).joined() == digest else {
                return nil
            }
        }
        guard let source = CGImageSourceCreateWithData(bytes as CFData, nil),
            CGImageSourceGetType(source) as String? == "public.png", CGImageSourceGetCount(source) == 1,
            let attrs = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
            let side = attrs[kCGImagePropertyPixelWidth] as? Int, side == 64 || side == 512,
            attrs[kCGImagePropertyPixelHeight] as? Int == side, (attrs[kCGImagePropertyOrientation] as? Int ?? 1) == 1,
            let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
            image.width == side, image.height == side,
            let color = CGColorSpace(name: CGColorSpace.sRGB),
            let context = CGContext(
                data: nil, width: side, height: side, bitsPerComponent: 8, bytesPerRow: side * 4, space: color,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue),
            let data = context.data
        else { return nil }
        context.draw(image, in: CGRect(x: 0, y: 0, width: side, height: side))
        let pixel = data.assumingMemoryBound(to: UInt8.self)
        let grid = side == 512 ? 8 : 4
        let size = grid * grid
        var table = [Float](repeating: 1, count: side * side * 4)
        let identity = (1 - request.alpha) / Float(size - 1)
        let mix = request.alpha / 255
        var i = 0
        for blue in 0..<size {
            let x = (blue % grid) * size
            let y = (blue / grid) * size
            for green in 0..<size {
                for red in 0..<size {
                    let offset = ((y + green) * side + x + red) * 4
                    guard pixel[offset + 3] == 255 else { return nil }
                    table[i] = Float(pixel[offset]) * mix + Float(red) * identity
                    table[i + 1] = Float(pixel[offset + 1]) * mix + Float(green) * identity
                    table[i + 2] = Float(pixel[offset + 2]) * mix + Float(blue) * identity
                    i += 4
                }
            }
        }
        dimension = size
        cube = table.withUnsafeBytes { Data($0) }
    }
}
#endif
