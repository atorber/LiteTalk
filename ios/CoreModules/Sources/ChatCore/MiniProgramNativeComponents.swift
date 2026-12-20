import Foundation
#if canImport(SwiftUI)
import SwiftUI
#endif
#if canImport(CoreGraphics)
import CoreGraphics
import CoreText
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
    public internal(set) var latitude: Double
    public internal(set) var longitude: Double
    public let title: String
    var numeric = false
    var rotation: Double = 0
    var icon: String?
    var size = CGSize(width:28,height:28)
    var anchor = CGPoint(x:0.5,y:1)
    var alpha: Double = 1
    var label: String?
    var callout: String?
    var alwaysShow = false
    var joinCluster = false
    var animation: UUID?
    var identifier: Any {
        if numeric, let number = Int(id) { return number }
        return id
    }
}

struct MiniProgramMapPoint: Equatable, Sendable {
    var latitude: Double
    var longitude: Double

    init?(_ lat: Double, _ lon: Double) {
        guard (-90...90).contains(lat), (-180...180).contains(lon) else { return nil }
        latitude = lat
        longitude = lon
    }

    init?(_ dict: [String: Any]) {
        guard let lat = MiniProgramMapOperations.number(dict["latitude"]),
              let lon = MiniProgramMapOperations.number(dict["longitude"]) else { return nil }
        self.init(lat, lon)
    }

    var payload: [String: Double] { ["latitude": latitude, "longitude": longitude] }
}

struct MiniProgramMapShape: Identifiable, Equatable, Sendable {
    let id: String
    let points: [MiniProgramMapPoint]
    let radius: Double
    let stroke: String
    let fill: String
    let width: Double
    let dotted: Bool
}

struct MiniProgramMapViewport: Equatable, Sendable {
    let center: MiniProgramMapPoint
    let southwest: MiniProgramMapPoint
    let northeast: MiniProgramMapPoint
    let scale: Double
    var heading: Double = 0
    var pitch: Double = 0

    var region: [String: [String: Double]] {
        ["southwest": southwest.payload, "northeast": northeast.payload]
    }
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
    let instance = UUID()
    var numeric = false
    var revision = 0
    var lines: [MiniProgramMapShape] = []
    var polygons: [MiniProgramMapShape] = []
    var circles: [MiniProgramMapShape] = []
    var viewport: MiniProgramMapViewport?
    var allowScroll = true
    var allowZoom = true
    var allowRotate = false
    var allowPitch = false
    var showCompass = false
    var showScale = false
    var satellite = false
    var traffic = false
    var poi = true
    var building = false
    var heading: Double = 0
    var pitch: Double = 0
    var minScale: Double = 3
    var maxScale: Double = 20
    var offset = CGPoint(x: 0.5, y: 0.5)
    var boundary: MiniProgramMapBounds?
    let projection = MiniProgramMapProjection()

    /// Component frames are in document coordinates. Only the on-screen part
    /// may intercept touches; the map itself retains its full projection size.
    func layout(offset: CGPoint, viewport: CGSize) -> (origin: CGPoint, clip: CGRect) {
        let placed = frame.offsetBy(dx: -offset.x, dy: -offset.y)
        let visible = placed.intersection(CGRect(origin: .zero, size: viewport))
        guard !hidden, !visible.isNull, !visible.isEmpty else { return (.zero, .zero) }
        return (CGPoint(x: placed.minX - visible.minX, y: placed.minY - visible.minY), visible)
    }

    var clusterOptions: MiniProgramMapClusterOptions?
    var controls = [MiniProgramMapControl]()
    var ground = [MiniProgramMapGround]()
    var arcs = [MiniProgramMapShape]()
    var images = [String: MiniProgramMapImage]()
    var imagePaths: Set<String> {
        Set(markers.compactMap(\.icon)).union(controls.map(\.icon)).union(ground.map(\.icon))
    }

    var identifier: Any {
        if numeric, let number = Int(id) { return number }
        return id
    }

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
    var onViewport: ((MiniProgramMapViewport, Bool) -> Void)?
    var onMapTap: ((MiniProgramMapPoint) -> Void)?
    @State private var cameraPos: MapCameraPosition
    @State private var selected: String?
    @State private var clusters = [MiniProgramMapCluster]()
    @State private var excluded = Set<String>()
    @State private var changing = false
    var onPart: ((String, String) -> Void)?
    var onClusters: (([MiniProgramMapCluster], Bool) -> Void)?
    var onBegin: ((Bool) -> Void)?

    public init(mapState: MiniProgramMapState, onMarkerTap: @escaping (_ markerId: String) -> Void) {
        self.mapState = mapState
        self.onMarkerTap = onMarkerTap
        self._cameraPos = State(initialValue: Self.camera(mapState))
    }

    init(
        mapState: MiniProgramMapState, onMarkerTap: @escaping (String) -> Void,
        onViewport: @escaping (MiniProgramMapViewport, Bool) -> Void, onMapTap: @escaping (MiniProgramMapPoint) -> Void,
        onPart: @escaping (String, String) -> Void, onClusters: @escaping ([MiniProgramMapCluster], Bool) -> Void,
        onBegin: @escaping (Bool) -> Void
    ) {
        self.init(mapState: mapState, onMarkerTap: onMarkerTap)
        self.onViewport = onViewport
        self.onMapTap = onMapTap
        self.onPart = onPart
        self.onClusters = onClusters
        self.onBegin = onBegin
    }

    private var modes: MapInteractionModes {
        var modes: MapInteractionModes = []
        if mapState.allowScroll { modes.insert(.pan) }
        if mapState.allowZoom { modes.insert(.zoom) }
        if mapState.allowRotate { modes.insert(.rotate) }
        if mapState.allowPitch { modes.insert(.pitch) }
        return modes
    }

