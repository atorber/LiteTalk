import Foundation
#if canImport(SwiftUI)
import SwiftUI
#endif
#if canImport(CoreGraphics)
import CoreGraphics
#endif
#if canImport(ImageIO)
import ImageIO
#endif
#if canImport(UniformTypeIdentifiers)
import UniformTypeIdentifiers
#endif
#if canImport(MapKit)
import MapKit
#endif
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

// MARK: - Native <map> Overlay Model & SwiftUI Host

public struct MiniProgramMapMarker: Identifiable, Equatable, Sendable {
    public let id: String
    public let latitude: Double
    public let longitude: Double
    public let title: String
}

public struct MiniProgramMapState: Identifiable, Equatable, Sendable {
    public let id: String
    public var hostWebviewId: Int
    public var frame: CGRect
    public var centerLatitude: Double
    public var centerLongitude: Double
    public var scale: Double
    public var showLocation: Bool
    public var markers: [MiniProgramMapMarker]
    public var hidden: Bool

    public init(
        id: String,
        hostWebviewId: Int = 0,
        frame: CGRect = .zero,
        centerLatitude: Double = 39.9042,
        centerLongitude: Double = 116.4074,
        scale: Double = 16,
        showLocation: Bool = false,
        markers: [MiniProgramMapMarker] = [],
        hidden: Bool = false
    ) {
        self.id = id
        self.hostWebviewId = hostWebviewId
        self.frame = frame
        self.centerLatitude = centerLatitude
        self.centerLongitude = centerLongitude
        self.scale = scale
        self.showLocation = showLocation
        self.markers = markers
        self.hidden = hidden
    }
}

#if canImport(SwiftUI) && canImport(MapKit)
@MainActor
public struct MiniProgramMapOverlayView: View {
    public let mapState: MiniProgramMapState
    public let onMarkerTap: (_ markerId: String) -> Void

    @State private var cameraPos: MapCameraPosition

    public init(mapState: MiniProgramMapState, onMarkerTap: @escaping (_ markerId: String) -> Void) {
        self.mapState = mapState
        self.onMarkerTap = onMarkerTap
        let spanDeg = Self.spanDegrees(forScale: mapState.scale)
        let wgs = Self.gcj02ToWgs84(lat: mapState.centerLatitude, lon: mapState.centerLongitude)
        self._cameraPos = State(initialValue: .region(MKCoordinateRegion(
            center: CLLocationCoordinate2D(latitude: wgs.latitude, longitude: wgs.longitude),
            span: MKCoordinateSpan(latitudeDelta: spanDeg, longitudeDelta: spanDeg)
        )))
    }

    public var body: some View {
        Map(position: $cameraPos) {
            if mapState.showLocation {
                UserAnnotation()
            }
            ForEach(mapState.markers) { marker in
                let coord = Self.gcj02ToWgs84(lat: marker.latitude, lon: marker.longitude)
                Annotation(marker.title, coordinate: CLLocationCoordinate2D(latitude: coord.latitude, longitude: coord.longitude)) {
                    Button {
                        onMarkerTap(marker.id)
                    } label: {
                        Image(systemName: "mappin.circle.fill")
                            .font(.title2)
                            .foregroundStyle(.red)
                    }
                }
            }
        }
        .onChange(of: mapState) { _, updated in
            let spanDeg = Self.spanDegrees(forScale: updated.scale)
            let wgs = Self.gcj02ToWgs84(lat: updated.centerLatitude, lon: updated.centerLongitude)
            cameraPos = .region(MKCoordinateRegion(
                center: CLLocationCoordinate2D(latitude: wgs.latitude, longitude: wgs.longitude),
                span: MKCoordinateSpan(latitudeDelta: spanDeg, longitudeDelta: spanDeg)
            ))
        }
    }

    private static func spanDegrees(forScale scale: Double) -> Double {
        let clamped = max(3, min(20, scale))
        return 360.0 / pow(2.0, clamped - 1.5)
    }

    private static func gcj02ToWgs84(lat: Double, lon: Double) -> (latitude: Double, longitude: Double) {
        #if canImport(CoreLocation)
        return MiniProgramLocationBridge.gcj02ToWgs84(lat: lat, lon: lon)
        #else
        return (lat, lon)
        #endif
    }
}
#endif

// MARK: - Native <canvas> 2D & Offscreen Bitmap Backing Store

