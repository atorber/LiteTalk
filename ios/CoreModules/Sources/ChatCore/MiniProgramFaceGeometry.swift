import Foundation

#if canImport(Vision)
import Vision
import CoreGraphics

/// Geometry only on a caller-supplied RGBA frame. Never opens the camera,
/// writes images to disk, identifies a person or authenticates a transaction.
struct MiniProgramFaceGeometry: Sendable {
    let bytes: Data
    let width: Int
    let height: Int
    private let landmarks: Bool
    private let confidence: Bool
    private let pose: Bool
    private let multiple: Bool

    init?(_ args: [String: Any]) {
        func dimension(_ raw: Any?) -> Int? {
            guard let number = raw as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
                let value = number as? Int, (24...2048).contains(value)
            else { return nil }
            return value
        }
        guard let w = dimension(args["width"]), let h = dimension(args["height"]), w * h <= 2_097_152 else {
            return nil
        }
        let rows = (args["__nativeBuffers__"] as? [[String: Any]] ?? []).filter {
            $0["key"] as? String == "frameBuffer"
        }
        guard rows.count <= 1, args["frameBuffer"] == nil || rows.isEmpty,
            let encoded = (args["frameBuffer"] ?? rows.first?["base64"]) as? String,
            encoded.utf8.count == ((w * h * 4 + 2) / 3) * 4,
            let data = Data(base64Encoded: encoded), data.count == w * h * 4
        else { return nil }
        for key in ["enablePoint", "enableConf", "enableAngle", "enableMultiFace"] {
            if let raw = args[key] {
                guard let n = raw as? NSNumber, CFGetTypeID(n) == CFBooleanGetTypeID() else { return nil }
            }
        }
        bytes = data
        width = w
        height = h
        landmarks = args["enablePoint"] as? Bool ?? false
        confidence = args["enableConf"] as? Bool ?? false
        pose = args["enableAngle"] as? Bool ?? false
        multiple = args["enableMultiFace"] as? Bool ?? false
    }

    func detect() -> String? {
        guard !Task.isCancelled, let provider = CGDataProvider(data: bytes as CFData),
            let image = CGImage(
                width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
                space: CGColorSpaceCreateDeviceRGB(),
                bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue),
                provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent)
        else { return nil }
        let handler = VNImageRequestHandler(cgImage: image, orientation: .up)
        do {
            let detect = VNDetectFaceRectanglesRequest()
            try handler.perform([detect])
            guard !Task.isCancelled, let found = detect.results, !found.isEmpty else { return nil }
            var faces = Array(
                found.sorted(by: {
                    $0.boundingBox.width * $0.boundingBox.height > $1.boundingBox.width * $1.boundingBox.height
                }).prefix(multiple ? 8 : 1))
            if landmarks {
                let points = VNDetectFaceLandmarksRequest()
                points.inputFaceObservations = faces
                try handler.perform([points])
                guard !Task.isCancelled, let refined = points.results, !refined.isEmpty else { return nil }
                faces = refined
            }
            let values = faces.map { observation in
                let rect = observation.boundingBox
                let x = rect.minX * CGFloat(width)
                let y = (1 - rect.maxY) * CGFloat(height)
                let w = rect.width * CGFloat(width)
                let h = rect.height * CGFloat(height)
                var info: [String: Any] = [
                    "x": x, "y": y, "width": w, "height": h, "detectRect": ["x": x, "y": y, "width": w, "height": h],
                ]
                if landmarks, let region = observation.landmarks?.allPoints {
                    info["pointArray"] = region.normalizedPoints.map { ["x": x + $0.x * w, "y": y + (1 - $0.y) * h] }
                }
                // Never invent absent per-landmark confidences or angles.
                if confidence { info["confArray"] = ["global": observation.confidence] }
                if pose {
                    var angles = [String: Double]()
                    angles["roll"] = observation.roll?.doubleValue
                    angles["yaw"] = observation.yaw?.doubleValue
                    angles["pitch"] = observation.pitch?.doubleValue
                    if !angles.isEmpty { info["angleArray"] = angles }
                }
                return info
            }
            guard var result = values.first else { return nil }
            result["faceInfo"] = values
            result["errMsg"] = "faceDetect:ok"
            result["errCode"] = 0
            guard let data = try? JSONSerialization.data(withJSONObject: result) else { return nil }
            return String(decoding: data, as: UTF8.self)
        } catch { return nil }
    }
}
#endif