    public var body: some View {
        MapReader { proxy in
            Map(position: $cameraPos, bounds: bounds, interactionModes: modes) {
                if mapState.showLocation { UserAnnotation() }
                ForEach(mapState.polygons) { shape in
                    MapPolygon(coordinates: shape.points.map(Self.wgs))
                        .foregroundStyle(Self.color(shape.fill))
                        .stroke(Self.color(shape.stroke), lineWidth: shape.width)
                }
                ForEach(mapState.circles) { shape in
                    MapCircle(center: Self.wgs(shape.points[0]), radius: shape.radius)
                        .foregroundStyle(Self.color(shape.fill))
                        .stroke(Self.color(shape.stroke), lineWidth: shape.width)
                }
                ForEach(mapState.lines) { line in
                    MapPolyline(coordinates: line.points.map(Self.wgs))
                        .stroke(
                            Self.color(line.stroke),
                            style: StrokeStyle(
                                lineWidth: line.width,
                                dash: line.dotted ? [4, 4] : []))
                }
                ForEach(mapState.arcs) { line in
                    MapPolyline(coordinates: line.points.map(Self.wgs))
                        .stroke(
                            Self.color(line.stroke),
                            style: StrokeStyle(
                                lineWidth: line.width,
                                dash: line.dotted ? [4, 4] : []))
                }
                ForEach(mapState.markers.filter { !excluded.contains($0.id) }) { marker in
                    Annotation(
                        marker.title, coordinate: Self.wgs(lat: marker.latitude, lon: marker.longitude),
                        anchor: UnitPoint(x: marker.anchor.x, y: marker.anchor.y)
                    ) {
                        markerView(marker)
                    }
                    .annotationTitles(.hidden)
                }
                if mapState.clusterOptions?.defaultStyle == true {
                    ForEach(clusters) { cluster in
                        Annotation("", coordinate: Self.wgs(cluster.center)) {
                            Button {
                                onClusters?([cluster], true)
                            } label: {
                                Text("\(cluster.ids.count)").bold().foregroundStyle(.white).padding(9)
                                    .background(.blue, in: Circle())
                            }.buttonStyle(.plain)
                        }
                    }
                }
            }
            .mapStyle(style)
            .mapControls {
                if mapState.showCompass { MapCompass() }
                if mapState.showScale { MapScaleView() }
            }
            .overlay { overlay(proxy) }
            .clipped()
            .onAppear { attach(proxy) }
            .onDisappear { mapState.projection.clear() }
            .onChange(of: mapState.markers) { _, _ in regroup() }
            .onChange(of: mapState.clusterOptions) { _, _ in regroup() }
            .onTapGesture { position in
                if let coordinate = proxy.convert(position, from: .local), let point = Self.gcj(coordinate) {
                    onMapTap?(point)
                }
            }
            .onMapCameraChange(frequency: .continuous) { _ in
                if !changing { changing = true; onBegin?(cameraPos.positionedByUser) }
            }
            .onMapCameraChange(frequency: .onEnd) { context in
                changing = false
                attach(proxy)
                let region = context.region, center = region.center
                let dx = region.span.longitudeDelta / 2, dy = region.span.latitudeDelta / 2
                guard dx > 0, dy > 0, mapState.frame.width > 0,
                    let point = mapState.projection.coordinate?(
                        CGPoint(
                            x: mapState.frame.width * mapState.offset.x, y: mapState.frame.height * mapState.offset.y))
                        ?? Self.gcj(center),
                    let sw = Self.gcj(
                        .init(latitude: max(-90, center.latitude - dy), longitude: Self.wrap(center.longitude - dx))),
                    let ne = Self.gcj(
                        .init(latitude: min(90, center.latitude + dy), longitude: Self.wrap(center.longitude + dx)))
                else { return }
                let scale = log2(360 * mapState.frame.width / (256 * dx * 2))
                onViewport?(
                    .init(
                        center: point, southwest: sw, northeast: ne,
                        scale: max(mapState.minScale, min(mapState.maxScale, scale)),
                        heading: context.camera.heading, pitch: context.camera.pitch),
                    cameraPos.positionedByUser)
            }
            .onChange(of: mapState.revision) { _, _ in cameraPos = Self.camera(mapState) }
        }
    }

    private func attach(_ proxy: MapProxy) {
        mapState.projection.screen = { proxy.convert(Self.wgs($0), to: .local) }
        mapState.projection.coordinate = { point in
            guard let value = proxy.convert(point, from: .local) else { return nil }
            return Self.gcj(value)
        }
        regroup()
    }

    private func regroup() {
        let projection = mapState.projection
        let next = MiniProgramMapCluster.groups(mapState) { projection.screen?($0) }
        guard next != clusters else { return }
        clusters = next
        excluded = Set(next.flatMap(\.ids))
        onClusters?(next, false)
    }

    @ViewBuilder private func markerView(_ marker: MiniProgramMapMarker) -> some View {
        Button {
            selected = selected == marker.id ? nil : marker.id
            onMarkerTap(marker.id)
        } label: {
            Group {
                if let key = marker.icon, let art = mapState.images[key] {
                    Image(decorative: art.cg, scale: 1).resizable().aspectRatio(contentMode: .fit)
                } else {
                    Image(systemName: "mappin.circle.fill").resizable().aspectRatio(contentMode: .fit).foregroundStyle(
                        .red)
                }
            }
            .frame(width: marker.size.width, height: marker.size.height)
            .rotationEffect(.degrees(marker.rotation))
        }
        .accessibilityLabel(Text(marker.title))
        .buttonStyle(.plain)
        .opacity(marker.alpha)
        .overlay(alignment: .top) {
            if marker.alwaysShow || selected == marker.id,
                let text = marker.callout ?? (marker.title.isEmpty ? nil : marker.title)
            {
                Button {
                    onPart?("Callout", marker.id)
                } label: {
                    Text(text).font(.caption).lineLimit(3).padding(6).background(
                        .regularMaterial, in: RoundedRectangle(cornerRadius: 6))
                }.buttonStyle(.plain).fixedSize().offset(y: -34)
            }
        }
        .overlay(alignment: .bottom) {
            if let label = marker.label, !label.isEmpty {
                Button {
                    onPart?("Label", marker.id)
                } label: {
                    Text(label).font(.caption2).lineLimit(1).padding(2).background(.regularMaterial)
                }.buttonStyle(.plain).fixedSize().offset(y: 20)
            }
        }
    }

    private var style: MapStyle {
        let poi: PointOfInterestCategories = mapState.poi ? .all : .excludingAll
        return mapState.satellite
            ? .hybrid(
                elevation: mapState.building ? .realistic : .flat, pointsOfInterest: poi, showsTraffic: mapState.traffic
            )
            : .standard(
                elevation: mapState.building ? .realistic : .flat, pointsOfInterest: poi, showsTraffic: mapState.traffic
            )
    }

    private var bounds: MapCameraBounds? {
        let width = max(mapState.frame.width, 1)
        let resolution = 156543.03392 * max(0.02, cos(mapState.centerLatitude * .pi / 180))
        let near = resolution * width / pow(2, mapState.maxScale)
        let far = resolution * width / pow(2, mapState.minScale)
        if let area = mapState.boundary {
            let sw = MKMapPoint(Self.wgs(area.southwest)), ne = MKMapPoint(Self.wgs(area.northeast))
            let rect = MKMapRect(
                x: min(sw.x, ne.x), y: min(sw.y, ne.y), width: abs(ne.x - sw.x), height: abs(ne.y - sw.y))
            return MapCameraBounds(centerCoordinateBounds: rect, minimumDistance: near, maximumDistance: far)
        }
        return MapCameraBounds(minimumDistance: near, maximumDistance: far)
    }