@MainActor
public final class MiniProgramCanvasManager {
    private final class Surface {
        let id: String
        var width: Int
        var height: Int
        var scale: CGFloat
        var context: CGContext

        init?(id: String, width: Int, height: Int, scale: CGFloat) {
            let w = max(1, min(4096, width))
            let h = max(1, min(4096, height))
            let s = max(1, min(3, scale))
            let pw = max(1, Int(CGFloat(w) * s))
            let ph = max(1, Int(CGFloat(h) * s))
            guard let cs = CGColorSpace(name: CGColorSpace.sRGB),
                  let ctx = CGContext(
                    data: nil,
                    width: pw,
                    height: ph,
                    bitsPerComponent: 8,
                    bytesPerRow: pw * 4,
                    space: cs,
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                  ) else {
                return nil
            }
            ctx.translateBy(x: 0, y: CGFloat(ph))
            ctx.scaleBy(x: s, y: -s)
            self.id = id
            self.width = w
            self.height = h
            self.scale = s
            self.context = ctx
        }
    }

    private var surfaces: [String: Surface] = [:]

    public init() {}

    public func teardown() {
        surfaces.removeAll()
    }

    public func insertCanvas(id: String, width: Int, height: Int, scale: CGFloat = 2.0) {
        if let surface = Surface(id: id, width: width, height: height, scale: scale) {
            surfaces[id] = surface
        }
    }

    public func updateCanvas(id: String, width: Int?, height: Int?) {
        guard let cur = surfaces[id] else {
            if let w = width, let h = height {
                insertCanvas(id: id, width: w, height: h)
            }
            return
        }
        let nw = width ?? cur.width
        let nh = height ?? cur.height
        if nw != cur.width || nh != cur.height {
            insertCanvas(id: id, width: nw, height: nh, scale: cur.scale)
        }
    }

    public func removeCanvas(id: String) {
        surfaces.removeValue(forKey: id)
    }

    public func drawCanvas(
        id: String,
        actions: [[String: Any]],
        reserve: Bool,
        imageResolver: (_ src: String) -> CGImage?
    ) -> Bool {
        if surfaces[id] == nil {
            insertCanvas(id: id, width: 300, height: 150)
        }
        guard let surface = surfaces[id] else { return false }
        let ctx = surface.context
        if !reserve {
            ctx.clear(CGRect(x: 0, y: 0, width: surface.width, height: surface.height))
        }
        var fillColor = CGColor(srgbRed: 0, green: 0, blue: 0, alpha: 1)
        var strokeColor = CGColor(srgbRed: 0, green: 0, blue: 0, alpha: 1)
        var lineWidth: CGFloat = 1
        var fontSize: CGFloat = 14

        for action in actions {
            let method = action["method"] as? String ?? ""
            let data = action["data"] as? [Any] ?? []
            switch method {
            case "setFillStyle":
                if let hex = Self.extractColor(data), let c = Self.cgColor(from: hex) {
                    fillColor = c
                    ctx.setFillColor(c)
                }
            case "setStrokeStyle":
                if let hex = Self.extractColor(data), let c = Self.cgColor(from: hex) {
                    strokeColor = c
                    ctx.setStrokeColor(c)
                }
            case "setLineWidth":
                if let lw = Self.doubleAt(data, 0) {
                    lineWidth = CGFloat(max(0.5, lw))
                    ctx.setLineWidth(lineWidth)
                }
            case "setFontSize":
                if let fs = Self.doubleAt(data, 0) {
                    fontSize = CGFloat(max(6, fs))
                }
            case "setGlobalAlpha":
                if let a = Self.doubleAt(data, 0) {
                    ctx.setAlpha(CGFloat(max(0, min(1, a))))
                }
            case "fillRect":
                if let rect = Self.rectFrom(data) {
                    ctx.setFillColor(fillColor)
                    ctx.fill(rect)
                }
            case "strokeRect":
                if let rect = Self.rectFrom(data) {
                    ctx.setStrokeColor(strokeColor)
                    ctx.setLineWidth(lineWidth)
                    ctx.stroke(rect)
                }
            case "clearRect":
                if let rect = Self.rectFrom(data) {
                    ctx.clear(rect)
                }
            case "beginPath":
                ctx.beginPath()
            case "closePath":
                ctx.closePath()
            case "moveTo":
                if let x = Self.doubleAt(data, 0), let y = Self.doubleAt(data, 1) {
                    ctx.move(to: CGPoint(x: x, y: y))
                }
            case "lineTo":
                if let x = Self.doubleAt(data, 0), let y = Self.doubleAt(data, 1) {
                    ctx.addLine(to: CGPoint(x: x, y: y))
                }
            case "rect":
                if let rect = Self.rectFrom(data) {
                    ctx.addRect(rect)
                }
            case "arc":
                if let x = Self.doubleAt(data, 0),
                   let y = Self.doubleAt(data, 1),
                   let r = Self.doubleAt(data, 2),
                   let start = Self.doubleAt(data, 3),
                   let end = Self.doubleAt(data, 4) {
                    let ccw = (data.count > 5 ? (data[5] as? Bool ?? false) : false)
                    ctx.addArc(center: CGPoint(x: x, y: y), radius: CGFloat(r), startAngle: CGFloat(start), endAngle: CGFloat(end), clockwise: ccw)
                }
            case "fill":
                ctx.setFillColor(fillColor)
                ctx.fillPath()
            case "stroke":
                ctx.setStrokeColor(strokeColor)
                ctx.setLineWidth(lineWidth)
                ctx.strokePath()
            case "clip":
                ctx.clip()
            case "save":
                ctx.saveGState()
            case "restore":
                ctx.restoreGState()
            case "translate":
                if let x = Self.doubleAt(data, 0), let y = Self.doubleAt(data, 1) {
                    ctx.translateBy(x: CGFloat(x), y: CGFloat(y))
                }
            case "scale":
                if let sx = Self.doubleAt(data, 0), let sy = Self.doubleAt(data, 1) {
                    ctx.scaleBy(x: CGFloat(sx), y: CGFloat(sy))
                }
            case "rotate":
                if let angle = Self.doubleAt(data, 0) {
                    ctx.rotate(by: CGFloat(angle))
                }
            case "fillText":
                if let text = data.first as? String,
                   let x = Self.doubleAt(data, 1),
                   let y = Self.doubleAt(data, 2) {
                    Self.drawText(text, at: CGPoint(x: x, y: y), fontSize: fontSize, color: fillColor, in: ctx)
                }
            case "drawImage":
                if let src = data.first as? String,
                   let img = imageResolver(src) {
                    let dx = Self.doubleAt(data, 1) ?? 0
                    let dy = Self.doubleAt(data, 2) ?? 0
                    let dw = Self.doubleAt(data, 3) ?? Double(img.width)
                    let dh = Self.doubleAt(data, 4) ?? Double(img.height)
                    ctx.saveGState()
                    ctx.translateBy(x: CGFloat(dx), y: CGFloat(dy + dh))
                    ctx.scaleBy(x: 1, y: -1)
                    ctx.draw(img, in: CGRect(x: 0, y: 0, width: CGFloat(dw), height: CGFloat(dh)))
                    ctx.restoreGState()
                }
            default:
                break
            }
        }
        return true
    }

    public func exportToImageData(id: String, fileType: String, quality: Double) -> Data? {
        guard let surface = surfaces[id], let cgImg = surface.context.makeImage() else { return nil }
        #if canImport(ImageIO) && canImport(UniformTypeIdentifiers)
        let isJpg = fileType.lowercased() == "jpg" || fileType.lowercased() == "jpeg"
        let uti = (isJpg ? UTType.jpeg.identifier : UTType.png.identifier) as CFString
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, uti, 1, nil) else { return nil }
        let opts: [CFString: Any] = isJpg ? [kCGImageDestinationLossyCompressionQuality: max(0.05, min(1.0, quality))] : [:]
        CGImageDestinationAddImage(dest, cgImg, opts as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { return nil }
        return out as Data
        #else
        _ = cgImg
        return nil
        #endif
    }

    public func getImageData(id: String, x: Int, y: Int, width: Int, height: Int) -> [UInt8]? {
        guard let surface = surfaces[id],
              let base = surface.context.data,
              width > 0, height > 0 else { return nil }
        let s = Int(surface.scale)
        let sx = max(0, x * s)
        let sy = max(0, y * s)
        let sw = max(1, min(surface.context.width - sx, width * s))
        let sh = max(1, min(surface.context.height - sy, height * s))
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        for row in 0..<min(height, sh / max(1, s)) {
            for col in 0..<min(width, sw / max(1, s)) {
                let srcIdx = ((sy + row * s) * surface.context.width + (sx + col * s)) * 4
                let dstIdx = (row * width + col) * 4
                bytes[dstIdx] = ptr[srcIdx]
                bytes[dstIdx + 1] = ptr[srcIdx + 1]
                bytes[dstIdx + 2] = ptr[srcIdx + 2]
                bytes[dstIdx + 3] = ptr[srcIdx + 3]
            }
        }
        return bytes
    }