    @ViewBuilder private func overlay(_ proxy: MapProxy) -> some View {
        ZStack(alignment: .topLeading) {
            // Use MapKit's projection at the actual camera, not the requested
            // center/scale. An affine image follows rotation as well as pan.
            Canvas { context, _ in
                for layer in mapState.ground where layer.visible {
                    let sw = layer.bounds.southwest, ne = layer.bounds.northeast
                    guard let image = mapState.images[layer.icon],
                        let origin = proxy.convert(Self.wgs(lat: ne.latitude, lon: sw.longitude), to: .local),
                        let x = proxy.convert(Self.wgs(ne), to: .local),
                        let y = proxy.convert(Self.wgs(sw), to: .local),
                        [origin.x, origin.y, x.x, x.y, y.x, y.y].allSatisfy({ abs($0) < 1e8 })
                    else { continue }
                    var copy = context
                    copy.opacity = layer.opacity
                    copy.concatenate(
                        CGAffineTransform(
                            a: x.x - origin.x, b: x.y - origin.y, c: y.x - origin.x, d: y.y - origin.y,
                            tx: origin.x, ty: origin.y))
                    copy.draw(Image(decorative: image.cg, scale: 1), in: CGRect(x: 0, y: 0, width: 1, height: 1))
                }
            }.allowsHitTesting(false)
            ForEach(mapState.controls) { item in
                if let image = mapState.images[item.icon] {
                    Button {
                        onPart?("Control", item.id)
                    } label: {
                        Image(decorative: image.cg, scale: 1).resizable().frame(
                            width: item.position.width, height: item.position.height)
                    }.buttonStyle(.plain).allowsHitTesting(item.clickable).position(
                        x: item.position.midX, y: item.position.midY)
                }
            }
        }
    }

    private static func camera(_ map: MiniProgramMapState) -> MapCameraPosition {
        let region = region(map)
        guard map.heading != 0 || map.pitch != 0 else { return .region(region) }
        let meters = region.span.latitudeDelta * 111_320
        return .camera(
            MapCamera(
                centerCoordinate: region.center, distance: max(1, meters * 1.2), heading: map.heading, pitch: map.pitch)
        )
    }

    private static func wrap(_ lon: Double) -> Double {
        lon > 180 ? lon - 360 : (lon < -180 ? lon + 360 : lon)
    }

    private static func region(_ state: MiniProgramMapState) -> MKCoordinateRegion {
        var center = wgs(lat: state.centerLatitude, lon: state.centerLongitude)
        let degrees = 360 / (256 * pow(2, max(3, min(20, state.scale))))
        let width = max(1, state.frame.width), height = max(1, state.frame.height)
        let latitude = height * degrees * max(0.05, cos(center.latitude * .pi / 180))
        center.latitude = max(-89.99, min(89.99, center.latitude + (state.offset.y - 0.5) * latitude))
        center.longitude = wrap(center.longitude - (state.offset.x - 0.5) * min(359, degrees * width))
        return MKCoordinateRegion(
            center: center,
            span: .init(
                latitudeDelta: min(170, latitude),
                longitudeDelta: min(359, degrees * width)))
    }

    private static func color(_ raw: String) -> Color {
        // Mini Program map colors are RRGGBBAA, unlike navigation bar AARRGGBB.
        let hex = raw.hasPrefix("#") ? String(raw.dropFirst()) : raw
        return Color(hexString: hex.count == 8 ? String(hex.suffix(2)) + String(hex.prefix(6)) : hex) ?? .clear
    }

    private static func wgs(_ point: MiniProgramMapPoint) -> CLLocationCoordinate2D {
        wgs(lat: point.latitude, lon: point.longitude)
    }

    private static func wgs(lat: Double, lon: Double) -> CLLocationCoordinate2D {
        let p = MiniProgramLocationBridge.gcj02ToWgs84(lat: lat, lon: lon)
        return .init(latitude: p.latitude, longitude: p.longitude)
    }

    private static func gcj(_ c: CLLocationCoordinate2D) -> MiniProgramMapPoint? {
        let p = MiniProgramLocationBridge.wgs84ToGcj02(lat: c.latitude, lon: c.longitude)
        return .init(p.latitude, p.longitude)
    }
}
#endif

// MARK: - Native <canvas> 2D & Offscreen Bitmap Backing Store

/// Deliberately non-Sendable. Each owner confines its instance to one actor
/// (page) or one JavaScriptCore serial queue (offscreen).
public final class MiniProgramCanvasManager {
    private final class Surface {
        let id: String
        let instance = UUID()
        var width: Int
        var height: Int
        var scale: CGFloat
        var context: CGContext