    public func putImageData(id: String, x: Int, y: Int, width: Int, height: Int, data: [UInt8]) -> Bool {
        guard let surface = surfaces[id],
              let base = surface.context.data,
              width > 0, height > 0,
              data.count >= width * height * 4 else { return false }
        let s = Int(surface.scale)
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        for row in 0..<height {
            for col in 0..<width {
                let srcIdx = (row * width + col) * 4
                let px = (x + col) * s
                let py = (y + row) * s
                if px >= 0, px < surface.context.width, py >= 0, py < surface.context.height {
                    let dstIdx = (py * surface.context.width + px) * 4
                    ptr[dstIdx] = data[srcIdx]
                    ptr[dstIdx + 1] = data[srcIdx + 1]
                    ptr[dstIdx + 2] = data[srcIdx + 2]
                    ptr[dstIdx + 3] = data[srcIdx + 3]
                }
            }
        }
        return true
    }

    private static func doubleAt(_ data: [Any], _ idx: Int) -> Double? {
        guard idx < data.count else { return nil }
        if let d = data[idx] as? Double { return d }
        if let i = data[idx] as? Int { return Double(i) }
        if let n = data[idx] as? NSNumber { return n.doubleValue }
        return nil
    }

    private static func rectFrom(_ data: [Any]) -> CGRect? {
        guard let x = doubleAt(data, 0),
              let y = doubleAt(data, 1),
              let w = doubleAt(data, 2),
              let h = doubleAt(data, 3) else { return nil }
        return CGRect(x: x, y: y, width: w, height: h)
    }

    private static func extractColor(_ data: [Any]) -> Any? {
        guard let first = data.first else { return nil }
        if let arr = first as? [Any], arr.count > 1 {
            return arr[1]
        }
        if data.count > 1, let s = data[1] as? [Int], s.count >= 3 {
            return s
        }
        return first
    }

    private static func cgColor(from raw: Any) -> CGColor? {
        if let rgba = raw as? [Any], rgba.count >= 3 {
            let r = CGFloat((rgba[0] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let g = CGFloat((rgba[1] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let b = CGFloat((rgba[2] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let a = rgba.count >= 4 ? CGFloat((rgba[3] as? NSNumber)?.doubleValue ?? 255) / 255.0 : 1.0
            return CGColor(srgbRed: r, green: g, blue: b, alpha: a)
        }
        if let str = raw as? String {
            var hex = str.trimmingCharacters(in: .whitespacesAndNewlines)
            if hex.hasPrefix("#") { hex.removeFirst() }
            if hex.count == 3 {
                hex = hex.map { "\($0)\($0)" }.joined()
            }
            if hex.count == 6, let val = UInt64(hex, radix: 16) {
                return CGColor(
                    srgbRed: CGFloat((val >> 16) & 0xff) / 255.0,
                    green: CGFloat((val >> 8) & 0xff) / 255.0,
                    blue: CGFloat(val & 0xff) / 255.0,
                    alpha: 1.0
                )
            }
        }
        return nil
    }

    private static func drawText(_ text: String, at point: CGPoint, fontSize: CGFloat, color: CGColor, in ctx: CGContext) {
        #if canImport(UIKit)
        UIGraphicsPushContext(ctx)
        let attrs: [NSAttributedString.Key: Any] = [
            .font: UIFont.systemFont(ofSize: fontSize),
            .foregroundColor: UIColor(cgColor: color)
        ]
        (text as NSString).draw(at: point, withAttributes: attrs)
        UIGraphicsPopContext()
        #elseif canImport(AppKit)
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: true)
        let attrs: [NSAttributedString.Key: Any] = [
            .font: NSFont.systemFont(ofSize: fontSize),
            .foregroundColor: NSColor(cgColor: color) ?? NSColor.black
        ]
        (text as NSString).draw(at: point, withAttributes: attrs)
        NSGraphicsContext.restoreGraphicsState()
        #endif
    }
}