        init?(id: String, width: Int, height: Int, scale: CGFloat) {
            let w = width, h = height, s = scale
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

    func instance(_ id: String) -> UUID? { surfaces[id]?.instance }
    func snapshot(_ id: String) -> CGImage? { surfaces[id]?.context.makeImage() }

    /// The JS node controls its pixel backing size independently of the native
    /// view's layout. Copy an immutable frame, never share a mutable CGContext.
    func replacePixels(id:String, image:CGImage) -> Bool {
        guard let old = surfaces[id] else { return false }
        if old.width != image.width || old.height != image.height || old.scale != 1 {
            guard insertCanvas(id:id,width:image.width,height:image.height,scale:1) else { return false }
        }
        return drawCanvas(id:id,actions:[["method":"drawImage","data":["frame",0,0]]],reserve:false) { _ in image }
    }

    @discardableResult
    public func insertCanvas(id: String, width: Int, height: Int, scale: CGFloat = 2.0) -> Bool {
        guard !id.isEmpty, id.utf8.count <= 128, (1...4096).contains(width), (1...4096).contains(height),
              scale.isFinite, scale >= 1, scale <= 4, surfaces.count < 16 || surfaces[id] != nil else { return false }
        let ratio = scale.rounded()
        let pixels = width * height * Int(ratio * ratio)
        let used = surfaces.values.reduce(0) { sum, s in sum + (s.id == id ? 0 : s.context.width * s.context.height) }
        guard pixels <= 8_388_608, used + pixels <= 16_777_216,
              let surface = Surface(id: id, width: width, height: height, scale: ratio) else { return false }
        surfaces[id] = surface
        return true
    }

    @discardableResult
    public func updateCanvas(id: String, width: Int?, height: Int?) -> Bool {
        guard let cur = surfaces[id] else { return false }
        let w = width ?? cur.width, h = height ?? cur.height
        if w == cur.width && h == cur.height { return true }
        return insertCanvas(id: id, width: w, height: h, scale: cur.scale)
    }

    @discardableResult
    public func removeCanvas(id: String) -> Bool {
        surfaces.removeValue(forKey: id) != nil
    }

    private enum Paint {
        case solid(CGColor)
        case gradient(CGGradient, [CGFloat])
        case pattern(CGImage, String)

        /// Consume an existing path; for strokes the clip is the outlined path,
        /// not its interior. Using Quartz tiling avoids issuing a draw per tile.
        func render(in ctx: CGContext, stroke: Bool, evenOdd: Bool = false) {
            let rule: CGPathFillRule = evenOdd ? .evenOdd : .winding
            if case .solid(let color) = self {
                if stroke {
                    ctx.setStrokeColor(color)
                    ctx.strokePath()
                } else {
                    ctx.setFillColor(color)
                    ctx.fillPath(using: rule)
                }
                return
            }
            ctx.saveGState()
            defer { ctx.restoreGState() }
            if stroke { ctx.replacePathWithStrokedPath() }
            ctx.clip(using: rule)
            let bounds = ctx.boundingBoxOfClipPath
            guard !bounds.isEmpty, !bounds.isInfinite, !bounds.isNull else { return }
            switch self {
            case .solid: break
            case .gradient(let gradient, let p):
                let start = CGPoint(x: p[0], y: p[1])
                let options: CGGradientDrawingOptions = [.drawsBeforeStartLocation, .drawsAfterEndLocation]
                if p.count == 4 {
                    ctx.drawLinearGradient(gradient, start: start, end: CGPoint(x: p[2], y: p[3]), options: options)
                } else {
                    ctx.drawRadialGradient(gradient, startCenter: start, startRadius: p[2],
                        endCenter: CGPoint(x: p[3], y: p[4]), endRadius: p[5], options: options)
                }
            case .pattern(let image, let mode):
                let tile = CGRect(x: 0, y: 0, width: image.width, height: image.height)
                if mode == "repeat-x" {
                    ctx.clip(to: CGRect(x: bounds.minX, y: 0, width: bounds.width, height: tile.height))
                } else if mode == "repeat-y" {
                    ctx.clip(to: CGRect(x: 0, y: bounds.minY, width: tile.width, height: bounds.height))
                }
                ctx.translateBy(x: 0, y: tile.height)
                ctx.scaleBy(x: 1, y: -1)
                ctx.draw(image, in: tile, byTiling: mode != "no-repeat")
            }
        }
    }

    private static func paint(_ data: [Any], resolver: (String) -> CGImage?) -> Paint? {
        switch data.first as? String {
        case "linear", "radial":
            guard data.count == 3, let raw = data[1] as? [NSNumber], let stops = data[2] as? [[Any]],
                  stops.count <= 256 else { return nil }
            let radial = data.first as? String == "radial"
            var p = raw.map { CGFloat($0.doubleValue) }
            if radial, p.count == 3 { p = [p[0], p[1], 0, p[0], p[1], p[2]] }
            guard p.count == (radial ? 6 : 4), p.allSatisfy({ $0.isFinite && abs($0) <= 1_000_000 }),
                  !radial || (p[2] >= 0 && p[5] >= 0) else { return nil }
            if stops.isEmpty { return .solid(CGColor(gray: 0, alpha: 0)) }
            let colors = stops.compactMap { $0.count == 2 ? cgColor(from: $0[1]) : nil }
            let offsets = stops.compactMap { ($0.first as? NSNumber)?.doubleValue }.map { CGFloat($0) }
            guard colors.count == stops.count, offsets.count == stops.count, offsets == offsets.sorted(),
                  offsets.allSatisfy({ (0...1).contains($0) }) else { return nil }
            if colors.count == 1 { return .solid(colors[0]) }
            guard let gradient = CGGradient(colorsSpace: CGColorSpace(name: CGColorSpace.sRGB),
                colors: colors as CFArray, locations: offsets) else { return nil }
            return .gradient(gradient, p)
        case "pattern":
            guard data.count == 3, let key = data[1] as? String, let mode = data[2] as? String,
                  ["repeat", "repeat-x", "repeat-y", "no-repeat"].contains(mode),
                  let image = resolver(key) else { return nil }
            return .pattern(image, mode)
        default:
            guard let raw = extractColor(data), let color = cgColor(from: raw) else { return nil }
            return .solid(color)
        }
    }

    private struct Style {
        var fill = Paint.solid(CGColor(srgbRed: 0, green: 0, blue: 0, alpha: 1))
        var stroke = Paint.solid(CGColor(srgbRed: 0, green: 0, blue: 0, alpha: 1))
        var lineWidth: CGFloat = 1
        var fontSize: CGFloat = 14
        var bold = false
        var italic = false
        var family = "Helvetica"
        var align = "start"
        var baseline = "alphabetic"
        var shadow = CGSize.zero
        var blur: CGFloat = 0
        var shadowColor: CGColor?
        var dash: [CGFloat] = []
        var dashOffset: CGFloat = 0

        mutating func applyFont(_ spec: String) {
            let parts = spec.lowercased().split(separator: " ")
            bold = parts.contains("bold") || parts.contains(where: { (Int($0) ?? 0) >= 600 })
            italic = parts.contains("italic") || parts.contains("oblique")
            if let idx = parts.firstIndex(where: { $0.hasSuffix("px") }),
               let size = Double(parts[idx].dropLast(2)), size > 0, size <= 4096 {
                fontSize = size
                family = parts.dropFirst(idx + 1).joined(separator: " ")
            }
        }

        func resolvedFont() -> CTFont {
            let family: String
            switch self.family.lowercased() {
            case "", "sans-serif", "system-ui": family = "Helvetica"
            case "monospace": family = "Menlo"
            case "serif": family = "Times New Roman"
            default: family = self.family
            }
            var font = CTFontCreateWithName(family as CFString, fontSize, nil)
            var traits: CTFontSymbolicTraits = []
            if bold { traits.insert(.traitBold) }
            if italic { traits.insert(.traitItalic) }
            if !traits.isEmpty, let variant = CTFontCreateCopyWithSymbolicTraits(font, 0, nil, traits, traits) {
                font = variant
            }
            return font
        }
    }

    /// Use the same glyph shaping for native measurements and the actual draw.
    /// Zero-area measurement canvases must work before any page is inserted.
    static func measure(_ text: String, font: String) -> Double {
        guard text.utf8.count <= 65_536, font.utf8.count <= 512 else { return 0 }
        var style = Style()
        style.applyFont(font)
        let attributes: [NSAttributedString.Key: Any] = [
            NSAttributedString.Key(kCTFontAttributeName as String): style.resolvedFont()
        ]
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
        return CTLineGetTypographicBounds(line, nil, nil, nil)
    }

    private static let blendModes: [String: CGBlendMode] = [
        "source-over": .normal, "source-in": .sourceIn, "source-out": .sourceOut, "source-atop": .sourceAtop,
        "destination-over": .destinationOver, "destination-in": .destinationIn, "destination-out": .destinationOut,
        "destination-atop": .destinationAtop, "lighter": .plusLighter, "copy": .copy, "xor": .xor,
        "multiply": .multiply, "screen": .screen, "overlay": .overlay, "darken": .darken, "lighten": .lighten,
        "color-dodge": .colorDodge, "color-burn": .colorBurn, "hard-light": .hardLight, "soft-light": .softLight,
        "difference": .difference, "exclusion": .exclusion, "hue": .hue, "saturation": .saturation,
        "color": .color, "luminosity": .luminosity
    ]

    /// The old createCanvasContext transport encodes complete paths as nested
    /// actions and places the destination before the source in drawImage. Neither
    /// convention applies to JSCore's immediate-mode 2D context.
    static func legacyCommands(_ actions: [[String: Any]]) -> [[String: Any]]? {
        guard actions.count <= 50_000 else { return nil }
        let vertices: Set<String> = ["beginPath", "closePath", "moveTo", "lineTo", "rect", "arc", "arcTo",
                                     "ellipse", "bezierCurveTo", "quadraticCurveTo"]
        var commands: [[String: Any]] = []
        commands.reserveCapacity(actions.count)
        for action in actions {
            guard let method = (action["method"] ?? action["type"]) as? String else { return nil }
            var args = action["data"] as? [Any] ?? []
            switch method {
            case "fillPath", "strokePath", "clip":
                if method == "clip", args.isEmpty { break }
                guard let parts = args as? [[String: Any]], commands.count + parts.count + 2 <= 50_000,
                      parts.allSatisfy({ vertices.contains($0["method"] as? String ?? "") }) else { return nil }
                commands.append(["method": "beginPath"])
                commands.append(contentsOf: parts)
                commands.append(["method": method == "fillPath" ? "fill" : method == "strokePath" ? "stroke" : "clip"])
                continue
            case "drawImage":
                guard [3, 5, 9].contains(args.count) else { return nil }
                if args.count == 9 { args = [args[0]] + Array(args[5...8]) + Array(args[1...4]) }
            case "setGlobalAlpha":
                guard let alpha = doubleAt(args, 0), (0...255).contains(alpha) else { return nil }
                args = [alpha / 255]
            default: break
            }
            commands.append(["method": method, "data": args])
            guard commands.count <= 50_000 else { return nil }
        }
        return commands
    }

    /// Failed asynchronous batches must not leave half a drawing on screen or
    /// erase the previous frame. Commit pixels only after every command ran.
    func commitFrame(id: String, commands: [[String: Any]], reserve: Bool, images: [String: CGImage]) -> Bool {
        guard let original = surfaces[id], let draft = Surface(id: id, width: original.width,
            height: original.height, scale: original.scale) else { return false }
        if reserve {
            guard let src = original.context.data, let dst = draft.context.data else { return false }
            dst.copyMemory(from: src, byteCount: original.context.bytesPerRow * original.context.height)
        }
        surfaces[id] = draft
        defer { surfaces[id] = original }
        guard drawCanvas(id: id, actions: commands, reserve: true, imageResolver: { images[$0] }) else { return false }
        original.context = draft.context
        return true
    }

    public func drawCanvas(
        id: String,
        actions: [[String: Any]],
        reserve: Bool,
        imageResolver: (_ src: String) -> CGImage?
    ) -> Bool {
        guard let surface = surfaces[id], actions.count <= 50_000 else { return false }
        let ctx = surface.context
        ctx.saveGState()
        var saved: [Style] = []
        defer {
            for _ in saved { ctx.restoreGState() }
            ctx.restoreGState()
            ctx.beginPath()
        }
        if !reserve {
            ctx.clear(CGRect(x: 0, y: 0, width: surface.width, height: surface.height))
        }
        var style = Style()
        for action in actions {
            let method = action["method"] as? String ?? action["type"] as? String ?? ""
            let data = action["data"] as? [Any] ?? []
            switch method {
            case "setFillStyle", "setStrokeStyle":
                if let paint = Self.paint(data, resolver: imageResolver) {
                    if method == "setFillStyle" { style.fill = paint } else { style.stroke = paint }
                } else if ["pattern","linear","radial"].contains(data.first as? String ?? "") { return false }
            case "setLineWidth":
                if let lw = Self.doubleAt(data, 0), lw > 0, lw <= 65536 {
                    style.lineWidth = lw
                    ctx.setLineWidth(lw)
                }
            case "setFontSize":
                if let size = Self.doubleAt(data, 0), size > 0, size <= 4096 { style.fontSize = size }
            case "setTextAlign": style.align = data.first as? String ?? "start"
            case "setTextBaseline": style.baseline = data.first as? String ?? "alphabetic"
            case "setFontWeight": style.bold = data.first as? String == "bold" || (Self.doubleAt(data,0) ?? 0) >= 600
            case "setFontStyle": style.italic = data.first as? String == "italic"
            case "setFontFamily": style.family = String((data.first as? String ?? "Helvetica").prefix(128))
            case "setFont":
                guard let spec = data.first as? String, spec.utf8.count <= 512 else { return false }
                style.applyFont(spec)
            case "setGlobalCompositeOperation":
                if let name = data.first as? String, let mode = Self.blendModes[name] { ctx.setBlendMode(mode) }
            case "setImageSmoothingEnabled": ctx.interpolationQuality = data.first as? Bool == false ? .none : .default
            case "setShadow", "setShadowOffsetX", "setShadowOffsetY", "setShadowBlur", "setShadowColor":
                let all = method == "setShadow"
                if all || method == "setShadowOffsetX" { style.shadow.width = Self.doubleAt(data, 0) ?? 0 }
                if all || method == "setShadowOffsetY" { style.shadow.height = Self.doubleAt(data, all ? 1 : 0) ?? 0 }
                if all || method == "setShadowBlur" { style.blur = Self.doubleAt(data, all ? 2 : 0) ?? 0 }
                if all || method == "setShadowColor" { style.shadowColor = data.last.flatMap { Self.cgColor(from: $0) } }
                guard abs(style.shadow.width) <= 65536, abs(style.shadow.height) <= 65536,
                      (0...4096).contains(style.blur) else { return false }
                let offset = CGSize(width: style.shadow.width * surface.scale, height: -style.shadow.height * surface.scale)
                ctx.setShadow(offset: offset, blur: style.blur * surface.scale, color: style.shadowColor)
            case "setGlobalAlpha":
                if let a = Self.doubleAt(data, 0) {
                    ctx.setAlpha(CGFloat(max(0, min(1, a > 1 ? a / 255 : a))))
                }
            case "fillRect", "strokeRect":
                if let rect = Self.rectFrom(data) {
                    let path = ctx.path
                    ctx.beginPath()
                    ctx.addRect(rect)
                    let stroke = method == "strokeRect"
                    (stroke ? style.stroke : style.fill).render(in: ctx, stroke: stroke)
                    if let path { ctx.addPath(path) }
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
            case "quadraticCurveTo", "bezierCurveTo":
                let numbers = data.compactMap { ($0 as? NSNumber)?.doubleValue }
                if method == "quadraticCurveTo", numbers.count == 4 {
                    ctx.addQuadCurve(to: CGPoint(x: numbers[2], y: numbers[3]),
                                     control: CGPoint(x: numbers[0], y: numbers[1]))
                } else if method == "bezierCurveTo", numbers.count == 6 {
                    ctx.addCurve(to: CGPoint(x: numbers[4], y: numbers[5]),
                                 control1: CGPoint(x: numbers[0], y: numbers[1]),
                                 control2: CGPoint(x: numbers[2], y: numbers[3]))
                } else { return false }
            case "setLineCap":
                let cap = data.first as? String
                ctx.setLineCap(cap == "round" ? .round : cap == "square" ? .square : .butt)
            case "setLineJoin":
                let join = data.first as? String
                ctx.setLineJoin(join == "round" ? .round : join == "bevel" ? .bevel : .miter)
            case "setLineDash":
                let lengths = (data.first as? [NSNumber] ?? []).map { CGFloat($0.doubleValue) }
                guard lengths.count < 2048, lengths.allSatisfy({ $0 >= 0 && $0 <= 10000 }) else { return false }
                style.dash = lengths.contains(where: { $0 > 0 }) ? lengths : []
                style.dashOffset = Self.doubleAt(data, 1) ?? 0
                ctx.setLineDash(phase: style.dashOffset, lengths: style.dash)
            case "setLineDashOffset":
                style.dashOffset = Self.doubleAt(data, 0) ?? 0
                ctx.setLineDash(phase: style.dashOffset, lengths: style.dash)
            case "setMiterLimit": ctx.setMiterLimit(max(1, Self.doubleAt(data, 0) ?? 10))
            case "lineTo":
                if let x = Self.doubleAt(data, 0), let y = Self.doubleAt(data, 1) {
                    ctx.addLine(to: CGPoint(x: x, y: y))
                }
            case "rect":
                if let rect = Self.rectFrom(data) {
                    ctx.addRect(rect)
                }
            case "arcTo":
                guard let x = Self.doubleAt(data,0), let y = Self.doubleAt(data,1),
                      let x2 = Self.doubleAt(data,2), let y2 = Self.doubleAt(data,3),
                      let r = Self.doubleAt(data,4), r >= 0 else { return false }
                let corner = CGPoint(x: x, y: y)
                if ctx.isPathEmpty { ctx.move(to: corner) }
                else if r == 0 { ctx.addLine(to: corner) }
                else { ctx.addArc(tangent1End: corner, tangent2End: CGPoint(x: x2, y: y2), radius: r) }
            case "arc", "ellipse":
                let circle = method == "arc"
                let count = circle ? 5 : 7
                let p = data.prefix(count).compactMap { ($0 as? NSNumber)?.doubleValue }
                guard p.count == count, p.allSatisfy({ abs($0) <= 1_000_000 }),
                      p[2] >= 0, circle || p[3] >= 0 else { return false }
                let ccw = data.count > count && data[count] as? Bool == true
                if circle {
                    ctx.addArc(center: CGPoint(x: p[0], y: p[1]), radius: p[2], startAngle: p[3],
                               endAngle: p[4], clockwise: ccw)
                } else if p[2] > 0 && p[3] > 0 {
                    ctx.saveGState()
                    ctx.translateBy(x: p[0], y: p[1])
                    ctx.rotate(by: p[4])
                    ctx.scaleBy(x: p[2], y: p[3])
                    ctx.addArc(center: .zero, radius: 1, startAngle: p[5], endAngle: p[6], clockwise: ccw)
                    ctx.restoreGState()
                }
            case "fillGradient":
                guard let points = data.first as? [NSNumber], let stops = data.last,
                      let paint = Self.paint([points.count == 4 ? "linear" : "radial", points, stops],
                                             resolver: imageResolver) else { return false }
                paint.render(in: ctx, stroke: false)
            case "fill", "stroke":
                let stroke = method == "stroke"
                (stroke ? style.stroke : style.fill).render(in: ctx, stroke: stroke, evenOdd: data.first as? String == "evenodd")
            case "clip":
                ctx.clip(using: data.first as? String == "evenodd" ? .evenOdd : .winding)
            case "save":
                guard saved.count < 256 else { return false }
                saved.append(style)
                ctx.saveGState()
            case "restore":
                if let prior = saved.popLast() {
                    style = prior
                    ctx.restoreGState()
                }
            case "transform", "setTransform":
                let v = data.compactMap { ($0 as? NSNumber)?.doubleValue }
                guard v.count == 6, v.allSatisfy({ abs($0) <= 1_000_000 }) else { return false }
                if method == "setTransform" {
                    guard ctx.ctm.a * ctx.ctm.d != ctx.ctm.b * ctx.ctm.c else { return false }
                    ctx.concatenate(ctx.ctm.inverted())
                    ctx.translateBy(x: 0, y: CGFloat(ctx.height))
                    ctx.scaleBy(x: surface.scale, y: -surface.scale)
                }
                ctx.concatenate(CGAffineTransform(a: v[0], b: v[1], c: v[2], d: v[3], tx: v[4], ty: v[5]))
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
            case "fillText", "strokeText":
                if let text = data.first as? String, let x = Self.doubleAt(data, 1), let y = Self.doubleAt(data, 2) {
                    Self.drawText(text, at: CGPoint(x: x, y: y), style: style, stroke: method == "strokeText",
                                  maxWidth: Self.doubleAt(data, 3), in: ctx)
                }
            case "drawImage":
                guard let src = data.first as? String, var img = imageResolver(src) else { return false }
                let offset = data.count == 9 ? 5 : 1
                if offset == 5 {
                    guard let rect = Self.rectFrom(Array(data.dropFirst())), let part = img.cropping(to: rect) else { return false }
                    img = part
                }
                let dx = Self.doubleAt(data, offset) ?? 0, dy = Self.doubleAt(data, offset + 1) ?? 0
                let dw = Self.doubleAt(data, offset + 2) ?? Double(img.width)
                let dh = Self.doubleAt(data, offset + 3) ?? Double(img.height)
                ctx.saveGState()
                ctx.translateBy(x: CGFloat(dx), y: CGFloat(dy + dh))
                ctx.scaleBy(x: 1, y: -1)
                ctx.draw(img, in: CGRect(x: 0, y: 0, width: CGFloat(dw), height: CGFloat(dh)))
                ctx.restoreGState()
            default:
                return false
            }
        }
        return true
    }

    public func exportToImageData(id: String, fileType: String, quality: Double, crop: CGRect? = nil,
                                  destination: CGSize? = nil) -> Data? {
        guard let surface = surfaces[id], var image = surface.context.makeImage() else { return nil }
        if let crop {
            let pixels = crop.applying(.init(scaleX: surface.scale, y: surface.scale)).integral
            guard pixels.width > 0, pixels.height > 0, pixels.minX >= 0, pixels.minY >= 0,
                  pixels.maxX <= CGFloat(image.width), pixels.maxY <= CGFloat(image.height),
                  let sub = image.cropping(to: pixels) else { return nil }
            image = sub
        }
        if let size = destination {
            guard (1...8192).contains(size.width), (1...8192).contains(size.height),
                  size.width * size.height <= 8_388_608 else { return nil }
            if image.width != Int(size.width) || image.height != Int(size.height) {
                guard let target = CGContext(data: nil, width: Int(size.width), height: Int(size.height),
                        bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return nil }
                target.interpolationQuality = .high
                target.draw(image, in: CGRect(origin: .zero, size: size))
                guard let resized = target.makeImage() else { return nil }
                image = resized
            }
        }
        let cgImg = image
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

    /// Canvas pixels are straight-alpha RGBA in logical coordinates. CoreGraphics
    /// stores premultiplied physical pixels. Validate bounds before arithmetic.
    private func valid(_ surface: Surface, x: Int, y: Int, width: Int, height: Int) -> Bool {
        x >= 0 && y >= 0 && width > 0 && height > 0 && width <= surface.width &&
        height <= surface.height && x <= surface.width - width && y <= surface.height - height
    }

    public func getImageData(id: String, x: Int, y: Int, width: Int, height: Int) -> [UInt8]? {
        guard let surface = surfaces[id], valid(surface, x: x, y: y, width: width, height: height),
              let base = surface.context.data else { return nil }
        let s = Int(surface.scale), rowBytes = surface.context.bytesPerRow
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        var bytes = [UInt8](repeating: 0, count: width * height * 4)
        for row in 0..<height {
            for col in 0..<width {
                let px = (y + row) * s * rowBytes + (x + col) * s * 4
                let dst = (row * width + col) * 4
                let alpha = Int(ptr[px + 3])
                guard alpha != 0 else { continue }
                bytes[dst + 3] = UInt8(alpha)
                for c in 0..<3 {
                    bytes[dst + c] = UInt8(clamping: (Int(ptr[px + c]) * 255 + alpha / 2) / alpha)
                }
            }
        }
        return bytes
    }

    public func putImageData(id: String, x: Int, y: Int, width: Int, height: Int, data: [UInt8]) -> Bool {
        guard let surface = surfaces[id], valid(surface, x: x, y: y, width: width, height: height),
              let base = surface.context.data, data.count == width * height * 4 else { return false }
        let s = Int(surface.scale), rowBytes = surface.context.bytesPerRow
        let ptr = base.assumingMemoryBound(to: UInt8.self)
        for row in 0..<height {
            for col in 0..<width {
                let src = (row * width + col) * 4
                let alpha = Int(data[src + 3])
                for sy in 0..<s {
                    let base = ((y + row) * s + sy) * rowBytes + (x + col) * s * 4
                    for sx in 0..<s {
                        let px = base + sx * 4
                        for c in 0..<3 { ptr[px + c] = UInt8((Int(data[src + c]) * alpha + 127) / 255) }
                        ptr[px + 3] = UInt8(alpha)
                    }
                }
            }
        }
        return true
    }

    static func buffer(_ params: [String: Any]) -> Data? {
        if let buffers = params["__nativeBuffers__"] as? [[String: Any]],
           let encoded = buffers.first(where: { $0["key"] as? String == "data" })?["base64"] as? String,
           encoded.utf8.count <= 45_000_000 {
            return Data(base64Encoded: encoded)
        }
        if let bytes = params["data"] as? [NSNumber], bytes.count <= 33_554_432 {
            return Data(bytes.map { $0.uint8Value })
        }
        return nil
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
            return arr.first is String ? arr[1] : arr
        }
        if first as? String == "normal", data.count > 1 { return data[1] }
        if data.count > 1, let s = data[1] as? [Int], s.count >= 3 {
            return s
        }
        return first
    }

    static func cgColor(from raw: Any) -> CGColor? {
        if let rgba = raw as? [Any], rgba.count >= 3 {
            let r = CGFloat((rgba[0] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let g = CGFloat((rgba[1] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let b = CGFloat((rgba[2] as? NSNumber)?.doubleValue ?? 0) / 255.0
            let a = rgba.count >= 4 ? CGFloat((rgba[3] as? NSNumber)?.doubleValue ?? 255) / 255.0 : 1.0
            return CGColor(srgbRed: r, green: g, blue: b, alpha: a)
        }
        if let str = raw as? String {
            var value = str.trimmingCharacters(in:.whitespacesAndNewlines).lowercased()
            let named = ["black":"000000","white":"ffffff","red":"ff0000","blue":"0000ff","green":"008000",
                         "yellow":"ffff00","orange":"ffa500","gray":"808080","grey":"808080","lime":"00ff00",
                         "transparent":"00000000","purple":"800080","cyan":"00ffff","magenta":"ff00ff"]
            if let color = named[value] { value = color }
            if value.hasPrefix("rgb"), let start = value.firstIndex(of:"("), value.hasSuffix(")") {
                let parts = value[value.index(after:start)..<value.index(before:value.endIndex)]
                    .split(separator:",").compactMap { Double($0.trimmingCharacters(in:.whitespaces)) }
                guard (parts.count == 3 || parts.count == 4), parts.allSatisfy(\.isFinite) else { return nil }
                return CGColor(srgbRed:max(0,min(1,parts[0]/255)),green:max(0,min(1,parts[1]/255)),
                               blue:max(0,min(1,parts[2]/255)),alpha:parts.count == 4 ? max(0,min(1,parts[3])) : 1)
            }
            if value.hasPrefix("#") { value.removeFirst() }
            if value.count == 3 || value.count == 4 { value = value.map { "\($0)\($0)" }.joined() }
            if value.count == 6 { value += "ff" }
            if value.count == 8, let val = UInt64(value,radix:16) {
                return CGColor(srgbRed:CGFloat((val >> 24) & 255)/255,green:CGFloat((val >> 16) & 255)/255,
                               blue:CGFloat((val >> 8) & 255)/255,alpha:CGFloat(val & 255)/255)
            }
        }
        return nil
    }

    private static func drawText(_ text: String, at point: CGPoint, style: Style, stroke: Bool,
                                 maxWidth: Double?, in ctx: CGContext) {
        guard !text.isEmpty, text.utf8.count <= 65_536, (maxWidth ?? 1) > 0 else { return }
        let font = style.resolvedFont()
        let paint = stroke ? style.stroke : style.fill
        var attributes: [NSAttributedString.Key:Any] = [NSAttributedString.Key(kCTFontAttributeName as String): font]
        if case .solid(let color) = paint {
            attributes[NSAttributedString.Key(kCTForegroundColorAttributeName as String)] = color
            if stroke {
                attributes[NSAttributedString.Key(kCTStrokeWidthAttributeName as String)] = 100 * style.lineWidth / style.fontSize
                attributes[NSAttributedString.Key(kCTStrokeColorAttributeName as String)] = color
            }
        }
        let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attributes))
        let width = CTLineGetTypographicBounds(line, nil, nil, nil)
        let sx = width > 0 ? min(1, (maxWidth ?? width) / width) : 1
        var origin = point
        switch style.align {
        case "center": origin.x -= width * sx / 2
        case "right", "end": origin.x -= width * sx
        default: break
        }
        let ascent = CTFontGetAscent(font), descent = CTFontGetDescent(font)
        switch style.baseline {
        case "hanging", "top": origin.y += ascent
        case "middle": origin.y += (ascent - descent) / 2
        case "ideographic", "bottom": origin.y -= descent
        default: break
        }
        ctx.saveGState()
        defer { ctx.restoreGState() }
        if case .solid = paint {
            ctx.translateBy(x: origin.x, y: origin.y)
            ctx.scaleBy(x: sx, y: -1)
            ctx.textMatrix = .identity
            ctx.textPosition = .zero
            CTLineDraw(line, ctx)
        } else {
            // Keep the gradient/pattern in canvas coordinates, not glyph coordinates.
            let previous = ctx.path
            ctx.beginPath()
            for run in CTLineGetGlyphRuns(line) as? [CTRun] ?? [] {
                let count = CTRunGetGlyphCount(run)
                guard count > 0, let runFont = (CTRunGetAttributes(run) as NSDictionary)[kCTFontAttributeName] else { continue }
                var glyphs = [CGGlyph](repeating: 0, count: count)
                var points = [CGPoint](repeating: .zero, count: count)
                CTRunGetGlyphs(run, CFRange(location: 0, length: count), &glyphs)
                CTRunGetPositions(run, CFRange(location: 0, length: count), &points)
                for (glyph, position) in zip(glyphs, points) {
                    var t = CGAffineTransform(a: sx, b: 0, c: 0, d: -1,
                                              tx: origin.x + position.x * sx, ty: origin.y - position.y)
                    if let path = CTFontCreatePathForGlyph(runFont as! CTFont, glyph, &t) { ctx.addPath(path) }
                }
            }
            paint.render(in: ctx, stroke: stroke)
            if let previous { ctx.addPath(previous) }
        }
    }
}

#if canImport(SwiftUI) && canImport(WebKit)
import WebKit

extension MiniProgramPageViewInstance {
    /// Fallback 2D canvases pass raw RGBA without a component id. Never use
    /// another canvas's surface to satisfy their export.
    func canvasEvent(_ event: String, params p: [String: Any], scale: CGFloat, files: MiniProgramFileSystem,
                     load: @MainActor (String) async -> Data?) async -> [String: Any] {
        func status(_ ok: Bool, _ extra: [String: Any] = [:]) -> [String: Any] {
            extra.merging(["errMsg": ok ? "\(event):ok" : "\(event):fail invalid canvas or drawing data"]) { _, b in b }
        }
        let fail = status(false)
        let position = p["position"] as? [String: Any] ?? [:]
        func dimension(_ raw: Any?) -> Int? {
            guard let value = (raw as? NSNumber)?.doubleValue, (1...8192).contains(value) else { return nil }
            return Int(value.rounded())
        }
        let x = p["x"] as? Int ?? 0, y = p["y"] as? Int ?? 0
        let width = dimension(position["width"] ?? p["width"])
        let height = dimension(position["height"] ?? p["height"])
        let value = p["canvasId"] ?? p["canvasNumber"] ?? p["viewId"] ?? p["id"]
        let id = value.map { "\($0)" } ?? ""
        let manager = canvasManager
        func show() {
            #if canImport(UIKit)
            if let image = manager.snapshot(id) { canvasViews[id]?.image = UIImage(cgImage: image) }
            #endif
        }
        switch event {
        case "insertCanvas", "insertXWebCanvas", "updateCanvas", "updateXWebCanvas":
            let insert = event.hasPrefix("insert")
            let hidden = p["hide"] as? Bool
            guard value is Int || value is String, !id.isEmpty,
                  (manager.instance(id) == nil) == insert,
                  (position["width"] == nil && p["width"] == nil || width != nil || hidden == true),
                  (position["height"] == nil && p["height"] == nil || height != nil || hidden == true) else { return fail }
            let changed = insert
                ? manager.insertCanvas(id: id, width: width ?? 300, height: height ?? 150, scale: scale)
                // A linked canvas's backing resolution is owned by JSCore.
                // CSS layout updates must only scale the view, not clear its pixels.
                : (canvasLinks[id] != nil || manager.updateCanvas(id: id, width: width, height: height))
            guard changed else { return fail }
            #if canImport(UIKit)
            let view = canvasViews[id] ?? UIImageView()
            view.isUserInteractionEnabled = false
            view.backgroundColor = .clear
            view.isHidden = hidden ?? view.isHidden
            view.frame = CGRect(x: (position["left"] as? NSNumber)?.doubleValue ?? view.frame.minX,
                                y: (position["top"] as? NSNumber)?.doubleValue ?? view.frame.minY,
                                width: CGFloat(width ?? (insert ? 300 : Int(view.frame.width))),
                                height: CGFloat(height ?? (insert ? 150 : Int(view.frame.height))))
            if insert { webView.scrollView.addSubview(view); canvasViews[id] = view }
            show()
            #endif
            return status(true, ["containerId": value ?? id])
        case "removeCanvas", "removeXWebCanvas":
            #if canImport(UIKit)
            canvasViews.removeValue(forKey: id)?.removeFromSuperview()
            #endif
            return status(manager.removeCanvas(id: id))
        case "drawCanvas":
            guard let instance = manager.instance(id), let actions = p["actions"] as? [[String: Any]],
                  let commands = MiniProgramCanvasManager.legacyCommands(actions) else { return fail }
            var images: [String: CGImage] = [:]
            var totalPixels = 0
            for item in commands {
                let method = item["method"] as? String
                let args = item["data"] as? [Any] ?? []
                let path: String
                if method == "drawImage", let value = args.first as? String { path = value }
                else if (method == "setFillStyle" || method == "setStrokeStyle"), args.count == 3,
                        args.first as? String == "pattern", let value = args[1] as? String { path = value }
                else { continue }
                if images[path] != nil { continue }
                guard images.count < 64, let bytes = await load(path), manager.instance(id) == instance,
                      let source = CGImageSourceCreateWithData(bytes as CFData, nil),
                      let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                      let w = info[kCGImagePropertyPixelWidth] as? Int, let h = info[kCGImagePropertyPixelHeight] as? Int,
                      (1...8192).contains(w), (1...8192).contains(h), totalPixels + w * h <= 16_777_216,
                      let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
                      image.width == w, image.height == h else { return fail }
                totalPixels += w * h
                images[path] = image
            }
            let ok = manager.commitFrame(id: id, commands: commands, reserve: p["reserve"] as? Bool == true, images: images)
            if ok { show() }
            return status(ok)
        case "canvasGetImageData":
            guard let width, let height,
                  let bytes = manager.getImageData(id: id, x: x, y: y, width: width, height: height) else { return fail }
            return status(true, ["width":width, "height":height,
                                 "__nativeBuffers__":[["key":"data", "base64":Data(bytes).base64EncodedString()]]])
        case "canvasPutImageData":
            guard let width, let height, let data = MiniProgramCanvasManager.buffer(p),
                  manager.putImageData(id: id, x: x, y: y, width: width, height: height, data: Array(data)) else { return fail }
            show()
            return status(true)
        case "canvasToTempFilePath":
            let fileType = (p["fileType"] as? String ?? "png").lowercased()
            let quality = (p["quality"] as? NSNumber)?.doubleValue ?? 1
            guard ["png", "jpg", "jpeg"].contains(fileType), x >= 0, y >= 0, x <= 8192, y <= 8192,
                  p["width"] == nil || width != nil, p["height"] == nil || height != nil else { return fail }
            var destination: CGSize?
            if p["destWidth"] != nil || p["destHeight"] != nil {
                guard let w = dimension(p["destWidth"]), let h = dimension(p["destHeight"]) else { return fail }
                destination = CGSize(width: w, height: h)
            }
            let data: Data?
            if p["__nativeBuffers__"] != nil || p["data"] is [NSNumber] {
                guard let w = width, let h = height, let pixels = MiniProgramCanvasManager.buffer(p) else { return fail }
                let raw = MiniProgramCanvasManager()
                guard raw.insertCanvas(id: "raw", width: w, height: h, scale: 1),
                      raw.putImageData(id: "raw", x: 0, y: 0, width: w, height: h, data: Array(pixels)) else { return fail }
                data = raw.exportToImageData(id: "raw", fileType: fileType, quality: quality, destination: destination)
            } else {
                var crop: CGRect?
                if width != nil || height != nil || x != 0 || y != 0 {
                    guard let width, let height else { return fail }
                    crop = CGRect(x: x, y: y, width: width, height: height)
                }
                data = manager.exportToImageData(id: id, fileType: fileType, quality: quality, crop: crop, destination: destination)
            }
            guard let data else { return fail }
            let path = files.makeTempPath(ext: fileType == "png" ? "png" : "jpg")
            do {
                try data.write(to: path.fileURL, options: .atomic)
                return status(true, ["tempFilePath": path.wxPath])
            } catch { return fail }
        default: return fail
        }
    }
}
#endif
